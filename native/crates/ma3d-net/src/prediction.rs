//! Client-side prediction, server reconciliation, lag
//! compensation rewind and replication prioritisation (wave 9).
//!
//! The snapshot/interpolation path (see [`super::snapshot`])
//! covers *remote* entities. The local player's own entity
//! cannot wait a round trip: it is predicted immediately from
//! local input and corrected when the server's authoritative
//! state arrives. That machinery is pure bookkeeping over
//! injected ticks — no sockets, no clocks — so it lives here:
//!
//! - [`InputRing`]: fixed-capacity ring of per-tick inputs with
//!   sequence numbers, the replay source for reconciliation.
//! - [`PredictedState`]: the client's predicted kinematic state
//!   plus the history needed to compare against the server.
//! - [`Reconciler`]: on an authoritative state for tick T,
//!   measures prediction error, rewinds to the server state and
//!   replays inputs after T through a caller-supplied movement
//!   function, and reports the correction so the game can smooth
//!   the visual offset instead of snapping.
//! - [`RewindBuffer`]: per-entity position history for lag
//!   compensation — the server samples where a target *was* at
//!   the shooter's view tick.
//! - [`PriorityAccumulator`]: bandwidth-budgeted replication
//!   scheduling; entities accumulate priority by relevance and
//!   staleness, each tick spends the byte budget on the highest
//!   accumulated priorities (the Quake/Source model).
//!
//! Movement itself is game code (Rotlang), injected as a
//! closure: this module owns the rings, the error accounting
//! and the replay order, never the physics.

use super::{NetError, NetResult};
use std::collections::BTreeMap;

/// One tick of player input. Axes are normalised by the game
/// before recording; buttons are a bitmask. The struct is the
/// wire/replay unit, so it is plain data with exact equality.
#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub struct PlayerInput {
    pub move_axes: [f32; 2],
    pub look_delta: [f32; 2],
    pub buttons: u32,
}

/// Kinematic state prediction operates on: position + velocity
/// in world space. Orientation lives in game state; prediction
/// error is measured on position, which is what players see.
#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub struct KinematicState {
    pub position: [f32; 3],
    pub velocity: [f32; 3],
}

impl KinematicState {
    #[must_use]
    pub fn distance_to(&self, other: &KinematicState) -> f32 {
        let dx = self.position[0] - other.position[0];
        let dy = self.position[1] - other.position[1];
        let dz = self.position[2] - other.position[2];
        (dx * dx + dy * dy + dz * dz).sqrt()
    }
}

/// Ring of recent inputs keyed by tick. Capacity bounds how far
/// back reconciliation can replay; inputs older than the ring
/// are dropped and the reconciler reports the gap instead of
/// silently mispredicting.
#[derive(Debug, Clone)]
pub struct InputRing {
    capacity: usize,
    entries: BTreeMap<u64, PlayerInput>,
    newest_tick: Option<u64>,
}

impl InputRing {
    pub fn new(capacity: usize) -> NetResult<Self> {
        if capacity == 0 {
            return Err(NetError("input ring capacity must be > 0"));
        }
        Ok(Self {
            capacity,
            entries: BTreeMap::new(),
            newest_tick: None,
        })
    }

    /// Records the input for `tick`, evicting the oldest entries
    /// beyond capacity. Recording an old tick (already evicted
    /// range) is ignored.
    pub fn record(&mut self, tick: u64, input: PlayerInput) {
        if let Some(newest) = self.newest_tick {
            if tick + (self.capacity as u64) <= newest {
                return;
            }
        }
        self.entries.insert(tick, input);
        self.newest_tick = Some(self.newest_tick.map_or(tick, |n| n.max(tick)));
        while self.entries.len() > self.capacity {
            let oldest = *self.entries.keys().next().unwrap();
            self.entries.remove(&oldest);
        }
    }

    #[must_use]
    pub fn get(&self, tick: u64) -> Option<PlayerInput> {
        self.entries.get(&tick).copied()
    }

    /// Inputs with tick in `(after_tick, up_to_tick]`, ascending —
    /// exactly the replay set for reconciliation against an
    /// authoritative state at `after_tick`.
    #[must_use]
    pub fn inputs_after(&self, after_tick: u64, up_to_tick: u64) -> Vec<(u64, PlayerInput)> {
        self.entries
            .range((after_tick + 1)..=up_to_tick)
            .map(|(&tick, &input)| (tick, input))
            .collect()
    }

    /// Drops inputs at or before `tick` (acknowledged by the
    /// server; they will never need replay again).
    pub fn acknowledge(&mut self, tick: u64) {
        self.entries.retain(|&t, _| t > tick);
    }

    #[must_use]
    pub fn len(&self) -> usize {
        self.entries.len()
    }

    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    #[must_use]
    pub fn oldest_tick(&self) -> Option<u64> {
        self.entries.keys().next().copied()
    }

    #[must_use]
    pub fn newest_tick(&self) -> Option<u64> {
        self.newest_tick
    }
}

/// Outcome of one reconciliation, for telemetry and smoothing.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ReconciliationReport {
    /// Tick of the authoritative state reconciled against.
    pub server_tick: u64,
    /// Distance between predicted and authoritative position at
    /// `server_tick`, metres. Zero = prediction was exact.
    pub prediction_error: f32,
    /// Inputs replayed after the rewind.
    pub replayed_inputs: usize,
    /// True when some inputs needed for replay had already been
    /// evicted from the ring (prediction window too small for
    /// the round trip); the state then snaps to authoritative +
    /// whatever replay was possible.
    pub had_gap: bool,
    /// Visual correction offset: where the rendered entity was
    /// minus where the corrected simulation now is. Games decay
    /// this offset over ~100 ms instead of snapping.
    pub visual_offset: [f32; 3],
}

/// Client prediction + reconciliation state machine.
///
/// Usage per local tick: [`Reconciler::predict`] with the tick's
/// input and the game's movement function. On each authoritative
/// snapshot for the local entity: [`Reconciler::reconcile`].
/// Rendered position = [`Reconciler::render_position`], which
/// adds the decaying visual offset to the simulated position.
#[derive(Debug, Clone)]
pub struct Reconciler {
    inputs: InputRing,
    /// Predicted state history by tick, for error measurement.
    history: BTreeMap<u64, KinematicState>,
    history_capacity: usize,
    current_tick: u64,
    state: KinematicState,
    visual_offset: [f32; 3],
    /// Error statistics over all reconciliations.
    reconciliations: u64,
    total_error: f64,
    max_error: f32,
    gap_count: u64,
}

impl Reconciler {
    pub fn new(capacity: usize, initial: KinematicState) -> NetResult<Self> {
        Ok(Self {
            inputs: InputRing::new(capacity)?,
            history: BTreeMap::new(),
            history_capacity: capacity,
            current_tick: 0,
            state: initial,
            visual_offset: [0.0; 3],
            reconciliations: 0,
            total_error: 0.0,
            max_error: 0.0,
            gap_count: 0,
        })
    }

    #[must_use]
    pub fn state(&self) -> KinematicState {
        self.state
    }

    #[must_use]
    pub fn current_tick(&self) -> u64 {
        self.current_tick
    }

    /// Simulated position plus the decaying visual offset.
    #[must_use]
    pub fn render_position(&self) -> [f32; 3] {
        [
            self.state.position[0] + self.visual_offset[0],
            self.state.position[1] + self.visual_offset[1],
            self.state.position[2] + self.visual_offset[2],
        ]
    }

    #[must_use]
    pub fn visual_offset(&self) -> [f32; 3] {
        self.visual_offset
    }

    /// Decays the visual offset toward zero by `factor` in
    /// `[0, 1]` per call (games call once per render frame with
    /// a frame-rate independent factor).
    pub fn decay_visual_offset(&mut self, factor: f32) {
        let keep = (1.0 - factor).clamp(0.0, 1.0);
        for component in &mut self.visual_offset {
            *component *= keep;
            if component.abs() < 1e-5 {
                *component = 0.0;
            }
        }
    }

    /// Advances prediction one tick: records the input, applies
    /// the game's movement function, stores the predicted state.
    pub fn predict<F: FnMut(KinematicState, PlayerInput, u64) -> KinematicState>(
        &mut self,
        tick: u64,
        input: PlayerInput,
        mut movement: F,
    ) {
        self.inputs.record(tick, input);
        self.state = movement(self.state, input, tick);
        self.current_tick = tick;
        self.history.insert(tick, self.state);
        while self.history.len() > self.history_capacity {
            let oldest = *self.history.keys().next().unwrap();
            self.history.remove(&oldest);
        }
    }

    /// Reconciles against the authoritative state at
    /// `server_tick`: measures error, rewinds, replays later
    /// inputs, and folds the correction into the visual offset.
    /// Authoritative states older than the history or newer than
    /// prediction are handled explicitly (see report fields).
    pub fn reconcile<F: FnMut(KinematicState, PlayerInput, u64) -> KinematicState>(
        &mut self,
        server_tick: u64,
        authoritative: KinematicState,
        mut movement: F,
    ) -> ReconciliationReport {
        let render_before = self.render_position();
        let prediction_error = self
            .history
            .get(&server_tick)
            .map_or(0.0, |predicted| predicted.distance_to(&authoritative));

        let replay = self.inputs.inputs_after(server_tick, self.current_tick);
        let expected = self.current_tick.saturating_sub(server_tick) as usize;
        let had_gap = replay.len() < expected;

        let mut state = authoritative;
        for (tick, input) in &replay {
            state = movement(state, *input, *tick);
            self.history.insert(*tick, state);
        }
        self.state = state;
        self.inputs.acknowledge(server_tick);
        self.history.retain(|&tick, _| tick > server_tick);

        // Visual offset keeps the rendered entity where it was;
        // decay_visual_offset then glides it to the corrected
        // simulation position.
        let render_after = self.state.position;
        self.visual_offset = [
            render_before[0] - render_after[0],
            render_before[1] - render_after[1],
            render_before[2] - render_after[2],
        ];

        self.reconciliations += 1;
        self.total_error += f64::from(prediction_error);
        self.max_error = self.max_error.max(prediction_error);
        if had_gap {
            self.gap_count += 1;
        }
        ReconciliationReport {
            server_tick,
            prediction_error,
            replayed_inputs: replay.len(),
            had_gap,
            visual_offset: self.visual_offset,
        }
    }

    /// Mean prediction error over all reconciliations, metres.
    #[must_use]
    pub fn mean_prediction_error(&self) -> f32 {
        if self.reconciliations == 0 {
            0.0
        } else {
            (self.total_error / self.reconciliations as f64) as f32
        }
    }

    #[must_use]
    pub fn max_prediction_error(&self) -> f32 {
        self.max_error
    }

    #[must_use]
    pub fn reconciliation_count(&self) -> u64 {
        self.reconciliations
    }

    #[must_use]
    pub fn gap_count(&self) -> u64 {
        self.gap_count
    }
}

/// Per-entity position history for lag compensation. The server
/// records every entity's position each tick; a hitscan query
/// from a client with view tick T samples targets at T, so
/// shots land where the shooter saw them. Sampling interpolates
/// linearly between recorded ticks and clamps at the ends.
#[derive(Debug, Clone)]
pub struct RewindBuffer {
    capacity_ticks: usize,
    history: BTreeMap<u32, BTreeMap<u64, [f32; 3]>>,
    newest_tick: u64,
}

impl RewindBuffer {
    pub fn new(capacity_ticks: usize) -> NetResult<Self> {
        if capacity_ticks == 0 {
            return Err(NetError("rewind capacity must be > 0"));
        }
        Ok(Self {
            capacity_ticks,
            history: BTreeMap::new(),
            newest_tick: 0,
        })
    }

    pub fn record(&mut self, entity: u32, tick: u64, position: [f32; 3]) {
        self.newest_tick = self.newest_tick.max(tick);
        let entries = self.history.entry(entity).or_default();
        entries.insert(tick, position);
        let capacity = self.capacity_ticks as u64;
        let newest = self.newest_tick;
        entries.retain(|&t, _| t + capacity > newest);
    }

    pub fn forget(&mut self, entity: u32) {
        self.history.remove(&entity);
    }

    /// Position at fractional tick `at_tick`, interpolated
    /// between the bracketing records, clamped to the recorded
    /// range. `None` when the entity has no history.
    #[must_use]
    pub fn sample(&self, entity: u32, at_tick: f64) -> Option<[f32; 3]> {
        let entries = self.history.get(&entity)?;
        if entries.is_empty() {
            return None;
        }
        let first_tick = *entries.keys().next().unwrap();
        let last_tick = *entries.keys().next_back().unwrap();
        if at_tick <= first_tick as f64 {
            return entries.get(&first_tick).copied();
        }
        if at_tick >= last_tick as f64 {
            return entries.get(&last_tick).copied();
        }
        let lower_tick = at_tick.floor() as u64;
        // Bracketing records (history may have gaps if the entity
        // was not recorded every tick).
        let (&t0, &p0) = entries.range(..=lower_tick).next_back()?;
        let (&t1, &p1) = entries.range((lower_tick + 1)..).next()?;
        if t0 == t1 {
            return Some(p0);
        }
        let alpha = ((at_tick - t0 as f64) / (t1 - t0) as f64) as f32;
        Some([
            p0[0] + (p1[0] - p0[0]) * alpha,
            p0[1] + (p1[1] - p0[1]) * alpha,
            p0[2] + (p1[2] - p0[2]) * alpha,
        ])
    }

    #[must_use]
    pub fn entity_count(&self) -> usize {
        self.history.len()
    }

    /// Oldest tick still sampleable (newest - capacity).
    #[must_use]
    pub fn oldest_tick(&self) -> u64 {
        self.newest_tick.saturating_sub(self.capacity_ticks as u64)
    }
}

/// Bandwidth-budgeted replication scheduling. Each entity has a
/// relevance weight (distance, visibility, importance — game
/// computed) and an encoded size; every tick each entity
/// accumulates `relevance` priority, and the scheduler spends
/// the byte budget on the highest accumulated priorities,
/// resetting what it spends. Starvation is impossible for any
/// entity with positive relevance: its priority grows without
/// bound until it wins a slot.
#[derive(Debug, Clone)]
pub struct PriorityAccumulator {
    entities: BTreeMap<u32, EntityPriority>,
    total_sent: u64,
    total_bytes: u64,
}

#[derive(Debug, Clone, Copy)]
struct EntityPriority {
    relevance: f32,
    encoded_bytes: usize,
    accumulated: f64,
    last_sent_tick: Option<u64>,
}

impl Default for PriorityAccumulator {
    fn default() -> Self {
        Self::new()
    }
}

impl PriorityAccumulator {
    #[must_use]
    pub fn new() -> Self {
        Self {
            entities: BTreeMap::new(),
            total_sent: 0,
            total_bytes: 0,
        }
    }

    /// Registers or updates an entity's relevance and encoded
    /// size. Accumulated priority is preserved across updates.
    pub fn upsert(&mut self, entity: u32, relevance: f32, encoded_bytes: usize) {
        let entry = self.entities.entry(entity).or_insert(EntityPriority {
            relevance: 0.0,
            encoded_bytes: 0,
            accumulated: 0.0,
            last_sent_tick: None,
        });
        entry.relevance = relevance.max(0.0);
        entry.encoded_bytes = encoded_bytes.max(1);
    }

    pub fn remove(&mut self, entity: u32) {
        self.entities.remove(&entity);
    }

    /// One scheduling tick: accumulates relevance into priority,
    /// then greedily sends highest-priority entities while the
    /// byte budget lasts. Returns entity ids to replicate now,
    /// in priority order. Ties break by entity id (deterministic).
    pub fn schedule(&mut self, tick: u64, byte_budget: usize) -> Vec<u32> {
        for entry in self.entities.values_mut() {
            entry.accumulated += f64::from(entry.relevance);
        }
        let mut order: Vec<u32> = self.entities.keys().copied().collect();
        order.sort_by(|a, b| {
            let pa = self.entities[a].accumulated;
            let pb = self.entities[b].accumulated;
            pb.partial_cmp(&pa)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then(a.cmp(b))
        });
        let mut sent = Vec::new();
        let mut remaining = byte_budget;
        for entity in order {
            let entry = self.entities.get_mut(&entity).unwrap();
            if entry.encoded_bytes <= remaining {
                remaining -= entry.encoded_bytes;
                entry.accumulated = 0.0;
                entry.last_sent_tick = Some(tick);
                sent.push(entity);
                self.total_sent += 1;
                self.total_bytes += entry.encoded_bytes as u64;
            }
        }
        sent
    }

    /// Ticks since the entity was last sent, if ever.
    #[must_use]
    pub fn staleness(&self, entity: u32, tick: u64) -> Option<u64> {
        self.entities
            .get(&entity)
            .and_then(|entry| entry.last_sent_tick)
            .map(|sent| tick.saturating_sub(sent))
    }

    #[must_use]
    pub fn accumulated_priority(&self, entity: u32) -> f64 {
        self.entities
            .get(&entity)
            .map_or(0.0, |entry| entry.accumulated)
    }

    #[must_use]
    pub fn entity_count(&self) -> usize {
        self.entities.len()
    }

    #[must_use]
    pub fn total_sent(&self) -> u64 {
        self.total_sent
    }

    #[must_use]
    pub fn total_bytes(&self) -> u64 {
        self.total_bytes
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn input(x: f32) -> PlayerInput {
        PlayerInput {
            move_axes: [x, 0.0],
            look_delta: [0.0, 0.0],
            buttons: 0,
        }
    }

    /// Toy movement: velocity = input * speed, position += v*dt.
    fn movement(state: KinematicState, input: PlayerInput, _tick: u64) -> KinematicState {
        let velocity = [input.move_axes[0] * 6.0, 0.0, input.move_axes[1] * 6.0];
        KinematicState {
            position: [
                state.position[0] + velocity[0] / 60.0,
                state.position[1],
                state.position[2] + velocity[2] / 60.0,
            ],
            velocity,
        }
    }

    #[test]
    fn input_ring_eviction_and_ack() {
        let mut ring = InputRing::new(4).unwrap();
        for tick in 0..10 {
            ring.record(tick, input(tick as f32));
        }
        assert_eq!(ring.len(), 4);
        assert_eq!(ring.oldest_tick(), Some(6));
        assert!(ring.get(5).is_none());
        assert_eq!(ring.inputs_after(7, 9).len(), 2);
        ring.acknowledge(8);
        assert_eq!(ring.len(), 1);
        assert!(InputRing::new(0).is_err());
    }

    #[test]
    fn perfect_prediction_reconciles_to_zero_error() {
        let mut reconciler = Reconciler::new(128, KinematicState::default()).unwrap();
        // Client predicts 30 ticks; server simulates identically.
        let mut server = KinematicState::default();
        for tick in 1..=30 {
            reconciler.predict(tick, input(1.0), movement);
            server = movement(server, input(1.0), tick);
        }
        // Authoritative state from tick 20 (10 ticks of latency).
        let mut server_at_20 = KinematicState::default();
        for tick in 1..=20 {
            server_at_20 = movement(server_at_20, input(1.0), tick);
        }
        let report = reconciler.reconcile(20, server_at_20, movement);
        assert_eq!(report.prediction_error, 0.0);
        assert_eq!(report.replayed_inputs, 10);
        assert!(!report.had_gap);
        assert_eq!(reconciler.state().position, server.position);
        assert_eq!(reconciler.visual_offset(), [0.0, 0.0, 0.0]);
    }

    #[test]
    fn misprediction_corrects_and_smooths() {
        let mut reconciler = Reconciler::new(128, KinematicState::default()).unwrap();
        for tick in 1..=30 {
            reconciler.predict(tick, input(1.0), movement);
        }
        let predicted_render = reconciler.render_position();
        // Server says the player was blocked at x=1.0 at tick 20.
        let authoritative = KinematicState {
            position: [1.0, 0.0, 0.0],
            velocity: [0.0, 0.0, 0.0],
        };
        let report = reconciler.reconcile(20, authoritative, movement);
        assert!(report.prediction_error > 0.5);
        // Rendered position does not snap.
        assert_eq!(reconciler.render_position(), predicted_render);
        // Offset decays to the corrected position.
        for _ in 0..100 {
            reconciler.decay_visual_offset(0.2);
        }
        let rendered = reconciler.render_position();
        let simulated = reconciler.state().position;
        assert!((rendered[0] - simulated[0]).abs() < 0.01);
        assert!(reconciler.mean_prediction_error() > 0.0);
        assert_eq!(reconciler.reconciliation_count(), 1);
    }

    #[test]
    fn reconciliation_gap_is_reported() {
        // Tiny ring, long latency: replay inputs evicted.
        let mut reconciler = Reconciler::new(4, KinematicState::default()).unwrap();
        for tick in 1..=30 {
            reconciler.predict(tick, input(1.0), movement);
        }
        let report = reconciler.reconcile(10, KinematicState::default(), movement);
        assert!(report.had_gap);
        assert_eq!(reconciler.gap_count(), 1);
    }

    #[test]
    fn rewind_buffer_interpolates() {
        let mut buffer = RewindBuffer::new(64).unwrap();
        for tick in 0..=10u64 {
            buffer.record(7, tick, [tick as f32, 0.0, 0.0]);
        }
        assert_eq!(buffer.sample(7, 5.0), Some([5.0, 0.0, 0.0]));
        assert_eq!(buffer.sample(7, 5.5), Some([5.5, 0.0, 0.0]));
        // Clamped at both ends.
        assert_eq!(buffer.sample(7, -3.0), Some([0.0, 0.0, 0.0]));
        assert_eq!(buffer.sample(7, 99.0), Some([10.0, 0.0, 0.0]));
        assert!(buffer.sample(8, 5.0).is_none());
        buffer.forget(7);
        assert!(buffer.sample(7, 5.0).is_none());
        // Capacity evicts old ticks.
        let mut small = RewindBuffer::new(4).unwrap();
        for tick in 0..20u64 {
            small.record(1, tick, [tick as f32, 0.0, 0.0]);
        }
        assert_eq!(small.sample(1, 0.0), Some([16.0, 0.0, 0.0]));
    }

    #[test]
    fn priority_scheduler_respects_budget_and_starvation() {
        let mut scheduler = PriorityAccumulator::new();
        scheduler.upsert(1, 10.0, 100); // important, big
        scheduler.upsert(2, 1.0, 10); // minor, small
        scheduler.upsert(3, 0.1, 10); // barely relevant
                                      // Budget fits only one small entity per tick.
        let mut sent_counts = [0u32; 4];
        for tick in 0..100 {
            let sent = scheduler.schedule(tick, 10);
            assert!(sent.len() <= 1);
            for entity in sent {
                sent_counts[entity as usize] += 1;
            }
        }
        // Entity 1 (100 bytes) never fits a 10-byte budget; the
        // others share, with 2 ahead of 3 but 3 not starved.
        assert_eq!(sent_counts[1], 0);
        assert!(sent_counts[2] > sent_counts[3]);
        assert!(sent_counts[3] > 0, "low relevance must not starve");
        // Bigger budget: important entity goes first.
        let mut scheduler = PriorityAccumulator::new();
        scheduler.upsert(1, 10.0, 100);
        scheduler.upsert(2, 1.0, 10);
        let sent = scheduler.schedule(0, 100);
        assert_eq!(sent, vec![1]);
        assert_eq!(scheduler.staleness(1, 5), Some(5));
        assert_eq!(scheduler.total_bytes(), 100);
    }
}

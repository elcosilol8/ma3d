//! Entity snapshot replication: delta encoding against an
//! acknowledged baseline, plus the client-side interpolation buffer
//! that turns 20 Hz snapshots into smooth 60+ Hz motion.
//!
//! Model (the standard authoritative-server shape):
//!
//! - The server holds a full [`Snapshot`] per tick: entity id ->
//!   quantized position/velocity + state flags.
//! - [`encode_delta`] diffs the current snapshot against the last
//!   baseline the client acknowledged. Unchanged entities cost zero
//!   bytes; changed ones send a field mask and zigzag-varint deltas
//!   of quantized coordinates; spawns and despawns are explicit.
//! - [`apply_delta`] reconstructs the full snapshot on the client,
//!   verifying the baseline tick so a delta against the wrong
//!   baseline is a typed error, never silent corruption.
//! - [`InterpolationBuffer`] keeps recent snapshots and samples
//!   entity positions at render time (linear between snapshots,
//!   clamped extrapolation past the newest), the other half of
//!   making replication look smooth.
//!
//! Quantization: positions snap to a 1/256 m grid by default
//! (~4 mm), velocities to 1/64 m/s. The step is a constructor
//! parameter of the codec functions, shared by both sides.

use super::{NetError, NetResult};
use std::collections::BTreeMap;

/// One replicated entity. Positions/velocities are world-space
/// floats; quantization happens only on the wire.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct EntityState {
    pub position: [f32; 3],
    pub velocity: [f32; 3],
    /// Game-defined state bits (grounded, firing, team, ...).
    pub flags: u32,
    /// Game-defined scalar (health, ammo, charge), quantized to
    /// 1/16 on the wire.
    pub scalar: f32,
}

impl Default for EntityState {
    fn default() -> Self {
        Self {
            position: [0.0; 3],
            velocity: [0.0; 3],
            flags: 0,
            scalar: 0.0,
        }
    }
}

/// Full world state at one tick.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct Snapshot {
    pub tick: u64,
    pub entities: BTreeMap<u32, EntityState>,
}

impl Snapshot {
    #[must_use]
    pub fn new(tick: u64) -> Self {
        Self {
            tick,
            entities: BTreeMap::new(),
        }
    }
}

/// Quantization steps shared by encoder and decoder.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Quantization {
    pub position_step: f32,
    pub velocity_step: f32,
    pub scalar_step: f32,
}

impl Default for Quantization {
    fn default() -> Self {
        Self {
            position_step: 1.0 / 256.0,
            velocity_step: 1.0 / 64.0,
            scalar_step: 1.0 / 16.0,
        }
    }
}

impl Quantization {
    fn validate(&self) -> NetResult<()> {
        for step in [self.position_step, self.velocity_step, self.scalar_step] {
            if !step.is_finite() || step <= 0.0 {
                return Err(NetError("quantization steps must be > 0"));
            }
        }
        Ok(())
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct QuantizedState {
    position: [i64; 3],
    velocity: [i64; 3],
    flags: u32,
    scalar: i64,
}

fn quantize(state: &EntityState, q: &Quantization) -> QuantizedState {
    let quantize3 = |values: [f32; 3], step: f32| {
        [
            (f64::from(values[0]) / f64::from(step)).round() as i64,
            (f64::from(values[1]) / f64::from(step)).round() as i64,
            (f64::from(values[2]) / f64::from(step)).round() as i64,
        ]
    };
    QuantizedState {
        position: quantize3(state.position, q.position_step),
        velocity: quantize3(state.velocity, q.velocity_step),
        flags: state.flags,
        scalar: (f64::from(state.scalar) / f64::from(q.scalar_step)).round() as i64,
    }
}

fn dequantize(state: &QuantizedState, q: &Quantization) -> EntityState {
    let dequantize3 = |values: [i64; 3], step: f32| {
        [
            (values[0] as f64 * f64::from(step)) as f32,
            (values[1] as f64 * f64::from(step)) as f32,
            (values[2] as f64 * f64::from(step)) as f32,
        ]
    };
    EntityState {
        position: dequantize3(state.position, q.position_step),
        velocity: dequantize3(state.velocity, q.velocity_step),
        flags: state.flags,
        scalar: (state.scalar as f64 * f64::from(q.scalar_step)) as f32,
    }
}

// Local zigzag-varint helpers (net stays dependency-free).
fn write_uvarint(out: &mut Vec<u8>, mut value: u64) {
    loop {
        let low = (value & 0x7F) as u8;
        value >>= 7;
        if value == 0 {
            out.push(low);
            return;
        }
        out.push(low | 0x80);
    }
}

fn write_svarint(out: &mut Vec<u8>, value: i64) {
    write_uvarint(out, ((value << 1) ^ (value >> 63)) as u64);
}

fn read_uvarint(bytes: &[u8], cursor: &mut usize) -> NetResult<u64> {
    let mut result = 0u64;
    let mut shift = 0u32;
    loop {
        let byte = *bytes
            .get(*cursor)
            .ok_or(NetError("snapshot delta truncated"))?;
        *cursor += 1;
        if shift >= 64 {
            return Err(NetError("snapshot varint too large"));
        }
        result |= u64::from(byte & 0x7F) << shift;
        if byte & 0x80 == 0 {
            return Ok(result);
        }
        shift += 7;
    }
}

fn read_svarint(bytes: &[u8], cursor: &mut usize) -> NetResult<i64> {
    let value = read_uvarint(bytes, cursor)?;
    Ok(((value >> 1) as i64) ^ -((value & 1) as i64))
}

// Field mask bits.
const FIELD_POSITION: u8 = 1;
const FIELD_VELOCITY: u8 = 2;
const FIELD_FLAGS: u8 = 4;
const FIELD_SCALAR: u8 = 8;

/// Encodes `current` as a delta against `baseline` (which may be an
/// empty snapshot at tick 0 for a full update). Wire layout:
/// `uvarint tick, uvarint baseline_tick, uvarint despawn_count,
/// despawn ids (delta-coded), uvarint update_count, per update:
/// id delta, field mask, masked fields (deltas vs baseline, or
/// absolute for spawns)`.
pub fn encode_delta(
    baseline: &Snapshot,
    current: &Snapshot,
    quantization: &Quantization,
) -> NetResult<Vec<u8>> {
    quantization.validate()?;
    let mut out = Vec::new();
    write_uvarint(&mut out, current.tick);
    write_uvarint(&mut out, baseline.tick);
    // Despawns.
    let despawns: Vec<u32> = baseline
        .entities
        .keys()
        .filter(|id| !current.entities.contains_key(id))
        .copied()
        .collect();
    write_uvarint(&mut out, despawns.len() as u64);
    let mut previous_id = 0u64;
    for id in &despawns {
        write_uvarint(&mut out, u64::from(*id) - previous_id);
        previous_id = u64::from(*id);
    }
    // Updates: spawns + changed entities. BTreeMap iteration is
    // ascending id, so id deltas are non-negative.
    let mut updates: Vec<(u32, QuantizedState, Option<QuantizedState>)> = Vec::new();
    for (id, state) in &current.entities {
        let quantized = quantize(state, quantization);
        match baseline.entities.get(id) {
            None => updates.push((*id, quantized, None)),
            Some(base) => {
                let base_quantized = quantize(base, quantization);
                if base_quantized != quantized {
                    updates.push((*id, quantized, Some(base_quantized)));
                }
            }
        }
    }
    write_uvarint(&mut out, updates.len() as u64);
    let mut previous_id = 0u64;
    for (id, quantized, base) in &updates {
        write_uvarint(&mut out, u64::from(*id) - previous_id);
        previous_id = u64::from(*id);
        let zero = QuantizedState {
            position: [0; 3],
            velocity: [0; 3],
            flags: 0,
            scalar: 0,
        };
        let base = base.unwrap_or(zero);
        let is_spawn = base == zero && !baseline.entities.contains_key(id);
        let mut mask = 0u8;
        if is_spawn || quantized.position != base.position {
            mask |= FIELD_POSITION;
        }
        if is_spawn || quantized.velocity != base.velocity {
            mask |= FIELD_VELOCITY;
        }
        if is_spawn || quantized.flags != base.flags {
            mask |= FIELD_FLAGS;
        }
        if is_spawn || quantized.scalar != base.scalar {
            mask |= FIELD_SCALAR;
        }
        out.push(mask);
        if mask & FIELD_POSITION != 0 {
            for axis in 0..3 {
                write_svarint(&mut out, quantized.position[axis] - base.position[axis]);
            }
        }
        if mask & FIELD_VELOCITY != 0 {
            for axis in 0..3 {
                write_svarint(&mut out, quantized.velocity[axis] - base.velocity[axis]);
            }
        }
        if mask & FIELD_FLAGS != 0 {
            write_uvarint(&mut out, u64::from(quantized.flags ^ base.flags));
        }
        if mask & FIELD_SCALAR != 0 {
            write_svarint(&mut out, quantized.scalar - base.scalar);
        }
    }
    Ok(out)
}

/// Applies a delta to `baseline`, producing the new snapshot.
/// Fails when the delta was encoded against a different baseline
/// tick than the one supplied.
pub fn apply_delta(
    baseline: &Snapshot,
    delta: &[u8],
    quantization: &Quantization,
) -> NetResult<Snapshot> {
    quantization.validate()?;
    let mut cursor = 0usize;
    let tick = read_uvarint(delta, &mut cursor)?;
    let baseline_tick = read_uvarint(delta, &mut cursor)?;
    if baseline_tick != baseline.tick {
        return Err(NetError("snapshot delta baseline tick mismatch"));
    }
    let mut entities: BTreeMap<u32, QuantizedState> = baseline
        .entities
        .iter()
        .map(|(id, state)| (*id, quantize(state, quantization)))
        .collect();
    let despawn_count = read_uvarint(delta, &mut cursor)? as usize;
    let mut previous_id = 0u64;
    for _ in 0..despawn_count {
        previous_id += read_uvarint(delta, &mut cursor)?;
        entities.remove(&(previous_id as u32));
    }
    let update_count = read_uvarint(delta, &mut cursor)? as usize;
    if update_count > delta.len() + 1 {
        return Err(NetError("snapshot delta update count implausible"));
    }
    let mut previous_id = 0u64;
    for _ in 0..update_count {
        previous_id += read_uvarint(delta, &mut cursor)?;
        let id = previous_id as u32;
        let mask = *delta
            .get(cursor)
            .ok_or(NetError("snapshot delta truncated"))?;
        cursor += 1;
        let mut state = entities.get(&id).copied().unwrap_or(QuantizedState {
            position: [0; 3],
            velocity: [0; 3],
            flags: 0,
            scalar: 0,
        });
        if mask & FIELD_POSITION != 0 {
            for component in &mut state.position {
                *component += read_svarint(delta, &mut cursor)?;
            }
        }
        if mask & FIELD_VELOCITY != 0 {
            for component in &mut state.velocity {
                *component += read_svarint(delta, &mut cursor)?;
            }
        }
        if mask & FIELD_FLAGS != 0 {
            state.flags ^= read_uvarint(delta, &mut cursor)? as u32;
        }
        if mask & FIELD_SCALAR != 0 {
            state.scalar += read_svarint(delta, &mut cursor)?;
        }
        entities.insert(id, state);
    }
    Ok(Snapshot {
        tick,
        entities: entities
            .into_iter()
            .map(|(id, state)| (id, dequantize(&state, quantization)))
            .collect(),
    })
}

/// Client-side snapshot interpolation: keeps the newest few
/// snapshots and samples smooth positions at render time.
#[derive(Debug, Clone)]
pub struct InterpolationBuffer {
    snapshots: Vec<Snapshot>,
    capacity: usize,
    /// Max seconds to extrapolate past the newest snapshot using
    /// velocity before clamping (packet-loss ride-through).
    pub max_extrapolation_seconds: f64,
}

impl InterpolationBuffer {
    pub fn new(capacity: usize) -> NetResult<Self> {
        if capacity < 2 {
            return Err(NetError("interpolation buffer capacity must be >= 2"));
        }
        Ok(Self {
            snapshots: Vec::new(),
            capacity,
            max_extrapolation_seconds: 0.25,
        })
    }

    /// Adds a snapshot (ticks must increase; stale ones are dropped).
    /// Returns true when accepted.
    pub fn push(&mut self, snapshot: Snapshot) -> bool {
        if let Some(last) = self.snapshots.last() {
            if snapshot.tick <= last.tick {
                return false;
            }
        }
        self.snapshots.push(snapshot);
        while self.snapshots.len() > self.capacity {
            self.snapshots.remove(0);
        }
        true
    }

    #[must_use]
    pub fn len(&self) -> usize {
        self.snapshots.len()
    }

    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.snapshots.is_empty()
    }

    #[must_use]
    pub fn newest_tick(&self) -> Option<u64> {
        self.snapshots.last().map(|snapshot| snapshot.tick)
    }

    /// Samples entity `id` at fractional tick `at_tick`
    /// (tick + fraction between snapshots). Linear interpolation
    /// between the bracketing snapshots; before the oldest, the
    /// oldest state; past the newest, velocity extrapolation
    /// clamped to `max_extrapolation_seconds` worth of ticks given
    /// `ticks_per_second`. `None` when the entity is absent from
    /// the bracketing snapshots (spawn/despawn edge: the present
    /// side wins when only one side has it).
    #[must_use]
    pub fn sample(&self, id: u32, at_tick: f64, ticks_per_second: f64) -> Option<EntityState> {
        if self.snapshots.is_empty() || !at_tick.is_finite() {
            return None;
        }
        let first = &self.snapshots[0];
        if at_tick <= first.tick as f64 {
            return first.entities.get(&id).copied();
        }
        let last = &self.snapshots[self.snapshots.len() - 1];
        if at_tick >= last.tick as f64 {
            let state = last.entities.get(&id).copied()?;
            if ticks_per_second <= 0.0 {
                return Some(state);
            }
            let ahead_ticks =
                (at_tick - last.tick as f64).min(self.max_extrapolation_seconds * ticks_per_second);
            let ahead_seconds = (ahead_ticks / ticks_per_second) as f32;
            let mut extrapolated = state;
            for axis in 0..3 {
                extrapolated.position[axis] += state.velocity[axis] * ahead_seconds;
            }
            return Some(extrapolated);
        }
        // Find bracketing pair.
        let mut index = 0usize;
        while index + 1 < self.snapshots.len() && (self.snapshots[index + 1].tick as f64) < at_tick
        {
            index += 1;
        }
        let a = &self.snapshots[index];
        let b = &self.snapshots[index + 1];
        let span = (b.tick - a.tick) as f64;
        let t = if span > 0.0 {
            ((at_tick - a.tick as f64) / span) as f32
        } else {
            0.0
        };
        match (a.entities.get(&id), b.entities.get(&id)) {
            (Some(state_a), Some(state_b)) => {
                let mut out = *state_b;
                for axis in 0..3 {
                    out.position[axis] = state_a.position[axis]
                        + (state_b.position[axis] - state_a.position[axis]) * t;
                    out.velocity[axis] = state_a.velocity[axis]
                        + (state_b.velocity[axis] - state_a.velocity[axis]) * t;
                }
                out.scalar = state_a.scalar + (state_b.scalar - state_a.scalar) * t;
                Some(out)
            }
            (Some(state), None) | (None, Some(state)) => Some(*state),
            (None, None) => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn snapshot(tick: u64, count: u32, offset: f32) -> Snapshot {
        let mut snapshot = Snapshot::new(tick);
        for id in 0..count {
            snapshot.entities.insert(
                id,
                EntityState {
                    position: [id as f32 + offset, offset * 0.5, 0.0],
                    velocity: [1.0, 0.0, 0.0],
                    flags: id % 4,
                    scalar: 100.0 - id as f32,
                },
            );
        }
        snapshot
    }

    #[test]
    fn delta_round_trip_spawn_change_despawn() {
        let q = Quantization::default();
        let baseline = snapshot(10, 100, 0.0);
        let mut current = snapshot(11, 100, 0.05);
        current.entities.remove(&7);
        current.entities.remove(&8);
        current.entities.insert(
            500,
            EntityState {
                position: [9.0, 9.0, 9.0],
                velocity: [0.0, 1.0, 0.0],
                flags: 3,
                scalar: 42.0,
            },
        );
        let delta = encode_delta(&baseline, &current, &q).unwrap();
        let restored = apply_delta(&baseline, &delta, &q).unwrap();
        assert_eq!(restored.tick, 11);
        assert_eq!(restored.entities.len(), current.entities.len());
        assert!(!restored.entities.contains_key(&7));
        for (id, state) in &current.entities {
            let got = restored.entities[id];
            for axis in 0..3 {
                assert!(
                    (got.position[axis] - state.position[axis]).abs() <= q.position_step,
                    "entity {id} axis {axis}"
                );
            }
            assert_eq!(got.flags, state.flags);
        }
        // Wrong baseline is a typed error.
        assert!(apply_delta(&snapshot(9, 100, 0.0), &delta, &q).is_err());
        // Truncated delta errors, never panics.
        assert!(apply_delta(&baseline, &delta[..delta.len() / 2], &q).is_err());
    }

    #[test]
    fn unchanged_snapshot_delta_is_tiny() {
        let q = Quantization::default();
        let baseline = snapshot(10, 1_000, 0.0);
        let current = snapshot(11, 1_000, 0.0);
        let delta = encode_delta(&baseline, &current, &q).unwrap();
        assert!(delta.len() < 16, "delta {} bytes", delta.len());
        // Small movement of all entities stays compact vs full state
        // (1000 entities * ~40 bytes raw).
        let moved = snapshot(11, 1_000, 0.02);
        let delta = encode_delta(&baseline, &moved, &q).unwrap();
        assert!(delta.len() < 8_000, "moved delta {} bytes", delta.len());
    }

    #[test]
    fn full_update_from_empty_baseline() {
        let q = Quantization::default();
        let empty = Snapshot::new(0);
        let current = snapshot(1, 50, 1.0);
        let delta = encode_delta(&empty, &current, &q).unwrap();
        let restored = apply_delta(&empty, &delta, &q).unwrap();
        assert_eq!(restored.entities.len(), 50);
    }

    #[test]
    fn interpolation_between_and_beyond_snapshots() {
        let mut buffer = InterpolationBuffer::new(4).unwrap();
        assert!(buffer.push(snapshot(10, 5, 0.0)));
        assert!(buffer.push(snapshot(12, 5, 2.0)));
        assert!(!buffer.push(snapshot(11, 5, 1.0)), "stale tick accepted");
        // Entity 0: x 0 -> 2 over ticks 10..12; at 11 expect x=1.
        let mid = buffer.sample(0, 11.0, 20.0).unwrap();
        assert!(
            (mid.position[0] - 1.0).abs() < 1e-5,
            "x={}",
            mid.position[0]
        );
        // Before oldest: oldest state.
        assert_eq!(buffer.sample(0, 5.0, 20.0).unwrap().position[0], 0.0);
        // Past newest: extrapolate with velocity 1 m/s, clamped.
        let ahead = buffer.sample(0, 13.0, 20.0).unwrap();
        assert!(
            (ahead.position[0] - 2.05).abs() < 1e-4,
            "x={}",
            ahead.position[0]
        );
        let far = buffer.sample(0, 1_000.0, 20.0).unwrap();
        assert!(
            (far.position[0] - 2.25).abs() < 1e-4,
            "clamp x={}",
            far.position[0]
        );
        assert!(buffer.sample(999, 11.0, 20.0).is_none());
        assert_eq!(buffer.newest_tick(), Some(12));
        assert!(InterpolationBuffer::new(1).is_err());
    }
}

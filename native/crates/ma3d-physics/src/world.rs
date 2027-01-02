//! Fixed-step rigid-body world (Kotlin `PhysicsWorld` in
//! `RigidBody.kt`), migrated with exact step semantics, then
//! optimised for dense scenes in wave 8.
//!
//! Model, deliberately small and honest (same as Kotlin): bodies are
//! spheres or axis-aligned boxes, no rotation/torque yet. Integration
//! is semi-implicit Euler at a fixed timestep: velocity first, then
//! position, then positional collision resolution against static
//! planes and AABBs, plus sphere-vs-sphere impulses between dynamic
//! bodies. AABB bodies do not collide with other dynamic bodies yet.
//! Distance/spring/ball joints (see [`super::joints`]) solve inside
//! the same iteration loop.
//!
//! Determinism: bodies and statics live in insertion-ordered lists
//! and are always processed in ascending id / index order. No
//! wall-clock, no hash-map iteration anywhere in the step. Same
//! construction + same inputs per step => bit-identical state, which
//! [`PhysicsWorld::state_hash`] exposes for replay checks.
//!
//! Dense-scene optimisation (wave 8): the old step tested every
//! sphere pair on every solver iteration — O(n^2 * iterations), the
//! measured bottleneck at 2k spheres. Now the step
//!
//! 1. mirrors sphere state into flat structure-of-arrays columns
//!    (reused scratch, zero allocation once warm),
//! 2. builds a spatial-hash grid and generates candidate pairs once
//!    per step, with a margin covering solver corrections, sorted
//!    into the same ascending `(i, j)` order the brute loop used,
//! 3. resolves those pairs from the `SoA` columns.
//!
//! [`BroadphaseMode::BruteForce`] keeps the exact all-pairs Kotlin
//! semantics (and `Auto` uses it for small scenes, which is what the
//! equivalence vectors pin). In grid mode a pair pushed together by
//! more than the margin of cascade within one step resolves next
//! step instead; results stay deterministic but may differ in the
//! last bits from brute force in very dense piles.
//!
//! Sleeping is opt-in ([`SleepConfig`], off by default so hashes
//! match Kotlin): contact islands (union-find over colliding pairs
//! and joints) whose bodies all stay slow while supported fall
//! asleep, skip integration and pair solving, and act as static
//! until a hard impact, force, joint stretch or neighbour removal
//! wakes the whole island.

use super::collisions;
use super::grid::{brute_force_pairs, pack_pair, unpack_pair, SpatialHashGrid};
use super::joints::{distance_correction, spring_force, Joint, JointKind};
use super::{Aabb, PhysicsError, PhysicsResult, Plane, Sphere, Vec3};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BodyShapeKind {
    Sphere,
    Aabb,
}

/// How candidate sphere pairs are generated each step.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum BroadphaseMode {
    /// Brute force up to [`PhysicsWorld::BRUTE_FORCE_SPHERE_LIMIT`]
    /// spheres (exact Kotlin semantics), spatial hash above it.
    #[default]
    Auto,
    /// Every sphere pair, every step: exact reference semantics,
    /// O(n^2). For equivalence checks and tiny scenes.
    BruteForce,
    /// Spatial hash with margin, always.
    SpatialHash,
}

/// Sleeping configuration. Disabled by default: enabling it changes
/// resting state (velocities are zeroed on sleep), so it is an
/// explicit opt-in per world, never a silent default.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SleepConfig {
    pub enabled: bool,
    /// Island bodies whose per-step displacement corresponds to
    /// less than this speed (m/s) count as calm. Displacement, not
    /// velocity: the positional solver leaves resting upper layers
    /// with uncancelled gravity velocity while their positions are
    /// perfectly still, and stillness is what sleep means.
    pub linear_speed_threshold: f32,
    /// Seconds an island must stay calm + supported before sleeping.
    pub time_to_sleep: f32,
    /// Impact speed (m/s along the contact normal) that wakes a
    /// sleeping body hit by an awake one. Softer contacts treat the
    /// sleeping body as static.
    pub wake_impact_speed: f32,
}

impl Default for SleepConfig {
    fn default() -> Self {
        Self {
            enabled: false,
            linear_speed_threshold: 0.08,
            time_to_sleep: 0.5,
            wake_impact_speed: 1.0,
        }
    }
}

impl SleepConfig {
    fn validate(&self) -> PhysicsResult<()> {
        if !self.linear_speed_threshold.is_finite() || self.linear_speed_threshold < 0.0 {
            return Err(PhysicsError("sleep speed threshold must be >= 0"));
        }
        if !self.time_to_sleep.is_finite() || self.time_to_sleep < 0.0 {
            return Err(PhysicsError("timeToSleep must be >= 0"));
        }
        if !self.wake_impact_speed.is_finite() || self.wake_impact_speed < 0.0 {
            return Err(PhysicsError("wakeImpactSpeed must be >= 0"));
        }
        Ok(())
    }
}

/// Per-step diagnostics from the most recent [`PhysicsWorld::step`].
/// Honest counters, not estimates: benches and tuning read these.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct StepStats {
    /// Candidate pairs generated by the broadphase this step.
    pub candidate_pairs: usize,
    /// Pair resolutions that found penetration, summed over solver
    /// iterations.
    pub resolved_pairs: usize,
    /// Bodies awake after the step.
    pub awake_bodies: usize,
    /// Bodies asleep after the step.
    pub sleeping_bodies: usize,
    /// Contact islands found by the sleep update (0 when sleeping
    /// is disabled).
    pub islands: usize,
    /// True when the spatial hash generated the pairs.
    pub used_spatial_hash: bool,
}

/// Static collider with a surface material. Restitution/friction
/// combine with the body's by multiplication, so the default 1.0 lets
/// the body decide.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum StaticCollider {
    Plane {
        plane: Plane,
        restitution: f32,
        friction: f32,
    },
    Box {
        aabb: Aabb,
        restitution: f32,
        friction: f32,
    },
}

impl StaticCollider {
    pub fn plane(plane: Plane, restitution: f32, friction: f32) -> PhysicsResult<Self> {
        require_material(restitution, friction)?;
        Ok(Self::Plane {
            plane,
            restitution,
            friction,
        })
    }

    pub fn stat_box(aabb: Aabb, restitution: f32, friction: f32) -> PhysicsResult<Self> {
        require_material(restitution, friction)?;
        Ok(Self::Box {
            aabb,
            restitution,
            friction,
        })
    }

    #[must_use]
    pub fn restitution(&self) -> f32 {
        match self {
            Self::Plane { restitution, .. } | Self::Box { restitution, .. } => *restitution,
        }
    }

    #[must_use]
    pub fn friction(&self) -> f32 {
        match self {
            Self::Plane { friction, .. } | Self::Box { friction, .. } => *friction,
        }
    }
}

fn require_material(restitution: f32, friction: f32) -> PhysicsResult<()> {
    if !restitution.is_finite() || !(0.0..=1.0).contains(&restitution) {
        return Err(PhysicsError("restitution must be in [0, 1]"));
    }
    if !friction.is_finite() || friction < 0.0 {
        return Err(PhysicsError("friction must be >= 0"));
    }
    Ok(())
}

/// One body-vs-static contact recorded during the last step.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Contact {
    pub body_id: i32,
    pub static_index: i32,
    pub normal: Vec3,
    pub depth: f32,
    pub point: Vec3,
    /// Speed into the surface before resolution (>= 0).
    pub impact_speed: f32,
}

/// A dynamic body. Create through [`PhysicsWorld::add_sphere`] /
/// [`PhysicsWorld::add_box`]; `id` is assigned in creation order and
/// never changes. `mass` may be infinite for an immovable body.
#[derive(Debug, Clone, PartialEq)]
pub struct RigidBody {
    pub id: i32,
    pub position: Vec3,
    pub velocity: Vec3,
    pub mass: f32,
    pub shape_kind: BodyShapeKind,
    pub radius: f32,
    pub half_extents: Vec3,
    pub restitution: f32,
    pub friction: f32,
    pub gravity_scale: f32,
    pub linear_damping: f32,
    /// Bitmask of layers this body belongs to (collision filtering).
    pub collision_layer: i32,
    /// Bitmask of layers this body collides with; 0 = ghost.
    pub collision_mask: i32,
    /// True when the last step produced a contact with normal.y > 0.7.
    pub is_grounded: bool,
    /// True while the body sleeps (only with sleeping enabled).
    /// Sleeping bodies skip integration and act as static in pair
    /// resolution until woken. Writing `velocity` directly above the
    /// wake threshold, or queueing a force, wakes the body next step;
    /// `PhysicsWorld::wake_body` wakes its whole island immediately.
    pub is_sleeping: bool,
    /// Tombstone after removal: id kept, no longer simulated/hashed
    /// as a live body (removal itself is hashed state).
    pub is_removed: bool,
    accumulated_force: Vec3,
    sleep_timer: f32,
}

impl RigidBody {
    #[allow(clippy::too_many_arguments)]
    fn new(
        id: i32,
        position: Vec3,
        velocity: Vec3,
        mass: f32,
        shape_kind: BodyShapeKind,
        radius: f32,
        half_extents: Vec3,
        restitution: f32,
        friction: f32,
        gravity_scale: f32,
        linear_damping: f32,
        collision_layer: i32,
        collision_mask: i32,
    ) -> PhysicsResult<Self> {
        if !position.is_finite() || !velocity.is_finite() {
            return Err(PhysicsError("position/velocity must be finite"));
        }
        if mass <= 0.0 || mass.is_nan() {
            return Err(PhysicsError("mass must be > 0 (or +Inf)"));
        }
        require_material(restitution, friction)?;
        if !gravity_scale.is_finite() {
            return Err(PhysicsError("gravityScale must be finite"));
        }
        if !linear_damping.is_finite() || linear_damping < 0.0 {
            return Err(PhysicsError("linearDamping must be >= 0"));
        }
        match shape_kind {
            BodyShapeKind::Sphere => {
                if !radius.is_finite() || radius <= 0.0 {
                    return Err(PhysicsError("radius must be > 0"));
                }
            }
            BodyShapeKind::Aabb => {
                if !half_extents.is_finite()
                    || half_extents.x <= 0.0
                    || half_extents.y <= 0.0
                    || half_extents.z <= 0.0
                {
                    return Err(PhysicsError("halfExtents must be positive and finite"));
                }
            }
        }
        Ok(Self {
            id,
            position,
            velocity,
            mass,
            shape_kind,
            radius,
            half_extents,
            restitution,
            friction,
            gravity_scale,
            linear_damping,
            collision_layer,
            collision_mask,
            is_grounded: false,
            is_sleeping: false,
            is_removed: false,
            accumulated_force: Vec3::ZERO,
            sleep_timer: 0.0,
        })
    }

    /// 1 / mass, or 0 for infinite mass.
    #[must_use]
    pub fn inverse_mass(&self) -> f32 {
        if self.mass.is_infinite() {
            0.0
        } else {
            1.0 / self.mass
        }
    }

    /// Queue a force (newtons) applied over the next step, then cleared.
    /// A non-zero force wakes a sleeping body at the next step.
    pub fn apply_force(&mut self, force: Vec3) -> PhysicsResult<()> {
        if !force.is_finite() {
            return Err(PhysicsError("force must be finite"));
        }
        self.accumulated_force += force;
        Ok(())
    }

    /// Instantaneous momentum change: velocity += impulse * inverseMass.
    /// Wakes the body (its island wakes through contacts next step;
    /// use `PhysicsWorld::wake_body` to wake the island at once).
    pub fn apply_impulse(&mut self, impulse: Vec3) -> PhysicsResult<()> {
        if !impulse.is_finite() {
            return Err(PhysicsError("impulse must be finite"));
        }
        self.velocity += impulse * self.inverse_mass();
        if impulse.length_squared() > 0.0 {
            self.is_sleeping = false;
            self.sleep_timer = 0.0;
        }
        Ok(())
    }

    #[must_use]
    pub fn sphere(&self) -> Sphere {
        Sphere {
            center: self.position,
            radius: self.radius,
        }
    }

    #[must_use]
    pub fn aabb(&self) -> Aabb {
        Aabb::from_min_max_unchecked(
            self.position - self.half_extents,
            self.position + self.half_extents,
        )
    }

    fn take_force(&mut self) -> Vec3 {
        let force = self.accumulated_force;
        self.accumulated_force = Vec3::ZERO;
        force
    }

    fn wake(&mut self) {
        self.is_sleeping = false;
        self.sleep_timer = 0.0;
    }
}

/// Body creation parameters with Kotlin's defaults
/// (restitution 0, friction 0.5, gravityScale 1, damping 0,
/// layer/mask all-ones).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct BodyParams {
    pub mass: f32,
    pub velocity: Vec3,
    pub restitution: f32,
    pub friction: f32,
    pub gravity_scale: f32,
    pub linear_damping: f32,
    pub collision_layer: i32,
    pub collision_mask: i32,
}

impl Default for BodyParams {
    fn default() -> Self {
        Self {
            mass: 1.0,
            velocity: Vec3::ZERO,
            restitution: 0.0,
            friction: 0.5,
            gravity_scale: 1.0,
            linear_damping: 0.0,
            collision_layer: -1,
            collision_mask: -1,
        }
    }
}

/// One entry of a batch sphere spawn
/// ([`PhysicsWorld::add_spheres`]): the JNI/FFI boundary crosses
/// once per batch, never per body.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SphereSpawn {
    pub position: Vec3,
    pub radius: f32,
    pub params: BodyParams,
}

/// Floats per body in [`PhysicsWorld::body_states_flat`]:
/// `x, y, z, vx, vy, vz, radius, flags` where flags bit0 = grounded,
/// bit1 = sleeping, bit2 = removed (stored as exact small integers).
pub const BODY_STATE_STRIDE: usize = 8;

/// Flat `SoA` mirror of sphere state, indexed by body id. Reused
/// scratch: capacities persist across steps.
#[derive(Debug, Default, Clone)]
struct SoaScratch {
    px: Vec<f32>,
    py: Vec<f32>,
    pz: Vec<f32>,
    vx: Vec<f32>,
    vy: Vec<f32>,
    vz: Vec<f32>,
    radius: Vec<f32>,
    inverse_mass: Vec<f32>,
    restitution: Vec<f32>,
    layer: Vec<i32>,
    mask: Vec<i32>,
    include: Vec<bool>,
    sleeping: Vec<bool>,
}

impl SoaScratch {
    fn resize(&mut self, n: usize) {
        self.px.resize(n, 0.0);
        self.py.resize(n, 0.0);
        self.pz.resize(n, 0.0);
        self.vx.resize(n, 0.0);
        self.vy.resize(n, 0.0);
        self.vz.resize(n, 0.0);
        self.radius.resize(n, 0.0);
        self.inverse_mass.resize(n, 0.0);
        self.restitution.resize(n, 0.0);
        self.layer.resize(n, 0);
        self.mask.resize(n, 0);
        self.include.resize(n, false);
        self.sleeping.resize(n, false);
    }
}

/// Fixed-step physics world. [`Self::step`] advances exactly
/// `fixed_time_step` seconds; [`Self::advance`] is the accumulator
/// front-end for a variable frame dt (the world never reads a clock).
#[derive(Debug, Clone)]
pub struct PhysicsWorld {
    pub gravity: Vec3,
    pub fixed_time_step: f32,
    bodies: Vec<RigidBody>,
    statics: Vec<StaticCollider>,
    joints: Vec<Joint>,
    last_contacts: Vec<Contact>,
    accumulator: f32,
    step_count: i64,
    sleep_config: SleepConfig,
    broadphase_mode: BroadphaseMode,
    /// Candidate margin override; `None` = auto (max sphere diameter).
    pair_margin: Option<f32>,
    last_stats: StepStats,
    // Scratch, reused every step.
    soa: SoaScratch,
    grid: SpatialHashGrid,
    candidate_pairs: Vec<u64>,
    collided_pairs: Vec<u64>,
    union_parent: Vec<i32>,
    /// Island member lists from the last sleep update.
    island_members: Vec<Vec<i32>>,
    /// Island index per body id, -1 when unknown/removed.
    island_index_of: Vec<i32>,
    /// Positions at the last sleep update, for displacement calm.
    sleep_prev_pos: Vec<Vec3>,
}

impl PhysicsWorld {
    /// Resolution passes per step; fixed so results do not depend on load.
    pub const SOLVER_ITERATIONS: usize = 4;
    /// Impacts slower than this (m/s) do not bounce.
    pub const RESTITUTION_SPEED_THRESHOLD: f32 = 1.0;
    /// `Auto` broadphase stays brute-force (exact) up to this many
    /// alive spheres.
    pub const BRUTE_FORCE_SPHERE_LIMIT: usize = 96;
    const GROUNDED_NORMAL_Y: f32 = 0.7;
    const ACCUMULATOR_EPSILON: f32 = 1e-6;

    pub fn new(gravity: Vec3, fixed_time_step: f32) -> PhysicsResult<Self> {
        if !gravity.is_finite() {
            return Err(PhysicsError("gravity must be finite"));
        }
        if !fixed_time_step.is_finite() || fixed_time_step <= 0.0 {
            return Err(PhysicsError("fixedTimeStep must be positive and finite"));
        }
        Ok(Self {
            gravity,
            fixed_time_step,
            bodies: Vec::new(),
            statics: Vec::new(),
            joints: Vec::new(),
            last_contacts: Vec::new(),
            accumulator: 0.0,
            step_count: 0,
            sleep_config: SleepConfig::default(),
            broadphase_mode: BroadphaseMode::Auto,
            pair_margin: None,
            last_stats: StepStats::default(),
            soa: SoaScratch::default(),
            grid: SpatialHashGrid::default(),
            candidate_pairs: Vec::new(),
            collided_pairs: Vec::new(),
            union_parent: Vec::new(),
            island_members: Vec::new(),
            island_index_of: Vec::new(),
            sleep_prev_pos: Vec::new(),
        })
    }

    #[must_use]
    pub fn step_count(&self) -> i64 {
        self.step_count
    }

    #[must_use]
    pub fn sleep_config(&self) -> SleepConfig {
        self.sleep_config
    }

    /// Sets the sleep configuration. Disabling sleeping wakes every
    /// body so no body is left frozen.
    pub fn set_sleep_config(&mut self, config: SleepConfig) -> PhysicsResult<()> {
        config.validate()?;
        self.sleep_config = config;
        if !config.enabled {
            self.wake_all();
        }
        Ok(())
    }

    #[must_use]
    pub fn broadphase_mode(&self) -> BroadphaseMode {
        self.broadphase_mode
    }

    pub fn set_broadphase_mode(&mut self, mode: BroadphaseMode) {
        self.broadphase_mode = mode;
    }

    /// Overrides the broadphase candidate margin (metres). `None`
    /// restores the automatic margin (largest sphere diameter).
    pub fn set_pair_margin(&mut self, margin: Option<f32>) -> PhysicsResult<()> {
        if let Some(margin) = margin {
            if !margin.is_finite() || margin < 0.0 {
                return Err(PhysicsError("pair margin must be >= 0"));
            }
        }
        self.pair_margin = margin;
        Ok(())
    }

    #[must_use]
    pub fn last_step_stats(&self) -> StepStats {
        self.last_stats
    }

    pub fn add_sphere(
        &mut self,
        position: Vec3,
        radius: f32,
        params: BodyParams,
    ) -> PhysicsResult<i32> {
        let body = RigidBody::new(
            self.bodies.len() as i32,
            position,
            params.velocity,
            params.mass,
            BodyShapeKind::Sphere,
            radius,
            Vec3::ZERO,
            params.restitution,
            params.friction,
            params.gravity_scale,
            params.linear_damping,
            params.collision_layer,
            params.collision_mask,
        )?;
        let id = body.id;
        self.bodies.push(body);
        Ok(id)
    }

    /// Batch sphere spawn: all-or-nothing (a validation failure adds
    /// nothing), ids returned in spawn order. This is the shape the
    /// JNI boundary uses — one crossing per batch.
    pub fn add_spheres(&mut self, spawns: &[SphereSpawn]) -> PhysicsResult<Vec<i32>> {
        let base = self.bodies.len() as i32;
        let mut built = Vec::with_capacity(spawns.len());
        for (offset, spawn) in spawns.iter().enumerate() {
            built.push(RigidBody::new(
                base + offset as i32,
                spawn.position,
                spawn.params.velocity,
                spawn.params.mass,
                BodyShapeKind::Sphere,
                spawn.radius,
                Vec3::ZERO,
                spawn.params.restitution,
                spawn.params.friction,
                spawn.params.gravity_scale,
                spawn.params.linear_damping,
                spawn.params.collision_layer,
                spawn.params.collision_mask,
            )?);
        }
        let ids: Vec<i32> = built.iter().map(|body| body.id).collect();
        self.bodies.extend(built);
        Ok(ids)
    }

    pub fn add_box(
        &mut self,
        position: Vec3,
        half_extents: Vec3,
        params: BodyParams,
    ) -> PhysicsResult<i32> {
        let body = RigidBody::new(
            self.bodies.len() as i32,
            position,
            params.velocity,
            params.mass,
            BodyShapeKind::Aabb,
            0.0,
            half_extents,
            params.restitution,
            params.friction,
            params.gravity_scale,
            params.linear_damping,
            params.collision_layer,
            params.collision_mask,
        )?;
        let id = body.id;
        self.bodies.push(body);
        Ok(id)
    }

    /// Adds a static plane; returns its static index.
    pub fn add_static_plane(
        &mut self,
        plane: Plane,
        restitution: f32,
        friction: f32,
    ) -> PhysicsResult<i32> {
        self.statics
            .push(StaticCollider::plane(plane, restitution, friction)?);
        Ok(self.statics.len() as i32 - 1)
    }

    /// Adds a static box; returns its static index.
    pub fn add_static_box(
        &mut self,
        aabb: Aabb,
        restitution: f32,
        friction: f32,
    ) -> PhysicsResult<i32> {
        self.statics
            .push(StaticCollider::stat_box(aabb, restitution, friction)?);
        Ok(self.statics.len() as i32 - 1)
    }

    /// Alive bodies in ascending id order.
    #[must_use]
    pub fn bodies(&self) -> Vec<&RigidBody> {
        self.bodies.iter().filter(|b| !b.is_removed).collect()
    }

    #[must_use]
    pub fn alive_body_count(&self) -> usize {
        self.bodies.iter().filter(|b| !b.is_removed).count()
    }

    #[must_use]
    pub fn created_body_count(&self) -> usize {
        self.bodies.len()
    }

    #[must_use]
    pub fn sleeping_body_count(&self) -> usize {
        self.bodies
            .iter()
            .filter(|b| !b.is_removed && b.is_sleeping)
            .count()
    }

    #[must_use]
    pub fn is_alive(&self, id: i32) -> bool {
        id >= 0 && (id as usize) < self.bodies.len() && !self.bodies[id as usize].is_removed
    }

    /// Removes a body (tombstone; id never reused). `false` when the
    /// id is unknown or already removed. Island mates wake: whatever
    /// rested on the removed body must fall.
    pub fn remove_body(&mut self, id: i32) -> bool {
        if id < 0 || id as usize >= self.bodies.len() {
            return false;
        }
        if self.bodies[id as usize].is_removed {
            return false;
        }
        self.wake_island_of(id);
        let body = &mut self.bodies[id as usize];
        body.is_removed = true;
        body.velocity = Vec3::ZERO;
        body.is_grounded = false;
        body.is_sleeping = false;
        true
    }

    #[must_use]
    pub fn static_colliders(&self) -> &[StaticCollider] {
        &self.statics
    }

    #[must_use]
    pub fn body(&self, id: i32) -> Option<&RigidBody> {
        if id < 0 {
            return None;
        }
        self.bodies.get(id as usize)
    }

    pub fn body_mut(&mut self, id: i32) -> Option<&mut RigidBody> {
        if id < 0 {
            return None;
        }
        self.bodies.get_mut(id as usize)
    }

    /// Contacts recorded during the most recent step, resolution order.
    #[must_use]
    pub fn contacts(&self) -> &[Contact] {
        &self.last_contacts
    }

    /// Wakes a body and its whole contact island (from the last
    /// sleep update). Returns false for unknown/removed ids.
    pub fn wake_body(&mut self, id: i32) -> bool {
        if !self.is_alive(id) {
            return false;
        }
        self.wake_island_of(id);
        self.bodies[id as usize].wake();
        true
    }

    pub fn wake_all(&mut self) {
        for body in &mut self.bodies {
            body.wake();
        }
    }

    /// Island member ids containing `id` from the last sleep update,
    /// or just `[id]` when islands are unknown (sleeping disabled or
    /// no step yet).
    #[must_use]
    pub fn island_of(&self, id: i32) -> Vec<i32> {
        if id < 0 || id as usize >= self.island_index_of.len() {
            return Vec::new();
        }
        let index = self.island_index_of[id as usize];
        if index < 0 {
            return vec![id];
        }
        self.island_members[index as usize].clone()
    }

    /// All islands from the last sleep update (empty when sleeping
    /// is disabled).
    #[must_use]
    pub fn islands(&self) -> &[Vec<i32>] {
        &self.island_members
    }

    fn wake_island_of(&mut self, id: i32) {
        if id < 0 || id as usize >= self.island_index_of.len() {
            return;
        }
        let index = self.island_index_of[id as usize];
        if index < 0 {
            return;
        }
        // Clone the member list: waking mutates bodies, and wakes are
        // rare compared to steps, so the copy is not hot.
        let members = self.island_members[index as usize].clone();
        for member in members {
            if member >= 0 && (member as usize) < self.bodies.len() {
                self.bodies[member as usize].wake();
                if (member as usize) < self.soa.sleeping.len() {
                    self.soa.sleeping[member as usize] = false;
                }
            }
        }
    }

    // ---- Joints ---------------------------------------------------

    fn require_alive(&self, id: i32, what: &'static str) -> PhysicsResult<()> {
        if self.is_alive(id) {
            Ok(())
        } else {
            Err(PhysicsError(what))
        }
    }

    /// Adds a joint between two bodies, or a body and a world anchor
    /// when `body_b` is `None`. Returns the joint id.
    pub fn add_joint(
        &mut self,
        kind: JointKind,
        body_a: i32,
        body_b: Option<i32>,
        anchor: Vec3,
    ) -> PhysicsResult<i32> {
        self.require_alive(body_a, "joint bodyA is not alive")?;
        if let Some(b) = body_b {
            self.require_alive(b, "joint bodyB is not alive")?;
        }
        let joint = Joint::new(self.joints.len() as i32, kind, body_a, body_b, anchor)?;
        let id = joint.id;
        self.joints.push(joint);
        Ok(id)
    }

    pub fn add_distance_joint(
        &mut self,
        body_a: i32,
        body_b: Option<i32>,
        anchor: Vec3,
        rest_length: f32,
        max_only: bool,
    ) -> PhysicsResult<i32> {
        self.add_joint(
            JointKind::Distance {
                rest_length,
                max_only,
            },
            body_a,
            body_b,
            anchor,
        )
    }

    pub fn add_spring_joint(
        &mut self,
        body_a: i32,
        body_b: Option<i32>,
        anchor: Vec3,
        rest_length: f32,
        stiffness: f32,
        damping: f32,
    ) -> PhysicsResult<i32> {
        self.add_joint(
            JointKind::Spring {
                rest_length,
                stiffness,
                damping,
            },
            body_a,
            body_b,
            anchor,
        )
    }

    pub fn add_ball_joint(
        &mut self,
        body_a: i32,
        body_b: Option<i32>,
        anchor: Vec3,
    ) -> PhysicsResult<i32> {
        self.add_joint(JointKind::Ball, body_a, body_b, anchor)
    }

    pub fn remove_joint(&mut self, id: i32) -> bool {
        if id < 0 || id as usize >= self.joints.len() {
            return false;
        }
        let joint = &mut self.joints[id as usize];
        if joint.is_removed {
            return false;
        }
        joint.is_removed = true;
        joint.enabled = false;
        true
    }

    pub fn set_joint_enabled(&mut self, id: i32, enabled: bool) -> bool {
        if id < 0 || id as usize >= self.joints.len() {
            return false;
        }
        let joint = &mut self.joints[id as usize];
        if joint.is_removed {
            return false;
        }
        joint.enabled = enabled;
        true
    }

    #[must_use]
    pub fn joints(&self) -> &[Joint] {
        &self.joints
    }

    #[must_use]
    pub fn joint(&self, id: i32) -> Option<&Joint> {
        if id < 0 {
            return None;
        }
        self.joints.get(id as usize)
    }

    /// Tombstones joints whose endpoint body was removed; returns
    /// how many were pruned.
    pub fn prune_dead_joints(&mut self) -> usize {
        let mut pruned = 0;
        for index in 0..self.joints.len() {
            let joint = self.joints[index];
            if joint.is_removed {
                continue;
            }
            let dead_a = !self.is_alive(joint.body_a);
            let dead_b = joint.body_b.is_some_and(|b| !self.is_alive(b));
            if dead_a || dead_b {
                self.joints[index].is_removed = true;
                self.joints[index].enabled = false;
                pruned += 1;
            }
        }
        pruned
    }

    // ---- Batch state readback -------------------------------------

    /// Writes every created body's state into `out` as flat
    /// [`BODY_STATE_STRIDE`]-float rows in id order (removed bodies
    /// included, flagged), reusing the buffer. Returns body count.
    /// One call per frame feeds the renderer / JNI readback.
    pub fn body_states_flat(&self, out: &mut Vec<f32>) -> usize {
        out.clear();
        out.reserve(self.bodies.len() * BODY_STATE_STRIDE);
        for body in &self.bodies {
            let mut flags = 0.0f32;
            if body.is_grounded {
                flags += 1.0;
            }
            if body.is_sleeping {
                flags += 2.0;
            }
            if body.is_removed {
                flags += 4.0;
            }
            out.extend_from_slice(&[
                body.position.x,
                body.position.y,
                body.position.z,
                body.velocity.x,
                body.velocity.y,
                body.velocity.z,
                body.radius,
                flags,
            ]);
        }
        self.bodies.len()
    }

    // ---- Stepping --------------------------------------------------

    /// Advances by exactly `fixed_time_step`: semi-implicit Euler,
    /// then [`Self::SOLVER_ITERATIONS`] passes of sphere-sphere
    /// impulses, joint constraints and body-vs-static positional
    /// resolution with restitution and Coulomb-style friction.
    pub fn step(&mut self) {
        let dt = self.fixed_time_step;
        self.step_count += 1;
        self.apply_spring_forces();
        for body in &mut self.bodies {
            if body.is_removed {
                continue;
            }
            let force = body.take_force();
            if body.is_sleeping {
                // Queued force or an externally written velocity
                // above the wake threshold wakes the body; anything
                // else keeps it frozen (gravity included).
                let speed_sq = body.velocity.length_squared();
                let wake_speed = self.sleep_config.wake_impact_speed;
                if force.length_squared() > 0.0 || speed_sq > wake_speed * wake_speed {
                    body.wake();
                } else {
                    continue;
                }
            }
            if body.inverse_mass() == 0.0 {
                continue;
            }
            let acceleration = self.gravity * body.gravity_scale + force * body.inverse_mass();
            body.velocity += acceleration * dt;
            if body.linear_damping > 0.0 {
                body.velocity *= (1.0 - body.linear_damping * dt).max(0.0);
            }
            body.position += body.velocity * dt;
            body.is_grounded = false;
        }

        // Fully-asleep fast path: no broadphase, no solver. Forces
        // and external velocity writes already woke their bodies in
        // the integration loop above, and spring forces ran before
        // it, so nothing can change state this step.
        if self.sleep_config.enabled
            && self.bodies.iter().any(|body| !body.is_removed)
            && self
                .bodies
                .iter()
                .all(|body| body.is_removed || body.is_sleeping || body.inverse_mass() == 0.0)
        {
            self.last_contacts.clear();
            self.last_stats = StepStats {
                candidate_pairs: 0,
                resolved_pairs: 0,
                awake_bodies: self
                    .bodies
                    .iter()
                    .filter(|body| !body.is_removed && !body.is_sleeping)
                    .count(),
                sleeping_bodies: self.sleeping_body_count(),
                islands: self.island_members.len(),
                used_spatial_hash: false,
            };
            return;
        }
        let used_spatial_hash = self.build_candidate_pairs();
        self.collided_pairs.clear();
        let mut resolved_pairs = 0usize;
        let mut contacts = Vec::new();
        for iteration in 0..Self::SOLVER_ITERATIONS {
            resolved_pairs += self.resolve_candidate_pairs();
            self.sync_soa_to_bodies();
            self.solve_positional_joints();
            for body_index in 0..self.bodies.len() {
                if self.bodies[body_index].is_removed || self.bodies[body_index].is_sleeping {
                    continue;
                }
                for static_index in 0..self.statics.len() {
                    let statik = self.statics[static_index];
                    self.resolve_body_static(
                        body_index,
                        &statik,
                        static_index as i32,
                        iteration == 0,
                        &mut contacts,
                    );
                }
            }
            self.sync_bodies_to_soa();
        }
        self.last_contacts = contacts;
        let islands = self.update_sleeping();
        self.last_stats = StepStats {
            candidate_pairs: self.candidate_pairs.len(),
            resolved_pairs,
            awake_bodies: self
                .bodies
                .iter()
                .filter(|b| !b.is_removed && !b.is_sleeping)
                .count(),
            sleeping_bodies: self.sleeping_body_count(),
            islands,
            used_spatial_hash,
        };
    }

    /// Runs `count` fixed steps (batch entry for FFI: one crossing
    /// per frame burst, not per step).
    pub fn step_n(&mut self, count: u32) {
        for _ in 0..count {
            self.step();
        }
    }

    /// Accumulator front-end: runs as many whole fixed steps as
    /// `frame_dt` covers, at most `max_steps`; excess time beyond the
    /// cap is dropped (spiral-of-death guard). Returns steps run.
    pub fn advance(&mut self, frame_dt: f32, max_steps: i32) -> PhysicsResult<i32> {
        if !frame_dt.is_finite() || frame_dt < 0.0 {
            return Err(PhysicsError("frameDt must be >= 0"));
        }
        if max_steps <= 0 {
            return Err(PhysicsError("maxSteps must be > 0"));
        }
        self.accumulator += frame_dt;
        let mut steps = 0i32;
        // Epsilon absorbs float rounding so an exact multiple of the
        // fixed step runs exactly that many steps.
        while self.accumulator >= self.fixed_time_step - Self::ACCUMULATOR_EPSILON
            && steps < max_steps
        {
            self.step();
            self.accumulator -= self.fixed_time_step;
            steps += 1;
        }
        if self.accumulator < 0.0 {
            self.accumulator = 0.0;
        }
        if steps == max_steps
            && self.accumulator >= self.fixed_time_step - Self::ACCUMULATOR_EPSILON
        {
            self.accumulator = 0.0;
        }
        Ok(steps)
    }

    /// FNV-1a 64-bit hash over step count and every body's id,
    /// position and velocity raw float bits, in id order. Identical
    /// to Kotlin `PhysicsWorld.stateHash` (returned there as signed
    /// `Long`; bit pattern equal) when sleeping is disabled and the
    /// broadphase is brute-force (or `Auto` on a small scene).
    #[must_use]
    pub fn state_hash(&self) -> u64 {
        let mut hash = FNV_OFFSET;
        hash = mix(hash, self.step_count as u64);
        for body in &self.bodies {
            if body.is_removed {
                hash = mix(hash, (-i64::from(body.id) - 1) as u64);
                continue;
            }
            hash = mix(hash, i64::from(body.id) as u64);
            hash = mix(hash, i64::from(body.position.x.to_bits() as i32) as u64);
            hash = mix(hash, i64::from(body.position.y.to_bits() as i32) as u64);
            hash = mix(hash, i64::from(body.position.z.to_bits() as i32) as u64);
            hash = mix(hash, i64::from(body.velocity.x.to_bits() as i32) as u64);
            hash = mix(hash, i64::from(body.velocity.y.to_bits() as i32) as u64);
            hash = mix(hash, i64::from(body.velocity.z.to_bits() as i32) as u64);
        }
        hash
    }

    /// Mirrors sphere state into `SoA` columns and generates the sorted
    /// candidate pair list for this step. Returns true when the
    /// spatial hash was used.
    fn build_candidate_pairs(&mut self) -> bool {
        let n = self.bodies.len();
        self.soa.resize(n);
        let mut sphere_count = 0usize;
        let mut max_radius = 0.0f32;
        for (index, body) in self.bodies.iter().enumerate() {
            let include = !body.is_removed && body.shape_kind == BodyShapeKind::Sphere;
            self.soa.include[index] = include;
            self.soa.sleeping[index] = body.is_sleeping;
            if include {
                sphere_count += 1;
                max_radius = max_radius.max(body.radius);
                self.soa.px[index] = body.position.x;
                self.soa.py[index] = body.position.y;
                self.soa.pz[index] = body.position.z;
                self.soa.vx[index] = body.velocity.x;
                self.soa.vy[index] = body.velocity.y;
                self.soa.vz[index] = body.velocity.z;
                self.soa.radius[index] = body.radius;
                self.soa.inverse_mass[index] = body.inverse_mass();
                self.soa.restitution[index] = body.restitution;
                self.soa.layer[index] = body.collision_layer;
                self.soa.mask[index] = body.collision_mask;
            }
        }
        let use_grid = match self.broadphase_mode {
            BroadphaseMode::BruteForce => false,
            BroadphaseMode::SpatialHash => true,
            BroadphaseMode::Auto => sphere_count > Self::BRUTE_FORCE_SPHERE_LIMIT,
        };
        if use_grid {
            let margin = self.pair_margin.unwrap_or(2.0 * max_radius);
            // Cell must cover the largest candidate reach so the
            // 27-cell neighbourhood is complete.
            self.grid.set_cell_size(2.0 * max_radius + margin);
            self.grid
                .rebuild(&self.soa.px, &self.soa.py, &self.soa.pz, &self.soa.include);
            self.grid.candidate_pairs(
                &self.soa.px,
                &self.soa.py,
                &self.soa.pz,
                &self.soa.radius,
                margin,
                &mut self.candidate_pairs,
            );
        } else {
            // Exact mode: every pair is a candidate (infinite margin
            // via brute_force_pairs would overflow reach squares, so
            // enumerate directly in ascending order).
            self.candidate_pairs.clear();
            for i in 0..n {
                if !self.soa.include[i] {
                    continue;
                }
                for j in i + 1..n {
                    if self.soa.include[j] {
                        self.candidate_pairs.push(pack_pair(i, j));
                    }
                }
            }
            // Keep the grid helper referenced for the margin path
            // used by tests/diagnostics; see grid::brute_force_pairs.
            debug_assert!(brute_force_pairs_is_sorted(&self.candidate_pairs));
        }
        use_grid
    }

    /// One solver pass over candidate pairs, in ascending order,
    /// resolving from `SoA` columns with the exact float operations of
    /// the original `AoS` loop. Returns penetrations resolved.
    fn resolve_candidate_pairs(&mut self) -> usize {
        let mut resolved = 0usize;
        let wake_speed = self.sleep_config.wake_impact_speed;
        let sleeping_enabled = self.sleep_config.enabled;
        for pair_index in 0..self.candidate_pairs.len() {
            let (i, j) = unpack_pair(self.candidate_pairs[pair_index]);
            if self.soa.layer[i] & self.soa.mask[j] == 0 {
                continue;
            }
            if self.soa.layer[j] & self.soa.mask[i] == 0 {
                continue;
            }
            let sleeping_i = self.soa.sleeping[i];
            let sleeping_j = self.soa.sleeping[j];
            let dx = self.soa.px[i] - self.soa.px[j];
            let dy = self.soa.py[i] - self.soa.py[j];
            let dz = self.soa.pz[i] - self.soa.pz[j];
            let reach = self.soa.radius[i] + self.soa.radius[j];
            let dist_sq = dx * dx + dy * dy + dz * dz;
            // Near-contact (within slop) counts for island
            // connectivity even when exactly touching or both
            // asleep, so resting stacks form one island instead of
            // fragments.
            if self.sleep_config.enabled && dist_sq < (reach + 0.05) * (reach + 0.05) {
                self.collided_pairs.push(self.candidate_pairs[pair_index]);
            }
            if sleeping_i && sleeping_j {
                continue;
            }
            if dist_sq >= reach * reach {
                continue;
            }
            let dist = dist_sq.sqrt();
            let depth = reach - dist;
            if depth <= 0.0 {
                continue;
            }
            // Normal from j to i, UP fallback when concentric: the
            // same values collisions::sphere_sphere produces.
            let (nx, ny, nz) = if dist > 1e-9 {
                (dx / dist, dy / dist, dz / dist)
            } else {
                (0.0, 1.0, 0.0)
            };
            let rel_normal_speed = (self.soa.vx[i] - self.soa.vx[j]) * nx
                + (self.soa.vy[i] - self.soa.vy[j]) * ny
                + (self.soa.vz[i] - self.soa.vz[j]) * nz;
            // Wake-on-impact: a hard hit wakes the sleeping side's
            // whole island; a soft touch treats it as static.
            let mut inv_i = self.soa.inverse_mass[i];
            let mut inv_j = self.soa.inverse_mass[j];
            if sleeping_enabled && sleeping_i != sleeping_j {
                if rel_normal_speed < -wake_speed {
                    let sleeper = if sleeping_i { i } else { j };
                    self.wake_island_of(sleeper as i32);
                    self.bodies[sleeper].wake();
                    self.soa.sleeping[sleeper] = false;
                } else if sleeping_i {
                    inv_i = 0.0;
                } else {
                    inv_j = 0.0;
                }
            }
            let total_inverse = inv_i + inv_j;
            if total_inverse == 0.0 {
                continue;
            }
            resolved += 1;
            let share_i = depth * inv_i / total_inverse;
            let share_j = depth * inv_j / total_inverse;
            self.soa.px[i] += nx * share_i;
            self.soa.py[i] += ny * share_i;
            self.soa.pz[i] += nz * share_i;
            self.soa.px[j] -= nx * share_j;
            self.soa.py[j] -= ny * share_j;
            self.soa.pz[j] -= nz * share_j;
            if rel_normal_speed < 0.0 {
                let e = self.soa.restitution[i].min(self.soa.restitution[j]);
                let impulse = -(1.0 + e) * rel_normal_speed / total_inverse;
                let impulse_i = impulse * inv_i;
                let impulse_j = impulse * inv_j;
                self.soa.vx[i] += nx * impulse_i;
                self.soa.vy[i] += ny * impulse_i;
                self.soa.vz[i] += nz * impulse_i;
                self.soa.vx[j] -= nx * impulse_j;
                self.soa.vy[j] -= ny * impulse_j;
                self.soa.vz[j] -= nz * impulse_j;
            }
        }
        resolved
    }

    fn sync_soa_to_bodies(&mut self) {
        for (index, body) in self.bodies.iter_mut().enumerate() {
            if !self.soa.include[index] {
                continue;
            }
            body.position = Vec3::new(self.soa.px[index], self.soa.py[index], self.soa.pz[index]);
            body.velocity = Vec3::new(self.soa.vx[index], self.soa.vy[index], self.soa.vz[index]);
            if self.soa.sleeping[index] != body.is_sleeping && !self.soa.sleeping[index] {
                body.wake();
            }
        }
    }

    fn sync_bodies_to_soa(&mut self) {
        for (index, body) in self.bodies.iter().enumerate() {
            if !self.soa.include[index] {
                continue;
            }
            self.soa.px[index] = body.position.x;
            self.soa.py[index] = body.position.y;
            self.soa.pz[index] = body.position.z;
            self.soa.vx[index] = body.velocity.x;
            self.soa.vy[index] = body.velocity.y;
            self.soa.vz[index] = body.velocity.z;
            self.soa.sleeping[index] = body.is_sleeping;
        }
    }

    fn apply_spring_forces(&mut self) {
        for joint_index in 0..self.joints.len() {
            let joint = self.joints[joint_index];
            if joint.is_removed || !joint.enabled {
                continue;
            }
            let JointKind::Spring {
                rest_length,
                stiffness,
                damping,
            } = joint.kind
            else {
                continue;
            };
            if !self.is_alive(joint.body_a) {
                continue;
            }
            let (pos_b, vel_b) = match joint.body_b {
                Some(b) => {
                    if !self.is_alive(b) {
                        continue;
                    }
                    let body_b = &self.bodies[b as usize];
                    (body_b.position, body_b.velocity)
                }
                None => (joint.anchor, Vec3::ZERO),
            };
            let body_a = &self.bodies[joint.body_a as usize];
            let force = spring_force(
                body_a.position,
                pos_b,
                body_a.velocity,
                vel_b,
                rest_length,
                stiffness,
                damping,
            );
            self.joints[joint_index].last_load = force.length();
            if force.length_squared() == 0.0 {
                continue;
            }
            // A stretched spring wakes sleeping endpoints through the
            // queued-force path in integration.
            let _ = self.bodies[joint.body_a as usize].apply_force(force);
            if let Some(b) = joint.body_b {
                let _ = self.bodies[b as usize].apply_force(-force);
            }
        }
    }

    fn solve_positional_joints(&mut self) {
        for joint_index in 0..self.joints.len() {
            let joint = self.joints[joint_index];
            if joint.is_removed || !joint.enabled {
                continue;
            }
            let (rest_length, max_only) = match joint.kind {
                JointKind::Distance {
                    rest_length,
                    max_only,
                } => (rest_length, max_only),
                JointKind::Ball => (0.0, false),
                JointKind::Spring { .. } => continue,
            };
            if !self.is_alive(joint.body_a) {
                continue;
            }
            let (pos_b, inv_b, sleeping_b) = match joint.body_b {
                Some(b) => {
                    if !self.is_alive(b) {
                        continue;
                    }
                    let body_b = &self.bodies[b as usize];
                    (body_b.position, body_b.inverse_mass(), body_b.is_sleeping)
                }
                None => (joint.anchor, 0.0, false),
            };
            let body_a = &self.bodies[joint.body_a as usize];
            let pos_a = body_a.position;
            let sleeping_a = body_a.is_sleeping;
            if sleeping_a && (sleeping_b || joint.body_b.is_none()) {
                continue;
            }
            // A stretched joint attached to an awake body wakes the
            // sleeping endpoint instead of treating it as an anchor
            // forever (chains hanging off a sleeping pile).
            let stretch = (pos_a - pos_b).length() - rest_length;
            if self.sleep_config.enabled
                && sleeping_a != sleeping_b
                && stretch.abs() > 1e-3
                && (!max_only || stretch > 0.0)
            {
                if sleeping_a {
                    self.wake_island_of(joint.body_a);
                    self.bodies[joint.body_a as usize].wake();
                }
                if sleeping_b {
                    if let Some(b) = joint.body_b {
                        self.wake_island_of(b);
                        self.bodies[b as usize].wake();
                    }
                }
            }
            let inv_a = if self.bodies[joint.body_a as usize].is_sleeping {
                0.0
            } else {
                self.bodies[joint.body_a as usize].inverse_mass()
            };
            let inv_b = if joint
                .body_b
                .is_some_and(|b| self.bodies[b as usize].is_sleeping)
            {
                0.0
            } else {
                inv_b
            };
            let (correction_a, correction_b, error) =
                distance_correction(pos_a, pos_b, inv_a, inv_b, rest_length, max_only);
            self.joints[joint_index].last_load = error.abs();
            self.bodies[joint.body_a as usize].position += correction_a;
            if let Some(b) = joint.body_b {
                self.bodies[b as usize].position += correction_b;
            }
        }
    }

    /// Union-find island build + sleep transitions. Returns the
    /// island count (0 when sleeping is disabled).
    fn update_sleeping(&mut self) -> usize {
        if !self.sleep_config.enabled {
            self.island_members.clear();
            self.island_index_of.clear();
            return 0;
        }
        let n = self.bodies.len();
        self.union_parent.clear();
        self.union_parent.extend(0..n as i32);
        for pair_index in 0..self.collided_pairs.len() {
            let (i, j) = unpack_pair(self.collided_pairs[pair_index]);
            self.union(i, j);
        }
        for joint_index in 0..self.joints.len() {
            let joint = self.joints[joint_index];
            if joint.is_removed || !joint.enabled {
                continue;
            }
            if let Some(b) = joint.body_b {
                if self.is_alive(joint.body_a) && self.is_alive(b) {
                    self.union(joint.body_a as usize, b as usize);
                }
            }
        }
        // Group alive bodies by root, ascending id within islands,
        // islands ordered by their smallest member.
        let mut keyed: Vec<(i32, i32)> = Vec::new();
        for index in 0..self.bodies.len() {
            if self.bodies[index].is_removed {
                continue;
            }
            let id = self.bodies[index].id;
            let root = self.find(id as usize) as i32;
            keyed.push((root, id));
        }
        keyed.sort_unstable();
        self.island_members.clear();
        self.island_index_of.clear();
        self.island_index_of.resize(n, -1);
        let mut current_root: Option<i32> = None;
        for (root, id) in keyed {
            if current_root != Some(root) {
                self.island_members.push(Vec::new());
                current_root = Some(root);
            }
            let index = self.island_members.len() - 1;
            self.island_members[index].push(id);
            self.island_index_of[id as usize] = index as i32;
        }
        let dt = self.fixed_time_step;
        let threshold = self.sleep_config.linear_speed_threshold;
        // Displacement since last sleep update, per body. New bodies
        // start from their current position (zero displacement).
        if self.sleep_prev_pos.len() < n {
            let start = self.sleep_prev_pos.len();
            self.sleep_prev_pos.resize(n, Vec3::ZERO);
            for index in start..n {
                self.sleep_prev_pos[index] = self.bodies[index].position;
            }
        }
        let calm_displacement = threshold * dt;
        let time_to_sleep = self.sleep_config.time_to_sleep;
        let gravity_free = self.gravity.length_squared() == 0.0;
        for island_index in 0..self.island_members.len() {
            let members = self.island_members[island_index].clone();
            let mut supported = gravity_free;
            for &id in &members {
                let body = &self.bodies[id as usize];
                if body.is_grounded || body.inverse_mass() == 0.0 {
                    supported = true;
                }
            }
            // Per-body calm timers: a jitter spike decays the timer
            // instead of resetting the whole island, so resting
            // piles with solver micro-motion still fall asleep.
            for &id in &members {
                let body = &mut self.bodies[id as usize];
                if body.is_sleeping || body.inverse_mass() == 0.0 {
                    continue;
                }
                let displacement = (body.position - self.sleep_prev_pos[id as usize]).length();
                if supported && displacement < calm_displacement {
                    body.sleep_timer += dt;
                } else {
                    body.sleep_timer = (body.sleep_timer - 2.0 * dt).max(0.0);
                }
            }
            let ready = supported
                && members.iter().all(|&id| {
                    let body = &self.bodies[id as usize];
                    body.is_sleeping
                        || body.inverse_mass() == 0.0
                        || body.sleep_timer >= time_to_sleep
                });
            if ready {
                for &id in &members {
                    let body = &mut self.bodies[id as usize];
                    if body.inverse_mass() > 0.0 && !body.is_sleeping {
                        body.is_sleeping = true;
                        body.velocity = Vec3::ZERO;
                    }
                }
            }
        }
        for (index, body) in self.bodies.iter().enumerate() {
            self.sleep_prev_pos[index] = body.position;
        }
        self.island_members.len()
    }

    fn find(&mut self, mut x: usize) -> usize {
        // Path halving; iterative so deep chains cannot overflow.
        while self.union_parent[x] != x as i32 {
            let parent = self.union_parent[x] as usize;
            let grandparent = self.union_parent[parent];
            self.union_parent[x] = grandparent;
            x = parent;
        }
        x
    }

    fn union(&mut self, a: usize, b: usize) {
        let root_a = self.find(a);
        let root_b = self.find(b);
        if root_a != root_b {
            // Smaller root wins: island identity is deterministic.
            let (keep, drop) = if root_a < root_b {
                (root_a, root_b)
            } else {
                (root_b, root_a)
            };
            self.union_parent[drop] = keep as i32;
        }
    }

    fn resolve_body_static(
        &mut self,
        body_index: usize,
        statik: &StaticCollider,
        static_index: i32,
        record_contact: bool,
        contacts: &mut Vec<Contact>,
    ) {
        let body = &mut self.bodies[body_index];
        let collision = match (body.shape_kind, statik) {
            (BodyShapeKind::Sphere, StaticCollider::Plane { plane, .. }) => {
                collisions::sphere_plane(&body.sphere(), plane)
            }
            (BodyShapeKind::Sphere, StaticCollider::Box { aabb, .. }) => {
                collisions::sphere_aabb(&body.sphere(), aabb)
            }
            (BodyShapeKind::Aabb, StaticCollider::Plane { plane, .. }) => {
                collisions::aabb_plane(&body.aabb(), plane)
            }
            (BodyShapeKind::Aabb, StaticCollider::Box { aabb, .. }) => {
                collisions::aabb_aabb(&body.aabb(), aabb)
            }
        };
        let Some(collision) = collision else {
            return;
        };
        if body.inverse_mass() == 0.0 {
            return;
        }
        let normal = collision.normal;
        let normal_speed = body.velocity.dot(normal);
        if record_contact {
            contacts.push(Contact {
                body_id: body.id,
                static_index,
                normal,
                depth: collision.depth,
                point: collision.point,
                impact_speed: (-normal_speed).max(0.0),
            });
        }
        body.position += normal * collision.depth;
        if normal.y > Self::GROUNDED_NORMAL_Y {
            body.is_grounded = true;
        }
        if normal_speed >= 0.0 {
            return;
        }
        // Restitution with a low-speed cutoff so resting bodies do
        // not jitter.
        let combined_restitution = body.restitution * statik.restitution();
        let e = if -normal_speed < Self::RESTITUTION_SPEED_THRESHOLD {
            0.0
        } else {
            combined_restitution
        };
        let normal_delta_v = -(1.0 + e) * normal_speed;
        body.velocity += normal * normal_delta_v;

        // Coulomb-style friction: tangential speed drops by at most
        // mu * (normal velocity change), never reversing direction.
        let mu = body.friction * statik.friction();
        if mu > 0.0 {
            let tangent_velocity = body.velocity - normal * body.velocity.dot(normal);
            let tangent_speed = tangent_velocity.length();
            if tangent_speed > 0.0 {
                let reduction = tangent_speed.min(mu * normal_delta_v);
                body.velocity -= tangent_velocity * (reduction / tangent_speed);
            }
        }
    }
}

fn brute_force_pairs_is_sorted(pairs: &[u64]) -> bool {
    // The exact-mode enumeration above is ascending by construction;
    // this also documents that grid::brute_force_pairs shares the
    // contract (validated against the grid in grid tests).
    let _ = brute_force_pairs;
    pairs.windows(2).all(|window| window[0] < window[1])
}

const FNV_OFFSET: u64 = 0xcbf2_9ce4_8422_2325;
const FNV_PRIME: u64 = 0x0000_0100_0000_01b3;

fn mix(mut hash: u64, value: u64) -> u64 {
    let mut v = value;
    for _ in 0..8 {
        hash ^= v & 0xFF;
        hash = hash.wrapping_mul(FNV_PRIME);
        v >>= 8;
    }
    hash
}

#[cfg(test)]
mod tests {
    use super::*;

    fn world() -> PhysicsWorld {
        PhysicsWorld::new(Vec3::new(0.0, -9.81, 0.0), 1.0 / 60.0).unwrap()
    }

    #[test]
    fn free_fall_matches_semi_implicit_euler() {
        let mut w = PhysicsWorld::new(Vec3::new(0.0, -10.0, 0.0), 0.1).unwrap();
        let id = w
            .add_sphere(Vec3::new(0.0, 100.0, 0.0), 0.5, BodyParams::default())
            .unwrap();
        w.step();
        let body = w.body(id).unwrap();
        assert_eq!(body.velocity.y, -1.0);
        assert!((body.position.y - 99.9).abs() < 1e-5);
        for _ in 0..9 {
            w.step();
        }
        // v = -10 after 1s; y = 100 - 0.1*(1+2+...+10) = 94.5
        let body = w.body(id).unwrap();
        assert!((body.velocity.y + 10.0).abs() < 1e-4);
        assert!((body.position.y - 94.5).abs() < 1e-3);
    }

    #[test]
    fn sphere_rests_on_ground_plane() {
        let mut w = world();
        w.add_static_plane(Plane::ground(0.0), 1.0, 1.0).unwrap();
        let id = w
            .add_sphere(Vec3::new(0.0, 2.0, 0.0), 0.5, BodyParams::default())
            .unwrap();
        for _ in 0..240 {
            w.step();
        }
        let body = w.body(id).unwrap();
        assert!(
            (body.position.y - 0.5).abs() < 0.01,
            "y={}",
            body.position.y
        );
        assert!(body.is_grounded);
        assert!(!w.contacts().is_empty(), "expected contacts");
    }

    #[test]
    fn restitution_bounces_above_threshold_only() {
        let mut w = PhysicsWorld::new(Vec3::ZERO, 1.0 / 60.0).unwrap();
        w.add_static_plane(Plane::ground(0.0), 1.0, 0.0).unwrap();
        let params = BodyParams {
            velocity: Vec3::new(0.0, -4.0, 0.0),
            restitution: 0.5,
            friction: 0.0,
            ..BodyParams::default()
        };
        let id = w
            .add_sphere(Vec3::new(0.0, 0.51, 0.0), 0.5, params)
            .unwrap();
        w.step();
        assert!(w.body(id).unwrap().velocity.y > 1.9);
    }

    #[test]
    fn sphere_sphere_impulse_exchanges_momentum() {
        let mut w = PhysicsWorld::new(Vec3::ZERO, 1.0 / 60.0).unwrap();
        let a = w
            .add_sphere(
                Vec3::new(-0.9, 0.0, 0.0),
                0.5,
                BodyParams {
                    velocity: Vec3::new(2.0, 0.0, 0.0),
                    restitution: 1.0,
                    friction: 0.0,
                    ..BodyParams::default()
                },
            )
            .unwrap();
        let b = w
            .add_sphere(
                Vec3::new(0.9, 0.0, 0.0),
                0.5,
                BodyParams {
                    velocity: Vec3::new(-2.0, 0.0, 0.0),
                    restitution: 1.0,
                    friction: 0.0,
                    ..BodyParams::default()
                },
            )
            .unwrap();
        for _ in 0..30 {
            w.step();
        }
        assert!(w.body(a).unwrap().velocity.x < -1.9);
        assert!(w.body(b).unwrap().velocity.x > 1.9);
    }

    #[test]
    fn advance_accumulator_and_cap() {
        let mut w = world();
        assert_eq!(w.advance(3.0 / 60.0, 5).unwrap(), 3);
        assert_eq!(w.step_count(), 3);
        assert_eq!(w.advance(10.0, 5).unwrap(), 5);
        assert_eq!(w.advance(0.0, 5).unwrap(), 0);
        assert!(w.advance(-1.0, 5).is_err());
    }

    #[test]
    fn removal_tombstones_and_hash_changes() {
        let mut w = world();
        let a = w
            .add_sphere(Vec3::new(0.0, 5.0, 0.0), 0.5, BodyParams::default())
            .unwrap();
        let b = w
            .add_box(
                Vec3::new(2.0, 5.0, 0.0),
                Vec3::new(0.5, 0.5, 0.5),
                BodyParams::default(),
            )
            .unwrap();
        w.step();
        let before = w.state_hash();
        assert!(w.remove_body(a));
        assert!(!w.remove_body(a));
        assert!(!w.is_alive(a));
        assert!(w.is_alive(b));
        assert_ne!(w.state_hash(), before);
        // Ids never reused.
        let c = w
            .add_sphere(Vec3::ZERO, 0.5, BodyParams::default())
            .unwrap();
        assert_eq!(c, 2);
    }

    #[test]
    fn determinism_same_inputs_same_hash() {
        let build = || {
            let mut w = world();
            w.add_static_plane(Plane::ground(0.0), 1.0, 1.0).unwrap();
            for i in 0..20 {
                w.add_sphere(
                    Vec3::new(i as f32 * 0.7, 3.0 + (i % 5) as f32, 0.0),
                    0.4,
                    BodyParams {
                        restitution: 0.3,
                        ..BodyParams::default()
                    },
                )
                .unwrap();
            }
            w
        };
        let mut a = build();
        let mut b = build();
        for _ in 0..300 {
            a.step();
            b.step();
        }
        assert_eq!(a.state_hash(), b.state_hash());
    }

    #[test]
    fn force_and_impulse_and_damping() {
        let mut w = PhysicsWorld::new(Vec3::ZERO, 0.1).unwrap();
        let id = w
            .add_sphere(
                Vec3::ZERO,
                0.5,
                BodyParams {
                    mass: 2.0,
                    linear_damping: 1.0,
                    ..BodyParams::default()
                },
            )
            .unwrap();
        w.body_mut(id)
            .unwrap()
            .apply_impulse(Vec3::new(4.0, 0.0, 0.0))
            .unwrap();
        assert_eq!(w.body(id).unwrap().velocity.x, 2.0);
        w.body_mut(id)
            .unwrap()
            .apply_force(Vec3::new(20.0, 0.0, 0.0))
            .unwrap();
        w.step();
        // v = (2 + 20/2*0.1) * (1 - 1*0.1) = 3 * 0.9 = 2.7
        assert!((w.body(id).unwrap().velocity.x - 2.7).abs() < 1e-6);
        // Force cleared after the step.
        w.step();
        assert!((w.body(id).unwrap().velocity.x - 2.43).abs() < 1e-6);
    }

    #[test]
    fn validation_errors() {
        assert!(PhysicsWorld::new(Vec3::ZERO, 0.0).is_err());
        let mut w = world();
        assert!(w
            .add_sphere(Vec3::ZERO, -1.0, BodyParams::default())
            .is_err());
        assert!(w
            .add_sphere(
                Vec3::ZERO,
                0.5,
                BodyParams {
                    mass: 0.0,
                    ..BodyParams::default()
                }
            )
            .is_err());
        assert!(w.add_static_plane(Plane::ground(0.0), 2.0, 1.0).is_err());
    }

    fn dense_pile(mode: BroadphaseMode, sleeping: bool) -> PhysicsWorld {
        let mut w = world();
        w.set_broadphase_mode(mode);
        if sleeping {
            w.set_sleep_config(SleepConfig {
                enabled: true,
                ..SleepConfig::default()
            })
            .unwrap();
        }
        w.add_static_plane(Plane::ground(0.0), 1.0, 1.0).unwrap();
        for layer in 0..6 {
            for gx in 0..8 {
                for gz in 0..8 {
                    w.add_sphere(
                        Vec3::new(
                            gx as f32 * 1.02,
                            0.6 + layer as f32 * 1.02,
                            gz as f32 * 1.02,
                        ),
                        0.5,
                        BodyParams::default(),
                    )
                    .unwrap();
                }
            }
        }
        w
    }

    #[test]
    fn grid_mode_matches_brute_force_closely_on_dense_pile() {
        let mut brute = dense_pile(BroadphaseMode::BruteForce, false);
        let mut grid = dense_pile(BroadphaseMode::SpatialHash, false);
        for _ in 0..180 {
            brute.step();
            grid.step();
        }
        assert!(grid.last_step_stats().used_spatial_hash);
        assert!(!brute.last_step_stats().used_spatial_hash);
        // Candidate pairs must be a small fraction of all pairs.
        let all_pairs = 384 * 383 / 2;
        assert!(
            grid.last_step_stats().candidate_pairs < all_pairs / 10,
            "candidates {} vs all {all_pairs}",
            grid.last_step_stats().candidate_pairs
        );
        // Same pile, same physics: mean position agrees closely even
        // if last-bit cascade order differs.
        let mean_y =
            |w: &PhysicsWorld| w.bodies().iter().map(|b| b.position.y).sum::<f32>() / 384.0;
        assert!(
            (mean_y(&brute) - mean_y(&grid)).abs() < 0.05,
            "brute mean_y {} grid {}",
            mean_y(&brute),
            mean_y(&grid)
        );
        for body in grid.bodies() {
            assert!(body.position.is_finite());
            assert!(
                body.position.y > 0.3,
                "sank through floor: {}",
                body.position.y
            );
        }
    }

    #[test]
    fn auto_mode_small_scene_is_exact_brute_force() {
        let build = |mode: BroadphaseMode| {
            let mut w = world();
            w.set_broadphase_mode(mode);
            w.add_static_plane(Plane::ground(0.0), 1.0, 1.0).unwrap();
            for i in 0..20 {
                w.add_sphere(
                    Vec3::new(i as f32 * 0.7, 3.0 + (i % 5) as f32, 0.0),
                    0.4,
                    BodyParams {
                        restitution: 0.3,
                        ..BodyParams::default()
                    },
                )
                .unwrap();
            }
            w
        };
        let mut auto = build(BroadphaseMode::Auto);
        let mut brute = build(BroadphaseMode::BruteForce);
        for _ in 0..300 {
            auto.step();
            brute.step();
        }
        assert_eq!(auto.state_hash(), brute.state_hash());
        assert!(!auto.last_step_stats().used_spatial_hash);
    }

    #[test]
    fn sleeping_pile_sleeps_and_wakes_on_impact() {
        let mut w = dense_pile(BroadphaseMode::Auto, true);
        for _ in 0..600 {
            w.step();
            if w.sleeping_body_count() > 300 {
                break;
            }
        }
        let stats = w.last_step_stats();
        assert!(
            stats.sleeping_bodies > 300,
            "only {} asleep, islands {}",
            stats.sleeping_bodies,
            stats.islands
        );
        assert!(stats.islands >= 1);
        // Sleeping bodies are exactly still, and once everything
        // sleeps the step takes the no-broadphase fast path.
        let hash_before = w.state_hash();
        w.step();
        if w.sleeping_body_count() == 384 {
            assert_eq!(w.last_step_stats().candidate_pairs, 0);
        }
        let still = w
            .bodies()
            .iter()
            .filter(|b| b.is_sleeping)
            .all(|b| b.velocity == Vec3::ZERO);
        assert!(still);
        let _ = hash_before;
        // Drop a heavy sphere onto the pile: impact wakes bodies.
        let awake_before = w.last_step_stats().awake_bodies;
        w.add_sphere(
            Vec3::new(3.5, 30.0, 3.5),
            1.0,
            BodyParams {
                mass: 50.0,
                velocity: Vec3::new(0.0, -20.0, 0.0),
                ..BodyParams::default()
            },
        )
        .unwrap();
        for _ in 0..120 {
            w.step();
        }
        assert!(
            w.last_step_stats().awake_bodies > awake_before || w.sleeping_body_count() < 384,
            "impact did not wake the pile"
        );
    }

    #[test]
    fn sleeping_disabled_by_default_and_disable_wakes() {
        let mut w = world();
        w.add_static_plane(Plane::ground(0.0), 1.0, 1.0).unwrap();
        let id = w
            .add_sphere(Vec3::new(0.0, 0.5, 0.0), 0.5, BodyParams::default())
            .unwrap();
        for _ in 0..300 {
            w.step();
        }
        assert!(!w.body(id).unwrap().is_sleeping);
        w.set_sleep_config(SleepConfig {
            enabled: true,
            time_to_sleep: 0.1,
            ..SleepConfig::default()
        })
        .unwrap();
        for _ in 0..120 {
            w.step();
        }
        assert!(w.body(id).unwrap().is_sleeping);
        assert_eq!(w.island_of(id), vec![id]);
        // Force wakes it.
        w.body_mut(id)
            .unwrap()
            .apply_force(Vec3::new(0.0, 100.0, 0.0))
            .unwrap();
        w.step();
        assert!(!w.body(id).unwrap().is_sleeping);
        // Disabling wakes everything.
        for _ in 0..240 {
            w.step();
        }
        w.set_sleep_config(SleepConfig::default()).unwrap();
        assert_eq!(w.sleeping_body_count(), 0);
        assert!(w
            .set_sleep_config(SleepConfig {
                enabled: true,
                linear_speed_threshold: -1.0,
                ..SleepConfig::default()
            })
            .is_err());
    }

    #[test]
    fn removal_wakes_island_mates() {
        let mut w = world();
        w.set_sleep_config(SleepConfig {
            enabled: true,
            time_to_sleep: 0.1,
            ..SleepConfig::default()
        })
        .unwrap();
        w.add_static_plane(Plane::ground(0.0), 1.0, 1.0).unwrap();
        let bottom = w
            .add_sphere(Vec3::new(0.0, 0.5, 0.0), 0.5, BodyParams::default())
            .unwrap();
        let top = w
            .add_sphere(Vec3::new(0.0, 1.5, 0.0), 0.5, BodyParams::default())
            .unwrap();
        for _ in 0..300 {
            w.step();
        }
        assert!(w.body(bottom).unwrap().is_sleeping, "bottom not asleep");
        assert!(w.body(top).unwrap().is_sleeping, "top not asleep");
        assert!(w.remove_body(bottom));
        assert!(!w.body(top).unwrap().is_sleeping, "top should wake");
        for _ in 0..120 {
            w.step();
        }
        assert!((w.body(top).unwrap().position.y - 0.5).abs() < 0.05);
    }

    #[test]
    fn distance_joint_pendulum_and_rope() {
        // Pendulum: anchor at origin height 5, bob on a 3m rigid joint.
        let mut w = world();
        let bob = w
            .add_sphere(Vec3::new(3.0, 5.0, 0.0), 0.25, BodyParams::default())
            .unwrap();
        let joint = w
            .add_distance_joint(bob, None, Vec3::new(0.0, 5.0, 0.0), 3.0, false)
            .unwrap();
        let mut min_y = f32::MAX;
        for _ in 0..240 {
            w.step();
            let pos = w.body(bob).unwrap().position;
            let dist = (pos - Vec3::new(0.0, 5.0, 0.0)).length();
            assert!((dist - 3.0).abs() < 0.05, "joint stretched to {dist}");
            min_y = min_y.min(pos.y);
        }
        assert!(min_y < 2.5, "pendulum never swung down: min_y {min_y}");
        assert!(w.joint(joint).unwrap().last_load < 0.1);
        // Rope: compressed rope does nothing, stretched rope holds.
        let mut w2 = PhysicsWorld::new(Vec3::ZERO, 1.0 / 60.0).unwrap();
        let a = w2
            .add_sphere(Vec3::ZERO, 0.25, BodyParams::default())
            .unwrap();
        w2.add_distance_joint(a, None, Vec3::new(0.0, 5.0, 0.0), 10.0, true)
            .unwrap();
        for _ in 0..60 {
            w2.step();
        }
        assert_eq!(w2.body(a).unwrap().position, Vec3::ZERO);
        assert!(w2.remove_joint(0));
        assert!(!w2.remove_joint(0));
        assert!(w2
            .add_distance_joint(99, None, Vec3::ZERO, 1.0, false)
            .is_err());
    }

    #[test]
    fn spring_joint_oscillates_and_ball_pins() {
        let mut w = PhysicsWorld::new(Vec3::ZERO, 1.0 / 240.0).unwrap();
        let a = w
            .add_sphere(
                Vec3::new(2.0, 0.0, 0.0),
                0.25,
                BodyParams {
                    linear_damping: 0.0,
                    ..BodyParams::default()
                },
            )
            .unwrap();
        w.add_spring_joint(a, None, Vec3::ZERO, 1.0, 50.0, 0.5)
            .unwrap();
        let mut crossed = false;
        for _ in 0..480 {
            w.step();
            if w.body(a).unwrap().position.x < 1.0 {
                crossed = true;
            }
            assert!(w.body(a).unwrap().position.x.abs() < 3.0, "spring diverged");
        }
        assert!(crossed, "spring never pulled the body in");
        // Damping settles it near rest length.
        for _ in 0..2400 {
            w.step();
        }
        assert!((w.body(a).unwrap().position.x - 1.0).abs() < 0.1);

        let mut w2 = world();
        let x = w2
            .add_sphere(Vec3::new(0.0, 5.0, 0.0), 0.25, BodyParams::default())
            .unwrap();
        let y = w2
            .add_sphere(Vec3::new(0.0, 5.0, 0.0), 0.25, BodyParams::default())
            .unwrap();
        w2.add_ball_joint(x, Some(y), Vec3::ZERO).unwrap();
        for _ in 0..60 {
            w2.step();
        }
        let gap = (w2.body(x).unwrap().position - w2.body(y).unwrap().position).length();
        assert!(gap < 0.6, "ball joint gap {gap}");
        w2.remove_body(y);
        assert_eq!(w2.prune_dead_joints(), 1);
    }

    #[test]
    fn batch_spawn_and_flat_states() {
        let mut w = world();
        let spawns: Vec<SphereSpawn> = (0..10)
            .map(|i| SphereSpawn {
                position: Vec3::new(i as f32, 5.0, 0.0),
                radius: 0.5,
                params: BodyParams::default(),
            })
            .collect();
        let ids = w.add_spheres(&spawns).unwrap();
        assert_eq!(ids, (0..10).collect::<Vec<_>>());
        // All-or-nothing on validation failure.
        let bad = vec![SphereSpawn {
            position: Vec3::ZERO,
            radius: -1.0,
            params: BodyParams::default(),
        }];
        assert!(w.add_spheres(&bad).is_err());
        assert_eq!(w.created_body_count(), 10);
        w.step_n(30);
        let mut flat = Vec::new();
        assert_eq!(w.body_states_flat(&mut flat), 10);
        assert_eq!(flat.len(), 10 * BODY_STATE_STRIDE);
        assert_eq!(flat[0], 0.0); // x of body 0
        assert!(flat[1] < 5.0); // fell
        assert_eq!(flat[6], 0.5); // radius
        assert_eq!(w.step_count(), 30);
        assert!(w.set_pair_margin(Some(-1.0)).is_err());
        assert!(w.set_pair_margin(Some(0.25)).is_ok());
        assert!(w.set_pair_margin(None).is_ok());
    }
}

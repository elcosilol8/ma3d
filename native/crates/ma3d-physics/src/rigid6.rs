//! Six-degree-of-freedom rigid-body world (wave 9): dynamic
//! oriented boxes and spheres with rotation, torque, friction
//! and restitution, colliding with each other and with static
//! planes/boxes.
//!
//! This is the rotational counterpart of the translation-only
//! [`super::world::PhysicsWorld`]. It lives beside it rather than
//! replacing it: the old world's semantics are pinned bit-exact
//! against Kotlin by equivalence vectors, and this world is new
//! capability (dynamic AABB/OBB vs dynamic AABB/OBB was the
//! documented gap) with its own determinism contract.
//!
//! Solver: sequential impulses over contact manifolds
//! ([`super::rotation::manifold_obb_obb`] face clipping gives a
//! resting box four support points), with
//!
//! - accumulated normal impulses clamped non-negative,
//! - two tangent friction impulses clamped by `mu * accumulated
//!   normal` (Coulomb cone approximated as a pyramid),
//! - restitution as a velocity target only above an impact-speed
//!   threshold, so resting contacts do not jitter-bounce,
//! - Baumgarte positional bias inside the velocity solve plus a
//!   split positional projection after it, both slop-aware,
//! - gyroscopic term in torque integration
//!   ([`super::rotation::angular_acceleration`]),
//! - exact exponential-map orientation integration.
//!
//! Broadphase pair generation runs through
//! [`super::cascade::CascadeGrid`] over world AABBs, so a scene
//! mixing crates and a warehouse-sized body stays near-linear;
//! pairs come out sorted, manifolds are built in pair order, and
//! the solver walks contacts in that fixed order. No hash-map
//! iteration, no wall clock: same construction + same inputs =>
//! bit-identical [`World6::state_hash`], which the tests pin
//! across two independently built worlds.
//!
//! Sleeping is opt-in (off by default): contact islands whose
//! bodies all stay below linear+angular speed thresholds while
//! supported fall asleep and act static until a hard impact,
//! force, torque or impulse wakes them.

use super::cascade::{CascadeEntry, CascadeGrid};
use super::rotation::{
    angular_acceleration, manifold_obb_obb, manifold_obb_plane, obb_obb, obb_sphere,
    point_velocity, ray_obb, sphere_obb, torque_from_force_at_point, Inertia, ManifoldPoint, Mat3,
    Obb, Quat,
};
use super::world::SleepConfig;
use super::{collisions, PhysicsError, PhysicsResult, Plane, Sphere, Vec3};

/// Dynamic shape of a [`Body6`].
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Shape6 {
    Box { half_extents: Vec3 },
    Sphere { radius: f32 },
}

impl Shape6 {
    fn validate(&self) -> PhysicsResult<()> {
        match *self {
            Shape6::Box { half_extents } => {
                if !half_extents.is_finite()
                    || half_extents.x <= 0.0
                    || half_extents.y <= 0.0
                    || half_extents.z <= 0.0
                {
                    return Err(PhysicsError("halfExtents must be positive and finite"));
                }
            }
            Shape6::Sphere { radius } => {
                if !radius.is_finite() || radius <= 0.0 {
                    return Err(PhysicsError("radius must be > 0"));
                }
            }
        }
        Ok(())
    }

    fn inertia(&self, mass: f32) -> PhysicsResult<Inertia> {
        match *self {
            Shape6::Box { half_extents } => Inertia::solid_box(mass, half_extents),
            Shape6::Sphere { radius } => Inertia::solid_sphere(mass, radius),
        }
    }

    /// Characteristic size exported in flat state records
    /// (bounding radius).
    #[must_use]
    pub fn bounding_radius(&self) -> f32 {
        match *self {
            Shape6::Box { half_extents } => half_extents.length(),
            Shape6::Sphere { radius } => radius,
        }
    }
}

/// Creation parameters for a [`Body6`], defaults matching the
/// translation-only world (restitution 0, friction 0.5,
/// gravity scale 1, no damping, all layers).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Body6Params {
    pub velocity: Vec3,
    pub angular_velocity: Vec3,
    pub orientation: Quat,
    pub mass: f32,
    pub restitution: f32,
    pub friction: f32,
    pub gravity_scale: f32,
    pub linear_damping: f32,
    pub angular_damping: f32,
    /// Multiplier on the shape-derived inertia (gameplay tuning;
    /// 1.0 = physical solid).
    pub inertia_scale: f32,
    /// Rotation locked: inverse inertia zero, orientation fixed
    /// (kinematic-feeling platforms that still collide as OBBs).
    pub lock_rotation: bool,
    pub collision_layer: i32,
    pub collision_mask: i32,
}

impl Default for Body6Params {
    fn default() -> Self {
        Self {
            velocity: Vec3::ZERO,
            angular_velocity: Vec3::ZERO,
            orientation: Quat::IDENTITY,
            mass: 1.0,
            restitution: 0.0,
            friction: 0.5,
            gravity_scale: 1.0,
            linear_damping: 0.0,
            angular_damping: 0.0,
            inertia_scale: 1.0,
            lock_rotation: false,
            collision_layer: -1,
            collision_mask: -1,
        }
    }
}

/// A dynamic 6DOF body. `id` is assigned in creation order and
/// never changes; removal tombstones it.
#[derive(Debug, Clone, PartialEq)]
pub struct Body6 {
    pub id: i32,
    pub position: Vec3,
    pub orientation: Quat,
    pub velocity: Vec3,
    pub angular_velocity: Vec3,
    pub shape: Shape6,
    pub mass: f32,
    pub inertia: Inertia,
    pub restitution: f32,
    pub friction: f32,
    pub gravity_scale: f32,
    pub linear_damping: f32,
    pub angular_damping: f32,
    pub collision_layer: i32,
    pub collision_mask: i32,
    pub is_grounded: bool,
    pub is_sleeping: bool,
    pub is_removed: bool,
    accumulated_force: Vec3,
    accumulated_torque: Vec3,
    /// Split-impulse pseudo velocities: positional correction
    /// integrated into the pose after the velocity solve, never
    /// into real velocity (so correction cannot add energy).
    pseudo_velocity: Vec3,
    pseudo_angular_velocity: Vec3,
    sleep_timer: f32,
}

impl Body6 {
    fn new(id: i32, position: Vec3, shape: Shape6, params: Body6Params) -> PhysicsResult<Self> {
        if !position.is_finite()
            || !params.velocity.is_finite()
            || !params.angular_velocity.is_finite()
            || !params.orientation.is_finite()
        {
            return Err(PhysicsError("position/velocity/orientation must be finite"));
        }
        if params.mass <= 0.0 || params.mass.is_nan() {
            return Err(PhysicsError("mass must be > 0 (or +Inf)"));
        }
        if !params.restitution.is_finite()
            || params.restitution < 0.0
            || !params.friction.is_finite()
            || params.friction < 0.0
        {
            return Err(PhysicsError("restitution/friction must be >= 0"));
        }
        if !params.gravity_scale.is_finite()
            || !params.linear_damping.is_finite()
            || params.linear_damping < 0.0
            || !params.angular_damping.is_finite()
            || params.angular_damping < 0.0
        {
            return Err(PhysicsError(
                "gravityScale/damping must be finite, damping >= 0",
            ));
        }
        if !params.inertia_scale.is_finite() || params.inertia_scale <= 0.0 {
            return Err(PhysicsError("inertiaScale must be > 0"));
        }
        shape.validate()?;
        let inertia = if params.lock_rotation || params.mass.is_infinite() {
            Inertia::LOCKED
        } else {
            shape.inertia(params.mass)?.scaled(params.inertia_scale)
        };
        Ok(Self {
            id,
            position,
            orientation: params.orientation.normalized(),
            velocity: params.velocity,
            angular_velocity: if params.lock_rotation {
                Vec3::ZERO
            } else {
                params.angular_velocity
            },
            shape,
            mass: params.mass,
            inertia,
            restitution: params.restitution,
            friction: params.friction,
            gravity_scale: params.gravity_scale,
            linear_damping: params.linear_damping,
            angular_damping: params.angular_damping,
            collision_layer: params.collision_layer,
            collision_mask: params.collision_mask,
            is_grounded: false,
            is_sleeping: false,
            is_removed: false,
            accumulated_force: Vec3::ZERO,
            accumulated_torque: Vec3::ZERO,
            pseudo_velocity: Vec3::ZERO,
            pseudo_angular_velocity: Vec3::ZERO,
            sleep_timer: 0.0,
        })
    }

    #[must_use]
    pub fn inverse_mass(&self) -> f32 {
        if self.mass.is_infinite() || self.is_sleeping {
            0.0
        } else {
            1.0 / self.mass
        }
    }

    /// World-space inverse inertia tensor; zero while sleeping
    /// (sleeping bodies act static in the solver).
    #[must_use]
    pub fn world_inverse_inertia(&self) -> Mat3 {
        if self.is_sleeping {
            Mat3::diagonal(Vec3::ZERO)
        } else {
            self.inertia.world_inverse_tensor(self.orientation)
        }
    }

    /// The body's oriented box (sphere bodies report their
    /// bounding cube; prefer [`Body6::sphere`] for those).
    #[must_use]
    pub fn obb(&self) -> Obb {
        let half_extents = match self.shape {
            Shape6::Box { half_extents } => half_extents,
            Shape6::Sphere { radius } => Vec3::new(radius, radius, radius),
        };
        Obb {
            center: self.position,
            half_extents,
            orientation: self.orientation,
        }
    }

    #[must_use]
    pub fn sphere(&self) -> Sphere {
        Sphere {
            center: self.position,
            radius: self.shape.bounding_radius(),
        }
    }

    /// Tight world AABB for broadphase insertion.
    #[must_use]
    pub fn world_aabb(&self) -> super::Aabb {
        match self.shape {
            Shape6::Box { .. } => self.obb().world_aabb(),
            Shape6::Sphere { radius } => super::Aabb::from_min_max_unchecked(
                self.position - Vec3::new(radius, radius, radius),
                self.position + Vec3::new(radius, radius, radius),
            ),
        }
    }

    /// Velocity of a world-space point rigidly attached to the body.
    #[must_use]
    pub fn velocity_at_point(&self, point: Vec3) -> Vec3 {
        point_velocity(self.position, self.velocity, self.angular_velocity, point)
    }

    /// Queue a force at the centre of mass for the next step.
    pub fn apply_force(&mut self, force: Vec3) -> PhysicsResult<()> {
        if !force.is_finite() {
            return Err(PhysicsError("force must be finite"));
        }
        self.accumulated_force += force;
        Ok(())
    }

    /// Queue a force at a world point: linear force plus torque
    /// `r x F` about the centre of mass.
    pub fn apply_force_at_point(&mut self, force: Vec3, point: Vec3) -> PhysicsResult<()> {
        if !force.is_finite() || !point.is_finite() {
            return Err(PhysicsError("force/point must be finite"));
        }
        self.accumulated_force += force;
        self.accumulated_torque += torque_from_force_at_point(self.position, point, force);
        Ok(())
    }

    /// Queue a pure torque (N*m, world frame) for the next step.
    pub fn apply_torque(&mut self, torque: Vec3) -> PhysicsResult<()> {
        if !torque.is_finite() {
            return Err(PhysicsError("torque must be finite"));
        }
        self.accumulated_torque += torque;
        Ok(())
    }

    /// Instantaneous impulse at the centre of mass.
    pub fn apply_impulse(&mut self, impulse: Vec3) -> PhysicsResult<()> {
        self.apply_impulse_at_point(impulse, self.position)
    }

    /// Instantaneous impulse at a world point: linear momentum
    /// plus angular momentum `I^-1 (r x J)`. Wakes the body.
    pub fn apply_impulse_at_point(&mut self, impulse: Vec3, point: Vec3) -> PhysicsResult<()> {
        if !impulse.is_finite() || !point.is_finite() {
            return Err(PhysicsError("impulse/point must be finite"));
        }
        if impulse.length_squared() > 0.0 {
            self.wake();
        }
        if self.mass.is_infinite() {
            return Ok(());
        }
        self.velocity += impulse / self.mass;
        let angular = (point - self.position).cross(impulse);
        self.angular_velocity += self
            .inertia
            .world_inverse_tensor(self.orientation)
            .mul_vec(angular);
        Ok(())
    }

    /// Instantaneous angular impulse (change of angular momentum).
    pub fn apply_angular_impulse(&mut self, angular_impulse: Vec3) -> PhysicsResult<()> {
        if !angular_impulse.is_finite() {
            return Err(PhysicsError("angular impulse must be finite"));
        }
        if angular_impulse.length_squared() > 0.0 {
            self.wake();
        }
        self.angular_velocity += self
            .inertia
            .world_inverse_tensor(self.orientation)
            .mul_vec(angular_impulse);
        Ok(())
    }

    /// Total kinetic energy (linear + rotational), joules.
    #[must_use]
    pub fn kinetic_energy(&self) -> f32 {
        if self.mass.is_infinite() {
            return 0.0;
        }
        0.5 * self.mass * self.velocity.length_squared()
            + self
                .inertia
                .rotational_kinetic_energy(self.orientation, self.angular_velocity)
    }

    /// Angular momentum about the centre of mass, world frame.
    #[must_use]
    pub fn angular_momentum(&self) -> Vec3 {
        self.inertia
            .world_tensor(self.orientation)
            .mul_vec(self.angular_velocity)
    }

    fn wake(&mut self) {
        self.is_sleeping = false;
        self.sleep_timer = 0.0;
    }
}

/// Static collider in the 6DOF world.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Static6 {
    Plane {
        plane: Plane,
        restitution: f32,
        friction: f32,
    },
    Box {
        obb: Obb,
        restitution: f32,
        friction: f32,
    },
}

impl Static6 {
    pub fn plane(plane: Plane, restitution: f32, friction: f32) -> PhysicsResult<Self> {
        require_material(restitution, friction)?;
        Ok(Self::Plane {
            plane,
            restitution,
            friction,
        })
    }

    pub fn stat_box(obb: Obb, restitution: f32, friction: f32) -> PhysicsResult<Self> {
        require_material(restitution, friction)?;
        Ok(Self::Box {
            obb,
            restitution,
            friction,
        })
    }

    #[must_use]
    pub fn restitution(&self) -> f32 {
        match *self {
            Static6::Plane { restitution, .. } | Static6::Box { restitution, .. } => restitution,
        }
    }

    #[must_use]
    pub fn friction(&self) -> f32 {
        match *self {
            Static6::Plane { friction, .. } | Static6::Box { friction, .. } => friction,
        }
    }
}

fn require_material(restitution: f32, friction: f32) -> PhysicsResult<()> {
    if restitution.is_finite() && restitution >= 0.0 && friction.is_finite() && friction >= 0.0 {
        Ok(())
    } else {
        Err(PhysicsError("restitution/friction must be >= 0"))
    }
}

/// Public snapshot of one solved contact point from the last step.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Contact6 {
    /// Dynamic body id (the A side).
    pub body_id: i32,
    /// Other dynamic body id, or -1 for a static collider.
    pub other_body_id: i32,
    /// Static collider index, or -1 for dynamic-dynamic.
    pub static_index: i32,
    /// Direction body A must move to separate.
    pub normal: Vec3,
    pub depth: f32,
    pub point: Vec3,
    /// Closing speed along the normal before solving (>= 0).
    pub impact_speed: f32,
    /// Accumulated normal impulse applied by the solver.
    pub normal_impulse: f32,
}

/// Per-step diagnostics, honest counters from the actual step.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct StepStats6 {
    pub candidate_pairs: usize,
    pub manifolds: usize,
    pub contact_points: usize,
    pub awake_bodies: usize,
    pub sleeping_bodies: usize,
    pub islands: usize,
    /// Contacts that inherited accumulated impulses from the
    /// previous step (warm starting effectiveness diagnostic).
    pub warm_started_contacts: usize,
}

/// Floats per body in the flat state export:
/// `x y z qx qy qz qw vx vy vz wx wy wz flags shape_kind size`
/// (flags bit0 grounded, bit1 sleeping, bit2 removed;
/// `shape_kind` 0 box / 1 sphere; size = bounding radius).
pub const BODY6_STATE_STRIDE: usize = 16;

/// Floats per spawn record in the flat batch spawn:
/// `x y z qx qy qz qw hx hy hz vx vy vz wx wy wz mass
/// restitution friction shape_kind` (sphere: radius in `hx`).
pub const BODY6_SPAWN_STRIDE: usize = 20;

/// Solver tuning, exposed so games can trade stability for speed
/// explicitly instead of through hidden constants.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SolverConfig6 {
    /// Sequential-impulse iterations per step.
    pub iterations: u32,
    /// Penetration allowed before positional bias engages (m).
    pub slop: f32,
    /// Baumgarte factor: fraction of excess penetration targeted
    /// per step through the split-impulse pseudo-velocity bias.
    pub baumgarte: f32,
    /// Impact speed below which restitution is suppressed (m/s).
    pub restitution_threshold: f32,
    /// Broadphase margin: pairs whose AABBs are this close still
    /// generate manifolds next step before visible overlap.
    pub pair_margin: f32,
}

impl Default for SolverConfig6 {
    fn default() -> Self {
        Self {
            iterations: 20,
            slop: 0.005,
            baumgarte: 0.2,
            restitution_threshold: 1.0,
            pair_margin: 0.005,
        }
    }
}

impl SolverConfig6 {
    fn validate(&self) -> PhysicsResult<()> {
        if self.iterations == 0 || self.iterations > 200 {
            return Err(PhysicsError("solver iterations must be in 1..=200"));
        }
        if !self.slop.is_finite() || self.slop < 0.0 {
            return Err(PhysicsError("solver slop must be >= 0"));
        }
        if !self.baumgarte.is_finite() || !(0.0..=1.0).contains(&self.baumgarte) {
            return Err(PhysicsError("baumgarte must be in [0, 1]"));
        }
        if !self.restitution_threshold.is_finite() || self.restitution_threshold < 0.0 {
            return Err(PhysicsError("restitution threshold must be >= 0"));
        }
        if !self.pair_margin.is_finite() || self.pair_margin < 0.0 {
            return Err(PhysicsError("pair margin must be >= 0"));
        }
        Ok(())
    }
}

/// Internal solver contact with accumulated impulses.
#[derive(Debug, Clone)]
struct SolverContact {
    a: usize,
    /// Body index of B, or `None` for static.
    b: Option<usize>,
    static_index: i32,
    point: Vec3,
    normal: Vec3,
    depth: f32,
    restitution: f32,
    friction: f32,
    /// Pre-solve closing speed along the normal (>= 0).
    impact_speed: f32,
    normal_impulse: f32,
    pseudo_impulse: f32,
    tangent_impulse: [f32; 2],
    tangents: [Vec3; 2],
}

/// The 6DOF world. Fixed timestep, deterministic order.
#[derive(Debug)]
pub struct World6 {
    gravity: Vec3,
    fixed_time_step: f32,
    bodies: Vec<Body6>,
    statics: Vec<Static6>,
    contacts: Vec<Contact6>,
    solver: SolverConfig6,
    sleep: SleepConfig,
    angular_sleep_threshold: f32,
    step_count: i64,
    accumulator: f32,
    last_stats: StepStats6,
    cascade: CascadeGrid,
    islands: Vec<Vec<i32>>,
    /// Previous step's solved contacts, for warm starting:
    /// accumulated impulses carry over to matching contacts so
    /// resting stacks start each step near the solution instead
    /// of re-deriving it (the difference between a stable stack
    /// and a slowly walking one).
    prev_contacts: Vec<SolverContact>,
}

impl World6 {
    pub fn new(gravity: Vec3, fixed_time_step: f32) -> PhysicsResult<Self> {
        if !gravity.is_finite() {
            return Err(PhysicsError("gravity must be finite"));
        }
        if !fixed_time_step.is_finite() || fixed_time_step <= 0.0 {
            return Err(PhysicsError("fixedTimeStep must be > 0"));
        }
        Ok(Self {
            gravity,
            fixed_time_step,
            bodies: Vec::new(),
            statics: Vec::new(),
            contacts: Vec::new(),
            solver: SolverConfig6::default(),
            sleep: SleepConfig::default(),
            angular_sleep_threshold: 0.15,
            step_count: 0,
            accumulator: 0.0,
            last_stats: StepStats6::default(),
            cascade: CascadeGrid::new(1.0, 12)?,
            islands: Vec::new(),
            prev_contacts: Vec::new(),
        })
    }

    #[must_use]
    pub fn gravity(&self) -> Vec3 {
        self.gravity
    }

    #[must_use]
    pub fn fixed_time_step(&self) -> f32 {
        self.fixed_time_step
    }

    #[must_use]
    pub fn step_count(&self) -> i64 {
        self.step_count
    }

    #[must_use]
    pub fn solver_config(&self) -> SolverConfig6 {
        self.solver
    }

    pub fn set_solver_config(&mut self, config: SolverConfig6) -> PhysicsResult<()> {
        config.validate()?;
        self.solver = config;
        Ok(())
    }

    /// Enables sleeping (off by default). `angular_threshold` is
    /// rad/s; the linear threshold/time come from [`SleepConfig`].
    pub fn set_sleeping(
        &mut self,
        config: SleepConfig,
        angular_threshold: f32,
    ) -> PhysicsResult<()> {
        if !angular_threshold.is_finite() || angular_threshold < 0.0 {
            return Err(PhysicsError("angular sleep threshold must be >= 0"));
        }
        self.sleep = config;
        self.angular_sleep_threshold = angular_threshold;
        if !config.enabled {
            self.wake_all();
        }
        Ok(())
    }

    #[must_use]
    pub fn last_step_stats(&self) -> StepStats6 {
        self.last_stats
    }

    pub fn add_box(
        &mut self,
        position: Vec3,
        half_extents: Vec3,
        params: Body6Params,
    ) -> PhysicsResult<i32> {
        self.add_body(position, Shape6::Box { half_extents }, params)
    }

    pub fn add_sphere(
        &mut self,
        position: Vec3,
        radius: f32,
        params: Body6Params,
    ) -> PhysicsResult<i32> {
        self.add_body(position, Shape6::Sphere { radius }, params)
    }

    fn add_body(
        &mut self,
        position: Vec3,
        shape: Shape6,
        params: Body6Params,
    ) -> PhysicsResult<i32> {
        let id = self.bodies.len() as i32;
        let body = Body6::new(id, position, shape, params)?;
        self.bodies.push(body);
        Ok(id)
    }

    /// Batch spawn from flat records ([`BODY6_SPAWN_STRIDE`]
    /// floats each), all-or-nothing: a bad record spawns nothing.
    /// This is the JNI crossing shape — one call per batch, never
    /// per body.
    pub fn add_bodies_flat(&mut self, flat: &[f32]) -> PhysicsResult<Vec<i32>> {
        if flat.len() % BODY6_SPAWN_STRIDE != 0 {
            return Err(PhysicsError("spawn buffer not a multiple of stride"));
        }
        let mut staged = Vec::with_capacity(flat.len() / BODY6_SPAWN_STRIDE);
        for record in flat.chunks_exact(BODY6_SPAWN_STRIDE) {
            let shape = if record[19] >= 0.5 {
                Shape6::Sphere { radius: record[7] }
            } else {
                Shape6::Box {
                    half_extents: Vec3::new(record[7], record[8], record[9]),
                }
            };
            let params = Body6Params {
                orientation: Quat::new(record[3], record[4], record[5], record[6]),
                velocity: Vec3::new(record[10], record[11], record[12]),
                angular_velocity: Vec3::new(record[13], record[14], record[15]),
                mass: record[16],
                restitution: record[17],
                friction: record[18],
                ..Body6Params::default()
            };
            let id = (self.bodies.len() + staged.len()) as i32;
            staged.push(Body6::new(
                id,
                Vec3::new(record[0], record[1], record[2]),
                shape,
                params,
            )?);
        }
        let ids: Vec<i32> = staged.iter().map(|body| body.id).collect();
        self.bodies.extend(staged);
        Ok(ids)
    }

    pub fn add_static_plane(
        &mut self,
        plane: Plane,
        restitution: f32,
        friction: f32,
    ) -> PhysicsResult<i32> {
        self.statics
            .push(Static6::plane(plane, restitution, friction)?);
        Ok(self.statics.len() as i32 - 1)
    }

    pub fn add_static_box(
        &mut self,
        obb: Obb,
        restitution: f32,
        friction: f32,
    ) -> PhysicsResult<i32> {
        self.statics
            .push(Static6::stat_box(obb, restitution, friction)?);
        Ok(self.statics.len() as i32 - 1)
    }

    #[must_use]
    pub fn body(&self, id: i32) -> Option<&Body6> {
        self.bodies.get(id as usize).filter(|body| !body.is_removed)
    }

    pub fn body_mut(&mut self, id: i32) -> Option<&mut Body6> {
        self.bodies
            .get_mut(id as usize)
            .filter(|body| !body.is_removed)
    }

    #[must_use]
    pub fn bodies(&self) -> Vec<&Body6> {
        self.bodies.iter().filter(|body| !body.is_removed).collect()
    }

    #[must_use]
    pub fn alive_body_count(&self) -> usize {
        self.bodies.iter().filter(|body| !body.is_removed).count()
    }

    #[must_use]
    pub fn sleeping_body_count(&self) -> usize {
        self.bodies
            .iter()
            .filter(|body| !body.is_removed && body.is_sleeping)
            .count()
    }

    pub fn remove_body(&mut self, id: i32) -> bool {
        let Some(body) = self.bodies.get_mut(id as usize) else {
            return false;
        };
        if body.is_removed {
            return false;
        }
        body.is_removed = true;
        body.is_sleeping = false;
        // Neighbours that were resting on it must re-evaluate.
        self.wake_all();
        true
    }

    #[must_use]
    pub fn contacts(&self) -> &[Contact6] {
        &self.contacts
    }

    #[must_use]
    pub fn islands(&self) -> &[Vec<i32>] {
        &self.islands
    }

    pub fn wake_body(&mut self, id: i32) -> bool {
        let island = self.island_of(id);
        let mut woke = false;
        for member in island {
            if let Some(body) = self.bodies.get_mut(member as usize) {
                if !body.is_removed && body.is_sleeping {
                    body.wake();
                    woke = true;
                }
            }
        }
        if let Some(body) = self.bodies.get_mut(id as usize) {
            if !body.is_removed {
                body.wake();
                woke = true;
            }
        }
        woke
    }

    pub fn wake_all(&mut self) {
        for body in &mut self.bodies {
            body.wake();
        }
    }

    #[must_use]
    pub fn island_of(&self, id: i32) -> Vec<i32> {
        for island in &self.islands {
            if island.contains(&id) {
                return island.clone();
            }
        }
        if self.body(id).is_some() {
            vec![id]
        } else {
            Vec::new()
        }
    }

    /// Flat state export for the batch JNI crossing: one
    /// [`BODY6_STATE_STRIDE`] record per created body (removed
    /// bodies included, flagged), appended to `out`. Returns the
    /// record count.
    pub fn body_states_flat(&self, out: &mut Vec<f32>) -> usize {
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
            let kind = match body.shape {
                Shape6::Box { .. } => 0.0,
                Shape6::Sphere { .. } => 1.0,
            };
            out.extend_from_slice(&[
                body.position.x,
                body.position.y,
                body.position.z,
                body.orientation.x,
                body.orientation.y,
                body.orientation.z,
                body.orientation.w,
                body.velocity.x,
                body.velocity.y,
                body.velocity.z,
                body.angular_velocity.x,
                body.angular_velocity.y,
                body.angular_velocity.z,
                flags,
                kind,
                body.shape.bounding_radius(),
            ]);
        }
        self.bodies.len()
    }

    /// Deterministic FNV-1a hash over live body state (position,
    /// orientation, velocities, flags) for replay checks.
    #[must_use]
    pub fn state_hash(&self) -> u64 {
        let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
        let mut mix = |value: u64| {
            hash ^= value;
            hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
        };
        mix(self.step_count as u64);
        for body in &self.bodies {
            mix(body.id as u64);
            mix(u64::from(body.is_removed));
            mix(u64::from(body.is_sleeping));
            for value in [
                body.position.x,
                body.position.y,
                body.position.z,
                body.orientation.x,
                body.orientation.y,
                body.orientation.z,
                body.orientation.w,
                body.velocity.x,
                body.velocity.y,
                body.velocity.z,
                body.angular_velocity.x,
                body.angular_velocity.y,
                body.angular_velocity.z,
            ] {
                mix(u64::from(value.to_bits()));
            }
        }
        hash
    }

    /// Total linear momentum of live finite-mass bodies.
    #[must_use]
    pub fn total_momentum(&self) -> Vec3 {
        self.bodies
            .iter()
            .filter(|body| !body.is_removed && body.mass.is_finite())
            .fold(Vec3::ZERO, |acc, body| acc + body.velocity * body.mass)
    }

    /// Total kinetic energy of live bodies.
    #[must_use]
    pub fn total_kinetic_energy(&self) -> f32 {
        self.bodies
            .iter()
            .filter(|body| !body.is_removed)
            .map(Body6::kinetic_energy)
            .sum()
    }

    /// Closest ray hit among dynamic bodies and static boxes
    /// (planes included). Returns `(distance, normal, body_id,
    /// static_index)` with -1 for the absent side.
    #[must_use]
    pub fn raycast(
        &self,
        origin: Vec3,
        direction: Vec3,
        max_distance: f32,
    ) -> Option<(f32, Vec3, i32, i32)> {
        let dir = direction.normalized_or(Vec3::UNIT_Z);
        let ray = super::query::Ray {
            origin,
            direction: dir,
            max_distance,
        };
        let mut best: Option<(f32, Vec3, i32, i32)> = None;
        let mut consider = |t: f32, normal: Vec3, body_id: i32, static_index: i32| {
            if t >= 0.0 && t <= max_distance && best.map_or(true, |(bt, _, _, _)| t < bt) {
                best = Some((t, normal, body_id, static_index));
            }
        };
        for body in &self.bodies {
            if body.is_removed {
                continue;
            }
            match body.shape {
                Shape6::Box { .. } => {
                    if let Some((t, normal)) = ray_obb(origin, dir, &body.obb()) {
                        consider(t, normal, body.id, -1);
                    }
                }
                Shape6::Sphere { radius } => {
                    let sphere = Sphere {
                        center: body.position,
                        radius,
                    };
                    if let Some((t, normal)) = super::query::ray_sphere(&ray, &sphere) {
                        consider(t, normal, body.id, -1);
                    }
                }
            }
        }
        for (index, stat) in self.statics.iter().enumerate() {
            match stat {
                Static6::Box { obb, .. } => {
                    if let Some((t, normal)) = ray_obb(origin, dir, obb) {
                        consider(t, normal, -1, index as i32);
                    }
                }
                Static6::Plane { plane, .. } => {
                    if let Some((t, normal)) = super::query::ray_plane(&ray, plane) {
                        consider(t, normal, -1, index as i32);
                    }
                }
            }
        }
        best
    }
}

impl World6 {
    /// Advances one fixed step: integrate forces/torques,
    /// integrate poses, build manifolds from cascade pairs and
    /// statics, solve velocity impulses, project positions,
    /// update sleep islands.
    // One linear script of solver phases, by design (splitting
    // would scatter the phase order that determinism depends on).
    #[allow(clippy::too_many_lines)]
    pub fn step(&mut self) {
        let dt = self.fixed_time_step;
        self.step_count += 1;

        // 1. Forces -> velocities (semi-implicit Euler, same
        //    order as the translation-only world).
        for body in &mut self.bodies {
            if body.is_removed {
                continue;
            }
            let force = body.accumulated_force;
            let torque = body.accumulated_torque;
            body.accumulated_force = Vec3::ZERO;
            body.accumulated_torque = Vec3::ZERO;
            if body.is_sleeping {
                if force.length_squared() > 0.0 || torque.length_squared() > 0.0 {
                    body.wake();
                } else {
                    continue;
                }
            }
            if body.mass.is_finite() {
                let accel = self.gravity * body.gravity_scale + force / body.mass;
                body.velocity += accel * dt;
                let alpha = angular_acceleration(
                    body.inertia,
                    body.orientation,
                    body.angular_velocity,
                    torque,
                );
                body.angular_velocity += alpha * dt;
            }
            // Exponential damping, frame-rate independent form
            // 1/(1 + d*dt) (stable for any d, exact at d=0).
            body.velocity *= 1.0 / (1.0 + body.linear_damping * dt);
            body.angular_velocity *= 1.0 / (1.0 + body.angular_damping * dt);
        }

        // 2. Velocities -> poses.
        for body in &mut self.bodies {
            if body.is_removed || body.is_sleeping || body.mass.is_infinite() {
                continue;
            }
            body.position += body.velocity * dt;
            body.orientation = body
                .orientation
                .integrate_angular_velocity(body.angular_velocity, dt);
        }

        // 3. Manifolds.
        let (mut solver_contacts, candidate_pairs, manifolds) = self.build_contacts();

        // Wake sleeping bodies hit hard enough; softer contacts
        // treat them as static (inverse mass/inertia already 0).
        if self.sleep.enabled {
            let wake_speed = self.sleep.wake_impact_speed;
            let mut to_wake: Vec<usize> = Vec::new();
            for contact in &solver_contacts {
                if contact.impact_speed <= wake_speed {
                    continue;
                }
                if self.bodies[contact.a].is_sleeping {
                    to_wake.push(contact.a);
                }
                if let Some(b) = contact.b {
                    if self.bodies[b].is_sleeping {
                        to_wake.push(b);
                    }
                }
            }
            for index in to_wake {
                let id = self.bodies[index].id;
                self.wake_body(id);
            }
        }

        // 4. Warm start from last step's accumulated impulses,
        //    matched by body pair + contact point proximity
        //    (fixed search order: deterministic).
        let warm_started = self.warm_start(&mut solver_contacts);

        // 5. Velocity solve. Iteration direction alternates:
        //    Gauss-Seidel has an order bias (early contacts win),
        //    and alternating cancels the systematic torque it
        //    otherwise injects into resting stacks.
        for iteration in 0..self.solver.iterations {
            if iteration % 2 == 0 {
                for contact in &mut solver_contacts {
                    self.solve_contact_velocity(contact);
                }
            } else {
                for contact in solver_contacts.iter_mut().rev() {
                    self.solve_contact_velocity(contact);
                }
            }
        }

        // 6. Integrate split-impulse pseudo velocities into the
        //    pose, then clear them. Real velocity is untouched,
        //    so positional correction cannot inject energy.
        for body in &mut self.bodies {
            if body.is_removed || body.is_sleeping {
                body.pseudo_velocity = Vec3::ZERO;
                body.pseudo_angular_velocity = Vec3::ZERO;
                continue;
            }
            body.position += body.pseudo_velocity * dt;
            body.orientation = body
                .orientation
                .integrate_angular_velocity(body.pseudo_angular_velocity, dt);
            body.pseudo_velocity = Vec3::ZERO;
            body.pseudo_angular_velocity = Vec3::ZERO;
        }

        // 7. Publish contacts, grounded flags, islands, sleep.
        self.contacts = solver_contacts
            .iter()
            .map(|contact| Contact6 {
                body_id: self.bodies[contact.a].id,
                other_body_id: contact.b.map_or(-1, |b| self.bodies[b].id),
                static_index: contact.static_index,
                normal: contact.normal,
                depth: contact.depth,
                point: contact.point,
                impact_speed: contact.impact_speed,
                normal_impulse: contact.normal_impulse,
            })
            .collect();
        for body in &mut self.bodies {
            body.is_grounded = false;
        }
        for contact in &solver_contacts {
            if contact.normal.y > 0.7 {
                self.bodies[contact.a].is_grounded = true;
            }
            if let Some(b) = contact.b {
                if contact.normal.y < -0.7 {
                    self.bodies[b].is_grounded = true;
                }
            }
        }
        self.islands = compute_islands(&self.bodies, &solver_contacts);
        if self.sleep.enabled {
            self.update_sleep(&solver_contacts, dt);
        }

        let contact_points = solver_contacts.len();
        self.prev_contacts = solver_contacts;
        self.last_stats = StepStats6 {
            candidate_pairs,
            manifolds,
            contact_points,
            awake_bodies: self
                .bodies
                .iter()
                .filter(|body| !body.is_removed && !body.is_sleeping)
                .count(),
            sleeping_bodies: self.sleeping_body_count(),
            islands: self.islands.len(),
            warm_started_contacts: warm_started,
        };
    }

    pub fn step_n(&mut self, count: u32) {
        for _ in 0..count {
            self.step();
        }
    }

    /// Accumulator advance: runs whole fixed steps for
    /// `frame_dt`, at most `max_steps`, dropping excess time
    /// (spiral-of-death guard). Returns steps run.
    pub fn advance(&mut self, frame_dt: f32, max_steps: i32) -> PhysicsResult<i32> {
        if !frame_dt.is_finite() || frame_dt < 0.0 {
            return Err(PhysicsError("frameDt must be >= 0"));
        }
        if max_steps <= 0 {
            return Err(PhysicsError("maxSteps must be > 0"));
        }
        self.accumulator += frame_dt;
        let mut steps = 0;
        while self.accumulator >= self.fixed_time_step && steps < max_steps {
            self.step();
            self.accumulator -= self.fixed_time_step;
            steps += 1;
        }
        if steps == max_steps {
            self.accumulator = 0.0;
        }
        Ok(steps)
    }

    fn warm_start(&mut self, contacts: &mut [SolverContact]) -> usize {
        if self.prev_contacts.is_empty() {
            return 0;
        }
        let mut matched = 0usize;
        let prev = std::mem::take(&mut self.prev_contacts);
        for contact in contacts.iter_mut() {
            let mut best: Option<&SolverContact> = None;
            let mut best_dist_sq = 0.05f32 * 0.05;
            for old in &prev {
                if old.a != contact.a
                    || old.b != contact.b
                    || old.static_index != contact.static_index
                {
                    continue;
                }
                let dist_sq = (old.point - contact.point).length_squared();
                if dist_sq < best_dist_sq {
                    best_dist_sq = dist_sq;
                    best = Some(old);
                }
            }
            if let Some(old) = best {
                matched += 1;
                contact.normal_impulse = old.normal_impulse;
                contact.pseudo_impulse = old.pseudo_impulse;
                // Tangent basis may differ between steps; only
                // carry friction when the basis is unchanged.
                if old.tangents == contact.tangents {
                    contact.tangent_impulse = old.tangent_impulse;
                }
                let impulse = contact.normal * contact.normal_impulse
                    + contact.tangents[0] * contact.tangent_impulse[0]
                    + contact.tangents[1] * contact.tangent_impulse[1];
                if impulse.length_squared() > 0.0 {
                    self.apply_contact_impulse(contact, impulse);
                }
                if contact.pseudo_impulse > 0.0 {
                    let pseudo = contact.normal * contact.pseudo_impulse;
                    self.apply_pseudo_impulse(contact, pseudo);
                }
            }
        }
        matched
    }

    /// Builds solver contacts from cascade candidate pairs plus
    /// every body-vs-static pair. Returns contacts, candidate
    /// pair count and manifold count.
    fn build_contacts(&mut self) -> (Vec<SolverContact>, usize, usize) {
        let live: Vec<usize> = self
            .bodies
            .iter()
            .enumerate()
            .filter(|(_, body)| !body.is_removed)
            .map(|(index, _)| index)
            .collect();
        let entries: Vec<CascadeEntry> = live
            .iter()
            .map(|&index| CascadeEntry {
                id: self.bodies[index].id,
                aabb: self.bodies[index].world_aabb(),
            })
            .collect();
        // Adapt base cell to the scene each rebuild: median
        // extent keeps most bodies at level 0.
        let base = CascadeGrid::suggested_base_cell_size(&entries);
        if (base - self.cascade.base_cell_size()).abs() > f32::EPSILON {
            if let Ok(grid) = CascadeGrid::new(base, 12) {
                self.cascade = grid;
            }
        }
        self.cascade.rebuild(&entries);
        let pairs = self.cascade.candidate_pairs(self.solver.pair_margin);

        let mut contacts = Vec::new();
        let mut manifolds = 0usize;
        for (i, j) in &pairs {
            let (a, b) = (live[*i], live[*j]);
            if !layers_collide(&self.bodies[a], &self.bodies[b]) {
                continue;
            }
            let points = self.manifold_between(a, b);
            if !points.is_empty() {
                manifolds += 1;
            }
            for point in points {
                contacts.push(self.make_contact(a, Some(b), -1, point));
            }
        }
        for &a in &live {
            for (static_index, stat) in self.statics.iter().enumerate() {
                let points = self.manifold_vs_static(a, stat);
                if !points.is_empty() {
                    manifolds += 1;
                }
                for point in points {
                    contacts.push(self.make_contact(a, None, static_index as i32, point));
                }
            }
        }
        (contacts, pairs.len(), manifolds)
    }

    fn manifold_between(&self, a: usize, b: usize) -> Vec<ManifoldPoint> {
        let points = self.manifold_between_expanded(a, b, 0.0);
        if !points.is_empty() || self.solver.pair_margin <= 0.0 {
            return points;
        }
        // Speculative retry: grow both shapes by half the margin
        // and shift depths back, yielding negative-depth points
        // for pairs about to touch.
        let margin = self.solver.pair_margin;
        self.manifold_between_expanded(a, b, margin * 0.5)
            .into_iter()
            .map(|mut point| {
                point.depth -= margin;
                point
            })
            .filter(|point| point.depth > -margin)
            .collect()
    }

    fn manifold_between_expanded(&self, a: usize, b: usize, expand: f32) -> Vec<ManifoldPoint> {
        let body_a = &self.bodies[a];
        let body_b = &self.bodies[b];
        match (body_a.shape, body_b.shape) {
            (Shape6::Box { .. }, Shape6::Box { .. }) => manifold_obb_obb(
                &body_a.obb().expanded(expand),
                &body_b.obb().expanded(expand),
            ),
            (Shape6::Sphere { .. }, Shape6::Sphere { .. }) => {
                match collisions::sphere_sphere(
                    &grown_sphere(body_a, expand),
                    &grown_sphere(body_b, expand),
                ) {
                    Some(hit) => vec![ManifoldPoint {
                        point: hit.point,
                        depth: hit.depth,
                        normal: hit.normal,
                    }],
                    None => Vec::new(),
                }
            }
            (Shape6::Box { .. }, Shape6::Sphere { .. }) => {
                match obb_sphere(
                    &body_a.obb().expanded(expand),
                    &grown_sphere(body_b, expand),
                ) {
                    Some(hit) => vec![ManifoldPoint {
                        point: hit.point,
                        depth: hit.depth,
                        normal: hit.normal,
                    }],
                    None => Vec::new(),
                }
            }
            (Shape6::Sphere { .. }, Shape6::Box { .. }) => {
                match sphere_obb(
                    &grown_sphere(body_a, expand),
                    &body_b.obb().expanded(expand),
                ) {
                    Some(hit) => vec![ManifoldPoint {
                        point: hit.point,
                        depth: hit.depth,
                        normal: hit.normal,
                    }],
                    None => Vec::new(),
                }
            }
        }
    }

    fn manifold_vs_static(&self, a: usize, stat: &Static6) -> Vec<ManifoldPoint> {
        let points = self.manifold_vs_static_expanded(a, stat, 0.0);
        if !points.is_empty() || self.solver.pair_margin <= 0.0 {
            return points;
        }
        let margin = self.solver.pair_margin;
        self.manifold_vs_static_expanded(a, stat, margin)
            .into_iter()
            .map(|mut point| {
                point.depth -= margin;
                point
            })
            .filter(|point| point.depth > -margin)
            .collect()
    }

    fn manifold_vs_static_expanded(
        &self,
        a: usize,
        stat: &Static6,
        expand: f32,
    ) -> Vec<ManifoldPoint> {
        let body = &self.bodies[a];
        match (body.shape, stat) {
            (Shape6::Box { .. }, Static6::Plane { plane, .. }) => {
                manifold_obb_plane(&body.obb().expanded(expand), plane)
            }
            (Shape6::Sphere { .. }, Static6::Plane { plane, .. }) => {
                match collisions::sphere_plane(&grown_sphere(body, expand), plane) {
                    Some(hit) => vec![ManifoldPoint {
                        point: hit.point,
                        depth: hit.depth,
                        normal: hit.normal,
                    }],
                    None => Vec::new(),
                }
            }
            (Shape6::Box { .. }, Static6::Box { obb, .. }) => {
                manifold_obb_obb(&body.obb().expanded(expand), obb)
            }
            (Shape6::Sphere { .. }, Static6::Box { obb, .. }) => {
                match sphere_obb(&grown_sphere(body, expand), obb) {
                    Some(hit) => vec![ManifoldPoint {
                        point: hit.point,
                        depth: hit.depth,
                        normal: hit.normal,
                    }],
                    None => Vec::new(),
                }
            }
        }
    }

    fn make_contact(
        &self,
        a: usize,
        b: Option<usize>,
        static_index: i32,
        point: ManifoldPoint,
    ) -> SolverContact {
        let body_a = &self.bodies[a];
        let (restitution_b, friction_b) = if let Some(index) = b {
            (self.bodies[index].restitution, self.bodies[index].friction)
        } else {
            let stat = &self.statics[static_index as usize];
            (stat.restitution(), stat.friction())
        };
        // Combined material: restitution max (bounciest wins),
        // friction geometric mean (Box2D convention).
        let restitution = body_a.restitution.max(restitution_b);
        let friction = (body_a.friction * friction_b).sqrt();
        let relative = self.relative_point_velocity(a, b, point.point);
        let closing = -relative.dot(point.normal);
        SolverContact {
            a,
            b,
            static_index,
            point: point.point,
            normal: point.normal,
            depth: point.depth,
            restitution,
            friction,
            impact_speed: closing.max(0.0),
            normal_impulse: 0.0,
            pseudo_impulse: 0.0,
            tangent_impulse: [0.0, 0.0],
            tangents: tangent_basis(point.normal),
        }
    }

    /// Velocity of A's contact point relative to B's (B static =
    /// zero). Positive dot with the normal means separating,
    /// since the normal points in A's escape direction.
    fn relative_point_velocity(&self, a: usize, b: Option<usize>, point: Vec3) -> Vec3 {
        let va = self.bodies[a].velocity_at_point(point);
        let vb = b.map_or(Vec3::ZERO, |index| {
            self.bodies[index].velocity_at_point(point)
        });
        va - vb
    }

    fn relative_pseudo_point_velocity(&self, a: usize, b: Option<usize>, point: Vec3) -> Vec3 {
        let body_a = &self.bodies[a];
        let va = point_velocity(
            body_a.position,
            body_a.pseudo_velocity,
            body_a.pseudo_angular_velocity,
            point,
        );
        let vb = b.map_or(Vec3::ZERO, |index| {
            let body_b = &self.bodies[index];
            point_velocity(
                body_b.position,
                body_b.pseudo_velocity,
                body_b.pseudo_angular_velocity,
                point,
            )
        });
        va - vb
    }

    fn apply_pseudo_impulse(&mut self, contact: &SolverContact, impulse: Vec3) {
        let a = contact.a;
        let inv_mass_a = self.bodies[a].inverse_mass();
        if inv_mass_a > 0.0 {
            self.bodies[a].pseudo_velocity += impulse * inv_mass_a;
            let ra = contact.point - self.bodies[a].position;
            let angular = self.bodies[a]
                .world_inverse_inertia()
                .mul_vec(ra.cross(impulse));
            self.bodies[a].pseudo_angular_velocity += angular;
        }
        if let Some(b) = contact.b {
            let inv_mass_b = self.bodies[b].inverse_mass();
            if inv_mass_b > 0.0 {
                self.bodies[b].pseudo_velocity -= impulse * inv_mass_b;
                let rb = contact.point - self.bodies[b].position;
                let angular = self.bodies[b]
                    .world_inverse_inertia()
                    .mul_vec(rb.cross(impulse));
                self.bodies[b].pseudo_angular_velocity -= angular;
            }
        }
    }

    /// Effective mass along `direction` at the contact point:
    /// `1 / (invM_a + invM_b + n . ((I^-1 (r x n)) x r) summed)`.
    fn effective_mass(&self, contact: &SolverContact, direction: Vec3) -> f32 {
        let body_a = &self.bodies[contact.a];
        let ra = contact.point - body_a.position;
        let mut denom = body_a.inverse_mass()
            + direction.dot(
                body_a
                    .world_inverse_inertia()
                    .mul_vec(ra.cross(direction))
                    .cross(ra),
            );
        if let Some(b) = contact.b {
            let body_b = &self.bodies[b];
            let rb = contact.point - body_b.position;
            denom += body_b.inverse_mass()
                + direction.dot(
                    body_b
                        .world_inverse_inertia()
                        .mul_vec(rb.cross(direction))
                        .cross(rb),
                );
        }
        if denom <= 0.0 {
            0.0
        } else {
            1.0 / denom
        }
    }

    fn apply_contact_impulse(&mut self, contact: &SolverContact, impulse: Vec3) {
        // Impulse on A along +impulse, on B along -impulse.
        let a = contact.a;
        let inv_mass_a = self.bodies[a].inverse_mass();
        if inv_mass_a > 0.0 {
            self.bodies[a].velocity += impulse * inv_mass_a;
            let ra = contact.point - self.bodies[a].position;
            let angular = self.bodies[a]
                .world_inverse_inertia()
                .mul_vec(ra.cross(impulse));
            self.bodies[a].angular_velocity += angular;
        }
        if let Some(b) = contact.b {
            let inv_mass_b = self.bodies[b].inverse_mass();
            if inv_mass_b > 0.0 {
                self.bodies[b].velocity -= impulse * inv_mass_b;
                let rb = contact.point - self.bodies[b].position;
                let angular = self.bodies[b]
                    .world_inverse_inertia()
                    .mul_vec(rb.cross(impulse));
                self.bodies[b].angular_velocity -= angular;
            }
        }
    }

    fn solve_contact_velocity(&mut self, contact: &mut SolverContact) {
        let dt = self.fixed_time_step;
        // Normal impulse with restitution target + Baumgarte bias.
        let relative = self.relative_point_velocity(contact.a, contact.b, contact.point);
        let vn = relative.dot(contact.normal);
        let restitution_target = if contact.impact_speed > self.solver.restitution_threshold {
            contact.restitution * contact.impact_speed
        } else {
            0.0
        };
        // Speculative contacts (depth < 0, generated within the
        // pair margin) cap closing speed so the gap closes
        // exactly next step instead of penetrating then being
        // pushed out — this is what keeps resting stacks calm.
        let speculative_target = if contact.depth < 0.0 {
            contact.depth / dt
        } else {
            0.0
        };
        let target_vn = restitution_target.max(speculative_target);
        let mass_n = self.effective_mass(contact, contact.normal);
        let lambda = mass_n * (target_vn - vn);
        let accumulated = (contact.normal_impulse + lambda).max(0.0);
        let applied = accumulated - contact.normal_impulse;
        contact.normal_impulse = accumulated;
        if applied != 0.0 {
            let impulse = contact.normal * applied;
            self.apply_contact_impulse(contact, impulse);
        }

        // Split impulse: pseudo-velocity bias removes a
        // Baumgarte fraction of excess penetration this step.
        let bias = (self.solver.baumgarte / dt) * (contact.depth - self.solver.slop).max(0.0);
        if bias > 0.0 {
            let pseudo_vn = self
                .relative_pseudo_point_velocity(contact.a, contact.b, contact.point)
                .dot(contact.normal);
            let lambda = mass_n * (bias - pseudo_vn);
            let accumulated = (contact.pseudo_impulse + lambda).max(0.0);
            let applied = accumulated - contact.pseudo_impulse;
            contact.pseudo_impulse = accumulated;
            if applied != 0.0 {
                let impulse = contact.normal * applied;
                self.apply_pseudo_impulse(contact, impulse);
            }
        }

        // Friction: two tangents, pyramid clamp by mu * normal.
        // Speculative contacts (not yet touching) get no friction:
        // tangential force before contact would drag resting
        // stacks sideways.
        if contact.depth < 0.0 {
            return;
        }
        let max_friction = contact.friction * contact.normal_impulse;
        for axis in 0..2 {
            let tangent = contact.tangents[axis];
            let relative = self.relative_point_velocity(contact.a, contact.b, contact.point);
            let vt = relative.dot(tangent);
            let mass_t = self.effective_mass(contact, tangent);
            let lambda = -mass_t * vt;
            let accumulated =
                (contact.tangent_impulse[axis] + lambda).clamp(-max_friction, max_friction);
            let applied = accumulated - contact.tangent_impulse[axis];
            contact.tangent_impulse[axis] = accumulated;
            if applied != 0.0 {
                let impulse = tangent * applied;
                self.apply_contact_impulse(contact, impulse);
            }
        }
    }

    fn update_sleep(&mut self, contacts: &[SolverContact], dt: f32) {
        // Supported = has a contact pushing up on it, or rests on
        // a sleeping body (handled island-wide below).
        let mut supported = vec![false; self.bodies.len()];
        for contact in contacts {
            if contact.normal.y > 0.5 {
                supported[contact.a] = true;
            }
            if let Some(b) = contact.b {
                if contact.normal.y < -0.5 {
                    supported[b] = true;
                }
            }
        }
        // Island-level decision: every member calm + at least one
        // supported (or the whole island already sleeping).
        let islands = self.islands.clone();
        for island in &islands {
            let mut all_calm = true;
            let mut any_supported = false;
            let mut any_awake = false;
            for &id in island {
                let body = &self.bodies[id as usize];
                if body.is_removed || body.mass.is_infinite() {
                    continue;
                }
                if !body.is_sleeping {
                    any_awake = true;
                    let calm = body.velocity.length() < self.sleep.linear_speed_threshold
                        && body.angular_velocity.length() < self.angular_sleep_threshold;
                    if !calm {
                        all_calm = false;
                    }
                }
                if supported[id as usize] {
                    any_supported = true;
                }
            }
            if !any_awake {
                continue;
            }
            if all_calm && any_supported {
                let mut ready = true;
                for &id in island {
                    let body = &mut self.bodies[id as usize];
                    if body.is_removed || body.mass.is_infinite() || body.is_sleeping {
                        continue;
                    }
                    body.sleep_timer += dt;
                    if body.sleep_timer < self.sleep.time_to_sleep {
                        ready = false;
                    }
                }
                if ready {
                    for &id in island {
                        let body = &mut self.bodies[id as usize];
                        if body.is_removed || body.mass.is_infinite() {
                            continue;
                        }
                        body.is_sleeping = true;
                        body.velocity = Vec3::ZERO;
                        body.angular_velocity = Vec3::ZERO;
                        body.sleep_timer = 0.0;
                    }
                }
            } else {
                for &id in island {
                    self.bodies[id as usize].sleep_timer = 0.0;
                }
            }
        }
    }
}

fn grown_sphere(body: &Body6, expand: f32) -> Sphere {
    let mut sphere = body.sphere();
    sphere.radius += expand;
    sphere
}

fn layers_collide(a: &Body6, b: &Body6) -> bool {
    (a.collision_layer & b.collision_mask) != 0 && (b.collision_layer & a.collision_mask) != 0
}

/// Orthonormal tangent basis for a contact normal. Picks the
/// world axis least aligned with the normal for stability;
/// deterministic for a given normal.
fn tangent_basis(normal: Vec3) -> [Vec3; 2] {
    let reference = if normal.x.abs() < normal.y.abs() && normal.x.abs() < normal.z.abs() {
        Vec3::UNIT_X
    } else if normal.y.abs() < normal.z.abs() {
        Vec3::UNIT_Y
    } else {
        Vec3::UNIT_Z
    };
    let t0 = normal.cross(reference).normalized_or(Vec3::UNIT_X);
    let t1 = normal.cross(t0);
    [t0, t1]
}

/// Contact islands via union-find over dynamic-dynamic contacts.
/// Islands are sorted by smallest member; members ascending.
fn compute_islands(bodies: &[Body6], contacts: &[SolverContact]) -> Vec<Vec<i32>> {
    fn find(parent: &mut [usize], mut x: usize) -> usize {
        while parent[x] != x {
            parent[x] = parent[parent[x]];
            x = parent[x];
        }
        x
    }
    let n = bodies.len();
    let mut parent: Vec<usize> = (0..n).collect();
    for contact in contacts {
        if let Some(b) = contact.b {
            let ra = find(&mut parent, contact.a);
            let rb = find(&mut parent, b);
            if ra != rb {
                parent[rb.max(ra)] = rb.min(ra);
            }
        }
    }
    let mut groups: Vec<Vec<i32>> = Vec::new();
    for (index, body) in bodies.iter().enumerate() {
        if body.is_removed {
            continue;
        }
        let root = find(&mut parent, index);
        match groups.iter_mut().find(|group| {
            group
                .first()
                .is_some_and(|&first| find(&mut parent, first as usize) == root)
        }) {
            Some(group) => group.push(body.id),
            None => groups.push(vec![body.id]),
        }
    }
    for group in &mut groups {
        group.sort_unstable();
    }
    groups.sort_by_key(|group| group.first().copied().unwrap_or(i32::MAX));
    groups
}

/// Convenience: single OBB-OBB penetration through the manifold
/// path, re-exported for callers that only need the deepest
/// point (keeps `obb_obb` reachable from this module's docs).
#[must_use]
pub fn deepest_obb_contact(a: &Obb, b: &Obb) -> Option<super::Collision> {
    obb_obb(a, b)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn world_with_ground() -> World6 {
        let mut world = World6::new(Vec3::new(0.0, -9.81, 0.0), 1.0 / 60.0).unwrap();
        world
            .add_static_plane(Plane::ground(0.0), 0.0, 0.8)
            .unwrap();
        world
    }

    fn crate_params() -> Body6Params {
        Body6Params {
            mass: 1.0,
            friction: 0.8,
            ..Body6Params::default()
        }
    }

    #[test]
    fn box_falls_and_rests_flat() {
        let mut world = world_with_ground();
        let id = world
            .add_box(
                Vec3::new(0.0, 2.0, 0.0),
                Vec3::new(0.5, 0.5, 0.5),
                crate_params(),
            )
            .unwrap();
        world.step_n(240);
        let body = world.body(id).unwrap();
        assert!(
            (body.position.y - 0.5).abs() < 0.02,
            "y={}",
            body.position.y
        );
        assert!(body.velocity.length() < 0.05, "v={:?}", body.velocity);
        assert!(body.angular_velocity.length() < 0.05);
        assert!(body.is_grounded);
        // Still axis-aligned (no spurious spin from symmetric fall).
        let up = body.orientation.rotate(Vec3::UNIT_Y);
        assert!(up.y > 0.999, "up={up:?}");
    }

    #[test]
    fn tilted_box_tips_and_settles() {
        let mut world = world_with_ground();
        let params = Body6Params {
            orientation: Quat::from_axis_angle(Vec3::UNIT_Z, 0.6),
            ..crate_params()
        };
        let id = world
            .add_box(Vec3::new(0.0, 1.2, 0.0), Vec3::new(0.5, 0.5, 0.5), params)
            .unwrap();
        world.step_n(360);
        let body = world.body(id).unwrap();
        assert!(body.velocity.length() < 0.1, "v={:?}", body.velocity);
        assert!(body.angular_velocity.length() < 0.1);
        // Settled on a face: some body axis points up.
        let axes = body.orientation.axes();
        let max_up = axes.iter().map(|axis| axis.y.abs()).fold(0.0, f32::max);
        assert!(max_up > 0.98, "axes={axes:?}");
        assert!((body.position.y - 0.5).abs() < 0.03);
    }

    #[test]
    fn stack_of_three_boxes_is_stable() {
        let mut world = world_with_ground();
        let mut ids = Vec::new();
        for i in 0..3 {
            let id = world
                .add_box(
                    Vec3::new(0.0, 0.51 + i as f32 * 1.02, 0.0),
                    Vec3::new(0.5, 0.5, 0.5),
                    crate_params(),
                )
                .unwrap();
            ids.push(id);
        }
        world.step_n(240);
        // Stability is a mean over the last second, not an
        // instantaneous sample: sequential-impulse stacks have
        // small periodic velocity ripple that sleep (opt-in)
        // removes entirely in production scenes.
        let mut mean_speed = [0.0f32; 3];
        for _ in 0..60 {
            world.step();
            for (i, id) in ids.iter().enumerate() {
                mean_speed[i] += world.body(*id).unwrap().velocity.length() / 60.0;
            }
        }
        for (i, id) in ids.iter().enumerate() {
            let body = world.body(*id).unwrap();
            let expected_y = 0.5 + i as f32;
            assert!(
                (body.position.y - expected_y).abs() < 0.05,
                "box {i} y={} expected {expected_y}",
                body.position.y
            );
            assert!(
                body.position.x.abs() < 0.1,
                "box {i} drifted x={}",
                body.position.x
            );
            assert!(mean_speed[i] < 0.05, "box {i} mean speed {}", mean_speed[i]);
        }
        assert!(world.last_step_stats().contact_points >= 8);
    }

    #[test]
    fn dynamic_boxes_collide_and_conserve_momentum() {
        // No gravity, head-on elastic-ish boxes: momentum conserved,
        // equal masses exchange velocities (restitution 1).
        let mut world = World6::new(Vec3::ZERO, 1.0 / 240.0).unwrap();
        let params_a = Body6Params {
            velocity: Vec3::new(2.0, 0.0, 0.0),
            restitution: 1.0,
            friction: 0.0,
            ..crate_params()
        };
        let params_b = Body6Params {
            velocity: Vec3::new(-1.0, 0.0, 0.0),
            restitution: 1.0,
            friction: 0.0,
            ..crate_params()
        };
        let a = world
            .add_box(
                Vec3::new(-2.0, 0.0, 0.0),
                Vec3::new(0.5, 0.5, 0.5),
                params_a,
            )
            .unwrap();
        let b = world
            .add_box(Vec3::new(2.0, 0.0, 0.0), Vec3::new(0.5, 0.5, 0.5), params_b)
            .unwrap();
        let momentum_before = world.total_momentum();
        let energy_before = world.total_kinetic_energy();
        world.step_n(400);
        let momentum_after = world.total_momentum();
        assert!((momentum_after - momentum_before).length() < 1e-3);
        // Elastic: energy nearly conserved (solver tolerance).
        let energy_after = world.total_kinetic_energy();
        assert!(
            (energy_after - energy_before).abs() / energy_before < 0.05,
            "energy {energy_before} -> {energy_after}"
        );
        // Velocities exchanged.
        assert!((world.body(a).unwrap().velocity.x + 1.0).abs() < 0.1);
        assert!((world.body(b).unwrap().velocity.x - 2.0).abs() < 0.1);
    }

    #[test]
    fn off_centre_impulse_spins_box() {
        let mut world = World6::new(Vec3::ZERO, 1.0 / 60.0).unwrap();
        let id = world
            .add_box(Vec3::ZERO, Vec3::new(0.5, 0.5, 0.5), crate_params())
            .unwrap();
        // Push +Y at the +X face centre: torque about +Z.
        world
            .body_mut(id)
            .unwrap()
            .apply_impulse_at_point(Vec3::new(0.0, 1.0, 0.0), Vec3::new(0.5, 0.0, 0.0))
            .unwrap();
        let body = world.body(id).unwrap();
        assert!((body.velocity.y - 1.0).abs() < 1e-6);
        assert!(
            body.angular_velocity.z > 1.0,
            "omega={:?}",
            body.angular_velocity
        );
        assert!(body.angular_velocity.x.abs() < 1e-6);
        world.step_n(30);
        // It rotated about Z.
        let rotated = world.body(id).unwrap().orientation.rotate(Vec3::UNIT_X);
        assert!(rotated.y > 0.1, "rotated={rotated:?}");
    }

    #[test]
    fn torque_spin_up_matches_inertia() {
        // Constant torque about a principal axis: omega = tau/I * t.
        let mut world = World6::new(Vec3::ZERO, 1.0 / 240.0).unwrap();
        let id = world
            .add_box(Vec3::ZERO, Vec3::new(1.0, 0.5, 0.5), crate_params())
            .unwrap();
        let inertia_y = world.body(id).unwrap().inertia.principal.y;
        for _ in 0..240 {
            world
                .body_mut(id)
                .unwrap()
                .apply_torque(Vec3::new(0.0, inertia_y, 0.0))
                .unwrap();
            world.step();
        }
        let omega = world.body(id).unwrap().angular_velocity;
        assert!((omega.y - 1.0).abs() < 0.02, "omega={omega:?}");
    }

    #[test]
    fn torque_free_asymmetric_body_conserves_angular_momentum() {
        let mut world = World6::new(Vec3::ZERO, 1.0 / 480.0).unwrap();
        let params = Body6Params {
            angular_velocity: Vec3::new(0.5, 4.0, 0.5),
            ..crate_params()
        };
        let id = world
            .add_box(Vec3::ZERO, Vec3::new(1.0, 0.3, 0.6), params)
            .unwrap();
        let momentum_before = world.body(id).unwrap().angular_momentum();
        let energy_before = world.body(id).unwrap().kinetic_energy();
        world.step_n(960);
        let body = world.body(id).unwrap();
        let momentum_after = body.angular_momentum();
        assert!(
            (momentum_after - momentum_before).length() / momentum_before.length() < 0.02,
            "L {momentum_before:?} -> {momentum_after:?}"
        );
        assert!(
            (body.kinetic_energy() - energy_before).abs() / energy_before < 0.02,
            "E {energy_before} -> {}",
            body.kinetic_energy()
        );
    }

    #[test]
    fn friction_stops_sliding_box() {
        let mut world = world_with_ground();
        let params = Body6Params {
            velocity: Vec3::new(3.0, 0.0, 0.0),
            ..crate_params()
        };
        let id = world
            .add_box(Vec3::new(0.0, 0.51, 0.0), Vec3::new(0.5, 0.5, 0.5), params)
            .unwrap();
        world.step_n(240);
        let body = world.body(id).unwrap();
        assert!(body.velocity.length() < 0.05, "v={:?}", body.velocity);
        // Slid some distance but stopped (mu=0.8, v=3 -> ~0.57 m).
        assert!(
            body.position.x > 0.2 && body.position.x < 1.5,
            "x={}",
            body.position.x
        );
    }

    #[test]
    fn sphere_rolls_instead_of_sliding() {
        let mut world = world_with_ground();
        let params = Body6Params {
            velocity: Vec3::new(2.0, 0.0, 0.0),
            ..crate_params()
        };
        let id = world
            .add_sphere(Vec3::new(0.0, 0.51, 0.0), 0.5, params)
            .unwrap();
        world.step_n(180);
        let body = world.body(id).unwrap();
        // Rolling without slipping: v = omega x r => omega_z = -v/r.
        assert!(body.velocity.x > 0.5, "still rolling v={:?}", body.velocity);
        let expected_omega_z = -body.velocity.x / 0.5;
        assert!(
            (body.angular_velocity.z - expected_omega_z).abs() < 0.3,
            "omega={:?} expected z {expected_omega_z}",
            body.angular_velocity
        );
        assert!((body.position.y - 0.5).abs() < 0.02);
    }

    #[test]
    fn restitution_bounces() {
        let mut world = World6::new(Vec3::new(0.0, -9.81, 0.0), 1.0 / 240.0).unwrap();
        world
            .add_static_plane(Plane::ground(0.0), 0.8, 0.0)
            .unwrap();
        let params = Body6Params {
            restitution: 0.8,
            friction: 0.0,
            ..crate_params()
        };
        let id = world
            .add_sphere(Vec3::new(0.0, 2.0, 0.0), 0.5, params)
            .unwrap();
        let mut max_rebound = 0.0f32;
        let mut bounced = false;
        for _ in 0..480 {
            world.step();
            let body = world.body(id).unwrap();
            if body.velocity.y > 0.0 && body.position.y > 0.6 {
                bounced = true;
                max_rebound = max_rebound.max(body.position.y);
            }
        }
        assert!(bounced);
        // Drop from centre 2.0 (fall 1.5), e=0.8 -> rebound centre
        // ~0.5 + 0.64*1.5 = 1.46.
        assert!(
            max_rebound > 1.1 && max_rebound < 1.7,
            "rebound {max_rebound}"
        );
    }

    #[test]
    fn sleeping_stack_wakes_on_impulse() {
        let mut world = world_with_ground();
        world
            .set_sleeping(
                SleepConfig {
                    enabled: true,
                    linear_speed_threshold: 0.1,
                    time_to_sleep: 0.3,
                    wake_impact_speed: 1.0,
                },
                0.2,
            )
            .unwrap();
        let lower = world
            .add_box(
                Vec3::new(0.0, 0.51, 0.0),
                Vec3::new(0.5, 0.5, 0.5),
                crate_params(),
            )
            .unwrap();
        let upper = world
            .add_box(
                Vec3::new(0.0, 1.53, 0.0),
                Vec3::new(0.5, 0.5, 0.5),
                crate_params(),
            )
            .unwrap();
        world.step_n(240);
        assert!(world.body(lower).unwrap().is_sleeping, "lower should sleep");
        assert!(world.body(upper).unwrap().is_sleeping, "upper should sleep");
        // Impulse wakes the whole island.
        world
            .body_mut(upper)
            .unwrap()
            .apply_impulse(Vec3::new(2.0, 2.0, 0.0))
            .unwrap();
        world.step();
        assert!(!world.body(upper).unwrap().is_sleeping);
    }

    #[test]
    fn determinism_hash_across_worlds() {
        let build = || {
            let mut world = world_with_ground();
            for i in 0..12 {
                let params = Body6Params {
                    orientation: Quat::from_euler_yxz(i as f32 * 0.3, 0.1, -0.2),
                    angular_velocity: Vec3::new(0.0, i as f32 * 0.1, 0.0),
                    ..crate_params()
                };
                world
                    .add_box(
                        Vec3::new((i % 4) as f32 * 1.2 - 1.8, 1.0 + (i / 4) as f32 * 1.3, 0.0),
                        Vec3::new(0.5, 0.5, 0.5),
                        params,
                    )
                    .unwrap();
            }
            world
        };
        let mut a = build();
        let mut b = build();
        a.step_n(300);
        b.step_n(300);
        assert_eq!(a.state_hash(), b.state_hash());
        assert!(a.state_hash() != 0);
    }

    #[test]
    fn batch_spawn_and_flat_export() {
        let mut world = world_with_ground();
        let mut flat = Vec::new();
        for i in 0..5 {
            let mut record = [0.0f32; BODY6_SPAWN_STRIDE];
            record[0] = i as f32 * 2.0;
            record[1] = 3.0;
            record[6] = 1.0; // quat w
            record[7] = 0.5;
            record[8] = 0.5;
            record[9] = 0.5;
            record[16] = 2.0; // mass
            record[17] = 0.1;
            record[18] = 0.6;
            record[19] = 0.0; // box
            flat.extend_from_slice(&record);
        }
        // One sphere record.
        let mut record = [0.0f32; BODY6_SPAWN_STRIDE];
        record[1] = 3.0;
        record[6] = 1.0;
        record[7] = 0.75;
        record[16] = 1.0;
        record[18] = 0.5;
        record[19] = 1.0;
        flat.extend_from_slice(&record);

        let ids = world.add_bodies_flat(&flat).unwrap();
        assert_eq!(ids, vec![0, 1, 2, 3, 4, 5]);
        // Bad batch spawns nothing.
        let mut bad = flat.clone();
        bad[16] = -1.0;
        assert!(world.add_bodies_flat(&bad).is_err());
        assert_eq!(world.alive_body_count(), 6);
        assert!(world.add_bodies_flat(&[0.0; 7]).is_err());

        world.step_n(120);
        let mut states = Vec::new();
        let count = world.body_states_flat(&mut states);
        assert_eq!(count, 6);
        assert_eq!(states.len(), 6 * BODY6_STATE_STRIDE);
        // Sphere record: kind 1, size 0.75.
        let sphere = &states[5 * BODY6_STATE_STRIDE..6 * BODY6_STATE_STRIDE];
        assert_eq!(sphere[14], 1.0);
        assert!((sphere[15] - 0.75).abs() < 1e-6);
    }

    #[test]
    fn static_box_and_raycast() {
        let mut world = World6::new(Vec3::new(0.0, -9.81, 0.0), 1.0 / 60.0).unwrap();
        let platform = Obb::new(
            Vec3::new(0.0, -0.5, 0.0),
            Vec3::new(3.0, 0.5, 3.0),
            Quat::from_axis_angle(Vec3::UNIT_Y, 0.4),
        )
        .unwrap();
        world.add_static_box(platform, 0.0, 0.8).unwrap();
        let id = world
            .add_box(
                Vec3::new(0.0, 2.0, 0.0),
                Vec3::new(0.5, 0.5, 0.5),
                crate_params(),
            )
            .unwrap();
        world.step_n(240);
        let body = world.body(id).unwrap();
        assert!(
            (body.position.y - 0.5).abs() < 0.03,
            "y={}",
            body.position.y
        );
        // Ray down hits the resting box first.
        let (t, normal, body_id, static_index) = world
            .raycast(Vec3::new(0.0, 10.0, 0.0), -Vec3::UNIT_Y, 100.0)
            .unwrap();
        assert_eq!(body_id, id);
        assert_eq!(static_index, -1);
        assert!((t - 9.0).abs() < 0.1);
        assert!(normal.y > 0.9);
    }

    #[test]
    fn validation_and_removal() {
        assert!(World6::new(Vec3::ZERO, 0.0).is_err());
        let mut world = world_with_ground();
        assert!(world
            .add_box(Vec3::ZERO, Vec3::new(-1.0, 1.0, 1.0), crate_params())
            .is_err());
        let bad_mass = Body6Params {
            mass: 0.0,
            ..crate_params()
        };
        assert!(world
            .add_box(Vec3::ZERO, Vec3::new(0.5, 0.5, 0.5), bad_mass)
            .is_err());
        let id = world
            .add_box(
                Vec3::new(0.0, 1.0, 0.0),
                Vec3::new(0.5, 0.5, 0.5),
                crate_params(),
            )
            .unwrap();
        assert!(world.remove_body(id));
        assert!(!world.remove_body(id));
        assert!(world.body(id).is_none());
        world.step_n(10);
        assert_eq!(world.alive_body_count(), 0);
        // Solver config validation.
        let config = SolverConfig6 {
            iterations: 0,
            ..SolverConfig6::default()
        };
        assert!(world.set_solver_config(config).is_err());
    }

    #[test]
    fn advance_accumulator() {
        let mut world = world_with_ground();
        let steps = world.advance(0.06, 10).unwrap();
        assert_eq!(steps, 3);
        assert_eq!(world.step_count(), 3);
        // Spiral guard drops excess.
        let steps = world.advance(10.0, 4).unwrap();
        assert_eq!(steps, 4);
        assert!(world.advance(-1.0, 4).is_err());
    }
}

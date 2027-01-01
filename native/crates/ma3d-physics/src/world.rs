//! Fixed-step rigid-body world (Kotlin `PhysicsWorld` in
//! `RigidBody.kt`), migrated with exact step semantics.
//!
//! Model, deliberately small and honest (same as Kotlin): bodies are
//! spheres or axis-aligned boxes, no rotation/torque yet. Integration
//! is semi-implicit Euler at a fixed timestep: velocity first, then
//! position, then positional collision resolution against static
//! planes and AABBs, plus sphere-vs-sphere impulses between dynamic
//! bodies. AABB bodies do not collide with other dynamic bodies yet.
//!
//! Determinism: bodies and statics live in insertion-ordered lists
//! and are always processed in ascending id / index order. No
//! wall-clock, no hash-map iteration anywhere in the step. Same
//! construction + same inputs per step => bit-identical state, which
//! [`PhysicsWorld::state_hash`] exposes for replay checks.
//!
//! Sleeping is not implemented; resting bodies keep integrating
//! gravity each step and are held in place by contact resolution.

use super::collisions;
use super::{Aabb, PhysicsError, PhysicsResult, Plane, Sphere, Vec3};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum BodyShapeKind {
    Sphere,
    Aabb,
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
    /// Tombstone after removal: id kept, no longer simulated/hashed
    /// as a live body (removal itself is hashed state).
    pub is_removed: bool,
    accumulated_force: Vec3,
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
            is_removed: false,
            accumulated_force: Vec3::ZERO,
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
    pub fn apply_force(&mut self, force: Vec3) -> PhysicsResult<()> {
        if !force.is_finite() {
            return Err(PhysicsError("force must be finite"));
        }
        self.accumulated_force += force;
        Ok(())
    }

    /// Instantaneous momentum change: velocity += impulse * inverseMass.
    pub fn apply_impulse(&mut self, impulse: Vec3) -> PhysicsResult<()> {
        if !impulse.is_finite() {
            return Err(PhysicsError("impulse must be finite"));
        }
        self.velocity += impulse * self.inverse_mass();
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

/// Fixed-step physics world. [`Self::step`] advances exactly
/// `fixed_time_step` seconds; [`Self::advance`] is the accumulator
/// front-end for a variable frame dt (the world never reads a clock).
#[derive(Debug, Clone)]
pub struct PhysicsWorld {
    pub gravity: Vec3,
    pub fixed_time_step: f32,
    bodies: Vec<RigidBody>,
    statics: Vec<StaticCollider>,
    last_contacts: Vec<Contact>,
    accumulator: f32,
    step_count: i64,
}

impl PhysicsWorld {
    /// Resolution passes per step; fixed so results do not depend on load.
    pub const SOLVER_ITERATIONS: usize = 4;
    /// Impacts slower than this (m/s) do not bounce.
    pub const RESTITUTION_SPEED_THRESHOLD: f32 = 1.0;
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
            last_contacts: Vec::new(),
            accumulator: 0.0,
            step_count: 0,
        })
    }

    #[must_use]
    pub fn step_count(&self) -> i64 {
        self.step_count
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
    pub fn is_alive(&self, id: i32) -> bool {
        id >= 0 && (id as usize) < self.bodies.len() && !self.bodies[id as usize].is_removed
    }

    /// Removes a body (tombstone; id never reused). `false` when the
    /// id is unknown or already removed.
    pub fn remove_body(&mut self, id: i32) -> bool {
        if id < 0 || id as usize >= self.bodies.len() {
            return false;
        }
        let body = &mut self.bodies[id as usize];
        if body.is_removed {
            return false;
        }
        body.is_removed = true;
        body.velocity = Vec3::ZERO;
        body.is_grounded = false;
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

    /// Advances by exactly `fixed_time_step`: semi-implicit Euler,
    /// then [`Self::SOLVER_ITERATIONS`] passes of sphere-sphere
    /// impulses and body-vs-static positional resolution with
    /// restitution and Coulomb-style friction.
    pub fn step(&mut self) {
        let dt = self.fixed_time_step;
        self.step_count += 1;
        for body in &mut self.bodies {
            if body.is_removed {
                continue;
            }
            let force = body.take_force();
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
        let mut contacts = Vec::new();
        for iteration in 0..Self::SOLVER_ITERATIONS {
            self.resolve_dynamic_pairs();
            for body_index in 0..self.bodies.len() {
                if self.bodies[body_index].is_removed {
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
        }
        self.last_contacts = contacts;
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
    /// `Long`; bit pattern equal).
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

    fn resolve_dynamic_pairs(&mut self) {
        for i in 0..self.bodies.len() {
            for j in i + 1..self.bodies.len() {
                let (a, b) = {
                    let (left, right) = self.bodies.split_at_mut(j);
                    (&mut left[i], &mut right[0])
                };
                if a.is_removed || b.is_removed {
                    continue;
                }
                if a.collision_layer & b.collision_mask == 0 {
                    continue;
                }
                if b.collision_layer & a.collision_mask == 0 {
                    continue;
                }
                if a.shape_kind != BodyShapeKind::Sphere || b.shape_kind != BodyShapeKind::Sphere {
                    continue;
                }
                let Some(collision) = collisions::sphere_sphere(&a.sphere(), &b.sphere()) else {
                    continue;
                };
                let total_inverse = a.inverse_mass() + b.inverse_mass();
                if total_inverse == 0.0 {
                    continue;
                }
                // Positional split by inverse mass; normal from b to a.
                a.position +=
                    collision.normal * (collision.depth * a.inverse_mass() / total_inverse);
                b.position -=
                    collision.normal * (collision.depth * b.inverse_mass() / total_inverse);
                let relative_normal_speed = (a.velocity - b.velocity).dot(collision.normal);
                if relative_normal_speed < 0.0 {
                    let e = a.restitution.min(b.restitution);
                    let impulse = -(1.0 + e) * relative_normal_speed / total_inverse;
                    a.velocity += collision.normal * (impulse * a.inverse_mass());
                    b.velocity -= collision.normal * (impulse * b.inverse_mass());
                }
            }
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
}

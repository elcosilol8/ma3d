//! Deterministic physics core: shapes, penetration queries,
//! broadphase pair generation and the fixed-step rigid-body world.
//!
//! Migrated from Kotlin `dev.ma3d.physics` (`Shapes.kt`,
//! `Collisions.kt`, `Broadphase.kt`, `RigidBody.kt`) per ADR-0044,
//! with observable semantics preserved exactly: same integration
//! order (semi-implicit Euler), same solver iteration count, same
//! pair ordering, same state hash. Float operations are performed in
//! the same order as the Kotlin code and Rust never contracts them
//! into FMAs, so a world built and driven identically produces
//! bit-identical state (pinned by `native/equivalence/physics.json`).
//!
//! Conventions (shared with Kotlin): right-handed, Y up, metres,
//! radians. [`Collision::normal`] is the unit direction the FIRST
//! shape must move to separate; touching exactly (depth == 0) is not
//! a collision.

pub mod broadphase;
pub mod cascade;
pub mod grid;
pub mod joints;
pub mod query;
pub mod rigid6;
pub mod rotation;
pub mod world;

pub use broadphase::{
    best_axis, suggested_cell_size, AabbOverlap, Broadphase, BroadphaseEntry, BroadphasePair,
    BruteForceBroadphase, PairTracker, SweepAndPrune, UniformGrid,
};
pub use cascade::{brute_force_overlap_pairs, CascadeEntry, CascadeGrid, CascadeStats};
pub use grid::{brute_force_pairs, pack_pair, unpack_pair, SpatialHashGrid};
pub use joints::{Joint, JointKind};
pub use query::{ray_aabb, ray_plane, ray_sphere, Ray, RayHit};
pub use rigid6::{
    Body6, Body6Params, Contact6, Shape6, SolverConfig6, Static6, StepStats6, World6,
    BODY6_SPAWN_STRIDE, BODY6_STATE_STRIDE,
};
pub use rotation::{
    angular_acceleration, manifold_obb_obb, manifold_obb_plane, obb_aabb, obb_obb, obb_plane,
    obb_sphere, point_velocity, ray_obb, sat_obb_obb, sphere_obb, torque_from_force_at_point,
    Inertia, ManifoldPoint, Mat3, Obb, Quat, SatFeature, SatResult,
};
pub use world::{
    BodyParams, BodyShapeKind, BroadphaseMode, Contact, PhysicsWorld, RigidBody, SleepConfig,
    SphereSpawn, StaticCollider, StepStats, BODY_STATE_STRIDE,
};

/// 3D vector of `f32`, the physics/math currency type (Kotlin `Vec3`).
#[derive(Debug, Clone, Copy, PartialEq, Default)]
pub struct Vec3 {
    pub x: f32,
    pub y: f32,
    pub z: f32,
}

impl Vec3 {
    pub const ZERO: Vec3 = Vec3::new(0.0, 0.0, 0.0);
    pub const UNIT_X: Vec3 = Vec3::new(1.0, 0.0, 0.0);
    pub const UNIT_Y: Vec3 = Vec3::new(0.0, 1.0, 0.0);
    pub const UNIT_Z: Vec3 = Vec3::new(0.0, 0.0, 1.0);
    pub const UP: Vec3 = Vec3::UNIT_Y;

    #[must_use]
    pub const fn new(x: f32, y: f32, z: f32) -> Self {
        Self { x, y, z }
    }

    #[must_use]
    pub fn is_finite(self) -> bool {
        self.x.is_finite() && self.y.is_finite() && self.z.is_finite()
    }

    #[must_use]
    pub fn dot(self, other: Vec3) -> f32 {
        self.x * other.x + self.y * other.y + self.z * other.z
    }

    #[must_use]
    pub fn cross(self, other: Vec3) -> Vec3 {
        Vec3::new(
            self.y * other.z - self.z * other.y,
            self.z * other.x - self.x * other.z,
            self.x * other.y - self.y * other.x,
        )
    }

    #[must_use]
    pub fn length_squared(self) -> f32 {
        self.dot(self)
    }

    #[must_use]
    pub fn length(self) -> f32 {
        self.length_squared().sqrt()
    }

    /// Unit vector, or `fallback` when (near) zero — Kotlin
    /// `Geom.normalizedOr`.
    #[must_use]
    pub fn normalized_or(self, fallback: Vec3) -> Vec3 {
        let len = self.length();
        if len > 1e-9 {
            self / len
        } else {
            fallback
        }
    }

    #[must_use]
    pub fn component_min(self, other: Vec3) -> Vec3 {
        Vec3::new(
            self.x.min(other.x),
            self.y.min(other.y),
            self.z.min(other.z),
        )
    }

    #[must_use]
    pub fn component_max(self, other: Vec3) -> Vec3 {
        Vec3::new(
            self.x.max(other.x),
            self.y.max(other.y),
            self.z.max(other.z),
        )
    }

    #[must_use]
    pub fn component(self, axis: usize) -> f32 {
        match axis {
            0 => self.x,
            1 => self.y,
            _ => self.z,
        }
    }
}

impl std::ops::Add for Vec3 {
    type Output = Vec3;
    fn add(self, rhs: Vec3) -> Vec3 {
        Vec3::new(self.x + rhs.x, self.y + rhs.y, self.z + rhs.z)
    }
}

impl std::ops::Sub for Vec3 {
    type Output = Vec3;
    fn sub(self, rhs: Vec3) -> Vec3 {
        Vec3::new(self.x - rhs.x, self.y - rhs.y, self.z - rhs.z)
    }
}

impl std::ops::Neg for Vec3 {
    type Output = Vec3;
    fn neg(self) -> Vec3 {
        Vec3::new(-self.x, -self.y, -self.z)
    }
}

impl std::ops::Mul<f32> for Vec3 {
    type Output = Vec3;
    fn mul(self, rhs: f32) -> Vec3 {
        Vec3::new(self.x * rhs, self.y * rhs, self.z * rhs)
    }
}

impl std::ops::Div<f32> for Vec3 {
    type Output = Vec3;
    fn div(self, rhs: f32) -> Vec3 {
        Vec3::new(self.x / rhs, self.y / rhs, self.z / rhs)
    }
}

impl std::ops::AddAssign for Vec3 {
    fn add_assign(&mut self, rhs: Vec3) {
        *self = *self + rhs;
    }
}

impl std::ops::SubAssign for Vec3 {
    fn sub_assign(&mut self, rhs: Vec3) {
        *self = *self - rhs;
    }
}

impl std::ops::MulAssign<f32> for Vec3 {
    fn mul_assign(&mut self, rhs: f32) {
        *self = *self * rhs;
    }
}

/// Typed validation failure (Kotlin `require` becomes a value here).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PhysicsError(pub &'static str);

impl std::fmt::Display for PhysicsError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "physics validation: {}", self.0)
    }
}

impl std::error::Error for PhysicsError {}

pub type PhysicsResult<T> = Result<T, PhysicsError>;

fn require_finite(v: Vec3, message: &'static str) -> PhysicsResult<()> {
    if v.is_finite() {
        Ok(())
    } else {
        Err(PhysicsError(message))
    }
}

fn require_positive_finite(value: f32, message: &'static str) -> PhysicsResult<()> {
    if value.is_finite() && value > 0.0 {
        Ok(())
    } else {
        Err(PhysicsError(message))
    }
}

/// Sphere shape.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Sphere {
    pub center: Vec3,
    pub radius: f32,
}

impl Sphere {
    pub fn new(center: Vec3, radius: f32) -> PhysicsResult<Self> {
        require_finite(center, "Sphere.center must be finite")?;
        require_positive_finite(radius, "Sphere.radius must be positive and finite")?;
        Ok(Self { center, radius })
    }
}

/// Axis-aligned box; `min <= max` component-wise.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Aabb {
    pub min: Vec3,
    pub max: Vec3,
}

impl Aabb {
    pub fn new(min: Vec3, max: Vec3) -> PhysicsResult<Self> {
        require_finite(min, "Aabb.min must be finite")?;
        require_finite(max, "Aabb.max must be finite")?;
        if min.x > max.x || min.y > max.y || min.z > max.z {
            return Err(PhysicsError("Aabb.min must be <= max component-wise"));
        }
        Ok(Self { min, max })
    }

    /// Unchecked constructor for internal math that already validated
    /// (intersection/union of valid boxes, broadphase entries).
    #[must_use]
    pub const fn from_min_max_unchecked(min: Vec3, max: Vec3) -> Self {
        Self { min, max }
    }

    pub fn from_center_half_extents(center: Vec3, half_extents: Vec3) -> PhysicsResult<Self> {
        require_finite(half_extents, "halfExtents must be finite")?;
        if half_extents.x < 0.0 || half_extents.y < 0.0 || half_extents.z < 0.0 {
            return Err(PhysicsError("halfExtents must be >= 0"));
        }
        Ok(Self {
            min: center - half_extents,
            max: center + half_extents,
        })
    }

    #[must_use]
    pub fn center(&self) -> Vec3 {
        (self.min + self.max) * 0.5
    }

    #[must_use]
    pub fn half_extents(&self) -> Vec3 {
        (self.max - self.min) * 0.5
    }

    #[must_use]
    pub fn size(&self) -> Vec3 {
        self.max - self.min
    }

    #[must_use]
    pub fn contains(&self, point: Vec3) -> bool {
        point.x >= self.min.x
            && point.x <= self.max.x
            && point.y >= self.min.y
            && point.y <= self.max.y
            && point.z >= self.min.z
            && point.z <= self.max.z
    }

    #[must_use]
    pub fn closest_point(&self, point: Vec3) -> Vec3 {
        Vec3::new(
            point.x.clamp(self.min.x, self.max.x),
            point.y.clamp(self.min.y, self.max.y),
            point.z.clamp(self.min.z, self.max.z),
        )
    }

    pub fn expanded(&self, amount: f32) -> PhysicsResult<Self> {
        if !amount.is_finite() || amount < 0.0 {
            return Err(PhysicsError("amount must be >= 0"));
        }
        let e = Vec3::new(amount, amount, amount);
        Ok(Self {
            min: self.min - e,
            max: self.max + e,
        })
    }

    #[must_use]
    pub fn translated(&self, offset: Vec3) -> Self {
        Self {
            min: self.min + offset,
            max: self.max + offset,
        }
    }
}

/// Infinite plane: points `p` with `normal . p == distance`; the solid
/// side is the negative side, shapes are pushed toward `normal`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Plane {
    pub normal: Vec3,
    pub distance: f32,
}

impl Plane {
    pub fn new(normal: Vec3, distance: f32) -> PhysicsResult<Self> {
        require_finite(normal, "Plane.normal must be finite")?;
        if !distance.is_finite() {
            return Err(PhysicsError("Plane.distance must be finite"));
        }
        if (normal.length() - 1.0).abs() > 1e-4 {
            return Err(PhysicsError("Plane.normal must be unit length"));
        }
        Ok(Self { normal, distance })
    }

    #[must_use]
    pub fn ground(y: f32) -> Self {
        Self {
            normal: Vec3::UP,
            distance: y,
        }
    }

    pub fn from_point_normal(point: Vec3, normal: Vec3) -> PhysicsResult<Self> {
        let n = normal.normalized_or(Vec3::UP);
        Self::new(n, n.dot(point))
    }

    #[must_use]
    pub fn signed_distance(&self, point: Vec3) -> f32 {
        self.normal.dot(point) - self.distance
    }

    #[must_use]
    pub fn closest_point(&self, point: Vec3) -> Vec3 {
        point - self.normal * self.signed_distance(point)
    }
}

/// Penetration result: move the first shape along `normal` by `depth`
/// to separate. `point` is an approximate contact on the second shape.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Collision {
    pub normal: Vec3,
    pub depth: f32,
    pub point: Vec3,
}

impl Collision {
    #[must_use]
    pub fn flipped(&self) -> Self {
        Self {
            normal: -self.normal,
            depth: self.depth,
            point: self.point,
        }
    }
}

/// Penetration queries between shape pairs (Kotlin `Collisions`).
/// Every function returns `None` when separated or exactly touching.
pub mod collisions {
    use super::{Aabb, Collision, Plane, Sphere, Vec3};

    #[must_use]
    pub fn sphere_sphere(a: &Sphere, b: &Sphere) -> Option<Collision> {
        let delta = a.center - b.center;
        let dist = delta.length();
        let depth = a.radius + b.radius - dist;
        if depth <= 0.0 {
            return None;
        }
        let normal = delta.normalized_or(Vec3::UP);
        Some(Collision {
            normal,
            depth,
            point: b.center + normal * b.radius,
        })
    }

    #[must_use]
    pub fn sphere_aabb(a: &Sphere, b: &Aabb) -> Option<Collision> {
        let closest = b.closest_point(a.center);
        let delta = a.center - closest;
        let dist_sq = delta.length_squared();
        if dist_sq > 0.0 {
            let dist = dist_sq.sqrt();
            let depth = a.radius - dist;
            if depth <= 0.0 {
                return None;
            }
            return Some(Collision {
                normal: delta / dist,
                depth,
                point: closest,
            });
        }
        // Centre inside the box: exit along the axis of least travel.
        Some(min_axis_exit(a.center, a.center, b, a.radius))
    }

    #[must_use]
    pub fn aabb_sphere(a: &Aabb, b: &Sphere) -> Option<Collision> {
        sphere_aabb(b, a).map(|c| c.flipped())
    }

    #[must_use]
    pub fn sphere_plane(a: &Sphere, b: &Plane) -> Option<Collision> {
        let dist = b.signed_distance(a.center);
        let depth = a.radius - dist;
        if depth <= 0.0 {
            return None;
        }
        Some(Collision {
            normal: b.normal,
            depth,
            point: a.center - b.normal * dist,
        })
    }

    #[must_use]
    pub fn aabb_aabb(a: &Aabb, b: &Aabb) -> Option<Collision> {
        let overlap_x = a.max.x.min(b.max.x) - a.min.x.max(b.min.x);
        let overlap_y = a.max.y.min(b.max.y) - a.min.y.max(b.min.y);
        let overlap_z = a.max.z.min(b.max.z) - a.min.z.max(b.min.z);
        if overlap_x <= 0.0 || overlap_y <= 0.0 || overlap_z <= 0.0 {
            return None;
        }
        let center_delta = a.center() - b.center();
        let contact = Vec3::new(
            a.center().x.clamp(b.min.x, b.max.x),
            a.center().y.clamp(b.min.y, b.max.y),
            a.center().z.clamp(b.min.z, b.max.z),
        );
        if overlap_x <= overlap_y && overlap_x <= overlap_z {
            Some(Collision {
                normal: Vec3::new(if center_delta.x >= 0.0 { 1.0 } else { -1.0 }, 0.0, 0.0),
                depth: overlap_x,
                point: contact,
            })
        } else if overlap_y <= overlap_z {
            Some(Collision {
                normal: Vec3::new(0.0, if center_delta.y >= 0.0 { 1.0 } else { -1.0 }, 0.0),
                depth: overlap_y,
                point: contact,
            })
        } else {
            Some(Collision {
                normal: Vec3::new(0.0, 0.0, if center_delta.z >= 0.0 { 1.0 } else { -1.0 }),
                depth: overlap_z,
                point: contact,
            })
        }
    }

    #[must_use]
    pub fn aabb_plane(a: &Aabb, b: &Plane) -> Option<Collision> {
        let half = a.half_extents();
        let n = b.normal;
        let support = half.x * n.x.abs() + half.y * n.y.abs() + half.z * n.z.abs();
        let dist = b.signed_distance(a.center());
        let depth = support - dist;
        if depth <= 0.0 {
            return None;
        }
        let deepest = Vec3::new(
            if n.x >= 0.0 { a.min.x } else { a.max.x },
            if n.y >= 0.0 { a.min.y } else { a.max.y },
            if n.z >= 0.0 { a.min.z } else { a.max.z },
        );
        Some(Collision {
            normal: n,
            depth,
            point: b.closest_point(deepest),
        })
    }

    /// Least axis-aligned translation moving the box spanned by
    /// `inner_min..inner_max` (grown by `radius`) out of `box`.
    /// Candidate order is fixed; ties keep the first (deterministic).
    fn min_axis_exit(inner_min: Vec3, inner_max: Vec3, b: &Aabb, radius: f32) -> Collision {
        let mut best_depth = (b.max.x - inner_min.x) + radius;
        let mut best_normal = Vec3::UNIT_X;
        let candidates = [
            ((inner_max.x - b.min.x) + radius, -Vec3::UNIT_X),
            ((b.max.y - inner_min.y) + radius, Vec3::UNIT_Y),
            ((inner_max.y - b.min.y) + radius, -Vec3::UNIT_Y),
            ((b.max.z - inner_min.z) + radius, Vec3::UNIT_Z),
            ((inner_max.z - b.min.z) + radius, -Vec3::UNIT_Z),
        ];
        for (depth, normal) in candidates {
            if depth < best_depth {
                best_depth = depth;
                best_normal = normal;
            }
        }
        let contact = Vec3::new(
            inner_min.x.clamp(b.min.x, b.max.x),
            inner_min.y.clamp(b.min.y, b.max.y),
            inner_min.z.clamp(b.min.z, b.max.z),
        );
        Collision {
            normal: best_normal,
            depth: best_depth,
            point: contact,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::collisions::*;
    use super::*;

    #[test]
    fn vec3_math() {
        let a = Vec3::new(1.0, 2.0, 3.0);
        let b = Vec3::new(4.0, -5.0, 6.0);
        assert_eq!(a.dot(b), 12.0);
        assert_eq!(a.cross(b), Vec3::new(27.0, 6.0, -13.0));
        assert_eq!(Vec3::new(3.0, 4.0, 0.0).length(), 5.0);
        assert_eq!(Vec3::ZERO.normalized_or(Vec3::UP), Vec3::UP);
    }

    #[test]
    fn shape_validation() {
        assert!(Sphere::new(Vec3::ZERO, 0.0).is_err());
        assert!(Sphere::new(Vec3::new(f32::NAN, 0.0, 0.0), 1.0).is_err());
        assert!(Aabb::new(Vec3::new(1.0, 0.0, 0.0), Vec3::ZERO).is_err());
        assert!(Plane::new(Vec3::new(0.0, 2.0, 0.0), 0.0).is_err());
        assert_eq!(
            Plane::ground(0.0).signed_distance(Vec3::new(0.0, 3.0, 0.0)),
            3.0
        );
    }

    #[test]
    fn sphere_sphere_penetration() {
        let a = Sphere::new(Vec3::new(0.0, 0.0, 0.0), 1.0).unwrap();
        let b = Sphere::new(Vec3::new(1.5, 0.0, 0.0), 1.0).unwrap();
        let hit = sphere_sphere(&a, &b).unwrap();
        assert_eq!(hit.normal, Vec3::new(-1.0, 0.0, 0.0));
        assert_eq!(hit.depth, 0.5);
        let touching = Sphere::new(Vec3::new(2.0, 0.0, 0.0), 1.0).unwrap();
        assert!(sphere_sphere(&a, &touching).is_none());
        // Concentric: fallback normal is UP (Kotlin parity).
        let same = sphere_sphere(&a, &a).unwrap();
        assert_eq!(same.normal, Vec3::UP);
        assert_eq!(same.depth, 2.0);
    }

    #[test]
    fn sphere_aabb_inside_and_outside() {
        let b = Aabb::new(Vec3::new(-1.0, -1.0, -1.0), Vec3::new(1.0, 1.0, 1.0)).unwrap();
        let outside = Sphere::new(Vec3::new(1.4, 0.0, 0.0), 0.5).unwrap();
        let hit = sphere_aabb(&outside, &b).unwrap();
        assert!((hit.depth - 0.1).abs() < 1e-6);
        assert_eq!(hit.normal, Vec3::UNIT_X);
        let inside = Sphere::new(Vec3::new(0.9, 0.0, 0.0), 0.5).unwrap();
        let hit = sphere_aabb(&inside, &b).unwrap();
        assert_eq!(hit.normal, Vec3::UNIT_X);
        assert!((hit.depth - 0.6).abs() < 1e-6);
    }

    #[test]
    fn aabb_aabb_min_axis_and_plane() {
        let a = Aabb::from_center_half_extents(Vec3::ZERO, Vec3::new(1.0, 1.0, 1.0)).unwrap();
        let b = Aabb::from_center_half_extents(Vec3::new(1.5, 0.0, 0.0), Vec3::new(1.0, 1.0, 1.0))
            .unwrap();
        let hit = aabb_aabb(&a, &b).unwrap();
        assert_eq!(hit.normal, Vec3::new(-1.0, 0.0, 0.0));
        assert_eq!(hit.depth, 0.5);
        let ground = Plane::ground(0.0);
        let falling =
            Aabb::from_center_half_extents(Vec3::new(0.0, 0.8, 0.0), Vec3::new(0.5, 1.0, 0.5))
                .unwrap();
        let hit = aabb_plane(&falling, &ground).unwrap();
        assert!((hit.depth - 0.2).abs() < 1e-6);
        assert_eq!(hit.normal, Vec3::UP);
    }
}

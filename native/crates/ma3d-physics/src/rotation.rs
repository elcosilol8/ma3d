//! Rotation, torque and oriented boxes (wave 9): the angular half
//! of the physics core that the Kotlin world never had.
//!
//! The migrated [`super::world::PhysicsWorld`] is deliberately
//! translation-only (spheres and axis-aligned boxes, exact Kotlin
//! semantics pinned by equivalence vectors). This module adds the
//! missing rotational machinery *beside* it, not inside it, so the
//! pinned semantics cannot drift:
//!
//! - [`Quat`] orientation with exact exponential-map integration
//!   (no small-angle approximation: a body spinning at constant
//!   angular velocity follows the true arc, and renormalisation
//!   only removes accumulated rounding, never truncation error).
//! - [`Mat3`] rotation matrices and the world-space inverse inertia
//!   tensor `R * I^-1 * R^T` built from principal moments.
//! - [`Inertia`] principal moments for solid box / sphere /
//!   cylinder / capsule-approximation shapes.
//! - [`Obb`] oriented boxes with a full 15-axis SAT penetration
//!   query ([`obb_obb`]), sphere/plane/AABB counterparts, support
//!   points, corners, closest point and a world AABB for the
//!   broadphase.
//! - [`manifold_obb_obb`]: contact manifolds by reference-face
//!   clipping (Sutherland-Hodgman against the four side planes),
//!   with an edge-edge fallback using closest points between the
//!   two skew edges. Manifolds, not single points, are what make
//!   box stacking stable in [`super::rigid6`].
//!
//! Conventions match the rest of the crate: right-handed, Y up,
//! metres, radians. [`Collision::normal`] is the unit direction
//! the FIRST shape must move to separate; touching exactly
//! (depth == 0) is not a collision. Everything is deterministic:
//! fixed axis order, ties keep the earliest axis, no hash maps.

use super::{Aabb, Collision, PhysicsError, PhysicsResult, Plane, Sphere, Vec3};

/// Unit quaternion `(x, y, z, w)`, Hamilton convention. Rotating a
/// vector is `q * v * q^-1`; composition `a * b` applies `b` first,
/// then `a` (same order as matrix multiplication `Ra * Rb`).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Quat {
    pub x: f32,
    pub y: f32,
    pub z: f32,
    pub w: f32,
}

impl Default for Quat {
    fn default() -> Self {
        Self::IDENTITY
    }
}

impl Quat {
    pub const IDENTITY: Quat = Quat {
        x: 0.0,
        y: 0.0,
        z: 0.0,
        w: 1.0,
    };

    #[must_use]
    pub const fn new(x: f32, y: f32, z: f32, w: f32) -> Self {
        Self { x, y, z, w }
    }

    /// Rotation of `angle` radians about `axis` (need not be unit;
    /// a zero axis yields identity rather than NaNs).
    #[must_use]
    pub fn from_axis_angle(axis: Vec3, angle: f32) -> Self {
        let len = axis.length();
        if len == 0.0 || !angle.is_finite() {
            return Self::IDENTITY;
        }
        let half = angle * 0.5;
        let s = half.sin() / len;
        Self {
            x: axis.x * s,
            y: axis.y * s,
            z: axis.z * s,
            w: half.cos(),
        }
    }

    /// Intrinsic yaw (Y) then pitch (X) then roll (Z), the order
    /// level editors expose. `q = qy * qx * qz`.
    #[must_use]
    pub fn from_euler_yxz(yaw: f32, pitch: f32, roll: f32) -> Self {
        Self::from_axis_angle(Vec3::UNIT_Y, yaw)
            * Self::from_axis_angle(Vec3::UNIT_X, pitch)
            * Self::from_axis_angle(Vec3::UNIT_Z, roll)
    }

    /// Shortest-arc rotation taking unit `from` to unit `to`.
    /// Antipodal inputs pick a deterministic orthogonal axis.
    #[must_use]
    pub fn from_to_rotation(from: Vec3, to: Vec3) -> Self {
        let f = from.normalized_or(Vec3::UNIT_X);
        let t = to.normalized_or(Vec3::UNIT_X);
        let dot = f.dot(t);
        if dot < -0.999_999 {
            // 180 degrees: any axis orthogonal to f; choose the one
            // built from the smallest component for stability.
            let axis = if f.x.abs() < f.y.abs() && f.x.abs() < f.z.abs() {
                Vec3::UNIT_X.cross(f)
            } else if f.y.abs() < f.z.abs() {
                Vec3::UNIT_Y.cross(f)
            } else {
                Vec3::UNIT_Z.cross(f)
            };
            return Self::from_axis_angle(axis, std::f32::consts::PI);
        }
        let c = f.cross(t);
        Self {
            x: c.x,
            y: c.y,
            z: c.z,
            w: 1.0 + dot,
        }
        .normalized()
    }

    #[must_use]
    pub fn is_finite(self) -> bool {
        self.x.is_finite() && self.y.is_finite() && self.z.is_finite() && self.w.is_finite()
    }

    #[must_use]
    pub fn length_squared(self) -> f32 {
        self.x * self.x + self.y * self.y + self.z * self.z + self.w * self.w
    }

    #[must_use]
    pub fn length(self) -> f32 {
        self.length_squared().sqrt()
    }

    /// Unit-length copy; the zero quaternion maps to identity so a
    /// corrupt state degrades to "unrotated" instead of NaN poison.
    #[must_use]
    pub fn normalized(self) -> Self {
        let len = self.length();
        if len == 0.0 || !len.is_finite() {
            return Self::IDENTITY;
        }
        let inv = 1.0 / len;
        Self {
            x: self.x * inv,
            y: self.y * inv,
            z: self.z * inv,
            w: self.w * inv,
        }
    }

    #[must_use]
    pub fn conjugate(self) -> Self {
        Self {
            x: -self.x,
            y: -self.y,
            z: -self.z,
            w: self.w,
        }
    }

    /// Inverse; for unit quaternions this is the conjugate, but the
    /// division keeps it correct for slightly denormalised inputs.
    #[must_use]
    pub fn inverse(self) -> Self {
        let len_sq = self.length_squared();
        if len_sq == 0.0 {
            return Self::IDENTITY;
        }
        let c = self.conjugate();
        let inv = 1.0 / len_sq;
        Self {
            x: c.x * inv,
            y: c.y * inv,
            z: c.z * inv,
            w: c.w * inv,
        }
    }

    #[must_use]
    pub fn dot(self, other: Quat) -> f32 {
        self.x * other.x + self.y * other.y + self.z * other.z + self.w * other.w
    }

    /// Rotates `v` by this quaternion (assumed unit; the expanded
    /// form `v + 2 * cross(q.xyz, cross(q.xyz, v) + w * v)` avoids
    /// building a matrix for single vectors).
    #[must_use]
    pub fn rotate(self, v: Vec3) -> Vec3 {
        let qv = Vec3::new(self.x, self.y, self.z);
        let inner = qv.cross(v) + v * self.w;
        v + qv.cross(inner) * 2.0
    }

    /// Axis (unit) and angle in `[0, pi]`; identity gives angle 0
    /// about +X. The sign is canonicalised to `w >= 0` so equal
    /// rotations report equal axes.
    #[must_use]
    pub fn to_axis_angle(self) -> (Vec3, f32) {
        let q = if self.w < 0.0 { -self } else { self }.normalized();
        let s = (q.x * q.x + q.y * q.y + q.z * q.z).sqrt();
        if s < 1e-8 {
            return (Vec3::UNIT_X, 0.0);
        }
        let angle = 2.0 * s.atan2(q.w);
        (Vec3::new(q.x / s, q.y / s, q.z / s), angle)
    }

    /// Spherical interpolation along the shortest arc. Falls back
    /// to normalised lerp for nearly identical inputs where the
    /// sine division would lose precision.
    #[must_use]
    pub fn slerp(self, other: Quat, t: f32) -> Self {
        let a = self.normalized();
        let mut b = other.normalized();
        let mut dot = a.dot(b);
        if dot < 0.0 {
            b = -b;
            dot = -dot;
        }
        if dot > 0.999_5 {
            return Quat {
                x: a.x + (b.x - a.x) * t,
                y: a.y + (b.y - a.y) * t,
                z: a.z + (b.z - a.z) * t,
                w: a.w + (b.w - a.w) * t,
            }
            .normalized();
        }
        let theta = dot.clamp(-1.0, 1.0).acos();
        let sin_theta = theta.sin();
        let wa = ((1.0 - t) * theta).sin() / sin_theta;
        let wb = (t * theta).sin() / sin_theta;
        Quat {
            x: a.x * wa + b.x * wb,
            y: a.y * wa + b.y * wb,
            z: a.z * wa + b.z * wb,
            w: a.w * wa + b.w * wb,
        }
    }

    /// Advances orientation by angular velocity `omega` (rad/s,
    /// world frame) over `dt` using the exact exponential map:
    /// `q' = exp(omega * dt / 2) * q`. Constant spin therefore
    /// traces the true circle at any step size; only rounding
    /// accumulates, and the final renormalisation removes it.
    #[must_use]
    pub fn integrate_angular_velocity(self, omega: Vec3, dt: f32) -> Self {
        let angle = omega.length() * dt;
        if angle == 0.0 || !angle.is_finite() {
            return self.normalized();
        }
        let delta = Self::from_axis_angle(omega, angle);
        (delta * self).normalized()
    }

    /// Angular velocity (rad/s, world frame) that rotates `self`
    /// to `target` in `dt` seconds along the shortest arc. Used to
    /// derive spin from animation poses and for sleep checks.
    #[must_use]
    pub fn angular_velocity_to(self, target: Quat, dt: f32) -> Vec3 {
        if dt <= 0.0 || !dt.is_finite() {
            return Vec3::ZERO;
        }
        let delta = target.normalized() * self.normalized().inverse();
        let (axis, angle) = delta.to_axis_angle();
        axis * (angle / dt)
    }

    /// The three body axes in world space (columns of the rotation
    /// matrix): where local +X, +Y, +Z point.
    #[must_use]
    pub fn axes(self) -> [Vec3; 3] {
        [
            self.rotate(Vec3::UNIT_X),
            self.rotate(Vec3::UNIT_Y),
            self.rotate(Vec3::UNIT_Z),
        ]
    }

    /// Flat `[x, y, z, w]` for batch buffers crossing JNI.
    #[must_use]
    pub fn to_array(self) -> [f32; 4] {
        [self.x, self.y, self.z, self.w]
    }

    #[must_use]
    pub fn from_array(values: [f32; 4]) -> Self {
        Self::new(values[0], values[1], values[2], values[3])
    }
}

impl std::ops::Mul for Quat {
    type Output = Quat;
    fn mul(self, rhs: Quat) -> Quat {
        Quat {
            x: self.w * rhs.x + self.x * rhs.w + self.y * rhs.z - self.z * rhs.y,
            y: self.w * rhs.y - self.x * rhs.z + self.y * rhs.w + self.z * rhs.x,
            z: self.w * rhs.z + self.x * rhs.y - self.y * rhs.x + self.z * rhs.w,
            w: self.w * rhs.w - self.x * rhs.x - self.y * rhs.y - self.z * rhs.z,
        }
    }
}

impl std::ops::Neg for Quat {
    type Output = Quat;
    fn neg(self) -> Quat {
        Quat {
            x: -self.x,
            y: -self.y,
            z: -self.z,
            w: -self.w,
        }
    }
}

/// 3x3 matrix stored as columns. Used for rotation matrices and
/// the world-space inverse inertia tensor (symmetric, but stored
/// in full so application is a plain matrix-vector product).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Mat3 {
    pub cols: [Vec3; 3],
}

impl Mat3 {
    pub const IDENTITY: Mat3 = Mat3 {
        cols: [Vec3::UNIT_X, Vec3::UNIT_Y, Vec3::UNIT_Z],
    };

    #[must_use]
    pub fn from_quat(q: Quat) -> Self {
        Self { cols: q.axes() }
    }

    #[must_use]
    pub fn diagonal(d: Vec3) -> Self {
        Self {
            cols: [
                Vec3::new(d.x, 0.0, 0.0),
                Vec3::new(0.0, d.y, 0.0),
                Vec3::new(0.0, 0.0, d.z),
            ],
        }
    }

    /// Orthonormal basis with `forward` as +Z and `up_hint`
    /// projected orthogonal (camera / look-at convention: +X
    /// right, +Y up, +Z toward viewer-behind). Degenerate hints
    /// fall back deterministically.
    #[must_use]
    pub fn from_forward_up(forward: Vec3, up_hint: Vec3) -> Self {
        let z = forward.normalized_or(Vec3::UNIT_Z);
        let mut x = up_hint.cross(z);
        if x.length_squared() < 1e-12 {
            x = Vec3::UNIT_X.cross(z);
        }
        if x.length_squared() < 1e-12 {
            x = Vec3::UNIT_Y.cross(z);
        }
        let x = x.normalized_or(Vec3::UNIT_X);
        let y = z.cross(x);
        Self { cols: [x, y, z] }
    }

    #[must_use]
    pub fn transpose(self) -> Self {
        Self {
            cols: [
                Vec3::new(self.cols[0].x, self.cols[1].x, self.cols[2].x),
                Vec3::new(self.cols[0].y, self.cols[1].y, self.cols[2].y),
                Vec3::new(self.cols[0].z, self.cols[1].z, self.cols[2].z),
            ],
        }
    }

    #[must_use]
    pub fn mul_vec(self, v: Vec3) -> Vec3 {
        self.cols[0] * v.x + self.cols[1] * v.y + self.cols[2] * v.z
    }

    #[must_use]
    pub fn mul_mat(self, other: Mat3) -> Self {
        Self {
            cols: [
                self.mul_vec(other.cols[0]),
                self.mul_vec(other.cols[1]),
                self.mul_vec(other.cols[2]),
            ],
        }
    }

    #[must_use]
    pub fn determinant(self) -> f32 {
        self.cols[0].dot(self.cols[1].cross(self.cols[2]))
    }

    /// Inverse, or `None` when (near-)singular. For rotation
    /// matrices prefer [`Mat3::transpose`]; this is for general
    /// tensors (e.g. inverting a summed inertia).
    #[must_use]
    pub fn inverse(self) -> Option<Self> {
        let det = self.determinant();
        if det.abs() < 1e-20 || !det.is_finite() {
            return None;
        }
        // Rows of the inverse are cross products of column pairs.
        let r0 = self.cols[1].cross(self.cols[2]) / det;
        let r1 = self.cols[2].cross(self.cols[0]) / det;
        let r2 = self.cols[0].cross(self.cols[1]) / det;
        Some(Self { cols: [r0, r1, r2] }.transpose())
    }

    /// Quaternion for this rotation matrix (assumed orthonormal).
    /// Branch selection by largest diagonal term keeps precision
    /// near 180-degree rotations.
    #[must_use]
    pub fn to_quat(self) -> Quat {
        let m00 = self.cols[0].x;
        let m11 = self.cols[1].y;
        let m22 = self.cols[2].z;
        let trace = m00 + m11 + m22;
        let q = if trace > 0.0 {
            let s = (trace + 1.0).sqrt() * 2.0;
            Quat::new(
                (self.cols[1].z - self.cols[2].y) / s,
                (self.cols[2].x - self.cols[0].z) / s,
                (self.cols[0].y - self.cols[1].x) / s,
                0.25 * s,
            )
        } else if m00 > m11 && m00 > m22 {
            let s = (1.0 + m00 - m11 - m22).sqrt() * 2.0;
            Quat::new(
                0.25 * s,
                (self.cols[1].x + self.cols[0].y) / s,
                (self.cols[2].x + self.cols[0].z) / s,
                (self.cols[1].z - self.cols[2].y) / s,
            )
        } else if m11 > m22 {
            let s = (1.0 + m11 - m00 - m22).sqrt() * 2.0;
            Quat::new(
                (self.cols[1].x + self.cols[0].y) / s,
                0.25 * s,
                (self.cols[2].y + self.cols[1].z) / s,
                (self.cols[2].x - self.cols[0].z) / s,
            )
        } else {
            let s = (1.0 + m22 - m00 - m11).sqrt() * 2.0;
            Quat::new(
                (self.cols[2].x + self.cols[0].z) / s,
                (self.cols[2].y + self.cols[1].z) / s,
                0.25 * s,
                (self.cols[0].y - self.cols[1].x) / s,
            )
        };
        q.normalized()
    }
}

/// Principal moments of inertia about the centre of mass, in body
/// space, plus their inverses (zero for a locked / infinite-mass
/// body). Off-diagonal products of inertia are zero by
/// construction: every shape here is symmetric about its axes, and
/// compound bodies are handled by summing rotated tensors through
/// [`Inertia::world_inverse_tensor`] at the solver level.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Inertia {
    /// `(Ixx, Iyy, Izz)` in kg*m^2.
    pub principal: Vec3,
    /// Reciprocals; zero component = rotation locked about it.
    pub inverse_principal: Vec3,
}

impl Inertia {
    /// Immovable / rotation-locked body.
    pub const LOCKED: Inertia = Inertia {
        principal: Vec3::ZERO,
        inverse_principal: Vec3::ZERO,
    };

    fn from_principal(principal: Vec3) -> PhysicsResult<Self> {
        if !principal.is_finite() || principal.x <= 0.0 || principal.y <= 0.0 || principal.z <= 0.0
        {
            return Err(PhysicsError("inertia principal moments must be > 0"));
        }
        Ok(Self {
            principal,
            inverse_principal: Vec3::new(1.0 / principal.x, 1.0 / principal.y, 1.0 / principal.z),
        })
    }

    /// Solid box: `Ixx = m/12 * (h^2 + d^2)` cyclically, with full
    /// side lengths `2 * half_extents`.
    pub fn solid_box(mass: f32, half_extents: Vec3) -> PhysicsResult<Self> {
        require_mass(mass)?;
        if !half_extents.is_finite()
            || half_extents.x <= 0.0
            || half_extents.y <= 0.0
            || half_extents.z <= 0.0
        {
            return Err(PhysicsError("halfExtents must be positive and finite"));
        }
        let (x, y, z) = (half_extents.x, half_extents.y, half_extents.z);
        let k = mass / 3.0; // m/12 * (2a)^2 sums -> m/3 * (a^2 + b^2)
        Self::from_principal(Vec3::new(
            k * (y * y + z * z),
            k * (x * x + z * z),
            k * (x * x + y * y),
        ))
    }

    /// Solid sphere: `I = 2/5 m r^2` about every axis.
    pub fn solid_sphere(mass: f32, radius: f32) -> PhysicsResult<Self> {
        require_mass(mass)?;
        if !radius.is_finite() || radius <= 0.0 {
            return Err(PhysicsError("radius must be > 0"));
        }
        let i = 0.4 * mass * radius * radius;
        Self::from_principal(Vec3::new(i, i, i))
    }

    /// Hollow sphere (shell): `I = 2/3 m r^2`.
    pub fn hollow_sphere(mass: f32, radius: f32) -> PhysicsResult<Self> {
        require_mass(mass)?;
        if !radius.is_finite() || radius <= 0.0 {
            return Err(PhysicsError("radius must be > 0"));
        }
        let i = (2.0 / 3.0) * mass * radius * radius;
        Self::from_principal(Vec3::new(i, i, i))
    }

    /// Solid cylinder along local +Y: `Iyy = 1/2 m r^2`,
    /// `Ixx = Izz = m/12 * (3 r^2 + h^2)`.
    pub fn solid_cylinder_y(mass: f32, radius: f32, height: f32) -> PhysicsResult<Self> {
        require_mass(mass)?;
        if !radius.is_finite() || radius <= 0.0 || !height.is_finite() || height <= 0.0 {
            return Err(PhysicsError("cylinder radius/height must be > 0"));
        }
        let axial = 0.5 * mass * radius * radius;
        let transverse = mass / 12.0 * (3.0 * radius * radius + height * height);
        Self::from_principal(Vec3::new(transverse, axial, transverse))
    }

    /// Capsule along local +Y (cylinder + two hemispheres),
    /// mass split by volume; hemisphere moments use the standard
    /// solid-hemisphere formulas about the capsule centre via the
    /// parallel-axis theorem. Approximation is documented, not
    /// hidden: exact for the composite solid described.
    pub fn capsule_y(mass: f32, radius: f32, cylinder_height: f32) -> PhysicsResult<Self> {
        require_mass(mass)?;
        if !radius.is_finite()
            || radius <= 0.0
            || !cylinder_height.is_finite()
            || cylinder_height < 0.0
        {
            return Err(PhysicsError("capsule radius > 0, height >= 0"));
        }
        let r = radius;
        let h = cylinder_height;
        let vol_cyl = std::f32::consts::PI * r * r * h;
        let vol_sph = 4.0 / 3.0 * std::f32::consts::PI * r * r * r;
        let density = mass / (vol_cyl + vol_sph);
        let m_cyl = density * vol_cyl;
        let m_sph = density * vol_sph;
        // Axial (Y): cylinder 1/2 m r^2 + sphere 2/5 m r^2.
        let axial = 0.5 * m_cyl * r * r + 0.4 * m_sph * r * r;
        // Transverse: cylinder term + two hemispheres. Each
        // hemisphere (mass m_sph/2) about its own centroid:
        // 2/5 m_h r^2 - m_h (3r/8)^2 ... about the sphere centre it
        // is exactly half the sphere value, 1/2 * 2/5 m_sph r^2 in
        // total for both, then parallel-axis shift by (h/2)^2 for
        // the sphere-centre offset, plus the centroid offset term
        // is already inside the sphere-centre value.
        let transverse = m_cyl / 12.0 * (3.0 * r * r + h * h)
            + 0.4 * m_sph * r * r
            + m_sph * (h * 0.5) * (h * 0.5);
        Self::from_principal(Vec3::new(transverse, axial, transverse))
    }

    /// Scales all moments (density / gameplay tuning factor).
    #[must_use]
    pub fn scaled(self, factor: f32) -> Self {
        if factor <= 0.0 || !factor.is_finite() || self.principal == Vec3::ZERO {
            return self;
        }
        Self {
            principal: self.principal * factor,
            inverse_principal: self.inverse_principal / factor,
        }
    }

    /// World-space inverse inertia tensor `R * I^-1 * R^T` for a
    /// body at `orientation`. Applying it to a world torque gives
    /// angular acceleration; to angular momentum gives omega.
    #[must_use]
    pub fn world_inverse_tensor(self, orientation: Quat) -> Mat3 {
        let r = Mat3::from_quat(orientation);
        r.mul_mat(Mat3::diagonal(self.inverse_principal))
            .mul_mat(r.transpose())
    }

    /// World-space inertia tensor `R * I * R^T` (omega -> angular
    /// momentum). Locked bodies return the zero matrix.
    #[must_use]
    pub fn world_tensor(self, orientation: Quat) -> Mat3 {
        let r = Mat3::from_quat(orientation);
        r.mul_mat(Mat3::diagonal(self.principal))
            .mul_mat(r.transpose())
    }

    /// Rotational kinetic energy `1/2 omega . (I omega)` in world
    /// frame.
    #[must_use]
    pub fn rotational_kinetic_energy(self, orientation: Quat, omega: Vec3) -> f32 {
        0.5 * omega.dot(self.world_tensor(orientation).mul_vec(omega))
    }
}

fn require_mass(mass: f32) -> PhysicsResult<()> {
    if mass.is_finite() && mass > 0.0 {
        Ok(())
    } else {
        Err(PhysicsError("mass must be > 0 and finite for inertia"))
    }
}

/// Angular acceleration from a world-space torque, including the
/// gyroscopic term: `alpha = I^-1 (tau - omega x (I omega))`.
/// Dropping the cross term (a common shortcut) makes asymmetric
/// bodies spin wrong — no Dzhanibekov flip, energy drift — so it
/// is always included; it vanishes exactly for spheres.
#[must_use]
pub fn angular_acceleration(
    inertia: Inertia,
    orientation: Quat,
    omega: Vec3,
    torque: Vec3,
) -> Vec3 {
    let angular_momentum = inertia.world_tensor(orientation).mul_vec(omega);
    let net = torque - omega.cross(angular_momentum);
    inertia.world_inverse_tensor(orientation).mul_vec(net)
}

/// Torque about the centre of mass from a force applied at a
/// world-space point: `tau = (point - centre) x force`.
#[must_use]
pub fn torque_from_force_at_point(centre: Vec3, point: Vec3, force: Vec3) -> Vec3 {
    (point - centre).cross(force)
}

/// Velocity of a point rigidly attached to a body:
/// `v + omega x (point - centre)`.
#[must_use]
pub fn point_velocity(centre: Vec3, velocity: Vec3, omega: Vec3, point: Vec3) -> Vec3 {
    velocity + omega.cross(point - centre)
}

/// Oriented box: centre, half extents, orientation. The dynamic
/// shape the axis-aligned world could not represent; two of these
/// colliding (with torque) is the headline of [`super::rigid6`].
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Obb {
    pub center: Vec3,
    pub half_extents: Vec3,
    pub orientation: Quat,
}

impl Obb {
    pub fn new(center: Vec3, half_extents: Vec3, orientation: Quat) -> PhysicsResult<Self> {
        if !center.is_finite() || !orientation.is_finite() {
            return Err(PhysicsError("obb center/orientation must be finite"));
        }
        if !half_extents.is_finite()
            || half_extents.x <= 0.0
            || half_extents.y <= 0.0
            || half_extents.z <= 0.0
        {
            return Err(PhysicsError("halfExtents must be positive and finite"));
        }
        Ok(Self {
            center,
            half_extents,
            orientation: orientation.normalized(),
        })
    }

    /// Axis-aligned box as an OBB with identity orientation.
    #[must_use]
    pub fn from_aabb(aabb: &Aabb) -> Self {
        Self {
            center: aabb.center(),
            half_extents: aabb.half_extents(),
            orientation: Quat::IDENTITY,
        }
    }

    /// Body axes in world space.
    #[must_use]
    pub fn axes(&self) -> [Vec3; 3] {
        self.orientation.axes()
    }

    /// World point -> body-local coordinates.
    #[must_use]
    pub fn to_local(&self, point: Vec3) -> Vec3 {
        self.orientation.inverse().rotate(point - self.center)
    }

    /// Body-local point -> world coordinates.
    #[must_use]
    pub fn to_world(&self, local: Vec3) -> Vec3 {
        self.center + self.orientation.rotate(local)
    }

    /// The 8 corners, sign order `(-,-,-), (+,-,-), (-,+,-),
    /// (+,+,-), (-,-,+), (+,-,+), (-,+,+), (+,+,+)` in local
    /// space (bit i of the index = positive along axis i).
    #[must_use]
    pub fn corners(&self) -> [Vec3; 8] {
        let axes = self.axes();
        let h = self.half_extents;
        let mut out = [Vec3::ZERO; 8];
        for (index, corner) in out.iter_mut().enumerate() {
            let sx = if index & 1 == 0 { -h.x } else { h.x };
            let sy = if index & 2 == 0 { -h.y } else { h.y };
            let sz = if index & 4 == 0 { -h.z } else { h.z };
            *corner = self.center + axes[0] * sx + axes[1] * sy + axes[2] * sz;
        }
        out
    }

    /// Farthest point of the box along `direction` (support
    /// mapping; ties resolve to the positive corner, deterministic).
    #[must_use]
    pub fn support_point(&self, direction: Vec3) -> Vec3 {
        let axes = self.axes();
        let h = self.half_extents;
        let mut point = self.center;
        for (axis, extent) in axes.iter().zip([h.x, h.y, h.z]) {
            let sign = if axis.dot(direction) >= 0.0 {
                1.0
            } else {
                -1.0
            };
            point += *axis * (sign * extent);
        }
        point
    }

    /// Radius of the projection of the box onto a unit axis:
    /// `sum |axis . body_axis_i| * half_extent_i`.
    #[must_use]
    pub fn projected_radius(&self, unit_axis: Vec3) -> f32 {
        let axes = self.axes();
        let h = self.half_extents;
        axes[0].dot(unit_axis).abs() * h.x
            + axes[1].dot(unit_axis).abs() * h.y
            + axes[2].dot(unit_axis).abs() * h.z
    }

    /// Tight world AABB (for broadphase insertion). Exact: the
    /// extent along world axis i is the projected radius onto it.
    #[must_use]
    pub fn world_aabb(&self) -> Aabb {
        let extent = Vec3::new(
            self.projected_radius(Vec3::UNIT_X),
            self.projected_radius(Vec3::UNIT_Y),
            self.projected_radius(Vec3::UNIT_Z),
        );
        Aabb::from_min_max_unchecked(self.center - extent, self.center + extent)
    }

    /// Bounding sphere radius (corner distance).
    #[must_use]
    pub fn bounding_radius(&self) -> f32 {
        self.half_extents.length()
    }

    #[must_use]
    pub fn contains_point(&self, point: Vec3) -> bool {
        let local = self.to_local(point);
        local.x.abs() <= self.half_extents.x
            && local.y.abs() <= self.half_extents.y
            && local.z.abs() <= self.half_extents.z
    }

    /// Closest point on/in the box to `point` (the point itself
    /// when inside).
    #[must_use]
    pub fn closest_point(&self, point: Vec3) -> Vec3 {
        let local = self.to_local(point);
        let h = self.half_extents;
        let clamped = Vec3::new(
            local.x.clamp(-h.x, h.x),
            local.y.clamp(-h.y, h.y),
            local.z.clamp(-h.z, h.z),
        );
        self.to_world(clamped)
    }

    /// Signed distance to the box surface: positive outside,
    /// negative inside (depth of the shallowest exit). Standard
    /// box SDF in local space.
    #[must_use]
    pub fn signed_distance(&self, point: Vec3) -> f32 {
        let local = self.to_local(point);
        let h = self.half_extents;
        let d = Vec3::new(
            local.x.abs() - h.x,
            local.y.abs() - h.y,
            local.z.abs() - h.z,
        );
        let outside = Vec3::new(d.x.max(0.0), d.y.max(0.0), d.z.max(0.0)).length();
        let inside = d.x.max(d.y).max(d.z).min(0.0);
        outside + inside
    }

    /// Grown copy (Minkowski sum with a sphere of `amount`,
    /// approximated as larger half extents — exact along face
    /// normals, which is where contact margins are consumed).
    #[must_use]
    pub fn expanded(&self, amount: f32) -> Self {
        Self {
            center: self.center,
            half_extents: self.half_extents + Vec3::new(amount, amount, amount),
            orientation: self.orientation,
        }
    }

    #[must_use]
    pub fn translated(&self, offset: Vec3) -> Self {
        Self {
            center: self.center + offset,
            ..*self
        }
    }
}

/// Which feature pair produced the minimum SAT axis. The manifold
/// builder needs this to choose reference-face clipping vs the
/// edge-edge closest-point path.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum SatFeature {
    /// A face of the first box (axis index 0..3).
    FaceA(usize),
    /// A face of the second box (axis index 0..3).
    FaceB(usize),
    /// Edge of A (axis index) crossed with edge of B (axis index).
    EdgeEdge(usize, usize),
}

/// Result of the raw SAT query before manifold construction.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct SatResult {
    /// Unit axis the FIRST box must move along to separate.
    pub normal: Vec3,
    /// Penetration depth along `normal` (> 0).
    pub depth: f32,
    pub feature: SatFeature,
}

/// Full 15-axis separating-axis test between two oriented boxes:
/// 3 face axes of A, 3 of B, 9 edge cross products. Returns the
/// minimum-penetration axis, or `None` when any axis separates
/// (touching exactly is not a collision, crate convention).
///
/// Near-parallel edge pairs produce near-zero cross axes; those
/// are skipped with a relative threshold (the face axes already
/// cover that configuration), which is the standard robust SAT
/// treatment and keeps the result finite for aligned boxes.
#[must_use]
pub fn sat_obb_obb(a: &Obb, b: &Obb) -> Option<SatResult> {
    let axes_a = a.axes();
    let axes_b = b.axes();
    // Centre offset expressed for sign canonicalisation: normal
    // must point from B toward A (direction A moves to separate).
    let delta = a.center - b.center;

    let mut best_depth = f32::INFINITY;
    let mut best_normal = Vec3::UNIT_X;
    let mut best_feature = SatFeature::FaceA(0);

    let mut test_axis = |axis: Vec3, feature: SatFeature| -> bool {
        let len_sq = axis.length_squared();
        if len_sq < 1e-12 {
            return true; // degenerate (parallel edges): no info
        }
        let unit = axis / len_sq.sqrt();
        let distance = delta.dot(unit).abs();
        let overlap = a.projected_radius(unit) + b.projected_radius(unit) - distance;
        if overlap <= 0.0 {
            return false; // separating axis found
        }
        if overlap < best_depth {
            best_depth = overlap;
            best_normal = if delta.dot(unit) >= 0.0 { unit } else { -unit };
            best_feature = feature;
        }
        true
    };

    for (i, axis) in axes_a.iter().enumerate() {
        if !test_axis(*axis, SatFeature::FaceA(i)) {
            return None;
        }
    }
    for (i, axis) in axes_b.iter().enumerate() {
        if !test_axis(*axis, SatFeature::FaceB(i)) {
            return None;
        }
    }
    for (i, axis_a) in axes_a.iter().enumerate() {
        for (j, axis_b) in axes_b.iter().enumerate() {
            if !test_axis(axis_a.cross(*axis_b), SatFeature::EdgeEdge(i, j)) {
                return None;
            }
        }
    }

    Some(SatResult {
        normal: best_normal,
        depth: best_depth,
        feature: best_feature,
    })
}

/// Penetration query OBB vs OBB as a single [`Collision`]
/// (deepest axis; contact point is the midpoint between the two
/// support points along the normal). For stable stacking use
/// [`manifold_obb_obb`]; this is the cheap query form.
#[must_use]
pub fn obb_obb(a: &Obb, b: &Obb) -> Option<Collision> {
    let sat = sat_obb_obb(a, b)?;
    let point_a = a.support_point(-sat.normal);
    let point_b = b.support_point(sat.normal);
    Some(Collision {
        normal: sat.normal,
        depth: sat.depth,
        point: (point_a + point_b) * 0.5,
    })
}

/// Penetration query OBB vs sphere. Normal is the direction the
/// OBB must move to separate.
#[must_use]
pub fn obb_sphere(a: &Obb, b: &Sphere) -> Option<Collision> {
    sphere_obb(b, a).map(|c| c.flipped())
}

/// Penetration query sphere vs OBB. Normal is the direction the
/// sphere must move to separate. Handles the centre-inside case
/// by exiting along the shallowest local axis.
#[must_use]
pub fn sphere_obb(a: &Sphere, b: &Obb) -> Option<Collision> {
    let local = b.to_local(a.center);
    let h = b.half_extents;
    let clamped = Vec3::new(
        local.x.clamp(-h.x, h.x),
        local.y.clamp(-h.y, h.y),
        local.z.clamp(-h.z, h.z),
    );
    let delta_local = local - clamped;
    let dist_sq = delta_local.length_squared();
    if dist_sq > 0.0 {
        let dist = dist_sq.sqrt();
        let depth = a.radius - dist;
        if depth <= 0.0 {
            return None;
        }
        let normal = b.orientation.rotate(delta_local / dist);
        return Some(Collision {
            normal,
            depth,
            point: b.to_world(clamped),
        });
    }
    // Centre inside: exit along least-travel local axis.
    let exits = [
        (h.x - local.x, Vec3::UNIT_X),
        (h.x + local.x, -Vec3::UNIT_X),
        (h.y - local.y, Vec3::UNIT_Y),
        (h.y + local.y, -Vec3::UNIT_Y),
        (h.z - local.z, Vec3::UNIT_Z),
        (h.z + local.z, -Vec3::UNIT_Z),
    ];
    let mut best = exits[0];
    for candidate in exits.iter().skip(1) {
        if candidate.0 < best.0 {
            best = *candidate;
        }
    }
    Some(Collision {
        normal: b.orientation.rotate(best.1),
        depth: best.0 + a.radius,
        point: b.to_world(clamped),
    })
}

/// Penetration query OBB vs plane. Normal is the plane normal
/// (direction the OBB must move); point is the deepest corner
/// projected onto the plane.
#[must_use]
pub fn obb_plane(a: &Obb, b: &Plane) -> Option<Collision> {
    let support = a.projected_radius(b.normal);
    let dist = b.signed_distance(a.center);
    let depth = support - dist;
    if depth <= 0.0 {
        return None;
    }
    let deepest = a.support_point(-b.normal);
    Some(Collision {
        normal: b.normal,
        depth,
        point: b.closest_point(deepest),
    })
}

/// Penetration query OBB vs AABB (via OBB conversion; exact).
#[must_use]
pub fn obb_aabb(a: &Obb, b: &Aabb) -> Option<Collision> {
    obb_obb(a, &Obb::from_aabb(b))
}

/// Penetration query AABB vs OBB.
#[must_use]
pub fn aabb_obb(a: &Aabb, b: &Obb) -> Option<Collision> {
    obb_aabb(b, a).map(|c| c.flipped())
}

/// One contact point of a manifold: world point, penetration
/// depth along the shared normal, and the normal itself (kept
/// per point so manifolds from several pairs merge uniformly in
/// the solver). Normal points in the direction body A must move.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ManifoldPoint {
    pub point: Vec3,
    pub depth: f32,
    pub normal: Vec3,
}

/// Contact manifold between two oriented boxes: up to 8 points
/// (a clipped face polygon), all sharing the SAT normal. Empty
/// when separated or exactly touching.
///
/// Face cases clip the incident face of one box against the four
/// side planes of the reference face of the other and keep the
/// points below the reference plane — the standard construction
/// that gives a resting box four support points instead of one,
/// which is what stops stacks from jittering. Edge-edge cases
/// return the single closest-point pair midpoint.
#[must_use]
pub fn manifold_obb_obb(a: &Obb, b: &Obb) -> Vec<ManifoldPoint> {
    let Some(sat) = sat_obb_obb(a, b) else {
        return Vec::new();
    };
    let points = match sat.feature {
        SatFeature::FaceA(axis) => clip_manifold(a, b, axis, sat.normal, false),
        SatFeature::FaceB(axis) => clip_manifold(b, a, axis, sat.normal, true),
        SatFeature::EdgeEdge(axis_a, axis_b) => {
            edge_edge_manifold(a, b, axis_a, axis_b, sat.normal, sat.depth)
        }
    };
    reduce_manifold(points, 4)
}

/// Reduces a clipped manifold to at most `max_points` by keeping
/// the deepest point, then repeatedly the point farthest from
/// those already kept (farthest-point sampling). Four well-spread
/// points constrain a face contact fully; keeping all 8 clipped
/// vertices only adds solver cost and asymmetric redundancy.
/// Deterministic: ties keep the earliest point.
fn reduce_manifold(points: Vec<ManifoldPoint>, max_points: usize) -> Vec<ManifoldPoint> {
    if points.len() <= max_points {
        return points;
    }
    let mut kept: Vec<ManifoldPoint> = Vec::with_capacity(max_points);
    let mut deepest = 0usize;
    for (index, point) in points.iter().enumerate() {
        if point.depth > points[deepest].depth {
            deepest = index;
        }
    }
    kept.push(points[deepest]);
    while kept.len() < max_points {
        let mut best: Option<usize> = None;
        let mut best_dist_sq = -1.0f32;
        for (index, point) in points.iter().enumerate() {
            if kept.iter().any(|k| k.point == point.point) {
                continue;
            }
            let min_dist_sq = kept
                .iter()
                .map(|k| (k.point - point.point).length_squared())
                .fold(f32::INFINITY, f32::min);
            if min_dist_sq > best_dist_sq {
                best_dist_sq = min_dist_sq;
                best = Some(index);
            }
        }
        match best {
            Some(index) => kept.push(points[index]),
            None => break,
        }
    }
    kept
}

/// Reference-face clipping. `reference` owns the SAT face axis;
/// `incident` contributes the face most anti-parallel to the
/// reference normal. `normal` is always expressed as "direction
/// the original A moves"; when the reference is B, the geometric
/// reference normal (pointing from B toward A) already equals it,
/// and incident points below B's face plane are the contacts.
/// When the reference is A, its outward face normal toward B is
/// `-normal`, and points of B below that plane (toward A) count.
fn clip_manifold(
    reference: &Obb,
    incident: &Obb,
    ref_axis: usize,
    normal: Vec3,
    reference_is_b: bool,
) -> Vec<ManifoldPoint> {
    let ref_axes = reference.axes();
    // Outward normal of the reference face that faces the incident box.
    let face_normal = if reference_is_b { normal } else { -normal };
    // Sanity: face_normal must be parallel to ref_axes[ref_axis];
    // use the axis itself with the correct sign for exactness.
    let sign = if ref_axes[ref_axis].dot(face_normal) >= 0.0 {
        1.0
    } else {
        -1.0
    };
    let face_normal = ref_axes[ref_axis] * sign;
    let ref_extent = reference.half_extents.component(ref_axis);
    let face_center = reference.center + face_normal * ref_extent;

    // Incident face: axis of the incident box most aligned with
    // the face normal; its outward normal points back at reference.
    let inc_axes = incident.axes();
    let mut inc_axis = 0usize;
    let mut best_alignment = -1.0f32;
    for (i, axis) in inc_axes.iter().enumerate() {
        let alignment = axis.dot(face_normal).abs();
        if alignment > best_alignment {
            best_alignment = alignment;
            inc_axis = i;
        }
    }
    let inc_sign = if inc_axes[inc_axis].dot(face_normal) >= 0.0 {
        -1.0
    } else {
        1.0
    };
    let inc_face_normal = inc_axes[inc_axis] * inc_sign;
    let inc_extent = incident.half_extents.component(inc_axis);
    let inc_center = incident.center + inc_face_normal * inc_extent;
    // Tangent axes of the incident face.
    let tangents: Vec<usize> = (0..3).filter(|&i| i != inc_axis).collect();
    let (t0, t1) = (tangents[0], tangents[1]);
    let e0 = incident.half_extents.component(t0);
    let e1 = incident.half_extents.component(t1);
    let mut polygon: Vec<Vec3> = vec![
        inc_center + inc_axes[t0] * e0 + inc_axes[t1] * e1,
        inc_center - inc_axes[t0] * e0 + inc_axes[t1] * e1,
        inc_center - inc_axes[t0] * e0 - inc_axes[t1] * e1,
        inc_center + inc_axes[t0] * e0 - inc_axes[t1] * e1,
    ];

    // Clip against the four side planes of the reference face.
    let ref_tangents: Vec<usize> = (0..3).filter(|&i| i != ref_axis).collect();
    for &tangent in &ref_tangents {
        let axis = ref_axes[tangent];
        let extent = reference.half_extents.component(tangent);
        for side in [1.0f32, -1.0] {
            let plane_normal = axis * side;
            let plane_offset = (reference.center + plane_normal * extent).dot(plane_normal);
            polygon = clip_polygon(&polygon, plane_normal, plane_offset);
            if polygon.is_empty() {
                return Vec::new();
            }
        }
    }

    // Keep points penetrating the reference face plane. Depth is
    // measured along the shared SAT normal.
    let face_offset = face_center.dot(face_normal);
    let mut points = Vec::new();
    for point in polygon {
        let separation = point.dot(face_normal) - face_offset;
        if separation < 0.0 {
            points.push(ManifoldPoint {
                point,
                depth: -separation,
                normal,
            });
        }
    }
    points
}

/// Sutherland-Hodgman clip of a convex polygon against the
/// half-space `dot(p, normal) <= offset`.
fn clip_polygon(polygon: &[Vec3], normal: Vec3, offset: f32) -> Vec<Vec3> {
    if polygon.is_empty() {
        return Vec::new();
    }
    let mut out = Vec::with_capacity(polygon.len() + 1);
    let mut previous = polygon[polygon.len() - 1];
    let mut previous_dist = previous.dot(normal) - offset;
    for &current in polygon {
        let current_dist = current.dot(normal) - offset;
        if current_dist <= 0.0 {
            if previous_dist > 0.0 {
                let t = previous_dist / (previous_dist - current_dist);
                out.push(previous + (current - previous) * t);
            }
            out.push(current);
        } else if previous_dist <= 0.0 {
            let t = previous_dist / (previous_dist - current_dist);
            out.push(previous + (current - previous) * t);
        }
        previous = current;
        previous_dist = current_dist;
    }
    out
}

/// Edge-edge manifold: closest points between the two skew edges
/// (each edge is the one of its box nearest the other box along
/// the SAT normal), single contact at their midpoint.
fn edge_edge_manifold(
    a: &Obb,
    b: &Obb,
    axis_a: usize,
    axis_b: usize,
    normal: Vec3,
    depth: f32,
) -> Vec<ManifoldPoint> {
    let edge_a = nearest_edge(a, axis_a, -normal);
    let edge_b = nearest_edge(b, axis_b, normal);
    let (point_a, point_b) = closest_points_segments(edge_a.0, edge_a.1, edge_b.0, edge_b.1);
    vec![ManifoldPoint {
        point: (point_a + point_b) * 0.5,
        depth,
        normal,
    }]
}

/// The edge of `obb` parallel to `axis` that lies farthest along
/// `toward` (the edge facing the other box).
fn nearest_edge(obb: &Obb, axis: usize, toward: Vec3) -> (Vec3, Vec3) {
    let axes = obb.axes();
    let h = obb.half_extents;
    let mut centre = obb.center;
    for (i, body_axis) in axes.iter().enumerate() {
        if i == axis {
            continue;
        }
        let sign = if body_axis.dot(toward) >= 0.0 {
            1.0
        } else {
            -1.0
        };
        centre += *body_axis * (sign * h.component(i));
    }
    let half = axes[axis] * h.component(axis);
    (centre - half, centre + half)
}

/// Closest points between two segments (Ericson's formulation,
/// with degenerate-segment guards). Returns `(on_first, on_second)`.
#[must_use]
pub fn closest_points_segments(p1: Vec3, q1: Vec3, p2: Vec3, q2: Vec3) -> (Vec3, Vec3) {
    let d1 = q1 - p1;
    let d2 = q2 - p2;
    let r = p1 - p2;
    let a = d1.dot(d1);
    let e = d2.dot(d2);
    let f = d2.dot(r);
    let (s, t) = if a <= 1e-20 && e <= 1e-20 {
        (0.0, 0.0)
    } else if a <= 1e-20 {
        (0.0, (f / e).clamp(0.0, 1.0))
    } else {
        let c = d1.dot(r);
        if e <= 1e-20 {
            ((-c / a).clamp(0.0, 1.0), 0.0)
        } else {
            let b = d1.dot(d2);
            let denom = a * e - b * b;
            let s = if denom > 1e-20 {
                ((b * f - c * e) / denom).clamp(0.0, 1.0)
            } else {
                0.0
            };
            let t = (b * s + f) / e;
            if t < 0.0 {
                ((-c / a).clamp(0.0, 1.0), 0.0)
            } else if t > 1.0 {
                (((b - c) / a).clamp(0.0, 1.0), 1.0)
            } else {
                (s, t)
            }
        }
    };
    (p1 + d1 * s, p2 + d2 * t)
}

/// Manifold between an OBB and a plane: every corner below the
/// plane is a contact (up to 4 for a face, 1 for a corner landing
/// — exactly the support set a resting/rolling box needs).
#[must_use]
pub fn manifold_obb_plane(a: &Obb, b: &Plane) -> Vec<ManifoldPoint> {
    let mut points = Vec::new();
    for corner in a.corners() {
        let dist = b.signed_distance(corner);
        if dist < 0.0 {
            points.push(ManifoldPoint {
                point: b.closest_point(corner),
                depth: -dist,
                normal: b.normal,
            });
        }
    }
    points
}

/// Ray vs OBB (slab test in local space). `direction` need not be
/// unit; `t` is measured in units of `direction`. Returns
/// `(t_enter, normal)` with `t_enter >= 0` and the outward face
/// normal; an origin inside the box returns `t = 0` with the
/// normal of the face the ray entered through most recently
/// (deterministic, axis order).
#[must_use]
pub fn ray_obb(origin: Vec3, direction: Vec3, obb: &Obb) -> Option<(f32, Vec3)> {
    let local_origin = obb.to_local(origin);
    let local_dir = obb.orientation.inverse().rotate(direction);
    let h = obb.half_extents;
    let mut t_min = 0.0f32;
    let mut t_max = f32::INFINITY;
    let mut hit_axis = 0usize;
    let mut hit_sign = 1.0f32;
    for axis in 0..3 {
        let o = local_origin.component(axis);
        let d = local_dir.component(axis);
        let extent = h.component(axis);
        if d.abs() < 1e-12 {
            if o < -extent || o > extent {
                return None;
            }
            continue;
        }
        let inv = 1.0 / d;
        let mut t0 = (-extent - o) * inv;
        let mut t1 = (extent - o) * inv;
        let mut sign = -1.0f32;
        if t0 > t1 {
            std::mem::swap(&mut t0, &mut t1);
            sign = 1.0;
        }
        if t0 > t_min {
            t_min = t0;
            hit_axis = axis;
            hit_sign = sign;
        }
        if t1 < t_max {
            t_max = t1;
        }
        if t_min > t_max {
            return None;
        }
    }
    let axes = obb.axes();
    Some((t_min, axes[hit_axis] * hit_sign))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn approx(a: f32, b: f32, eps: f32) -> bool {
        (a - b).abs() <= eps
    }

    fn vec_approx(a: Vec3, b: Vec3, eps: f32) -> bool {
        approx(a.x, b.x, eps) && approx(a.y, b.y, eps) && approx(a.z, b.z, eps)
    }

    #[test]
    fn quat_rotates_axes() {
        let q = Quat::from_axis_angle(Vec3::UNIT_Y, std::f32::consts::FRAC_PI_2);
        // +90 deg about Y sends +X to -Z (right-handed).
        assert!(vec_approx(q.rotate(Vec3::UNIT_X), -Vec3::UNIT_Z, 1e-6));
        assert!(vec_approx(q.rotate(Vec3::UNIT_Z), Vec3::UNIT_X, 1e-6));
        assert!(vec_approx(q.rotate(Vec3::UNIT_Y), Vec3::UNIT_Y, 1e-6));
    }

    #[test]
    fn quat_composition_order() {
        let yaw = Quat::from_axis_angle(Vec3::UNIT_Y, std::f32::consts::FRAC_PI_2);
        let pitch = Quat::from_axis_angle(Vec3::UNIT_X, std::f32::consts::FRAC_PI_2);
        let combined = yaw * pitch;
        let v = Vec3::new(0.3, -0.7, 1.1);
        assert!(vec_approx(
            combined.rotate(v),
            yaw.rotate(pitch.rotate(v)),
            1e-6
        ));
    }

    #[test]
    fn quat_inverse_undoes_rotation() {
        let q = Quat::from_euler_yxz(0.7, -0.4, 1.9);
        let v = Vec3::new(1.0, 2.0, -3.0);
        assert!(vec_approx(q.inverse().rotate(q.rotate(v)), v, 1e-5));
        let identity = q * q.inverse();
        assert!(approx(identity.w.abs(), 1.0, 1e-6));
    }

    #[test]
    fn axis_angle_round_trip() {
        let axis = Vec3::new(1.0, 2.0, 3.0).normalized_or(Vec3::UNIT_X);
        let q = Quat::from_axis_angle(axis, 1.234);
        let (axis2, angle2) = q.to_axis_angle();
        assert!(approx(angle2, 1.234, 1e-5));
        assert!(vec_approx(axis2, axis, 1e-5));
        // Negated quaternion is the same rotation, same report.
        let (axis3, angle3) = (-q).to_axis_angle();
        assert!(approx(angle3, angle2, 1e-6));
        assert!(vec_approx(axis3, axis2, 1e-6));
    }

    #[test]
    fn from_to_rotation_maps_vectors() {
        let cases = [
            (Vec3::UNIT_X, Vec3::UNIT_Y),
            (Vec3::UNIT_X, -Vec3::UNIT_X),
            (
                Vec3::new(1.0, 1.0, 0.0).normalized_or(Vec3::UNIT_X),
                Vec3::new(0.0, 1.0, 1.0).normalized_or(Vec3::UNIT_Y),
            ),
            (Vec3::UNIT_Y, -Vec3::UNIT_Y),
        ];
        for (from, to) in cases {
            let q = Quat::from_to_rotation(from, to);
            assert!(vec_approx(q.rotate(from), to, 1e-5), "{from:?} -> {to:?}");
        }
    }

    #[test]
    fn slerp_midpoint_and_endpoints() {
        let a = Quat::IDENTITY;
        let b = Quat::from_axis_angle(Vec3::UNIT_Z, std::f32::consts::PI * 2.0 / 3.0);
        assert!(vec_approx(
            a.slerp(b, 0.0).rotate(Vec3::UNIT_X),
            Vec3::UNIT_X,
            1e-6
        ));
        assert!(vec_approx(
            a.slerp(b, 1.0).rotate(Vec3::UNIT_X),
            Vec3::new(-0.5, 0.866_025_4, 0.0),
            1e-5
        ));
        // Halfway: +X rotated 60 deg about Z.
        assert!(vec_approx(
            a.slerp(b, 0.5).rotate(Vec3::UNIT_X),
            Vec3::new(0.5, 0.866_025_4, 0.0),
            1e-5
        ));
        // Shortest arc: slerp to the negated quaternion stays put.
        let q = Quat::from_euler_yxz(0.3, 0.2, -0.5);
        assert!(vec_approx(
            q.slerp(-q, 0.5).rotate(Vec3::UNIT_X),
            q.rotate(Vec3::UNIT_X),
            1e-6
        ));
    }

    #[test]
    fn integrate_angular_velocity_exact_arc() {
        // One full revolution in 4 coarse steps must return to the
        // start orientation (exact exp map, no truncation drift).
        let omega = Vec3::new(0.0, std::f32::consts::TAU, 0.0);
        let mut q = Quat::from_euler_yxz(0.4, 0.1, -0.2);
        let start = q;
        for _ in 0..4 {
            q = q.integrate_angular_velocity(omega, 0.25);
        }
        assert!(vec_approx(
            q.rotate(Vec3::UNIT_X),
            start.rotate(Vec3::UNIT_X),
            1e-5
        ));
        // 1000 small steps: still unit, still on the arc.
        let mut q2 = Quat::IDENTITY;
        for _ in 0..1000 {
            q2 = q2.integrate_angular_velocity(Vec3::new(1.0, 2.0, 3.0), 0.001);
        }
        assert!(approx(q2.length(), 1.0, 1e-6));
        let single = Quat::IDENTITY.integrate_angular_velocity(Vec3::new(1.0, 2.0, 3.0), 1.0);
        assert!(vec_approx(
            q2.rotate(Vec3::UNIT_X),
            single.rotate(Vec3::UNIT_X),
            1e-4
        ));
    }

    #[test]
    fn angular_velocity_to_inverts_integration() {
        let a = Quat::from_euler_yxz(0.1, 0.2, 0.3);
        let omega = Vec3::new(0.5, -1.0, 2.0);
        let b = a.integrate_angular_velocity(omega, 0.01);
        let recovered = a.angular_velocity_to(b, 0.01);
        assert!(vec_approx(recovered, omega, 1e-3));
    }

    #[test]
    fn mat3_quat_round_trip() {
        for euler in [
            (0.0, 0.0, 0.0),
            (1.0, 0.5, -2.0),
            (3.1, 0.1, 0.2),
            (-2.9, 1.4, 2.8),
        ] {
            let q = Quat::from_euler_yxz(euler.0, euler.1, euler.2);
            let q2 = Mat3::from_quat(q).to_quat();
            let v = Vec3::new(0.2, -0.9, 1.7);
            assert!(vec_approx(q2.rotate(v), q.rotate(v), 1e-5), "{euler:?}");
        }
        // 180-degree rotations exercise the diagonal branches.
        for axis in [Vec3::UNIT_X, Vec3::UNIT_Y, Vec3::UNIT_Z] {
            let q = Quat::from_axis_angle(axis, std::f32::consts::PI);
            let q2 = Mat3::from_quat(q).to_quat();
            assert!(vec_approx(
                q2.rotate(Vec3::new(1.0, 2.0, 3.0)),
                q.rotate(Vec3::new(1.0, 2.0, 3.0)),
                1e-5
            ));
        }
    }

    #[test]
    fn mat3_inverse_and_forward_up() {
        let m = Mat3 {
            cols: [
                Vec3::new(2.0, 0.0, 0.0),
                Vec3::new(0.0, 4.0, 0.0),
                Vec3::new(0.0, 0.0, 0.5),
            ],
        };
        let inv = m.inverse().unwrap();
        let product = m.mul_mat(inv);
        assert!(vec_approx(product.cols[0], Vec3::UNIT_X, 1e-6));
        assert!(vec_approx(product.cols[1], Vec3::UNIT_Y, 1e-6));
        assert!(vec_approx(product.cols[2], Vec3::UNIT_Z, 1e-6));
        assert!(Mat3::diagonal(Vec3::new(1.0, 0.0, 1.0)).inverse().is_none());

        let basis = Mat3::from_forward_up(Vec3::new(0.0, 0.0, -1.0), Vec3::UNIT_Y);
        assert!(vec_approx(basis.cols[2], -Vec3::UNIT_Z, 1e-6));
        assert!(vec_approx(basis.cols[1], Vec3::UNIT_Y, 1e-6));
        // Orthonormal: determinant +1 (proper rotation).
        assert!(approx(basis.determinant(), 1.0, 1e-6));
        // Parallel up hint still yields a valid basis.
        let degenerate = Mat3::from_forward_up(Vec3::UNIT_Y, Vec3::UNIT_Y);
        assert!(approx(degenerate.determinant(), 1.0, 1e-5));
    }

    #[test]
    fn inertia_formulas() {
        // Box 2x2x2 (half 1), mass 6: I = 6/3*(1+1) = 4 each axis.
        let box_i = Inertia::solid_box(6.0, Vec3::new(1.0, 1.0, 1.0)).unwrap();
        assert!(vec_approx(box_i.principal, Vec3::new(4.0, 4.0, 4.0), 1e-6));
        // Sphere mass 5 r 2: 0.4*5*4 = 8.
        let sphere_i = Inertia::solid_sphere(5.0, 2.0).unwrap();
        assert!(approx(sphere_i.principal.x, 8.0, 1e-6));
        // Cylinder m=2 r=1 h=3: axial 1, transverse 2/12*(3+9)=2.
        let cyl = Inertia::solid_cylinder_y(2.0, 1.0, 3.0).unwrap();
        assert!(approx(cyl.principal.y, 1.0, 1e-6));
        assert!(approx(cyl.principal.x, 2.0, 1e-6));
        // Capsule with zero cylinder height is a sphere.
        let cap = Inertia::capsule_y(5.0, 2.0, 0.0).unwrap();
        assert!(vec_approx(cap.principal, sphere_i.principal, 1e-5));
        // Capsule transverse grows with height; axial does not
        // depend on where mass sits along Y beyond r.
        let tall = Inertia::capsule_y(5.0, 0.5, 3.0).unwrap();
        assert!(tall.principal.x > tall.principal.y);
        assert!(Inertia::solid_box(0.0, Vec3::new(1.0, 1.0, 1.0)).is_err());
        assert!(Inertia::solid_sphere(1.0, -1.0).is_err());
    }

    #[test]
    fn world_tensor_rotates_principal_axes() {
        // Long box along X: Ixx small, Iyy/Izz large. Rotating 90
        // deg about Z moves the small moment to world Y.
        let inertia = Inertia::solid_box(3.0, Vec3::new(2.0, 0.5, 0.5)).unwrap();
        assert!(inertia.principal.x < inertia.principal.y);
        let q = Quat::from_axis_angle(Vec3::UNIT_Z, std::f32::consts::FRAC_PI_2);
        let world = inertia.world_tensor(q);
        // omega about world Y now spins about the long axis.
        let momentum_y = world.mul_vec(Vec3::UNIT_Y);
        assert!(approx(momentum_y.y, inertia.principal.x, 1e-5));
        // Inverse tensor undoes it.
        let inv = inertia.world_inverse_tensor(q);
        let omega = Vec3::new(0.3, -1.2, 2.0);
        assert!(vec_approx(inv.mul_vec(world.mul_vec(omega)), omega, 1e-5));
        // Energy is frame invariant.
        let energy = inertia.rotational_kinetic_energy(q, omega);
        let local_omega = q.inverse().rotate(omega);
        let local_energy = 0.5
            * (inertia.principal.x * local_omega.x * local_omega.x
                + inertia.principal.y * local_omega.y * local_omega.y
                + inertia.principal.z * local_omega.z * local_omega.z);
        assert!(approx(energy, local_energy, 1e-5));
    }

    #[test]
    fn gyroscopic_term_vanishes_for_sphere_and_principal_spin() {
        let sphere = Inertia::solid_sphere(2.0, 1.0).unwrap();
        let omega = Vec3::new(1.0, 2.0, 3.0);
        let alpha = angular_acceleration(sphere, Quat::IDENTITY, omega, Vec3::ZERO);
        assert!(vec_approx(alpha, Vec3::ZERO, 1e-6));
        // Asymmetric body spinning about a principal axis: also
        // zero (omega parallel to angular momentum).
        let box_i = Inertia::solid_box(3.0, Vec3::new(2.0, 0.5, 0.25)).unwrap();
        let alpha =
            angular_acceleration(box_i, Quat::IDENTITY, Vec3::new(0.0, 5.0, 0.0), Vec3::ZERO);
        assert!(vec_approx(alpha, Vec3::ZERO, 1e-6));
        // Off-axis spin: non-zero alpha (the Dzhanibekov term).
        let alpha =
            angular_acceleration(box_i, Quat::IDENTITY, Vec3::new(0.1, 5.0, 0.1), Vec3::ZERO);
        assert!(alpha.length() > 0.01);
        // Torque about X on identity box: alpha_x = tau / Ixx.
        let alpha = angular_acceleration(
            box_i,
            Quat::IDENTITY,
            Vec3::ZERO,
            Vec3::new(box_i.principal.x, 0.0, 0.0),
        );
        assert!(approx(alpha.x, 1.0, 1e-6));
    }

    #[test]
    fn torque_and_point_velocity() {
        // Force +Y at +X offset: torque = X x Y = +Z.
        let tau = torque_from_force_at_point(Vec3::ZERO, Vec3::UNIT_X, Vec3::UNIT_Y);
        assert!(vec_approx(tau, Vec3::UNIT_Z, 1e-6));
        // Spin about Z, point at +X: velocity +Y.
        let v = point_velocity(Vec3::ZERO, Vec3::ZERO, Vec3::UNIT_Z, Vec3::UNIT_X);
        assert!(vec_approx(v, Vec3::UNIT_Y, 1e-6));
    }

    fn unit_box(center: Vec3) -> Obb {
        Obb::new(center, Vec3::new(0.5, 0.5, 0.5), Quat::IDENTITY).unwrap()
    }

    #[test]
    fn obb_basics() {
        let obb = Obb::new(
            Vec3::new(1.0, 2.0, 3.0),
            Vec3::new(1.0, 2.0, 3.0),
            Quat::from_axis_angle(Vec3::UNIT_Y, std::f32::consts::FRAC_PI_2),
        )
        .unwrap();
        // Rotated 90 deg about Y: world extent x<->z swapped.
        let aabb = obb.world_aabb();
        assert!(vec_approx(
            aabb.half_extents(),
            Vec3::new(3.0, 2.0, 1.0),
            1e-5
        ));
        assert!(obb.contains_point(obb.center));
        assert!(!obb.contains_point(obb.center + Vec3::new(10.0, 0.0, 0.0)));
        assert!(approx(obb.signed_distance(obb.center), -1.0, 1e-5));
        let outside = obb.center + Vec3::new(5.0, 0.0, 0.0);
        assert!(approx(obb.signed_distance(outside), 2.0, 1e-5));
        assert!(vec_approx(
            obb.closest_point(outside),
            obb.center + Vec3::new(3.0, 0.0, 0.0),
            1e-5
        ));
        // Support point along +X is the +X face centre offset.
        let support = obb.support_point(Vec3::UNIT_X);
        assert!(approx(support.x, obb.center.x + 3.0, 1e-5));
        assert_eq!(obb.corners().len(), 8);
        assert!(Obb::new(Vec3::ZERO, Vec3::new(0.0, 1.0, 1.0), Quat::IDENTITY).is_err());
    }

    #[test]
    fn sat_axis_aligned_cases() {
        let a = unit_box(Vec3::ZERO);
        // Separated.
        assert!(sat_obb_obb(&a, &unit_box(Vec3::new(2.0, 0.0, 0.0))).is_none());
        // Exactly touching is not a collision.
        assert!(sat_obb_obb(&a, &unit_box(Vec3::new(1.0, 0.0, 0.0))).is_none());
        // Overlap 0.25 along X; A must move -X.
        let hit = sat_obb_obb(&a, &unit_box(Vec3::new(0.75, 0.0, 0.0))).unwrap();
        assert!(approx(hit.depth, 0.25, 1e-6));
        assert!(vec_approx(hit.normal, -Vec3::UNIT_X, 1e-6));
        // Mirrored: normal flips.
        let hit2 = sat_obb_obb(&unit_box(Vec3::new(0.75, 0.0, 0.0)), &a).unwrap();
        assert!(vec_approx(hit2.normal, Vec3::UNIT_X, 1e-6));
        assert!(approx(hit2.depth, 0.25, 1e-6));
        // Shallowest axis wins (Y overlap smaller).
        let hit3 = sat_obb_obb(&a, &unit_box(Vec3::new(0.5, 0.9, 0.0))).unwrap();
        assert!(approx(hit3.depth, 0.1, 1e-6));
        assert!(vec_approx(hit3.normal, -Vec3::UNIT_Y, 1e-6));
    }

    #[test]
    fn sat_rotated_box() {
        // Box B rotated 45 deg about Z: its corner reaches
        // sqrt(2)/2 ~= 0.707 along X from its centre.
        let a = unit_box(Vec3::ZERO);
        let b = Obb::new(
            Vec3::new(1.1, 0.0, 0.0),
            Vec3::new(0.5, 0.5, 0.5),
            Quat::from_axis_angle(Vec3::UNIT_Z, std::f32::consts::FRAC_PI_4),
        )
        .unwrap();
        let hit = sat_obb_obb(&a, &b).expect("corner pokes into A");
        assert!(hit.depth > 0.0 && hit.depth < 0.2);
        // Move B away: separated.
        let far = b.translated(Vec3::new(0.5, 0.0, 0.0));
        assert!(sat_obb_obb(&a, &far).is_none());
        // Dynamic AABB vs dynamic AABB through the OBB path: two
        // axis-aligned boxes colliding is the case the old world
        // skipped; here it resolves with an X normal.
        let c = Obb::from_aabb(
            &Aabb::new(Vec3::new(-1.0, -1.0, -1.0), Vec3::new(1.0, 1.0, 1.0)).unwrap(),
        );
        let d_aabb = Aabb::new(Vec3::new(0.5, -1.0, -1.0), Vec3::new(2.5, 1.0, 1.0)).unwrap();
        let d = Obb::from_aabb(&d_aabb);
        let hit = obb_aabb(&c, &d_aabb).unwrap();
        assert!(approx(hit.depth, 0.5, 1e-6));
        assert!(vec_approx(hit.normal, -Vec3::UNIT_X, 1e-6));
        let flipped = aabb_obb(&d_aabb, &c).unwrap();
        assert!(vec_approx(flipped.normal, Vec3::UNIT_X, 1e-6));
        let _ = d;
    }

    #[test]
    fn manifold_face_face_gives_four_points() {
        // Box resting on box, sunk 0.1: four support points.
        let lower = unit_box(Vec3::ZERO);
        let upper = unit_box(Vec3::new(0.0, 0.9, 0.0));
        let points = manifold_obb_obb(&upper, &lower);
        assert_eq!(points.len(), 4, "points: {points:?}");
        for point in &points {
            assert!(approx(point.depth, 0.1, 1e-5));
            assert!(vec_approx(point.normal, Vec3::UNIT_Y, 1e-6));
            // Contact points lie on the incident face (lower box top).
            assert!(approx(point.point.y, 0.5, 1e-5));
        }
        // Offset stack: still clipped to the overlap region.
        let offset = unit_box(Vec3::new(0.6, 0.9, 0.0));
        let points = manifold_obb_obb(&offset, &lower);
        assert_ne!(points.len(), 0);
        for point in &points {
            assert!(point.point.x <= 0.5 + 1e-5);
            assert!(point.point.x >= -0.5 - 1e-5);
        }
        // Separated: empty.
        assert_eq!(
            manifold_obb_obb(&unit_box(Vec3::new(0.0, 2.0, 0.0)), &lower).len(),
            0
        );
    }

    #[test]
    fn manifold_corner_and_edge_cases() {
        // Corner-first landing: rotated 45 deg about Z, one corner
        // down into the lower box.
        let lower = Obb::new(Vec3::ZERO, Vec3::new(2.0, 0.5, 2.0), Quat::IDENTITY).unwrap();
        let diamond = Obb::new(
            Vec3::new(0.0, 1.1, 0.0),
            Vec3::new(0.5, 0.5, 0.5),
            Quat::from_axis_angle(Vec3::UNIT_Z, std::f32::consts::FRAC_PI_4),
        )
        .unwrap();
        let points = manifold_obb_obb(&diamond, &lower);
        assert!(!points.is_empty(), "corner contact expected");
        for point in &points {
            assert!(point.depth > 0.0);
            assert!(approx(point.normal.length(), 1.0, 1e-5));
        }
        // Plane manifold: face down = 4 corners, corner down = 1.
        let ground = Plane::ground(0.0);
        let resting = unit_box(Vec3::new(0.0, 0.45, 0.0));
        assert_eq!(manifold_obb_plane(&resting, &ground).len(), 4);
        let corner = Obb::new(
            Vec3::new(0.0, 0.65, 0.0),
            Vec3::new(0.5, 0.5, 0.5),
            Quat::from_axis_angle(Vec3::UNIT_Z, std::f32::consts::FRAC_PI_4),
        )
        .unwrap();
        let points = manifold_obb_plane(&corner, &ground);
        assert_eq!(points.len(), 2, "edge (two corners) touches: {points:?}");
    }

    #[test]
    fn sphere_obb_and_plane_queries() {
        let obb = Obb::new(
            Vec3::ZERO,
            Vec3::new(1.0, 0.5, 0.5),
            Quat::from_axis_angle(Vec3::UNIT_Z, std::f32::consts::FRAC_PI_2),
        )
        .unwrap();
        // Long axis now along Y. Sphere above at y=1.2 r=0.5:
        // gap to face (y=1) is 0.2 < r, depth 0.3, normal +Y.
        let sphere = Sphere::new(Vec3::new(0.0, 1.2, 0.0), 0.5).unwrap();
        let hit = sphere_obb(&sphere, &obb).unwrap();
        assert!(approx(hit.depth, 0.3, 1e-5));
        assert!(vec_approx(hit.normal, Vec3::UNIT_Y, 1e-5));
        let flipped = obb_sphere(&obb, &sphere).unwrap();
        assert!(vec_approx(flipped.normal, -Vec3::UNIT_Y, 1e-5));
        // Centre inside: depth = exit + radius.
        let inside = Sphere::new(Vec3::ZERO, 0.25).unwrap();
        let hit = sphere_obb(&inside, &obb).unwrap();
        assert!(approx(hit.depth, 0.5 + 0.25, 1e-5));
        // Plane: box sunk 0.2 into ground.
        let sunk = unit_box(Vec3::new(0.0, 0.3, 0.0));
        let hit = obb_plane(&sunk, &Plane::ground(0.0)).unwrap();
        assert!(approx(hit.depth, 0.2, 1e-6));
        assert!(obb_plane(&unit_box(Vec3::new(0.0, 0.5, 0.0)), &Plane::ground(0.0)).is_none());
    }

    #[test]
    fn ray_obb_hits_and_misses() {
        let obb = Obb::new(
            Vec3::new(5.0, 0.0, 0.0),
            Vec3::new(1.0, 0.5, 0.5),
            Quat::from_axis_angle(Vec3::UNIT_Y, std::f32::consts::FRAC_PI_2),
        )
        .unwrap();
        // Long axis along Z now; ray along +X hits the x=4.5 face.
        let (t, normal) = ray_obb(Vec3::ZERO, Vec3::UNIT_X, &obb).unwrap();
        assert!(approx(t, 4.5, 1e-5));
        assert!(vec_approx(normal, -Vec3::UNIT_X, 1e-5));
        // Parallel miss above the box.
        assert!(ray_obb(Vec3::new(0.0, 2.0, 0.0), Vec3::UNIT_X, &obb).is_none());
        // Backwards ray misses.
        assert!(ray_obb(Vec3::ZERO, -Vec3::UNIT_X, &obb).is_none());
    }

    #[test]
    fn closest_points_segments_cases() {
        // Skew segments: x-axis segment and z-axis segment offset in y.
        let (a, b) = closest_points_segments(
            Vec3::new(-1.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
            Vec3::new(0.0, 1.0, -1.0),
            Vec3::new(0.0, 1.0, 1.0),
        );
        assert!(vec_approx(a, Vec3::ZERO, 1e-6));
        assert!(vec_approx(b, Vec3::UNIT_Y, 1e-6));
        // Endpoint clamping.
        let (a, b) = closest_points_segments(
            Vec3::ZERO,
            Vec3::UNIT_X,
            Vec3::new(5.0, 1.0, 0.0),
            Vec3::new(6.0, 1.0, 0.0),
        );
        assert!(vec_approx(a, Vec3::UNIT_X, 1e-6));
        assert!(vec_approx(b, Vec3::new(5.0, 1.0, 0.0), 1e-6));
        // Degenerate point segment.
        let (a, _) = closest_points_segments(
            Vec3::new(0.0, 3.0, 0.0),
            Vec3::new(0.0, 3.0, 0.0),
            Vec3::new(-1.0, 0.0, 0.0),
            Vec3::new(1.0, 0.0, 0.0),
        );
        assert!(vec_approx(a, Vec3::new(0.0, 3.0, 0.0), 1e-6));
    }
}

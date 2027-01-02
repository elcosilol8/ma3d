//! Distance / spring / ball joints between bodies (or a body and a
//! fixed world anchor).
//!
//! The world model has no rotation, so joints act on body centres:
//!
//! - [`JointKind::Distance`]: rigid positional constraint keeping the
//!   centre distance at `rest_length`, optionally rope-only
//!   (`max_only`: only pulls when stretched past the rest length,
//!   never pushes). Solved inside the same iteration loop as contact
//!   resolution, split by inverse mass, in joint creation order —
//!   deterministic like everything else in the step.
//! - [`JointKind::Spring`]: Hooke force with axial damping, applied
//!   as a force before integration. Soft, energy behaviour is the
//!   caller's tuning responsibility (`stiffness`, `damping`).
//! - [`JointKind::Ball`]: distance constraint with rest length 0
//!   (centres coincide). Useful as a pin between two bodies.
//!
//! A joint endpoint is either a body id or, for `body_b == None`, a
//! fixed world anchor point. Joints referencing removed bodies are
//! skipped (and can be pruned with
//! `PhysicsWorld::prune_dead_joints`); they never panic the step.

use super::{PhysicsError, PhysicsResult, Vec3};

/// What a joint enforces between its two endpoints.
#[derive(Debug, Clone, Copy, PartialEq)]
pub enum JointKind {
    /// Rigid distance constraint.
    Distance {
        rest_length: f32,
        /// Rope behaviour: only constrain when stretched.
        max_only: bool,
    },
    /// Hooke spring with axial damping (force, not positional).
    Spring {
        rest_length: f32,
        /// Spring constant, newtons per metre of stretch.
        stiffness: f32,
        /// Axial damping, newtons per (m/s) of separation speed.
        damping: f32,
    },
    /// Centres pinned together (distance 0).
    Ball,
}

impl JointKind {
    #[must_use]
    pub fn rest_length(&self) -> f32 {
        match self {
            Self::Distance { rest_length, .. } | Self::Spring { rest_length, .. } => *rest_length,
            Self::Ball => 0.0,
        }
    }

    fn validate(&self) -> PhysicsResult<()> {
        match self {
            Self::Distance { rest_length, .. } => {
                if !rest_length.is_finite() || *rest_length < 0.0 {
                    return Err(PhysicsError("joint restLength must be >= 0"));
                }
            }
            Self::Spring {
                rest_length,
                stiffness,
                damping,
            } => {
                if !rest_length.is_finite() || *rest_length < 0.0 {
                    return Err(PhysicsError("joint restLength must be >= 0"));
                }
                if !stiffness.is_finite() || *stiffness < 0.0 {
                    return Err(PhysicsError("spring stiffness must be >= 0"));
                }
                if !damping.is_finite() || *damping < 0.0 {
                    return Err(PhysicsError("spring damping must be >= 0"));
                }
            }
            Self::Ball => {}
        }
        Ok(())
    }
}

/// One joint. `id` is assigned in creation order and never reused;
/// removal tombstones it (`enabled == false` plus `is_removed`).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Joint {
    pub id: i32,
    pub kind: JointKind,
    pub body_a: i32,
    /// `None` anchors the joint to `anchor` in world space.
    pub body_b: Option<i32>,
    /// World anchor, used only when `body_b` is `None`.
    pub anchor: Vec3,
    pub enabled: bool,
    pub is_removed: bool,
    /// Largest positional correction applied in the last step
    /// (distance/ball) or force magnitude (spring); diagnostics and
    /// break-force checks read this.
    pub last_load: f32,
}

impl Joint {
    pub fn new(
        id: i32,
        kind: JointKind,
        body_a: i32,
        body_b: Option<i32>,
        anchor: Vec3,
    ) -> PhysicsResult<Self> {
        kind.validate()?;
        if body_a < 0 {
            return Err(PhysicsError("joint bodyA must be >= 0"));
        }
        if let Some(b) = body_b {
            if b < 0 {
                return Err(PhysicsError("joint bodyB must be >= 0"));
            }
            if b == body_a {
                return Err(PhysicsError("joint cannot connect a body to itself"));
            }
        } else if !anchor.is_finite() {
            return Err(PhysicsError("joint anchor must be finite"));
        }
        Ok(Self {
            id,
            kind,
            body_a,
            body_b,
            anchor,
            enabled: true,
            is_removed: false,
            last_load: 0.0,
        })
    }

    /// Current centre distance given endpoint positions.
    #[must_use]
    pub fn current_length(&self, pos_a: Vec3, pos_b: Vec3) -> f32 {
        (pos_a - pos_b).length()
    }

    /// Signed stretch: positive when pulled past rest length.
    #[must_use]
    pub fn stretch(&self, pos_a: Vec3, pos_b: Vec3) -> f32 {
        self.current_length(pos_a, pos_b) - self.kind.rest_length()
    }
}

/// Positional distance correction for one solver iteration.
///
/// Returns `(correction_a, correction_b, error)` where the corrections
/// are added to the endpoint positions. Inverse masses of 0 (infinite
/// mass, sleeping-as-static, world anchor) take no share. When both
/// endpoints coincide the separation direction falls back to +Y,
/// matching the sphere-sphere fallback normal.
#[must_use]
pub fn distance_correction(
    pos_a: Vec3,
    pos_b: Vec3,
    inv_mass_a: f32,
    inv_mass_b: f32,
    rest_length: f32,
    max_only: bool,
) -> (Vec3, Vec3, f32) {
    let delta = pos_a - pos_b;
    let dist = delta.length();
    let error = dist - rest_length;
    if error == 0.0 || (max_only && error < 0.0) {
        return (Vec3::ZERO, Vec3::ZERO, error);
    }
    let total_inverse = inv_mass_a + inv_mass_b;
    if total_inverse == 0.0 {
        return (Vec3::ZERO, Vec3::ZERO, error);
    }
    let direction = delta.normalized_or(Vec3::UP);
    let share_a = error * inv_mass_a / total_inverse;
    let share_b = error * inv_mass_b / total_inverse;
    (-direction * share_a, direction * share_b, error)
}

/// Spring force on endpoint A (endpoint B gets the opposite).
/// Hooke term pulls A toward B when stretched; damping opposes the
/// axial separation speed.
#[must_use]
pub fn spring_force(
    pos_a: Vec3,
    pos_b: Vec3,
    vel_a: Vec3,
    vel_b: Vec3,
    rest_length: f32,
    stiffness: f32,
    damping: f32,
) -> Vec3 {
    let delta = pos_b - pos_a;
    let dist = delta.length();
    if dist <= 1e-9 {
        return Vec3::ZERO;
    }
    let direction = delta / dist;
    let stretch = dist - rest_length;
    let separation_speed = (vel_b - vel_a).dot(direction);
    direction * (stiffness * stretch + damping * separation_speed)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn distance_correction_splits_by_inverse_mass() {
        // A at x=3, B at origin, rest 1: error 2, equal masses move 1 each.
        let (ca, cb, error) =
            distance_correction(Vec3::new(3.0, 0.0, 0.0), Vec3::ZERO, 1.0, 1.0, 1.0, false);
        assert_eq!(error, 2.0);
        assert_eq!(ca, Vec3::new(-1.0, 0.0, 0.0));
        assert_eq!(cb, Vec3::new(1.0, 0.0, 0.0));
        // B immovable: A takes the whole correction.
        let (ca, cb, _) =
            distance_correction(Vec3::new(3.0, 0.0, 0.0), Vec3::ZERO, 1.0, 0.0, 1.0, false);
        assert_eq!(ca, Vec3::new(-2.0, 0.0, 0.0));
        assert_eq!(cb, Vec3::ZERO);
        // Compressed rigid joint pushes apart.
        let (ca, _, error) =
            distance_correction(Vec3::new(0.5, 0.0, 0.0), Vec3::ZERO, 1.0, 0.0, 2.0, false);
        assert_eq!(error, -1.5);
        assert_eq!(ca, Vec3::new(1.5, 0.0, 0.0));
        // Rope ignores compression.
        let (ca, cb, _) =
            distance_correction(Vec3::new(0.5, 0.0, 0.0), Vec3::ZERO, 1.0, 1.0, 2.0, true);
        assert_eq!(ca, Vec3::ZERO);
        assert_eq!(cb, Vec3::ZERO);
    }

    #[test]
    fn spring_force_direction_and_damping() {
        // Stretched by 1m, k=10: A pulled toward B (+x) with 10N.
        let f = spring_force(
            Vec3::ZERO,
            Vec3::new(2.0, 0.0, 0.0),
            Vec3::ZERO,
            Vec3::ZERO,
            1.0,
            10.0,
            0.0,
        );
        assert_eq!(f, Vec3::new(10.0, 0.0, 0.0));
        // Separating at 1 m/s with damping 2 adds 2N of pull.
        let f = spring_force(
            Vec3::ZERO,
            Vec3::new(2.0, 0.0, 0.0),
            Vec3::ZERO,
            Vec3::new(1.0, 0.0, 0.0),
            1.0,
            10.0,
            2.0,
        );
        assert_eq!(f, Vec3::new(12.0, 0.0, 0.0));
        // Coincident endpoints: no direction, no force.
        assert_eq!(
            spring_force(
                Vec3::ZERO,
                Vec3::ZERO,
                Vec3::ZERO,
                Vec3::ZERO,
                1.0,
                10.0,
                1.0
            ),
            Vec3::ZERO
        );
    }

    #[test]
    fn joint_validation() {
        assert!(Joint::new(
            0,
            JointKind::Distance {
                rest_length: -1.0,
                max_only: false
            },
            0,
            Some(1),
            Vec3::ZERO
        )
        .is_err());
        assert!(Joint::new(0, JointKind::Ball, 1, Some(1), Vec3::ZERO).is_err());
        assert!(Joint::new(
            0,
            JointKind::Spring {
                rest_length: 1.0,
                stiffness: -5.0,
                damping: 0.0
            },
            0,
            None,
            Vec3::ZERO
        )
        .is_err());
        let ok = Joint::new(0, JointKind::Ball, 0, None, Vec3::new(1.0, 2.0, 3.0)).unwrap();
        assert_eq!(ok.kind.rest_length(), 0.0);
        assert!((ok.current_length(Vec3::ZERO, Vec3::new(3.0, 4.0, 0.0)) - 5.0).abs() < 1e-6);
    }
}

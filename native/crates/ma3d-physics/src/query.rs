//! Spatial queries: rays, swept spheres (continuous collision
//! time-of-impact) and overlap tests against shapes and the world.
//!
//! These are the queries gameplay code needs every frame (hitscan,
//! ground probes, trigger volumes, fast-projectile CCD). All of them
//! are pure functions of the current body/static state — they never
//! mutate the world — and results are ordered deterministically
//! (closest first, ties by body id / static index).

use super::world::{BodyShapeKind, PhysicsWorld, StaticCollider};
use super::{Aabb, PhysicsError, PhysicsResult, Plane, Sphere, Vec3};

/// A ray with unit direction. `max_distance` bounds every query.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Ray {
    pub origin: Vec3,
    pub direction: Vec3,
    pub max_distance: f32,
}

impl Ray {
    pub fn new(origin: Vec3, direction: Vec3, max_distance: f32) -> PhysicsResult<Self> {
        if !origin.is_finite() || !direction.is_finite() {
            return Err(PhysicsError("ray origin/direction must be finite"));
        }
        if direction.length_squared() <= 1e-12 {
            return Err(PhysicsError("ray direction must be non-zero"));
        }
        if !max_distance.is_finite() || max_distance <= 0.0 {
            return Err(PhysicsError("ray maxDistance must be positive and finite"));
        }
        Ok(Self {
            origin,
            direction: direction.normalized_or(Vec3::UNIT_Z),
            max_distance,
        })
    }

    #[must_use]
    pub fn point_at(&self, distance: f32) -> Vec3 {
        self.origin + self.direction * distance
    }
}

/// One ray/sweep hit. `body_id` is -1 for static colliders, in which
/// case `static_index` identifies the collider (and vice versa).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct RayHit {
    pub distance: f32,
    pub point: Vec3,
    pub normal: Vec3,
    pub body_id: i32,
    pub static_index: i32,
}

impl RayHit {
    #[must_use]
    pub fn is_static(&self) -> bool {
        self.body_id < 0
    }
}

/// Ray vs sphere: smallest non-negative distance, or `None`.
/// A ray starting inside the sphere reports distance 0 with the
/// normal opposing the ray direction.
#[must_use]
pub fn ray_sphere(ray: &Ray, sphere: &Sphere) -> Option<(f32, Vec3)> {
    let oc = ray.origin - sphere.center;
    let b = oc.dot(ray.direction);
    let c = oc.length_squared() - sphere.radius * sphere.radius;
    if c <= 0.0 {
        return Some((0.0, -ray.direction));
    }
    let discriminant = b * b - c;
    if discriminant < 0.0 {
        return None;
    }
    let distance = -b - discriminant.sqrt();
    if distance < 0.0 || distance > ray.max_distance {
        return None;
    }
    let point = ray.point_at(distance);
    let normal = (point - sphere.center).normalized_or(-ray.direction);
    Some((distance, normal))
}

/// Ray vs AABB (slab method). Starting inside reports distance 0.
#[must_use]
pub fn ray_aabb(ray: &Ray, aabb: &Aabb) -> Option<(f32, Vec3)> {
    let mut t_min = 0.0f32;
    let mut t_max = ray.max_distance;
    let mut normal = -ray.direction;
    let origin = [ray.origin.x, ray.origin.y, ray.origin.z];
    let direction = [ray.direction.x, ray.direction.y, ray.direction.z];
    let mins = [aabb.min.x, aabb.min.y, aabb.min.z];
    let maxs = [aabb.max.x, aabb.max.y, aabb.max.z];
    for axis in 0..3 {
        if direction[axis].abs() <= 1e-12 {
            if origin[axis] < mins[axis] || origin[axis] > maxs[axis] {
                return None;
            }
            continue;
        }
        let inv = 1.0 / direction[axis];
        let mut t0 = (mins[axis] - origin[axis]) * inv;
        let mut t1 = (maxs[axis] - origin[axis]) * inv;
        let mut sign = -1.0f32;
        if t0 > t1 {
            std::mem::swap(&mut t0, &mut t1);
            sign = 1.0;
        }
        if t0 > t_min {
            t_min = t0;
            normal = axis_normal(axis, sign);
        }
        t_max = t_max.min(t1);
        if t_min > t_max {
            return None;
        }
    }
    Some((t_min, normal))
}

fn axis_normal(axis: usize, sign: f32) -> Vec3 {
    match axis {
        0 => Vec3::new(sign, 0.0, 0.0),
        1 => Vec3::new(0.0, sign, 0.0),
        _ => Vec3::new(0.0, 0.0, sign),
    }
}

/// Ray vs infinite plane. Only front-facing hits (ray travelling
/// against the plane normal) count; a ray below the plane moving
/// away is not a hit, matching the solid-side convention.
#[must_use]
pub fn ray_plane(ray: &Ray, plane: &Plane) -> Option<(f32, Vec3)> {
    let denominator = ray.direction.dot(plane.normal);
    if denominator >= -1e-12 {
        return None;
    }
    let distance = (plane.distance - ray.origin.dot(plane.normal)) / denominator;
    if distance < 0.0 || distance > ray.max_distance {
        return None;
    }
    Some((distance, plane.normal))
}

/// Swept sphere vs plane: time (as distance along `direction`,
/// unit) at which the sphere first touches the plane.
#[must_use]
pub fn sweep_sphere_plane(
    center: Vec3,
    radius: f32,
    direction: Vec3,
    max_distance: f32,
    plane: &Plane,
) -> Option<(f32, Vec3)> {
    // Reduce to a ray against the plane offset by the radius.
    let offset_plane = Plane {
        normal: plane.normal,
        distance: plane.distance + radius,
    };
    let ray = Ray {
        origin: center,
        direction,
        max_distance,
    };
    ray_plane(&ray, &offset_plane)
}

/// Swept sphere vs static sphere (Minkowski sum: ray vs grown sphere).
#[must_use]
pub fn sweep_sphere_sphere(
    center: Vec3,
    radius: f32,
    direction: Vec3,
    max_distance: f32,
    target: &Sphere,
) -> Option<(f32, Vec3)> {
    let grown = Sphere {
        center: target.center,
        radius: target.radius + radius,
    };
    let ray = Ray {
        origin: center,
        direction,
        max_distance,
    };
    ray_sphere(&ray, &grown)
}

/// Swept sphere vs AABB: ray against the box grown by `radius`.
/// The grown box has sharp corners where the true Minkowski sum is
/// rounded, so corner hits can be slightly early — conservative for
/// CCD (never tunnels, may stop a hair early at corners).
#[must_use]
pub fn sweep_sphere_aabb(
    center: Vec3,
    radius: f32,
    direction: Vec3,
    max_distance: f32,
    aabb: &Aabb,
) -> Option<(f32, Vec3)> {
    let grown = Aabb::from_min_max_unchecked(
        aabb.min - Vec3::new(radius, radius, radius),
        aabb.max + Vec3::new(radius, radius, radius),
    );
    let ray = Ray {
        origin: center,
        direction,
        max_distance,
    };
    ray_aabb(&ray, &grown)
}

impl PhysicsWorld {
    /// Closest hit against dynamic bodies (filtered by
    /// `layer_mask`: a body is tested when
    /// `body.collision_layer & layer_mask != 0`) and, when
    /// `include_statics`, static colliders. Ties resolve to the
    /// lower body id, statics after bodies at equal distance.
    #[must_use]
    pub fn raycast(&self, ray: &Ray, layer_mask: i32, include_statics: bool) -> Option<RayHit> {
        self.raycast_all(ray, layer_mask, include_statics)
            .into_iter()
            .next()
    }

    /// Every hit along the ray, closest first.
    #[must_use]
    pub fn raycast_all(&self, ray: &Ray, layer_mask: i32, include_statics: bool) -> Vec<RayHit> {
        let mut hits = Vec::new();
        for body in self.bodies() {
            if body.collision_layer & layer_mask == 0 {
                continue;
            }
            let hit = match body.shape_kind {
                BodyShapeKind::Sphere => ray_sphere(ray, &body.sphere()),
                BodyShapeKind::Aabb => ray_aabb(ray, &body.aabb()),
            };
            if let Some((distance, normal)) = hit {
                hits.push(RayHit {
                    distance,
                    point: ray.point_at(distance),
                    normal,
                    body_id: body.id,
                    static_index: -1,
                });
            }
        }
        if include_statics {
            for (index, statik) in self.static_colliders().iter().enumerate() {
                let hit = match statik {
                    StaticCollider::Plane { plane, .. } => ray_plane(ray, plane),
                    StaticCollider::Box { aabb, .. } => ray_aabb(ray, aabb),
                };
                if let Some((distance, normal)) = hit {
                    hits.push(RayHit {
                        distance,
                        point: ray.point_at(distance),
                        normal,
                        body_id: -1,
                        static_index: index as i32,
                    });
                }
            }
        }
        hits.sort_by(|a, b| {
            a.distance
                .partial_cmp(&b.distance)
                .unwrap_or(std::cmp::Ordering::Equal)
                .then(a.body_id.cmp(&b.body_id))
                .then(a.static_index.cmp(&b.static_index))
        });
        hits
    }

    /// Swept-sphere cast (projectile CCD): closest time-of-impact
    /// against bodies and optionally statics, as a [`RayHit`] whose
    /// `distance` is how far the sphere centre travels before touch.
    #[must_use]
    pub fn sphere_cast(
        &self,
        center: Vec3,
        radius: f32,
        direction: Vec3,
        max_distance: f32,
        layer_mask: i32,
        include_statics: bool,
    ) -> Option<RayHit> {
        if !center.is_finite() || !direction.is_finite() || radius <= 0.0 {
            return None;
        }
        let dir = direction.normalized_or(Vec3::UNIT_Z);
        let mut best: Option<RayHit> = None;
        let mut consider = |distance: f32, normal: Vec3, body_id: i32, static_index: i32| {
            let better = match &best {
                None => true,
                Some(current) => distance < current.distance,
            };
            if better {
                best = Some(RayHit {
                    distance,
                    point: center + dir * distance,
                    normal,
                    body_id,
                    static_index,
                });
            }
        };
        for body in self.bodies() {
            if body.collision_layer & layer_mask == 0 {
                continue;
            }
            let hit = match body.shape_kind {
                BodyShapeKind::Sphere => {
                    sweep_sphere_sphere(center, radius, dir, max_distance, &body.sphere())
                }
                BodyShapeKind::Aabb => {
                    sweep_sphere_aabb(center, radius, dir, max_distance, &body.aabb())
                }
            };
            if let Some((distance, normal)) = hit {
                consider(distance, normal, body.id, -1);
            }
        }
        if include_statics {
            for (index, statik) in self.static_colliders().iter().enumerate() {
                let hit = match statik {
                    StaticCollider::Plane { plane, .. } => {
                        sweep_sphere_plane(center, radius, dir, max_distance, plane)
                    }
                    StaticCollider::Box { aabb, .. } => {
                        sweep_sphere_aabb(center, radius, dir, max_distance, aabb)
                    }
                };
                if let Some((distance, normal)) = hit {
                    consider(distance, normal, -1, index as i32);
                }
            }
        }
        best
    }

    /// Ids of bodies overlapping the query sphere, ascending.
    /// Sphere bodies use exact distance; box bodies use
    /// closest-point distance.
    #[must_use]
    pub fn overlap_sphere(&self, center: Vec3, radius: f32, layer_mask: i32) -> Vec<i32> {
        let mut out = Vec::new();
        if !center.is_finite() || radius < 0.0 {
            return out;
        }
        for body in self.bodies() {
            if body.collision_layer & layer_mask == 0 {
                continue;
            }
            let overlaps = match body.shape_kind {
                BodyShapeKind::Sphere => {
                    let reach = radius + body.radius;
                    (body.position - center).length_squared() <= reach * reach
                }
                BodyShapeKind::Aabb => {
                    let closest = body.aabb().closest_point(center);
                    (closest - center).length_squared() <= radius * radius
                }
            };
            if overlaps {
                out.push(body.id);
            }
        }
        out
    }

    /// Ids of bodies whose world AABB overlaps `query`, ascending.
    #[must_use]
    pub fn overlap_aabb(&self, query: &Aabb, layer_mask: i32) -> Vec<i32> {
        let mut out = Vec::new();
        for body in self.bodies() {
            if body.collision_layer & layer_mask == 0 {
                continue;
            }
            let body_box = match body.shape_kind {
                BodyShapeKind::Sphere => Aabb::from_min_max_unchecked(
                    body.position - Vec3::new(body.radius, body.radius, body.radius),
                    body.position + Vec3::new(body.radius, body.radius, body.radius),
                ),
                BodyShapeKind::Aabb => body.aabb(),
            };
            if super::AabbOverlap::overlaps(&body_box, query) {
                out.push(body.id);
            }
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::super::world::BodyParams;
    use super::*;

    fn world_with_ground() -> PhysicsWorld {
        let mut w = PhysicsWorld::new(Vec3::new(0.0, -9.81, 0.0), 1.0 / 60.0).unwrap();
        w.add_static_plane(Plane::ground(0.0), 1.0, 1.0).unwrap();
        w
    }

    #[test]
    fn ray_shape_hits() {
        let ray = Ray::new(Vec3::new(0.0, 5.0, 0.0), Vec3::new(0.0, -1.0, 0.0), 100.0).unwrap();
        let (dist, normal) = ray_plane(&ray, &Plane::ground(0.0)).unwrap();
        assert_eq!(dist, 5.0);
        assert_eq!(normal, Vec3::UP);
        let sphere = Sphere::new(Vec3::new(0.0, 2.0, 0.0), 0.5).unwrap();
        let (dist, normal) = ray_sphere(&ray, &sphere).unwrap();
        assert!((dist - 2.5).abs() < 1e-6);
        assert_eq!(normal, Vec3::UP);
        let aabb =
            Aabb::from_center_half_extents(Vec3::new(0.0, 1.0, 0.0), Vec3::new(1.0, 1.0, 1.0))
                .unwrap();
        let (dist, normal) = ray_aabb(&ray, &aabb).unwrap();
        assert!((dist - 3.0).abs() < 1e-6);
        assert_eq!(normal, Vec3::UP);
        // Misses: parallel above plane, sphere off-axis, beyond range.
        let side = Ray::new(Vec3::new(0.0, 5.0, 0.0), Vec3::UNIT_X, 100.0).unwrap();
        assert!(ray_plane(&side, &Plane::ground(0.0)).is_none());
        assert!(ray_sphere(&side, &sphere).is_none());
        let short = Ray::new(Vec3::new(0.0, 5.0, 0.0), Vec3::new(0.0, -1.0, 0.0), 1.0).unwrap();
        assert!(ray_plane(&short, &Plane::ground(0.0)).is_none());
        assert!(Ray::new(Vec3::ZERO, Vec3::ZERO, 1.0).is_err());
    }

    #[test]
    fn world_raycast_orders_and_filters() {
        let mut w = world_with_ground();
        let near = w
            .add_sphere(Vec3::new(0.0, 3.0, 0.0), 0.5, BodyParams::default())
            .unwrap();
        let far = w
            .add_sphere(
                Vec3::new(0.0, 1.0, 0.0),
                0.5,
                BodyParams {
                    collision_layer: 0b10,
                    ..BodyParams::default()
                },
            )
            .unwrap();
        let ray = Ray::new(Vec3::new(0.0, 10.0, 0.0), Vec3::new(0.0, -1.0, 0.0), 100.0).unwrap();
        let hits = w.raycast_all(&ray, -1, true);
        assert_eq!(hits.len(), 3);
        assert_eq!(hits[0].body_id, near);
        assert_eq!(hits[1].body_id, far);
        assert!(hits[2].is_static());
        assert!((hits[2].distance - 10.0).abs() < 1e-6);
        // Layer filter excludes the far body; statics excluded too.
        let hits = w.raycast_all(&ray, 0b01, false);
        assert_eq!(hits.len(), 1);
        assert_eq!(w.raycast(&ray, -1, true).unwrap().body_id, near);
    }

    #[test]
    fn sphere_cast_stops_before_ground() {
        let w = world_with_ground();
        let hit = w
            .sphere_cast(
                Vec3::new(0.0, 5.0, 0.0),
                0.5,
                Vec3::new(0.0, -1.0, 0.0),
                100.0,
                -1,
                true,
            )
            .unwrap();
        assert!(hit.is_static());
        assert!((hit.distance - 4.5).abs() < 1e-6, "d={}", hit.distance);
        assert_eq!(hit.normal, Vec3::UP);
        // Fast projectile that would tunnel in one step still hits.
        let mut w2 = world_with_ground();
        let target = w2
            .add_sphere(Vec3::new(0.0, 1.0, 0.0), 0.25, BodyParams::default())
            .unwrap();
        let hit = w2
            .sphere_cast(
                Vec3::new(0.0, 1.0, -50.0),
                0.1,
                Vec3::UNIT_Z,
                100.0,
                -1,
                true,
            )
            .unwrap();
        assert_eq!(hit.body_id, target);
        assert!((hit.distance - 49.65).abs() < 1e-4, "d={}", hit.distance);
    }

    #[test]
    fn overlap_queries() {
        let mut w = world_with_ground();
        let a = w
            .add_sphere(Vec3::new(0.0, 1.0, 0.0), 0.5, BodyParams::default())
            .unwrap();
        let b = w
            .add_box(
                Vec3::new(3.0, 1.0, 0.0),
                Vec3::new(0.5, 0.5, 0.5),
                BodyParams::default(),
            )
            .unwrap();
        assert_eq!(w.overlap_sphere(Vec3::new(0.0, 1.0, 0.0), 0.1, -1), vec![a]);
        assert_eq!(
            w.overlap_sphere(Vec3::new(1.5, 1.0, 0.0), 2.0, -1),
            vec![a, b]
        );
        assert!(
            w.overlap_sphere(Vec3::new(0.0, 50.0, 0.0), 1.0, -1)
                .is_empty(),
            "nothing up there"
        );
        let query =
            Aabb::from_center_half_extents(Vec3::new(3.0, 1.0, 0.0), Vec3::new(0.1, 0.1, 0.1))
                .unwrap();
        assert_eq!(w.overlap_aabb(&query, -1), vec![b]);
    }
}

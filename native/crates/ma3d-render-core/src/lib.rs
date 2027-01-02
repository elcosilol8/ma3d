//! Renderer CPU core: frustum culling, draw-list construction and
//! sorting, instancing batches, clustered light assignment and LOD
//! selection.
//!
//! This is the part of the renderer that runs per frame over every
//! visible object and therefore belongs in Rust (ADR-0044), while
//! GPU device/swapchain ownership, shader compilation and the
//! Vulkan/OpenGL command submission stay behind the platform layer
//! (Kotlin/LWJGL today, a Rust GPU backend later behind this same
//! draw-list contract). Nothing here talks to a GPU: input is scene
//! bounds + camera, output is a deterministic, sorted draw list the
//! backend records verbatim. Determinism matters for frame captures,
//! replay screenshots and golden-image tests, so every sort key is
//! total and tie-broken by entity id.

pub mod hiz;
pub mod mesh_opt;
pub mod shadow;

pub use hiz::{occluded_flags, project_sphere, DepthPyramid};
pub use mesh_opt::{
    average_cache_miss_ratio, compute_aabb, compute_bounding_sphere, compute_smooth_normals,
    optimize_vertex_cache, remove_degenerate_triangles,
};
pub use shadow::{
    cascade_index_for_distance, cascade_splits, fit_cascade_bounds, frustum_slice_corners,
    plan_cascades, CascadeBounds,
};

use ma3d_physics::{Aabb, Vec3};
use std::collections::BTreeSet;

/// Row-major 4x4 matrix (view-projection), column-vector convention:
/// `clip = M * world`.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Mat4 {
    pub rows: [[f32; 4]; 4],
}

impl Mat4 {
    pub const IDENTITY: Mat4 = Mat4 {
        rows: [
            [1.0, 0.0, 0.0, 0.0],
            [0.0, 1.0, 0.0, 0.0],
            [0.0, 0.0, 1.0, 0.0],
            [0.0, 0.0, 0.0, 1.0],
        ],
    };

    /// Perspective projection, Vulkan clip space (depth 0..1, Y
    /// flipped by the caller via negative height or this matrix).
    /// `fov_y_radians` vertical field of view.
    #[must_use]
    pub fn perspective_vulkan(fov_y_radians: f32, aspect: f32, near: f32, far: f32) -> Self {
        let f = 1.0 / (fov_y_radians * 0.5).tan();
        let mut rows = [[0.0; 4]; 4];
        rows[0][0] = f / aspect;
        rows[1][1] = -f;
        rows[2][2] = far / (near - far);
        rows[2][3] = (near * far) / (near - far);
        rows[3][2] = -1.0;
        Self { rows }
    }

    /// Perspective projection, OpenGL clip space (depth -1..1).
    #[must_use]
    pub fn perspective_gl(fov_y_radians: f32, aspect: f32, near: f32, far: f32) -> Self {
        let f = 1.0 / (fov_y_radians * 0.5).tan();
        let mut rows = [[0.0; 4]; 4];
        rows[0][0] = f / aspect;
        rows[1][1] = f;
        rows[2][2] = (far + near) / (near - far);
        rows[2][3] = (2.0 * far * near) / (near - far);
        rows[3][2] = -1.0;
        Self { rows }
    }

    /// Right-handed look-at view matrix.
    #[must_use]
    pub fn look_at(eye: Vec3, target: Vec3, up: Vec3) -> Self {
        let forward = (target - eye).normalized_or(Vec3::new(0.0, 0.0, -1.0));
        let right = forward.cross(up).normalized_or(Vec3::UNIT_X);
        let true_up = right.cross(forward);
        Self {
            rows: [
                [right.x, right.y, right.z, -right.dot(eye)],
                [true_up.x, true_up.y, true_up.z, -true_up.dot(eye)],
                [-forward.x, -forward.y, -forward.z, forward.dot(eye)],
                [0.0, 0.0, 0.0, 1.0],
            ],
        }
    }

    #[must_use]
    pub fn mul(&self, other: &Mat4) -> Mat4 {
        let mut rows = [[0.0; 4]; 4];
        for i in 0..4 {
            for j in 0..4 {
                let mut sum = 0.0;
                for k in 0..4 {
                    sum += self.rows[i][k] * other.rows[k][j];
                }
                rows[i][j] = sum;
            }
        }
        Mat4 { rows }
    }

    /// Transforms a point, returning clip-space `(x, y, z, w)`.
    #[must_use]
    pub fn transform_point(&self, point: Vec3) -> [f32; 4] {
        let mut out = [0.0; 4];
        for i in 0..4 {
            out[i] = self.rows[i][0] * point.x
                + self.rows[i][1] * point.y
                + self.rows[i][2] * point.z
                + self.rows[i][3];
        }
        out
    }
}

/// One frustum plane: points with `normal . p + d >= 0` are inside.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct FrustumPlane {
    pub normal: Vec3,
    pub d: f32,
}

impl FrustumPlane {
    #[must_use]
    pub fn signed_distance(&self, point: Vec3) -> f32 {
        self.normal.dot(point) + self.d
    }

    fn normalized(self) -> Self {
        let len = self.normal.length();
        if len > 0.0 {
            Self {
                normal: self.normal / len,
                d: self.d / len,
            }
        } else {
            self
        }
    }
}

/// View frustum as six planes (left, right, bottom, top, near, far),
/// extracted from a view-projection matrix with the Gribb-Hartmann
/// method. Works for both Vulkan (0..1 depth) and GL (-1..1) when
/// `vulkan_depth` is set accordingly.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Frustum {
    pub planes: [FrustumPlane; 6],
}

impl Frustum {
    #[must_use]
    pub fn from_view_projection(vp: &Mat4, vulkan_depth: bool) -> Self {
        let row = |i: usize| vp.rows[i];
        let plane = |a: [f32; 4], b: [f32; 4], sign: f32| {
            FrustumPlane {
                normal: Vec3::new(a[0] + sign * b[0], a[1] + sign * b[1], a[2] + sign * b[2]),
                d: a[3] + sign * b[3],
            }
            .normalized()
        };
        let near = if vulkan_depth {
            FrustumPlane {
                normal: Vec3::new(row(2)[0], row(2)[1], row(2)[2]),
                d: row(2)[3],
            }
            .normalized()
        } else {
            plane(row(3), row(2), 1.0)
        };
        Self {
            planes: [
                plane(row(3), row(0), 1.0),  // left
                plane(row(3), row(0), -1.0), // right
                plane(row(3), row(1), 1.0),  // bottom
                plane(row(3), row(1), -1.0), // top
                near,
                plane(row(3), row(2), -1.0), // far
            ],
        }
    }

    /// AABB test with the positive-vertex rule: culled only when the
    /// corner farthest along every plane normal is outside.
    #[must_use]
    pub fn intersects_aabb(&self, aabb: &Aabb) -> bool {
        for plane in &self.planes {
            let positive = Vec3::new(
                if plane.normal.x >= 0.0 {
                    aabb.max.x
                } else {
                    aabb.min.x
                },
                if plane.normal.y >= 0.0 {
                    aabb.max.y
                } else {
                    aabb.min.y
                },
                if plane.normal.z >= 0.0 {
                    aabb.max.z
                } else {
                    aabb.min.z
                },
            );
            if plane.signed_distance(positive) < 0.0 {
                return false;
            }
        }
        true
    }

    /// Sphere test; `radius` expands the frustum.
    #[must_use]
    pub fn intersects_sphere(&self, center: Vec3, radius: f32) -> bool {
        self.planes
            .iter()
            .all(|plane| plane.signed_distance(center) >= -radius)
    }

    /// True when the AABB is fully inside (no clipping needed),
    /// using the negative-vertex rule.
    #[must_use]
    pub fn contains_aabb(&self, aabb: &Aabb) -> bool {
        for plane in &self.planes {
            let negative = Vec3::new(
                if plane.normal.x >= 0.0 {
                    aabb.min.x
                } else {
                    aabb.max.x
                },
                if plane.normal.y >= 0.0 {
                    aabb.min.y
                } else {
                    aabb.max.y
                },
                if plane.normal.z >= 0.0 {
                    aabb.min.z
                } else {
                    aabb.max.z
                },
            );
            if plane.signed_distance(negative) < 0.0 {
                return false;
            }
        }
        true
    }
}

/// Render queue buckets, drawn in this order. Opaque front-to-back
/// (early-z), transparent back-to-front (blending correctness).
#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub enum RenderQueue {
    Background = 0,
    Opaque = 1,
    AlphaTest = 2,
    Transparent = 3,
    Overlay = 4,
}

/// One drawable submitted by the scene (ECS renderable component).
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct DrawItem {
    pub entity: i32,
    pub mesh_id: i32,
    pub material_id: i32,
    pub queue: RenderQueue,
    pub bounds: Aabb,
    /// Squared distance from camera to bounds centre, filled by the
    /// draw-list builder; submitters may leave 0.
    pub distance_squared: f32,
    /// LOD level chosen by the builder (0 = highest detail).
    pub lod: u8,
    /// Instance-group key: items sharing mesh+material+lod batch.
    pub instance_group: i32,
}

/// LOD thresholds by screen-space size approximation: an item whose
/// bounding-sphere angular size falls below a threshold drops a
/// level. Distances are centre distance divided by bounds radius.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct LodSettings {
    /// Distance/radius ratios at which LOD 1, 2, 3 engage.
    pub ratios: [f32; 3],
    /// Beyond this ratio the item is culled entirely (0 = never).
    pub cull_ratio: f32,
}

impl Default for LodSettings {
    fn default() -> Self {
        Self {
            ratios: [12.0, 30.0, 70.0],
            cull_ratio: 0.0,
        }
    }
}

impl LodSettings {
    /// LOD for a bounds sphere at `distance`; `None` = culled.
    #[must_use]
    pub fn select(&self, distance: f32, radius: f32) -> Option<u8> {
        if radius <= 0.0 {
            return Some(0);
        }
        let ratio = distance / radius;
        if self.cull_ratio > 0.0 && ratio > self.cull_ratio {
            return None;
        }
        let mut lod = 0u8;
        for threshold in self.ratios {
            if ratio > threshold {
                lod += 1;
            }
        }
        Some(lod)
    }
}

/// Statistics from one draw-list build (profiler/HUD).
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct DrawListStats {
    pub submitted: usize,
    pub frustum_culled: usize,
    pub lod_culled: usize,
    pub drawn: usize,
    pub batches: usize,
}

/// Builds the deterministic draw list for one view: frustum culling,
/// LOD selection, queue ordering, depth ordering inside queues and
/// instancing batch formation.
///
/// Sort contract (total order, no unstable ties):
/// queue ascending; inside opaque/alpha-test, material then mesh
/// then front-to-back; inside transparent, back-to-front then
/// material/mesh; entity id breaks every remaining tie.
#[derive(Debug, Clone, Default)]
pub struct DrawListBuilder {
    pub lod: LodSettings,
}

impl DrawListBuilder {
    #[must_use]
    pub fn new(lod: LodSettings) -> Self {
        Self { lod }
    }

    pub fn build(
        &self,
        items: &[DrawItem],
        frustum: &Frustum,
        camera_position: Vec3,
    ) -> (Vec<DrawItem>, DrawListStats) {
        let mut stats = DrawListStats {
            submitted: items.len(),
            ..DrawListStats::default()
        };
        let mut visible: Vec<DrawItem> = Vec::with_capacity(items.len());
        for item in items {
            if !frustum.intersects_aabb(&item.bounds) {
                stats.frustum_culled += 1;
                continue;
            }
            let center = item.bounds.center();
            let radius = item.bounds.half_extents().length();
            let distance = (center - camera_position).length();
            let Some(lod) = self.lod.select(distance, radius) else {
                stats.lod_culled += 1;
                continue;
            };
            let mut item = *item;
            item.distance_squared = distance * distance;
            item.lod = lod;
            visible.push(item);
        }
        visible.sort_by(|a, b| {
            a.queue
                .cmp(&b.queue)
                .then_with(|| match a.queue {
                    RenderQueue::Transparent => b
                        .distance_squared
                        .partial_cmp(&a.distance_squared)
                        .unwrap_or(std::cmp::Ordering::Equal)
                        .then(a.material_id.cmp(&b.material_id))
                        .then(a.mesh_id.cmp(&b.mesh_id)),
                    _ => a
                        .material_id
                        .cmp(&b.material_id)
                        .then(a.mesh_id.cmp(&b.mesh_id))
                        .then(
                            a.distance_squared
                                .partial_cmp(&b.distance_squared)
                                .unwrap_or(std::cmp::Ordering::Equal),
                        ),
                })
                .then(a.entity.cmp(&b.entity))
        });
        stats.drawn = visible.len();
        stats.batches = count_batches(&visible);
        (visible, stats)
    }
}

/// A run of consecutive draw items sharing mesh, material, LOD and
/// instance group: one instanced draw call for the backend.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DrawBatch {
    pub mesh_id: i32,
    pub material_id: i32,
    pub lod: u8,
    pub instance_group: i32,
    pub queue: RenderQueue,
    pub start: usize,
    pub count: usize,
}

/// Groups a sorted draw list into instancing batches.
#[must_use]
pub fn batches(items: &[DrawItem]) -> Vec<DrawBatch> {
    let mut out: Vec<DrawBatch> = Vec::new();
    for (index, item) in items.iter().enumerate() {
        match out.last_mut() {
            Some(batch)
                if batch.mesh_id == item.mesh_id
                    && batch.material_id == item.material_id
                    && batch.lod == item.lod
                    && batch.instance_group == item.instance_group
                    && batch.queue == item.queue =>
            {
                batch.count += 1;
            }
            _ => out.push(DrawBatch {
                mesh_id: item.mesh_id,
                material_id: item.material_id,
                lod: item.lod,
                instance_group: item.instance_group,
                queue: item.queue,
                start: index,
                count: 1,
            }),
        }
    }
    out
}

fn count_batches(items: &[DrawItem]) -> usize {
    batches(items).len()
}

/// One point/spot light for clustered assignment.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct ClusterLight {
    pub position: Vec3,
    pub radius: f32,
}

/// Froxel grid dimensions for clustered forward shading.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct ClusterGrid {
    pub x: usize,
    pub y: usize,
    pub z: usize,
}

impl Default for ClusterGrid {
    fn default() -> Self {
        Self { x: 16, y: 9, z: 24 }
    }
}

impl ClusterGrid {
    #[must_use]
    pub fn cluster_count(&self) -> usize {
        self.x * self.y * self.z
    }

    fn index(&self, x: usize, y: usize, z: usize) -> usize {
        (z * self.y + y) * self.x + x
    }
}

/// Assigns lights to froxel clusters in view space. The view-space
/// frustum slab between `near` and `far` is split exponentially in
/// depth (matching perspective distribution) and uniformly in NDC
/// x/y. Each cluster gets the sorted list of light indices whose
/// sphere intersects the cluster AABB in view space.
///
/// This is the CPU reference implementation the GPU compute pass
/// (clustered compute, still pending in the Kotlin renderer) must
/// match; the equivalence vectors pin assignments for a fixed scene.
#[derive(Debug, Clone)]
pub struct ClusterAssigner {
    pub grid: ClusterGrid,
    pub near: f32,
    pub far: f32,
    pub tan_half_fov_y: f32,
    pub aspect: f32,
}

impl ClusterAssigner {
    #[must_use]
    pub fn new(grid: ClusterGrid, fov_y_radians: f32, aspect: f32, near: f32, far: f32) -> Self {
        Self {
            grid,
            near,
            far,
            tan_half_fov_y: (fov_y_radians * 0.5).tan(),
            aspect,
        }
    }

    /// Depth slice boundaries (view-space -Z distances, positive).
    #[must_use]
    pub fn slice_depths(&self) -> Vec<f32> {
        let ratio = self.far / self.near;
        (0..=self.grid.z)
            .map(|i| self.near * ratio.powf(i as f32 / self.grid.z as f32))
            .collect()
    }

    /// View-space AABB of one cluster. View space: camera at origin
    /// looking down -Z, x right, y up.
    #[must_use]
    pub fn cluster_aabb(&self, x: usize, y: usize, z: usize) -> Aabb {
        let depths = self.slice_depths();
        let (z_near, z_far) = (depths[z], depths[z + 1]);
        let half_height = |depth: f32| depth * self.tan_half_fov_y;
        let ndc = |index: usize, count: usize| (index as f32 / count as f32) * 2.0 - 1.0;
        let x_range = |depth: f32| {
            let half_width = half_height(depth) * self.aspect;
            (
                ndc(x, self.grid.x) * half_width,
                ndc(x + 1, self.grid.x) * half_width,
            )
        };
        let y_range = |depth: f32| {
            (
                ndc(y, self.grid.y) * half_height(depth),
                ndc(y + 1, self.grid.y) * half_height(depth),
            )
        };
        let (x0_near, x1_near) = x_range(z_near);
        let (x0_far, x1_far) = x_range(z_far);
        let (y0_near, y1_near) = y_range(z_near);
        let (y0_far, y1_far) = y_range(z_far);
        Aabb::from_min_max_unchecked(
            Vec3::new(x0_near.min(x0_far), y0_near.min(y0_far), -z_far),
            Vec3::new(x1_near.max(x1_far), y1_near.max(y1_far), -z_near),
        )
    }

    /// Light indices per cluster, each list ascending. Lights are
    /// given in view space.
    #[must_use]
    pub fn assign(&self, lights: &[ClusterLight]) -> Vec<Vec<i32>> {
        let mut out: Vec<Vec<i32>> = vec![Vec::new(); self.grid.cluster_count()];
        for z in 0..self.grid.z {
            for y in 0..self.grid.y {
                for x in 0..self.grid.x {
                    let aabb = self.cluster_aabb(x, y, z);
                    let index = self.grid.index(x, y, z);
                    for (light_index, light) in lights.iter().enumerate() {
                        let closest = aabb.closest_point(light.position);
                        if (light.position - closest).length_squared()
                            <= light.radius * light.radius
                        {
                            out[index].push(light_index as i32);
                        }
                    }
                }
            }
        }
        out
    }
}

/// Visibility-set diff between frames: which entities entered/left
/// the view (drives streaming, animation LOD, audio occlusion).
#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct VisibilityDiff {
    pub entered: Vec<i32>,
    pub left: Vec<i32>,
    pub stayed: Vec<i32>,
}

#[must_use]
pub fn visibility_diff(previous: &[i32], current: &[i32]) -> VisibilityDiff {
    let prev: BTreeSet<i32> = previous.iter().copied().collect();
    let curr: BTreeSet<i32> = current.iter().copied().collect();
    VisibilityDiff {
        entered: curr.difference(&prev).copied().collect(),
        left: prev.difference(&curr).copied().collect(),
        stayed: curr.intersection(&prev).copied().collect(),
    }
}

/// Screen-space size estimate used by LOD/hysteresis systems:
/// projected height fraction of a bounding sphere.
#[must_use]
pub fn projected_height_fraction(radius: f32, distance: f32, fov_y_radians: f32) -> f32 {
    if distance <= 0.0 {
        return 1.0;
    }
    let half_height_at_distance = distance * (fov_y_radians * 0.5).tan();
    if half_height_at_distance <= 0.0 {
        return 1.0;
    }
    (radius / half_height_at_distance).min(1.0)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn camera_frustum() -> (Frustum, Vec3) {
        let view = Mat4::look_at(
            Vec3::new(0.0, 0.0, 0.0),
            Vec3::new(0.0, 0.0, -1.0),
            Vec3::UP,
        );
        let proj = Mat4::perspective_vulkan(60f32.to_radians(), 16.0 / 9.0, 0.1, 100.0);
        let vp = proj.mul(&view);
        (Frustum::from_view_projection(&vp, true), Vec3::ZERO)
    }

    fn item(entity: i32, center: Vec3, queue: RenderQueue) -> DrawItem {
        DrawItem {
            entity,
            mesh_id: 1,
            material_id: 1,
            queue,
            bounds: Aabb::from_center_half_extents(center, Vec3::new(0.5, 0.5, 0.5)).unwrap(),
            distance_squared: 0.0,
            lod: 0,
            instance_group: 0,
        }
    }

    #[test]
    fn frustum_culls_behind_and_outside() {
        let (frustum, _) = camera_frustum();
        let front =
            Aabb::from_center_half_extents(Vec3::new(0.0, 0.0, -10.0), Vec3::new(1.0, 1.0, 1.0))
                .unwrap();
        let behind =
            Aabb::from_center_half_extents(Vec3::new(0.0, 0.0, 10.0), Vec3::new(1.0, 1.0, 1.0))
                .unwrap();
        let far_side =
            Aabb::from_center_half_extents(Vec3::new(100.0, 0.0, -10.0), Vec3::new(1.0, 1.0, 1.0))
                .unwrap();
        assert!(frustum.intersects_aabb(&front));
        assert!(frustum.contains_aabb(&front));
        assert!(!frustum.intersects_aabb(&behind));
        assert!(!frustum.intersects_aabb(&far_side));
        assert!(frustum.intersects_sphere(Vec3::new(0.0, 0.0, -5.0), 1.0));
        assert!(!frustum.intersects_sphere(Vec3::new(0.0, 0.0, 5.0), 1.0));
    }

    #[test]
    fn draw_list_ordering_and_stats() {
        let (frustum, camera) = camera_frustum();
        let items = vec![
            item(1, Vec3::new(0.0, 0.0, -20.0), RenderQueue::Opaque),
            item(2, Vec3::new(0.0, 0.0, -5.0), RenderQueue::Opaque),
            item(3, Vec3::new(0.0, 0.0, 5.0), RenderQueue::Opaque),
            item(4, Vec3::new(1.0, 0.0, -8.0), RenderQueue::Transparent),
            item(5, Vec3::new(-1.0, 0.0, -15.0), RenderQueue::Transparent),
        ];
        let (drawn, stats) = DrawListBuilder::default().build(&items, &frustum, camera);
        assert_eq!(stats.submitted, 5);
        assert_eq!(stats.frustum_culled, 1);
        assert_eq!(stats.drawn, 4);
        let order: Vec<i32> = drawn.iter().map(|i| i.entity).collect();
        // Opaque front-to-back, then transparent back-to-front.
        assert_eq!(order, vec![2, 1, 5, 4]);
    }

    #[test]
    fn batches_group_same_mesh_material() {
        let (frustum, camera) = camera_frustum();
        let mut items: Vec<DrawItem> = (0..10)
            .map(|i| {
                item(
                    i,
                    Vec3::new(i as f32 * 0.1, 0.0, -10.0),
                    RenderQueue::Opaque,
                )
            })
            .collect();
        items[5].material_id = 2;
        let (drawn, stats) = DrawListBuilder::default().build(&items, &frustum, camera);
        let groups = batches(&drawn);
        assert_eq!(stats.batches, groups.len());
        assert_eq!(groups.iter().map(|b| b.count).sum::<usize>(), 10);
        assert!(groups.iter().any(|b| b.material_id == 2 && b.count == 1));
    }

    #[test]
    fn lod_selection_and_culling() {
        let lod = LodSettings {
            ratios: [10.0, 20.0, 40.0],
            cull_ratio: 100.0,
        };
        assert_eq!(lod.select(5.0, 1.0), Some(0));
        assert_eq!(lod.select(15.0, 1.0), Some(1));
        assert_eq!(lod.select(50.0, 1.0), Some(3));
        assert_eq!(lod.select(500.0, 1.0), None);
        assert_eq!(lod.select(500.0, 0.0), Some(0));
    }

    #[test]
    fn cluster_assignment_covers_light_sphere() {
        let assigner = ClusterAssigner::new(
            ClusterGrid { x: 4, y: 4, z: 4 },
            60f32.to_radians(),
            1.0,
            0.5,
            50.0,
        );
        let lights = vec![
            ClusterLight {
                position: Vec3::new(0.0, 0.0, -5.0),
                radius: 2.0,
            },
            ClusterLight {
                position: Vec3::new(100.0, 100.0, -5.0),
                radius: 1.0,
            },
        ];
        let assigned = assigner.assign(&lights);
        assert_eq!(assigned.len(), 64);
        let with_light0 = assigned.iter().filter(|c| c.contains(&0)).count();
        assert!(with_light0 > 0 && with_light0 < 64);
        assert!(assigned.iter().all(|c| !c.contains(&1)));
        let depths = assigner.slice_depths();
        assert_eq!(depths.len(), 5);
        assert!((depths[0] - 0.5).abs() < 1e-6);
        assert!((depths[4] - 50.0).abs() < 1e-3);
    }

    #[test]
    fn visibility_diff_and_projection() {
        let diff = visibility_diff(&[1, 2, 3], &[2, 3, 4]);
        assert_eq!(diff.entered, vec![4]);
        assert_eq!(diff.left, vec![1]);
        assert_eq!(diff.stayed, vec![2, 3]);
        let fraction = projected_height_fraction(1.0, 10.0, 60f32.to_radians());
        assert!(fraction > 0.1 && fraction < 0.25);
        let vp = Mat4::perspective_gl(90f32.to_radians(), 1.0, 0.1, 100.0);
        let clip = vp.transform_point(Vec3::new(0.0, 0.0, -10.0));
        assert!(clip[3] > 0.0);
    }
}

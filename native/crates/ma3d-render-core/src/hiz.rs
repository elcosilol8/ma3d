//! Hierarchical-Z (Hi-Z) occlusion culling on the CPU: build a
//! max-depth mip pyramid from last frame's depth buffer, then test
//! object bounds against it before drawing.
//!
//! Depth convention: Vulkan-style, 0 = near, 1 = far. Each mip texel
//! stores the *maximum* (farthest) depth of its footprint, so an
//! object whose nearest depth is farther than the pyramid texel is
//! provably behind everything already drawn there — conservative
//! culling, never a false negative. The GPU version of this runs in
//! compute; the CPU version here serves software occlusion for
//! large static scenes, editor viewports and tests, with identical
//! math.
//!
//! Screen-space bounds are in NDC-ish coordinates: x/y in [-1, 1],
//! depth in [0, 1] as produced by projecting with the render
//! core's Vulkan perspective.

/// Max-depth mip pyramid over a depth buffer.
#[derive(Debug, Clone)]
pub struct DepthPyramid {
    /// Mip levels, level 0 = full resolution. Each level is
    /// `(width, height, texels row-major)`.
    levels: Vec<(usize, usize, Vec<f32>)>,
}

impl DepthPyramid {
    /// Builds the pyramid from a row-major depth buffer.
    /// Non-finite depths are treated as far (1.0).
    #[must_use]
    pub fn build(depth: &[f32], width: usize, height: usize) -> Self {
        if width == 0 || height == 0 || depth.len() < width * height {
            return Self { levels: Vec::new() };
        }
        let base: Vec<f32> = depth[..width * height]
            .iter()
            .map(|&value| {
                if value.is_finite() {
                    value.clamp(0.0, 1.0)
                } else {
                    1.0
                }
            })
            .collect();
        let mut levels = vec![(width, height, base)];
        loop {
            let (prev_width, prev_height, prev) = levels.last().unwrap();
            if *prev_width == 1 && *prev_height == 1 {
                break;
            }
            let next_width = (*prev_width).div_ceil(2);
            let next_height = (*prev_height).div_ceil(2);
            let mut next = vec![0.0f32; next_width * next_height];
            for y in 0..next_height {
                for x in 0..next_width {
                    let mut max_depth = 0.0f32;
                    for dy in 0..2 {
                        for dx in 0..2 {
                            let sx = (x * 2 + dx).min(prev_width - 1);
                            let sy = (y * 2 + dy).min(prev_height - 1);
                            max_depth = max_depth.max(prev[sy * prev_width + sx]);
                        }
                    }
                    next[y * next_width + x] = max_depth;
                }
            }
            levels.push((next_width, next_height, next));
        }
        Self { levels }
    }

    #[must_use]
    pub fn level_count(&self) -> usize {
        self.levels.len()
    }

    #[must_use]
    pub fn level_size(&self, level: usize) -> Option<(usize, usize)> {
        self.levels.get(level).map(|&(w, h, _)| (w, h))
    }

    /// Farthest depth in the whole frame (1.0 when empty).
    #[must_use]
    pub fn max_depth(&self) -> f32 {
        self.levels
            .last()
            .and_then(|(_, _, texels)| texels.first().copied())
            .unwrap_or(1.0)
    }

    /// Tests a screen-space AABB: `min/max` in NDC x/y, `nearest`
    /// the object's closest depth. Returns true when the object
    /// *might* be visible (conservative), false when provably
    /// occluded. Objects partially or fully off-screen in x/y are
    /// reported visible (frustum culling owns that decision).
    #[must_use]
    pub fn is_visible(&self, min: [f32; 2], max: [f32; 2], nearest_depth: f32) -> bool {
        if self.levels.is_empty() || !nearest_depth.is_finite() {
            return true;
        }
        // Fully off-screen: not our call.
        if max[0] < -1.0 || min[0] > 1.0 || max[1] < -1.0 || min[1] > 1.0 {
            return true;
        }
        let (base_width, base_height, _) = self.levels[0];
        // Footprint in base texels.
        let to_texel_x = |ndc: f32| ((ndc * 0.5 + 0.5) * base_width as f32).floor();
        let to_texel_y = |ndc: f32| ((ndc * 0.5 + 0.5) * base_height as f32).floor();
        let x0 = to_texel_x(min[0].min(max[0])).max(0.0);
        let x1 = to_texel_x(min[0].max(max[0])).min(base_width as f32 - 1.0);
        let y0 = to_texel_y(min[1].min(max[1])).max(0.0);
        let y1 = to_texel_y(min[1].max(max[1])).min(base_height as f32 - 1.0);
        if x1 < x0 || y1 < y0 {
            return true;
        }
        // Pick the mip where the footprint covers ~2x2 texels.
        let footprint = (x1 - x0 + 1.0).max(y1 - y0 + 1.0);
        let level = (footprint.log2().ceil() as usize).min(self.levels.len() - 1);
        let (level_width, level_height, texels) = &self.levels[level];
        let scale = 1usize << level;
        let lx0 = (x0 as usize / scale).min(level_width - 1);
        let lx1 = (x1 as usize / scale).min(level_width - 1);
        let ly0 = (y0 as usize / scale).min(level_height - 1);
        let ly1 = (y1 as usize / scale).min(level_height - 1);
        // Visible if any covered texel is farther than the object.
        for y in ly0..=ly1 {
            for x in lx0..=lx1 {
                if nearest_depth <= texels[y * level_width + x] {
                    return true;
                }
            }
        }
        false
    }
}

/// Projects a world-space sphere to screen bounds + nearest depth
/// using a view-projection matrix (row-major, clip = M * world).
/// Returns `None` when the sphere is behind the camera.
#[must_use]
pub fn project_sphere(
    view_projection: &super::Mat4,
    center: ma3d_physics::Vec3,
    radius: f32,
) -> Option<([f32; 2], [f32; 2], f32)> {
    let clip = view_projection.transform_point(center);
    let rows = &view_projection.rows;
    let w = clip[3];
    if w <= radius.max(1e-6) {
        return None; // behind or straddling the near plane
    }
    // Screen radius from projecting an offset point along camera
    // right (row 0 direction scaled): approximate with the
    // projection's x/y scale factors.
    let scale_x = rows[0][0].abs().max(rows[0][1].abs()).max(rows[0][2].abs());
    let scale_y = rows[1][0].abs().max(rows[1][1].abs()).max(rows[1][2].abs());
    let radius_x = radius * scale_x / w;
    let radius_y = radius * scale_y / w;
    let ndc_x = clip[0] / w;
    let ndc_y = clip[1] / w;
    let nearest = (clip[2] / w - radius / w).clamp(0.0, 1.0);
    Some((
        [ndc_x - radius_x, ndc_y - radius_y],
        [ndc_x + radius_x, ndc_y + radius_y],
        nearest,
    ))
}

/// Batch occlusion test: indices of items that might be visible.
/// `items` are `(min_ndc, max_ndc, nearest_depth)` triples, e.g.
/// from [`project_sphere`]. Order preserved.
#[must_use]
pub fn occluded_flags(pyramid: &DepthPyramid, items: &[([f32; 2], [f32; 2], f32)]) -> Vec<bool> {
    items
        .iter()
        .map(|&(min, max, nearest)| !pyramid.is_visible(min, max, nearest))
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pyramid_with_wall() -> DepthPyramid {
        // 64x64, left half wall at depth 0.3, right half far 1.0.
        let mut depth = vec![1.0f32; 64 * 64];
        for y in 0..64 {
            for x in 0..32 {
                depth[y * 64 + x] = 0.3;
            }
        }
        DepthPyramid::build(&depth, 64, 64)
    }

    #[test]
    fn pyramid_levels_and_max() {
        let pyramid = pyramid_with_wall();
        assert_eq!(pyramid.level_count(), 7); // 64 -> 1
        assert_eq!(pyramid.level_size(0), Some((64, 64)));
        assert_eq!(pyramid.level_size(6), Some((1, 1)));
        assert_eq!(pyramid.max_depth(), 1.0);
        let empty = DepthPyramid::build(&[], 0, 0);
        assert_eq!(empty.level_count(), 0);
        assert!(empty.is_visible([-0.5, -0.5], [0.5, 0.5], 0.9));
    }

    #[test]
    fn occluded_behind_wall_visible_elsewhere() {
        let pyramid = pyramid_with_wall();
        // Small object fully behind the wall (left half, depth 0.8).
        assert!(!pyramid.is_visible([-0.9, -0.1], [-0.7, 0.1], 0.8));
        // Same spot but in front of the wall.
        assert!(pyramid.is_visible([-0.9, -0.1], [-0.7, 0.1], 0.2));
        // Right half is open sky: visible at any depth.
        assert!(pyramid.is_visible([0.5, -0.1], [0.9, 0.1], 0.99));
        // Straddling the wall edge: partially visible.
        assert!(pyramid.is_visible([-0.2, -0.1], [0.2, 0.1], 0.8));
        // Whole screen behind wall depth but covering open half.
        assert!(pyramid.is_visible([-1.0, -1.0], [1.0, 1.0], 0.8));
        // Off-screen is frustum culling's job: reported visible.
        assert!(pyramid.is_visible([2.0, 0.0], [3.0, 1.0], 0.99));
    }

    #[test]
    fn batch_flags_match_individual() {
        let pyramid = pyramid_with_wall();
        let items = [
            ([-0.9, -0.1], [-0.7, 0.1], 0.8),
            ([0.5, -0.1], [0.9, 0.1], 0.99),
            ([-0.9, -0.1], [-0.7, 0.1], 0.2),
        ];
        assert_eq!(occluded_flags(&pyramid, &items), vec![true, false, false]);
    }

    #[test]
    fn project_sphere_front_and_behind() {
        let view = super::super::Mat4::look_at(
            ma3d_physics::Vec3::ZERO,
            ma3d_physics::Vec3::new(0.0, 0.0, -1.0),
            ma3d_physics::Vec3::UP,
        );
        let proj =
            super::super::Mat4::perspective_vulkan(60f32.to_radians(), 16.0 / 9.0, 0.1, 500.0);
        let vp = proj.mul(&view);
        let (min, max, nearest) =
            project_sphere(&vp, ma3d_physics::Vec3::new(0.0, 0.0, -10.0), 1.0).unwrap();
        assert!(min[0] < 0.0 && max[0] > 0.0 && min[1] < 0.0 && max[1] > 0.0);
        assert!(nearest > 0.0 && nearest < 1.0);
        assert!(project_sphere(&vp, ma3d_physics::Vec3::new(0.0, 0.0, 10.0), 1.0).is_none());
    }
}

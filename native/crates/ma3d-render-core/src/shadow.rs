//! Cascaded shadow map (CSM) planning: split distances for the
//! camera frustum and stable orthographic bounds per cascade.
//!
//! The two things that make CSM look right instead of shimmering:
//!
//! 1. Split scheme blending logarithmic (uniform texel density in
//!    log depth) with uniform splits — the practical scheme from
//!    GPU Gems 3, with `lambda` controlling the blend.
//! 2. Texel snapping: cascade bounds are snapped to shadow-map
//!    texel increments in light space, so shadow edges do not swim
//!    as the camera moves.
//!
//! This module plans; the backend renders depth into the cascades
//! and the shader selects by view depth.

use ma3d_physics::Vec3;

/// Computes `cascade_count + 1` split distances from `near` to
/// `far` (inclusive ends). `lambda` 0 = uniform, 1 = logarithmic;
/// 0.5-0.75 is the usual practical range.
#[must_use]
pub fn cascade_splits(near: f32, far: f32, cascade_count: usize, lambda: f32) -> Vec<f32> {
    if cascade_count == 0 || near <= 0.0 || far <= near {
        return Vec::new();
    }
    let lambda = lambda.clamp(0.0, 1.0);
    let mut splits = Vec::with_capacity(cascade_count + 1);
    for index in 0..=cascade_count {
        let fraction = index as f32 / cascade_count as f32;
        let logarithmic = near * (far / near).powf(fraction);
        let uniform = near + (far - near) * fraction;
        splits.push(lambda * logarithmic + (1.0 - lambda) * uniform);
    }
    splits[0] = near;
    splits[cascade_count] = far;
    splits
}

/// Orthographic bounds for one cascade in light space.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct CascadeBounds {
    /// Light-space centre the ortho box is centred on.
    pub center: Vec3,
    /// Half extents of the ortho box (x/y in light space, z depth).
    pub half_extents: Vec3,
    /// World units per shadow texel for this cascade.
    pub texel_size: f32,
    pub near_distance: f32,
    pub far_distance: f32,
}

/// Frustum corners of a camera slice between two view distances.
/// `forward/right/up` are the camera basis (unit), `tan_half_fov_y`
/// and `aspect` describe the projection.
#[must_use]
#[allow(clippy::too_many_arguments)]
pub fn frustum_slice_corners(
    camera_position: Vec3,
    forward: Vec3,
    right: Vec3,
    up: Vec3,
    tan_half_fov_y: f32,
    aspect: f32,
    near_distance: f32,
    far_distance: f32,
) -> [Vec3; 8] {
    let mut corners = [Vec3::ZERO; 8];
    for (index, &distance) in [near_distance, far_distance].iter().enumerate() {
        let half_height = tan_half_fov_y * distance;
        let half_width = half_height * aspect;
        let centre = camera_position + forward * distance;
        let offsets = [
            (-half_width, -half_height),
            (half_width, -half_height),
            (half_width, half_height),
            (-half_width, half_height),
        ];
        for (corner, &(dx, dy)) in offsets.iter().enumerate() {
            corners[index * 4 + corner] = centre + right * dx + up * dy;
        }
    }
    corners
}

/// Fits stable ortho bounds around frustum corners in light space.
///
/// Stability trick: the ortho box is a *sphere* fit (radius from
/// the slice centre to the farthest corner), so its size does not
/// change as the camera rotates, and the centre is snapped to
/// texel increments along light right/up axes.
#[must_use]
pub fn fit_cascade_bounds(
    corners: &[Vec3; 8],
    light_direction: Vec3,
    shadow_map_size: u32,
    near_distance: f32,
    far_distance: f32,
    depth_padding: f32,
) -> CascadeBounds {
    let mut centre = Vec3::ZERO;
    for corner in corners {
        centre += *corner;
    }
    centre *= 1.0 / 8.0;
    let mut radius = 0.0f32;
    for corner in corners {
        radius = radius.max((*corner - centre).length());
    }
    let texel_size = if shadow_map_size > 0 {
        (radius * 2.0) / shadow_map_size as f32
    } else {
        radius * 2.0
    };
    // Light basis.
    let forward = light_direction.normalized_or(Vec3::new(0.0, -1.0, 0.0));
    let helper = if forward.y.abs() > 0.99 {
        Vec3::UNIT_X
    } else {
        Vec3::UP
    };
    let right = forward.cross(helper).normalized_or(Vec3::UNIT_X);
    let up = right.cross(forward);
    // Snap centre to texel grid in light space.
    let snap = |value: f32| {
        if texel_size > 0.0 {
            (value / texel_size).floor() * texel_size
        } else {
            value
        }
    };
    let snapped =
        right * snap(centre.dot(right)) + up * snap(centre.dot(up)) + forward * centre.dot(forward);
    CascadeBounds {
        center: snapped,
        half_extents: Vec3::new(radius, radius, radius + depth_padding.max(0.0)),
        texel_size,
        near_distance,
        far_distance,
    }
}

/// Plans all cascades for a camera: splits + fitted bounds.
#[must_use]
#[allow(clippy::too_many_arguments)]
pub fn plan_cascades(
    camera_position: Vec3,
    forward: Vec3,
    right: Vec3,
    up: Vec3,
    fov_y_radians: f32,
    aspect: f32,
    near: f32,
    far: f32,
    cascade_count: usize,
    lambda: f32,
    light_direction: Vec3,
    shadow_map_size: u32,
) -> Vec<CascadeBounds> {
    let splits = cascade_splits(near, far, cascade_count, lambda);
    if splits.len() < 2 {
        return Vec::new();
    }
    let tan_half_fov_y = (fov_y_radians * 0.5).tan();
    let mut cascades = Vec::with_capacity(cascade_count);
    for index in 0..cascade_count {
        let corners = frustum_slice_corners(
            camera_position,
            forward,
            right,
            up,
            tan_half_fov_y,
            aspect,
            splits[index],
            splits[index + 1],
        );
        cascades.push(fit_cascade_bounds(
            &corners,
            light_direction,
            shadow_map_size,
            splits[index],
            splits[index + 1],
            // Depth padding so casters behind the slice still
            // write into the cascade.
            (splits[index + 1] - splits[index]) * 0.5,
        ));
    }
    cascades
}

/// Which cascade covers a view-space distance (for shader debug
/// views and CPU-side caster assignment). `None` beyond the last.
#[must_use]
pub fn cascade_index_for_distance(splits: &[f32], distance: f32) -> Option<usize> {
    if splits.len() < 2 || distance < splits[0] {
        return None;
    }
    (0..splits.len() - 1).find(|&index| distance <= splits[index + 1])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn splits_are_monotonic_and_blended() {
        let splits = cascade_splits(0.5, 200.0, 4, 0.6);
        assert_eq!(splits.len(), 5);
        assert_eq!(splits[0], 0.5);
        assert_eq!(splits[4], 200.0);
        for window in splits.windows(2) {
            assert!(window[0] < window[1], "{splits:?}");
        }
        // Logarithmic bias: first cascade much smaller than uniform.
        let uniform = cascade_splits(0.5, 200.0, 4, 0.0);
        assert!(splits[1] < uniform[1]);
        assert_eq!(cascade_index_for_distance(&splits, 0.4), None);
        assert_eq!(cascade_index_for_distance(&splits, 0.6), Some(0));
        assert_eq!(cascade_index_for_distance(&splits, 199.0), Some(3));
        assert_eq!(cascade_index_for_distance(&splits, 201.0), None);
        assert!(
            cascade_splits(1.0, 0.5, 4, 0.5).is_empty(),
            "invalid splits"
        );
    }

    #[test]
    fn cascade_bounds_cover_slice_and_snap() {
        let cascades = plan_cascades(
            Vec3::ZERO,
            Vec3::new(0.0, 0.0, -1.0),
            Vec3::UNIT_X,
            Vec3::UP,
            60f32.to_radians(),
            16.0 / 9.0,
            0.5,
            200.0,
            4,
            0.6,
            Vec3::new(0.3, -1.0, 0.2),
            2048,
        );
        assert_eq!(cascades.len(), 4);
        // Later cascades cover more world: bigger texels.
        for window in cascades.windows(2) {
            assert!(window[1].texel_size > window[0].texel_size);
            assert!(window[1].half_extents.x > window[0].half_extents.x);
        }
        for cascade in &cascades {
            assert!(cascade.texel_size > 0.0);
            assert!(cascade.center.is_finite());
        }
        // Moving the camera a sub-texel amount keeps the snapped
        // centre identical (no swimming).
        let corners_a = frustum_slice_corners(
            Vec3::ZERO,
            Vec3::new(0.0, 0.0, -1.0),
            Vec3::UNIT_X,
            Vec3::UP,
            0.577,
            1.78,
            1.0,
            10.0,
        );
        let tiny = cascades[0].texel_size * 0.1;
        let corners_b = frustum_slice_corners(
            Vec3::new(tiny, 0.0, 0.0),
            Vec3::new(0.0, 0.0, -1.0),
            Vec3::UNIT_X,
            Vec3::UP,
            0.577,
            1.78,
            1.0,
            10.0,
        );
        let light = Vec3::new(0.0, -1.0, 0.0);
        let a = fit_cascade_bounds(&corners_a, light, 2048, 1.0, 10.0, 5.0);
        let b = fit_cascade_bounds(&corners_b, light, 2048, 1.0, 10.0, 5.0);
        assert_eq!(a.center, b.center);
        assert_eq!(a.half_extents, b.half_extents);
    }
}

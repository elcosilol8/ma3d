//! C ABI for the 6DOF rigid-body world (`ma3d_physics::World6`,
//! wave 9): dynamic oriented boxes/spheres with rotation and
//! torque, exposed with the same batch discipline as the
//! translation-only world — spawn N bodies from one flat buffer,
//! step N times, read every body state into one flat buffer,
//! apply N impulses at points from one flat buffer. JNI crosses
//! once per batch, never per body.
//!
//! Flat layouts (shared verbatim with the Kotlin bindings):
//!
//! - spawn record, `BODY6_SPAWN_STRIDE` (20) floats:
//!   `x y z qx qy qz qw hx hy hz vx vy vz wx wy wz mass
//!   restitution friction shape_kind` (kind 0 box, 1 sphere with
//!   radius in `hx`)
//! - body state record, `BODY6_STATE_STRIDE` (16) floats:
//!   `x y z qx qy qz qw vx vy vz wx wy wz flags shape_kind size`
//!   (flags bit0 grounded, bit1 sleeping, bit2 removed)
//! - impulse record, [`IMPULSE_STRIDE`] (7) floats:
//!   `body_id px py pz ix iy iz` (impulse at a world point, so
//!   off-centre hits spin the body)
//! - step stats, 6 ints: `candidate_pairs, manifolds,
//!   contact_points, awake_bodies, sleeping_bodies, islands`

use super::{
    guard, set_last_error, STATUS_BUFFER_TOO_SMALL, STATUS_DOMAIN_ERROR, STATUS_INVALID_ARGUMENT,
    STATUS_OK,
};
use ma3d_physics::{Obb, Plane, Quat, Vec3, World6};
use std::ffi::c_void;

/// Floats per impulse-at-point record.
pub const IMPULSE_STRIDE: usize = 7;

/// # Safety
/// `handle` must be null or a live world6 handle.
pub(crate) unsafe fn world6<'a>(handle: *mut c_void) -> Option<&'a mut World6> {
    if handle.is_null() {
        set_last_error("null world6 handle");
        return None;
    }
    // SAFETY: caller guarantees a live world6 handle.
    Some(unsafe { &mut *handle.cast::<World6>() })
}

/// Creates a 6DOF world handle; null on invalid parameters.
#[no_mangle]
pub extern "C" fn ma3d_native_world6_create(
    gravity_x: f32,
    gravity_y: f32,
    gravity_z: f32,
    fixed_time_step: f32,
) -> *mut c_void {
    match World6::new(Vec3::new(gravity_x, gravity_y, gravity_z), fixed_time_step) {
        Ok(world) => Box::into_raw(Box::new(world)).cast::<c_void>(),
        Err(error) => {
            set_last_error(error.to_string());
            std::ptr::null_mut()
        }
    }
}

/// Destroys a world6 handle (null is a no-op).
///
/// # Safety
/// `handle` must come from [`ma3d_native_world6_create`].
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_destroy(handle: *mut c_void) {
    if !handle.is_null() {
        // SAFETY: caller contract above.
        unsafe { drop(Box::from_raw(handle.cast::<World6>())) };
    }
}

/// Adds a static plane; returns its static index or -1.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_add_static_plane(
    handle: *mut c_void,
    normal_x: f32,
    normal_y: f32,
    normal_z: f32,
    distance: f32,
    restitution: f32,
    friction: f32,
) -> i32 {
    let mut result = -1;
    let status = guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { world6(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        let plane = match Plane::new(Vec3::new(normal_x, normal_y, normal_z), distance) {
            Ok(plane) => plane,
            Err(error) => {
                set_last_error(error.to_string());
                return STATUS_DOMAIN_ERROR;
            }
        };
        match world.add_static_plane(plane, restitution, friction) {
            Ok(index) => {
                result = index;
                STATUS_OK
            }
            Err(error) => {
                set_last_error(error.to_string());
                STATUS_DOMAIN_ERROR
            }
        }
    });
    if status == STATUS_OK {
        result
    } else {
        -1
    }
}

/// Adds a static oriented box from a flat record of 12 floats:
/// `x y z qx qy qz qw hx hy hz restitution friction`.
/// Returns its static index or -1.
///
/// # Safety
/// `handle` live; `data` readable for 12 floats.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_add_static_box(
    handle: *mut c_void,
    data: *const f32,
) -> i32 {
    let mut result = -1;
    let status = guard(|| {
        if data.is_null() {
            set_last_error("null static box record");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { world6(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        // SAFETY: caller contract above.
        let record = unsafe { std::slice::from_raw_parts(data, 12) };
        let obb = match Obb::new(
            Vec3::new(record[0], record[1], record[2]),
            Vec3::new(record[7], record[8], record[9]),
            Quat::new(record[3], record[4], record[5], record[6]),
        ) {
            Ok(obb) => obb,
            Err(error) => {
                set_last_error(error.to_string());
                return STATUS_DOMAIN_ERROR;
            }
        };
        match world.add_static_box(obb, record[10], record[11]) {
            Ok(index) => {
                result = index;
                STATUS_OK
            }
            Err(error) => {
                set_last_error(error.to_string());
                STATUS_DOMAIN_ERROR
            }
        }
    });
    if status == STATUS_OK {
        result
    } else {
        -1
    }
}

/// Batch spawn: `count` records of `BODY6_SPAWN_STRIDE` floats,
/// ids written to `out_ids`. All-or-nothing.
///
/// # Safety
/// `handle` live; `data` readable for `count * 20` floats;
/// `out_ids` writable for `count` ints.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_add_bodies_batch(
    handle: *mut c_void,
    data: *const f32,
    count: usize,
    out_ids: *mut i32,
) -> i32 {
    guard(|| {
        if count > 0 && (data.is_null() || out_ids.is_null()) {
            set_last_error("null world6 spawn batch buffer");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { world6(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        // SAFETY: caller contract above.
        let flat =
            unsafe { std::slice::from_raw_parts(data, count * ma3d_physics::BODY6_SPAWN_STRIDE) };
        match world.add_bodies_flat(flat) {
            Ok(ids) => {
                if !ids.is_empty() {
                    // SAFETY: caller contract above.
                    unsafe {
                        std::ptr::copy_nonoverlapping(ids.as_ptr(), out_ids, ids.len());
                    }
                }
                STATUS_OK
            }
            Err(error) => {
                set_last_error(error.to_string());
                STATUS_DOMAIN_ERROR
            }
        }
    })
}

/// Applies `count` impulses at points from flat
/// [`IMPULSE_STRIDE`] records. Unknown/removed body ids are
/// skipped (gameplay races removal); malformed records fail the
/// whole batch before anything is applied.
///
/// # Safety
/// `handle` live; `data` readable for `count * 7` floats.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_apply_impulses_batch(
    handle: *mut c_void,
    data: *const f32,
    count: usize,
) -> i32 {
    guard(|| {
        if count > 0 && data.is_null() {
            set_last_error("null impulse batch buffer");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { world6(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        // SAFETY: caller contract above.
        let flat = unsafe { std::slice::from_raw_parts(data, count * IMPULSE_STRIDE) };
        // Validate first: all-or-nothing on malformed input.
        for record in flat.chunks_exact(IMPULSE_STRIDE) {
            if !record.iter().all(|value| value.is_finite()) {
                set_last_error("impulse record must be finite");
                return STATUS_DOMAIN_ERROR;
            }
        }
        for record in flat.chunks_exact(IMPULSE_STRIDE) {
            let body_id = record[0] as i32;
            if let Some(body) = world.body_mut(body_id) {
                let point = Vec3::new(record[1], record[2], record[3]);
                let impulse = Vec3::new(record[4], record[5], record[6]);
                // Validated finite above; cannot fail.
                let _ = body.apply_impulse_at_point(impulse, point);
            }
        }
        STATUS_OK
    })
}

/// Advances `count` fixed steps in one crossing.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_step_n(handle: *mut c_void, count: u32) -> i32 {
    guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { world6(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        world.step_n(count);
        STATUS_OK
    })
}

/// Writes every body state (16 floats each, id order) into
/// `out` with capacity `out_capacity` floats; `out_count`
/// receives the body count. `STATUS_BUFFER_TOO_SMALL` when the
/// buffer cannot hold all records (nothing written).
///
/// # Safety
/// `handle` live; `out` writable for `out_capacity` floats;
/// `out_count` writable or null.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_body_states(
    handle: *mut c_void,
    out: *mut f32,
    out_capacity: usize,
    out_count: *mut i32,
) -> i32 {
    guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { world6(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        let mut flat = Vec::new();
        let count = world.body_states_flat(&mut flat);
        if !out_count.is_null() {
            // SAFETY: caller contract above.
            unsafe { *out_count = count as i32 };
        }
        if flat.len() > out_capacity {
            set_last_error(format!(
                "body states buffer too small: need {} floats, capacity {out_capacity}",
                flat.len()
            ));
            return STATUS_BUFFER_TOO_SMALL;
        }
        if !flat.is_empty() {
            if out.is_null() {
                set_last_error("null body states buffer");
                return STATUS_INVALID_ARGUMENT;
            }
            // SAFETY: caller contract above.
            unsafe {
                std::ptr::copy_nonoverlapping(flat.as_ptr(), out, flat.len());
            }
        }
        STATUS_OK
    })
}

/// Deterministic state hash for replay checks (0 on bad handle).
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_state_hash(handle: *mut c_void) -> i64 {
    let mut hash = 0i64;
    let status = guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { world6(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        hash = world.state_hash() as i64;
        STATUS_OK
    });
    if status == STATUS_OK {
        hash
    } else {
        0
    }
}

/// Opt-in sleeping with linear + angular thresholds.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_set_sleeping(
    handle: *mut c_void,
    enabled: i32,
    linear_speed_threshold: f32,
    angular_speed_threshold: f32,
    time_to_sleep: f32,
    wake_impact_speed: f32,
) -> i32 {
    guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { world6(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        let config = ma3d_physics::world::SleepConfig {
            enabled: enabled != 0,
            linear_speed_threshold,
            time_to_sleep,
            wake_impact_speed,
        };
        match world.set_sleeping(config, angular_speed_threshold) {
            Ok(()) => STATUS_OK,
            Err(error) => {
                set_last_error(error.to_string());
                STATUS_DOMAIN_ERROR
            }
        }
    })
}

/// Wakes a body and its island; 1 when the body exists, else 0.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_wake_body(handle: *mut c_void, body_id: i32) -> i32 {
    let mut woke = 0;
    let status = guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { world6(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        woke = i32::from(world.wake_body(body_id));
        STATUS_OK
    });
    if status == STATUS_OK {
        woke
    } else {
        0
    }
}

/// Removes a body (tombstone); 1 when it was alive, else 0.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_remove_body(handle: *mut c_void, body_id: i32) -> i32 {
    let mut removed = 0;
    let status = guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { world6(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        removed = i32::from(world.remove_body(body_id));
        STATUS_OK
    });
    if status == STATUS_OK {
        removed
    } else {
        0
    }
}

/// Step diagnostics into 6 ints (see module docs).
///
/// # Safety
/// `handle` live; `out` writable for 6 ints.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_world6_last_step_stats(
    handle: *mut c_void,
    out: *mut i32,
) -> i32 {
    guard(|| {
        if out.is_null() {
            set_last_error("null step stats buffer");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { world6(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        let stats = world.last_step_stats();
        let values = [
            stats.candidate_pairs as i32,
            stats.manifolds as i32,
            stats.contact_points as i32,
            stats.awake_bodies as i32,
            stats.sleeping_bodies as i32,
            stats.islands as i32,
        ];
        // SAFETY: caller contract above.
        unsafe {
            std::ptr::copy_nonoverlapping(values.as_ptr(), out, values.len());
        }
        STATUS_OK
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn spawn_record(x: f32, y: f32) -> [f32; 20] {
        let mut record = [0.0f32; 20];
        record[0] = x;
        record[1] = y;
        record[6] = 1.0;
        record[7] = 0.5;
        record[8] = 0.5;
        record[9] = 0.5;
        record[16] = 1.0;
        record[18] = 0.8;
        record
    }

    #[test]
    fn world6_batch_round_trip() {
        let handle = ma3d_native_world6_create(0.0, -9.81, 0.0, 1.0 / 60.0);
        assert!(!handle.is_null());
        // SAFETY: handle just created.
        unsafe {
            assert_eq!(
                ma3d_native_world6_add_static_plane(handle, 0.0, 1.0, 0.0, 0.0, 0.0, 0.8),
                0
            );
            let mut flat = Vec::new();
            flat.extend_from_slice(&spawn_record(0.0, 2.0));
            flat.extend_from_slice(&spawn_record(0.0, 3.1));
            let mut ids = [-1i32; 2];
            assert_eq!(
                ma3d_native_world6_add_bodies_batch(handle, flat.as_ptr(), 2, ids.as_mut_ptr()),
                STATUS_OK
            );
            assert_eq!(ids, [0, 1]);
            assert_eq!(ma3d_native_world6_step_n(handle, 240), STATUS_OK);
            let mut states = vec![0.0f32; 2 * 16];
            let mut count = 0i32;
            assert_eq!(
                ma3d_native_world6_body_states(
                    handle,
                    states.as_mut_ptr(),
                    states.len(),
                    &mut count
                ),
                STATUS_OK
            );
            assert_eq!(count, 2);
            // Lower box rests at y=0.5, upper stacked at y=1.5.
            assert!((states[1] - 0.5).abs() < 0.05, "y0={}", states[1]);
            assert!((states[16 + 1] - 1.5).abs() < 0.05, "y1={}", states[17]);
            assert_ne!(ma3d_native_world6_state_hash(handle), 0);
            let mut stats = [0i32; 6];
            assert_eq!(
                ma3d_native_world6_last_step_stats(handle, stats.as_mut_ptr()),
                STATUS_OK
            );
            assert!(stats[2] > 0, "contact points {stats:?}");
            // Buffer too small protocol.
            let mut tiny = [0.0f32; 4];
            assert_eq!(
                ma3d_native_world6_body_states(handle, tiny.as_mut_ptr(), 4, &mut count),
                STATUS_BUFFER_TOO_SMALL
            );
            assert_eq!(count, 2);
            // Impulse batch: kick the upper box sideways at a corner.
            let impulse = [1.0f32, 0.5, 2.0, 0.0, 2.0, 1.0, 0.0];
            assert_eq!(
                ma3d_native_world6_apply_impulses_batch(handle, impulse.as_ptr(), 1),
                STATUS_OK
            );
            assert_eq!(ma3d_native_world6_step_n(handle, 30), STATUS_OK);
            assert_eq!(ma3d_native_world6_remove_body(handle, 1), 1);
            assert_eq!(ma3d_native_world6_remove_body(handle, 1), 0);
            ma3d_native_world6_destroy(handle);
        }
    }

    #[test]
    fn world6_invalid_inputs() {
        assert!(ma3d_native_world6_create(0.0, -9.81, 0.0, 0.0).is_null());
        // SAFETY: null handles are handled.
        unsafe {
            assert_eq!(
                ma3d_native_world6_step_n(std::ptr::null_mut(), 1),
                STATUS_INVALID_ARGUMENT
            );
            ma3d_native_world6_destroy(std::ptr::null_mut());
        }
    }
}

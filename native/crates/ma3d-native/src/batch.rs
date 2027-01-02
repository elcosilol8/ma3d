//! Batch FFI surface (wave 8): the per-frame operations cross the
//! boundary once per batch, never per body — spawn N spheres from a
//! flat buffer, step N times, read every body state into a flat
//! buffer, plus sleeping control, step statistics and LZ4.
//!
//! Flat layouts (shared verbatim with the Kotlin bindings and the C
//! header):
//!
//! - spawn record, [`SPAWN_STRIDE`] floats:
//!   `x, y, z, vx, vy, vz, radius, mass, restitution, friction`
//! - body state record, `ma3d_physics::BODY_STATE_STRIDE` floats:
//!   `x, y, z, vx, vy, vz, radius, flags`
//!   (flags bit0 grounded, bit1 sleeping, bit2 removed)
//! - step stats, 6 ints: `candidate_pairs, resolved_pairs,
//!   awake_bodies, sleeping_bodies, islands, used_spatial_hash`

use super::{
    guard, physics_world, set_last_error, STATUS_BUFFER_TOO_SMALL, STATUS_DOMAIN_ERROR,
    STATUS_INVALID_ARGUMENT, STATUS_OK,
};
use std::ffi::c_void;

/// Floats per sphere spawn record.
pub const SPAWN_STRIDE: usize = 10;

/// Spawns `count` spheres from flat spawn records, writing their
/// ids to `out_ids` (capacity `count`). All-or-nothing: a bad
/// record spawns nothing. Returns a status code.
///
/// # Safety
/// `handle` live; `data` readable for `count * SPAWN_STRIDE`
/// floats; `out_ids` writable for `count` ints.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_add_spheres_batch(
    handle: *mut c_void,
    data: *const f32,
    count: usize,
    out_ids: *mut i32,
) -> i32 {
    guard(|| {
        if count > 0 && (data.is_null() || out_ids.is_null()) {
            set_last_error("null spawn batch buffer");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { physics_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        // SAFETY: caller contract above.
        let flat = unsafe { std::slice::from_raw_parts(data, count * SPAWN_STRIDE) };
        let spawns: Vec<ma3d_physics::SphereSpawn> = flat
            .chunks_exact(SPAWN_STRIDE)
            .map(|record| ma3d_physics::SphereSpawn {
                position: ma3d_physics::Vec3::new(record[0], record[1], record[2]),
                radius: record[6],
                params: ma3d_physics::world::BodyParams {
                    velocity: ma3d_physics::Vec3::new(record[3], record[4], record[5]),
                    mass: record[7],
                    restitution: record[8],
                    friction: record[9],
                    ..ma3d_physics::world::BodyParams::default()
                },
            })
            .collect();
        match world.add_spheres(&spawns) {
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

/// Advances the world by `count` fixed steps in one crossing.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_step_n(handle: *mut c_void, count: u32) -> i32 {
    guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { physics_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        world.step_n(count);
        STATUS_OK
    })
}

/// Writes every body's flat state record into `out`
/// (`capacity_floats` floats). `out_body_count` always receives the
/// body count; when the buffer is too small the status is
/// `STATUS_BUFFER_TOO_SMALL` and nothing is written beyond it.
///
/// # Safety
/// `handle` live; `out` writable for `capacity_floats` floats;
/// `out_body_count` writable or null.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_body_states(
    handle: *mut c_void,
    out: *mut f32,
    capacity_floats: usize,
    out_body_count: *mut i32,
) -> i32 {
    guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { physics_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        let mut flat = Vec::new();
        let count = world.body_states_flat(&mut flat);
        if !out_body_count.is_null() {
            // SAFETY: caller contract above.
            unsafe { *out_body_count = count as i32 };
        }
        if flat.len() > capacity_floats {
            set_last_error(format!(
                "body states need {} floats, capacity {capacity_floats}",
                flat.len()
            ));
            return STATUS_BUFFER_TOO_SMALL;
        }
        if !flat.is_empty() {
            if out.is_null() {
                set_last_error("null body states output");
                return STATUS_INVALID_ARGUMENT;
            }
            // SAFETY: caller contract above.
            unsafe { std::ptr::copy_nonoverlapping(flat.as_ptr(), out, flat.len()) };
        }
        STATUS_OK
    })
}

/// Configures sleeping (opt-in; disabled by default). Disabling
/// wakes every body.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_set_sleeping(
    handle: *mut c_void,
    enabled: i32,
    linear_speed_threshold: f32,
    time_to_sleep: f32,
    wake_impact_speed: f32,
) -> i32 {
    guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { physics_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        let config = ma3d_physics::SleepConfig {
            enabled: enabled != 0,
            linear_speed_threshold,
            time_to_sleep,
            wake_impact_speed,
        };
        match world.set_sleep_config(config) {
            Ok(()) => STATUS_OK,
            Err(error) => {
                set_last_error(error.to_string());
                STATUS_DOMAIN_ERROR
            }
        }
    })
}

/// Wakes a body and its contact island. Returns 1 when the body
/// exists, 0 otherwise, negative status on bad handle.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_wake_body(handle: *mut c_void, body_id: i32) -> i32 {
    let mut result = 0;
    let status = guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { physics_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        result = i32::from(world.wake_body(body_id));
        STATUS_OK
    });
    if status == STATUS_OK {
        result
    } else {
        -status
    }
}

/// Writes the last step's statistics as 6 ints (see module docs).
///
/// # Safety
/// `handle` live; `out` writable for 6 ints.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_last_step_stats(
    handle: *mut c_void,
    out: *mut i32,
) -> i32 {
    guard(|| {
        if out.is_null() {
            set_last_error("null step stats output");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { physics_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        let stats = world.last_step_stats();
        let values = [
            stats.candidate_pairs as i32,
            stats.resolved_pairs as i32,
            stats.awake_bodies as i32,
            stats.sleeping_bodies as i32,
            stats.islands as i32,
            i32::from(stats.used_spatial_hash),
        ];
        // SAFETY: caller contract above.
        unsafe { std::ptr::copy_nonoverlapping(values.as_ptr(), out, values.len()) };
        STATUS_OK
    })
}

/// LZ4-framed compression (4-byte length + LZ4 block) into a caller
/// buffer. `out_len` receives the written (or needed) size.
///
/// # Safety
/// `data` readable for `len` bytes; `out` writable for `capacity`
/// bytes; `out_len` writable or null.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_lz4_compress(
    data: *const u8,
    len: usize,
    out: *mut u8,
    capacity: usize,
    out_len: *mut usize,
) -> i32 {
    guard(|| {
        if len > 0 && data.is_null() {
            set_last_error("null lz4 input");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let input = unsafe { std::slice::from_raw_parts(data, len) };
        let packed = ma3d_codecs::lz4::compress_framed(input);
        write_bytes(&packed, out, capacity, out_len)
    })
}

/// Inverse of [`ma3d_native_lz4_compress`].
///
/// # Safety
/// Same buffer contract as [`ma3d_native_lz4_compress`].
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_lz4_decompress(
    data: *const u8,
    len: usize,
    out: *mut u8,
    capacity: usize,
    out_len: *mut usize,
) -> i32 {
    guard(|| {
        if len > 0 && data.is_null() {
            set_last_error("null lz4 input");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let input = unsafe { std::slice::from_raw_parts(data, len) };
        match ma3d_codecs::lz4::decompress_framed(input) {
            Ok(restored) => write_bytes(&restored, out, capacity, out_len),
            Err(error) => {
                set_last_error(error.to_string());
                STATUS_DOMAIN_ERROR
            }
        }
    })
}

fn write_bytes(bytes: &[u8], out: *mut u8, capacity: usize, out_len: *mut usize) -> i32 {
    if !out_len.is_null() {
        // SAFETY: caller contract of the public entry points.
        unsafe { *out_len = bytes.len() };
    }
    if bytes.len() > capacity {
        set_last_error(format!(
            "output needs {} bytes, capacity {capacity}",
            bytes.len()
        ));
        return STATUS_BUFFER_TOO_SMALL;
    }
    if !bytes.is_empty() {
        if out.is_null() {
            set_last_error("null output buffer");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract of the public entry points.
        unsafe { std::ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len()) };
    }
    STATUS_OK
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn batch_spawn_step_states_and_stats() {
        let handle = super::super::ma3d_native_physics_create(0.0, -9.81, 0.0, 1.0 / 60.0);
        assert!(!handle.is_null());
        // SAFETY: handle from create above; buffers sized per docs.
        unsafe {
            let plane = super::super::ma3d_native_physics_add_static_plane(
                handle, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0,
            );
            assert_eq!(plane, 0);
            let mut data = Vec::new();
            for i in 0..200 {
                data.extend_from_slice(&[
                    (i % 20) as f32 * 1.05,
                    1.0 + (i / 20) as f32 * 1.05,
                    0.0,
                    0.0,
                    0.0,
                    0.0,
                    0.5,
                    1.0,
                    0.0,
                    0.5,
                ]);
            }
            let mut ids = vec![-1i32; 200];
            let status =
                ma3d_native_physics_add_spheres_batch(handle, data.as_ptr(), 200, ids.as_mut_ptr());
            assert_eq!(status, STATUS_OK);
            assert_eq!(ids[0], 0);
            assert_eq!(ids[199], 199);
            assert_eq!(
                ma3d_native_physics_set_sleeping(handle, 1, 0.08, 0.5, 1.0),
                STATUS_OK
            );
            assert_eq!(ma3d_native_physics_step_n(handle, 120), STATUS_OK);
            let mut states = vec![0.0f32; 200 * ma3d_physics::BODY_STATE_STRIDE];
            let mut count = 0i32;
            let status = ma3d_native_physics_body_states(
                handle,
                states.as_mut_ptr(),
                states.len(),
                &mut count,
            );
            assert_eq!(status, STATUS_OK);
            assert_eq!(count, 200);
            assert!(states[1] >= 0.4, "body 0 y={}", states[1]);
            // Too-small buffer reports needed count.
            let status =
                ma3d_native_physics_body_states(handle, states.as_mut_ptr(), 8, &mut count);
            assert_eq!(status, STATUS_BUFFER_TOO_SMALL);
            assert_eq!(count, 200);
            let mut stats = [0i32; 6];
            assert_eq!(
                ma3d_native_physics_last_step_stats(handle, stats.as_mut_ptr()),
                STATUS_OK
            );
            // Either the spatial hash ran, or the pile fell asleep
            // and the step took the no-broadphase fast path.
            assert!(
                stats[5] == 1 || stats[3] == 200,
                "stats {stats:?}: expected spatial hash or full sleep"
            );
            assert!(stats[0] < 200 * 199 / 2);
            assert_eq!(ma3d_native_physics_wake_body(handle, 0), 1);
            assert_eq!(ma3d_native_physics_wake_body(handle, 9999), 0);
            super::super::ma3d_native_physics_destroy(handle);
        }
    }

    #[test]
    fn lz4_round_trip_through_ffi() {
        let input: Vec<u8> = b"Ma3d native batch "
            .iter()
            .copied()
            .cycle()
            .take(5000)
            .collect();
        let mut packed = vec![0u8; input.len() + 64];
        let mut packed_len = 0usize;
        // SAFETY: buffers sized as declared.
        unsafe {
            let status = ma3d_native_lz4_compress(
                input.as_ptr(),
                input.len(),
                packed.as_mut_ptr(),
                packed.len(),
                &mut packed_len,
            );
            assert_eq!(status, STATUS_OK);
            assert!(packed_len < input.len());
            let mut restored = vec![0u8; input.len()];
            let mut restored_len = 0usize;
            let status = ma3d_native_lz4_decompress(
                packed.as_ptr(),
                packed_len,
                restored.as_mut_ptr(),
                restored.len(),
                &mut restored_len,
            );
            assert_eq!(status, STATUS_OK);
            assert_eq!(restored_len, input.len());
            assert_eq!(restored, input);
            // Corrupt input is a domain error, not a crash.
            let status = ma3d_native_lz4_decompress(
                packed.as_ptr(),
                6,
                restored.as_mut_ptr(),
                restored.len(),
                &mut restored_len,
            );
            assert_eq!(status, STATUS_DOMAIN_ERROR);
        }
    }
}

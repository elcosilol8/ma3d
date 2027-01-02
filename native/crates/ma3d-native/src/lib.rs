//! FFI boundary of the Ma3d native core: a stable C ABI plus a raw
//! JNI shim, following the exact pattern the Rotlang AOT export
//! already ships (`docs/aot-pipeline.md`, `AotFfi.kt`):
//!
//! - no `jni` crate, no JNA, no Panama preview API — the JNI shim
//!   reads function pointers from the `JNIEnv` table by their stable
//!   indices (verified against `jni.h`: `NewStringUTF` 167,
//!   `GetArrayLength` 171, `NewByteArray` 176, `NewIntArray` 179,
//!   `GetByteArrayRegion` 200, `GetFloatArrayRegion` 205,
//!   `SetByteArrayRegion` 208, `SetIntArrayRegion` 211,
//!   `SetFloatArrayRegion` 213, `GetStringUTFLength` 168,
//!   `GetStringUTFChars` 169, `ReleaseStringUTFChars` 170);
//! - errors cross as typed status codes plus a last-error text
//!   buffer, never as Rust panics (every entry point is wrapped in
//!   `catch_unwind`) and never as Kotlin exceptions;
//! - batch APIs take flat buffers (ids + bounds, sample blocks) so
//!   per-entity/per-sample JNI transitions never happen in hot loops;
//! - opaque handles own Rust state (biquad, physics world, ECS
//!   world); Kotlin wrappers close them deterministically.
//!
//! The same `cdylib` loads on desktop JVM (`System.load`) and
//! Android/ART (`System.loadLibrary` from `jniLibs`), and the C ABI
//! serves non-JVM hosts (dedicated server, tools, tests).
//! Header: `native/include/ma3d_native.h`. Kotlin side:
//! `native/kotlin-bindings/` (`dev.ma3d.nativecore.NativeCore`).

pub mod batch;
pub mod jni;
pub mod world6;

use ma3d_physics::Broadphase;
use std::cell::RefCell;
use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};

/// ABI version of this library. Bump on any breaking C ABI change;
/// the Kotlin loader refuses mismatched libraries.
pub const ABI_VERSION: i32 = 1;

/// Status: success.
pub const STATUS_OK: i32 = 0;
/// Status: invalid argument (null pointer, bad enum, bad sizes).
pub const STATUS_INVALID_ARGUMENT: i32 = 1;
/// Status: output buffer too small; `out_len` holds the needed size.
pub const STATUS_BUFFER_TOO_SMALL: i32 = 2;
/// Status: codec/domain error; see last-error text.
pub const STATUS_DOMAIN_ERROR: i32 = 3;
/// Status: a Rust panic was caught at the boundary (a bug).
pub const STATUS_PANIC: i32 = 4;

thread_local! {
    static LAST_ERROR: RefCell<String> = const { RefCell::new(String::new()) };
}

pub(crate) fn set_last_error(text: impl Into<String>) {
    LAST_ERROR.with(|cell| *cell.borrow_mut() = text.into());
}

pub(crate) fn last_error_text() -> String {
    LAST_ERROR.with(|cell| cell.borrow().clone())
}

/// Runs `body` catching panics; maps the outcome to a status code.
pub(crate) fn guard<F: FnOnce() -> i32>(body: F) -> i32 {
    if let Ok(status) = catch_unwind(AssertUnwindSafe(body)) {
        status
    } else {
        set_last_error("panic in ma3d native core");
        STATUS_PANIC
    }
}

/// Writes `bytes` into a caller buffer with NUL termination when it
/// fits; returns bytes needed excluding the terminator (AOT pattern).
pub(crate) unsafe fn write_c_string(text: &str, buffer: *mut u8, capacity: usize) -> i32 {
    let needed = text.len();
    if !buffer.is_null() && capacity > 0 {
        let copy = needed.min(capacity - 1);
        // SAFETY: caller guarantees buffer holds `capacity` bytes.
        unsafe {
            std::ptr::copy_nonoverlapping(text.as_ptr(), buffer, copy);
            *buffer.add(copy) = 0;
        }
    }
    needed as i32
}

/// Copies `data` to `out` honouring the needed-size protocol.
pub(crate) unsafe fn write_bytes(
    data: &[u8],
    out: *mut u8,
    out_capacity: usize,
    out_len: *mut usize,
) -> i32 {
    if !out_len.is_null() {
        // SAFETY: caller guarantees out_len is writable when non-null.
        unsafe { *out_len = data.len() };
    }
    if data.len() > out_capacity {
        set_last_error(format!(
            "output buffer too small: need {} bytes, capacity {out_capacity}",
            data.len()
        ));
        return STATUS_BUFFER_TOO_SMALL;
    }
    if !data.is_empty() {
        if out.is_null() {
            set_last_error("null output buffer");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller guarantees out holds out_capacity bytes.
        unsafe { std::ptr::copy_nonoverlapping(data.as_ptr(), out, data.len()) };
    }
    STATUS_OK
}

/// # Safety
/// `ptr` must be null or point to `len` readable bytes.
pub(crate) unsafe fn slice_from<'a>(ptr: *const u8, len: usize) -> Option<&'a [u8]> {
    if len == 0 {
        return Some(&[]);
    }
    if ptr.is_null() {
        return None;
    }
    // SAFETY: caller contract above.
    Some(unsafe { std::slice::from_raw_parts(ptr, len) })
}

/// ABI version of this library (currently 1).
#[no_mangle]
pub extern "C" fn ma3d_native_abi_version() -> i32 {
    ABI_VERSION
}

/// Copies the last error text into `buffer`; returns bytes needed
/// (excluding NUL). Thread-local: read it on the failing thread.
///
/// # Safety
/// `buffer` must be null or point to `capacity` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_last_error(buffer: *mut u8, capacity: usize) -> i32 {
    let text = last_error_text();
    // SAFETY: caller contract above.
    unsafe { write_c_string(&text, buffer, capacity) }
}

/// CRC-32 (IEEE) of a byte buffer; identical to Kotlin `Checksums`.
///
/// # Safety
/// `data` must be null only when `len` is 0, else readable for `len`.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_crc32(data: *const u8, len: usize) -> u32 {
    // SAFETY: caller contract above.
    match unsafe { slice_from(data, len) } {
        Some(bytes) => ma3d_codecs::checksums::crc32(bytes),
        None => 0,
    }
}

/// Adler-32 of a byte buffer.
///
/// # Safety
/// Same contract as [`ma3d_native_crc32`].
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_adler32(data: *const u8, len: usize) -> u32 {
    // SAFETY: caller contract above.
    match unsafe { slice_from(data, len) } {
        Some(bytes) => ma3d_codecs::checksums::adler32(bytes),
        None => 0,
    }
}

/// FNV-1a 64-bit of a byte buffer.
///
/// # Safety
/// Same contract as [`ma3d_native_crc32`].
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_fnv1a64(data: *const u8, len: usize) -> u64 {
    // SAFETY: caller contract above.
    match unsafe { slice_from(data, len) } {
        Some(bytes) => ma3d_codecs::checksums::fnv1a64(bytes),
        None => 0,
    }
}

/// Compresses into an M3DZ container (byte-identical to Kotlin
/// `Ma3dDeflate.compress`). Needed-size protocol via `out_len`.
///
/// # Safety
/// Pointers must follow the buffer contracts in the header.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_deflate_compress(
    input: *const u8,
    input_len: usize,
    out: *mut u8,
    out_capacity: usize,
    out_len: *mut usize,
) -> i32 {
    guard(|| {
        // SAFETY: caller contract above.
        let Some(bytes) = (unsafe { slice_from(input, input_len) }) else {
            set_last_error("null input buffer");
            return STATUS_INVALID_ARGUMENT;
        };
        let packed = ma3d_codecs::compress(bytes);
        // SAFETY: caller contract above.
        unsafe { write_bytes(&packed, out, out_capacity, out_len) }
    })
}

/// Decompresses an M3DZ container, verifying size and CRC-32.
///
/// # Safety
/// Pointers must follow the buffer contracts in the header.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_deflate_decompress(
    input: *const u8,
    input_len: usize,
    out: *mut u8,
    out_capacity: usize,
    out_len: *mut usize,
) -> i32 {
    guard(|| {
        // SAFETY: caller contract above.
        let Some(bytes) = (unsafe { slice_from(input, input_len) }) else {
            set_last_error("null input buffer");
            return STATUS_INVALID_ARGUMENT;
        };
        match ma3d_codecs::decompress(bytes) {
            // SAFETY: caller contract above.
            Ok(data) => unsafe { write_bytes(&data, out, out_capacity, out_len) },
            Err(error) => {
                set_last_error(error.to_string());
                STATUS_DOMAIN_ERROR
            }
        }
    })
}

/// Broadphase pairs over flat buffers: `ids[count]`,
/// `bounds[count * 6]` as (minX, minY, minZ, maxX, maxY, maxZ).
/// Strategy: 0 brute force, 1 sweep-and-prune (X), 2 uniform grid
/// (`cell_size`). Output pairs are `out_pairs[pair_count * 2]`
/// sorted, `first < second`. Needed-size protocol via
/// `out_pair_count` (in pairs, not ints).
///
/// # Safety
/// Pointers must follow the buffer contracts in the header.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_broadphase_pairs(
    ids: *const i32,
    bounds: *const f32,
    count: usize,
    strategy: i32,
    cell_size: f32,
    out_pairs: *mut i32,
    out_capacity_pairs: usize,
    out_pair_count: *mut usize,
) -> i32 {
    guard(|| {
        if count > 0 && (ids.is_null() || bounds.is_null()) {
            set_last_error("null broadphase input");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let ids = if count == 0 {
            &[]
        } else {
            unsafe { std::slice::from_raw_parts(ids, count) }
        };
        // SAFETY: caller contract above.
        let bounds = if count == 0 {
            &[]
        } else {
            unsafe { std::slice::from_raw_parts(bounds, count * 6) }
        };
        let mut entries = Vec::with_capacity(count);
        for i in 0..count {
            let b = &bounds[i * 6..i * 6 + 6];
            let aabb = ma3d_physics::Aabb::from_min_max_unchecked(
                ma3d_physics::Vec3::new(b[0], b[1], b[2]),
                ma3d_physics::Vec3::new(b[3], b[4], b[5]),
            );
            match ma3d_physics::BroadphaseEntry::new(ids[i], aabb) {
                Ok(entry) => entries.push(entry),
                Err(error) => {
                    set_last_error(error.to_string());
                    return STATUS_INVALID_ARGUMENT;
                }
            }
        }
        let pairs = match strategy {
            0 => ma3d_physics::BruteForceBroadphase.pairs(&entries),
            1 => ma3d_physics::SweepAndPrune::default().pairs(&entries),
            2 => match ma3d_physics::UniformGrid::new(cell_size) {
                Ok(grid) => grid.pairs(&entries),
                Err(error) => {
                    set_last_error(error.to_string());
                    return STATUS_INVALID_ARGUMENT;
                }
            },
            _ => {
                set_last_error(format!("unknown broadphase strategy {strategy}"));
                return STATUS_INVALID_ARGUMENT;
            }
        };
        let pairs = match pairs {
            Ok(pairs) => pairs,
            Err(error) => {
                set_last_error(error.to_string());
                return STATUS_DOMAIN_ERROR;
            }
        };
        if !out_pair_count.is_null() {
            // SAFETY: caller guarantees writable when non-null.
            unsafe { *out_pair_count = pairs.len() };
        }
        if pairs.len() > out_capacity_pairs {
            set_last_error("broadphase output buffer too small");
            return STATUS_BUFFER_TOO_SMALL;
        }
        if !pairs.is_empty() {
            if out_pairs.is_null() {
                set_last_error("null broadphase output");
                return STATUS_INVALID_ARGUMENT;
            }
            for (i, pair) in pairs.iter().enumerate() {
                // SAFETY: capacity checked above.
                unsafe {
                    *out_pairs.add(i * 2) = pair.first;
                    *out_pairs.add(i * 2 + 1) = pair.second;
                }
            }
        }
        STATUS_OK
    })
}

/// Creates a biquad handle. Type ids match
/// `ma3d_audio_dsp::BiquadType::id`. Null on invalid type.
#[no_mangle]
pub extern "C" fn ma3d_native_biquad_create(
    filter_type: i32,
    frequency_hz: f64,
    q: f64,
    gain_db: f64,
    sample_rate: i32,
) -> *mut c_void {
    let Some(kind) = ma3d_audio_dsp::BiquadType::from_id(filter_type) else {
        set_last_error(format!("unknown biquad type {filter_type}"));
        return std::ptr::null_mut();
    };
    if sample_rate <= 0 {
        set_last_error("sample_rate must be positive");
        return std::ptr::null_mut();
    }
    let biquad = Box::new(ma3d_audio_dsp::Biquad::new(
        kind,
        frequency_hz,
        q,
        gain_db,
        sample_rate,
    ));
    Box::into_raw(biquad).cast::<c_void>()
}

/// Destroys a biquad handle (null is a no-op). Destroying twice is
/// undefined behaviour; the Kotlin wrapper guards with a closed flag.
///
/// # Safety
/// `handle` must come from [`ma3d_native_biquad_create`] and not
/// have been destroyed.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_biquad_destroy(handle: *mut c_void) {
    if !handle.is_null() {
        // SAFETY: caller contract above.
        unsafe { drop(Box::from_raw(handle.cast::<ma3d_audio_dsp::Biquad>())) };
    }
}

/// Processes a sample block in place.
///
/// # Safety
/// `handle` must be live; `buffer` writable for `len` floats.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_biquad_process_block(
    handle: *mut c_void,
    buffer: *mut f32,
    len: usize,
) -> i32 {
    guard(|| {
        if handle.is_null() || (len > 0 && buffer.is_null()) {
            set_last_error("null biquad handle or buffer");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let biquad = unsafe { &mut *handle.cast::<ma3d_audio_dsp::Biquad>() };
        // SAFETY: caller contract above.
        let samples = unsafe { std::slice::from_raw_parts_mut(buffer, len) };
        biquad.process_block(samples);
        STATUS_OK
    })
}

/// Resets biquad state (keeps coefficients).
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_biquad_reset(handle: *mut c_void) -> i32 {
    guard(|| {
        if handle.is_null() {
            set_last_error("null biquad handle");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        unsafe { (*handle.cast::<ma3d_audio_dsp::Biquad>()).reset() };
        STATUS_OK
    })
}

/// Creates a physics world handle; null on invalid parameters.
#[no_mangle]
pub extern "C" fn ma3d_native_physics_create(
    gravity_x: f32,
    gravity_y: f32,
    gravity_z: f32,
    fixed_time_step: f32,
) -> *mut c_void {
    match ma3d_physics::PhysicsWorld::new(
        ma3d_physics::Vec3::new(gravity_x, gravity_y, gravity_z),
        fixed_time_step,
    ) {
        Ok(world) => Box::into_raw(Box::new(world)).cast::<c_void>(),
        Err(error) => {
            set_last_error(error.to_string());
            std::ptr::null_mut()
        }
    }
}

/// Destroys a physics world handle (null is a no-op).
///
/// # Safety
/// `handle` must come from [`ma3d_native_physics_create`].
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_destroy(handle: *mut c_void) {
    if !handle.is_null() {
        // SAFETY: caller contract above.
        unsafe { drop(Box::from_raw(handle.cast::<ma3d_physics::PhysicsWorld>())) };
    }
}

pub(crate) unsafe fn physics_world<'a>(
    handle: *mut c_void,
) -> Option<&'a mut ma3d_physics::PhysicsWorld> {
    if handle.is_null() {
        set_last_error("null physics handle");
        return None;
    }
    // SAFETY: caller guarantees a live physics handle.
    Some(unsafe { &mut *handle.cast::<ma3d_physics::PhysicsWorld>() })
}

/// Adds a sphere body; returns its id or -1 on error.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_add_sphere(
    handle: *mut c_void,
    x: f32,
    y: f32,
    z: f32,
    radius: f32,
    mass: f32,
    restitution: f32,
    friction: f32,
) -> i32 {
    let mut result = -1;
    let status = guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { physics_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        let params = ma3d_physics::world::BodyParams {
            mass,
            restitution,
            friction,
            ..ma3d_physics::world::BodyParams::default()
        };
        match world.add_sphere(ma3d_physics::Vec3::new(x, y, z), radius, params) {
            Ok(id) => {
                result = id;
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

/// Adds a static plane; returns its static index or -1 on error.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_add_static_plane(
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
        let Some(world) = (unsafe { physics_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        let plane = match ma3d_physics::Plane::new(
            ma3d_physics::Vec3::new(normal_x, normal_y, normal_z),
            distance,
        ) {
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

/// Advances the world by one fixed step.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_step(handle: *mut c_void) -> i32 {
    guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { physics_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        world.step();
        STATUS_OK
    })
}

/// Writes body position (3 floats) and velocity (3 floats) to `out`.
///
/// # Safety
/// `handle` live; `out` writable for 6 floats.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_body_state(
    handle: *mut c_void,
    body_id: i32,
    out: *mut f32,
) -> i32 {
    guard(|| {
        if out.is_null() {
            set_last_error("null body state output");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { physics_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        let Some(body) = world.body(body_id) else {
            set_last_error(format!("no body with id {body_id}"));
            return STATUS_DOMAIN_ERROR;
        };
        let values = [
            body.position.x,
            body.position.y,
            body.position.z,
            body.velocity.x,
            body.velocity.y,
            body.velocity.z,
        ];
        // SAFETY: caller contract above.
        unsafe { std::ptr::copy_nonoverlapping(values.as_ptr(), out, 6) };
        STATUS_OK
    })
}

/// Deterministic state hash (Kotlin `PhysicsWorld.stateHash` bits).
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_physics_state_hash(handle: *mut c_void) -> u64 {
    // SAFETY: caller contract above.
    match unsafe { physics_world(handle) } {
        Some(world) => world.state_hash(),
        None => 0,
    }
}

/// Creates an ECS world handle.
#[no_mangle]
pub extern "C" fn ma3d_native_ecs_create() -> *mut c_void {
    Box::into_raw(Box::new(ma3d_core_ecs::World::new())).cast::<c_void>()
}

/// Destroys an ECS world handle (null is a no-op).
///
/// # Safety
/// `handle` must come from [`ma3d_native_ecs_create`].
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_ecs_destroy(handle: *mut c_void) {
    if !handle.is_null() {
        // SAFETY: caller contract above.
        unsafe { drop(Box::from_raw(handle.cast::<ma3d_core_ecs::World>())) };
    }
}

pub(crate) unsafe fn ecs_world<'a>(handle: *mut c_void) -> Option<&'a mut ma3d_core_ecs::World> {
    if handle.is_null() {
        set_last_error("null ecs handle");
        return None;
    }
    // SAFETY: caller guarantees a live ECS handle.
    Some(unsafe { &mut *handle.cast::<ma3d_core_ecs::World>() })
}

/// Registers a component type by name; returns its id or -1.
/// Register in qualified-name order for Kotlin archetype parity.
///
/// # Safety
/// `handle` live; `name` readable for `name_len` bytes (UTF-8).
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_ecs_register_component(
    handle: *mut c_void,
    name: *const u8,
    name_len: usize,
    size: usize,
) -> i32 {
    let mut result = -1;
    let status = guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { ecs_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        // SAFETY: caller contract above.
        let Some(name_bytes) = (unsafe { slice_from(name, name_len) }) else {
            set_last_error("null component name");
            return STATUS_INVALID_ARGUMENT;
        };
        let Ok(name) = std::str::from_utf8(name_bytes) else {
            set_last_error("component name is not utf-8");
            return STATUS_INVALID_ARGUMENT;
        };
        match world.register_component(name, size) {
            Ok(id) => {
                result = id.0 as i32;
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

/// Creates an entity with no components; returns its index or -1.
/// Add components with [`ma3d_native_ecs_set_component`].
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_ecs_create_entity(handle: *mut c_void) -> i32 {
    let mut result = -1;
    let status = guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { ecs_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        match world.create_entity(&[]) {
            Ok(entity) => {
                result = entity.0 as i32;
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

/// Sets (adds or replaces) one component's bytes on an entity.
///
/// # Safety
/// `handle` live; `data` readable for `data_len` bytes.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_ecs_set_component(
    handle: *mut c_void,
    entity: i32,
    component: i32,
    data: *const u8,
    data_len: usize,
) -> i32 {
    guard(|| {
        if entity < 0 || component < 0 {
            set_last_error("negative entity/component");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { ecs_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        // SAFETY: caller contract above.
        let Some(bytes) = (unsafe { slice_from(data, data_len) }) else {
            set_last_error("null component data");
            return STATUS_INVALID_ARGUMENT;
        };
        match world.set(
            ma3d_core_ecs::Entity(entity as u32),
            ma3d_core_ecs::ComponentId(component as u32),
            bytes,
        ) {
            Ok(()) => STATUS_OK,
            Err(error) => {
                set_last_error(error.to_string());
                STATUS_DOMAIN_ERROR
            }
        }
    })
}

/// Copies one component's bytes out (needed-size protocol).
/// `STATUS_DOMAIN_ERROR` when the entity lacks the component.
///
/// # Safety
/// `handle` live; output pointers follow the header contracts.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_ecs_get_component(
    handle: *mut c_void,
    entity: i32,
    component: i32,
    out: *mut u8,
    out_capacity: usize,
    out_len: *mut usize,
) -> i32 {
    guard(|| {
        if entity < 0 || component < 0 {
            set_last_error("negative entity/component");
            return STATUS_INVALID_ARGUMENT;
        }
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { ecs_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        if let Some(bytes) = world.get(
            ma3d_core_ecs::Entity(entity as u32),
            ma3d_core_ecs::ComponentId(component as u32),
        ) {
            // SAFETY: caller contract above.
            unsafe { write_bytes(bytes, out, out_capacity, out_len) }
        } else {
            set_last_error("entity does not have that component");
            STATUS_DOMAIN_ERROR
        }
    })
}

/// Destroys an entity; 1 when it was alive, 0 otherwise, -1 on error.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_ecs_destroy_entity(handle: *mut c_void, entity: i32) -> i32 {
    if entity < 0 {
        return -1;
    }
    // SAFETY: caller contract above.
    match unsafe { ecs_world(handle) } {
        Some(world) => i32::from(world.destroy_entity(ma3d_core_ecs::Entity(entity as u32))),
        None => -1,
    }
}

/// Alive entity count, or -1 on error.
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_ecs_entity_count(handle: *mut c_void) -> i32 {
    // SAFETY: caller contract above.
    match unsafe { ecs_world(handle) } {
        Some(world) => world.entity_count() as i32,
        None => -1,
    }
}

/// Advances the world tick (change-tracking clock).
///
/// # Safety
/// `handle` must be live.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_ecs_advance_tick(handle: *mut c_void) -> i32 {
    guard(|| {
        // SAFETY: caller contract above.
        let Some(world) = (unsafe { ecs_world(handle) }) else {
            return STATUS_INVALID_ARGUMENT;
        };
        world.advance_tick();
        STATUS_OK
    })
}

/// Reed-Solomon parity over flat shards: input is
/// `data_shards * shard_size` bytes, output `parity_shards *
/// shard_size` bytes (needed-size protocol via `out_len`).
///
/// # Safety
/// Pointers must follow the buffer contracts in the header.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_reed_solomon_parity(
    data: *const u8,
    data_shards: usize,
    parity_shards: usize,
    shard_size: usize,
    out: *mut u8,
    out_capacity: usize,
    out_len: *mut usize,
) -> i32 {
    guard(|| {
        let input_len = data_shards.saturating_mul(shard_size);
        // SAFETY: caller contract above.
        let Some(bytes) = (unsafe { slice_from(data, input_len) }) else {
            set_last_error("null reed-solomon input");
            return STATUS_INVALID_ARGUMENT;
        };
        let codec = match ma3d_net::ReedSolomon::new(data_shards, parity_shards) {
            Ok(codec) => codec,
            Err(error) => {
                set_last_error(error.to_string());
                return STATUS_INVALID_ARGUMENT;
            }
        };
        let shards: Vec<Vec<u8>> = (0..data_shards)
            .map(|i| bytes[i * shard_size..(i + 1) * shard_size].to_vec())
            .collect();
        match codec.encode_parity(&shards) {
            Ok(parity) => {
                let flat: Vec<u8> = parity.into_iter().flatten().collect();
                // SAFETY: caller contract above.
                unsafe { write_bytes(&flat, out, out_capacity, out_len) }
            }
            Err(error) => {
                set_last_error(error.to_string());
                STATUS_DOMAIN_ERROR
            }
        }
    })
}

/// Deterministic work partitioning: writes `range_count` ranges as
/// (start, endExclusive) int pairs. Strategy: 0 static, 1 guided,
/// 2 fixed (`fixed_chunk_size`). Needed-size protocol via
/// `out_range_count` (in ranges).
///
/// # Safety
/// `out_ranges` writable for `out_capacity_ranges * 2` ints.
#[no_mangle]
pub unsafe extern "C" fn ma3d_native_partition(
    item_count: i32,
    lane_count: i32,
    strategy: i32,
    fixed_chunk_size: i32,
    out_ranges: *mut i32,
    out_capacity_ranges: usize,
    out_range_count: *mut usize,
) -> i32 {
    guard(|| {
        let strategy = match strategy {
            0 => ma3d_jobs::PartitionStrategy::Static,
            1 => ma3d_jobs::PartitionStrategy::Guided,
            2 => ma3d_jobs::PartitionStrategy::Fixed,
            _ => {
                set_last_error(format!("unknown partition strategy {strategy}"));
                return STATUS_INVALID_ARGUMENT;
            }
        };
        let ranges = match ma3d_jobs::WorkPartitioner::partition(
            item_count,
            lane_count,
            strategy,
            fixed_chunk_size,
        ) {
            Ok(ranges) => ranges,
            Err(error) => {
                set_last_error(error.to_string());
                return STATUS_INVALID_ARGUMENT;
            }
        };
        if !out_range_count.is_null() {
            // SAFETY: caller guarantees writable when non-null.
            unsafe { *out_range_count = ranges.len() };
        }
        if ranges.len() > out_capacity_ranges {
            set_last_error("partition output buffer too small");
            return STATUS_BUFFER_TOO_SMALL;
        }
        if !ranges.is_empty() {
            if out_ranges.is_null() {
                set_last_error("null partition output");
                return STATUS_INVALID_ARGUMENT;
            }
            for (i, range) in ranges.iter().enumerate() {
                // SAFETY: capacity checked above.
                unsafe {
                    *out_ranges.add(i * 2) = range.start;
                    *out_ranges.add(i * 2 + 1) = range.end_exclusive;
                }
            }
        }
        STATUS_OK
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn abi_version_and_last_error() {
        assert_eq!(ma3d_native_abi_version(), 1);
        set_last_error("test error");
        let mut buffer = [0u8; 64];
        // SAFETY: buffer is writable for its length.
        let needed = unsafe { ma3d_native_last_error(buffer.as_mut_ptr(), buffer.len()) };
        assert_eq!(needed, 10);
        assert_eq!(&buffer[..10], b"test error");
        assert_eq!(buffer[10], 0);
    }

    #[test]
    fn checksums_and_deflate_round_trip_via_c_abi() {
        let data = b"hello native core hello native core";
        // SAFETY: data is readable for its length.
        unsafe {
            assert_eq!(
                ma3d_native_crc32(data.as_ptr(), data.len()),
                ma3d_codecs::checksums::crc32(data)
            );
            let mut out_len = 0usize;
            let status = ma3d_native_deflate_compress(
                data.as_ptr(),
                data.len(),
                std::ptr::null_mut(),
                0,
                &mut out_len,
            );
            assert_eq!(status, STATUS_BUFFER_TOO_SMALL);
            let mut packed = vec![0u8; out_len];
            let status = ma3d_native_deflate_compress(
                data.as_ptr(),
                data.len(),
                packed.as_mut_ptr(),
                packed.len(),
                &mut out_len,
            );
            assert_eq!(status, STATUS_OK);
            let mut back = vec![0u8; data.len()];
            let mut back_len = 0usize;
            let status = ma3d_native_deflate_decompress(
                packed.as_ptr(),
                out_len,
                back.as_mut_ptr(),
                back.len(),
                &mut back_len,
            );
            assert_eq!(status, STATUS_OK);
            assert_eq!(&back[..back_len], data);
            // Corrupt input is a typed domain error, not a crash.
            let status = ma3d_native_deflate_decompress(
                b"junk".as_ptr(),
                4,
                back.as_mut_ptr(),
                back.len(),
                &mut back_len,
            );
            assert_eq!(status, STATUS_DOMAIN_ERROR);
        }
    }

    #[test]
    fn broadphase_and_partition_via_c_abi() {
        let ids = [0i32, 1, 2];
        let bounds: [f32; 18] = [
            0.0, 0.0, 0.0, 1.0, 1.0, 1.0, //
            0.5, 0.5, 0.5, 1.5, 1.5, 1.5, //
            5.0, 5.0, 5.0, 6.0, 6.0, 6.0,
        ];
        let mut pairs = [0i32; 8];
        let mut pair_count = 0usize;
        // SAFETY: buffers sized as declared.
        let status = unsafe {
            ma3d_native_broadphase_pairs(
                ids.as_ptr(),
                bounds.as_ptr(),
                3,
                1,
                1.0,
                pairs.as_mut_ptr(),
                4,
                &mut pair_count,
            )
        };
        assert_eq!(status, STATUS_OK);
        assert_eq!(pair_count, 1);
        assert_eq!(&pairs[..2], &[0, 1]);

        let mut ranges = [0i32; 16];
        let mut range_count = 0usize;
        // SAFETY: buffers sized as declared.
        let status = unsafe {
            ma3d_native_partition(10, 3, 0, 256, ranges.as_mut_ptr(), 8, &mut range_count)
        };
        assert_eq!(status, STATUS_OK);
        assert_eq!(range_count, 3);
        assert_eq!(&ranges[..6], &[0, 4, 4, 7, 7, 10]);
    }

    #[test]
    fn handles_biquad_physics_ecs() {
        // SAFETY: handles created and destroyed exactly once here.
        unsafe {
            let biquad = ma3d_native_biquad_create(
                0,
                1000.0,
                f64::from(std::f32::consts::FRAC_1_SQRT_2),
                0.0,
                44100,
            );
            assert!(!biquad.is_null());
            let mut block = [1.0f32; 128];
            assert_eq!(
                ma3d_native_biquad_process_block(biquad, block.as_mut_ptr(), block.len()),
                STATUS_OK
            );
            assert!(block[127] > 0.9);
            ma3d_native_biquad_destroy(biquad);
            assert!(ma3d_native_biquad_create(99, 1000.0, 0.7, 0.0, 44100).is_null());

            let world = ma3d_native_physics_create(0.0, -9.81, 0.0, 1.0 / 60.0);
            assert!(!world.is_null());
            assert_eq!(
                ma3d_native_physics_add_static_plane(world, 0.0, 1.0, 0.0, 0.0, 1.0, 1.0),
                0
            );
            let body = ma3d_native_physics_add_sphere(world, 0.0, 2.0, 0.0, 0.5, 1.0, 0.0, 0.5);
            assert_eq!(body, 0);
            for _ in 0..240 {
                assert_eq!(ma3d_native_physics_step(world), STATUS_OK);
            }
            let mut state = [0.0f32; 6];
            assert_eq!(
                ma3d_native_physics_body_state(world, body, state.as_mut_ptr()),
                STATUS_OK
            );
            assert!((state[1] - 0.5).abs() < 0.01);
            assert_ne!(ma3d_native_physics_state_hash(world), 0);
            ma3d_native_physics_destroy(world);

            let ecs = ma3d_native_ecs_create();
            let health =
                ma3d_native_ecs_register_component(ecs, b"dev.ma3d.sample.Health".as_ptr(), 22, 4);
            assert_eq!(health, 0);
            let entity = ma3d_native_ecs_create_entity(ecs);
            assert_eq!(entity, 0);
            let value = 42i32.to_le_bytes();
            assert_eq!(
                ma3d_native_ecs_set_component(ecs, entity, health, value.as_ptr(), 4),
                STATUS_OK
            );
            let mut out = [0u8; 4];
            let mut out_len = 0usize;
            assert_eq!(
                ma3d_native_ecs_get_component(
                    ecs,
                    entity,
                    health,
                    out.as_mut_ptr(),
                    4,
                    &mut out_len
                ),
                STATUS_OK
            );
            assert_eq!(i32::from_le_bytes(out), 42);
            assert_eq!(ma3d_native_ecs_entity_count(ecs), 1);
            assert_eq!(ma3d_native_ecs_destroy_entity(ecs, entity), 1);
            ma3d_native_ecs_destroy(ecs);
        }
    }

    #[test]
    fn reed_solomon_via_c_abi() {
        let data: Vec<u8> = (0..64).map(|i| i as u8).collect();
        let mut out = [0u8; 32];
        let mut out_len = 0usize;
        // SAFETY: buffers sized as declared (4 shards x 16, 2 parity).
        let status = unsafe {
            ma3d_native_reed_solomon_parity(
                data.as_ptr(),
                4,
                2,
                16,
                out.as_mut_ptr(),
                out.len(),
                &mut out_len,
            )
        };
        assert_eq!(status, STATUS_OK);
        assert_eq!(out_len, 32);
    }
}

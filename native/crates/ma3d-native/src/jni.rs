//! Raw JNI shim for `dev.ma3d.nativecore.NativeCore` (desktop JVM
//! and Android/ART), same pattern as the Rotlang AOT shim: no `jni`
//! crate, function pointers read from the `JNIEnv` table by stable
//! index (verified against `jni.h`, see crate docs).
//!
//! Array data crosses with `Get*ArrayRegion`/`Set*ArrayRegion`
//! (copying, GC-safe, no pinning surprises on ART). Hot loops stay
//! native: one JNI transition per block/batch, never per sample or
//! per entity. Failures return a status code or null plus the
//! thread-local last-error text — never a Java exception thrown from
//! Rust, matching the typed-results rule (ADR-0029).

use super::{last_error_text, set_last_error, STATUS_INVALID_ARGUMENT, STATUS_OK};
use std::ffi::c_void;

/// `JNIEnv*` as an opaque table pointer (AOT shim convention).
pub type JniEnv = *mut *const usize;
type JObject = *mut c_void;

// JNIEnv function-table indices (jni.h, stable since JNI 1.2;
// verified against the JDK 21 and NDK r26 headers in this repo's
// toolchain directory).
const IDX_NEW_STRING_UTF: usize = 167;
const IDX_GET_STRING_UTF_LENGTH: usize = 168;
const IDX_GET_STRING_UTF_CHARS: usize = 169;
const IDX_RELEASE_STRING_UTF_CHARS: usize = 170;
const IDX_GET_ARRAY_LENGTH: usize = 171;
const IDX_NEW_BYTE_ARRAY: usize = 176;
const IDX_NEW_INT_ARRAY: usize = 179;
const IDX_GET_BYTE_ARRAY_REGION: usize = 200;
const IDX_GET_FLOAT_ARRAY_REGION: usize = 205;
const IDX_SET_BYTE_ARRAY_REGION: usize = 208;
const IDX_SET_INT_ARRAY_REGION: usize = 211;
const IDX_SET_FLOAT_ARRAY_REGION: usize = 213;

/// # Safety
/// `env` must be a valid `JNIEnv` pointer from the JVM/ART.
unsafe fn table_fn(env: JniEnv, index: usize) -> usize {
    // SAFETY: caller contract; table layout is the stable JNI ABI.
    unsafe {
        let table = *env;
        *table.add(index)
    }
}

/// Modified UTF-8 encoding JNI expects from `NewStringUTF`
/// (embedded NUL as 0xC0 0x80, supplementary chars as surrogate
/// pairs). Copied from the AOT shim.
fn modified_utf8(text: &str) -> Vec<u8> {
    let mut out = Vec::with_capacity(text.len() + 1);
    let mut units = [0u16; 2];
    for ch in text.chars() {
        for unit in ch.encode_utf16(&mut units) {
            let unit = u32::from(*unit);
            if unit == 0 {
                out.extend_from_slice(&[0xC0, 0x80]);
            } else if unit < 0x80 {
                out.push(unit as u8);
            } else if unit < 0x800 {
                out.push(0xC0 | (unit >> 6) as u8);
                out.push(0x80 | (unit & 0x3F) as u8);
            } else {
                out.push(0xE0 | (unit >> 12) as u8);
                out.push(0x80 | ((unit >> 6) & 0x3F) as u8);
                out.push(0x80 | (unit & 0x3F) as u8);
            }
        }
    }
    out.push(0);
    out
}

/// # Safety
/// `env` must be a valid `JNIEnv` pointer.
unsafe fn new_string(env: JniEnv, text: &str) -> JObject {
    let bytes = modified_utf8(text);
    // SAFETY: caller contract; NewStringUTF signature per jni.h.
    unsafe {
        let slot = table_fn(env, IDX_NEW_STRING_UTF);
        let new_string_utf: extern "C" fn(JniEnv, *const u8) -> JObject = std::mem::transmute(slot);
        new_string_utf(env, bytes.as_ptr())
    }
}

/// # Safety
/// `env` valid; `array` a Java array object or null.
unsafe fn array_length(env: JniEnv, array: JObject) -> Option<usize> {
    if array.is_null() {
        return None;
    }
    // SAFETY: caller contract; GetArrayLength signature per jni.h.
    let len = unsafe {
        let slot = table_fn(env, IDX_GET_ARRAY_LENGTH);
        let get_array_length: extern "C" fn(JniEnv, JObject) -> i32 = std::mem::transmute(slot);
        get_array_length(env, array)
    };
    if len < 0 {
        None
    } else {
        Some(len as usize)
    }
}

/// # Safety
/// `env` valid; `array` a Java `byte[]`.
unsafe fn read_byte_array(env: JniEnv, array: JObject) -> Option<Vec<u8>> {
    let len = unsafe { array_length(env, array) }?;
    let mut out = vec![0u8; len];
    if len > 0 {
        // SAFETY: caller contract; GetByteArrayRegion per jni.h.
        unsafe {
            let slot = table_fn(env, IDX_GET_BYTE_ARRAY_REGION);
            let get_region: extern "C" fn(JniEnv, JObject, i32, i32, *mut u8) =
                std::mem::transmute(slot);
            get_region(env, array, 0, len as i32, out.as_mut_ptr());
        }
    }
    Some(out)
}

/// # Safety
/// `env` valid; `array` a Java `int[]`.
unsafe fn read_int_array(env: JniEnv, array: JObject) -> Option<Vec<i32>> {
    let len = unsafe { array_length(env, array) }?;
    let mut out = vec![0i32; len];
    if len > 0 {
        // SAFETY: caller contract; GetIntArrayRegion is index 203.
        unsafe {
            let slot = table_fn(env, 203);
            let get_region: extern "C" fn(JniEnv, JObject, i32, i32, *mut i32) =
                std::mem::transmute(slot);
            get_region(env, array, 0, len as i32, out.as_mut_ptr());
        }
    }
    Some(out)
}

/// # Safety
/// `env` valid; `array` a Java `float[]`.
unsafe fn read_float_array(env: JniEnv, array: JObject) -> Option<Vec<f32>> {
    let len = unsafe { array_length(env, array) }?;
    let mut out = vec![0f32; len];
    if len > 0 {
        // SAFETY: caller contract; GetFloatArrayRegion per jni.h.
        unsafe {
            let slot = table_fn(env, IDX_GET_FLOAT_ARRAY_REGION);
            let get_region: extern "C" fn(JniEnv, JObject, i32, i32, *mut f32) =
                std::mem::transmute(slot);
            get_region(env, array, 0, len as i32, out.as_mut_ptr());
        }
    }
    Some(out)
}

/// # Safety
/// `env` must be a valid `JNIEnv` pointer.
unsafe fn new_byte_array(env: JniEnv, data: &[u8]) -> JObject {
    // SAFETY: caller contract; NewByteArray/SetByteArrayRegion.
    unsafe {
        let slot = table_fn(env, IDX_NEW_BYTE_ARRAY);
        let new_array: extern "C" fn(JniEnv, i32) -> JObject = std::mem::transmute(slot);
        let array = new_array(env, data.len() as i32);
        if array.is_null() || data.is_empty() {
            return array;
        }
        let slot = table_fn(env, IDX_SET_BYTE_ARRAY_REGION);
        let set_region: extern "C" fn(JniEnv, JObject, i32, i32, *const u8) =
            std::mem::transmute(slot);
        set_region(env, array, 0, data.len() as i32, data.as_ptr());
        array
    }
}

/// # Safety
/// `env` must be a valid `JNIEnv` pointer.
unsafe fn new_int_array(env: JniEnv, data: &[i32]) -> JObject {
    // SAFETY: caller contract; NewIntArray/SetIntArrayRegion.
    unsafe {
        let slot = table_fn(env, IDX_NEW_INT_ARRAY);
        let new_array: extern "C" fn(JniEnv, i32) -> JObject = std::mem::transmute(slot);
        let array = new_array(env, data.len() as i32);
        if array.is_null() || data.is_empty() {
            return array;
        }
        let slot = table_fn(env, IDX_SET_INT_ARRAY_REGION);
        let set_region: extern "C" fn(JniEnv, JObject, i32, i32, *const i32) =
            std::mem::transmute(slot);
        set_region(env, array, 0, data.len() as i32, data.as_ptr());
        array
    }
}

/// # Safety
/// `env` valid; `array` a Java `float[]` of at least `data.len()`.
unsafe fn write_float_array(env: JniEnv, array: JObject, data: &[f32]) {
    if data.is_empty() {
        return;
    }
    // SAFETY: caller contract; SetFloatArrayRegion per jni.h.
    unsafe {
        let slot = table_fn(env, IDX_SET_FLOAT_ARRAY_REGION);
        let set_region: extern "C" fn(JniEnv, JObject, i32, i32, *const f32) =
            std::mem::transmute(slot);
        set_region(env, array, 0, data.len() as i32, data.as_ptr());
    }
}

/// Reads a Java string as modified UTF-8 bytes converted back to a
/// Rust String (lossy for malformed input, which cannot occur from
/// a real JVM string).
///
/// # Safety
/// `env` valid; `string` a Java `String` or null.
unsafe fn read_string(env: JniEnv, string: JObject) -> Option<String> {
    if string.is_null() {
        return None;
    }
    // SAFETY: caller contract; GetStringUTFLength/Chars/Release.
    unsafe {
        let slot = table_fn(env, IDX_GET_STRING_UTF_LENGTH);
        let get_length: extern "C" fn(JniEnv, JObject) -> i32 = std::mem::transmute(slot);
        let len = get_length(env, string);
        if len < 0 {
            return None;
        }
        let slot = table_fn(env, IDX_GET_STRING_UTF_CHARS);
        let get_chars: extern "C" fn(JniEnv, JObject, *mut u8) -> *const u8 =
            std::mem::transmute(slot);
        let chars = get_chars(env, string, std::ptr::null_mut());
        if chars.is_null() {
            return None;
        }
        let bytes = std::slice::from_raw_parts(chars, len as usize).to_vec();
        let slot = table_fn(env, IDX_RELEASE_STRING_UTF_CHARS);
        let release: extern "C" fn(JniEnv, JObject, *const u8) = std::mem::transmute(slot);
        release(env, string, chars);
        Some(String::from_utf8_lossy(&bytes).into_owned())
    }
}

/// `NativeCore.nativeAbiVersion(): Int`
#[no_mangle]
pub extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeAbiVersion(
    _env: JniEnv,
    _receiver: JObject,
) -> i32 {
    super::ABI_VERSION
}

/// `NativeCore.nativeLastError(): String`
///
/// # Safety
/// `env` must be a valid `JNIEnv` pointer.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeLastError(
    env: JniEnv,
    _receiver: JObject,
) -> JObject {
    // SAFETY: caller contract above.
    unsafe { new_string(env, &last_error_text()) }
}

/// `NativeCore.nativeCrc32(data: ByteArray): Int`
///
/// # Safety
/// `env` valid; `data` a Java `byte[]`.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeCrc32(
    env: JniEnv,
    _receiver: JObject,
    data: JObject,
) -> i32 {
    // SAFETY: caller contract above.
    if let Some(bytes) = unsafe { read_byte_array(env, data) } {
        ma3d_codecs::checksums::crc32(&bytes) as i32
    } else {
        set_last_error("null byte array");
        0
    }
}

/// `NativeCore.nativeFnv1a64(data: ByteArray): Long`
///
/// # Safety
/// `env` valid; `data` a Java `byte[]`.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeFnv1a64(
    env: JniEnv,
    _receiver: JObject,
    data: JObject,
) -> i64 {
    // SAFETY: caller contract above.
    if let Some(bytes) = unsafe { read_byte_array(env, data) } {
        ma3d_codecs::checksums::fnv1a64(&bytes) as i64
    } else {
        set_last_error("null byte array");
        0
    }
}

/// `NativeCore.nativeDeflateCompress(data: ByteArray): ByteArray?`
///
/// # Safety
/// `env` valid; `data` a Java `byte[]`.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeDeflateCompress(
    env: JniEnv,
    _receiver: JObject,
    data: JObject,
) -> JObject {
    // SAFETY: caller contract above.
    if let Some(bytes) = unsafe { read_byte_array(env, data) } {
        let packed = ma3d_codecs::compress(&bytes);
        // SAFETY: caller contract above.
        unsafe { new_byte_array(env, &packed) }
    } else {
        set_last_error("null byte array");
        std::ptr::null_mut()
    }
}

/// `NativeCore.nativeDeflateDecompress(data: ByteArray): ByteArray?`
/// Null on corrupt input; reason in `nativeLastError`.
///
/// # Safety
/// `env` valid; `data` a Java `byte[]`.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeDeflateDecompress(
    env: JniEnv,
    _receiver: JObject,
    data: JObject,
) -> JObject {
    // SAFETY: caller contract above.
    let Some(bytes) = (unsafe { read_byte_array(env, data) }) else {
        set_last_error("null byte array");
        return std::ptr::null_mut();
    };
    match ma3d_codecs::decompress(&bytes) {
        // SAFETY: caller contract above.
        Ok(data) => unsafe { new_byte_array(env, &data) },
        Err(error) => {
            set_last_error(error.to_string());
            std::ptr::null_mut()
        }
    }
}

/// `NativeCore.nativeBroadphasePairs(ids, bounds, strategy,
/// cellSize): IntArray?` — flat pairs, sorted.
///
/// # Safety
/// `env` valid; arrays are Java `int[]`/`float[]`.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeBroadphasePairs(
    env: JniEnv,
    _receiver: JObject,
    ids: JObject,
    bounds: JObject,
    strategy: i32,
    cell_size: f32,
) -> JObject {
    // SAFETY: caller contract above.
    let (Some(ids), Some(bounds)) = (unsafe { read_int_array(env, ids) }, unsafe {
        read_float_array(env, bounds)
    }) else {
        set_last_error("null broadphase array");
        return std::ptr::null_mut();
    };
    if bounds.len() != ids.len() * 6 {
        set_last_error("bounds must hold 6 floats per id");
        return std::ptr::null_mut();
    }
    let mut out_capacity = ids.len() * 2;
    loop {
        let mut pairs = vec![0i32; out_capacity * 2];
        let mut pair_count = 0usize;
        // SAFETY: buffers sized as declared; C ABI validates inputs.
        let status = unsafe {
            super::ma3d_native_broadphase_pairs(
                ids.as_ptr(),
                bounds.as_ptr(),
                ids.len(),
                strategy,
                cell_size,
                pairs.as_mut_ptr(),
                out_capacity,
                &mut pair_count,
            )
        };
        match status {
            STATUS_OK => {
                pairs.truncate(pair_count * 2);
                // SAFETY: caller contract above.
                return unsafe { new_int_array(env, &pairs) };
            }
            super::STATUS_BUFFER_TOO_SMALL => {
                out_capacity = pair_count.max(out_capacity * 2).max(1);
            }
            _ => return std::ptr::null_mut(),
        }
    }
}

/// `NativeCore.nativeBiquadCreate(type, freq, q, gainDb,
/// sampleRate): Long` (0 = failure).
#[no_mangle]
pub extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeBiquadCreate(
    _env: JniEnv,
    _receiver: JObject,
    filter_type: i32,
    frequency_hz: f64,
    q: f64,
    gain_db: f64,
    sample_rate: i32,
) -> i64 {
    super::ma3d_native_biquad_create(filter_type, frequency_hz, q, gain_db, sample_rate) as i64
}

/// `NativeCore.nativeBiquadProcess(handle, buffer: FloatArray): Int`
/// In-place block processing.
///
/// # Safety
/// `env` valid; `buffer` a Java `float[]`; handle live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeBiquadProcess(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
    buffer: JObject,
) -> i32 {
    // SAFETY: caller contract above.
    let Some(mut samples) = (unsafe { read_float_array(env, buffer) }) else {
        set_last_error("null sample buffer");
        return STATUS_INVALID_ARGUMENT;
    };
    // SAFETY: handle contract is the Kotlin wrapper's responsibility.
    let status = unsafe {
        super::ma3d_native_biquad_process_block(
            handle as *mut c_void,
            samples.as_mut_ptr(),
            samples.len(),
        )
    };
    if status == STATUS_OK {
        // SAFETY: caller contract above.
        unsafe { write_float_array(env, buffer, &samples) };
    }
    status
}

/// `NativeCore.nativeBiquadDestroy(handle: Long)`
///
/// # Safety
/// Handle must be live and destroyed at most once.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeBiquadDestroy(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
) {
    // SAFETY: caller contract above.
    unsafe { super::ma3d_native_biquad_destroy(handle as *mut c_void) };
}

/// `NativeCore.nativePhysicsCreate(gx, gy, gz, dt): Long`
#[no_mangle]
pub extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsCreate(
    _env: JniEnv,
    _receiver: JObject,
    gravity_x: f32,
    gravity_y: f32,
    gravity_z: f32,
    fixed_time_step: f32,
) -> i64 {
    super::ma3d_native_physics_create(gravity_x, gravity_y, gravity_z, fixed_time_step) as i64
}

/// `NativeCore.nativePhysicsDestroy(handle: Long)`
///
/// # Safety
/// Handle must be live and destroyed at most once.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsDestroy(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
) {
    // SAFETY: caller contract above.
    unsafe { super::ma3d_native_physics_destroy(handle as *mut c_void) };
}

/// `NativeCore.nativePhysicsAddSphere(...): Int`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsAddSphere(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
    x: f32,
    y: f32,
    z: f32,
    radius: f32,
    mass: f32,
    restitution: f32,
    friction: f32,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe {
        super::ma3d_native_physics_add_sphere(
            handle as *mut c_void,
            x,
            y,
            z,
            radius,
            mass,
            restitution,
            friction,
        )
    }
}

/// `NativeCore.nativePhysicsAddStaticPlane(...): Int`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsAddStaticPlane(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
    normal_x: f32,
    normal_y: f32,
    normal_z: f32,
    distance: f32,
    restitution: f32,
    friction: f32,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe {
        super::ma3d_native_physics_add_static_plane(
            handle as *mut c_void,
            normal_x,
            normal_y,
            normal_z,
            distance,
            restitution,
            friction,
        )
    }
}

/// `NativeCore.nativePhysicsStep(handle): Int`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsStep(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe { super::ma3d_native_physics_step(handle as *mut c_void) }
}

/// `NativeCore.nativePhysicsStateHash(handle): Long`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsStateHash(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
) -> i64 {
    // SAFETY: caller contract above.
    unsafe { super::ma3d_native_physics_state_hash(handle as *mut c_void) as i64 }
}

/// `NativeCore.nativeEcsCreate(): Long`
#[no_mangle]
pub extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeEcsCreate(
    _env: JniEnv,
    _receiver: JObject,
) -> i64 {
    super::ma3d_native_ecs_create() as i64
}

/// `NativeCore.nativeEcsDestroy(handle: Long)`
///
/// # Safety
/// Handle must be live and destroyed at most once.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeEcsDestroy(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
) {
    // SAFETY: caller contract above.
    unsafe { super::ma3d_native_ecs_destroy(handle as *mut c_void) };
}

/// `NativeCore.nativeEcsRegisterComponent(handle, name, size): Int`
///
/// # Safety
/// `env` valid; `name` a Java `String`; handle live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeEcsRegisterComponent(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
    name: JObject,
    size: i32,
) -> i32 {
    // SAFETY: caller contract above.
    let Some(name) = (unsafe { read_string(env, name) }) else {
        set_last_error("null component name");
        return -1;
    };
    if size < 0 {
        set_last_error("negative component size");
        return -1;
    }
    // SAFETY: caller contract above.
    unsafe {
        super::ma3d_native_ecs_register_component(
            handle as *mut c_void,
            name.as_ptr(),
            name.len(),
            size as usize,
        )
    }
}

/// `NativeCore.nativeEcsCreateEntity(handle): Int`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeEcsCreateEntity(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe { super::ma3d_native_ecs_create_entity(handle as *mut c_void) }
}

/// `NativeCore.nativeEcsSetComponent(handle, entity, component,
/// data: ByteArray): Int`
///
/// # Safety
/// `env` valid; `data` a Java `byte[]`; handle live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeEcsSetComponent(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
    entity: i32,
    component: i32,
    data: JObject,
) -> i32 {
    // SAFETY: caller contract above.
    let Some(bytes) = (unsafe { read_byte_array(env, data) }) else {
        set_last_error("null component data");
        return STATUS_INVALID_ARGUMENT;
    };
    // SAFETY: caller contract above.
    unsafe {
        super::ma3d_native_ecs_set_component(
            handle as *mut c_void,
            entity,
            component,
            bytes.as_ptr(),
            bytes.len(),
        )
    }
}

/// `NativeCore.nativeEcsGetComponent(handle, entity, component):
/// ByteArray?`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeEcsGetComponent(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
    entity: i32,
    component: i32,
) -> JObject {
    let mut capacity = 64usize;
    loop {
        let mut buffer = vec![0u8; capacity];
        let mut out_len = 0usize;
        // SAFETY: caller contract above; buffer sized as declared.
        let status = unsafe {
            super::ma3d_native_ecs_get_component(
                handle as *mut c_void,
                entity,
                component,
                buffer.as_mut_ptr(),
                capacity,
                &mut out_len,
            )
        };
        match status {
            STATUS_OK => {
                buffer.truncate(out_len);
                // SAFETY: env valid per caller contract.
                return unsafe { new_byte_array(env, &buffer) };
            }
            super::STATUS_BUFFER_TOO_SMALL => capacity = out_len.max(capacity * 2),
            _ => return std::ptr::null_mut(),
        }
    }
}

/// `NativeCore.nativeEcsDestroyEntity(handle, entity): Int`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeEcsDestroyEntity(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
    entity: i32,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe { super::ma3d_native_ecs_destroy_entity(handle as *mut c_void, entity) }
}

/// `NativeCore.nativeEcsEntityCount(handle): Int`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeEcsEntityCount(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe { super::ma3d_native_ecs_entity_count(handle as *mut c_void) }
}

/// `NativeCore.nativeEcsAdvanceTick(handle): Int`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeEcsAdvanceTick(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe { super::ma3d_native_ecs_advance_tick(handle as *mut c_void) }
}

// ---- Wave 8 batch surface -----------------------------------------
// One JNI transition per batch: spawn records in, body states out,
// step-N, sleeping, stats, LZ4. Layouts match batch.rs / Kotlin.

/// `NativeCore.nativePhysicsAddSpheresBatch(handle, data): IntArray?`
/// Null on error; reason in `nativeLastError`.
///
/// # Safety
/// `env` valid; handle live; `data` a Java `float[]` whose length is
/// a multiple of the spawn stride (10).
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsAddSpheresBatch(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
    data: JObject,
) -> JObject {
    // SAFETY: caller contract above.
    let Some(flat) = (unsafe { read_float_array(env, data) }) else {
        set_last_error("null spawn data array");
        return std::ptr::null_mut();
    };
    if flat.len() % super::batch::SPAWN_STRIDE != 0 {
        set_last_error("spawn data length must be a multiple of 10");
        return std::ptr::null_mut();
    }
    let count = flat.len() / super::batch::SPAWN_STRIDE;
    let mut ids = vec![-1i32; count];
    // SAFETY: caller contract above; buffers sized from the array.
    let status = unsafe {
        super::batch::ma3d_native_physics_add_spheres_batch(
            handle as *mut c_void,
            flat.as_ptr(),
            count,
            ids.as_mut_ptr(),
        )
    };
    if status != STATUS_OK {
        return std::ptr::null_mut();
    }
    // SAFETY: caller contract above.
    unsafe { new_int_array(env, &ids) }
}

/// `NativeCore.nativePhysicsStepN(handle, count): Int` (status)
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsStepN(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
    count: i32,
) -> i32 {
    if count < 0 {
        set_last_error("step count must be >= 0");
        return STATUS_INVALID_ARGUMENT;
    }
    // SAFETY: caller contract above.
    unsafe { super::batch::ma3d_native_physics_step_n(handle as *mut c_void, count as u32) }
}

/// `NativeCore.nativePhysicsBodyStates(handle, out): Int`
/// Returns body count written, or -1 when `out` is too small (the
/// needed body count is then in `nativeLastError` text only;
/// Kotlin sizes from its own spawn bookkeeping), -2 on bad handle.
///
/// # Safety
/// `env` valid; handle live; `out` a Java `float[]`.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsBodyStates(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
    out: JObject,
) -> i32 {
    // SAFETY: caller contract above.
    let Some(capacity) = (unsafe { array_length(env, out) }) else {
        set_last_error("null body states array");
        return -2;
    };
    let mut flat = vec![0.0f32; capacity];
    let mut count = 0i32;
    // SAFETY: caller contract above; buffer sized from the array.
    let status = unsafe {
        super::batch::ma3d_native_physics_body_states(
            handle as *mut c_void,
            flat.as_mut_ptr(),
            capacity,
            &mut count,
        )
    };
    if status == super::STATUS_BUFFER_TOO_SMALL {
        return -1;
    }
    if status != STATUS_OK {
        return -2;
    }
    let written = count as usize * ma3d_physics::BODY_STATE_STRIDE;
    // SAFETY: caller contract above.
    unsafe { write_float_array(env, out, &flat[..written.min(capacity)]) };
    count
}

/// `NativeCore.nativePhysicsSetSleeping(handle, enabled, threshold,
/// timeToSleep, wakeSpeed): Int` (status)
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsSetSleeping(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
    enabled: i32,
    linear_speed_threshold: f32,
    time_to_sleep: f32,
    wake_impact_speed: f32,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe {
        super::batch::ma3d_native_physics_set_sleeping(
            handle as *mut c_void,
            enabled,
            linear_speed_threshold,
            time_to_sleep,
            wake_impact_speed,
        )
    }
}

/// `NativeCore.nativePhysicsWakeBody(handle, bodyId): Int`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsWakeBody(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
    body_id: i32,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe { super::batch::ma3d_native_physics_wake_body(handle as *mut c_void, body_id) }
}

/// `NativeCore.nativePhysicsLastStepStats(handle): IntArray?`
///
/// # Safety
/// `env` valid; handle live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativePhysicsLastStepStats(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
) -> JObject {
    let mut stats = [0i32; 6];
    // SAFETY: caller contract above.
    let status = unsafe {
        super::batch::ma3d_native_physics_last_step_stats(handle as *mut c_void, stats.as_mut_ptr())
    };
    if status != STATUS_OK {
        return std::ptr::null_mut();
    }
    // SAFETY: caller contract above.
    unsafe { new_int_array(env, &stats) }
}

/// `NativeCore.nativeLz4Compress(data: ByteArray): ByteArray?`
///
/// # Safety
/// `env` valid; `data` a Java `byte[]`.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeLz4Compress(
    env: JniEnv,
    _receiver: JObject,
    data: JObject,
) -> JObject {
    // SAFETY: caller contract above.
    let Some(bytes) = (unsafe { read_byte_array(env, data) }) else {
        set_last_error("null byte array");
        return std::ptr::null_mut();
    };
    let packed = ma3d_codecs::lz4::compress_framed(&bytes);
    // SAFETY: caller contract above.
    unsafe { new_byte_array(env, &packed) }
}

/// `NativeCore.nativeLz4Decompress(data: ByteArray): ByteArray?`
/// Null on corrupt input; reason in `nativeLastError`.
///
/// # Safety
/// `env` valid; `data` a Java `byte[]`.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeLz4Decompress(
    env: JniEnv,
    _receiver: JObject,
    data: JObject,
) -> JObject {
    // SAFETY: caller contract above.
    let Some(bytes) = (unsafe { read_byte_array(env, data) }) else {
        set_last_error("null byte array");
        return std::ptr::null_mut();
    };
    match ma3d_codecs::lz4::decompress_framed(&bytes) {
        // SAFETY: caller contract above.
        Ok(restored) => unsafe { new_byte_array(env, &restored) },
        Err(error) => {
            set_last_error(error.to_string());
            std::ptr::null_mut()
        }
    }
}

// ---- 6DOF world (wave 9) -------------------------------------------
// Same batch discipline as the translation-only world: one JNI
// crossing per spawn/step/state/impulse batch, never per body.

/// `NativeCore.nativeWorld6Create(gx, gy, gz, dt): Long`
#[no_mangle]
pub extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6Create(
    _env: JniEnv,
    _receiver: JObject,
    gravity_x: f32,
    gravity_y: f32,
    gravity_z: f32,
    fixed_time_step: f32,
) -> i64 {
    super::world6::ma3d_native_world6_create(gravity_x, gravity_y, gravity_z, fixed_time_step)
        as i64
}

/// `NativeCore.nativeWorld6Destroy(handle)`
///
/// # Safety
/// Handle must be live or zero.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6Destroy(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
) {
    // SAFETY: caller contract above.
    unsafe { super::world6::ma3d_native_world6_destroy(handle as *mut c_void) };
}

/// `NativeCore.nativeWorld6AddStaticPlane(...): Int`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6AddStaticPlane(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
    normal_x: f32,
    normal_y: f32,
    normal_z: f32,
    distance: f32,
    restitution: f32,
    friction: f32,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe {
        super::world6::ma3d_native_world6_add_static_plane(
            handle as *mut c_void,
            normal_x,
            normal_y,
            normal_z,
            distance,
            restitution,
            friction,
        )
    }
}

/// `NativeCore.nativeWorld6AddStaticBox(handle, record): Int`
/// Record: 12 floats (see `world6` module docs).
///
/// # Safety
/// `env` valid; handle live; `record` a Java `float[]`.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6AddStaticBox(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
    record: JObject,
) -> i32 {
    // SAFETY: caller contract above.
    let Some(flat) = (unsafe { read_float_array(env, record) }) else {
        set_last_error("null static box record array");
        return -1;
    };
    if flat.len() != 12 {
        set_last_error("static box record must hold 12 floats");
        return -1;
    }
    // SAFETY: caller contract above; length checked.
    unsafe {
        super::world6::ma3d_native_world6_add_static_box(handle as *mut c_void, flat.as_ptr())
    }
}

/// `NativeCore.nativeWorld6AddBodiesBatch(handle, data): IntArray?`
///
/// # Safety
/// `env` valid; handle live; `data` a Java `float[]` whose length
/// is a multiple of the spawn stride (20).
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6AddBodiesBatch(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
    data: JObject,
) -> JObject {
    // SAFETY: caller contract above.
    let Some(flat) = (unsafe { read_float_array(env, data) }) else {
        set_last_error("null world6 spawn data array");
        return std::ptr::null_mut();
    };
    if flat.len() % ma3d_physics::BODY6_SPAWN_STRIDE != 0 {
        set_last_error("world6 spawn data length must be a multiple of 20");
        return std::ptr::null_mut();
    }
    let count = flat.len() / ma3d_physics::BODY6_SPAWN_STRIDE;
    let mut ids = vec![-1i32; count];
    // SAFETY: caller contract above; buffers sized from the array.
    let status = unsafe {
        super::world6::ma3d_native_world6_add_bodies_batch(
            handle as *mut c_void,
            flat.as_ptr(),
            count,
            ids.as_mut_ptr(),
        )
    };
    if status != STATUS_OK {
        return std::ptr::null_mut();
    }
    // SAFETY: caller contract above.
    unsafe { new_int_array(env, &ids) }
}

/// `NativeCore.nativeWorld6ApplyImpulsesBatch(handle, data): Int`
/// Records of 7 floats: `bodyId, px, py, pz, ix, iy, iz`.
///
/// # Safety
/// `env` valid; handle live; `data` a Java `float[]`.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6ApplyImpulsesBatch(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
    data: JObject,
) -> i32 {
    // SAFETY: caller contract above.
    let Some(flat) = (unsafe { read_float_array(env, data) }) else {
        set_last_error("null impulse data array");
        return STATUS_INVALID_ARGUMENT;
    };
    if flat.len() % super::world6::IMPULSE_STRIDE != 0 {
        set_last_error("impulse data length must be a multiple of 7");
        return STATUS_INVALID_ARGUMENT;
    }
    let count = flat.len() / super::world6::IMPULSE_STRIDE;
    // SAFETY: caller contract above; buffer sized from the array.
    unsafe {
        super::world6::ma3d_native_world6_apply_impulses_batch(
            handle as *mut c_void,
            flat.as_ptr(),
            count,
        )
    }
}

/// `NativeCore.nativeWorld6StepN(handle, count): Int` (status)
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6StepN(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
    count: i32,
) -> i32 {
    if count < 0 {
        set_last_error("step count must be >= 0");
        return STATUS_INVALID_ARGUMENT;
    }
    // SAFETY: caller contract above.
    unsafe { super::world6::ma3d_native_world6_step_n(handle as *mut c_void, count as u32) }
}

/// `NativeCore.nativeWorld6BodyStates(handle, out): Int`
/// Returns body count, -1 when `out` is too small, -2 on error.
///
/// # Safety
/// `env` valid; handle live; `out` a Java `float[]`.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6BodyStates(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
    out: JObject,
) -> i32 {
    // SAFETY: caller contract above.
    let Some(capacity) = (unsafe { array_length(env, out) }) else {
        set_last_error("null world6 body states array");
        return -2;
    };
    let mut flat = vec![0.0f32; capacity];
    let mut count = 0i32;
    // SAFETY: caller contract above; buffer sized from the array.
    let status = unsafe {
        super::world6::ma3d_native_world6_body_states(
            handle as *mut c_void,
            flat.as_mut_ptr(),
            capacity,
            &mut count,
        )
    };
    if status == super::STATUS_BUFFER_TOO_SMALL {
        return -1;
    }
    if status != STATUS_OK {
        return -2;
    }
    let written = count as usize * ma3d_physics::BODY6_STATE_STRIDE;
    // SAFETY: caller contract above.
    unsafe { write_float_array(env, out, &flat[..written.min(capacity)]) };
    count
}

/// `NativeCore.nativeWorld6StateHash(handle): Long`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6StateHash(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
) -> i64 {
    // SAFETY: caller contract above.
    unsafe { super::world6::ma3d_native_world6_state_hash(handle as *mut c_void) }
}

/// `NativeCore.nativeWorld6SetSleeping(...): Int` (status)
///
/// # Safety
/// Handle must be live.
#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6SetSleeping(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
    enabled: i32,
    linear_speed_threshold: f32,
    angular_speed_threshold: f32,
    time_to_sleep: f32,
    wake_impact_speed: f32,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe {
        super::world6::ma3d_native_world6_set_sleeping(
            handle as *mut c_void,
            enabled,
            linear_speed_threshold,
            angular_speed_threshold,
            time_to_sleep,
            wake_impact_speed,
        )
    }
}

/// `NativeCore.nativeWorld6WakeBody(handle, bodyId): Int`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6WakeBody(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
    body_id: i32,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe { super::world6::ma3d_native_world6_wake_body(handle as *mut c_void, body_id) }
}

/// `NativeCore.nativeWorld6RemoveBody(handle, bodyId): Int`
///
/// # Safety
/// Handle must be live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6RemoveBody(
    _env: JniEnv,
    _receiver: JObject,
    handle: i64,
    body_id: i32,
) -> i32 {
    // SAFETY: caller contract above.
    unsafe { super::world6::ma3d_native_world6_remove_body(handle as *mut c_void, body_id) }
}

/// `NativeCore.nativeWorld6LastStepStats(handle): IntArray?`
///
/// # Safety
/// `env` valid; handle live.
#[no_mangle]
pub unsafe extern "C" fn Java_dev_ma3d_nativecore_NativeCore_nativeWorld6LastStepStats(
    env: JniEnv,
    _receiver: JObject,
    handle: i64,
) -> JObject {
    let mut stats = [0i32; 6];
    // SAFETY: caller contract above.
    let status = unsafe {
        super::world6::ma3d_native_world6_last_step_stats(handle as *mut c_void, stats.as_mut_ptr())
    };
    if status != STATUS_OK {
        return std::ptr::null_mut();
    }
    // SAFETY: caller contract above.
    unsafe { new_int_array(env, &stats) }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn modified_utf8_matches_jni_rules() {
        assert_eq!(modified_utf8("abc"), b"abc\0");
        assert_eq!(modified_utf8("a\0b"), vec![b'a', 0xC0, 0x80, b'b', 0]);
        // é = U+00E9 -> 0xC3 0xA9 in both UTF-8 and modified UTF-8.
        assert_eq!(modified_utf8("é"), vec![0xC3, 0xA9, 0]);
        // Supplementary char goes through a surrogate pair (6 bytes).
        assert_eq!(modified_utf8("😀").len(), 7);
    }
}

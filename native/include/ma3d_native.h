/* Ma3d native core C ABI (ABI version 1, ADR-0044).
 *
 * The hard part of the engine in Rust; Kotlin orchestrates above it
 * and Rotlang reaches it through the host-function bridge. This
 * header is the stable boundary for non-JVM hosts (dedicated
 * server, tools, tests); the JVM/Android path uses the raw JNI shim
 * in the same library (dev.ma3d.nativecore.NativeCore).
 *
 * Contracts:
 * - Status codes: 0 ok, 1 invalid argument, 2 output buffer too
 *   small (needed size written to the out-length parameter),
 *   3 domain/codec error, 4 caught panic (a bug). Error text is
 *   available via ma3d_native_last_error on the failing thread.
 * - Errors are values: no exceptions, no longjmp, no abort.
 * - Handles are opaque, owned by the caller, destroyed exactly
 *   once with the matching destroy function (null is a no-op).
 * - Batch APIs take flat buffers; never call per entity/sample.
 */
#ifndef MA3D_NATIVE_H
#define MA3D_NATIVE_H

#include <stddef.h>
#include <stdint.h>

/* 6DOF rigid-body world (wave 9): dynamic oriented boxes/spheres
 * with rotation and torque. Batch flat buffers only.
 * Spawn record (20 floats): x y z qx qy qz qw hx hy hz vx vy vz
 * wx wy wz mass restitution friction shapeKind (0 box, 1 sphere).
 * State record (16 floats): x y z qx qy qz qw vx vy vz wx wy wz
 * flags shapeKind size. Impulse record (7 floats):
 * bodyId px py pz ix iy iz. */
void *ma3d_native_world6_create(float gravity_x, float gravity_y,
                                float gravity_z, float fixed_time_step);
void ma3d_native_world6_destroy(void *handle);
int32_t ma3d_native_world6_add_static_plane(void *handle, float normal_x,
                                            float normal_y, float normal_z,
                                            float distance, float restitution,
                                            float friction);
int32_t ma3d_native_world6_add_static_box(void *handle, const float *record12);
int32_t ma3d_native_world6_add_bodies_batch(void *handle, const float *data,
                                            size_t count, int32_t *out_ids);
int32_t ma3d_native_world6_apply_impulses_batch(void *handle,
                                                const float *data,
                                                size_t count);
int32_t ma3d_native_world6_step_n(void *handle, uint32_t count);
int32_t ma3d_native_world6_body_states(void *handle, float *out,
                                       size_t out_capacity,
                                       int32_t *out_count);
int64_t ma3d_native_world6_state_hash(void *handle);
int32_t ma3d_native_world6_set_sleeping(void *handle, int32_t enabled,
                                        float linear_speed_threshold,
                                        float angular_speed_threshold,
                                        float time_to_sleep,
                                        float wake_impact_speed);
int32_t ma3d_native_world6_wake_body(void *handle, int32_t body_id);
int32_t ma3d_native_world6_remove_body(void *handle, int32_t body_id);
int32_t ma3d_native_world6_last_step_stats(void *handle, int32_t *out6);

#ifdef __cplusplus
extern "C" {
#endif

/* ABI version of the library (currently 1). */
int32_t ma3d_native_abi_version(void);

/* Copies the last error text; returns bytes needed (excl. NUL). */
int32_t ma3d_native_last_error(char *buffer, size_t capacity);

/* Checksums (bit-identical to Kotlin Checksums). */
uint32_t ma3d_native_crc32(const unsigned char *data, size_t len);
uint32_t ma3d_native_adler32(const unsigned char *data, size_t len);
uint64_t ma3d_native_fnv1a64(const unsigned char *data, size_t len);

/* M3DZ container (byte-identical to Kotlin Ma3dDeflate). */
int32_t ma3d_native_deflate_compress(const unsigned char *input, size_t input_len,
                                     unsigned char *out, size_t out_capacity,
                                     size_t *out_len);
int32_t ma3d_native_deflate_decompress(const unsigned char *input, size_t input_len,
                                       unsigned char *out, size_t out_capacity,
                                       size_t *out_len);

/* Broadphase pairs. bounds = 6 floats per entry (min xyz, max xyz).
 * strategy: 0 brute force, 1 sweep-and-prune, 2 uniform grid.
 * Output pairs sorted, first < second; out_pair_count in pairs. */
int32_t ma3d_native_broadphase_pairs(const int32_t *ids, const float *bounds,
                                     size_t count, int32_t strategy,
                                     float cell_size, int32_t *out_pairs,
                                     size_t out_capacity_pairs,
                                     size_t *out_pair_count);

/* Biquad (RBJ). type: 0 lowpass, 1 highpass, 2 bandpass, 3 notch,
 * 4 peaking, 5 low shelf, 6 high shelf. */
void *ma3d_native_biquad_create(int32_t type, double frequency_hz, double q,
                                double gain_db, int32_t sample_rate);
void ma3d_native_biquad_destroy(void *handle);
int32_t ma3d_native_biquad_process_block(void *handle, float *buffer, size_t len);
int32_t ma3d_native_biquad_reset(void *handle);

/* Fixed-step physics world (deterministic, Kotlin PhysicsWorld). */
void *ma3d_native_physics_create(float gravity_x, float gravity_y,
                                 float gravity_z, float fixed_time_step);
void ma3d_native_physics_destroy(void *handle);
int32_t ma3d_native_physics_add_sphere(void *handle, float x, float y, float z,
                                       float radius, float mass,
                                       float restitution, float friction);
int32_t ma3d_native_physics_add_static_plane(void *handle, float normal_x,
                                             float normal_y, float normal_z,
                                             float distance, float restitution,
                                             float friction);
int32_t ma3d_native_physics_step(void *handle);
/* out receives position xyz then velocity xyz (6 floats). */
int32_t ma3d_native_physics_body_state(void *handle, int32_t body_id, float *out);
uint64_t ma3d_native_physics_state_hash(void *handle);

/* Batch physics (wave 8): one crossing per batch, never per body.
 * Spawn record = 10 floats: x,y,z, vx,vy,vz, radius, mass,
 * restitution, friction. All-or-nothing; ids written to out_ids. */
#define MA3D_SPAWN_STRIDE 10
int32_t ma3d_native_physics_add_spheres_batch(void *handle, const float *data,
                                              size_t count, int32_t *out_ids);
int32_t ma3d_native_physics_step_n(void *handle, uint32_t count);
/* Body state record = 8 floats: x,y,z, vx,vy,vz, radius, flags
 * (bit0 grounded, bit1 sleeping, bit2 removed), id order.
 * out_body_count always set; status 2 when capacity is too small. */
#define MA3D_BODY_STATE_STRIDE 8
int32_t ma3d_native_physics_body_states(void *handle, float *out,
                                        size_t capacity_floats,
                                        int32_t *out_body_count);
/* Opt-in sleeping (off by default). Disabling wakes every body. */
int32_t ma3d_native_physics_set_sleeping(void *handle, int32_t enabled,
                                         float linear_speed_threshold,
                                         float time_to_sleep,
                                         float wake_impact_speed);
/* Wakes a body + its island: 1 exists, 0 unknown, negative status. */
int32_t ma3d_native_physics_wake_body(void *handle, int32_t body_id);
/* out receives 6 ints: candidate_pairs, resolved_pairs,
 * awake_bodies, sleeping_bodies, islands, used_spatial_hash. */
int32_t ma3d_native_physics_last_step_stats(void *handle, int32_t *out);

/* LZ4-framed compression (4-byte length + LZ4 block). */
int32_t ma3d_native_lz4_compress(const unsigned char *data, size_t len,
                                 unsigned char *out, size_t capacity,
                                 size_t *out_len);
int32_t ma3d_native_lz4_decompress(const unsigned char *data, size_t len,
                                   unsigned char *out, size_t capacity,
                                   size_t *out_len);

/* Archetype ECS world (Kotlin ArchetypeWorld semantics).
 * Register component types in qualified-name order. */
void *ma3d_native_ecs_create(void);
void ma3d_native_ecs_destroy(void *handle);
int32_t ma3d_native_ecs_register_component(void *handle, const unsigned char *name,
                                           size_t name_len, size_t size);
int32_t ma3d_native_ecs_create_entity(void *handle);
int32_t ma3d_native_ecs_set_component(void *handle, int32_t entity,
                                      int32_t component,
                                      const unsigned char *data, size_t data_len);
int32_t ma3d_native_ecs_get_component(void *handle, int32_t entity,
                                      int32_t component, unsigned char *out,
                                      size_t out_capacity, size_t *out_len);
int32_t ma3d_native_ecs_destroy_entity(void *handle, int32_t entity);
int32_t ma3d_native_ecs_entity_count(void *handle);
int32_t ma3d_native_ecs_advance_tick(void *handle);

/* Reed-Solomon parity over flat shards. */
int32_t ma3d_native_reed_solomon_parity(const unsigned char *data,
                                        size_t data_shards,
                                        size_t parity_shards,
                                        size_t shard_size,
                                        unsigned char *out,
                                        size_t out_capacity, size_t *out_len);

/* Deterministic work partitioning. strategy: 0 static, 1 guided,
 * 2 fixed. out_ranges holds (start, endExclusive) int pairs. */
int32_t ma3d_native_partition(int32_t item_count, int32_t lane_count,
                              int32_t strategy, int32_t fixed_chunk_size,
                              int32_t *out_ranges, size_t out_capacity_ranges,
                              size_t *out_range_count);

#ifdef __cplusplus
}
#endif

#endif /* MA3D_NATIVE_H */

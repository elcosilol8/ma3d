//! Benchmark harness for the Ma3d native core (std-only; no
//! criterion dependency, per the zero-crate rule in ADR-0044).
//!
//! Usage: `cargo run --release -p ma3d-bench [-- --quick]`
//!
//! Each bench warms up, then times repeated runs and reports the
//! best (minimum) wall time plus a throughput figure. Minimum is
//! the honest statistic here: it is the run least polluted by
//! scheduler noise, and every number printed comes from this
//! machine, this build — nothing is estimated. Results are also
//! checksummed and printed so the optimizer cannot delete the work
//! and so regressions in *results* show up next to regressions in
//! speed.

use ma3d_physics::Broadphase;
use std::hint::black_box;
use std::time::{Duration, Instant};

fn bench<F: FnMut() -> u64>(name: &str, iterations: u32, quick: bool, mut body: F) {
    let iterations = if quick {
        (iterations / 10).max(1)
    } else {
        iterations
    };
    // Warmup (also produces the reference checksum).
    let checksum = body();
    let mut best = Duration::MAX;
    for _ in 0..iterations {
        let start = Instant::now();
        let result = body();
        let elapsed = start.elapsed();
        assert_eq!(result, checksum, "{name}: non-deterministic result");
        if elapsed < best {
            best = elapsed;
        }
    }
    println!(
        "{name:<44} {:>10.3} ms  (best of {iterations}, checksum {checksum:#018x})",
        best.as_secs_f64() * 1000.0
    );
}

fn xorshift(state: &mut u32) -> u32 {
    *state ^= *state << 13;
    *state ^= *state >> 17;
    *state ^= *state << 5;
    *state
}

// Bench driver: one linear script of scenarios, by design.
#[allow(clippy::too_many_lines)]
fn main() {
    let quick = std::env::args().any(|arg| arg == "--quick");
    println!(
        "ma3d-bench ({} mode) — best-of-N wall time, release build expected",
        if quick { "quick" } else { "full" }
    );

    // ---- ECS: archetype iteration + integration -------------------
    bench("ecs iterate+integrate 100k entities", 20, quick, || {
        let mut world = ma3d_core_ecs::World::new();
        let position = world.register_component("Position", 12).unwrap();
        let velocity = world.register_component("Velocity", 12).unwrap();
        let pos = [0f32; 3];
        let vel = [1.0f32, 0.5, -0.25];
        let mut pos_bytes = [0u8; 12];
        let mut vel_bytes = [0u8; 12];
        for i in 0..3 {
            pos_bytes[i * 4..i * 4 + 4].copy_from_slice(&pos[i].to_le_bytes());
            vel_bytes[i * 4..i * 4 + 4].copy_from_slice(&vel[i].to_le_bytes());
        }
        for _ in 0..100_000 {
            world
                .create_entity(&[(position, &pos_bytes), (velocity, &vel_bytes)])
                .unwrap();
        }
        // One integration step over the position column.
        world.for_each_typed_mut::<[f32; 3], _>(position, |_, p| {
            p[0] += vel[0] * (1.0 / 60.0);
            p[1] += vel[1] * (1.0 / 60.0);
            p[2] += vel[2] * (1.0 / 60.0);
        });
        let mut sum = 0f64;
        world.for_each_typed::<[f32; 3], _>(position, |_, p| sum += f64::from(p[0]));
        black_box(sum.to_bits())
    });

    // ---- Physics: broadphase + world step -------------------------
    bench("physics broadphase SAP 10k bodies", 20, quick, || {
        let mut state = 0x1234_5678u32;
        let entries: Vec<ma3d_physics::BroadphaseEntry> = (0..10_000)
            .map(|id| {
                let x = (xorshift(&mut state) % 10_000) as f32 / 10.0;
                let y = (xorshift(&mut state) % 10_000) as f32 / 10.0;
                let z = (xorshift(&mut state) % 10_000) as f32 / 10.0;
                ma3d_physics::BroadphaseEntry::new(
                    id,
                    ma3d_physics::Aabb::from_center_half_extents(
                        ma3d_physics::Vec3::new(x, y, z),
                        ma3d_physics::Vec3::new(0.5, 0.5, 0.5),
                    )
                    .unwrap(),
                )
                .unwrap()
            })
            .collect();
        let pairs = ma3d_physics::SweepAndPrune::default()
            .pairs(&entries)
            .unwrap();
        black_box(pairs.len() as u64)
    });

    bench("physics step 2k spheres x60 steps", 10, quick, || {
        let mut world =
            ma3d_physics::PhysicsWorld::new(ma3d_physics::Vec3::new(0.0, -9.81, 0.0), 1.0 / 60.0)
                .unwrap();
        world
            .add_static_plane(ma3d_physics::Plane::ground(0.0), 1.0, 1.0)
            .unwrap();
        for i in 0..2_000 {
            world
                .add_sphere(
                    ma3d_physics::Vec3::new(
                        (i % 50) as f32 * 1.2,
                        2.0 + (i / 50) as f32 * 0.3,
                        (i % 7) as f32,
                    ),
                    0.5,
                    ma3d_physics::world::BodyParams::default(),
                )
                .unwrap();
        }
        for _ in 0..60 {
            world.step();
        }
        black_box(world.state_hash())
    });

    // ---- Codecs: M3DZ compress/decompress, CRC, SHA-256 -----------
    let payload: Vec<u8> = (0..1_000_000u32).map(|i| ((i / 97) % 251) as u8).collect();
    bench("codecs M3DZ compress 1MB", 20, quick, || {
        let packed = ma3d_codecs::compress(black_box(&payload));
        black_box(packed.len() as u64)
    });
    let packed = ma3d_codecs::compress(&payload);
    bench("codecs M3DZ decompress 1MB", 20, quick, || {
        let back = ma3d_codecs::decompress(black_box(&packed)).unwrap();
        black_box(back.len() as u64)
    });
    bench("codecs crc32 1MB", 50, quick, || {
        black_box(u64::from(ma3d_codecs::checksums::crc32(black_box(
            &payload,
        ))))
    });
    bench("codecs sha256 1MB", 20, quick, || {
        let digest = ma3d_codecs::sha256::sha256(black_box(&payload));
        black_box(u64::from_le_bytes(digest[..8].try_into().unwrap()))
    });

    // ---- Audio DSP: biquad block, mixer ---------------------------
    bench("audio biquad 48000 samples (1s @48k)", 50, quick, || {
        let mut filter = ma3d_audio_dsp::Biquad::new(
            ma3d_audio_dsp::BiquadType::Lowpass,
            4000.0,
            std::f64::consts::FRAC_1_SQRT_2,
            0.0,
            48000,
        );
        let mut buffer: Vec<f32> = (0..48_000)
            .map(|i| ((i as f32) * 0.01).sin() * 0.5)
            .collect();
        filter.process_block(&mut buffer);
        black_box(u64::from(buffer[47_999].to_bits()))
    });
    bench("audio mixer 32ch x 1024 frames", 50, quick, || {
        let mixer = ma3d_audio_dsp::StereoMixer::new(32);
        let inputs: Vec<Vec<f32>> = (0..32).map(|_| vec![0.25f32; 1024]).collect();
        let refs: Vec<&[f32]> = inputs.iter().map(Vec::as_slice).collect();
        let mut out = vec![0f32; 2048];
        mixer.mix(&refs, &mut out);
        black_box(u64::from(out[0].to_bits()))
    });

    // ---- Jobs: planning + deterministic parallel sum ---------------
    bench("jobs plan 10k tasks", 20, quick, || {
        let tasks: Vec<ma3d_jobs::TaskSpec> = (0..10_000)
            .map(|i| {
                let deps: Vec<String> = if i >= 10 {
                    vec![format!("t{}", i - 10)]
                } else {
                    Vec::new()
                };
                ma3d_jobs::TaskSpec {
                    id: format!("t{i}"),
                    dependencies: deps,
                    priority: (i % 4),
                    estimated_cost: 1 + (i % 7),
                }
            })
            .collect();
        let scheduler = ma3d_jobs::DeterministicJobScheduler::new(8).unwrap();
        let plan = scheduler.plan(&tasks).unwrap();
        black_box(plan.makespan_cost() as u64)
    });
    let values: Vec<f64> = (0..1_000_000).map(|i| 1.0 / (f64::from(i) + 1.0)).collect();
    bench("jobs deterministic sum 1M f64 (8 lanes)", 20, quick, || {
        let sum = ma3d_jobs::DeterministicParallel::sum_doubles(&values, 8, 4096).unwrap();
        black_box(sum.to_bits())
    });

    // ---- Net: Reed-Solomon encode ---------------------------------
    bench("net reed-solomon 8+3 x 1200B shards", 50, quick, || {
        let codec = ma3d_net::ReedSolomon::new(8, 3).unwrap();
        let data: Vec<Vec<u8>> = (0..8)
            .map(|shard| (0..1200).map(|i| (shard * 31 + i) as u8).collect())
            .collect();
        let parity = codec.encode_parity(&data).unwrap();
        black_box(u64::from(parity[0][0]))
    });

    // ---- Render core: culling + draw list -------------------------
    bench("render draw-list 50k items", 20, quick, || {
        let view = ma3d_render_core::Mat4::look_at(
            ma3d_physics::Vec3::ZERO,
            ma3d_physics::Vec3::new(0.0, 0.0, -1.0),
            ma3d_physics::Vec3::UP,
        );
        let proj =
            ma3d_render_core::Mat4::perspective_vulkan(60f32.to_radians(), 16.0 / 9.0, 0.1, 500.0);
        let frustum = ma3d_render_core::Frustum::from_view_projection(&proj.mul(&view), true);
        let mut state = 0x8765_4321u32;
        let items: Vec<ma3d_render_core::DrawItem> = (0..50_000)
            .map(|i| {
                let x = (xorshift(&mut state) % 2000) as f32 / 10.0 - 100.0;
                let y = (xorshift(&mut state) % 2000) as f32 / 10.0 - 100.0;
                let z = -((xorshift(&mut state) % 2000) as f32 / 10.0) - 1.0;
                ma3d_render_core::DrawItem {
                    entity: i,
                    mesh_id: i % 64,
                    material_id: i % 32,
                    queue: ma3d_render_core::RenderQueue::Opaque,
                    bounds: ma3d_physics::Aabb::from_center_half_extents(
                        ma3d_physics::Vec3::new(x, y, z),
                        ma3d_physics::Vec3::new(0.5, 0.5, 0.5),
                    )
                    .unwrap(),
                    distance_squared: 0.0,
                    lod: 0,
                    instance_group: 0,
                }
            })
            .collect();
        let (drawn, stats) = ma3d_render_core::DrawListBuilder::default().build(
            &items,
            &frustum,
            ma3d_physics::Vec3::ZERO,
        );
        black_box((drawn.len() + stats.batches) as u64)
    });
}

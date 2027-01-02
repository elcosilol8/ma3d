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

    // Physics diagnostics: candidate-pair counts behind the step
    // time above (honest counters from the world, not estimates).
    {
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
        let stats = world.last_step_stats();
        println!(
            "physics 2k step stats: {} candidate pairs (vs {} all-pairs), {} resolved, spatial_hash={}",
            stats.candidate_pairs,
            2_000 * 1_999 / 2,
            stats.resolved_pairs,
            stats.used_spatial_hash
        );
    }

    // Pre-settled sleeping pile, cloned per run so the bench times
    // sleeping steps only (plus a small clone).
    let settled_pile = {
        let mut world =
            ma3d_physics::PhysicsWorld::new(ma3d_physics::Vec3::new(0.0, -9.81, 0.0), 1.0 / 60.0)
                .unwrap();
        world
            .set_sleep_config(ma3d_physics::SleepConfig {
                enabled: true,
                ..ma3d_physics::SleepConfig::default()
            })
            .unwrap();
        world
            .add_static_plane(ma3d_physics::Plane::ground(0.0), 1.0, 1.0)
            .unwrap();
        for layer in 0..6 {
            for gx in 0..8 {
                for gz in 0..8 {
                    world
                        .add_sphere(
                            ma3d_physics::Vec3::new(
                                gx as f32 * 1.02,
                                0.6 + layer as f32 * 1.02,
                                gz as f32 * 1.02,
                            ),
                            0.5,
                            ma3d_physics::world::BodyParams::default(),
                        )
                        .unwrap();
                }
            }
        }
        for _ in 0..900 {
            world.step();
            if world.sleeping_body_count() == 384 {
                break;
            }
        }
        assert_eq!(world.sleeping_body_count(), 384, "pile must fall asleep");
        world
    };
    bench("physics sleeping pile 384 x60 steps", 20, quick, || {
        let mut world = settled_pile.clone();
        for _ in 0..60 {
            world.step();
        }
        black_box(world.state_hash())
    });

    bench("physics grid pairs 10k spheres", 20, quick, || {
        let n = 10_000usize;
        let mut state = 0x2468_ACE0u32;
        let mut px = Vec::with_capacity(n);
        let mut py = Vec::with_capacity(n);
        let mut pz = Vec::with_capacity(n);
        for _ in 0..n {
            px.push((xorshift(&mut state) % 10_000) as f32 / 100.0);
            py.push((xorshift(&mut state) % 10_000) as f32 / 100.0);
            pz.push((xorshift(&mut state) % 10_000) as f32 / 100.0);
        }
        let radius = vec![0.5f32; n];
        let include = vec![true; n];
        let mut grid = ma3d_physics::SpatialHashGrid::new(2.0);
        grid.rebuild(&px, &py, &pz, &include);
        let mut pairs = Vec::new();
        grid.candidate_pairs(&px, &py, &pz, &radius, 1.0, &mut pairs);
        black_box(pairs.len() as u64)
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

    // ---- Wave 8 modules -------------------------------------------
    bench("codecs lz4 compress 1MB", 20, quick, || {
        let packed = ma3d_codecs::lz4::compress_framed(black_box(&payload));
        black_box(packed.len() as u64)
    });
    let lz4_packed = ma3d_codecs::lz4::compress_framed(&payload);
    bench("codecs lz4 decompress 1MB", 20, quick, || {
        let back = ma3d_codecs::lz4::decompress_framed(black_box(&lz4_packed)).unwrap();
        black_box(back.len() as u64)
    });
    bench("audio reverb stereo 48000 frames", 20, quick, || {
        let mut reverb = ma3d_audio_dsp::SchroederReverb::new(48_000, 2.5, 0.5, 0.35).unwrap();
        let mut buffer: Vec<f32> = (0..96_000)
            .map(|i| ((i as f32) * 0.01).sin() * 0.5)
            .collect();
        reverb.process_block(&mut buffer);
        black_box(u64::from(buffer[95_999].to_bits()))
    });
    bench("audio svf lowpass 48000 samples", 50, quick, || {
        let mut filter = ma3d_audio_dsp::StateVariableFilter::new(
            48_000,
            2_000.0,
            0.707,
            ma3d_audio_dsp::SvfMode::Lowpass,
        )
        .unwrap();
        let mut buffer: Vec<f32> = (0..48_000)
            .map(|i| ((i as f32) * 0.01).sin() * 0.5)
            .collect();
        filter.process_block(&mut buffer);
        black_box(u64::from(buffer[47_999].to_bits()))
    });
    bench("ecs hierarchy build+propagate 20k", 20, quick, || {
        let mut hierarchy = ma3d_core_ecs::Hierarchy::new();
        for id in 0..20_000u32 {
            hierarchy
                .insert(
                    ma3d_core_ecs::Entity(id),
                    ma3d_core_ecs::Transform::from_translation([0.01, 0.0, 0.0]).unwrap(),
                )
                .unwrap();
            if id > 0 {
                hierarchy
                    .set_parent(
                        ma3d_core_ecs::Entity(id),
                        ma3d_core_ecs::Entity((id - 1) / 4),
                    )
                    .unwrap();
            }
        }
        let recomputed = hierarchy.propagate();
        let world = hierarchy
            .world_translation(ma3d_core_ecs::Entity(19_999))
            .unwrap();
        black_box(recomputed as u64 ^ u64::from(world[0].to_bits()))
    });
    let mut sort_values: Vec<i64> = {
        let mut state = 0x1357_9BDFu32;
        (0..200_000)
            .map(|_| i64::from(xorshift(&mut state) % 1_000_000))
            .collect()
    };
    bench("jobs par_sort 200k i64 (8 lanes)", 10, quick, || {
        let mut values = sort_values.clone();
        ma3d_jobs::parallel::par_sort(&mut values, 8, Ord::cmp);
        black_box(values[100_000] as u64)
    });
    sort_values.clear();
    bench("net snapshot delta 1000 entities", 50, quick, || {
        let build = |tick: u64, offset: f32| {
            let mut snapshot = ma3d_net::Snapshot::new(tick);
            for id in 0..1_000u32 {
                snapshot.entities.insert(
                    id,
                    ma3d_net::EntityState {
                        position: [id as f32 + offset, offset, 0.0],
                        velocity: [1.0, 0.0, 0.0],
                        flags: id % 4,
                        scalar: 100.0,
                    },
                );
            }
            snapshot
        };
        let baseline = build(10, 0.0);
        let current = build(11, 0.05);
        let delta = ma3d_net::encode_delta(&baseline, &current, &ma3d_net::Quantization::default())
            .unwrap();
        black_box(delta.len() as u64)
    });
    bench("render hiz build+test 512x512/10k", 20, quick, || {
        let depth = vec![0.5f32; 512 * 512];
        let pyramid = ma3d_render_core::DepthPyramid::build(&depth, 512, 512);
        let mut visible = 0u64;
        for i in 0..10_000 {
            let x = (i % 100) as f32 / 50.0 - 1.0;
            let y = (i / 100) as f32 / 50.0 - 1.0;
            if pyramid.is_visible([x, y], [x + 0.05, y + 0.05], 0.8) {
                visible += 1;
            }
        }
        black_box(visible)
    });
    bench("render mesh cache opt 40x40 grid", 20, quick, || {
        let size = 40usize;
        let stride = (size + 1) as u32;
        let mut indices = Vec::new();
        for y in 0..size as u32 {
            for x in 0..size as u32 {
                let a = y * stride + x;
                indices.extend_from_slice(&[a, a + 1, a + stride]);
                indices.extend_from_slice(&[a + 1, a + stride + 1, a + stride]);
            }
        }
        let optimized =
            ma3d_render_core::optimize_vertex_cache(&indices, (size + 1) * (size + 1), 32);
        black_box(optimized.len() as u64)
    });
    // ---- Wave 9: rotation / 6DOF / cascade / cached queries ----
    bench("world6 pile 200 boxes x 120 steps", 5, quick, || {
        let mut world =
            ma3d_physics::World6::new(ma3d_physics::Vec3::new(0.0, -9.81, 0.0), 1.0 / 60.0)
                .unwrap();
        world
            .add_static_plane(ma3d_physics::Plane::ground(0.0), 0.0, 0.8)
            .unwrap();
        let mut state = 0x2468_ACE0u32;
        for i in 0..200 {
            let jitter = (xorshift(&mut state) % 100) as f32 / 500.0 - 0.1;
            let params = ma3d_physics::Body6Params {
                orientation: ma3d_physics::Quat::from_euler_yxz(
                    jitter * 3.0,
                    jitter,
                    -jitter * 2.0,
                ),
                friction: 0.8,
                ..ma3d_physics::Body6Params::default()
            };
            world
                .add_box(
                    ma3d_physics::Vec3::new(
                        (i % 8) as f32 * 1.1 - 3.85 + jitter,
                        0.6 + (i / 8) as f32 * 1.05,
                        ((i / 8) % 3) as f32 * 1.1 - 1.1,
                    ),
                    ma3d_physics::Vec3::new(0.5, 0.5, 0.5),
                    params,
                )
                .unwrap();
        }
        world.step_n(120);
        black_box(world.state_hash())
    });
    {
        // Cascade vs brute force on a mixed-size scene: same pair
        // set (asserted), cascade timed alone.
        let mut state = 0x0BAD_F00Du32;
        let entries: Vec<ma3d_physics::CascadeEntry> = (0..5_000)
            .map(|i| {
                let unit = |state: &mut u32| (xorshift(state) >> 8) as f32 / (1u32 << 24) as f32;
                let center = ma3d_physics::Vec3::new(
                    unit(&mut state) * 400.0 - 200.0,
                    unit(&mut state) * 40.0 - 20.0,
                    unit(&mut state) * 400.0 - 200.0,
                );
                let half = 0.05 * (160.0f32).powf(unit(&mut state));
                ma3d_physics::CascadeEntry {
                    id: i,
                    aabb: ma3d_physics::Aabb::from_center_half_extents(
                        center,
                        ma3d_physics::Vec3::new(half, half * 0.7, half * 1.3),
                    )
                    .unwrap(),
                }
            })
            .collect();
        let expected = ma3d_physics::brute_force_overlap_pairs(&entries, 0.05).len();
        bench("cascade pairs 5k mixed sizes", 20, quick, || {
            let mut grid = ma3d_physics::CascadeGrid::new(0.5, 10).unwrap();
            grid.rebuild(&entries);
            let pairs = grid.candidate_pairs(0.05);
            assert_eq!(pairs.len(), expected, "cascade must match brute force");
            black_box(pairs.len() as u64)
        });
        bench(
            "cascade brute-force reference 5k (same scene)",
            5,
            quick,
            || black_box(ma3d_physics::brute_force_overlap_pairs(&entries, 0.05).len() as u64),
        );
    }
    bench("ecs cached query + par integrate 100k", 10, quick, || {
        let mut world = ma3d_core_ecs::World::new();
        let position = world.register_component("Position", 12).unwrap();
        let velocity = world.register_component("Velocity", 12).unwrap();
        let mut pos_bytes = [0u8; 12];
        let mut vel_bytes = [0u8; 12];
        for i in 0..3 {
            pos_bytes[i * 4..i * 4 + 4].copy_from_slice(&(i as f32).to_le_bytes());
            vel_bytes[i * 4..i * 4 + 4].copy_from_slice(&0.5f32.to_le_bytes());
        }
        for _ in 0..100_000 {
            world
                .create_entity(&[(position, &pos_bytes), (velocity, &vel_bytes)])
                .unwrap();
        }
        let mut cached =
            ma3d_core_ecs::CachedQuery::new(ma3d_core_ecs::Query::all(&[position, velocity]));
        let visited = cached.par_for_each_mut::<[f32; 3], _>(&mut world, position, 4, |_, p| {
            p[0] += 0.5 / 60.0;
            p[1] += 0.5 / 60.0;
            p[2] += 0.5 / 60.0;
        });
        black_box(visited as u64)
    });
    bench("audio lookahead limiter 48000 samples", 20, quick, || {
        let mut limiter = ma3d_audio_dsp::LookaheadLimiter::new(48_000, -1.0, 5.0, 100.0).unwrap();
        let mut buffer: Vec<f32> = (0..48_000)
            .map(|i| ((i as f32) * 0.05).sin() * 1.2)
            .collect();
        limiter.process_block(&mut buffer);
        black_box(u64::from(buffer[47_999].to_bits()))
    });
    bench(
        "audio loudness meter stereo 48000 frames",
        10,
        quick,
        || {
            let mut meter = ma3d_audio_dsp::LoudnessMeter::new(48_000, 2).unwrap();
            let buffer: Vec<f32> = (0..96_000)
                .map(|i| ((i as f32) * 0.13).sin() * 0.7)
                .collect();
            meter.process_block(&buffer);
            black_box(meter.integrated_lufs().map_or(0, f64::to_bits))
        },
    );
    bench("net reconciler predict+replay 600 ticks", 50, quick, || {
        let movement =
            |state: ma3d_net::KinematicState, input: ma3d_net::PlayerInput, _tick: u64| {
                let velocity = [input.move_axes[0] * 6.0, 0.0, input.move_axes[1] * 6.0];
                ma3d_net::KinematicState {
                    position: [
                        state.position[0] + velocity[0] / 60.0,
                        state.position[1],
                        state.position[2] + velocity[2] / 60.0,
                    ],
                    velocity,
                }
            };
        let mut reconciler =
            ma3d_net::Reconciler::new(256, ma3d_net::KinematicState::default()).unwrap();
        let input = ma3d_net::PlayerInput {
            move_axes: [1.0, 0.5],
            look_delta: [0.0, 0.0],
            buttons: 0,
        };
        for tick in 1..=600u64 {
            reconciler.predict(tick, input, movement);
            if tick % 6 == 0 && tick > 12 {
                let mut authoritative = ma3d_net::KinematicState::default();
                for t in 1..=(tick - 12) {
                    authoritative = movement(authoritative, input, t);
                }
                reconciler.reconcile(tick - 12, authoritative, movement);
            }
        }
        black_box(u64::from(reconciler.state().position[0].to_bits()))
    });
}

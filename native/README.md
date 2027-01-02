# Ma3d native core (Rust)

The hard, hot part of the engine in Rust; Kotlin orchestrates
above it and Rotlang stays the only game-authoring path.
Decision and migration rules: `docs/adr/0044-rust-native-core-kotlin-orchestration.md`.

## Layout

| Crate | System | Kotlin reference |
|---|---|---|
| `crates/ma3d-core-ecs` | Archetype ECS storage, query + cached queries/parallel chunks (wave 9), change ticks, command buffer, snapshot | `ecs/.../ArchetypeWorld.kt` |
| `crates/ma3d-physics` | Shapes, collisions, broadphase (brute/SAP/grid/cascade), fixed-step world, rotation/torque + OBB SAT/manifolds + 6DOF world (wave 9) | `physics/.../{Shapes,Collisions,Broadphase,RigidBody}.kt` (rotation has no Kotlin counterpart yet) |
| `crates/ma3d-jobs` | Deterministic scheduler, partitioning, parallel map/reduce, retry, frame budget | `core/.../DeterministicJobs.kt` |
| `crates/ma3d-audio-dsp` | Oscillator, ADSR, RBJ biquad, delay/chorus, compressor/limiter + lookahead limiter/gate/sidechain/loudness (wave 9), FFT, mixer | `audio/.../Dsp.kt` |
| `crates/ma3d-codecs` | Checksums, M3DZ container, int sequences, SHA-256, JSON (equivalence tooling) | `core/.../Compression.kt` |
| `crates/ma3d-net` | GF(256) Reed-Solomon FEC, RTT/congestion, UDP wire codec, ack, jitter buffer, prediction/reconciliation/rewind/priority (wave 9) | `net/.../{ForwardErrorCorrection,UdpReliableTransport}.kt` |
| `crates/ma3d-render-core` | Frustum culling, draw list + batches, LOD, clustered light assignment | renderer CPU contract |
| `crates/ma3d-native` | C ABI + raw JNI shim (cdylib/staticlib/rlib), batch physics/LZ4 surface | `AotNativeLibrary` pattern |
| `crates/ma3d-bench` | Benchmark harness binary | — |

Plus `include/ma3d_native.h` (C ABI), `kotlin-bindings/`
(`dev.ma3d.nativecore.NativeCore`, ready for the coordinator to
wire as a module), `equivalence/` (shared Kotlin<->Rust vectors)
and `CI.md` (proposed GitHub Actions jobs).

## Rules

- **Std-only.** Zero external crates. A new dependency needs an
  ADR-0044 amendment and a version-catalog entry first. Current
  dependency list for the catalog: *none* (rustc/cargo are
  toolchain, pinned by CI; edition 2021, `rust-version = 1.75`).
- **Determinism is contract**: same inputs, same outputs, every
  platform. No `target-cpu=native`, no fast-math, float operation
  order mirrors Kotlin, no hash-map iteration in outputs.
- **Typed errors, no panics across FFI**: status codes + last-error
  text, `catch_unwind` at every entry point.
- **Batch boundary**: flat buffers and opaque handles; never a JNI
  transition per entity/sample/packet.
- **Equivalence before default**: a system flips to Rust by
  default only when `equivalence/*.json` passes on both sides.

## Build and test

```sh
cd native
cargo test --workspace            # unit + equivalence tests
cargo build --release -p ma3d-native
cargo run --release -p ma3d-bench # honest local numbers
cargo clippy --workspace --all-targets
cargo fmt --check
```

Android (CI does this; locally needs the NDK linker configured):

```sh
cargo build --release -p ma3d-native --target aarch64-linux-android
cargo build --release -p ma3d-native --target x86_64-linux-android
```

## Wave 8 additions

- **Physics dense path**: spatial-hash broadphase over `SoA` columns
  with margin + sorted candidate pairs (brute force kept exact for
  small scenes / equivalence), opt-in sleeping with contact islands
  (union-find, wake-on-impact/force/removal), distance/spring/ball
  joints, ray/sphere-cast/overlap queries, batch spawn + flat state
  readback, per-step stats. Measured locally (release, this repo's
  bench): 2k spheres x60 steps 1833 ms -> ~294 ms with an identical
  state checksum; 13,795 candidate pairs instead of 1,999,000.
- **ECS**: hierarchy (TRS, world-matrix propagation with dirty
  subtrees, cycle rejection) and double-buffered event channels
  with reader cursors + missed-event accounting.
- **Jobs**: deterministic data-parallel primitives (stable parallel
  sort, scans, histograms, find/count/filter, block hash) whose
  results do not depend on lane count.
- **Audio DSP**: Schroeder/Freeverb-style reverb with RT60-derived
  feedback, TPT state-variable filter (all outputs at once,
  per-sample cutoff modulation), DC blocker, waveshapers, WAV
  PCM16/24/float32 encode/decode.
- **Codecs**: LZ4 block codec (spec format, framed wrapper),
  base64 standard/URL-safe + hex, delta/zigzag-varint streams,
  quantized float streams, RLE.
- **Net**: snapshot delta replication against an acked baseline
  (quantized, field masks, spawn/despawn), interpolation buffer
  with clamped extrapolation, NTP-style clock sync with drift
  regression + outlier rejection, token bucket, interest sets with
  hysteresis.
- **Render core**: Hi-Z depth pyramid occlusion tests, vertex-cache
  triangle reordering (ACMR measured), bounds/smooth normals,
  cascaded shadow split planning with texel-snapped bounds.
- **FFI/Kotlin**: batch spawn/step-N/body-states/sleeping/stats and
  LZ4 cross the boundary once per batch, never per body.

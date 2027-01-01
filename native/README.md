# Ma3d native core (Rust)

The hard, hot part of the engine in Rust; Kotlin orchestrates
above it and Rotlang stays the only game-authoring path.
Decision and migration rules: `docs/adr/0044-rust-native-core-kotlin-orchestration.md`.

## Layout

| Crate | System | Kotlin reference |
|---|---|---|
| `crates/ma3d-core-ecs` | Archetype ECS storage, query, change ticks, command buffer, snapshot | `ecs/.../ArchetypeWorld.kt` |
| `crates/ma3d-physics` | Shapes, collisions, broadphase (brute/SAP/grid), fixed-step world | `physics/.../{Shapes,Collisions,Broadphase,RigidBody}.kt` |
| `crates/ma3d-jobs` | Deterministic scheduler, partitioning, parallel map/reduce, retry, frame budget | `core/.../DeterministicJobs.kt` |
| `crates/ma3d-audio-dsp` | Oscillator, ADSR, RBJ biquad, delay/chorus, compressor/limiter, FFT, mixer | `audio/.../Dsp.kt` |
| `crates/ma3d-codecs` | Checksums, M3DZ container, int sequences, SHA-256, JSON (equivalence tooling) | `core/.../Compression.kt` |
| `crates/ma3d-net` | GF(256) Reed-Solomon FEC, RTT/congestion, UDP wire codec, ack, jitter buffer | `net/.../{ForwardErrorCorrection,UdpReliableTransport}.kt` |
| `crates/ma3d-render-core` | Frustum culling, draw list + batches, LOD, clustered light assignment | renderer CPU contract |
| `crates/ma3d-native` | C ABI + raw JNI shim (cdylib/staticlib/rlib) | `AotNativeLibrary` pattern |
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

# Ma3d native core (Rust)

Decision (Emanuel, 2027-01-01, ADR-0044): the hard, hot part of the
engine is written directly in Rust; Kotlin orchestrates above it;
Rotlang remains the only game-authoring path.

## What lives where

- **Rust (`native/`)**: ECS archetypes, physics 2D/3D, job system,
  renderer core (draw list, culling, clustered assignment), audio
  DSP, low-level networking, codecs/compression. Nine crates,
  std-only, zero external dependencies.
- **Kotlin**: Ma3d Studio, toolchain CLI, Gradle plugin, Rotlang
  LSP, editor, host API, and loading the native core via JNI
  (`:native-core` module, bindings in `native/kotlin-bindings/`).
- **Rotlang**: all game logic. Host functions reach the Rust core
  through the same bridge the AOT export already uses.

## Migration rules

1. One lane at a time, behind the **same Kotlin interface**.
2. **Equivalence first**: shared vectors in `native/equivalence/`
   must agree bit-exactly (or within declared float tolerance)
   between the Kotlin reference and the Rust implementation before
   any default flips.
3. The Kotlin implementation stays as fallback: if the native
   library fails to load, the engine runs pure Kotlin and logs the
   typed reason. It never crashes for a missing `.so`.
4. Errors cross the boundary as typed status + last-error text,
   never panics, never Kotlin exceptions.
5. Benchmarks are honest: best-of-N on the machine that ran them,
   checksummed, labeled shared-VM/CI where applicable.

## Build

```sh
cargo test --workspace --manifest-path native/Cargo.toml
cargo build --release -p ma3d-native --manifest-path native/Cargo.toml
# Android (CI): cargo ndk -t arm64-v8a -o native/jniLibs build --release
```

CI runs fmt/clippy/tests on Ubuntu, Windows and macOS, builds the
Android ABIs, and loads the built library from the Kotlin bindings
as a JNI round-trip test.

## Why Rust, why Kotlin stays

The split follows the work, not fashion. The hot core is dense,
cache-sensitive, deterministic numeric code — archetype iteration,
broadphase/narrowphase, job stealing, DSP, codecs — where Rust gives
native speed with memory safety and no GC pauses, and where the AOT
export already compiles Rotlang to Rust, so one native language
serves both. Kotlin keeps everything that benefits from the JVM
ecosystem and fast iteration: Studio (Compose UI), the toolchain,
the Gradle plugin, the LSP, and the host API surface game code
calls. The developer never chooses between them: game logic is
Rotlang, full stop — there is no second extension path, no C++ plugin
API, no Kotlin gameplay.

## The boundary contract

- **Batch, never per entity.** JNI crossings happen per frame or per
  job batch (a whole physics step, a whole draw list, a whole audio
  block). A per-entity crossing would eat the win in marshaling.
- **One callback table.** Host functions are ids in a stable table
  (`ROT_HOST_NAMES`), shared by the VM, the AOT library and the
  native core; new host functions are new ids, not new exports.
- **Typed errors only.** Status codes plus last-error text cross
  back; a Rust panic is a bug, caught at the boundary and reported
  as a typed failure, never unwound into the JVM.
- **Determinism is the equivalence bar.** Fixed-step simulation,
  seeded named RNG streams and deterministic iteration order must
  produce identical state hashes on the Kotlin reference and the
  Rust core; the shared vectors in `native/equivalence/` are the
  contract, run in CI on every OS.
- **Fallback is a feature.** A missing or incompatible native
  library degrades to pure Kotlin with a logged typed reason
  (`ma3d doctor` reports which core is active). Shipping never
  depends on the `.so` loading.

## Lane order and current state

Lanes migrate in dependency order — ECS + jobs first (everything
else stands on them), deterministic 2D physics next, renderer last
(it has the most platform surface). Wave 7 shipped the Cargo
workspace (9 crates, std-only), the C ABI + raw JNI shim, Kotlin
bindings and equivalence vectors; the Kotlin implementations remain
the default and the reference until each lane's equivalence and
benchmark gates pass. Declared limits (dense-scene physics speed,
real-device Android, real-GPU behavior) live in
`docs/honest-limits.md`. Spanish documentation is first-class: see
`docs/es/nucleo-nativo.md`.

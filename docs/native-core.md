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

# kmp-core

Kotlin Multiplatform core of Ma3d: the deterministic, platform-neutral
primitives the rest of the engine builds on.

## Layout

- `src/commonMain` — pure common code, no platform APIs:
  - `Fixed.kt` — Q16.16 fixed-point math, deterministic trig/log/exp,
    `FixedVec2`/`FixedVec3` for lockstep simulation.
  - `Rng.kt` — SplitMix64, xoshiro256**, PCG32 and a counter-based RNG.
    Same seed, same stream, every platform.
  - `Collections.kt` — ring buffer, stable priority queue, sparse set/map,
    bitset and an open-addressing int map with reproducible iteration order.
  - `TimeAndHash.kt` — tick time, fixed-step accumulator, FNV-1a/Murmur
    stable hashing, CRC-32, incremental state hasher.
  - `Binary.kt` — explicit-byte-order writer/reader, varints, checksummed
    frames, bit packing with quantized values.
  - `Platform.kt` — the only `expect` declarations: platform name,
    endianness and a monotonic clock for profiling (never for simulation).
- `src/jvmMain` — JVM actuals plus `ByteBuffer` bridges and a frame pacer.
- `InputActions.kt` — action-based input model shared by desktop and
  Android (bindings, contexts, remapping with conflict policies,
  evaluator, axis shaping, remap capture). Gameplay reads actions, never
  raw keys.
- `PlatformTargets.kt` — rollout model as data: desktop + Android first
  (GameActivity), web after, iOS final; Android API capabilities, renderer
  selection, quality tiers, zero-telemetry privacy contract, save slots.
- `src/androidMain` — Android actuals, prepared but **not compiled** (see
  Targets).
- `src/commonTest` / `src/jvmTest` — tests; common tests run on the JVM
  target today and will run on every future target unchanged.

## Targets

`jvm()` is always enabled; `js`/`wasmJs` (and gated `linuxX64`) compile in
CI with `-Pma3d.kmp.extraTargets=true`.

The Android target is **prepared, not enabled** (wave 5, honest status):
`androidTarget` needs the Android Gradle Plugin plus an Android SDK. AGP
is not in the version catalog (only `kotlin-android` is pinned) and the
build VM has no SDK, so enabling it now would break the main build for
everyone. The `androidMain` actuals are written and mirror `jvmMain`;
enabling is: add AGP to the catalog, apply `com.android.library` in
`kmp-core/build.gradle.kts`, declare `androidTarget {}` with compileSdk
34 / minSdk 24, and add a CI job with the SDK that compiles
`:kmp-core:compileKotlinAndroid` and runs the common tests on an
emulator. Until that CI exists, Android behavior of this module is
verified only through the common model tests on JVM and the
platform-android / android-app lanes — not on a device.

## Determinism contract

Everything in `commonMain` except `monotonicNanos()` is a pure function of
its inputs, computed with integer arithmetic where floating point could
differ between platforms. That is what replay, lockstep networking and
cross-platform state hashing rely on.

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
- `src/commonTest` / `src/jvmTest` — tests; common tests run on the JVM
  target today and will run on every future target unchanged.

## Targets

Only `jvm()` is enabled: it is the only target verifiable with the current
toolchain (no Android SDK, no Node, no Kotlin/Native sysroot in CI yet).
`build.gradle.kts` documents how to enable `androidTarget()`, `wasmJs` and
Native targets; each needs its `Platform.kt` actuals in the matching source
set. The common code itself needs no changes.

## Determinism contract

Everything in `commonMain` except `monotonicNanos()` is a pure function of
its inputs, computed with integer arithmetic where floating point could
differ between platforms. That is what replay, lockstep networking and
cross-platform state hashing rely on.

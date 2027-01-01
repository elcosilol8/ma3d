# ADR-0044: Rust native core, Kotlin orchestration

Status: accepted (Emanuel's decision, 2027-01-01; wave 7, native-core lane)

## Context

Through wave 6 Ma3d is ~348,778 lines of Kotlin: engine, Rotlang
VM/stdlib, Studio, toolchain, LSP, Gradle plugin, Android host and
the Rotlang AOT backend, which already emits Rust and loads it from
Kotlin through a raw-JNI shim (`docs/aot-pipeline.md`). The systems
that decide whether Ma3d can compete with Godot on performance —
ECS iteration, physics, the job system, the renderer, audio DSP,
low-level networking, codecs/compression — are exactly the systems
where GC pauses, boxing and JIT warmup hurt most, and where a game
engine wants dense memory, predictable latency and no runtime
surprises in the frame loop. Emanuel decided on 2027-01-01 that the
hard part moves to Rust directly, with Kotlin orchestrating above
it, and that the 700,000-line budget is not a ceiling: it can keep
growing afterwards.

## Decision

The engine splits into two layers with one boundary:

- **Rust native core** (`native/`, Cargo workspace, std-only,
  edition 2021): ECS hot storage/iteration, physics 2D/3D,
  deterministic job system, renderer CPU core and later the
  Vulkan/OpenGL backend, audio DSP, low-level networking
  (FEC/congestion/wire codec), codecs/compression. Crates per
  system: `ma3d-core-ecs`, `ma3d-physics`, `ma3d-jobs`,
  `ma3d-audio-dsp`, `ma3d-codecs`, `ma3d-net`, `ma3d-render-core`,
  plus `ma3d-native` (the FFI library) and `ma3d-bench`.
- **Kotlin orchestration**: Studio, toolchain, Gradle plugin, LSP,
  editor, asset pipeline, scene/gameplay logic that is not hot,
  platform hosts (desktop, Android GameActivity) and loading the
  native core via JNI. Nothing that is not hot is forced to move.
- **Rotlang stays the only game-authoring path.** Host functions
  keep calling through the existing bridge; when a host function is
  backed by a migrated system, it calls the Rust core. Game authors
  never see the split.

### The boundary

Same shape the AOT export already proves in production:

- A stable **C ABI** (`native/include/ma3d_native.h`, ABI version
  checked at load) for non-JVM hosts: dedicated server, tools,
  tests.
- A **raw JNI shim** in the same cdylib — no `jni` crate, no JNA,
  no Panama preview API; function pointers read from the `JNIEnv`
  table by stable index. One library file serves desktop JVM
  (`System.load`) and Android/ART (`System.loadLibrary` from
  `jniLibs`).
- **Typed errors only** (ADR-0029): status codes plus a last-error
  text buffer. Rust panics are caught with `catch_unwind` at every
  entry point and never cross the boundary; Kotlin exceptions are
  never thrown from native code.
- **Batch APIs**: flat buffers (ids + bounds, sample blocks, shard
  blocks) and opaque handles for stateful systems. Per-entity or
  per-sample JNI transitions in hot loops are forbidden by design.
- **Zero external crates** initially: std only, like the AOT
  generated code. Cross-compilation, licensing and determinism stay
  trivial. A future crate dependency must be justified here and
  listed for the Gradle version catalog before it lands.

### Migration by lanes, behind the same Kotlin interface

Migration is incremental and reversible, system by system:

1. The Kotlin implementation remains the reference and the fallback
   (unsupported platform, ABI mismatch, load failure: log the typed
   reason and run Kotlin).
2. The Rust implementation lands behind the same Kotlin interface
   the system already exposes (broadphase contract, physics world,
   biquad, scheduler plan, codecs...), selected at wiring time.
3. **Equivalence is mandatory**: shared vectors in
   `native/equivalence/*.json` pin both implementations to the
   same observable behaviour — exact bytes for codecs/wire formats,
   bit-exact f32 state for the physics step (same operation order,
   no FMA contraction), documented tolerances only where libm
   transcendentals (audio coefficients) may differ by ulps. This
   mirrors the VM-vs-AOT conformance approach. A system is not
   "migrated" until its vectors pass on both sides in CI.
4. Only then does the default flip to Rust for that system, per
   platform, with the Kotlin path kept until the Rust path has
   shipped and proven itself.

Wave 7 migrates the first five bounded hot systems this way: ECS
archetype storage/iteration, physics broadphase + fixed-step
world, deterministic job planning/partitioning, audio DSP
(biquad/oscillator/ADSR/mixer/FFT), and codecs (M3DZ, checksums,
int sequences, SHA-256) — plus net FEC/wire codec and the renderer
CPU core (culling, draw list, clustered light assignment) as the
next lanes' foundation. The GPU backend itself (Vulkan/OpenGL
command submission) stays behind the draw-list contract until its
own lane; clustered compute must match the CPU reference in
`ma3d-render-core`.

### Line budget accounting

The ~700,000-line budget is now reported as **Kotlin lines and
Rust lines separately**, both real (no filler, no generated code
counted, tests included in each language's count and labelled).
The budget is a floor for ambition, not a ceiling (Emanuel,
2027-01-01). Wave 7's native lane adds the first Rust tranche;
the coordinator reports the exact split at integration.

## Alternatives considered

- **Stay all-Kotlin and optimize** (value classes, primitive
  arrays, careful allocation): keeps one language, but the frame
  loop still pays GC and JIT variance, Android ART performance is
  the ceiling, and the AOT path already proved Rust loads cleanly.
  Rejected by Emanuel's decision.
- **C++ core**: the traditional engine choice, but manual memory
  management in the hottest, most concurrent code, weaker
  cross-compilation story, and Rotlang AOT already targets Rust —
  one native language for both. Rejected (Rust was already chosen
  over C for AOT on memory-safety grounds).
- **Kotlin/Native or KMP native targets**: shares Kotlin code, but
  the ecosystem, SIMD/threading control and Android story are
  weaker than Rust's, and it would not reuse the AOT Rust runtime.
  Rejected.
- **Big-bang rewrite**: throw away 348k lines and rebuild in Rust.
  Explicitly rejected: migration is by lanes behind interfaces,
  "sin tirar lo hecho".
- **`jni` crate / UniFFI / Gobley**: nicer bindings, but a
  dependency and codegen layer between us and a boundary we
  already operate by hand for AOT. Revisit if binding surface
  grows beyond hand maintenance; the C ABI stays regardless.

## Consequences and risks

- **Two toolchains in CI**: rustc/cargo matrices for
  Linux/Windows/macOS plus Android targets (aarch64, x86_64),
  caching, equivalence and bench jobs. Proposed in `native/CI.md`
  for the coordinator to integrate into `.github/workflows`.
- **JNI/Android risks**: symbol mangling must match the Kotlin
  binding exactly (all `external fun`s live in one companion
  object for uniform names); array region copies are GC-safe but
  cost a copy per batch (acceptable at block granularity, revisit
  with direct buffers only if profiling demands); handles must be
  closed deterministically (wrappers are `AutoCloseable` and
  double-close safe); 16 KB page-size Android devices need
  `max-page-size` linker flags in the Android build; each ABI
  ships its own `.so` in `jniLibs`, growing APK size per ABI.
- **Determinism discipline**: float operation order is part of the
  contract; no `target-cpu=native`, no fast-math, no FMA
  contraction, no hash-map iteration leaking into outputs. The
  equivalence vectors are the enforcement mechanism.
- **Debugging across the boundary**: native crashes are harder
  than Kotlin stack traces. Mitigations: typed errors instead of
  panics, `catch_unwind` everywhere, last-error text, and the
  Kotlin fallback path to bisect "is it the migration?".
- **Hiring/contribution surface**: contributors now need Rust for
  core work. The std-only rule and per-system crates keep the
  required Rust surface small and idiomatic.
- License stays Apache-2.0 for everything, native core included;
  zero external crates means zero transitive license notices today.

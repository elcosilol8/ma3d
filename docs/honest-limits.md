# Ma3d honest limits

This page states plainly what Ma3d does not do yet. It is updated every wave
and is part of every release report. A declared limit is acceptable; a hidden
one is not. Last updated: wave 6 (346k Kotlin lines, ~49% of the 700k
envelope; the envelope is a scope plan, not a quota, and no padding is added
to approach it).

## Platforms

- Desktop JVM (Windows/Linux/macOS) and Android are first-class and verified
  in CI: build+test on three OSes, Android GameActivity app in an emulator
  with instrumented tests and screenshot, GPU captures on lavapipe/llvmpipe,
  editor captures on three OSes, KMP js/wasmJs/linuxX64 tests.
- Android **real-device** behavior (gyro, gamepad, haptics, thermals) is
  unverified: only the CI emulator has run it.
- KMP Android target is wired behind `-Pma3d.kmp.androidTargets=true` and
  exercised by the CI android job; it is not part of the default offline
  build (AGP is only resolved when the gate is on).
- Web comes later, iOS last, consoles never (Emanuel's decision, ADR-0041).
  VR/AR is architecture-ready for OpenXR later, not implemented.

## Rendering

- Vulkan presenter with swapchain, clustered lights in the fragment shader,
  shadow cascades, frame graph execution and ID picking run on lavapipe in
  CI. That is a software Vulkan driver: real-GPU performance and driver
  quirks are unverified.
- Clustered light assignment is CPU-side (no compute assignment yet); Hi-Z
  culling, GPU profiler timestamps and the persistent particle system exist
  but are not wired into the presenter's draw path yet.
- TAA/temporal upscaling, volumetrics, decals, virtual texturing and SSR are
  deterministic CPU reference models with GPU-mirrored layouts, not GPU
  passes yet. Shadows cover directional light 0 with constant bias; the
  OpenGL path caps point lights at 16 (Vulkan: 256 clustered).
- The particle compute pipeline's lavapipe rejection (VK -13) was root-caused
  (nested SPIR-V Block) and fixed in wave 6; CI is the proof, not local runs.

## Language, stdlib and editor

- Rotlang is a full lexer/parser/checker/bytecode-VM with Kotlin-style syntax
  and its own identity, structured `suspend` coroutines with a deterministic
  scheduler, typed results (no exceptions), hot reload, LSP over stdio, and a
  Rotlang-to-Rust AOT backend. AOT does not lower `suspend` yet (clear
  diagnostic), and native AOT execution is verified in CI (rustc), not in
  the offline VM.
- The host API covers ECS/scenes, input, physics, render/HUD/UI, audio,
  animation, AI primitives, networking, save, assets, math, time, events,
  coroutines and headless simulation testing. Real network transport from
  script still goes through a shell hook (deterministic simulated transport
  in tests).
- Ma3d Studio (Compose, editor UI only) has docking, hierarchy, inspector,
  visual scripting nodes that generate Rotlang round-trip, history,
  profiler and capture-verified panels. The live profiler is fed by a seeded
  window until wired to the play loop; the deep inspector edits demo values
  until bound to the selected entity; AssetStudio is a model, not yet the
  Assets panel. No AI in Studio (ADR-0023), no official mods (ADR-0021),
  zero telemetry without exception (ADR-0027).

## Games

- Two flagships: Emberfall (3D, Rotlang edition with co-op rollback) and the
  2D campaign (20 levels, autopilot-proven). Emberfall's total Rotlang share
  including the legacy Kotlin edition is ~44%; deleting/migrating the legacy
  edition is the remaining lever. Dialog/quest localization EN/ES is partial
  outside wave-6 surfaces.

## Distribution

- Apache-2.0 for everything, no royalties. Maven publishing is prepared but
  **not published** until Emanuel buys the domain for `dev.ma3d:*`
  coordinates; dependencies are added manually/locally until then.
- The open package registry protocol (signed packages, resolver, lockfile)
  exists as models and CLI; there is no hosted registry yet. Ed25519 signing
  is correct against RFC 8032 vectors but BigInteger-based and not
  constant-time; session crypto likewise is not audited for adversaries.

## Determinism and scale

- Fixed-timestep simulation, seeded RNG, deterministic iteration, replay and
  rollback are tested on JVM and in CI. Cross-device float determinism on
  real Android hardware and real GPUs is unverified.
- Performance numbers come from shared CI runners and a shared VM, labeled
  as such wherever they appear.

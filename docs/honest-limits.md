# Ma3d honest limits

This page states plainly what Ma3d does not do yet. It is updated every phase
and is part of every release report. A declared limit is acceptable; a hidden
one is not.

## Platforms

- JVM desktop is the verified platform. Builds and tests run on JDK 21.
- Android runtime behavior is **unverified**: the build VM has no Android SDK
  or emulator. `platform-android` is pure-Kotlin lifecycle/touch/permission
  model code tested on JVM. It is not an Android app and does not claim to be.
- iOS, consoles and Web/Wasm are not targets and are not claimed.

## Rendering

- There is no GPU in the build VM. The reference renderer is a deterministic
  software PBR renderer (GGX shading, directional shadows, hemispheric IBL
  approximation, ACES tonemapping) producing framebuffer images headlessly.
- No Vulkan or OpenGL backend has been exercised. GPU performance, driver
  behavior and platform float differences are unverified.
- Image-based lighting is an analytic hemispheric approximation, not a
  prefiltered environment map pipeline yet.

## Language and editor

- Rotlang is a real lexer/parser/checker/bytecode-VM pipeline for a documented
  subset. It is not yet the full language of the mega-prompt Part II: no
  generics, no coroutines, limited stdlib. The subset is documented in the
  Rotlang guide and enforced by conformance tests.
- The editor is a tested command/session model plus a desktop window host.
  It is not yet a full Compose editor with viewport gizmos and material graph.

## Scale

- Line budgets in the mega-prompt (700,000 total) measure scope ambition, not
  a quota. Every phase reports its real line count and the numeric gap.
  Padding code to approach a budget is treated as falsification.
- Performance numbers come from a shared VM (4 cores, no GPU) and are labeled
  as such wherever they appear.

## Determinism

- Fixed-timestep simulation, seeded RNG streams, deterministic iteration and
  reproducible cooking are tested on JVM. Determinism across GPU drivers and
  Android devices is unverified because those lanes do not exist yet.

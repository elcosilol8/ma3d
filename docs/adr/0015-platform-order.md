# ADR-0015: Platform order

Status: accepted (Emanuel, 2026-12-31)

## Decision

Platforms in order:

1. **Desktop (Windows/Linux/macOS) and Android** — first class first.
   Desktop: LWJGL OpenGL/Vulkan, Ma3d Studio. Android: GameActivity
   (ADR-0009), Vulkan/OpenGL ES, Studio Android.
2. **Web later** — Kotlin/Wasm + WebGPU (kmp-core already compiles
   wasmJs/js behind a gate; the render backend is a new leaf module).
3. **iOS last** — Kotlin/Native + Metal.

## Consequences

- Architecture stays portable now: KMP core and Rotlang must not bind
  to the JVM; platform backends (GPU, audio, input, filesystem) are
  leaf modules behind interfaces, addable without rewriting the
  engine. Wave 4 already follows this (kmp-core js/wasmJs/linuxX64
  gated targets, gpu-lwjgl leaf, android-app standalone).
- CI proves desktop (ubuntu/windows/macos) + Android emulator every
  wave; web/iOS enter CI when their backends land, not before.
- Rotlang AOT (ADR-0013) targets native libs per platform in the same
  order; bytecode export covers all platforms from day one.

# ADR-0007: LWJGL GPU backend and Compose editor GUI dependencies

Status: accepted (wave 3, 2026-12-31).

Core engine modules stay Kotlin-stdlib-only. Two platform/presentation
modules add production dependencies, recorded in gradle/libs.versions.toml:

- `gpu-lwjgl` uses LWJGL 3.3.6 (core, GLFW, OpenGL, Vulkan; BSD-3-Clause)
  for the native GPU backend, with per-OS natives at runtime and a CPU
  fallback when no display/GPU is present.
- `editor-gui` uses Compose Multiplatform 1.7.3 desktop artifacts and
  Skiko 0.8.18 (Apache-2.0) for the visual editor, with headless
  ImageComposeScene captures for CI.

Both are leaf modules: nothing in the core depends on them, so the engine
keeps building and testing without native libraries.

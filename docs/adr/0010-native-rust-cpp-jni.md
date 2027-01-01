# ADR-0010: Native C++/Rust via JNI where it truly helps

Date: 2026-12-31. Status: accepted (Emanuel's explicit permission).

Very low-level parts may be written in C++ or Rust, integrated with
Kotlin via JNI, where the low level genuinely helps. Natural
candidates: Vulkan/GPU backend, high-performance physics, codecs,
audio DSP, networking.

Rules:

- The core stays Kotlin/KMP; Rotlang remains the only path for game
  logic. Native code sits behind Kotlin interfaces with a pure-Kotlin
  fallback where viable.
- Evaluate real Gradle plugins for Rust/JNI in KMP (for example
  rust-gradle-plugin, Gobley, or current alternatives): check
  licenses and maintenance, use the one that fits, and record it in
  this ADR's follow-ups and the version catalog.
- Per-platform binaries are built and verified in CI
  (ubuntu/windows/macos/android), no secrets, licenses recorded.
- Do not rewrite for its own sake: native only where it truly pays.

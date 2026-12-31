# ADR-0004: KMP conversion point decided in Phase 1

Date: 2026-12-30
Status: accepted

## Context

ADR-0001 deferred the KMP conversion decision to Phase 1, before platform
code grows. The VM still has no Android SDK or emulator and no GPU. The
vertical slice is being built now: software PBR renderer, Swing window,
physics, Rotlang VM, editor model.

## Decision

- Engine logic modules (math, ecs, core, render submission, render-pbr,
  physics, assets, rotlang, rotlang-vm, editor model, audio, i18n,
  telemetry, a11y) stay Kotlin/JVM for the slice, written in common-style
  Kotlin: no JVM-only APIs in logic code except where a module is explicitly
  a platform module. Known exceptions are recorded per module.
- Platform code is isolated: `platform-jvm` owns Swing/Java2D and desktop
  input. A future `platform-android` owns Android lifecycle/input/audio and
  must not leak Android types into logic modules.
- The KMP conversion happens at the Phase 6 boundary, when an Android SDK
  lane exists to verify it. Converting earlier would produce an unverifiable
  multiplatform build: common code that is never compiled for a second
  target is a claim, not evidence.
- Until then every report states plainly: JVM desktop verified, Android
  unverified, GPU backend unverified (software renderer is the reference).

## Consequences

- Gate G1/G2 do not claim KMP. The registry carries the conversion as a
  Phase 6 item with this ADR as its decision record (MA3D-101 closed by
  decision, conversion itself tracked in Phase 6).
- Logic code reviews reject new JVM-only dependencies in logic modules.

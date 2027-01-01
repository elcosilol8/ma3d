# Migration notes

## Phase 0 -> Phases 1-7 (2026-12-30)

- No public Phase 0 contract was broken: math, ECS `World`, scene, render
  submission, assets, Rotlang host API, editor commands and testkit keep
  their signatures. New capability arrived as new modules
  (`render-pbr`, `physics`, `rotlang-vm`, `platform-jvm`, `audio`, `net`,
  `content`, `gameplay`, `animation`, `cli`, `bench`, `i18n`, `a11y`,
  `telemetry`, `rotlang-stdlib`, `platform-android`) and additive APIs
  (`ArchetypeWorld`, deterministic jobs, editor session/codec/prefabs).
- `Lexer.kt` originally contained two raw NUL bytes in char literals; they
  are now written as the equivalent unicode escape. No behavior change.
- Scene files: format `ma3d-scene 1` (name, hierarchy, local transform,
  entity reference). Future versions must keep reading v1; the codec
  rejects unknown future versions explicitly.
- Rotlang scripts written against the Phase 1 subset keep running; the
  checker is stricter than a dynamic language by design (undeclared names,
  immutable assignment, arity and return types are compile errors).

## Known breaking-risk areas

- KMP/Android conversion (ADR-0004) will move platform code behind
  expect/actual or interfaces; logic modules were written common-style to
  keep that mechanical, but it has not been done or verified.
- A future GPU backend will sit behind the existing draw-list contract;
  the software PBR renderer is a reference, not the shipping path.

## Wave 5: telemetry module removed (ADR-0027)

- The `telemetry` module (consent-gated events from the early phases)
  is deleted, along with its `settings.gradle.kts` entry and its
  Maven description. Zero telemetry means the code path does not
  exist: nothing in Studio, the toolchain or the runtime sends
  analytics, and there is no opt-in to turn on. Local diagnostics
  stay local (`ma3d doctor`, structured check diagnostics, the LSP
  `--log-file`, export reports) and are shared only when the user
  chooses to share them.
- New toolchain surfaces: `ma3d export` (AOT Rotlang -> Rust ->
  native library), `ma3d lsp` (Rotlang language server over stdio)
  and the `dev.ma3d` Gradle plugin for game projects. See
  `docs/adr/0042-toolchain-plugin-lsp-export.md`.

# Getting started with Ma3d

Ma3d is a deterministic-first, Unreal-lite game engine in Kotlin with its own
scripting language, Rotlang. This guide builds the engine, runs the samples,
and creates a first project.

## Requirements

- JDK 21. If it is missing, the build scripts download a pinned Temurin
  JDK 21 and Gradle 8.14.3 user-level into `../toolchains`, verifying
  official SHA-256 checksums. Nothing is installed system-wide.
- No GPU is required: the reference renderer is a deterministic software
  PBR renderer. Android is not required and is unverified (see
  `honest-limits.md`).

## Build and test

```bash
./tools/build.sh        # style check + assemble every module
./tools/test.sh         # unit, contract, golden and conformance tests
./tools/ci-local.sh     # CI stages locally + sample determinism + line count
python3 tools/count-lines.py
```

## Run the samples

```bash
./tools/run-sample.sh --seed 42 --ticks 600   # hello-engine, prints stateHash
```

The vertical slice sample renders a PBR scene headlessly, moves a character
with Rotlang-tuned movement, collects a rotating pickup, and writes frame
captures plus a frame-time report. Its README documents the exact commands
and the honest limits of the slice.

## Create a project

```bash
./gradlew :cli:run --args="new my-game"
./gradlew :cli:run --args="check my-game"
./gradlew :cli:run --args="cook my-game"
```

A project is a directory with `ma3d.project`, `scripts/` (Rotlang sources)
and `assets/`. Cooking writes `cooked/manifest.txt` with a content hash per
asset in sorted order; cooking the same tree twice is byte-identical.

## Where things live

- Engine logic: `math`, `ecs`, `core`, `render`, `render-pbr`, `physics`,
  `assets`, `content`, `gameplay`, `audio`, `net`.
- Rotlang: `rotlang` (host API), `rotlang-vm` (lexer/parser/checker/VM),
  `rotlang-stdlib`.
- Editor: `editor` (session/command model), `platform-jvm` (desktop window).
- Cross-cutting: `bench`, `cli`, `i18n`, `a11y`, `testkit` (no telemetry module: ADR-0027, zero telemetry).
- Decisions: `docs/adr/`. Limits: `docs/honest-limits.md`.

# Getting started with Ma3d

Ma3d is a deterministic-first, Unreal-lite game engine with its own
language, Rotlang. All game logic is written in Rotlang; Kotlin is the
engine and toolchain, and the hard, hot core is Rust (ADR-0044). This
guide builds the engine, runs the samples, and creates a first project.
Spanish documentation is first-class: see `docs/es/primeros-pasos.md`.

## Requirements

- JDK 21. If it is missing, the build scripts download a pinned Temurin
  JDK 21 and Gradle 8.14.3 user-level into `../toolchains`, verifying
  official SHA-256 checksums. Nothing is installed system-wide.
- No GPU is required: the reference renderer is a deterministic software
  PBR renderer; the real GPU backend uses LWJGL (OpenGL/Vulkan) and is
  verified in CI with lavapipe/llvmpipe.
- Android uses AndroidX Jetpack GameActivity and is verified on a CI
  emulator; a real device is not yet verified (see `honest-limits.md`).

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

The flagship games live in `samples/`: Emberfall (co-op action RPG,
Act III the Oathbound Deep) and Shardhold/Rotfall in
`samples/arena-game`, and the 2D flagship (forty campaign levels in
ten worlds plus Puzzle Endless) in `samples/puzzle-game`. See
`docs/flagships.md`. The vertical slice renders a PBR scene headlessly
with Rotlang-tuned movement and frame captures.

## Create a project

```bash
./gradlew :cli:run --args="new my-game"
./gradlew :cli:run --args="check my-game"
./gradlew :cli:run --args="cook my-game"
```

A project is a directory with `ma3d.rot` (declarative Rotlang DSL,
schema-validated: name, entry, targets, window, rendering, physics,
assets, dependencies), a generated `ma3d.lock`, Rotlang sources and
open-format assets the toolchain cooks to its runtime format. A game
enters through `scene game` (`main` in `ma3d.rot` points at the
principal file); `fun main()` is optional, for tools, tests and AOT.
Cooking the same tree twice is byte-identical. The full command
reference is `docs/toolchain.md`; `ma3d verify` is the CI gate and
`ma3d completions <shell>` installs shell completions.

## Where things live

- Engine logic: `math`, `ecs`, `core`, `render`, `render-pbr`, `gpu-lwjgl`,
  `physics`, `assets`, `content`, `gameplay`, `audio`, `net`, `animation`,
  `kmp-core`, `platform-jvm`, `platform-android`, `android-app`.
- Native core: `native/` (Rust crates) + `native-core` (Kotlin/JNI loading,
  pure-Kotlin fallback). See `docs/native-core.md`.
- Rotlang: `rotlang` (host API), `rotlang-vm` (lexer/parser/checker/VM,
  AOT to Rust), `rotlang-stdlib`.
- Studio: `editor` (session/command model), `editor-gui` (Compose, editor
  UI only; the game viewport is direct GPU).
- Cross-cutting: `bench`, `cli`, `i18n`, `a11y`, `testkit`, `build-logic`
  (Gradle plugin `dev.ma3d`). No telemetry, no exceptions (ADR-0027).
- Brand: identity D2, minimalist white on black with extruded 3D
  typography (`docs/brand.md`, assets in `brand/`).
- Decisions: `docs/adr/`. Limits: `docs/honest-limits.md`.

## License

Apache-2.0 for everything: engine, Rotlang, Studio and toolchain, with
no royalties for commercial games. The Ma3d name and mark belong to
Emanuel.

<p align="center">
  <img src="brand/ma3d-logo.png" alt="Ma3d" width="560">
</p>

# Ma3d

Ma3d is a deterministic-first, Unreal-lite game engine in Kotlin with its own
scripting language, Rotlang. Phases 0-7 of the roadmap have been executed as
verifiable increments: every phase delivered real, compiling, tested code,
declared its numeric gap against the ~700,000-line envelope, and stated its
honest limits instead of padding. The current total is far below the
envelope; see `docs/honest-limits.md` and the state registry outside this
repo (`../ma3d-state/registry.md`).

## Build and run

Requirements: JDK 21. If it is not installed, the scripts download a pinned
Temurin JDK 21 and Gradle 8.14.3 user-level into `../toolchains` (never
system-wide), verifying official SHA-256 checksums.

```bash
./tools/build.sh        # style check + assemble every module
./tools/test.sh         # unit + contract tests
./tools/run-sample.sh   # headless deterministic sample, prints state hash
./tools/ci-local.sh     # CI stages 1-3 locally + sample determinism + line count
python3 tools/count-lines.py
./gradlew :samples:vertical-slice:run --args="build/frames"
./gradlew :samples:ui-hud:run
./gradlew :cli:run --args="help"
```

## Modules

| Module | What it contains |
|---|---|
| `math` | Vec2/Vec3, quaternion, Mat4, Transform. Pure, deterministic. |
| `ecs` | Entity/World deterministic queries + archetype storage with change ticks. |
| `core` | Scene hierarchy, fixed-step clock, state hasher, deterministic jobs. |
| `render` | Draw-list submission contract + recording headless backend. |
| `render-pbr` | CPU Cook-Torrance PBR raycast reference: shadows, fog, post chain, particles, debug views, 60-scene golden suite. No GPU. |
| `physics` | Shapes/collisions, rigid bodies, capsule character controller, raycast, triggers. 10,000-step determinism tested. |
| `audio` | PCM clips, spatial gain/pan, deterministic mixer, WAV writer. |
| `animation` | Skeletons, pose blending (quaternion slerp), keyframed clips. |
| `gameplay` | Locomotion animator, rotating pickup, HUD model. |
| `content` | OBJ importer, glTF summary + embedded-buffer mesh decode, texture mips, WAV decode, SDF generation. |
| `assets` | Stable asset IDs, content hash, importer contract, catalog. |
| `rotlang` | Host API: typed values, function registry, checked calls. |
| `rotlang-vm` | Lexer, parser, checker, bytecode compiler, sandboxed VM, hot reload, formatter, LSP payload models, debugger facade. |
| `rotlang-stdlib` | Host-registered pure stdlib functions + seeded script RNG. |
| `editor` | Headless session model: hierarchy, selection, inspector, gizmos, keyboard workflow, prefabs, play/stop, scene codec, profiler/browser/material models. No GUI. |
| `platform-jvm` | Input state + Swing window adapter (headless-contract verified). |
| `platform-android` | Pure-Kotlin lifecycle/touch/permission models. Android runtime unverified. |
| `net` | Input frames, snapshots/deltas/codec, loopback transport. No sockets. |
| `cli` | `new`, `check`, `cook`, `help`; deterministic cook manifest. |
| `bench` | Benchmark harness + frame-time recorder. |
| `i18n` / `a11y` | EN/ES strings + pseudo-locale; UI audit + contrast. Zero telemetry (ADR-0027): no telemetry module. |
| `testkit` | Manual clock, seeded RNG streams, fakes. |
| `samples/hello-engine` | Headless deterministic simulation. |
| `samples/vertical-slice` | Renderer + character + Rotlang hot reload + editor flow + audio + frame times, one deterministic run. |
| `samples/ui-hud` | Touch HUD, Rotlang scoring, i18n labels, a11y audit. |
| `build-logic` | Gradle convention plugin (Kotlin JVM, explicit API, warnings as errors). |

## Honest limits

- **JVM verified only.** KMP conversion and Android runtime are not done or
  verified (ADR-0001, ADR-0004); `platform-android` is a JVM-tested model.
- **No GPU renderer.** `render-pbr` is a CPU raycast reference (ADR-0005);
  hemispheric ambient approximates IBL. No Vulkan/OpenGL verification.
- **Editor is a model, not a GUI** (ADR-0006); the Swing window is
  headless-contract verified only, never visually tested in this VM.
- **Rotlang is a subset** (see `docs/rotlang-guide.md`): no classes,
  generics, lambdas, modules or coroutines; host values limited to the
  frozen `RotValue` set.
- **Remote CI has not run**: no authorized remote repository. The local
  equivalent (`tools/ci-local.sh`) is what is executed and reported.
- **Line budget**: the ~700,000-line envelope was not approached; actuals
  are printed by `tools/count-lines.py` and recorded per phase in the
  registry. No padding was added to close the gap.

## License

Ma3d — engine, Rotlang, Ma3d Studio and the Ma3d Toolchain — is
licensed under the **Apache License 2.0** (see `LICENSE` and
`NOTICE`). Open model, no royalties; you can build and ship games,
including commercial ones, without owing Ma3d anything. The Ma3d name
and brand belong to Emanuel.

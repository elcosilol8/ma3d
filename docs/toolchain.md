# Ma3d Toolchain reference

The Ma3d Toolchain is the command line Ma3d Studio drives. Every
operation Studio offers for a project is available headlessly here,
with the same behavior, so terminals and CI never get a second-class
path. This is the reference; `ma3d help <command>` prints the same
information from the binary itself, and shell completions are
generated from that same table (`ma3d completions <shell>`), so the
three can never drift apart.

Spanish documentation is first-class: see `docs/es/toolchain.md`.

## The project model in one paragraph

A project is a directory with `ma3d.rot` — a declarative Rotlang DSL
file, schema-validated, holding the project name, entry point,
targets, window, rendering, physics, assets and dependencies — plus
`ma3d.lock`, the generated lockfile that pins dependency versions
(never hand-edited; `ma3d lock` regenerates it). Game logic lives in
`.rot` scripts under `scripts/`; assets live in open formats
(glTF/PNG/OGG/WAV/TTF) under `assets/` and are cooked to Ma3d's
runtime format by the toolchain. A game does not need a `main()`
function: it enters through the `scene game` declaration, with
`ma3d.rot`'s `main` key pointing at the principal file. `fun main()`
remains available for standalone programs, tools, tests and the AOT
export entry. `ma3d verify` checks exactly this entry rule.

## Daily commands

| Command | What it does |
| --- | --- |
| `ma3d new <name> [--template empty\|2d\|3d] [--force]` | Scaffold a complete, checkable project |
| `ma3d templates [id]` | List templates, or show one template's files |
| `ma3d check [dir] [--strict]` | Validate layout/descriptor/manifest, compile every script |
| `ma3d run [dir] [--frames N] [--dt S]` | Run the entry, optionally step fixed frames headlessly |
| `ma3d run file.rot [fn]` | Run a single Rotlang script |
| `ma3d cook [dir] [--clean]` | Deterministic `cooked/manifest.txt` + `cooked/package.ma3dpak` |
| `ma3d build [dir] [--output <dir>] [--strict]` | Check + cook + distributable package + build report |
| `ma3d clean [dir]` | Remove `cooked/` and `build/` outputs |
| `ma3d info [dir]` | Project name, entry, script/asset/test counts |
| `ma3d lock [dir]` | Generate `ma3d.lock` pinning `ma3d.rot` dependencies |
| `ma3d migrate [dir]` | Migrate/generate `ma3d.rot` at the current schema |

With no directory argument, the project is discovered by walking up
from the working directory, like `git`. A `.rot` argument to
`run`/`check` targets that single script instead of a project.

Cooks and builds are deterministic: inventories sort by
project-relative path, no timestamps are embedded, and the same
input tree produces a byte-identical manifest and package with the
same content hash on every OS. Packages are read back and
hash-verified before the command reports success.

## Health, census and the CI gate

| Command | What it does |
| --- | --- |
| `ma3d doctor [dir]` | Environment health: JDK, project, Android SDK, disk, rustc |
| `ma3d audit [dir]` | Deep project audit: lock consistency, entry/scripts/tests, asset inventory |
| `ma3d stats [dir]` | Census: script lines, scenes, functions, declarations, assets, TODOs |
| `ma3d graph [dir] [--format text\|dot\|mermaid]` | Scene graph: declared scenes, navigation edges, unreachable and dangling targets |
| `ma3d verify [dir] [--strict]` | The CI gate in one command (below) |
| `ma3d inspect <asset>` | Cooker-eye view of an asset (Ogg/EXR/KTX2/signed package facts) |
| `ma3d bundle verify <bundle.zip>` | Deterministic-export bundle verification |

`ma3d verify` is the command CI should run. In one pass it checks:

1. Layout and descriptor validity (the `check` diagnostics).
2. The entry rule: `scene game` declared, or `fun main()` for
   tools/tests. Neither is an error.
3. `ma3d.lock` presence (a warning; `--strict` makes it fail).
4. Determinism lint: gameplay scripts must not read wall-clock time
   (`currentTimeMillis`, `nanoTime`) or unseeded randomness
   (`random()`, `Math.random`, `Random(...)`). Seeded named streams
   (`rngRange(..., "ai")`) and the fixed-step clock are the contract
   that makes replays and rollback netcode possible.
5. Scene graph sanity: every `sceneGo`/`scenePush`/`sceneEnter`
   target is a declared scene.
6. Rotlang tests exist under `tests/` (first-class testing).

`ma3d graph --format dot` emits Graphviz and `--format mermaid`
emits a Mermaid flowchart (dangling targets dashed red), so Studio,
CI and docs can draw the scene graph without a second parser.

## Export and AOT

| Command | What it does |
| --- | --- |
| `ma3d export-plan [dir] [--target host\|linux\|windows\|macos]` | Dry run: crate, Rust triple, library name, entry kind, host-call census |
| `ma3d export [dir\|file.rot] [--target ...] [--emit-only]` | Rotlang → Rust → native library (`.so`/`.dll`/`.dylib`) + C header + report |
| `ma3d export --verify <dir>` | Re-hash an export against its report |

Development runs Rotlang as bytecode on the VM with hot reload; the
standard export ships optimized bytecode; the AOT export is the
maximum-performance path: Rotlang compiles to Rust, rustc compiles
that to a native library, and the Kotlin runtime loads it through
the C ABI + JNI shim. Errors cross the boundary as typed status
values, never panics or exceptions. `export-plan` asserts that
whole plan in CI before paying for rustc — it writes nothing and
fails when no entry (`scene game` / `fun main`) is declared. See
`docs/aot-pipeline.md` for the full path and `docs/native-core.md`
for how the Rust core and Kotlin orchestration split.

Missing rustc is diagnostic `E602` with install guidance; the crate
is still generated. Cross targets need `rustup target add <triple>`
first. The toolchain never bundles or downloads a compiler.

## Packages and registry

| Command | What it does |
| --- | --- |
| `ma3d registry search <query> --index <file>` | Search a registry index |
| `ma3d registry resolve <name[@req]>... --index <file> [--lock <file>] [--write]` | Resolve and optionally pin into the lockfile |
| `ma3d registry info <name> --index <file>` | Versions and dependencies of a package |
| `ma3d registry verify <signed.ma3dpak> [--key <hex>]` | Verify a signed package (Ed25519) |

The registry is offline-first and file-based: the open registry is
served as static files, resolution is deterministic, and nothing
here publishes anywhere. The engine runtime will be published to
Maven as `dev.ma3d:*` when the domain is registered; until then,
dependencies are added locally. There is no paid store yet — open
registry first, store later.

## Rotlang tools and LSP

`ma3d rot <cmd>` groups the language tools; several also work at the
top level:

- `run` / `check` — execute or compile a script.
- `fmt` — the formatter (idempotent, emits primary syntax).
- `test` — Rotlang tests, first-class in the language.
- `docs` / `examples` — generated API docs and the example library.
- `repl`, `disasm`, `transpile` — interactive and inspection tools.
- `lsp` — the Rotlang language server over stdio: incremental sync,
  diagnostics, completion, hover, definition, references, rename,
  formatting, symbols, semantic tokens, inlay hints. Logs go to
  stderr or `--log-file`, never stdout. Any editor can drive it;
  Studio and JetBrains IDEs are the reference clients.

## Shell completions

```sh
ma3d completions bash > ~/.local/share/bash-completion/completions/ma3d
ma3d completions zsh  > "${fpath[1]}/_ma3d"
ma3d completions fish > ~/.config/fish/completions/ma3d.fish
ma3d completions powershell >> $PROFILE
ma3d completions elvish > ~/.config/elvish/lib/ma3d.elv
```

Completions are generated from the same command table as
`ma3d help`, including each command's summary, so they are correct
by construction for the toolchain version that generated them.

## Contracts

- **Exit codes** are stable: `0` ok, `1` problem found, `2` usage
  error. CI can branch on them.
- **`--json`** anywhere switches to machine-readable output: exactly
  one JSON object on one stdout line, with `command`, `ok`,
  `exitCode` and command-specific fields. Diagnostics carry stable
  codes (`E1xx` layout, `E2xx` descriptor, `E3xx` scripts, `E4xx`
  package, `Wxxx` warnings). Studio and CI parse this; humans get
  prose.
- **Zero telemetry** (ADR-0027): no command phones home, ever.
  Diagnostics are local files the user may choose to share.
- **Determinism**: same input tree, same bytes, same hash — cooks,
  builds, registry resolution, fuzzing seeds and the verify gate.
- **Apache-2.0** for engine, Rotlang, Studio and toolchain, with no
  royalties for commercial games. The Ma3d name and mark (identity
  D2: minimalist white on black, extruded 3D typography) belong to
  Emanuel; see `docs/brand.md`.

## Packaging

```sh
./gradlew :cli:installDist   # build/install/ma3d/bin/ma3d (+ .bat)
./gradlew :cli:distZip       # ma3d-toolchain distribution zip
./gradlew :cli:distTar       # ma3d-toolchain distribution tar
```

The distribution is the `ma3d` launcher plus runtime jars and the
CLI README. It needs a JDK 21 on the target machine
(`ma3d doctor` verifies) and nothing else.

## Troubleshooting

- **`ma3d doctor` first.** It reports JDK, project layout, Android
  SDK, disk and rustc with the same diagnostic codes CI sees; most
  "works on my machine" differences are visible there.
- **Exit code 1 vs 2.** `1` means the project/toolchain found a
  problem (read the diagnostic code: `E1xx` layout, `E2xx`
  descriptor, `E3xx` scripts, `E4xx` package, `E602` missing rustc);
  `2` means the command line itself is wrong — `ma3d help <command>`
  prints the exact usage, and unknown commands suggest the closest
  match.
- **Verify fails on determinism.** A gameplay script read wall-clock
  time or unseeded randomness. Replace it with the fixed-step clock
  (`dt`, tick counters) and seeded named RNG streams
  (`rngRange(..., "ai")`); replays and rollback depend on it.
- **Verify fails on entry.** Declare `scene game` in the principal
  file (`main` in `ma3d.rot`) for a game, or `fun main()` for a
  tool/test. `ma3d export-plan` shows which entry an export sees.
- **Graph shows dangling scenes.** A `sceneGo`/`scenePush` target
  has no `scene` declaration; `--format mermaid` draws them dashed
  red. Unreachable scenes are warnings in text form, not failures.
- **Export says E602.** rustc is missing or the cross target is not
  installed; the crate is still generated. Install Rust via rustup
  and `rustup target add <triple>` for cross targets. The toolchain
  never downloads a compiler for you.
- **Lockfile drift.** `ma3d.lock` is generated; if `ma3d audit`
  reports it stale, run `ma3d lock` and commit the result. Never
  hand-edit it.
- **Nothing phones home.** If a command seems to hang on network,
  it is not Ma3d: there is no telemetry, no update check, no hosted
  registry call in the toolchain. Check local disk/lock contention
  (another Gradle/toolchain process) instead.

## Wave 9 quality commands

`ma3d lint` (L9xx), `ma3d deps` (script graph, cycles fail),
`ma3d i18n` (tr(en, es) coverage), `ma3d a11y` (12px floor,
settings hooks), `ma3d add-scene <name>` (D2 scaffold, no
overwrite) and `ma3d release` (verify + lint + i18n + a11y +
lockfile in one verdict — the CI gate before a store build). All
offline, deterministic and `--json`-clean. See [Wave 9](wave9.md).

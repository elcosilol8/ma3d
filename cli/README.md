# Ma3d Toolchain

The command line of **Ma3d Studio** (ADR-0009: Ma3d aims to compete with
Godot; Studio is the editor, the Toolchain is the CLI it drives). Every
operation Studio offers for projects is available headlessly here, so CI
and terminals get exactly the same behavior.

## Commands

| Command | What it does |
| --- | --- |
| `ma3d new <name> [--template empty\|2d\|3d] [--force]` | Scaffold a complete project |
| `ma3d check [dir] [--strict]` | Validate layout/descriptor/`rot.toml`, compile all scripts |
| `ma3d build [dir] [--output <dir>] [--strict]` | Check + cook + `build/<name>.ma3dpak` + `build-report.json` |
| `ma3d cook [dir] [--clean]` | Deterministic `cooked/manifest.txt` + `cooked/package.ma3dpak` |
| `ma3d run [dir] [--frames N] [--dt S]` | Run the entry (`scene game`, or `main()` for tools), optionally step fixed frames |
| `ma3d run file.rot [fn]` | Run a single Rotlang script |
| `ma3d doctor [dir]` | Environment health: JDK, project, Android SDK, disk |
| `ma3d version` (`--version`, `-V`) | Toolchain/Studio/runtime versions |
| `ma3d clean [dir]` | Remove `cooked/` and `build/` outputs |
| `ma3d info [dir]` | Project name, entry, script/asset/test counts |
| `ma3d lock [dir]` | Generate `ma3d.lock` pinning `ma3d.rot` dependencies |
| `ma3d migrate [dir]` | Migrate/generate `ma3d.rot` at the current schema |
| `ma3d export [dir\|file.rot] [--target host\|linux\|windows\|macos] [--emit-only]` | AOT export: Rotlang -> Rust -> `lib<name>.so`/`<name>.dll`/`lib<name>.dylib` + C header + report |
| `ma3d lsp [--stdio] [--log-file <file>]` | Rotlang language server over stdio (LSP: diagnostics, completion, hover, definition, rename, formatting, ...) |
| `ma3d rot <cmd>` | Rotlang tools: run/check/fmt/disasm/transpile/test/repl/examples/docs/pkg/export/lsp |
| `ma3d registry search/resolve/info/verify` | Offline registry: search, resolve + pin, info, verify signed packages |
| `ma3d bundle verify <bundle.zip>` | Deterministic-export bundle verification |
| `ma3d inspect <asset>` | Cooker-eye asset facts (Ogg/EXR/KTX2/signed package) |
| `ma3d audit [dir]` | Deep project audit (lock, entry, tests, assets) |
| `ma3d completions <bash\|zsh\|fish\|powershell\|elvish>` | Shell completions generated from help |
| `ma3d stats [dir]` | Project census: lines, scenes, functions, assets, TODOs |
| `ma3d graph [dir] [--format text\|dot\|mermaid]` | Scene graph, unreachable/dangling scenes |
| `ma3d verify [dir] [--strict]` | CI gate: layout, entry rule, lock, determinism lint, scene graph |
| `ma3d export-plan [dir] [--target ...]` | AOT export dry run (crate, triple, library, entry kind) |
| `ma3d templates [id]` | List templates or show one template's files |
| `ma3d help [command]` | Help; `ma3d <command> --help` works too |

With no directory argument, the project is discovered by walking up from
the working directory (like `git`). A `.rot` argument to `run`/`check`
targets that single script instead of a project.

## Contracts

- **Exit codes** are stable: `0` ok, `1` problem found (check errors,
  failing doctor, script error), `2` usage error.
- **`--json`** anywhere in the arguments switches to machine-readable
  output: exactly one JSON object on one stdout line, with `command`,
  `ok` and command-specific fields (diagnostics carry stable codes:
  `E1xx` layout, `E2xx` descriptor, `E3xx` scripts, `E4xx` package,
  `Wxxx` warnings). Studio and CI parse this; humans get prose.
- **AOT export** (`ma3d export`, ADR-0013/0042) generates a Rust crate
  from the entry script and compiles it with the external `rustc`
  (never bundled). Missing rustc is diagnostic `E602` with install
  guidance and the crate still written; `--emit-only` generates
  without compiling. Cross targets need `rustup target add <triple>`.
- **LSP** (`ma3d lsp`) speaks the Language Server Protocol on
  stdin/stdout for any editor: incremental sync, published
  diagnostics, completion/hover/definition/references/rename/
  formatting/symbols/semantic tokens/inlay hints. Logs go to stderr
  or `--log-file`, never stdout. Positions are UTF-16.
- **Zero telemetry** (ADR-0027): no command phones home; diagnostics
  (`doctor`, check codes, LSP log, export report) are local files the
  user may choose to share.
- **Determinism**: cooks and builds sort by project-relative path and
  embed no timestamps — same input tree, byte-identical manifest and
  package, same content hash, on every OS. Packages are read back and
  hash-verified before the command reports success.

## Project layout

```
ma3d.rot         declarative Rotlang project file (ADR-0011, see MA3D_ROT.md)
ma3d.lock        generated dependency lockfile (never hand-edited)
ma3d.project     legacy descriptor: name, version, entry, template
rot.toml         Rotlang package manifest
scripts/         Rotlang gameplay code (entry: scripts/main.rot)
assets/          cooked content
tests/           Rotlang tests (ma3d rot test tests/main_test.rot)
cooked/          cook output (generated)
build/           build output (generated)
```

## Packaging

```sh
./gradlew :cli:installDist   # build/install/ma3d/bin/ma3d (+ .bat)
./gradlew :cli:distZip       # ma3d-toolchain distribution zip
./gradlew :cli:distTar       # ma3d-toolchain distribution tar
```

The distribution contains the `ma3d` launcher, all runtime jars in
`lib/` and this README. It needs a JDK 21 on the target machine
(`ma3d doctor` verifies). No other dependencies: the toolchain is
Kotlin-stdlib-only like the rest of the engine core.

## Wave 9 quality commands

`ma3d lint` (L9xx), `ma3d deps` (script graph; cycles fail),
`ma3d i18n` (tr(en, es) coverage), `ma3d a11y` (12px floor,
settings hooks), `ma3d add-scene <name>` (D2 scaffold, no
overwrite), `ma3d release` (verify + lint + i18n + a11y +
lockfile in one CI verdict). All offline, deterministic, `--json`.

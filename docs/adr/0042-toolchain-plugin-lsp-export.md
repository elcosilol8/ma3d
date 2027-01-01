# ADR-0042: Toolchain surfaces — Gradle plugin, LSP stdio, AOT export command

Status: accepted (wave 5 toolchain lane, 2026-12-31)

## Context

ADR-0009 fixes the shape: Ma3d Studio is the editor, the Ma3d
Toolchain (`ma3d` CLI) is what Studio drives and what CI runs
headlessly, a Gradle plugin serves terminals and JetBrains IDEs, and
a Rotlang LSP serves every editor. ADR-0013 chose Rotlang -> Rust
for the optional AOT export. Until wave 5 the pieces existed as
models (the rotlang-vm language server, the AOT backend) without the
surfaces a developer actually touches, and the early consent-based
`telemetry` module still contradicted ADR-0027.

## Decision

**One implementation, three surfaces.** Check/cook/build/run/export
live in the toolchain; the Gradle plugin and Studio shell out to it,
so behavior cannot drift between entry points.

- **Gradle plugin `dev.ma3d`** (build-logic, binary plugin): tasks
  `ma3dCheck`, `ma3dCook`, `ma3dBuild`, `ma3dRun`, `ma3dExport`,
  `ma3dDoctor`, `ma3dInfo`, `ma3dLock`, `ma3dMigrate`, `ma3dClean`,
  `ma3dFmt` (format or format-check every script) and `ma3dTest`
  (Rotlang tests, wired into `check`),
  wired into the `check`/`assemble` lifecycle with real inputs
  (`ma3d.rot`, scripts, assets, tests) and outputs for up-to-date
  checking. The `ma3d { ... }` extension is seeded from `ma3d.rot`
  (name, entry, build output, profiles) and overrides win. The
  toolchain invocation is `ma3d` on PATH, `$MA3D_TOOLCHAIN`, or
  `ma3d.toolchainCommand`.
- **`ma3d lsp`** (also `ma3d rot lsp`): the Rotlang language server
  over stdio, LSP base protocol with `Content-Length` framing,
  incremental document sync, `publishDiagnostics` on
  open/change/save (cleared on close), completion, hover,
  definition, references, rename (+prepare), formatting,
  document/workspace symbols, signature help, semantic tokens,
  folding, inlay hints, document highlights, pull diagnostics,
  code actions, call hierarchy, import document links, selection
  ranges and `workspace/executeCommand`
  (`ma3d.rotlang.formatDocument` via `workspace/applyEdit`,
  `ma3d.rotlang.checkDocument`). JSON-RPC and JSON parsing are
  hand-written in the toolchain (Kotlin-stdlib-only policy), around
  the rotlang-vm language model.
- **`ma3d export`** (also `ma3d rot export`): AOT-export a project
  entry script or a single `.rot` file. Generates the Rust crate
  (`src/lib.rs`, `Cargo.toml`, `include/<crate>.h`, `EXPORT.md`),
  compiles it with the external `rustc` into
  `lib<name>.so` / `<name>.dll` / `lib<name>.dylib` under
  `build/export/<target>/` (or a standalone binary with
  `--entry main`), and writes `export-report.json` with hashes and
  the exact rustc command. Diagnostic codes: E601 AOT generation
  rejected the program, E602 rustc missing/unusable (crate still
  generated, install guidance printed), E603 rustc failed.
  `ma3d export --verify <dir>` re-hashes an export against its
  report. `--emit-only` generates without compiling, for CI lanes that own
  the Rust toolchain. `ma3d doctor` reports rustc presence.
- **Telemetry module deleted** (ADR-0027 executed): module,
  settings entry and Maven description removed. Local diagnostics
  stay local: doctor, structured check diagnostics, LSP
  `--log-file`, export reports. No network code path exists.

## Consequences

- Nothing is published: the Gradle plugin is consumed via composite
  build or a local jar, and Maven stays unpublished, until Emanuel
  buys the domain and claims the namespace. The version catalog
  carries the prepared `dev.ma3d` plugin pin.
- Honest limits: LSP positions are `utf-16` only (Kotlin string
  indexing; every mainstream editor offers it, a utf-8-only client
  is told so in the log); range formatting returns the
  whole-document edit; AOT keeps its documented subset (no imports,
  host functions, generators or json/regex builtins yet), so a game
  entry using stdlib host calls fails export with E601 diagnostics
  instead of miscompiling; cross-compiling needs
  `rustup target add <triple>`, which E603 hints at.
- The Gradle plugin reads `ma3d.rot` with a tolerant declarative
  reader for defaults only; the toolchain's schema-validated
  evaluator remains the authority (`ma3dCheck` runs it), so a newer
  schema degrades to defaults plus warnings in Gradle and precise
  diagnostics from the toolchain.

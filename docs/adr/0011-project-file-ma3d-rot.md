# ADR-0011: Project file `ma3d.rot`

Date: 2026-12-31. Status: accepted (Emanuel asked for a suggestion;
this is the chosen design).

The Ma3d project/settings file is written in Rotlang as a declarative
DSL: `ma3d.rot` at the project root — the equivalent of Cargo.toml /
build.gradle.kts / package.json, but in the engine's own language.

- Declarative and schema-validated: the toolchain/Studio evaluate it
  in a sandbox with no arbitrary side effects, with types, LSP
  completion, clear errors and versioned migration.
- Covers name/version, targets (desktop/android), window, rendering,
  physics, assets, Rotlang dependencies, build/export and profiles.
- The toolchain/Studio new-project template generates it.
- If a lockfile is needed, it is a generated `ma3d.lock`, not
  hand-edited.

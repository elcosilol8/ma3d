# Ma3d documentation

English is the primary documentation language; Spanish is
first-class — every guide below exists in both, as a full
translation, not a summary. Start with getting started, then the
toolchain reference; read honest limits before believing any of it.

## Guides

| English | Español | What it covers |
|---|---|---|
| [Getting started](getting-started.md) | [Primeros pasos](es/primeros-pasos.md) | Build, run the flagships, create a project |
| [Toolchain reference](toolchain.md) | [Toolchain](es/toolchain.md) | Every `ma3d` command, verify gate, completions |
| [Flagship games](flagships.md) | [Insignias](es/insignias.md) | Emberfall, 2D flagship, Shardhold, Rotfall |
| [Rotlang guide](rotlang-guide.md) | [Guía Rotlang](es/guia-rotlang.md) | Language, stdlib coverage, entry points |
| [Editor manual](editor-manual.md) | [Manual del editor](es/manual-editor.md) | Studio session model, scenes, play mode |
| [Native core](native-core.md) | [Núcleo nativo](es/nucleo-nativo.md) | Rust core / Kotlin orchestration (ADR-0044) |
| [AOT pipeline](aot-pipeline.md) | [Pipeline AOT](es/pipeline-aot.md) | Rotlang → Rust → native library |
| [Distribution](distribution.md) | [Distribución](es/distribucion.md) | Maven runtime, toolchain, game export |
| [Dependencies](dependencies.md) | [Dependencias](es/dependencias.md) | Every external dependency and license |
| [Brand](brand.md) | [Marca](es/marca.md) | Identity D2: white on black, extruded type |
| [Threat model](threat-model.md) | [Modelo de amenazas](es/modelo-amenazas.md) | Sandbox, importers, signed packages |
| [Honest limits](honest-limits.md) | [Límites honestos](es/limites-honestos.md) | What Ma3d does not do yet, per wave |
| [Migration notes](migration-notes.md) | [Notas de migración](es/notas-migracion.md) | Contract changes across phases and waves |
| [Wave 9](wave9.md) | [Oleada 9](es/oleada9.md) | The Ashen Court in every flagship, quality gates |

## Decisions

Architecture decision records live in [`adr/`](adr/), numbered in
the order Emanuel decided them. The load-bearing ones:

- ADR-0008 — Rotlang-first gameplay: one authoring path.
- ADR-0009 — Product vision: Studio + Toolchain, compete with Godot.
- ADR-0011 — `ma3d.rot` declarative project file + `ma3d.lock`.
- ADR-0014/0015/0016 — 2D and 3D first-class, platform order,
  ECS under friendly scenes.
- ADR-0021/0023/0027 — No official mods, no AI in Studio, zero
  telemetry without exception.
- ADR-0029/0030/0033 — Typed results, structured coroutines +
  deterministic jobs, determinism and replays.
- ADR-0042 — Toolchain, Gradle plugin, LSP, AOT export.
- ADR-0043 — Visual identity D2.
- ADR-0044 — Rust native core, Kotlin orchestration.

## Rules the docs follow

- Numbers are real and verified (lines, tests, gates), reported per
  language, never padded toward the 700k envelope — which is a
  first budget, not a ceiling.
- A declared limit is acceptable; a hidden one is not. Limits live
  in honest limits, updated every wave.
- Spanish mirrors are updated in the same wave as the English
  original. If you find one stale, that is a bug.
- License is Apache-2.0 for engine, Rotlang, Studio and toolchain;
  the Ma3d name and mark belong to Emanuel.

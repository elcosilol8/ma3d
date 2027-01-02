# editor

Editor command API with undo/redo over the scene model.
Does not do: any editor UI. Compose editor is Phase 1+ and absent here.

## Wave 8: Studio depth models

Pure, headless models behind the wave-8 panels — every number is
measured from the live session, nothing is seeded:

- `SessionDiagnostics` — scene/selection/script/component snapshot,
  issue rules with a health score, index-path snapshot diffs, reports.
- `StudioSearch` — accent-folded global search over nodes, assets,
  scripts, visual nodes, commands, components and panels, rebuilt from
  live models on open; deterministic ranking, recent history.
- `ProfilerDeep` — distribution, stability, scope rollups,
  correlations, over-budget streaks and split-half regression over the
  real frame window; empty windows report an honest empty state.
- `AssetInsights` — bytes by kind/folder, content duplicates, orphans,
  broken chains, dependency depth and dependencies-first reimport
  order.
- `VisualRoundTrip` — generate/parse/generate proof, graph diffs,
  semantic fingerprints, complexity metrics, variable rename and the
  conflict-aware graph <-> Rotlang sync session. Deterministic
  codegen only: no AI in Studio.
- `CommandCatalogDeep` — catalogue commands with measured
  availability reasons, bilingual (EN/ES) keywords, frecency and pins.
- `StudioReportBundle` — merged health, issues and deterministic
  recommendations across all four surfaces, as Markdown/JSON.

All user-visible strings live in `StudioStrings` with EN/ES parity
pinned by tests.

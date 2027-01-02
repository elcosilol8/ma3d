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

## Wave 9: Studio depth models II

Pure, headless models behind the wave-9 panels — measured from the
live session, nothing seeded:

- `BuildReadiness` — pre-build audit per platform (desktop/Android
  first, web comparison-only): scene/script/asset/visual/profiler
  checks, cooked-size estimate by kind, verdict, score, history,
  Markdown/JSON reports. An empty profiler window is "unverified".
- `AssetPipelineQueue` — dependency-gated cook queue: dirty-closure
  enqueue, waves, critical path, priority, pause/cancel, retry with
  backoff, measured throughput and ETA (null until a job finishes).
- `VisualDebugger` — deterministic replay interpreter for the visual
  graph: trace with variable snapshots, breakpoints with conditions,
  watches, coverage, loop truncation flagged instead of hanging.
  Calls into Rotlang are recorded, not executed. No AI in Studio.
- `ProfilerTimeline` — time-series over the real frame window:
  least-squares trends with R², forecast, scope share in flame order,
  worst frames with neighbours, dropped-frame equivalents, CSV.
- `StudioQualityAudit` — WCAG contrast for every theme pair (D2
  white-on-black identity checked), focus order/traps/target sizes,
  and EN/ES localisation audit: parity, placeholders, plurals,
  untranslated candidates, expansion, pseudo-localisation.

All user-visible strings live in `StudioStrings` with EN/ES parity
pinned by tests.

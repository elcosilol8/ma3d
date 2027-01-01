# Puzzle Platforms — the 2D flagship

A complete tile-based puzzle-platformer, headless and deterministic:
twelve hand-built levels in three themed worlds (Meadow, Cavern, Ember
Deep), keys/doors, switch-bridges, pushable crates, spikes, checkpoints,
collectible stars with star gates, moving platforms, coyote time + jump
buffering, deaths/respawn, and a deterministic autopilot that completes
the whole campaign (the solvability proof).

## Presentation

- `PuzzleRender2d`: tilemaps with 8-neighbor autotiling, sprite atlas +
  animation clips, parallax layers, follow camera (deadzone, lookahead,
  bounds, deterministic shake), and per-tile lighting with occlusion —
  all as an ordered, testable draw list. (The engine has no
  tilemap/sprite/2D-light API yet; this model is the sample-side
  resolution and the contract a GPU backend would consume.)
- `PuzzleHud`: HUD DSL (anchored panels, bars, icon rows) and screens —
  title, level select, HUD, pause, results, settings — as pure functions
  from state to draw list, with a high-contrast theme.
- `puzzle/puzzle.rot` + `PuzzleRotHost`: the same menus/HUD in Rotlang,
  fed state through globals, emitting menu events to the shell.
  Hot reload preserves the level-select cursor.

## Meta game

- `PuzzleMeta`: save v2 (progression + settings + stats + achievements)
  with exact migration from the v1 progression-only format; remappable
  bindings with conflict detection; twelve achievements.
- `PuzzleReplay`: static level validation (jump-aware reachability,
  soft-lock detection), input recording with run-length encoding and
  hash-verified replay, and best-run ghosts.

## Tests

```
tools/test.sh :samples:puzzle-game:test
```

Covers campaign completion + determinism, validation of every level,
renderer/camera/lighting, HUD screens, save migration, achievements,
replay/ghost verification, star gates, and the Rotlang menus.

## Wave 6 — five worlds, daily, generator, endless

The campaign is now twenty levels in five worlds (adding Frostveil
and Skyfall). `PuzzleDaily` derives a daily challenge + modifier from
the date, grades medals, and tracks streaks. `PuzzleGenerator`
composes seeded levels from proven segments and only returns ones the
validator and autopilot both prove solvable. `puzzle/endless.rot` is a
complete endless arena-platformer in Rotlang (rooms, power-ups, combo
scoring, the Star Warden boss every fifth room, achievements, save
migration) with `PuzzleEndlessHost` + autopilot as its shell. The
Rotlang menus gained world map, achievements, daily and help screens
with EN/ES localization.

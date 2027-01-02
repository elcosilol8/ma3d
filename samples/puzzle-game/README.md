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

## Wave 7 — eight worlds, relics, elites, cursed rooms

The campaign is now thirty-two levels in eight worlds, adding
Emberfall Depths (under the flagship RPG's dungeon), Shardhold Road
(along the tower-defense ash road) and Dawn Eternal. New worlds
reuse proven switch-bridge / crate-key-door / combo geometries, so
the autopilot solvability contract holds by construction; star
gates rise to 50. The Rotlang menus show all 32 levels and 8 world
nodes, EN/ES.

Endless deepened in Rotlang: dash with i-frames, room mutators,
key + star cache, paired portals, patrol saws, dasher/splitter/
sniper foes, star coins and a meta-upgrade shop (B), a relic draft
after every Star Warden kill (keys 1/2/3, stacking run modifiers),
elite foes from room 6, cursed seventh rooms (faster foes, double
coins), starfall events deep down, and save v4 migrating v3.

Close-out: a ghost-pace rival descends one room per 55s (clear rooms
ahead of it for coins), the star shop gains Phase Dash and Coin
Greed ranks (keys 5/6), and a daily descent (Y in the menu) reseeds
the run from the date with double score. Classic runs never reseed,
so recorded replays keep their meaning.

The endless summary line reports `ghost=` and `ghostBeaten=` so
headless autopilot runs show the race state without a HUD.

## Wave 8 — ten worlds

The campaign is now forty levels in ten worlds, adding Echo Deep
(below the rifts) and Oathbound Dawn (where the oaths point). New
levels reuse proven switch-bridge / crate-key-door / combo
geometries, so the autopilot solvability contract holds by
construction; star gates rise to 66. The Rotlang menus show all 40
levels and 10 world nodes, EN/ES.

Puzzle Endless groups rooms into the same ten worlds of five, each
with a rule and a signature room feature in Rotlang: gravity wells,
ember vents, ice, updrafts, lantern dark, conveyors, star shards,
echo spawns and an oath shrine. Past world 10 the descent loops
with a depth tier. W in the menu opens the ten-world map. Save v5
migrates v4.
Clearing a world with no unshielded hit pays a flawless-mastery
bonus (score + coins + achievement), tracked in the save and the
run summary as `worldsMastered`.

## Wave 9 — thirteen worlds

Campaign: 52 levels in 13 worlds (Ashen Court, Rotfall Sky,
Shardhold Crown; D2 white-on-black themes), star gates to 90,
medals/star-routes/world-mastery/campaign-grade challenge layer.
Endless: worlds 11–13 with court banners, sky mines and crown
shards; past world 13 the descent loops with a depth tier.
Save v6 migrates v5.

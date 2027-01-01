# Vertical slice (Phase 1)

One deterministic headless run wiring the software PBR renderer, capsule
character controller, a real Rotlang script (`scripts/game.rot`) with
mid-run hot reload, the editor session model, gameplay models, spatial
audio mixing and frame-time reporting.

Run: `./gradlew :samples:vertical-slice:run --args="build/frames"`
(frames are written as PNGs when a directory argument is given).

Honest limits: CPU raycast reference renderer (no GPU in the VM), editor
flow at the command/model layer (no GUI), scripted input.

## Wave 6 — tutorial edition

`scripts/game.rot` grew into a chapter-by-chapter Rotlang tutorial
(tuning/state, types, quest chain, enemy AI waves, HUD/scenes/save)
while keeping the original host contract (`speed`/`tickPickup`/`hud`/
`emitPickup`). `SliceTutorial` loads the real file and drives it
headlessly with a deterministic autopilot.

## Wave 7 — boss waves, shop, dash, codex

Chapter 6-8 of the tutorial script: a boss every fourth wave with
three phases and slime adds, a gold shop during play (1 heal,
2 potion, 3 swift boots, Q drink), SHIFT dash with cooldown, a
dasher enemy kind, the quest chain extended to a boss quest,
achievements, and a codex scene (C) that reads the same tuning data
the game simulates. Save v3 migrates v2/v1. The original host
contract is unchanged. Tests: `SliceWave7Test`.

The summary line now reports achievements (`achievements=n/4`)
alongside bosses and gold, so headless runs show meta-progression
without opening the codex.

Wave-7 tests: `SliceShieldTest` covers the shield charm.

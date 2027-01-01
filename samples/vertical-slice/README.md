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

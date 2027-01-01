# hello-engine sample

Headless deterministic simulation: 32 ECS entities, fixed 60 Hz ticks,
scene mirroring, recorded render submissions, reproducible state hash.
Run with `tools/run-sample.sh [--seed N] [--ticks N]` from the repo root.
No window, no GPU: that is the Phase 1 vertical slice, not this sample.

## Wave 6 — Hello, Rotlang (living tutorial)

`hello/tutorial.rot` + `HelloRotTutorial`: a complete mini-game in
Rotlang (scenes, orb collection, combo, HUD draw list, EN/ES, save
migration) written as a chapter-by-chapter tutorial, with a
deterministic autopilot (`runHelloTutorial`) proving it headlessly.

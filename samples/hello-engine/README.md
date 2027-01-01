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

## Wave 7 — lessons, difficulty, patterns, profile

Chapters 9-14 of the tutorial: eight lessons that watch real play
(movement, collecting, combo, burst, gold/frost orbs, void
discipline, finishing a round) with a lesson-board scene (H),
difficulty as data (D cycles Calm/Normal/Storm rows of tuning;
Normal is exactly the chapter-1 numbers), authored orb patterns
(ring/line/spiral every 15s, pure math so replays stay stable), and
a profile scene (G) with lifetime stats and a pure-function grade.
Save v4 migrates v3/v2/v1 by key presence. Tests:
`HelloWave7Test`, `HelloChaptersTest`.

Chapters 15-16: three save slots (keys 1/2/3 in the menu switch
profiles in persist storage) and authored patterns as data — the
Heart pattern is row bitmasks, so modding a shape is editing
numbers, not code. Pattern rotation is now ring/line/spiral/heart.
Tests: `HelloSlotsHeartTest` covers slots and the Heart pattern.

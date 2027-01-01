# Arena game sample — Rotfall & Emberfall

Three games share this module, in increasing ambition:

- **Arena** (`dev.ma3d.sample.arena`): twin-stick survival in Kotlin.
- **Rotfall** (`dev.ma3d.sample.rotfall` + `rotfall/game.rot`): a complete
  arena game written in Rotlang against the game host API.
- **Emberfall, Kotlin edition** (`dev.ma3d.sample.emberfall`): action RPG
  integration forcing function — ECS, physics, animation LOD, audio
  director, replication, Rotlang tuning scripts, save/replay.
- **Emberfall, Rotlang edition** (`dev.ma3d.sample.emberfall.rot` +
  `emberfall/emberfall.rot`): the flagship. The whole game — two-hero
  co-op, dungeon, Elder quest chain, inventory/equipment, enemy AI,
  status effects, shrine channel, night waves, Emberlord boss, HUD,
  minimap, dialogue, scenes, save data — is Rotlang. Kotlin hosts the
  engine systems and the co-op session layer.

## Emberfall (Rotlang edition) co-op

`dev.ma3d.sample.emberfall.coop.CoopSession` is GGPO-style deterministic
netcode over the script simulation: input delay, prediction (repeat last
known remote input), rollback via full snapshots (host world **and**
script globals), confirmed-hash desync detection, and replay
record/verify. `EmberfallRotAutopilot` plays both heroes deterministically
and drives the tests and the headless demo
(`dev.ma3d.sample.emberfall.rot.EmberfallRotMainKt`).

Controls (shared keyboard): hero 1 WASD + F/G/Shift/Q/E, hero 2 arrows +
K/L/J/U/I, P pause, Enter confirm, 1/2/3 shop at the Elder / difficulty
in the menu, M mute, H help.

Hot reload: edit `emberfall.rot` tuning (`val`s) and reload mid-run —
host state and script `var` run state are preserved; a broken edit keeps
the previous script running.

## Tests

```
tools/test.sh :samples:arena-game:test
```

Covers menu→game HUD, autopilot determinism (hash), quest progress,
hot-reload preservation, save/load, snapshot/restore replay, revive
channel, boss spawn, shop, pause, and co-op rollback converging to the
lockstep hash plus offline replay verification.

## Wave 6 — Emberfall deepens (all Rotlang)

Talents (9 nodes, 3 branches), crafting/elixirs/runes at the Elder,
a deterministic bounty board, 15 achievements with party titles,
weather (ember rain, ash fog, ember wind, shrine surge) plus an event
director (ambush, gold sprite, shrine gift, trap surge), an ember
sprite companion, three new foes (hexer, bomber, shielded warden),
codex/talents/settings scenes with EN/ES and accessibility options,
procedural banners/arpeggios, and save v3 with v2 migration.
Keys: T talents, C codex, B bounty, R/Y/O elixirs, 1-9/0 trading at
the Elder, S settings from the menu.

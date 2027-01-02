# Arena game sample — Rotfall & Emberfall

Three games share this module, in increasing ambition:

- **Arena** (`dev.ma3d.sample.arena`): twin-stick survival in Kotlin.
- **Rotfall** (`dev.ma3d.sample.rotfall` + `rotfall/game.rot`): a complete
  arena game written in Rotlang against the game host API.
- **Emberfall** (`dev.ma3d.sample.emberfall.rot` +
  `emberfall/emberfall.rot`): the flagship. The whole game — two-hero
  co-op, dungeon, Elder quest chain, inventory/equipment, enemy AI,
  status effects, shrine channel, night waves, Emberlord boss, HUD,
  minimap, dialogue, scenes, save data — is Rotlang. Kotlin hosts the
  engine systems and the co-op session layer.

## Emberfall co-op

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

## Wave 7 — legacy Kotlin edition migrated and deleted

The parallel Kotlin edition of Emberfall is gone. Its unique systems
moved into `emberfall.rot`: the difficulty director + threat model
(stress EMA, calm/build/peak/relax phases, mercy and pressure beats,
budget scaling), procedural dungeon wings (six seeded layouts with
room roles over the hand-laid dungeon, doorways always clear), the
item database + party satchel (24 named pieces, rarities, affixes,
auto-equip upgrades, salvage), and save migration discipline (now
save v4, migrating v1-v3). New with the migration: three factions
(village / Shrine Wardens / Ash Court) with ranks, discounts and
blessings; night mutators from night 2; elite affixes (vampiric,
thorned, swift, shielded, volatile); and a party journal. One game,
one gameplay path: Rotlang. Determinism is preserved (same seed +
inputs, same hash); hash values changed deliberately with the new
systems. Keys: V gear/factions/journal (TAB/X pages), N salvage.

## Wave 7 (second half) — Act 2, Shardhold, Rotfall modes

Emberfall Act 2 opens when the Emberlord falls: foe scaling (Act 1
multipliers are exactly 1.0), ash-touched variants, the four-relic
hunt, a party ultimate (Z), companion growth, caravans (H trade /
X escort), satchel transmutation (U in the inventory), journal
entries 19-24 and save v5 migrating v4. NG+ scales further.

**Shardhold** (`dev.ma3d.sample.shardhold` +
`shardhold/shardhold.rot`) is a new complete tower-defense game in
Rotlang: two maps (Ash Road, Lantern Descent; M in the menu), four
tower kinds with upgrades/selling, seven creep kinds plus a Warden
boss every tenth wave, deterministic wave composition, economy with
interest and early-call bonuses, a meteor panic button (R),
achievements, codex, EN/ES and versioned saves. Kotlin only hosts.

Rotfall gained game modes (T in the menu: Classic / Boss Rush /
Swarm / Glass Cannon) and lava-pool hazards from wave 6. Classic is
the default and every mode branch checks first, so the recorded
1800-tick golden replay hash is untouched by construction.

Wave-7 close-out additions: Emberfall gains the Revenant (Act 2
phase-cycling teleporter; strike it while solid), companion stances
(M cycles Follow/Guard/Fetch), Act 2 bounty contracts hunting
revenants and wardens, shrine trials, elder dialogue topics, wing
events, a 30-entry journal and all 26 achievements in the codex.
Shardhold gains tower synergies (same-kind neighbours +15% damage,
Frost+Arcane +25%), a frost nova (E) and endless scaling past wave
20 with rotating mutators (swift/armored/gilded). Rotfall drafts now
alternate classic and second-tier pools (multishot/rapid/greed).
Rotfall combo milestones pay cores every 10 combo from wave 4, and
the vertical slice shop gains a shield charm (key 4) that absorbs
contact damage. Endless summaries report ghost progress; Hello
summaries report the active save slot and patterns seen.

## Wave 8 — Act III, contracts everywhere

Emberfall gains Act III, the Oathbound Deep, all in
`emberfall.rot`: six oaths (buff + curse, inventory V fourth tab,
keys 1-6), the shard forge (7/8/9), set bonuses, a deterministic
contract signed every night, ember rifts, the Emberlord's echo
rematch ladder (0 in the oath tab, Act II+), companion bond quests
and journal entries 31-42. Save v6 migrates v5 oathless.

Shardhold gains a third map (Oathbound Spiral, M cycles three
roads), tower specializations at level 3 (G forged / H longwatch),
a deterministic contract per wave, champion creeps from wave 12
and a vault loan (J) repaid from wave-clear bonuses. Save v2.

Rotfall gains a deterministic contract per wave from wave 4, three
arena pylons (Ember/Flow/Ward rings) and core-bought weapon mods
(4 pierce / 5 nova / 6 magnet). Wave 4+ gating keeps the recorded
replay hash untouched.
Tower targeting modes cycle with T (first/strong/last/close/weak,
per tower). Emberfall's forge re-tempers equipped affixes with
Q/W/E in the oath tab (deterministic cycle, shards + gold).
Rotfall pylons overcharge when all three rings are held in one
wave (+damage/+speed, +15 cores).

## Wave 9 — the Ashen Court

Emberfall Act IV: six edicts, favour/rank, champion duels, the
third-night siege, greater relics, journal 43–54, save v7 (court
tab: V, TAB ×4; 1–6 edicts, 7 duel, 8 greater relic, 9 defy).
Rotfall: court banners, sky mines, edicts on 7/8/9, save v2.
Shardhold: edicts (K), siege waves from wave 10, crown forging
from champion shards (O), save v3. All gameplay in Rotlang.

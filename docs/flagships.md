# Flagship games

Ma3d ships two flagship games and two depth samples. They are not
demos: they are the proof that one gameplay path — all logic in
Rotlang, Kotlin hosting engine systems — can carry complete games,
and they are where new engine surface gets exercised first. Every
system below lives in a `.rot` file; the Kotlin shells only boot,
tick, expose draw/audio/hash, and report script globals for tooling
and tests.

Spanish documentation is first-class: see `docs/es/insignias.md`.

## Emberfall — the 3D flagship (`samples/arena-game`)

A two-hero co-op action RPG on one shared keyboard, with rollback
netcode (input delay, prediction, snapshot/restore, replay hashes)
in the Kotlin transport layer and everything else in
`emberfall/emberfall.rot`: dungeon, quest chain, enemy AI, status
effects, shrine, night waves, the Emberlord boss, HUD, minimap,
dialogue, scenes and versioned saves.

- **Act I**: shards, cull, shrine, Emberlord. Talents (Ember/Ward/
  Flow), elixirs and runes, bounty board, achievements, weather and
  the event director, the ember sprite companion, accessibility and
  EN/ES localization.
- **Act II, the Ashen Deep**: after the boss falls the dungeon
  deepens — ash-touched foes, the four-relic hunt, companion growth
  and stances, the Ember Nova ultimate, caravans, transmutation,
  shrine trials, NG+ scaling.
- **Wave 7 systems**: difficulty director with threat model,
  procedural dungeon wings, named gear with rarity/affixes/satchel,
  factions (Village, Wardens, Ash Court), night mutators, elite
  affixes, and the party journal.
- **Act III, the Oathbound Deep (wave 8)**: six oaths, each a buff
  holding hands with a curse (Ember, Ward, Flow, Greed, Glass,
  Twins), the shard forge for equipped gear, set bonuses, a
  deterministic contract signed every night, ember rifts that spill
  packs until closed, the Emberlord's echo rematch ladder,
  companion bond quests, and journal entries 31–42. The forge also
  re-tempers equipped affixes (Q/W/E in the oath tab): deterministic
  cycling for shards + gold, a price instead of a slot machine.
  Inventory (V)
  has a fourth tab: oaths & forge (1–6 swear, 7/8/9 forge, Q/W/E
  re-temper, 0 call the echo). Save format v6; older saves migrate oathless.

Determinism is the contract: same seed + same input frames = same
state hash, on both co-op peers and in replays. Hot reload preserves
run state (`var` globals and host entities) while tuning (`val`)
takes the new value, so a designer can retune the boss mid-fight.

## The 2D flagship (`samples/puzzle-game`)

A platformer with two modes sharing one core feel:

- **Campaign**: forty hand-built levels in ten worlds (Meadow,
  Cavern, Ember Deep, Frostveil, Skyfall, Emberfall Depths,
  Shardhold Road, Dawn Eternal, Echo Deep, Oathbound Dawn), four
  levels per world, with themes, hints, par times and star gates
  rising to 66. Every level obeys the design rules — key before
  door, switch before bridge, jumpable gaps, optional stars — and
  the deterministic autopilot completes the whole campaign in
  tests. A level the autopilot cannot finish does not ship.
- **Puzzle Endless** (`puzzle/endless.rot`): descend room by room,
  bank stars, mind the Star Warden every fifth room. Rooms group
  into the same ten worlds of five; each world bends one rule and
  builds one signature feature into the room — gravity wells in the
  Cavern, ember vents in the Deep, ice in Frostveil, updrafts in
  Skyfall, lantern dark in the Depths, conveyors on the Shardhold
  Road, star shards at Dawn, echo spawns in the Echo Deep, and an
  oath shrine in the Oathbound Dawn. Past world 10 the descent
  loops with a depth tier. Dash, room mutators, key/cache, portals,
  saws, dasher/splitter/sniper foes, star coins and the shop, relic
  drafts after Warden kills, elites, cursed rooms, daily challenge
  and ghost racing all live in Rotlang. Press W in the menu for the
  ten-world map. Clearing a world with no unshielded hit pays a
  flawless-mastery bonus. Save format v5; older saves migrate.

Menus, HUD, world map, achievements and settings are Rotlang too
(`puzzle/puzzle.rot`), EN/ES, with the campaign's forty levels and
ten worlds shown from the same data the game plays.

## Shardhold — tower defense (`samples/arena-game`)

The husks march the ash road to steal the Ember Shard. Four tower
kinds (arrow, cannon, frost, arcane), upgrades, interest on unspent
gold, early-call bonuses, synergies between neighbouring towers,
meteor and frost nova panic buttons, endless scaling with mutators,
and three roads: Ash Road, Lantern Descent and — wave 8 — the
Oathbound Spiral, which passes every quadrant twice. Level-3 towers
specialize (G forged damage, H longwatch range/tempo), a
deterministic contract signs every wave, champion creeps march from
wave 12, per-tower targeting modes cycle with T (first/strong/last/
close/weak, stored on the tower), and desperate defenses can take a vault loan repaid from
wave-clear bonuses. Wave composition is a deterministic function of
the wave number: no RNG is spent on spawning, so a replay is the
same march every time. Save format v2.

## Rotfall — arena (`samples/arena-game`)

A complete arena game in Rotlang: waves, boss every fifth wave,
pickups, combo scoring, cores, upgrade drafts after boss kills,
wave mutators, elites, dasher/splitter foes, shield/bomb pickups,
four modes (classic, Boss Rush, Swarm, Glass Cannon), arena hazards,
achievements, EN/ES and a codex. Wave 8 adds a deterministic
contract per wave from wave 4, three arena pylons (Ember/Flow/Ward)
that pay buffs for holding a ring — hold all three in one wave for
an overcharge (+damage/+speed, +15 cores) — and core-bought weapon mods —
pierce, nova, magnet — beside the boss draft. Entity-spawning
systems gate behind wave 4+, so the recorded 1800-tick replay hash
(waves 1–3) is untouched: determinism first, depth after.

## Smaller samples

- `samples/hello-engine` — the Rotlang tutorial chapters, runnable
  and tested chapter by chapter.
- `samples/vertical-slice` — headless PBR slice with Rotlang-tuned
  movement, frame captures and a frame-time report.
- `samples/ui-hud` — game UI in the Rotlang DSL (Compose is only
  for Studio; game UI is Rotlang).

## Running and testing

```sh
./tools/run-sample.sh --seed 42 --ticks 600
./gradlew :samples:arena-game:test :samples:puzzle-game:test
```

The flagship tests are the specification: autopilot campaign
completion, save migration from every older version, deterministic
hashes across runs and seeds, and per-system assertions driven
through the same script entry points the shells use. When a system
moves from Kotlin into Rotlang, its tests move with it — that is
how Emberfall's Rotlang share keeps rising without a second
gameplay path ever appearing.

## Controls reference

Emberfall (two heroes, one keyboard): hero 1 WASD + F melee + G bolt
+ Shift dash + Q potion + E interact; hero 2 arrows + K/L/J/U/I the
same. V inventory (tabs: gear, factions, journal, oaths & forge),
1–6 swear oaths in the oath tab, 7/8/9 forge, Q/W/E re-temper
affixes, 0 call the echo, Z Ember Nova, M companion stance,
T talents, C codex, B bounty board, P/Esc pause.

Puzzle 2D: arrows move, Space jumps (coyote time), Shift dashes in
Endless, L level select, W world map, A achievements, D daily,
H help, S settings, I language, B star shop in Endless, Y daily
descent, 1/2/3 relic draft.

Shardhold: arrows move the cursor, 1–4 build, U upgrade, X sell,
Space call the wave early, R meteor, E frost nova, M cycle map
(three roads), G/H specialize at level 3, J vault loan, T cycle
targeting mode (first/strong/last/close/weak).

Rotfall: WASD/arrows move, mouse or J fire, Space dash, T mode in
the menu, C codex, 1/2/3 upgrade draft after boss kills, 4/5/6 buy
weapon mods (pierce/nova/magnet) with cores from wave 4.

## Wave 9 — the Ashen Court (all flagships)

Emberfall Act IV (edicts, favour/rank, duels, sieges, greater
relics, journal 43–54, save v7), the 2D flagship at fifty-two
levels in thirteen worlds with medals/mastery and Endless worlds
11–13 (banners, sky mines, crown shards, save v6), Rotfall court
banners/mines/edicts (save v2) and Shardhold edicts, siege waves
and crown forging (save v3). Full notes: [Wave 9](wave9.md).
Controls add: Emberfall court tab (V, TAB ×4; 1–6 edicts, 7 duel,
8 greater relic, 9 defy), Rotfall 7/8/9 edicts, Shardhold K edict
and O forge crown.

# Wave 9 — the Ashen Court

Wave 9 is the court wave: one political layer — the Ashen Court,
its edicts, favour, duels, sieges and crowns — arrives in every
flagship at once, in Rotlang, with the toolchain, testkit and bench
growing the quality gates that keep it honest. Identity stays D2:
white on black, matte type, one accent. Spanish mirror:
[Oleada 9](es/oleada9.md).

## Emberfall — Act IV, the Ashen Court

Act III was the promise; Act IV is who collects on it. Once the
four relics hold and an Emberlord echo has fallen, the Court can
arrive (`openAct4`, or inventory tab five, key `1`). Everything
below lives in `emberfall.rot`; Kotlin only reports globals.

- **Six edicts** — Tithe, Vigil, Hunt, Mercy, Silence, Dawn. Like
  oaths, each is a favour holding hands with a price: the Hunt
  raises party damage and makes foes hit harder; the Tithe pays
  more gold and taxes every dawn; Silence feeds mana and dulls
  melee. The first edict is free; re-issuing costs favour.
- **Favour and rank** — Ash Friend, Court Speaker, Ember Knight,
  Court Champion, Two-Flame Regent. Kills, contracts, duels and
  sieges earn favour; short tithes and lost duels spend it.
- **Champion duels** — call one champion (court tab `7`), beat the
  clock, get paid. Ser Ashveil, Dame Cinder, the Pale Warden and
  the Herald of Embers rotate; rewards scale with wins and rank.
- **The siege** — every third Court night, a deterministic quota
  with a timer. Break it for gold, shards and favour.
- **Greater relics** — forge the four lesser relics into named
  powers (armor, damage, potions, crit) with shards and gold.
- **Defiance** — court tab `9` ends the edicts and the Court's
  patience. It is also an answer; the journal says so.
- **Journal 43–54** and **save v7**. Older saves load with the
  Court still travelling; the Act IV gate survives migration.

The inventory gained a fifth tab (V, then TAB): the Court. Edicts
issue with `1`–`6`, duels with `7`, greater relics with `8`,
defiance with `9`.

## 2D flagship — thirteen worlds, fifty-two levels

The campaign grows from forty levels in ten worlds to **fifty-two
levels in thirteen worlds**:

| World | Name | Theme |
|---|---|---|
| 11 | Ashen Court | D2 white on black |
| 12 | Rotfall Sky | arena ember over ash |
| 13 | Shardhold Crown | D2 white on black |

Same design rules as always: key before door, switch before
bridge, stars are detours, and every level is completable by the
deterministic autopilot — a level it cannot finish does not ship.
Star gates keep rising (68 → 90) and stay reachable.

The **challenge layer** (`PuzzleChallenges`) scores what the
campaign always implied: per-level medals (bronze → platinum),
star routes, world mastery and a campaign grade (S/A/B/C/D). It is
pure deterministic scoring over level results — the same result
always earns the same medal, so replays and CI agree.

Puzzle Endless groups rooms into the same thirteen worlds. The
new signature features: **court banners** (world 11, favour and a
shield), **sky mines** (world 12, dash through to defuse) and
**crown shards** (world 13, the richest detour in the descent).
Past world 13 the descent loops with a depth tier. Save v6;
v5 saves migrate with no banners raised.

## Rotfall — the Court over the arena

From wave 4 (the recorded replay window stays untouched):

- **Court banners** fall into the arena; hold the ring for favour,
  cores and a shield charge.
- **Sky mines** drift from wave 6; dash through to defuse for
  score and favour, touch one slow and it bursts.
- **Three edicts** on keys `7`/`8`/`9` — Hunt, Tithe, Silence —
  issued for favour, each with its price.

Save v2 carries the court meta; v1 saves load Court-en-route.

## Shardhold — the Crown over the hold

- **Three edicts** (`K` cycles the offer): Hunt (tower damage,
  faster creeps), Tithe (interest up, Court taxes it), Vigil
  (range up, slower fire).
- **Siege waves** every fifth wave from wave 10: a deterministic
  kill quota, bonus gold and favour for a clean hold.
- **Crown shards** drop from champions; `O` forges them into a
  permanent crown level (damage and range, up to +5).

Save v3; v2 saves load with the Court still travelling.

## Toolchain — the quality layer

Six new commands, all offline and deterministic, all `--json`:

| Command | What it does |
|---|---|
| `ma3d lint [dir] [--strict]` | L9xx style/structure lint: line length (140), trailing whitespace, tabs, function length, duplicate declarations, task markers |
| `ma3d deps [dir] [--format …]` | Script dependency graph (text/dot/mermaid); cycles fail |
| `ma3d i18n [dir] [--strict]` | `tr(en, es)` census, untranslated pairs, coverage % |
| `ma3d a11y [dir] [--strict]` | 12px text floor; reduced-flash / text-scale / high-contrast hooks |
| `ma3d add-scene <name> [dir]` | Scaffold `scripts/<name>.rot` in D2; refuses overwrites |
| `ma3d release [dir] [--strict]` | verify + lint + i18n + a11y + lockfile, one verdict |

`ma3d release` is the command CI runs before a store build.
Completions and help cover the new commands from the same table,
so they cannot drift.

## Testkit — structure-aware fuzzing

- **ByteMutator** with named, weighted strategies (bit flip, byte
  set/add, truncate, extend, splice, dictionary, interesting
  integers) and a Rotlang/save dictionary.
- **CorpusMinimizer** (ddmin): shrink a failing input to its
  essential core, deterministically.
- **SeedCorpus**: checksummed hex corpus format; corruption fails
  loudly instead of fuzzing garbage.
- **DifferentialTester**: two implementations over generated
  inputs, first divergence with its seed (Kotlin vs Rust core,
  VM vs AOT).
- **ReplayDivergenceFinder**: the first tick two hash sequences
  disagree — where a desync investigation starts.
- **FlakinessProbe**: N runs, distinct-hash count. Deterministic
  means exactly one.
- **BudgetedFuzzer**: coverage-guided, iteration-budgeted (never
  wall-clock), crashes recorded with their exact input.

## Bench — benchmarks as evidence

- **ScalingAnalysis**: log-log exponent fit — is it O(n) or
  O(n²)? — with classification and cost prediction, swept through
  the determinism bench so every size is also a hash check.
- **Percentiles**: p50/p90/p99/max and jitter; tail-within-factor
  gates for frame budgets.
- **FramePacing**: hitches, over-budget frames, mean fps, 1%-low
  fps and a pacing score.
- **BaselineFile**: checksummed baseline format; hand edits are
  detected.
- **RegressionSuite**: whole-run verdicts vs baselines, missing
  baselines reported (never silently passed), markdown table for
  CI comments.
- **WorkloadCatalog**: the named reference workloads as one
  deterministic suite with golden hashes.

## Saves and migration

| Game | Save | Older saves |
|---|---|---|
| Emberfall | v7 | Court travelling; gate survives |
| Puzzle Endless | v6 | no banners/crowns |
| Rotfall | v2 | Court en route |
| Shardhold | v3 | Court travelling |

Migration is by key presence, as always: new keys have defaults,
old saves load as a fresh-but-progressed party.

## Honest limits of this wave

- The Court is a political layer, not a new map: Emberfall's
  dungeon geometry is unchanged, and Act IV does not move the
  `act` scaling axis.
- Duel champions reuse the Warden body; a bespoke champion rig is
  future work.
- `ma3d lint` is structural, not semantic: it does not type-check
  (that is `ma3d check`) and its function-length rule is a budget,
  not a law.
- The budgeted fuzzer's coverage is caller-supplied; the engine
  does not yet instrument Rotlang bytecode coverage for it.

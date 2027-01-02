# Rotlang guide

Rotlang is Ma3d's one gameplay language. **Almost everything a game needs
is written in Rotlang**: gameplay, AI, HUD/UI logic, scenes, waves,
scoring, save data, audio cues. Assets live in the project/editor; logic
lives in `.rot` scripts. There is no parallel path — no GDScript-plus-C#,
no native extension tier for users. Kotlin is the engine and toolchain:
entity storage, physics integration, rendering backends, audio playback,
the compiler/VM and editor. The standard library and host APIs are
first-class product surface, because they are what games are built from.

```rotlang
archetype bat { hp = 20.0; sprite = "bat"; score = 10 }

var score = 0

scene game {
    enter {
        val hero = spawnEntity("player", 480.0, 320.0, 26.0, 26.0)
        setSprite(hero, "hero")
        playMusic("game-theme", 0.6)
    }
    tick {
        val moveX = axis("moveX", "left", "right")
        setVelocity(playerId, moveX * 210.0, 0.0)
        physicsStep(dt)
        if (keyPressed("space")) { shoot() }
    }
    draw {
        drawEntities(5)
        drawBar(20.0, 18.0, 240.0, 16.0, playerHpFraction(), "#5aff8a", "#222233", 20)
        drawText(20.0, 58.0, "SCORE $score", 22.0, "#ffffff", 20)
    }
}
```

## One path, mature stdlib: coverage by area

`RotlangStdlib.registerAll` (pure libraries) plus `RotGameHost.registerInto`
(stateful game systems) are registered together before compiling a game
script. Every host function is typed, documented in the catalog
(`HostFunctionDoc`, used by LSP/docs), total over bad input (dead entity
ids read as defaults, writes return `false`), and deterministic.

| Area | What Rotlang gets | Status |
| --- | --- | --- |
| ECS / entities | `spawnEntity`, `despawnEntity`, `queryEntities`, `queryRadius`, `nearestEntity`, components (position, velocity, size, health, sprite, tag, solid, gravity scale, facing, grounded, age), per-entity data bag | Covered (2D AABB entities) |
| Scenes | `scene name { enter/tick/draw }` declarations, `sceneGo/Push/Pop`, persistent store across scenes | Covered |
| Input | `keyDown/Pressed/Released`, `axis` (analog + digital fallback), mouse position/buttons | Covered (shell feeds frames) |
| Physics | `physicsStep` (gravity, substeps, axis-separated AABB resolution, world bounds), `overlaps`, `contactsOf`, `collidedWith`, `raycast` | Covered (2D AABB; no rigid-body solver) |
| Render / HUD / UI | Draw list as data: `drawRect/Circle/Line/Text/Bar/Sprite`, `drawEntities`, layers, camera follow/zoom/shake | Covered as model; GPU/editor rendering is engine-side |
| Audio | `playSound(name, volume, pitch)`, `playMusic/stopMusic`, master volume, play counts | Covered as event model; playback is engine-side |
| Animation | Sprite keys + script-driven timing/timers; tween/easing math in stdlib | Partial: no skeletal/clip system in script API yet |
| AI | Queries, raycast line-of-sight, threat/wave math, RNG streams, timers, state in data bag | Covered as primitives; no navmesh/behaviour-tree runtime yet |
| Networking | — | Gap: no script net API yet (engine `net` module is not exposed) |
| Save | Versioned key-value `saveSet/Get/Export/Import` (canonical JSON, newer-schema rejection) | Covered |
| Assets | Sprite/atlas keys, archetype tables | Partial: no asset loading/streaming API in script yet |
| Math | Stdlib math, game curves (`damageFalloff`, `waveBudget`, `curveSample`, ...), vectors as data classes + operators | Covered |
| Time | Tick-driven clock, named timers with phase-keeping repeat, `deltaTime` | Covered |
| Events | `emitEvent` + poll/drain, per-name counts | Covered |
| Coroutines / tasks | Generators (`yield`), cooperative stdlib helpers | Partial: no async/await task scheduler in script yet |
| Data / text | Collections, strings, JSON, regex, CSV/XML, time/text, units, testing assertions | Covered in stdlib |
| Random | Seeded named streams (`rngFloat("spawn")`, `rngInt`, `rngChance`, `rngPick`) | Covered, replay-safe |

Honest gaps are deliberate scope, not parallel paths: when networking,
animation clips or asset streaming land, they land as Rotlang host APIs
with docs and tests, not as a Kotlin extension tier.

## Syntax: Kotlin-inspired, Rotlang's own

Rotlang takes the best of Kotlin — clean declarations, lambdas and DSLs,
data/sealed/enum types, extensions, nullables — and bends it toward
games. It is not a Kotlin clone.

### Shared with Kotlin

```rotlang
val speed: Float = 210.0          // immutable
var hp = 100                      // mutable, inferred
fun damage(amount: Int): Int = hp - amount   // single-expression fun
fun greet(name: String, punct: String = "!"): String = "Hola, $name$punct"

val doubled = map([1, 2, 3]) { it * 2 }              // trailing lambda, implicit it
val total = reduce([1, 2, 3], 0) { acc, n -> acc + n }
val label = if (hp > 0) { "alive" } else { "dead" }  // if as expression

val text = when (hp) {
    0 -> "dead"
    in 1..25 -> "critical"
    100 -> "full"
    else -> "hurt"
}
val maybeName: String? = findName()
val shown = maybeName?.upper() ?: "unknown"   // ?. and elvis
```

- `data class Player(val name: String, var hp: Int = 100)` with structural
  `==`, `hashCode()`, `toString()` (`Player(name=Ada, hp=100)`),
  `copy(hp = 30)`, destructuring `val (name, hp) = player`, methods and
  `companion object` factories.
- `sealed class Shape { data class Circle(val r: Float) : Shape; object Empty : Shape }`
  with exhaustive `when` (no `else` needed when every variant is covered).
- `enum class Kind(val score: Int) { BAT(10), BOSS(500) }` with
  `Kind.BAT.score`, `.name`, `.ordinal`, `Kind.values()`, `Kind.entries`,
  `Kind.valueOf("BAT")`, methods, exhaustive `when`.
- `object Audio { var volume = 0.8; fun play() { ... } }` singletons.
- Extension functions `fun Int.doubled(): Int = this * 2`, including on
  data types (bare fields resolve to `this.field`); `infix fun`;
  bounded `operator fun` (`plus`, `minus`, `times`, `div`, `rem`,
  `unaryMinus`, `compareTo`) dispatched on the data-class type tag with
  native fallback for numbers/strings/lists.
- Delegates: `val config by lazy { ... }`,
  `var volume by observable(0.8) { old, new -> setMasterVolume(new) }`
  (top-level properties).
- Generics with variance annotations: `fun <T> firstOr(xs: List<T>, fallback: T): T`,
  `List<out Int>` (variance is erased; lists are covariant, function
  parameters contravariant).
- String templates `"$name hp=${hp * 2}"`, ranges `0..10`, `0 until 10`,
  `10 downTo 0`, named/default arguments, destructuring, spread,
  try/catch/throw, generators with `yield`.

### Rotlang's own twists

- **`scene` declarations** are gameplay structure, not a library pattern:
  `scene menu { enter { ... } tick { ... } draw { ... } }`, dispatched by
  generated `sceneEnter/sceneTick/sceneDraw`. The tick section gets
  `dt: Float` for free.
- **`archetype` declarations** are tuning tables in the language:
  `archetype bat { hp = 20.0; sprite = "bat" }`, read with
  `archetype("bat").hp`. No asset pipeline round-trip for numbers a
  designer tweaks.
- **Receiver DSLs over entity ids**: `enemy(Kind.BAT, at) { it.tune(...) }`
  where the trailing lambda's `it`/`this` is the fresh entity and host
  setters do the work. Cleaner than Kotlin builder boilerplate because
  the host API is flat and total.
- **No class hierarchy**: data/sealed/enum/object values are tagged maps
  with structural equality. There is no inheritance tree to fight, no
  `open`/`final`, no visibility modifiers. Sealed variants and `is`
  checks work through the tag.
- **Determinism as language contract**: no wall clock, no ambient
  randomness. Time advances by ticks, RNG is seeded named streams, and
  `RotGameHost.stateHash()` makes replays verifiable. Same seed + same
  input frames = same hash, always.
- **Hot reload semantics in the syntax**: top-level `val` is tuning
  (reload takes the new value), `var` is state (reload preserves it),
  and host state lives outside the script module, so editing gameplay
  code mid-run never resets the world. A broken edit keeps the old
  script running.
- **Cleaner than Kotlin where Kotlin is verbose**: no semicolons, no
  `Unit` return annotations needed, brace lambdas are arity-lenient
  (a DSL block may ignore its receiver), `{ hp: 30 }` in lambda position
  returns the map, contextual keywords (`data`, `scene`, `by`, ...) stay
  usable as ordinary identifiers elsewhere.
- Pipe operator `xs |> filter { it > 0 } |> sum()` and legacy `match`
  remain available; the formatter migrates legacy code to the primary
  syntax.

### Legacy spellings (deprecated aliases)

Older Rust-flavoured Rotlang still runs: `fn`, `let`, `match` with
`1 | 2 ->` and `_ ->`, `fn(x) => x` lambdas, `-> Type` returns. They are
aliases, not a second dialect to write new code in: examples, samples,
the formatter and LSP all emit the primary syntax.

## Writing a game

The shell contract is deliberately tiny. Kotlin registers the stdlib and
game host, loads the `.rot` resource, then per tick:

```kotlin
host.beginTick(dt, inputFrame)   // input edges, timers, draw list cleared
script.call("onTick", listOf(RotValue.FloatValue(dt)))
val frame = host.render.commands()  // draw list data for the renderer
val sounds = host.audio.drain()     // audio events for the backend
```

`samples/arena-game` contains Rotfall, a complete arena game
(menu/game/pause/game-over, waves, boss, pickups, HUD, save data) whose
logic is `src/main/resources/rotfall/game.rot`; its Kotlin shell only
boots, ticks and exposes draw/audio/hash. Emberfall's tuning script and
the vertical-slice script also use the primary syntax.

## Sandbox and determinism

Scripts run in a stack VM under `VmLimits` (instruction budget, call
depth, stack, range size). No filesystem, network or clock access exists
in the language; host functions are the only bridge and are
signature-checked at compile time and call time. Compile problems are
`ScriptError` lists with spans; runtime problems are structured
`VmError`s. Nothing throws across the API.

## Tooling

`AstFormatter` (idempotent, emits primary syntax, folds generated
declarations back into data/scene/archetype sugar), document symbols,
diagnostics, hover and completions via the LSP payload models, bytecode
`disassemble()`, a budget-stepping debugger facade, and the example
library (`RotExamples`) in primary syntax. See `rotlang-vm/README.md`.

## Entry points: `scene game` first, `main()` optional

A game does not need a `main()` function. It enters through the
`scene game` declaration, with `ma3d.rot`'s `main` key pointing at
the principal file:

```rotlang
// scripts/main.rot — ma3d.rot declares main = "scripts/main.rot"
scene game {
    enter { /* build the world */ }
    tick { /* one fixed step, dt in scope */ }
    draw { /* draw list as data */ }
}
```

`fun main()` remains available for standalone programs, tools,
tests and the AOT export entry (`--entry main` makes a standalone
binary; the library form keeps the engine runtime in control).
`ma3d verify` enforces the rule: a project with neither
`scene game` nor `fun main()` fails the CI gate, and
`ma3d export-plan` reports which entry kind an export will use
before anything compiles. The flagship games are the reference:
Emberfall, Puzzle Endless, Shardhold and Rotfall all enter through
scenes, with save data, HUD and menus in the same Rotlang files.

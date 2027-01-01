# ADR-0008: Rotlang-first gameplay

Date: 2026-12-31. Status: accepted (Emanuel's design clarification).

## Decision

Creating a game with Ma3d is written in **Rotlang**, not Kotlin.

- Kotlin is for the engine itself, heavy systems (rendering, physics,
  ECS storage, audio DSP, networking, content pipeline) and optional
  native extensions.
- The complete gameplay of a user game should be writable in Rotlang
  with hot reload: entities/ECS access, input, physics queries and
  movement, render/HUD draw submission, audio events, scenes, save
  data, timers and RNG are host APIs exposed to Rotlang.
- Sample games that demonstrate user-facing gameplay should be written
  predominantly in Rotlang, with only a minimal Kotlin host that boots
  the engine, feeds input/ticks and presents frames. Kotlin samples
  remain valid as engine/system integration tests, but they are not
  the model for how users write games.

## Consequences

- Host API completeness is a release criterion: if a gameplay feature
  cannot be expressed in Rotlang, the missing host API is engine work,
  not a reason to drop to Kotlin.
- Hot reload must preserve host/world state while replacing script
  logic, so gameplay can iterate live.
- Rotlang stdlib and host bindings are versioned and tested like any
  other public API; deterministic scripted-input tests with state
  hashes guard them.

## Language design direction (Emanuel, 2026-12-31)

Rotlang should not look like Rust (the early `fn`/`let` style). The
primary syntax is Kotlin-inspired but with its own clean identity:
`fun`/`val`/`var` (or a clean own variant), trailing lambdas, lambdas
with receiver for scene/entity/UI DSLs, `when`, extension functions,
nullable types with `?.`, data-like types and string templates.

Migration rule: the parser accepts the new syntax as primary; the old
syntax may remain as a deprecated alias with tests where compatibility
is needed. Stdlib, samples, formatter, LSP, docs and the Rotlang guide
use the new syntax, and the Rotlang-first sample game showcases the
clean DSL style.

Kotlin-style constructions are part of the language: `data class`
(equals/hashCode/toString/copy/destructuring), `sealed class`/
`sealed interface` with exhaustive `when`, `enum class`, `object` and
`companion`, extension functions, clean `infix` where it fits, bounded
operator overloading, delegates (`by lazy`, observable) where the
design supports them, and generics with variance where they already
exist. All in the new primary syntax, used in stdlib, samples and the
Rotlang-first game.

Rotlang is Kotlin-inspired, not a Kotlin clone: it takes the best of
Kotlin and adds game-native twists (scene/entity DSLs, first-class
gameplay constructs, cleaner syntax where Kotlin is verbose). The
Rotlang guide documents what it shares with Kotlin and where it
deliberately differs, so it reads as Rotlang.

## One path: Rotlang (Emanuel, 2026-12-31)

Almost everything a game needs is done in Rotlang, which requires a
very mature std API. Ma3d deliberately does **not** offer parallel
extension paths like Godot's GDScript + C# + GDExtension: there is one
path, Rotlang. Assets/resources have their place in the project and
the editor, but all game logic is Rotlang, all of it.

Implications: the Rotlang stdlib and host APIs are first-class product
covering the whole engine (ECS/scene, input, physics, render/HUD/UI,
audio, animation, AI, networking, saving, assets, math, time, events,
coroutines/tasks) with docs, examples and tests. Samples and games
write their logic in Rotlang. Kotlin remains only for the engine and
the toolchain, not as a user extension path.

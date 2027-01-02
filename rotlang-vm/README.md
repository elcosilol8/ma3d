# rotlang-vm — Rotlang lexer, parser, checker, bytecode VM, hot reload

Rotlang is Ma3d's one gameplay language (see `docs/rotlang-guide.md`):
Kotlin-inspired syntax with its own game-first twists, compiled by a real
pipeline — no Kotlin lambdas disguised as scripts:

```
source ──▶ Lexer (spans) ──▶ Parser (AST) ──▶ Checker (types) ──▶ Compiler
       ──▶ stack bytecode (Op/Instr, disassemblable) ──▶ RotVm (frames, sandbox)
```

Host calls go through the frozen Phase 0 contract in `:rotlang`
(`RotValue` / `HostRegistry` / `HostResult`) unchanged. The game host API
(entities, input, physics, draw list, audio events, scenes, save, timers,
seeded RNG) lives in `rotlang-stdlib` (`RotGameHost`).

## Language (primary syntax)

- **Declarations**: `fun name(p: Type): Type { ... }`, single-expression
  `fun f(x: Int): Int = x * 2`, `val`/`var` with inference, extension
  functions `fun Int.doubled()`, `infix fun`, bounded `operator fun`,
  local functions, generics `fun <T> f(...)` with variance annotations
  (`List<out T>`, erased).
- **Types**: `data class` (equals/hashCode/toString/copy/destructuring,
  methods, `companion object`), `sealed class`/`sealed interface` with
  exhaustive `when`, `enum class` (entries, values/entries/valueOf,
  methods), `object` singletons. Values are tagged maps with structural
  equality — no class hierarchy. Plus `Int Float Bool String Unit
  List<T> Map<K, V> Any`, nullables `T?` with `?.`/`?:`/`!!`, function
  types including receiver types `Int.() -> Unit`.
- **Game declarations**: `scene name { enter/tick/draw }` (tick receives
  `dt` implicitly) and `archetype name { hp = 20.0; ... }` tuning tables,
  desugared to generated dispatchers/accessors.
- **Expressions**: brace lambdas `{ it * 2 }`, `{ x, y -> x + y }`,
  trailing lambdas, receiver DSLs (`this`/`it` is the receiver),
  `when` with/without subject (value lists, `in` ranges, `is` types,
  enum entries, guards, `else`), `if` as expression, string templates,
  ranges `..`/`until`/`downTo`, pipe `|>`, destructuring, spread,
  named/default arguments, delegates `by lazy`/`by observable`
  (top-level), try/catch/throw, generators (`yield`).
- **Legacy aliases (deprecated)**: `fn`, `let`, `match` with `|` patterns
  and `_`, `fn(x) => x`, `-> Type` returns still parse and run; the
  formatter migrates them to primary syntax.

## Semantics worth knowing

- `Int` widens to `Float`; integer division truncates; division by zero,
  overflow, index errors and type mismatches are structured runtime
  errors (`VmError` + span). Compile problems are `ScriptError` lists
  with spans. Nothing throws across the API.
- Globals initialize in declaration order; functions are hoisted.
- **Sandbox**: instruction budget, call depth, value stack and range size
  limits (`VmLimits`). No clock/filesystem/network in the language.
- **Hot reload** (`ScriptModule.reloadIfChanged`): unchanged source is a
  no-op (SHA-256). New source compiles first; a compile error or failing
  initializer leaves the previous module and state intact. Top-level
  `var` globals keep their values across reload; `val` tuning constants
  take the new value. Host state (entities, save, RNG) lives outside the
  module and is preserved by construction.

## Tooling

`AstFormatter` (idempotent, primary syntax), LSP payload models
(diagnostics, hover, completions with primary-syntax snippets, document
symbols including type/scene/archetype declarations), bytecode
`disassemble()`, a stepping debugger facade, modules/imports, an
optimizer, a Kotlin transpiler, and the `RotExamples` library.

## Example

```rot
val speed = 6.0           // tuning: hot reload picks up edits
var x = 0.0               // state: preserved across hot reload

fun tick(dt: Float): Float {
    x = clamp(x + speed * dt, 0.0, 10.0)
    return x
}
```

## Checker semantics (wave 8)

- **Numeric flavour is preserved.** `min`/`max`/`abs`/`clamp` of Ints
  type and evaluate as `Int` (exact past 2^53, on the VM, in AOT and
  in the Kotlin transpiler); any `Float` operand widens the result
  to `Float`. The same rule covers `sum`/`product`/`reverse`, and
  `floor`/`ceil` return `Int`. These are builtins: host registries
  must not re-register them as Float host functions, because host
  functions shadow builtins and silently break the flavour.
- **Declared members are checked.** An `object` singleton and an
  `enum` name are typed as their declared type, so `Audio.volme`,
  `player.mana`, `Kind.DRAGON` and `Audio.stop()` are compile-time
  errors with did-you-mean hints and the member list — never runtime
  nulls. Field assignment checks existence, `var`-ness (a `val`
  field changes through `copy(field = ...)`) and the stored type;
  `player["hp"]` is checked like `player.hp`, a computed key on a
  declared type is an error pointing at the field form. Generic
  declared types substitute (`Box<Int>.value` is `Int`), method
  dispatch and `copy` keep the receiver type, and calling a method
  the receiver's type does not have fails at compile time.
- **Inference is bidirectional.** Lambda parameters infer from the
  expected function type (`val heal: (Player) -> Int = { it.hp }`),
  generic returns infer from the slot (`val xs: List<Int> =
  emptyList()`), generic function references instantiate from the
  slot (`val smaller: (Int, Int) -> Int = min`), and short-circuit
  narrowing works inside conditions (`name != null &&
  name.length > 0`, `shape !is Circle || shape.radius > 0`).
  `x !is T` and `x !in list` parse as the negated tests.
- **Declarations are validated.** Duplicate types/fields/methods/
  enum entries, field/method clashes, unknown or non-sealed
  supertypes and mistyped property initializers
  (`object Audio { var volume: Float = "loud" }`) are errors.
  Shadowing a builtin/host/intrinsic name, self-assignment,
  self-comparison and duplicate `when` type branches warn.
- **Errors are typed data.** Gameplay code returns result maps
  (`std/result`, `std/option`); expected failures are values a
  script `when`s over, never exceptions across the host boundary.

## Source-level std modules

`rotlang-stdlib` ships Rotlang modules a game imports by name —
`std/result`, `std/seq`, `std/async`, `std/option`, `std/math`,
`std/text`, `std/grid`, `std/easing`, `std/vec`, `std/random`,
`std/color`, `std/fsm`, `std/timer`, `std/inventory`, `std/hex`, `std/quest`,
`std/dialogue`, `std/save`, `std/turn`, `std/behavior` — typed with generics, pure and
deterministic, running identically on the VM and through linked
AOT export. Combinators that take closures live there, not in host
functions, because a host function cannot invoke a script closure:
that is the one-path rule in practice. `std/random` is seeded and
explicit (`{value, rng}` draws) so replays reproduce exactly;
`std/fsm` machines are immutable values whose missing transitions
are typed error results; `std/color` parses hex as a typed result.
The LSP resolves members against declared types for completion,
hover, signature help, definition and did-you-mean quick fixes.


Wave 9 tooling: `RotlangProgramAnalysis` (call graph, transitive effect/
purity inference, recursion cycles, complexity metrics and findings the
checker does not report), `RotlangRefactor` (organize imports, extract/
inline variable, flip if/else, compound assignments, rename validation as
LSP text edits), `RotlangDebugAnalysis` (stop diffs, watch timelines, hot
lines, call-stack reconstruction and first-divergence between two recorded
runs for replay desync hunting), `RotlangBytecodeVerifier` (operand bounds
plus stack-depth abstract interpretation over the CFG) and
`AotConformance` (construct census, subset coverage and a VM-vs-AOT
differential corpus harness). The stdlib host API also gained achievements
(`ach*`) and localization (`loc*`) with locale fallback and plurals.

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

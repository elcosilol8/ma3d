# rotlang-vm — Rotlang lexer, parser, checker, bytecode VM, hot reload

A genuine, documented subset of Rotlang (Part II of the mega prompt), built as
a real pipeline — no Kotlin lambdas disguised as scripts:

```
source ──▶ Lexer (spans) ──▶ Parser (AST) ──▶ Checker (types) ──▶ Compiler
       ──▶ stack bytecode (Op/Instr, disassemblable) ──▶ RotVm (frames, sandbox)
```

Host calls go through the frozen Phase 0 contract in `:rotlang`
(`RotValue` / `HostRegistry` / `HostResult`) unchanged.

## Language subset (exact)

- **Lexical**: `//` and nesting `/* */` comments; decimal/hex integers with
  `_` separators; floats (`1.5`, `1e3`, `2.0f`); strings with
  `\n \t \r \" \\` escapes (no templates — use `+` and `str(...)`);
  identifiers `[A-Za-z_][A-Za-z0-9_]*`; keywords `let val var fn fun if else
  while for in return break continue true false and or not`. Semicolons are
  optional; newlines are insignificant.
- **Types**: `Int Float Bool String Unit List Any`. `Int` widens to `Float`
  (assignment, arguments, returns, mixed arithmetic). `List` is
  unparameterised; element access yields `Any`. Unannotated parameters are
  `Any` and are validated dynamically by the VM at typed slots. A missing
  function return annotation means `Unit`.
- **Declarations**: top-level `fn name(p: Type, ...) -> Type { ... }`
  (hoisted, recursion allowed; `:` also accepted instead of `->`), top-level
  `let`/`var` globals (initializer required), local `let`/`var` with optional
  `: Type` annotation and type inference. Shadowing in inner scopes is
  allowed; duplicate declarations in one scope are an error. Parameters,
  `let` bindings and loop variables are immutable.
- **Statements**: assignment and compound assignment (`+= -= *= /= %=`) to
  variables, `if/else if/else`, `while`, `for (x in listOrRange)`,
  `return [expr]`, `break`, `continue`, bare blocks, expression statements.
  Condition parentheses are optional.
- **Expressions**: arithmetic `+ - * / %` (string `+` concatenates with
  stringification), comparison, equality (numeric cross-type, structural for
  lists), short-circuit `&&`/`||`/`and`/`or`, unary `-`/`!`/`not`, calls by
  name `f(args)`, indexing `xs[i]` / `s[i]`, fields `.length` `.size`
  `.isEmpty` on String/List, list literals `[1, 2]`, inclusive ascending
  integer ranges `a..b` (evaluates to a List; empty when `a > b`).
- **Call resolution**: user function, then host function, then builtin.
  Arity and argument types are checked statically against user signatures,
  the `HostRegistry` snapshot at compile time, and builtin signatures.
- **Builtins**: `print`, `log` (captured to `ScriptModule.output`), `abs`,
  `min`, `max`, `clamp`, `sqrt`, `floor`, `ceil`, `len`, `str`, `int`,
  `float`, `push` (returns a new list).

## Semantics worth knowing

- Integer division truncates; division/modulo by zero (Int and Float) is a
  structured runtime error, as are integer overflow, index out of bounds,
  type mismatches at `Any` boundaries, and host failures. Nothing throws
  across the API: compile problems are `ScriptError` lists with spans,
  runtime problems are `VmError` + span.
- Globals initialize in declaration order when the module loads; reading one
  before its initializer ran is `VmError.UninitializedGlobal`. Functions may
  reference globals declared later in the file.
- **Sandbox**: each initializer run / function call gets a fresh instruction
  budget (`VmLimits.maxInstructions`, default 1,000,000), call-depth limit
  (256), value-stack limit (8192) and range-size limit (100,000). Infinite
  loops and recursion stop with structured errors.
- **Hot reload** (`ScriptModule.reloadIfChanged`): source is SHA-256 hashed;
  unchanged source is a no-op. On change, the new source compiles first; a
  compile error or a failing initializer leaves the previous module and
  state fully intact. Top-level `var` globals present as `var` with a
  compatible type in both versions keep their values (their initializer
  expressions still evaluate, the assignment is skipped); `let` globals are
  tuning constants and always take the new value. The `HostRegistry` is
  never recreated or mutated. `loadFile` + no-argument `reloadIfChanged()`
  watches a file via an injectable stamp provider (default `mtime:size`),
  with the hash check on top.

## Not in this subset (honest limits)

Classes/objects/interfaces, generics, lambdas/closures, nested functions,
method calls, field assignment, string templates, nullables, `when`,
destructuring, default/named/vararg arguments, modules/imports, coroutines,
and the Kotlin transpiler/LSP/debugger from Part II. Host values are limited
to the frozen `RotValue` set (no Vec3/record values yet); host signatures
naming types outside the subset are treated as `Any` by the checker.

## Example

```rot
let speed = 6.0          // tuning: hot reload picks up edits
var x = 0.0              // state: preserved across hot reload
fn tick(dt: Float) -> Float {
    x = clamp(x + speed * dt, 0.0, 10.0)
    setPositionX(x)      // host function from HostRegistry
    return x
}
```

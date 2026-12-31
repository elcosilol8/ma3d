# Rotlang guide (implemented subset)

Rotlang is Ma3d's scripting language: lexer, parser, type checker, bytecode
compiler and a sandboxed stack VM (`rotlang-vm`), calling host functions
through the frozen `rotlang` host API.

```rotlang
let walkSpeed = 3.0          // tuning: hot reload takes the new value
var pickups = 0              // state: hot reload preserves the value

fn tickPickup(dt: Float, touching: Bool) -> Float {
    if (touching) {
        pickups += 1
        emitPickup(pickups)  // host function, checked against its signature
    }
    return walkSpeed * dt
}
```

## Language subset

- Types: `Int`, `Float`, `Bool`, `String`, `Unit`, `List`, `Any`.
  `Int` widens to `Float`; list element access is `Any`, checked at runtime.
- `let`/`val` (immutable), `var`, optional type annotations, assignment and
  compound assignment (`+=`, `-=`, `*=`, `/=`, `%=`).
- `if`/`else if`/`else`, `while`, `for x in a..b`, `for x in list`,
  `break`, `continue`, `return`.
- `fn name(a: Float) -> Float { ... }` (also `fun`), recursion, calls by name.
- Arithmetic, comparison, logic with short-circuit, indexing, `.length`,
  `.size`, `.isEmpty`, list literals.
- Builtins: `print`/`log` (captured), `abs`, `min`, `max`, `clamp`, `sqrt`,
  `floor`, `ceil`, `len`, `str`, `int`, `float`, `push`. Resolution order:
  user function, then host, then builtin.
- Semicolons optional; newlines insignificant. `//` and nested `/* */`
  comments.

Not in the subset: classes, generics, lambdas, nested functions, method
calls, string templates, nullables, `when`, modules, coroutines. Host
values are limited to the frozen `RotValue` set (no Vec3/records).

## Sandbox

Every call runs under `VmLimits`: instruction budget (default 1,000,000),
call depth (256), stack size and range size. Infinite loops and unbounded
recursion stop with structured `VmError`s carrying source spans. Scripts
have no filesystem, network or clock access; host functions are the only
bridge and are signature-checked.

## Hot reload

`ScriptModule.load` / `loadFile` / `reloadIfChanged`. On reload, `var`
globals with a compatible type keep their values, `let` tuning takes the
new value, and a reload that fails to compile or initialize leaves the
previous module and state untouched. The host registry is never recreated.

## Tooling

`RotlangFormatter` (idempotent, semantics-preserving), document symbols,
diagnostics and hover via `RotlangLanguageService` (LSP payload models; no
transport bundled), bytecode `disassemble()`, and a budget-stepping
debugger facade (`RotlangDebugger`). See `rotlang-vm/README.md`.

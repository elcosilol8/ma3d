# rotlang

Host boundary of Rotlang: typed values (`RotValue`), the host
function registry (`HostRegistry`) with checked calls and structured
errors, and the typed-result vocabulary (`RotResult`, `RotOption`,
`RotError`) every fallible subsystem returns.

Declared host type names use the script type grammar — `Int`,
`Float` (accepts Int by widening), `String?`, `Int | String`,
`List<Int>`, `Map<String, Float>`, `(Int) -> Bool`, and declared
type names matched against tagged maps — and are checked
element-wise at call time, with Int-to-Float coercion applied
wherever the declared type says Float (`rotTypeMatches`,
`coerceRotValue`). Errors are data: a host failure is a
`HostError`/`RotError` value with a stable dotted code, never an
exception crossing into script code. The language itself (lexer,
parser, checker, VM, AOT) lives in `rotlang-vm`; the game host API
and source-level std modules live in `rotlang-stdlib`.

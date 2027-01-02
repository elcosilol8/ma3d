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

Wave 9 adds `RotBinary`, the canonical binary encoding of `RotValue` data
(sorted map keys, zigzag varints, exact float bits, CRC-32 frame, typed
errors, size/depth limits) for save games, replays and snapshots, plus
`HostCompat`, which classifies host-API signature changes as compatible or
breaking and suggests the semantic-version bump they require.

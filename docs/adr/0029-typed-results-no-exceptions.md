# ADR-0029: Typed results only, no exceptions in Rotlang

Status: accepted (Emanuel, 2026-12-31)

## Decision

Rotlang errors are **typed results only** — no exceptions as the
error mechanism of the language or std. Fallible APIs return
`Result<T, E>` (sealed, exhaustive `when`); ergonomics keep gameplay
light: `?` propagation operator, `when` exhaustiveness checked by the
compiler/LSP, combinators (`map`, `flatMap`, `orElse`, `unwrapOr`),
and defaults where failure is routine (missing asset -> placeholder +
diagnostic, not a crash).

Internal engine bugs may fail hard **outside** the language (Kotlin
side, loud and early in development); they are never a control-flow
tool exposed to Rotlang code. The current VM try/catch/throw and the
AOT `Result` mapping are transitional: language surface migrates to
typed results, throw/catch deprecated then removed per ADR-0022.

## Consequences

- Determinism and rollback (ADR-0017) get simpler: failures are
  values in the simulation, snapshotable and replicable.
- Std APIs audit: every fallible function declares its error type;
  LSP shows unhandled results as warnings/errors.
- Flagships prove ergonomics in real gameplay code before 1.0.

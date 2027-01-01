# ADR-0037: First-class testing in Rotlang

Status: accepted (Emanuel, 2026-12-31)

## Decision

Testing is **first class in Rotlang**, shipped with the toolchain:

- **Unit test DSL** in the language (`test { ... }`, assertions,
  fixtures) run by `ma3d test` and Studio.
- **Deterministic headless simulation tests**: spin a scene/world
  without GPU, drive it with **action inputs** (ADR-0035), assert
  state after N ticks — same determinism guarantee as production
  (ADR-0033), so tests are exact, not flaky.
- **Replay tests**: recorded input replays as regression fixtures,
  hash-chain verified.
- **Property testing**: generators + shrinking for std and gameplay
  invariants.

Flagships (ADR-0018) carry real suites in Rotlang; engine CI keeps
its Kotlin tests and adds flagship Rotlang tests as they land.

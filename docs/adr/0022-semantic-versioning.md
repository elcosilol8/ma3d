# ADR-0022: Honest semantic versioning

Status: accepted (Emanuel, 2026-12-31)

## Decision

Ma3d uses **honest semantic versioning**:

- In **0.x**, the API may break between minor versions — always with
  a migration guide and, where feasible, an automatic migration tool
  (`ma3d migrate` in the toolchain).
- From **1.0**, nothing breaks without a major bump. Deprecations
  warn at least one version before removal.

Applies to the engine runtime, Rotlang language/stdlib, `ma3d.rot`
schema (ADR-0011, already versioned with migrations), Studio and
toolchain — one version train for the product.

## Consequences

- Every release ships changelog + migration notes; breaking changes
  without a guide do not merge.
- Rotlang compiler emits deprecation warnings with the replacement;
  LSP surfaces them.

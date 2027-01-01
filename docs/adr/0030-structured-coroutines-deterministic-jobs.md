# ADR-0030: Structured coroutines for gameplay, deterministic jobs below

Status: accepted (Emanuel, 2026-12-31)

## Decision

Rotlang concurrency is **structured coroutines, Kotlin-style**, tied
to entity/scene lifetimes for gameplay: a coroutine launched by an
entity dies with the entity, scene unload cancels its scope,
`delay`/animation waits are tick-based and deterministic. No threads
or locks are exposed to gameplay code — ever.

Below, the ECS runs **deterministic parallel jobs** (archetype
chunks, fixed reduction order) so parallelism never breaks
determinism, rollback or replay (ADR-0017). Gameplay coroutines
observe a single logical thread; the engine parallelizes systems
underneath.

## Consequences

- Std: `entity.launch { ... }`, scene scopes, cancellation,
  tick-based delay, async asset load returning typed results
  (ADR-0029).
- Hot reload preserves/cancels scopes by rule, documented and tested.
- AOT (ADR-0013) lowers coroutines to state machines; VM and AOT
  semantics identical.

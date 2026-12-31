# ecs

Entity/World contract with deterministic ascending-index iteration.
Phase 0 storage is sorted maps; archetype storage replaces it in Phase 2
behind the same API. Does not do: systems scheduler, change detection, parallel iteration.

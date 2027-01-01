# ADR-0016: ECS underneath, friendly scenes on top

Status: accepted (Emanuel, 2026-12-31)

## Decision

**ECS underneath, friendly scenes on top.** In Ma3d Studio and the
Rotlang DSL the author works with Godot-like scenes, named entities,
hierarchies and prefabs. That layer compiles down to ECS
entities/components with no runtime cost: the scene tree is an
authoring structure, the archetype ECS is the runtime truth
(deterministic, cache-friendly, job-parallel).

The Rotlang std also exposes **direct ECS** (queries, archetypes,
change ticks) for whoever wants to go low — same world, no second
runtime, no parallel extension path (ADR-0008).

## Consequences

- Scene/prefab serialization maps 1:1 to component sets; hierarchy
  transforms resolve into flat component data at load/cook time.
- Studio hierarchy/inspector edit components through the scene lens;
  the profiler shows archetypes underneath.
- Rotlang DSL: `scene { entity("Player") { transform(...); sprite(...) } }`
  style builders compile to ECS spawns; `world.query<...>` stays
  available in the same file.
- Wave 5+: scene DSL in stdlib + Studio prefab workflow on top of the
  existing ECS/editor models; games keep proving both layers.

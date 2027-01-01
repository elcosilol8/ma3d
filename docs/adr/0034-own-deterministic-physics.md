# ADR-0034: Own deterministic 2D and 3D physics

Status: accepted (Emanuel, 2026-12-31)

## Decision

Physics is **Ma3d's own, deterministic, 2D and 3D**, integrated with
the ECS (bodies/colliders/joints as components, ADR-0016), with
**snapshot/rollback** as a built-in property for replays and
multiplayer (ADR-0017/0033). **Jolt and Box2D are references only**
— studied for algorithms, never dependencies; no third-party physics
licensing or determinism compromises.

2D physics is its own solver for the 2D pipeline (ADR-0014), not the
3D solver flattened. Performance work (broadphase, islands, SIMD,
Rust/JNI hot paths per ADR-0010) keeps bit-identical results.

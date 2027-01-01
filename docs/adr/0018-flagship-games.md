# ADR-0018: Two flagship games

Status: accepted (Emanuel, 2026-12-31)

## Decision

Ma3d keeps **two flagship games** in the repo as living reference:

- **3D: Emberfall** — grows into a complete game, logic in Rotlang
  (ADR-0008), single player and co-op (ADR-0017), showcase of
  PBR/Vulkan/physics.
- **2D: a polished platformer/twin-stick for Android** — showcase of
  tilemaps, sprites, 2D lighting and Rotlang speed (ADR-0014),
  cloneable to learn from.

Rule of thumb: **if a system does not serve the flagships, it
probably does not belong** (or waits). Engine features land because a
flagship needs them, verified by the flagship running deterministically
in CI.

## Consequences

- Every wave advances both flagships and the systems they demand.
- Flagships are Rotlang-logic games with `ma3d.rot` projects
  (ADR-0011), exportable through the toolchain; assets live in the
  project, logic in Rotlang.
- Samples beyond the flagships stay small and focused; depth goes to
  the flagships.

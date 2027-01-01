# ADR-0014: 2D and 3D first class

Status: accepted (Emanuel, 2026-12-31)

## Decision

Ma3d treats **2D and 3D as first class**, sharing one core: ECS,
Rotlang, assets, audio, net and Studio. 2D is not disguised 3D: it
gets its own pipeline — sprites, tilemaps, 2D physics, 2D particles
and 2D lighting, real pixel coordinates — while 3D keeps the PBR /
Vulkan path. Both are authored in Rotlang (ADR-0008), both ship
through the same toolchain/export (ADR-0011/0012).

## Consequences

- Every wave advances both: a reference 2D game and a reference 3D
  game keep demanding real engine features (wave 4: Emberfall 3D
  action-RPG; arena/puzzle samples cover 2D-ish gameplay headless).
- Next waves: sprite batching + atlas pipeline, tilemap editor in
  Studio, 2D rigid bodies/colliders distinct from the 3D physics,
  2D lighting (normal-mapped sprites, shadow casters), pixel-perfect
  camera modes; 3D continues Vulkan present -> materials -> GI.
- Shared systems must not assume a dimension: ECS, input, audio,
  save, net, Rotlang stdlib APIs are dimension-agnostic; render and
  physics expose 2D and 3D surfaces side by side.

# ADR-0033: Guaranteed determinism and first-class replays

Status: accepted (Emanuel, 2026-12-31)

## Decision

Simulation determinism is **guaranteed**: same seed + same inputs =
same result, cross-platform (desktop/Android, later web/iOS per
ADR-0015). Fixed-step simulation, seeded RNG, deterministic math
(fixed-point or strictly specified float ops in simulation code),
deterministic job reductions (ADR-0030), no wall-clock or hash-order
dependence in gameplay.

**Replays are first class** and input-based: a replay is seed +
input stream + version, tiny and verifiable by hash chain; playback,
seeking by re-simulation, and replay-as-test-fixture are std/toolchain
features. This is also the foundation of multiplayer rollback
(ADR-0017) and bug reports that actually reproduce.

## Consequences

- CI runs determinism checks cross-OS (hash equality on
  ubuntu/windows/macos/Android) for flagships and samples.
- Any system that cannot be deterministic (render interpolation,
  audio) stays outside the simulation state.

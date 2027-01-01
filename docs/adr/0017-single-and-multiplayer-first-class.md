# ADR-0017: Single player and multiplayer, both first class

Status: accepted (Emanuel, 2026-12-31)

## Decision

Single player and multiplayer are **both possible and first class**.
Multiplayer is in the architecture from day one: deterministic
simulation, replication declared in Rotlang (which components/state
replicate, authority, prediction, rollback, interpolation), while
single player pays **no network cost or complexity** — same game code,
local authority, no sockets opened.

Every new system thinks networked from day one: state is
serializable/snapshotable, inputs are commands, randomness is seeded,
time is ticks. If a feature cannot replicate or roll back, that is a
design bug to fix, not a multiplayer-mode rewrite later.

## Consequences

- Rotlang std exposes replication declarations next to component
  definitions; the compiler/runtime derive snapshot/delta/rollback.
- Existing foundations already point here: deterministic ECS/physics,
  net replication/prediction/rollback modules, Emberfall replay
  hash-chain and save-continuation bit-identity.
- Wave 5+: replicated Emberfall/arena session over loopback with
  prediction+rollback tests, declared replication in the Rotlang
  sample game, matchmaking/session services in toolchain scope.

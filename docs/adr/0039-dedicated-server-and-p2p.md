# ADR-0039: Dedicated server, P2P rollback, open matchmaking

Status: accepted (Emanuel, 2026-12-31)

## Decision

Multiplayer (ADR-0017) ships two ways:

- **Exportable headless dedicated server**, self-hostable by anyone:
  same deterministic simulation, no GPU, authoritative.
- **P2P rollback** for small matches: deterministic lockstep with
  prediction/rollback (ADR-0033), no server needed.

**Matchmaking/relay are open** (protocol + reference implementation
in the toolchain scope); **paid hosting comes later, optional** —
never required to play or to ship a multiplayer game, no mandatory
Ma3d account (ADR-0032).

# ADR-0032: Local-first versioned saves

Status: accepted (Emanuel, 2026-12-31)

## Decision

Saves are **local first, versioned, with migrations**: a save written
by an older game/engine version loads in the new one through declared
migration steps (Rotlang std API), never silently discarded. Cloud
sync is **optional via platform adapters** (Steam Cloud, Play Games,
etc.) behind one std interface. **No mandatory Ma3d account** — games
work fully offline, no sign-in wall, consistent with zero telemetry
(ADR-0027).

## Consequences

- Save format: deterministic, checksummed, atomic writes with
  backups; schema version in the file, migration chain in code.
- Emberfall save v3 + migrations + bit-identical continuation is the
  reference implementation to generalize into std.
- Platform adapters are leaf modules; the game declares save slots,
  the adapter mirrors them if the player enabled the platform cloud.

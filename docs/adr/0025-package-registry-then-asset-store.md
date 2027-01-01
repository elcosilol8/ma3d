# ADR-0025: Open package registry first, paid asset store later

Status: accepted (Emanuel, 2026-12-31)

## Decision

1. **First: a free, open Rotlang package registry** — signed
   packages, malware/secret scanning on publish, dependencies declared
   in `ma3d.rot` and pinned in `ma3d.lock` (ADR-0011). Rotlang code
   packages only at first; the one-path rule (ADR-0008) means no
   native-extension packages as a parallel ecosystem.
2. **Later: a paid asset store** with commission, when there is a
   community to serve — part of the sustainability model alongside
   services/support/hosting/sponsors (Apache-2.0 core, no royalties
   on games).

## Consequences

- Toolchain gains `ma3d add/publish` against the registry protocol;
  the protocol and signing format are designed before any server.
- Registry packages are Rotlang source + assets, sandboxed by the
  normal runtime rules; no official mods (ADR-0021) is unaffected —
  packages are build-time dependencies of a game, not runtime mods.

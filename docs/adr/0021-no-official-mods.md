# ADR-0021: No official mod support

Status: accepted (Emanuel, 2026-12-31)

## Decision

Ma3d has **no official mod support**. We do not build a mod system
or user-generated-content pipeline as an engine flagship: no mod API,
no mod loading contract, no compatibility promise for third-party
content inside shipped games.

The Rotlang sandbox stays — for internal safety (project file
evaluation ADR-0011, hot reload, tooling) — but it is not an official
mod API and must not be marketed or versioned as one.

## Consequences

- Effort goes to the flagships, Studio, toolchain and Rotlang std
  (ADR-0018), not mod infrastructure.
- Games that want user content build it themselves on the normal
  Rotlang/assets APIs, at their own compatibility risk.

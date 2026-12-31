# ADR-0002: Minimal own style checker instead of ktlint in Phase 0

Date: 2026-12-30
Status: accepted for Phase 0, revisit in Phase 1

## Context

The prompt requires a pinned formatter/lint gate. Adding ktlint adds another
plugin/dependency resolution surface in a VM where Gradle cannot reach the
network directly (see the Phase 0 environment report), for a codebase of a
few thousand lines.

## Decision

Phase 0 uses `tools/style-check.py`, a real executable checker enforcing:
no tabs, no trailing whitespace, final newline, 120-column limit,
TODO/FIXME only with a registry reference, and package/directory agreement.
It runs in CI stage 1 and in `tools/build.sh`. Kotlin compiler warnings are
errors in every module, and `explicitApi()` is on for production code.

## Consequences

- No auto-formatting yet; style beyond the checks above is by review.
- Phase 1 should adopt ktlint (or equivalent) once dependency resolution is
  routine, and delete the parts of this checker it supersedes.

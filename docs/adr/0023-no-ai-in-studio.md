# ADR-0023: No AI in Ma3d Studio

Status: accepted (Emanuel, 2026-12-31)

## Decision

**No AI in Ma3d Studio.** We do not build an integrated AI assistant
in the editor. Studio is a fast, deterministic, offline-capable tool:
scene editing, Rotlang LSP, profiler, asset pipeline. External tools
users choose themselves are their business; the editor ships no AI
features, no cloud dependency, no telemetry-driven assistance.

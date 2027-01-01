# ADR-0038: Visual scripting generates readable Rotlang

Status: accepted (Emanuel, 2026-12-31)

## Decision

Studio node-based visual scripting **generates readable Rotlang**,
round-trip: nodes -> Rotlang source -> nodes. There is **no separate
visual runtime** and no second logic format — the graph is a view and
editor over the same Rotlang code (one path, ADR-0008), like the
material graph generating Rotlang shaders (ADR-0019).

Hand-edited Rotlang that maps to nodes reopens as a graph; code
outside the node subset stays text, clearly marked, never mangled.

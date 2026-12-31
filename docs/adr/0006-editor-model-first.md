# ADR-0006: Editor as headless session model first

Status: accepted (2026-12-30, Phases 1-3).

No display exists in the VM, so a GUI cannot be visually verified.
Decision: the editor is a complete headless session/command model
(hierarchy, selection, inspector, gizmo math, keyboard workflow, prefabs,
play/stop snapshots, versioned scene codec, script documents, profiler
and project-browser models, material editor model) with end-to-end tests
at the command layer. A Compose/Swing GUI binds to this model later; the
Swing window adapter in `platform-jvm` is headless-contract verified only.

# ADR-0036: VR/AR-ready architecture, implementation later

Status: accepted (Emanuel, 2026-12-31)

## Decision

The architecture is **VR/AR-ready** — camera/pose abstractions,
stereo-capable render graph, action-based input (ADR-0035),
deterministic simulation decoupled from presentation (ADR-0033) —
but **implementation comes later**, via OpenXR (desktop/Android VR)
and ARCore (Android AR) as leaf backends (ADR-0015 platform order).
No VR/AR work blocks desktop/Android 2D/3D flagships (ADR-0018);
nothing in the core may assume a flat screen so hard that stereo or
world-anchored rendering becomes a rewrite.

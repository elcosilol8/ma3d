# ADR-0035: Action-based input declared in Rotlang

Status: accepted (Emanuel, 2026-12-31)

## Decision

Input is **action-based, declared in Rotlang**: games declare actions
(`jump`, `move`, `aim`) and bindings; devices feed actions —
keyboard, mouse, gamepad, touch, gyroscope. **Full remapping** with
a std UI every game inherits (ADR-0028), device **glyphs** in UI and
tutorials, **haptics** as a std API, and **virtual touch controls**
for Android-first 2D/3D flagships (ADR-0018).

Actions are the unit recorded in replays and sent over the network
(ADR-0017/0033): deterministic, device-independent, remap-safe.

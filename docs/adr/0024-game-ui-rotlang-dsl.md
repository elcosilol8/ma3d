# ADR-0024: Game UI is a reactive Rotlang DSL on the engine GPU

Status: accepted (Emanuel, 2026-12-31)

## Decision

Game UI (HUD, menus, dialogs) is a **declarative, reactive DSL in
Rotlang**, rendered by the engine's own GPU pipeline (batched quads,
SDF text, 2D pipeline of ADR-0014). **Compose is only for Ma3d
Studio**, never inside the game/runtime: no Skia/Skiko in shipped
games, no second UI paradigm for authors to learn (ADR-0008 one path).

State-driven: UI reads game state, recomposes on change, hot reloads
with the rest of the Rotlang logic; layout, theming and input
(gamepad/touch/mouse/keyboard focus) are std APIs.

## Consequences

- Rotlang std gains `ui { column { text(...); button(...) } }` style
  builders with reactive bindings; Studio previews the same DSL.
- Runtime stays lean and portable (desktop/Android/web/iOS order of
  ADR-0015) without a UI toolkit dependency.

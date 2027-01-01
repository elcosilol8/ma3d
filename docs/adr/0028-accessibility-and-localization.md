# ADR-0028: Accessibility and localization first class

Status: accepted (Emanuel, 2026-12-31)

## Decision

Accessibility and localization are **first class in the Rotlang
std**, not per-game afterthoughts:

- **Localization**: string tables with plurals and Unicode-correct
  text (shaping, bidi where feasible), locale-aware formatting,
  hot-swappable languages; EN/ES ship with the engine (ADR-0020).
- **Input remapping** for keyboard/gamepad/touch as a std service
  every game inherits.
- **Subtitles/captions** for dialogue and important sounds, styled
  and sized by the player.
- **Colorblind modes** (palette transforms in the 2D/3D pipelines,
  shader-level, ADR-0019) and **reduced motion / reduced flashing**
  settings honored by animation, particles and UI DSL (ADR-0024).
- **Screen-reader support** for the game UI DSL: semantic tree,
  focus order, platform accessibility bridges.

## Consequences

- Flagship games (ADR-0018) prove these: Emberfall and the 2D
  flagship ship remapping, subtitles, colorblind and reduced-motion
  options through std APIs.
- Studio previews localized/accessible variants; toolchain checks
  missing translations and uncaptioned audio in `ma3d check`.

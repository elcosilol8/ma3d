# ADR-0026: Open source assets, cooked runtime format

Status: accepted (Emanuel, 2026-12-31)

## Decision

Source assets live in the project in **open, versionable formats**:
glTF for models, PNG for images, OGG/WAV for audio, TTF for fonts
(plus the other open importers already supported). They diff, merge
and survive in git.

The toolchain **cooks** them into Ma3d's own optimized binary format
per platform for runtime/export (`.ma3dpak` packages, compressed
textures, mip chains, SDF fonts, mesh optimization) — deterministic
and incremental, driven from Studio or CLI, declared in `ma3d.rot`.

## Consequences

- No proprietary source formats required or encouraged; importers for
  open formats are first class, exporters back to open formats where
  feasible.
- Cooked artifacts are build outputs, never hand-edited, never the
  only copy of an asset.

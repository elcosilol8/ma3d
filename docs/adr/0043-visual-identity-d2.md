# ADR-0043: Visual identity D2 — white on black, extruded wordmark

Status: accepted (Emanuel's decision, 2027-01-01)

## Context

Name, logo and identity were left open in the 2026-12-31 design
debate. Emanuel reviewed identity boards (directions A/B/C, then D
with more 3D typography) and chose panel **D2**: minimalist white
on black, matte white extruded 3D typography with a soft shadow.

## Decision

The Ma3d mark is the `Ma3d` wordmark in a bold geometric sans,
extruded down-left in dark grays with a pure-white front face and a
soft shadow on near-black (`#0A0A0B`). No symbol and no color
accent. Canonical assets live in `brand/` (SVG wordmark, mono
variant, square icon, favicon, 1280×640 social preview, PNG
renders); the Android adaptive icon and the Studio splash/icon are
derived from them. Usage rules (colors, clear space, minimum size,
forbidden alterations) are in `docs/brand.md`.

The code stays Apache-2.0 (ADR on licensing, 2026-12-31); the Ma3d
name and mark remain Emanuel's trademark and are not licensed by
the code license, matching the sustainability model (services,
hosting, asset store, sponsors) built around the brand.

## Consequences

- README, docs, Studio and Android present one consistent identity;
  new surfaces take assets from `brand/` instead of redrawing.
- Dark-first presentation everywhere the brand appears; light
  surfaces use the mono wordmark on a black panel, never a
  recolored mark.
- Future identity work (motion logo, Studio theme accents) must
  stay inside the black/white/gray system unless Emanuel revises
  this ADR.

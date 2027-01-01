# Ma3d brand guide (identity D2)

Chosen by Emanuel on 2027-01-01 from the D identity board (panel
D2): **minimalist white on black, matte white extruded 3D
typography with a soft shadow.** The mark is the wordmark itself —
`Ma3d` in a bold geometric sans, extruded down-left in dark grays,
front face pure white, floating over a soft shadow on near-black.
No symbol, no color accent, no gradient: the restraint is the
identity, and it matches an engine that renders its own name the
way it renders games (lit geometry on black).

## Assets (`brand/`)

| File | Use |
|---|---|
| `ma3d-logo.svg` / `ma3d-logo.png` | Primary wordmark on black (README, docs, splash) |
| `ma3d-logo-mono.svg` | Flat white wordmark, transparent (dark UI, watermarks) |
| `ma3d-icon.svg` / `ma3d-icon-512.png` | Square app icon (Studio, Android, stores) |
| `favicon.svg` | Browser favicon |
| `social-preview.svg` / `social-preview.png` | Repository/social card, 1280×640 |

Android ships the adaptive icon from
`android-app/app/src/main/res/` (black background, white wordmark
foreground); Studio bundles the splash and icon from
`editor-gui/src/main/resources/brand/`.

## Colors

- **Ma3d Black** `#0A0A0B` — background, always.
- **Ma3d White** `#FFFFFF` — wordmark front face, primary text.
- **Extrusion grays** `#26262A`–`#4A4A4E` — the 3D depth only.
- **Secondary text** `#B8B8BC` — subtitles on black.
- No other brand colors. Product UI may use functional colors
  (selection, errors, syntax), never as brand decoration.

## Usage

- Clear space around the wordmark: at least the height of the `M`
  on every side. Minimum width 96 px (below that use the icon).
- Always white on black (or the mono version on a dark surface).
  Never place the extruded version on white, photos, or gradients.
- Do not recolor, outline, rotate, stretch, add effects, or change
  the extrusion direction (down-left) or shadow softness.
- The name is written **Ma3d** (capital M, lowercase a, digit 3,
  lowercase d) in text; the language is **Rotlang**, the editor is
  **Ma3d Studio**, the CLI is the **Ma3d Toolchain**.
- Trademark: the Ma3d name and mark belong to Emanuel; the code is
  Apache-2.0, the brand is not (see ADR-0043).

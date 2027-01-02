# UI/HUD sample (Phase 5)

Touch-driven HUD model: scoring rules in Rotlang, EN/ES labels from the
i18n table, accessibility audit over the widget tree. Headless; run with
`./gradlew :samples:ui-hud:run`.

## Wave 6 — HUD/menus in Rotlang

`ui/hud.rot` + `UiRotHud`: title/HUD/pause/settings/inventory/quest
screens declared in Rotlang with a widget DSL, focus navigation with
visible rings, screen-reader announcements as events, EN/ES
localization and accessibility settings (contrast, motion, text
scale) that change the draw list live.

## Wave 7 — shop, achievements, dialogue

Three more Rotlang screens on the same widget DSL and focus model:
a shop (B) with a real gold economy (`buy`/`buy-denied` events, the
shell's economy stays source of truth), an achievements board (A)
rendering the unlocked count the shell feeds through
`achievementsUnlocked`, and a dialogue screen (D) whose choice is
emitted as `dialogue-choice` for the quest system. All screens
announce focus changes for screen readers and localize EN/ES.
Tests: `UiWave7Test`.

Dialogue now branches: the first pick opens a follow-up node with
its own line and choices, and the final pick emits the full path
(`dialogue-choice` with node*10+choice). Accessibility profiles (P
in the title) bundle contrast/text-scale/reduced-motion presets and
emit the same settings events as the settings screen.

## Wave 9 — the Court screen

Screen 9 (C from the title): the Ashen Court edict picker in the
D2 identity — white on black, favour bar, rank, six edicts with
favour/price, focus announcements EN/ES, `edict`/`edict-denied`
events for the shell. Tests: `UiWave9Test`.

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

# editor-gui — Ma3d editor frontend (Compose Multiplatform desktop)

Visual editor over the headless models in `:editor` (docking, inspector,
material graph, timeline, undoable commands). Kotlin 2.0.21 +
Compose Multiplatform 1.7.3 + Skiko 0.8.18, dark theme, no Material3:
panels and widgets are drawn with Compose UI + Foundation only.

## What is here

- Docking workspace (hierarchy / viewport / inspector / bottom tabs with
  console, timeline, material graph; project and profiler panels on demand)
  with draggable splitters, tab activation, show/hide and layout
  serialization, built on `DockLayout`/`DockNode` from `:editor`.
- Hierarchy tree with search, collapse and Ctrl+click multi-selection.
- Inspector with editable name and transform fields; every commit is
  validated and lands on the undo stack as one command.
- Embedded viewport: rendered frames from a `ViewportFrameSource`
  (RGBA pixels, physical size with DPI/render-scale, resize mailbox with
  stale-frame dropping) blitted under projected editor chrome — selection
  and hover outlines, three-axis gizmo with plane handles, labels,
  marquee rectangle and a frame-stats overlay with budget verdict.
  Raycast picking against oriented node boxes, Ctrl/Shift multi-select,
  gizmo dragging over the whole selection as one undo step,
  orbit/pan/dolly/fly camera with bookmarks and preset views.
- Assets panel (fuzzy search, kind facets, favourites, multi-select) and
  Frame Profiler panel (per-scope budgets, p50/p95/p99, 1%-low FPS,
  hitch rate, frame-time graph) next to the project/profiler panels.
- Console with severity filters and a real command language: quoting,
  registry-backed help/aliases/suggestions, history (up/down) and Tab
  completion (`help`, `select Crate*`, `align y min`, `set renderscale
  0.5`, `stats`, ...). Timeline, material graph as before.
- Workspace persistence: preferences, dock layout, camera, bookmarks,
  recent scenes and console history in a versioned `key=value` file
  (`workspace-save` / `workspace-load` console commands, atomic writes).

## Connecting the GPU renderer (integrator)

`editor-gui` deliberately does not depend on `:gpu-lwjgl`. To embed the
real GPU viewport, implement `ViewportFrameSource` in a module that can
see both (or in the app entry point) over the LWJGL offscreen renderer:

1. `render(request)` receives camera, physical pixel size, DPI scale and
   node-box snapshot (`FrameNodeBox` list) with a request id.
2. Render offscreen at `request.widthPx x request.heightPx`, read back
   RGBA8 (stride padding allowed), return `RenderedFrame` with the same
   request id, a monotonic sequence and `FrameRenderStats`.
3. Hand it to the state: `state.viewportBridge.connectSource(adapter)`.

Until then the deterministic `SoftwareFrameSource` CPU rasterizer
(filled, depth-tested, flat-shaded boxes over a ground grid) is the
fallback and the capture/test source — same request, same pixels.
- Menu bar, toolbar, status bar and keyboard shortcuts, all driven by one
  action catalogue (`Actions.kt`) dispatched through `EditorGuiState`.
- Play/stop with snapshot restore, scene save/load through the session
  codec, rename dialog, shortcuts and about overlays.

## Running

```sh
./gradlew :editor-gui:run                      # editor window (demo scene)
./gradlew :editor-gui:run --args="--scene path/to/scene.ma3dscene"
./gradlew :editor-gui:test                     # unit + headless render tests
```

## Headless captures (CI)

The UI renders off-screen with `ImageComposeScene` — no display or GPU
needed — so CI can publish editor screenshots from every OS runner:

```sh
./gradlew :editor-gui:captureEditorGui
# or explicitly:
./gradlew :editor-gui:run --args="--capture build/captures/editor.png --width 1600 --height 1000"
./gradlew :editor-gui:run --args="--capture-all build/captures"
```

`--capture-all` writes `editor-main.png`, `editor-timeline.png`,
`editor-material.png`, `editor-playing.png`, `editor-compact.png`,
`editor-viewport-frame.png` (multi-selection over the embedded frame),
`editor-assets.png`, `editor-frame-profiler.png` and
`editor-console-commands.png`.
On Ubuntu runners Skiko needs fontconfig for text rasterization
(`sudo apt-get install -y libfontconfig1`); Windows/macOS runners work
as-is. Each runner downloads its own Skiko native
(`skiko-awt-runtime-<os>-<arch>`, selected in `build.gradle.kts`).

## Dependency notes

- Explicit `*-desktop` Compose artifacts instead of the multiplatform
  coordinates, so resolution works from POM metadata alone (offline
  local-Maven prefetch cannot follow Gradle-module-metadata variant
  redirects from `ui` to `ui-desktop`).
- The Compose compiler is the Kotlin plugin
  `org.jetbrains.kotlin.plugin.compose` at the Kotlin version (2.0.21),
  which is the pairing Compose Multiplatform 1.7.3 expects.
- `androidx.*` transitive dependencies resolve from Google Maven, so the
  root `settings.gradle.kts` needs `google()` next to `mavenCentral()`.

## Wave 8 panels

Diagnostics, global Search, Profiler+, Asset Insights and Visual Sync
(`StudioPanelsWave8.kt`) render the wave-8 models from `:editor` over
live session data: no seeded profiler window, no fabricated counts.
The default theme is D2 (white on black); every label resolves
through `StudioStrings` in English or Spanish. Capture variants
`editor-diagnostics-d2`, `editor-diagnostics-es`,
`editor-global-search`, `editor-global-search-es`,
`editor-profiler-deep`, `editor-profiler-deep-empty`,
`editor-asset-insights`, `editor-visual-sync` and
`editor-command-palette-blocked` cover them headlessly through
`ImageComposeScene`.

## Wave 9 panels

Build Readiness, Asset Pipeline, Visual Debugger, Profiler Timeline
and Studio Quality (`StudioPanelsWave9.kt`) render the wave-9 models
from `:editor` over live session data. Cooking a pipeline job
validates the asset with the import rules, measures the duration and
stores the fingerprint so the asset leaves the dirty set; the
debugger steps the deterministic replay of the current graph; the
timeline only ever shows real recorded frames. Default theme is D2
(white on black); every label resolves through `StudioStrings` in
English or Spanish. Capture variants `editor-build-readiness-d2`,
`editor-build-readiness-es`, `editor-asset-pipeline`,
`editor-asset-pipeline-es`, `editor-visual-debugger`,
`editor-visual-debugger-es`, `editor-profiler-timeline`,
`editor-profiler-timeline-empty`, `editor-studio-quality-d2` and
`editor-studio-quality-es` cover them headlessly through
`ImageComposeScene`.

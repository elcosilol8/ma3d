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
- Viewport placeholder: software-projected wireframe scene on a Canvas
  (grid, axes, node boxes, links, gizmo) with orbit/pan/dolly, click
  picking and gizmo dragging committed as single undoable commands.
- Console with severity filters and editor commands (`help`, `add`,
  `select`, `undo`, ...), timeline with clips/markers/curve/playhead
  scrubbing, material graph canvas with evaluated PBR outputs, project
  browser and profiler panels.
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
`editor-material.png`, `editor-playing.png` and `editor-compact.png`.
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

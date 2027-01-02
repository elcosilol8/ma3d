package dev.ma3d.editor.gui

import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import org.jetbrains.skia.EncodedImageFormat
import java.nio.file.Files
import java.nio.file.Path

/*
 * Headless UI capture through [ImageComposeScene].
 *
 * The editor UI is rendered off-screen with Skiko's raster surface — no
 * window, no display, no GPU — and encoded as PNG. This is what CI runs on
 * ubuntu/windows/macos to produce editor screenshots as build artifacts,
 * and what the render test uses to prove the GUI actually draws.
 *
 * Determinism: the demo scene, layout, camera and console seed are all
 * fixed, so captures differ between runs only in font rasterization.
 */

/** One named capture variant (window size plus state preparation). */
public data class CaptureVariant(
    public val name: String,
    public val width: Int,
    public val height: Int,
    public val prepare: (EditorGuiState) -> Unit,
)

/** Capture variants rendered by `--capture-all`. */
public val captureVariants: List<CaptureVariant> =
    listOf(
        CaptureVariant("editor-main", 1600, 1000) { },
        CaptureVariant("editor-timeline", 1600, 1000) { state ->
            state.activatePanelTab(EditorPanel.Timeline)
        },
        CaptureVariant("editor-material", 1600, 1000) { state ->
            state.activatePanelTab(EditorPanel.Material)
            state.selectMaterialNode(5)
        },
        CaptureVariant("editor-playing", 1600, 1000) { state ->
            state.play()
        },
        CaptureVariant("editor-compact", 1100, 720) { },
        CaptureVariant("editor-viewport-frame", 1600, 1000) { state ->
            // Multi-selection over the embedded rendered frame: gizmo at
            // the centroid, selection outlines, frame stats overlay.
            val crates =
                listOf("Crate_A", "Crate_B", "Crate_C", "Barrel")
                    .mapNotNull {
                        state.session.scene.root
                            .findByName(it)
                    }
            state.selectNodesUi(crates)
            val centroid =
                crates.fold(dev.ma3d.math.Vec3.ZERO) { acc, node ->
                    acc + node.worldPosition()
                } * (1f / crates.size)
            state.setCamera(
                state.camera.copy(target = centroid, distance = 10f),
            )
        },
        CaptureVariant("editor-assets", 1600, 1000) { state ->
            state.togglePanel(EditorPanel.Assets)
            state.assetStudio.setQuery("crate")
            state.assetStudio.select("assets/models/crate.ma3dmesh")
            state.refresh()
        },
        CaptureVariant("editor-assets-grid", 1600, 1000) { state ->
            state.applyLayoutPresetById("level-design")
            state.assetStudio.select("assets/materials/ground.ma3dmat")
            state.refresh()
        },
        CaptureVariant("editor-frame-profiler", 1600, 1000) { state ->
            // Real measured viewport frames, not a seeded window.
            state.renderRealProfilerFrames(60)
            state.togglePanel(EditorPanel.FrameProfiler)
            state.activatePanelTab(EditorPanel.FrameProfiler)
        },
        CaptureVariant("editor-live-profiler", 1600, 1000) { state ->
            state.renderRealProfilerFrames(90)
            state.saveProfilerBaseline()
            state.renderRealProfilerFrames(30)
            state.togglePanel(EditorPanel.Profiler)
        },
        CaptureVariant("editor-visual-script", 1600, 1000) { state ->
            state.activatePanelTab(EditorPanel.VisualScript)
            state.visualScript.clickNode("branch", additive = false)
        },
        CaptureVariant("editor-visual-palette", 1600, 1000) { state ->
            state.activatePanelTab(EditorPanel.VisualScript)
            state.visualScript.openPalette(
                dev.ma3d.editor.GraphPoint(300f, 200f),
            )
            state.visualScript.setPaletteQuery("branch")
        },
        CaptureVariant("editor-history", 1600, 1000) { state ->
            state.activatePanelTab(EditorPanel.History)
            state.visualScript.addNodeFromPalette(dev.ma3d.editor.VisualNodeKind.BRANCH)
            state.visualScript.undo()
        },
        CaptureVariant("editor-deep-inspector", 1600, 1000) { state ->
            // Player is selected by default; its real components show.
            state.togglePanel(EditorPanel.DeepInspector)
        },
        CaptureVariant("editor-deep-inspector-light", 1600, 1000) { state ->
            val sun =
                state.session.scene.root
                    .findByName("Sun")
            if (sun != null) state.selectNodesUi(listOf(sun))
            state.togglePanel(EditorPanel.DeepInspector)
        },
        CaptureVariant("editor-preferences-d2", 1600, 1000) { state ->
            state.setTheme(dev.ma3d.editor.StudioThemeId.D2_MONO)
            state.togglePanel(EditorPanel.Preferences)
        },
        CaptureVariant("editor-preferences-classic-es", 1600, 1000) { state ->
            state.setTheme(dev.ma3d.editor.StudioThemeId.CLASSIC_DARK)
            state.setLocale(dev.ma3d.editor.StudioLocale.ES)
            state.togglePanel(EditorPanel.Preferences)
        },
        CaptureVariant("editor-command-palette", 1600, 1000) { state ->
            state.openCommandPalette()
            state.setCommandPaletteQuery("layout")
        },
        CaptureVariant("editor-layout-profiling", 1600, 1000) { state ->
            state.renderRealProfilerFrames(45)
            state.applyLayoutPresetById("profiling")
        },
        CaptureVariant("editor-diagnostics-d2", 1600, 1000) { state ->
            // D2 white-on-black is the default; diagnostics read the
            // live demo session (real nodes/components, no seeding).
            state.captureDiagnosticsBaseline()
            state.togglePanel(EditorPanel.Diagnostics)
        },
        CaptureVariant("editor-diagnostics-es", 1600, 1000) { state ->
            state.setLocale(dev.ma3d.editor.StudioLocale.ES)
            state.togglePanel(EditorPanel.Diagnostics)
        },
        CaptureVariant("editor-global-search", 1600, 1000) { state ->
            state.rebuildStudioSearch()
            state.setStudioSearchQuery("crate")
            state.togglePanel(EditorPanel.Search)
        },
        CaptureVariant("editor-global-search-es", 1600, 1000) { state ->
            state.setLocale(dev.ma3d.editor.StudioLocale.ES)
            state.rebuildStudioSearch()
            state.setStudioSearchQuery("guardar")
            state.togglePanel(EditorPanel.Search)
        },
        CaptureVariant("editor-profiler-deep", 1600, 1000) { state ->
            // Real measured viewport frames feed the deep analysis.
            state.renderRealProfilerFrames(90)
            state.togglePanel(EditorPanel.ProfilerDeep)
        },
        CaptureVariant("editor-profiler-deep-empty", 1600, 1000) { state ->
            // Honest empty state: no frames recorded, nothing seeded.
            state.togglePanel(EditorPanel.ProfilerDeep)
        },
        CaptureVariant("editor-asset-insights", 1600, 1000) { state ->
            state.togglePanel(EditorPanel.AssetInsights)
        },
        CaptureVariant("editor-visual-sync", 1600, 1000) { state ->
            state.verifyVisualRoundTrip()
            state.togglePanel(EditorPanel.VisualSync)
        },
        CaptureVariant("editor-command-palette-blocked", 1600, 1000) { state ->
            state.clearSelection()
            state.openCommandPalette()
            state.setCommandPaletteQuery("delete")
        },
        CaptureVariant("editor-build-readiness-d2", 1600, 1000) { state ->
            // D2 white-on-black default; audit reads the live session.
            state.renderRealProfilerFrames(45)
            state.recordBuildReadiness()
            state.togglePanel(EditorPanel.BuildReadiness)
        },
        CaptureVariant("editor-build-readiness-es", 1600, 1000) { state ->
            state.setLocale(dev.ma3d.editor.StudioLocale.ES)
            state.setBuildPlatform(dev.ma3d.editor.BuildPlatform.ANDROID)
            state.togglePanel(EditorPanel.BuildReadiness)
        },
        CaptureVariant("editor-asset-pipeline", 1600, 1000) { state ->
            state.enqueueAllAssets()
            state.cookNextPipelineJob()
            state.cookNextPipelineJob()
            state.togglePanel(EditorPanel.AssetPipeline)
        },
        CaptureVariant("editor-asset-pipeline-es", 1600, 1000) { state ->
            state.setLocale(dev.ma3d.editor.StudioLocale.ES)
            state.enqueueDirtyAssets()
            state.togglePanel(EditorPanel.AssetPipeline)
        },
        CaptureVariant("editor-visual-debugger", 1600, 1000) { state ->
            state.rebuildVisualDebugger()
            val firstStatement =
                state.visualDebugger.replay.trace
                    .firstOrNull { it.kind.isStatement }
                    ?.nodeId
            if (firstStatement != null) {
                state.toggleVisualBreakpoint(firstStatement)
                state.runVisualDebuggerToBreakpoint()
            }
            state.togglePanel(EditorPanel.VisualDebugger)
        },
        CaptureVariant("editor-visual-debugger-es", 1600, 1000) { state ->
            state.setLocale(dev.ma3d.editor.StudioLocale.ES)
            state.rebuildVisualDebugger()
            state.stepVisualDebugger()
            state.stepVisualDebugger()
            state.togglePanel(EditorPanel.VisualDebugger)
        },
        CaptureVariant("editor-profiler-timeline", 1600, 1000) { state ->
            // Real measured viewport frames feed the timeline.
            state.renderRealProfilerFrames(90)
            state.togglePanel(EditorPanel.ProfilerTimeline)
        },
        CaptureVariant("editor-profiler-timeline-empty", 1600, 1000) { state ->
            // Honest empty state: no frames recorded, nothing seeded.
            state.togglePanel(EditorPanel.ProfilerTimeline)
        },
        CaptureVariant("editor-studio-quality-d2", 1600, 1000) { state ->
            state.togglePanel(EditorPanel.StudioQuality)
        },
        CaptureVariant("editor-studio-quality-es", 1600, 1000) { state ->
            state.setLocale(dev.ma3d.editor.StudioLocale.ES)
            state.togglePanel(EditorPanel.StudioQuality)
        },
        CaptureVariant("editor-console-commands", 1600, 1000) { state ->
            state.executeConsoleCommand("select Crate*")
            state.executeConsoleCommand("stats")
            state.executeConsoleCommand("assets ground")
        },
    )

/**
 * Renders [state] at [width]x[height] pixels and writes a PNG to [output],
 * creating parent directories. Returns the written file size in bytes.
 */
public fun captureEditorPng(
    state: EditorGuiState,
    output: Path,
    width: Int = 1600,
    height: Int = 1000,
): Long {
    require(width > 0 && height > 0) { "capture size must be positive, was ${width}x$height" }
    val scene =
        ImageComposeScene(
            width = width,
            height = height,
            density = Density(1f),
        ) {
            EditorApp(state)
        }
    try {
        val image = scene.render()
        val data =
            image.encodeToData(EncodedImageFormat.PNG)
                ?: throw IllegalStateException("Skiko failed to encode the capture as PNG")
        val parent = output.toAbsolutePath().parent
        if (parent != null) {
            Files.createDirectories(parent)
        }
        Files.write(output, data.bytes)
        return data.bytes.size.toLong()
    } finally {
        scene.close()
    }
}

/**
 * Renders every [captureVariants] entry into [directory] as
 * `<variant>.png`, each from a fresh demo state. Returns the written files.
 */
public fun captureAllVariants(directory: Path): List<Path> {
    Files.createDirectories(directory)
    val written = mutableListOf<Path>()
    for (variant in captureVariants) {
        val state = EditorGuiState()
        variant.prepare(state)
        val output = directory.resolve("${variant.name}.png")
        val bytes = captureEditorPng(state, output, variant.width, variant.height)
        println("capture ${variant.name}: ${variant.width}x${variant.height} -> $output ($bytes bytes)")
        written.add(output)
    }
    return written
}

/** Parsed command-line options for the editor entry point. */
public data class EditorArgs(
    public val captureFile: Path? = null,
    public val captureAllDir: Path? = null,
    public val width: Int = 1600,
    public val height: Int = 1000,
    public val sceneFile: Path? = null,
    public val showHelp: Boolean = false,
)

/**
 * Parses editor arguments:
 * - `--capture <file.png>` render one headless capture and exit
 * - `--capture-all <dir>` render every capture variant and exit
 * - `--width <px>` / `--height <px>` capture size
 * - `--scene <file>` open a scene file in the window
 * - `--help` print usage
 * Unknown arguments are rejected so CI typos fail loudly.
 */
public fun parseEditorArgs(args: Array<String>): EditorArgs {
    var captureFile: Path? = null
    var captureAllDir: Path? = null
    var width = 1600
    var height = 1000
    var sceneFile: Path? = null
    var showHelp = false
    var index = 0

    fun nextValue(flag: String): String {
        index++
        require(index < args.size) { "$flag needs a value" }
        return args[index]
    }
    while (index < args.size) {
        when (val arg = args[index]) {
            "--capture" -> captureFile = Path.of(nextValue(arg))
            "--capture-all" -> captureAllDir = Path.of(nextValue(arg))
            "--width" ->
                width = nextValue(arg).toIntOrNull()
                    ?: throw IllegalArgumentException("--width needs an integer")
            "--height" ->
                height = nextValue(arg).toIntOrNull()
                    ?: throw IllegalArgumentException("--height needs an integer")
            "--scene" -> sceneFile = Path.of(nextValue(arg))
            "--help", "-h" -> showHelp = true
            else -> throw IllegalArgumentException("unknown argument '$arg' (try --help)")
        }
        index++
    }
    require(width > 0 && height > 0) { "capture size must be positive" }
    return EditorArgs(captureFile, captureAllDir, width, height, sceneFile, showHelp)
}

/** Usage text for `--help`. */
public fun editorUsage(): String =
    """
    Ma3d Editor (Compose Multiplatform desktop)

    Usage:
      editor-gui [--scene <file.ma3dscene>]
      editor-gui --capture <file.png> [--width <px>] [--height <px>]
      editor-gui --capture-all <directory>
      editor-gui --help

    Without capture flags the editor window opens. Capture modes render the
    UI headlessly with ImageComposeScene (no display needed) and exit.
    """.trimIndent()

/**
 * Renders any composable headlessly and returns its pixels as ARGB ints
 * (row-major, [width]×[height]). Panel capture tests use this to verify
 * real drawing — distinct colours, accent presence, hash stability —
 * instead of only checking that a PNG exists.
 */
public fun captureComposablePixels(
    width: Int,
    height: Int,
    content: @Composable () -> Unit,
): IntArray {
    require(width > 0 && height > 0) { "capture size must be positive" }
    val scene =
        ImageComposeScene(
            width = width,
            height = height,
            density = Density(1f),
        ) {
            EditorTheme { content() }
        }
    try {
        val image = scene.render()
        val bitmap = org.jetbrains.skia.Bitmap()
        bitmap.allocPixels(
            org.jetbrains.skia.ImageInfo
                .makeN32Premul(width, height),
        )
        check(image.readPixels(bitmap, 0, 0)) { "Skiko failed to read capture pixels" }
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                pixels[y * width + x] = bitmap.getColor(x, y)
            }
        }
        return pixels
    } finally {
        scene.close()
    }
}

/** Distinct-colour count of a capture (a blank panel has ~1). */
public fun distinctColors(pixels: IntArray): Int = pixels.toSet().size

/** Fraction of pixels close to [argb] within per-channel [tolerance]. */
public fun colorFraction(
    pixels: IntArray,
    argb: Int,
    tolerance: Int = 24,
): Double {
    if (pixels.isEmpty()) return 0.0

    fun channel(
        color: Int,
        shift: Int,
    ): Int = (color shr shift) and 0xFF
    val matches =
        pixels.count { pixel ->
            kotlin.math.abs(channel(pixel, 16) - channel(argb, 16)) <= tolerance &&
                kotlin.math.abs(channel(pixel, 8) - channel(argb, 8)) <= tolerance &&
                kotlin.math.abs(channel(pixel, 0) - channel(argb, 0)) <= tolerance
        }
    return matches.toDouble() / pixels.size
}

/** Stable content hash of a capture for regression comparison. */
public fun pixelHash(pixels: IntArray): Int {
    var hash = 1
    for (pixel in pixels) hash = hash * 31 + pixel
    return hash
}

package dev.ma3d.editor.gui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import dev.ma3d.editor.AssetViewMode
import dev.ma3d.editor.PaletteKey
import dev.ma3d.editor.PropertyValue
import dev.ma3d.editor.StudioLocale
import dev.ma3d.editor.StudioThemeId
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave-7 Studio GUI: real profiler feed, entity-bound deep inspector,
 * asset-studio panel state, palette keyboard navigation, preferences /
 * layouts / D2 theme, command palette, and pixel tests for the new
 * panels (ImageComposeScene, same harness as wave 6).
 */
public class StudioWave7GuiTest {
    @Test
    public fun profilerStartsEmptyAndRecordsRealViewportFrames() {
        val state = EditorGuiState()
        assertTrue(state.visualScript.liveProfiler.isEmpty)
        assertTrue(state.profiler.scopes().isEmpty())
        assertTrue(state.frameProfiler.scopes().isEmpty())
        val recorded = state.renderRealProfilerFrames(24)
        assertEquals(24, recorded)
        assertEquals(24, state.visualScript.liveProfiler.size)
        val stats = state.visualScript.liveProfiler.stats()
        assertTrue(stats.meanMs > 0.0, "measured render time must be positive")
        assertTrue(
            state.visualScript.liveProfiler
                .scopesByCost()
                .any { it.first == "render" },
        )
        assertNotNull(state.visualScript.profilerRecorder.worstFrame())
        assertTrue(state.exportProfilerJson().contains("\"render\""))
        state.saveProfilerBaseline()
        state.renderRealProfilerFrames(6)
        assertNotNull(state.profilerComparison())
        state.clearProfiler()
        assertTrue(state.visualScript.liveProfiler.isEmpty)
    }

    @Test
    public fun profilerPauseStopsRecording() {
        val state = EditorGuiState()
        state.setProfilerRecording(false)
        state.renderRealProfilerFrames(8)
        assertTrue(state.visualScript.liveProfiler.isEmpty)
        assertTrue(state.visualScript.profilerRecorder.droppedFrames > 0)
        state.setProfilerRecording(true)
        state.renderRealProfilerFrames(4)
        assertEquals(4, state.visualScript.liveProfiler.size)
    }

    @Test
    public fun deepInspectorBindsToSelectedEntityComponents() {
        val state = EditorGuiState()
        val player = state.primarySelection()
        assertNotNull(player)
        assertEquals("Player", player.name)
        val sections = state.entityInspector.sections(state.selection())
        val names = sections.map { it.schema.name }
        assertTrue("MeshRenderer" in names, names.toString())
        assertTrue("Script" in names, names.toString())
        val speed = state.componentStore.property(player, "Script", "speed")
        assertEquals(5.5, (speed as PropertyValue.FloatValue).value, 0.001)
        // Edit through the binding: undoable via the session stack.
        state.entityInspector.setField(
            state.selection(),
            "Script",
            "speed",
            PropertyValue.FloatValue(9.0),
        )
        assertEquals(
            9.0,
            (
                state.componentStore.property(player, "Script", "speed")
                    as PropertyValue.FloatValue
            ).value,
            0.001,
        )
        state.undo()
        assertEquals(
            5.5,
            (
                state.componentStore.property(player, "Script", "speed")
                    as PropertyValue.FloatValue
            ).value,
            0.001,
        )
        // Switching selection rebinds to that entity's components.
        val sun =
            state.session.scene.root
                .findByName("Sun")
        assertNotNull(sun)
        state.selectNodesUi(listOf(sun))
        val sunSections = state.entityInspector.sections(state.selection())
        assertEquals(listOf("Light"), sunSections.map { it.schema.name })
        val intensity = state.componentStore.property(sun, "Light", "intensity")
        assertEquals(2.5, (intensity as PropertyValue.FloatValue).value, 0.001)
        assertTrue(state.entityInspector.rotlangFor(sun).contains("light"))
    }

    @Test
    public fun renameKeepsEntityComponents() {
        val state = EditorGuiState()
        val player = state.primarySelection()
        assertNotNull(player)
        assertTrue(state.componentStore.hasComponent(player, "Script"))
        state.renameSelected("Hero")
        val renamed = state.primarySelection()
        assertNotNull(renamed)
        assertEquals("Hero", renamed.name)
        assertTrue(state.componentStore.hasComponent(renamed, "Script"))
    }

    @Test
    public fun assetsPanelStateUsesAssetStudioSession() {
        val state = EditorGuiState()
        val studio = state.assetStudio
        assertTrue(studio.allAssets().size >= 18)
        studio.setQuery("ground")
        assertTrue(studio.visibleAssets().isNotEmpty())
        assertTrue(
            studio.visibleAssets().all { "ground" in it.path },
        )
        studio.setQuery("")
        studio.select("assets/materials/ground.ma3dmat")
        assertEquals(2, studio.dependenciesOf("assets/materials/ground.ma3dmat").size)
        studio.viewMode = AssetViewMode.LIST
        assertEquals(AssetViewMode.LIST, studio.viewMode)
        val stats = studio.stats()
        assertTrue(stats.dirtyCount > 0)
        assertEquals(0, stats.brokenCount)
        // Console assets command drives the same session.
        state.executeConsoleCommand("assets crate")
        assertEquals("crate", studio.query)
        assertTrue(studio.visibleAssets().isNotEmpty())
    }

    @Test
    public fun nodePaletteKeyboardNavigation() {
        val state = EditorGuiState()
        val visual = state.visualScript
        visual.openPalette(dev.ma3d.editor.GraphPoint(200f, 200f))
        // "branch" is an exact unique title match, so it yields exactly
        // one row and DOWN correctly wraps back to index 0
        // (ListNavigator wrap invariant). Navigation over distinct rows
        // therefore needs a multi-result query: "loop" matches
        // For Loop / While Loop (plus the On Tick "loop" keyword).
        visual.setPaletteQuery("branch")
        assertEquals(1, visual.paletteResults().size)
        assertTrue(visual.handlePaletteKey(PaletteKey.DOWN))
        assertEquals(0, visual.paletteHighlightedIndex())
        visual.setPaletteQuery("loop")
        assertTrue(visual.paletteResults().size >= 2)
        assertEquals(0, visual.paletteHighlightedIndex())
        val nodesBefore = visual.session.graph.nodes.size
        assertTrue(visual.handlePaletteKey(PaletteKey.DOWN))
        assertEquals(1, visual.paletteHighlightedIndex())
        assertTrue(visual.handlePaletteKey(PaletteKey.UP))
        assertEquals(0, visual.paletteHighlightedIndex())
        assertTrue(visual.handlePaletteKey(PaletteKey.END))
        assertEquals(
            visual.paletteResults().lastIndex,
            visual.paletteHighlightedIndex(),
        )
        assertTrue(visual.handlePaletteKey(PaletteKey.HOME))
        assertTrue(visual.handlePaletteKey(PaletteKey.ENTER))
        assertFalse(visual.paletteOpen)
        assertEquals(nodesBefore + 1, visual.session.graph.nodes.size)
        // Escape closes without adding.
        visual.openPalette(dev.ma3d.editor.GraphPoint(200f, 200f))
        assertTrue(visual.handlePaletteKey(PaletteKey.ESCAPE))
        assertFalse(visual.paletteOpen)
        assertEquals(nodesBefore + 1, visual.session.graph.nodes.size)
    }

    @Test
    public fun preferencesThemeLocaleAndLayoutPresets() {
        val state = EditorGuiState()
        assertEquals(StudioThemeId.D2_MONO, state.theme())
        assertEquals(Ma3dD2Palette, paletteFor(state.theme()))
        state.setTheme(StudioThemeId.CLASSIC_DARK)
        assertEquals(Ma3dDarkPalette, paletteFor(state.theme()))
        state.setLocale(StudioLocale.ES)
        assertEquals("Script visual", state.visualScript.text("panel.visualScript"))
        assertEquals(
            null,
            state.applyStudioPreference("profiler.budgetMs", "8.3"),
        )
        assertEquals(8.3, state.visualScript.liveProfiler.budgetMs, 0.001)
        assertNotNull(state.applyStudioPreference("profiler.budgetMs", "999"))
        state.applyLayoutPresetById("level-design")
        assertTrue(state.dock.isVisible(EditorPanel.DeepInspector))
        assertTrue(state.dock.isVisible(EditorPanel.Assets))
        assertEquals("level-design", state.layoutPresetId)
        state.applyLayoutPresetById("compact")
        assertFalse(state.dock.isVisible(EditorPanel.Hierarchy))
        assertTrue(state.dock.isVisible(EditorPanel.Viewport))
        state.executeConsoleCommand("theme d2")
        assertEquals(StudioThemeId.D2_MONO, state.theme())
        state.executeConsoleCommand("locale en")
        assertEquals(StudioLocale.EN, state.locale())
        state.executeConsoleCommand("layout-preset profiling")
        assertEquals("profiling", state.layoutPresetId)
    }

    @Test
    public fun commandPaletteExecutesCommands() {
        val state = EditorGuiState()
        state.openCommandPalette()
        assertTrue(state.commandPalette.isOpen)
        state.setCommandPaletteQuery("layout profiling")
        assertEquals(
            "layout:profiling",
            state.commandPalette.highlighted()?.id,
        )
        val executed = state.confirmCommandPalette()
        assertEquals("layout:profiling", executed)
        assertFalse(state.commandPalette.isOpen)
        assertEquals("profiling", state.layoutPresetId)
        state.openCommandPalette()
        state.setCommandPaletteQuery("theme classic")
        state.confirmCommandPalette()
        assertEquals(StudioThemeId.CLASSIC_DARK, state.theme())
        // Action dispatch through the palette.
        state.openCommandPalette()
        state.setCommandPaletteQuery("toggle preferences")
        val actionId = state.confirmCommandPalette()
        assertNotNull(actionId)
    }

    @Test
    public fun workspaceRoundTripsStudioPreferences() {
        val state = EditorGuiState()
        state.setTheme(StudioThemeId.HIGH_CONTRAST)
        state.setLocale(StudioLocale.ES)
        state.assetStudio.toggleFavourite("assets/models/crate.ma3dmesh")
        state.applyLayoutPresetById("animation")
        val workspace = state.currentWorkspace()
        val restored = EditorGuiState()
        restored.applyWorkspace(workspace)
        assertEquals(StudioThemeId.HIGH_CONTRAST, restored.theme())
        assertEquals(StudioLocale.ES, restored.locale())
        assertTrue(
            restored.assetStudio.isFavourite("assets/models/crate.ma3dmesh"),
        )
        assertEquals("animation", restored.layoutPresetId)
    }

    @Test
    public fun newPanelsAndCaptureVariantsExist() {
        assertNotNull(EditorPanel.byId("preferences"))
        val names = captureVariants.map { it.name }
        for (expected in listOf(
            "editor-assets-grid",
            "editor-live-profiler",
            "editor-deep-inspector-light",
            "editor-preferences-d2",
            "editor-preferences-classic-es",
            "editor-command-palette",
            "editor-layout-profiling",
        )) {
            assertTrue(expected in names, expected)
        }
        val state = EditorGuiState()
        state.togglePanel(EditorPanel.Preferences)
        assertTrue(state.dock.isVisible(EditorPanel.Preferences))
        state.dispatch(EditorAction.OpenCommandPalette)
        assertTrue(state.commandPalette.isOpen)
        state.closeCommandPalette()
        state.dispatch(EditorAction.ToggleDeepInspector)
        assertTrue(state.dock.isVisible(EditorPanel.DeepInspector))
    }

    private fun captureOrSkip(
        width: Int,
        height: Int,
        content: @androidx.compose.runtime.Composable () -> Unit,
    ): IntArray? =
        try {
            captureComposablePixels(width, height, content)
        } catch (e: UnsatisfiedLinkError) {
            assumeTrue(false, "Skiko native unavailable: ${e.message}")
            null
        } catch (e: NoClassDefFoundError) {
            assumeTrue(false, "Skiko classes unavailable: ${e.message}")
            null
        } catch (e: ExceptionInInitializerError) {
            assumeTrue(false, "Skiko failed to initialise: ${e.message}")
            null
        }

    @Test
    public fun preferencesPanelRendersD2Pixels() {
        val state = EditorGuiState()
        assertEquals(StudioThemeId.D2_MONO, state.theme())
        val pixels =
            captureOrSkip(760, 900) {
                EditorTheme(theme = state.theme()) {
                    PreferencesPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertTrue(distinctColors(pixels) > 30, "preferences panel looks blank")
        // D2 identity: a large share of near-black pixels, white text.
        val blackFraction = colorFraction(pixels, 0xFF000000.toInt(), tolerance = 24)
        assertTrue(blackFraction > 0.35, "D2 black ground missing: $blackFraction")
        val whiteFraction = colorFraction(pixels, 0xFFFFFFFF.toInt(), tolerance = 24)
        assertTrue(whiteFraction > 0.001, "D2 white missing: $whiteFraction")
    }

    @Test
    public fun assetStudioPanelRendersGridPixels() {
        val state = EditorGuiState()
        state.assetStudio.select("assets/materials/ground.ma3dmat")
        val pixels =
            captureOrSkip(900, 800) {
                EditorTheme(theme = state.theme()) {
                    AssetStudioPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertTrue(distinctColors(pixels) > 60, "assets grid looks blank")
        // Thumbnail placeholder colours make the grid polychrome.
        val again =
            captureOrSkip(900, 800) {
                EditorTheme(theme = state.theme()) {
                    AssetStudioPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertEquals(pixelHash(pixels), pixelHash(again))
    }

    @Test
    public fun deepInspectorRendersEntityPixels() {
        val state = EditorGuiState()
        val pixels =
            captureOrSkip(760, 1000) {
                EditorTheme(theme = state.theme()) {
                    DeepInspectorPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertTrue(distinctColors(pixels) > 60, "deep inspector looks blank")
        // Sunset tint gradient of the player's MeshRenderer is drawn.
        assertTrue(
            colorFraction(pixels, 0xFFD9594D.toInt(), tolerance = 48) > 0.0003,
            "gradient colours missing",
        )
    }

    @Test
    public fun liveProfilerRendersRealFramePixels() {
        val state = EditorGuiState()
        assertEquals(60, state.renderRealProfilerFrames(60))
        assertEquals(60, state.visualScript.liveProfiler.size)
        val pixels =
            captureOrSkip(1000, 760) {
                EditorTheme(theme = state.theme()) {
                    LiveProfilerPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertTrue(distinctColors(pixels) > 40, "profiler looks blank")
        // Frame bars are drawn from real measured samples. Their colour
        // encodes the budget verdict (D2 success/warning/error), which
        // depends on how fast this machine renders: the seeded window
        // this replaced was under budget and green, but real software
        // frames can legitimately be over budget and draw warning/error
        // bars instead. The invariant is bar area in verdict colours,
        // at the same threshold the green-only check used.
        val barFraction =
            colorFraction(pixels, 0xFF9BE29B.toInt(), tolerance = 32) +
                colorFraction(pixels, 0xFFFFD479.toInt(), tolerance = 32) +
                colorFraction(pixels, 0xFFFF8A80.toInt(), tolerance = 32)
        assertTrue(
            barFraction > 0.0005,
            "frame bars missing: fraction=$barFraction " +
                state.visualScript.liveProfiler.summaryLine(),
        )
    }

    @Test
    public fun commandPaletteRendersPixels() {
        val state = EditorGuiState()
        state.openCommandPalette()
        state.setCommandPaletteQuery("layout")
        val pixels =
            captureOrSkip(1100, 800) {
                EditorTheme(theme = state.theme()) {
                    CommandPaletteOverlay(state)
                }
            } ?: return
        assertTrue(distinctColors(pixels) > 30, "command palette looks blank")
    }
}

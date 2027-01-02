package dev.ma3d.editor.gui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import dev.ma3d.editor.SearchKind
import dev.ma3d.editor.StudioLocale
import dev.ma3d.editor.StudioThemeId
import dev.ma3d.editor.VisualSyncState
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave-8 Studio GUI: diagnostics/search/profiler+/asset-insights/
 * visual-sync panels over live session data, catalogue commands with
 * availability reasons, D2 default theme, EN/ES parity in the chrome,
 * and ImageComposeScene pixel checks for every new panel.
 */
@Suppress("TooManyFunctions") // one test class per wave, grouped by panel
public class StudioWave8GuiTest {
    @Test
    public fun diagnosticsReflectLiveSession() {
        val state = EditorGuiState()
        val before = state.diagnosticsSnapshot()
        assertTrue(before.nodeCount > 5, "demo scene nodes measured, not seeded counts")
        assertTrue(before.totalComponents > 0, "seeded entity components are real store data")
        state.captureDiagnosticsBaseline()
        assertNotNull(state.diagnosticsBaseline)
        val added = state.addNode("Wave8Probe")
        assertNotNull(added)
        val diff = state.diagnosticsDiff()
        assertNotNull(diff)
        assertTrue(diff.addedPaths.any { it.endsWith("Wave8Probe") })
        assertTrue(state.diagnosticsReport().contains("Session diagnostics"))
        state.setLocale(StudioLocale.ES)
        assertTrue(state.diagnosticsReport().contains("Diagnóstico de sesión"))
    }

    @Test
    public fun globalSearchActivatesRealTargets() {
        val state = EditorGuiState()
        state.rebuildStudioSearch()
        assertTrue(state.studioSearch.index.size > 20)
        state.setStudioSearchQuery("crate")
        val hits = state.studioSearch.hits()
        assertTrue(hits.any { it.kind == SearchKind.NODE })
        assertTrue(hits.any { it.kind == SearchKind.ASSET })
        val nodeHit = hits.first { it.kind == SearchKind.NODE }
        assertTrue(state.activateSearchHit(nodeHit))
        assertEquals(nodeHit.title, state.primarySelection()?.name)
        // Spanish command search through the same index.
        state.setLocale(StudioLocale.ES)
        state.rebuildStudioSearch()
        state.setStudioSearchQuery("guardar")
        assertTrue(
            state.studioSearch.hits().any { it.document.targetId == "studio:saveScene" },
        )
        // Kind filter composes with the query.
        state.setStudioSearchKind(SearchKind.ASSET)
        state.setStudioSearchQuery("crate")
        assertTrue(state.studioSearch.hits().all { it.kind == SearchKind.ASSET })
    }

    @Test
    public fun profilerDeepEmptyThenRealFrames() {
        val state = EditorGuiState()
        val empty = state.profilerDeepReport()
        assertFalse(empty.hasData)
        assertTrue(state.profilerDeepReportText().contains("No frames recorded"))
        assertEquals(60, state.renderRealProfilerFrames(60))
        val report = state.profilerDeepReport()
        assertTrue(report.hasData)
        assertEquals(60, report.frameCount)
        assertTrue(report.stats.meanMs > 0.0)
        assertTrue(report.scopes.any { it.scope == "render" })
        assertTrue(report.histogram.isNotEmpty())
        assertTrue(state.profilerDeepReportText().contains("Profiler deep report"))
    }

    @Test
    public fun assetInsightsReflectAssetStudio() {
        val state = EditorGuiState()
        val report = state.assetInsightsReport()
        assertEquals(state.assetStudio.allAssets().size, report.totalAssets)
        assertTrue(report.totalBytes > 0)
        assertTrue(report.byKind.isNotEmpty())
        assertTrue(state.assetInsightsReportText().contains("Asset insights"))
        state.setLocale(StudioLocale.ES)
        assertTrue(state.assetInsightsReportText().contains("Recursos en detalle"))
    }

    @Test
    public fun visualSyncRoundTripAndConflict() {
        val state = EditorGuiState()
        val result = state.verifyVisualRoundTrip()
        assertTrue(result.isExact, "demo graph round trip: ${result.error}")
        assertTrue(state.visualMetrics().nodeCount > 0)
        assertTrue(state.syncVisualFromGraph())
        assertEquals(VisualSyncState.IN_SYNC, state.visualSync.state)
        // Edit the Rotlang side with a literal tweak, sync back.
        val edited = state.visualSync.text.replaceFirst("onStart", "onBegin")
        state.editVisualText(edited)
        assertEquals(VisualSyncState.TEXT_DIRTY, state.visualSync.state)
        assertTrue(state.syncVisualFromText())
        assertEquals(VisualSyncState.IN_SYNC, state.visualSync.state)
        // Invalid text is reported, graph untouched.
        val nodesBefore = state.visualScript.session.graph.nodes.size
        state.editVisualText("not rotlang at all")
        assertFalse(state.syncVisualFromText())
        assertEquals(VisualSyncState.TEXT_INVALID, state.visualSync.state)
        assertEquals(nodesBefore, state.visualScript.session.graph.nodes.size)
    }

    @Test
    public fun catalogCommandsRespectAvailability() {
        val state = EditorGuiState()
        state.clearSelection()
        // Blocked: explains itself, does not run.
        assertFalse(state.executeCatalogCommand("studio:deleteSelection"))
        assertTrue(state.statusMessage.contains("Select"))
        // Panel commands show their panel exactly once.
        assertTrue(state.executeCatalogCommand("studio:diagnostics"))
        assertTrue(state.dock.isVisible(EditorPanel.Diagnostics))
        assertTrue(state.executeCatalogCommand("studio:diagnostics"))
        assertTrue(state.dock.isVisible(EditorPanel.Diagnostics))
        // Usage is recorded for frecency.
        assertEquals(
            2,
            state.commandCatalog.usage
                .usageOf("studio:diagnostics")
                ?.count,
        )
        // Palette rows include catalogue commands with availability.
        state.openCommandPalette()
        state.setCommandPaletteQuery("diagnostics")
        assertTrue(
            state.commandPalette.results().any { it.id == "studio:diagnostics" },
        )
        state.closeCommandPalette()
        // Spanish palette search finds the same command.
        state.setLocale(StudioLocale.ES)
        state.openCommandPalette()
        state.setCommandPaletteQuery("diagnostico")
        assertTrue(
            state.commandPalette.results().any { it.id == "studio:diagnostics" },
        )
        state.closeCommandPalette()
    }

    @Test
    public fun wave8PanelsToggleAndCaptureVariantsExist() {
        for (id in listOf("diagnostics", "search", "profilerDeep", "assetInsights", "visualSync")) {
            assertNotNull(EditorPanel.byId(id), id)
        }
        val names = captureVariants.map { it.name }
        for (expected in listOf(
            "editor-diagnostics-d2",
            "editor-diagnostics-es",
            "editor-global-search",
            "editor-global-search-es",
            "editor-profiler-deep",
            "editor-profiler-deep-empty",
            "editor-asset-insights",
            "editor-visual-sync",
            "editor-command-palette-blocked",
        )) {
            assertTrue(expected in names, expected)
        }
        val state = EditorGuiState()
        // D2 white-on-black remains the default theme.
        assertEquals(StudioThemeId.D2_MONO, state.theme())
        assertEquals(Ma3dD2Palette, paletteFor(state.theme()))
        state.dispatch(EditorAction.ToggleDiagnostics)
        assertTrue(state.dock.isVisible(EditorPanel.Diagnostics))
        state.dispatch(EditorAction.ToggleSearch)
        assertTrue(state.dock.isVisible(EditorPanel.Search))
        state.dispatch(EditorAction.ToggleProfilerDeep)
        assertTrue(state.dock.isVisible(EditorPanel.ProfilerDeep))
        state.dispatch(EditorAction.ToggleAssetInsights)
        assertTrue(state.dock.isVisible(EditorPanel.AssetInsights))
        state.dispatch(EditorAction.ToggleVisualSync)
        assertTrue(state.dock.isVisible(EditorPanel.VisualSync))
    }

    @Test
    public fun workspaceRoundTripsUsageAndSearchHistory() {
        val state = EditorGuiState()
        state.executeCatalogCommand("studio:diagnostics")
        state.commandCatalog.usage.togglePin("studio:play")
        state.rebuildStudioSearch()
        state.setStudioSearchQuery("crate")
        val hit = state.studioSearch.hits().first()
        state.activateSearchHit(hit)
        val restored = EditorGuiState()
        restored.applyWorkspace(state.currentWorkspace())
        assertTrue(restored.commandCatalog.usage.isPinned("studio:play"))
        assertEquals(
            1,
            restored.commandCatalog.usage
                .usageOf("studio:diagnostics")
                ?.count,
        )
        assertTrue(
            restored.studioSearch.history
                .recentQueries()
                .contains("crate"),
        )
    }

    @Test
    public fun layoutPresetsShowWave8Panels() {
        val state = EditorGuiState()
        state.applyLayoutPresetById("profiling")
        assertTrue(state.dock.isVisible(EditorPanel.ProfilerDeep))
        state.applyLayoutPresetById("level-design")
        assertTrue(state.dock.isVisible(EditorPanel.Diagnostics))
        assertTrue(state.dock.isVisible(EditorPanel.AssetInsights))
        state.applyLayoutPresetById("visual-script")
        assertTrue(state.dock.isVisible(EditorPanel.VisualSync))
    }

    @Test
    public fun studioReportBundleFromLiveState() {
        val state = EditorGuiState()
        val bundle = state.studioReportBundle()
        assertTrue(bundle.overallHealth in 1..100)
        assertEquals(4, bundle.surfaces.size)
        assertTrue(state.studioReportText().contains("Studio report"))
        state.setLocale(StudioLocale.ES)
        assertTrue(state.studioReportText().contains("Reporte de Studio"))
        state.renderRealProfilerFrames(30)
        val withFrames = state.studioReportBundle()
        assertEquals(30, withFrames.profilerFrames)
        assertNotNull(
            withFrames.surfaces.first { it.surfaceKey == "panel.profilerDeep" }.healthScore,
        )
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

    private fun assertD2Panel(
        label: String,
        pixels: IntArray,
    ) {
        assertTrue(distinctColors(pixels) > 25, "$label panel looks blank")
        val blackFraction = colorFraction(pixels, 0xFF000000.toInt(), tolerance = 24)
        assertTrue(blackFraction > 0.3, "$label D2 black ground missing: $blackFraction")
        val whiteFraction = colorFraction(pixels, 0xFFFFFFFF.toInt(), tolerance = 24)
        // Text antialiasing leaves few pure-white pixels on text-only panels.
        assertTrue(whiteFraction > 0.0001, "$label D2 white missing: $whiteFraction")
    }

    @Test
    public fun diagnosticsPanelRendersD2Pixels() {
        val state = EditorGuiState()
        state.captureDiagnosticsBaseline()
        val pixels =
            captureOrSkip(820, 1000) {
                EditorTheme(theme = state.theme()) {
                    DiagnosticsPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("diagnostics", pixels)
    }

    @Test
    public fun globalSearchPanelRendersPixels() {
        val state = EditorGuiState()
        state.rebuildStudioSearch()
        state.setStudioSearchQuery("crate")
        val pixels =
            captureOrSkip(900, 900) {
                EditorTheme(theme = state.theme()) {
                    GlobalSearchPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("search", pixels)
    }

    @Test
    public fun profilerDeepPanelRendersRealFramePixels() {
        val state = EditorGuiState()
        assertEquals(60, state.renderRealProfilerFrames(60))
        val pixels =
            captureOrSkip(900, 1000) {
                EditorTheme(theme = state.theme()) {
                    ProfilerDeepPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("profiler+", pixels)
        // Histogram bars draw in accent (white in D2) or warning.
        val barFraction =
            colorFraction(pixels, 0xFFFFFFFF.toInt(), tolerance = 24) +
                colorFraction(pixels, 0xFFFFD479.toInt(), tolerance = 32)
        assertTrue(barFraction > 0.001, "histogram bars missing: $barFraction")
    }

    @Test
    public fun profilerDeepEmptyPanelRendersPixels() {
        val state = EditorGuiState()
        assertFalse(state.profilerDeepReport().hasData)
        val pixels =
            captureOrSkip(820, 700) {
                EditorTheme(theme = state.theme()) {
                    ProfilerDeepPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertTrue(distinctColors(pixels) > 15, "empty profiler panel looks blank")
    }

    @Test
    public fun assetInsightsPanelRendersPixels() {
        val state = EditorGuiState()
        val pixels =
            captureOrSkip(900, 1000) {
                EditorTheme(theme = state.theme()) {
                    AssetInsightsPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("asset insights", pixels)
    }

    @Test
    public fun visualSyncPanelRendersPixels() {
        val state = EditorGuiState()
        state.verifyVisualRoundTrip()
        val pixels =
            captureOrSkip(900, 1000) {
                EditorTheme(theme = state.theme()) {
                    VisualSyncPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("visual sync", pixels)
    }

    @Test
    public fun spanishPanelsRenderPixels() {
        val state = EditorGuiState()
        state.setLocale(StudioLocale.ES)
        state.rebuildStudioSearch()
        state.setStudioSearchQuery("guardar")
        val pixels =
            captureOrSkip(900, 900) {
                EditorTheme(theme = state.theme()) {
                    GlobalSearchPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("search ES", pixels)
    }
}

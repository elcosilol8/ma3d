package dev.ma3d.editor.gui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import dev.ma3d.editor.BuildPlatform
import dev.ma3d.editor.BuildVerdict
import dev.ma3d.editor.PipelineJobState
import dev.ma3d.editor.StudioLocale
import dev.ma3d.editor.StudioThemeId
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave-9 Studio GUI: build readiness, asset pipeline, visual
 * debugger, profiler timeline and studio quality panels over live
 * session data, D2 white-on-black default, EN/ES labels, and
 * ImageComposeScene pixel checks for every new panel.
 */
@Suppress("TooManyFunctions") // one test class per wave, grouped by panel
public class StudioWave9GuiTest {
    @Test
    public fun buildReadinessReflectsLiveSessionAndPlatforms() {
        val state = EditorGuiState()
        val report = state.buildReadinessReport()
        assertTrue(report.nodeCount > 5, "demo scene nodes measured")
        assertTrue(report.assetCount > 0, "demo assets measured")
        assertTrue(report.cookedBytes > 0)
        // No profiler frames yet: honestly unverified.
        assertTrue(report.checks.any { it.code == "profiler.empty" })
        assertEquals(45, state.renderRealProfilerFrames(45))
        val withFrames = state.buildReadinessReport()
        assertEquals(45, withFrames.profilerFrameCount)
        assertNotNull(withFrames.profilerP95Ms)
        state.setBuildPlatform(BuildPlatform.ANDROID)
        assertEquals(BuildPlatform.ANDROID, state.buildReadinessReport().platform)
        val recorded = state.recordBuildReadiness()
        assertEquals(recorded, state.buildHistory.latest())
        assertTrue(state.buildReadinessReportText().contains("Build readiness"))
        state.setLocale(StudioLocale.ES)
        assertTrue(state.buildReadinessReportText().contains("Preparación de build"))
        assertTrue(report.verdict != BuildVerdict.BLOCKED || report.blockers.isNotEmpty())
    }

    @Test
    public fun assetPipelineCooksRealAssetsAndClearsDirty() {
        val state = EditorGuiState()
        val dirtyBefore = state.assetStudio.allAssets().count { it.isDirty }
        val added = state.enqueueAllAssets()
        assertTrue(added > 0)
        assertEquals(added, state.pipelineQueue.size)
        val cooked = state.cookAllPipelineJobs()
        assertTrue(cooked > 0, "at least one real asset cooked")
        val progress = state.pipelineQueue.progress()
        assertEquals(cooked, progress.doneJobs)
        assertTrue(
            state.pipelineQueue.jobs().any { it.state == PipelineJobState.DONE },
        )
        // Cooking stores fingerprints: dirty count cannot grow.
        val dirtyAfter = state.assetStudio.allAssets().count { it.isDirty }
        assertTrue(dirtyAfter <= dirtyBefore)
        assertTrue(state.clearFinishedPipelineJobs() >= cooked)
        // Pause/cancel controls are wired to the same queue.
        state.enqueueAllAssets()
        state.setPipelinePaused(true)
        assertTrue(state.pipelineQueue.readyJobs().isEmpty())
        state.setPipelinePaused(false)
        assertTrue(state.cancelPendingPipelineJobs() >= 0)
        assertEquals(0, state.retryFailedPipelineJobs())
    }

    @Test
    public fun visualDebuggerStepsLiveGraph() {
        val state = EditorGuiState()
        state.rebuildVisualDebugger()
        val replay = state.visualDebugger.replay
        assertTrue(replay.stepCount > 0, "demo graph replay has steps")
        assertTrue(state.stepVisualDebugger())
        assertNotNull(state.visualDebugger.current)
        assertTrue(state.stepBackVisualDebugger())
        val firstStatement =
            replay.trace.firstOrNull { it.kind.isStatement }?.nodeId
        assertNotNull(firstStatement)
        assertTrue(state.toggleVisualBreakpoint(firstStatement))
        assertEquals(firstStatement, state.runVisualDebuggerToBreakpoint())
        assertTrue(state.visualDebugger.hitCount(firstStatement) >= 1)
        state.resetVisualDebugger()
        assertEquals(-1, state.visualDebugger.cursor)
        state.setLocale(StudioLocale.ES)
        assertTrue(state.visualDebugger.status(state.locale()).contains("Replay"))
    }

    @Test
    public fun profilerTimelineEmptyThenRealFrames() {
        val state = EditorGuiState()
        val empty = state.profilerTimelineReport()
        assertFalse(empty.hasData)
        assertTrue(state.profilerTimelineText().contains("No frames yet"))
        assertEquals(60, state.renderRealProfilerFrames(60))
        val report = state.profilerTimelineReport()
        assertTrue(report.hasData)
        assertEquals(60, report.frameCount)
        assertTrue(report.stats.meanMs > 0.0)
        assertTrue(report.scopeShares.isNotEmpty())
        assertTrue(report.buckets(30).isNotEmpty())
        assertTrue(report.csv().lines().size > 60)
        state.setLocale(StudioLocale.ES)
        assertTrue(state.profilerTimelineText().contains("Línea de tiempo"))
    }

    @Test
    public fun studioQualityAuditsD2AndI18n() {
        val state = EditorGuiState()
        assertEquals(StudioThemeId.D2_MONO, state.theme())
        val report = state.studioQualityReport()
        assertTrue(report.activeTheme.isD2Identity)
        assertTrue(report.i18n.missingInEs.isEmpty())
        assertTrue(report.i18n.placeholderIssues.isEmpty())
        assertTrue(report.focus.traps.isEmpty())
        assertTrue(report.score in 0..100)
        assertTrue(state.studioQualityText().contains("Studio quality"))
        state.setLocale(StudioLocale.ES)
        assertTrue(state.studioQualityText().contains("Calidad de Studio"))
    }

    @Test
    public fun wave9PanelsDockAndCaptureVariantsExist() {
        val state = EditorGuiState()
        for (panel in listOf(
            EditorPanel.BuildReadiness,
            EditorPanel.AssetPipeline,
            EditorPanel.VisualDebugger,
            EditorPanel.ProfilerTimeline,
            EditorPanel.StudioQuality,
        )) {
            assertEquals(panel, EditorPanel.byId(panel.id))
            state.togglePanel(panel)
            assertTrue(state.dock.isVisible(panel), "${panel.id} should dock")
            state.togglePanel(panel)
        }
        val names = captureVariants.map { it.name }.toSet()
        for (expected in listOf(
            "editor-build-readiness-d2",
            "editor-build-readiness-es",
            "editor-asset-pipeline",
            "editor-visual-debugger",
            "editor-profiler-timeline",
            "editor-profiler-timeline-empty",
            "editor-studio-quality-d2",
            "editor-studio-quality-es",
        )) {
            assertTrue(expected in names, "capture variant $expected missing")
        }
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
        assertTrue(whiteFraction > 0.0001, "$label D2 white missing: $whiteFraction")
    }

    @Test
    public fun buildReadinessPanelRendersD2Pixels() {
        val state = EditorGuiState()
        state.renderRealProfilerFrames(30)
        state.recordBuildReadiness()
        val pixels =
            captureOrSkip(900, 1100) {
                EditorTheme(theme = state.theme()) {
                    BuildReadinessPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("build readiness", pixels)
    }

    @Test
    public fun assetPipelinePanelRendersPixels() {
        val state = EditorGuiState()
        state.enqueueAllAssets()
        state.cookNextPipelineJob()
        val pixels =
            captureOrSkip(900, 1100) {
                EditorTheme(theme = state.theme()) {
                    AssetPipelinePanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("asset pipeline", pixels)
    }

    @Test
    public fun visualDebuggerPanelRendersPixels() {
        val state = EditorGuiState()
        state.rebuildVisualDebugger()
        state.stepVisualDebugger()
        state.stepVisualDebugger()
        val pixels =
            captureOrSkip(900, 1100) {
                EditorTheme(theme = state.theme()) {
                    VisualDebuggerPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("visual debugger", pixels)
    }

    @Test
    public fun profilerTimelinePanelRendersRealFramePixels() {
        val state = EditorGuiState()
        assertEquals(60, state.renderRealProfilerFrames(60))
        val pixels =
            captureOrSkip(900, 1100) {
                EditorTheme(theme = state.theme()) {
                    ProfilerTimelinePanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("profiler timeline", pixels)
        // Frame bars draw in accent (white in D2) or error red.
        val barFraction =
            colorFraction(pixels, 0xFFFFFFFF.toInt(), tolerance = 24) +
                colorFraction(pixels, 0xFFFF8A80.toInt(), tolerance = 32)
        assertTrue(barFraction > 0.001, "timeline bars missing: $barFraction")
    }

    @Test
    public fun profilerTimelineEmptyPanelRendersPixels() {
        val state = EditorGuiState()
        assertFalse(state.profilerTimelineReport().hasData)
        val pixels =
            captureOrSkip(820, 700) {
                EditorTheme(theme = state.theme()) {
                    ProfilerTimelinePanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertTrue(distinctColors(pixels) > 15, "empty timeline panel looks blank")
    }

    @Test
    public fun studioQualityPanelRendersPixels() {
        val state = EditorGuiState()
        val pixels =
            captureOrSkip(900, 1100) {
                EditorTheme(theme = state.theme()) {
                    StudioQualityPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("studio quality", pixels)
    }

    @Test
    public fun spanishWave9PanelsRenderPixels() {
        val state = EditorGuiState()
        state.setLocale(StudioLocale.ES)
        state.enqueueDirtyAssets()
        val pixels =
            captureOrSkip(900, 1000) {
                EditorTheme(theme = state.theme()) {
                    AssetPipelinePanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("asset pipeline ES", pixels)
        val qualityPixels =
            captureOrSkip(900, 1000) {
                EditorTheme(theme = state.theme()) {
                    StudioQualityPanel(state, Modifier.fillMaxSize(), showHeader = false)
                }
            } ?: return
        assertD2Panel("studio quality ES", qualityPixels)
    }
}

package dev.ma3d.editor.gui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import dev.ma3d.editor.GraphPoint
import dev.ma3d.editor.GraphRect
import dev.ma3d.editor.PortType
import dev.ma3d.editor.VisualNodeGeometry
import dev.ma3d.editor.VisualNodeKind
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class VisualScriptGuiTest {
    @Test
    public fun demoGraphPreviewAndIssuesAreLive() {
        val visual = VisualScriptGuiState()
        assertTrue(
            visual.session.graph.nodes
                .isNotEmpty(),
        )
        assertEquals(0, visual.errorCount(), "issues: ${visual.issues()}")
        val preview = visual.rotlangPreview()
        assertTrue(preview.contains("fun onStart()"), preview)
        assertTrue(preview.contains("openDoor()"), preview)
        // Editing a param regenerates the preview from the same graph.
        visual.setParam("lockedText", "value", "Nope, locked")
        assertTrue(visual.rotlangPreview().contains("Nope, locked"))
        assertTrue(visual.session.canUndo)
        visual.undo()
        assertTrue(visual.rotlangPreview().contains("The door is locked"))
    }

    @Test
    public fun paletteSearchAddAndPortFilter() {
        val visual = VisualScriptGuiState()
        visual.openPalette(GraphPoint(100f, 100f))
        assertTrue(visual.paletteOpen)
        visual.setPaletteQuery("branch")
        assertEquals(VisualNodeKind.BRANCH, visual.paletteResults().first().kind)
        val before = visual.session.graph.nodes.size
        val id = visual.addNodeFromPalette(VisualNodeKind.BRANCH)
        assertEquals(before + 1, visual.session.graph.nodes.size)
        assertFalse(visual.paletteOpen)
        assertEquals(setOf(id), visual.session.selection)
        assertEquals(VisualNodeKind.BRANCH, visual.usage.recent().first())

        visual.openPalette(GraphPoint(0f, 0f), portFilter = PortType.BOOL)
        val kinds = visual.paletteResults().map { it.kind }
        assertTrue(VisualNodeKind.BRANCH in kinds)
        assertFalse(VisualNodeKind.ADD in kinds)
        visual.closePalette()
        assertNull(visual.palettePortFilter)
    }

    @Test
    public fun wireDragConnectsAndRefusesWithMessage() {
        val visual = VisualScriptGuiState()
        // lockedText (STRING) into branch.cond (BOOL) must refuse.
        val branch = visual.session.graph.node("branch")!!
        val condAnchor =
            VisualNodeGeometry.portAnchor(
                visual.session.graph,
                "branch",
                "cond",
                isInput = true,
            )!!
        visual.beginWireDrag("lockedText", "value", isInput = false, cursor = condAnchor)
        val target = VisualNodeGeometry.portAt(visual.session.graph, condAnchor)
        assertNotNull(target)
        val message = visual.endWireDrag(target)
        assertTrue(message.contains("cannot feed"), message)
        assertNull(visual.wireDrag)

        // trueLit (BOOL) into branch.cond replaces the feed and connects.
        visual.beginWireDrag("trueLit", "value", isInput = false, cursor = condAnchor)
        val ok = visual.endWireDrag(VisualNodeGeometry.portAt(visual.session.graph, condAnchor))
        assertTrue(ok.contains("Connected"), ok)
        assertEquals(
            "trueLit",
            visual.session.graph
                .linkInto("branch", "cond")
                ?.fromNode,
        )
        assertEquals(branch.id, "branch")

        // Dropping on empty canvas opens the compatible-node palette.
        visual.beginWireDrag("branch", "then", isInput = false, cursor = GraphPoint(2000f, 2000f))
        visual.endWireDrag(null)
        assertTrue(visual.paletteOpen)
        assertEquals(PortType.EXEC, visual.palettePortFilter)
    }

    @Test
    public fun selectionMarqueeCameraAndHistoryJump() {
        val visual = VisualScriptGuiState()
        visual.clickNode("branch", additive = false)
        assertEquals(setOf("branch"), visual.session.selection)
        visual.clickNode("openDoor", additive = true)
        assertEquals(2, visual.session.selection.size)
        visual.clickNode(null, additive = false)
        assertTrue(visual.session.selection.isEmpty())
        visual.marqueeSelect(GraphRect(-100f, -100f, 2000f, 1000f), additive = false)
        assertEquals(visual.session.graph.nodes.size, visual.session.selection.size)
        val zoomBefore = visual.camera.zoom
        visual.zoomAt(1.5f, GraphPoint(600f, 350f), 1200f, 700f)
        assertTrue(visual.camera.zoom > zoomBefore)
        visual.frameAll(1200f, 700f)
        visual.focusNode("branch")
        assertEquals(setOf("branch"), visual.session.selection)
        visual.addNodeFromPalette(VisualNodeKind.PRINT)
        visual.duplicateSelection()
        val labels = visual.session.historyLabels()
        assertTrue(labels.size >= 2)
        visual.jumpHistory(-1)
        assertTrue(visual.session.canRedo)
        visual.jumpHistory(1)
        assertFalse(visual.session.canRedo)
    }

    @Test
    public fun templatesPlayAndInspectorState() {
        val visual = VisualScriptGuiState()
        visual.loadTemplate("score-loop")
        assertEquals("Pickups", visual.session.graph.name)
        assertTrue(visual.rotlangPreview().contains("spawnPickup"))
        visual.loadTemplate("does-not-exist")
        assertEquals("Pickups", visual.session.graph.name)
        visual.togglePlay()
        assertTrue(visual.playSession.isPlaying)
        visual.togglePlay()
        assertTrue(visual.playSession.isPaused)
        val frameBefore = visual.playSession.frame
        visual.stepFrame()
        assertEquals(frameBefore + 1, visual.playSession.frame)
        visual.stopPlay()
        assertEquals(0, visual.playSession.frame)
        visual.setInspectorRoughness(2f)
        assertEquals(1f, visual.inspectorRoughness)
        visual.setLocale(dev.ma3d.editor.StudioLocale.ES)
        assertEquals("Script visual", visual.text("panel.visualScript"))
    }

    @Test
    public fun rotlangTextRoundTripsThroughState() {
        val visual = VisualScriptGuiState()
        val edited = visual.rotlangPreview().replace("The door is locked", "Cerrado")
        assertNull(visual.applyRotlangText(edited))
        assertEquals(
            "Cerrado",
            visual.session.graph
                .node("lockedText")!!
                .params["value"],
        )
        val error = visual.applyRotlangText("this is not rotlang at all {{{")
        assertNotNull(error)
    }

    @Test
    public fun newPanelsAreInDockCatalog() {
        assertNotNull(EditorPanel.byId("visualScript"))
        assertNotNull(EditorPanel.byId("history"))
        assertNotNull(EditorPanel.byId("deepInspector"))
        val state = EditorGuiState()
        state.activatePanelTab(EditorPanel.VisualScript)
        assertEquals(
            EditorPanel.VisualScript.id,
            state.dock.activePanelFor(EditorPanel.VisualScript.id),
        )
        val variantNames = captureVariants.map { it.name }
        assertTrue("editor-visual-script" in variantNames)
        assertTrue("editor-visual-palette" in variantNames)
        assertTrue("editor-history" in variantNames)
        assertTrue("editor-deep-inspector" in variantNames)
    }

    @Test
    public fun highlightRotlangColoursTokens() {
        val highlighted =
            highlightRotlang(
                "fun onStart() { var x = 42 // hi\n print(\"yo\") }",
                Ma3dDarkPalette,
            )
        assertTrue(highlighted.text.contains("onStart"))
        assertTrue(highlighted.spanStyles.isNotEmpty())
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
    public fun visualScriptPanelRendersRealPixels() {
        val state = EditorGuiState()
        state.visualScript.clickNode("branch", additive = false)
        val pixels =
            captureOrSkip(1280, 800) {
                VisualScriptPanel(state, Modifier.fillMaxSize(), showHeader = false)
            } ?: return
        assertEquals(1280 * 800, pixels.size)
        val colors = distinctColors(pixels)
        assertTrue(colors > 60, "panel looks blank: $colors distinct colours")
        // D2 identity (wave 7 default): white accent on black chrome.
        val accentFraction = colorFraction(pixels, 0xFFFFFFFF.toInt(), tolerance = 16)
        assertTrue(accentFraction > 0.0001, "accent missing: $accentFraction")
        // Deterministic: rendering again gives the same hash.
        val again =
            captureOrSkip(1280, 800) {
                VisualScriptPanel(state, Modifier.fillMaxSize(), showHeader = false)
            } ?: return
        assertEquals(pixelHash(pixels), pixelHash(again))
    }

    @Test
    public fun paletteHistoryProfilerAndInspectorRender() {
        val state = EditorGuiState()
        state.visualScript.openPalette(GraphPoint(200f, 200f))
        state.visualScript.setPaletteQuery("add")
        val palettePixels =
            captureOrSkip(900, 700) {
                VisualScriptPanel(state, Modifier.fillMaxSize(), showHeader = false)
            } ?: return
        assertTrue(distinctColors(palettePixels) > 60)

        state.visualScript.closePalette()
        state.visualScript.addNodeFromPalette(VisualNodeKind.PRINT)
        state.visualScript.undo()
        val historyPixels =
            captureOrSkip(700, 600) {
                HistoryPanel(state, Modifier.fillMaxSize(), showHeader = false)
            } ?: return
        assertTrue(distinctColors(historyPixels) > 30)

        // Profiler is fed by real measured frames (wave 7), not seeded data.
        assertEquals(60, state.renderRealProfilerFrames(60))
        assertEquals(60, state.visualScript.liveProfiler.size)
        val profilerPixels =
            captureOrSkip(1000, 700) {
                LiveProfilerPanel(state, Modifier.fillMaxSize(), showHeader = false)
            } ?: return
        assertTrue(distinctColors(profilerPixels) > 40)
        // Frame bars are drawn in D2 budget-verdict colours
        // (success/warning/error). Green-only was the seeded window's
        // invariant; real measured frames may be over budget on this
        // machine and legitimately draw warning/error bars, so assert
        // total verdict-colour bar area at the same threshold.
        val barFraction =
            colorFraction(profilerPixels, 0xFF9BE29B.toInt(), tolerance = 32) +
                colorFraction(profilerPixels, 0xFFFFD479.toInt(), tolerance = 32) +
                colorFraction(profilerPixels, 0xFFFF8A80.toInt(), tolerance = 32)
        assertTrue(
            barFraction > 0.001,
            "frame bars missing: fraction=$barFraction " +
                state.visualScript.liveProfiler.summaryLine(),
        )

        val inspectorPixels =
            captureOrSkip(700, 900) {
                DeepInspectorPanel(state, Modifier.fillMaxSize(), showHeader = false)
            } ?: return
        assertTrue(distinctColors(inspectorPixels) > 60)
        // Gradient sunset colours appear.
        assertTrue(colorFraction(inspectorPixels, 0xFFD9594D.toInt(), tolerance = 40) > 0.0005)
    }
}

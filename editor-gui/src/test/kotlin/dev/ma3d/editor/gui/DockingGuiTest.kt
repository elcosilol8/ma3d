package dev.ma3d.editor.gui

import dev.ma3d.editor.DockAxis
import dev.ma3d.editor.DockRect
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Docking layout math: solving, splitter dragging, tabs, serialization. */
public class DockingGuiTest {
    @Test
    public fun defaultLayoutSolvesWithoutOverlap() {
        val dock = GuiDockLayout()
        val solved = dock.solve(1600f, 1000f)
        val expected =
            setOf(
                "hierarchy",
                "viewport",
                "inspector",
                "console",
                "timeline",
                "material",
                "visualScript",
                "history",
            )
        assertEquals(expected, solved.panels.keys)
        // Standalone panels tile the window: hierarchy + viewport + inspector
        // widths sum to the window width in the top band.
        val hierarchy = solved.panels.getValue("hierarchy")
        val viewport = solved.panels.getValue("viewport")
        val inspector = solved.panels.getValue("inspector")
        assertEquals(0f, hierarchy.x)
        assertTrue(abs(hierarchy.right - viewport.x) < 0.01f)
        assertTrue(abs(viewport.right - inspector.x) < 0.01f)
        assertTrue(abs(inspector.right - 1600f) < 0.01f)
        // Bottom tab group spans the full width under the top band.
        val console = solved.panels.getValue("console")
        assertEquals(0f, console.x)
        assertEquals(1600f, console.width)
        assertTrue(abs(console.y - hierarchy.bottom) < 0.01f)
        assertTrue(abs(console.bottom - 1000f) < 0.01f)
        // Tab members share one rectangle.
        assertEquals(console, solved.panels.getValue("timeline"))
        assertEquals(console, solved.panels.getValue("material"))
        assertEquals(console, solved.panels.getValue("visualScript"))
        assertEquals(console, solved.panels.getValue("history"))
        assertEquals(1, solved.tabGroups.size)
        assertEquals("console", solved.tabGroups.single().activePanelId)
        assertEquals(3, solved.splitters.size)
    }

    @Test
    public fun splitterRectsSitOnPanelBoundaries() {
        val dock = GuiDockLayout()
        val solved = dock.solve(1600f, 1000f, splitterThickness = 6f)
        val hierarchy = solved.panels.getValue("hierarchy")
        val vertical = solved.splitters.first { it.axis == DockAxis.HORIZONTAL }
        val centre = vertical.rect.x + vertical.rect.width / 2f
        assertTrue(abs(centre - hierarchy.right) < 0.01f)
        assertEquals(6f, vertical.rect.width)
        val horizontal = solved.splitters.first { it.axis == DockAxis.VERTICAL }
        val console = solved.panels.getValue("console")
        val centreY = horizontal.rect.y + horizontal.rect.height / 2f
        assertTrue(abs(centreY - console.y) < 0.01f)
    }

    @Test
    public fun dragSplitterResizesPanels() {
        val dock = GuiDockLayout()
        val solved = dock.solve(1600f, 1000f)
        val splitter = solved.splitters.first { it.axis == DockAxis.HORIZONTAL }
        val before = solved.panels.getValue("hierarchy").width
        val ratio = dock.dragSplitter(splitter.path, splitter.splitRect, before + 160f)
        assertTrue(ratio > splitter.ratio)
        val after =
            dock
                .solve(1600f, 1000f)
                .panels
                .getValue("hierarchy")
                .width
        assertTrue(abs(after - (before + 160f)) < 1f, "expected ${before + 160f}, was $after")
    }

    @Test
    public fun dragSplitterClampsToMinimumSizes() {
        val dock = GuiDockLayout()
        val solved = dock.solve(1600f, 1000f)
        val splitter = solved.splitters.first { it.axis == DockAxis.HORIZONTAL }
        // Dragging far left cannot shrink hierarchy below its minimum width.
        dock.dragSplitter(splitter.path, splitter.splitRect, -500f)
        val width =
            dock
                .solve(1600f, 1000f)
                .panels
                .getValue("hierarchy")
                .width
        assertTrue(width >= EditorPanel.Hierarchy.minWidth - 0.01f, "width was $width")
        // Dragging far right cannot starve viewport+inspector minima.
        dock.dragSplitter(splitter.path, splitter.splitRect, 5000f)
        val solvedAfter = dock.solve(1600f, 1000f)
        val viewportWidth = solvedAfter.panels.getValue("viewport").width
        val inspectorWidth = solvedAfter.panels.getValue("inspector").width
        assertTrue(viewportWidth >= EditorPanel.Viewport.minWidth - 0.01f)
        assertTrue(inspectorWidth >= EditorPanel.Inspector.minWidth - 0.01f)
    }

    @Test
    public fun smallWindowDegradesWithoutNegativeSizes() {
        val dock = GuiDockLayout()
        val solved = dock.solve(640f, 420f)
        for ((id, rect) in solved.panels) {
            assertTrue(rect.width >= 0f && rect.height >= 0f, "$id has negative size $rect")
            assertTrue(rect.right <= 640.01f && rect.bottom <= 420.01f, "$id escapes window: $rect")
        }
    }

    @Test
    public fun tabActivation() {
        val dock = GuiDockLayout()
        assertEquals("console", dock.activePanelFor("timeline"))
        assertTrue(dock.activateTab("material"))
        assertEquals("material", dock.activePanelFor("console"))
        assertFalse(dock.activateTab("viewport"))
        val solved = dock.solve(1200f, 800f)
        assertEquals("material", solved.tabGroups.single().activePanelId)
    }

    @Test
    public fun hideAndShowPanels() {
        val dock = GuiDockLayout()
        assertFalse(dock.hidePanel(EditorPanel.Viewport))
        assertTrue(dock.hidePanel(EditorPanel.Inspector))
        assertFalse(dock.isVisible(EditorPanel.Inspector))
        assertEquals(listOf("inspector"), dock.hiddenPanelIds())
        val solved = dock.solve(1600f, 1000f)
        assertFalse("inspector" in solved.panels)
        assertTrue(dock.showPanel(EditorPanel.Inspector))
        assertTrue(dock.isVisible(EditorPanel.Inspector))
        assertTrue(dock.hiddenPanelIds().isEmpty())
        // Showing an already-visible panel is a no-op.
        assertFalse(dock.showPanel(EditorPanel.Inspector))
    }

    @Test
    public fun showProjectAndProfiler() {
        val dock = GuiDockLayout()
        assertFalse(dock.isVisible(EditorPanel.Project))
        assertTrue(dock.togglePanel(EditorPanel.Project))
        assertTrue(dock.isVisible(EditorPanel.Project))
        assertTrue(dock.togglePanel(EditorPanel.Profiler))
        val solved = dock.solve(1600f, 1000f)
        assertTrue("project" in solved.panels)
        assertTrue("profiler" in solved.panels)
        dock.resetToDefault()
        assertFalse(dock.isVisible(EditorPanel.Project))
        assertTrue(dock.isVisible(EditorPanel.Console))
    }

    @Test
    public fun serializeParseRoundTrip() {
        val dock = GuiDockLayout()
        dock.activateTab("timeline")
        val text = dock.serialize()
        val parsed = GuiDockLayout.parse(text)
        assertEquals(text, parsed.serialize())
        assertEquals(dock.visiblePanelIds().toSet(), parsed.visiblePanelIds().toSet())
        assertEquals("timeline", parsed.activePanelFor("console"))
        val a = dock.solve(1600f, 1000f).panels
        val b = parsed.solve(1600f, 1000f).panels
        for (id in a.keys) {
            assertTrue(abs(a.getValue(id).width - b.getValue(id).width) < 0.1f, id)
            assertTrue(abs(a.getValue(id).height - b.getValue(id).height) < 0.1f, id)
        }
    }

    @Test
    public fun serializeReflectsRatioChanges() {
        val dock = GuiDockLayout()
        val before = dock.serialize()
        dock.setRatio(emptyList(), 0.6f)
        val after = dock.serialize()
        assertTrue(before != after)
        assertTrue(after.startsWith("V(0.6000,"))
        assertEquals(0.6f, dock.ratioAt(emptyList()))
        val parsed = GuiDockLayout.parse(after)
        assertEquals(0.6f, parsed.ratioAt(emptyList()))
    }

    @Test
    public fun parseRejectsMalformedLayouts() {
        assertFailsWith<IllegalArgumentException> { GuiDockLayout.parse("") }
        assertFailsWith<IllegalArgumentException> { GuiDockLayout.parse("H(0.5,hierarchy)") }
        assertFailsWith<IllegalArgumentException> { GuiDockLayout.parse("H(2.5,hierarchy,viewport)") }
        assertFailsWith<IllegalArgumentException> { GuiDockLayout.parse("viewport extra") }
        assertFailsWith<IllegalArgumentException> { GuiDockLayout.parse("T()") }
    }

    @Test
    public fun parseKeepsUnknownPanelsAsGenericLeaves() {
        val dock = GuiDockLayout.parse("H(0.5000,viewport,future-panel)")
        assertTrue(dock.isVisible(EditorPanel.Viewport))
        assertEquals(listOf("viewport", "future-panel"), dock.visiblePanelIds())
    }

    @Test
    public fun solveRejectsNonPositiveWindow() {
        val dock = GuiDockLayout()
        assertFailsWith<IllegalArgumentException> { dock.solve(0f, 100f) }
        assertFailsWith<IllegalArgumentException> { dock.solve(100f, -1f) }
    }

    @Test
    public fun dragSplitterRejectsNonSplitPath() {
        val dock = GuiDockLayout()
        assertFailsWith<IllegalArgumentException> {
            dock.dragSplitter(listOf(0, 0), DockRect(0f, 0f, 100f, 100f), 50f)
        }
    }
}

package dev.ma3d.editor.gui

import dev.ma3d.editor.KeyChord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Action catalogue, shortcut formatting/parsing and console log tests. */
public class ActionsConsoleTest {
    @Test
    public fun menusCoverEveryActionOnce() {
        val fromMenus = EditorAction.menus.flatMap { EditorAction.forMenu(it) }
        // RedoShift shares the Redo label and is de-duplicated in menus.
        assertEquals(EditorAction.entries.size - 1, fromMenus.size)
        for (menu in EditorAction.menus) {
            assertTrue(EditorAction.forMenu(menu).isNotEmpty(), menu)
        }
    }

    @Test
    public fun shippedShortcutsHaveNoConflicts() {
        val conflicts = shortcutConflicts(EditorAction.entries)
        assertTrue(conflicts.isEmpty(), "conflicts: $conflicts")
    }

    @Test
    public fun chordLookup() {
        assertEquals(EditorAction.Undo, EditorAction.forChord(KeyChord("z", ctrl = true)))
        assertEquals(EditorAction.RedoShift, EditorAction.forChord(KeyChord("Z", ctrl = true, shift = true)))
        assertEquals(EditorAction.Delete, EditorAction.forChord(KeyChord("delete")))
        assertEquals(EditorAction.ToolTranslate, EditorAction.forChord(KeyChord("w")))
        assertNull(EditorAction.forChord(KeyChord("w", ctrl = true)))
    }

    @Test
    public fun chordFormattingAndParsingRoundTrip() {
        assertEquals("Ctrl+Shift+S", formatChord(KeyChord("s", ctrl = true, shift = true)))
        assertEquals("Delete", formatChord(KeyChord("delete")))
        assertEquals("F2", formatChord(KeyChord("f2")))
        assertEquals("Esc", formatChord(KeyChord("escape")))
        for (action in EditorAction.entries) {
            val chord = action.shortcut ?: continue
            val parsed = parseChord(formatChord(chord))
            assertTrue(chordsEqual(chord, parsed), "${action.name}: $chord vs $parsed")
        }
        assertEquals(KeyChord("s", ctrl = true, shift = true), parseChord("shift+ctrl+s"))
        assertFailsWith<IllegalArgumentException> { parseChord("") }
        assertFailsWith<IllegalArgumentException> { parseChord("Ctrl+Shift") }
        assertFailsWith<IllegalArgumentException> { parseChord("Ctrl+A+B") }
    }

    @Test
    public fun consoleLogIsBoundedAndFilterable() {
        val log = ConsoleLog(capacity = 5)
        repeat(8) { log.info("line $it") }
        assertEquals(5, log.size)
        assertEquals("line 3", log.all().first().text)
        assertEquals("line 7", log.all().last().text)
        log.error("boom happened")
        log.warning("careful")
        assertEquals(1, log.filter(setOf(LogSeverity.Error)).size)
        assertEquals(1, log.filter(query = "BOOM").size)
        assertEquals(0, log.filter(query = "absent").size)
        val counts = log.counts()
        assertEquals(5, counts.values.sum())
        assertEquals(1, counts.getValue(LogSeverity.Error))
        log.clear()
        assertEquals(0, log.size)
    }

    @Test
    public fun consoleSequenceIsMonotonic() {
        val log = ConsoleLog(capacity = 3)
        val first = log.info("a")
        log.info("b")
        log.info("c")
        val last = log.info("d")
        assertTrue(last.sequence > first.sequence)
        assertEquals(listOf("b", "c", "d"), log.all().map { it.text })
    }

    @Test
    public fun floatFormatting() {
        assertEquals("0", formatFloat(0f))
        assertEquals("1.5", formatFloat(1.5f))
        assertEquals("-0.25", formatFloat(-0.25f))
        assertEquals("3", formatFloat(3f))
        assertEquals("(1, 2.5, -3)", formatVec3(dev.ma3d.math.Vec3(1f, 2.5f, -3f)))
    }

    @Test
    public fun byteFormatting() {
        assertEquals("512 B", formatBytes(512))
        assertEquals("1 KB", formatBytes(1024))
        assertTrue(formatBytes(2_410_992).endsWith("MB"))
        assertFailsWith<IllegalArgumentException> { formatBytes(-1) }
    }

    @Test
    public fun secondsFormatting() {
        assertEquals("0.00s", formatSeconds(0.0))
        assertEquals("2.40s", formatSeconds(2.4))
        assertEquals("8.00s", formatSeconds(8.0))
    }

    @Test
    public fun rotationReadout() {
        assertEquals("0° (identity)", rotationReadout(dev.ma3d.math.Quat.IDENTITY))
        val rotated =
            rotationReadout(
                dev.ma3d.math.Quat
                    .axisAngle(dev.ma3d.math.Vec3.UP, kotlin.math.PI.toFloat() / 2f),
            )
        assertTrue(rotated.startsWith("90°"), rotated)
        assertTrue(rotated.contains("(0, 1, 0)"), rotated)
    }

    @Test
    public fun materialGraphDemoEvaluates() {
        val graph = DemoScene.buildMaterialGraph()
        assertEquals(8, graph.nodeCount)
        assertTrue(!graph.hasCycle())
        val outputs = graph.evaluate()
        assertTrue(outputs.albedo.x in 0.0..1.0)
        assertTrue(outputs.roughness in 0.0..1.0)
        val positions = DemoScene.materialNodePositions(graph)
        assertEquals(graph.nodeCount, positions.size)
        // Inputs are laid out left of their consumers.
        for (id in graph.evaluationOrder()) {
            val node = graph.node(id) ?: continue
            for (input in node.inputs) {
                assertTrue(positions.getValue(input).first < positions.getValue(id).first)
            }
        }
    }

    @Test
    public fun timelineDemoHasActiveClips() {
        val timeline = DemoScene.buildTimeline()
        assertEquals(3, timeline.tracks().size)
        assertTrue(activeClipNames(timeline).isNotEmpty())
        assertTrue(timeline.markers().isNotEmpty())
        val values = timeline.evaluateAtPlayhead()
        assertTrue(values.isNotEmpty())
    }

    @Test
    public fun captureArgumentParsing() {
        val capture = parseEditorArgs(arrayOf("--capture", "out.png", "--width", "1280", "--height", "800"))
        assertEquals("out.png", capture.captureFile.toString())
        assertEquals(1280, capture.width)
        assertEquals(800, capture.height)
        val all = parseEditorArgs(arrayOf("--capture-all", "shots"))
        assertEquals("shots", all.captureAllDir.toString())
        assertTrue(parseEditorArgs(arrayOf("--help")).showHelp)
        assertTrue(parseEditorArgs(emptyArray()).captureFile == null)
        assertFailsWith<IllegalArgumentException> { parseEditorArgs(arrayOf("--bogus")) }
        assertFailsWith<IllegalArgumentException> { parseEditorArgs(arrayOf("--capture")) }
        assertFailsWith<IllegalArgumentException> { parseEditorArgs(arrayOf("--width", "wide")) }
    }
}

package dev.ma3d.a11y

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ScreenReaderDeepTest {
    private fun sampleTree(): SemanticsNode =
        SemanticsNode(
            id = "root",
            role = SemanticsRole.CONTAINER,
            label = "Main menu",
            children =
                listOf(
                    SemanticsNode("title", SemanticsRole.HEADING, "Ma3d"),
                    SemanticsNode("play", SemanticsRole.BUTTON, "Play", hint = "Starts the game"),
                    SemanticsNode("settings", SemanticsRole.BUTTON, "Settings"),
                    SemanticsNode(
                        "hud",
                        SemanticsRole.CONTAINER,
                        label = "HUD",
                        children =
                            listOf(
                                SemanticsNode("health", SemanticsRole.PROGRESS, "Health", valuePercent = 75f),
                                SemanticsNode("docs", SemanticsRole.LINK, "Documentation"),
                            ),
                    ),
                    SemanticsNode("quit", SemanticsRole.BUTTON, "Quit"),
                ),
        )

    @Test
    public fun virtualCursorReadsAndJumpsByRole() {
        val cursor = VirtualCursor(sampleTree())
        assertEquals("root", cursor.current?.id)
        assertTrue(cursor.nextHeading())
        assertEquals("title", cursor.current?.id)
        assertTrue(cursor.nextButton())
        assertEquals("play", cursor.current?.id)
        assertTrue(cursor.nextButton())
        assertEquals("settings", cursor.current?.id)
        assertTrue(cursor.nextLink())
        assertEquals("docs", cursor.current?.id)
        // Wraps around to the first button.
        assertTrue(cursor.nextButton())
        assertEquals("quit", cursor.current?.id)
        assertTrue(cursor.nextButton())
        assertEquals("play", cursor.current?.id)
        assertTrue(cursor.previousOfRole(SemanticsRole.HEADING))
        assertEquals("title", cursor.current?.id)
        assertTrue(cursor.moveTo("health"))
        assertEquals("health", cursor.current?.id)
        assertFalse(cursor.moveTo("missing"))
        assertEquals(1, cursor.headings().size)
    }

    @Test
    public fun virtualCursorSequentialBounds() {
        val cursor = VirtualCursor(sampleTree())
        assertTrue(cursor.first())
        assertFalse(cursor.previous())
        assertTrue(cursor.last())
        assertEquals("quit", cursor.current?.id)
        assertFalse(cursor.next())
        assertTrue(cursor.nextLandmark())
        assertEquals("root", cursor.current?.id)
    }

    @Test
    public fun verbosityProfilesControlSpeech() {
        val node =
            SemanticsNode(
                "volume",
                SemanticsRole.SLIDER,
                "Volume",
                hint = "Adjusts music volume",
                valuePercent = 50f,
            )
        val low = VerboseSpeech.describe(node, Verbosity.LOW)
        assertEquals("Volume", low)
        val medium = VerboseSpeech.describe(node, Verbosity.MEDIUM)
        assertTrue(medium.contains("slider"), medium)
        assertFalse(medium.contains("Adjusts"), medium)
        val high = VerboseSpeech.describe(node, Verbosity.HIGH, positionInList = 2, listSize = 5)
        assertTrue(high.contains("Adjusts music volume"), high)
        assertTrue(high.contains("item 2 of 5"), high)
    }

    @Test
    public fun tableNavigationSpeaksHeaders() {
        val table =
            SemanticsTable(
                rowHeaders = listOf("Sword", "Bow"),
                columnHeaders = listOf("Damage", "Weight"),
                cells = listOf(listOf("42", "3"), listOf("30", "2")),
            )
        val first = table.speak()
        assertTrue(first.contains("Sword") && first.contains("Damage") && first.contains("42"), first)
        val right = table.moveRight()
        assertTrue(right.contains("Weight") && right.contains("3"), right)
        val down = table.moveDown()
        assertTrue(down.contains("Bow") && down.contains("2"), down)
        // Clamped at edges instead of wrapping or crashing.
        val clamped = table.moveDown()
        assertTrue(clamped.contains("row 2 of 2"), clamped)
        val spanish = table.moveTo(0, 0, languageTag = "es")
        assertTrue(spanish.contains("fila 1 de 2"), spanish)
    }

    @Test
    public fun focusTrapCyclesAndReturnsFocus() {
        val trap = FocusTrap(listOf("ok", "cancel", "help"), returnFocusId = "open-dialog")
        assertEquals("ok", trap.currentId)
        assertEquals("cancel", trap.next())
        assertEquals("help", trap.next())
        assertEquals("ok", trap.next(), "tab wraps inside the dialog")
        assertEquals("help", trap.previous())
        assertEquals("help", trap.redirectOutsideFocus("background-button"))
        assertNull(trap.redirectOutsideFocus("ok"))
        assertEquals("open-dialog", trap.close())
        assertNull(trap.next(), "closed trap does not move focus")
    }

    @Test
    public fun rovingTabindexMovesInGrid() {
        val toolbar = RovingTabindex(listOf("a", "b", "c", "d", "e", "f"), columns = 3)
        assertEquals(0, toolbar.tabindexOf("a"))
        assertEquals(-1, toolbar.tabindexOf("b"))
        assertEquals("b", toolbar.moveRight())
        assertEquals("e", toolbar.moveDown())
        assertEquals("b", toolbar.moveUp())
        assertEquals("f", toolbar.end())
        assertEquals("a", toolbar.moveRight(), "wraps to the start")
        assertTrue(toolbar.activate("d"))
        assertEquals(0, toolbar.tabindexOf("d"))
        assertFalse(toolbar.activate("missing"))

        val clamped = RovingTabindex(listOf("x", "y"), wrap = false)
        clamped.end()
        assertEquals("y", clamped.moveRight(), "no wrap when disabled")
    }

    @Test
    public fun typeAheadJumpsAndCycles() {
        val labels = listOf("Apple", "Sword", "Shield", "Bow")
        val typeAhead = TypeAhead(timeoutMillis = 800L)
        var index = typeAhead.onChar('s', labels, currentIndex = 0, nowMillis = 0L)
        assertEquals(1, index)
        // Same letter again cycles to the next S item.
        index = typeAhead.onChar('s', labels, currentIndex = index, nowMillis = 200L)
        assertEquals(2, index)
        // Buffer expires after the timeout.
        index = typeAhead.onChar('b', labels, currentIndex = index, nowMillis = 2_000L)
        assertEquals(3, index)
        // Multi-letter search narrows.
        val search = TypeAhead()
        var found = search.onChar('s', labels, currentIndex = 0, nowMillis = 0L)
        found = search.onChar('h', labels, currentIndex = found, nowMillis = 100L)
        assertEquals(2, found)
        assertEquals(-1, search.onChar('z', labels, currentIndex = 0, nowMillis = 200L))
    }

    @Test
    public fun liveRegionsCoalesceRapidUpdates() {
        val announcer = LiveRegionAnnouncer(minIntervalMillis = 1_000L)
        announcer.register("health", LivePoliteness.POLITE)
        announcer.register("alert", LivePoliteness.ASSERTIVE)
        announcer.register("muted", LivePoliteness.OFF)

        assertEquals("Health 90", announcer.update("health", "Health 90", nowMillis = 0L))
        assertNull(announcer.update("health", "Health 80", nowMillis = 100L))
        assertNull(announcer.update("health", "Health 70", nowMillis = 200L))
        assertEquals(1, announcer.pendingCount())
        assertTrue(announcer.flush(nowMillis = 500L).isEmpty())
        assertEquals(listOf("Health 70"), announcer.flush(nowMillis = 1_100L))
        // Assertive interrupts immediately; duplicates and muted are dropped.
        assertEquals("Boss incoming", announcer.update("alert", "Boss incoming", nowMillis = 1_150L))
        assertNull(announcer.update("alert", "Boss incoming", nowMillis = 1_200L))
        assertNull(announcer.update("muted", "anything", nowMillis = 1_200L))
        assertEquals(3, announcer.spokenHistory().size)
    }

    @Test
    public fun readingOrderAuditFindsProblems() {
        val broken =
            SemanticsNode(
                id = "root",
                role = SemanticsRole.CONTAINER,
                label = "",
                children =
                    listOf(
                        SemanticsNode("dup", SemanticsRole.BUTTON, ""),
                        SemanticsNode("dup", SemanticsRole.IMAGE, ""),
                    ),
            )
        val findings = ReadingOrderAudit.audit(broken)
        val problems = findings.map { it.problem }
        assertTrue(problems.any { it.contains("duplicate") }, "$problems")
        assertTrue(problems.any { it.contains("without a label") }, "$problems")
        assertTrue(problems.any { it.contains("alternative text") }, "$problems")
        assertTrue(problems.any { it.contains("no heading") }, "$problems")

        assertTrue(ReadingOrderAudit.audit(sampleTree()).isEmpty())
        assertEquals(
            listOf("root", "title", "play", "settings", "hud", "health", "docs", "quit"),
            ReadingOrderAudit.focusOrderIds(sampleTree()),
        )
    }
}

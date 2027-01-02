package dev.ma3d.a11y

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ScreenReaderRuntimeTest {
    private fun tree(
        pauseLabel: String = "Pause",
        includeBurst: Boolean = true,
        zoomPercent: Float = 40f,
    ): SemanticsNode =
        SemanticsNode(
            id = "root",
            role = SemanticsRole.CONTAINER,
            label = "Game",
            focusable = false,
            children =
                listOfNotNull(
                    SemanticsNode("title", SemanticsRole.HEADING, "Ma3d"),
                    SemanticsNode("status", SemanticsRole.TEXT, "3 bodies"),
                    if (includeBurst) {
                        SemanticsNode("burst", SemanticsRole.BUTTON, "Burst")
                    } else {
                        null
                    },
                    SemanticsNode("pause", SemanticsRole.TOGGLE, pauseLabel, stateDescription = "off"),
                    SemanticsNode(
                        "zoom",
                        SemanticsRole.SLIDER,
                        "Zoom",
                        valuePercent = zoomPercent,
                    ),
                    SemanticsNode("help", SemanticsRole.LINK, "Help"),
                ),
        )

    @Test
    public fun firstFrameIsSilentAndFocusesFirstNode() {
        val runtime = ScreenReaderRuntime()
        val changes = runtime.submitFrame(tree(), nowMillis = 0L)
        assertTrue(changes.isEmpty())
        assertEquals("title", runtime.focusedNodeId)
        assertNull(runtime.nextSpeech(0L))
    }

    @Test
    public fun diffAnnouncesFocusedValueChangeOnly() {
        val runtime = ScreenReaderRuntime()
        runtime.submitFrame(tree(), nowMillis = 0L)
        runtime.focus("zoom", nowMillis = 0L, speak = false)
        val changes = runtime.submitFrame(tree(zoomPercent = 55f), nowMillis = 100L)
        assertTrue(changes.any { it is SemanticsChange.ValueChanged })
        val speech = runtime.nextSpeech(100L)
        assertNotNull(speech)
        assertTrue(speech.text.contains("55"), speech.text)
    }

    @Test
    public fun focusRestoredWhenNodeVanishes() {
        val runtime = ScreenReaderRuntime()
        runtime.submitFrame(tree(), nowMillis = 0L)
        runtime.focus("burst", nowMillis = 0L, speak = false)
        runtime.submitFrame(tree(includeBurst = false), nowMillis = 100L)
        assertTrue(runtime.focusedNodeId != "burst")
        assertNotNull(runtime.focusedNodeId)
        assertNotNull(runtime.focusedNode())
    }

    @Test
    public fun rotorNavigationByCategory() {
        val runtime = ScreenReaderRuntime()
        runtime.submitFrame(tree(), nowMillis = 0L)
        assertEquals(
            listOf("title"),
            runtime.rotorStops(RotorCategory.HEADINGS).map { it.id },
        )
        assertEquals(
            listOf("burst", "pause"),
            runtime.rotorStops(RotorCategory.BUTTONS).map { it.id },
        )
        assertEquals(
            listOf("help"),
            runtime.rotorStops(RotorCategory.LINKS).map { it.id },
        )
        val next = runtime.navigate(RotorCategory.BUTTONS, forward = true, nowMillis = 0L)
        assertEquals("burst", next?.id)
        assertEquals("item 1 of 2", runtime.positionDescription(RotorCategory.BUTTONS))
        val wrapped = runtime.navigate(RotorCategory.BUTTONS, forward = true, nowMillis = 0L)
        assertEquals("pause", wrapped?.id)
        val back = runtime.navigate(RotorCategory.BUTTONS, forward = true, nowMillis = 0L)
        assertEquals("burst", back?.id)
    }

    @Test
    public fun actionsRouteAndConfirm() {
        val runtime = ScreenReaderRuntime()
        runtime.submitFrame(tree(), nowMillis = 0L)
        val performed = mutableListOf<Pair<String, ScreenReaderAction>>()
        val handler =
            ScreenReaderActionHandler { nodeId, action, _ ->
                performed += nodeId to action
                true
            }
        assertTrue(
            runtime.performAction("burst", ScreenReaderAction.CLICK, handler).handled,
        )
        // Headings do not click; sliders do not click either.
        assertFalse(
            runtime.performAction("title", ScreenReaderAction.CLICK, handler).handled,
        )
        assertFalse(
            runtime.performAction("zoom", ScreenReaderAction.CLICK, handler).handled,
        )
        val increment =
            runtime.performAction(
                "zoom",
                ScreenReaderAction.SET_VALUE,
                handler,
                valuePercent = 70f,
            )
        assertTrue(increment.handled)
        assertTrue(increment.speech?.contains("70") == true)
        assertFalse(
            runtime
                .performAction(
                    "zoom",
                    ScreenReaderAction.SET_VALUE,
                    handler,
                    valuePercent = 140f,
                ).handled,
        )
        assertEquals(2, performed.size)
    }

    @Test
    public fun politeSpeechIsRateLimitedAssertiveIsNot() {
        val runtime = ScreenReaderRuntime(minAnnouncementIntervalMillis = 500L)
        runtime.submitFrame(tree(), nowMillis = 0L)
        runtime.announce("one", AnnouncementPriority.POLITE, nowMillis = 0L)
        runtime.announce("two", AnnouncementPriority.POLITE, nowMillis = 0L)
        assertEquals("one", runtime.nextSpeech(0L)?.text)
        assertNull(runtime.nextSpeech(100L))
        assertEquals("two", runtime.nextSpeech(600L)?.text)
        runtime.announce("urgent", AnnouncementPriority.ASSERTIVE, nowMillis = 650L)
        assertEquals("urgent", runtime.nextSpeech(650L)?.text)
    }

    @Test
    public fun spanishRuntimeSpeech() {
        val runtime = ScreenReaderRuntime(languageTag = "es-AR")
        runtime.submitFrame(tree(), nowMillis = 0L)
        runtime.focus("zoom", nowMillis = 0L, speak = false)
        runtime.submitFrame(tree(zoomPercent = 60f), nowMillis = 100L)
        val speech = runtime.nextSpeech(100L)
        assertTrue(speech?.text?.contains("por ciento") == true, speech?.text)
        assertTrue(runtime.positionDescription()?.startsWith("elemento") == true)
    }

    @Test
    public fun layoutAuditFindsTargetsOverlapAndOrder() {
        fun placed(
            id: String,
            label: String,
            left: Int,
            top: Int,
            size: Int = 96,
        ): PlacedSemanticsNode =
            PlacedSemanticsNode(
                SemanticsNode(id, SemanticsRole.BUTTON, label),
                SemanticsBounds(left, top, left + size, top + size),
            )
        val findings =
            SemanticsLayoutAudit.audit(
                placed =
                    listOf(
                        placed("b", "B", 0, 200),
                        placed("a", "A", 0, 0, size = 40), // tiny + out of order
                        placed("c", "C", 10, 210), // overlaps b
                    ),
                surfaceWidthPx = 1080,
                surfaceHeightPx = 600,
                density = 2f,
            )
        val rules = findings.map { it.rule }.toSet()
        assertTrue("touch-target" in rules, findings.toString())
        assertTrue("overlap" in rules, findings.toString())
        assertTrue("focus-order" in rules, findings.toString())

        val clean =
            SemanticsLayoutAudit.audit(
                placed =
                    listOf(
                        placed("a", "A", 0, 0),
                        placed("b", "B", 0, 120),
                    ),
                surfaceWidthPx = 1080,
                surfaceHeightPx = 600,
                density = 2f,
            )
        assertTrue(clean.isEmpty(), clean.toString())
    }

    @Test
    public fun labelInNameAndReadingTime() {
        val root = tree()
        val violations =
            SemanticsLayoutAudit.labelInNameViolations(
                mapOf("burst" to "Burst", "pause" to "Stop"),
                root,
            )
        assertEquals(listOf("pause"), violations.map { it.nodeId })
        assertTrue(SemanticsLayoutAudit.estimatedReadingMillis(root) > 0L)
        assertTrue(
            SemanticsLayoutAudit.sameRow(
                SemanticsBounds(0, 0, 10, 10),
                SemanticsBounds(20, 4, 30, 14),
            ),
        )
    }
}

package dev.ma3d.a11y

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ScreenReaderBridgeTest {
    private fun node(
        id: String,
        role: SemanticsRole = SemanticsRole.BUTTON,
        label: String = id,
        children: List<SemanticsNode> = emptyList(),
        state: String? = null,
        value: Float? = null,
        enabled: Boolean = true,
    ): SemanticsNode =
        SemanticsNode(
            id = id,
            role = role,
            label = label,
            stateDescription = state,
            valuePercent = value,
            enabled = enabled,
            children = children,
        )

    @Test
    public fun diffDetectsEveryChangeKind() {
        val old =
            node(
                "root",
                SemanticsRole.CONTAINER,
                children =
                    listOf(
                        node("play", label = "Play"),
                        node("volume", SemanticsRole.SLIDER, value = 40f),
                        node("gone"),
                    ),
            )
        val new =
            node(
                "root",
                SemanticsRole.CONTAINER,
                children =
                    listOf(
                        node("play", label = "Continue"),
                        node("volume", SemanticsRole.SLIDER, value = 60f, state = "loud"),
                        node("settings", enabled = false),
                    ),
            )
        val changes = SemanticsDiff.diff(old, new)
        assertTrue(changes.any { it is SemanticsChange.LabelChanged && it.nodeId == "play" })
        assertTrue(changes.any { it is SemanticsChange.ValueChanged && it.nodeId == "volume" })
        assertTrue(changes.any { it is SemanticsChange.StateChanged && it.nodeId == "volume" })
        assertTrue(changes.any { it is SemanticsChange.Added && it.nodeId == "settings" })
        assertTrue(changes.any { it is SemanticsChange.Removed && it.nodeId == "gone" })
        assertTrue(SemanticsDiff.diff(old, old).isEmpty())
    }

    @Test
    public fun announcementsOnlyForRelevantChanges() {
        val old =
            node(
                "root",
                SemanticsRole.CONTAINER,
                children = listOf(node("volume", SemanticsRole.SLIDER, value = 40f)),
            )
        val new =
            node(
                "root",
                SemanticsRole.CONTAINER,
                children =
                    listOf(
                        node("volume", SemanticsRole.SLIDER, value = 60f),
                        node("dialog", SemanticsRole.DIALOG, label = "Paused"),
                        node("banner", SemanticsRole.TEXT, label = "Ad"),
                    ),
            )
        val changes = SemanticsDiff.diff(old, new)
        val focused = SemanticsDiff.announcementsFor(changes, focusedId = "volume")
        assertEquals(2, focused.size)
        assertTrue(focused.any { it.text.contains("60 percent") })
        assertTrue(focused.any { it.text.contains("Paused") })
        val unfocused = SemanticsDiff.announcementsFor(changes, focusedId = "other")
        assertEquals(1, unfocused.size)
        val spanish = SemanticsDiff.announcementsFor(changes, focusedId = "volume", languageTag = "es")
        assertTrue(spanish.any { it.text.contains("60 por ciento") })
    }

    @Test
    public fun focusRestorationAfterRemoval() {
        val old =
            node(
                "root",
                SemanticsRole.CONTAINER,
                children = listOf(node("a"), node("b"), node("c")),
            )
        val withoutB =
            node(
                "root",
                SemanticsRole.CONTAINER,
                children = listOf(node("a"), node("c")),
            )
        assertEquals("c", SemanticsDiff.restoreFocus(old, withoutB, focusedId = "b"))
        assertEquals("a", SemanticsDiff.restoreFocus(old, withoutB, focusedId = "a"))
        val onlyA =
            node("root", SemanticsRole.CONTAINER, children = listOf(node("a")))
        assertEquals("a", SemanticsDiff.restoreFocus(old, onlyA, focusedId = "c"))
        val empty = node("root", SemanticsRole.CONTAINER, label = "", children = emptyList())
        // Root itself is focusable by default in this model; disable it.
        val trulyEmpty = empty.copy(focusable = false)
        assertNull(SemanticsDiff.restoreFocus(old, trulyEmpty, focusedId = "b"))
    }

    @Test
    public fun structuredNavigationByGranularity() {
        val root =
            node(
                "root",
                SemanticsRole.CONTAINER,
                children =
                    listOf(
                        node("title", SemanticsRole.HEADING, label = "Settings"),
                        node("volume", SemanticsRole.SLIDER),
                        node("credits", SemanticsRole.LINK),
                        node("advanced", SemanticsRole.HEADING, label = "Advanced"),
                        node("reset", SemanticsRole.BUTTON),
                    ),
            )
        val navigator = SemanticsNavigator(root)
        assertEquals(
            listOf("title", "advanced"),
            navigator.stops(NavigationGranularity.HEADINGS).map { it.id },
        )
        assertEquals(
            "advanced",
            navigator.next("title", NavigationGranularity.HEADINGS)?.id,
        )
        assertEquals(
            "title",
            navigator.next("advanced", NavigationGranularity.HEADINGS)?.id,
            "wraps around",
        )
        assertEquals(
            "title",
            navigator.next("advanced", NavigationGranularity.HEADINGS, forward = false)?.id,
        )
        assertEquals(
            "volume",
            navigator.next("credits", NavigationGranularity.CONTROLS, forward = false)?.id,
        )
        assertEquals("2 of 2", navigator.positionDescription("advanced", NavigationGranularity.HEADINGS))
        assertEquals("1 de 2", navigator.positionDescription("title", NavigationGranularity.HEADINGS, "es"))
        assertNull(navigator.positionDescription("volume", NavigationGranularity.HEADINGS))
    }

    @Test
    public fun speechPacingEstimatesAndChunks() {
        assertEquals(0L, SpeechPacing.estimateMillis(""))
        val slow = SpeechPacing.estimateMillis("Hello world.", rateMultiplier = 1.0)
        val fast = SpeechPacing.estimateMillis("Hello world.", rateMultiplier = 2.0)
        assertTrue(fast < slow)
        assertTrue(slow > 250L)

        val longText =
            "The gate opens slowly. " +
                "Beyond it, the valley stretches toward a river that reflects the last light of the day, " +
                "and somewhere in the distance a bell rings twice. " +
                "You can hear footsteps approaching from the north path."
        val chunks = SpeechPacing.chunk(longText, maxChars = 80)
        assertTrue(chunks.size >= 3)
        assertTrue(chunks.all { it.length <= 80 }, chunks.toString())
        assertEquals(longText, chunks.joinToString(" "))
        assertEquals(listOf("Short."), SpeechPacing.chunk("Short."))
        assertTrue(SpeechPacing.chunk("   ").isEmpty())
        assertEquals(
            "&lt;script&gt; &amp; &quot;x&quot;",
            SpeechPacing.escapeSsml("<script> & \"x\""),
        )
    }

    @Test
    public fun brailleTranslationAndWrapping() {
        assertEquals("⠓⠑⠇⠇⠕", Braille.translate("hello"))
        assertEquals("⠠⠓⠑⠇⠇⠕", Braille.translate("Hello"))
        assertEquals("⠼⠁⠃⠉", Braille.translate("123"))
        assertEquals("⠼⠁⠀⠁", Braille.translate("1 a"))
        assertEquals("⠻", Braille.translate("ñ"))
        val lines = Braille.wrap("the quick brown fox jumps over", cellsPerLine = 10)
        assertTrue(lines.all { it.length <= 10 }, lines.toString())
        assertTrue(lines.size >= 3)
    }

    @Test
    public fun captionAuditAndRetime() {
        val cues =
            listOf(
                CaptionCue(0L, 1000L, "Run!", speaker = "MARIA"),
                CaptionCue(900L, 1200L, "This line is far too long to read in time", speaker = "JUAN"),
                CaptionCue(2000L, 4000L, "explosion", isSoundDescription = true),
                CaptionCue(4000L, 6000L, "Where are you?"),
            )
        assertEquals("[explosion]", cues[2].displayText())
        assertEquals("MARIA: Run!", cues[0].displayText())
        val issues = CaptionAudit.audit(cues)
        assertTrue(issues.any { it.cueIndex == 0 && it.problem.contains("overlaps") }, issues.toString())
        assertTrue(issues.any { it.cueIndex == 1 && it.problem.contains("reading speed") }, issues.toString())
        assertTrue(issues.any { it.cueIndex == 3 && it.problem.contains("speaker") }, issues.toString())

        val retimed = CaptionAudit.retime(cues)
        for (index in 0 until retimed.size - 1) {
            assertTrue(retimed[index].endMillis <= retimed[index + 1].startMillis)
        }
        assertTrue(retimed.all { it.charsPerSecond <= CaptionAudit.MAX_CHARS_PER_SECOND + 0.01 })
        assertTrue(retimed.all { it.durationMillis >= CaptionAudit.MIN_DURATION_MILLIS })
    }
}

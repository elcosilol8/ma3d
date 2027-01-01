package dev.ma3d.a11y

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class VisualA11yTest {
    @Test
    public fun speechTextPerRoleAndLanguage() {
        val button = SemanticsNode("play", SemanticsRole.BUTTON, "Jugar")
        assertEquals("Jugar, botón", SpeechText.describe(button, "es"))
        val toggle =
            SemanticsNode(
                "music",
                SemanticsRole.TOGGLE,
                "Music",
                stateDescription = "on",
            )
        assertEquals("Music, on, switch", SpeechText.describe(toggle, "en"))
        val slider =
            SemanticsNode(
                "volume",
                SemanticsRole.SLIDER,
                "Volumen",
                valuePercent = 50f,
            )
        assertTrue(SpeechText.describe(slider, "es").contains("50%"))
        assertEquals(
            "Volumen, 50 por ciento",
            SpeechText.sliderValue("Volumen", 50f, "es"),
        )
        val item = SemanticsNode("i3", SemanticsRole.LIST_ITEM, "Espada")
        assertTrue(
            SpeechText
                .describe(item, "es", positionInList = 3, listSize = 10)
                .contains("elemento 3 de 10"),
        )
    }

    @Test
    public fun announcementQueuePolitenessCoalescingExpiry() {
        val queue = AnnouncementQueue()
        queue.announce("picked up key", nowMillis = 0)
        queue.announce("health 80", nowMillis = 0, coalesceKey = "health")
        queue.announce("health 60", nowMillis = 100, coalesceKey = "health")
        assertEquals(2, queue.pendingCount, "same-key announcements coalesce")
        val first = queue.next(nowMillis = 200)
        assertEquals("picked up key", first?.text)
        // Polite waits while speaking; assertive interrupts.
        assertNull(queue.next(nowMillis = 300))
        queue.announce("low health", AnnouncementPriority.ASSERTIVE, nowMillis = 300)
        assertEquals("low health", queue.next(nowMillis = 300)?.text)
        queue.finishedSpeaking()
        // Stale polite expires.
        assertNull(queue.next(nowMillis = 100_000))
    }

    @Test
    public fun focusTraversalTrapAndRestore() {
        val tree =
            SemanticsNode(
                "root",
                SemanticsRole.CONTAINER,
                "",
                focusable = false,
                children =
                    listOf(
                        SemanticsNode("play", SemanticsRole.BUTTON, "Play"),
                        SemanticsNode(
                            "dialog",
                            SemanticsRole.DIALOG,
                            "Settings",
                            focusable = false,
                            children =
                                listOf(
                                    SemanticsNode("volume", SemanticsRole.SLIDER, "Volume"),
                                    SemanticsNode("close", SemanticsRole.BUTTON, "Close"),
                                ),
                        ),
                    ),
            )
        val traversal = FocusTraversal(tree)
        assertEquals("play", traversal.next()?.id)
        assertEquals("volume", traversal.next()?.id)
        traversal.trapIn("dialog")
        assertEquals("close", traversal.next()?.id)
        assertEquals("volume", traversal.next()?.id, "focus wraps inside the trap")
        traversal.trapIn(null)
        // Focused node disappears: focus lands somewhere sane.
        traversal.focus("close")
        traversal.setRoot(
            SemanticsNode(
                "root",
                SemanticsRole.CONTAINER,
                "",
                focusable = false,
                children = listOf(SemanticsNode("play", SemanticsRole.BUTTON, "Play")),
            ),
        )
        assertEquals("play", traversal.focusedId)
    }

    @Test
    public fun gameNarratorRateLimitAndDirectionalCues() {
        val queue = AnnouncementQueue()
        val narrator = GameNarrator(queue, languageTag = "es")
        assertTrue(narrator.narrate("pickup", "llave recogida", nowMillis = 0))
        assertFalse(narrator.narrate("pickup", "otra llave", nowMillis = 500))
        assertTrue(narrator.narrate("pickup", "otra llave", nowMillis = 2_000))
        assertTrue(
            narrator.narrate("danger", "peligro", nowMillis = 2_100, AnnouncementPriority.ASSERTIVE),
        )
        assertTrue(narrator.directionalCue("enemigo", -90f, 5f).contains("izquierda"))
        assertTrue(narrator.directionalCue("enemigo", 0f, 2f).contains("muy cerca"))
        assertTrue(Earcons.allDistinct(Earcons.defaults))
    }

    @Test
    public fun daltonizationImprovesDistinguishability() {
        // Classic red/green confusion under deuteranopia.
        val palette = listOf(0x961E44, 0x5A8E14)
        val before = Daltonization.paletteMinDistance(palette, ColorVisionDeficiency.DEUTERANOPIA)
        val after =
            Daltonization.paletteMinDistance(
                palette,
                ColorVisionDeficiency.DEUTERANOPIA,
                corrected = true,
            )
        assertTrue(after > before, "correction helps: $before -> $after")
        // Safe palettes pass under every deficiency at a modest threshold.
        assertTrue(SafePalettes.isSafeUnderAll(SafePalettes.teamColors, minDistance = 0.08))
        val corrected = Daltonization.correctPalette(palette, ColorVisionDeficiency.PROTANOPIA)
        assertEquals(2, corrected.size)
    }

    @Test
    public fun paletteAuditSuggestsConcreteFix() {
        val issues = PaletteAudit.auditPairs(listOf(0x777777 to 0xFFFFFF))
        assertEquals(1, issues.size)
        val suggested = issues[0].suggestedForeground
        assertNotNull(suggested)
        assertTrue(Contrast.ratio(suggested, 0xFFFFFF) >= 4.5)
        assertTrue(PaletteAudit.auditPairs(listOf(0x000000 to 0xFFFFFF)).isEmpty())
        val collapses =
            PaletteAudit.indistinguishablePairs(listOf(0x961E44, 0x5A8E14), minDistance = 0.2)
        assertTrue(collapses.isNotEmpty())
    }

    @Test
    public fun flashDetectionWcag() {
        // 5 flashes in one second: fails.
        val strobing =
            (0..20).map { step ->
                step * 0.05 to if (step % 2 == 0) 0.0 else 1.0
            }
        val report = FlashDetection.analyze(strobing)
        assertFalse(report.passesWcag, report.toString())
        assertTrue(report.maxFlashesInOneSecond > 3)
        // Gentle fade: passes.
        val gentle = (0..20).map { step -> step * 0.1 to step / 20.0 }
        assertTrue(FlashDetection.analyze(gentle).passesWcag)
        assertTrue(
            FlashDetection.hasSaturatedRedFlash(
                listOf(0xFF0000, 0x000000, 0xFF0000, 0x000000, 0xFF0000, 0x000000, 0xFF0000),
            ),
        )
    }

    @Test
    public fun motionComfortAndSubtitles() {
        val comfort = MotionComfortSettings.comfortPreset()
        assertEquals(0f, comfort.effectiveShake(1f, reduceMotion = true))
        assertEquals(0.25f, comfort.effectiveShake(1f, reduceMotion = false))
        val subtitles = SubtitlePresentation(backgroundOpacity = 0.85f)
        assertTrue(subtitles.passesContrast())
        val (lines, overflow) =
            subtitles.wrap("Este es un subtítulo bastante largo para dos líneas", maxCharsPerLine = 20)
        assertTrue(lines.size <= 2)
        assertTrue(overflow)
        val colors = (0..3).map { subtitles.speakerColor(it) }
        assertEquals(4, colors.distinct().size)
    }

    @Test
    public fun switchScanningAndDwell() {
        val scanner =
            SwitchScanner(
                groups = listOf(listOf("play", "settings"), listOf("quit")),
                scanIntervalMillis = 1_000,
            )
        assertEquals("play", scanner.highlightedId())
        scanner.tick(nowMillis = 1_000)
        assertEquals("quit", scanner.highlightedId())
        scanner.tick(nowMillis = 2_000)
        assertEquals("play", scanner.highlightedId())
        // Select first group, then step to second item, then select it.
        assertNull(scanner.press(nowMillis = 2_100))
        scanner.advance()
        assertEquals("settings", scanner.highlightedId())
        assertEquals("settings", scanner.press(nowMillis = 2_200))
        scanner.back()
        assertEquals(SwitchScanner.Phase.GROUP, scanner.phase)

        val dwell = DwellClicker(dwellMillis = 900)
        assertNull(dwell.update("play", 100f, 100f, nowMillis = 0))
        assertTrue(dwell.progress(nowMillis = 450) in 0.4f..0.6f)
        assertEquals("play", dwell.update("play", 102f, 101f, nowMillis = 950))
        // Moving away resets.
        dwell.update(null, 0f, 0f, nowMillis = 1_000)
        assertEquals(0f, dwell.progress(nowMillis = 1_100))
    }

    @Test
    public fun readabilityAudit() {
        val issues =
            Readability.auditTextBlock(
                text = "x".repeat(100),
                fontSizeSp = 10f,
                lineHeightRatio = 1.1f,
            )
        assertEquals(3, issues.size)
        assertTrue(Readability.readingEase("El gato duerme. El perro corre.") > 60)
    }
}

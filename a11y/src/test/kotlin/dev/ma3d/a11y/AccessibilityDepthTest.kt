package dev.ma3d.a11y

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class AccessibilityDepthTest {
    @Test
    public fun subtitleTrackLookupCoverageAndAudit() {
        val track =
            SubtitleTrackModel(
                listOf(
                    SubtitleCueModel(2000L, 4000L, "We move at dawn.", speaker = "Mara"),
                    SubtitleCueModel(0L, 1500L, "door creaks", isSoundDescription = true),
                    SubtitleCueModel(4500L, 4700L, "This line is far too fast to read in time"),
                ),
            )
        assertEquals("door creaks", track.cueAt(500L)!!.text)
        assertEquals("[door creaks]", track.cueAt(500L)!!.displayText())
        assertEquals("Mara: We move at dawn.", track.cueAt(2500L)!!.displayText())
        assertNull(track.cueAt(4200L))
        assertEquals(2000L, track.nextCueAfter(1600L)!!.startMs)
        assertEquals(1500L + 2000L + 200L, track.coveredMs())
        val findings = track.audit().map { it.code }
        assertTrue("reading-too-fast" in findings)
        assertTrue("too-short" in findings)
        val shifted = track.shifted(1000L)
        assertEquals(1000L, shifted.cues.first().startMs)
        val overlapping =
            SubtitleTrackModel(
                listOf(
                    SubtitleCueModel(0L, 2000L, "first"),
                    SubtitleCueModel(1500L, 3000L, "second"),
                ),
            )
        assertTrue(overlapping.audit().any { it.code == "overlaps-previous" })
        assertEquals(3000L, overlapping.coveredMs(), "overlap counted once")
    }

    @Test
    public fun contrastRatiosMatchWcag() {
        assertEquals(21.0, RgbColor.BLACK.contrastRatio(RgbColor.WHITE), 0.01)
        assertEquals(1.0, RgbColor.WHITE.contrastRatio(RgbColor.WHITE), 0.001)
        val grey = RgbColor(0x77, 0x77, 0x77)
        assertTrue(grey.contrastRatio(RgbColor.WHITE) in 4.4..4.6, "classic #777 on white")
        assertTrue(RgbColor.BLACK.meetsWcagAaa(RgbColor.WHITE))
        assertFalse(grey.meetsWcagAa(RgbColor.WHITE))
        assertTrue(grey.meetsWcagAa(RgbColor.WHITE, largeText = true))
        val mid = RgbColor.BLACK.blend(RgbColor.WHITE, 0.5)
        assertTrue(mid.red in 180..195, "linear blend midpoint is brighter than 128: ${mid.red}")
    }

    @Test
    public fun colorVisionSimulationFlagsUnsafePairs() {
        val red = RgbColor(200, 30, 30)
        val green = RgbColor(30, 160, 30)
        val deuteranopiaDistance = ColorVisionSimulation.simulatedDistance(red, green, VisionDeficiency.DEUTERANOPIA)
        val normalDistance = ColorVisionSimulation.simulatedDistance(red, green, VisionDeficiency.ACHROMATOPSIA)
        assertTrue(deuteranopiaDistance < 120.0)
        assertTrue(normalDistance >= 0.0)
        val blue = RgbColor(30, 60, 220)
        val yellow = RgbColor(240, 220, 40)
        assertTrue(ColorVisionSimulation.pairIsSafe(blue, yellow, threshold = 50.0))
        val greyA = RgbColor(120, 120, 120)
        val greyB = RgbColor(130, 130, 130)
        assertFalse(ColorVisionSimulation.pairIsSafe(greyA, greyB))
        val simulated = ColorVisionSimulation.simulate(RgbColor.WHITE, VisionDeficiency.PROTANOPIA)
        assertEquals(RgbColor.WHITE, simulated, "white stays white")
    }

    @Test
    public fun switchScannerGroupThenItem() {
        val scanner = SwitchScannerModel(scanIntervalMs = 1000L)
        scanner.start(
            listOf(
                listOf(ScanItem(1, "Play"), ScanItem(2, "Settings")),
                listOf(ScanItem(3, "Quit")),
            ),
        )
        assertEquals(0, scanner.highlightedGroup())
        assertFalse(scanner.tick(0L))
        assertFalse(scanner.tick(500L))
        assertTrue(scanner.tick(1000L))
        assertEquals(1, scanner.highlightedGroup())
        assertTrue(scanner.tick(2000L))
        assertEquals(0, scanner.highlightedGroup(), "scan wraps")
        assertNull(scanner.press(), "group press enters item phase")
        assertTrue(scanner.inItemPhase)
        assertEquals(1, scanner.highlightedItem()!!.id)
        assertTrue(scanner.tick(3000L))
        assertEquals(2, scanner.highlightedItem()!!.id)
        assertEquals(2, scanner.press())
        assertFalse(scanner.scanning)
        assertEquals(2, scanner.selectedId)
    }

    @Test
    public fun switchScannerSkipsDisabledAndBacksOut() {
        val scanner = SwitchScannerModel(scanIntervalMs = 100L)
        scanner.start(listOf(listOf(ScanItem(1, "A", enabled = false), ScanItem(2, "B"))))
        scanner.press()
        assertEquals(2, scanner.highlightedItem()!!.id, "disabled items are skipped")
        scanner.back()
        assertFalse(scanner.inItemPhase)
        scanner.back()
        assertFalse(scanner.scanning)
    }

    @Test
    public fun dwellClickerActivatesAfterRest() {
        val dwell = DwellClickerModel(dwellMs = 800L, radiusPx = 24f)
        assertNull(dwell.onPointer(7, 100f, 100f, nowMs = 0L))
        assertNull(dwell.onPointer(7, 104f, 102f, nowMs = 400L))
        assertEquals(0.5f, dwell.progress(400L), 0.01f)
        assertEquals(7, dwell.onPointer(7, 105f, 103f, nowMs = 810L))
        assertEquals(1, dwell.activations)
        assertNull(dwell.onPointer(8, 300f, 300f, nowMs = 900L))
        assertNull(dwell.onPointer(-1, 0f, 0f, nowMs = 1000L), "leaving cancels")
        assertEquals(-1, dwell.currentTarget())
        assertEquals(0f, dwell.progress(2000L), 0.001f)
    }

    @Test
    public fun speechComposerVerbosityLevels() {
        val element =
            SpeechElement(
                label = "Music volume",
                role = "slider",
                value = "70 percent",
                hint = "Use left and right to adjust",
                positionInSet = 3,
                setSize = 8,
            )
        assertEquals("Music volume", SpeechComposer.compose(element, SpeechVerbosity.TERSE))
        assertEquals(
            "Music volume, slider, 70 percent",
            SpeechComposer.compose(element, SpeechVerbosity.NORMAL),
        )
        val verbose = SpeechComposer.compose(element, SpeechVerbosity.VERBOSE)
        assertTrue(verbose.contains("3 of 8"))
        assertTrue(verbose.contains("left and right"))
        val disabled = SpeechComposer.compose(element.copy(disabled = true), SpeechVerbosity.NORMAL)
        assertTrue(disabled.contains("disabled"))
        assertTrue(SpeechComposer.estimatedSpeechMs("one two three four") > 0L)
        assertEquals(0L, SpeechComposer.estimatedSpeechMs(""))
    }

    @Test
    public fun spatialFocusMovesInDirection() {
        val current = FocusRect(1, 100, 100, 200, 160)
        val right = FocusRect(2, 300, 100, 400, 160)
        val below = FocusRect(3, 100, 300, 200, 360)
        val diagonal = FocusRect(4, 300, 300, 400, 360)
        val all = listOf(current, right, below, diagonal)
        assertEquals(2, SpatialFocus.next(current, all, FocusDirectionModel.RIGHT)!!.id)
        assertEquals(3, SpatialFocus.next(current, all, FocusDirectionModel.DOWN)!!.id)
        assertNull(SpatialFocus.next(current, all, FocusDirectionModel.LEFT))
        assertNull(SpatialFocus.next(current, all, FocusDirectionModel.UP))
        val order = SpatialFocus.readingOrder(all).map { it.id }
        assertEquals(listOf(1, 2, 3, 4), order)
    }

    @Test
    public fun motionComfortScalesAndCapsFlash() {
        val comfort = MotionComfortModel.fullComfort()
        assertEquals(0f, comfort.scaledShake(2f), 0.001f)
        assertEquals(0f, comfort.scaledFovKick(6f), 0.001f)
        val (swing, rate) = comfort.clampedFlash(luminanceSwing = 0.9f, flashesPerSecond = 12f)
        assertTrue(swing <= 0.2f)
        assertTrue(rate <= 3f)
        val defaults = MotionComfortModel.defaults()
        val (rawSwing, rawRate) = defaults.clampedFlash(0.9f, 12f)
        assertEquals(0.9f, rawSwing, 0.001f)
        assertEquals(12f, rawRate, 0.001f)
        assertTrue(abs(defaults.scaledHeadBob(0.5f) - 0.5f) < 0.001f)
    }

    @Test
    public fun profilePresetsAndSerialisationRoundTrip() {
        val profile = AccessibilityProfile.lowVision().copy(colorVisionMode = VisionDeficiency.DEUTERANOPIA)
        val restored = AccessibilityProfile.fromMap(profile.toMap())
        assertEquals(profile.subtitleScalePercent, restored.subtitleScalePercent)
        assertEquals(profile.highContrastUi, restored.highContrastUi)
        assertEquals(VisionDeficiency.DEUTERANOPIA, restored.colorVisionMode)
        assertEquals(SpeechVerbosity.VERBOSE, restored.speechVerbosity)
        assertEquals(profile.textScalePercent, restored.textScalePercent)
        val hearing = AccessibilityProfile.deafOrHardOfHearing()
        assertTrue(hearing.soundDescriptions)
        assertTrue(hearing.speakerLabels)
        val motor = AccessibilityProfile.motor()
        assertTrue(motor.holdToToggle)
        assertEquals(0f, motor.motionComfort.shakeScale, 0.001f)
        val garbage = AccessibilityProfile.fromMap(mapOf("subtitleScale" to "banana", "verbosity" to "LOUD"))
        assertEquals(100, garbage.subtitleScalePercent)
        assertEquals(SpeechVerbosity.NORMAL, garbage.speechVerbosity)
    }
}

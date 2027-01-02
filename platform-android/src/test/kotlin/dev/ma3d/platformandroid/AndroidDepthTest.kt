package dev.ma3d.platformandroid

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class AndroidDepthTest {
    private fun resumedReducer(): GameActivityReducer {
        val reducer = GameActivityReducer()
        reducer.onEvent(GameActivityEvent.CREATED)
        reducer.onEvent(GameActivityEvent.STARTED)
        reducer.onEvent(GameActivityEvent.RESUMED)
        reducer.onEvent(GameActivityEvent.WINDOW_FOCUS_GAINED)
        reducer.onEvent(GameActivityEvent.SURFACE_CREATED, 2400, 1080)
        return reducer
    }

    @Test
    public fun reducerRendersOnlyWhenResumedFocusedWithSurface() {
        val reducer = resumedReducer()
        val directive = reducer.directive()
        assertTrue(directive.shouldRender)
        assertTrue(directive.shouldSimulate)
        assertTrue(directive.inputEnabled)
        assertEquals(2400.0 / 1080.0, reducer.surfaceAspectRatio(), 1e-9)
        val unfocused = reducer.onEvent(GameActivityEvent.WINDOW_FOCUS_LOST)
        assertFalse(unfocused.shouldRender, "multi-window focus loss pauses rendering")
        assertFalse(unfocused.shouldSimulate)
        assertTrue(unfocused.shouldSaveState)
        reducer.onEvent(GameActivityEvent.WINDOW_FOCUS_GAINED)
        val surfaceGone = reducer.onEvent(GameActivityEvent.SURFACE_DESTROYED)
        assertFalse(surfaceGone.shouldRender)
        assertTrue(surfaceGone.shouldReleaseGpuResources)
        assertTrue(surfaceGone.shouldSimulate, "simulation survives surface loss")
    }

    @Test
    public fun reducerHandlesPauseTrimAndDestroy() {
        val reducer = resumedReducer()
        val paused = reducer.onEvent(GameActivityEvent.PAUSED)
        assertTrue(paused.shouldSaveState)
        assertFalse(paused.shouldRender)
        val trim = reducer.onEvent(GameActivityEvent.TRIM_MEMORY_CRITICAL)
        assertTrue(trim.shouldShedCaches)
        assertTrue(trim.shouldSaveState)
        reducer.onEvent(GameActivityEvent.CONFIG_CHANGED)
        assertEquals(1, reducer.configChangeCount)
        reducer.onEvent(GameActivityEvent.STOPPED)
        val destroyed = reducer.onEvent(GameActivityEvent.DESTROYED)
        assertTrue(reducer.destroyed)
        assertTrue(destroyed.shouldReleaseGpuResources)
        reducer.onEvent(GameActivityEvent.RESUMED)
        assertTrue(reducer.illegalEventCount >= 1, "events after destroy are counted, not crashed")
    }

    @Test
    public fun reducerCountsIllegalSequences() {
        val reducer = GameActivityReducer()
        reducer.onEvent(GameActivityEvent.RESUMED)
        assertTrue(reducer.illegalEventCount >= 1)
        assertFalse(reducer.directive().shouldRender)
        reducer.onEvent(GameActivityEvent.CREATED)
        reducer.onEvent(GameActivityEvent.CREATED)
        assertTrue(reducer.illegalEventCount >= 2)
    }

    @Test
    public fun coalescerKeepsNewestAndEstimatesVelocity() {
        val coalescer = InputBatchCoalescer()
        for (step in 0..10) {
            assertTrue(
                coalescer.offer(
                    PointerSample(1, xPx = step * 10f, yPx = 0f, eventTimeMs = step * 10L, historical = step < 10),
                ),
            )
        }
        assertEquals(100f, coalescer.latestSample(1)!!.xPx)
        val (vx, vy) = coalescer.velocityPxPerSecond(1)
        assertEquals(1000f, vx, 1f)
        assertEquals(0f, vy, 0.01f)
        assertFalse(coalescer.offer(PointerSample(1, 0f, 0f, eventTimeMs = 50L)), "out of order dropped")
        assertEquals(1L, coalescer.droppedOutOfOrder)
        assertFalse(coalescer.offer(PointerSample(1, 100f, 0f, eventTimeMs = 100L)), "exact duplicate dropped")
        assertEquals(1L, coalescer.droppedDuplicates)
        coalescer.release(1)
        assertNull(coalescer.latestSample(1))
        assertTrue(coalescer.activePointers().isEmpty())
    }

    @Test
    public fun stickShapingDeadzoneCurveAndDirection() {
        val shaping = StickShaping(deadzone = 0.15f, exponent = 1f)
        assertEquals(0f to 0f, shaping.shape(0.1f, 0.05f))
        val (x, y) = shaping.shape(1f, 0f)
        assertEquals(1f, x, 0.001f)
        assertEquals(0f, y, 0.001f)
        val diagonal = shaping.shape(0.7071f, 0.7071f)
        val magnitude = kotlin.math.sqrt(diagonal.first * diagonal.first + diagonal.second * diagonal.second)
        assertTrue(abs(magnitude - 1f) < 0.01f, "full diagonal stays unit: $magnitude")
        assertEquals(diagonal.first, diagonal.second, 0.001f)
        val curved = StickShaping(deadzone = 0f, exponent = 2f)
        assertTrue(curved.shapeAxis(0.5f) < 0.3f, "quadratic curve softens centre")
        assertEquals(-curved.shapeAxis(0.5f), curved.shapeAxis(-0.5f), 0.001f)
        val anti = StickShaping(deadzone = 0.2f, antiDeadzone = 0.25f, exponent = 1f)
        assertTrue(anti.shapeAxis(0.21f) >= 0.25f, "anti-deadzone jumps past game deadzone")
    }

    @Test
    public fun chordDetectorFiresOncePerHold() {
        val detector = ChordDetector(listOf(KeyChord("dash", setOf(10, 11), windowMs = 100L)))
        assertTrue(detector.onKeyDown(10, 0L).isEmpty())
        assertEquals(listOf("dash"), detector.onKeyDown(11, 80L))
        assertTrue(detector.onKeyDown(11, 90L).isEmpty(), "held chord does not refire")
        detector.onKeyUp(10)
        detector.onKeyUp(11)
        assertTrue(detector.pressedKeys().isEmpty())
        detector.onKeyDown(10, 1000L)
        assertTrue(detector.onKeyDown(11, 1300L).isEmpty(), "stale partial chord expires")
    }

    private fun sampleTree(): TalkBackNodeModel =
        TalkBackNodeModel(
            id = 0,
            kind = SemanticsKind.CONTAINER,
            label = "",
            leftPx = 0,
            topPx = 0,
            rightPx = 1080,
            bottomPx = 2400,
            children =
                listOf(
                    TalkBackNodeModel(1, SemanticsKind.HEADING, "Settings", 40, 40, 600, 140),
                    TalkBackNodeModel(2, SemanticsKind.BUTTON, "Play", 40, 200, 520, 360, clickable = true),
                    TalkBackNodeModel(3, SemanticsKind.BUTTON, "Quit", 560, 200, 1040, 360, clickable = true),
                    TalkBackNodeModel(4, SemanticsKind.SLIDER, "Music volume", 40, 420, 1040, 560, clickable = true, valuePercent = 70),
                    TalkBackNodeModel(5, SemanticsKind.TOGGLE, "Subtitles", 40, 620, 1040, 760, clickable = true, checked = true),
                ),
        )

    @Test
    public fun talkBackTraversalReadingOrderAndRtl() {
        val order = TalkBackTree.traversalOrder(sampleTree()).map { it.id }
        assertEquals(listOf(1, 2, 3, 4, 5), order)
        val rtl = TalkBackTree.traversalOrder(sampleTree(), rightToLeft = true).map { it.id }
        assertEquals(listOf(1, 3, 2, 4, 5), rtl, "RTL mirrors inside the row only")
        assertEquals(3, TalkBackTree.nextFocus(sampleTree(), currentId = 2))
        assertEquals(1, TalkBackTree.nextFocus(sampleTree(), currentId = 5), "focus wraps")
        assertEquals(5, TalkBackTree.nextFocus(sampleTree(), currentId = 1, forward = false))
        val slider = TalkBackTree.flatten(sampleTree()).first { it.id == 4 }
        assertEquals("Music volume, slider, 70 percent", slider.spokenDescription())
        val toggle = TalkBackTree.flatten(sampleTree()).first { it.id == 5 }
        assertTrue(toggle.spokenDescription().contains("checked"))
    }

    @Test
    public fun talkBackAuditFindsProblems() {
        assertTrue(TalkBackTree.audit(sampleTree(), densityDpi = 420).isEmpty())
        val bad =
            TalkBackNodeModel(
                id = 0,
                kind = SemanticsKind.CONTAINER,
                label = "",
                leftPx = 0,
                topPx = 0,
                rightPx = 500,
                bottomPx = 500,
                children =
                    listOf(
                        TalkBackNodeModel(1, SemanticsKind.BUTTON, "", 0, 0, 40, 40, clickable = true),
                        TalkBackNodeModel(1, SemanticsKind.SLIDER, "Volume", 0, 100, 400, 300, clickable = true),
                        TalkBackNodeModel(2, SemanticsKind.TOGGLE, "Mute", 0, 320, 400, 480, clickable = true),
                    ),
            )
        val findings = TalkBackTree.audit(bad, densityDpi = 160)
        assertTrue("missing-label:1" in findings)
        assertTrue("small-target:1" in findings)
        assertTrue("duplicate-id:1" in findings)
        assertTrue("slider-without-value:1" in findings)
        assertTrue("toggle-without-state:2" in findings)
    }

    @Test
    public fun frameGovernorDowngradesFastUpgradesSlow() {
        val governor = FrameBudgetGovernor(upgradeStreakRequired = 10)
        assertEquals(120, governor.current.targetFps)
        val severe = governor.update(ThermalHeadroom.SEVERE)
        assertEquals(30, severe.targetFps)
        assertFalse(severe.shadowsEnabled)
        assertEquals(1, governor.downgradeCount)
        repeat(9) { governor.update(ThermalHeadroom.NONE) }
        assertEquals(30, governor.current.targetFps, "no instant upgrade")
        governor.update(ThermalHeadroom.NONE)
        assertEquals(120, governor.current.targetFps)
        assertEquals(1, governor.upgradeCount)
        val saver = governor.update(ThermalHeadroom.NONE, batterySaver = true)
        assertEquals(30, saver.targetFps)
        val lowBattery =
            FrameBudgetGovernor().update(
                ThermalHeadroom.NONE,
                batterySaver = false,
                charging = false,
                batteryPercent = 10,
            )
        assertEquals(30, lowBattery.targetFps)
        val chargingLow =
            FrameBudgetGovernor().update(
                ThermalHeadroom.NONE,
                batterySaver = false,
                charging = true,
                batteryPercent = 10,
            )
        assertEquals(120, chargingLow.targetFps, "charging overrides low battery cap")
    }

    @Test
    public fun savedStateBundleRoundTripsAndRejectsCorruption() {
        val entries = mapOf("level" to "emberfall-3", "nombre" to "Emanuel ñ", "empty" to "")
        val encoded = SavedStateBundle.encode(entries)
        assertEquals(entries, SavedStateBundle.decode(encoded))
        val corrupted = encoded.copyOf()
        corrupted[20] = (corrupted[20] + 1).toByte()
        assertNull(SavedStateBundle.decode(corrupted), "CRC must catch corruption")
        assertNull(SavedStateBundle.decode(ByteArray(4)))
        assertNull(SavedStateBundle.decode(ByteArray(64)))
        assertEquals(emptyMap(), SavedStateBundle.decode(SavedStateBundle.encode(emptyMap())))
        assertEquals(SavedStateBundle.crc32("123456789".toByteArray()), -873187034)
    }

    @Test
    public fun safeAreaRespectsInsetsAndMargin() {
        val area =
            SafeAreaPolicyDepth.compute(
                windowWidthPx = 2400,
                windowHeightPx = 1080,
                insetLeftPx = 120,
                insetTopPx = 0,
                insetRightPx = 0,
                insetBottomPx = 60,
                extraMarginPx = 16,
            )
        assertEquals(136, area.leftPx)
        assertEquals(1020 - 16, area.bottomPx)
        assertTrue(area.isUsable)
        assertTrue(area.contains(200, 200))
        assertFalse(area.contains(10, 200))
        assertTrue(SafeAreaPolicyDepth.fits(area, 200, 200, 400, 100))
        assertFalse(SafeAreaPolicyDepth.fits(area, 2000, 200, 600, 100))
        val degenerate = SafeAreaPolicyDepth.compute(100, 100, 80, 80, 80, 80)
        assertFalse(degenerate.isUsable)
    }
}

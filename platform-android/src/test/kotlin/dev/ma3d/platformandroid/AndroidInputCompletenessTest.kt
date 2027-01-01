package dev.ma3d.platformandroid

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class AndroidInputCompletenessTest {
    @Test
    public fun toolTypesDecode() {
        assertEquals(PointerToolKind.FINGER, PointerToolKind.fromAndroidToolType(1))
        assertEquals(PointerToolKind.STYLUS, PointerToolKind.fromAndroidToolType(2))
        assertEquals(PointerToolKind.ERASER, PointerToolKind.fromAndroidToolType(4))
        assertEquals(PointerToolKind.UNKNOWN, PointerToolKind.fromAndroidToolType(99))
        assertTrue(PointerToolKind.STYLUS.reportsStylusData)
        assertFalse(PointerToolKind.FINGER.reportsStylusData)
    }

    @Test
    public fun sourceMasksDecodeComposites() {
        val gamepad =
            AndroidSourceMasks.decode(
                AndroidSourceMasks.SOURCE_GAMEPAD or AndroidSourceMasks.SOURCE_JOYSTICK,
            )
        assertTrue(gamepad.isGamepad)
        assertTrue(gamepad.isJoystick)
        assertEquals("gamepad", gamepad.family)

        val stylus = AndroidSourceMasks.decode(AndroidSourceMasks.SOURCE_STYLUS)
        assertTrue(stylus.isStylus)
        assertEquals("stylus", stylus.family)

        val keyboard = AndroidSourceMasks.decode(AndroidSourceMasks.SOURCE_KEYBOARD)
        assertTrue(keyboard.isKeyboard)
        assertFalse(keyboard.isGamepad)
        assertEquals("unknown", AndroidSourceMasks.decode(0).family)
        assertTrue(AndroidSourceMasks.decode(AndroidSourceMasks.SOURCE_MOUSE_RELATIVE).isMouse)
    }

    @Test
    public fun axisRangeAppliesFlatDeadZone() {
        val stick = AxisRange(min = -1f, max = 1f, flat = 0.1f, fuzz = 0.01f)
        assertEquals(0f, stick.normalize(0.05f))
        assertEquals(0f, stick.normalize(-0.1f))
        assertEquals(1f, stick.normalize(1f))
        assertEquals(-1f, stick.normalize(-1f))
        assertTrue(abs(stick.normalize(0.55f) - 0.5f) < 0.001f)

        val trigger = AxisRange(min = 0f, max = 1f, flat = 0.05f)
        assertTrue(trigger.restsAtMin)
        assertEquals(0f, trigger.normalize(0.03f))
        assertEquals(1f, trigger.normalize(1f))
        assertTrue(abs(trigger.normalize(0.525f) - 0.5f) < 0.001f)
    }

    @Test
    public fun axisDenoiseHoldsInsideFuzzAndQuantizes() {
        val axis = AxisRange(min = -1f, max = 1f, fuzz = 0.02f, resolution = 0.05f)
        assertEquals(0.5f, axis.denoise(0.51f, previous = 0.5f))
        assertTrue(abs(axis.denoise(0.57f, previous = 0.5f) - 0.55f) < 0.001f)
    }

    @Test
    public fun calibratorLearnsExtremesAndRest() {
        val calibrator = AxisCalibrator()
        assertEquals(0.5f, calibrator.apply(0.5f))
        repeat(10) { calibrator.observeRest(0.04f) }
        calibrator.observeExtreme(0.84f)
        calibrator.observeExtreme(-0.76f)
        assertEquals(0f, calibrator.apply(0.04f))
        assertEquals(1f, calibrator.apply(0.84f))
        assertEquals(-1f, calibrator.apply(-0.76f))
        assertTrue(calibrator.apply(0.44f) > 0.4f)
        calibrator.reset()
        assertFalse(calibrator.hasExtremes)
    }

    @Test
    public fun triggerButtonHysteresisPreventsChatter() {
        val trigger = TriggerButton()
        assertFalse(trigger.update(0.5f))
        assertTrue(trigger.update(0.6f))
        assertFalse(trigger.update(0.45f))
        assertTrue(trigger.isPressed)
        assertFalse(trigger.update(0.3f))
        assertFalse(trigger.isPressed)
        assertTrue(trigger.update(0.9f))
    }

    @Test
    public fun stylusTranslationShapesPressureAndBrush() {
        val reading =
            StylusTranslator.translate(
                tool = PointerToolKind.STYLUS,
                x = 10f,
                y = 20f,
                rawPressure = 0.25f,
                tiltRadians = 0.6f,
                orientationRadians = 0f,
                hoverDistance = 0f,
            )
        assertTrue(reading.pressure > 0.25f, "soft curve lifts low pressure: ${reading.pressure}")
        assertFalse(reading.isHovering)
        val direction = reading.brushDirection()
        assertTrue(abs(direction.first) < 0.001f && direction.second == -1f)
        assertTrue(reading.brushScale() > reading.pressure)

        val hover =
            StylusTranslator.translate(PointerToolKind.ERASER, 0f, 0f, 0f, 0f, 0f, hoverDistance = 5f)
        assertTrue(hover.isHovering)
        assertTrue(hover.isEraser)
        assertEquals(0f, hover.pressure)
    }

    @Test
    public fun metaStateDecodesChordsAndCase() {
        val modifiers =
            AndroidMetaState.decode(
                AndroidMetaState.META_CTRL_ON or AndroidMetaState.META_SHIFT_ON or
                    AndroidMetaState.META_CAPS_LOCK_ON,
            )
        assertTrue(modifiers.ctrl && modifiers.shift && modifiers.capsLock)
        assertEquals("ctrl+shift", modifiers.chordPrefix())
        assertFalse(AndroidMetaState.isUppercase(modifiers))
        assertTrue(
            AndroidMetaState.isUppercase(
                AndroidMetaState.decode(AndroidMetaState.META_CAPS_LOCK_ON),
            ),
        )
        assertEquals("", AndroidMetaState.decode(0).chordPrefix())
    }

    @Test
    public fun keyRepeatTiming() {
        val policy = KeyRepeatPolicy(initialDelayMillis = 400L, intervalMillis = 50L)
        assertEquals(0, policy.repeatsDue(downAtMillis = 0L, nowMillis = 399L, alreadyFired = 0))
        assertEquals(1, policy.repeatsDue(0L, 400L, alreadyFired = 0))
        assertEquals(3, policy.repeatsDue(0L, 500L, alreadyFired = 0))
        assertEquals(1, policy.repeatsDue(0L, 500L, alreadyFired = 2))
        assertEquals(0, policy.repeatsDue(0L, 500L, alreadyFired = 9))
    }

    @Test
    public fun wheelAccumulatesFractionalNotches() {
        val wheel = WheelAccumulator()
        assertEquals(0 to 0, wheel.add(0f, 0.4f))
        assertEquals(0 to 1, wheel.add(0f, 0.4f).let { wheel.add(0f, 0.4f) })
        assertEquals(0 to -1, wheel.add(0f, -1.2f))
        wheel.reset()
        assertEquals(0f to 0f, wheel.remainder())
    }

    @Test
    public fun mouseCaptureClampsGlitches() {
        val capture = MouseCaptureModel(sensitivity = 2f, invertY = true, maxDeltaPerEvent = 100f)
        val applied = capture.apply(10_000f, 10f)
        assertEquals(200f, applied.first)
        assertEquals(-20f, applied.second)
        assertEquals(200.0 to -20.0, capture.totals())
    }

    @Test
    public fun predictiveBackCommitRulesAndPreview() {
        val model = PredictiveBackModel()
        assertFalse(model.onEnded(velocityPxPerSecond = 5000f))
        model.onStarted(BackGestureEdge.LEFT)
        model.onProgressed(0.2f)
        assertTrue(model.previewScale() < 1f)
        assertTrue(model.previewTranslationFraction() > 0f)
        assertFalse(model.onEnded(velocityPxPerSecond = 100f))

        model.onStarted(BackGestureEdge.RIGHT)
        model.onProgressed(0.2f)
        assertTrue(model.previewTranslationFraction() < 0f)
        assertTrue(model.onEnded(velocityPxPerSecond = 1500f), "fast fling commits")

        model.onStarted(BackGestureEdge.LEFT)
        model.onProgressed(0.9f)
        assertTrue(model.onEnded(velocityPxPerSecond = 0f), "deep swipe commits")
        assertFalse(model.isActive)
    }

    @Test
    public fun sensorBatchPlannerRespectsFifo() {
        val gameplay = SensorBatchPlanner.gameplayGyro(fifoCapacity = 100)
        assertEquals(5000, gameplay.samplingPeriodMicros)
        assertEquals(0, gameplay.maxReportLatencyMicros)
        assertEquals(1, gameplay.expectedBatchSize)

        val idle = SensorBatchPlanner.idleMotion(fifoCapacity = 100)
        assertEquals(20_000, idle.samplingPeriodMicros)
        assertEquals(10, idle.expectedBatchSize)
        assertTrue(idle.fitsFifo)

        val tinyFifo = SensorBatchPlanner.plan(rateHz = 50, maxLatencyMillis = 200, fifoCapacity = 4)
        assertEquals(4, tinyFifo.expectedBatchSize)
        assertEquals(80_000, tinyFifo.maxReportLatencyMicros)
        assertTrue(tinyFifo.fitsFifo)

        val noBatching = SensorBatchPlanner.plan(rateHz = 100, maxLatencyMillis = 200, fifoCapacity = 0)
        assertEquals(0, noBatching.maxReportLatencyMicros)
    }

    @Test
    public fun tapSequenceDisambiguation() {
        val detector = TapSequenceDetector(TouchThresholds.forDensity(2f))
        detector.onDown(100f, 100f, nowMillis = 0L)
        assertEquals(TapOutcome.SINGLE_TAP_PENDING, detector.onUp(100f, 100f, nowMillis = 80L))
        detector.onDown(105f, 100f, nowMillis = 200L)
        assertEquals(TapOutcome.DOUBLE_TAP, detector.onUp(105f, 100f, nowMillis = 280L))

        detector.onDown(0f, 0f, nowMillis = 1000L)
        assertEquals(TapOutcome.IGNORED, detector.onTick(nowMillis = 1200L))
        assertEquals(TapOutcome.LONG_PRESS, detector.onTick(nowMillis = 1450L))
        assertEquals(TapOutcome.IGNORED, detector.onUp(0f, 0f, nowMillis = 1500L))

        detector.onDown(0f, 0f, nowMillis = 2000L)
        assertEquals(TapOutcome.DRAG_STARTED, detector.onMove(100f, 0f, nowMillis = 2050L))
        assertEquals(TapOutcome.IGNORED, detector.onUp(100f, 0f, nowMillis = 2100L))

        // A far-away second tap is a new single tap, not a double tap.
        detector.onDown(0f, 0f, nowMillis = 3000L)
        assertEquals(TapOutcome.SINGLE_TAP_PENDING, detector.onUp(0f, 0f, nowMillis = 3080L))
        detector.onDown(900f, 900f, nowMillis = 3200L)
        assertEquals(TapOutcome.SINGLE_TAP_PENDING, detector.onUp(900f, 900f, nowMillis = 3280L))
    }
}

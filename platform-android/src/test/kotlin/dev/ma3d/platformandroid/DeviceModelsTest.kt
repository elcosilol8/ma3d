package dev.ma3d.platformandroid

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class DeviceModelsTest {
    @Test
    public fun gestureRecognition() {
        val recognizer = GestureRecognizer()
        recognizer.onEvent(TouchEvent(0, TouchAction.DOWN, 100f, 100f), timeMs = 0)
        val tap = recognizer.onEvent(TouchEvent(0, TouchAction.UP, 102f, 101f), timeMs = 100)
        assertEquals(GestureKind.TAP, tap?.kind)

        recognizer.onEvent(TouchEvent(0, TouchAction.DOWN, 100f, 100f), timeMs = 200)
        val doubleTap = recognizer.onEvent(TouchEvent(0, TouchAction.UP, 100f, 100f), timeMs = 300)
        assertEquals(GestureKind.DOUBLE_TAP, doubleTap?.kind)

        recognizer.onEvent(TouchEvent(0, TouchAction.DOWN, 0f, 100f), timeMs = 1000)
        val swipe = recognizer.onEvent(TouchEvent(0, TouchAction.UP, 200f, 105f), timeMs = 1150)
        assertEquals(GestureKind.SWIPE_RIGHT, swipe?.kind)

        recognizer.onEvent(TouchEvent(0, TouchAction.DOWN, 50f, 50f), timeMs = 2000)
        val longPress = recognizer.onEvent(TouchEvent(0, TouchAction.MOVE, 52f, 51f), timeMs = 2600)
        assertEquals(GestureKind.LONG_PRESS, longPress?.kind)
        recognizer.onEvent(TouchEvent(0, TouchAction.UP, 52f, 51f), timeMs = 2700)
    }

    @Test
    public fun pinchGesture() {
        val recognizer = GestureRecognizer()
        recognizer.onEvent(TouchEvent(0, TouchAction.DOWN, 100f, 100f), timeMs = 0)
        recognizer.onEvent(TouchEvent(1, TouchAction.DOWN, 200f, 100f), timeMs = 10)
        val pinch = recognizer.onEvent(TouchEvent(1, TouchAction.MOVE, 300f, 100f), timeMs = 50)
        assertEquals(GestureKind.PINCH, pinch?.kind)
        assertTrue((pinch?.scaleFactor ?: 1f) > 1.5f)
    }

    @Test
    public fun displayMetrics() {
        val display =
            DisplayMetricsModel(
                widthPixels = 1080,
                heightPixels = 2400,
                densityDpi = 420,
                insetTopPx = 80,
                insetBottomPx = 40,
            )
        assertEquals("xxhdpi", display.densityBucket())
        assertEquals(2280, display.safeHeightPx)
        assertTrue(!display.isLandscape)
        assertEquals(48f * display.density, display.dpToPx(48f), 1e-4f)
    }

    @Test
    public fun adaptiveQualityThrottles() {
        val controller = AdaptiveQualityController()
        val hot = BatteryState(levelPercent = 50, charging = false, thermalState = ThermalState.SEVERE)
        repeat(120) { controller.recordFrame(33.0, hot) }
        assertEquals(30, controller.targetFps)
        assertTrue(controller.renderScale <= 0.7f, "scale: ${controller.renderScale}")
        val (width, _) = controller.scaledResolution(1080, 2400)
        assertTrue(width < 1080)
    }

    @Test
    public fun orientationFusionAndGamepad() {
        val fusion = OrientationFusion(gyroWeight = 0.9f)
        repeat(100) {
            fusion.update(
                dtSeconds = 0.01f,
                gyroRadPerSec = Triple(0f, 0f, 0.1f),
                accel = Triple(0f, 0f, 9.81f),
            )
        }
        assertTrue(abs(fusion.pitchRadians) < 0.05f)
        assertTrue(fusion.yawRadians > 0.05f)

        val gamepad = GamepadModel(deadzone = 0.2f)
        gamepad.setAxis(0, 0.1f)
        assertEquals(0f, gamepad.axis(0))
        gamepad.setAxis(0, 1f)
        assertEquals(1f, gamepad.axis(0), 1e-6f)
        gamepad.setAxis(1, 0f)
        val (stickX, stickY) = gamepad.leftStick()
        assertTrue(stickX > 0.9f && stickY == 0f)
        gamepad.setButton(0, true)
        assertTrue(gamepad.isPressed(0))
    }
}

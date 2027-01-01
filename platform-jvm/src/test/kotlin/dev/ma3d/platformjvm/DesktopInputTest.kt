package dev.ma3d.platformjvm

import dev.ma3d.kmp.ActionEvaluator
import dev.ma3d.kmp.InputBinding
import dev.ma3d.kmp.InputDeviceKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class DesktopInputTest {
    @Test
    public fun keyboardLabelsFollowLayoutPositionsStay() {
        // WASD positions on AZERTY read ZQSD on the plastic.
        assertEquals("Z", KeyboardPositions.label("key.w", KeyboardLayout.AZERTY_FR))
        assertEquals("Q", KeyboardPositions.label("key.a", KeyboardLayout.AZERTY_FR))
        assertEquals("W", KeyboardPositions.label("key.w", KeyboardLayout.QWERTY_US))
        assertEquals("Ñ", KeyboardPositions.label("key.semicolon", KeyboardLayout.QWERTY_ES))
        assertEquals("Z", KeyboardPositions.label("key.y", KeyboardLayout.QWERTZ_DE))
        val binding =
            InputBinding(
                InputDeviceKind.KEYBOARD,
                "key.w",
                modifiers = setOf("key.shift_left"),
            )
        assertEquals("Shift + Z", KeyboardPositions.describeBinding(binding, KeyboardLayout.AZERTY_FR))
        assertEquals("Shift + W", KeyboardPositions.describeBinding(binding, KeyboardLayout.QWERTY_US))
    }

    @Test
    public fun mouseSensitivityMath() {
        val mouse = MouseSettings(dpi = 800, sensitivity = 1f)
        val cm = mouse.cmPer360()
        assertTrue(cm in 50.0..56.0, "cm/360 at 800dpi sens1: $cm")
        val sensFor30 = mouse.sensitivityForCmPer360(30.0)
        val tuned = mouse.copy(sensitivity = sensFor30)
        assertEquals(30.0, tuned.cmPer360(), 0.5)
        val (yaw, pitch) = mouse.aimDeltaDegrees(dxCounts = 100f, dyCounts = -100f)
        assertTrue(yaw > 0 && pitch > 0, "mouse right/up turns right/up: $yaw,$pitch")
        val inverted = mouse.copy(invertY = true).aimDeltaDegrees(0f, -100f)
        assertTrue(inverted.second < 0)
        val accel = mouse.copy(accelerationEnabled = true)
        val slow = accel.aimDeltaDegrees(2f, 0f).first
        val fast = accel.aimDeltaDegrees(200f, 0f).first
        assertTrue(fast / 200f > slow / 2f, "acceleration increases per-count turn at speed")
    }

    @Test
    public fun windowPlacementAndMonitors() {
        val primary = MonitorModel("main", 2560, 1440, 144f, scaleFactor = 1.25f, isPrimary = true)
        val secondary =
            MonitorModel("side", 1920, 1080, 60f, xOffsetPixels = 2560)
        assertEquals(2048, primary.logicalWidth)
        val borderless = WindowPlacementPlanner.plan(WindowMode.BORDERLESS_FULLSCREEN, primary)
        assertEquals(2560, borderless.widthPixels)
        val windowed = WindowPlacementPlanner.plan(WindowMode.WINDOWED, secondary)
        assertTrue(windowed.xPixels >= 2560)
        assertEquals(
            "side",
            WindowPlacementPlanner.monitorAt(listOf(primary, secondary), 3000, 500)?.id,
        )
        val (renderW, renderH) = WindowPlacementPlanner.renderResolution(borderless, 0.5f)
        assertEquals(1280, renderW)
        assertEquals(720, renderH)
    }

    @Test
    public fun desktopTranslatorFeedsActions() {
        val translator = DesktopInputTranslator()
        translator.onKey("key.w", pressed = true)
        translator.onMouseButton(1, pressed = true)
        translator.onMouseMove(dxCounts = 50f, dyCounts = -25f)
        translator.onWheel(1f)
        val snapshot = translator.snapshot()
        assertEquals(0.5f, snapshot["mouse.axis_x"])
        assertEquals(0.25f, snapshot["mouse.axis_y"])
        val evaluator = ActionEvaluator(translator.defaultActionMap())
        val values = evaluator.evaluate(snapshot)
        assertTrue(values.getValue("move").axisY > 0.9f)
        assertTrue(values.getValue("fire").pressed)
        translator.endFrame()
        assertEquals(0f, translator.snapshot()["mouse.axis_x"])
        assertEquals(listOf("key.w", "mouse.left"), translator.pressedControls())
        translator.reset()
        assertTrue(translator.pressedControls().isEmpty())
        assertFalse(translator.snapshot().containsKey("key.w"))
    }
}

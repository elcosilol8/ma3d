package dev.ma3d.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

public class InputTest {
    private fun down(
        id: Int,
        x: Float,
        y: Float,
        time: Long,
    ): PointerEvent = PointerEvent(id, PointerPhase.DOWN, Vec2(x, y), time)

    private fun move(
        id: Int,
        x: Float,
        y: Float,
        time: Long,
    ): PointerEvent = PointerEvent(id, PointerPhase.MOVE, Vec2(x, y), time)

    private fun up(
        id: Int,
        x: Float,
        y: Float,
        time: Long,
    ): PointerEvent = PointerEvent(id, PointerPhase.UP, Vec2(x, y), time)

    @Test
    public fun tapRecognized() {
        val recognizer = GestureRecognizer()
        recognizer.onPointerEvent(down(0, 100f, 100f, 0L))
        val gestures = recognizer.onPointerEvent(up(0, 104f, 98f, 120L))
        assertEquals(1, gestures.size)
        assertTrue(gestures[0] is Gesture.Tap)
        assertFalse(recognizer.isTouching)
        assertNull(recognizer.primaryPosition())
    }

    @Test
    public fun slowPressIsNotTapButLongPressFiresOnce() {
        val recognizer = GestureRecognizer()
        recognizer.onPointerEvent(down(0, 100f, 100f, 0L))
        assertTrue(recognizer.onFrame(400L).isEmpty())
        val fired = recognizer.onFrame(600L)
        assertEquals(1, fired.size)
        assertTrue(fired[0] is Gesture.LongPress)
        assertTrue(recognizer.onFrame(900L).isEmpty())
        assertTrue(recognizer.onPointerEvent(up(0, 100f, 100f, 950L)).isEmpty())
    }

    @Test
    public fun dragReportsDeltas() {
        val recognizer = GestureRecognizer()
        recognizer.onPointerEvent(down(0, 0f, 0f, 0L))
        val gestures = recognizer.onPointerEvent(move(0, 30f, 40f, 16L))
        assertEquals(1, gestures.size)
        val drag = gestures[0] as Gesture.Drag
        assertEquals(Vec2(30f, 40f), drag.delta)
        assertEquals(Vec2(30f, 40f), recognizer.primaryPosition())
    }

    @Test
    public fun pinchScaleAndRotation() {
        val recognizer = GestureRecognizer()
        recognizer.onPointerEvent(down(0, 0f, 0f, 0L))
        recognizer.onPointerEvent(down(1, 100f, 0f, 10L))
        // Spread fingers apart: distance 100 -> 200, scale 2.
        val gestures = recognizer.onPointerEvent(move(1, 200f, 0f, 26L))
        assertEquals(1, gestures.size)
        val pinch = gestures[0] as Gesture.Pinch
        assertEquals(2f, pinch.scaleFactor, 0.001f)
        assertEquals(Vec2(100f, 0f), pinch.center)
        // Lifting one finger ends the gesture without a tap.
        assertTrue(recognizer.onPointerEvent(up(1, 200f, 0f, 40L)).isEmpty())
        assertTrue(recognizer.isTouching)
        recognizer.onPointerEvent(up(0, 0f, 0f, 50L))
        assertFalse(recognizer.isTouching)
    }

    @Test
    public fun swipeDirectionAndVelocity() {
        val recognizer = GestureRecognizer()
        recognizer.onPointerEvent(down(0, 0f, 100f, 0L))
        recognizer.onPointerEvent(move(0, 150f, 105f, 50L))
        val gestures = recognizer.onPointerEvent(up(0, 300f, 110f, 100L))
        assertEquals(1, gestures.size)
        val swipe = gestures[0] as Gesture.Swipe
        assertEquals(SwipeDirection.RIGHT, swipe.direction)
        assertTrue(swipe.velocityPxPerSecond > 2000f)
    }

    @Test
    public fun cancelClearsPointers() {
        val recognizer = GestureRecognizer()
        recognizer.onPointerEvent(down(0, 0f, 0f, 0L))
        recognizer.onPointerEvent(down(1, 50f, 0f, 5L))
        recognizer.onPointerEvent(
            PointerEvent(0, PointerPhase.CANCEL, Vec2(0f, 0f), 10L),
        )
        assertFalse(recognizer.isTouching)
        assertTrue(recognizer.activePointers().isEmpty())
    }

    @Test
    public fun gamepadDeadZoneAndButtons() {
        val gamepad = GamepadState(deadZone = 0.2f)
        assertEquals(Vec2.ZERO, gamepad.applyDeadZone(Vec2(0.1f, 0f)))
        val full = gamepad.applyDeadZone(Vec2(1f, 0f))
        assertEquals(1f, full.x, 0.001f)
        val half = gamepad.applyDeadZone(Vec2(0.6f, 0f))
        assertEquals(0.5f, half.x, 0.001f)

        assertTrue(gamepad.setButton(GamepadButton.A, down = true))
        assertFalse(gamepad.setButton(GamepadButton.A, down = true))
        assertTrue(gamepad.isPressed(GamepadButton.A))
        gamepad.setSticks(Vec2(1f, 0f), Vec2(0f, 0f))
        gamepad.setTriggers(2f, -1f)
        assertEquals(1f, gamepad.leftTrigger, 0.001f)
        assertEquals(0f, gamepad.rightTrigger, 0.001f)
        gamepad.clear()
        assertFalse(gamepad.isPressed(GamepadButton.A))
        assertEquals(Vec2.ZERO, gamepad.leftStick)
    }
}

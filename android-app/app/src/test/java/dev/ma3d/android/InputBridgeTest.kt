package dev.ma3d.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

public class InputBridgeTest {
    @Test
    public fun velocityTrackerFitsConstantMotion() {
        val tracker = PointerVelocityTracker()
        // 100 px every 50 ms = 2000 px/s to the right.
        for (i in 0..4) {
            tracker.addSample(
                PointerSample(0, Vec2(i * 100f, 0f), timeMillis = i * 50L),
            )
        }
        val velocity = tracker.velocity(0)
        assertEquals(2000f, velocity.x, 1f)
        assertEquals(0f, velocity.y, 1f)
        assertEquals(Vec2.ZERO, tracker.velocity(99))
        tracker.clear(0)
        assertEquals(Vec2.ZERO, tracker.velocity(0))
    }

    @Test
    public fun multitouchCentroidSpreadAndRotation() {
        val state = MultitouchState()
        state.onDown(0, Vec2(0f, 0f))
        state.onDown(1, Vec2(100f, 0f))
        assertEquals(2, state.pointerCount)
        assertEquals(Vec2(50f, 0f), state.centroid())
        assertEquals(50f, state.spread(), 0.01f)
        assertEquals(0f, state.rotationRadians()!!, 0.01f)
        state.onMove(1, Vec2(200f, 0f))
        assertEquals(100f, state.spread(), 0.01f)
        assertEquals(2f, state.pinchScale(50f, 100f), 0.01f)
        state.onUp(1)
        assertEquals(0f, state.spread(), 0.01f)
        assertNull(state.rotationRadians())
    }

    @Test
    public fun gamepadMapperShapesSticksTriggersAndHat() {
        val mapper = GamepadAxisMapper()
        val shaped =
            mapper.shape(
                GamepadAxes(
                    leftX = 0.05f,
                    leftY = 0f,
                    rightX = 1f,
                    rightY = 0f,
                    leftTrigger = 1f,
                    rightTrigger = 0.02f,
                    hatX = -1f,
                    hatY = -1f,
                ),
            )
        assertEquals(Vec2.ZERO, shaped.leftStick)
        assertEquals(1f, shaped.rightStick.x, 0.01f)
        assertEquals(1f, shaped.leftTrigger, 0.01f)
        assertEquals(0f, shaped.rightTrigger, 0.01f)
        assertTrue(shaped.dpadLeft)
        assertTrue(shaped.dpadUp)
        assertFalse(shaped.dpadRight)
    }

    @Test
    public fun gyroFilterSmoothsAndSubtractsBias() {
        val filter = GyroFilter(timeConstantSeconds = 0.03f)
        filter.setBias(0.01f, 0f, 0f)
        assertTrue(filter.isStill(0.01f, 0f, 0f))
        assertFalse(filter.isStill(1f, 0f, 0f))
        val first = filter.filter(1.01f, 0f, 0f, dtSeconds = 0.005f)
        assertEquals(1f, first.first, 0.01f)
        // A step back to zero decays instead of snapping.
        val second = filter.filter(0.01f, 0f, 0f, dtSeconds = 0.005f)
        assertTrue(second.first in 0.5f..1f)
        filter.reset()
        val afterReset = filter.filter(0.01f, 0f, 0f, dtSeconds = 0.005f)
        assertEquals(0f, afterReset.first, 0.01f)
    }

    @Test
    public fun hapticsBridgeCompilesWaveforms() {
        val bridge = HapticsBridge()
        val confirm = bridge.waveform("confirm")
        assertNotNull(confirm)
        assertEquals(3, confirm!!.timingsMillis.size)
        assertEquals(0, confirm.amplitudes[1])
        assertTrue(confirm.amplitudes[0] in 1..255)
        assertEquals(80L, confirm.totalMillis)
        assertNull(bridge.waveform("unknown"))
        bridge.enabled = false
        assertNull(bridge.waveform("tap"))

        val noAmplitude = HapticsBridge(hasAmplitudeControl = false)
        val tap = noAmplitude.waveform("tap")
        assertNotNull(tap)
        assertEquals(255, tap!!.amplitudes[0])
    }

    @Test
    public fun inputBridgeAggregatesState() {
        val bridge = InputBridge()
        bridge.onPointerDown(PointerSample(0, Vec2(10f, 10f), 0L))
        bridge.onPointerSample(PointerSample(0, Vec2(60f, 10f), 50L))
        assertEquals(1, bridge.multitouch.pointerCount)
        assertTrue(bridge.velocityTracker.speed(0) > 0f)
        val shaped = bridge.onGamepadAxes(GamepadAxes(leftX = 1f))
        assertEquals(1f, shaped.leftStick.x, 0.01f)
        assertNotNull(bridge.lastGamepad)
        bridge.onGyro(0.1f, 0f, 0f, dtSeconds = 0.005f)
        assertTrue(bridge.lastGyroRate.first > 0f)
        bridge.onPointerUp(0)
        assertEquals(0, bridge.multitouch.pointerCount)
        bridge.reset()
        assertNull(bridge.lastGamepad)
    }
}

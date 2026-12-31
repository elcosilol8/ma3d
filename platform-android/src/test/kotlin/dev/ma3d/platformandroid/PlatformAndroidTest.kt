package dev.ma3d.platformandroid

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class PlatformAndroidTest {
    @Test
    public fun lifecycleRejectsIllegalTransitions() {
        val machine = AndroidLifecycleMachine()
        assertFalse(machine.transitionTo(AndroidLifecycle.RESUMED))
        assertTrue(machine.transitionTo(AndroidLifecycle.STARTED))
        assertTrue(machine.transitionTo(AndroidLifecycle.RESUMED))
        assertTrue(machine.isInteractive)
        assertTrue(machine.transitionTo(AndroidLifecycle.PAUSED))
        assertFalse(machine.isInteractive)
    }

    @Test
    public fun touchJoystickClampsToRadius() {
        val tracker = TouchTracker()
        tracker.onEvent(TouchEvent(0, TouchAction.DOWN, 300f, 100f))
        val (dx, dy) = tracker.joystick(100f, 100f, radiusPixels = 100f)
        assertEquals(1f, dx)
        assertEquals(0f, dy)
        tracker.onEvent(TouchEvent(0, TouchAction.UP, 300f, 100f))
        assertEquals(0, tracker.activeCount)
    }

    @Test
    public fun permissionsDefaultUnknown() {
        val model = PermissionModel()
        assertEquals(PermissionState.UNKNOWN, model.stateOf("RECORD_AUDIO"))
        model.record("RECORD_AUDIO", PermissionState.GRANTED)
        assertTrue(model.allGranted(listOf("RECORD_AUDIO")))
        assertFalse(model.allGranted(listOf("RECORD_AUDIO", "CAMERA")))
    }
}

package dev.ma3d.android

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Emulator tests for the input bridge wiring: real MotionEvents (including
 * multitouch pointer down/up), gamepad KeyEvents, gyroscope presence and
 * haptic playback through the device vibrator. CI runs these with
 * connectedDebugAndroidTest; the pure models behind them are unit-tested
 * on the JVM in InputBridgeTest.
 */
@RunWith(AndroidJUnit4::class)
public class InputBridgeInstrumentedTest {
    @Test
    public fun touchEventsFeedMultitouchBridge() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val now = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(
                        now,
                        now,
                        MotionEvent.ACTION_DOWN,
                        100f,
                        100f,
                        0,
                    )
                assertTrue(activity.onTouchEvent(down))
                down.recycle()
                assertEquals(1, activity.inputBridge.multitouch.pointerCount)

                val move =
                    MotionEvent.obtain(
                        now,
                        now + 50L,
                        MotionEvent.ACTION_MOVE,
                        200f,
                        100f,
                        0,
                    )
                assertTrue(activity.onTouchEvent(move))
                move.recycle()
                assertTrue(
                    "velocity tracked from real MotionEvents",
                    activity.inputBridge.velocityTracker.speed(0) > 0f,
                )

                val up =
                    MotionEvent.obtain(
                        now,
                        now + 100L,
                        MotionEvent.ACTION_UP,
                        200f,
                        100f,
                        0,
                    )
                assertTrue(activity.onTouchEvent(up))
                up.recycle()
                assertEquals(0, activity.inputBridge.multitouch.pointerCount)
            }
        }
    }

    @Test
    public fun gamepadKeyEventsReachRuntime() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val down =
                    KeyEvent(
                        SystemClock.uptimeMillis(),
                        SystemClock.uptimeMillis(),
                        KeyEvent.ACTION_DOWN,
                        KeyEvent.KEYCODE_BUTTON_A,
                        0,
                        0,
                        0,
                        0,
                        0,
                        InputDevice.SOURCE_GAMEPAD,
                    )
                assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_BUTTON_A, down))
                val up =
                    KeyEvent(
                        SystemClock.uptimeMillis(),
                        SystemClock.uptimeMillis(),
                        KeyEvent.ACTION_UP,
                        KeyEvent.KEYCODE_BUTTON_A,
                        0,
                        0,
                        0,
                        0,
                        0,
                        InputDevice.SOURCE_GAMEPAD,
                    )
                assertTrue(activity.onKeyUp(KeyEvent.KEYCODE_BUTTON_A, up))
            }
        }
    }

    @Test
    public fun gamepadMotionEventShapesAxes() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val now = SystemClock.uptimeMillis()
                val properties =
                    arrayOf(
                        MotionEvent.PointerProperties().apply {
                            id = 0
                            toolType = MotionEvent.TOOL_TYPE_UNKNOWN
                        },
                    )
                val coords =
                    arrayOf(
                        MotionEvent.PointerCoords().apply {
                            setAxisValue(MotionEvent.AXIS_X, 1f)
                            setAxisValue(MotionEvent.AXIS_Y, 0f)
                            setAxisValue(MotionEvent.AXIS_LTRIGGER, 1f)
                            setAxisValue(MotionEvent.AXIS_HAT_X, -1f)
                        },
                    )
                val event =
                    MotionEvent.obtain(
                        now,
                        now,
                        MotionEvent.ACTION_MOVE,
                        1,
                        properties,
                        coords,
                        0,
                        0,
                        1f,
                        1f,
                        0,
                        0,
                        InputDevice.SOURCE_JOYSTICK,
                        0,
                    )
                assertTrue(activity.onGenericMotionEvent(event))
                event.recycle()
                val shaped = activity.inputBridge.lastGamepad
                assertNotNull(shaped)
                assertEquals(1f, shaped!!.leftStick.x, 0.01f)
                assertEquals(1f, shaped.leftTrigger, 0.01f)
                assertTrue(shaped.dpadLeft)
            }
        }
    }

    @Test
    public fun gyroscopeAndHapticsAreSafeOnEmulator() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sensorManager =
            context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        // Emulators may or may not expose a gyroscope; either way the
        // activity must have launched and haptics must not crash.
        val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.playHaptic("tap")
                activity.playHaptic("damage")
                activity.playHaptic("unknown-pattern")
                assertTrue(
                    activity.inputBridge.haptics
                        .knownPatterns()
                        .isNotEmpty(),
                )
                if (gyro != null) {
                    assertEquals(Sensor.TYPE_GYROSCOPE, gyro.type)
                }
            }
        }
    }
}

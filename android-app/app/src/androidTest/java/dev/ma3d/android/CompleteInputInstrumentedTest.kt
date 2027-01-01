package dev.ma3d.android

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Emulator proof for the complete input layer: real MotionEvent objects
 * (multitouch pointer-down with a stylus tool type, pressure and button
 * state), real KeyEvents with meta state, and a real
 * AccessibilityNodeInfo populated from the TalkBack bridge fields.
 *
 * Honest limits: an emulator has no physical stylus tilt, no real gyro
 * bias and no haptic motor, so those hardware properties stay
 * real-device checks. What CI proves here is that Android's event
 * objects carry the values the translator expects, end to end.
 */
@RunWith(AndroidJUnit4::class)
public class CompleteInputInstrumentedTest {
    /** Converts a real MotionEvent the same way MainActivity does. */
    private fun toBatch(event: MotionEvent): RawMotionBatch {
        val pointers =
            (0 until event.pointerCount).map { index ->
                RawPointer(
                    pointerId = event.getPointerId(index),
                    position = Vec2(event.getX(index), event.getY(index)),
                    tool =
                        when (event.getToolType(index)) {
                            MotionEvent.TOOL_TYPE_STYLUS -> RawTool.STYLUS
                            MotionEvent.TOOL_TYPE_ERASER -> RawTool.ERASER
                            MotionEvent.TOOL_TYPE_MOUSE -> RawTool.MOUSE
                            MotionEvent.TOOL_TYPE_FINGER -> RawTool.FINGER
                            else -> RawTool.UNKNOWN
                        },
                    pressure = event.getPressure(index),
                    tiltRadians = event.getAxisValue(MotionEvent.AXIS_TILT, index),
                    orientationRadians = event.getOrientation(index),
                    buttonState = event.buttonState,
                )
            }
        val action =
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> MotionAction.DOWN
                MotionEvent.ACTION_POINTER_DOWN -> MotionAction.POINTER_DOWN
                MotionEvent.ACTION_MOVE -> MotionAction.MOVE
                MotionEvent.ACTION_POINTER_UP -> MotionAction.POINTER_UP
                MotionEvent.ACTION_UP -> MotionAction.UP
                MotionEvent.ACTION_CANCEL -> MotionAction.CANCEL
                MotionEvent.ACTION_HOVER_MOVE -> MotionAction.HOVER_MOVE
                MotionEvent.ACTION_SCROLL -> MotionAction.SCROLL
                else -> MotionAction.MOVE
            }
        return RawMotionBatch(
            action = action,
            actionPointerId = event.getPointerId(event.actionIndex),
            pointers = pointers,
            eventTimeMillis = event.eventTime,
            sourceMask = event.source,
        )
    }

    private fun motionEvent(
        action: Int,
        pointers: List<Triple<Int, Int, Pair<Float, Float>>>,
        eventTime: Long,
        source: Int = InputDevice.SOURCE_TOUCHSCREEN,
        buttonState: Int = 0,
    ): MotionEvent {
        val properties =
            pointers
                .map { (id, toolType, _) ->
                    MotionEvent.PointerProperties().apply {
                        this.id = id
                        this.toolType = toolType
                    }
                }.toTypedArray()
        val coords =
            pointers
                .map { (_, _, position) ->
                    MotionEvent.PointerCoords().apply {
                        x = position.first
                        y = position.second
                        pressure = 0.6f
                        size = 0.1f
                    }
                }.toTypedArray()
        return MotionEvent.obtain(
            eventTime,
            eventTime,
            action,
            pointers.size,
            properties,
            coords,
            0,
            buttonState,
            1f,
            1f,
            0,
            0,
            source,
            0,
        )
    }

    @Test
    public fun multitouchStylusEventsFeedTranslator() {
        val translator = CompleteInputTranslator(surfaceWidthPx = 1000f, surfaceHeightPx = 1000f)
        val now = SystemClock.uptimeMillis()

        val down =
            motionEvent(
                MotionEvent.ACTION_DOWN,
                listOf(Triple(0, MotionEvent.TOOL_TYPE_FINGER, 100f to 100f)),
                now,
            )
        val first = translator.onMotion(toBatch(down))
        down.recycle()
        assertEquals(setOf(0), first.activePointerIds)

        val pointerDownAction =
            MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val second =
            motionEvent(
                pointerDownAction,
                listOf(
                    Triple(0, MotionEvent.TOOL_TYPE_FINGER, 100f to 100f),
                    Triple(3, MotionEvent.TOOL_TYPE_STYLUS, 500f to 500f),
                ),
                now + 16L,
                source = InputDevice.SOURCE_STYLUS,
            )
        val both = translator.onMotion(toBatch(second))
        second.recycle()
        assertEquals(setOf(0, 3), both.activePointerIds)
        assertEquals(RawTool.STYLUS, both.lastTool)
        assertEquals(2f, both.value("touch.count"))

        val cancel =
            motionEvent(
                MotionEvent.ACTION_CANCEL,
                listOf(Triple(0, MotionEvent.TOOL_TYPE_FINGER, 100f to 100f)),
                now + 32L,
            )
        val cleared = translator.onMotion(toBatch(cancel))
        cancel.recycle()
        assertTrue(cleared.activePointerIds.isEmpty())
        assertEquals(0f, cleared.value("touch.primary_down"))
    }

    @Test
    public fun keyboardChordAndGamepadKeyEvents() {
        val translator = CompleteInputTranslator()
        val now = SystemClock.uptimeMillis()
        val chord =
            KeyEvent(
                now,
                now,
                KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_W,
                0,
                KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON,
                0,
                0,
                0,
                InputDevice.SOURCE_KEYBOARD,
            )
        val snapshot =
            translator.onKey(
                RawKeyEvent(
                    keyCode = chord.keyCode,
                    isDown = chord.action == KeyEvent.ACTION_DOWN,
                    repeatCount = chord.repeatCount,
                    metaState = chord.metaState,
                    sourceMask = chord.source,
                    eventTimeMillis = chord.eventTime,
                ),
            )
        assertTrue(snapshot.isPressed("key.w"))
        assertTrue(snapshot.isPressed("key.ctrl"))
        assertTrue(snapshot.isPressed("key.shift"))

        val padButton =
            KeyEvent(
                now,
                now,
                KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_BUTTON_A,
                0,
                0,
                0,
                0,
                0,
                InputDevice.SOURCE_GAMEPAD,
            )
        val padSnapshot =
            translator.onKey(
                RawKeyEvent(
                    keyCode = padButton.keyCode,
                    isDown = true,
                    sourceMask = padButton.source,
                ),
            )
        assertTrue("pad.a" in padSnapshot.pressedEdges)
    }

    // obtain()/recycle() are deprecated on new APIs but are the only
    // constructors available back to minSdk 24, which this test supports.
    @Suppress("DEPRECATION")
    @Test
    public fun talkBackFieldsPopulateRealAccessibilityNode() {
        val node =
            TalkBackNode(
                id = "volume",
                label = "Volume",
                role = "slider",
                hint = "Adjusts music volume",
                stateDescription = "40 percent",
                valuePercent = 40f,
                clickable = true,
                bounds = intArrayOf(0, 0, 400, 200),
            )
        val fields = TalkBackBridge.fieldsFor(node)
        val info = AccessibilityNodeInfo.obtain()
        try {
            info.className = fields.className
            info.contentDescription = fields.contentDescription
            info.hintText = fields.hintText
            info.stateDescription = fields.stateDescription
            info.isEnabled = fields.isEnabled
            info.isFocusable = fields.isFocusable
            info.isClickable = fields.isClickable
            info.setBoundsInScreen(Rect(node.bounds[0], node.bounds[1], node.bounds[2], node.bounds[3]))
            if (fields.rangeCurrent != null) {
                info.rangeInfo =
                    AccessibilityNodeInfo.RangeInfo.obtain(
                        AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_PERCENT,
                        fields.rangeMin ?: 0f,
                        fields.rangeMax ?: 100f,
                        fields.rangeCurrent,
                    )
            }
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)

            assertEquals("android.widget.SeekBar", info.className.toString())
            assertEquals("Volume", info.contentDescription.toString())
            assertEquals("40 percent", info.stateDescription.toString())
            assertTrue(info.isFocusable)
            assertNotNull(info.rangeInfo)
            assertEquals(40f, info.rangeInfo.current, 0.01f)
            assertTrue(
                info.actionList.any {
                    it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id
                },
            )
        } finally {
            info.recycle()
        }
    }

    @Test
    public fun inputDevicesEnumerateWithoutCrashing() {
        // Emulators expose at least a virtual keyboard/touchscreen; the
        // assertion is that enumeration + source decoding is safe, not
        // that specific hardware exists.
        val deviceIds = InputDevice.getDeviceIds()
        assertNotNull(deviceIds)
        for (id in deviceIds) {
            val device = InputDevice.getDevice(id) ?: continue
            assertTrue(device.sources != 0)
            device.getMotionRange(MotionEvent.AXIS_X)?.let { range ->
                assertTrue(range.max >= range.min)
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val now = SystemClock.uptimeMillis()
                val down =
                    MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 50f, 50f, 0)
                assertTrue(activity.onTouchEvent(down))
                down.recycle()
                val cancel =
                    MotionEvent.obtain(now, now + 16L, MotionEvent.ACTION_CANCEL, 50f, 50f, 0)
                assertTrue(activity.onTouchEvent(cancel))
                cancel.recycle()
                assertEquals(0, activity.inputBridge.multitouch.pointerCount)
            }
        }
    }
}

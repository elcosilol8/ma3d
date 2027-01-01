package dev.ma3d.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class CompleteInputTest {
    private fun batch(
        action: MotionAction,
        pointerId: Int = 0,
        pointers: List<RawPointer> = listOf(RawPointer(pointerId, Vec2(100f, 200f))),
        time: Long = 0L,
        axes: Map<String, Float> = emptyMap(),
    ): RawMotionBatch = RawMotionBatch(action, pointerId, pointers, time, axisValues = axes)

    @Test
    public fun multitouchIdentitySurvivesPointerLift() {
        val translator = CompleteInputTranslator(surfaceWidthPx = 1000f, surfaceHeightPx = 1000f)
        translator.onMotion(batch(MotionAction.DOWN, time = 0L))
        val two =
            translator.onMotion(
                batch(
                    MotionAction.POINTER_DOWN,
                    pointerId = 7,
                    pointers =
                        listOf(
                            RawPointer(0, Vec2(100f, 200f)),
                            RawPointer(7, Vec2(300f, 400f)),
                        ),
                    time = 16L,
                ),
            )
        assertEquals(setOf(0, 7), two.activePointerIds)
        assertEquals(2f, two.value("touch.count"))
        val lifted =
            translator.onMotion(
                batch(
                    MotionAction.POINTER_UP,
                    pointerId = 0,
                    pointers = listOf(RawPointer(7, Vec2(300f, 400f))),
                    time = 32L,
                ),
            )
        assertEquals(setOf(7), lifted.activePointerIds)
        assertEquals(0.3f, lifted.value("touch.primary_x"))
        val up = translator.onMotion(batch(MotionAction.UP, pointerId = 7, time = 48L))
        assertTrue(up.activePointerIds.isEmpty())
        assertEquals(0f, up.value("touch.primary_down"))
        assertTrue("touch.primary_down" in up.releasedEdges)
    }

    @Test
    public fun historicalBatchesOrderAndDedupe() {
        val batches =
            listOf(
                batch(MotionAction.MOVE, time = 32L),
                batch(MotionAction.MOVE, time = 16L),
                batch(MotionAction.MOVE, time = 16L),
                batch(MotionAction.DOWN, time = 0L),
            )
        val expanded = CompleteInputTranslator.expandHistorical(batches)
        assertEquals(listOf(0L, 16L, 32L), expanded.map { it.eventTimeMillis })
    }

    @Test
    public fun outOfOrderEventsAreDropped() {
        val translator = CompleteInputTranslator()
        translator.onMotion(batch(MotionAction.DOWN, time = 100L))
        val dropped = translator.onMotion(batch(MotionAction.UP, time = 50L))
        assertEquals(1, translator.droppedOutOfOrderEvents)
        assertEquals(setOf(0), dropped.activePointerIds)
    }

    @Test
    public fun cancelAndFocusLossReleaseEverything() {
        val translator = CompleteInputTranslator()
        translator.onMotion(batch(MotionAction.DOWN, time = 0L))
        translator.onKey(RawKeyEvent(keyCode = 51, isDown = true))
        val cancelled = translator.onMotion(batch(MotionAction.CANCEL, time = 16L))
        assertTrue(cancelled.activePointerIds.isEmpty())
        assertEquals(1f, cancelled.value("key.w"))
        val focusLost = translator.onFocusLost()
        assertEquals(0f, focusLost.value("key.w"))
        assertTrue("key.w" in focusLost.releasedEdges)
    }

    @Test
    public fun keyRepeatDoesNotRetriggerEdge() {
        val translator = CompleteInputTranslator()
        val first = translator.onKey(RawKeyEvent(keyCode = 62, isDown = true, repeatCount = 0))
        assertTrue("key.space" in first.pressedEdges)
        val repeat = translator.onKey(RawKeyEvent(keyCode = 62, isDown = true, repeatCount = 3))
        assertTrue(repeat.pressedEdges.isEmpty())
        assertEquals(1f, repeat.value("key.space"))
        val up = translator.onKey(RawKeyEvent(keyCode = 62, isDown = false))
        assertTrue("key.space" in up.releasedEdges)
        val strayUp = translator.onKey(RawKeyEvent(keyCode = 62, isDown = false))
        assertTrue(strayUp.releasedEdges.isEmpty())
    }

    @Test
    public fun gamepadButtonsDpadAndTriggers() {
        val translator = CompleteInputTranslator()
        val button =
            translator.onKey(
                RawKeyEvent(keyCode = 96, isDown = true, sourceMask = AndroidKeyNames.SOURCE_GAMEPAD),
            )
        assertTrue("pad.a" in button.pressedEdges)
        val arrow =
            translator.onKey(
                RawKeyEvent(keyCode = 19, isDown = true, sourceMask = AndroidKeyNames.SOURCE_GAMEPAD),
            )
        assertTrue("pad.dpad_up" in arrow.pressedEdges)
        val keyboardArrow = CompleteInputTranslator().onKey(RawKeyEvent(keyCode = 19, isDown = true))
        assertTrue("key.up" in keyboardArrow.pressedEdges)
        assertEquals("key.code_999", AndroidKeyNames.controlIdFor(999, 0))

        val trigger =
            translator.onMotion(
                batch(
                    MotionAction.MOVE,
                    time = 16L,
                    axes = mapOf("pad.right_trigger" to 0.8f, "pad.hat_x" to -1f),
                ),
            )
        assertTrue("pad.right_trigger_button" in trigger.pressedEdges)
        assertTrue("pad.dpad_left" in trigger.pressedEdges)
        val held =
            translator.onMotion(
                batch(MotionAction.MOVE, time = 32L, axes = mapOf("pad.right_trigger" to 0.45f)),
            )
        assertTrue(held.isPressed("pad.right_trigger_button"), "hysteresis holds the button")
        val released =
            translator.onMotion(
                batch(MotionAction.MOVE, time = 48L, axes = mapOf("pad.right_trigger" to 0.2f)),
            )
        assertTrue("pad.right_trigger_button" in released.releasedEdges)
    }

    @Test
    public fun stylusHoverPressureAndMouseWheel() {
        val translator = CompleteInputTranslator(surfaceWidthPx = 500f, surfaceHeightPx = 500f)
        val hover =
            translator.onMotion(
                batch(
                    MotionAction.HOVER_MOVE,
                    pointers =
                        listOf(
                            RawPointer(
                                pointerId = 0,
                                position = Vec2(250f, 250f),
                                tool = RawTool.STYLUS,
                                pressure = 0f,
                                tiltRadians = 0.4f,
                                hoverDistance = 8f,
                            ),
                        ),
                    time = 0L,
                ),
            )
        assertEquals(RawTool.STYLUS, hover.lastTool)
        assertEquals(1f, hover.value("stylus.hover"))
        assertEquals(0f, hover.value("touch.primary_down"))

        val drawing =
            translator.onMotion(
                batch(
                    MotionAction.DOWN,
                    pointers =
                        listOf(
                            RawPointer(
                                pointerId = 0,
                                position = Vec2(250f, 250f),
                                tool = RawTool.ERASER,
                                pressure = 0.7f,
                            ),
                        ),
                    time = 16L,
                ),
            )
        assertEquals(0.7f, drawing.value("stylus.pressure"))
        assertEquals(1f, drawing.value("stylus.eraser"))

        translator.onMotion(
            batch(
                MotionAction.SCROLL,
                time = 32L,
                axes = mapOf("mouse.wheel_y" to -1f),
            ),
        )
        translator.onMotion(
            batch(
                MotionAction.SCROLL,
                time = 48L,
                axes = mapOf("mouse.wheel_y" to -0.5f),
            ),
        )
        assertEquals(0f to -1.5f, translator.drainWheel())
        assertEquals(0f to 0f, translator.drainWheel())
    }

    @Test
    public fun mouseButtonsAndModifiers() {
        val translator = CompleteInputTranslator()
        val click =
            translator.onMotion(
                batch(
                    MotionAction.BUTTON_PRESS,
                    pointers = listOf(RawPointer(0, Vec2(0f, 0f), tool = RawTool.MOUSE, buttonState = 0x1 or 0x2)),
                    time = 0L,
                ),
            )
        assertTrue(click.isPressed("mouse.left"))
        assertTrue(click.isPressed("mouse.right"))
        val chord =
            translator.onKey(
                RawKeyEvent(keyCode = 51, isDown = true, metaState = 0x1000 or 0x1),
            )
        assertTrue(chord.isPressed("key.ctrl"))
        assertTrue(chord.isPressed("key.shift"))
        assertTrue(chord.isPressed("key.w"))
    }

    @Test
    public fun talkBackBridgeFieldsAndAudit() {
        val slider =
            TalkBackNode(
                id = "volume",
                label = "Volume",
                role = "slider",
                valuePercent = 40f,
                clickable = true,
                bounds = intArrayOf(0, 0, 200, 100),
            )
        val fields = TalkBackBridge.fieldsFor(slider)
        assertEquals("android.widget.SeekBar", fields.className)
        assertEquals("Volume", fields.contentDescription)
        assertTrue("scroll_forward" in fields.actions)
        assertEquals(40f, fields.rangeCurrent)

        val root =
            TalkBackNode(
                id = "root",
                label = "",
                role = "container",
                focusable = false,
                children =
                    listOf(
                        slider,
                        TalkBackNode(id = "tiny", label = "", role = "button", clickable = true, bounds = intArrayOf(0, 0, 20, 20)),
                        TalkBackNode(id = "volume", label = "Duplicate", role = "text"),
                    ),
            )
        assertEquals(listOf("volume", "volume"), TalkBackBridge.focusOrder(root).map { it.id })
        val issues = TalkBackBridge.audit(root, density = 1f)
        assertTrue(issues.any { it.contains("no label") }, issues.toString())
        assertTrue(issues.any { it.contains("below 48dp") }, issues.toString())
        assertTrue(issues.any { it.contains("duplicate") }, issues.toString())
        assertFalse(issues.any { it.contains("range node") }, issues.toString())
    }
}

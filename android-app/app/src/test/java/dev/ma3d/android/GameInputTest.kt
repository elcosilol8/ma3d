package dev.ma3d.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class GameInputTest {
    private fun snapshot(
        values: Map<String, Float> = emptyMap(),
        pressed: Set<String> = emptySet(),
        released: Set<String> = emptySet(),
    ): InputSnapshot =
        InputSnapshot(
            values = values,
            pressedEdges = pressed,
            releasedEdges = released,
            activePointerIds = emptySet(),
            lastTool = RawTool.FINGER,
        )

    @Test
    public fun pressAndReleaseBetweenFramesStillFires() {
        val queue = InputFrameQueue()
        queue.offer(snapshot(values = mapOf("key.space" to 1f), pressed = setOf("key.space")))
        queue.offer(snapshot(values = mapOf("key.space" to 0f), released = setOf("key.space")))
        val frame = queue.drainFrame()
        assertTrue(frame.wasPressed(GameAction.BURST))
        assertTrue(GameAction.BURST in frame.releasedActions)
        // Edges drain exactly once.
        assertFalse(queue.drainFrame().wasPressed(GameAction.BURST))
    }

    @Test
    public fun heldKeysProduceAxesAndStickWinsWhenStronger() {
        val queue = InputFrameQueue()
        val digital =
            queue.axesFrom(snapshot(values = mapOf("key.d" to 1f, "key.w" to 1f)))
        assertEquals(1f, digital.moveX)
        assertEquals(-1f, digital.moveY)
        val analog =
            queue.axesFrom(
                snapshot(
                    values =
                        mapOf(
                            "pad.left_stick_x" to -0.9f,
                            "pad.left_stick_y" to 0.1f,
                        ),
                ),
            )
        assertTrue(analog.moveX < -0.5f)
        assertTrue(analog.moveY in 0f..0.15f) // small component, curved down
    }

    @Test
    public fun consumerBurstsPansZoomsAndPausesScene() {
        val scene = DemoScene()
        scene.resize(1000, 600)
        val consumer = GameInputConsumer(scene)
        val burst =
            consumer.consume(
                ControlFrame(
                    axes = GameAxes(moveX = 1f),
                    pressedActions = setOf(GameAction.BURST),
                    releasedActions = emptySet(),
                    wheelDeltaY = 0f,
                    activePointerCount = 0,
                    lastTool = RawTool.UNKNOWN,
                ),
                dtSeconds = 0.016f,
            )
        assertTrue(burst.burstFired)
        assertEquals(1, scene.burstCount)
        assertTrue(scene.controlPan.x > 0f)

        val zoomBefore = scene.zoom
        consumer.consume(
            ControlFrame(
                axes = GameAxes(zoomRate = 1f),
                pressedActions = setOf(GameAction.ZOOM_IN),
                releasedActions = emptySet(),
                wheelDeltaY = -1f,
                activePointerCount = 0,
                lastTool = RawTool.MOUSE,
            ),
            dtSeconds = 0.016f,
        )
        assertTrue(scene.zoom > zoomBefore)

        val paused =
            consumer.consume(
                ControlFrame(
                    axes = GameAxes(),
                    pressedActions = setOf(GameAction.PAUSE_TOGGLE),
                    releasedActions = emptySet(),
                    wheelDeltaY = 0f,
                    activePointerCount = 0,
                    lastTool = RawTool.UNKNOWN,
                ),
                dtSeconds = 0.016f,
            )
        assertTrue(paused.nowPaused)
        val stepsBefore = scene.stepCount
        scene.step(1.0 / 60.0)
        assertEquals(stepsBefore, scene.stepCount)
        // While paused, burst does not fire.
        val blocked =
            consumer.consume(
                ControlFrame(
                    axes = GameAxes(),
                    pressedActions = setOf(GameAction.BURST),
                    releasedActions = emptySet(),
                    wheelDeltaY = 0f,
                    activePointerCount = 0,
                    lastTool = RawTool.UNKNOWN,
                ),
                dtSeconds = 0.016f,
            )
        assertFalse(blocked.burstFired)
        // Cancel unpauses and recentres.
        consumer.consume(
            ControlFrame(
                axes = GameAxes(),
                pressedActions = setOf(GameAction.CANCEL),
                releasedActions = emptySet(),
                wheelDeltaY = 0f,
                activePointerCount = 0,
                lastTool = RawTool.UNKNOWN,
            ),
            dtSeconds = 0.016f,
        )
        assertFalse(scene.paused)
        assertEquals(Vec2.ZERO, scene.controlPan)
        assertEquals(1f, scene.zoom)
    }

    @Test
    public fun completeInputEndToEndFromKeyEventModel() {
        // Translator -> queue -> consumer -> scene, no Android objects.
        val translator = CompleteInputTranslator(1000f, 600f)
        val queue = InputFrameQueue()
        val scene = DemoScene()
        scene.resize(1000, 600)
        val consumer = GameInputConsumer(scene)
        queue.offer(
            translator.onKey(RawKeyEvent(keyCode = 51, isDown = true)), // W
        )
        queue.offer(
            translator.onKey(RawKeyEvent(keyCode = 62, isDown = true)), // SPACE
        )
        val frame = queue.drainFrame()
        assertEquals(-1f, frame.axes.moveY)
        val consumed = consumer.consume(frame, 0.5f)
        assertTrue(consumed.burstFired)
        assertTrue(scene.controlPan.y < 0f)
        // Focus loss clears held W: next frame is neutral.
        queue.offer(translator.onFocusLost())
        assertEquals(0f, queue.drainFrame().axes.moveY)
    }

    @Test
    public fun gamepadAxesAndTriggersZoomThroughQueue() {
        val translator = CompleteInputTranslator()
        val queue = InputFrameQueue()
        queue.offer(
            translator.onMotion(
                RawMotionBatch(
                    action = MotionAction.MOVE,
                    actionPointerId = 0,
                    pointers = emptyList(),
                    eventTimeMillis = 16L,
                    axisValues =
                        mapOf(
                            "pad.left_stick_x" to 1f,
                            "pad.right_trigger" to 1f,
                        ),
                ),
            ),
        )
        val frame = queue.drainFrame()
        assertTrue(frame.axes.moveX > 0.9f)
        assertTrue(frame.axes.zoomRate > 0.9f)
    }

    @Test
    public fun bindingsRebindAndReportUnbound() {
        val bindings = GameBindings()
        assertTrue(bindings.unboundActions().isEmpty())
        val rebound =
            bindings
                .rebind("key.space", null)
                .rebind("pad.a", null)
                .rebind("mouse.left", null)
        assertEquals(listOf(GameAction.BURST), rebound.unboundActions())
        assertEquals(GameAction.BURST, bindings.actionFor("pad.a"))
    }

    @Test
    public fun virtualStickClaimsLeftHalfOnly() {
        val controls = VirtualTouchControls()
        assertFalse(
            controls.onPointer(1, Vec2(0.8f, 0.5f), isDown = true, isUp = false),
        )
        assertTrue(
            controls.onPointer(2, Vec2(0.2f, 0.5f), isDown = true, isUp = false),
        )
        controls.onPointer(2, Vec2(0.36f, 0.5f), isDown = false, isUp = false)
        assertTrue(controls.stickAxes().x > 0.5f)
        controls.onPointer(2, Vec2(0.36f, 0.5f), isDown = false, isUp = true)
        assertFalse(controls.stickActive)
        assertEquals(Vec2.ZERO, controls.stickAxes())
    }

    @Test
    public fun stickShapingDeadZoneAndCurve() {
        assertEquals(Vec2.ZERO, StickShaping.shape(0.1f, 0f))
        val full = StickShaping.shape(1f, 0f)
        assertEquals(1f, full.x, 0.001f)
        val half = StickShaping.shape(0.575f, 0f)
        assertTrue(half.x < 0.5f) // exponent curves small deflections down
        assertEquals(0f, StickShaping.shapeAxis(0.03f))
        assertTrue(StickShaping.shapeAxis(-1f) < -0.99f)
    }

    @Test
    public fun sceneStateRoundTripsForRecreation() {
        val scene = DemoScene()
        scene.resize(800, 480)
        scene.burstAtCenter()
        scene.zoomBy(1.5f)
        scene.panCamera(40f, -20f)
        scene.setPaused(true)
        val restored = DemoScene()
        restored.resize(800, 480)
        restored.restoreState(DemoSceneState.decode(scene.snapshotState().encode()))
        assertEquals(scene.burstCount, restored.burstCount)
        assertEquals(scene.zoom, restored.zoom)
        assertTrue(restored.paused)
        assertEquals(scene.controlPan, restored.controlPan)
        // Corrupt values fall back instead of crashing restore.
        val corrupt = DemoSceneState.decode(mapOf("zoom" to "banana"))
        assertEquals(1f, corrupt.zoom)
    }

    @Test
    public fun translatorResizeAndPointerSlots() {
        val translator = CompleteInputTranslator(1000f, 1000f)
        translator.onMotion(
            RawMotionBatch(
                MotionAction.DOWN,
                0,
                listOf(RawPointer(0, Vec2(500f, 500f))),
                eventTimeMillis = 0L,
            ),
        )
        translator.resize(2000f, 1000f)
        val moved =
            translator.onMotion(
                RawMotionBatch(
                    MotionAction.POINTER_DOWN,
                    5,
                    listOf(
                        RawPointer(0, Vec2(500f, 500f)),
                        RawPointer(5, Vec2(1500f, 250f)),
                    ),
                    eventTimeMillis = 16L,
                ),
            )
        assertEquals(0.25f, moved.value("touch.pointer_0_x"))
        assertEquals(0.75f, moved.value("touch.pointer_1_x"))
        assertEquals(1f, moved.value("touch.pointer_1_down"))
        assertEquals(0f, moved.value("touch.pointer_2_down"))
    }

    @Test
    public fun textInputBufferComposingCommitAndEmojiDelete() {
        val buffer = TextInputBuffer(maxLength = 16)
        buffer.setComposing("hol")
        assertEquals("hol", buffer.displayText)
        assertEquals("", buffer.committedText)
        buffer.commit("hola")
        assertEquals("hola", buffer.committedText)
        buffer.commit(" 🎮")
        assertEquals("hola 🎮", buffer.displayText)
        // Backspace deletes the whole emoji, never half a surrogate.
        assertTrue(buffer.deleteBeforeCursor())
        assertEquals("hola ", buffer.committedText)
        buffer.moveCursor(-2)
        buffer.commit("X")
        assertEquals("holXa ", buffer.committedText)
        assertEquals("holXa ", buffer.drainCommitted())
        assertEquals("", buffer.committedText)
    }
}

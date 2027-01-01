package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotResult
import dev.ma3d.rotlang.RotValue
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Animation clips/blend/state machines and UI layout/focus/a11y. */
public class GameAnimationUiTest {
    private fun walkClip(): AnimClip =
        AnimClip(
            name = "walk",
            duration = 0.8,
            tracks =
                listOf(
                    AnimTrack(
                        "offsetX",
                        listOf(AnimKeyframe(0.0, RotValue.FloatValue(0.0)), AnimKeyframe(0.8, RotValue.FloatValue(8.0))),
                    ),
                    AnimTrack(
                        "sprite",
                        listOf(
                            AnimKeyframe(0.0, RotValue.StringValue("walk0")),
                            AnimKeyframe(0.4, RotValue.StringValue("walk1")),
                        ),
                        AnimInterpolation.STEP,
                    ),
                ),
            events =
                listOf(
                    AnimEventKey(0.2, "footstep", RotValue.StringValue("left")),
                    AnimEventKey(0.6, "footstep", RotValue.StringValue("right")),
                ),
            loopMode = AnimLoopMode.LOOP,
            rootMotionX = 16.0,
        )

    @Test
    public fun clipSamplingInterpolatesAndSteps() {
        val clip = walkClip()
        val pose = clip.sample(0.4)
        assertEquals(4.0, (pose["offsetX"] as RotValue.FloatValue).value, 1e-9)
        assertEquals(RotValue.StringValue("walk1"), pose["sprite"])
        // Loops wrap.
        assertEquals(
            (clip.sample(0.4)["offsetX"] as RotValue.FloatValue).value,
            (clip.sample(0.4 + 0.8 * 3)["offsetX"] as RotValue.FloatValue).value,
            1e-9,
        )
        val once = clip.copy(loopMode = AnimLoopMode.ONCE)
        assertTrue(once.isFinished(5.0))
        assertEquals(8.0, (once.sample(5.0)["offsetX"] as RotValue.FloatValue).value, 1e-9)
        val pingPong = clip.copy(loopMode = AnimLoopMode.PING_PONG)
        assertEquals(
            (clip.sample(0.4)["offsetX"] as RotValue.FloatValue).value,
            (pingPong.sample(1.2)["offsetX"] as RotValue.FloatValue).value,
            1e-9,
        )
    }

    @Test
    public fun eventsFireAcrossLoopWrapsExactlyOnce() {
        val clip = walkClip()
        assertEquals(2, clip.eventsBetween(0.0, 0.8).size)
        assertEquals(4, clip.eventsBetween(0.0, 1.6).size)
        assertEquals(1, clip.eventsBetween(0.2, 0.6).size)
        assertEquals(0, clip.eventsBetween(0.6, 0.6).size)
        val pingPong = clip.copy(loopMode = AnimLoopMode.PING_PONG)
        // Forward 0..0.8 (2 events) + backward 0.8..1.6 (2 mirrored).
        assertEquals(4, pingPong.eventsBetween(0.0, 1.6).size)
    }

    @Test
    public fun animatorPlaysCrossfadesAndEmitsEvents() {
        val animation = GameAnimation()
        animation.declareClip(walkClip())
        animation.declareClip(
            AnimClip(
                "idle",
                1.0,
                listOf(
                    AnimTrack(
                        "offsetX",
                        listOf(AnimKeyframe(0.0, RotValue.FloatValue(0.0))),
                    ),
                ),
            ),
        )
        assertTrue(animation.play(1, "walk") is RotResult.Ok)
        assertTrue(animation.play(1, "nope") is RotResult.Err)
        var fired = 0
        repeat(48) { tick -> fired += animation.advance(1.0 / 60.0, tick.toLong()).size }
        assertEquals(2, fired)
        val snapshot = animation.animator(1)
        assertNotNull(snapshot)
        assertTrue(snapshot.rootDeltaX > 0.0)
        // Crossfade to idle: pose blends toward 0.
        animation.play(1, "idle", fadeSeconds = 0.5)
        animation.advance(0.25, 100)
        val midPose = (animation.poseValue(1, "offsetX") as RotValue.FloatValue).value
        animation.advance(0.5, 101)
        val endPose = (animation.poseValue(1, "offsetX") as RotValue.FloatValue).value
        assertTrue(abs(endPose) < abs(midPose) || endPose == 0.0)
        assertEquals("idle", animation.animator(1)?.clipName)
    }

    @Test
    public fun blendTreeAndStateMachineDriveLocomotion() {
        val animation = GameAnimation()
        for ((name, offset) in listOf("idle" to 0.0, "walk" to 4.0, "run" to 10.0)) {
            animation.declareClip(
                AnimClip(
                    name,
                    1.0,
                    listOf(AnimTrack("bob", listOf(AnimKeyframe(0.0, RotValue.FloatValue(offset))))),
                ),
            )
        }
        animation.declareClip(
            AnimClip("jump", 0.5, listOf(AnimTrack("bob", listOf(AnimKeyframe(0.0, RotValue.FloatValue(20.0)))))),
        )
        assertTrue(
            animation.declareBlendTree(
                AnimBlendTree(
                    "loco",
                    "speed",
                    listOf(AnimBlendNode("idle", 0.0), AnimBlendNode("walk", 2.0), AnimBlendNode("run", 6.0)),
                ),
            ) is RotResult.Ok,
        )
        animation.playBlendTree(7, "loco")
        animation.setParameter(7, "speed", RotValue.FloatValue(4.0))
        val blended = (animation.poseValue(7, "bob") as RotValue.FloatValue).value
        assertEquals(7.0, blended, 1e-9)

        val machine =
            AnimStateMachine(
                name = "hero",
                states =
                    listOf(
                        AnimState("ground", blendTreeName = "loco"),
                        AnimState("air", clipName = "jump"),
                    ),
                transitions =
                    listOf(
                        AnimTransition(
                            "ground",
                            "air",
                            listOf(AnimCondition("grounded", AnimConditionOp.IS_FALSE)),
                            fadeSeconds = 0.0,
                        ),
                        AnimTransition(
                            "air",
                            "ground",
                            listOf(AnimCondition("grounded", AnimConditionOp.IS_TRUE)),
                            fadeSeconds = 0.0,
                        ),
                    ),
                entryState = "ground",
            )
        assertTrue(animation.declareStateMachine(machine) is RotResult.Ok)
        animation.attachStateMachine(7, "hero")
        animation.setParameter(7, "grounded", RotValue.BoolValue(true))
        animation.advance(1.0 / 60.0, 1)
        assertEquals("ground", animation.animator(7)?.stateName)
        animation.setParameter(7, "grounded", RotValue.BoolValue(false))
        animation.advance(1.0 / 60.0, 2)
        assertEquals("air", animation.animator(7)?.stateName)
        animation.setParameter(7, "grounded", RotValue.BoolValue(true))
        animation.advance(1.0 / 60.0, 3)
        assertEquals("ground", animation.animator(7)?.stateName)
    }

    @Test
    public fun layersMaskAndAdd() {
        val animation = GameAnimation()
        animation.declareClip(
            AnimClip(
                "base",
                1.0,
                listOf(
                    AnimTrack("arm", listOf(AnimKeyframe(0.0, RotValue.FloatValue(0.0)))),
                    AnimTrack("leg", listOf(AnimKeyframe(0.0, RotValue.FloatValue(1.0)))),
                ),
            ),
        )
        animation.declareClip(
            AnimClip(
                "aim",
                1.0,
                listOf(
                    AnimTrack("arm", listOf(AnimKeyframe(0.0, RotValue.FloatValue(90.0)))),
                    AnimTrack("leg", listOf(AnimKeyframe(0.0, RotValue.FloatValue(99.0)))),
                ),
            ),
        )
        animation.play(3, "base")
        animation.setLayer(3, "upper", "aim", weight = 1.0, mask = setOf("arm"))
        assertEquals(90.0, (animation.poseValue(3, "arm") as RotValue.FloatValue).value, 1e-9)
        assertEquals(1.0, (animation.poseValue(3, "leg") as RotValue.FloatValue).value, 1e-9)
        animation.removeLayer(3, "upper")
        assertEquals(0.0, (animation.poseValue(3, "arm") as RotValue.FloatValue).value, 1e-9)
    }

    // -- UI ---------------------------------------------------------------

    private fun menuUi(): GameUi {
        val ui = GameUi()
        ui.setViewport(800.0, 600.0)
        val root =
            UiNode(
                id = "root",
                kind = UiKind.COLUMN,
                padding = UiInsets.all(20.0),
                gap = 10.0,
                align = UiAlign.CENTER,
                children =
                    listOf(
                        UiNode("title", UiKind.TEXT, text = "MA3D", a11yLive = "polite"),
                        UiNode("play", UiKind.BUTTON, text = "Play", width = 200.0, height = 48.0),
                        UiNode("options", UiKind.BUTTON, text = "Options", width = 200.0, height = 48.0),
                        UiNode("volume", UiKind.SLIDER, value = 0.5, width = 200.0, a11yLabel = "Volume"),
                        UiNode("mute", UiKind.TOGGLE, text = "Mute"),
                        UiNode("name", UiKind.TEXT_INPUT, text = "", a11yLabel = "Player name"),
                    ),
            )
        assertTrue(ui.setRoot(root) is RotResult.Ok)
        return ui
    }

    @Test
    public fun layoutCentersColumnAndRejectsDuplicateIds() {
        val ui = menuUi()
        val play = ui.rect("play")
        assertNotNull(play)
        assertEquals(300.0, play.x, 1e-9)
        assertEquals(200.0, play.width, 1e-9)
        val options = ui.rect("options")
        assertNotNull(options)
        assertTrue(options.y > play.bottom)
        val duplicate =
            UiNode(
                "root",
                UiKind.COLUMN,
                children = listOf(UiNode("a", UiKind.TEXT), UiNode("a", UiKind.TEXT)),
            )
        assertTrue(ui.setRoot(duplicate) is RotResult.Err)
        // Previous tree survives a rejected root.
        assertNotNull(ui.rect("play"))
    }

    @Test
    public fun rowGrowAndGridLayout() {
        val ui = GameUi()
        ui.setViewport(400.0, 200.0)
        ui.setRoot(
            UiNode(
                "root",
                UiKind.ROW,
                gap = 0.0,
                children =
                    listOf(
                        UiNode("fixed", UiKind.BOX, width = 100.0),
                        UiNode("flex", UiKind.BOX, grow = 1.0),
                        UiNode("flex2", UiKind.BOX, grow = 2.0),
                    ),
            ),
        )
        assertEquals(100.0, ui.rect("fixed")?.width)
        assertEquals(100.0, ui.rect("flex")?.width)
        assertEquals(200.0, ui.rect("flex2")?.width)

        ui.setRoot(
            UiNode(
                "grid",
                UiKind.GRID,
                columns = 2,
                gap = 10.0,
                children = (1..4).map { UiNode("cell$it", UiKind.BUTTON, text = "$it") },
            ),
        )
        val cell3 = ui.rect("cell3")
        assertNotNull(cell3)
        assertEquals(0.0, cell3.x, 1e-9)
        assertTrue(cell3.y > 0.0)
    }

    @Test
    public fun focusOrderSpatialNavigationAndActivation() {
        val ui = menuUi()
        assertEquals(listOf("play", "options", "volume", "mute", "name"), ui.focusOrder())
        assertEquals("play", ui.focusNext())
        assertEquals("options", ui.focusNext())
        assertEquals("play", ui.focusNext(backward = true))
        ui.focus("play")
        assertEquals("options", ui.focusDirection("down"))
        assertEquals("play", ui.focusDirection("up"))
        val events = ui.key("enter", tick = 5)
        assertTrue(events.any { it.type == "click" && it.nodeId == "play" })
        ui.focus("mute")
        ui.key("space", tick = 6)
        assertTrue(ui.node("mute")?.checked == true)
        ui.focus("volume")
        ui.key("right", tick = 7)
        assertEquals(0.55, ui.node("volume")?.value ?: 0.0, 1e-9)
    }

    @Test
    public fun pointerClickSliderDragAndTextInput() {
        val ui = menuUi()
        val play = ui.rect("play") ?: error("no play rect")
        ui.pointer(play.centerX, play.centerY, "down", tick = 1)
        val upEvents = ui.pointer(play.centerX, play.centerY, "up", tick = 2)
        assertTrue(upEvents.any { it.type == "click" && it.nodeId == "play" })
        assertEquals("play", ui.focusedId)

        val volume = ui.rect("volume") ?: error("no volume rect")
        ui.pointer(volume.x + volume.width * 0.25, volume.centerY, "down", tick = 3)
        assertEquals(0.25, ui.node("volume")?.value ?: 0.0, 1e-9)
        ui.pointer(volume.x + volume.width * 0.75, volume.centerY, "move", tick = 4)
        assertEquals(0.75, ui.node("volume")?.value ?: 0.0, 1e-9)
        ui.pointer(volume.centerX, volume.centerY, "up", tick = 5)

        ui.focus("name")
        ui.key("a", tick = 6)
        ui.key("n", tick = 7)
        ui.key("a", tick = 8)
        assertEquals("ana", ui.node("name")?.text)
        ui.key("backspace", tick = 9)
        assertEquals("an", ui.node("name")?.text)
        val submit = ui.key("enter", tick = 10)
        assertTrue(submit.any { it.type == "submit" })
    }

    @Test
    public fun a11yTreeMirrorsRolesLabelsAndFocus() {
        val ui = menuUi()
        ui.focus("volume")
        val tree = ui.a11yTree()
        assertNotNull(tree)
        val flat = mutableListOf<UiA11yNode>()

        fun collect(node: UiA11yNode) {
            flat += node
            node.children.forEach(::collect)
        }
        collect(tree)
        val volume = flat.first { it.id == "volume" }
        assertEquals(UiRole.SLIDER, volume.role)
        assertEquals("Volume", volume.label)
        assertTrue(volume.focused)
        assertEquals(UiRole.BUTTON, flat.first { it.id == "play" }.role)
        assertEquals(listOf("polite" to "MA3D"), ui.liveAnnouncements())
        assertTrue(ui.render().isNotEmpty())
    }

    @Test
    public fun nodeFromScriptMapBuildsTree() {
        val value =
            RotValue.MapValue(
                linkedMapOf(
                    "id" to RotValue.StringValue("root"),
                    "kind" to RotValue.StringValue("column"),
                    "padding" to RotValue.FloatValue(12.0),
                    "gap" to RotValue.FloatValue(8.0),
                    "children" to
                        RotValue.ListValue(
                            listOf(
                                RotValue.MapValue(
                                    linkedMapOf(
                                        "id" to RotValue.StringValue("ok"),
                                        "kind" to RotValue.StringValue("button"),
                                        "text" to RotValue.StringValue("OK"),
                                        "label" to RotValue.StringValue("Confirm"),
                                    ),
                                ),
                            ),
                        ),
                ),
            )
        val node = GameUi.nodeFromValue(value)
        assertTrue(node is RotResult.Ok)
        val ui = GameUi()
        assertTrue(ui.setRoot((node as RotResult.Ok).value) is RotResult.Ok)
        assertEquals("Confirm", ui.node("ok")?.label)
        assertNull(ui.node("missing"))
        val bad =
            GameUi.nodeFromValue(
                RotValue.MapValue(
                    linkedMapOf(
                        "id" to RotValue.StringValue("x"),
                        "kind" to RotValue.StringValue("warp"),
                    ),
                ),
            )
        assertTrue(bad is RotResult.Err)
        assertFalse(ui.focus("missing"))
    }
}

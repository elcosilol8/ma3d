package dev.ma3d.editor.gui

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class ViewportControllerTest {
    private val width = 900f
    private val height = 650f

    private fun screenOf(
        state: EditorGuiState,
        world: Vec3,
    ): Pair<Float, Float> {
        val projected = Projector(state.camera, width, height).project(world)
        return projected.x to projected.y
    }

    @Test
    public fun clickPicksNodeByRaycast() {
        val state = EditorGuiState()
        val controller = state.viewportController
        val crate =
            state.session.scene.root
                .findByName("Barrel")!!
        val (x, y) = screenOf(state, crate.worldPosition())
        controller.onPointerDown(x, y, ViewportButton.PRIMARY, ViewportModifiers(), width, height)
        val result = controller.onPointerUp(x, y, width, height)
        assertEquals("select:Barrel", result)
        assertEquals(crate, state.primarySelection())
    }

    @Test
    public fun ctrlClickTogglesAndShiftClickAdds() {
        val state = EditorGuiState()
        val controller = state.viewportController
        val crateA =
            state.session.scene.root
                .findByName("Barrel")!!
        val barrel =
            state.session.scene.root
                .findByName("Barrel_2")!!
        val (ax, ay) = screenOf(state, crateA.worldPosition())
        controller.onPointerDown(ax, ay, ViewportButton.PRIMARY, ViewportModifiers(), width, height)
        controller.onPointerUp(ax, ay, width, height)
        val (bx, by) = screenOf(state, barrel.worldPosition())
        controller.onPointerDown(
            bx,
            by,
            ViewportButton.PRIMARY,
            ViewportModifiers(shift = true),
            width,
            height,
        )
        assertEquals("add:Barrel_2", controller.onPointerUp(bx, by, width, height))
        assertEquals(2, state.selection().size)
        controller.onPointerDown(
            bx,
            by,
            ViewportButton.PRIMARY,
            ViewportModifiers(ctrl = true),
            width,
            height,
        )
        assertEquals("toggle:Barrel_2", controller.onPointerUp(bx, by, width, height))
        assertEquals(listOf(crateA), state.selection())
    }

    @Test
    public fun dragEmptyOrbitsAndWheelDollies() {
        val state = EditorGuiState()
        val controller = state.viewportController
        val yawBefore = state.camera.yawDegrees
        controller.onPointerDown(50f, 50f, ViewportButton.SECONDARY, ViewportModifiers(), width, height)
        controller.onPointerMove(150f, 50f, width, height)
        assertEquals("orbit", controller.onPointerUp(150f, 50f, width, height))
        assertTrue(abs(state.camera.yawDegrees - yawBefore) > 5f)
        val distanceBefore = state.camera.distance
        controller.onWheel(1f, ViewportModifiers())
        assertTrue(state.camera.distance > distanceBefore)
        controller.onWheel(-1f, ViewportModifiers(ctrl = true))
        assertTrue(state.camera.fovDegrees < 50f)
    }

    @Test
    public fun gizmoDragMovesMultiSelectionAsOneUndo() {
        val state = EditorGuiState()
        val controller = state.viewportController
        val crateA =
            state.session.scene.root
                .findByName("Crate_A")!!
        val crateB =
            state.session.scene.root
                .findByName("Crate_B")!!
        state.selectNodesUi(listOf(crateA, crateB))
        val startA = crateA.worldPosition()
        val startB = crateB.worldPosition()
        val rig = controller.gizmoRig()!!
        val projector = Projector(state.camera, width, height)
        val tip = rig.axisTip(GizmoHandle.AXIS_X, projector)!!
        val tipScreen = projector.project(tip)
        controller.onPointerDown(
            tipScreen.x,
            tipScreen.y,
            ViewportButton.PRIMARY,
            ViewportModifiers(),
            width,
            height,
        )
        assertEquals(ViewportGesture.GIZMO_DRAG, controller.gesture)
        controller.onPointerMove(tipScreen.x + 90f, tipScreen.y, width, height)
        val result = controller.onPointerUp(tipScreen.x + 90f, tipScreen.y, width, height)
        assertEquals("gizmo-drag:2", result)
        val movedA = crateA.worldPosition() - startA
        val movedB = crateB.worldPosition() - startB
        assertTrue(abs(movedA.x) > 0.2f, "movedA=$movedA")
        assertEquals(movedA.x, movedB.x, 0.001f)
        assertEquals(0f, movedA.y, 0.001f)
        // One undo restores both.
        state.undo()
        assertEquals(startA, crateA.worldPosition())
        assertEquals(startB, crateB.worldPosition())
        state.redo()
        assertTrue(abs(crateA.worldPosition().x - startA.x) > 0.2f)
    }

    @Test
    public fun marqueeSelectsGroup() {
        val state = EditorGuiState()
        val controller = state.viewportController
        state.clearSelection()
        // Ctrl+drag a big rectangle over the whole viewport: crossing mode
        // selects everything whose box intersects.
        controller.onPointerDown(
            width - 20f,
            20f,
            ViewportButton.PRIMARY,
            ViewportModifiers(ctrl = true),
            width,
            height,
        )
        controller.onPointerMove(20f, height - 20f, width, height)
        val result = controller.onPointerUp(20f, height - 20f, width, height)
        assertTrue(result.startsWith("marquee:"), result)
        assertTrue(state.selection().size > 5, "selected=${state.selection().size}")
    }

    @Test
    public fun cameraKeysBookmarksAndPresets() {
        val state = EditorGuiState()
        val controller = state.viewportController
        assertTrue(controller.presetView("front"))
        assertEquals(0f, state.camera.yawDegrees, 0.001f)
        assertFalse(controller.presetView("diagonal"))
        assertTrue(
            controller.onCameraKey("1", ViewportModifiers(ctrl = true)),
        )
        state.setCamera(state.camera.orbit(45f, 10f))
        assertTrue(controller.onCameraKey("1", ViewportModifiers()))
        assertEquals(0f, state.camera.yawDegrees, 0.001f)
        val targetBefore = state.camera.target
        assertTrue(controller.onCameraKey("w", ViewportModifiers()))
        assertTrue(state.camera.target != targetBefore)
        assertTrue(controller.onCameraKey("home", ViewportModifiers()))
        assertEquals(OrbitCamera(), state.camera)
    }

    @Test
    public fun hoverTracksNodeAndHandle() {
        val state = EditorGuiState()
        val controller = state.viewportController
        val barrel =
            state.session.scene.root
                .findByName("Barrel")!!
        val (x, y) = screenOf(state, barrel.worldPosition())
        controller.updateHover(x, y, width, height)
        assertEquals(barrel, controller.hoverNode)
        controller.updateHover(5f, 5f, width, height)
        assertEquals(null, controller.hoverNode)
    }

    @Test
    public fun multiTransformOpsThroughState() {
        val state = EditorGuiState()
        val crates =
            listOf("Crate_A", "Crate_B", "Crate_C")
                .mapNotNull {
                    state.session.scene.root
                        .findByName(it)
                }
        state.selectNodesUi(crates)
        assertTrue(state.alignSelection(dev.ma3d.editor.WorldAxis.Y, dev.ma3d.editor.AlignMode.MIN) >= 1)
        state.undo()
        assertTrue(state.distributeSelection(dev.ma3d.editor.WorldAxis.X) >= 1)
        state.undo()
        assertEquals(3, state.rotateSelection(Vec3.UP, 45f))
        state.undo()
        assertEquals(3, state.scaleSelection(Vec3(1.5f, 1.5f, 1.5f)))
        state.undo()
        assertEquals(3, state.mirrorSelection(dev.ma3d.editor.WorldAxis.X))
        state.undo()
        // The stacked crate drops to the floor.
        assertTrue(state.dropSelectionToFloor() >= 1)
    }

    @Test
    public fun selectionSetsAndHistoryThroughState() {
        val state = EditorGuiState()
        val crateA =
            state.session.scene.root
                .findByName("Crate_A")!!
        val barrel =
            state.session.scene.root
                .findByName("Barrel")!!
        state.selectNode(crateA)
        assertTrue(state.saveSelectionSet("favourites"))
        state.selectNode(barrel)
        assertEquals(1, state.recallSelectionSet("favourites"))
        assertEquals(crateA, state.primarySelection())
        assertTrue(state.selectionBack() >= 0)
        assertTrue(state.selectionForward() >= 0)
    }
}

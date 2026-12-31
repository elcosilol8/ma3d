package dev.ma3d.editor

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class MultiTransformTest {
    private fun sessionWith(vararg nodes: Pair<String, Vec3>): EditorSession {
        val scene = Scene("Test")
        for ((name, position) in nodes) {
            scene.root.addChild(SceneNode(name, Transform(position = position)))
        }
        return EditorSession(scene = scene)
    }

    private fun selectAll(session: EditorSession) {
        session.selectNodes(session.scene.root.children)
    }

    private fun assertVecClose(
        expected: Vec3,
        actual: Vec3,
        tolerance: Float = 0.001f,
    ) {
        assertTrue(
            abs(expected.x - actual.x) <= tolerance &&
                abs(expected.y - actual.y) <= tolerance &&
                abs(expected.z - actual.z) <= tolerance,
            "expected $expected, was $actual",
        )
    }

    @Test
    public fun rotateSelectionOrbitsCentroidAndUndoesAsOne() {
        val session = sessionWith("A" to Vec3(2f, 0f, 0f), "B" to Vec3(-2f, 0f, 0f))
        selectAll(session)
        val applied =
            MultiTransform.rotateSelection(session, Vec3.UP, (PI / 2).toFloat())
        assertEquals(2, applied)
        val a = session.scene.root.findByName("A")!!
        val b = session.scene.root.findByName("B")!!
        // Rotating +90° about Y maps +X to -Z.
        assertVecClose(Vec3(0f, 0f, -2f), a.worldPosition())
        assertVecClose(Vec3(0f, 0f, 2f), b.worldPosition())
        assertEquals(1, session.commands.undoDepth)
        session.undo()
        assertVecClose(Vec3(2f, 0f, 0f), a.worldPosition())
        session.redo()
        assertVecClose(Vec3(0f, 0f, -2f), a.worldPosition())
    }

    @Test
    public fun rotateWithAngleSnapRoundsToStep() {
        val session = sessionWith("A" to Vec3(1f, 0f, 0f))
        selectAll(session)
        // 20 degrees with 15-degree snap becomes 15 degrees about origin-ish centroid.
        MultiTransform.rotateSelection(
            session,
            Vec3.UP,
            20f * (PI.toFloat() / 180f),
            TransformPivot.ORIGIN,
            angleSnapDegrees = 15f,
        )
        val a = session.scene.root.findByName("A")!!
        val angle = kotlin.math.atan2(-a.worldPosition().z, a.worldPosition().x)
        assertEquals(15f, angle * 180f / PI.toFloat(), 0.01f)
    }

    @Test
    public fun scaleSelectionAboutCentroid() {
        val session = sessionWith("A" to Vec3(1f, 0f, 0f), "B" to Vec3(3f, 0f, 0f))
        selectAll(session)
        MultiTransform.scaleSelection(session, Vec3(2f, 1f, 1f))
        val a = session.scene.root.findByName("A")!!
        val b = session.scene.root.findByName("B")!!
        assertVecClose(Vec3(0f, 0f, 0f), a.worldPosition())
        assertVecClose(Vec3(4f, 0f, 0f), b.worldPosition())
        assertEquals(2f, a.worldTransform().scale.x, 0.001f)
        session.undo()
        assertVecClose(Vec3(1f, 0f, 0f), a.worldPosition())
    }

    @Test
    public fun alignAndDistribute() {
        val session =
            sessionWith(
                "A" to Vec3(0f, 1f, 0f),
                "B" to Vec3(2f, 3f, 0f),
                "C" to Vec3(5f, 2f, 0f),
            )
        selectAll(session)
        MultiTransform.alignSelection(session, WorldAxis.Y, AlignMode.MIN)
        for (node in session.scene.root.children) {
            assertEquals(0.5f, MultiTransform.worldBox(node).first.y, 0.001f)
        }
        session.undo()
        val distributed = MultiTransform.distributeSelection(session, WorldAxis.X)
        assertEquals(1, distributed)
        val b = session.scene.root.findByName("B")!!
        assertEquals(2.5f, b.worldPosition().x, 0.001f)
    }

    @Test
    public fun mirrorReflectsPositionAndRotation() {
        val scene = Scene("Test")
        val node =
            SceneNode(
                "A",
                Transform(
                    position = Vec3(3f, 1f, 0f),
                    rotation = Quat.axisAngle(Vec3.UP, 0.5f),
                ),
            )
        scene.root.addChild(node)
        val session = EditorSession(scene = scene)
        session.select(node)
        MultiTransform.mirrorSelection(session, WorldAxis.X)
        assertVecClose(Vec3(-3f, 1f, 0f), node.worldPosition())
        // Mirrored Y-rotation flips sign: forward vector x component flips.
        val forward = node.worldTransform().rotation.rotate(Vec3.FORWARD)
        assertTrue(forward.x > 0f, "mirrored forward should point +x-ish, was $forward")
        session.undo()
        assertVecClose(Vec3(3f, 1f, 0f), node.worldPosition())
    }

    @Test
    public fun snapAndDropToFloor() {
        val session = sessionWith("A" to Vec3(1.13f, 2.4f, -0.62f))
        selectAll(session)
        MultiTransform.snapSelectionToGrid(session, 0.25f)
        val a = session.scene.root.findByName("A")!!
        assertVecClose(Vec3(1.25f, 2.5f, -0.5f), a.worldPosition())
        MultiTransform.dropSelectionToFloor(session)
        assertEquals(0f, MultiTransform.worldBox(a).first.y, 0.001f)
    }

    @Test
    public fun gizmoDragSelectionTranslatesWholeSelectionFromStart() {
        val session = sessionWith("A" to Vec3(0f, 0f, 0f), "B" to Vec3(2f, 0f, 0f))
        selectAll(session)
        val nodes = MultiTransform.targets(session)
        val starts = nodes.map { it.localTransform }
        val applied =
            MultiTransform.gizmoDragSelection(
                session,
                nodes,
                starts,
                GizmoMode.TRANSLATE,
                GizmoAxis.X,
                Vec3(1.5f, 9f, 9f),
                pivotWorld = Vec3(1f, 0f, 0f),
            )
        assertEquals(2, applied)
        assertVecClose(Vec3(1.5f, 0f, 0f), nodes[0].worldPosition())
        assertVecClose(Vec3(3.5f, 0f, 0f), nodes[1].worldPosition())
        assertEquals(1, session.commands.undoDepth)
        session.undo()
        assertVecClose(Vec3(0f, 0f, 0f), nodes[0].worldPosition())
    }

    @Test
    public fun gizmoDragRotateAboutPivot() {
        val session = sessionWith("A" to Vec3(2f, 0f, 0f), "B" to Vec3(4f, 0f, 0f))
        selectAll(session)
        val nodes = MultiTransform.targets(session)
        MultiTransform.gizmoDragSelection(
            session,
            nodes,
            nodes.map { it.localTransform },
            GizmoMode.ROTATE,
            GizmoAxis.Y,
            Vec3(0f, (PI / 2).toFloat(), 0f),
            pivotWorld = Vec3(3f, 0f, 0f),
        )
        assertVecClose(Vec3(3f, 0f, 1f), nodes[0].worldPosition())
        assertVecClose(Vec3(3f, 0f, -1f), nodes[1].worldPosition())
    }

    @Test
    public fun linearGridRadialArrays() {
        val session = sessionWith("Crate" to Vec3(0f, 0.5f, 0f))
        val crate = session.scene.root.findByName("Crate")!!
        session.select(crate)
        val linear = MultiTransform.duplicateLinearArray(session, 3, Vec3(2f, 0f, 0f))
        assertEquals(3, linear.size)
        assertEquals(listOf(2f, 4f, 6f), linear.map { it.worldPosition().x })
        assertEquals(linear, session.selection)
        session.undo()
        assertEquals(1, session.scene.root.children.size)

        session.select(crate)
        val grid = MultiTransform.duplicateGridArray(session, 3, 2, Vec3(2f, 0f, 2f))
        assertEquals(5, grid.size)
        session.undo()
        assertEquals(1, session.scene.root.children.size)

        // Radial: move crate off-centre first.
        crate.localTransform = Transform(position = Vec3(4f, 0f, 0f))
        session.select(crate)
        val radial = MultiTransform.duplicateRadialArray(session, 4, Vec3.ZERO)
        assertEquals(3, radial.size)
        val positions = radial.map { it.worldPosition() }
        assertVecClose(Vec3(0f, 0f, -4f), positions[0])
        assertVecClose(Vec3(-4f, 0f, 0f), positions[1])
        assertVecClose(Vec3(0f, 0f, 4f), positions[2])
        // Names stay unique across copies.
        val names =
            session.scene.root.children
                .map { it.name }
        assertEquals(names.size, names.distinct().size)
        session.undo()
        assertEquals(1, session.scene.root.children.size)
    }

    @Test
    public fun nestedParentWorldToLocalRoundTrip() {
        val scene = Scene("Test")
        val parent =
            SceneNode(
                "Parent",
                Transform(
                    position = Vec3(10f, 0f, 0f),
                    rotation = Quat.axisAngle(Vec3.UP, (PI / 2).toFloat()),
                    scale = Vec3(2f, 2f, 2f),
                ),
            )
        val child = SceneNode("Child", Transform(position = Vec3(1f, 0f, 0f)))
        parent.addChild(child)
        scene.root.addChild(parent)
        val session = EditorSession(scene = scene)
        session.select(child)
        // World position starts at parent pos + R*(2*1,0,0) = (10,0,-2).
        assertVecClose(Vec3(10f, 0f, -2f), child.worldPosition())
        MultiTransform.snapSelectionToGrid(session, 1f)
        assertVecClose(Vec3(10f, 0f, -2f), child.worldPosition())
        // Move via gizmo drag in world X by +2.
        val nodes = listOf(child)
        MultiTransform.gizmoDragSelection(
            session,
            nodes,
            nodes.map { it.localTransform },
            GizmoMode.TRANSLATE,
            GizmoAxis.FREE,
            Vec3(2f, 0f, 0f),
            pivotWorld = child.worldPosition(),
        )
        assertVecClose(Vec3(12f, 0f, -2f), child.worldPosition())
    }

    @Test
    public fun emptySelectionIsNoOp() {
        val session = sessionWith("A" to Vec3.ZERO)
        assertEquals(0, MultiTransform.rotateSelection(session, Vec3.UP, 1f))
        assertEquals(0, MultiTransform.alignSelection(session, WorldAxis.X, AlignMode.CENTER))
        assertEquals(0, session.commands.undoDepth)
    }
}

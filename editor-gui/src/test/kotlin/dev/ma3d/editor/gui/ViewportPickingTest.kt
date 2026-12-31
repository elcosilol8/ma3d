package dev.ma3d.editor.gui

import dev.ma3d.core.Scene
import dev.ma3d.core.SceneNode
import dev.ma3d.editor.GizmoMode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ViewportPickingTest {
    private fun sceneWith(vararg nodes: Pair<String, Transform>): Scene {
        val scene = Scene("Test")
        for ((name, transform) in nodes) {
            scene.root.addChild(SceneNode(name, transform))
        }
        return scene
    }

    @Test
    public fun raycastPicksClosestBoxNotNearestCentre() {
        // Big ground behind, small crate in front: centre-distance picking
        // would choose the ground (its centre is nearer the click ray
        // origin projection); raycast must choose the crate.
        val scene =
            sceneWith(
                "Ground" to
                    Transform(
                        position = Vec3(0f, -0.5f, 0f),
                        scale = Vec3(24f, 1f, 24f),
                    ),
                "Crate" to Transform(position = Vec3(0f, 0.5f, 2f)),
            )
        val camera = OrbitCamera(target = Vec3(0f, 0.5f, 0f), yawDegrees = 0f, pitchDegrees = 10f, distance = 10f)
        val projector = Projector(camera, 800f, 600f)
        val crateScreen = projector.project(Vec3(0f, 0.5f, 2f))
        val ray = projector.rayThrough(crateScreen.x, crateScreen.y)
        val hit = ScenePicker.pick(scene.root, ray)
        assertNotNull(hit)
        assertEquals("Crate", hit.node.name)
        assertTrue(hit.distance > 0f)
        // Normal faces the camera (positive Z-ish).
        assertTrue(hit.normal.z > 0.5f, "normal=${hit.normal}")
        val all = ScenePicker.pickAll(scene.root, ray)
        assertEquals(listOf("Crate", "Ground"), all.map { it.node.name })
    }

    @Test
    public fun raycastMissReturnsNull() {
        val scene = sceneWith("Crate" to Transform(position = Vec3(0f, 0f, 0f)))
        val ray = ViewportRay(Vec3(0f, 5f, 10f), Vec3(0f, 1f, 0f))
        assertNull(ScenePicker.pick(scene.root, ray))
    }

    @Test
    public fun rayVsUnitCubeSlab() {
        val hit =
            ScenePicker.rayVsUnitCube(Vec3(0f, 0f, 5f), Vec3(0f, 0f, -1f))
        assertNotNull(hit)
        assertEquals(4.5f, hit.first, 0.001f)
        assertEquals(Vec3(0f, 0f, 1f), hit.second)
        assertNull(ScenePicker.rayVsUnitCube(Vec3(5f, 0f, 5f), Vec3(0f, 0f, -1f)))
        // Inside the cube.
        val inside = ScenePicker.rayVsUnitCube(Vec3(0.1f, 0f, 0f), Vec3(1f, 0f, 0f))
        assertNotNull(inside)
        assertEquals(0f, inside.first, 0.001f)
    }

    @Test
    public fun rayVsSpherePlaneTriangle() {
        val ray = ViewportRay(Vec3(0f, 0f, 10f), Vec3(0f, 0f, -1f))
        assertEquals(9f, ScenePicker.rayVsSphere(ray, Vec3.ZERO, 1f)!!, 0.001f)
        assertEquals(
            10f,
            ScenePicker.rayVsPlane(ray, Vec3.ZERO, Vec3.UNIT_Z)!!,
            0.001f,
        )
        val triangle =
            ScenePicker.rayVsTriangle(
                ray,
                Vec3(-1f, -1f, 0f),
                Vec3(1f, -1f, 0f),
                Vec3(0f, 1f, 0f),
            )
        assertNotNull(triangle)
        assertEquals(10f, triangle.first, 0.001f)
        assertNull(
            ScenePicker.rayVsTriangle(
                ViewportRay(Vec3(5f, 5f, 10f), Vec3(0f, 0f, -1f)),
                Vec3(-1f, -1f, 0f),
                Vec3(1f, -1f, 0f),
                Vec3(0f, 1f, 0f),
            ),
        )
    }

    @Test
    public fun marqueeModes() {
        val scene =
            sceneWith(
                "A" to Transform(position = Vec3(-2f, 0f, 0f)),
                "B" to Transform(position = Vec3(0f, 0f, 0f)),
                "C" to Transform(position = Vec3(2f, 0f, 0f)),
            )
        val camera = OrbitCamera(yawDegrees = 0f, pitchDegrees = 0f, distance = 10f)
        val projector = Projector(camera, 800f, 600f)
        val centreB = projector.project(Vec3.ZERO)
        val rect =
            ScreenRect(centreB.x - 60f, centreB.y - 60f, centreB.x + 60f, centreB.y + 60f)
        val byCenter = MarqueeSelection.select(scene.root, projector, rect, MarqueeMode.CENTER)
        assertEquals(listOf("B"), byCenter.map { it.name })
        val wide =
            ScreenRect(centreB.x - 400f, centreB.y - 100f, centreB.x + 400f, centreB.y + 100f)
        val all = MarqueeSelection.select(scene.root, projector, wide, MarqueeMode.FULLY_INSIDE)
        assertEquals(3, all.size)
        // Direction-sensitive: right-to-left drag = crossing selection.
        val crossingRect = ScreenRect(rect.x1, rect.y0, rect.x0, rect.y1)
        val crossing =
            MarqueeSelection.select(
                scene.root,
                projector,
                crossingRect,
                directionSensitive = true,
            )
        assertTrue(crossing.any { it.name == "B" })
    }

    @Test
    public fun gizmoHandlePicking() {
        val camera = OrbitCamera(yawDegrees = -30f, pitchDegrees = 20f, distance = 10f)
        val projector = Projector(camera, 800f, 600f)
        val rig = GizmoRig(Vec3.ZERO, GizmoMode.TRANSLATE)
        val centre = projector.project(Vec3.ZERO)
        assertEquals(
            GizmoHandle.CENTER,
            rig.pickHandle(projector, centre.x, centre.y),
        )
        val tipX = rig.axisTip(GizmoHandle.AXIS_X, projector)!!
        val tipScreen = projector.project(tipX)
        assertEquals(
            GizmoHandle.AXIS_X,
            rig.pickHandle(projector, tipScreen.x, tipScreen.y),
        )
        val planeCentre = rig.planeCentre(GizmoHandle.PLANE_XY, projector)!!
        val planeScreen = projector.project(planeCentre)
        assertEquals(
            GizmoHandle.PLANE_XY,
            rig.pickHandle(projector, planeScreen.x, planeScreen.y),
        )
        assertEquals(GizmoHandle.NONE, rig.pickHandle(projector, 5f, 5f))
    }

    @Test
    public fun gizmoDragTranslateAlongAxis() {
        val camera = OrbitCamera(yawDegrees = 0f, pitchDegrees = 0f, distance = 10f)
        val projector = Projector(camera, 800f, 600f)
        val rig = GizmoRig(Vec3.ZERO, GizmoMode.TRANSLATE)
        val centre = projector.project(Vec3.ZERO)
        val startRay = projector.rayThrough(centre.x, centre.y)
        val session =
            GizmoDragSession(rig, GizmoHandle.AXIS_X, startRay, camera.basis().forward)
        // Drag 100px right: world delta along +X only.
        val delta = session.deltaFor(projector.rayThrough(centre.x + 100f, centre.y))
        assertTrue(delta.x > 0.5f, "delta=$delta")
        assertEquals(0f, delta.y, 0.001f)
        assertEquals(0f, delta.z, 0.001f)
        // Dragging vertically does not move an X-axis drag.
        val vertical = session.deltaFor(projector.rayThrough(centre.x, centre.y - 100f))
        assertTrue(abs(vertical.x) < 0.05f, "vertical=$vertical")
    }

    @Test
    public fun gizmoDragPlaneAndRotateAndScale() {
        val camera = OrbitCamera(yawDegrees = 0f, pitchDegrees = 30f, distance = 10f)
        val projector = Projector(camera, 800f, 600f)
        val centre = projector.project(Vec3.ZERO)
        val startRay = projector.rayThrough(centre.x, centre.y)

        val planeRig = GizmoRig(Vec3.ZERO, GizmoMode.TRANSLATE)
        val planeSession =
            GizmoDragSession(planeRig, GizmoHandle.PLANE_XZ, startRay, camera.basis().forward)
        val planeDelta =
            planeSession.deltaFor(projector.rayThrough(centre.x + 80f, centre.y - 40f))
        assertEquals(0f, planeDelta.y, 0.001f)
        assertTrue(abs(planeDelta.x) > 0.1f)

        val rotateRig = GizmoRig(Vec3.ZERO, GizmoMode.ROTATE)
        val rotateSession =
            GizmoDragSession(rotateRig, GizmoHandle.AXIS_Y, startRay, camera.basis().forward)
        val rotateDelta =
            rotateSession.deltaFor(projector.rayThrough(centre.x + 120f, centre.y))
        assertTrue(abs(rotateDelta.y) > 0.05f, "rotateDelta=$rotateDelta")
        assertEquals(0f, rotateDelta.x, 0.001f)

        val scaleRig = GizmoRig(Vec3.ZERO, GizmoMode.SCALE)
        val tip = scaleRig.axisTip(GizmoHandle.AXIS_X, projector)!!
        val tipScreen = projector.project(tip)
        val scaleSession =
            GizmoDragSession(
                scaleRig,
                GizmoHandle.CENTER,
                projector.rayThrough(tipScreen.x, tipScreen.y),
                camera.basis().forward,
            )
        val scaleDelta =
            scaleSession.deltaFor(projector.rayThrough(tipScreen.x + 60f, tipScreen.y))
        assertTrue(scaleDelta.x > 0f, "scaleDelta=$scaleDelta")
        assertEquals(scaleDelta.x, scaleDelta.y, 0.001f)
    }

    @Test
    public fun pointSegmentDistanceMath() {
        assertEquals(3f, pointSegmentDistance(5f, 3f, 0f, 0f, 10f, 0f), 0.001f)
        assertEquals(5f, pointSegmentDistance(-3f, 4f, 0f, 0f, 10f, 0f), 0.001f)
        assertEquals(0f, pointSegmentDistance(5f, 0f, 0f, 0f, 10f, 0f), 0.001f)
    }
}

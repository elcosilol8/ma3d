package dev.ma3d.editor.gui

import dev.ma3d.core.SceneNode
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Viewport camera/projection/picking math tests. */
public class ViewportMathTest {
    @Test
    public fun eyePositionFromOrbitAngles() {
        val camera = OrbitCamera(target = Vec3.ZERO, yawDegrees = 0f, pitchDegrees = 0f, distance = 10f)
        val eye = camera.eye()
        assertTrue(abs(eye.x) < 0.001f)
        assertTrue(abs(eye.y) < 0.001f)
        assertTrue(abs(eye.z - 10f) < 0.001f)
        val top = OrbitCamera(yawDegrees = 0f, pitchDegrees = 90f, distance = 10f)
        assertTrue(top.eye().y > 9.9f)
    }

    @Test
    public fun basisIsOrthonormal() {
        val basis = OrbitCamera(yawDegrees = -38f, pitchDegrees = 26f).basis()
        assertTrue(abs(basis.right.length() - 1f) < 0.001f)
        assertTrue(abs(basis.up.length() - 1f) < 0.001f)
        assertTrue(abs(basis.forward.length() - 1f) < 0.001f)
        assertTrue(abs(basis.right.dot(basis.up)) < 0.001f)
        assertTrue(abs(basis.right.dot(basis.forward)) < 0.001f)
        assertTrue(abs(basis.up.dot(basis.forward)) < 0.001f)
    }

    @Test
    public fun targetProjectsToViewportCentre() {
        val camera = OrbitCamera(target = Vec3(1f, 2f, 3f), distance = 12f)
        val projector = Projector(camera, 800f, 600f)
        val projected = projector.project(Vec3(1f, 2f, 3f))
        assertTrue(projected.inFront)
        assertTrue(abs(projected.x - 400f) < 0.01f)
        assertTrue(abs(projected.y - 300f) < 0.01f)
        assertTrue(abs(projected.depth - 12f) < 0.01f)
        assertTrue(projector.isOnScreen(Vec3(1f, 2f, 3f)))
    }

    @Test
    public fun pointsBehindCameraAreFlagged() {
        val camera = OrbitCamera(yawDegrees = 0f, pitchDegrees = 0f, distance = 10f)
        val projector = Projector(camera, 800f, 600f)
        // Eye sits at +Z looking at the origin; +Z beyond the eye is behind.
        val behind = projector.project(Vec3(0f, 0f, 30f))
        assertFalse(behind.inFront)
        assertFalse(projector.isOnScreen(Vec3(0f, 0f, 30f)))
    }

    @Test
    public fun orbitClampsPitchAndWrapsYaw() {
        val camera = OrbitCamera(yawDegrees = 170f, pitchDegrees = 80f)
        val orbited = camera.orbit(30f, 30f)
        assertEquals(-160f, orbited.yawDegrees)
        assertEquals(OrbitCamera.MAX_PITCH, orbited.pitchDegrees)
        val under = camera.orbit(0f, -200f)
        assertEquals(-OrbitCamera.MAX_PITCH, under.pitchDegrees)
    }

    @Test
    public fun dollyClampsDistance() {
        val camera = OrbitCamera(distance = 10f)
        assertEquals(5f, camera.dolly(0.5f).distance)
        assertEquals(OrbitCamera.MIN_DISTANCE, camera.dolly(0.0001f).distance)
        assertEquals(OrbitCamera.MAX_DISTANCE, camera.dolly(1000f).distance)
    }

    @Test
    public fun frameFitsBoundingSphere() {
        val camera = OrbitCamera(distance = 100f)
        val framed = camera.frame(Vec3(2f, 1f, 0f), radius = 5f)
        assertEquals(Vec3(2f, 1f, 0f), framed.target)
        // Sphere of radius 5 at fov 50 needs 5 / tan(25°) ≈ 10.7, plus margin.
        assertTrue(framed.distance in 11.5f..13.5f, "distance was ${framed.distance}")
        val projector = Projector(framed, 800f, 600f)
        assertTrue(projector.isOnScreen(Vec3(2f, 6f, 0f)))
        assertTrue(projector.isOnScreen(Vec3(2f, -4f, 0f)))
    }

    @Test
    public fun panMovesTargetInCameraPlane() {
        val camera = OrbitCamera(yawDegrees = 0f, pitchDegrees = 0f, distance = 10f)
        val panned = camera.pan(rightAmount = 2f, upAmount = 3f)
        assertTrue(abs(panned.target.x - 2f) < 0.001f)
        assertTrue(abs(panned.target.y - 3f) < 0.001f)
        assertTrue(abs(panned.target.z) < 0.001f)
    }

    @Test
    public fun pickingFindsNearestNodeCentre() {
        val root = SceneNode("Root")
        val left = SceneNode("Left", Transform(position = Vec3(-2f, 0f, 0f)))
        val right = SceneNode("Right", Transform(position = Vec3(2f, 0f, 0f)))
        root.addChild(left)
        root.addChild(right)
        val camera = OrbitCamera(yawDegrees = 0f, pitchDegrees = 0f, distance = 10f)
        val projector = Projector(camera, 800f, 600f)
        val nodes = sceneWorldPositions(root)
        val leftScreen = projector.project(Vec3(-2f, 0f, 0f))
        assertEquals(left, pickNode(projector, nodes, leftScreen.x, leftScreen.y))
        val rightScreen = projector.project(Vec3(2f, 0f, 0f))
        assertEquals(right, pickNode(projector, nodes, rightScreen.x + 5f, rightScreen.y))
        // Far from every centre: no pick.
        assertNull(pickNode(projector, nodes, 10f, 10f))
    }

    @Test
    public fun rayThroughCentreHitsTarget() {
        val camera = OrbitCamera(target = Vec3(0f, 1f, 0f), distance = 10f)
        val projector = Projector(camera, 800f, 600f)
        val ray = projector.rayThrough(400f, 300f)
        assertTrue(ray.distanceToPoint(Vec3(0f, 1f, 0f)) < 0.001f)
        assertTrue(abs(ray.closestParameter(Vec3(0f, 1f, 0f)) - 10f) < 0.01f)
    }

    @Test
    public fun boundingSphereOfPoints() {
        val sphere = boundingSphere(listOf(Vec3(-2f, 0f, 0f), Vec3(2f, 0f, 0f), Vec3(0f, 3f, 0f)))
        assertEquals(Vec3(0f, 1.5f, 0f), sphere.center)
        assertTrue(sphere.radius >= 2.5f)
        val empty = boundingSphere(emptyList())
        assertEquals(Vec3.ZERO, empty.center)
        assertEquals(1f, empty.radius)
    }

    @Test
    public fun groundGridSegmentsAreSymmetric() {
        val segments = groundGridSegments(extent = 4f, step = 1f, majorEvery = 2)
        // 9 lines per axis.
        assertEquals(18, segments.size)
        assertTrue(segments.any { it.third })
        assertTrue(segments.all { abs(it.first.x) <= 4f && abs(it.second.z) <= 4f })
    }

    @Test
    public fun nodeBoxCornersFollowWorldTransform() {
        val parent = SceneNode("Parent", Transform(position = Vec3(10f, 0f, 0f)))
        val child =
            SceneNode(
                "Child",
                Transform(position = Vec3(0f, 2f, 0f), scale = Vec3(2f, 2f, 2f)),
            )
        parent.addChild(child)
        val corners = nodeBoxCorners(child)
        assertEquals(8, corners.size)
        val centre =
            corners.fold(Vec3.ZERO) { acc, corner -> acc + corner } * (1f / corners.size)
        assertTrue(centre.distanceTo(Vec3(10f, 2f, 0f)) < 0.001f)
        val maxX = corners.maxOf { it.x }
        assertTrue(abs(maxX - 11f) < 0.001f)
    }

    @Test
    public fun screenDragConvertsToWorld() {
        val camera = OrbitCamera(yawDegrees = 0f, pitchDegrees = 0f, distance = 10f)
        val projector = Projector(camera, 800f, 600f)
        val world = screenDragToWorld(projector, depth = 10f, deltaXPixels = 100f, deltaYPixels = 0f)
        assertTrue(world.x > 0f)
        assertTrue(abs(world.y) < 0.001f)
        val up = screenDragToWorld(projector, depth = 10f, deltaXPixels = 0f, deltaYPixels = -100f)
        assertTrue(up.y > 0f)
    }

    @Test
    public fun snappingHelpers() {
        assertEquals(1.25f, snapValue(1.3f, 0.25f))
        assertEquals(1.3f, snapValue(1.3f, 0f))
        assertEquals(Vec3(1f, 2f, 3f), snapVector(Vec3(1.1f, 1.9f, 3.2f), 0.5f))
        assertEquals(-170f, wrapDegrees(190f))
        assertEquals(170f, wrapDegrees(-190f))
        assertEquals(180f, wrapDegrees(180f))
    }

    @Test
    public fun demoSceneProjectsOnScreen() {
        val state = EditorGuiState()
        val projector = Projector(state.camera, 1100f, 700f)
        val positions = sceneWorldPositions(state.session.scene.root)
        val onScreen = positions.count { projector.isOnScreen(it.second) }
        assertTrue(onScreen >= positions.size - 4, "$onScreen/${positions.size} on screen")
        assertNotNull(pickNode(projector, positions, 550f, 350f, maxDistancePixels = 400f))
    }
}

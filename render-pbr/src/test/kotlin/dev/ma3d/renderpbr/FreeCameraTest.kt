package dev.ma3d.renderpbr

import dev.ma3d.math.MathKit
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FreeCameraTest {
    private fun assertVecClose(
        expected: Vec3,
        actual: Vec3,
        epsilon: Float = 1e-5f,
    ) {
        assertTrue(
            MathKit.approxEquals(expected, actual, epsilon),
            "expected $expected, got $actual",
        )
    }

    @Test fun `default camera looks down negative z`() {
        val camera = FreeCamera(position = Vec3.ZERO)
        assertVecClose(Vec3(0f, 0f, -1f), camera.forward())
        assertVecClose(Vec3(1f, 0f, 0f), camera.right())
        assertVecClose(Vec3(0f, 1f, 0f), camera.up())
    }

    @Test fun `wasd style movement follows view direction`() {
        val camera = FreeCamera(position = Vec3(0f, 1f, 5f))
        camera.moveForward(2f)
        assertVecClose(Vec3(0f, 1f, 3f), camera.position)
        camera.moveRight(1.5f)
        assertVecClose(Vec3(1.5f, 1f, 3f), camera.position)
        camera.moveUp(-0.5f)
        assertVecClose(Vec3(1.5f, 0.5f, 3f), camera.position)
        camera.moveLocal(forwardAmount = -1f, rightAmount = -1.5f, upAmount = 0.5f)
        assertVecClose(Vec3(0f, 1f, 4f), camera.position)
    }

    @Test fun `yaw turns left and pitch looks up with clamping`() {
        val camera = FreeCamera(position = Vec3.ZERO)
        camera.look(deltaYaw = MathKit.PI / 2f, deltaPitch = 0f)
        assertVecClose(Vec3(-1f, 0f, 0f), camera.forward(), 1e-6f)
        camera.moveForward(3f)
        assertVecClose(Vec3(-3f, 0f, 0f), camera.position, 1e-5f)

        val pitched = FreeCamera(position = Vec3.ZERO)
        pitched.look(deltaYaw = 0f, deltaPitch = 10f)
        assertEquals(FreeCamera.MAX_PITCH, pitched.pitchRadians)
        assertTrue(pitched.forward().y > 0.99f)
        pitched.look(deltaYaw = 0f, deltaPitch = -20f)
        assertEquals(-FreeCamera.MAX_PITCH, pitched.pitchRadians)
    }

    @Test fun `view matrix puts points in front at negative z`() {
        val camera = FreeCamera(position = Vec3(1f, 2f, 3f), pitchRadians = -0.3f)
        val inFront = camera.position + camera.forward() * 5f
        val viewSpace = camera.viewMatrix().transformPoint(inFront)
        assertEquals(0f, viewSpace.x, 1e-5f)
        assertEquals(0f, viewSpace.y, 1e-5f)
        assertEquals(-5f, viewSpace.z, 1e-5f)
        val atCamera = camera.viewMatrix().transformPoint(camera.position)
        assertVecClose(Vec3.ZERO, atCamera, 1e-5f)
    }

    @Test fun `projection and render camera bridge`() {
        val camera = FreeCamera(position = Vec3.ZERO)
        val renderCamera = camera.toRenderCamera(aspect = 16f / 9f)
        assertEquals(Vec3.ZERO, renderCamera.position)
        // A point on the near plane center projects to NDC z = -1 (OpenGL style).
        val nearPoint = Vec3(0f, 0f, -camera.near)
        val projected = renderCamera.viewProjection().transformPoint(nearPoint)
        assertEquals(-1f, projected.z, 1e-4f)
        val farPoint = Vec3(0f, 0f, -camera.far)
        assertEquals(1f, renderCamera.viewProjection().transformPoint(farPoint).z, 1e-4f)
    }

    @Test fun `center ray follows forward and corner rays are symmetric`() {
        val camera = FreeCamera(position = Vec3(0f, 2f, 6f), pitchRadians = -0.2f)
        val center = camera.rayForUv(0.5f, 0.5f, aspect = 1.5f)
        assertVecClose(camera.forward(), center.direction, 1e-6f)
        assertEquals(camera.position, center.origin)

        val left = camera.rayForUv(0f, 0.5f, aspect = 1.5f).direction
        val right = camera.rayForUv(1f, 0.5f, aspect = 1.5f).direction
        assertTrue(abs(left.dot(camera.right()) + right.dot(camera.right())) < 1e-6f)
        val pixelRay = camera.rayForPixel(32, 24, 65, 49)
        assertVecClose(camera.forward(), pixelRay.direction, 1e-5f)
    }
}

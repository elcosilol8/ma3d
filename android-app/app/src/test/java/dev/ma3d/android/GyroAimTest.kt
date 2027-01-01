package dev.ma3d.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

public class GyroAimTest {
    @Test
    public fun calibrationAndLandscapeYaw() {
        val gyro = GyroAim(sensitivityDegreesPerTurn = 360f)
        repeat(40) { gyro.calibrate(0.01f, 0f, 0f) }
        assertTrue(gyro.isCalibrated)
        var totalYaw = 0f
        repeat(20) {
            totalYaw += gyro.update(0.016f, 0.01f, 0f, -1f, surfaceRotation = 1).x
        }
        assertTrue("yaw accumulated: $totalYaw", totalYaw > 5f)
    }

    @Test
    public fun ratchetFreezesAim() {
        val gyro = GyroAim()
        gyro.ratchet(held = true)
        assertEquals(Vec2.ZERO, gyro.update(0.016f, 0f, 0f, -1f, surfaceRotation = 1))
        gyro.ratchet(held = false)
        gyro.resetAim()
        assertEquals(0f, gyro.aimYawDegrees)
    }

    @Test
    public fun stillDetectionAndScenePan() {
        val gyro = GyroAim()
        assertTrue(gyro.isStill(0.001f, -0.001f, 0f))
        assertTrue(!gyro.isStill(0.5f, 0f, 0f))
        val scene = DemoScene()
        scene.resize(1000, 500)
        scene.applyGyroAim(Vec2(10f, 5f))
        assertTrue(scene.gyroPan.x > 0f)
        assertTrue(scene.gyroPan.y < 0f)
        // Pan clamps to the surface.
        scene.applyGyroAim(Vec2(10_000f, 0f))
        assertEquals(500f, scene.gyroPan.x)
    }
}

package dev.ma3d.android

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class LifecycleCoordinatorTest {
    @Test
    public fun frameLoopNeedsResumeAndSurface() {
        val coordinator = LifecycleCoordinator()
        coordinator.onCreate(restoredState = false)
        coordinator.onStart()
        val resumed = coordinator.onResume()
        assertFalse(resumed.runFrameLoop, "no surface yet")
        val withSurface = coordinator.onSurfaceCreated(2400, 1080)
        assertTrue(withSurface.runFrameLoop)
        assertTrue(withSurface.refreshAccessibilityTree)
        val paused = coordinator.onPause()
        assertFalse(paused.runFrameLoop)
        assertTrue(paused.clearHeldInput)
        assertTrue(paused.saveState)
        assertEquals(1, coordinator.pauseCount)
    }

    @Test
    public fun focusLossClearsInputAndSaves() {
        val coordinator = LifecycleCoordinator()
        coordinator.onCreate(false)
        coordinator.onStart()
        coordinator.onResume()
        coordinator.onSurfaceCreated(1080, 2400)
        val focused = coordinator.onWindowFocusChanged(true)
        assertTrue(focused.acceptInput)
        assertTrue(coordinator.isInteractive)
        val unfocused = coordinator.onWindowFocusChanged(false)
        assertFalse(unfocused.acceptInput)
        assertTrue(unfocused.clearHeldInput)
        assertTrue(unfocused.saveState)
        assertFalse(coordinator.isInteractive)
    }

    @Test
    public fun trimSeverityMappingAndDirectives() {
        val coordinator = LifecycleCoordinator()
        coordinator.onCreate(false)
        assertEquals(TrimSeverity.NONE, coordinator.severityForTrimLevel(0))
        assertEquals(TrimSeverity.MODERATE, coordinator.severityForTrimLevel(5))
        assertEquals(TrimSeverity.CRITICAL, coordinator.severityForTrimLevel(15))
        assertEquals(TrimSeverity.CRITICAL, coordinator.severityForTrimLevel(80))
        val moderate = coordinator.onTrimMemory(TrimSeverity.MODERATE)
        assertTrue(moderate.shedCaches)
        assertFalse(moderate.saveState)
        val critical = coordinator.onTrimMemory(TrimSeverity.CRITICAL)
        assertTrue(critical.shedCaches)
        assertTrue(critical.saveState)
        assertTrue(critical.clearHeldInput)
    }

    @Test
    public fun eventsAfterDestroyAreIgnored() {
        val coordinator = LifecycleCoordinator()
        coordinator.onCreate(false)
        coordinator.onStart()
        coordinator.onResume()
        coordinator.onDestroy()
        assertEquals(CoordinatorPhase.DESTROYED, coordinator.phase)
        val late = coordinator.onResume()
        assertFalse(late.runFrameLoop)
        assertEquals(1, coordinator.ignoredAfterDestroy)
        assertEquals(1, coordinator.resumeCount, "late resume must not count")
    }

    @Test
    public fun configChangeAndResizeRefreshTree() {
        val coordinator = LifecycleCoordinator()
        coordinator.onCreate(true)
        coordinator.onSurfaceCreated(2400, 1080)
        val sameSize = coordinator.onSurfaceChanged(2400, 1080)
        assertFalse(sameSize.refreshAccessibilityTree)
        val resized = coordinator.onSurfaceChanged(1080, 2400)
        assertTrue(resized.refreshAccessibilityTree)
        val config = coordinator.onConfigurationChanged()
        assertTrue(config.refreshAccessibilityTree)
        assertEquals(1, coordinator.configChanges)
        val destroyed = coordinator.onSurfaceDestroyed()
        assertFalse(destroyed.runFrameLoop)
        assertFalse(coordinator.surfaceAlive)
    }

    @Test
    public fun deviceRegistryElectsAndPromotesGamepad() {
        val registry = InputDeviceRegistryModel()
        assertTrue(registry.shouldShowTouchControls())
        assertTrue(registry.onDeviceAdded(InputDeviceModel(3, "Pad A", InputDeviceKindModel.GAMEPAD)))
        assertTrue(registry.onDeviceAdded(InputDeviceModel(4, "Pad B", InputDeviceKindModel.GAMEPAD)))
        assertFalse(registry.onDeviceAdded(InputDeviceModel(3, "Pad A", InputDeviceKindModel.GAMEPAD)))
        assertEquals(3, registry.primaryGamepadId)
        assertFalse(registry.shouldShowTouchControls())
        assertTrue(registry.onDeviceRemoved(3))
        assertEquals(4, registry.primaryGamepadId, "next gamepad is promoted")
        assertTrue(registry.onDeviceRemoved(4))
        assertEquals(-1, registry.primaryGamepadId)
        assertTrue(registry.shouldShowTouchControls())
        assertFalse(registry.onDeviceRemoved(99))
        registry.onDeviceAdded(InputDeviceModel(5, "Keys", InputDeviceKindModel.KEYBOARD))
        assertEquals(1, registry.connectedCount())
        assertEquals(0, registry.gamepadCount())
    }

    @Test
    public fun announcementThrottleSuppressesRepeatsAndBursts() {
        val throttle = AnnouncementThrottle(cooldownMs = 1000L, burstLimit = 3, burstWindowMs = 5000L)
        assertTrue(throttle.shouldSpeak("Enemy ahead", assertive = false, nowMs = 0L))
        assertFalse(throttle.shouldSpeak("Enemy ahead", assertive = false, nowMs = 500L))
        assertTrue(throttle.shouldSpeak("Enemy ahead", assertive = true, nowMs = 600L), "assertive always passes")
        assertTrue(throttle.shouldSpeak("Low health", assertive = false, nowMs = 700L))
        assertTrue(throttle.shouldSpeak("Checkpoint", assertive = false, nowMs = 800L))
        assertFalse(throttle.shouldSpeak("Ammo low", assertive = false, nowMs = 900L), "burst cap")
        assertTrue(throttle.shouldSpeak("Ammo low", assertive = false, nowMs = 6000L), "window slides")
        assertFalse(throttle.shouldSpeak("  ", assertive = false, nowMs = 7000L))
        assertTrue(throttle.suppressedCount >= 3L)
    }

    @Test
    public fun framePacingClassifiesJankAndClampsCatchUp() {
        val pacing = FramePacingModel(displayRefreshHz = 60.0, maxCatchUpSteps = 4)
        var time = 0L
        assertEquals(1, pacing.onFrame(time))
        repeat(30) {
            time += 16_666_667L
            assertEquals(1, pacing.onFrame(time))
        }
        assertEquals(0L, pacing.jankFrames)
        time += 50_000_000L
        val steps = pacing.onFrame(time)
        assertEquals(3, steps)
        assertEquals(1L, pacing.jankFrames)
        time += 500_000_000L
        assertEquals(4, pacing.onFrame(time), "catch-up is clamped, no spiral")
        assertTrue(pacing.droppedFrames > 0L)
        assertTrue(pacing.averageFrameMs() > 16.0)
        assertTrue(pacing.percentileFrameMs(50.0) in 16.0..17.5)
        pacing.reset()
        assertEquals(0L, pacing.frameCount)
    }

    @Test
    public fun gyroAimDeadzoneSmoothingAndClamp() {
        val gyro = GyroAimModel(sensitivity = 1.0f, deadzoneRadPerSecond = 0.05f, smoothing = 1f)
        gyro.onSample(0.01f, 0.01f, deltaSeconds = 0.016f)
        assertEquals(0f, gyro.yawDegrees, 0.001f, "tremor inside deadzone")
        repeat(60) { gyro.onSample(1.0f, 0f, deltaSeconds = 1f / 60f) }
        assertTrue(gyro.yawDegrees > 40f, "sustained yaw turns camera: ${gyro.yawDegrees}")
        repeat(600) { gyro.onSample(0f, 2.0f, deltaSeconds = 1f / 60f) }
        assertEquals(85f, gyro.pitchDegrees, 0.01f, "pitch clamps before flip")
        assertTrue(gyro.angularSpeedDegreesPerSecond() > 0f)
        gyro.recenter()
        assertEquals(0f, gyro.yawDegrees, 0.001f)
        assertTrue(abs(gyro.pitchDegrees) < 0.001f)
    }
}

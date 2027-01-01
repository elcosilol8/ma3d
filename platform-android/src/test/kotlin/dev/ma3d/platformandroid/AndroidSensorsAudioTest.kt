package dev.ma3d.platformandroid

import dev.ma3d.kmp.Vec3f
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class AndroidSensorsAudioTest {
    @Test
    public fun madgwickStaysLevelUnderGravityOnly() {
        val ahrs = MadgwickAhrs()
        repeat(200) {
            ahrs.update(
                ImuSample(Vec3f.ZERO, Vec3f(0f, 0f, 9.81f)),
                dtSeconds = 0.005f,
            )
        }
        val (pitch, roll, _) = ahrs.eulerDegrees()
        assertTrue(abs(pitch) < 2f, "pitch stays level: $pitch")
        assertTrue(abs(roll) < 2f, "roll stays level: $roll")
        assertEquals(200L, ahrs.sampleCount)
    }

    @Test
    public fun madgwickIntegratesYawRate() {
        val ahrs = MadgwickAhrs()
        // 1 rad/s around Z for one second, gravity along Z.
        repeat(200) {
            ahrs.update(
                ImuSample(Vec3f(0f, 0f, 1f), Vec3f(0f, 0f, 9.81f)),
                dtSeconds = 0.005f,
            )
        }
        val (_, _, yaw) = ahrs.eulerDegrees()
        assertTrue(abs(yaw - 57.3f) < 6f, "yaw integrates to ~57 degrees: $yaw")
    }

    @Test
    public fun madgwickClampsStalledCallbacks() {
        val ahrs = MadgwickAhrs()
        val before = ahrs.orientation
        ahrs.update(ImuSample(Vec3f(0f, 0f, 5f), Vec3f(0f, 0f, 9.81f)), dtSeconds = 10f)
        assertTrue(ahrs.orientation != before)
        val (_, _, yaw) = ahrs.eulerDegrees()
        assertTrue(abs(yaw) < 40f, "dt clamp prevents fling: $yaw")
        assertEquals(ahrs.orientation, ahrs.update(ImuSample(Vec3f.ZERO, Vec3f.ZERO), 0f))
    }

    @Test
    public fun gyroBiasEstimatorAveragesStillSamples() {
        val estimator = GyroBiasEstimator(requiredSamples = 10)
        repeat(10) { estimator.offer(Vec3f(0.01f, -0.02f, 0.005f)) }
        assertTrue(estimator.isCalibrated)
        val bias = estimator.bias()
        assertTrue(abs(bias.x - 0.01f) < 0.001f)
        assertTrue(abs(bias.y + 0.02f) < 0.001f)
        val corrected = estimator.correct(Vec3f(0.01f, -0.02f, 0.005f))
        assertTrue(corrected.length() < 0.001f)
        assertFalse(estimator.offer(Vec3f(2f, 0f, 0f)), "moving sample rejected")
        assertEquals(1, estimator.rejectedMovingSamples)
    }

    @Test
    public fun magnetometerCalibrationCentersField() {
        val calibration = MagnetometerCalibration()
        // Rotating in a 40 uT field with a (10, -5, 3) hard-iron offset.
        calibration.offer(Vec3f(50f, -5f, 3f))
        calibration.offer(Vec3f(-30f, -5f, 3f))
        calibration.offer(Vec3f(10f, 35f, 3f))
        calibration.offer(Vec3f(10f, -45f, 3f))
        calibration.offer(Vec3f(10f, -5f, 43f))
        calibration.offer(Vec3f(10f, -5f, -37f))
        val offset = calibration.offset()
        assertTrue(abs(offset.x - 10f) < 0.01f)
        assertTrue(abs(offset.y + 5f) < 0.01f)
        val calibrated = calibration.calibrate(Vec3f(50f, -5f, 3f))
        assertTrue(abs(calibrated.length() - 40f) < 2f, "field magnitude restored: $calibrated")
        assertTrue(calibration.isEarthLike(Vec3f(50f, -5f, 3f)))
        assertFalse(calibration.isEarthLike(Vec3f(500f, 0f, 0f)))
    }

    @Test
    public fun stylusAndPalmRejection() {
        val light = StylusSample(0f, 0f, pressure = 0.25f)
        val heavy = StylusSample(0f, 0f, pressure = 1f)
        assertTrue(heavy.brushScale() > light.brushScale())
        assertTrue(StylusSample(0f, 0f, 0.5f, tiltRadians = 1.2f).isShadingTilt())

        val palm = PalmRejection()
        // Large contact, no stylus: kept (could be a tablet thumb).
        assertFalse(palm.isPalm(touchSize = 0.5f, touchMajorPx = 200f, nowMillis = 1_000L))
        palm.onStylusActivity(1_000L)
        assertTrue(palm.isPalm(touchSize = 0.5f, touchMajorPx = 200f, nowMillis = 1_200L))
        // Small finger contact is never a palm.
        assertFalse(palm.isPalm(touchSize = 0.05f, touchMajorPx = 30f, nowMillis = 1_200L))
    }

    @Test
    public fun audioPolicyNegotiatesAndGrowsAfterUnderruns() {
        val policy = AudioOutputPolicy()
        val wired = policy.negotiate(48_000, framesPerBurst = 192, AudioRoute.WIRED_HEADSET)
        assertEquals(48_000, wired.sampleRateHz)
        assertEquals(384, wired.bufferFrames)
        assertTrue(wired.latencyMillis < 20.0)
        val bluetooth = policy.negotiate(48_000, framesPerBurst = 192, AudioRoute.BLUETOOTH_A2DP)
        assertTrue(bluetooth.bufferFrames > wired.bufferFrames)
        assertTrue(policy.isLatencyCriticalRoute(AudioRoute.BLUETOOTH_A2DP))
        assertFalse(policy.isLatencyCriticalRoute(AudioRoute.WIRED_HEADSET))
        policy.onUnderrun()
        val grown = policy.negotiate(48_000, framesPerBurst = 192, AudioRoute.WIRED_HEADSET)
        assertTrue(grown.bufferFrames > wired.bufferFrames)
        assertEquals(1, policy.underrunCount)
    }

    @Test
    public fun inputLatencyPercentilesAndBudget() {
        val tracker = InputLatencyTracker()
        for (i in 0 until 100) {
            tracker.record(eventTimeMillis = 1_000L, presentedTimeMillis = 1_000L + 10L + i / 10)
        }
        assertEquals(100, tracker.sampleCount)
        assertTrue(tracker.medianMillis() in 13.0..16.0)
        assertTrue(tracker.withinBudget())
        assertFalse(tracker.record(2_000L, 1_000L), "negative latency dropped")
        tracker.reset()
        assertEquals(0, tracker.sampleCount)
        assertFalse(tracker.withinBudget())
    }

    @Test
    public fun safeAreaFromCutouts() {
        val punchHole = CutoutRect(leftPx = 500, topPx = 0, rightPx = 560, bottomPx = 60)
        val insets =
            SafeAreaPolicy.insets(
                screenWidthPx = 1080,
                screenHeightPx = 2400,
                cutouts = listOf(punchHole),
                statusBarPx = 80,
                gestureBarPx = 40,
            )
        assertEquals(80, insets.top)
        assertEquals(40, insets.bottom)
        assertEquals(0, insets.left)
        val sideCutout = CutoutRect(leftPx = 0, topPx = 900, rightPx = 90, bottomPx = 1100)
        val landscape =
            SafeAreaPolicy.insets(2400, 1080, listOf(sideCutout))
        assertEquals(90, landscape.left)
        assertTrue(
            SafeAreaPolicy.rectAvoidsCutouts(
                CutoutRect(100, 100, 300, 200),
                listOf(sideCutout),
            ),
        )
        assertFalse(
            SafeAreaPolicy.rectAvoidsCutouts(
                CutoutRect(0, 950, 200, 1050),
                listOf(sideCutout),
            ),
        )
    }

    @Test
    public fun rumbleMixerEnvelopesAndSoftClips() {
        val mixer = RumbleMixer()
        mixer.submit(
            RumbleRequest("damage", lowFrequency = 1f, highFrequency = 0.2f, durationMillis = 200L, startMillis = 0L),
        )
        mixer.submit(
            RumbleRequest("engine", lowFrequency = 0.8f, highFrequency = 0.8f, durationMillis = 200L, startMillis = 0L),
        )
        val (low, high) = mixer.motorsAt(100L)
        assertTrue(low in 0.9f..1f, "stacked low motor soft-clips: $low")
        assertTrue(high in 0.8f..1f)
        val (expiredLow, _) = mixer.motorsAt(500L)
        assertEquals(0f, expiredLow)
        // Attack phase ramps instead of stepping.
        val request = RumbleRequest("x", 1f, 1f, durationMillis = 100L, startMillis = 0L)
        assertTrue(request.envelopeAt(5L) in 0.4f..0.6f)
        assertEquals(1f, request.envelopeAt(50L))
        assertTrue(request.envelopeAt(90L) < 0.5f)
    }
}

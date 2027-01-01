package dev.ma3d.android

import kotlin.math.abs

/**
 * Gyroscope aiming for the GameActivity runtime (pure, JVM-tested).
 *
 * Mirrors the platform-android GyroAim model: this standalone build cannot
 * depend on the engine modules yet, so the small pure core lives here too
 * and the two must stay behaviorally in sync until android-app joins the
 * main build or consumes the published runtime artifact.
 *
 * Bias calibration from resting samples, rotation-aware axis mapping,
 * sensitivity in degrees-per-turn, smoothing, and ratcheting (freeze aim
 * while recentering, like lifting a mouse).
 */
public class GyroAim(
    public val sensitivityDegreesPerTurn: Float = 180f,
    public val invertX: Boolean = false,
    public val invertY: Boolean = false,
) {
    init {
        require(sensitivityDegreesPerTurn > 0f) { "sensitivity must be positive" }
    }

    private var biasX: Float = 0f
    private var biasY: Float = 0f
    private var biasZ: Float = 0f
    private var calibrationSamples: Int = 0
    private var smoothYawRate: Float = 0f
    private var smoothPitchRate: Float = 0f

    public var engaged: Boolean = true
    public var aimYawDegrees: Float = 0f
        private set
    public var aimPitchDegrees: Float = 0f
        private set

    /** Feeds resting samples; call with the device still. */
    public fun calibrate(
        xRadPerSec: Float,
        yRadPerSec: Float,
        zRadPerSec: Float,
    ) {
        calibrationSamples++
        val n = calibrationSamples.toFloat()
        biasX += (xRadPerSec - biasX) / n
        biasY += (yRadPerSec - biasY) / n
        biasZ += (zRadPerSec - biasZ) / n
    }

    public val isCalibrated: Boolean get() = calibrationSamples >= 30

    /**
     * Integrates one gyro sample. [surfaceRotation] is the Surface
     * rotation value (0..3). Returns aim delta in degrees for the sample.
     */
    public fun update(
        dtSeconds: Float,
        xRadPerSec: Float,
        yRadPerSec: Float,
        zRadPerSec: Float,
        surfaceRotation: Int = 1,
    ): Vec2 {
        require(dtSeconds >= 0f) { "dt must not be negative" }
        if (!engaged || dtSeconds == 0f) return Vec2.ZERO
        val x = xRadPerSec - biasX
        val y = yRadPerSec - biasY
        val z = zRadPerSec - biasZ
        val yawRate: Float
        val pitchRate: Float
        when (surfaceRotation) {
            0 -> {
                yawRate = -y
                pitchRate = x
            }
            2 -> {
                yawRate = y
                pitchRate = -x
            }
            3 -> {
                yawRate = z
                pitchRate = -x
            }
            else -> {
                yawRate = -z
                pitchRate = x
            }
        }
        val alpha = smoothingAlpha(dtSeconds)
        smoothYawRate += (yawRate - smoothYawRate) * alpha
        smoothPitchRate += (pitchRate - smoothPitchRate) * alpha
        val scale = 360f / sensitivityDegreesPerTurn
        var deltaYaw = smoothYawRate * RAD_TO_DEGREES * dtSeconds * scale
        var deltaPitch = smoothPitchRate * RAD_TO_DEGREES * dtSeconds * scale
        if (invertX) deltaYaw = -deltaYaw
        if (invertY) deltaPitch = -deltaPitch
        aimYawDegrees += deltaYaw
        aimPitchDegrees = (aimPitchDegrees + deltaPitch).coerceIn(-89f, 89f)
        return Vec2(deltaYaw, deltaPitch)
    }

    /** Ratcheting: freeze aim while the player recenters the device. */
    public fun ratchet(held: Boolean) {
        engaged = !held
        if (held) {
            smoothYawRate = 0f
            smoothPitchRate = 0f
        }
    }

    public fun resetAim() {
        aimYawDegrees = 0f
        aimPitchDegrees = 0f
        smoothYawRate = 0f
        smoothPitchRate = 0f
    }

    /** True when the device is still enough for bias calibration. */
    public fun isStill(
        xRadPerSec: Float,
        yRadPerSec: Float,
        zRadPerSec: Float,
    ): Boolean =
        abs(xRadPerSec) < STILL_THRESHOLD &&
            abs(yRadPerSec) < STILL_THRESHOLD &&
            abs(zRadPerSec) < STILL_THRESHOLD

    private fun smoothingAlpha(dtSeconds: Float): Float {
        // ~30 ms half-life, frame-rate independent.
        val halfLife = 0.03f
        return 1f - Math.pow(0.5, (dtSeconds / halfLife).toDouble()).toFloat()
    }

    private companion object {
        const val RAD_TO_DEGREES: Float = 57.29578f
        const val STILL_THRESHOLD: Float = 0.02f
    }
}

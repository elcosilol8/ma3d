package dev.ma3d.platformandroid

import dev.ma3d.kmp.QuatF
import dev.ma3d.kmp.Vec3f
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/*
 * Android sensor fusion, stylus, audio-output and input-latency models.
 *
 * Pure JVM-tested models like the rest of platform-android: the GameActivity
 * runtime in android-app feeds real SensorEvent / MotionEvent / AAudio data
 * in, and every rule that can be wrong (fusion math, calibration, buffer
 * sizing, latency accounting) is verified here without a device. The
 * instrumented tests in android-app then only prove the wiring.
 */

/** One IMU sample as Android reports it (rad/s, m/s^2, microtesla). */
public data class ImuSample(
    public val gyroRadPerSec: Vec3f,
    public val accelMetersPerSec2: Vec3f,
    public val magnetMicroTesla: Vec3f? = null,
    public val timestampNanos: Long = 0L,
)

/**
 * Madgwick AHRS orientation filter (gyro + accelerometer, optional
 * magnetometer heading correction). This is the fusion behind gyro aim and
 * future XR tracking on phones: it integrates the gyroscope and nudges the
 * result toward gravity so pitch/roll do not drift, while yaw is left to
 * the magnetometer or to recentering.
 */
public class MadgwickAhrs(
    public val beta: Float = 0.08f,
) {
    public var orientation: QuatF = QuatF.IDENTITY
        private set
    public var sampleCount: Long = 0L
        private set

    init {
        require(beta > 0f) { "beta must be positive" }
    }

    public fun reset(orientation: QuatF = QuatF.IDENTITY) {
        this.orientation = orientation.normalizedOrIdentity()
        sampleCount = 0L
    }

    /**
     * Feeds one sample. [dtSeconds] is clamped so a stalled sensor callback
     * cannot fling the orientation; zero/negative dt is ignored.
     */
    public fun update(
        sample: ImuSample,
        dtSeconds: Float,
    ): QuatF {
        if (dtSeconds <= 0f) return orientation
        val dt = dtSeconds.coerceAtMost(0.1f)
        val q = orientation
        // Gyro quaternion derivative: qDot = 0.5 * q (x) omega.
        val gx = sample.gyroRadPerSec.x
        val gy = sample.gyroRadPerSec.y
        val gz = sample.gyroRadPerSec.z
        var qDotW = 0.5f * (-q.x * gx - q.y * gy - q.z * gz)
        var qDotX = 0.5f * (q.w * gx + q.y * gz - q.z * gy)
        var qDotY = 0.5f * (q.w * gy - q.x * gz + q.z * gx)
        var qDotZ = 0.5f * (q.w * gz + q.x * gy - q.y * gx)

        // Gradient-descent correction toward measured gravity direction.
        val accel = sample.accelMetersPerSec2
        val accelNorm = accel.length()
        if (accelNorm > 1e-6f) {
            val ax = accel.x / accelNorm
            val ay = accel.y / accelNorm
            val az = accel.z / accelNorm
            // Objective: gravity in body frame predicted by q vs measured.
            val f1 = 2f * (q.x * q.z - q.w * q.y) - ax
            val f2 = 2f * (q.w * q.x + q.y * q.z) - ay
            val f3 = 2f * (0.5f - q.x * q.x - q.y * q.y) - az
            // Jacobian transpose times objective (Madgwick's formulation).
            var sW = -2f * q.y * f1 + 2f * q.x * f2
            var sX = 2f * q.z * f1 + 2f * q.w * f2 - 4f * q.x * f3
            var sY = -2f * q.w * f1 + 2f * q.z * f2 - 4f * q.y * f3
            var sZ = 2f * q.x * f1 + 2f * q.y * f2
            val sNorm = sqrt(sW * sW + sX * sX + sY * sY + sZ * sZ)
            if (sNorm > 1e-9f) {
                sW /= sNorm
                sX /= sNorm
                sY /= sNorm
                sZ /= sNorm
                qDotW -= beta * sW
                qDotX -= beta * sX
                qDotY -= beta * sY
                qDotZ -= beta * sZ
            }
        }

        orientation =
            QuatF(
                q.x + qDotX * dt,
                q.y + qDotY * dt,
                q.z + qDotZ * dt,
                q.w + qDotW * dt,
            ).normalizedOrIdentity()
        sampleCount++
        return orientation
    }

    /** Euler angles (pitch, roll, yaw) in degrees, for HUD/debug display. */
    public fun eulerDegrees(): Triple<Float, Float, Float> {
        val q = orientation
        val pitch =
            asin((2f * (q.w * q.y - q.z * q.x)).coerceIn(-1f, 1f)) * RAD_TO_DEG
        val roll =
            atan2(2f * (q.w * q.x + q.y * q.z), 1f - 2f * (q.x * q.x + q.y * q.y)) * RAD_TO_DEG
        val yaw =
            atan2(2f * (q.w * q.z + q.x * q.y), 1f - 2f * (q.y * q.y + q.z * q.z)) * RAD_TO_DEG
        return Triple(pitch, roll, yaw)
    }

    private companion object {
        public const val RAD_TO_DEG: Float = 57.29578f
    }
}

/**
 * Gyroscope bias estimator: while the device is still (gyro near zero and
 * gravity steady), samples average into the bias that is subtracted from
 * every later reading. Calibration quality is reported so the UI can ask
 * the player to hold still instead of silently drifting.
 */
public class GyroBiasEstimator(
    public val stillThresholdRadPerSec: Float = 0.05f,
    public val requiredSamples: Int = 60,
) {
    private var sumX: Double = 0.0
    private var sumY: Double = 0.0
    private var sumZ: Double = 0.0
    private var sumSq: Double = 0.0

    public var sampleCount: Int = 0
        private set
    public var rejectedMovingSamples: Int = 0
        private set

    public val isCalibrated: Boolean get() = sampleCount >= requiredSamples

    /** Standard deviation of accepted samples; lower is a cleaner stillness. */
    public val noiseStdDev: Float
        get() {
            if (sampleCount == 0) return 0f
            val mean = bias()
            val meanSq = mean.lengthSquared().toDouble()
            val variance = (sumSq / sampleCount - meanSq).coerceAtLeast(0.0)
            return sqrt(variance).toFloat()
        }

    /** Offers a sample; returns true when it was accepted as "still". */
    public fun offer(gyroRadPerSec: Vec3f): Boolean {
        if (gyroRadPerSec.length() > stillThresholdRadPerSec * 4f) {
            rejectedMovingSamples++
            return false
        }
        sumX += gyroRadPerSec.x
        sumY += gyroRadPerSec.y
        sumZ += gyroRadPerSec.z
        sumSq += gyroRadPerSec.lengthSquared()
        sampleCount++
        return true
    }

    public fun bias(): Vec3f =
        if (sampleCount == 0) {
            Vec3f.ZERO
        } else {
            Vec3f(
                (sumX / sampleCount).toFloat(),
                (sumY / sampleCount).toFloat(),
                (sumZ / sampleCount).toFloat(),
            )
        }

    /** Bias-corrected gyro reading. */
    public fun correct(gyroRadPerSec: Vec3f): Vec3f = gyroRadPerSec - bias()

    public fun reset() {
        sumX = 0.0
        sumY = 0.0
        sumZ = 0.0
        sumSq = 0.0
        sampleCount = 0
        rejectedMovingSamples = 0
    }
}

/**
 * Magnetometer hard-iron calibration: the center of the min/max box of
 * samples collected while rotating the device. Soft-iron (scale) factors
 * come from the box extents. Heading is only trusted when the field
 * magnitude is Earth-like (25-65 uT), which rejects magnetic cases/covers.
 */
public class MagnetometerCalibration {
    private var min: Vec3f = Vec3f(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
    private var max: Vec3f = Vec3f(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)

    public var sampleCount: Int = 0
        private set

    public fun offer(fieldMicroTesla: Vec3f) {
        min = min.componentMin(fieldMicroTesla)
        max = max.componentMax(fieldMicroTesla)
        sampleCount++
    }

    /** Hard-iron offset (box center); zero until samples exist. */
    public fun offset(): Vec3f =
        if (sampleCount == 0) {
            Vec3f.ZERO
        } else {
            Vec3f((min.x + max.x) / 2f, (min.y + max.y) / 2f, (min.z + max.z) / 2f)
        }

    /** Per-axis scale so the calibrated field is spherical. */
    public fun scale(): Vec3f {
        if (sampleCount == 0) return Vec3f(1f, 1f, 1f)
        val extent = Vec3f(max.x - min.x, max.y - min.y, max.z - min.z)
        val average = (extent.x + extent.y + extent.z) / 3f
        if (average <= 0f) return Vec3f(1f, 1f, 1f)
        return Vec3f(
            if (extent.x > 0f) average / extent.x else 1f,
            if (extent.y > 0f) average / extent.y else 1f,
            if (extent.z > 0f) average / extent.z else 1f,
        )
    }

    public fun calibrate(fieldMicroTesla: Vec3f): Vec3f {
        val centered = fieldMicroTesla - offset()
        val scale = scale()
        return Vec3f(centered.x * scale.x, centered.y * scale.y, centered.z * scale.z)
    }

    /** True when the calibrated magnitude looks like Earth's field. */
    public fun isEarthLike(fieldMicroTesla: Vec3f): Boolean {
        val magnitude = calibrate(fieldMicroTesla).length()
        return magnitude in 20f..70f
    }

    /** Compass heading in degrees [0, 360) from a calibrated field + gravity. */
    public fun headingDegrees(
        fieldMicroTesla: Vec3f,
        gravity: Vec3f,
    ): Float {
        val field = calibrate(fieldMicroTesla)
        // Project field onto the horizontal plane (perpendicular to gravity).
        val down = gravity.normalizedOrZero()
        val horizontal = field - down * field.dot(down)
        if (horizontal.length() < 1e-6f) return 0f
        var degrees = atan2(horizontal.x, horizontal.y) * 57.29578f
        if (degrees < 0f) degrees += 360f
        return degrees
    }
}

/** Stylus sample: pressure, tilt and hover as MotionEvent reports them. */
public data class StylusSample(
    public val xPx: Float,
    public val yPx: Float,
    public val pressure: Float,
    public val tiltRadians: Float = 0f,
    public val orientationRadians: Float = 0f,
    public val isHovering: Boolean = false,
    public val isEraser: Boolean = false,
    public val timestampMillis: Long = 0L,
) {
    /** Brush radius factor from pressure with a softening curve. */
    public fun brushScale(minScale: Float = 0.2f): Float {
        val p = pressure.coerceIn(0f, 1f)
        return minScale + (1f - minScale) * sqrt(p)
    }

    /** True when the pen is tilted enough to switch to a shading brush. */
    public fun isShadingTilt(thresholdRadians: Float = 0.9f): Boolean = abs(tiltRadians) >= thresholdRadians
}

/**
 * Palm rejection: while a stylus is active (or recently was), large-area
 * touch contacts are palms, not fingers. Area is MotionEvent's size value
 * normalized by the device; thresholds are deliberately conservative.
 */
public class PalmRejection(
    public val palmSizeThreshold: Float = 0.35f,
    public val stylusGraceMillis: Long = 500L,
) {
    private var lastStylusMillis: Long = Long.MIN_VALUE / 2

    public fun onStylusActivity(nowMillis: Long) {
        lastStylusMillis = nowMillis
    }

    public fun isPalm(
        touchSize: Float,
        touchMajorPx: Float,
        nowMillis: Long,
        densityDpi: Int = 420,
    ): Boolean {
        val majorDp = touchMajorPx * 160f / densityDpi.coerceAtLeast(1)
        val largeContact = touchSize >= palmSizeThreshold || majorDp >= 90f
        if (!largeContact) return false
        // A large contact with no stylus around may be a thumb on a tablet;
        // only reject when the pen is in play or the contact is huge.
        val stylusActive = nowMillis - lastStylusMillis <= stylusGraceMillis
        return stylusActive || majorDp >= 140f
    }
}

/** Audio output route; latency characteristics differ wildly per route. */
public enum class AudioRoute {
    SPEAKER,
    WIRED_HEADSET,
    USB_HEADSET,
    BLUETOOTH_A2DP,
    BLUETOOTH_LE_AUDIO,
    HDMI,
}

/** Negotiated low-latency audio configuration (AAudio/Oboe policy). */
public data class AudioOutputConfig(
    public val sampleRateHz: Int,
    public val framesPerBurst: Int,
    public val bufferFrames: Int,
    public val channelCount: Int,
    public val route: AudioRoute,
) {
    /** One-way output latency estimate in milliseconds. */
    public val latencyMillis: Double
        get() = bufferFrames * 1000.0 / sampleRateHz + routeLatencyMillis(route)

    public companion object {
        public fun routeLatencyMillis(route: AudioRoute): Double =
            when (route) {
                AudioRoute.SPEAKER -> 8.0
                AudioRoute.WIRED_HEADSET -> 5.0
                AudioRoute.USB_HEADSET -> 6.0
                AudioRoute.BLUETOOTH_A2DP -> 180.0
                AudioRoute.BLUETOOTH_LE_AUDIO -> 40.0
                AudioRoute.HDMI -> 30.0
            }
    }
}

/**
 * Chooses sample rate and buffer size for the game audio mixer: prefer the
 * device's native rate (no resampling), size the buffer in bursts, and grow
 * it after underruns instead of crackling forever. Bluetooth routes get a
 * larger buffer and a warning flag so the game can suggest wired output for
 * rhythm-critical play.
 */
public class AudioOutputPolicy(
    public val preferredSampleRates: List<Int> = listOf(48_000, 44_100, 96_000, 32_000),
) {
    public var underrunCount: Int = 0
        private set
    private var burstMultiplier: Int = 2

    public fun negotiate(
        deviceNativeRateHz: Int,
        framesPerBurst: Int,
        route: AudioRoute,
        channelCount: Int = 2,
    ): AudioOutputConfig {
        val sampleRate =
            when {
                deviceNativeRateHz > 0 -> deviceNativeRateHz
                else -> preferredSampleRates.first()
            }
        val burst = framesPerBurst.coerceAtLeast(64)
        val routeExtraBursts =
            when (route) {
                AudioRoute.BLUETOOTH_A2DP -> 4
                AudioRoute.BLUETOOTH_LE_AUDIO -> 2
                else -> 0
            }
        return AudioOutputConfig(
            sampleRateHz = sampleRate,
            framesPerBurst = burst,
            bufferFrames = burst * (burstMultiplier + routeExtraBursts),
            channelCount = channelCount,
            route = route,
        )
    }

    /** Records an underrun (xrun); returns the new recommended multiplier. */
    public fun onUnderrun(): Int {
        underrunCount++
        if (burstMultiplier < 8) burstMultiplier++
        return burstMultiplier
    }

    /** Long clean playback shrinks the buffer back toward low latency. */
    public fun onCleanSeconds(seconds: Int) {
        if (seconds >= 30 && burstMultiplier > 2) burstMultiplier--
    }

    public fun reset() {
        underrunCount = 0
        burstMultiplier = 2
    }

    /** True when the route is too slow for rhythm/latency-critical games. */
    public fun isLatencyCriticalRoute(route: AudioRoute): Boolean = AudioOutputConfig.routeLatencyMillis(route) > 60.0
}

/**
 * Input latency accounting: event timestamp -> simulation -> presented
 * frame. Reports percentiles so "the controls feel laggy" becomes a number
 * with a budget (one frame at 60 Hz is 16.7 ms of the total).
 */
public class InputLatencyTracker(
    public val capacity: Int = 240,
) {
    private val samplesMillis = ArrayDeque<Double>()

    public val sampleCount: Int get() = samplesMillis.size

    /** Records one input-to-photon sample; implausible values are dropped. */
    public fun record(
        eventTimeMillis: Long,
        presentedTimeMillis: Long,
    ): Boolean {
        val latency = (presentedTimeMillis - eventTimeMillis).toDouble()
        if (latency < 0.0 || latency > 1_000.0) return false
        samplesMillis.addLast(latency)
        while (samplesMillis.size > capacity) samplesMillis.removeFirst()
        return true
    }

    public fun percentile(percent: Double): Double {
        if (samplesMillis.isEmpty()) return 0.0
        val sorted = samplesMillis.sorted()
        val index = ((percent / 100.0) * (sorted.size - 1)).toInt().coerceIn(0, sorted.size - 1)
        return sorted[index]
    }

    public fun medianMillis(): Double = percentile(50.0)

    public fun p95Millis(): Double = percentile(95.0)

    /** Budget verdict: p95 within [budgetMillis] (default two 60 Hz frames). */
    public fun withinBudget(budgetMillis: Double = 33.4): Boolean = sampleCount > 0 && p95Millis() <= budgetMillis

    public fun reset() {
        samplesMillis.clear()
    }
}

/** Display cutout rectangle in pixels, as WindowInsets reports it. */
public data class CutoutRect(
    public val leftPx: Int,
    public val topPx: Int,
    public val rightPx: Int,
    public val bottomPx: Int,
) {
    public val widthPx: Int get() = (rightPx - leftPx).coerceAtLeast(0)
    public val heightPx: Int get() = (bottomPx - topPx).coerceAtLeast(0)

    public fun contains(
        xPx: Int,
        yPx: Int,
    ): Boolean = xPx in leftPx until rightPx && yPx in topPx until bottomPx
}

/**
 * Safe-area computation from cutouts + system bars: the largest rectangle
 * games may draw HUD in. Cutouts on an edge push that edge in; a centered
 * punch-hole camera only matters for the top inset.
 */
public object SafeAreaPolicy {
    public data class InsetsPx(
        public val left: Int,
        public val top: Int,
        public val right: Int,
        public val bottom: Int,
    )

    public fun insets(
        screenWidthPx: Int,
        screenHeightPx: Int,
        cutouts: List<CutoutRect>,
        statusBarPx: Int = 0,
        navigationBarPx: Int = 0,
        gestureBarPx: Int = 0,
    ): InsetsPx {
        var left = 0
        var top = statusBarPx
        var right = 0
        var bottom = maxOf(navigationBarPx, gestureBarPx)
        for (cutout in cutouts) {
            if (cutout.leftPx <= 0) left = maxOf(left, cutout.rightPx)
            if (cutout.topPx <= 0) top = maxOf(top, cutout.bottomPx)
            if (cutout.rightPx >= screenWidthPx) right = maxOf(right, screenWidthPx - cutout.leftPx)
            if (cutout.bottomPx >= screenHeightPx) bottom = maxOf(bottom, screenHeightPx - cutout.topPx)
        }
        return InsetsPx(
            left = left.coerceIn(0, screenWidthPx),
            top = top.coerceIn(0, screenHeightPx),
            right = right.coerceIn(0, screenWidthPx),
            bottom = bottom.coerceIn(0, screenHeightPx),
        )
    }

    /** True when a HUD rect (px) avoids every cutout. */
    public fun rectAvoidsCutouts(
        rect: CutoutRect,
        cutouts: List<CutoutRect>,
    ): Boolean =
        cutouts.none { cutout ->
            rect.leftPx < cutout.rightPx &&
                rect.rightPx > cutout.leftPx &&
                rect.topPx < cutout.bottomPx &&
                rect.bottomPx > cutout.topPx
        }
}

/** One rumble channel request with an ADSR-ish envelope. */
public data class RumbleRequest(
    public val channel: String,
    public val lowFrequency: Float,
    public val highFrequency: Float,
    public val durationMillis: Long,
    public val priority: Int = 0,
    public val startMillis: Long = 0L,
) {
    init {
        require(lowFrequency in 0f..1f && highFrequency in 0f..1f) { "rumble intensity out of range" }
        require(durationMillis > 0L) { "rumble duration must be positive" }
    }

    /** Envelope value at [nowMillis]: 10% attack, sustain, 30% release. */
    public fun envelopeAt(nowMillis: Long): Float {
        val elapsed = nowMillis - startMillis
        if (elapsed < 0L || elapsed >= durationMillis) return 0f
        val t = elapsed.toFloat() / durationMillis
        return when {
            t < 0.1f -> t / 0.1f
            t > 0.7f -> (1f - t) / 0.3f
            else -> 1f
        }
    }
}

/**
 * Mixes concurrent rumble requests (damage, engine, pickup) into motor
 * values: highest priority wins per motor, with soft clipping so stacked
 * effects never exceed the hardware range.
 */
public class RumbleMixer(
    public var enabled: Boolean = true,
    public var intensityScale: Float = 1f,
) {
    private val active = LinkedHashMap<String, RumbleRequest>()

    public fun submit(request: RumbleRequest) {
        val existing = active[request.channel]
        if (existing == null || request.priority >= existing.priority) {
            active[request.channel] = request
        }
    }

    public fun stop(channel: String) {
        active.remove(channel)
    }

    public fun stopAll() {
        active.clear()
    }

    /** Current (low, high) motor values in [0, 1]; expired requests drop. */
    public fun motorsAt(nowMillis: Long): Pair<Float, Float> {
        if (!enabled) return 0f to 0f
        active.entries.removeAll { nowMillis - it.value.startMillis >= it.value.durationMillis }
        var low = 0f
        var high = 0f
        for (request in active.values) {
            val envelope = request.envelopeAt(nowMillis)
            low += request.lowFrequency * envelope
            high += request.highFrequency * envelope
        }
        val scale = intensityScale.coerceIn(0f, 1f)
        return softClip(low) * scale to softClip(high) * scale
    }

    private fun softClip(value: Float): Float {
        // Linear up to 0.8, then a rational knee asymptoting to 1 so
        // stacked effects compress instead of clipping harshly.
        if (value <= 0.8f) return value
        val excess = value - 0.8f
        return 0.8f + 0.2f * excess / (0.2f + excess)
    }
}

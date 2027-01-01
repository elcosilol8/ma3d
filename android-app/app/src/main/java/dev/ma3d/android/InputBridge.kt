package dev.ma3d.android

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/*
 * Pure input bridge between Android events and the engine's action model.
 *
 * MainActivity translates MotionEvent/KeyEvent/SensorEvent into these
 * models; everything here is plain Kotlin with no Android imports, so the
 * unit tests in src/test verify multitouch velocity, gamepad axis mapping,
 * gyro filtering and haptic compilation on the JVM, and the instrumented
 * tests in src/androidTest only prove the wiring on an emulator.
 */

/** One historical pointer sample (MotionEvent batches these between frames). */
public data class PointerSample(
    public val pointerId: Int,
    public val position: Vec2,
    public val timeMillis: Long,
    public val pressure: Float = 1f,
    public val size: Float = 0f,
)

/**
 * Pointer velocity via least-squares fit over recent samples — the same
 * approach as Android's VelocityTracker, deterministic and testable.
 * Used for swipe/fling detection and throw physics.
 */
public class PointerVelocityTracker(
    public val horizonMillis: Long = 100L,
    public val maxSamples: Int = 20,
) {
    private val samplesByPointer = LinkedHashMap<Int, ArrayDeque<PointerSample>>()

    public fun addSample(sample: PointerSample) {
        val samples = samplesByPointer.getOrPut(sample.pointerId) { ArrayDeque() }
        samples.addLast(sample)
        while (samples.size > maxSamples) samples.removeFirst()
        val cutoff = sample.timeMillis - horizonMillis
        while (samples.size > 2 && samples.first().timeMillis < cutoff) {
            samples.removeFirst()
        }
    }

    public fun clear(pointerId: Int) {
        samplesByPointer.remove(pointerId)
    }

    public fun clearAll() {
        samplesByPointer.clear()
    }

    /** Velocity in px/second, or ZERO with fewer than two samples. */
    public fun velocity(pointerId: Int): Vec2 {
        val samples = samplesByPointer[pointerId] ?: return Vec2.ZERO
        if (samples.size < 2) return Vec2.ZERO
        // Least-squares slope of position vs time, per axis.
        val count = samples.size.toDouble()
        var sumT = 0.0
        var sumX = 0.0
        var sumY = 0.0
        var sumTT = 0.0
        var sumTX = 0.0
        var sumTY = 0.0
        val t0 = samples.first().timeMillis.toDouble()
        for (sample in samples) {
            val t = (sample.timeMillis - t0) / 1000.0
            sumT += t
            sumX += sample.position.x
            sumY += sample.position.y
            sumTT += t * t
            sumTX += t * sample.position.x
            sumTY += t * sample.position.y
        }
        val denominator = count * sumTT - sumT * sumT
        if (abs(denominator) < 1e-9) return Vec2.ZERO
        val velocityX = (count * sumTX - sumT * sumX) / denominator
        val velocityY = (count * sumTY - sumT * sumY) / denominator
        return Vec2(velocityX.toFloat(), velocityY.toFloat())
    }

    /** Speed in px/second. */
    public fun speed(pointerId: Int): Float = velocity(pointerId).length()
}

/**
 * Multitouch aggregate state: centroid, spread (pinch distance) and
 * rotation of the active pointer set, for camera pinch/rotate gestures.
 */
public class MultitouchState {
    private val pointers = LinkedHashMap<Int, Vec2>()

    public val pointerCount: Int get() = pointers.size

    public fun onDown(
        pointerId: Int,
        position: Vec2,
    ) {
        pointers[pointerId] = position
    }

    public fun onMove(
        pointerId: Int,
        position: Vec2,
    ) {
        if (pointerId in pointers) pointers[pointerId] = position
    }

    public fun onUp(pointerId: Int) {
        pointers.remove(pointerId)
    }

    public fun clear() {
        pointers.clear()
    }

    public fun centroid(): Vec2? {
        if (pointers.isEmpty()) return null
        var sumX = 0f
        var sumY = 0f
        for (position in pointers.values) {
            sumX += position.x
            sumY += position.y
        }
        return Vec2(sumX / pointers.size, sumY / pointers.size)
    }

    /** Mean distance from centroid; pinch scale is spread ratio over time. */
    public fun spread(): Float {
        val center = centroid() ?: return 0f
        if (pointers.size < 2) return 0f
        var total = 0f
        for (position in pointers.values) {
            total += (position - center).length()
        }
        return total / pointers.size
    }

    /** Angle of the first two pointers, radians; null with < 2 pointers. */
    public fun rotationRadians(): Float? {
        if (pointers.size < 2) return null
        val positions = pointers.values.toList()
        val delta = positions[1] - positions[0]
        return atan2(delta.y, delta.x)
    }

    /** Pinch scale factor between two spread readings (1 = unchanged). */
    public fun pinchScale(
        previousSpread: Float,
        currentSpread: Float,
    ): Float = if (previousSpread <= 0f) 1f else currentSpread / previousSpread
}

/** Raw gamepad axes as MotionEvent reports them. */
public data class GamepadAxes(
    public val leftX: Float = 0f,
    public val leftY: Float = 0f,
    public val rightX: Float = 0f,
    public val rightY: Float = 0f,
    public val leftTrigger: Float = 0f,
    public val rightTrigger: Float = 0f,
    public val hatX: Float = 0f,
    public val hatY: Float = 0f,
)

/** Shaped gamepad state ready for the action evaluator. */
public data class ShapedGamepad(
    public val leftStick: Vec2,
    public val rightStick: Vec2,
    public val leftTrigger: Float,
    public val rightTrigger: Float,
    public val dpadUp: Boolean,
    public val dpadDown: Boolean,
    public val dpadLeft: Boolean,
    public val dpadRight: Boolean,
)

/**
 * Gamepad axis shaping: radial deadzone with rescaling, trigger deadzone,
 * hat-to-dpad decoding. Mirrors kmp-core StickShaping semantics so Android
 * and desktop feel identical; duplicated here because android-app is a
 * standalone build that does not depend on kmp-core yet.
 */
public class GamepadAxisMapper(
    public val stickDeadzone: Float = 0.12f,
    public val triggerDeadzone: Float = 0.05f,
    public val invertRightY: Boolean = false,
) {
    public fun shape(axes: GamepadAxes): ShapedGamepad =
        ShapedGamepad(
            leftStick = shapeStick(axes.leftX, axes.leftY),
            rightStick =
                shapeStick(
                    axes.rightX,
                    if (invertRightY) -axes.rightY else axes.rightY,
                ),
            leftTrigger = shapeTrigger(axes.leftTrigger),
            rightTrigger = shapeTrigger(axes.rightTrigger),
            dpadUp = axes.hatY < -0.5f,
            dpadDown = axes.hatY > 0.5f,
            dpadLeft = axes.hatX < -0.5f,
            dpadRight = axes.hatX > 0.5f,
        )

    public fun shapeStick(
        x: Float,
        y: Float,
    ): Vec2 {
        val magnitude = hypot(x, y)
        if (magnitude <= stickDeadzone) return Vec2.ZERO
        val rescaled =
            ((magnitude - stickDeadzone) / (1f - stickDeadzone))
                .coerceAtMost(1f)
        val scale = rescaled / magnitude
        return Vec2(x * scale, y * scale)
    }

    public fun shapeTrigger(value: Float): Float {
        val clamped = value.coerceIn(0f, 1f)
        if (clamped <= triggerDeadzone) return 0f
        return (clamped - triggerDeadzone) / (1f - triggerDeadzone)
    }
}

/**
 * Gyroscope low-pass filter with bias subtraction. Raw phone gyros are
 * noisy; exponential smoothing with a time-constant keeps aim responsive
 * without jitter, and stillness detection feeds bias calibration.
 */
public class GyroFilter(
    public val timeConstantSeconds: Float = 0.03f,
) {
    private var filteredX: Float = 0f
    private var filteredY: Float = 0f
    private var filteredZ: Float = 0f
    private var initialized: Boolean = false

    public var biasX: Float = 0f
        private set
    public var biasY: Float = 0f
        private set
    public var biasZ: Float = 0f
        private set

    /** Sets the bias from a still-device calibration average. */
    public fun setBias(
        x: Float,
        y: Float,
        z: Float,
    ) {
        biasX = x
        biasY = y
        biasZ = z
    }

    /** True when the (bias-corrected) rate is small enough to calibrate. */
    public fun isStill(
        x: Float,
        y: Float,
        z: Float,
        thresholdRadPerSec: Float = 0.05f,
    ): Boolean {
        val dx = x - biasX
        val dy = y - biasY
        val dz = z - biasZ
        return sqrt(dx * dx + dy * dy + dz * dz) < thresholdRadPerSec
    }

    /** Filters one sample; returns (x, y, z) rad/s, bias-corrected. */
    public fun filter(
        x: Float,
        y: Float,
        z: Float,
        dtSeconds: Float,
    ): Triple<Float, Float, Float> {
        val correctedX = x - biasX
        val correctedY = y - biasY
        val correctedZ = z - biasZ
        if (!initialized || dtSeconds <= 0f) {
            filteredX = correctedX
            filteredY = correctedY
            filteredZ = correctedZ
            initialized = true
            return Triple(filteredX, filteredY, filteredZ)
        }
        val alpha = dtSeconds / (timeConstantSeconds + dtSeconds)
        filteredX += alpha * (correctedX - filteredX)
        filteredY += alpha * (correctedY - filteredY)
        filteredZ += alpha * (correctedZ - filteredZ)
        return Triple(filteredX, filteredY, filteredZ)
    }

    public fun reset() {
        initialized = false
        filteredX = 0f
        filteredY = 0f
        filteredZ = 0f
    }
}

/** Compiled haptic waveform for VibrationEffect.createWaveform. */
public data class HapticWaveform(
    public val timingsMillis: LongArray,
    public val amplitudes: IntArray,
) {
    public val totalMillis: Long get() = timingsMillis.sum()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is HapticWaveform) return false
        return timingsMillis.contentEquals(other.timingsMillis) &&
            amplitudes.contentEquals(other.amplitudes)
    }

    override fun hashCode(): Int = 31 * timingsMillis.contentHashCode() + amplitudes.contentHashCode()
}

/**
 * Named haptic patterns compiled to VibrationEffect waveforms, with the
 * player's intensity setting and a fallback for devices without amplitude
 * control (amplitudes collapse to on/off timings).
 */
public class HapticsBridge(
    public var enabled: Boolean = true,
    public var intensityScale: Float = 1f,
    public val hasAmplitudeControl: Boolean = true,
) {
    private val patterns: Map<String, List<Pair<Long, Float>>> =
        mapOf(
            "tap" to listOf(12L to 0.4f),
            "confirm" to listOf(15L to 0.5f, 40L to 0f, 25L to 0.7f),
            "damage" to listOf(90L to 1f),
            "explosion" to listOf(180L to 1f, 30L to 0f, 240L to 0.6f),
            "pickup" to listOf(20L to 0.35f),
            "error" to listOf(40L to 0.8f, 60L to 0f, 40L to 0.8f),
        )

    public fun knownPatterns(): List<String> = patterns.keys.toList()

    /** Waveform for [name], or null when disabled/unknown. */
    public fun waveform(name: String): HapticWaveform? {
        if (!enabled) return null
        val segments = patterns[name] ?: return null
        val timings = LongArray(segments.size)
        val amplitudes = IntArray(segments.size)
        segments.forEachIndexed { index, (duration, intensity) ->
            timings[index] = duration
            amplitudes[index] =
                when {
                    intensity <= 0f -> 0
                    !hasAmplitudeControl -> 255
                    else ->
                        (intensity * intensityScale.coerceIn(0f, 1f) * 255f)
                            .toInt()
                            .coerceIn(1, 255)
                }
        }
        return HapticWaveform(timings, amplitudes)
    }
}

/**
 * Aggregates everything MainActivity feeds: multitouch, velocity, gamepad
 * shaping, gyro filtering and haptics, behind one object the activity owns.
 */
public class InputBridge {
    public val velocityTracker: PointerVelocityTracker = PointerVelocityTracker()
    public val multitouch: MultitouchState = MultitouchState()
    public val gamepadMapper: GamepadAxisMapper = GamepadAxisMapper()
    public val gyroFilter: GyroFilter = GyroFilter()
    public val haptics: HapticsBridge = HapticsBridge()

    public var lastGamepad: ShapedGamepad? = null
        private set
    public var lastGyroRate: Triple<Float, Float, Float> = Triple(0f, 0f, 0f)
        private set

    public fun onPointerSample(sample: PointerSample) {
        velocityTracker.addSample(sample)
        multitouch.onMove(sample.pointerId, sample.position)
    }

    public fun onPointerDown(sample: PointerSample) {
        multitouch.onDown(sample.pointerId, sample.position)
        velocityTracker.addSample(sample)
    }

    public fun onPointerUp(pointerId: Int) {
        multitouch.onUp(pointerId)
        velocityTracker.clear(pointerId)
    }

    public fun onGamepadAxes(axes: GamepadAxes): ShapedGamepad {
        val shaped = gamepadMapper.shape(axes)
        lastGamepad = shaped
        return shaped
    }

    public fun onGyro(
        x: Float,
        y: Float,
        z: Float,
        dtSeconds: Float,
    ): Triple<Float, Float, Float> {
        val filtered = gyroFilter.filter(x, y, z, dtSeconds)
        lastGyroRate = filtered
        return filtered
    }

    public fun reset() {
        velocityTracker.clearAll()
        multitouch.clear()
        gyroFilter.reset()
        lastGamepad = null
    }
}

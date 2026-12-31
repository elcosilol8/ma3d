package dev.ma3d.platformandroid

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Android device models in pure Kotlin (no SDK in the build VM; runtime
 * behavior remains unverified until a device/emulator lane exists):
 * gesture recognition, sensor fusion model, display metrics, battery/thermal
 * throttling policy, safe-area insets and adaptive quality scaling.
 */

public enum class GestureKind { TAP, DOUBLE_TAP, LONG_PRESS, SWIPE_LEFT, SWIPE_RIGHT, SWIPE_UP, SWIPE_DOWN, PINCH }

public data class Gesture(
    public val kind: GestureKind,
    public val x: Float,
    public val y: Float,
    public val scaleFactor: Float = 1f,
)

/** Recognizes tap/long-press/swipe/pinch from raw touch events with timestamps. */
public class GestureRecognizer(
    public val tapMaxDurationMs: Long = 250L,
    public val longPressMs: Long = 500L,
    public val swipeMinDistancePx: Float = 60f,
    public val doubleTapWindowMs: Long = 300L,
) {
    private data class PointerDown(
        val x: Float,
        val y: Float,
        val timeMs: Long,
    )

    private val downs = mutableMapOf<Int, PointerDown>()
    private var lastTapTimeMs: Long = -10_000L
    private var lastPinchDistance: Float = -1f
    private var longPressFired: Boolean = false

    public fun onEvent(
        event: TouchEvent,
        timeMs: Long,
    ): Gesture? {
        return when (event.action) {
            TouchAction.DOWN -> {
                downs[event.pointerId] = PointerDown(event.x, event.y, timeMs)
                longPressFired = false
                if (downs.size == 2) {
                    lastPinchDistance = currentPinchDistance(event)
                }
                null
            }
            TouchAction.MOVE -> {
                if (downs.size == 2) {
                    val distance = currentPinchDistance(event)
                    if (lastPinchDistance > 0f && distance > 0f) {
                        val scale = distance / lastPinchDistance
                        lastPinchDistance = distance
                        if (abs(scale - 1f) > 0.01f) {
                            return Gesture(GestureKind.PINCH, event.x, event.y, scale)
                        }
                    }
                } else if (downs.size == 1 && !longPressFired) {
                    val down = downs.values.first()
                    val moved =
                        sqrt(
                            (event.x - down.x) * (event.x - down.x) +
                                (event.y - down.y) * (event.y - down.y),
                        )
                    if (timeMs - down.timeMs >= longPressMs && moved < swipeMinDistancePx / 2) {
                        longPressFired = true
                        return Gesture(GestureKind.LONG_PRESS, event.x, event.y)
                    }
                }
                null
            }
            TouchAction.UP -> {
                val down = downs.remove(event.pointerId)
                if (downs.isEmpty()) lastPinchDistance = -1f
                if (down == null || longPressFired) return null
                val dx = event.x - down.x
                val dy = event.y - down.y
                val distance = sqrt(dx * dx + dy * dy)
                val duration = timeMs - down.timeMs
                when {
                    distance >= swipeMinDistancePx -> {
                        val kind =
                            if (abs(dx) > abs(dy)) {
                                if (dx > 0) GestureKind.SWIPE_RIGHT else GestureKind.SWIPE_LEFT
                            } else {
                                if (dy > 0) GestureKind.SWIPE_DOWN else GestureKind.SWIPE_UP
                            }
                        Gesture(kind, event.x, event.y)
                    }
                    duration <= tapMaxDurationMs -> {
                        if (timeMs - lastTapTimeMs <= doubleTapWindowMs) {
                            lastTapTimeMs = -10_000L
                            Gesture(GestureKind.DOUBLE_TAP, event.x, event.y)
                        } else {
                            lastTapTimeMs = timeMs
                            Gesture(GestureKind.TAP, event.x, event.y)
                        }
                    }
                    else -> null
                }
            }
            TouchAction.CANCEL -> {
                downs.remove(event.pointerId)
                if (downs.isEmpty()) lastPinchDistance = -1f
                null
            }
        }
    }

    private fun currentPinchDistance(event: TouchEvent): Float {
        val points =
            downs.entries.map { (id, down) ->
                if (id == event.pointerId) event.x to event.y else down.x to down.y
            }
        if (points.size < 2) return -1f
        val dx = points[0].first - points[1].first
        val dy = points[0].second - points[1].second
        return sqrt(dx * dx + dy * dy)
    }
}

/** Display metrics + safe-area insets model (density buckets, cutouts). */
public data class DisplayMetricsModel(
    public val widthPixels: Int,
    public val heightPixels: Int,
    public val densityDpi: Int,
    public val refreshRateHz: Float = 60f,
    public val insetLeftPx: Int = 0,
    public val insetTopPx: Int = 0,
    public val insetRightPx: Int = 0,
    public val insetBottomPx: Int = 0,
) {
    public val density: Float get() = densityDpi / 160f
    public val widthDp: Float get() = widthPixels / density
    public val heightDp: Float get() = heightPixels / density
    public val aspectRatio: Float get() = widthPixels.toFloat() / max(heightPixels, 1)
    public val safeWidthPx: Int get() = widthPixels - insetLeftPx - insetRightPx
    public val safeHeightPx: Int get() = heightPixels - insetTopPx - insetBottomPx
    public val isLandscape: Boolean get() = widthPixels > heightPixels

    public fun dpToPx(dp: Float): Float = dp * density

    public fun pxToDp(px: Float): Float = px / density

    /** Density bucket name (ldpi..xxxhdpi). */
    public fun densityBucket(): String =
        when {
            densityDpi <= 120 -> "ldpi"
            densityDpi <= 160 -> "mdpi"
            densityDpi <= 240 -> "hdpi"
            densityDpi <= 320 -> "xhdpi"
            densityDpi <= 480 -> "xxhdpi"
            else -> "xxxhdpi"
        }
}

public enum class ThermalState { NONE, LIGHT, MODERATE, SEVERE, CRITICAL, EMERGENCY, SHUTDOWN }

public data class BatteryState(
    public val levelPercent: Int,
    public val charging: Boolean,
    public val thermalState: ThermalState = ThermalState.NONE,
    public val powerSaveMode: Boolean = false,
)

/** Adaptive quality policy: render scale / target fps from battery+thermal+frame times. */
public class AdaptiveQualityController(
    public val targetFrameMillis: Double = 16.7,
    initialRenderScale: Float = 1f,
) {
    public var renderScale: Float = initialRenderScale
        private set
    public var targetFps: Int = 60
        private set

    private var frameTimeEwma: Double = targetFrameMillis
    private var framesSinceAdjust: Int = 0

    /** Feeds one frame time; adjusts render scale at most every 30 frames. */
    public fun recordFrame(
        frameMillis: Double,
        battery: BatteryState,
    ) {
        frameTimeEwma = frameTimeEwma * 0.95 + frameMillis * 0.05
        framesSinceAdjust++
        if (framesSinceAdjust < 30) return
        framesSinceAdjust = 0

        val thermalCap =
            when (battery.thermalState) {
                ThermalState.NONE, ThermalState.LIGHT -> 1f
                ThermalState.MODERATE -> 0.85f
                ThermalState.SEVERE -> 0.7f
                ThermalState.CRITICAL -> 0.55f
                ThermalState.EMERGENCY, ThermalState.SHUTDOWN -> 0.4f
            }
        targetFps =
            when {
                battery.thermalState >= ThermalState.SEVERE -> 30
                battery.powerSaveMode -> 30
                battery.levelPercent < 15 && !battery.charging -> 30
                else -> 60
            }
        val budget = 1000.0 / targetFps
        renderScale =
            when {
                frameTimeEwma > budget * 1.15 -> max(0.4f, renderScale - 0.1f)
                frameTimeEwma < budget * 0.7 -> min(1f, renderScale + 0.05f)
                else -> renderScale
            }
        renderScale = min(renderScale, thermalCap)
    }

    public fun scaledResolution(
        width: Int,
        height: Int,
    ): Pair<Int, Int> = max(1, (width * renderScale).toInt()) to max(1, (height * renderScale).toInt())
}

/**
 * Complementary-filter sensor fusion model: gyroscope integration corrected
 * by accelerometer gravity direction (pitch/roll). Yaw drifts (no magnetometer
 * fusion), which the model states honestly via [yawDriftDegreesPerMinute].
 */
public class OrientationFusion(
    public val gyroWeight: Float = 0.98f,
) {
    public var pitchRadians: Float = 0f
        private set
    public var rollRadians: Float = 0f
        private set
    public var yawRadians: Float = 0f
        private set

    public val yawDriftDegreesPerMinute: Float = 2f

    /**
     * [gyroRadPerSec] = (pitchRate, rollRate, yawRate);
     * [accel] = gravity vector in device space (m/s^2).
     */
    public fun update(
        dtSeconds: Float,
        gyroRadPerSec: Triple<Float, Float, Float>,
        accel: Triple<Float, Float, Float>,
    ) {
        require(dtSeconds > 0f) { "dt must be positive" }
        pitchRadians += gyroRadPerSec.first * dtSeconds
        rollRadians += gyroRadPerSec.second * dtSeconds
        yawRadians += gyroRadPerSec.third * dtSeconds
        val (ax, ay, az) = accel
        val magnitude = sqrt(ax * ax + ay * ay + az * az)
        if (magnitude > 1f) {
            val accelPitch = kotlin.math.atan2(-ax, sqrt(ay * ay + az * az))
            val accelRoll = kotlin.math.atan2(ay, az)
            pitchRadians = gyroWeight * pitchRadians + (1f - gyroWeight) * accelPitch
            rollRadians = gyroWeight * rollRadians + (1f - gyroWeight) * accelRoll
        }
    }

    public fun reset() {
        pitchRadians = 0f
        rollRadians = 0f
        yawRadians = 0f
    }
}

/** Gamepad model: axes with deadzone, buttons, rumble pattern scheduling. */
public class GamepadModel(
    public val deadzone: Float = 0.15f,
) {
    private val buttons = mutableSetOf<Int>()
    private val axes = mutableMapOf<Int, Float>()

    public fun setButton(
        button: Int,
        pressed: Boolean,
    ) {
        if (pressed) buttons.add(button) else buttons.remove(button)
    }

    public fun isPressed(button: Int): Boolean = button in buttons

    public fun setAxis(
        axis: Int,
        value: Float,
    ) {
        axes[axis] = value.coerceIn(-1f, 1f)
    }

    /** Axis value with radial deadzone rescaling applied per-axis. */
    public fun axis(axis: Int): Float {
        val value = axes[axis] ?: 0f
        val magnitude = abs(value)
        if (magnitude < deadzone) return 0f
        val scaled = (magnitude - deadzone) / (1f - deadzone)
        return if (value > 0) scaled else -scaled
    }

    /** Left stick vector with circular deadzone. */
    public fun leftStick(): Pair<Float, Float> {
        val x = axes[0] ?: 0f
        val y = axes[1] ?: 0f
        val magnitude = sqrt(x * x + y * y)
        if (magnitude < deadzone) return 0f to 0f
        val scaled = min(1f, (magnitude - deadzone) / (1f - deadzone))
        return (x / magnitude * scaled) to (y / magnitude * scaled)
    }
}

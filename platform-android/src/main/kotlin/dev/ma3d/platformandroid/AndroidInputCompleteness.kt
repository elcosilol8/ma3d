package dev.ma3d.platformandroid

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/*
 * The rest of Android input: everything beyond basic touch/gamepad that a
 * complete engine must translate into the action model.
 *
 * MainActivity/GameActivity hand us raw Android values (tool types, source
 * masks, axis ranges with flat/fuzz, meta-state bits, sensor batching
 * parameters, predictive-back progress). This file is the pure translation
 * layer for those values: no Android imports, so unit tests verify the
 * semantics on the JVM and the instrumented tests in android-app only
 * prove that real MotionEvent/KeyEvent values feed it correctly on an
 * emulator. A real device is still needed for stylus tilt, gyro bias and
 * haptic strength — those are hardware properties, and this layer is
 * deliberately honest about that split.
 *
 * Constants mirror the public Android SDK values (MotionEvent tool types
 * and sources, KeyEvent meta bits) so the activity layer can pass raw
 * ints straight through.
 */

/** `MotionEvent.getToolType` values, as engine-level pointer tools. */
public enum class PointerToolKind(
    public val androidToolType: Int,
) {
    UNKNOWN(0),
    FINGER(1),
    STYLUS(2),
    MOUSE(3),
    ERASER(4),
    ;

    /** True for tools that report pressure/tilt worth feeding to brushes. */
    public val reportsStylusData: Boolean get() = this == STYLUS || this == ERASER

    public companion object {
        public fun fromAndroidToolType(toolType: Int): PointerToolKind = entries.firstOrNull { it.androidToolType == toolType } ?: UNKNOWN
    }
}

/** Decoded `InputDevice` source mask (`MotionEvent.getSource`). */
public data class InputSourceInfo(
    public val rawMask: Int,
    public val isKeyboard: Boolean,
    public val isDpad: Boolean,
    public val isGamepad: Boolean,
    public val isJoystick: Boolean,
    public val isTouchscreen: Boolean,
    public val isMouse: Boolean,
    public val isStylus: Boolean,
    public val isTouchpad: Boolean,
    public val isRotaryEncoder: Boolean,
) {
    /** Coarse family for glyphs/last-device tracking, most specific first. */
    public val family: String
        get() =
            when {
                isGamepad || isJoystick -> "gamepad"
                isStylus -> "stylus"
                isMouse -> "mouse"
                isTouchscreen -> "touch"
                isKeyboard || isDpad -> "keyboard"
                isTouchpad -> "touchpad"
                isRotaryEncoder -> "rotary"
                else -> "unknown"
            }
}

public object AndroidSourceMasks {
    // InputDevice source constants (public SDK values).
    public const val SOURCE_KEYBOARD: Int = 0x00000101
    public const val SOURCE_DPAD: Int = 0x00000201
    public const val SOURCE_GAMEPAD: Int = 0x00000401
    public const val SOURCE_TOUCHSCREEN: Int = 0x00001002
    public const val SOURCE_MOUSE: Int = 0x00002002
    public const val SOURCE_STYLUS: Int = 0x00004002
    public const val SOURCE_MOUSE_RELATIVE: Int = 0x00020004
    public const val SOURCE_TOUCHPAD: Int = 0x00100008
    public const val SOURCE_JOYSTICK: Int = 0x01000010
    public const val SOURCE_ROTARY_ENCODER: Int = 0x00400000

    /**
     * Decodes a source mask. Sources are class-bit composites, so the
     * check is "all bits of the constant present", not equality: a
     * gamepad reporting SOURCE_GAMEPAD | SOURCE_JOYSTICK must decode as
     * both, which naive equality checks in the wild get wrong.
     */
    public fun decode(mask: Int): InputSourceInfo {
        fun has(source: Int): Boolean = mask and source == source
        return InputSourceInfo(
            rawMask = mask,
            isKeyboard = has(SOURCE_KEYBOARD),
            isDpad = has(SOURCE_DPAD),
            isGamepad = has(SOURCE_GAMEPAD),
            isJoystick = has(SOURCE_JOYSTICK),
            isTouchscreen = has(SOURCE_TOUCHSCREEN),
            isMouse = has(SOURCE_MOUSE) || has(SOURCE_MOUSE_RELATIVE),
            isStylus = has(SOURCE_STYLUS),
            isTouchpad = has(SOURCE_TOUCHPAD),
            isRotaryEncoder = has(SOURCE_ROTARY_ENCODER),
        )
    }
}

/**
 * One axis range as `InputDevice.MotionRange` reports it: [flat] is the
 * hardware dead zone around center, [fuzz] the noise amplitude, and
 * [resolution] the smallest meaningful step. Ignoring flat/fuzz is why
 * cheap gamepads drift in naive ports.
 */
public data class AxisRange(
    public val min: Float,
    public val max: Float,
    public val flat: Float = 0f,
    public val fuzz: Float = 0f,
    public val resolution: Float = 0f,
) {
    init {
        require(min < max) { "axis range must have min < max" }
        require(flat >= 0f && fuzz >= 0f && resolution >= 0f) { "flat/fuzz/resolution must not be negative" }
    }

    public val center: Float get() = (min + max) / 2f

    /** True for trigger-style axes that rest at [min] instead of center. */
    public val restsAtMin: Boolean get() = min >= 0f

    /**
     * Normalizes a raw value to [-1, 1] (centered axes) or [0, 1]
     * (trigger axes), applying the flat dead zone with rescaling so the
     * usable travel still reaches full deflection.
     */
    public fun normalize(raw: Float): Float {
        val clamped = raw.coerceIn(min, max)
        return if (restsAtMin) {
            val span = max - min
            val value = (clamped - min) / span
            val flatFraction = (flat / span).coerceIn(0f, 0.9f)
            if (value <= flatFraction) 0f else (value - flatFraction) / (1f - flatFraction)
        } else {
            val halfSpan = (max - min) / 2f
            val value = (clamped - center) / halfSpan
            val flatFraction = (flat / halfSpan).coerceIn(0f, 0.9f)
            val magnitude = abs(value)
            if (magnitude <= flatFraction) {
                0f
            } else {
                val rescaled = (magnitude - flatFraction) / (1f - flatFraction)
                if (value < 0f) -rescaled else rescaled
            }
        }
    }

    /** Quantizes to the axis resolution; values inside fuzz of [previous] hold still. */
    public fun denoise(
        raw: Float,
        previous: Float,
    ): Float {
        if (fuzz > 0f && abs(raw - previous) <= fuzz) return previous
        if (resolution <= 0f) return raw
        val steps = kotlin.math.round(raw / resolution)
        return steps * resolution
    }
}

/**
 * Learned axis calibration for one physical control: the player wiggles
 * the stick, we record observed extremes and resting center, and
 * [apply] maps raw values through the learned range. Handles sticks
 * that never reach ±1 and triggers with a resting offset.
 */
public class AxisCalibrator {
    private var observedMin: Float = Float.POSITIVE_INFINITY
    private var observedMax: Float = Float.NEGATIVE_INFINITY
    private var restSum: Double = 0.0
    private var restCount: Int = 0

    public val sampleCount: Int get() = restCount
    public val hasExtremes: Boolean get() = observedMin <= observedMax

    public fun observeExtreme(raw: Float) {
        if (raw < observedMin) observedMin = raw
        if (raw > observedMax) observedMax = raw
    }

    public fun observeRest(raw: Float) {
        restSum += raw
        restCount++
        observeExtreme(raw)
    }

    public fun restCenter(): Float = if (restCount == 0) 0f else (restSum / restCount).toFloat()

    /**
     * Maps [raw] to [-1, 1] using learned extremes, with a dead zone of
     * [deadzoneFraction] of travel around the resting center. Falls back
     * to clamping when calibration has not seen both sides yet.
     */
    public fun apply(
        raw: Float,
        deadzoneFraction: Float = 0.08f,
    ): Float {
        require(deadzoneFraction in 0f..0.5f) { "deadzoneFraction must be in [0, 0.5]" }
        if (!hasExtremes) return raw.coerceIn(-1f, 1f)
        val center = restCenter()
        val delta = raw - center
        val travel = if (delta >= 0f) observedMax - center else center - observedMin
        if (travel <= 0f) return 0f
        val value = (delta / travel).coerceIn(-1f, 1f)
        val magnitude = abs(value)
        if (magnitude <= deadzoneFraction) return 0f
        val rescaled = (magnitude - deadzoneFraction) / (1f - deadzoneFraction)
        return if (value < 0f) -rescaled else rescaled
    }

    public fun reset() {
        observedMin = Float.POSITIVE_INFINITY
        observedMax = Float.NEGATIVE_INFINITY
        restSum = 0.0
        restCount = 0
    }
}

/** Trigger-as-button with hysteresis, so a resting finger cannot chatter. */
public class TriggerButton(
    public val pressThreshold: Float = 0.55f,
    public val releaseThreshold: Float = 0.35f,
) {
    init {
        require(releaseThreshold < pressThreshold) { "release must be below press for hysteresis" }
        require(pressThreshold in 0f..1f && releaseThreshold in 0f..1f) { "thresholds must be in [0, 1]" }
    }

    public var isPressed: Boolean = false
        private set

    /** Feeds one analog value; returns true only on the press edge. */
    public fun update(value: Float): Boolean {
        val clamped = value.coerceIn(0f, 1f)
        return if (!isPressed && clamped >= pressThreshold) {
            isPressed = true
            true
        } else {
            if (isPressed && clamped <= releaseThreshold) isPressed = false
            false
        }
    }

    public fun reset() {
        isPressed = false
    }
}

/** One stylus sample after translation (pressure, tilt, hover). */
public data class StylusReading(
    public val x: Float,
    public val y: Float,
    public val pressure: Float,
    public val tiltRadians: Float,
    public val orientationRadians: Float,
    public val hoverDistance: Float,
    public val isEraser: Boolean,
    public val isHovering: Boolean,
) {
    /** Brush direction implied by tilt+orientation, unit length or zero. */
    public fun brushDirection(): Pair<Float, Float> {
        if (tiltRadians <= 0f) return 0f to 0f
        // Android orientation: 0 = pointing up-screen, clockwise positive.
        return sin(orientationRadians) to -cos(orientationRadians)
    }

    /** Effective brush radius factor: pressure widened by tilt (calligraphy). */
    public fun brushScale(): Float {
        val tiltFactor = 1f + sin(tiltRadians.coerceIn(0f, 1.57f)) * 0.8f
        return pressure.coerceIn(0f, 1f) * tiltFactor
    }
}

public object StylusTranslator {
    /**
     * Builds a [StylusReading] from raw MotionEvent axis values.
     * [pressureCurveExponent] shapes pressure (<1 = softer touch reaches
     * full pressure sooner, the usual drawing-app feel).
     */
    public fun translate(
        tool: PointerToolKind,
        x: Float,
        y: Float,
        rawPressure: Float,
        tiltRadians: Float,
        orientationRadians: Float,
        hoverDistance: Float,
        pressureCurveExponent: Float = 0.8f,
    ): StylusReading {
        require(pressureCurveExponent > 0f) { "pressure curve exponent must be positive" }
        val clampedPressure = rawPressure.coerceIn(0f, 1f)
        val shaped =
            if (clampedPressure == 0f) {
                0f
            } else {
                kotlin.math.exp(kotlin.math.ln(clampedPressure) * pressureCurveExponent)
            }
        return StylusReading(
            x = x,
            y = y,
            pressure = shaped,
            tiltRadians = tiltRadians.coerceIn(0f, 1.57f),
            orientationRadians = orientationRadians,
            hoverDistance = hoverDistance.coerceAtLeast(0f),
            isEraser = tool == PointerToolKind.ERASER,
            isHovering = hoverDistance > 0f && clampedPressure == 0f,
        )
    }
}

/** Decoded `KeyEvent.getMetaState` bits. */
public data class ModifierState(
    public val shift: Boolean = false,
    public val alt: Boolean = false,
    public val ctrl: Boolean = false,
    public val meta: Boolean = false,
    public val function: Boolean = false,
    public val capsLock: Boolean = false,
    public val numLock: Boolean = false,
    public val scrollLock: Boolean = false,
) {
    /** Canonical chord prefix, e.g. `ctrl+shift`, empty when no modifiers. */
    public fun chordPrefix(): String =
        listOfNotNull(
            if (ctrl) "ctrl" else null,
            if (alt) "alt" else null,
            if (shift) "shift" else null,
            if (meta) "meta" else null,
            if (function) "fn" else null,
        ).joinToString("+")

    public val hasChordModifiers: Boolean get() = ctrl || alt || shift || meta || function
}

public object AndroidMetaState {
    // KeyEvent META_* bits (public SDK values).
    public const val META_SHIFT_ON: Int = 0x00000001
    public const val META_ALT_ON: Int = 0x00000002
    public const val META_SYM_ON: Int = 0x00000004
    public const val META_FUNCTION_ON: Int = 0x00000008
    public const val META_CTRL_ON: Int = 0x00001000
    public const val META_META_ON: Int = 0x00010000
    public const val META_CAPS_LOCK_ON: Int = 0x00100000
    public const val META_NUM_LOCK_ON: Int = 0x00200000
    public const val META_SCROLL_LOCK_ON: Int = 0x00400000

    public fun decode(metaState: Int): ModifierState =
        ModifierState(
            shift = metaState and META_SHIFT_ON != 0,
            alt = metaState and META_ALT_ON != 0,
            ctrl = metaState and META_CTRL_ON != 0,
            meta = metaState and META_META_ON != 0,
            function = metaState and META_FUNCTION_ON != 0,
            capsLock = metaState and META_CAPS_LOCK_ON != 0,
            numLock = metaState and META_NUM_LOCK_ON != 0,
            scrollLock = metaState and META_SCROLL_LOCK_ON != 0,
        )

    /** True when this meta state means "the letter should be uppercase". */
    public fun isUppercase(modifiers: ModifierState): Boolean = modifiers.shift xor modifiers.capsLock
}

/**
 * Key repeat policy for held keys (menus, text fields): first repeat
 * after [initialDelayMillis], then every [intervalMillis]. Android
 * delivers repeats itself for hardware keyboards; this model covers
 * gamepad/touch-driven repeats and makes the timing testable.
 */
public class KeyRepeatPolicy(
    public val initialDelayMillis: Long = 400L,
    public val intervalMillis: Long = 50L,
) {
    init {
        require(initialDelayMillis >= 0L && intervalMillis > 0L) { "repeat timings must be positive" }
    }

    /** Repeat events due for a key held since [downAtMillis], at [nowMillis]. */
    public fun repeatsDue(
        downAtMillis: Long,
        nowMillis: Long,
        alreadyFired: Int,
    ): Int {
        val held = nowMillis - downAtMillis
        if (held < initialDelayMillis) return 0
        val totalDue = 1 + ((held - initialDelayMillis) / intervalMillis).toInt()
        return (totalDue - alreadyFired).coerceAtLeast(0)
    }
}

/** Fractional mouse-wheel accumulation: trackpads emit partial notches. */
public class WheelAccumulator(
    public val notchThreshold: Float = 1f,
) {
    init {
        require(notchThreshold > 0f) { "notch threshold must be positive" }
    }

    private var remainderX: Float = 0f
    private var remainderY: Float = 0f

    /** Adds a wheel delta; returns whole notches to apply per axis. */
    public fun add(
        deltaX: Float,
        deltaY: Float,
    ): Pair<Int, Int> {
        remainderX += deltaX
        remainderY += deltaY
        val notchesX = (remainderX / notchThreshold).toInt()
        val notchesY = (remainderY / notchThreshold).toInt()
        remainderX -= notchesX * notchThreshold
        remainderY -= notchesY * notchThreshold
        return notchesX to notchesY
    }

    public fun remainder(): Pair<Float, Float> = remainderX to remainderY

    public fun reset() {
        remainderX = 0f
        remainderY = 0f
    }
}

/** Relative mouse-capture deltas with sensitivity and optional Y inversion. */
public class MouseCaptureModel(
    public val sensitivity: Float = 1f,
    public val invertY: Boolean = false,
    public val maxDeltaPerEvent: Float = 250f,
) {
    init {
        require(sensitivity > 0f && maxDeltaPerEvent > 0f) { "sensitivity/clamp must be positive" }
    }

    private var totalX: Double = 0.0
    private var totalY: Double = 0.0

    /**
     * Applies one relative-motion event. Huge deltas (window refocus,
     * driver glitches) are clamped per event so the camera cannot spin
     * 360° from one bad sample.
     */
    public fun apply(
        deltaX: Float,
        deltaY: Float,
    ): Pair<Float, Float> {
        val clampedX = deltaX.coerceIn(-maxDeltaPerEvent, maxDeltaPerEvent) * sensitivity
        val clampedY =
            deltaY.coerceIn(-maxDeltaPerEvent, maxDeltaPerEvent) * sensitivity *
                if (invertY) -1f else 1f
        totalX += clampedX
        totalY += clampedY
        return clampedX to clampedY
    }

    public fun totals(): Pair<Double, Double> = totalX to totalY

    public fun reset() {
        totalX = 0.0
        totalY = 0.0
    }
}

/** Which screen edge a predictive-back gesture started from. */
public enum class BackGestureEdge {
    LEFT,
    RIGHT,
    NONE,
}

/**
 * Predictive back (Android 13+ gesture, default from API 36): the system
 * reports progress while the player swipes; the game previews the
 * destination and either commits or cancels. This model owns the
 * decision thresholds and the preview transform so behaviour is
 * identical in the emulator tests and on devices.
 */
public class PredictiveBackModel(
    public val commitProgressThreshold: Float = 0.35f,
    public val commitVelocityThreshold: Float = 900f,
) {
    init {
        require(commitProgressThreshold in 0f..1f) { "commit progress must be in [0, 1]" }
        require(commitVelocityThreshold > 0f) { "commit velocity must be positive" }
    }

    public var isActive: Boolean = false
        private set
    public var progress: Float = 0f
        private set
    public var edge: BackGestureEdge = BackGestureEdge.NONE
        private set

    public fun onStarted(edge: BackGestureEdge) {
        isActive = true
        progress = 0f
        this.edge = edge
    }

    public fun onProgressed(progress: Float) {
        if (isActive) this.progress = progress.coerceIn(0f, 1f)
    }

    /**
     * Ends the gesture; returns true when back should commit. A fast
     * fling commits even below the progress threshold; a slow release
     * below it cancels and the preview animates back.
     */
    public fun onEnded(velocityPxPerSecond: Float): Boolean {
        if (!isActive) return false
        val commit = progress >= commitProgressThreshold || velocityPxPerSecond >= commitVelocityThreshold
        isActive = false
        progress = 0f
        edge = BackGestureEdge.NONE
        return commit
    }

    public fun onCancelled() {
        isActive = false
        progress = 0f
        edge = BackGestureEdge.NONE
    }

    /**
     * Preview transform for the current progress: the leaving screen
     * shrinks to 90% and slides toward the gesture edge, matching the
     * platform's cross-activity animation closely enough for games.
     */
    public fun previewScale(): Float = 1f - 0.1f * easedProgress()

    public fun previewTranslationFraction(): Float {
        val direction =
            when (edge) {
                BackGestureEdge.LEFT -> 1f
                BackGestureEdge.RIGHT -> -1f
                BackGestureEdge.NONE -> 0f
            }
        return direction * 0.25f * easedProgress()
    }

    private fun easedProgress(): Float {
        // Ease-out cubic: fast start, gentle settle, like the system curve.
        val remaining = 1f - progress
        return 1f - remaining * remaining * remaining
    }
}

/**
 * Sensor batching plan: Android can batch gyro/accelerometer samples in
 * the sensor hub FIFO and deliver them in bursts, saving power. The
 * engine wants low latency while playing and deep batching in menus;
 * this planner turns a desired rate + latency budget into the
 * `registerListener` parameters and predicts flush times.
 */
public data class SensorBatchPlan(
    public val samplingPeriodMicros: Int,
    public val maxReportLatencyMicros: Int,
    public val expectedBatchSize: Int,
    public val fifoCapacity: Int,
) {
    /** True when the FIFO can hold a full batch without dropping samples. */
    public val fitsFifo: Boolean get() = expectedBatchSize <= fifoCapacity

    /** Worst-case age of the oldest sample when a batch is delivered. */
    public val worstSampleAgeMicros: Int get() = maxReportLatencyMicros + samplingPeriodMicros
}

public object SensorBatchPlanner {
    public const val SENSOR_DELAY_FASTEST_MICROS: Int = 0
    public const val SENSOR_DELAY_GAME_MICROS: Int = 20_000
    public const val SENSOR_DELAY_UI_MICROS: Int = 60_000
    public const val SENSOR_DELAY_NORMAL_MICROS: Int = 200_000

    /**
     * Plans batching for [rateHz] sampling with at most
     * [maxLatencyMillis] delivery latency on a sensor whose FIFO holds
     * [fifoCapacity] samples (0 = no batching hardware).
     */
    public fun plan(
        rateHz: Int,
        maxLatencyMillis: Int,
        fifoCapacity: Int,
    ): SensorBatchPlan {
        require(rateHz in 1..1000) { "rateHz must be in [1, 1000]" }
        require(maxLatencyMillis >= 0) { "latency budget must not be negative" }
        require(fifoCapacity >= 0) { "fifo capacity must not be negative" }
        val periodMicros = 1_000_000 / rateHz
        if (fifoCapacity == 0 || maxLatencyMillis == 0) {
            return SensorBatchPlan(periodMicros, 0, 1, fifoCapacity)
        }
        val latencyMicros = maxLatencyMillis * 1000
        val batchSize = (latencyMicros / periodMicros).coerceAtLeast(1)
        // Never plan a batch the FIFO cannot hold; shrink latency instead.
        val effectiveBatch = minOf(batchSize, fifoCapacity)
        return SensorBatchPlan(
            samplingPeriodMicros = periodMicros,
            maxReportLatencyMicros = effectiveBatch * periodMicros,
            expectedBatchSize = effectiveBatch,
            fifoCapacity = fifoCapacity,
        )
    }

    /** Gameplay gyro: 200 Hz, near-zero latency (aim must not lag). */
    public fun gameplayGyro(fifoCapacity: Int): SensorBatchPlan = plan(200, 0, fifoCapacity)

    /** Menu/idle motion: 50 Hz batched up to 200 ms for power saving. */
    public fun idleMotion(fifoCapacity: Int): SensorBatchPlan = plan(50, 200, fifoCapacity)
}

/** Density-scaled touch thresholds (the values ViewConfiguration derives). */
public data class TouchThresholds(
    public val touchSlopPx: Float,
    public val doubleTapSlopPx: Float,
    public val longPressTimeoutMillis: Long,
    public val doubleTapTimeoutMillis: Long,
    public val tapTimeoutMillis: Long,
) {
    public companion object {
        /** Android defaults at mdpi: 8dp slop, 400ms long-press, 300ms double-tap. */
        public fun forDensity(density: Float): TouchThresholds {
            require(density > 0f) { "density must be positive" }
            return TouchThresholds(
                touchSlopPx = 8f * density,
                doubleTapSlopPx = 100f * density,
                longPressTimeoutMillis = 400L,
                doubleTapTimeoutMillis = 300L,
                tapTimeoutMillis = 100L,
            )
        }
    }
}

/** Outcome of feeding one tap into [TapSequenceDetector]. */
public enum class TapOutcome {
    SINGLE_TAP_PENDING,
    DOUBLE_TAP,
    LONG_PRESS,
    DRAG_STARTED,
    IGNORED,
}

/**
 * Tap / double-tap / long-press / drag disambiguation over raw pointer
 * phases, using [TouchThresholds]. This is the state machine behind
 * touch buttons that must not fire twice or swallow drags.
 */
public class TapSequenceDetector(
    public val thresholds: TouchThresholds,
) {
    private var downAtMillis: Long = -1L
    private var downX: Float = 0f
    private var downY: Float = 0f
    private var dragging: Boolean = false
    private var longPressFired: Boolean = false
    private var lastTapUpAtMillis: Long = -1L
    private var lastTapX: Float = 0f
    private var lastTapY: Float = 0f

    public fun onDown(
        x: Float,
        y: Float,
        nowMillis: Long,
    ) {
        downAtMillis = nowMillis
        downX = x
        downY = y
        dragging = false
        longPressFired = false
    }

    public fun onMove(
        x: Float,
        y: Float,
        nowMillis: Long,
    ): TapOutcome {
        if (downAtMillis < 0L) return TapOutcome.IGNORED
        if (!dragging && hypot(x - downX, y - downY) > thresholds.touchSlopPx) {
            dragging = true
            return TapOutcome.DRAG_STARTED
        }
        if (!dragging && !longPressFired && nowMillis - downAtMillis >= thresholds.longPressTimeoutMillis) {
            longPressFired = true
            return TapOutcome.LONG_PRESS
        }
        return TapOutcome.IGNORED
    }

    /** Periodic check so long-press fires even without movement. */
    public fun onTick(nowMillis: Long): TapOutcome {
        if (downAtMillis < 0L || dragging || longPressFired) return TapOutcome.IGNORED
        if (nowMillis - downAtMillis >= thresholds.longPressTimeoutMillis) {
            longPressFired = true
            return TapOutcome.LONG_PRESS
        }
        return TapOutcome.IGNORED
    }

    public fun onUp(
        x: Float,
        y: Float,
        nowMillis: Long,
    ): TapOutcome {
        if (downAtMillis < 0L) return TapOutcome.IGNORED
        val wasDragging = dragging
        val wasLongPress = longPressFired
        downAtMillis = -1L
        dragging = false
        longPressFired = false
        if (wasDragging || wasLongPress) return TapOutcome.IGNORED
        val sinceLastTap = nowMillis - lastTapUpAtMillis
        val nearLastTap = hypot(x - lastTapX, y - lastTapY) <= thresholds.doubleTapSlopPx
        return if (lastTapUpAtMillis >= 0L && sinceLastTap <= thresholds.doubleTapTimeoutMillis && nearLastTap) {
            lastTapUpAtMillis = -1L
            TapOutcome.DOUBLE_TAP
        } else {
            lastTapUpAtMillis = nowMillis
            lastTapX = x
            lastTapY = y
            TapOutcome.SINGLE_TAP_PENDING
        }
    }

    public fun onCancel() {
        downAtMillis = -1L
        dragging = false
        longPressFired = false
    }
}

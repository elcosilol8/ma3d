package dev.ma3d.math

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Named easing curves. Every function maps [0, 1] to a progress value. */
public enum class EaseKind {
    LINEAR,
    IN_QUAD,
    OUT_QUAD,
    IN_OUT_QUAD,
    IN_CUBIC,
    OUT_CUBIC,
    IN_OUT_CUBIC,
    IN_QUART,
    OUT_QUART,
    IN_OUT_QUART,
    IN_QUINT,
    OUT_QUINT,
    IN_OUT_QUINT,
    IN_SINE,
    OUT_SINE,
    IN_OUT_SINE,
    IN_EXPO,
    OUT_EXPO,
    IN_OUT_EXPO,
    IN_CIRC,
    OUT_CIRC,
    IN_OUT_CIRC,
    IN_BACK,
    OUT_BACK,
    IN_OUT_BACK,
    IN_ELASTIC,
    OUT_ELASTIC,
    IN_OUT_ELASTIC,
    IN_BOUNCE,
    OUT_BOUNCE,
    IN_OUT_BOUNCE,
}

/**
 * The full standard easing family (easings.net definitions), each in
 * in/out/in-out form, plus CSS cubic-bezier evaluation and step functions.
 * Inputs are clamped to [0, 1]; back/elastic may overshoot by design.
 */
public object Easing {
    private const val BACK_S: Double = 1.70158
    private const val BACK_S2: Double = BACK_S * 1.525

    public fun apply(
        kind: EaseKind,
        t: Double,
    ): Double {
        val x = t.coerceIn(0.0, 1.0)
        return applyPolynomial(kind, x) ?: applyTrigExpoCirc(kind, x) ?: applyBackElasticBounce(kind, x)
    }

    /** Linear through quintic families; null for the transcendental ones. */
    private fun applyPolynomial(
        kind: EaseKind,
        x: Double,
    ): Double? =
        when (kind) {
            EaseKind.LINEAR -> x
            EaseKind.IN_QUAD -> x * x
            EaseKind.OUT_QUAD -> 1.0 - (1.0 - x) * (1.0 - x)
            EaseKind.IN_OUT_QUAD -> if (x < 0.5) 2.0 * x * x else 1.0 - (-2.0 * x + 2.0).pow(2) / 2.0
            EaseKind.IN_CUBIC -> x * x * x
            EaseKind.OUT_CUBIC -> 1.0 - (1.0 - x).pow(3)
            EaseKind.IN_OUT_CUBIC -> if (x < 0.5) 4.0 * x * x * x else 1.0 - (-2.0 * x + 2.0).pow(3) / 2.0
            EaseKind.IN_QUART -> x.pow(4)
            EaseKind.OUT_QUART -> 1.0 - (1.0 - x).pow(4)
            EaseKind.IN_OUT_QUART -> if (x < 0.5) 8.0 * x.pow(4) else 1.0 - (-2.0 * x + 2.0).pow(4) / 2.0
            EaseKind.IN_QUINT -> x.pow(5)
            EaseKind.OUT_QUINT -> 1.0 - (1.0 - x).pow(5)
            EaseKind.IN_OUT_QUINT -> if (x < 0.5) 16.0 * x.pow(5) else 1.0 - (-2.0 * x + 2.0).pow(5) / 2.0
            else -> null
        }

    /** Sine/expo/circ families; null for back/elastic/bounce. */
    private fun applyTrigExpoCirc(
        kind: EaseKind,
        x: Double,
    ): Double? =
        when (kind) {
            EaseKind.IN_SINE -> 1.0 - cos(x * PI / 2.0)
            EaseKind.OUT_SINE -> sin(x * PI / 2.0)
            EaseKind.IN_OUT_SINE -> -(cos(PI * x) - 1.0) / 2.0
            EaseKind.IN_EXPO -> if (x == 0.0) 0.0 else 2.0.pow(10.0 * x - 10.0)
            EaseKind.OUT_EXPO -> if (x == 1.0) 1.0 else 1.0 - 2.0.pow(-10.0 * x)
            EaseKind.IN_OUT_EXPO ->
                when {
                    x == 0.0 -> 0.0
                    x == 1.0 -> 1.0
                    x < 0.5 -> 2.0.pow(20.0 * x - 10.0) / 2.0
                    else -> (2.0 - 2.0.pow(-20.0 * x + 10.0)) / 2.0
                }
            EaseKind.IN_CIRC -> 1.0 - sqrt(1.0 - x * x)
            EaseKind.OUT_CIRC -> sqrt(1.0 - (x - 1.0).pow(2))
            EaseKind.IN_OUT_CIRC ->
                if (x < 0.5) {
                    (1.0 - sqrt(1.0 - (2.0 * x).pow(2))) / 2.0
                } else {
                    (sqrt(1.0 - (-2.0 * x + 2.0).pow(2)) + 1.0) / 2.0
                }
            else -> null
        }

    /** Back/elastic/bounce families (may overshoot [0, 1] by design). */
    private fun applyBackElasticBounce(
        kind: EaseKind,
        x: Double,
    ): Double =
        when (kind) {
            EaseKind.IN_BACK -> (BACK_S + 1.0) * x * x * x - BACK_S * x * x
            EaseKind.OUT_BACK -> 1.0 + (BACK_S + 1.0) * (x - 1.0).pow(3) + BACK_S * (x - 1.0).pow(2)
            EaseKind.IN_OUT_BACK ->
                if (x < 0.5) {
                    ((2.0 * x).pow(2) * ((BACK_S2 + 1.0) * 2.0 * x - BACK_S2)) / 2.0
                } else {
                    ((2.0 * x - 2.0).pow(2) * ((BACK_S2 + 1.0) * (2.0 * x - 2.0) + BACK_S2) + 2.0) / 2.0
                }
            EaseKind.IN_ELASTIC ->
                when {
                    x == 0.0 -> 0.0
                    x == 1.0 -> 1.0
                    else -> -2.0.pow(10.0 * x - 10.0) * sin((x * 10.0 - 10.75) * (2.0 * PI / 3.0))
                }
            EaseKind.OUT_ELASTIC ->
                when {
                    x == 0.0 -> 0.0
                    x == 1.0 -> 1.0
                    else -> 2.0.pow(-10.0 * x) * sin((x * 10.0 - 0.75) * (2.0 * PI / 3.0)) + 1.0
                }
            EaseKind.IN_OUT_ELASTIC ->
                when {
                    x == 0.0 -> 0.0
                    x == 1.0 -> 1.0
                    x < 0.5 -> -(2.0.pow(20.0 * x - 10.0) * sin((20.0 * x - 11.125) * (2.0 * PI / 4.5))) / 2.0
                    else -> 2.0.pow(-20.0 * x + 10.0) * sin((20.0 * x - 11.125) * (2.0 * PI / 4.5)) / 2.0 + 1.0
                }
            EaseKind.IN_BOUNCE -> 1.0 - outBounce(1.0 - x)
            EaseKind.OUT_BOUNCE -> outBounce(x)
            EaseKind.IN_OUT_BOUNCE ->
                if (x < 0.5) {
                    (1.0 - outBounce(1.0 - 2.0 * x)) / 2.0
                } else {
                    (1.0 + outBounce(2.0 * x - 1.0)) / 2.0
                }
            else -> x
        }

    private fun outBounce(x: Double): Double {
        val n1 = 7.5625
        val d1 = 2.75
        return when {
            x < 1.0 / d1 -> n1 * x * x
            x < 2.0 / d1 -> {
                val y = x - 1.5 / d1
                n1 * y * y + 0.75
            }
            x < 2.5 / d1 -> {
                val y = x - 2.25 / d1
                n1 * y * y + 0.9375
            }
            else -> {
                val y = x - 2.625 / d1
                n1 * y * y + 0.984375
            }
        }
    }

    public fun apply(
        kind: EaseKind,
        t: Float,
    ): Float = apply(kind, t.toDouble()).toFloat()

    /** Numerical derivative (velocity) of an easing curve. */
    public fun derivative(
        kind: EaseKind,
        t: Double,
        epsilon: Double = 1e-6,
    ): Double {
        val t0 = (t - epsilon).coerceIn(0.0, 1.0)
        val t1 = (t + epsilon).coerceIn(0.0, 1.0)
        return (apply(kind, t1) - apply(kind, t0)) / (t1 - t0)
    }

    public fun smoothstep(
        edge0: Double,
        edge1: Double,
        x: Double,
    ): Double {
        require(edge1 != edge0) { "smoothstep edges must differ" }
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    public fun smootherstep(
        edge0: Double,
        edge1: Double,
        x: Double,
    ): Double {
        require(edge1 != edge0) { "smootherstep edges must differ" }
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0.0, 1.0)
        return t * t * t * (t * (t * 6.0 - 15.0) + 10.0)
    }

    /** Inverse smoothstep: given y in [0,1], the x that produces it. */
    public fun inverseSmoothstep(y: Double): Double {
        val clamped = y.coerceIn(0.0, 1.0)
        return 0.5 - sin(kotlin.math.asin(1.0 - 2.0 * clamped) / 3.0)
    }

    public fun step(
        edge: Double,
        x: Double,
    ): Double = if (x < edge) 0.0 else 1.0

    /** CSS steps() timing: [count] discrete jumps. */
    public fun steps(
        t: Double,
        count: Int,
        jumpAtStart: Boolean = false,
    ): Double {
        require(count >= 1) { "steps count must be >= 1" }
        val x = t.coerceIn(0.0, 1.0)
        val scaled = x * count
        return if (jumpAtStart) {
            minOf((kotlin.math.floor(scaled) + 1.0) / count, 1.0)
        } else {
            kotlin.math.floor(scaled) / count
        }
    }

    public fun pingPong(
        t: Double,
        length: Double,
    ): Double {
        require(length > 0.0) { "length must be positive" }
        val cycle = ((t % (2.0 * length)) + 2.0 * length) % (2.0 * length)
        return if (cycle <= length) cycle else 2.0 * length - cycle
    }

    public fun repeat(
        t: Double,
        length: Double,
    ): Double {
        require(length > 0.0) { "length must be positive" }
        return ((t % length) + length) % length
    }

    public fun wrapAngle(radians: Double): Double {
        var angle = radians % (2.0 * PI)
        if (angle > PI) angle -= 2.0 * PI
        if (angle < -PI) angle += 2.0 * PI
        return angle
    }

    public fun lerpAngle(
        a: Double,
        b: Double,
        t: Double,
    ): Double = a + wrapAngle(b - a) * t

    public fun damp(
        current: Double,
        target: Double,
        lambda: Double,
        dt: Double,
    ): Double {
        require(lambda >= 0.0 && dt >= 0.0) { "damp needs lambda >= 0 and dt >= 0" }
        return target + (current - target) * kotlin.math.exp(-lambda * dt)
    }

    public fun inverseLerp(
        a: Double,
        b: Double,
        value: Double,
    ): Double {
        require(a != b) { "inverseLerp endpoints must differ" }
        return (value - a) / (b - a)
    }

    public fun remap(
        value: Double,
        fromMin: Double,
        fromMax: Double,
        toMin: Double,
        toMax: Double,
    ): Double = toMin + inverseLerp(fromMin, fromMax, value) * (toMax - toMin)
}

/**
 * CSS cubic-bezier(x1, y1, x2, y2) timing function. Solves x(u) = t with
 * Newton-Raphson plus bisection fallback, then returns y(u).
 */
public class CubicBezierEasing(
    public val x1: Double,
    public val y1: Double,
    public val x2: Double,
    public val y2: Double,
) {
    init {
        require(x1 in 0.0..1.0 && x2 in 0.0..1.0) { "cubic-bezier x control points must be in [0, 1]" }
    }

    private fun sampleX(u: Double): Double {
        val v = 1.0 - u
        return 3.0 * v * v * u * x1 + 3.0 * v * u * u * x2 + u * u * u
    }

    private fun sampleY(u: Double): Double {
        val v = 1.0 - u
        return 3.0 * v * v * u * y1 + 3.0 * v * u * u * y2 + u * u * u
    }

    private fun sampleDerivativeX(u: Double): Double {
        val v = 1.0 - u
        return 3.0 * v * v * x1 + 6.0 * v * u * (x2 - x1) + 3.0 * u * u * (1.0 - x2)
    }

    public fun apply(t: Double): Double {
        val x = t.coerceIn(0.0, 1.0)
        if (x == 0.0 || x == 1.0) return x
        var u = x
        for (iteration in 0 until 8) {
            val error = sampleX(u) - x
            if (kotlin.math.abs(error) < 1e-9) return sampleY(u)
            val derivative = sampleDerivativeX(u)
            if (kotlin.math.abs(derivative) < 1e-9) break
            u -= error / derivative
        }
        var low = 0.0
        var high = 1.0
        u = x
        for (iteration in 0 until 40) {
            val sampled = sampleX(u)
            if (kotlin.math.abs(sampled - x) < 1e-9) break
            if (sampled < x) low = u else high = u
            u = (low + high) / 2.0
        }
        return sampleY(u)
    }

    public companion object {
        public val EASE: CubicBezierEasing = CubicBezierEasing(0.25, 0.1, 0.25, 1.0)
        public val EASE_IN: CubicBezierEasing = CubicBezierEasing(0.42, 0.0, 1.0, 1.0)
        public val EASE_OUT: CubicBezierEasing = CubicBezierEasing(0.0, 0.0, 0.58, 1.0)
        public val EASE_IN_OUT: CubicBezierEasing = CubicBezierEasing(0.42, 0.0, 0.58, 1.0)
        public val LINEAR: CubicBezierEasing = CubicBezierEasing(0.0, 0.0, 1.0, 1.0)
    }
}

/** Keyframed scalar track with per-key easing to the next key. */
public class KeyframeTrack {
    private data class Key(
        val time: Double,
        val value: Double,
        val ease: EaseKind,
    )

    private val keys: MutableList<Key> = mutableListOf()

    public val keyCount: Int get() = keys.size

    public fun addKey(
        time: Double,
        value: Double,
        easeToNext: EaseKind = EaseKind.LINEAR,
    ): KeyframeTrack {
        val existing = keys.indexOfFirst { it.time == time }
        val key = Key(time, value, easeToNext)
        if (existing >= 0) {
            keys[existing] = key
        } else {
            val insertAt = keys.indexOfFirst { it.time > time }
            if (insertAt < 0) keys.add(key) else keys.add(insertAt, key)
        }
        return this
    }

    public fun evaluate(time: Double): Double {
        require(keys.isNotEmpty()) { "KeyframeTrack has no keys" }
        if (time <= keys[0].time) return keys[0].value
        if (time >= keys[keys.size - 1].time) return keys[keys.size - 1].value
        var index = 0
        while (index < keys.size - 1 && keys[index + 1].time < time) index++
        val from = keys[index]
        val to = keys[index + 1]
        val fraction = (time - from.time) / (to.time - from.time)
        return from.value + (to.value - from.value) * Easing.apply(from.ease, fraction)
    }

    public fun duration(): Double = if (keys.isEmpty()) 0.0 else keys[keys.size - 1].time - keys[0].time

    public fun clear() {
        keys.clear()
    }
}

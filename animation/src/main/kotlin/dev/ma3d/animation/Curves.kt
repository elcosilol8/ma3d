package dev.ma3d.animation

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Animation curves and easing functions.
 *
 * [FloatCurve] is a keyframed scalar curve with per-key interpolation modes
 * (constant, linear, smooth Hermite with tangents, cubic Bezier handles),
 * pre/post infinity modes (clamp, loop, ping-pong, extrapolate) and
 * derivative estimation. [Easing] is the standard Penner catalogue as pure
 * functions of t in [0, 1].
 */

public enum class CurveInterpolation { CONSTANT, LINEAR, SMOOTH, BEZIER }

public enum class CurveWrapMode { CLAMP, LOOP, PING_PONG, EXTRAPOLATE }

public data class CurveKey(
    public val time: Float,
    public val value: Float,
    public val interpolation: CurveInterpolation = CurveInterpolation.SMOOTH,
    /** Tangent slopes (value/second) for SMOOTH; auto when null. */
    public val inTangent: Float? = null,
    public val outTangent: Float? = null,
    /** Bezier control offsets relative to the key (dt, dv). */
    public val inControlDt: Float = 0.1f,
    public val inControlDv: Float = 0f,
    public val outControlDt: Float = 0.1f,
    public val outControlDv: Float = 0f,
) {
    init {
        require(time.isFinite() && value.isFinite()) { "key time/value must be finite" }
    }
}

public class FloatCurve(
    keys: List<CurveKey>,
    public val preWrap: CurveWrapMode = CurveWrapMode.CLAMP,
    public val postWrap: CurveWrapMode = CurveWrapMode.CLAMP,
) {
    public val keys: List<CurveKey> = keys.sortedBy { it.time }

    init {
        require(keys.isNotEmpty()) { "curve needs at least one key" }
        require(this.keys.zipWithNext().all { (a, b) -> a.time < b.time }) {
            "curve key times must be strictly increasing"
        }
    }

    public val duration: Float get() = keys.last().time - keys.first().time
    public val startTime: Float get() = keys.first().time
    public val endTime: Float get() = keys.last().time

    public fun minValue(): Float = keys.minOf { it.value }

    public fun maxValue(): Float = keys.maxOf { it.value }

    /** Samples the curve at [time], applying wrap modes outside the range. */
    public fun sample(time: Float): Float {
        require(time.isFinite()) { "time must be finite" }
        if (keys.size == 1) return keys.first().value
        val wrapped = wrapTime(time)
        return sampleInRange(wrapped)
    }

    private fun wrapTime(time: Float): Float {
        val start = startTime
        val end = endTime
        val span = end - start
        if (span <= 0f) return start
        return when {
            time < start ->
                when (preWrap) {
                    CurveWrapMode.CLAMP -> start
                    CurveWrapMode.EXTRAPOLATE -> time
                    CurveWrapMode.LOOP -> start + positiveModulo(time - start, span)
                    CurveWrapMode.PING_PONG -> pingPong(time, start, span)
                }
            time > end ->
                when (postWrap) {
                    CurveWrapMode.CLAMP -> end
                    CurveWrapMode.EXTRAPOLATE -> time
                    CurveWrapMode.LOOP -> start + positiveModulo(time - start, span)
                    CurveWrapMode.PING_PONG -> pingPong(time, start, span)
                }
            else -> time
        }
    }

    private fun positiveModulo(
        value: Float,
        span: Float,
    ): Float {
        var result = value % span
        if (result < 0f) result += span
        return result
    }

    private fun pingPong(
        time: Float,
        start: Float,
        span: Float,
    ): Float {
        val cycle = positiveModulo(time - start, span * 2f)
        return if (cycle <= span) start + cycle else start + (span * 2f - cycle)
    }

    private fun sampleInRange(time: Float): Float {
        if (time <= startTime) {
            return if (preWrap == CurveWrapMode.EXTRAPOLATE && time < startTime) {
                extrapolate(keys[0], keys[1], time)
            } else {
                keys.first().value
            }
        }
        if (time >= endTime) {
            return if (postWrap == CurveWrapMode.EXTRAPOLATE && time > endTime) {
                extrapolate(keys[keys.lastIndex - 1], keys.last(), time)
            } else {
                keys.last().value
            }
        }
        var index = 0
        while (index < keys.lastIndex - 1 && keys[index + 1].time <= time) {
            index++
        }
        val a = keys[index]
        val b = keys[index + 1]
        val span = b.time - a.time
        val t = (time - a.time) / span
        return when (a.interpolation) {
            CurveInterpolation.CONSTANT -> a.value
            CurveInterpolation.LINEAR -> a.value + (b.value - a.value) * t
            CurveInterpolation.SMOOTH -> {
                val outTangent = a.outTangent ?: autoTangent(index)
                val inTangent = b.inTangent ?: autoTangent(index + 1)
                hermite(a.value, b.value, outTangent * span, inTangent * span, t)
            }
            CurveInterpolation.BEZIER -> bezierSegment(a, b, t)
        }
    }

    private fun extrapolate(
        a: CurveKey,
        b: CurveKey,
        time: Float,
    ): Float {
        val slope = (b.value - a.value) / (b.time - a.time)
        return a.value + slope * (time - a.time)
    }

    /** Catmull-Rom style auto tangent at key [index]. */
    private fun autoTangent(index: Int): Float {
        val previous = keys[maxOf(0, index - 1)]
        val next = keys[minOf(keys.lastIndex, index + 1)]
        val dt = next.time - previous.time
        if (dt <= 0f) return 0f
        return (next.value - previous.value) / dt
    }

    private fun hermite(
        p0: Float,
        p1: Float,
        m0: Float,
        m1: Float,
        t: Float,
    ): Float {
        val t2 = t * t
        val t3 = t2 * t
        val h00 = 2f * t3 - 3f * t2 + 1f
        val h10 = t3 - 2f * t2 + t
        val h01 = -2f * t3 + 3f * t2
        val h11 = t3 - t2
        return h00 * p0 + h10 * m0 + h01 * p1 + h11 * m1
    }

    private fun bezierSegment(
        a: CurveKey,
        b: CurveKey,
        t: Float,
    ): Float {
        // Cubic Bezier in (time, value) space; solve x(u) = target time by
        // Newton/bisection, then evaluate y(u). Deterministic fixed iterations.
        val targetTime = a.time + (b.time - a.time) * t
        val x0 = a.time
        val x1 = a.time + a.outControlDt
        val x2 = b.time - b.inControlDt
        val x3 = b.time
        var lo = 0f
        var hi = 1f
        var u = t
        repeat(24) {
            val x = cubic(x0, x1, x2, x3, u)
            if (x < targetTime) lo = u else hi = u
            u = (lo + hi) * 0.5f
        }
        val y0 = a.value
        val y1 = a.value + a.outControlDv
        val y2 = b.value - b.inControlDv
        val y3 = b.value
        return cubic(y0, y1, y2, y3, u)
    }

    private fun cubic(
        p0: Float,
        p1: Float,
        p2: Float,
        p3: Float,
        t: Float,
    ): Float {
        val inv = 1f - t
        return inv * inv * inv * p0 +
            3f * inv * inv * t * p1 +
            3f * inv * t * t * p2 +
            t * t * t * p3
    }

    /** Numerical derivative (value/second) at [time]. */
    public fun derivative(
        time: Float,
        epsilon: Float = 0.001f,
    ): Float {
        require(epsilon > 0f) { "epsilon must be > 0" }
        return (sample(time + epsilon) - sample(time - epsilon)) / (2f * epsilon)
    }

    /** Integral approximation (trapezoid) between two times. */
    public fun integrate(
        from: Float,
        to: Float,
        steps: Int = 64,
    ): Float {
        require(steps > 0) { "steps must be > 0" }
        if (from == to) return 0f
        val dt = (to - from) / steps
        var sum = 0f
        for (i in 0..steps) {
            val weight = if (i == 0 || i == steps) 0.5f else 1f
            sum += sample(from + dt * i) * weight
        }
        return sum * dt
    }

    /** Curve with every value scaled/offset (amplitude remap). */
    public fun remapped(
        scale: Float,
        offset: Float,
    ): FloatCurve =
        FloatCurve(
            keys.map { key ->
                key.copy(
                    value = key.value * scale + offset,
                    inTangent = key.inTangent?.times(scale),
                    outTangent = key.outTangent?.times(scale),
                    inControlDv = key.inControlDv * scale,
                    outControlDv = key.outControlDv * scale,
                )
            },
            preWrap,
            postWrap,
        )

    public companion object {
        public fun constant(value: Float): FloatCurve = FloatCurve(listOf(CurveKey(0f, value, CurveInterpolation.CONSTANT)))

        public fun linear(
            from: Float,
            to: Float,
            duration: Float = 1f,
        ): FloatCurve {
            require(duration > 0f) { "duration must be > 0" }
            return FloatCurve(
                listOf(
                    CurveKey(0f, from, CurveInterpolation.LINEAR),
                    CurveKey(duration, to, CurveInterpolation.LINEAR),
                ),
            )
        }

        /** Smoothstep 0->1 over [duration] (S-curve). */
        public fun smoothstep(duration: Float = 1f): FloatCurve {
            require(duration > 0f) { "duration must be > 0" }
            return FloatCurve(
                listOf(
                    CurveKey(0f, 0f, CurveInterpolation.SMOOTH, outTangent = 0f),
                    CurveKey(duration, 1f, CurveInterpolation.SMOOTH, inTangent = 0f),
                ),
            )
        }

        /** Sine wave keyed at quarter periods, looping. */
        public fun sine(
            amplitude: Float = 1f,
            period: Float = 1f,
        ): FloatCurve {
            require(period > 0f) { "period must be > 0" }
            val quarter = period / 4f
            return FloatCurve(
                listOf(
                    CurveKey(0f, 0f),
                    CurveKey(quarter, amplitude),
                    CurveKey(quarter * 2f, 0f),
                    CurveKey(quarter * 3f, -amplitude),
                    CurveKey(period, 0f),
                ),
                preWrap = CurveWrapMode.LOOP,
                postWrap = CurveWrapMode.LOOP,
            )
        }
    }
}

/** Penner easing functions; input t is clamped to [0, 1]. */
public object Easing {
    public fun linear(t: Float): Float = t.coerceIn(0f, 1f)

    public fun quadIn(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x
    }

    public fun quadOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return 1f - (1f - x) * (1f - x)
    }

    public fun quadInOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return if (x < 0.5f) 2f * x * x else 1f - (-2f * x + 2f).pow(2) / 2f
    }

    public fun cubicIn(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * x
    }

    public fun cubicOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        val inv = 1f - x
        return 1f - inv * inv * inv
    }

    public fun cubicInOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return if (x < 0.5f) {
            4f * x * x * x
        } else {
            1f - (-2f * x + 2f).pow(3) / 2f
        }
    }

    public fun quartOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        val inv = 1f - x
        return 1f - inv * inv * inv * inv
    }

    public fun sineIn(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return 1f - cos(x * PI_F / 2f)
    }

    public fun sineOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return sin(x * PI_F / 2f)
    }

    public fun sineInOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return -(cos(PI_F * x) - 1f) / 2f
    }

    public fun expoOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return if (x >= 1f) 1f else 1f - 2f.pow(-10f * x)
    }

    public fun expoIn(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return if (x <= 0f) 0f else 2f.pow(10f * x - 10f)
    }

    public fun circOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return sqrt(maxOf(0f, 1f - (x - 1f) * (x - 1f)))
    }

    public fun circIn(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return 1f - sqrt(maxOf(0f, 1f - x * x))
    }

    public fun backOut(
        t: Float,
        overshoot: Float = 1.70158f,
    ): Float {
        val x = t.coerceIn(0f, 1f)
        val shifted = x - 1f
        return 1f + (overshoot + 1f) * shifted * shifted * shifted +
            overshoot * shifted * shifted
    }

    public fun backIn(
        t: Float,
        overshoot: Float = 1.70158f,
    ): Float {
        val x = t.coerceIn(0f, 1f)
        return (overshoot + 1f) * x * x * x - overshoot * x * x
    }

    public fun elasticOut(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        if (x == 0f || x == 1f) return x
        val c4 = 2f * PI_F / 3f
        return 2f.pow(-10f * x) * sin((x * 10f - 0.75f) * c4) + 1f
    }

    public fun bounceOut(t: Float): Float {
        var x = t.coerceIn(0f, 1f)
        val n1 = 7.5625f
        val d1 = 2.75f
        return when {
            x < 1f / d1 -> n1 * x * x
            x < 2f / d1 -> {
                x -= 1.5f / d1
                n1 * x * x + 0.75f
            }
            x < 2.5f / d1 -> {
                x -= 2.25f / d1
                n1 * x * x + 0.9375f
            }
            else -> {
                x -= 2.625f / d1
                n1 * x * x + 0.984375f
            }
        }
    }

    public fun bounceIn(t: Float): Float = 1f - bounceOut(1f - t.coerceIn(0f, 1f))

    /** Smoothstep polynomial 3t^2 - 2t^3. */
    public fun smoothstep(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }

    /** Smootherstep polynomial 6t^5 - 15t^4 + 10t^3 (Perlin). */
    public fun smootherstep(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * x * (x * (x * 6f - 15f) + 10f)
    }

    /** All named easings, for editor/tool enumeration. */
    public fun catalogue(): Map<String, (Float) -> Float> =
        linkedMapOf(
            "linear" to ::linear,
            "quadIn" to ::quadIn,
            "quadOut" to ::quadOut,
            "quadInOut" to ::quadInOut,
            "cubicIn" to ::cubicIn,
            "cubicOut" to ::cubicOut,
            "cubicInOut" to ::cubicInOut,
            "quartOut" to ::quartOut,
            "sineIn" to ::sineIn,
            "sineOut" to ::sineOut,
            "sineInOut" to ::sineInOut,
            "expoIn" to ::expoIn,
            "expoOut" to ::expoOut,
            "circIn" to ::circIn,
            "circOut" to ::circOut,
            "backIn" to { t: Float -> backIn(t) },
            "backOut" to { t: Float -> backOut(t) },
            "elasticOut" to ::elasticOut,
            "bounceIn" to ::bounceIn,
            "bounceOut" to ::bounceOut,
            "smoothstep" to ::smoothstep,
            "smootherstep" to ::smootherstep,
        )

    private const val PI_F: Float = 3.141592653589793f

    internal fun absValue(value: Float): Float = abs(value)
}

package dev.ma3d.kmp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Scalar float helpers and a float quaternion for the common layer. Angle
// helpers work in radians. Everything here is allocation-free.

/** Float scalar utilities; NaN propagates unless documented otherwise. */
public object ScalarMath {
    public const val TAU: Float = (2.0 * PI).toFloat()
    public const val DEG_TO_RAD: Float = (PI / 180.0).toFloat()
    public const val RAD_TO_DEG: Float = (180.0 / PI).toFloat()

    public fun clamp(
        value: Float,
        minValue: Float,
        maxValue: Float,
    ): Float = value.coerceIn(minValue, maxValue)

    public fun clamp01(value: Float): Float = value.coerceIn(0f, 1f)

    public fun lerp(
        a: Float,
        b: Float,
        t: Float,
    ): Float = a + (b - a) * t

    /** Inverse of [lerp]: where [value] sits between [a] and [b], unclamped. */
    public fun inverseLerp(
        a: Float,
        b: Float,
        value: Float,
    ): Float = if (a == b) 0f else (value - a) / (b - a)

    public fun remap(
        value: Float,
        fromMin: Float,
        fromMax: Float,
        toMin: Float,
        toMax: Float,
    ): Float = lerp(toMin, toMax, inverseLerp(fromMin, fromMax, value))

    public fun smoothStep(
        edge0: Float,
        edge1: Float,
        value: Float,
    ): Float {
        val t = clamp01(inverseLerp(edge0, edge1, value))
        return t * t * (3f - 2f * t)
    }

    public fun smootherStep(
        edge0: Float,
        edge1: Float,
        value: Float,
    ): Float {
        val t = clamp01(inverseLerp(edge0, edge1, value))
        return t * t * t * (t * (t * 6f - 15f) + 10f)
    }

    /** Wraps [value] into [0, length); length must be positive. */
    public fun repeat(
        value: Float,
        length: Float,
    ): Float {
        require(length > 0f) { "length must be > 0" }
        val wrapped = value - floorDiv(value, length) * length
        // Guard the float edge where value is an exact multiple.
        return if (wrapped >= length) 0f else wrapped
    }

    /** Triangle wave: 0 -> length -> 0 with period 2*length. */
    public fun pingPong(
        value: Float,
        length: Float,
    ): Float {
        val t = repeat(value, length * 2f)
        return length - abs(t - length)
    }

    /** Moves [current] toward [target] by at most [maxDelta]; never overshoots. */
    public fun moveTowards(
        current: Float,
        target: Float,
        maxDelta: Float,
    ): Float {
        require(maxDelta >= 0f) { "maxDelta must be >= 0" }
        val delta = target - current
        return if (abs(delta) <= maxDelta) target else current + signOf(delta) * maxDelta
    }

    /**
     * Frame-rate independent exponential smoothing: the fraction of the gap
     * closed per second is constant regardless of step size.
     */
    public fun damp(
        current: Float,
        target: Float,
        lambda: Float,
        deltaSeconds: Float,
    ): Float {
        require(lambda >= 0f && deltaSeconds >= 0f) { "lambda/deltaSeconds must be >= 0" }
        return lerp(current, target, 1f - exp(-lambda * deltaSeconds))
    }

    /** Snaps [value] to the nearest multiple of [step]. */
    public fun quantize(
        value: Float,
        step: Float,
    ): Float {
        require(step > 0f) { "step must be > 0" }
        return kotlin.math.round(value / step) * step
    }

    public fun approxEqual(
        a: Float,
        b: Float,
        epsilon: Float = 1e-6f,
    ): Boolean = abs(a - b) <= epsilon * max(1f, max(abs(a), abs(b)))

    /** Wraps an angle to [-PI, PI). */
    public fun wrapAngle(angle: Float): Float {
        var wrapped = repeat(angle + PI.toFloat(), TAU) - PI.toFloat()
        if (wrapped == -PI.toFloat()) wrapped = PI.toFloat()
        return wrapped
    }

    /** Shortest signed angular difference from [from] to [to], in [-PI, PI]. */
    public fun angleDifference(
        from: Float,
        to: Float,
    ): Float = wrapAngle(to - from)

    /** Interpolates along the shortest arc. */
    public fun lerpAngle(
        from: Float,
        to: Float,
        t: Float,
    ): Float = from + angleDifference(from, to) * t

    public fun moveTowardsAngle(
        current: Float,
        target: Float,
        maxDelta: Float,
    ): Float {
        val delta = angleDifference(current, target)
        return if (abs(delta) <= maxDelta) target else current + signOf(delta) * maxDelta
    }

    public fun degreesToRadians(degrees: Float): Float = degrees * DEG_TO_RAD

    public fun radiansToDegrees(radians: Float): Float = radians * RAD_TO_DEG

    private fun floorDiv(
        value: Float,
        length: Float,
    ): Float = kotlin.math.floor(value / length)

    private fun signOf(value: Float): Float =
        when {
            value > 0f -> 1f
            value < 0f -> -1f
            else -> 0f
        }
}

/**
 * Float quaternion (x, y, z, w). Multiplication composes rotations:
 * `a * b` applies b first, then a (column-vector convention, matching the
 * math module's Quat so values can cross the boundary unchanged).
 */
public data class QuatF(
    public val x: Float,
    public val y: Float,
    public val z: Float,
    public val w: Float,
) {
    public operator fun times(other: QuatF): QuatF =
        QuatF(
            w * other.x + x * other.w + y * other.z - z * other.y,
            w * other.y - x * other.z + y * other.w + z * other.x,
            w * other.z + x * other.y - y * other.x + z * other.w,
            w * other.w - x * other.x - y * other.y - z * other.z,
        )

    public operator fun plus(other: QuatF): QuatF = QuatF(x + other.x, y + other.y, z + other.z, w + other.w)

    public operator fun times(scale: Float): QuatF = QuatF(x * scale, y * scale, z * scale, w * scale)

    public fun dot(other: QuatF): Float = x * other.x + y * other.y + z * other.z + w * other.w

    public fun lengthSquared(): Float = dot(this)

    public fun length(): Float = sqrt(lengthSquared())

    public fun normalizedOrIdentity(): QuatF {
        val len = length()
        return if (len == 0f) IDENTITY else QuatF(x / len, y / len, z / len, w / len)
    }

    public fun conjugate(): QuatF = QuatF(-x, -y, -z, w)

    /** Inverse rotation; assumes unit length (normalizes defensively). */
    public fun inverse(): QuatF = normalizedOrIdentity().conjugate()

    public fun rotate(vector: Vec3f): Vec3f {
        val q = normalizedOrIdentity()
        val u = Vec3f(q.x, q.y, q.z)
        val uv = u.cross(vector)
        val uuv = u.cross(uv)
        return vector + uv * (2f * q.w) + uuv * 2f
    }

    /** Normalized lerp along the shortest arc; fine for small angles. */
    public fun nlerp(
        other: QuatF,
        t: Float,
    ): QuatF {
        val sign = if (dot(other) < 0f) -1f else 1f
        return QuatF(
            x + (other.x * sign - x) * t,
            y + (other.y * sign - y) * t,
            z + (other.z * sign - z) * t,
            w + (other.w * sign - w) * t,
        ).normalizedOrIdentity()
    }

    /** Spherical interpolation along the shortest arc, constant angular speed. */
    public fun slerp(
        other: QuatF,
        t: Float,
    ): QuatF {
        var dot = dot(other).coerceIn(-1f, 1f)
        var target = other
        if (dot < 0f) {
            dot = -dot
            target = other * -1f
        }
        if (dot > 0.9995f) return nlerp(target, t)
        val theta = kotlin.math.acos(dot)
        val sinTheta = sqrt(1f - dot * dot)
        val weightA = kotlin.math.sin((1f - t) * theta) / sinTheta
        val weightB = kotlin.math.sin(t * theta) / sinTheta
        return QuatF(
            x * weightA + target.x * weightB,
            y * weightA + target.y * weightB,
            z * weightA + target.z * weightB,
            w * weightA + target.w * weightB,
        )
    }

    public companion object {
        public val IDENTITY: QuatF = QuatF(0f, 0f, 0f, 1f)

        /** Rotation of [angleRadians] around [axis] (axis need not be unit). */
        public fun axisAngle(
            axis: Vec3f,
            angleRadians: Float,
        ): QuatF {
            val normalized = axis.normalizedOrZero()
            if (normalized == Vec3f.ZERO) return IDENTITY
            val half = angleRadians * 0.5f
            val s = kotlin.math.sin(half)
            return QuatF(normalized.x * s, normalized.y * s, normalized.z * s, kotlin.math.cos(half))
        }

        /** Shortest-arc rotation taking unit [from] to unit [to]. */
        public fun fromToRotation(
            from: Vec3f,
            to: Vec3f,
        ): QuatF {
            val f = from.normalizedOrZero()
            val t = to.normalizedOrZero()
            if (f == Vec3f.ZERO || t == Vec3f.ZERO) return IDENTITY
            val dot = f.dot(t)
            if (dot > 0.999999f) return IDENTITY
            if (dot < -0.999999f) {
                // Opposite vectors: pick any orthogonal axis deterministically.
                val axis =
                    if (abs(f.x) < 0.9f) {
                        Vec3f.UNIT_X.cross(f).normalizedOrZero()
                    } else {
                        Vec3f.UNIT_Y.cross(f).normalizedOrZero()
                    }
                return axisAngle(axis, PI.toFloat())
            }
            val cross = f.cross(t)
            return QuatF(cross.x, cross.y, cross.z, 1f + dot).normalizedOrIdentity()
        }
    }
}

/** 2D affine transform: rotation+scale basis plus translation. */
public data class Transform2f(
    public val basisX: Vec2f,
    public val basisY: Vec2f,
    public val origin: Vec2f,
) {
    public fun transformPoint(point: Vec2f): Vec2f = origin + basisX * point.x + basisY * point.y

    public fun transformDirection(direction: Vec2f): Vec2f = basisX * direction.x + basisY * direction.y

    public fun determinant(): Float = basisX.cross(basisY)

    /** Inverse transform, or null when the basis is singular. */
    public fun inverse(): Transform2f? {
        val det = determinant()
        if (det == 0f) return null
        val invDet = 1f / det
        val invX = Vec2f(basisY.y, -basisX.y) * invDet
        val invY = Vec2f(-basisY.x, basisX.x) * invDet
        val invOrigin = -(invX * origin.x + invY * origin.y)
        return Transform2f(invX, invY, invOrigin)
    }

    /** Composition: `this * other` applies [other] first, then this. */
    public operator fun times(other: Transform2f): Transform2f =
        Transform2f(
            transformDirection(other.basisX),
            transformDirection(other.basisY),
            transformPoint(other.origin),
        )

    public companion object {
        public val IDENTITY: Transform2f = Transform2f(Vec2f.UNIT_X, Vec2f.UNIT_Y, Vec2f.ZERO)

        public fun translation(offset: Vec2f): Transform2f = Transform2f(Vec2f.UNIT_X, Vec2f.UNIT_Y, offset)

        public fun rotation(angleRadians: Float): Transform2f {
            val c = kotlin.math.cos(angleRadians)
            val s = kotlin.math.sin(angleRadians)
            return Transform2f(Vec2f(c, s), Vec2f(-s, c), Vec2f.ZERO)
        }

        public fun scale(
            sx: Float,
            sy: Float,
        ): Transform2f = Transform2f(Vec2f(sx, 0f), Vec2f(0f, sy), Vec2f.ZERO)

        public fun compose(
            position: Vec2f,
            angleRadians: Float,
            scale: Vec2f,
        ): Transform2f {
            val rotated = rotation(angleRadians)
            return Transform2f(rotated.basisX * scale.x, rotated.basisY * scale.y, position)
        }
    }
}

/** Running mean/variance (Welford) plus min/max, in Double for stability. */
public class RunningStatsD {
    public var count: Long = 0L
        private set

    public var min: Double = Double.POSITIVE_INFINITY
        private set

    public var max: Double = Double.NEGATIVE_INFINITY
        private set

    private var meanAccumulator: Double = 0.0
    private var m2: Double = 0.0

    public fun add(value: Double) {
        count++
        if (value < min) min = value
        if (value > max) max = value
        val delta = value - meanAccumulator
        meanAccumulator += delta / count
        m2 += delta * (value - meanAccumulator)
    }

    public fun addAll(values: DoubleArray) {
        for (value in values) add(value)
    }

    public fun mean(): Double = if (count == 0L) 0.0 else meanAccumulator

    /** Population variance. */
    public fun variance(): Double = if (count == 0L) 0.0 else m2 / count

    /** Sample variance (Bessel-corrected); 0 below two samples. */
    public fun sampleVariance(): Double = if (count < 2) 0.0 else m2 / (count - 1)

    public fun stdDev(): Double = sqrt(variance())

    public fun reset() {
        count = 0L
        min = Double.POSITIVE_INFINITY
        max = Double.NEGATIVE_INFINITY
        meanAccumulator = 0.0
        m2 = 0.0
    }
}

/**
 * Fixed-bucket histogram over [min, max] with under/overflow counters and
 * approximate percentiles from bucket midpoints. Deterministic and cheap
 * enough to record per-frame timings in common code.
 */
public class Histogram(
    public val min: Double,
    public val max: Double,
    public val bucketCount: Int,
) {
    init {
        require(min < max) { "min must be < max" }
        require(bucketCount > 0) { "bucketCount must be > 0" }
    }

    private val buckets: LongArray = LongArray(bucketCount)

    public var underflow: Long = 0L
        private set

    public var overflow: Long = 0L
        private set

    public var total: Long = 0L
        private set

    public fun record(value: Double) {
        total++
        when {
            value < min -> underflow++
            value >= max -> overflow++
            else -> {
                val index = ((value - min) / (max - min) * bucketCount).toInt()
                buckets[min(index, bucketCount - 1)]++
            }
        }
    }

    public fun bucket(index: Int): Long = buckets[index]

    public fun bucketLow(index: Int): Double = min + (max - min) * index / bucketCount

    public fun bucketHigh(index: Int): Double = min + (max - min) * (index + 1) / bucketCount

    /**
     * Approximate percentile in [0, 1]: walks cumulative counts and returns
     * the midpoint of the bucket where the rank lands. Underflow ranks return
     * [min], overflow ranks return [max].
     */
    public fun percentile(p: Double): Double {
        require(p in 0.0..1.0) { "p must be in [0,1]" }
        if (total == 0L) return min
        val rank = p * (total - 1)
        var cumulative = underflow.toDouble()
        if (rank < cumulative) return min
        for (i in 0 until bucketCount) {
            cumulative += buckets[i]
            if (rank < cumulative) return (bucketLow(i) + bucketHigh(i)) * 0.5
        }
        return max
    }

    public fun reset() {
        buckets.fill(0L)
        underflow = 0L
        overflow = 0L
        total = 0L
    }
}

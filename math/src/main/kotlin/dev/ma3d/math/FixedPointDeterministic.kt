package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.roundToLong
import kotlin.math.sqrt

// Deterministic arithmetic for lockstep simulation, replays and replication.
//
// Float math is deterministic on one machine but not guaranteed bit-identical
// across CPUs, compilers and FMA contraction. The types here trade range for
// exactness: every operation is integer arithmetic with defined overflow
// behaviour, so a simulation built on them produces the same bits everywhere.
// That is the foundation the net module's rollback and replay verification
// stand on, and the quantizers below are what replication puts on the wire.

/**
 * Q16.16 fixed-point number backed by an [Int]: range about +/-32768 with a
 * resolution of 1/65536. Multiplication and division widen to [Long] before
 * shifting, so results are exact until the final truncation toward negative
 * infinity (arithmetic shift), which is part of the contract.
 */
public data class Fixed32(
    public val raw: Int,
) : Comparable<Fixed32> {
    public operator fun plus(other: Fixed32): Fixed32 = Fixed32(raw + other.raw)

    public operator fun minus(other: Fixed32): Fixed32 = Fixed32(raw - other.raw)

    public operator fun unaryMinus(): Fixed32 = Fixed32(-raw)

    public operator fun times(other: Fixed32): Fixed32 = Fixed32(((raw.toLong() * other.raw.toLong()) shr FRACTION_BITS).toInt())

    public operator fun times(scale: Int): Fixed32 = Fixed32(raw * scale)

    public operator fun div(other: Fixed32): Fixed32 {
        require(other.raw != 0) { "Fixed32 division by zero" }
        return Fixed32(((raw.toLong() shl FRACTION_BITS) / other.raw.toLong()).toInt())
    }

    public operator fun div(scale: Int): Fixed32 {
        require(scale != 0) { "Fixed32 division by zero" }
        return Fixed32(raw / scale)
    }

    public override fun compareTo(other: Fixed32): Int = raw.compareTo(other.raw)

    public fun abs(): Fixed32 = if (raw < 0) Fixed32(-raw) else this

    /** Whole part, truncated toward zero (unlike the arithmetic-shift floor). */
    public fun toIntTrunc(): Int = raw / ONE_RAW

    /** Whole part rounded toward negative infinity. */
    public fun floorToInt(): Int = raw shr FRACTION_BITS

    public fun ceilToInt(): Int = -((-raw) shr FRACTION_BITS)

    /** Fractional part in [0, 1), always non-negative. */
    public fun fraction(): Fixed32 = Fixed32(raw and FRACTION_MASK)

    public fun toFloat(): Float = raw.toFloat() / ONE_RAW.toFloat()

    public fun toDouble(): Double = raw.toDouble() / ONE_RAW.toDouble()

    public fun coerceIn(
        min: Fixed32,
        max: Fixed32,
    ): Fixed32 = Fixed32(raw.coerceIn(min.raw, max.raw))

    public fun sign(): Int = raw.compareTo(0)

    /** Deterministic square root via integer Newton iteration; exact floor. */
    public fun sqrt(): Fixed32 {
        require(raw >= 0) { "Fixed32 sqrt of negative value" }
        if (raw == 0) return ZERO
        val scaled = raw.toLong() shl FRACTION_BITS
        var guess = sqrt(scaled.toDouble()).toLong().coerceAtLeast(1L)
        while (true) {
            val next = (guess + scaled / guess) / 2L
            if (next >= guess) break
            guess = next
        }
        while (guess * guess > scaled) guess--
        while ((guess + 1L) * (guess + 1L) <= scaled) guess++
        return Fixed32(guess.toInt())
    }

    override fun toString(): String = toDouble().toString()

    public companion object {
        public const val FRACTION_BITS: Int = 16
        public const val ONE_RAW: Int = 1 shl FRACTION_BITS
        private const val FRACTION_MASK: Int = ONE_RAW - 1

        public val ZERO: Fixed32 = Fixed32(0)
        public val ONE: Fixed32 = Fixed32(ONE_RAW)
        public val HALF: Fixed32 = Fixed32(ONE_RAW / 2)
        public val MAX: Fixed32 = Fixed32(Int.MAX_VALUE)
        public val MIN: Fixed32 = Fixed32(Int.MIN_VALUE)

        /** Exact for integers in range. */
        public fun ofInt(value: Int): Fixed32 = Fixed32(value shl FRACTION_BITS)

        /** Rounds to nearest, ties away from zero; saturates outside the range. */
        public fun ofDouble(value: Double): Fixed32 {
            require(value.isFinite()) { "Fixed32 from non-finite double" }
            val scaled = (value * ONE_RAW.toDouble()).roundToLong()
            return Fixed32(scaled.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())
        }

        public fun ofFloat(value: Float): Fixed32 = ofDouble(value.toDouble())

        /** value = numerator / denominator, computed in 64 bits. */
        public fun ofRatio(
            numerator: Int,
            denominator: Int,
        ): Fixed32 {
            require(denominator != 0) { "Fixed32 ratio with zero denominator" }
            return Fixed32(((numerator.toLong() shl FRACTION_BITS) / denominator.toLong()).toInt())
        }
    }
}

/** Linear interpolation in fixed point; [t] is clamped to [0, 1]. */
public fun Fixed32.lerp(
    other: Fixed32,
    t: Fixed32,
): Fixed32 {
    val clamped = t.coerceIn(Fixed32.ZERO, Fixed32.ONE)
    return this + (other - this) * clamped
}

public fun minFixed(
    a: Fixed32,
    b: Fixed32,
): Fixed32 = if (a <= b) a else b

public fun maxFixed(
    a: Fixed32,
    b: Fixed32,
): Fixed32 = if (a >= b) a else b

/**
 * Deterministic trigonometry in fixed point.
 *
 * Sine uses a 1024-entry table built once from [kotlin.math.sin] at class
 * load on the *build* machine values baked through [Fixed32.ofDouble]
 * rounding; every later lookup is integer interpolation, so all peers agree
 * bit-for-bit regardless of their libm. Angles are in radians as [Fixed32].
 */
public object FixedTrig {
    public val PI: Fixed32 = Fixed32.ofDouble(kotlin.math.PI)
    public val TWO_PI: Fixed32 = Fixed32.ofDouble(2.0 * kotlin.math.PI)
    public val HALF_PI: Fixed32 = Fixed32.ofDouble(kotlin.math.PI / 2.0)

    private const val TABLE_SIZE: Int = 1024
    private const val TABLE_MASK: Int = TABLE_SIZE - 1

    private val sineTable: IntArray =
        IntArray(TABLE_SIZE + 1) { index ->
            val angle = 2.0 * kotlin.math.PI * index / TABLE_SIZE
            Fixed32.ofDouble(kotlin.math.sin(angle)).raw
        }

    /** Wraps [angle] into [-PI, PI) using integer arithmetic only. */
    public fun wrapAngle(angle: Fixed32): Fixed32 {
        var raw = angle.raw.toLong()
        val twoPi = TWO_PI.raw.toLong()
        raw %= twoPi
        if (raw >= PI.raw) raw -= twoPi
        if (raw < -PI.raw) raw += twoPi
        return Fixed32(raw.toInt())
    }

    public fun sin(angle: Fixed32): Fixed32 {
        val wrapped = wrapAngle(angle)
        // Map [-PI, PI) onto table position [0, TABLE_SIZE).
        val shifted = (wrapped.raw.toLong() + PI.raw.toLong()) * TABLE_SIZE
        val span = 2L * PI.raw.toLong()
        val position = shifted / span
        val remainder = shifted % span
        val index = (position.toInt() + TABLE_SIZE / 2) and TABLE_MASK
        val next = (index + 1) and TABLE_MASK
        val a = sineTable[index].toLong()
        val b = sineTable[next].toLong()
        val interpolated = a + (b - a) * remainder / span
        return Fixed32(interpolated.toInt())
    }

    public fun cos(angle: Fixed32): Fixed32 = sin(angle + HALF_PI)

    public fun tan(angle: Fixed32): Fixed32 {
        val cosine = cos(angle)
        require(cosine.raw != 0) { "FixedTrig tan undefined at PI/2" }
        return sin(angle) / cosine
    }

    /**
     * Two-argument arctangent via CORDIC iterations in fixed point.
     * Accurate to about 2^-14 radians; fully deterministic.
     */
    public fun atan2(
        y: Fixed32,
        x: Fixed32,
    ): Fixed32 {
        if (x.raw == 0 && y.raw == 0) return Fixed32.ZERO
        var vx = x.raw.toLong()
        var vy = y.raw.toLong()
        var angle = 0L
        if (vx < 0L) {
            angle = if (vy >= 0L) PI.raw.toLong() else -PI.raw.toLong()
            vx = -vx
            vy = -vy
        }
        for (i in 0 until CORDIC_STEPS) {
            val stepAngle = cordicAngles[i]
            val shiftedX = vx shr i
            val shiftedY = vy shr i
            if (vy > 0L) {
                vx += shiftedY
                vy -= shiftedX
                angle += stepAngle
            } else {
                vx -= shiftedY
                vy += shiftedX
                angle -= stepAngle
            }
        }
        return Fixed32(angle.toInt())
    }

    public fun asin(value: Fixed32): Fixed32 {
        val clamped = value.coerceIn(Fixed32(-Fixed32.ONE_RAW), Fixed32.ONE)
        val rest = (Fixed32.ONE - clamped * clamped).sqrt()
        return atan2(clamped, rest)
    }

    public fun acos(value: Fixed32): Fixed32 = HALF_PI - asin(value)

    private const val CORDIC_STEPS: Int = 20

    private val cordicAngles: LongArray =
        LongArray(CORDIC_STEPS) { i ->
            Fixed32.ofDouble(kotlin.math.atan(1.0 / (1L shl i).toDouble())).raw.toLong()
        }
}

/** Fixed-point 2D vector for deterministic 2D simulation (first-class 2D). */
public data class FixedVec2(
    public val x: Fixed32,
    public val y: Fixed32,
) {
    public operator fun plus(other: FixedVec2): FixedVec2 = FixedVec2(x + other.x, y + other.y)

    public operator fun minus(other: FixedVec2): FixedVec2 = FixedVec2(x - other.x, y - other.y)

    public operator fun times(scale: Fixed32): FixedVec2 = FixedVec2(x * scale, y * scale)

    public operator fun unaryMinus(): FixedVec2 = FixedVec2(-x, -y)

    public fun dot(other: FixedVec2): Fixed32 = x * other.x + y * other.y

    public fun cross(other: FixedVec2): Fixed32 = x * other.y - y * other.x

    public fun lengthSquared(): Fixed32 = dot(this)

    public fun length(): Fixed32 = lengthSquared().sqrt()

    public fun normalizedOrZero(): FixedVec2 {
        val len = length()
        if (len.raw == 0) return ZERO
        return FixedVec2(x / len, y / len)
    }

    public fun distanceTo(other: FixedVec2): Fixed32 = (this - other).length()

    public fun lerp(
        other: FixedVec2,
        t: Fixed32,
    ): FixedVec2 = FixedVec2(x.lerp(other.x, t), y.lerp(other.y, t))

    /** Rotates by [angle] radians using [FixedTrig]. */
    public fun rotated(angle: Fixed32): FixedVec2 {
        val c = FixedTrig.cos(angle)
        val s = FixedTrig.sin(angle)
        return FixedVec2(x * c - y * s, x * s + y * c)
    }

    public fun toVec2(): Vec2 = Vec2(x.toFloat(), y.toFloat())

    public companion object {
        public val ZERO: FixedVec2 = FixedVec2(Fixed32.ZERO, Fixed32.ZERO)

        public fun of(
            x: Double,
            y: Double,
        ): FixedVec2 = FixedVec2(Fixed32.ofDouble(x), Fixed32.ofDouble(y))

        public fun fromVec2(value: Vec2): FixedVec2 = of(value.x.toDouble(), value.y.toDouble())
    }
}

/** Fixed-point 3D vector for deterministic 3D simulation and replays. */
public data class FixedVec3(
    public val x: Fixed32,
    public val y: Fixed32,
    public val z: Fixed32,
) {
    public operator fun plus(other: FixedVec3): FixedVec3 = FixedVec3(x + other.x, y + other.y, z + other.z)

    public operator fun minus(other: FixedVec3): FixedVec3 = FixedVec3(x - other.x, y - other.y, z - other.z)

    public operator fun times(scale: Fixed32): FixedVec3 = FixedVec3(x * scale, y * scale, z * scale)

    public operator fun unaryMinus(): FixedVec3 = FixedVec3(-x, -y, -z)

    public fun dot(other: FixedVec3): Fixed32 = x * other.x + y * other.y + z * other.z

    public fun cross(other: FixedVec3): FixedVec3 =
        FixedVec3(
            y * other.z - z * other.y,
            z * other.x - x * other.z,
            x * other.y - y * other.x,
        )

    public fun lengthSquared(): Fixed32 = dot(this)

    public fun length(): Fixed32 = lengthSquared().sqrt()

    public fun normalizedOrZero(): FixedVec3 {
        val len = length()
        if (len.raw == 0) return ZERO
        return FixedVec3(x / len, y / len, z / len)
    }

    public fun distanceTo(other: FixedVec3): Fixed32 = (this - other).length()

    public fun lerp(
        other: FixedVec3,
        t: Fixed32,
    ): FixedVec3 = FixedVec3(x.lerp(other.x, t), y.lerp(other.y, t), z.lerp(other.z, t))

    /** Component-wise clamp into an axis-aligned box (world bounds). */
    public fun coerceIn(
        min: FixedVec3,
        max: FixedVec3,
    ): FixedVec3 =
        FixedVec3(
            x.coerceIn(min.x, max.x),
            y.coerceIn(min.y, max.y),
            z.coerceIn(min.z, max.z),
        )

    public fun toVec3(): Vec3 = Vec3(x.toFloat(), y.toFloat(), z.toFloat())

    public companion object {
        public val ZERO: FixedVec3 = FixedVec3(Fixed32.ZERO, Fixed32.ZERO, Fixed32.ZERO)

        public fun of(
            x: Double,
            y: Double,
            z: Double,
        ): FixedVec3 = FixedVec3(Fixed32.ofDouble(x), Fixed32.ofDouble(y), Fixed32.ofDouble(z))

        public fun fromVec3(value: Vec3): FixedVec3 = of(value.x.toDouble(), value.y.toDouble(), value.z.toDouble())
    }
}

/**
 * Uniform quantizer over [min, max] with [bits] of precision: the wire format
 * for replicated positions, angles and health-like values. Encoding clamps,
 * decoding is exact at the grid points, and [maxError] is the worst-case
 * round-trip error a game can budget against.
 */
public class Quantizer(
    public val min: Double,
    public val max: Double,
    public val bits: Int,
) {
    init {
        require(max > min) { "Quantizer max must exceed min" }
        require(bits in 1..31) { "Quantizer bits must be in 1..31, got $bits" }
    }

    public val levels: Long = (1L shl bits) - 1L

    public val step: Double = (max - min) / levels.toDouble()

    public val maxError: Double = step / 2.0

    public fun encode(value: Double): Long {
        val normalized = ((value - min) / (max - min)).coerceIn(0.0, 1.0)
        return (normalized * levels.toDouble()).roundToLong().coerceIn(0L, levels)
    }

    public fun decode(code: Long): Double {
        require(code in 0L..levels) { "quantized code $code out of range 0..$levels" }
        return min + code.toDouble() * step
    }

    public fun encodeFloat(value: Float): Long = encode(value.toDouble())

    public fun decodeFloat(code: Long): Float = decode(code).toFloat()

    /** Delta code against a baseline value: small when the value barely moved. */
    public fun encodeDelta(
        value: Double,
        baseline: Double,
    ): Long = encode(value) - encode(baseline)

    public fun decodeDelta(
        delta: Long,
        baseline: Double,
    ): Double = decode((encode(baseline) + delta).coerceIn(0L, levels))

    public companion object {
        /** Position axis quantizer for a world bound, e.g. +/-512 m at 16 bits. */
        public fun positionAxis(
            bound: Double,
            bits: Int = 16,
        ): Quantizer = Quantizer(-bound, bound, bits)

        /** Angle quantizer over [-PI, PI]; the wrap point decodes to -PI. */
        public fun angle(bits: Int = 12): Quantizer = Quantizer(-kotlin.math.PI, kotlin.math.PI, bits)

        /** Normalized [0, 1] quantizer (health fraction, blend weights). */
        public fun unit(bits: Int = 8): Quantizer = Quantizer(0.0, 1.0, bits)
    }
}

/**
 * Smallest-three quaternion compression: drop the largest component (it is
 * recoverable from unit length), store its index in 2 bits and the other
 * three components quantized over [-1/sqrt(2), 1/sqrt(2)]. At 10 bits per
 * component a rotation costs 32 bits with error well under a tenth of a
 * degree, which is what snapshot replication sends per entity.
 */
public object SmallestThree {
    private const val COMPONENT_BOUND: Double = 0.7071067811865476

    public data class Packed(
        public val largestIndex: Int,
        public val a: Long,
        public val b: Long,
        public val c: Long,
        public val bitsPerComponent: Int,
    ) {
        /** Packs into one Long: 2 bits index + 3 * bitsPerComponent. */
        public fun toLong(): Long {
            var result = largestIndex.toLong()
            result = (result shl bitsPerComponent) or a
            result = (result shl bitsPerComponent) or b
            result = (result shl bitsPerComponent) or c
            return result
        }

        public companion object {
            public fun fromLong(
                value: Long,
                bitsPerComponent: Int,
            ): Packed {
                val mask = (1L shl bitsPerComponent) - 1L
                var rest = value
                val c = rest and mask
                rest = rest ushr bitsPerComponent
                val b = rest and mask
                rest = rest ushr bitsPerComponent
                val a = rest and mask
                val index = (rest ushr bitsPerComponent).toInt() and 0x3
                return Packed(index, a, b, c, bitsPerComponent)
            }
        }
    }

    public fun pack(
        quat: Quat,
        bitsPerComponent: Int = 10,
    ): Packed {
        require(bitsPerComponent in 4..20) { "bitsPerComponent must be in 4..20" }
        val q = quat.normalized()
        val components = doubleArrayOf(q.x.toDouble(), q.y.toDouble(), q.z.toDouble(), q.w.toDouble())
        var largest = 0
        for (i in 1..3) {
            if (abs(components[i]) > abs(components[largest])) largest = i
        }
        // Force the dropped component positive so its sign is recoverable.
        val sign = if (components[largest] < 0.0) -1.0 else 1.0
        val quantizer = Quantizer(-COMPONENT_BOUND, COMPONENT_BOUND, bitsPerComponent)
        val kept = mutableListOf<Long>()
        for (i in 0..3) {
            if (i != largest) kept.add(quantizer.encode(components[i] * sign))
        }
        return Packed(largest, kept[0], kept[1], kept[2], bitsPerComponent)
    }

    public fun unpack(packed: Packed): Quat {
        val quantizer = Quantizer(-COMPONENT_BOUND, COMPONENT_BOUND, packed.bitsPerComponent)
        val kept = listOf(packed.a, packed.b, packed.c).map { quantizer.decode(it) }
        val sumSquares = kept.sumOf { it * it }
        val largestValue = sqrt((1.0 - sumSquares).coerceAtLeast(0.0))
        val components = DoubleArray(4)
        var keptIndex = 0
        for (i in 0..3) {
            components[i] =
                if (i == packed.largestIndex) {
                    largestValue
                } else {
                    kept[keptIndex++]
                }
        }
        return Quat(
            components[0].toFloat(),
            components[1].toFloat(),
            components[2].toFloat(),
            components[3].toFloat(),
        ).normalized()
    }

    /** Angular error in degrees between a quaternion and its round trip. */
    public fun roundTripErrorDegrees(
        quat: Quat,
        bitsPerComponent: Int = 10,
    ): Double {
        val restored = unpack(pack(quat, bitsPerComponent))
        val dot = abs(quat.normalized().dot(restored).toDouble()).coerceIn(0.0, 1.0)
        return 2.0 * kotlin.math.acos(dot) * 180.0 / kotlin.math.PI
    }
}

/** Zigzag + varint encoding: small signed deltas cost one byte on the wire. */
public object VarintCodec {
    public fun zigzagEncode(value: Long): Long = (value shl 1) xor (value shr 63)

    public fun zigzagDecode(value: Long): Long = (value ushr 1) xor -(value and 1L)

    public fun encodeUnsigned(value: Long): ByteArray {
        require(value >= 0L) { "unsigned varint cannot encode $value" }
        val out = mutableListOf<Byte>()
        var rest = value
        while (true) {
            val low = (rest and 0x7FL).toInt()
            rest = rest ushr 7
            if (rest == 0L) {
                out.add(low.toByte())
                break
            }
            out.add((low or 0x80).toByte())
        }
        return ByteArray(out.size) { out[it] }
    }

    public fun encodeSigned(value: Long): ByteArray = encodeUnsigned(zigzagEncode(value))

    /** Decodes at [offset]; returns the value and the offset just past it. */
    public fun decodeUnsigned(
        bytes: ByteArray,
        offset: Int = 0,
    ): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var position = offset
        while (true) {
            require(position < bytes.size) { "truncated varint at $offset" }
            val byte = bytes[position++].toInt() and 0xFF
            result = result or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) break
            shift += 7
            require(shift < 70) { "varint too long at $offset" }
        }
        return result to position
    }

    public fun decodeSigned(
        bytes: ByteArray,
        offset: Int = 0,
    ): Pair<Long, Int> {
        val (unsigned, next) = decodeUnsigned(bytes, offset)
        return zigzagDecode(unsigned) to next
    }

    public fun encodedSizeUnsigned(value: Long): Int {
        require(value >= 0L) { "unsigned varint cannot encode $value" }
        var size = 1
        var rest = value ushr 7
        while (rest != 0L) {
            size++
            rest = rest ushr 7
        }
        return size
    }

    public fun encodedSizeSigned(value: Long): Int = encodedSizeUnsigned(zigzagEncode(value))
}

/**
 * Hermite interpolation between replicated states with velocities: smoother
 * than linear snapshot interpolation and exact at both endpoints, which is
 * what remote-entity rendering uses between two authoritative snapshots.
 */
public object HermiteInterpolation {
    public fun interpolate(
        p0: Vec3,
        v0: Vec3,
        p1: Vec3,
        v1: Vec3,
        t: Float,
    ): Vec3 {
        val clamped = t.coerceIn(0f, 1f)
        val t2 = clamped * clamped
        val t3 = t2 * clamped
        val h00 = 2f * t3 - 3f * t2 + 1f
        val h10 = t3 - 2f * t2 + clamped
        val h01 = -2f * t3 + 3f * t2
        val h11 = t3 - t2
        return p0 * h00 + v0 * h10 + p1 * h01 + v1 * h11
    }

    public fun derivative(
        p0: Vec3,
        v0: Vec3,
        p1: Vec3,
        v1: Vec3,
        t: Float,
    ): Vec3 {
        val clamped = t.coerceIn(0f, 1f)
        val t2 = clamped * clamped
        val dh00 = 6f * t2 - 6f * clamped
        val dh10 = 3f * t2 - 4f * clamped + 1f
        val dh01 = -6f * t2 + 6f * clamped
        val dh11 = 3f * t2 - 2f * clamped
        return p0 * dh00 + v0 * dh10 + p1 * dh01 + v1 * dh11
    }

    /** Scalar variant for health bars, blend weights and camera rails. */
    public fun interpolateScalar(
        p0: Double,
        v0: Double,
        p1: Double,
        v1: Double,
        t: Double,
    ): Double {
        val clamped = t.coerceIn(0.0, 1.0)
        val t2 = clamped * clamped
        val t3 = t2 * clamped
        return (2.0 * t3 - 3.0 * t2 + 1.0) * p0 +
            (t3 - 2.0 * t2 + clamped) * v0 +
            (-2.0 * t3 + 3.0 * t2) * p1 +
            (t3 - t2) * v1
    }
}

/**
 * Exponential smoothing with a frame-rate independent half-life: the same
 * [halfLifeSeconds] feels identical at 30, 60 and 144 Hz, unlike a fixed
 * lerp factor. Used for camera follow, adaptive-music intensity and
 * bandwidth estimates.
 */
public object HalfLifeSmoothing {
    public fun factor(
        deltaSeconds: Double,
        halfLifeSeconds: Double,
    ): Double {
        require(halfLifeSeconds > 0.0) { "halfLifeSeconds must be positive" }
        require(deltaSeconds >= 0.0) { "deltaSeconds must not be negative" }
        return 1.0 - kotlin.math.exp(-kotlin.math.ln(2.0) * deltaSeconds / halfLifeSeconds)
    }

    public fun smooth(
        current: Double,
        target: Double,
        deltaSeconds: Double,
        halfLifeSeconds: Double,
    ): Double = current + (target - current) * factor(deltaSeconds, halfLifeSeconds)

    public fun smoothVec3(
        current: Vec3,
        target: Vec3,
        deltaSeconds: Double,
        halfLifeSeconds: Double,
    ): Vec3 {
        val f = factor(deltaSeconds, halfLifeSeconds).toFloat()
        return current.lerp(target, f)
    }

    /** Critically damped spring step (no overshoot), stable for large dt. */
    public fun criticallyDamped(
        current: Double,
        velocity: Double,
        target: Double,
        deltaSeconds: Double,
        omega: Double,
    ): Pair<Double, Double> {
        require(omega > 0.0) { "omega must be positive" }
        require(deltaSeconds >= 0.0) { "deltaSeconds must not be negative" }
        val decay = kotlin.math.exp(-omega * deltaSeconds)
        val offset = current - target
        val combined = velocity + omega * offset
        val nextOffset = (offset + combined * deltaSeconds) * decay
        val nextVelocity = (velocity - omega * combined * deltaSeconds) * decay
        return (target + nextOffset) to nextVelocity
    }
}

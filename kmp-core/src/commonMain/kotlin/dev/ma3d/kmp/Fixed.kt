package dev.ma3d.kmp

import kotlin.math.abs

/**
 * Deterministic Q16.16 fixed-point number: 16 integer bits, 16 fraction bits.
 *
 * Floating point is not bit-reproducible across every platform and compiler
 * the engine targets, so lockstep simulation, replay and state hashing use
 * this type instead. Every operation is integer arithmetic, therefore exact
 * and identical on JVM, Android, Native and Wasm. Range is about
 * [-32768, 32767.99998] with a resolution of 1/65536.
 *
 * A plain data class (not a value class) because common value classes
 * still need per-target inline annotations; equality is by raw value.
 *
 * Plain operators wrap on overflow (documented, cheap, and what a simulation
 * that stays in range wants); the `saturating*` variants clamp instead.
 */
public data class Fixed(
    public val raw: Int,
) : Comparable<Fixed> {
    public operator fun plus(other: Fixed): Fixed = Fixed(raw + other.raw)

    public operator fun minus(other: Fixed): Fixed = Fixed(raw - other.raw)

    public operator fun unaryMinus(): Fixed = Fixed(-raw)

    /** Exact product truncated toward negative infinity (arithmetic shift). */
    public operator fun times(other: Fixed): Fixed = Fixed(((raw.toLong() * other.raw) shr FRACTION_BITS).toInt())

    public operator fun times(scale: Int): Fixed = Fixed(raw * scale)

    public operator fun div(other: Fixed): Fixed {
        require(other.raw != 0) { "Fixed division by zero" }
        return Fixed(((raw.toLong() shl FRACTION_BITS) / other.raw).toInt())
    }

    public operator fun div(scale: Int): Fixed {
        require(scale != 0) { "Fixed division by zero" }
        return Fixed(raw / scale)
    }

    public operator fun rem(other: Fixed): Fixed {
        require(other.raw != 0) { "Fixed remainder by zero" }
        return Fixed(raw % other.raw)
    }

    override fun compareTo(other: Fixed): Int = raw.compareTo(other.raw)

    public fun saturatingPlus(other: Fixed): Fixed {
        val sum = raw.toLong() + other.raw
        return Fixed(sum.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())
    }

    public fun saturatingMinus(other: Fixed): Fixed {
        val diff = raw.toLong() - other.raw
        return Fixed(diff.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())
    }

    public fun saturatingTimes(other: Fixed): Fixed {
        val product = (raw.toLong() * other.raw) shr FRACTION_BITS
        return Fixed(product.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())
    }

    public fun absValue(): Fixed = if (raw == Int.MIN_VALUE) MAX_VALUE else Fixed(abs(raw))

    public fun sign(): Int = raw.compareTo(0)

    public fun floor(): Fixed = Fixed(raw and FRACTION_MASK.inv())

    public fun ceil(): Fixed = if (raw and FRACTION_MASK == 0) this else floor() + ONE

    /** Truncation toward zero, unlike [floor] for negative values. */
    public fun trunc(): Fixed = if (raw >= 0) floor() else -(-this).floor()

    public fun round(): Fixed = floor() + if (fractionPart() >= HALF) ONE else ZERO

    public fun fractionPart(): Fixed = Fixed(raw and FRACTION_MASK)

    public fun toIntTrunc(): Int = raw shr FRACTION_BITS

    public fun toFloat(): Float = raw / SCALE.toFloat()

    public fun toDouble(): Double = raw / SCALE.toDouble()

    /** Square root via integer Newton iteration; exact floor of the true root. */
    public fun sqrt(): Fixed {
        require(raw >= 0) { "Fixed sqrt of negative value" }
        if (raw == 0) return ZERO
        val target = raw.toLong() shl FRACTION_BITS
        var guess = 1L shl ((64 - target.countLeadingZeroBits() + 1) / 2)
        while (true) {
            val next = (guess + target / guess) / 2
            if (next >= guess) break
            guess = next
        }
        while (guess * guess > target) guess--
        while ((guess + 1) * (guess + 1) <= target) guess++
        return Fixed(guess.toInt())
    }

    public fun reciprocal(): Fixed = ONE / this

    public fun lerp(
        other: Fixed,
        t: Fixed,
    ): Fixed = this + (other - this) * t

    public fun clamp(
        min: Fixed,
        max: Fixed,
    ): Fixed {
        require(min <= max) { "clamp min must be <= max" }
        return when {
            this < min -> min
            this > max -> max
            else -> this
        }
    }

    public fun min(other: Fixed): Fixed = if (this <= other) this else other

    public fun max(other: Fixed): Fixed = if (this >= other) this else other

    override fun toString(): String {
        val signText = if (raw < 0) "-" else ""
        val magnitude = if (raw == Int.MIN_VALUE) Int.MAX_VALUE else abs(raw)
        val whole = magnitude shr FRACTION_BITS
        var fraction = magnitude and FRACTION_MASK
        val digits = StringBuilder()
        repeat(5) {
            fraction *= 10
            digits.append('0' + (fraction shr FRACTION_BITS))
            fraction = fraction and FRACTION_MASK
        }
        return "$signText$whole.$digits"
    }

    public companion object {
        public const val FRACTION_BITS: Int = 16
        public const val SCALE: Int = 1 shl FRACTION_BITS
        private const val FRACTION_MASK: Int = SCALE - 1

        public val ZERO: Fixed = Fixed(0)
        public val ONE: Fixed = Fixed(SCALE)
        public val HALF: Fixed = Fixed(SCALE / 2)
        public val MIN_VALUE: Fixed = Fixed(Int.MIN_VALUE)
        public val MAX_VALUE: Fixed = Fixed(Int.MAX_VALUE)

        /** Smallest positive step, 1/65536. */
        public val EPSILON: Fixed = Fixed(1)

        public val PI: Fixed = Fixed(205887)
        public val TAU: Fixed = Fixed(411775)
        public val HALF_PI: Fixed = Fixed(102944)

        public fun fromInt(value: Int): Fixed = Fixed(value shl FRACTION_BITS)

        public fun fromRaw(raw: Int): Fixed = Fixed(raw)

        /** Ratio of two integers, computed exactly before truncation. */
        public fun fromRatio(
            numerator: Int,
            denominator: Int,
        ): Fixed {
            require(denominator != 0) { "Fixed ratio with zero denominator" }
            return Fixed(((numerator.toLong() shl FRACTION_BITS) / denominator).toInt())
        }

        /** Conversion for authoring/tooling only; simulation state stays fixed. */
        public fun fromFloat(value: Float): Fixed {
            require(value.isFinite()) { "Fixed from non-finite float" }
            return Fixed((value * SCALE).toInt())
        }

        public fun fromDouble(value: Double): Fixed {
            require(value.isFinite()) { "Fixed from non-finite double" }
            return Fixed((value * SCALE).toInt())
        }
    }
}

/**
 * Deterministic trigonometry and transcendentals on [Fixed].
 *
 * Implementations are integer polynomial/CORDIC approximations, so results do
 * not depend on the host libm. Accuracy is within a few raw units (about
 * 1e-4) over the documented domains, which is plenty for gameplay angles.
 */
public object FixedMath {
    // atan(2^-i) in Q16.16 radians, i = 0..15, for CORDIC vectoring mode.
    private val CORDIC_ATAN: IntArray =
        intArrayOf(
            51472,
            30386,
            16055,
            8150,
            4091,
            2047,
            1024,
            512,
            256,
            128,
            64,
            32,
            16,
            8,
            4,
            2,
        )

    /** Reduces an angle to [-PI, PI] using exact integer remainder. */
    public fun wrapAngle(angle: Fixed): Fixed {
        var raw = angle.raw % Fixed.TAU.raw
        if (raw > Fixed.PI.raw) raw -= Fixed.TAU.raw
        if (raw < -Fixed.PI.raw) raw += Fixed.TAU.raw
        return Fixed(raw)
    }

    public fun sin(angle: Fixed): Fixed {
        val x = wrapAngle(angle)
        // Fold into [-PI/2, PI/2] where the Taylor series converges fast.
        val folded =
            when {
                x > Fixed.HALF_PI -> Fixed.PI - x
                x < -Fixed.HALF_PI -> -Fixed.PI - x
                else -> x
            }
        val x2 = folded * folded
        var term = folded
        var sum = folded
        var n = 1
        while (n <= 5) {
            term = -(term * x2) / ((2 * n) * (2 * n + 1))
            sum += term
            n++
        }
        return sum
    }

    public fun cos(angle: Fixed): Fixed = sin(angle + Fixed.HALF_PI)

    public fun tan(angle: Fixed): Fixed {
        val c = cos(angle)
        require(c.raw != 0) { "Fixed tan undefined at odd multiple of PI/2" }
        return sin(angle) / c
    }

    /** Two-argument arctangent via CORDIC vectoring; result in [-PI, PI]. */
    public fun atan2(
        y: Fixed,
        x: Fixed,
    ): Fixed {
        if (x.raw == 0 && y.raw == 0) return Fixed.ZERO
        var vx = x.raw.toLong() shl 8
        var vy = y.raw.toLong() shl 8
        var angle = 0L
        if (vx < 0) {
            angle = if (vy >= 0) Fixed.PI.raw.toLong() else -Fixed.PI.raw.toLong()
            vx = -vx
            vy = -vy
        }
        for (i in CORDIC_ATAN.indices) {
            val shiftX = vx shr i
            val shiftY = vy shr i
            if (vy > 0) {
                vx += shiftY
                vy -= shiftX
                angle += CORDIC_ATAN[i]
            } else {
                vx -= shiftY
                vy += shiftX
                angle -= CORDIC_ATAN[i]
            }
        }
        return Fixed(angle.toInt())
    }

    public fun asin(value: Fixed): Fixed {
        val clamped = value.clamp(-Fixed.ONE, Fixed.ONE)
        val rest = (Fixed.ONE - clamped * clamped).sqrt()
        return atan2(clamped, rest)
    }

    public fun acos(value: Fixed): Fixed = Fixed.HALF_PI - asin(value)

    /** log2 for positive values: exponent extraction plus a polynomial on [1, 2). */
    public fun log2(value: Fixed): Fixed {
        require(value.raw > 0) { "Fixed log2 of non-positive value" }
        val bits = 31 - value.raw.countLeadingZeroBits()
        val exponent = bits - Fixed.FRACTION_BITS
        val mantissaRaw =
            if (bits >=
                Fixed.FRACTION_BITS
            ) {
                value.raw shr (bits - Fixed.FRACTION_BITS)
            } else {
                value.raw shl (Fixed.FRACTION_BITS - bits)
            }
        // mantissa in [1, 2); use log2(m) = ln(m)/ln(2) with atanh series on (m-1)/(m+1).
        val m = Fixed(mantissaRaw)
        val t = (m - Fixed.ONE) / (m + Fixed.ONE)
        val t2 = t * t
        var term = t
        var sum = t
        var k = 3
        while (k <= 9) {
            term *= t2
            sum += term / k
            k += 2
        }
        val ln = sum * 2
        val invLn2 = Fixed(94548) // 1/ln(2) in Q16.16
        return Fixed.fromInt(exponent) + ln * invLn2
    }

    /** 2^value for value in about [-16, 15]; saturates outside the Fixed range. */
    public fun exp2(value: Fixed): Fixed {
        if (value <= Fixed.fromInt(-17)) return Fixed.ZERO
        if (value >= Fixed.fromInt(15)) return Fixed.MAX_VALUE
        val whole = value.floor()
        val fraction = value - whole
        // Polynomial fit of 2^f on [0, 1) (minimax-style coefficients, Q16.16).
        val coefficients = intArrayOf(65536, 45426, 15743, 3649, 632, 87, 10)
        var result = Fixed(coefficients[coefficients.size - 1])
        for (i in coefficients.size - 2 downTo 0) {
            result = result * fraction + Fixed(coefficients[i])
        }
        val shift = whole.toIntTrunc()
        return if (shift >= 0) {
            Fixed(result.raw shl shift)
        } else {
            Fixed(result.raw shr -shift)
        }
    }

    public fun pow(
        base: Fixed,
        exponent: Fixed,
    ): Fixed {
        require(base.raw > 0) { "Fixed pow needs a positive base" }
        return exp2(log2(base) * exponent)
    }

    public fun smoothStep(
        edge0: Fixed,
        edge1: Fixed,
        x: Fixed,
    ): Fixed {
        require(edge0 < edge1) { "smoothStep edges must be increasing" }
        val t = ((x - edge0) / (edge1 - edge0)).clamp(Fixed.ZERO, Fixed.ONE)
        return t * t * (Fixed.fromInt(3) - t * 2)
    }

    public fun moveTowards(
        current: Fixed,
        target: Fixed,
        maxDelta: Fixed,
    ): Fixed {
        require(maxDelta.raw >= 0) { "maxDelta must be >= 0" }
        val delta = target - current
        return when {
            delta > maxDelta -> current + maxDelta
            delta < -maxDelta -> current - maxDelta
            else -> target
        }
    }
}

/** 2D vector over [Fixed]; the lockstep counterpart of the float Vec2. */
public data class FixedVec2(
    public val x: Fixed,
    public val y: Fixed,
) {
    public operator fun plus(other: FixedVec2): FixedVec2 = FixedVec2(x + other.x, y + other.y)

    public operator fun minus(other: FixedVec2): FixedVec2 = FixedVec2(x - other.x, y - other.y)

    public operator fun times(scale: Fixed): FixedVec2 = FixedVec2(x * scale, y * scale)

    public operator fun unaryMinus(): FixedVec2 = FixedVec2(-x, -y)

    public fun dot(other: FixedVec2): Fixed = x * other.x + y * other.y

    public fun cross(other: FixedVec2): Fixed = x * other.y - y * other.x

    public fun lengthSquared(): Fixed = dot(this)

    public fun length(): Fixed = lengthSquared().sqrt()

    public fun normalized(): FixedVec2 {
        val len = length()
        require(len.raw != 0) { "Cannot normalize a zero FixedVec2" }
        return FixedVec2(x / len, y / len)
    }

    public fun perpendicular(): FixedVec2 = FixedVec2(-y, x)

    public fun rotate(angle: Fixed): FixedVec2 {
        val c = FixedMath.cos(angle)
        val s = FixedMath.sin(angle)
        return FixedVec2(x * c - y * s, x * s + y * c)
    }

    public fun angle(): Fixed = FixedMath.atan2(y, x)

    public fun lerp(
        other: FixedVec2,
        t: Fixed,
    ): FixedVec2 = this + (other - this) * t

    public fun distanceTo(other: FixedVec2): Fixed = (this - other).length()

    public companion object {
        public val ZERO: FixedVec2 = FixedVec2(Fixed.ZERO, Fixed.ZERO)
        public val UNIT_X: FixedVec2 = FixedVec2(Fixed.ONE, Fixed.ZERO)
        public val UNIT_Y: FixedVec2 = FixedVec2(Fixed.ZERO, Fixed.ONE)

        public fun fromAngle(angle: Fixed): FixedVec2 = FixedVec2(FixedMath.cos(angle), FixedMath.sin(angle))
    }
}

/** 3D vector over [Fixed]; positions in deterministic simulation. */
public data class FixedVec3(
    public val x: Fixed,
    public val y: Fixed,
    public val z: Fixed,
) {
    public operator fun plus(other: FixedVec3): FixedVec3 = FixedVec3(x + other.x, y + other.y, z + other.z)

    public operator fun minus(other: FixedVec3): FixedVec3 = FixedVec3(x - other.x, y - other.y, z - other.z)

    public operator fun times(scale: Fixed): FixedVec3 = FixedVec3(x * scale, y * scale, z * scale)

    public operator fun unaryMinus(): FixedVec3 = FixedVec3(-x, -y, -z)

    public fun dot(other: FixedVec3): Fixed = x * other.x + y * other.y + z * other.z

    public fun cross(other: FixedVec3): FixedVec3 =
        FixedVec3(
            y * other.z - z * other.y,
            z * other.x - x * other.z,
            x * other.y - y * other.x,
        )

    public fun lengthSquared(): Fixed = dot(this)

    public fun length(): Fixed = lengthSquared().sqrt()

    public fun normalized(): FixedVec3 {
        val len = length()
        require(len.raw != 0) { "Cannot normalize a zero FixedVec3" }
        return FixedVec3(x / len, y / len, z / len)
    }

    public fun componentMin(other: FixedVec3): FixedVec3 = FixedVec3(x.min(other.x), y.min(other.y), z.min(other.z))

    public fun componentMax(other: FixedVec3): FixedVec3 = FixedVec3(x.max(other.x), y.max(other.y), z.max(other.z))

    public fun lerp(
        other: FixedVec3,
        t: Fixed,
    ): FixedVec3 = this + (other - this) * t

    public fun distanceTo(other: FixedVec3): Fixed = (this - other).length()

    /** Reflects this vector about a unit [normal]. */
    public fun reflect(normal: FixedVec3): FixedVec3 = this - normal * (dot(normal) * 2)

    public companion object {
        public val ZERO: FixedVec3 = FixedVec3(Fixed.ZERO, Fixed.ZERO, Fixed.ZERO)
        public val ONE: FixedVec3 = FixedVec3(Fixed.ONE, Fixed.ONE, Fixed.ONE)
        public val UNIT_X: FixedVec3 = FixedVec3(Fixed.ONE, Fixed.ZERO, Fixed.ZERO)
        public val UNIT_Y: FixedVec3 = FixedVec3(Fixed.ZERO, Fixed.ONE, Fixed.ZERO)
        public val UNIT_Z: FixedVec3 = FixedVec3(Fixed.ZERO, Fixed.ZERO, Fixed.ONE)
    }
}

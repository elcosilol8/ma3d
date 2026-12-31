package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Extended math: interpolation, easing, statistics, vectors, matrices, noise, colour. */
public object RotMath {
    public const val PI_VALUE: Double = PI
    public const val TAU: Double = 2.0 * PI
    public const val E_VALUE: Double = 2.718281828459045

    public fun clamp(
        value: Double,
        low: Double,
        high: Double,
    ): Double {
        require(low <= high) { "clamp requires low <= high" }
        return value.coerceIn(low, high)
    }

    public fun clamp01(value: Double): Double = value.coerceIn(0.0, 1.0)

    public fun lerp(
        a: Double,
        b: Double,
        t: Double,
    ): Double = a + (b - a) * t

    public fun inverseLerp(
        a: Double,
        b: Double,
        value: Double,
    ): Double = if (a == b) 0.0 else (value - a) / (b - a)

    public fun remap(
        value: Double,
        inLow: Double,
        inHigh: Double,
        outLow: Double,
        outHigh: Double,
    ): Double = lerp(outLow, outHigh, inverseLerp(inLow, inHigh, value))

    public fun smoothstep(
        edge0: Double,
        edge1: Double,
        x: Double,
    ): Double {
        val t = clamp01((x - edge0) / (edge1 - edge0))
        return t * t * (3.0 - 2.0 * t)
    }

    public fun smootherstep(
        edge0: Double,
        edge1: Double,
        x: Double,
    ): Double {
        val t = clamp01((x - edge0) / (edge1 - edge0))
        return t * t * t * (t * (t * 6.0 - 15.0) + 10.0)
    }

    public fun moveTowards(
        current: Double,
        target: Double,
        maxDelta: Double,
    ): Double =
        when {
            abs(target - current) <= maxDelta -> target
            target > current -> current + maxDelta
            else -> current - maxDelta
        }

    /** Shortest signed angle from [from] to [to] in radians, in (-PI, PI]. */
    public fun angleDelta(
        from: Double,
        to: Double,
    ): Double {
        var delta = (to - from) % TAU
        if (delta > PI) delta -= TAU
        if (delta <= -PI) delta += TAU
        return delta
    }

    public fun lerpAngle(
        a: Double,
        b: Double,
        t: Double,
    ): Double = a + angleDelta(a, b) * t

    public fun wrap(
        value: Double,
        low: Double,
        high: Double,
    ): Double {
        val range = high - low
        require(range > 0) { "wrap requires low < high" }
        val shifted = (value - low) % range
        return low + if (shifted < 0) shifted + range else shifted
    }

    public fun pingPong(
        value: Double,
        length: Double,
    ): Double {
        require(length > 0) { "pingPong length must be positive" }
        val wrapped = wrap(value, 0.0, 2.0 * length)
        return if (wrapped <= length) wrapped else 2.0 * length - wrapped
    }

    public fun approxEqual(
        a: Double,
        b: Double,
        epsilon: Double = 1e-9,
    ): Boolean = abs(a - b) <= epsilon * max(1.0, max(abs(a), abs(b)))

    public fun sign(value: Double): Int =
        when {
            value > 0 -> 1
            value < 0 -> -1
            else -> 0
        }

    public fun gcd(
        a: Long,
        b: Long,
    ): Long {
        var x = abs(a)
        var y = abs(b)
        while (y != 0L) {
            val t = x % y
            x = y
            y = t
        }
        return x
    }

    public fun lcm(
        a: Long,
        b: Long,
    ): Long {
        if (a == 0L || b == 0L) return 0
        return abs(a / gcd(a, b) * b)
    }

    public fun isPrime(value: Long): Boolean {
        if (value < 2) return false
        if (value % 2L == 0L) return value == 2L
        var divisor = 3L
        while (divisor * divisor <= value) {
            if (value % divisor == 0L) return false
            divisor += 2
        }
        return true
    }

    /** Sieve of Eratosthenes: all primes up to [limit]. */
    public fun primesUpTo(limit: Int): List<Int> {
        if (limit < 2) return emptyList()
        val sieve = BooleanArray(limit + 1) { true }
        sieve[0] = false
        sieve[1] = false
        var candidate = 2
        while (candidate * candidate <= limit) {
            if (sieve[candidate]) {
                var multiple = candidate * candidate
                while (multiple <= limit) {
                    sieve[multiple] = false
                    multiple += candidate
                }
            }
            candidate++
        }
        return (2..limit).filter { sieve[it] }
    }

    public fun factorial(value: Int): Long {
        require(value in 0..20) { "factorial is defined for 0..20 in Long arithmetic" }
        var result = 1L
        for (i in 2..value) result *= i
        return result
    }

    public fun fibonacci(value: Int): Long {
        require(value >= 0) { "fibonacci requires a non-negative index" }
        var a = 0L
        var b = 1L
        repeat(value) {
            val next = a + b
            a = b
            b = next
        }
        return a
    }

    // -- easing ---------------------------------------------------------------

    public fun easeInQuad(t: Double): Double = t * t

    public fun easeOutQuad(t: Double): Double = 1.0 - (1.0 - t) * (1.0 - t)

    public fun easeInOutQuad(t: Double): Double = if (t < 0.5) 2.0 * t * t else 1.0 - (-2.0 * t + 2.0).pow(2) / 2.0

    public fun easeInCubic(t: Double): Double = t * t * t

    public fun easeOutCubic(t: Double): Double = 1.0 - (1.0 - t).pow(3)

    public fun easeInOutCubic(t: Double): Double = if (t < 0.5) 4.0 * t * t * t else 1.0 - (-2.0 * t + 2.0).pow(3) / 2.0

    public fun easeInSine(t: Double): Double = 1.0 - cos(t * PI / 2.0)

    public fun easeOutSine(t: Double): Double = sin(t * PI / 2.0)

    public fun easeInOutSine(t: Double): Double = -(cos(PI * t) - 1.0) / 2.0

    public fun easeOutExpo(t: Double): Double = if (t >= 1.0) 1.0 else 1.0 - 2.0.pow(-10.0 * t)

    public fun easeOutBack(t: Double): Double {
        val c1 = 1.70158
        val c3 = c1 + 1.0
        return 1.0 + c3 * (t - 1.0).pow(3) + c1 * (t - 1.0).pow(2)
    }

    public fun easeOutBounce(tIn: Double): Double {
        var t = tIn
        val n1 = 7.5625
        val d1 = 2.75
        return when {
            t < 1.0 / d1 -> n1 * t * t
            t < 2.0 / d1 -> {
                t -= 1.5 / d1
                n1 * t * t + 0.75
            }
            t < 2.5 / d1 -> {
                t -= 2.25 / d1
                n1 * t * t + 0.9375
            }
            else -> {
                t -= 2.625 / d1
                n1 * t * t + 0.984375
            }
        }
    }

    public fun easeOutElastic(t: Double): Double {
        if (t == 0.0 || t == 1.0) return t
        val c4 = TAU / 3.0
        return 2.0.pow(-10.0 * t) * sin((t * 10.0 - 0.75) * c4) + 1.0
    }

    /** Named easing curves for animation code and scripts. */
    public val easings: Map<String, (Double) -> Double> =
        mapOf(
            "linear" to { t: Double -> t },
            "inQuad" to ::easeInQuad,
            "outQuad" to ::easeOutQuad,
            "inOutQuad" to ::easeInOutQuad,
            "inCubic" to ::easeInCubic,
            "outCubic" to ::easeOutCubic,
            "inOutCubic" to ::easeInOutCubic,
            "inSine" to ::easeInSine,
            "outSine" to ::easeOutSine,
            "inOutSine" to ::easeInOutSine,
            "outExpo" to ::easeOutExpo,
            "outBack" to ::easeOutBack,
            "outBounce" to ::easeOutBounce,
            "outElastic" to ::easeOutElastic,
        )

    // -- statistics -------------------------------------------------------------

    public fun mean(values: List<Double>): Double = if (values.isEmpty()) Double.NaN else values.sum() / values.size

    public fun median(values: List<Double>): Double {
        if (values.isEmpty()) return Double.NaN
        val sorted = values.sorted()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[middle]
        } else {
            (sorted[middle - 1] + sorted[middle]) / 2.0
        }
    }

    public fun mode(values: List<Double>): Double? {
        if (values.isEmpty()) return null
        return values
            .groupingBy { it }
            .eachCount()
            .maxByOrNull { it.value }
            ?.key
    }

    public fun variance(values: List<Double>): Double {
        if (values.size < 2) return 0.0
        val average = mean(values)
        return values.sumOf { (it - average) * (it - average) } / (values.size - 1)
    }

    public fun stddev(values: List<Double>): Double = sqrt(variance(values))

    public fun percentile(
        values: List<Double>,
        percent: Double,
    ): Double {
        require(values.isNotEmpty()) { "percentile of an empty list" }
        val sorted = values.sorted()
        val rank = clamp01(percent / 100.0) * (sorted.size - 1)
        val low = rank.toInt()
        val high = min(low + 1, sorted.size - 1)
        return lerp(sorted[low], sorted[high], rank - low)
    }

    public fun covariance(
        xs: List<Double>,
        ys: List<Double>,
    ): Double {
        require(xs.size == ys.size && xs.size > 1) { "covariance needs paired samples" }
        val meanX = mean(xs)
        val meanY = mean(ys)
        return xs.indices.sumOf { (xs[it] - meanX) * (ys[it] - meanY) } / (xs.size - 1)
    }

    public fun correlation(
        xs: List<Double>,
        ys: List<Double>,
    ): Double {
        val denominator = stddev(xs) * stddev(ys)
        return if (denominator == 0.0) 0.0 else covariance(xs, ys) / denominator
    }

    /** Least-squares line: slope to intercept. */
    public fun linearRegression(
        xs: List<Double>,
        ys: List<Double>,
    ): Pair<Double, Double> {
        require(xs.size == ys.size && xs.isNotEmpty()) { "regression needs paired samples" }
        val meanX = mean(xs)
        val meanY = mean(ys)
        val denominator = xs.sumOf { (it - meanX) * (it - meanX) }
        val slope =
            if (denominator == 0.0) {
                0.0
            } else {
                xs.indices.sumOf { (xs[it] - meanX) * (ys[it] - meanY) } / denominator
            }
        return slope to (meanY - slope * meanX)
    }

    public fun exponentialDecay(
        value: Double,
        rate: Double,
        dt: Double,
    ): Double = value * exp(-rate * dt)

    public fun damp(
        current: Double,
        target: Double,
        lambda: Double,
        dt: Double,
    ): Double = lerp(current, target, 1.0 - exp(-lambda * dt))

    // -- deterministic noise ------------------------------------------------------

    private fun hash2(
        seed: Long,
        x: Long,
        y: Long,
    ): Double {
        var hash = seed + x * -7046029254386353131L + y * -4658895280553007687L
        hash = (hash xor (hash ushr 30)) * -7723592293110705685L
        hash = (hash xor (hash ushr 27)) * -7723592293110705685L
        hash = hash xor (hash ushr 31)
        return (hash ushr 11).toDouble() / (1L shl 53).toDouble()
    }

    /** Smooth value noise in [0, 1), deterministic for a given seed. */
    public fun valueNoise(
        seed: Long,
        x: Double,
        y: Double,
    ): Double {
        val x0 = kotlin.math.floor(x).toLong()
        val y0 = kotlin.math.floor(y).toLong()
        val fx = x - x0
        val fy = y - y0
        val sx = fx * fx * (3.0 - 2.0 * fx)
        val sy = fy * fy * (3.0 - 2.0 * fy)
        val top = lerp(hash2(seed, x0, y0), hash2(seed, x0 + 1, y0), sx)
        val bottom = lerp(hash2(seed, x0, y0 + 1), hash2(seed, x0 + 1, y0 + 1), sx)
        return lerp(top, bottom, sy)
    }

    /** Fractal Brownian motion over [valueNoise]. */
    public fun fbm(
        seed: Long,
        x: Double,
        y: Double,
        octaves: Int = 4,
        lacunarity: Double = 2.0,
        gain: Double = 0.5,
    ): Double {
        var amplitude = 1.0
        var frequency = 1.0
        var total = 0.0
        var normaliser = 0.0
        repeat(octaves) { octave ->
            total += amplitude * valueNoise(seed + octave * 101L, x * frequency, y * frequency)
            normaliser += amplitude
            amplitude *= gain
            frequency *= lacunarity
        }
        return if (normaliser == 0.0) 0.0 else total / normaliser
    }
}

/** 2D vector with the usual game-math operations. */
public data class Vec2(
    public val x: Double,
    public val y: Double,
) {
    public operator fun plus(other: Vec2): Vec2 = Vec2(x + other.x, y + other.y)

    public operator fun minus(other: Vec2): Vec2 = Vec2(x - other.x, y - other.y)

    public operator fun times(scale: Double): Vec2 = Vec2(x * scale, y * scale)

    public operator fun div(scale: Double): Vec2 = Vec2(x / scale, y / scale)

    public operator fun unaryMinus(): Vec2 = Vec2(-x, -y)

    public fun dot(other: Vec2): Double = x * other.x + y * other.y

    public fun cross(other: Vec2): Double = x * other.y - y * other.x

    public fun lengthSquared(): Double = dot(this)

    public fun length(): Double = sqrt(lengthSquared())

    public fun normalized(): Vec2 {
        val length = length()
        return if (length == 0.0) ZERO else this / length
    }

    public fun distanceTo(other: Vec2): Double = (this - other).length()

    public fun lerp(
        other: Vec2,
        t: Double,
    ): Vec2 = Vec2(RotMath.lerp(x, other.x, t), RotMath.lerp(y, other.y, t))

    public fun rotated(angleRadians: Double): Vec2 {
        val c = cos(angleRadians)
        val s = sin(angleRadians)
        return Vec2(x * c - y * s, x * s + y * c)
    }

    public fun angle(): Double = atan2(y, x)

    public fun perpendicular(): Vec2 = Vec2(-y, x)

    public fun reflected(normal: Vec2): Vec2 = this - normal * (2.0 * dot(normal))

    public fun clampedLength(maxLength: Double): Vec2 {
        val length = length()
        return if (length <= maxLength || length == 0.0) this else this * (maxLength / length)
    }

    public fun toRotValue(): RotValue =
        RotValue.MapValue(
            linkedMapOf("x" to RotValue.FloatValue(x), "y" to RotValue.FloatValue(y)),
        )

    public companion object {
        public val ZERO: Vec2 = Vec2(0.0, 0.0)
        public val ONE: Vec2 = Vec2(1.0, 1.0)
        public val UP: Vec2 = Vec2(0.0, -1.0)
        public val DOWN: Vec2 = Vec2(0.0, 1.0)
        public val LEFT: Vec2 = Vec2(-1.0, 0.0)
        public val RIGHT: Vec2 = Vec2(1.0, 0.0)

        public fun fromAngle(
            angleRadians: Double,
            length: Double = 1.0,
        ): Vec2 = Vec2(cos(angleRadians) * length, sin(angleRadians) * length)

        public fun fromRotValue(value: RotValue): Vec2? =
            when (value) {
                is RotValue.MapValue -> {
                    val x =
                        (value.entries["x"] as? RotValue.FloatValue)?.value
                            ?: (value.entries["x"] as? RotValue.IntValue)?.value?.toDouble()
                    val y =
                        (value.entries["y"] as? RotValue.FloatValue)?.value
                            ?: (value.entries["y"] as? RotValue.IntValue)?.value?.toDouble()
                    if (x != null && y != null) Vec2(x, y) else null
                }
                is RotValue.ListValue -> {
                    if (value.values.size >= 2) {
                        val x = numberOf(value.values[0])
                        val y = numberOf(value.values[1])
                        if (x != null && y != null) Vec2(x, y) else null
                    } else {
                        null
                    }
                }
                else -> null
            }

        private fun numberOf(value: RotValue): Double? =
            when (value) {
                is RotValue.IntValue -> value.value.toDouble()
                is RotValue.FloatValue -> value.value
                else -> null
            }
    }
}

/** 3D vector. */
public data class Vec3(
    public val x: Double,
    public val y: Double,
    public val z: Double,
) {
    public operator fun plus(other: Vec3): Vec3 = Vec3(x + other.x, y + other.y, z + other.z)

    public operator fun minus(other: Vec3): Vec3 = Vec3(x - other.x, y - other.y, z - other.z)

    public operator fun times(scale: Double): Vec3 = Vec3(x * scale, y * scale, z * scale)

    public operator fun div(scale: Double): Vec3 = Vec3(x / scale, y / scale, z / scale)

    public fun dot(other: Vec3): Double = x * other.x + y * other.y + z * other.z

    public fun cross(other: Vec3): Vec3 =
        Vec3(
            y * other.z - z * other.y,
            z * other.x - x * other.z,
            x * other.y - y * other.x,
        )

    public fun length(): Double = sqrt(dot(this))

    public fun normalized(): Vec3 {
        val length = length()
        return if (length == 0.0) ZERO else this / length
    }

    public fun distanceTo(other: Vec3): Double = (this - other).length()

    public fun lerp(
        other: Vec3,
        t: Double,
    ): Vec3 =
        Vec3(
            RotMath.lerp(x, other.x, t),
            RotMath.lerp(y, other.y, t),
            RotMath.lerp(z, other.z, t),
        )

    public fun toRotValue(): RotValue =
        RotValue.MapValue(
            linkedMapOf(
                "x" to RotValue.FloatValue(x),
                "y" to RotValue.FloatValue(y),
                "z" to RotValue.FloatValue(z),
            ),
        )

    public companion object {
        public val ZERO: Vec3 = Vec3(0.0, 0.0, 0.0)
        public val UP: Vec3 = Vec3(0.0, 1.0, 0.0)
        public val FORWARD: Vec3 = Vec3(0.0, 0.0, -1.0)
    }
}

/** Rational number, always normalised (denominator positive, coprime). */
public data class Rational(
    public val numerator: Long,
    public val denominator: Long,
) {
    init {
        require(denominator != 0L) { "Rational denominator must not be zero" }
    }

    public operator fun plus(other: Rational): Rational =
        of(
            numerator * other.denominator + other.numerator * denominator,
            denominator * other.denominator,
        )

    public operator fun minus(other: Rational): Rational =
        of(
            numerator * other.denominator - other.numerator * denominator,
            denominator * other.denominator,
        )

    public operator fun times(other: Rational): Rational =
        of(
            numerator * other.numerator,
            denominator * other.denominator,
        )

    public operator fun div(other: Rational): Rational {
        require(other.numerator != 0L) { "Division by zero rational" }
        return of(numerator * other.denominator, denominator * other.numerator)
    }

    public operator fun unaryMinus(): Rational = Rational(-numerator, denominator)

    public fun toDouble(): Double = numerator.toDouble() / denominator.toDouble()

    public fun reciprocal(): Rational = of(denominator, numerator)

    override fun toString(): String = if (denominator == 1L) numerator.toString() else "$numerator/$denominator"

    public companion object {
        public fun of(
            numerator: Long,
            denominator: Long = 1,
        ): Rational {
            require(denominator != 0L) { "Rational denominator must not be zero" }
            if (numerator == 0L) return Rational(0, 1)
            val divisor = RotMath.gcd(numerator, denominator)
            val sign = if (denominator < 0) -1 else 1
            return Rational(
                sign * numerator / divisor,
                sign * denominator / divisor,
            )
        }

        /** Continued-fraction approximation of [value] with bounded denominator. */
        public fun approximate(
            value: Double,
            maxDenominator: Long = 1000,
        ): Rational {
            var best = of(kotlin.math.round(value).toLong())
            var bestError = abs(value - best.toDouble())
            for (denominator in 1..maxDenominator) {
                val numerator = kotlin.math.round(value * denominator).toLong()
                val candidate = of(numerator, denominator)
                val error = abs(value - candidate.toDouble())
                if (error < bestError) {
                    best = candidate
                    bestError = error
                }
            }
            return best
        }
    }
}

/** Complex number. */
public data class Complex(
    public val real: Double,
    public val imaginary: Double,
) {
    public operator fun plus(other: Complex): Complex = Complex(real + other.real, imaginary + other.imaginary)

    public operator fun minus(other: Complex): Complex = Complex(real - other.real, imaginary - other.imaginary)

    public operator fun times(other: Complex): Complex =
        Complex(
            real * other.real - imaginary * other.imaginary,
            real * other.imaginary + imaginary * other.real,
        )

    public operator fun div(other: Complex): Complex {
        val denominator = other.real * other.real + other.imaginary * other.imaginary
        require(denominator != 0.0) { "Division by zero complex number" }
        return Complex(
            (real * other.real + imaginary * other.imaginary) / denominator,
            (imaginary * other.real - real * other.imaginary) / denominator,
        )
    }

    public fun conjugate(): Complex = Complex(real, -imaginary)

    public fun magnitude(): Double = sqrt(real * real + imaginary * imaginary)

    public fun argument(): Double = atan2(imaginary, real)

    public fun exp(): Complex {
        val scale = kotlin.math.exp(real)
        return Complex(scale * cos(imaginary), scale * sin(imaginary))
    }

    public fun pow(exponent: Int): Complex {
        var result = ONE
        repeat(abs(exponent)) { result *= this }
        return if (exponent < 0) ONE / result else result
    }

    override fun toString(): String =
        when {
            imaginary == 0.0 -> real.toString()
            real == 0.0 -> "${imaginary}i"
            imaginary < 0 -> "$real - ${-imaginary}i"
            else -> "$real + ${imaginary}i"
        }

    public companion object {
        public val ZERO: Complex = Complex(0.0, 0.0)
        public val ONE: Complex = Complex(1.0, 0.0)
        public val I: Complex = Complex(0.0, 1.0)

        public fun fromPolar(
            magnitude: Double,
            angle: Double,
        ): Complex = Complex(magnitude * cos(angle), magnitude * sin(angle))
    }
}

/** RGBA colour with HSL conversion and blending. Channels are in [0, 1]. */
public data class RotColor(
    public val r: Double,
    public val g: Double,
    public val b: Double,
    public val a: Double = 1.0,
) {
    public fun clamped(): RotColor =
        RotColor(
            r.coerceIn(0.0, 1.0),
            g.coerceIn(0.0, 1.0),
            b.coerceIn(0.0, 1.0),
            a.coerceIn(0.0, 1.0),
        )

    public fun toHex(): String {
        val c = clamped()

        fun channel(value: Double): String = "%02x".format((value * 255).toInt())
        return "#" + channel(c.r) + channel(c.g) + channel(c.b) +
            if (c.a < 1.0) channel(c.a) else ""
    }

    public fun lerp(
        other: RotColor,
        t: Double,
    ): RotColor =
        RotColor(
            RotMath.lerp(r, other.r, t),
            RotMath.lerp(g, other.g, t),
            RotMath.lerp(b, other.b, t),
            RotMath.lerp(a, other.a, t),
        )

    /** Alpha-composites this colour over [background]. */
    public fun over(background: RotColor): RotColor {
        val outAlpha = a + background.a * (1.0 - a)
        if (outAlpha == 0.0) return TRANSPARENT

        fun channel(
            front: Double,
            back: Double,
        ): Double = (front * a + back * background.a * (1.0 - a)) / outAlpha
        return RotColor(
            channel(r, background.r),
            channel(g, background.g),
            channel(b, background.b),
            outAlpha,
        )
    }

    /** HSL triple: hue degrees [0,360), saturation and lightness in [0,1]. */
    public fun toHsl(): Triple<Double, Double, Double> {
        val maxChannel = max(r, max(g, b))
        val minChannel = min(r, min(g, b))
        val lightness = (maxChannel + minChannel) / 2.0
        if (maxChannel == minChannel) return Triple(0.0, 0.0, lightness)
        val delta = maxChannel - minChannel
        val saturation =
            if (lightness > 0.5) {
                delta / (2.0 - maxChannel - minChannel)
            } else {
                delta / (maxChannel + minChannel)
            }
        var hue =
            when (maxChannel) {
                r -> ((g - b) / delta) % 6.0
                g -> (b - r) / delta + 2.0
                else -> (r - g) / delta + 4.0
            }
        hue *= 60.0
        if (hue < 0) hue += 360.0
        return Triple(hue, saturation, lightness)
    }

    public fun luminance(): Double = 0.2126 * r + 0.7152 * g + 0.0722 * b

    public fun toRotValue(): RotValue =
        RotValue.MapValue(
            linkedMapOf(
                "r" to RotValue.FloatValue(r),
                "g" to RotValue.FloatValue(g),
                "b" to RotValue.FloatValue(b),
                "a" to RotValue.FloatValue(a),
            ),
        )

    public companion object {
        public val BLACK: RotColor = RotColor(0.0, 0.0, 0.0)
        public val WHITE: RotColor = RotColor(1.0, 1.0, 1.0)
        public val RED: RotColor = RotColor(1.0, 0.0, 0.0)
        public val GREEN: RotColor = RotColor(0.0, 1.0, 0.0)
        public val BLUE: RotColor = RotColor(0.0, 0.0, 1.0)
        public val TRANSPARENT: RotColor = RotColor(0.0, 0.0, 0.0, 0.0)

        public fun fromHex(hex: String): RotColor? {
            val digits = hex.trim().removePrefix("#")
            if (digits.length != 6 && digits.length != 8) return null
            val value = digits.toLongOrNull(16) ?: return null
            return if (digits.length == 6) {
                RotColor(
                    ((value shr 16) and 0xFF) / 255.0,
                    ((value shr 8) and 0xFF) / 255.0,
                    (value and 0xFF) / 255.0,
                )
            } else {
                RotColor(
                    ((value shr 24) and 0xFF) / 255.0,
                    ((value shr 16) and 0xFF) / 255.0,
                    ((value shr 8) and 0xFF) / 255.0,
                    (value and 0xFF) / 255.0,
                )
            }
        }

        public fun fromHsl(
            hueDegrees: Double,
            saturation: Double,
            lightness: Double,
            alpha: Double = 1.0,
        ): RotColor {
            val hue = RotMath.wrap(hueDegrees, 0.0, 360.0) / 60.0
            val chroma = (1.0 - abs(2.0 * lightness - 1.0)) * saturation
            val x = chroma * (1.0 - abs(hue % 2.0 - 1.0))
            val (r, g, b) =
                when {
                    hue < 1 -> Triple(chroma, x, 0.0)
                    hue < 2 -> Triple(x, chroma, 0.0)
                    hue < 3 -> Triple(0.0, chroma, x)
                    hue < 4 -> Triple(0.0, x, chroma)
                    hue < 5 -> Triple(x, 0.0, chroma)
                    else -> Triple(chroma, 0.0, x)
                }
            val m = lightness - chroma / 2.0
            return RotColor(r + m, g + m, b + m, alpha)
        }
    }
}

/** Registers the extended math host functions; returns their catalog docs. */
internal fun registerMathLib(registry: HostRegistry): List<HostFunctionDoc> {
    val docs = mutableListOf<HostFunctionDoc>()

    fun floatFn(
        name: String,
        params: List<String>,
        summary: String,
        body: (List<Double>) -> Double,
    ) {
        registry.register(
            HostSignature(name, params.map { HostParameter(it, "Float") }, "Float"),
        ) { args ->
            RotValue.FloatValue(
                body(
                    args.map {
                        when (it) {
                            is RotValue.FloatValue -> it.value
                            is RotValue.IntValue -> it.value.toDouble()
                            else -> throw IllegalArgumentException("expected a number")
                        }
                    },
                ),
            )
        }
        docs +=
            HostFunctionDoc(
                name,
                "math",
                summary,
                "$name(${params.joinToString(", ") { "$it: Float" }}) -> Float",
            )
    }
    floatFn("smoothstep", listOf("edge0", "edge1", "x"), "Smooth Hermite interpolation") {
        RotMath.smoothstep(it[0], it[1], it[2])
    }
    floatFn("remap", listOf("value", "inLow", "inHigh", "outLow", "outHigh"), "Remap a range") {
        RotMath.remap(it[0], it[1], it[2], it[3], it[4])
    }
    floatFn("moveTowards", listOf("current", "target", "maxDelta"), "Move toward a target") {
        RotMath.moveTowards(it[0], it[1], it[2])
    }
    floatFn("angleDelta", listOf("from", "to"), "Shortest signed angle difference") {
        RotMath.angleDelta(it[0], it[1])
    }
    floatFn("lerpAngle", listOf("a", "b", "t"), "Interpolate angles the short way") {
        RotMath.lerpAngle(it[0], it[1], it[2])
    }
    floatFn("wrapValue", listOf("value", "low", "high"), "Wrap into [low, high)") {
        RotMath.wrap(it[0], it[1], it[2])
    }
    floatFn("pingPong", listOf("value", "length"), "Ping-pong between 0 and length") {
        RotMath.pingPong(it[0], it[1])
    }
    floatFn("damp", listOf("current", "target", "lambda", "dt"), "Frame-rate independent damping") {
        RotMath.damp(it[0], it[1], it[2], it[3])
    }
    floatFn("noise2", listOf("seed", "x", "y"), "Deterministic value noise in [0, 1)") {
        RotMath.valueNoise(it[0].toLong(), it[1], it[2])
    }
    floatFn("fbm2", listOf("seed", "x", "y", "octaves"), "Fractal Brownian motion noise") {
        RotMath.fbm(it[0].toLong(), it[1], it[2], it[3].toInt().coerceIn(1, 12))
    }
    registry.register(
        HostSignature(
            "ease",
            listOf(HostParameter("name", "String"), HostParameter("t", "Float")),
            "Float",
        ),
    ) { args ->
        val name = (args[0] as RotValue.StringValue).value
        val t =
            when (val value = args[1]) {
                is RotValue.FloatValue -> value.value
                is RotValue.IntValue -> value.value.toDouble()
                else -> throw IllegalArgumentException("ease t must be a number")
            }
        val easing =
            RotMath.easings[name]
                ?: throw IllegalArgumentException(
                    "Unknown easing '$name' (known: ${RotMath.easings.keys.sorted().joinToString(", ")})",
                )
        RotValue.FloatValue(easing(RotMath.clamp01(t)))
    }
    docs +=
        HostFunctionDoc(
            "ease",
            "math",
            "Named easing curve at t in [0, 1]",
            "ease(name: String, t: Float) -> Float",
        )
    registry.register(
        HostSignature("gcd", listOf(HostParameter("a", "Int"), HostParameter("b", "Int")), "Int"),
    ) { args ->
        RotValue.IntValue(
            RotMath.gcd(
                (args[0] as RotValue.IntValue).value,
                (args[1] as RotValue.IntValue).value,
            ),
        )
    }
    docs += HostFunctionDoc("gcd", "math", "Greatest common divisor", "gcd(a: Int, b: Int) -> Int")
    registry.register(
        HostSignature("isPrime", listOf(HostParameter("value", "Int")), "Bool"),
    ) { args -> RotValue.BoolValue(RotMath.isPrime((args[0] as RotValue.IntValue).value)) }
    docs += HostFunctionDoc("isPrime", "math", "Primality test", "isPrime(value: Int) -> Bool")

    fun statsFn(
        name: String,
        summary: String,
        body: (List<Double>) -> Double,
    ) {
        registry.register(
            HostSignature(name, listOf(HostParameter("values", "List")), "Float"),
        ) { args ->
            val values =
                (args[0] as RotValue.ListValue).values.map {
                    when (it) {
                        is RotValue.IntValue -> it.value.toDouble()
                        is RotValue.FloatValue -> it.value
                        else -> throw IllegalArgumentException("$name needs numbers")
                    }
                }
            RotValue.FloatValue(body(values))
        }
        docs += HostFunctionDoc(name, "math", summary, "$name(values: List) -> Float")
    }
    statsFn("mean", "Arithmetic mean") { RotMath.mean(it) }
    statsFn("median", "Median") { RotMath.median(it) }
    statsFn("stddev", "Sample standard deviation") { RotMath.stddev(it) }
    statsFn("variance", "Sample variance") { RotMath.variance(it) }
    return docs
}

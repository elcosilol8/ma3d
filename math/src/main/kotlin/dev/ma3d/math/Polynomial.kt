package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sqrt

/** Real polynomial with ascending coefficients (constant term first). */
public class Polynomial(
    coefficients: DoubleArray,
) {
    private val coeffs: DoubleArray = trim(coefficients)

    public val degree: Int get() = coeffs.size - 1

    public fun coefficient(index: Int): Double = if (index in coeffs.indices) coeffs[index] else 0.0

    public fun coefficients(): DoubleArray = coeffs.copyOf()

    public fun evaluate(x: Double): Double {
        var result = 0.0
        for (i in coeffs.size - 1 downTo 0) result = result * x + coeffs[i]
        return result
    }

    public operator fun plus(other: Polynomial): Polynomial {
        val size = maxOf(coeffs.size, other.coeffs.size)
        return Polynomial(DoubleArray(size) { coefficient(it) + other.coefficient(it) })
    }

    public operator fun minus(other: Polynomial): Polynomial {
        val size = maxOf(coeffs.size, other.coeffs.size)
        return Polynomial(DoubleArray(size) { coefficient(it) - other.coefficient(it) })
    }

    public operator fun times(other: Polynomial): Polynomial {
        val result = DoubleArray(coeffs.size + other.coeffs.size - 1)
        for (i in coeffs.indices) {
            for (j in other.coeffs.indices) {
                result[i + j] += coeffs[i] * other.coeffs[j]
            }
        }
        return Polynomial(result)
    }

    public operator fun times(scale: Double): Polynomial = Polynomial(DoubleArray(coeffs.size) { coeffs[it] * scale })

    public operator fun unaryMinus(): Polynomial = this * -1.0

    /** Polynomial long division: (quotient, remainder). */
    public fun divide(divisor: Polynomial): Pair<Polynomial, Polynomial> {
        require(divisor.degree >= 0 && divisor.coeffs.any { it != 0.0 }) { "division by zero polynomial" }
        if (degree < divisor.degree) return ZERO to this
        val remainder = coeffs.copyOf()
        val quotient = DoubleArray(degree - divisor.degree + 1)
        val lead = divisor.coeffs[divisor.degree]
        for (k in quotient.size - 1 downTo 0) {
            val factor = remainder[k + divisor.degree] / lead
            quotient[k] = factor
            for (j in 0..divisor.degree) {
                remainder[k + j] -= factor * divisor.coeffs[j]
            }
        }
        return Polynomial(quotient) to Polynomial(remainder.copyOf(divisor.degree.coerceAtLeast(1)))
    }

    public fun derivative(): Polynomial {
        if (degree == 0) return ZERO
        return Polynomial(DoubleArray(degree) { coeffs[it + 1] * (it + 1) })
    }

    public fun integral(constant: Double = 0.0): Polynomial =
        Polynomial(
            DoubleArray(coeffs.size + 1) {
                if (it == 0) constant else coeffs[it - 1] / it
            },
        )

    public fun definiteIntegral(
        from: Double,
        to: Double,
    ): Double {
        val antiderivative = integral()
        return antiderivative.evaluate(to) - antiderivative.evaluate(from)
    }

    /** Synthetic division by (x - root): returns quotient; remainder is evaluate(root). */
    public fun deflate(root: Double): Polynomial {
        require(degree >= 1) { "cannot deflate a constant" }
        val quotient = DoubleArray(degree)
        var carry = coeffs[degree]
        quotient[degree - 1] = carry
        for (i in degree - 1 downTo 1) {
            carry = coeffs[i] + carry * root
            quotient[i - 1] = carry
        }
        return Polynomial(quotient)
    }

    /** Real roots via companion-matrix-free approach: scan + Brent + deflation. */
    public fun realRoots(
        searchMin: Double = -100.0,
        searchMax: Double = 100.0,
        samples: Int = 4000,
    ): List<Double> {
        if (degree == 0) return emptyList()
        if (degree == 1) return listOf(-coeffs[0] / coeffs[1])
        if (degree == 2) {
            val a = coeffs[2]
            val b = coeffs[1]
            val c = coeffs[0]
            val discriminant = b * b - 4.0 * a * c
            if (discriminant < 0.0) return emptyList()
            val sqrtDisc = sqrt(discriminant)
            val q = if (b >= 0.0) -0.5 * (b + sqrtDisc) else -0.5 * (b - sqrtDisc)
            return listOf(q / a, c / q).sorted()
        }
        val roots = mutableListOf<Double>()
        var previousX = searchMin
        var previousY = evaluate(previousX)
        val step = (searchMax - searchMin) / samples
        for (i in 1..samples) {
            val x = searchMin + i * step
            val y = evaluate(x)
            if (y == 0.0) {
                roots.add(x)
            } else if (previousY * y < 0.0) {
                roots.add(RootFinding.brent({ evaluate(it) }, previousX, x))
            }
            previousX = x
            previousY = y
        }
        return roots
    }

    /** All complex roots by Durand-Kerner iteration. */
    public fun complexRoots(
        maxIterations: Int = 500,
        tolerance: Double = 1e-12,
    ): List<Complex> {
        require(degree >= 1) { "constant polynomial has no roots" }
        val n = degree
        val lead = coeffs[n]
        val normalized = DoubleArray(n + 1) { coeffs[it] / lead }
        var radius = 1.0
        for (i in 0 until n) radius = maxOf(radius, 1.0 + abs(normalized[i]))
        val roots =
            MutableList(n) { index ->
                val angle = 2.0 * kotlin.math.PI * index / n + 0.3
                Complex(radius * cos(angle), radius * kotlin.math.sin(angle))
            }

        fun evaluateComplex(z: Complex): Complex {
            var result = Complex.ZERO
            for (i in n downTo 0) result = result * z + Complex(normalized[i], 0.0)
            return result
        }
        for (iteration in 0 until maxIterations) {
            var maxCorrection = 0.0
            for (i in 0 until n) {
                var denominator = Complex.ONE
                for (j in 0 until n) {
                    if (j != i) denominator *= roots[i] - roots[j]
                }
                if (denominator.magnitude() < 1e-300) continue
                val correction = evaluateComplex(roots[i]) / denominator
                roots[i] -= correction
                maxCorrection = maxOf(maxCorrection, correction.magnitude())
            }
            if (maxCorrection < tolerance) break
        }
        return roots
    }

    override fun equals(other: Any?): Boolean = other is Polynomial && coeffs.contentEquals(other.coeffs)

    override fun hashCode(): Int = coeffs.contentHashCode()

    override fun toString(): String = coeffs.indices.reversed().joinToString(" + ") { "${coeffs[it]}x^$it" }

    public companion object {
        public val ZERO: Polynomial = Polynomial(doubleArrayOf(0.0))
        public val ONE: Polynomial = Polynomial(doubleArrayOf(1.0))

        public fun of(vararg coefficients: Double): Polynomial = Polynomial(coefficients)

        /** Polynomial with the given roots: product of (x - root). */
        public fun fromRoots(roots: DoubleArray): Polynomial {
            var result = ONE
            for (root in roots) {
                result *= Polynomial(doubleArrayOf(-root, 1.0))
            }
            return result
        }

        private fun trim(coefficients: DoubleArray): DoubleArray {
            require(coefficients.isNotEmpty()) { "polynomial needs coefficients" }
            var size = coefficients.size
            while (size > 1 && coefficients[size - 1] == 0.0) size--
            return coefficients.copyOf(size)
        }
    }
}

/** Interpolation schemes over scattered samples. */
public object Interpolation {
    /** Lagrange interpolation evaluated directly (barycentric form for stability). */
    public class Barycentric(
        xs: DoubleArray,
        ys: DoubleArray,
    ) {
        private val xs: DoubleArray = xs.copyOf()
        private val ys: DoubleArray = ys.copyOf()
        private val weights: DoubleArray

        init {
            require(xs.size == ys.size && xs.isNotEmpty()) { "barycentric shape mismatch" }
            weights =
                DoubleArray(xs.size) { i ->
                    var product = 1.0
                    for (j in xs.indices) {
                        if (j != i) {
                            require(xs[i] != xs[j]) { "duplicate interpolation node" }
                            product *= xs[i] - xs[j]
                        }
                    }
                    1.0 / product
                }
        }

        public fun evaluate(x: Double): Double {
            for (i in xs.indices) {
                if (x == xs[i]) return ys[i]
            }
            var numerator = 0.0
            var denominator = 0.0
            for (i in xs.indices) {
                val term = weights[i] / (x - xs[i])
                numerator += term * ys[i]
                denominator += term
            }
            return numerator / denominator
        }
    }

    /** Newton divided differences; nodes can be appended incrementally. */
    public class Newton {
        private val xs: MutableList<Double> = mutableListOf()
        private val coefficients: MutableList<Double> = mutableListOf()

        public fun addPoint(
            x: Double,
            y: Double,
        ): Newton {
            var value = y
            for (i in xs.indices) {
                require(x != xs[i]) { "duplicate interpolation node" }
                value = (value - coefficients[i]) / (x - xs[i])
            }
            xs.add(x)
            coefficients.add(value)
            return this
        }

        public fun evaluate(x: Double): Double {
            require(xs.isNotEmpty()) { "no interpolation points" }
            var result = coefficients[coefficients.size - 1]
            for (i in coefficients.size - 2 downTo 0) {
                result = result * (x - xs[i]) + coefficients[i]
            }
            return result
        }

        public val pointCount: Int get() = xs.size
    }

    /** Chebyshev nodes of the first kind on [a, b] (minimizes Runge phenomenon). */
    public fun chebyshevNodes(
        count: Int,
        a: Double = -1.0,
        b: Double = 1.0,
    ): DoubleArray {
        require(count >= 1) { "count must be >= 1" }
        return DoubleArray(count) { k ->
            val node = cos(kotlin.math.PI * (2.0 * k + 1.0) / (2.0 * count))
            (a + b) / 2.0 + (b - a) / 2.0 * node
        }
    }

    /** Chebyshev polynomial T_n(x) by recurrence. */
    public fun chebyshevT(
        n: Int,
        x: Double,
    ): Double {
        require(n >= 0) { "n must be >= 0" }
        if (n == 0) return 1.0
        var t0 = 1.0
        var t1 = x
        for (i in 2..n) {
            val next = 2.0 * x * t1 - t0
            t0 = t1
            t1 = next
        }
        return t1
    }

    /** Piecewise linear interpolation with clamping outside the range. */
    public fun linear(
        xs: DoubleArray,
        ys: DoubleArray,
        x: Double,
    ): Double {
        require(xs.size == ys.size && xs.isNotEmpty()) { "linear interpolation shape mismatch" }
        if (x <= xs[0]) return ys[0]
        if (x >= xs[xs.size - 1]) return ys[ys.size - 1]
        var low = 0
        var high = xs.size - 1
        while (high - low > 1) {
            val mid = (low + high) / 2
            if (xs[mid] <= x) low = mid else high = mid
        }
        val fraction = (x - xs[low]) / (xs[high] - xs[low])
        return ys[low] + (ys[high] - ys[low]) * fraction
    }

    /** Monotone cubic (Fritsch-Carlson) interpolation: no overshoot. */
    public class MonotoneCubic(
        xs: DoubleArray,
        ys: DoubleArray,
    ) {
        private val xs: DoubleArray = xs.copyOf()
        private val ys: DoubleArray = ys.copyOf()
        private val slopes: DoubleArray

        init {
            require(xs.size == ys.size && xs.size >= 2) { "monotone cubic shape mismatch" }
            val n = xs.size
            val deltas = DoubleArray(n - 1) { (ys[it + 1] - ys[it]) / (xs[it + 1] - xs[it]) }
            slopes = DoubleArray(n)
            slopes[0] = deltas[0]
            slopes[n - 1] = deltas[n - 2]
            for (i in 1 until n - 1) {
                slopes[i] =
                    if (deltas[i - 1] * deltas[i] <= 0.0) {
                        0.0
                    } else {
                        val h0 = xs[i] - xs[i - 1]
                        val h1 = xs[i + 1] - xs[i]
                        val w1 = 2.0 * h1 + h0
                        val w2 = h1 + 2.0 * h0
                        (w1 + w2) / (w1 / deltas[i - 1] + w2 / deltas[i])
                    }
            }
        }

        public fun evaluate(x: Double): Double {
            if (x <= xs[0]) return ys[0]
            if (x >= xs[xs.size - 1]) return ys[ys.size - 1]
            var low = 0
            var high = xs.size - 1
            while (high - low > 1) {
                val mid = (low + high) / 2
                if (xs[mid] <= x) low = mid else high = mid
            }
            val h = xs[high] - xs[low]
            val t = (x - xs[low]) / h
            val t2 = t * t
            val t3 = t2 * t
            val h00 = 2.0 * t3 - 3.0 * t2 + 1.0
            val h10 = t3 - 2.0 * t2 + t
            val h01 = -2.0 * t3 + 3.0 * t2
            val h11 = t3 - t2
            return h00 * ys[low] + h10 * h * slopes[low] + h01 * ys[high] + h11 * h * slopes[high]
        }
    }

    /** Bilinear interpolation on a regular grid (row-major values). */
    public fun bilinear(
        values: DoubleArray,
        width: Int,
        height: Int,
        x: Double,
        y: Double,
    ): Double {
        require(values.size == width * height) { "bilinear grid size mismatch" }
        val clampedX = x.coerceIn(0.0, (width - 1).toDouble())
        val clampedY = y.coerceIn(0.0, (height - 1).toDouble())
        val x0 = kotlin.math.floor(clampedX).toInt()
        val y0 = kotlin.math.floor(clampedY).toInt()
        val x1 = minOf(x0 + 1, width - 1)
        val y1 = minOf(y0 + 1, height - 1)
        val fx = clampedX - x0
        val fy = clampedY - y0
        val v00 = values[y0 * width + x0]
        val v10 = values[y0 * width + x1]
        val v01 = values[y1 * width + x0]
        val v11 = values[y1 * width + x1]
        return (v00 * (1.0 - fx) + v10 * fx) * (1.0 - fy) +
            (v01 * (1.0 - fx) + v11 * fx) * fy
    }

    /** Catmull-Rom interpolation of four scalar samples. */
    public fun catmullRom(
        p0: Double,
        p1: Double,
        p2: Double,
        p3: Double,
        t: Double,
    ): Double {
        val t2 = t * t
        val t3 = t2 * t
        return 0.5 * (
            2.0 * p1 + (-p0 + p2) * t +
                (2.0 * p0 - 5.0 * p1 + 4.0 * p2 - p3) * t2 +
                (-p0 + 3.0 * p1 - 3.0 * p2 + p3) * t3
        )
    }
}

/** Dual numbers for forward-mode automatic differentiation (exact derivatives). */
public data class Dual(
    public val value: Double,
    public val derivative: Double,
) {
    public operator fun plus(other: Dual): Dual = Dual(value + other.value, derivative + other.derivative)

    public operator fun minus(other: Dual): Dual = Dual(value - other.value, derivative - other.derivative)

    public operator fun times(other: Dual): Dual =
        Dual(
            value * other.value,
            derivative * other.value + value * other.derivative,
        )

    public operator fun div(other: Dual): Dual =
        Dual(
            value / other.value,
            (derivative * other.value - value * other.derivative) / (other.value * other.value),
        )

    public operator fun unaryMinus(): Dual = Dual(-value, -derivative)

    public operator fun plus(constant: Double): Dual = Dual(value + constant, derivative)

    public operator fun times(constant: Double): Dual = Dual(value * constant, derivative * constant)

    public fun sin(): Dual = Dual(kotlin.math.sin(value), derivative * kotlin.math.cos(value))

    public fun cos(): Dual = Dual(kotlin.math.cos(value), -derivative * kotlin.math.sin(value))

    public fun exp(): Dual = Dual(kotlin.math.exp(value), derivative * kotlin.math.exp(value))

    public fun log(): Dual = Dual(kotlin.math.ln(value), derivative / value)

    public fun sqrt(): Dual = Dual(kotlin.math.sqrt(value), derivative / (2.0 * kotlin.math.sqrt(value)))

    public fun pow(exponent: Double): Dual = Dual(value.pow(exponent), derivative * exponent * value.pow(exponent - 1.0))

    public fun powInt(n: Int): Dual = pow(n.toDouble())

    public companion object {
        public fun variable(x: Double): Dual = Dual(x, 1.0)

        public fun constant(c: Double): Dual = Dual(c, 0.0)

        /** Evaluates f and f' at x in one pass. */
        public fun evaluateWithDerivative(
            f: (Dual) -> Dual,
            x: Double,
        ): Pair<Double, Double> {
            val result = f(variable(x))
            return result.value to result.derivative
        }
    }
}

/** Interval arithmetic with guaranteed containment. */
public data class Interval(
    public val low: Double,
    public val high: Double,
) {
    init {
        require(low <= high) { "interval low must be <= high" }
    }

    public val width: Double get() = high - low
    public val midpoint: Double get() = (low + high) / 2.0
    public val radius: Double get() = width / 2.0

    public operator fun plus(other: Interval): Interval = Interval(low + other.low, high + other.high)

    public operator fun minus(other: Interval): Interval = Interval(low - other.high, high - other.low)

    public operator fun times(other: Interval): Interval {
        val products = doubleArrayOf(low * other.low, low * other.high, high * other.low, high * other.high)
        return Interval(products.min(), products.max())
    }

    public operator fun div(other: Interval): Interval {
        require(0.0 !in other) { "interval division by an interval containing zero" }
        return this * Interval(1.0 / other.high, 1.0 / other.low)
    }

    public operator fun unaryMinus(): Interval = Interval(-high, -low)

    public operator fun contains(value: Double): Boolean = value in low..high

    public fun intersects(other: Interval): Boolean = low <= other.high && other.low <= high

    public fun intersection(other: Interval): Interval? =
        if (intersects(other)) Interval(maxOf(low, other.low), minOf(high, other.high)) else null

    public fun hull(other: Interval): Interval = Interval(minOf(low, other.low), maxOf(high, other.high))

    public fun exp(): Interval = Interval(kotlin.math.exp(low), kotlin.math.exp(high))

    public fun log(): Interval {
        require(low > 0.0) { "interval log needs positive bounds" }
        return Interval(kotlin.math.ln(low), kotlin.math.ln(high))
    }

    public fun sqrt(): Interval {
        require(low >= 0.0) { "interval sqrt needs non-negative bounds" }
        return Interval(sqrt(low), sqrt(high))
    }

    public fun square(): Interval =
        when {
            low >= 0.0 -> Interval(low * low, high * high)
            high <= 0.0 -> Interval(high * high, low * low)
            else -> Interval(0.0, maxOf(low * low, high * high))
        }

    public fun sin(): Interval {
        if (width >= 2.0 * kotlin.math.PI) return Interval(-1.0, 1.0)
        var min = minOf(kotlin.math.sin(low), kotlin.math.sin(high))
        var max = maxOf(kotlin.math.sin(low), kotlin.math.sin(high))
        val peak = kotlin.math.PI / 2.0
        val trough = 3.0 * kotlin.math.PI / 2.0
        var k = kotlin.math.ceil((low - peak) / (2.0 * kotlin.math.PI))
        if (peak + k * 2.0 * kotlin.math.PI <= high) max = 1.0
        k = kotlin.math.ceil((low - trough) / (2.0 * kotlin.math.PI))
        if (trough + k * 2.0 * kotlin.math.PI <= high) min = -1.0
        return Interval(min, max)
    }

    public companion object {
        public fun point(value: Double): Interval = Interval(value, value)

        public fun around(
            center: Double,
            radius: Double,
        ): Interval = Interval(center - radius, center + radius)
    }
}

/** Numerical quadrature: trapezoid, Simpson, Gauss-Legendre, adaptive Simpson. */
public object Quadrature {
    public fun trapezoid(
        f: (Double) -> Double,
        a: Double,
        b: Double,
        steps: Int,
    ): Double {
        require(steps >= 1) { "steps must be >= 1" }
        val h = (b - a) / steps
        var sum = 0.5 * (f(a) + f(b))
        for (i in 1 until steps) sum += f(a + i * h)
        return sum * h
    }

    public fun simpson(
        f: (Double) -> Double,
        a: Double,
        b: Double,
        steps: Int,
    ): Double {
        require(steps >= 2 && steps % 2 == 0) { "simpson steps must be even" }
        val h = (b - a) / steps
        var sum = f(a) + f(b)
        for (i in 1 until steps) {
            sum += f(a + i * h) * if (i % 2 == 1) 4.0 else 2.0
        }
        return sum * h / 3.0
    }

    /** 5-point Gauss-Legendre (exact for polynomials up to degree 9). */
    public fun gaussLegendre5(
        f: (Double) -> Double,
        a: Double,
        b: Double,
    ): Double {
        val nodes =
            doubleArrayOf(
                0.0,
                -0.5384693101056831,
                0.5384693101056831,
                -0.9061798459386640,
                0.9061798459386640,
            )
        val weights =
            doubleArrayOf(
                0.5688888888888889,
                0.4786286704993665,
                0.4786286704993665,
                0.2369268850561891,
                0.2369268850561891,
            )
        val mid = (a + b) / 2.0
        val half = (b - a) / 2.0
        var sum = 0.0
        for (i in nodes.indices) sum += weights[i] * f(mid + half * nodes[i])
        return sum * half
    }

    public fun adaptiveSimpson(
        f: (Double) -> Double,
        a: Double,
        b: Double,
        tolerance: Double = 1e-12,
        maxDepth: Int = 20,
    ): Double {
        fun simpsonEstimate(
            from: Double,
            to: Double,
            fa: Double,
            fm: Double,
            fb: Double,
        ): Double = (to - from) / 6.0 * (fa + 4.0 * fm + fb)

        fun recurse(
            from: Double,
            to: Double,
            fa: Double,
            fm: Double,
            fb: Double,
            whole: Double,
            eps: Double,
            depth: Int,
        ): Double {
            val mid = (from + to) / 2.0
            val leftMid = (from + mid) / 2.0
            val rightMid = (mid + to) / 2.0
            val flm = f(leftMid)
            val frm = f(rightMid)
            val left = simpsonEstimate(from, mid, fa, flm, fm)
            val right = simpsonEstimate(mid, to, fm, frm, fb)
            val delta = left + right - whole
            if (depth <= 0 || abs(delta) <= 15.0 * eps) {
                return left + right + delta / 15.0
            }
            return recurse(from, mid, fa, flm, fm, left, eps / 2.0, depth - 1) +
                recurse(mid, to, fm, frm, fb, right, eps / 2.0, depth - 1)
        }
        val mid = (a + b) / 2.0
        val fa = f(a)
        val fm = f(mid)
        val fb = f(b)
        val whole = simpsonEstimate(a, b, fa, fm, fb)
        return recurse(a, b, fa, fm, fb, whole, tolerance, maxDepth)
    }

    /** Monte Carlo integration with a seeded RNG (reproducible). */
    public fun monteCarlo(
        f: (Double) -> Double,
        a: Double,
        b: Double,
        samples: Int,
        seed: Long = 42L,
    ): Double {
        require(samples >= 1) { "samples must be >= 1" }
        val rng = Xoshiro256(seed)
        var sum = 0.0
        repeat(samples) {
            sum += f(a + rng.nextDouble() * (b - a))
        }
        return (b - a) * sum / samples
    }
}

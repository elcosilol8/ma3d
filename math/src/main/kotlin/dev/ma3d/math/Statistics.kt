package dev.ma3d.math

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sqrt

/** Descriptive statistics over double samples. */
public object Statistics {
    public fun mean(values: DoubleArray): Double {
        require(values.isNotEmpty()) { "mean of empty data" }
        return values.sum() / values.size
    }

    public fun variance(
        values: DoubleArray,
        sample: Boolean = false,
    ): Double {
        require(values.size >= if (sample) 2 else 1) { "not enough data for variance" }
        val m = mean(values)
        var sum = 0.0
        for (v in values) sum += (v - m) * (v - m)
        return sum / (values.size - if (sample) 1 else 0)
    }

    public fun standardDeviation(
        values: DoubleArray,
        sample: Boolean = false,
    ): Double = sqrt(variance(values, sample))

    public fun median(values: DoubleArray): Double = percentile(values, 50.0)

    /** Linear-interpolation percentile, p in [0, 100]. */
    public fun percentile(
        values: DoubleArray,
        p: Double,
    ): Double {
        require(values.isNotEmpty()) { "percentile of empty data" }
        require(p in 0.0..100.0) { "percentile must be in [0, 100]" }
        val sorted = values.sortedArray()
        if (sorted.size == 1) return sorted[0]
        val rank = p / 100.0 * (sorted.size - 1)
        val low = kotlin.math.floor(rank).toInt()
        val high = minOf(low + 1, sorted.size - 1)
        val fraction = rank - low
        return sorted[low] + (sorted[high] - sorted[low]) * fraction
    }

    public fun quantile(
        values: DoubleArray,
        q: Double,
    ): Double = percentile(values, q * 100.0)

    public fun mode(values: DoubleArray): Double {
        require(values.isNotEmpty()) { "mode of empty data" }
        val counts = mutableMapOf<Double, Int>()
        for (v in values) counts[v] = (counts[v] ?: 0) + 1
        return counts.maxByOrNull { it.value }!!.key
    }

    public fun range(values: DoubleArray): Double {
        require(values.isNotEmpty()) { "range of empty data" }
        return values.max() - values.min()
    }

    public fun interquartileRange(values: DoubleArray): Double = percentile(values, 75.0) - percentile(values, 25.0)

    public fun skewness(values: DoubleArray): Double {
        val m = mean(values)
        val sd = standardDeviation(values)
        if (sd == 0.0) return 0.0
        var sum = 0.0
        for (v in values) sum += ((v - m) / sd).pow(3)
        return sum / values.size
    }

    public fun kurtosis(values: DoubleArray): Double {
        val m = mean(values)
        val sd = standardDeviation(values)
        if (sd == 0.0) return 0.0
        var sum = 0.0
        for (v in values) sum += ((v - m) / sd).pow(4)
        return sum / values.size - 3.0
    }

    public fun covariance(
        x: DoubleArray,
        y: DoubleArray,
        sample: Boolean = false,
    ): Double {
        require(x.size == y.size && x.isNotEmpty()) { "covariance needs matching non-empty data" }
        val mx = mean(x)
        val my = mean(y)
        var sum = 0.0
        for (i in x.indices) sum += (x[i] - mx) * (y[i] - my)
        return sum / (x.size - if (sample) 1 else 0)
    }

    public fun correlation(
        x: DoubleArray,
        y: DoubleArray,
    ): Double {
        val sx = standardDeviation(x)
        val sy = standardDeviation(y)
        if (sx == 0.0 || sy == 0.0) return 0.0
        return covariance(x, y) / (sx * sy)
    }

    /** Spearman rank correlation. */
    public fun spearmanCorrelation(
        x: DoubleArray,
        y: DoubleArray,
    ): Double {
        require(x.size == y.size) { "spearman needs matching data" }
        return correlation(ranks(x), ranks(y))
    }

    public fun ranks(values: DoubleArray): DoubleArray {
        val order = values.indices.sortedBy { values[it] }
        val result = DoubleArray(values.size)
        var i = 0
        while (i < order.size) {
            var j = i
            while (j + 1 < order.size && values[order[j + 1]] == values[order[i]]) j++
            val averageRank = (i + j) / 2.0 + 1.0
            for (k in i..j) result[order[k]] = averageRank
            i = j + 1
        }
        return result
    }

    public fun zScores(values: DoubleArray): DoubleArray {
        val m = mean(values)
        val sd = standardDeviation(values)
        if (sd == 0.0) return DoubleArray(values.size)
        return DoubleArray(values.size) { (values[it] - m) / sd }
    }

    public fun histogram(
        values: DoubleArray,
        binCount: Int,
    ): Pair<DoubleArray, IntArray> {
        require(values.isNotEmpty() && binCount >= 1) { "histogram needs data and bins" }
        val min = values.min()
        val max = values.max()
        val width = if (max == min) 1.0 else (max - min) / binCount
        val edges = DoubleArray(binCount + 1) { min + it * width }
        val counts = IntArray(binCount)
        for (v in values) {
            val bin = if (max == min) 0 else minOf(((v - min) / width).toInt(), binCount - 1)
            counts[bin]++
        }
        return edges to counts
    }

    public fun rootMeanSquare(values: DoubleArray): Double {
        require(values.isNotEmpty()) { "rms of empty data" }
        var sum = 0.0
        for (v in values) sum += v * v
        return sqrt(sum / values.size)
    }

    public fun geometricMean(values: DoubleArray): Double {
        require(values.isNotEmpty() && values.all { it > 0.0 }) { "geometric mean needs positive data" }
        var sum = 0.0
        for (v in values) sum += ln(v)
        return exp(sum / values.size)
    }

    public fun harmonicMean(values: DoubleArray): Double {
        require(values.isNotEmpty() && values.all { it != 0.0 }) { "harmonic mean needs non-zero data" }
        var sum = 0.0
        for (v in values) sum += 1.0 / v
        return values.size / sum
    }

    public fun weightedMean(
        values: DoubleArray,
        weights: DoubleArray,
    ): Double {
        require(values.size == weights.size && values.isNotEmpty()) { "weightedMean shape mismatch" }
        var numerator = 0.0
        var denominator = 0.0
        for (i in values.indices) {
            numerator += values[i] * weights[i]
            denominator += weights[i]
        }
        require(denominator != 0.0) { "weights sum to zero" }
        return numerator / denominator
    }

    public fun trimmedMean(
        values: DoubleArray,
        trimFraction: Double,
    ): Double {
        require(trimFraction in 0.0..0.5) { "trimFraction must be in [0, 0.5]" }
        val sorted = values.sortedArray()
        val trim = (sorted.size * trimFraction).toInt()
        val slice = sorted.copyOfRange(trim, sorted.size - trim)
        require(slice.isNotEmpty()) { "trimmed everything" }
        return mean(slice)
    }
}

/** Online mean/variance (Welford), numerically stable for streams. */
public class RunningStats {
    public var count: Long = 0L
        private set
    private var meanValue: Double = 0.0
    private var m2: Double = 0.0
    public var min: Double = Double.POSITIVE_INFINITY
        private set
    public var max: Double = Double.NEGATIVE_INFINITY
        private set

    public fun add(value: Double) {
        count++
        val delta = value - meanValue
        meanValue += delta / count
        val delta2 = value - meanValue
        m2 += delta * delta2
        min = minOf(min, value)
        max = maxOf(max, value)
    }

    public fun addAll(values: DoubleArray) {
        for (v in values) add(v)
    }

    public fun merge(other: RunningStats): RunningStats {
        val result = RunningStats()
        if (count == 0L) {
            result.count = other.count
            result.meanValue = other.meanValue
            result.m2 = other.m2
            result.min = other.min
            result.max = other.max
            return result
        }
        if (other.count == 0L) {
            result.count = count
            result.meanValue = meanValue
            result.m2 = m2
            result.min = min
            result.max = max
            return result
        }
        val total = count + other.count
        val delta = other.meanValue - meanValue
        result.count = total
        result.meanValue = meanValue + delta * other.count / total
        result.m2 = m2 + other.m2 + delta * delta * count * other.count / total
        result.min = minOf(min, other.min)
        result.max = maxOf(max, other.max)
        return result
    }

    public val mean: Double get() = if (count == 0L) 0.0 else meanValue
    public val variance: Double get() = if (count == 0L) 0.0 else m2 / count
    public val sampleVariance: Double get() = if (count < 2) 0.0 else m2 / (count - 1)
    public val standardDeviation: Double get() = sqrt(variance)
}

/** Special functions: gamma, beta, erf and friends (Lanczos / series / continued fractions). */
public object SpecialFunctions {
    private val LANCZOS: DoubleArray =
        doubleArrayOf(
            0.99999999999980993,
            676.5203681218851,
            -1259.1392167224028,
            771.32342877765313,
            -176.61502916214059,
            12.507343278686905,
            -0.13857109526572012,
            9.9843695780195716e-6,
            1.5056327351493116e-7,
        )

    public fun logGamma(x: Double): Double {
        require(x > 0.0) { "logGamma needs x > 0" }
        if (x < 0.5) {
            return ln(PI) - ln(kotlin.math.sin(PI * x)) - logGamma(1.0 - x)
        }
        val z = x - 1.0
        var sum = LANCZOS[0]
        for (i in 1 until LANCZOS.size) {
            sum += LANCZOS[i] / (z + i)
        }
        val t = z + 7.5
        return 0.5 * ln(2.0 * PI) + (z + 0.5) * ln(t) - t + ln(sum)
    }

    public fun gamma(x: Double): Double = exp(logGamma(x))

    public fun beta(
        a: Double,
        b: Double,
    ): Double = exp(logGamma(a) + logGamma(b) - logGamma(a + b))

    /** Regularized lower incomplete gamma P(a, x). */
    public fun incompleteGammaP(
        a: Double,
        x: Double,
    ): Double {
        require(a > 0.0 && x >= 0.0) { "incompleteGammaP needs a > 0, x >= 0" }
        if (x == 0.0) return 0.0
        return if (x < a + 1.0) {
            var sum = 1.0 / a
            var term = sum
            var n = 1
            while (n < 1000) {
                term *= x / (a + n)
                sum += term
                if (abs(term) < abs(sum) * 1e-15) break
                n++
            }
            sum * exp(-x + a * ln(x) - logGamma(a))
        } else {
            1.0 - incompleteGammaQContinued(a, x)
        }
    }

    public fun incompleteGammaQ(
        a: Double,
        x: Double,
    ): Double = 1.0 - incompleteGammaP(a, x)

    private fun incompleteGammaQContinued(
        a: Double,
        x: Double,
    ): Double {
        val tiny = 1e-300
        var b = x + 1.0 - a
        var c = 1.0 / tiny
        var d = 1.0 / b
        var h = d
        for (i in 1..1000) {
            val an = -i * (i - a)
            b += 2.0
            d = an * d + b
            if (abs(d) < tiny) d = tiny
            c = b + an / c
            if (abs(c) < tiny) c = tiny
            d = 1.0 / d
            val delta = d * c
            h *= delta
            if (abs(delta - 1.0) < 1e-15) break
        }
        return exp(-x + a * ln(x) - logGamma(a)) * h
    }

    /** Regularized incomplete beta I(x; a, b) via continued fraction. */
    public fun incompleteBeta(
        x: Double,
        a: Double,
        b: Double,
    ): Double {
        require(x in 0.0..1.0 && a > 0.0 && b > 0.0) { "incompleteBeta domain error" }
        if (x == 0.0 || x == 1.0) return x
        val front =
            exp(
                logGamma(a + b) - logGamma(a) - logGamma(b) +
                    a * ln(x) + b * ln(1.0 - x),
            )
        return if (x < (a + 1.0) / (a + b + 2.0)) {
            front * betaContinuedFraction(x, a, b) / a
        } else {
            1.0 - front * betaContinuedFraction(1.0 - x, b, a) / b
        }
    }

    private fun betaContinuedFraction(
        x: Double,
        a: Double,
        b: Double,
    ): Double {
        val tiny = 1e-300
        val qab = a + b
        val qap = a + 1.0
        val qam = a - 1.0
        var c = 1.0
        var d = 1.0 - qab * x / qap
        if (abs(d) < tiny) d = tiny
        d = 1.0 / d
        var h = d
        for (m in 1..500) {
            val m2 = 2 * m
            var aa = m * (b - m) * x / ((qam + m2) * (a + m2))
            d = 1.0 + aa * d
            if (abs(d) < tiny) d = tiny
            c = 1.0 + aa / c
            if (abs(c) < tiny) c = tiny
            d = 1.0 / d
            h *= d * c
            aa = -(a + m) * (qab + m) * x / ((a + m2) * (qap + m2))
            d = 1.0 + aa * d
            if (abs(d) < tiny) d = tiny
            c = 1.0 + aa / c
            if (abs(c) < tiny) c = tiny
            d = 1.0 / d
            val delta = d * c
            h *= delta
            if (abs(delta - 1.0) < 3e-15) break
        }
        return h
    }

    /** Error function via the regularized incomplete gamma: erf(x) = sign(x) P(1/2, x^2). */
    public fun erf(x: Double): Double {
        if (x == 0.0) return 0.0
        val sign = if (x < 0.0) -1.0 else 1.0
        return sign * incompleteGammaP(0.5, x * x)
    }

    public fun erfc(x: Double): Double = if (x < 0.0) 1.0 + incompleteGammaP(0.5, x * x) else incompleteGammaQ(0.5, x * x)

    /** Inverse error function by Newton iteration on [erf]. */
    public fun inverseErf(y: Double): Double {
        require(y > -1.0 && y < 1.0) { "inverseErf domain is (-1, 1)" }
        var x = y
        for (iteration in 0 until 50) {
            val error = erf(x) - y
            val derivative = 2.0 / sqrt(PI) * exp(-x * x)
            val step = error / derivative
            x -= step
            if (abs(step) < 1e-14) break
        }
        return x
    }
}

/** Probability distributions with pdf/cdf/quantile and deterministic sampling. */
public object Distributions {
    public fun normalPdf(
        x: Double,
        mean: Double = 0.0,
        sigma: Double = 1.0,
    ): Double {
        require(sigma > 0.0) { "sigma must be positive" }
        val z = (x - mean) / sigma
        return exp(-0.5 * z * z) / (sigma * sqrt(2.0 * PI))
    }

    public fun normalCdf(
        x: Double,
        mean: Double = 0.0,
        sigma: Double = 1.0,
    ): Double {
        require(sigma > 0.0) { "sigma must be positive" }
        return 0.5 * (1.0 + SpecialFunctions.erf((x - mean) / (sigma * sqrt(2.0))))
    }

    /** Acklam's rational approximation to the inverse normal CDF. */
    public fun normalQuantile(
        p: Double,
        mean: Double = 0.0,
        sigma: Double = 1.0,
    ): Double {
        require(p > 0.0 && p < 1.0) { "p must be in (0, 1)" }
        val a =
            doubleArrayOf(
                -3.969683028665376e+01,
                2.209460984245205e+02,
                -2.759285104469687e+02,
                1.383577518672690e+02,
                -3.066479806614716e+01,
                2.506628277459239e+00,
            )
        val b =
            doubleArrayOf(
                -5.447609879822406e+01,
                1.615858368580409e+02,
                -1.556989798598866e+02,
                6.680131188771972e+01,
                -1.328068155288572e+01,
            )
        val c =
            doubleArrayOf(
                -7.784894002430293e-03,
                -3.223964580411365e-01,
                -2.400758277161838e+00,
                -2.549732539343734e+00,
                4.374664141464968e+00,
                2.938163982698783e+00,
            )
        val d =
            doubleArrayOf(
                7.784695709041462e-03,
                3.224671290700398e-01,
                2.445134137142996e+00,
                3.754408661907416e+00,
            )
        val pLow = 0.02425
        val pHigh = 1.0 - pLow
        val z =
            when {
                p < pLow -> {
                    val q = sqrt(-2.0 * ln(p))
                    (((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5]) /
                        ((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + 1.0)
                }
                p <= pHigh -> {
                    val q = p - 0.5
                    val r = q * q
                    (((((a[0] * r + a[1]) * r + a[2]) * r + a[3]) * r + a[4]) * r + a[5]) * q /
                        (((((b[0] * r + b[1]) * r + b[2]) * r + b[3]) * r + b[4]) * r + 1.0)
                }
                else -> {
                    val q = sqrt(-2.0 * ln(1.0 - p))
                    -(((((c[0] * q + c[1]) * q + c[2]) * q + c[3]) * q + c[4]) * q + c[5]) /
                        ((((d[0] * q + d[1]) * q + d[2]) * q + d[3]) * q + 1.0)
                }
            }
        return mean + sigma * z
    }

    public fun uniformPdf(
        x: Double,
        min: Double,
        max: Double,
    ): Double {
        require(max > min) { "max must be > min" }
        return if (x in min..max) 1.0 / (max - min) else 0.0
    }

    public fun uniformCdf(
        x: Double,
        min: Double,
        max: Double,
    ): Double {
        require(max > min) { "max must be > min" }
        return ((x - min) / (max - min)).coerceIn(0.0, 1.0)
    }

    public fun exponentialPdf(
        x: Double,
        lambda: Double,
    ): Double {
        require(lambda > 0.0) { "lambda must be positive" }
        return if (x < 0.0) 0.0 else lambda * exp(-lambda * x)
    }

    public fun exponentialCdf(
        x: Double,
        lambda: Double,
    ): Double {
        require(lambda > 0.0) { "lambda must be positive" }
        return if (x < 0.0) 0.0 else 1.0 - exp(-lambda * x)
    }

    public fun exponentialQuantile(
        p: Double,
        lambda: Double,
    ): Double {
        require(p in 0.0..1.0 && lambda > 0.0) { "domain error" }
        return -ln(1.0 - p) / lambda
    }

    public fun poissonPmf(
        k: Int,
        lambda: Double,
    ): Double {
        require(k >= 0 && lambda > 0.0) { "domain error" }
        return exp(k * ln(lambda) - lambda - SpecialFunctions.logGamma(k + 1.0))
    }

    public fun poissonCdf(
        k: Int,
        lambda: Double,
    ): Double {
        require(lambda > 0.0) { "lambda must be positive" }
        if (k < 0) return 0.0
        return SpecialFunctions.incompleteGammaQ(k + 1.0, lambda)
    }

    public fun binomialPmf(
        k: Int,
        n: Int,
        p: Double,
    ): Double {
        require(n >= 0 && p in 0.0..1.0) { "domain error" }
        if (k < 0 || k > n) return 0.0
        return exp(
            SpecialFunctions.logGamma(n + 1.0) - SpecialFunctions.logGamma(k + 1.0) -
                SpecialFunctions.logGamma(n - k + 1.0) + k * ln(p) + (n - k) * ln(1.0 - p),
        )
    }

    public fun binomialCdf(
        k: Int,
        n: Int,
        p: Double,
    ): Double {
        require(n >= 0 && p in 0.0..1.0) { "domain error" }
        if (k < 0) return 0.0
        if (k >= n) return 1.0
        return SpecialFunctions.incompleteBeta(1.0 - p, (n - k).toDouble(), (k + 1).toDouble())
    }

    public fun logNormalPdf(
        x: Double,
        mu: Double,
        sigma: Double,
    ): Double {
        require(sigma > 0.0) { "sigma must be positive" }
        if (x <= 0.0) return 0.0
        val z = (ln(x) - mu) / sigma
        return exp(-0.5 * z * z) / (x * sigma * sqrt(2.0 * PI))
    }

    public fun logNormalCdf(
        x: Double,
        mu: Double,
        sigma: Double,
    ): Double {
        if (x <= 0.0) return 0.0
        return normalCdf(ln(x), mu, sigma)
    }

    public fun weibullPdf(
        x: Double,
        shape: Double,
        scale: Double,
    ): Double {
        require(shape > 0.0 && scale > 0.0) { "shape/scale must be positive" }
        if (x < 0.0) return 0.0
        val ratio = x / scale
        return (shape / scale) * ratio.pow(shape - 1.0) * exp(-ratio.pow(shape))
    }

    public fun weibullCdf(
        x: Double,
        shape: Double,
        scale: Double,
    ): Double {
        require(shape > 0.0 && scale > 0.0) { "shape/scale must be positive" }
        if (x < 0.0) return 0.0
        return 1.0 - exp(-(x / scale).pow(shape))
    }

    public fun gammaPdf(
        x: Double,
        shape: Double,
        scale: Double,
    ): Double {
        require(shape > 0.0 && scale > 0.0) { "shape/scale must be positive" }
        if (x <= 0.0) return 0.0
        return exp(
            (shape - 1.0) * ln(x) - x / scale -
                SpecialFunctions.logGamma(shape) - shape * ln(scale),
        )
    }

    public fun gammaCdf(
        x: Double,
        shape: Double,
        scale: Double,
    ): Double {
        require(shape > 0.0 && scale > 0.0) { "shape/scale must be positive" }
        if (x <= 0.0) return 0.0
        return SpecialFunctions.incompleteGammaP(shape, x / scale)
    }

    public fun betaPdf(
        x: Double,
        alpha: Double,
        beta: Double,
    ): Double {
        require(alpha > 0.0 && beta > 0.0) { "alpha/beta must be positive" }
        if (x <= 0.0 || x >= 1.0) return 0.0
        return exp(
            (alpha - 1.0) * ln(x) + (beta - 1.0) * ln(1.0 - x) -
                ln(SpecialFunctions.beta(alpha, beta)),
        )
    }

    public fun betaCdf(
        x: Double,
        alpha: Double,
        beta: Double,
    ): Double = SpecialFunctions.incompleteBeta(x.coerceIn(0.0, 1.0), alpha, beta)

    public fun chiSquarePdf(
        x: Double,
        degreesOfFreedom: Double,
    ): Double = gammaPdf(x, degreesOfFreedom / 2.0, 2.0)

    public fun chiSquareCdf(
        x: Double,
        degreesOfFreedom: Double,
    ): Double = gammaCdf(x, degreesOfFreedom / 2.0, 2.0)

    public fun studentTPdf(
        x: Double,
        degreesOfFreedom: Double,
    ): Double {
        require(degreesOfFreedom > 0.0) { "df must be positive" }
        val nu = degreesOfFreedom
        return exp(
            SpecialFunctions.logGamma((nu + 1.0) / 2.0) - SpecialFunctions.logGamma(nu / 2.0),
        ) / (sqrt(nu * PI) * (1.0 + x * x / nu).pow((nu + 1.0) / 2.0))
    }

    public fun studentTCdf(
        x: Double,
        degreesOfFreedom: Double,
    ): Double {
        require(degreesOfFreedom > 0.0) { "df must be positive" }
        val nu = degreesOfFreedom
        val t = nu / (nu + x * x)
        val ib = SpecialFunctions.incompleteBeta(t, nu / 2.0, 0.5)
        return if (x >= 0.0) 1.0 - 0.5 * ib else 0.5 * ib
    }

    /** Weighted discrete sampling from a probability table (normalized internally). */
    public fun sampleCategorical(
        rng: RandomSource,
        weights: DoubleArray,
    ): Int {
        require(weights.isNotEmpty() && weights.all { it >= 0.0 }) { "weights must be non-negative" }
        val total = weights.sum()
        require(total > 0.0) { "weights must not all be zero" }
        var target = rng.nextDouble() * total
        for (i in weights.indices) {
            target -= weights[i]
            if (target < 0.0) return i
        }
        return weights.size - 1
    }

    public fun samplePoisson(
        rng: RandomSource,
        lambda: Double,
    ): Int {
        require(lambda > 0.0) { "lambda must be positive" }
        if (lambda < 30.0) {
            val limit = exp(-lambda)
            var k = 0
            var product = 1.0
            do {
                k++
                product *= rng.nextDouble()
            } while (product > limit)
            return k - 1
        }
        return maxOf(0, kotlin.math.round(lambda + sqrt(lambda) * rng.nextGaussian()).toInt())
    }

    public fun sampleExponential(
        rng: RandomSource,
        lambda: Double,
    ): Double = exponentialQuantile(rng.nextDouble(), lambda)
}

/** Least-squares regression: linear, polynomial, exponential, power. */
public object Regression {
    public data class LinearFit(
        public val slope: Double,
        public val intercept: Double,
        public val rSquared: Double,
    ) {
        public fun predict(x: Double): Double = slope * x + intercept
    }

    public fun linear(
        x: DoubleArray,
        y: DoubleArray,
    ): LinearFit {
        require(x.size == y.size && x.size >= 2) { "linear regression needs matching data" }
        val mx = Statistics.mean(x)
        val my = Statistics.mean(y)
        var numerator = 0.0
        var denominator = 0.0
        for (i in x.indices) {
            numerator += (x[i] - mx) * (y[i] - my)
            denominator += (x[i] - mx) * (x[i] - mx)
        }
        require(denominator != 0.0) { "all x values are identical" }
        val slope = numerator / denominator
        val intercept = my - slope * mx
        var ssRes = 0.0
        var ssTot = 0.0
        for (i in x.indices) {
            val predicted = slope * x[i] + intercept
            ssRes += (y[i] - predicted) * (y[i] - predicted)
            ssTot += (y[i] - my) * (y[i] - my)
        }
        val r2 = if (ssTot == 0.0) 1.0 else 1.0 - ssRes / ssTot
        return LinearFit(slope, intercept, r2)
    }

    /** Polynomial coefficients in ascending order (constant first). */
    public fun polynomial(
        x: DoubleArray,
        y: DoubleArray,
        degree: Int,
    ): DoubleArray {
        require(x.size == y.size && x.size > degree) { "not enough data for polynomial fit" }
        val design =
            Matrix.ofRows(
                x.map { value ->
                    DoubleArray(degree + 1) { power -> value.pow(power) }
                },
            )
        val solution = design.leastSquares(VectorN.fromArray(y))
        return solution.toDoubleArray()
    }

    public fun evaluatePolynomial(
        coefficients: DoubleArray,
        x: Double,
    ): Double {
        var result = 0.0
        for (i in coefficients.size - 1 downTo 0) {
            result = result * x + coefficients[i]
        }
        return result
    }

    /** Fits y = a * exp(b * x) by log-linearization; returns (a, b). */
    public fun exponential(
        x: DoubleArray,
        y: DoubleArray,
    ): Pair<Double, Double> {
        require(y.all { it > 0.0 }) { "exponential fit needs positive y" }
        val fit = linear(x, DoubleArray(y.size) { ln(y[it]) })
        return exp(fit.intercept) to fit.slope
    }

    /** Fits y = a * x^b by log-log linearization; returns (a, b). */
    public fun power(
        x: DoubleArray,
        y: DoubleArray,
    ): Pair<Double, Double> {
        require(x.all { it > 0.0 } && y.all { it > 0.0 }) { "power fit needs positive data" }
        val fit =
            linear(
                DoubleArray(x.size) { ln(x[it]) },
                DoubleArray(y.size) { ln(y[it]) },
            )
        return exp(fit.intercept) to fit.slope
    }

    /** Theil-Sen robust slope estimator (median of pairwise slopes). */
    public fun theilSen(
        x: DoubleArray,
        y: DoubleArray,
    ): LinearFit {
        require(x.size == y.size && x.size >= 2) { "theilSen needs matching data" }
        val slopes = mutableListOf<Double>()
        for (i in x.indices) {
            for (j in i + 1 until x.size) {
                if (x[j] != x[i]) slopes.add((y[j] - y[i]) / (x[j] - x[i]))
            }
        }
        require(slopes.isNotEmpty()) { "all x values are identical" }
        val slope = Statistics.median(slopes.toDoubleArray())
        val intercepts = DoubleArray(x.size) { y[it] - slope * x[it] }
        val intercept = Statistics.median(intercepts)
        return LinearFit(slope, intercept, Double.NaN)
    }
}

package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

// Statistical inference on top of Statistics/Distributions: hypothesis
// tests, confidence intervals, ANOVA, kernel density estimation, bootstrap
// and PCA. The audience is balance/telemetry analysis ("is this win-rate
// change real?") inside the engine's own tooling.

/** Outcome of a hypothesis test. */
public class TestResult(
    public val statistic: Double,
    public val degreesOfFreedom: Double,
    public val pValue: Double,
) {
    /** Significant at the given alpha (default 5%). */
    public fun isSignificant(alpha: Double = 0.05): Boolean = pValue < alpha
}

public object HypothesisTests {
    /** One-sample t-test: is the mean different from [mu0]? (two-sided) */
    public fun oneSampleT(
        values: DoubleArray,
        mu0: Double,
    ): TestResult {
        require(values.size >= 2) { "t-test needs at least 2 values" }
        val mean = Statistics.mean(values)
        val stdDev = sqrt(Statistics.variance(values, sample = true))
        require(stdDev > 0.0) { "values have zero variance" }
        val t = (mean - mu0) / (stdDev / sqrt(values.size.toDouble()))
        val df = (values.size - 1).toDouble()
        val p = 2.0 * (1.0 - Distributions.studentTCdf(abs(t), df))
        return TestResult(t, df, p.coerceIn(0.0, 1.0))
    }

    /** Welch's two-sample t-test (unequal variances), two-sided. */
    public fun welchT(
        a: DoubleArray,
        b: DoubleArray,
    ): TestResult {
        require(a.size >= 2 && b.size >= 2) { "t-test needs at least 2 values per sample" }
        val meanA = Statistics.mean(a)
        val meanB = Statistics.mean(b)
        val varA = Statistics.variance(a, sample = true)
        val varB = Statistics.variance(b, sample = true)
        val seSquared = varA / a.size + varB / b.size
        require(seSquared > 0.0) { "samples have zero variance" }
        val t = (meanA - meanB) / sqrt(seSquared)
        val df =
            seSquared * seSquared /
                (
                    (varA / a.size).let { it * it } / (a.size - 1) +
                        (varB / b.size).let { it * it } / (b.size - 1)
                )
        val p = 2.0 * (1.0 - Distributions.studentTCdf(abs(t), df))
        return TestResult(t, df, p.coerceIn(0.0, 1.0))
    }

    /** Chi-square goodness-of-fit against expected counts. */
    public fun chiSquareGoodnessOfFit(
        observed: DoubleArray,
        expected: DoubleArray,
    ): TestResult {
        require(observed.size == expected.size && observed.size >= 2) { "size mismatch" }
        var statistic = 0.0
        for (i in observed.indices) {
            require(expected[i] > 0.0) { "expected counts must be > 0" }
            val diff = observed[i] - expected[i]
            statistic += diff * diff / expected[i]
        }
        val df = (observed.size - 1).toDouble()
        val p = 1.0 - Distributions.chiSquareCdf(statistic, df)
        return TestResult(statistic, df, p.coerceIn(0.0, 1.0))
    }

    /**
     * Chi-square test of independence on a contingency table
     * (rows x columns of observed counts).
     */
    public fun chiSquareIndependence(table: Array<DoubleArray>): TestResult {
        require(table.size >= 2) { "table needs at least 2 rows" }
        val rows = table.size
        val cols = table[0].size
        require(cols >= 2) { "table needs at least 2 columns" }
        val rowTotals = DoubleArray(rows) { table[it].sum() }
        val colTotals = DoubleArray(cols) { j -> table.sumOf { it[j] } }
        val total = rowTotals.sum()
        require(total > 0.0) { "table is empty" }
        var statistic = 0.0
        for (i in 0 until rows) {
            require(table[i].size == cols) { "table must be rectangular" }
            for (j in 0 until cols) {
                val expected = rowTotals[i] * colTotals[j] / total
                require(expected > 0.0) { "degenerate row/column in table" }
                val diff = table[i][j] - expected
                statistic += diff * diff / expected
            }
        }
        val df = ((rows - 1) * (cols - 1)).toDouble()
        val p = 1.0 - Distributions.chiSquareCdf(statistic, df)
        return TestResult(statistic, df, p.coerceIn(0.0, 1.0))
    }

    /** Two-proportion z-test (e.g. conversion rates), two-sided. */
    public fun twoProportionZ(
        successesA: Int,
        trialsA: Int,
        successesB: Int,
        trialsB: Int,
    ): TestResult {
        require(trialsA > 0 && trialsB > 0) { "trials must be > 0" }
        require(successesA in 0..trialsA && successesB in 0..trialsB) { "successes out of range" }
        val pA = successesA.toDouble() / trialsA
        val pB = successesB.toDouble() / trialsB
        val pooled = (successesA + successesB).toDouble() / (trialsA + trialsB)
        val se = sqrt(pooled * (1.0 - pooled) * (1.0 / trialsA + 1.0 / trialsB))
        require(se > 0.0) { "degenerate proportions" }
        val z = (pA - pB) / se
        val p = 2.0 * (1.0 - Distributions.normalCdf(abs(z), 0.0, 1.0))
        return TestResult(z, Double.POSITIVE_INFINITY, p.coerceIn(0.0, 1.0))
    }

    /**
     * Mann-Whitney U test (rank-based, no normality assumption) with normal
     * approximation and tie correction. Statistic is U for sample A.
     */
    public fun mannWhitneyU(
        a: DoubleArray,
        b: DoubleArray,
    ): TestResult {
        require(a.isNotEmpty() && b.isNotEmpty()) { "samples must not be empty" }
        val combined = (a.toList() + b.toList()).toDoubleArray()
        val ranks = Statistics.ranks(combined)
        var rankSumA = 0.0
        for (i in a.indices) rankSumA += ranks[i]
        val nA = a.size.toDouble()
        val nB = b.size.toDouble()
        val uA = rankSumA - nA * (nA + 1.0) / 2.0
        val meanU = nA * nB / 2.0
        // Tie correction.
        val sorted = combined.sortedArray()
        var tieTerm = 0.0
        var i = 0
        while (i < sorted.size) {
            var j = i
            while (j < sorted.size && sorted[j] == sorted[i]) j++
            val tieSize = (j - i).toDouble()
            if (tieSize > 1.0) tieTerm += tieSize * tieSize * tieSize - tieSize
            i = j
        }
        val n = nA + nB
        val varianceU = nA * nB / 12.0 * ((n + 1.0) - tieTerm / (n * (n - 1.0)))
        require(varianceU > 0.0) { "degenerate samples" }
        val z = (uA - meanU) / sqrt(varianceU)
        val p = 2.0 * (1.0 - Distributions.normalCdf(abs(z), 0.0, 1.0))
        return TestResult(uA, Double.POSITIVE_INFINITY, p.coerceIn(0.0, 1.0))
    }

    /** One-way ANOVA across groups; statistic is the F ratio. */
    public fun oneWayAnova(groups: List<DoubleArray>): TestResult {
        require(groups.size >= 2) { "ANOVA needs at least 2 groups" }
        var totalCount = 0
        var totalSum = 0.0
        for (group in groups) {
            require(group.isNotEmpty()) { "groups must not be empty" }
            totalCount += group.size
            totalSum += group.sum()
        }
        require(totalCount > groups.size) { "not enough observations" }
        val grandMean = totalSum / totalCount
        var betweenSs = 0.0
        var withinSs = 0.0
        for (group in groups) {
            val mean = Statistics.mean(group)
            betweenSs += group.size * (mean - grandMean) * (mean - grandMean)
            for (value in group) withinSs += (value - mean) * (value - mean)
        }
        val dfBetween = (groups.size - 1).toDouble()
        val dfWithin = (totalCount - groups.size).toDouble()
        require(withinSs > 0.0) { "zero within-group variance" }
        val f = (betweenSs / dfBetween) / (withinSs / dfWithin)
        val p = 1.0 - fCdf(f, dfBetween, dfWithin)
        return TestResult(f, dfBetween, p.coerceIn(0.0, 1.0))
    }

    /** F-distribution CDF via the regularized incomplete beta. */
    public fun fCdf(
        f: Double,
        df1: Double,
        df2: Double,
    ): Double {
        require(df1 > 0.0 && df2 > 0.0) { "degrees of freedom must be > 0" }
        if (f <= 0.0) return 0.0
        val x = df1 * f / (df1 * f + df2)
        return SpecialFunctions.incompleteBeta(x, df1 / 2.0, df2 / 2.0)
    }
}

/** Confidence interval [low, high] at a stated level. */
public data class ConfidenceInterval(
    public val low: Double,
    public val high: Double,
    public val level: Double,
) {
    public fun width(): Double = high - low

    public fun contains(value: Double): Boolean = value in low..high
}

public object ConfidenceIntervals {
    /** t-interval for a mean. */
    public fun meanInterval(
        values: DoubleArray,
        level: Double = 0.95,
    ): ConfidenceInterval {
        require(values.size >= 2) { "need at least 2 values" }
        require(level in 0.0..1.0) { "level must be in (0,1)" }
        val mean = Statistics.mean(values)
        val stdDev = sqrt(Statistics.variance(values, sample = true))
        val df = (values.size - 1).toDouble()
        val critical = studentTQuantile(0.5 + level / 2.0, df)
        val margin = critical * stdDev / sqrt(values.size.toDouble())
        return ConfidenceInterval(mean - margin, mean + margin, level)
    }

    /** Wilson score interval for a binomial proportion (well-behaved at 0/1). */
    public fun proportionInterval(
        successes: Int,
        trials: Int,
        level: Double = 0.95,
    ): ConfidenceInterval {
        require(trials > 0) { "trials must be > 0" }
        require(successes in 0..trials) { "successes out of range" }
        val z = Distributions.normalQuantile(0.5 + level / 2.0, 0.0, 1.0)
        val p = successes.toDouble() / trials
        val denominator = 1.0 + z * z / trials
        val center = (p + z * z / (2.0 * trials)) / denominator
        val margin =
            z * sqrt(p * (1.0 - p) / trials + z * z / (4.0 * trials * trials)) / denominator
        return ConfidenceInterval(
            max(0.0, center - margin),
            minOf(1.0, center + margin),
            level,
        )
    }

    /** Student-t quantile by bisection on the CDF (monotone, robust). */
    public fun studentTQuantile(
        probability: Double,
        degreesOfFreedom: Double,
    ): Double {
        require(probability in 0.0..1.0) { "probability must be in (0,1)" }
        require(degreesOfFreedom > 0.0) { "df must be > 0" }
        if (probability == 0.5) return 0.0
        if (probability < 0.5) return -studentTQuantile(1.0 - probability, degreesOfFreedom)
        var low = 0.0
        var high = 1.0
        while (Distributions.studentTCdf(high, degreesOfFreedom) < probability) {
            high *= 2.0
            require(high < 1e7) { "quantile search diverged" }
        }
        repeat(100) {
            val mid = (low + high) / 2.0
            if (Distributions.studentTCdf(mid, degreesOfFreedom) < probability) low = mid else high = mid
        }
        return (low + high) / 2.0
    }

    /**
     * Bootstrap percentile interval for an arbitrary statistic, seeded for
     * reproducibility. [statistic] receives each resample.
     */
    public fun bootstrapInterval(
        values: DoubleArray,
        level: Double = 0.95,
        resamples: Int = 2000,
        seed: Long = 42L,
        statistic: (DoubleArray) -> Double = { Statistics.mean(it) },
    ): ConfidenceInterval {
        require(values.isNotEmpty()) { "values must not be empty" }
        require(resamples >= 100) { "resamples must be >= 100" }
        val rng = SplitMix64(seed)
        val estimates = DoubleArray(resamples)
        val sample = DoubleArray(values.size)
        for (r in 0 until resamples) {
            for (i in sample.indices) {
                sample[i] = values[rng.nextInt(values.size)]
            }
            estimates[r] = statistic(sample)
        }
        estimates.sort()
        val alpha = 1.0 - level
        val lowIndex = (alpha / 2.0 * resamples).toInt().coerceIn(0, resamples - 1)
        val highIndex = ((1.0 - alpha / 2.0) * resamples).toInt().coerceIn(0, resamples - 1)
        return ConfidenceInterval(estimates[lowIndex], estimates[highIndex], level)
    }
}

/**
 * Gaussian kernel density estimate with Silverman bandwidth by default.
 * Evaluate with [densityAt]; integrate numerically over a grid if needed.
 */
public class KernelDensity(
    values: DoubleArray,
    bandwidthOverride: Double? = null,
) {
    private val data: DoubleArray = values.copyOf()

    public val bandwidth: Double

    init {
        require(values.isNotEmpty()) { "values must not be empty" }
        bandwidth =
            bandwidthOverride ?: run {
                val stdDev = Statistics.standardDeviation(values, sample = true)
                val iqr = Statistics.interquartileRange(values)
                val scale = minOf(stdDev, if (iqr > 0.0) iqr / 1.34 else stdDev)
                val h = 0.9 * scale * values.size.toDouble().let { exp(-0.2 * ln(it)) }
                if (h > 0.0) h else 1.0
            }
        require(this.bandwidth > 0.0) { "bandwidth must be > 0" }
    }

    public fun densityAt(x: Double): Double {
        var sum = 0.0
        for (value in data) {
            val u = (x - value) / bandwidth
            sum += exp(-0.5 * u * u)
        }
        return sum / (data.size * bandwidth * sqrt(2.0 * kotlin.math.PI))
    }

    /** Density evaluated on an even grid over [from, to] with [points] samples. */
    public fun densityGrid(
        from: Double,
        to: Double,
        points: Int,
    ): DoubleArray {
        require(points >= 2 && from < to) { "invalid grid" }
        return DoubleArray(points) { i ->
            densityAt(from + (to - from) * i / (points - 1))
        }
    }
}

/** Principal component analysis result. */
public class PcaResult(
    /** Eigenvalues of the covariance matrix, descending. */
    public val eigenvalues: DoubleArray,
    /** Principal axes as rows, aligned with [eigenvalues]. */
    public val components: Array<DoubleArray>,
    public val mean: DoubleArray,
) {
    /** Fraction of total variance per component. */
    public fun explainedVarianceRatio(): DoubleArray {
        val total = eigenvalues.sum()
        return if (total <= 0.0) {
            DoubleArray(eigenvalues.size)
        } else {
            DoubleArray(eigenvalues.size) { eigenvalues[it] / total }
        }
    }

    /** Projects one observation onto the first [dimensions] components. */
    public fun project(
        observation: DoubleArray,
        dimensions: Int,
    ): DoubleArray {
        require(observation.size == mean.size) { "observation size mismatch" }
        require(dimensions in 1..components.size) { "dimensions out of range" }
        return DoubleArray(dimensions) { component ->
            var sum = 0.0
            for (j in observation.indices) {
                sum += (observation[j] - mean[j]) * components[component][j]
            }
            sum
        }
    }
}

public object Pca {
    /**
     * PCA of row-major observations via covariance eigendecomposition
     * (Matrix.symmetricEigen). Deterministic sign convention: the largest
     * absolute loading of each component is positive.
     */
    public fun analyze(observations: Array<DoubleArray>): PcaResult {
        require(observations.size >= 2) { "need at least 2 observations" }
        val dimensions = observations[0].size
        require(dimensions > 0) { "observations must have dimensions" }
        for (row in observations) require(row.size == dimensions) { "ragged observations" }
        val mean = DoubleArray(dimensions) { j -> observations.sumOf { it[j] } / observations.size }
        val covariance = Array(dimensions) { DoubleArray(dimensions) }
        for (row in observations) {
            for (i in 0 until dimensions) {
                for (j in 0 until dimensions) {
                    covariance[i][j] += (row[i] - mean[i]) * (row[j] - mean[j])
                }
            }
        }
        for (i in 0 until dimensions) {
            for (j in 0 until dimensions) {
                covariance[i][j] /= (observations.size - 1)
            }
        }
        val matrix = Matrix.ofRows(covariance.toList())
        val eigen = matrix.symmetricEigen()
        // Eigenvalues may be in any order; eigenvector columns align with them.
        val order = (0 until dimensions).sortedByDescending { eigen.values[it] }
        val eigenvalues = DoubleArray(dimensions) { max(0.0, eigen.values[order[it]]) }
        val components =
            Array(dimensions) { component ->
                val column = order[component]
                val vector = DoubleArray(dimensions) { row -> eigen.vectors[row, column] }
                val pivot = vector.indices.maxByOrNull { abs(vector[it]) } ?: 0
                if (vector[pivot] < 0.0) {
                    for (j in vector.indices) vector[j] = -vector[j]
                }
                vector
            }
        return PcaResult(eigenvalues, components, mean)
    }
}

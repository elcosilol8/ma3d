package dev.ma3d.bench

import kotlin.math.abs
import kotlin.math.sqrt

/*
 * Bench harness depth: interleaved A/B measurement, paired statistics,
 * bootstrap confidence intervals, outlier rejection, warmup detection,
 * overhead calibration and report rendering.
 *
 * The existing harness measures one thing well. Comparing two things
 * (old vs new ECS iteration, Vulkan vs GL path) is where benchmarks lie:
 * thermal throttling, GC and noisy neighbours drift over time, so
 * measuring all of A then all of B attributes drift to the code.
 * Interleaving A/B/A/B and analysing *paired* differences cancels that
 * drift. Bootstrap intervals (seed-deterministic, so CI reports are
 * reproducible) say whether a difference is real without assuming a
 * normal distribution — frame times are never normal.
 */

/** Paired A/B samples: [first] and [second] measured back to back. */
public data class PairedSamples(
    public val first: DoubleArray,
    public val second: DoubleArray,
) {
    init {
        require(first.size == second.size) { "paired samples must have equal size" }
        require(first.isNotEmpty()) { "paired samples must not be empty" }
    }

    public val size: Int get() = first.size

    /** Per-pair difference second - first (positive = second slower). */
    public fun differences(): DoubleArray = DoubleArray(size) { second[it] - first[it] }

    /** Per-pair ratio second / first (1.0 = identical). */
    public fun ratios(): DoubleArray =
        DoubleArray(size) { index ->
            if (first[index] == 0.0) 1.0 else second[index] / first[index]
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PairedSamples) return false
        return first.contentEquals(other.first) && second.contentEquals(other.second)
    }

    override fun hashCode(): Int = 31 * first.contentHashCode() + second.contentHashCode()
}

/** Verdict of a paired comparison. */
public enum class PairedVerdict {
    SECOND_FASTER,
    SECOND_SLOWER,
    INCONCLUSIVE,
}

public data class PairedComparison(
    public val medianRatio: Double,
    public val medianDifference: Double,
    public val ratioCiLow: Double,
    public val ratioCiHigh: Double,
    public val signTestPValue: Double,
    public val verdict: PairedVerdict,
    public val pairs: Int,
) {
    public fun describe(): String =
        "median ratio %.3f (95%% CI %.3f..%.3f), sign-test p=%.3f, %s over %d pairs".format(
            java.util.Locale.ROOT,
            medianRatio,
            ratioCiLow,
            ratioCiHigh,
            signTestPValue,
            verdict.name.lowercase().replace('_', ' '),
            pairs,
        )
}

/** Statistics that do not assume normality. */
public object RobustStats {
    public fun median(samples: DoubleArray): Double {
        require(samples.isNotEmpty()) { "need samples" }
        val sorted = samples.sortedArray()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[middle]
        } else {
            (sorted[middle - 1] + sorted[middle]) / 2.0
        }
    }

    /** Median absolute deviation: robust spread, outlier-resistant. */
    public fun mad(samples: DoubleArray): Double {
        val center = median(samples)
        return median(DoubleArray(samples.size) { abs(samples[it] - center) })
    }

    /**
     * Removes samples whose modified z-score (0.6745 * (x-median)/MAD)
     * exceeds [threshold]. With MAD = 0 (half the samples identical)
     * only exact-median samples survive, which is the honest answer.
     */
    public fun rejectOutliers(
        samples: DoubleArray,
        threshold: Double = 3.5,
    ): DoubleArray {
        require(threshold > 0.0) { "threshold must be positive" }
        if (samples.size < 4) return samples.copyOf()
        val center = median(samples)
        val spread = mad(samples)
        if (spread == 0.0) return samples.filter { it == center }.toDoubleArray()
        return samples
            .filter { sample ->
                abs(0.6745 * (sample - center) / spread) <= threshold
            }.toDoubleArray()
    }

    /**
     * Bootstrap percentile confidence interval for the median.
     * Deterministic for a given [seed]: CI must reproduce the report.
     */
    public fun bootstrapMedianCi(
        samples: DoubleArray,
        seed: Long = 42L,
        resamples: Int = 2000,
        confidence: Double = 0.95,
    ): Pair<Double, Double> {
        require(samples.isNotEmpty()) { "need samples" }
        require(resamples >= 100) { "too few resamples for a stable interval" }
        require(confidence in 0.5..0.999) { "confidence must be in [0.5, 0.999]" }
        if (samples.size == 1) return samples[0] to samples[0]
        val rng = BootstrapRng(seed)
        val medians = DoubleArray(resamples)
        val buffer = DoubleArray(samples.size)
        for (round in 0 until resamples) {
            for (index in buffer.indices) {
                buffer[index] = samples[rng.nextInt(samples.size)]
            }
            medians[round] = median(buffer)
        }
        medians.sort()
        val tail = (1.0 - confidence) / 2.0
        val lowIndex = (tail * resamples).toInt().coerceIn(0, resamples - 1)
        val highIndex = ((1.0 - tail) * resamples).toInt().coerceIn(0, resamples - 1)
        return medians[lowIndex] to medians[highIndex]
    }

    /**
     * Two-sided sign-test p-value for paired differences: under the
     * null, positive and negative differences are equally likely.
     * Exact binomial for n <= 200, normal approximation beyond.
     */
    public fun signTestPValue(differences: DoubleArray): Double {
        val nonzero = differences.filter { it != 0.0 }
        val n = nonzero.size
        if (n == 0) return 1.0
        val positives = nonzero.count { it > 0.0 }
        val k = minOf(positives, n - positives)
        val tail =
            if (n <= 200) {
                var sum = 0.0
                for (i in 0..k) sum += binomialProbability(n, i)
                sum
            } else {
                val mean = n / 2.0
                val stdDev = sqrt(n.toDouble()) / 2.0
                val z = (k + 0.5 - mean) / stdDev
                normalCdf(z)
            }
        return (2.0 * tail).coerceIn(0.0, 1.0)
    }

    private fun binomialProbability(
        n: Int,
        k: Int,
    ): Double {
        var logProbability = -n * kotlin.math.ln(2.0)
        for (i in 1..k) {
            logProbability += kotlin.math.ln((n - k + i).toDouble()) - kotlin.math.ln(i.toDouble())
        }
        return kotlin.math.exp(logProbability)
    }

    private fun normalCdf(z: Double): Double {
        // Abramowitz-Stegun approximation, plenty for a p-value gate.
        val t = 1.0 / (1.0 + 0.2316419 * abs(z))
        val polynomial =
            t * (0.319381530 + t * (-0.356563782 + t * (1.781477937 + t * (-1.821255978 + t * 1.330274429))))
        val density = kotlin.math.exp(-z * z / 2.0) / sqrt(2.0 * kotlin.math.PI)
        val upper = density * polynomial
        return if (z >= 0) 1.0 - upper else upper
    }

    /**
     * Full paired comparison: median ratio with bootstrap CI and the
     * sign test. A verdict requires both the CI to exclude 1.0 and
     * p < 0.05; anything else is honestly INCONCLUSIVE.
     */
    public fun comparePaired(
        samples: PairedSamples,
        seed: Long = 42L,
    ): PairedComparison {
        val ratios = samples.ratios()
        val medianRatio = median(ratios)
        val (ciLow, ciHigh) = bootstrapMedianCi(ratios, seed)
        val pValue = signTestPValue(samples.differences())
        val verdict =
            when {
                ciHigh < 1.0 && pValue < 0.05 -> PairedVerdict.SECOND_FASTER
                ciLow > 1.0 && pValue < 0.05 -> PairedVerdict.SECOND_SLOWER
                else -> PairedVerdict.INCONCLUSIVE
            }
        return PairedComparison(
            medianRatio = medianRatio,
            medianDifference = median(samples.differences()),
            ratioCiLow = ciLow,
            ratioCiHigh = ciHigh,
            signTestPValue = pValue,
            verdict = verdict,
            pairs = samples.size,
        )
    }
}

/** SplitMix64, local to bench so reports do not depend on testkit. */
public class BootstrapRng(
    seed: Long,
) {
    private var state: Long = seed

    public fun nextLong(): Long {
        state += -7046029254386353131L
        var z = state
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    public fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be positive" }
        return ((nextLong() ushr 33) % bound).toInt()
    }
}

/**
 * Interleaved A/B runner: alternates the two blocks (ABAB..., with the
 * order flipped every other pair to cancel first-runner advantage) and
 * times each with the injected clock. Checksums keep the JIT honest.
 */
public class InterleavedBench(
    public val clock: NanoClock = SystemNanoClock,
) {
    public data class Result(
        public val samples: PairedSamples,
        public val checksumFirst: Long,
        public val checksumSecond: Long,
        public val comparison: PairedComparison,
    )

    public fun run(
        pairs: Int,
        warmupPairs: Int = 3,
        first: () -> Long,
        second: () -> Long,
    ): Result {
        require(pairs >= 3) { "need at least 3 pairs for a meaningful comparison" }
        require(warmupPairs >= 0) { "warmupPairs must not be negative" }
        var checksumFirst = 0L
        var checksumSecond = 0L

        fun timed(block: () -> Long): Pair<Long, Long> {
            val start = clock.nowNanos()
            val checksum = block()
            return (clock.nowNanos() - start) to checksum
        }
        repeat(warmupPairs) {
            checksumFirst += first()
            checksumSecond += second()
        }
        val firstSamples = DoubleArray(pairs)
        val secondSamples = DoubleArray(pairs)
        for (pair in 0 until pairs) {
            if (pair % 2 == 0) {
                val (timeFirst, sumFirst) = timed(first)
                val (timeSecond, sumSecond) = timed(second)
                firstSamples[pair] = timeFirst.toDouble()
                secondSamples[pair] = timeSecond.toDouble()
                checksumFirst += sumFirst
                checksumSecond += sumSecond
            } else {
                val (timeSecond, sumSecond) = timed(second)
                val (timeFirst, sumFirst) = timed(first)
                firstSamples[pair] = timeFirst.toDouble()
                secondSamples[pair] = timeSecond.toDouble()
                checksumFirst += sumFirst
                checksumSecond += sumSecond
            }
        }
        val samples = PairedSamples(firstSamples, secondSamples)
        return Result(samples, checksumFirst, checksumSecond, RobustStats.comparePaired(samples))
    }
}

/** Warmup convergence: has the JIT/allocator settled yet? */
public object WarmupDetection {
    /**
     * Index from which samples are stable: the first window whose
     * median is within [toleranceFraction] of the final window's
     * median and stays there. Returns 0 when already stable.
     */
    public fun stableFromIndex(
        samples: DoubleArray,
        windowSize: Int = 5,
        toleranceFraction: Double = 0.05,
    ): Int {
        require(windowSize >= 2) { "windowSize must be at least 2" }
        if (samples.size <= windowSize) return 0
        val finalMedian = RobustStats.median(samples.copyOfRange(samples.size - windowSize, samples.size))
        if (finalMedian == 0.0) return 0
        var lastUnstable = -1
        for (start in 0..samples.size - windowSize) {
            val windowMedian = RobustStats.median(samples.copyOfRange(start, start + windowSize))
            if (abs(windowMedian - finalMedian) / abs(finalMedian) > toleranceFraction) {
                lastUnstable = start
            }
        }
        return if (lastUnstable < 0) 0 else minOf(lastUnstable + windowSize, samples.size - windowSize)
    }

    /** Samples with the warmup prefix removed. */
    public fun trimWarmup(
        samples: DoubleArray,
        windowSize: Int = 5,
        toleranceFraction: Double = 0.05,
    ): DoubleArray {
        val from = stableFromIndex(samples, windowSize, toleranceFraction)
        return samples.copyOfRange(from, samples.size)
    }
}

/**
 * Measurement overhead calibration: time an empty block the same way
 * the harness times real work, then subtract. Below ~1µs of work the
 * harness itself dominates and results must say so.
 */
public class OverheadCalibration(
    public val clock: NanoClock = SystemNanoClock,
) {
    public data class Calibration(
        public val emptyMedianNanos: Double,
        public val clockResolutionNanos: Long,
    ) {
        /** True when [measuredNanos] is at least 10x the overhead. */
        public fun isTrustworthy(measuredNanos: Double): Boolean =
            measuredNanos >= emptyMedianNanos * 10.0 && measuredNanos >= clockResolutionNanos * 10.0

        public fun corrected(measuredNanos: Double): Double = (measuredNanos - emptyMedianNanos).coerceAtLeast(0.0)
    }

    public fun calibrate(rounds: Int = 101): Calibration {
        require(rounds >= 11) { "need enough rounds for a median" }
        val samples = DoubleArray(rounds)
        var checksum = 0L
        for (round in 0 until rounds) {
            val start = clock.nowNanos()
            checksum += round
            samples[round] = (clock.nowNanos() - start).toDouble()
        }
        check(checksum >= 0L) { "unreachable; keeps the loop honest" }
        return Calibration(
            emptyMedianNanos = RobustStats.median(samples),
            clockResolutionNanos = measureClockResolution(),
        )
    }

    private fun measureClockResolution(): Long {
        var previous = clock.nowNanos()
        var smallestDelta = Long.MAX_VALUE
        repeat(1000) {
            val now = clock.nowNanos()
            val delta = now - previous
            if (delta in 1 until smallestDelta) smallestDelta = delta
            previous = now
        }
        return if (smallestDelta == Long.MAX_VALUE) 0L else smallestDelta
    }
}

/** One row of a benchmark report. */
public data class BenchReportRow(
    public val name: String,
    public val medianNanos: Double,
    public val ciLowNanos: Double,
    public val ciHighNanos: Double,
    public val samples: Int,
    public val baselineMedianNanos: Double? = null,
) {
    public val changePercent: Double?
        get() =
            baselineMedianNanos?.let { baseline ->
                if (baseline == 0.0) null else (medianNanos - baseline) / baseline * 100.0
            }

    public companion object {
        public fun fromSamples(
            name: String,
            samples: DoubleArray,
            baselineMedianNanos: Double? = null,
            seed: Long = 42L,
        ): BenchReportRow {
            val cleaned = RobustStats.rejectOutliers(WarmupDetection.trimWarmup(samples))
            val usable = if (cleaned.isEmpty()) samples else cleaned
            val (low, high) = RobustStats.bootstrapMedianCi(usable, seed)
            return BenchReportRow(
                name = name,
                medianNanos = RobustStats.median(usable),
                ciLowNanos = low,
                ciHighNanos = high,
                samples = usable.size,
                baselineMedianNanos = baselineMedianNanos,
            )
        }
    }
}

/** Markdown/CSV/JSON rendering of benchmark rows for CI artifacts. */
public object BenchReport {
    private fun formatNanos(nanos: Double): String =
        when {
            nanos >= 1_000_000.0 -> "%.2f ms".format(java.util.Locale.ROOT, nanos / 1_000_000.0)
            nanos >= 1_000.0 -> "%.2f µs".format(java.util.Locale.ROOT, nanos / 1_000.0)
            else -> "%.0f ns".format(java.util.Locale.ROOT, nanos)
        }

    public fun markdown(rows: List<BenchReportRow>): String {
        val out = StringBuilder()
        out.append("| benchmark | median | 95% CI | samples | vs baseline |\n")
        out.append("|---|---|---|---|---|\n")
        for (row in rows) {
            val change =
                row.changePercent?.let { "%+.1f%%".format(java.util.Locale.ROOT, it) } ?: "—"
            out.append(
                "| ${row.name} | ${formatNanos(row.medianNanos)} | " +
                    "${formatNanos(row.ciLowNanos)}..${formatNanos(row.ciHighNanos)} | " +
                    "${row.samples} | $change |\n",
            )
        }
        return out.toString()
    }

    public fun csv(rows: List<BenchReportRow>): String {
        val out = StringBuilder("name,median_nanos,ci_low_nanos,ci_high_nanos,samples,baseline_median_nanos\n")
        for (row in rows) {
            out.append(
                "${row.name},${row.medianNanos},${row.ciLowNanos},${row.ciHighNanos}," +
                    "${row.samples},${row.baselineMedianNanos ?: ""}\n",
            )
        }
        return out.toString()
    }

    public fun json(rows: List<BenchReportRow>): String {
        val out = StringBuilder("{\"benchmarks\":[")
        rows.forEachIndexed { index, row ->
            if (index > 0) out.append(',')
            out.append(
                "{\"name\":\"${escapeJson(row.name)}\",\"medianNanos\":${row.medianNanos}," +
                    "\"ciLowNanos\":${row.ciLowNanos},\"ciHighNanos\":${row.ciHighNanos}," +
                    "\"samples\":${row.samples}" +
                    (row.baselineMedianNanos?.let { ",\"baselineMedianNanos\":$it" } ?: "") +
                    "}",
            )
        }
        out.append("]}")
        return out.toString()
    }

    private fun escapeJson(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    /** Parses [csv] output back (baseline files in version control). */
    public fun parseCsv(text: String): List<BenchReportRow> {
        val lines =
            text
                .lineSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toList()
        require(lines.isNotEmpty() && lines.first().startsWith("name,")) { "not a bench csv report" }
        return lines.drop(1).map { line ->
            val parts = line.split(',')
            require(parts.size == 6) { "bad bench csv line: '$line'" }
            BenchReportRow(
                name = parts[0],
                medianNanos = parts[1].toDouble(),
                ciLowNanos = parts[2].toDouble(),
                ciHighNanos = parts[3].toDouble(),
                samples = parts[4].toInt(),
                baselineMedianNanos = parts[5].toDoubleOrNull(),
            )
        }
    }
}

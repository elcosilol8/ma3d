package dev.ma3d.bench

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Performance regression gates with statistics, baselines and budgets.
//
// A single mean comparison cries wolf on shared CI machines. This layer adds
// what a real gate needs: versioned baseline files (diffable text), a
// non-parametric Mann-Whitney U test plus a deterministic bootstrap
// confidence interval so "5% slower" comes with evidence, per-tier frame
// budgets (low-end Android vs desktop), allocation budgets, flakiness
// detection, and run-history trend analysis. All statistics are pure
// functions of the samples with a seeded RNG, so verdicts reproduce.

/** Deterministic RNG for bootstrap resampling (SplitMix64). */
internal class BenchRng(
    seed: Long,
) {
    private var state: Long = seed

    fun nextLong(): Long {
        state += -7046029254386353131L
        var z = state
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be positive" }
        return ((nextLong() ushr 33) % bound).toInt()
    }
}

public object BenchStatistics {
    /** Median of [samples]; the robust centre perf gates compare. */
    public fun median(samples: DoubleArray): Double {
        require(samples.isNotEmpty()) { "median of empty samples" }
        val sorted = samples.sortedArray()
        val middle = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[middle]
        } else {
            (sorted[middle - 1] + sorted[middle]) / 2.0
        }
    }

    public fun percentile(
        samples: DoubleArray,
        percentile: Double,
    ): Double {
        require(samples.isNotEmpty()) { "percentile of empty samples" }
        require(percentile in 0.0..100.0) { "percentile must be in [0, 100]" }
        val sorted = samples.sortedArray()
        val rank = percentile / 100.0 * (sorted.size - 1)
        val lower = kotlin.math.floor(rank).toInt()
        val upper = min(sorted.size - 1, lower + 1)
        val fraction = rank - lower
        return sorted[lower] + (sorted[upper] - sorted[lower]) * fraction
    }

    public fun mean(samples: DoubleArray): Double {
        require(samples.isNotEmpty()) { "mean of empty samples" }
        return samples.sum() / samples.size
    }

    public fun stdDev(samples: DoubleArray): Double {
        require(samples.isNotEmpty()) { "stdDev of empty samples" }
        val average = mean(samples)
        var sum = 0.0
        for (sample in samples) sum += (sample - average) * (sample - average)
        return sqrt(sum / samples.size)
    }

    /** Coefficient of variation; above ~0.1 a benchmark is too noisy to gate. */
    public fun coefficientOfVariation(samples: DoubleArray): Double {
        val average = mean(samples)
        if (average == 0.0) return 0.0
        return stdDev(samples) / abs(average)
    }

    /** Median absolute deviation: robust spread for outlier-heavy timings. */
    public fun medianAbsoluteDeviation(samples: DoubleArray): Double {
        val centre = median(samples)
        return median(DoubleArray(samples.size) { abs(samples[it] - centre) })
    }

    /** Removes samples beyond [madFactor] MADs from the median. */
    public fun trimOutliers(
        samples: DoubleArray,
        madFactor: Double = 5.0,
    ): DoubleArray {
        if (samples.size < 4) return samples.copyOf()
        val centre = median(samples)
        val mad = medianAbsoluteDeviation(samples)
        if (mad == 0.0) return samples.copyOf()
        val limit = madFactor * mad
        val kept = samples.filter { abs(it - centre) <= limit }
        return if (kept.isEmpty()) samples.copyOf() else kept.toDoubleArray()
    }

    public data class MannWhitneyResult(
        public val uStatistic: Double,
        public val zScore: Double,
        /** Two-sided p-value approximation (normal approximation with ties). */
        public val pValue: Double,
        public val significant: Boolean,
    )

    /**
     * Mann-Whitney U test: are [candidate] samples stochastically larger
     * than [baseline]? Distribution-free, which suits timing data. Normal
     * approximation with tie correction; accurate for n >= 8 per side.
     */
    public fun mannWhitneyU(
        baseline: DoubleArray,
        candidate: DoubleArray,
        alpha: Double = 0.05,
    ): MannWhitneyResult {
        require(baseline.isNotEmpty() && candidate.isNotEmpty()) { "need samples on both sides" }
        val combined =
            (baseline.map { it to 0 } + candidate.map { it to 1 })
                .sortedBy { it.first }
        val ranks = DoubleArray(combined.size)
        var tieCorrection = 0.0
        var i = 0
        while (i < combined.size) {
            var j = i
            while (j + 1 < combined.size && combined[j + 1].first == combined[i].first) j++
            val averageRank = (i + j) / 2.0 + 1.0
            for (k in i..j) ranks[k] = averageRank
            val tieSize = (j - i + 1).toDouble()
            if (tieSize > 1.0) tieCorrection += tieSize * tieSize * tieSize - tieSize
            i = j + 1
        }
        var candidateRankSum = 0.0
        for (index in combined.indices) {
            if (combined[index].second == 1) candidateRankSum += ranks[index]
        }
        val n1 = baseline.size.toDouble()
        val n2 = candidate.size.toDouble()
        val u = candidateRankSum - n2 * (n2 + 1.0) / 2.0
        val meanU = n1 * n2 / 2.0
        val total = n1 + n2
        val variance =
            n1 * n2 / 12.0 *
                (total + 1.0 - tieCorrection / (total * (total - 1.0)))
        val z = if (variance <= 0.0) 0.0 else (u - meanU) / sqrt(variance)
        val p = 2.0 * (1.0 - normalCdf(abs(z)))
        return MannWhitneyResult(u, z, p.coerceIn(0.0, 1.0), p < alpha)
    }

    /** Standard normal CDF via the Abramowitz-Stegun approximation. */
    public fun normalCdf(z: Double): Double {
        val sign = if (z < 0.0) -1.0 else 1.0
        val x = abs(z) / sqrt(2.0)
        val t = 1.0 / (1.0 + 0.3275911 * x)
        val polynomial =
            t * (
                0.254829592 +
                    t * (
                        -0.284496736 +
                            t * (
                                1.421413741 +
                                    t * (-1.453152027 + t * 1.061405429)
                            )
                    )
            )
        val erf = 1.0 - polynomial * kotlin.math.exp(-x * x)
        return 0.5 * (1.0 + sign * erf)
    }

    public data class BootstrapInterval(
        public val lower: Double,
        public val upper: Double,
        public val pointEstimate: Double,
        public val confidence: Double,
    ) {
        public fun contains(value: Double): Boolean = value in lower..upper

        public val width: Double get() = upper - lower
    }

    /**
     * Bootstrap CI for the median ratio candidate/baseline. Seeded, so the
     * interval is identical on every run for the same samples — a gate whose
     * verdict flips between CI runs is worse than no gate.
     */
    public fun bootstrapMedianRatio(
        baseline: DoubleArray,
        candidate: DoubleArray,
        resamples: Int = 2000,
        confidence: Double = 0.95,
        seed: Long = 42L,
    ): BootstrapInterval {
        require(baseline.isNotEmpty() && candidate.isNotEmpty()) { "need samples on both sides" }
        require(resamples >= 100) { "resamples must be >= 100" }
        require(confidence in 0.5..0.999) { "confidence must be in [0.5, 0.999]" }
        val rng = BenchRng(seed)
        val ratios = DoubleArray(resamples)
        val baselineSample = DoubleArray(baseline.size)
        val candidateSample = DoubleArray(candidate.size)
        for (resample in 0 until resamples) {
            for (i in baselineSample.indices) baselineSample[i] = baseline[rng.nextInt(baseline.size)]
            for (i in candidateSample.indices) candidateSample[i] = candidate[rng.nextInt(candidate.size)]
            val baseMedian = median(baselineSample)
            ratios[resample] =
                if (baseMedian == 0.0) 1.0 else median(candidateSample) / baseMedian
        }
        val tail = (1.0 - confidence) / 2.0
        return BootstrapInterval(
            lower = percentile(ratios, tail * 100.0),
            upper = percentile(ratios, (1.0 - tail) * 100.0),
            pointEstimate = median(candidate) / median(baseline),
            confidence = confidence,
        )
    }
}

/** One benchmark's recorded baseline: sample summary plus provenance. */
public data class BenchBaseline(
    public val name: String,
    public val medianNanos: Double,
    public val p95Nanos: Double,
    public val sampleCount: Int,
    public val recordedAtEpochMs: Long = 0L,
    public val machine: String = "unknown",
    public val allocatedBytesPerOp: Double = 0.0,
) {
    init {
        require(name.isNotBlank() && !name.contains(' ') && !name.contains('=')) {
            "baseline name must be a single token"
        }
        require(medianNanos >= 0.0 && p95Nanos >= 0.0) { "baseline times must not be negative" }
    }
}

/**
 * Versioned baseline file: one benchmark per line, sorted, diffable in code
 * review. Updating a baseline is an explicit act (a reviewed diff), never a
 * silent side effect of running benchmarks.
 */
public class BaselineStore {
    private val baselines: LinkedHashMap<String, BenchBaseline> = LinkedHashMap()

    public val size: Int get() = baselines.size

    public fun put(baseline: BenchBaseline) {
        baselines[baseline.name] = baseline
    }

    public fun get(name: String): BenchBaseline? = baselines[name]

    public fun remove(name: String): Boolean = baselines.remove(name) != null

    public fun names(): List<String> = baselines.keys.sorted()

    public fun all(): List<BenchBaseline> = names().map { baselines.getValue(it) }

    public fun serialize(): String {
        val builder = StringBuilder()
        builder.append(HEADER).append('\n')
        for (baseline in all()) {
            builder
                .append(baseline.name)
                .append(" median=")
                .append(format(baseline.medianNanos))
                .append(" p95=")
                .append(format(baseline.p95Nanos))
                .append(" samples=")
                .append(baseline.sampleCount)
                .append(" alloc=")
                .append(format(baseline.allocatedBytesPerOp))
                .append(" machine=")
                .append(baseline.machine.replace(' ', '_'))
                .append(" at=")
                .append(baseline.recordedAtEpochMs)
                .append('\n')
        }
        return builder.toString()
    }

    private fun format(value: Double): String = String.format(java.util.Locale.ROOT, "%.1f", value)

    public companion object {
        public const val HEADER: String = "# ma3d bench baselines v1"

        public fun parse(text: String): BaselineStore {
            val store = BaselineStore()
            val lines = text.lines().filter { it.isNotBlank() }
            require(lines.isNotEmpty() && lines.first().trim() == HEADER) {
                "missing baseline header '$HEADER'"
            }
            for (line in lines.drop(1)) {
                if (line.startsWith("#")) continue
                val parts = line.trim().split(Regex("\\s+"))
                require(parts.size >= 2) { "bad baseline line: $line" }
                val fields =
                    parts.drop(1).associate { part ->
                        val separator = part.indexOf('=')
                        require(separator > 0) { "bad baseline field: $part" }
                        part.substring(0, separator) to part.substring(separator + 1)
                    }
                store.put(
                    BenchBaseline(
                        name = parts[0],
                        medianNanos =
                            fields["median"]?.toDoubleOrNull()
                                ?: throw IllegalArgumentException("baseline ${parts[0]} missing median"),
                        p95Nanos = fields["p95"]?.toDoubleOrNull() ?: 0.0,
                        sampleCount = fields["samples"]?.toIntOrNull() ?: 0,
                        allocatedBytesPerOp = fields["alloc"]?.toDoubleOrNull() ?: 0.0,
                        machine = fields["machine"] ?: "unknown",
                        recordedAtEpochMs = fields["at"]?.toLongOrNull() ?: 0L,
                    ),
                )
            }
            return store
        }
    }
}

public enum class RegressionVerdict { PASS, REGRESSION, IMPROVEMENT, INCONCLUSIVE, MISSING_BASELINE }

public data class RegressionFinding(
    public val name: String,
    public val verdict: RegressionVerdict,
    public val medianRatio: Double,
    public val p95Ratio: Double,
    public val pValue: Double,
    public val confidenceLower: Double,
    public val confidenceUpper: Double,
    public val message: String,
) {
    public fun toLine(): String =
        "$name $verdict medianRatio=${format(medianRatio)} p95Ratio=${format(p95Ratio)} " +
            "p=${format(pValue)} ci=[${format(confidenceLower)}, ${format(confidenceUpper)}] $message"

    private fun format(value: Double): String = String.format(java.util.Locale.ROOT, "%.3f", value)
}

public data class RegressionGateConfig(
    /** Median must grow by more than this fraction to count as regression. */
    public val medianThreshold: Double = 0.05,
    public val p95Threshold: Double = 0.10,
    public val alpha: Double = 0.05,
    /** Above this coefficient of variation the run is too noisy to judge. */
    public val maxCoefficientOfVariation: Double = 0.15,
    public val bootstrapResamples: Int = 2000,
)

/**
 * The CI gate: a benchmark regresses only when the effect is both large
 * (median/p95 beyond threshold) and statistically supported (Mann-Whitney
 * significant and the bootstrap CI excludes 1.0). Noisy runs are
 * INCONCLUSIVE instead of flaky failures.
 */
public class RegressionGate(
    public val config: RegressionGateConfig = RegressionGateConfig(),
) {
    public fun evaluate(
        name: String,
        baselineSamples: DoubleArray?,
        candidateSamples: DoubleArray,
    ): RegressionFinding {
        require(candidateSamples.isNotEmpty()) { "candidate samples must not be empty" }
        if (baselineSamples == null || baselineSamples.isEmpty()) {
            return RegressionFinding(
                name = name,
                verdict = RegressionVerdict.MISSING_BASELINE,
                medianRatio = 1.0,
                p95Ratio = 1.0,
                pValue = 1.0,
                confidenceLower = 1.0,
                confidenceUpper = 1.0,
                message = "no baseline recorded; record one explicitly",
            )
        }
        val baseline = BenchStatistics.trimOutliers(baselineSamples)
        val candidate = BenchStatistics.trimOutliers(candidateSamples)
        val medianRatio = BenchStatistics.median(candidate) / BenchStatistics.median(baseline)
        val p95Ratio =
            BenchStatistics.percentile(candidate, 95.0) /
                BenchStatistics.percentile(baseline, 95.0)
        val test = BenchStatistics.mannWhitneyU(baseline, candidate, config.alpha)
        val interval =
            BenchStatistics.bootstrapMedianRatio(
                baseline,
                candidate,
                resamples = config.bootstrapResamples,
            )
        val noise =
            max(
                BenchStatistics.coefficientOfVariation(baseline),
                BenchStatistics.coefficientOfVariation(candidate),
            )
        val verdict =
            when {
                noise > config.maxCoefficientOfVariation &&
                    abs(medianRatio - 1.0) <= config.medianThreshold * 2.0 ->
                    RegressionVerdict.INCONCLUSIVE
                medianRatio > 1.0 + config.medianThreshold &&
                    test.significant &&
                    interval.lower > 1.0 -> RegressionVerdict.REGRESSION
                p95Ratio > 1.0 + config.p95Threshold &&
                    medianRatio > 1.0 + config.medianThreshold / 2.0 &&
                    test.significant -> RegressionVerdict.REGRESSION
                medianRatio < 1.0 - config.medianThreshold &&
                    test.significant &&
                    interval.upper < 1.0 -> RegressionVerdict.IMPROVEMENT
                else -> RegressionVerdict.PASS
            }
        val message =
            when (verdict) {
                RegressionVerdict.REGRESSION -> "slower than baseline beyond threshold"
                RegressionVerdict.IMPROVEMENT -> "faster than baseline; consider updating it"
                RegressionVerdict.INCONCLUSIVE ->
                    "noise cv=${String.format(java.util.Locale.ROOT, "%.2f", noise)} too high to judge"
                RegressionVerdict.PASS -> "within noise/threshold"
                RegressionVerdict.MISSING_BASELINE -> "no baseline"
            }
        return RegressionFinding(
            name = name,
            verdict = verdict,
            medianRatio = medianRatio,
            p95Ratio = p95Ratio,
            pValue = test.pValue,
            confidenceLower = interval.lower,
            confidenceUpper = interval.upper,
            message = message,
        )
    }

    public fun evaluateAll(
        baselines: Map<String, DoubleArray>,
        candidates: Map<String, DoubleArray>,
    ): List<RegressionFinding> =
        candidates.keys.sorted().map { name ->
            evaluate(name, baselines[name], candidates.getValue(name))
        }

    /** True when no finding blocks CI (regressions block; inconclusive warns). */
    public fun gatePasses(findings: List<RegressionFinding>): Boolean = findings.none { it.verdict == RegressionVerdict.REGRESSION }

    public fun report(findings: List<RegressionFinding>): String {
        val builder = StringBuilder()
        for (finding in findings) builder.append(finding.toLine()).append('\n')
        val regressions = findings.count { it.verdict == RegressionVerdict.REGRESSION }
        builder
            .append("gate: ")
            .append(if (regressions == 0) "PASS" else "FAIL ($regressions regressions)")
            .append('\n')
        return builder.toString()
    }
}

/** Hardware tiers frame budgets are defined against. */
public enum class DeviceTier(
    public val targetFps: Double,
    public val cpuBudgetFraction: Double,
) {
    LOW_END_ANDROID(30.0, 0.7),
    MID_ANDROID(60.0, 0.75),
    DESKTOP(60.0, 0.8),
    HIGH_REFRESH(144.0, 0.8),
    ;

    public val frameMillis: Double get() = 1000.0 / targetFps

    public val cpuMillis: Double get() = frameMillis * cpuBudgetFraction
}

/**
 * Per-system slice of a frame budget for one tier. Allocations must sum to
 * at most the tier CPU budget; [validate] reports the overflow so a new
 * system cannot silently steal frame time from the others.
 */
public class FrameBudgetPlan(
    public val tier: DeviceTier,
    allocations: Map<String, Double>,
) {
    private val allocations: Map<String, Double> = allocations.toSortedMap()

    init {
        require(allocations.values.all { it >= 0.0 }) { "allocations must not be negative" }
    }

    public fun allocation(system: String): Double = allocations[system] ?: 0.0

    public fun systems(): List<String> = allocations.keys.toList()

    public fun totalAllocatedMillis(): Double = allocations.values.sum()

    public fun headroomMillis(): Double = tier.cpuMillis - totalAllocatedMillis()

    public fun isValid(): Boolean = totalAllocatedMillis() <= tier.cpuMillis

    public fun validate(): String =
        if (isValid()) {
            "budget ok: ${format(totalAllocatedMillis())}/${format(tier.cpuMillis)}ms cpu " +
                "(${format(headroomMillis())}ms headroom) on $tier"
        } else {
            "budget OVER by ${format(-headroomMillis())}ms on $tier: " +
                allocations.entries.joinToString(", ") { "${it.key}=${format(it.value)}ms" }
        }

    /** Systems whose measured time exceeded their slice, worst first. */
    public fun violations(measuredMillis: Map<String, Double>): List<Pair<String, Double>> =
        measuredMillis.entries
            .filter { (system, millis) -> millis > allocation(system) && allocation(system) > 0.0 }
            .map { (system, millis) -> system to millis / allocation(system) }
            .sortedByDescending { it.second }

    private fun format(value: Double): String = String.format(java.util.Locale.ROOT, "%.2f", value)

    public companion object {
        /** Default engine split: simulation, render submission, audio, misc. */
        public fun engineDefault(tier: DeviceTier): FrameBudgetPlan {
            val cpu = tier.cpuMillis
            return FrameBudgetPlan(
                tier,
                mapOf(
                    "simulation" to cpu * 0.35,
                    "ecs" to cpu * 0.15,
                    "physics" to cpu * 0.15,
                    "renderSubmit" to cpu * 0.15,
                    "audio" to cpu * 0.05,
                    "net" to cpu * 0.05,
                    "misc" to cpu * 0.05,
                ),
            )
        }
    }
}

/**
 * Allocation budget tracking: bytes allocated per operation, measured by
 * the caller (thread MXBean or manual counters). Hot paths budget zero;
 * the tracker flags growth against a recorded baseline.
 */
public class AllocationBudget(
    public val maxBytesPerOp: Map<String, Double>,
) {
    private val observed: MutableMap<String, MutableList<Double>> = mutableMapOf()

    public fun record(
        operation: String,
        allocatedBytes: Long,
        operations: Long = 1L,
    ) {
        require(operations > 0L) { "operations must be positive" }
        val perOp = allocatedBytes.toDouble() / operations.toDouble()
        observed.getOrPut(operation) { mutableListOf() }.add(perOp)
    }

    public fun meanBytesPerOp(operation: String): Double {
        val samples = observed[operation] ?: return 0.0
        return samples.sum() / samples.size
    }

    public fun violations(): List<String> =
        maxBytesPerOp.entries
            .filter { (operation, budget) -> meanBytesPerOp(operation) > budget }
            .map { (operation, budget) ->
                "$operation allocates ${format(meanBytesPerOp(operation))}B/op over budget ${format(budget)}B/op"
            }.sorted()

    public fun withinBudget(): Boolean = violations().isEmpty()

    private fun format(value: Double): String = String.format(java.util.Locale.ROOT, "%.1f", value)
}

/**
 * Run-history trend: medians of one benchmark across successive runs.
 * Least-squares slope per run detects slow creep that per-run gates miss
 * (each step within noise, the sum a real regression).
 */
public class BenchHistory(
    public val name: String,
) {
    private val medians: MutableList<Double> = mutableListOf()

    public val runCount: Int get() = medians.size

    public fun record(medianNanos: Double) {
        require(medianNanos >= 0.0) { "median must not be negative" }
        medians.add(medianNanos)
    }

    public fun medians(): List<Double> = medians.toList()

    /** Least-squares slope in nanos per run; positive means getting slower. */
    public fun slopePerRun(): Double {
        if (medians.size < 2) return 0.0
        val n = medians.size.toDouble()
        val meanX = (medians.size - 1) / 2.0
        val meanY = medians.sum() / n
        var numerator = 0.0
        var denominator = 0.0
        for ((index, median) in medians.withIndex()) {
            numerator += (index - meanX) * (median - meanY)
            denominator += (index - meanX) * (index - meanX)
        }
        return if (denominator == 0.0) 0.0 else numerator / denominator
    }

    /** Relative drift from first to last run, e.g. 0.12 = 12% slower. */
    public fun driftRatio(): Double {
        if (medians.size < 2 || medians.first() == 0.0) return 1.0
        return medians.last() / medians.first()
    }

    public fun isCreeping(thresholdRatio: Double = 1.10): Boolean =
        medians.size >= 5 && driftRatio() > thresholdRatio && slopePerRun() > 0.0

    public fun describe(): String =
        "$name runs=${medians.size} drift=${String.format(java.util.Locale.ROOT, "%.3f", driftRatio())} " +
            "slope=${String.format(java.util.Locale.ROOT, "%.1f", slopePerRun())}ns/run" +
            if (isCreeping()) " CREEPING" else ""
}

/** Flakiness assessment for a benchmark's repeated runs. */
public object FlakinessCheck {
    public data class Assessment(
        public val coefficientOfVariation: Double,
        public val outlierFraction: Double,
        public val flaky: Boolean,
        public val advice: String,
    )

    public fun assess(samples: DoubleArray): Assessment {
        require(samples.isNotEmpty()) { "need samples to assess" }
        val cv = BenchStatistics.coefficientOfVariation(samples)
        val trimmed = BenchStatistics.trimOutliers(samples)
        val outlierFraction = 1.0 - trimmed.size.toDouble() / samples.size
        val flaky = cv > 0.15 || outlierFraction > 0.2
        val advice =
            when {
                cv > 0.3 -> "extremely noisy: increase iterations, pin CPU, reduce background load"
                cv > 0.15 -> "noisy: more warmup and samples before gating on this"
                outlierFraction > 0.2 -> "many outliers: check GC pauses and allocation in the hot path"
                else -> "stable enough to gate"
            }
        return Assessment(cv, outlierFraction, flaky, advice)
    }
}

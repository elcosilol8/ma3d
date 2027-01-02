package dev.ma3d.bench

import dev.ma3d.math.DetHash64
import kotlin.math.ln
import kotlin.math.pow

// Wave 9 depth: benchmarks as evidence. Wave 8 made perf numbers
// carry a determinism hash; this layer makes them answer the
// questions CI actually asks — how does it scale, what is the tail
// latency, did the frame pacing hitch, and does the whole suite
// still match its recorded baselines. Pure functions over samples
// wherever possible, so the math is testable without a clock.

/** How a workload's cost grows with input size. */
public enum class ScalingClass {
    SUBLINEAR,
    LINEAR,
    SUPERLINEAR,
    QUADRATIC,
    WORSE,
}

/** One point of a scaling sweep: input size vs measured cost. */
public data class ScalingPoint(
    public val size: Int,
    public val nanosPerIteration: Double,
    public val stateHash: Long,
)

/** Fitted scaling behaviour over a sweep. */
public data class ScalingReport(
    public val name: String,
    public val points: List<ScalingPoint>,
    public val exponent: Double,
    public val classification: ScalingClass,
) {
    public fun summary(): String =
        "$name scales as n^${"%.2f".format(exponent)} (${classification.name.lowercase()}) " +
            "over ${points.size} sizes"

    /** Predicted cost at [size] from the fitted power law. */
    public fun predictNanos(size: Int): Double {
        if (points.isEmpty() || size <= 0) return 0.0
        val anchor = points.first()
        if (anchor.size <= 0) return anchor.nanosPerIteration
        return anchor.nanosPerIteration * (size.toDouble() / anchor.size).pow(exponent)
    }
}

/**
 * Scaling analysis: least-squares fit of log(cost) vs log(size).
 * The exponent is the answer to "is this O(n) or O(n^2)?" with
 * evidence instead of vibes.
 */
public object ScalingAnalysis {
    public fun classify(exponent: Double): ScalingClass =
        when {
            exponent < 0.8 -> ScalingClass.SUBLINEAR
            exponent < 1.25 -> ScalingClass.LINEAR
            exponent < 1.75 -> ScalingClass.SUPERLINEAR
            exponent < 2.35 -> ScalingClass.QUADRATIC
            else -> ScalingClass.WORSE
        }

    public fun fit(
        name: String,
        points: List<ScalingPoint>,
    ): ScalingReport {
        require(points.size >= 2) { "scaling fit needs at least two points" }
        require(points.all { it.size > 0 && it.nanosPerIteration > 0.0 }) {
            "scaling points need positive size and cost"
        }
        val xs = points.map { ln(it.size.toDouble()) }
        val ys = points.map { ln(it.nanosPerIteration) }
        val meanX = xs.average()
        val meanY = ys.average()
        var numerator = 0.0
        var denominator = 0.0
        for (index in points.indices) {
            numerator += (xs[index] - meanX) * (ys[index] - meanY)
            denominator += (xs[index] - meanX) * (xs[index] - meanX)
        }
        val exponent = if (denominator == 0.0) 0.0 else numerator / denominator
        return ScalingReport(name, points, exponent, classify(exponent))
    }

    /**
     * Runs [workload] at each size through [DeterminismBench], so a
     * scaling sweep is also a determinism check at every size.
     */
    public fun sweep(
        name: String,
        sizes: List<Int>,
        bench: DeterminismBench = DeterminismBench(warmupIterations = 2, measureIterations = 5),
        workload: (Int) -> Long,
    ): ScalingReport {
        val points =
            sizes.map { size ->
                val sample = bench.run("$name@$size") { workload(size) }
                ScalingPoint(size, sample.nanosPerIteration, sample.stateHash)
            }
        return fit(name, points)
    }
}

/** Tail-latency report over repeated samples of one workload. */
public data class PercentileReport(
    public val name: String,
    public val count: Int,
    public val minNanos: Double,
    public val medianNanos: Double,
    public val p90Nanos: Double,
    public val p99Nanos: Double,
    public val maxNanos: Double,
    public val jitterFraction: Double,
) {
    public fun summary(): String =
        "$name p50=${medianNanos.toLong()}ns p90=${p90Nanos.toLong()}ns " +
            "p99=${p99Nanos.toLong()}ns max=${maxNanos.toLong()}ns " +
            "jitter=${"%.1f".format(jitterFraction * 100)}%"

    /** Whether the tail is tame enough for a frame budget. */
    public fun tailWithin(factor: Double): Boolean = medianNanos > 0.0 && p99Nanos <= medianNanos * factor
}

public object Percentiles {
    public fun of(
        name: String,
        nanosPerIteration: List<Double>,
    ): PercentileReport {
        require(nanosPerIteration.isNotEmpty()) { "percentiles need samples" }
        val sorted = nanosPerIteration.sorted()

        fun percentile(fraction: Double): Double {
            val index = ((sorted.size - 1) * fraction).toInt().coerceIn(0, sorted.size - 1)
            return sorted[index]
        }
        val median = percentile(0.50)
        val p99 = percentile(0.99)
        return PercentileReport(
            name = name,
            count = sorted.size,
            minNanos = sorted.first(),
            medianNanos = median,
            p90Nanos = percentile(0.90),
            p99Nanos = p99,
            maxNanos = sorted.last(),
            jitterFraction = if (median == 0.0) 0.0 else (p99 - median) / median,
        )
    }

    public fun ofSamples(samples: List<BenchSample>): PercentileReport {
        require(samples.isNotEmpty()) { "percentiles need samples" }
        return of(samples.first().name, samples.map { it.nanosPerIteration })
    }
}

/**
 * Frame-pacing analysis: given per-frame durations, count hitches
 * (frames over twice the budget), compute the 1%-low frame rate
 * players actually feel, and score pacing stability.
 */
public data class FramePacingReport(
    public val frames: Int,
    public val budgetNanos: Long,
    public val hitches: Int,
    public val overBudget: Int,
    public val meanFps: Double,
    public val onePercentLowFps: Double,
    public val pacingScore: Double,
) {
    public fun summary(): String =
        "frames=$frames mean=${"%.1f".format(meanFps)}fps " +
            "1%low=${"%.1f".format(onePercentLowFps)}fps hitches=$hitches " +
            "pacing=${"%.2f".format(pacingScore)}"
}

public object FramePacing {
    public fun analyze(
        frameNanos: List<Long>,
        budgetNanos: Long = 16_666_667L,
    ): FramePacingReport {
        require(frameNanos.isNotEmpty()) { "pacing needs frames" }
        require(budgetNanos > 0) { "budget must be positive" }
        val sorted = frameNanos.sorted()
        val hitches = frameNanos.count { it > budgetNanos * 2 }
        val overBudget = frameNanos.count { it > budgetNanos }
        val mean = frameNanos.average()
        val tailCount = maxOf(1, frameNanos.size / 100)
        val tailMean = sorted.takeLast(tailCount).average()
        val withinBudget = frameNanos.count { it <= budgetNanos }.toDouble() / frameNanos.size
        val hitchPenalty = hitches.toDouble() / frameNanos.size
        return FramePacingReport(
            frames = frameNanos.size,
            budgetNanos = budgetNanos,
            hitches = hitches,
            overBudget = overBudget,
            meanFps = if (mean == 0.0) 0.0 else 1e9 / mean,
            onePercentLowFps = if (tailMean == 0.0) 0.0 else 1e9 / tailMean,
            pacingScore = (withinBudget - hitchPenalty).coerceIn(0.0, 1.0),
        )
    }
}

/**
 * Baseline file format: one sample per line,
 * `name iterations totalNanos stateHash`, with a header and a
 * checksum over the body so a hand-edited baseline is detected.
 */
public object BaselineFile {
    public const val HEADER: String = "ma3d-bench-baselines v1"

    public fun serialize(samples: List<BenchSample>): String {
        val body =
            samples.sortedBy { it.name }.joinToString("\n") { sample ->
                "${sample.name} ${sample.iterations} ${sample.totalNanos} ${sample.stateHash}"
            }
        val checksum = DetHash64().mixString(9, body).value
        return "$HEADER\nchecksum $checksum\n$body\n"
    }

    public fun parse(text: String): List<BenchSample> {
        val lines = text.lines().filter { it.isNotBlank() }
        require(lines.size >= 2 && lines[0] == HEADER) { "bad baseline header" }
        require(lines[1].startsWith("checksum ")) { "missing baseline checksum" }
        val expected = lines[1].removePrefix("checksum ").trim().toLong()
        val body = lines.drop(2).joinToString("\n")
        require(DetHash64().mixString(9, body).value == expected) { "baseline checksum mismatch" }
        return lines.drop(2).map { line ->
            val parts = line.split(" ")
            require(parts.size == 4) { "bad baseline line: $line" }
            BenchSample(
                name = parts[0],
                iterations = parts[1].toInt(),
                totalNanos = parts[2].toLong(),
                stateHash = parts[3].toLong(),
            )
        }
    }
}

/** Suite verdict: every workload against its baseline. */
public data class SuiteVerdict(
    public val passed: Boolean,
    public val lines: List<String>,
    public val regressions: List<String>,
    public val missingBaselines: List<String>,
) {
    public fun summary(): String =
        if (passed) {
            "bench suite OK (${lines.size} workloads)"
        } else {
            "bench suite FAILED: ${regressions.size} regression(s), " +
                "${missingBaselines.size} missing baseline(s)"
        }

    /** Markdown table for CI comments and release notes. */
    public fun markdown(): String {
        val out = mutableListOf("| workload | verdict |", "| --- | --- |")
        for (line in lines) {
            val verdict =
                when {
                    line.startsWith("[ok]") -> "ok"
                    line.startsWith("[regression]") -> "REGRESSION"
                    else -> "missing baseline"
                }
            out += "| ${line.substringAfter("] ").substringBefore(":")} | $verdict |"
        }
        return out.joinToString("\n")
    }
}

/**
 * Regression suite: evaluate a whole run against recorded
 * baselines with the wave-8 gate (hash must match, median cost
 * within tolerance). Missing baselines are reported, never
 * silently treated as passes.
 */
public class RegressionSuite(
    public val tolerance: Double = 0.10,
) {
    public fun evaluate(
        baselines: List<BenchSample>,
        current: List<BenchSample>,
    ): SuiteVerdict {
        val gate = DetRegressionGate(tolerance)
        val baselineByName = baselines.associateBy { it.name }
        val lines = mutableListOf<String>()
        val regressions = mutableListOf<String>()
        val missing = mutableListOf<String>()
        for (sample in current.sortedBy { it.name }) {
            val baseline = baselineByName[sample.name]
            if (baseline == null) {
                missing += sample.name
                lines += "[missing] ${sample.name}: no baseline recorded"
                continue
            }
            val verdict = gate.evaluate(baseline, sample)
            if (verdict.passed) {
                lines +=
                    "[ok] ${sample.name}: ${sample.nanosPerIteration.toLong()}ns/iter " +
                    "(${"%+.1f".format(verdict.regressionFraction * 100)}%)"
            } else {
                regressions += sample.name
                val reason =
                    if (!verdict.hashMatches) {
                        "state hash changed (${baseline.stateHash} -> ${sample.stateHash})"
                    } else {
                        "regressed ${"%.1f".format(verdict.regressionFraction * 100)}% " +
                            "(tolerance ${"%.0f".format(tolerance * 100)}%)"
                    }
                lines += "[regression] ${sample.name}: $reason"
            }
        }
        return SuiteVerdict(
            passed = regressions.isEmpty() && missing.isEmpty(),
            lines = lines,
            regressions = regressions,
            missingBaselines = missing,
        )
    }
}

/**
 * The named reference-workload catalog CI runs: every entry is a
 * deterministic hash-returning workload, so the catalog doubles as
 * a determinism suite. Sizes are modest; CI scales them up.
 */
public object WorkloadCatalog {
    public val names: List<String> =
        listOf(
            "fixed-point-bodies",
            "spatial-hash-pairs",
            "rng-streams",
            "state-hashing",
        )

    public fun workload(name: String): (() -> Long)? =
        when (name) {
            "fixed-point-bodies" -> ({ ReferenceWorkloads.fixedPointBodies() })
            "spatial-hash-pairs" -> ({ ReferenceWorkloads.spatialHashPairs() })
            "rng-streams" -> ({ ReferenceWorkloads.rngStreams() })
            "state-hashing" -> ({ ReferenceWorkloads.stateHashing() })
            else -> null
        }

    public fun runAll(bench: DeterminismBench = DeterminismBench(warmupIterations = 2, measureIterations = 5)): List<BenchSample> =
        names.map { name ->
            bench.run(name, workload(name) ?: error("unknown workload $name"))
        }

    /** Golden hashes only, for determinism gates without timing. */
    public fun goldenHashes(): Map<String, Long> = names.associateWith { name -> (workload(name) ?: error("unknown workload $name"))() }
}

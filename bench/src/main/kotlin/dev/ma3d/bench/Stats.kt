package dev.ma3d.bench

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Descriptive statistics over a sample set (nanoseconds or any unit). */
public data class SampleStats(
    public val count: Int,
    public val mean: Double,
    public val median: Double,
    public val stdDev: Double,
    public val min: Double,
    public val max: Double,
    public val p90: Double,
    public val p95: Double,
    public val p99: Double,
) {
    public fun toLine(name: String): String =
        "%s n=%d mean=%.1f median=%.1f sd=%.1f min=%.1f p95=%.1f p99=%.1f max=%.1f".format(
            java.util.Locale.ROOT,
            name,
            count,
            mean,
            median,
            stdDev,
            min,
            p95,
            p99,
            max,
        )

    public companion object {
        public fun of(samples: DoubleArray): SampleStats {
            require(samples.isNotEmpty()) { "need samples" }
            val sorted = samples.sortedArray()
            val mean = samples.average()
            var variance = 0.0
            for (sample in samples) variance += (sample - mean) * (sample - mean)
            variance /= samples.size

            fun percentile(p: Double): Double {
                val index = (p * (sorted.size - 1)).toInt().coerceIn(0, sorted.size - 1)
                return sorted[index]
            }
            return SampleStats(
                count = samples.size,
                mean = mean,
                median = percentile(0.5),
                stdDev = sqrt(variance),
                min = sorted.first(),
                max = sorted.last(),
                p90 = percentile(0.90),
                p95 = percentile(0.95),
                p99 = percentile(0.99),
            )
        }

        public fun ofLongs(samples: LongArray): SampleStats = of(DoubleArray(samples.size) { samples[it].toDouble() })
    }
}

/** Regression comparison between two benchmark runs. */
public object RegressionCheck {
    public data class Verdict(
        public val regressed: Boolean,
        public val changePercent: Double,
        public val message: String,
    )

    /**
     * Flags a regression when the median worsens by more than [thresholdPercent]
     * and the change exceeds noise (2 standard errors of the median estimate).
     */
    public fun compare(
        baseline: SampleStats,
        current: SampleStats,
        thresholdPercent: Double = 5.0,
    ): Verdict {
        val change = (current.median - baseline.median) / max(baseline.median, 1e-9) * 100.0
        val standardError = 1.2533 * baseline.stdDev / sqrt(baseline.count.toDouble())
        val significant = abs(current.median - baseline.median) > 2 * standardError
        val regressed = change > thresholdPercent && significant
        val message =
            when {
                regressed ->
                    "REGRESSION median %+.1f%% (threshold %.1f%%)".format(
                        java.util.Locale.ROOT,
                        change,
                        thresholdPercent,
                    )
                change < -thresholdPercent && significant ->
                    "IMPROVEMENT median %+.1f%%".format(
                        java.util.Locale.ROOT,
                        change,
                    )
                else -> "OK median %+.1f%% (within noise/threshold)".format(java.util.Locale.ROOT, change)
            }
        return Verdict(regressed, change, message)
    }
}

/**
 * Adaptive benchmark: runs batches until the relative standard error of the
 * mean drops below [targetRelativeError] or [maxIterations] is reached.
 * A checksum of results prevents dead-code elimination of pure blocks.
 */
public class AdaptiveBench(
    public val targetRelativeError: Double = 0.02,
    public val maxIterations: Int = 100_000,
    public val minIterations: Int = 30,
) {
    public data class Result(
        public val name: String,
        public val stats: SampleStats,
        public val checksum: Long,
    )

    public fun measure(
        name: String,
        block: () -> Long,
    ): Result {
        // Warmup.
        var checksum = 0L
        repeat(10) { checksum = checksum xor block() }
        val samples = mutableListOf<Double>()
        var iterations = 0
        while (iterations < maxIterations) {
            val batch = min(50, maxIterations - iterations)
            repeat(batch) {
                val start = System.nanoTime()
                checksum = checksum xor block()
                samples.add((System.nanoTime() - start).toDouble())
                iterations++
            }
            if (iterations >= minIterations) {
                val stats = SampleStats.of(samples.toDoubleArray())
                val relativeError = stats.stdDev / sqrt(samples.size.toDouble()) / max(stats.mean, 1e-9)
                if (relativeError <= targetRelativeError) break
            }
        }
        return Result(name, SampleStats.of(samples.toDoubleArray()), checksum)
    }
}

/** Allocation/throughput helpers: operations per second from a timed block. */
public object Throughput {
    public fun opsPerSecond(
        operations: Long,
        nanos: Long,
    ): Double {
        require(nanos > 0) { "nanos must be positive" }
        return operations.toDouble() / nanos * 1e9
    }

    public fun formatRate(opsPerSecond: Double): String =
        when {
            opsPerSecond >= 1e9 -> "%.2f Gops/s".format(java.util.Locale.ROOT, opsPerSecond / 1e9)
            opsPerSecond >= 1e6 -> "%.2f Mops/s".format(java.util.Locale.ROOT, opsPerSecond / 1e6)
            opsPerSecond >= 1e3 -> "%.2f Kops/s".format(java.util.Locale.ROOT, opsPerSecond / 1e3)
            else -> "%.1f ops/s".format(java.util.Locale.ROOT, opsPerSecond)
        }

    public fun formatBytesPerSecond(bytesPerSecond: Double): String =
        when {
            bytesPerSecond >= 1e9 -> "%.2f GB/s".format(java.util.Locale.ROOT, bytesPerSecond / 1e9)
            bytesPerSecond >= 1e6 -> "%.2f MB/s".format(java.util.Locale.ROOT, bytesPerSecond / 1e6)
            bytesPerSecond >= 1e3 -> "%.2f KB/s".format(java.util.Locale.ROOT, bytesPerSecond / 1e3)
            else -> "%.1f B/s".format(java.util.Locale.ROOT, bytesPerSecond)
        }
}

/** Frame budget tracker with hitch detection and rolling window stats. */
public class FrameBudgetTracker(
    public val targetFps: Double = 60.0,
    public val windowSize: Int = 240,
) {
    private val frameMillis = ArrayDeque<Double>()

    public var hitchCount: Int = 0
        private set
    public var totalFrames: Long = 0
        private set

    public val budgetMillis: Double get() = 1000.0 / targetFps

    public fun recordFrame(millis: Double) {
        require(millis >= 0) { "frame time must be >= 0" }
        frameMillis.addLast(millis)
        if (frameMillis.size > windowSize) frameMillis.removeFirst()
        totalFrames++
        if (millis > budgetMillis * 2) hitchCount++
    }

    public fun stats(): SampleStats? = if (frameMillis.isEmpty()) null else SampleStats.of(frameMillis.toDoubleArray())

    /** Fraction of frames within budget in the current window. */
    public fun withinBudgetFraction(): Double {
        if (frameMillis.isEmpty()) return 1.0
        return frameMillis.count { it <= budgetMillis }.toDouble() / frameMillis.size
    }

    /** 1% low FPS (average of slowest 1% of frames), a common smoothness metric. */
    public fun onePercentLowFps(): Double {
        if (frameMillis.isEmpty()) return targetFps
        val sorted = frameMillis.sortedDescending()
        val count = max(1, (sorted.size * 0.01).toInt())
        val worstAverage = sorted.take(count).average()
        return if (worstAverage <= 0) targetFps else 1000.0 / worstAverage
    }

    public fun report(): String {
        val stats = stats() ?: return "frames=0"
        return "frames=$totalFrames median=%.2fms p95=%.2fms p99=%.2fms 1%%low=%.1ffps " +
            "withinBudget=%.1f%% hitches=$hitchCount".format(
                java.util.Locale.ROOT,
                stats.median,
                stats.p95,
                stats.p99,
                onePercentLowFps(),
                withinBudgetFraction() * 100,
            )
    }
}

/** Simple CSV/JSON export of bench results for CI artifacts. */
public object BenchExport {
    public fun toCsv(results: List<BenchResult>): String {
        val builder = StringBuilder("name,iterations,p50_ns,p95_ns,mean_ns\n")
        for (result in results) {
            builder.append(
                "${result.name},${result.iterations},${result.p50Nanos},${result.p95Nanos},${result.meanNanos}\n",
            )
        }
        return builder.toString()
    }

    public fun toJson(results: List<BenchResult>): String {
        val entries =
            results.joinToString(",\n") { result ->
                "  {\"name\": \"${escapeJson(result.name)}\", \"iterations\": ${result.iterations}, " +
                    "\"p50_ns\": ${result.p50Nanos}, \"p95_ns\": ${result.p95Nanos}, \"mean_ns\": ${result.meanNanos}}"
            }
        return "[\n$entries\n]\n"
    }

    private fun escapeJson(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    /** Parses the CSV produced by [toCsv] back into results. */
    public fun fromCsv(csv: String): List<BenchResult> {
        val lines = csv.lines().filter { it.isNotBlank() }
        require(lines.isNotEmpty() && lines.first().startsWith("name,")) { "bad bench csv header" }
        return lines.drop(1).map { line ->
            val parts = line.split(",")
            require(parts.size == 5) { "bad bench csv line: $line" }
            BenchResult(
                name = parts[0],
                iterations = parts[1].toInt(),
                p50Nanos = parts[2].toLong(),
                p95Nanos = parts[3].toLong(),
                meanNanos = parts[4].toLong(),
            )
        }
    }
}

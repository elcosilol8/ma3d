package dev.ma3d.bench

/** Timing summary for one benchmark. Times are nanoseconds per iteration. */
public data class BenchResult(
    public val name: String,
    public val iterations: Int,
    public val p50Nanos: Long,
    public val p95Nanos: Long,
    public val meanNanos: Long,
) {
    public fun toLine(): String = "$name iterations=$iterations p50=${p50Nanos}ns p95=${p95Nanos}ns mean=${meanNanos}ns"
}

/**
 * Minimal benchmark harness. Warmup runs are discarded, samples are sorted,
 * and percentiles are nearest-rank. Numbers from a shared VM are labeled as
 * such by callers; this harness only measures.
 */
public object Bench {
    public fun measure(
        name: String,
        warmup: Int = 3,
        iterations: Int = 20,
        block: () -> Unit,
    ): BenchResult {
        require(iterations > 0) { "iterations must be positive" }
        repeat(warmup.coerceAtLeast(0)) { block() }
        val samples = LongArray(iterations)
        for (i in 0 until iterations) {
            val start = System.nanoTime()
            block()
            samples[i] = System.nanoTime() - start
        }
        samples.sort()

        fun percentile(p: Double): Long {
            val index = ((p * iterations).toInt()).coerceIn(0, iterations - 1)
            return samples[index]
        }
        return BenchResult(
            name = name,
            iterations = iterations,
            p50Nanos = percentile(0.50),
            p95Nanos = percentile(0.95),
            meanNanos = samples.sum() / iterations,
        )
    }
}

/** Frame-time recorder with budget evaluation for slice reports. */
public class FrameTimes(
    public val budgetMillis: Double = 16.6,
) {
    private val samplesMillis = mutableListOf<Double>()

    public fun record(millis: Double) {
        require(millis >= 0.0) { "frame time must not be negative" }
        samplesMillis.add(millis)
    }

    public val count: Int get() = samplesMillis.size

    public fun p50(): Double = percentile(0.50)

    public fun p95(): Double = percentile(0.95)

    public fun overBudgetCount(): Int = samplesMillis.count { it > budgetMillis }

    public fun report(): String =
        "frames=$count p50=${format(p50())}ms p95=${format(p95())}ms " +
            "budget=${format(budgetMillis)}ms over=${overBudgetCount()}"

    private fun percentile(p: Double): Double {
        if (samplesMillis.isEmpty()) return 0.0
        val sorted = samplesMillis.sorted()
        val index = ((p * sorted.size).toInt()).coerceIn(0, sorted.size - 1)
        return sorted[index]
    }

    private fun format(value: Double): String = String.format(java.util.Locale.ROOT, "%.2f", value)
}

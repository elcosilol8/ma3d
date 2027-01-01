package dev.ma3d.bench

import kotlin.math.abs

/*
 * Performance regression gate, span-tree profiling and CI reporting.
 *
 * The existing bench module measures and compares; this file turns those
 * numbers into a gate CI can enforce (median + p95 + allocation budgets per
 * benchmark), a flame-style span tree for finding where frame time goes,
 * and Markdown/JSON reports for pull requests. No telemetry: reports are
 * files the developer or CI produces locally.
 */

/** Budgets one benchmark must stay within. */
public data class PerfBudget(
    public val name: String,
    public val maxMedianNanos: Long,
    public val maxP95Nanos: Long,
    public val maxAllocBytesPerOp: Long = Long.MAX_VALUE,
    public val maxRegressionRatio: Double = 1.10,
) {
    init {
        require(maxMedianNanos > 0L && maxP95Nanos >= maxMedianNanos) {
            "p95 budget must be at least the median budget"
        }
        require(maxRegressionRatio >= 1.0) { "regression ratio must be >= 1" }
    }
}

/** Measured result for one benchmark. */
public data class PerfMeasurement(
    public val name: String,
    public val samplesNanos: List<Long>,
    public val allocBytesPerOp: Long = 0L,
) {
    public val medianNanos: Long
        get() = percentile(50.0)

    public val p95Nanos: Long
        get() = percentile(95.0)

    public val minNanos: Long get() = samplesNanos.minOrNull() ?: 0L

    public fun percentile(percent: Double): Long {
        if (samplesNanos.isEmpty()) return 0L
        val sorted = samplesNanos.sorted()
        val index =
            ((percent / 100.0) * (sorted.size - 1))
                .toInt()
                .coerceIn(0, sorted.size - 1)
        return sorted[index]
    }

    /** Coefficient of variation; high values mean noisy measurements. */
    public fun coefficientOfVariation(): Double {
        if (samplesNanos.size < 2) return 0.0
        val mean = samplesNanos.average()
        if (mean == 0.0) return 0.0
        val variance =
            samplesNanos.sumOf { (it - mean) * (it - mean) } / samplesNanos.size
        return kotlin.math.sqrt(variance) / mean
    }

    public fun isNoisy(threshold: Double = 0.15): Boolean = coefficientOfVariation() > threshold
}

/** One gate finding for a benchmark. */
public data class PerfFinding(
    public val name: String,
    public val passed: Boolean,
    public val problems: List<String>,
    public val medianNanos: Long,
    public val p95Nanos: Long,
    public val baselineMedianNanos: Long? = null,
) {
    public val regressionRatio: Double?
        get() =
            baselineMedianNanos
                ?.takeIf { it > 0L }
                ?.let { medianNanos.toDouble() / it }

    public fun describe(): String {
        val status = if (passed) "PASS" else "FAIL"
        val regression =
            regressionRatio?.let { " (${formatRatio(it)} vs baseline)" } ?: ""
        val base = "$status $name: median ${medianNanos / 1000}us, p95 ${p95Nanos / 1000}us$regression"
        return if (problems.isEmpty()) base else base + " — " + problems.joinToString("; ")
    }

    private fun formatRatio(ratio: Double): String {
        val percent = (ratio - 1.0) * 100.0
        val sign = if (percent >= 0) "+" else ""
        return "$sign${(percent * 10).toInt() / 10.0}%"
    }
}

/**
 * The CI performance gate: absolute budgets plus regression ratio against a
 * stored baseline. Noisy measurements fail as "inconclusive" problems so CI
 * re-runs instead of merging on noise.
 */
public class PerfGate(
    budgets: List<PerfBudget>,
) {
    private val budgetsByName: Map<String, PerfBudget> = budgets.associateBy { it.name }

    public fun evaluate(
        measurements: List<PerfMeasurement>,
        baselines: Map<String, Long> = emptyMap(),
    ): List<PerfFinding> =
        measurements.map { measurement ->
            val budget = budgetsByName[measurement.name]
            val problems = mutableListOf<String>()
            if (budget == null) {
                problems += "no budget defined for '${measurement.name}'"
            } else {
                if (measurement.medianNanos > budget.maxMedianNanos) {
                    problems += "median ${measurement.medianNanos}ns exceeds budget ${budget.maxMedianNanos}ns"
                }
                if (measurement.p95Nanos > budget.maxP95Nanos) {
                    problems += "p95 ${measurement.p95Nanos}ns exceeds budget ${budget.maxP95Nanos}ns"
                }
                if (measurement.allocBytesPerOp > budget.maxAllocBytesPerOp) {
                    problems += "alloc ${measurement.allocBytesPerOp}B/op exceeds budget ${budget.maxAllocBytesPerOp}B/op"
                }
                val baseline = baselines[measurement.name]
                if (baseline != null && baseline > 0L) {
                    val ratio = measurement.medianNanos.toDouble() / baseline
                    if (ratio > budget.maxRegressionRatio) {
                        problems += "regression ratio $ratio exceeds ${budget.maxRegressionRatio}"
                    }
                }
            }
            if (measurement.isNoisy()) {
                problems += "measurement noisy (CV ${measurement.coefficientOfVariation()}), re-run"
            }
            if (measurement.samplesNanos.size < 5) {
                problems += "only ${measurement.samplesNanos.size} samples, need at least 5"
            }
            PerfFinding(
                name = measurement.name,
                passed = problems.isEmpty(),
                problems = problems,
                medianNanos = measurement.medianNanos,
                p95Nanos = measurement.p95Nanos,
                baselineMedianNanos = baselines[measurement.name],
            )
        }

    public fun gatePasses(findings: List<PerfFinding>): Boolean = findings.all { it.passed }

    /** Markdown report for a pull-request comment. */
    public fun markdownReport(findings: List<PerfFinding>): String {
        val builder = StringBuilder()
        builder.appendLine("## Performance gate")
        builder.appendLine()
        builder.appendLine("| Benchmark | Median | p95 | vs baseline | Result |")
        builder.appendLine("|---|---|---|---|---|")
        for (finding in findings) {
            val regression =
                finding.regressionRatio?.let {
                    val percent = (it - 1.0) * 100.0
                    val sign = if (percent >= 0) "+" else ""
                    "$sign${(percent * 10).toInt() / 10.0}%"
                } ?: "—"
            builder.appendLine(
                "| ${finding.name} | ${finding.medianNanos / 1000}us | " +
                    "${finding.p95Nanos / 1000}us | $regression | " +
                    "${if (finding.passed) "PASS" else "FAIL"} |",
            )
        }
        val failures = findings.filter { !it.passed }
        if (failures.isNotEmpty()) {
            builder.appendLine()
            builder.appendLine("### Failures")
            for (failure in failures) {
                for (problem in failure.problems) {
                    builder.appendLine("- **${failure.name}**: $problem")
                }
            }
        }
        return builder.toString()
    }

    /** JSON report for CI artifacts (hand-rolled; bench has no JSON dep). */
    public fun jsonReport(findings: List<PerfFinding>): String {
        val builder = StringBuilder()
        builder.append("{\"passed\":").append(gatePasses(findings)).append(",\"findings\":[")
        findings.forEachIndexed { index, finding ->
            if (index > 0) builder.append(',')
            builder.append("{\"name\":\"").append(escapeJson(finding.name)).append('"')
            builder.append(",\"passed\":").append(finding.passed)
            builder.append(",\"medianNanos\":").append(finding.medianNanos)
            builder.append(",\"p95Nanos\":").append(finding.p95Nanos)
            builder.append(",\"problems\":[")
            finding.problems.forEachIndexed { problemIndex, problem ->
                if (problemIndex > 0) builder.append(',')
                builder.append('"').append(escapeJson(problem)).append('"')
            }
            builder.append("]}")
        }
        builder.append("]}")
        return builder.toString()
    }

    private fun escapeJson(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
}

/** One node of a span tree (flame graph data). */
public class SpanNode(
    public val name: String,
) {
    public var selfNanos: Long = 0L
        internal set
    public var totalNanos: Long = 0L
        internal set
    public var callCount: Int = 0
        internal set

    private val childrenByName = LinkedHashMap<String, SpanNode>()

    public val children: List<SpanNode> get() = childrenByName.values.toList()

    internal fun child(name: String): SpanNode = childrenByName.getOrPut(name) { SpanNode(name) }

    /** Share of the root total, for flame widths. */
    public fun shareOf(rootTotalNanos: Long): Double = if (rootTotalNanos <= 0L) 0.0 else totalNanos.toDouble() / rootTotalNanos

    /** Hottest path from this node down, following total time. */
    public fun hottestPath(): List<SpanNode> {
        val path = mutableListOf(this)
        var current = this
        while (true) {
            val hottest = current.children.maxByOrNull { it.totalNanos } ?: break
            path += hottest
            current = hottest
        }
        return path
    }

    /** Indented text flame tree, hottest children first. */
    public fun render(indent: String = ""): String {
        val builder = StringBuilder()
        builder.appendLine(
            "$indent$name total=${totalNanos / 1000}us self=${selfNanos / 1000}us calls=$callCount",
        )
        for (child in children.sortedByDescending { it.totalNanos }) {
            builder.append(child.render("$indent  "))
        }
        return builder.toString()
    }
}

/**
 * Span profiler: nested begin/end spans aggregated into a tree. Uses an
 * injectable clock so tests are deterministic and overhead is measurable.
 */
public class SpanProfiler(
    public val clock: NanoClock = SystemNanoClock,
) {
    public val root: SpanNode = SpanNode("root")

    private class OpenSpan(
        val node: SpanNode,
        val startNanos: Long,
        var childNanos: Long = 0L,
    )

    private val stack = ArrayDeque<OpenSpan>()

    public val depth: Int get() = stack.size

    public fun begin(name: String) {
        val parent = stack.lastOrNull()?.node ?: root
        stack.addLast(OpenSpan(parent.child(name), clock.nowNanos()))
    }

    /** Ends the innermost span; returns its total nanoseconds. */
    public fun end(): Long {
        val open = stack.removeLastOrNull() ?: return 0L
        val total = (clock.nowNanos() - open.startNanos).coerceAtLeast(0L)
        open.node.totalNanos += total
        open.node.selfNanos += (total - open.childNanos).coerceAtLeast(0L)
        open.node.callCount++
        stack.lastOrNull()?.let { it.childNanos += total }
        if (stack.isEmpty()) {
            root.totalNanos += total
            root.callCount++
        }
        return total
    }

    /** Runs [block] inside a span, even when it throws. */
    public fun <T> span(
        name: String,
        block: () -> T,
    ): T {
        begin(name)
        try {
            return block()
        } finally {
            end()
        }
    }

    public fun reset() {
        stack.clear()
        root.totalNanos = 0L
        root.selfNanos = 0L
        root.callCount = 0
    }

    /** Top self-time consumers across the whole tree. */
    public fun topSelfTime(limit: Int = 10): List<SpanNode> {
        val all = mutableListOf<SpanNode>()

        fun visit(node: SpanNode) {
            if (node !== root) all += node
            node.children.forEach(::visit)
        }
        visit(root)
        return all.sortedByDescending { it.selfNanos }.take(limit)
    }
}

/**
 * Measurement harness with warmup detection: runs a block until timings
 * stabilize (JIT warm) or the warmup cap hits, then collects samples with
 * outlier trimming. Clock is injectable for deterministic tests.
 */
public class MeasurementHarness(
    public val clock: NanoClock = SystemNanoClock,
    public val warmupMaxIterations: Int = 50,
    public val stabilityWindow: Int = 5,
    public val stabilityCvThreshold: Double = 0.05,
) {
    public data class Outcome(
        public val measurement: PerfMeasurement,
        public val warmupIterations: Int,
        public val trimmedOutliers: Int,
    )

    /**
     * Measures [block]. [allocBytesPerOp] is supplied by the caller (the
     * harness cannot see allocations without instrumentation).
     */
    public fun measure(
        name: String,
        samples: Int = 15,
        allocBytesPerOp: Long = 0L,
        block: () -> Unit,
    ): Outcome {
        require(samples >= 1) { "samples must be positive" }
        val warmupTimes = mutableListOf<Long>()
        var warmupIterations = 0
        while (warmupIterations < warmupMaxIterations) {
            val start = clock.nowNanos()
            block()
            warmupTimes += clock.nowNanos() - start
            warmupIterations++
            if (warmupTimes.size >= stabilityWindow) {
                val window = warmupTimes.takeLast(stabilityWindow)
                if (coefficientOfVariation(window) <= stabilityCvThreshold) break
            }
        }
        val rawSamples = mutableListOf<Long>()
        repeat(samples) {
            val start = clock.nowNanos()
            block()
            rawSamples += clock.nowNanos() - start
        }
        val trimmed = trimOutliers(rawSamples)
        return Outcome(
            measurement =
                PerfMeasurement(
                    name = name,
                    samplesNanos = trimmed,
                    allocBytesPerOp = allocBytesPerOp,
                ),
            warmupIterations = warmupIterations,
            trimmedOutliers = rawSamples.size - trimmed.size,
        )
    }

    /** Removes samples beyond 3 median-absolute-deviations from the median. */
    public fun trimOutliers(samples: List<Long>): List<Long> {
        if (samples.size < 5) return samples
        val sorted = samples.sorted()
        val median = sorted[sorted.size / 2]
        val deviations = samples.map { abs(it - median) }.sorted()
        val mad = deviations[deviations.size / 2].coerceAtLeast(1L)
        val kept = samples.filter { abs(it - median) <= 3L * mad }
        return if (kept.size >= 3) kept else samples
    }

    private fun coefficientOfVariation(values: List<Long>): Double {
        if (values.size < 2) return 0.0
        val mean = values.average()
        if (mean == 0.0) return 0.0
        val variance = values.sumOf { (it - mean) * (it - mean) } / values.size
        return kotlin.math.sqrt(variance) / mean
    }
}

/** Frame-time budget check over a captured frame series. */
public object FrameBudgetGate {
    public data class Verdict(
        public val targetFps: Int,
        public val frameCount: Int,
        public val medianMillis: Double,
        public val p95Millis: Double,
        public val p99Millis: Double,
        public val jankFrames: Int,
        public val passed: Boolean,
    ) {
        public fun describe(): String =
            "frame budget ${targetFps}fps over $frameCount frames: " +
                "median ${medianMillis}ms p95 ${p95Millis}ms p99 ${p99Millis}ms " +
                "jank $jankFrames -> ${if (passed) "PASS" else "FAIL"}"
    }

    /**
     * Passes when p95 fits the frame budget and jank (frames over 2x budget)
     * stays under [maxJankPercent]. Median alone hides stutter; p95/p99 and
     * jank are what players feel.
     */
    public fun evaluate(
        frameMillis: List<Double>,
        targetFps: Int = 60,
        maxJankPercent: Double = 1.0,
    ): Verdict {
        require(targetFps > 0) { "targetFps must be positive" }
        val budgetMillis = 1000.0 / targetFps
        if (frameMillis.isEmpty()) {
            return Verdict(targetFps, 0, 0.0, 0.0, 0.0, 0, passed = false)
        }
        val sorted = frameMillis.sorted()

        fun percentile(percent: Double): Double {
            val index =
                ((percent / 100.0) * (sorted.size - 1))
                    .toInt()
                    .coerceIn(0, sorted.size - 1)
            return sorted[index]
        }
        val jank = frameMillis.count { it > budgetMillis * 2.0 }
        val jankPercent = jank * 100.0 / frameMillis.size
        val p95 = percentile(95.0)
        return Verdict(
            targetFps = targetFps,
            frameCount = frameMillis.size,
            medianMillis = percentile(50.0),
            p95Millis = p95,
            p99Millis = percentile(99.0),
            jankFrames = jank,
            passed = p95 <= budgetMillis && jankPercent <= maxJankPercent,
        )
    }
}

/** Allocation budget tracking per system, with a leak-growth detector. */
public class AllocationTracker {
    private val totalsBySystem = LinkedHashMap<String, Long>()
    private val countsBySystem = LinkedHashMap<String, Long>()
    private val historyBySystem = LinkedHashMap<String, MutableList<Long>>()

    public fun record(
        system: String,
        bytes: Long,
    ) {
        require(bytes >= 0L) { "bytes must not be negative" }
        totalsBySystem[system] = (totalsBySystem[system] ?: 0L) + bytes
        countsBySystem[system] = (countsBySystem[system] ?: 0L) + 1L
        historyBySystem.getOrPut(system) { mutableListOf() } += bytes
    }

    public fun totalBytes(system: String): Long = totalsBySystem[system] ?: 0L

    public fun meanBytes(system: String): Double {
        val count = countsBySystem[system] ?: 0L
        return if (count == 0L) 0.0 else totalBytes(system).toDouble() / count
    }

    public fun systems(): List<String> = totalsBySystem.keys.sorted()

    /**
     * Leak suspect: mean of the second half of samples exceeds the first
     * half by [growthRatio] — allocations that grow every frame.
     */
    public fun isGrowing(
        system: String,
        growthRatio: Double = 1.5,
    ): Boolean {
        val history = historyBySystem[system] ?: return false
        if (history.size < 10) return false
        val half = history.size / 2
        val firstMean = history.take(half).average()
        val secondMean = history.drop(half).average()
        return firstMean > 0.0 && secondMean > firstMean * growthRatio
    }

    public fun report(): String =
        systems().joinToString("\n") { system ->
            "$system: total ${totalBytes(system)}B mean ${meanBytes(system)}B" +
                if (isGrowing(system)) " GROWING (leak suspect)" else ""
        }
}

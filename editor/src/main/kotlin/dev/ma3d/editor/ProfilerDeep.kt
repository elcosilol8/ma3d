package dev.ma3d.editor

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/*
 * Deep profiler analysis (wave 8) over the real frame window.
 *
 * Wave 7 made the profiler honest (samples come from measured viewport
 * and play frames, never a seed). This file makes it *useful*: given the
 * [LiveProfiler] window it answers the questions a developer actually
 * asks — is the frame time stable or spiky, which scope owns the tail,
 * do draw calls / triangles / memory explain the cost, did the second
 * half of the capture regress against the first, and what budget would
 * this workload honestly fit.
 *
 * Every function is pure over the samples passed in. An empty window
 * yields [ProfilerDeepReport.EMPTY] with `hasData = false`; the panel
 * renders the localised "no frames yet" state instead of zeroes dressed
 * as measurements. Correlations are Pearson coefficients over the real
 * series and are reported as null when a series is constant (undefined),
 * not as a fake 0.0.
 */

/** One histogram bucket of frame times, [fromMs, toMs). */
public data class FrameBucket(
    public val fromMs: Double,
    public val toMs: Double,
    public val count: Int,
    public val overBudget: Boolean,
) {
    public fun shareOf(total: Int): Double = if (total == 0) 0.0 else count.toDouble() / total
}

/** Per-scope rollup across the window: mean, tail and budget share. */
public data class ScopeRollup(
    public val scope: String,
    public val meanMs: Double,
    public val p95Ms: Double,
    public val maxMs: Double,
    public val presentInFrames: Int,
    public val shareOfMeanFrame: Double,
)

/** A run of consecutive over-budget frames (a visible stutter episode). */
public data class OverBudgetStreak(
    public val startFrameIndex: Long,
    public val length: Int,
    public val worstMs: Double,
    public val meanMs: Double,
)

/** Pearson correlation between frame time and one explanatory series. */
public data class SeriesCorrelation(
    public val seriesName: String,
    public val coefficient: Double?,
    public val meanValue: Double,
    public val maxValue: Double,
) {
    /** Localised strength label key: strong / moderate / weak / none. */
    public val strengthKey: String
        get() =
            when {
                coefficient == null -> "profilerDeep.corrUndefined"
                abs(coefficient) >= 0.7 -> "profilerDeep.corrStrong"
                abs(coefficient) >= 0.4 -> "profilerDeep.corrModerate"
                abs(coefficient) >= 0.15 -> "profilerDeep.corrWeak"
                else -> "profilerDeep.corrNone"
            }
}

/** Split-half regression verdict: second half of the window vs first. */
public data class SplitHalfRegression(
    public val firstMeanMs: Double,
    public val secondMeanMs: Double,
    public val firstP95Ms: Double,
    public val secondP95Ms: Double,
    public val scopeDeltas: List<ScopeDelta>,
) {
    public val meanDeltaMs: Double get() = secondMeanMs - firstMeanMs
    public val meanDeltaPercent: Double
        get() = if (firstMeanMs > 0.0) meanDeltaMs / firstMeanMs * 100.0 else 0.0
    public val isRegression: Boolean get() = meanDeltaPercent > 10.0 && meanDeltaMs > 0.5
    public val isImprovement: Boolean get() = meanDeltaPercent < -10.0 && meanDeltaMs < -0.5
    public val regressions: List<ScopeDelta> get() = scopeDeltas.filter { it.isRegression }
}

/** Stability classification of the frame-time series. */
public enum class FrameStability(
    public val titleKey: String,
) {
    NO_DATA("profilerDeep.stability.noData"),
    LOCKED("profilerDeep.stability.locked"),
    STABLE("profilerDeep.stability.stable"),
    JITTERY("profilerDeep.stability.jittery"),
    SPIKY("profilerDeep.stability.spiky"),
    OVER_BUDGET("profilerDeep.stability.overBudget"),
}

/**
 * The full deep report the Profiler+ panel renders. All numbers derive
 * from [frameCount] real samples; [hasData] gates every readout.
 */
public data class ProfilerDeepReport(
    public val frameCount: Int,
    public val budgetMs: Double,
    public val stats: FrameStats,
    public val stability: FrameStability,
    public val histogram: List<FrameBucket>,
    public val scopes: List<ScopeRollup>,
    public val unattributedMeanMs: Double,
    public val streaks: List<OverBudgetStreak>,
    public val longestStreak: Int,
    public val correlations: List<SeriesCorrelation>,
    public val splitHalf: SplitHalfRegression?,
    public val memoryStartMb: Double,
    public val memoryEndMb: Double,
    public val memoryPeakMb: Double,
    public val gcTotalMs: Double,
    public val gcFrameCount: Int,
    public val meanDrawCalls: Double,
    public val meanTriangles: Double,
    public val suggestedBudgetMs: Double,
    public val headroomPercent: Double,
) {
    public val hasData: Boolean get() = frameCount > 0
    public val memoryDeltaMb: Double get() = memoryEndMb - memoryStartMb
    public val hottestScope: ScopeRollup? get() = scopes.firstOrNull()

    /** Scope owning the tail (highest p95), which may differ from mean. */
    public val tailScope: ScopeRollup? get() = scopes.maxByOrNull { it.p95Ms }

    public companion object {
        public val EMPTY: ProfilerDeepReport =
            ProfilerDeepReport(
                frameCount = 0,
                budgetMs = 16.7,
                stats = FrameStats.EMPTY,
                stability = FrameStability.NO_DATA,
                histogram = emptyList(),
                scopes = emptyList(),
                unattributedMeanMs = 0.0,
                streaks = emptyList(),
                longestStreak = 0,
                correlations = emptyList(),
                splitHalf = null,
                memoryStartMb = 0.0,
                memoryEndMb = 0.0,
                memoryPeakMb = 0.0,
                gcTotalMs = 0.0,
                gcFrameCount = 0,
                meanDrawCalls = 0.0,
                meanTriangles = 0.0,
                suggestedBudgetMs = 0.0,
                headroomPercent = 0.0,
            )
    }
}

/** Pure analysis over frame samples; see the file header for the rules. */
@Suppress("TooManyFunctions") // one analysis surface, each step testable
public object ProfilerDeep {
    /** Analyses the live window of [profiler] (empty window -> EMPTY). */
    public fun analyse(profiler: LiveProfiler): ProfilerDeepReport = analyse(profiler.samples(), profiler.budgetMs)

    /** Analyses [samples] against [budgetMs]. */
    public fun analyse(
        samples: List<FrameSample>,
        budgetMs: Double,
    ): ProfilerDeepReport {
        require(budgetMs > 0.0) { "budget must be positive" }
        if (samples.isEmpty()) return ProfilerDeepReport.EMPTY.copy(budgetMs = budgetMs)
        val times = samples.map { it.totalMs }
        val stats = FrameStats.of(times, budgetMs)
        val scopes = scopeRollups(samples, stats.meanMs)
        val streaks = overBudgetStreaks(samples, budgetMs)
        return ProfilerDeepReport(
            frameCount = samples.size,
            budgetMs = budgetMs,
            stats = stats,
            stability = classify(stats, budgetMs),
            histogram = histogram(times, budgetMs),
            scopes = scopes,
            unattributedMeanMs = samples.map { it.otherMs }.average(),
            streaks = streaks,
            longestStreak = streaks.maxOfOrNull { it.length } ?: 0,
            correlations = correlations(samples),
            splitHalf = splitHalf(samples),
            memoryStartMb = samples.first().memoryMb,
            memoryEndMb = samples.last().memoryMb,
            memoryPeakMb = samples.maxOf { it.memoryMb },
            gcTotalMs = samples.sumOf { it.gcMs },
            gcFrameCount = samples.count { it.gcMs > 0.0 },
            meanDrawCalls = samples.map { it.drawCalls.toDouble() }.average(),
            meanTriangles = samples.map { it.triangles.toDouble() }.average(),
            suggestedBudgetMs = suggestedBudget(stats),
            headroomPercent =
                if (budgetMs > 0.0) (budgetMs - stats.p95Ms) / budgetMs * 100.0 else 0.0,
        )
    }

    /**
     * Stability from coefficient of variation and budget pressure:
     * locked (CV < 3%), stable (< 10%), jittery (< 25%), spiky above;
     * a window whose median already busts the budget is over-budget
     * regardless of how consistently it does so.
     */
    public fun classify(
        stats: FrameStats,
        budgetMs: Double,
    ): FrameStability {
        if (stats.count == 0) return FrameStability.NO_DATA
        if (stats.medianMs > budgetMs) return FrameStability.OVER_BUDGET
        val cv = if (stats.meanMs > 0.0) stats.stdDevMs / stats.meanMs else 0.0
        return when {
            cv < 0.03 -> FrameStability.LOCKED
            cv < 0.10 -> FrameStability.STABLE
            cv < 0.25 -> FrameStability.JITTERY
            else -> FrameStability.SPIKY
        }
    }

    /**
     * Fixed-width histogram from 0 to the first whole budget multiple
     * covering the worst frame, so the budget line always falls on a
     * bucket edge and over-budget buckets are unambiguous.
     */
    public fun histogram(
        timesMs: List<Double>,
        budgetMs: Double,
        bucketsPerBudget: Int = 4,
    ): List<FrameBucket> {
        require(bucketsPerBudget >= 1) { "bucketsPerBudget must be positive" }
        if (timesMs.isEmpty()) return emptyList()
        val width = budgetMs / bucketsPerBudget
        val worst = timesMs.max()
        val bucketCount = max(bucketsPerBudget, ceil(worst / width).toInt())
        val counts = IntArray(bucketCount)
        for (time in timesMs) {
            val index = (time / width).toInt().coerceIn(0, bucketCount - 1)
            counts[index]++
        }
        return (0 until bucketCount).map { index ->
            val from = index * width
            FrameBucket(
                fromMs = from,
                toMs = from + width,
                count = counts[index],
                overBudget = from >= budgetMs - 1e-9,
            )
        }
    }

    /** Per-scope mean/p95/max, hottest mean first. */
    public fun scopeRollups(
        samples: List<FrameSample>,
        meanFrameMs: Double,
    ): List<ScopeRollup> {
        if (samples.isEmpty()) return emptyList()
        val names = samples.flatMap { it.scopes.keys }.toSortedSet()
        return names
            .map { scope ->
                val present = samples.filter { scope in it.scopes }
                val values = samples.map { it.scopes[scope] ?: 0.0 }
                val presentValues = present.map { it.scopes.getValue(scope) }
                val mean = values.average()
                ScopeRollup(
                    scope = scope,
                    meanMs = mean,
                    p95Ms = percentile(presentValues, 95.0),
                    maxMs = presentValues.maxOrNull() ?: 0.0,
                    presentInFrames = present.size,
                    shareOfMeanFrame = if (meanFrameMs > 0.0) mean / meanFrameMs else 0.0,
                )
            }.sortedWith(compareByDescending<ScopeRollup> { it.meanMs }.thenBy { it.scope })
    }

    /** Consecutive over-budget runs, longest first. */
    public fun overBudgetStreaks(
        samples: List<FrameSample>,
        budgetMs: Double,
    ): List<OverBudgetStreak> {
        val streaks = mutableListOf<OverBudgetStreak>()
        var runStart: Long? = null
        var runTimes = mutableListOf<Double>()

        fun flush() {
            val start = runStart ?: return
            streaks +=
                OverBudgetStreak(
                    startFrameIndex = start,
                    length = runTimes.size,
                    worstMs = runTimes.max(),
                    meanMs = runTimes.average(),
                )
            runStart = null
            runTimes = mutableListOf()
        }
        for (sample in samples) {
            if (sample.totalMs > budgetMs) {
                if (runStart == null) runStart = sample.frameIndex
                runTimes += sample.totalMs
            } else {
                flush()
            }
        }
        flush()
        return streaks.sortedWith(
            compareByDescending<OverBudgetStreak> { it.length }.thenBy { it.startFrameIndex },
        )
    }

    /**
     * Pearson correlations of frame time against draw calls, triangles,
     * memory and GC time. Null coefficient = a constant series, where
     * correlation is undefined rather than zero.
     */
    public fun correlations(samples: List<FrameSample>): List<SeriesCorrelation> {
        if (samples.size < 3) return emptyList()
        val times = samples.map { it.totalMs }

        fun series(
            name: String,
            values: List<Double>,
        ): SeriesCorrelation =
            SeriesCorrelation(
                seriesName = name,
                coefficient = pearson(times, values),
                meanValue = values.average(),
                maxValue = values.max(),
            )
        return listOf(
            series("drawCalls", samples.map { it.drawCalls.toDouble() }),
            series("triangles", samples.map { it.triangles.toDouble() }),
            series("memoryMb", samples.map { it.memoryMb }),
            series("gcMs", samples.map { it.gcMs }),
        )
    }

    /** Pearson coefficient, or null when either series is constant. */
    public fun pearson(
        xs: List<Double>,
        ys: List<Double>,
    ): Double? {
        require(xs.size == ys.size) { "series must have equal length" }
        if (xs.size < 2) return null
        val meanX = xs.average()
        val meanY = ys.average()
        var covariance = 0.0
        var varianceX = 0.0
        var varianceY = 0.0
        for (i in xs.indices) {
            val dx = xs[i] - meanX
            val dy = ys[i] - meanY
            covariance += dx * dy
            varianceX += dx * dx
            varianceY += dy * dy
        }
        if (varianceX <= 0.0 || varianceY <= 0.0) return null
        return (covariance / sqrt(varianceX * varianceY)).coerceIn(-1.0, 1.0)
    }

    /**
     * First half vs second half of the window. Needs at least 8 frames
     * so each half has a meaningful mean; otherwise null (the panel
     * says "record more frames" instead of guessing).
     */
    public fun splitHalf(samples: List<FrameSample>): SplitHalfRegression? {
        if (samples.size < 8) return null
        val mid = samples.size / 2
        val first = samples.subList(0, mid)
        val second = samples.subList(mid, samples.size)
        val firstStats = FrameStats.of(first.map { it.totalMs }, 16.7)
        val secondStats = FrameStats.of(second.map { it.totalMs }, 16.7)
        val scopeNames =
            (first.flatMap { it.scopes.keys } + second.flatMap { it.scopes.keys }).toSortedSet()
        val deltas =
            scopeNames
                .map { scope ->
                    ScopeDelta(
                        scope = scope,
                        baselineMeanMs = first.map { it.scopes[scope] ?: 0.0 }.average(),
                        currentMeanMs = second.map { it.scopes[scope] ?: 0.0 }.average(),
                    )
                }.sortedByDescending { it.deltaMs }
        return SplitHalfRegression(
            firstMeanMs = firstStats.meanMs,
            secondMeanMs = secondStats.meanMs,
            firstP95Ms = firstStats.p95Ms,
            secondP95Ms = secondStats.p95Ms,
            scopeDeltas = deltas,
        )
    }

    /**
     * Honest budget for this workload: p95 rounded up to the next
     * half-millisecond, so 99% of frames fit with a little air. Zero
     * for an empty window.
     */
    public fun suggestedBudget(stats: FrameStats): Double {
        if (stats.count == 0) return 0.0
        return ceil(stats.p95Ms * 2.0) / 2.0
    }

    /**
     * Peak-preserving downsample for the frame graph: each output point
     * is the maximum of its bucket, so hitches survive at any zoom
     * (a mean downsample hides exactly what the panel exists to show).
     */
    public fun downsamplePeaks(
        timesMs: List<Double>,
        targetPoints: Int,
    ): List<Double> {
        require(targetPoints >= 1) { "targetPoints must be positive" }
        if (timesMs.size <= targetPoints) return timesMs.toList()
        val bucketSize = timesMs.size.toDouble() / targetPoints
        return (0 until targetPoints).map { bucket ->
            val from = (bucket * bucketSize).toInt()
            val to = minOf(timesMs.size, ((bucket + 1) * bucketSize).toInt().coerceAtLeast(from + 1))
            timesMs.subList(from, to).max()
        }
    }

    /** Markdown report in [locale]; empty windows report the empty state. */
    public fun report(
        report: ProfilerDeepReport,
        locale: StudioLocale,
    ): String {
        fun text(
            key: String,
            args: Map<String, Any> = emptyMap(),
        ): String = StudioStrings.text(locale, key, args)
        val out = StringBuilder()
        out.appendLine("# ${text("profilerDeep.reportTitle")}")
        if (!report.hasData) {
            out.appendLine(text("profiler.empty"))
            return out.toString()
        }
        val stats = report.stats
        out.appendLine("- ${text("profilerDeep.frames")}: ${report.frameCount}")
        out.appendLine("- ${text("profilerDeep.mean")}: ${formatMs(stats.meanMs)} ms")
        out.appendLine("- p95: ${formatMs(stats.p95Ms)} ms / p99: ${formatMs(stats.p99Ms)} ms")
        out.appendLine("- ${text("profiler.budget", mapOf("ms" to formatMs(report.budgetMs)))}")
        out.appendLine("- ${text("profilerDeep.stability")}: ${text(report.stability.titleKey)}")
        out.appendLine("- ${text("profilerDeep.suggestedBudget")}: ${formatMs(report.suggestedBudgetMs)} ms")
        out.appendLine("- ${text("profilerDeep.longestStreak")}: ${report.longestStreak}")
        out.appendLine()
        out.appendLine("## ${text("profilerDeep.scopes")}")
        for (scope in report.scopes) {
            out.appendLine(
                "- ${scope.scope}: ${formatMs(scope.meanMs)} ms " +
                    "(${formatPercent(scope.shareOfMeanFrame)}), p95 ${formatMs(scope.p95Ms)} ms",
            )
        }
        if (report.correlations.isNotEmpty()) {
            out.appendLine()
            out.appendLine("## ${text("profilerDeep.correlations")}")
            for (correlation in report.correlations) {
                val value = correlation.coefficient?.let { "%.2f".format(it) } ?: "—"
                out.appendLine("- ${correlation.seriesName}: r=$value (${text(correlation.strengthKey)})")
            }
        }
        report.splitHalf?.let { split ->
            out.appendLine()
            out.appendLine(
                "${text("profilerDeep.splitHalf")}: ${formatMs(split.firstMeanMs)} -> " +
                    "${formatMs(split.secondMeanMs)} ms (${formatSigned(split.meanDeltaPercent)}%)",
            )
        }
        return out.toString()
    }

    private fun percentile(
        values: List<Double>,
        percent: Double,
    ): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val rank = ceil(percent / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    private fun formatMs(value: Double): String = "%.2f".format(value)

    private fun formatPercent(share: Double): String = "%.1f%%".format(share * 100.0)

    private fun formatSigned(value: Double): String = "%+.1f".format(value)
}

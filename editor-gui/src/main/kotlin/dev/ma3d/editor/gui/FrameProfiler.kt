package dev.ma3d.editor.gui

import kotlin.math.max
import kotlin.math.roundToInt

/*
 * Frame profiler model with per-scope budgets.
 *
 * The wave-3 profiler showed mean/max per scope. A frame budget is the
 * question that actually matters ("are we inside 16.7 ms, and who is
 * spending it"), so this model adds:
 * - a budget per scope (frame 16.7 ms, render 8 ms, physics 4 ms, …)
 *   with verdicts and headroom,
 * - percentile stats (p50/p95/p99) and 1%-low FPS from the frame scope,
 * - hitch detection: frames over budget, worst offenders, hitch rate,
 * - a bounded history ring for the sparkline/graph in the panel,
 * - text/CSV export for bug reports.
 *
 * Samples arrive from the viewport frame source (render time) and, once
 * the integrator wires the engine loop, from engine scopes. Seeded
 * deterministically by EditorGuiState so captures show a real profile.
 */

/** Budget for one profiler scope. */
public data class ScopeBudget(
    public val scope: String,
    public val budgetMillis: Double,
    public val colorArgb: Int,
) {
    init {
        require(scope.isNotBlank()) { "scope must not be blank" }
        require(budgetMillis > 0.0) { "budget must be positive" }
    }
}

/** One scope's row in the profiler panel. */
public data class ScopeReport(
    public val scope: String,
    public val sampleCount: Int,
    public val meanMillis: Double,
    public val p95Millis: Double,
    public val maxMillis: Double,
    public val budgetMillis: Double,
    public val verdict: FrameTimeStats.BudgetVerdict,
    /** Budget minus mean; negative means over budget. */
    public val headroomMillis: Double,
    /** Mean as a fraction of the frame budget (bar length). */
    public val frameShare: Double,
)

/** Frame profiler: scoped samples, budgets, hitches, history. */
public class FrameProfilerModel(
    public val capacityPerScope: Int = 600,
    budgets: List<ScopeBudget> = DEFAULT_BUDGETS,
) {
    private val samples: MutableMap<String, ArrayDeque<Double>> = mutableMapOf()
    private val budgetsByScope: MutableMap<String, ScopeBudget> =
        budgets.associateBy { it.scope }.toMutableMap()

    /** Total frames recorded into the frame scope. */
    public var framesRecorded: Long = 0L
        private set

    init {
        require(capacityPerScope >= 16) { "capacity must be >= 16" }
    }

    /** Records one sample for [scope]. */
    public fun record(
        scope: String,
        millis: Double,
    ) {
        require(scope.isNotBlank()) { "scope must not be blank" }
        require(millis >= 0.0 && millis.isFinite()) { "millis must be finite and >= 0" }
        val deque = samples.getOrPut(scope) { ArrayDeque() }
        deque.addLast(millis)
        while (deque.size > capacityPerScope) deque.removeFirst()
        if (scope == FRAME_SCOPE) framesRecorded++
    }

    /** Records a whole frame: total plus named sub-scopes. */
    public fun recordFrame(
        frameMillis: Double,
        subScopes: Map<String, Double> = emptyMap(),
    ) {
        record(FRAME_SCOPE, frameMillis)
        for ((scope, millis) in subScopes) {
            record(scope, millis)
        }
    }

    /** Sets/replaces the budget for [scope]. */
    public fun setBudget(
        scope: String,
        budgetMillis: Double,
    ) {
        val existing = budgetsByScope[scope]
        budgetsByScope[scope] =
            ScopeBudget(scope, budgetMillis, existing?.colorArgb ?: DEFAULT_SCOPE_COLOR)
    }

    /** Budget for [scope], or a share-of-frame default for unknown scopes. */
    public fun budgetFor(scope: String): ScopeBudget =
        budgetsByScope[scope]
            ?: ScopeBudget(scope, frameBudgetMillis() * 0.25, DEFAULT_SCOPE_COLOR)

    /** The frame scope's budget (16.7 ms unless retargeted, e.g. 8.3 for 120 Hz). */
    public fun frameBudgetMillis(): Double = budgetsByScope[FRAME_SCOPE]?.budgetMillis ?: (1000.0 / 60.0)

    /** Retargets the frame budget to [targetFps] (60, 90, 120, 144…). */
    public fun setTargetFps(targetFps: Double) {
        require(targetFps > 0.0) { "target fps must be positive" }
        setBudget(FRAME_SCOPE, 1000.0 / targetFps)
    }

    /** Scopes with samples, frame first, then by mean descending. */
    public fun scopes(): List<String> {
        val withSamples = samples.filterValues { it.isNotEmpty() }.keys
        return withSamples.sortedWith(
            compareBy<String> { if (it == FRAME_SCOPE) 0 else 1 }
                .thenByDescending { mean(it) }
                .thenBy { it },
        )
    }

    /** Raw samples for [scope], oldest first (sparkline data). */
    public fun history(scope: String): List<Double> = samples[scope]?.toList().orEmpty()

    public fun mean(scope: String): Double = samples[scope]?.average() ?: 0.0

    public fun max(scope: String): Double = samples[scope]?.maxOrNull() ?: 0.0

    /** Full statistics for [scope]. */
    public fun summary(scope: String): FrameTimeStats.Summary = FrameTimeStats.summarize(history(scope))

    /** Panel rows for every scope with samples. */
    public fun reports(): List<ScopeReport> {
        val frameBudget = frameBudgetMillis()
        return scopes().map { scope ->
            val summary = summary(scope)
            val budget = budgetFor(scope).budgetMillis
            ScopeReport(
                scope = scope,
                sampleCount = summary.count,
                meanMillis = summary.meanMillis,
                p95Millis = summary.p95Millis,
                maxMillis = summary.maxMillis,
                budgetMillis = budget,
                verdict = FrameTimeStats.verdict(summary.meanMillis, budget),
                headroomMillis = budget - summary.meanMillis,
                frameShare = if (frameBudget > 0.0) summary.meanMillis / frameBudget else 0.0,
            )
        }
    }

    /** Frame-scope summary (the headline numbers). */
    public fun frameSummary(): FrameTimeStats.Summary = summary(FRAME_SCOPE)

    /** Verdict of the mean frame time against the frame budget. */
    public fun frameVerdict(): FrameTimeStats.BudgetVerdict = FrameTimeStats.verdict(frameSummary().meanMillis, frameBudgetMillis())

    /** Frames that exceeded the frame budget, and their rate. */
    public fun hitchCount(): Int = FrameTimeStats.hitchCount(history(FRAME_SCOPE), frameBudgetMillis())

    /** Hitch rate 0..1 over recorded frames. */
    public fun hitchRate(): Double {
        val count = history(FRAME_SCOPE).size
        return if (count == 0) 0.0 else hitchCount().toDouble() / count
    }

    /** Worst (slowest) recorded frame times, descending. */
    public fun worstFrames(count: Int = 5): List<Double> = history(FRAME_SCOPE).sortedDescending().take(count)

    /**
     * Unaccounted frame time: frame mean minus the sum of sub-scope means.
     * A large value means time is going somewhere uninstrumented.
     */
    public fun unaccountedMillis(): Double {
        val frameMean = mean(FRAME_SCOPE)
        val subTotal = scopes().filter { it != FRAME_SCOPE }.sumOf { mean(it) }
        return max(0.0, frameMean - subTotal)
    }

    /** Drops all samples (budgets stay). */
    public fun clear() {
        samples.clear()
        framesRecorded = 0L
    }

    /** Deterministic text report for console/bug reports. */
    public fun reportText(): String {
        val builder = StringBuilder()
        val frame = frameSummary()
        builder.append("frame budget ").append(formatMillis(frameBudgetMillis())).append(" ms")
        builder.append("  mean ").append(formatMillis(frame.meanMillis))
        builder.append("  p95 ").append(formatMillis(frame.p95Millis))
        builder.append("  p99 ").append(formatMillis(frame.p99Millis))
        builder.append("  max ").append(formatMillis(frame.maxMillis))
        builder.append("  fps ").append(formatMillis(frame.fpsAtMean))
        builder.append("  1% low ").append(formatMillis(frame.onePercentLowFps))
        builder.append("  hitches ").append(hitchCount())
        builder.append('/').append(frame.count).append('\n')
        for (report in reports()) {
            builder.append(report.scope.padEnd(14))
            builder.append("mean ").append(formatMillis(report.meanMillis).padStart(7))
            builder.append("  p95 ").append(formatMillis(report.p95Millis).padStart(7))
            builder.append("  max ").append(formatMillis(report.maxMillis).padStart(7))
            builder.append("  budget ").append(formatMillis(report.budgetMillis).padStart(7))
            builder.append("  ").append(report.verdict.name).append('\n')
        }
        builder.append("unaccounted ").append(formatMillis(unaccountedMillis())).append(" ms\n")
        return builder.toString()
    }

    /** CSV of scope reports (header + one row per scope). */
    public fun reportCsv(): String {
        val builder = StringBuilder("scope,samples,mean_ms,p95_ms,max_ms,budget_ms,verdict\n")
        for (report in reports()) {
            builder.append(report.scope).append(',')
            builder.append(report.sampleCount).append(',')
            builder.append(formatMillis(report.meanMillis)).append(',')
            builder.append(formatMillis(report.p95Millis)).append(',')
            builder.append(formatMillis(report.maxMillis)).append(',')
            builder.append(formatMillis(report.budgetMillis)).append(',')
            builder.append(report.verdict.name).append('\n')
        }
        return builder.toString()
    }

    /**
     * Sparkline points for [scope] normalised to [0,1] against the frame
     * budget (values over budget clamp to 1), at most [maxPoints] points
     * (the most recent ones). Empty when no samples.
     */
    public fun sparkline(
        scope: String,
        maxPoints: Int = 120,
    ): List<Float> {
        require(maxPoints >= 2) { "maxPoints must be >= 2" }
        val history = history(scope).takeLast(maxPoints)
        val budget = frameBudgetMillis()
        return history.map { millis -> (millis / budget).toFloat().coerceIn(0f, 1f) }
    }

    public companion object {
        public const val FRAME_SCOPE: String = "frame"
        public const val DEFAULT_SCOPE_COLOR: Int = 0xFF6FA8D8.toInt()

        /** Default 60 fps budgets per engine scope. */
        public val DEFAULT_BUDGETS: List<ScopeBudget> =
            listOf(
                ScopeBudget("frame", 1000.0 / 60.0, 0xFFF0A840.toInt()),
                ScopeBudget("render", 8.0, 0xFF6FA8D8.toInt()),
                ScopeBudget("update", 4.0, 0xFF7BC47F.toInt()),
                ScopeBudget("physics", 4.0, 0xFFE8C468.toInt()),
                ScopeBudget("rotlang-vm", 2.0, 0xFFB48CE0.toInt()),
                ScopeBudget("audio", 1.0, 0xFF5B8DE0.toInt()),
                ScopeBudget("editor-ui", 4.0, 0xFF9AA5B5.toInt()),
            )

        /** Two-decimal millisecond formatting, locale-independent. */
        public fun formatMillis(millis: Double): String {
            val scaled = (millis * 100.0).roundToInt()
            val whole = scaled / 100
            val fraction = (scaled % 100).toString().padStart(2, '0')
            return "$whole.$fraction"
        }
    }
}

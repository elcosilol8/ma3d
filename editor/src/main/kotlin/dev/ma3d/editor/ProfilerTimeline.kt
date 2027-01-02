package dev.ma3d.editor

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/*
 * Wave-9 profiler timeline: time-series analysis over the real frame
 * window (ProfilerDeep covers distribution/correlation; this covers
 * "how is it evolving").
 *
 * Everything is computed from the samples handed in — window stats,
 * least-squares trends with R², a short forecast, scope share in
 * flame order, worst frames with neighbours, dropped-frame equivalents
 * and CSV/JSON export. An empty window yields an honest empty report;
 * a constant series yields a zero slope, not a NaN. No AI, no
 * telemetry: the numbers stay in Studio.
 */

/** Which measured series a trend describes. */
public enum class TimelineSeries(
    public val labelKey: String,
) {
    FRAME_MS("timeline.trend.frame"),
    MEMORY_MB("timeline.trend.memory"),
    GC_MS("timeline.trend.gc"),
    DRAW_CALLS("timeline.trend.drawCalls"),
    ;

    public fun label(locale: StudioLocale): String = StudioStrings.text(locale, labelKey)

    public fun values(samples: List<FrameSample>): List<Double> =
        when (this) {
            FRAME_MS -> samples.map { it.totalMs }
            MEMORY_MB -> samples.map { it.memoryMb }
            GC_MS -> samples.map { it.gcMs }
            DRAW_CALLS -> samples.map { it.drawCalls.toDouble() }
        }
}

/** Direction of a trend, judged against its own noise floor. */
public enum class TrendDirection(
    public val labelKey: String,
) {
    IMPROVING("timeline.direction.improving"),
    STABLE("timeline.direction.stable"),
    WORSENING("timeline.direction.worsening"),
    ;

    public fun label(locale: StudioLocale): String = StudioStrings.text(locale, labelKey)
}

/** Least-squares trend of one series over the window. */
public data class SeriesTrend(
    public val series: TimelineSeries,
    public val count: Int,
    public val firstValue: Double,
    public val lastValue: Double,
    public val meanValue: Double,
    public val slopePerFrame: Double,
    public val intercept: Double,
    public val rSquared: Double,
) {
    public val slopePer100Frames: Double get() = slopePerFrame * 100.0
    public val totalChange: Double get() = lastValue - firstValue

    /** Forecast value [framesAhead] past the window end. */
    public fun forecast(framesAhead: Int): Double {
        require(framesAhead >= 0) { "framesAhead must not be negative" }
        if (count == 0) return 0.0
        return (intercept + slopePerFrame * (count - 1 + framesAhead)).coerceAtLeast(0.0)
    }

    /**
     * Direction for cost-like series (lower is better). A slope whose
     * total drift is under 2% of the mean — or a weak fit — is stable,
     * so noise never reads as a regression.
     */
    public fun direction(): TrendDirection {
        if (count < 3 || rSquared < 0.10) return TrendDirection.STABLE
        val drift = abs(slopePerFrame * count)
        val floor = maxOf(abs(meanValue) * 0.02, 1e-9)
        if (drift < floor) return TrendDirection.STABLE
        return if (slopePerFrame > 0.0) TrendDirection.WORSENING else TrendDirection.IMPROVING
    }
}

/** One resampled bucket of the timeline (for wide windows on screen). */
public data class TimelineBucket(
    public val fromFrame: Long,
    public val toFrame: Long,
    public val count: Int,
    public val meanMs: Double,
    public val minMs: Double,
    public val maxMs: Double,
    public val overBudgetCount: Int,
) {
    public val overBudgetFraction: Double
        get() = if (count == 0) 0.0 else overBudgetCount.toDouble() / count
}

/** Scope share in flame order (largest first, unattributed included). */
public data class ScopeShare(
    public val scope: String,
    public val meanMs: Double,
    public val totalMs: Double,
    public val sharePercent: Double,
    public val peakMs: Double,
    public val peakFrame: Long,
)

/** A worst frame with its immediate neighbours for context. */
public data class WorstFrameContext(
    public val sample: FrameSample,
    public val previousMs: Double?,
    public val nextMs: Double?,
    public val dominantScope: String?,
    public val overBudgetByMs: Double,
)

/** A frame that crossed the budget (timeline marker). */
public data class BudgetMarker(
    public val frameIndex: Long,
    public val totalMs: Double,
    public val overByMs: Double,
    public val dominantScope: String?,
)

/** A/B comparison of two windows (e.g. before/after a change). */
public data class TimelineComparison(
    public val beforeCount: Int,
    public val afterCount: Int,
    public val meanDeltaMs: Double,
    public val p95DeltaMs: Double,
    public val maxDeltaMs: Double,
    public val overBudgetDeltaPercent: Double,
    public val memoryDeltaMb: Double,
) {
    /** True when p95 improved by more than 2% of the before value. */
    public fun isImprovement(beforeP95Ms: Double): Boolean = p95DeltaMs < -abs(beforeP95Ms) * 0.02
}

/** Full timeline report over one window of real samples. */
public data class ProfilerTimelineReport(
    public val samples: List<FrameSample>,
    public val budgetMs: Double,
    public val stats: FrameStats,
    public val trends: List<SeriesTrend>,
    public val scopeShares: List<ScopeShare>,
    public val worstFrames: List<WorstFrameContext>,
    public val markers: List<BudgetMarker>,
) {
    public val hasData: Boolean get() = samples.isNotEmpty()
    public val frameCount: Int get() = samples.size
    public val fromFrame: Long? get() = samples.firstOrNull()?.frameIndex
    public val toFrame: Long? get() = samples.lastOrNull()?.frameIndex

    /** p95-p50 spread: how uneven pacing feels beyond the median. */
    public val pacingSpreadMs: Double get() = stats.p95Ms - stats.medianMs

    public fun trend(series: TimelineSeries): SeriesTrend = trends.first { it.series == series }

    /**
     * Dropped-frame equivalents at [hz]: each frame longer than one
     * refresh interval drops ceil(ms/interval)-1 refreshes.
     */
    public fun droppedFrameEquivalents(hz: Double = 60.0): Int {
        require(hz > 0.0) { "hz must be positive" }
        val interval = 1000.0 / hz
        return samples.sumOf { sample ->
            if (sample.totalMs <= interval) {
                0
            } else {
                (ceil(sample.totalMs / interval).toInt() - 1).coerceAtLeast(0)
            }
        }
    }

    /** Mean forecast for the next [frames] frames from the frame trend. */
    public fun forecastMeanMs(frames: Int = 60): Double {
        require(frames > 0) { "frames must be positive" }
        if (!hasData) return 0.0
        val trend = trend(TimelineSeries.FRAME_MS)
        return (1..frames).map { trend.forecast(it) }.average()
    }

    /** Resamples the window into at most [maxBuckets] screen buckets. */
    public fun buckets(maxBuckets: Int): List<TimelineBucket> {
        require(maxBuckets > 0) { "maxBuckets must be positive" }
        if (samples.isEmpty()) return emptyList()
        if (samples.size <= maxBuckets) {
            return samples.map { sample ->
                TimelineBucket(
                    fromFrame = sample.frameIndex,
                    toFrame = sample.frameIndex,
                    count = 1,
                    meanMs = sample.totalMs,
                    minMs = sample.totalMs,
                    maxMs = sample.totalMs,
                    overBudgetCount = if (sample.totalMs > budgetMs) 1 else 0,
                )
            }
        }
        val perBucket = ceil(samples.size.toDouble() / maxBuckets).toInt()
        return samples.chunked(perBucket).map { chunk ->
            TimelineBucket(
                fromFrame = chunk.first().frameIndex,
                toFrame = chunk.last().frameIndex,
                count = chunk.size,
                meanMs = chunk.map { it.totalMs }.average(),
                minMs = chunk.minOf { it.totalMs },
                maxMs = chunk.maxOf { it.totalMs },
                overBudgetCount = chunk.count { it.totalMs > budgetMs },
            )
        }
    }

    /** Stats over an inclusive frame-index selection inside the window. */
    public fun selectionStats(
        fromFrame: Long,
        toFrame: Long,
    ): FrameStats {
        val selected = ProfilerTimeline.window(samples, fromFrame, toFrame)
        return FrameStats.of(selected.map { it.totalMs }, budgetMs)
    }

    /** Least-squares trend of one scope's cost across the window. */
    public fun scopeTrend(scope: String): SeriesTrend {
        val scoped =
            samples.map { sample ->
                sample.copy(totalMs = sample.scopes[scope] ?: 0.0)
            }
        return ProfilerTimeline.trendOf(TimelineSeries.FRAME_MS, scoped)
    }

    /** Frames at or under budget, as a percentage of the window. */
    public val withinBudgetPercent: Double
        get() =
            if (samples.isEmpty()) {
                0.0
            } else {
                samples.count { it.totalMs <= budgetMs } * 100.0 / samples.size
            }

    /** Longest run of consecutive over-budget frames in the window. */
    public val longestOverBudgetRun: Int
        get() {
            var best = 0
            var current = 0
            for (sample in samples) {
                if (sample.totalMs > budgetMs) {
                    current++
                    best = maxOf(best, current)
                } else {
                    current = 0
                }
            }
            return best
        }

    /** Frames where [scope] alone exceeded [thresholdMs], worst first. */
    public fun scopeMarkers(
        scope: String,
        thresholdMs: Double,
    ): List<BudgetMarker> =
        samples
            .filter { (it.scopes[scope] ?: 0.0) > thresholdMs }
            .map { sample ->
                BudgetMarker(
                    frameIndex = sample.frameIndex,
                    totalMs = sample.totalMs,
                    overByMs = (sample.scopes[scope] ?: 0.0) - thresholdMs,
                    dominantScope = scope,
                )
            }.sortedByDescending { it.overByMs }

    public fun csv(): String {
        val scopes = scopeShares.map { it.scope }.filter { it != UNATTRIBUTED }
        val header =
            listOf("frame", "totalMs", "drawCalls", "triangles", "memoryMb", "gcMs") +
                scopes.map { "scope.$it" }
        val lines = mutableListOf(header.joinToString(","))
        for (sample in samples) {
            val row =
                mutableListOf(
                    sample.frameIndex.toString(),
                    formatDecimal(sample.totalMs),
                    sample.drawCalls.toString(),
                    sample.triangles.toString(),
                    formatDecimal(sample.memoryMb),
                    formatDecimal(sample.gcMs),
                )
            for (scope in scopes) {
                row.add(formatDecimal(sample.scopes[scope] ?: 0.0))
            }
            lines.add(row.joinToString(","))
        }
        return lines.joinToString("\n") + "\n"
    }

    public fun markdown(locale: StudioLocale): String {
        fun text(
            key: String,
            args: Map<String, Any> = emptyMap(),
        ): String = StudioStrings.text(locale, key, args)
        val lines = mutableListOf<String>()
        lines.add("# ${text("timeline.title")}")
        if (!hasData) {
            lines.add("")
            lines.add(text("timeline.empty"))
            return lines.joinToString("\n") + "\n"
        }
        lines.add("")
        lines.add(
            "- " +
                text(
                    "timeline.window",
                    mapOf(
                        "count" to frameCount,
                        "from" to (fromFrame ?: 0),
                        "to" to (toFrame ?: 0),
                    ),
                ),
        )
        lines.add("- mean ${formatDecimal(stats.meanMs)} ms, p95 ${formatDecimal(stats.p95Ms)} ms")
        lines.add(
            "- " +
                text(
                    "timeline.pacing",
                    mapOf("ms" to formatDecimal(pacingSpreadMs)),
                ),
        )
        lines.add(
            "- " +
                text(
                    "timeline.dropped",
                    mapOf("count" to droppedFrameEquivalents(), "hz" to 60),
                ),
        )
        lines.add("")
        lines.add("## ${text("timeline.flame")}")
        for (share in scopeShares) {
            lines.add(
                "- ${share.scope}: ${formatDecimal(share.meanMs)} ms " +
                    "(${formatDecimal(share.sharePercent)}%)",
            )
        }
        lines.add("")
        for (trend in trends) {
            lines.add(
                "- ${trend.series.label(locale)}: " +
                    text(
                        "timeline.slope",
                        mapOf(
                            "slope" to formatDecimal(trend.slopePer100Frames),
                            "r2" to formatDecimal(trend.rSquared),
                        ),
                    ) +
                    " — ${trend.direction().label(locale)}",
            )
        }
        lines.add(
            "- " +
                text(
                    "timeline.forecast",
                    mapOf("count" to 60, "ms" to formatDecimal(forecastMeanMs(60))),
                ),
        )
        return lines.joinToString("\n") + "\n"
    }

    public companion object {
        public const val UNATTRIBUTED: String = "(other)"
    }
}

/** Builds [ProfilerTimelineReport]s from live profiler windows. */
public object ProfilerTimeline {
    public fun analyse(
        samples: List<FrameSample>,
        budgetMs: Double = 16.7,
        worstLimit: Int = 8,
        markerLimit: Int = 32,
    ): ProfilerTimelineReport {
        require(budgetMs > 0.0) { "budget must be positive" }
        val ordered = samples.sortedBy { it.frameIndex }
        val stats = FrameStats.of(ordered.map { it.totalMs }, budgetMs)
        val trends = TimelineSeries.entries.map { trendOf(it, ordered) }
        return ProfilerTimelineReport(
            samples = ordered,
            budgetMs = budgetMs,
            stats = stats,
            trends = trends,
            scopeShares = scopeShares(ordered),
            worstFrames = worstFrames(ordered, budgetMs, worstLimit),
            markers = markers(ordered, budgetMs, markerLimit),
        )
    }

    public fun analyse(
        profiler: LiveProfiler,
        worstLimit: Int = 8,
    ): ProfilerTimelineReport = analyse(profiler.samples(), profiler.budgetMs, worstLimit)

    /** Window slice by frame index range, inclusive on both ends. */
    public fun window(
        samples: List<FrameSample>,
        fromFrame: Long,
        toFrame: Long,
    ): List<FrameSample> {
        require(fromFrame <= toFrame) { "fromFrame must not exceed toFrame" }
        return samples.filter { it.frameIndex in fromFrame..toFrame }
    }

    /** Most recent [count] samples as a report (panel default view). */
    public fun recent(
        profiler: LiveProfiler,
        count: Int,
    ): ProfilerTimelineReport {
        require(count > 0) { "count must be positive" }
        return analyse(profiler.recent(count), profiler.budgetMs)
    }

    public fun compare(
        before: List<FrameSample>,
        after: List<FrameSample>,
        budgetMs: Double = 16.7,
    ): TimelineComparison {
        val beforeStats = FrameStats.of(before.map { it.totalMs }, budgetMs)
        val afterStats = FrameStats.of(after.map { it.totalMs }, budgetMs)

        fun meanMemory(samples: List<FrameSample>): Double = if (samples.isEmpty()) 0.0 else samples.map { it.memoryMb }.average()
        return TimelineComparison(
            beforeCount = before.size,
            afterCount = after.size,
            meanDeltaMs = afterStats.meanMs - beforeStats.meanMs,
            p95DeltaMs = afterStats.p95Ms - beforeStats.p95Ms,
            maxDeltaMs = afterStats.maxMs - beforeStats.maxMs,
            overBudgetDeltaPercent =
                afterStats.overBudgetPercent - beforeStats.overBudgetPercent,
            memoryDeltaMb = meanMemory(after) - meanMemory(before),
        )
    }

    /** Least-squares fit; constant/empty series fit flat, never NaN. */
    public fun trendOf(
        series: TimelineSeries,
        samples: List<FrameSample>,
    ): SeriesTrend {
        val values = series.values(samples)
        if (values.isEmpty()) {
            return SeriesTrend(series, 0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        }
        val n = values.size.toDouble()
        val meanX = (values.size - 1) / 2.0
        val meanY = values.average()
        var sxy = 0.0
        var sxx = 0.0
        var syy = 0.0
        for ((index, value) in values.withIndex()) {
            val dx = index - meanX
            val dy = value - meanY
            sxy += dx * dy
            sxx += dx * dx
            syy += dy * dy
        }
        val slope = if (sxx == 0.0) 0.0 else sxy / sxx
        val intercept = meanY - slope * meanX
        val rSquared =
            if (sxx == 0.0 || syy == 0.0) {
                0.0
            } else {
                val r = sxy / sqrt(sxx * syy)
                (r * r).coerceIn(0.0, 1.0)
            }
        // n is part of the documented fit; keep the compiler honest.
        check(n > 0.0)
        return SeriesTrend(
            series = series,
            count = values.size,
            firstValue = values.first(),
            lastValue = values.last(),
            meanValue = meanY,
            slopePerFrame = slope,
            intercept = intercept,
            rSquared = rSquared,
        )
    }

    private fun scopeShares(samples: List<FrameSample>): List<ScopeShare> {
        if (samples.isEmpty()) return emptyList()
        val totalFrameMs = samples.sumOf { it.totalMs }
        val totals = HashMap<String, Double>()
        val peaks = HashMap<String, Pair<Double, Long>>()
        for (sample in samples) {
            for ((scope, ms) in sample.scopes) {
                totals[scope] = (totals[scope] ?: 0.0) + ms
                val peak = peaks[scope]
                if (peak == null || ms > peak.first) peaks[scope] = ms to sample.frameIndex
            }
            val other = sample.otherMs
            if (other > 0.0) {
                val key = ProfilerTimelineReport.UNATTRIBUTED
                totals[key] = (totals[key] ?: 0.0) + other
                val peak = peaks[key]
                if (peak == null || other > peak.first) peaks[key] = other to sample.frameIndex
            }
        }
        return totals.entries
            .map { (scope, total) ->
                ScopeShare(
                    scope = scope,
                    meanMs = total / samples.size,
                    totalMs = total,
                    sharePercent = if (totalFrameMs > 0.0) total * 100.0 / totalFrameMs else 0.0,
                    peakMs = peaks[scope]?.first ?: 0.0,
                    peakFrame = peaks[scope]?.second ?: -1,
                )
            }.sortedWith(
                compareByDescending<ScopeShare> { it.totalMs }.thenBy { it.scope },
            )
    }

    private fun worstFrames(
        samples: List<FrameSample>,
        budgetMs: Double,
        limit: Int,
    ): List<WorstFrameContext> {
        if (samples.isEmpty() || limit <= 0) return emptyList()
        return samples.indices
            .sortedByDescending { samples[it].totalMs }
            .take(limit)
            .map { index ->
                val sample = samples[index]
                WorstFrameContext(
                    sample = sample,
                    previousMs = samples.getOrNull(index - 1)?.totalMs,
                    nextMs = samples.getOrNull(index + 1)?.totalMs,
                    dominantScope = sample.scopes.maxByOrNull { it.value }?.key,
                    overBudgetByMs = sample.totalMs - budgetMs,
                )
            }
    }

    private fun markers(
        samples: List<FrameSample>,
        budgetMs: Double,
        limit: Int,
    ): List<BudgetMarker> =
        samples
            .filter { it.totalMs > budgetMs }
            .map { sample ->
                BudgetMarker(
                    frameIndex = sample.frameIndex,
                    totalMs = sample.totalMs,
                    overByMs = sample.totalMs - budgetMs,
                    dominantScope = sample.scopes.maxByOrNull { it.value }?.key,
                )
            }.sortedByDescending { it.overByMs }
            .take(limit)
            .sortedBy { it.frameIndex }
}

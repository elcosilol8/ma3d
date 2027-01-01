package dev.ma3d.editor

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/*
 * Real-data feed for the Studio profiler (wave 7).
 *
 * Wave 6 shipped [LiveProfiler] as a window model plus a seeded demo
 * window, and the panels drew that seed: the numbers looked plausible and
 * meant nothing. This file is the missing producer side. A
 * [ProfilerRecorder] times real work with an injectable monotonic clock —
 * the viewport render, play-in-editor steps, editor operations — nests
 * scopes into a per-frame breakdown tree, samples process memory through
 * a [MemoryProbe], and publishes finished frames into [LiveProfiler].
 * Nothing here fabricates samples: an idle editor shows an empty window,
 * which is the honest state, and captures fill the window by actually
 * rendering viewport frames.
 *
 * Around the recorder sit the analysis tools the panel needs once data is
 * real: hitch capture (the worst frame kept with its full breakdown),
 * budget alerts with hysteresis (no flapping badge), frame-pacing jitter
 * from inter-frame timestamps, A/B session comparison for regression
 * checks, min/max/mean downsampling for the graph, and JSON export for
 * bug reports. Zero telemetry: exports are local strings the user saves.
 */

/** Monotonic nanosecond clock; injectable so tests are exact. */
public fun interface ProfilerClock {
    public fun nanoTime(): Long
}

/** Wall clock backed by [System.nanoTime]. */
public object SystemProfilerClock : ProfilerClock {
    override fun nanoTime(): Long = System.nanoTime()
}

/** Deterministic clock advanced by hand (tests, replayed traces). */
public class ManualProfilerClock(
    startNanos: Long = 0L,
) : ProfilerClock {
    public var nowNanos: Long = startNanos
        private set

    override fun nanoTime(): Long = nowNanos

    public fun advanceNanos(nanos: Long) {
        require(nanos >= 0L) { "clock must not run backwards" }
        nowNanos += nanos
    }

    public fun advanceMillis(millis: Double) {
        require(millis >= 0.0 && millis.isFinite()) { "advance must be finite and non-negative" }
        nowNanos += (millis * 1_000_000.0).toLong()
    }
}

/** Process-memory reading in megabytes, sampled once per frame. */
public fun interface MemoryProbe {
    public fun usedMegabytes(): Double
}

/** Used JVM heap (total − free) in MB; the honest local number. */
public object RuntimeMemoryProbe : MemoryProbe {
    override fun usedMegabytes(): Double {
        val runtime = Runtime.getRuntime()
        val usedBytes = runtime.totalMemory() - runtime.freeMemory()
        return usedBytes.toDouble() / (1024.0 * 1024.0)
    }
}

/** Fixed memory reading (tests, headless traces). */
public class FixedMemoryProbe(
    public var megabytes: Double,
) : MemoryProbe {
    override fun usedMegabytes(): Double = megabytes
}

/**
 * One node of a frame's scope tree. [inclusiveMs] covers children;
 * [selfMs] is what the scope itself spent. The panel flattens this for
 * the breakdown list and keeps the tree for the worst-frame capture.
 */
public data class ScopeNode(
    public val name: String,
    public val inclusiveMs: Double,
    public val children: List<ScopeNode> = emptyList(),
    public val calls: Int = 1,
) {
    public val selfMs: Double
        get() = max(0.0, inclusiveMs - children.sumOf { it.inclusiveMs })

    /** Depth-first rows: (depth, node), parents before children. */
    public fun flatten(depth: Int = 0): List<Pair<Int, ScopeNode>> = listOf(depth to this) + children.flatMap { it.flatten(depth + 1) }

    /** Inclusive share of [frameMs], 0..1 (bar length). */
    public fun shareOf(frameMs: Double): Double = if (frameMs <= 0.0) 0.0 else (inclusiveMs / frameMs).coerceIn(0.0, 1.0)

    /** Deepest scope by self time — where the frame actually went. */
    public fun hottestLeaf(): ScopeNode = flatten().map { it.second }.maxByOrNull { it.selfMs } ?: this
}

/** A finished frame with its full scope tree, retained for hitches. */
public data class CapturedFrame(
    public val sample: FrameSample,
    public val scopes: List<ScopeNode>,
    public val markers: List<String>,
    public val timestampNanos: Long,
) {
    /** Flat scope rows across every root scope, costliest self first. */
    public fun breakdown(): List<Pair<Int, ScopeNode>> = scopes.flatMap { it.flatten() }

    public fun hottestScope(): ScopeNode? = scopes.map { it.hottestLeaf() }.maxByOrNull { it.selfMs }
}

/** Marker pinned to a frame (scene load, hot reload, user note). */
public data class ProfilerMarker(
    public val frameIndex: Long,
    public val label: String,
    public val timestampNanos: Long,
)

/**
 * Times real editor/engine work into a [LiveProfiler].
 *
 * Usage per frame: [beginFrame], nested [beginScope]/[endScope] (or the
 * [measure] helper), then [endFrame] with the renderer's draw/triangle
 * counts. Work that arrives already timed — the viewport frame source
 * reports its own render milliseconds — enters through
 * [recordExternalFrame] so the same window, stats and hitch logic cover
 * every producer. Recording can pause (panel toggle) and sample at a
 * stride (every Nth frame) for long sessions; skipped frames are counted,
 * never silently invented.
 */
public class ProfilerRecorder(
    public val profiler: LiveProfiler = LiveProfiler(),
    private val clock: ProfilerClock = SystemProfilerClock,
    private val memoryProbe: MemoryProbe = RuntimeMemoryProbe,
) {
    /** When false, frames are dropped (counted in [droppedFrames]). */
    public var recording: Boolean = true

    /** Record one frame in every [sampleStride] (1 = every frame). */
    public var sampleStride: Int = 1
        set(value) {
            require(value >= 1) { "sample stride must be >= 1" }
            field = value
        }

    public var framesOffered: Long = 0L
        private set
    public var framesRecorded: Long = 0L
        private set
    public var droppedFrames: Long = 0L
        private set

    private class OpenScope(
        val name: String,
        val startNanos: Long,
    ) {
        val children: MutableList<ScopeNode> = mutableListOf()
    }

    private val openScopes = ArrayDeque<OpenScope>()
    private val finishedScopes = mutableListOf<ScopeNode>()
    private val pendingMarkers = mutableListOf<String>()
    private var frameStartNanos: Long? = null
    private var lastFrameEndNanos: Long? = null
    private val frameTimestamps = ArrayDeque<Long>()
    private val markers = ArrayDeque<ProfilerMarker>()
    private var worst: CapturedFrame? = null
    private var latest: CapturedFrame? = null

    /** True between [beginFrame] and [endFrame]. */
    public val inFrame: Boolean get() = frameStartNanos != null

    /** Names of currently open scopes, outermost first. */
    public fun openScopeNames(): List<String> = openScopes.map { it.name }

    public fun beginFrame() {
        check(frameStartNanos == null) { "beginFrame called inside a frame" }
        frameStartNanos = clock.nanoTime()
        finishedScopes.clear()
        openScopes.clear()
    }

    public fun beginScope(name: String) {
        require(name.isNotBlank()) { "scope name must not be blank" }
        check(frameStartNanos != null) { "beginScope outside a frame; call beginFrame first" }
        openScopes.addLast(OpenScope(name.trim(), clock.nanoTime()))
    }

    /** Closes the innermost scope; [name] must match (catches imbalance). */
    public fun endScope(name: String): ScopeNode {
        val open =
            openScopes.lastOrNull()
                ?: throw IllegalStateException("endScope('$name') with no open scope")
        require(open.name == name.trim()) {
            "scope mismatch: closing '$name' but '${open.name}' is open"
        }
        openScopes.removeLast()
        val node =
            ScopeNode(
                name = open.name,
                inclusiveMs = nanosToMs(clock.nanoTime() - open.startNanos),
                children = mergeSiblings(open.children),
            )
        val parent = openScopes.lastOrNull()
        if (parent != null) parent.children.add(node) else finishedScopes.add(node)
        return node
    }

    /** Times [block] as scope [name]; the scope closes even on throw. */
    public fun <T> measure(
        name: String,
        block: () -> T,
    ): T {
        beginScope(name)
        try {
            return block()
        } finally {
            endScope(name)
        }
    }

    /** Pins a marker to the frame being built (or the next one). */
    public fun mark(label: String) {
        require(label.isNotBlank()) { "marker label must not be blank" }
        pendingMarkers.add(label.trim())
    }

    /**
     * Closes the frame and publishes it. Returns the stored sample, or
     * null when recording is paused / the stride skipped this frame.
     * Unclosed scopes are closed implicitly at the frame boundary so a
     * producer bug degrades to a flat breakdown, not a lost frame.
     */
    public fun endFrame(
        drawCalls: Int = 0,
        triangles: Long = 0L,
        gcMs: Double = 0.0,
    ): FrameSample? {
        val start =
            frameStartNanos
                ?: throw IllegalStateException("endFrame without beginFrame")
        while (openScopes.isNotEmpty()) {
            endScope(openScopes.last().name)
        }
        val endNanos = clock.nanoTime()
        val totalMs = nanosToMs(endNanos - start)
        val scopes = mergeSiblings(finishedScopes.toList())
        frameStartNanos = null
        finishedScopes.clear()
        return publish(
            totalMs = totalMs,
            scopeTree = scopes,
            drawCalls = drawCalls,
            triangles = triangles,
            gcMs = gcMs,
            timestampNanos = endNanos,
        )
    }

    /**
     * Records a frame timed elsewhere (viewport renderer, engine loop):
     * [totalMs] is the whole frame, [scopesMs] its named parts. This is
     * the bridge that lets the panel show renderer numbers the moment a
     * frame is produced instead of a seeded approximation.
     */
    public fun recordExternalFrame(
        totalMs: Double,
        scopesMs: Map<String, Double> = emptyMap(),
        drawCalls: Int = 0,
        triangles: Long = 0L,
        gcMs: Double = 0.0,
    ): FrameSample? {
        require(totalMs >= 0.0 && totalMs.isFinite()) { "frame time must be finite and non-negative" }
        require(scopesMs.values.all { it >= 0.0 && it.isFinite() }) { "scope times must be finite" }
        check(frameStartNanos == null) { "recordExternalFrame inside a timed frame" }
        val tree =
            scopesMs.entries
                .sortedByDescending { it.value }
                .map { (name, ms) -> ScopeNode(name, ms) }
        return publish(
            totalMs = totalMs,
            scopeTree = tree,
            drawCalls = drawCalls,
            triangles = triangles,
            gcMs = gcMs,
            timestampNanos = clock.nanoTime(),
        )
    }

    /** Times a standalone operation as its own one-scope frame. */
    public fun <T> measureFrame(
        scopeName: String,
        drawCalls: Int = 0,
        triangles: Long = 0L,
        block: () -> T,
    ): T {
        beginFrame()
        try {
            return measure(scopeName, block)
        } finally {
            endFrame(drawCalls = drawCalls, triangles = triangles)
        }
    }

    private fun publish(
        totalMs: Double,
        scopeTree: List<ScopeNode>,
        drawCalls: Int,
        triangles: Long,
        gcMs: Double,
        timestampNanos: Long,
    ): FrameSample? {
        framesOffered++
        val strideSkip = sampleStride > 1 && (framesOffered - 1L) % sampleStride != 0L
        if (!recording || strideSkip) {
            droppedFrames++
            pendingMarkers.clear()
            return null
        }
        val flatScopes = LinkedHashMap<String, Double>()
        for (root in scopeTree) {
            for ((_, node) in root.flatten()) {
                flatScopes[node.name] = (flatScopes[node.name] ?: 0.0) + node.inclusiveMs
            }
        }
        val sample =
            profiler.record(
                FrameSample(
                    frameIndex = -1L,
                    totalMs = totalMs,
                    scopes = flatScopes,
                    drawCalls = drawCalls,
                    triangles = triangles,
                    memoryMb = memoryProbe.usedMegabytes(),
                    gcMs = gcMs,
                ),
            )
        val captured =
            CapturedFrame(
                sample = sample,
                scopes = scopeTree,
                markers = pendingMarkers.toList(),
                timestampNanos = timestampNanos,
            )
        pendingMarkers.clear()
        for (label in captured.markers) {
            markers.addLast(ProfilerMarker(sample.frameIndex, label, timestampNanos))
            while (markers.size > MAX_MARKERS) markers.removeFirst()
        }
        latest = captured
        val currentWorst = worst
        if (currentWorst == null || totalMs > currentWorst.sample.totalMs) {
            worst = captured
        }
        lastFrameEndNanos?.let { previous ->
            frameTimestamps.addLast(timestampNanos - previous)
            while (frameTimestamps.size > profiler.capacity) frameTimestamps.removeFirst()
        }
        lastFrameEndNanos = timestampNanos
        framesRecorded++
        return sample
    }

    /** Most recent finished frame with its breakdown, if any. */
    public fun latestFrame(): CapturedFrame? = latest

    /** Worst frame since [clear], kept with its full breakdown. */
    public fun worstFrame(): CapturedFrame? = worst

    public fun markers(): List<ProfilerMarker> = markers.toList()

    /** Inter-frame intervals in ms (pacing), oldest first. */
    public fun pacingIntervalsMs(): List<Double> = frameTimestamps.map { nanosToMs(it) }

    public fun pacingStats(): FrameStats = FrameStats.of(pacingIntervalsMs(), profiler.budgetMs)

    /** Clears window, captures, markers and counters. */
    public fun clear() {
        profiler.clear()
        markers.clear()
        frameTimestamps.clear()
        pendingMarkers.clear()
        worst = null
        latest = null
        lastFrameEndNanos = null
        framesOffered = 0L
        framesRecorded = 0L
        droppedFrames = 0L
    }

    private fun mergeSiblings(nodes: List<ScopeNode>): List<ScopeNode> {
        if (nodes.size < 2) return nodes
        val byName = LinkedHashMap<String, ScopeNode>()
        for (node in nodes) {
            val existing = byName[node.name]
            byName[node.name] =
                if (existing == null) {
                    node
                } else {
                    ScopeNode(
                        name = node.name,
                        inclusiveMs = existing.inclusiveMs + node.inclusiveMs,
                        children = mergeSiblings(existing.children + node.children),
                        calls = existing.calls + node.calls,
                    )
                }
        }
        return byName.values.sortedByDescending { it.inclusiveMs }
    }

    public companion object {
        public const val MAX_MARKERS: Int = 128

        public fun nanosToMs(nanos: Long): Double = nanos.toDouble() / 1_000_000.0
    }
}

/** Budget-alert state; hysteresis keeps the badge from flapping. */
public enum class BudgetAlert {
    WITHIN,
    NEAR,
    OVER,
}

/**
 * Turns the rolling p95 into a stable verdict: OVER above budget, NEAR
 * above 85% of budget, and recovery only below 92% / 75% respectively,
 * so one good frame does not clear a real problem.
 */
public class BudgetAlertTracker(
    public var budgetMs: Double = 16.7,
) {
    public var state: BudgetAlert = BudgetAlert.WITHIN
        private set
    public var transitions: Int = 0
        private set

    init {
        require(budgetMs > 0.0) { "budget must be positive" }
    }

    public fun update(p95Ms: Double): BudgetAlert {
        val next =
            when (state) {
                BudgetAlert.WITHIN ->
                    when {
                        p95Ms > budgetMs -> BudgetAlert.OVER
                        p95Ms > budgetMs * 0.85 -> BudgetAlert.NEAR
                        else -> BudgetAlert.WITHIN
                    }
                BudgetAlert.NEAR ->
                    when {
                        p95Ms > budgetMs -> BudgetAlert.OVER
                        p95Ms < budgetMs * 0.75 -> BudgetAlert.WITHIN
                        else -> BudgetAlert.NEAR
                    }
                BudgetAlert.OVER ->
                    when {
                        p95Ms < budgetMs * 0.75 -> BudgetAlert.WITHIN
                        p95Ms < budgetMs * 0.92 -> BudgetAlert.NEAR
                        else -> BudgetAlert.OVER
                    }
            }
        if (next != state) {
            state = next
            transitions++
        }
        return state
    }

    public fun reset() {
        state = BudgetAlert.WITHIN
        transitions = 0
    }
}

/** One downsampled graph bucket: extremes survive, unlike a plain mean. */
public data class SeriesBucket(
    public val min: Double,
    public val max: Double,
    public val mean: Double,
    public val count: Int,
)

/** Downsampling + comparison helpers over profiler windows. */
public object ProfilerAnalysis {
    /**
     * Buckets [values] into at most [buckets] min/max/mean cells so a
     * 600-frame window draws into a 160 px graph without hiding hitches.
     */
    public fun downsample(
        values: List<Double>,
        buckets: Int,
    ): List<SeriesBucket> {
        require(buckets > 0) { "bucket count must be positive" }
        if (values.isEmpty()) return emptyList()
        if (values.size <= buckets) {
            return values.map { SeriesBucket(it, it, it, 1) }
        }
        val result = mutableListOf<SeriesBucket>()
        var index = 0
        for (bucket in 0 until buckets) {
            val remaining = values.size - index
            val slotsLeft = buckets - bucket
            val take = max(1, remaining / slotsLeft)
            val slice = values.subList(index, min(values.size, index + take))
            result.add(
                SeriesBucket(
                    min = slice.min(),
                    max = slice.max(),
                    mean = slice.average(),
                    count = slice.size,
                ),
            )
            index += slice.size
            if (index >= values.size) break
        }
        return result
    }

    /** Jitter: mean absolute deviation of pacing from the median interval. */
    public fun pacingJitterMs(intervalsMs: List<Double>): Double {
        if (intervalsMs.size < 2) return 0.0
        val sorted = intervalsMs.sorted()
        val median = sorted[sorted.size / 2]
        return intervalsMs.sumOf { abs(it - median) } / intervalsMs.size
    }

    /** Frames that missed vsync by a whole interval (dropped frames). */
    public fun droppedFrameEstimate(
        intervalsMs: List<Double>,
        budgetMs: Double,
    ): Int {
        require(budgetMs > 0.0) { "budget must be positive" }
        return intervalsMs.sumOf { interval ->
            max(0, round(interval / budgetMs).toInt() - 1)
        }
    }
}

/** Per-scope delta between two profiler windows (A/B regression check). */
public data class ScopeDelta(
    public val scope: String,
    public val baselineMeanMs: Double,
    public val currentMeanMs: Double,
) {
    public val deltaMs: Double get() = currentMeanMs - baselineMeanMs
    public val deltaPercent: Double
        get() =
            if (baselineMeanMs <= 0.0) {
                if (currentMeanMs <= 0.0) 0.0 else 100.0
            } else {
                deltaMs * 100.0 / baselineMeanMs
            }

    /** Regression = slower by both 10% and 0.25 ms (noise floor). */
    public val isRegression: Boolean get() = deltaPercent > 10.0 && deltaMs > 0.25
    public val isImprovement: Boolean get() = deltaPercent < -10.0 && deltaMs < -0.25
}

/** Whole-window comparison verdict. */
public data class ProfilerComparison(
    public val baseline: FrameStats,
    public val current: FrameStats,
    public val scopeDeltas: List<ScopeDelta>,
) {
    public val regressions: List<ScopeDelta> get() = scopeDeltas.filter { it.isRegression }
    public val improvements: List<ScopeDelta> get() = scopeDeltas.filter { it.isImprovement }
    public val meanDeltaMs: Double get() = current.meanMs - baseline.meanMs
    public val p95DeltaMs: Double get() = current.p95Ms - baseline.p95Ms

    public fun summaryLine(): String =
        "mean ${formatMs(baseline.meanMs)} -> ${formatMs(current.meanMs)} ms, " +
            "p95 ${formatMs(baseline.p95Ms)} -> ${formatMs(current.p95Ms)} ms, " +
            "${regressions.size} regression(s), ${improvements.size} improvement(s)"

    private fun formatMs(value: Double): String = (round(value * 100.0) / 100.0).toString()
}

/** Compares [current] against a saved [baseline] window. */
public fun compareProfilers(
    baseline: LiveProfiler,
    current: LiveProfiler,
): ProfilerComparison {
    val baselineScopes = baseline.scopesByCost().toMap()
    val currentScopes = current.scopesByCost().toMap()
    val deltas =
        (baselineScopes.keys + currentScopes.keys)
            .map { scope ->
                ScopeDelta(
                    scope = scope,
                    baselineMeanMs = baselineScopes[scope] ?: 0.0,
                    currentMeanMs = currentScopes[scope] ?: 0.0,
                )
            }.sortedByDescending { abs(it.deltaMs) }
    return ProfilerComparison(baseline.stats(), current.stats(), deltas)
}

/**
 * Snapshot of a profiler window that can be kept as a baseline while the
 * live window keeps rolling (deep copy of the samples).
 */
public fun LiveProfiler.snapshotWindow(): LiveProfiler {
    val copy = LiveProfiler(capacity = capacity, budgetMs = budgetMs)
    for (sample in samples()) copy.record(sample)
    return copy
}

/** JSON export of a profiler window + markers (local bug-report file). */
public object ProfilerExport {
    public fun toJson(
        profiler: LiveProfiler,
        markers: List<ProfilerMarker> = emptyList(),
    ): String {
        val stats = profiler.stats()
        return buildString {
            append("{\n")
            append("  \"budgetMs\": ").append(number(profiler.budgetMs)).append(",\n")
            append("  \"frames\": ").append(stats.count).append(",\n")
            append("  \"meanMs\": ").append(number(stats.meanMs)).append(",\n")
            append("  \"p95Ms\": ").append(number(stats.p95Ms)).append(",\n")
            append("  \"p99Ms\": ").append(number(stats.p99Ms)).append(",\n")
            append("  \"worstMs\": ").append(number(stats.maxMs)).append(",\n")
            append("  \"overBudget\": ").append(stats.framesOverBudget).append(",\n")
            append("  \"scopes\": {")
            append(
                profiler.scopesByCost().joinToString(", ") { (scope, mean) ->
                    "\"${escape(scope)}\": ${number(mean)}"
                },
            )
            append("},\n")
            append("  \"markers\": [")
            append(
                markers.joinToString(", ") { marker ->
                    "{\"frame\": ${marker.frameIndex}, \"label\": \"${escape(marker.label)}\"}"
                },
            )
            append("],\n")
            append("  \"samples\": [\n")
            val samples = profiler.samples()
            samples.forEachIndexed { index, sample ->
                append("    {\"frame\": ").append(sample.frameIndex)
                append(", \"totalMs\": ").append(number(sample.totalMs))
                append(", \"drawCalls\": ").append(sample.drawCalls)
                append(", \"triangles\": ").append(sample.triangles)
                append(", \"memoryMb\": ").append(number(sample.memoryMb))
                append(", \"scopes\": {")
                append(
                    sample.scopes.entries.joinToString(", ") { (scope, ms) ->
                        "\"${escape(scope)}\": ${number(ms)}"
                    },
                )
                append("}}")
                if (index < samples.lastIndex) append(",")
                append("\n")
            }
            append("  ]\n}")
        }
    }

    private fun number(value: Double): String = if (value.isFinite()) (round(value * 1000.0) / 1000.0).toString() else "0"

    private fun escape(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
}

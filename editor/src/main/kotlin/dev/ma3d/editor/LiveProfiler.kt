package dev.ma3d.editor

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/*
 * Live profiler model for Studio: a rolling window of frame samples with
 * per-scope breakdown, memory and draw-call series, hitch detection and
 * percentile statistics.
 *
 * The existing [ProfilerModel] aggregates scope means for the summary
 * panel; this model keeps the time series the frame-graph panel draws, so
 * a single 40 ms hitch stays visible instead of averaging away. Samples
 * are recorded by the play-in-editor loop (or seeded deterministically for
 * captures); nothing here reads a clock, keeping tests exact.
 */

/** One frame's measurements. Times are milliseconds. */
public data class FrameSample(
    public val frameIndex: Long,
    public val totalMs: Double,
    public val scopes: Map<String, Double> = emptyMap(),
    public val drawCalls: Int = 0,
    public val triangles: Long = 0,
    public val memoryMb: Double = 0.0,
    public val gcMs: Double = 0.0,
) {
    init {
        require(totalMs >= 0.0 && totalMs.isFinite()) { "frame time must be finite and non-negative" }
        require(drawCalls >= 0 && triangles >= 0) { "counts must be non-negative" }
    }

    /** Unattributed time: total minus the named scopes, floored at zero. */
    public val otherMs: Double get() = max(0.0, totalMs - scopes.values.sum())

    public fun overBudget(budgetMs: Double): Boolean = totalMs > budgetMs
}

/** Percentile/aggregate summary of a set of frame times. */
public data class FrameStats(
    public val count: Int,
    public val meanMs: Double,
    public val minMs: Double,
    public val maxMs: Double,
    public val medianMs: Double,
    public val p95Ms: Double,
    public val p99Ms: Double,
    public val stdDevMs: Double,
    public val framesOverBudget: Int,
    public val budgetMs: Double,
) {
    public val meanFps: Double get() = if (meanMs > 0.0) 1000.0 / meanMs else 0.0
    public val worstFps: Double get() = if (maxMs > 0.0) 1000.0 / maxMs else 0.0
    public val overBudgetPercent: Double
        get() = if (count == 0) 0.0 else framesOverBudget * 100.0 / count

    public companion object {
        public val EMPTY: FrameStats =
            FrameStats(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 16.7)

        public fun of(
            timesMs: List<Double>,
            budgetMs: Double,
        ): FrameStats {
            if (timesMs.isEmpty()) return EMPTY.copy(budgetMs = budgetMs)
            val sorted = timesMs.sorted()
            val mean = timesMs.average()
            val variance = timesMs.sumOf { (it - mean) * (it - mean) } / timesMs.size

            fun percentile(p: Double): Double {
                val rank = ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
                return sorted[rank - 1]
            }
            return FrameStats(
                count = timesMs.size,
                meanMs = mean,
                minMs = sorted.first(),
                maxMs = sorted.last(),
                medianMs = percentile(50.0),
                p95Ms = percentile(95.0),
                p99Ms = percentile(99.0),
                stdDevMs = sqrt(variance),
                framesOverBudget = timesMs.count { it > budgetMs },
                budgetMs = budgetMs,
            )
        }
    }
}

/** A frame that blew the budget by enough to feel like a hitch. */
public data class Hitch(
    public val frameIndex: Long,
    public val totalMs: Double,
    public val budgetMs: Double,
    public val dominantScope: String?,
) {
    public val overByMs: Double get() = totalMs - budgetMs
}

/**
 * Rolling frame window. Capacity is in frames (default ~10 s at 60 fps);
 * older samples drop out so the panel always shows "now".
 */
public class LiveProfiler(
    public val capacity: Int = 600,
    public var budgetMs: Double = 16.7,
) {
    private val samples = ArrayDeque<FrameSample>()
    private var nextFrameIndex: Long = 0

    init {
        require(capacity > 0) { "profiler capacity must be positive" }
        require(budgetMs > 0.0) { "frame budget must be positive" }
    }

    public val size: Int get() = samples.size
    public val isEmpty: Boolean get() = samples.isEmpty()

    /** Records a frame, assigning the next index when [sample] has none. */
    public fun record(sample: FrameSample): FrameSample {
        val stored =
            if (sample.frameIndex < 0) sample.copy(frameIndex = nextFrameIndex) else sample
        nextFrameIndex = max(nextFrameIndex, stored.frameIndex + 1)
        samples.addLast(stored)
        while (samples.size > capacity) samples.removeFirst()
        return stored
    }

    public fun record(
        totalMs: Double,
        scopes: Map<String, Double> = emptyMap(),
        drawCalls: Int = 0,
        triangles: Long = 0,
        memoryMb: Double = 0.0,
        gcMs: Double = 0.0,
    ): FrameSample = record(FrameSample(-1, totalMs, scopes, drawCalls, triangles, memoryMb, gcMs))

    public fun clear() {
        samples.clear()
    }

    public fun samples(): List<FrameSample> = samples.toList()

    public fun latest(): FrameSample? = samples.lastOrNull()

    /** Most recent [count] samples, oldest first (frame-graph bars). */
    public fun recent(count: Int): List<FrameSample> = samples.takeLast(count)

    public fun stats(): FrameStats = FrameStats.of(samples.map { it.totalMs }, budgetMs)

    /** Stats over only the most recent [count] frames. */
    public fun recentStats(count: Int): FrameStats = FrameStats.of(recent(count).map { it.totalMs }, budgetMs)

    /** Scope names seen in the window, sorted by mean cost descending. */
    public fun scopesByCost(): List<Pair<String, Double>> {
        val totals = HashMap<String, Double>()
        val counts = HashMap<String, Int>()
        for (sample in samples) {
            for ((scope, ms) in sample.scopes) {
                totals[scope] = (totals[scope] ?: 0.0) + ms
                counts[scope] = (counts[scope] ?: 0) + 1
            }
        }
        return totals.entries
            .map { (scope, total) -> scope to total / (counts[scope] ?: 1) }
            .sortedByDescending { it.second }
    }

    public fun scopeSeries(scope: String): List<Double> = samples.map { it.scopes[scope] ?: 0.0 }

    public fun memorySeries(): List<Double> = samples.map { it.memoryMb }

    public fun drawCallSeries(): List<Int> = samples.map { it.drawCalls }

    public fun peakMemoryMb(): Double = samples.maxOfOrNull { it.memoryMb } ?: 0.0

    public fun meanDrawCalls(): Double = if (samples.isEmpty()) 0.0 else samples.sumOf { it.drawCalls }.toDouble() / samples.size

    /**
     * Frames over [multiplier]× budget (default 2×: a dropped frame at
     * 60 fps), worst first, capped at [limit].
     */
    public fun hitches(
        multiplier: Double = 2.0,
        limit: Int = 20,
    ): List<Hitch> =
        samples
            .filter { it.totalMs > budgetMs * multiplier }
            .map { sample ->
                Hitch(
                    frameIndex = sample.frameIndex,
                    totalMs = sample.totalMs,
                    budgetMs = budgetMs,
                    dominantScope = sample.scopes.maxByOrNull { it.value }?.key,
                )
            }.sortedByDescending { it.totalMs }
            .take(limit)

    /** Bar heights normalised to [ceilingMs] for the frame graph. */
    public fun normalizedBars(
        count: Int,
        ceilingMs: Double = budgetMs * 2.0,
    ): List<Float> = recent(count).map { (it.totalMs / ceilingMs).coerceIn(0.0, 1.0).toFloat() }

    /** CSV export for attaching to a bug report (local file only). */
    public fun toCsv(): String =
        buildString {
            val scopes = scopesByCost().map { it.first }
            append("frame,total_ms,draw_calls,triangles,memory_mb,gc_ms")
            for (scope in scopes) append(",").append(scope.replace(',', '_')).append("_ms")
            append('\n')
            for (sample in samples) {
                append(sample.frameIndex).append(',').append(formatMs(sample.totalMs))
                append(',').append(sample.drawCalls).append(',').append(sample.triangles)
                append(',').append(formatMs(sample.memoryMb)).append(',').append(formatMs(sample.gcMs))
                for (scope in scopes) append(',').append(formatMs(sample.scopes[scope] ?: 0.0))
                append('\n')
            }
        }

    /** One-line summary for the status bar / console. */
    public fun summaryLine(): String {
        val stats = stats()
        if (stats.count == 0) return "profiler: no frames yet"
        return "profiler: ${formatMs(stats.meanMs)} ms avg (${formatMs(stats.meanFps)} fps), " +
            "p95 ${formatMs(stats.p95Ms)} ms, worst ${formatMs(stats.maxMs)} ms, " +
            "${stats.framesOverBudget}/${stats.count} over ${formatMs(budgetMs)} ms budget, " +
            "${formatMs(meanDrawCalls())} draw calls, peak ${formatMs(peakMemoryMb())} MB"
    }

    private fun formatMs(value: Double): String {
        val rounded = kotlin.math.round(value * 100.0) / 100.0
        return if (rounded == rounded.toLong().toDouble()) {
            rounded.toLong().toString()
        } else {
            rounded.toString()
        }
    }

    public companion object {
        /**
         * Deterministic demo window (seeded wave + two hitches) so captures
         * and first-run panels show a realistic frame graph before play.
         */
        public fun seeded(frames: Int = 240): LiveProfiler {
            val profiler = LiveProfiler()
            for (i in 0 until frames) {
                val wave = kotlin.math.sin(i * 0.11) * 1.8 + kotlin.math.sin(i * 0.031) * 1.2
                var total = 11.5 + wave
                if (i == frames / 3) total = 38.0
                if (i == frames * 2 / 3) total = 27.5
                val render = total * 0.46
                val physics = total * 0.18
                val update = total * 0.22
                profiler.record(
                    totalMs = total,
                    scopes =
                        mapOf(
                            "render" to render,
                            "update" to update,
                            "physics" to physics,
                            "rotlang-vm" to total * 0.07,
                            "audio" to total * 0.03,
                        ),
                    drawCalls = 180 + (kotlin.math.sin(i * 0.07) * 40).toInt(),
                    triangles = 420_000L + (kotlin.math.sin(i * 0.05) * 60_000).toLong(),
                    memoryMb = 512.0 + i * 0.08 + kotlin.math.sin(i * 0.02) * 6.0,
                    gcMs = if (i % 90 == 0) 2.4 else 0.0,
                )
            }
            return profiler
        }
    }
}

/**
 * Play-in-editor session control: play/pause/step with a fixed-step
 * accumulator, time scale, single-stepping while paused, and hot-reload
 * change tracking. The engine loop asks [advance] how many fixed steps to
 * run for a wall-clock delta; determinism comes from the fixed step, not
 * from the display refresh rate.
 */
public enum class PlaySessionState {
    STOPPED,
    PLAYING,
    PAUSED,
}

public class PlaySession(
    public val fixedStepSeconds: Double = 1.0 / 120.0,
    public val maxStepsPerFrame: Int = 8,
) {
    public var state: PlaySessionState = PlaySessionState.STOPPED
        private set
    public var frame: Long = 0
        private set
    public var timeScale: Double = 1.0
        private set
    private var accumulator: Double = 0.0
    private var pendingSteps: Int = 0

    public val simulatedSeconds: Double get() = frame * fixedStepSeconds
    public val isPlaying: Boolean get() = state == PlaySessionState.PLAYING
    public val isPaused: Boolean get() = state == PlaySessionState.PAUSED

    init {
        require(fixedStepSeconds > 0.0) { "fixed step must be positive" }
        require(maxStepsPerFrame > 0) { "max steps must be positive" }
    }

    public fun play() {
        if (state == PlaySessionState.STOPPED) {
            frame = 0
            accumulator = 0.0
            pendingSteps = 0
        }
        state = PlaySessionState.PLAYING
    }

    public fun pause() {
        if (state == PlaySessionState.PLAYING) state = PlaySessionState.PAUSED
    }

    public fun togglePlayPause() {
        when (state) {
            PlaySessionState.STOPPED, PlaySessionState.PAUSED -> play()
            PlaySessionState.PLAYING -> pause()
        }
    }

    public fun stop() {
        state = PlaySessionState.STOPPED
        frame = 0
        accumulator = 0.0
        pendingSteps = 0
    }

    /** Queues exactly one fixed step (only meaningful while paused). */
    public fun stepOnce() {
        if (state == PlaySessionState.STOPPED) play()
        state = PlaySessionState.PAUSED
        pendingSteps++
    }

    /** Queues [steps] fixed steps while paused (step 1 s, step to event…). */
    public fun stepMany(steps: Int) {
        require(steps > 0) { "steps must be positive" }
        if (state == PlaySessionState.STOPPED) play()
        state = PlaySessionState.PAUSED
        pendingSteps += steps
    }

    public fun setTimeScale(scale: Double) {
        require(scale in 0.05..8.0) { "time scale must be within 0.05..8" }
        timeScale = scale
    }

    /**
     * Fixed steps to simulate for [wallDeltaSeconds]. While paused this is
     * the queued single-steps; while playing the accumulator converts wall
     * time (× time scale) into whole steps, dropping backlog beyond
     * [maxStepsPerFrame] instead of spiralling.
     */
    public fun advance(wallDeltaSeconds: Double): Int {
        require(wallDeltaSeconds >= 0.0 && wallDeltaSeconds.isFinite()) { "delta must be finite" }
        val steps =
            when (state) {
                PlaySessionState.STOPPED -> 0
                PlaySessionState.PAUSED -> {
                    val queued = pendingSteps
                    pendingSteps = 0
                    queued
                }
                PlaySessionState.PLAYING -> {
                    accumulator += wallDeltaSeconds * timeScale
                    var due = (accumulator / fixedStepSeconds).toInt()
                    if (due > maxStepsPerFrame) {
                        due = maxStepsPerFrame
                        accumulator = 0.0
                    } else {
                        accumulator -= due * fixedStepSeconds
                    }
                    due
                }
            }
        frame += steps
        return steps
    }

    /** Interpolation alpha between the last two fixed states, 0..1. */
    public val interpolationAlpha: Double
        get() = (accumulator / fixedStepSeconds).coerceIn(0.0, 1.0)
}

/** One entity's editable state in a scene snapshot (path-keyed). */
public data class EntitySnapshot(
    public val path: String,
    public val properties: Map<String, String>,
)

/** Difference between two scene snapshots, for hot reload reporting. */
public data class SceneDiff(
    public val added: List<String>,
    public val removed: List<String>,
    public val changed: Map<String, List<String>>,
) {
    public val changeCount: Int get() = added.size + removed.size + changed.values.sumOf { it.size }
    public val isEmpty: Boolean get() = changeCount == 0

    public fun summary(): String =
        if (isEmpty) {
            "no changes"
        } else {
            "${added.size} added, ${removed.size} removed, " +
                "${changed.values.sumOf { it.size }} properties changed"
        }
}

/**
 * Hot-reload bookkeeping: while playing, edits to the scene/graph are
 * diffed against the running snapshot so Studio can apply (and report)
 * exactly what changed instead of restarting the session.
 */
public class HotReloadTracker {
    private var running: Map<String, EntitySnapshot> = emptyMap()
    private var appliedReloads: Int = 0

    public val reloadCount: Int get() = appliedReloads
    public val trackedEntities: Int get() = running.size

    /** Captures the snapshot the running session started from. */
    public fun begin(snapshot: List<EntitySnapshot>) {
        running = snapshot.associateBy { it.path }
        appliedReloads = 0
    }

    /** Diff of [current] against the running snapshot, without applying. */
    public fun diff(current: List<EntitySnapshot>): SceneDiff {
        val currentByPath = current.associateBy { it.path }
        val added = (currentByPath.keys - running.keys).sorted()
        val removed = (running.keys - currentByPath.keys).sorted()
        val changed = LinkedHashMap<String, List<String>>()
        for ((path, snapshot) in currentByPath) {
            val before = running[path] ?: continue
            val keys = (before.properties.keys + snapshot.properties.keys).sorted()
            val differing = keys.filter { before.properties[it] != snapshot.properties[it] }
            if (differing.isNotEmpty()) changed[path] = differing
        }
        return SceneDiff(added, removed, changed)
    }

    /** Applies [current] as the new running snapshot; returns the diff. */
    public fun apply(current: List<EntitySnapshot>): SceneDiff {
        val result = diff(current)
        if (!result.isEmpty) appliedReloads++
        running = current.associateBy { it.path }
        return result
    }

    public fun reset() {
        running = emptyMap()
        appliedReloads = 0
    }
}

/** A watch row: a named expression over play-session variables. */
public data class WatchEntry(
    public val expression: String,
    public val value: String,
    public val changed: Boolean,
)

/**
 * Watch list + visual-node breakpoints for play mode. Expressions are
 * simple `name` or `name.field` lookups over the variable map the VM
 * publishes each frame — deterministic, no eval of arbitrary code.
 */
public class PlayDebugger {
    private val watches = LinkedHashMap<String, String>()
    private val breakpoints = LinkedHashSet<String>()
    private var lastHitNode: String? = null

    public fun addWatch(expression: String) {
        val trimmed = expression.trim()
        require(trimmed.isNotEmpty()) { "watch expression must not be blank" }
        watches.putIfAbsent(trimmed, "—")
    }

    public fun removeWatch(expression: String): Boolean = watches.remove(expression.trim()) != null

    public fun watchExpressions(): List<String> = watches.keys.toList()

    /** Refreshes watch values from [variables]; flags rows that changed. */
    public fun refresh(variables: Map<String, String>): List<WatchEntry> =
        watches.entries.map { (expression, previous) ->
            val value = variables[expression] ?: variables[expression.substringBefore('.')] ?: "—"
            val changed = value != previous && previous != "—"
            watches[expression] = value
            WatchEntry(expression, value, changed)
        }

    public fun toggleBreakpoint(nodeId: String): Boolean =
        if (nodeId in breakpoints) {
            breakpoints.remove(nodeId)
            false
        } else {
            breakpoints.add(nodeId)
            true
        }

    public fun hasBreakpoint(nodeId: String): Boolean = nodeId in breakpoints

    public fun breakpoints(): Set<String> = breakpoints.toSet()

    /**
     * Called by the VM when a visual node executes; true means "pause
     * here". The same node does not re-trigger until another node runs,
     * so stepping over a breakpoint works.
     */
    public fun onNodeExecuted(nodeId: String): Boolean {
        val hit = nodeId in breakpoints && nodeId != lastHitNode
        lastHitNode = if (hit) nodeId else null
        return hit
    }

    public fun clearBreakpoints() {
        breakpoints.clear()
        lastHitNode = null
    }
}

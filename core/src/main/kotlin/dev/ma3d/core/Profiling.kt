package dev.ma3d.core

import kotlin.math.pow

// Frame budgets and profiling depth beyond FrameProfiler (Runtime.kt):
// log-scale timing histograms, a counter/gauge registry, deterministic
// budget enforcement for optional work, nested scope recording with Chrome
// trace export, and rolling frame statistics. All clocks are injected so
// enforcement decisions are reproducible in tests and replays.

/**
 * Log-scale histogram for nanosecond timings: bucket i covers
 * [2^(i/2), 2^((i+1)/2)) nanoseconds, giving ~41% resolution from 1ns to
 * seconds in a fixed 128 buckets. Percentiles return bucket lower bounds,
 * which is the conservative answer for budget checks.
 */
public class TimingHistogram {
    private val buckets: LongArray = LongArray(BUCKET_COUNT)

    public var count: Long = 0L
        private set

    public var sumNanos: Long = 0L
        private set

    public var minNanos: Long = Long.MAX_VALUE
        private set

    public var maxNanos: Long = 0L
        private set

    public fun record(nanos: Long) {
        require(nanos >= 0L) { "nanos must be >= 0" }
        count++
        sumNanos += nanos
        if (nanos < minNanos) minNanos = nanos
        if (nanos > maxNanos) maxNanos = nanos
        buckets[bucketIndex(nanos)]++
    }

    public fun meanNanos(): Double = if (count == 0L) 0.0 else sumNanos.toDouble() / count

    /** Lower bound of the bucket containing the p-th percentile (p in [0,1]). */
    public fun percentileNanos(p: Double): Long {
        require(p in 0.0..1.0) { "p must be in [0,1]" }
        if (count == 0L) return 0L
        val rank = (p * (count - 1)).toLong()
        var cumulative = 0L
        for (i in buckets.indices) {
            cumulative += buckets[i]
            if (rank < cumulative) return bucketLowerBound(i)
        }
        return maxNanos
    }

    public fun bucketCount(index: Int): Long = buckets[index]

    /** Fraction of samples at or above [thresholdNanos] (bucket-granular). */
    public fun fractionAtLeast(thresholdNanos: Long): Double {
        if (count == 0L) return 0.0
        val start = bucketIndex(thresholdNanos)
        var above = 0L
        for (i in start until BUCKET_COUNT) above += buckets[i]
        return above.toDouble() / count
    }

    public fun merge(other: TimingHistogram) {
        for (i in buckets.indices) buckets[i] += other.buckets[i]
        count += other.count
        sumNanos += other.sumNanos
        if (other.minNanos < minNanos) minNanos = other.minNanos
        if (other.maxNanos > maxNanos) maxNanos = other.maxNanos
    }

    public fun reset() {
        buckets.fill(0L)
        count = 0L
        sumNanos = 0L
        minNanos = Long.MAX_VALUE
        maxNanos = 0L
    }

    public companion object {
        public const val BUCKET_COUNT: Int = 128

        public fun bucketIndex(nanos: Long): Int {
            if (nanos <= 1L) return 0
            // index = floor(2 * log2(nanos)), clamped.
            val bits = 63 - nanos.countLeadingZeroBits()
            val scaled = (nanos.toDouble() / (1L shl bits).toDouble())
            val fraction = if (scaled >= 1.4142135623730951) 1 else 0
            return minOf(BUCKET_COUNT - 1, bits * 2 + fraction)
        }

        public fun bucketLowerBound(index: Int): Long {
            require(index in 0 until BUCKET_COUNT) { "bucket index out of range" }
            return 2.0.pow(index / 2.0).toLong()
        }
    }
}

/** A named monotonic counter plus optional gauge value. */
public class Metric(
    public val name: String,
) {
    public var counter: Long = 0L
        private set

    public var gauge: Double = 0.0
        private set

    public var gaugeSet: Boolean = false
        private set

    public fun increment(by: Long = 1L) {
        counter += by
    }

    public fun setGauge(value: Double) {
        gauge = value
        gaugeSet = true
    }

    public fun reset() {
        counter = 0L
        gauge = 0.0
        gaugeSet = false
    }
}

/**
 * Registry of counters/gauges with deterministic (sorted) snapshots, for
 * debug overlays and telemetry export. Registration is explicit so typos in
 * metric names fail loudly instead of creating silent duplicates.
 */
public class MetricRegistry {
    private val metrics: LinkedHashMap<String, Metric> = LinkedHashMap()

    public fun register(name: String): Metric {
        require(name.isNotBlank()) { "metric name must not be blank" }
        require(name !in metrics) { "metric already registered: $name" }
        val metric = Metric(name)
        metrics[name] = metric
        return metric
    }

    public fun getOrRegister(name: String): Metric = metrics[name] ?: register(name)

    public fun metric(name: String): Metric? = metrics[name]

    public fun increment(
        name: String,
        by: Long = 1L,
    ) {
        getOrRegister(name).increment(by)
    }

    public fun setGauge(
        name: String,
        value: Double,
    ) {
        getOrRegister(name).setGauge(value)
    }

    public fun names(): List<String> = metrics.keys.sorted()

    /** Sorted `name=value` lines; counters as integers, gauges with 3 decimals. */
    public fun snapshotLines(): List<String> =
        names().map { name ->
            val metric = metrics.getValue(name)
            if (metric.gaugeSet) {
                "$name=${formatGauge(metric.gauge)} (count=${metric.counter})"
            } else {
                "$name=${metric.counter}"
            }
        }

    public fun resetAll() {
        for (metric in metrics.values) metric.reset()
    }

    private fun formatGauge(value: Double): String {
        val scaled = kotlin.math.round(value * 1000.0).toLong()
        val sign = if (scaled < 0) "-" else ""
        val absScaled = if (scaled < 0) -scaled else scaled
        return "$sign${absScaled / 1000}.${(absScaled % 1000).toString().padStart(3, '0')}"
    }
}

/** What the budget enforcer decided for one piece of optional work. */
public enum class BudgetDecision {
    /** Run it now; it fits the remaining frame budget. */
    RUN,

    /** Skip this frame; retry next frame (work is deferrable). */
    DEFER,

    /** Drop it: it has been deferred too many times already. */
    DROP,
}

/**
 * Deterministic frame-budget enforcement for optional/deferrable work
 * (ambient AI, streaming, cosmetic particles). Each named system gets a
 * per-frame nanosecond allowance; the enforcer tracks an exponential moving
 * average of measured cost and decides RUN/DEFER/DROP purely from that
 * state plus the caller's remaining budget, so the same input sequence
 * always yields the same decisions (replay-safe quality scaling).
 */
public class BudgetEnforcer(
    public val frameBudgetNanos: Long,
    public val maxDeferrals: Int = 8,
) {
    init {
        require(frameBudgetNanos > 0L) { "frameBudgetNanos must be > 0" }
        require(maxDeferrals >= 0) { "maxDeferrals must be >= 0" }
    }

    private class SystemState(
        val allowanceNanos: Long,
        val priority: Int,
    ) {
        var emaCostNanos: Double = 0.0
        var samples: Long = 0L
        var deferrals: Int = 0
        var runs: Long = 0L
        var drops: Long = 0L
    }

    private val systems: LinkedHashMap<String, SystemState> = LinkedHashMap()

    public var frameIndex: Long = 0L
        private set

    private var spentThisFrameNanos: Long = 0L

    /**
     * Registers a system. [allowanceFraction] is its share of the frame
     * budget; [priority] breaks contention (higher runs first when the
     * caller asks [decide] in priority order — the enforcer itself is
     * order-agnostic and purely budget-driven).
     */
    public fun register(
        name: String,
        allowanceFraction: Double,
        priority: Int = 0,
    ) {
        require(name !in systems) { "system already registered: $name" }
        require(allowanceFraction in 0.0..1.0) { "allowanceFraction must be in [0,1]" }
        systems[name] = SystemState((frameBudgetNanos * allowanceFraction).toLong(), priority)
    }

    public fun beginFrame() {
        frameIndex++
        spentThisFrameNanos = 0L
    }

    public fun remainingNanos(): Long = maxOf(0L, frameBudgetNanos - spentThisFrameNanos)

    public fun spentNanos(): Long = spentThisFrameNanos

    /**
     * Decides whether [name] may run now. A system with no cost history is
     * allowed to run once (to measure it). Afterwards it runs when its EMA
     * cost fits both its allowance (with 25% headroom for variance) and the
     * frame's remaining budget; otherwise it defers, and after
     * [maxDeferrals] consecutive deferrals the work is dropped once and the
     * counter resets (so a permanently-over-budget system degrades to
     * running 1-in-(maxDeferrals+1) frames instead of starving forever).
     */
    public fun decide(name: String): BudgetDecision {
        val state = systems[name] ?: throw IllegalArgumentException("unregistered system: $name")
        if (state.samples == 0L) return BudgetDecision.RUN
        val estimated = state.emaCostNanos
        val fitsAllowance = estimated <= state.allowanceNanos * 1.25
        val fitsFrame = estimated <= remainingNanos()
        if (fitsAllowance && fitsFrame) {
            state.deferrals = 0
            return BudgetDecision.RUN
        }
        state.deferrals++
        return if (state.deferrals > maxDeferrals) {
            state.deferrals = 0
            state.drops++
            // Force a run next decision by clearing history: stale EMA after
            // a quality change should not block forever.
            state.samples = 0L
            BudgetDecision.DROP
        } else {
            BudgetDecision.DEFER
        }
    }

    /** Reports the measured cost of a run that [decide] allowed. */
    public fun reportCost(
        name: String,
        costNanos: Long,
    ) {
        val state = systems[name] ?: throw IllegalArgumentException("unregistered system: $name")
        require(costNanos >= 0L) { "costNanos must be >= 0" }
        spentThisFrameNanos += costNanos
        state.runs++
        state.emaCostNanos =
            if (state.samples == 0L) {
                costNanos.toDouble()
            } else {
                state.emaCostNanos + (costNanos - state.emaCostNanos) * 0.2
            }
        state.samples++
    }

    public fun estimatedCostNanos(name: String): Double =
        systems[name]?.emaCostNanos ?: throw IllegalArgumentException("unregistered system: $name")

    public fun runCount(name: String): Long = systems[name]?.runs ?: throw IllegalArgumentException("unregistered system: $name")

    public fun dropCount(name: String): Long = systems[name]?.drops ?: throw IllegalArgumentException("unregistered system: $name")

    /** System names sorted by descending priority, then name. */
    public fun systemsByPriority(): List<String> =
        systems.entries
            .sortedWith(compareByDescending<Map.Entry<String, SystemState>> { it.value.priority }.thenBy { it.key })
            .map { it.key }
}

/** One completed profiling scope. Times are nanoseconds on the injected clock. */
public data class ScopeRecord(
    public val name: String,
    public val depth: Int,
    public val startNanos: Long,
    public val durationNanos: Long,
    public val selfNanos: Long,
)

/**
 * Nested scope profiler with an injected clock. Records completed scopes in
 * completion order, computes self time (duration minus children), and can
 * export Chrome trace-event JSON for chrome://tracing / Perfetto.
 */
public class ScopeProfiler(
    private val clock: () -> Long = System::nanoTime,
    public val capacity: Int = 8192,
) {
    init {
        require(capacity > 0) { "capacity must be > 0" }
    }

    private class OpenScope(
        val name: String,
        val depth: Int,
        val startNanos: Long,
    ) {
        var childNanos: Long = 0L
    }

    private val stack: ArrayList<OpenScope> = ArrayList()
    private val records: ArrayList<ScopeRecord> = ArrayList()

    public var droppedRecords: Long = 0L
        private set

    public fun begin(name: String) {
        stack.add(OpenScope(name, stack.size, clock()))
    }

    /** Ends the innermost scope; [name] must match (catches mismatched nesting). */
    public fun end(name: String): ScopeRecord {
        check(stack.isNotEmpty()) { "end($name) with no open scope" }
        val open = stack.removeAt(stack.size - 1)
        check(open.name == name) { "scope mismatch: expected end(${open.name}), got end($name)" }
        val duration = clock() - open.startNanos
        val record =
            ScopeRecord(
                name = name,
                depth = open.depth,
                startNanos = open.startNanos,
                durationNanos = duration,
                selfNanos = maxOf(0L, duration - open.childNanos),
            )
        stack.lastOrNull()?.let { it.childNanos += duration }
        if (records.size < capacity) {
            records.add(record)
        } else {
            droppedRecords++
        }
        return record
    }

    public inline fun <T> scope(
        name: String,
        block: () -> T,
    ): T {
        begin(name)
        try {
            return block()
        } finally {
            end(name)
        }
    }

    public fun openDepth(): Int = stack.size

    public fun records(): List<ScopeRecord> = records.toList()

    /** Total self time per scope name, descending. */
    public fun selfTimeByName(): List<Pair<String, Long>> {
        val totals = HashMap<String, Long>()
        for (record in records) {
            totals[record.name] = (totals[record.name] ?: 0L) + record.selfNanos
        }
        return totals.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    public fun clear() {
        records.clear()
        droppedRecords = 0L
    }

    /**
     * Chrome trace-event JSON (complete events, microsecond timestamps).
     * Names are escaped; the output loads in chrome://tracing and Perfetto.
     */
    public fun toChromeTraceJson(processName: String = "ma3d"): String {
        val out = StringBuilder()
        out.append("{\"traceEvents\":[")
        var first = true
        for (record in records) {
            if (!first) out.append(',')
            first = false
            out.append("{\"name\":\"").append(escapeJson(record.name)).append('"')
            out.append(",\"cat\":\"").append(escapeJson(processName)).append('"')
            out.append(",\"ph\":\"X\",\"ts\":").append(record.startNanos / 1000)
            out.append(",\"dur\":").append(record.durationNanos / 1000)
            out.append(",\"pid\":1,\"tid\":").append(record.depth)
            out.append('}')
        }
        out.append("]}")
        return out.toString()
    }

    private fun escapeJson(text: String): String {
        val out = StringBuilder(text.length)
        for (c in text) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (c < ' ') out.append("\\u").append(c.code.toString(16).padStart(4, '0')) else out.append(c)
            }
        }
        return out.toString()
    }
}

/**
 * Rolling frame-time statistics over the last [windowSize] frames with exact
 * percentiles (sorted copy per query; query once per second, not per frame).
 */
public class RollingFrameStats(
    public val windowSize: Int = 240,
) {
    init {
        require(windowSize > 0) { "windowSize must be > 0" }
    }

    private val ring: LongArray = LongArray(windowSize)
    private var head: Int = 0

    public var totalFrames: Long = 0L
        private set

    public val size: Int get() = minOf(totalFrames, windowSize.toLong()).toInt()

    public fun recordFrame(frameNanos: Long) {
        require(frameNanos >= 0L) { "frameNanos must be >= 0" }
        ring[head] = frameNanos
        head = (head + 1) % windowSize
        totalFrames++
    }

    public fun meanNanos(): Double {
        if (size == 0) return 0.0
        var sum = 0L
        for (i in 0 until size) sum += ring[i]
        return sum.toDouble() / size
    }

    /** Exact percentile over the window (nearest-rank), p in [0,1]. */
    public fun percentileNanos(p: Double): Long {
        require(p in 0.0..1.0) { "p must be in [0,1]" }
        if (size == 0) return 0L
        val sorted = ring.copyOf(size).sortedArray()
        val rank = (p * (size - 1)).toInt()
        return sorted[rank]
    }

    public fun worstNanos(): Long = percentileNanos(1.0)

    public fun framesOver(budgetNanos: Long): Int {
        var count = 0
        for (i in 0 until size) if (ring[i] > budgetNanos) count++
        return count
    }

    /** "1% low" FPS: FPS implied by the 99th-percentile frame time. */
    public fun onePercentLowFps(): Double {
        val p99 = percentileNanos(0.99)
        return if (p99 <= 0L) 0.0 else 1_000_000_000.0 / p99
    }

    public fun averageFps(): Double {
        val mean = meanNanos()
        return if (mean <= 0.0) 0.0 else 1_000_000_000.0 / mean
    }

    /** Jank score: p99/mean ratio; 1.0 is perfectly even pacing. */
    public fun jankRatio(): Double {
        val mean = meanNanos()
        return if (mean <= 0.0) 1.0 else percentileNanos(0.99) / mean
    }

    public fun reset() {
        head = 0
        totalFrames = 0L
    }
}

/** Exponential moving average with bias correction (Adam-style), for costs. */
public class EmaTracker(
    public val alpha: Double = 0.1,
) {
    init {
        require(alpha in 0.0..1.0 && alpha > 0.0) { "alpha must be in (0,1]" }
    }

    private var ema: Double = 0.0

    public var samples: Long = 0L
        private set

    public fun add(value: Double): Double {
        samples++
        ema += (value - ema) * alpha
        return correctedValue()
    }

    /** Bias-corrected current estimate (same as [correctedValue]). */
    public fun value(): Double = correctedValue()

    /** Bias-corrected estimate; equals the plain EMA once warmed up. */
    public fun correctedValue(): Double {
        if (samples == 0L) return 0.0
        val correction = 1.0 - (1.0 - alpha).pow(samples.toDouble())
        return if (correction <= 0.0) ema else ema / correction
    }

    public fun reset() {
        ema = 0.0
        samples = 0L
    }
}

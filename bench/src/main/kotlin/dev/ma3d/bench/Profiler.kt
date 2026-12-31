package dev.ma3d.bench

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Integrated frame profiler with per-system marks, histograms and budget
 * enforcement.
 *
 * The clock is injected. [SystemNanoClock] measures real time for tools and
 * benchmarks; [ManualClock] is advanced explicitly by a deterministic cost
 * model (entities processed, draw calls issued, script calls made), which is
 * what a fixed-step simulation must use when budget decisions feed back into
 * gameplay: wall-clock jitter must never change simulation outcomes, so a
 * replayed run enforces exactly the same budgets as the original.
 *
 * A frame is bracketed by [Profiler.beginFrame] / [Profiler.endFrame].
 * Inside a frame, systems are timed with [Profiler.measure] or explicit
 * [Profiler.begin]/[Profiler.end] marks (marks may nest; a nested mark's
 * time also counts toward its parent, mirroring how a render mark contains
 * culling). Counters ([Profiler.count]) and gauges ([Profiler.gauge]) carry
 * the non-time budgets: entities simulated, draw calls, particles, bytes.
 */

public fun interface NanoClock {
    public fun nowNanos(): Long
}

public object SystemNanoClock : NanoClock {
    public override fun nowNanos(): Long = System.nanoTime()
}

/** Deterministic clock advanced by hand; the simulation cost-model clock. */
public class ManualClock(
    startNanos: Long = 0L,
) : NanoClock {
    public var nanos: Long = startNanos
        private set

    public override fun nowNanos(): Long = nanos

    public fun advance(deltaNanos: Long) {
        require(deltaNanos >= 0L) { "cannot advance a clock backwards: $deltaNanos" }
        nanos += deltaNanos
    }

    public fun advanceMicros(micros: Long): Unit = advance(micros * 1_000L)

    public fun advanceMillis(millis: Double) {
        require(millis.isFinite() && millis >= 0.0) { "millis must be >= 0, got $millis" }
        advance((millis * 1_000_000.0).toLong())
    }

    public fun reset(toNanos: Long = 0L) {
        nanos = toNanos
    }
}

/**
 * Fixed-bucket histogram over nanosecond samples. Buckets are upper bounds;
 * a sample lands in the first bucket whose bound exceeds it, or in the
 * overflow bucket. Percentiles are therefore approximate by design (bounded
 * by bucket width), which is the right trade for always-on profiling: O(1)
 * record, no allocation, mergeable across frames and runs.
 */
public class Histogram(
    public val bucketBoundsNanos: LongArray = DEFAULT_BOUNDS.copyOf(),
) {
    init {
        require(bucketBoundsNanos.isNotEmpty()) { "histogram needs at least one bucket" }
        require(bucketBoundsNanos.all { it > 0L }) { "bucket bounds must be positive" }
        require((0 until bucketBoundsNanos.size - 1).all { bucketBoundsNanos[it] < bucketBoundsNanos[it + 1] }) {
            "bucket bounds must be strictly increasing"
        }
    }

    private val buckets: LongArray = LongArray(bucketBoundsNanos.size + 1)

    public var count: Long = 0L
        private set

    public var sumNanos: Long = 0L
        private set

    public var minNanos: Long = Long.MAX_VALUE
        private set

    public var maxNanos: Long = 0L
        private set

    public fun record(nanos: Long) {
        require(nanos >= 0L) { "sample must be >= 0, got $nanos" }
        var index = bucketBoundsNanos.size
        for (i in bucketBoundsNanos.indices) {
            if (nanos < bucketBoundsNanos[i]) {
                index = i
                break
            }
        }
        buckets[index]++
        count++
        sumNanos += nanos
        if (nanos < minNanos) minNanos = nanos
        if (nanos > maxNanos) maxNanos = nanos
    }

    public fun bucketCounts(): LongArray = buckets.copyOf()

    public val overflowCount: Long get() = buckets[buckets.size - 1]

    public fun meanNanos(): Double = if (count == 0L) 0.0 else sumNanos.toDouble() / count

    /**
     * Approximate percentile: the upper bound of the bucket containing the
     * rank, linearly interpolated inside the bucket. Exact for min/max via
     * [minNanos]/[maxNanos]; p100 returns [maxNanos].
     */
    public fun percentile(p: Double): Double {
        require(p in 0.0..1.0) { "percentile must be in [0, 1], got $p" }
        if (count == 0L) return 0.0
        if (p >= 1.0) return maxNanos.toDouble()
        val rank = max(1.0, ceil(p * count))
        var seen = 0L
        for (i in buckets.indices) {
            val inBucket = buckets[i]
            if (inBucket == 0L) continue
            if (seen + inBucket >= rank) {
                val low = if (i == 0) 0L else bucketBoundsNanos[i - 1]
                val high = if (i < bucketBoundsNanos.size) bucketBoundsNanos[i] else maxNanos
                val fraction = (rank - seen) / inBucket.toDouble()
                return low + fraction * (high - low)
            }
            seen += inBucket
        }
        return maxNanos.toDouble()
    }

    /** Fraction of samples strictly below [nanos], interpolated by bucket. */
    public fun fractionBelow(nanos: Long): Double {
        if (count == 0L) return 0.0
        var below = 0L
        for (i in bucketBoundsNanos.indices) {
            if (bucketBoundsNanos[i] <= nanos) {
                below += buckets[i]
            } else {
                val low = if (i == 0) 0L else bucketBoundsNanos[i - 1]
                val width = (bucketBoundsNanos[i] - low).toDouble()
                if (width > 0.0 && nanos > low) {
                    below += (buckets[i] * ((nanos - low) / width)).toLong()
                }
                break
            }
        }
        return below.toDouble() / count
    }

    public fun merge(other: Histogram) {
        require(other.bucketBoundsNanos.contentEquals(bucketBoundsNanos)) {
            "cannot merge histograms with different buckets"
        }
        for (i in buckets.indices) buckets[i] += other.buckets[i]
        count += other.count
        sumNanos += other.sumNanos
        if (other.count > 0L) {
            minNanos = min(minNanos, other.minNanos)
            maxNanos = max(maxNanos, other.maxNanos)
        }
    }

    public fun reset() {
        buckets.fill(0L)
        count = 0L
        sumNanos = 0L
        minNanos = Long.MAX_VALUE
        maxNanos = 0L
    }

    /** ASCII bar chart, one line per non-empty bucket, widest bar = [width]. */
    public fun render(width: Int = 32): String {
        require(width > 0) { "width must be positive" }
        if (count == 0L) return "(no samples)"
        val peak = buckets.max()
        val lines = mutableListOf<String>()
        for (i in buckets.indices) {
            if (buckets[i] == 0L) continue
            val label =
                if (i < bucketBoundsNanos.size) {
                    "<${formatNanos(bucketBoundsNanos[i])}"
                } else {
                    ">=${formatNanos(bucketBoundsNanos.last())}"
                }
            val bar = "#".repeat(max(1, (buckets[i].toDouble() / peak * width).toInt()))
            lines.add("${label.padStart(10)} | $bar ${buckets[i]}")
        }
        return lines.joinToString("\n")
    }

    public companion object {
        /** 10us .. 33ms: covers a 60 Hz frame budget with headroom. */
        public val DEFAULT_BOUNDS: LongArray =
            longArrayOf(
                10_000L,
                25_000L,
                50_000L,
                100_000L,
                250_000L,
                500_000L,
                1_000_000L,
                2_000_000L,
                4_000_000L,
                8_000_000L,
                16_600_000L,
                33_300_000L,
            )

        public fun formatNanos(nanos: Long): String =
            when {
                nanos < 1_000L -> "${nanos}ns"
                nanos < 1_000_000L -> "${nanos / 1_000L}us"
                else -> {
                    val millis = nanos / 1_000_000.0
                    String.format(java.util.Locale.ROOT, "%.2fms", millis)
                }
            }
    }
}

/** Per-system totals for one finished frame. */
public data class SystemFrameSample(
    public val system: String,
    public val nanos: Long,
    public val calls: Int,
    public val counters: Map<String, Long>,
    public val gauges: Map<String, Long>,
) {
    public val millis: Double get() = nanos / 1_000_000.0
}

/** Immutable snapshot of one finished frame, the unit budgets check. */
public data class FrameSnapshot(
    public val frameIndex: Long,
    public val totalNanos: Long,
    public val systems: List<SystemFrameSample>,
) {
    public val totalMillis: Double get() = totalNanos / 1_000_000.0

    public fun system(name: String): SystemFrameSample? = systems.firstOrNull { it.system == name }

    public fun counter(
        system: String,
        counter: String,
    ): Long = system(system)?.counters?.get(counter) ?: 0L

    public fun gauge(
        system: String,
        gauge: String,
    ): Long = system(system)?.gauges?.get(gauge) ?: 0L
}

/** Aggregated statistics for one system across all recorded frames. */
public data class SystemStats(
    public val system: String,
    public val frames: Int,
    public val totalNanos: Long,
    public val meanNanos: Double,
    public val p50Nanos: Double,
    public val p95Nanos: Double,
    public val p99Nanos: Double,
    public val maxNanos: Long,
    public val totalCalls: Long,
    public val counterTotals: Map<String, Long>,
    public val counterMaxPerFrame: Map<String, Long>,
) {
    public fun toLine(): String =
        "$system frames=$frames mean=${Histogram.formatNanos(meanNanos.toLong())} " +
            "p50=${Histogram.formatNanos(p50Nanos.toLong())} " +
            "p95=${Histogram.formatNanos(p95Nanos.toLong())} " +
            "p99=${Histogram.formatNanos(p99Nanos.toLong())} " +
            "max=${Histogram.formatNanos(maxNanos)} calls=$totalCalls"
}

/**
 * The profiler. Not thread-safe by design: a deterministic simulation is
 * single-threaded, and lock-free marks keep the overhead predictable.
 * Per-system frame samples are kept in a bounded ring ([historyCapacity]
 * frames) so long sessions do not grow without limit; histograms and totals
 * cover the whole session regardless of ring size.
 */
public class Profiler(
    public val clock: NanoClock = SystemNanoClock,
    public val historyCapacity: Int = 600,
) {
    init {
        require(historyCapacity > 0) { "historyCapacity must be positive" }
    }

    private class SystemAccum {
        var nanos: Long = 0L
        var calls: Int = 0
        val counters: MutableMap<String, Long> = mutableMapOf()
        val gauges: MutableMap<String, Long> = mutableMapOf()
        val histogram: Histogram = Histogram()
        var totalNanos: Long = 0L
        var totalCalls: Long = 0L
        var framesSeen: Int = 0
        val counterTotals: MutableMap<String, Long> = mutableMapOf()
        val counterMaxPerFrame: MutableMap<String, Long> = mutableMapOf()
    }

    private class OpenMark(
        val system: String,
        val startNanos: Long,
    )

    private val systems: MutableMap<String, SystemAccum> = mutableMapOf()
    private val openMarks: ArrayDeque<OpenMark> = ArrayDeque()
    private val history: ArrayDeque<FrameSnapshot> = ArrayDeque()
    private val frameHistogram: Histogram = Histogram()

    public var frameIndex: Long = -1L
        private set

    public var framesCompleted: Long = 0L
        private set

    private var frameStartNanos: Long = 0L
    private var inFrame: Boolean = false

    public val isInFrame: Boolean get() = inFrame

    public fun beginFrame(frameIndex: Long) {
        check(!inFrame) { "beginFrame called inside frame ${this.frameIndex}" }
        require(frameIndex >= 0L) { "frameIndex must be >= 0, got $frameIndex" }
        this.frameIndex = frameIndex
        frameStartNanos = clock.nowNanos()
        inFrame = true
        for (accum in systems.values) {
            accum.nanos = 0L
            accum.calls = 0
            accum.counters.clear()
            // Gauges persist across frames until overwritten (entity counts).
        }
    }

    /** Opens a mark for [system]; marks nest and must close in LIFO order. */
    public fun begin(system: String) {
        check(inFrame) { "profiler mark '$system' outside a frame" }
        require(system.isNotBlank()) { "system name must not be blank" }
        accumFor(system)
        openMarks.addLast(OpenMark(system, clock.nowNanos()))
    }

    /** Closes the innermost mark, which must belong to [system]. */
    public fun end(system: String): Long {
        val mark = openMarks.lastOrNull() ?: error("profiler end('$system') with no open mark")
        check(mark.system == system) {
            "profiler marks must nest: closing '$system' but innermost is '${mark.system}'"
        }
        openMarks.removeLast()
        val elapsed = clock.nowNanos() - mark.startNanos
        val accum = accumFor(system)
        accum.nanos += elapsed
        accum.calls++
        return elapsed
    }

    /** Times [block] as one call of [system], exception-safe. */
    public inline fun <T> measure(
        system: String,
        block: () -> T,
    ): T {
        begin(system)
        try {
            return block()
        } finally {
            end(system)
        }
    }

    /**
     * Charges a deterministic simulated cost to [system] without running
     * code: advances a [ManualClock] by [nanos] inside a mark. This is how a
     * headless simulation models GPU/audio/script time it does not execute.
     */
    public fun charge(
        system: String,
        nanos: Long,
    ) {
        require(nanos >= 0L) { "charge must be >= 0, got $nanos" }
        val manual =
            clock as? ManualClock
                ?: error("charge() needs a ManualClock; real time cannot be charged")
        begin(system)
        manual.advance(nanos)
        end(system)
    }

    /** Adds [delta] to a per-frame counter of [system] (entities, draw calls...). */
    public fun count(
        system: String,
        counter: String,
        delta: Long = 1L,
    ) {
        check(inFrame) { "profiler counter outside a frame" }
        val accum = accumFor(system)
        accum.counters[counter] = (accum.counters[counter] ?: 0L) + delta
    }

    /** Sets a persistent gauge of [system] (alive entities, voices, bytes). */
    public fun gauge(
        system: String,
        gauge: String,
        value: Long,
    ) {
        val accum = accumFor(system)
        accum.gauges[gauge] = value
    }

    public fun endFrame(): FrameSnapshot {
        check(inFrame) { "endFrame without beginFrame" }
        check(openMarks.isEmpty()) {
            "frame $frameIndex ended with open marks: ${openMarks.map { it.system }}"
        }
        val total = clock.nowNanos() - frameStartNanos
        val samples =
            systems.entries
                .filter { it.value.calls > 0 || it.value.counters.isNotEmpty() || it.value.gauges.isNotEmpty() }
                .sortedBy { it.key }
                .map { (name, accum) ->
                    SystemFrameSample(
                        system = name,
                        nanos = accum.nanos,
                        calls = accum.calls,
                        counters = accum.counters.toMap(),
                        gauges = accum.gauges.toMap(),
                    )
                }
        for ((name, accum) in systems) {
            val sample = samples.firstOrNull { it.system == name } ?: continue
            accum.histogram.record(sample.nanos)
            accum.totalNanos += sample.nanos
            accum.totalCalls += sample.calls
            accum.framesSeen++
            for ((counter, value) in sample.counters) {
                accum.counterTotals[counter] = (accum.counterTotals[counter] ?: 0L) + value
                val previousMax = accum.counterMaxPerFrame[counter] ?: Long.MIN_VALUE
                if (value > previousMax) accum.counterMaxPerFrame[counter] = value
            }
        }
        frameHistogram.record(total)
        val snapshot = FrameSnapshot(frameIndex, total, samples)
        history.addLast(snapshot)
        while (history.size > historyCapacity) history.removeFirst()
        framesCompleted++
        inFrame = false
        return snapshot
    }

    /** Recent finished frames, oldest first, bounded by [historyCapacity]. */
    public fun recentFrames(): List<FrameSnapshot> = history.toList()

    public fun lastFrame(): FrameSnapshot? = history.lastOrNull()

    /** The [limit] slowest recorded frames, slowest first. */
    public fun worstFrames(limit: Int = 5): List<FrameSnapshot> {
        require(limit > 0) { "limit must be positive" }
        return history.sortedByDescending { it.totalNanos }.take(limit)
    }

    public fun systemNames(): List<String> = systems.keys.sorted()

    public fun stats(system: String): SystemStats? {
        val accum = systems[system] ?: return null
        if (accum.framesSeen == 0) return null
        return SystemStats(
            system = system,
            frames = accum.framesSeen,
            totalNanos = accum.totalNanos,
            meanNanos = accum.histogram.meanNanos(),
            p50Nanos = accum.histogram.percentile(0.50),
            p95Nanos = accum.histogram.percentile(0.95),
            p99Nanos = accum.histogram.percentile(0.99),
            maxNanos = accum.histogram.maxNanos,
            totalCalls = accum.totalCalls,
            counterTotals = accum.counterTotals.toMap(),
            counterMaxPerFrame = accum.counterMaxPerFrame.toMap(),
        )
    }

    public fun allStats(): List<SystemStats> = systemNames().mapNotNull { stats(it) }

    public fun histogram(system: String): Histogram? = systems[system]?.histogram

    public fun frameHistogram(): Histogram = frameHistogram

    /** Whole-session report: frame line plus one line per system, slowest mean first. */
    public fun report(): String {
        val lines = mutableListOf<String>()
        lines.add(
            "frames=$framesCompleted frameMean=${Histogram.formatNanos(frameHistogram.meanNanos().toLong())} " +
                "frameP95=${Histogram.formatNanos(frameHistogram.percentile(0.95).toLong())} " +
                "frameMax=${Histogram.formatNanos(frameHistogram.maxNanos)}",
        )
        for (stats in allStats().sortedByDescending { it.meanNanos }) {
            lines.add("  " + stats.toLine())
            for ((counter, total) in stats.counterTotals.toSortedMap()) {
                val maxPerFrame = stats.counterMaxPerFrame[counter] ?: 0L
                lines.add("    $counter total=$total maxPerFrame=$maxPerFrame")
            }
        }
        return lines.joinToString("\n")
    }

    /** CSV of per-system stats for spreadsheets and CI artifacts. */
    public fun reportCsv(): String {
        val lines = mutableListOf("system,frames,mean_ns,p50_ns,p95_ns,p99_ns,max_ns,calls")
        for (stats in allStats()) {
            lines.add(
                "${stats.system},${stats.frames},${stats.meanNanos.toLong()}," +
                    "${stats.p50Nanos.toLong()},${stats.p95Nanos.toLong()}," +
                    "${stats.p99Nanos.toLong()},${stats.maxNanos},${stats.totalCalls}",
            )
        }
        return lines.joinToString("\n") + "\n"
    }

    public fun reset() {
        systems.clear()
        openMarks.clear()
        history.clear()
        frameHistogram.reset()
        frameIndex = -1L
        framesCompleted = 0L
        inFrame = false
    }

    private fun accumFor(system: String): SystemAccum = systems.getOrPut(system) { SystemAccum() }
}

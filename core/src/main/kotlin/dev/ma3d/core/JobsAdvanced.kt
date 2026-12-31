package dev.ma3d.core

// Advanced job scheduling beyond JobGraph/WorkStealingJobExecutor: a
// cooperative time-sliced scheduler for main-thread work (loading, streaming,
// editor tasks) that must never blow the frame budget, deterministic parallel
// algorithms with fixed merge order, and token-bucket rate limiting.

/** Handle to a job submitted to [CooperativeScheduler]. */
public class CooperativeJob internal constructor(
    public val id: Long,
    public val name: String,
    public val priority: Int,
) {
    public var isCompleted: Boolean = false
        internal set

    public var isCancelled: Boolean = false
        internal set

    public var failure: Throwable? = null
        internal set

    public val isFinished: Boolean get() = isCompleted || isCancelled || failure != null
}

/**
 * Cooperative scheduler: jobs are resumable step functions returning true
 * when done. [runSlice] executes steps in priority order (higher first,
 * FIFO within a priority) until the injected clock says the slice budget is
 * spent. Because both the clock and step order are explicit, scheduling is
 * fully deterministic in tests and replays.
 *
 * A step that throws fails its job (recorded in [CooperativeJob.failure])
 * without taking down the scheduler; dependents of a failed/cancelled job
 * are cancelled transitively.
 */
public class CooperativeScheduler(
    private val clock: () -> Long = System::nanoTime,
) {
    private class Entry(
        val job: CooperativeJob,
        val step: () -> Boolean,
        val dependencies: List<Long>,
        val sequence: Long,
    ) {
        var stepsRun: Long = 0L
    }

    private val entries: LinkedHashMap<Long, Entry> = LinkedHashMap()
    private var nextId: Long = 1L
    private var nextSequence: Long = 0L

    public var totalStepsRun: Long = 0L
        private set

    public var completedCount: Long = 0L
        private set

    public val pendingCount: Int get() = entries.values.count { !it.job.isFinished }

    /**
     * Submits a job. [step] returns true when the job is complete; it may be
     * called many times across slices. [dependencies] are job ids that must
     * complete first.
     */
    public fun submit(
        name: String,
        priority: Int = 0,
        dependencies: List<Long> = emptyList(),
        step: () -> Boolean,
    ): CooperativeJob {
        for (dependency in dependencies) {
            require(dependency in entries) { "unknown dependency job id $dependency" }
        }
        val job = CooperativeJob(nextId++, name, priority)
        entries[job.id] = Entry(job, step, dependencies.toList(), nextSequence++)
        return job
    }

    /** Convenience: a job that runs [work] once and completes. */
    public fun submitOnce(
        name: String,
        priority: Int = 0,
        dependencies: List<Long> = emptyList(),
        work: () -> Unit,
    ): CooperativeJob =
        submit(name, priority, dependencies) {
            work()
            true
        }

    public fun cancel(jobId: Long): Boolean {
        val entry = entries[jobId] ?: return false
        if (entry.job.isFinished) return false
        entry.job.isCancelled = true
        propagateCancellation()
        return true
    }

    public fun job(jobId: Long): CooperativeJob? = entries[jobId]?.job

    public fun stepsRun(jobId: Long): Long = entries[jobId]?.stepsRun ?: 0L

    /**
     * Runs ready jobs until [budgetNanos] elapses on the injected clock or
     * no ready work remains. At least one step always runs when ready work
     * exists (progress guarantee), even with a zero budget. Returns the
     * number of steps executed.
     */
    public fun runSlice(budgetNanos: Long): Int {
        require(budgetNanos >= 0L) { "budgetNanos must be >= 0" }
        val deadline = clock() + budgetNanos
        var steps = 0
        while (true) {
            val next = nextReady() ?: break
            if (steps > 0 && clock() >= deadline) break
            runStep(next)
            steps++
        }
        return steps
    }

    /** Runs until every job is finished; returns total steps executed. */
    public fun runUntilIdle(maxSteps: Long = Long.MAX_VALUE): Long {
        var steps = 0L
        while (steps < maxSteps) {
            val next = nextReady() ?: break
            runStep(next)
            steps++
        }
        return steps
    }

    public fun isIdle(): Boolean = pendingCount == 0

    /** Drops finished jobs from the registry (ids stay unique). */
    public fun pruneFinished() {
        val finished = entries.values.filter { it.job.isFinished }.map { it.job.id }
        for (id in finished) entries.remove(id)
    }

    private fun nextReady(): Entry? =
        entries.values
            .filter { entry ->
                !entry.job.isFinished &&
                    entry.dependencies.all { entries[it]?.job?.isCompleted == true }
            }.minWithOrNull(
                compareByDescending<Entry> { it.job.priority }.thenBy { it.sequence },
            )

    private fun runStep(entry: Entry) {
        entry.stepsRun++
        totalStepsRun++
        try {
            if (entry.step()) {
                entry.job.isCompleted = true
                completedCount++
            }
        } catch (failure: Throwable) {
            entry.job.failure = failure
            propagateCancellation()
        }
    }

    private fun propagateCancellation() {
        var changed = true
        while (changed) {
            changed = false
            for (entry in entries.values) {
                if (entry.job.isFinished) continue
                val blocked =
                    entry.dependencies.any { dependencyId ->
                        val dependency = entries[dependencyId]?.job
                        dependency == null || dependency.isCancelled || dependency.failure != null
                    }
                if (blocked) {
                    entry.job.isCancelled = true
                    changed = true
                }
            }
        }
    }
}

/**
 * Deterministic parallel algorithms built on [Jobs.parallelMap]: chunking is
 * a pure function of (size, parallelism) and partial results merge in chunk
 * order, so floating-point reductions are bit-identical run to run for a
 * fixed parallelism (document the parallelism when recording replays).
 */
public object ParallelAlgorithms {
    /** Splits [size] into at most [parallelism] contiguous [start, end) chunks. */
    public fun chunks(
        size: Int,
        parallelism: Int,
    ): List<IntRange> {
        require(size >= 0) { "size must be >= 0" }
        require(parallelism >= 1) { "parallelism must be >= 1" }
        if (size == 0) return emptyList()
        val chunkCount = minOf(parallelism, size)
        val base = size / chunkCount
        val remainder = size % chunkCount
        val out = ArrayList<IntRange>(chunkCount)
        var start = 0
        for (i in 0 until chunkCount) {
            val length = base + if (i < remainder) 1 else 0
            out.add(start until start + length)
            start += length
        }
        return out
    }

    /** Parallel sum of doubles with chunk-ordered merge. */
    public fun sum(
        values: DoubleArray,
        parallelism: Int,
    ): Double {
        val partials =
            Jobs.parallelMap(chunks(values.size, parallelism), parallelism) { range ->
                var acc = 0.0
                for (i in range) acc += values[i]
                acc
            }
        var total = 0.0
        for (partial in partials) total += partial
        return total
    }

    public fun sum(
        values: LongArray,
        parallelism: Int,
    ): Long {
        val partials =
            Jobs.parallelMap(chunks(values.size, parallelism), parallelism) { range ->
                var acc = 0L
                for (i in range) acc += values[i]
                acc
            }
        var total = 0L
        for (partial in partials) total += partial
        return total
    }

    /** Parallel map over an index range into a preallocated DoubleArray. */
    public fun mapIndexed(
        size: Int,
        parallelism: Int,
        transform: (Int) -> Double,
    ): DoubleArray {
        val out = DoubleArray(size)
        Jobs.parallelMap(chunks(size, parallelism), parallelism) { range ->
            for (i in range) out[i] = transform(i)
            range
        }
        return out
    }

    /**
     * Parallel filter preserving input order: each chunk filters locally,
     * chunk results concatenate in order.
     */
    public fun <T> filter(
        items: List<T>,
        parallelism: Int,
        predicate: (T) -> Boolean,
    ): List<T> {
        val perChunk =
            Jobs.parallelMap(chunks(items.size, parallelism), parallelism) { range ->
                val kept = ArrayList<T>()
                for (i in range) {
                    val item = items[i]
                    if (predicate(item)) kept.add(item)
                }
                kept
            }
        val out = ArrayList<T>()
        for (chunk in perChunk) out.addAll(chunk)
        return out
    }

    /** Index of the maximum element (first wins ties), or -1 when empty. */
    public fun argMax(
        values: DoubleArray,
        parallelism: Int,
    ): Int {
        if (values.isEmpty()) return -1
        val perChunk =
            Jobs.parallelMap(chunks(values.size, parallelism), parallelism) { range ->
                var best = range.first
                for (i in range) {
                    if (values[i] > values[best]) best = i
                }
                best
            }
        var best = perChunk[0]
        for (candidate in perChunk) {
            if (values[candidate] > values[best]) best = candidate
        }
        return best
    }

    /**
     * Inclusive prefix sum (scan) for longs, chunked: local scans plus
     * chunk offsets. Exact integer math, order-independent.
     */
    public fun prefixSum(
        values: LongArray,
        parallelism: Int,
    ): LongArray {
        val ranges = chunks(values.size, parallelism)
        val out = LongArray(values.size)
        val chunkTotals =
            Jobs.parallelMap(ranges, parallelism) { range ->
                var acc = 0L
                for (i in range) {
                    acc += values[i]
                    out[i] = acc
                }
                acc
            }
        var offset = 0L
        for ((index, range) in ranges.withIndex()) {
            if (offset != 0L) {
                for (i in range) out[i] += offset
            }
            offset += chunkTotals[index]
        }
        return out
    }

    /** Histogram of values into [bucketCount] buckets over [min, max). */
    public fun histogram(
        values: DoubleArray,
        min: Double,
        max: Double,
        bucketCount: Int,
        parallelism: Int,
    ): LongArray {
        require(min < max) { "min must be < max" }
        require(bucketCount > 0) { "bucketCount must be > 0" }
        val perChunk =
            Jobs.parallelMap(chunks(values.size, parallelism), parallelism) { range ->
                val local = LongArray(bucketCount)
                for (i in range) {
                    val value = values[i]
                    if (value >= min && value < max) {
                        val bucket = ((value - min) / (max - min) * bucketCount).toInt()
                        local[minOf(bucket, bucketCount - 1)]++
                    }
                }
                local
            }
        val out = LongArray(bucketCount)
        for (local in perChunk) {
            for (i in 0 until bucketCount) out[i] += local[i]
        }
        return out
    }
}

/**
 * Token-bucket rate limiter driven by explicit tick time: [capacity] burst,
 * refilling [refillPerTick] tokens per tick. Used to bound network sends,
 * log spam and spawn rates deterministically.
 */
public class TokenBucket(
    public val capacity: Double,
    public val refillPerTick: Double,
    startTick: Long = 0L,
) {
    init {
        require(capacity > 0.0) { "capacity must be > 0" }
        require(refillPerTick >= 0.0) { "refillPerTick must be >= 0" }
    }

    private var tokens: Double = capacity
    private var lastTick: Long = startTick

    public var totalGranted: Long = 0L
        private set

    public var totalDenied: Long = 0L
        private set

    /** Tokens available at [nowTick] (after refill), without consuming. */
    public fun available(nowTick: Long): Double {
        refill(nowTick)
        return tokens
    }

    /** Consumes [cost] tokens if available at [nowTick]. */
    public fun tryAcquire(
        nowTick: Long,
        cost: Double = 1.0,
    ): Boolean {
        require(cost > 0.0) { "cost must be > 0" }
        refill(nowTick)
        return if (tokens >= cost) {
            tokens -= cost
            totalGranted++
            true
        } else {
            totalDenied++
            false
        }
    }

    /** Ticks until [cost] tokens will be available (0 if already available). */
    public fun ticksUntilAvailable(
        nowTick: Long,
        cost: Double = 1.0,
    ): Long {
        refill(nowTick)
        if (tokens >= cost) return 0L
        if (refillPerTick <= 0.0) return Long.MAX_VALUE
        return kotlin.math.ceil((cost - tokens) / refillPerTick).toLong()
    }

    private fun refill(nowTick: Long) {
        if (nowTick <= lastTick) return
        tokens = minOf(capacity, tokens + (nowTick - lastTick) * refillPerTick)
        lastTick = nowTick
    }
}

/**
 * Debounce/throttle over tick time for input and editor events: [offer]
 * records intent, [poll] emits at most one value per quiet/window period.
 */
public class Debouncer<T>(
    public val quietTicks: Long,
) {
    init {
        require(quietTicks >= 0L) { "quietTicks must be >= 0" }
    }

    private var pending: T? = null
    private var hasPending: Boolean = false
    private var lastOfferTick: Long = 0L

    public fun offer(
        value: T,
        nowTick: Long,
    ) {
        pending = value
        hasPending = true
        lastOfferTick = nowTick
    }

    /** Returns the pending value once it has been quiet for [quietTicks]. */
    public fun poll(nowTick: Long): T? {
        if (!hasPending) return null
        if (nowTick - lastOfferTick < quietTicks) return null
        val value = pending
        pending = null
        hasPending = false
        return value
    }

    public fun hasPending(): Boolean = hasPending

    public fun clear() {
        pending = null
        hasPending = false
    }
}

/** Leading+trailing throttle: first value immediate, then one per window. */
public class Throttler<T>(
    public val windowTicks: Long,
) {
    init {
        require(windowTicks > 0L) { "windowTicks must be > 0" }
    }

    private var lastEmitTick: Long = Long.MIN_VALUE / 2
    private var pending: T? = null
    private var hasPending: Boolean = false

    /** Returns the value to emit now, or null when throttled (value is kept). */
    public fun offer(
        value: T,
        nowTick: Long,
    ): T? {
        if (nowTick - lastEmitTick >= windowTicks) {
            lastEmitTick = nowTick
            hasPending = false
            pending = null
            return value
        }
        pending = value
        hasPending = true
        return null
    }

    /** Emits the trailing pending value when the window expires. */
    public fun poll(nowTick: Long): T? {
        if (!hasPending) return null
        if (nowTick - lastEmitTick < windowTicks) return null
        val value = pending
        pending = null
        hasPending = false
        lastEmitTick = nowTick
        return value
    }
}

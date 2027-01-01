package dev.ma3d.core

// Deterministic job scheduling for simulation systems.
//
// Parallelism must never change simulation results: the same tick produces
// the same state on a 2-core laptop and a 16-core desktop, or replays and
// rollback desync. The scheduler here therefore separates *planning* (a pure
// function of the task graph and lane count: which lane runs what, in which
// wave) from *execution* (waves run through Jobs.parallelAll, results merge
// in task-id order). Costs are caller-estimated integers, never wall time, so
// the plan itself is reproducible and testable.

/** One unit of deterministic work. Lower [priority] runs earlier within a wave. */
public class DeterministicTask<R>(
    public val id: String,
    public val dependencies: Set<String> = emptySet(),
    public val priority: Int = 0,
    public val estimatedCost: Int = 1,
    public val work: () -> R,
) {
    init {
        require(id.isNotBlank()) { "task id must not be blank" }
        require(estimatedCost > 0) { "estimatedCost must be positive" }
        require(id !in dependencies) { "task $id cannot depend on itself" }
    }
}

/** Where one task landed in a [SchedulePlan]. */
public data class ScheduledTask(
    public val id: String,
    public val wave: Int,
    public val lane: Int,
    public val startCost: Long,
    public val estimatedCost: Int,
) {
    public val endCost: Long get() = startCost + estimatedCost
}

/**
 * Immutable execution plan: waves of tasks whose dependencies finished in
 * earlier waves, each task pinned to a lane by list scheduling (earliest
 * available lane, ties by lane index). [criticalPathCost] is the lower bound
 * any schedule must respect; [makespanCost] is what this plan achieves.
 */
public class SchedulePlan(
    public val tasks: List<ScheduledTask>,
    public val laneCount: Int,
) {
    private val byId: Map<String, ScheduledTask> = tasks.associateBy { it.id }

    public val waveCount: Int = (tasks.maxOfOrNull { it.wave } ?: -1) + 1

    public val makespanCost: Long = tasks.maxOfOrNull { it.endCost } ?: 0L

    public val totalCost: Long = tasks.sumOf { it.estimatedCost.toLong() }

    public fun task(id: String): ScheduledTask = byId[id] ?: throw IllegalArgumentException("unknown scheduled task: $id")

    public fun wave(index: Int): List<ScheduledTask> = tasks.filter { it.wave == index }.sortedWith(compareBy({ it.lane }, { it.id }))

    public fun waves(): List<List<ScheduledTask>> = (0 until waveCount).map { wave(it) }

    public fun laneLoads(): List<Long> {
        val loads = LongArray(laneCount)
        for (task in tasks) loads[task.lane] += task.estimatedCost.toLong()
        return loads.toList()
    }

    /** Makespan over the ideal totalCost/lanes; 1.0 is perfect balance. */
    public fun imbalance(): Double {
        if (totalCost == 0L || laneCount == 0) return 1.0
        val ideal = totalCost.toDouble() / laneCount.toDouble()
        return makespanCost.toDouble() / ideal
    }

    public fun describe(): String =
        "plan tasks=${tasks.size} waves=$waveCount lanes=$laneCount " +
            "makespan=$makespanCost total=$totalCost imbalance=" +
            String.format(java.util.Locale.ROOT, "%.2f", imbalance())
}

public class ScheduleException(
    message: String,
) : IllegalStateException(message)

/**
 * Builds and executes deterministic schedules. Planning validates the graph
 * (unknown dependencies, cycles) and is pure; execution runs wave by wave,
 * merging results in task-id order regardless of completion order.
 */
public class DeterministicJobScheduler(
    public val laneCount: Int,
) {
    init {
        require(laneCount >= 1) { "laneCount must be >= 1" }
    }

    public fun <R> plan(tasks: List<DeterministicTask<R>>): SchedulePlan {
        val byId = validate(tasks)
        val waveOf = mutableMapOf<String, Int>()
        val remaining = tasks.toMutableList()
        var wave = 0
        while (remaining.isNotEmpty()) {
            val ready =
                remaining.filter { task ->
                    task.dependencies.all { dependency -> dependency in waveOf }
                }
            if (ready.isEmpty()) {
                val stuck = remaining.map { it.id }.sorted()
                throw ScheduleException("dependency cycle among tasks: $stuck")
            }
            for (task in ready) waveOf[task.id] = wave
            remaining.removeAll(ready.toSet())
            wave++
        }
        val laneAvailableAt = LongArray(laneCount)
        val endCostOf = mutableMapOf<String, Long>()
        val scheduled = mutableListOf<ScheduledTask>()
        val ordered =
            tasks.sortedWith(
                compareBy<DeterministicTask<R>>({ waveOf.getValue(it.id) }, { it.priority }, { it.id }),
            )
        for (task in ordered) {
            val dependencyEnd = task.dependencies.maxOfOrNull { endCostOf.getValue(it) } ?: 0L
            var bestLane = 0
            var bestStart = Long.MAX_VALUE
            for (lane in 0 until laneCount) {
                val start = maxOf(laneAvailableAt[lane], dependencyEnd)
                // Earliest start wins; ties go to the least loaded lane so
                // dependency-bound chains do not pile onto lane 0.
                val better =
                    start < bestStart ||
                        (start == bestStart && laneAvailableAt[lane] < laneAvailableAt[bestLane])
                if (better) {
                    bestStart = start
                    bestLane = lane
                }
            }
            val entry =
                ScheduledTask(
                    id = task.id,
                    wave = waveOf.getValue(task.id),
                    lane = bestLane,
                    startCost = bestStart,
                    estimatedCost = task.estimatedCost,
                )
            scheduled.add(entry)
            laneAvailableAt[bestLane] = entry.endCost
            endCostOf[task.id] = entry.endCost
        }
        check(byId.size == scheduled.size) { "schedule lost tasks" }
        return SchedulePlan(scheduled, laneCount)
    }

    /** Longest dependency chain cost: no schedule can beat this bound. */
    public fun <R> criticalPathCost(tasks: List<DeterministicTask<R>>): Long {
        val byId = validate(tasks)
        val memo = mutableMapOf<String, Long>()

        fun longest(
            id: String,
            visiting: MutableSet<String>,
        ): Long {
            memo[id]?.let { return it }
            if (!visiting.add(id)) throw ScheduleException("dependency cycle at $id")
            val task = byId.getValue(id)
            val dependencyBest = task.dependencies.maxOfOrNull { longest(it, visiting) } ?: 0L
            visiting.remove(id)
            val result = dependencyBest + task.estimatedCost
            memo[id] = result
            return result
        }
        return tasks.maxOfOrNull { longest(it.id, mutableSetOf()) } ?: 0L
    }

    /**
     * Executes [tasks] wave by wave. Within a wave tasks may run in parallel
     * (up to [laneCount] threads); results are returned keyed by task id in
     * sorted order. The earliest failing task in id order throws.
     */
    public fun <R> execute(tasks: List<DeterministicTask<R>>): Map<String, R> {
        val plan = plan(tasks)
        val byId = tasks.associateBy { it.id }
        val results = sortedMapOf<String, R>()
        for (waveTasks in plan.waves()) {
            val orderedIds = waveTasks.map { it.id }.sorted()
            val waveResults =
                Jobs.parallelMap(orderedIds, laneCount) { id -> byId.getValue(id).work() }
            for ((id, result) in orderedIds.zip(waveResults)) {
                results[id] = result
            }
        }
        return results
    }

    private fun <R> validate(tasks: List<DeterministicTask<R>>): Map<String, DeterministicTask<R>> {
        val byId = mutableMapOf<String, DeterministicTask<R>>()
        for (task in tasks) {
            require(task.id !in byId) { "duplicate task id: ${task.id}" }
            byId[task.id] = task
        }
        for (task in tasks) {
            for (dependency in task.dependencies) {
                require(dependency in byId) {
                    "task ${task.id} depends on unknown task $dependency"
                }
            }
        }
        return byId
    }
}

/** How a range is split into deterministic chunks for parallel loops. */
public enum class PartitionStrategy {
    /** Equal chunks, one per lane: best when per-item cost is uniform. */
    STATIC,

    /** Many small chunks handed out in order: balances skewed costs, still deterministic merge. */
    GUIDED,

    /** Fixed chunk size regardless of lane count. */
    FIXED,
}

public data class IndexRange(
    public val start: Int,
    public val endExclusive: Int,
) {
    public val size: Int get() = endExclusive - start

    public fun isEmpty(): Boolean = size <= 0
}

/** Pure range partitioning: same inputs, same chunks, on every machine. */
public object WorkPartitioner {
    public fun partition(
        itemCount: Int,
        laneCount: Int,
        strategy: PartitionStrategy = PartitionStrategy.STATIC,
        fixedChunkSize: Int = 256,
    ): List<IndexRange> {
        require(itemCount >= 0) { "itemCount must not be negative" }
        require(laneCount >= 1) { "laneCount must be >= 1" }
        require(fixedChunkSize > 0) { "fixedChunkSize must be positive" }
        if (itemCount == 0) return emptyList()
        return when (strategy) {
            PartitionStrategy.STATIC -> staticChunks(itemCount, laneCount)
            PartitionStrategy.GUIDED -> guidedChunks(itemCount, laneCount)
            PartitionStrategy.FIXED -> fixedChunks(itemCount, fixedChunkSize)
        }
    }

    private fun staticChunks(
        itemCount: Int,
        laneCount: Int,
    ): List<IndexRange> {
        val chunks = minOf(laneCount, itemCount)
        val base = itemCount / chunks
        val remainder = itemCount % chunks
        val ranges = mutableListOf<IndexRange>()
        var start = 0
        for (chunk in 0 until chunks) {
            val size = base + if (chunk < remainder) 1 else 0
            ranges.add(IndexRange(start, start + size))
            start += size
        }
        return ranges
    }

    private fun guidedChunks(
        itemCount: Int,
        laneCount: Int,
    ): List<IndexRange> {
        val ranges = mutableListOf<IndexRange>()
        var start = 0
        while (start < itemCount) {
            val remaining = itemCount - start
            val size = maxOf(1, remaining / (laneCount * 2))
            val end = minOf(itemCount, start + size)
            ranges.add(IndexRange(start, end))
            start = end
        }
        return ranges
    }

    private fun fixedChunks(
        itemCount: Int,
        chunkSize: Int,
    ): List<IndexRange> {
        val ranges = mutableListOf<IndexRange>()
        var start = 0
        while (start < itemCount) {
            val end = minOf(itemCount, start + chunkSize)
            ranges.add(IndexRange(start, end))
            start = end
        }
        return ranges
    }
}

/**
 * Deterministic parallel algorithms over indexed data. Partial results are
 * combined in chunk order (and, for reductions, by a fixed pairwise tree), so
 * floating-point sums are bit-identical for any lane count when the chunking
 * is fixed — and chunking here depends only on item count and strategy, not
 * on the machine, when [PartitionStrategy.FIXED] is used.
 */
public object DeterministicParallel {
    public fun <T, R> map(
        items: List<T>,
        laneCount: Int,
        strategy: PartitionStrategy = PartitionStrategy.STATIC,
        transform: (Int, T) -> R,
    ): List<R> {
        val ranges = WorkPartitioner.partition(items.size, laneCount, strategy)
        if (ranges.size <= 1) {
            return items.mapIndexed { index, item -> transform(index, item) }
        }
        val chunkResults =
            Jobs.parallelMap(ranges, laneCount) { range ->
                (range.start until range.endExclusive).map { index -> transform(index, items[index]) }
            }
        return chunkResults.flatten()
    }

    public fun forEachIndex(
        itemCount: Int,
        laneCount: Int,
        strategy: PartitionStrategy = PartitionStrategy.STATIC,
        body: (Int) -> Unit,
    ) {
        val ranges = WorkPartitioner.partition(itemCount, laneCount, strategy)
        Jobs.parallelMap(ranges, laneCount) { range ->
            for (index in range.start until range.endExclusive) body(index)
        }
    }

    /**
     * Tree reduction: chunk partials combine pairwise in index order.
     * [combine] must be associative for the result to be meaningful, but the
     * association order is fixed either way, which is the determinism point.
     */
    public fun <T> reduce(
        items: List<T>,
        laneCount: Int,
        identity: T,
        chunkSize: Int = 256,
        combine: (T, T) -> T,
    ): T {
        if (items.isEmpty()) return identity
        val ranges = WorkPartitioner.partition(items.size, laneCount, PartitionStrategy.FIXED, chunkSize)
        var partials: List<T> =
            Jobs.parallelMap(ranges, laneCount) { range ->
                var accumulator = identity
                for (index in range.start until range.endExclusive) {
                    accumulator = combine(accumulator, items[index])
                }
                accumulator
            }
        while (partials.size > 1) {
            val next = mutableListOf<T>()
            var i = 0
            while (i < partials.size) {
                if (i + 1 < partials.size) {
                    next.add(combine(partials[i], partials[i + 1]))
                    i += 2
                } else {
                    next.add(partials[i])
                    i += 1
                }
            }
            partials = next
        }
        return partials.first()
    }

    /** Deterministic double sum: fixed chunking makes it lane-count independent. */
    public fun sumDoubles(
        values: DoubleArray,
        laneCount: Int,
        chunkSize: Int = 256,
    ): Double = reduce(values.toList(), laneCount, 0.0, chunkSize) { a, b -> a + b }

    /** Prefix sums computed chunk-wise with deterministic carry propagation. */
    public fun prefixSums(
        values: LongArray,
        laneCount: Int,
        chunkSize: Int = 256,
    ): LongArray {
        val ranges = WorkPartitioner.partition(values.size, laneCount, PartitionStrategy.FIXED, chunkSize)
        val chunkTotals =
            Jobs.parallelMap(ranges, laneCount) { range ->
                var total = 0L
                for (index in range.start until range.endExclusive) total += values[index]
                total
            }
        val carries = LongArray(ranges.size)
        var running = 0L
        for (i in ranges.indices) {
            carries[i] = running
            running += chunkTotals[i]
        }
        val out = LongArray(values.size)
        Jobs.parallelMap(ranges.indices.toList(), laneCount) { chunkIndex ->
            val range = ranges[chunkIndex]
            var accumulator = carries[chunkIndex]
            for (index in range.start until range.endExclusive) {
                accumulator += values[index]
                out[index] = accumulator
            }
        }
        return out
    }
}

/** Retry policy with deterministic backoff (tick counts, never wall time). */
public data class RetryPolicy(
    public val maxAttempts: Int = 3,
    public val initialBackoffTicks: Long = 1L,
    public val backoffMultiplier: Long = 2L,
    public val maxBackoffTicks: Long = 64L,
) {
    init {
        require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
        require(initialBackoffTicks >= 0L) { "initialBackoffTicks must not be negative" }
        require(backoffMultiplier >= 1L) { "backoffMultiplier must be >= 1" }
        require(maxBackoffTicks >= initialBackoffTicks) { "maxBackoffTicks below initial" }
    }

    /** Backoff before attempt [attempt] (1-based; attempt 1 runs immediately). */
    public fun backoffTicks(attempt: Int): Long {
        require(attempt >= 1) { "attempt must be >= 1" }
        if (attempt == 1) return 0L
        var backoff = initialBackoffTicks
        repeat(attempt - 2) {
            backoff = minOf(maxBackoffTicks, backoff * backoffMultiplier)
        }
        return minOf(maxBackoffTicks, backoff)
    }

    public fun totalBackoffTicks(): Long = (1..maxAttempts).sumOf { backoffTicks(it) }
}

public sealed interface RetryOutcome<R> {
    public data class Success<R>(
        public val value: R,
        public val attempts: Int,
    ) : RetryOutcome<R>

    public data class Failure<R>(
        public val error: Throwable,
        public val attempts: Int,
    ) : RetryOutcome<R>
}

/** Runs [work] with retries; the tick waiter is injected so tests never sleep. */
public fun <R> runWithRetry(
    policy: RetryPolicy,
    waitTicks: (Long) -> Unit = {},
    work: (attempt: Int) -> R,
): RetryOutcome<R> {
    var lastError: Throwable? = null
    for (attempt in 1..policy.maxAttempts) {
        val backoff = policy.backoffTicks(attempt)
        if (backoff > 0L) waitTicks(backoff)
        try {
            return RetryOutcome.Success(work(attempt), attempt)
        } catch (error: Throwable) {
            lastError = error
        }
    }
    return RetryOutcome.Failure(
        lastError ?: IllegalStateException("retry exhausted without an error"),
        policy.maxAttempts,
    )
}

/**
 * Frame job budget: admits tasks in priority order until the estimated cost
 * budget is spent; the rest defer to the next frame in the same order.
 * Admission is a pure function of the queue, so deferral is deterministic
 * and a starved low-priority task ages up instead of waiting forever.
 */
public class FrameJobBudget(
    public val budgetCostPerFrame: Int,
    public val agingFramesPerPriorityStep: Int = 10,
) {
    init {
        require(budgetCostPerFrame > 0) { "budgetCostPerFrame must be positive" }
        require(agingFramesPerPriorityStep > 0) { "agingFramesPerPriorityStep must be positive" }
    }

    public data class QueuedJob(
        public val id: String,
        public val priority: Int,
        public val estimatedCost: Int,
        public val enqueuedFrame: Long,
    )

    public data class Admission(
        public val admitted: List<QueuedJob>,
        public val deferred: List<QueuedJob>,
        public val spentCost: Int,
    )

    private val queue: MutableList<QueuedJob> = mutableListOf()

    public val pendingCount: Int get() = queue.size

    public fun enqueue(
        id: String,
        priority: Int,
        estimatedCost: Int,
        frame: Long,
    ) {
        require(id.isNotBlank()) { "job id must not be blank" }
        require(estimatedCost > 0) { "estimatedCost must be positive" }
        require(queue.none { it.id == id }) { "duplicate queued job: $id" }
        queue.add(QueuedJob(id, priority, estimatedCost, frame))
    }

    public fun cancel(id: String): Boolean = queue.removeAll { it.id == id }

    /** Effective priority after aging: long-waiting jobs rise deterministically. */
    public fun effectivePriority(
        job: QueuedJob,
        frame: Long,
    ): Long {
        val waited = (frame - job.enqueuedFrame).coerceAtLeast(0L)
        return job.priority.toLong() - waited / agingFramesPerPriorityStep
    }

    /**
     * Admits jobs for [frame]. A single job larger than the whole budget is
     * still admitted alone, so oversized work makes progress instead of
     * deadlocking the queue.
     */
    public fun admitFrame(frame: Long): Admission {
        val ordered =
            queue.sortedWith(
                compareBy<QueuedJob>({ effectivePriority(it, frame) }, { it.enqueuedFrame }, { it.id }),
            )
        val admitted = mutableListOf<QueuedJob>()
        val deferred = mutableListOf<QueuedJob>()
        var spent = 0
        for (job in ordered) {
            val fits = spent + job.estimatedCost <= budgetCostPerFrame
            if (fits || admitted.isEmpty()) {
                admitted.add(job)
                spent += job.estimatedCost
            } else {
                deferred.add(job)
            }
        }
        queue.removeAll(admitted.toSet())
        return Admission(admitted, deferred, spent)
    }

    public fun pending(): List<QueuedJob> = queue.toList()

    public fun clear() {
        queue.clear()
    }
}

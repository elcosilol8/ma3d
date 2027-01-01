package dev.ma3d.ecs

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Deterministic parallel scheduling for ECS systems.
 *
 * Each system declares the component types it reads and writes plus explicit
 * ordering constraints. The planner builds a conflict graph — two systems
 * conflict when one's writes intersect the other's reads or writes — and
 * layers systems into batches that can run concurrently: a system enters the
 * earliest batch after all its dependencies and after every conflicting
 * earlier-registered system. Registration order is the tie-breaker, so the
 * plan is a pure function of the declarations and identical on every machine,
 * which is what makes parallel execution compatible with replays: systems in
 * one batch touch disjoint writes, so their interleaving cannot change the
 * resulting world state.
 */
public class ParallelSystemPlanner {
    /** Declaration of one system. [costHint] feeds load balancing and reporting only. */
    public data class SystemDecl(
        public val name: String,
        public val reads: Set<String> = emptySet(),
        public val writes: Set<String> = emptySet(),
        public val after: Set<String> = emptySet(),
        public val costHint: Double = 1.0,
    )

    /** A computed schedule: batches run in order, systems inside a batch may run in parallel. */
    public data class Plan(
        public val batches: List<List<String>>,
        public val batchCosts: List<Double>,
        public val criticalPathCost: Double,
        public val totalCost: Double,
        public val conflicts: List<Pair<String, String>>,
    ) {
        /** Theoretical speed-up if every batch ran with unbounded workers. */
        public val maxSpeedup: Double get() = if (criticalPathCost > 0.0) totalCost / criticalPathCost else 1.0

        /** Batch index of a system, or -1 when absent. */
        public fun batchOf(name: String): Int = batches.indexOfFirst { name in it }
    }

    public class PlanException(
        message: String,
    ) : Exception(message)

    private val declarations: LinkedHashMap<String, SystemDecl> = linkedMapOf()

    public val systemCount: Int get() = declarations.size

    public fun register(decl: SystemDecl): ParallelSystemPlanner {
        require(decl.name.isNotBlank()) { "system name must not be blank" }
        require(decl.costHint > 0.0) { "costHint must be positive" }
        if (decl.name in declarations) throw PlanException("duplicate system '${decl.name}'")
        declarations[decl.name] = decl
        return this
    }

    public fun register(
        name: String,
        reads: Set<String> = emptySet(),
        writes: Set<String> = emptySet(),
        after: Set<String> = emptySet(),
        costHint: Double = 1.0,
    ): ParallelSystemPlanner = register(SystemDecl(name, reads, writes, after, costHint))

    /** True when two declarations cannot run concurrently. */
    public fun conflicts(
        first: SystemDecl,
        second: SystemDecl,
    ): Boolean =
        first.writes.any { it in second.reads || it in second.writes } ||
            second.writes.any { it in first.reads }

    /**
     * Computes the schedule. Throws [PlanException] on unknown dependencies
     * or dependency cycles, naming the offending systems so the author can
     * fix the declaration instead of debugging a deadlock.
     */
    public fun plan(): Plan {
        val names = declarations.keys.toList()
        for (decl in declarations.values) {
            for (dependency in decl.after) {
                if (dependency !in declarations) {
                    throw PlanException("system '${decl.name}' depends on unknown system '$dependency'")
                }
                if (dependency == decl.name) throw PlanException("system '${decl.name}' depends on itself")
            }
        }
        val conflictPairs = ArrayList<Pair<String, String>>()
        for (i in names.indices) {
            for (j in i + 1 until names.size) {
                if (conflicts(declarations.getValue(names[i]), declarations.getValue(names[j]))) {
                    conflictPairs.add(names[i] to names[j])
                }
            }
        }
        // Predecessors: explicit dependencies plus every conflicting system
        // registered earlier (registration order is the deterministic order).
        val predecessors: Map<String, Set<String>> =
            names.associateWith { name ->
                val decl = declarations.getValue(name)
                val result = sortedSetOf<String>()
                result.addAll(decl.after)
                val myIndex = names.indexOf(name)
                for ((first, second) in conflictPairs) {
                    if (second == name && names.indexOf(first) < myIndex) result.add(first)
                }
                result
            }
        val batchIndex = HashMap<String, Int>()
        val visiting = HashSet<String>()

        fun assign(name: String): Int {
            batchIndex[name]?.let { return it }
            if (!visiting.add(name)) {
                throw PlanException("dependency cycle involving '$name' (path: ${visiting.sorted()})")
            }
            var batch = 0
            for (predecessor in predecessors.getValue(name)) {
                batch = maxOf(batch, assign(predecessor) + 1)
            }
            visiting.remove(name)
            batchIndex[name] = batch
            return batch
        }
        for (name in names) assign(name)
        val batchCount = (batchIndex.values.maxOrNull() ?: -1) + 1
        val batches =
            List(batchCount) { batch ->
                names.filter { batchIndex[it] == batch }
            }
        val batchCosts = batches.map { batch -> batch.maxOf { declarations.getValue(it).costHint } }
        val totalCost = declarations.values.sumOf { it.costHint }
        return Plan(
            batches = batches,
            batchCosts = batchCosts,
            criticalPathCost = batchCosts.sum(),
            totalCost = totalCost,
            conflicts = conflictPairs,
        )
    }

    /**
     * Explains, in one line per system, why it landed in its batch: the
     * dependency or conflict that forced the latest predecessor. Tooling
     * shows this when a developer wonders why two systems do not overlap.
     */
    public fun explain(plan: Plan): List<String> {
        val names = declarations.keys.toList()
        return names.map { name ->
            val decl = declarations.getValue(name)
            val batch = plan.batchOf(name)
            val blockers = ArrayList<String>()
            for (dependency in decl.after.sorted()) {
                if (plan.batchOf(dependency) == batch - 1) blockers.add("after '$dependency'")
            }
            for ((first, second) in plan.conflicts) {
                if (second == name && plan.batchOf(first) == batch - 1) {
                    val other = declarations.getValue(first)
                    val shared =
                        (decl.writes intersect (other.reads + other.writes)) +
                            (other.writes intersect decl.reads)
                    blockers.add("conflicts with '$first' on ${shared.sorted()}")
                }
            }
            if (batch == 0) {
                "'$name' -> batch 0 (no blockers)"
            } else {
                "'$name' -> batch $batch (${blockers.joinToString("; ").ifEmpty { "transitive constraint" }})"
            }
        }
    }
}

/** Outcome of one executed frame of systems. */
public data class SystemFrameReport(
    public val executedInOrder: List<String>,
    public val batchSizes: List<Int>,
    public val failures: List<Pair<String, String>>,
    public val wallTimeNanos: Long,
)

/**
 * Executes a [ParallelSystemPlanner.Plan] on a fixed worker pool. Systems in
 * a batch run concurrently; the executor joins the batch before starting the
 * next, so observable state after the frame equals sequential execution in
 * registration order provided declarations are honest. Failures are collected
 * and reported in registration order rather than whichever thread lost the
 * race, and remaining batches still run so one broken system does not freeze
 * the frame.
 */
public class ParallelSystemExecutor(
    private val workerCount: Int,
) : AutoCloseable {
    init {
        require(workerCount >= 1) { "workerCount must be positive" }
    }

    private val pool =
        Executors.newFixedThreadPool(workerCount) { runnable ->
            Thread(runnable, "ma3d-ecs-worker").apply { isDaemon = true }
        }

    /**
     * Runs [systems] according to [plan]. Every planned system must have a
     * body; extra bodies are rejected so typos surface immediately.
     */
    public fun execute(
        plan: ParallelSystemPlanner.Plan,
        systems: Map<String, () -> Unit>,
    ): SystemFrameReport {
        val planned = plan.batches.flatten()
        val missing = planned.filter { it !in systems }
        require(missing.isEmpty()) { "missing system bodies: $missing" }
        val extra = systems.keys.filter { it !in planned }
        require(extra.isEmpty()) { "system bodies not in plan: $extra" }
        val started = System.nanoTime()
        val failures = ArrayList<Pair<String, String>>()
        for (batch in plan.batches) {
            if (batch.size == 1 || workerCount == 1) {
                for (name in batch) {
                    try {
                        systems.getValue(name).invoke()
                    } catch (failure: Exception) {
                        failures.add(name to (failure.message ?: failure.javaClass.simpleName))
                    }
                }
            } else {
                val futures: List<Pair<String, Future<Unit>>> =
                    batch.map { name ->
                        name to pool.submit(Callable { systems.getValue(name).invoke() })
                    }
                for ((name, future) in futures) {
                    try {
                        future.get()
                    } catch (failure: Exception) {
                        val cause = failure.cause ?: failure
                        failures.add(name to (cause.message ?: cause.javaClass.simpleName))
                    }
                }
            }
        }
        return SystemFrameReport(
            executedInOrder = planned,
            batchSizes = plan.batches.map { it.size },
            failures = failures,
            wallTimeNanos = System.nanoTime() - started,
        )
    }

    override fun close() {
        pool.shutdown()
    }
}

/**
 * Work-stealing chunk scheduler for data-parallel ECS iteration: a range of
 * items is split into chunks, workers claim chunks from a shared counter, and
 * partial results merge in chunk order. Because merging is ordered and each
 * item is processed exactly once, the result is identical for any worker
 * count — the property deterministic jobs need. Stealing happens naturally:
 * a fast worker simply claims more chunks.
 */
public object DeterministicChunkScheduler {
    /** Splits [itemCount] into at most [chunkCount] contiguous, balanced ranges. */
    public fun chunkRanges(
        itemCount: Int,
        chunkCount: Int,
    ): List<IntRange> {
        require(itemCount >= 0) { "itemCount must not be negative" }
        require(chunkCount >= 1) { "chunkCount must be positive" }
        if (itemCount == 0) return emptyList()
        val chunks = minOf(chunkCount, itemCount)
        val base = itemCount / chunks
        val remainder = itemCount % chunks
        val ranges = ArrayList<IntRange>(chunks)
        var start = 0
        for (chunk in 0 until chunks) {
            val size = base + if (chunk < remainder) 1 else 0
            ranges.add(start until start + size)
            start += size
        }
        return ranges
    }

    /**
     * Maps [items] in parallel chunks and returns results in input order.
     * [workerCount] 1 runs inline; larger values use a short-lived pool.
     */
    public fun <T, R> mapOrdered(
        items: List<T>,
        workerCount: Int,
        chunkCount: Int = workerCount * 4,
        transform: (T) -> R,
    ): List<R> {
        require(workerCount >= 1) { "workerCount must be positive" }
        if (items.isEmpty()) return emptyList()
        val ranges = chunkRanges(items.size, chunkCount)
        val partials = arrayOfNulls<List<R>>(ranges.size)
        if (workerCount == 1 || ranges.size == 1) {
            for ((index, range) in ranges.withIndex()) {
                partials[index] = range.map { transform(items[it]) }
            }
        } else {
            val pool =
                Executors.newFixedThreadPool(workerCount) { runnable ->
                    Thread(runnable, "ma3d-chunk-worker").apply { isDaemon = true }
                }
            try {
                val nextChunk =
                    java.util.concurrent.atomic
                        .AtomicInteger(0)
                val futures =
                    (0 until workerCount).map {
                        pool.submit(
                            Callable {
                                while (true) {
                                    val chunk = nextChunk.getAndIncrement()
                                    if (chunk >= ranges.size) break
                                    partials[chunk] = ranges[chunk].map { index -> transform(items[index]) }
                                }
                            },
                        )
                    }
                for (future in futures) future.get()
            } finally {
                pool.shutdown()
            }
        }
        val out = ArrayList<R>(items.size)
        for (partial in partials) out.addAll(partial ?: error("chunk result missing"))
        return out
    }

    /**
     * Parallel reduction with ordered merge: each chunk folds its items with
     * [combine] starting from [identity], then chunk results fold left to
     * right. For associative-but-not-commutative operations (string building,
     * matrix products) the result matches the sequential fold exactly.
     */
    public fun <T, R> reduceOrdered(
        items: List<T>,
        identity: R,
        workerCount: Int,
        chunkCount: Int = workerCount * 4,
        map: (T) -> R,
        combine: (R, R) -> R,
    ): R {
        val chunkResults =
            mapOrdered(chunkRanges(items.size, chunkCount), workerCount, chunkCount) { range ->
                var accumulator = identity
                for (index in range) accumulator = combine(accumulator, map(items[index]))
                accumulator
            }
        var result = identity
        for (chunkResult in chunkResults) result = combine(result, chunkResult)
        return result
    }

    /**
     * Verifies that [transform] over [items] yields identical output for
     * several worker counts — the regression test deterministic jobs run in CI
     * to catch accidental shared-state races.
     */
    public fun <T, R> verifyWorkerCountInvariance(
        items: List<T>,
        workerCounts: List<Int> = listOf(1, 2, 4, 8),
        transform: (T) -> R,
    ): Boolean {
        if (workerCounts.isEmpty()) return true
        val reference = mapOrdered(items, workerCounts.first(), transform = transform)
        return workerCounts.drop(1).all { mapOrdered(items, it, transform = transform) == reference }
    }
}

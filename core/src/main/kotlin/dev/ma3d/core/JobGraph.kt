package dev.ma3d.core

/**
 * Job graph with dependencies and a deterministic work-stealing executor.
 *
 * A frame's work (animation, physics, culling, command recording) is a DAG:
 * nodes declare dependencies, the graph validates acyclicity and computes
 * levels/critical path, and the executor runs ready nodes on worker deques
 * with stealing. Scheduling order may vary with timing, but *results* never
 * do: node outputs are collected by id, failures are reported in id order,
 * and [runSequential] gives the reference execution every parallel run must
 * match. That is the property that lets the engine parallelize without
 * giving up replay determinism.
 */

public enum class JobStatus {
    PENDING,
    READY,
    RUNNING,
    SUCCEEDED,
    FAILED,
    SKIPPED,
}

public class JobGraphException(
    message: String,
    public val failures: Map<Int, Throwable> = emptyMap(),
) : Exception(message)

/** One unit of work. [costEstimate] is in abstract units for scheduling only. */
public class JobNode<T>(
    public val id: Int,
    public val name: String,
    public val dependencies: List<Int>,
    public val priority: Int,
    public val costEstimate: Long,
    public val work: (JobContext) -> T,
)

/** What a running job can observe: its id and cooperative cancellation. */
public class JobContext internal constructor(
    public val jobId: Int,
    public val jobName: String,
    private val cancelled: () -> Boolean,
) {
    public fun isCancelled(): Boolean = cancelled()

    public fun throwIfCancelled() {
        if (cancelled()) throw JobCancelledException(jobId)
    }
}

public class JobCancelledException(
    public val jobId: Int,
) : Exception("job $jobId cancelled")

/** Cooperative cancellation shared by a whole graph run. */
public class JobCancellation {
    @Volatile
    private var cancelledFlag: Boolean = false

    public fun cancel() {
        cancelledFlag = true
    }

    public fun isCancelled(): Boolean = cancelledFlag

    public fun reset() {
        cancelledFlag = false
    }
}

/**
 * Immutable validated DAG. Build with [Builder]; construction fails on
 * duplicate ids, unknown dependencies or cycles (with the cycle path).
 */
public class JobGraph<T> private constructor(
    public val nodes: List<JobNode<T>>,
) {
    private val byId: Map<Int, JobNode<T>> = nodes.associateBy { it.id }
    private val dependents: Map<Int, List<Int>>
    private val levels: Map<Int, Int>

    init {
        val mutableDependents = nodes.associate { it.id to mutableListOf<Int>() }
        for (node in nodes) {
            for (dependency in node.dependencies) {
                mutableDependents.getValue(dependency).add(node.id)
            }
        }
        dependents = mutableDependents.mapValues { it.value.sorted() }
        levels = computeLevels()
    }

    public val size: Int get() = nodes.size

    public fun node(id: Int): JobNode<T> = byId[id] ?: throw IllegalArgumentException("unknown job id $id")

    public fun dependentsOf(id: Int): List<Int> = dependents[id] ?: throw IllegalArgumentException("unknown job id $id")

    /** Longest dependency chain ending at [id]; roots are level 0. */
    public fun levelOf(id: Int): Int = levels[id] ?: throw IllegalArgumentException("unknown job id $id")

    public val levelCount: Int get() = if (levels.isEmpty()) 0 else levels.values.max() + 1

    /** Nodes grouped by level; each level can run fully in parallel. */
    public fun nodesByLevel(): List<List<JobNode<T>>> {
        val grouped = Array(levelCount) { mutableListOf<JobNode<T>>() }
        for (node in nodes) grouped[levels.getValue(node.id)].add(node)
        return grouped.map { level -> level.sortedWith(compareByDescending<JobNode<T>> { it.priority }.thenBy { it.id }) }
    }

    /**
     * Deterministic topological order: Kahn's algorithm, always taking the
     * highest-priority (then lowest-id) ready node. This is the order
     * [runSequential] executes and the tie-break the parallel executor uses
     * for its initial placement.
     */
    public fun topologicalOrder(): List<JobNode<T>> {
        val remainingDeps = nodes.associate { it.id to it.dependencies.size }.toMutableMap()
        val ready = nodes.filter { it.dependencies.isEmpty() }.toMutableList()
        val order = ArrayList<JobNode<T>>(nodes.size)
        while (ready.isNotEmpty()) {
            ready.sortWith(compareByDescending<JobNode<T>> { it.priority }.thenBy { it.id })
            val next = ready.removeAt(0)
            order.add(next)
            for (dependentId in dependents.getValue(next.id)) {
                val left = remainingDeps.getValue(dependentId) - 1
                remainingDeps[dependentId] = left
                if (left == 0) ready.add(byId.getValue(dependentId))
            }
        }
        check(order.size == nodes.size) { "job graph has a cycle" }
        return order
    }

    /** Total cost of the longest dependency chain: the parallel lower bound. */
    public fun criticalPathCost(): Long {
        val best = mutableMapOf<Int, Long>()
        for (node in topologicalOrder()) {
            val predecessor = node.dependencies.maxOfOrNull { best.getValue(it) } ?: 0L
            best[node.id] = predecessor + node.costEstimate
        }
        return best.values.maxOrNull() ?: 0L
    }

    /** One critical path (node ids, dependency order). */
    public fun criticalPath(): List<Int> {
        if (nodes.isEmpty()) return emptyList()
        val best = mutableMapOf<Int, Long>()
        val parent = mutableMapOf<Int, Int>()
        for (node in topologicalOrder()) {
            val predecessor = node.dependencies.maxByOrNull { best.getValue(it) }
            if (predecessor != null) parent[node.id] = predecessor
            best[node.id] = (predecessor?.let { best.getValue(it) } ?: 0L) + node.costEstimate
        }
        var current = best.maxByOrNull { it.value }!!.key
        val path = mutableListOf<Int>()
        while (true) {
            path.add(current)
            current = parent[current] ?: break
        }
        return path.reversed()
    }

    public fun totalCost(): Long = nodes.sumOf { it.costEstimate }

    /** All transitive dependencies of [id], sorted by id. */
    public fun ancestorsOf(id: Int): List<Int> {
        node(id)
        val seen = mutableSetOf<Int>()
        val stack = ArrayDeque<Int>()
        stack.addAll(node(id).dependencies)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            if (seen.add(current)) stack.addAll(node(current).dependencies)
        }
        return seen.sorted()
    }

    /** All transitive dependents of [id], sorted by id. */
    public fun descendantsOf(id: Int): List<Int> {
        node(id)
        val seen = mutableSetOf<Int>()
        val stack = ArrayDeque<Int>()
        stack.addAll(dependentsOf(id))
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            if (seen.add(current)) stack.addAll(dependentsOf(current))
        }
        return seen.sorted()
    }

    /**
     * List-scheduling simulation: greedy assignment of ready nodes to
     * [workers] identical workers by priority. Returns the estimated
     * makespan in cost units — used to size pools before running for real.
     */
    public fun estimateMakespan(workers: Int): Long {
        require(workers > 0) { "workers must be > 0" }
        if (nodes.isEmpty()) return 0L
        val remainingDeps = nodes.associate { it.id to it.dependencies.size }.toMutableMap()
        val readyAt = mutableMapOf<Int, Long>()
        val workerFreeAt = LongArray(workers)
        val ready = nodes.filter { it.dependencies.isEmpty() }.map { it.id }.toMutableList()
        var scheduled = 0
        var makespan = 0L
        while (scheduled < nodes.size) {
            check(ready.isNotEmpty()) { "job graph has a cycle" }
            ready.sortWith(
                compareByDescending<Int> { byId.getValue(it).priority }
                    .thenBy { readyAt[it] ?: 0L }
                    .thenBy { it },
            )
            val id = ready.removeAt(0)
            val node = byId.getValue(id)
            val worker = workerFreeAt.indices.minByOrNull { workerFreeAt[it] } ?: 0
            val start = maxOf(workerFreeAt[worker], readyAt[id] ?: 0L)
            val finish = start + node.costEstimate
            workerFreeAt[worker] = finish
            makespan = maxOf(makespan, finish)
            scheduled++
            for (dependentId in dependents.getValue(id)) {
                readyAt[dependentId] = maxOf(readyAt[dependentId] ?: 0L, finish)
                val left = remainingDeps.getValue(dependentId) - 1
                remainingDeps[dependentId] = left
                if (left == 0) ready.add(dependentId)
            }
        }
        return makespan
    }

    private fun computeLevels(): Map<Int, Int> {
        val result = mutableMapOf<Int, Int>()
        for (node in topologicalOrder()) {
            result[node.id] =
                if (node.dependencies.isEmpty()) {
                    0
                } else {
                    node.dependencies.maxOf { result.getValue(it) } + 1
                }
        }
        return result
    }

    public class Builder<T> {
        private val nodes: MutableList<JobNode<T>> = mutableListOf()
        private var nextAutoId: Int = 0

        public fun add(
            name: String,
            dependencies: List<Int> = emptyList(),
            priority: Int = 0,
            costEstimate: Long = 1L,
            work: (JobContext) -> T,
        ): Int {
            val id = nextAutoId++
            addWithId(id, name, dependencies, priority, costEstimate, work)
            return id
        }

        public fun addWithId(
            id: Int,
            name: String,
            dependencies: List<Int> = emptyList(),
            priority: Int = 0,
            costEstimate: Long = 1L,
            work: (JobContext) -> T,
        ): Builder<T> {
            require(name.isNotBlank()) { "job name must not be blank" }
            require(costEstimate >= 0) { "costEstimate must be >= 0" }
            require(id !in dependencies) { "job $id cannot depend on itself" }
            nodes.add(JobNode(id, name, dependencies.distinct(), priority, costEstimate, work))
            if (id >= nextAutoId) nextAutoId = id + 1
            return this
        }

        public fun build(): JobGraph<T> {
            val ids = nodes.map { it.id }
            require(ids.size == ids.toSet().size) { "duplicate job ids: ${ids.groupBy { it }.filterValues { it.size > 1 }.keys}" }
            val known = ids.toSet()
            for (node in nodes) {
                val unknown = node.dependencies.filter { it !in known }
                require(unknown.isEmpty()) { "job ${node.id} (${node.name}) depends on unknown jobs $unknown" }
            }
            findCycle()?.let { cycle ->
                throw JobGraphException("job graph cycle: ${cycle.joinToString(" -> ")}")
            }
            return JobGraph(nodes.toList())
        }

        private fun findCycle(): List<Int>? {
            val state = mutableMapOf<Int, Int>() // 0=unvisited 1=in stack 2=done
            val stack = mutableListOf<Int>()
            val byId = nodes.associateBy { it.id }

            fun visit(id: Int): List<Int>? {
                state[id] = 1
                stack.add(id)
                for (dependency in byId.getValue(id).dependencies) {
                    when (state[dependency] ?: 0) {
                        1 -> {
                            val start = stack.indexOf(dependency)
                            return stack.subList(start, stack.size).toList() + dependency
                        }
                        0 -> visit(dependency)?.let { return it }
                    }
                }
                stack.removeAt(stack.size - 1)
                state[id] = 2
                return null
            }
            for (node in nodes) {
                if ((state[node.id] ?: 0) == 0) {
                    visit(node.id)?.let { return it }
                }
            }
            return null
        }
    }

    public companion object {
        public fun <T> builder(): Builder<T> = Builder()
    }
}

/** Outcome of one graph run: results by id, statuses, and scheduling metrics. */
public class JobRunReport<T>(
    public val results: Map<Int, T>,
    public val statuses: Map<Int, JobStatus>,
    public val failures: Map<Int, Throwable>,
    public val executedByWorker: List<Int>,
    public val stealCount: Int,
    public val executionOrder: List<Int>,
) {
    public val succeeded: Boolean get() = failures.isEmpty()
    public val skippedIds: List<Int> get() = statuses.filterValues { it == JobStatus.SKIPPED }.keys.sorted()

    public fun result(id: Int): T = results[id] ?: throw IllegalStateException("job $id has no result (status ${statuses[id]})")

    /** Throws [JobGraphException] with failures in id order when any job failed. */
    public fun requireSuccess(): Map<Int, T> {
        if (failures.isNotEmpty()) {
            val first = failures.entries.minByOrNull { it.key }!!
            throw JobGraphException(
                "${failures.size} job(s) failed; first: job ${first.key}: ${first.value.message}",
                failures,
            )
        }
        return results
    }
}

/**
 * Executes a [JobGraph] on [workers] threads with per-worker deques.
 *
 * Placement is deterministic (initial ready nodes are dealt round-robin in
 * topological priority order; a completing worker enqueues newly-ready
 * dependents on its own deque; stealing scans victims in index order).
 * Timing still decides who runs what, so jobs must be pure with respect to
 * shared state — exactly the contract deterministic engine systems follow.
 * A failed job skips its transitive dependents; independent branches finish.
 */
public class WorkStealingJobExecutor(
    public val workers: Int,
) {
    init {
        require(workers > 0) { "workers must be > 0" }
    }

    public fun <T> run(
        graph: JobGraph<T>,
        cancellation: JobCancellation = JobCancellation(),
    ): JobRunReport<T> {
        if (workers == 1 || graph.size <= 1) {
            return runSequential(graph, cancellation)
        }
        val state = RunState(graph, cancellation)
        val threads =
            (0 until workers).map { workerIndex ->
                Thread({ state.workerLoop(workerIndex) }, "ma3d-job-$workerIndex").apply {
                    isDaemon = true
                    start()
                }
            }
        for (thread in threads) thread.join()
        return state.report()
    }

    /** Reference execution: topological order on the calling thread. */
    public fun <T> runSequential(
        graph: JobGraph<T>,
        cancellation: JobCancellation = JobCancellation(),
    ): JobRunReport<T> {
        val results = mutableMapOf<Int, T>()
        val statuses = graph.nodes.associate { it.id to JobStatus.PENDING }.toMutableMap()
        val failures = mutableMapOf<Int, Throwable>()
        val order = mutableListOf<Int>()
        for (node in graph.topologicalOrder()) {
            val blocked = node.dependencies.any { statuses[it] != JobStatus.SUCCEEDED }
            if (blocked || cancellation.isCancelled()) {
                statuses[node.id] = JobStatus.SKIPPED
                continue
            }
            order.add(node.id)
            try {
                results[node.id] = node.work(JobContext(node.id, node.name) { cancellation.isCancelled() })
                statuses[node.id] = JobStatus.SUCCEEDED
            } catch (failure: Throwable) {
                failures[node.id] = failure
                statuses[node.id] = JobStatus.FAILED
            }
        }
        return JobRunReport(
            results = results.toSortedMap(),
            statuses = statuses.toSortedMap(),
            failures = failures.toSortedMap(),
            executedByWorker = listOf(order.size),
            stealCount = 0,
            executionOrder = order,
        )
    }

    private inner class RunState<T>(
        private val graph: JobGraph<T>,
        private val cancellation: JobCancellation,
    ) {
        private val lock: Object = Object()
        private val deques: List<ArrayDeque<Int>> = List(workers) { ArrayDeque() }
        private val remainingDeps: MutableMap<Int, Int> =
            graph.nodes.associate { it.id to it.dependencies.size }.toMutableMap()
        private val statuses: MutableMap<Int, JobStatus> =
            graph.nodes.associate { it.id to JobStatus.PENDING }.toMutableMap()
        private val results: MutableMap<Int, T> = mutableMapOf()
        private val failures: MutableMap<Int, Throwable> = mutableMapOf()
        private val executedByWorker: IntArray = IntArray(workers)
        private val executionOrder: MutableList<Int> = mutableListOf()
        private var stealCount: Int = 0
        private var unfinished: Int = graph.size

        init {
            val roots = graph.topologicalOrder().filter { it.dependencies.isEmpty() }
            roots.forEachIndexed { index, node ->
                deques[index % workers].addLast(node.id)
                statuses[node.id] = JobStatus.READY
            }
        }

        fun workerLoop(workerIndex: Int) {
            while (true) {
                val jobId: Int
                synchronized(lock) {
                    var next = pollOwnOrSteal(workerIndex)
                    while (next == null && unfinished > 0) {
                        lock.wait(10L)
                        next = pollOwnOrSteal(workerIndex)
                    }
                    if (next == null) return
                    jobId = next
                    statuses[jobId] = JobStatus.RUNNING
                    executionOrder.add(jobId)
                    executedByWorker[workerIndex]++
                }
                val node = graph.node(jobId)
                var outcome: T? = null
                var failure: Throwable? = null
                if (cancellation.isCancelled()) {
                    failure = JobCancelledException(jobId)
                } else {
                    try {
                        outcome = node.work(JobContext(node.id, node.name) { cancellation.isCancelled() })
                    } catch (thrown: Throwable) {
                        failure = thrown
                    }
                }
                synchronized(lock) {
                    if (failure == null) {
                        @Suppress("UNCHECKED_CAST")
                        results[jobId] = outcome as T
                        statuses[jobId] = JobStatus.SUCCEEDED
                        unfinished--
                        for (dependentId in graph.dependentsOf(jobId)) {
                            if (statuses[dependentId] != JobStatus.PENDING) continue
                            val left = remainingDeps.getValue(dependentId) - 1
                            remainingDeps[dependentId] = left
                            if (left == 0) {
                                statuses[dependentId] = JobStatus.READY
                                deques[workerIndex].addLast(dependentId)
                            }
                        }
                    } else {
                        failures[jobId] = failure
                        statuses[jobId] = JobStatus.FAILED
                        unfinished--
                        skipDescendants(jobId)
                    }
                    lock.notifyAll()
                }
            }
        }

        private fun skipDescendants(failedId: Int) {
            val stack = ArrayDeque<Int>()
            stack.addAll(graph.dependentsOf(failedId))
            while (stack.isNotEmpty()) {
                val current = stack.removeLast()
                if (statuses[current] == JobStatus.PENDING) {
                    statuses[current] = JobStatus.SKIPPED
                    unfinished--
                    stack.addAll(graph.dependentsOf(current))
                }
            }
        }

        /** Own deque pops from the tail (LIFO, cache-friendly); stealing takes the head. */
        private fun pollOwnOrSteal(workerIndex: Int): Int? {
            val own = deques[workerIndex]
            if (own.isNotEmpty()) return own.removeLast()
            for (offset in 1 until workers) {
                val victim = deques[(workerIndex + offset) % workers]
                if (victim.isNotEmpty()) {
                    stealCount++
                    return victim.removeFirst()
                }
            }
            return null
        }

        fun report(): JobRunReport<T> =
            synchronized(lock) {
                JobRunReport(
                    results = results.toSortedMap(),
                    statuses = statuses.toSortedMap(),
                    failures = failures.toSortedMap(),
                    executedByWorker = executedByWorker.toList(),
                    stealCount = stealCount,
                    executionOrder = executionOrder.toList(),
                )
            }
    }
}

package dev.ma3d.content

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * Cook pipeline depth beyond planning: a deterministic parallel
 * executor with failure isolation, a verifying artifact store,
 * snapshot diffing with invalidation reasons, size budgets, and
 * scheduling analysis (critical path + list-scheduling estimate).
 *
 * Determinism contract: given the same graph, plan and cook
 * function, outputs and reports are identical regardless of
 * worker count. Parallelism only overlaps independent nodes
 * within a topological level; results are merged in sorted node
 * order, and a failed node skips exactly its transitive
 * dependents while independent branches keep cooking.
 */
public enum class CookNodeStatus { COOKED, SKIPPED_UNCHANGED, SKIPPED_CACHED, FAILED, SKIPPED_DEPENDENCY_FAILED }

public class CookNodeResult(
    public val nodeId: String,
    public val status: CookNodeStatus,
    public val combinedHash: Long,
    public val outputBytes: Int,
    public val attempts: Int,
    public val durationMillis: Long,
    public val error: String?,
)

public class CookPipelineReport(
    public val results: List<CookNodeResult>,
    public val outputs: Map<String, ByteArray>,
    public val manifest: CookManifest?,
    public val removedNodeIds: List<String>,
) {
    public val cookedCount: Int get() = results.count { it.status == CookNodeStatus.COOKED }
    public val failedCount: Int get() = results.count { it.status == CookNodeStatus.FAILED }
    public val skippedCount: Int get() = results.size - cookedCount - failedCount
    public val totalOutputBytes: Long get() = results.sumOf { it.outputBytes.toLong() }
    public val success: Boolean get() = failedCount == 0

    public fun result(nodeId: String): CookNodeResult? = results.firstOrNull { it.nodeId == nodeId }

    /** Stable JSON report for CI artifacts and cook dashboards. */
    public fun toJson(): String {
        val builder = StringBuilder()
        builder.append("{\"success\":").append(success)
        builder.append(",\"cooked\":").append(cookedCount)
        builder.append(",\"failed\":").append(failedCount)
        builder.append(",\"skipped\":").append(skippedCount)
        builder.append(",\"totalOutputBytes\":").append(totalOutputBytes)
        builder.append(",\"removed\":[")
        builder.append(removedNodeIds.joinToString(",") { "\"${escapeJson(it)}\"" })
        builder.append("],\"nodes\":[")
        builder.append(
            results.joinToString(",") { result ->
                val error = result.error?.let { "\"${escapeJson(it)}\"" } ?: "null"
                "{\"id\":\"${escapeJson(result.nodeId)}\",\"status\":\"${result.status}\"," +
                    "\"hash\":\"${ContentHash.hex(result.combinedHash)}\"," +
                    "\"outputBytes\":${result.outputBytes},\"attempts\":${result.attempts}," +
                    "\"durationMillis\":${result.durationMillis},\"error\":$error}"
            },
        )
        builder.append("]}")
        return builder.toString()
    }

    private fun escapeJson(text: String): String =
        buildString {
            for (char in text) {
                when (char) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (char.code < 0x20) append("\\u%04x".format(char.code)) else append(char)
                }
            }
        }
}

public class ParallelCookExecutor(
    public val graph: CookGraph,
    public val workers: Int = 4,
    public val maxAttempts: Int = 1,
) {
    init {
        require(workers >= 1) { "workers must be >= 1" }
        require(maxAttempts >= 1) { "maxAttempts must be >= 1" }
    }

    /**
     * Executes [plan]. Cook functions receive the node and the
     * outputs of its dependencies that were cooked in this run
     * (dependencies served from cache/unchanged are the caller's
     * responsibility to load, keyed by combined hash).
     */
    public fun execute(
        plan: CookPlan,
        toolVersion: String = "1",
        cook: (CookAssetNode, Map<String, ByteArray>) -> ByteArray,
    ): CookPipelineReport {
        val planById = plan.entries.associateBy { it.nodeId }
        val results = LinkedHashMap<String, CookNodeResult>()
        val outputs = LinkedHashMap<String, ByteArray>()
        val failedOrSkipped = HashSet<String>()
        val pool = Executors.newFixedThreadPool(workers)
        try {
            for (level in graph.parallelLevels()) {
                val runnable = mutableListOf<String>()
                for (id in level) {
                    val entry = planById[id] ?: continue
                    when (entry.action) {
                        CookAction.SKIP_UNCHANGED ->
                            results[id] = result(id, CookNodeStatus.SKIPPED_UNCHANGED, entry.combinedHash)
                        CookAction.SKIP_CACHED ->
                            results[id] = result(id, CookNodeStatus.SKIPPED_CACHED, entry.combinedHash)
                        CookAction.COOK -> {
                            val blockedBy =
                                graph.node(id).dependencies.filter { it in failedOrSkipped }
                            if (blockedBy.isNotEmpty()) {
                                results[id] =
                                    CookNodeResult(
                                        nodeId = id,
                                        status = CookNodeStatus.SKIPPED_DEPENDENCY_FAILED,
                                        combinedHash = entry.combinedHash,
                                        outputBytes = 0,
                                        attempts = 0,
                                        durationMillis = 0,
                                        error = "dependency failed: ${blockedBy.sorted().joinToString(",")}",
                                    )
                                failedOrSkipped += id
                            } else {
                                runnable += id
                            }
                        }
                    }
                }
                val dependencyOutputs = HashMap(outputs)
                val futures =
                    runnable.map { id ->
                        pool.submit(
                            Callable {
                                cookWithRetries(id, planById.getValue(id).combinedHash, dependencyOutputs, cook)
                            },
                        )
                    }
                // Merge in sorted node order for determinism.
                val levelResults = futures.map { it.get() }.sortedBy { it.first.nodeId }
                for ((nodeResult, output) in levelResults) {
                    results[nodeResult.nodeId] = nodeResult
                    if (output != null) {
                        outputs[nodeResult.nodeId] = output
                    } else {
                        failedOrSkipped += nodeResult.nodeId
                    }
                }
            }
        } finally {
            pool.shutdown()
        }
        val orderedResults = plan.entries.mapNotNull { results[it.nodeId] }
        val manifest =
            if (orderedResults.none { it.status == CookNodeStatus.FAILED }) {
                CookManifest(
                    hashes = plan.entries.associate { it.nodeId to it.combinedHash },
                    toolVersion = toolVersion,
                )
            } else {
                null
            }
        return CookPipelineReport(orderedResults, outputs, manifest, plan.removedNodeIds)
    }

    private fun result(
        id: String,
        status: CookNodeStatus,
        hash: Long,
    ): CookNodeResult = CookNodeResult(id, status, hash, 0, 0, 0, null)

    private fun cookWithRetries(
        id: String,
        hash: Long,
        dependencyOutputs: Map<String, ByteArray>,
        cook: (CookAssetNode, Map<String, ByteArray>) -> ByteArray,
    ): Pair<CookNodeResult, ByteArray?> {
        val node = graph.node(id)
        val started = System.nanoTime()
        var lastError: Exception? = null
        for (attempt in 1..maxAttempts) {
            try {
                val output = cook(node, dependencyOutputs)
                val duration = (System.nanoTime() - started) / 1_000_000
                return CookNodeResult(
                    nodeId = id,
                    status = CookNodeStatus.COOKED,
                    combinedHash = hash,
                    outputBytes = output.size,
                    attempts = attempt,
                    durationMillis = duration,
                    error = null,
                ) to output
            } catch (failure: Exception) {
                lastError = failure
            }
        }
        val duration = (System.nanoTime() - started) / 1_000_000
        return CookNodeResult(
            nodeId = id,
            status = CookNodeStatus.FAILED,
            combinedHash = hash,
            outputBytes = 0,
            attempts = maxAttempts,
            durationMillis = duration,
            error = lastError?.message ?: lastError?.javaClass?.simpleName ?: "unknown failure",
        ) to null
    }
}

/**
 * Content-addressed artifact store with integrity verification:
 * every read re-hashes the payload, so bit rot or a torn write
 * surfaces as a named corruption instead of a bad asset.
 */
public class CookArtifactStore {
    private val artifacts = LinkedHashMap<Long, ByteArray>()
    private val expectedHashes = HashMap<Long, Long>()

    public val size: Int get() = artifacts.size

    public fun put(
        combinedHash: Long,
        output: ByteArray,
    ) {
        artifacts[combinedHash] = output.copyOf()
        expectedHashes[combinedHash] = ContentHash.ofBytes(output)
    }

    public fun contains(combinedHash: Long): Boolean = artifacts.containsKey(combinedHash)

    public fun hashes(): Set<Long> = artifacts.keys.toSet()

    /** Returns the artifact, or null when absent. Throws on corruption. */
    public fun get(combinedHash: Long): ByteArray? {
        val data = artifacts[combinedHash] ?: return null
        val actual = ContentHash.ofBytes(data)
        val expected = expectedHashes[combinedHash]
        if (actual != expected) {
            throw ImportException(
                "cook artifact ${ContentHash.hex(combinedHash)} is corrupted " +
                    "(payload hash ${ContentHash.hex(actual)} != ${expected?.let { ContentHash.hex(it) }})",
            )
        }
        return data.copyOf()
    }

    /** Hashes whose payloads no longer verify. */
    public fun verifyAll(): List<Long> =
        artifacts.keys.filter { hash ->
            ContentHash.ofBytes(artifacts.getValue(hash)) != expectedHashes[hash]
        }

    /** Test/diagnostic hook: flips a payload byte in place. */
    internal fun corruptForTest(combinedHash: Long) {
        val data = artifacts[combinedHash] ?: return
        if (data.isNotEmpty()) data[0] = (data[0].toInt() xor 0xFF).toByte()
    }

    public fun totalBytes(): Long = artifacts.values.sumOf { it.size.toLong() }

    public fun evictExcept(keep: Set<Long>): Int {
        val removed = artifacts.keys.filter { it !in keep }
        for (hash in removed) {
            artifacts.remove(hash)
            expectedHashes.remove(hash)
        }
        return removed.size
    }
}

/** One node's change between two graph snapshots. */
public class CookSnapshotChange(
    public val nodeId: String,
    public val kind: String,
    public val reason: String,
)

public object CookSnapshotDiff {
    /**
     * Diffs two graphs node by node with human reasons: added,
     * removed, source/settings changed, dependency changed (with
     * the changed dependencies named), or unchanged. This is the
     * explanation layer behind "why did this recook?".
     */
    public fun diff(
        before: CookGraph,
        after: CookGraph,
    ): List<CookSnapshotChange> {
        val changes = mutableListOf<CookSnapshotChange>()
        val beforeIds = before.nodeIds().toSet()
        val afterIds = after.nodeIds().toSet()
        for (id in (afterIds - beforeIds).sorted()) {
            changes += CookSnapshotChange(id, "added", "new node")
        }
        for (id in (beforeIds - afterIds).sorted()) {
            changes += CookSnapshotChange(id, "removed", "node deleted")
        }
        for (id in (beforeIds intersect afterIds).sorted()) {
            val beforeNode = before.node(id)
            val afterNode = after.node(id)
            when {
                before.combinedHash(id) == after.combinedHash(id) ->
                    changes += CookSnapshotChange(id, "unchanged", "hash identical")
                beforeNode.ownHash() != afterNode.ownHash() -> {
                    val reasons = mutableListOf<String>()
                    if (!beforeNode.sourceBytes.contentEquals(afterNode.sourceBytes)) reasons += "source changed"
                    if (beforeNode.settings != afterNode.settings) {
                        val keys =
                            (beforeNode.settings.keys + afterNode.settings.keys)
                                .filter { beforeNode.settings[it] != afterNode.settings[it] }
                                .sorted()
                        reasons += "settings changed: ${keys.joinToString(",")}"
                    }
                    if (beforeNode.kind != afterNode.kind) reasons += "kind changed"
                    if (beforeNode.dependencies != afterNode.dependencies) reasons += "dependencies changed"
                    changes += CookSnapshotChange(id, "changed", reasons.joinToString("; "))
                }
                else -> {
                    val changedDependencies =
                        afterNode.dependencies.filter { dependency ->
                            dependency !in beforeIds ||
                                before.combinedHash(dependency) != after.combinedHash(dependency)
                        }
                    changes +=
                        CookSnapshotChange(
                            id,
                            "changed",
                            "dependency changed: ${changedDependencies.sorted().joinToString(",")}",
                        )
                }
            }
        }
        return changes
    }

    /** Minimal recook set: changed/added nodes plus their dependents. */
    public fun minimalRecookSet(
        before: CookGraph,
        after: CookGraph,
    ): Set<String> {
        val changed =
            diff(before, after)
                .filter { it.kind == "added" || it.kind == "changed" }
                .map { it.nodeId }
        val result = changed.toMutableSet()
        for (id in changed) {
            result += after.transitiveDependents(id)
        }
        return result
    }
}

/** Per-kind and total output size budgets for a cook. */
public class CookBudget(
    public val maxTotalBytes: Long = Long.MAX_VALUE,
    public val maxBytesByKind: Map<CookAssetKind, Long> = emptyMap(),
    public val maxBytesByNode: Map<String, Long> = emptyMap(),
) {
    /** Budget violations in a finished report; empty means within budget. */
    public fun check(
        graph: CookGraph,
        report: CookPipelineReport,
    ): List<String> {
        val violations = mutableListOf<String>()
        if (report.totalOutputBytes > maxTotalBytes) {
            violations += "total output ${report.totalOutputBytes}B exceeds budget ${maxTotalBytes}B"
        }
        val byKind = HashMap<CookAssetKind, Long>()
        for (result in report.results) {
            val node = graph.find(result.nodeId) ?: continue
            byKind[node.kind] = (byKind[node.kind] ?: 0L) + result.outputBytes
            val nodeBudget = maxBytesByNode[result.nodeId]
            if (nodeBudget != null && result.outputBytes > nodeBudget) {
                violations += "node ${result.nodeId} output ${result.outputBytes}B exceeds budget ${nodeBudget}B"
            }
        }
        for ((kind, budget) in maxBytesByKind) {
            val actual = byKind[kind] ?: 0L
            if (actual > budget) {
                violations += "kind $kind output ${actual}B exceeds budget ${budget}B"
            }
        }
        return violations
    }
}

public class CookScheduleEstimate(
    public val criticalPath: List<String>,
    public val criticalPathMillis: Long,
    public val makespanMillis: Long,
    public val totalWorkMillis: Long,
    public val workers: Int,
) {
    public val parallelism: Double
        get() = if (makespanMillis == 0L) 0.0 else totalWorkMillis.toDouble() / makespanMillis
}

public object CookScheduleAnalyzer {
    /**
     * Estimates cook wall time from per-node durations using
     * critical-path-priority list scheduling: ready nodes with
     * the longest path to a sink run first. The estimate is exact
     * for the simulated schedule, so worker-count decisions are
     * made on numbers, not vibes.
     */
    public fun estimate(
        graph: CookGraph,
        durationsMillis: Map<String, Long>,
        workers: Int,
    ): CookScheduleEstimate {
        require(workers >= 1) { "workers must be >= 1" }
        val order = graph.topologicalOrder()

        fun duration(id: String): Long = max(0L, durationsMillis[id] ?: 0L)
        // Longest path from node to sink (including the node).
        val tailLength = HashMap<String, Long>()
        for (id in order.asReversed()) {
            val dependents = graph.dependentsOf(id)
            tailLength[id] = duration(id) + (dependents.maxOfOrNull { tailLength[it] ?: 0L } ?: 0L)
        }
        val criticalStart = order.maxByOrNull { tailLength[it] ?: 0L }
        val criticalPath = mutableListOf<String>()
        var cursor = criticalStart
        while (cursor != null) {
            criticalPath += cursor
            cursor = graph.dependentsOf(cursor).maxByOrNull { tailLength[it] ?: 0L }
        }
        // List scheduling simulation.
        val remainingDependencies =
            order.associateWith { graph.node(it).dependencies.size }.toMutableMap()
        val ready = order.filter { remainingDependencies[it] == 0 }.toMutableList()
        val running = mutableListOf<Pair<Long, String>>() // finish time to node
        var time = 0L
        var finished = 0
        while (finished < order.size) {
            ready.sortWith(compareByDescending<String> { tailLength[it] ?: 0L }.thenBy { it })
            while (running.size < workers && ready.isNotEmpty()) {
                val id = ready.removeAt(0)
                running += (time + duration(id)) to id
            }
            if (running.isEmpty()) break
            val nextFinish = running.minOf { it.first }
            time = max(time, nextFinish)
            val completed = running.filter { it.first == nextFinish }.map { it.second }
            running.removeAll { it.first == nextFinish }
            for (id in completed) {
                finished++
                for (dependent in graph.dependentsOf(id)) {
                    val remaining = (remainingDependencies[dependent] ?: 0) - 1
                    remainingDependencies[dependent] = remaining
                    if (remaining == 0) ready += dependent
                }
            }
        }
        return CookScheduleEstimate(
            criticalPath = criticalPath,
            criticalPathMillis = criticalStart?.let { tailLength[it] ?: 0L } ?: 0L,
            makespanMillis = time,
            totalWorkMillis = order.sumOf { duration(it) },
            workers = workers,
        )
    }

    /** Finds a dependency cycle as an explicit path, or null. */
    public fun findCycle(graph: CookGraph): List<String>? {
        val state = HashMap<String, Int>() // 0 unvisited, 1 in stack, 2 done
        val stack = mutableListOf<String>()

        fun visit(id: String): List<String>? {
            state[id] = 1
            stack += id
            for (dependency in graph.node(id).dependencies) {
                if (graph.find(dependency) == null) continue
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
        for (id in graph.nodeIds()) {
            if ((state[id] ?: 0) == 0) {
                visit(id)?.let { return it }
            }
        }
        return null
    }
}

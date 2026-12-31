package dev.ma3d.content

/**
 * Incremental content cooking: assets form a dependency graph (material ->
 * textures, level -> meshes/materials/scripts), each node has a content
 * hash of its source bytes plus its dependencies' hashes, and a cook run
 * only rebuilds nodes whose combined hash changed since the last run.
 *
 * Deterministic by construction: hashes are FNV-1a over bytes (no
 * timestamps, no absolute paths), the plan is a stable topological order,
 * and parallel-ready levels are computed so a build farm can cook a level
 * concurrently while the report stays byte-identical.
 */

public object ContentHash {
    private const val OFFSET_BASIS: Long = -3750763034362895579L
    private const val PRIME: Long = 1099511628211L

    public fun ofBytes(bytes: ByteArray): Long {
        var hash = OFFSET_BASIS
        for (byte in bytes) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash *= PRIME
        }
        // Final avalanche so similar inputs diverge in low bits too.
        hash = hash xor (hash ushr 33)
        hash *= -49064778989728563L
        hash = hash xor (hash ushr 29)
        return hash
    }

    public fun ofText(text: String): Long = ofBytes(text.encodeToByteArray())

    /** Order-sensitive combination of child hashes. */
    public fun combine(hashes: List<Long>): Long {
        var hash = OFFSET_BASIS
        for (child in hashes) {
            var value = child
            repeat(8) {
                hash = hash xor (value and 0xFF)
                hash *= PRIME
                value = value ushr 8
            }
        }
        return hash
    }

    public fun hex(hash: Long): String = hash.toULong().toString(16).padStart(16, '0')
}

public enum class CookAssetKind { TEXTURE, MESH, MATERIAL, AUDIO, SCRIPT, LEVEL, ANIMATION, FONT, DATA, BUNDLE }

/**
 * One cookable asset. [sourceBytes] are the raw inputs (file contents or a
 * canonical serialisation); [settings] are cook options that also feed the
 * hash, so flipping compression rebuilds exactly the affected nodes.
 */
public class CookAssetNode(
    public val id: String,
    public val kind: CookAssetKind,
    public val sourceBytes: ByteArray,
    public val dependencies: List<String> = emptyList(),
    public val settings: Map<String, String> = emptyMap(),
    public val outputPath: String = "$id.cooked",
) {
    init {
        require(id.isNotBlank()) { "cook node id must not be blank" }
        require(id !in dependencies) { "cook node $id depends on itself" }
        require(dependencies.distinct().size == dependencies.size) {
            "duplicate dependencies for $id"
        }
    }

    /** Hash of source + settings only (dependencies folded in by the graph). */
    public fun ownHash(): Long {
        val settingsText =
            settings.entries.sortedBy { it.key }.joinToString(";") { "${it.key}=${it.value}" }
        return ContentHash.combine(
            listOf(
                ContentHash.ofBytes(sourceBytes),
                ContentHash.ofText(kind.name),
                ContentHash.ofText(settingsText),
            ),
        )
    }
}

public class CookGraphException(
    message: String,
) : IllegalArgumentException(message)

/** The asset dependency graph with cycle detection and stable ordering. */
public class CookGraph(
    nodes: List<CookAssetNode> = emptyList(),
) {
    private val nodes: MutableMap<String, CookAssetNode> = mutableMapOf()
    private val combinedHashes: MutableMap<String, Long> = mutableMapOf()

    init {
        for (node in nodes) add(node)
    }

    public fun add(node: CookAssetNode): CookAssetNode {
        require(node.id !in nodes) { "duplicate cook node: ${node.id}" }
        nodes[node.id] = node
        combinedHashes.clear()
        return node
    }

    public fun remove(id: String): Boolean {
        val removed = nodes.remove(id) != null
        if (removed) combinedHashes.clear()
        return removed
    }

    public fun node(id: String): CookAssetNode = nodes[id] ?: throw CookGraphException("unknown cook node: $id")

    public fun find(id: String): CookAssetNode? = nodes[id]

    public fun nodeIds(): List<String> = nodes.keys.sorted()

    public val size: Int get() = nodes.size

    /** Direct dependents (reverse edges), sorted. */
    public fun dependentsOf(id: String): List<String> =
        nodes.values
            .filter { id in it.dependencies }
            .map { it.id }
            .sorted()

    /** Everything that transitively depends on [id] (rebuild blast radius). */
    public fun transitiveDependents(id: String): Set<String> {
        val result = linkedSetOf<String>()
        val queue = ArrayDeque<String>()
        queue.addLast(id)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (dependent in dependentsOf(current)) {
                if (result.add(dependent)) queue.addLast(dependent)
            }
        }
        return result
    }

    /** Everything [id] transitively needs. */
    public fun transitiveDependencies(id: String): Set<String> {
        val result = linkedSetOf<String>()
        val queue = ArrayDeque<String>()
        queue.addLast(id)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (dependency in node(current).dependencies) {
                if (result.add(dependency)) queue.addLast(dependency)
            }
        }
        return result
    }

    /** Validates references and acyclicity; throws with the offending cycle. */
    public fun validate() {
        for (node in nodes.values) {
            for (dependency in node.dependencies) {
                if (dependency !in nodes) {
                    throw CookGraphException(
                        "cook node ${node.id} depends on missing node $dependency",
                    )
                }
            }
        }
        val state = mutableMapOf<String, Int>() // 0 unvisited handled by absence
        val stack = mutableListOf<String>()

        fun visit(id: String) {
            when (state[id]) {
                2 -> return
                1 -> {
                    val cycleStart = stack.indexOf(id)
                    val cycle = stack.subList(cycleStart, stack.size) + id
                    throw CookGraphException(
                        "dependency cycle: ${cycle.joinToString(" -> ")}",
                    )
                }
            }
            state[id] = 1
            stack += id
            for (dependency in node(id).dependencies.sorted()) visit(dependency)
            stack.removeAt(stack.lastIndex)
            state[id] = 2
        }
        for (id in nodeIds()) visit(id)
    }

    /**
     * Stable topological order: dependencies before dependents, ties broken
     * by id so plans are identical across runs and machines.
     */
    public fun topologicalOrder(): List<String> {
        validate()
        val inDegree = mutableMapOf<String, Int>()
        for (node in nodes.values) {
            inDegree[node.id] = node.dependencies.size
        }
        val ready = sortedSetOf<String>()
        for ((id, degree) in inDegree) if (degree == 0) ready += id
        val order = mutableListOf<String>()
        while (ready.isNotEmpty()) {
            val id = ready.first()
            ready.remove(id)
            order += id
            for (dependent in dependentsOf(id)) {
                val degree = inDegree.getValue(dependent) - 1
                inDegree[dependent] = degree
                if (degree == 0) ready += dependent
            }
        }
        check(order.size == nodes.size) { "topological order incomplete (cycle?)" }
        return order
    }

    /**
     * Parallel levels: level 0 has no dependencies; a node sits one level
     * above its deepest dependency. Nodes in one level can cook in parallel.
     */
    public fun parallelLevels(): List<List<String>> {
        val order = topologicalOrder()
        val depth = mutableMapOf<String, Int>()
        for (id in order) {
            val dependencies = node(id).dependencies
            depth[id] = if (dependencies.isEmpty()) 0 else dependencies.maxOf { depth.getValue(it) } + 1
        }
        val maxDepth = depth.values.maxOrNull() ?: return emptyList()
        return (0..maxDepth).map { level ->
            depth.filterValues { it == level }.keys.sorted()
        }
    }

    /** Hash folding in all transitive dependencies (memoised per graph state). */
    public fun combinedHash(id: String): Long {
        combinedHashes[id]?.let { return it }
        validate()

        fun compute(nodeId: String): Long {
            combinedHashes[nodeId]?.let { return it }
            val node = node(nodeId)
            val dependencyHashes = node.dependencies.sorted().map { compute(it) }
            val hash = ContentHash.combine(listOf(node.ownHash()) + dependencyHashes)
            combinedHashes[nodeId] = hash
            return hash
        }
        return compute(id)
    }

    public fun allCombinedHashes(): Map<String, Long> = nodeIds().associateWith { combinedHash(it) }
}

/** What a previous cook produced: node id -> combined hash at cook time. */
public data class CookManifest(
    public val hashes: Map<String, Long> = emptyMap(),
    public val toolVersion: String = "1",
) {
    /** Canonical text form, stable across runs (sorted, hex hashes). */
    public fun serialize(): String {
        val builder = StringBuilder()
        builder.append("ma3d-cook-manifest tool=").append(toolVersion).append('\n')
        for ((id, hash) in hashes.entries.sortedBy { it.key }) {
            builder
                .append(id)
                .append(' ')
                .append(ContentHash.hex(hash))
                .append('\n')
        }
        return builder.toString()
    }

    public companion object {
        public fun parse(text: String): CookManifest {
            val lines = text.lines().filter { it.isNotBlank() }
            require(lines.isNotEmpty() && lines.first().startsWith("ma3d-cook-manifest")) {
                "not a cook manifest"
            }
            val toolVersion =
                lines
                    .first()
                    .substringAfter("tool=", "1")
                    .trim()
                    .ifEmpty { "1" }
            val hashes = mutableMapOf<String, Long>()
            for (line in lines.drop(1)) {
                val parts = line.trim().split(" ")
                require(parts.size == 2) { "bad manifest line: $line" }
                val hash =
                    parts[1].toULongOrNull(16)
                        ?: throw IllegalArgumentException("bad hash in manifest line: $line")
                hashes[parts[0]] = hash.toLong()
            }
            return CookManifest(hashes, toolVersion)
        }
    }
}

public enum class CookAction { COOK, SKIP_UNCHANGED, SKIP_CACHED }

public data class CookPlanEntry(
    public val nodeId: String,
    public val action: CookAction,
    public val combinedHash: Long,
    public val reason: String,
)

public data class CookPlan(
    public val entries: List<CookPlanEntry>,
    public val removedNodeIds: List<String>,
) {
    public val toCook: List<String>
        get() = entries.filter { it.action == CookAction.COOK }.map { it.nodeId }
    public val skipped: List<String>
        get() = entries.filter { it.action != CookAction.COOK }.map { it.nodeId }

    public fun describe(): String {
        val builder = StringBuilder()
        for (entry in entries) {
            builder
                .append(entry.action.name.padEnd(14))
                .append(entry.nodeId)
                .append("  ")
                .append(ContentHash.hex(entry.combinedHash).take(12))
                .append("  ")
                .append(entry.reason)
                .append('\n')
        }
        for (removed in removedNodeIds) {
            builder.append("REMOVE        ").append(removed).append('\n')
        }
        return builder.toString()
    }
}

/**
 * Plans an incremental cook against a previous manifest and a content
 * cache. A node cooks when its combined hash differs from the manifest
 * (source, settings, or any transitive dependency changed) unless the exact
 * output already exists in the cache (shared build cache hit).
 */
public class IncrementalCooker(
    public val graph: CookGraph,
    public val toolVersion: String = "1",
) {
    public fun plan(
        previous: CookManifest?,
        cachedHashes: Set<Long> = emptySet(),
        forceNodeIds: Set<String> = emptySet(),
    ): CookPlan {
        val order = graph.topologicalOrder()
        val toolChanged = previous != null && previous.toolVersion != toolVersion
        val entries = mutableListOf<CookPlanEntry>()
        for (id in order) {
            val hash = graph.combinedHash(id)
            val previousHash = previous?.hashes?.get(id)
            val entry =
                when {
                    id in forceNodeIds ->
                        CookPlanEntry(id, CookAction.COOK, hash, "forced")
                    toolChanged ->
                        CookPlanEntry(id, CookAction.COOK, hash, "tool version changed")
                    previousHash == null ->
                        if (hash in cachedHashes) {
                            CookPlanEntry(id, CookAction.SKIP_CACHED, hash, "cache hit (new node)")
                        } else {
                            CookPlanEntry(id, CookAction.COOK, hash, "new node")
                        }
                    previousHash == hash ->
                        CookPlanEntry(id, CookAction.SKIP_UNCHANGED, hash, "unchanged")
                    hash in cachedHashes ->
                        CookPlanEntry(id, CookAction.SKIP_CACHED, hash, "cache hit")
                    else ->
                        CookPlanEntry(id, CookAction.COOK, hash, changedReason(id, previous))
                }
            entries += entry
        }
        val removed =
            previous
                ?.hashes
                ?.keys
                ?.filter { graph.find(it) == null }
                ?.sorted()
                .orEmpty()
        return CookPlan(entries, removed)
    }

    private fun changedReason(
        id: String,
        previous: CookManifest?,
    ): String {
        if (previous == null) return "changed"
        val node = graph.node(id)
        val changedDependencies =
            node.dependencies.filter { dependency ->
                previous.hashes[dependency] != graph.combinedHash(dependency)
            }
        return if (changedDependencies.isEmpty()) {
            "source or settings changed"
        } else {
            "dependency changed: ${changedDependencies.sorted().joinToString(",")}"
        }
    }

    /**
     * Executes a plan with a caller-supplied cook function (node -> output
     * bytes). Returns outputs for cooked nodes and the new manifest. A
     * failing node aborts the run; already-cooked outputs are reported in
     * the exception so partial progress can be cached.
     */
    public fun execute(
        plan: CookPlan,
        cook: (CookAssetNode) -> ByteArray,
    ): CookRunResult {
        val outputs = linkedMapOf<String, ByteArray>()
        for (entry in plan.entries) {
            if (entry.action != CookAction.COOK) continue
            val node = graph.node(entry.nodeId)
            val output =
                try {
                    cook(node)
                } catch (failure: Exception) {
                    throw CookRunException(entry.nodeId, outputs.keys.toList(), failure)
                }
            outputs[entry.nodeId] = output
        }
        val manifest =
            CookManifest(
                hashes = plan.entries.associate { it.nodeId to it.combinedHash },
                toolVersion = toolVersion,
            )
        return CookRunResult(outputs, manifest, plan)
    }
}

public data class CookRunResult(
    public val outputs: Map<String, ByteArray>,
    public val manifest: CookManifest,
    public val plan: CookPlan,
) {
    public val cookedCount: Int get() = outputs.size
    public val totalOutputBytes: Int get() = outputs.values.sumOf { it.size }
}

public class CookRunException(
    public val failedNodeId: String,
    public val completedNodeIds: List<String>,
    cause: Throwable,
) : RuntimeException("cook failed for node $failedNodeId: ${cause.message}", cause)

/**
 * In-memory content-addressed cache: outputs keyed by combined hash, with
 * LRU eviction by entry count. The same hash always yields the same bytes,
 * which is what makes cache hits safe.
 */
public class CookCache(
    public val maxEntries: Int = 1024,
) {
    private val entries: LinkedHashMap<Long, ByteArray> = LinkedHashMap()

    init {
        require(maxEntries > 0) { "maxEntries must be > 0" }
    }

    public val size: Int get() = entries.size

    public fun contains(hash: Long): Boolean = entries.containsKey(hash)

    public fun hashes(): Set<Long> = entries.keys.toSet()

    public fun get(hash: Long): ByteArray? {
        val value = entries.remove(hash) ?: return null
        entries[hash] = value // refresh recency
        return value
    }

    public fun put(
        hash: Long,
        output: ByteArray,
    ) {
        entries.remove(hash)
        entries[hash] = output
        while (entries.size > maxEntries) {
            entries.remove(entries.keys.first())
        }
    }

    public fun totalBytes(): Long = entries.values.sumOf { it.size.toLong() }

    public fun clear() {
        entries.clear()
    }
}

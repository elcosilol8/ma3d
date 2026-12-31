package dev.ma3d.content

/*
 * Deep incremental-cook planning on top of [CookGraph]/[IncrementalCooker].
 *
 * The base pipeline answers "what changed"; a real content build also needs:
 * - dependency DISCOVERY: materials/levels/scripts reference other assets by
 *   path inside their source text, and those references become graph edges
 *   automatically instead of being maintained by hand,
 * - invalidation EXPLANATION: when a texture edit rebuilds forty materials,
 *   "why is this cooking" must name the chain back to the changed source,
 * - SCHEDULING: weighted list scheduling over N cook workers with a
 *   critical-path lower bound, so CI can size the farm honestly,
 * - platform PROFILES folded into cache keys (a BC7 texture for desktop
 *   must never satisfy an ASTC request for Android),
 * - manifest DIFFING and stale-output garbage collection plans,
 * - structural graph VALIDATION beyond cycles: duplicate output paths,
 *   illegal kind edges (a texture depending on a level), oversized nodes.
 *
 * Everything is deterministic: sorted iteration everywhere, no clocks, no
 * file system. Callers supply source bytes and cook-cost estimates.
 */

/** A reference from one asset's source text to another asset id/path. */
public data class AssetReference(
    public val fromId: String,
    public val toId: String,
    public val via: String,
)

/**
 * Discovers asset references inside source text. Recognised forms (the ones
 * Ma3d's own formats emit): `texture = "path"`, `"albedo": "path"`,
 * `import "path"`, `load("path")`, and bare quoted paths ending in a known
 * asset extension. [knownIds] maps every spelling that may appear (full id,
 * path with/without extension) to the canonical node id; unknown references
 * are reported separately instead of becoming phantom edges.
 */
public object ReferenceDiscovery {
    /** Extensions that mark a quoted string as an asset reference. */
    public val ASSET_EXTENSIONS: Set<String> =
        setOf(
            "png",
            "jpg",
            "jpeg",
            "tga",
            "bmp",
            "dds",
            "ktx2",
            "hdr",
            "obj",
            "gltf",
            "glb",
            "fbx",
            "usd",
            "stl",
            "ply",
            "wav",
            "ogg",
            "mp3",
            "flac",
            "rot",
            "ma3dmat",
            "ma3dscene",
            "ma3dmesh",
            "ma3dprefab",
            "ttf",
            "otf",
            "json",
            "toml",
        )

    private val QUOTED: Regex = Regex(""""([^"\n]{1,256})"""")
    private val KEY_VALUE: Regex =
        Regex("""(?i)\b(texture|albedo|normal|roughness|metallic|mesh|material|script|sound|font|scene|prefab)\b\s*[:=]\s*"([^"]+)"""")

    /**
     * Finds references in [sourceText] belonging to node [fromId].
     * [resolve] maps a written reference to a canonical node id, or null
     * when the target is unknown. Returns (resolved, unresolved spellings).
     */
    public fun discover(
        fromId: String,
        sourceText: String,
        resolve: (String) -> String?,
    ): Pair<List<AssetReference>, List<String>> {
        val resolved = linkedMapOf<String, AssetReference>()
        val unresolved = sortedSetOf<String>()

        fun consider(
            written: String,
            via: String,
        ) {
            val cleaned = written.trim().replace('\\', '/')
            if (cleaned.isEmpty() || cleaned == fromId) return
            val target = resolve(cleaned)
            if (target == null) {
                unresolved.add(cleaned)
            } else if (target != fromId && target !in resolved) {
                resolved[target] = AssetReference(fromId, target, via)
            }
        }
        for (match in KEY_VALUE.findAll(sourceText)) {
            consider(match.groupValues[2], match.groupValues[1].lowercase())
        }
        for (match in QUOTED.findAll(sourceText)) {
            val written = match.groupValues[1]
            val extension = written.substringAfterLast('.', "").lowercase()
            if (extension in ASSET_EXTENSIONS) {
                consider(written, "path")
            }
        }
        return resolved.values.sortedBy { it.toId } to unresolved.toList()
    }

    /**
     * Builds a resolver over [ids]: a written reference resolves when it
     * equals an id, equals an id without its extension, or its file name
     * matches exactly one id's file name (ambiguous names never resolve —
     * guessing would cook the wrong texture).
     */
    public fun resolver(ids: Collection<String>): (String) -> String? {
        val idSet = ids.toSet()
        val byStem = mutableMapOf<String, String>()
        val byFileName = mutableMapOf<String, MutableList<String>>()
        for (id in idSet) {
            byStem[id.substringBeforeLast('.', id)] = id
            byFileName.getOrPut(id.substringAfterLast('/')) { mutableListOf() }.add(id)
        }
        return { written ->
            val cleaned = written.trim().replace('\\', '/').removePrefix("./")
            when {
                cleaned in idSet -> cleaned
                cleaned.substringBeforeLast('.', cleaned) in byStem ->
                    byStem.getValue(cleaned.substringBeforeLast('.', cleaned))
                else -> {
                    val candidates = byFileName[cleaned.substringAfterLast('/')]
                    if (candidates != null && candidates.size == 1) candidates.single() else null
                }
            }
        }
    }

    /**
     * Returns a new graph where every node's dependencies are the union of
     * its declared dependencies and the references discovered in its source
     * (decoded as UTF-8; binary sources simply yield no references).
     * Unresolved references per node come back in the second component.
     */
    public fun augmentGraph(graph: CookGraph): Pair<CookGraph, Map<String, List<String>>> {
        val ids = graph.nodeIds()
        val resolve = resolver(ids)
        val unresolved = mutableMapOf<String, List<String>>()
        val nodes = mutableListOf<CookAssetNode>()
        for (id in ids) {
            val node = graph.node(id)
            val text = node.sourceBytes.decodeToString()
            val (references, missing) = discover(id, text, resolve)
            if (missing.isNotEmpty()) unresolved[id] = missing
            val dependencies =
                (node.dependencies + references.map { it.toId })
                    .distinct()
                    .filter { it != id }
                    .sorted()
            nodes +=
                CookAssetNode(
                    id = node.id,
                    kind = node.kind,
                    sourceBytes = node.sourceBytes,
                    dependencies = dependencies,
                    settings = node.settings,
                    outputPath = node.outputPath,
                )
        }
        return CookGraph(nodes) to unresolved
    }
}

/** One node in an invalidation explanation chain. */
public data class InvalidationStep(
    public val nodeId: String,
    public val reason: String,
)

/**
 * Explains and computes invalidation: given the set of nodes whose OWN
 * source/settings changed, which nodes rebuild, and for any one node the
 * shortest dependency chain back to a changed source.
 */
public class InvalidationPlanner(
    public val graph: CookGraph,
) {
    /**
     * Every node that rebuilds when [changedIds] change: the changed nodes
     * plus their transitive dependents, in topological (cook) order.
     * Unknown ids are ignored (a deleted file invalidates via the manifest
     * diff, not here).
     */
    public fun affected(changedIds: Set<String>): List<String> {
        val known = changedIds.filter { graph.find(it) != null }.toSet()
        if (known.isEmpty()) return emptyList()
        val affected = known.toMutableSet()
        for (id in known) {
            affected += graph.transitiveDependents(id)
        }
        return graph.topologicalOrder().filter { it in affected }
    }

    /**
     * Shortest chain from [nodeId] down to a changed source, e.g.
     * `level -> material -> texture (source changed)`. Empty when [nodeId]
     * is not affected by [changedIds]. Ties break by id for determinism.
     */
    public fun explain(
        nodeId: String,
        changedIds: Set<String>,
    ): List<InvalidationStep> {
        if (graph.find(nodeId) == null) return emptyList()
        if (nodeId in changedIds) {
            return listOf(InvalidationStep(nodeId, "source or settings changed"))
        }
        // BFS over dependency edges towards the changed set.
        val parent = mutableMapOf<String, String>()
        val queue = ArrayDeque<String>()
        val visited = mutableSetOf(nodeId)
        queue.addLast(nodeId)
        var found: String? = null
        while (queue.isNotEmpty() && found == null) {
            val current = queue.removeFirst()
            for (dependency in graph.node(current).dependencies.sorted()) {
                if (!visited.add(dependency)) continue
                parent[dependency] = current
                if (dependency in changedIds) {
                    found = dependency
                    break
                }
                queue.addLast(dependency)
            }
        }
        val changed = found ?: return emptyList()
        val chain = mutableListOf<String>()
        var cursor: String? = changed
        while (cursor != null) {
            chain.add(cursor)
            cursor = parent[cursor]
        }
        chain.reverse()
        return chain.mapIndexed { index, id ->
            val reason =
                when {
                    index == chain.lastIndex -> "source or settings changed"
                    index == 0 -> "rebuilds because a dependency changed"
                    else -> "depends on ${chain[index + 1]}"
                }
            InvalidationStep(id, reason)
        }
    }

    /** [explain] rendered as one line: `a -> b -> c (source changed)`. */
    public fun explainText(
        nodeId: String,
        changedIds: Set<String>,
    ): String {
        val steps = explain(nodeId, changedIds)
        if (steps.isEmpty()) return "$nodeId: unaffected"
        val path = steps.joinToString(" -> ") { it.nodeId }
        return "$path (${steps.last().reason})"
    }

    /**
     * Changed roots of a plan: nodes whose own hash differs between
     * [previousOwnHashes] and the graph's current own hashes. Feed the
     * result to [affected]/[explain] to answer "why" for a whole run.
     */
    public fun changedRoots(previousOwnHashes: Map<String, Long>): Set<String> =
        graph
            .nodeIds()
            .filter { id -> previousOwnHashes[id] != graph.node(id).ownHash() }
            .toSet()

    /** Own hashes of every node, for persisting next to a manifest. */
    public fun ownHashes(): Map<String, Long> = graph.nodeIds().associateWith { id -> graph.node(id).ownHash() }
}

/** A target platform profile folded into cook cache keys. */
public data class CookProfile(
    public val name: String,
    public val textureFormat: String,
    public val audioFormat: String,
    public val endianness: String = "little",
    public val quality: String = "high",
) {
    init {
        require(name.isNotBlank()) { "cook profile name must not be blank" }
    }

    /** Canonical settings map merged into every node's hash for this profile. */
    public fun settings(): Map<String, String> =
        mapOf(
            "profile" to name,
            "textureFormat" to textureFormat,
            "audioFormat" to audioFormat,
            "endianness" to endianness,
            "quality" to quality,
        )

    public companion object {
        public val DESKTOP: CookProfile = CookProfile("desktop", "bc7", "vorbis")
        public val ANDROID: CookProfile = CookProfile("android", "astc", "opus")
        public val WEB: CookProfile = CookProfile("web", "etc2", "opus", quality = "medium")
    }
}

/**
 * Cache keys that include the platform profile: the same combined hash
 * under two profiles is two different cache entries, always.
 */
public object ProfiledCacheKey {
    /** Key for [combinedHash] cooked under [profile] with [toolVersion]. */
    public fun of(
        combinedHash: Long,
        profile: CookProfile,
        toolVersion: String,
    ): Long =
        ContentHash.combine(
            listOf(
                combinedHash,
                ContentHash.ofText(profile.name),
                ContentHash.ofText(profile.textureFormat),
                ContentHash.ofText(profile.audioFormat),
                ContentHash.ofText(profile.endianness),
                ContentHash.ofText(profile.quality),
                ContentHash.ofText(toolVersion),
            ),
        )

    /** Human-readable key (`desktop:9f3ac21b…`) for logs and cache dirs. */
    public fun describe(
        combinedHash: Long,
        profile: CookProfile,
        toolVersion: String,
    ): String = "${profile.name}:${ContentHash.hex(of(combinedHash, profile, toolVersion)).take(16)}"

    /**
     * Returns a copy of [graph] with [profile] settings merged into every
     * node (profile settings win over node settings on key clashes), so the
     * ordinary incremental planner naturally recooks on a profile switch.
     */
    public fun applyProfile(
        graph: CookGraph,
        profile: CookProfile,
    ): CookGraph {
        val profileSettings = profile.settings()
        val nodes =
            graph.nodeIds().map { id ->
                val node = graph.node(id)
                CookAssetNode(
                    id = node.id,
                    kind = node.kind,
                    sourceBytes = node.sourceBytes,
                    dependencies = node.dependencies,
                    settings = node.settings + profileSettings,
                    outputPath = node.outputPath,
                )
            }
        return CookGraph(nodes)
    }
}

/** One scheduled cook job on one worker. Times are in the caller's unit. */
public data class ScheduledJob(
    public val nodeId: String,
    public val worker: Int,
    public val start: Double,
    public val end: Double,
) {
    public val duration: Double
        get() = end - start
}

/** A complete parallel cook schedule with its quality bounds. */
public data class CookSchedule(
    public val jobs: List<ScheduledJob>,
    public val workerCount: Int,
    public val makespan: Double,
    public val criticalPath: List<String>,
    public val criticalPathLength: Double,
    public val totalWork: Double,
) {
    /** Makespan over the theoretical floor (max of critical path, work/workers). */
    public val efficiency: Double
        get() {
            if (makespan <= 0.0) return 1.0
            val floor = maxOf(criticalPathLength, totalWork / workerCount)
            return floor / makespan
        }

    /** Jobs per worker, each in start order. */
    public fun byWorker(): Map<Int, List<ScheduledJob>> =
        jobs.groupBy { it.worker }.mapValues { (_, workerJobs) -> workerJobs.sortedBy { it.start } }

    /** Idle time summed over all workers. */
    public fun idleTime(): Double = makespan * workerCount - totalWork

    /** Deterministic text Gantt summary, one line per worker. */
    public fun describe(): String {
        val builder = StringBuilder()
        builder.append("workers=").append(workerCount)
        builder.append(" makespan=").append(formatTime(makespan))
        builder.append(" critical=").append(formatTime(criticalPathLength))
        builder.append(" efficiency=").append(formatTime(efficiency)).append('\n')
        for ((worker, workerJobs) in byWorker().entries.sortedBy { it.key }) {
            builder.append("worker ").append(worker).append(": ")
            builder.append(
                workerJobs.joinToString(" ") { job ->
                    "${job.nodeId}[${formatTime(job.start)}..${formatTime(job.end)}]"
                },
            )
            builder.append('\n')
        }
        return builder.toString()
    }

    private fun formatTime(value: Double): String {
        val scaled = kotlin.math.round(value * 100.0) / 100.0
        return scaled.toString()
    }
}

/**
 * Weighted parallel scheduling for cook runs: critical-path-priority list
 * scheduling (a node becomes ready when its dependencies finish; the ready
 * node with the longest path to a sink goes first). Deterministic ties by
 * id, so the same graph+costs always produce the same schedule.
 */
public class CookScheduler(
    public val graph: CookGraph,
) {
    /**
     * Schedules [nodeIds] (default: whole graph) over [workerCount]
     * workers. [cost] estimates one node's cook time; missing/negative
     * estimates are treated as 1. Dependencies outside [nodeIds] are
     * assumed already cooked (incremental runs schedule only the delta).
     */
    public fun schedule(
        workerCount: Int,
        cost: (String) -> Double,
        nodeIds: Collection<String>? = null,
    ): CookSchedule {
        require(workerCount >= 1) { "workerCount must be >= 1" }
        val wanted = (nodeIds ?: graph.nodeIds()).filter { graph.find(it) != null }.toSet()
        if (wanted.isEmpty()) {
            return CookSchedule(emptyList(), workerCount, 0.0, emptyList(), 0.0, 0.0)
        }
        val costs = wanted.associateWith { id -> cost(id).takeIf { it > 0.0 } ?: 1.0 }
        val priority = criticalPathPriorities(wanted, costs)
        val remainingDeps =
            wanted
                .associateWith { id ->
                    graph.node(id).dependencies.count { it in wanted }
                }.toMutableMap()
        val dependents =
            wanted.associateWith { id ->
                graph.dependentsOf(id).filter { it in wanted }
            }
        val ready = sortedSetOf(compareByDescending<String> { priority.getValue(it) }.thenBy { it })
        for ((id, degree) in remainingDeps) {
            if (degree == 0) ready.add(id)
        }
        val workerFreeAt = DoubleArray(workerCount)
        val finishAt = mutableMapOf<String, Double>()
        val jobs = mutableListOf<ScheduledJob>()
        var scheduled = 0
        while (scheduled < wanted.size) {
            check(ready.isNotEmpty()) { "cook schedule stalled (cycle in wanted set?)" }
            val id = ready.first()
            ready.remove(id)
            val depsReadyAt =
                graph
                    .node(id)
                    .dependencies
                    .filter { it in wanted }
                    .maxOfOrNull { finishAt.getValue(it) } ?: 0.0
            // Earliest worker that can start at/after depsReadyAt; ties to
            // the lowest worker index for determinism.
            var bestWorker = 0
            var bestStart = maxOf(workerFreeAt[0], depsReadyAt)
            for (worker in 1 until workerCount) {
                val start = maxOf(workerFreeAt[worker], depsReadyAt)
                if (start < bestStart) {
                    bestStart = start
                    bestWorker = worker
                }
            }
            val end = bestStart + costs.getValue(id)
            workerFreeAt[bestWorker] = end
            finishAt[id] = end
            jobs += ScheduledJob(id, bestWorker, bestStart, end)
            scheduled++
            for (dependent in dependents.getValue(id)) {
                val degree = remainingDeps.getValue(dependent) - 1
                remainingDeps[dependent] = degree
                if (degree == 0) ready.add(dependent)
            }
        }
        val critical = criticalPath(wanted, costs)
        return CookSchedule(
            jobs = jobs.sortedWith(compareBy({ it.start }, { it.worker }, { it.nodeId })),
            workerCount = workerCount,
            makespan = jobs.maxOf { it.end },
            criticalPath = critical,
            criticalPathLength = critical.sumOf { costs.getValue(it) },
            totalWork = costs.values.sum(),
        )
    }

    /** Longest weighted path through [wanted] (dependencies first). */
    public fun criticalPath(
        wanted: Set<String>,
        costs: Map<String, Double>,
    ): List<String> {
        val order = graph.topologicalOrder().filter { it in wanted }
        val best = mutableMapOf<String, Double>()
        val predecessor = mutableMapOf<String, String?>()
        for (id in order) {
            val deps = graph.node(id).dependencies.filter { it in wanted }
            val bestDep = deps.maxByOrNull { best.getValue(it) }
            best[id] = (bestDep?.let { best.getValue(it) } ?: 0.0) + (costs[id] ?: 1.0)
            predecessor[id] = bestDep
        }
        val sink = order.maxByOrNull { best.getValue(it) } ?: return emptyList()
        val path = mutableListOf<String>()
        var cursor: String? = sink
        while (cursor != null) {
            path.add(cursor)
            cursor = predecessor[cursor]
        }
        return path.reversed()
    }

    private fun criticalPathPriorities(
        wanted: Set<String>,
        costs: Map<String, Double>,
    ): Map<String, Double> {
        val order = graph.topologicalOrder().filter { it in wanted }.reversed()
        val priority = mutableMapOf<String, Double>()
        for (id in order) {
            val dependents = graph.dependentsOf(id).filter { it in wanted }
            val tail = dependents.maxOfOrNull { priority.getValue(it) } ?: 0.0
            priority[id] = (costs[id] ?: 1.0) + tail
        }
        return priority
    }
}

/** Difference between two cook manifests. */
public data class ManifestDiff(
    public val added: List<String>,
    public val removed: List<String>,
    public val changed: List<String>,
    public val unchanged: List<String>,
    public val toolVersionChanged: Boolean,
) {
    public val isEmpty: Boolean
        get() = added.isEmpty() && removed.isEmpty() && changed.isEmpty() && !toolVersionChanged

    /** One-line summary for build logs. */
    public fun summary(): String =
        "added=${added.size} removed=${removed.size} changed=${changed.size} " +
            "unchanged=${unchanged.size}" + if (toolVersionChanged) " tool-version-changed" else ""
}

/** Manifest comparison and stale-output collection. */
public object ManifestTools {
    /** Diffs [previous] against [current] (null previous = everything added). */
    public fun diff(
        previous: CookManifest?,
        current: CookManifest,
    ): ManifestDiff {
        if (previous == null) {
            return ManifestDiff(
                added = current.hashes.keys.sorted(),
                removed = emptyList(),
                changed = emptyList(),
                unchanged = emptyList(),
                toolVersionChanged = false,
            )
        }
        val added = (current.hashes.keys - previous.hashes.keys).sorted()
        val removed = (previous.hashes.keys - current.hashes.keys).sorted()
        val common = current.hashes.keys intersect previous.hashes.keys
        val changed = common.filter { previous.hashes[it] != current.hashes[it] }.sorted()
        val unchanged = (common - changed.toSet()).sorted()
        return ManifestDiff(
            added = added,
            removed = removed,
            changed = changed,
            unchanged = unchanged,
            toolVersionChanged = previous.toolVersion != current.toolVersion,
        )
    }

    /**
     * Output paths that are stale after a run: outputs of removed nodes,
     * plus previous outputs whose node now writes somewhere else. The
     * caller deletes exactly these (never a live output).
     */
    public fun staleOutputs(
        previousOutputs: Map<String, String>,
        currentOutputs: Map<String, String>,
    ): List<String> {
        val live = currentOutputs.values.toSet()
        val stale = sortedSetOf<String>()
        for ((nodeId, output) in previousOutputs) {
            val current = currentOutputs[nodeId]
            if (current == null || current != output) {
                if (output !in live) stale.add(output)
            }
        }
        return stale.toList()
    }

    /** Output path per node id for [graph]. */
    public fun outputsOf(graph: CookGraph): Map<String, String> = graph.nodeIds().associateWith { id -> graph.node(id).outputPath }
}

/** Severity of a structural graph problem. */
public enum class GraphProblemSeverity { ERROR, WARNING }

/** One structural problem found by [CookGraphValidator]. */
public data class GraphProblem(
    public val severity: GraphProblemSeverity,
    public val nodeId: String,
    public val message: String,
)

/**
 * Structural validation beyond the base graph's cycle/missing checks:
 * duplicate output paths (two nodes overwriting one file), illegal kind
 * edges, self-referential settings, and nodes whose source is empty where
 * the kind demands content. Returns problems instead of throwing so a
 * build can report every issue in one pass.
 */
public object CookGraphValidator {
    /**
     * Kinds each kind may depend on. A texture depending on a level is
     * always a modelling error; bundles/levels may depend on anything.
     */
    public val ALLOWED_DEPENDENCIES: Map<CookAssetKind, Set<CookAssetKind>> =
        mapOf(
            CookAssetKind.TEXTURE to setOf(CookAssetKind.DATA),
            CookAssetKind.MESH to setOf(CookAssetKind.DATA),
            CookAssetKind.MATERIAL to
                setOf(CookAssetKind.TEXTURE, CookAssetKind.DATA, CookAssetKind.SCRIPT),
            CookAssetKind.AUDIO to setOf(CookAssetKind.DATA),
            CookAssetKind.SCRIPT to setOf(CookAssetKind.DATA, CookAssetKind.SCRIPT),
            CookAssetKind.ANIMATION to setOf(CookAssetKind.MESH, CookAssetKind.DATA),
            CookAssetKind.FONT to setOf(CookAssetKind.TEXTURE, CookAssetKind.DATA),
            CookAssetKind.DATA to setOf(CookAssetKind.DATA),
            CookAssetKind.LEVEL to CookAssetKind.entries.toSet(),
            CookAssetKind.BUNDLE to CookAssetKind.entries.toSet(),
        )

    /** Validates [graph]; an empty result means the graph is cookable. */
    public fun validate(graph: CookGraph): List<GraphProblem> {
        val problems = mutableListOf<GraphProblem>()
        val outputs = mutableMapOf<String, MutableList<String>>()
        for (id in graph.nodeIds()) {
            val node = graph.node(id)
            outputs.getOrPut(node.outputPath) { mutableListOf() }.add(id)
            if (node.outputPath.isBlank()) {
                problems += GraphProblem(GraphProblemSeverity.ERROR, id, "blank output path")
            }
            if (node.sourceBytes.isEmpty() && node.kind != CookAssetKind.BUNDLE) {
                problems +=
                    GraphProblem(GraphProblemSeverity.WARNING, id, "empty source for ${node.kind}")
            }
            for ((key, value) in node.settings) {
                if (key.isBlank() || value.contains('\n')) {
                    problems +=
                        GraphProblem(
                            GraphProblemSeverity.ERROR,
                            id,
                            "malformed setting '$key'",
                        )
                }
            }
            val allowed = ALLOWED_DEPENDENCIES[node.kind].orEmpty()
            for (dependencyId in node.dependencies) {
                val dependency = graph.find(dependencyId)
                if (dependency == null) {
                    problems +=
                        GraphProblem(
                            GraphProblemSeverity.ERROR,
                            id,
                            "depends on missing node $dependencyId",
                        )
                } else if (dependency.kind !in allowed) {
                    problems +=
                        GraphProblem(
                            GraphProblemSeverity.ERROR,
                            id,
                            "${node.kind} may not depend on ${dependency.kind} ($dependencyId)",
                        )
                }
            }
        }
        for ((output, owners) in outputs.entries.sortedBy { it.key }) {
            if (owners.size > 1) {
                for (owner in owners.sorted()) {
                    problems +=
                        GraphProblem(
                            GraphProblemSeverity.ERROR,
                            owner,
                            "output '$output' also written by ${owners.filter { it != owner }.sorted()}",
                        )
                }
            }
        }
        return problems.sortedWith(
            compareBy({ it.severity }, { it.nodeId }, { it.message }),
        )
    }

    /** True when [validate] finds no ERROR problems. */
    public fun isCookable(graph: CookGraph): Boolean = validate(graph).none { it.severity == GraphProblemSeverity.ERROR }
}

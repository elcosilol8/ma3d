package dev.ma3d.content

/*
 * File-watching and rebuild-queue logic for the content pipeline, kept
 * pure: callers snapshot the project tree (path/size/mtime/hash) however
 * they like — java.nio WatchService, a polling scan, a test fixture — and
 * this layer diffs snapshots, coalesces event bursts (an editor saving a
 * texture fires several events; the cook should run once), applies ignore
 * rules, and turns the result into a prioritised rebuild queue over the
 * cook graph.
 */

/** One file in a project snapshot. [contentHash] may be 0 when unhashed. */
public data class FileSnapshotEntry(
    public val path: String,
    public val sizeBytes: Long,
    public val modifiedMillis: Long,
    public val contentHash: Long = 0L,
) {
    init {
        require(path.isNotBlank()) { "snapshot path must not be blank" }
        require(sizeBytes >= 0) { "snapshot size must be >= 0" }
    }

    /** True when [other] looks like the same content (hash wins over mtime). */
    public fun sameContentAs(other: FileSnapshotEntry): Boolean =
        if (contentHash != 0L && other.contentHash != 0L) {
            contentHash == other.contentHash && sizeBytes == other.sizeBytes
        } else {
            sizeBytes == other.sizeBytes && modifiedMillis == other.modifiedMillis
        }
}

/** What happened to one path between two snapshots. */
public enum class FileChangeKind {
    ADDED,
    MODIFIED,
    REMOVED,
}

/** One detected file change. */
public data class FileChange(
    public val path: String,
    public val kind: FileChangeKind,
    public val previous: FileSnapshotEntry? = null,
    public val current: FileSnapshotEntry? = null,
)

/** Snapshot diffing with ignore rules. */
public object SnapshotDiffer {
    /**
     * Diffs [previous] against [current], skipping paths matched by
     * [ignorePatterns] (globs, see [GlobMatcher]). Result is sorted by
     * path. A file whose mtime moved but whose hash/size are identical is
     * NOT a change (touching a file must not recook the world).
     */
    public fun diff(
        previous: List<FileSnapshotEntry>,
        current: List<FileSnapshotEntry>,
        ignorePatterns: List<String> = DEFAULT_IGNORES,
    ): List<FileChange> {
        val before = previous.associateBy { normalize(it.path) }
        val after = current.associateBy { normalize(it.path) }
        val changes = mutableListOf<FileChange>()
        for ((path, entry) in after) {
            if (isIgnored(path, ignorePatterns)) continue
            val old = before[path]
            when {
                old == null -> changes += FileChange(path, FileChangeKind.ADDED, null, entry)
                !old.sameContentAs(entry) ->
                    changes += FileChange(path, FileChangeKind.MODIFIED, old, entry)
            }
        }
        for ((path, entry) in before) {
            if (path !in after && !isIgnored(path, ignorePatterns)) {
                changes += FileChange(path, FileChangeKind.REMOVED, entry, null)
            }
        }
        return changes.sortedBy { it.path }
    }

    /** True when [path] matches any ignore glob. */
    public fun isIgnored(
        path: String,
        ignorePatterns: List<String>,
    ): Boolean {
        val normalized = normalize(path)
        return ignorePatterns.any { pattern -> GlobMatcher.matches(pattern, normalized) }
    }

    /** Forward slashes, no leading `./`. */
    public fun normalize(path: String): String = path.replace('\\', '/').removePrefix("./")

    /** Build outputs and editor droppings that never trigger a cook. */
    public val DEFAULT_IGNORES: List<String> =
        listOf(
            "build/**",
            "**/build/**",
            ".git/**",
            "**/*.tmp",
            "**/*~",
            "**/.DS_Store",
            "**/*.cooked",
            "local-maven/**",
        )
}

/**
 * Minimal glob matcher for ignore rules: `*` matches within a segment,
 * `**` across segments, `?` one non-slash character. Patterns without a
 * slash match the file name in any directory.
 */
public object GlobMatcher {
    /** True when [path] matches glob [pattern]. */
    public fun matches(
        pattern: String,
        path: String,
    ): Boolean {
        val normalizedPattern = SnapshotDiffer.normalize(pattern)
        val normalizedPath = SnapshotDiffer.normalize(path)
        if (!normalizedPattern.contains('/')) {
            return segmentMatches(normalizedPattern, normalizedPath.substringAfterLast('/'))
        }
        return pathMatches(normalizedPattern.split('/'), normalizedPath.split('/'))
    }

    private fun pathMatches(
        pattern: List<String>,
        path: List<String>,
    ): Boolean {
        if (pattern.isEmpty()) return path.isEmpty()
        val head = pattern.first()
        if (head == "**") {
            // ** consumes zero or more whole segments.
            for (skip in 0..path.size) {
                if (pathMatches(pattern.drop(1), path.drop(skip))) return true
            }
            return false
        }
        if (path.isEmpty()) return false
        return segmentMatches(head, path.first()) &&
            pathMatches(pattern.drop(1), path.drop(1))
    }

    private fun segmentMatches(
        pattern: String,
        segment: String,
    ): Boolean {
        // Classic two-pointer wildcard match with backtracking on '*'.
        var p = 0
        var s = 0
        var starIndex = -1
        var starMatch = 0
        while (s < segment.length) {
            when {
                p < pattern.length && (pattern[p] == '?' || pattern[p] == segment[s]) -> {
                    p++
                    s++
                }
                p < pattern.length && pattern[p] == '*' -> {
                    starIndex = p
                    starMatch = s
                    p++
                }
                starIndex >= 0 -> {
                    p = starIndex + 1
                    starMatch++
                    s = starMatch
                }
                else -> return false
            }
        }
        while (p < pattern.length && pattern[p] == '*') p++
        return p == pattern.length
    }
}

/** A raw watch event before coalescing. */
public data class WatchEvent(
    public val path: String,
    public val kind: FileChangeKind,
    public val atMillis: Long,
)

/**
 * Coalesces bursts of watch events: within a [quietMillis] window, repeated
 * events for one path collapse to their net effect (add+modify = add,
 * add+remove = nothing, modify+remove = remove, remove+add = modify).
 * Feed events with [offer]; [drainReady] returns the settled changes once
 * the burst has been quiet long enough. Time is caller-supplied, so tests
 * are deterministic and the editor can drive it from its frame loop.
 */
public class EventCoalescer(
    public val quietMillis: Long = 250L,
) {
    private val pending: MutableMap<String, FileChangeKind> = linkedMapOf()
    private var lastEventAt: Long = Long.MIN_VALUE

    init {
        require(quietMillis >= 0) { "quietMillis must be >= 0" }
    }

    public val pendingCount: Int
        get() = pending.size

    /** Records one event at [WatchEvent.atMillis]. */
    public fun offer(event: WatchEvent) {
        val path = SnapshotDiffer.normalize(event.path)
        lastEventAt = maxOf(lastEventAt, event.atMillis)
        val existing = pending[path]
        val merged =
            when {
                existing == null -> event.kind
                existing == FileChangeKind.ADDED && event.kind == FileChangeKind.REMOVED -> null
                existing == FileChangeKind.ADDED -> FileChangeKind.ADDED
                existing == FileChangeKind.REMOVED && event.kind == FileChangeKind.ADDED ->
                    FileChangeKind.MODIFIED
                event.kind == FileChangeKind.REMOVED -> FileChangeKind.REMOVED
                else -> FileChangeKind.MODIFIED
            }
        if (merged == null) {
            pending.remove(path)
        } else {
            pending[path] = merged
        }
    }

    /** True when the burst has been quiet for [quietMillis] at [nowMillis]. */
    public fun isSettled(nowMillis: Long): Boolean = pending.isNotEmpty() && nowMillis - lastEventAt >= quietMillis

    /**
     * Returns and clears settled changes (sorted by path), or an empty
     * list while events are still arriving. [force] drains regardless.
     */
    public fun drainReady(
        nowMillis: Long,
        force: Boolean = false,
    ): List<FileChange> {
        if (pending.isEmpty()) return emptyList()
        if (!force && !isSettled(nowMillis)) return emptyList()
        val changes =
            pending.entries
                .sortedBy { it.key }
                .map { (path, kind) -> FileChange(path, kind) }
        pending.clear()
        lastEventAt = Long.MIN_VALUE
        return changes
    }

    /** Drops pending events without emitting them. */
    public fun clear() {
        pending.clear()
        lastEventAt = Long.MIN_VALUE
    }
}

/** One queued rebuild: a cook node plus why it is queued. */
public data class RebuildTask(
    public val nodeId: String,
    public val priority: Int,
    public val reason: String,
)

/**
 * Turns file changes into a prioritised rebuild queue over a [CookGraph]:
 * changed source files map to nodes (by id or by file-name resolution),
 * dependents join through the invalidation closure, and tasks order by
 * (priority, topological position) so dependencies cook before dependents
 * while user-facing assets (levels, materials) jump the queue.
 */
public class RebuildQueue(
    public val graph: CookGraph,
) {
    private val planner: InvalidationPlanner = InvalidationPlanner(graph)

    /**
     * Builds the queue for [changes]. Removed files queue their dependents
     * (they now reference something missing) but not the removed node
     * itself. Unmapped paths are returned in the second component.
     */
    public fun fromChanges(changes: List<FileChange>): Pair<List<RebuildTask>, List<String>> {
        val resolve = ReferenceDiscovery.resolver(graph.nodeIds())
        val changedRoots = mutableSetOf<String>()
        val removedRoots = mutableSetOf<String>()
        val unmapped = mutableListOf<String>()
        for (change in changes) {
            val nodeId = resolve(change.path)
            if (nodeId == null) {
                unmapped += change.path
            } else if (change.kind == FileChangeKind.REMOVED) {
                removedRoots += nodeId
            } else {
                changedRoots += nodeId
            }
        }
        val affected = planner.affected(changedRoots).toMutableSet()
        for (removed in removedRoots) {
            affected += graph.transitiveDependents(removed)
            affected.remove(removed)
        }
        val topoIndex =
            graph.topologicalOrder().withIndex().associate { (index, id) -> id to index }
        val tasks =
            affected
                .map { nodeId ->
                    val reason =
                        when {
                            nodeId in changedRoots -> "source changed"
                            removedRoots.any { removed -> nodeId in graph.transitiveDependents(removed) } ->
                                "dependency removed"
                            else -> planner.explainText(nodeId, changedRoots)
                        }
                    RebuildTask(nodeId, priorityOf(graph.node(nodeId).kind), reason)
                }.sortedWith(
                    compareByDescending<RebuildTask> { it.priority }
                        .thenBy { topoIndex[it.nodeId] ?: Int.MAX_VALUE }
                        .thenBy { it.nodeId },
                )
        return tasks to unmapped.sorted()
    }

    /** Queue priority by kind: what the user is looking at cooks first. */
    public fun priorityOf(kind: CookAssetKind): Int =
        when (kind) {
            CookAssetKind.LEVEL -> 100
            CookAssetKind.MATERIAL -> 80
            CookAssetKind.MESH -> 70
            CookAssetKind.TEXTURE -> 60
            CookAssetKind.ANIMATION -> 50
            CookAssetKind.SCRIPT -> 50
            CookAssetKind.AUDIO -> 40
            CookAssetKind.FONT -> 30
            CookAssetKind.DATA -> 20
            CookAssetKind.BUNDLE -> 10
        }
}

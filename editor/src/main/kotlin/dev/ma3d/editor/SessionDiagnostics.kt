package dev.ma3d.editor

import dev.ma3d.core.SceneNode
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/*
 * Session diagnostics (wave 8): every number in the Diagnostics panel is
 * derived from the live [EditorSession] — hierarchy, selection, scripts,
 * undo history and the component store — at the moment the panel asks.
 * Nothing is seeded, sampled or invented: an empty scene reports zeroes
 * and an empty issue list, and the health score is a deterministic
 * function of the issues actually found, with the rule table below so a
 * user can always see *why* points were deducted.
 *
 * The snapshot/diff pair exists for the "what changed since I saved /
 * since play started" question: capture a [SessionSnapshot], keep
 * editing, and [SessionDiagnostics.diff] names the nodes that were
 * added, removed, moved or re-componented by path. Paths (not object
 * identity) are the key, so the diff survives play-stop restore, where
 * the session deliberately replaces every node instance.
 */

/** Severity of one [DiagnosticIssue]; drives colour and score deduction. */
public enum class DiagnosticSeverity(
    public val scoreCost: Int,
) {
    ERROR(12),
    WARNING(4),
    INFO(1),
}

/**
 * One finding about the open session. [code] is stable for tooling,
 * [messageKey] resolves through [StudioStrings] so the panel renders it
 * in the active locale, and [args] carries the measured values.
 */
public data class DiagnosticIssue(
    public val severity: DiagnosticSeverity,
    public val code: String,
    public val messageKey: String,
    public val args: Map<String, Any> = emptyMap(),
    public val nodePath: String? = null,
) {
    /** Localised one-line rendering, e.g. for the console or a report. */
    public fun message(locale: StudioLocale): String = StudioStrings.text(locale, messageKey, args)
}

/** Axis-aligned bounds over world positions, with the derived extents. */
public data class SceneBounds(
    public val min: Vec3,
    public val max: Vec3,
    public val pointCount: Int,
) {
    public val size: Vec3 get() = max - min
    public val center: Vec3 get() = (min + max) * 0.5f
    public val diagonal: Float get() = size.length()
    public val volume: Float get() = size.x * size.y * size.z

    /** True when [point] lies inside (inclusive) on every axis. */
    public fun contains(point: Vec3): Boolean =
        point.x >= min.x &&
            point.x <= max.x &&
            point.y >= min.y &&
            point.y <= max.y &&
            point.z >= min.z &&
            point.z <= max.z

    /** Bounds grown to include [point]; identity when already inside. */
    public fun expandedTo(point: Vec3): SceneBounds =
        SceneBounds(
            Vec3(minOf(min.x, point.x), minOf(min.y, point.y), minOf(min.z, point.z)),
            Vec3(maxOf(max.x, point.x), maxOf(max.y, point.y), maxOf(max.z, point.z)),
            pointCount + 1,
        )

    public companion object {
        /** Bounds over [points], or null when the list is empty. */
        public fun of(points: List<Vec3>): SceneBounds? {
            if (points.isEmpty()) return null
            var bounds = SceneBounds(points.first(), points.first(), 1)
            for (point in points.drop(1)) bounds = bounds.expandedTo(point)
            return bounds
        }
    }
}

/** Per-node measurements used by the "largest / deepest" rankings. */
public data class NodeStat(
    public val path: String,
    /** Child-index route from the root; unique even for duplicate names. */
    public val indexPath: List<Int> = emptyList(),
    public val name: String,
    public val depth: Int,
    public val childCount: Int,
    public val subtreeCount: Int,
    public val worldPosition: Vec3,
    public val componentCount: Int,
    public val hasEntity: Boolean,
)

/** Selection measurements: what the inspector multi-edit would touch. */
public data class SelectionStat(
    public val count: Int,
    public val primaryPath: String?,
    public val bounds: SceneBounds?,
    public val centroid: Vec3?,
    public val spread: Float,
    public val includesRoot: Boolean,
    public val ancestorRelatedPairs: Int,
    public val commonComponentNames: List<String>,
)

/** Open-script measurements (dirty documents block a clean close). */
public data class ScriptStat(
    public val path: String,
    public val lineCount: Int,
    public val charCount: Int,
    public val isDirty: Boolean,
    public val changeCount: Int,
)

/**
 * Full measured picture of one session at one instant. Produced by
 * [SessionDiagnostics.snapshot]; compared by [SessionDiagnostics.diff];
 * rendered by the GUI panel and by [SessionDiagnostics.report].
 */
public data class SessionSnapshot(
    public val projectName: String,
    public val sceneName: String,
    public val playState: PlayState,
    public val isDirty: Boolean,
    public val nodeCount: Int,
    public val leafCount: Int,
    public val maxDepth: Int,
    public val depthHistogram: Map<Int, Int>,
    public val widestNodePath: String?,
    public val widestChildCount: Int,
    public val duplicateNames: Map<String, Int>,
    public val entityNodeCount: Int,
    public val componentNodeCount: Int,
    public val totalComponents: Int,
    public val componentsByName: Map<String, Int>,
    public val bounds: SceneBounds?,
    public val selection: SelectionStat,
    public val scripts: List<ScriptStat>,
    public val undoDepth: Int,
    public val redoDepth: Int,
    public val nextUndoLabel: String?,
    public val issues: List<DiagnosticIssue>,
    public val nodes: List<NodeStat>,
) {
    /** 100 minus the summed issue costs, floored at zero. */
    public val healthScore: Int
        get() = max(0, 100 - issues.sumOf { it.severity.scoreCost })

    public val errorCount: Int get() = issues.count { it.severity == DiagnosticSeverity.ERROR }
    public val warningCount: Int get() = issues.count { it.severity == DiagnosticSeverity.WARNING }
    public val dirtyScriptCount: Int get() = scripts.count { it.isDirty }

    /** Nodes at [depth], in hierarchy order. */
    public fun nodesAtDepth(depth: Int): List<NodeStat> = nodes.filter { it.depth == depth }

    /** Largest subtrees first (the usual "where did my nodes go" answer). */
    public fun largestSubtrees(limit: Int = 8): List<NodeStat> =
        nodes.sortedWith(compareByDescending<NodeStat> { it.subtreeCount }.thenBy { it.path }).take(limit)

    /** Deepest nodes first, ties broken by path for determinism. */
    public fun deepestNodes(limit: Int = 8): List<NodeStat> =
        nodes.sortedWith(compareByDescending<NodeStat> { it.depth }.thenBy { it.path }).take(limit)

    /** Ranked name/path search over the measured nodes (exact > prefix > contains). */
    public fun searchNodes(
        query: String,
        limit: Int = 20,
    ): List<NodeStat> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return emptyList()

        fun rank(node: NodeStat): Int =
            when {
                node.name.lowercase() == needle -> 0
                node.name.lowercase().startsWith(needle) -> 1
                node.path.lowercase().contains(needle) -> 2
                else -> 3
            }
        return nodes
            .filter { rank(it) < 3 }
            .sortedWith(compareBy<NodeStat> { rank(it) }.thenBy { it.depth }.thenBy { it.path })
            .take(limit)
    }
}

/** One node whose measured state changed between two snapshots. */
public data class NodeChange(
    public val path: String,
    public val movedBy: Float,
    public val componentDelta: Int,
    public val childDelta: Int,
)

/** Difference between two [SessionSnapshot]s, keyed by node path. */
public data class SnapshotDiff(
    public val addedPaths: List<String>,
    public val removedPaths: List<String>,
    public val changed: List<NodeChange>,
    public val nodeDelta: Int,
    public val componentDelta: Int,
    public val healthDelta: Int,
) {
    public val isEmpty: Boolean
        get() = addedPaths.isEmpty() && removedPaths.isEmpty() && changed.isEmpty()

    /** One-line localised summary for the status bar. */
    public fun summary(locale: StudioLocale): String =
        StudioStrings.text(
            locale,
            "diag.diffSummary",
            mapOf(
                "added" to addedPaths.size,
                "removed" to removedPaths.size,
                "changed" to changed.size,
            ),
        )
}

/**
 * Thresholds for the diagnostic rules. Defaults are deliberately
 * conservative (only genuinely suspicious values warn); projects with
 * legitimately huge worlds raise [farFromOrigin] instead of disabling
 * the panel.
 */
public data class DiagnosticThresholds(
    public val farFromOrigin: Float = 10_000f,
    public val hugeScale: Float = 1_000f,
    public val tinyScale: Float = 0.0001f,
    public val deepHierarchy: Int = 24,
    public val wideNode: Int = 256,
    public val largeSceneNodes: Int = 20_000,
) {
    init {
        require(farFromOrigin > 0f) { "farFromOrigin must be positive" }
        require(hugeScale > 1f) { "hugeScale must exceed 1" }
        require(tinyScale > 0f && tinyScale < 1f) { "tinyScale must be within (0, 1)" }
        require(deepHierarchy >= 1 && wideNode >= 1 && largeSceneNodes >= 1) {
            "count thresholds must be positive"
        }
    }
}

/** Snapshot, diff and report production over a live [EditorSession]. */
@Suppress("TooManyFunctions") // one cohesive measurement facade
public object SessionDiagnostics {
    /**
     * Measures [session] now. [store] may be null (headless tools that
     * never attached components); component numbers then read zero
     * instead of failing.
     */
    public fun snapshot(
        session: EditorSession,
        store: EntityComponentStore? = null,
        thresholds: DiagnosticThresholds = DiagnosticThresholds(),
    ): SessionSnapshot {
        val hierarchy = session.hierarchy()
        val subtreeCounts = subtreeCounts(session.scene.root)
        val nodes =
            hierarchy.map { entry ->
                NodeStat(
                    path = entry.path,
                    indexPath = entry.indexPath,
                    name = entry.node.name,
                    depth = entry.depth,
                    childCount = entry.node.children.size,
                    subtreeCount = subtreeCounts[entry.node] ?: 1,
                    worldPosition = entry.node.worldPosition(),
                    componentCount = store?.componentsOf(entry.node)?.size ?: 0,
                    hasEntity = entry.node.entity != null,
                )
            }
        val componentsByName = sortedMapOf<String, Int>()
        var componentNodeCount = 0
        if (store != null) {
            for (entry in hierarchy) {
                val components = store.componentsOf(entry.node)
                if (components.isNotEmpty()) componentNodeCount++
                for (component in components) {
                    componentsByName[component.name] = (componentsByName[component.name] ?: 0) + 1
                }
            }
        }
        val widest = nodes.maxWithOrNull(compareBy<NodeStat> { it.childCount }.thenBy { it.path })
        val scripts =
            session.scriptPaths().mapNotNull { path ->
                session.script(path)?.let { document ->
                    ScriptStat(
                        path = path,
                        lineCount = if (document.text.isEmpty()) 0 else document.text.count { it == '\n' } + 1,
                        charCount = document.text.length,
                        isDirty = document.isDirty,
                        changeCount = document.changeCount,
                    )
                }
            }
        val issues = diagnose(session, hierarchy, nodes, store, thresholds)
        return SessionSnapshot(
            projectName = session.projectName,
            sceneName = session.scene.name,
            playState = session.playState,
            isDirty = session.isSceneDirty(),
            nodeCount = nodes.size,
            leafCount = nodes.count { it.childCount == 0 },
            maxDepth = nodes.maxOfOrNull { it.depth } ?: 0,
            depthHistogram = nodes.groupingBy { it.depth }.eachCount().toSortedMap(),
            widestNodePath = widest?.takeIf { it.childCount > 0 }?.path,
            widestChildCount = widest?.childCount ?: 0,
            duplicateNames =
                nodes
                    .groupingBy { it.name }
                    .eachCount()
                    .filterValues { it > 1 }
                    .toSortedMap(),
            entityNodeCount = nodes.count { it.hasEntity },
            componentNodeCount = componentNodeCount,
            totalComponents = componentsByName.values.sum(),
            componentsByName = componentsByName,
            bounds = SceneBounds.of(nodes.map { it.worldPosition }),
            selection = selectionStat(session, hierarchy, store),
            scripts = scripts,
            undoDepth = session.commands.undoDepth,
            redoDepth = session.commands.redoDepth,
            nextUndoLabel = session.commands.historyLabels().lastOrNull(),
            issues = issues,
            nodes = nodes,
        )
    }

    private fun subtreeCounts(root: SceneNode): Map<SceneNode, Int> {
        val counts = HashMap<SceneNode, Int>()

        fun visit(node: SceneNode): Int {
            var total = 1
            for (child in node.children) total += visit(child)
            counts[node] = total
            return total
        }
        visit(root)
        return counts
    }

    private fun selectionStat(
        session: EditorSession,
        hierarchy: List<HierarchyEntry>,
        store: EntityComponentStore?,
    ): SelectionStat {
        val selection = session.selection
        val pathByNode = hierarchy.associate { it.node to it.path }
        val positions = selection.map { it.worldPosition() }
        val centroid =
            if (positions.isEmpty()) {
                null
            } else {
                positions.fold(Vec3.ZERO) { acc, point -> acc + point } * (1f / positions.size)
            }
        val spread =
            if (centroid == null || positions.size < 2) {
                0f
            } else {
                sqrt(
                    positions.sumOf { point ->
                        val d = point - centroid
                        (d.x * d.x + d.y * d.y + d.z * d.z).toDouble()
                    } / positions.size,
                ).toFloat()
            }
        var relatedPairs = 0
        for (i in selection.indices) {
            for (j in selection.indices) {
                if (i != j && selection[i].isAncestorOf(selection[j])) relatedPairs++
            }
        }
        val common =
            if (store == null || selection.isEmpty()) {
                emptyList()
            } else {
                selection
                    .map { node -> store.componentsOf(node).map { it.name }.toSet() }
                    .reduce { acc, names -> acc intersect names }
                    .sorted()
            }
        return SelectionStat(
            count = selection.size,
            primaryPath = session.primarySelection?.let { pathByNode[it] },
            bounds = SceneBounds.of(positions),
            centroid = centroid,
            spread = spread,
            includesRoot = selection.any { it === session.scene.root },
            ancestorRelatedPairs = relatedPairs,
            commonComponentNames = common,
        )
    }

    private fun issue(
        severity: DiagnosticSeverity,
        code: String,
        args: Map<String, Any> = emptyMap(),
        nodePath: String? = null,
    ): DiagnosticIssue = DiagnosticIssue(severity, code, "diag.issue." + code.substringAfter('.'), args, nodePath)

    private fun diagnose(
        session: EditorSession,
        hierarchy: List<HierarchyEntry>,
        nodes: List<NodeStat>,
        store: EntityComponentStore?,
        thresholds: DiagnosticThresholds,
    ): List<DiagnosticIssue> {
        val issues = mutableListOf<DiagnosticIssue>()
        if (nodes.size > thresholds.largeSceneNodes) {
            issues += issue(DiagnosticSeverity.WARNING, "scene.largeScene", mapOf("count" to nodes.size))
        }
        val duplicates = nodes.groupingBy { it.name }.eachCount().filterValues { it > 1 }
        for ((name, count) in duplicates.toSortedMap()) {
            issues +=
                issue(
                    DiagnosticSeverity.INFO,
                    "node.duplicateName",
                    mapOf("name" to name, "count" to count),
                )
        }
        for (entry in hierarchy) {
            issues += nodeIssues(entry, thresholds)
        }
        if (store != null) {
            issues += componentIssues(hierarchy, store)
        }
        for (path in session.scriptPaths()) {
            val document = session.script(path) ?: continue
            if (document.isDirty) {
                issues += issue(DiagnosticSeverity.INFO, "script.dirtyScript", mapOf("path" to path))
            }
        }
        if (session.isSceneDirty()) {
            issues +=
                issue(
                    DiagnosticSeverity.INFO,
                    "scene.dirtyScene",
                    mapOf("scene" to session.scene.name),
                )
        }
        return issues.sortedWith(
            compareBy<DiagnosticIssue> { it.severity.ordinal }.thenBy { it.code }.thenBy { it.nodePath ?: "" },
        )
    }

    /** Transform/hierarchy rules for one node. */
    private fun nodeIssues(
        entry: HierarchyEntry,
        thresholds: DiagnosticThresholds,
    ): List<DiagnosticIssue> {
        val node = entry.node
        val transform = node.localTransform
        if (!transform.isFinite()) {
            return listOf(
                issue(
                    DiagnosticSeverity.ERROR,
                    "transform.nonFinite",
                    mapOf("path" to entry.path),
                    entry.path,
                ),
            )
        }
        val issues = mutableListOf<DiagnosticIssue>()
        val scale = transform.scale
        val axes = listOf(scale.x, scale.y, scale.z)
        when {
            axes.any { it == 0f } ->
                issues +=
                    issue(
                        DiagnosticSeverity.ERROR,
                        "transform.zeroScale",
                        mapOf("path" to entry.path),
                        entry.path,
                    )
            axes.any { abs(it) < thresholds.tinyScale } ->
                issues +=
                    issue(
                        DiagnosticSeverity.WARNING,
                        "transform.tinyScale",
                        mapOf("path" to entry.path),
                        entry.path,
                    )
        }
        if (axes.any { abs(it) > thresholds.hugeScale }) {
            issues +=
                issue(
                    DiagnosticSeverity.WARNING,
                    "transform.hugeScale",
                    mapOf("path" to entry.path),
                    entry.path,
                )
        }
        if (axes.any { it < 0f }) {
            issues +=
                issue(
                    DiagnosticSeverity.INFO,
                    "transform.negativeScale",
                    mapOf("path" to entry.path),
                    entry.path,
                )
        }
        val distance = node.worldPosition().length()
        if (distance > thresholds.farFromOrigin) {
            issues +=
                issue(
                    DiagnosticSeverity.WARNING,
                    "transform.farFromOrigin",
                    mapOf("path" to entry.path, "distance" to distance.toInt()),
                    entry.path,
                )
        }
        if (entry.depth > thresholds.deepHierarchy) {
            issues +=
                issue(
                    DiagnosticSeverity.WARNING,
                    "hierarchy.deepHierarchy",
                    mapOf("path" to entry.path, "depth" to entry.depth),
                    entry.path,
                )
        }
        if (node.children.size > thresholds.wideNode) {
            issues +=
                issue(
                    DiagnosticSeverity.WARNING,
                    "hierarchy.wideNode",
                    mapOf("path" to entry.path, "count" to node.children.size),
                    entry.path,
                )
        }
        return issues
    }

    /** Orphaned/unknown component rules over the live store. */
    private fun componentIssues(
        hierarchy: List<HierarchyEntry>,
        store: EntityComponentStore,
    ): List<DiagnosticIssue> {
        val issues = mutableListOf<DiagnosticIssue>()
        val alive = hierarchy.map { it.node }.toSet()
        // The store keys components by node identity; nodes that left
        // the scene (delete, play-stop) leave orphans the panel can
        // offer to prune instead of silently leaking.
        val orphanNodes = store.nodeCount() - alive.count { store.componentsOf(it).isNotEmpty() }
        if (orphanNodes > 0) {
            issues +=
                issue(
                    DiagnosticSeverity.WARNING,
                    "components.orphanedComponents",
                    mapOf("count" to orphanNodes),
                )
        }
        for (entry in hierarchy) {
            for (component in store.componentsOf(entry.node)) {
                if (ComponentSchemas.byName(component.name) == null) {
                    issues +=
                        issue(
                            DiagnosticSeverity.ERROR,
                            "components.unknownComponent",
                            mapOf("path" to entry.path, "name" to component.name),
                            entry.path,
                        )
                }
            }
        }
        return issues
    }

    private val indexPathComparator: Comparator<List<Int>> =
        Comparator { a, b ->
            val shared = minOf(a.size, b.size)
            var result = 0
            for (i in 0 until shared) {
                if (a[i] != b[i]) {
                    result = a[i].compareTo(b[i])
                    break
                }
            }
            if (result != 0) result else a.size.compareTo(b.size)
        }

    /** Index-path-keyed difference; [before] is the older snapshot. */
    public fun diff(
        before: SessionSnapshot,
        after: SessionSnapshot,
    ): SnapshotDiff {
        // Keyed by index path, not name path: duplicate sibling names
        // share a name path but never an index route.
        val beforeByKey = before.nodes.associateBy { it.indexPath }
        val afterByKey = after.nodes.associateBy { it.indexPath }
        val added =
            (afterByKey.keys - beforeByKey.keys)
                .map { afterByKey.getValue(it).path }
                .sorted()
        val removed =
            (beforeByKey.keys - afterByKey.keys)
                .map { beforeByKey.getValue(it).path }
                .sorted()
        val changed = mutableListOf<NodeChange>()
        for (key in (beforeByKey.keys intersect afterByKey.keys).sortedWith(indexPathComparator)) {
            val old = beforeByKey.getValue(key)
            val new = afterByKey.getValue(key)
            val path = new.path
            val movedBy = old.worldPosition.distanceTo(new.worldPosition)
            val componentDelta = new.componentCount - old.componentCount
            val childDelta = new.childCount - old.childCount
            if (movedBy > 1e-4f || componentDelta != 0 || childDelta != 0) {
                changed += NodeChange(path, movedBy, componentDelta, childDelta)
            }
        }
        return SnapshotDiff(
            addedPaths = added,
            removedPaths = removed,
            changed = changed,
            nodeDelta = after.nodeCount - before.nodeCount,
            componentDelta = after.totalComponents - before.totalComponents,
            healthDelta = after.healthScore - before.healthScore,
        )
    }

    /**
     * Markdown report of [snapshot] in [locale] — the text the panel's
     * "Copy report" button puts on the clipboard and bug reports paste.
     * Numbers come from the snapshot only; nothing is re-measured here.
     */
    public fun report(
        snapshot: SessionSnapshot,
        locale: StudioLocale,
    ): String {
        fun text(
            key: String,
            args: Map<String, Any> = emptyMap(),
        ): String = StudioStrings.text(locale, key, args)
        val out = StringBuilder()
        out.appendLine("# ${text("diag.reportTitle", mapOf("scene" to snapshot.sceneName))}")
        out.appendLine()
        out.appendLine("- ${text("diag.project")}: ${snapshot.projectName}")
        out.appendLine("- ${text("diag.health")}: ${snapshot.healthScore}/100")
        out.appendLine("- ${text("diag.nodes")}: ${snapshot.nodeCount} (${text("diag.leaves")}: ${snapshot.leafCount})")
        out.appendLine("- ${text("diag.maxDepth")}: ${snapshot.maxDepth}")
        out.appendLine("- ${text("diag.components")}: ${snapshot.totalComponents}")
        out.appendLine("- ${text("diag.selection")}: ${snapshot.selection.count}")
        out.appendLine("- ${text("diag.undo")}: ${snapshot.undoDepth} / ${text("diag.redo")}: ${snapshot.redoDepth}")
        snapshot.bounds?.let { bounds ->
            out.appendLine("- ${text("diag.bounds")}: ${formatVec(bounds.size)}")
        }
        out.appendLine()
        out.appendLine("## ${text("diag.issues")} (${snapshot.issues.size})")
        if (snapshot.issues.isEmpty()) {
            out.appendLine(text("diag.noIssues"))
        } else {
            for (issue in snapshot.issues) {
                out.appendLine("- [${issue.severity}] ${issue.message(locale)}")
            }
        }
        out.appendLine()
        out.appendLine("## ${text("diag.largestSubtrees")}")
        for (node in snapshot.largestSubtrees()) {
            out.appendLine("- ${node.path}: ${node.subtreeCount}")
        }
        if (snapshot.componentsByName.isNotEmpty()) {
            out.appendLine()
            out.appendLine("## ${text("diag.components")}")
            for ((name, count) in snapshot.componentsByName) {
                out.appendLine("- $name: $count")
            }
        }
        return out.toString()
    }

    /** Compact JSON of the headline numbers (CI artefacts, telemetry-free). */
    public fun toJson(snapshot: SessionSnapshot): String {
        val issues =
            snapshot.issues.joinToString(",") { issue ->
                "{\"severity\":\"${issue.severity}\",\"code\":\"${issue.code}\"}"
            }
        return "{" +
            "\"scene\":\"${escapeJson(snapshot.sceneName)}\"," +
            "\"nodes\":${snapshot.nodeCount}," +
            "\"leaves\":${snapshot.leafCount}," +
            "\"maxDepth\":${snapshot.maxDepth}," +
            "\"components\":${snapshot.totalComponents}," +
            "\"health\":${snapshot.healthScore}," +
            "\"dirty\":${snapshot.isDirty}," +
            "\"issues\":[$issues]}"
    }

    private fun formatVec(vec: Vec3): String = "(${trim(vec.x)}, ${trim(vec.y)}, ${trim(vec.z)})"

    private fun trim(value: Float): String = if (value == value.toInt().toFloat()) value.toInt().toString() else "%.2f".format(value)

    private fun escapeJson(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")
}

package dev.ma3d.editor

/*
 * Asset insights (wave 8): the numbers behind the Assets panel footer,
 * computed from the live [AssetStudioSession] set on every ask.
 *
 * Wave 7 bound the panel to the real session (query, dependencies,
 * import settings, rename/delete planning). This layer answers the
 * project-level questions: where do the bytes live, which assets are
 * duplicated by content, which are orphaned or broken through a chain,
 * how deep the dependency graph runs, and in what order a reimport must
 * run so dependents never cook against stale dependencies.
 *
 * Orphan rule, stated plainly: an asset nothing references is only an
 * orphan candidate when it is not an entry point. Scenes, scripts and
 * prefabs are entry points by kind (the game loads them by name), so
 * they are never flagged; a texture nothing references is.
 */

/** Byte/count rollup for one group (kind, folder or extension). */
public data class AssetGroupStat(
    public val group: String,
    public val count: Int,
    public val totalBytes: Long,
    public val dirtyCount: Int,
    public val brokenCount: Int,
) {
    public fun shareOf(totalBytes: Long): Double = if (totalBytes == 0L) 0.0 else this.totalBytes.toDouble() / totalBytes
}

/** Assets sharing one content hash: byte-identical duplicates. */
public data class DuplicateGroup(
    public val contentHash: String,
    public val paths: List<String>,
    public val sizeBytesEach: Long,
) {
    /** Bytes recoverable by keeping one copy and referencing it. */
    public val wastedBytes: Long get() = sizeBytesEach * (paths.size - 1)
}

/** Per-asset dependency measurements. */
public data class AssetDependencyStat(
    public val path: String,
    public val directDependencies: Int,
    public val transitiveDependencies: Int,
    public val directDependents: Int,
    public val transitiveDependents: Int,
    public val depth: Int,
    public val missingDependencies: List<String>,
) {
    public val isBroken: Boolean get() = missingDependencies.isNotEmpty()
    public val isEntryPoint: Boolean get() = directDependents == 0
}

/** One asset-health finding, localised like [DiagnosticIssue]. */
public data class AssetIssue(
    public val severity: DiagnosticSeverity,
    public val code: String,
    public val messageKey: String,
    public val args: Map<String, Any> = emptyMap(),
    public val path: String? = null,
) {
    public fun message(locale: StudioLocale): String = StudioStrings.text(locale, messageKey, args)
}

/** Full measured picture of the asset set at one instant. */
public data class AssetInsightsReport(
    public val totalAssets: Int,
    public val totalBytes: Long,
    public val byKind: List<AssetGroupStat>,
    public val byFolder: List<AssetGroupStat>,
    public val byExtension: List<AssetGroupStat>,
    public val largest: List<SourceAsset>,
    public val duplicates: List<DuplicateGroup>,
    public val wastedDuplicateBytes: Long,
    public val orphans: List<SourceAsset>,
    public val broken: List<AssetDependencyStat>,
    public val dependencyStats: List<AssetDependencyStat>,
    public val maxDependencyDepth: Int,
    public val cycle: List<String>?,
    public val dirtyCount: Int,
    public val neverImportedCount: Int,
    public val reimportOrder: List<String>,
    public val issues: List<AssetIssue>,
) {
    public val healthScore: Int
        get() = maxOf(0, 100 - issues.sumOf { it.severity.scoreCost })

    /** Most-referenced assets first (the ones a rename hurts most). */
    public fun mostReferenced(limit: Int = 8): List<AssetDependencyStat> =
        dependencyStats
            .sortedWith(
                compareByDescending<AssetDependencyStat> { it.transitiveDependents }
                    .thenBy { it.path },
            ).take(limit)

    /** Deepest dependency chains first. */
    public fun deepestChains(limit: Int = 8): List<AssetDependencyStat> =
        dependencyStats
            .sortedWith(compareByDescending<AssetDependencyStat> { it.depth }.thenBy { it.path })
            .take(limit)
}

/** Pure insight computation over an asset list / live session. */
@Suppress("TooManyFunctions") // one measurement surface over the asset set
public object AssetInsights {
    /** Kinds the game loads by name; never orphan candidates. */
    public val entryPointKinds: Set<AssetKind> =
        setOf(AssetKind.SCENE, AssetKind.SCRIPT, AssetKind.PREFAB)

    /** Analyses the live session set (selection/query do not narrow it). */
    public fun analyse(session: AssetStudioSession): AssetInsightsReport = analyse(session.allAssets())

    /** Analyses [assets] as a set; duplicate paths keep the last entry. */
    public fun analyse(assets: List<SourceAsset>): AssetInsightsReport {
        val byPath = assets.associateBy { it.path }
        val unique = byPath.values.sortedBy { it.path }
        val graph = AssetDependencyGraph(unique)
        val missing = graph.missingDependencies()
        val stats =
            unique.map { asset ->
                AssetDependencyStat(
                    path = asset.path,
                    directDependencies = graph.dependenciesOf(asset.path).size,
                    transitiveDependencies = graph.transitiveDependencies(asset.path).size,
                    directDependents = graph.dependentsOf(asset.path).size,
                    transitiveDependents = graph.transitiveDependents(asset.path).size,
                    depth = dependencyDepth(asset.path, graph, mutableMapOf(), mutableSetOf()),
                    missingDependencies = missing[asset.path] ?: emptyList(),
                )
            }
        val duplicates = duplicateGroups(unique)
        val orphans =
            unique.filter { asset ->
                asset.kind !in entryPointKinds && graph.dependentsOf(asset.path).isEmpty()
            }
        val broken = stats.filter { it.isBroken }
        val cycle = graph.findCycle()
        val issues = issues(unique, duplicates, orphans, broken, cycle)
        return AssetInsightsReport(
            totalAssets = unique.size,
            totalBytes = unique.sumOf { it.sizeBytes },
            byKind = groupStats(unique, missing) { it.kind.name },
            byFolder = groupStats(unique, missing) { it.path.substringBeforeLast('/', "") },
            byExtension =
                groupStats(unique, missing) {
                    it.path
                        .substringAfterLast('.', "")
                        .lowercase()
                        .ifEmpty { "(none)" }
                },
            largest =
                unique
                    .sortedWith(compareByDescending<SourceAsset> { it.sizeBytes }.thenBy { it.path })
                    .take(10),
            duplicates = duplicates,
            wastedDuplicateBytes = duplicates.sumOf { it.wastedBytes },
            orphans = orphans,
            broken = broken,
            dependencyStats = stats,
            maxDependencyDepth = stats.maxOfOrNull { it.depth } ?: 0,
            cycle = cycle,
            dirtyCount = unique.count { it.isDirty },
            neverImportedCount = unique.count { it.lastImportedFingerprint == null },
            reimportOrder = reimportOrder(unique, graph),
            issues = issues,
        )
    }

    private fun groupStats(
        assets: List<SourceAsset>,
        missing: Map<String, List<String>>,
        groupOf: (SourceAsset) -> String,
    ): List<AssetGroupStat> =
        assets
            .groupBy(groupOf)
            .entries
            .map { (group, members) ->
                AssetGroupStat(
                    group = group,
                    count = members.size,
                    totalBytes = members.sumOf { it.sizeBytes },
                    dirtyCount = members.count { it.isDirty },
                    brokenCount = members.count { it.path in missing },
                )
            }.sortedWith(compareByDescending<AssetGroupStat> { it.totalBytes }.thenBy { it.group })

    /** Content-hash duplicate groups with at least two members. */
    public fun duplicateGroups(assets: List<SourceAsset>): List<DuplicateGroup> =
        assets
            .filter { it.contentHash.isNotBlank() }
            .groupBy { it.contentHash }
            .entries
            .filter { it.value.size > 1 }
            .map { (hash, members) ->
                DuplicateGroup(
                    contentHash = hash,
                    paths = members.map { it.path }.sorted(),
                    sizeBytesEach = members.maxOf { it.sizeBytes },
                )
            }.sortedWith(compareByDescending<DuplicateGroup> { it.wastedBytes }.thenBy { it.contentHash })

    /**
     * Longest dependency chain under [path] (0 = no dependencies).
     * Cycles contribute 0 for the back-edge instead of recursing forever;
     * the cycle itself is reported separately by [analyse].
     */
    public fun dependencyDepth(
        path: String,
        graph: AssetDependencyGraph,
    ): Int = dependencyDepth(path, graph, mutableMapOf(), mutableSetOf())

    private fun dependencyDepth(
        path: String,
        graph: AssetDependencyGraph,
        memo: MutableMap<String, Int>,
        visiting: MutableSet<String>,
    ): Int {
        memo[path]?.let { return it }
        if (!visiting.add(path)) return 0
        val dependencies = graph.dependenciesOf(path)
        val depth =
            if (dependencies.isEmpty()) {
                0
            } else {
                1 + dependencies.maxOf { dependencyDepth(it, graph, memo, visiting) }
            }
        visiting.remove(path)
        memo[path] = depth
        return depth
    }

    /**
     * Dirty assets plus everything that transitively depends on them,
     * ordered dependencies-first so a reimport never cooks a dependent
     * against a stale dependency. Clean, unaffected assets are excluded.
     */
    public fun reimportOrder(
        assets: List<SourceAsset>,
        graph: AssetDependencyGraph = AssetDependencyGraph(assets),
    ): List<String> {
        val byPath = assets.associateBy { it.path }
        val affected = LinkedHashSet<String>()
        for (asset in assets) {
            if (asset.isDirty) {
                affected += asset.path
                affected += graph.transitiveDependents(asset.path)
            }
        }
        val ordered = mutableListOf<String>()
        val visited = mutableSetOf<String>()

        fun visit(path: String) {
            if (path !in affected || !visited.add(path)) return
            for (dependency in graph.dependenciesOf(path)) visit(dependency)
            ordered += path
        }
        // Deterministic entry order: shallowest chains first, then path.
        for (path in affected.sorted()) visit(path)
        return ordered.filter { it in byPath }
    }

    /**
     * Impact of renaming [path] to [newPath] without touching anything:
     * dependents that would need reference updates, and whether the
     * target already exists or the kind would change by extension.
     */
    public fun renameImpact(
        assets: List<SourceAsset>,
        path: String,
        newPath: String,
    ): RenameImpact {
        val byPath = assets.associateBy { it.path }
        val asset = byPath[path]
        val graph = AssetDependencyGraph(assets)
        val problems = mutableListOf<String>()
        if (asset == null) problems += "missing"
        if (newPath.isBlank()) problems += "blank"
        if (newPath in byPath && newPath != path) problems += "exists"
        if (asset != null && AssetKind.fromExtension(newPath) != asset.kind) {
            problems += "kindChange"
        }
        return RenameImpact(
            fromPath = path,
            toPath = newPath,
            dependentPaths = graph.transitiveDependents(path).sorted(),
            directDependentPaths = graph.dependentsOf(path).sorted(),
            problems = problems,
        )
    }

    /** Facet counts for the filter bar, over the *visible* subset. */
    public fun facets(visible: List<SourceAsset>): Map<AssetKind, Int> =
        visible.groupingBy { it.kind }.eachCount().toSortedMap(compareBy { it.ordinal })

    /** Human byte size, binary units, one decimal past KB. */
    public fun formatBytes(bytes: Long): String =
        when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
            bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
            else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
        }

    private fun issues(
        assets: List<SourceAsset>,
        duplicates: List<DuplicateGroup>,
        orphans: List<SourceAsset>,
        broken: List<AssetDependencyStat>,
        cycle: List<String>?,
    ): List<AssetIssue> {
        val issues = mutableListOf<AssetIssue>()
        for (stat in broken) {
            issues +=
                AssetIssue(
                    DiagnosticSeverity.ERROR,
                    "asset.broken",
                    "assetsDeep.issue.broken",
                    mapOf("path" to stat.path, "count" to stat.missingDependencies.size),
                    stat.path,
                )
        }
        if (cycle != null) {
            issues +=
                AssetIssue(
                    DiagnosticSeverity.ERROR,
                    "asset.cycle",
                    "assetsDeep.issue.cycle",
                    mapOf("path" to cycle.joinToString(" -> ")),
                )
        }
        for (group in duplicates) {
            issues +=
                AssetIssue(
                    DiagnosticSeverity.WARNING,
                    "asset.duplicate",
                    "assetsDeep.issue.duplicate",
                    mapOf(
                        "count" to group.paths.size,
                        "bytes" to formatBytes(group.wastedBytes),
                    ),
                    group.paths.first(),
                )
        }
        for (orphan in orphans) {
            issues +=
                AssetIssue(
                    DiagnosticSeverity.INFO,
                    "asset.orphan",
                    "assetsDeep.issue.orphan",
                    mapOf("path" to orphan.path),
                    orphan.path,
                )
        }
        val unknown = assets.filter { it.kind == AssetKind.UNKNOWN }
        for (asset in unknown) {
            issues +=
                AssetIssue(
                    DiagnosticSeverity.WARNING,
                    "asset.unknownKind",
                    "assetsDeep.issue.unknownKind",
                    mapOf("path" to asset.path),
                    asset.path,
                )
        }
        val dirty = assets.count { it.isDirty }
        if (dirty > 0) {
            issues +=
                AssetIssue(
                    DiagnosticSeverity.INFO,
                    "asset.dirty",
                    "assetsDeep.issue.dirty",
                    mapOf("count" to dirty),
                )
        }
        return issues.sortedWith(
            compareBy<AssetIssue> { it.severity.ordinal }.thenBy { it.code }.thenBy { it.path ?: "" },
        )
    }

    /** Markdown report in [locale] for the panel's copy button. */
    public fun report(
        report: AssetInsightsReport,
        locale: StudioLocale,
    ): String {
        fun text(
            key: String,
            args: Map<String, Any> = emptyMap(),
        ): String = StudioStrings.text(locale, key, args)
        val out = StringBuilder()
        out.appendLine("# ${text("assetsDeep.reportTitle")}")
        out.appendLine("- ${text("assetsDeep.total")}: ${report.totalAssets} (${formatBytes(report.totalBytes)})")
        out.appendLine("- ${text("diag.health")}: ${report.healthScore}/100")
        out.appendLine("- ${text("assetsDeep.dirty")}: ${report.dirtyCount}")
        out.appendLine("- ${text("assetsDeep.broken")}: ${report.broken.size}")
        out.appendLine("- ${text("assetsDeep.orphans")}: ${report.orphans.size}")
        out.appendLine("- ${text("assetsDeep.duplicates")}: ${formatBytes(report.wastedDuplicateBytes)}")
        out.appendLine()
        out.appendLine("## ${text("assetsDeep.byKind")}")
        for (group in report.byKind) {
            out.appendLine("- ${group.group}: ${group.count} (${formatBytes(group.totalBytes)})")
        }
        out.appendLine()
        out.appendLine("## ${text("assetsDeep.largest")}")
        for (asset in report.largest) {
            out.appendLine("- ${asset.path}: ${formatBytes(asset.sizeBytes)}")
        }
        if (report.issues.isNotEmpty()) {
            out.appendLine()
            out.appendLine("## ${text("diag.issues")} (${report.issues.size})")
            for (issue in report.issues) {
                out.appendLine("- [${issue.severity}] ${issue.message(locale)}")
            }
        }
        if (report.reimportOrder.isNotEmpty()) {
            out.appendLine()
            out.appendLine("## ${text("assetsDeep.reimportOrder")}")
            for (path in report.reimportOrder) out.appendLine("- $path")
        }
        return out.toString()
    }
}

/** Result of [AssetInsights.renameImpact]; [isSafe] gates the rename. */
public data class RenameImpact(
    public val fromPath: String,
    public val toPath: String,
    public val dependentPaths: List<String>,
    public val directDependentPaths: List<String>,
    public val problems: List<String>,
) {
    public val isSafe: Boolean get() = problems.isEmpty()
    public val breaksReferences: Boolean get() = dependentPaths.isNotEmpty()
}

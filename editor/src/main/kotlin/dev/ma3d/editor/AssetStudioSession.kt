package dev.ma3d.editor

/*
 * Asset-studio session: the stateful model behind the rewritten Assets
 * panel (wave 7).
 *
 * Wave 4's panel rendered a flat project-entry list with fuzzy search.
 * The AssetStudio models (query, dependency graph, thumbnail cache,
 * rename planning, import-settings editing) existed since wave 6 but no
 * panel bound to them. This session is that binding's brain: it owns the
 * [SourceAsset] set, drives [AssetQueryModel] for filtering, keeps the
 * [AssetDependencyGraph] and [ThumbnailCache] in sync, tracks selection
 * / favourites / recents, edits import settings through
 * [ImportSettingsEditor], and plans renames/deletes with their reference
 * impact before anything touches disk. The Compose panel is a thin view
 * over this; every decision here is unit-testable headlessly.
 */

/** How the assets panel lays out results. */
public enum class AssetViewMode {
    GRID,
    LIST,
    TREE,
}

/** One folder node of the asset tree view. */
public data class AssetFolderNode(
    public val path: String,
    public val name: String,
    public val depth: Int,
    public val assetCount: Int,
    public val totalBytes: Long,
    public val children: List<AssetFolderNode>,
)

/** Impact preview for deleting assets (what breaks, what is freed). */
public data class AssetDeletePlan(
    public val paths: List<String>,
    public val dependentPaths: List<String>,
    public val freedBytes: Long,
    public val problem: String?,
) {
    public val isValid: Boolean get() = problem == null
    public val breaksReferences: Boolean get() = dependentPaths.isNotEmpty()
}

/** Result of applying import-settings edits. */
public data class ImportApplyResult(
    public val updated: SourceAsset,
    public val needsReimport: Boolean,
    public val reimportPaths: Set<String>,
)

/** Aggregate numbers for the assets footer / status bar. */
public data class AssetStudioStats(
    public val totalAssets: Int,
    public val visibleAssets: Int,
    public val totalBytes: Long,
    public val selectedCount: Int,
    public val selectedBytes: Long,
    public val brokenCount: Int,
    public val dirtyCount: Int,
    public val thumbnailHitRate: Double,
)

/**
 * Stateful asset-studio model. Assets are replaced wholesale on rescan
 * ([updateAssets]); UI state (query, selection, favourites) survives.
 */
@Suppress("TooManyFunctions") // one cohesive session facade over the asset-studio models
public class AssetStudioSession(
    assets: List<SourceAsset> = emptyList(),
) {
    private var assetsByPath: Map<String, SourceAsset> = assets.associateBy { it.path }
    private val queryModel = AssetQueryModel(assets)
    private var graph = AssetDependencyGraph(assets)

    /** Thumbnail cache the grid consults before rendering previews. */
    public val thumbnails: ThumbnailCache = ThumbnailCache()

    private val favourites = LinkedHashSet<String>()
    private val recents = mutableListOf<String>()
    private val selection = LinkedHashSet<String>()
    private var importEditor: ImportSettingsEditor? = null

    public var viewMode: AssetViewMode = AssetViewMode.GRID
    public var thumbnailSizePx: Int = 96
        set(value) {
            require(value in 16..512) { "thumbnail size must be within 16..512" }
            field = value
        }

    /** Current folder prefix ("" = project root). */
    public var folder: String = ""
        private set

    public val query: String get() = queryModel.query
    public val kindFilter: Set<AssetKind> get() = queryModel.kindFilter
    public val sortOrder: AssetSortOrder get() = queryModel.sortOrder
    public val onlyBroken: Boolean get() = queryModel.onlyBroken

    /** Replaces the asset set (directory rescan), pruning dead state. */
    public fun updateAssets(next: List<SourceAsset>) {
        assetsByPath = next.associateBy { it.path }
        queryModel.updateAssets(next)
        graph = AssetDependencyGraph(next)
        selection.retainAll(assetsByPath.keys)
        favourites.retainAll(assetsByPath.keys)
        recents.retainAll(assetsByPath.keys)
        val editing = importEditor
        if (editing != null) {
            val refreshed = assetsByPath[editing.asset.path]
            if (refreshed == null) {
                importEditor = null
            } else if (!editing.isDirty) {
                importEditor = ImportSettingsEditor(refreshed)
            }
        }
    }

    public fun allAssets(): List<SourceAsset> = assetsByPath.values.sortedBy { it.path }

    public fun asset(path: String): SourceAsset? = assetsByPath[path]

    public fun dependencyGraph(): AssetDependencyGraph = graph

    // ----- query / filters -----

    public fun setQuery(value: String) {
        queryModel.query = value
    }

    public fun toggleKindFilter(kind: AssetKind) {
        queryModel.kindFilter =
            if (kind in queryModel.kindFilter) {
                queryModel.kindFilter - kind
            } else {
                queryModel.kindFilter + kind
            }
    }

    public fun clearKindFilter() {
        queryModel.kindFilter = emptySet()
    }

    public fun setSortOrder(order: AssetSortOrder) {
        queryModel.sortOrder = order
    }

    public fun cycleSortOrder(): AssetSortOrder {
        val modes = AssetSortOrder.entries
        val next = modes[(queryModel.sortOrder.ordinal + 1) % modes.size]
        queryModel.sortOrder = next
        return next
    }

    public fun setOnlyBroken(value: Boolean) {
        queryModel.onlyBroken = value
    }

    public fun setFolder(path: String) {
        folder = path.replace('\\', '/').trim('/')
    }

    /** Breadcrumb segments for [folder] (`assets`, `textures`). */
    public fun breadcrumbs(): List<String> = if (folder.isEmpty()) emptyList() else folder.split('/')

    /** Immediate subfolders of [folder] with asset counts. */
    public fun subfolders(): List<Pair<String, Int>> {
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        val counts = sortedMapOf<String, Int>()
        for (asset in assetsByPath.values) {
            if (!asset.path.startsWith(prefix)) continue
            val rest = asset.path.removePrefix(prefix)
            val slash = rest.indexOf('/')
            if (slash > 0) {
                val name = rest.substring(0, slash)
                counts[name] = (counts[name] ?: 0) + 1
            }
        }
        return counts.entries.map { it.key to it.value }
    }

    /**
     * Visible assets: query-model results narrowed to the current folder
     * (folder navigation and search compose instead of fighting).
     */
    public fun visibleAssets(): List<SourceAsset> {
        val results = queryModel.results()
        if (folder.isEmpty()) return results
        val prefix = "$folder/"
        return results.filter { it.path.startsWith(prefix) }
    }

    public fun groupedVisible(): List<Pair<String, List<SourceAsset>>> =
        visibleAssets()
            .groupBy { it.path.substringBeforeLast('/', "assets") }
            .entries
            .sortedBy { it.key }
            .map { it.key to it.value }

    public fun kindCounts(): Map<AssetKind, Int> = queryModel.kindCounts()

    /** Folder tree over the whole project (tree view + breadcrumbs). */
    public fun folderTree(): List<AssetFolderNode> {
        fun build(
            prefix: String,
            depth: Int,
        ): List<AssetFolderNode> {
            val names = sortedSetOf<String>()
            for (asset in assetsByPath.values) {
                if (prefix.isNotEmpty() && !asset.path.startsWith("$prefix/")) continue
                val rest = if (prefix.isEmpty()) asset.path else asset.path.removePrefix("$prefix/")
                val slash = rest.indexOf('/')
                if (slash > 0) names.add(rest.substring(0, slash))
            }
            return names.map { name ->
                val path = if (prefix.isEmpty()) name else "$prefix/$name"
                val inside = assetsByPath.values.filter { it.path.startsWith("$path/") }
                AssetFolderNode(
                    path = path,
                    name = name,
                    depth = depth,
                    assetCount = inside.size,
                    totalBytes = inside.sumOf { it.sizeBytes },
                    children = build(path, depth + 1),
                )
            }
        }
        return build("", 0)
    }

    // ----- selection / favourites / recents -----

    public fun select(
        path: String,
        additive: Boolean = false,
    ) {
        if (path !in assetsByPath) return
        if (!additive) selection.clear()
        selection.add(path)
        markRecent(path)
        syncImportEditor()
    }

    public fun toggleSelect(path: String) {
        if (path !in assetsByPath) return
        if (!selection.remove(path)) selection.add(path)
        syncImportEditor()
    }

    /** Selects every visible asset (Ctrl+A in the panel). */
    public fun selectVisible(): Int {
        val visible = visibleAssets()
        selection.clear()
        selection.addAll(visible.map { it.path })
        syncImportEditor()
        return visible.size
    }

    /** Range-selects between the last selected asset and [path]. */
    public fun selectRange(path: String) {
        val visible = visibleAssets().map { it.path }
        val anchor = selection.lastOrNull()
        val from = if (anchor == null) -1 else visible.indexOf(anchor)
        val to = visible.indexOf(path)
        if (from < 0 || to < 0) {
            select(path)
            return
        }
        val range = visible.subList(minOf(from, to), maxOf(from, to) + 1)
        selection.addAll(range)
        markRecent(path)
        syncImportEditor()
    }

    public fun clearSelection() {
        selection.clear()
        syncImportEditor()
    }

    public fun selectedPaths(): List<String> = selection.toList()

    public fun selectedAssets(): List<SourceAsset> = selection.mapNotNull { assetsByPath[it] }

    public fun isSelected(path: String): Boolean = path in selection

    /** The single selected asset driving the detail pane, if any. */
    public fun primarySelection(): SourceAsset? = selection.lastOrNull()?.let { assetsByPath[it] }

    public fun toggleFavourite(path: String): Boolean {
        if (path !in assetsByPath) return false
        return if (favourites.remove(path)) {
            false
        } else {
            favourites.add(path)
            true
        }
    }

    public fun isFavourite(path: String): Boolean = path in favourites

    public fun favouriteAssets(): List<SourceAsset> = favourites.mapNotNull { assetsByPath[it] }.sortedBy { it.path }

    public fun recentAssets(): List<SourceAsset> = recents.mapNotNull { assetsByPath[it] }

    private fun markRecent(path: String) {
        recents.remove(path)
        recents.add(0, path)
        while (recents.size > MAX_RECENTS) recents.removeAt(recents.lastIndex)
    }

    /** Persists favourites/recents as `fav=…`/`recent=…` lines. */
    public fun encodeUserState(): String =
        buildString {
            for (path in favourites.sorted()) append("fav=").append(path).append('\n')
            for (path in recents) append("recent=").append(path).append('\n')
            append("view=").append(viewMode.name).append('\n')
            append("sort=").append(sortOrder.name).append('\n')
            append("thumb=").append(thumbnailSizePx)
        }

    /** Restores [encodeUserState]; unknown paths/modes are ignored. */
    public fun decodeUserState(text: String) {
        favourites.clear()
        recents.clear()
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            when {
                line.startsWith("fav=") -> {
                    val path = line.removePrefix("fav=")
                    if (path in assetsByPath) favourites.add(path)
                }
                line.startsWith("recent=") -> {
                    val path = line.removePrefix("recent=")
                    if (path in assetsByPath && path !in recents) recents.add(path)
                }
                line.startsWith("view=") -> {
                    viewMode = AssetViewMode.entries
                        .firstOrNull { it.name == line.removePrefix("view=") } ?: viewMode
                }
                line.startsWith("sort=") -> {
                    val parsed =
                        AssetSortOrder.entries
                            .firstOrNull { it.name == line.removePrefix("sort=") }
                    if (parsed != null) queryModel.sortOrder = parsed
                }
                line.startsWith("thumb=") -> {
                    line
                        .removePrefix("thumb=")
                        .toIntOrNull()
                        ?.takeIf { it in 16..512 }
                        ?.let { thumbnailSizePx = it }
                }
            }
        }
    }

    // ----- thumbnails -----

    /**
     * Thumbnail for [asset]: cache hit returns the key, miss registers a
     * deterministic placeholder rendition and returns its description.
     * The panel draws the placeholder until the cooker renders a real
     * preview; the cache accounting is real either way.
     */
    public fun thumbnailFor(asset: SourceAsset): ThumbnailPlaceholder {
        val key = ThumbnailKey(asset.path, asset.contentHash, thumbnailSizePx)
        if (!thumbnails.contains(key)) {
            val bytes = thumbnailSizePx.toLong() * thumbnailSizePx * 4L
            thumbnails.put(key, bytes)
        }
        return ThumbnailPlaceholder.forAsset(asset)
    }

    /** Invalidates cached renditions after an asset changes on disk. */
    public fun invalidateThumbnail(path: String): Int = thumbnails.invalidate(path)

    // ----- detail: dependencies, import settings -----

    public fun dependenciesOf(path: String): List<SourceAsset> = graph.dependenciesOf(path).mapNotNull { assetsByPath[it] }

    public fun dependentsOf(path: String): List<SourceAsset> = graph.dependentsOf(path).mapNotNull { assetsByPath[it] }

    public fun missingDependenciesOf(path: String): List<String> = graph.missingDependencies()[path] ?: emptyList()

    public fun isBroken(path: String): Boolean = missingDependenciesOf(path).isNotEmpty()

    public fun brokenAssets(): List<SourceAsset> =
        graph
            .missingDependencies()
            .keys
            .mapNotNull { assetsByPath[it] }
            .sortedBy { it.path }

    /** Import-settings editor for the primary selection, if any. */
    public fun importEditor(): ImportSettingsEditor? = importEditor

    private fun syncImportEditor() {
        val primary = primarySelection()
        val current = importEditor
        importEditor =
            when {
                primary == null -> null
                current != null && current.asset.path == primary.path -> current
                else -> ImportSettingsEditor(primary)
            }
    }

    /** Edits the primary selection's import settings draft. */
    public fun editImportSettings(transform: (AssetImportSettings) -> AssetImportSettings) {
        importEditor?.edit(transform)
    }

    public fun revertImportSettings() {
        importEditor?.revert()
    }

    /**
     * Applies the import-settings draft: the asset set updates, the
     * thumbnail invalidates, and the reimport set (asset + dependents)
     * comes back for the import queue. Null when nothing is selected.
     */
    public fun applyImportSettings(): ImportApplyResult? {
        val editor = importEditor ?: return null
        val (updated, needsReimport) = editor.apply()
        val next = assetsByPath.values.map { if (it.path == updated.path) updated else it }
        updateAssets(next)
        thumbnails.invalidate(updated.path)
        val reimport =
            if (needsReimport) {
                graph.reimportSet(setOf(updated.path))
            } else {
                emptySet()
            }
        return ImportApplyResult(updated, needsReimport, reimport)
    }

    /** Applies a named import preset to the draft (mobile, pixel-art…). */
    public fun applyImportPreset(presetName: String) {
        val editor = importEditor ?: return
        val preset = ImportPresets.preset(presetName)
        val adjusted =
            if (editor.asset.kind == AssetKind.TEXTURE &&
                ("normal" in editor.asset.path.lowercase())
            ) {
                ImportPresets.forNormalMap(preset)
            } else {
                preset
            }
        editor.edit { adjusted }
    }

    // ----- rename / delete planning -----

    public fun planRename(
        fromPath: String,
        toPath: String,
    ): AssetRenamePlan = AssetRenamePlanner.plan(graph, fromPath, toPath)

    /**
     * Applies a valid rename in the model: the asset moves and every
     * dependency reference is rewritten. Returns the plan that ran.
     */
    public fun applyRename(
        fromPath: String,
        toPath: String,
    ): AssetRenamePlan {
        val plan = planRename(fromPath, toPath)
        require(plan.isValid) { plan.problem ?: "invalid rename" }
        val next =
            assetsByPath.values.map { asset ->
                when {
                    asset.path == fromPath -> asset.copy(path = toPath)
                    fromPath in asset.dependencies ->
                        asset.copy(
                            dependencies = asset.dependencies.map { if (it == fromPath) toPath else it },
                        )
                    else -> asset
                }
            }
        val wasSelected = fromPath in selection
        val wasFavourite = fromPath in favourites
        updateAssets(next)
        if (wasSelected) {
            selection.remove(fromPath)
            selection.add(toPath)
            syncImportEditor()
        }
        if (wasFavourite) {
            favourites.remove(fromPath)
            favourites.add(toPath)
        }
        thumbnails.invalidate(fromPath)
        return plan
    }

    /** Delete impact for [paths]: dependents that would break, bytes freed. */
    public fun planDelete(paths: List<String>): AssetDeletePlan {
        val existing = paths.filter { it in assetsByPath }
        val problem =
            when {
                paths.isEmpty() -> "Nothing selected to delete"
                existing.isEmpty() -> "Selected assets no longer exist"
                else -> null
            }
        val dependents =
            existing
                .flatMap { graph.transitiveDependents(it) }
                .filter { it !in existing }
                .distinct()
                .sorted()
        return AssetDeletePlan(
            paths = existing,
            dependentPaths = dependents,
            freedBytes = existing.sumOf { assetsByPath[it]?.sizeBytes ?: 0L },
            problem = problem,
        )
    }

    /** Removes assets from the model; returns the executed plan. */
    public fun applyDelete(paths: List<String>): AssetDeletePlan {
        val plan = planDelete(paths)
        require(plan.isValid) { plan.problem ?: "invalid delete" }
        val doomed = plan.paths.toSet()
        for (path in doomed) thumbnails.invalidate(path)
        updateAssets(assetsByPath.values.filter { it.path !in doomed })
        return plan
    }

    // ----- stats / validation -----

    public fun stats(): AssetStudioStats {
        val visible = visibleAssets()
        return AssetStudioStats(
            totalAssets = assetsByPath.size,
            visibleAssets = visible.size,
            totalBytes = assetsByPath.values.sumOf { it.sizeBytes },
            selectedCount = selection.size,
            selectedBytes = selectedAssets().sumOf { it.sizeBytes },
            brokenCount = graph.missingDependencies().size,
            dirtyCount = assetsByPath.values.count { it.isDirty },
            thumbnailHitRate = thumbnails.hitRate(),
        )
    }

    /** Import-validation issues for one asset (deterministic rules). */
    public fun issuesFor(path: String): List<ImportIssue> {
        val asset = assetsByPath[path] ?: return emptyList()
        val issues = ImportValidation.validate(asset).toMutableList()
        for (missing in missingDependenciesOf(path)) {
            issues.add(
                ImportIssue(
                    path = path,
                    severity = ImportIssueSeverity.ERROR,
                    problem = "missing dependency: $missing",
                    fixHint = "restore the file or remove the reference",
                ),
            )
        }
        return issues
    }

    /** Dependency cycle in the project, if one exists. */
    public fun dependencyCycle(): List<String>? = graph.findCycle()

    /** Assets needing (re)import: dirty ones plus their dependents. */
    public fun reimportQueue(): Set<String> {
        val dirty =
            assetsByPath.values
                .filter { it.isDirty }
                .map { it.path }
                .toSet()
        return graph.reimportSet(dirty)
    }

    public companion object {
        public const val MAX_RECENTS: Int = 24

        /**
         * Builds source assets from project-browser entries, deriving
         * kind from extension and content hash from path+size. Used when
         * the project was scanned as flat entries (demo, first open);
         * a real scan supplies hashes and dependencies directly.
         */
        public fun fromProjectEntries(entries: List<ProjectEntry>): AssetStudioSession {
            val assets =
                entries.map { entry ->
                    SourceAsset(
                        path = entry.path,
                        kind = AssetKind.fromExtension(entry.path),
                        contentHash = stableHash(entry.path, entry.sizeBytes),
                        sizeBytes = entry.sizeBytes,
                    )
                }
            return AssetStudioSession(assets)
        }

        /** FNV-1a hash of path+size, hex — stable across runs. */
        public fun stableHash(
            path: String,
            sizeBytes: Long,
        ): String {
            var hash = -3750763034362895579L
            for (byte in path.encodeToByteArray()) {
                hash = hash xor (byte.toLong() and 0xFF)
                hash *= 1099511628211L
            }
            hash = hash xor sizeBytes
            hash *= 1099511628211L
            return hash.toULong().toString(16).padStart(16, '0')
        }
    }
}

package dev.ma3d.editor

/*
 * Asset-browser support models: thumbnail cache, dependency graph,
 * rename/move planning and import-settings editing state.
 *
 * The browser panel renders [SourceAsset]s; this file owns the decisions
 * behind it — which thumbnails stay in memory, what breaks when an asset
 * is renamed, which assets must reimport when one changes, and how the
 * import-settings form tracks dirty fields per asset. All local and
 * deterministic: no telemetry, no network, thumbnails are derived from
 * the asset's own content hash.
 */

/** Cache key for one thumbnail rendition. */
public data class ThumbnailKey(
    public val path: String,
    public val contentHash: String,
    public val sizePx: Int,
) {
    init {
        require(sizePx in 16..512) { "thumbnail size must be within 16..512" }
    }

    /** Stable file name for the on-disk thumbnail cache. */
    public fun cacheFileName(): String {
        val safeHash = contentHash.filter { it.isLetterOrDigit() }.take(16).ifBlank { "nohash" }
        return "thumb-$safeHash-$sizePx.png"
    }
}

/**
 * Bounded LRU thumbnail cache. Byte-budgeted (a 256px RGBA thumbnail is
 * ~256 KB, so count alone is a poor bound), with hit/miss counters the
 * profiler panel can show.
 */
public class ThumbnailCache(
    public val maxBytes: Long = 64L * 1024 * 1024,
) {
    private val entries = LinkedHashMap<ThumbnailKey, Long>()
    private var totalBytes: Long = 0

    public var hits: Long = 0
        private set
    public var misses: Long = 0
        private set
    public var evictions: Long = 0
        private set

    public val size: Int get() = entries.size
    public val bytesUsed: Long get() = totalBytes

    /** True when present; a hit refreshes recency. */
    public fun contains(key: ThumbnailKey): Boolean {
        val bytes = entries.remove(key)
        return if (bytes != null) {
            entries[key] = bytes
            hits++
            true
        } else {
            misses++
            false
        }
    }

    /** Registers a rendered thumbnail, evicting least-recently-used entries. */
    public fun put(
        key: ThumbnailKey,
        byteSize: Long,
    ) {
        require(byteSize > 0) { "thumbnail size must be positive" }
        entries.remove(key)?.let { totalBytes -= it }
        if (byteSize > maxBytes) return
        entries[key] = byteSize
        totalBytes += byteSize
        while (totalBytes > maxBytes && entries.isNotEmpty()) {
            val eldest = entries.entries.first()
            entries.remove(eldest.key)
            totalBytes -= eldest.value
            evictions++
        }
    }

    /** Drops every rendition of [path] (asset changed or was deleted). */
    public fun invalidate(path: String): Int {
        val doomed = entries.keys.filter { it.path == path }
        for (key in doomed) {
            totalBytes -= entries.remove(key) ?: 0
        }
        return doomed.size
    }

    public fun clear() {
        entries.clear()
        totalBytes = 0
    }

    public fun hitRate(): Double {
        val total = hits + misses
        return if (total == 0L) 0.0 else hits.toDouble() / total
    }
}

/**
 * Deterministic placeholder thumbnail description for assets without a
 * rendered preview yet: a colour derived from the content hash plus the
 * kind's glyph, so the grid is stable between runs and captures.
 */
public data class ThumbnailPlaceholder(
    public val color: Rgba,
    public val glyph: String,
    public val label: String,
) {
    public companion object {
        public fun forAsset(asset: SourceAsset): ThumbnailPlaceholder {
            var hash = 0
            for (char in asset.contentHash + asset.path) {
                hash = hash * 31 + char.code
            }
            val hue = ((hash % 360) + 360) % 360
            val color = ColorMath.fromHsv(ColorMath.Hsv(hue.toFloat(), 0.45f, 0.55f))
            val glyph =
                when (asset.kind) {
                    AssetKind.TEXTURE -> "▦"
                    AssetKind.MESH -> "⬡"
                    AssetKind.AUDIO -> "♪"
                    AssetKind.ANIMATION -> "▶"
                    AssetKind.FONT -> "Aa"
                    AssetKind.SCRIPT -> "{}"
                    AssetKind.SCENE -> "◈"
                    AssetKind.PREFAB -> "⬢"
                    AssetKind.UNKNOWN -> "?"
                }
            return ThumbnailPlaceholder(color, glyph, asset.path.substringAfterLast('/'))
        }
    }
}

/**
 * Asset dependency graph: forward (what an asset needs) and reverse (what
 * needs it) queries, cycle detection, and the reimport set when an asset
 * changes.
 */
public class AssetDependencyGraph(
    assets: List<SourceAsset>,
) {
    private val byPath: Map<String, SourceAsset> = assets.associateBy { it.path }
    private val dependents: Map<String, List<String>> =
        buildMap {
            for (asset in assets) {
                for (dependency in asset.dependencies) {
                    val list = (this[dependency] ?: emptyList()) + asset.path
                    put(dependency, list)
                }
            }
        }

    public fun asset(path: String): SourceAsset? = byPath[path]

    public fun allPaths(): Set<String> = byPath.keys

    /** Direct dependencies that exist in the graph. */
    public fun dependenciesOf(path: String): List<String> = byPath[path]?.dependencies?.filter { it in byPath } ?: emptyList()

    /** Dependencies named but missing from the project (broken references). */
    public fun missingDependencies(): Map<String, List<String>> =
        byPath.values
            .mapNotNull { asset ->
                val missing = asset.dependencies.filter { it !in byPath }
                if (missing.isEmpty()) null else asset.path to missing
            }.toMap()

    /** Assets that directly reference [path]. */
    public fun dependentsOf(path: String): List<String> = dependents[path] ?: emptyList()

    /** Everything that transitively references [path] (impact of a change). */
    public fun transitiveDependents(path: String): Set<String> {
        val result = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(path)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (dependent in dependentsOf(current)) {
                if (result.add(dependent)) queue.add(dependent)
            }
        }
        return result
    }

    /** Everything [path] transitively needs, dependencies first. */
    public fun transitiveDependencies(path: String): List<String> {
        val ordered = mutableListOf<String>()
        val visited = mutableSetOf<String>()

        fun visit(current: String) {
            if (!visited.add(current)) return
            for (dependency in dependenciesOf(current)) visit(dependency)
            if (current != path) ordered.add(current)
        }
        visit(path)
        return ordered
    }

    /** One dependency cycle as a path list, or null when acyclic. */
    public fun findCycle(): List<String>? {
        val state = HashMap<String, Int>()
        val stack = ArrayDeque<String>()

        fun visit(path: String): List<String>? {
            state[path] = 1
            stack.addLast(path)
            for (dependency in dependenciesOf(path)) {
                when (state[dependency] ?: 0) {
                    1 -> {
                        val cycle = stack.dropWhile { it != dependency } + dependency
                        return cycle
                    }
                    0 -> visit(dependency)?.let { return it }
                }
            }
            stack.removeLast()
            state[path] = 2
            return null
        }
        for (path in byPath.keys) {
            if ((state[path] ?: 0) == 0) visit(path)?.let { return it }
        }
        return null
    }

    /** Assets to reimport when [changedPaths] change: themselves + dependents. */
    public fun reimportSet(changedPaths: Set<String>): Set<String> {
        val result = LinkedHashSet<String>()
        for (path in changedPaths) {
            if (path in byPath) result.add(path)
            result.addAll(transitiveDependents(path))
        }
        return result
    }
}

/** Planned rename/move with every reference that must be rewritten. */
public data class AssetRenamePlan(
    public val fromPath: String,
    public val toPath: String,
    public val referencingAssets: List<String>,
    public val problem: String?,
) {
    public val isValid: Boolean get() = problem == null
}

/** Rename planning: validation plus reference-impact, before touching disk. */
public object AssetRenamePlanner {
    public fun plan(
        graph: AssetDependencyGraph,
        fromPath: String,
        toPath: String,
    ): AssetRenamePlan {
        val referencing = graph.dependentsOf(fromPath)
        val problem =
            when {
                graph.asset(fromPath) == null -> "No asset at $fromPath"
                toPath.isBlank() -> "New path must not be blank"
                toPath == fromPath -> "New path is the same as the old path"
                graph.asset(toPath) != null -> "An asset already exists at $toPath"
                toPath.contains("..") -> "Path must stay inside the project"
                !toPath.startsWith("assets/") -> "Assets live under assets/"
                extensionOf(toPath) != extensionOf(fromPath) ->
                    "Changing the extension would change the asset kind"
                else -> null
            }
        return AssetRenamePlan(fromPath, toPath, referencing, problem)
    }

    private fun extensionOf(path: String): String = path.substringAfterLast('.', "").lowercase()
}

/**
 * Import-settings editing state for the selected asset: edits accumulate
 * as a draft, dirty fields are tracked against the saved settings, and
 * applying produces the new [SourceAsset] plus whether a reimport is due.
 */
public class ImportSettingsEditor(
    asset: SourceAsset,
) {
    public var asset: SourceAsset = asset
        private set
    public var draft: AssetImportSettings = asset.settings
        private set

    public val isDirty: Boolean get() = draft.fingerprint() != asset.settings.fingerprint()

    /** Names of setting groups that differ from the saved settings. */
    public fun dirtyGroups(): List<String> {
        val groups = mutableListOf<String>()
        if (draft.texture != asset.settings.texture) groups.add("texture")
        if (draft.mesh != asset.settings.mesh) groups.add("mesh")
        if (draft.audio != asset.settings.audio) groups.add("audio")
        return groups
    }

    public fun edit(transform: (AssetImportSettings) -> AssetImportSettings) {
        draft = transform(draft)
    }

    public fun revert() {
        draft = asset.settings
    }

    /** Switches the edited asset, discarding any draft. */
    public fun select(next: SourceAsset) {
        asset = next
        draft = next.settings
    }

    /**
     * Applies the draft. Returns the updated asset and true when its
     * fingerprint changed enough to require a reimport.
     */
    public fun apply(): Pair<SourceAsset, Boolean> {
        val updated = asset.copy(settings = draft)
        val needsReimport = draft.fingerprint() != asset.settings.fingerprint()
        asset = updated
        return updated to needsReimport
    }
}

/** Sort orders for the asset grid/list. */
public enum class AssetSortOrder {
    NAME,
    KIND,
    SIZE_DESC,
    SIZE_ASC,
    PATH,
}

/**
 * Asset browser query model: text + kind filter + sort, with folder
 * grouping. Separate from the existing project browser so the grid can
 * filter by kind chips and show dependency warnings.
 */
public class AssetQueryModel(
    assets: List<SourceAsset>,
) {
    private var assets: List<SourceAsset> = assets
    public var query: String = ""
    public var kindFilter: Set<AssetKind> = emptySet()
    public var sortOrder: AssetSortOrder = AssetSortOrder.NAME
    public var onlyBroken: Boolean = false

    public fun updateAssets(next: List<SourceAsset>) {
        assets = next
    }

    public fun results(): List<SourceAsset> {
        val needle = query.trim().lowercase()
        val graph = AssetDependencyGraph(assets)
        val broken = graph.missingDependencies().keys
        val filtered =
            assets.filter { asset ->
                (kindFilter.isEmpty() || asset.kind in kindFilter) &&
                    (!onlyBroken || asset.path in broken) &&
                    (
                        needle.isEmpty() ||
                            needle in asset.path.lowercase() ||
                            needle in asset.kind.name.lowercase()
                    )
            }
        return when (sortOrder) {
            AssetSortOrder.NAME -> filtered.sortedBy { it.path.substringAfterLast('/').lowercase() }
            AssetSortOrder.KIND -> filtered.sortedWith(compareBy({ it.kind.ordinal }, { it.path }))
            AssetSortOrder.SIZE_DESC -> filtered.sortedByDescending { it.sizeBytes }
            AssetSortOrder.SIZE_ASC -> filtered.sortedBy { it.sizeBytes }
            AssetSortOrder.PATH -> filtered.sortedBy { it.path }
        }
    }

    /** Results grouped by containing folder, folders sorted. */
    public fun groupedByFolder(): List<Pair<String, List<SourceAsset>>> =
        results()
            .groupBy { it.path.substringBeforeLast('/', "assets") }
            .entries
            .sortedBy { it.key }
            .map { it.key to it.value }

    /** Count per kind over the unfiltered set, for filter chips. */
    public fun kindCounts(): Map<AssetKind, Int> = assets.groupingBy { it.kind }.eachCount()
}

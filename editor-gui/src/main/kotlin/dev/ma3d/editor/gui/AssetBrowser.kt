package dev.ma3d.editor.gui

import dev.ma3d.editor.ProjectEntry

/*
 * Asset browser model: the searchable, faceted, favouritable view over
 * project entries that the Assets panel renders.
 *
 * Wave 3's project panel was a substring filter over a flat list. Real
 * asset work needs: kind inference from extension (so entries from a real
 * directory scan classify themselves), fuzzy search with ranking (type
 * "grndalb" and find ground_albedo), facets with counts, folder grouping
 * with breadcrumbs, favourites + recents, multi-selection, and sort modes.
 * All of it is pure model here; the panel is a thin view.
 */

/** Asset kinds the browser distinguishes, with display metadata. */
public enum class AssetKind(
    public val label: String,
    public val extensions: Set<String>,
    public val colorArgb: Int,
) {
    MESH("Mesh", setOf("obj", "gltf", "glb", "fbx", "usd", "stl", "ply", "ma3dmesh"), 0xFF6FA8D8.toInt()),
    TEXTURE("Texture", setOf("png", "jpg", "jpeg", "tga", "bmp", "dds", "ktx2", "hdr", "qoi"), 0xFF7BC47F.toInt()),
    MATERIAL("Material", setOf("ma3dmat", "mtl"), 0xFFE8C468.toInt()),
    SCENE("Scene", setOf("ma3dscene"), 0xFFF0A840.toInt()),
    SCRIPT("Script", setOf("rot", "lua", "py"), 0xFFE06C5F.toInt()),
    AUDIO("Audio", setOf("wav", "ogg", "mp3", "flac", "mid", "midi"), 0xFF5B8DE0.toInt()),
    PREFAB("Prefab", setOf("ma3dprefab"), 0xFFB48CE0.toInt()),
    FONT("Font", setOf("ttf", "otf"), 0xFF9AA5B5.toInt()),
    ANIMATION("Animation", setOf("ma3danim", "anim"), 0xFF4FC3B8.toInt()),
    DATA("Data", setOf("json", "toml", "csv", "xml", "ini", "cube", "srt", "vtt"), 0xFF8FA3BC.toInt()),
    OTHER("Other", emptySet(), 0xFF5C6675.toInt()),
    ;

    public companion object {
        /** Kind for a path's extension, or [OTHER]. */
        public fun forPath(path: String): AssetKind {
            val extension = path.substringAfterLast('.', "").lowercase()
            return entries.firstOrNull { extension in it.extensions } ?: OTHER
        }

        /** Kind for a stored kind string (`mesh`, `texture`, …), or null. */
        public fun forName(name: String): AssetKind? = entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
    }
}

/** Sort modes for the asset list. */
public enum class AssetSort {
    NAME,
    KIND_THEN_NAME,
    SIZE_DESCENDING,
    SIZE_ASCENDING,
    RECENT_FIRST,
}

/** One asset row: entry plus derived browser metadata. */
public data class AssetItem(
    public val entry: ProjectEntry,
    public val kind: AssetKind,
    public val fileName: String,
    public val folder: String,
    public val favourite: Boolean,
    public val searchScore: Int = 0,
) {
    public val path: String
        get() = entry.path
    public val sizeBytes: Long
        get() = entry.sizeBytes
}

/** Facet count for one kind under the current search. */
public data class KindFacet(
    public val kind: AssetKind,
    public val count: Int,
    public val totalBytes: Long,
)

/**
 * Stateful asset browser: entries, query, kind filter, folder, sort,
 * favourites, recents and multi-selection. The panel binds to this;
 * EditorGuiState owns one instance seeded from the project browser.
 */
public class AssetBrowserModel(
    entries: List<ProjectEntry> = emptyList(),
) {
    private val favourites: MutableSet<String> = mutableSetOf()
    private val recents: MutableList<String> = mutableListOf()
    private val selection: MutableSet<String> = linkedSetOf()
    private var items: List<AssetItem> = entries.map { toItem(it) }

    /** Current fuzzy search text. */
    public var query: String = ""
        private set

    /** Active kind filter; null shows every kind. */
    public var kindFilter: AssetKind? = null
        private set

    /** Current folder prefix ("" = project root, shows everything). */
    public var folder: String = ""
        private set

    /** Active sort mode. */
    public var sort: AssetSort = AssetSort.KIND_THEN_NAME
        private set

    /** True when only favourites are shown. */
    public var favouritesOnly: Boolean = false
        private set

    /** Replaces the entry list (directory rescan), keeping UI state. */
    public fun setEntries(entries: List<ProjectEntry>) {
        items = entries.map { toItem(it) }
        val alive = items.map { it.path }.toSet()
        selection.retainAll(alive)
        favourites.retainAll(alive)
        recents.retainAll(alive)
    }

    /** All items, unfiltered. */
    public fun all(): List<AssetItem> = refreshFlags(items)

    public val totalCount: Int
        get() = items.size

    public val totalBytes: Long
        get() = items.sumOf { it.sizeBytes }

    public fun setQuery(value: String) {
        query = value
    }

    public fun setKindFilter(kind: AssetKind?) {
        kindFilter = kind
    }

    /** Navigates into [folder] (normalised; "" is the root). */
    public fun setFolder(folder: String) {
        this.folder = folder.replace('\\', '/').trim('/')
    }

    public fun setSort(sort: AssetSort) {
        this.sort = sort
    }

    public fun setFavouritesOnly(value: Boolean) {
        favouritesOnly = value
    }

    /** Breadcrumb segments for the current folder (`assets`, `textures`). */
    public fun breadcrumbs(): List<String> = if (folder.isEmpty()) emptyList() else folder.split('/')

    /** Immediate subfolders of the current folder, sorted. */
    public fun subfolders(): List<String> {
        val prefix = if (folder.isEmpty()) "" else "$folder/"
        val result = sortedSetOf<String>()
        for (item in items) {
            if (!item.path.startsWith(prefix)) continue
            val rest = item.path.removePrefix(prefix)
            val slash = rest.indexOf('/')
            if (slash > 0) result.add(rest.substring(0, slash))
        }
        return result.toList()
    }

    /**
     * Items matching query + kind filter + folder + favourites, ranked:
     * with a query, fuzzy score wins; otherwise the sort mode decides.
     */
    public fun visible(): List<AssetItem> {
        val trimmed = query.trim()
        var result = refreshFlags(items)
        if (folder.isNotEmpty()) {
            result = result.filter { it.path.startsWith("$folder/") }
        }
        if (favouritesOnly) {
            result = result.filter { it.favourite }
        }
        if (kindFilter != null) {
            result = result.filter { it.kind == kindFilter }
        }
        if (trimmed.isNotEmpty()) {
            result =
                result
                    .map { item -> item.copy(searchScore = fuzzyScore(trimmed, item.path)) }
                    .filter { it.searchScore > 0 }
                    .sortedWith(
                        compareByDescending<AssetItem> { it.searchScore }
                            .thenBy { it.path.lowercase() },
                    )
            return result
        }
        return when (sort) {
            AssetSort.NAME -> result.sortedBy { it.path.lowercase() }
            AssetSort.KIND_THEN_NAME ->
                result.sortedWith(compareBy({ it.kind.ordinal }, { it.path.lowercase() }))
            AssetSort.SIZE_DESCENDING ->
                result.sortedWith(compareByDescending<AssetItem> { it.sizeBytes }.thenBy { it.path })
            AssetSort.SIZE_ASCENDING ->
                result.sortedWith(compareBy<AssetItem> { it.sizeBytes }.thenBy { it.path })
            AssetSort.RECENT_FIRST -> {
                val rank = recents.withIndex().associate { (index, path) -> path to index }
                result.sortedWith(
                    compareBy<AssetItem> { rank[it.path] ?: Int.MAX_VALUE }
                        .thenBy { it.path.lowercase() },
                )
            }
        }
    }

    /** Kind facets under the current query/folder (kind filter excluded). */
    public fun facets(): List<KindFacet> {
        val trimmed = query.trim()
        var pool = items
        if (folder.isNotEmpty()) {
            pool = pool.filter { it.path.startsWith("$folder/") }
        }
        if (trimmed.isNotEmpty()) {
            pool = pool.filter { fuzzyScore(trimmed, it.path) > 0 }
        }
        return pool
            .groupBy { it.kind }
            .map { (kind, group) ->
                KindFacet(kind, group.size, group.sumOf { it.sizeBytes })
            }.sortedBy { it.kind.ordinal }
    }

    // ----- favourites / recents / selection -----

    /** Toggles [path] as favourite; returns the new state. */
    public fun toggleFavourite(path: String): Boolean =
        if (favourites.remove(path)) {
            false
        } else {
            favourites.add(path)
            true
        }

    public fun isFavourite(path: String): Boolean = path in favourites

    /** Favourite paths, sorted. */
    public fun favouritePaths(): List<String> = favourites.sorted()

    /** Marks [path] as recently used (most recent first, capped). */
    public fun markRecent(path: String) {
        recents.remove(path)
        recents.add(0, path)
        while (recents.size > MAX_RECENTS) recents.removeAt(recents.lastIndex)
    }

    /** Recent paths, most recent first. */
    public fun recentPaths(): List<String> = recents.toList()

    /** Recent items that still exist, most recent first. */
    public fun recentItems(): List<AssetItem> {
        val byPath = refreshFlags(items).associateBy { it.path }
        return recents.mapNotNull { byPath[it] }
    }

    /** Selects [path]; [additive] extends the multi-selection. */
    public fun select(
        path: String,
        additive: Boolean = false,
    ) {
        if (!additive) selection.clear()
        selection.add(path)
        markRecent(path)
    }

    /** Toggles [path] in the multi-selection. */
    public fun toggleSelect(path: String) {
        if (!selection.remove(path)) selection.add(path)
    }

    public fun clearSelection() {
        selection.clear()
    }

    /** Selected paths in selection order. */
    public fun selectedPaths(): List<String> = selection.toList()

    public fun isSelected(path: String): Boolean = path in selection

    /** Selected items that still exist. */
    public fun selectedItems(): List<AssetItem> {
        val byPath = refreshFlags(items).associateBy { it.path }
        return selection.mapNotNull { byPath[it] }
    }

    /** Total bytes of the current selection. */
    public fun selectedBytes(): Long = selectedItems().sumOf { it.sizeBytes }

    private fun toItem(entry: ProjectEntry): AssetItem {
        val kind = AssetKind.forName(entry.kind) ?: AssetKind.forPath(entry.path)
        return AssetItem(
            entry = entry,
            kind = kind,
            fileName = entry.path.substringAfterLast('/'),
            folder = entry.path.substringBeforeLast('/', ""),
            favourite = entry.path in favourites,
        )
    }

    private fun refreshFlags(source: List<AssetItem>): List<AssetItem> =
        source.map { item ->
            val favourite = item.path in favourites
            if (item.favourite == favourite) item else item.copy(favourite = favourite)
        }

    public companion object {
        public const val MAX_RECENTS: Int = 24

        /**
         * Fuzzy subsequence score of [query] against [path]: 0 when the
         * query is not a subsequence. Bonuses for word-boundary hits,
         * consecutive runs and file-name matches; penalty for gaps. This
         * is the classic fzf-style scoring, kept small and deterministic.
         */
        public fun fuzzyScore(
            query: String,
            path: String,
        ): Int {
            val needle = query.lowercase().filter { !it.isWhitespace() }
            if (needle.isEmpty()) return 0
            val haystack = path.lowercase()
            val fileNameStart = haystack.lastIndexOf('/') + 1
            var score = 0
            var searchFrom = 0
            var previousMatch = -2
            for (char in needle) {
                val found = haystack.indexOf(char, searchFrom)
                if (found < 0) return 0
                score += 10
                if (found == previousMatch + 1) score += 15
                if (found == 0 || haystack[found - 1] in "/_-. ") score += 12
                if (found >= fileNameStart) score += 6
                score -= minOf(8, found - searchFrom)
                previousMatch = found
                searchFrom = found + 1
            }
            if (haystack.contains(needle)) score += 40
            return maxOf(1, score)
        }
    }
}

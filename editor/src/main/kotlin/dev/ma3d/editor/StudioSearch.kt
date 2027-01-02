package dev.ma3d.editor

import java.text.Normalizer

/*
 * Global Studio search (wave 8): one query across everything the session
 * actually holds — scene nodes, source assets, open scripts, visual-graph
 * nodes, component schemas and palette commands.
 *
 * The index is rebuilt from live models on every open (see
 * [StudioSearchIndex.fromSession]); it never caches a seeded catalogue,
 * so a node renamed a second ago is found under its new name and not its
 * old one. Matching is accent-folded (a Spanish user typing "jerarquia"
 * finds "Jerarquía"), token-based with subsequence fallback, and ranked
 * deterministically: exact title, title prefix, word prefix, substring,
 * subsequence — ties broken by kind priority then title, so captures and
 * tests see a stable order.
 *
 * No AI: ranking is the documented scoring table in [StudioSearchIndex],
 * inspectable through [StudioSearchHit.score] and [StudioSearchHit.matchedOn].
 */

/** What a [SearchDocument] points at; activation is the GUI's job. */
public enum class SearchKind(
    public val priority: Int,
    public val titleKey: String,
) {
    NODE(0, "search.kind.node"),
    ASSET(1, "search.kind.asset"),
    COMMAND(2, "search.kind.command"),
    VISUAL_NODE(3, "search.kind.visualNode"),
    SCRIPT(4, "search.kind.script"),
    COMPONENT(5, "search.kind.component"),
    PANEL(6, "search.kind.panel"),
}

/**
 * One searchable thing. [targetId] is kind-specific: node path, asset
 * path, command id, visual node id, script path, component name or panel
 * id — exactly what the GUI needs to activate the hit.
 */
public data class SearchDocument(
    public val kind: SearchKind,
    public val targetId: String,
    public val title: String,
    public val subtitle: String = "",
    public val keywords: List<String> = emptyList(),
) {
    init {
        require(targetId.isNotBlank()) { "search target id must not be blank" }
        require(title.isNotBlank()) { "search title must not be blank" }
    }
}

/** One ranked result; [matchedOn] names the field that produced the score. */
public data class StudioSearchHit(
    public val document: SearchDocument,
    public val score: Int,
    public val matchedOn: String,
) {
    public val kind: SearchKind get() = document.kind
    public val title: String get() = document.title
}

/** Query options: kind filter, result cap and recent-hit boosting. */
public data class SearchOptions(
    public val kinds: Set<SearchKind> = emptySet(),
    public val limit: Int = 40,
    public val recentTargetIds: List<String> = emptyList(),
) {
    init {
        require(limit >= 1) { "search limit must be positive" }
    }
}

/**
 * Immutable index over [documents]. Build it from the live session with
 * [fromSession] or from explicit documents in tools/tests.
 */
public class StudioSearchIndex(
    documents: List<SearchDocument>,
) {
    private val documents: List<SearchDocument> = documents.distinctBy { it.kind to it.targetId }
    private val foldedTitles: List<String> = this.documents.map { fold(it.title) }
    private val foldedSubtitles: List<String> = this.documents.map { fold(it.subtitle) }
    private val foldedKeywords: List<List<String>> =
        this.documents.map { document -> document.keywords.map { fold(it) } }

    public val size: Int get() = documents.size

    public fun documents(): List<SearchDocument> = documents

    public fun countByKind(): Map<SearchKind, Int> = documents.groupingBy { it.kind }.eachCount().toSortedMap(compareBy { it.priority })

    /**
     * Ranked hits for [query]. An empty query returns the recent targets
     * (in recency order) followed by kind-priority order — the palette's
     * "just opened" state — never a fabricated suggestion list.
     */
    public fun search(
        query: String,
        options: SearchOptions = SearchOptions(),
    ): List<StudioSearchHit> {
        val pool =
            documents.indices.filter { index ->
                options.kinds.isEmpty() || documents[index].kind in options.kinds
            }
        val needle = fold(query.trim())
        if (needle.isEmpty()) {
            val recentRank = options.recentTargetIds.withIndex().associate { it.value to it.index }
            return pool
                .sortedWith(
                    compareBy<Int> { recentRank[documents[it].targetId] ?: Int.MAX_VALUE }
                        .thenBy { documents[it].kind.priority }
                        .thenBy { foldedTitles[it] },
                ).take(options.limit)
                .map { StudioSearchHit(documents[it], 0, "recent") }
        }
        val tokens = needle.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val hits = mutableListOf<StudioSearchHit>()
        for (index in pool) {
            val scored = scoreDocument(index, needle, tokens) ?: continue
            val recentBoost =
                if (documents[index].targetId in options.recentTargetIds) RECENT_BOOST else 0
            hits += StudioSearchHit(documents[index], scored.first + recentBoost, scored.second)
        }
        return hits
            .sortedWith(
                compareByDescending<StudioSearchHit> { it.score }
                    .thenBy { it.kind.priority }
                    .thenBy { fold(it.title) }
                    .thenBy { it.document.targetId },
            ).take(options.limit)
    }

    /** Hits grouped by kind, groups in priority order, hits ranked inside. */
    public fun searchGrouped(
        query: String,
        options: SearchOptions = SearchOptions(),
    ): List<Pair<SearchKind, List<StudioSearchHit>>> =
        search(query, options.copy(limit = maxOf(options.limit, documents.size)))
            .groupBy { it.kind }
            .entries
            .sortedBy { it.key.priority }
            .map { it.key to it.value.take(options.limit) }

    private fun scoreDocument(
        index: Int,
        needle: String,
        tokens: List<String>,
    ): Pair<Int, String>? {
        val title = foldedTitles[index]
        val subtitle = foldedSubtitles[index]
        val keywords = foldedKeywords[index]
        // Every token must match somewhere; the weakest token caps the
        // score so "crate red" does not rank a plain "crate" first.
        var weakest = Int.MAX_VALUE
        var matchedOn = "title"
        for (token in tokens) {
            val (score, field) =
                when {
                    title == token -> SCORE_EXACT to "title"
                    title.startsWith(token) -> SCORE_PREFIX to "title"
                    title.split(' ', '/', '_', '-').any { it.startsWith(token) } ->
                        SCORE_WORD_PREFIX to "title"
                    token in title -> SCORE_SUBSTRING to "title"
                    keywords.any { it == token || it.startsWith(token) } -> SCORE_KEYWORD to "keyword"
                    token in subtitle -> SCORE_SUBTITLE to "subtitle"
                    keywords.any { token in it } -> SCORE_KEYWORD_SUB to "keyword"
                    isSubsequence(token, title) -> SCORE_SUBSEQUENCE to "title"
                    else -> return null
                }
            if (score < weakest) {
                weakest = score
                matchedOn = field
            }
        }
        // Whole-query bonuses keep multi-word exact titles on top.
        val bonus =
            when {
                title == needle -> SCORE_EXACT
                title.startsWith(needle) -> SCORE_PREFIX / 2
                needle in title -> SCORE_SUBSTRING / 2
                else -> 0
            }
        // Shorter titles win ties inside a band (less noise around match).
        val lengthPenalty = minOf(20, title.length / 4)
        return (weakest + bonus - lengthPenalty) to matchedOn
    }

    public companion object {
        public const val SCORE_EXACT: Int = 1000
        public const val SCORE_PREFIX: Int = 800
        public const val SCORE_WORD_PREFIX: Int = 650
        public const val SCORE_SUBSTRING: Int = 500
        public const val SCORE_KEYWORD: Int = 420
        public const val SCORE_SUBTITLE: Int = 300
        public const val SCORE_KEYWORD_SUB: Int = 240
        public const val SCORE_SUBSEQUENCE: Int = 150
        public const val RECENT_BOOST: Int = 60

        /** Lowercases and strips diacritics: "Jerarquía" -> "jerarquia". */
        public fun fold(text: String): String {
            val decomposed = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
            return decomposed.replace(Regex("\\p{Mn}+"), "")
        }

        /** True when every char of [needle] appears in [haystack] in order. */
        public fun isSubsequence(
            needle: String,
            haystack: String,
        ): Boolean {
            if (needle.isEmpty()) return true
            var cursor = 0
            for (char in haystack) {
                if (char == needle[cursor]) {
                    cursor++
                    if (cursor == needle.length) return true
                }
            }
            return false
        }

        /**
         * Builds the index from the live models the GUI owns. Every
         * argument is optional so headless tools index what they have;
         * panels and component schemas are static catalogues and are
         * included unless [includeCatalogues] is false.
         */
        @Suppress("LongParameterList") // one optional source per Studio surface
        public fun fromSession(
            session: EditorSession? = null,
            assets: AssetStudioSession? = null,
            visualGraph: VisualGraph? = null,
            commands: List<StudioCommand> = emptyList(),
            panelIds: List<String> = emptyList(),
            locale: StudioLocale = StudioLocale.EN,
            includeCatalogues: Boolean = true,
        ): StudioSearchIndex {
            val documents = mutableListOf<SearchDocument>()
            if (session != null) {
                for (entry in session.hierarchy()) {
                    documents +=
                        SearchDocument(
                            kind = SearchKind.NODE,
                            targetId = entry.path,
                            title = entry.node.name,
                            subtitle = entry.path,
                            keywords = listOf("node", "nodo", "entity", "entidad"),
                        )
                }
                for (path in session.scriptPaths()) {
                    val document = session.script(path)
                    documents +=
                        SearchDocument(
                            kind = SearchKind.SCRIPT,
                            targetId = path,
                            title = path.substringAfterLast('/'),
                            subtitle = path,
                            keywords =
                                listOf("rotlang", "script") +
                                    if (document?.isDirty == true) listOf("dirty", "unsaved") else emptyList(),
                        )
                }
            }
            if (assets != null) {
                for (asset in assets.allAssets()) {
                    documents +=
                        SearchDocument(
                            kind = SearchKind.ASSET,
                            targetId = asset.path,
                            title = asset.path.substringAfterLast('/'),
                            subtitle = asset.path,
                            keywords =
                                listOf(asset.kind.name.lowercase(), "asset", "recurso") +
                                    if (assets.isBroken(asset.path)) listOf("broken", "roto") else emptyList(),
                        )
                }
            }
            if (visualGraph != null) {
                for (node in visualGraph.nodes) {
                    val descriptor = VisualNodeCatalog.descriptor(node.kind)
                    documents +=
                        SearchDocument(
                            kind = SearchKind.VISUAL_NODE,
                            targetId = node.id,
                            title = descriptor.titleFor(node),
                            subtitle = "${visualGraph.name} / ${node.id}",
                            keywords = listOf(node.kind.name.lowercase(), descriptor.category.title.lowercase()),
                        )
                }
            }
            for (command in commands) {
                documents +=
                    SearchDocument(
                        kind = SearchKind.COMMAND,
                        targetId = command.id,
                        title = command.title,
                        subtitle = command.category,
                        keywords = command.keywords + command.id.split('.'),
                    )
            }
            if (includeCatalogues) {
                for (schema in ComponentSchemas.all) {
                    documents +=
                        SearchDocument(
                            kind = SearchKind.COMPONENT,
                            targetId = schema.name,
                            title = schema.title,
                            subtitle = schema.category,
                            keywords =
                                listOf(schema.name.lowercase(), "component", "componente") +
                                    schema.fields.map { it.name.lowercase() },
                        )
                }
            }
            for (panelId in panelIds) {
                documents +=
                    SearchDocument(
                        kind = SearchKind.PANEL,
                        targetId = panelId,
                        title = StudioStrings.panelTitle(locale, panelId),
                        subtitle = panelId,
                        keywords = listOf("panel", panelId.lowercase()),
                    )
            }
            return StudioSearchIndex(documents)
        }
    }
}

/**
 * Recent-search memory: queries and activated targets, most recent
 * first, with a compact persistence format. The GUI stores it in the
 * workspace file; nothing leaves the machine.
 */
public class SearchHistory(
    public val capacity: Int = 24,
) {
    private val queries = mutableListOf<String>()
    private val targets = mutableListOf<String>()

    init {
        require(capacity >= 1) { "history capacity must be positive" }
    }

    public fun recordQuery(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return
        queries.removeAll { it.equals(trimmed, ignoreCase = true) }
        queries.add(0, trimmed)
        while (queries.size > capacity) queries.removeAt(queries.lastIndex)
    }

    public fun recordTarget(targetId: String) {
        if (targetId.isBlank()) return
        targets.remove(targetId)
        targets.add(0, targetId)
        while (targets.size > capacity) targets.removeAt(targets.lastIndex)
    }

    public fun recentQueries(): List<String> = queries.toList()

    public fun recentTargets(): List<String> = targets.toList()

    public fun clear() {
        queries.clear()
        targets.clear()
    }

    /** `q=…;t=…` with `|` separators; values are percent-escaped. */
    public fun encode(): String =
        "q=" + queries.joinToString("|") { escape(it) } +
            ";t=" + targets.joinToString("|") { escape(it) }

    public fun decode(text: String) {
        clear()
        for (part in text.split(';')) {
            val fields = part.split('=', limit = 2)
            if (fields.size != 2 || fields[1].isEmpty()) continue
            val values = fields[1].split('|').map { unescape(it) }.filter { it.isNotBlank() }
            when (fields[0].trim()) {
                "q" -> queries.addAll(values.take(capacity))
                "t" -> targets.addAll(values.take(capacity))
            }
        }
    }

    private fun escape(value: String): String =
        value
            .replace("%", "%25")
            .replace("|", "%7C")
            .replace(";", "%3B")
            .replace("=", "%3D")

    private fun unescape(value: String): String =
        value
            .replace("%3D", "=")
            .replace("%3B", ";")
            .replace("%7C", "|")
            .replace("%25", "%")
}

/**
 * Stateful search-panel model: query, kind filter, navigator and
 * history over a rebuildable [StudioSearchIndex]. The GUI rebuilds the
 * index when the panel opens or the session revision changes, then this
 * model owns the interaction state.
 */
public class StudioSearchModel(
    index: StudioSearchIndex = StudioSearchIndex(emptyList()),
) {
    public var index: StudioSearchIndex = index
        private set

    public var query: String = ""
        private set

    public var kindFilter: SearchKind? = null
        private set

    public val history: SearchHistory = SearchHistory()
    public val navigator: ListNavigator = ListNavigator(pageSize = 14)

    private var cachedHits: List<StudioSearchHit> = emptyList()
    private var cacheKey: String = ""

    /** Replaces the index (session changed); query and filter survive. */
    public fun rebuild(next: StudioSearchIndex) {
        index = next
        cacheKey = ""
        refreshNavigator()
    }

    public fun setQuery(value: String) {
        if (value == query) return
        query = value
        navigator.resetHighlight()
        refreshNavigator()
    }

    public fun setKindFilter(kind: SearchKind?) {
        if (kind == kindFilter) return
        kindFilter = kind
        navigator.resetHighlight()
        refreshNavigator()
    }

    /** Cycles the kind filter through kinds present in the index, then all. */
    public fun cycleKindFilter(): SearchKind? {
        val present = index.countByKind().keys.toList()
        val next =
            when (val current = kindFilter) {
                null -> present.firstOrNull()
                else -> present.getOrNull(present.indexOf(current) + 1)
            }
        setKindFilter(next)
        return next
    }

    public fun hits(): List<StudioSearchHit> {
        val key = query + "|" + (kindFilter?.name ?: "all") + "|" + index.size
        if (key != cacheKey) {
            cacheKey = key
            cachedHits =
                index.search(
                    query,
                    SearchOptions(
                        kinds = kindFilter?.let { setOf(it) } ?: emptySet(),
                        recentTargetIds = history.recentTargets(),
                    ),
                )
        }
        return cachedHits
    }

    public fun groupedHits(): List<Pair<SearchKind, List<StudioSearchHit>>> =
        hits()
            .groupBy { it.kind }
            .entries
            .sortedBy { it.key.priority }
            .map { it.key to it.value }

    public fun highlighted(): StudioSearchHit? = hits().getOrNull(navigator.highlightedIndex)

    /** Confirms the highlighted hit, recording query and target. */
    public fun confirm(): StudioSearchHit? {
        val hit = highlighted() ?: return null
        history.recordQuery(query)
        history.recordTarget(hit.document.targetId)
        cacheKey = ""
        return hit
    }

    public fun handleKey(key: PaletteKey): StudioSearchHit? =
        when (key) {
            PaletteKey.ENTER -> confirm()
            PaletteKey.ESCAPE -> {
                setQuery("")
                setKindFilter(null)
                null
            }
            else -> {
                navigator.handleKey(key)
                null
            }
        }

    private fun refreshNavigator() {
        navigator.setItemCount(hits().size)
    }
}

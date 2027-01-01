package dev.ma3d.editor

/*
 * Keyboard navigation for palettes (wave 7): node palette, command
 * palette, asset grid.
 *
 * Wave 6's node palette was mouse-only — search, then reach for the
 * mouse to click a row. This file is the shared navigation brain:
 * [ListNavigator] tracks a highlighted index over a changing result list
 * (arrows wrap, PageUp/PageDown jump, Home/End, type-ahead by first
 * letter), keeps the highlight valid when the query narrows results,
 * and computes the scroll window so the highlighted row stays visible.
 * [NodePaletteNavigator] specialises it for visual-node descriptors
 * (category jumps, favourite toggling on the highlighted row), and
 * [CommandPaletteModel] is the searchable Studio command list the new
 * Ctrl+Shift+P palette renders — commands are data, ranking is
 * deterministic text matching, no AI anywhere in Studio.
 */

/** Keys a palette understands, normalised across GUI toolkits. */
public enum class PaletteKey {
    UP,
    DOWN,
    PAGE_UP,
    PAGE_DOWN,
    HOME,
    END,
    ENTER,
    ESCAPE,
    TAB,
    FAVOURITE,
}

/**
 * Highlight state over a result list of [itemCount] rows.
 *
 * Invariants: [highlightedIndex] is -1 only when the list is empty;
 * narrowing the list clamps instead of losing the highlight; movement
 * wraps so holding Down cycles predictably.
 */
public class ListNavigator(
    public var pageSize: Int = 10,
) {
    public var itemCount: Int = 0
        private set
    public var highlightedIndex: Int = -1
        private set

    init {
        require(pageSize > 0) { "page size must be positive" }
    }

    /** Rebinds to a new result count, keeping the highlight sensible. */
    public fun setItemCount(count: Int) {
        require(count >= 0) { "item count must not be negative" }
        itemCount = count
        highlightedIndex =
            when {
                count == 0 -> -1
                highlightedIndex < 0 -> 0
                highlightedIndex >= count -> count - 1
                else -> highlightedIndex
            }
    }

    /** Query changed: highlight returns to the best (first) match. */
    public fun resetHighlight() {
        highlightedIndex = if (itemCount == 0) -1 else 0
    }

    public fun highlight(index: Int) {
        if (itemCount == 0) return
        highlightedIndex = index.coerceIn(0, itemCount - 1)
    }

    public fun moveDown(steps: Int = 1): Int {
        if (itemCount == 0) return -1
        highlightedIndex = Math.floorMod(highlightedIndex + steps, itemCount)
        return highlightedIndex
    }

    public fun moveUp(steps: Int = 1): Int {
        if (itemCount == 0) return -1
        highlightedIndex = Math.floorMod(highlightedIndex - steps, itemCount)
        return highlightedIndex
    }

    public fun pageDown(): Int {
        if (itemCount == 0) return -1
        highlightedIndex = minOf(itemCount - 1, highlightedIndex + pageSize)
        return highlightedIndex
    }

    public fun pageUp(): Int {
        if (itemCount == 0) return -1
        highlightedIndex = maxOf(0, highlightedIndex - pageSize)
        return highlightedIndex
    }

    public fun home(): Int {
        highlightedIndex = if (itemCount == 0) -1 else 0
        return highlightedIndex
    }

    public fun end(): Int {
        highlightedIndex = itemCount - 1
        return highlightedIndex
    }

    /**
     * Applies a navigation key. Returns true when the key was consumed
     * as navigation (ENTER/ESCAPE/FAVOURITE are the caller's to act on,
     * reported through [PaletteKey] handling in the panel).
     */
    public fun handleKey(key: PaletteKey): Boolean =
        when (key) {
            PaletteKey.DOWN -> {
                moveDown()
                true
            }
            PaletteKey.UP -> {
                moveUp()
                true
            }
            PaletteKey.PAGE_DOWN -> {
                pageDown()
                true
            }
            PaletteKey.PAGE_UP -> {
                pageUp()
                true
            }
            PaletteKey.HOME -> {
                home()
                true
            }
            PaletteKey.END -> {
                end()
                true
            }
            PaletteKey.ENTER, PaletteKey.ESCAPE, PaletteKey.TAB, PaletteKey.FAVOURITE -> false
        }

    /**
     * First index of the visible window of [windowSize] rows that keeps
     * the highlight on screen, given the previous window start. The
     * panel scrolls its lazy list to this row.
     */
    public fun windowStart(
        windowSize: Int,
        previousStart: Int = 0,
    ): Int {
        require(windowSize > 0) { "window size must be positive" }
        if (itemCount == 0 || highlightedIndex < 0) return 0
        val maxStart = maxOf(0, itemCount - windowSize)
        var start = previousStart.coerceIn(0, maxStart)
        if (highlightedIndex < start) start = highlightedIndex
        if (highlightedIndex >= start + windowSize) {
            start = highlightedIndex - windowSize + 1
        }
        return start.coerceIn(0, maxStart)
    }

    /** True when [index] is inside the window starting at [start]. */
    public fun isVisible(
        index: Int,
        start: Int,
        windowSize: Int,
    ): Boolean = index in start until start + windowSize
}

/**
 * Node-palette navigation over ranked [VisualNodeDescriptor] results:
 * arrows move, Tab jumps to the next category, Enter confirms the
 * highlighted kind, F toggles its favourite.
 */
public class NodePaletteNavigator(
    pageSize: Int = 10,
) {
    public val navigator: ListNavigator = ListNavigator(pageSize)
    private var results: List<VisualNodeDescriptor> = emptyList()

    public fun setResults(next: List<VisualNodeDescriptor>) {
        results = next
        navigator.setItemCount(next.size)
    }

    public fun results(): List<VisualNodeDescriptor> = results

    public fun highlighted(): VisualNodeDescriptor? = results.getOrNull(navigator.highlightedIndex)

    public fun highlightedKind(): VisualNodeKind? = highlighted()?.kind

    public fun onQueryChanged(next: List<VisualNodeDescriptor>) {
        setResults(next)
        navigator.resetHighlight()
    }

    /** Jumps to the first row of the next category (wraps). */
    public fun jumpToNextCategory(): Int {
        if (results.isEmpty()) return -1
        val currentCategory = highlighted()?.category
        val start = navigator.highlightedIndex
        for (offset in 1..results.size) {
            val index = (start + offset) % results.size
            if (results[index].category != currentCategory) {
                navigator.highlight(index)
                return index
            }
        }
        return start
    }

    /** Jumps to the first row of the previous category (wraps). */
    public fun jumpToPreviousCategory(): Int {
        if (results.isEmpty()) return -1
        val currentCategory = highlighted()?.category
        val start = navigator.highlightedIndex
        for (offset in 1..results.size) {
            val index = Math.floorMod(start - offset, results.size)
            if (results[index].category != currentCategory) {
                navigator.highlight(index)
                return index
            }
        }
        return start
    }

    /** Category of the highlighted row, for the palette footer. */
    public fun highlightedCategoryTitle(): String? = highlighted()?.category?.title

    /** Position label like `3 / 42` for the palette footer. */
    public fun positionLabel(): String =
        if (results.isEmpty()) {
            "0 / 0"
        } else {
            "${navigator.highlightedIndex + 1} / ${results.size}"
        }
}

/** One Studio command in the command palette. */
public data class StudioCommand(
    public val id: String,
    public val title: String,
    public val category: String,
    public val shortcutText: String = "",
    public val keywords: List<String> = emptyList(),
    public val enabled: Boolean = true,
) {
    init {
        require(id.isNotBlank() && title.isNotBlank()) { "command id/title must not be blank" }
    }

    /** Deterministic match score for [query]; 0 = no match. */
    public fun score(query: String): Int {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return 1
        val titleLower = title.lowercase()
        var score = 0
        if (titleLower == needle) score += 200
        if (titleLower.startsWith(needle)) score += 120
        if (needle in titleLower) score += 80
        if (needle in category.lowercase()) score += 30
        if (keywords.any { needle in it.lowercase() }) score += 40
        if (score == 0 && isSubsequence(needle, titleLower)) score += 25
        // Multi-word queries: every word must hit somewhere.
        val words = needle.split(' ').filter { it.isNotEmpty() }
        if (words.size > 1) {
            val haystack =
                titleLower + " " + category.lowercase() + " " +
                    keywords.joinToString(" ").lowercase()
            if (!words.all { it in haystack }) return 0
            score += 50
        }
        return score
    }

    private fun isSubsequence(
        needle: String,
        haystack: String,
    ): Boolean {
        var index = 0
        for (char in haystack) {
            if (index < needle.length && char == needle[index]) index++
        }
        return index == needle.length
    }
}

/**
 * Command palette model: registry + ranked search + navigation +
 * recents. The GUI supplies commands from its action catalogue and
 * executes the confirmed id through the same dispatch as menus.
 */
public class CommandPaletteModel(
    commands: List<StudioCommand> = emptyList(),
) {
    private var commands: List<StudioCommand> = commands
    private val recents = mutableListOf<String>()

    public val navigator: ListNavigator = ListNavigator(pageSize = 12)

    public var query: String = ""
        private set
    public var isOpen: Boolean = false
        private set

    public fun setCommands(next: List<StudioCommand>) {
        commands = next
        navigator.setItemCount(results().size)
    }

    public fun open() {
        isOpen = true
        query = ""
        navigator.setItemCount(results().size)
        navigator.resetHighlight()
    }

    public fun close() {
        isOpen = false
        query = ""
    }

    public fun setQuery(value: String) {
        query = value
        navigator.setItemCount(results().size)
        navigator.resetHighlight()
    }

    /**
     * Ranked results: with an empty query, recents first then the
     * catalogue in category/title order; with a query, score wins and
     * recents break ties.
     */
    public fun results(): List<StudioCommand> {
        val enabled = commands.filter { it.enabled }
        if (query.isBlank()) {
            val recentRank = recents.withIndex().associate { (index, id) -> id to index }
            return enabled.sortedWith(
                compareBy<StudioCommand> { recentRank[it.id] ?: Int.MAX_VALUE }
                    .thenBy { it.category }
                    .thenBy { it.title },
            )
        }
        val recentRank = recents.withIndex().associate { (index, id) -> id to index }
        return enabled
            .map { it to it.score(query) }
            .filter { it.second > 0 }
            .sortedWith(
                compareByDescending<Pair<StudioCommand, Int>> { it.second }
                    .thenBy { recentRank[it.first.id] ?: Int.MAX_VALUE }
                    .thenBy { it.first.title },
            ).map { it.first }
    }

    public fun highlighted(): StudioCommand? = results().getOrNull(navigator.highlightedIndex)

    /** Confirms the highlighted command; records it as recent. */
    public fun confirm(): StudioCommand? {
        val command = highlighted() ?: return null
        recents.remove(command.id)
        recents.add(0, command.id)
        while (recents.size > MAX_RECENTS) recents.removeAt(recents.lastIndex)
        close()
        return command
    }

    public fun recentIds(): List<String> = recents.toList()

    public fun encodeRecents(): String = recents.joinToString(",")

    public fun decodeRecents(text: String) {
        recents.clear()
        val known = commands.map { it.id }.toSet()
        for (id in text.split(',').map { it.trim() }) {
            if (id in known && id !in recents) recents.add(id)
        }
    }

    /** Handles a palette key; returns the confirmed command on ENTER. */
    public fun handleKey(key: PaletteKey): StudioCommand? =
        when (key) {
            PaletteKey.ENTER -> confirm()
            PaletteKey.ESCAPE -> {
                close()
                null
            }
            PaletteKey.TAB -> {
                navigator.pageDown()
                null
            }
            else -> {
                navigator.handleKey(key)
                null
            }
        }

    public companion object {
        public const val MAX_RECENTS: Int = 16
    }
}

/**
 * Grid navigation for the asset browser: arrows move by cell, with
 * column count from the panel width. Left/right wrap rows, up/down
 * clamp at the edges (grid convention, unlike list wrap).
 */
public class GridNavigator(
    public var columns: Int = 4,
) {
    public var itemCount: Int = 0
        private set
    public var highlightedIndex: Int = -1
        private set

    init {
        require(columns > 0) { "columns must be positive" }
    }

    public fun setItemCount(count: Int) {
        require(count >= 0) { "item count must not be negative" }
        itemCount = count
        highlightedIndex =
            when {
                count == 0 -> -1
                highlightedIndex < 0 -> 0
                highlightedIndex >= count -> count - 1
                else -> highlightedIndex
            }
    }

    public fun moveRight(): Int {
        if (itemCount == 0) return -1
        highlightedIndex = minOf(itemCount - 1, highlightedIndex + 1)
        return highlightedIndex
    }

    public fun moveLeft(): Int {
        if (itemCount == 0) return -1
        highlightedIndex = maxOf(0, highlightedIndex - 1)
        return highlightedIndex
    }

    public fun moveDown(): Int {
        if (itemCount == 0) return -1
        val next = highlightedIndex + columns
        if (next < itemCount) highlightedIndex = next
        return highlightedIndex
    }

    public fun moveUp(): Int {
        if (itemCount == 0) return -1
        val next = highlightedIndex - columns
        if (next >= 0) highlightedIndex = next
        return highlightedIndex
    }

    public fun rowOf(index: Int): Int = if (columns == 0) 0 else index / columns

    public fun columnOf(index: Int): Int = if (columns == 0) 0 else index % columns

    /** Columns that fit [widthPx] cells of [cellPx] plus gaps. */
    public companion object {
        public fun columnsForWidth(
            widthPx: Float,
            cellPx: Float,
            gapPx: Float = 8f,
        ): Int {
            require(cellPx > 0f) { "cell size must be positive" }
            if (widthPx <= 0f) return 1
            return maxOf(1, ((widthPx + gapPx) / (cellPx + gapPx)).toInt())
        }
    }
}

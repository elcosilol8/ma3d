package dev.ma3d.a11y

/*
 * Deeper screen-reader interaction: browse-mode virtual cursor, heading and
 * landmark navigation, table navigation, focus traps, roving tabindex,
 * type-ahead, verbosity profiles and live-region coalescing.
 *
 * These are the interaction patterns TalkBack/VoiceOver/NVDA users expect;
 * modeling them here means a game menu behaves like a native app on every
 * platform instead of each platform layer reinventing (and breaking) them.
 */

/** Verbosity: how much the reader says per node. */
public enum class Verbosity {
    /** Label and state only; for experienced users in familiar menus. */
    LOW,

    /** Label, state, role. The default. */
    MEDIUM,

    /** Everything, including hints and position in list. */
    HIGH,
}

/** Applies a verbosity profile to node speech. */
public object VerboseSpeech {
    public fun describe(
        node: SemanticsNode,
        verbosity: Verbosity,
        languageTag: String = "en",
        positionInList: Int? = null,
        listSize: Int? = null,
    ): String =
        when (verbosity) {
            Verbosity.LOW -> {
                val parts = mutableListOf<String>()
                if (node.label.isNotBlank()) parts += node.label
                node.stateDescription?.let { parts += it }
                parts.joinToString(", ")
            }
            Verbosity.MEDIUM ->
                SpeechText.describe(node.copy(hint = null), languageTag)
            Verbosity.HIGH ->
                SpeechText.describe(node, languageTag, positionInList, listSize)
        }
}

/**
 * Browse-mode virtual cursor over the semantics tree: sequential reading
 * that includes non-focusable text (headings, paragraphs), plus quick jumps
 * by heading, link, button or landmark — the H/K/B keys of desktop readers
 * and the rotor of VoiceOver.
 */
public class VirtualCursor(
    root: SemanticsNode,
) {
    private val readingOrder: List<SemanticsNode> = flatten(root)

    public var index: Int = 0
        private set

    public val size: Int get() = readingOrder.size

    public val current: SemanticsNode? get() = readingOrder.getOrNull(index)

    private fun flatten(root: SemanticsNode): List<SemanticsNode> {
        val order = mutableListOf<SemanticsNode>()

        fun visit(node: SemanticsNode) {
            // Containers are transparent unless they carry a label (landmark).
            if (node.role != SemanticsRole.CONTAINER || node.label.isNotBlank()) {
                order += node
            }
            node.children.forEach(::visit)
        }
        visit(root)
        return order
    }

    /** Moves to the next readable node; false at the end (no wrap). */
    public fun next(): Boolean {
        if (index >= readingOrder.size - 1) return false
        index++
        return true
    }

    public fun previous(): Boolean {
        if (index <= 0) return false
        index--
        return true
    }

    public fun first(): Boolean {
        if (readingOrder.isEmpty()) return false
        index = 0
        return true
    }

    public fun last(): Boolean {
        if (readingOrder.isEmpty()) return false
        index = readingOrder.size - 1
        return true
    }

    /** Jumps to the next node with [role], wrapping around; false if none. */
    public fun nextOfRole(role: SemanticsRole): Boolean {
        if (readingOrder.isEmpty()) return false
        for (step in 1..readingOrder.size) {
            val candidate = (index + step) % readingOrder.size
            if (readingOrder[candidate].role == role) {
                index = candidate
                return true
            }
        }
        return false
    }

    public fun previousOfRole(role: SemanticsRole): Boolean {
        if (readingOrder.isEmpty()) return false
        for (step in 1..readingOrder.size) {
            val candidate = (index - step).mod(readingOrder.size)
            if (readingOrder[candidate].role == role) {
                index = candidate
                return true
            }
        }
        return false
    }

    public fun nextHeading(): Boolean = nextOfRole(SemanticsRole.HEADING)

    public fun nextButton(): Boolean = nextOfRole(SemanticsRole.BUTTON)

    public fun nextLink(): Boolean = nextOfRole(SemanticsRole.LINK)

    /** Landmarks are labeled containers/dialogs (navigation, main, HUD). */
    public fun nextLandmark(): Boolean {
        if (readingOrder.isEmpty()) return false
        for (step in 1..readingOrder.size) {
            val candidate = (index + step) % readingOrder.size
            val node = readingOrder[candidate]
            if ((node.role == SemanticsRole.CONTAINER || node.role == SemanticsRole.DIALOG) &&
                node.label.isNotBlank()
            ) {
                index = candidate
                return true
            }
        }
        return false
    }

    /** Moves the cursor to a node id (e.g. after focus changes). */
    public fun moveTo(id: String): Boolean {
        val found = readingOrder.indexOfFirst { it.id == id }
        if (found < 0) return false
        index = found
        return true
    }

    /** All headings with their positions, for a headings list dialog. */
    public fun headings(): List<Pair<Int, SemanticsNode>> =
        readingOrder
            .withIndex()
            .filter { it.value.role == SemanticsRole.HEADING }
            .map { it.index to it.value }

    /** Speech for the current node at a verbosity level. */
    public fun speak(
        verbosity: Verbosity = Verbosity.MEDIUM,
        languageTag: String = "en",
    ): String? = current?.let { VerboseSpeech.describe(it, verbosity, languageTag) }
}

/** A data table exposed to screen readers (inventory, leaderboards). */
public class SemanticsTable(
    public val rowHeaders: List<String>,
    public val columnHeaders: List<String>,
    public val cells: List<List<String>>,
) {
    init {
        require(cells.all { it.size == columnHeaders.size }) {
            "every row must have ${columnHeaders.size} cells"
        }
        require(rowHeaders.size == cells.size) { "row header count must match rows" }
    }

    public val rowCount: Int get() = cells.size
    public val columnCount: Int get() = columnHeaders.size

    public var row: Int = 0
        private set
    public var column: Int = 0
        private set

    /** Moves the cell cursor, clamped to the table; returns speech text. */
    public fun moveTo(
        newRow: Int,
        newColumn: Int,
        languageTag: String = "en",
    ): String {
        row = newRow.coerceIn(0, maxOf(0, rowCount - 1))
        column = newColumn.coerceIn(0, maxOf(0, columnCount - 1))
        return speak(languageTag)
    }

    public fun moveRight(languageTag: String = "en"): String = moveTo(row, column + 1, languageTag)

    public fun moveLeft(languageTag: String = "en"): String = moveTo(row, column - 1, languageTag)

    public fun moveDown(languageTag: String = "en"): String = moveTo(row + 1, column, languageTag)

    public fun moveUp(languageTag: String = "en"): String = moveTo(row - 1, column, languageTag)

    /**
     * Speech for the current cell with its headers: "Sword, Damage, 42" —
     * without headers a table cell is meaningless when read aloud.
     */
    public fun speak(languageTag: String = "en"): String {
        if (rowCount == 0 || columnCount == 0) {
            return if (languageTag.startsWith("es")) "tabla vacía" else "empty table"
        }
        val parts = mutableListOf<String>()
        rowHeaders.getOrNull(row)?.takeIf { it.isNotBlank() }?.let { parts += it }
        columnHeaders.getOrNull(column)?.takeIf { it.isNotBlank() }?.let { parts += it }
        parts += cells[row][column]
        val spanish = languageTag.startsWith("es")
        parts +=
            if (spanish) {
                "fila ${row + 1} de $rowCount, columna ${column + 1} de $columnCount"
            } else {
                "row ${row + 1} of $rowCount, column ${column + 1} of $columnCount"
            }
        return parts.joinToString(", ")
    }
}

/**
 * Focus trap for modal dialogs: Tab cycles inside the dialog, Escape
 * requests close, and focus returns to the element that opened it. This is
 * the pattern whose absence makes dialogs unusable with a keyboard/reader.
 */
public class FocusTrap(
    focusableIds: List<String>,
    public val returnFocusId: String? = null,
) {
    private val ids: List<String> = focusableIds.distinct()

    public var currentId: String? = ids.firstOrNull()
        private set
    public var isActive: Boolean = true
        private set

    public val size: Int get() = ids.size

    /** Tab: next focusable inside the trap, wrapping at the end. */
    public fun next(): String? {
        if (!isActive || ids.isEmpty()) return null
        val index = ids.indexOf(currentId)
        currentId = ids[(index + 1).mod(ids.size)]
        return currentId
    }

    /** Shift+Tab: previous focusable, wrapping at the start. */
    public fun previous(): String? {
        if (!isActive || ids.isEmpty()) return null
        val index = ids.indexOf(currentId)
        currentId = ids[(index - 1).mod(ids.size)]
        return currentId
    }

    /** True when [id] is inside the trap (outside focus must be redirected). */
    public fun contains(id: String): Boolean = id in ids

    /**
     * Handles an outside focus attempt: returns the id focus should be
     * redirected to (the trap's current), or null when focus is inside.
     */
    public fun redirectOutsideFocus(id: String): String? = if (isActive && id !in ids) currentId else null

    /** Closes the trap; returns where focus should go back to. */
    public fun close(): String? {
        isActive = false
        return returnFocusId
    }
}

/**
 * Roving tabindex for composite widgets (toolbars, tab lists, grids): only
 * one child is in the Tab order; arrow keys move within the widget. Home/
 * End jump to the edges, PageUp/PageDown move by a page.
 */
public class RovingTabindex(
    itemIds: List<String>,
    public val columns: Int = 1,
    public val wrap: Boolean = true,
) {
    private val ids: List<String> = itemIds.distinct()

    public var activeIndex: Int = 0
        private set

    public val size: Int get() = ids.size
    public val activeId: String? get() = ids.getOrNull(activeIndex)

    /** Tabindex value for an item: 0 for the active one, -1 for the rest. */
    public fun tabindexOf(id: String): Int = if (id == activeId) 0 else -1

    public fun moveRight(): String? = moveBy(1)

    public fun moveLeft(): String? = moveBy(-1)

    public fun moveDown(): String? = moveBy(columns)

    public fun moveUp(): String? = moveBy(-columns)

    public fun moveBy(delta: Int): String? {
        if (ids.isEmpty()) return null
        activeIndex =
            if (wrap) {
                (activeIndex + delta).mod(ids.size)
            } else {
                (activeIndex + delta).coerceIn(0, ids.size - 1)
            }
        return activeId
    }

    public fun home(): String? {
        activeIndex = 0
        return activeId
    }

    public fun end(): String? {
        activeIndex = maxOf(0, ids.size - 1)
        return activeId
    }

    public fun pageDown(pageSize: Int = 10): String? = moveBy(pageSize)

    public fun pageUp(pageSize: Int = 10): String? = moveBy(-pageSize)

    /** Activates an item directly (click), making it the tab stop. */
    public fun activate(id: String): Boolean {
        val index = ids.indexOf(id)
        if (index < 0) return false
        activeIndex = index
        return true
    }
}

/**
 * Type-ahead in lists/menus: typing "sw" jumps to "Sword". Repeated same
 * letter cycles through items starting with it (native list behavior); the
 * buffer expires after a pause.
 */
public class TypeAhead(
    public val timeoutMillis: Long = 800L,
) {
    private var buffer: String = ""
    private var lastKeyMillis: Long = 0L

    public val currentBuffer: String get() = buffer

    /**
     * Feeds one typed character; returns the index to select, or -1.
     * [labels] are the item labels, [currentIndex] the current selection.
     */
    public fun onChar(
        char: Char,
        labels: List<String>,
        currentIndex: Int,
        nowMillis: Long,
    ): Int {
        if (labels.isEmpty()) return -1
        if (nowMillis - lastKeyMillis > timeoutMillis) {
            buffer = ""
        }
        lastKeyMillis = nowMillis
        val repeatedSameLetter =
            buffer.length == 1 && buffer[0].equals(char, ignoreCase = true)
        buffer = if (repeatedSameLetter) buffer else buffer + char
        val searchFrom = if (repeatedSameLetter || buffer.length == 1) currentIndex + 1 else currentIndex
        for (step in 0 until labels.size) {
            val candidate = (searchFrom + step).mod(labels.size)
            if (labels[candidate].startsWith(buffer, ignoreCase = true)) {
                return candidate
            }
        }
        return -1
    }

    public fun reset() {
        buffer = ""
    }
}

/** Politeness of a live region, mirroring ARIA aria-live. */
public enum class LivePoliteness {
    OFF,
    POLITE,
    ASSERTIVE,
}

/**
 * Live-region announcer with coalescing: rapid updates to the same region
 * (health bar, score, download progress) collapse into the latest value
 * instead of queueing a speech backlog; assertive regions interrupt.
 * Minimum interval per region prevents speech flooding during combat.
 */
public class LiveRegionAnnouncer(
    public val minIntervalMillis: Long = 1_200L,
) {
    private data class RegionState(
        var politeness: LivePoliteness,
        var lastAnnouncedMillis: Long = Long.MIN_VALUE / 2,
        var pendingText: String? = null,
        var lastText: String? = null,
    )

    private val regions = LinkedHashMap<String, RegionState>()
    private val spoken = mutableListOf<String>()

    public fun register(
        regionId: String,
        politeness: LivePoliteness,
    ) {
        regions[regionId] = RegionState(politeness)
    }

    /**
     * Offers an update; returns the text to speak now, or null when it was
     * coalesced into the pending slot (call [flush] periodically).
     */
    public fun update(
        regionId: String,
        text: String,
        nowMillis: Long,
    ): String? {
        val region = regions[regionId] ?: return null
        if (region.politeness == LivePoliteness.OFF) return null
        if (text == region.lastText) return null
        val due = nowMillis - region.lastAnnouncedMillis >= minIntervalMillis
        if (region.politeness == LivePoliteness.ASSERTIVE || due) {
            region.lastAnnouncedMillis = nowMillis
            region.lastText = text
            region.pendingText = null
            spoken += text
            return text
        }
        region.pendingText = text
        return null
    }

    /** Speaks pending coalesced updates whose interval has elapsed. */
    public fun flush(nowMillis: Long): List<String> {
        val ready = mutableListOf<String>()
        for (region in regions.values) {
            val pending = region.pendingText ?: continue
            if (nowMillis - region.lastAnnouncedMillis >= minIntervalMillis) {
                region.pendingText = null
                region.lastText = pending
                region.lastAnnouncedMillis = nowMillis
                spoken += pending
                ready += pending
            }
        }
        return ready
    }

    public fun spokenHistory(): List<String> = spoken.toList()

    public fun pendingCount(): Int = regions.values.count { it.pendingText != null }
}

/** Reading-order audit: catches semantics trees a reader would mangle. */
public object ReadingOrderAudit {
    public data class Finding(
        public val nodeId: String,
        public val problem: String,
    )

    public fun audit(root: SemanticsNode): List<Finding> {
        val findings = mutableListOf<Finding>()
        val seenIds = HashSet<String>()
        var headingCount = 0

        fun visit(
            node: SemanticsNode,
            depth: Int,
        ) {
            if (!seenIds.add(node.id)) {
                findings += Finding(node.id, "duplicate semantics id")
            }
            if (node.focusable &&
                node.enabled &&
                node.label.isBlank() &&
                node.role != SemanticsRole.CONTAINER
            ) {
                findings += Finding(node.id, "focusable node without a label")
            }
            if (node.role == SemanticsRole.IMAGE && node.label.isBlank()) {
                findings += Finding(node.id, "image without alternative text")
            }
            if (node.role == SemanticsRole.HEADING) headingCount++
            if (depth > 12) {
                findings += Finding(node.id, "semantics tree deeper than 12 levels")
            }
            node.children.forEach { visit(it, depth + 1) }
        }
        visit(root, 0)
        if (headingCount == 0) {
            findings += Finding(root.id, "screen has no heading")
        }
        return findings
    }

    /** Focus order ids, for comparing against the visual order in tests. */
    public fun focusOrderIds(root: SemanticsNode): List<String> = root.focusOrder().map { it.id }
}

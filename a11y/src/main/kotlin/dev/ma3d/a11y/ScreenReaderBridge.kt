package dev.ma3d.a11y

import kotlin.math.ceil

/*
 * Screen-reader bridge depth: semantics diffing, structured navigation,
 * speech pacing, braille output and caption quality.
 *
 * [SemanticsNode] + [AnnouncementQueue] model what to say; this file
 * models how a real screen reader (TalkBack/VoiceOver/Narrator) consumes
 * a changing game UI:
 *
 * - the tree changes every frame, so announcements must come from a
 *   *diff* (what appeared, vanished, changed state), not from re-reading
 *   the whole screen;
 * - when the focused element disappears (dialog closes, enemy dies),
 *   focus must land somewhere sensible, never nowhere;
 * - players navigate by headings/links/controls, not only linearly;
 * - speech takes time: long text is chunked, duration is estimated so
 *   polite announcements do not pile up behind a paragraph;
 * - braille displays get grade-1 cells wrapped to the display width;
 * - captions are audited for reading speed and speaker identification.
 *
 * Pure and deterministic: the platform layer forwards results to
 * TalkBack/VoiceOver, nothing here talks to an OS API.
 */

/** One change between two semantics trees. */
public sealed interface SemanticsChange {
    public val nodeId: String

    public data class Added(
        public override val nodeId: String,
        public val node: SemanticsNode,
    ) : SemanticsChange

    public data class Removed(
        public override val nodeId: String,
        public val node: SemanticsNode,
    ) : SemanticsChange

    public data class LabelChanged(
        public override val nodeId: String,
        public val oldLabel: String,
        public val newLabel: String,
    ) : SemanticsChange

    public data class StateChanged(
        public override val nodeId: String,
        public val oldState: String?,
        public val newState: String?,
    ) : SemanticsChange

    public data class ValueChanged(
        public override val nodeId: String,
        public val oldPercent: Float?,
        public val newPercent: Float?,
    ) : SemanticsChange

    public data class EnabledChanged(
        public override val nodeId: String,
        public val nowEnabled: Boolean,
    ) : SemanticsChange
}

/** Diffs semantics trees by node id and turns changes into speech. */
public object SemanticsDiff {
    private fun flatten(root: SemanticsNode): Map<String, SemanticsNode> {
        val nodes = LinkedHashMap<String, SemanticsNode>()

        fun visit(node: SemanticsNode) {
            nodes[node.id] = node
            node.children.forEach(::visit)
        }
        visit(root)
        return nodes
    }

    /** Parent id per node id, for focus restoration. */
    public fun parents(root: SemanticsNode): Map<String, String> {
        val parents = LinkedHashMap<String, String>()

        fun visit(node: SemanticsNode) {
            for (child in node.children) {
                parents[child.id] = node.id
                visit(child)
            }
        }
        visit(root)
        return parents
    }

    public fun diff(
        oldRoot: SemanticsNode,
        newRoot: SemanticsNode,
    ): List<SemanticsChange> {
        val oldNodes = flatten(oldRoot)
        val newNodes = flatten(newRoot)
        val changes = mutableListOf<SemanticsChange>()
        for ((id, node) in newNodes) {
            val previous = oldNodes[id]
            if (previous == null) {
                changes += SemanticsChange.Added(id, node)
                continue
            }
            if (previous.label != node.label) {
                changes += SemanticsChange.LabelChanged(id, previous.label, node.label)
            }
            if (previous.stateDescription != node.stateDescription) {
                changes +=
                    SemanticsChange.StateChanged(id, previous.stateDescription, node.stateDescription)
            }
            if (previous.valuePercent != node.valuePercent) {
                changes += SemanticsChange.ValueChanged(id, previous.valuePercent, node.valuePercent)
            }
            if (previous.enabled != node.enabled) {
                changes += SemanticsChange.EnabledChanged(id, node.enabled)
            }
        }
        for ((id, node) in oldNodes) {
            if (id !in newNodes) changes += SemanticsChange.Removed(id, node)
        }
        return changes
    }

    /**
     * Announcements worth speaking for [changes]: dialog/heading
     * appearances and state/value changes of the focused node speak;
     * routine additions/removals elsewhere stay silent (the player
     * discovers them by navigating). Value changes coalesce per node.
     */
    public fun announcementsFor(
        changes: List<SemanticsChange>,
        focusedId: String?,
        languageTag: String = "en",
    ): List<Announcement> {
        val spanish = languageTag.startsWith("es")
        val announcements = mutableListOf<Announcement>()
        for (change in changes) {
            when (change) {
                is SemanticsChange.Added -> {
                    if (change.node.role == SemanticsRole.DIALOG ||
                        change.node.role == SemanticsRole.HEADING
                    ) {
                        announcements +=
                            Announcement(
                                text = SpeechText.describe(change.node, languageTag),
                                priority = AnnouncementPriority.POLITE,
                                queuedAtMillis = 0L,
                                coalesceKey = "added:${change.nodeId}",
                            )
                    }
                }
                is SemanticsChange.StateChanged -> {
                    if (change.nodeId == focusedId && change.newState != null) {
                        announcements +=
                            Announcement(
                                text = change.newState,
                                priority = AnnouncementPriority.POLITE,
                                queuedAtMillis = 0L,
                                coalesceKey = "state:${change.nodeId}",
                            )
                    }
                }
                is SemanticsChange.ValueChanged -> {
                    if (change.nodeId == focusedId && change.newPercent != null) {
                        announcements +=
                            Announcement(
                                text =
                                    if (spanish) {
                                        "${change.newPercent.toInt()} por ciento"
                                    } else {
                                        "${change.newPercent.toInt()} percent"
                                    },
                                priority = AnnouncementPriority.POLITE,
                                queuedAtMillis = 0L,
                                coalesceKey = "value:${change.nodeId}",
                            )
                    }
                }
                is SemanticsChange.EnabledChanged -> {
                    if (change.nodeId == focusedId) {
                        announcements +=
                            Announcement(
                                text =
                                    when {
                                        change.nowEnabled && spanish -> "habilitado"
                                        change.nowEnabled -> "enabled"
                                        spanish -> "deshabilitado"
                                        else -> "disabled"
                                    },
                                priority = AnnouncementPriority.POLITE,
                                queuedAtMillis = 0L,
                                coalesceKey = "enabled:${change.nodeId}",
                            )
                    }
                }
                is SemanticsChange.LabelChanged, is SemanticsChange.Removed -> Unit
            }
        }
        return announcements
    }

    /**
     * Where focus should go when [focusedId] vanished or became
     * unfocusable: next focusable sibling, else previous, else the
     * nearest focusable ancestor, else the first focusable node.
     * Returns null only when nothing is focusable at all.
     */
    public fun restoreFocus(
        oldRoot: SemanticsNode,
        newRoot: SemanticsNode,
        focusedId: String,
    ): String? {
        val newFocusOrder = newRoot.focusOrder()
        if (newFocusOrder.isEmpty()) return null
        if (newFocusOrder.any { it.id == focusedId }) return focusedId
        val oldOrder = oldRoot.focusOrder().map { it.id }
        val oldIndex = oldOrder.indexOf(focusedId)
        if (oldIndex >= 0) {
            // Next surviving element after the vanished one, in old order.
            for (candidate in oldOrder.drop(oldIndex + 1)) {
                if (newFocusOrder.any { it.id == candidate }) return candidate
            }
            for (candidate in oldOrder.take(oldIndex).reversed()) {
                if (newFocusOrder.any { it.id == candidate }) return candidate
            }
        }
        val parents = parents(oldRoot)
        var ancestor = parents[focusedId]
        while (ancestor != null) {
            if (newFocusOrder.any { it.id == ancestor }) return ancestor
            ancestor = parents[ancestor]
        }
        return newFocusOrder.first().id
    }
}

/** Navigation granularities screen-reader users switch between. */
public enum class NavigationGranularity {
    ALL,
    HEADINGS,
    LINKS,
    CONTROLS,
    LIST_ITEMS,
}

/** Structured navigation over the semantics tree. */
public class SemanticsNavigator(
    public val root: SemanticsNode,
) {
    private fun matches(
        node: SemanticsNode,
        granularity: NavigationGranularity,
    ): Boolean =
        when (granularity) {
            NavigationGranularity.ALL -> node.focusable && node.enabled
            NavigationGranularity.HEADINGS -> node.role == SemanticsRole.HEADING
            NavigationGranularity.LINKS -> node.role == SemanticsRole.LINK && node.enabled
            NavigationGranularity.CONTROLS ->
                node.enabled &&
                    node.role in
                    setOf(
                        SemanticsRole.BUTTON,
                        SemanticsRole.TOGGLE,
                        SemanticsRole.CHECKBOX,
                        SemanticsRole.RADIO,
                        SemanticsRole.SLIDER,
                        SemanticsRole.TEXT_FIELD,
                        SemanticsRole.TAB,
                        SemanticsRole.MENU_ITEM,
                    )
            NavigationGranularity.LIST_ITEMS -> node.role == SemanticsRole.LIST_ITEM
        }

    /** Nodes reachable at [granularity], in reading order. */
    public fun stops(granularity: NavigationGranularity): List<SemanticsNode> {
        val stops = mutableListOf<SemanticsNode>()

        fun visit(node: SemanticsNode) {
            if (matches(node, granularity)) stops += node
            node.children.forEach(::visit)
        }
        visit(root)
        return stops
    }

    /**
     * Next stop after [currentId] at [granularity], wrapping around.
     * When [currentId] is not itself a stop, navigation resumes from
     * its position in reading order.
     */
    public fun next(
        currentId: String?,
        granularity: NavigationGranularity,
        forward: Boolean = true,
    ): SemanticsNode? {
        val stops = stops(granularity)
        if (stops.isEmpty()) return null
        val readingOrder = mutableListOf<String>()

        fun visit(node: SemanticsNode) {
            readingOrder += node.id
            node.children.forEach(::visit)
        }
        visit(root)
        val currentPosition = if (currentId == null) -1 else readingOrder.indexOf(currentId)
        val stopPositions = stops.map { readingOrder.indexOf(it.id) }
        return if (forward) {
            val index = stopPositions.indexOfFirst { it > currentPosition }
            stops[if (index >= 0) index else 0]
        } else {
            val index = stopPositions.indexOfLast { it < currentPosition }
            stops[if (index >= 0) index else stops.size - 1]
        }
    }

    /** "3 of 12" position announcement for a stop at [granularity]. */
    public fun positionDescription(
        nodeId: String,
        granularity: NavigationGranularity,
        languageTag: String = "en",
    ): String? {
        val stops = stops(granularity)
        val index = stops.indexOfFirst { it.id == nodeId }
        if (index < 0) return null
        return if (languageTag.startsWith("es")) {
            "${index + 1} de ${stops.size}"
        } else {
            "${index + 1} of ${stops.size}"
        }
    }
}

/** Speech pacing: duration estimates and sentence chunking. */
public object SpeechPacing {
    /** Typical screen-reader rate; players adjust 0.5x-3x around it. */
    public const val BASE_CHARS_PER_SECOND: Double = 15.0

    public fun estimateMillis(
        text: String,
        rateMultiplier: Double = 1.0,
    ): Long {
        require(rateMultiplier > 0.0) { "rate multiplier must be positive" }
        if (text.isBlank()) return 0L
        val seconds = text.length / (BASE_CHARS_PER_SECOND * rateMultiplier)
        // Sentence pauses add roughly 250ms each.
        val pauses = text.count { it == '.' || it == '!' || it == '?' } * 250L
        return ceil(seconds * 1000.0).toLong() + pauses
    }

    /**
     * Splits long text into speakable chunks at sentence boundaries,
     * then clause boundaries, never mid-word. Each chunk stays under
     * [maxChars] so an assertive announcement can interrupt between
     * chunks instead of waiting for a paragraph.
     */
    public fun chunk(
        text: String,
        maxChars: Int = 180,
    ): List<String> {
        require(maxChars >= 20) { "maxChars is implausibly small" }
        val normalized = text.trim().replace(Regex("\\s+"), " ")
        if (normalized.length <= maxChars) {
            return if (normalized.isEmpty()) emptyList() else listOf(normalized)
        }
        val sentences = splitSentences(normalized)
        val chunks = mutableListOf<String>()
        var current = StringBuilder()
        for (sentence in sentences) {
            if (sentence.length > maxChars) {
                if (current.isNotEmpty()) {
                    chunks += current.toString()
                    current = StringBuilder()
                }
                chunks += splitLongSentence(sentence, maxChars)
                continue
            }
            if (current.isNotEmpty() && current.length + 1 + sentence.length > maxChars) {
                chunks += current.toString()
                current = StringBuilder()
            }
            if (current.isNotEmpty()) current.append(' ')
            current.append(sentence)
        }
        if (current.isNotEmpty()) chunks += current.toString()
        return chunks
    }

    private fun splitSentences(text: String): List<String> {
        val sentences = mutableListOf<String>()
        var start = 0
        for (index in text.indices) {
            val char = text[index]
            if ((char == '.' || char == '!' || char == '?') &&
                (index == text.length - 1 || text[index + 1] == ' ')
            ) {
                sentences += text.substring(start, index + 1).trim()
                start = index + 1
            }
        }
        if (start < text.length) sentences += text.substring(start).trim()
        return sentences.filter { it.isNotEmpty() }
    }

    private fun splitLongSentence(
        sentence: String,
        maxChars: Int,
    ): List<String> {
        val pieces = mutableListOf<String>()
        var rest = sentence
        while (rest.length > maxChars) {
            val window = rest.substring(0, maxChars)
            val breakAt =
                maxOf(
                    window.lastIndexOf(", "),
                    window.lastIndexOf("; "),
                    window.lastIndexOf(" — "),
                    window.lastIndexOf(' '),
                )
            val cut = if (breakAt > maxChars / 3) breakAt + 1 else maxChars
            pieces += rest.substring(0, cut).trim()
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) pieces += rest
        return pieces
    }

    /** Escapes text for SSML so player names cannot inject markup. */
    public fun escapeSsml(text: String): String =
        text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
}

/**
 * Grade-1 (uncontracted) braille for refreshable displays: letters,
 * numbers with the number sign, basic punctuation, capital sign.
 * Output wraps to the display width (commonly 20/40 cells).
 */
public object Braille {
    private val letters: Map<Char, Char> =
        mapOf(
            'a' to '⠁',
            'b' to '⠃',
            'c' to '⠉',
            'd' to '⠙',
            'e' to '⠑',
            'f' to '⠋',
            'g' to '⠛',
            'h' to '⠓',
            'i' to '⠊',
            'j' to '⠚',
            'k' to '⠅',
            'l' to '⠇',
            'm' to '⠍',
            'n' to '⠝',
            'o' to '⠕',
            'p' to '⠏',
            'q' to '⠟',
            'r' to '⠗',
            's' to '⠎',
            't' to '⠞',
            'u' to '⠥',
            'v' to '⠧',
            'w' to '⠺',
            'x' to '⠭',
            'y' to '⠽',
            'z' to '⠵',
            'ñ' to '⠻',
            'á' to '⠷',
            'é' to '⠮',
            'í' to '⠌',
            'ó' to '⠬',
            'ú' to '⠾',
            'ü' to '⠳',
        )

    private val punctuation: Map<Char, Char> =
        mapOf(
            ',' to '⠂',
            ';' to '⠆',
            ':' to '⠒',
            '.' to '⠲',
            '?' to '⠦',
            '!' to '⠖',
            '-' to '⠤',
            '\'' to '⠄',
            '(' to '⠐',
            ')' to '⠐',
            '"' to '⠐',
            '/' to '⠌',
        )

    private const val CAPITAL_SIGN: Char = '⠠'
    private const val NUMBER_SIGN: Char = '⠼'
    private const val BLANK_CELL: Char = '⠀'

    /** Translates [text] to braille cells (one Char per cell). */
    public fun translate(text: String): String {
        val out = StringBuilder()
        var inNumber = false
        for (char in text) {
            when {
                char == ' ' -> {
                    out.append(BLANK_CELL)
                    inNumber = false
                }
                char.isDigit() -> {
                    if (!inNumber) {
                        out.append(NUMBER_SIGN)
                        inNumber = true
                    }
                    // Digits reuse a-j cells: 1=a ... 9=i, 0=j.
                    val letter = if (char == '0') 'j' else 'a' + (char - '1')
                    out.append(letters.getValue(letter))
                }
                char.isUpperCase() -> {
                    inNumber = false
                    out.append(CAPITAL_SIGN)
                    out.append(letters[char.lowercaseChar()] ?: BLANK_CELL)
                }
                letters.containsKey(char) -> {
                    inNumber = false
                    out.append(letters.getValue(char))
                }
                punctuation.containsKey(char) -> {
                    inNumber = false
                    out.append(punctuation.getValue(char))
                }
                else -> {
                    inNumber = false
                    out.append(BLANK_CELL)
                }
            }
        }
        return out.toString()
    }

    /** Wraps translated text to [cellsPerLine], breaking at blanks. */
    public fun wrap(
        text: String,
        cellsPerLine: Int,
    ): List<String> {
        require(cellsPerLine >= 4) { "braille display width is implausibly small" }
        val translated = translate(text)
        if (translated.length <= cellsPerLine) return listOf(translated)
        val lines = mutableListOf<String>()
        var rest = translated
        while (rest.length > cellsPerLine) {
            val window = rest.substring(0, cellsPerLine + 1)
            val blank = window.lastIndexOf(BLANK_CELL)
            val cut = if (blank > cellsPerLine / 3) blank else cellsPerLine
            lines += rest.substring(0, cut).trimEnd(BLANK_CELL)
            rest = rest.substring(cut).trimStart(BLANK_CELL)
        }
        if (rest.isNotEmpty()) lines += rest
        return lines
    }
}

/** One caption cue with speaker and sound-description metadata. */
public data class CaptionCue(
    public val startMillis: Long,
    public val endMillis: Long,
    public val text: String,
    public val speaker: String? = null,
    public val isSoundDescription: Boolean = false,
) {
    init {
        require(endMillis > startMillis) { "caption cue must have positive duration" }
        require(text.isNotBlank()) { "caption cue text must not be blank" }
    }

    public val durationMillis: Long get() = endMillis - startMillis

    /** Characters per second: the reading-speed metric caption QA uses. */
    public val charsPerSecond: Double get() = text.length * 1000.0 / durationMillis

    /** Display form: `[explosion]`, `MARIA: Run!`, plain otherwise. */
    public fun displayText(): String =
        when {
            isSoundDescription -> "[${text.trim().trim('[', ']')}]"
            speaker != null -> "${speaker.uppercase()}: $text"
            else -> text
        }
}

public data class CaptionIssue(
    public val cueIndex: Int,
    public val problem: String,
)

/** Caption quality audit: reading speed, overlaps, gaps, line length. */
public object CaptionAudit {
    public const val MAX_CHARS_PER_SECOND: Double = 20.0
    public const val MIN_DURATION_MILLIS: Long = 800L
    public const val MAX_LINE_CHARS: Int = 42

    public fun audit(cues: List<CaptionCue>): List<CaptionIssue> {
        val issues = mutableListOf<CaptionIssue>()
        val speakers = cues.mapNotNull { it.speaker }.distinct()
        cues.forEachIndexed { index, cue ->
            if (cue.charsPerSecond > MAX_CHARS_PER_SECOND) {
                issues +=
                    CaptionIssue(
                        index,
                        "reading speed ${cue.charsPerSecond.toInt()} cps exceeds $MAX_CHARS_PER_SECOND",
                    )
            }
            if (cue.durationMillis < MIN_DURATION_MILLIS) {
                issues += CaptionIssue(index, "cue shorter than ${MIN_DURATION_MILLIS}ms flashes by")
            }
            if (cue.text.lines().any { it.length > MAX_LINE_CHARS }) {
                issues += CaptionIssue(index, "line longer than $MAX_LINE_CHARS characters")
            }
            if (speakers.size > 1 && cue.speaker == null && !cue.isSoundDescription) {
                issues += CaptionIssue(index, "dialogue without speaker identification")
            }
            val next = cues.getOrNull(index + 1)
            if (next != null && next.startMillis < cue.endMillis) {
                issues += CaptionIssue(index, "overlaps the next cue")
            }
        }
        return issues
    }

    /**
     * Re-times cues so none exceeds the reading-speed limit, pushing
     * later cues forward instead of overlapping them.
     */
    public fun retime(cues: List<CaptionCue>): List<CaptionCue> {
        val result = mutableListOf<CaptionCue>()
        var earliestStart = Long.MIN_VALUE
        for (cue in cues.sortedBy { it.startMillis }) {
            val neededMillis =
                maxOf(
                    cue.durationMillis,
                    MIN_DURATION_MILLIS,
                    ceil(cue.text.length * 1000.0 / MAX_CHARS_PER_SECOND).toLong(),
                )
            val start = maxOf(cue.startMillis, earliestStart)
            val retimed = cue.copy(startMillis = start, endMillis = start + neededMillis)
            result += retimed
            earliestStart = retimed.endMillis
        }
        return result
    }
}

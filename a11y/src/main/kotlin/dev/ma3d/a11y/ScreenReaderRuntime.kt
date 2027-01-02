package dev.ma3d.a11y

import kotlin.math.abs

/*
 * Screen-reader runtime: the stateful layer between a game that
 * produces a semantics tree every frame and a platform screen reader
 * (TalkBack/VoiceOver/Narrator) that speaks it.
 *
 * Existing files model the pieces (SemanticsNode, SemanticsDiff,
 * AnnouncementQueue, VirtualCursor). This file is the runtime that
 * runs them together the way a real session behaves:
 *
 * - frames arrive at 60 Hz, speech does not: tree updates are diffed,
 *   coalesced and rate-limited so the player hears changes, not spam;
 * - focus is owned here and restored when its node vanishes, moves
 *   or becomes disabled, never dropped to nowhere;
 * - actions (click, increment, set value, scroll) route to the game
 *   through a handler and produce the confirmation speech a screen
 *   reader user expects;
 * - rotor-style navigation (headings, buttons, links, landmarks)
 *   jumps by category like TalkBack/VoiceOver users actually move;
 * - bounds-aware audit catches what label checks cannot: focus order
 *   that disagrees with visual order, overlapping targets, and
 *   label-in-name violations for voice control.
 *
 * Pure and deterministic: time is injected, nothing talks to an OS.
 */

/** Bounds of a semantics node in surface pixels. */
public data class SemanticsBounds(
    public val left: Int,
    public val top: Int,
    public val right: Int,
    public val bottom: Int,
) {
    init {
        require(right >= left && bottom >= top) { "bounds must not be inverted" }
    }

    public val width: Int get() = right - left
    public val height: Int get() = bottom - top
    public val centerX: Int get() = (left + right) / 2
    public val centerY: Int get() = (top + bottom) / 2

    public fun overlaps(other: SemanticsBounds): Boolean =
        left < other.right && other.left < right && top < other.bottom && other.top < bottom

    public fun contains(
        x: Int,
        y: Int,
    ): Boolean = x in left until right && y in top until bottom
}

/** A semantics node plus its on-screen bounds, as layout produces it. */
public data class PlacedSemanticsNode(
    public val node: SemanticsNode,
    public val bounds: SemanticsBounds,
)

/** Actions a screen reader can request on a node. */
public enum class ScreenReaderAction {
    CLICK,
    LONG_CLICK,
    INCREMENT,
    DECREMENT,
    SET_VALUE,
    SCROLL_FORWARD,
    SCROLL_BACKWARD,
    FOCUS,
    CLEAR_FOCUS,
    EXPAND,
    COLLAPSE,
    DISMISS,
}

/** Outcome of routing one action to the game. */
public data class ScreenReaderActionResult(
    public val handled: Boolean,
    public val speech: String? = null,
    public val focusNodeId: String? = null,
)

/**
 * Game-side handler for screen-reader actions. Returns true when the
 * action was performed; the runtime then speaks confirmation using
 * the refreshed tree, so handlers only mutate game state.
 */
public fun interface ScreenReaderActionHandler {
    public fun onAction(
        nodeId: String,
        action: ScreenReaderAction,
        valuePercent: Float?,
    ): Boolean
}

/** Rotor categories, mirroring TalkBack/VoiceOver navigation modes. */
public enum class RotorCategory {
    ALL,
    HEADINGS,
    BUTTONS,
    LINKS,
    CONTROLS,
    LANDMARKS,
    TEXT_FIELDS,
}

/**
 * Stateful screen-reader session. Feed it the semantics tree each
 * frame with [submitFrame]; it diffs, keeps focus valid, queues
 * announcements and answers navigation/action requests. Speech is
 * pulled with [nextSpeech] at the platform's pace.
 */
public class ScreenReaderRuntime(
    public var languageTag: String = "en",
    public val minAnnouncementIntervalMillis: Long = 120L,
) {
    private var root: SemanticsNode? = null
    private var placed: Map<String, SemanticsBounds> = emptyMap()
    private val queue = AnnouncementQueue()
    private var lastSpeechAtMillis: Long = Long.MIN_VALUE / 2

    public var focusedNodeId: String? = null
        private set

    /** Frames submitted (diagnostics; most produce no speech). */
    public var framesSubmitted: Long = 0L
        private set

    /** Announcements queued from diffs since creation. */
    public var announcementsQueued: Long = 0L
        private set

    public fun currentRoot(): SemanticsNode? = root

    public fun focusedNode(): SemanticsNode? = focusedNodeId?.let { root?.find(it) }

    public fun boundsOf(nodeId: String): SemanticsBounds? = placed[nodeId]

    /**
     * Submits one frame's tree. Returns the changes detected.
     * First frame establishes the tree silently (the screen reader
     * reads it on entry); later frames announce dialog/heading
     * appearances and focused-node state/value changes, and restore
     * focus when the focused node vanished or became unfocusable.
     */
    public fun submitFrame(
        newRoot: SemanticsNode,
        bounds: Map<String, SemanticsBounds> = emptyMap(),
        nowMillis: Long = 0L,
    ): List<SemanticsChange> {
        framesSubmitted++
        placed = bounds
        val oldRoot = root
        root = newRoot
        if (oldRoot == null) {
            if (focusedNodeId == null) {
                focusedNodeId = newRoot.focusOrder().firstOrNull()?.id
            }
            return emptyList()
        }
        val changes = SemanticsDiff.diff(oldRoot, newRoot)
        val focusableIds = newRoot.focusOrder().map { it.id }
        val previousFocus = focusedNodeId
        if (previousFocus != null && previousFocus !in focusableIds) {
            focusedNodeId = SemanticsDiff.restoreFocus(oldRoot, newRoot, previousFocus)
            if (focusedNodeId != null && focusedNodeId != previousFocus) {
                val node = newRoot.find(focusedNodeId!!)
                if (node != null) {
                    enqueue(
                        SpeechText.describe(node, languageTag),
                        AnnouncementPriority.POLITE,
                        nowMillis,
                        coalesceKey = "focus-restore",
                    )
                }
            }
        }
        for (announcement in SemanticsDiff.announcementsFor(changes, focusedNodeId, languageTag)) {
            enqueue(
                announcement.text,
                announcement.priority,
                nowMillis,
                announcement.coalesceKey,
            )
        }
        return changes
    }

    /** Queues speech directly (game events: pickup, damage, quest). */
    public fun announce(
        text: String,
        priority: AnnouncementPriority = AnnouncementPriority.POLITE,
        nowMillis: Long = 0L,
        coalesceKey: String? = null,
    ) {
        enqueue(text, priority, nowMillis, coalesceKey)
    }

    private fun enqueue(
        text: String,
        priority: AnnouncementPriority,
        nowMillis: Long,
        coalesceKey: String?,
    ) {
        if (text.isBlank()) return
        queue.announce(text, priority, nowMillis, coalesceKey)
        announcementsQueued++
    }

    /**
     * Next utterance for the platform, rate-limited: polite speech
     * waits [minAnnouncementIntervalMillis] between utterances so a
     * burst of diffs does not become a wall of overlapping speech;
     * assertive speech always passes immediately.
     */
    public fun nextSpeech(nowMillis: Long): Announcement? {
        val next = queue.peek(nowMillis) ?: return null
        val assertive = next.priority == AnnouncementPriority.ASSERTIVE
        if (!assertive && nowMillis - lastSpeechAtMillis < minAnnouncementIntervalMillis) {
            return null
        }
        val taken = queue.next(nowMillis) ?: return null
        lastSpeechAtMillis = nowMillis
        queue.finishedSpeaking()
        return taken
    }

    public fun pendingSpeech(): Int = queue.pendingCount

    public fun clearSpeech() {
        queue.clear()
    }

    // -- Navigation ------------------------------------------------------

    /** Nodes reachable in [category], in reading order. */
    public fun rotorStops(category: RotorCategory): List<SemanticsNode> {
        val current = root ?: return emptyList()
        val order = current.focusOrder()
        return when (category) {
            RotorCategory.ALL -> order
            RotorCategory.HEADINGS -> order.filter { it.role == SemanticsRole.HEADING }
            RotorCategory.BUTTONS ->
                order.filter {
                    it.role == SemanticsRole.BUTTON ||
                        it.role == SemanticsRole.TOGGLE ||
                        it.role == SemanticsRole.CHECKBOX ||
                        it.role == SemanticsRole.RADIO
                }
            RotorCategory.LINKS -> order.filter { it.role == SemanticsRole.LINK }
            RotorCategory.CONTROLS ->
                order.filter {
                    it.role == SemanticsRole.SLIDER ||
                        it.role == SemanticsRole.TEXT_FIELD ||
                        it.role == SemanticsRole.TOGGLE ||
                        it.role == SemanticsRole.CHECKBOX
                }
            RotorCategory.LANDMARKS ->
                order.filter {
                    it.role == SemanticsRole.DIALOG ||
                        it.role == SemanticsRole.MENU ||
                        it.role == SemanticsRole.LIST
                }
            RotorCategory.TEXT_FIELDS -> order.filter { it.role == SemanticsRole.TEXT_FIELD }
        }
    }

    /**
     * Moves focus within [category]; wraps. Returns the newly focused
     * node and queues its description, like a swipe in TalkBack.
     */
    public fun navigate(
        category: RotorCategory = RotorCategory.ALL,
        forward: Boolean = true,
        nowMillis: Long = 0L,
    ): SemanticsNode? {
        val stops = rotorStops(category)
        if (stops.isEmpty()) return null
        val currentIndex = stops.indexOfFirst { it.id == focusedNodeId }
        val nextIndex =
            when {
                currentIndex < 0 -> if (forward) 0 else stops.lastIndex
                forward -> (currentIndex + 1) % stops.size
                else -> (currentIndex - 1 + stops.size) % stops.size
            }
        val node = stops[nextIndex]
        focusedNodeId = node.id
        enqueue(
            SpeechText.describe(node, languageTag),
            AnnouncementPriority.POLITE,
            nowMillis,
            coalesceKey = "focus",
        )
        return node
    }

    /** Focuses [nodeId] when it exists and is focusable. */
    public fun focus(
        nodeId: String,
        nowMillis: Long = 0L,
        speak: Boolean = true,
    ): Boolean {
        val node = root?.find(nodeId) ?: return false
        if (!node.focusable || !node.enabled) return false
        focusedNodeId = nodeId
        if (speak) {
            enqueue(
                SpeechText.describe(node, languageTag),
                AnnouncementPriority.POLITE,
                nowMillis,
                coalesceKey = "focus",
            )
        }
        return true
    }

    /** "3 of 12" position of focus within [category], localized. */
    public fun positionDescription(category: RotorCategory = RotorCategory.ALL): String? {
        val stops = rotorStops(category)
        val index = stops.indexOfFirst { it.id == focusedNodeId }
        if (index < 0) return null
        return if (languageTag.startsWith("es")) {
            "elemento ${index + 1} de ${stops.size}"
        } else {
            "item ${index + 1} of ${stops.size}"
        }
    }

    // -- Actions -----------------------------------------------------------

    /**
     * Routes [action] on [nodeId] to [handler] after validating the
     * node can perform it (sliders increment, buttons click, disabled
     * nodes refuse). Confirmation speech is generated from the node
     * state the handler left behind on the next [submitFrame]; the
     * immediate result carries the pre-action description for click
     * feedback when the handler reports success.
     */
    public fun performAction(
        nodeId: String,
        action: ScreenReaderAction,
        handler: ScreenReaderActionHandler,
        valuePercent: Float? = null,
        nowMillis: Long = 0L,
    ): ScreenReaderActionResult {
        val node = root?.find(nodeId) ?: return ScreenReaderActionResult(handled = false)
        if (action == ScreenReaderAction.FOCUS) {
            val ok = focus(nodeId, nowMillis)
            return ScreenReaderActionResult(handled = ok, focusNodeId = focusedNodeId)
        }
        if (action == ScreenReaderAction.CLEAR_FOCUS) {
            if (focusedNodeId == nodeId) focusedNodeId = null
            return ScreenReaderActionResult(handled = true)
        }
        if (!node.enabled) return ScreenReaderActionResult(handled = false)
        if (!canPerform(node, action)) return ScreenReaderActionResult(handled = false)
        if (action == ScreenReaderAction.SET_VALUE &&
            (valuePercent == null || valuePercent !in 0f..100f)
        ) {
            return ScreenReaderActionResult(handled = false)
        }
        val handled = handler.onAction(nodeId, action, valuePercent)
        if (!handled) return ScreenReaderActionResult(handled = false)
        val speech = confirmationSpeech(node, action, valuePercent)
        if (speech != null) {
            enqueue(
                speech,
                AnnouncementPriority.POLITE,
                nowMillis,
                coalesceKey = "action:$nodeId",
            )
        }
        return ScreenReaderActionResult(handled = true, speech = speech, focusNodeId = focusedNodeId)
    }

    /** Whether [node]'s role supports [action] at all. */
    public fun canPerform(
        node: SemanticsNode,
        action: ScreenReaderAction,
    ): Boolean =
        when (action) {
            ScreenReaderAction.CLICK, ScreenReaderAction.LONG_CLICK ->
                node.role in CLICKABLE_ROLES
            ScreenReaderAction.INCREMENT, ScreenReaderAction.DECREMENT,
            ScreenReaderAction.SET_VALUE,
            -> node.role == SemanticsRole.SLIDER || node.role == SemanticsRole.PROGRESS
            ScreenReaderAction.SCROLL_FORWARD, ScreenReaderAction.SCROLL_BACKWARD ->
                node.role == SemanticsRole.LIST ||
                    node.role == SemanticsRole.SLIDER ||
                    node.role == SemanticsRole.CONTAINER
            ScreenReaderAction.EXPAND, ScreenReaderAction.COLLAPSE ->
                node.role == SemanticsRole.MENU ||
                    node.role == SemanticsRole.LIST ||
                    node.role == SemanticsRole.DIALOG
            ScreenReaderAction.DISMISS -> node.role == SemanticsRole.DIALOG
            ScreenReaderAction.FOCUS, ScreenReaderAction.CLEAR_FOCUS -> node.focusable
        }

    private fun confirmationSpeech(
        node: SemanticsNode,
        action: ScreenReaderAction,
        valuePercent: Float?,
    ): String? {
        val spanish = languageTag.startsWith("es")
        return when (action) {
            ScreenReaderAction.INCREMENT, ScreenReaderAction.DECREMENT,
            ScreenReaderAction.SET_VALUE,
            -> {
                val percent = valuePercent ?: node.valuePercent ?: return null
                SpeechText.sliderValue(node.label, percent, languageTag)
            }
            ScreenReaderAction.CLICK ->
                if (node.role == SemanticsRole.TOGGLE || node.role == SemanticsRole.CHECKBOX) {
                    val on = node.stateDescription?.lowercase() in setOf("on", "checked", "sí", "si")
                    when {
                        spanish && on -> "${node.label}, desactivado"
                        spanish -> "${node.label}, activado"
                        on -> "${node.label}, off"
                        else -> "${node.label}, on"
                    }
                } else {
                    null
                }
            ScreenReaderAction.DISMISS -> if (spanish) "Cerrado" else "Dismissed"
            else -> null
        }
    }

    private companion object {
        val CLICKABLE_ROLES: Set<SemanticsRole> =
            setOf(
                SemanticsRole.BUTTON,
                SemanticsRole.TOGGLE,
                SemanticsRole.CHECKBOX,
                SemanticsRole.RADIO,
                SemanticsRole.LINK,
                SemanticsRole.TAB,
                SemanticsRole.MENU_ITEM,
                SemanticsRole.LIST_ITEM,
            )
    }
}

/** One finding from the bounds-aware audit. */
public data class SemanticsAuditFinding(
    public val nodeId: String,
    public val rule: String,
    public val message: String,
)

/**
 * Layout-aware accessibility audit: checks that need bounds, which
 * label/role audits cannot see. Run in Studio/CI over the same tree
 * the runtime speaks, so what is audited is what TalkBack gets.
 */
public object SemanticsLayoutAudit {
    /**
     * Audits [placed] nodes at [density]: touch targets below 48dp,
     * overlapping interactive targets, focus order disagreeing with
     * visual (top-to-bottom, left-to-right) order, nodes partially
     * off-surface, and duplicate labels on different actions
     * (voice-control ambiguity).
     */
    public fun audit(
        placed: List<PlacedSemanticsNode>,
        surfaceWidthPx: Int,
        surfaceHeightPx: Int,
        density: Float,
    ): List<SemanticsAuditFinding> {
        require(density > 0f) { "density must be positive" }
        val findings = mutableListOf<SemanticsAuditFinding>()
        val interactive = placed.filter { it.node.focusable && it.node.enabled }
        val minTargetPx = 48f * density
        for (entry in interactive) {
            val bounds = entry.bounds
            if (bounds.width < minTargetPx || bounds.height < minTargetPx) {
                findings +=
                    SemanticsAuditFinding(
                        entry.node.id,
                        "touch-target",
                        "target '${entry.node.id}' is " +
                            "${(bounds.width / density).toInt()}x" +
                            "${(bounds.height / density).toInt()}dp, below 48dp",
                    )
            }
            if (bounds.left < 0 ||
                bounds.top < 0 ||
                bounds.right > surfaceWidthPx ||
                bounds.bottom > surfaceHeightPx
            ) {
                findings +=
                    SemanticsAuditFinding(
                        entry.node.id,
                        "off-surface",
                        "node '${entry.node.id}' extends beyond the surface",
                    )
            }
            if (entry.node.label.isBlank()) {
                findings +=
                    SemanticsAuditFinding(
                        entry.node.id,
                        "unlabelled",
                        "focusable node '${entry.node.id}' has no label",
                    )
            }
        }
        for (i in interactive.indices) {
            for (j in i + 1 until interactive.size) {
                val a = interactive[i]
                val b = interactive[j]
                if (a.bounds.overlaps(b.bounds)) {
                    findings +=
                        SemanticsAuditFinding(
                            a.node.id,
                            "overlap",
                            "targets '${a.node.id}' and '${b.node.id}' overlap",
                        )
                }
                if (a.node.label.isNotBlank() &&
                    a.node.label.equals(b.node.label, ignoreCase = true) &&
                    a.node.role == b.node.role
                ) {
                    findings +=
                        SemanticsAuditFinding(
                            a.node.id,
                            "duplicate-label",
                            "nodes '${a.node.id}' and '${b.node.id}' share label " +
                                "'${a.node.label}' (voice control cannot tell them apart)",
                        )
                }
            }
        }
        // Focus order (list order) vs visual order (rows, then columns).
        val visualOrder =
            interactive.sortedWith(
                compareBy({ it.bounds.top / ROW_TOLERANCE_PX }, { it.bounds.left }),
            )
        if (visualOrder.map { it.node.id } != interactive.map { it.node.id }) {
            val firstMismatch =
                interactive.indices.firstOrNull {
                    interactive[it].node.id != visualOrder[it].node.id
                }
            if (firstMismatch != null) {
                findings +=
                    SemanticsAuditFinding(
                        interactive[firstMismatch].node.id,
                        "focus-order",
                        "focus order disagrees with visual order at " +
                            "'${interactive[firstMismatch].node.id}'",
                    )
            }
        }
        return findings
    }

    /**
     * Label-in-name (WCAG 2.5.3): the accessible name must contain the
     * visible text, or voice-control users saying what they see fail.
     */
    public fun labelInNameViolations(
        visibleTextByNodeId: Map<String, String>,
        root: SemanticsNode,
    ): List<SemanticsAuditFinding> {
        val findings = mutableListOf<SemanticsAuditFinding>()
        for ((nodeId, visible) in visibleTextByNodeId) {
            val node = root.find(nodeId) ?: continue
            if (visible.isBlank()) continue
            if (!node.label.contains(visible, ignoreCase = true)) {
                findings +=
                    SemanticsAuditFinding(
                        nodeId,
                        "label-in-name",
                        "accessible name '${node.label}' does not contain " +
                            "visible text '$visible'",
                    )
            }
        }
        return findings
    }

    /** Reading-time estimate for the whole tree at [wordsPerMinute]. */
    public fun estimatedReadingMillis(
        root: SemanticsNode,
        languageTag: String = "en",
        wordsPerMinute: Int = 180,
    ): Long {
        require(wordsPerMinute > 0) { "wordsPerMinute must be positive" }
        val words =
            root.focusOrder().sumOf { node ->
                SpeechText.describe(node, languageTag).split(Regex("\\s+")).count { it.isNotBlank() }
            }
        return words * 60_000L / wordsPerMinute
    }

    /** True when two bounds are close enough to be one visual row. */
    public fun sameRow(
        a: SemanticsBounds,
        b: SemanticsBounds,
    ): Boolean = abs(a.centerY - b.centerY) <= ROW_TOLERANCE_PX

    private const val ROW_TOLERANCE_PX: Int = 24
}

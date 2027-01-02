package dev.ma3d.a11y

/**
 * Screen-reader model (a11y/l10n first-class decision): the semantics tree
 * Studio and games expose, announcement queueing with politeness, focus
 * traversal, and speech text generation per widget role.
 *
 * The platform layer maps this model to TalkBack (Android), VoiceOver
 * (later iOS) or desktop screen readers; everything here is pure and
 * testable, and announcements are data the game produces — no telemetry,
 * nothing leaves the device.
 */

public enum class SemanticsRole {
    BUTTON,
    TOGGLE,
    CHECKBOX,
    RADIO,
    SLIDER,
    TEXT_FIELD,
    HEADING,
    TEXT,
    IMAGE,
    LIST,
    LIST_ITEM,
    TAB,
    DIALOG,
    PROGRESS,
    LINK,
    MENU,
    MENU_ITEM,
    CONTAINER,
}

public enum class AnnouncementPriority {
    /** Waits for current speech; routine updates (score, pickup). */
    POLITE,

    /** Interrupts; only for things the player must know now (low health). */
    ASSERTIVE,
}

/**
 * One node of the semantics tree. [stateDescription] carries widget state
 * ("on", "50 percent", "selected"); [valueRange] supports sliders/progress.
 */
public data class SemanticsNode(
    public val id: String,
    public val role: SemanticsRole,
    public val label: String,
    public val hint: String? = null,
    public val stateDescription: String? = null,
    public val enabled: Boolean = true,
    public val focusable: Boolean = true,
    public val valuePercent: Float? = null,
    public val children: List<SemanticsNode> = emptyList(),
) {
    init {
        require(id.isNotBlank()) { "semantics node id must not be blank" }
        require(valuePercent == null || valuePercent in 0f..100f) { "valuePercent must be in [0, 100]" }
    }

    public fun find(id: String): SemanticsNode? {
        if (this.id == id) return this
        for (child in children) {
            child.find(id)?.let { return it }
        }
        return null
    }

    /** Depth-first focusable, enabled nodes in reading order. */
    public fun focusOrder(): List<SemanticsNode> {
        val order = mutableListOf<SemanticsNode>()

        fun visit(node: SemanticsNode) {
            if (node.focusable && node.enabled) order.add(node)
            node.children.forEach(::visit)
        }
        visit(this)
        return order
    }
}

/** Generates the spoken text for a node, per role, in English or Spanish. */
public object SpeechText {
    public fun describe(
        node: SemanticsNode,
        languageTag: String = "en",
        positionInList: Int? = null,
        listSize: Int? = null,
    ): String {
        val spanish = languageTag.startsWith("es")
        val roleName = roleName(node.role, spanish)
        val parts = mutableListOf<String>()
        if (node.label.isNotBlank()) parts.add(node.label)
        node.stateDescription?.let { parts.add(it) }
        if (node.valuePercent != null && (node.role == SemanticsRole.SLIDER || node.role == SemanticsRole.PROGRESS)) {
            parts.add("${node.valuePercent.toInt()}%")
        }
        if (roleName != null) parts.add(roleName)
        if (!node.enabled) parts.add(if (spanish) "deshabilitado" else "disabled")
        if (positionInList != null && listSize != null) {
            parts.add(
                if (spanish) {
                    "elemento $positionInList de $listSize"
                } else {
                    "item $positionInList of $listSize"
                },
            )
        }
        node.hint?.let { parts.add(it) }
        return parts.joinToString(", ")
    }

    private val roleNamesEn: Map<SemanticsRole, String> =
        mapOf(
            SemanticsRole.BUTTON to "button",
            SemanticsRole.TOGGLE to "switch",
            SemanticsRole.CHECKBOX to "checkbox",
            SemanticsRole.RADIO to "radio button",
            SemanticsRole.SLIDER to "slider",
            SemanticsRole.TEXT_FIELD to "text field",
            SemanticsRole.HEADING to "heading",
            SemanticsRole.TAB to "tab",
            SemanticsRole.DIALOG to "dialog",
            SemanticsRole.PROGRESS to "progress",
            SemanticsRole.LINK to "link",
            SemanticsRole.MENU_ITEM to "menu item",
        )

    private val roleNamesEs: Map<SemanticsRole, String> =
        mapOf(
            SemanticsRole.BUTTON to "botón",
            SemanticsRole.TOGGLE to "interruptor",
            SemanticsRole.CHECKBOX to "casilla",
            SemanticsRole.RADIO to "opción",
            SemanticsRole.SLIDER to "control deslizante",
            SemanticsRole.TEXT_FIELD to "campo de texto",
            SemanticsRole.HEADING to "encabezado",
            SemanticsRole.TAB to "pestaña",
            SemanticsRole.DIALOG to "diálogo",
            SemanticsRole.PROGRESS to "progreso",
            SemanticsRole.LINK to "enlace",
            SemanticsRole.MENU_ITEM to "elemento de menú",
        )

    private fun roleName(
        role: SemanticsRole,
        spanish: Boolean,
    ): String? = (if (spanish) roleNamesEs else roleNamesEn)[role]

    /** Slider adjustment announcement after a value change. */
    public fun sliderValue(
        label: String,
        percent: Float,
        languageTag: String = "en",
    ): String =
        if (languageTag.startsWith("es")) {
            "$label, ${percent.toInt()} por ciento"
        } else {
            "$label, ${percent.toInt()} percent"
        }
}

public data class Announcement(
    public val text: String,
    public val priority: AnnouncementPriority,
    public val queuedAtMillis: Long,
    /** Same-key announcements replace pending ones (health updates). */
    public val coalesceKey: String? = null,
)

/**
 * Announcement queue: polite messages wait, assertive interrupt, repeated
 * same-key updates coalesce, and stale polite messages expire instead of
 * narrating ancient history after a loading screen.
 */
public class AnnouncementQueue(
    public val maxPending: Int = 8,
    public val politeExpiryMillis: Long = 6_000L,
) {
    private val pending = ArrayDeque<Announcement>()
    private var speaking: Announcement? = null

    public fun announce(
        text: String,
        priority: AnnouncementPriority = AnnouncementPriority.POLITE,
        nowMillis: Long,
        coalesceKey: String? = null,
    ) {
        require(text.isNotBlank()) { "announcement text must not be blank" }
        if (coalesceKey != null) {
            pending.removeAll { it.coalesceKey == coalesceKey }
        }
        val announcement = Announcement(text, priority, nowMillis, coalesceKey)
        if (priority == AnnouncementPriority.ASSERTIVE) {
            pending.addFirst(announcement)
        } else {
            pending.addLast(announcement)
        }
        while (pending.size > maxPending) {
            // Drop oldest polite first; assertive messages are kept.
            val dropIndex = pending.indexOfFirst { it.priority == AnnouncementPriority.POLITE }
            if (dropIndex >= 0) pending.removeAt(dropIndex) else pending.removeLast()
        }
    }

    /**
     * Next announcement to speak, expiring stale polite ones. The caller
     * speaks it (TTS/platform) and calls [finishedSpeaking] when done;
     * until then [next] returns null for polite, but assertive interrupts.
     */
    public fun next(nowMillis: Long): Announcement? {
        pending.removeAll {
            it.priority == AnnouncementPriority.POLITE &&
                nowMillis - it.queuedAtMillis > politeExpiryMillis
        }
        val head = pending.firstOrNull() ?: return null
        if (speaking != null && head.priority == AnnouncementPriority.POLITE) return null
        pending.removeFirst()
        speaking = head
        return head
    }

    public fun finishedSpeaking() {
        speaking = null
    }

    /** Head announcement without consuming it (rate-limit checks). */
    public fun peek(nowMillis: Long): Announcement? {
        pending.removeAll {
            it.priority == AnnouncementPriority.POLITE &&
                nowMillis - it.queuedAtMillis > politeExpiryMillis
        }
        return pending.firstOrNull()
    }

    public val pendingCount: Int get() = pending.size
    public val isSpeaking: Boolean get() = speaking != null

    public fun clear() {
        pending.clear()
        speaking = null
    }
}

/**
 * Focus traversal over a semantics tree with container scoping (dialogs
 * trap focus), wrap-around, and restoration when the focused node
 * disappears (menu item removed while focused).
 */
public class FocusTraversal(
    private var root: SemanticsNode,
) {
    public var focusedId: String? = null
        private set
    private var trapContainerId: String? = null

    public fun setRoot(newRoot: SemanticsNode) {
        root = newRoot
        if (focusedId != null && currentOrder().none { it.id == focusedId }) {
            // Focused node vanished: land on the first focusable node.
            focusedId = currentOrder().firstOrNull()?.id
        }
    }

    /** Traps focus inside a container (modal dialog); null releases. */
    public fun trapIn(containerId: String?) {
        trapContainerId = containerId
        if (containerId != null && currentOrder().none { it.id == focusedId }) {
            focusedId = currentOrder().firstOrNull()?.id
        }
    }

    public fun currentOrder(): List<SemanticsNode> {
        val scope = trapContainerId?.let { root.find(it) } ?: root
        return scope.focusOrder()
    }

    public fun focus(id: String): Boolean {
        if (currentOrder().none { it.id == id }) return false
        focusedId = id
        return true
    }

    public fun next(wrap: Boolean = true): SemanticsNode? = move(1, wrap)

    public fun previous(wrap: Boolean = true): SemanticsNode? = move(-1, wrap)

    private fun move(
        delta: Int,
        wrap: Boolean,
    ): SemanticsNode? {
        val order = currentOrder()
        if (order.isEmpty()) return null
        val index = order.indexOfFirst { it.id == focusedId }
        val nextIndex =
            when {
                index < 0 -> if (delta > 0) 0 else order.lastIndex
                wrap -> (index + delta).mod(order.size)
                else -> (index + delta).coerceIn(0, order.lastIndex)
            }
        focusedId = order[nextIndex].id
        return order[nextIndex]
    }

    public fun focusedNode(): SemanticsNode? = focusedId?.let { root.find(it) }

    /** Jump to next heading (screen-reader heading navigation). */
    public fun nextHeading(): SemanticsNode? {
        val headings = mutableListOf<SemanticsNode>()

        fun visit(node: SemanticsNode) {
            if (node.role == SemanticsRole.HEADING) headings.add(node)
            node.children.forEach(::visit)
        }
        visit(root)
        if (headings.isEmpty()) return null
        val order = root.focusOrder()
        val focusIndex = order.indexOfFirst { it.id == focusedId }
        val target =
            headings.firstOrNull { heading ->
                order.indexOfFirst { it.id == heading.id } > focusIndex
            } ?: headings.first()
        focusedId = target.id
        return target
    }
}

/** Live-region style game event narration with rate limiting per event type. */
public class GameNarrator(
    private val queue: AnnouncementQueue,
    public val languageTag: String = "en",
    public val minIntervalMillis: Long = 1_500L,
) {
    private val lastNarratedAt = HashMap<String, Long>()
    public var enabled: Boolean = true

    /**
     * Narrates a game event if enabled and not too frequent for its type.
     * Critical events (assertive) bypass the rate limit.
     */
    public fun narrate(
        eventType: String,
        text: String,
        nowMillis: Long,
        priority: AnnouncementPriority = AnnouncementPriority.POLITE,
    ): Boolean {
        if (!enabled) return false
        val last = lastNarratedAt[eventType]
        if (priority == AnnouncementPriority.POLITE && last != null && nowMillis - last < minIntervalMillis) {
            return false
        }
        lastNarratedAt[eventType] = nowMillis
        queue.announce(text, priority, nowMillis, coalesceKey = eventType)
        return true
    }

    /** Directional cue text: "enemy to your left, close" style. */
    public fun directionalCue(
        subject: String,
        bearingDegrees: Float,
        distanceMeters: Float,
    ): String {
        val spanish = languageTag.startsWith("es")
        val direction =
            when {
                bearingDegrees < -135 || bearingDegrees > 135 -> if (spanish) "detrás" else "behind you"
                bearingDegrees < -45 -> if (spanish) "a tu izquierda" else "to your left"
                bearingDegrees > 45 -> if (spanish) "a tu derecha" else "to your right"
                else -> if (spanish) "delante" else "ahead"
            }
        val distance =
            when {
                distanceMeters < 3 -> if (spanish) "muy cerca" else "very close"
                distanceMeters < 10 -> if (spanish) "cerca" else "close"
                distanceMeters < 30 -> if (spanish) "a distancia media" else "medium distance"
                else -> if (spanish) "lejos" else "far"
            }
        return "$subject, $direction, $distance"
    }
}

/** Earcon (audio icon) assignments: distinct cues per event, user-remappable. */
public object Earcons {
    public val defaults: Map<String, String> =
        mapOf(
            "ui.focus" to "tick",
            "ui.confirm" to "confirm",
            "ui.cancel" to "cancel",
            "ui.error" to "error",
            "game.pickup" to "pickup",
            "game.damage" to "damage",
            "game.objective" to "objective",
            "game.low_health" to "heartbeat",
        )

    /** True when every event has a distinct cue (no two events sound the same). */
    public fun allDistinct(assignments: Map<String, String>): Boolean = assignments.values.distinct().size == assignments.size

    public fun conflicts(assignments: Map<String, String>): Map<String, List<String>> =
        assignments.entries
            .groupBy { it.value }
            .filterValues { it.size > 1 }
            .mapValues { (_, entries) -> entries.map { it.key }.sorted() }
}

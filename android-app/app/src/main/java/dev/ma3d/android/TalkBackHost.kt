package dev.ma3d.android

/*
 * TalkBack host model for the GameActivity surface.
 *
 * A game surface is one opaque view to Android; without a virtual
 * view hierarchy TalkBack sees nothing and the game is unplayable
 * with a screen reader. This file owns the pure half of that
 * hierarchy: the semantics tree for the demo scene (heading, live
 * status, burst/pause buttons, zoom slider), accessibility focus,
 * the actions TalkBack can perform on each node, and the
 * announcement queue the activity forwards to
 * `announceForAccessibility`. MainActivity is the thin Android half:
 * an AccessibilityNodeProvider that materializes these nodes as real
 * AccessibilityNodeInfos and routes performAction back here.
 *
 * Strings ship in English and Spanish (first-class locales); the
 * activity picks by device locale. Everything is deterministic and
 * JVM-tested; only the final node materialization needs an emulator.
 */

/** Actions TalkBack (or switch access) can perform on a node. */
public enum class TalkBackAction {
    CLICK,
    ACCESSIBILITY_FOCUS,
    CLEAR_ACCESSIBILITY_FOCUS,
    SCROLL_FORWARD,
    SCROLL_BACKWARD,
    SET_PROGRESS,
}

/** Announcement politeness, mirroring Android live-region modes. */
public enum class AnnouncementPoliteness {
    POLITE,
    ASSERTIVE,
}

/** One queued spoken announcement. */
public data class TalkBackAnnouncement(
    public val text: String,
    public val politeness: AnnouncementPoliteness,
    public val coalesceKey: String? = null,
)

/** Result of performing an action: handled, plus what to announce. */
public data class TalkBackActionResult(
    public val handled: Boolean,
    public val announcement: TalkBackAnnouncement? = null,
    public val focusChangedTo: String? = null,
)

/** Localized strings for the demo semantics tree. */
public data class TalkBackStrings(
    public val heading: String,
    public val statusLabel: String,
    public val burstLabel: String,
    public val burstHint: String,
    public val pauseLabel: String,
    public val resumeLabel: String,
    public val zoomLabel: String,
    public val zoomHint: String,
    public val pausedAnnouncement: String,
    public val resumedAnnouncement: String,
    public val burstAnnouncement: String,
) {
    public companion object {
        public fun forLanguage(languageTag: String): TalkBackStrings = if (languageTag.startsWith("es")) spanish() else english()

        public fun english(): TalkBackStrings =
            TalkBackStrings(
                heading = "Ma3d demo scene",
                statusLabel = "Scene status",
                burstLabel = "Burst",
                burstHint = "Pushes every body away from the centre",
                pauseLabel = "Pause",
                resumeLabel = "Resume",
                zoomLabel = "Zoom",
                zoomHint = "Adjusts camera zoom",
                pausedAnnouncement = "Paused",
                resumedAnnouncement = "Resumed",
                burstAnnouncement = "Burst",
            )

        public fun spanish(): TalkBackStrings =
            TalkBackStrings(
                heading = "Escena de demostración de Ma3d",
                statusLabel = "Estado de la escena",
                burstLabel = "Explosión",
                burstHint = "Empuja todos los cuerpos desde el centro",
                pauseLabel = "Pausar",
                resumeLabel = "Continuar",
                zoomLabel = "Zoom",
                zoomHint = "Ajusta el zoom de la cámara",
                pausedAnnouncement = "Pausado",
                resumedAnnouncement = "Continuado",
                burstAnnouncement = "Explosión",
            )
    }
}

/**
 * Builds the semantics tree for the current scene state. Bounds are
 * real surface pixels split into horizontal bands of at least 48dp
 * (at [density]) so TalkBack touch exploration and the audit agree
 * with what is on screen; the visual scene stays full-surface.
 */
public object DemoSemantics {
    public const val ROOT_ID: String = "root"
    public const val HEADING_ID: String = "heading"
    public const val STATUS_ID: String = "status"
    public const val BURST_ID: String = "burst"
    public const val PAUSE_ID: String = "pause"
    public const val ZOOM_ID: String = "zoom"

    /** Stable virtual view ids for the Android node provider. */
    public val VIRTUAL_IDS: Map<String, Int> =
        mapOf(
            ROOT_ID to 0,
            HEADING_ID to 1,
            STATUS_ID to 2,
            BURST_ID to 3,
            PAUSE_ID to 4,
            ZOOM_ID to 5,
        )

    public fun virtualId(nodeId: String): Int? = VIRTUAL_IDS[nodeId]

    public fun nodeId(virtualId: Int): String? = VIRTUAL_IDS.entries.firstOrNull { it.value == virtualId }?.key

    public fun tree(
        scene: DemoScene,
        strings: TalkBackStrings,
        surfaceWidthPx: Int,
        surfaceHeightPx: Int,
        density: Float,
    ): TalkBackNode {
        val width = surfaceWidthPx.coerceAtLeast(0)
        val height = surfaceHeightPx.coerceAtLeast(0)
        val band = (48f * density.coerceAtLeast(0.5f)).toInt().coerceAtLeast(1)

        fun bounds(row: Int): IntArray {
            val top = (row * band).coerceAtMost(height)
            val bottom = ((row + 1) * band).coerceAtMost(height).coerceAtLeast(top)
            return intArrayOf(0, top, width, bottom)
        }
        val statusText = statusText(scene, strings)
        return TalkBackNode(
            id = ROOT_ID,
            label = strings.heading,
            role = "container",
            focusable = false,
            bounds = intArrayOf(0, 0, width, height),
            children =
                listOf(
                    TalkBackNode(
                        id = HEADING_ID,
                        label = strings.heading,
                        role = "heading",
                        bounds = bounds(0),
                    ),
                    TalkBackNode(
                        id = STATUS_ID,
                        label = strings.statusLabel,
                        role = "text",
                        stateDescription = statusText,
                        bounds = bounds(1),
                    ),
                    TalkBackNode(
                        id = BURST_ID,
                        label = strings.burstLabel,
                        role = "button",
                        hint = strings.burstHint,
                        clickable = true,
                        enabled = !scene.paused,
                        bounds = bounds(2),
                    ),
                    TalkBackNode(
                        id = PAUSE_ID,
                        label = if (scene.paused) strings.resumeLabel else strings.pauseLabel,
                        role = "toggle",
                        stateDescription = if (scene.paused) strings.pausedAnnouncement else null,
                        clickable = true,
                        bounds = bounds(3),
                    ),
                    TalkBackNode(
                        id = ZOOM_ID,
                        label = strings.zoomLabel,
                        role = "slider",
                        hint = strings.zoomHint,
                        valuePercent = scene.zoomPercent(),
                        enabled = !scene.paused,
                        bounds = bounds(4),
                    ),
                ),
        )
    }

    /** Live-region status text: bodies, bursts, pause, zoom. */
    public fun statusText(
        scene: DemoScene,
        strings: TalkBackStrings,
    ): String {
        val spanish = strings.heading.contains("demostración")
        val zoom = scene.zoomPercent().toInt()
        return if (spanish) {
            "${scene.bodyCount} cuerpos, ${scene.burstCount} explosiones, " +
                "zoom $zoom por ciento" + if (scene.paused) ", pausado" else ""
        } else {
            "${scene.bodyCount} bodies, ${scene.burstCount} bursts, " +
                "zoom $zoom percent" + if (scene.paused) ", paused" else ""
        }
    }
}

/**
 * Stateful TalkBack session over the demo scene: current tree,
 * accessibility focus, action routing into the scene, and an
 * announcement queue with coalescing (rapid zoom changes speak once).
 * The activity rebuilds the tree when scene state changes and drains
 * announcements to the platform; focus survives rebuilds by node id,
 * and falls back to the first focusable node when its node vanishes
 * or becomes disabled (pausing disables burst/zoom under focus).
 */
public class TalkBackHost(
    public val scene: DemoScene,
    public var strings: TalkBackStrings = TalkBackStrings.english(),
) {
    public var tree: TalkBackNode = DemoSemantics.tree(scene, strings, 0, 0, 1f)
        private set

    public var focusedNodeId: String? = null
        private set

    private val announcements = ArrayDeque<TalkBackAnnouncement>()

    public val pendingAnnouncements: Int get() = announcements.size

    /** Rebuilds the tree from live scene state; keeps focus if possible. */
    public fun refresh(
        surfaceWidthPx: Int,
        surfaceHeightPx: Int,
        density: Float,
    ): TalkBackNode {
        tree = DemoSemantics.tree(scene, strings, surfaceWidthPx, surfaceHeightPx, density)
        val focusable = TalkBackBridge.focusOrder(tree).map { it.id }
        if (focusedNodeId != null && focusedNodeId !in focusable) {
            focusedNodeId = focusable.firstOrNull()
        }
        return tree
    }

    public fun node(nodeId: String): TalkBackNode? {
        fun visit(node: TalkBackNode): TalkBackNode? {
            if (node.id == nodeId) return node
            for (child in node.children) visit(child)?.let { return it }
            return null
        }
        return visit(tree)
    }

    /** Focus order TalkBack traverses with swipe gestures. */
    public fun focusOrder(): List<TalkBackNode> = TalkBackBridge.focusOrder(tree)

    /** Moves accessibility focus; wraps at both ends like TalkBack. */
    public fun moveFocus(forward: Boolean): String? {
        val order = focusOrder()
        if (order.isEmpty()) return null
        val current = order.indexOfFirst { it.id == focusedNodeId }
        val next =
            when {
                current < 0 -> if (forward) 0 else order.lastIndex
                forward -> (current + 1) % order.size
                else -> (current - 1 + order.size) % order.size
            }
        focusedNodeId = order[next].id
        return focusedNodeId
    }

    /**
     * Performs [action] on [nodeId], mutating the scene for real:
     * burst clicks burst, pause toggles pause, slider scrolls adjust
     * zoom by [ZOOM_SCROLL_STEP_PERCENT]. Disabled nodes refuse.
     * [progressPercent] carries SET_PROGRESS values from TalkBack.
     */
    public fun performAction(
        nodeId: String,
        action: TalkBackAction,
        progressPercent: Float? = null,
    ): TalkBackActionResult {
        val target = node(nodeId) ?: return TalkBackActionResult(handled = false)
        return when (action) {
            TalkBackAction.ACCESSIBILITY_FOCUS -> {
                if (!target.focusable || !target.enabled) {
                    TalkBackActionResult(handled = false)
                } else {
                    focusedNodeId = nodeId
                    TalkBackActionResult(handled = true, focusChangedTo = nodeId)
                }
            }
            TalkBackAction.CLEAR_ACCESSIBILITY_FOCUS -> {
                if (focusedNodeId == nodeId) focusedNodeId = null
                TalkBackActionResult(handled = true)
            }
            TalkBackAction.CLICK -> click(target)
            TalkBackAction.SCROLL_FORWARD -> adjustZoom(target, ZOOM_SCROLL_STEP_PERCENT)
            TalkBackAction.SCROLL_BACKWARD -> adjustZoom(target, -ZOOM_SCROLL_STEP_PERCENT)
            TalkBackAction.SET_PROGRESS -> {
                if (target.id != DemoSemantics.ZOOM_ID || !target.enabled || progressPercent == null) {
                    TalkBackActionResult(handled = false)
                } else {
                    scene.setZoomPercent(progressPercent)
                    announceZoom()
                    TalkBackActionResult(handled = true)
                }
            }
        }
    }

    private fun click(target: TalkBackNode): TalkBackActionResult {
        if (!target.clickable || !target.enabled) return TalkBackActionResult(handled = false)
        return when (target.id) {
            DemoSemantics.BURST_ID -> {
                scene.burstAtCenter()
                enqueue(
                    TalkBackAnnouncement(
                        strings.burstAnnouncement,
                        AnnouncementPoliteness.POLITE,
                        coalesceKey = "burst",
                    ),
                )
                TalkBackActionResult(handled = true)
            }
            DemoSemantics.PAUSE_ID -> {
                scene.setPaused(!scene.paused)
                enqueue(
                    TalkBackAnnouncement(
                        if (scene.paused) strings.pausedAnnouncement else strings.resumedAnnouncement,
                        AnnouncementPoliteness.ASSERTIVE,
                        coalesceKey = "pause",
                    ),
                )
                TalkBackActionResult(handled = true)
            }
            else -> TalkBackActionResult(handled = false)
        }
    }

    private fun adjustZoom(
        target: TalkBackNode,
        deltaPercent: Float,
    ): TalkBackActionResult {
        if (target.id != DemoSemantics.ZOOM_ID || !target.enabled) {
            return TalkBackActionResult(handled = false)
        }
        scene.setZoomPercent(scene.zoomPercent() + deltaPercent)
        announceZoom()
        return TalkBackActionResult(handled = true)
    }

    private fun announceZoom() {
        val percent = scene.zoomPercent().toInt()
        val text =
            if (strings.heading.contains("demostración")) {
                "${strings.zoomLabel}, $percent por ciento"
            } else {
                "${strings.zoomLabel}, $percent percent"
            }
        enqueue(TalkBackAnnouncement(text, AnnouncementPoliteness.POLITE, coalesceKey = "zoom"))
    }

    /** Queues an announcement; same-key polite ones replace pending. */
    public fun enqueue(announcement: TalkBackAnnouncement) {
        require(announcement.text.isNotBlank()) { "announcement text must not be blank" }
        if (announcement.coalesceKey != null) {
            announcements.removeAll { it.coalesceKey == announcement.coalesceKey }
        }
        if (announcement.politeness == AnnouncementPoliteness.ASSERTIVE) {
            announcements.addFirst(announcement)
        } else {
            announcements.addLast(announcement)
        }
        while (announcements.size > MAX_PENDING_ANNOUNCEMENTS) {
            announcements.removeLast()
        }
    }

    /** Next announcement for the platform to speak, or null. */
    public fun nextAnnouncement(): TalkBackAnnouncement? = if (announcements.isEmpty()) null else announcements.removeFirst()

    public fun drainAnnouncements(): List<TalkBackAnnouncement> {
        val drained = announcements.toList()
        announcements.clear()
        return drained
    }

    /** Audit of the current tree at [density]; empty means usable. */
    public fun audit(density: Float): List<String> = TalkBackBridge.audit(tree, density)

    public companion object {
        public const val ZOOM_SCROLL_STEP_PERCENT: Float = 10f
        public const val MAX_PENDING_ANNOUNCEMENTS: Int = 8
    }
}

package dev.ma3d.platformjvm

import kotlin.math.abs

/*
 * Desktop window lifecycle depth: the state machine and policies
 * between AWT/Swing events and a game loop.
 *
 * A desktop window is not a phone activity: it can be iconified,
 * deiconified, maximized, moved across monitors with different DPI,
 * lose focus to a notification, be asked to close with unsaved work,
 * and the machine can sleep under it. Each of those has a correct
 * game response, and most have a classic bug when ignored:
 *
 * - focus loss with keys held -> character runs forever (clear input);
 * - iconified/minimized -> simulation keeps burning CPU/GPU;
 * - resize storm while dragging the corner -> swapchain recreation
 *   per pixel (debounce/coalesce, keep aspect);
 * - close with unsaved progress -> prompt once, veto or confirm;
 * - restore geometry on a monitor that no longer exists -> window
 *   off-screen forever (validate against current monitors);
 * - OS sleep/wake -> clock jump becomes a physics explosion (clamp);
 * - fullscreen toggle -> restore exact prior geometry/mode.
 *
 * Pure models here; SwingWindow forwards real AWT events into them.
 */

/** Window lifecycle states a game loop cares about. */
public enum class DesktopWindowState {
    CREATED,
    SHOWN,
    FOCUSED,
    UNFOCUSED,
    ICONIFIED,
    MAXIMIZED,
    FULLSCREEN,
    CLOSING,
    CLOSED,
}

/** Events the platform window can deliver. */
public enum class DesktopWindowEvent {
    SHOWN,
    FOCUS_GAINED,
    FOCUS_LOST,
    ICONIFIED,
    DEICONIFIED,
    MAXIMIZED,
    RESTORED,
    ENTER_FULLSCREEN,
    EXIT_FULLSCREEN,
    CLOSE_REQUESTED,
    CLOSED,
}

/** What the game should do after a lifecycle transition. */
public data class LifecycleEffects(
    public val clearHeldInput: Boolean = false,
    public val pauseSimulation: Boolean = false,
    public val resumeSimulation: Boolean = false,
    public val releasePointerCapture: Boolean = false,
    public val restorePointerCapture: Boolean = false,
    public val recreateSurface: Boolean = false,
    public val promptBeforeClose: Boolean = false,
)

/**
 * Window lifecycle state machine. Illegal transitions are ignored
 * (AWT delivers duplicate/out-of-order events across platforms);
 * every accepted transition reports its [LifecycleEffects] so the
 * game loop never guesses.
 */
public class DesktopWindowLifecycle {
    public var state: DesktopWindowState = DesktopWindowState.CREATED
        private set

    private var stateBeforeIconify: DesktopWindowState = DesktopWindowState.SHOWN
    private var stateBeforeFullscreen: DesktopWindowState = DesktopWindowState.SHOWN

    /** True while simulation should run (visible and not closing). */
    public val shouldSimulate: Boolean
        get() =
            state == DesktopWindowState.FOCUSED ||
                state == DesktopWindowState.UNFOCUSED ||
                state == DesktopWindowState.MAXIMIZED ||
                state == DesktopWindowState.FULLSCREEN ||
                state == DesktopWindowState.SHOWN

    public val isFocused: Boolean get() = state == DesktopWindowState.FOCUSED

    @Suppress("CyclomaticComplexMethod") // lifecycle transition table
    public fun onEvent(
        event: DesktopWindowEvent,
        hasUnsavedWork: Boolean = false,
    ): LifecycleEffects {
        if (state == DesktopWindowState.CLOSED) return LifecycleEffects()
        return when (event) {
            DesktopWindowEvent.SHOWN -> {
                if (state == DesktopWindowState.CREATED) {
                    state = DesktopWindowState.SHOWN
                    LifecycleEffects(recreateSurface = true)
                } else {
                    LifecycleEffects()
                }
            }
            DesktopWindowEvent.FOCUS_GAINED -> {
                if (state == DesktopWindowState.SHOWN ||
                    state == DesktopWindowState.UNFOCUSED ||
                    state == DesktopWindowState.MAXIMIZED
                ) {
                    state = DesktopWindowState.FOCUSED
                    LifecycleEffects(restorePointerCapture = true)
                } else {
                    LifecycleEffects()
                }
            }
            DesktopWindowEvent.FOCUS_LOST -> {
                if (state == DesktopWindowState.FOCUSED) {
                    state = DesktopWindowState.UNFOCUSED
                    LifecycleEffects(
                        clearHeldInput = true,
                        releasePointerCapture = true,
                    )
                } else {
                    LifecycleEffects()
                }
            }
            DesktopWindowEvent.ICONIFIED -> {
                if (state != DesktopWindowState.ICONIFIED) {
                    stateBeforeIconify = state
                    state = DesktopWindowState.ICONIFIED
                    LifecycleEffects(
                        clearHeldInput = true,
                        pauseSimulation = true,
                        releasePointerCapture = true,
                    )
                } else {
                    LifecycleEffects()
                }
            }
            DesktopWindowEvent.DEICONIFIED -> {
                if (state == DesktopWindowState.ICONIFIED) {
                    state = stateBeforeIconify
                    LifecycleEffects(resumeSimulation = true, recreateSurface = true)
                } else {
                    LifecycleEffects()
                }
            }
            DesktopWindowEvent.MAXIMIZED -> {
                state = DesktopWindowState.MAXIMIZED
                LifecycleEffects(recreateSurface = true)
            }
            DesktopWindowEvent.RESTORED -> {
                if (state == DesktopWindowState.MAXIMIZED ||
                    state == DesktopWindowState.ICONIFIED
                ) {
                    state = DesktopWindowState.SHOWN
                    LifecycleEffects(resumeSimulation = true, recreateSurface = true)
                } else {
                    LifecycleEffects()
                }
            }
            DesktopWindowEvent.ENTER_FULLSCREEN -> {
                if (state != DesktopWindowState.FULLSCREEN) {
                    stateBeforeFullscreen = state
                    state = DesktopWindowState.FULLSCREEN
                    LifecycleEffects(recreateSurface = true, restorePointerCapture = true)
                } else {
                    LifecycleEffects()
                }
            }
            DesktopWindowEvent.EXIT_FULLSCREEN -> {
                if (state == DesktopWindowState.FULLSCREEN) {
                    state = stateBeforeFullscreen
                    LifecycleEffects(recreateSurface = true)
                } else {
                    LifecycleEffects()
                }
            }
            DesktopWindowEvent.CLOSE_REQUESTED -> {
                if (hasUnsavedWork) {
                    LifecycleEffects(promptBeforeClose = true)
                } else {
                    state = DesktopWindowState.CLOSING
                    LifecycleEffects(clearHeldInput = true, pauseSimulation = true)
                }
            }
            DesktopWindowEvent.CLOSED -> {
                state = DesktopWindowState.CLOSED
                LifecycleEffects(clearHeldInput = true, pauseSimulation = true)
            }
        }
    }

    /** Confirms a close that was vetoed for unsaved work. */
    public fun confirmClose(): LifecycleEffects {
        if (state == DesktopWindowState.CLOSED) return LifecycleEffects()
        state = DesktopWindowState.CLOSING
        return LifecycleEffects(clearHeldInput = true, pauseSimulation = true)
    }
}

/**
 * Close guard: one prompt, remembered choice. Repeated close clicks
 * while the prompt is up do not stack dialogs; "save and quit" runs
 * the save exactly once.
 */
public class CloseGuard(
    public var hasUnsavedWork: Boolean = false,
) {
    public enum class Decision { CLOSE_NOW, PROMPT, ALREADY_PROMPTING }

    public var promptOpen: Boolean = false
        private set

    public fun requestClose(): Decision =
        when {
            promptOpen -> Decision.ALREADY_PROMPTING
            hasUnsavedWork -> {
                promptOpen = true
                Decision.PROMPT
            }
            else -> Decision.CLOSE_NOW
        }

    /** User chose save/discard: close proceeds, work flag clears. */
    public fun resolvePrompt(save: Boolean): Boolean {
        if (!promptOpen) return false
        promptOpen = false
        hasUnsavedWork = false
        return save
    }

    /** User cancelled the prompt: window stays, work stays dirty. */
    public fun cancelPrompt() {
        promptOpen = false
    }
}

/**
 * Resize coalescing: dragging a window corner fires dozens of resize
 * events per second; recreating the surface for each is wasteful and
 * flickery. Events accumulate and [poll] emits at most one size per
 * [intervalMillis], always the latest, with aspect-lock support.
 */
public class ResizeCoalescer(
    public val intervalMillis: Long = 50L,
    public val minWidth: Int = 320,
    public val minHeight: Int = 240,
) {
    init {
        require(intervalMillis >= 0L) { "interval must not be negative" }
        require(minWidth > 0 && minHeight > 0) { "minimum size must be positive" }
    }

    private var pending: Pair<Int, Int>? = null
    private var lastEmittedAtMillis: Long = Long.MIN_VALUE / 2
    private var lastEmitted: Pair<Int, Int>? = null

    /** Resize events swallowed by coalescing (diagnostics). */
    public var coalescedEvents: Int = 0
        private set

    public fun onResize(
        width: Int,
        height: Int,
    ) {
        val clamped = maxOf(width, minWidth) to maxOf(height, minHeight)
        if (pending != null) coalescedEvents++
        pending = clamped
    }

    /**
     * Emitted size when the interval elapsed (or [force]), else null.
     * Identical sizes never re-emit (no pointless surface recreation).
     */
    public fun poll(
        nowMillis: Long,
        force: Boolean = false,
    ): Pair<Int, Int>? {
        val candidate = pending ?: return null
        if (!force && nowMillis - lastEmittedAtMillis < intervalMillis) return null
        pending = null
        if (candidate == lastEmitted) return null
        lastEmitted = candidate
        lastEmittedAtMillis = nowMillis
        return candidate
    }

    /** Aspect-locked size fitting inside [width]x[height]. */
    public fun aspectLocked(
        width: Int,
        height: Int,
        aspectWidth: Int,
        aspectHeight: Int,
    ): Pair<Int, Int> {
        require(aspectWidth > 0 && aspectHeight > 0) { "aspect must be positive" }
        val targetAspect = aspectWidth.toFloat() / aspectHeight.toFloat()
        val currentAspect = width.toFloat() / height.toFloat()
        return if (currentAspect > targetAspect) {
            (height * targetAspect).toInt().coerceAtLeast(minWidth) to height
        } else {
            width to (width / targetAspect).toInt().coerceAtLeast(minHeight)
        }
    }

    public fun reset() {
        pending = null
        lastEmitted = null
        coalescedEvents = 0
    }
}

/** Saved window geometry, validated against today's monitors. */
public data class SavedWindowGeometry(
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
    public val maximized: Boolean = false,
    public val monitorId: String = "",
) {
    public fun encode(): String = "$x,$y,$width,$height,${if (maximized) 1 else 0},$monitorId"

    public companion object {
        public fun decode(text: String): SavedWindowGeometry? {
            val parts = text.split(",", limit = 6)
            if (parts.size < 4) return null
            val x = parts[0].toIntOrNull() ?: return null
            val y = parts[1].toIntOrNull() ?: return null
            val width = parts[2].toIntOrNull() ?: return null
            val height = parts[3].toIntOrNull() ?: return null
            if (width <= 0 || height <= 0) return null
            return SavedWindowGeometry(
                x = x,
                y = y,
                width = width,
                height = height,
                maximized = parts.getOrNull(4) == "1",
                monitorId = parts.getOrNull(5) ?: "",
            )
        }
    }
}

/**
 * Validates restored geometry: a window saved on a disconnected
 * monitor or at negative coordinates (some drivers report those for
 * secondary displays) must land visible on a current monitor, sized
 * to fit, with its title bar reachable.
 */
public object WindowRestoreValidator {
    /** Pixels that must stay on-screen for the window to be grabbable. */
    public const val MIN_VISIBLE_PX: Int = 64

    public fun validate(
        saved: SavedWindowGeometry,
        monitors: List<MonitorModel>,
        minWidth: Int = 320,
        minHeight: Int = 240,
    ): SavedWindowGeometry {
        require(monitors.isNotEmpty()) { "at least one monitor is required" }
        val width = saved.width.coerceIn(minWidth, monitors.maxOf { it.widthPixels })
        val height = saved.height.coerceIn(minHeight, monitors.maxOf { it.heightPixels })
        val target =
            monitors.firstOrNull { it.id == saved.monitorId }
                ?: monitors.firstOrNull { monitor ->
                    saved.x + width > monitor.xOffsetPixels &&
                        saved.x < monitor.xOffsetPixels + monitor.widthPixels &&
                        saved.y + height > monitor.yOffsetPixels &&
                        saved.y < monitor.yOffsetPixels + monitor.heightPixels
                }
                ?: monitors.firstOrNull { it.isPrimary }
                ?: monitors.first()
        val x =
            saved.x.coerceIn(
                target.xOffsetPixels,
                (target.xOffsetPixels + target.widthPixels - minOf(width, target.widthPixels)).coerceAtLeast(target.xOffsetPixels),
            )
        val y =
            saved.y.coerceIn(
                target.yOffsetPixels,
                (target.yOffsetPixels + target.heightPixels - MIN_VISIBLE_PX).coerceAtLeast(target.yOffsetPixels),
            )
        return saved.copy(
            x = x,
            y = y,
            width = minOf(width, target.widthPixels),
            height = minOf(height, target.heightPixels),
            monitorId = target.id,
        )
    }

    /** True when at least [minVisiblePx] of the window is on a monitor. */
    public fun isVisible(
        geometry: SavedWindowGeometry,
        monitors: List<MonitorModel>,
        minVisiblePx: Int = 64,
    ): Boolean =
        monitors.any { monitor ->
            val overlapX =
                minOf(geometry.x + geometry.width, monitor.xOffsetPixels + monitor.widthPixels) -
                    maxOf(geometry.x, monitor.xOffsetPixels)
            val overlapY =
                minOf(geometry.y + geometry.height, monitor.yOffsetPixels + monitor.heightPixels) -
                    maxOf(geometry.y, monitor.yOffsetPixels)
            overlapX >= minVisiblePx && overlapY >= minVisiblePx
        }
}

/**
 * Sleep/wake and clock-jump guard: frame deltas beyond [maxDelta]
 * (OS sleep, debugger pause, hibernation) are clamped so physics
 * never integrates hours in one step; the jump is reported so the
 * game can resync timers instead of pretending time passed.
 */
public class ClockJumpGuard(
    public val maxDeltaSeconds: Double = 0.25,
) {
    init {
        require(maxDeltaSeconds > 0.0) { "maxDeltaSeconds must be positive" }
    }

    public var jumpsDetected: Int = 0
        private set

    public var totalSkippedSeconds: Double = 0.0
        private set

    /** Clamped delta; negative (clock set backwards) reads as zero. */
    public fun clamp(rawDeltaSeconds: Double): Double =
        when {
            rawDeltaSeconds.isNaN() -> 0.0
            rawDeltaSeconds < 0.0 -> 0.0
            rawDeltaSeconds > maxDeltaSeconds -> {
                jumpsDetected++
                totalSkippedSeconds += rawDeltaSeconds - maxDeltaSeconds
                maxDeltaSeconds
            }
            else -> rawDeltaSeconds
        }
}

/**
 * DPI-change handling: moving between monitors with different scale
 * factors changes the physical pixel size for the same logical size;
 * UI scale snaps to the nearest supported step so text stays crisp.
 */
public object DpiChangePolicy {
    public val SUPPORTED_SCALES: List<Float> =
        listOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)

    public fun snapScale(rawScale: Float): Float = SUPPORTED_SCALES.minByOrNull { abs(it - rawScale) } ?: 1f

    /** Physical pixels for a logical size at [scale]. */
    public fun physicalSize(
        logicalWidth: Int,
        logicalHeight: Int,
        scale: Float,
    ): Pair<Int, Int> =
        (logicalWidth * scale).toInt().coerceAtLeast(1) to
            (logicalHeight * scale).toInt().coerceAtLeast(1)

    /** True when a scale change is big enough to rebuild UI assets. */
    public fun needsAssetRebuild(
        oldScale: Float,
        newScale: Float,
    ): Boolean = snapScale(oldScale) != snapScale(newScale)
}

/**
 * Fullscreen transition plan: entering remembers exact geometry,
 * exiting restores it. Borderless vs exclusive is a preference, not
 * a state the game logic branches on.
 */
public class FullscreenTransition {
    public var isFullscreen: Boolean = false
        private set

    private var savedGeometry: SavedWindowGeometry? = null

    /** Enters fullscreen; returns the monitor rect to occupy. */
    public fun enter(
        current: SavedWindowGeometry,
        monitor: MonitorModel,
    ): SavedWindowGeometry {
        if (!isFullscreen) {
            savedGeometry = current
            isFullscreen = true
        }
        return SavedWindowGeometry(
            x = monitor.xOffsetPixels,
            y = monitor.yOffsetPixels,
            width = monitor.widthPixels,
            height = monitor.heightPixels,
            maximized = false,
            monitorId = monitor.id,
        )
    }

    /** Exits fullscreen; returns geometry to restore, if any. */
    public fun exit(): SavedWindowGeometry? {
        if (!isFullscreen) return null
        isFullscreen = false
        val restored = savedGeometry
        savedGeometry = null
        return restored
    }
}

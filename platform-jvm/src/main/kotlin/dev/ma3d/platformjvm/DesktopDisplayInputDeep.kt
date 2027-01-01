package dev.ma3d.platformjvm

import kotlin.math.abs
import kotlin.math.roundToInt

/*
 * Desktop display/input depth: multi-monitor geometry, display-mode
 * negotiation, IME composition, dead keys, pointer confinement and
 * text-vs-game input routing.
 *
 * Desktop is first-class, and desktop players have second monitors with
 * different DPI, 144 Hz panels with VRR, AZERTY keyboards with dead
 * keys, and CJK input methods. Each of those breaks naive ports in a
 * specific way (window restored onto a disconnected monitor, frame
 * pacing fighting the refresh rate, composition text leaking into
 * gameplay as key presses). The models here are pure; SwingWindow/LWJGL
 * feed them real values.
 */

/** Axis-aligned rectangle in virtual-desktop pixels. */
public data class DesktopRect(
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
) {
    init {
        require(width > 0 && height > 0) { "rect size must be positive" }
    }

    public val right: Int get() = x + width
    public val bottom: Int get() = y + height
    public val area: Long get() = width.toLong() * height

    public fun contains(
        pointX: Int,
        pointY: Int,
    ): Boolean = pointX in x until right && pointY in y until bottom

    public fun intersectionArea(other: DesktopRect): Long {
        val overlapWidth = minOf(right, other.right) - maxOf(x, other.x)
        val overlapHeight = minOf(bottom, other.bottom) - maxOf(y, other.y)
        return if (overlapWidth <= 0 || overlapHeight <= 0) {
            0L
        } else {
            overlapWidth.toLong() * overlapHeight
        }
    }

    /** This rect moved so it lies fully inside [bounds] when it fits. */
    public fun clampedInside(bounds: DesktopRect): DesktopRect {
        val clampedX =
            when {
                width >= bounds.width -> bounds.x
                x < bounds.x -> bounds.x
                right > bounds.right -> bounds.right - width
                else -> x
            }
        val clampedY =
            when {
                height >= bounds.height -> bounds.y
                y < bounds.y -> bounds.y
                bottom > bounds.bottom -> bounds.bottom - height
                else -> y
            }
        return copy(x = clampedX, y = clampedY)
    }
}

/** Multi-monitor layout reasoning over [MonitorModel]s. */
public class MonitorLayout(
    public val monitors: List<MonitorModel>,
) {
    init {
        require(monitors.isNotEmpty()) { "at least one monitor is required" }
        require(monitors.map { it.id }.distinct().size == monitors.size) { "monitor ids must be unique" }
    }

    public fun rectOf(monitor: MonitorModel): DesktopRect =
        DesktopRect(monitor.xOffsetPixels, monitor.yOffsetPixels, monitor.widthPixels, monitor.heightPixels)

    public fun primary(): MonitorModel = monitors.firstOrNull { it.isPrimary } ?: monitors.first()

    /** Monitor containing a virtual-desktop point, or the nearest one. */
    public fun monitorAt(
        pointX: Int,
        pointY: Int,
    ): MonitorModel {
        monitors.firstOrNull { rectOf(it).contains(pointX, pointY) }?.let { return it }
        return monitors.minByOrNull { monitor ->
            val rect = rectOf(monitor)
            val dx =
                when {
                    pointX < rect.x -> rect.x - pointX
                    pointX >= rect.right -> pointX - rect.right + 1
                    else -> 0
                }
            val dy =
                when {
                    pointY < rect.y -> rect.y - pointY
                    pointY >= rect.bottom -> pointY - rect.bottom + 1
                    else -> 0
                }
            dx.toLong() * dx + dy.toLong() * dy
        } ?: primary()
    }

    /** Monitor a window mostly lives on (largest intersection). */
    public fun monitorForWindow(window: DesktopRect): MonitorModel =
        monitors.maxByOrNull { rectOf(it).intersectionArea(window) } ?: primary()

    /**
     * Restores a saved window rect safely: if it no longer intersects
     * any monitor (disconnected display), it is recentered on the
     * primary at its saved size (clamped to fit).
     */
    public fun restoreWindowRect(saved: DesktopRect): DesktopRect {
        val visible = monitors.any { rectOf(it).intersectionArea(saved) > 0L }
        if (visible) return saved
        val primaryRect = rectOf(primary())
        val width = minOf(saved.width, primaryRect.width)
        val height = minOf(saved.height, primaryRect.height)
        return DesktopRect(
            x = primaryRect.x + (primaryRect.width - width) / 2,
            y = primaryRect.y + (primaryRect.height - height) / 2,
            width = width,
            height = height,
        )
    }

    /** Bounding rect of the whole virtual desktop. */
    public fun virtualBounds(): DesktopRect {
        val left = monitors.minOf { it.xOffsetPixels }
        val top = monitors.minOf { it.yOffsetPixels }
        val right = monitors.maxOf { it.xOffsetPixels + it.widthPixels }
        val bottom = monitors.maxOf { it.yOffsetPixels + it.heightPixels }
        return DesktopRect(left, top, right - left, bottom - top)
    }

    /**
     * Converts a logical (DPI-scaled) size on [monitor] to physical
     * pixels, and back — the conversion that keeps UI the same physical
     * size when a window crosses from a 100% to a 200% display.
     */
    public fun logicalToPhysical(
        logicalSize: Int,
        monitor: MonitorModel,
    ): Int = (logicalSize * monitor.scaleFactor).roundToInt()

    public fun physicalToLogical(
        physicalSize: Int,
        monitor: MonitorModel,
    ): Int = (physicalSize / monitor.scaleFactor).roundToInt()
}

/** One display mode a monitor can be driven at. */
public data class DisplayMode(
    public val widthPixels: Int,
    public val heightPixels: Int,
    public val refreshRateHz: Float,
    public val isNative: Boolean = false,
) {
    init {
        require(widthPixels > 0 && heightPixels > 0) { "mode size must be positive" }
        require(refreshRateHz > 0f) { "refresh rate must be positive" }
    }

    public val pixelCount: Long get() = widthPixels.toLong() * heightPixels

    /** Frame interval in milliseconds at this refresh rate. */
    public val frameIntervalMillis: Double get() = 1000.0 / refreshRateHz
}

/** Display-mode choice and frame-pacing math. */
public object DisplayModeNegotiation {
    /**
     * Picks a mode: exact resolution match preferred, then native,
     * then highest refresh at or below the requested size, then the
     * smallest mode that covers the request.
     */
    public fun choose(
        modes: List<DisplayMode>,
        requestedWidth: Int,
        requestedHeight: Int,
        preferRefreshRate: Boolean = true,
    ): DisplayMode {
        require(modes.isNotEmpty()) { "at least one display mode is required" }
        val exact = modes.filter { it.widthPixels == requestedWidth && it.heightPixels == requestedHeight }
        if (exact.isNotEmpty()) {
            return if (preferRefreshRate) exact.maxByOrNull { it.refreshRateHz }!! else exact.first()
        }
        val covering =
            modes.filter { it.widthPixels >= requestedWidth && it.heightPixels >= requestedHeight }
        if (covering.isNotEmpty()) {
            return covering.minWithOrNull(
                compareBy<DisplayMode> { it.pixelCount }
                    .thenByDescending { it.refreshRateHz },
            )!!
        }
        return modes.maxWithOrNull(
            compareBy<DisplayMode> { it.pixelCount }.thenBy { it.refreshRateHz },
        )!!
    }

    /**
     * Simulation rate that divides the refresh rate evenly (144 Hz ->
     * 72/48/36...), so fixed-step updates land on vsync boundaries
     * instead of juddering. Returns the divisor closest to [targetHz]
     * that is exact within [toleranceHz], else [targetHz] itself.
     */
    public fun alignedSimulationRate(
        refreshRateHz: Float,
        targetHz: Double = 60.0,
        toleranceHz: Double = 0.6,
    ): Double {
        require(refreshRateHz > 0f && targetHz > 0.0) { "rates must be positive" }
        var best = targetHz
        var bestError = Double.MAX_VALUE
        for (divisor in 1..8) {
            val candidate = refreshRateHz.toDouble() / divisor
            val error = abs(candidate - targetHz)
            if (error < bestError) {
                bestError = error
                best = candidate
            }
        }
        return if (bestError <= toleranceHz) best else targetHz
    }

    /** True when [frameRateHz] sits inside a VRR window [minHz]..[maxHz]. */
    public fun insideVrrWindow(
        frameRateHz: Double,
        minHz: Float,
        maxHz: Float,
    ): Boolean {
        require(minHz > 0f && maxHz >= minHz) { "invalid VRR window" }
        return frameRateHz >= minHz && frameRateHz <= maxHz
    }

    /**
     * Frame-rate cap for VRR: slightly below max refresh so frames
     * stay in the VRR window instead of hitting the vsync ceiling
     * (the standard 3 Hz / 3% headroom rule).
     */
    public fun vrrFrameCap(maxRefreshHz: Float): Double {
        require(maxRefreshHz > 0f) { "refresh rate must be positive" }
        return minOf(maxRefreshHz - 3.0, maxRefreshHz * 0.97)
    }
}

/** IME composition state: preedit text plus committed output. */
public data class ImeComposition(
    public val preedit: String = "",
    public val cursorInPreedit: Int = 0,
    public val committed: String = "",
) {
    public val isComposing: Boolean get() = preedit.isNotEmpty()
}

/**
 * Input-method composition model. While composing, key events belong
 * to the IME: gameplay must not see them as actions, and the preedit
 * string renders inline with its cursor. Commit appends to the text
 * field; cancel discards the preedit.
 */
public class ImeModel {
    public var composition: ImeComposition = ImeComposition()
        private set

    /** True while the IME owns the keyboard. */
    public val isComposing: Boolean get() = composition.isComposing

    public fun onPreedit(
        text: String,
        cursor: Int,
    ) {
        composition =
            composition.copy(
                preedit = text,
                cursorInPreedit = cursor.coerceIn(0, text.length),
            )
    }

    /** Commits [text] (or the current preedit) to the field. */
    public fun onCommit(text: String = composition.preedit): String {
        val updated = composition.committed + text
        composition = ImeComposition(committed = updated)
        return updated
    }

    public fun onCancel() {
        composition = composition.copy(preedit = "", cursorInPreedit = 0)
    }

    /** Backspace: eats preedit first, then committed text. */
    public fun onBackspace() {
        composition =
            if (composition.preedit.isNotEmpty()) {
                val cursor = composition.cursorInPreedit
                if (cursor == 0) {
                    composition
                } else {
                    composition.copy(
                        preedit = composition.preedit.removeRange(cursor - 1, cursor),
                        cursorInPreedit = cursor - 1,
                    )
                }
            } else {
                composition.copy(committed = composition.committed.dropLast(1))
            }
    }

    public fun reset() {
        composition = ImeComposition()
    }
}

/**
 * Dead-key composition (´ + e = é) for layouts like ES/FR/DE, where
 * accent keys produce nothing until the next key decides.
 */
public class DeadKeyComposer {
    private var pendingDeadKey: Char? = null

    public val isPending: Boolean get() = pendingDeadKey != null

    /**
     * Feeds one typed character; returns the text to insert (possibly
     * empty while a dead key waits, possibly two chars when the pair
     * does not compose: dead key + char, as the OS would emit).
     */
    public fun feed(char: Char): String {
        val dead = pendingDeadKey
        if (dead != null) {
            pendingDeadKey = null
            val composed = COMPOSITIONS[dead to char]
            return composed?.toString() ?: "$dead$char"
        }
        if (char in DEAD_KEYS) {
            pendingDeadKey = char
            return ""
        }
        return char.toString()
    }

    /** Flushes a pending dead key as its standalone character. */
    public fun flush(): String {
        val dead = pendingDeadKey ?: return ""
        pendingDeadKey = null
        return dead.toString()
    }

    public fun reset() {
        pendingDeadKey = null
    }

    public companion object {
        public val DEAD_KEYS: Set<Char> = setOf('´', '`', '^', '¨', '~', '¸')

        private val COMPOSITIONS: Map<Pair<Char, Char>, Char> =
            mapOf(
                ('´' to 'a') to 'á',
                ('´' to 'e') to 'é',
                ('´' to 'i') to 'í',
                ('´' to 'o') to 'ó',
                ('´' to 'u') to 'ú',
                ('´' to 'y') to 'ý',
                ('´' to 'A') to 'Á',
                ('´' to 'E') to 'É',
                ('´' to 'I') to 'Í',
                ('´' to 'O') to 'Ó',
                ('´' to 'U') to 'Ú',
                ('´' to 'n') to 'ń',
                ('`' to 'a') to 'à',
                ('`' to 'e') to 'è',
                ('`' to 'i') to 'ì',
                ('`' to 'o') to 'ò',
                ('`' to 'u') to 'ù',
                ('^' to 'a') to 'â',
                ('^' to 'e') to 'ê',
                ('^' to 'i') to 'î',
                ('^' to 'o') to 'ô',
                ('^' to 'u') to 'û',
                ('¨' to 'a') to 'ä',
                ('¨' to 'e') to 'ë',
                ('¨' to 'i') to 'ï',
                ('¨' to 'o') to 'ö',
                ('¨' to 'u') to 'ü',
                ('¨' to 'y') to 'ÿ',
                ('~' to 'a') to 'ã',
                ('~' to 'n') to 'ñ',
                ('~' to 'o') to 'õ',
                ('¸' to 'c') to 'ç',
                ('¸' to 'C') to 'Ç',
            )
    }
}

/** Where keyboard input goes: gameplay actions or a text field. */
public enum class InputRoute {
    GAMEPLAY,
    TEXT_FIELD,
    IME_COMPOSITION,
}

/**
 * Routes keys between gameplay and text entry. The classic bug —
 * typing "wasd" in chat while the character runs — is a routing bug:
 * while a text field is focused or an IME composition is active,
 * gameplay receives nothing.
 */
public class InputRouter {
    public var textFieldFocused: Boolean = false
    public val ime: ImeModel = ImeModel()

    public fun route(): InputRoute =
        when {
            ime.isComposing -> InputRoute.IME_COMPOSITION
            textFieldFocused -> InputRoute.TEXT_FIELD
            else -> InputRoute.GAMEPLAY
        }

    public fun gameplayReceivesKeys(): Boolean = route() == InputRoute.GAMEPLAY

    /**
     * Escape priority: cancel composition first, then blur the text
     * field, only then reach gameplay (pause menu).
     */
    public fun onEscape(): InputRoute =
        when (route()) {
            InputRoute.IME_COMPOSITION -> {
                ime.onCancel()
                InputRoute.IME_COMPOSITION
            }
            InputRoute.TEXT_FIELD -> {
                textFieldFocused = false
                InputRoute.TEXT_FIELD
            }
            InputRoute.GAMEPLAY -> InputRoute.GAMEPLAY
        }
}

/** Pointer confinement/capture state for FPS-style mouse look. */
public class PointerConfinement(
    public val bounds: DesktopRect,
) {
    public var isCaptured: Boolean = false
        private set
    public var cursorX: Int = bounds.x + bounds.width / 2
        private set
    public var cursorY: Int = bounds.y + bounds.height / 2
        private set

    public fun capture() {
        isCaptured = true
        cursorX = bounds.x + bounds.width / 2
        cursorY = bounds.y + bounds.height / 2
    }

    public fun release() {
        isCaptured = false
    }

    /**
     * Applies a relative delta; returns the delta actually applied.
     * While captured the cursor recenters conceptually (delta passes
     * through untouched); while free it clamps at the bounds.
     */
    public fun applyDelta(
        deltaX: Int,
        deltaY: Int,
    ): Pair<Int, Int> {
        if (isCaptured) return deltaX to deltaY
        val newX = (cursorX + deltaX).coerceIn(bounds.x, bounds.right - 1)
        val newY = (cursorY + deltaY).coerceIn(bounds.y, bounds.bottom - 1)
        val applied = (newX - cursorX) to (newY - cursorY)
        cursorX = newX
        cursorY = newY
        return applied
    }
}

/** Cursor visibility: hide during gameplay after idle, show on move. */
public class CursorVisibility(
    public val hideAfterIdleMillis: Long = 3000L,
) {
    init {
        require(hideAfterIdleMillis > 0L) { "idle timeout must be positive" }
    }

    private var lastMoveMillis: Long = Long.MIN_VALUE
    private var gameplayActive: Boolean = false

    public fun setGameplayActive(active: Boolean) {
        gameplayActive = active
    }

    public fun onMouseMoved(nowMillis: Long) {
        lastMoveMillis = nowMillis
    }

    public fun isVisible(nowMillis: Long): Boolean {
        if (!gameplayActive) return true
        if (lastMoveMillis == Long.MIN_VALUE) return false
        return nowMillis - lastMoveMillis < hideAfterIdleMillis
    }
}

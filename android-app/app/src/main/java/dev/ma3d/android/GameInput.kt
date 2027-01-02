package dev.ma3d.android

import kotlin.math.abs
import kotlin.math.hypot

/*
 * The consumption side of Android input: CompleteInputTranslator turns
 * MotionEvent/KeyEvent into control values, this file turns control
 * values into game actions the scene actually obeys.
 *
 * Why a queue between events and frames: Android delivers input on the
 * UI thread whenever it happens, the simulation steps at a fixed rate
 * on Choreographer frames. A tap that starts and ends between two
 * frames must still register (its pressed edge is queued), and a held
 * key must keep applying while held (its value stays in the latest
 * snapshot). [InputFrameQueue] owns both halves: edges accumulate
 * until the next frame drains them, values come from the newest
 * snapshot. Focus loss clears both, so nothing sticks.
 *
 * Bindings are data ([GameBindings]) so remapping, accessibility
 * switches and tests all speak the same control ids the desktop
 * ActionMap uses (`key.w`, `pad.a`, `touch.primary_down`, ...).
 */

/** Discrete things the demo game can be told to do by any device. */
public enum class GameAction {
    BURST,
    PAUSE_TOGGLE,
    ZOOM_IN,
    ZOOM_OUT,
    RESET_CAMERA,
    CONFIRM,
    CANCEL,
}

/** Continuous axes the demo game reads every frame, already shaped. */
public data class GameAxes(
    public val moveX: Float = 0f,
    public val moveY: Float = 0f,
    public val lookX: Float = 0f,
    public val lookY: Float = 0f,
    public val zoomRate: Float = 0f,
    public val attractorStrength: Float = 0f,
) {
    public val isNeutral: Boolean
        get() =
            moveX == 0f &&
                moveY == 0f &&
                lookX == 0f &&
                lookY == 0f &&
                zoomRate == 0f &&
                attractorStrength == 0f
}

/** One frame of consumed input: held axes plus discrete action edges. */
public data class ControlFrame(
    public val axes: GameAxes,
    public val pressedActions: Set<GameAction>,
    public val releasedActions: Set<GameAction>,
    public val wheelDeltaY: Float,
    public val activePointerCount: Int,
    public val lastTool: RawTool,
) {
    public fun wasPressed(action: GameAction): Boolean = action in pressedActions

    public companion object {
        public val NEUTRAL: ControlFrame =
            ControlFrame(GameAxes(), emptySet(), emptySet(), 0f, 0, RawTool.UNKNOWN)
    }
}

/**
 * Control-id -> action bindings. Several controls may fire one action
 * (space, gamepad A and mouse left all burst); one control fires at
 * most one action so remapping conflicts are detectable.
 */
public class GameBindings(
    private val byControl: Map<String, GameAction> = DEFAULTS,
) {
    init {
        for (controlId in byControl.keys) {
            require(controlId.isNotBlank()) { "binding control id must not be blank" }
        }
    }

    public fun actionFor(controlId: String): GameAction? = byControl[controlId]

    public fun controlsFor(action: GameAction): List<String> =
        byControl.entries
            .filter { it.value == action }
            .map { it.key }
            .sorted()

    public fun actionsFor(controls: Set<String>): Set<GameAction> = controls.mapNotNull { byControl[it] }.toSet()

    /** Returns a copy with [controlId] rebound; the old binding is replaced. */
    public fun rebind(
        controlId: String,
        action: GameAction?,
    ): GameBindings {
        val next = byControl.toMutableMap()
        if (action == null) next.remove(controlId) else next[controlId] = action
        return GameBindings(next)
    }

    /** Actions with no control bound: unreachable by the player. */
    public fun unboundActions(): List<GameAction> = GameAction.entries.filter { action -> byControl.values.none { it == action } }

    public companion object {
        public val DEFAULTS: Map<String, GameAction> =
            mapOf(
                "key.space" to GameAction.BURST,
                "pad.a" to GameAction.BURST,
                "mouse.left" to GameAction.BURST,
                "key.enter" to GameAction.CONFIRM,
                "pad.start" to GameAction.PAUSE_TOGGLE,
                "key.escape" to GameAction.PAUSE_TOGGLE,
                "key.back" to GameAction.CANCEL,
                "pad.b" to GameAction.CANCEL,
                "key.q" to GameAction.ZOOM_OUT,
                "key.e" to GameAction.ZOOM_IN,
                "pad.left_bumper" to GameAction.ZOOM_OUT,
                "pad.right_bumper" to GameAction.ZOOM_IN,
                "key.r" to GameAction.RESET_CAMERA,
                "pad.y" to GameAction.RESET_CAMERA,
            )
    }
}

/**
 * Radial dead-zone shaping for one stick, shared by gamepad axes and
 * the virtual touch stick. Below [deadZone] reads exactly zero (drift
 * never moves the camera); above it rescales to [0, 1] and applies
 * [exponent] so small deflections aim finely.
 */
public object StickShaping {
    public fun shape(
        x: Float,
        y: Float,
        deadZone: Float = 0.15f,
        exponent: Float = 1.4f,
    ): Vec2 {
        require(deadZone in 0f..0.9f) { "deadZone must be in [0, 0.9]" }
        require(exponent > 0f) { "exponent must be positive" }
        val magnitude = hypot(x, y)
        if (magnitude <= deadZone || magnitude == 0f) return Vec2.ZERO
        val linear = ((magnitude - deadZone) / (1f - deadZone)).coerceAtMost(1f)
        val curved = Math.pow(linear.toDouble(), exponent.toDouble()).toFloat()
        val factor = curved / magnitude
        return Vec2(x * factor, y * factor)
    }

    /** One-dimensional shaping for triggers and single axes. */
    public fun shapeAxis(
        value: Float,
        deadZone: Float = 0.05f,
    ): Float {
        val magnitude = abs(value)
        if (magnitude <= deadZone) return 0f
        val scaled = ((magnitude - deadZone) / (1f - deadZone)).coerceAtMost(1f)
        return if (value < 0f) -scaled else scaled
    }
}

/**
 * Accumulates translator snapshots between simulation frames.
 *
 * Edges are unioned (a press+release inside one frame interval still
 * fires once), values track the newest snapshot, wheel deltas sum.
 * [drainFrame] is called once per fixed step batch; [clear] on focus
 * loss/pause so held controls never leak across lifecycle changes.
 */
public class InputFrameQueue(
    public val bindings: GameBindings = GameBindings(),
) {
    private var latest: InputSnapshot? = null
    private val pressedEdges = LinkedHashSet<String>()
    private val releasedEdges = LinkedHashSet<String>()
    private var wheelDeltaY: Float = 0f

    /** Snapshots offered since the last drain (diagnostics/tests). */
    public var offeredSnapshots: Int = 0
        private set

    public fun offer(snapshot: InputSnapshot) {
        latest = snapshot
        pressedEdges += snapshot.pressedEdges
        releasedEdges += snapshot.releasedEdges
        offeredSnapshots++
    }

    public fun offerWheel(deltaY: Float) {
        wheelDeltaY += deltaY
    }

    public val hasPendingEdges: Boolean get() = pressedEdges.isNotEmpty()

    public fun drainFrame(): ControlFrame {
        val snapshot = latest
        val frame =
            if (snapshot == null) {
                ControlFrame.NEUTRAL.copy(wheelDeltaY = wheelDeltaY)
            } else {
                ControlFrame(
                    axes = axesFrom(snapshot),
                    pressedActions = bindings.actionsFor(pressedEdges),
                    releasedActions = bindings.actionsFor(releasedEdges),
                    wheelDeltaY = wheelDeltaY,
                    activePointerCount = snapshot.activePointerIds.size,
                    lastTool = snapshot.lastTool,
                )
            }
        pressedEdges.clear()
        releasedEdges.clear()
        wheelDeltaY = 0f
        offeredSnapshots = 0
        return frame
    }

    /** Focus loss: forget edges and held values alike. */
    public fun clear() {
        latest = null
        pressedEdges.clear()
        releasedEdges.clear()
        wheelDeltaY = 0f
        offeredSnapshots = 0
    }

    /**
     * Held values -> axes. Keyboard/dpad are digital (-1/0/1), sticks
     * analog; the larger magnitude wins so a resting stick never
     * cancels a held key. Triggers zoom, stylus/touch pressure scales
     * the attractor so pressing harder pulls harder.
     */
    public fun axesFrom(snapshot: InputSnapshot): GameAxes {
        val digitalX =
            digital(snapshot, "key.d", "key.right", "pad.dpad_right") -
                digital(snapshot, "key.a", "key.left", "pad.dpad_left")
        val digitalY =
            digital(snapshot, "key.s", "key.down", "pad.dpad_down") -
                digital(snapshot, "key.w", "key.up", "pad.dpad_up")
        val leftStick =
            StickShaping.shape(
                snapshot.value("pad.left_stick_x"),
                snapshot.value("pad.left_stick_y"),
            )
        val rightStick =
            StickShaping.shape(
                snapshot.value("pad.right_stick_x"),
                snapshot.value("pad.right_stick_y"),
            )
        val moveX = stronger(digitalX, leftStick.x)
        val moveY = stronger(digitalY, leftStick.y)
        val zoomRate =
            StickShaping.shapeAxis(snapshot.value("pad.right_trigger")) -
                StickShaping.shapeAxis(snapshot.value("pad.left_trigger"))
        val pressure =
            when {
                snapshot.value("stylus.pressure") > 0f -> snapshot.value("stylus.pressure")
                snapshot.isPressed("touch.primary_down") ->
                    snapshot.value("touch.primary_pressure").coerceIn(0.2f, 1f)
                else -> 0f
            }
        return GameAxes(
            moveX = moveX.coerceIn(-1f, 1f),
            moveY = moveY.coerceIn(-1f, 1f),
            lookX = rightStick.x,
            lookY = rightStick.y,
            zoomRate = zoomRate.coerceIn(-1f, 1f),
            attractorStrength = pressure,
        )
    }

    private fun digital(
        snapshot: InputSnapshot,
        vararg controlIds: String,
    ): Float = if (controlIds.any { snapshot.isPressed(it) }) 1f else 0f

    private fun stronger(
        digital: Float,
        analog: Float,
    ): Float = if (abs(digital) >= abs(analog)) digital else analog
}

/** What one consumed frame did to the scene, for announcements/tests. */
public data class ConsumedInput(
    public val burstFired: Boolean = false,
    public val pauseToggled: Boolean = false,
    public val nowPaused: Boolean = false,
    public val zoomChanged: Boolean = false,
    public val cameraReset: Boolean = false,
    public val cancelled: Boolean = false,
)

/**
 * Applies [ControlFrame]s to the [DemoScene]. This is the proof that
 * Android input is consumed by the game, not merely translated:
 * WASD/stick pans the camera, triggers/wheel/bumpers zoom, space/A/
 * mouse bursts, start/escape pauses, back/B cancels to a neutral
 * camera, R/Y recentres. While paused only unpause/cancel act, so a
 * paused game cannot be played blind behind a dialog.
 */
public class GameInputConsumer(
    public val scene: DemoScene,
) {
    public fun consume(
        frame: ControlFrame,
        dtSeconds: Float,
    ): ConsumedInput {
        require(dtSeconds >= 0f) { "dtSeconds must not be negative" }
        var burst = false
        var pauseToggled = false
        var zoomChanged = false
        var cameraReset = false
        var cancelled = false

        if (GameAction.PAUSE_TOGGLE in frame.pressedActions) {
            scene.setPaused(!scene.paused)
            pauseToggled = true
        }
        if (GameAction.CANCEL in frame.pressedActions) {
            scene.resetCamera()
            if (scene.paused) scene.setPaused(false)
            cancelled = true
            cameraReset = true
        }
        if (!scene.paused) {
            if (GameAction.BURST in frame.pressedActions ||
                GameAction.CONFIRM in frame.pressedActions
            ) {
                scene.burstAtCenter(strength = 1f + frame.axes.attractorStrength)
                burst = true
            }
            if (GameAction.ZOOM_IN in frame.pressedActions) {
                scene.zoomBy(ZOOM_STEP)
                zoomChanged = true
            }
            if (GameAction.ZOOM_OUT in frame.pressedActions) {
                scene.zoomBy(1f / ZOOM_STEP)
                zoomChanged = true
            }
            if (GameAction.RESET_CAMERA in frame.pressedActions) {
                scene.resetCamera()
                cameraReset = true
            }
            val panX = (frame.axes.moveX + frame.axes.lookX) * PAN_PIXELS_PER_SECOND * dtSeconds
            val panY = (frame.axes.moveY + frame.axes.lookY) * PAN_PIXELS_PER_SECOND * dtSeconds
            if (panX != 0f || panY != 0f) {
                scene.panCamera(panX, panY)
            }
            if (frame.axes.zoomRate != 0f) {
                scene.zoomBy(1f + frame.axes.zoomRate * ZOOM_RATE_PER_SECOND * dtSeconds)
                zoomChanged = true
            }
            if (frame.wheelDeltaY != 0f) {
                // Wheel up (negative vscroll on Android) zooms in.
                scene.zoomBy(1f - frame.wheelDeltaY * WHEEL_ZOOM_PER_NOTCH)
                zoomChanged = true
            }
            scene.setAttractorStrength(frame.axes.attractorStrength)
        }
        return ConsumedInput(
            burstFired = burst,
            pauseToggled = pauseToggled,
            nowPaused = scene.paused,
            zoomChanged = zoomChanged,
            cameraReset = cameraReset,
            cancelled = cancelled,
        )
    }

    public companion object {
        public const val PAN_PIXELS_PER_SECOND: Float = 620f
        public const val ZOOM_STEP: Float = 1.18f
        public const val ZOOM_RATE_PER_SECOND: Float = 0.9f
        public const val WHEEL_ZOOM_PER_NOTCH: Float = 0.12f
    }
}

/**
 * Virtual touch controls for phones without a gamepad: left half of
 * the surface is a floating stick (origin where the finger landed),
 * right half taps burst. Pure geometry over normalized coordinates,
 * so the same layout drives rendering hints and TalkBack targets.
 */
public class VirtualTouchControls(
    public val stickRadiusFraction: Float = 0.16f,
    public val deadZoneFraction: Float = 0.18f,
) {
    init {
        require(stickRadiusFraction in 0.05f..0.5f) { "stick radius fraction out of range" }
        require(deadZoneFraction in 0f..0.9f) { "dead zone fraction out of range" }
    }

    private var stickPointerId: Int? = null
    private var stickOrigin: Vec2 = Vec2.ZERO
    private var stickCurrent: Vec2 = Vec2.ZERO

    public val stickActive: Boolean get() = stickPointerId != null

    public val stickOriginNormalized: Vec2? get() = if (stickActive) stickOrigin else null

    /**
     * Feeds one normalized pointer sample. Returns true when the
     * sample was claimed by the stick (left half), false when it is a
     * right-half action touch the caller should treat as a tap.
     */
    public fun onPointer(
        pointerId: Int,
        normalized: Vec2,
        isDown: Boolean,
        isUp: Boolean,
    ): Boolean {
        val clamped = Vec2(normalized.x.coerceIn(0f, 1f), normalized.y.coerceIn(0f, 1f))
        if (isDown && stickPointerId == null && clamped.x < 0.5f) {
            stickPointerId = pointerId
            stickOrigin = clamped
            stickCurrent = clamped
            return true
        }
        if (pointerId != stickPointerId) return false
        if (isUp) {
            stickPointerId = null
            stickCurrent = stickOrigin
            return true
        }
        stickCurrent = clamped
        return true
    }

    /** Current stick deflection in [-1, 1] per axis, dead-zoned. */
    public fun stickAxes(): Vec2 {
        if (!stickActive) return Vec2.ZERO
        val rawX = (stickCurrent.x - stickOrigin.x) / stickRadiusFraction
        val rawY = (stickCurrent.y - stickOrigin.y) / stickRadiusFraction
        return StickShaping.shape(rawX, rawY, deadZone = deadZoneFraction, exponent = 1.15f)
    }

    public fun reset() {
        stickPointerId = null
        stickOrigin = Vec2.ZERO
        stickCurrent = Vec2.ZERO
    }
}

/**
 * Soft-keyboard text input buffer: composing region, commit, delete
 * and cursor movement as Android's InputConnection delivers them.
 * Games with chat/name entry consume [committedText] per frame;
 * [displayText] shows committed + composing for rendering, with the
 * composing span underlined by the renderer. Surrogate pairs are
 * never split by deletion (emoji/backspace correctness).
 */
public class TextInputBuffer(
    public val maxLength: Int = 256,
) {
    init {
        require(maxLength > 0) { "maxLength must be positive" }
    }

    private val committed = StringBuilder()
    private var composing: String = ""

    public var cursor: Int = 0
        private set

    public val committedText: String get() = committed.toString()

    public val composingText: String get() = composing

    public val displayText: String
        get() = committed.substring(0, cursor) + composing + committed.substring(cursor)

    /** Replaces the composing region (IME preedit update). */
    public fun setComposing(text: String) {
        composing = text
    }

    /** Commits [text] (or the composing region) at the cursor. */
    public fun commit(text: String = composing): String {
        composing = ""
        if (text.isEmpty()) return committedText
        val room = (maxLength - committed.length).coerceAtLeast(0)
        val inserted = text.take(room)
        committed.insert(cursor, inserted)
        cursor += inserted.length
        return committedText
    }

    /** Deletes [count] code points before the cursor. */
    public fun deleteBeforeCursor(count: Int = 1): Boolean {
        if (composing.isNotEmpty()) {
            composing = dropLastCodePoints(composing, count)
            return true
        }
        if (cursor == 0 || count <= 0) return false
        var remaining = count
        var start = cursor
        while (remaining > 0 && start > 0) {
            start -= Character.charCount(committed.codePointBefore(start))
            remaining--
        }
        committed.delete(start, cursor)
        cursor = start
        return true
    }

    public fun moveCursor(deltaCodePoints: Int) {
        var target = cursor
        var remaining = kotlin.math.abs(deltaCodePoints)
        while (remaining > 0) {
            target =
                if (deltaCodePoints > 0) {
                    if (target >= committed.length) break
                    target + Character.charCount(committed.codePointAt(target))
                } else {
                    if (target <= 0) break
                    target - Character.charCount(committed.codePointBefore(target))
                }
            remaining--
        }
        cursor = target
    }

    public fun clear() {
        committed.clear()
        composing = ""
        cursor = 0
    }

    /** Drains committed text (chat send); composing survives. */
    public fun drainCommitted(): String {
        val text = committedText
        committed.clear()
        cursor = 0
        return text
    }

    private fun dropLastCodePoints(
        text: String,
        count: Int,
    ): String {
        var end = text.length
        var remaining = count
        while (remaining > 0 && end > 0) {
            end -= Character.charCount(text.codePointBefore(end))
            remaining--
        }
        return text.substring(0, end)
    }
}

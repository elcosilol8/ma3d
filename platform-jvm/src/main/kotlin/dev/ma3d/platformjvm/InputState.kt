package dev.ma3d.platformjvm

import dev.ma3d.renderpbr.FreeCamera
import java.awt.event.KeyEvent

/** Logical keys the engine cares about, independent of any windowing toolkit. */
public enum class Key {
    W,
    A,
    S,
    D,
    Q,
    E,
    UP,
    DOWN,
    LEFT,
    RIGHT,
    SPACE,
    SHIFT,
    ESCAPE,
    ENTER,
    TAB,
    R,
    F,
    CTRL,
    ALT,
    DIGIT_1,
    DIGIT_2,
    DIGIT_3,
    DIGIT_4,
}

/** Accumulated mouse movement in pixels since the last consume. */
public data class MouseDelta(
    public val dx: Int,
    public val dy: Int,
) {
    public companion object {
        public val ZERO: MouseDelta = MouseDelta(0, 0)
    }
}

/**
 * Pure, window-free input state: which logical keys are held, which mouse
 * buttons are held, and how far the mouse moved since the last frame.
 * The Swing adapter only translates AWT events into calls on this class, so
 * gameplay/camera logic can be unit-tested without a display.
 */
public class InputState {
    private val pressedKeys: MutableSet<Key> = mutableSetOf()
    private val pressedButtons: MutableSet<Int> = mutableSetOf()
    private var mouseDeltaX: Int = 0
    private var mouseDeltaY: Int = 0
    private var wheelDelta: Double = 0.0

    public fun keyPressed(key: Key) {
        pressedKeys.add(key)
    }

    public fun keyReleased(key: Key) {
        pressedKeys.remove(key)
    }

    public fun isDown(key: Key): Boolean = key in pressedKeys

    public val downKeys: Set<Key>
        get() = pressedKeys.toSet()

    public fun mouseButtonPressed(button: Int) {
        pressedButtons.add(button)
    }

    public fun mouseButtonReleased(button: Int) {
        pressedButtons.remove(button)
    }

    public fun isMouseButtonDown(button: Int): Boolean = button in pressedButtons

    public fun addMouseDelta(
        dx: Int,
        dy: Int,
    ) {
        mouseDeltaX += dx
        mouseDeltaY += dy
    }

    /** Returns the accumulated mouse delta and resets it to zero. */
    public fun consumeMouseDelta(): MouseDelta {
        val delta = MouseDelta(mouseDeltaX, mouseDeltaY)
        mouseDeltaX = 0
        mouseDeltaY = 0
        return delta
    }

    /** Forward axis in [-1, 1]: W/Up positive, S/Down negative. */
    public fun axisForward(): Float =
        (if (isDown(Key.W) || isDown(Key.UP)) 1f else 0f) -
            (if (isDown(Key.S) || isDown(Key.DOWN)) 1f else 0f)

    /** Right axis in [-1, 1]: D/Right positive, A/Left negative. */
    public fun axisRight(): Float =
        (if (isDown(Key.D) || isDown(Key.RIGHT)) 1f else 0f) -
            (if (isDown(Key.A) || isDown(Key.LEFT)) 1f else 0f)

    /** Up axis in [-1, 1]: E/Space positive, Q/Shift negative. */
    public fun axisUp(): Float =
        (if (isDown(Key.E) || isDown(Key.SPACE)) 1f else 0f) -
            (if (isDown(Key.Q) || isDown(Key.SHIFT)) 1f else 0f)

    /** Accumulates mouse-wheel rotation (positive = wheel down). */
    public fun addWheelDelta(notches: Double) {
        wheelDelta += notches
    }

    /** Returns accumulated wheel notches and resets to zero. */
    public fun consumeWheelDelta(): Double {
        val delta = wheelDelta
        wheelDelta = 0.0
        return delta
    }

    /** Clears every key, button and pending delta (for example on focus loss). */
    public fun clear() {
        pressedKeys.clear()
        pressedButtons.clear()
        mouseDeltaX = 0
        mouseDeltaY = 0
        wheelDelta = 0.0
    }
}

/**
 * Maps AWT virtual key codes to logical [Key]s. The VK_* constants are
 * compile-time ints, so using this object never loads AWT classes and is safe
 * (and testable) in a headless JVM.
 */
public object KeyMapping {
    @Suppress("CyclomaticComplexMethod") // flat key table, one branch per key
    public fun fromKeyCode(keyCode: Int): Key? =
        when (keyCode) {
            KeyEvent.VK_W -> Key.W
            KeyEvent.VK_A -> Key.A
            KeyEvent.VK_S -> Key.S
            KeyEvent.VK_D -> Key.D
            KeyEvent.VK_Q -> Key.Q
            KeyEvent.VK_E -> Key.E
            KeyEvent.VK_UP -> Key.UP
            KeyEvent.VK_DOWN -> Key.DOWN
            KeyEvent.VK_LEFT -> Key.LEFT
            KeyEvent.VK_RIGHT -> Key.RIGHT
            KeyEvent.VK_SPACE -> Key.SPACE
            KeyEvent.VK_SHIFT -> Key.SHIFT
            KeyEvent.VK_ESCAPE -> Key.ESCAPE
            KeyEvent.VK_ENTER -> Key.ENTER
            KeyEvent.VK_TAB -> Key.TAB
            KeyEvent.VK_R -> Key.R
            KeyEvent.VK_F -> Key.F
            KeyEvent.VK_CONTROL -> Key.CTRL
            KeyEvent.VK_ALT -> Key.ALT
            KeyEvent.VK_1 -> Key.DIGIT_1
            KeyEvent.VK_2 -> Key.DIGIT_2
            KeyEvent.VK_3 -> Key.DIGIT_3
            KeyEvent.VK_4 -> Key.DIGIT_4
            else -> null
        }
}

/**
 * Applies one frame of [input] to [camera]: WASD-style movement scaled by
 * [deltaSeconds] * [moveSpeed], mouse delta (consumed) as look rotation.
 * Mouse right turns right, mouse up looks up. Pure with respect to windowing:
 * it only touches [InputState] and [FreeCamera], so it is fully unit-testable.
 */
public fun applyInputToCamera(
    input: InputState,
    camera: FreeCamera,
    deltaSeconds: Float,
    moveSpeed: Float = 4f,
    lookSensitivity: Float = 0.0035f,
) {
    require(deltaSeconds >= 0f) { "deltaSeconds must be >= 0, got $deltaSeconds" }
    val delta = input.consumeMouseDelta()
    if (delta != MouseDelta.ZERO) {
        camera.look(
            deltaYaw = -delta.dx * lookSensitivity,
            deltaPitch = -delta.dy * lookSensitivity,
        )
    }
    val distance = moveSpeed * deltaSeconds
    if (distance != 0f) {
        camera.moveLocal(
            forwardAmount = input.axisForward() * distance,
            rightAmount = input.axisRight() * distance,
            upAmount = input.axisUp() * distance,
        )
    }
}

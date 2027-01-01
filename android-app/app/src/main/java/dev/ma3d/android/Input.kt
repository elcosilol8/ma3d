package dev.ma3d.android

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/** 2D point/vector in surface pixels. */
public data class Vec2(
    public val x: Float,
    public val y: Float,
) {
    public operator fun plus(other: Vec2): Vec2 = Vec2(x + other.x, y + other.y)

    public operator fun minus(other: Vec2): Vec2 = Vec2(x - other.x, y - other.y)

    public fun length(): Float = hypot(x, y)

    public fun distanceTo(other: Vec2): Float = (this - other).length()

    public companion object {
        public val ZERO: Vec2 = Vec2(0f, 0f)
    }
}

/** Lifecycle phase of one tracked pointer (finger or stylus). */
public enum class PointerPhase {
    DOWN,
    MOVE,
    UP,
    CANCEL,
}

/** One raw pointer sample, translated from MotionEvent by the activity. */
public data class PointerEvent(
    public val pointerId: Int,
    public val phase: PointerPhase,
    public val position: Vec2,
    public val timeMillis: Long,
    public val pressure: Float = 1f,
)

/** State of one pointer currently touching the surface. */
public data class TrackedPointer(
    public val pointerId: Int,
    public val downPosition: Vec2,
    public val position: Vec2,
    public val downTimeMillis: Long,
    public val pressure: Float,
) {
    public val dragDelta: Vec2 get() = position - downPosition
}

/** High-level gestures recognized from raw pointer streams. */
public sealed interface Gesture {
    public data class Tap(
        public val position: Vec2,
    ) : Gesture

    public data class LongPress(
        public val position: Vec2,
    ) : Gesture

    public data class Drag(
        public val pointerId: Int,
        public val position: Vec2,
        public val delta: Vec2,
    ) : Gesture

    public data class Pinch(
        public val center: Vec2,
        public val scaleFactor: Float,
        public val rotationDeltaRadians: Float,
    ) : Gesture

    public data class Swipe(
        public val direction: SwipeDirection,
        public val velocityPxPerSecond: Float,
    ) : Gesture
}

public enum class SwipeDirection {
    LEFT,
    RIGHT,
    UP,
    DOWN,
}

/**
 * Multi-touch tracker + gesture recognizer for the GameActivity
 * surface. The activity translates MotionEvents into [PointerEvent]s;
 * everything here is pure and JVM-tested. Recognizes tap, long press,
 * drag, two-finger pinch (scale + rotation) and fling swipes, with
 * thresholds in pixels/milliseconds the caller scales by density.
 */
public class GestureRecognizer(
    public val tapSlopPx: Float = 24f,
    public val tapTimeoutMillis: Long = 250L,
    public val longPressMillis: Long = 500L,
    public val swipeMinVelocityPxPerSecond: Float = 800f,
    public val swipeMinDistancePx: Float = 64f,
) {
    private val pointers = LinkedHashMap<Int, TrackedPointer>()
    private var pinchDistance: Float = 0f
    private var pinchAngle: Float = 0f
    private var longPressFiredFor: Int = NO_POINTER

    /** Pointers currently down, in the order they touched. */
    public fun activePointers(): List<TrackedPointer> = pointers.values.toList()

    public val isTouching: Boolean get() = pointers.isNotEmpty()

    /** Primary (first) pointer position, or null when not touching. */
    public fun primaryPosition(): Vec2? = pointers.values.firstOrNull()?.position

    /** Feeds one raw event; returns gestures it completed/started. */
    public fun onPointerEvent(event: PointerEvent): List<Gesture> =
        when (event.phase) {
            PointerPhase.DOWN -> onDown(event)
            PointerPhase.MOVE -> onMove(event)
            PointerPhase.UP -> onUp(event)
            PointerPhase.CANCEL -> {
                pointers.clear()
                longPressFiredFor = NO_POINTER
                emptyList()
            }
        }

    /**
     * Time-driven recognition (long press). Call once per frame with
     * the current time; fires at most once per touch.
     */
    public fun onFrame(timeMillis: Long): List<Gesture> {
        if (pointers.size != 1) return emptyList()
        val pointer = pointers.values.first()
        if (longPressFiredFor == pointer.pointerId) return emptyList()
        val held = timeMillis - pointer.downTimeMillis
        val moved = pointer.dragDelta.length()
        if (held >= longPressMillis && moved <= tapSlopPx) {
            longPressFiredFor = pointer.pointerId
            return listOf(Gesture.LongPress(pointer.position))
        }
        return emptyList()
    }

    public fun reset() {
        pointers.clear()
        longPressFiredFor = NO_POINTER
        pinchDistance = 0f
        pinchAngle = 0f
    }

    private fun onDown(event: PointerEvent): List<Gesture> {
        pointers[event.pointerId] =
            TrackedPointer(
                pointerId = event.pointerId,
                downPosition = event.position,
                position = event.position,
                downTimeMillis = event.timeMillis,
                pressure = event.pressure,
            )
        if (pointers.size == 2) {
            val (a, b) = pointers.values.toList()
            pinchDistance = a.position.distanceTo(b.position)
            pinchAngle = angleBetween(a.position, b.position)
        }
        return emptyList()
    }

    private fun onMove(event: PointerEvent): List<Gesture> {
        val tracked = pointers[event.pointerId] ?: return emptyList()
        val delta = event.position - tracked.position
        pointers[event.pointerId] = tracked.copy(position = event.position, pressure = event.pressure)
        if (pointers.size == 2) {
            val (a, b) = pointers.values.toList()
            val distance = a.position.distanceTo(b.position)
            val angle = angleBetween(a.position, b.position)
            val gestures = mutableListOf<Gesture>()
            if (pinchDistance > 0f && distance > 0f) {
                gestures +=
                    Gesture.Pinch(
                        center = Vec2((a.position.x + b.position.x) / 2f, (a.position.y + b.position.y) / 2f),
                        scaleFactor = distance / pinchDistance,
                        rotationDeltaRadians = normalizeAngle(angle - pinchAngle),
                    )
            }
            pinchDistance = distance
            pinchAngle = angle
            return gestures
        }
        return if (delta.length() > 0f) {
            listOf(Gesture.Drag(event.pointerId, event.position, delta))
        } else {
            emptyList()
        }
    }

    private fun onUp(event: PointerEvent): List<Gesture> {
        val tracked = pointers.remove(event.pointerId) ?: return emptyList()
        if (longPressFiredFor == event.pointerId) longPressFiredFor = NO_POINTER
        if (pointers.isNotEmpty()) return emptyList()
        val duration = (event.timeMillis - tracked.downTimeMillis).coerceAtLeast(1L)
        val travel = event.position - tracked.downPosition
        val distance = travel.length()
        val velocity = distance / duration * 1000f
        return when {
            distance <= tapSlopPx && duration <= tapTimeoutMillis ->
                listOf(Gesture.Tap(event.position))
            distance >= swipeMinDistancePx && velocity >= swipeMinVelocityPxPerSecond ->
                listOf(Gesture.Swipe(directionOf(travel), velocity))
            else -> emptyList()
        }
    }

    private fun directionOf(travel: Vec2): SwipeDirection =
        if (abs(travel.x) >= abs(travel.y)) {
            if (travel.x >= 0f) SwipeDirection.RIGHT else SwipeDirection.LEFT
        } else {
            if (travel.y >= 0f) SwipeDirection.DOWN else SwipeDirection.UP
        }

    private fun angleBetween(
        a: Vec2,
        b: Vec2,
    ): Float = atan2(b.y - a.y, b.x - a.x)

    private fun normalizeAngle(angle: Float): Float {
        var result = angle
        while (result > PI_FLOAT) result -= 2f * PI_FLOAT
        while (result < -PI_FLOAT) result += 2f * PI_FLOAT
        return result
    }

    private companion object {
        const val NO_POINTER: Int = -1
        const val PI_FLOAT: Float = 3.1415927f
    }
}

/** Gamepad buttons the runtime maps from KeyEvent codes. */
public enum class GamepadButton {
    A,
    B,
    X,
    Y,
    L1,
    R1,
    L2,
    R2,
    START,
    SELECT,
    DPAD_UP,
    DPAD_DOWN,
    DPAD_LEFT,
    DPAD_RIGHT,
    BACK,
}

/**
 * Gamepad state: buttons plus analog sticks/triggers with dead-zone
 * handling. The activity feeds KeyEvent/MotionEvent values in; the
 * dead zone and normalization live here so they are JVM-tested.
 */
public class GamepadState(
    public val deadZone: Float = 0.15f,
) {
    private val pressed = mutableSetOf<GamepadButton>()

    public var leftStick: Vec2 = Vec2.ZERO
        private set
    public var rightStick: Vec2 = Vec2.ZERO
        private set
    public var leftTrigger: Float = 0f
        private set
    public var rightTrigger: Float = 0f
        private set

    public fun isPressed(button: GamepadButton): Boolean = button in pressed

    public fun pressedButtons(): Set<GamepadButton> = pressed.toSet()

    /** Returns true when the button state actually changed. */
    public fun setButton(
        button: GamepadButton,
        down: Boolean,
    ): Boolean = if (down) pressed.add(button) else pressed.remove(button)

    public fun setSticks(
        left: Vec2,
        right: Vec2,
    ) {
        leftStick = applyDeadZone(left)
        rightStick = applyDeadZone(right)
    }

    public fun setTriggers(
        left: Float,
        right: Float,
    ) {
        leftTrigger = left.coerceIn(0f, 1f)
        rightTrigger = right.coerceIn(0f, 1f)
    }

    public fun clear() {
        pressed.clear()
        leftStick = Vec2.ZERO
        rightStick = Vec2.ZERO
        leftTrigger = 0f
        rightTrigger = 0f
    }

    /**
     * Radial dead zone: magnitudes below [deadZone] read as zero,
     * the rest is rescaled to [0, 1] so full deflection still reads 1.
     */
    public fun applyDeadZone(stick: Vec2): Vec2 {
        val magnitude = stick.length()
        if (magnitude <= deadZone) return Vec2.ZERO
        val scaled = ((magnitude - deadZone) / (1f - deadZone)).coerceAtMost(1f)
        val factor = scaled / magnitude
        return Vec2(stick.x * factor, stick.y * factor)
    }
}

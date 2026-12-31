package dev.ma3d.platformandroid

/**
 * Android platform model: lifecycle, touch and permission state machines in
 * pure Kotlin. There is no Android SDK in the build VM, so this module is
 * JVM-tested model code only. Android runtime behavior is unverified until a
 * device or emulator lane exists, and reports must say so in those words.
 */
public enum class AndroidLifecycle { CREATED, STARTED, RESUMED, PAUSED, STOPPED, DESTROYED }

public class AndroidLifecycleMachine {
    public var state: AndroidLifecycle = AndroidLifecycle.CREATED
        private set

    private val allowed: Map<AndroidLifecycle, Set<AndroidLifecycle>> =
        mapOf(
            AndroidLifecycle.CREATED to setOf(AndroidLifecycle.STARTED, AndroidLifecycle.DESTROYED),
            AndroidLifecycle.STARTED to setOf(AndroidLifecycle.RESUMED, AndroidLifecycle.STOPPED),
            AndroidLifecycle.RESUMED to setOf(AndroidLifecycle.PAUSED),
            AndroidLifecycle.PAUSED to setOf(AndroidLifecycle.RESUMED, AndroidLifecycle.STOPPED),
            AndroidLifecycle.STOPPED to setOf(AndroidLifecycle.STARTED, AndroidLifecycle.DESTROYED),
            AndroidLifecycle.DESTROYED to emptySet(),
        )

    public fun transitionTo(next: AndroidLifecycle): Boolean {
        if (next !in allowed.getValue(state)) return false
        state = next
        return true
    }

    public val isInteractive: Boolean get() = state == AndroidLifecycle.RESUMED
}

public enum class TouchAction { DOWN, MOVE, UP, CANCEL }

public data class TouchEvent(
    public val pointerId: Int,
    public val action: TouchAction,
    public val x: Float,
    public val y: Float,
)

/** Tracks active touch pointers and derives a virtual joystick vector. */
public class TouchTracker {
    private val active = sortedMapOf<Int, Pair<Float, Float>>()

    public fun onEvent(event: TouchEvent) {
        when (event.action) {
            TouchAction.DOWN, TouchAction.MOVE -> active[event.pointerId] = event.x to event.y
            TouchAction.UP, TouchAction.CANCEL -> active.remove(event.pointerId)
        }
    }

    public val activeCount: Int get() = active.size

    /** Joystick vector from the first active pointer relative to [origin], clamped to radius 1. */
    public fun joystick(
        originX: Float,
        originY: Float,
        radiusPixels: Float,
    ): Pair<Float, Float> {
        val first = active.values.firstOrNull() ?: return 0f to 0f
        var dx = (first.first - originX) / radiusPixels
        var dy = (first.second - originY) / radiusPixels
        val length = kotlin.math.sqrt(dx * dx + dy * dy)
        if (length > 1f) {
            dx /= length
            dy /= length
        }
        return dx to dy
    }
}

public enum class PermissionState { UNKNOWN, GRANTED, DENIED, DENIED_PERMANENTLY }

public class PermissionModel {
    private val states = sortedMapOf<String, PermissionState>()

    public fun stateOf(permission: String): PermissionState = states[permission] ?: PermissionState.UNKNOWN

    public fun record(
        permission: String,
        state: PermissionState,
    ) {
        states[permission] = state
    }

    public fun allGranted(permissions: List<String>): Boolean = permissions.all { stateOf(it) == PermissionState.GRANTED }
}

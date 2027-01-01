package dev.ma3d.android

/** Activity lifecycle as the runtime sees it (mirrors GameActivity). */
public enum class LifecycleState {
    CREATED,
    STARTED,
    RESUMED,
    PAUSED,
    STOPPED,
    DESTROYED,
}

/** Surface lifecycle from GameActivity's SurfaceHolder callbacks. */
public enum class SurfaceState {
    NONE,
    CREATED,
    CHANGED,
    DESTROYED,
}

/**
 * Runtime state machine joining activity lifecycle and surface
 * lifecycle — the two clocks every Android game must reconcile.
 * Rendering is allowed only while RESUMED with a live surface of
 * non-zero size; simulation steps only while rendering is allowed,
 * so backgrounding never produces a catch-up burst.
 *
 * The activity forwards GameActivity callbacks here; every transition
 * is pure and JVM-tested, including the awkward orders Android really
 * produces (surface destroyed while paused, resize during rotation,
 * destroy without stop).
 */
public class AndroidRuntime(
    public val clock: FrameClock = FrameClock(),
    public val gestures: GestureRecognizer = GestureRecognizer(),
    public val gamepad: GamepadState = GamepadState(),
    public val gyroAim: GyroAim = GyroAim(),
) {
    public var lifecycle: LifecycleState = LifecycleState.CREATED
        private set
    public var surface: SurfaceState = SurfaceState.NONE
        private set
    public var surfaceWidth: Int = 0
        private set
    public var surfaceHeight: Int = 0
        private set
    public var surfaceFormat: Int = 0
        private set
    public var hasWindowFocus: Boolean = false
        private set

    /** Frames actually rendered (drawn to a locked canvas). */
    public var renderedFrames: Long = 0
        private set

    /** True when a frame may be simulated and drawn right now. */
    public val canRender: Boolean
        get() =
            lifecycle == LifecycleState.RESUMED &&
                (surface == SurfaceState.CREATED || surface == SurfaceState.CHANGED) &&
                surfaceWidth > 0 &&
                surfaceHeight > 0

    public val isDestroyed: Boolean get() = lifecycle == LifecycleState.DESTROYED

    public fun onStart() {
        if (lifecycle == LifecycleState.CREATED || lifecycle == LifecycleState.STOPPED) {
            lifecycle = LifecycleState.STARTED
        }
    }

    public fun onResume() {
        if (lifecycle != LifecycleState.DESTROYED) {
            lifecycle = LifecycleState.RESUMED
            clock.pause()
        }
    }

    public fun onPause() {
        if (lifecycle == LifecycleState.RESUMED) {
            lifecycle = LifecycleState.PAUSED
        }
        clock.pause()
        gestures.reset()
        gamepad.clear()
    }

    public fun onStop() {
        if (lifecycle != LifecycleState.DESTROYED) {
            lifecycle = LifecycleState.STOPPED
        }
        clock.pause()
    }

    public fun onDestroy() {
        lifecycle = LifecycleState.DESTROYED
        surface = SurfaceState.DESTROYED
        clock.pause()
        gestures.reset()
        gamepad.clear()
    }

    public fun onWindowFocusChanged(hasFocus: Boolean) {
        hasWindowFocus = hasFocus
        if (!hasFocus) {
            // Losing focus (notification shade, multi-window) must not
            // leave stuck touches or a held gamepad button behind.
            gestures.reset()
            gamepad.clear()
        }
    }

    public fun onSurfaceCreated(
        width: Int,
        height: Int,
    ) {
        surface = SurfaceState.CREATED
        surfaceWidth = width
        surfaceHeight = height
        clock.pause()
    }

    public fun onSurfaceChanged(
        format: Int,
        width: Int,
        height: Int,
    ) {
        surface = SurfaceState.CHANGED
        surfaceFormat = format
        surfaceWidth = width
        surfaceHeight = height
    }

    public fun onSurfaceDestroyed() {
        surface = SurfaceState.DESTROYED
        surfaceWidth = 0
        surfaceHeight = 0
        clock.pause()
        gestures.reset()
    }

    /**
     * One Choreographer frame: returns the fixed simulation steps to
     * run before drawing, or -1 when this frame must not render at
     * all (paused, no surface, destroyed).
     */
    public fun onFrame(frameTimeNanos: Long): Int {
        if (!canRender) return -1
        return clock.advance(frameTimeNanos)
    }

    public fun onFrameRendered() {
        renderedFrames++
    }

    /** Aspect ratio of the current surface, 0 when there is none. */
    public fun aspectRatio(): Float = if (surfaceHeight > 0) surfaceWidth.toFloat() / surfaceHeight.toFloat() else 0f

    public fun isLandscape(): Boolean = surfaceWidth >= surfaceHeight && surfaceWidth > 0
}

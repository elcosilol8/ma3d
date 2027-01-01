package dev.ma3d.android

/**
 * Fixed-timestep frame clock for the Ma3d Android runtime.
 *
 * GameActivity delivers surface frames at the display refresh rate
 * (60/90/120 Hz, and it changes with power saving). Gameplay must not
 * depend on that rate, so wall-clock frame times are accumulated and
 * consumed in fixed [stepNanos] steps — the same deterministic model
 * the toolchain's `ma3d run --frames` uses on desktop. A spiral-of-
 * death guard caps the steps per frame and drops the excess time
 * (counted in [droppedNanos]) instead of slowing the game down.
 *
 * Pure Kotlin with no Android imports: unit-tested on the JVM.
 */
public class FrameClock(
    public val stepNanos: Long = DEFAULT_STEP_NANOS,
    public val maxStepsPerFrame: Int = DEFAULT_MAX_STEPS,
) {
    init {
        require(stepNanos > 0) { "stepNanos must be positive" }
        require(maxStepsPerFrame > 0) { "maxStepsPerFrame must be positive" }
    }

    /** Simulation time consumed so far, in nanoseconds. */
    public var simulatedNanos: Long = 0
        private set

    /** Total fixed steps executed since creation/reset. */
    public var totalSteps: Long = 0
        private set

    /** Time discarded by the spiral-of-death guard. */
    public var droppedNanos: Long = 0
        private set

    /** Frames presented (calls to [advance]). */
    public var presentedFrames: Long = 0
        private set

    private var accumulatorNanos: Long = 0
    private var lastFrameNanos: Long = UNSET

    /** Leftover accumulated time not yet consumed by a step. */
    public val pendingNanos: Long get() = accumulatorNanos

    /** Interpolation factor in [0, 1) between the last two steps. */
    public val alpha: Double get() = accumulatorNanos.toDouble() / stepNanos.toDouble()

    /** Fixed step in seconds, for gameplay `update(dt)`. */
    public val stepSeconds: Double get() = stepNanos / 1_000_000_000.0

    /**
     * Advances the clock to [frameTimeNanos] (Choreographer time) and
     * returns how many fixed steps the caller must simulate now. The
     * first call only establishes the baseline and returns 0. Times
     * moving backwards (clock adjustments) are ignored.
     */
    public fun advance(frameTimeNanos: Long): Int {
        presentedFrames++
        if (lastFrameNanos == UNSET) {
            lastFrameNanos = frameTimeNanos
            return 0
        }
        val elapsed = frameTimeNanos - lastFrameNanos
        lastFrameNanos = frameTimeNanos
        if (elapsed <= 0) return 0
        accumulatorNanos += elapsed
        var steps = 0
        while (accumulatorNanos >= stepNanos && steps < maxStepsPerFrame) {
            accumulatorNanos -= stepNanos
            simulatedNanos += stepNanos
            totalSteps++
            steps++
        }
        if (accumulatorNanos >= stepNanos) {
            // The display hitched (or the app was backgrounded): drop
            // whole steps beyond the cap, keep the sub-step remainder
            // so interpolation phase is preserved.
            val dropped = accumulatorNanos - (accumulatorNanos % stepNanos)
            droppedNanos += dropped
            accumulatorNanos -= dropped
        }
        return steps
    }

    /**
     * Pauses the clock: the next [advance] re-baselines instead of
     * simulating the whole paused duration. Called on lifecycle pause
     * and surface loss.
     */
    public fun pause() {
        lastFrameNanos = UNSET
        accumulatorNanos = 0
    }

    public fun reset() {
        pause()
        simulatedNanos = 0
        totalSteps = 0
        droppedNanos = 0
        presentedFrames = 0
    }

    /** Average presented frame rate over simulated time, 0 when unknown. */
    public fun averageFps(): Double =
        if (simulatedNanos == 0L) {
            0.0
        } else {
            presentedFrames * 1_000_000_000.0 / simulatedNanos.toDouble()
        }

    public companion object {
        /** 60 Hz fixed step: 16_666_667 ns. */
        public const val DEFAULT_STEP_NANOS: Long = 16_666_667L
        public const val DEFAULT_MAX_STEPS: Int = 5
        private const val UNSET: Long = Long.MIN_VALUE

        /** Clock stepping at [hz] fixed updates per second. */
        public fun atHz(hz: Int): FrameClock {
            require(hz > 0) { "hz must be positive" }
            return FrameClock(stepNanos = 1_000_000_000L / hz)
        }
    }
}

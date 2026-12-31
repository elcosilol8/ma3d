package dev.ma3d.gameplay

import kotlin.math.max
import kotlin.math.min

/**
 * Fixed-timestep simulation loop with an accumulator, interpolation alpha,
 * time scaling, pause/step-single-frame debugging and a spiral-of-death
 * guard.
 *
 * The contract that matters for determinism: the sequence of simulation
 * steps depends only on total simulated time, never on how frame times were
 * sliced. Feeding 1/30 s once or 1/60 s twice runs the same two steps with
 * the same step indices, so a replay recorded at one refresh rate verifies
 * at another. [advance] is pure arithmetic on caller-supplied frame times;
 * the loop never reads a clock.
 *
 * Excess time beyond [maxStepsPerFrame] is dropped and accounted in
 * [droppedSeconds] instead of being simulated late: a hitching frame slows
 * the game briefly rather than spiralling.
 */
public class FixedStepLoop(
    public val stepSeconds: Double = 1.0 / 60.0,
    public val maxStepsPerFrame: Int = 5,
) {
    init {
        require(stepSeconds.isFinite() && stepSeconds > 0.0) {
            "stepSeconds must be positive and finite, got $stepSeconds"
        }
        require(maxStepsPerFrame > 0) { "maxStepsPerFrame must be positive" }
    }

    private var accumulator: Double = 0.0

    /** Index of the next step to run; steps are numbered from 0. */
    public var nextStepIndex: Long = 0L
        private set

    /** Total steps executed since construction/reset. */
    public var stepsExecuted: Long = 0L
        private set

    /** Simulated seconds dropped by the spiral guard. */
    public var droppedSeconds: Double = 0.0
        private set

    /** Frames presented to [advance]. */
    public var framesPresented: Long = 0L
        private set

    /** Multiplier on incoming frame time (slow motion / fast forward). */
    public var timeScale: Double = 1.0
        set(value) {
            require(value.isFinite() && value >= 0.0) { "timeScale must be >= 0, got $value" }
            field = value
        }

    public var paused: Boolean = false
        private set

    private var queuedSingleSteps: Int = 0

    /** Leftover accumulated time not yet covering a whole step. */
    public val accumulatedSeconds: Double get() = accumulator

    /** Interpolation factor in [0, 1): how far render time is between steps. */
    public val interpolationAlpha: Double
        get() = (accumulator / stepSeconds).coerceIn(0.0, 1.0 - EPSILON)

    /** Simulated time of the most recently completed step boundary. */
    public val simulatedSeconds: Double get() = stepsExecuted * stepSeconds

    public fun pause() {
        paused = true
    }

    public fun resume() {
        paused = false
        queuedSingleSteps = 0
    }

    /** Queues one step to run on the next [advance] even while paused. */
    public fun stepOnce() {
        queuedSingleSteps++
    }

    /**
     * Presents one rendered frame of [frameSeconds] and runs [step] once
     * per whole fixed step it covers, passing the step index. Returns how
     * many steps ran. While paused, only [stepOnce] requests run.
     */
    public fun advance(
        frameSeconds: Double,
        step: (stepIndex: Long) -> Unit,
    ): Int {
        require(frameSeconds.isFinite() && frameSeconds >= 0.0) {
            "frameSeconds must be >= 0, got $frameSeconds"
        }
        framesPresented++
        if (paused) {
            var ran = 0
            while (queuedSingleSteps > 0) {
                queuedSingleSteps--
                runStep(step)
                ran++
            }
            return ran
        }
        accumulator += frameSeconds * timeScale
        var ran = 0
        // Epsilon absorbs float slicing error: 3 * (1/60) presented as one
        // 0.05 frame must run exactly 3 steps, and vice versa.
        while (accumulator >= stepSeconds - EPSILON && ran < maxStepsPerFrame) {
            runStep(step)
            accumulator -= stepSeconds
            ran++
        }
        if (accumulator < 0.0) accumulator = 0.0
        if (ran == maxStepsPerFrame && accumulator >= stepSeconds - EPSILON) {
            droppedSeconds += accumulator
            accumulator = 0.0
        }
        return ran
    }

    /**
     * Runs exactly [steps] fixed steps regardless of frame time: the
     * headless/replay path. Step indices continue the same sequence
     * [advance] would have produced.
     */
    public fun runSteps(
        steps: Int,
        step: (stepIndex: Long) -> Unit,
    ): Int {
        require(steps >= 0) { "steps must be >= 0, got $steps" }
        repeat(steps) { runStep(step) }
        return steps
    }

    private fun runStep(step: (stepIndex: Long) -> Unit) {
        step(nextStepIndex)
        nextStepIndex++
        stepsExecuted++
    }

    /** Clears accumulator and counters; step indices restart from 0. */
    public fun reset() {
        accumulator = 0.0
        nextStepIndex = 0L
        stepsExecuted = 0L
        droppedSeconds = 0.0
        framesPresented = 0L
        queuedSingleSteps = 0
        paused = false
        timeScale = 1.0
    }

    public fun report(): String =
        "fixedStep stepSeconds=$stepSeconds steps=$stepsExecuted frames=$framesPresented " +
            "alpha=${String.format(java.util.Locale.ROOT, "%.3f", interpolationAlpha)} " +
            "droppedSeconds=${String.format(java.util.Locale.ROOT, "%.3f", droppedSeconds)} " +
            "timeScale=$timeScale paused=$paused"

    public companion object {
        private const val EPSILON: Double = 1e-9

        /** Steps needed to cover [seconds] at [stepSeconds], rounded down. */
        public fun stepsFor(
            seconds: Double,
            stepSeconds: Double,
        ): Long {
            require(stepSeconds > 0.0) { "stepSeconds must be positive" }
            require(seconds >= 0.0) { "seconds must be >= 0" }
            return (seconds / stepSeconds + EPSILON).toLong()
        }
    }
}

/**
 * Smoothed frame-time statistics for loop diagnostics: exponential moving
 * average plus worst-frame tracking, fed by the same frame times the loop
 * consumes. Presentation-side only; never feeds the simulation.
 */
public class FramePacer(
    public val smoothing: Double = 0.1,
) {
    init {
        require(smoothing > 0.0 && smoothing <= 1.0) { "smoothing must be in (0, 1]" }
    }

    public var frames: Long = 0L
        private set

    public var smoothedFrameSeconds: Double = 0.0
        private set

    public var worstFrameSeconds: Double = 0.0
        private set

    public var totalFrameSeconds: Double = 0.0
        private set

    public val averageFrameSeconds: Double
        get() = if (frames == 0L) 0.0 else totalFrameSeconds / frames

    public val smoothedFps: Double
        get() = if (smoothedFrameSeconds <= 0.0) 0.0 else 1.0 / smoothedFrameSeconds

    public fun record(frameSeconds: Double) {
        require(frameSeconds.isFinite() && frameSeconds >= 0.0) {
            "frameSeconds must be >= 0, got $frameSeconds"
        }
        frames++
        totalFrameSeconds += frameSeconds
        worstFrameSeconds = max(worstFrameSeconds, frameSeconds)
        smoothedFrameSeconds =
            if (frames == 1L) {
                frameSeconds
            } else {
                smoothedFrameSeconds + smoothing * (frameSeconds - smoothedFrameSeconds)
            }
    }

    /** True when the smoothed frame time fits [targetFps] with [headroom]. */
    public fun meetsTarget(
        targetFps: Double,
        headroom: Double = 0.0,
    ): Boolean {
        require(targetFps > 0.0) { "targetFps must be positive" }
        require(headroom in 0.0..1.0) { "headroom must be in [0, 1]" }
        if (frames == 0L) return false
        return smoothedFrameSeconds <= (1.0 / targetFps) * (1.0 - headroom)
    }

    public fun reset() {
        frames = 0L
        smoothedFrameSeconds = 0.0
        worstFrameSeconds = 0.0
        totalFrameSeconds = 0.0
    }

    public fun report(): String =
        "pacer frames=$frames avgMs=${formatMillis(averageFrameSeconds)} " +
            "smoothedMs=${formatMillis(smoothedFrameSeconds)} " +
            "worstMs=${formatMillis(worstFrameSeconds)} fps=" +
            String.format(java.util.Locale.ROOT, "%.1f", smoothedFps)

    private fun formatMillis(seconds: Double): String = String.format(java.util.Locale.ROOT, "%.2f", seconds * 1000.0)
}

/**
 * Interpolates between the previous and current simulation states for
 * rendering. Values are stored per key as floats (positions, angles);
 * [sample] blends by the loop alpha. Keys absent from the previous state
 * (newly spawned) sample as their current value, so spawns do not slide in
 * from the origin.
 */
public class StateInterpolator {
    private var previous: Map<String, FloatArray> = emptyMap()
    private var current: Map<String, FloatArray> = emptyMap()

    /** Pushes the newest simulation state; the old current becomes previous. */
    public fun push(state: Map<String, FloatArray>) {
        previous = current
        current = state.mapValues { it.value.copyOf() }
    }

    public fun sample(
        key: String,
        alpha: Double,
    ): FloatArray? {
        val now = current[key] ?: return null
        val before = previous[key] ?: return now.copyOf()
        if (before.size != now.size) return now.copyOf()
        val t = alpha.coerceIn(0.0, 1.0).toFloat()
        return FloatArray(now.size) { i -> before[i] + (now[i] - before[i]) * t }
    }

    public fun keys(): Set<String> = current.keys

    public fun clear() {
        previous = emptyMap()
        current = emptyMap()
    }

    public companion object {
        /** Shortest-arc angle blend for yaw interpolation across the wrap. */
        public fun blendAngle(
            fromRadians: Float,
            toRadians: Float,
            alpha: Float,
        ): Float {
            val twoPi = (2.0 * Math.PI).toFloat()
            var delta = (toRadians - fromRadians) % twoPi
            if (delta > Math.PI) delta -= twoPi
            if (delta < -Math.PI) delta += twoPi
            return fromRadians + delta * alpha.coerceIn(0f, 1f)
        }

        /** Clamped linear blend used by render interpolation. */
        public fun blend(
            from: Float,
            to: Float,
            alpha: Float,
        ): Float = from + (to - from) * min(1f, max(0f, alpha))
    }
}

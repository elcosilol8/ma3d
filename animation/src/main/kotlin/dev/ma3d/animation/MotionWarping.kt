package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// Motion warping: bending a canned animation so it lands exactly where
// gameplay needs it -- a vault that clears this ledge, a takedown that
// connects with that enemy, a jump that reaches the far platform.
//
// The model follows the industry approach (Unreal Motion Warping): the clip
// declares warp windows with authored start/end root transforms; at runtime
// a target transform replaces the authored end (or start), and the root
// trajectory inside the window is re-shaped with a smooth warp function so
// the character arrives exactly at the target with matching facing, while
// the pose itself plays untouched. Stride warping scales locomotion root
// speed to match actual ground speed (no foot skating), and orientation
// warping rotates the root toward movement direction within a limit.
//
// All functions are pure and deterministic: same clip data, same target,
// same warped trajectory on every platform.

/** A warp window inside a clip, with authored root transforms at its ends. */
public data class WarpWindow(
    public val name: String,
    public val startTime: Float,
    public val endTime: Float,
    public val authoredStartPosition: Vec3,
    public val authoredEndPosition: Vec3,
    public val authoredStartYaw: Float = 0f,
    public val authoredEndYaw: Float = 0f,
) {
    init {
        require(name.isNotBlank()) { "warp window name must not be blank" }
        require(endTime > startTime) { "warp window end must be after start" }
        require(authoredStartPosition.isFinite() && authoredEndPosition.isFinite()) {
            "authored positions must be finite"
        }
    }

    public val duration: Float
        get() = endTime - startTime

    public fun authoredDisplacement(): Vec3 = authoredEndPosition - authoredStartPosition

    /** Normalised position of [time] inside the window, clamped to [0,1]. */
    public fun alpha(time: Float): Float = ((time - startTime) / duration).coerceIn(0f, 1f)

    public fun contains(time: Float): Boolean = time in startTime..endTime
}

/** Runtime target that replaces a window's authored end transform. */
public data class WarpTarget(
    public val position: Vec3,
    public val yaw: Float,
    /** How much of the vertical difference to honour (0 = keep authored height). */
    public val verticalWeight: Float = 1f,
    /** Maximum extra stretch allowed, as a multiple of authored distance. */
    public val maxStretchRatio: Float = 2.5f,
) {
    init {
        require(position.isFinite()) { "warp target position must be finite" }
        require(verticalWeight in 0f..1f) { "verticalWeight must be in [0,1]" }
        require(maxStretchRatio >= 1f) { "maxStretchRatio must be >= 1" }
    }
}

/** Warped root transform at one instant. */
public data class WarpedRoot(
    public val position: Vec3,
    public val yaw: Float,
    /** True when the target had to be clamped by maxStretchRatio. */
    public val clamped: Boolean,
)

/** Easing shapes for distributing warp offset across the window. */
public enum class WarpCurve {
    /** Offset grows linearly; constant extra velocity. */
    LINEAR,

    /** Smoothstep: gentle at both ends, fastest mid-window. */
    SMOOTH,

    /** Ease-out: most correction early (good for aligning to a target). */
    EASE_OUT,

    /** Ease-in: correction late (good for leaving a start pose). */
    EASE_IN,
}

public object MotionWarping {
    /**
     * Warps [authoredPosition]/[authoredYaw] (the clip's root at [time])
     * inside [window] toward [target]. The correction is the difference
     * between target and authored end, distributed by [curve] over the
     * window, so at window start the root is untouched and at window end it
     * sits exactly on the target (unless clamped by stretch ratio).
     */
    public fun warpRoot(
        window: WarpWindow,
        target: WarpTarget,
        time: Float,
        authoredPosition: Vec3,
        authoredYaw: Float,
        curve: WarpCurve = WarpCurve.SMOOTH,
    ): WarpedRoot {
        val alpha = window.alpha(time)
        val weight = curveWeight(curve, alpha)
        val authoredEnd = window.authoredEndPosition
        var correction =
            Vec3(
                target.position.x - authoredEnd.x,
                (target.position.y - authoredEnd.y) * target.verticalWeight,
                target.position.z - authoredEnd.z,
            )
        var clamped = false
        val authoredLength = window.authoredDisplacement().length()
        val desiredLength = (window.authoredDisplacement() + correction).length()
        if (authoredLength > 1e-6f && desiredLength > authoredLength * target.maxStretchRatio) {
            val excess = desiredLength - authoredLength * target.maxStretchRatio
            val direction = (window.authoredDisplacement() + correction).normalized()
            correction -= direction * excess
            clamped = true
        }
        val yawCorrection = wrapAngle(target.yaw - window.authoredEndYaw)
        return WarpedRoot(
            position = authoredPosition + correction * weight,
            yaw = wrapAngle(authoredYaw + yawCorrection * weight),
            clamped = clamped,
        )
    }

    /**
     * Warps a whole sampled root trajectory (positions at uniform times from
     * [startTime] with [sampleInterval]) through a window. Samples outside
     * the window pass through unchanged; the final in-window sample lands on
     * the target. This is the offline/editor preview path and the test path.
     */
    public fun warpTrajectory(
        window: WarpWindow,
        target: WarpTarget,
        samples: List<Vec3>,
        startTime: Float,
        sampleInterval: Float,
        curve: WarpCurve = WarpCurve.SMOOTH,
    ): List<Vec3> {
        require(sampleInterval > 0f) { "sampleInterval must be positive" }
        return samples.mapIndexed { index, position ->
            val time = startTime + index * sampleInterval
            if (!window.contains(time)) {
                position
            } else {
                warpRoot(window, target, time, position, 0f, curve).position
            }
        }
    }

    public fun curveWeight(
        curve: WarpCurve,
        alpha: Float,
    ): Float {
        val t = alpha.coerceIn(0f, 1f)
        return when (curve) {
            WarpCurve.LINEAR -> t
            WarpCurve.SMOOTH -> t * t * (3f - 2f * t)
            WarpCurve.EASE_OUT -> 1f - (1f - t) * (1f - t)
            WarpCurve.EASE_IN -> t * t
        }
    }

    /**
     * Stride warping: playback rate multiplier so the clip's authored ground
     * speed matches [actualSpeed], clamped to avoid absurd rates. Returns
     * rate and the residual foot-skate speed after clamping.
     */
    public fun strideWarp(
        authoredSpeed: Float,
        actualSpeed: Float,
        minRate: Float = 0.5f,
        maxRate: Float = 2f,
    ): Pair<Float, Float> {
        require(authoredSpeed > 0f) { "authoredSpeed must be positive" }
        require(actualSpeed >= 0f) { "actualSpeed must be >= 0" }
        require(minRate > 0f && maxRate >= minRate) { "invalid rate clamp" }
        val rate = (actualSpeed / authoredSpeed).coerceIn(minRate, maxRate)
        val skate = abs(actualSpeed - authoredSpeed * rate)
        return rate to skate
    }

    /**
     * Orientation warping: yaw offset that turns the character toward
     * [movementDirection] while playing a clip authored facing
     * [authoredYaw], limited to [maxOffsetRadians] so strafing reads as
     * strafing instead of snapping. Returns the offset to add to root yaw.
     */
    public fun orientationWarpOffset(
        authoredYaw: Float,
        movementDirection: Vec3,
        maxOffsetRadians: Float = 1.2f,
    ): Float {
        require(maxOffsetRadians >= 0f) { "maxOffsetRadians must be >= 0" }
        val horizontal = Vec3(movementDirection.x, 0f, movementDirection.z)
        if (horizontal.lengthSquared() < 1e-9f) return 0f
        val desiredYaw = atan2(-horizontal.x, -horizontal.z)
        val offset = wrapAngle(desiredYaw - authoredYaw)
        return offset.coerceIn(-maxOffsetRadians, maxOffsetRadians)
    }

    /**
     * Computes a vault/mantle warp target from a ledge: the landing point is
     * [ledgePoint] pushed [clearance] metres along [facing] and dropped to
     * [landingHeight]; yaw faces the travel direction. Returns null when the
     * ledge is outside the vaultable height band.
     */
    public fun vaultTarget(
        characterPosition: Vec3,
        ledgePoint: Vec3,
        facing: Vec3,
        landingHeight: Float,
        minLedgeHeight: Float = 0.4f,
        maxLedgeHeight: Float = 1.6f,
        clearance: Float = 0.45f,
    ): WarpTarget? {
        val ledgeHeight = ledgePoint.y - characterPosition.y
        if (ledgeHeight < minLedgeHeight || ledgeHeight > maxLedgeHeight) return null
        val horizontalFacing = Vec3(facing.x, 0f, facing.z)
        if (horizontalFacing.lengthSquared() < 1e-9f) return null
        val forward = horizontalFacing.normalized()
        val landing =
            Vec3(
                ledgePoint.x + forward.x * clearance,
                landingHeight,
                ledgePoint.z + forward.z * clearance,
            )
        return WarpTarget(
            position = landing,
            yaw = atan2(-forward.x, -forward.z),
        )
    }

    /**
     * Aligns an interaction animation to a target point (lever, door handle,
     * takedown victim): warp target at [interactionPoint] offset back along
     * its facing by [standOffDistance], facing the point.
     */
    public fun interactionTarget(
        interactionPoint: Vec3,
        interactionFacing: Vec3,
        standOffDistance: Float,
        groundHeight: Float,
    ): WarpTarget {
        require(standOffDistance >= 0f) { "standOffDistance must be >= 0" }
        val horizontal = Vec3(interactionFacing.x, 0f, interactionFacing.z)
        val forward =
            if (horizontal.lengthSquared() > 1e-9f) horizontal.normalized() else Vec3.FORWARD
        val position =
            Vec3(
                interactionPoint.x - forward.x * standOffDistance,
                groundHeight,
                interactionPoint.z - forward.z * standOffDistance,
            )
        return WarpTarget(position, atan2(-forward.x, -forward.z))
    }

    /** Yaw (radians, 0 facing -Z) to a quaternion around Y. */
    public fun yawToQuat(yaw: Float): Quat = Quat.axisAngle(Vec3.UP, yaw)

    /** Forward vector for a yaw (0 facing -Z, right-handed Y-up). */
    public fun yawForward(yaw: Float): Vec3 = Vec3(-sin(yaw), 0f, -cos(yaw))

    /** Wraps an angle to [-PI, PI]. */
    public fun wrapAngle(angle: Float): Float {
        var result = angle
        while (result > PI) result -= TAU
        while (result < -PI) result += TAU
        return result
    }

    /** Shortest-arc yaw interpolation. */
    public fun lerpYaw(
        from: Float,
        to: Float,
        t: Float,
    ): Float = wrapAngle(from + wrapAngle(to - from) * t.coerceIn(0f, 1f))

    private const val PI: Float = 3.141592653589793f
    private const val TAU: Float = 6.283185307179586f
}

/**
 * Phase-synchronised locomotion blending.
 *
 * Walk/run cycles blend cleanly only when their gait phases align (left
 * foot strike with left foot strike). This tracker owns a normalised phase
 * in [0,1), advances it by distance travelled over stride length, and
 * reports foot-strike events and the phase-matched sample times for two
 * clips of different durations -- the sync-group mechanism, reduced to the
 * math the flagship locomotion needs.
 */
public class GaitPhaseTracker(
    /** Metres per full gait cycle (two steps) at reference speed. */
    public var strideLength: Float = 1.6f,
) {
    public var phase: Float = 0f
        private set

    public var totalDistance: Float = 0f
        private set

    public var stepCount: Long = 0L
        private set

    init {
        require(strideLength > 0f) { "strideLength must be positive" }
    }

    /** Foot strikes happen at phase 0 (left) and 0.5 (right) by convention. */
    public fun advanceByDistance(distance: Float): List<GaitEvent> {
        require(distance.isFinite() && distance >= 0f) { "distance must be >= 0" }
        val events = mutableListOf<GaitEvent>()
        var remaining = distance / strideLength
        totalDistance += distance
        while (remaining > 0f) {
            val nextStrike = nextStrikePhase(phase)
            val toStrike = phaseDistance(phase, nextStrike)
            if (remaining < toStrike) {
                phase = wrapPhase(phase + remaining)
                remaining = 0f
            } else {
                phase = nextStrike
                remaining -= toStrike
                stepCount++
                events.add(
                    GaitEvent(
                        foot = if (nextStrike == 0f) Foot.LEFT else Foot.RIGHT,
                        stepIndex = stepCount,
                        totalDistance = totalDistance - remaining * strideLength,
                    ),
                )
                // Nudge past the strike so the loop makes progress.
                phase = wrapPhase(phase + 1e-6f)
            }
        }
        return events
    }

    /** Advances by time at a ground speed (metres/second). */
    public fun advanceByTime(
        dt: Float,
        groundSpeed: Float,
    ): List<GaitEvent> {
        require(dt >= 0f && groundSpeed >= 0f) { "dt/speed must be >= 0" }
        return advanceByDistance(dt * groundSpeed)
    }

    /** Sample time inside a clip of [clipDuration] matching current phase. */
    public fun sampleTime(clipDuration: Float): Float {
        require(clipDuration > 0f) { "clipDuration must be positive" }
        return phase * clipDuration
    }

    /**
     * Phase-matched blend: given two clips and a blend weight, returns the
     * sample time for each so both are at the same gait phase. The blended
     * stride length interpolates too, keeping foot speed consistent.
     */
    public fun blendSampleTimes(
        durationA: Float,
        durationB: Float,
    ): Pair<Float, Float> = sampleTime(durationA) to sampleTime(durationB)

    public fun blendedStrideLength(
        strideA: Float,
        strideB: Float,
        weightB: Float,
    ): Float {
        require(strideA > 0f && strideB > 0f) { "stride lengths must be positive" }
        val w = weightB.coerceIn(0f, 1f)
        return strideA + (strideB - strideA) * w
    }

    /** Which foot is in stance at the current phase (left for [0, 0.5)). */
    public fun stanceFoot(): Foot = if (phase < 0.5f) Foot.LEFT else Foot.RIGHT

    /** Swing progress of the non-stance foot in [0,1). */
    public fun swingProgress(): Float = (phase * 2f) % 1f

    /** Vertical bob offset: two humps per cycle, peak at mid-stance. */
    public fun bobOffset(amplitude: Float = 0.03f): Float {
        val angle = phase * 4f * PI
        return -abs(sin(angle)) * amplitude + amplitude * 0.5f
    }

    /** Lateral sway offset: one full sine per cycle. */
    public fun swayOffset(amplitude: Float = 0.02f): Float = sin(phase * TAU) * amplitude

    public fun reset(phase: Float = 0f) {
        this.phase = wrapPhase(phase)
        totalDistance = 0f
        stepCount = 0L
    }

    private fun nextStrikePhase(current: Float): Float =
        when {
            current < 0.5f - 1e-6f -> 0.5f
            current >= 0.5f && current < 1f - 1e-6f -> 0f
            else -> 0.5f
        }

    private fun phaseDistance(
        from: Float,
        to: Float,
    ): Float {
        var distance = to - from
        if (distance <= 0f) distance += 1f
        return distance
    }

    private fun wrapPhase(value: Float): Float {
        var result = value % 1f
        if (result < 0f) result += 1f
        return result
    }

    private companion object {
        const val PI: Float = 3.141592653589793f
        const val TAU: Float = 6.283185307179586f
    }
}

public enum class Foot {
    LEFT,
    RIGHT,
}

/** A foot-strike moment emitted by [GaitPhaseTracker]. */
public data class GaitEvent(
    public val foot: Foot,
    public val stepIndex: Long,
    public val totalDistance: Float,
)

/**
 * Root-motion trajectory prediction for motion matching queries: where the
 * character will be at future horizons if input direction/speed hold, with
 * turn-rate limiting. Pure math, shared by AI steering and animation.
 */
public object TrajectoryPredictionWarp {
    public fun predict(
        position: Vec3,
        yaw: Float,
        desiredDirection: Vec3,
        speed: Float,
        maxTurnRateRadiansPerSecond: Float,
        horizonsSeconds: List<Float>,
    ): List<Pair<Vec3, Float>> {
        require(speed >= 0f && maxTurnRateRadiansPerSecond >= 0f) { "invalid speed/turn rate" }
        val horizontal = Vec3(desiredDirection.x, 0f, desiredDirection.z)
        val desiredYaw =
            if (horizontal.lengthSquared() > 1e-9f) {
                atan2(-horizontal.x, -horizontal.z)
            } else {
                yaw
            }
        val results = mutableListOf<Pair<Vec3, Float>>()
        var currentPosition = position
        var currentYaw = yaw
        var previousHorizon = 0f
        for (horizon in horizonsSeconds.sorted()) {
            val dt = max(0f, horizon - previousHorizon)
            previousHorizon = horizon
            // Integrate in small substeps so turning arcs are accurate.
            val substeps = max(1, (dt / 0.05f).toInt() + 1)
            val subDt = dt / substeps
            repeat(substeps) {
                val yawError = MotionWarping.wrapAngle(desiredYaw - currentYaw)
                val maxTurn = maxTurnRateRadiansPerSecond * subDt
                currentYaw =
                    MotionWarping.wrapAngle(
                        currentYaw + yawError.coerceIn(-maxTurn, maxTurn),
                    )
                val forward = MotionWarping.yawForward(currentYaw)
                currentPosition += forward * (speed * subDt)
            }
            results.add(currentPosition to currentYaw)
        }
        return results
    }

    /** Distance between two trajectories (motion-matching feature cost). */
    public fun trajectoryDistance(
        a: List<Pair<Vec3, Float>>,
        b: List<Pair<Vec3, Float>>,
        yawWeight: Float = 0.5f,
    ): Float {
        require(a.size == b.size) { "trajectory size mismatch" }
        var total = 0f
        for (i in a.indices) {
            total += a[i].first.distanceTo(b[i].first)
            total += abs(MotionWarping.wrapAngle(a[i].second - b[i].second)) * yawWeight
        }
        return total
    }

    /** Speed that covers [distance] in [time] with ease-in-out profile peak. */
    public fun peakSpeedForEaseInOut(
        distance: Float,
        time: Float,
    ): Float {
        require(time > 0f) { "time must be positive" }
        // Smoothstep derivative peaks at 1.5x mean speed.
        return abs(distance) / time * 1.5f
    }

    /** Minimum time to cover [distance] capped at [maxSpeed] with smoothstep. */
    public fun minTimeForDistance(
        distance: Float,
        maxSpeed: Float,
    ): Float {
        require(maxSpeed > 0f) { "maxSpeed must be positive" }
        return abs(distance) * 1.5f / maxSpeed
    }

    /** Hermite root path between two transforms (position + yaw). */
    public fun hermiteRootPath(
        startPosition: Vec3,
        startYaw: Float,
        endPosition: Vec3,
        endYaw: Float,
        samples: Int,
    ): List<Pair<Vec3, Float>> {
        require(samples >= 2) { "samples must be >= 2" }
        val displacement = endPosition - startPosition
        val startTangent = MotionWarping.yawForward(startYaw) * displacement.length()
        val endTangent = MotionWarping.yawForward(endYaw) * displacement.length()
        return (0 until samples).map { index ->
            val t = index.toFloat() / (samples - 1)
            val t2 = t * t
            val t3 = t2 * t
            val h00 = 2f * t3 - 3f * t2 + 1f
            val h10 = t3 - 2f * t2 + t
            val h01 = -2f * t3 + 3f * t2
            val h11 = t3 - t2
            val position =
                startPosition * h00 + startTangent * h10 + endPosition * h01 + endTangent * h11
            position to MotionWarping.lerpYaw(startYaw, endYaw, MotionWarping.curveWeight(WarpCurve.SMOOTH, t))
        }
    }

    /** Arc length of a polyline (stride/trajectory measurements). */
    public fun polylineLength(points: List<Vec3>): Float {
        var total = 0f
        for (i in 0 until points.size - 1) {
            total += points[i].distanceTo(points[i + 1])
        }
        return total
    }

    /** Resamples a polyline to [count] evenly spaced points by arc length. */
    public fun resamplePolyline(
        points: List<Vec3>,
        count: Int,
    ): List<Vec3> {
        require(points.size >= 2 && count >= 2) { "need at least 2 points and 2 samples" }
        val total = polylineLength(points)
        if (total <= 1e-9f) return List(count) { points.first() }
        val result = mutableListOf<Vec3>()
        var segmentIndex = 0
        var segmentStartDistance = 0f
        for (sample in 0 until count) {
            val targetDistance = total * sample / (count - 1)
            while (segmentIndex < points.size - 2 &&
                segmentStartDistance + points[segmentIndex].distanceTo(points[segmentIndex + 1]) < targetDistance
            ) {
                segmentStartDistance += points[segmentIndex].distanceTo(points[segmentIndex + 1])
                segmentIndex++
            }
            val segmentLength = points[segmentIndex].distanceTo(points[segmentIndex + 1])
            val t =
                if (segmentLength > 0f) {
                    ((targetDistance - segmentStartDistance) / segmentLength).coerceIn(0f, 1f)
                } else {
                    0f
                }
            result.add(points[segmentIndex].lerp(points[segmentIndex + 1], t))
        }
        return result
    }

    /** Curvature estimate at a polyline point (turn sharpness for AI). */
    public fun curvatureAt(
        previous: Vec3,
        current: Vec3,
        next: Vec3,
    ): Float {
        val a = current - previous
        val b = next - current
        val lengthA = a.length()
        val lengthB = b.length()
        if (lengthA < 1e-9f || lengthB < 1e-9f) return 0f
        val cosAngle = (a.dot(b) / (lengthA * lengthB)).coerceIn(-1f, 1f)
        val angle = kotlin.math.acos(cosAngle)
        return angle / min(lengthA, lengthB)
    }

    /** Signed turn angle in XZ from direction a to b, radians. */
    public fun signedTurnAngle(
        a: Vec3,
        b: Vec3,
    ): Float {
        val crossY = a.z * b.x - a.x * b.z
        val dot = a.x * b.x + a.z * b.z
        return atan2(crossY, dot)
    }

    /** Exponential smoothing factor for frame-rate independent damping. */
    public fun dampingFactor(
        halfLifeSeconds: Float,
        dt: Float,
    ): Float {
        require(halfLifeSeconds > 0f && dt >= 0f) { "invalid half-life/dt" }
        return 1f - exp2(-dt / halfLifeSeconds)
    }

    private fun exp2(value: Float): Float = kotlin.math.exp(value * LN2)

    private const val LN2: Float = 0.6931472f
}

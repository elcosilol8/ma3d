package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min

/**
 * Root-motion playback: turns authored root translation/rotation into
 * character movement without foot sliding.
 *
 * [RootMotion] extraction existed as sampling helpers; this is the player
 * the character controller actually drives each frame:
 * - per-frame root delta across loop wraps (the wrap jump is removed by
 *   measuring against the clip's total cycle displacement),
 * - yaw-only or full-rotation application, ground-plane projection,
 * - distance warping: scale playback so the character covers a gameplay
 *   distance (reach the ledge, stop at the door) in the authored time,
 * - phase synchronisation between locomotion clips (walk/run share foot
 *   phase so blends do not double-step), with sync markers,
 * - animation events fired exactly once per crossing, loops included.
 */

public enum class RootMotionMode {
    /** Root delta moves the character; pose root is stripped. */
    APPLY,

    /** Character stays put; root motion only reported (cutscene/editor). */
    REPORT_ONLY,

    /** Root delta projected on the ground plane, yaw only. */
    GROUND_PLANE,
}

public data class RootMotionDelta(
    /** World-space translation to apply this frame. */
    public val translation: Vec3,
    /** Yaw change in radians this frame. */
    public val yawDelta: Float,
    /** Full rotation delta (for flying/swimming characters). */
    public val rotationDelta: Quat,
    /** Instantaneous root speed in m/s (for blend parameters). */
    public val speed: Float,
    public val events: List<AnimEvent>,
    /** Normalised clip phase after this frame, [0, 1). */
    public val phase: Float,
    public val looped: Boolean,
)

/** Named phase marker in a locomotion cycle (left foot down, right foot…). */
public data class SyncMarker(
    public val name: String,
    public val phase: Float,
) {
    init {
        require(name.isNotBlank()) { "marker name must not be blank" }
        require(phase in 0f..1f) { "marker phase must be in [0, 1]" }
    }
}

public class RootMotionPlayer(
    public var clip: AnimationClip,
    public val rootBoneIndex: Int = 0,
    public val mode: RootMotionMode = RootMotionMode.APPLY,
    public val eventTrack: AnimEventTrack? = null,
    public val syncMarkers: List<SyncMarker> = emptyList(),
) {
    public var time: Float = 0f
        private set

    public var playbackRate: Float = 1f
        set(value) {
            require(value.isFinite() && value >= 0f) { "playbackRate must be >= 0" }
            field = value
        }

    private var cycleDisplacement: Vec3 = computeCycleDisplacement()
    private var cycleYaw: Float = computeCycleYaw()

    init {
        require(rootBoneIndex >= 0) { "rootBoneIndex must be >= 0" }
    }

    public val phase: Float
        get() {
            val raw = time / clip.durationSeconds
            return raw - kotlin.math.floor(raw)
        }

    public fun setClip(
        newClip: AnimationClip,
        keepPhase: Boolean = true,
    ) {
        val oldPhase = phase
        clip = newClip
        cycleDisplacement = computeCycleDisplacement()
        cycleYaw = computeCycleYaw()
        time = if (keepPhase) oldPhase * newClip.durationSeconds else 0f
    }

    public fun seek(newTime: Float) {
        require(newTime.isFinite() && newTime >= 0f) { "time must be >= 0" }
        time = newTime
    }

    /** Total root translation over one full cycle (authored stride). */
    public fun cycleDisplacement(): Vec3 = cycleDisplacement

    /** Average authored speed over the cycle, m/s. */
    public fun averageSpeed(): Float = cycleDisplacement.length() / clip.durationSeconds

    private fun rootAt(sampleTime: Float): Transform = clip.sample(sampleTime).localTransforms[rootBoneIndex]

    /**
     * Root transform at the end of the cycle. Looping clips wrap when
     * sampled at exactly the duration, so sample an epsilon before the
     * seam: that is the authored end-of-cycle pose.
     */
    private fun rootAtCycleEnd(): Transform =
        if (clip.loop) {
            rootAt(clip.durationSeconds * (1f - 1e-5f))
        } else {
            rootAt(clip.durationSeconds)
        }

    private fun computeCycleDisplacement(): Vec3 {
        val start = rootAt(0f).position
        val end = rootAtCycleEnd().position
        return end - start
    }

    private fun computeCycleYaw(): Float = yawOf(rootAtCycleEnd().rotation) - yawOf(rootAt(0f).rotation)

    /**
     * Advances playback and returns the root delta for this frame in
     * character-local space (rotate by character yaw before applying, or
     * use [advanceWorld]).
     */
    public fun advance(dt: Float): RootMotionDelta {
        require(dt >= 0f && dt.isFinite()) { "dt must be >= 0" }
        val scaledDt = dt * playbackRate
        val previousTime = time
        time += scaledDt
        val duration = clip.durationSeconds
        val previousCycles = kotlin.math.floor(previousTime / duration).toInt()
        val currentCycles = kotlin.math.floor(time / duration).toInt()
        val loopsCrossed = if (clip.loop) currentCycles - previousCycles else 0

        val previousRoot = rootAt(previousTime)
        val currentRoot = rootAt(time)
        var translation = currentRoot.position - previousRoot.position
        var yawDelta = wrapAngle(yawOf(currentRoot.rotation) - yawOf(previousRoot.rotation))
        if (clip.loop && loopsCrossed > 0) {
            // Sampling wrapped to the cycle start; add back the authored
            // per-cycle travel so movement is continuous across the seam.
            translation += cycleDisplacement * loopsCrossed.toFloat()
            yawDelta += cycleYaw * loopsCrossed
        }
        val rotationDelta =
            (currentRoot.rotation * previousRoot.rotation.conjugate()).normalized()
        val events =
            eventTrack?.crossedEvents(previousTime, time) ?: emptyList()
        val appliedTranslation =
            when (mode) {
                RootMotionMode.APPLY -> translation
                RootMotionMode.REPORT_ONLY -> Vec3.ZERO
                RootMotionMode.GROUND_PLANE -> Vec3(translation.x, 0f, translation.z)
            }
        return RootMotionDelta(
            translation = appliedTranslation,
            yawDelta = if (mode == RootMotionMode.REPORT_ONLY) 0f else yawDelta,
            rotationDelta = rotationDelta,
            speed = if (dt > 0f) translation.length() / dt else 0f,
            events = events,
            phase = phase,
            looped = loopsCrossed > 0,
        )
    }

    /**
     * Advances and applies the delta to a character transform: translation
     * rotated into world space by the character's current yaw, yaw
     * integrated into its rotation.
     */
    public fun advanceWorld(
        dt: Float,
        character: Transform,
    ): Pair<Transform, RootMotionDelta> {
        val delta = advance(dt)
        val worldTranslation = character.rotation.rotate(delta.translation)
        val newRotation =
            (Quat.axisAngle(Vec3.UP, delta.yawDelta) * character.rotation).normalized()
        return Transform(
            position = character.position + worldTranslation,
            rotation = newRotation,
            scale = character.scale,
        ) to delta
    }

    /**
     * Distance warping: playback rate that makes the remaining cycle cover
     * [targetDistance] metres instead of the authored stride. Clamped so
     * warping never looks like fast-forward/slow-motion beyond [maxWarp].
     */
    public fun warpRateForDistance(
        targetDistance: Float,
        maxWarp: Float = 1.6f,
    ): Float {
        require(targetDistance >= 0f && maxWarp >= 1f) { "warp parameters invalid" }
        val authored = cycleDisplacement.length()
        if (authored < 1e-6f) return 1f
        return (targetDistance / authored).coerceIn(1f / maxWarp, maxWarp)
    }

    /** Applies [warpRateForDistance] to the playback rate; returns it. */
    public fun applyDistanceWarp(
        targetDistance: Float,
        maxWarp: Float = 1.6f,
    ): Float {
        playbackRate = warpRateForDistance(targetDistance, maxWarp)
        return playbackRate
    }

    /** Nearest sync marker at or after the current phase (wrapping). */
    public fun nextSyncMarker(): SyncMarker? {
        if (syncMarkers.isEmpty()) return null
        val currentPhase = phase
        return syncMarkers
            .map { marker ->
                val distance =
                    if (marker.phase >= currentPhase) {
                        marker.phase - currentPhase
                    } else {
                        marker.phase + 1f - currentPhase
                    }
                marker to distance
            }.minByOrNull { it.second }
            ?.first
    }

    /**
     * Phase in [target] matching this player's marker phase: when blending
     * walk->run, both clips share marker names (footfalls), so the target
     * starts at the same point in the stride.
     */
    public fun synchronisedPhaseIn(target: RootMotionPlayer): Float {
        if (syncMarkers.isEmpty() || target.syncMarkers.isEmpty()) return phase
        val currentPhase = phase
        val sorted = syncMarkers.sortedBy { it.phase }
        var previous = sorted.last()
        var next = sorted.first()
        for (marker in sorted) {
            if (marker.phase <= currentPhase) previous = marker
            if (marker.phase > currentPhase) {
                next = marker
                break
            }
        }
        val span =
            if (next.phase > previous.phase) {
                next.phase - previous.phase
            } else {
                next.phase + 1f - previous.phase
            }
        val travelled =
            if (currentPhase >= previous.phase) {
                currentPhase - previous.phase
            } else {
                currentPhase + 1f - previous.phase
            }
        val fraction = if (span > 0f) travelled / span else 0f
        val targetPrevious =
            target.syncMarkers.firstOrNull { it.name == previous.name } ?: return phase
        val targetNext =
            target.syncMarkers.firstOrNull { it.name == next.name } ?: return phase
        val targetSpan =
            if (targetNext.phase > targetPrevious.phase) {
                targetNext.phase - targetPrevious.phase
            } else {
                targetNext.phase + 1f - targetPrevious.phase
            }
        val result = targetPrevious.phase + targetSpan * fraction
        return result - kotlin.math.floor(result)
    }

    /** Pose at the current time with root translation stripped for rendering. */
    public fun currentPose(stripRootTranslation: Boolean = true): Pose {
        val pose = clip.sample(time)
        if (!stripRootTranslation || mode == RootMotionMode.REPORT_ONLY) return pose
        return RootMotion.stripTranslation(pose, rootBoneIndex)
    }

    public companion object {
        /** Yaw (rotation about +Y) of a quaternion, radians in [-pi, pi]. */
        public fun yawOf(rotation: Quat): Float {
            val forward = rotation.rotate(Vec3.FORWARD)
            return atan2(-forward.x, -forward.z)
        }

        public fun wrapAngle(angle: Float): Float {
            var wrapped = angle
            val pi = kotlin.math.PI.toFloat()
            while (wrapped > pi) wrapped -= 2f * pi
            while (wrapped < -pi) wrapped += 2f * pi
            return wrapped
        }

        /** Shortest-arc yaw interpolation with a max turn rate (rad/s). */
        public fun turnToward(
            currentYaw: Float,
            targetYaw: Float,
            maxRateRadiansPerSecond: Float,
            dt: Float,
        ): Float {
            val delta = wrapAngle(targetYaw - currentYaw)
            val maxStep = max(0f, maxRateRadiansPerSecond) * dt
            return wrapAngle(currentYaw + delta.coerceIn(-maxStep, maxStep))
        }

        /**
         * Blends two root deltas (locomotion blend): translation lerps,
         * yaw lerps on the shortest arc. Weights need not sum to 1.
         */
        public fun blendDeltas(
            a: RootMotionDelta,
            b: RootMotionDelta,
            weightB: Float,
        ): RootMotionDelta {
            val w = weightB.coerceIn(0f, 1f)
            return RootMotionDelta(
                translation = a.translation.lerp(b.translation, w),
                yawDelta = a.yawDelta + wrapAngle(b.yawDelta - a.yawDelta) * w,
                rotationDelta = a.rotationDelta.slerp(b.rotationDelta, w),
                speed = a.speed + (b.speed - a.speed) * w,
                events = if (w < 0.5f) a.events else b.events,
                phase = a.phase,
                looped = a.looped || b.looped,
            )
        }

        /** Stride-length speed matching: rate so authored speed = [targetSpeed]. */
        public fun rateForSpeed(
            authoredSpeed: Float,
            targetSpeed: Float,
            minRate: Float = 0.6f,
            maxRate: Float = 1.5f,
        ): Float {
            if (authoredSpeed < 1e-6f) return 1f
            return (targetSpeed / authoredSpeed).coerceIn(minRate, maxRate)
        }

        public fun clampPhase(phase: Float): Float {
            val wrapped = phase - kotlin.math.floor(phase)
            return min(wrapped, 0.999999f)
        }

        public fun phaseDistance(
            from: Float,
            to: Float,
        ): Float {
            var distance = abs(to - from) % 1f
            if (distance > 0.5f) distance = 1f - distance
            return distance
        }
    }
}

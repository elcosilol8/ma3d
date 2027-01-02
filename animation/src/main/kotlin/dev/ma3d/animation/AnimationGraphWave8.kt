package dev.ma3d.animation

import dev.ma3d.math.DetHash64
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedTrig
import dev.ma3d.math.FixedVec3
import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.acos

// Wave 8 depth: animation graph runtime pieces that were missing between
// clips and skinning — pose algebra with masks, layered blending, state
// machine crossfades with event windows, two-bone IK, foot placement and
// root-motion extraction. Gameplay-facing timing (events, root motion,
// state) is Fixed32 so replays agree; pose math is float for rendering.

/** One bone's local transform in a pose. */
public data class BoneTransform(
    public val translation: Vec3 = Vec3.ZERO,
    public val rotation: Quat = Quat.IDENTITY,
    public val scale: Vec3 = Vec3.ONE,
) {
    public fun lerp(
        other: BoneTransform,
        t: Float,
    ): BoneTransform =
        BoneTransform(
            translation.lerp(other.translation, t),
            rotation.slerp(other.rotation, t),
            scale.lerp(other.scale, t),
        )

    /** Additive layering: delta applied on top of a base pose. */
    public fun addDelta(
        delta: BoneTransform,
        weight: Float,
    ): BoneTransform {
        val scaledDelta =
            BoneTransform(
                delta.translation * weight,
                Quat.IDENTITY.slerp(delta.rotation, weight),
                Vec3.ONE.lerp(delta.scale, weight),
            )
        return BoneTransform(
            translation + scaledDelta.translation,
            (scaledDelta.rotation * rotation).normalized(),
            Vec3(
                scale.x * scaledDelta.scale.x,
                scale.y * scaledDelta.scale.y,
                scale.z * scaledDelta.scale.z,
            ),
        )
    }

    public companion object {
        public val IDENTITY: BoneTransform = BoneTransform()
    }
}

/** A full skeleton pose: one [BoneTransform] per bone, index-stable. */
public class DetPose(
    public val boneCount: Int,
) {
    private val bones = Array(boneCount) { BoneTransform.IDENTITY }

    init {
        require(boneCount > 0) { "pose needs bones" }
    }

    public operator fun get(bone: Int): BoneTransform {
        require(bone in 0 until boneCount) { "bone out of range" }
        return bones[bone]
    }

    public operator fun set(
        bone: Int,
        transform: BoneTransform,
    ) {
        require(bone in 0 until boneCount) { "bone out of range" }
        bones[bone] = transform
    }

    public fun copyFrom(other: DetPose) {
        require(other.boneCount == boneCount) { "pose bone count mismatch" }
        for (index in bones.indices) bones[index] = other.bones[index]
    }

    public fun resetToIdentity() {
        bones.fill(BoneTransform.IDENTITY)
    }

    /** In-place blend toward [other]; [mask] weights bones individually. */
    public fun blendTowards(
        other: DetPose,
        weight: Float,
        mask: BoneMask? = null,
    ) {
        require(other.boneCount == boneCount) { "pose bone count mismatch" }
        val clamped = weight.coerceIn(0f, 1f)
        for (index in bones.indices) {
            val boneWeight = clamped * (mask?.weightOf(index) ?: 1f)
            if (boneWeight > 0f) {
                bones[index] = bones[index].lerp(other.bones[index], boneWeight)
            }
        }
    }

    public fun addLayer(
        layer: DetPose,
        weight: Float,
        mask: BoneMask? = null,
    ) {
        require(layer.boneCount == boneCount) { "pose bone count mismatch" }
        for (index in bones.indices) {
            val boneWeight = weight.coerceIn(0f, 1f) * (mask?.weightOf(index) ?: 1f)
            if (boneWeight > 0f) {
                bones[index] = bones[index].addDelta(layer.bones[index], boneWeight)
            }
        }
    }

    /** Weighted N-way blend (locomotion blend space output). */
    public fun blendMany(
        poses: List<DetPose>,
        weights: List<Float>,
    ) {
        require(poses.size == weights.size && poses.isNotEmpty()) { "blendMany shape mismatch" }
        val total = weights.sum()
        require(total > 0f) { "blendMany weights sum to zero" }
        for (index in bones.indices) {
            var translation = Vec3.ZERO
            var scale = Vec3.ZERO
            var rotation = poses.first().bones[index].rotation
            var accumulated = 0f
            for ((pose, weight) in poses.zip(weights)) {
                val normalized = weight / total
                translation += pose.bones[index].translation * normalized
                scale += pose.bones[index].scale * normalized
                if (accumulated > 0f) {
                    val t = normalized / (accumulated + normalized)
                    rotation = rotation.slerp(pose.bones[index].rotation, t)
                }
                accumulated += normalized
            }
            bones[index] = BoneTransform(translation, rotation.normalized(), scale)
        }
    }

    public fun hashApprox(): Long {
        val hash = DetHash64()
        for ((index, bone) in bones.withIndex()) {
            hash.mixInt(index, (bone.translation.x * 1000f).toInt())
            hash.mixInt(index + 1000, (bone.translation.y * 1000f).toInt())
            hash.mixInt(index + 2000, (bone.translation.z * 1000f).toInt())
        }
        return hash.value
    }
}

/** Per-bone layer weights with subtree propagation from a root bone. */
public class BoneMask(
    public val boneCount: Int,
) {
    private val weights = FloatArray(boneCount)

    public fun setWeight(
        bone: Int,
        weight: Float,
    ) {
        require(bone in 0 until boneCount) { "bone out of range" }
        weights[bone] = weight.coerceIn(0f, 1f)
    }

    public fun weightOf(bone: Int): Float = if (bone in 0 until boneCount) weights[bone] else 0f

    /** Sets [root] and every descendant (via [parents]) to [weight]. */
    public fun setSubtree(
        root: Int,
        parents: IntArray,
        weight: Float,
    ) {
        require(parents.size == boneCount) { "parents size mismatch" }
        for (bone in 0 until boneCount) {
            var current = bone
            var guard = 0
            while (current >= 0 && guard <= boneCount) {
                if (current == root) {
                    weights[bone] = weight.coerceIn(0f, 1f)
                    break
                }
                current = parents[current]
                guard++
            }
        }
    }

    public fun invert(): BoneMask {
        val result = BoneMask(boneCount)
        for (index in weights.indices) result.weights[index] = 1f - weights[index]
        return result
    }

    public fun scaled(factor: Float): BoneMask {
        val result = BoneMask(boneCount)
        for (index in weights.indices) {
            result.weights[index] = (weights[index] * factor).coerceIn(0f, 1f)
        }
        return result
    }

    public companion object {
        public fun all(boneCount: Int): BoneMask =
            BoneMask(boneCount).also { mask ->
                for (index in 0 until boneCount) mask.setWeight(index, 1f)
            }

        public fun none(boneCount: Int): BoneMask = BoneMask(boneCount)
    }
}

/** Skeleton hierarchy + forward kinematics into model space. */
public class SkeletonHierarchy(
    public val parents: IntArray,
    public val restPose: DetPose,
) {
    public val boneCount: Int get() = parents.size

    init {
        require(restPose.boneCount == parents.size) { "rest pose size mismatch" }
        for ((index, parent) in parents.withIndex()) {
            require(parent < index) { "parents must precede children (bone $index)" }
        }
    }

    /** Model-space transforms for [pose]; parents resolved before children. */
    public fun forwardKinematics(pose: DetPose): List<BoneTransform> {
        val model = ArrayList<BoneTransform>(boneCount)
        for (index in 0 until boneCount) {
            val local = pose[index]
            val parent = parents[index]
            if (parent < 0) {
                model.add(local)
            } else {
                val parentModel = model[parent]
                model.add(
                    BoneTransform(
                        parentModel.translation +
                            parentModel.rotation.rotate(
                                Vec3(
                                    local.translation.x * parentModel.scale.x,
                                    local.translation.y * parentModel.scale.y,
                                    local.translation.z * parentModel.scale.z,
                                ),
                            ),
                        (parentModel.rotation * local.rotation).normalized(),
                        Vec3(
                            parentModel.scale.x * local.scale.x,
                            parentModel.scale.y * local.scale.y,
                            parentModel.scale.z * local.scale.z,
                        ),
                    ),
                )
            }
        }
        return model
    }

    public fun depthOf(bone: Int): Int {
        var depth = 0
        var current = bone
        while (parents[current] >= 0) {
            current = parents[current]
            depth++
        }
        return depth
    }

    public fun isDescendantOf(
        bone: Int,
        ancestor: Int,
    ): Boolean {
        var current = bone
        while (current >= 0) {
            if (current == ancestor) return true
            current = parents[current]
        }
        return false
    }

    public fun childrenOf(bone: Int): List<Int> = parents.indices.filter { parents[it] == bone }
}

/** Animation event fired when playback crosses [time] (normalized 0..1). */
public data class DetAnimEvent(
    public val name: String,
    public val normalizedTime: Fixed32,
    public val payload: Int = 0,
)

/**
 * Clip playback clock with deterministic event dispatch: events fire when
 * the playhead crosses them, including across loop wraps, exactly once per
 * crossing. Time is Fixed32 seconds so gameplay events (footsteps, hit
 * windows) agree in replays.
 */
public class ClipPlayer(
    public val duration: Fixed32,
    public val looping: Boolean = true,
    events: List<DetAnimEvent> = emptyList(),
) {
    public val events: List<DetAnimEvent> = events.sortedBy { it.normalizedTime.raw }

    public var time: Fixed32 = Fixed32.ZERO
        private set
    public var speed: Fixed32 = Fixed32.ONE
    public var playing: Boolean = true
    public var loopsCompleted: Long = 0L
        private set

    init {
        require(duration.raw > 0) { "clip duration must be > 0" }
        for (event in events) {
            require(event.normalizedTime.raw in 0..Fixed32.ONE_RAW) {
                "event time must be normalized"
            }
        }
    }

    public val normalizedTime: Fixed32 get() = time / duration
    public val finished: Boolean get() = !looping && time >= duration

    /** Advances and returns events crossed this step, in firing order. */
    public fun advance(dt: Fixed32): List<DetAnimEvent> {
        if (!playing || finished) return emptyList()
        require(dt.raw >= 0) { "dt must be >= 0" }
        val scaled = dt * speed
        val fired = mutableListOf<DetAnimEvent>()
        var remaining = scaled
        var guard = 0
        while (remaining.raw > 0 && guard < 16) {
            guard++
            val start = time
            val end = start + remaining
            if (end < duration) {
                collectEvents(start, end, fired)
                time = end
                remaining = Fixed32.ZERO
            } else {
                collectEvents(start, duration, fired)
                remaining = end - duration
                if (looping) {
                    loopsCompleted++
                    time = Fixed32.ZERO
                    if (remaining.raw == 0) {
                        collectEvents(Fixed32.ZERO, Fixed32.ZERO, fired)
                    }
                } else {
                    time = duration
                    remaining = Fixed32.ZERO
                }
            }
        }
        return fired
    }

    private fun collectEvents(
        from: Fixed32,
        to: Fixed32,
        out: MutableList<DetAnimEvent>,
    ) {
        for (event in events) {
            val eventTime = event.normalizedTime * duration
            val crossed =
                if (from == to) {
                    eventTime == from
                } else {
                    eventTime > from &&
                        eventTime <= to ||
                        (from.raw == 0 && eventTime.raw == 0)
                }
            if (crossed) out.add(event)
        }
    }

    public fun seek(normalized: Fixed32) {
        time = duration * normalized.coerceIn(Fixed32.ZERO, Fixed32.ONE)
    }

    public fun restart() {
        time = Fixed32.ZERO
        loopsCompleted = 0L
        playing = true
    }
}

/** A state in the animation state machine. */
public class DetAnimState(
    public val name: String,
    public val player: ClipPlayer,
    public val sample: (normalizedTime: Fixed32, out: DetPose) -> Unit,
)

public data class DetAnimTransition(
    public val from: String,
    public val to: String,
    public val duration: Fixed32,
    public val condition: () -> Boolean,
    public val exitTime: Fixed32? = null,
    public val priority: Int = 0,
)

/**
 * Animation state machine with crossfades. During a transition both states
 * advance and poses blend; transitions are evaluated in priority order and
 * cannot interrupt a crossfade unless [interruptible] is set on the
 * machine. State + blend weight are Fixed32 for replay agreement.
 */
public class AnimStateMachine(
    states: List<DetAnimState>,
    initialState: String,
    public val interruptible: Boolean = false,
) {
    private val statesByName = states.associateBy { it.name }
    private val transitions = mutableListOf<DetAnimTransition>()

    public var current: DetAnimState
        private set
    public var blendingFrom: DetAnimState? = null
        private set
    public var blendWeight: Fixed32 = Fixed32.ONE
        private set
    private var blendDuration: Fixed32 = Fixed32.ONE
    private var blendElapsed: Fixed32 = Fixed32.ZERO

    public val isBlending: Boolean get() = blendingFrom != null

    init {
        require(states.isNotEmpty()) { "state machine needs states" }
        current = statesByName[initialState]
            ?: throw IllegalArgumentException("unknown initial state $initialState")
    }

    public fun addTransition(transition: DetAnimTransition) {
        require(transition.from in statesByName) { "unknown from-state ${transition.from}" }
        require(transition.to in statesByName) { "unknown to-state ${transition.to}" }
        require(transition.duration.raw >= 0) { "transition duration must be >= 0" }
        transitions.add(transition)
        transitions.sortByDescending { it.priority }
    }

    public fun forceTransition(
        to: String,
        duration: Fixed32,
    ) {
        val target = statesByName[to] ?: throw IllegalArgumentException("unknown state $to")
        if (target === current && !isBlending) return
        blendingFrom = current
        current = target
        current.player.restart()
        blendDuration = if (duration.raw == 0) Fixed32.ofDouble(0.0001) else duration
        blendElapsed = Fixed32.ZERO
        blendWeight = Fixed32.ZERO
    }

    /** Advances clocks, evaluates transitions, samples into [out]. */
    public fun update(
        dt: Fixed32,
        out: DetPose,
        scratch: DetPose,
    ): List<DetAnimEvent> {
        val events = mutableListOf<DetAnimEvent>()
        events.addAll(current.player.advance(dt))
        blendingFrom?.let { events.addAll(it.player.advance(dt)) }

        if (!isBlending || interruptible) {
            evaluateTransitions()
        }

        if (isBlending) {
            blendElapsed += dt
            blendWeight = (blendElapsed / blendDuration).coerceIn(Fixed32.ZERO, Fixed32.ONE)
            val from = blendingFrom ?: return events
            from.sample(from.player.normalizedTime, scratch)
            current.sample(current.player.normalizedTime, out)
            // out = lerp(scratch, out, blendWeight) via blendTowards inverse:
            val target = DetPose(out.boneCount)
            target.copyFrom(out)
            out.copyFrom(scratch)
            out.blendTowards(target, blendWeight.toFloat())
            if (blendWeight >= Fixed32.ONE) {
                blendingFrom = null
                blendWeight = Fixed32.ONE
            }
        } else {
            current.sample(current.player.normalizedTime, out)
        }
        return events
    }

    private fun evaluateTransitions() {
        for (transition in transitions) {
            if (transition.from != current.name) continue
            val exit = transition.exitTime
            if (exit != null && current.player.normalizedTime < exit) continue
            if (transition.condition()) {
                forceTransition(transition.to, transition.duration)
                return
            }
        }
    }

    public fun stateHash(): Long {
        val hash = DetHash64()
        hash.mixString(0, current.name)
        hash.mixFixed(1, current.player.time)
        hash.mixFixed(2, blendWeight)
        hash.mixString(3, blendingFrom?.name ?: "")
        return hash.value
    }
}

/**
 * Two-bone IK (arms, legs) in model space with a pole vector. Returns the
 * mid-joint position and end effector; reach is clamped so the chain never
 * hyperextends, and the solution is continuous as the target moves.
 */
public object TwoBoneIk {
    public data class Solution(
        public val midJoint: Vec3,
        public val endEffector: Vec3,
        public val reachedTarget: Boolean,
        public val bendAngle: Float,
    )

    public fun solve(
        root: Vec3,
        target: Vec3,
        pole: Vec3,
        upperLength: Float,
        lowerLength: Float,
    ): Solution {
        require(upperLength > 0f && lowerLength > 0f) { "bone lengths must be > 0" }
        val toTarget = target - root
        val distance = toTarget.length()
        val maxReach = upperLength + lowerLength
        val minReach = abs(upperLength - lowerLength)
        val clampedDistance = distance.coerceIn(minReach + 0.0001f, maxReach - 0.0001f)
        val direction =
            if (distance > 0.0001f) toTarget / distance else Vec3.UNIT_X
        val endEffector = root + direction * clampedDistance
        // Law of cosines: angle at the root between chain and upper bone.
        val cosRoot =
            (
                (
                    upperLength * upperLength + clampedDistance * clampedDistance -
                        lowerLength * lowerLength
                ) /
                    (2f * upperLength * clampedDistance)
            ).coerceIn(-1f, 1f)
        val rootAngle = acos(cosRoot)
        val poleDirection = pole - root
        val bendAxisRaw = direction.cross(poleDirection)
        val bendAxis =
            if (bendAxisRaw.lengthSquared() > 0.000001f) {
                bendAxisRaw.normalized()
            } else {
                arbitraryPerpendicular(direction)
            }
        val upperDirection = rotateAroundAxis(direction, bendAxis, rootAngle)
        val midJoint = root + upperDirection * upperLength
        val cosBend =
            (
                (
                    upperLength * upperLength + lowerLength * lowerLength -
                        clampedDistance * clampedDistance
                ) /
                    (2f * upperLength * lowerLength)
            ).coerceIn(-1f, 1f)
        return Solution(
            midJoint = midJoint,
            endEffector = endEffector,
            reachedTarget = distance <= maxReach,
            bendAngle = acos(cosBend),
        )
    }

    public fun rotateAroundAxis(
        vector: Vec3,
        axis: Vec3,
        angle: Float,
    ): Vec3 {
        val normalizedAxis = axis.normalized()
        val cos = kotlin.math.cos(angle)
        val sin = kotlin.math.sin(angle)
        return vector * cos +
            normalizedAxis.cross(vector) * sin +
            normalizedAxis * (normalizedAxis.dot(vector) * (1f - cos))
    }

    public fun arbitraryPerpendicular(direction: Vec3): Vec3 {
        val candidate =
            if (abs(direction.y) < 0.9f) Vec3.UNIT_Y else Vec3.UNIT_X
        return direction.cross(candidate).normalized()
    }
}

/**
 * Foot placement: raycast results (injected) tilt the foot to the ground
 * normal and offset the pelvis so neither leg hyperextends. The pelvis
 * offset is the deterministic part gameplay cares about (capsule height).
 */
public class DetFootPlacement(
    public val maxPelvisOffset: Float = 0.4f,
    public val footHeight: Float = 0.08f,
) {
    public data class FootTarget(
        public val position: Vec3,
        public val normal: Vec3,
        public val grounded: Boolean,
    )

    public data class Result(
        public val leftFoot: FootTarget,
        public val rightFoot: FootTarget,
        public val pelvisOffsetY: Float,
    )

    public fun solve(
        leftAnimated: Vec3,
        rightAnimated: Vec3,
        groundHeightAt: (Vec3) -> Pair<Float, Vec3>?,
        weight: Float = 1f,
    ): Result {
        val clampedWeight = weight.coerceIn(0f, 1f)
        val left = placeFoot(leftAnimated, groundHeightAt, clampedWeight)
        val right = placeFoot(rightAnimated, groundHeightAt, clampedWeight)
        val lowestGround = minOf(left.position.y, right.position.y)
        val animatedLowest = minOf(leftAnimated.y, rightAnimated.y)
        val offset =
            ((lowestGround - animatedLowest) * clampedWeight)
                .coerceIn(-maxPelvisOffset, maxPelvisOffset)
        return Result(left, right, offset)
    }

    private fun placeFoot(
        animated: Vec3,
        groundHeightAt: (Vec3) -> Pair<Float, Vec3>?,
        weight: Float,
    ): FootTarget {
        val ground =
            groundHeightAt(animated)
                ?: return FootTarget(animated, Vec3.UP, grounded = false)
        val (height, normal) = ground
        val targetY = height + footHeight
        val placedY = animated.y + (targetY - animated.y) * weight
        return FootTarget(
            Vec3(animated.x, placedY, animated.z),
            normal.normalized(),
            grounded = true,
        )
    }
}

/**
 * Root-motion extraction: converts an authored root track into per-tick
 * deterministic deltas the character controller consumes, so animation
 * drives movement identically in replay and on the server.
 */
public class RootMotionTrack(
    private val samples: List<FixedVec3>,
    public val duration: Fixed32,
    public val looping: Boolean = true,
) {
    init {
        require(samples.size >= 2) { "root motion needs at least 2 samples" }
        require(duration.raw > 0) { "duration must be > 0" }
    }

    public val totalDisplacement: FixedVec3 get() = samples.last() - samples.first()

    public fun sampleAt(normalizedTime: Fixed32): FixedVec3 {
        val clamped = normalizedTime.coerceIn(Fixed32.ZERO, Fixed32.ONE)
        val scaled = clamped * Fixed32.ofInt(samples.lastIndex)
        val index = scaled.floorToInt().coerceIn(0, samples.lastIndex - 1)
        val fraction = scaled - Fixed32.ofInt(index)
        return samples[index].lerp(samples[index + 1], fraction)
    }

    /** Delta between two normalized times, handling one loop wrap. */
    public fun delta(
        fromNormalized: Fixed32,
        toNormalized: Fixed32,
    ): FixedVec3 =
        if (looping && toNormalized < fromNormalized) {
            (samples.last() - sampleAt(fromNormalized)) +
                (sampleAt(toNormalized) - samples.first())
        } else {
            sampleAt(toNormalized) - sampleAt(fromNormalized)
        }

    /** Average velocity over the whole clip (locomotion matching). */
    public fun averageVelocity(): FixedVec3 {
        val displacement = totalDisplacement
        return FixedVec3(
            displacement.x / duration,
            displacement.y / duration,
            displacement.z / duration,
        )
    }

    public fun averageSpeed(): Fixed32 = averageVelocity().length()

    public companion object {
        /** Builds a track from float authoring data at the boundary. */
        public fun fromVec3Samples(
            samples: List<Vec3>,
            durationSeconds: Double,
            looping: Boolean = true,
        ): RootMotionTrack =
            RootMotionTrack(
                samples.map { FixedVec3.fromVec3(it) },
                Fixed32.ofDouble(durationSeconds),
                looping,
            )
    }
}

/** Spring-damper secondary motion (hair, cloth tips, antennae) in fixed. */
public class DetSpringBone(
    public val stiffness: Fixed32,
    public val damping: Fixed32,
    restOffset: FixedVec3,
) {
    public var position: FixedVec3 = restOffset
        private set
    public var velocity: FixedVec3 = FixedVec3.ZERO
        private set
    public val restOffset: FixedVec3 = restOffset

    init {
        require(stiffness.raw > 0) { "stiffness must be > 0" }
        require(damping.raw >= 0) { "damping must be >= 0" }
    }

    /** Semi-implicit Euler at fixed dt: stable and replay-exact. */
    public fun step(
        anchor: FixedVec3,
        dt: Fixed32,
        gravity: FixedVec3 = FixedVec3.of(0.0, -9.8, 0.0),
    ): FixedVec3 {
        val target = anchor + restOffset
        val displacement = position - target
        val springForce = displacement * (-stiffness)
        val dampingForce = velocity * (-damping)
        val acceleration = springForce + dampingForce + gravity
        velocity += acceleration * dt
        position += velocity * dt
        return position
    }

    public fun reset(anchor: FixedVec3) {
        position = anchor + restOffset
        velocity = FixedVec3.ZERO
    }

    public fun energy(anchor: FixedVec3): Fixed32 {
        val displacement = position - (anchor + restOffset)
        return displacement.lengthSquared() * stiffness * Fixed32.HALF +
            velocity.lengthSquared() * Fixed32.HALF
    }
}

/** Look-at aim with angle limits (head tracking, turret, IK aim). */
public object AimSolver {
    public data class AimResult(
        public val yaw: Fixed32,
        public val pitch: Fixed32,
        public val withinLimits: Boolean,
    )

    public fun aim(
        from: FixedVec3,
        to: FixedVec3,
        maxYaw: Fixed32,
        maxPitch: Fixed32,
        baseYaw: Fixed32 = Fixed32.ZERO,
    ): AimResult {
        val delta = to - from
        val horizontal = FixedVec3(delta.x, Fixed32.ZERO, delta.z).length()
        val desiredYaw = FixedTrig.atan2(-delta.x, -delta.z)
        val desiredPitch = FixedTrig.atan2(delta.y, horizontal)
        val relativeYaw = FixedTrig.wrapAngle(desiredYaw - baseYaw)
        val clampedYaw = relativeYaw.coerceIn(-maxYaw, maxYaw)
        val clampedPitch = desiredPitch.coerceIn(-maxPitch, maxPitch)
        return AimResult(
            yaw = FixedTrig.wrapAngle(baseYaw + clampedYaw),
            pitch = clampedPitch,
            withinLimits = clampedYaw == relativeYaw && clampedPitch == desiredPitch,
        )
    }

    public fun directionFromYawPitch(
        yaw: Fixed32,
        pitch: Fixed32,
    ): FixedVec3 {
        val cosPitch = FixedTrig.cos(pitch)
        return FixedVec3(
            -FixedTrig.sin(yaw) * cosPitch,
            FixedTrig.sin(pitch),
            -FixedTrig.cos(yaw) * cosPitch,
        ).normalizedOrZero()
    }
}

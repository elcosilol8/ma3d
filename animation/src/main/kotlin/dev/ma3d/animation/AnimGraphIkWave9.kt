package dev.ma3d.animation

import dev.ma3d.math.DetAngles
import dev.ma3d.math.DetHash64
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedQuat
import dev.ma3d.math.FixedTrig
import dev.ma3d.math.FixedVec3
import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3

// Wave 9 depth: the deterministic animation graph. Float blend trees and
// IK already serve rendering; this file is the lockstep counterpart for
// animation that gameplay reads back — foot placement that decides
// ground contact, grapple IK that decides reach, hit-reaction blends
// that decide vulnerability windows. Graph structure, parameters and
// timing are Fixed32; node evaluation order is topological with id
// tie-breaking, so every peer evaluates the same graph identically.
//   * DetClipTrack     — keyframed poses sampled in fixed time;
//   * DetAnimGraph     — clip/blend/blend-space/additive/mask nodes;
//   * DetFabrikChain   — FABRIK with per-joint bend limits, fixed point;
//   * DetCcdIk         — cyclic coordinate descent with angle clamps;
//   * DetLookAtChain   — yaw/pitch distributed over spine bones;
//   * DetPhaseSync     — marker-based phase alignment between clips.

public enum class DetLoopMode { ONCE, LOOP, PING_PONG }

/**
 * Keyframed pose track sampled by fixed-point time. Keyframes are poses
 * (authoring imports bake clips into these); sampling lerps translations
 * and slerps rotations exactly like the float path, but the *time* math
 * is integer, so event frames and phase never drift between peers.
 */
public class DetClipTrack(
    public val name: String,
    public val duration: Fixed32,
    keyframes: List<Keyframe>,
    public val loopMode: DetLoopMode = DetLoopMode.LOOP,
) {
    public data class Keyframe(
        public val time: Fixed32,
        public val pose: DetPose,
    )

    public val keyframes: List<Keyframe> = keyframes.sortedBy { it.time.raw }

    init {
        require(duration.raw > 0) { "clip duration must be > 0" }
        require(this.keyframes.isNotEmpty()) { "clip needs keyframes" }
        require(this.keyframes.all { it.time.raw in 0..duration.raw }) { "keyframe time out of range" }
    }

    public val boneCount: Int get() = keyframes.first().pose.boneCount

    /** Maps absolute time into clip-local time under the loop mode. */
    public fun localTime(time: Fixed32): Fixed32 {
        if (time.raw <= 0) return Fixed32.ZERO
        return when (loopMode) {
            DetLoopMode.ONCE -> minOf(time, duration)
            DetLoopMode.LOOP -> Fixed32(time.raw % duration.raw)
            DetLoopMode.PING_PONG -> {
                val period = duration.raw * 2
                val phase = time.raw % period
                if (phase <= duration.raw) Fixed32(phase) else Fixed32(period - phase)
            }
        }
    }

    public fun normalizedTime(time: Fixed32): Fixed32 = localTime(time) / duration

    public fun sample(
        time: Fixed32,
        out: DetPose,
    ) {
        require(out.boneCount == boneCount) { "pose bone count mismatch" }
        val local = localTime(time)
        val nextIndex = keyframes.indexOfFirst { it.time >= local }
        when {
            nextIndex < 0 -> out.copyFrom(keyframes.last().pose)
            nextIndex == 0 -> out.copyFrom(keyframes.first().pose)
            else -> {
                val previous = keyframes[nextIndex - 1]
                val next = keyframes[nextIndex]
                val span = next.time - previous.time
                val t = if (span.raw == 0) Fixed32.ZERO else (local - previous.time) / span
                out.copyFrom(previous.pose)
                out.blendTowards(next.pose, t.toFloat())
            }
        }
    }

    /** Root translation at [time] from bone 0, for root-motion extraction. */
    public fun rootTranslationAt(time: Fixed32): FixedVec3 {
        val pose = DetPose(boneCount)
        sample(time, pose)
        val translation = pose[0].translation
        return FixedVec3.of(translation.x.toDouble(), translation.y.toDouble(), translation.z.toDouble())
    }
}

/** Graph parameter: named fixed value driving blend weights. */
public class DetAnimParameters {
    private val values = sortedMapOf<String, Fixed32>()

    public fun set(
        name: String,
        value: Fixed32,
    ) {
        values[name] = value
    }

    public fun get(
        name: String,
        default: Fixed32 = Fixed32.ZERO,
    ): Fixed32 = values[name] ?: default

    public fun names(): List<String> = values.keys.toList()

    public fun snapshot(): Map<String, Fixed32> = values.toMap()

    public fun restore(snapshot: Map<String, Fixed32>) {
        values.clear()
        values.putAll(snapshot)
    }

    public fun hash64(): Long {
        val hash = DetHash64()
        for ((name, value) in values) {
            hash.mixString(0, name).mixFixed(1, value)
        }
        return hash.value
    }
}

/** One node of the deterministic animation graph. */
public sealed interface DetAnimNode {
    public val id: Int
    public val inputs: List<Int>
}

/** Plays a clip track at graph time (scaled by [speed]). */
public data class DetClipNode(
    override val id: Int,
    public val track: DetClipTrack,
    public val speed: Fixed32 = Fixed32.ONE,
    public val phaseOffset: Fixed32 = Fixed32.ZERO,
) : DetAnimNode {
    override val inputs: List<Int> = emptyList()
}

/** Two-input blend; weight comes from a parameter or a constant. */
public data class DetBlendNode(
    override val id: Int,
    public val inputA: Int,
    public val inputB: Int,
    public val weightParameter: String? = null,
    public val constantWeight: Fixed32 = Fixed32.HALF,
    public val mask: BoneMask? = null,
) : DetAnimNode {
    override val inputs: List<Int> = listOf(inputA, inputB)
}

/** 1D blend space: samples at parameter thresholds (walk/run/sprint). */
public data class DetBlendSpaceNode(
    override val id: Int,
    public val samples: List<Sample>,
    public val parameter: String,
) : DetAnimNode {
    public data class Sample(
        public val threshold: Fixed32,
        public val input: Int,
    )

    override val inputs: List<Int> = samples.map { it.input }

    init {
        require(samples.size >= 2) { "blend space needs at least two samples" }
        require(samples.zipWithNext().all { (a, b) -> a.threshold < b.threshold }) {
            "blend space thresholds must increase"
        }
    }

    /** (lowerInput, upperInput, weight) for a parameter value. */
    public fun bracket(value: Fixed32): Triple<Int, Int, Fixed32> {
        if (value <= samples.first().threshold) {
            return Triple(samples.first().input, samples.first().input, Fixed32.ZERO)
        }
        if (value >= samples.last().threshold) {
            return Triple(samples.last().input, samples.last().input, Fixed32.ZERO)
        }
        for (index in 0 until samples.size - 1) {
            val lower = samples[index]
            val upper = samples[index + 1]
            if (value in lower.threshold..upper.threshold) {
                val span = upper.threshold - lower.threshold
                val weight = if (span.raw == 0) Fixed32.ZERO else (value - lower.threshold) / span
                return Triple(lower.input, upper.input, weight)
            }
        }
        return Triple(samples.last().input, samples.last().input, Fixed32.ZERO)
    }
}

/** Additive layer: [additive] input applied over [base] with a weight. */
public data class DetAdditiveNode(
    override val id: Int,
    public val base: Int,
    public val additive: Int,
    public val weightParameter: String? = null,
    public val constantWeight: Fixed32 = Fixed32.ONE,
    public val mask: BoneMask? = null,
) : DetAnimNode {
    override val inputs: List<Int> = listOf(base, additive)
}

/** Masks an input pose toward the rest pose per bone. */
public data class DetMaskNode(
    override val id: Int,
    public val input: Int,
    public val mask: BoneMask,
    public val restPose: DetPose,
) : DetAnimNode {
    override val inputs: List<Int> = listOf(input)
}

/**
 * Deterministic animation graph evaluator. Nodes are validated once
 * (unknown inputs, cycles), then each evaluation walks the topological
 * order — ties broken by node id — writing into reusable pose buffers.
 * The same graph, parameters and time produce the same pose everywhere.
 */
public class DetAnimGraph(
    nodes: List<DetAnimNode>,
    public val rootId: Int,
    public val boneCount: Int,
) {
    private val nodesById: Map<Int, DetAnimNode> = nodes.associateBy { it.id }
    private val evaluationOrder: List<DetAnimNode>
    private val buffers: Map<Int, DetPose>

    init {
        require(nodes.isNotEmpty()) { "graph needs nodes" }
        require(nodesById.size == nodes.size) { "duplicate node id" }
        require(rootId in nodesById) { "root node $rootId not in graph" }
        for (node in nodes) {
            for (input in node.inputs) {
                require(input in nodesById) { "node ${node.id} references unknown input $input" }
            }
        }
        evaluationOrder = topologicalOrder(nodes)
        buffers = nodes.associate { it.id to DetPose(boneCount) }
    }

    public val nodeCount: Int get() = nodesById.size

    public fun evaluationOrderIds(): List<Int> = evaluationOrder.map { it.id }

    private fun topologicalOrder(nodes: List<DetAnimNode>): List<DetAnimNode> {
        val visited = mutableSetOf<Int>()
        val inStack = mutableSetOf<Int>()
        val order = mutableListOf<DetAnimNode>()

        fun visit(node: DetAnimNode) {
            if (node.id in visited) return
            require(node.id !in inStack) { "animation graph has a cycle at node ${node.id}" }
            inStack.add(node.id)
            for (input in node.inputs.sorted()) {
                visit(nodesById.getValue(input))
            }
            inStack.remove(node.id)
            visited.add(node.id)
            order.add(node)
        }
        for (node in nodes.sortedBy { it.id }) visit(node)
        return order
    }

    /**
     * Evaluates the graph at [time] into [out]. Only nodes reachable from
     * the root affect the result; unreachable nodes still evaluate (cheap,
     * and keeps buffer state deterministic for debugging).
     */
    public fun evaluate(
        time: Fixed32,
        parameters: DetAnimParameters,
        out: DetPose,
    ) {
        require(out.boneCount == boneCount) { "pose bone count mismatch" }
        for (node in evaluationOrder) {
            evaluateNode(node, time, parameters)
        }
        out.copyFrom(buffers.getValue(rootId))
    }

    private fun evaluateNode(
        node: DetAnimNode,
        time: Fixed32,
        parameters: DetAnimParameters,
    ) {
        val out = buffers.getValue(node.id)
        when (node) {
            is DetClipNode -> {
                val clipTime = time * node.speed + node.phaseOffset * node.track.duration
                node.track.sample(clipTime, out)
            }
            is DetBlendNode -> {
                val weight = weightOf(node.weightParameter, node.constantWeight, parameters)
                out.copyFrom(buffers.getValue(node.inputA))
                out.blendTowards(buffers.getValue(node.inputB), weight.toFloat(), node.mask)
            }
            is DetBlendSpaceNode -> {
                val value = parameters.get(node.parameter)
                val (lower, upper, weight) = node.bracket(value)
                out.copyFrom(buffers.getValue(lower))
                if (upper != lower) {
                    out.blendTowards(buffers.getValue(upper), weight.toFloat())
                }
            }
            is DetAdditiveNode -> {
                val weight = weightOf(node.weightParameter, node.constantWeight, parameters)
                out.copyFrom(buffers.getValue(node.base))
                out.addLayer(buffers.getValue(node.additive), weight.toFloat(), node.mask)
            }
            is DetMaskNode -> {
                out.copyFrom(node.restPose)
                out.blendTowards(buffers.getValue(node.input), 1f, node.mask)
            }
        }
    }

    private fun weightOf(
        parameter: String?,
        constant: Fixed32,
        parameters: DetAnimParameters,
    ): Fixed32 {
        val value = if (parameter != null) parameters.get(parameter, constant) else constant
        return value.coerceIn(Fixed32.ZERO, Fixed32.ONE)
    }

    /** Structural hash: graph shape only, for replay compatibility checks. */
    public fun structureHash(): Long {
        val hash = DetHash64().mixInt(0, rootId).mixInt(1, boneCount)
        for (node in evaluationOrder) {
            hash.mixInt(2, node.id)
            hash.mixString(3, node::class.simpleName ?: "?")
            for (input in node.inputs) hash.mixInt(4, input)
        }
        return hash.value
    }
}

/**
 * FABRIK chain in fixed point with per-joint bend limits. Positions are
 * the state; bone orientations derive from segment directions. Used for
 * tails, tentacles, grapple ropes and spine IK in lockstep.
 */
public class DetFabrikChain(
    initialJoints: List<FixedVec3>,
    public val maxBendAngle: Fixed32 = FixedTrig.PI,
) {
    private val joints: MutableList<FixedVec3> = initialJoints.toMutableList()
    private val lengths: List<Fixed32>

    init {
        require(initialJoints.size >= 2) { "FABRIK chain needs at least two joints" }
        require(maxBendAngle.raw > 0) { "maxBendAngle must be > 0" }
        lengths =
            (0 until initialJoints.size - 1).map { index ->
                initialJoints[index].distanceTo(initialJoints[index + 1])
            }
        require(lengths.all { it.raw > 0 }) { "FABRIK segment lengths must be > 0" }
    }

    public val jointCount: Int get() = joints.size
    public val totalLength: Fixed32 get() = lengths.fold(Fixed32.ZERO) { sum, length -> sum + length }

    public fun joint(index: Int): FixedVec3 = joints[index]

    public fun joints(): List<FixedVec3> = joints.toList()

    public fun endEffector(): FixedVec3 = joints.last()

    public fun segmentLength(index: Int): Fixed32 = lengths[index]

    /**
     * Solves toward [target]; returns the remaining end-effector error.
     * Unreachable targets stretch the chain straight at the target.
     * Iteration count is fixed by the caller, never by wall time.
     */
    public fun solve(
        target: FixedVec3,
        iterations: Int = 16,
        tolerance: Fixed32 = Fixed32.ofDouble(0.001),
    ): Fixed32 {
        require(iterations in 1..128) { "iterations out of range" }
        val root = joints.first()
        val reach = root.distanceTo(target)
        if (reach >= totalLength) {
            stretchToward(root, target)
            return endEffector().distanceTo(target)
        }
        repeat(iterations) {
            if (endEffector().distanceTo(target) <= tolerance) {
                return endEffector().distanceTo(target)
            }
            backwardPass(target)
            forwardPass(root)
            applyBendLimits()
        }
        return endEffector().distanceTo(target)
    }

    private fun stretchToward(
        root: FixedVec3,
        target: FixedVec3,
    ) {
        val direction = (target - root).normalizedOrZero()
        var current = root
        joints[0] = root
        for (index in lengths.indices) {
            current += direction * lengths[index]
            joints[index + 1] = current
        }
    }

    private fun backwardPass(target: FixedVec3) {
        joints[joints.lastIndex] = target
        for (index in joints.size - 2 downTo 0) {
            val direction = (joints[index] - joints[index + 1]).normalizedOrZero()
            val safe = if (direction.lengthSquared().raw == 0) FixedVec3.of(0.0, 1.0, 0.0) else direction
            joints[index] = joints[index + 1] + safe * lengths[index]
        }
    }

    private fun forwardPass(root: FixedVec3) {
        joints[0] = root
        for (index in 0 until joints.size - 1) {
            val direction = (joints[index + 1] - joints[index]).normalizedOrZero()
            val safe = if (direction.lengthSquared().raw == 0) FixedVec3.of(0.0, 1.0, 0.0) else direction
            joints[index + 1] = joints[index] + safe * lengths[index]
        }
    }

    /**
     * Clamps the bend at interior joints by rotating the tail of the
     * chain around the joint, preserving segment lengths.
     */
    private fun applyBendLimits() {
        if (maxBendAngle >= FixedTrig.PI) return
        for (index in 1 until joints.size - 1) {
            val incoming = (joints[index] - joints[index - 1]).normalizedOrZero()
            val outgoing = (joints[index + 1] - joints[index]).normalizedOrZero()
            if (incoming.lengthSquared().raw == 0 || outgoing.lengthSquared().raw == 0) continue
            val dot = incoming.dot(outgoing).coerceIn(-Fixed32.ONE, Fixed32.ONE)
            val angle = FixedTrig.acos(dot)
            if (angle <= maxBendAngle) continue
            val axisRaw = incoming.cross(outgoing)
            val axis =
                if (axisRaw.lengthSquared().raw == 0) {
                    FixedQuat.arbitraryPerpendicular(incoming)
                } else {
                    axisRaw.normalizedOrZero()
                }
            val correction = FixedQuat.axisAngle(axis, maxBendAngle - angle)
            for (tail in index + 1 until joints.size) {
                val offset = joints[tail] - joints[index]
                joints[tail] = joints[index] + correction.rotate(offset)
            }
        }
    }

    /** Bone orientations: rotation taking +Y to each segment direction. */
    public fun segmentRotations(): List<FixedQuat> =
        lengths.indices.map { index ->
            val direction = (joints[index + 1] - joints[index]).normalizedOrZero()
            if (direction.lengthSquared().raw == 0) {
                FixedQuat.IDENTITY
            } else {
                FixedQuat.between(FixedVec3.of(0.0, 1.0, 0.0), direction)
            }
        }

    public fun hash64(): Long {
        val hash = DetHash64().mixInt(0, joints.size)
        for ((index, joint) in joints.withIndex()) hash.mixVec3(index + 1, joint)
        return hash.value
    }

    public fun snapshot(): List<FixedVec3> = joints.toList()

    public fun restore(snapshot: List<FixedVec3>) {
        require(snapshot.size == joints.size) { "snapshot joint count mismatch" }
        for (index in joints.indices) joints[index] = snapshot[index]
    }
}

/**
 * CCD IK in fixed point: rotates each joint toward the target from tip
 * to root, clamping each joint's rotation from its rest orientation.
 * Converges slower than FABRIK but respects authored joint limits.
 */
public class DetCcdIk(
    initialJoints: List<FixedVec3>,
    public val maxJointAngle: Fixed32 = FixedTrig.PI,
) {
    private val joints: MutableList<FixedVec3> = initialJoints.toMutableList()
    private val lengths: List<Fixed32>

    init {
        require(initialJoints.size >= 2) { "CCD chain needs at least two joints" }
        lengths =
            (0 until initialJoints.size - 1).map { index ->
                initialJoints[index].distanceTo(initialJoints[index + 1])
            }
        require(lengths.all { it.raw > 0 }) { "CCD segment lengths must be > 0" }
    }

    public val jointCount: Int get() = joints.size

    public fun joint(index: Int): FixedVec3 = joints[index]

    public fun joints(): List<FixedVec3> = joints.toList()

    public fun endEffector(): FixedVec3 = joints.last()

    /** Solves toward [target]; returns remaining end-effector error. */
    public fun solve(
        target: FixedVec3,
        iterations: Int = 32,
        tolerance: Fixed32 = Fixed32.ofDouble(0.001),
    ): Fixed32 {
        require(iterations in 1..256) { "iterations out of range" }
        repeat(iterations) {
            if (endEffector().distanceTo(target) <= tolerance) {
                return endEffector().distanceTo(target)
            }
            for (index in joints.size - 2 downTo 0) {
                rotateJointToward(index, target)
            }
        }
        return endEffector().distanceTo(target)
    }

    private fun rotateJointToward(
        index: Int,
        target: FixedVec3,
    ) {
        val pivot = joints[index]
        val toEnd = (endEffector() - pivot).normalizedOrZero()
        val toTarget = (target - pivot).normalizedOrZero()
        if (toEnd.lengthSquared().raw == 0 || toTarget.lengthSquared().raw == 0) return
        var rotation = FixedQuat.between(toEnd, toTarget)
        val angle = rotation.angleTo(FixedQuat.IDENTITY)
        if (angle > maxJointAngle && angle.raw > 0) {
            val axis = rotation.vectorPart().normalizedOrZero()
            if (axis.lengthSquared().raw > 0) {
                rotation = FixedQuat.axisAngle(axis, maxJointAngle)
            }
        }
        for (tail in index + 1 until joints.size) {
            joints[tail] = pivot + rotation.rotate(joints[tail] - pivot)
        }
    }

    public fun hash64(): Long {
        val hash = DetHash64().mixInt(0, joints.size)
        for ((index, joint) in joints.withIndex()) hash.mixVec3(index + 1, joint)
        return hash.value
    }
}

/**
 * Look-at distributed over a bone chain: total yaw/pitch toward a target
 * split by per-bone weights and clamped per bone, in fixed angles.
 * Aim that gameplay reads (turret, head tracking) stays deterministic.
 */
public class DetLookAtChain(
    public val boneWeights: List<Fixed32>,
    public val maxYawPerBone: Fixed32,
    public val maxPitchPerBone: Fixed32,
) {
    init {
        require(boneWeights.isNotEmpty()) { "look-at chain needs bones" }
        require(boneWeights.all { it.raw >= 0 }) { "bone weights must be >= 0" }
        require(boneWeights.fold(Fixed32.ZERO) { sum, weight -> sum + weight }.raw > 0) {
            "bone weights must sum above zero"
        }
    }

    public data class BoneAim(
        public val yaw: Fixed32,
        public val pitch: Fixed32,
    ) {
        public fun rotation(): FixedQuat = FixedQuat.fromEulerYawPitchRoll(yaw, pitch, Fixed32.ZERO)
    }

    /** Desired yaw/pitch from [origin] facing [forward] toward [target]. */
    public fun desiredAngles(
        origin: FixedVec3,
        forwardYaw: Fixed32,
        target: FixedVec3,
    ): BoneAim {
        val delta = target - origin
        val horizontal = FixedVec3(delta.x, Fixed32.ZERO, delta.z).length()
        val targetYaw = FixedTrig.atan2(-delta.x, -delta.z)
        val yaw = DetAngles.difference(forwardYaw, targetYaw)
        val pitch = FixedTrig.atan2(delta.y, horizontal)
        return BoneAim(yaw, pitch)
    }

    /**
     * Per-bone aim angles summing to the desired angles whenever the
     * chain's total clamp range allows it: excess from a clamped bone is
     * redistributed to bones with headroom (water-filling, fixed order).
     */
    public fun distribute(desired: BoneAim): List<BoneAim> {
        val yaws = distributeAxis(desired.yaw, maxYawPerBone)
        val pitches = distributeAxis(desired.pitch, maxPitchPerBone)
        return boneWeights.indices.map { BoneAim(yaws[it], pitches[it]) }
    }

    private fun distributeAxis(
        total: Fixed32,
        maxPerBone: Fixed32,
    ): List<Fixed32> {
        val result = MutableList(boneWeights.size) { Fixed32.ZERO }
        var remaining = total
        var active = boneWeights.indices.filter { boneWeights[it].raw > 0 }
        while (active.isNotEmpty() && remaining.raw != 0) {
            val activeWeight = active.fold(Fixed32.ZERO) { sum, index -> sum + boneWeights[index] }
            var clampedAny = false
            val nextActive = mutableListOf<Int>()
            for (index in active) {
                val share = remaining * boneWeights[index] / activeWeight
                val headroom = maxPerBone - result[index].abs()
                if (share.abs() > headroom) {
                    val applied = if (share.raw >= 0) headroom else -headroom
                    result[index] += applied
                    remaining -= applied
                    clampedAny = true
                } else {
                    nextActive.add(index)
                }
            }
            if (!clampedAny) {
                for (index in active) {
                    result[index] += remaining * boneWeights[index] / activeWeight
                }
                remaining = Fixed32.ZERO
            }
            active = nextActive
        }
        return result
    }

    /** True when the chain can fully reach [desired] within its clamps. */
    public fun canReach(desired: BoneAim): Boolean {
        val distributed = distribute(desired)
        val yawSum = distributed.fold(Fixed32.ZERO) { sum, aim -> sum + aim.yaw }
        val pitchSum = distributed.fold(Fixed32.ZERO) { sum, aim -> sum + aim.pitch }
        val epsilon = Fixed32.ofDouble(0.001)
        return (yawSum - desired.yaw).abs() <= epsilon &&
            (pitchSum - desired.pitch).abs() <= epsilon
    }
}

/**
 * Marker-based phase synchronization between two looping clips: when a
 * blend switches walk->run, the run clip starts at the phase whose
 * footfall marker matches, instead of popping. All fixed-point.
 */
public class DetPhaseSync(
    public val markersA: List<Fixed32>,
    public val markersB: List<Fixed32>,
) {
    init {
        require(markersA.isNotEmpty() && markersB.isNotEmpty()) { "phase sync needs markers" }
        require(markersA.all { it.raw in 0..Fixed32.ONE_RAW }) { "markers must be normalized" }
        require(markersB.all { it.raw in 0..Fixed32.ONE_RAW }) { "markers must be normalized" }
    }

    /**
     * Phase in clip B corresponding to [phaseA]: piecewise-linear map
     * through marker pairs (paired in order, wrapping at the loop seam).
     */
    public fun mapPhase(phaseA: Fixed32): Fixed32 {
        val phase = wrap01(phaseA)
        val pairs = pairedMarkers()
        for (index in pairs.indices) {
            val (a0, b0) = pairs[index]
            val (a1, b1) = pairs[(index + 1) % pairs.size]
            val spanA = wrap01(a1 - a0)
            val offset = wrap01(phase - a0)
            if (spanA.raw == 0 || offset > spanA) continue
            val t = offset / spanA
            return wrap01(b0 + wrap01(b1 - b0) * t)
        }
        return phase
    }

    private fun pairedMarkers(): List<Pair<Fixed32, Fixed32>> {
        val sortedA = markersA.sortedBy { it.raw }
        val sortedB = markersB.sortedBy { it.raw }
        val count = minOf(sortedA.size, sortedB.size)
        return (0 until count).map { sortedA[it] to sortedB[it] }
    }

    /**
     * Playback speed multiplier so clip B's stride matches ground speed
     * when blending from A: ratio of cycle distances, clamped.
     */
    public fun strideSpeedScale(
        cycleDistanceA: Fixed32,
        cycleDistanceB: Fixed32,
        minScale: Fixed32 = Fixed32.ofDouble(0.5),
        maxScale: Fixed32 = Fixed32.ofDouble(2.0),
    ): Fixed32 {
        require(cycleDistanceA.raw > 0 && cycleDistanceB.raw > 0) { "cycle distances must be > 0" }
        return (cycleDistanceA / cycleDistanceB).coerceIn(minScale, maxScale)
    }

    private fun wrap01(value: Fixed32): Fixed32 {
        var raw = value.raw % Fixed32.ONE_RAW
        if (raw < 0) raw += Fixed32.ONE_RAW
        return Fixed32(raw)
    }
}

/** Pose mirroring across the YZ plane with an L/R bone swap map. */
public object DetPoseMirror {
    /**
     * Mirrors [source] into [out]: bone i takes the mirrored transform of
     * bone `swap[i]`. Translation x flips; quaternion (x,-y,-z,w) is the
     * reflection of the rotation. Used for left/right hit reactions.
     */
    public fun mirror(
        source: DetPose,
        swap: IntArray,
        out: DetPose,
    ) {
        require(swap.size == source.boneCount && out.boneCount == source.boneCount) {
            "mirror swap size mismatch"
        }
        for (bone in 0 until source.boneCount) {
            val original = source[swap[bone]]
            out[bone] =
                BoneTransform(
                    Vec3(-original.translation.x, original.translation.y, original.translation.z),
                    Quat(
                        original.rotation.x,
                        -original.rotation.y,
                        -original.rotation.z,
                        original.rotation.w,
                    ).normalized(),
                    original.scale,
                )
        }
    }

    /** Identity swap (mirror in place, no L/R exchange). */
    public fun identitySwap(boneCount: Int): IntArray = IntArray(boneCount) { it }
}

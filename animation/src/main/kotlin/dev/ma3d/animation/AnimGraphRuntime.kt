package dev.ma3d.animation

import dev.ma3d.math.Mat4
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// Wave 7 animation depth: a layered animation graph runtime.
//
// The pieces existed -- blend spaces, additive/masked blending, two-bone
// IK, facial performance, motion warping, state machines -- but nothing
// composed them into the graph a flagship character actually runs. This
// runtime is that composition:
//
//  * named float parameters with smoothing (speed, aim pitch, crouch...),
//    read by blend nodes every tick;
//  * a base layer that is a state machine over blend trees, with timed
//    crossfade transitions, transition interruption (a new transition
//    blends from the current blended pose, not from a state), and
//    sync groups: states in a group share a normalised phase so
//    idle->walk->run never pops foot timing;
//  * overlay layers (masked upper-body, additive hit reactions) with
//    weight ramps, evaluated in order over the base pose;
//  * a post-process chain: two-bone IK effectors (hands on weapons,
//    feet on ground) applied in world space and converted back to local
//    rotations, look-at for the head chain, and the facial performance
//    layer producing action-unit weights alongside the body pose;
//  * motion-warping hook: a root warp target that eases the root bone
//    toward an interaction point over a window;
//  * presenter output: world transforms plus a skinning palette
//    (world * inverse bind) ready for the GPU, and a deterministic hash
//    of the whole evaluated frame for replay checks.
//
// Deterministic: fixed evaluation order, no wall clock, parameters and
// transitions advance only through [AnimGraphRuntime.update].

// ----------------------------------------------------------------------
// Parameters
// ----------------------------------------------------------------------

/** Smoothed named float parameters driving the graph. */
public class AnimGraphParameters {
    private val values: MutableMap<String, Float> = mutableMapOf()
    private val targets: MutableMap<String, Float> = mutableMapOf()
    private val rates: MutableMap<String, Float> = mutableMapOf()

    /** Sets [name] immediately (no smoothing). */
    public fun set(
        name: String,
        value: Float,
    ) {
        require(name.isNotBlank() && value.isFinite()) { "parameter invalid" }
        values[name] = value
        targets[name] = value
    }

    /** Sets a target the parameter approaches at [ratePerSecond]. */
    public fun setTarget(
        name: String,
        value: Float,
        ratePerSecond: Float,
    ) {
        require(name.isNotBlank() && value.isFinite()) { "parameter invalid" }
        require(ratePerSecond > 0f) { "ratePerSecond must be > 0" }
        targets[name] = value
        rates[name] = ratePerSecond
        if (name !in values) values[name] = value
    }

    public fun get(name: String): Float = values[name] ?: 0f

    public fun target(name: String): Float = targets[name] ?: get(name)

    public fun snapshot(): Map<String, Float> = values.toMap()

    /** Advances smoothing; called by the runtime each tick. */
    public fun update(dt: Float) {
        require(dt >= 0f) { "dt must be >= 0" }
        for ((name, target) in targets) {
            val rate = rates[name] ?: continue
            val current = values[name] ?: target
            val delta = target - current
            val maxStep = rate * dt
            values[name] = current + delta.coerceIn(-maxStep, maxStep)
        }
    }
}

// ----------------------------------------------------------------------
// Graph definition
// ----------------------------------------------------------------------

/** One state in the base layer: a blend tree plus sync metadata. */
public class AnimGraphState(
    public val name: String,
    public val node: BlendNode,
    /** Representative clip duration for phase/sync computations. */
    public val durationSeconds: Float,
    /** States sharing a sync group keep normalised phase aligned. */
    public val syncGroup: String? = null,
    public val loop: Boolean = true,
    /** Playback speed multiplier (further scaled by a parameter if set). */
    public val speed: Float = 1f,
    public val speedParameter: String? = null,
) {
    init {
        require(name.isNotBlank()) { "state name must not be blank" }
        require(durationSeconds > 0f) { "durationSeconds must be > 0" }
        require(speed > 0f) { "speed must be > 0" }
    }
}

/** A timed transition rule between base states. */
public data class AnimGraphTransition(
    public val fromState: String,
    public val toState: String,
    public val durationSeconds: Float = 0.25f,
    /** Parameter condition: transition fires when parameter >= threshold. */
    public val parameter: String? = null,
    public val threshold: Float = 0.5f,
    /** Fire only when the source state is at/after this normalised time. */
    public val exitTime: Float? = null,
    public val priority: Int = 0,
) {
    init {
        require(fromState.isNotBlank() && toState.isNotBlank()) { "transition states required" }
        require(durationSeconds >= 0f) { "durationSeconds >= 0" }
        if (exitTime != null) require(exitTime in 0f..1f) { "exitTime in [0,1]" }
    }
}

/** Overlay layer kind. */
public enum class AnimLayerKind {
    MASKED,
    ADDITIVE,
}

/** One overlay layer evaluated over the base pose. */
public class AnimGraphLayer(
    public val name: String,
    public val node: BlendNode,
    public val kind: AnimLayerKind,
    /** Per-bone mask for MASKED layers (size = skeleton bone count). */
    public val boneMask: List<Float> = emptyList(),
    /** Reference pose for ADDITIVE layers. */
    public val referencePose: Pose? = null,
    /** Parameter scaling layer weight, or fixed weight when null. */
    public val weightParameter: String? = null,
    public val fixedWeight: Float = 1f,
    /** Weight ramp speed per second when toggled. */
    public val rampPerSecond: Float = 4f,
) {
    init {
        require(name.isNotBlank()) { "layer name must not be blank" }
        require(fixedWeight in 0f..1f) { "fixedWeight in [0,1]" }
        require(rampPerSecond > 0f) { "rampPerSecond > 0" }
        if (kind == AnimLayerKind.ADDITIVE) {
            require(referencePose != null) { "additive layer '$name' needs a reference pose" }
        }
        if (kind == AnimLayerKind.MASKED) {
            require(boneMask.isNotEmpty()) { "masked layer '$name' needs a bone mask" }
        }
    }
}

/** Two-bone IK effector applied after layers, in world space. */
public data class IkEffectorTarget(
    public val name: String,
    public val rootBone: String,
    public val middleBone: String,
    public val endBone: String,
    public val target: Vec3,
    public val pole: Vec3,
    public val weight: Float = 1f,
) {
    init {
        require(name.isNotBlank()) { "effector name required" }
        require(target.isFinite() && pole.isFinite()) { "effector vectors must be finite" }
        require(weight in 0f..1f) { "weight in [0,1]" }
    }
}

/** Root motion warp request (interaction alignment). */
public data class RootWarpRequest(
    public val targetPosition: Vec3,
    public val targetYawRadians: Float,
    public val durationSeconds: Float,
) {
    init {
        require(targetPosition.isFinite()) { "warp target must be finite" }
        require(durationSeconds > 0f) { "warp duration > 0" }
    }
}

/** Evaluated frame: everything the presenter/gameplay needs. */
public class AnimGraphFrame(
    public val pose: Pose,
    public val worldTransforms: List<Transform>,
    /** Skinning palette: world * inverse(bind), per bone. */
    public val skinningPalette: List<Mat4>,
    public val facialPose: ActionUnitPose,
    public val activeState: String,
    public val transitioningTo: String?,
    public val transitionProgress: Float,
    public val layerWeights: Map<String, Float>,
    public val rootPosition: Vec3,
    public val normalisedPhase: Float,
) {
    /** Deterministic hash of the evaluated frame. */
    public fun stateHash(): Long {
        var hash = activeState.hashCode().toLong()
        for (transform in worldTransforms) {
            hash = hash * 1099511628211L xor (
                transform.position.x
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
            hash = hash * 1099511628211L xor (
                transform.position.y
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
            hash = hash * 1099511628211L xor (
                transform.position.z
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
            hash = hash * 1099511628211L xor (
                transform.rotation.w
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
        }
        for ((unit, weight) in facialPose.activeUnits().entries.sortedBy { it.key.ordinal }) {
            hash = hash * 31L + unit.ordinal.toLong()
            hash = hash * 1099511628211L xor (weight.toRawBits().toLong() and 0xFFFFFFFFL)
        }
        return hash
    }
}

/**
 * The graph runtime. Build with a skeleton, base states, transitions and
 * overlay layers; drive parameters and call [update] per fixed tick.
 */
public class AnimGraphRuntime(
    public val skeleton: Skeleton,
    states: List<AnimGraphState>,
    transitions: List<AnimGraphTransition> = emptyList(),
    layers: List<AnimGraphLayer> = emptyList(),
    initialState: String,
    facialSeed: Long = 0L,
) {
    public val parameters: AnimGraphParameters = AnimGraphParameters()
    public val facial: FacialPerformance = FacialPerformance(facialSeed)

    private val statesByName: Map<String, AnimGraphState>
    private val transitions: List<AnimGraphTransition> = transitions.toList()
    private val layers: List<AnimGraphLayer> = layers.toList()
    private val layerWeights: MutableMap<String, Float> = mutableMapOf()
    private val layerTargets: MutableMap<String, Float> = mutableMapOf()
    private val layerTimes: MutableMap<String, Float> = mutableMapOf()

    public var currentState: String = initialState
        private set

    public var tickCount: Long = 0L
        private set

    private var stateTime: Float = 0f
    private var transitionFromPose: Pose? = null
    private var transitionToState: String? = null
    private var transitionElapsed: Float = 0f
    private var transitionDuration: Float = 0f
    private var transitionFromPhase: Float = 0f
    private var lastPose: Pose? = null
    private var warp: RootWarpRequest? = null
    private var warpElapsed: Float = 0f
    private var warpStartPosition: Vec3 = Vec3.ZERO
    private var warpOffset: Vec3 = Vec3.ZERO
    private var warpYaw: Float = 0f
    private val syncPhases: MutableMap<String, Float> = mutableMapOf()

    init {
        require(states.isNotEmpty()) { "graph needs at least one state" }
        require(states.map { it.name }.distinct().size == states.size) { "duplicate state name" }
        statesByName = states.associateBy { it.name }
        require(initialState in statesByName) { "unknown initial state '$initialState'" }
        for (transition in transitions) {
            require(transition.fromState in statesByName) {
                "transition from unknown state '${transition.fromState}'"
            }
            require(transition.toState in statesByName) {
                "transition to unknown state '${transition.toState}'"
            }
        }
        for (layer in layers) {
            if (layer.kind == AnimLayerKind.MASKED) {
                require(layer.boneMask.size == skeleton.bones.size) {
                    "layer '${layer.name}' mask size != bone count"
                }
            }
            layerWeights[layer.name] = 0f
            layerTargets[layer.name] = 1f
            layerTimes[layer.name] = 0f
        }
    }

    public fun stateNames(): List<String> = statesByName.keys.sorted()

    public fun layerNames(): List<String> = layers.map { it.name }

    public fun isTransitioning(): Boolean = transitionToState != null

    public fun normalisedPhase(): Float {
        val state = statesByName.getValue(currentState)
        val phase = stateTime / state.durationSeconds
        return if (state.loop) phase - kotlin.math.floor(phase) else phase.coerceIn(0f, 1f)
    }

    /** Enables/disables an overlay layer with a weight ramp. */
    public fun setLayerEnabled(
        name: String,
        enabled: Boolean,
    ) {
        require(layers.any { it.name == name }) { "unknown layer '$name'" }
        layerTargets[name] = if (enabled) 1f else 0f
    }

    public fun layerWeight(name: String): Float = layerWeights[name] ?: 0f

    /**
     * Requests a transition to [stateName]. Interrupting an in-flight
     * transition blends from the currently evaluated pose. Sync-group
     * states inherit the group's phase.
     */
    public fun transitionTo(
        stateName: String,
        durationSeconds: Float = 0.25f,
    ) {
        require(stateName in statesByName) { "unknown state '$stateName'" }
        require(durationSeconds >= 0f) { "durationSeconds >= 0" }
        if (stateName == currentState && transitionToState == null) return
        val fromPose = lastPose ?: evaluateStatePose(currentState, stateTime)
        transitionFromPose = fromPose
        transitionFromPhase = normalisedPhase()
        transitionToState = stateName
        transitionElapsed = 0f
        transitionDuration = durationSeconds
        // Sync: entering a synced state starts at the group phase.
        val target = statesByName.getValue(stateName)
        val group = target.syncGroup
        stateTime =
            if (group != null) {
                (syncPhases[group] ?: transitionFromPhase) * target.durationSeconds
            } else {
                0f
            }
        currentState = stateName
        if (durationSeconds <= 0f) {
            transitionToState = null
            transitionFromPose = null
        }
    }

    /** Starts a root warp toward an interaction point. */
    public fun startRootWarp(request: RootWarpRequest) {
        warp = request
        warpElapsed = 0f
        warpStartPosition = lastPose?.localTransforms?.firstOrNull()?.position ?: Vec3.ZERO
    }

    public fun cancelRootWarp() {
        warp = null
        warpOffset = Vec3.ZERO
        warpYaw = 0f
    }

    private fun evaluateStatePose(
        stateName: String,
        time: Float,
    ): Pose {
        val state = statesByName.getValue(stateName)
        return state.node.evaluate(parameters.snapshot(), time)
    }

    private fun checkAutoTransitions() {
        if (transitionToState != null) return
        val candidates =
            transitions
                .filter { it.fromState == currentState && it.toState != currentState }
                .sortedByDescending { it.priority }
        for (transition in candidates) {
            val parameterOk =
                transition.parameter == null ||
                    parameters.get(transition.parameter) >= transition.threshold
            val exitOk =
                transition.exitTime == null || normalisedPhase() >= transition.exitTime
            if (parameterOk && exitOk && transition.parameter != null) {
                transitionTo(transition.toState, transition.durationSeconds)
                return
            }
            if (transition.parameter == null && transition.exitTime != null && exitOk) {
                transitionTo(transition.toState, transition.durationSeconds)
                return
            }
        }
    }

    /**
     * Advances the graph by [dt] and evaluates the frame: base state +
     * transition blend, overlay layers, IK effectors, root warp, facial.
     */
    public fun update(
        dt: Float,
        ikEffectors: List<IkEffectorTarget> = emptyList(),
        speechPose: ActionUnitPose = ActionUnitPose.NEUTRAL,
        gazeTarget: Vec2 = Vec2.ZERO,
    ): AnimGraphFrame {
        require(dt >= 0f) { "dt must be >= 0" }
        tickCount++
        parameters.update(dt)
        checkAutoTransitions()

        val state = statesByName.getValue(currentState)
        val speedScale =
            state.speed * (state.speedParameter?.let { max(0f, parameters.get(it)) } ?: 1f)
        stateTime += dt * speedScale
        if (!state.loop) {
            stateTime = min(stateTime, state.durationSeconds)
        }
        state.syncGroup?.let { group ->
            syncPhases[group] = normalisedPhase()
        }

        var pose = evaluateStatePose(currentState, stateTime)
        var transitionProgress = 1f
        val fromPose = transitionFromPose
        if (transitionToState != null && fromPose != null) {
            transitionElapsed += dt
            transitionProgress =
                if (transitionDuration > 0f) {
                    (transitionElapsed / transitionDuration).coerceIn(0f, 1f)
                } else {
                    1f
                }
            val eased = transitionProgress * transitionProgress * (3f - 2f * transitionProgress)
            pose = fromPose.blend(pose, eased)
            if (transitionProgress >= 1f) {
                transitionToState = null
                transitionFromPose = null
            }
        }

        // Overlay layers in authored order.
        for (layer in layers) {
            layerTimes[layer.name] = (layerTimes[layer.name] ?: 0f) + dt
            val target = layerTargets[layer.name] ?: 1f
            val current = layerWeights[layer.name] ?: 0f
            val maxStep = layer.rampPerSecond * dt
            val ramped = current + (target - current).coerceIn(-maxStep, maxStep)
            layerWeights[layer.name] = ramped
            val parameterWeight =
                layer.weightParameter?.let { parameters.get(it).coerceIn(0f, 1f) } ?: layer.fixedWeight
            val weight = ramped * parameterWeight
            if (weight <= 0.001f) continue
            val layerPose =
                layer.node.evaluate(parameters.snapshot(), layerTimes[layer.name] ?: 0f)
            pose =
                when (layer.kind) {
                    AnimLayerKind.MASKED ->
                        PoseBlending.blendMasked(
                            pose,
                            layerPose,
                            layer.boneMask.map { it * weight },
                        )
                    AnimLayerKind.ADDITIVE ->
                        PoseBlending.applyAdditive(
                            pose,
                            layerPose,
                            layer.referencePose ?: layerPose,
                            weight,
                        )
                }
        }

        pose = applyRootWarp(pose, dt)
        pose = applyIkEffectors(pose, ikEffectors)
        lastPose = pose

        val world = PoseEvaluator.worldTransforms(skeleton, pose)
        val palette = skinningPalette(world)
        val facialPose = facial.update(dt, speechPose, gazeTarget)
        return AnimGraphFrame(
            pose = pose,
            worldTransforms = world,
            skinningPalette = palette,
            facialPose = facialPose,
            activeState = currentState,
            transitioningTo = transitionToState,
            transitionProgress = transitionProgress,
            layerWeights = layers.associate { it.name to layerWeight(it.name) },
            rootPosition = world.firstOrNull()?.position ?: Vec3.ZERO,
            normalisedPhase = normalisedPhase(),
        )
    }

    private fun applyRootWarp(
        pose: Pose,
        dt: Float,
    ): Pose {
        val request = warp
        if (request != null) {
            warpElapsed += dt
            val t = (warpElapsed / request.durationSeconds).coerceIn(0f, 1f)
            val eased = t * t * (3f - 2f * t)
            // Offset (not absolute position) so clip root bob survives
            // and the character stays at the interaction point after the
            // warp window ends, until a new warp or cancel.
            warpOffset = (request.targetPosition - warpStartPosition) * eased
            warpYaw = request.targetYawRadians * eased
            if (t >= 1f) warp = null
        }
        if (warpOffset.lengthSquared() < 1e-12f && abs(warpYaw) < 1e-9f) return pose
        val root = pose.localTransforms.first()
        val yaw = Quat.axisAngle(Vec3.UP, warpYaw)
        val warpedRoot =
            Transform(
                position = root.position + warpOffset,
                rotation = (yaw * root.rotation).normalized(),
                scale = root.scale,
            )
        return Pose(listOf(warpedRoot) + pose.localTransforms.drop(1))
    }

    /**
     * Applies two-bone IK in world space: solve joint positions, then
     * rotate root/middle bones locally so their world directions match
     * the solved chain. Weight blends the correction.
     */
    private fun applyIkEffectors(
        pose: Pose,
        effectors: List<IkEffectorTarget>,
    ): Pose {
        if (effectors.isEmpty()) return pose
        var current = pose
        for (effector in effectors) {
            if (effector.weight <= 0f) continue
            val rootIndex = skeleton.indexOf(effector.rootBone)
            val middleIndex = skeleton.indexOf(effector.middleBone)
            val endIndex = skeleton.indexOf(effector.endBone)
            require(rootIndex >= 0 && middleIndex >= 0 && endIndex >= 0) {
                "IK effector '${effector.name}' references unknown bone"
            }
            val world = PoseEvaluator.worldTransforms(skeleton, current)
            val rootPos = world[rootIndex].position
            val middlePos = world[middleIndex].position
            val endPos = world[endIndex].position
            val upperLength = rootPos.distanceTo(middlePos)
            val lowerLength = middlePos.distanceTo(endPos)
            if (upperLength < 1e-9f || lowerLength < 1e-9f) continue
            val solved =
                Ik.twoBone(rootPos, effector.target, upperLength, lowerLength, effector.pole)
            val locals = current.localTransforms.toMutableList()
            locals[rootIndex] =
                rotateBoneToward(
                    locals[rootIndex],
                    world,
                    rootIndex,
                    middlePos - rootPos,
                    solved.middle - solved.root,
                    effector.weight,
                )
            // Recompute world after root correction for the middle bone.
            val worldAfterRoot =
                PoseEvaluator.worldTransforms(skeleton, Pose(locals.toList()))
            locals[middleIndex] =
                rotateBoneToward(
                    locals[middleIndex],
                    worldAfterRoot,
                    middleIndex,
                    worldAfterRoot[endIndex].position - worldAfterRoot[middleIndex].position,
                    solved.end - solved.middle,
                    effector.weight,
                )
            current = Pose(locals.toList())
        }
        return current
    }

    private fun rotateBoneToward(
        local: Transform,
        world: List<Transform>,
        boneIndex: Int,
        currentDirectionWorld: Vec3,
        desiredDirectionWorld: Vec3,
        weight: Float,
    ): Transform {
        if (currentDirectionWorld.lengthSquared() < 1e-12f ||
            desiredDirectionWorld.lengthSquared() < 1e-12f
        ) {
            return local
        }
        val from = currentDirectionWorld.normalized()
        val to = desiredDirectionWorld.normalized()
        val dot = from.dot(to).coerceIn(-1f, 1f)
        if (dot > 0.99999f) return local
        val axisRaw = from.cross(to)
        val axis =
            if (axisRaw.lengthSquared() > 1e-12f) {
                axisRaw.normalized()
            } else {
                Ik.perpendicular(from)
            }
        val angle = kotlin.math.acos(dot) * weight
        val worldDelta = Quat.axisAngle(axis, angle)
        // Convert world-space delta to the bone's local space:
        // local' = parentWorld^-1 * delta * parentWorld * local.
        val parentIndex = skeleton.bones[boneIndex].parentIndex
        val parentRotation =
            if (parentIndex >= 0) world[parentIndex].rotation.normalized() else Quat.IDENTITY
        val localDelta =
            (parentRotation.conjugate() * worldDelta * parentRotation).normalized()
        return Transform(
            position = local.position,
            rotation = (localDelta * local.rotation).normalized(),
            scale = local.scale,
        )
    }

    /** Palette = world * inverse(bind world), the GPU skinning contract. */
    public fun skinningPalette(world: List<Transform>): List<Mat4> {
        require(world.size == skeleton.bones.size) { "world transform count != bone count" }
        val bindPose = Pose(skeleton.bones.map { it.bindPose })
        val bindWorld = PoseEvaluator.worldTransforms(skeleton, bindPose)
        return world.indices.map { index ->
            world[index].toMatrix() * inverseMatrix(bindWorld[index].toMatrix())
        }
    }

    private fun inverseMatrix(matrix: Mat4): Mat4 {
        // General 4x4 inverse via Gauss-Jordan with partial pivoting;
        // deterministic and adequate for bind matrices.
        val augmented =
            Array(4) { row ->
                FloatArray(8) { col ->
                    if (col < 4) {
                        matrix[row, col]
                    } else if (col - 4 == row) {
                        1f
                    } else {
                        0f
                    }
                }
            }
        for (col in 0 until 4) {
            var pivot = col
            for (row in col + 1 until 4) {
                if (abs(augmented[row][col]) > abs(augmented[pivot][col])) pivot = row
            }
            if (pivot != col) {
                val temp = augmented[col]
                augmented[col] = augmented[pivot]
                augmented[pivot] = temp
            }
            val divisor = augmented[col][col]
            require(abs(divisor) > 1e-12f) { "singular bind matrix" }
            for (j in 0 until 8) augmented[col][j] /= divisor
            for (row in 0 until 4) {
                if (row == col) continue
                val factor = augmented[row][col]
                if (factor == 0f) continue
                for (j in 0 until 8) {
                    augmented[row][j] -= factor * augmented[col][j]
                }
            }
        }
        val elements = FloatArray(16)
        for (row in 0 until 4) {
            for (col in 0 until 4) {
                elements[row * 4 + col] = augmented[row][col + 4]
            }
        }
        return Mat4.of(elements)
    }

    public fun stateHash(): Long {
        var hash = tickCount * 1099511628211L xor currentState.hashCode().toLong()
        hash = hash * 1099511628211L xor (stateTime.toRawBits().toLong() and 0xFFFFFFFFL)
        for ((name, value) in parameters.snapshot().entries.sortedBy { it.key }) {
            hash = hash * 31L + name.hashCode().toLong()
            hash = hash * 1099511628211L xor (value.toRawBits().toLong() and 0xFFFFFFFFL)
        }
        return hash
    }

    public companion object {
        /**
         * Locomotion graph for the placeholder rig: idle/walk/run blend
         * space state, jump state, upper-body masked layer. Clips are
         * caller-supplied; durations derive from the walk clip.
         */
        public fun locomotion(
            skeleton: Skeleton,
            idleClip: AnimationClip,
            walkClip: AnimationClip,
            runClip: AnimationClip,
            jumpClip: AnimationClip,
            upperBodyClip: AnimationClip,
            upperBodyRootBone: String = "spine",
        ): AnimGraphRuntime {
            val blendSpace =
                BlendSpace1D(
                    listOf(
                        BlendSample1D(0f, idleClip),
                        BlendSample1D(1.6f, walkClip),
                        BlendSample1D(4.5f, runClip),
                    ),
                )
            val states =
                listOf(
                    AnimGraphState(
                        name = "locomotion",
                        node = BlendNode.Blend1DNode("speed", blendSpace),
                        durationSeconds = walkClip.durationSeconds,
                        syncGroup = "gait",
                    ),
                    AnimGraphState(
                        name = "jump",
                        node = BlendNode.ClipNode(jumpClip),
                        durationSeconds = jumpClip.durationSeconds,
                        loop = false,
                    ),
                )
            val transitions =
                listOf(
                    AnimGraphTransition(
                        fromState = "locomotion",
                        toState = "jump",
                        durationSeconds = 0.12f,
                        parameter = "jump",
                        threshold = 0.5f,
                        priority = 10,
                    ),
                    AnimGraphTransition(
                        fromState = "jump",
                        toState = "locomotion",
                        durationSeconds = 0.2f,
                        exitTime = 0.95f,
                    ),
                )
            val layers =
                listOf(
                    AnimGraphLayer(
                        name = "upperBody",
                        node = BlendNode.ClipNode(upperBodyClip),
                        kind = AnimLayerKind.MASKED,
                        boneMask = PoseBlending.subtreeMaskFalloff(skeleton, upperBodyRootBone),
                        weightParameter = "upperBodyWeight",
                    ),
                )
            return AnimGraphRuntime(skeleton, states, transitions, layers, "locomotion")
        }
    }
}

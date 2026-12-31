package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Motion matching, procedural locomotion, facial blendshapes with lip-sync,
 * cinematic timelines and multi-effector IK. These systems sit above the
 * clip/blend-tree layer: motion matching picks poses from a database by
 * feature cost, locomotion synthesises gait from velocity, and the timeline
 * sequences clips/cameras/events for cutscenes.
 */

/** Feature vector describing one pose for motion matching. */
public data class MotionFeatures(
    /** Root velocity in character space (x = strafe, z = forward). */
    public val velocity: Vec3,
    /** Facing direction in character space at future trajectory points. */
    public val trajectoryPositions: List<Vec3>,
    public val trajectoryFacings: List<Vec3>,
    /** Foot positions relative to root (left, right). */
    public val footPositions: List<Vec3>,
    /** Foot velocities relative to root (contact detection). */
    public val footVelocities: List<Vec3>,
) {
    init {
        require(trajectoryPositions.size == trajectoryFacings.size) {
            "trajectory positions/facings size mismatch"
        }
        require(footPositions.size == footVelocities.size) { "foot positions/velocities size mismatch" }
    }

    /** Flattened feature array in a fixed layout for cost computation. */
    public fun flatten(): FloatArray {
        val values = mutableListOf<Float>()
        values += velocity.x
        values += velocity.z
        for (position in trajectoryPositions) {
            values += position.x
            values += position.z
        }
        for (facing in trajectoryFacings) {
            values += facing.x
            values += facing.z
        }
        for (foot in footPositions) {
            values += foot.x
            values += foot.y
            values += foot.z
        }
        for (footVelocity in footVelocities) {
            values += footVelocity.length()
        }
        return FloatArray(values.size) { values[it] }
    }
}

/** Weights per feature group in the motion-matching cost. */
public data class MotionMatchingWeights(
    public val velocity: Float = 1f,
    public val trajectoryPosition: Float = 1f,
    public val trajectoryFacing: Float = 0.5f,
    public val footPosition: Float = 0.5f,
    public val footVelocity: Float = 0.25f,
) {
    init {
        require(velocity >= 0f && trajectoryPosition >= 0f && trajectoryFacing >= 0f) {
            "weights must be >= 0"
        }
        require(footPosition >= 0f && footVelocity >= 0f) { "weights must be >= 0" }
    }

    /** Per-element weights matching [MotionFeatures.flatten] layout. */
    public fun flattenWeights(
        featureCount: Int,
        trajectoryPoints: Int,
        footCount: Int,
    ): FloatArray {
        val weights = mutableListOf<Float>()
        weights += velocity
        weights += velocity
        repeat(trajectoryPoints) {
            weights += trajectoryPosition
            weights += trajectoryPosition
        }
        repeat(trajectoryPoints) {
            weights += trajectoryFacing
            weights += trajectoryFacing
        }
        repeat(footCount) {
            weights += footPosition
            weights += footPosition
            weights += footPosition
        }
        repeat(footCount) { weights += footVelocity }
        require(weights.size == featureCount) {
            "feature layout mismatch: ${weights.size} weights vs $featureCount features"
        }
        return FloatArray(weights.size) { weights[it] }
    }
}

/** One database entry: a pose plus where it came from. */
public class MotionDatabaseEntry(
    public val clipName: String,
    public val timeSeconds: Float,
    public val pose: Pose,
    public val features: MotionFeatures,
)

/** Result of a motion-matching query. */
public data class MotionMatch(
    public val entryIndex: Int,
    public val entry: MotionDatabaseEntry,
    public val cost: Float,
)

/**
 * Motion-matching database: brute-force nearest neighbour over normalised
 * features (fine for thousands of poses; the layout is cache-friendly flat
 * arrays). Features are normalised by per-dimension standard deviation so
 * metres, radians and velocities compete fairly, then weighted.
 */
public class MotionDatabase(
    entries: List<MotionDatabaseEntry>,
    public val weights: MotionMatchingWeights = MotionMatchingWeights(),
) {
    init {
        require(entries.isNotEmpty()) { "motion database needs entries" }
        val featureSize =
            entries
                .first()
                .features
                .flatten()
                .size
        require(entries.all { it.features.flatten().size == featureSize }) {
            "all motion features must have the same layout"
        }
    }

    public val entries: List<MotionDatabaseEntry> = entries.toList()
    public val size: Int get() = entries.size

    private val featureSize: Int =
        entries
            .first()
            .features
            .flatten()
            .size
    private val means: FloatArray
    private val deviations: FloatArray
    private val normalisedFeatures: List<FloatArray>
    private val elementWeights: FloatArray

    init {
        val raw = entries.map { it.features.flatten() }
        means = FloatArray(featureSize)
        for (features in raw) {
            for (i in 0 until featureSize) means[i] += features[i]
        }
        for (i in 0 until featureSize) means[i] /= raw.size
        deviations = FloatArray(featureSize)
        for (features in raw) {
            for (i in 0 until featureSize) {
                val delta = features[i] - means[i]
                deviations[i] += delta * delta
            }
        }
        for (i in 0 until featureSize) {
            deviations[i] = max(0.05f, sqrt(deviations[i] / raw.size))
        }
        normalisedFeatures = raw.map { normalise(it) }
        val first = entries.first().features
        elementWeights =
            weights.flattenWeights(featureSize, first.trajectoryPositions.size, first.footPositions.size)
    }

    private fun normalise(features: FloatArray): FloatArray = FloatArray(featureSize) { (features[it] - means[it]) / deviations[it] }

    /** Weighted squared distance between a query and one entry. */
    public fun costOf(
        query: MotionFeatures,
        entryIndex: Int,
    ): Float {
        require(entryIndex in entries.indices) { "entry index out of range" }
        val normalisedQuery = normalise(query.flatten())
        val candidate = normalisedFeatures[entryIndex]
        var cost = 0f
        for (i in 0 until featureSize) {
            val delta = normalisedQuery[i] - candidate[i]
            cost += elementWeights[i] * delta * delta
        }
        return cost
    }

    /** Best matching pose for [query]; optionally penalises switching clips. */
    public fun query(
        query: MotionFeatures,
        currentEntryIndex: Int? = null,
        switchPenalty: Float = 0.1f,
    ): MotionMatch {
        require(switchPenalty >= 0f) { "switchPenalty must be >= 0" }
        var bestIndex = 0
        var bestCost = Float.MAX_VALUE
        for (index in entries.indices) {
            var cost = costOf(query, index)
            if (currentEntryIndex != null && index != currentEntryIndex) {
                val currentClip = entries[currentEntryIndex].clipName
                if (entries[index].clipName != currentClip) cost += switchPenalty
            }
            if (cost < bestCost) {
                bestCost = cost
                bestIndex = index
            }
        }
        return MotionMatch(bestIndex, entries[bestIndex], bestCost)
    }

    /** Top [count] matches, cheapest first (debug visualisations). */
    public fun queryTop(
        query: MotionFeatures,
        count: Int,
    ): List<MotionMatch> {
        require(count >= 1) { "count must be >= 1" }
        return entries.indices
            .map { MotionMatch(it, entries[it], costOf(query, it)) }
            .sortedBy { it.cost }
            .take(count)
    }

    public companion object {
        /**
         * Builds a database by sampling clips: features come from root
         * velocity (finite difference of root position) and foot bone
         * positions; trajectory points sample the clip's future root motion.
         */
        public fun fromClips(
            clips: List<AnimationClip>,
            skeleton: Skeleton,
            rootBoneIndex: Int = 0,
            footBoneIndices: List<Int> = emptyList(),
            sampleIntervalSeconds: Float = 1f / 30f,
            trajectoryHorizons: List<Float> = listOf(0.33f, 0.66f, 1.0f),
        ): MotionDatabase {
            require(clips.isNotEmpty()) { "need clips to build a motion database" }
            require(sampleIntervalSeconds > 0f) { "sample interval must be > 0" }
            val entries = mutableListOf<MotionDatabaseEntry>()
            for (clip in clips) {
                var time = 0f
                while (time < clip.durationSeconds) {
                    val pose = clip.sample(time)
                    val world = PoseEvaluator.worldTransforms(skeleton, pose)
                    val root = world[rootBoneIndex]
                    val nextPose = clip.sample(time + sampleIntervalSeconds)
                    val nextWorld = PoseEvaluator.worldTransforms(skeleton, nextPose)
                    val velocity =
                        (nextWorld[rootBoneIndex].position - root.position) / sampleIntervalSeconds
                    val trajectoryPositions =
                        trajectoryHorizons.map { horizon ->
                            val future = PoseEvaluator.worldTransforms(skeleton, clip.sample(time + horizon))
                            future[rootBoneIndex].position - root.position
                        }
                    val trajectoryFacings =
                        trajectoryHorizons.map { horizon ->
                            val future = PoseEvaluator.worldTransforms(skeleton, clip.sample(time + horizon))
                            future[rootBoneIndex].rotation.rotate(Vec3.FORWARD)
                        }
                    val footPositions = footBoneIndices.map { world[it].position - root.position }
                    val footVelocities =
                        footBoneIndices.map {
                            (nextWorld[it].position - world[it].position) / sampleIntervalSeconds - velocity
                        }
                    entries +=
                        MotionDatabaseEntry(
                            clipName = clip.name,
                            timeSeconds = time,
                            pose = pose,
                            features =
                                MotionFeatures(
                                    velocity = velocity,
                                    trajectoryPositions = trajectoryPositions,
                                    trajectoryFacings = trajectoryFacings,
                                    footPositions = footPositions,
                                    footVelocities = footVelocities,
                                ),
                        )
                    time += sampleIntervalSeconds
                }
            }
            return MotionDatabase(entries)
        }

        /** Query features from desired velocity and a straight trajectory. */
        public fun queryFeatures(
            desiredVelocity: Vec3,
            desiredFacing: Vec3,
            currentFootPositions: List<Vec3>,
            trajectoryHorizons: List<Float> = listOf(0.33f, 0.66f, 1.0f),
        ): MotionFeatures =
            MotionFeatures(
                velocity = desiredVelocity,
                trajectoryPositions = trajectoryHorizons.map { desiredVelocity * it },
                trajectoryFacings = trajectoryHorizons.map { desiredFacing },
                footPositions = currentFootPositions,
                footVelocities = currentFootPositions.map { Vec3.ZERO },
            )
    }
}

/**
 * Inertialization: when motion matching switches poses, the offset between
 * old and new pose decays exponentially instead of cross-fading two clips,
 * which keeps contacts planted. Applied per bone transform.
 */
public class Inertializer(
    public val halfLifeSeconds: Float = 0.12f,
) {
    init {
        require(halfLifeSeconds > 0f) { "halfLifeSeconds must be > 0" }
    }

    private var positionOffsets: List<Vec3> = emptyList()
    private var rotationOffsets: List<Quat> = emptyList()
    private var elapsed: Float = Float.MAX_VALUE

    /** Captures the offset between the pose being left and the new pose. */
    public fun beginTransition(
        fromPose: Pose,
        toPose: Pose,
    ) {
        require(fromPose.localTransforms.size == toPose.localTransforms.size) { "pose size mismatch" }
        positionOffsets =
            fromPose.localTransforms.zip(toPose.localTransforms).map { (from, to) ->
                from.position - to.position
            }
        rotationOffsets =
            fromPose.localTransforms.zip(toPose.localTransforms).map { (from, to) ->
                (from.rotation * to.rotation.conjugate()).normalized()
            }
        elapsed = 0f
    }

    public val isActive: Boolean get() = elapsed < halfLifeSeconds * 8f && positionOffsets.isNotEmpty()

    /** Applies the decaying offset to [pose] after advancing by [dt]. */
    public fun apply(
        pose: Pose,
        dt: Float,
    ): Pose {
        require(dt >= 0f) { "dt must be >= 0" }
        if (!isActive) return pose
        elapsed += dt
        val decay = decayFactor(elapsed)
        if (decay < 0.001f) return pose
        return Pose(
            pose.localTransforms.mapIndexed { index, transform ->
                val positionOffset = positionOffsets.getOrElse(index) { Vec3.ZERO } * decay
                val rotationOffset = rotationOffsets.getOrElse(index) { Quat.IDENTITY }
                val blendedRotation = Quat.IDENTITY.slerp(rotationOffset, decay)
                Transform(
                    position = transform.position + positionOffset,
                    rotation = (blendedRotation * transform.rotation).normalized(),
                    scale = transform.scale,
                )
            },
        )
    }

    /** Exponential decay: 1 at t=0, 0.5 at one half-life. */
    public fun decayFactor(elapsedSeconds: Float): Float {
        if (elapsedSeconds <= 0f) return 1f
        return Math.pow(0.5, (elapsedSeconds / halfLifeSeconds).toDouble()).toFloat()
    }
}

/** Gait parameters for procedural locomotion. */
public data class GaitParameters(
    /** Steps per second at reference speed. */
    public val stepFrequency: Float = 1.8f,
    public val referenceSpeed: Float = 1.4f,
    public val stepLength: Float = 0.7f,
    public val stepHeight: Float = 0.12f,
    public val hipWidth: Float = 0.18f,
    public val bodyBobAmplitude: Float = 0.03f,
    public val leanFactor: Float = 0.08f,
) {
    init {
        require(stepFrequency > 0f && referenceSpeed > 0f) { "gait frequency/speed must be > 0" }
        require(stepLength > 0f && stepHeight >= 0f && hipWidth > 0f) { "gait dimensions invalid" }
    }
}

/** One foot's state in the gait cycle. */
public data class FootState(
    public val position: Vec3,
    public val isPlanted: Boolean,
    /** 0..1 progress through swing (0 when planted). */
    public val swingProgress: Float,
    public val justLanded: Boolean,
)

/** Full procedural locomotion output for one frame. */
public data class LocomotionPose(
    public val leftFoot: FootState,
    public val rightFoot: FootState,
    public val bodyOffset: Vec3,
    /** Forward lean in radians. */
    public val leanRadians: Float,
    /** Hip sway/roll in radians. */
    public val hipRollRadians: Float,
    public val gaitPhase: Float,
    public val speed: Float,
)

/**
 * Procedural biped locomotion: feet step toward predicted landing spots
 * (velocity * step time ahead of the hips), swing along arcs, plant, and the
 * body bobs/leans with speed. No clips needed; works at any speed/direction
 * including strafing and turning in place.
 */
public class ProceduralLocomotion(
    public val gait: GaitParameters = GaitParameters(),
) {
    private var phase: Float = 0f
    private var leftFootPosition: Vec3? = null
    private var rightFootPosition: Vec3? = null
    private var leftSwingFrom: Vec3 = Vec3.ZERO
    private var leftSwingTo: Vec3 = Vec3.ZERO
    private var rightSwingFrom: Vec3 = Vec3.ZERO
    private var rightSwingTo: Vec3 = Vec3.ZERO
    private var previousLeftPlanted: Boolean = true
    private var previousRightPlanted: Boolean = true

    /**
     * Advances locomotion. [rootPosition]/[rootVelocity] are world space,
     * [facing] is the character forward (unit, XZ), [groundHeightAt] samples
     * terrain height under a point.
     */
    public fun update(
        dt: Float,
        rootPosition: Vec3,
        rootVelocity: Vec3,
        facing: Vec3,
        groundHeightAt: (Vec3) -> Float = { 0f },
    ): LocomotionPose {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite" }
        val forward =
            Vec3(facing.x, 0f, facing.z).let {
                if (it.lengthSquared() > 1e-9f) it.normalized() else Vec3.FORWARD
            }
        val right = Vec3(-forward.z, 0f, forward.x)
        val speed = Vec3(rootVelocity.x, 0f, rootVelocity.z).length()
        val speedFactor = (speed / gait.referenceSpeed).coerceIn(0f, 2.5f)
        val frequency = gait.stepFrequency * max(0.4f, speedFactor)
        val previousPhase = phase
        if (speed > 0.05f) {
            phase = (phase + dt * frequency) % 1f
        }
        val leftHip = rootPosition - right * gait.hipWidth
        val rightHip = rootPosition + right * gait.hipWidth
        if (leftFootPosition == null) {
            leftFootPosition = Vec3(leftHip.x, groundHeightAt(leftHip), leftHip.z)
            rightFootPosition = Vec3(rightHip.x, groundHeightAt(rightHip), rightHip.z)
            leftSwingFrom = leftFootPosition!!
            leftSwingTo = leftFootPosition!!
            rightSwingFrom = rightFootPosition!!
            rightSwingTo = rightFootPosition!!
        }
        // Left foot swings in phase [0, 0.5), right in [0.5, 1).
        val leftSwinging = speed > 0.05f && phase < 0.5f
        val rightSwinging = speed > 0.05f && phase >= 0.5f
        if (leftSwinging && previousLeftPlanted) {
            leftSwingFrom = leftFootPosition!!
            leftSwingTo = predictLanding(leftHip, rootVelocity, frequency, groundHeightAt)
        }
        if (rightSwinging && previousRightPlanted) {
            rightSwingFrom = rightFootPosition!!
            rightSwingTo = predictLanding(rightHip, rootVelocity, frequency, groundHeightAt)
        }
        val leftFoot =
            advanceFoot(
                swinging = leftSwinging,
                swingProgress = if (leftSwinging) phase * 2f else 0f,
                from = leftSwingFrom,
                to = leftSwingTo,
                plantedPosition = leftFootPosition!!,
                wasPlanted = previousLeftPlanted,
                groundHeightAt = groundHeightAt,
            )
        val rightFoot =
            advanceFoot(
                swinging = rightSwinging,
                swingProgress = if (rightSwinging) (phase - 0.5f) * 2f else 0f,
                from = rightSwingFrom,
                to = rightSwingTo,
                plantedPosition = rightFootPosition!!,
                wasPlanted = previousRightPlanted,
                groundHeightAt = groundHeightAt,
            )
        leftFootPosition = leftFoot.position
        rightFootPosition = rightFoot.position
        previousLeftPlanted = leftFoot.isPlanted
        previousRightPlanted = rightFoot.isPlanted
        val bob = abs(sin(phase * 2f * PI_F)) * gait.bodyBobAmplitude * min(1f, speedFactor)
        val lean = gait.leanFactor * speedFactor
        val hipRoll = sin(phase * 2f * PI_F) * 0.05f * min(1f, speedFactor)
        require(previousPhase >= 0f) { "phase invariant" }
        return LocomotionPose(
            leftFoot = leftFoot,
            rightFoot = rightFoot,
            bodyOffset = Vec3(0f, bob, 0f),
            leanRadians = lean,
            hipRollRadians = hipRoll,
            gaitPhase = phase,
            speed = speed,
        )
    }

    private fun predictLanding(
        hip: Vec3,
        velocity: Vec3,
        frequency: Float,
        groundHeightAt: (Vec3) -> Float,
    ): Vec3 {
        // Land where the hip will be in half a step, plus a stride lead.
        val stepTime = 0.5f / frequency
        val predicted = hip + Vec3(velocity.x, 0f, velocity.z) * (stepTime * 1.6f)
        return Vec3(predicted.x, groundHeightAt(predicted), predicted.z)
    }

    private fun advanceFoot(
        swinging: Boolean,
        swingProgress: Float,
        from: Vec3,
        to: Vec3,
        plantedPosition: Vec3,
        wasPlanted: Boolean,
        groundHeightAt: (Vec3) -> Float,
    ): FootState {
        if (!swinging) {
            return FootState(
                position = plantedPosition,
                isPlanted = true,
                swingProgress = 0f,
                justLanded = !wasPlanted,
            )
        }
        val t = swingProgress.coerceIn(0f, 1f)
        val eased = t * t * (3f - 2f * t)
        val base = from.lerp(to, eased)
        val lift = sin(t * PI_F) * gait.stepHeight
        val ground = groundHeightAt(base)
        return FootState(
            position = Vec3(base.x, max(base.y, ground) + lift, base.z),
            isPlanted = false,
            swingProgress = t,
            justLanded = false,
        )
    }

    public fun reset() {
        phase = 0f
        leftFootPosition = null
        rightFootPosition = null
        previousLeftPlanted = true
        previousRightPlanted = true
    }

    public companion object {
        public const val PI_F: Float = 3.141592653589793f
    }
}

/**
 * Runtime motion-matching controller: plays the current database entry
 * forward through its clip, re-queries on an interval (or when the desired
 * trajectory changes sharply), and inertializes pose switches. This is the
 * piece a character controller actually ticks each frame.
 */
public class MotionMatchingController(
    public val database: MotionDatabase,
    public val clips: Map<String, AnimationClip>,
    public val queryIntervalSeconds: Float = 0.1f,
    public val switchPenalty: Float = 0.1f,
) {
    init {
        require(queryIntervalSeconds > 0f) { "queryIntervalSeconds must be > 0" }
        require(clips.isNotEmpty()) { "controller needs clips" }
        for (entry in database.entries) {
            require(entry.clipName in clips) { "database clip ${entry.clipName} not provided" }
        }
    }

    private val inertializer = Inertializer()
    private var currentEntryIndex: Int = 0
    private var clipTimeSeconds: Float = database.entries[0].timeSeconds
    private var timeSinceQuery: Float = Float.MAX_VALUE
    private var lastQueryVelocity: Vec3 = Vec3.ZERO

    public var switchCount: Int = 0
        private set
    public var lastMatchCost: Float = 0f
        private set

    public val currentClipName: String get() = database.entries[currentEntryIndex].clipName
    public val currentTimeSeconds: Float get() = clipTimeSeconds

    /**
     * Advances playback and returns the pose to render. [query] describes
     * where the character wants to go; a re-query happens on the interval
     * or immediately when desired velocity changes by more than
     * [velocityChangeThreshold].
     */
    public fun update(
        dt: Float,
        query: MotionFeatures,
        velocityChangeThreshold: Float = 1.5f,
    ): Pose {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite" }
        timeSinceQuery += dt
        clipTimeSeconds += dt
        val clip = clips.getValue(currentClipName)
        if (clipTimeSeconds >= clip.durationSeconds) {
            clipTimeSeconds %= clip.durationSeconds
            timeSinceQuery = Float.MAX_VALUE
        }
        val velocityChanged = (query.velocity - lastQueryVelocity).length() > velocityChangeThreshold
        if (timeSinceQuery >= queryIntervalSeconds || velocityChanged) {
            timeSinceQuery = 0f
            lastQueryVelocity = query.velocity
            val match = database.query(query, currentEntryIndex, switchPenalty)
            lastMatchCost = match.cost
            if (match.entryIndex != currentEntryIndex) {
                val fromPose = clip.sample(clipTimeSeconds)
                inertializer.beginTransition(fromPose, match.entry.pose)
                currentEntryIndex = match.entryIndex
                clipTimeSeconds = match.entry.timeSeconds
                switchCount++
            }
        }
        val pose = clips.getValue(currentClipName).sample(clipTimeSeconds)
        return inertializer.apply(pose, dt)
    }

    /** Forces the next update to re-query (teleport, knockback, respawn). */
    public fun invalidate() {
        timeSinceQuery = Float.MAX_VALUE
        lastQueryVelocity = Vec3(Float.MAX_VALUE, 0f, 0f)
    }

    public fun reset() {
        currentEntryIndex = 0
        clipTimeSeconds = database.entries[0].timeSeconds
        timeSinceQuery = Float.MAX_VALUE
        switchCount = 0
        lastMatchCost = 0f
    }
}

/** Trajectory prediction helpers shared by controllers and AI. */
public object TrajectoryPrediction {
    /**
     * Future positions under constant velocity with a facing turn rate:
     * integrates heading rotation so turning trajectories curve.
     */
    public fun predict(
        startPosition: Vec3,
        velocity: Vec3,
        facing: Vec3,
        turnRateRadiansPerSecond: Float,
        horizons: List<Float>,
    ): Pair<List<Vec3>, List<Vec3>> {
        require(horizons.isNotEmpty() && horizons.all { it >= 0f }) { "horizons invalid" }
        val positions = mutableListOf<Vec3>()
        val facings = mutableListOf<Vec3>()
        val speed = Vec3(velocity.x, 0f, velocity.z).length()
        for (horizon in horizons) {
            val yaw = turnRateRadiansPerSecond * horizon
            val rotatedFacing = Quat.axisAngle(Vec3.UP, yaw).rotate(facing)
            facings += rotatedFacing
            // Approximate curved path: average heading over the horizon.
            val averageFacing = Quat.axisAngle(Vec3.UP, yaw * 0.5f).rotate(facing)
            val forwardSpeed = velocity.dot(facing)
            val strafeSpeed = velocity.dot(Vec3(-facing.z, 0f, facing.x))
            val right = Vec3(-averageFacing.z, 0f, averageFacing.x)
            positions += startPosition + averageFacing * (forwardSpeed * horizon) + right * (strafeSpeed * horizon)
            require(speed >= 0f) { "speed invariant" }
        }
        return positions to facings
    }

    /** Desired velocity toward a target with arrival slowing. */
    public fun arriveVelocity(
        position: Vec3,
        target: Vec3,
        maxSpeed: Float,
        slowingRadius: Float,
    ): Vec3 {
        require(maxSpeed > 0f && slowingRadius > 0f) { "arrive parameters invalid" }
        val toTarget = target - position
        val distance = toTarget.length()
        if (distance < 1e-6f) return Vec3.ZERO
        val speed = maxSpeed * min(1f, distance / slowingRadius)
        return toTarget.normalized() * speed
    }
}

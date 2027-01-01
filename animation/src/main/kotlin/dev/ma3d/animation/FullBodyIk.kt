package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min

/**
 * Full-body IK layer for the flagship characters:
 *
 * - [FootLocker]: planted-foot locking. When a foot is in stance it is
 *   pinned to its world contact point (position + yaw) and the leg is
 *   solved with two-bone IK, so turns, slopes and speed changes do not
 *   make feet skate. Lock weight blends in/out over the stance edges.
 * - [LookAtChain]: aim distribution across spine/neck/head with per-joint
 *   yaw/pitch limits, so characters look at targets naturally instead of
 *   rotating only the head like an owl.
 * - [ReachIk]: hand reach toward an interactable with pole control and
 *   weight blending, plus spine lean toward out-of-reach targets.
 *
 * Solvers return joint positions / rotations; [IkPoseApplier] writes them
 * into a pose. All deterministic, fixed iteration counts.
 */

public data class FootLockConfig(
    /** Foot height above ground below which stance can start, metres. */
    public val stanceHeight: Float = 0.12f,
    /** Foot speed (character space) below which stance can start, m/s. */
    public val stanceSpeed: Float = 0.6f,
    /** Seconds to blend the lock in/out at stance edges. */
    public val blendSeconds: Float = 0.08f,
    /** Max distance the lock may drag the foot from its animated pose. */
    public val maxLockDistance: Float = 0.45f,
    public val ankleHeight: Float = 0.09f,
) {
    init {
        require(stanceHeight > 0f && stanceSpeed > 0f) { "stance thresholds must be > 0" }
        require(blendSeconds >= 0f && maxLockDistance > 0f) { "lock parameters invalid" }
    }
}

public data class FootLockResult(
    /** IK target for the foot (world space). */
    public val target: Vec3,
    public val targetYaw: Float,
    /** 0 = pure animation, 1 = fully locked to the planted point. */
    public val weight: Float,
    public val planted: Boolean,
)

/**
 * One foot's lock state. Feed it the animated foot position (world), the
 * ground height under it and the character velocity each frame.
 */
public class FootLocker(
    public val config: FootLockConfig = FootLockConfig(),
) {
    private var plantedPosition: Vec3? = null
    private var plantedYaw: Float = 0f
    private var weight: Float = 0f
    private var previousAnimated: Vec3? = null

    public val isPlanted: Boolean get() = plantedPosition != null
    public val lockWeight: Float get() = weight

    public fun reset() {
        plantedPosition = null
        weight = 0f
        previousAnimated = null
    }

    public fun update(
        dt: Float,
        animatedFoot: Vec3,
        animatedYaw: Float,
        groundHeight: Float?,
        characterVelocity: Vec3,
    ): FootLockResult {
        require(dt > 0f) { "dt must be > 0" }
        val previous = previousAnimated
        val footVelocity =
            if (previous != null) (animatedFoot - previous) / dt else Vec3.ZERO
        previousAnimated = animatedFoot
        // Stance is judged in character space: a planted foot moves
        // backward relative to the character at character speed.
        val relativeSpeed = (footVelocity - characterVelocity).length()
        val heightAboveGround =
            if (groundHeight != null) animatedFoot.y - groundHeight else Float.POSITIVE_INFINITY
        val inStance =
            groundHeight != null &&
                heightAboveGround <= config.stanceHeight + config.ankleHeight &&
                relativeSpeed <= config.stanceSpeed + characterVelocity.length()

        if (inStance && plantedPosition == null) {
            plantedPosition =
                Vec3(animatedFoot.x, (groundHeight ?: animatedFoot.y) + config.ankleHeight, animatedFoot.z)
            plantedYaw = animatedYaw
        }
        if (!inStance && heightAboveGround > config.stanceHeight * 2f) {
            plantedPosition = null
        }
        val targetWeight = if (plantedPosition != null && inStance) 1f else 0f
        val blendRate = if (config.blendSeconds > 0f) dt / config.blendSeconds else 1f
        weight += (targetWeight - weight).coerceIn(-blendRate, blendRate)
        weight = weight.coerceIn(0f, 1f)
        if (weight <= 0f) plantedPosition = null

        val planted = plantedPosition
        if (planted == null || weight <= 0f) {
            return FootLockResult(animatedFoot, animatedYaw, 0f, planted = false)
        }
        // Never drag the foot absurdly far from the authored pose: if the
        // character teleported or turned hard, release the lock.
        if (planted.distanceTo(animatedFoot) > config.maxLockDistance + characterVelocity.length() * dt) {
            plantedPosition = null
            weight = 0f
            return FootLockResult(animatedFoot, animatedYaw, 0f, planted = false)
        }
        val blended = animatedFoot.lerp(planted, weight)
        val yawDelta = RootMotionPlayer.wrapAngle(plantedYaw - animatedYaw)
        return FootLockResult(
            target = blended,
            targetYaw = animatedYaw + yawDelta * weight,
            weight = weight,
            planted = true,
        )
    }
}

/**
 * Solves both legs with foot locking and pelvis adjustment: the pelvis
 * drops so the lower planted foot stays reachable, capped so the
 * character does not crouch through the floor on stairs.
 */
public class LegIkSolver(
    public val upperLegLength: Float,
    public val lowerLegLength: Float,
    public val maxPelvisDrop: Float = 0.35f,
    public val maxPelvisRise: Float = 0.15f,
) {
    private val leftLocker = FootLocker()
    private val rightLocker = FootLocker()

    init {
        require(upperLegLength > 0f && lowerLegLength > 0f) { "leg lengths must be > 0" }
    }

    public data class LegResult(
        public val hip: Vec3,
        public val knee: Vec3,
        public val foot: Vec3,
        public val lockWeight: Float,
        public val planted: Boolean,
    )

    public data class Result(
        public val left: LegResult,
        public val right: LegResult,
        /** Vertical pelvis offset to apply before solving (<= 0 = drop). */
        public val pelvisOffsetY: Float,
    )

    @Suppress("LongParameterList") // two legs worth of animated state
    public fun solve(
        dt: Float,
        pelvisPosition: Vec3,
        leftHip: Vec3,
        rightHip: Vec3,
        leftAnimatedFoot: Vec3,
        rightAnimatedFoot: Vec3,
        leftGroundHeight: Float?,
        rightGroundHeight: Float?,
        characterVelocity: Vec3,
        characterForward: Vec3,
    ): Result {
        val leftLock =
            leftLocker.update(dt, leftAnimatedFoot, 0f, leftGroundHeight, characterVelocity)
        val rightLock =
            rightLocker.update(dt, rightAnimatedFoot, 0f, rightGroundHeight, characterVelocity)
        val legLength = upperLegLength + lowerLegLength
        var pelvisOffset = 0f
        for ((hip, lock) in listOf(leftHip to leftLock, rightHip to rightLock)) {
            val reach = hip.distanceTo(lock.target)
            if (reach > legLength) {
                pelvisOffset = min(pelvisOffset, -(reach - legLength))
            }
        }
        pelvisOffset = pelvisOffset.coerceIn(-maxPelvisDrop, maxPelvisRise)
        val offset = Vec3(0f, pelvisOffset, 0f)
        val pole = pelvisPosition + characterForward * 1f + Vec3(0f, -0.2f, 0f)

        fun solveLeg(
            hip: Vec3,
            lock: FootLockResult,
        ): LegResult {
            val adjustedHip = hip + offset
            val solved =
                Ik.twoBone(adjustedHip, lock.target, upperLegLength, lowerLegLength, pole)
            return LegResult(
                hip = adjustedHip,
                knee = solved.middle,
                foot = solved.end,
                lockWeight = lock.weight,
                planted = lock.planted,
            )
        }
        return Result(
            left = solveLeg(leftHip, leftLock),
            right = solveLeg(rightHip, rightLock),
            pelvisOffsetY = pelvisOffset,
        )
    }

    public fun reset() {
        leftLocker.reset()
        rightLocker.reset()
    }
}

/** One joint in a look-at chain with its share and limits. */
public data class LookAtJoint(
    public val name: String,
    /** Fraction of the total aim this joint contributes (normalised). */
    public val weight: Float,
    public val maxYawRadians: Float,
    public val maxPitchRadians: Float,
) {
    init {
        require(weight > 0f) { "joint weight must be > 0" }
        require(maxYawRadians >= 0f && maxPitchRadians >= 0f) { "joint limits must be >= 0" }
    }
}

public data class LookAtResult(
    /** Per-joint (yaw, pitch) in chain order. */
    public val jointAngles: List<Pair<Float, Float>>,
    /** Aim error left over after limits (radians); 0 when fully aimed. */
    public val residualYaw: Float,
    public val residualPitch: Float,
    public val totalYaw: Float,
    public val totalPitch: Float,
)

/**
 * Distributes a look-at aim across a joint chain. Excess beyond a joint's
 * limit redistributes to the remaining joints (water-filling), so the
 * head saturates first and the spine picks up the rest.
 */
public class LookAtChain(
    public val joints: List<LookAtJoint>,
) {
    init {
        require(joints.isNotEmpty()) { "look-at chain needs joints" }
    }

    public fun solve(
        desiredYaw: Float,
        desiredPitch: Float,
        weight: Float = 1f,
    ): LookAtResult {
        val w = weight.coerceIn(0f, 1f)
        val yaws = distribute(desiredYaw * w) { it.maxYawRadians }
        val pitches = distribute(desiredPitch * w) { it.maxPitchRadians }
        val totalYaw = yaws.sum()
        val totalPitch = pitches.sum()
        return LookAtResult(
            jointAngles = yaws.zip(pitches),
            residualYaw = desiredYaw * w - totalYaw,
            residualPitch = desiredPitch * w - totalPitch,
            totalYaw = totalYaw,
            totalPitch = totalPitch,
        )
    }

    private fun distribute(
        total: Float,
        limitOf: (LookAtJoint) -> Float,
    ): List<Float> {
        val result = FloatArray(joints.size)
        var remaining = total
        var active = joints.indices.toMutableSet()
        var guard = 0
        while (abs(remaining) > 1e-7f && active.isNotEmpty() && guard++ < joints.size + 2) {
            val totalWeight = active.sumOf { joints[it].weight.toDouble() }.toFloat()
            if (totalWeight <= 0f) break
            val saturated = mutableListOf<Int>()
            var distributed = 0f
            for (index in active) {
                val share = remaining * joints[index].weight / totalWeight
                val limit = limitOf(joints[index])
                val current = result[index]
                val clamped = (current + share).coerceIn(-limit, limit)
                distributed += clamped - current
                result[index] = clamped
                if (abs(clamped) >= limit - 1e-7f) saturated.add(index)
            }
            remaining -= distributed
            if (saturated.isEmpty()) break
            active.removeAll(saturated.toSet())
        }
        return result.toList()
    }

    /** Aim angles from an eye position toward a target, character-relative. */
    public fun aimAngles(
        eyePosition: Vec3,
        target: Vec3,
        characterYaw: Float,
    ): Pair<Float, Float> {
        val toTarget = target - eyePosition
        if (toTarget.lengthSquared() < 1e-12f) return 0f to 0f
        val worldYaw = atan2(-toTarget.x, -toTarget.z)
        val horizontal = kotlin.math.sqrt(toTarget.x * toTarget.x + toTarget.z * toTarget.z)
        val pitch = atan2(toTarget.y, max(horizontal, 1e-6f))
        return RootMotionPlayer.wrapAngle(worldYaw - characterYaw) to pitch
    }

    public companion object {
        /** Spine/chest/neck/head chain with human-like limits. */
        public fun humanoid(): LookAtChain =
            LookAtChain(
                listOf(
                    LookAtJoint("spine", 0.25f, 0.35f, 0.25f),
                    LookAtJoint("chest", 0.3f, 0.4f, 0.3f),
                    LookAtJoint("neck", 0.2f, 0.5f, 0.4f),
                    LookAtJoint("head", 0.25f, 0.7f, 0.55f),
                ),
            )
    }
}

/**
 * Hand reach IK with spine lean: when the target is beyond arm reach the
 * spine leans toward it (up to [maxLeanRadians]) instead of the arm
 * stretching like rubber.
 */
public class ReachIk(
    public val upperArmLength: Float,
    public val forearmLength: Float,
    public val maxLeanRadians: Float = 0.45f,
    public val spineLength: Float = 0.5f,
) {
    init {
        require(upperArmLength > 0f && forearmLength > 0f) { "arm lengths must be > 0" }
        require(maxLeanRadians >= 0f && spineLength > 0f) { "lean parameters invalid" }
    }

    public data class Result(
        public val shoulder: Vec3,
        public val elbow: Vec3,
        public val hand: Vec3,
        /** Spine lean applied, radians toward the target. */
        public val leanRadians: Float,
        public val reached: Boolean,
        /** Distance still missing after lean (0 when reached). */
        public val shortfall: Float,
    )

    public fun solve(
        shoulder: Vec3,
        target: Vec3,
        pole: Vec3,
        weight: Float = 1f,
        animatedHand: Vec3 = target,
    ): Result {
        val armReach = upperArmLength + forearmLength
        val toTarget = target - shoulder
        val distance = toTarget.length()
        var lean = 0f
        var effectiveShoulder = shoulder
        if (distance > armReach && distance > 1e-9f) {
            val needed = distance - armReach
            lean = min(maxLeanRadians, needed / spineLength)
            val direction = toTarget / distance
            effectiveShoulder = shoulder + direction * (spineLength * kotlin.math.sin(lean))
        }
        val blendedTarget = animatedHand.lerp(target, weight.coerceIn(0f, 1f))
        val solved =
            Ik.twoBone(effectiveShoulder, blendedTarget, upperArmLength, forearmLength, pole)
        val shortfall = max(0f, blendedTarget.distanceTo(solved.end))
        return Result(
            shoulder = effectiveShoulder,
            elbow = solved.middle,
            hand = solved.end,
            leanRadians = lean,
            reached = shortfall < 0.01f,
            shortfall = shortfall,
        )
    }
}

/**
 * Applies look-at joint angles to a pose: rotates each named bone by its
 * (yaw, pitch) in character space, blended by [weight]. Bones not in the
 * chain are untouched.
 */
public object LookAtPoseApplier {
    public fun apply(
        skeleton: Skeleton,
        pose: Pose,
        chain: LookAtChain,
        result: LookAtResult,
    ): Pose {
        val locals = pose.localTransforms.toMutableList()
        for ((index, joint) in chain.joints.withIndex()) {
            val boneIndex = skeleton.indexOf(joint.name)
            if (boneIndex < 0) continue
            val (yaw, pitch) = result.jointAngles[index]
            if (abs(yaw) < 1e-7f && abs(pitch) < 1e-7f) continue
            val aimRotation =
                (
                    Quat.axisAngle(Vec3.UP, yaw) *
                        Quat.axisAngle(Vec3.UNIT_X, -pitch)
                ).normalized()
            val old = locals[boneIndex]
            locals[boneIndex] =
                Transform(old.position, (aimRotation * old.rotation).normalized(), old.scale)
        }
        return Pose(locals)
    }
}

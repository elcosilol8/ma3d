package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Inverse kinematics: analytic two-bone IK, FABRIK chains, CCD, look-at and
 * foot placement helpers.
 *
 * Solvers operate on joint positions (world space) and return solved
 * positions; converting back to bone rotations is [IkPoseApplier]'s job.
 * All solvers are deterministic with fixed iteration counts.
 */

public data class TwoBoneIkResult(
    public val root: Vec3,
    public val middle: Vec3,
    public val end: Vec3,
    /** True when the target was reachable without stretching. */
    public val reached: Boolean,
)

public object Ik {
    /**
     * Analytic two-bone IK (law of cosines). [pole] hints the bend plane;
     * the middle joint is placed on the pole side. When the target is out
     * of reach the chain stretches toward it ([TwoBoneIkResult.reached]
     * false); when too close it folds to minimum distance.
     */
    public fun twoBone(
        root: Vec3,
        target: Vec3,
        upperLength: Float,
        lowerLength: Float,
        pole: Vec3,
    ): TwoBoneIkResult {
        require(upperLength > 0f && lowerLength > 0f) { "bone lengths must be > 0" }
        require(root.isFinite() && target.isFinite() && pole.isFinite()) {
            "positions must be finite"
        }
        val toTarget = target - root
        val distance = toTarget.length()
        val maxReach = upperLength + lowerLength
        val minReach = abs(upperLength - lowerLength) + 1e-6f
        val clampedDistance = distance.coerceIn(minReach, maxReach - 1e-6f)
        val direction = if (distance > 1e-9f) toTarget / distance else Vec3.FORWARD
        val end = root + direction * clampedDistance
        // Distance from root to the middle joint projected on the axis.
        val projection =
            (
                upperLength * upperLength - lowerLength * lowerLength +
                    clampedDistance * clampedDistance
            ) / (2f * clampedDistance)
        val heightSquared = upperLength * upperLength - projection * projection
        val height = if (heightSquared > 0f) sqrt(heightSquared) else 0f
        // Bend direction: pole projected perpendicular to the axis.
        var bend = pole - root
        bend -= direction * bend.dot(direction)
        val bendDirection =
            if (bend.lengthSquared() > 1e-12f) {
                bend.normalized()
            } else {
                perpendicular(direction)
            }
        val middle = root + direction * projection + bendDirection * height
        return TwoBoneIkResult(
            root = root,
            middle = middle,
            end = end,
            reached = distance <= maxReach && distance >= minReach,
        )
    }

    /** A deterministic unit vector perpendicular to [direction]. */
    public fun perpendicular(direction: Vec3): Vec3 {
        val helper = if (abs(direction.y) < 0.9f) Vec3.UNIT_Y else Vec3.UNIT_X
        return direction.cross(helper).normalized()
    }

    /**
     * FABRIK: iteratively reaches forward/backward until the end effector
     * is within [tolerance] of the target or iterations run out. Joint
     * segment lengths are preserved exactly. Input positions are the chain
     * from root to end; the root stays fixed.
     */
    public fun fabrik(
        joints: List<Vec3>,
        target: Vec3,
        maxIterations: Int = 20,
        tolerance: Float = 0.001f,
    ): List<Vec3> {
        require(joints.size >= 2) { "FABRIK needs at least 2 joints" }
        require(maxIterations > 0) { "maxIterations must be > 0" }
        require(tolerance > 0f) { "tolerance must be > 0" }
        val positions = joints.toMutableList()
        val lengths =
            (1 until joints.size).map {
                joints[it - 1].distanceTo(joints[it])
            }
        require(lengths.all { it > 0f }) { "chain segments must have positive length" }
        val totalLength = lengths.sum()
        val root = positions.first()
        if (root.distanceTo(target) > totalLength) {
            // Unreachable: stretch straight toward the target.
            val direction = (target - root).normalized()
            var cursor = root
            for (i in 1 until positions.size) {
                cursor += direction * lengths[i - 1]
                positions[i] = cursor
            }
            return positions
        }
        repeat(maxIterations) {
            if (positions.last().distanceTo(target) <= tolerance) {
                return positions
            }
            // Backward: place end at target, walk to root.
            positions[positions.lastIndex] = target
            for (i in positions.lastIndex - 1 downTo 0) {
                val direction = (positions[i] - positions[i + 1])
                val dir =
                    if (direction.lengthSquared() > 1e-12f) {
                        direction.normalized()
                    } else {
                        Vec3.FORWARD
                    }
                positions[i] = positions[i + 1] + dir * lengths[i]
            }
            // Forward: restore root, walk to end.
            positions[0] = root
            for (i in 1 until positions.size) {
                val direction = (positions[i] - positions[i - 1])
                val dir =
                    if (direction.lengthSquared() > 1e-12f) {
                        direction.normalized()
                    } else {
                        Vec3.FORWARD
                    }
                positions[i] = positions[i - 1] + dir * lengths[i - 1]
            }
        }
        return positions
    }

    /**
     * Cyclic coordinate descent: rotates each joint (from end-1 to root)
     * to aim the end effector at the target. Works on positions; segment
     * lengths preserved. Slower to converge than FABRIK but handles joint
     * limits naturally in rotation space (not modelled here).
     */
    public fun ccd(
        joints: List<Vec3>,
        target: Vec3,
        maxIterations: Int = 30,
        tolerance: Float = 0.001f,
    ): List<Vec3> {
        require(joints.size >= 2) { "CCD needs at least 2 joints" }
        val positions = joints.toMutableList()
        repeat(maxIterations) {
            if (positions.last().distanceTo(target) <= tolerance) {
                return positions
            }
            for (i in positions.lastIndex - 1 downTo 0) {
                val toEnd = positions.last() - positions[i]
                val toTarget = target - positions[i]
                if (toEnd.lengthSquared() < 1e-12f || toTarget.lengthSquared() < 1e-12f) {
                    continue
                }
                val rotation = rotationBetween(toEnd.normalized(), toTarget.normalized())
                for (j in i + 1 until positions.size) {
                    positions[j] = positions[i] +
                        rotation.rotate(positions[j] - positions[i])
                }
            }
        }
        return positions
    }

    /** Shortest-arc quaternion rotating unit [from] to unit [to]. */
    public fun rotationBetween(
        from: Vec3,
        to: Vec3,
    ): Quat {
        val dot = from.dot(to).coerceIn(-1f, 1f)
        if (dot > 0.999999f) return Quat.IDENTITY
        if (dot < -0.999999f) {
            val axis = perpendicular(from)
            return Quat.axisAngle(axis, PI_F)
        }
        val axis = from.cross(to)
        val w = 1f + dot
        return Quat(axis.x, axis.y, axis.z, w).normalized()
    }

    /** Angle between two vectors in radians. */
    public fun angleBetween(
        a: Vec3,
        b: Vec3,
    ): Float {
        val la = a.length()
        val lb = b.length()
        if (la < 1e-12f || lb < 1e-12f) return 0f
        return acos((a.dot(b) / (la * lb)).coerceIn(-1f, 1f))
    }

    /**
     * Look-at rotation: orients [forwardAxis] of the object toward [target]
     * with world up as reference, clamped to [maxAngle] from [currentForward]
     * when provided (head/neck limits).
     */
    public fun lookAt(
        eye: Vec3,
        target: Vec3,
        up: Vec3 = Vec3.UP,
        currentForward: Vec3? = null,
        maxAngle: Float = Float.MAX_VALUE,
    ): Quat {
        var direction = target - eye
        if (direction.lengthSquared() < 1e-12f) return Quat.IDENTITY
        direction = direction.normalized()
        if (currentForward != null && maxAngle < PI_F) {
            val angle = angleBetween(currentForward.normalized(), direction)
            if (angle > maxAngle) {
                val rotation = rotationBetween(currentForward.normalized(), direction)
                val axisAngle = quatAxisAngle(rotation)
                val clamped = Quat.axisAngle(axisAngle.first, maxAngle)
                direction = clamped.rotate(currentForward.normalized())
            }
        }
        // Build rotation taking -Z (Ma3d forward) to direction.
        val base = rotationBetween(Vec3.FORWARD, direction)
        // Roll correction so local up stays near world up.
        val currentUp = base.rotate(Vec3.UP)
        val desiredUp = (up - direction * up.dot(direction))
        if (desiredUp.lengthSquared() < 1e-12f) return base
        val desiredUpNorm = desiredUp.normalized()
        val rollAngle = signedAngle(currentUp, desiredUpNorm, direction)
        val roll = Quat.axisAngle(direction, rollAngle)
        return (roll * base).normalized()
    }

    /** Signed angle from [from] to [to] about [axis]. */
    public fun signedAngle(
        from: Vec3,
        to: Vec3,
        axis: Vec3,
    ): Float {
        val sin = axis.normalized().dot(from.normalized().cross(to.normalized()))
        val cos = from.normalized().dot(to.normalized()).coerceIn(-1f, 1f)
        return kotlin.math.atan2(sin, cos)
    }

    /** Decomposes a quaternion into (axis, angle in [0, pi]). */
    public fun quatAxisAngle(quaternion: Quat): Pair<Vec3, Float> {
        var q = quaternion.normalized()
        if (q.w < 0f) q = Quat(-q.x, -q.y, -q.z, -q.w)
        val angle = 2f * acos(q.w.coerceIn(-1f, 1f))
        val s = sqrt(maxOf(0f, 1f - q.w * q.w))
        val axis = if (s < 1e-6f) Vec3.UNIT_X else Vec3(q.x / s, q.y / s, q.z / s)
        return axis to angle
    }

    private const val PI_F: Float = 3.141592653589793f
}

/**
 * Applies IK results to a [Pose]: rotates bones so their world positions
 * match solved joint positions. The chain is given as bone indices from
 * root to end; each bone's local rotation is adjusted by the world-space
 * rotation that aims it at the next solved joint.
 */
public object IkPoseApplier {
    /**
     * Returns a new pose with the chain aimed at [solvedPositions]
     * (same length as [chainBoneIndices]). Bones outside the chain are
     * untouched. Assumes unit scale along the chain.
     */
    public fun applyChain(
        skeleton: Skeleton,
        pose: Pose,
        chainBoneIndices: List<Int>,
        solvedPositions: List<Vec3>,
    ): Pose {
        require(chainBoneIndices.size == solvedPositions.size) {
            "chain/solved size mismatch"
        }
        require(chainBoneIndices.size >= 2) { "chain needs at least 2 bones" }
        val locals = pose.localTransforms.toMutableList()
        for (chainIndex in 0 until chainBoneIndices.lastIndex) {
            val boneIndex = chainBoneIndices[chainIndex]
            val childIndex = chainBoneIndices[chainIndex + 1]
            // Recompute world transforms with current locals each step so
            // parent adjustments propagate.
            val world = PoseEvaluator.worldTransforms(skeleton, Pose(locals))
            val boneWorld = world[boneIndex]
            val childWorld = world[childIndex]
            val currentDirection = childWorld.position - boneWorld.position
            val desiredDirection = solvedPositions[chainIndex + 1] - boneWorld.position
            if (currentDirection.lengthSquared() < 1e-12f ||
                desiredDirection.lengthSquared() < 1e-12f
            ) {
                continue
            }
            val worldRotation =
                Ik.rotationBetween(
                    currentDirection.normalized(),
                    desiredDirection.normalized(),
                )
            val newWorldRotation = (worldRotation * boneWorld.rotation).normalized()
            val parentIndex = skeleton.bones[boneIndex].parentIndex
            val parentWorldRotation =
                if (parentIndex < 0) {
                    Quat.IDENTITY
                } else {
                    world[parentIndex].rotation
                }
            val newLocalRotation =
                (parentWorldRotation.conjugate() * newWorldRotation).normalized()
            val old = locals[boneIndex]
            locals[boneIndex] =
                dev.ma3d.math.Transform(
                    old.position,
                    newLocalRotation,
                    old.scale,
                )
        }
        return Pose(locals)
    }
}

/** Foot placement: adjusts a foot target to ground height with ankle offset. */
public object FootPlacement {
    public data class Result(
        public val footTarget: Vec3,
        public val pelvisOffsetY: Float,
        public val grounded: Boolean,
    )

    /**
     * Given animated foot position and sampled ground height under it,
     * returns the IK foot target (ground + ankle height) and how much the
     * pelvis should drop so both feet can reach. [maxPelvisDrop] clamps.
     */
    public fun place(
        animatedFoot: Vec3,
        groundHeight: Float?,
        ankleHeight: Float = 0.1f,
        maxPelvisDrop: Float = 0.4f,
    ): Result {
        require(ankleHeight >= 0f && maxPelvisDrop >= 0f) { "invalid foot parameters" }
        if (groundHeight == null) {
            return Result(animatedFoot, 0f, grounded = false)
        }
        val targetY = groundHeight + ankleHeight
        val drop = (animatedFoot.y - targetY).coerceIn(0f, maxPelvisDrop)
        return Result(
            footTarget = Vec3(animatedFoot.x, targetY, animatedFoot.z),
            pelvisOffsetY = -drop,
            grounded = true,
        )
    }

    /** Pelvis offset satisfying two feet (the lower requirement wins). */
    public fun pelvisOffsetForPair(
        left: Result,
        right: Result,
    ): Float = minOf(left.pelvisOffsetY, right.pelvisOffsetY)
}

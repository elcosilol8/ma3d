package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// Secondary motion: the life on top of the keyframed pose.
//
// Hair, tails, capes and antennae are verlet chains pinned to animated
// bones; soft-tissue jiggle is a critically-tunable spring-damper chasing
// the animated target; breathing and idle micro-motion are layered sine
// oscillators with per-character phase; hit reactions are decaying
// directional impulses applied additively to the spine. All of it is
// simulated at the fixed animation step with seeded phases, so replays and
// rollback reproduce the same sway -- secondary motion is part of the
// deterministic presentation, not decoration that desyncs.

/** Tuning for one verlet chain (hair strand, tail, cape column). */
public data class VerletChainConfig(
    public val segmentLength: Float = 0.12f,
    /** Velocity retention per step in [0,1]; lower = more drag. */
    public val damping: Float = 0.92f,
    public val gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    /** Stiffness pulling particles toward their animated rest positions. */
    public val shapeStiffness: Float = 0.1f,
    public val constraintIterations: Int = 3,
    /** Wind acceleration applied to every particle. */
    public val wind: Vec3 = Vec3.ZERO,
) {
    init {
        require(segmentLength > 0f) { "segmentLength must be positive" }
        require(damping in 0f..1f) { "damping must be in [0,1]" }
        require(shapeStiffness in 0f..1f) { "shapeStiffness must be in [0,1]" }
        require(constraintIterations >= 1) { "constraintIterations must be >= 1" }
    }
}

/**
 * Verlet particle chain pinned at its root to an animated anchor. Rest
 * positions (the authored pose) act as shape-matching targets so the chain
 * follows the animation when calm and lags/swings when the character moves.
 * Sphere colliders keep it out of the body.
 */
public class VerletChain(
    public val particleCount: Int,
    public val config: VerletChainConfig = VerletChainConfig(),
    initialRoot: Vec3 = Vec3.ZERO,
    initialDirection: Vec3 = Vec3(0f, -1f, 0f),
) {
    private val positions: MutableList<Vec3> = mutableListOf()
    private val previous: MutableList<Vec3> = mutableListOf()
    private val restOffsets: MutableList<Vec3> = mutableListOf()
    private val colliders: MutableList<Pair<Vec3, Float>> = mutableListOf()

    init {
        require(particleCount >= 2) { "chain needs at least 2 particles" }
        val direction =
            if (initialDirection.lengthSquared() > 0f) {
                initialDirection.normalized()
            } else {
                Vec3(0f, -1f, 0f)
            }
        for (i in 0 until particleCount) {
            val position = initialRoot + direction * (config.segmentLength * i)
            positions.add(position)
            previous.add(position)
            restOffsets.add(direction * (config.segmentLength * i))
        }
    }

    public fun particlePositions(): List<Vec3> = positions.toList()

    public fun tipPosition(): Vec3 = positions.last()

    public fun addSphereCollider(
        center: Vec3,
        radius: Float,
    ) {
        require(center.isFinite() && radius > 0f) { "invalid collider" }
        colliders.add(center to radius)
    }

    public fun clearColliders() {
        colliders.clear()
    }

    /** Sets authored rest offsets (from the bind pose), root-relative. */
    public fun setRestOffsets(offsets: List<Vec3>) {
        require(offsets.size == particleCount) { "rest offset count mismatch" }
        for (i in offsets.indices) restOffsets[i] = offsets[i]
    }

    /** Teleports the whole chain (respawn, cutscene cut) with no velocity. */
    public fun reset(root: Vec3) {
        for (i in 0 until particleCount) {
            positions[i] = root + restOffsets[i]
            previous[i] = positions[i]
        }
    }

    /**
     * Advances the chain. [anchor] is the animated root position this step;
     * [anchorRotation] orients the rest shape. Fixed dt required for
     * determinism; substep internally when dt is large.
     */
    public fun step(
        dt: Float,
        anchor: Vec3,
        anchorRotation: Quat = Quat.IDENTITY,
    ) {
        require(dt.isFinite() && dt > 0f) { "dt must be positive" }
        val substeps = max(1, (dt / MAX_SUBSTEP).toInt() + 1)
        val h = dt / substeps
        repeat(substeps) {
            integrate(h, anchor, anchorRotation)
        }
    }

    private fun integrate(
        h: Float,
        anchor: Vec3,
        anchorRotation: Quat,
    ) {
        positions[0] = anchor
        previous[0] = anchor
        val acceleration = config.gravity + config.wind
        for (i in 1 until particleCount) {
            val velocity = (positions[i] - previous[i]) * config.damping
            previous[i] = positions[i]
            positions[i] += velocity + acceleration * (h * h)
            // Shape matching toward the animated rest pose.
            val restPosition = anchor + anchorRotation.rotate(restOffsets[i])
            positions[i] = positions[i].lerp(restPosition, config.shapeStiffness)
        }
        repeat(config.constraintIterations) {
            positions[0] = anchor
            for (i in 0 until particleCount - 1) {
                val offset = positions[i + 1] - positions[i]
                val distance = offset.length()
                if (distance < 1e-9f) continue
                val correction = offset * ((distance - config.segmentLength) / distance)
                if (i == 0) {
                    positions[i + 1] -= correction
                } else {
                    positions[i] += correction * 0.5f
                    positions[i + 1] -= correction * 0.5f
                }
            }
            for (i in 1 until particleCount) {
                for ((center, radius) in colliders) {
                    val offset = positions[i] - center
                    val distance = offset.length()
                    if (distance < radius && distance > 1e-9f) {
                        positions[i] = center + offset * (radius / distance)
                    }
                }
            }
        }
    }

    /** Total chain length (should stay near (n-1) * segmentLength). */
    public fun currentLength(): Float {
        var total = 0f
        for (i in 0 until particleCount - 1) {
            total += positions[i].distanceTo(positions[i + 1])
        }
        return total
    }

    /** Mean particle speed estimate from verlet displacement. */
    public fun meanSpeed(dt: Float): Float {
        require(dt > 0f) { "dt must be positive" }
        var total = 0f
        for (i in 1 until particleCount) {
            total += positions[i].distanceTo(previous[i]) / dt
        }
        return total / (particleCount - 1)
    }

    private companion object {
        const val MAX_SUBSTEP: Float = 1f / 120f
    }
}

/**
 * Spring-damper jiggle for a single point chasing an animated target
 * (soft tissue, backpack, antenna tip). Semi-implicit integration with
 * substeps keeps stiff springs stable at animation rates.
 */
public class JiggleSpring(
    public val stiffness: Float = 120f,
    public val dampingRatio: Float = 0.25f,
    public val mass: Float = 1f,
    initialPosition: Vec3 = Vec3.ZERO,
) {
    public var position: Vec3 = initialPosition
        private set

    public var velocity: Vec3 = Vec3.ZERO
        private set

    init {
        require(stiffness > 0f && mass > 0f) { "stiffness/mass must be positive" }
        require(dampingRatio >= 0f) { "dampingRatio must be >= 0" }
    }

    /** Critical damping coefficient c = 2 * sqrt(k * m). */
    public fun criticalDamping(): Float = 2f * sqrt(stiffness * mass)

    public fun dampingCoefficient(): Float = dampingRatio * criticalDamping()

    /** Natural frequency in Hz. */
    public fun naturalFrequencyHz(): Float = sqrt(stiffness / mass) / TAU

    public fun step(
        dt: Float,
        target: Vec3,
        externalAcceleration: Vec3 = Vec3.ZERO,
    ): Vec3 {
        require(dt > 0f) { "dt must be positive" }
        val substeps = max(1, (dt / MAX_SUBSTEP).toInt() + 1)
        val h = dt / substeps
        repeat(substeps) {
            val springForce = (target - position) * stiffness
            val dampingForce = velocity * -dampingCoefficient()
            val acceleration = (springForce + dampingForce) / mass + externalAcceleration
            velocity += acceleration * h
            position += velocity * h
        }
        return position
    }

    /** Instantaneous velocity kick (impact, landing). */
    public fun impulse(deltaVelocity: Vec3) {
        require(deltaVelocity.isFinite()) { "impulse must be finite" }
        velocity += deltaVelocity
    }

    public fun reset(position: Vec3) {
        this.position = position
        velocity = Vec3.ZERO
    }

    /** Displacement from target (how much jiggle is visible). */
    public fun offsetFrom(target: Vec3): Vec3 = position - target

    private companion object {
        const val TAU: Float = 6.283185307179586f
        const val MAX_SUBSTEP: Float = 1f / 240f
    }
}

/**
 * Breathing and idle micro-motion: layered oscillators producing small
 * additive offsets for chest, shoulders and head. Phase is seeded per
 * character so a crowd does not breathe in unison; rate/depth scale with
 * exertion (sprint recovery breathing is faster and deeper).
 */
public class IdleMotion(
    seed: Long,
    public val baseBreathRateHz: Float = 0.22f,
) {
    private val phaseOffset: Float
    private val swayPhaseOffset: Float
    private var timeSeconds: Float = 0f

    /** 0 = rested, 1 = exhausted; drives breath rate and depth. */
    public var exertion: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    init {
        require(baseBreathRateHz > 0f) { "breath rate must be positive" }
        // SplitMix64 hash of the seed for stable per-character phases.
        var z = seed + GOLDEN
        z = (z xor (z ushr 30)) * MIX_A
        z = (z xor (z ushr 27)) * MIX_B
        z = z xor (z ushr 31)
        phaseOffset = ((z ushr 40).toFloat() / (1 shl 24).toFloat()) * TAU
        swayPhaseOffset = phaseOffset * 1.7f
    }

    public fun advance(dt: Float) {
        require(dt >= 0f) { "dt must be >= 0" }
        timeSeconds += dt
    }

    public fun breathRateHz(): Float = baseBreathRateHz * (1f + exertion * 2.5f)

    /** Chest rise in metres (positive = inhale). */
    public fun chestOffset(amplitude: Float = 0.012f): Float {
        val depth = amplitude * (1f + exertion * 1.5f)
        val phase = timeSeconds * breathRateHz() * TAU + phaseOffset
        // Inhale is quicker than exhale: warp the sine.
        val raw = sin(phase)
        val shaped = if (raw > 0f) raw else raw * 0.7f
        return shaped * depth
    }

    /** Shoulder rise follows breath with a slight lag. */
    public fun shoulderOffset(amplitude: Float = 0.008f): Float {
        val phase = timeSeconds * breathRateHz() * TAU + phaseOffset - 0.4f
        return max(0f, sin(phase)) * amplitude * (1f + exertion)
    }

    /** Slow weight-shift sway in metres (lateral). */
    public fun swayOffset(amplitude: Float = 0.01f): Float = sin(timeSeconds * 0.11f * TAU + swayPhaseOffset) * amplitude

    /** Head micro-rotation (yaw, pitch) in radians. */
    public fun headMicroRotation(): Pair<Float, Float> {
        val yaw = sin(timeSeconds * 0.07f * TAU + swayPhaseOffset * 2f) * 0.02f
        val pitch = sin(timeSeconds * breathRateHz() * TAU + phaseOffset) * 0.008f
        return yaw to pitch
    }

    /**
     * Applies idle offsets to a pose: chest/shoulder bones translate up by
     * the breath amount, head bone gets micro-rotation. Bone indices are
     * caller-resolved (-1 skips that channel).
     */
    public fun applyToPose(
        pose: Pose,
        chestBone: Int = -1,
        headBone: Int = -1,
        rootBone: Int = -1,
    ): Pose {
        val transforms = pose.localTransforms.toMutableList()
        if (chestBone in transforms.indices) {
            val transform = transforms[chestBone]
            transforms[chestBone] =
                transform.copy(
                    position = transform.position + Vec3(0f, chestOffset(), 0f),
                )
        }
        if (rootBone in transforms.indices) {
            val transform = transforms[rootBone]
            transforms[rootBone] =
                transform.copy(
                    position = transform.position + Vec3(swayOffset(), 0f, 0f),
                )
        }
        if (headBone in transforms.indices) {
            val (yaw, pitch) = headMicroRotation()
            val transform = transforms[headBone]
            val micro =
                Quat.axisAngle(Vec3.UP, yaw) *
                    Quat.axisAngle(Vec3.UNIT_X, pitch)
            transforms[headBone] =
                transform.copy(rotation = (transform.rotation * micro).normalized())
        }
        return Pose(transforms)
    }

    private companion object {
        const val TAU: Float = 6.283185307179586f
        const val GOLDEN: Long = -7046029254386353131L
        const val MIX_A: Long = -4658895280553007687L
        const val MIX_B: Long = -7723592293110705685L
    }
}

/**
 * Directional hit reaction: an impulse bends the spine away from the hit,
 * then a damped spring brings it back. Stacks additively with locomotion;
 * repeated hits accumulate up to a cap so the character never folds in half.
 */
public class HitReaction(
    public val maxBendRadians: Float = 0.6f,
    public val recoveryRate: Float = 6f,
    public val oscillationHz: Float = 2.5f,
) {
    private var bendAxis: Vec3 = Vec3.UNIT_X
    private var amplitude: Float = 0f
    private var timeSinceHit: Float = Float.POSITIVE_INFINITY

    init {
        require(maxBendRadians > 0f && recoveryRate > 0f && oscillationHz > 0f) {
            "hit reaction parameters must be positive"
        }
    }

    public val isActive: Boolean
        get() = amplitude > 0.001f

    /**
     * Registers a hit from [hitDirectionWorld] (direction of travel of the
     * blow) with [strength] in [0, 1+]. The spine bends away from the blow:
     * rotation axis is up x direction.
     */
    public fun registerHit(
        hitDirectionWorld: Vec3,
        strength: Float,
        characterYaw: Float = 0f,
    ) {
        require(strength >= 0f) { "strength must be >= 0" }
        val horizontal = Vec3(hitDirectionWorld.x, 0f, hitDirectionWorld.z)
        if (horizontal.lengthSquared() < 1e-9f) return
        val direction = horizontal.normalized()
        // Convert to character-local space so the bend composes with the pose.
        val localDirection = Quat.axisAngle(Vec3.UP, -characterYaw).rotate(direction)
        bendAxis = Vec3.UP.cross(localDirection).normalized()
        amplitude = min(maxBendRadians, amplitude + strength * maxBendRadians)
        timeSinceHit = 0f
    }

    public fun advance(dt: Float) {
        require(dt >= 0f) { "dt must be >= 0" }
        timeSinceHit += dt
        amplitude *= exp(-recoveryRate * dt)
        if (amplitude < 0.0005f) amplitude = 0f
    }

    /** Current spine bend angle in radians (signed oscillation). */
    public fun currentBend(): Float {
        if (!isActive) return 0f
        return amplitude * cos(timeSinceHit * oscillationHz * TAU) *
            exp(-recoveryRate * 0.35f * timeSinceHit)
    }

    /** Additive spine rotation for the current reaction state. */
    public fun spineRotation(): Quat {
        val bend = currentBend()
        if (abs(bend) < 1e-6f) return Quat.IDENTITY
        return Quat.axisAngle(bendAxis, bend)
    }

    /**
     * Applies the reaction across spine bones with increasing weight up the
     * chain (hips barely move, chest takes most of the bend).
     */
    public fun applyToPose(
        pose: Pose,
        spineBones: List<Int>,
    ): Pose {
        if (!isActive || spineBones.isEmpty()) return pose
        val transforms = pose.localTransforms.toMutableList()
        spineBones.forEachIndexed { index, bone ->
            if (bone !in transforms.indices) return@forEachIndexed
            val weight = (index + 1).toFloat() / spineBones.size
            val rotation = Quat.axisAngle(bendAxis, currentBend() * weight)
            val transform = transforms[bone]
            transforms[bone] =
                transform.copy(rotation = (rotation * transform.rotation).normalized())
        }
        return Pose(transforms)
    }

    public fun clear() {
        amplitude = 0f
        timeSinceHit = Float.POSITIVE_INFINITY
    }

    private companion object {
        const val TAU: Float = 6.283185307179586f
    }
}

/** Helpers composing secondary motion onto poses. */
public object SecondaryMotionPose {
    /**
     * Orients a bone so its +Y axis points from [from] to [to] (chain
     * particle to next particle), preserving roll from [referenceRotation]
     * as much as possible. Used to skin verlet chains.
     */
    public fun orientBoneY(
        from: Vec3,
        to: Vec3,
        referenceRotation: Quat,
    ): Quat {
        val direction = to - from
        if (direction.lengthSquared() < 1e-12f) return referenceRotation
        val target = direction.normalized()
        val current = referenceRotation.rotate(Vec3.UP)
        val axis = current.cross(target)
        val axisLength = axis.length()
        val dot = current.dot(target).coerceIn(-1f, 1f)
        if (axisLength < 1e-9f) {
            return if (dot > 0f) {
                referenceRotation
            } else {
                (Quat.axisAngle(Vec3.UNIT_X, PI) * referenceRotation).normalized()
            }
        }
        val angle = kotlin.math.acos(dot)
        val swing = Quat.axisAngle(axis / axisLength, angle)
        return (swing * referenceRotation).normalized()
    }

    /** Builds local transforms for chain bones from particle positions. */
    public fun chainTransforms(
        positions: List<Vec3>,
        referenceRotation: Quat = Quat.IDENTITY,
    ): List<Transform> {
        require(positions.size >= 2) { "chain needs at least 2 positions" }
        return positions.mapIndexed { index, position ->
            val next = positions[min(index + 1, positions.size - 1)]
            val previous = positions[max(0, index - 1)]
            val rotation =
                if (index < positions.size - 1) {
                    orientBoneY(position, next, referenceRotation)
                } else {
                    orientBoneY(previous, position, referenceRotation)
                }
            Transform(position, rotation, Vec3.ONE)
        }
    }

    private const val PI: Float = 3.141592653589793f
}

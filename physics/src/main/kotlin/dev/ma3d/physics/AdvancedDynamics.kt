package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Motorised joints, ragdoll construction, sampled buoyancy and aerodynamics.
 *
 * Motors are velocity/position servos layered on the existing joint world:
 * they never teleport bodies, they only apply bounded impulses, so a motor
 * that is too weak for its load simply stalls instead of exploding the
 * solver. Ragdolls are built as rigid bodies plus cone-twist style limits
 * described by [RagdollJointDef]; the builder only creates data and bodies,
 * the caller registers joints with its [JointWorld] or steps the built-in
 * lightweight limit solver in [Ragdoll.applyLimits].
 */

/** How a motor behaves when its target is unreachable. */
public enum class MotorMode {
    /** Drive toward a target speed (conveyor, wheel, fan). */
    VELOCITY,

    /** Drive toward a target angle/offset with a PD servo (door, elevator). */
    POSITION,

    /** Motor off; the joint is passive but limits still apply. */
    DISABLED,
}

/** Shared motor tuning: gains plus hard effort limits. */
public data class MotorProfile(
    public val mode: MotorMode = MotorMode.VELOCITY,
    public val targetSpeed: Float = 0f,
    public val targetPosition: Float = 0f,
    /** Maximum impulse the motor may apply per step (N·s or N·m·s). */
    public val maxImpulse: Float = 100f,
    /** Proportional gain for position mode (1/s). */
    public val positionGain: Float = 8f,
    /** Derivative gain for position mode. */
    public val dampingGain: Float = 1f,
    /** Speed cap in position mode. */
    public val maxSpeed: Float = 4f,
) {
    init {
        require(targetSpeed.isFinite() && targetPosition.isFinite()) { "motor targets must be finite" }
        require(maxImpulse > 0f) { "maxImpulse must be > 0" }
        require(positionGain >= 0f && dampingGain >= 0f) { "motor gains must be >= 0" }
        require(maxSpeed > 0f) { "maxSpeed must be > 0" }
    }

    /** Desired speed for the servo given current position/speed error. */
    public fun desiredSpeed(
        currentPosition: Float,
        currentSpeed: Float,
    ): Float =
        when (mode) {
            MotorMode.DISABLED -> currentSpeed
            MotorMode.VELOCITY -> targetSpeed
            MotorMode.POSITION -> {
                val error = wrapAngle(targetPosition - currentPosition)
                val pd = positionGain * error - dampingGain * currentSpeed * 0.1f
                pd.coerceIn(-maxSpeed, maxSpeed)
            }
        }

    public companion object {
        /** Wraps an angle to [-pi, pi]. */
        public fun wrapAngle(angle: Float): Float {
            var wrapped = angle
            val twoPi = 2f * PI_F
            while (wrapped > PI_F) wrapped -= twoPi
            while (wrapped <= -PI_F) wrapped += twoPi
            return wrapped
        }

        public const val PI_F: Float = 3.141592653589793f
    }
}

/**
 * A hinge with a motor: rotates body B relative to body A around a shared
 * axis. The motor drives the relative angular speed along the axis; angle
 * limits are enforced as one-sided impulses. Anchor keeping is left to a
 * [BallSocketJoint] or [HingeJoint] registered alongside, which keeps this
 * class composable instead of duplicating the full hinge constraint.
 */
public class MotorizedHinge(
    public val bodyA: RigidBody3D,
    public val bodyB: RigidBody3D,
    /** Hinge axis in body A's local space. */
    public val localAxisA: Vec3,
    public var profile: MotorProfile = MotorProfile(),
    public var minAngle: Float = -Float.MAX_VALUE,
    public var maxAngle: Float = Float.MAX_VALUE,
    /** Reference orientations captured at construction (angle zero pose). */
    private val referenceA: Quat = bodyA.orientation,
    private val referenceB: Quat = bodyB.orientation,
) {
    init {
        require(bodyA.id != bodyB.id) { "hinge bodies must differ" }
        require(localAxisA.lengthSquared() > 0f) { "hinge axis must be non-zero" }
        require(minAngle <= maxAngle) { "minAngle must be <= maxAngle" }
    }

    public var enabled: Boolean = true
    public var lastMotorImpulse: Float = 0f
        private set
    public var lastLimitImpulse: Float = 0f
        private set

    /** True when the motor hit its impulse cap last step (stalled/overloaded). */
    public val isStalled: Boolean get() = abs(lastMotorImpulse) >= profile.maxImpulse * 0.999f

    public fun axisWorld(): Vec3 = bodyA.orientation.rotate(localAxisA.normalized())

    /** Relative angle around the hinge axis, radians in [-pi, pi]. */
    public fun angle(): Float {
        val relative =
            (bodyA.orientation * referenceA.conjugate()).conjugate() *
                (bodyB.orientation * referenceB.conjugate())
        val axis = axisWorld()
        val projected = Vec3(relative.x, relative.y, relative.z).dot(axis)
        return MotorProfile.wrapAngle(2f * atan2(projected, relative.w))
    }

    /** Relative angular speed around the hinge axis (rad/s). */
    public fun angularSpeed(): Float = (bodyB.angularVelocity - bodyA.angularVelocity).dot(axisWorld())

    public fun atLimit(): Boolean {
        val angle = angle()
        return angle <= minAngle + 1e-4f || angle >= maxAngle - 1e-4f
    }

    /**
     * Applies one motor+limit step. Returns the motor impulse magnitude.
     * [dt] is used only to scale limit correction; the motor itself is a
     * velocity servo bounded by [MotorProfile.maxImpulse].
     */
    public fun solve(dt: Float): Float {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite" }
        lastMotorImpulse = 0f
        lastLimitImpulse = 0f
        if (!enabled) return 0f
        val axis = axisWorld()
        val inverseInertia = inverseInertiaAlong(bodyA, axis) + inverseInertiaAlong(bodyB, axis)
        if (inverseInertia <= 0f) return 0f
        if (profile.mode != MotorMode.DISABLED) {
            val desired = profile.desiredSpeed(angle(), angularSpeed())
            val deltaSpeed = desired - angularSpeed()
            var impulse = deltaSpeed / inverseInertia
            impulse = impulse.coerceIn(-profile.maxImpulse, profile.maxImpulse)
            applyAngularPair(axis * impulse)
            lastMotorImpulse = impulse
        }
        // One-sided angle limits with a Baumgarte-style velocity bias.
        val angle = angle()
        val speed = angularSpeed()
        val limitImpulse =
            when {
                angle < minAngle && speed < correctionSpeed(minAngle - angle, dt) ->
                    (correctionSpeed(minAngle - angle, dt) - speed) / inverseInertia
                angle > maxAngle && speed > -correctionSpeed(angle - maxAngle, dt) ->
                    (-correctionSpeed(angle - maxAngle, dt) - speed) / inverseInertia
                else -> 0f
            }
        if (limitImpulse != 0f) {
            applyAngularPair(axis * limitImpulse)
            lastLimitImpulse = limitImpulse
        }
        return abs(lastMotorImpulse)
    }

    private fun correctionSpeed(
        violation: Float,
        dt: Float,
    ): Float = min(8f, 0.2f / dt * violation)

    private fun applyAngularPair(angularImpulse: Vec3) {
        if (bodyB.isDynamic) bodyB.applyAngularImpulse(angularImpulse)
        if (bodyA.isDynamic) bodyA.applyAngularImpulse(-angularImpulse)
    }

    public companion object {
        /** Inverse inertia of [body] around unit [axis]; 0 when immovable. */
        public fun inverseInertiaAlong(
            body: RigidBody3D,
            axis: Vec3,
        ): Float {
            if (!body.isDynamic) return 0f
            val rotated = body.inverseInertiaWorld().angularMomentum(axis)
            return max(0f, axis.dot(rotated))
        }
    }
}

/**
 * A prismatic (slider) motor: drives the relative linear speed of two bodies
 * along an axis, with travel limits. Pair with a [SliderJoint] for the
 * lateral constraint, or use standalone for elevators/conveyors where the
 * caller constrains the other axes.
 */
public class MotorizedSlider(
    public val bodyA: RigidBody3D,
    public val bodyB: RigidBody3D,
    /** Slide axis in body A's local space. */
    public val localAxisA: Vec3,
    public var profile: MotorProfile = MotorProfile(),
    public var minOffset: Float = -Float.MAX_VALUE,
    public var maxOffset: Float = Float.MAX_VALUE,
    private val referenceOffset: Float = 0f,
) {
    init {
        require(bodyA.id != bodyB.id) { "slider bodies must differ" }
        require(localAxisA.lengthSquared() > 0f) { "slider axis must be non-zero" }
        require(minOffset <= maxOffset) { "minOffset must be <= maxOffset" }
    }

    public var enabled: Boolean = true
    public var lastMotorImpulse: Float = 0f
        private set

    public val isStalled: Boolean get() = abs(lastMotorImpulse) >= profile.maxImpulse * 0.999f

    public fun axisWorld(): Vec3 = bodyA.orientation.rotate(localAxisA.normalized())

    /** Signed offset of B relative to A along the axis, minus the reference. */
    public fun offset(): Float = (bodyB.position - bodyA.position).dot(axisWorld()) - referenceOffset

    public fun speed(): Float = (bodyB.velocity - bodyA.velocity).dot(axisWorld())

    public fun solve(dt: Float): Float {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite" }
        lastMotorImpulse = 0f
        if (!enabled) return 0f
        val axis = axisWorld()
        val inverseMass =
            (if (bodyA.isDynamic) bodyA.inverseMass else 0f) +
                (if (bodyB.isDynamic) bodyB.inverseMass else 0f)
        if (inverseMass <= 0f) return 0f
        if (profile.mode != MotorMode.DISABLED) {
            val desired =
                when (profile.mode) {
                    MotorMode.VELOCITY -> profile.targetSpeed
                    MotorMode.POSITION ->
                        (profile.positionGain * (profile.targetPosition - offset()))
                            .coerceIn(-profile.maxSpeed, profile.maxSpeed)
                    MotorMode.DISABLED -> speed()
                }
            var impulse = (desired - speed()) / inverseMass
            impulse = impulse.coerceIn(-profile.maxImpulse, profile.maxImpulse)
            applyLinearPair(axis * impulse)
            lastMotorImpulse = impulse
        }
        val offset = offset()
        val speed = speed()
        val limitImpulse =
            when {
                offset < minOffset && speed < min(8f, 0.2f / dt * (minOffset - offset)) ->
                    (min(8f, 0.2f / dt * (minOffset - offset)) - speed) / inverseMass
                offset > maxOffset && speed > -min(8f, 0.2f / dt * (offset - maxOffset)) ->
                    (-min(8f, 0.2f / dt * (offset - maxOffset)) - speed) / inverseMass
                else -> 0f
            }
        if (limitImpulse != 0f) applyLinearPair(axis * limitImpulse)
        return abs(lastMotorImpulse)
    }

    private fun applyLinearPair(impulse: Vec3) {
        if (bodyB.isDynamic) bodyB.applyImpulse(impulse)
        if (bodyA.isDynamic) bodyA.applyImpulse(-impulse)
    }
}

/** One ragdoll bone: a capsule-ish body segment between two joint anchors. */
public data class RagdollBoneDef(
    public val name: String,
    public val parent: String?,
    /** Bone head in character space (metres, Y up). */
    public val head: Vec3,
    /** Bone tail in character space. */
    public val tail: Vec3,
    public val radius: Float,
    /** Fraction of total character mass carried by this bone. */
    public val massFraction: Float,
) {
    init {
        require(name.isNotBlank()) { "bone name must not be blank" }
        require(head.isFinite() && tail.isFinite()) { "bone endpoints must be finite" }
        require(radius > 0f) { "bone radius must be > 0" }
        require(massFraction > 0f) { "massFraction must be > 0" }
        require((tail - head).lengthSquared() > 0f) { "bone $name has zero length" }
    }

    public val length: Float get() = (tail - head).length()
    public val centre: Vec3 get() = (head + tail) * 0.5f
}

/** Cone/twist limits for the joint between a bone and its parent. */
public data class RagdollJointDef(
    public val bone: String,
    /** Half-angle of the swing cone, radians. */
    public val swingLimit: Float,
    /** Twist limit either side of rest, radians. */
    public val twistLimit: Float,
    /** 0 = floppy corpse, 1 = rigid statue; drives pose-matching torque. */
    public val stiffness: Float = 0f,
) {
    init {
        require(swingLimit in 0f..MotorProfile.PI_F) { "swingLimit must be in [0, pi]" }
        require(twistLimit in 0f..MotorProfile.PI_F) { "twistLimit must be in [0, pi]" }
        require(stiffness in 0f..1f) { "stiffness must be in [0, 1]" }
    }
}

/**
 * A built ragdoll: bodies keyed by bone name plus joint definitions.
 * [applyLimits] is a lightweight angular limit pass (impulse based, no
 * positional anchor solving); anchor keeping is expected from ball-socket
 * joints in the caller's [JointWorld], or from [applyAnchorSprings] for a
 * standalone corpse that only needs to look right.
 */
public class Ragdoll(
    public val bodies: Map<String, RigidBody3D>,
    public val bones: List<RagdollBoneDef>,
    public val joints: List<RagdollJointDef>,
    private val restDirections: Map<String, Vec3>,
) {
    public fun body(name: String): RigidBody3D = bodies[name] ?: throw IllegalArgumentException("unknown ragdoll bone '$name'")

    public fun totalMass(): Float = bodies.values.sumOf { if (it.mass.isFinite()) it.mass.toDouble() else 0.0 }.toFloat()

    public fun centreOfMass(): Vec3 = RigidBody3D.centreOfMass(bodies.values.toList())

    /** Kinetic energy of the whole ragdoll (sleep/despawn heuristics). */
    public fun kineticEnergy(): Float = RigidBody3D.totalKineticEnergy(bodies.values.toList())

    public fun isAtRest(
        maxSpeed: Float = 0.05f,
        maxAngularSpeed: Float = 0.05f,
    ): Boolean = bodies.values.all { it.speed() <= maxSpeed && it.angularSpeed() <= maxAngularSpeed }

    /** Wakes every bone (explosion, respawn, animation takeover). */
    public fun wakeAll() {
        for (body in bodies.values) body.wakeUp()
    }

    /** Applies an impulse to one bone, e.g. a bullet hit. */
    public fun applyImpulseToBone(
        name: String,
        impulse: Vec3,
        worldPoint: Vec3? = null,
    ) {
        val body = body(name)
        if (worldPoint == null) body.applyImpulse(impulse) else body.applyImpulseAtPoint(impulse, worldPoint)
    }

    /**
     * Spring anchors pulling each child bone's head toward its parent's tail.
     * Cheap stand-in for ball-socket joints; [stiffness] is a spring constant
     * per unit mass, [damping] a velocity damping ratio.
     */
    public fun applyAnchorSprings(
        dt: Float,
        stiffness: Float = 400f,
        damping: Float = 20f,
    ) {
        require(dt > 0f && stiffness >= 0f && damping >= 0f) { "invalid anchor spring parameters" }
        for (bone in bones) {
            val parentName = bone.parent ?: continue
            val parent = body(parentName)
            val child = body(bone.name)
            val parentBone = bones.first { it.name == parentName }
            val anchorParent = parent.localToWorld(parentBone.tail - parentBone.centre)
            val anchorChild = child.localToWorld(bone.head - bone.centre)
            val error = anchorParent - anchorChild
            val relativeVelocity = child.pointVelocity(anchorChild) - parent.pointVelocity(anchorParent)
            val mass = if (child.mass.isFinite()) child.mass else 1f
            val force = error * (stiffness * mass) - relativeVelocity * (damping * mass)
            child.applyForceAtPoint(force, anchorChild)
            parent.applyForceAtPoint(-force, anchorParent)
        }
    }

    /**
     * Angular limit pass: for each joint, measures the swing of the child
     * bone direction away from its rest direction (in parent space) and
     * applies a corrective angular impulse when the cone is exceeded.
     * Returns the largest violation in radians after correction.
     */
    public fun applyLimits(dt: Float): Float {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite" }
        var maxViolation = 0f
        for (joint in joints) {
            val bone = bones.firstOrNull { it.name == joint.bone } ?: continue
            val parentName = bone.parent ?: continue
            val parent = body(parentName)
            val child = body(bone.name)
            val rest = restDirections[bone.name] ?: continue
            val currentDirection = child.orientation.rotate(rest)
            val parentDirection = parent.orientation.rotate(rest)
            val cosAngle = currentDirection.dot(parentDirection).coerceIn(-1f, 1f)
            val angle = acos(cosAngle)
            val violation = angle - joint.swingLimit
            if (violation > 0f) {
                maxViolation = max(maxViolation, violation)
                val axisRaw = parentDirection.cross(currentDirection)
                if (axisRaw.lengthSquared() > 1e-12f) {
                    val axis = axisRaw.normalized()
                    // Drive the swing speed toward a correction speed.
                    val swingSpeed = (child.angularVelocity - parent.angularVelocity).dot(axis)
                    val targetSpeed = -min(6f, 0.3f / dt * violation)
                    val inverseInertia =
                        MotorizedHinge.inverseInertiaAlong(child, axis) +
                            MotorizedHinge.inverseInertiaAlong(parent, axis)
                    if (inverseInertia > 0f && swingSpeed > targetSpeed) {
                        val impulse = (targetSpeed - swingSpeed) / inverseInertia
                        child.applyAngularImpulse(axis * impulse)
                        if (parent.isDynamic) parent.applyAngularImpulse(-axis * impulse)
                    }
                }
            }
            if (joint.stiffness > 0f) {
                applyPoseMatching(parent, child, joint.stiffness, dt)
            }
        }
        return maxViolation
    }

    private fun applyPoseMatching(
        parent: RigidBody3D,
        child: RigidBody3D,
        stiffness: Float,
        dt: Float,
    ) {
        // Torque pulling the child's orientation toward the parent's, scaled
        // by stiffness: partial ragdoll / active ragdoll behaviour.
        val relative = parent.orientation * child.orientation.conjugate()
        val axisAngle = Vec3(relative.x, relative.y, relative.z)
        val sinHalf = axisAngle.length()
        if (sinHalf < 1e-6f) return
        val angle = 2f * atan2(sinHalf, relative.w)
        val axis = axisAngle / sinHalf
        val mass = if (child.mass.isFinite()) child.mass else 1f
        val torque = axis * (angle * stiffness * 60f * mass) - child.angularVelocity * (stiffness * 4f * mass)
        child.applyTorque(torque)
        if (parent.isDynamic) parent.applyTorque(-torque * 0.5f)
        require(dt > 0f) { "dt must be > 0" }
    }
}

/** Builds [Ragdoll] instances from bone definitions. */
public object RagdollBuilder {
    /**
     * Creates one box body per bone (half extents from bone length/radius),
     * distributing [totalMass] by mass fraction (normalised). [origin] and
     * [orientation] place the character in world space; [firstBodyId] keeps
     * ids unique inside the caller's world.
     */
    public fun build(
        bones: List<RagdollBoneDef>,
        joints: List<RagdollJointDef>,
        totalMass: Float = 80f,
        origin: Vec3 = Vec3.ZERO,
        orientation: Quat = Quat.IDENTITY,
        firstBodyId: Int = 10_000,
    ): Ragdoll {
        require(bones.isNotEmpty()) { "ragdoll needs at least one bone" }
        require(totalMass.isFinite() && totalMass > 0f) { "totalMass must be > 0" }
        val names = bones.map { it.name }
        require(names.size == names.toSet().size) { "duplicate bone names: $names" }
        for (bone in bones) {
            if (bone.parent != null) {
                require(bone.parent in names) { "bone ${bone.name} has unknown parent ${bone.parent}" }
                require(bone.parent != bone.name) { "bone ${bone.name} cannot parent itself" }
            }
        }
        val fractionSum = bones.sumOf { it.massFraction.toDouble() }.toFloat()
        val bodies = LinkedHashMap<String, RigidBody3D>()
        val restDirections = HashMap<String, Vec3>()
        for ((index, bone) in bones.withIndex()) {
            val mass = totalMass * bone.massFraction / fractionSum
            val halfExtents = Vec3(bone.radius, bone.length * 0.5f, bone.radius)
            val centreWorld = origin + orientation.rotate(bone.centre)
            bodies[bone.name] =
                RigidBody3D.box(
                    id = firstBodyId + index,
                    position = centreWorld,
                    halfExtents = halfExtents,
                    mass = mass,
                    orientation = orientation,
                )
            restDirections[bone.name] = (bone.tail - bone.head).normalized()
        }
        return Ragdoll(bodies, bones, joints, restDirections)
    }

    /**
     * A plausible humanoid: pelvis, torso, head, upper/forearms, thighs and
     * shins, standing at the origin facing -Z. Heights in metres.
     */
    public fun humanoidBones(): List<RagdollBoneDef> =
        listOf(
            RagdollBoneDef("pelvis", null, Vec3(0f, 0.95f, 0f), Vec3(0f, 1.10f, 0f), 0.16f, 0.14f),
            RagdollBoneDef("torso", "pelvis", Vec3(0f, 1.10f, 0f), Vec3(0f, 1.45f, 0f), 0.18f, 0.30f),
            RagdollBoneDef("head", "torso", Vec3(0f, 1.50f, 0f), Vec3(0f, 1.75f, 0f), 0.11f, 0.08f),
            RagdollBoneDef("upperArmL", "torso", Vec3(-0.22f, 1.42f, 0f), Vec3(-0.50f, 1.42f, 0f), 0.06f, 0.04f),
            RagdollBoneDef("forearmL", "upperArmL", Vec3(-0.50f, 1.42f, 0f), Vec3(-0.76f, 1.42f, 0f), 0.05f, 0.03f),
            RagdollBoneDef("upperArmR", "torso", Vec3(0.22f, 1.42f, 0f), Vec3(0.50f, 1.42f, 0f), 0.06f, 0.04f),
            RagdollBoneDef("forearmR", "upperArmR", Vec3(0.50f, 1.42f, 0f), Vec3(0.76f, 1.42f, 0f), 0.05f, 0.03f),
            RagdollBoneDef("thighL", "pelvis", Vec3(-0.11f, 0.95f, 0f), Vec3(-0.11f, 0.50f, 0f), 0.09f, 0.12f),
            RagdollBoneDef("shinL", "thighL", Vec3(-0.11f, 0.50f, 0f), Vec3(-0.11f, 0.05f, 0f), 0.07f, 0.06f),
            RagdollBoneDef("thighR", "pelvis", Vec3(0.11f, 0.95f, 0f), Vec3(0.11f, 0.50f, 0f), 0.09f, 0.12f),
            RagdollBoneDef("shinR", "thighR", Vec3(0.11f, 0.50f, 0f), Vec3(0.11f, 0.05f, 0f), 0.07f, 0.06f),
        )

    public fun humanoidJoints(stiffness: Float = 0f): List<RagdollJointDef> =
        listOf(
            RagdollJointDef("torso", swingLimit = 0.6f, twistLimit = 0.5f, stiffness = stiffness),
            RagdollJointDef("head", swingLimit = 0.7f, twistLimit = 0.8f, stiffness = stiffness),
            RagdollJointDef("upperArmL", swingLimit = 2.6f, twistLimit = 1.2f, stiffness = stiffness),
            RagdollJointDef("forearmL", swingLimit = 2.4f, twistLimit = 1.4f, stiffness = stiffness),
            RagdollJointDef("upperArmR", swingLimit = 2.6f, twistLimit = 1.2f, stiffness = stiffness),
            RagdollJointDef("forearmR", swingLimit = 2.4f, twistLimit = 1.4f, stiffness = stiffness),
            RagdollJointDef("thighL", swingLimit = 2.0f, twistLimit = 0.6f, stiffness = stiffness),
            RagdollJointDef("shinL", swingLimit = 2.2f, twistLimit = 0.4f, stiffness = stiffness),
            RagdollJointDef("thighR", swingLimit = 2.0f, twistLimit = 0.6f, stiffness = stiffness),
            RagdollJointDef("shinR", swingLimit = 2.2f, twistLimit = 0.4f, stiffness = stiffness),
        )

    public fun humanoid(
        totalMass: Float = 80f,
        origin: Vec3 = Vec3.ZERO,
        orientation: Quat = Quat.IDENTITY,
        stiffness: Float = 0f,
        firstBodyId: Int = 10_000,
    ): Ragdoll = build(humanoidBones(), humanoidJoints(stiffness), totalMass, origin, orientation, firstBodyId)
}

/** A fluid whose surface height varies with position and time (waves). */
public fun interface FluidSurface {
    public fun heightAt(
        x: Float,
        z: Float,
        timeSeconds: Float,
    ): Float
}

/** Sum of travelling sine waves; deterministic and cheap. */
public class WaveSurface(
    public val baseHeight: Float,
    public val waves: List<Wave>,
) : FluidSurface {
    public data class Wave(
        public val amplitude: Float,
        public val wavelength: Float,
        public val directionX: Float,
        public val directionZ: Float,
        public val speed: Float,
    ) {
        init {
            require(amplitude >= 0f && wavelength > 0f) { "wave amplitude/wavelength invalid" }
            require(directionX * directionX + directionZ * directionZ > 0f) { "wave direction must be non-zero" }
        }
    }

    override fun heightAt(
        x: Float,
        z: Float,
        timeSeconds: Float,
    ): Float {
        var height = baseHeight
        for (wave in waves) {
            val dirLength = sqrt(wave.directionX * wave.directionX + wave.directionZ * wave.directionZ)
            val phase =
                2f * MotorProfile.PI_F / wave.wavelength *
                    ((wave.directionX * x + wave.directionZ * z) / dirLength - wave.speed * timeSeconds)
            height += wave.amplitude * sin(phase)
        }
        return height
    }

    /** Surface normal from finite differences (for slope-aware buoyancy). */
    public fun normalAt(
        x: Float,
        z: Float,
        timeSeconds: Float,
        epsilon: Float = 0.1f,
    ): Vec3 {
        val dx = heightAt(x + epsilon, z, timeSeconds) - heightAt(x - epsilon, z, timeSeconds)
        val dz = heightAt(x, z + epsilon, timeSeconds) - heightAt(x, z - epsilon, timeSeconds)
        return Vec3(-dx / (2f * epsilon), 1f, -dz / (2f * epsilon)).normalized()
    }

    public companion object {
        public fun calm(height: Float): WaveSurface = WaveSurface(height, emptyList())

        public fun gentleSea(height: Float): WaveSurface =
            WaveSurface(
                height,
                listOf(
                    Wave(0.12f, 9f, 1f, 0.3f, 1.2f),
                    Wave(0.06f, 4.5f, -0.4f, 1f, 0.8f),
                    Wave(0.03f, 2.2f, 0.8f, -0.6f, 0.5f),
                ),
            )
    }
}

/** Result of one sampled-buoyancy application. */
public data class BuoyancyReport(
    public val submergedFraction: Float,
    public val centreOfBuoyancy: Vec3,
    public val buoyantForce: Vec3,
    public val submergedSamples: Int,
    public val totalSamples: Int,
)

/**
 * Buoyancy by sampling: the body's volume is approximated by sample points in
 * local space; each submerged sample contributes its share of Archimedes'
 * force at its own position, so boats heel, right themselves and ride waves
 * correctly instead of bobbing around their centre. Includes per-sample
 * quadratic water drag and a current velocity.
 */
public class SampledBuoyancy(
    public val surface: FluidSurface,
    public val fluidDensity: Float = 1000f,
    public val dragCoefficient: Float = 1.0f,
    public val currentVelocity: Vec3 = Vec3.ZERO,
) {
    init {
        require(fluidDensity > 0f) { "fluidDensity must be > 0" }
        require(dragCoefficient >= 0f) { "dragCoefficient must be >= 0" }
        require(currentVelocity.isFinite()) { "currentVelocity must be finite" }
    }

    /**
     * Applies buoyancy for [body] with total [volume] distributed over
     * [localSamples]. Returns a report; force is accumulated on the body for
     * its next integrate.
     */
    public fun applyTo(
        body: RigidBody3D,
        volume: Float,
        localSamples: List<Vec3>,
        timeSeconds: Float,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    ): BuoyancyReport {
        require(volume > 0f && localSamples.isNotEmpty()) { "volume/samples invalid" }
        if (!body.isDynamic) {
            return BuoyancyReport(0f, body.position, Vec3.ZERO, 0, localSamples.size)
        }
        val sampleVolume = volume / localSamples.size
        var submerged = 0
        var centreSum = Vec3.ZERO
        var totalForce = Vec3.ZERO
        for (local in localSamples) {
            val world = body.localToWorld(local)
            val surfaceHeight = surface.heightAt(world.x, world.z, timeSeconds)
            if (world.y >= surfaceHeight) continue
            submerged++
            centreSum += world
            val force = -gravity * (fluidDensity * sampleVolume)
            totalForce += force
            body.applyForceAtPoint(force, world)
            if (dragCoefficient > 0f) {
                val relative = body.pointVelocity(world) - currentVelocity
                val speed = relative.length()
                if (speed > 1e-6f) {
                    // Per-sample quadratic drag, area from sample volume^(2/3).
                    val area = sampleVolume.toDouble().let { Math.pow(it, 2.0 / 3.0).toFloat() }
                    val magnitude = 0.5f * fluidDensity * dragCoefficient * area * speed
                    body.applyForceAtPoint(relative * -magnitude, world)
                }
            }
        }
        val fraction = submerged.toFloat() / localSamples.size
        val centre = if (submerged > 0) centreSum / submerged.toFloat() else body.position
        return BuoyancyReport(fraction, centre, totalForce, submerged, localSamples.size)
    }

    public companion object {
        /** Grid of sample points filling a box volume (local space). */
        public fun boxSamples(
            halfExtents: Vec3,
            divisions: Int = 3,
        ): List<Vec3> {
            require(divisions >= 1) { "divisions must be >= 1" }
            val samples = mutableListOf<Vec3>()
            for (ix in 0 until divisions) {
                for (iy in 0 until divisions) {
                    for (iz in 0 until divisions) {
                        fun axis(
                            i: Int,
                            half: Float,
                        ): Float =
                            if (divisions == 1) {
                                0f
                            } else {
                                -half + 2f * half * i.toFloat() / (divisions - 1)
                            }
                        samples += Vec3(axis(ix, halfExtents.x), axis(iy, halfExtents.y), axis(iz, halfExtents.z))
                    }
                }
            }
            return samples
        }

        /** Sample points on/inside a sphere: centre plus axis shells. */
        public fun sphereSamples(radius: Float): List<Vec3> {
            require(radius > 0f) { "radius must be > 0" }
            val r = radius * 0.7f
            return listOf(
                Vec3.ZERO,
                Vec3(r, 0f, 0f),
                Vec3(-r, 0f, 0f),
                Vec3(0f, r, 0f),
                Vec3(0f, -r, 0f),
                Vec3(0f, 0f, r),
                Vec3(0f, 0f, -r),
            )
        }
    }
}

/** Airfoil-ish wing parameters for lift/drag curves. */
public data class WingProfile(
    public val area: Float,
    /** Lift slope per radian of angle of attack (thin airfoil ~ 2*pi). */
    public val liftSlope: Float = 5.5f,
    public val zeroLiftAngle: Float = 0f,
    /** Angle of attack where lift collapses (stall), radians. */
    public val stallAngle: Float = 0.26f,
    public val parasiticDrag: Float = 0.02f,
    /** Induced drag factor: Cd += k * Cl^2. */
    public val inducedDragFactor: Float = 0.05f,
    public val maxLiftCoefficient: Float = 1.6f,
) {
    init {
        require(area > 0f) { "wing area must be > 0" }
        require(liftSlope > 0f && stallAngle > 0f) { "lift slope/stall angle must be > 0" }
        require(parasiticDrag >= 0f && inducedDragFactor >= 0f) { "drag factors must be >= 0" }
        require(maxLiftCoefficient > 0f) { "maxLiftCoefficient must be > 0" }
    }

    /** Lift coefficient at [angleOfAttack], with a smooth stall falloff. */
    public fun liftCoefficient(angleOfAttack: Float): Float {
        val linear = liftSlope * (angleOfAttack - zeroLiftAngle)
        val magnitude = abs(angleOfAttack)
        if (magnitude <= stallAngle) {
            return linear.coerceIn(-maxLiftCoefficient, maxLiftCoefficient)
        }
        // Beyond stall, lift falls from its stall value toward a
        // flat-plate-like fraction instead of growing with angle.
        val stallLift = liftSlope * (stallAngle - abs(zeroLiftAngle))
        val excess = (magnitude - stallAngle) / stallAngle
        val stallFactor = max(0.35f, 1f - 0.65f * excess / (1f + excess))
        val sign = if (linear >= 0f) 1f else -1f
        return (sign * stallLift * stallFactor).coerceIn(-maxLiftCoefficient, maxLiftCoefficient)
    }

    public fun dragCoefficient(angleOfAttack: Float): Float {
        val cl = liftCoefficient(angleOfAttack)
        val stallDrag = if (abs(angleOfAttack) > stallAngle) 0.9f * sin(angleOfAttack) * sin(angleOfAttack) else 0f
        return parasiticDrag + inducedDragFactor * cl * cl + abs(stallDrag)
    }
}

/** Forces produced by one aerodynamic surface evaluation. */
public data class AeroForces(
    public val lift: Vec3,
    public val drag: Vec3,
    public val angleOfAttack: Float,
    public val dynamicPressure: Float,
    public val stalled: Boolean,
) {
    public val total: Vec3 get() = lift + drag
}

/**
 * Aerodynamics: lift/drag from angle of attack, Magnus force for spinning
 * balls, and wind fields with gusts. All forces are returned (not applied)
 * so callers decide where they act.
 */
public object Aerodynamics {
    public const val SEA_LEVEL_DENSITY: Float = 1.225f

    /**
     * Evaluates a wing whose chord points along [forward] and whose span is
     * perpendicular to [up], moving at [velocity] through air moving at
     * [windVelocity].
     */
    public fun wingForces(
        profile: WingProfile,
        velocity: Vec3,
        forward: Vec3,
        up: Vec3,
        windVelocity: Vec3 = Vec3.ZERO,
        airDensity: Float = SEA_LEVEL_DENSITY,
    ): AeroForces {
        require(airDensity >= 0f) { "airDensity must be >= 0" }
        val relativeWind = windVelocity - velocity
        val speed = relativeWind.length()
        if (speed < 1e-6f) return AeroForces(Vec3.ZERO, Vec3.ZERO, 0f, 0f, false)
        val airflow = relativeWind / speed
        val fwd = forward.normalized()
        val upUnit = up.normalized()
        // Angle of attack: angle between chord and airflow in the pitch plane.
        val pitchComponent = airflow.dot(upUnit)
        val forwardComponent = -airflow.dot(fwd)
        val angleOfAttack = atan2(pitchComponent, max(forwardComponent, -1f))
        val dynamicPressure = 0.5f * airDensity * speed * speed
        val cl = profile.liftCoefficient(angleOfAttack)
        val cd = profile.dragCoefficient(angleOfAttack)
        // Lift is perpendicular to airflow, in the plane spanned by up.
        var liftDirection = upUnit - airflow * upUnit.dot(airflow)
        liftDirection =
            if (liftDirection.lengthSquared() < 1e-9f) upUnit else liftDirection.normalized()
        val lift = liftDirection * (dynamicPressure * profile.area * cl)
        val drag = airflow * (dynamicPressure * profile.area * cd)
        return AeroForces(
            lift = lift,
            drag = drag,
            angleOfAttack = angleOfAttack,
            dynamicPressure = dynamicPressure,
            stalled = abs(angleOfAttack) > profile.stallAngle,
        )
    }

    /**
     * Magnus force on a spinning sphere: F = S * (omega x v_rel), with
     * [coefficient] absorbing density/area/radius terms. This is what curves
     * a football or a sliced tennis ball.
     */
    public fun magnusForce(
        angularVelocity: Vec3,
        velocity: Vec3,
        coefficient: Float,
        windVelocity: Vec3 = Vec3.ZERO,
    ): Vec3 {
        require(coefficient >= 0f) { "Magnus coefficient must be >= 0" }
        val relative = velocity - windVelocity
        return angularVelocity.cross(relative) * coefficient
    }

    /** Air density at altitude (exponential atmosphere approximation). */
    public fun airDensityAtAltitude(altitudeMetres: Float): Float {
        val scaleHeight = 8500f
        val density = SEA_LEVEL_DENSITY * kotlin.math.exp(-altitudeMetres / scaleHeight)
        return max(0f, density)
    }

    /** Speed at which lift equals weight for a wing (stall speed estimate). */
    public fun stallSpeed(
        profile: WingProfile,
        mass: Float,
        gravityMagnitude: Float = 9.81f,
        airDensity: Float = SEA_LEVEL_DENSITY,
    ): Float {
        require(mass > 0f && airDensity > 0f) { "mass/airDensity must be > 0" }
        val denom = airDensity * profile.area * profile.maxLiftCoefficient
        return sqrt(2f * mass * gravityMagnitude / denom)
    }
}

/** Wind that varies with height and gusts over time; deterministic. */
public class WindField(
    public val baseVelocity: Vec3,
    /** Extra speed per metre of height (boundary layer shear). */
    public val shearPerMetre: Float = 0f,
    public val gustAmplitude: Float = 0f,
    public val gustFrequency: Float = 0.5f,
    public val seed: Long = 1L,
) {
    init {
        require(baseVelocity.isFinite()) { "baseVelocity must be finite" }
        require(gustAmplitude >= 0f && gustFrequency >= 0f) { "gust parameters must be >= 0" }
    }

    public fun velocityAt(
        position: Vec3,
        timeSeconds: Float,
    ): Vec3 {
        var wind = baseVelocity
        if (shearPerMetre != 0f && baseVelocity.lengthSquared() > 0f) {
            wind += baseVelocity.normalized() * (shearPerMetre * max(0f, position.y))
        }
        if (gustAmplitude > 0f) {
            // Two incommensurate sines per axis: cheap pseudo-turbulence that
            // is identical on every machine for the same seed/time/position.
            val phase = (seed % 1024L).toFloat() * 0.0617f
            val t = timeSeconds * gustFrequency * 2f * MotorProfile.PI_F
            val gx = sin(t + phase + position.y * 0.11f) + 0.5f * sin(t * 2.7f + position.z * 0.07f)
            val gy = 0.3f * sin(t * 1.9f + phase * 2f + position.x * 0.05f)
            val gz = cos(t * 0.8f + phase + position.x * 0.09f) + 0.5f * cos(t * 3.1f + position.y * 0.06f)
            wind += Vec3(gx, gy, gz) * (gustAmplitude / 1.5f)
        }
        return wind
    }
}

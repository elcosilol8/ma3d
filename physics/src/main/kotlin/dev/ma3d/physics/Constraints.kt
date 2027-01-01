package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Joints and constraints between [RigidBody3D] bodies.
 *
 * Solver model: sequential impulses at velocity level with a Baumgarte
 * positional bias (beta / dt * error), iterated by [JointWorld]. This is the
 * classic game-physics approach: stable for chains, pendulums, doors,
 * vehicles and ragdolls at fixed dt, and fully deterministic because joints
 * are always solved in insertion order with a fixed iteration count.
 *
 * Anchors and axes are given in each body's local space. A joint may connect
 * a dynamic body to a static anchor body (see [RigidBody3D.staticBody]).
 * Every joint reports [Joint.error] (metres or radians of violation) and can
 * be made breakable: when the impulse applied in one step exceeds
 * [Joint.breakImpulse] the joint disables itself and sets [Joint.isBroken].
 */

public interface Joint {
    public val bodyA: RigidBody3D
    public val bodyB: RigidBody3D
    public var enabled: Boolean

    /** Impulse magnitude above which the joint breaks; +Inf = unbreakable. */
    public var breakImpulse: Float
    public val isBroken: Boolean

    /** Magnitude of the impulse applied by the most recent solve. */
    public val lastImpulse: Float

    /** Current constraint violation (m or rad, joint dependent). 0 = satisfied. */
    public fun error(): Float

    /** One velocity-level solve iteration. Called by [JointWorld]; also usable standalone. */
    public fun solveVelocity(dt: Float)

    /** Force-based joints (springs) apply forces here, before integration. */
    public fun applyForces(dt: Float) {
        // Default: purely impulse-based joint.
    }
}

/** Shared impulse math for joint implementations. */
internal object JointMath {
    public const val BETA: Float = 0.2f

    public fun anchorWorld(
        body: RigidBody3D,
        localAnchor: Vec3,
    ): Vec3 = body.localToWorld(localAnchor)

    /** Inverse effective mass of [body] along [direction] at [worldPoint]. */
    public fun inverseEffectiveMass(
        body: RigidBody3D,
        worldPoint: Vec3,
        direction: Vec3,
    ): Float {
        if (!body.isDynamic || body.inverseMass == 0f) return 0f
        val r = worldPoint - body.position
        val angular =
            body
                .inverseInertiaWorld()
                .angularMomentum(r.cross(direction))
                .cross(r)
        return body.inverseMass + direction.dot(angular)
    }

    /** Inputs for [solvePointAxis]: bodies, anchors, axis and bias terms. */
    public data class PointAxisInput(
        public val a: RigidBody3D,
        public val b: RigidBody3D,
        public val anchorA: Vec3,
        public val anchorB: Vec3,
        public val direction: Vec3,
        public val targetSpeed: Float,
        public val positionError: Float,
        public val dt: Float,
        public val maxImpulse: Float = Float.POSITIVE_INFINITY,
        public val beta: Float = BETA,
    )

    /**
     * Solves one scalar point constraint: drives the relative point velocity
     * along the input direction (unit) toward its target speed while
     * correcting its position error (signed, same convention: positive error
     * needs the relative velocity to decrease). Returns the impulse
     * magnitude applied.
     */
    public fun solvePointAxis(input: PointAxisInput): Float {
        val denom =
            inverseEffectiveMass(input.a, input.anchorA, input.direction) +
                inverseEffectiveMass(input.b, input.anchorB, input.direction)
        if (denom <= 0f) return 0f
        val relativeSpeed =
            (input.b.pointVelocity(input.anchorB) - input.a.pointVelocity(input.anchorA))
                .dot(input.direction)
        val bias = input.beta * input.positionError / input.dt
        var lambda = -(relativeSpeed - input.targetSpeed + bias) / denom
        if (lambda > input.maxImpulse) lambda = input.maxImpulse
        if (lambda < -input.maxImpulse) lambda = -input.maxImpulse
        val impulse = input.direction * lambda
        input.b.applyImpulseAtPoint(impulse, input.anchorB)
        input.a.applyImpulseAtPoint(-impulse, input.anchorA)
        return abs(lambda)
    }

    /** Drives relative angular velocity about [axis] (unit, world) to [targetSpeed]. */
    public fun solveAngularAxis(
        a: RigidBody3D,
        b: RigidBody3D,
        axis: Vec3,
        targetSpeed: Float,
        angleError: Float,
        dt: Float,
        maxImpulse: Float = Float.POSITIVE_INFINITY,
        beta: Float = BETA,
    ): Float {
        val invA = angularInverseMass(a, axis)
        val invB = angularInverseMass(b, axis)
        val denom = invA + invB
        if (denom <= 0f) return 0f
        val relativeSpeed = (b.angularVelocity - a.angularVelocity).dot(axis)
        val bias = beta * angleError / dt
        var lambda = -(relativeSpeed - targetSpeed + bias) / denom
        if (lambda > maxImpulse) lambda = maxImpulse
        if (lambda < -maxImpulse) lambda = -maxImpulse
        b.applyAngularImpulse(axis * lambda)
        a.applyAngularImpulse(axis * -lambda)
        return abs(lambda)
    }

    /** n^T I^-1 n for [body] about world [axis]; 0 when immovable. */
    public fun angularInverseMass(
        body: RigidBody3D,
        axis: Vec3,
    ): Float {
        if (!body.isDynamic) return 0f
        return axis.dot(body.inverseInertiaWorld().angularMomentum(axis))
    }

    /**
     * Locks relative orientation: drives relative angular velocity to zero on
     * all axes and biases out the current orientation error. [strength] in
     * (0, 1] scales the correction (soft orientation lock).
     */
    public fun solveOrientationLock(
        a: RigidBody3D,
        b: RigidBody3D,
        relativeOrientation: Quat,
        dt: Float,
        strength: Float = 1f,
    ): Float {
        // Error quaternion: rotation that takes A's frame to B's frame,
        // expressed as axis * angle in world space.
        val errorQuat =
            (
                b.orientation * relativeOrientation.conjugate() *
                    a.orientation.conjugate()
            ).normalized()
        val errorVector = quatToRotationVector(errorQuat)
        var total = 0f
        val axes = listOf(Vec3.UNIT_X, Vec3.UNIT_Y, Vec3.UNIT_Z)
        val errors = listOf(errorVector.x, errorVector.y, errorVector.z)
        for (i in 0..2) {
            total +=
                solveAngularAxis(
                    a,
                    b,
                    axes[i],
                    0f,
                    errors[i] * strength,
                    dt,
                    beta = BETA * strength,
                )
        }
        return total
    }

    /** Axis-angle vector (axis * angle, angle in [-pi, pi]) of a quaternion. */
    public fun quatToRotationVector(q: Quat): Vec3 {
        val n = q.normalized()
        val w = if (n.w < 0f) -n.w else n.w
        val sign = if (n.w < 0f) -1f else 1f
        val s = sqrt(maxOf(0f, 1f - w * w))
        if (s < 1e-6f) return Vec3.ZERO
        val angle = 2f * acos(w.coerceIn(-1f, 1f))
        return Vec3(n.x * sign, n.y * sign, n.z * sign) * (angle / s)
    }

    /** Signed angle from [from] to [to] about [axis], both projected perpendicular to it. */
    public fun signedAngleAboutAxis(
        from: Vec3,
        to: Vec3,
        axis: Vec3,
    ): Float {
        val f = from - axis * from.dot(axis)
        val t = to - axis * to.dot(axis)
        if (f.lengthSquared() < 1e-12f || t.lengthSquared() < 1e-12f) return 0f
        val fn = f.normalized()
        val tn = t.normalized()
        val sin = axis.dot(fn.cross(tn))
        val cos = fn.dot(tn).coerceIn(-1f, 1f)
        return atan2(sin, cos)
    }

    public fun wakePair(
        a: RigidBody3D,
        b: RigidBody3D,
    ) {
        if (a.isDynamic && !b.isSleeping) a.wakeUp()
        if (b.isDynamic && !a.isSleeping) b.wakeUp()
    }
}

/** Base class handling enabled/broken bookkeeping shared by all joints. */
public abstract class JointBase(
    public override val bodyA: RigidBody3D,
    public override val bodyB: RigidBody3D,
) : Joint {
    public override var enabled: Boolean = true
    public override var breakImpulse: Float = Float.POSITIVE_INFINITY
    public override var isBroken: Boolean = false
        protected set
    public override var lastImpulse: Float = 0f
        protected set

    init {
        require(bodyA !== bodyB) { "a joint cannot connect a body to itself" }
    }

    /** Records an applied impulse and breaks the joint when over threshold. */
    protected fun recordImpulse(magnitude: Float) {
        lastImpulse = magnitude
        if (magnitude > breakImpulse) {
            isBroken = true
            enabled = false
        }
    }

    protected fun active(): Boolean = enabled && !isBroken

    /** Re-arms a broken joint (e.g. after respawn). */
    public fun repair() {
        isBroken = false
        enabled = true
        lastImpulse = 0f
    }
}

/**
 * Keeps the distance between two anchor points inside [minDistance],
 * [maxDistance]. Equal bounds = rigid rod; min 0 = rope/chain link that only
 * resists stretching. [stiffness] in (0, 1] softens the correction.
 */
public class DistanceJoint(
    bodyA: RigidBody3D,
    bodyB: RigidBody3D,
    public val localAnchorA: Vec3 = Vec3.ZERO,
    public val localAnchorB: Vec3 = Vec3.ZERO,
    public val minDistance: Float,
    public val maxDistance: Float,
    public val stiffness: Float = 1f,
) : JointBase(bodyA, bodyB) {
    init {
        require(minDistance.isFinite() && minDistance >= 0f) {
            "minDistance must be >= 0, got $minDistance"
        }
        require(maxDistance.isFinite() && maxDistance >= minDistance) {
            "maxDistance ($maxDistance) must be >= minDistance ($minDistance)"
        }
        require(stiffness.isFinite() && stiffness > 0f && stiffness <= 1f) {
            "stiffness must be in (0, 1], got $stiffness"
        }
    }

    public fun currentDistance(): Float =
        JointMath
            .anchorWorld(bodyA, localAnchorA)
            .distanceTo(JointMath.anchorWorld(bodyB, localAnchorB))

    public override fun error(): Float {
        val d = currentDistance()
        return when {
            d > maxDistance -> d - maxDistance
            d < minDistance -> minDistance - d
            else -> 0f
        }
    }

    public override fun solveVelocity(dt: Float) {
        if (!active()) return
        val anchorA = JointMath.anchorWorld(bodyA, localAnchorA)
        val anchorB = JointMath.anchorWorld(bodyB, localAnchorB)
        val delta = anchorB - anchorA
        val distance = delta.length()
        if (distance < 1e-9f) return
        val direction = delta / distance
        val positionError =
            when {
                distance > maxDistance -> distance - maxDistance
                distance < minDistance -> distance - minDistance
                else -> return
            }
        val impulse =
            JointMath.solvePointAxis(
                JointMath.PointAxisInput(
                    bodyA,
                    bodyB,
                    anchorA,
                    anchorB,
                    direction,
                    targetSpeed = 0f,
                    positionError = positionError * stiffness,
                    dt = dt,
                    beta = JointMath.BETA * stiffness,
                ),
            )
        recordImpulse(impulse)
    }

    public companion object {
        /** Rigid rod of the current anchor distance. */
        public fun rod(
            a: RigidBody3D,
            b: RigidBody3D,
            localAnchorA: Vec3 = Vec3.ZERO,
            localAnchorB: Vec3 = Vec3.ZERO,
        ): DistanceJoint {
            val d =
                JointMath
                    .anchorWorld(a, localAnchorA)
                    .distanceTo(JointMath.anchorWorld(b, localAnchorB))
            return DistanceJoint(a, b, localAnchorA, localAnchorB, d, d)
        }

        /** Rope: only resists stretching beyond [length]. */
        public fun rope(
            a: RigidBody3D,
            b: RigidBody3D,
            length: Float,
            localAnchorA: Vec3 = Vec3.ZERO,
            localAnchorB: Vec3 = Vec3.ZERO,
        ): DistanceJoint = DistanceJoint(a, b, localAnchorA, localAnchorB, 0f, length)
    }
}

/** Ball-and-socket: anchor points coincide, rotation is free. */
public class BallSocketJoint(
    bodyA: RigidBody3D,
    bodyB: RigidBody3D,
    public val localAnchorA: Vec3 = Vec3.ZERO,
    public val localAnchorB: Vec3 = Vec3.ZERO,
) : JointBase(bodyA, bodyB) {
    public override fun error(): Float =
        JointMath
            .anchorWorld(bodyA, localAnchorA)
            .distanceTo(JointMath.anchorWorld(bodyB, localAnchorB))

    public override fun solveVelocity(dt: Float) {
        if (!active()) return
        val anchorA = JointMath.anchorWorld(bodyA, localAnchorA)
        val anchorB = JointMath.anchorWorld(bodyB, localAnchorB)
        val delta = anchorB - anchorA
        var total = 0f
        val axes = listOf(Vec3.UNIT_X, Vec3.UNIT_Y, Vec3.UNIT_Z)
        val errors = listOf(delta.x, delta.y, delta.z)
        for (i in 0..2) {
            total +=
                JointMath.solvePointAxis(
                    JointMath.PointAxisInput(
                        bodyA,
                        bodyB,
                        anchorA,
                        anchorB,
                        axes[i],
                        0f,
                        errors[i],
                        dt,
                    ),
                )
        }
        recordImpulse(total)
    }
}

/**
 * Hinge (revolute) joint: ball-socket plus a shared rotation axis, optional
 * angle limits and an angular motor. [localAxisA]/[localAxisB] are the hinge
 * axes in local space; [localReferenceA]/[localReferenceB] are local
 * directions perpendicular to the axis defining angle zero.
 */
public class HingeJoint(
    bodyA: RigidBody3D,
    bodyB: RigidBody3D,
    public val localAnchorA: Vec3 = Vec3.ZERO,
    public val localAnchorB: Vec3 = Vec3.ZERO,
    localAxisA: Vec3 = Vec3.UNIT_Y,
    localAxisB: Vec3 = Vec3.UNIT_Y,
    localReferenceA: Vec3 = Vec3.UNIT_X,
    localReferenceB: Vec3 = Vec3.UNIT_X,
    public val minAngle: Float = -Float.MAX_VALUE,
    public val maxAngle: Float = Float.MAX_VALUE,
) : JointBase(bodyA, bodyB) {
    public val localAxisA: Vec3 = localAxisA.normalized()
    public val localAxisB: Vec3 = localAxisB.normalized()
    public val localReferenceA: Vec3 = localReferenceA.normalized()
    public val localReferenceB: Vec3 = localReferenceB.normalized()

    /** Motor target angular speed about the hinge axis (rad/s). */
    public var motorTargetSpeed: Float = 0f

    /** Maximum motor impulse per solve iteration; 0 disables the motor. */
    public var motorMaxImpulse: Float = 0f

    init {
        require(minAngle <= maxAngle) { "minAngle ($minAngle) > maxAngle ($maxAngle)" }
        require(abs(this.localAxisA.dot(this.localReferenceA)) < 0.99f) {
            "reference A must not be parallel to hinge axis"
        }
        require(abs(this.localAxisB.dot(this.localReferenceB)) < 0.99f) {
            "reference B must not be parallel to hinge axis"
        }
    }

    public val hasLimits: Boolean
        get() = minAngle > -Float.MAX_VALUE / 2f || maxAngle < Float.MAX_VALUE / 2f

    /** Current hinge axis in world space (from body A). */
    public fun worldAxis(): Vec3 = bodyA.localDirectionToWorld(localAxisA).normalized()

    /** Current hinge angle in radians, 0 when references align. */
    public fun angle(): Float {
        val axis = worldAxis()
        val refA = bodyA.localDirectionToWorld(localReferenceA)
        val refB = bodyB.localDirectionToWorld(localReferenceB)
        return JointMath.signedAngleAboutAxis(refA, refB, axis)
    }

    /** Relative angular speed about the hinge axis (rad/s). */
    public fun angularSpeed(): Float = (bodyB.angularVelocity - bodyA.angularVelocity).dot(worldAxis())

    public override fun error(): Float {
        val anchorError =
            JointMath
                .anchorWorld(bodyA, localAnchorA)
                .distanceTo(JointMath.anchorWorld(bodyB, localAnchorB))
        val angle = angle()
        val limitError =
            when {
                angle < minAngle -> minAngle - angle
                angle > maxAngle -> angle - maxAngle
                else -> 0f
            }
        return anchorError + limitError
    }

    public override fun solveVelocity(dt: Float) {
        if (!active()) return
        var total = 0f
        // 1) Anchor coincidence (ball-socket part).
        val anchorA = JointMath.anchorWorld(bodyA, localAnchorA)
        val anchorB = JointMath.anchorWorld(bodyB, localAnchorB)
        val delta = anchorB - anchorA
        val axes = listOf(Vec3.UNIT_X, Vec3.UNIT_Y, Vec3.UNIT_Z)
        val errors = listOf(delta.x, delta.y, delta.z)
        for (i in 0..2) {
            total +=
                JointMath.solvePointAxis(
                    JointMath.PointAxisInput(
                        bodyA,
                        bodyB,
                        anchorA,
                        anchorB,
                        axes[i],
                        0f,
                        errors[i],
                        dt,
                    ),
                )
        }
        // 2) Axis alignment: kill relative angular velocity perpendicular to
        // the hinge axis, biasing out axis misalignment.
        val axis = worldAxis()
        val axisB = bodyB.localDirectionToWorld(localAxisB).normalized()
        val misalignment = axis.cross(axisB)
        val perpendicular = perpendicularBasis(axis)
        for (perp in perpendicular) {
            total +=
                JointMath.solveAngularAxis(
                    bodyA,
                    bodyB,
                    perp,
                    0f,
                    misalignment.dot(perp),
                    dt,
                )
        }
        // 3) Angle limits.
        if (hasLimits) {
            val angle = angle()
            when {
                angle < minAngle ->
                    total +=
                        JointMath.solveAngularAxis(
                            bodyA,
                            bodyB,
                            axis,
                            0f,
                            angle - minAngle,
                            dt,
                        )
                angle > maxAngle ->
                    total +=
                        JointMath.solveAngularAxis(
                            bodyA,
                            bodyB,
                            axis,
                            0f,
                            angle - maxAngle,
                            dt,
                        )
            }
        }
        // 4) Motor.
        if (motorMaxImpulse > 0f) {
            total +=
                JointMath.solveAngularAxis(
                    bodyA,
                    bodyB,
                    axis,
                    motorTargetSpeed,
                    0f,
                    dt,
                    maxImpulse = motorMaxImpulse,
                )
        }
        recordImpulse(total)
    }

    internal fun perpendicularBasis(axis: Vec3): List<Vec3> {
        val helper = if (abs(axis.y) < 0.9f) Vec3.UNIT_Y else Vec3.UNIT_X
        val u = axis.cross(helper).normalized()
        val v = axis.cross(u).normalized()
        return listOf(u, v)
    }
}

/**
 * Slider (prismatic) joint: bodies translate along a shared axis, relative
 * orientation is locked, optional translation limits and a linear motor.
 * Used for pistons, elevators, sliding doors and suspension struts.
 */
public class SliderJoint(
    bodyA: RigidBody3D,
    bodyB: RigidBody3D,
    public val localAnchorA: Vec3 = Vec3.ZERO,
    public val localAnchorB: Vec3 = Vec3.ZERO,
    localAxisA: Vec3 = Vec3.UNIT_X,
    public val minTranslation: Float = -Float.MAX_VALUE,
    public val maxTranslation: Float = Float.MAX_VALUE,
) : JointBase(bodyA, bodyB) {
    public val localAxisA: Vec3 = localAxisA.normalized()

    /** Relative orientation captured at construction; the lock preserves it. */
    public val restRelativeOrientation: Quat =
        (bodyB.orientation * bodyA.orientation.conjugate()).normalized()

    /** Anchor offset along the axis at construction (translation zero point). */
    public val restTranslation: Float = translation()

    public var motorTargetSpeed: Float = 0f
    public var motorMaxImpulse: Float = 0f

    init {
        require(minTranslation <= maxTranslation) {
            "minTranslation ($minTranslation) > maxTranslation ($maxTranslation)"
        }
    }

    public val hasLimits: Boolean
        get() =
            minTranslation > -Float.MAX_VALUE / 2f ||
                maxTranslation < Float.MAX_VALUE / 2f

    public fun worldAxis(): Vec3 = bodyA.localDirectionToWorld(localAxisA).normalized()

    /** Signed translation of B's anchor relative to A's along the axis. */
    public fun translation(): Float {
        val delta =
            JointMath.anchorWorld(bodyB, localAnchorB) -
                JointMath.anchorWorld(bodyA, localAnchorA)
        return delta.dot(worldAxis())
    }

    /** Translation relative to the construction pose. */
    public fun relativeTranslation(): Float = translation() - restTranslation

    public fun translationSpeed(): Float {
        val anchorA = JointMath.anchorWorld(bodyA, localAnchorA)
        val anchorB = JointMath.anchorWorld(bodyB, localAnchorB)
        return (bodyB.pointVelocity(anchorB) - bodyA.pointVelocity(anchorA))
            .dot(worldAxis())
    }

    public override fun error(): Float {
        val axis = worldAxis()
        val delta =
            JointMath.anchorWorld(bodyB, localAnchorB) -
                JointMath.anchorWorld(bodyA, localAnchorA)
        val perpendicularError = (delta - axis * delta.dot(axis)).length()
        val t = relativeTranslation()
        val limitError =
            when {
                t < minTranslation -> minTranslation - t
                t > maxTranslation -> t - maxTranslation
                else -> 0f
            }
        return perpendicularError + limitError
    }

    public override fun solveVelocity(dt: Float) {
        if (!active()) return
        var total = 0f
        val axis = worldAxis()
        val anchorA = JointMath.anchorWorld(bodyA, localAnchorA)
        val anchorB = JointMath.anchorWorld(bodyB, localAnchorB)
        val delta = anchorB - anchorA
        // Constrain motion perpendicular to the axis.
        val helper = if (abs(axis.y) < 0.9f) Vec3.UNIT_Y else Vec3.UNIT_X
        val u = axis.cross(helper).normalized()
        val v = axis.cross(u).normalized()
        for (perp in listOf(u, v)) {
            total +=
                JointMath.solvePointAxis(
                    JointMath.PointAxisInput(
                        bodyA,
                        bodyB,
                        anchorA,
                        anchorB,
                        perp,
                        0f,
                        delta.dot(perp),
                        dt,
                    ),
                )
        }
        // Lock relative orientation.
        total +=
            JointMath.solveOrientationLock(
                bodyA,
                bodyB,
                restRelativeOrientation,
                dt,
            )
        // Limits and motor along the axis.
        val t = relativeTranslation()
        when {
            hasLimits && t < minTranslation ->
                total +=
                    JointMath.solvePointAxis(
                        JointMath.PointAxisInput(
                            bodyA,
                            bodyB,
                            anchorA,
                            anchorB,
                            axis,
                            0f,
                            t - minTranslation,
                            dt,
                        ),
                    )
            hasLimits && t > maxTranslation ->
                total +=
                    JointMath.solvePointAxis(
                        JointMath.PointAxisInput(
                            bodyA,
                            bodyB,
                            anchorA,
                            anchorB,
                            axis,
                            0f,
                            t - maxTranslation,
                            dt,
                        ),
                    )
            motorMaxImpulse > 0f ->
                total +=
                    JointMath.solvePointAxis(
                        JointMath.PointAxisInput(
                            bodyA,
                            bodyB,
                            anchorA,
                            anchorB,
                            axis,
                            motorTargetSpeed,
                            0f,
                            dt,
                            maxImpulse = motorMaxImpulse,
                        ),
                    )
        }
        recordImpulse(total)
    }
}

/** Fixed joint: anchors coincide and relative orientation is locked (weld). */
public class FixedJoint(
    bodyA: RigidBody3D,
    bodyB: RigidBody3D,
    public val localAnchorA: Vec3 = Vec3.ZERO,
    public val localAnchorB: Vec3 = Vec3.ZERO,
    public val strength: Float = 1f,
) : JointBase(bodyA, bodyB) {
    public val restRelativeOrientation: Quat =
        (bodyB.orientation * bodyA.orientation.conjugate()).normalized()

    init {
        require(strength.isFinite() && strength > 0f && strength <= 1f) {
            "strength must be in (0, 1], got $strength"
        }
    }

    public override fun error(): Float {
        val anchorError =
            JointMath
                .anchorWorld(bodyA, localAnchorA)
                .distanceTo(JointMath.anchorWorld(bodyB, localAnchorB))
        val errorQuat =
            (
                bodyB.orientation * restRelativeOrientation.conjugate() *
                    bodyA.orientation.conjugate()
            ).normalized()
        return anchorError + JointMath.quatToRotationVector(errorQuat).length()
    }

    public override fun solveVelocity(dt: Float) {
        if (!active()) return
        var total = 0f
        val anchorA = JointMath.anchorWorld(bodyA, localAnchorA)
        val anchorB = JointMath.anchorWorld(bodyB, localAnchorB)
        val delta = anchorB - anchorA
        val axes = listOf(Vec3.UNIT_X, Vec3.UNIT_Y, Vec3.UNIT_Z)
        val errors = listOf(delta.x, delta.y, delta.z)
        for (i in 0..2) {
            total +=
                JointMath.solvePointAxis(
                    JointMath.PointAxisInput(
                        bodyA,
                        bodyB,
                        anchorA,
                        anchorB,
                        axes[i],
                        0f,
                        errors[i] * strength,
                        dt,
                        beta = JointMath.BETA * strength,
                    ),
                )
        }
        total +=
            JointMath.solveOrientationLock(
                bodyA,
                bodyB,
                restRelativeOrientation,
                dt,
                strength,
            )
        recordImpulse(total)
    }
}

/**
 * Cone-twist joint (ragdoll shoulder/hip): ball-socket plus a cone limit on
 * the angle between the two local axes and a twist limit about the axis.
 */
public class ConeTwistJoint(
    bodyA: RigidBody3D,
    bodyB: RigidBody3D,
    public val localAnchorA: Vec3 = Vec3.ZERO,
    public val localAnchorB: Vec3 = Vec3.ZERO,
    localAxisA: Vec3 = Vec3.UNIT_X,
    localAxisB: Vec3 = Vec3.UNIT_X,
    public val coneAngle: Float,
    public val twistAngle: Float,
) : JointBase(bodyA, bodyB) {
    public val localAxisA: Vec3 = localAxisA.normalized()
    public val localAxisB: Vec3 = localAxisB.normalized()

    init {
        require(coneAngle.isFinite() && coneAngle in 0f..3.1415927f) {
            "coneAngle must be in [0, pi], got $coneAngle"
        }
        require(twistAngle.isFinite() && twistAngle in 0f..3.1415927f) {
            "twistAngle must be in [0, pi], got $twistAngle"
        }
    }

    /** Angle between the two joint axes in world space. */
    public fun swingAngle(): Float {
        val a = bodyA.localDirectionToWorld(localAxisA).normalized()
        val b = bodyB.localDirectionToWorld(localAxisB).normalized()
        return acos(a.dot(b).coerceIn(-1f, 1f))
    }

    public override fun error(): Float {
        val anchorError =
            JointMath
                .anchorWorld(bodyA, localAnchorA)
                .distanceTo(JointMath.anchorWorld(bodyB, localAnchorB))
        return anchorError + maxOf(0f, swingAngle() - coneAngle)
    }

    public override fun solveVelocity(dt: Float) {
        if (!active()) return
        var total = 0f
        val anchorA = JointMath.anchorWorld(bodyA, localAnchorA)
        val anchorB = JointMath.anchorWorld(bodyB, localAnchorB)
        val delta = anchorB - anchorA
        val axes = listOf(Vec3.UNIT_X, Vec3.UNIT_Y, Vec3.UNIT_Z)
        val errors = listOf(delta.x, delta.y, delta.z)
        for (i in 0..2) {
            total +=
                JointMath.solvePointAxis(
                    JointMath.PointAxisInput(
                        bodyA,
                        bodyB,
                        anchorA,
                        anchorB,
                        axes[i],
                        0f,
                        errors[i],
                        dt,
                    ),
                )
        }
        val swing = swingAngle()
        if (swing > coneAngle && swing > 1e-6f) {
            val a = bodyA.localDirectionToWorld(localAxisA).normalized()
            val b = bodyB.localDirectionToWorld(localAxisB).normalized()
            val correctionAxis = a.cross(b)
            val len = correctionAxis.length()
            if (len > 1e-9f) {
                total +=
                    JointMath.solveAngularAxis(
                        bodyA,
                        bodyB,
                        correctionAxis / len,
                        0f,
                        swing - coneAngle,
                        dt,
                    )
            }
        }
        recordImpulse(total)
    }
}

/**
 * Spring-damper between two anchors, applied as forces before integration.
 * F = -(k * (dist - rest) + c * relativeSpeedAlongAxis) along the axis.
 * Optionally only pulls (rope-like elastic) or only pushes.
 */
public class SpringJoint(
    bodyA: RigidBody3D,
    bodyB: RigidBody3D,
    public val localAnchorA: Vec3 = Vec3.ZERO,
    public val localAnchorB: Vec3 = Vec3.ZERO,
    public val restLength: Float,
    public val stiffness: Float,
    public val damping: Float = 0f,
    public val pullOnly: Boolean = false,
    public val pushOnly: Boolean = false,
) : JointBase(bodyA, bodyB) {
    init {
        require(restLength.isFinite() && restLength >= 0f) {
            "restLength must be >= 0, got $restLength"
        }
        require(stiffness.isFinite() && stiffness >= 0f) {
            "stiffness must be >= 0, got $stiffness"
        }
        require(damping.isFinite() && damping >= 0f) { "damping must be >= 0, got $damping" }
        require(!(pullOnly && pushOnly)) { "pullOnly and pushOnly are mutually exclusive" }
    }

    public fun currentLength(): Float =
        JointMath
            .anchorWorld(bodyA, localAnchorA)
            .distanceTo(JointMath.anchorWorld(bodyB, localAnchorB))

    /** Stored elastic potential energy 0.5 k (dist - rest)^2. */
    public fun potentialEnergy(): Float {
        val stretch = currentLength() - restLength
        return 0.5f * stiffness * stretch * stretch
    }

    public override fun error(): Float = abs(currentLength() - restLength)

    public override fun applyForces(dt: Float) {
        if (!active()) return
        val anchorA = JointMath.anchorWorld(bodyA, localAnchorA)
        val anchorB = JointMath.anchorWorld(bodyB, localAnchorB)
        val delta = anchorB - anchorA
        val distance = delta.length()
        if (distance < 1e-9f) return
        val stretch = distance - restLength
        if (pullOnly && stretch <= 0f) return
        if (pushOnly && stretch >= 0f) return
        val direction = delta / distance
        val relativeSpeed =
            (
                bodyB.pointVelocity(anchorB) -
                    bodyA.pointVelocity(anchorA)
            ).dot(direction)
        val forceMagnitude = stiffness * stretch + damping * relativeSpeed
        val force = direction * forceMagnitude
        bodyA.applyForceAtPoint(force, anchorA)
        bodyB.applyForceAtPoint(-force, anchorB)
        recordImpulse(abs(forceMagnitude) * dt)
    }

    public override fun solveVelocity(dt: Float) {
        // Force-based joint; nothing at velocity level.
    }

    public companion object {
        /**
         * Stiffness for a target oscillation frequency: k = (2 pi f)^2 * mu,
         * where mu is the reduced mass of the pair.
         */
        public fun stiffnessForFrequency(
            frequencyHz: Float,
            massA: Float,
            massB: Float,
        ): Float {
            require(frequencyHz.isFinite() && frequencyHz > 0f) {
                "frequencyHz must be > 0, got $frequencyHz"
            }
            require(massA > 0f && massB > 0f) { "masses must be > 0" }
            val reduced =
                if (massA.isInfinite() || massB.isInfinite()) {
                    min(massA, massB)
                } else {
                    massA * massB / (massA + massB)
                }
            val omega = 2f * 3.141592653589793f * frequencyHz
            return omega * omega * reduced
        }

        /** Critical damping coefficient c = 2 sqrt(k mu) for the pair. */
        public fun criticalDamping(
            stiffness: Float,
            massA: Float,
            massB: Float,
        ): Float {
            require(stiffness.isFinite() && stiffness >= 0f) { "stiffness must be >= 0" }
            require(massA > 0f && massB > 0f) { "masses must be > 0" }
            val reduced =
                if (massA.isInfinite() || massB.isInfinite()) {
                    min(massA, massB)
                } else {
                    massA * massB / (massA + massB)
                }
            return 2f * sqrt(stiffness * reduced)
        }
    }
}

/**
 * Pulley joint: keeps dist(A, pulleyA) + ratio * dist(B, pulleyB) <= totalLength.
 * Anchors on the bodies, pulley points fixed in world space.
 */
public class PulleyJoint(
    bodyA: RigidBody3D,
    bodyB: RigidBody3D,
    public val localAnchorA: Vec3 = Vec3.ZERO,
    public val localAnchorB: Vec3 = Vec3.ZERO,
    public val pulleyPointA: Vec3,
    public val pulleyPointB: Vec3,
    public val totalLength: Float,
    public val ratio: Float = 1f,
) : JointBase(bodyA, bodyB) {
    init {
        require(pulleyPointA.isFinite() && pulleyPointB.isFinite()) {
            "pulley points must be finite"
        }
        require(totalLength.isFinite() && totalLength > 0f) {
            "totalLength must be > 0, got $totalLength"
        }
        require(ratio.isFinite() && ratio > 0f) { "ratio must be > 0, got $ratio" }
    }

    public fun currentLength(): Float =
        JointMath.anchorWorld(bodyA, localAnchorA).distanceTo(pulleyPointA) +
            ratio * JointMath.anchorWorld(bodyB, localAnchorB).distanceTo(pulleyPointB)

    public override fun error(): Float = maxOf(0f, currentLength() - totalLength)

    public override fun solveVelocity(dt: Float) {
        if (!active()) return
        val anchorA = JointMath.anchorWorld(bodyA, localAnchorA)
        val anchorB = JointMath.anchorWorld(bodyB, localAnchorB)
        val excess = currentLength() - totalLength
        if (excess <= 0f) return
        val dirA = (anchorA - pulleyPointA)
        val dirB = (anchorB - pulleyPointB)
        if (dirA.lengthSquared() < 1e-12f || dirB.lengthSquared() < 1e-12f) return
        val uA = dirA.normalized()
        val uB = dirB.normalized()
        val denom =
            JointMath.inverseEffectiveMass(bodyA, anchorA, uA) +
                ratio * ratio * JointMath.inverseEffectiveMass(bodyB, anchorB, uB)
        if (denom <= 0f) return
        val relativeSpeed =
            bodyA.pointVelocity(anchorA).dot(uA) +
                ratio * bodyB.pointVelocity(anchorB).dot(uB)
        val lambda = -(relativeSpeed + JointMath.BETA * excess / dt) / denom
        bodyA.applyImpulseAtPoint(uA * lambda, anchorA)
        bodyB.applyImpulseAtPoint(uB * (lambda * ratio), anchorB)
        recordImpulse(abs(lambda))
    }
}

/**
 * Gear joint: couples angular velocities about two axes with a ratio,
 * omegaB . axisB = -ratio * (omegaA . axisA) + phase speed offset.
 */
public class GearJoint(
    bodyA: RigidBody3D,
    bodyB: RigidBody3D,
    localAxisA: Vec3 = Vec3.UNIT_Y,
    localAxisB: Vec3 = Vec3.UNIT_Y,
    public val ratio: Float = 1f,
) : JointBase(bodyA, bodyB) {
    public val localAxisA: Vec3 = localAxisA.normalized()
    public val localAxisB: Vec3 = localAxisB.normalized()

    init {
        require(ratio.isFinite() && ratio != 0f) { "ratio must be finite and non-zero" }
    }

    public fun speedA(): Float = bodyA.angularVelocity.dot(bodyA.localDirectionToWorld(localAxisA).normalized())

    public fun speedB(): Float = bodyB.angularVelocity.dot(bodyB.localDirectionToWorld(localAxisB).normalized())

    public override fun error(): Float = abs(speedB() + ratio * speedA())

    public override fun solveVelocity(dt: Float) {
        if (!active()) return
        val axisA = bodyA.localDirectionToWorld(localAxisA).normalized()
        val axisB = bodyB.localDirectionToWorld(localAxisB).normalized()
        val denom =
            ratio * ratio * JointMath.angularInverseMass(bodyA, axisA) +
                JointMath.angularInverseMass(bodyB, axisB)
        if (denom <= 0f) return
        val lambda = -(speedB() + ratio * speedA()) / denom
        bodyB.applyAngularImpulse(axisB * lambda)
        bodyA.applyAngularImpulse(axisA * (lambda * ratio))
        recordImpulse(abs(lambda))
    }
}

/**
 * Minimal world that integrates [RigidBody3D] bodies and solves joints.
 * Order per step is fixed: spring forces, integrate, then [iterations]
 * joint solve passes. Deterministic for identical construction and inputs.
 */
public class JointWorld(
    public val gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    public val iterations: Int = 10,
) {
    private val bodyList: MutableList<RigidBody3D> = mutableListOf()
    private val jointList: MutableList<Joint> = mutableListOf()

    public var stepCount: Long = 0L
        private set

    init {
        require(gravity.isFinite()) { "gravity must be finite, got $gravity" }
        require(iterations > 0) { "iterations must be > 0, got $iterations" }
    }

    public fun addBody(body: RigidBody3D): RigidBody3D {
        require(bodyList.none { it.id == body.id }) { "duplicate body id ${body.id}" }
        bodyList.add(body)
        return body
    }

    public fun <T : Joint> addJoint(joint: T): T {
        jointList.add(joint)
        return joint
    }

    public fun removeJoint(joint: Joint): Boolean = jointList.remove(joint)

    public fun bodies(): List<RigidBody3D> = bodyList.toList()

    public fun joints(): List<Joint> = jointList.toList()

    public fun body(id: Int): RigidBody3D =
        bodyList.firstOrNull { it.id == id }
            ?: throw IllegalArgumentException("no body with id $id")

    /** Largest joint error right now; a solver-health metric for tests/tools. */
    public fun maxJointError(): Float = jointList.filter { it.enabled }.maxOfOrNull { it.error() } ?: 0f

    public fun step(dt: Float) {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite, got $dt" }
        stepCount++
        for (joint in jointList) {
            if (joint.enabled) joint.applyForces(dt)
        }
        for (body in bodyList) {
            body.integrate(dt, gravity)
        }
        repeat(iterations) {
            for (joint in jointList) {
                if (joint.enabled) joint.solveVelocity(dt)
            }
        }
    }

    /** Combined hash of all bodies in insertion order. */
    public fun stateHash(): Long {
        var hash = -3750763034362895579L
        for (body in bodyList) {
            hash = hash xor body.stateHash()
            hash *= 1099511628211L
        }
        hash = hash xor stepCount
        return hash
    }
}

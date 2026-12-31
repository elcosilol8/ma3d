package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Full rigid body with rotation: position, orientation, linear and angular
 * velocity, inertia tensor, force/torque accumulation and sleeping.
 *
 * This complements the sphere/AABB [RigidBody] used by [PhysicsWorld]: bodies
 * here are integrated standalone or by the joint solver in Constraints.kt.
 * Integration is semi-implicit Euler with quaternion derivative
 * q' = 0.5 * omega_quat * q, renormalised every step, which is stable and
 * deterministic for a fixed dt. The gyroscopic term omega x (I omega) is
 * included so torque-free precession of asymmetric bodies behaves correctly.
 *
 * Sleeping: when both speeds stay below the thresholds for
 * [sleepDelaySeconds] of simulated time the body falls asleep; integration
 * then skips it (velocities zeroed) until [wakeUp] or an impulse/force wakes
 * it. Sleeping bodies report zero kinetic energy and are skipped by island
 * updates (see Islands.kt).
 */
public enum class BodyMotionType {
    /** Fully simulated; responds to forces, torques and impulses. */
    DYNAMIC,

    /** Never moves; infinite mass and inertia. */
    STATIC,

    /** Moved by the caller setting velocity/position; pushes dynamics, is not pushed. */
    KINEMATIC,
}

public class RigidBody3D(
    public val id: Int,
    position: Vec3,
    public val mass: Float,
    public val inertia: InertiaTensor,
    orientation: Quat = Quat.IDENTITY,
    velocity: Vec3 = Vec3.ZERO,
    angularVelocity: Vec3 = Vec3.ZERO,
    public val motionType: BodyMotionType = BodyMotionType.DYNAMIC,
    public val linearDamping: Float = 0f,
    public val angularDamping: Float = 0f,
    public val gravityScale: Float = 1f,
    public val restitution: Float = 0f,
    public val friction: Float = 0.5f,
    /** Bitmask of collision layers this body belongs to (see Queries.kt filters). */
    public val layerMask: Int = 1,
) {
    public var position: Vec3 = position
        set(value) {
            require(value.isFinite()) { "position must be finite, got $value" }
            field = value
        }

    public var orientation: Quat = orientation.normalized()
        set(value) {
            require(value.isFinite()) { "orientation must be finite, got $value" }
            field = value.normalized()
        }

    public var velocity: Vec3 = velocity
        set(value) {
            require(value.isFinite()) { "velocity must be finite, got $value" }
            field = value
        }

    /** Angular velocity in world space, radians per second. */
    public var angularVelocity: Vec3 = angularVelocity
        set(value) {
            require(value.isFinite()) { "angularVelocity must be finite, got $value" }
            field = value
        }

    /** 1/mass for dynamic bodies, 0 for static/kinematic/infinite mass. */
    public val inverseMass: Float =
        if (motionType == BodyMotionType.DYNAMIC && mass.isFinite()) 1f / mass else 0f

    /** Inverse inertia in body-local space; zero tensor when immovable. */
    public val inverseInertiaLocal: InertiaTensor =
        if (motionType == BodyMotionType.DYNAMIC) inertia.inverse() else InertiaTensor.ZERO

    public var isSleeping: Boolean = false
        private set

    /** Simulated seconds spent continuously below the sleep thresholds. */
    public var sleepTimer: Float = 0f
        private set

    /** Sleep thresholds; set [canSleep] false to opt out entirely. */
    public var canSleep: Boolean = true
    public var sleepLinearThreshold: Float = 0.05f
    public var sleepAngularThreshold: Float = 0.05f
    public var sleepDelaySeconds: Float = 0.5f

    /** Axis locks: components set to 0 freeze that linear axis (2.5D games). */
    public var linearAxisLock: Vec3 = Vec3.ONE

    /** Axis locks for angular velocity components (world axes). */
    public var angularAxisLock: Vec3 = Vec3.ONE

    private var accumulatedForce: Vec3 = Vec3.ZERO
    private var accumulatedTorque: Vec3 = Vec3.ZERO

    init {
        require(id >= 0) { "id must be >= 0, got $id" }
        require(position.isFinite() && velocity.isFinite() && angularVelocity.isFinite()) {
            "position/velocity/angularVelocity must be finite"
        }
        require(mass > 0f && !mass.isNaN()) { "mass must be > 0 (or +Inf), got $mass" }
        requireMaterial(restitution, friction)
        require(linearDamping.isFinite() && linearDamping >= 0f) {
            "linearDamping must be >= 0, got $linearDamping"
        }
        require(angularDamping.isFinite() && angularDamping >= 0f) {
            "angularDamping must be >= 0, got $angularDamping"
        }
        require(gravityScale.isFinite()) { "gravityScale must be finite, got $gravityScale" }
    }

    public val isDynamic: Boolean get() = motionType == BodyMotionType.DYNAMIC

    /** World-space inverse inertia tensor at the current orientation. */
    public fun inverseInertiaWorld(): InertiaTensor = inverseInertiaLocal.rotated(orientation)

    /** World-space inertia tensor at the current orientation. */
    public fun inertiaWorld(): InertiaTensor = inertia.rotated(orientation)

    /** Transforms a body-local point to world space. */
    public fun localToWorld(localPoint: Vec3): Vec3 = position + orientation.rotate(localPoint)

    /** Transforms a world point into body-local space. */
    public fun worldToLocal(worldPoint: Vec3): Vec3 = orientation.conjugate().rotate(worldPoint - position)

    /** Rotates a body-local direction into world space (no translation). */
    public fun localDirectionToWorld(localDirection: Vec3): Vec3 = orientation.rotate(localDirection)

    /** Velocity of the material point at world position [worldPoint]. */
    public fun pointVelocity(worldPoint: Vec3): Vec3 = velocity + angularVelocity.cross(worldPoint - position)

    /** Linear momentum p = m v (zero for non-dynamic bodies). */
    public fun linearMomentum(): Vec3 = if (isDynamic && mass.isFinite()) velocity * mass else Vec3.ZERO

    /** Angular momentum about the centre of mass, world space. */
    public fun angularMomentum(): Vec3 = inertiaWorld().angularMomentum(angularVelocity)

    /** Total kinetic energy, linear plus rotational, in joules. */
    public fun kineticEnergy(): Float {
        if (!isDynamic || !mass.isFinite() || isSleeping) return 0f
        val linear = 0.5f * mass * velocity.lengthSquared()
        val rotational = inertiaWorld().rotationalEnergy(angularVelocity)
        return linear + rotational
    }

    public fun speed(): Float = velocity.length()

    public fun angularSpeed(): Float = angularVelocity.length()

    /** Queue a force at the centre of mass for the next [integrate] call. */
    public fun applyForce(force: Vec3) {
        require(force.isFinite()) { "force must be finite, got $force" }
        if (!isDynamic) return
        wakeUp()
        accumulatedForce += force
    }

    /** Queue a force applied at a world point; produces torque about the COM. */
    public fun applyForceAtPoint(
        force: Vec3,
        worldPoint: Vec3,
    ) {
        require(force.isFinite() && worldPoint.isFinite()) {
            "force/worldPoint must be finite"
        }
        if (!isDynamic) return
        wakeUp()
        accumulatedForce += force
        accumulatedTorque += (worldPoint - position).cross(force)
    }

    /** Queue a pure torque (world space) for the next [integrate] call. */
    public fun applyTorque(torque: Vec3) {
        require(torque.isFinite()) { "torque must be finite, got $torque" }
        if (!isDynamic) return
        wakeUp()
        accumulatedTorque += torque
    }

    /** Instantaneous linear impulse at the centre of mass. */
    public fun applyImpulse(impulse: Vec3) {
        require(impulse.isFinite()) { "impulse must be finite, got $impulse" }
        if (!isDynamic || inverseMass == 0f) return
        wakeUp()
        velocity += impulse * inverseMass
        applyAxisLocks()
    }

    /** Instantaneous impulse at a world point; changes linear and angular velocity. */
    public fun applyImpulseAtPoint(
        impulse: Vec3,
        worldPoint: Vec3,
    ) {
        require(impulse.isFinite() && worldPoint.isFinite()) {
            "impulse/worldPoint must be finite"
        }
        if (!isDynamic || inverseMass == 0f) return
        wakeUp()
        velocity += impulse * inverseMass
        val angularImpulse = (worldPoint - position).cross(impulse)
        angularVelocity += inverseInertiaWorld().angularMomentum(angularImpulse)
        applyAxisLocks()
    }

    /** Instantaneous angular impulse (world space). */
    public fun applyAngularImpulse(angularImpulse: Vec3) {
        require(angularImpulse.isFinite()) { "angularImpulse must be finite" }
        if (!isDynamic) return
        wakeUp()
        angularVelocity += inverseInertiaWorld().angularMomentum(angularImpulse)
        applyAxisLocks()
    }

    /**
     * Effective mass along [direction] for an impulse applied at [worldPoint]:
     * 1 / (invMass + n . ((I^-1 (r x n)) x r)). The core quantity every
     * contact/joint solver needs; returns 0 for immovable bodies.
     */
    public fun effectiveMassAtPoint(
        worldPoint: Vec3,
        direction: Vec3,
    ): Float {
        if (!isDynamic || inverseMass == 0f) return 0f
        val n = direction.normalized()
        val r = worldPoint - position
        val angularPart = inverseInertiaWorld().angularMomentum(r.cross(n)).cross(r)
        val denom = inverseMass + n.dot(angularPart)
        return if (denom > 0f) 1f / denom else 0f
    }

    public fun wakeUp() {
        if (isSleeping) {
            isSleeping = false
        }
        sleepTimer = 0f
    }

    /** Forces the body asleep immediately, zeroing velocities. */
    public fun sleep() {
        if (!isDynamic) return
        isSleeping = true
        velocity = Vec3.ZERO
        angularVelocity = Vec3.ZERO
        accumulatedForce = Vec3.ZERO
        accumulatedTorque = Vec3.ZERO
    }

    /**
     * Advances the body by [dt] seconds under [gravity] plus accumulated
     * forces/torques, then clears the accumulators. Static bodies do nothing;
     * kinematic bodies move with their current velocity; sleeping dynamic
     * bodies stay put (accumulators are still cleared).
     */
    public fun integrate(
        dt: Float,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    ) {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite, got $dt" }
        require(gravity.isFinite()) { "gravity must be finite, got $gravity" }
        val force = accumulatedForce
        val torque = accumulatedTorque
        accumulatedForce = Vec3.ZERO
        accumulatedTorque = Vec3.ZERO
        when (motionType) {
            BodyMotionType.STATIC -> return
            BodyMotionType.KINEMATIC -> {
                position += velocity * dt
                integrateOrientation(dt)
                return
            }
            BodyMotionType.DYNAMIC -> Unit
        }
        if (isSleeping) return

        // Linear: a = g * scale + F / m, semi-implicit Euler.
        val acceleration = gravity * gravityScale + force * inverseMass
        velocity += acceleration * dt
        if (linearDamping > 0f) {
            velocity *= max(0f, 1f - linearDamping * dt)
        }

        // Angular: alpha = I^-1 (tau - omega x (I omega)) in world space.
        val inertiaW = inertiaWorld()
        val gyroscopic = angularVelocity.cross(inertiaW.angularMomentum(angularVelocity))
        val alpha = inverseInertiaWorld().angularMomentum(torque - gyroscopic)
        angularVelocity += alpha * dt
        if (angularDamping > 0f) {
            angularVelocity *= max(0f, 1f - angularDamping * dt)
        }
        applyAxisLocks()

        position += velocity * dt
        integrateOrientation(dt)
        updateSleep(dt)
    }

    private fun integrateOrientation(dt: Float) {
        val w = angularVelocity
        if (w.lengthSquared() <= 0f) return
        // q' = 0.5 * omega_quat * q
        val omegaQuat = Quat(w.x, w.y, w.z, 0f)
        val dq = omegaQuat * orientation
        orientation =
            Quat(
                orientation.x + 0.5f * dt * dq.x,
                orientation.y + 0.5f * dt * dq.y,
                orientation.z + 0.5f * dt * dq.z,
                orientation.w + 0.5f * dt * dq.w,
            )
    }

    private fun applyAxisLocks() {
        velocity =
            Vec3(
                velocity.x * linearAxisLock.x,
                velocity.y * linearAxisLock.y,
                velocity.z * linearAxisLock.z,
            )
        angularVelocity =
            Vec3(
                angularVelocity.x * angularAxisLock.x,
                angularVelocity.y * angularAxisLock.y,
                angularVelocity.z * angularAxisLock.z,
            )
    }

    private fun updateSleep(dt: Float) {
        if (!canSleep) {
            sleepTimer = 0f
            return
        }
        val quiet =
            speed() < sleepLinearThreshold &&
                angularSpeed() < sleepAngularThreshold
        if (quiet) {
            sleepTimer += dt
            if (sleepTimer >= sleepDelaySeconds) sleep()
        } else {
            sleepTimer = 0f
        }
    }

    /** FNV-1a hash of the dynamic state, for determinism/replay checks. */
    public fun stateHash(): Long {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            var v = value
            repeat(8) {
                hash = hash xor (v and 0xFFL)
                hash *= 1099511628211L
                v = v ushr 8
            }
        }
        mix(id.toLong())
        mix(position.x.toRawBits().toLong())
        mix(position.y.toRawBits().toLong())
        mix(position.z.toRawBits().toLong())
        mix(orientation.x.toRawBits().toLong())
        mix(orientation.y.toRawBits().toLong())
        mix(orientation.z.toRawBits().toLong())
        mix(orientation.w.toRawBits().toLong())
        mix(velocity.x.toRawBits().toLong())
        mix(velocity.y.toRawBits().toLong())
        mix(velocity.z.toRawBits().toLong())
        mix(angularVelocity.x.toRawBits().toLong())
        mix(angularVelocity.y.toRawBits().toLong())
        mix(angularVelocity.z.toRawBits().toLong())
        mix(if (isSleeping) 1L else 0L)
        return hash
    }

    override fun toString(): String =
        "RigidBody3D(id=$id, type=$motionType, position=$position, velocity=$velocity, " +
            "angularVelocity=$angularVelocity, sleeping=$isSleeping)"

    public companion object {
        /** Convenience factory: dynamic sphere body with solid-sphere inertia. */
        public fun sphere(
            id: Int,
            position: Vec3,
            radius: Float,
            mass: Float = 1f,
            velocity: Vec3 = Vec3.ZERO,
            restitution: Float = 0f,
            friction: Float = 0.5f,
        ): RigidBody3D =
            RigidBody3D(
                id = id,
                position = position,
                mass = mass,
                inertia = InertiaTensor.solidSphere(mass, radius),
                velocity = velocity,
                restitution = restitution,
                friction = friction,
            )

        /** Convenience factory: dynamic box body with solid-box inertia. */
        public fun box(
            id: Int,
            position: Vec3,
            halfExtents: Vec3,
            mass: Float = 1f,
            orientation: Quat = Quat.IDENTITY,
            velocity: Vec3 = Vec3.ZERO,
            restitution: Float = 0f,
            friction: Float = 0.5f,
        ): RigidBody3D =
            RigidBody3D(
                id = id,
                position = position,
                mass = mass,
                inertia = InertiaTensor.solidBox(mass, halfExtents),
                orientation = orientation,
                velocity = velocity,
                restitution = restitution,
                friction = friction,
            )

        /** Immovable body anchored at [position] (joint anchor, static geometry). */
        public fun staticBody(
            id: Int,
            position: Vec3,
        ): RigidBody3D =
            RigidBody3D(
                id = id,
                position = position,
                mass = Float.POSITIVE_INFINITY,
                inertia = InertiaTensor.ZERO,
                motionType = BodyMotionType.STATIC,
            )

        /** Speed below which a body is considered at rest for gameplay queries. */
        public fun isAtRest(
            body: RigidBody3D,
            epsilon: Float = 1e-4f,
        ): Boolean =
            body.isSleeping ||
                (body.speed() <= epsilon && body.angularSpeed() <= epsilon)

        /** Centre of mass of a set of dynamic bodies (mass weighted). */
        public fun centreOfMass(bodies: List<RigidBody3D>): Vec3 {
            require(bodies.isNotEmpty()) { "centreOfMass needs at least one body" }
            var total = 0f
            var weighted = Vec3.ZERO
            for (body in bodies) {
                if (body.isDynamic && body.mass.isFinite()) {
                    total += body.mass
                    weighted += body.position * body.mass
                }
            }
            require(total > 0f) { "no finite-mass dynamic bodies in list" }
            return weighted / total
        }

        /** Total linear momentum of a set of bodies. */
        public fun totalMomentum(bodies: List<RigidBody3D>): Vec3 {
            var sum = Vec3.ZERO
            for (body in bodies) sum += body.linearMomentum()
            return sum
        }

        /** Total kinetic energy of a set of bodies. */
        public fun totalKineticEnergy(bodies: List<RigidBody3D>): Float {
            var sum = 0f
            for (body in bodies) sum += body.kineticEnergy()
            return sum
        }

        /** Angular speed needed for a rim point at [radius] to move at [rimSpeed]. */
        public fun angularSpeedForRimSpeed(
            rimSpeed: Float,
            radius: Float,
        ): Float {
            require(radius.isFinite() && radius > 0f) { "radius must be > 0, got $radius" }
            require(rimSpeed.isFinite()) { "rimSpeed must be finite, got $rimSpeed" }
            return rimSpeed / radius
        }

        /** Rolling-without-slipping check: |v - omega x r_contact| <= epsilon. */
        public fun rollingSlip(
            body: RigidBody3D,
            contactPoint: Vec3,
        ): Float = body.pointVelocity(contactPoint).length()

        internal fun sqrtOrZero(value: Float): Float = if (value > 0f) sqrt(value) else 0f
    }
}

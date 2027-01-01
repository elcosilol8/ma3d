package dev.ma3d.physics

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * First-class deterministic 2D physics (the 2D flagship game does not run on
 * a flattened 3D world).
 *
 * Model:
 * - Bodies are circles or oriented boxes with real rotation, torque and
 *   inertia; static segments act as one-sided-feeling terrain edges with a
 *   small radius (capsule edges), the usual platformer ground primitive.
 * - Solver: sequential impulses with accumulated-impulse clamping, warm
 *   starting from the previous step's contact cache, Coulomb friction with
 *   separate static/dynamic coefficients, restitution only above an impact
 *   threshold, and Baumgarte positional bias with slop. Distance and
 *   revolute joints solve in the same iteration loop.
 * - Sleeping is island-based: bodies linked by contacts/joints sleep and
 *   wake as one island, so a resting stack costs nothing and never jitters.
 * - CCD: fast circles sweep analytically against static circles, boxes and
 *   segments and stop at the earliest time of impact inside the step, so a
 *   bullet-speed body cannot tunnel through thin terrain.
 * - Determinism: bodies, statics and contacts are always processed in
 *   ascending id order, contact pairs are sorted, and no hash-map iteration
 *   influences the result. Same construction + same inputs => identical
 *   [PhysicsWorld2D.stateHash] every step, which is what snapshot/rollback
 *   and replay verification build on.
 */

public enum class BodyType2D {
    DYNAMIC,
    STATIC,
    KINEMATIC,
}

public sealed interface Shape2D {
    public data class Circle(
        public val radius: Float,
    ) : Shape2D {
        init {
            require(radius.isFinite() && radius > 0f) { "circle radius must be > 0, got $radius" }
        }
    }

    public data class Box(
        public val halfExtents: Vec2,
    ) : Shape2D {
        init {
            require(halfExtents.isFinite() && halfExtents.x > 0f && halfExtents.y > 0f) {
                "box half extents must be positive, got $halfExtents"
            }
        }
    }
}

/**
 * Surface material; friction combines by geometric mean and restitution
 * by maximum (Box2D-style), so a bouncy body bounces off plain ground.
 */
public data class PhysicsMaterial2D(
    public val staticFriction: Float = 0.6f,
    public val dynamicFriction: Float = 0.45f,
    public val restitution: Float = 0f,
    public val density: Float = 1f,
) {
    init {
        require(staticFriction.isFinite() && staticFriction >= 0f) { "staticFriction must be >= 0" }
        require(dynamicFriction.isFinite() && dynamicFriction >= 0f) { "dynamicFriction must be >= 0" }
        require(restitution.isFinite() && restitution in 0f..1f) { "restitution must be in [0, 1]" }
        require(density.isFinite() && density > 0f) { "density must be > 0" }
    }

    public fun combinedWith(other: PhysicsMaterial2D): PhysicsMaterial2D =
        PhysicsMaterial2D(
            staticFriction = sqrt(staticFriction * other.staticFriction),
            dynamicFriction = sqrt(dynamicFriction * other.dynamicFriction),
            restitution = max(restitution, other.restitution),
            density = density,
        )

    public companion object {
        public val DEFAULT: PhysicsMaterial2D = PhysicsMaterial2D()
        public val ICE: PhysicsMaterial2D = PhysicsMaterial2D(0.05f, 0.03f, 0f, 0.9f)
        public val RUBBER: PhysicsMaterial2D = PhysicsMaterial2D(1.1f, 0.9f, 0.55f, 1.1f)
        public val WOOD: PhysicsMaterial2D = PhysicsMaterial2D(0.55f, 0.4f, 0.1f, 0.7f)
        public val STEEL: PhysicsMaterial2D = PhysicsMaterial2D(0.35f, 0.25f, 0.2f, 7.8f)
        public val BOUNCY: PhysicsMaterial2D = PhysicsMaterial2D(0.4f, 0.3f, 0.92f, 0.5f)
    }
}

/** Static terrain edge: a capsule spine from [a] to [b] with [radius]. */
public data class SegmentCollider2D(
    public val a: Vec2,
    public val b: Vec2,
    public val radius: Float = 0.02f,
    public val material: PhysicsMaterial2D = PhysicsMaterial2D.DEFAULT,
    public val layer: Int = -1,
    public val mask: Int = -1,
) {
    init {
        require(a.isFinite() && b.isFinite()) { "segment endpoints must be finite" }
        require(a.distanceTo(b) > 1e-6f) { "segment must have non-zero length" }
        require(radius.isFinite() && radius >= 0f) { "segment radius must be >= 0" }
    }

    public fun closestPoint(point: Vec2): Vec2 {
        val ab = b - a
        val t = ((point - a).dot(ab) / ab.lengthSquared()).coerceIn(0f, 1f)
        return a + ab * t
    }

    public fun normal(): Vec2 {
        val d = (b - a).normalized()
        return Vec2(-d.y, d.x)
    }
}

private fun cross2(
    a: Vec2,
    b: Vec2,
): Float = a.x * b.y - a.y * b.x

private fun crossScalarVec(
    scalar: Float,
    v: Vec2,
): Vec2 = Vec2(-scalar * v.y, scalar * v.x)

private fun rotate2(
    v: Vec2,
    cosAngle: Float,
    sinAngle: Float,
): Vec2 = Vec2(v.x * cosAngle - v.y * sinAngle, v.x * sinAngle + v.y * cosAngle)

@Suppress("LongParameterList") // body state record, created via world factories
public class Body2D internal constructor(
    public val id: Int,
    public val shape: Shape2D,
    public val type: BodyType2D,
    position: Vec2,
    public val material: PhysicsMaterial2D,
    public val gravityScale: Float,
    public val linearDamping: Float,
    public val angularDamping: Float,
    public val fixedRotation: Boolean,
    public val isSensor: Boolean,
    public val layer: Int,
    public val mask: Int,
    public val ccdEnabled: Boolean,
    massOverride: Float?,
) {
    public var position: Vec2 = position
        set(value) {
            require(value.isFinite()) { "position must be finite, got $value" }
            field = value
        }

    public var angle: Float = 0f
        set(value) {
            require(value.isFinite()) { "angle must be finite, got $value" }
            field = value
        }

    public var velocity: Vec2 = Vec2.ZERO
        set(value) {
            require(value.isFinite()) { "velocity must be finite, got $value" }
            field = value
        }

    public var angularVelocity: Float = 0f
        set(value) {
            require(value.isFinite()) { "angularVelocity must be finite, got $value" }
            field = value
        }

    public val mass: Float =
        when {
            type != BodyType2D.DYNAMIC -> Float.POSITIVE_INFINITY
            massOverride != null -> massOverride
            else -> material.density * area()
        }

    public val inverseMass: Float = if (mass.isInfinite()) 0f else 1f / mass

    public val inertia: Float =
        when {
            type != BodyType2D.DYNAMIC || fixedRotation -> Float.POSITIVE_INFINITY
            shape is Shape2D.Circle -> 0.5f * mass * shape.radius * shape.radius
            shape is Shape2D.Box -> {
                val w = shape.halfExtents.x * 2f
                val h = shape.halfExtents.y * 2f
                mass * (w * w + h * h) / 12f
            }
            else -> Float.POSITIVE_INFINITY
        }

    public val inverseInertia: Float = if (inertia.isInfinite()) 0f else 1f / inertia

    public var isSleeping: Boolean = false
        internal set

    public var isRemoved: Boolean = false
        internal set

    internal var sleepTimer: Float = 0f
    internal var pseudoVelocity: Vec2 = Vec2.ZERO
    internal var pseudoAngularVelocity: Float = 0f
    internal var force: Vec2 = Vec2.ZERO
    internal var torque: Float = 0f

    public val isDynamic: Boolean get() = type == BodyType2D.DYNAMIC

    public fun area(): Float =
        when (shape) {
            is Shape2D.Circle -> PI_F * shape.radius * shape.radius
            is Shape2D.Box -> shape.halfExtents.x * shape.halfExtents.y * 4f
        }

    /** Bounding radius around [position]; used by broadphase and CCD gates. */
    public fun boundingRadius(): Float =
        when (shape) {
            is Shape2D.Circle -> shape.radius
            is Shape2D.Box -> shape.halfExtents.length()
        }

    public fun localToWorld(local: Vec2): Vec2 = position + rotate2(local, cos(angle), sin(angle))

    public fun worldToLocal(world: Vec2): Vec2 = rotate2(world - position, cos(angle), -sin(angle))

    public fun pointVelocity(worldPoint: Vec2): Vec2 = velocity + crossScalarVec(angularVelocity, worldPoint - position)

    public fun kineticEnergy(): Float {
        if (!isDynamic) return 0f
        return 0.5f * mass * velocity.lengthSquared() +
            0.5f * inertia * angularVelocity * angularVelocity
    }

    public fun applyForce(value: Vec2) {
        require(value.isFinite()) { "force must be finite" }
        if (!isDynamic) return
        wakeUp()
        force += value
    }

    public fun applyForceAtPoint(
        value: Vec2,
        worldPoint: Vec2,
    ) {
        applyForce(value)
        if (isDynamic) torque += cross2(worldPoint - position, value)
    }

    public fun applyTorque(value: Float) {
        require(value.isFinite()) { "torque must be finite" }
        if (!isDynamic) return
        wakeUp()
        torque += value
    }

    public fun applyImpulse(value: Vec2) {
        require(value.isFinite()) { "impulse must be finite" }
        if (!isDynamic) return
        wakeUp()
        velocity += value * inverseMass
    }

    public fun applyImpulseAtPoint(
        value: Vec2,
        worldPoint: Vec2,
    ) {
        require(value.isFinite()) { "impulse must be finite" }
        if (!isDynamic) return
        wakeUp()
        velocity += value * inverseMass
        angularVelocity += inverseInertia * cross2(worldPoint - position, value)
    }

    public fun applyAngularImpulse(value: Float) {
        require(value.isFinite()) { "angular impulse must be finite" }
        if (!isDynamic) return
        wakeUp()
        angularVelocity += inverseInertia * value
    }

    public fun wakeUp() {
        if (isSleeping) {
            isSleeping = false
        }
        sleepTimer = 0f
    }

    public fun sleep() {
        if (!isDynamic) return
        isSleeping = true
        velocity = Vec2.ZERO
        angularVelocity = 0f
        force = Vec2.ZERO
        torque = 0f
    }

    internal fun integrateForces(
        gravity: Vec2,
        dt: Float,
    ) {
        if (!isDynamic || isSleeping) return
        velocity += (gravity * gravityScale + force * inverseMass) * dt
        angularVelocity += torque * inverseInertia * dt
        val linearFactor = 1f / (1f + dt * linearDamping)
        val angularFactor = 1f / (1f + dt * angularDamping)
        velocity *= linearFactor
        angularVelocity *= angularFactor
        force = Vec2.ZERO
        torque = 0f
    }

    internal fun integratePositions(dt: Float) {
        if (type == BodyType2D.STATIC || isSleeping) return
        position += velocity * dt
        angle += angularVelocity * dt
    }

    override fun toString(): String = "Body2D(id=$id, type=$type, position=$position, angle=$angle)"

    private companion object {
        const val PI_F: Float = 3.1415927f
    }
}

public sealed interface Joint2D {
    public val bodyA: Body2D
    public val bodyB: Body2D

    /** Keeps the anchor distance at [restLength]; [stiffness] 1 = rigid rod. */
    public data class Distance(
        override val bodyA: Body2D,
        override val bodyB: Body2D,
        public val anchorA: Vec2 = Vec2.ZERO,
        public val anchorB: Vec2 = Vec2.ZERO,
        public val restLength: Float,
        public val stiffness: Float = 1f,
        public val damping: Float = 0f,
    ) : Joint2D {
        init {
            require(restLength.isFinite() && restLength >= 0f) { "restLength must be >= 0" }
            require(stiffness.isFinite() && stiffness in 0f..1f) { "stiffness must be in [0, 1]" }
            require(damping.isFinite() && damping >= 0f) { "damping must be >= 0" }
        }
    }

    /** Pins two local anchors together (a hinge in the plane). */
    public data class Revolute(
        override val bodyA: Body2D,
        override val bodyB: Body2D,
        public val anchorA: Vec2 = Vec2.ZERO,
        public val anchorB: Vec2 = Vec2.ZERO,
        public val enableMotor: Boolean = false,
        public val motorSpeed: Float = 0f,
        public val maxMotorTorque: Float = 0f,
    ) : Joint2D {
        init {
            require(motorSpeed.isFinite()) { "motorSpeed must be finite" }
            require(maxMotorTorque.isFinite() && maxMotorTorque >= 0f) { "maxMotorTorque must be >= 0" }
        }
    }
}

public enum class ContactEventKind2D {
    BEGIN,
    END,
}

public data class ContactEvent2D(
    public val kind: ContactEventKind2D,
    public val bodyA: Int,
    public val bodyB: Int,
    /** True when either side is a sensor (overlap only, no response). */
    public val isSensor: Boolean,
)

public data class Contact2D(
    public val bodyA: Int,
    /** -1 when the other side is a static segment ([segmentIndex] is set). */
    public val bodyB: Int,
    public val segmentIndex: Int,
    /** Unit normal pointing from A toward B (the direction B is pushed). */
    public val normal: Vec2,
    public val penetration: Float,
    public val point: Vec2,
    /** Approach speed before solving (>= 0); drives impact sounds/damage. */
    public val impactSpeed: Float,
)

public data class RayHit2D(
    public val bodyId: Int,
    public val segmentIndex: Int,
    public val point: Vec2,
    public val normal: Vec2,
    public val distance: Float,
    public val fraction: Float,
)

public data class BodyState2D(
    public val id: Int,
    public val position: Vec2,
    public val angle: Float,
    public val velocity: Vec2,
    public val angularVelocity: Float,
    public val sleeping: Boolean,
    public val removed: Boolean,
    public val sleepTimer: Float = 0f,
)

public data class PhysicsSnapshot2D(
    public val step: Long,
    public val bodies: List<BodyState2D>,
    public val checksum: Long,
    /** Warm-start impulses by contact key; part of exact solver state. */
    public val warmStart: Map<Long, Pair<Float, Float>> = emptyMap(),
)

public data class PhysicsConfig2D(
    public val gravity: Vec2 = Vec2(0f, -9.81f),
    public val fixedTimeStep: Float = 1f / 60f,
    public val velocityIterations: Int = 10,
    public val positionIterations: Int = 8,
    public val slop: Float = 0.005f,
    public val baumgarte: Float = 0.35f,
    public val restitutionThreshold: Float = 1f,
    public val sleepLinearThreshold: Float = 0.08f,
    public val sleepAngularThreshold: Float = 0.08f,
    public val sleepDelaySeconds: Float = 0.5f,
    public val allowSleep: Boolean = true,
    /** Cap on Baumgarte bias velocity so deep penetration cannot launch bodies. */
    public val maxBiasVelocity: Float = 3f,
) {
    init {
        require(gravity.isFinite()) { "gravity must be finite" }
        require(fixedTimeStep.isFinite() && fixedTimeStep > 0f) { "fixedTimeStep must be > 0" }
        require(velocityIterations >= 1 && positionIterations >= 0) { "iterations invalid" }
        require(slop >= 0f && baumgarte in 0f..1f) { "slop/baumgarte invalid" }
    }
}

private class SolverContact(
    val a: Body2D,
    val b: Body2D?,
    val segmentIndex: Int,
    val normal: Vec2,
    val penetration: Float,
    val point: Vec2,
    val material: PhysicsMaterial2D,
    val feature: Int,
) {
    var normalImpulse: Float = 0f
    var pseudoNormalImpulse: Float = 0f
    var tangentImpulse: Float = 0f
    var massNormal: Float = 0f
    var massTangent: Float = 0f
    var bias: Float = 0f
    var restitutionBias: Float = 0f
    var impactSpeed: Float = 0f
    var rA: Vec2 = Vec2.ZERO
    var rB: Vec2 = Vec2.ZERO
    var pairPointCount: Int = 1
}

@Suppress("TooManyFunctions") // one cohesive world: factories, step, queries, snapshot
public class PhysicsWorld2D(
    public val config: PhysicsConfig2D = PhysicsConfig2D(),
) {
    private val bodies: MutableList<Body2D> = mutableListOf()
    private val segments: MutableList<SegmentCollider2D> = mutableListOf()
    private val joints: MutableList<Joint2D> = mutableListOf()
    private var accumulator: Float = 0f
    private var lastContacts: List<Contact2D> = emptyList()
    private var lastEvents: List<ContactEvent2D> = emptyList()
    private var previousPairs: Set<Pair<Int, Int>> = emptySet()
    private var warmStart: Map<Long, Pair<Float, Float>> = emptyMap()

    public var stepCount: Long = 0L
        private set

    @Suppress("LongParameterList") // factory mirroring the body record
    public fun addBody(
        shape: Shape2D,
        position: Vec2,
        type: BodyType2D = BodyType2D.DYNAMIC,
        material: PhysicsMaterial2D = PhysicsMaterial2D.DEFAULT,
        angle: Float = 0f,
        velocity: Vec2 = Vec2.ZERO,
        angularVelocity: Float = 0f,
        gravityScale: Float = 1f,
        linearDamping: Float = 0f,
        angularDamping: Float = 0f,
        fixedRotation: Boolean = false,
        isSensor: Boolean = false,
        layer: Int = -1,
        mask: Int = -1,
        ccdEnabled: Boolean = false,
        mass: Float? = null,
    ): Body2D {
        require(position.isFinite() && velocity.isFinite()) { "position/velocity must be finite" }
        require(mass == null || (mass.isFinite() && mass > 0f)) { "mass must be > 0" }
        val body =
            Body2D(
                id = bodies.size,
                shape = shape,
                type = type,
                position = position,
                material = material,
                gravityScale = gravityScale,
                linearDamping = linearDamping,
                angularDamping = angularDamping,
                fixedRotation = fixedRotation,
                isSensor = isSensor,
                layer = layer,
                mask = mask,
                ccdEnabled = ccdEnabled,
                massOverride = mass,
            )
        body.angle = angle
        body.velocity = velocity
        body.angularVelocity = angularVelocity
        bodies.add(body)
        return body
    }

    public fun addCircle(
        position: Vec2,
        radius: Float,
        type: BodyType2D = BodyType2D.DYNAMIC,
        material: PhysicsMaterial2D = PhysicsMaterial2D.DEFAULT,
        velocity: Vec2 = Vec2.ZERO,
        ccdEnabled: Boolean = false,
        isSensor: Boolean = false,
    ): Body2D =
        addBody(
            Shape2D.Circle(radius),
            position,
            type,
            material,
            velocity = velocity,
            ccdEnabled = ccdEnabled,
            isSensor = isSensor,
        )

    public fun addBox(
        position: Vec2,
        halfExtents: Vec2,
        type: BodyType2D = BodyType2D.DYNAMIC,
        material: PhysicsMaterial2D = PhysicsMaterial2D.DEFAULT,
        angle: Float = 0f,
        velocity: Vec2 = Vec2.ZERO,
    ): Body2D = addBody(Shape2D.Box(halfExtents), position, type, material, angle = angle, velocity = velocity)

    /** Static ground/wall box centred at [position]. */
    public fun addStaticBox(
        position: Vec2,
        halfExtents: Vec2,
        material: PhysicsMaterial2D = PhysicsMaterial2D.DEFAULT,
        angle: Float = 0f,
    ): Body2D = addBox(position, halfExtents, BodyType2D.STATIC, material, angle)

    public fun addSegment(segment: SegmentCollider2D): Int {
        segments.add(segment)
        return segments.size - 1
    }

    /** A chain of terrain segments through [points] (a heightfield edge). */
    public fun addSegmentChain(
        points: List<Vec2>,
        material: PhysicsMaterial2D = PhysicsMaterial2D.DEFAULT,
        radius: Float = 0.02f,
    ): List<Int> {
        require(points.size >= 2) { "segment chain needs at least two points" }
        return points.zipWithNext().map { (a, b) -> addSegment(SegmentCollider2D(a, b, radius, material)) }
    }

    public fun addJoint(joint: Joint2D): Joint2D {
        require(joint.bodyA !== joint.bodyB) { "joint bodies must differ" }
        joints.add(joint)
        return joint
    }

    public fun removeJoint(joint: Joint2D): Boolean = joints.remove(joint)

    public fun bodies(): List<Body2D> = bodies.filter { !it.isRemoved }

    public fun body(id: Int): Body2D {
        require(id in bodies.indices) { "unknown body id $id" }
        return bodies[id]
    }

    public fun removeBody(id: Int): Boolean {
        if (id !in bodies.indices || bodies[id].isRemoved) return false
        bodies[id].isRemoved = true
        bodies[id].velocity = Vec2.ZERO
        joints.removeAll { it.bodyA.id == id || it.bodyB.id == id }
        // Neighbours may have been resting on it: wake everything dynamic so
        // no island stays asleep floating over a vanished support.
        for (other in bodies) {
            if (other.isDynamic && !other.isRemoved) other.wakeUp()
        }
        return true
    }

    public fun segments(): List<SegmentCollider2D> = segments.toList()

    public fun contacts(): List<Contact2D> = lastContacts

    public fun events(): List<ContactEvent2D> = lastEvents

    public fun awakeBodyCount(): Int = bodies.count { it.isDynamic && !it.isRemoved && !it.isSleeping }

    public fun sleepingBodyCount(): Int = bodies.count { it.isDynamic && !it.isRemoved && it.isSleeping }

    /** Advances by whole fixed steps; returns how many ran. */
    public fun advance(frameSeconds: Float): Int {
        require(frameSeconds.isFinite() && frameSeconds >= 0f) { "frameSeconds must be >= 0" }
        accumulator += frameSeconds
        var steps = 0
        while (accumulator >= config.fixedTimeStep - ACCUMULATOR_EPSILON) {
            step()
            accumulator -= config.fixedTimeStep
            steps++
            if (steps >= MAX_STEPS_PER_ADVANCE) {
                accumulator = 0f
                break
            }
        }
        if (accumulator < 0f) accumulator = 0f
        return steps
    }

    public fun step() {
        val dt = config.fixedTimeStep
        val alive = bodies.filter { !it.isRemoved }
        for (body in alive) body.integrateForces(config.gravity, dt)
        applyCcd(alive, dt)
        for (body in alive) body.integratePositions(dt)

        val solverContacts = generateContacts(alive)
        prepareContacts(solverContacts, dt)
        repeat(config.velocityIterations) {
            solveJoints(dt)
            for (contact in solverContacts) solveContactVelocity(contact)
        }
        // Split impulse: positional correction runs on pseudo velocities
        // so Baumgarte bias never injects energy into real velocities.
        repeat(config.positionIterations) {
            for (contact in solverContacts) solveContactPseudoVelocity(contact)
        }
        for (body in alive) {
            if (body.type != BodyType2D.STATIC && !body.isSleeping) {
                body.position += body.pseudoVelocity * dt
                body.angle += body.pseudoAngularVelocity * dt
            }
            body.pseudoVelocity = Vec2.ZERO
            body.pseudoAngularVelocity = 0f
        }
        storeWarmStart(solverContacts)
        updateSleeping(alive, solverContacts, dt)
        publishContactsAndEvents(solverContacts)
        stepCount++
    }

    private fun layersCollide(
        layerA: Int,
        maskA: Int,
        layerB: Int,
        maskB: Int,
    ): Boolean = (layerA and maskB) != 0 && (layerB and maskA) != 0

    private fun generateContacts(alive: List<Body2D>): MutableList<SolverContact> {
        val result = mutableListOf<SolverContact>()
        for (i in alive.indices) {
            val a = alive[i]
            for (j in i + 1 until alive.size) {
                val b = alive[j]
                if (!a.isDynamic && !b.isDynamic) continue
                if (a.isSleeping && b.isSleeping) continue
                if (!layersCollide(a.layer, a.mask, b.layer, b.mask)) continue
                val reach = a.boundingRadius() + b.boundingRadius()
                if (a.position.distanceTo(b.position) > reach) continue
                collidePair(a, b, result)
            }
            if (a.isDynamic) {
                for ((index, segment) in segments.withIndex()) {
                    if (!layersCollide(a.layer, a.mask, segment.layer, segment.mask)) continue
                    collideSegment(a, segment, index, result)
                }
            }
        }
        result.sortWith(compareBy({ it.a.id }, { it.b?.id ?: Int.MAX_VALUE }, { it.segmentIndex }, { it.feature }))
        return result
    }

    private fun addContact(
        out: MutableList<SolverContact>,
        a: Body2D,
        b: Body2D?,
        segmentIndex: Int,
        normal: Vec2,
        penetration: Float,
        point: Vec2,
        material: PhysicsMaterial2D,
        feature: Int,
    ) {
        if (penetration <= 0f || normal.lengthSquared() < 1e-12f) return
        out.add(SolverContact(a, b, segmentIndex, normal.normalized(), penetration, point, material, feature))
    }

    private fun collidePair(
        a: Body2D,
        b: Body2D,
        out: MutableList<SolverContact>,
    ) {
        val material = a.material.combinedWith(b.material)
        val shapeA = a.shape
        val shapeB = b.shape
        when {
            shapeA is Shape2D.Circle && shapeB is Shape2D.Circle -> {
                val delta = b.position - a.position
                val distance = delta.length()
                val penetration = shapeA.radius + shapeB.radius - distance
                if (penetration > 0f) {
                    val normal = if (distance > 1e-9f) delta / distance else Vec2(1f, 0f)
                    addContact(out, a, b, -1, normal, penetration, a.position + normal * shapeA.radius, material, 0)
                }
            }
            shapeA is Shape2D.Circle && shapeB is Shape2D.Box ->
                collideCircleBox(a, shapeA.radius, b, shapeB, material, out, flip = false)
            shapeA is Shape2D.Box && shapeB is Shape2D.Circle ->
                collideCircleBox(b, shapeB.radius, a, shapeA, material, out, flip = true)
            shapeA is Shape2D.Box && shapeB is Shape2D.Box ->
                collideBoxBox(a, shapeA, b, shapeB, material, out)
        }
    }

    /** Normal produced points from the box toward the circle. */
    private fun collideCircleBox(
        circle: Body2D,
        radius: Float,
        box: Body2D,
        boxShape: Shape2D.Box,
        material: PhysicsMaterial2D,
        out: MutableList<SolverContact>,
        flip: Boolean,
    ) {
        val local = box.worldToLocal(circle.position)
        val half = boxShape.halfExtents
        val clamped = Vec2(local.x.coerceIn(-half.x, half.x), local.y.coerceIn(-half.y, half.y))
        val delta = local - clamped
        val distanceSquared = delta.lengthSquared()
        var localNormal: Vec2
        var penetration: Float
        var localPoint: Vec2
        if (distanceSquared > 1e-12f) {
            val distance = sqrt(distanceSquared)
            penetration = radius - distance
            if (penetration <= 0f) return
            localNormal = delta / distance
            localPoint = clamped
        } else {
            // Centre inside the box: exit through the nearest face.
            val dx = half.x - abs(local.x)
            val dy = half.y - abs(local.y)
            if (dx < dy) {
                localNormal = Vec2(if (local.x >= 0f) 1f else -1f, 0f)
                penetration = radius + dx
                localPoint = Vec2(localNormal.x * half.x, local.y)
            } else {
                localNormal = Vec2(0f, if (local.y >= 0f) 1f else -1f)
                penetration = radius + dy
                localPoint = Vec2(local.x, localNormal.y * half.y)
            }
        }
        val worldNormal = rotate2(localNormal, cos(box.angle), sin(box.angle))
        val point = box.localToWorld(localPoint)
        if (flip) {
            // a = box, b = circle: normal must point a -> b, which is box -> circle.
            addContact(out, box, circle, -1, worldNormal, penetration, point, material, 0)
        } else {
            // a = circle, b = box: normal a -> b is the opposite direction.
            addContact(out, circle, box, -1, -worldNormal, penetration, point, material, 0)
        }
    }

    private fun boxVertices(
        body: Body2D,
        shape: Shape2D.Box,
    ): List<Vec2> {
        val h = shape.halfExtents
        return listOf(
            body.localToWorld(Vec2(-h.x, -h.y)),
            body.localToWorld(Vec2(h.x, -h.y)),
            body.localToWorld(Vec2(h.x, h.y)),
            body.localToWorld(Vec2(-h.x, h.y)),
        )
    }

    private fun collideBoxBox(
        a: Body2D,
        shapeA: Shape2D.Box,
        b: Body2D,
        shapeB: Shape2D.Box,
        material: PhysicsMaterial2D,
        out: MutableList<SolverContact>,
    ) {
        val axesA = listOf(Vec2(cos(a.angle), sin(a.angle)), Vec2(-sin(a.angle), cos(a.angle)))
        val axesB = listOf(Vec2(cos(b.angle), sin(b.angle)), Vec2(-sin(b.angle), cos(b.angle)))
        val delta = b.position - a.position
        var bestOverlap = Float.POSITIVE_INFINITY
        var bestAxis = Vec2(1f, 0f)
        for (axis in axesA + axesB) {
            val radiusA =
                shapeA.halfExtents.x * abs(axis.dot(axesA[0])) +
                    shapeA.halfExtents.y * abs(axis.dot(axesA[1]))
            val radiusB =
                shapeB.halfExtents.x * abs(axis.dot(axesB[0])) +
                    shapeB.halfExtents.y * abs(axis.dot(axesB[1]))
            val distance = delta.dot(axis)
            val overlap = radiusA + radiusB - abs(distance)
            if (overlap <= 0f) return
            if (overlap < bestOverlap) {
                bestOverlap = overlap
                bestAxis = if (distance >= 0f) axis else -axis
            }
        }
        // Contact points: vertices of each box inside the other; that gives
        // the two-point manifold a resting stack needs to stay stable.
        val points = mutableListOf<Vec2>()
        for (vertex in boxVertices(a, shapeA)) {
            val local = b.worldToLocal(vertex)
            if (abs(local.x) <= shapeB.halfExtents.x && abs(local.y) <= shapeB.halfExtents.y) {
                points.add(vertex)
            }
        }
        for (vertex in boxVertices(b, shapeB)) {
            val local = a.worldToLocal(vertex)
            if (abs(local.x) <= shapeA.halfExtents.x && abs(local.y) <= shapeA.halfExtents.y) {
                points.add(vertex)
            }
        }
        if (points.isEmpty()) {
            points.add((a.position + b.position) * 0.5f)
        }
        // Average candidate points by tangent side: vertices of both boxes
        // inside each other duplicate the manifold (4 points for one face)
        // and picking extremes asymmetrically would torque the stack.
        val tangent = Vec2(-bestAxis.y, bestAxis.x)
        val centre = (a.position + b.position) * 0.5f
        val negative = points.filter { (it - centre).dot(tangent) < 0f }
        val positive = points.filter { (it - centre).dot(tangent) >= 0f }
        val manifold =
            listOf(negative, positive)
                .filter { it.isNotEmpty() }
                .map { group ->
                    group.fold(Vec2.ZERO) { acc, point -> acc + point } / group.size.toFloat()
                }
        manifold.forEachIndexed { index, point ->
            addContact(out, a, b, -1, bestAxis, bestOverlap, point, material, index)
        }
    }

    private fun collideSegment(
        body: Body2D,
        segment: SegmentCollider2D,
        segmentIndex: Int,
        out: MutableList<SolverContact>,
    ) {
        val material = body.material.combinedWith(segment.material)
        when (val shape = body.shape) {
            is Shape2D.Circle -> {
                val closest = segment.closestPoint(body.position)
                val delta = body.position - closest
                val distance = delta.length()
                val penetration = shape.radius + segment.radius - distance
                if (penetration > 0f) {
                    val normal = if (distance > 1e-9f) delta / distance else segment.normal()
                    // Solver normal points a -> b; here b is the segment, so
                    // flip: the push on the body is -normal... represented by
                    // storing normal as body->segment and solving accordingly.
                    addContact(out, body, null, segmentIndex, -normal, penetration, closest, material, 0)
                }
            }
            is Shape2D.Box -> {
                var feature = 0
                for (vertex in boxVertices(body, shape)) {
                    val closest = segment.closestPoint(vertex)
                    val delta = vertex - closest
                    val distance = delta.length()
                    val penetration = segment.radius + 0.001f - distance
                    if (penetration > 0f && delta.dot(segment.normal()) > -segment.radius) {
                        val normal = if (distance > 1e-9f) delta / distance else segment.normal()
                        addContact(out, body, null, segmentIndex, -normal, penetration, closest, material, feature)
                    }
                    feature++
                }
            }
        }
    }

    private fun prepareContacts(
        contacts: List<SolverContact>,
        dt: Float,
    ) {
        val pairCounts = contacts.groupingBy { contactKey(it) shr 21 }.eachCount()
        for (contact in contacts) {
            contact.pairPointCount = pairCounts[contactKey(contact) shr 21] ?: 1
            val a = contact.a
            val b = contact.b
            contact.rA = contact.point - a.position
            contact.rB = if (b != null) contact.point - b.position else Vec2.ZERO
            val invMassA = if (a.isSleeping) 0f else a.inverseMass
            val invInertiaA = if (a.isSleeping) 0f else a.inverseInertia
            val invMassB = if (b == null || b.isSleeping) 0f else b.inverseMass
            val invInertiaB = if (b == null || b.isSleeping) 0f else b.inverseInertia
            val rnA = cross2(contact.rA, contact.normal)
            val rnB = cross2(contact.rB, contact.normal)
            val kNormal =
                invMassA + invMassB + invInertiaA * rnA * rnA + invInertiaB * rnB * rnB
            contact.massNormal = if (kNormal > 0f) 1f / kNormal else 0f
            val tangent = Vec2(-contact.normal.y, contact.normal.x)
            val rtA = cross2(contact.rA, tangent)
            val rtB = cross2(contact.rB, tangent)
            val kTangent =
                invMassA + invMassB + invInertiaA * rtA * rtA + invInertiaB * rtB * rtB
            contact.massTangent = if (kTangent > 0f) 1f / kTangent else 0f
            contact.bias =
                min(
                    config.maxBiasVelocity,
                    config.baumgarte / dt * max(0f, contact.penetration - config.slop),
                )
            val relativeVelocity = relativePointVelocity(contact)
            val normalSpeed = relativeVelocity.dot(contact.normal)
            contact.impactSpeed = max(0f, -normalSpeed)
            contact.restitutionBias =
                if (contact.impactSpeed > config.restitutionThreshold) {
                    contact.material.restitution * contact.impactSpeed
                } else {
                    0f
                }
            val cached = warmStart[contactKey(contact)]
            if (cached != null && !a.isSensor && (b == null || !b.isSensor)) {
                contact.normalImpulse = cached.first
                contact.tangentImpulse = cached.second
                applyContactImpulse(contact, contact.normal * cached.first + tangent * cached.second)
            }
        }
    }

    private fun contactKey(contact: SolverContact): Long {
        val bId = contact.b?.id ?: (SEGMENT_KEY_OFFSET + contact.segmentIndex)
        return (contact.a.id.toLong() shl 42) or (bId.toLong() shl 21) or contact.feature.toLong()
    }

    private fun relativePointVelocity(contact: SolverContact): Vec2 {
        val velocityA = contact.a.pointVelocity(contact.point)
        val velocityB = contact.b?.pointVelocity(contact.point) ?: Vec2.ZERO
        return velocityB - velocityA
    }

    private fun applyContactImpulse(
        contact: SolverContact,
        impulse: Vec2,
    ) {
        val a = contact.a
        if (!a.isSleeping) {
            a.velocity -= impulse * a.inverseMass
            a.angularVelocity -= a.inverseInertia * cross2(contact.rA, impulse)
        }
        val b = contact.b
        if (b != null && !b.isSleeping) {
            b.velocity += impulse * b.inverseMass
            b.angularVelocity += b.inverseInertia * cross2(contact.rB, impulse)
        }
    }

    private fun solveContactVelocity(contact: SolverContact) {
        if (contact.a.isSensor || contact.b?.isSensor == true) return
        val tangent = Vec2(-contact.normal.y, contact.normal.x)
        // Friction first (uses last iteration's normal impulse as budget);
        // saturating the static budget drops to dynamic friction.
        val tangentSpeed = relativePointVelocity(contact).dot(tangent)
        val maxStatic = contact.material.staticFriction * contact.normalImpulse
        var lambdaTangent = -tangentSpeed * contact.massTangent
        var newTangent = contact.tangentImpulse + lambdaTangent
        if (abs(newTangent) > maxStatic) {
            val maxDynamic = contact.material.dynamicFriction * contact.normalImpulse
            newTangent = newTangent.coerceIn(-maxDynamic, maxDynamic)
        }
        lambdaTangent = newTangent - contact.tangentImpulse
        contact.tangentImpulse = newTangent
        applyContactImpulse(contact, tangent * lambdaTangent)
        // Normal impulse with restitution only; positional bias is solved
        // separately as split impulse.
        val normalSpeed = relativePointVelocity(contact).dot(contact.normal)
        val target = contact.restitutionBias
        var lambda = (target - normalSpeed) * contact.massNormal
        val newNormal = max(0f, contact.normalImpulse + lambda)
        lambda = newNormal - contact.normalImpulse
        contact.normalImpulse = newNormal
        applyContactImpulse(contact, contact.normal * lambda)
    }

    private fun solveContactPseudoVelocity(contact: SolverContact) {
        if (contact.a.isSensor || contact.b?.isSensor == true) return
        val pseudoA =
            contact.a.pseudoVelocity +
                crossScalarVec(contact.a.pseudoAngularVelocity, contact.rA)
        val pseudoB =
            if (contact.b != null) {
                contact.b.pseudoVelocity +
                    crossScalarVec(contact.b.pseudoAngularVelocity, contact.rB)
            } else {
                Vec2.ZERO
            }
        val pseudoNormalSpeed = (pseudoB - pseudoA).dot(contact.normal)
        var lambda = (contact.bias - pseudoNormalSpeed) * contact.massNormal
        val newImpulse = max(0f, contact.pseudoNormalImpulse + lambda)
        lambda = newImpulse - contact.pseudoNormalImpulse
        contact.pseudoNormalImpulse = newImpulse
        val impulse = contact.normal * lambda
        val a = contact.a
        if (!a.isSleeping) {
            a.pseudoVelocity -= impulse * a.inverseMass
            a.pseudoAngularVelocity -= a.inverseInertia * cross2(contact.rA, impulse)
        }
        val b = contact.b
        if (b != null && !b.isSleeping) {
            b.pseudoVelocity += impulse * b.inverseMass
            b.pseudoAngularVelocity += b.inverseInertia * cross2(contact.rB, impulse)
        }
    }

    private fun solveJoints(dt: Float) {
        for (joint in joints) {
            if (joint.bodyA.isRemoved || joint.bodyB.isRemoved) continue
            when (joint) {
                is Joint2D.Distance -> solveDistanceJoint(joint, dt)
                is Joint2D.Revolute -> solveRevoluteJoint(joint, dt)
            }
        }
    }

    private fun jointImpulse(
        a: Body2D,
        b: Body2D,
        rA: Vec2,
        rB: Vec2,
        impulse: Vec2,
    ) {
        if (!a.isSleeping) {
            a.velocity -= impulse * a.inverseMass
            a.angularVelocity -= a.inverseInertia * cross2(rA, impulse)
        }
        if (!b.isSleeping) {
            b.velocity += impulse * b.inverseMass
            b.angularVelocity += b.inverseInertia * cross2(rB, impulse)
        }
    }

    private fun effectiveMass(
        a: Body2D,
        b: Body2D,
        rA: Vec2,
        rB: Vec2,
        direction: Vec2,
    ): Float {
        val invMassA = if (a.isSleeping) 0f else a.inverseMass
        val invMassB = if (b.isSleeping) 0f else b.inverseMass
        val invInertiaA = if (a.isSleeping) 0f else a.inverseInertia
        val invInertiaB = if (b.isSleeping) 0f else b.inverseInertia
        val rnA = cross2(rA, direction)
        val rnB = cross2(rB, direction)
        val k = invMassA + invMassB + invInertiaA * rnA * rnA + invInertiaB * rnB * rnB
        return if (k > 0f) 1f / k else 0f
    }

    private fun solveDistanceJoint(
        joint: Joint2D.Distance,
        dt: Float,
    ) {
        val a = joint.bodyA
        val b = joint.bodyB
        val pointA = a.localToWorld(joint.anchorA)
        val pointB = b.localToWorld(joint.anchorB)
        val delta = pointB - pointA
        val distance = delta.length()
        if (distance < 1e-9f) return
        val direction = delta / distance
        val rA = pointA - a.position
        val rB = pointB - b.position
        val relativeSpeed = (b.pointVelocity(pointB) - a.pointVelocity(pointA)).dot(direction)
        val error = distance - joint.restLength
        val bias = config.baumgarte / dt * error * joint.stiffness
        val lambda =
            (-relativeSpeed - bias - joint.damping * relativeSpeed) *
                effectiveMass(a, b, rA, rB, direction) * joint.stiffness
        jointImpulse(a, b, rA, rB, direction * lambda)
    }

    private fun solveRevoluteJoint(
        joint: Joint2D.Revolute,
        dt: Float,
    ) {
        val a = joint.bodyA
        val b = joint.bodyB
        val pointA = a.localToWorld(joint.anchorA)
        val pointB = b.localToWorld(joint.anchorB)
        val rA = pointA - a.position
        val rB = pointB - b.position
        val error = pointB - pointA
        val relativeVelocity = b.pointVelocity(pointB) - a.pointVelocity(pointA)
        for (axis in listOf(Vec2(1f, 0f), Vec2(0f, 1f))) {
            val lambda =
                (-relativeVelocity.dot(axis) - config.baumgarte / dt * error.dot(axis)) *
                    effectiveMass(a, b, rA, rB, axis)
            jointImpulse(a, b, rA, rB, axis * lambda)
        }
        if (joint.enableMotor && joint.maxMotorTorque > 0f) {
            val relativeAngular = b.angularVelocity - a.angularVelocity
            val invInertia =
                (if (a.isSleeping) 0f else a.inverseInertia) +
                    (if (b.isSleeping) 0f else b.inverseInertia)
            if (invInertia > 0f) {
                val maxImpulse = joint.maxMotorTorque * dt
                val lambda =
                    ((joint.motorSpeed - relativeAngular) / invInertia)
                        .coerceIn(-maxImpulse, maxImpulse)
                if (!a.isSleeping) a.angularVelocity -= a.inverseInertia * lambda
                if (!b.isSleeping) b.angularVelocity += b.inverseInertia * lambda
            }
        }
    }

    private fun storeWarmStart(contacts: List<SolverContact>) {
        val next = HashMap<Long, Pair<Float, Float>>()
        for (contact in contacts) {
            next[contactKey(contact)] = contact.normalImpulse to contact.tangentImpulse
        }
        warmStart = next
    }

    private fun updateSleeping(
        alive: List<Body2D>,
        contacts: List<SolverContact>,
        dt: Float,
    ) {
        if (!config.allowSleep) return
        wakeTouchedSleepers(contacts)
        val dynamic = alive.filter { it.isDynamic && !it.isSensor }
        val islands = buildSleepIslands(dynamic, contacts)
        for ((_, members) in islands.entries.sortedBy { it.key }) {
            updateIslandSleep(members, dt)
        }
    }

    private fun wakeTouchedSleepers(contacts: List<SolverContact>) {
        for (contact in contacts) {
            val a = contact.a
            val b = contact.b ?: continue
            if (a.isSleeping && b.isDynamic && !b.isSleeping && b.velocity.length() > WAKE_SPEED) {
                a.wakeUp()
            }
            if (b.isSleeping && a.isDynamic && !a.isSleeping && a.velocity.length() > WAKE_SPEED) {
                b.wakeUp()
            }
        }
    }

    private fun buildSleepIslands(
        dynamic: List<Body2D>,
        contacts: List<SolverContact>,
    ): Map<Int, List<Body2D>> {
        val parent = HashMap<Int, Int>()
        for (body in dynamic) parent[body.id] = body.id

        fun find(x: Int): Int {
            var root = x
            while (parent.getValue(root) != root) root = parent.getValue(root)
            return root
        }

        fun union(
            a: Int,
            b: Int,
        ) {
            if (a !in parent || b !in parent) return
            val ra = find(a)
            val rb = find(b)
            if (ra != rb) parent[max(ra, rb)] = min(ra, rb)
        }
        for (contact in contacts) {
            val b = contact.b ?: continue
            union(contact.a.id, b.id)
        }
        for (joint in joints) union(joint.bodyA.id, joint.bodyB.id)
        return dynamic.groupBy { find(it.id) }
    }

    private fun updateIslandSleep(
        members: List<Body2D>,
        dt: Float,
    ) {
        val allSlow =
            members.all { body ->
                body.isSleeping ||
                    (
                        body.velocity.length() < config.sleepLinearThreshold &&
                            abs(body.angularVelocity) < config.sleepAngularThreshold
                    )
            }
        if (allSlow) {
            for (body in members) body.sleepTimer += dt
            if (members.all { it.sleepTimer >= config.sleepDelaySeconds }) {
                for (body in members) body.sleep()
            }
        } else {
            for (body in members) {
                if (!body.isSleeping) body.sleepTimer = 0f
            }
        }
    }

    private fun publishContactsAndEvents(contacts: List<SolverContact>) {
        lastContacts =
            contacts.map { contact ->
                Contact2D(
                    bodyA = contact.a.id,
                    bodyB = contact.b?.id ?: -1,
                    segmentIndex = contact.segmentIndex,
                    normal = contact.normal,
                    penetration = contact.penetration,
                    point = contact.point,
                    impactSpeed = contact.impactSpeed,
                )
            }
        val currentPairs =
            contacts
                .map { contact ->
                    val other = contact.b?.id ?: (SEGMENT_KEY_OFFSET + contact.segmentIndex)
                    min(contact.a.id, other) to max(contact.a.id, other)
                }.toSet()
        val sensorPairs =
            contacts
                .filter { it.a.isSensor || it.b?.isSensor == true }
                .map { contact ->
                    val other = contact.b?.id ?: (SEGMENT_KEY_OFFSET + contact.segmentIndex)
                    min(contact.a.id, other) to max(contact.a.id, other)
                }.toSet()
        val events = mutableListOf<ContactEvent2D>()
        for (pair in (currentPairs - previousPairs).sortedWith(compareBy({ it.first }, { it.second }))) {
            events.add(ContactEvent2D(ContactEventKind2D.BEGIN, pair.first, pair.second, pair in sensorPairs))
        }
        for (pair in (previousPairs - currentPairs).sortedWith(compareBy({ it.first }, { it.second }))) {
            events.add(ContactEvent2D(ContactEventKind2D.END, pair.first, pair.second, false))
        }
        lastEvents = events
        previousPairs = currentPairs
    }

    private fun applyCcd(
        alive: List<Body2D>,
        dt: Float,
    ) {
        for (body in alive) applyCcdToBody(body, alive, dt)
    }

    private fun applyCcdToBody(
        body: Body2D,
        alive: List<Body2D>,
        dt: Float,
    ) {
        val shape = body.shape as? Shape2D.Circle ?: return
        if (!body.isDynamic || body.isSleeping || !body.ccdEnabled) return
        val displacement = body.velocity * dt
        if (displacement.length() <= shape.radius * 0.5f) return
        val hit = earliestCcdHit(body, shape.radius, displacement, alive) ?: return
        val (bestFraction, normal, bestMaterial) = hit
        if (bestFraction >= 1f) return
        body.position += displacement * bestFraction
        reflectCcdVelocity(body, normal, bestMaterial)
        // Remaining fraction of the step, then back out what
        // integratePositions will add so only the CCD result remains.
        body.position += body.velocity * (dt * (1f - bestFraction))
        body.position -= body.velocity * dt
    }

    private fun earliestCcdHit(
        body: Body2D,
        radius: Float,
        displacement: Vec2,
        alive: List<Body2D>,
    ): Triple<Float, Vec2, PhysicsMaterial2D>? {
        var bestFraction = 1f
        var bestNormal: Vec2? = null
        var bestMaterial = body.material
        for (other in alive) {
            if (other === body || other.isDynamic || other.isSensor) continue
            if (!layersCollide(body.layer, body.mask, other.layer, other.mask)) continue
            val hit = sweepCircle(body.position, displacement, radius, other) ?: continue
            if (hit.first < bestFraction) {
                bestFraction = hit.first
                bestNormal = hit.second
                bestMaterial = body.material.combinedWith(other.material)
            }
        }
        for (segment in segments) {
            if (!layersCollide(body.layer, body.mask, segment.layer, segment.mask)) continue
            val hit =
                Ccd2D.circleSegmentToi(body.position, displacement, radius, segment) ?: continue
            if (hit.fraction < bestFraction) {
                bestFraction = hit.fraction
                bestNormal = hit.normal
                bestMaterial = body.material.combinedWith(segment.material)
            }
        }
        val normal = bestNormal ?: return null
        return Triple(bestFraction, normal, bestMaterial)
    }

    private fun reflectCcdVelocity(
        body: Body2D,
        normal: Vec2,
        material: PhysicsMaterial2D,
    ) {
        val normalSpeed = body.velocity.dot(normal)
        if (normalSpeed >= 0f) return
        val restitution =
            if (-normalSpeed > config.restitutionThreshold) material.restitution else 0f
        body.velocity -= normal * ((1f + restitution) * normalSpeed)
        val tangent = Vec2(-normal.y, normal.x)
        val tangentSpeed = body.velocity.dot(tangent)
        val frictionDelta =
            min(abs(tangentSpeed), material.dynamicFriction * abs(normalSpeed))
        body.velocity -= tangent * (frictionDelta * if (tangentSpeed >= 0f) 1f else -1f)
    }

    private fun sweepCircle(
        origin: Vec2,
        displacement: Vec2,
        radius: Float,
        other: Body2D,
    ): Pair<Float, Vec2>? =
        when (val shape = other.shape) {
            is Shape2D.Circle ->
                Ccd2D
                    .circleCircleToi(origin, displacement, radius, other.position, shape.radius)
                    ?.let { it.fraction to it.normal }
            is Shape2D.Box ->
                Ccd2D
                    .circleBoxToi(origin, displacement, radius, other.position, other.angle, shape.halfExtents)
                    ?.let { it.fraction to it.normal }
        }

    /** Nearest hit along a ray; [maxDistance] bounds the search. */
    public fun raycast(
        origin: Vec2,
        direction: Vec2,
        maxDistance: Float,
        mask: Int = -1,
        includeSensors: Boolean = false,
    ): RayHit2D? {
        require(origin.isFinite() && direction.isFinite() && direction.lengthSquared() > 0f) {
            "ray origin/direction invalid"
        }
        require(maxDistance.isFinite() && maxDistance > 0f) { "maxDistance must be > 0" }
        val dir = direction.normalized()
        var best: RayHit2D? = null
        for (body in bodies) {
            if (body.isRemoved || (body.isSensor && !includeSensors)) continue
            if ((body.layer and mask) == 0) continue
            val hit = rayBody(origin, dir, maxDistance, body) ?: continue
            if (best == null || hit.distance < best.distance) best = hit
        }
        for ((index, segment) in segments.withIndex()) {
            if ((segment.layer and mask) == 0) continue
            val hit = raySegment(origin, dir, maxDistance, segment, index) ?: continue
            if (best == null || hit.distance < best.distance) best = hit
        }
        return best
    }

    private fun rayBody(
        origin: Vec2,
        dir: Vec2,
        maxDistance: Float,
        body: Body2D,
    ): RayHit2D? =
        when (val shape = body.shape) {
            is Shape2D.Circle -> {
                val toCenter = body.position - origin
                val projection = toCenter.dot(dir)
                val distanceSquared = toCenter.lengthSquared() - projection * projection
                val radiusSquared = shape.radius * shape.radius
                if (distanceSquared > radiusSquared) {
                    null
                } else {
                    val halfChord = sqrt(radiusSquared - distanceSquared)
                    val distance = projection - halfChord
                    if (distance < 0f || distance > maxDistance) {
                        null
                    } else {
                        val point = origin + dir * distance
                        RayHit2D(
                            body.id,
                            -1,
                            point,
                            (point - body.position).normalized(),
                            distance,
                            distance / maxDistance,
                        )
                    }
                }
            }
            is Shape2D.Box -> {
                val localOrigin = body.worldToLocal(origin)
                val localDir = rotate2(dir, cos(body.angle), -sin(body.angle))
                val slab = slabIntersect(localOrigin, localDir, shape.halfExtents) ?: return null
                if (slab.first < 0f || slab.first > maxDistance) {
                    null
                } else {
                    val point = origin + dir * slab.first
                    val normal = rotate2(slab.second, cos(body.angle), sin(body.angle))
                    RayHit2D(body.id, -1, point, normal, slab.first, slab.first / maxDistance)
                }
            }
        }

    private fun raySegment(
        origin: Vec2,
        dir: Vec2,
        maxDistance: Float,
        segment: SegmentCollider2D,
        index: Int,
    ): RayHit2D? {
        val edge = segment.b - segment.a
        val denominator = cross2(dir, edge)
        if (abs(denominator) < 1e-12f) return null
        val toA = segment.a - origin
        val distance = cross2(toA, edge) / denominator
        val along = cross2(toA, dir) / denominator
        if (distance < 0f || distance > maxDistance || along !in 0f..1f) return null
        var normal = segment.normal()
        if (normal.dot(dir) > 0f) normal = -normal
        return RayHit2D(-1, index, origin + dir * distance, normal, distance, distance / maxDistance)
    }

    /** Bodies overlapping a circle (gameplay area queries, explosions). */
    public fun overlapCircle(
        centre: Vec2,
        radius: Float,
        mask: Int = -1,
    ): List<Body2D> {
        require(radius > 0f) { "radius must be > 0" }
        return bodies.filter { body ->
            !body.isRemoved &&
                (body.layer and mask) != 0 &&
                body.position.distanceTo(centre) <= radius + body.boundingRadius()
        }
    }

    public fun bodiesAtPoint(point: Vec2): List<Body2D> =
        bodies.filter { body ->
            if (body.isRemoved) {
                false
            } else {
                when (val shape = body.shape) {
                    is Shape2D.Circle -> body.position.distanceTo(point) <= shape.radius
                    is Shape2D.Box -> {
                        val local = body.worldToLocal(point)
                        abs(local.x) <= shape.halfExtents.x && abs(local.y) <= shape.halfExtents.y
                    }
                }
            }
        }

    public fun snapshot(): PhysicsSnapshot2D {
        val states =
            bodies.map { body ->
                BodyState2D(
                    body.id,
                    body.position,
                    body.angle,
                    body.velocity,
                    body.angularVelocity,
                    body.isSleeping,
                    body.isRemoved,
                    body.sleepTimer,
                )
            }
        return PhysicsSnapshot2D(stepCount, states, stateHash(), warmStart.toMap())
    }

    /** Restores a snapshot taken from a world with the same construction. */
    public fun restore(snapshot: PhysicsSnapshot2D) {
        require(snapshot.bodies.size == bodies.size) {
            "snapshot body count ${snapshot.bodies.size} != world ${bodies.size}"
        }
        for (state in snapshot.bodies) {
            val body = bodies[state.id]
            body.position = state.position
            body.angle = state.angle
            body.velocity = state.velocity
            body.angularVelocity = state.angularVelocity
            body.isRemoved = state.removed
            if (state.sleeping) body.sleep() else body.wakeUp()
            body.velocity = state.velocity
            body.angularVelocity = state.angularVelocity
            body.sleepTimer = state.sleepTimer
        }
        stepCount = snapshot.step
        warmStart = snapshot.warmStart
        previousPairs = emptySet()
        accumulator = 0f
    }

    /** FNV-1a over every body's raw state bits, in id order. */
    public fun stateHash(): Long {
        var hash = FNV_OFFSET

        fun mix(value: Long) {
            var v = value
            repeat(8) {
                hash = hash xor (v and 0xffL)
                hash *= FNV_PRIME
                v = v ushr 8
            }
        }
        mix(stepCount)
        for (body in bodies) {
            mix(body.id.toLong())
            mix(
                body.position.x
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.position.y
                    .toRawBits()
                    .toLong(),
            )
            mix(body.angle.toRawBits().toLong())
            mix(
                body.velocity.x
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.velocity.y
                    .toRawBits()
                    .toLong(),
            )
            mix(body.angularVelocity.toRawBits().toLong())
            mix(if (body.isSleeping) 1L else 0L)
            mix(if (body.isRemoved) 2L else 0L)
        }
        return hash
    }

    public fun totalKineticEnergy(): Float = bodies.filter { !it.isRemoved }.sumOf { it.kineticEnergy().toDouble() }.toFloat()

    public fun totalMomentum(): Vec2 {
        var sum = Vec2.ZERO
        for (body in bodies) {
            if (body.isDynamic && !body.isRemoved) sum += body.velocity * body.mass
        }
        return sum
    }

    private companion object {
        const val ACCUMULATOR_EPSILON: Float = 1e-6f
        const val MAX_STEPS_PER_ADVANCE: Int = 8
        const val WAKE_SPEED: Float = 0.5f
        const val SEGMENT_KEY_OFFSET: Int = 1_000_000
        const val FNV_OFFSET: Long = -3750763034362895579L
        const val FNV_PRIME: Long = 1099511628211L
    }
}

private fun slabIntersect(
    origin: Vec2,
    direction: Vec2,
    halfExtents: Vec2,
): Pair<Float, Vec2>? {
    var tMin = Float.NEGATIVE_INFINITY
    var tMax = Float.POSITIVE_INFINITY
    var normal = Vec2.ZERO
    val origins = floatArrayOf(origin.x, origin.y)
    val directions = floatArrayOf(direction.x, direction.y)
    val halves = floatArrayOf(halfExtents.x, halfExtents.y)
    for (axis in 0..1) {
        if (abs(directions[axis]) < 1e-12f) {
            if (abs(origins[axis]) > halves[axis]) return null
        } else {
            var t1 = (-halves[axis] - origins[axis]) / directions[axis]
            var t2 = (halves[axis] - origins[axis]) / directions[axis]
            var sign = -1f
            if (t1 > t2) {
                val tmp = t1
                t1 = t2
                t2 = tmp
                sign = 1f
            }
            if (t1 > tMin) {
                tMin = t1
                normal = if (axis == 0) Vec2(sign, 0f) else Vec2(0f, sign)
            }
            tMax = min(tMax, t2)
            if (tMin > tMax) return null
        }
    }
    return tMin to normal
}

public data class ToiHit2D(
    /** Fraction of the displacement at first touch, in [0, 1]. */
    public val fraction: Float,
    /** Surface normal pointing back toward the moving circle. */
    public val normal: Vec2,
    public val point: Vec2,
)

/** Analytic swept-circle times of impact (the CCD core, usable standalone). */
public object Ccd2D {
    public fun circleCircleToi(
        origin: Vec2,
        displacement: Vec2,
        radius: Float,
        centre: Vec2,
        otherRadius: Float,
    ): ToiHit2D? {
        val combined = radius + otherRadius
        val relative = origin - centre
        val a = displacement.lengthSquared()
        if (a < 1e-12f) return null
        val b = 2f * relative.dot(displacement)
        val c = relative.lengthSquared() - combined * combined
        if (c <= 0f) return null
        val discriminant = b * b - 4f * a * c
        if (discriminant < 0f) return null
        val fraction = (-b - sqrt(discriminant)) / (2f * a)
        if (fraction !in 0f..1f) return null
        val centreAtHit = origin + displacement * fraction
        val normal = (centreAtHit - centre).normalized()
        return ToiHit2D(fraction, normal, centre + normal * otherRadius)
    }

    public fun circleBoxToi(
        origin: Vec2,
        displacement: Vec2,
        radius: Float,
        boxCentre: Vec2,
        boxAngle: Float,
        halfExtents: Vec2,
    ): ToiHit2D? {
        val localOrigin = rotate2(origin - boxCentre, cos(boxAngle), -sin(boxAngle))
        val localDisplacement = rotate2(displacement, cos(boxAngle), -sin(boxAngle))
        val expanded = Vec2(halfExtents.x + radius, halfExtents.y + radius)
        if (abs(localOrigin.x) <= expanded.x && abs(localOrigin.y) <= expanded.y) return null
        val slab = slabIntersect(localOrigin, localDisplacement, expanded) ?: return null
        if (slab.first !in 0f..1f) return null
        val normal = rotate2(slab.second, cos(boxAngle), sin(boxAngle))
        val centreAtHit = origin + displacement * slab.first
        return ToiHit2D(slab.first, normal, centreAtHit - normal * radius)
    }

    public fun circleSegmentToi(
        origin: Vec2,
        displacement: Vec2,
        radius: Float,
        segment: SegmentCollider2D,
    ): ToiHit2D? {
        val combined = radius + segment.radius
        val edge = segment.b - segment.a
        val edgeLength = edge.length()
        val edgeDir = edge / edgeLength
        var normal = Vec2(-edgeDir.y, edgeDir.x)
        val startDistance = (origin - segment.a).dot(normal)
        if (startDistance < 0f) normal = -normal
        val approach = displacement.dot(normal)
        var best: ToiHit2D? = null
        if (approach < -1e-12f && abs(startDistance) > combined) {
            val fraction = (combined - abs(startDistance)) / approach
            if (fraction in 0f..1f) {
                val centreAtHit = origin + displacement * fraction
                val along = (centreAtHit - segment.a).dot(edgeDir)
                if (along in 0f..edgeLength) {
                    best = ToiHit2D(fraction, normal, centreAtHit - normal * radius)
                }
            }
        }
        for (endpoint in listOf(segment.a, segment.b)) {
            val hit = circleCircleToi(origin, displacement, radius, endpoint, segment.radius)
            if (hit != null && (best == null || hit.fraction < best.fraction)) best = hit
        }
        return best
    }

    /**
     * Conservative advancement for arbitrary convex pairs given a distance
     * oracle: repeatedly advance by distance / relative speed. Returns the
     * fraction at which the gap closes to [tolerance], or null.
     */
    public fun conservativeAdvancement(
        relativeSpeed: Float,
        distanceAt: (Float) -> Float,
        tolerance: Float = 0.001f,
        maxIterations: Int = 32,
    ): Float? {
        require(relativeSpeed.isFinite() && relativeSpeed > 0f) { "relativeSpeed must be > 0" }
        var fraction = 0f
        repeat(maxIterations) {
            val distance = distanceAt(fraction)
            if (distance <= tolerance) return fraction
            fraction += distance / relativeSpeed
            if (fraction > 1f) return null
        }
        return if (distanceAt(fraction.coerceAtMost(1f)) <= tolerance) fraction else null
    }
}

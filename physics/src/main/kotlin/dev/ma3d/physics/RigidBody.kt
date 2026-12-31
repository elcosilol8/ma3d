package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.max

/**
 * Rigid bodies and the fixed-step physics world (Fase 1+2).
 *
 * Model, deliberately small and honest:
 * - Bodies are spheres or axis-aligned boxes. There is NO rotation, torque or
 *   inertia tensor yet; an AABB body stays axis-aligned forever.
 * - Integration is semi-implicit Euler at a fixed timestep: velocity first,
 *   then position, then positional collision resolution against static planes
 *   and AABBs, plus sphere-vs-sphere impulses between dynamic bodies.
 *   AABB bodies do not collide with other dynamic bodies yet.
 * - Determinism: bodies and statics live in insertion-ordered lists and are
 *   always processed in ascending id / index order. No wall-clock, no hash-map
 *   iteration anywhere in the step. Same construction + same inputs per step
 *   => bit-identical state on the same JVM (see [PhysicsWorld.stateHash]).
 * - Sleeping is not implemented; resting bodies keep integrating gravity each
 *   step and are held in place by contact resolution.
 */

public enum class BodyShapeKind {
    SPHERE,
    AABB,
}

/** Static collider with a surface material. Restitution/friction combine with
 * the body's by multiplication, so the default 1.0 lets the body decide. */
public sealed interface StaticCollider {
    public val restitution: Float
    public val friction: Float
}

public data class StaticPlane(
    public val plane: Plane,
    public override val restitution: Float = 1f,
    public override val friction: Float = 1f,
) : StaticCollider {
    init {
        requireMaterial(restitution, friction)
    }
}

public data class StaticBox(
    public val aabb: Aabb,
    public override val restitution: Float = 1f,
    public override val friction: Float = 1f,
) : StaticCollider {
    init {
        requireMaterial(restitution, friction)
    }
}

internal fun requireMaterial(
    restitution: Float,
    friction: Float,
) {
    require(restitution.isFinite() && restitution in 0f..1f) {
        "restitution must be in [0, 1], got $restitution"
    }
    require(friction.isFinite() && friction >= 0f) { "friction must be >= 0, got $friction" }
}

/** One body-vs-static contact recorded during the last [PhysicsWorld.step]. */
public data class Contact(
    public val bodyId: Int,
    public val staticIndex: Int,
    public val normal: Vec3,
    public val depth: Float,
    public val point: Vec3,
    /** Speed into the surface before resolution (>= 0); 0 for resting contact. */
    public val impactSpeed: Float,
)

/**
 * A dynamic body. Create through [PhysicsWorld.addSphere] / [PhysicsWorld.addBox];
 * [id] is assigned by the world in creation order and never changes.
 * [mass] may be [Float.POSITIVE_INFINITY] for an immovable body (inverse mass 0).
 */
@Suppress("LongParameterList") // body state record, created via world factories
public class RigidBody internal constructor(
    public val id: Int,
    position: Vec3,
    velocity: Vec3,
    public val mass: Float,
    public val shapeKind: BodyShapeKind,
    public val radius: Float,
    public val halfExtents: Vec3,
    public val restitution: Float,
    public val friction: Float,
    public val gravityScale: Float,
    public val linearDamping: Float,
    /** Bitmask of layers this body belongs to (collision filtering). */
    public val collisionLayer: Int = -1,
    /** Bitmask of layers this body collides with; 0 = ghost for dynamics. */
    public val collisionMask: Int = -1,
) {
    public var position: Vec3 = position
        set(value) {
            require(value.isFinite()) { "position must be finite, got $value" }
            field = value
        }

    public var velocity: Vec3 = velocity
        set(value) {
            require(value.isFinite()) { "velocity must be finite, got $value" }
            field = value
        }

    /** 1 / mass, or 0 for infinite mass. */
    public val inverseMass: Float = if (mass.isInfinite()) 0f else 1f / mass

    /** True when the last step produced a contact with normal.y > 0.7. */
    public var isGrounded: Boolean = false
        internal set

    /**
     * True after [PhysicsWorld.removeBody]. Removed bodies keep their id
     * (ids are never reused, so replays and network snapshots stay stable),
     * but they no longer integrate, collide, raycast or hash.
     */
    public var isRemoved: Boolean = false
        internal set

    private var accumulatedForce: Vec3 = Vec3.ZERO

    init {
        require(position.isFinite() && velocity.isFinite()) { "position/velocity must be finite" }
        require(mass > 0f && !mass.isNaN()) { "mass must be > 0 (or +Inf), got $mass" }
        requireMaterial(restitution, friction)
        require(gravityScale.isFinite()) { "gravityScale must be finite, got $gravityScale" }
        require(linearDamping.isFinite() && linearDamping >= 0f) {
            "linearDamping must be >= 0, got $linearDamping"
        }
        when (shapeKind) {
            BodyShapeKind.SPHERE ->
                require(radius.isFinite() && radius > 0f) { "radius must be > 0, got $radius" }
            BodyShapeKind.AABB ->
                require(
                    halfExtents.isFinite() &&
                        halfExtents.x > 0f &&
                        halfExtents.y > 0f &&
                        halfExtents.z > 0f,
                ) { "halfExtents must be positive and finite, got $halfExtents" }
        }
    }

    /** Queue a force (newtons) applied over the next step, then cleared. */
    public fun applyForce(force: Vec3) {
        require(force.isFinite()) { "force must be finite, got $force" }
        accumulatedForce += force
    }

    /** Instantaneous momentum change: velocity += impulse * inverseMass. */
    public fun applyImpulse(impulse: Vec3) {
        require(impulse.isFinite()) { "impulse must be finite, got $impulse" }
        velocity += impulse * inverseMass
    }

    /** Current sphere shape. Only valid when [shapeKind] is SPHERE. */
    public fun sphere(): Sphere {
        check(shapeKind == BodyShapeKind.SPHERE) { "body $id is not a sphere" }
        return Sphere(position, radius)
    }

    /** Current box shape. Only valid when [shapeKind] is AABB. */
    public fun aabb(): Aabb {
        check(shapeKind == BodyShapeKind.AABB) { "body $id is not an AABB" }
        return Aabb.fromCenterHalfExtents(position, halfExtents)
    }

    internal fun takeForce(): Vec3 {
        val force = accumulatedForce
        accumulatedForce = Vec3.ZERO
        return force
    }

    override fun toString(): String = "RigidBody(id=$id, kind=$shapeKind, position=$position, velocity=$velocity)"
}

/**
 * Fixed-step physics world. [step] advances exactly [fixedTimeStep] seconds;
 * [advance] is the accumulator front-end for a variable frame dt supplied by
 * the caller (the world itself never reads a clock).
 */
public class PhysicsWorld(
    public val gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    public val fixedTimeStep: Float = 1f / 60f,
) {
    private val bodies: MutableList<RigidBody> = mutableListOf()
    private val statics: MutableList<StaticCollider> = mutableListOf()
    private var lastContacts: List<Contact> = emptyList()
    private var accumulator: Float = 0f

    public var stepCount: Long = 0L
        private set

    init {
        require(gravity.isFinite()) { "gravity must be finite, got $gravity" }
        require(fixedTimeStep.isFinite() && fixedTimeStep > 0f) {
            "fixedTimeStep must be positive and finite, got $fixedTimeStep"
        }
    }

    @Suppress("LongParameterList") // factory with defaulted physical properties
    public fun addSphere(
        position: Vec3,
        radius: Float,
        mass: Float = 1f,
        velocity: Vec3 = Vec3.ZERO,
        restitution: Float = 0f,
        friction: Float = 0.5f,
        gravityScale: Float = 1f,
        linearDamping: Float = 0f,
        collisionLayer: Int = -1,
        collisionMask: Int = -1,
    ): RigidBody =
        addBody(
            RigidBody(
                id = bodies.size,
                position = position,
                velocity = velocity,
                mass = mass,
                shapeKind = BodyShapeKind.SPHERE,
                radius = radius,
                halfExtents = Vec3.ZERO,
                restitution = restitution,
                friction = friction,
                gravityScale = gravityScale,
                linearDamping = linearDamping,
                collisionLayer = collisionLayer,
                collisionMask = collisionMask,
            ),
        )

    @Suppress("LongParameterList") // factory with defaulted physical properties
    public fun addBox(
        position: Vec3,
        halfExtents: Vec3,
        mass: Float = 1f,
        velocity: Vec3 = Vec3.ZERO,
        restitution: Float = 0f,
        friction: Float = 0.5f,
        gravityScale: Float = 1f,
        linearDamping: Float = 0f,
        collisionLayer: Int = -1,
        collisionMask: Int = -1,
    ): RigidBody =
        addBody(
            RigidBody(
                id = bodies.size,
                position = position,
                velocity = velocity,
                mass = mass,
                shapeKind = BodyShapeKind.AABB,
                radius = 0f,
                halfExtents = halfExtents,
                restitution = restitution,
                friction = friction,
                gravityScale = gravityScale,
                linearDamping = linearDamping,
                collisionLayer = collisionLayer,
                collisionMask = collisionMask,
            ),
        )

    /** Adds a static plane; returns its static index (stable, insertion order). */
    public fun addStaticPlane(
        plane: Plane,
        restitution: Float = 1f,
        friction: Float = 1f,
    ): Int {
        statics.add(StaticPlane(plane, restitution, friction))
        return statics.size - 1
    }

    /** Adds a static box; returns its static index (stable, insertion order). */
    public fun addStaticBox(
        aabb: Aabb,
        restitution: Float = 1f,
        friction: Float = 1f,
    ): Int {
        statics.add(StaticBox(aabb, restitution, friction))
        return statics.size - 1
    }

    /** Alive bodies in ascending id order (snapshot copy; removed excluded). */
    public fun bodies(): List<RigidBody> = bodies.filter { !it.isRemoved }

    /** Number of bodies not removed; the entity-budget view of the world. */
    public val aliveBodyCount: Int
        get() = bodies.count { !it.isRemoved }

    /** Total bodies ever created, including removed tombstones. */
    public val createdBodyCount: Int
        get() = bodies.size

    public fun isAlive(id: Int): Boolean = id in bodies.indices && !bodies[id].isRemoved

    /**
     * Removes a body from simulation (despawn). The id is tombstoned, never
     * reused: later bodies keep ascending ids, so recorded contacts,
     * snapshots and replays referencing old ids stay unambiguous. Returns
     * false when the id is unknown or already removed. Removal between
     * steps is deterministic; removing during a step is not supported.
     */
    public fun removeBody(id: Int): Boolean {
        if (id !in bodies.indices) return false
        val body = bodies[id]
        if (body.isRemoved) return false
        body.isRemoved = true
        body.velocity = Vec3.ZERO
        body.isGrounded = false
        return true
    }

    public fun removeBody(body: RigidBody): Boolean = removeBody(body.id)

    /** Static colliders in insertion order (snapshot copy). */
    public fun staticColliders(): List<StaticCollider> = statics.toList()

    public fun body(id: Int): RigidBody {
        require(id in bodies.indices) { "no body with id $id" }
        return bodies[id]
    }

    /** Contacts recorded during the most recent [step], in resolution order. */
    public fun contacts(): List<Contact> = lastContacts

    /**
     * Advances the simulation by exactly [fixedTimeStep]:
     * semi-implicit Euler integration, then [SOLVER_ITERATIONS] passes of
     * sphere-sphere impulses and body-vs-static positional resolution with
     * restitution and Coulomb-style friction.
     */
    public fun step() {
        val dt = fixedTimeStep
        stepCount++
        for (body in bodies) {
            if (body.isRemoved) continue
            val force = body.takeForce()
            if (body.inverseMass == 0f) continue
            val acceleration = gravity * body.gravityScale + force * body.inverseMass
            body.velocity += acceleration * dt
            if (body.linearDamping > 0f) {
                body.velocity *= max(0f, 1f - body.linearDamping * dt)
            }
            body.position += body.velocity * dt
            body.isGrounded = false
        }
        val contacts = mutableListOf<Contact>()
        repeat(SOLVER_ITERATIONS) { iteration ->
            resolveDynamicPairs()
            for (body in bodies) {
                if (body.isRemoved) continue
                for ((staticIndex, static) in statics.withIndex()) {
                    resolveBodyStatic(body, static, staticIndex, iteration == 0, contacts)
                }
            }
        }
        lastContacts = contacts
    }

    /**
     * Accumulator front-end: runs as many whole fixed steps as [frameDt]
     * covers, at most [maxSteps]; excess time beyond the cap is dropped
     * (spiral-of-death guard) rather than simulated. Returns steps run.
     * Deterministic for a given sequence of frameDt values.
     */
    public fun advance(
        frameDt: Float,
        maxSteps: Int = 5,
    ): Int {
        require(frameDt.isFinite() && frameDt >= 0f) { "frameDt must be >= 0, got $frameDt" }
        require(maxSteps > 0) { "maxSteps must be > 0, got $maxSteps" }
        accumulator += frameDt
        var steps = 0
        // Epsilon absorbs float rounding so an exact multiple of the fixed
        // step (e.g. 3 * 1/60 s) runs exactly that many steps.
        while (accumulator >= fixedTimeStep - ACCUMULATOR_EPSILON && steps < maxSteps) {
            step()
            accumulator -= fixedTimeStep
            steps++
        }
        if (accumulator < 0f) accumulator = 0f
        if (steps == maxSteps && accumulator >= fixedTimeStep - ACCUMULATOR_EPSILON) {
            accumulator = 0f
        }
        return steps
    }

    /**
     * Nearest hit against static colliders and dynamic bodies, or null.
     * Ties keep the earlier candidate: statics (by index) before bodies (by id).
     */
    public fun raycast(
        ray: Ray,
        maxDistance: Float = 1000f,
        layerMask: Int = -1,
    ): RayHit? {
        var best: RayHit? = null
        for ((index, static) in statics.withIndex()) {
            val hit =
                when (static) {
                    is StaticPlane -> Raycasts.rayPlane(ray, static.plane, maxDistance)
                    is StaticBox -> Raycasts.rayAabb(ray, static.aabb, maxDistance)
                } ?: continue
            if (best == null || hit.distance < best.distance) {
                best = hit.copy(staticIndex = index)
            }
        }
        for (body in bodies) {
            if (body.isRemoved) continue
            if (body.collisionLayer and layerMask == 0) continue
            val hit =
                when (body.shapeKind) {
                    BodyShapeKind.SPHERE -> Raycasts.raySphere(ray, body.sphere(), maxDistance)
                    BodyShapeKind.AABB -> Raycasts.rayAabb(ray, body.aabb(), maxDistance)
                } ?: continue
            if (best == null || hit.distance < best.distance) {
                best = hit.copy(bodyId = body.id)
            }
        }
        return best
    }

    /**
     * FNV-1a 64-bit hash over step count and every body's id, position and
     * velocity raw float bits, in id order. Two worlds built and driven
     * identically produce the same hash; any state divergence changes it
     * (with overwhelming probability). Intended for replay/determinism tests.
     */
    public fun stateHash(): Long {
        var hash = FNV_OFFSET
        hash = mix(hash, stepCount)
        for (body in bodies) {
            if (body.isRemoved) {
                // Tombstone marker: removal itself is hashed state.
                hash = mix(hash, -body.id.toLong() - 1L)
                continue
            }
            hash = mix(hash, body.id.toLong())
            hash =
                mix(
                    hash,
                    body.position.x
                        .toRawBits()
                        .toLong(),
                )
            hash =
                mix(
                    hash,
                    body.position.y
                        .toRawBits()
                        .toLong(),
                )
            hash =
                mix(
                    hash,
                    body.position.z
                        .toRawBits()
                        .toLong(),
                )
            hash =
                mix(
                    hash,
                    body.velocity.x
                        .toRawBits()
                        .toLong(),
                )
            hash =
                mix(
                    hash,
                    body.velocity.y
                        .toRawBits()
                        .toLong(),
                )
            hash =
                mix(
                    hash,
                    body.velocity.z
                        .toRawBits()
                        .toLong(),
                )
        }
        return hash
    }

    private fun addBody(body: RigidBody): RigidBody {
        bodies.add(body)
        return body
    }

    private fun resolveDynamicPairs() {
        for (i in bodies.indices) {
            for (j in i + 1 until bodies.size) {
                val a = bodies[i]
                val b = bodies[j]
                if (a.isRemoved || b.isRemoved) continue
                if (a.collisionLayer and b.collisionMask == 0) continue
                if (b.collisionLayer and a.collisionMask == 0) continue
                if (a.shapeKind != BodyShapeKind.SPHERE || b.shapeKind != BodyShapeKind.SPHERE) {
                    continue
                }
                val collision = Collisions.collide(a.sphere(), b.sphere()) ?: continue
                val totalInverse = a.inverseMass + b.inverseMass
                if (totalInverse == 0f) continue
                // Positional split by inverse mass; normal points from b to a.
                a.position += collision.normal * (collision.depth * a.inverseMass / totalInverse)
                b.position -= collision.normal * (collision.depth * b.inverseMass / totalInverse)
                val relativeNormalSpeed = (a.velocity - b.velocity).dot(collision.normal)
                if (relativeNormalSpeed < 0f) {
                    val e = minOf(a.restitution, b.restitution)
                    val impulse = -(1f + e) * relativeNormalSpeed / totalInverse
                    a.velocity += collision.normal * (impulse * a.inverseMass)
                    b.velocity -= collision.normal * (impulse * b.inverseMass)
                }
            }
        }
    }

    private fun resolveBodyStatic(
        body: RigidBody,
        static: StaticCollider,
        staticIndex: Int,
        recordContact: Boolean,
        contacts: MutableList<Contact>,
    ) {
        val collision =
            when (body.shapeKind) {
                BodyShapeKind.SPHERE ->
                    when (static) {
                        is StaticPlane -> Collisions.collide(body.sphere(), static.plane)
                        is StaticBox -> Collisions.collide(body.sphere(), static.aabb)
                    }
                BodyShapeKind.AABB ->
                    when (static) {
                        is StaticPlane -> Collisions.collide(body.aabb(), static.plane)
                        is StaticBox -> Collisions.collide(body.aabb(), static.aabb)
                    }
            } ?: return

        if (body.inverseMass == 0f) return
        val normal = collision.normal
        val normalSpeed = body.velocity.dot(normal)
        if (recordContact) {
            contacts.add(
                Contact(
                    bodyId = body.id,
                    staticIndex = staticIndex,
                    normal = normal,
                    depth = collision.depth,
                    point = collision.point,
                    impactSpeed = max(0f, -normalSpeed),
                ),
            )
        }
        body.position += normal * collision.depth
        if (normal.y > GROUNDED_NORMAL_Y) body.isGrounded = true
        if (normalSpeed >= 0f) return

        // Restitution with a low-speed cutoff so resting bodies do not jitter.
        val combinedRestitution = body.restitution * static.restitution
        val e = if (-normalSpeed < RESTITUTION_SPEED_THRESHOLD) 0f else combinedRestitution
        val normalDeltaV = -(1f + e) * normalSpeed
        body.velocity += normal * normalDeltaV

        // Coulomb-style friction: tangential speed drops by at most
        // mu * (normal velocity change), never reversing direction.
        val mu = body.friction * static.friction
        if (mu > 0f) {
            val tangentVelocity = body.velocity - normal * body.velocity.dot(normal)
            val tangentSpeed = tangentVelocity.length()
            if (tangentSpeed > 0f) {
                val reduction = minOf(tangentSpeed, mu * normalDeltaV)
                body.velocity -= tangentVelocity * (reduction / tangentSpeed)
            }
        }
    }

    private fun mix(
        hash: Long,
        value: Long,
    ): Long {
        var h = hash
        var v = value
        repeat(8) {
            h = h xor (v and 0xFFL)
            h *= FNV_PRIME
            v = v ushr 8
        }
        return h
    }

    public companion object {
        /** Resolution passes per step; fixed so results do not depend on load. */
        public const val SOLVER_ITERATIONS: Int = 4

        /** Impacts slower than this (m/s) do not bounce. */
        public const val RESTITUTION_SPEED_THRESHOLD: Float = 1f

        private const val GROUNDED_NORMAL_Y: Float = 0.7f
        private const val ACCUMULATOR_EPSILON: Float = 1e-6f
        private const val FNV_OFFSET: Long = -3750763034362895579L
        private const val FNV_PRIME: Long = 1099511628211L
    }
}

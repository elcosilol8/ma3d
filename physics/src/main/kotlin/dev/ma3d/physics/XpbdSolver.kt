package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Extended Position Based Dynamics (XPBD, Macklin et al. 2016) particle solver.
//
// This is the soft-matter core of Ma3d physics: ropes, cloth, soft bodies and
// inflatable volumes are all particle sets tied together by constraints whose
// stiffness is expressed as physical compliance (inverse stiffness, m/N)
// instead of an iteration-count-dependent fudge factor. Compliance enters the
// solver as alphaTilde = alpha / h^2 where h is the substep length, so the
// same material behaves the same at 30, 60 or 240 Hz and with any substep
// count -- the property that makes XPBD safe for the deterministic,
// rollback-capable simulation Emanuel specified (desktop and Android must
// agree bit for bit at a fixed step).
//
// Determinism rules honoured here:
// - constraints and colliders are solved strictly in insertion order;
// - no hash-map iteration, no wall clock, no platform math beyond IEEE
//   add/mul/div/sqrt on [Float];
// - the whole state (positions, previous positions, velocities) can be
//   snapshotted, restored and hashed with FNV-1a for replay verification.
//
// Units are metres, kilograms and seconds. Y is up.

/** One XPBD particle. [inverseMass] of 0 pins the particle in place. */
public class XpbdParticle(
    public val id: Int,
    position: Vec3,
    public val inverseMass: Float,
    public val radius: Float = 0.05f,
    velocity: Vec3 = Vec3.ZERO,
) {
    public var position: Vec3 = position
        internal set

    public var previousPosition: Vec3 = position
        internal set

    public var velocity: Vec3 = velocity
        internal set

    /** Accumulated external force for the next step (cleared by the world). */
    public var externalForce: Vec3 = Vec3.ZERO
        internal set

    init {
        require(position.isFinite()) { "particle position must be finite" }
        require(velocity.isFinite()) { "particle velocity must be finite" }
        require(inverseMass.isFinite() && inverseMass >= 0f) { "inverseMass must be >= 0" }
        require(radius.isFinite() && radius > 0f) { "radius must be > 0" }
    }

    public val mass: Float
        get() = if (inverseMass > 0f) 1f / inverseMass else Float.POSITIVE_INFINITY

    public val isPinned: Boolean
        get() = inverseMass == 0f

    /** Teleports the particle, optionally keeping its velocity. */
    public fun teleport(
        newPosition: Vec3,
        keepVelocity: Boolean = false,
    ) {
        require(newPosition.isFinite()) { "teleport target must be finite" }
        val delta = newPosition - position
        position = newPosition
        previousPosition = if (keepVelocity) previousPosition + delta else newPosition
        if (!keepVelocity) velocity = Vec3.ZERO
    }
}

/** Base type for XPBD constraints. [compliance] is alpha in m/N; 0 is rigid. */
public sealed interface XpbdConstraint {
    public val compliance: Float

    /** Current constraint value C(x); 0 when satisfied. */
    public fun value(particles: List<XpbdParticle>): Float
}

/** Keeps two particles at [restLength]. The workhorse for ropes and cloth. */
public class XpbdDistanceConstraint(
    public val a: Int,
    public val b: Int,
    public val restLength: Float,
    override val compliance: Float = 0f,
) : XpbdConstraint {
    internal var lambda: Float = 0f

    init {
        require(a != b) { "distance constraint needs two distinct particles" }
        require(restLength.isFinite() && restLength >= 0f) { "restLength must be >= 0" }
        require(compliance.isFinite() && compliance >= 0f) { "compliance must be >= 0" }
    }

    override fun value(particles: List<XpbdParticle>): Float = (particles[a].position - particles[b].position).length() - restLength
}

/**
 * Bending resistance for a triplet a-b-c, modelled as a distance constraint
 * between the endpoints a and c. This is the classic PBD cloth bending model:
 * cheap, unconditionally stable, and exact for the rest pose.
 */
public class XpbdBendingConstraint(
    public val a: Int,
    public val b: Int,
    public val c: Int,
    public val restEndpointDistance: Float,
    override val compliance: Float = 0f,
) : XpbdConstraint {
    internal var lambda: Float = 0f

    init {
        require(a != b && b != c && a != c) { "bending constraint needs three distinct particles" }
        require(restEndpointDistance.isFinite() && restEndpointDistance >= 0f) { "rest distance must be >= 0" }
        require(compliance.isFinite() && compliance >= 0f) { "compliance must be >= 0" }
    }

    override fun value(particles: List<XpbdParticle>): Float =
        (particles[a].position - particles[c].position).length() - restEndpointDistance
}

/**
 * Tetrahedral volume preservation: C = V - V0 with V the signed volume of the
 * tetrahedron (a, b, c, d). Gives soft bodies their incompressibility; the
 * compliance maps directly to bulk modulus through alpha = 1 / (K * V0).
 */
public class XpbdVolumeConstraint(
    public val a: Int,
    public val b: Int,
    public val c: Int,
    public val d: Int,
    public val restVolume: Float,
    override val compliance: Float = 0f,
) : XpbdConstraint {
    internal var lambda: Float = 0f

    init {
        require(setOf(a, b, c, d).size == 4) { "volume constraint needs four distinct particles" }
        require(restVolume.isFinite() && restVolume != 0f) { "restVolume must be non-zero" }
        require(compliance.isFinite() && compliance >= 0f) { "compliance must be >= 0" }
    }

    override fun value(particles: List<XpbdParticle>): Float =
        signedVolume(
            particles[a].position,
            particles[b].position,
            particles[c].position,
            particles[d].position,
        ) - restVolume

    public companion object {
        /** Signed tetrahedron volume: dot(b-a, cross(c-a, d-a)) / 6. */
        public fun signedVolume(
            a: Vec3,
            b: Vec3,
            c: Vec3,
            d: Vec3,
        ): Float = (b - a).dot((c - a).cross(d - a)) / 6f
    }
}

/** Anchors a particle to a fixed world point (or a moving anchor updated per step). */
public class XpbdPinConstraint(
    public val particle: Int,
    anchor: Vec3,
    override val compliance: Float = 0f,
) : XpbdConstraint {
    public var anchor: Vec3 = anchor
        set(value) {
            require(value.isFinite()) { "pin anchor must be finite" }
            field = value
        }

    internal var lambda: Float = 0f

    init {
        require(anchor.isFinite()) { "pin anchor must be finite" }
        require(compliance.isFinite() && compliance >= 0f) { "compliance must be >= 0" }
    }

    override fun value(particles: List<XpbdParticle>): Float = (particles[particle].position - anchor).length()
}

/** Static collider shapes particles are projected out of, in insertion order. */
public sealed interface XpbdCollider {
    public val friction: Float

    /** Pushes [position] (a sphere of [radius]) out of the shape, or returns it unchanged. */
    public fun project(
        position: Vec3,
        radius: Float,
    ): Vec3
}

/** Infinite half-space collider; solid below [plane]. */
public class XpbdPlaneCollider(
    public val plane: Plane,
    override val friction: Float = 0.5f,
) : XpbdCollider {
    init {
        require(friction.isFinite() && friction >= 0f) { "friction must be >= 0" }
    }

    override fun project(
        position: Vec3,
        radius: Float,
    ): Vec3 {
        val depth = radius - plane.signedDistance(position)
        return if (depth > 0f) position + plane.normal * depth else position
    }
}

/** Solid sphere collider. */
public class XpbdSphereCollider(
    public val center: Vec3,
    public val radius: Float,
    override val friction: Float = 0.5f,
) : XpbdCollider {
    init {
        require(center.isFinite()) { "sphere collider center must be finite" }
        require(radius.isFinite() && radius > 0f) { "sphere collider radius must be > 0" }
        require(friction.isFinite() && friction >= 0f) { "friction must be >= 0" }
    }

    override fun project(
        position: Vec3,
        radius: Float,
    ): Vec3 {
        val offset = position - center
        val distance = offset.length()
        val minimum = this.radius + radius
        if (distance >= minimum) return position
        val normal = if (distance > 1e-9f) offset / distance else Vec3.UP
        return center + normal * minimum
    }
}

/** Solid capsule collider (segment swept by a sphere). */
public class XpbdCapsuleCollider(
    public val start: Vec3,
    public val end: Vec3,
    public val radius: Float,
    override val friction: Float = 0.5f,
) : XpbdCollider {
    init {
        require(start.isFinite() && end.isFinite()) { "capsule collider endpoints must be finite" }
        require(radius.isFinite() && radius > 0f) { "capsule collider radius must be > 0" }
        require(friction.isFinite() && friction >= 0f) { "friction must be >= 0" }
    }

    override fun project(
        position: Vec3,
        radius: Float,
    ): Vec3 {
        val axis = end - start
        val lengthSquared = axis.lengthSquared()
        val t = if (lengthSquared > 0f) ((position - start).dot(axis) / lengthSquared).coerceIn(0f, 1f) else 0f
        val closest = start + axis * t
        val offset = position - closest
        val distance = offset.length()
        val minimum = this.radius + radius
        if (distance >= minimum) return position
        val normal = if (distance > 1e-9f) offset / distance else Vec3.UP
        return closest + normal * minimum
    }
}

/** Solid axis-aligned box collider; pushes out along the smallest penetration axis. */
public class XpbdBoxCollider(
    public val box: Aabb,
    override val friction: Float = 0.5f,
) : XpbdCollider {
    init {
        require(friction.isFinite() && friction >= 0f) { "friction must be >= 0" }
    }

    override fun project(
        position: Vec3,
        radius: Float,
    ): Vec3 {
        val grown = box.expanded(radius)
        if (!grown.contains(position)) return position
        val distances =
            floatArrayOf(
                position.x - grown.min.x,
                grown.max.x - position.x,
                position.y - grown.min.y,
                grown.max.y - position.y,
                position.z - grown.min.z,
                grown.max.z - position.z,
            )
        var axis = 0
        for (i in 1 until distances.size) {
            if (distances[i] < distances[axis]) axis = i
        }
        return when (axis) {
            0 -> Vec3(grown.min.x, position.y, position.z)
            1 -> Vec3(grown.max.x, position.y, position.z)
            2 -> Vec3(position.x, grown.min.y, position.z)
            3 -> Vec3(position.x, grown.max.y, position.z)
            4 -> Vec3(position.x, position.y, grown.min.z)
            else -> Vec3(position.x, position.y, grown.max.z)
        }
    }
}

/** Immutable snapshot of an [XpbdWorld] for rollback, replays and save games. */
public class XpbdSnapshot(
    public val stepCount: Long,
    public val positions: List<Vec3>,
    public val previousPositions: List<Vec3>,
    public val velocities: List<Vec3>,
) {
    init {
        require(positions.size == previousPositions.size && positions.size == velocities.size) {
            "snapshot arrays must have equal length"
        }
    }
}

/** Diagnostics returned by [XpbdWorld.step]. */
public data class XpbdStepReport(
    public val substeps: Int,
    public val maxConstraintError: Float,
    public val meanConstraintError: Float,
    public val kineticEnergy: Float,
    public val contactsResolved: Int,
)

/**
 * The XPBD world. Add particles, constraints and colliders, then call [step]
 * with a fixed dt. Substepping (rather than more Gauss-Seidel iterations) is
 * the XPBD-recommended way to buy stiffness, and it keeps compliance physical.
 */
public class XpbdWorld(
    public var gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    /** Global velocity damping factor per second (exponential decay rate). */
    public var dampingPerSecond: Float = 0f,
) {
    private val mutableParticles: MutableList<XpbdParticle> = mutableListOf()
    private val mutableConstraints: MutableList<XpbdConstraint> = mutableListOf()
    private val mutableColliders: MutableList<XpbdCollider> = mutableListOf()

    public val particles: List<XpbdParticle>
        get() = mutableParticles

    public val constraints: List<XpbdConstraint>
        get() = mutableConstraints

    public val colliders: List<XpbdCollider>
        get() = mutableColliders

    public var stepCount: Long = 0L
        private set

    init {
        require(gravity.isFinite()) { "gravity must be finite" }
        require(dampingPerSecond.isFinite() && dampingPerSecond >= 0f) { "damping must be >= 0" }
    }

    /** Adds a particle and returns its index, which constraints reference. */
    public fun addParticle(
        position: Vec3,
        mass: Float,
        radius: Float = 0.05f,
        velocity: Vec3 = Vec3.ZERO,
    ): Int {
        require(mass.isFinite() && mass > 0f) { "mass must be positive; use addPinnedParticle for anchors" }
        val particle = XpbdParticle(mutableParticles.size, position, 1f / mass, radius, velocity)
        mutableParticles.add(particle)
        return particle.id
    }

    /** Adds an immovable particle (inverse mass 0). */
    public fun addPinnedParticle(
        position: Vec3,
        radius: Float = 0.05f,
    ): Int {
        val particle = XpbdParticle(mutableParticles.size, position, 0f, radius)
        mutableParticles.add(particle)
        return particle.id
    }

    public fun addConstraint(constraint: XpbdConstraint) {
        mutableConstraints.add(constraint)
    }

    /** Convenience: rigid-or-compliant distance constraint using current separation as rest length. */
    public fun addDistance(
        a: Int,
        b: Int,
        compliance: Float = 0f,
        restLength: Float = -1f,
    ): XpbdDistanceConstraint {
        checkIndex(a)
        checkIndex(b)
        val rest =
            if (restLength >= 0f) {
                restLength
            } else {
                (mutableParticles[a].position - mutableParticles[b].position).length()
            }
        val constraint = XpbdDistanceConstraint(a, b, rest, compliance)
        mutableConstraints.add(constraint)
        return constraint
    }

    public fun addCollider(collider: XpbdCollider) {
        mutableColliders.add(collider)
    }

    /** Applies a force to one particle for the next [step] call only. */
    public fun applyForce(
        particle: Int,
        force: Vec3,
    ) {
        checkIndex(particle)
        require(force.isFinite()) { "force must be finite" }
        mutableParticles[particle].externalForce += force
    }

    /** Applies the same force to every movable particle (wind, explosions). */
    public fun applyForceToAll(force: Vec3) {
        require(force.isFinite()) { "force must be finite" }
        for (particle in mutableParticles) {
            if (!particle.isPinned) particle.externalForce += force
        }
    }

    /** Instantaneous velocity change on one particle. */
    public fun applyImpulse(
        particle: Int,
        impulse: Vec3,
    ) {
        checkIndex(particle)
        require(impulse.isFinite()) { "impulse must be finite" }
        val target = mutableParticles[particle]
        target.velocity += impulse * target.inverseMass
    }

    /**
     * Advances the world by [dt] seconds split into [substeps] XPBD substeps.
     * Each substep: predict positions, reset lambdas, solve every constraint
     * once (Gauss-Seidel, insertion order), project colliders, then derive
     * velocities from positions and apply contact friction.
     */
    public fun step(
        dt: Float,
        substeps: Int = 10,
    ): XpbdStepReport {
        require(dt.isFinite() && dt > 0f) { "dt must be positive" }
        require(substeps >= 1) { "substeps must be >= 1" }
        val h = dt / substeps
        var contacts = 0
        repeat(substeps) {
            contacts += substep(h)
        }
        stepCount++
        for (particle in mutableParticles) {
            particle.externalForce = Vec3.ZERO
        }
        var maxError = 0f
        var errorSum = 0f
        for (constraint in mutableConstraints) {
            val error = abs(constraint.value(mutableParticles))
            if (error > maxError) maxError = error
            errorSum += error
        }
        val meanError = if (mutableConstraints.isEmpty()) 0f else errorSum / mutableConstraints.size
        return XpbdStepReport(substeps, maxError, meanError, kineticEnergy(), contacts)
    }

    private fun substep(h: Float): Int {
        val dampingFactor = max(0f, 1f - dampingPerSecond * h)
        for (particle in mutableParticles) {
            if (particle.isPinned) {
                particle.previousPosition = particle.position
                particle.velocity = Vec3.ZERO
                continue
            }
            val acceleration = gravity + particle.externalForce * particle.inverseMass
            particle.velocity = (particle.velocity + acceleration * h) * dampingFactor
            particle.previousPosition = particle.position
            particle.position += particle.velocity * h
        }
        for (constraint in mutableConstraints) {
            when (constraint) {
                is XpbdDistanceConstraint -> constraint.lambda = 0f
                is XpbdBendingConstraint -> constraint.lambda = 0f
                is XpbdVolumeConstraint -> constraint.lambda = 0f
                is XpbdPinConstraint -> constraint.lambda = 0f
            }
        }
        for (constraint in mutableConstraints) {
            solveConstraint(constraint, h)
        }
        var contacts = 0
        val contactFriction = FloatArray(mutableParticles.size) { -1f }
        for (particle in mutableParticles) {
            if (particle.isPinned) continue
            for (collider in mutableColliders) {
                val projected = collider.project(particle.position, particle.radius)
                if (projected != particle.position) {
                    particle.position = projected
                    contactFriction[particle.id] = max(contactFriction[particle.id], collider.friction)
                    contacts++
                }
            }
        }
        for (particle in mutableParticles) {
            if (particle.isPinned) continue
            particle.velocity = (particle.position - particle.previousPosition) / h
            val friction = contactFriction[particle.id]
            if (friction >= 0f) {
                // Coulomb-style positional friction: bleed tangential velocity
                // proportionally to the normal correction already applied.
                val normalSpeed = particle.velocity.y
                val tangential = Vec3(particle.velocity.x, 0f, particle.velocity.z)
                val tangentialSpeed = tangential.length()
                if (tangentialSpeed > 1e-9f) {
                    val maxReduction = friction * abs(normalSpeed)
                    val scale = max(0f, tangentialSpeed - maxReduction) / tangentialSpeed
                    particle.velocity =
                        Vec3(particle.velocity.x * scale, particle.velocity.y, particle.velocity.z * scale)
                }
            }
        }
        return contacts
    }

    private fun solveConstraint(
        constraint: XpbdConstraint,
        h: Float,
    ) {
        when (constraint) {
            is XpbdDistanceConstraint ->
                constraint.lambda +=
                    solveDistance(
                        constraint.a,
                        constraint.b,
                        constraint.restLength,
                        constraint.compliance,
                        h,
                        constraint.lambda,
                    )
            is XpbdBendingConstraint ->
                constraint.lambda +=
                    solveDistance(
                        constraint.a,
                        constraint.c,
                        constraint.restEndpointDistance,
                        constraint.compliance,
                        h,
                        constraint.lambda,
                    )
            is XpbdVolumeConstraint -> solveVolume(constraint, h)
            is XpbdPinConstraint -> solvePin(constraint, h)
        }
    }

    /** One XPBD distance solve; returns delta-lambda for the caller to accumulate. */
    private fun solveDistance(
        aIndex: Int,
        bIndex: Int,
        restLength: Float,
        compliance: Float,
        h: Float,
        lambda: Float,
    ): Float {
        val a = mutableParticles[aIndex]
        val b = mutableParticles[bIndex]
        val wSum = a.inverseMass + b.inverseMass
        if (wSum == 0f) return 0f
        val offset = a.position - b.position
        val distance = offset.length()
        if (distance < 1e-12f) return 0f
        val normal = offset / distance
        val c = distance - restLength
        val alphaTilde = compliance / (h * h)
        val deltaLambda = (-c - alphaTilde * lambda) / (wSum + alphaTilde)
        val correction = normal * deltaLambda
        a.position += correction * a.inverseMass
        b.position -= correction * b.inverseMass
        return deltaLambda
    }

    private fun solveVolume(
        constraint: XpbdVolumeConstraint,
        h: Float,
    ) {
        val pa = mutableParticles[constraint.a]
        val pb = mutableParticles[constraint.b]
        val pc = mutableParticles[constraint.c]
        val pd = mutableParticles[constraint.d]
        val c = constraint.value(mutableParticles)
        // Gradients of signed volume w.r.t. each vertex.
        val gradB = (pc.position - pa.position).cross(pd.position - pa.position) * (1f / 6f)
        val gradC = (pd.position - pa.position).cross(pb.position - pa.position) * (1f / 6f)
        val gradD = (pb.position - pa.position).cross(pc.position - pa.position) * (1f / 6f)
        val gradA = -(gradB + gradC + gradD)
        val wSum =
            pa.inverseMass * gradA.lengthSquared() +
                pb.inverseMass * gradB.lengthSquared() +
                pc.inverseMass * gradC.lengthSquared() +
                pd.inverseMass * gradD.lengthSquared()
        if (wSum < 1e-18f) return
        val alphaTilde = constraint.compliance / (h * h)
        val deltaLambda = (-c - alphaTilde * constraint.lambda) / (wSum + alphaTilde)
        constraint.lambda += deltaLambda
        pa.position += gradA * (deltaLambda * pa.inverseMass)
        pb.position += gradB * (deltaLambda * pb.inverseMass)
        pc.position += gradC * (deltaLambda * pc.inverseMass)
        pd.position += gradD * (deltaLambda * pd.inverseMass)
    }

    private fun solvePin(
        constraint: XpbdPinConstraint,
        h: Float,
    ) {
        val particle = mutableParticles[constraint.particle]
        if (particle.isPinned) {
            particle.position = constraint.anchor
            return
        }
        val offset = particle.position - constraint.anchor
        val distance = offset.length()
        if (distance < 1e-12f) return
        val normal = offset / distance
        val alphaTilde = constraint.compliance / (h * h)
        val deltaLambda =
            (-distance - alphaTilde * constraint.lambda) / (particle.inverseMass + alphaTilde)
        constraint.lambda += deltaLambda
        particle.position += normal * (deltaLambda * particle.inverseMass)
    }

    /** Total kinetic energy of movable particles, in joules. */
    public fun kineticEnergy(): Float {
        var total = 0f
        for (particle in mutableParticles) {
            if (!particle.isPinned) {
                total += 0.5f * particle.mass * particle.velocity.lengthSquared()
            }
        }
        return total
    }

    /** Mass-weighted centroid of movable particles (ZERO when there are none). */
    public fun centroid(): Vec3 {
        var weighted = Vec3.ZERO
        var totalMass = 0f
        for (particle in mutableParticles) {
            if (!particle.isPinned) {
                weighted += particle.position * particle.mass
                totalMass += particle.mass
            }
        }
        return if (totalMass > 0f) weighted / totalMass else Vec3.ZERO
    }

    /** Axis-aligned bounds over all particles including their radii. */
    public fun bounds(): Aabb {
        require(mutableParticles.isNotEmpty()) { "bounds of empty world" }
        var minPoint = mutableParticles[0].position - Vec3.ONE * mutableParticles[0].radius
        var maxPoint = mutableParticles[0].position + Vec3.ONE * mutableParticles[0].radius
        for (particle in mutableParticles) {
            val r = Vec3.ONE * particle.radius
            minPoint = minPoint.componentMin(particle.position - r)
            maxPoint = maxPoint.componentMax(particle.position + r)
        }
        return Aabb(minPoint, maxPoint)
    }

    public fun snapshot(): XpbdSnapshot =
        XpbdSnapshot(
            stepCount = stepCount,
            positions = mutableParticles.map { it.position },
            previousPositions = mutableParticles.map { it.previousPosition },
            velocities = mutableParticles.map { it.velocity },
        )

    /** Restores a snapshot taken from a world with the same particle count. */
    public fun restore(snapshot: XpbdSnapshot) {
        require(snapshot.positions.size == mutableParticles.size) {
            "snapshot particle count ${snapshot.positions.size} != world ${mutableParticles.size}"
        }
        for (i in mutableParticles.indices) {
            mutableParticles[i].position = snapshot.positions[i]
            mutableParticles[i].previousPosition = snapshot.previousPositions[i]
            mutableParticles[i].velocity = snapshot.velocities[i]
            mutableParticles[i].externalForce = Vec3.ZERO
        }
        stepCount = snapshot.stepCount
    }

    /**
     * FNV-1a 64-bit hash over step count and every particle's raw position and
     * velocity bits. Two runs with identical inputs produce identical hashes;
     * used by the 10k-step determinism tests and by rollback desync checks.
     */
    public fun stateHash(): Long {
        var hash = FNV_OFFSET
        hash = mixLong(hash, stepCount)
        for (particle in mutableParticles) {
            hash = mixFloat(hash, particle.position.x)
            hash = mixFloat(hash, particle.position.y)
            hash = mixFloat(hash, particle.position.z)
            hash = mixFloat(hash, particle.velocity.x)
            hash = mixFloat(hash, particle.velocity.y)
            hash = mixFloat(hash, particle.velocity.z)
        }
        return hash
    }

    private fun checkIndex(index: Int) {
        require(index in mutableParticles.indices) { "particle index $index out of range" }
    }

    public companion object {
        private const val FNV_OFFSET: Long = -3750763034362895579L
        private const val FNV_PRIME: Long = 1099511628211L

        private fun mixLong(
            hash: Long,
            value: Long,
        ): Long {
            var h = hash
            var v = value
            repeat(8) {
                h = (h xor (v and 0xFFL)) * FNV_PRIME
                v = v ushr 8
            }
            return h
        }

        private fun mixFloat(
            hash: Long,
            value: Float,
        ): Long = mixLong(hash, value.toRawBits().toLong() and 0xFFFFFFFFL)

        /**
         * Builds a rope: [segments] + 1 particles from [start] toward [end],
         * distance constraints between neighbours, optional bending stiffness.
         * Returns the particle indices in order.
         */
        public fun buildRope(
            world: XpbdWorld,
            start: Vec3,
            end: Vec3,
            segments: Int,
            totalMass: Float,
            compliance: Float = 0f,
            bendingCompliance: Float = -1f,
            pinStart: Boolean = true,
            pinEnd: Boolean = false,
        ): List<Int> {
            require(segments >= 1) { "rope needs at least one segment" }
            require(totalMass > 0f) { "rope mass must be positive" }
            val indices = mutableListOf<Int>()
            val particleMass = totalMass / (segments + 1)
            for (i in 0..segments) {
                val t = i.toFloat() / segments
                val position = start.lerp(end, t)
                val pinned = (i == 0 && pinStart) || (i == segments && pinEnd)
                indices.add(
                    if (pinned) {
                        world.addPinnedParticle(position)
                    } else {
                        world.addParticle(position, particleMass)
                    },
                )
            }
            for (i in 0 until segments) {
                world.addDistance(indices[i], indices[i + 1], compliance)
            }
            if (bendingCompliance >= 0f) {
                for (i in 0 until segments - 1) {
                    val a = world.particles[indices[i]].position
                    val c = world.particles[indices[i + 2]].position
                    world.addConstraint(
                        XpbdBendingConstraint(
                            indices[i],
                            indices[i + 1],
                            indices[i + 2],
                            (a - c).length(),
                            bendingCompliance,
                        ),
                    )
                }
            }
            return indices
        }

        /**
         * Builds a cloth grid in the plane spanned by [right] and [down] from
         * [origin], with structural, shear and bending constraints. The first
         * row is pinned when [pinFirstRow] is true (a hanging flag/curtain).
         * Returns particle indices row-major: index = row * (columns+1) + col.
         */
        @Suppress("LongParameterList") // factory with defaulted cloth properties
        public fun buildCloth(
            world: XpbdWorld,
            origin: Vec3,
            right: Vec3,
            down: Vec3,
            columns: Int,
            rows: Int,
            totalMass: Float,
            compliance: Float = 0f,
            shearCompliance: Float = 0f,
            bendingCompliance: Float = 1e-4f,
            pinFirstRow: Boolean = true,
        ): List<Int> {
            require(columns >= 1 && rows >= 1) { "cloth needs at least 1x1 cells" }
            require(totalMass > 0f) { "cloth mass must be positive" }
            val particleCount = (columns + 1) * (rows + 1)
            val particleMass = totalMass / particleCount
            val indices = mutableListOf<Int>()
            for (row in 0..rows) {
                for (col in 0..columns) {
                    val position = origin + right * (col.toFloat() / columns) + down * (row.toFloat() / rows)
                    indices.add(
                        if (row == 0 && pinFirstRow) {
                            world.addPinnedParticle(position)
                        } else {
                            world.addParticle(position, particleMass)
                        },
                    )
                }
            }

            fun at(
                row: Int,
                col: Int,
            ): Int = indices[row * (columns + 1) + col]
            for (row in 0..rows) {
                for (col in 0..columns) {
                    if (col < columns) world.addDistance(at(row, col), at(row, col + 1), compliance)
                    if (row < rows) world.addDistance(at(row, col), at(row + 1, col), compliance)
                    if (col < columns && row < rows) {
                        world.addDistance(at(row, col), at(row + 1, col + 1), shearCompliance)
                        world.addDistance(at(row, col + 1), at(row + 1, col), shearCompliance)
                    }
                    if (col + 2 <= columns) {
                        val a = world.particles[at(row, col)].position
                        val c = world.particles[at(row, col + 2)].position
                        world.addConstraint(
                            XpbdBendingConstraint(at(row, col), at(row, col + 1), at(row, col + 2), (a - c).length(), bendingCompliance),
                        )
                    }
                    if (row + 2 <= rows) {
                        val a = world.particles[at(row, col)].position
                        val c = world.particles[at(row + 2, col)].position
                        world.addConstraint(
                            XpbdBendingConstraint(at(row, col), at(row + 1, col), at(row + 2, col), (a - c).length(), bendingCompliance),
                        )
                    }
                }
            }
            return indices
        }

        /**
         * Builds a soft box: 8 corner particles, edge + face-diagonal + body
         * diagonal distance constraints and 5 tetrahedra covering the volume,
         * so the box resists shear and keeps its volume under load.
         */
        public fun buildSoftBox(
            world: XpbdWorld,
            center: Vec3,
            halfExtents: Vec3,
            totalMass: Float,
            compliance: Float = 0f,
            volumeCompliance: Float = 0f,
        ): List<Int> {
            require(totalMass > 0f) { "soft box mass must be positive" }
            require(halfExtents.x > 0f && halfExtents.y > 0f && halfExtents.z > 0f) { "halfExtents must be positive" }
            val indices = mutableListOf<Int>()
            for (corner in 0 until 8) {
                val sx = if (corner and 1 == 0) -1f else 1f
                val sy = if (corner and 2 == 0) -1f else 1f
                val sz = if (corner and 4 == 0) -1f else 1f
                val position =
                    center + Vec3(halfExtents.x * sx, halfExtents.y * sy, halfExtents.z * sz)
                indices.add(world.addParticle(position, totalMass / 8f))
            }
            for (i in 0 until 8) {
                for (j in i + 1 until 8) {
                    world.addDistance(indices[i], indices[j], compliance)
                }
            }
            // Five-tetrahedra decomposition of the cube (one central + four corners
            // is ambiguous; this standard split covers the volume exactly).
            val tetrahedra =
                listOf(
                    intArrayOf(0, 1, 3, 7),
                    intArrayOf(0, 1, 5, 7),
                    intArrayOf(0, 4, 5, 7),
                    intArrayOf(0, 4, 6, 7),
                    intArrayOf(0, 2, 6, 7),
                    intArrayOf(0, 2, 3, 7),
                )
            for (tet in tetrahedra) {
                val rest =
                    XpbdVolumeConstraint.signedVolume(
                        world.particles[indices[tet[0]]].position,
                        world.particles[indices[tet[1]]].position,
                        world.particles[indices[tet[2]]].position,
                        world.particles[indices[tet[3]]].position,
                    )
                world.addConstraint(
                    XpbdVolumeConstraint(
                        indices[tet[0]],
                        indices[tet[1]],
                        indices[tet[2]],
                        indices[tet[3]],
                        rest,
                        volumeCompliance,
                    ),
                )
            }
            return indices
        }
    }
}

/** Small helpers for XPBD material authoring. */
public object XpbdMaterials {
    /** Compliance for a spring of stiffness k (N/m): alpha = 1/k. */
    public fun complianceFromStiffness(stiffnessNewtonsPerMetre: Float): Float {
        require(stiffnessNewtonsPerMetre.isFinite() && stiffnessNewtonsPerMetre > 0f) {
            "stiffness must be positive"
        }
        return 1f / stiffnessNewtonsPerMetre
    }

    /**
     * Compliance of a rod with Young's modulus [youngsModulusPa], cross-section
     * [areaSquareMetres] and length [lengthMetres]: alpha = L / (E * A).
     * Steel cable, nylon rope and rubber all fall out of this one formula.
     */
    public fun rodCompliance(
        youngsModulusPa: Float,
        areaSquareMetres: Float,
        lengthMetres: Float,
    ): Float {
        require(youngsModulusPa > 0f && areaSquareMetres > 0f && lengthMetres > 0f) {
            "rod parameters must be positive"
        }
        return lengthMetres / (youngsModulusPa * areaSquareMetres)
    }

    /** Volume compliance from bulk modulus K (Pa) and rest volume: alpha = 1/(K*V). */
    public fun volumeCompliance(
        bulkModulusPa: Float,
        restVolume: Float,
    ): Float {
        require(bulkModulusPa > 0f && restVolume != 0f) { "bulk modulus must be positive, volume non-zero" }
        return 1f / (bulkModulusPa * abs(restVolume))
    }

    /** Stretch ratio of a distance constraint: 1 at rest, >1 stretched. */
    public fun stretchRatio(
        constraint: XpbdDistanceConstraint,
        particles: List<XpbdParticle>,
    ): Float {
        require(constraint.restLength > 0f) { "stretch ratio needs positive rest length" }
        val current = (particles[constraint.a].position - particles[constraint.b].position).length()
        return current / constraint.restLength
    }

    /** Largest stretch ratio over all distance constraints (tear detection input). */
    public fun maxStretch(world: XpbdWorld): Float {
        var worst = 0f
        for (constraint in world.constraints) {
            if (constraint is XpbdDistanceConstraint && constraint.restLength > 0f) {
                worst = max(worst, stretchRatio(constraint, world.particles))
            }
        }
        return worst
    }

    /** Mean absolute constraint error, a solver-health metric for debug overlays. */
    public fun meanError(world: XpbdWorld): Float {
        if (world.constraints.isEmpty()) return 0f
        var sum = 0f
        for (constraint in world.constraints) {
            sum += abs(constraint.value(world.particles))
        }
        return sum / world.constraints.size
    }

    /** Estimates the effective stiffness (N/m) a compliance produces at substep h. */
    public fun effectiveStiffness(
        compliance: Float,
        substepSeconds: Float,
    ): Float {
        require(compliance >= 0f && substepSeconds > 0f) { "invalid compliance/substep" }
        if (compliance == 0f) return Float.POSITIVE_INFINITY
        return 1f / compliance
    }

    /** Clamps a stretch value into a safe range for material response curves. */
    public fun clampStretch(
        stretch: Float,
        minStretch: Float = 0.5f,
        maxStretch: Float = 2f,
    ): Float = min(maxStretch, max(minStretch, stretch))

    /** Deterministic sqrt guard used by cloth wind code paths. */
    public fun safeLength(v: Vec3): Float = sqrt(max(0f, v.lengthSquared()))
}

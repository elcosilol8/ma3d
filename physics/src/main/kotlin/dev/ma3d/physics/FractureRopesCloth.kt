package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Destruction (Voronoi fracture), ropes/cables, cloth with collision, SPH
 * enhancements (spatial hashing, XSPH, vorticity confinement, CFL timestep)
 * and deterministic physics snapshots with rollback.
 *
 * Everything here is deterministic: seed generation uses a local SplitMix64
 * stream, iteration is insertion-ordered, and snapshot bytes are written in a
 * fixed layout with an FNV-1a checksum, so two runs with the same inputs
 * produce identical hashes — the property rollback netcode relies on.
 */

/** Deterministic SplitMix64 stream (physics-local, no gameplay dependency). */
public class PhysicsRng(
    seed: Long,
) {
    public var state: Long = seed
        private set

    public fun nextLong(): Long {
        state += GOLDEN_GAMMA
        var z = state
        z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
        z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
        return z xor (z ushr 31)
    }

    /** Uniform float in [0, 1). */
    public fun nextFloat(): Float = (nextLong() ushr 40).toFloat() / (1 shl 24).toFloat()

    public fun nextFloatInRange(
        min: Float,
        max: Float,
    ): Float {
        require(max >= min) { "max must be >= min" }
        return min + nextFloat() * (max - min)
    }

    public fun nextVec3InBox(halfExtents: Vec3): Vec3 =
        Vec3(
            nextFloatInRange(-halfExtents.x, halfExtents.x),
            nextFloatInRange(-halfExtents.y, halfExtents.y),
            nextFloatInRange(-halfExtents.z, halfExtents.z),
        )

    public fun snapshotState(): Long = state

    public fun restoreState(snapshot: Long) {
        state = snapshot
    }

    public companion object {
        public const val GOLDEN_GAMMA: Long = -7046029254386353131L
    }
}

/** One convex Voronoi fragment of a fractured box. */
public class FractureFragment(
    public val index: Int,
    /** Seed point that generated this cell, local space. */
    public val seed: Vec3,
    /** Convex polyhedron vertices, local space. */
    public val vertices: List<Vec3>,
    public val volume: Float,
    public val centroid: Vec3,
) {
    init {
        require(volume >= 0f) { "fragment volume must be >= 0" }
        require(centroid.isFinite()) { "fragment centroid must be finite" }
    }

    /** Equivalent sphere radius for broadphase/debris sizing. */
    public val boundingRadius: Float =
        vertices.maxOfOrNull { (it - centroid).length() } ?: 0f

    public fun mass(density: Float): Float {
        require(density > 0f) { "density must be > 0" }
        return density * volume
    }

    /** Creates a dynamic debris body for this fragment in world space. */
    public fun toBody(
        id: Int,
        density: Float,
        origin: Vec3,
        orientation: Quat = Quat.IDENTITY,
        velocity: Vec3 = Vec3.ZERO,
        angularVelocity: Vec3 = Vec3.ZERO,
    ): RigidBody3D {
        val bodyMass = max(0.001f, mass(density))
        val radius = max(0.01f, boundingRadius)
        val body =
            RigidBody3D.box(
                id = id,
                position = origin + orientation.rotate(centroid),
                halfExtents = Vec3(radius, radius, radius) * 0.7f,
                mass = bodyMass,
                orientation = orientation,
                velocity = velocity,
            )
        body.angularVelocity = angularVelocity
        return body
    }
}

/**
 * Voronoi fracture of an axis-aligned box: each seed's cell is the box
 * clipped by the bisector half-spaces against every other seed
 * (Sutherland–Hodgman in 3D via face polygons). Volumes/centroids come from
 * tetrahedron decomposition of the clipped polyhedron, so fragment volumes
 * sum to the box volume (up to float error) — mass is conserved.
 */
public object VoronoiFracture {
    /** A convex polyhedron as oriented faces (vertex indices per face). */
    private class Polyhedron(
        val vertices: MutableList<Vec3>,
        val faces: MutableList<MutableList<Int>>,
    )

    public fun fractureBox(
        halfExtents: Vec3,
        seeds: List<Vec3>,
    ): List<FractureFragment> {
        require(halfExtents.x > 0f && halfExtents.y > 0f && halfExtents.z > 0f) {
            "halfExtents must be positive, got $halfExtents"
        }
        require(seeds.isNotEmpty()) { "fracture needs at least one seed" }
        for (seed in seeds) {
            require(
                abs(seed.x) <= halfExtents.x && abs(seed.y) <= halfExtents.y && abs(seed.z) <= halfExtents.z,
            ) { "seed $seed outside box $halfExtents" }
        }
        val fragments = mutableListOf<FractureFragment>()
        for ((index, seed) in seeds.withIndex()) {
            var cell = boxPolyhedron(halfExtents)
            for ((otherIndex, other) in seeds.withIndex()) {
                if (otherIndex == index) continue
                // Keep the half-space closer to `seed` than to `other`:
                // (p - midpoint) . (other - seed) <= 0.
                val midpoint = (seed + other) * 0.5f
                val normal = other - seed
                if (normal.lengthSquared() < 1e-12f) continue
                cell = clip(cell, midpoint, normal) ?: break
            }
            if (cell.vertices.isEmpty() || cell.faces.isEmpty()) continue
            val (volume, centroid) = volumeAndCentroid(cell)
            if (volume <= 1e-9f) continue
            fragments += FractureFragment(index, seed, cell.vertices.toList(), volume, centroid)
        }
        return fragments
    }

    /**
     * Impact-biased seeds: denser near [impactPoint] (local space), sparser
     * far away — small shards at the hit, big chunks elsewhere.
     */
    public fun impactSeeds(
        halfExtents: Vec3,
        impactPoint: Vec3,
        count: Int,
        rng: PhysicsRng,
        focus: Float = 0.65f,
    ): List<Vec3> {
        require(count >= 1) { "seed count must be >= 1" }
        require(focus in 0f..1f) { "focus must be in [0, 1]" }
        val seeds = mutableListOf<Vec3>()
        seeds += clampToBox(impactPoint, halfExtents)
        while (seeds.size < count) {
            val uniform = rng.nextVec3InBox(halfExtents)
            // Pull a fraction of seeds toward the impact point.
            val t = focus * rng.nextFloat() * rng.nextFloat()
            seeds += clampToBox(uniform.lerp(impactPoint, t), halfExtents)
        }
        return seeds
    }

    public fun uniformSeeds(
        halfExtents: Vec3,
        count: Int,
        rng: PhysicsRng,
    ): List<Vec3> {
        require(count >= 1) { "seed count must be >= 1" }
        return List(count) { rng.nextVec3InBox(halfExtents * 0.95f) }
    }

    private fun clampToBox(
        point: Vec3,
        halfExtents: Vec3,
    ): Vec3 =
        Vec3(
            point.x.coerceIn(-halfExtents.x, halfExtents.x),
            point.y.coerceIn(-halfExtents.y, halfExtents.y),
            point.z.coerceIn(-halfExtents.z, halfExtents.z),
        )

    private fun boxPolyhedron(half: Vec3): Polyhedron {
        val vertices =
            mutableListOf(
                Vec3(-half.x, -half.y, -half.z),
                Vec3(half.x, -half.y, -half.z),
                Vec3(half.x, half.y, -half.z),
                Vec3(-half.x, half.y, -half.z),
                Vec3(-half.x, -half.y, half.z),
                Vec3(half.x, -half.y, half.z),
                Vec3(half.x, half.y, half.z),
                Vec3(-half.x, half.y, half.z),
            )
        // Outward-facing quads (CCW seen from outside).
        val faces =
            mutableListOf(
                mutableListOf(0, 3, 2, 1),
                mutableListOf(4, 5, 6, 7),
                mutableListOf(0, 1, 5, 4),
                mutableListOf(2, 3, 7, 6),
                mutableListOf(0, 4, 7, 3),
                mutableListOf(1, 2, 6, 5),
            )
        return Polyhedron(vertices, faces)
    }

    /** Clips a convex polyhedron by (p - planePoint) . normal <= 0. */
    private fun clip(
        poly: Polyhedron,
        planePoint: Vec3,
        normal: Vec3,
    ): Polyhedron {
        fun distance(p: Vec3): Float = (p - planePoint).dot(normal)
        val newVertices = mutableListOf<Vec3>()
        val vertexRemap = HashMap<Int, Int>()

        fun addVertex(p: Vec3): Int {
            // Deduplicate by quantised position so shared edges stay shared.
            for ((index, existing) in newVertices.withIndex()) {
                if ((existing - p).lengthSquared() < 1e-12f) return index
            }
            newVertices += p
            return newVertices.size - 1
        }
        val newFaces = mutableListOf<MutableList<Int>>()
        val capPoints = mutableListOf<Vec3>()
        for (face in poly.faces) {
            val clipped = mutableListOf<Int>()
            for (i in face.indices) {
                val currentIndex = face[i]
                val nextIndex = face[(i + 1) % face.size]
                val current = poly.vertices[currentIndex]
                val next = poly.vertices[nextIndex]
                val dCurrent = distance(current)
                val dNext = distance(next)
                if (dCurrent <= 1e-9f) {
                    clipped += vertexRemap.getOrPut(currentIndex) { addVertex(current) }
                }
                if ((dCurrent < 0f && dNext > 0f) || (dCurrent > 0f && dNext < 0f)) {
                    val t = dCurrent / (dCurrent - dNext)
                    val intersection = current.lerp(next, t)
                    clipped += addVertex(intersection)
                    capPoints += intersection
                }
            }
            val deduped = clipped.distinct()
            if (deduped.size >= 3) newFaces += deduped.toMutableList()
        }
        if (newFaces.isEmpty()) return Polyhedron(mutableListOf(), mutableListOf())
        // Cap face on the clipping plane, ordered around its centroid.
        if (capPoints.size >= 3) {
            var centre = Vec3.ZERO
            for (p in capPoints) centre += p
            centre /= capPoints.size.toFloat()
            val basis = TangentBasis.fromNormal(normal.normalized())
            val ordered =
                capPoints
                    .distinctBy { Triple(it.x, it.y, it.z) }
                    .sortedBy { kotlin.math.atan2((it - centre).dot(basis.tangent2), (it - centre).dot(basis.tangent1)) }
            // atan2 order around (tangent1, tangent2) winds CCW seen from
            // +normal, which is the cap's outward direction.
            val capIndices = ordered.map { addVertex(it) }.distinct()
            if (capIndices.size >= 3) newFaces += capIndices.toMutableList()
        }
        return Polyhedron(newVertices, newFaces)
    }

    /** Signed volume and centroid via fan triangulation of each face. */
    private fun volumeAndCentroid(poly: Polyhedron): Pair<Float, Vec3> {
        var volume = 0f
        var centroidSum = Vec3.ZERO
        for (face in poly.faces) {
            if (face.size < 3) continue
            val a = poly.vertices[face[0]]
            for (i in 1 until face.size - 1) {
                val b = poly.vertices[face[i]]
                val c = poly.vertices[face[i + 1]]
                val tetraVolume = a.dot(b.cross(c)) / 6f
                volume += tetraVolume
                centroidSum += (a + b + c) * (tetraVolume / 4f)
            }
        }
        if (abs(volume) < 1e-12f) return 0f to Vec3.ZERO
        return abs(volume) to centroidSum / volume
    }
}

/** Damage accumulator that decides when a destructible breaks, and how hard. */
public class Destructible(
    public val halfExtents: Vec3,
    public val density: Float,
    /** Impact energy (joules) needed to fracture. */
    public val fractureEnergy: Float,
    public val fragmentCount: Int = 12,
) {
    init {
        require(density > 0f && fractureEnergy > 0f) { "density/fractureEnergy must be > 0" }
        require(fragmentCount in 2..256) { "fragmentCount must be in 2..256" }
    }

    public var accumulatedDamage: Float = 0f
        private set
    public var isBroken: Boolean = false
        private set

    /** 0 = pristine, 1 = about to break (crack decals/audio pitch). */
    public val damageFraction: Float get() = (accumulatedDamage / fractureEnergy).coerceIn(0f, 1f)

    /**
     * Registers an impact of [energy] joules at [localPoint]. Returns the
     * fragments when this impact breaks the object, null otherwise. Fragment
     * count scales with excess energy: a tap cracks, a bomb shatters.
     */
    public fun applyImpact(
        energy: Float,
        localPoint: Vec3,
        rng: PhysicsRng,
    ): List<FractureFragment>? {
        require(energy.isFinite() && energy >= 0f) { "impact energy must be >= 0" }
        if (isBroken) return null
        accumulatedDamage += energy
        if (accumulatedDamage < fractureEnergy) return null
        isBroken = true
        val excess = accumulatedDamage / fractureEnergy
        val count = (fragmentCount * min(3f, excess)).toInt().coerceIn(2, 256)
        val seeds = VoronoiFracture.impactSeeds(halfExtents, localPoint, count, rng)
        return VoronoiFracture.fractureBox(halfExtents, seeds)
    }

    public fun repair() {
        accumulatedDamage = 0f
        isBroken = false
    }

    public companion object {
        /** Kinetic energy of a body striking at [speed] (impact budgeting). */
        public fun impactEnergy(
            mass: Float,
            speed: Float,
        ): Float {
            require(mass >= 0f && speed.isFinite()) { "invalid mass/speed" }
            return 0.5f * mass * speed * speed
        }

        /**
         * Debris velocities: inherit the parent velocity plus an outward
         * burst from the impact point, scaled by fragment size (small shards
         * fly faster). Deterministic given [rng].
         */
        public fun debrisVelocities(
            fragments: List<FractureFragment>,
            parentVelocity: Vec3,
            impactPointWorld: Vec3,
            origin: Vec3,
            burstSpeed: Float,
            rng: PhysicsRng,
        ): List<Vec3> {
            require(burstSpeed >= 0f) { "burstSpeed must be >= 0" }
            return fragments.map { fragment ->
                val centreWorld = origin + fragment.centroid
                val outward = centreWorld - impactPointWorld
                val direction =
                    if (outward.lengthSquared() > 1e-9f) {
                        outward.normalized()
                    } else {
                        Vec3(rng.nextFloatInRange(-1f, 1f), 1f, rng.nextFloatInRange(-1f, 1f)).normalized()
                    }
                val sizeFactor = 1f / (1f + fragment.volume * 8f)
                val jitter =
                    Vec3(
                        rng.nextFloatInRange(-0.2f, 0.2f),
                        rng.nextFloatInRange(0f, 0.3f),
                        rng.nextFloatInRange(-0.2f, 0.2f),
                    )
                parentVelocity + direction * (burstSpeed * sizeFactor) + jitter * burstSpeed
            }
        }
    }
}

/** One verlet particle of a rope/cloth. */
public class VerletParticle(
    public var position: Vec3,
    public val inverseMass: Float = 1f,
) {
    init {
        require(position.isFinite()) { "particle position must be finite" }
        require(inverseMass >= 0f) { "inverseMass must be >= 0" }
    }

    public var previousPosition: Vec3 = position
    public var pinned: Boolean = false
    public var pinPosition: Vec3? = null

    public val effectiveInverseMass: Float get() = if (pinned || pinPosition != null) 0f else inverseMass

    public fun velocity(dt: Float): Vec3 {
        require(dt > 0f) { "dt must be > 0" }
        return (position - previousPosition) / dt
    }

    public fun setVelocity(
        velocity: Vec3,
        dt: Float,
    ) {
        require(dt > 0f) { "dt must be > 0" }
        previousPosition = position - velocity * dt
    }

    public fun pin(at: Vec3 = position) {
        pinned = true
        pinPosition = at
        position = at
        previousPosition = at
    }

    public fun unpin() {
        pinned = false
        pinPosition = null
    }
}

/**
 * A rope/cable simulated with verlet integration and distance constraints:
 * stretch limits, bending stiffness (skip-one constraints), tension
 * estimation, breaking under load, and attachment to rigid bodies (the rope
 * pulls the body and is pulled by it).
 */
public class RopeCable(
    start: Vec3,
    end: Vec3,
    public val segmentCount: Int,
    public val totalMass: Float = 1f,
    /** 0 = string, 1 = stiff cable. */
    public val bendingStiffness: Float = 0.2f,
    /** Tension (N) above which the rope snaps; +Inf = unbreakable. */
    public val breakTension: Float = Float.POSITIVE_INFINITY,
    public val damping: Float = 0.01f,
) {
    init {
        require(segmentCount >= 1) { "segmentCount must be >= 1" }
        require(totalMass > 0f) { "totalMass must be > 0" }
        require(bendingStiffness in 0f..1f) { "bendingStiffness must be in [0, 1]" }
        require(breakTension > 0f) { "breakTension must be > 0" }
        require(damping in 0f..1f) { "damping must be in [0, 1]" }
    }

    public val restLength: Float = (end - start).length()
    public val segmentRestLength: Float = restLength / segmentCount

    public val particles: List<VerletParticle> =
        List(segmentCount + 1) { i ->
            val t = i.toFloat() / segmentCount
            VerletParticle(start.lerp(end, t), inverseMass = segmentCount / totalMass)
        }

    public var isBroken: Boolean = false
        private set
    public var breakSegment: Int = -1
        private set

    /** Attachment of an endpoint to a rigid body (local anchor). */
    public class Attachment(
        public val body: RigidBody3D,
        public val localAnchor: Vec3,
        public val particleIndex: Int,
    )

    private val attachments = mutableListOf<Attachment>()

    public fun attach(
        particleIndex: Int,
        body: RigidBody3D,
        localAnchor: Vec3,
    ) {
        require(particleIndex in particles.indices) { "particle index out of range" }
        attachments += Attachment(body, localAnchor, particleIndex)
    }

    public fun detachAll() {
        attachments.clear()
    }

    /** Current polyline length (stretch visualisation / winch logic). */
    public fun currentLength(): Float {
        var length = 0f
        for (i in 0 until particles.size - 1) {
            length += (particles[i + 1].position - particles[i].position).length()
        }
        return length
    }

    /** Stretch ratio: 1 = rest length. */
    public fun stretchRatio(): Float = if (restLength > 0f) currentLength() / restLength else 1f

    /**
     * Estimated tension per segment from stretch and particle mass: a
     * Hookean reading of the constraint error, good enough for break checks
     * and audio creaks.
     */
    public fun segmentTensions(dt: Float): List<Float> {
        require(dt > 0f) { "dt must be > 0" }
        val stiffness = totalMass / max(dt * dt, 1e-9f) * 0.01f
        return List(segmentCount) { i ->
            val length = (particles[i + 1].position - particles[i].position).length()
            max(0f, (length - segmentRestLength)) * stiffness
        }
    }

    public fun maxTension(dt: Float): Float = segmentTensions(dt).maxOrNull() ?: 0f

    /**
     * Advances the rope. [gravity] and [wind] are accelerations.
     * [iterations] constraint passes trade stiffness for cost.
     */
    public fun step(
        dt: Float,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
        wind: Vec3 = Vec3.ZERO,
        iterations: Int = 20,
    ) {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite" }
        require(iterations >= 1) { "iterations must be >= 1" }
        val acceleration = gravity + wind
        for (particle in particles) {
            if (particle.effectiveInverseMass == 0f) {
                particle.pinPosition?.let {
                    particle.position = it
                    particle.previousPosition = it
                }
                continue
            }
            val velocity = (particle.position - particle.previousPosition) * (1f - damping)
            particle.previousPosition = particle.position
            particle.position += velocity + acceleration * (dt * dt)
        }
        // Attachments pin endpoints to bodies before solving.
        for (attachment in attachments) {
            val particle = particles[attachment.particleIndex]
            particle.position = attachment.body.localToWorld(attachment.localAnchor)
        }
        // Tension is measured before constraint solving: afterwards the
        // solver has already hidden the stretch that would snap the rope.
        val preSolveTensions = segmentTensions(dt)
        repeat(iterations) {
            for (i in 0 until particles.size - 1) {
                if (isBroken && i == breakSegment) continue
                satisfyDistance(particles[i], particles[i + 1], segmentRestLength, 1f)
            }
            if (bendingStiffness > 0f) {
                for (i in 0 until particles.size - 2) {
                    satisfyDistance(particles[i], particles[i + 2], segmentRestLength * 2f, bendingStiffness)
                }
            }
            for (attachment in attachments) {
                particles[attachment.particleIndex].position =
                    attachment.body.localToWorld(attachment.localAnchor)
            }
        }
        // Reaction forces on attached bodies from endpoint segment tension.
        applyAttachmentForces(dt)
        if (!isBroken && breakTension.isFinite()) {
            val worst = preSolveTensions.indices.maxByOrNull { preSolveTensions[it] } ?: -1
            if (worst >= 0 && preSolveTensions[worst] > breakTension) {
                isBroken = true
                breakSegment = worst
            }
        }
    }

    private fun applyAttachmentForces(dt: Float) {
        for (attachment in attachments) {
            val index = attachment.particleIndex
            val neighbourIndex = if (index == 0) 1 else index - 1
            if (neighbourIndex !in particles.indices) continue
            if (isBroken && (breakSegment == min(index, neighbourIndex))) continue
            val anchorWorld = attachment.body.localToWorld(attachment.localAnchor)
            val neighbour = particles[neighbourIndex].position
            val stretch = (neighbour - anchorWorld).length() - segmentRestLength
            if (stretch <= 0f) continue
            val direction = (neighbour - anchorWorld).normalized()
            val tension = stretch * (totalMass / max(dt * dt, 1e-9f)) * 0.01f
            attachment.body.applyForceAtPoint(direction * tension, anchorWorld)
        }
    }

    private fun satisfyDistance(
        a: VerletParticle,
        b: VerletParticle,
        rest: Float,
        stiffness: Float,
    ) {
        val delta = b.position - a.position
        val distance = delta.length()
        if (distance < 1e-9f) return
        val totalInverse = a.effectiveInverseMass + b.effectiveInverseMass
        if (totalInverse <= 0f) return
        val correction = delta * ((distance - rest) / distance * stiffness)
        a.position += correction * (a.effectiveInverseMass / totalInverse)
        b.position -= correction * (b.effectiveInverseMass / totalInverse)
    }

    public companion object {
        /**
         * Initialises a hanging rope between two anchors with a catenary-like
         * sag (parabola approximation) so it starts near equilibrium.
         */
        public fun hanging(
            start: Vec3,
            end: Vec3,
            segmentCount: Int,
            sag: Float,
            totalMass: Float = 1f,
        ): RopeCable {
            require(sag >= 0f) { "sag must be >= 0" }
            val rope = RopeCable(start, end, segmentCount, totalMass)
            for ((i, particle) in rope.particles.withIndex()) {
                val t = i.toFloat() / segmentCount
                val drop = sag * 4f * t * (1f - t)
                particle.position = Vec3(particle.position.x, particle.position.y - drop, particle.position.z)
                particle.previousPosition = particle.position
            }
            return rope
        }
    }
}

/** Colliders cloth/rope particles can collide with. */
public sealed interface ParticleCollider {
    /** Pushes [particle] out of the collider; returns penetration corrected. */
    public fun collide(
        particle: VerletParticle,
        friction: Float,
    ): Float
}

public class SphereCollider(
    public var centre: Vec3,
    public val radius: Float,
) : ParticleCollider {
    init {
        require(radius > 0f) { "radius must be > 0" }
    }

    override fun collide(
        particle: VerletParticle,
        friction: Float,
    ): Float {
        val delta = particle.position - centre
        val distance = delta.length()
        if (distance >= radius || particle.effectiveInverseMass == 0f) return 0f
        val normal = if (distance > 1e-9f) delta / distance else Vec3.UP
        particle.position = centre + normal * radius
        applyFriction(particle, normal, friction)
        return radius - distance
    }
}

public class CapsuleCollider(
    public var start: Vec3,
    public var end: Vec3,
    public val radius: Float,
) : ParticleCollider {
    init {
        require(radius > 0f) { "radius must be > 0" }
    }

    override fun collide(
        particle: VerletParticle,
        friction: Float,
    ): Float {
        if (particle.effectiveInverseMass == 0f) return 0f
        val axis = end - start
        val lengthSq = axis.lengthSquared()
        val t =
            if (lengthSq > 0f) {
                ((particle.position - start).dot(axis) / lengthSq).coerceIn(0f, 1f)
            } else {
                0f
            }
        val closest = start + axis * t
        val delta = particle.position - closest
        val distance = delta.length()
        if (distance >= radius) return 0f
        val normal = if (distance > 1e-9f) delta / distance else Vec3.UP
        particle.position = closest + normal * radius
        applyFriction(particle, normal, friction)
        return radius - distance
    }
}

public class PlaneCollider(
    public val point: Vec3,
    public val normal: Vec3,
) : ParticleCollider {
    private val unitNormal: Vec3 = normal.normalized()

    override fun collide(
        particle: VerletParticle,
        friction: Float,
    ): Float {
        if (particle.effectiveInverseMass == 0f) return 0f
        val distance = (particle.position - point).dot(unitNormal)
        if (distance >= 0f) return 0f
        particle.position -= unitNormal * distance
        applyFriction(particle, unitNormal, friction)
        return -distance
    }
}

public class BoxCollider(
    public var centre: Vec3,
    public val halfExtents: Vec3,
    public var orientation: Quat = Quat.IDENTITY,
) : ParticleCollider {
    init {
        require(halfExtents.x > 0f && halfExtents.y > 0f && halfExtents.z > 0f) {
            "halfExtents must be positive"
        }
    }

    override fun collide(
        particle: VerletParticle,
        friction: Float,
    ): Float {
        if (particle.effectiveInverseMass == 0f) return 0f
        val local = orientation.conjugate().rotate(particle.position - centre)
        if (abs(local.x) > halfExtents.x || abs(local.y) > halfExtents.y || abs(local.z) > halfExtents.z) {
            return 0f
        }
        // Push out along the axis of least penetration.
        val penX = halfExtents.x - abs(local.x)
        val penY = halfExtents.y - abs(local.y)
        val penZ = halfExtents.z - abs(local.z)
        val correctedLocal: Vec3
        val localNormal: Vec3
        val penetration: Float
        when {
            penX <= penY && penX <= penZ -> {
                val sign = if (local.x >= 0f) 1f else -1f
                correctedLocal = Vec3(sign * halfExtents.x, local.y, local.z)
                localNormal = Vec3(sign, 0f, 0f)
                penetration = penX
            }
            penY <= penZ -> {
                val sign = if (local.y >= 0f) 1f else -1f
                correctedLocal = Vec3(local.x, sign * halfExtents.y, local.z)
                localNormal = Vec3(0f, sign, 0f)
                penetration = penY
            }
            else -> {
                val sign = if (local.z >= 0f) 1f else -1f
                correctedLocal = Vec3(local.x, local.y, sign * halfExtents.z)
                localNormal = Vec3(0f, 0f, sign)
                penetration = penZ
            }
        }
        particle.position = centre + orientation.rotate(correctedLocal)
        applyFriction(particle, orientation.rotate(localNormal), friction)
        return penetration
    }
}

/** Shared particle friction: bleed tangential verlet velocity on contact. */
internal fun applyFriction(
    particle: VerletParticle,
    normal: Vec3,
    friction: Float,
) {
    if (friction <= 0f) return
    val velocity = particle.position - particle.previousPosition
    val normalPart = normal * velocity.dot(normal)
    val tangentPart = velocity - normalPart
    val kept = tangentPart * (1f - friction.coerceIn(0f, 1f))
    particle.previousPosition = particle.position - (normalPart + kept)
}

/**
 * Cloth grid with structural/shear/bend constraints, wind, collision against
 * [ParticleCollider]s and tearing when a constraint overstretches.
 */
public class CollidingCloth(
    public val columns: Int,
    public val rows: Int,
    origin: Vec3,
    public val spacingX: Float,
    public val spacingY: Float,
    public val totalMass: Float = 1f,
    public val damping: Float = 0.02f,
    /** Stretch ratio above which constraints tear; +Inf = untearable. */
    public val tearStretch: Float = Float.POSITIVE_INFINITY,
) {
    init {
        require(columns >= 2 && rows >= 2) { "cloth needs at least 2x2 particles" }
        require(spacingX > 0f && spacingY > 0f) { "spacing must be > 0" }
        require(totalMass > 0f) { "totalMass must be > 0" }
        require(damping in 0f..1f) { "damping must be in [0, 1]" }
    }

    public val particles: List<VerletParticle> =
        List(columns * rows) { index ->
            val column = index % columns
            val row = index / columns
            VerletParticle(
                Vec3(origin.x + column * spacingX, origin.y - row * spacingY, origin.z),
                inverseMass = (columns * rows) / totalMass,
            )
        }

    private class Constraint(
        val a: Int,
        val b: Int,
        val rest: Float,
        val stiffness: Float,
        var intact: Boolean = true,
    )

    private val constraints: MutableList<Constraint> = buildConstraints()

    public val constraintCount: Int get() = constraints.size
    public val intactConstraintCount: Int get() = constraints.count { it.intact }

    private fun buildConstraints(): MutableList<Constraint> {
        val result = mutableListOf<Constraint>()

        fun index(
            column: Int,
            row: Int,
        ): Int = row * columns + column
        for (row in 0 until rows) {
            for (column in 0 until columns) {
                if (column + 1 < columns) {
                    result += Constraint(index(column, row), index(column + 1, row), spacingX, 1f)
                }
                if (row + 1 < rows) {
                    result += Constraint(index(column, row), index(column, row + 1), spacingY, 1f)
                }
                if (column + 1 < columns && row + 1 < rows) {
                    val diagonal = sqrt(spacingX * spacingX + spacingY * spacingY)
                    result += Constraint(index(column, row), index(column + 1, row + 1), diagonal, 0.9f)
                    result += Constraint(index(column + 1, row), index(column, row + 1), diagonal, 0.9f)
                }
                if (column + 2 < columns) {
                    result += Constraint(index(column, row), index(column + 2, row), spacingX * 2f, 0.3f)
                }
                if (row + 2 < rows) {
                    result += Constraint(index(column, row), index(column, row + 2), spacingY * 2f, 0.3f)
                }
            }
        }
        return result
    }

    public fun particle(
        column: Int,
        row: Int,
    ): VerletParticle {
        require(column in 0 until columns && row in 0 until rows) { "cloth index out of range" }
        return particles[row * columns + column]
    }

    /** Pins the whole top row (curtain/flag). */
    public fun pinTopRow() {
        for (column in 0 until columns) particle(column, 0).pin()
    }

    public fun pinCorners() {
        particle(0, 0).pin()
        particle(columns - 1, 0).pin()
    }

    public fun centreOfMass(): Vec3 {
        var sum = Vec3.ZERO
        for (particle in particles) sum += particle.position
        return sum / particles.size.toFloat()
    }

    /** Worst constraint stretch ratio among intact constraints. */
    public fun maxStretch(): Float {
        var worst = 0f
        for (constraint in constraints) {
            if (!constraint.intact) continue
            val distance = (particles[constraint.b].position - particles[constraint.a].position).length()
            worst = max(worst, distance / constraint.rest)
        }
        return worst
    }

    public fun step(
        dt: Float,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
        wind: Vec3 = Vec3.ZERO,
        colliders: List<ParticleCollider> = emptyList(),
        friction: Float = 0.2f,
        iterations: Int = 12,
    ) {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite" }
        require(iterations >= 1) { "iterations must be >= 1" }
        val acceleration = gravity + wind
        for (particle in particles) {
            if (particle.effectiveInverseMass == 0f) {
                particle.pinPosition?.let {
                    particle.position = it
                    particle.previousPosition = it
                }
                continue
            }
            val velocity = (particle.position - particle.previousPosition) * (1f - damping)
            particle.previousPosition = particle.position
            particle.position += velocity + acceleration * (dt * dt)
        }
        repeat(iterations) {
            for (constraint in constraints) {
                if (!constraint.intact) continue
                val a = particles[constraint.a]
                val b = particles[constraint.b]
                val delta = b.position - a.position
                val distance = delta.length()
                if (distance < 1e-9f) continue
                if (distance / constraint.rest > tearStretch) {
                    constraint.intact = false
                    continue
                }
                val totalInverse = a.effectiveInverseMass + b.effectiveInverseMass
                if (totalInverse <= 0f) continue
                val correction = delta * ((distance - constraint.rest) / distance * constraint.stiffness)
                a.position += correction * (a.effectiveInverseMass / totalInverse)
                b.position -= correction * (b.effectiveInverseMass / totalInverse)
            }
            for (collider in colliders) {
                for (particle in particles) collider.collide(particle, friction)
            }
        }
    }
}

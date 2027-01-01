package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Mass-spring soft bodies and cloth.
 *
 * Integration is Verlet (position based): each particle stores current and
 * previous position, velocity is implicit. Springs are distance constraints
 * solved by Gauss-Seidel relaxation in insertion order, which is unconditionally
 * stable for cloth-like structures and deterministic. Structural, shear and
 * bend springs are distinguished because cloth needs all three families with
 * different stiffness; tearing removes springs stretched past a factor.
 *
 * Collisions are deliberately scoped: ground plane, spheres and AABBs as
 * positional push-out with friction. That covers flags, capes, nets, jelly
 * cubes resting on floors and soft props without pretending to be a full
 * FEM solver.
 */

public enum class SpringKind { STRUCTURAL, SHEAR, BEND, CUSTOM }

public class SoftParticle(
    public val id: Int,
    position: Vec3,
    public val mass: Float = 1f,
) {
    public var position: Vec3 = position
        set(value) {
            require(value.isFinite()) { "position must be finite, got $value" }
            field = value
        }

    public var previousPosition: Vec3 = position
        set(value) {
            require(value.isFinite()) { "previousPosition must be finite, got $value" }
            field = value
        }

    /** Pinned particles never move (cloth attached to a pole, etc.). */
    public var pinned: Boolean = false

    /** Optional pin target; when set the particle is held exactly there. */
    public var pinPosition: Vec3? = null

    public val inverseMass: Float = if (mass.isInfinite()) 0f else 1f / mass

    init {
        require(id >= 0) { "particle id must >= 0, got $id" }
        require(position.isFinite()) { "position must be finite" }
        require(mass > 0f && !mass.isNaN()) { "mass must be > 0 (or +Inf), got $mass" }
    }

    public fun effectiveInverseMass(): Float = if (pinned || pinPosition != null) 0f else inverseMass

    /** Implicit Verlet velocity for the step size that produced the motion. */
    public fun velocity(dt: Float): Vec3 {
        require(dt > 0f) { "dt must be > 0, got $dt" }
        return (position - previousPosition) / dt
    }

    public fun setVelocity(
        velocity: Vec3,
        dt: Float,
    ) {
        require(velocity.isFinite() && dt > 0f) { "velocity/dt invalid" }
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

public class SoftSpring(
    public val a: Int,
    public val b: Int,
    public val restLength: Float,
    public val stiffness: Float = 1f,
    public val kind: SpringKind = SpringKind.STRUCTURAL,
) {
    /** Set false when torn; torn springs exert nothing. */
    public var intact: Boolean = true
        internal set

    init {
        require(a >= 0 && b >= 0 && a != b) { "spring endpoints invalid: $a, $b" }
        require(restLength.isFinite() && restLength > 0f) {
            "restLength must be > 0, got $restLength"
        }
        require(stiffness.isFinite() && stiffness in 0f..1f) {
            "stiffness must be in [0, 1], got $stiffness"
        }
    }
}

public class SoftBody(
    public val gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    public val damping: Float = 0.01f,
    public val solverIterations: Int = 8,
) {
    private val particleList: MutableList<SoftParticle> = mutableListOf()
    private val springList: MutableList<SoftSpring> = mutableListOf()
    private var accumulatedForce: Vec3 = Vec3.ZERO

    /** Stretch factor (length/rest) beyond which springs tear; +Inf disables. */
    public var tearFactor: Float = Float.POSITIVE_INFINITY

    public var stepCount: Long = 0L
        private set

    init {
        require(gravity.isFinite()) { "gravity must be finite" }
        require(damping.isFinite() && damping in 0f..1f) {
            "damping must be in [0, 1], got $damping"
        }
        require(solverIterations > 0) { "solverIterations must be > 0" }
    }

    public fun addParticle(
        position: Vec3,
        mass: Float = 1f,
    ): SoftParticle {
        val particle = SoftParticle(particleList.size, position, mass)
        particleList.add(particle)
        return particle
    }

    public fun addSpring(
        a: Int,
        b: Int,
        stiffness: Float = 1f,
        kind: SpringKind = SpringKind.STRUCTURAL,
        restLength: Float? = null,
    ): SoftSpring {
        require(a in particleList.indices && b in particleList.indices) {
            "spring endpoints out of range: $a, $b (particles=${particleList.size})"
        }
        val rest = restLength ?: particleList[a].position.distanceTo(particleList[b].position)
        val spring = SoftSpring(a, b, rest, stiffness, kind)
        springList.add(spring)
        return spring
    }

    public fun particles(): List<SoftParticle> = particleList.toList()

    public fun springs(): List<SoftSpring> = springList.toList()

    public fun particle(id: Int): SoftParticle {
        require(id in particleList.indices) { "no particle $id" }
        return particleList[id]
    }

    public val particleCount: Int get() = particleList.size
    public val springCount: Int get() = springList.size
    public val intactSpringCount: Int get() = springList.count { it.intact }

    /** Uniform external force (wind) applied to every unpinned particle. */
    public fun applyUniformForce(force: Vec3) {
        require(force.isFinite()) { "force must be finite" }
        accumulatedForce += force
    }

    public fun centreOfMass(): Vec3 {
        require(particleList.isNotEmpty()) { "soft body has no particles" }
        var total = 0f
        var weighted = Vec3.ZERO
        for (particle in particleList) {
            if (particle.mass.isFinite()) {
                total += particle.mass
                weighted += particle.position * particle.mass
            }
        }
        require(total > 0f) { "no finite-mass particles" }
        return weighted / total
    }

    /** Mean spring stretch |length/rest - 1| over intact springs. */
    public fun meanStretchError(): Float {
        val intact = springList.filter { it.intact }
        if (intact.isEmpty()) return 0f
        var sum = 0f
        for (spring in intact) {
            val length =
                particleList[spring.a]
                    .position
                    .distanceTo(particleList[spring.b].position)
            sum += abs(length / spring.restLength - 1f)
        }
        return sum / intact.size
    }

    public fun maxStretch(): Float {
        var worst = 0f
        for (spring in springList) {
            if (!spring.intact) continue
            val length =
                particleList[spring.a]
                    .position
                    .distanceTo(particleList[spring.b].position)
            worst = max(worst, length / spring.restLength)
        }
        return worst
    }

    /**
     * Advances the body: Verlet integrate, relax springs [solverIterations]
     * times, then resolve collisions against the supplied shapes. Collision
     * shapes are optional so free-floating cloth stays cheap.
     */
    public fun step(
        dt: Float,
        groundPlane: Plane? = null,
        sphereColliders: List<Sphere> = emptyList(),
        boxColliders: List<Aabb> = emptyList(),
        friction: Float = 0.5f,
    ) {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite, got $dt" }
        require(friction.isFinite() && friction >= 0f) { "friction must be >= 0" }
        stepCount++
        val force = accumulatedForce
        accumulatedForce = Vec3.ZERO
        val keep = 1f - damping

        for (particle in particleList) {
            val pin = particle.pinPosition
            if (pin != null) {
                particle.position = pin
                particle.previousPosition = pin
                continue
            }
            if (particle.pinned || particle.inverseMass == 0f) continue
            val current = particle.position
            val velocity = (current - particle.previousPosition) * keep
            val acceleration = gravity + force * particle.inverseMass
            particle.previousPosition = current
            particle.position = current + velocity + acceleration * (dt * dt)
        }

        repeat(solverIterations) {
            for (spring in springList) {
                if (spring.intact) solveSpring(spring)
            }
            resolveCollisions(groundPlane, sphereColliders, boxColliders, friction)
        }
        tearOverstretched()
    }

    private fun solveSpring(spring: SoftSpring) {
        val a = particleList[spring.a]
        val b = particleList[spring.b]
        val wa = a.effectiveInverseMass()
        val wb = b.effectiveInverseMass()
        val total = wa + wb
        if (total <= 0f) return
        val delta = b.position - a.position
        val distance = delta.length()
        if (distance < 1e-9f) return
        val difference = (distance - spring.restLength) / distance
        val correction = delta * (difference * spring.stiffness)
        a.position += correction * (wa / total)
        b.position -= correction * (wb / total)
    }

    private fun resolveCollisions(
        groundPlane: Plane?,
        spheres: List<Sphere>,
        boxes: List<Aabb>,
        friction: Float,
    ) {
        if (groundPlane == null && spheres.isEmpty() && boxes.isEmpty()) return
        for (particle in particleList) {
            if (particle.effectiveInverseMass() <= 0f) continue
            if (groundPlane != null) {
                val distance = groundPlane.signedDistance(particle.position)
                if (distance < 0f) {
                    particle.position -= groundPlane.normal * distance
                    applyFriction(particle, groundPlane.normal, friction)
                }
            }
            for (sphere in spheres) {
                val delta = particle.position - sphere.center
                val distance = delta.length()
                if (distance < sphere.radius) {
                    val normal = if (distance > 1e-9f) delta / distance else Vec3.UP
                    particle.position = sphere.center + normal * sphere.radius
                    applyFriction(particle, normal, friction)
                }
            }
            for (box in boxes) {
                if (box.contains(particle.position)) {
                    val closest = box.closestPoint(particle.position)
                    // Push out along the smallest exit axis.
                    val exits =
                        listOf(
                            Vec3(box.max.x - particle.position.x, 0f, 0f),
                            Vec3(box.min.x - particle.position.x, 0f, 0f),
                            Vec3(0f, box.max.y - particle.position.y, 0f),
                            Vec3(0f, box.min.y - particle.position.y, 0f),
                            Vec3(0f, 0f, box.max.z - particle.position.z),
                            Vec3(0f, 0f, box.min.z - particle.position.z),
                        )
                    val exit = exits.minByOrNull { it.lengthSquared() } ?: Vec3.ZERO
                    particle.position += exit
                    val normal =
                        if (exit.lengthSquared() > 0f) {
                            exit.normalized()
                        } else {
                            Vec3.UP
                        }
                    applyFriction(particle, normal, friction)
                    check(closest.isFinite())
                }
            }
        }
    }

    private fun applyFriction(
        particle: SoftParticle,
        normal: Vec3,
        friction: Float,
    ) {
        if (friction <= 0f) return
        // Move previous position toward current tangentially: kills part of
        // the tangential Verlet velocity.
        val velocity = particle.position - particle.previousPosition
        val tangent = velocity - normal * velocity.dot(normal)
        particle.previousPosition += tangent * friction.coerceIn(0f, 1f)
    }

    private fun tearOverstretched() {
        if (tearFactor.isInfinite()) return
        for (spring in springList) {
            if (!spring.intact) continue
            val length =
                particleList[spring.a]
                    .position
                    .distanceTo(particleList[spring.b].position)
            if (length > spring.restLength * tearFactor) {
                spring.intact = false
            }
        }
    }

    /** Repairs all torn springs. */
    public fun repairAll() {
        for (spring in springList) spring.intact = true
    }

    public fun stateHash(): Long {
        var hash = -3750763034362895579L
        for (particle in particleList) {
            for (value in listOf(
                particle.position.x,
                particle.position.y,
                particle.position.z,
            )) {
                var v = value.toRawBits().toLong()
                repeat(8) {
                    hash = hash xor (v and 0xFFL)
                    hash *= 1099511628211L
                    v = v ushr 8
                }
            }
        }
        return hash
    }

    public companion object {
        /**
         * Rectangular cloth grid in the XZ... actually XY plane facing +Z:
         * [columns] x [rows] particles spaced [spacing] apart, origin at
         * [origin] (top-left by convention), structural + shear + bend
         * springs. Pin the top row with [pinTopRow].
         */
        @Suppress("LongParameterList") // factory with defaulted cloth properties
        public fun cloth(
            columns: Int,
            rows: Int,
            spacing: Float,
            origin: Vec3 = Vec3.ZERO,
            particleMass: Float = 1f,
            structuralStiffness: Float = 1f,
            shearStiffness: Float = 0.9f,
            bendStiffness: Float = 0.5f,
            pinTopRow: Boolean = true,
            gravity: Vec3 = Vec3(0f, -9.81f, 0f),
        ): SoftBody {
            require(columns >= 2 && rows >= 2) { "cloth needs at least 2x2 particles" }
            require(spacing.isFinite() && spacing > 0f) { "spacing must be > 0" }
            val body = SoftBody(gravity = gravity)
            for (row in 0 until rows) {
                for (col in 0 until columns) {
                    val position = origin + Vec3(col * spacing, -row * spacing, 0f)
                    val particle = body.addParticle(position, particleMass)
                    if (pinTopRow && row == 0) particle.pin(position)
                }
            }

            fun index(
                col: Int,
                row: Int,
            ): Int = row * columns + col
            for (row in 0 until rows) {
                for (col in 0 until columns) {
                    if (col + 1 < columns) {
                        body.addSpring(
                            index(col, row),
                            index(col + 1, row),
                            structuralStiffness,
                            SpringKind.STRUCTURAL,
                        )
                    }
                    if (row + 1 < rows) {
                        body.addSpring(
                            index(col, row),
                            index(col, row + 1),
                            structuralStiffness,
                            SpringKind.STRUCTURAL,
                        )
                    }
                    if (col + 1 < columns && row + 1 < rows) {
                        body.addSpring(
                            index(col, row),
                            index(col + 1, row + 1),
                            shearStiffness,
                            SpringKind.SHEAR,
                        )
                        body.addSpring(
                            index(col + 1, row),
                            index(col, row + 1),
                            shearStiffness,
                            SpringKind.SHEAR,
                        )
                    }
                    if (col + 2 < columns) {
                        body.addSpring(
                            index(col, row),
                            index(col + 2, row),
                            bendStiffness,
                            SpringKind.BEND,
                        )
                    }
                    if (row + 2 < rows) {
                        body.addSpring(
                            index(col, row),
                            index(col, row + 2),
                            bendStiffness,
                            SpringKind.BEND,
                        )
                    }
                }
            }
            return body
        }

        /**
         * Jelly cube: [resolution]^3 particles in a box of [size], connected
         * to face neighbours (structural) and face diagonals (shear). Volume
         * preservation is approximated by the diagonal springs; honest scope:
         * good for squashy props, not for precision soft-body work.
         */
        public fun jellyCube(
            resolution: Int,
            size: Float,
            centre: Vec3 = Vec3.ZERO,
            particleMass: Float = 1f,
            stiffness: Float = 0.9f,
            gravity: Vec3 = Vec3(0f, -9.81f, 0f),
        ): SoftBody {
            require(resolution >= 2) { "resolution must be >= 2" }
            require(size.isFinite() && size > 0f) { "size must be > 0" }
            val body = SoftBody(gravity = gravity)
            val spacing = size / (resolution - 1)
            val offset = centre - Vec3(size, size, size) * 0.5f

            for (z in 0 until resolution) {
                for (y in 0 until resolution) {
                    for (x in 0 until resolution) {
                        body.addParticle(
                            offset + Vec3(x * spacing, y * spacing, z * spacing),
                            particleMass,
                        )
                    }
                }
            }
            linkJellySprings(body, resolution, stiffness)
            return body
        }

        /** Face-neighbour (structural) + face-diagonal (shear) springs. */
        private fun linkJellySprings(
            body: SoftBody,
            resolution: Int,
            stiffness: Float,
        ) {
            val directions =
                listOf(
                    Triple(1, 0, 0),
                    Triple(0, 1, 0),
                    Triple(0, 0, 1),
                    Triple(1, 1, 0),
                    Triple(1, -1, 0),
                    Triple(1, 0, 1),
                    Triple(1, 0, -1),
                    Triple(0, 1, 1),
                    Triple(0, 1, -1),
                    Triple(1, 1, 1),
                    Triple(1, 1, -1),
                    Triple(1, -1, 1),
                    Triple(1, -1, -1),
                )
            for (z in 0 until resolution) {
                for (y in 0 until resolution) {
                    for (x in 0 until resolution) {
                        linkJellyParticle(body, resolution, stiffness, directions, x, y, z)
                    }
                }
            }
        }

        private fun linkJellyParticle(
            body: SoftBody,
            resolution: Int,
            stiffness: Float,
            directions: List<Triple<Int, Int, Int>>,
            x: Int,
            y: Int,
            z: Int,
        ) {
            fun index(
                px: Int,
                py: Int,
                pz: Int,
            ): Int = (pz * resolution + py) * resolution + px
            for ((dx, dy, dz) in directions) {
                val nx = x + dx
                val ny = y + dy
                val nz = z + dz
                if (nx in 0 until resolution &&
                    ny in 0 until resolution &&
                    nz in 0 until resolution
                ) {
                    val kind =
                        if (abs(dx) + abs(dy) + abs(dz) == 1) {
                            SpringKind.STRUCTURAL
                        } else {
                            SpringKind.SHEAR
                        }
                    body.addSpring(
                        index(x, y, z),
                        index(nx, ny, nz),
                        stiffness,
                        kind,
                    )
                }
            }
        }

        /** Rope/chain of [segments] + 1 particles from [start] toward [direction]. */
        public fun rope(
            segments: Int,
            segmentLength: Float,
            start: Vec3,
            direction: Vec3 = Vec3(0f, -1f, 0f),
            particleMass: Float = 1f,
            stiffness: Float = 1f,
            pinStart: Boolean = true,
            gravity: Vec3 = Vec3(0f, -9.81f, 0f),
        ): SoftBody {
            require(segments >= 1) { "segments must be >= 1" }
            require(segmentLength.isFinite() && segmentLength > 0f) {
                "segmentLength must be > 0"
            }
            val dir = direction.normalized()
            val body = SoftBody(gravity = gravity)
            for (i in 0..segments) {
                val position = start + dir * (segmentLength * i)
                val particle = body.addParticle(position, particleMass)
                if (pinStart && i == 0) particle.pin(position)
            }
            for (i in 0 until segments) {
                body.addSpring(i, i + 1, stiffness, SpringKind.STRUCTURAL)
            }
            return body
        }

        /** Approximate cloth area from structural quads (for wind/drag tuning). */
        public fun clothArea(
            body: SoftBody,
            columns: Int,
            rows: Int,
        ): Float {
            require(columns >= 2 && rows >= 2) { "columns/rows must be >= 2" }
            require(body.particleCount >= columns * rows) { "body too small for grid" }
            var area = 0f

            fun p(
                col: Int,
                row: Int,
            ): Vec3 = body.particle(row * columns + col).position
            for (row in 0 until rows - 1) {
                for (col in 0 until columns - 1) {
                    val a = p(col, row)
                    val b = p(col + 1, row)
                    val c = p(col, row + 1)
                    val d = p(col + 1, row + 1)
                    area += 0.5f * (b - a).cross(c - a).length()
                    area += 0.5f * (b - d).cross(c - d).length()
                }
            }
            return area
        }

        /** Wind force on cloth: pressure along the mean normal, scaled by area. */
        public fun windForce(
            body: SoftBody,
            columns: Int,
            rows: Int,
            windVelocity: Vec3,
            airDensity: Float = 1.225f,
            dragCoefficient: Float = 1.1f,
        ): Vec3 {
            require(windVelocity.isFinite()) { "windVelocity must be finite" }
            val area = clothArea(body, columns, rows)
            val speed = windVelocity.length()
            if (speed < 1e-9f || area <= 0f) return Vec3.ZERO
            val magnitude = 0.5f * airDensity * dragCoefficient * area * speed * speed
            return windVelocity.normalized() * magnitude
        }

        internal fun sqrtPositive(value: Float): Float = if (value > 0f) sqrt(value) else 0f
    }
}

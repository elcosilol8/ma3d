package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Smoothed-particle hydrodynamics (SPH) fluid, 2D or 3D.
 *
 * Classic weakly-compressible SPH (Müller et al.): poly6 kernel for density,
 * spiky kernel gradient for pressure, viscosity kernel laplacian for
 * viscosity. Neighbour search uses a uniform hash grid rebuilt each step;
 * iteration order is particle-id order and neighbour lists are sorted, so
 * the simulation is deterministic for identical inputs.
 *
 * 2D mode simply pins z = 0 and zeroes z velocity/force; kernels use the 3D
 * normalisation constants with a rest density the caller tunes, which is the
 * standard pragmatic approach for game fluids. Boundary handling is an
 * axis-aligned container with restitution/friction, plus optional sphere
 * obstacles pushed out positionally.
 */

public class SphParticle(
    public val id: Int,
    position: Vec3,
    velocity: Vec3 = Vec3.ZERO,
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

    public var density: Float = 0f
        internal set
    public var pressure: Float = 0f
        internal set

    internal var force: Vec3 = Vec3.ZERO

    init {
        require(id >= 0) { "particle id must >= 0, got $id" }
        require(position.isFinite() && velocity.isFinite()) {
            "position/velocity must be finite"
        }
    }
}

/** SPH smoothing kernels with the standard normalisation constants. */
public object SphKernels {
    public const val PI: Float = 3.141592653589793f

    /** Poly6 kernel W(r, h); zero outside the support radius h. */
    public fun poly6(
        distanceSquared: Float,
        h: Float,
    ): Float {
        require(h > 0f) { "h must be > 0, got $h" }
        val h2 = h * h
        if (distanceSquared >= h2) return 0f
        val term = h2 - distanceSquared
        val h9 = h2 * h2 * h2 * h2 * h
        return 315f / (64f * PI * h9) * term * term * term
    }

    /** Gradient of the spiky kernel, as a scalar factor times (r / |r|). */
    public fun spikyGradientFactor(
        distance: Float,
        h: Float,
    ): Float {
        require(h > 0f) { "h must be > 0, got $h" }
        if (distance >= h || distance <= 0f) return 0f
        val term = h - distance
        val h6 = h * h * h * h * h * h
        return -45f / (PI * h6) * term * term
    }

    /** Laplacian of the viscosity kernel. */
    public fun viscosityLaplacian(
        distance: Float,
        h: Float,
    ): Float {
        require(h > 0f) { "h must be > 0, got $h" }
        if (distance >= h) return 0f
        val h6 = h * h * h * h * h * h
        return 45f / (PI * h6) * (h - distance)
    }

    /** Poly6 gradient factor (used for surface tension / colour field). */
    public fun poly6GradientFactor(
        distanceSquared: Float,
        h: Float,
    ): Float {
        require(h > 0f) { "h must be > 0, got $h" }
        val h2 = h * h
        if (distanceSquared >= h2) return 0f
        val term = h2 - distanceSquared
        val h9 = h2 * h2 * h2 * h2 * h
        return -945f / (32f * PI * h9) * term * term
    }

    /** Poly6 laplacian (colour-field curvature for surface tension). */
    public fun poly6Laplacian(
        distanceSquared: Float,
        h: Float,
    ): Float {
        require(h > 0f) { "h must be > 0, got $h" }
        val h2 = h * h
        if (distanceSquared >= h2) return 0f
        val h9 = h2 * h2 * h2 * h2 * h
        return -945f / (32f * PI * h9) *
            (h2 - distanceSquared) * (3f * h2 - 7f * distanceSquared)
    }
}

public class SphFluid(
    /** Smoothing radius h. */
    public val smoothingRadius: Float = 0.1f,
    public val particleMass: Float = 0.02f,
    public val restDensity: Float = 1000f,
    /** Gas constant k in p = k (rho - rho0); higher = stiffer, smaller dt. */
    public val gasConstant: Float = 2000f,
    public val viscosity: Float = 0.1f,
    public val gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    public val twoDimensional: Boolean = false,
    /** Surface-tension coefficient; 0 disables the colour-field force. */
    public val surfaceTension: Float = 0f,
) {
    private val particleList: MutableList<SphParticle> = mutableListOf()

    /** Container bounds; particles are clamped inside with restitution. */
    public var bounds: Aabb? = null
    public var boundaryRestitution: Float = 0.2f
    public var boundaryFriction: Float = 0.1f

    public var stepCount: Long = 0L
        private set

    init {
        require(smoothingRadius.isFinite() && smoothingRadius > 0f) {
            "smoothingRadius must be > 0, got $smoothingRadius"
        }
        require(particleMass.isFinite() && particleMass > 0f) {
            "particleMass must be > 0, got $particleMass"
        }
        require(restDensity.isFinite() && restDensity > 0f) {
            "restDensity must be > 0, got $restDensity"
        }
        require(gasConstant.isFinite() && gasConstant >= 0f) {
            "gasConstant must be >= 0, got $gasConstant"
        }
        require(viscosity.isFinite() && viscosity >= 0f) {
            "viscosity must be >= 0, got $viscosity"
        }
        require(gravity.isFinite()) { "gravity must be finite" }
        require(surfaceTension.isFinite() && surfaceTension >= 0f) {
            "surfaceTension must be >= 0, got $surfaceTension"
        }
    }

    public fun addParticle(
        position: Vec3,
        velocity: Vec3 = Vec3.ZERO,
    ): SphParticle {
        val pos = if (twoDimensional) Vec3(position.x, position.y, 0f) else position
        val vel = if (twoDimensional) Vec3(velocity.x, velocity.y, 0f) else velocity
        val particle = SphParticle(particleList.size, pos, vel)
        particleList.add(particle)
        return particle
    }

    /**
     * Fills a box region with a regular lattice of particles. Returns how
     * many were added. Spacing defaults to h * 0.6 (typical SPH packing).
     */
    public fun addBlock(
        min: Vec3,
        max: Vec3,
        spacing: Float = smoothingRadius * 0.6f,
    ): Int {
        require(spacing.isFinite() && spacing > 0f) { "spacing must be > 0, got $spacing" }
        require(min.x <= max.x && min.y <= max.y && min.z <= max.z) {
            "block min must be <= max, got $min..$max"
        }
        var added = 0
        var x = min.x
        while (x <= max.x) {
            var y = min.y
            while (y <= max.y) {
                if (twoDimensional) {
                    addParticle(Vec3(x, y, 0f))
                    added++
                } else {
                    var z = min.z
                    while (z <= max.z) {
                        addParticle(Vec3(x, y, z))
                        added++
                        z += spacing
                    }
                }
                y += spacing
            }
            x += spacing
        }
        return added
    }

    public fun particles(): List<SphParticle> = particleList.toList()

    public val particleCount: Int get() = particleList.size

    public fun clear() {
        particleList.clear()
    }

    /** Mean density of the last computed step (0 before the first step). */
    public fun meanDensity(): Float {
        if (particleList.isEmpty()) return 0f
        return particleList.sumOf { it.density.toDouble() }.toFloat() / particleList.size
    }

    public fun maxDensity(): Float = particleList.maxOfOrNull { it.density } ?: 0f

    public fun centreOfMass(): Vec3 {
        require(particleList.isNotEmpty()) { "fluid has no particles" }
        var sum = Vec3.ZERO
        for (particle in particleList) sum += particle.position
        return sum / particleList.size.toFloat()
    }

    public fun totalKineticEnergy(): Float {
        var sum = 0f
        for (particle in particleList) {
            sum += 0.5f * particleMass * particle.velocity.lengthSquared()
        }
        return sum
    }

    public fun totalMomentum(): Vec3 {
        var sum = Vec3.ZERO
        for (particle in particleList) sum += particle.velocity * particleMass
        return sum
    }

    private data class CellKey(
        val x: Int,
        val y: Int,
        val z: Int,
    )

    private fun cellOf(position: Vec3): CellKey {
        val inv = 1f / smoothingRadius
        return CellKey(
            floor(position.x * inv).toInt(),
            floor(position.y * inv).toInt(),
            if (twoDimensional) 0 else floor(position.z * inv).toInt(),
        )
    }

    /** Neighbour ids (including self) within h of [particle], ascending. */
    public fun neighboursOf(particle: SphParticle): List<Int> {
        val grid = buildGrid()
        return neighboursInGrid(particle, grid)
    }

    private fun buildGrid(): Map<CellKey, List<Int>> {
        val grid = HashMap<CellKey, MutableList<Int>>()
        for (particle in particleList) {
            grid.getOrPut(cellOf(particle.position)) { mutableListOf() }.add(particle.id)
        }
        return grid
    }

    private fun neighboursInGrid(
        particle: SphParticle,
        grid: Map<CellKey, List<Int>>,
    ): List<Int> {
        val centre = cellOf(particle.position)
        val h2 = smoothingRadius * smoothingRadius
        val out = mutableListOf<Int>()
        val zRange = if (twoDimensional) 0..0 else -1..1
        for (dx in -1..1) {
            for (dy in -1..1) {
                for (dz in zRange) {
                    val cell = CellKey(centre.x + dx, centre.y + dy, centre.z + dz)
                    val ids = grid[cell] ?: continue
                    for (id in ids) {
                        val other = particleList[id]
                        val delta = other.position - particle.position
                        if (delta.lengthSquared() < h2) out.add(id)
                    }
                }
            }
        }
        return out.sorted()
    }

    /**
     * One SPH step: density/pressure, forces (pressure, viscosity, gravity,
     * optional surface tension), semi-implicit Euler integration, container
     * and sphere-obstacle boundary handling.
     */
    public fun step(
        dt: Float,
        sphereObstacles: List<Sphere> = emptyList(),
    ) {
        require(dt.isFinite() && dt > 0f) { "dt must be positive and finite, got $dt" }
        stepCount++
        if (particleList.isEmpty()) return
        val grid = buildGrid()
        val neighbourLists = particleList.map { neighboursInGrid(it, grid) }
        computeDensityPressure(neighbourLists)
        computeForces(neighbourLists)
        integrate(dt, sphereObstacles)
    }

    private fun computeDensityPressure(neighbourLists: List<List<Int>>) {
        val h = smoothingRadius
        for (particle in particleList) {
            var density = 0f
            for (id in neighbourLists[particle.id]) {
                val other = particleList[id]
                val delta = particle.position - other.position
                density += particleMass * SphKernels.poly6(delta.lengthSquared(), h)
            }
            particle.density = max(density, 1e-6f)
            // Clamp at zero: negative pressure causes tensile instability
            // (particles clump and explode) in weakly-compressible SPH.
            particle.pressure = gasConstant * max(particle.density - restDensity, 0f)
        }
    }

    private fun computeForces(neighbourLists: List<List<Int>>) {
        val h = smoothingRadius
        for (particle in particleList) {
            var force = gravity * particleMass
            // SPH sums below are force densities (per unit volume); scale by
            // particle volume m/rho to get a true force like gravity's term.
            val volume = particleMass / particle.density
            var colourGradient = Vec3.ZERO
            var colourLaplacian = 0f
            for (id in neighbourLists[particle.id]) {
                if (id == particle.id) continue
                val other = particleList[id]
                val delta = particle.position - other.position
                val distance = delta.length()
                if (distance < 1e-9f) continue
                val direction = delta / distance
                // Pressure force (symmetric form conserves momentum).
                val pressureTerm =
                    volume * particleMass *
                        (particle.pressure + other.pressure) /
                        (2f * other.density)
                force -= direction *
                    (pressureTerm * SphKernels.spikyGradientFactor(distance, h))
                // Viscosity force.
                val viscosityTerm =
                    volume * viscosity * particleMass / other.density *
                        SphKernels.viscosityLaplacian(distance, h)
                force += (other.velocity - particle.velocity) * viscosityTerm
                if (surfaceTension > 0f) {
                    val gradFactor =
                        particleMass / other.density *
                            SphKernels.poly6GradientFactor(distance * distance, h)
                    colourGradient += direction * gradFactor
                    colourLaplacian += particleMass / other.density *
                        SphKernels.poly6Laplacian(distance * distance, h)
                }
            }
            if (surfaceTension > 0f) {
                val gradLength = colourGradient.length()
                if (gradLength > 1e-6f) {
                    force -= colourGradient *
                        (volume * surfaceTension * colourLaplacian / gradLength)
                }
            }
            particle.force = force
        }
    }

    private fun integrate(
        dt: Float,
        sphereObstacles: List<Sphere>,
    ) {
        for (particle in particleList) {
            val acceleration = particle.force / particleMass
            particle.velocity += acceleration * dt
            if (twoDimensional) {
                particle.velocity = Vec3(particle.velocity.x, particle.velocity.y, 0f)
            }
            particle.position += particle.velocity * dt
            if (twoDimensional) {
                particle.position = Vec3(particle.position.x, particle.position.y, 0f)
            }
            applyBoundaries(particle, sphereObstacles)
        }
    }

    private fun applyBoundaries(
        particle: SphParticle,
        sphereObstacles: List<Sphere>,
    ) {
        val box = bounds
        if (box != null) {
            var pos = particle.position
            var vel = particle.velocity
            val lo = box.min
            val hi = box.max
            if (pos.x < lo.x) {
                pos = Vec3(lo.x, pos.y, pos.z)
                vel = Vec3(-vel.x * boundaryRestitution, vel.y, vel.z)
                vel = applyBoundaryFriction(vel, axis = 0)
            } else if (pos.x > hi.x) {
                pos = Vec3(hi.x, pos.y, pos.z)
                vel = Vec3(-vel.x * boundaryRestitution, vel.y, vel.z)
                vel = applyBoundaryFriction(vel, axis = 0)
            }
            if (pos.y < lo.y) {
                pos = Vec3(pos.x, lo.y, pos.z)
                vel = Vec3(vel.x, -vel.y * boundaryRestitution, vel.z)
                vel = applyBoundaryFriction(vel, axis = 1)
            } else if (pos.y > hi.y) {
                pos = Vec3(pos.x, hi.y, pos.z)
                vel = Vec3(vel.x, -vel.y * boundaryRestitution, vel.z)
                vel = applyBoundaryFriction(vel, axis = 1)
            }
            if (!twoDimensional) {
                if (pos.z < lo.z) {
                    pos = Vec3(pos.x, pos.y, lo.z)
                    vel = Vec3(vel.x, vel.y, -vel.z * boundaryRestitution)
                    vel = applyBoundaryFriction(vel, axis = 2)
                } else if (pos.z > hi.z) {
                    pos = Vec3(pos.x, pos.y, hi.z)
                    vel = Vec3(vel.x, vel.y, -vel.z * boundaryRestitution)
                    vel = applyBoundaryFriction(vel, axis = 2)
                }
            }
            particle.position = pos
            particle.velocity = vel
        }
        for (sphere in sphereObstacles) {
            val delta = particle.position - sphere.center
            val distance = delta.length()
            if (distance < sphere.radius) {
                val normal = if (distance > 1e-9f) delta / distance else Vec3.UP
                particle.position = sphere.center + normal * sphere.radius
                val normalSpeed = particle.velocity.dot(normal)
                if (normalSpeed < 0f) {
                    particle.velocity -= normal * ((1f + boundaryRestitution) * normalSpeed)
                }
            }
        }
    }

    private fun applyBoundaryFriction(
        velocity: Vec3,
        axis: Int,
    ): Vec3 {
        val keep = (1f - boundaryFriction).coerceIn(0f, 1f)
        return when (axis) {
            0 -> Vec3(velocity.x, velocity.y * keep, velocity.z * keep)
            1 -> Vec3(velocity.x * keep, velocity.y, velocity.z * keep)
            else -> Vec3(velocity.x * keep, velocity.y * keep, velocity.z)
        }
    }

    public fun stateHash(): Long {
        var hash = -3750763034362895579L
        for (particle in particleList) {
            for (value in listOf(
                particle.position.x,
                particle.position.y,
                particle.position.z,
                particle.velocity.x,
                particle.velocity.y,
                particle.velocity.z,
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
         * CFL-style stable dt estimate: h / (speed of sound + max speed).
         * Speed of sound is approximated by sqrt(gasConstant).
         */
        public fun suggestedTimeStep(
            smoothingRadius: Float,
            gasConstant: Float,
            maxSpeed: Float,
            cfl: Float = 0.4f,
        ): Float {
            require(smoothingRadius > 0f && gasConstant >= 0f && maxSpeed >= 0f) {
                "invalid CFL inputs"
            }
            require(cfl in 0f..1f) { "cfl must be in [0, 1], got $cfl" }
            val soundSpeed = sqrt(gasConstant)
            val denom = soundSpeed + maxSpeed
            if (denom <= 0f) return 1f / 60f
            return cfl * smoothingRadius / denom
        }

        /** Particle mass for a target rest density and lattice spacing (3D). */
        public fun massForSpacing(
            restDensity: Float,
            spacing: Float,
        ): Float {
            require(restDensity > 0f && spacing > 0f) { "restDensity/spacing must be > 0" }
            return restDensity * spacing * spacing * spacing
        }
    }
}

package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt

// Position Based Fluids (Macklin & Müller 2013): incompressible particle
// fluid solved with the same position-projection machinery as XPBD, so it
// composes with ropes/cloth/soft bodies and stays deterministic at fixed dt.
//
// Unlike the SPH solver (pressure forces, stiff, small steps), PBF enforces
// density as a constraint: each iteration computes lambda from the density
// error and moves particles along the density gradient. Artificial pressure
// (s_corr) prevents tensile clumping, XSPH viscosity smooths velocities, and
// vorticity confinement puts back the swirls numerical damping removes.
//
// Neighbour search uses a uniform spatial hash rebuilt every step with
// sorted cell contents, so iteration order -- and therefore every float
// result -- is identical run to run. Containers are AABBs plus optional
// sphere colliders; particles are projected inside after each iteration.

/** Tuning for [PositionBasedFluid]. Defaults suit water at ~0.1 m particles. */
public data class PbfConfig(
    public val restDensity: Float = 1000f,
    /** Kernel radius h in metres; roughly 2-3x particle spacing. */
    public val smoothingRadius: Float = 0.2f,
    public val solverIterations: Int = 3,
    /** XSPH viscosity coefficient c in [0, 1]. */
    public val viscosity: Float = 0.01f,
    /** Vorticity confinement strength epsilon. */
    public val vorticityEpsilon: Float = 0.05f,
    /** Artificial-pressure strength k (s_corr); 0 disables. */
    public val artificialPressureK: Float = 0.001f,
    public val artificialPressurePower: Int = 4,
    /** CFM relaxation epsilon in the lambda denominator. */
    public val lambdaRelaxation: Float = 600f,
    public val gravity: Vec3 = Vec3(0f, -9.81f, 0f),
) {
    init {
        require(restDensity > 0f) { "restDensity must be positive" }
        require(smoothingRadius > 0f) { "smoothingRadius must be positive" }
        require(solverIterations >= 1) { "solverIterations must be >= 1" }
        require(viscosity in 0f..1f) { "viscosity must be in [0,1]" }
        require(artificialPressurePower >= 1) { "artificialPressurePower must be >= 1" }
    }
}

/** One fluid particle. Mass is uniform across the fluid (see solver). */
public class PbfParticle(
    public val id: Int,
    position: Vec3,
    velocity: Vec3 = Vec3.ZERO,
) {
    public var position: Vec3 = position
        internal set

    public var previousPosition: Vec3 = position
        internal set

    public var velocity: Vec3 = velocity
        internal set

    /** Density estimate from the last solve, kg/m^3. */
    public var density: Float = 0f
        internal set

    init {
        require(position.isFinite() && velocity.isFinite()) { "particle state must be finite" }
    }
}

/** Per-step fluid diagnostics. */
public data class PbfStepReport(
    public val particleCount: Int,
    public val meanDensityError: Float,
    public val maxDensityError: Float,
    public val kineticEnergy: Float,
    public val neighbourPairs: Int,
)

public class PositionBasedFluid(
    public val config: PbfConfig = PbfConfig(),
    /** Uniform particle mass in kg. */
    public val particleMass: Float = 1f,
) {
    private val mutableParticles: MutableList<PbfParticle> = mutableListOf()
    private val containers: MutableList<Aabb> = mutableListOf()
    private val sphereColliders: MutableList<Pair<Vec3, Float>> = mutableListOf()

    public val particles: List<PbfParticle>
        get() = mutableParticles

    public var stepCount: Long = 0L
        private set

    init {
        require(particleMass > 0f) { "particleMass must be positive" }
    }

    public fun addParticle(
        position: Vec3,
        velocity: Vec3 = Vec3.ZERO,
    ): Int {
        val particle = PbfParticle(mutableParticles.size, position, velocity)
        mutableParticles.add(particle)
        return particle.id
    }

    /**
     * Fills an axis-aligned block with a regular lattice at [spacing],
     * returning how many particles were added. The standard way to author a
     * tank of water, a waterfall emitter volume or a test fixture.
     */
    public fun fillBlock(
        min: Vec3,
        max: Vec3,
        spacing: Float,
        velocity: Vec3 = Vec3.ZERO,
    ): Int {
        require(spacing > 0f) { "spacing must be positive" }
        require(min.x <= max.x && min.y <= max.y && min.z <= max.z) { "min must be <= max" }
        var added = 0
        var x = min.x
        while (x <= max.x + 1e-6f) {
            var y = min.y
            while (y <= max.y + 1e-6f) {
                var z = min.z
                while (z <= max.z + 1e-6f) {
                    addParticle(Vec3(x, y, z), velocity)
                    added++
                    z += spacing
                }
                y += spacing
            }
            x += spacing
        }
        return added
    }

    /** Adds a container box; particles are kept inside it. */
    public fun addContainer(box: Aabb) {
        containers.add(box)
    }

    /** Adds a solid sphere particles are pushed out of. */
    public fun addSphereCollider(
        center: Vec3,
        radius: Float,
    ) {
        require(center.isFinite() && radius > 0f) { "invalid sphere collider" }
        sphereColliders.add(center to radius)
    }

    public fun clearParticles() {
        mutableParticles.clear()
        stepCount = 0L
    }

    /**
     * Poly6 kernel W(r, h) used for density estimation.
     * W = 315/(64 pi h^9) (h^2 - r^2)^3 for r < h.
     */
    public fun poly6(distanceSquared: Float): Float {
        val h = config.smoothingRadius
        val h2 = h * h
        if (distanceSquared >= h2) return 0f
        val diff = h2 - distanceSquared
        val coefficient = 315f / (64f * PI * h2 * h2 * h2 * h2 * h)
        return coefficient * diff * diff * diff
    }

    /**
     * Spiky kernel gradient magnitude factor: grad W = -45/(pi h^6) (h-r)^2 * rHat.
     * Returns the scalar multiplied by the unit offset direction.
     */
    public fun spikyGradientFactor(distance: Float): Float {
        val h = config.smoothingRadius
        if (distance >= h || distance <= 0f) return 0f
        val diff = h - distance
        return -45f / (PI * h * h * h * h * h * h) * diff * diff
    }

    /**
     * Advances the fluid by [dt]. Pipeline per Macklin & Müller:
     * predict, find neighbours, iterate density constraint, update
     * velocities, vorticity confinement, XSPH viscosity, collide.
     */
    public fun step(dt: Float): PbfStepReport {
        require(dt.isFinite() && dt > 0f) { "dt must be positive" }
        val h = config.smoothingRadius
        for (particle in mutableParticles) {
            particle.velocity += config.gravity * dt
            particle.previousPosition = particle.position
            particle.position += particle.velocity * dt
        }
        val neighbours = buildNeighbourLists()
        var neighbourPairs = 0
        for (list in neighbours) neighbourPairs += list.size
        val lambdas = FloatArray(mutableParticles.size)
        repeat(config.solverIterations) {
            computeLambdas(neighbours, lambdas)
            applyPositionCorrections(neighbours, lambdas)
            collideParticles()
        }
        // Velocity update from positions.
        for (particle in mutableParticles) {
            particle.velocity = (particle.position - particle.previousPosition) / dt
        }
        applyVorticityConfinement(neighbours, dt)
        applyXsphViscosity(neighbours)
        stepCount++
        var errorSum = 0f
        var errorMax = 0f
        for (particle in mutableParticles) {
            val error = abs(particle.density / config.restDensity - 1f)
            errorSum += error
            if (error > errorMax) errorMax = error
        }
        val meanError = if (mutableParticles.isEmpty()) 0f else errorSum / mutableParticles.size
        return PbfStepReport(mutableParticles.size, meanError, errorMax, kineticEnergy(), neighbourPairs)
    }

    /**
     * Uniform-grid neighbour search. Cells are keyed by integer coordinates
     * packed into a Long; particle ids inside a cell stay in insertion order
     * and each neighbour list is sorted, so summation order is deterministic
     * regardless of hash-table layout.
     */
    private fun buildNeighbourLists(): List<List<Int>> {
        val h = config.smoothingRadius
        val cells = HashMap<Long, MutableList<Int>>()
        for (particle in mutableParticles) {
            val key = cellKey(particle.position, h)
            cells.getOrPut(key) { mutableListOf() }.add(particle.id)
        }
        val result = ArrayList<List<Int>>(mutableParticles.size)
        for (particle in mutableParticles) {
            result.add(neighboursOf(particle, cells, h))
        }
        return result
    }

    /** Sorted ids within [h] of [particle], scanning the 27 adjacent cells. */
    private fun neighboursOf(
        particle: PbfParticle,
        cells: Map<Long, List<Int>>,
        h: Float,
    ): List<Int> {
        val neighbours = mutableListOf<Int>()
        val cx = floor(particle.position.x / h).toInt()
        val cy = floor(particle.position.y / h).toInt()
        val cz = floor(particle.position.z / h).toInt()
        for (dz in -1..1) {
            for (dy in -1..1) {
                for (dx in -1..1) {
                    val cell = cells[packCell(cx + dx, cy + dy, cz + dz)] ?: continue
                    for (otherId in cell) {
                        if (otherId == particle.id) continue
                        val offset = particle.position - mutableParticles[otherId].position
                        if (offset.lengthSquared() < h * h) neighbours.add(otherId)
                    }
                }
            }
        }
        neighbours.sort()
        return neighbours
    }

    private fun cellKey(
        position: Vec3,
        cellSize: Float,
    ): Long =
        packCell(
            floor(position.x / cellSize).toInt(),
            floor(position.y / cellSize).toInt(),
            floor(position.z / cellSize).toInt(),
        )

    private fun packCell(
        x: Int,
        y: Int,
        z: Int,
    ): Long {
        // 21 bits per axis with bias; covers +/- 1M cells, far beyond scenes.
        val bias = 1 shl 20
        val px = (x + bias).toLong() and 0x1FFFFFL
        val py = (y + bias).toLong() and 0x1FFFFFL
        val pz = (z + bias).toLong() and 0x1FFFFFL
        return (px shl 42) or (py shl 21) or pz
    }

    private fun computeLambdas(
        neighbours: List<List<Int>>,
        lambdas: FloatArray,
    ) {
        val restDensity = config.restDensity
        for (particle in mutableParticles) {
            var density = particleMass * poly6(0f)
            var gradientSum = Vec3.ZERO
            var gradientSquares = 0f
            for (otherId in neighbours[particle.id]) {
                val other = mutableParticles[otherId]
                val offset = particle.position - other.position
                val distanceSquared = offset.lengthSquared()
                density += particleMass * poly6(distanceSquared)
                val distance = sqrt(distanceSquared)
                if (distance > 1e-9f) {
                    val gradient =
                        offset * (spikyGradientFactor(distance) / distance * particleMass / restDensity)
                    gradientSum += gradient
                    gradientSquares += gradient.lengthSquared()
                }
            }
            particle.density = density
            val constraint = density / restDensity - 1f
            val denominator = gradientSquares + gradientSum.lengthSquared() + config.lambdaRelaxation
            lambdas[particle.id] = if (denominator > 0f) -constraint / denominator else 0f
        }
    }

    private fun applyPositionCorrections(
        neighbours: List<List<Int>>,
        lambdas: FloatArray,
    ) {
        val restDensity = config.restDensity
        val corrections = Array(mutableParticles.size) { Vec3.ZERO }
        // s_corr reference: kernel at 0.1h, precomputed once per iteration.
        val referenceKernel = poly6(0.01f * config.smoothingRadius * config.smoothingRadius)
        for (particle in mutableParticles) {
            var correction = Vec3.ZERO
            for (otherId in neighbours[particle.id]) {
                val other = mutableParticles[otherId]
                val offset = particle.position - other.position
                val distance = offset.length()
                if (distance <= 1e-9f) continue
                var lambdaSum = lambdas[particle.id] + lambdas[otherId]
                if (config.artificialPressureK > 0f && referenceKernel > 0f) {
                    val ratio = poly6(distance * distance) / referenceKernel
                    var power = 1f
                    repeat(config.artificialPressurePower) { power *= ratio }
                    lambdaSum += -config.artificialPressureK * power
                }
                val gradient = offset * (spikyGradientFactor(distance) / distance)
                correction += gradient * lambdaSum
            }
            corrections[particle.id] = correction * (particleMass / restDensity)
        }
        for (particle in mutableParticles) {
            particle.position += corrections[particle.id]
        }
    }

    private fun collideParticles() {
        for (particle in mutableParticles) {
            for (box in containers) {
                particle.position =
                    Vec3(
                        particle.position.x.coerceIn(box.min.x, box.max.x),
                        particle.position.y.coerceIn(box.min.y, box.max.y),
                        particle.position.z.coerceIn(box.min.z, box.max.z),
                    )
            }
            for ((center, radius) in sphereColliders) {
                val offset = particle.position - center
                val distance = offset.length()
                if (distance < radius) {
                    val normal = if (distance > 1e-9f) offset / distance else Vec3.UP
                    particle.position = center + normal * radius
                }
            }
        }
    }

    /** Vorticity confinement: f = epsilon * (N x omega), N = grad|omega|/|grad|omega||. */
    private fun applyVorticityConfinement(
        neighbours: List<List<Int>>,
        dt: Float,
    ) {
        if (config.vorticityEpsilon <= 0f) return
        val vorticities = Array(mutableParticles.size) { Vec3.ZERO }
        for (particle in mutableParticles) {
            var omega = Vec3.ZERO
            for (otherId in neighbours[particle.id]) {
                val other = mutableParticles[otherId]
                val offset = particle.position - other.position
                val distance = offset.length()
                if (distance <= 1e-9f) continue
                val gradient = offset * (spikyGradientFactor(distance) / distance)
                omega += (other.velocity - particle.velocity).cross(gradient)
            }
            // Scale by m/rho0 like the density gradient, so omega is a
            // velocity-scale quantity and epsilon stays in a sane range.
            vorticities[particle.id] = omega * (particleMass / config.restDensity)
        }
        for (particle in mutableParticles) {
            var eta = Vec3.ZERO
            for (otherId in neighbours[particle.id]) {
                val other = mutableParticles[otherId]
                val offset = particle.position - other.position
                val distance = offset.length()
                if (distance <= 1e-9f) continue
                val gradient = offset * (spikyGradientFactor(distance) / distance)
                eta += gradient * vorticities[otherId].length()
            }
            val etaLength = eta.length()
            if (etaLength <= 1e-9f) continue
            val normal = eta / etaLength
            val force = normal.cross(vorticities[particle.id]) * config.vorticityEpsilon
            particle.velocity += force * dt
        }
    }

    /** XSPH: v_i += c * sum_j (m/rho) (v_j - v_i) W_ij. */
    private fun applyXsphViscosity(neighbours: List<List<Int>>) {
        if (config.viscosity <= 0f) return
        val deltas = Array(mutableParticles.size) { Vec3.ZERO }
        for (particle in mutableParticles) {
            var delta = Vec3.ZERO
            for (otherId in neighbours[particle.id]) {
                val other = mutableParticles[otherId]
                val offset = particle.position - other.position
                val weight = poly6(offset.lengthSquared())
                val density = max(other.density, 1f)
                delta += (other.velocity - particle.velocity) * (particleMass / density * weight)
            }
            deltas[particle.id] = delta * config.viscosity
        }
        for (particle in mutableParticles) {
            particle.velocity += deltas[particle.id]
        }
    }

    public fun kineticEnergy(): Float {
        var total = 0f
        for (particle in mutableParticles) {
            total += 0.5f * particleMass * particle.velocity.lengthSquared()
        }
        return total
    }

    /** Mass-weighted centroid; ZERO for an empty fluid. */
    public fun centroid(): Vec3 {
        if (mutableParticles.isEmpty()) return Vec3.ZERO
        var sum = Vec3.ZERO
        for (particle in mutableParticles) sum += particle.position
        return sum / mutableParticles.size.toFloat()
    }

    /** Highest particle Y (fill level of a tank), or -inf when empty. */
    public fun surfaceHeight(): Float {
        var highest = Float.NEGATIVE_INFINITY
        for (particle in mutableParticles) highest = max(highest, particle.position.y)
        return highest
    }

    /** Removes particles below [y] (drain) and reindexes; returns count removed. */
    public fun removeBelow(y: Float): Int {
        val before = mutableParticles.size
        val kept = mutableParticles.filter { it.position.y >= y }
        mutableParticles.clear()
        for ((index, particle) in kept.withIndex()) {
            mutableParticles.add(PbfParticle(index, particle.position, particle.velocity))
        }
        return before - mutableParticles.size
    }

    /** FNV-1a hash over step count and particle state, for determinism tests. */
    public fun stateHash(): Long {
        var hash = FNV_OFFSET
        hash = mix(hash, stepCount)
        for (particle in mutableParticles) {
            hash =
                mix(
                    hash,
                    particle.position.x
                        .toRawBits()
                        .toLong() and 0xFFFFFFFFL,
                )
            hash =
                mix(
                    hash,
                    particle.position.y
                        .toRawBits()
                        .toLong() and 0xFFFFFFFFL,
                )
            hash =
                mix(
                    hash,
                    particle.position.z
                        .toRawBits()
                        .toLong() and 0xFFFFFFFFL,
                )
            hash =
                mix(
                    hash,
                    particle.velocity.x
                        .toRawBits()
                        .toLong() and 0xFFFFFFFFL,
                )
            hash =
                mix(
                    hash,
                    particle.velocity.y
                        .toRawBits()
                        .toLong() and 0xFFFFFFFFL,
                )
            hash =
                mix(
                    hash,
                    particle.velocity.z
                        .toRawBits()
                        .toLong() and 0xFFFFFFFFL,
                )
        }
        return hash
    }

    public companion object {
        private const val PI: Float = 3.141592653589793f
        private const val FNV_OFFSET: Long = -3750763034362895579L
        private const val FNV_PRIME: Long = 1099511628211L

        private fun mix(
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

        /**
         * Particle mass that makes a lattice at [spacing] sit at rest density
         * under the poly6 kernel: m = rho0 / sum_j W(r_ij) over the lattice.
         * Authoring helper so tanks start near equilibrium instead of popping.
         */
        public fun massForSpacing(
            spacing: Float,
            config: PbfConfig = PbfConfig(),
        ): Float {
            require(spacing > 0f) { "spacing must be positive" }
            val probe = PositionBasedFluid(config, 1f)
            var kernelSum = probe.poly6(0f)
            val range = 2
            for (dz in -range..range) {
                for (dy in -range..range) {
                    for (dx in -range..range) {
                        if (dx == 0 && dy == 0 && dz == 0) continue
                        val offset = Vec3(dx * spacing, dy * spacing, dz * spacing)
                        kernelSum += probe.poly6(offset.lengthSquared())
                    }
                }
            }
            require(kernelSum > 0f) { "spacing too large for kernel radius" }
            return config.restDensity / kernelSum
        }
    }
}

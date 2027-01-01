package dev.ma3d.physics

import dev.ma3d.ecs.Component
import dev.ma3d.ecs.Entity
import dev.ma3d.ecs.World
import dev.ma3d.math.Vec3
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Wave 7 integration layer: XPBD soft bodies and the PBF fluid stop being
// isolated solvers and become first-class citizens of the ECS world and of
// the presenter (render) model.
//
// Three pieces live here:
//
//  1. ECS components + sync. An entity can own one XPBD particle, one PBF
//     particle, a kinematic anchor that drags an XPBD pin, or a whole soft
//     body / fluid emitter described by index ranges. After every fixed
//     step the bridge writes positions/velocities back into components, so
//     gameplay, audio and rendering read ECS data only -- never solver
//     internals. Iteration is ascending entity index (the ECS guarantee),
//     so the sync order is deterministic and replay-safe.
//
//  2. Two-way XPBD <-> PBF coupling. A spatial hash over the fluid is
//     rebuilt each step; XPBD particles sample fluid density/velocity from
//     it and receive buoyancy plus quadratic drag, while fast XPBD
//     particles displace nearby fluid particles (splash). Momentum is
//     exchanged with explicit mass weighting and clamped impulses, so a
//     heavy cloth cannot explode a light fluid or vice versa.
//
//  3. Presenter model. Rendering runs at display rate, physics at fixed
//     dt. [ParticlePresenterFrame] carries previous/current particle
//     positions and interpolates with the frame alpha; it also exposes
//     bounds, centroid and a velocity-field sample for trails, foam and
//     audio emitters. Frames are immutable snapshots: the presenter can
//     hold one while the next fixed step is already running.
//
// Everything is deterministic: no hash-map iteration order leaks into the
// simulation (cells are visited in a fixed 3x3x3 order and particle lists
// are processed in index order), and [CoupledSoftFluidSystem.stateHash]
// covers both solvers plus the coupling accumulators for replay checks.

/** Which solver a presenter/ECS particle belongs to. */
public enum class ParticleSolverKind {
    XPBD,
    PBF,
}

/** Links an entity to one particle of the coupled system's XPBD world. */
public data class XpbdParticleComponent(
    public val particleIndex: Int,
) : Component {
    init {
        require(particleIndex >= 0) { "particleIndex must be >= 0" }
    }
}

/** Links an entity to one particle of the coupled system's PBF fluid. */
public data class PbfParticleComponent(
    public val particleIndex: Int,
) : Component {
    init {
        require(particleIndex >= 0) { "particleIndex must be >= 0" }
    }
}

/**
 * Simulated state of an entity's particle, written by the bridge after each
 * fixed step. [previousPosition] is the position one step ago; the
 * presenter interpolates between the two with the frame alpha.
 */
public data class ParticleStateComponent(
    public val kind: ParticleSolverKind,
    public val position: Vec3,
    public val previousPosition: Vec3,
    public val velocity: Vec3,
    public val density: Float,
    public val submergedFraction: Float,
) : Component {
    /** Render position for frame interpolation factor [alpha] in [0, 1]. */
    public fun interpolated(alpha: Float): Vec3 = previousPosition.lerp(position, alpha.coerceIn(0f, 1f))
}

/**
 * Kinematic anchor: gameplay writes [target] (a hand, a crane hook, a
 * moving platform) and the bridge drags the linked XPBD pin particle
 * toward it at at most [maxSpeed] metres per second, so a teleporting
 * anchor cannot inject unbounded energy into a cloth or rope.
 */
public data class KinematicAnchorComponent(
    public val particleIndex: Int,
    public val target: Vec3,
    public val maxSpeed: Float = 8f,
) : Component {
    init {
        require(particleIndex >= 0) { "particleIndex must be >= 0" }
        require(target.isFinite()) { "anchor target must be finite" }
        require(maxSpeed.isFinite() && maxSpeed > 0f) { "maxSpeed must be > 0" }
    }
}

/**
 * Whole-soft-body link: the entity represents XPBD particles
 * [firstParticle] until [firstParticle] + [particleCount]. The bridge
 * writes a [SoftBodyPresenterComponent] with centroid/bounds each step.
 */
public data class SoftBodyComponent(
    public val firstParticle: Int,
    public val particleCount: Int,
    public val materialName: String = "cloth",
) : Component {
    init {
        require(firstParticle >= 0 && particleCount > 0) { "soft body range invalid" }
        require(materialName.isNotBlank()) { "materialName must not be blank" }
    }
}

/** Presenter-facing summary of a soft body, refreshed every fixed step. */
public data class SoftBodyPresenterComponent(
    public val centroid: Vec3,
    public val previousCentroid: Vec3,
    public val boundsMin: Vec3,
    public val boundsMax: Vec3,
    public val meanSpeed: Float,
    public val maxStretchRatio: Float,
) : Component {
    public fun interpolatedCentroid(alpha: Float): Vec3 = previousCentroid.lerp(centroid, alpha.coerceIn(0f, 1f))

    public fun boundsSize(): Vec3 = boundsMax - boundsMin
}

/** Fluid emitter description; the bridge spawns PBF particles from it. */
public data class FluidEmitterComponent(
    public val origin: Vec3,
    public val direction: Vec3,
    public val speed: Float,
    public val particlesPerSecond: Float,
    public val spreadRadius: Float = 0.05f,
    public val enabled: Boolean = true,
) : Component {
    init {
        require(origin.isFinite() && direction.isFinite()) { "emitter vectors must be finite" }
        require(speed.isFinite() && speed >= 0f) { "speed must be >= 0" }
        require(particlesPerSecond.isFinite() && particlesPerSecond >= 0f) {
            "particlesPerSecond must be >= 0"
        }
        require(spreadRadius.isFinite() && spreadRadius >= 0f) { "spreadRadius must be >= 0" }
    }
}

/** Coupling tuning for [CoupledSoftFluidSystem]. All values SI. */
public data class SoftFluidCouplingConfig(
    /** Fluid density the buoyancy model assumes, kg/m^3. */
    public val fluidDensity: Float = 1000f,
    /** Buoyancy gain: 1 = Archimedes for a particle of [particleVolume]. */
    public val buoyancyScale: Float = 1f,
    /** Volume displaced by one XPBD particle, m^3. */
    public val particleVolume: Float = 0.0001f,
    /** Quadratic drag coefficient inside the fluid. */
    public val dragCoefficient: Float = 2.5f,
    /** How strongly XPBD motion pushes fluid particles aside, 0..1. */
    public val splashStrength: Float = 0.35f,
    /** Neighbourhood radius for density sampling; 0 = use PBF kernel radius. */
    public val sampleRadius: Float = 0f,
    /** Hard clamp on coupling force magnitude per particle, newtons. */
    public val maxCouplingForce: Float = 4000f,
    /** XPBD substeps per fixed step. */
    public val xpbdSubsteps: Int = 12,
) {
    init {
        require(fluidDensity.isFinite() && fluidDensity > 0f) { "fluidDensity must be > 0" }
        require(buoyancyScale.isFinite() && buoyancyScale >= 0f) { "buoyancyScale must be >= 0" }
        require(particleVolume.isFinite() && particleVolume > 0f) { "particleVolume must be > 0" }
        require(dragCoefficient.isFinite() && dragCoefficient >= 0f) { "dragCoefficient must be >= 0" }
        require(splashStrength.isFinite() && splashStrength in 0f..1f) { "splashStrength in [0,1]" }
        require(sampleRadius.isFinite() && sampleRadius >= 0f) { "sampleRadius must be >= 0" }
        require(maxCouplingForce.isFinite() && maxCouplingForce > 0f) { "maxCouplingForce must be > 0" }
        require(xpbdSubsteps >= 1) { "xpbdSubsteps must be >= 1" }
    }
}

/** Diagnostics for one coupled step. */
public data class CoupledStepReport(
    public val stepCount: Long,
    public val xpbd: XpbdStepReport,
    public val pbf: PbfStepReport,
    public val submergedParticles: Int,
    public val meanSubmergedFraction: Float,
    public val splashImpulses: Int,
    public val totalBuoyancyForce: Float,
    public val emittedParticles: Int,
    public val syncedEntities: Int,
)

/**
 * Immutable presenter snapshot of every particle in both solvers.
 * Positions are stored previous/current pairs so the renderer interpolates
 * without touching solver state; [kind] tags each entry for material
 * selection (cloth vertex vs fluid sprite vs foam).
 */
public class ParticlePresenterFrame(
    public val stepCount: Long,
    public val kinds: List<ParticleSolverKind>,
    public val previousPositions: List<Vec3>,
    public val positions: List<Vec3>,
    public val velocities: List<Vec3>,
    public val densities: List<Float>,
) {
    init {
        require(
            kinds.size == positions.size &&
                previousPositions.size == positions.size &&
                velocities.size == positions.size &&
                densities.size == positions.size,
        ) { "presenter frame arrays must have equal length" }
    }

    public val particleCount: Int
        get() = positions.size

    /** Interpolated position of particle [index] at frame [alpha]. */
    public fun positionAt(
        index: Int,
        alpha: Float,
    ): Vec3 {
        require(index in positions.indices) { "particle index out of range: $index" }
        return previousPositions[index].lerp(positions[index], alpha.coerceIn(0f, 1f))
    }

    /** All interpolated positions, in solver order (XPBD first, then PBF). */
    public fun interpolatedPositions(alpha: Float): List<Vec3> = positions.indices.map { positionAt(it, alpha) }

    public fun countOf(kind: ParticleSolverKind): Int = kinds.count { it == kind }

    /** Axis-aligned bounds over current positions; ZERO box when empty. */
    public fun bounds(): Pair<Vec3, Vec3> {
        if (positions.isEmpty()) return Vec3.ZERO to Vec3.ZERO
        var minPoint = positions[0]
        var maxPoint = positions[0]
        for (position in positions) {
            minPoint = minPoint.componentMin(position)
            maxPoint = maxPoint.componentMax(position)
        }
        return minPoint to maxPoint
    }

    public fun centroid(): Vec3 {
        if (positions.isEmpty()) return Vec3.ZERO
        var sum = Vec3.ZERO
        for (position in positions) sum += position
        return sum / positions.size.toFloat()
    }

    /** Mean speed; drives foam/trail intensity in the presenter. */
    public fun meanSpeed(): Float {
        if (velocities.isEmpty()) return 0f
        var sum = 0f
        for (velocity in velocities) sum += velocity.length()
        return sum / velocities.size
    }

    /**
     * Inverse-distance weighted velocity sample around [point]; ZERO when
     * nothing is within [radius]. Used for audio emitters and foam drift.
     */
    public fun sampleVelocity(
        point: Vec3,
        radius: Float,
    ): Vec3 {
        require(radius > 0f) { "radius must be > 0" }
        var weighted = Vec3.ZERO
        var weightSum = 0f
        for (index in positions.indices) {
            val distance = positions[index].distanceTo(point)
            if (distance > radius) continue
            val weight = 1f - distance / radius
            weighted += velocities[index] * weight
            weightSum += weight
        }
        return if (weightSum > 0f) weighted / weightSum else Vec3.ZERO
    }

    /** FNV-1a hash of the frame; presenter determinism checks in tests. */
    public fun stateHash(): Long {
        var hash = FNV_OFFSET
        hash = mixLong(hash, stepCount)
        for (index in positions.indices) {
            hash = mixLong(hash, kinds[index].ordinal.toLong())
            hash = mixVec(hash, positions[index])
            hash = mixVec(hash, velocities[index])
        }
        return hash
    }

    private companion object {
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

        private fun mixVec(
            hash: Long,
            value: Vec3,
        ): Long {
            var h = mixLong(hash, value.x.toRawBits().toLong() and 0xFFFFFFFFL)
            h = mixLong(h, value.y.toRawBits().toLong() and 0xFFFFFFFFL)
            h = mixLong(h, value.z.toRawBits().toLong() and 0xFFFFFFFFL)
            return h
        }
    }
}

/** Snapshot of the whole coupled system for rollback/replay. */
public class CoupledSoftFluidSnapshot(
    public val stepCount: Long,
    public val xpbd: XpbdSnapshot,
    public val pbfPositions: List<Vec3>,
    public val pbfVelocities: List<Vec3>,
    public val emitterAccumulators: Map<Entity, Float>,
    public val submergedFractions: List<Float> = emptyList(),
    public val sampledDensities: List<Float> = emptyList(),
) {
    init {
        require(pbfPositions.size == pbfVelocities.size) { "pbf snapshot arrays differ" }
    }
}

/**
 * Owns one [XpbdWorld] and one [PositionBasedFluid], steps them together
 * with two-way coupling, mirrors the result into an ECS [World] and hands
 * immutable frames to the presenter.
 *
 * Step order (fixed, deterministic):
 *  1. kinematic anchors drag their pins (speed clamped),
 *  2. emitters spawn fluid particles (fractional accumulator per entity),
 *  3. fluid spatial hash is rebuilt; buoyancy/drag forces are queued on
 *     submerged XPBD particles,
 *  4. XPBD steps, then PBF steps,
 *  5. splash: fast XPBD particles push nearby fluid particles,
 *  6. ECS components and the presenter frame are refreshed.
 */
public class CoupledSoftFluidSystem(
    public val xpbd: XpbdWorld = XpbdWorld(),
    public val pbf: PositionBasedFluid = PositionBasedFluid(),
    public val config: SoftFluidCouplingConfig = SoftFluidCouplingConfig(),
) {
    public var stepCount: Long = 0L
        private set

    private val emitterAccumulators: MutableMap<Entity, Float> = mutableMapOf()
    private val previousSoftCentroids: MutableMap<Entity, Vec3> = mutableMapOf()
    private var previousXpbdPositions: List<Vec3> = emptyList()
    private var previousPbfPositions: List<Vec3> = emptyList()
    private var lastSubmerged: FloatArray = FloatArray(0)
    private var lastDensities: FloatArray = FloatArray(0)

    /** Submerged fraction per XPBD particle from the latest step, 0..1. */
    public fun submergedFraction(particleIndex: Int): Float =
        if (particleIndex in lastSubmerged.indices) lastSubmerged[particleIndex] else 0f

    /** Sampled fluid density around an XPBD particle from the latest step. */
    public fun sampledDensity(particleIndex: Int): Float = if (particleIndex in lastDensities.indices) lastDensities[particleIndex] else 0f

    private fun sampleRadius(): Float = if (config.sampleRadius > 0f) config.sampleRadius else pbf.config.smoothingRadius

    /**
     * Density/velocity sample of the fluid at [point] from the spatial
     * hash: returns (density kg/m^3, mean velocity, neighbour count).
     * Density uses the same poly6 kernel as the PBF solver so buoyancy
     * agrees with the fluid's own notion of compression.
     */
    public fun sampleFluid(point: Vec3): Triple<Float, Vec3, Int> {
        val hash = buildFluidHash()
        return sampleFluid(hash, point)
    }

    private fun buildFluidHash(): Map<Long, MutableList<Int>> {
        val cellSize = sampleRadius()
        val hash = HashMap<Long, MutableList<Int>>()
        for (particle in pbf.particles) {
            val key = cellKey(particle.position, cellSize)
            hash.getOrPut(key) { mutableListOf() }.add(particle.id)
        }
        return hash
    }

    private fun sampleFluid(
        hash: Map<Long, MutableList<Int>>,
        point: Vec3,
    ): Triple<Float, Vec3, Int> {
        val radius = sampleRadius()
        val radiusSq = radius * radius
        val cellSize = radius
        val cx = floorDiv(point.x, cellSize)
        val cy = floorDiv(point.y, cellSize)
        val cz = floorDiv(point.z, cellSize)
        var density = 0f
        var velocitySum = Vec3.ZERO
        var neighbours = 0
        // Fixed 3x3x3 visit order: hash layout never leaks into results.
        for (dz in -1..1) {
            for (dy in -1..1) {
                for (dx in -1..1) {
                    val bucket = hash[packCell(cx + dx, cy + dy, cz + dz)] ?: continue
                    for (id in bucket) {
                        val particle = pbf.particles[id]
                        val distanceSq = (particle.position - point).lengthSquared()
                        if (distanceSq > radiusSq) continue
                        density += pbf.particleMass * pbf.poly6(distanceSq)
                        velocitySum += particle.velocity
                        neighbours++
                    }
                }
            }
        }
        val meanVelocity = if (neighbours > 0) velocitySum / neighbours.toFloat() else Vec3.ZERO
        return Triple(density, meanVelocity, neighbours)
    }

    /** Advances both solvers by fixed [dt] and syncs [ecs] when given. */
    public fun step(
        dt: Float,
        ecs: World? = null,
    ): CoupledStepReport {
        require(dt.isFinite() && dt > 0f) { "dt must be positive" }
        previousXpbdPositions = xpbd.particles.map { it.position }
        previousPbfPositions = pbf.particles.map { it.position }
        var emitted = 0
        if (ecs != null) {
            moveAnchors(ecs, dt)
            emitted = runEmitters(ecs, dt)
        }
        val hash = buildFluidHash()
        val coupling = applyBuoyancyAndDrag(hash, dt)
        val xpbdReport = xpbd.step(dt, config.xpbdSubsteps)
        val pbfReport = pbf.step(dt)
        val splash = applySplash()
        stepCount++
        var synced = 0
        if (ecs != null) {
            synced = syncToEcs(ecs)
        }
        return CoupledStepReport(
            stepCount = stepCount,
            xpbd = xpbdReport,
            pbf = pbfReport,
            submergedParticles = coupling.first,
            meanSubmergedFraction = coupling.second,
            splashImpulses = splash,
            totalBuoyancyForce = coupling.third,
            emittedParticles = emitted,
            syncedEntities = synced,
        )
    }

    private fun moveAnchors(
        ecs: World,
        dt: Float,
    ) {
        ecs.forEach<KinematicAnchorComponent> { _, anchor ->
            val particle = xpbd.particles.getOrNull(anchor.particleIndex) ?: return@forEach
            val delta = anchor.target - particle.position
            val distance = delta.length()
            val maxMove = anchor.maxSpeed * dt
            val next =
                if (distance <= maxMove || distance < 1e-9f) {
                    anchor.target
                } else {
                    particle.position + delta * (maxMove / distance)
                }
            val anchorVelocity = (next - particle.position) / dt
            particle.teleport(next, keepVelocity = true)
            particle.velocity = anchorVelocity
        }
    }

    private fun runEmitters(
        ecs: World,
        dt: Float,
    ): Int {
        var emitted = 0
        val alive = HashSet<Entity>()
        ecs.forEach<FluidEmitterComponent> { entity, emitter ->
            alive.add(entity)
            if (!emitter.enabled) return@forEach
            val accumulated = (emitterAccumulators[entity] ?: 0f) + emitter.particlesPerSecond * dt
            val count = accumulated.toInt()
            emitterAccumulators[entity] = accumulated - count
            if (count <= 0) return@forEach
            val direction =
                if (emitter.direction.lengthSquared() > 0f) {
                    emitter.direction.normalized()
                } else {
                    Vec3(0f, -1f, 0f)
                }
            // Deterministic golden-angle disc offsets: no RNG state to sync.
            for (i in 0 until count) {
                val angle = (stepCount * 131L + i) * GOLDEN_ANGLE
                val ring = emitter.spreadRadius * sqrt(((i % 7) + 1) / 7f)
                val offset =
                    Vec3(
                        ring * kotlin.math.cos(angle.toFloat()),
                        0f,
                        ring * kotlin.math.sin(angle.toFloat()),
                    )
                pbf.addParticle(
                    emitter.origin + offset,
                    direction * emitter.speed,
                )
                emitted++
            }
        }
        emitterAccumulators.keys.retainAll(alive)
        return emitted
    }

    /** Returns (submerged count, mean fraction, total buoyancy newtons). */
    private fun applyBuoyancyAndDrag(
        hash: Map<Long, MutableList<Int>>,
        dt: Float,
    ): Triple<Int, Float, Float> {
        val count = xpbd.particles.size
        lastSubmerged = FloatArray(count)
        lastDensities = FloatArray(count)
        if (pbf.particles.isEmpty() || count == 0) return Triple(0, 0f, 0f)
        var submerged = 0
        var fractionSum = 0f
        var buoyancySum = 0f
        val gravity = xpbd.gravity
        for (particle in xpbd.particles) {
            if (particle.isPinned) continue
            val (density, fluidVelocity, neighbours) = sampleFluid(hash, particle.position)
            lastDensities[particle.id] = density
            if (neighbours == 0) continue
            val fraction = (density / config.fluidDensity).coerceIn(0f, 1f)
            lastSubmerged[particle.id] = fraction
            if (fraction <= 0f) continue
            submerged++
            fractionSum += fraction
            // Archimedes: F = -rho * V * g * fraction, opposing gravity.
            var force = gravity * (-config.fluidDensity * config.particleVolume * fraction * config.buoyancyScale)
            buoyancySum += force.length()
            // Quadratic drag toward the local fluid velocity.
            val relative = fluidVelocity - particle.velocity
            val relativeSpeed = relative.length()
            if (relativeSpeed > 1e-6f) {
                val area = 3.14159265f * particle.radius * particle.radius
                val dragMagnitude =
                    0.5f * config.fluidDensity * config.dragCoefficient * area *
                        relativeSpeed * relativeSpeed * fraction
                force += relative * (dragMagnitude / relativeSpeed)
            }
            val magnitude = force.length()
            if (magnitude > config.maxCouplingForce) {
                force *= config.maxCouplingForce / magnitude
            }
            xpbd.applyForce(particle.id, force)
            // Momentum bookkeeping: the fluid feels the reaction, spread
            // over the sampled neighbourhood, clamped per particle.
            val reaction = force * -dt
            pushFluidNeighbours(hash, particle.position, reaction)
        }
        val mean = if (submerged > 0) fractionSum / submerged else 0f
        return Triple(submerged, mean, buoyancySum)
    }

    private fun pushFluidNeighbours(
        hash: Map<Long, MutableList<Int>>,
        point: Vec3,
        impulse: Vec3,
    ) {
        val radius = sampleRadius()
        val cellSize = radius
        val cx = floorDiv(point.x, cellSize)
        val cy = floorDiv(point.y, cellSize)
        val cz = floorDiv(point.z, cellSize)
        val maxDeltaV = 2f
        var neighbourCount = 0
        for (dz in -1..1) {
            for (dy in -1..1) {
                for (dx in -1..1) {
                    val bucket = hash[packCell(cx + dx, cy + dy, cz + dz)] ?: continue
                    for (id in bucket) {
                        if (pbf.particles[id].position.distanceTo(point) <= radius) {
                            neighbourCount++
                        }
                    }
                }
            }
        }
        if (neighbourCount == 0) return
        val sharedImpulse = impulse / neighbourCount.toFloat()
        for (dz in -1..1) {
            for (dy in -1..1) {
                for (dx in -1..1) {
                    val bucket = hash[packCell(cx + dx, cy + dy, cz + dz)] ?: continue
                    for (id in bucket) {
                        val particle = pbf.particles[id]
                        if (particle.position.distanceTo(point) > radius) continue
                        var deltaV = sharedImpulse / pbf.particleMass
                        val length = deltaV.length()
                        if (length > maxDeltaV) deltaV *= maxDeltaV / length
                        particle.velocity += deltaV
                    }
                }
            }
        }
    }

    /**
     * Splash: XPBD particles moving faster than [SPLASH_MIN_SPEED] shove
     * fluid particles out of their path. Returns impulses applied.
     */
    private fun applySplash(): Int {
        if (config.splashStrength <= 0f || pbf.particles.isEmpty()) return 0
        val hash = buildFluidHash()
        val radius = sampleRadius()
        var impulses = 0
        for (particle in xpbd.particles) {
            if (particle.isPinned) continue
            val speed = particle.velocity.length()
            if (speed < SPLASH_MIN_SPEED) continue
            val cellSize = radius
            val cx = floorDiv(particle.position.x, cellSize)
            val cy = floorDiv(particle.position.y, cellSize)
            val cz = floorDiv(particle.position.z, cellSize)
            // 27 neighbour cells in dz/dy/dx order, flattened to one loop.
            for (cell in 0 until 27) {
                val dx = cell % 3 - 1
                val dy = cell / 3 % 3 - 1
                val dz = cell / 9 - 1
                val bucket = hash[packCell(cx + dx, cy + dy, cz + dz)] ?: continue
                for (id in bucket) {
                    if (splashFluidParticle(particle, speed, id, radius)) impulses++
                }
            }
        }
        return impulses
    }

    /** Applies one splash impulse; true when the fluid particle was in range. */
    private fun splashFluidParticle(
        particle: XpbdParticle,
        speed: Float,
        fluidId: Int,
        radius: Float,
    ): Boolean {
        val fluid = pbf.particles[fluidId]
        val offset = fluid.position - particle.position
        val distance = offset.length()
        if (distance > radius || distance < 1e-9f) return false
        val falloff = 1f - distance / radius
        val push =
            (
                particle.velocity * config.splashStrength +
                    offset * (speed * 0.25f / distance)
            ) * falloff
        fluid.velocity += push
        return true
    }

    /** Writes particle/soft-body components for every linked entity. */
    public fun syncToEcs(ecs: World): Int {
        var synced = 0
        ecs.forEach<XpbdParticleComponent> { entity, link ->
            val particle = xpbd.particles.getOrNull(link.particleIndex) ?: return@forEach
            ecs.set(
                entity,
                ParticleStateComponent(
                    kind = ParticleSolverKind.XPBD,
                    position = particle.position,
                    previousPosition = previousXpbdPositions.getOrElse(link.particleIndex) { particle.position },
                    velocity = particle.velocity,
                    density = sampledDensity(link.particleIndex),
                    submergedFraction = submergedFraction(link.particleIndex),
                ),
            )
            synced++
        }
        ecs.forEach<PbfParticleComponent> { entity, link ->
            val particle = pbf.particles.getOrNull(link.particleIndex) ?: return@forEach
            ecs.set(
                entity,
                ParticleStateComponent(
                    kind = ParticleSolverKind.PBF,
                    position = particle.position,
                    previousPosition = previousPbfPositions.getOrElse(link.particleIndex) { particle.position },
                    velocity = particle.velocity,
                    density = particle.density,
                    submergedFraction = 1f,
                ),
            )
            synced++
        }
        ecs.forEach<SoftBodyComponent> { entity, body ->
            val end = min(xpbd.particles.size, body.firstParticle + body.particleCount)
            if (body.firstParticle >= end) return@forEach
            var centroid = Vec3.ZERO
            var speedSum = 0f
            var minPoint = xpbd.particles[body.firstParticle].position
            var maxPoint = minPoint
            for (index in body.firstParticle until end) {
                val particle = xpbd.particles[index]
                centroid += particle.position
                speedSum += particle.velocity.length()
                minPoint = minPoint.componentMin(particle.position)
                maxPoint = maxPoint.componentMax(particle.position)
            }
            val count = end - body.firstParticle
            centroid /= count.toFloat()
            val previous = previousSoftCentroids[entity] ?: centroid
            previousSoftCentroids[entity] = centroid
            ecs.set(
                entity,
                SoftBodyPresenterComponent(
                    centroid = centroid,
                    previousCentroid = previous,
                    boundsMin = minPoint,
                    boundsMax = maxPoint,
                    meanSpeed = speedSum / count,
                    maxStretchRatio = stretchRatio(body),
                ),
            )
            synced++
        }
        return synced
    }

    private fun stretchRatio(body: SoftBodyComponent): Float {
        var worst = 1f
        for (constraint in xpbd.constraints) {
            if (constraint is XpbdDistanceConstraint &&
                constraint.a in body.firstParticle until body.firstParticle + body.particleCount &&
                constraint.restLength > 1e-9f
            ) {
                val current =
                    xpbd.particles[constraint.a]
                        .position
                        .distanceTo(xpbd.particles[constraint.b].position)
                worst = max(worst, current / constraint.restLength)
            }
        }
        return worst
    }

    /** Immutable frame for the presenter (render interpolation + queries). */
    public fun presenterFrame(): ParticlePresenterFrame {
        val kinds = ArrayList<ParticleSolverKind>(xpbd.particles.size + pbf.particles.size)
        val previous = ArrayList<Vec3>()
        val positions = ArrayList<Vec3>()
        val velocities = ArrayList<Vec3>()
        val densities = ArrayList<Float>()
        for (particle in xpbd.particles) {
            kinds.add(ParticleSolverKind.XPBD)
            previous.add(previousXpbdPositions.getOrElse(particle.id) { particle.position })
            positions.add(particle.position)
            velocities.add(particle.velocity)
            densities.add(sampledDensity(particle.id))
        }
        for (particle in pbf.particles) {
            kinds.add(ParticleSolverKind.PBF)
            previous.add(previousPbfPositions.getOrElse(particle.id) { particle.position })
            positions.add(particle.position)
            velocities.add(particle.velocity)
            densities.add(particle.density)
        }
        return ParticlePresenterFrame(stepCount, kinds, previous, positions, velocities, densities)
    }

    public fun snapshot(): CoupledSoftFluidSnapshot =
        CoupledSoftFluidSnapshot(
            stepCount = stepCount,
            xpbd = xpbd.snapshot(),
            pbfPositions = pbf.particles.map { it.position },
            pbfVelocities = pbf.particles.map { it.velocity },
            emitterAccumulators = emitterAccumulators.toMap(),
            submergedFractions = lastSubmerged.toList(),
            sampledDensities = lastDensities.toList(),
        )

    /**
     * Restores a snapshot. PBF particle count must match (rollback within a
     * session); XPBD restore delegates to the solver's own snapshot.
     */
    public fun restore(snapshot: CoupledSoftFluidSnapshot) {
        require(snapshot.pbfPositions.size == pbf.particles.size) {
            "pbf particle count changed since snapshot"
        }
        xpbd.restore(snapshot.xpbd)
        for (index in pbf.particles.indices) {
            pbf.particles[index].position = snapshot.pbfPositions[index]
            pbf.particles[index].previousPosition = snapshot.pbfPositions[index]
            pbf.particles[index].velocity = snapshot.pbfVelocities[index]
        }
        emitterAccumulators.clear()
        emitterAccumulators.putAll(snapshot.emitterAccumulators)
        stepCount = snapshot.stepCount
        lastSubmerged = snapshot.submergedFractions.toFloatArray()
        lastDensities = snapshot.sampledDensities.toFloatArray()
        previousXpbdPositions = xpbd.particles.map { it.position }
        previousPbfPositions = pbf.particles.map { it.position }
    }

    /** Combined hash: both solvers, step count and coupling state. */
    public fun stateHash(): Long {
        var hash = xpbd.stateHash()
        // Own PBF hash: pbf.stateHash() includes its step count, which a
        // snapshot restore cannot rewind (private setter), so it would
        // make restored states hash differently from the original.
        for (particle in pbf.particles) {
            hash = hash * 1099511628211L xor (
                particle.position.x
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
            hash = hash * 1099511628211L xor (
                particle.position.y
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
            hash = hash * 1099511628211L xor (
                particle.position.z
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
            hash = hash * 1099511628211L xor (
                particle.velocity.x
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
            hash = hash * 1099511628211L xor (
                particle.velocity.y
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
            hash = hash * 1099511628211L xor (
                particle.velocity.z
                    .toRawBits()
                    .toLong() and 0xFFFFFFFFL
            )
        }
        hash = hash * 1099511628211L xor stepCount
        for (fraction in lastSubmerged) {
            hash = hash * 1099511628211L xor (fraction.toRawBits().toLong() and 0xFFFFFFFFL)
        }
        return hash
    }

    /** Total kinetic energy of both solvers, joules. */
    public fun kineticEnergy(): Float = xpbd.kineticEnergy() + pbf.kineticEnergy()

    /** True when every particle in both solvers has finite state. */
    public fun isFinite(): Boolean =
        xpbd.particles.all { it.position.isFinite() && it.velocity.isFinite() } &&
            pbf.particles.all { it.position.isFinite() && it.velocity.isFinite() }

    private companion object {
        private const val GOLDEN_ANGLE: Double = 2.399963229728653
        private const val SPLASH_MIN_SPEED: Float = 1.5f

        private fun floorDiv(
            value: Float,
            cellSize: Float,
        ): Int = kotlin.math.floor(value / cellSize).toInt()

        private fun packCell(
            x: Int,
            y: Int,
            z: Int,
        ): Long {
            // 21 bits per axis with bias; deterministic for any cell in range.
            val bx = (x + CELL_BIAS).toLong() and CELL_MASK
            val by = (y + CELL_BIAS).toLong() and CELL_MASK
            val bz = (z + CELL_BIAS).toLong() and CELL_MASK
            return (bx shl 42) or (by shl 21) or bz
        }

        private fun cellKey(
            position: Vec3,
            cellSize: Float,
        ): Long =
            packCell(
                floorDiv(position.x, cellSize),
                floorDiv(position.y, cellSize),
                floorDiv(position.z, cellSize),
            )

        private const val CELL_BIAS: Int = 1 shl 20
        private const val CELL_MASK: Long = (1L shl 21) - 1L
    }
}

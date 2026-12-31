package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * SPH enhancements (spatial hashing, XSPH, vorticity confinement, CFL
 * timestep, boundary forces) and deterministic physics snapshots with
 * rollback. Snapshot bytes/checksums use a fixed layout and FNV-1a, so two
 * runs with the same inputs produce identical hashes — the property rollback
 * netcode and replay verification rely on.
 */

/**
 * Spatial hash for SPH neighbour search: cell size = smoothing radius, so a
 * query only visits the 27 neighbouring cells. Deterministic: neighbours are
 * returned in ascending particle index order regardless of hash layout.
 */
public class SphSpatialHash(
    public val cellSize: Float,
) {
    init {
        require(cellSize > 0f) { "cellSize must be > 0" }
    }

    private val cells = HashMap<Long, MutableList<Int>>()
    private var positions: List<Vec3> = emptyList()

    private fun cellCoord(value: Float): Int = kotlin.math.floor(value / cellSize).toInt()

    private fun cellKey(
        x: Int,
        y: Int,
        z: Int,
    ): Long {
        // Large-prime spatial hash (Teschner et al.), masked to avoid sign issues.
        var hash = x * 73856093
        hash = hash xor (y * 19349663)
        hash = hash xor (z * 83492791)
        return hash.toLong() and 0x7fffffffL
    }

    public fun build(positions: List<Vec3>) {
        this.positions = positions
        cells.clear()
        for ((index, position) in positions.withIndex()) {
            val key = cellKey(cellCoord(position.x), cellCoord(position.y), cellCoord(position.z))
            cells.getOrPut(key) { mutableListOf() } += index
        }
    }

    /** Indices within [radius] of [point], ascending. */
    public fun neighbours(
        point: Vec3,
        radius: Float,
        excludeIndex: Int = -1,
    ): List<Int> {
        require(radius > 0f) { "radius must be > 0" }
        val result = mutableListOf<Int>()
        val visitedBuckets = HashSet<Long>()
        val cx = cellCoord(point.x)
        val cy = cellCoord(point.y)
        val cz = cellCoord(point.z)
        val cellRadius = max(1, kotlin.math.ceil(radius / cellSize).toInt())
        val radiusSq = radius * radius
        for (dx in -cellRadius..cellRadius) {
            for (dy in -cellRadius..cellRadius) {
                for (dz in -cellRadius..cellRadius) {
                    val key = cellKey(cx + dx, cy + dy, cz + dz)
                    // Hash collisions can alias neighbouring cells to one
                    // bucket; visit each bucket only once.
                    if (!visitedBuckets.add(key)) continue
                    val bucket = cells[key] ?: continue
                    for (index in bucket) {
                        if (index == excludeIndex) continue
                        if ((positions[index] - point).lengthSquared() <= radiusSq) result += index
                    }
                }
            }
        }
        result.sort()
        return result
    }

    public val occupiedCells: Int get() = cells.size
}

/** SPH quality/stability helpers layered on [SphFluid] and [SphKernels]. */
public object SphEnhancements {
    /**
     * CFL timestep: dt <= lambda * h / maxSpeed, also bounded by the
     * force-based condition. Keeps the explicit integrator stable when a
     * splash throws particles fast.
     */
    public fun cflTimeStep(
        smoothingRadius: Float,
        maxSpeed: Float,
        maxAcceleration: Float,
        lambda: Float = 0.25f,
    ): Float {
        require(smoothingRadius > 0f && lambda > 0f) { "smoothingRadius/lambda must be > 0" }
        var dt = Float.MAX_VALUE
        if (maxSpeed > 1e-6f) dt = min(dt, lambda * smoothingRadius / maxSpeed)
        if (maxAcceleration > 1e-6f) dt = min(dt, lambda * sqrt(smoothingRadius / maxAcceleration))
        return if (dt == Float.MAX_VALUE) lambda * smoothingRadius else dt
    }

    /**
     * XSPH velocity smoothing: v_i += epsilon * sum_j (m_j/rho_j) W_ij (v_j - v_i).
     * Kills particle jitter without adding viscosity to the momentum equation.
     * Mutates [velocities] in place; [neighbours] lists indices per particle.
     */
    public fun xsphSmooth(
        positions: List<Vec3>,
        velocities: MutableList<Vec3>,
        densities: List<Float>,
        neighbours: List<List<Int>>,
        particleMass: Float,
        smoothingRadius: Float,
        epsilon: Float = 0.5f,
    ) {
        require(positions.size == velocities.size && positions.size == densities.size) {
            "SPH arrays must have equal size"
        }
        require(epsilon in 0f..1f) { "epsilon must be in [0, 1]" }
        val corrections = MutableList(positions.size) { Vec3.ZERO }
        for (i in positions.indices) {
            var correction = Vec3.ZERO
            for (j in neighbours.getOrElse(i) { emptyList() }) {
                if (j == i || densities[j] <= 0f) continue
                val r = (positions[i] - positions[j]).length()
                val weight = SphKernels.poly6(r * r, smoothingRadius)
                correction += (velocities[j] - velocities[i]) * (particleMass / densities[j] * weight)
            }
            corrections[i] = correction * epsilon
        }
        for (i in velocities.indices) velocities[i] += corrections[i]
    }

    /**
     * Vorticity confinement force for one particle: f = epsilon * h * (N x omega),
     * where omega is the SPH curl estimate and N points toward higher |omega|.
     * Restores the swirls numerical viscosity eats.
     */
    public fun vorticityConfinementForce(
        index: Int,
        positions: List<Vec3>,
        velocities: List<Vec3>,
        densities: List<Float>,
        neighbours: List<Int>,
        particleMass: Float,
        smoothingRadius: Float,
        epsilon: Float = 0.5f,
    ): Vec3 {
        require(index in positions.indices) { "particle index out of range" }
        require(epsilon >= 0f) { "epsilon must be >= 0" }
        var curl = Vec3.ZERO
        var gradientMagnitude = Vec3.ZERO
        for (j in neighbours) {
            if (j == index || densities[j] <= 0f) continue
            val delta = positions[index] - positions[j]
            val r = delta.length()
            if (r < 1e-9f) continue
            val gradFactor = SphKernels.spikyGradientFactor(r, smoothingRadius)
            val gradient = delta * (gradFactor / r)
            val velocityDelta = velocities[j] - velocities[index]
            curl += velocityDelta.cross(gradient) * (particleMass / densities[j])
            gradientMagnitude += gradient * (particleMass / densities[j])
        }
        if (curl.lengthSquared() < 1e-12f || gradientMagnitude.lengthSquared() < 1e-12f) {
            return Vec3.ZERO
        }
        val normal = gradientMagnitude.normalized()
        return normal.cross(curl) * (epsilon * smoothingRadius)
    }

    /** Density error statistics: how incompressible the fluid currently is. */
    public fun densityError(
        densities: List<Float>,
        restDensity: Float,
    ): Pair<Float, Float> {
        require(restDensity > 0f) { "restDensity must be > 0" }
        if (densities.isEmpty()) return 0f to 0f
        var sum = 0f
        var worst = 0f
        for (density in densities) {
            val error = abs(density - restDensity) / restDensity
            sum += error
            worst = max(worst, error)
        }
        return (sum / densities.size) to worst
    }

    /**
     * Boundary repulsion force keeping particles [margin] away from an AABB
     * wall (ghost-particle substitute): grows quadratically inside the margin.
     */
    public fun boundaryForce(
        position: Vec3,
        bounds: Aabb,
        margin: Float,
        stiffness: Float,
    ): Vec3 {
        require(margin > 0f && stiffness >= 0f) { "margin/stiffness invalid" }
        var force = Vec3.ZERO

        fun axisForce(
            value: Float,
            minBound: Float,
            maxBound: Float,
        ): Float {
            var f = 0f
            val toMin = value - minBound
            if (toMin < margin) f += stiffness * (margin - toMin) * (margin - toMin)
            val toMax = maxBound - value
            if (toMax < margin) f -= stiffness * (margin - toMax) * (margin - toMax)
            return f
        }
        force =
            Vec3(
                axisForce(position.x, bounds.min.x, bounds.max.x),
                axisForce(position.y, bounds.min.y, bounds.max.y),
                axisForce(position.z, bounds.min.z, bounds.max.z),
            )
        return force
    }
}

/** Serialised state of one body inside a [PhysicsSnapshot]. */
public data class BodySnapshot(
    public val id: Int,
    public val position: Vec3,
    public val orientation: Quat,
    public val velocity: Vec3,
    public val angularVelocity: Vec3,
    public val sleeping: Boolean,
)

/**
 * A full deterministic physics snapshot: body states, manifold warm-start
 * impulses and the RNG state, with a checksum. Restoring it and re-stepping
 * with the same inputs reproduces the original trajectory bit-for-bit
 * (given the same solver), which is the foundation of rollback netcode and
 * replay verification.
 */
public class PhysicsSnapshot(
    public val step: Long,
    public val bodies: List<BodySnapshot>,
    /** Warm-start impulses keyed by (lowId, highId, featureA, featureB). */
    public val manifoldImpulses: Map<List<Int>, FloatArray>,
    public val rngState: Long,
) {
    public val checksum: Long = computeChecksum()

    private fun computeChecksum(): Long {
        var hash = FNV_OFFSET

        fun mix(value: Long) {
            var v = value
            repeat(8) {
                hash = hash xor (v and 0xffL)
                hash *= FNV_PRIME
                v = v ushr 8
            }
        }
        mix(step)
        mix(rngState)
        for (body in bodies.sortedBy { it.id }) {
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
            mix(
                body.position.z
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.orientation.x
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.orientation.y
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.orientation.z
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.orientation.w
                    .toRawBits()
                    .toLong(),
            )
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
            mix(
                body.velocity.z
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.angularVelocity.x
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.angularVelocity.y
                    .toRawBits()
                    .toLong(),
            )
            mix(
                body.angularVelocity.z
                    .toRawBits()
                    .toLong(),
            )
            mix(if (body.sleeping) 1L else 0L)
        }
        for ((key, impulse) in manifoldImpulses.entries.sortedBy { it.key.joinToString(",") }) {
            for (part in key) mix(part.toLong())
            for (value in impulse) mix(value.toRawBits().toLong())
        }
        return hash
    }

    /** True when two snapshots describe the identical simulation state. */
    public fun matches(other: PhysicsSnapshot): Boolean = checksum == other.checksum && step == other.step

    /** Largest position divergence against [other] (desync diagnostics). */
    public fun maxPositionDivergence(other: PhysicsSnapshot): Float {
        val otherById = other.bodies.associateBy { it.id }
        var worst = 0f
        for (body in bodies) {
            val match = otherById[body.id] ?: continue
            worst = max(worst, (body.position - match.position).length())
        }
        return worst
    }

    /**
     * Interpolates body positions/orientations toward [other] by [t] for
     * render smoothing between fixed steps. Velocities lerp linearly.
     */
    public fun interpolated(
        other: PhysicsSnapshot,
        t: Float,
    ): List<BodySnapshot> {
        val clamped = t.coerceIn(0f, 1f)
        val otherById = other.bodies.associateBy { it.id }
        return bodies.map { body ->
            val target = otherById[body.id] ?: return@map body
            BodySnapshot(
                id = body.id,
                position = body.position.lerp(target.position, clamped),
                orientation = body.orientation.slerp(target.orientation, clamped),
                velocity = body.velocity.lerp(target.velocity, clamped),
                angularVelocity = body.angularVelocity.lerp(target.angularVelocity, clamped),
                sleeping = body.sleeping && target.sleeping,
            )
        }
    }

    public companion object {
        public const val FNV_OFFSET: Long = -3750763034362895579L
        public const val FNV_PRIME: Long = 1099511628211L

        public fun capture(
            step: Long,
            bodies: List<RigidBody3D>,
            manifolds: List<ContactManifold> = emptyList(),
            rng: PhysicsRng? = null,
        ): PhysicsSnapshot {
            val bodySnapshots =
                bodies.map { body ->
                    BodySnapshot(
                        id = body.id,
                        position = body.position,
                        orientation = body.orientation,
                        velocity = body.velocity,
                        angularVelocity = body.angularVelocity,
                        sleeping = body.isSleeping,
                    )
                }
            val impulses = LinkedHashMap<List<Int>, FloatArray>()
            for (manifold in manifolds) {
                for (point in manifold.points) {
                    val key =
                        listOf(
                            manifold.pairKey.lowId,
                            manifold.pairKey.highId,
                            point.featureId.featureA,
                            point.featureId.featureB,
                        )
                    impulses[key] =
                        floatArrayOf(point.normalImpulse, point.tangentImpulse.x, point.tangentImpulse.y)
                }
            }
            return PhysicsSnapshot(step, bodySnapshots, impulses, rng?.snapshotState() ?: 0L)
        }

        /** Writes snapshot state back into live bodies (matched by id). */
        public fun restore(
            snapshot: PhysicsSnapshot,
            bodies: List<RigidBody3D>,
            manifolds: List<ContactManifold> = emptyList(),
            rng: PhysicsRng? = null,
        ) {
            val byId = bodies.associateBy { it.id }
            for (saved in snapshot.bodies) {
                val body = byId[saved.id] ?: continue
                body.position = saved.position
                body.orientation = saved.orientation.normalized()
                if (saved.sleeping) body.sleep() else body.wakeUp()
                body.velocity = saved.velocity
                body.angularVelocity = saved.angularVelocity
            }
            for (manifold in manifolds) {
                for (point in manifold.points) {
                    val key =
                        listOf(
                            manifold.pairKey.lowId,
                            manifold.pairKey.highId,
                            point.featureId.featureA,
                            point.featureId.featureB,
                        )
                    val impulse = snapshot.manifoldImpulses[key] ?: continue
                    point.normalImpulse = impulse[0]
                    point.tangentImpulse = Vec2(impulse[1], impulse[2])
                }
            }
            rng?.restoreState(snapshot.rngState)
        }
    }
}

/**
 * Ring buffer of snapshots for rollback: keep the last [capacity] steps,
 * restore any of them, and re-simulate. Also detects desyncs by comparing a
 * remote checksum against the local snapshot for the same step.
 */
public class RollbackBuffer(
    public val capacity: Int = 120,
) {
    init {
        require(capacity >= 1) { "capacity must be >= 1" }
    }

    private val snapshots = ArrayDeque<PhysicsSnapshot>()

    public val size: Int get() = snapshots.size
    public val oldestStep: Long? get() = snapshots.firstOrNull()?.step
    public val newestStep: Long? get() = snapshots.lastOrNull()?.step

    public fun push(snapshot: PhysicsSnapshot) {
        if (snapshots.isNotEmpty()) {
            require(snapshot.step > snapshots.last().step) {
                "snapshots must be pushed in increasing step order"
            }
        }
        snapshots.addLast(snapshot)
        while (snapshots.size > capacity) snapshots.removeFirst()
    }

    public fun snapshotAt(step: Long): PhysicsSnapshot? = snapshots.firstOrNull { it.step == step }

    /** Drops every snapshot newer than [step] (after a rollback). */
    public fun truncateAfter(step: Long) {
        while (snapshots.isNotEmpty() && snapshots.last().step > step) {
            snapshots.removeLast()
        }
    }

    /**
     * Rolls live state back to [step]. Returns the restored snapshot, or
     * null when that step already fell out of the buffer (caller must then
     * request a full resync).
     */
    public fun rollbackTo(
        step: Long,
        bodies: List<RigidBody3D>,
        manifolds: List<ContactManifold> = emptyList(),
        rng: PhysicsRng? = null,
    ): PhysicsSnapshot? {
        val snapshot = snapshotAt(step) ?: return null
        PhysicsSnapshot.restore(snapshot, bodies, manifolds, rng)
        truncateAfter(step)
        return snapshot
    }

    /** True when [remoteChecksum] agrees with the local snapshot at [step]. */
    public fun verifyChecksum(
        step: Long,
        remoteChecksum: Long,
    ): Boolean = snapshotAt(step)?.checksum == remoteChecksum

    public fun clear() {
        snapshots.clear()
    }
}

/** Neighbour lists for a whole SPH particle set, built via [SphSpatialHash]. */
public object SphNeighbourhoods {
    public fun build(
        positions: List<Vec3>,
        smoothingRadius: Float,
    ): List<List<Int>> {
        require(smoothingRadius > 0f) { "smoothingRadius must be > 0" }
        val hash = SphSpatialHash(smoothingRadius)
        hash.build(positions)
        return positions.mapIndexed { index, position ->
            hash.neighbours(position, smoothingRadius, excludeIndex = index)
        }
    }

    /** Mean neighbour count; healthy SPH setups sit around 20-40 in 3D. */
    public fun meanNeighbourCount(neighbourhoods: List<List<Int>>): Float =
        if (neighbourhoods.isEmpty()) {
            0f
        } else {
            neighbourhoods.sumOf { it.size }.toFloat() / neighbourhoods.size
        }

    /**
     * Recomputes densities from positions with the poly6 kernel, including
     * the self contribution. This is the density estimate the pressure solve
     * in [SphFluid] uses; exposed for diagnostics and custom solvers.
     */
    public fun computeDensities(
        positions: List<Vec3>,
        neighbourhoods: List<List<Int>>,
        particleMass: Float,
        smoothingRadius: Float,
    ): List<Float> {
        require(particleMass > 0f && smoothingRadius > 0f) { "mass/radius must be > 0" }
        require(positions.size == neighbourhoods.size) { "positions/neighbourhoods size mismatch" }
        val selfKernel = SphKernels.poly6(0f, smoothingRadius)
        return positions.mapIndexed { index, position ->
            var density = particleMass * selfKernel
            for (j in neighbourhoods[index]) {
                val distanceSq = (position - positions[j]).lengthSquared()
                density += particleMass * SphKernels.poly6(distanceSq, smoothingRadius)
            }
            density
        }
    }

    /**
     * Tait equation of state pressure: p = B * ((rho/rho0)^gamma - 1),
     * clamped at zero so particles never attract each other. Stiffer than the
     * linear gas law in [SphFluid] for near-incompressible liquids.
     */
    public fun taitPressure(
        density: Float,
        restDensity: Float,
        stiffness: Float,
        gamma: Float = 7f,
    ): Float {
        require(restDensity > 0f && stiffness >= 0f && gamma > 0f) { "invalid Tait parameters" }
        if (density <= restDensity) return 0f
        val ratio = density / restDensity
        return stiffness * (Math.pow(ratio.toDouble(), gamma.toDouble()).toFloat() - 1f)
    }

    /** Colour-field surface detection: particles with few neighbours are surface. */
    public fun surfaceParticles(
        neighbourhoods: List<List<Int>>,
        maxNeighboursForSurface: Int,
    ): List<Int> {
        require(maxNeighboursForSurface >= 0) { "threshold must be >= 0" }
        return neighbourhoods.indices.filter { neighbourhoods[it].size <= maxNeighboursForSurface }
    }
}

/**
 * Binary serialisation of [PhysicsSnapshot] in a fixed little-endian layout
 * with a magic header and trailing checksum. Used for network rollback
 * packets and replay files; parsing validates magic, version and checksum
 * before trusting any value.
 */
public object SnapshotCodec {
    public const val MAGIC: Int = 0x4D413344
    public const val VERSION: Int = 1

    public fun encode(snapshot: PhysicsSnapshot): ByteArray {
        val writer = ByteWriter()
        writer.int(MAGIC)
        writer.int(VERSION)
        writer.long(snapshot.step)
        writer.long(snapshot.rngState)
        writer.int(snapshot.bodies.size)
        for (body in snapshot.bodies.sortedBy { it.id }) {
            writer.int(body.id)
            writer.vec3(body.position)
            writer.float(body.orientation.x)
            writer.float(body.orientation.y)
            writer.float(body.orientation.z)
            writer.float(body.orientation.w)
            writer.vec3(body.velocity)
            writer.vec3(body.angularVelocity)
            writer.byte(if (body.sleeping) 1 else 0)
        }
        val impulseEntries = snapshot.manifoldImpulses.entries.sortedBy { it.key.joinToString(",") }
        writer.int(impulseEntries.size)
        for ((key, impulse) in impulseEntries) {
            for (part in key) writer.int(part)
            for (value in impulse) writer.float(value)
        }
        writer.long(snapshot.checksum)
        return writer.toByteArray()
    }

    public fun decode(bytes: ByteArray): PhysicsSnapshot {
        val reader = ByteReader(bytes)
        require(reader.int() == MAGIC) { "not a Ma3d physics snapshot (bad magic)" }
        val version = reader.int()
        require(version == VERSION) { "unsupported snapshot version $version" }
        val step = reader.long()
        val rngState = reader.long()
        val bodyCount = reader.int()
        require(bodyCount in 0..1_000_000) { "implausible body count $bodyCount" }
        val bodies =
            List(bodyCount) {
                val id = reader.int()
                val position = reader.vec3()
                val orientation = Quat(reader.float(), reader.float(), reader.float(), reader.float())
                val velocity = reader.vec3()
                val angularVelocity = reader.vec3()
                val sleeping = reader.byte() != 0
                BodySnapshot(id, position, orientation, velocity, angularVelocity, sleeping)
            }
        val impulseCount = reader.int()
        require(impulseCount in 0..1_000_000) { "implausible impulse count $impulseCount" }
        val impulses = LinkedHashMap<List<Int>, FloatArray>()
        repeat(impulseCount) {
            val key = List(4) { reader.int() }
            impulses[key] = floatArrayOf(reader.float(), reader.float(), reader.float())
        }
        val storedChecksum = reader.long()
        require(reader.exhausted()) { "trailing bytes after snapshot" }
        val snapshot = PhysicsSnapshot(step, bodies, impulses, rngState)
        require(snapshot.checksum == storedChecksum) { "snapshot checksum mismatch (corrupt data)" }
        return snapshot
    }

    private class ByteWriter {
        private val bytes = mutableListOf<Byte>()

        fun byte(value: Int) {
            bytes += value.toByte()
        }

        fun int(value: Int) {
            for (shift in 0..24 step 8) bytes += ((value ushr shift) and 0xff).toByte()
        }

        fun long(value: Long) {
            for (shift in 0..56 step 8) bytes += ((value ushr shift) and 0xffL).toByte()
        }

        fun float(value: Float) {
            int(value.toRawBits())
        }

        fun vec3(value: Vec3) {
            float(value.x)
            float(value.y)
            float(value.z)
        }

        fun toByteArray(): ByteArray = ByteArray(bytes.size) { bytes[it] }
    }

    private class ByteReader(
        private val bytes: ByteArray,
    ) {
        private var offset: Int = 0

        fun exhausted(): Boolean = offset == bytes.size

        fun byte(): Int {
            require(offset < bytes.size) { "snapshot truncated" }
            return bytes[offset++].toInt() and 0xff
        }

        fun int(): Int {
            var value = 0
            for (shift in 0..24 step 8) value = value or (byte() shl shift)
            return value
        }

        fun long(): Long {
            var value = 0L
            for (shift in 0..56 step 8) value = value or (byte().toLong() shl shift)
            return value
        }

        fun float(): Float = Float.fromBits(int())

        fun vec3(): Vec3 = Vec3(float(), float(), float())
    }
}

/** One recorded input frame for replay/rollback resimulation. */
public data class InputFrame(
    public val step: Long,
    /** Opaque per-player input words (buttons/axes packed by the game). */
    public val inputs: List<Int>,
) {
    init {
        require(inputs.isNotEmpty()) { "input frame needs at least one player input" }
    }
}

/**
 * Records inputs per step and replays them after a rollback: the standard
 * lockstep loop — restore snapshot, then re-step applying recorded inputs
 * (with predicted inputs replaced by confirmed ones when they arrive late).
 */
public class InputLog(
    public val maxFrames: Int = 3600,
) {
    init {
        require(maxFrames >= 1) { "maxFrames must be >= 1" }
    }

    private val frames = LinkedHashMap<Long, InputFrame>()

    public val size: Int get() = frames.size

    public fun record(frame: InputFrame) {
        frames[frame.step] = frame
        while (frames.size > maxFrames) {
            frames.remove(frames.keys.first())
        }
    }

    public fun frameAt(step: Long): InputFrame? = frames[step]

    public fun framesInRange(
        fromStep: Long,
        toStep: Long,
    ): List<InputFrame> {
        require(toStep >= fromStep) { "toStep must be >= fromStep" }
        return (fromStep..toStep).mapNotNull { frames[it] }
    }

    /**
     * Replays steps (fromStep, toStep] through [stepper], which receives the
     * recorded frame (or null when missing, for prediction). Returns the
     * number of steps replayed.
     */
    public fun replay(
        fromStep: Long,
        toStep: Long,
        stepper: (InputFrame?) -> Unit,
    ): Int {
        require(toStep >= fromStep) { "toStep must be >= fromStep" }
        var replayed = 0
        var step = fromStep + 1
        while (step <= toStep) {
            stepper(frames[step])
            replayed++
            step++
        }
        return replayed
    }

    public fun clear() {
        frames.clear()
    }
}

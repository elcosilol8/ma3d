package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Structural destruction: a building/prop is a graph of chunks joined by
 * bonds with strength. Damage breaks chunks and bonds, stress propagates to
 * neighbours, and any chunk no longer connected (through intact bonds) to a
 * ground anchor collapses into deterministic debris. This complements the
 * fracture helpers in FractureRopesCloth with whole-structure integrity:
 * shoot out the supports and the tower comes down, reproducibly.
 */

public enum class ChunkMaterial(
    public val densityKgPerM3: Float,
    public val strengthPerM3: Float,
    public val brittleness: Float,
) {
    WOOD(600f, 900f, 0.6f),
    BRICK(1800f, 1600f, 0.8f),
    CONCRETE(2400f, 3200f, 0.5f),
    STEEL(7800f, 9000f, 0.15f),
    GLASS(2500f, 350f, 1f),
    ICE(917f, 500f, 0.95f),
}

public data class StructureChunk(
    public val id: Int,
    public val center: Vec3,
    public val halfExtents: Vec3,
    public val material: ChunkMaterial = ChunkMaterial.CONCRETE,
    public val anchored: Boolean = false,
) {
    init {
        require(halfExtents.x > 0f && halfExtents.y > 0f && halfExtents.z > 0f) {
            "halfExtents must be positive"
        }
        require(center.isFinite()) { "chunk center must be finite" }
    }

    public val volumeM3: Float get() = 8f * halfExtents.x * halfExtents.y * halfExtents.z
    public val massKg: Float get() = volumeM3 * material.densityKgPerM3
    public val maxHealth: Float get() = volumeM3 * material.strengthPerM3
    public val boundingRadius: Float get() = halfExtents.length()
}

/** A connection between two chunks; breaks when accumulated stress exceeds strength. */
public data class ChunkBond(
    public val a: Int,
    public val b: Int,
    public val strength: Float,
) {
    init {
        require(a != b) { "bond cannot connect a chunk to itself" }
        require(strength > 0f && strength.isFinite()) { "bond strength must be > 0" }
    }

    public fun other(id: Int): Int = if (id == a) b else a
}

public enum class ChunkState { INTACT, DAMAGED, DESTROYED, COLLAPSED }

public data class DebrisPiece(
    public val sourceChunkId: Int,
    public val position: Vec3,
    public val velocity: Vec3,
    public val angularVelocity: Vec3,
    public val massKg: Float,
    public val radius: Float,
    public val material: ChunkMaterial,
)

public data class DamageReport(
    public val directlyDestroyed: List<Int>,
    public val collapsed: List<Int>,
    public val bondsBroken: Int,
    public val debris: List<DebrisPiece>,
)

/**
 * A destructible structure. Build with chunks + bonds (or the grid/tower
 * factories), then apply damage: point impacts, explosions with falloff, or
 * sustained load. After every damage event the support graph is re-solved:
 * chunks cut off from every anchor collapse.
 */
public class DestructibleStructure(
    chunks: List<StructureChunk>,
    bonds: List<ChunkBond>,
) {
    private val chunksById: Map<Int, StructureChunk>
    private val health: MutableMap<Int, Float> = mutableMapOf()
    private val states: MutableMap<Int, ChunkState> = mutableMapOf()
    private val bondStress: MutableMap<Pair<Int, Int>, Float> = mutableMapOf()
    private val bonds: List<ChunkBond>
    private val adjacency: Map<Int, List<ChunkBond>>

    init {
        require(chunks.isNotEmpty()) { "structure needs at least one chunk" }
        require(chunks.map { it.id }.toSet().size == chunks.size) { "duplicate chunk ids" }
        chunksById = chunks.associateBy { it.id }
        for (chunk in chunks) {
            health[chunk.id] = chunk.maxHealth
            states[chunk.id] = ChunkState.INTACT
        }
        val seenBonds = mutableSetOf<Pair<Int, Int>>()
        for (bond in bonds) {
            require(bond.a in chunksById && bond.b in chunksById) {
                "bond references unknown chunk: ${bond.a}-${bond.b}"
            }
            val key = bondKey(bond.a, bond.b)
            require(seenBonds.add(key)) { "duplicate bond ${bond.a}-${bond.b}" }
            bondStress[key] = 0f
        }
        this.bonds = bonds.toList()
        val adjacencyBuilder = mutableMapOf<Int, MutableList<ChunkBond>>()
        for (bond in bonds) {
            adjacencyBuilder.getOrPut(bond.a) { mutableListOf() } += bond
            adjacencyBuilder.getOrPut(bond.b) { mutableListOf() } += bond
        }
        adjacency = adjacencyBuilder
        require(chunks.any { it.anchored }) { "structure needs at least one anchored chunk" }
    }

    private fun bondKey(
        a: Int,
        b: Int,
    ): Pair<Int, Int> = if (a < b) a to b else b to a

    public fun chunk(id: Int): StructureChunk = chunksById[id] ?: throw IllegalArgumentException("unknown chunk: $id")

    public fun chunkIds(): List<Int> = chunksById.keys.sorted()

    public fun stateOf(id: Int): ChunkState = states[id] ?: throw IllegalArgumentException("unknown chunk: $id")

    public fun healthOf(id: Int): Float = health[id] ?: throw IllegalArgumentException("unknown chunk: $id")

    public fun healthFraction(id: Int): Float = healthOf(id) / chunk(id).maxHealth

    public fun standingChunks(): List<Int> = chunkIds().filter { states[it] == ChunkState.INTACT || states[it] == ChunkState.DAMAGED }

    public fun isFullyDestroyed(): Boolean = standingChunks().isEmpty()

    /** Fraction of original mass still standing, 0..1. */
    public fun integrityFraction(): Float {
        val total = chunksById.values.sumOf { it.massKg.toDouble() }
        val standing = standingChunks().sumOf { chunk(it).massKg.toDouble() }
        return if (total == 0.0) 0f else (standing / total).toFloat()
    }

    public fun intactBondCount(): Int = bonds.count { !isBondBroken(it) }

    private fun isBondBroken(bond: ChunkBond): Boolean =
        (bondStress[bondKey(bond.a, bond.b)] ?: 0f) >= bond.strength ||
            states[bond.a] == ChunkState.DESTROYED ||
            states[bond.a] == ChunkState.COLLAPSED ||
            states[bond.b] == ChunkState.DESTROYED ||
            states[bond.b] == ChunkState.COLLAPSED

    /**
     * Chunks reachable from an anchor through intact bonds, among standing
     * chunks. Anything standing but not in this set is unsupported.
     */
    public fun supportedChunks(): Set<Int> {
        val supported = mutableSetOf<Int>()
        val queue = ArrayDeque<Int>()
        for (chunk in chunksById.values) {
            if (chunk.anchored &&
                states[chunk.id] != ChunkState.DESTROYED &&
                states[chunk.id] != ChunkState.COLLAPSED
            ) {
                supported += chunk.id
                queue.addLast(chunk.id)
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (bond in adjacency[current].orEmpty()) {
                if (isBondBroken(bond)) continue
                val next = bond.other(current)
                if (next !in supported) {
                    supported += next
                    queue.addLast(next)
                }
            }
        }
        return supported
    }

    /**
     * Applies damage to one chunk. Overflow damage (beyond its health)
     * propagates to bonded neighbours scaled by brittleness, which is how a
     * glass pane shatters its frame while steel shrugs hits off.
     */
    public fun applyDamage(
        chunkId: Int,
        amount: Float,
        impactDirection: Vec3 = Vec3.ZERO,
    ): DamageReport {
        require(amount.isFinite() && amount >= 0f) { "damage must be >= 0" }
        chunk(chunkId)
        if (states[chunkId] == ChunkState.DESTROYED || states[chunkId] == ChunkState.COLLAPSED) {
            return DamageReport(emptyList(), emptyList(), 0, emptyList())
        }
        val destroyed = mutableListOf<Int>()
        val bondsBefore = intactBondCount()
        damageChunk(chunkId, amount, destroyed, depth = 0)
        val collapsed = resolveCollapse(impactDirection)
        val debris = spawnDebris(destroyed + collapsed, impactDirection)
        return DamageReport(destroyed.sorted(), collapsed, bondsBefore - intactBondCount(), debris)
    }

    private fun damageChunk(
        chunkId: Int,
        amount: Float,
        destroyed: MutableList<Int>,
        depth: Int,
    ) {
        if (amount <= 0f || depth > MAX_PROPAGATION_DEPTH) return
        val state = states[chunkId] ?: return
        if (state == ChunkState.DESTROYED || state == ChunkState.COLLAPSED) return
        val remaining = health.getValue(chunkId) - amount
        if (remaining > 0f) {
            health[chunkId] = remaining
            states[chunkId] = ChunkState.DAMAGED
            stressBonds(chunkId, amount * BOND_STRESS_FRACTION)
            return
        }
        health[chunkId] = 0f
        states[chunkId] = ChunkState.DESTROYED
        destroyed += chunkId
        val overflow = -remaining
        val neighbours = adjacency[chunkId].orEmpty().map { it.other(chunkId) }.sorted()
        if (neighbours.isNotEmpty() && overflow > 0f) {
            val share = overflow * chunk(chunkId).material.brittleness / neighbours.size
            for (neighbour in neighbours) {
                damageChunk(neighbour, share, destroyed, depth + 1)
            }
        }
    }

    private fun stressBonds(
        chunkId: Int,
        stress: Float,
    ) {
        for (bond in adjacency[chunkId].orEmpty()) {
            val key = bondKey(bond.a, bond.b)
            bondStress[key] = (bondStress[key] ?: 0f) + stress
        }
    }

    /**
     * Radial explosion: damage falls off linearly to zero at [radius];
     * chunks shield nothing (no occlusion), bonds near the centre take
     * extra stress. Deterministic: chunks processed in id order.
     */
    public fun applyExplosion(
        center: Vec3,
        radius: Float,
        maxDamage: Float,
    ): DamageReport {
        require(radius > 0f && radius.isFinite()) { "radius must be > 0" }
        require(maxDamage.isFinite() && maxDamage >= 0f) { "maxDamage must be >= 0" }
        val destroyed = mutableListOf<Int>()
        val bondsBefore = intactBondCount()
        for (id in standingChunks()) {
            val distance = chunk(id).center.distanceTo(center)
            if (distance > radius + chunk(id).boundingRadius) continue
            val falloff = (1f - (distance / radius).coerceIn(0f, 1f))
            if (falloff <= 0f) continue
            damageChunk(id, maxDamage * falloff * falloff, destroyed, depth = 0)
            stressBonds(id, maxDamage * falloff * BOND_STRESS_FRACTION)
        }
        val collapsed = resolveCollapse(Vec3.ZERO)
        val debris = spawnDebris(destroyed + collapsed, Vec3.ZERO, explosionCenter = center)
        return DamageReport(destroyed.sorted(), collapsed, bondsBefore - intactBondCount(), debris)
    }

    /**
     * Sustained load check: each standing chunk's weight must be carried by
     * its bonds to supported neighbours. Overloaded bonds accumulate stress
     * and snap, which can cascade. Returns chunks that collapsed.
     */
    public fun applyGravityLoad(dtSeconds: Float): DamageReport {
        require(dtSeconds.isFinite() && dtSeconds >= 0f) { "dt must be >= 0" }
        val bondsBefore = intactBondCount()
        val supported = supportedChunks()
        for (id in standingChunks()) {
            if (chunk(id).anchored) continue
            val carriers =
                adjacency[id].orEmpty().filter { bond ->
                    !isBondBroken(bond) && bond.other(id) in supported
                }
            if (carriers.isEmpty()) continue
            val loadPerBond = chunk(id).massKg * GRAVITY / carriers.size
            for (bond in carriers) {
                // Bond strength is in damage units; convert load to stress rate.
                val overload = loadPerBond / LOAD_PER_STRENGTH_UNIT
                if (overload > bond.strength) {
                    val key = bondKey(bond.a, bond.b)
                    bondStress[key] = (bondStress[key] ?: 0f) + (overload - bond.strength) * dtSeconds
                }
            }
        }
        val collapsed = resolveCollapse(Vec3(0f, -1f, 0f))
        return DamageReport(
            directlyDestroyed = emptyList(),
            collapsed = collapsed,
            bondsBroken = bondsBefore - intactBondCount(),
            debris = spawnDebris(collapsed, Vec3(0f, -1f, 0f)),
        )
    }

    /** Marks every unsupported standing chunk COLLAPSED; returns their ids. */
    public fun resolveCollapse(impactDirection: Vec3 = Vec3.ZERO): List<Int> {
        val supported = supportedChunks()
        val collapsed = standingChunks().filter { it !in supported }
        for (id in collapsed) {
            states[id] = ChunkState.COLLAPSED
            health[id] = 0f
        }
        return collapsed.sorted()
    }

    /**
     * Deterministic debris: each fallen chunk splits into pieces whose count
     * scales with volume and brittleness; velocities derive from a hash of
     * the chunk id (no RNG state), so replays match exactly.
     */
    public fun spawnDebris(
        chunkIds: List<Int>,
        impactDirection: Vec3,
        explosionCenter: Vec3? = null,
    ): List<DebrisPiece> {
        val debris = mutableListOf<DebrisPiece>()
        for (id in chunkIds.sorted()) {
            val chunk = chunk(id)
            val pieces = (1 + (chunk.volumeM3 * chunk.material.brittleness).toInt()).coerceIn(1, 12)
            for (piece in 0 until pieces) {
                val hash = hash01(id * 131 + piece * 17 + 7)
                val hash2 = hash01(id * 57 + piece * 29 + 3)
                val hash3 = hash01(id * 91 + piece * 43 + 11)
                val offset =
                    Vec3(
                        (hash - 0.5f) * 2f * chunk.halfExtents.x,
                        (hash2 - 0.5f) * 2f * chunk.halfExtents.y,
                        (hash3 - 0.5f) * 2f * chunk.halfExtents.z,
                    )
                var velocity = impactDirection * (1f + hash * 2f)
                velocity += Vec3((hash2 - 0.5f) * 2f, hash * 1.5f, (hash3 - 0.5f) * 2f)
                if (explosionCenter != null) {
                    val away = chunk.center - explosionCenter
                    if (away.lengthSquared() > 1e-6f) {
                        velocity += away.normalized() * (2f + hash2 * 4f)
                    }
                }
                debris +=
                    DebrisPiece(
                        sourceChunkId = id,
                        position = chunk.center + offset,
                        velocity = velocity,
                        angularVelocity =
                            Vec3(
                                (hash - 0.5f) * 6f,
                                (hash2 - 0.5f) * 6f,
                                (hash3 - 0.5f) * 6f,
                            ),
                        massKg = chunk.massKg / pieces,
                        radius = max(0.05f, chunk.boundingRadius / sqrt(pieces.toFloat())),
                        material = chunk.material,
                    )
            }
        }
        return debris
    }

    /** Weakest standing chunk (lowest health fraction), for AI targeting. */
    public fun weakestChunk(): Int? = standingChunks().minWithOrNull(compareBy({ healthFraction(it) }, { it }))

    /** Anchored chunks still standing: the supports an attacker should cut. */
    public fun standingAnchors(): List<Int> = standingChunks().filter { chunk(it).anchored }

    /** Rebuilds the structure to pristine state (round restart). */
    public fun reset() {
        for (chunk in chunksById.values) {
            health[chunk.id] = chunk.maxHealth
            states[chunk.id] = ChunkState.INTACT
        }
        for (key in bondStress.keys) bondStress[key] = 0f
    }

    /** Deterministic state hash for replays/network checks. */
    public fun stateHash(): Long {
        var hash = -3750763034362895579L
        for (id in chunkIds()) {
            hash = mix(hash, id.toLong())
            hash = mix(hash, states.getValue(id).ordinal.toLong())
            hash = mix(hash, health.getValue(id).toRawBits().toLong())
        }
        for (bond in bonds.sortedWith(compareBy({ it.a }, { it.b }))) {
            hash = mix(hash, (bondStress[bondKey(bond.a, bond.b)] ?: 0f).toRawBits().toLong())
        }
        return hash
    }

    private fun mix(
        hash: Long,
        value: Long,
    ): Long {
        var result = (hash xor value) * 1099511628211L
        result = result xor (result ushr 29)
        return result
    }

    private fun hash01(seed: Int): Float {
        var value = seed * -7046029254386353131L
        value = value xor (value ushr 33)
        value *= -49064778989728563L
        value = value xor (value ushr 29)
        return ((value ushr 40).toFloat() / (1 shl 24).toFloat()).coerceIn(0f, 1f)
    }

    public companion object {
        public const val GRAVITY: Float = 9.81f
        private const val BOND_STRESS_FRACTION: Float = 0.25f
        private const val LOAD_PER_STRENGTH_UNIT: Float = 50f
        private const val MAX_PROPAGATION_DEPTH: Int = 6

        /**
         * Regular 3D grid of chunks (a wall/block), bottom layer anchored,
         * bonds between face neighbours with material-derived strength.
         */
        public fun grid(
            width: Int,
            height: Int,
            depth: Int,
            chunkSize: Float = 1f,
            material: ChunkMaterial = ChunkMaterial.BRICK,
            origin: Vec3 = Vec3.ZERO,
        ): DestructibleStructure {
            require(width > 0 && height > 0 && depth > 0) { "grid dimensions must be > 0" }
            require(chunkSize > 0f) { "chunkSize must be > 0" }

            fun id(
                x: Int,
                y: Int,
                z: Int,
            ): Int = (y * depth + z) * width + x
            val chunks = mutableListOf<StructureChunk>()
            for (y in 0 until height) {
                for (z in 0 until depth) {
                    for (x in 0 until width) {
                        chunks +=
                            StructureChunk(
                                id = id(x, y, z),
                                center =
                                    origin +
                                        Vec3(
                                            (x + 0.5f) * chunkSize,
                                            (y + 0.5f) * chunkSize,
                                            (z + 0.5f) * chunkSize,
                                        ),
                                halfExtents = Vec3(chunkSize / 2f, chunkSize / 2f, chunkSize / 2f),
                                material = material,
                                anchored = y == 0,
                            )
                    }
                }
            }
            val bondStrength = material.strengthPerM3 * chunkSize * chunkSize * chunkSize * 0.5f
            val bonds = mutableListOf<ChunkBond>()
            for (y in 0 until height) {
                for (z in 0 until depth) {
                    for (x in 0 until width) {
                        if (x + 1 < width) bonds += ChunkBond(id(x, y, z), id(x + 1, y, z), bondStrength)
                        if (y + 1 < height) bonds += ChunkBond(id(x, y, z), id(x, y + 1, z), bondStrength)
                        if (z + 1 < depth) bonds += ChunkBond(id(x, y, z), id(x, y, z + 1), bondStrength)
                    }
                }
            }
            return DestructibleStructure(chunks, bonds)
        }

        /** A tower: stacked rings on four corner pillars, top platform anchored via pillars. */
        public fun tower(
            levels: Int,
            radius: Float = 2f,
            material: ChunkMaterial = ChunkMaterial.WOOD,
        ): DestructibleStructure {
            require(levels > 0) { "levels must be > 0" }
            require(radius > 0f) { "radius must be > 0" }
            val chunks = mutableListOf<StructureChunk>()
            val bonds = mutableListOf<ChunkBond>()
            val corners = listOf(-1f to -1f, 1f to -1f, 1f to 1f, -1f to 1f)
            var nextId = 0
            val levelIds = mutableListOf<List<Int>>()
            for (level in 0 until levels) {
                val ids = mutableListOf<Int>()
                for ((cornerX, cornerZ) in corners) {
                    val chunkId = nextId++
                    ids += chunkId
                    chunks +=
                        StructureChunk(
                            id = chunkId,
                            center = Vec3(cornerX * radius, level + 0.5f, cornerZ * radius),
                            halfExtents = Vec3(0.25f, 0.5f, 0.25f),
                            material = material,
                            anchored = level == 0,
                        )
                }
                levelIds += ids
            }
            val platformId = nextId
            chunks +=
                StructureChunk(
                    id = platformId,
                    center = Vec3(0f, levels + 0.25f, 0f),
                    halfExtents = Vec3(radius, 0.25f, radius),
                    material = material,
                )
            val strength = material.strengthPerM3 * 0.25f
            for (level in 0 until levels) {
                val ids = levelIds[level]
                for (corner in 0 until 4) {
                    bonds += ChunkBond(ids[corner], ids[(corner + 1) % 4], strength)
                    if (level + 1 < levels) {
                        bonds += ChunkBond(ids[corner], levelIds[level + 1][corner], strength)
                    } else {
                        bonds += ChunkBond(ids[corner], platformId, strength)
                    }
                }
            }
            return DestructibleStructure(chunks, bonds)
        }
    }
}

/** Simple ballistic debris simulation with ground bounce, for effects. */
public class DebrisSimulation(
    pieces: List<DebrisPiece>,
    public val groundY: Float = 0f,
    public val restitution: Float = 0.35f,
    public val friction: Float = 0.7f,
) {
    private class Body(
        val piece: DebrisPiece,
        var position: Vec3,
        var velocity: Vec3,
        var settled: Boolean = false,
    )

    private val bodies: MutableList<Body> = pieces.map { Body(it, it.position, it.velocity) }.toMutableList()

    init {
        require(restitution in 0f..1f) { "restitution must be in [0,1]" }
        require(friction in 0f..1f) { "friction must be in [0,1]" }
    }

    public val pieceCount: Int get() = bodies.size
    public val settledCount: Int get() = bodies.count { it.settled }
    public val allSettled: Boolean get() = bodies.all { it.settled }

    public fun positions(): List<Vec3> = bodies.map { it.position }

    public fun totalKineticEnergy(): Float = bodies.sumOf { (0.5f * it.piece.massKg * it.velocity.lengthSquared()).toDouble() }.toFloat()

    public fun step(dtSeconds: Float) {
        require(dtSeconds.isFinite() && dtSeconds >= 0f) { "dt must be >= 0" }
        for (body in bodies) {
            if (body.settled) continue
            body.velocity += Vec3(0f, -DestructibleStructure.GRAVITY * dtSeconds, 0f)
            body.position += body.velocity * dtSeconds
            val floor = groundY + body.piece.radius
            if (body.position.y < floor) {
                body.position = Vec3(body.position.x, floor, body.position.z)
                val bounce = -body.velocity.y * restitution
                body.velocity =
                    Vec3(
                        body.velocity.x * (1f - friction),
                        if (abs(bounce) < 0.4f) 0f else bounce,
                        body.velocity.z * (1f - friction),
                    )
                if (body.velocity.lengthSquared() < 0.01f) {
                    body.velocity = Vec3.ZERO
                    body.settled = true
                }
            }
        }
    }

    /** Steps until settled or [maxSteps]; returns steps taken. */
    public fun settle(
        dtSeconds: Float = 1f / 60f,
        maxSteps: Int = 3600,
    ): Int {
        var steps = 0
        while (!allSettled && steps < maxSteps) {
            step(dtSeconds)
            steps++
        }
        return steps
    }
}

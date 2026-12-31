package dev.ma3d.net

import dev.ma3d.math.Vec3
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Bandwidth-budgeted replication scheduling and the client replica it feeds.
 *
 * Naively sending every changed entity every tick blows any real bandwidth
 * budget in a busy scene. The scheduler accumulates priority per entity —
 * importance, closeness to the viewer, how long since it was last sent, and
 * whether it changed — then admits entities into the snapshot until the
 * per-tick byte budget is full. Deferred entities keep accumulating
 * priority, so nothing starves: a distant idle mob eventually outranks a
 * nearby one that was just sent. Selection order is fully deterministic
 * (priority desc, entity index asc), and the admitted set is encoded with
 * [BinarySnapshotCodec] delta compression; if the actual encoding exceeds
 * the budget (varint sizes vary), lowest-priority entities are dropped and
 * the delta re-encoded until it fits.
 *
 * [ClientReplica] is the receiving end used by the simulated-local
 * replication in samples: it applies full/delta snapshots, interpolates
 * between the last two for rendering, and measures divergence against the
 * authoritative state so tests can assert the client converges.
 */

public data class ReplicationCandidate(
    public val snapshot: EntitySnapshot,
    /** Gameplay importance 0..1: hero/boss near 1, ambient critters near 0. */
    public val importance: Float = 0.5f,
    /** Distance to the receiving viewer; closer replicates more eagerly. */
    public val distanceToViewer: Float = 0f,
) {
    init {
        require(importance.isFinite()) { "importance must be finite" }
        require(distanceToViewer.isFinite() && distanceToViewer >= 0f) {
            "distanceToViewer must be >= 0"
        }
    }
}

public data class ReplicationPlan(
    public val tick: Long,
    /** Entities admitted into this snapshot, ascending index. */
    public val sent: List<EntitySnapshot>,
    /** Changed entities deferred by the byte budget, ascending index. */
    public val deferred: List<Int>,
    /** Removed entity indices included in the delta. */
    public val removed: List<Int>,
    /** Encoded delta bytes, ready for transport. */
    public val payload: ByteArray,
    public val byteBudget: Int,
) {
    public val bytesUsed: Int get() = payload.size

    public val withinBudget: Boolean get() = payload.size <= byteBudget

    public fun toLine(): String =
        "replication tick=$tick sent=${sent.size} deferred=${deferred.size} " +
            "removed=${removed.size} bytes=${payload.size}/$byteBudget"
}

public class ReplicationScheduler(
    public val byteBudgetPerSnapshot: Int = 512,
    /** Priority gained per tick an entity waits unsent. */
    public val ageWeight: Float = 0.35f,
    public val importanceWeight: Float = 2.0f,
    public val distanceWeight: Float = 1.0f,
    /** Distance at which the distance factor reaches zero. */
    public val relevanceDistance: Float = 80f,
) {
    init {
        require(byteBudgetPerSnapshot > 0) { "byteBudgetPerSnapshot must be positive" }
        require(relevanceDistance > 0f) { "relevanceDistance must be > 0" }
    }

    private val accumulatedPriority: MutableMap<Int, Float> = mutableMapOf()
    private val lastSentTick: MutableMap<Int, Long> = mutableMapOf()
    private var lastSentSnapshot: WorldSnapshot = WorldSnapshot(0L, emptyList())
    private var hasBaseline: Boolean = false

    public var snapshotsPlanned: Long = 0L
        private set

    public var totalBytesSent: Long = 0L
        private set

    public var totalEntitiesSent: Long = 0L
        private set

    public var totalDeferred: Long = 0L
        private set

    public fun priorityOf(entityIndex: Int): Float = accumulatedPriority[entityIndex] ?: 0f

    public fun lastSentTickOf(entityIndex: Int): Long? = lastSentTick[entityIndex]

    /** The authoritative snapshot the next delta is computed against. */
    public fun baseline(): WorldSnapshot = lastSentSnapshot

    private fun priorityGain(candidate: ReplicationCandidate): Float {
        val distanceFactor =
            (1f - candidate.distanceToViewer / relevanceDistance).coerceIn(0f, 1f)
        return ageWeight +
            importanceWeight * candidate.importance.coerceIn(0f, 1f) +
            distanceWeight * distanceFactor
    }

    /**
     * Plans one snapshot at [tick] from the full authoritative candidate
     * set. Unchanged entities (identical to the baseline) cost nothing and
     * are neither sent nor deferred. Removed entities are always included:
     * a client rendering ghosts is worse than a slightly larger delta, and
     * removals are a few bytes each.
     */
    public fun plan(
        tick: Long,
        candidates: List<ReplicationCandidate>,
    ): ReplicationPlan {
        require(tick >= 0L) { "tick must be >= 0" }
        require(candidates.map { it.snapshot.entityIndex }.distinct().size == candidates.size) {
            "duplicate replication candidate"
        }
        snapshotsPlanned++
        val current = WorldSnapshot(tick, candidates.map { it.snapshot })
        val delta = SnapshotCodec.diff(lastSentSnapshot, current)
        val changedByIndex = delta.changed.associateBy { it.entityIndex }
        val candidateByIndex = candidates.associateBy { it.snapshot.entityIndex }

        // Accumulate priority for everything that wants to be sent.
        for (entity in delta.changed) {
            val candidate = candidateByIndex.getValue(entity.entityIndex)
            accumulatedPriority[entity.entityIndex] =
                priorityOf(entity.entityIndex) + priorityGain(candidate)
        }
        // Forget entities that left the world.
        for (removedId in delta.removed) {
            accumulatedPriority.remove(removedId)
            lastSentTick.remove(removedId)
        }

        val ranked =
            delta.changed.sortedWith(
                compareByDescending<EntitySnapshot> { priorityOf(it.entityIndex) }
                    .thenBy { it.entityIndex },
            )
        // Admit greedily by estimated cost, then verify against the real
        // encoding and shed lowest-priority entities until it fits.
        val admitted = mutableListOf<EntitySnapshot>()
        var estimatedBytes = ESTIMATED_HEADER_BYTES + delta.removed.size * ESTIMATED_REMOVED_BYTES
        for (entity in ranked) {
            val cost = estimatedEntityBytes(entity)
            if (estimatedBytes + cost <= byteBudgetPerSnapshot || admitted.isEmpty()) {
                admitted.add(entity)
                estimatedBytes += cost
            }
        }
        var payload = encodeDelta(tick, admitted, delta.removed)
        while (payload.size > byteBudgetPerSnapshot && admitted.size > 1) {
            // Drop the lowest-priority admitted entity (last in ranked order).
            val dropId =
                ranked
                    .last { candidate -> admitted.any { it.entityIndex == candidate.entityIndex } }
                    .entityIndex
            admitted.removeAll { it.entityIndex == dropId }
            payload = encodeDelta(tick, admitted, delta.removed)
        }
        val admittedIds = admitted.map { it.entityIndex }.toSet()
        val deferred =
            delta.changed
                .map { it.entityIndex }
                .filter { it !in admittedIds }
                .sorted()
        totalDeferred += deferred.size
        totalBytesSent += payload.size
        totalEntitiesSent += admitted.size
        for (entity in admitted) {
            accumulatedPriority[entity.entityIndex] = 0f
            lastSentTick[entity.entityIndex] = tick
        }
        // The baseline advances only by what was actually sent: deferred
        // entities still differ from the client's state next tick.
        val sentDelta =
            SnapshotDelta(
                fromTick = lastSentSnapshot.tick,
                toTick = tick,
                changed = admitted.sortedBy { it.entityIndex },
                removed = delta.removed,
            )
        lastSentSnapshot = SnapshotCodec.apply(lastSentSnapshot, sentDelta)
        hasBaseline = true
        return ReplicationPlan(
            tick = tick,
            sent = admitted.sortedBy { it.entityIndex },
            deferred = deferred,
            removed = delta.removed,
            payload = payload,
            byteBudget = byteBudgetPerSnapshot,
        )
    }

    private fun encodeDelta(
        tick: Long,
        admitted: List<EntitySnapshot>,
        removed: List<Int>,
    ): ByteArray =
        BinarySnapshotCodec.encodeDelta(
            SnapshotDelta(
                fromTick = lastSentSnapshot.tick,
                toTick = tick,
                changed = admitted,
                removed = removed,
            ),
        )

    /** Estimated encoded size: quantized transform + varints + id delta. */
    public fun estimatedEntityBytes(entity: EntitySnapshot): Int {
        // 16+16+16 quantized position bits + 10 yaw bits = 58 bits, plus
        // health/id varints. 10 bytes is the honest round-up.
        var bytes = 10
        var health = entity.health
        while (health >= 64 || health < -64) {
            bytes++
            health /= 128
        }
        return bytes
    }

    /** Average bytes per snapshot and implied bitrate at [ticksPerSecond]. */
    public fun averageBytesPerSnapshot(): Double = if (snapshotsPlanned == 0L) 0.0 else totalBytesSent.toDouble() / snapshotsPlanned

    public fun kilobitsPerSecond(ticksPerSecond: Double): Double {
        require(ticksPerSecond > 0.0) { "ticksPerSecond must be positive" }
        return averageBytesPerSnapshot() * ticksPerSecond * 8.0 / 1000.0
    }

    public fun report(ticksPerSecond: Double = 20.0): String =
        "replication snapshots=$snapshotsPlanned bytes=$totalBytesSent " +
            "entitiesSent=$totalEntitiesSent deferred=$totalDeferred " +
            "avgBytes=${String.format(java.util.Locale.ROOT, "%.1f", averageBytesPerSnapshot())} " +
            "kbps=${String.format(java.util.Locale.ROOT, "%.1f", kilobitsPerSecond(ticksPerSecond))} " +
            "budget=$byteBudgetPerSnapshot"

    public fun reset() {
        accumulatedPriority.clear()
        lastSentTick.clear()
        lastSentSnapshot = WorldSnapshot(0L, emptyList())
        hasBaseline = false
        snapshotsPlanned = 0L
        totalBytesSent = 0L
        totalEntitiesSent = 0L
        totalDeferred = 0L
    }

    public companion object {
        public const val ESTIMATED_HEADER_BYTES: Int = 6
        public const val ESTIMATED_REMOVED_BYTES: Int = 2
    }
}

/** Divergence between a client replica and authoritative state. */
public data class ReplicaDivergence(
    public val comparedEntities: Int,
    public val missingOnClient: Int,
    public val extraOnClient: Int,
    public val meanPositionError: Float,
    public val maxPositionError: Float,
    public val healthMismatches: Int,
) {
    public val converged: Boolean
        get() =
            missingOnClient == 0 &&
                extraOnClient == 0 &&
                healthMismatches == 0 &&
                maxPositionError <= BinarySnapshotCodec.positionQuantizationError() * 2f

    public fun toLine(): String =
        "divergence compared=$comparedEntities missing=$missingOnClient extra=$extraOnClient " +
            "meanErr=${String.format(java.util.Locale.ROOT, "%.4f", meanPositionError)} " +
            "maxErr=${String.format(java.util.Locale.ROOT, "%.4f", maxPositionError)} " +
            "healthMismatches=$healthMismatches converged=$converged"
}

/**
 * Client-side replica: applies binary full/delta snapshots, keeps the last
 * two states for render interpolation, and measures divergence.
 */
public class ClientReplica {
    private var previous: WorldSnapshot = WorldSnapshot(0L, emptyList())
    private var current: WorldSnapshot = WorldSnapshot(0L, emptyList())

    public var snapshotsApplied: Long = 0L
        private set

    public var bytesReceived: Long = 0L
        private set

    public val tick: Long get() = current.tick

    public fun entities(): List<EntitySnapshot> = current.entities

    public fun entity(entityIndex: Int): EntitySnapshot? = current.entities.firstOrNull { it.entityIndex == entityIndex }

    public fun applyFull(payload: ByteArray) {
        val snapshot = BinarySnapshotCodec.decodeFull(payload)
        previous = current
        current = snapshot
        snapshotsApplied++
        bytesReceived += payload.size
    }

    public fun applyDelta(payload: ByteArray) {
        val delta = BinarySnapshotCodec.decodeDelta(payload)
        require(delta.fromTick == current.tick) {
            "delta base tick ${delta.fromTick} != replica tick ${current.tick} (lost snapshot?)"
        }
        previous = current
        current = SnapshotCodec.apply(current, delta)
        snapshotsApplied++
        bytesReceived += payload.size
    }

    /**
     * Interpolated render position for [entityIndex] at [alpha] between the
     * previous and current snapshots. Entities present in only one snapshot
     * render at that snapshot's position (spawn/despawn snap).
     */
    public fun interpolatedPosition(
        entityIndex: Int,
        alpha: Float,
    ): Vec3? {
        val now = entity(entityIndex)
        val before = previous.entities.firstOrNull { it.entityIndex == entityIndex }
        if (now == null) return before?.position
        if (before == null) return now.position
        val t = alpha.coerceIn(0f, 1f)
        return before.position.lerp(now.position, t)
    }

    /** Interpolated yaw with shortest-arc blending across the wrap. */
    public fun interpolatedYaw(
        entityIndex: Int,
        alpha: Float,
    ): Float? {
        val now = entity(entityIndex) ?: return null
        val before =
            previous.entities.firstOrNull { it.entityIndex == entityIndex }
                ?: return now.yawRadians
        val twoPi = (2.0 * Math.PI).toFloat()
        var delta = (now.yawRadians - before.yawRadians) % twoPi
        if (delta > Math.PI) delta -= twoPi
        if (delta < -Math.PI) delta += twoPi
        return before.yawRadians + delta * alpha.coerceIn(0f, 1f)
    }

    public fun divergenceFrom(authoritative: WorldSnapshot): ReplicaDivergence {
        val mine = current.byIndex()
        val theirs = authoritative.byIndex()
        var compared = 0
        var errorSum = 0f
        var maxError = 0f
        var healthMismatches = 0
        for ((index, serverEntity) in theirs) {
            val clientEntity = mine[index] ?: continue
            compared++
            val error = clientEntity.position.distanceTo(serverEntity.position)
            errorSum += error
            maxError = max(maxError, error)
            if (clientEntity.health != serverEntity.health) healthMismatches++
        }
        return ReplicaDivergence(
            comparedEntities = compared,
            missingOnClient = theirs.keys.count { it !in mine },
            extraOnClient = mine.keys.count { it !in theirs },
            meanPositionError = if (compared == 0) 0f else errorSum / compared,
            maxPositionError = maxError,
            healthMismatches = healthMismatches,
        )
    }

    /** RMS position error, the single-number convergence metric for tests. */
    public fun rmsPositionError(authoritative: WorldSnapshot): Float {
        val mine = current.byIndex()
        var sumSquares = 0f
        var count = 0
        for (serverEntity in authoritative.entities) {
            val clientEntity = mine[serverEntity.entityIndex] ?: continue
            val error = clientEntity.position.distanceTo(serverEntity.position)
            sumSquares += error * error
            count++
        }
        return if (count == 0) 0f else sqrt(sumSquares / count)
    }

    public fun reset() {
        previous = WorldSnapshot(0L, emptyList())
        current = WorldSnapshot(0L, emptyList())
        snapshotsApplied = 0L
        bytesReceived = 0L
    }
}

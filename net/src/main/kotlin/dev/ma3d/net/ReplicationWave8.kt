package dev.ma3d.net

import dev.ma3d.core.DetByteReader
import dev.ma3d.core.DetByteWriter
import dev.ma3d.core.DetInputFrame
import dev.ma3d.math.DetHash64
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedVec3
import dev.ma3d.math.Quantizer

// Wave 8 depth: replication + rollback + dedicated server, the netcode
// layer above transport. Design rules from the vision: single-player and
// multiplayer are both first-class, the server is self-hostable and
// headless, determinism is guaranteed — so state is Fixed32, snapshots are
// delta-encoded against acked baselines, and every client input is a
// DetInputFrame the replay system can record verbatim.

/** Replicated entity state: the unit of snapshot delta encoding. */
public data class ReplicatedEntity(
    public val entityId: Int,
    public val position: FixedVec3,
    public val velocity: FixedVec3 = FixedVec3.ZERO,
    public val yaw: Fixed32 = Fixed32.ZERO,
    public val health: Fixed32 = Fixed32.ONE,
    public val stateFlags: Int = 0,
    public val ownerId: Int = -1,
) {
    public fun hash64(): Long {
        val hash = DetHash64()
        hash.mixInt(0, entityId)
        hash.mixVec3(1, position)
        hash.mixVec3(4, velocity)
        hash.mixFixed(7, yaw)
        hash.mixFixed(8, health)
        hash.mixInt(9, stateFlags)
        hash.mixInt(10, ownerId)
        return hash.value
    }
}

/** Full world snapshot at one server tick. */
public class DetWorldSnapshot(
    public val tick: Long,
    entities: List<ReplicatedEntity>,
) {
    public val entities: List<ReplicatedEntity> = entities.sortedBy { it.entityId }
    private val byId: Map<Int, ReplicatedEntity> = this.entities.associateBy { it.entityId }

    public fun entity(id: Int): ReplicatedEntity? = byId[id]

    public fun hash64(): Long {
        val hash = DetHash64().mix(0, tick)
        for (entity in entities) hash.mix(1, entity.hash64())
        return hash.value
    }
}

/**
 * Delta snapshot codec: entities are diffed against the client's acked
 * baseline; unchanged entities cost nothing, moved entities send quantized
 * position deltas, spawns/despawns are explicit. A field-mask byte per
 * changed entity keeps small updates (health only) tiny.
 */
public object SnapshotDeltaCodec {
    private const val FIELD_POSITION: Int = 1
    private const val FIELD_VELOCITY: Int = 2
    private const val FIELD_YAW: Int = 4
    private const val FIELD_HEALTH: Int = 8
    private const val FIELD_FLAGS: Int = 16
    private const val FIELD_OWNER: Int = 32

    public data class Encoded(
        public val bytes: ByteArray,
        public val changedEntities: Int,
        public val spawnedEntities: Int,
        public val despawnedEntities: Int,
    ) {
        public val sizeBytes: Int get() = bytes.size
    }

    public fun encode(
        baseline: DetWorldSnapshot?,
        current: DetWorldSnapshot,
    ): Encoded {
        val writer = DetByteWriter()
        writer.writeVarLong(current.tick)
        writer.writeVarLong(baseline?.tick ?: -1L)
        val baselineById = baseline?.entities?.associateBy { it.entityId } ?: emptyMap()
        val currentIds = current.entities.map { it.entityId }.toSet()

        val despawned = baselineById.keys.filter { it !in currentIds }.sorted()
        writer.writeVarInt(despawned.size)
        var lastId = 0
        for (id in despawned) {
            writer.writeVarInt(id - lastId)
            lastId = id
        }

        val changed = mutableListOf<Pair<ReplicatedEntity, Int>>()
        var spawned = 0
        for (entity in current.entities) {
            val previous = baselineById[entity.entityId]
            if (previous == null) {
                changed.add(entity to 0xFF)
                spawned++
            } else {
                val mask = fieldMask(previous, entity)
                if (mask != 0) changed.add(entity to mask)
            }
        }
        writer.writeVarInt(changed.size)
        lastId = 0
        for ((entity, mask) in changed) {
            writer.writeVarInt(entity.entityId - lastId)
            lastId = entity.entityId
            writer.writeByte(mask)
            val previous = baselineById[entity.entityId]
            if (mask and FIELD_POSITION != 0) {
                writeVec3Delta(writer, entity.position, previous?.position)
            }
            if (mask and FIELD_VELOCITY != 0) {
                writeVec3Delta(writer, entity.velocity, previous?.velocity)
            }
            if (mask and FIELD_YAW != 0) {
                writer.writeVarInt(entity.yaw.raw - (previous?.yaw?.raw ?: 0))
            }
            if (mask and FIELD_HEALTH != 0) writer.writeInt(entity.health.raw)
            if (mask and FIELD_FLAGS != 0) writer.writeVarInt(entity.stateFlags)
            if (mask and FIELD_OWNER != 0) writer.writeVarInt(entity.ownerId)
        }
        return Encoded(writer.toByteArray(), changed.size, spawned, despawned.size)
    }

    private fun fieldMask(
        previous: ReplicatedEntity,
        current: ReplicatedEntity,
    ): Int {
        var mask = 0
        if (previous.position != current.position) mask = mask or FIELD_POSITION
        if (previous.velocity != current.velocity) mask = mask or FIELD_VELOCITY
        if (previous.yaw != current.yaw) mask = mask or FIELD_YAW
        if (previous.health != current.health) mask = mask or FIELD_HEALTH
        if (previous.stateFlags != current.stateFlags) mask = mask or FIELD_FLAGS
        if (previous.ownerId != current.ownerId) mask = mask or FIELD_OWNER
        return mask
    }

    private fun writeVec3Delta(
        writer: DetByteWriter,
        value: FixedVec3,
        baseline: FixedVec3?,
    ) {
        writer.writeVarInt(value.x.raw - (baseline?.x?.raw ?: 0))
        writer.writeVarInt(value.y.raw - (baseline?.y?.raw ?: 0))
        writer.writeVarInt(value.z.raw - (baseline?.z?.raw ?: 0))
    }

    private fun readVec3Delta(
        reader: DetByteReader,
        baseline: FixedVec3?,
    ): FixedVec3 =
        FixedVec3(
            Fixed32((baseline?.x?.raw ?: 0) + reader.readVarInt()),
            Fixed32((baseline?.y?.raw ?: 0) + reader.readVarInt()),
            Fixed32((baseline?.z?.raw ?: 0) + reader.readVarInt()),
        )

    /** Applies a delta to [baseline]; baseline tick must match the header. */
    public fun decode(
        baseline: DetWorldSnapshot?,
        bytes: ByteArray,
    ): DetWorldSnapshot {
        val reader = DetByteReader(bytes)
        val tick = reader.readVarLong()
        val baselineTick = reader.readVarLong()
        require(baselineTick == (baseline?.tick ?: -1L)) {
            "delta baseline mismatch: packet wants $baselineTick, have ${baseline?.tick}"
        }
        val entities = sortedMapOf<Int, ReplicatedEntity>()
        baseline?.entities?.forEach { entities[it.entityId] = it }
        val despawnCount = reader.readVarInt()
        var lastId = 0
        repeat(despawnCount) {
            lastId += reader.readVarInt()
            entities.remove(lastId)
        }
        val changedCount = reader.readVarInt()
        lastId = 0
        repeat(changedCount) {
            lastId += reader.readVarInt()
            val entityId = lastId
            val mask = reader.readByte()
            val previous = entities[entityId]
            var entity =
                previous ?: ReplicatedEntity(entityId, FixedVec3.ZERO)
            if (mask and FIELD_POSITION != 0) {
                entity = entity.copy(position = readVec3Delta(reader, previous?.position))
            }
            if (mask and FIELD_VELOCITY != 0) {
                entity = entity.copy(velocity = readVec3Delta(reader, previous?.velocity))
            }
            if (mask and FIELD_YAW != 0) {
                entity =
                    entity.copy(
                        yaw = Fixed32((previous?.yaw?.raw ?: 0) + reader.readVarInt()),
                    )
            }
            if (mask and FIELD_HEALTH != 0) {
                entity = entity.copy(health = Fixed32(reader.readInt()))
            }
            if (mask and FIELD_FLAGS != 0) {
                entity = entity.copy(stateFlags = reader.readVarInt())
            }
            if (mask and FIELD_OWNER != 0) {
                entity = entity.copy(ownerId = reader.readVarInt())
            }
            entities[entityId] = entity
        }
        return DetWorldSnapshot(tick, entities.values.toList())
    }
}

/**
 * Interest management: each client receives entities inside its relevance
 * radius (plus owned entities always), sorted by priority so a bandwidth
 * budget truncates the least relevant first. Hysteresis prevents entities
 * flickering at the boundary.
 */
public class InterestManager(
    public val enterRadius: Fixed32,
    public val exitRadius: Fixed32,
    public val maxEntitiesPerClient: Int = 256,
) {
    init {
        require(exitRadius >= enterRadius) { "exit radius must be >= enter radius" }
        require(maxEntitiesPerClient > 0) { "maxEntitiesPerClient must be > 0" }
    }

    private val relevantByClient = mutableMapOf<Int, MutableSet<Int>>()

    public fun update(
        clientId: Int,
        clientPosition: FixedVec3,
        entities: List<ReplicatedEntity>,
    ): InterestResult {
        val relevant = relevantByClient.getOrPut(clientId) { mutableSetOf() }
        val entered = mutableListOf<Int>()
        val exited = mutableListOf<Int>()
        val scored = mutableListOf<Pair<ReplicatedEntity, Fixed32>>()
        for (entity in entities) {
            val distance = entity.position.distanceTo(clientPosition)
            val owned = entity.ownerId == clientId
            val wasRelevant = entity.entityId in relevant
            val isRelevant =
                owned ||
                    distance <= enterRadius ||
                    (wasRelevant && distance <= exitRadius)
            if (isRelevant && !wasRelevant) {
                relevant.add(entity.entityId)
                entered.add(entity.entityId)
            } else if (!isRelevant && wasRelevant) {
                relevant.remove(entity.entityId)
                exited.add(entity.entityId)
            }
            if (isRelevant) scored.add(entity to distance)
        }
        val aliveIds = entities.map { it.entityId }.toSet()
        val stale = relevant.filter { it !in aliveIds }
        relevant.removeAll(stale.toSet())
        exited.addAll(stale)
        // Owned first, then nearest; id tie-break keeps it deterministic.
        val ordered =
            scored
                .sortedWith(
                    compareBy(
                        { if (it.first.ownerId == clientId) 0 else 1 },
                        { it.second.raw },
                        { it.first.entityId },
                    ),
                ).take(maxEntitiesPerClient)
                .map { it.first }
        return InterestResult(ordered, entered.sorted(), exited.sorted())
    }

    public fun relevantCount(clientId: Int): Int = relevantByClient[clientId]?.size ?: 0

    public fun forgetClient(clientId: Int) {
        relevantByClient.remove(clientId)
    }

    public data class InterestResult(
        public val entities: List<ReplicatedEntity>,
        public val entered: List<Int>,
        public val exited: List<Int>,
    )
}

/**
 * Jitter buffer for snapshot interpolation: holds timestamped snapshots,
 * renders at (now - delay), interpolates positions/yaw between the two
 * bracketing snapshots and extrapolates briefly when starved.
 */
public class DetSnapshotInterpolator(
    public val interpolationDelayTicks: Long = 2L,
    public val maxExtrapolationTicks: Long = 4L,
) {
    private val snapshots = ArrayDeque<DetWorldSnapshot>()

    public val bufferedCount: Int get() = snapshots.size
    public val newestTick: Long? get() = snapshots.lastOrNull()?.tick

    public fun push(snapshot: DetWorldSnapshot) {
        val last = snapshots.lastOrNull()
        if (last != null && snapshot.tick <= last.tick) return
        snapshots.addLast(snapshot)
        while (snapshots.size > 64) snapshots.removeFirst()
    }

    /** Interpolated entities for render tick [renderTick] (fractional ok). */
    public fun sample(renderTick: Fixed32): List<ReplicatedEntity> {
        if (snapshots.isEmpty()) return emptyList()
        val target = renderTick - Fixed32.ofInt(interpolationDelayTicks.toInt())
        val first = snapshots.first()
        val last = snapshots.last()
        if (target <= Fixed32.ofInt(first.tick.toInt())) return first.entities
        if (target >= Fixed32.ofInt(last.tick.toInt())) {
            return extrapolate(last, target - Fixed32.ofInt(last.tick.toInt()))
        }
        var lower = first
        var upper = last
        for (index in 0 until snapshots.size - 1) {
            val a = snapshots[index]
            val b = snapshots[index + 1]
            if (target >= Fixed32.ofInt(a.tick.toInt()) &&
                target <= Fixed32.ofInt(b.tick.toInt())
            ) {
                lower = a
                upper = b
                break
            }
        }
        val span = Fixed32.ofInt((upper.tick - lower.tick).toInt())
        val t =
            if (span.raw == 0) {
                Fixed32.ZERO
            } else {
                (target - Fixed32.ofInt(lower.tick.toInt())) / span
            }
        return lower.entities.map { entity ->
            val next = upper.entity(entity.entityId)
            if (next == null) {
                entity
            } else {
                entity.copy(
                    position = entity.position.lerp(next.position, t),
                    velocity = entity.velocity.lerp(next.velocity, t),
                    yaw = lerpAngle(entity.yaw, next.yaw, t),
                    health = next.health,
                    stateFlags = next.stateFlags,
                )
            }
        }
    }

    private fun extrapolate(
        snapshot: DetWorldSnapshot,
        ticksAhead: Fixed32,
    ): List<ReplicatedEntity> {
        val clamped =
            ticksAhead.coerceIn(Fixed32.ZERO, Fixed32.ofInt(maxExtrapolationTicks.toInt()))
        // Velocity is per-second; caller uses 60 Hz ticks by convention here.
        val seconds = clamped / Fixed32.ofInt(60)
        return snapshot.entities.map { entity ->
            entity.copy(position = entity.position + entity.velocity * seconds)
        }
    }

    private fun lerpAngle(
        a: Fixed32,
        b: Fixed32,
        t: Fixed32,
    ): Fixed32 {
        val delta =
            dev.ma3d.math.FixedTrig
                .wrapAngle(b - a)
        return dev.ma3d.math.FixedTrig
            .wrapAngle(a + delta * t)
    }

    public fun clear() {
        snapshots.clear()
    }
}

/**
 * Lag-compensation rewind: the server keeps a short history of snapshots;
 * a hitscan query from a client is tested against the world as that client
 * saw it (bounded by [maxRewindTicks] so it cannot be abused).
 */
public class LagCompensationHistory(
    public val capacityTicks: Int = 64,
    public val maxRewindTicks: Long = 16L,
) {
    private val history = ArrayDeque<DetWorldSnapshot>()

    public val size: Int get() = history.size

    public fun record(snapshot: DetWorldSnapshot) {
        val last = history.lastOrNull()
        if (last != null && snapshot.tick <= last.tick) return
        history.addLast(snapshot)
        while (history.size > capacityTicks) history.removeFirst()
    }

    /** Snapshot at or before [tick], clamped to the rewind window. */
    public fun snapshotAt(
        tick: Long,
        currentTick: Long,
    ): DetWorldSnapshot? {
        val clampedTick = tick.coerceAtLeast(currentTick - maxRewindTicks)
        return history.lastOrNull { it.tick <= clampedTick } ?: history.firstOrNull()
    }

    /**
     * Tests a ray against entity spheres in the rewound world. Returns the
     * nearest hit entity id and distance, or null.
     */
    public fun raycastRewound(
        clientTick: Long,
        currentTick: Long,
        origin: FixedVec3,
        direction: FixedVec3,
        maxDistance: Fixed32,
        entityRadius: Fixed32 = Fixed32.HALF,
        ignoreEntityId: Int = -1,
    ): Pair<Int, Fixed32>? {
        val snapshot = snapshotAt(clientTick, currentTick) ?: return null
        val dir = direction.normalizedOrZero()
        if (dir.lengthSquared().raw == 0) return null
        var best: Pair<Int, Fixed32>? = null
        for (entity in snapshot.entities) {
            if (entity.entityId == ignoreEntityId) continue
            val toCenter = entity.position - origin
            val projection = toCenter.dot(dir)
            if (projection.raw < 0 || projection > maxDistance) continue
            val distanceSquared = toCenter.lengthSquared() - projection * projection
            if (distanceSquared > entityRadius * entityRadius) continue
            val current = best
            if (current == null || projection < current.second) {
                best = entity.entityId to projection
            }
        }
        return best
    }
}

/** Per-client replication state on the server: baseline + ack tracking. */
public class ClientReplicationState(
    public val clientId: Int,
) {
    public var lastAckedSnapshot: DetWorldSnapshot? = null
        private set
    public var lastSentTick: Long = -1L
        private set
    public var bytesSent: Long = 0L
        private set
    public var packetsSent: Long = 0L
        private set
    private val sentSnapshots = mutableMapOf<Long, DetWorldSnapshot>()

    /** Encodes [snapshot] against the acked baseline and remembers it. */
    public fun encodeFor(snapshot: DetWorldSnapshot): SnapshotDeltaCodec.Encoded {
        val encoded = SnapshotDeltaCodec.encode(lastAckedSnapshot, snapshot)
        sentSnapshots[snapshot.tick] = snapshot
        // Keep only recent unacked snapshots; older ones can never ack.
        val cutoff = snapshot.tick - 128L
        sentSnapshots.keys.removeAll { it < cutoff }
        lastSentTick = snapshot.tick
        bytesSent += encoded.sizeBytes
        packetsSent++
        return encoded
    }

    /** Client acked [tick]: it becomes the new delta baseline. */
    public fun onAck(tick: Long): Boolean {
        val snapshot = sentSnapshots[tick] ?: return false
        val current = lastAckedSnapshot
        if (current != null && tick <= current.tick) return false
        lastAckedSnapshot = snapshot
        sentSnapshots.keys.removeAll { it <= tick }
        return true
    }

    public val unackedCount: Int get() = sentSnapshots.size

    public fun averagePacketBytes(): Double = if (packetsSent == 0L) 0.0 else bytesSent.toDouble() / packetsSent.toDouble()
}

/**
 * Headless dedicated server core: fixed-tick simulation loop decoupled
 * from transport. Clients submit inputs, the server steps the game
 * (injected), replicates interest-filtered delta snapshots and records a
 * replay. Self-hostable: no rendering, no platform services.
 */
public class DedicatedServerCore(
    public val ticksPerSecond: Int = 60,
    public val interest: InterestManager =
        InterestManager(Fixed32.ofInt(60), Fixed32.ofInt(75)),
    private val stepGame: (tick: Long, inputs: List<DetInputFrame>) -> List<ReplicatedEntity>,
    private val stateHash: () -> Long,
) {
    private val clients = sortedMapOf<Int, ClientReplicationState>()
    private val clientPositions = mutableMapOf<Int, FixedVec3>()
    private val pendingInputs = mutableMapOf<Pair<Long, Int>, DetInputFrame>()
    private val lastInputByClient = mutableMapOf<Int, DetInputFrame>()

    public var tick: Long = 0L
        private set
    public var inputsApplied: Long = 0L
        private set
    public var inputsPredicted: Long = 0L
        private set

    public val clientCount: Int get() = clients.size

    public fun connect(clientId: Int): ClientReplicationState = clients.getOrPut(clientId) { ClientReplicationState(clientId) }

    public fun disconnect(clientId: Int) {
        clients.remove(clientId)
        clientPositions.remove(clientId)
        lastInputByClient.remove(clientId)
        interest.forgetClient(clientId)
        pendingInputs.keys.removeAll { it.second == clientId }
    }

    public fun submitInput(frame: DetInputFrame) {
        if (frame.playerId !in clients) connect(frame.playerId)
        pendingInputs[frame.tick to frame.playerId] = frame
    }

    public fun setClientPosition(
        clientId: Int,
        position: FixedVec3,
    ) {
        clientPositions[clientId] = position
    }

    public fun onAck(
        clientId: Int,
        tick: Long,
    ): Boolean = clients[clientId]?.onAck(tick) ?: false

    /**
     * Advances one tick. Missing client inputs are predicted by repetition
     * (and counted) so one slow client never stalls the server.
     * Returns per-client encoded snapshots ready for transport.
     */
    public fun step(): Map<Int, SnapshotDeltaCodec.Encoded> {
        val inputs = mutableListOf<DetInputFrame>()
        for (clientId in clients.keys) {
            val frame = pendingInputs.remove(tick to clientId)
            if (frame != null) {
                inputs.add(frame)
                lastInputByClient[clientId] = frame
                inputsApplied++
            } else {
                val last = lastInputByClient[clientId]
                inputs.add(
                    if (last == null) {
                        DetInputFrame.neutral(tick, clientId)
                    } else {
                        DetInputFrame.predicted(last, tick)
                    },
                )
                inputsPredicted++
            }
        }
        val entities = stepGame(tick, inputs.sortedBy { it.playerId })
        val fullSnapshot = DetWorldSnapshot(tick, entities)
        val packets = mutableMapOf<Int, SnapshotDeltaCodec.Encoded>()
        for ((clientId, state) in clients) {
            val position = clientPositions[clientId] ?: FixedVec3.ZERO
            val relevant = interest.update(clientId, position, entities).entities
            val clientSnapshot = DetWorldSnapshot(tick, relevant)
            packets[clientId] = state.encodeFor(clientSnapshot)
        }
        lastFullSnapshot = fullSnapshot
        tick++
        return packets
    }

    public var lastFullSnapshot: DetWorldSnapshot? = null
        private set

    public fun currentStateHash(): Long = stateHash()

    public fun clientState(clientId: Int): ClientReplicationState? = clients[clientId]
}

/** Bandwidth budgeter: token bucket per client, deterministic refill. */
public class BandwidthBudget(
    public val bytesPerSecond: Int,
    public val burstBytes: Int = bytesPerSecond / 4,
) {
    init {
        require(bytesPerSecond > 0) { "bytesPerSecond must be > 0" }
    }

    private var tokens: Double = burstBytes.toDouble()
    public var bytesDropped: Long = 0L
        private set
    public var packetsDropped: Long = 0L
        private set

    public fun refill(elapsedSeconds: Double) {
        tokens = minOf(burstBytes.toDouble(), tokens + bytesPerSecond * elapsedSeconds)
    }

    /** True if [bytes] fits the budget (and consumes it). */
    public fun tryConsume(bytes: Int): Boolean {
        if (bytes <= tokens) {
            tokens -= bytes
            return true
        }
        bytesDropped += bytes
        packetsDropped++
        return false
    }

    public val availableBytes: Int get() = tokens.toInt()

    /** Snapshot rate that fits [averagePacketBytes] in this budget. */
    public fun maxSnapshotsPerSecond(averagePacketBytes: Int): Int {
        require(averagePacketBytes > 0) { "packet size must be > 0" }
        return bytesPerSecond / averagePacketBytes
    }
}

/** Quantized position wire helper (smallest-three style economy). */
public object PositionQuantizer {
    private val axis = Quantizer.positionAxis(512.0, 18)

    public fun encode(position: FixedVec3): LongArray =
        longArrayOf(
            axis.encode(position.x.toDouble()),
            axis.encode(position.y.toDouble()),
            axis.encode(position.z.toDouble()),
        )

    public fun decode(codes: LongArray): FixedVec3 {
        require(codes.size == 3) { "position needs 3 codes" }
        return FixedVec3.of(
            axis.decode(codes[0]),
            axis.decode(codes[1]),
            axis.decode(codes[2]),
        )
    }

    public val maxErrorMeters: Double get() = axis.maxError
}

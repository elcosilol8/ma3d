package dev.ma3d.net

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Replication depth for dedicated-server and P2P play: quantised delta
// encoding against acked baselines, Quake-style priority accumulation so
// starved entities eventually win bandwidth, interest relevancy with
// hysteresis, per-client token buckets, host-migration scoring for P2P
// lobbies, NAT behaviour classification from STUN observations and a
// hash-chained replay journal. Pure deterministic logic: no sockets, no
// wall clock, no telemetry. Callers feed ticks and datagrams in.

/** Quantisation grid for one replicated float field. */
public data class QuantGrid(
    public val min: Double,
    public val max: Double,
    public val bits: Int,
) {
    init {
        require(max > min) { "max must be > min" }
        require(bits in 1..24) { "bits must be in 1..24" }
    }

    public val levels: Int
        get() = (1 shl bits) - 1

    public val step: Double
        get() = (max - min) / levels

    public fun encode(value: Double): Int {
        val clamped = value.coerceIn(min, max)
        return ((clamped - min) / step + 0.5).toInt().coerceIn(0, levels)
    }

    public fun decode(code: Int): Double = min + code.coerceIn(0, levels) * step

    /** Worst-case absolute error introduced by the grid. */
    public fun maxError(): Double = step / 2.0

    public companion object {
        /** World position axis: +/-512 m at 18 bits is about 4 mm steps. */
        public fun positionAxis(): QuantGrid = QuantGrid(-512.0, 512.0, 18)

        /** Unit-interval field (health fraction, charge) at 10 bits. */
        public fun unitInterval(): QuantGrid = QuantGrid(0.0, 1.0, 10)

        /** Angle in radians wrapped to [-pi, pi] at 12 bits. */
        public fun angle(): QuantGrid = QuantGrid(-kotlin.math.PI, kotlin.math.PI, 12)
    }
}

/** One field of a replicated entity schema. */
public data class ReplicatedField(
    public val name: String,
    public val grid: QuantGrid,
    public val priorityWeight: Double = 1.0,
) {
    init {
        require(name.isNotBlank()) { "name must not be blank" }
        require(priorityWeight > 0.0) { "priorityWeight must be > 0" }
    }
}

/** Encoded delta for one entity against a baseline snapshot. */
public data class EntityDelta(
    public val entityId: Int,
    public val baselineTick: Long,
    public val changedMask: Long,
    public val codes: IntArray,
) {
    public val changedFields: Int
        get() = changedMask.countOneBits()

    /** Approximate wire size: header plus packed codes of changed fields. */
    public fun wireBytes(schema: List<ReplicatedField>): Int {
        var bits = 0
        for (index in schema.indices) {
            if (changedMask and (1L shl index) != 0L) bits += schema[index].grid.bits
        }
        return 8 + (bits + 7) / 8
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is EntityDelta) return false
        return entityId == other.entityId &&
            baselineTick == other.baselineTick &&
            changedMask == other.changedMask &&
            codes.contentEquals(other.codes)
    }

    override fun hashCode(): Int {
        var result = entityId
        result = 31 * result + baselineTick.hashCode()
        result = 31 * result + changedMask.hashCode()
        result = 31 * result + codes.contentHashCode()
        return result
    }
}

/**
 * Delta codec over a fixed schema (at most 64 fields so the change mask
 * fits a Long). Encoding compares quantised codes, not raw floats, so a
 * value jittering inside one grid step costs zero bytes.
 */
public class DeltaEntityCodec(
    public val schema: List<ReplicatedField>,
) {
    init {
        require(schema.isNotEmpty() && schema.size <= 64) { "schema must have 1..64 fields" }
        require(schema.map { it.name }.toSet().size == schema.size) { "field names must be unique" }
    }

    public fun quantise(values: DoubleArray): IntArray {
        require(values.size == schema.size) { "values size must match schema" }
        return IntArray(schema.size) { schema[it].grid.encode(values[it]) }
    }

    public fun dequantise(codes: IntArray): DoubleArray {
        require(codes.size == schema.size) { "codes size must match schema" }
        return DoubleArray(schema.size) { schema[it].grid.decode(codes[it]) }
    }

    public fun encodeDelta(
        entityId: Int,
        baselineTick: Long,
        baselineCodes: IntArray,
        currentValues: DoubleArray,
    ): EntityDelta {
        require(baselineCodes.size == schema.size) { "baseline size must match schema" }
        val currentCodes = quantise(currentValues)
        var mask = 0L
        val changed = ArrayList<Int>()
        for (index in schema.indices) {
            if (currentCodes[index] != baselineCodes[index]) {
                mask = mask or (1L shl index)
                changed += currentCodes[index]
            }
        }
        return EntityDelta(entityId, baselineTick, mask, changed.toIntArray())
    }

    /** Applies [delta] over [baselineCodes], returning fresh codes. */
    public fun applyDelta(
        baselineCodes: IntArray,
        delta: EntityDelta,
    ): IntArray {
        require(baselineCodes.size == schema.size) { "baseline size must match schema" }
        require(delta.changedFields == delta.codes.size) { "delta codes do not match its mask" }
        val result = baselineCodes.copyOf()
        var cursor = 0
        for (index in schema.indices) {
            if (delta.changedMask and (1L shl index) != 0L) {
                result[index] = delta.codes[cursor]
                cursor++
            }
        }
        return result
    }

    /** Full-state codes for a spawn or a baseline resync. */
    public fun encodeFull(
        entityId: Int,
        tick: Long,
        values: DoubleArray,
    ): EntityDelta {
        val codes = quantise(values)
        val mask = if (schema.size == 64) -1L else (1L shl schema.size) - 1L
        return EntityDelta(entityId, tick, mask, codes)
    }
}

/**
 * Ring of recently sent snapshots per client so deltas can be encoded
 * against the newest baseline the client actually acked. When the acked
 * tick has fallen out of the ring the caller must send a full state.
 */
public class BaselineRing(
    public val capacity: Int = 64,
) {
    private val snapshots = LinkedHashMap<Long, Map<Int, IntArray>>()

    public var latestAckedTick: Long = -1L
        private set

    init {
        require(capacity >= 4) { "capacity must be >= 4" }
    }

    public fun store(
        tick: Long,
        entityCodes: Map<Int, IntArray>,
    ) {
        snapshots[tick] = entityCodes.mapValues { it.value.copyOf() }
        while (snapshots.size > capacity) {
            snapshots.remove(snapshots.keys.first())
        }
    }

    /** Records an ack; returns false for stale or unknown ticks. */
    public fun acknowledge(tick: Long): Boolean {
        if (tick <= latestAckedTick) return false
        if (!snapshots.containsKey(tick)) return false
        latestAckedTick = tick
        return true
    }

    public fun ackedBaseline(): Map<Int, IntArray>? = snapshots[latestAckedTick]

    public fun baselineFor(tick: Long): Map<Int, IntArray>? = snapshots[tick]

    public fun needsFullResync(): Boolean = latestAckedTick < 0L || !snapshots.containsKey(latestAckedTick)

    public val storedTicks: Int
        get() = snapshots.size

    public fun clear() {
        snapshots.clear()
        latestAckedTick = -1L
    }
}

/** Scheduling state for one entity competing for snapshot bandwidth. */
public data class PriorityCandidate(
    public val entityId: Int,
    public val distanceMeters: Double,
    public val importance: Double = 1.0,
    public val changedBytes: Int = 16,
    public val lastSentTick: Long = -1L,
) {
    init {
        require(distanceMeters >= 0.0) { "distanceMeters must be >= 0" }
        require(importance > 0.0) { "importance must be > 0" }
        require(changedBytes > 0) { "changedBytes must be > 0" }
    }
}

/**
 * Priority accumulator in the style of classic arena shooters: every tick
 * an unsent entity banks priority proportional to importance and inverse
 * distance; the scheduler spends a byte budget on the richest entities
 * and zeroes their accounts. Starvation is impossible because banking is
 * unbounded while spending resets only the winners.
 */
public class PriorityAccumulator(
    public val referenceDistanceMeters: Double = 32.0,
) {
    private val banked = HashMap<Int, Double>()
    private val lastSent = HashMap<Int, Long>()

    init {
        require(referenceDistanceMeters > 0.0) { "referenceDistanceMeters must be > 0" }
    }

    public fun bankedPriority(entityId: Int): Double = banked[entityId] ?: 0.0

    public fun lastSentTick(entityId: Int): Long = lastSent[entityId] ?: -1L

    private fun accrual(candidate: PriorityCandidate): Double {
        val distanceFactor = referenceDistanceMeters / (referenceDistanceMeters + candidate.distanceMeters)
        return candidate.importance * distanceFactor
    }

    /**
     * Banks one tick for every candidate, then picks winners under
     * [byteBudget]. Always sends at least the single richest entity even
     * if it alone exceeds the budget, so progress never stalls.
     */
    public fun schedule(
        tick: Long,
        candidates: List<PriorityCandidate>,
        byteBudget: Int,
    ): List<Int> {
        require(byteBudget > 0) { "byteBudget must be > 0" }
        for (candidate in candidates) {
            banked[candidate.entityId] = bankedPriority(candidate.entityId) + accrual(candidate)
        }
        val ordered =
            candidates.sortedWith(
                compareByDescending<PriorityCandidate> { bankedPriority(it.entityId) }
                    .thenBy { it.entityId },
            )
        val chosen = ArrayList<Int>()
        var spent = 0
        for (candidate in ordered) {
            if (chosen.isNotEmpty() && spent + candidate.changedBytes > byteBudget) continue
            chosen += candidate.entityId
            spent += candidate.changedBytes
            banked[candidate.entityId] = 0.0
            lastSent[candidate.entityId] = tick
            if (spent >= byteBudget) break
        }
        return chosen
    }

    public fun forget(entityId: Int) {
        banked.remove(entityId)
        lastSent.remove(entityId)
    }

    public fun trackedEntities(): Int = banked.size
}

/** Relevancy verdict for one entity relative to one client. */
public enum class Relevancy { RELEVANT, MARGINAL, IRRELEVANT }

/**
 * Interest relevancy with hysteresis: an entity becomes relevant inside
 * [enterRadiusMeters] and only drops out beyond [exitRadiusMeters], so
 * entities hovering at the boundary do not flap spawn/despawn every tick.
 * Owners and explicitly flagged entities are always relevant.
 */
public class InterestRelevancy(
    public val enterRadiusMeters: Double = 96.0,
    public val exitRadiusMeters: Double = 128.0,
) {
    private val relevant = HashSet<Int>()

    init {
        require(enterRadiusMeters > 0.0) { "enterRadiusMeters must be > 0" }
        require(exitRadiusMeters > enterRadiusMeters) { "exit radius must exceed enter radius" }
    }

    public fun evaluate(
        entityId: Int,
        distanceMeters: Double,
        alwaysRelevant: Boolean = false,
    ): Relevancy {
        if (alwaysRelevant) {
            relevant += entityId
            return Relevancy.RELEVANT
        }
        val wasRelevant = entityId in relevant
        return when {
            distanceMeters <= enterRadiusMeters -> {
                relevant += entityId
                Relevancy.RELEVANT
            }
            wasRelevant && distanceMeters <= exitRadiusMeters -> Relevancy.MARGINAL
            else -> {
                relevant.remove(entityId)
                Relevancy.IRRELEVANT
            }
        }
    }

    public fun isRelevant(entityId: Int): Boolean = entityId in relevant

    public fun relevantCount(): Int = relevant.size

    public fun forget(entityId: Int) {
        relevant.remove(entityId)
    }

    public fun clear() {
        relevant.clear()
    }
}

/**
 * Per-client bandwidth token bucket. Tokens refill at [bytesPerSecond]
 * up to [burstBytes]; a snapshot that does not fit is deferred, never
 * partially sent, which keeps datagrams atomic.
 */
public class BandwidthTokenBucket(
    public val bytesPerSecond: Double,
    public val burstBytes: Int,
) {
    private var tokens: Double = burstBytes.toDouble()
    private var lastRefillTick: Long = -1L

    public var totalSentBytes: Long = 0L
        private set
    public var totalDeferred: Long = 0L
        private set

    init {
        require(bytesPerSecond > 0.0) { "bytesPerSecond must be > 0" }
        require(burstBytes > 0) { "burstBytes must be > 0" }
    }

    public fun availableBytes(
        tick: Long,
        ticksPerSecond: Int,
    ): Int {
        refill(tick, ticksPerSecond)
        return tokens.toInt()
    }

    private fun refill(
        tick: Long,
        ticksPerSecond: Int,
    ) {
        require(ticksPerSecond > 0) { "ticksPerSecond must be > 0" }
        if (lastRefillTick < 0L) {
            lastRefillTick = tick
            return
        }
        if (tick <= lastRefillTick) return
        val elapsedSeconds = (tick - lastRefillTick).toDouble() / ticksPerSecond
        tokens = min(burstBytes.toDouble(), tokens + elapsedSeconds * bytesPerSecond)
        lastRefillTick = tick
    }

    public fun tryConsume(
        tick: Long,
        ticksPerSecond: Int,
        bytes: Int,
    ): Boolean {
        require(bytes > 0) { "bytes must be > 0" }
        refill(tick, ticksPerSecond)
        if (bytes > tokens) {
            totalDeferred++
            return false
        }
        tokens -= bytes
        totalSentBytes += bytes
        return true
    }

    /** Ticks until [bytes] fits, or 0 when it fits now. */
    public fun ticksUntilAffordable(
        tick: Long,
        ticksPerSecond: Int,
        bytes: Int,
    ): Long {
        refill(tick, ticksPerSecond)
        if (bytes <= tokens) return 0L
        val missing = bytes - tokens
        return ceil(missing / bytesPerSecond * ticksPerSecond).toLong()
    }
}

/** Inputs a dedicated server has buffered for one client. */
public data class BufferedInput(
    public val clientId: Int,
    public val tick: Long,
    public val moveX: Double,
    public val moveY: Double,
    public val buttons: Int,
    public val receivedAtTick: Long,
)

/**
 * Server-side input jitter buffer: clients send inputs ahead of the
 * server tick; the buffer releases exactly one input per tick per client,
 * repeating the last input on underrun (and counting it) instead of
 * stalling the simulation. Duplicate and far-future inputs are rejected.
 */
public class ServerInputJitterBuffer(
    public val maxAheadTicks: Long = 12L,
) {
    private val pending = HashMap<Int, ArrayDeque<BufferedInput>>()
    private val lastReleased = HashMap<Int, BufferedInput>()

    public var underruns: Long = 0L
        private set
    public var rejected: Long = 0L
        private set

    init {
        require(maxAheadTicks > 0) { "maxAheadTicks must be > 0" }
    }

    public fun offer(
        input: BufferedInput,
        serverTick: Long,
    ): Boolean {
        if (input.tick > serverTick + maxAheadTicks) {
            rejected++
            return false
        }
        val queue = pending.getOrPut(input.clientId) { ArrayDeque() }
        if (queue.any { it.tick == input.tick }) {
            rejected++
            return false
        }
        val last = lastReleased[input.clientId]
        if (last != null && input.tick <= last.tick) {
            rejected++
            return false
        }
        queue.addLast(input)
        queue.sortBy { it.tick }
        return true
    }

    /** Releases the input for [tick], or repeats the previous one. */
    public fun release(
        clientId: Int,
        tick: Long,
    ): BufferedInput? {
        val queue = pending[clientId]
        if (queue != null) {
            while (queue.isNotEmpty() && queue.first().tick < tick) queue.removeFirst()
            if (queue.isNotEmpty() && queue.first().tick == tick) {
                val input = queue.removeFirst()
                lastReleased[clientId] = input
                return input
            }
        }
        val last = lastReleased[clientId] ?: return null
        underruns++
        val repeated = last.copy(tick = tick, buttons = 0)
        lastReleased[clientId] = repeated
        return repeated
    }

    public fun bufferedCount(clientId: Int): Int = pending[clientId]?.size ?: 0

    /** Mean lead of buffered inputs ahead of [serverTick], in ticks. */
    public fun meanLeadTicks(
        clientId: Int,
        serverTick: Long,
    ): Double {
        val queue = pending[clientId] ?: return 0.0
        if (queue.isEmpty()) return 0.0
        return queue.sumOf { (it.tick - serverTick).toDouble() } / queue.size
    }

    public fun forget(clientId: Int) {
        pending.remove(clientId)
        lastReleased.remove(clientId)
    }
}

/** One peer considered for P2P host migration. */
public data class HostCandidate(
    public val peerId: Int,
    public val roundTripMillis: Double,
    public val uplinkKbps: Int,
    public val cpuHeadroom: Double,
    public val isBehindSymmetricNat: Boolean,
    public val joinedAtTick: Long,
) {
    init {
        require(roundTripMillis >= 0.0) { "roundTripMillis must be >= 0" }
        require(uplinkKbps >= 0) { "uplinkKbps must be >= 0" }
        require(cpuHeadroom in 0.0..1.0) { "cpuHeadroom must be in 0..1" }
    }
}

/**
 * Host-migration election for P2P lobbies: scores latency, uplink and CPU
 * headroom, heavily penalises symmetric NAT (peers cannot reach it
 * directly) and breaks ties by seniority then id, so every peer running
 * the same election on the same roster picks the same new host without
 * a vote round.
 */
public object HostMigrationElection {
    public fun score(candidate: HostCandidate): Double {
        val latencyScore = 1000.0 / (100.0 + candidate.roundTripMillis)
        val uplinkScore = min(10.0, candidate.uplinkKbps / 1000.0)
        val cpuScore = candidate.cpuHeadroom * 5.0
        val natPenalty = if (candidate.isBehindSymmetricNat) 16.0 else 0.0
        return latencyScore + uplinkScore + cpuScore - natPenalty
    }

    public fun elect(candidates: List<HostCandidate>): HostCandidate? =
        candidates.maxWithOrNull(
            compareBy<HostCandidate> { score(it) }
                .thenByDescending { -it.joinedAtTick }
                .thenByDescending { -it.peerId },
        )

    /** Ranked fallback order if the elected host also drops. */
    public fun ranking(candidates: List<HostCandidate>): List<HostCandidate> =
        candidates.sortedWith(
            compareByDescending<HostCandidate> { score(it) }
                .thenBy { it.joinedAtTick }
                .thenBy { it.peerId },
        )
}

/** NAT mapping/filtering behaviour inferred from STUN observations. */
public enum class NatBehaviour { OPEN, FULL_CONE, RESTRICTED_CONE, PORT_RESTRICTED, SYMMETRIC, UNKNOWN }

/** One STUN binding observation: reflexive address seen by a server. */
public data class StunObservation(
    public val serverId: String,
    public val reflexiveIp: String,
    public val reflexivePort: Int,
    public val receivedFromDifferentPort: Boolean = false,
    public val receivedFromDifferentIp: Boolean = false,
)

/**
 * Classifies NAT behaviour the RFC 5780 way: if two servers see different
 * reflexive ports the mapping is endpoint-dependent (symmetric) and hole
 * punching will fail without a relay; filtering probes distinguish the
 * cone flavours. Pure function of the observations, no network here.
 */
public object NatClassifier {
    public fun classify(observations: List<StunObservation>): NatBehaviour {
        if (observations.isEmpty()) return NatBehaviour.UNKNOWN
        val ports = observations.map { it.reflexivePort }.toSet()
        val ips = observations.map { it.reflexiveIp }.toSet()
        if (observations.size >= 2 && (ports.size > 1 || ips.size > 1)) {
            return NatBehaviour.SYMMETRIC
        }
        val anyDifferentIp = observations.any { it.receivedFromDifferentIp }
        val anyDifferentPort = observations.any { it.receivedFromDifferentPort }
        return when {
            anyDifferentIp -> NatBehaviour.FULL_CONE
            anyDifferentPort -> NatBehaviour.RESTRICTED_CONE
            observations.size >= 2 -> NatBehaviour.PORT_RESTRICTED
            else -> NatBehaviour.UNKNOWN
        }
    }

    /** Whether direct hole punching is worth attempting for [behaviour]. */
    public fun holePunchViable(behaviour: NatBehaviour): Boolean =
        behaviour == NatBehaviour.OPEN ||
            behaviour == NatBehaviour.FULL_CONE ||
            behaviour == NatBehaviour.RESTRICTED_CONE ||
            behaviour == NatBehaviour.PORT_RESTRICTED

    /** Relay is required when punching cannot work. */
    public fun needsRelay(behaviour: NatBehaviour): Boolean = !holePunchViable(behaviour)
}

/**
 * Hash-chained replay journal: each tick folds the input hash and the
 * resulting state hash into a running FNV-1a chain. Two peers comparing
 * chain heads detect desync at the first divergent tick by binary search
 * over stored checkpoints, without exchanging full states.
 */
public class ReplayHashChain(
    public val checkpointIntervalTicks: Long = 60L,
) {
    private var chain: Long = FNV_OFFSET
    private val checkpoints = LinkedHashMap<Long, Long>()

    public var lastTick: Long = -1L
        private set

    init {
        require(checkpointIntervalTicks > 0) { "checkpointIntervalTicks must be > 0" }
    }

    public fun head(): Long = chain

    public fun append(
        tick: Long,
        inputHash: Long,
        stateHash: Long,
    ): Long {
        require(tick > lastTick) { "ticks must increase" }
        chain = mix(chain, tick)
        chain = mix(chain, inputHash)
        chain = mix(chain, stateHash)
        lastTick = tick
        if (tick % checkpointIntervalTicks == 0L) {
            checkpoints[tick] = chain
        }
        return chain
    }

    public fun checkpointAt(tick: Long): Long? = checkpoints[tick]

    public fun checkpointTicks(): List<Long> = checkpoints.keys.toList()

    /**
     * First checkpoint tick where [other] disagrees, or null when every
     * shared checkpoint matches. The true divergence lies in the interval
     * ending at the returned tick.
     */
    public fun firstDivergentCheckpoint(other: ReplayHashChain): Long? {
        for ((tick, hash) in checkpoints) {
            val theirs = other.checkpointAt(tick) ?: continue
            if (theirs != hash) return tick
        }
        return null
    }

    private fun mix(
        hash: Long,
        value: Long,
    ): Long {
        var result = hash
        var remaining = value
        repeat(8) {
            result = result xor (remaining and 0xFFL)
            result *= FNV_PRIME
            remaining = remaining ushr 8
        }
        return result
    }

    public companion object {
        public const val FNV_OFFSET: Long = -3750763034362895579L
        public const val FNV_PRIME: Long = 1099511628211L

        /** FNV-1a over a byte payload, for input/state hashing by callers. */
        public fun hashBytes(bytes: ByteArray): Long {
            var hash = FNV_OFFSET
            for (byte in bytes) {
                hash = hash xor (byte.toLong() and 0xFFL)
                hash *= FNV_PRIME
            }
            return hash
        }
    }
}

/** Dead-reckoning state for one remote entity. */
public data class DeadReckonedEntity(
    public val entityId: Int,
    public val x: Double,
    public val y: Double,
    public val z: Double,
    public val velocityX: Double,
    public val velocityY: Double,
    public val velocityZ: Double,
    public val accelerationX: Double = 0.0,
    public val accelerationY: Double = 0.0,
    public val accelerationZ: Double = 0.0,
    public val updatedAtTick: Long = 0L,
) {
    /** Extrapolated position [ticksAhead] ticks after the update. */
    public fun extrapolate(
        ticksAhead: Long,
        ticksPerSecond: Int,
    ): Triple<Double, Double, Double> {
        require(ticksPerSecond > 0) { "ticksPerSecond must be > 0" }
        val seconds = ticksAhead.toDouble() / ticksPerSecond
        return Triple(
            x + velocityX * seconds + 0.5 * accelerationX * seconds * seconds,
            y + velocityY * seconds + 0.5 * accelerationY * seconds * seconds,
            z + velocityZ * seconds + 0.5 * accelerationZ * seconds * seconds,
        )
    }

    /** Distance between the extrapolation and an authoritative position. */
    public fun errorAgainst(
        ticksAhead: Long,
        ticksPerSecond: Int,
        authoritativeX: Double,
        authoritativeY: Double,
        authoritativeZ: Double,
    ): Double {
        val (px, py, pz) = extrapolate(ticksAhead, ticksPerSecond)
        val dx = px - authoritativeX
        val dy = py - authoritativeY
        val dz = pz - authoritativeZ
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
}

/**
 * Decides when a dead-reckoned entity needs a correction packet: only
 * when the extrapolated error crosses [thresholdMeters], or when the
 * update is older than [maxStaleTicks] regardless of error. This is the
 * bandwidth saver that lets quiet entities stay silent.
 */
public class DeadReckoningGate(
    public val thresholdMeters: Double = 0.25,
    public val maxStaleTicks: Long = 30L,
) {
    private val entities = HashMap<Int, DeadReckonedEntity>()

    public var correctionsSent: Long = 0L
        private set
    public var updatesSuppressed: Long = 0L
        private set

    init {
        require(thresholdMeters > 0.0) { "thresholdMeters must be > 0" }
        require(maxStaleTicks > 0) { "maxStaleTicks must be > 0" }
    }

    /**
     * Offers the authoritative state at [tick]; returns true when a
     * correction must be sent (and records it as the new baseline).
     */
    public fun offer(
        authoritative: DeadReckonedEntity,
        tick: Long,
        ticksPerSecond: Int,
    ): Boolean {
        val previous = entities[authoritative.entityId]
        if (previous == null) {
            entities[authoritative.entityId] = authoritative.copy(updatedAtTick = tick)
            correctionsSent++
            return true
        }
        val age = tick - previous.updatedAtTick
        val error =
            previous.errorAgainst(
                age,
                ticksPerSecond,
                authoritative.x,
                authoritative.y,
                authoritative.z,
            )
        val speed =
            sqrt(
                authoritative.velocityX * authoritative.velocityX +
                    authoritative.velocityY * authoritative.velocityY +
                    authoritative.velocityZ * authoritative.velocityZ,
            )
        val velocityChanged =
            abs(speed) > 0.01 &&
                abs(authoritative.velocityX - previous.velocityX) +
                abs(authoritative.velocityY - previous.velocityY) +
                abs(authoritative.velocityZ - previous.velocityZ) > 1.0
        return if (error > thresholdMeters || age >= maxStaleTicks || velocityChanged) {
            entities[authoritative.entityId] = authoritative.copy(updatedAtTick = tick)
            correctionsSent++
            true
        } else {
            updatesSuppressed++
            false
        }
    }

    public fun trackedCount(): Int = entities.size

    public fun forget(entityId: Int) {
        entities.remove(entityId)
    }
}

/**
 * Snapshot interpolation clock for remote entities: renders the world a
 * fixed delay behind the newest snapshot, adapting the delay to measured
 * jitter so motion stays smooth without adding needless latency.
 */
public class AdaptiveInterpolationClock(
    public val ticksPerSecond: Int = 60,
    public val minDelayTicks: Double = 2.0,
    public val maxDelayTicks: Double = 12.0,
) {
    private var jitterEstimateTicks: Double = 0.0
    private var lastArrivalTick: Long = -1L
    private var lastSnapshotTick: Long = -1L

    public var delayTicks: Double = minDelayTicks
        private set
    public var underruns: Long = 0L
        private set

    init {
        require(ticksPerSecond > 0) { "ticksPerSecond must be > 0" }
        require(minDelayTicks > 0.0 && maxDelayTicks > minDelayTicks) { "delay bounds invalid" }
    }

    /** Feeds one snapshot arrival; returns the adapted render delay. */
    public fun onSnapshotArrived(
        snapshotTick: Long,
        arrivalTick: Long,
    ): Double {
        if (lastArrivalTick >= 0L && snapshotTick > lastSnapshotTick) {
            val expectedGap = (snapshotTick - lastSnapshotTick).toDouble()
            val actualGap = (arrivalTick - lastArrivalTick).toDouble()
            val jitter = abs(actualGap - expectedGap)
            jitterEstimateTicks = jitterEstimateTicks * 0.9 + jitter * 0.1
        }
        lastArrivalTick = arrivalTick
        lastSnapshotTick = max(lastSnapshotTick, snapshotTick)
        delayTicks = (minDelayTicks + jitterEstimateTicks * 2.0).coerceIn(minDelayTicks, maxDelayTicks)
        return delayTicks
    }

    /** Fractional tick to render at [nowTick]; counts starvation. */
    public fun renderTick(nowTick: Long): Double {
        val target = nowTick - delayTicks
        if (lastSnapshotTick >= 0L && target > lastSnapshotTick) {
            underruns++
            return lastSnapshotTick.toDouble()
        }
        return target
    }

    public fun jitterTicks(): Double = jitterEstimateTicks

    /** Blend factor between snapshots [olderTick] and [newerTick]. */
    public fun blendFactor(
        renderTick: Double,
        olderTick: Long,
        newerTick: Long,
    ): Double {
        require(newerTick > olderTick) { "newerTick must exceed olderTick" }
        return ((renderTick - olderTick) / (newerTick - olderTick)).coerceIn(0.0, 1.0)
    }
}

package dev.ma3d.core

// Deterministic simulation harness, input logs and replay verification.
//
// One simulation step function drives single-player, the dedicated server,
// client prediction and replays: given the same initial state and the same
// input log it must reach the same state hash at every tick. This file is
// the machinery that records those inputs, chains per-tick hashes so tampering
// or desync is located to the exact tick, and restores snapshots to
// resimulate after a late input (rollback) or a divergence bisect.

/** One tick of inputs for every player, keyed by player id, sorted on encode. */
public data class TickInputs<I>(
    public val tick: Long,
    public val byPlayer: Map<Int, I>,
) {
    init {
        require(tick >= 0L) { "tick must not be negative" }
    }
}

/** Codec for one player's input; the game owns its input type. */
public interface InputCodec<I> {
    public fun encode(input: I): ByteArray

    public fun decode(bytes: ByteArray): I
}

public class LambdaInputCodec<I>(
    private val encoder: (I) -> ByteArray,
    private val decoder: (ByteArray) -> I,
) : InputCodec<I> {
    public override fun encode(input: I): ByteArray = encoder(input)

    public override fun decode(bytes: ByteArray): I = decoder(bytes)
}

/**
 * Append-only input log with a hash chain: each entry's chain hash mixes the
 * previous hash, the tick and every player's encoded input in player order,
 * so editing any earlier input invalidates every later link. Encoding is
 * canonical binary with a CRC trailer, suitable for replay files.
 */
public class InputLog<I>(
    private val codec: InputCodec<I>,
) {
    private val entries: MutableList<TickInputs<I>> = mutableListOf()
    private val chainHashes: MutableList<Long> = mutableListOf()

    public val size: Int get() = entries.size

    public val lastTick: Long get() = entries.lastOrNull()?.tick ?: -1L

    public fun append(inputs: TickInputs<I>): Long {
        require(inputs.tick == lastTick + 1L || entries.isEmpty()) {
            "input log ticks must be consecutive: got ${inputs.tick} after $lastTick"
        }
        val previous = chainHashes.lastOrNull() ?: CHAIN_SEED
        val hasher = StateHasher()
        hasher.addLong(previous)
        hasher.addLong(inputs.tick)
        for ((playerId, input) in inputs.byPlayer.entries.sortedBy { it.key }) {
            hasher.addInt(playerId)
            for (byte in codec.encode(input)) hasher.addInt(byte.toInt() and 0xFF)
        }
        val chain = hasher.result()
        entries.add(inputs)
        chainHashes.add(chain)
        return chain
    }

    public fun entryAt(tick: Long): TickInputs<I>? = entries.firstOrNull { it.tick == tick }

    public fun entries(): List<TickInputs<I>> = entries.toList()

    public fun chainHashAt(tick: Long): Long? {
        val index = entries.indexOfFirst { it.tick == tick }
        return if (index < 0) null else chainHashes[index]
    }

    public fun headChainHash(): Long = chainHashes.lastOrNull() ?: CHAIN_SEED

    /** Recomputes the chain from scratch; false means the log was tampered with. */
    public fun verifyChain(): Boolean {
        var previous = CHAIN_SEED
        for ((index, entry) in entries.withIndex()) {
            val hasher = StateHasher()
            hasher.addLong(previous)
            hasher.addLong(entry.tick)
            for ((playerId, input) in entry.byPlayer.entries.sortedBy { it.key }) {
                hasher.addInt(playerId)
                for (byte in codec.encode(input)) hasher.addInt(byte.toInt() and 0xFF)
            }
            if (hasher.result() != chainHashes[index]) return false
            previous = chainHashes[index]
        }
        return true
    }

    /** Inputs for [fromTick, toTick] inclusive, for resimulation windows. */
    public fun window(
        fromTick: Long,
        toTick: Long,
    ): List<TickInputs<I>> = entries.filter { it.tick in fromTick..toTick }

    public fun encode(): ByteArray {
        val writer = CoreBinaryWriter()
        writer.writeInt(MAGIC)
        writer.writeVarUInt(VERSION.toLong())
        writer.writeVarUInt(entries.size.toLong())
        for ((index, entry) in entries.withIndex()) {
            writer.writeVarUInt(entry.tick)
            writer.writeLong(chainHashes[index])
            val players = entry.byPlayer.entries.sortedBy { it.key }
            writer.writeVarUInt(players.size.toLong())
            for ((playerId, input) in players) {
                writer.writeVarUInt(playerId.toLong())
                val bytes = codec.encode(input)
                writer.writeVarUInt(bytes.size.toLong())
                writer.writeBytes(bytes)
            }
        }
        return CoreEnvelope.wrap("M3IL", VERSION, writer.toByteArray())
    }

    public companion object {
        public const val MAGIC: Int = 0x4D33494C // "M3IL"
        public const val VERSION: Int = 1
        private const val CHAIN_SEED: Long = 0x4D413344L

        public fun <I> decode(
            bytes: ByteArray,
            codec: InputCodec<I>,
        ): InputLog<I> {
            val body = CoreEnvelope.unwrap("M3IL", VERSION, bytes).payload
            val reader = CoreBinaryReader(body)
            val magic = reader.readInt()
            if (magic != MAGIC) throw CoreFormatException("bad input log magic 0x${magic.toString(16)}")
            val version = reader.readVarUInt()
            if (version != VERSION.toLong()) {
                throw CoreFormatException("unsupported input log version $version")
            }
            val count = reader.readVarUInt().toInt()
            val log = InputLog(codec)
            repeat(count) {
                val tick = reader.readVarUInt()
                val storedChain = reader.readLong()
                val playerCount = reader.readVarUInt().toInt()
                val byPlayer = mutableMapOf<Int, I>()
                repeat(playerCount) {
                    val playerId = reader.readVarUInt().toInt()
                    val length = reader.readVarUInt().toInt()
                    byPlayer[playerId] = codec.decode(reader.readBytes(length))
                }
                val chain = log.append(TickInputs(tick, byPlayer))
                if (chain != storedChain) {
                    throw CoreFormatException("input log chain mismatch at tick $tick")
                }
            }
            reader.expectExhausted()
            return log
        }
    }
}

/**
 * Ring of state snapshots keyed by tick, for rollback and replay bisect.
 * States are stored by reference; the simulation must treat them as
 * immutable (copy-on-write) or snapshot through its own copy function.
 */
public class SnapshotRing<S>(
    public val capacity: Int,
) {
    init {
        require(capacity > 0) { "SnapshotRing capacity must be positive" }
    }

    private val snapshots: LinkedHashMap<Long, S> = LinkedHashMap()

    public val size: Int get() = snapshots.size

    public val oldestTick: Long? get() = snapshots.keys.firstOrNull()

    public val newestTick: Long? get() = snapshots.keys.lastOrNull()

    public fun store(
        tick: Long,
        state: S,
    ) {
        snapshots.remove(tick)
        snapshots[tick] = state
        while (snapshots.size > capacity) {
            snapshots.remove(snapshots.keys.first())
        }
    }

    public fun at(tick: Long): S? = snapshots[tick]

    /** Newest snapshot at or before [tick], with its tick. */
    public fun atOrBefore(tick: Long): Pair<Long, S>? {
        var best: Pair<Long, S>? = null
        for ((snapshotTick, state) in snapshots) {
            if (snapshotTick <= tick && (best == null || snapshotTick > best.first)) {
                best = snapshotTick to state
            }
        }
        return best
    }

    public fun contains(tick: Long): Boolean = tick in snapshots

    public fun ticks(): List<Long> = snapshots.keys.sorted()

    public fun clear() {
        snapshots.clear()
    }
}

/**
 * Fixed-step deterministic simulation over state [S] and per-player input
 * [I]. [step] must be a pure function of (state, inputs); [hashState] must
 * cover everything that affects future steps. The harness records inputs,
 * per-tick hashes and periodic snapshots, which is everything rollback,
 * replay verification and desync reporting need.
 */
public class DeterministicSimulation<S, I>(
    initialState: S,
    inputCodec: InputCodec<I>,
    private val step: (S, TickInputs<I>) -> S,
    private val hashState: (S) -> Long,
    snapshotEveryTicks: Long = 30L,
    snapshotCapacity: Int = 64,
) {
    init {
        require(snapshotEveryTicks > 0L) { "snapshotEveryTicks must be positive" }
    }

    private val snapshotEvery: Long = snapshotEveryTicks

    public var state: S = initialState
        private set

    public var tick: Long = 0L
        private set

    public val inputLog: InputLog<I> = InputLog(inputCodec)

    private val hashes: MutableMap<Long, Long> = mutableMapOf(0L to hashState(initialState))
    private val snapshots: SnapshotRing<S> = SnapshotRing(snapshotCapacity)

    init {
        snapshots.store(0L, initialState)
    }

    public fun stateHash(): Long = hashes.getValue(tick)

    public fun hashAt(tick: Long): Long? = hashes[tick]

    public fun hashes(): Map<Long, Long> = hashes.toSortedMap()

    /** Advances one tick with [byPlayer] inputs; returns the new state hash. */
    public fun advance(byPlayer: Map<Int, I>): Long {
        val inputs = TickInputs(tick + 1L, byPlayer)
        inputLog.append(inputs)
        state = step(state, inputs)
        tick = inputs.tick
        val hash = hashState(state)
        hashes[tick] = hash
        if (tick % snapshotEvery == 0L) {
            snapshots.store(tick, state)
        }
        return hash
    }

    public fun advanceTicks(inputs: List<Map<Int, I>>): Long {
        var hash = stateHash()
        for (byPlayer in inputs) hash = advance(byPlayer)
        return hash
    }

    /**
     * Rolls back to [targetTick] and resimulates to the current tick using
     * the recorded inputs, optionally replacing inputs at [replacements]
     * ticks (a late remote input arriving). Returns how many ticks were
     * resimulated. The input log is rewritten from the rollback point.
     */
    public fun rollbackAndResimulate(
        targetTick: Long,
        replacements: Map<Long, Map<Int, I>> = emptyMap(),
    ): Int {
        require(targetTick in 0..tick) { "rollback target $targetTick outside 0..$tick" }
        val currentTick = tick
        val recorded = inputLog.entries().associateBy { it.tick }
        val (snapshotTick, snapshotState) =
            snapshots.atOrBefore(targetTick)
                ?: throw IllegalStateException("no snapshot at or before tick $targetTick")
        var resimulatedState = snapshotState
        var resimulated = 0
        // Replay from the snapshot to the target with original inputs first.
        for (replayTick in (snapshotTick + 1L)..currentTick) {
            val inputs =
                replacements[replayTick]?.let { TickInputs(replayTick, it) }
                    ?: recorded[replayTick]
                    ?: throw IllegalStateException("missing recorded inputs for tick $replayTick")
            resimulatedState = step(resimulatedState, inputs)
            resimulated++
            hashes[replayTick] = hashState(resimulatedState)
            if (replayTick % snapshotEvery == 0L) {
                snapshots.store(replayTick, resimulatedState)
            }
        }
        state = resimulatedState
        tick = currentTick
        return resimulated
    }

    public fun snapshotTicks(): List<Long> = snapshots.ticks()
}

/** Outcome of verifying a replay against recorded per-tick hashes. */
public sealed interface ReplayVerification {
    public data class Verified(
        public val ticks: Long,
        public val finalHash: Long,
    ) : ReplayVerification

    public data class Diverged(
        public val firstDivergentTick: Long,
        public val expectedHash: Long,
        public val actualHash: Long,
    ) : ReplayVerification
}

/**
 * Replays an [InputLog] from an initial state and compares every tick hash.
 * Divergence is reported at the first mismatching tick — the exact frame a
 * desync investigation starts from.
 */
public object ReplayVerifierCore {
    public fun <S, I> verify(
        initialState: S,
        log: InputLog<I>,
        expectedHashes: Map<Long, Long>,
        step: (S, TickInputs<I>) -> S,
        hashState: (S) -> Long,
    ): ReplayVerification {
        var state = initialState
        expectedHashes[0L]?.let { expected ->
            val actual = hashState(state)
            if (actual != expected) return ReplayVerification.Diverged(0L, expected, actual)
        }
        for (entry in log.entries()) {
            state = step(state, entry)
            val expected = expectedHashes[entry.tick] ?: continue
            val actual = hashState(state)
            if (actual != expected) {
                return ReplayVerification.Diverged(entry.tick, expected, actual)
            }
        }
        return ReplayVerification.Verified(log.lastTick.coerceAtLeast(0L), hashState(state))
    }

    /**
     * Finds the first tick where two hash sequences disagree, by binary
     * search over the sorted common ticks. Assumes divergence is monotonic
     * (once states differ they stay different), true for hash chains.
     */
    public fun firstDivergence(
        expected: Map<Long, Long>,
        actual: Map<Long, Long>,
    ): Long? {
        val commonTicks = expected.keys.intersect(actual.keys).sorted()
        if (commonTicks.isEmpty()) return null
        if (commonTicks.all { expected[it] == actual[it] }) return null
        var low = 0
        var high = commonTicks.size - 1
        while (low < high) {
            val mid = (low + high) / 2
            if (expected[commonTicks[mid]] == actual[commonTicks[mid]]) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return commonTicks[low]
    }
}

/**
 * Desync detector fed with local and remote per-tick hashes (as exchanged in
 * lockstep/rollback netcode). Reports the first divergent tick once, then
 * stays latched until reset by a resync.
 */
public class DesyncDetector {
    private val localHashes: MutableMap<Long, Long> = mutableMapOf()
    private val remoteHashes: MutableMap<Long, Long> = mutableMapOf()

    public var firstDivergentTick: Long? = null
        private set

    public var comparedTicks: Long = 0L
        private set

    public val isDesynced: Boolean get() = firstDivergentTick != null

    public fun recordLocal(
        tick: Long,
        hash: Long,
    ): Long? {
        localHashes[tick] = hash
        return compare(tick)
    }

    public fun recordRemote(
        tick: Long,
        hash: Long,
    ): Long? {
        remoteHashes[tick] = hash
        return compare(tick)
    }

    private fun compare(tick: Long): Long? {
        val local = localHashes[tick] ?: return firstDivergentTick
        val remote = remoteHashes[tick] ?: return firstDivergentTick
        comparedTicks++
        if (local != remote && firstDivergentTick == null) {
            firstDivergentTick = tick
        }
        return firstDivergentTick
    }

    /** Highest tick both sides agree on; the safe rollback/resync point. */
    public fun lastAgreedTick(): Long? =
        localHashes.keys
            .filter { tick -> remoteHashes[tick] == localHashes[tick] }
            .maxOrNull()

    public fun pruneBefore(tick: Long) {
        localHashes.keys.removeAll { it < tick }
        remoteHashes.keys.removeAll { it < tick }
    }

    public fun reset() {
        localHashes.clear()
        remoteHashes.clear()
        firstDivergentTick = null
        comparedTicks = 0L
    }
}

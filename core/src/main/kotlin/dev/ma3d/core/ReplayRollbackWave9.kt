package dev.ma3d.core

import dev.ma3d.math.DetHash64
import dev.ma3d.math.Fixed32

// Wave 9 depth: the generic rollback/replay machinery every deterministic
// system plugs into. Wave 8 gave input frames, byte codecs, a replay
// container and an input buffer; physics got its own session. This file
// generalizes the GGPO loop over any simulation that can snapshot,
// restore, step with inputs and hash — ECS worlds, gameplay AI, the
// oriented physics cores — and adds:
//   * DetSimulation<S>      — the contract a lockstep sim implements;
//   * GgpoSession<S>        — input delay, prediction, confirmation,
//                             rollback resimulation, hash chain;
//   * DetSyncTest           — run the same inputs twice with forced
//                             rollbacks and prove bit-identical hashes
//                             (the test that catches hidden float state);
//   * DetReplayRecorder     — inputs + periodic checkpoints + hashes,
//                             binary encode/decode, seek by resimulation;
//   * DetFrameAdvantage     — how far ahead/behind a peer is, and the
//                             stall/speed-up decision that follows;
//   * DetDesyncReport       — first divergent tick with input context.

/**
 * A deterministic simulation that rollback can drive. [S] is the
 * snapshot type: immutable, complete (everything that affects the
 * future), and cheap enough to capture every tick inside the ring.
 */
public interface DetSimulation<S> {
    public fun snapshot(): S

    public fun restore(snapshot: S)

    /** Advances one tick with one input frame per player, id order. */
    public fun step(inputs: List<DetInputFrame>)

    public fun stateHash(): Long

    public val tick: Long
}

/** Outcome of confirming an input in a [GgpoSession]. */
public data class GgpoConfirmReport(
    public val tick: Long,
    public val playerId: Int,
    public val mispredicted: Boolean,
    public val resimulatedTicks: Int,
    public val stateHash: Long,
    public val snapshotMissing: Boolean = false,
)

/** Session statistics for netcode HUDs and desync forensics. */
public data class GgpoStats(
    public val currentTick: Long,
    public val confirmedTick: Long,
    public val predictedTicks: Int,
    public val mispredictions: Int,
    public val totalResimulatedTicks: Long,
    public val maxRollbackDepth: Int,
)

/**
 * GGPO-style rollback session over any [DetSimulation].
 *
 * Local inputs are delayed by [inputDelayTicks] so they are known before
 * they apply; remote inputs are predicted by repeating the last used
 * frame. When a confirmation disagrees with prediction, the session
 * restores the snapshot at that tick and resimulates to the present,
 * re-predicting anything still unconfirmed. Per-tick hashes form the
 * chain peers exchange to detect desync at the first divergent tick.
 */
public class GgpoSession<S>(
    public val simulation: DetSimulation<S>,
    public val playerIds: List<Int>,
    public val localPlayerId: Int,
    public val inputDelayTicks: Int = 2,
    public val ringCapacity: Int = 128,
) {
    init {
        require(playerIds.isNotEmpty()) { "at least one player required" }
        require(localPlayerId in playerIds) { "local player must be in playerIds" }
        require(inputDelayTicks >= 0) { "inputDelayTicks must be >= 0" }
        require(ringCapacity > 0) { "ringCapacity must be > 0" }
    }

    private val snapshots = ArrayDeque<Pair<Long, S>>()
    private val confirmedInputs = mutableMapOf<Pair<Long, Int>, DetInputFrame>()
    private val usedInputs = mutableMapOf<Pair<Long, Int>, DetInputFrame>()
    private val hashes = mutableMapOf<Long, Long>()

    public var currentTick: Long = simulation.tick
        private set
    private var mispredictions: Int = 0
    private var totalResimulatedTicks: Long = 0L
    private var maxRollbackDepth: Int = 0

    init {
        storeSnapshot(simulation.tick)
        hashes[simulation.tick] = simulation.stateHash()
    }

    private fun storeSnapshot(tick: Long) {
        val existing = snapshots.indexOfFirst { it.first == tick }
        if (existing >= 0) {
            snapshots[existing] = tick to simulation.snapshot()
            return
        }
        snapshots.addLast(tick to simulation.snapshot())
        snapshots.sortBy { it.first }
        while (snapshots.size > ringCapacity) snapshots.removeFirst()
    }

    private fun snapshotAt(tick: Long): S? = snapshots.firstOrNull { it.first == tick }?.second

    public val oldestSnapshotTick: Long? get() = snapshots.firstOrNull()?.first

    /**
     * Queues a local input; it applies at `currentTick + inputDelayTicks`.
     * Returns the tick it will take effect.
     */
    public fun addLocalInput(frame: DetInputFrame): Long {
        require(frame.playerId == localPlayerId) { "local input for wrong player" }
        val effectiveTick = currentTick + inputDelayTicks
        confirmedInputs[effectiveTick to localPlayerId] = frame.copy(tick = effectiveTick)
        return effectiveTick
    }

    /** Advances one tick, predicting unconfirmed remote inputs. */
    public fun advance(): Long {
        stepTick(currentTick)
        currentTick++
        return hashes[currentTick] ?: simulation.stateHash()
    }

    private fun inputFor(
        tick: Long,
        playerId: Int,
    ): DetInputFrame {
        confirmedInputs[tick to playerId]?.let { return it }
        val previous = usedInputs[(tick - 1) to playerId]
        return if (previous != null) {
            DetInputFrame.predicted(previous, tick)
        } else {
            DetInputFrame.neutral(tick, playerId)
        }
    }

    private fun stepTick(tick: Long) {
        storeSnapshot(tick)
        val inputs =
            playerIds.sorted().map { playerId ->
                val frame = inputFor(tick, playerId)
                usedInputs[tick to playerId] = frame
                frame
            }
        simulation.step(inputs)
        hashes[tick + 1] = simulation.stateHash()
    }

    /**
     * Confirms a remote (or late local) input. Matching predictions are
     * free; a mismatch rolls back and resimulates. If the snapshot has
     * already left the ring, the report flags it instead of corrupting
     * state — the caller must request a full state sync.
     */
    public fun confirmInput(frame: DetInputFrame): GgpoConfirmReport {
        val key = frame.tick to frame.playerId
        val used = usedInputs[key]
        confirmedInputs[key] = frame
        if (frame.tick >= currentTick || used == null || used.hash64() == frame.hash64()) {
            return GgpoConfirmReport(
                frame.tick,
                frame.playerId,
                mispredicted = false,
                resimulatedTicks = 0,
                stateHash = hashes[currentTick] ?: simulation.stateHash(),
            )
        }
        val snapshot = snapshotAt(frame.tick)
        if (snapshot == null) {
            return GgpoConfirmReport(
                frame.tick,
                frame.playerId,
                mispredicted = true,
                resimulatedTicks = 0,
                stateHash = hashes[currentTick] ?: simulation.stateHash(),
                snapshotMissing = true,
            )
        }
        mispredictions++
        val depth = (currentTick - frame.tick).toInt()
        if (depth > maxRollbackDepth) maxRollbackDepth = depth
        simulation.restore(snapshot)
        var tick = frame.tick
        var resimulated = 0
        while (tick < currentTick) {
            stepTick(tick)
            tick++
            resimulated++
        }
        totalResimulatedTicks += resimulated
        return GgpoConfirmReport(
            frame.tick,
            frame.playerId,
            mispredicted = true,
            resimulatedTicks = resimulated,
            stateHash = hashes[currentTick] ?: simulation.stateHash(),
        )
    }

    /** Highest tick where every player's input is confirmed. */
    public fun confirmedTick(): Long {
        var tick = currentTick - 1
        while (tick >= 0) {
            val allConfirmed = playerIds.all { playerId -> (tick to playerId) in confirmedInputs }
            if (allConfirmed) return tick
            tick--
        }
        return -1L
    }

    public fun isPredicted(
        tick: Long,
        playerId: Int,
    ): Boolean = tick < currentTick && (tick to playerId) !in confirmedInputs

    public fun hashAt(tick: Long): Long? = hashes[tick]

    public fun hashChain(): Map<Long, Long> = hashes.toSortedMap()

    public fun usedInput(
        tick: Long,
        playerId: Int,
    ): DetInputFrame? = usedInputs[tick to playerId]

    public fun stats(): GgpoStats {
        val confirmed = confirmedTick()
        return GgpoStats(
            currentTick = currentTick,
            confirmedTick = confirmed,
            predictedTicks = (currentTick - 1 - confirmed).toInt().coerceAtLeast(0),
            mispredictions = mispredictions,
            totalResimulatedTicks = totalResimulatedTicks,
            maxRollbackDepth = maxRollbackDepth,
        )
    }
}

/** Result of a sync test: identical hashes, or the first divergent tick. */
public data class DetSyncTestResult(
    public val passed: Boolean,
    public val ticksRun: Int,
    public val firstDivergentTick: Long?,
    public val finalHash: Long,
)

/**
 * Sync test harness: runs a simulation forward, then re-runs the same
 * inputs with a forced rollback every [rollbackEvery] ticks (restore +
 * resimulate), comparing hashes at every tick. Any hidden state —
 * float accumulation, map iteration order, wall-clock reads — shows up
 * as a divergence here before it shows up as a netcode desync.
 */
public object DetSyncTest {
    public fun <S> run(
        simulationFactory: () -> DetSimulation<S>,
        inputsByTick: Map<Long, List<DetInputFrame>>,
        rollbackEvery: Int = 7,
        rollbackDepth: Int = 3,
    ): DetSyncTestResult {
        require(rollbackEvery > 0 && rollbackDepth > 0) { "rollback parameters must be > 0" }
        val ticks = inputsByTick.keys.sorted()
        if (ticks.isEmpty()) return DetSyncTestResult(true, 0, null, 0L)

        val reference = simulationFactory()
        val referenceHashes = mutableMapOf<Long, Long>()
        for (tick in ticks) {
            reference.step(inputsByTick.getValue(tick))
            referenceHashes[tick] = reference.stateHash()
        }

        val subject = simulationFactory()
        val snapshots = mutableMapOf<Long, S>()
        var divergent: Long? = null
        for ((index, tick) in ticks.withIndex()) {
            snapshots[tick] = subject.snapshot()
            subject.step(inputsByTick.getValue(tick))
            if (subject.stateHash() != referenceHashes[tick] && divergent == null) {
                divergent = tick
            }
            val shouldRollback = (index + 1) % rollbackEvery == 0 && index >= rollbackDepth
            if (shouldRollback) {
                val restoreTick = ticks[index - rollbackDepth + 1]
                val snapshot = snapshots[restoreTick]
                if (snapshot != null) {
                    subject.restore(snapshot)
                    for (resimIndex in index - rollbackDepth + 1..index) {
                        val resimTick = ticks[resimIndex]
                        subject.step(inputsByTick.getValue(resimTick))
                        if (subject.stateHash() != referenceHashes[resimTick] && divergent == null) {
                            divergent = resimTick
                        }
                    }
                }
            }
        }
        return DetSyncTestResult(
            passed = divergent == null,
            ticksRun = ticks.size,
            firstDivergentTick = divergent,
            finalHash = subject.stateHash(),
        )
    }
}

/**
 * Replay recording with checkpoints: inputs every tick, a full snapshot
 * every [checkpointEvery] ticks, and the hash chain. Seeking restores
 * the nearest earlier checkpoint and resimulates — replays stay small
 * and seek stays bounded. Binary form is versioned and checksummed.
 */
public class DetReplayRecorder<S>(
    public val checkpointEvery: Int = 300,
    private val snapshotEncoder: (S) -> ByteArray,
    private val snapshotDecoder: (ByteArray) -> S,
) {
    init {
        require(checkpointEvery > 0) { "checkpointEvery must be > 0" }
    }

    private val inputs = mutableMapOf<Long, List<DetInputFrame>>()
    private val checkpoints = sortedMapOf<Long, ByteArray>()
    private val hashes = sortedMapOf<Long, Long>()

    public var startTick: Long = -1L
        private set
    public var endTick: Long = -1L
        private set

    public val tickCount: Int get() = inputs.size
    public val checkpointCount: Int get() = checkpoints.size

    /** Records the state before [tick] steps (call once per tick, in order). */
    public fun recordTick(
        simulation: DetSimulation<S>,
        tickInputs: List<DetInputFrame>,
    ) {
        val tick = simulation.tick
        if (startTick < 0) startTick = tick
        inputs[tick] = tickInputs.sortedBy { it.playerId }
        hashes[tick] = simulation.stateHash()
        if ((tick - startTick) % checkpointEvery == 0L) {
            checkpoints[tick] = snapshotEncoder(simulation.snapshot())
        }
        endTick = tick
    }

    public fun inputsAt(tick: Long): List<DetInputFrame> = inputs[tick] ?: emptyList()

    public fun hashAt(tick: Long): Long? = hashes[tick]

    public fun checkpointTicks(): List<Long> = checkpoints.keys.toList()

    /**
     * Seeks [simulation] to [targetTick]: restores the nearest checkpoint
     * at or before it, then resimulates recorded inputs. Returns the
     * number of resimulated ticks, or -1 when no checkpoint covers it.
     */
    public fun seek(
        simulation: DetSimulation<S>,
        targetTick: Long,
    ): Int {
        val checkpointTick = checkpoints.keys.lastOrNull { it <= targetTick } ?: return -1
        simulation.restore(snapshotDecoder(checkpoints.getValue(checkpointTick)))
        var resimulated = 0
        var tick = checkpointTick
        while (tick < targetTick) {
            val tickInputs = inputs[tick] ?: return -1
            simulation.step(tickInputs)
            tick++
            resimulated++
        }
        return resimulated
    }

    /** Verifies a fresh simulation reproduces every recorded hash. */
    public fun verify(simulation: DetSimulation<S>): Long? {
        if (startTick < 0) return null
        val seekResult = seek(simulation, startTick)
        if (seekResult < 0) return startTick
        var tick = startTick
        while (tick <= endTick) {
            if (simulation.stateHash() != hashes[tick]) return tick
            val tickInputs = inputs[tick] ?: return tick
            simulation.step(tickInputs)
            tick++
        }
        return null
    }

    public fun encode(): ByteArray {
        val writer = DetByteWriter()
        writer.writeInt(MAGIC)
        writer.writeVarInt(VERSION)
        writer.writeVarLong(startTick)
        writer.writeVarLong(endTick)
        writer.writeVarInt(checkpointEvery)
        writer.writeVarInt(inputs.size)
        for ((tick, tickInputs) in inputs.toSortedMap()) {
            writer.writeVarLong(tick)
            writer.writeVarInt(tickInputs.size)
            for (frame in tickInputs) {
                val encoded = frame.encode()
                writer.writeVarInt(encoded.size)
                writer.writeBytes(encoded)
            }
            writer.writeLong(hashes[tick] ?: 0L)
        }
        writer.writeVarInt(checkpoints.size)
        for ((tick, bytes) in checkpoints) {
            writer.writeVarLong(tick)
            writer.writeVarInt(bytes.size)
            writer.writeBytes(bytes)
        }
        val body = writer.toByteArray()
        val checksum = DetHash64().mixBytes(0, body).value
        val tail = DetByteWriter()
        tail.writeLong(checksum)
        return body + tail.toByteArray()
    }

    public companion object {
        private const val MAGIC: Int = 0x4D413344
        private const val VERSION: Int = 1

        public fun <S> decode(
            bytes: ByteArray,
            snapshotEncoder: (S) -> ByteArray,
            snapshotDecoder: (ByteArray) -> S,
        ): DetReplayRecorder<S> {
            require(bytes.size > 8) { "replay too short" }
            val body = bytes.copyOfRange(0, bytes.size - 8)
            val expectedChecksum = DetByteReader(bytes.copyOfRange(bytes.size - 8, bytes.size)).readLong()
            val actualChecksum = DetHash64().mixBytes(0, body).value
            require(actualChecksum == expectedChecksum) { "replay checksum mismatch" }
            val reader = DetByteReader(body)
            require(reader.readInt() == MAGIC) { "not a Ma3d replay" }
            require(reader.readVarInt() == VERSION) { "unsupported replay version" }
            val startTick = reader.readVarLong()
            val endTick = reader.readVarLong()
            val checkpointEvery = reader.readVarInt()
            val recorder = DetReplayRecorder(checkpointEvery, snapshotEncoder, snapshotDecoder)
            recorder.startTick = startTick
            recorder.endTick = endTick
            val inputCount = reader.readVarInt()
            repeat(inputCount) {
                val tick = reader.readVarLong()
                val frameCount = reader.readVarInt()
                val frames =
                    (0 until frameCount).map {
                        val size = reader.readVarInt()
                        DetInputFrame.decode(reader.readBytes(size))
                    }
                recorder.inputs[tick] = frames
                recorder.hashes[tick] = reader.readLong()
            }
            val checkpointCount = reader.readVarInt()
            repeat(checkpointCount) {
                val tick = reader.readVarLong()
                val size = reader.readVarInt()
                recorder.checkpoints[tick] = reader.readBytes(size)
            }
            return recorder
        }
    }
}

/** How a peer should adjust pacing given frame advantage. */
public enum class DetPacingDecision { STALL, NORMAL, SPEED_UP }

/**
 * Frame advantage: local tick minus the newest confirmed remote tick.
 * Positive means we are ahead (prediction depth growing); the pacing
 * decision stalls or speeds the local loop to keep advantage near the
 * target, exactly like GGPO's time-sync.
 */
public object DetFrameAdvantage {
    public fun advantage(
        localTick: Long,
        confirmedRemoteTick: Long,
    ): Long = localTick - confirmedRemoteTick

    public fun decide(
        advantage: Long,
        targetAdvantage: Long = 2L,
        stallThreshold: Long = 8L,
    ): DetPacingDecision =
        when {
            advantage > stallThreshold -> DetPacingDecision.STALL
            advantage < targetAdvantage - 2 -> DetPacingDecision.SPEED_UP
            else -> DetPacingDecision.NORMAL
        }

    /**
     * Recommended input delay for a round-trip time: half the RTT in
     * ticks plus one, clamped to a playable range.
     */
    public fun recommendedInputDelay(
        roundTripMillis: Int,
        tickMillis: Int,
        maxDelay: Int = 8,
    ): Int {
        require(tickMillis > 0) { "tickMillis must be > 0" }
        require(roundTripMillis >= 0) { "roundTripMillis must be >= 0" }
        val halfRttTicks = (roundTripMillis / 2 + tickMillis - 1) / tickMillis
        return (halfRttTicks + 1).coerceIn(0, maxDelay)
    }
}

/** First-divergence analysis between two peers' hash/input chains. */
public data class DetDesyncReport(
    public val inSync: Boolean,
    public val firstDivergentTick: Long?,
    public val localHash: Long?,
    public val remoteHash: Long?,
    public val comparedTicks: Int,
    public val inputMismatchTick: Long?,
) {
    public fun describe(): String =
        if (inSync) {
            "in sync over $comparedTicks ticks"
        } else {
            "desync at tick $firstDivergentTick (local=$localHash remote=$remoteHash, " +
                "first input mismatch=$inputMismatchTick, compared=$comparedTicks)"
        }

    public companion object {
        public fun compare(
            localHashes: Map<Long, Long>,
            remoteHashes: Map<Long, Long>,
            localInputs: Map<Long, List<DetInputFrame>> = emptyMap(),
            remoteInputs: Map<Long, List<DetInputFrame>> = emptyMap(),
        ): DetDesyncReport {
            val common = localHashes.keys.intersect(remoteHashes.keys).sorted()
            val divergent = common.firstOrNull { localHashes[it] != remoteHashes[it] }
            val inputTicks = localInputs.keys.intersect(remoteInputs.keys).sorted()
            val inputMismatch =
                inputTicks.firstOrNull { tick ->
                    val local = localInputs.getValue(tick).sortedBy { it.playerId }
                    val remote = remoteInputs.getValue(tick).sortedBy { it.playerId }
                    local.size != remote.size ||
                        local.zip(remote).any { (a, b) -> a.hash64() != b.hash64() }
                }
            return DetDesyncReport(
                inSync = divergent == null,
                firstDivergentTick = divergent,
                localHash = divergent?.let { localHashes[it] },
                remoteHash = divergent?.let { remoteHashes[it] },
                comparedTicks = common.size,
                inputMismatchTick = inputMismatch,
            )
        }
    }
}

/**
 * Deterministic fixed-step accumulator with spiral-of-death protection
 * and interpolation alpha, in integer nanoseconds. Render code reads
 * [alpha]; simulation only ever sees whole ticks.
 */
public class DetTickAccumulator(
    public val tickNanos: Long,
    public val maxTicksPerFrame: Int = 5,
) {
    init {
        require(tickNanos > 0) { "tickNanos must be > 0" }
        require(maxTicksPerFrame > 0) { "maxTicksPerFrame must be > 0" }
    }

    private var accumulatorNanos: Long = 0L

    public var totalTicks: Long = 0L
        private set
    public var droppedNanos: Long = 0L
        private set

    /** Interpolation fraction in [0,1) toward the next tick. */
    public val alpha: Fixed32
        get() = Fixed32.ofRatio(accumulatorNanos.toInt(), tickNanos.toInt().coerceAtLeast(1))

    /** Adds frame time; returns how many whole ticks to simulate now. */
    public fun advance(frameNanos: Long): Int {
        require(frameNanos >= 0) { "frameNanos must be >= 0" }
        accumulatorNanos += frameNanos
        var ticks = (accumulatorNanos / tickNanos).toInt()
        if (ticks > maxTicksPerFrame) {
            droppedNanos += accumulatorNanos - maxTicksPerFrame * tickNanos
            ticks = maxTicksPerFrame
            accumulatorNanos = 0L
        } else {
            accumulatorNanos -= ticks * tickNanos
        }
        totalTicks += ticks
        return ticks
    }

    public fun reset() {
        accumulatorNanos = 0L
        totalTicks = 0L
        droppedNanos = 0L
    }

    public fun snapshot(): LongArray = longArrayOf(accumulatorNanos, totalTicks, droppedNanos)

    public fun restore(snapshot: LongArray) {
        require(snapshot.size == 3) { "accumulator snapshot must have 3 longs" }
        accumulatorNanos = snapshot[0]
        totalTicks = snapshot[1]
        droppedNanos = snapshot[2]
    }
}

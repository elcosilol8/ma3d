package dev.ma3d.net

import dev.ma3d.core.FingerprintMix
import dev.ma3d.core.StateFingerprint
import dev.ma3d.core.TickHashChain

// GGPO-style rollback session for 2-4 players: input delay, repeat-last
// prediction, confirmed-frame tracking, resimulation on misprediction,
// frame-advantage timesync, checksum exchange with desync detection,
// spectator streaming of confirmed inputs, and a sync-test mode that
// re-simulates every frame to prove determinism locally.
//
// RollbackSession (Replication.kt) is the 2-player state-machine core;
// this layer is the session protocol around it: who is confirmed, how far
// we may predict, when to stall for timesync, what spectators see, and
// when a peer is declared disconnected. The game plugs in through
// [RollbackGame]: save/load/step/checksum over opaque state bytes — the
// same interface the future Rust core will implement, with checksum
// equivalence vectors pinning behaviour.

/** Game-side callbacks. State is opaque bytes; inputs are opaque bytes. */
public interface RollbackGame {
    /** Serialises the full simulation state. */
    public fun saveState(): ByteArray

    /** Restores a state produced by [saveState]. */
    public fun loadState(state: ByteArray)

    /**
     * Advances one frame. [inputs] is indexed by player; every entry is
     * present (predicted inputs are indistinguishable from real ones,
     * which is the point of rollback).
     */
    public fun step(
        frame: Long,
        inputs: Array<ByteArray>,
    )

    /** Deterministic checksum of the current state. */
    public fun checksum(): Long
}

/** Session tuning; defaults match GGPO practice at 60 Hz. */
public data class RollbackConfig(
    public val playerCount: Int,
    public val localPlayer: Int,
    public val inputDelayFrames: Int = 2,
    public val maxPredictionFrames: Int = 8,
    public val disconnectTimeoutFrames: Long = 600L,
    public val checksumIntervalFrames: Long = 30L,
) {
    init {
        require(playerCount in 2..4) { "playerCount must be in 2..4" }
        require(localPlayer in 0 until playerCount) { "localPlayer out of range" }
        require(inputDelayFrames >= 0) { "inputDelayFrames must be >= 0" }
        require(maxPredictionFrames >= 1) { "maxPredictionFrames must be >= 1" }
        require(disconnectTimeoutFrames > 0) { "disconnectTimeoutFrames must be > 0" }
    }
}

/** Events surfaced to the host (UI, logging, matchmaking). */
public sealed interface RollbackEvent {
    public data class Misprediction(
        public val frame: Long,
        public val player: Int,
        public val resimulatedFrames: Int,
    ) : RollbackEvent

    public data class DesyncDetected(
        public val frame: Long,
        public val localChecksum: Long,
        public val remoteChecksum: Long,
        public val player: Int,
    ) : RollbackEvent

    public data class PlayerDisconnected(
        public val player: Int,
        public val lastConfirmedFrame: Long,
    ) : RollbackEvent

    public data class PredictionStalled(
        public val frame: Long,
        public val confirmedFrame: Long,
    ) : RollbackEvent
}

/** One player's input for one frame, as exchanged on the wire. */
public class PlayerInput(
    public val player: Int,
    public val frame: Long,
    public val data: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is PlayerInput &&
            player == other.player &&
            frame == other.frame &&
            data.contentEquals(other.data)

    override fun hashCode(): Int = 31 * (31 * player + frame.hashCode()) + data.contentHashCode()

    override fun toString(): String = "PlayerInput(player=$player, frame=$frame, ${data.size} bytes)"
}

/** Session statistics for HUD/debug overlays. */
public data class RollbackStats(
    public val currentFrame: Long,
    public val confirmedFrame: Long,
    public val predictedFrames: Long,
    public val rollbackCount: Long,
    public val maxRollbackDepth: Int,
    public val totalResimulatedFrames: Long,
    public val mispredictions: Long,
    public val stalls: Long,
)

/**
 * The session. Frame numbering starts at 0. The host calls
 * [addLocalInput] once per frame with the local player's raw input; it is
 * scheduled [RollbackConfig.inputDelayFrames] ahead. [advance] steps the
 * simulation one frame if prediction budget allows. Remote inputs arrive
 * via [addRemoteInput] in any order; late inputs that contradict a
 * prediction trigger rollback + resimulation inside that call.
 */
public class GgpoSession(
    public val config: RollbackConfig,
    private val game: RollbackGame,
) {
    private class FrameRecord(
        val frame: Long,
    ) {
        val inputs: Array<ByteArray?> = arrayOfNulls(MAX_PLAYERS)
        val predicted: BooleanArray = BooleanArray(MAX_PLAYERS)
        var stateBefore: ByteArray? = null
        var checksum: Long = 0L
        var simulated: Boolean = false
    }

    private val frames: MutableMap<Long, FrameRecord> = mutableMapOf()
    private var nextLocalInputFrame: Long = 0L
    private var lastConfirmedInputFrame: LongArray = LongArray(config.playerCount) { -1L }
    private var lastInputData: Array<ByteArray?> = arrayOfNulls(config.playerCount)
    private var disconnected: BooleanArray = BooleanArray(config.playerCount)
    private val pendingEvents: MutableList<RollbackEvent> = mutableListOf()
    private val hashChain: TickHashChain = TickHashChain(capacity = 4096)

    /** Next frame to simulate. */
    public var currentFrame: Long = 0L
        private set

    /** Highest frame where every player's input is confirmed. */
    public var confirmedFrame: Long = -1L
        private set

    private var rollbackCount: Long = 0L
    private var maxRollbackDepth: Int = 0
    private var totalResimulated: Long = 0L
    private var mispredictions: Long = 0L
    private var stalls: Long = 0L

    init {
        // Frames before the input delay are neutral for every player by
        // protocol agreement, so the simulation can start immediately and
        // confirmation is not blocked waiting for inputs nobody sends.
        for (frame in 0 until config.inputDelayFrames) {
            for (player in 0 until config.playerCount) {
                record(frame.toLong()).inputs[player] = ByteArray(0)
                lastConfirmedInputFrame[player] = frame.toLong()
            }
        }
        nextLocalInputFrame = config.inputDelayFrames.toLong()
        updateConfirmedFrame()
    }

    private fun record(frame: Long): FrameRecord = frames.getOrPut(frame) { FrameRecord(frame) }

    /**
     * Queues the local player's input; returns the frame it applies to.
     * The host sends the returned [PlayerInput] to peers (with redundancy).
     */
    public fun addLocalInput(data: ByteArray): PlayerInput {
        val frame = nextLocalInputFrame++
        val record = record(frame)
        record.inputs[config.localPlayer] = data.copyOf()
        record.predicted[config.localPlayer] = false
        lastConfirmedInputFrame[config.localPlayer] = frame
        lastInputData[config.localPlayer] = data.copyOf()
        updateConfirmedFrame()
        return PlayerInput(config.localPlayer, frame, data.copyOf())
    }

    /**
     * Delivers a remote player's confirmed input. Returns true when it was
     * new information. A contradiction with a predicted input rolls back
     * to that frame and resimulates to the present.
     */
    public fun addRemoteInput(input: PlayerInput): Boolean {
        require(input.player in 0 until config.playerCount) { "player out of range" }
        require(input.player != config.localPlayer) { "remote input for local player" }
        require(input.frame >= 0) { "frame must be >= 0" }
        val record = record(input.frame)
        val existing = record.inputs[input.player]
        if (existing != null && !record.predicted[input.player]) {
            return false // duplicate delivery
        }
        val wasPredicted = existing != null && record.predicted[input.player]
        val contradicted = wasPredicted && !existing.contentEquals(input.data)
        record.inputs[input.player] = input.data.copyOf()
        record.predicted[input.player] = false
        if (input.frame > lastConfirmedInputFrame[input.player]) {
            lastConfirmedInputFrame[input.player] = input.frame
        }
        lastInputData[input.player] = input.data.copyOf()
        updateConfirmedFrame()
        if (contradicted && input.frame < currentFrame) {
            mispredictions++
            val depth = (currentFrame - input.frame).toInt()
            rollbackTo(input.frame)
            pendingEvents.add(RollbackEvent.Misprediction(input.frame, input.player, depth))
        }
        return true
    }

    /**
     * Steps one frame. Returns false when prediction budget is exhausted
     * (too far ahead of the confirmed frame): the host should wait, which
     * is also the timesync mechanism — the ahead peer stalls, the behind
     * peer catches up.
     */
    public fun advance(): Boolean {
        if (currentFrame - confirmedFrame > config.maxPredictionFrames) {
            stalls++
            pendingEvents.add(RollbackEvent.PredictionStalled(currentFrame, confirmedFrame))
            checkDisconnects()
            return false
        }
        simulateFrame(currentFrame)
        currentFrame++
        checkDisconnects()
        pruneOldFrames()
        return true
    }

    private fun simulateFrame(frame: Long) {
        val record = record(frame)
        record.stateBefore = game.saveState()
        val inputs =
            Array(config.playerCount) { player ->
                val existing = record.inputs[player]
                if (existing != null) {
                    existing
                } else {
                    // Repeat-last prediction.
                    val predicted = lastInputData[player]?.copyOf() ?: ByteArray(0)
                    record.inputs[player] = predicted
                    record.predicted[player] = true
                    predicted
                }
            }
        game.step(frame, inputs)
        record.checksum = game.checksum()
        record.simulated = true
        if (frame == confirmedFrame + 1 || frame <= confirmedFrame) {
            appendToChain(frame, record.checksum)
        }
    }

    private fun appendToChain(
        frame: Long,
        checksum: Long,
    ) {
        // Chain only confirmed history, in order.
        if (frame == hashChain.latestTick + 1 || hashChain.retainedCount == 0) {
            if (frame <= confirmedFrame) {
                hashChain.append(
                    StateFingerprint.builder(frame).field("state", checksum).build(),
                )
            }
        }
    }

    private fun rollbackTo(frame: Long) {
        val target = record(frame)
        val state =
            target.stateBefore
                ?: error("no saved state for frame $frame (pruned too aggressively)")
        game.loadState(state)
        val depth = (currentFrame - frame).toInt()
        rollbackCount++
        totalResimulated += depth
        if (depth > maxRollbackDepth) maxRollbackDepth = depth
        var resimFrame = frame
        while (resimFrame < currentFrame) {
            val record = record(resimFrame)
            // Predictions for still-unconfirmed players refresh from the
            // newest confirmed input (repeat-last from a better base).
            for (player in 0 until config.playerCount) {
                if (record.predicted[player]) {
                    record.inputs[player] = lastInputData[player]?.copyOf() ?: ByteArray(0)
                }
            }
            record.stateBefore = game.saveState()
            val inputs =
                Array(config.playerCount) { player ->
                    record.inputs[player] ?: ByteArray(0)
                }
            game.step(resimFrame, inputs)
            record.checksum = game.checksum()
            record.simulated = true
            resimFrame++
        }
    }

    private fun updateConfirmedFrame() {
        var candidate = confirmedFrame
        while (true) {
            val next = candidate + 1
            val record = frames[next] ?: break
            val allConfirmed =
                (0 until config.playerCount).all { player ->
                    record.inputs[player] != null && !record.predicted[player]
                }
            if (!allConfirmed) break
            candidate = next
            if (record.simulated) {
                appendToChain(next, record.checksum)
            }
        }
        confirmedFrame = candidate
    }

    private fun checkDisconnects() {
        for (player in 0 until config.playerCount) {
            if (player == config.localPlayer || disconnected[player]) continue
            val silentFor = currentFrame - lastConfirmedInputFrame[player]
            if (silentFor > config.disconnectTimeoutFrames) {
                disconnected[player] = true
                pendingEvents.add(
                    RollbackEvent.PlayerDisconnected(player, lastConfirmedInputFrame[player]),
                )
            }
        }
    }

    private fun pruneOldFrames() {
        // Keep enough history for the deepest legal rollback plus slack.
        val keepFrom = confirmedFrame - config.maxPredictionFrames - 16
        if (keepFrom <= 0) return
        val iterator = frames.keys.iterator()
        while (iterator.hasNext()) {
            if (iterator.next() < keepFrom) iterator.remove()
        }
    }

    /**
     * Frame advantage of the local peer: how many frames ahead of the
     * slowest remote confirmation we are simulating. Positive means we
     * should slow down (timesync); the host can delay [advance] calls.
     */
    public fun frameAdvantage(): Long {
        val slowestRemote =
            (0 until config.playerCount)
                .filter { it != config.localPlayer }
                .minOf { lastConfirmedInputFrame[it] }
        return currentFrame - slowestRemote - config.inputDelayFrames
    }

    /** Recommended extra delay (frames) to equalise advantage. */
    public fun recommendedWaitFrames(): Long {
        val advantage = frameAdvantage()
        return if (advantage > 2) (advantage - 2) / 2 else 0L
    }

    public fun isDisconnected(player: Int): Boolean = disconnected[player]

    /** Checksum of a simulated frame, or null if not simulated/pruned. */
    public fun checksumAt(frame: Long): Long? {
        val record = frames[frame] ?: return null
        return if (record.simulated) record.checksum else null
    }

    /**
     * Compares a remote peer's checksum for [frame] with ours. Only
     * meaningful for confirmed frames; emits [RollbackEvent.DesyncDetected]
     * on mismatch. Returns true when checksums agree (or frame unknown).
     */
    public fun verifyRemoteChecksum(
        frame: Long,
        player: Int,
        remoteChecksum: Long,
    ): Boolean {
        val local = checksumAt(frame) ?: return true
        if (local == remoteChecksum) return true
        pendingEvents.add(RollbackEvent.DesyncDetected(frame, local, remoteChecksum, player))
        return false
    }

    /** Checksums to exchange now: confirmed frames on the interval grid. */
    public fun checksumsToSend(sinceFrame: Long): List<Pair<Long, Long>> {
        val result = mutableListOf<Pair<Long, Long>>()
        var frame = maxOf(sinceFrame, 0L)
        while (frame <= confirmedFrame) {
            if (frame % config.checksumIntervalFrames == 0L) {
                checksumAt(frame)?.let { result.add(frame to it) }
            }
            frame++
        }
        return result
    }

    /**
     * Confirmed inputs for spectators, in frame order, starting after
     * [afterFrame]. Spectators replay these with a delay and never see
     * predictions, so their view is always the true history.
     */
    public fun spectatorInputs(
        afterFrame: Long,
        maxFrames: Int = 256,
    ): List<PlayerInput> {
        val result = mutableListOf<PlayerInput>()
        var frame = afterFrame + 1
        while (frame <= confirmedFrame && result.size < maxFrames * config.playerCount) {
            val record = frames[frame]
            if (record == null) {
                // Pruned history: spectators joining late start from the
                // oldest retained confirmed frame.
                frame++
                continue
            }
            for (player in 0 until config.playerCount) {
                val data = record.inputs[player]
                if (data != null && !record.predicted[player]) {
                    result.add(PlayerInput(player, frame, data.copyOf()))
                }
            }
            frame++
        }
        return result
    }

    public fun drainEvents(): List<RollbackEvent> {
        val events = pendingEvents.toList()
        pendingEvents.clear()
        return events
    }

    public fun stats(): RollbackStats =
        RollbackStats(
            currentFrame = currentFrame,
            confirmedFrame = confirmedFrame,
            predictedFrames = (currentFrame - confirmedFrame - 1).coerceAtLeast(0),
            rollbackCount = rollbackCount,
            maxRollbackDepth = maxRollbackDepth,
            totalResimulatedFrames = totalResimulated,
            mispredictions = mispredictions,
            stalls = stalls,
        )

    /** Hash chain over confirmed frames, for divergence bisection. */
    public fun confirmedHashChain(): TickHashChain = hashChain

    private companion object {
        const val MAX_PLAYERS: Int = 4
    }
}

/**
 * Sync-test harness: wraps a game and, after every step, saves, reloads
 * and re-steps the frame, asserting identical checksums. Catches
 * nondeterminism (uninitialised state, iteration-order leaks, wall-clock
 * reads) in development before it becomes a network desync.
 */
public class SyncTestGame(
    private val delegate: RollbackGame,
) : RollbackGame {
    public var framesVerified: Long = 0L
        private set
    public var firstFailureFrame: Long = -1L
        private set

    override fun saveState(): ByteArray = delegate.saveState()

    override fun loadState(state: ByteArray) {
        delegate.loadState(state)
    }

    override fun step(
        frame: Long,
        inputs: Array<ByteArray>,
    ) {
        val before = delegate.saveState()
        delegate.step(frame, inputs)
        val expected = delegate.checksum()
        val after = delegate.saveState()
        delegate.loadState(before)
        delegate.step(frame, inputs)
        val actual = delegate.checksum()
        if (expected != actual && firstFailureFrame < 0) {
            firstFailureFrame = frame
        }
        delegate.loadState(after)
        framesVerified++
    }

    override fun checksum(): Long = delegate.checksum()

    public val passed: Boolean get() = firstFailureFrame < 0
}

/** Wire encoding for input bundles with redundancy (last N inputs). */
public object InputBundleCodec {
    private const val MAGIC: Int = 0x4D33494E // "M3IN"
    private const val VERSION: Int = 1

    /**
     * Encodes [inputs] (typically the newest input plus the previous few,
     * so a single lost packet does not stall confirmation). Inputs must
     * share player and have consecutive frames.
     */
    public fun encode(inputs: List<PlayerInput>): ByteArray {
        require(inputs.isNotEmpty()) { "bundle must not be empty" }
        val player = inputs.first().player
        require(inputs.all { it.player == player }) { "bundle mixes players" }
        val sorted = inputs.sortedBy { it.frame }
        val out = mutableListOf<Byte>()

        fun putInt(value: Int) {
            for (shift in 24 downTo 0 step 8) out.add((value ushr shift).toByte())
        }

        fun putLong(value: Long) {
            for (shift in 56 downTo 0 step 8) out.add((value ushr shift).toByte())
        }

        fun putVarint(value: Long) {
            var remaining = value
            while (true) {
                val bits = (remaining and 0x7F).toInt()
                remaining = remaining ushr 7
                if (remaining == 0L) {
                    out.add(bits.toByte())
                    break
                }
                out.add((bits or 0x80).toByte())
            }
        }
        putInt(MAGIC)
        out.add(VERSION.toByte())
        out.add(player.toByte())
        putLong(sorted.first().frame)
        putVarint(sorted.size.toLong())
        var previousFrame = sorted.first().frame
        for ((index, input) in sorted.withIndex()) {
            if (index > 0) putVarint(input.frame - previousFrame)
            previousFrame = input.frame
            putVarint(input.data.size.toLong())
            for (byte in input.data) out.add(byte)
        }
        // Bundle fingerprint: cheap corruption check before parsing trust.
        val body = out.toByteArray()
        val fingerprint = FingerprintMix.ofBytes(0L, body)
        val result = ByteArray(body.size + 8)
        body.copyInto(result)
        for (i in 0 until 8) {
            result[body.size + i] = (fingerprint ushr (56 - 8 * i)).toByte()
        }
        return result
    }

    public fun decode(bytes: ByteArray): List<PlayerInput> {
        require(bytes.size >= 4 + 1 + 1 + 8 + 1 + 8) { "bundle too short" }
        val body = bytes.copyOf(bytes.size - 8)
        var stored = 0L
        for (i in 0 until 8) {
            stored = (stored shl 8) or (bytes[bytes.size - 8 + i].toLong() and 0xFF)
        }
        require(FingerprintMix.ofBytes(0L, body) == stored) { "bundle fingerprint mismatch" }
        var pos = 0

        fun getInt(): Int {
            var value = 0
            repeat(4) { value = (value shl 8) or (body[pos++].toInt() and 0xFF) }
            return value
        }

        fun getLong(): Long {
            var value = 0L
            repeat(8) { value = (value shl 8) or (body[pos++].toLong() and 0xFF) }
            return value
        }

        fun getVarint(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                require(pos < body.size) { "truncated varint" }
                val byte = body[pos++].toInt() and 0xFF
                value = value or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) break
                shift += 7
                require(shift < 64) { "varint too long" }
            }
            return value
        }
        require(getInt() == MAGIC) { "bad bundle magic" }
        require(body[pos++].toInt() == VERSION) { "unsupported bundle version" }
        val player = body[pos++].toInt() and 0xFF
        var frame = getLong()
        val count = getVarint()
        require(count in 1..1024) { "implausible bundle size" }
        val inputs = mutableListOf<PlayerInput>()
        for (index in 0 until count) {
            if (index > 0) frame += getVarint()
            val length = getVarint()
            require(length in 0..65536 && pos + length <= body.size) { "invalid input length" }
            inputs.add(PlayerInput(player, frame, body.copyOfRange(pos, pos + length.toInt())))
            pos += length.toInt()
        }
        require(pos == body.size) { "trailing bytes in bundle" }
        return inputs
    }
}

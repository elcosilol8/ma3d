package dev.ma3d.net

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

/** Bit-level writer (LSB-first) for compact snapshot/RPC encoding. */
public class BitWriter {
    private val bytes = mutableListOf<Byte>()
    private var current: Int = 0
    private var bitsFilled: Int = 0

    public var bitCount: Int = 0
        private set

    public fun writeBits(
        value: Long,
        bits: Int,
    ) {
        require(bits in 1..64) { "bits must be in 1..64" }
        for (i in 0 until bits) {
            val bit = ((value ushr i) and 1L).toInt()
            current = current or (bit shl bitsFilled)
            bitsFilled++
            bitCount++
            if (bitsFilled == 8) {
                bytes.add(current.toByte())
                current = 0
                bitsFilled = 0
            }
        }
    }

    public fun writeBoolean(value: Boolean) {
        writeBits(if (value) 1L else 0L, 1)
    }

    /** Variable-length unsigned int: 7 bits per byte, MSB continuation. */
    public fun writeVarUInt(value: Long) {
        require(value >= 0) { "varUInt must be >= 0" }
        var remaining = value
        while (true) {
            val chunk = (remaining and 0x7F).toInt()
            remaining = remaining ushr 7
            if (remaining == 0L) {
                writeBits(chunk.toLong(), 8)
                break
            } else {
                writeBits((chunk or 0x80).toLong(), 8)
            }
        }
    }

    /** Zigzag-encoded signed varint. */
    public fun writeVarInt(value: Long) {
        writeVarUInt((value shl 1) xor (value shr 63))
    }

    public fun writeFloat(value: Float) {
        writeBits(value.toRawBits().toLong() and 0xFFFFFFFFL, 32)
    }

    public fun writeQuantized(
        value: Float,
        minValue: Float,
        maxValue: Float,
        bits: Int,
    ) {
        val normalized = ((value - minValue) / (maxValue - minValue)).coerceIn(0f, 1f)
        val maxCode = (1L shl bits) - 1
        writeBits(round(normalized * maxCode).toLong(), bits)
    }

    public fun writeString(value: String) {
        val encoded = value.encodeToByteArray()
        writeVarUInt(encoded.size.toLong())
        for (byte in encoded) writeBits((byte.toInt() and 0xFF).toLong(), 8)
    }

    public fun toByteArray(): ByteArray {
        val out = bytes.toMutableList()
        if (bitsFilled > 0) out.add(current.toByte())
        return ByteArray(out.size) { out[it] }
    }

    public val byteCount: Int get() = bytes.size + if (bitsFilled > 0) 1 else 0
}

/** Bit-level reader matching [BitWriter]. */
public class BitReader(
    private val data: ByteArray,
) {
    private var bitPosition: Int = 0

    public val bitsRemaining: Int get() = data.size * 8 - bitPosition

    public fun readBits(bits: Int): Long {
        require(bits in 1..64) { "bits must be in 1..64" }
        require(bitPosition + bits <= data.size * 8) { "BitReader overrun" }
        var result = 0L
        for (i in 0 until bits) {
            val byteIndex = bitPosition / 8
            val bitIndex = bitPosition % 8
            val bit = (data[byteIndex].toInt() ushr bitIndex) and 1
            result = result or (bit.toLong() shl i)
            bitPosition++
        }
        return result
    }

    public fun readBoolean(): Boolean = readBits(1) == 1L

    public fun readVarUInt(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val byte = readBits(8).toInt()
            result = result or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) break
            shift += 7
            require(shift < 64) { "varUInt too long" }
        }
        return result
    }

    public fun readVarInt(): Long {
        val raw = readVarUInt()
        return (raw ushr 1) xor -(raw and 1L)
    }

    public fun readFloat(): Float = Float.fromBits(readBits(32).toInt())

    public fun readQuantized(
        minValue: Float,
        maxValue: Float,
        bits: Int,
    ): Float {
        val maxCode = (1L shl bits) - 1
        val code = readBits(bits)
        return minValue + (code.toFloat() / maxCode) * (maxValue - minValue)
    }

    public fun readString(): String {
        val length = readVarUInt().toInt()
        require(length in 0..1_000_000) { "string too long" }
        val bytes = ByteArray(length) { readBits(8).toByte() }
        return bytes.decodeToString()
    }
}

/**
 * Binary delta snapshot codec: quantized positions (16-bit per axis over a
 * world bound), quantized yaw (10-bit), health as varint, entity ids as
 * delta-varints. Typically 8-10 bytes per changed entity vs ~40 in text form.
 */
public object BinarySnapshotCodec {
    public const val WORLD_BOUND: Float = 512f

    public fun encodeFull(snapshot: WorldSnapshot): ByteArray {
        val writer = BitWriter()
        writer.writeVarUInt(snapshot.tick)
        writer.writeVarUInt(snapshot.entities.size.toLong())
        var previousId = 0
        for (entity in snapshot.entities.sortedBy { it.entityIndex }) {
            writer.writeVarUInt((entity.entityIndex - previousId).toLong())
            previousId = entity.entityIndex
            writeEntity(writer, entity)
        }
        return writer.toByteArray()
    }

    public fun decodeFull(data: ByteArray): WorldSnapshot {
        val reader = BitReader(data)
        val tick = reader.readVarUInt()
        val count = reader.readVarUInt().toInt()
        val entities = mutableListOf<EntitySnapshot>()
        var previousId = 0
        repeat(count) {
            val id = previousId + reader.readVarUInt().toInt()
            previousId = id
            entities.add(readEntity(reader, id))
        }
        return WorldSnapshot(tick, entities)
    }

    public fun encodeDelta(delta: SnapshotDelta): ByteArray {
        val writer = BitWriter()
        writer.writeVarUInt(delta.fromTick)
        writer.writeVarUInt(delta.toTick - delta.fromTick)
        writer.writeVarUInt(delta.changed.size.toLong())
        var previousId = 0
        for (entity in delta.changed.sortedBy { it.entityIndex }) {
            writer.writeVarUInt((entity.entityIndex - previousId).toLong())
            previousId = entity.entityIndex
            writeEntity(writer, entity)
        }
        writer.writeVarUInt(delta.removed.size.toLong())
        var previousRemoved = 0
        for (id in delta.removed.sorted()) {
            writer.writeVarUInt((id - previousRemoved).toLong())
            previousRemoved = id
        }
        return writer.toByteArray()
    }

    public fun decodeDelta(data: ByteArray): SnapshotDelta {
        val reader = BitReader(data)
        val fromTick = reader.readVarUInt()
        val toTick = fromTick + reader.readVarUInt()
        val changedCount = reader.readVarUInt().toInt()
        val changed = mutableListOf<EntitySnapshot>()
        var previousId = 0
        repeat(changedCount) {
            val id = previousId + reader.readVarUInt().toInt()
            previousId = id
            changed.add(readEntity(reader, id))
        }
        val removedCount = reader.readVarUInt().toInt()
        val removed = mutableListOf<Int>()
        var previousRemoved = 0
        repeat(removedCount) {
            val id = previousRemoved + reader.readVarUInt().toInt()
            previousRemoved = id
            removed.add(id)
        }
        return SnapshotDelta(fromTick, toTick, changed, removed)
    }

    private fun writeEntity(
        writer: BitWriter,
        entity: EntitySnapshot,
    ) {
        writer.writeQuantized(entity.position.x, -WORLD_BOUND, WORLD_BOUND, 16)
        writer.writeQuantized(entity.position.y, -WORLD_BOUND, WORLD_BOUND, 16)
        writer.writeQuantized(entity.position.z, -WORLD_BOUND, WORLD_BOUND, 16)
        writer.writeQuantized(entity.yawRadians, -Math.PI.toFloat(), Math.PI.toFloat(), 10)
        writer.writeVarInt(entity.health.toLong())
    }

    private fun readEntity(
        reader: BitReader,
        id: Int,
    ): EntitySnapshot =
        EntitySnapshot(
            entityIndex = id,
            position =
                Vec3(
                    reader.readQuantized(-WORLD_BOUND, WORLD_BOUND, 16),
                    reader.readQuantized(-WORLD_BOUND, WORLD_BOUND, 16),
                    reader.readQuantized(-WORLD_BOUND, WORLD_BOUND, 16),
                ),
            yawRadians = reader.readQuantized(-Math.PI.toFloat(), Math.PI.toFloat(), 10),
            health = reader.readVarInt().toInt(),
        )

    /** Worst-case quantization error for a position axis, in world units. */
    public fun positionQuantizationError(): Float = (2f * WORLD_BOUND) / 65535f
}

/** Client-side prediction with server reconciliation (replay unacked inputs). */
public class ClientPredictor(
    public val moveSpeedPerTick: Float = 0.1f,
) {
    public var predictedPosition: Vec3 = Vec3.ZERO
        private set
    public var lastAckedTick: Long = -1L
        private set

    private val pendingInputs = sortedMapOf<Long, InputFrame>()

    public val pendingCount: Int get() = pendingInputs.size

    /** Applies a local input immediately (prediction) and buffers it for replay. */
    public fun applyLocalInput(frame: InputFrame): Vec3 {
        pendingInputs[frame.tick] = frame
        predictedPosition = integrate(predictedPosition, frame)
        return predictedPosition
    }

    /**
     * Reconciles against authoritative state at [serverTick]: resets to the
     * server position and replays inputs the server has not yet acknowledged.
     * Returns the correction distance (prediction error magnitude).
     */
    public fun reconcile(
        serverTick: Long,
        serverPosition: Vec3,
    ): Float {
        val before = predictedPosition
        lastAckedTick = max(lastAckedTick, serverTick)
        pendingInputs.keys.removeAll { it <= serverTick }
        var position = serverPosition
        for ((_, frame) in pendingInputs) {
            position = integrate(position, frame)
        }
        predictedPosition = position
        return before.distanceTo(position)
    }

    private fun integrate(
        position: Vec3,
        frame: InputFrame,
    ): Vec3 {
        val sinYaw = kotlin.math.sin(frame.yawRadians)
        val cosYaw = kotlin.math.cos(frame.yawRadians)
        // moveX = strafe right, moveZ = forward, rotated by yaw.
        val worldX = (frame.moveX * cosYaw - frame.moveZ * sinYaw) * moveSpeedPerTick
        val worldZ = (-frame.moveX * sinYaw - frame.moveZ * cosYaw) * moveSpeedPerTick
        val jumpY = if (frame.jump) moveSpeedPerTick * 2f else 0f
        return Vec3(position.x + worldX, position.y + jumpY, position.z + worldZ)
    }

    public fun reset(position: Vec3 = Vec3.ZERO) {
        predictedPosition = position
        pendingInputs.clear()
        lastAckedTick = -1L
    }
}

/** Snapshot interpolation buffer for remote entities (render in the past). */
public class InterpolationBuffer(
    public val interpolationDelayTicks: Long = 2L,
) {
    private val snapshots = sortedMapOf<Long, WorldSnapshot>()

    public fun push(snapshot: WorldSnapshot) {
        snapshots[snapshot.tick] = snapshot
        // Keep a bounded window.
        while (snapshots.size > 64) {
            snapshots.remove(snapshots.keys.first())
        }
    }

    public val latestTick: Long? get() = snapshots.keys.lastOrNull()

    /**
     * Interpolated entity positions at fractional [renderTick]. Entities only
     * present in one bracketing snapshot snap to that snapshot's value.
     */
    public fun sample(renderTick: Double): Map<Int, Vec3> {
        if (snapshots.isEmpty()) return emptyMap()
        val ticks = snapshots.keys.toList()
        val before = ticks.lastOrNull { it <= renderTick } ?: ticks.first()
        val after = ticks.firstOrNull { it >= renderTick } ?: ticks.last()
        val snapBefore = snapshots.getValue(before)
        val snapAfter = snapshots.getValue(after)
        if (before == after) {
            return snapBefore.entities.associate { it.entityIndex to it.position }
        }
        val t = ((renderTick - before) / (after - before)).toFloat().coerceIn(0f, 1f)
        val afterByIndex = snapAfter.byIndex()
        val result = mutableMapOf<Int, Vec3>()
        for (entity in snapBefore.entities) {
            val other = afterByIndex[entity.entityIndex]
            result[entity.entityIndex] =
                if (other == null) {
                    entity.position
                } else {
                    entity.position.lerp(other.position, t)
                }
        }
        for (entity in snapAfter.entities) {
            if (entity.entityIndex !in result) result[entity.entityIndex] = entity.position
        }
        return result
    }

    /** Render tick for [nowTick] given the configured delay. */
    public fun renderTickFor(nowTick: Long): Double = (nowTick - interpolationDelayTicks).toDouble()

    /** Extrapolated position using velocity from the last two snapshots (capped). */
    public fun extrapolate(
        entityIndex: Int,
        atTick: Double,
        maxExtrapolateTicks: Double = 3.0,
    ): Vec3? {
        val ticks = snapshots.keys.toList()
        if (ticks.size < 2) {
            return snapshots.values
                .lastOrNull()
                ?.byIndex()
                ?.get(entityIndex)
                ?.position
        }
        val last = snapshots.getValue(ticks.last())
        val previous = snapshots.getValue(ticks[ticks.size - 2])
        val lastEntity = last.byIndex()[entityIndex] ?: return null
        val previousEntity = previous.byIndex()[entityIndex] ?: return lastEntity.position
        val dt = (last.tick - previous.tick).toDouble().coerceAtLeast(1.0)
        val velocity = (lastEntity.position - previousEntity.position) * (1f / dt.toFloat())
        val ahead = min(max(atTick - last.tick, 0.0), maxExtrapolateTicks)
        return lastEntity.position + velocity * ahead.toFloat()
    }
}

/**
 * Rollback netcode core (GGPO-style): ring of confirmed/predicted states,
 * input prediction by repeating the last remote input, and re-simulation
 * from the divergence point when the real input arrives.
 */
public class RollbackSession<S>(
    public val maxRollbackTicks: Int = 16,
    initialState: S,
    private val step: (S, InputFrame, InputFrame) -> S,
    private val hashState: (S) -> Long,
) {
    private data class FrameRecord<T>(
        val tick: Long,
        var localInput: InputFrame?,
        var remoteInput: InputFrame?,
        var remotePredicted: Boolean,
        var stateAfter: T?,
    )

    private val frames = sortedMapOf<Long, FrameRecord<S>>()
    private var stateBeforeFirst: S = initialState

    public var currentTick: Long = 0L
        private set
    public var confirmedTick: Long = -1L
        private set
    public var rollbackCount: Int = 0
        private set
    public var totalResimulatedTicks: Long = 0L
        private set

    public fun currentState(): S {
        if (currentTick == 0L) return stateBeforeFirst
        return frames[currentTick - 1]?.stateAfter ?: stateBeforeFirst
    }

    private fun record(tick: Long): FrameRecord<S> = frames.getOrPut(tick) { FrameRecord(tick, null, null, false, null) }

    /** Advances one tick with the local input; remote input predicted if unknown. */
    public fun advance(localInput: InputFrame): S {
        val tick = currentTick
        val frame = record(tick)
        frame.localInput = localInput
        if (frame.remoteInput == null) {
            frame.remoteInput = predictRemoteInput(tick)
            frame.remotePredicted = true
        }
        val previousState =
            if (tick == 0L) {
                stateBeforeFirst
            } else {
                frames[tick - 1]?.stateAfter ?: stateBeforeFirst
            }
        frame.stateAfter = step(previousState, localInput, frame.remoteInput!!)
        currentTick++
        prune()
        return frame.stateAfter!!
    }

    private fun predictRemoteInput(tick: Long): InputFrame {
        var search = tick - 1
        while (search >= 0) {
            val candidate = frames[search]
            if (candidate?.remoteInput != null && !candidate.remotePredicted) {
                return candidate.remoteInput!!.copy(tick = tick)
            }
            search--
        }
        return InputFrame(tick, 0f, 0f, 0f, false)
    }

    /**
     * Delivers the real remote input for [tick]. If it differs from the
     * prediction, rolls back and re-simulates to the present.
     * Returns ticks re-simulated (0 when prediction was correct).
     */
    public fun confirmRemoteInput(input: InputFrame): Int {
        val tick = input.tick
        require(tick >= currentTick - maxRollbackTicks) {
            "input for tick $tick is older than rollback window"
        }
        val frame = record(tick)
        val wasPredicted = frame.remotePredicted
        val previousInput = frame.remoteInput
        frame.remoteInput = input
        frame.remotePredicted = false
        updateConfirmedTick()
        if (!wasPredicted || previousInput == input || tick >= currentTick) return 0
        // Re-simulate from tick to currentTick - 1.
        rollbackCount++
        var state =
            if (tick == 0L) {
                stateBeforeFirst
            } else {
                frames[tick - 1]?.stateAfter ?: stateBeforeFirst
            }
        var resimulated = 0
        for (t in tick until currentTick) {
            val recordAt = record(t)
            val local = recordAt.localInput ?: InputFrame(t, 0f, 0f, 0f, false)
            val remote =
                recordAt.remoteInput ?: predictRemoteInput(t).also {
                    recordAt.remoteInput = it
                    recordAt.remotePredicted = true
                }
            state = step(state, local, remote)
            recordAt.stateAfter = state
            resimulated++
        }
        totalResimulatedTicks += resimulated
        return resimulated
    }

    private fun updateConfirmedTick() {
        var tick = confirmedTick + 1
        while (true) {
            val frame = frames[tick] ?: break
            if (frame.remoteInput == null || frame.remotePredicted) break
            confirmedTick = tick
            tick++
        }
    }

    private fun prune() {
        val oldestKept = currentTick - maxRollbackTicks - 1
        val toRemove = frames.keys.filter { it < oldestKept }
        for (tick in toRemove) {
            frames[tick]?.stateAfter?.let { stateBeforeFirst = it }
            frames.remove(tick)
        }
    }

    public fun stateHashAt(tick: Long): Long? = frames[tick]?.stateAfter?.let(hashState)

    public fun currentHash(): Long = hashState(currentState())
}

/** RPC model: named calls with typed arguments, encoded via [BitWriter]. */
public sealed interface RpcArgument {
    public data class IntArg(
        public val value: Int,
    ) : RpcArgument

    public data class FloatArg(
        public val value: Float,
    ) : RpcArgument

    public data class BoolArg(
        public val value: Boolean,
    ) : RpcArgument

    public data class StringArg(
        public val value: String,
    ) : RpcArgument

    public data class Vec3Arg(
        public val value: Vec3,
    ) : RpcArgument
}

public data class RpcCall(
    public val method: String,
    public val targetEntity: Int,
    public val arguments: List<RpcArgument>,
    public val reliable: Boolean = true,
)

public object RpcCodec {
    public fun encode(call: RpcCall): ByteArray {
        val writer = BitWriter()
        writer.writeString(call.method)
        writer.writeVarInt(call.targetEntity.toLong())
        writer.writeBoolean(call.reliable)
        writer.writeVarUInt(call.arguments.size.toLong())
        for (argument in call.arguments) {
            when (argument) {
                is RpcArgument.IntArg -> {
                    writer.writeBits(0, 3)
                    writer.writeVarInt(argument.value.toLong())
                }
                is RpcArgument.FloatArg -> {
                    writer.writeBits(1, 3)
                    writer.writeFloat(argument.value)
                }
                is RpcArgument.BoolArg -> {
                    writer.writeBits(2, 3)
                    writer.writeBoolean(argument.value)
                }
                is RpcArgument.StringArg -> {
                    writer.writeBits(3, 3)
                    writer.writeString(argument.value)
                }
                is RpcArgument.Vec3Arg -> {
                    writer.writeBits(4, 3)
                    writer.writeFloat(argument.value.x)
                    writer.writeFloat(argument.value.y)
                    writer.writeFloat(argument.value.z)
                }
            }
        }
        return writer.toByteArray()
    }

    public fun decode(data: ByteArray): RpcCall {
        val reader = BitReader(data)
        val method = reader.readString()
        val target = reader.readVarInt().toInt()
        val reliable = reader.readBoolean()
        val count = reader.readVarUInt().toInt()
        val arguments = mutableListOf<RpcArgument>()
        repeat(count) {
            when (val tag = reader.readBits(3).toInt()) {
                0 -> arguments.add(RpcArgument.IntArg(reader.readVarInt().toInt()))
                1 -> arguments.add(RpcArgument.FloatArg(reader.readFloat()))
                2 -> arguments.add(RpcArgument.BoolArg(reader.readBoolean()))
                3 -> arguments.add(RpcArgument.StringArg(reader.readString()))
                4 ->
                    arguments.add(
                        RpcArgument.Vec3Arg(Vec3(reader.readFloat(), reader.readFloat(), reader.readFloat())),
                    )
                else -> throw IllegalArgumentException("unknown RPC argument tag $tag")
            }
        }
        return RpcCall(method, target, arguments, reliable)
    }
}

/** Dispatch table for RPCs with per-method handlers and call statistics. */
public class RpcDispatcher {
    private val handlers = mutableMapOf<String, (RpcCall) -> Unit>()
    private val callCounts = mutableMapOf<String, Int>()

    public var unknownCallCount: Int = 0
        private set

    public fun register(
        method: String,
        handler: (RpcCall) -> Unit,
    ) {
        handlers[method] = handler
    }

    public fun dispatch(call: RpcCall): Boolean {
        val handler = handlers[call.method]
        if (handler == null) {
            unknownCallCount++
            return false
        }
        callCounts[call.method] = (callCounts[call.method] ?: 0) + 1
        handler(call)
        return true
    }

    public fun dispatchEncoded(data: ByteArray): Boolean = dispatch(RpcCodec.decode(data))

    public fun callCount(method: String): Int = callCounts[method] ?: 0
}

/** Lobby / matchmaking state machine model. */
public enum class LobbyState { WAITING, READY_CHECK, COUNTDOWN, IN_GAME, FINISHED }

public data class LobbyPlayer(
    public val id: Int,
    public val name: String,
    public var ready: Boolean = false,
    public var pingMs: Int = 0,
    public var team: Int = -1,
)

public class Lobby(
    public val maxPlayers: Int = 8,
    public val minPlayers: Int = 2,
    public val countdownTicks: Long = 180L,
) {
    private val players = sortedMapOf<Int, LobbyPlayer>()

    public var state: LobbyState = LobbyState.WAITING
        private set
    public var countdownRemaining: Long = 0L
        private set
    public var hostId: Int = -1
        private set

    public val playerCount: Int get() = players.size

    public fun players(): List<LobbyPlayer> = players.values.toList()

    public fun player(id: Int): LobbyPlayer? = players[id]

    public fun join(
        id: Int,
        name: String,
    ): Boolean {
        if (state != LobbyState.WAITING && state != LobbyState.READY_CHECK) return false
        if (players.size >= maxPlayers || id in players) return false
        players[id] = LobbyPlayer(id, name)
        if (hostId == -1) hostId = id
        assignTeams()
        return true
    }

    public fun leave(id: Int): Boolean {
        val removed = players.remove(id) != null
        if (removed) {
            if (hostId == id) hostId = players.keys.firstOrNull() ?: -1
            if (state == LobbyState.READY_CHECK || state == LobbyState.COUNTDOWN) {
                state = LobbyState.WAITING
                countdownRemaining = 0
            }
            assignTeams()
        }
        return removed
    }

    private fun assignTeams() {
        players.values.forEachIndexed { index, player -> player.team = index % 2 }
    }

    public fun setReady(
        id: Int,
        ready: Boolean,
    ): Boolean {
        val player = players[id] ?: return false
        player.ready = ready
        if (state == LobbyState.WAITING && players.size >= minPlayers && players.values.all { it.ready }) {
            state = LobbyState.READY_CHECK
        } else if (state == LobbyState.READY_CHECK && !players.values.all { it.ready }) {
            state = LobbyState.WAITING
        }
        return true
    }

    /** Host starts the countdown; requires READY_CHECK. */
    public fun startCountdown(byPlayerId: Int): Boolean {
        if (byPlayerId != hostId || state != LobbyState.READY_CHECK) return false
        state = LobbyState.COUNTDOWN
        countdownRemaining = countdownTicks
        return true
    }

    /** Advances lobby timers; returns true on the tick the game starts. */
    public fun tick(): Boolean {
        if (state != LobbyState.COUNTDOWN) return false
        countdownRemaining--
        if (countdownRemaining <= 0) {
            state = LobbyState.IN_GAME
            return true
        }
        return false
    }

    public fun finishGame() {
        if (state == LobbyState.IN_GAME) state = LobbyState.FINISHED
    }

    public fun resetToWaiting() {
        state = LobbyState.WAITING
        countdownRemaining = 0
        players.values.forEach { it.ready = false }
    }

    public fun averagePingMs(): Double = if (players.isEmpty()) 0.0 else players.values.sumOf { it.pingMs }.toDouble() / players.size
}

/**
 * Reliable-ordered channel over an unreliable transport model: sequence
 * numbers, ack bitfield (32 packets), retransmission of unacked payloads.
 * Transport itself is injected by the caller sending returned byte packets.
 */
public class ReliableChannel(
    public val retransmitAfterTicks: Long = 10L,
) {
    private data class Outgoing(
        val sequence: Int,
        val payload: ByteArray,
        var lastSentTick: Long,
    )

    private var nextSequence: Int = 0
    private val unacked = sortedMapOf<Int, Outgoing>()
    private var highestReceived: Int = -1
    private var receivedBitfield: Int = 0
    private val deliveredSequences = mutableSetOf<Int>()
    private var nextExpectedDelivery: Int = 0
    private val reorderBuffer = sortedMapOf<Int, ByteArray>()

    public val unackedCount: Int get() = unacked.size
    public var retransmitCount: Int = 0
        private set

    /** Queues [payload]; returns the packet bytes to send now. */
    public fun send(
        payload: ByteArray,
        nowTick: Long,
    ): ByteArray {
        val sequence = nextSequence++
        unacked[sequence] = Outgoing(sequence, payload, nowTick)
        return encodePacket(sequence, payload)
    }

    private fun encodePacket(
        sequence: Int,
        payload: ByteArray,
    ): ByteArray {
        val writer = BitWriter()
        writer.writeVarUInt(sequence.toLong())
        writer.writeVarInt(highestReceived.toLong())
        writer.writeBits(receivedBitfield.toLong() and 0xFFFFFFFFL, 32)
        writer.writeVarUInt(payload.size.toLong())
        for (byte in payload) writer.writeBits((byte.toInt() and 0xFF).toLong(), 8)
        return writer.toByteArray()
    }

    /** Pure ack packet (empty payload, sequence -1 marker via payload size 0 + flag). */
    public fun ackPacket(): ByteArray {
        val writer = BitWriter()
        writer.writeVarUInt(0xFFFFFFFFL)
        writer.writeVarInt(highestReceived.toLong())
        writer.writeBits(receivedBitfield.toLong() and 0xFFFFFFFFL, 32)
        writer.writeVarUInt(0)
        return writer.toByteArray()
    }

    /**
     * Receives a packet; returns payloads newly deliverable in order.
     * Duplicate/out-of-order packets are handled; acks prune the send queue.
     */
    public fun receive(packet: ByteArray): List<ByteArray> {
        val reader = BitReader(packet)
        val sequenceRaw = reader.readVarUInt()
        val ack = reader.readVarInt().toInt()
        val ackBits = reader.readBits(32).toInt()
        val payloadSize = reader.readVarUInt().toInt()
        val payload = ByteArray(payloadSize) { reader.readBits(8).toByte() }
        processAck(ack, ackBits)
        if (sequenceRaw == 0xFFFFFFFFL) return emptyList()
        val sequence = sequenceRaw.toInt()
        if (sequence in deliveredSequences || sequence in reorderBuffer) return emptyList()
        if (sequence > highestReceived) highestReceived = sequence
        reorderBuffer[sequence] = payload
        val deliverable = mutableListOf<ByteArray>()
        while (nextExpectedDelivery in reorderBuffer) {
            val next = reorderBuffer.remove(nextExpectedDelivery)!!
            deliveredSequences.add(nextExpectedDelivery)
            deliverable.add(next)
            nextExpectedDelivery++
        }
        // Bit i-1 of the ack bitfield = sequence (highestReceived - i) received.
        receivedBitfield = recomputeBitfield(highestReceived)
        return deliverable
    }

    private fun recomputeBitfield(newHighest: Int): Int {
        var bits = 0
        for (i in 1..31) {
            val sequence = newHighest - i
            if (sequence in deliveredSequences || sequence in reorderBuffer) {
                bits = bits or (1 shl (i - 1))
            }
        }
        return bits
    }

    private fun processAck(
        ack: Int,
        ackBits: Int,
    ) {
        if (ack < 0) return
        unacked.remove(ack)
        for (i in 1..31) {
            if (ackBits and (1 shl (i - 1)) != 0) {
                unacked.remove(ack - i)
            }
        }
    }

    /** Packets to retransmit at [nowTick] (unacked past the timeout). */
    public fun retransmissions(nowTick: Long): List<ByteArray> {
        val due = unacked.values.filter { nowTick - it.lastSentTick >= retransmitAfterTicks }
        for (outgoing in due) {
            outgoing.lastSentTick = nowTick
            retransmitCount++
        }
        return due.map { encodePacket(it.sequence, it.payload) }
    }
}

/** Interest management: which entities replicate to a client by distance/priority. */
public object InterestManagement {
    public data class ScoredEntity(
        public val entity: EntitySnapshot,
        public val score: Float,
    )

    /**
     * Selects up to [budget] entities for [viewerPosition]: score falls with
     * distance, boosted by [priorityBoost] per entity and by time since last
     * sent (starvation avoidance) via [ticksSinceSent].
     */
    public fun select(
        entities: List<EntitySnapshot>,
        viewerPosition: Vec3,
        budget: Int,
        maxDistance: Float = 200f,
        priorityBoost: Map<Int, Float> = emptyMap(),
        ticksSinceSent: Map<Int, Long> = emptyMap(),
    ): List<EntitySnapshot> {
        require(budget >= 0) { "budget must be >= 0" }
        val scored =
            entities.mapNotNull { entity ->
                val distance = entity.position.distanceTo(viewerPosition)
                if (distance > maxDistance) return@mapNotNull null
                val distanceScore = 1f / (1f + distance * 0.05f)
                val boost = priorityBoost[entity.entityIndex] ?: 1f
                val starvation = 1f + min((ticksSinceSent[entity.entityIndex] ?: 0L).toFloat() * 0.01f, 2f)
                ScoredEntity(entity, distanceScore * boost * starvation)
            }
        return scored.sortedByDescending { it.score }.take(budget).map { it.entity }
    }

    /** Grid cell key for spatial partitioning of replication. */
    public fun cellKey(
        position: Vec3,
        cellSize: Float,
    ): Triple<Int, Int, Int> {
        require(cellSize > 0f) { "cellSize must be positive" }
        return Triple(
            kotlin.math.floor(position.x / cellSize).toInt(),
            kotlin.math.floor(position.y / cellSize).toInt(),
            kotlin.math.floor(position.z / cellSize).toInt(),
        )
    }

    /** Entities in the 3x3x3 cells around [viewerPosition]. */
    public fun nearbyByGrid(
        entities: List<EntitySnapshot>,
        viewerPosition: Vec3,
        cellSize: Float,
    ): List<EntitySnapshot> {
        val center = cellKey(viewerPosition, cellSize)
        return entities.filter { entity ->
            val cell = cellKey(entity.position, cellSize)
            abs(cell.first - center.first) <= 1 &&
                abs(cell.second - center.second) <= 1 &&
                abs(cell.third - center.third) <= 1
        }
    }
}

/** Lag compensation: rewind entity positions to a past tick for hit tests. */
public class LagCompensator(
    public val historyTicks: Int = 64,
) {
    private val history = sortedMapOf<Long, WorldSnapshot>()

    public fun record(snapshot: WorldSnapshot) {
        history[snapshot.tick] = snapshot
        while (history.size > historyTicks) {
            history.remove(history.keys.first())
        }
    }

    /** Interpolated position of [entityIndex] at fractional [tick], or null. */
    public fun positionAt(
        entityIndex: Int,
        tick: Double,
    ): Vec3? {
        if (history.isEmpty()) return null
        val ticks = history.keys.toList()
        val before = ticks.lastOrNull { it <= tick } ?: ticks.first()
        val after = ticks.firstOrNull { it >= tick } ?: ticks.last()
        val entityBefore = history.getValue(before).byIndex()[entityIndex] ?: return null
        if (before == after) return entityBefore.position
        val entityAfter = history.getValue(after).byIndex()[entityIndex] ?: return entityBefore.position
        val t = ((tick - before) / (after - before)).toFloat().coerceIn(0f, 1f)
        return entityBefore.position.lerp(entityAfter.position, t)
    }

    /** Hitscan test rewound to [tick]: closest entity within [radius] of the ray. */
    public fun raycastAt(
        origin: Vec3,
        direction: Vec3,
        tick: Double,
        radius: Float = 0.5f,
        maxDistance: Float = 100f,
    ): Int? {
        val dir = direction.normalized()
        var bestEntity: Int? = null
        var bestDistance = maxDistance
        val entityIds = history.values.flatMap { snap -> snap.entities.map { it.entityIndex } }.toSet()
        for (id in entityIds) {
            val position = positionAt(id, tick) ?: continue
            val toEntity = position - origin
            val along = toEntity.dot(dir)
            if (along < 0f || along > bestDistance) continue
            val closest = origin + dir * along
            if (closest.distanceTo(position) <= radius) {
                bestEntity = id
                bestDistance = along
            }
        }
        return bestEntity
    }
}

/** Bandwidth estimator: EWMA of bytes/tick with a budget alarm. */
public class BandwidthMeter(
    public val budgetBytesPerSecond: Double,
    public val ticksPerSecond: Double = 60.0,
) {
    private var ewmaBytesPerTick: Double = 0.0
    private var samples: Long = 0

    public fun recordTick(bytes: Int) {
        ewmaBytesPerTick =
            if (samples == 0L) {
                bytes.toDouble()
            } else {
                ewmaBytesPerTick * 0.95 + bytes * 0.05
            }
        samples++
    }

    public fun bytesPerSecond(): Double = ewmaBytesPerTick * ticksPerSecond

    public fun overBudget(): Boolean = bytesPerSecond() > budgetBytesPerSecond

    /** Suggested snapshot rate scale-down factor to fit the budget (<= 1). */
    public fun suggestedRateScale(): Double {
        val current = bytesPerSecond()
        if (current <= budgetBytesPerSecond || current == 0.0) return 1.0
        return budgetBytesPerSecond / current
    }
}

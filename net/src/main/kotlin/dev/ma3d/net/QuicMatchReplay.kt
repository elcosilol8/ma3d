package dev.ma3d.net

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * QUIC-like reliable transport over a simulated UDP link, interest
 * management, field-level delta compression, server anti-cheat validation,
 * MMR matchmaking and deterministic replay with hash chaining. No sockets:
 * time and loss are injected, so every scenario replays exactly in tests.
 * This is a game transport inspired by QUIC (streams, ACK ranges, flow
 * control, congestion window), not an RFC 9000 implementation.
 */

public object QuicVarint {
    public fun encode(value: Long): ByteArray {
        require(value >= 0) { "varint must be >= 0" }
        return when {
            value < 64 -> byteArrayOf(value.toByte())
            value < 16384 -> byteArrayOf((0x40 or (value shr 8).toInt()).toByte(), value.toByte())
            value < 1073741824L ->
                ByteArray(4) { i ->
                    val shift = 24 - i * 8
                    var b = (value shr shift).toInt() and 0xFF
                    if (i == 0) b = b or 0x80
                    b.toByte()
                }
            else ->
                ByteArray(8) { i ->
                    val shift = 56 - i * 8
                    var b = (value shr shift).toInt() and 0xFF
                    if (i == 0) b = b or 0xC0
                    b.toByte()
                }
        }
    }

    /** Returns value and bytes consumed. */
    public fun decode(
        data: ByteArray,
        offset: Int = 0,
    ): Pair<Long, Int> {
        require(offset < data.size) { "varint truncated" }
        val first = data[offset].toInt() and 0xFF
        val length = 1 shl (first shr 6)
        require(offset + length <= data.size) { "varint truncated" }
        var value = (first and 0x3F).toLong()
        for (i in 1 until length) {
            value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
        }
        return value to length
    }

    public fun encodedSize(value: Long): Int =
        when {
            value < 64 -> 1
            value < 16384 -> 2
            value < 1073741824L -> 4
            else -> 8
        }
}

// ---------------------------------------------------------- simulated link

public data class LinkConfig(
    public val latencyMs: Double = 30.0,
    public val jitterMs: Double = 0.0,
    public val lossRate: Double = 0.0,
    public val duplicateRate: Double = 0.0,
    public val reorderRate: Double = 0.0,
    public val seed: Long = 1L,
) {
    init {
        require(latencyMs >= 0.0 && lossRate in 0.0..1.0 && duplicateRate in 0.0..1.0 && reorderRate in 0.0..1.0) {
            "invalid link config"
        }
    }
}

/** Deterministic UDP simulation: latency, jitter, loss, duplication, reorder. */
public class SimulatedUdpLink(
    public val config: LinkConfig = LinkConfig(),
) {
    private data class InFlight(
        val deliverAtMs: Double,
        val sequence: Long,
        val packet: ByteArray,
        val toServer: Boolean,
    )

    private val queue: MutableList<InFlight> = mutableListOf()
    private var sequence: Long = 0L
    private var rngState: Long = config.seed or 1L

    public var nowMs: Double = 0.0
        private set
    public var sentPackets: Long = 0L
        private set
    public var droppedPackets: Long = 0L
        private set
    public var duplicatedPackets: Long = 0L
        private set
    public var deliveredPackets: Long = 0L
        private set

    private fun nextRandom(): Double {
        rngState = rngState xor (rngState shl 13)
        rngState = rngState xor (rngState ushr 7)
        rngState = rngState xor (rngState shl 17)
        return (rngState ushr 40).toDouble() / (1L shl 24).toDouble()
    }

    public fun send(
        packet: ByteArray,
        toServer: Boolean,
    ) {
        sentPackets++
        if (nextRandom() < config.lossRate) {
            droppedPackets++
            return
        }
        var delay = config.latencyMs + (nextRandom() * 2.0 - 1.0) * config.jitterMs
        if (nextRandom() < config.reorderRate) delay += config.latencyMs * 2.0
        queue.add(InFlight(nowMs + max(0.0, delay), sequence++, packet.copyOf(), toServer))
        if (nextRandom() < config.duplicateRate) {
            duplicatedPackets++
            queue.add(InFlight(nowMs + max(0.0, delay) + 1.0, sequence++, packet.copyOf(), toServer))
        }
    }

    /** Advances time; returns (toServer, packet) pairs due by [toMs], in order. */
    public fun advance(toMs: Double): List<Pair<Boolean, ByteArray>> {
        require(toMs >= nowMs) { "link time cannot go backwards" }
        nowMs = toMs
        val due =
            queue
                .filter { it.deliverAtMs <= toMs }
                .sortedWith(compareBy({ it.deliverAtMs }, { it.sequence }))
        queue.removeAll(due.toSet())
        deliveredPackets += due.size
        return due.map { it.toServer to it.packet }
    }

    public val inFlight: Int get() = queue.size
}

// -------------------------------------------------------- QUIC-like layer

public enum class QuicFrameType(
    public val code: Int,
) {
    PADDING(0),
    PING(1),
    ACK(2),
    STREAM(8),
    MAX_DATA(16),
    CONNECTION_CLOSE(28),
    HANDSHAKE_DONE(30),
}

public data class QuicStreamData(
    public val streamId: Long,
    public val offset: Long,
    public val data: ByteArray,
    public val fin: Boolean,
) {
    override fun equals(other: Any?): Boolean =
        other is QuicStreamData &&
            streamId == other.streamId &&
            offset == other.offset &&
            fin == other.fin &&
            data.contentEquals(other.data)

    override fun hashCode(): Int = 31 * streamId.hashCode() + offset.hashCode()
}

/**
 * One endpoint of the QUIC-like transport. Reliable ordered streams with
 * retransmission, ACK ranges, RTT estimation (RFC 6298 style), AIMD
 * congestion window, connection flow control and a 1-RTT-ish handshake.
 * Drive it with [sendStreamData], ship [pollOutgoing] packets over any
 * datagram transport, feed arrivals to [receive], and call [onTick].
 */
public class QuicEndpoint(
    public val isClient: Boolean,
    public val maxDataWindow: Long = 262144L,
    public val initialCongestionWindow: Int = 10,
) {
    public enum class State { IDLE, HANDSHAKING, CONNECTED, CLOSED }

    public var state: State = State.IDLE
        private set

    private var nextPacketNumber: Long = 0L
    private var largestReceived: Long = -1L
    private val receivedPacketNumbers: MutableSet<Long> = mutableSetOf()
    private var ackPending: Boolean = false

    private class SentPacket(
        val number: Long,
        val sentAtMs: Double,
        val frames: List<QuicStreamData>,
        val ackEliciting: Boolean,
        var acked: Boolean = false,
    )

    private val sentPackets: LinkedHashMap<Long, SentPacket> = LinkedHashMap()
    private val outgoing: ArrayDeque<ByteArray> = ArrayDeque()
    private val streamSendOffsets: HashMap<Long, Long> = HashMap()
    private val streamReceiveBuffers: HashMap<Long, HashMap<Long, ByteArray>> = HashMap()
    private val streamReceiveOffsets: HashMap<Long, Long> = HashMap()
    private val streamFinished: MutableSet<Long> = mutableSetOf()
    private val deliveredChunks: ArrayDeque<QuicStreamData> = ArrayDeque()
    private val retransmitQueue: ArrayDeque<QuicStreamData> = ArrayDeque()

    public var smoothedRttMs: Double = 100.0
        private set
    public var rttVariationMs: Double = 50.0
        private set
    public var congestionWindowPackets: Double = initialCongestionWindow.toDouble()
        private set
    public var bytesInFlight: Long = 0L
        private set
    public var retransmissions: Long = 0L
        private set
    public var packetsSent: Long = 0L
        private set
    public var packetsReceived: Long = 0L
        private set
    public var peerMaxData: Long = maxDataWindow
        private set
    private var totalStreamBytesSent: Long = 0L
    private var totalStreamBytesReceived: Long = 0L

    public val inFlightPackets: Int get() = sentPackets.values.count { !it.acked }

    public fun connect(nowMs: Double) {
        check(state == State.IDLE) { "endpoint already started" }
        state = State.HANDSHAKING
        if (isClient) {
            enqueuePacket(nowMs, frames = emptyList(), ackEliciting = true, handshake = true)
        }
    }

    public fun close(nowMs: Double) {
        if (state == State.CLOSED) return
        state = State.CLOSED
        enqueuePacket(nowMs, frames = emptyList(), ackEliciting = false, close = true)
    }

    /** Queues stream bytes; returns bytes accepted under flow control. */
    public fun sendStreamData(
        streamId: Long,
        data: ByteArray,
        fin: Boolean = false,
        nowMs: Double,
    ): Int {
        check(state == State.CONNECTED || state == State.HANDSHAKING) { "endpoint not connected" }
        val allowed = (peerMaxData - totalStreamBytesSent).coerceIn(0L, data.size.toLong()).toInt()
        if (allowed == 0 && data.isNotEmpty()) return 0
        val chunk = data.copyOf(allowed)
        val offset = streamSendOffsets.getOrDefault(streamId, 0L)
        streamSendOffsets[streamId] = offset + allowed
        totalStreamBytesSent += allowed
        enqueuePacket(
            nowMs,
            frames = listOf(QuicStreamData(streamId, offset, chunk, fin && allowed == data.size)),
            ackEliciting = true,
        )
        return allowed
    }

    public fun pollOutgoing(): List<ByteArray> {
        val out = outgoing.toList()
        outgoing.clear()
        return out
    }

    public fun pollDelivered(): List<QuicStreamData> {
        val out = deliveredChunks.toList()
        deliveredChunks.clear()
        return out
    }

    /** Reassembled bytes of a stream received so far, in order. */
    public fun streamBytes(streamId: Long): ByteArray {
        val buffer = streamReceiveBuffers[streamId] ?: return ByteArray(0)
        val contiguous = streamReceiveOffsets.getOrDefault(streamId, 0L).toInt()
        val out = ByteArray(contiguous)
        var written = 0
        var offset = 0L
        while (written < contiguous) {
            val chunk = buffer[offset] ?: break
            val count = min(chunk.size, contiguous - written)
            chunk.copyInto(out, written, 0, count)
            written += count
            offset += chunk.size
        }
        return out
    }

    public fun isStreamFinished(streamId: Long): Boolean = streamId in streamFinished

    public fun receive(
        packet: ByteArray,
        nowMs: Double,
    ) {
        if (state == State.CLOSED || packet.isEmpty()) return
        packetsReceived++
        var cursor = 0
        val (packetNumber, pnBytes) = QuicVarint.decode(packet, cursor)
        cursor += pnBytes
        val isNew = receivedPacketNumbers.add(packetNumber)
        if (packetNumber > largestReceived) largestReceived = packetNumber
        var sawAckEliciting = false
        while (cursor < packet.size) {
            val typeCode = packet[cursor++].toInt() and 0xFF
            when (typeCode) {
                QuicFrameType.PADDING.code -> Unit
                QuicFrameType.PING.code -> sawAckEliciting = true
                QuicFrameType.ACK.code -> {
                    val (largest, b1) = QuicVarint.decode(packet, cursor)
                    cursor += b1
                    val (rangeCount, b2) = QuicVarint.decode(packet, cursor)
                    cursor += b2
                    val acked = mutableSetOf<Long>()
                    var rangeEnd = largest
                    for (r in 0..rangeCount) {
                        val (rangeLength, b3) = QuicVarint.decode(packet, cursor)
                        cursor += b3
                        for (n in (rangeEnd - rangeLength)..rangeEnd) acked.add(n)
                        if (r < rangeCount) {
                            val (gap, b4) = QuicVarint.decode(packet, cursor)
                            cursor += b4
                            rangeEnd = rangeEnd - rangeLength - gap - 2
                        }
                    }
                    onAck(acked, nowMs)
                }
                QuicFrameType.STREAM.code -> {
                    sawAckEliciting = true
                    val (streamId, b1) = QuicVarint.decode(packet, cursor)
                    cursor += b1
                    val (offset, b2) = QuicVarint.decode(packet, cursor)
                    cursor += b2
                    val (length, b3) = QuicVarint.decode(packet, cursor)
                    cursor += b3
                    val fin = cursor < packet.size && packet[cursor++] == 1.toByte()
                    val data = packet.copyOfRange(cursor, min(packet.size, cursor + length.toInt()))
                    cursor += length.toInt()
                    if (isNew) onStreamData(QuicStreamData(streamId, offset, data, fin))
                }
                QuicFrameType.MAX_DATA.code -> {
                    val (value, b1) = QuicVarint.decode(packet, cursor)
                    cursor += b1
                    peerMaxData = max(peerMaxData, value)
                }
                QuicFrameType.CONNECTION_CLOSE.code -> state = State.CLOSED
                QuicFrameType.HANDSHAKE_DONE.code -> {
                    if (state == State.HANDSHAKING) state = State.CONNECTED
                    sawAckEliciting = true
                }
                else -> return
            }
        }
        if (state == State.HANDSHAKING && !isClient) {
            state = State.CONNECTED
            enqueuePacket(nowMs, frames = emptyList(), ackEliciting = true, handshakeDone = true)
        }
        if (sawAckEliciting) ackPending = true
        if (ackPending) {
            ackPending = false
            enqueuePacket(nowMs, frames = emptyList(), ackEliciting = false, includeAck = true)
        }
    }

    private fun onStreamData(chunk: QuicStreamData) {
        val buffer = streamReceiveBuffers.getOrPut(chunk.streamId) { HashMap() }
        if (chunk.offset !in buffer) {
            buffer[chunk.offset] = chunk.data
            totalStreamBytesReceived += chunk.data.size
        }
        var contiguous = streamReceiveOffsets.getOrDefault(chunk.streamId, 0L)
        while (true) {
            val next = buffer[contiguous] ?: break
            deliveredChunks.addLast(QuicStreamData(chunk.streamId, contiguous, next, false))
            contiguous += next.size
        }
        streamReceiveOffsets[chunk.streamId] = contiguous
        if (chunk.fin && contiguous >= chunk.offset + chunk.data.size) {
            streamFinished.add(chunk.streamId)
        }
    }

    private fun onAck(
        acked: Set<Long>,
        nowMs: Double,
    ) {
        var newlyAcked = 0
        for (number in acked) {
            val sent = sentPackets[number] ?: continue
            if (sent.acked) continue
            sent.acked = true
            newlyAcked++
            bytesInFlight = max(0L, bytesInFlight - sent.frames.sumOf { it.data.size.toLong() })
            val rttSample = nowMs - sent.sentAtMs
            if (rttSample >= 0.0) {
                val error = abs(smoothedRttMs - rttSample)
                rttVariationMs = 0.75 * rttVariationMs + 0.25 * error
                smoothedRttMs = 0.875 * smoothedRttMs + 0.125 * rttSample
            }
        }
        if (newlyAcked > 0) {
            // AIMD increase: roughly one packet per window of ACKs.
            congestionWindowPackets += newlyAcked / congestionWindowPackets
            if (state == State.HANDSHAKING && isClient) state = State.CONNECTED
        }
        sentPackets.values.removeAll { it.acked && it.number < (acked.maxOrNull() ?: -1L) - 64 }
    }

    /** Loss detection: packets older than RTO are retransmitted. */
    public fun onTick(nowMs: Double) {
        if (state == State.CLOSED) return
        val rto = smoothedRttMs + 4.0 * rttVariationMs + 10.0
        var lostAny = false
        for (sent in sentPackets.values.toList()) {
            if (!sent.acked && sent.ackEliciting && nowMs - sent.sentAtMs > rto) {
                sentPackets.remove(sent.number)
                bytesInFlight = max(0L, bytesInFlight - sent.frames.sumOf { it.data.size.toLong() })
                for (frame in sent.frames) retransmitQueue.addLast(frame)
                if (sent.frames.isEmpty()) {
                    // Lost handshake/ping packet: re-probe so the peer can ACK.
                    enqueuePacket(nowMs, frames = emptyList(), ackEliciting = true, handshake = true)
                }
                retransmissions++
                lostAny = true
            }
        }
        if (lostAny) {
            congestionWindowPackets = max(2.0, congestionWindowPackets * 0.5)
        }
        while (retransmitQueue.isNotEmpty() && inFlightPackets < congestionWindowPackets.toInt().coerceAtLeast(1)) {
            val frame = retransmitQueue.removeFirst()
            enqueuePacket(nowMs, frames = listOf(frame), ackEliciting = true)
        }
        if (ackPending) {
            ackPending = false
            enqueuePacket(nowMs, frames = emptyList(), ackEliciting = false, includeAck = true)
        }
    }

    private fun enqueuePacket(
        nowMs: Double,
        frames: List<QuicStreamData>,
        ackEliciting: Boolean,
        includeAck: Boolean = false,
        handshake: Boolean = false,
        handshakeDone: Boolean = false,
        close: Boolean = false,
    ) {
        val packetNumber = nextPacketNumber++
        val bytes = mutableListOf<Byte>()

        fun addAll(data: ByteArray) {
            for (b in data) bytes.add(b)
        }
        addAll(QuicVarint.encode(packetNumber))
        if (handshake) bytes.add(QuicFrameType.PING.code.toByte())
        if (handshakeDone) bytes.add(QuicFrameType.HANDSHAKE_DONE.code.toByte())
        if (close) bytes.add(QuicFrameType.CONNECTION_CLOSE.code.toByte())
        if (includeAck && largestReceived >= 0) {
            bytes.add(QuicFrameType.ACK.code.toByte())
            val ranges = ackRanges()
            addAll(QuicVarint.encode(largestReceived))
            addAll(QuicVarint.encode((ranges.size - 1).toLong()))
            for ((index, range) in ranges.withIndex()) {
                addAll(QuicVarint.encode((range.second - range.first).toLong()))
                if (index < ranges.lastIndex) {
                    val gap = range.first - ranges[index + 1].second - 2
                    addAll(QuicVarint.encode(gap.toLong()))
                }
            }
        }
        for (frame in frames) {
            bytes.add(QuicFrameType.STREAM.code.toByte())
            addAll(QuicVarint.encode(frame.streamId))
            addAll(QuicVarint.encode(frame.offset))
            addAll(QuicVarint.encode(frame.data.size.toLong()))
            bytes.add(if (frame.fin) 1 else 0)
            addAll(frame.data)
        }
        // Advertise flow-control window as data is consumed.
        if (totalStreamBytesReceived > 0) {
            bytes.add(QuicFrameType.MAX_DATA.code.toByte())
            addAll(QuicVarint.encode(totalStreamBytesReceived + maxDataWindow))
        }
        val packet = bytes.toByteArray()
        outgoing.addLast(packet)
        packetsSent++
        if (ackEliciting || frames.isNotEmpty()) {
            sentPackets[packetNumber] = SentPacket(packetNumber, nowMs, frames, ackEliciting = true)
            bytesInFlight += frames.sumOf { it.data.size.toLong() }
        }
    }

    private fun ackRanges(): List<Pair<Long, Long>> {
        val sorted = receivedPacketNumbers.sortedDescending()
        val ranges = mutableListOf<Pair<Long, Long>>()
        var start = sorted.first()
        var end = sorted.first()
        for (number in sorted.drop(1)) {
            if (number == start - 1) {
                start = number
            } else {
                ranges.add(start to end)
                start = number
                end = number
            }
        }
        ranges.add(start to end)
        return ranges.take(8)
    }
}

// ------------------------------------------------------- interest management

public data class InterestEntity(
    public val id: Int,
    public val position: Vec3,
    public val radius: Float = 1f,
    public val importance: Float = 1f,
)

public data class InterestUpdate(
    public val entered: List<Int>,
    public val left: List<Int>,
    public val visible: List<Int>,
)

/**
 * Grid-based interest management with enter/leave hysteresis (no boundary
 * flapping) and a per-client update budget prioritised by
 * importance/distance.
 */
public class InterestGrid(
    public val cellSize: Float = 32f,
    public val viewRadius: Float = 96f,
    public val hysteresis: Float = 8f,
) {
    init {
        require(cellSize > 0f && viewRadius > 0f && hysteresis >= 0f) { "invalid interest grid parameters" }
    }

    private val cells: HashMap<Triple<Int, Int, Int>, MutableSet<Int>> = HashMap()
    private val entities: HashMap<Int, InterestEntity> = HashMap()
    private val visibleByClient: HashMap<Int, MutableSet<Int>> = HashMap()

    private fun cellOf(position: Vec3): Triple<Int, Int, Int> =
        Triple(
            kotlin.math.floor(position.x / cellSize).toInt(),
            kotlin.math.floor(position.y / cellSize).toInt(),
            kotlin.math.floor(position.z / cellSize).toInt(),
        )

    public fun upsert(entity: InterestEntity) {
        // Moving an entity must not clear client visibility (hysteresis).
        entities[entity.id]?.let { old -> cells[cellOf(old.position)]?.remove(entity.id) }
        entities[entity.id] = entity
        cells.getOrPut(cellOf(entity.position)) { mutableSetOf() }.add(entity.id)
    }

    public fun remove(id: Int): Boolean {
        val existing = entities.remove(id) ?: return false
        cells[cellOf(existing.position)]?.remove(id)
        for (visible in visibleByClient.values) visible.remove(id)
        return true
    }

    public val entityCount: Int get() = entities.size

    /** Candidate ids from cells overlapped by the view sphere (broad phase). */
    public fun candidates(center: Vec3): List<Int> {
        val reach = viewRadius + hysteresis
        val minCell = cellOf(Vec3(center.x - reach, center.y - reach, center.z - reach))
        val maxCell = cellOf(Vec3(center.x + reach, center.y + reach, center.z + reach))
        val out = mutableListOf<Int>()
        for (x in minCell.first..maxCell.first) {
            for (y in minCell.second..maxCell.second) {
                for (z in minCell.third..maxCell.third) {
                    cells[Triple(x, y, z)]?.let { out.addAll(it) }
                }
            }
        }
        return out
    }

    /**
     * Recomputes visibility for [clientId] at [center]. Entities enter at
     * [viewRadius] and leave only beyond viewRadius + [hysteresis].
     */
    public fun updateClient(
        clientId: Int,
        center: Vec3,
        excludeId: Int = -1,
    ): InterestUpdate {
        val previouslyVisible = visibleByClient.getOrPut(clientId) { mutableSetOf() }
        val nowVisible = mutableSetOf<Int>()
        for (id in candidates(center)) {
            if (id == excludeId) continue
            val entity = entities[id] ?: continue
            val distance = (entity.position - center).length() - entity.radius
            val threshold = if (id in previouslyVisible) viewRadius + hysteresis else viewRadius
            if (distance <= threshold) nowVisible.add(id)
        }
        val entered = (nowVisible - previouslyVisible).sorted()
        val left = (previouslyVisible - nowVisible).sorted()
        previouslyVisible.clear()
        previouslyVisible.addAll(nowVisible)
        return InterestUpdate(entered, left, nowVisible.sorted())
    }

    /** Top-[budget] visible entities for a client, importance/distance first. */
    public fun prioritised(
        clientId: Int,
        center: Vec3,
        budget: Int,
    ): List<Int> {
        require(budget >= 0) { "budget must be >= 0" }
        val visible = visibleByClient[clientId] ?: return emptyList()
        return visible
            .mapNotNull { entities[it] }
            .sortedByDescending { entity ->
                val distance = max((entity.position - center).length(), 1f)
                entity.importance / distance
            }.take(budget)
            .map { it.id }
    }

    public fun forgetClient(clientId: Int) {
        visibleByClient.remove(clientId)
    }
}

// --------------------------------------------------------- delta compression

public sealed interface DeltaValue {
    public data class IntValue(
        public val value: Int,
    ) : DeltaValue

    public data class FloatValue(
        public val value: Float,
    ) : DeltaValue

    public data class BoolValue(
        public val value: Boolean,
    ) : DeltaValue

    public data class StringValue(
        public val value: String,
    ) : DeltaValue

    public data class Vec3Value(
        public val value: Vec3,
    ) : DeltaValue
}

/**
 * Field-level delta compression over named entity fields: only changed
 * fields are encoded, ints as zigzag varints, floats optionally quantised,
 * strings dictionary-coded per packet. Round-trips exactly; quantised
 * floats round-trip within the quantum, which both sides must agree on
 * (it is a protocol constant, not stored per packet).
 */
public object FieldDeltaCodec {
    public fun encode(
        baseline: Map<Int, Map<String, DeltaValue>>,
        current: Map<Int, Map<String, DeltaValue>>,
        floatQuantum: Float = 0f,
    ): ByteArray {
        val writer = BitWriter()
        val dictionary = LinkedHashMap<String, Int>()

        fun dictId(text: String): Int = dictionary.getOrPut(text) { dictionary.size }
        // First pass to build the dictionary deterministically.
        for ((entityId, fields) in current.toSortedMap()) {
            val base = baseline[entityId].orEmpty()
            for ((name, value) in fields.toSortedMap()) {
                if (base[name] != value) {
                    dictId(name)
                    if (value is DeltaValue.StringValue) dictId(value.value)
                }
            }
            for (name in base.keys) if (name !in fields) dictId(name)
        }
        writer.writeVarUInt(dictionary.size.toLong())
        for (text in dictionary.keys) writer.writeString(text)
        val changedEntities =
            current.keys
                .filter { id ->
                    val base = baseline[id].orEmpty()
                    current[id]!!.any { (name, value) -> base[name] != value } ||
                        base.keys.any { it !in current[id]!! }
                }.sorted()
        val removedEntities = baseline.keys.filter { it !in current }.sorted()
        writer.writeVarUInt(changedEntities.size.toLong())
        for (entityId in changedEntities) {
            writer.writeVarInt(entityId.toLong())
            val base = baseline[entityId].orEmpty()
            val fields = current[entityId]!!
            val changed = fields.filter { (name, value) -> base[name] != value }.toSortedMap()
            val removed = base.keys.filter { it !in fields }.sorted()
            writer.writeVarUInt(changed.size.toLong())
            for ((name, value) in changed) {
                writer.writeVarUInt(dictionary[name]!!.toLong())
                writeValue(writer, value, dictionary, floatQuantum)
            }
            writer.writeVarUInt(removed.size.toLong())
            for (name in removed) {
                writer.writeVarUInt(dictionary[name]!!.toLong())
            }
        }
        writer.writeVarUInt(removedEntities.size.toLong())
        for (entityId in removedEntities) writer.writeVarInt(entityId.toLong())
        return writer.toByteArray()
    }

    public fun decode(
        baseline: Map<Int, Map<String, DeltaValue>>,
        data: ByteArray,
        floatQuantum: Float = 0.001f,
    ): Map<Int, Map<String, DeltaValue>> {
        val reader = BitReader(data)
        val dictSize = reader.readVarUInt().toInt()
        val dictionary = (0 until dictSize).map { reader.readString() }
        val result = baseline.mapValues { it.value.toMutableMap() }.toMutableMap()
        val changedCount = reader.readVarUInt().toInt()
        val pending = mutableListOf<Triple<Int, List<Pair<String, DeltaValue>>, List<String>>>()
        repeat(changedCount) {
            val entityId = reader.readVarInt().toInt()
            val fieldCount = reader.readVarUInt().toInt()
            val fields = mutableListOf<Pair<String, DeltaValue>>()
            repeat(fieldCount) {
                val name = dictionary[reader.readVarUInt().toInt()]
                fields.add(name to readValue(reader, dictionary, floatQuantum))
            }
            val removedCount = reader.readVarUInt().toInt()
            val removed = (0 until removedCount).map { dictionary[reader.readVarUInt().toInt()] }
            pending.add(Triple(entityId, fields, removed))
        }
        val removedEntities = (0 until reader.readVarUInt().toInt()).map { reader.readVarInt().toInt() }
        for ((entityId, fields, removed) in pending) {
            val target = result.getOrPut(entityId) { mutableMapOf() }
            for ((name, value) in fields) target[name] = value
            for (name in removed) target.remove(name)
        }
        for (entityId in removedEntities) result.remove(entityId)
        return result
    }

    private fun writeValue(
        writer: BitWriter,
        value: DeltaValue,
        dictionary: Map<String, Int>,
        floatQuantum: Float,
    ) {
        when (value) {
            is DeltaValue.IntValue -> {
                writer.writeBits(0, 3)
                writer.writeVarInt(value.value.toLong())
            }
            is DeltaValue.FloatValue -> {
                writer.writeBits(1, 3)
                if (floatQuantum > 0f) {
                    writer.writeBoolean(true)
                    writer.writeVarInt(kotlin.math.round(value.value / floatQuantum).toLong())
                } else {
                    writer.writeBoolean(false)
                    writer.writeFloat(value.value)
                }
            }
            is DeltaValue.BoolValue -> {
                writer.writeBits(2, 3)
                writer.writeBoolean(value.value)
            }
            is DeltaValue.StringValue -> {
                writer.writeBits(3, 3)
                writer.writeVarUInt(dictionary[value.value]!!.toLong())
            }
            is DeltaValue.Vec3Value -> {
                writer.writeBits(4, 3)
                if (floatQuantum > 0f) {
                    writer.writeBoolean(true)
                    writer.writeVarInt(kotlin.math.round(value.value.x / floatQuantum).toLong())
                    writer.writeVarInt(kotlin.math.round(value.value.y / floatQuantum).toLong())
                    writer.writeVarInt(kotlin.math.round(value.value.z / floatQuantum).toLong())
                } else {
                    writer.writeBoolean(false)
                    writer.writeFloat(value.value.x)
                    writer.writeFloat(value.value.y)
                    writer.writeFloat(value.value.z)
                }
            }
        }
    }

    private fun readValue(
        reader: BitReader,
        dictionary: List<String>,
        floatQuantum: Float,
    ): DeltaValue =
        when (reader.readBits(3).toInt()) {
            0 -> DeltaValue.IntValue(reader.readVarInt().toInt())
            1 -> {
                val quantised = reader.readBoolean()
                if (quantised) {
                    DeltaValue.FloatValue(reader.readVarInt().toFloat() * floatQuantum)
                } else {
                    DeltaValue.FloatValue(reader.readFloat())
                }
            }
            2 -> DeltaValue.BoolValue(reader.readBoolean())
            3 -> DeltaValue.StringValue(dictionary[reader.readVarUInt().toInt()])
            4 -> {
                val quantised = reader.readBoolean()
                if (quantised) {
                    DeltaValue.Vec3Value(
                        Vec3(
                            reader.readVarInt().toFloat() * floatQuantum,
                            reader.readVarInt().toFloat() * floatQuantum,
                            reader.readVarInt().toFloat() * floatQuantum,
                        ),
                    )
                } else {
                    DeltaValue.Vec3Value(Vec3(reader.readFloat(), reader.readFloat(), reader.readFloat()))
                }
            }
            else -> throw IllegalArgumentException("unknown delta value tag")
        }
}

// -------------------------------------------------------------- anti-cheat

public enum class ViolationKind { SPEED, TELEPORT, FIRE_RATE, IMPOSSIBLE_TURN, STAT_OUT_OF_RANGE, INPUT_FLOOD }

public data class Violation(
    public val playerId: Int,
    public val kind: ViolationKind,
    public val tick: Long,
    public val detail: String,
    public val severity: Float,
)

public data class PlayerClaim(
    public val playerId: Int,
    public val tick: Long,
    public val position: Vec3,
    public val yawRadians: Float,
    public val fired: Boolean = false,
    public val health: Int = 100,
)

/**
 * Server-side plausibility validation: movement speed and teleport checks
 * against the last accepted state, fire-rate limiting, turn-rate limits,
 * stat ranges and input flooding. Produces scored violations; the game
 * decides thresholds (kick/ban) — this class never punishes by itself.
 */
public class AntiCheatValidator(
    public val maxSpeedUnitsPerSecond: Float = 12f,
    public val tickRate: Int = 60,
    public val maxFireRatePerSecond: Float = 12f,
    public val maxTurnRadiansPerSecond: Float = 25f,
    public val speedTolerance: Float = 1.25f,
) {
    private class PlayerState(
        var lastAccepted: PlayerClaim,
        var lastFireTick: Long = -1000L,
        var violations: MutableList<Violation> = mutableListOf(),
        var inputTimestamps: ArrayDeque<Long> = ArrayDeque(),
    )

    private val players: HashMap<Int, PlayerState> = HashMap()

    public fun register(claim: PlayerClaim) {
        players[claim.playerId] = PlayerState(claim)
    }

    public fun forget(playerId: Int) {
        players.remove(playerId)
    }

    /** Validates one claim; returns violations found (empty = accepted). */
    public fun validate(claim: PlayerClaim): List<Violation> {
        val state = players[claim.playerId]
        if (state == null) {
            register(claim)
            return emptyList()
        }
        val found = mutableListOf<Violation>()
        val last = state.lastAccepted
        val deltaTicks = claim.tick - last.tick
        if (deltaTicks <= 0L) {
            found.add(Violation(claim.playerId, ViolationKind.INPUT_FLOOD, claim.tick, "non-increasing tick", 0.5f))
            return record(state, found)
        }
        val deltaSeconds = deltaTicks.toFloat() / tickRate
        val distance = (claim.position - last.position).length()
        val maxDistance = maxSpeedUnitsPerSecond * speedTolerance * deltaSeconds
        if (distance > maxDistance * 4f) {
            found.add(
                Violation(
                    claim.playerId,
                    ViolationKind.TELEPORT,
                    claim.tick,
                    "moved %.2f in %.3fs".format(distance, deltaSeconds),
                    1f,
                ),
            )
        } else if (distance > maxDistance) {
            found.add(
                Violation(
                    claim.playerId,
                    ViolationKind.SPEED,
                    claim.tick,
                    "speed %.2f > %.2f".format(distance / deltaSeconds, maxSpeedUnitsPerSecond * speedTolerance),
                    (distance / maxDistance - 1f).coerceIn(0.1f, 1f),
                ),
            )
        }
        var yawDelta = abs(claim.yawRadians - last.yawRadians) % (2f * Math.PI.toFloat())
        if (yawDelta > Math.PI) yawDelta = 2f * Math.PI.toFloat() - yawDelta
        if (yawDelta > maxTurnRadiansPerSecond * deltaSeconds && deltaTicks > 1) {
            found.add(
                Violation(
                    claim.playerId,
                    ViolationKind.IMPOSSIBLE_TURN,
                    claim.tick,
                    "turned %.2f rad in %.3fs".format(yawDelta, deltaSeconds),
                    0.6f,
                ),
            )
        }
        if (claim.fired) {
            val minIntervalTicks = tickRate / maxFireRatePerSecond
            if (claim.tick - state.lastFireTick < minIntervalTicks) {
                found.add(
                    Violation(
                        claim.playerId,
                        ViolationKind.FIRE_RATE,
                        claim.tick,
                        "fire interval ${claim.tick - state.lastFireTick} ticks < $minIntervalTicks",
                        0.8f,
                    ),
                )
            } else {
                state.lastFireTick = claim.tick
            }
        }
        if (claim.health !in 0..100 || !claim.position.isFinite()) {
            found.add(
                Violation(
                    claim.playerId,
                    ViolationKind.STAT_OUT_OF_RANGE,
                    claim.tick,
                    "health=${claim.health} position=${claim.position}",
                    1f,
                ),
            )
        }
        state.inputTimestamps.addLast(claim.tick)
        while (state.inputTimestamps.isNotEmpty() && claim.tick - state.inputTimestamps.first() > tickRate) {
            state.inputTimestamps.removeFirst()
        }
        if (state.inputTimestamps.size > tickRate * 2) {
            found.add(Violation(claim.playerId, ViolationKind.INPUT_FLOOD, claim.tick, "input flood", 0.7f))
        }
        if (found.none { it.kind == ViolationKind.TELEPORT || it.kind == ViolationKind.STAT_OUT_OF_RANGE }) {
            state.lastAccepted = claim
        }
        return record(state, found)
    }

    private fun record(
        state: PlayerState,
        found: List<Violation>,
    ): List<Violation> {
        state.violations.addAll(found)
        return found
    }

    public fun violations(playerId: Int): List<Violation> = players[playerId]?.violations?.toList() ?: emptyList()

    /** Accumulated severity score; games typically kick above a threshold. */
    public fun suspicionScore(playerId: Int): Float = violations(playerId).sumOf { it.severity.toDouble() }.toFloat()

    /**
     * Lag-compensated hit validation: was [targetPosition] (rewound to the
     * shooter's view tick) within [hitRadius] of the shot ray?
     */
    public fun validateHit(
        shotOrigin: Vec3,
        shotDirection: Vec3,
        rewoundTargetPosition: Vec3,
        hitRadius: Float,
        maxRange: Float = 200f,
    ): Boolean {
        val direction = shotDirection.normalizedOrZeroNet()
        if (direction == Vec3.ZERO) return false
        val toTarget = rewoundTargetPosition - shotOrigin
        val along = toTarget.dot(direction)
        if (along < 0f || along > maxRange) return false
        val closest = shotOrigin + direction * along
        return (rewoundTargetPosition - closest).length() <= hitRadius
    }
}

internal fun Vec3.normalizedOrZeroNet(): Vec3 {
    val len = length()
    return if (len > 1e-9f) this / len else Vec3.ZERO
}

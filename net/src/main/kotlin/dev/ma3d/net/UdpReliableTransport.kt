package dev.ma3d.net

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import kotlin.math.max
import kotlin.math.min

// Reliable UDP transport: the layer under replication, RPC and matchmaking.
//
// Games send four kinds of traffic and each wants different guarantees, so
// the endpoint offers four channels over one UDP socket: unreliable
// (snapshots, superseded by the next), unreliable-sequenced (voice, latest
// wins), reliable-unordered (events) and reliable-ordered (RPC, chat, input
// logs). Reliability is selective-repeat with an ack + 32-bit ack bitfield
// piggybacked on every packet, Jacobson/Karels RTO estimation with Karn's
// algorithm, AIMD congestion window and optional pacing. The endpoint is a
// pure state machine over injected time — [update] returns datagrams to
// send, [receive] consumes datagrams — so loss, reordering and duplication
// are unit-testable without sockets; [UdpSocketTransport] is the thin real
// socket adapter the dedicated server and clients use.

public enum class ChannelKind(
    public val id: Int,
    public val reliable: Boolean,
    public val ordered: Boolean,
) {
    UNRELIABLE(0, reliable = false, ordered = false),
    UNRELIABLE_SEQUENCED(1, reliable = false, ordered = true),
    RELIABLE_UNORDERED(2, reliable = true, ordered = false),
    RELIABLE_ORDERED(3, reliable = true, ordered = true),
    ;

    public companion object {
        public fun byId(id: Int): ChannelKind? = entries.firstOrNull { it.id == id }
    }
}

public data class UdpTransportConfig(
    public val maxDatagramBytes: Int = 1200,
    public val initialRtoMs: Double = 200.0,
    public val minRtoMs: Double = 50.0,
    public val maxRtoMs: Double = 4000.0,
    public val initialCongestionWindowPackets: Double = 16.0,
    public val maxCongestionWindowPackets: Double = 256.0,
    /** 0 disables pacing; otherwise a token bucket caps send rate. */
    public val pacingBytesPerSecond: Double = 0.0,
    public val maxMessageBytes: Int = 256 * 1024,
    public val reassemblyTimeoutMs: Double = 5000.0,
    public val initialPacketSequence: Int = 0,
) {
    init {
        require(maxDatagramBytes >= 64) { "maxDatagramBytes too small for header + payload" }
        require(minRtoMs > 0.0 && maxRtoMs >= minRtoMs) { "invalid RTO bounds" }
        require(initialRtoMs in minRtoMs..maxRtoMs) { "initialRtoMs outside bounds" }
        require(initialCongestionWindowPackets >= 1.0) { "congestion window must be >= 1 packet" }
        require(maxMessageBytes > 0) { "maxMessageBytes must be positive" }
    }

    /** Payload bytes available per datagram after the fixed header. */
    public val maxPayloadBytes: Int get() = maxDatagramBytes - HEADER_BYTES

    public companion object {
        public const val HEADER_BYTES: Int = 24
    }
}

/** One application message delivered to the game, in channel order rules. */
public class DeliveredMessage(
    public val channel: ChannelKind,
    public val messageId: Int,
    public val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is DeliveredMessage &&
            channel == other.channel &&
            messageId == other.messageId &&
            payload.contentEquals(other.payload)

    override fun hashCode(): Int = 31 * (31 * channel.hashCode() + messageId) + payload.contentHashCode()

    override fun toString(): String = "DeliveredMessage($channel id=$messageId bytes=${payload.size})"
}

public data class UdpTransportStats(
    public val packetsSent: Long,
    public val packetsReceived: Long,
    public val retransmissions: Long,
    public val messagesDelivered: Long,
    public val duplicatesDropped: Long,
    public val staleDropped: Long,
    public val malformedDropped: Long,
    public val bytesSent: Long,
    public val bytesReceived: Long,
    public val smoothedRttMs: Double,
    public val rtoMs: Double,
    public val congestionWindowPackets: Double,
    public val unackedPackets: Int,
)

/** Serial-number comparison (RFC 1982 style) for wrapping sequences. */
public object SequenceMath {
    /** Positive when [a] is after [b], negative when before, 0 when equal. */
    public fun difference(
        a: Int,
        b: Int,
    ): Int = a - b

    public fun isAfter(
        a: Int,
        b: Int,
    ): Boolean = difference(a, b) > 0

    public fun isAfterOrEqual(
        a: Int,
        b: Int,
    ): Boolean = difference(a, b) >= 0
}

/**
 * Wire header, 24 bytes little-endian:
 * magic u16, version u8, channel u8, packetSeq i32, ack i32, ackBits i32,
 * messageId i32, fragmentIndex u16, fragmentCount u16.
 * Channel 255 marks a pure-ack packet with no payload.
 */
public object UdpPacketCodec {
    public const val MAGIC: Int = 0x4D33
    public const val VERSION: Int = 1
    public const val ACK_ONLY_CHANNEL: Int = 255

    public class Packet(
        public val channelId: Int,
        public val packetSequence: Int,
        public val ack: Int,
        public val ackBits: Int,
        public val messageId: Int,
        public val fragmentIndex: Int,
        public val fragmentCount: Int,
        public val payload: ByteArray,
    )

    public fun encode(packet: Packet): ByteArray {
        val out = ByteArray(UdpTransportConfig.HEADER_BYTES + packet.payload.size)
        putShort(out, 0, MAGIC)
        out[2] = VERSION.toByte()
        out[3] = packet.channelId.toByte()
        putInt(out, 4, packet.packetSequence)
        putInt(out, 8, packet.ack)
        putInt(out, 12, packet.ackBits)
        putInt(out, 16, packet.messageId)
        putShort(out, 20, packet.fragmentIndex)
        putShort(out, 22, packet.fragmentCount)
        packet.payload.copyInto(out, UdpTransportConfig.HEADER_BYTES)
        return out
    }

    /** Returns null for malformed datagrams; never throws on network input. */
    public fun decode(bytes: ByteArray): Packet? {
        if (bytes.size < UdpTransportConfig.HEADER_BYTES) return null
        if (getShort(bytes, 0) != MAGIC) return null
        if (bytes[2].toInt() != VERSION) return null
        val channelId = bytes[3].toInt() and 0xFF
        if (channelId != ACK_ONLY_CHANNEL && ChannelKind.byId(channelId) == null) return null
        val fragmentIndex = getShort(bytes, 20)
        val fragmentCount = getShort(bytes, 22)
        if (channelId != ACK_ONLY_CHANNEL) {
            if (fragmentCount < 1 || fragmentIndex !in 0 until fragmentCount) return null
        }
        return Packet(
            channelId = channelId,
            packetSequence = getInt(bytes, 4),
            ack = getInt(bytes, 8),
            ackBits = getInt(bytes, 12),
            messageId = getInt(bytes, 16),
            fragmentIndex = fragmentIndex,
            fragmentCount = fragmentCount,
            payload = bytes.copyOfRange(UdpTransportConfig.HEADER_BYTES, bytes.size),
        )
    }

    private fun putShort(
        out: ByteArray,
        offset: Int,
        value: Int,
    ) {
        out[offset] = (value and 0xFF).toByte()
        out[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putInt(
        out: ByteArray,
        offset: Int,
        value: Int,
    ) {
        for (i in 0 until 4) out[offset + i] = ((value ushr (8 * i)) and 0xFF).toByte()
    }

    private fun getShort(
        bytes: ByteArray,
        offset: Int,
    ): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun getInt(
        bytes: ByteArray,
        offset: Int,
    ): Int {
        var value = 0
        for (i in 0 until 4) value = value or ((bytes[offset + i].toInt() and 0xFF) shl (8 * i))
        return value
    }
}

/**
 * One peer endpoint. Time is injected in milliseconds (monotonic); the game
 * loop calls [update] each tick and transmits what it returns, and feeds
 * inbound datagrams to [receive]. All ordering, dedup and retransmission
 * decisions are functions of that injected time, so tests replay exact
 * loss/reorder scenarios deterministically.
 */
public class ReliableUdpEndpoint(
    public val config: UdpTransportConfig = UdpTransportConfig(),
) {
    private class OutgoingPacket(
        val channel: ChannelKind,
        val messageId: Int,
        val fragmentIndex: Int,
        val fragmentCount: Int,
        val payload: ByteArray,
    ) {
        var packetSequence: Int = 0
        var lastSentMs: Double = -1.0
        var firstSentMs: Double = -1.0
        var transmissions: Int = 0
        var acked: Boolean = false
    }

    private class Reassembly(
        val channel: ChannelKind,
        val messageId: Int,
        val fragmentCount: Int,
        val firstSeenMs: Double,
    ) {
        val fragments: Array<ByteArray?> = arrayOfNulls(fragmentCount)
        var received: Int = 0
        var totalBytes: Int = 0

        fun isComplete(): Boolean = received == fragmentCount

        fun assemble(): ByteArray {
            val out = ByteArray(totalBytes)
            var offset = 0
            for (fragment in fragments) {
                val bytes = fragment ?: continue
                bytes.copyInto(out, offset)
                offset += bytes.size
            }
            return out
        }
    }

    private var nextPacketSequence: Int = config.initialPacketSequence
    private val nextMessageId: IntArray = IntArray(ChannelKind.entries.size)
    private val sendQueue: ArrayDeque<OutgoingPacket> = ArrayDeque()
    private val unacked: LinkedHashMap<Int, OutgoingPacket> = LinkedHashMap()

    private var highestReceivedSequence: Int? = null
    private val receivedSequences: MutableSet<Int> = mutableSetOf()
    private var ackPending: Boolean = false

    private val reassemblies: LinkedHashMap<Long, Reassembly> = LinkedHashMap()
    private val deliveredReliableIds: Array<MutableSet<Int>> =
        Array(ChannelKind.entries.size) { mutableSetOf() }
    private var nextOrderedMessageId: Int = 0
    private val orderedBuffer: MutableMap<Int, DeliveredMessage> = mutableMapOf()
    private var lastSequencedMessageId: Int? = null

    private var smoothedRttMs: Double = config.initialRtoMs
    private var rttVariationMs: Double = config.initialRtoMs / 2.0
    private var rtoMs: Double = config.initialRtoMs
    private var congestionWindow: Double = config.initialCongestionWindowPackets
    private var pacingTokens: Double = config.maxDatagramBytes.toDouble()
    private var lastUpdateMs: Double? = null
    private var lossEventInWindow: Boolean = false

    private var packetsSent: Long = 0L
    private var packetsReceived: Long = 0L
    private var retransmissions: Long = 0L
    private var messagesDelivered: Long = 0L
    private var duplicatesDropped: Long = 0L
    private var staleDropped: Long = 0L
    private var malformedDropped: Long = 0L
    private var bytesSent: Long = 0L
    private var bytesReceived: Long = 0L

    /** Queues [payload] on [channel]; fragments transparently over the MTU. */
    public fun send(
        channel: ChannelKind,
        payload: ByteArray,
    ): Int {
        require(payload.size <= config.maxMessageBytes) {
            "message of ${payload.size} bytes exceeds maxMessageBytes ${config.maxMessageBytes}"
        }
        val messageId = nextMessageId[channel.id]++
        val fragmentPayload = config.maxPayloadBytes
        val fragmentCount = max(1, (payload.size + fragmentPayload - 1) / fragmentPayload)
        require(fragmentCount <= 0xFFFF) { "message needs too many fragments" }
        for (index in 0 until fragmentCount) {
            val start = index * fragmentPayload
            val end = min(payload.size, start + fragmentPayload)
            sendQueue.addLast(
                OutgoingPacket(
                    channel = channel,
                    messageId = messageId,
                    fragmentIndex = index,
                    fragmentCount = fragmentCount,
                    payload = payload.copyOfRange(start, end),
                ),
            )
        }
        return messageId
    }

    public val queuedPackets: Int get() = sendQueue.size

    public val unackedCount: Int get() = unacked.values.count { !it.acked && it.channel.reliable }

    /** True when every reliable message queued so far has been acknowledged. */
    public fun isIdle(): Boolean = sendQueue.isEmpty() && unackedCount == 0

    /**
     * Produces datagrams to transmit at [nowMs]: retransmissions of timed-out
     * reliable packets first, then new packets while the congestion window
     * and pacing budget allow, then a pure ack if one is owed.
     */
    public fun update(nowMs: Double): List<ByteArray> {
        refillPacing(nowMs)
        val out = mutableListOf<ByteArray>()
        for (packet in unacked.values.filter { !it.acked && it.channel.reliable }) {
            val backoff = rtoMs * (1 shl min(packet.transmissions - 1, 4)).toDouble()
            if (packet.lastSentMs >= 0.0 && nowMs - packet.lastSentMs >= backoff) {
                if (!spendPacing(packet.payload.size + UdpTransportConfig.HEADER_BYTES)) break
                out.add(transmit(packet, nowMs, isRetransmission = true))
                onLossEvent()
            }
        }
        while (sendQueue.isNotEmpty()) {
            val inFlight = unacked.values.count { !it.acked }
            if (inFlight >= congestionWindow.toInt().coerceAtLeast(1)) break
            val packet = sendQueue.first()
            if (!spendPacing(packet.payload.size + UdpTransportConfig.HEADER_BYTES)) break
            sendQueue.removeFirst()
            out.add(transmit(packet, nowMs, isRetransmission = false))
        }
        if (ackPending && out.isEmpty()) {
            out.add(encodePacket(UdpPacketCodec.ACK_ONLY_CHANNEL, 0, 0, 0, ByteArray(0)))
            packetsSent++
        }
        if (out.isNotEmpty()) ackPending = false
        expireReassemblies(nowMs)
        return out
    }

    private fun transmit(
        packet: OutgoingPacket,
        nowMs: Double,
        isRetransmission: Boolean,
    ): ByteArray {
        packet.packetSequence = nextPacketSequence++
        if (packet.firstSentMs < 0.0) packet.firstSentMs = nowMs
        packet.lastSentMs = nowMs
        packet.transmissions++
        unacked[packet.packetSequence] = packet
        if (isRetransmission) retransmissions++
        packetsSent++
        val bytes =
            encodePacket(
                packet.channel.id,
                packet.messageId,
                packet.fragmentIndex,
                packet.fragmentCount,
                packet.payload,
                packet.packetSequence,
            )
        bytesSent += bytes.size
        return bytes
    }

    private fun encodePacket(
        channelId: Int,
        messageId: Int,
        fragmentIndex: Int,
        fragmentCount: Int,
        payload: ByteArray,
        sequence: Int = nextPacketSequence++,
    ): ByteArray {
        val ack = highestReceivedSequence ?: NO_ACK
        var ackBits = 0
        if (highestReceivedSequence != null) {
            for (i in 1..32) {
                if ((ack - i) in receivedSequences) {
                    ackBits = ackBits or (1 shl (i - 1))
                }
            }
        }
        return UdpPacketCodec.encode(
            UdpPacketCodec.Packet(
                channelId = channelId,
                packetSequence = sequence,
                ack = ack,
                ackBits = ackBits,
                messageId = messageId,
                fragmentIndex = fragmentIndex,
                fragmentCount = fragmentCount,
                payload = payload,
            ),
        )
    }

    /**
     * Consumes one inbound datagram at [nowMs]; returns messages that became
     * deliverable (possibly several when an ordered gap fills, possibly none
     * for duplicates, stale sequenced packets and pure acks).
     */
    public fun receive(
        datagram: ByteArray,
        nowMs: Double,
    ): List<DeliveredMessage> {
        val packet = UdpPacketCodec.decode(datagram)
        if (packet == null) {
            malformedDropped++
            return emptyList()
        }
        packetsReceived++
        bytesReceived += datagram.size
        processAcks(packet, nowMs)
        if (packet.channelId == UdpPacketCodec.ACK_ONLY_CHANNEL) return emptyList()
        val channel = ChannelKind.byId(packet.channelId) ?: return emptyList()
        recordReceivedSequence(packet.packetSequence)
        if (channel.reliable) ackPending = true
        val message = reassemble(packet, channel, nowMs) ?: return emptyList()
        return deliver(channel, message)
    }

    private fun recordReceivedSequence(sequence: Int) {
        receivedSequences.add(sequence)
        val highest = highestReceivedSequence
        if (highest == null || SequenceMath.isAfter(sequence, highest)) {
            highestReceivedSequence = sequence
        }
        val cutoff = (highestReceivedSequence ?: sequence) - 64
        receivedSequences.removeAll { SequenceMath.difference(it, cutoff) < 0 }
    }

    private fun processAcks(
        packet: UdpPacketCodec.Packet,
        nowMs: Double,
    ) {
        val ackedSequences = mutableListOf<Int>()
        if (packet.ack == NO_ACK) return
        if (packet.ack in unacked) ackedSequences.add(packet.ack)
        for (i in 1..32) {
            if (packet.ackBits and (1 shl (i - 1)) != 0) {
                val sequence = packet.ack - i
                if (sequence in unacked) ackedSequences.add(sequence)
            }
        }
        for (sequence in ackedSequences) {
            val outgoing = unacked[sequence] ?: continue
            if (outgoing.acked) continue
            outgoing.acked = true
            // Karn: only unambiguous (never retransmitted) packets sample RTT.
            if (outgoing.transmissions == 1 && outgoing.firstSentMs >= 0.0) {
                sampleRtt(nowMs - outgoing.firstSentMs)
            }
            congestionWindow =
                min(
                    config.maxCongestionWindowPackets,
                    congestionWindow + 1.0 / congestionWindow,
                )
        }
        // Prune fully-acked history, keeping a window for duplicate acks.
        val acked = unacked.entries.filter { it.value.acked }.map { it.key }
        if (acked.size > 256) {
            acked.take(acked.size - 256).forEach { unacked.remove(it) }
        }
        if (ackedSequences.isNotEmpty()) lossEventInWindow = false
    }

    private fun sampleRtt(sampleMs: Double) {
        if (sampleMs <= 0.0) return
        val error = kotlin.math.abs(smoothedRttMs - sampleMs)
        rttVariationMs = 0.75 * rttVariationMs + 0.25 * error
        smoothedRttMs = 0.875 * smoothedRttMs + 0.125 * sampleMs
        rtoMs = (smoothedRttMs + 4.0 * rttVariationMs).coerceIn(config.minRtoMs, config.maxRtoMs)
    }

    private fun onLossEvent() {
        if (lossEventInWindow) return
        lossEventInWindow = true
        congestionWindow = max(1.0, congestionWindow / 2.0)
    }

    private fun reassemble(
        packet: UdpPacketCodec.Packet,
        channel: ChannelKind,
        nowMs: Double,
    ): DeliveredMessage? {
        if (packet.fragmentCount == 1) {
            return DeliveredMessage(channel, packet.messageId, packet.payload)
        }
        val key = (channel.id.toLong() shl 32) or (packet.messageId.toLong() and 0xFFFFFFFFL)
        val reassembly =
            reassemblies.getOrPut(key) {
                Reassembly(channel, packet.messageId, packet.fragmentCount, nowMs)
            }
        if (reassembly.fragmentCount != packet.fragmentCount) {
            malformedDropped++
            return null
        }
        if (reassembly.fragments[packet.fragmentIndex] == null) {
            reassembly.fragments[packet.fragmentIndex] = packet.payload
            reassembly.received++
            reassembly.totalBytes += packet.payload.size
            if (reassembly.totalBytes > config.maxMessageBytes) {
                reassemblies.remove(key)
                malformedDropped++
                return null
            }
        }
        if (!reassembly.isComplete()) return null
        reassemblies.remove(key)
        return DeliveredMessage(channel, packet.messageId, reassembly.assemble())
    }

    private fun deliver(
        channel: ChannelKind,
        message: DeliveredMessage,
    ): List<DeliveredMessage> =
        when (channel) {
            ChannelKind.UNRELIABLE -> listOf(countDelivered(message))
            ChannelKind.UNRELIABLE_SEQUENCED -> {
                val last = lastSequencedMessageId
                if (last != null && !SequenceMath.isAfter(message.messageId, last)) {
                    staleDropped++
                    emptyList()
                } else {
                    lastSequencedMessageId = message.messageId
                    listOf(countDelivered(message))
                }
            }
            ChannelKind.RELIABLE_UNORDERED -> {
                if (!deliveredReliableIds[channel.id].add(message.messageId)) {
                    duplicatesDropped++
                    emptyList()
                } else {
                    listOf(countDelivered(message))
                }
            }
            ChannelKind.RELIABLE_ORDERED -> deliverOrdered(message)
        }

    private fun deliverOrdered(message: DeliveredMessage): List<DeliveredMessage> {
        if (SequenceMath.difference(message.messageId, nextOrderedMessageId) < 0) {
            duplicatesDropped++
            return emptyList()
        }
        if (message.messageId != nextOrderedMessageId) {
            if (orderedBuffer.put(message.messageId, message) != null) {
                duplicatesDropped++
            }
            return emptyList()
        }
        val out = mutableListOf(countDelivered(message))
        nextOrderedMessageId++
        while (true) {
            val next = orderedBuffer.remove(nextOrderedMessageId) ?: break
            out.add(countDelivered(next))
            nextOrderedMessageId++
        }
        return out
    }

    private fun countDelivered(message: DeliveredMessage): DeliveredMessage {
        messagesDelivered++
        return message
    }

    private fun expireReassemblies(nowMs: Double) {
        val expired =
            reassemblies.entries
                .filter { nowMs - it.value.firstSeenMs > config.reassemblyTimeoutMs }
                .map { it.key }
        expired.forEach { reassemblies.remove(it) }
    }

    private fun refillPacing(nowMs: Double) {
        val last = lastUpdateMs
        lastUpdateMs = nowMs
        if (config.pacingBytesPerSecond <= 0.0 || last == null) return
        val elapsedSeconds = max(0.0, nowMs - last) / 1000.0
        val burstCap = max(config.maxDatagramBytes.toDouble(), config.pacingBytesPerSecond * 0.1)
        pacingTokens = min(burstCap, pacingTokens + elapsedSeconds * config.pacingBytesPerSecond)
    }

    private fun spendPacing(bytes: Int): Boolean {
        if (config.pacingBytesPerSecond <= 0.0) return true
        if (pacingTokens < bytes) return false
        pacingTokens -= bytes
        return true
    }

    public companion object {
        /** Ack field value meaning "nothing received yet". */
        public const val NO_ACK: Int = Int.MIN_VALUE
    }

    public fun stats(): UdpTransportStats =
        UdpTransportStats(
            packetsSent = packetsSent,
            packetsReceived = packetsReceived,
            retransmissions = retransmissions,
            messagesDelivered = messagesDelivered,
            duplicatesDropped = duplicatesDropped,
            staleDropped = staleDropped,
            malformedDropped = malformedDropped,
            bytesSent = bytesSent,
            bytesReceived = bytesReceived,
            smoothedRttMs = smoothedRttMs,
            rtoMs = rtoMs,
            congestionWindowPackets = congestionWindow,
            unackedPackets = unackedCount,
        )
}

/** A datagram plus its source endpoint, as received from a real socket. */
public class ReceivedDatagram(
    public val bytes: ByteArray,
    public val address: InetAddress,
    public val port: Int,
)

/**
 * Thin [DatagramSocket] adapter: the only place the net module touches real
 * sockets. Everything above it (reliability, replication, server) stays a
 * deterministic state machine. Receive uses a short timeout so the game
 * loop never blocks; call [poll] until it returns null each tick.
 */
public class UdpSocketTransport(
    bindPort: Int = 0,
    receiveBufferBytes: Int = 64 * 1024,
) : AutoCloseable {
    private val socket: DatagramSocket = DatagramSocket(bindPort)

    init {
        socket.soTimeout = 1
        socket.receiveBufferSize = receiveBufferBytes
    }

    public val localPort: Int get() = socket.localPort

    public val isClosed: Boolean get() = socket.isClosed

    public fun send(
        bytes: ByteArray,
        address: InetAddress,
        port: Int,
    ) {
        socket.send(DatagramPacket(bytes, bytes.size, address, port))
    }

    /** Next inbound datagram, or null when none is waiting. */
    public fun poll(maxBytes: Int = 2048): ReceivedDatagram? {
        val buffer = ByteArray(maxBytes)
        val packet = DatagramPacket(buffer, buffer.size)
        return try {
            socket.receive(packet)
            ReceivedDatagram(
                bytes = buffer.copyOf(packet.length),
                address = packet.address,
                port = packet.port,
            )
        } catch (timeout: SocketTimeoutException) {
            null
        }
    }

    public override fun close() {
        socket.close()
    }
}

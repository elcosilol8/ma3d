package dev.ma3d.net

import dev.ma3d.math.Vec3
import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UdpServerRelayTest {
    /** Pumps datagrams between two endpoints with a deterministic drop rule. */
    private class Link(
        val a: ReliableUdpEndpoint,
        val b: ReliableUdpEndpoint,
        val dropRule: (direction: Int, index: Long) -> Boolean = { _, _ -> false },
    ) {
        var nowMs: Double = 0.0
        private var sentFromA: Long = 0L
        private var sentFromB: Long = 0L
        val deliveredToA: MutableList<DeliveredMessage> = mutableListOf()
        val deliveredToB: MutableList<DeliveredMessage> = mutableListOf()

        fun pump(
            rounds: Int = 200,
            stepMs: Double = 10.0,
        ): Boolean {
            repeat(rounds) {
                nowMs += stepMs
                for (datagram in a.update(nowMs)) {
                    if (!dropRule(0, sentFromA++)) {
                        deliveredToB.addAll(b.receive(datagram, nowMs))
                    }
                }
                for (datagram in b.update(nowMs)) {
                    if (!dropRule(1, sentFromB++)) {
                        deliveredToA.addAll(a.receive(datagram, nowMs))
                    }
                }
                if (a.isIdle() && b.isIdle()) return true
            }
            return a.isIdle() && b.isIdle()
        }
    }

    @Test fun `reliable ordered delivers in order despite loss`() {
        val a = ReliableUdpEndpoint()
        val b = ReliableUdpEndpoint()
        val link = Link(a, b, dropRule = { direction, index -> direction == 0 && index % 3L == 0L })
        val expected = (0 until 30).map { "msg-$it" }
        for (message in expected) {
            a.send(ChannelKind.RELIABLE_ORDERED, message.encodeToByteArray())
        }
        assertTrue(link.pump(rounds = 500), "link should drain: ${a.stats()} / ${b.stats()}")
        assertEquals(expected, link.deliveredToB.map { it.payload.decodeToString() })
        assertTrue(a.stats().retransmissions > 0)
        assertTrue(a.stats().smoothedRttMs > 0.0)
    }

    @Test fun `reliable unordered dedupes and fragmentation reassembles`() {
        val a = ReliableUdpEndpoint(UdpTransportConfig(maxDatagramBytes = 256))
        val b = ReliableUdpEndpoint(UdpTransportConfig(maxDatagramBytes = 256))
        val link = Link(a, b, dropRule = { _, index -> index % 5L == 2L })
        val big = ByteArray(5000) { (it % 251).toByte() }
        a.send(ChannelKind.RELIABLE_UNORDERED, big)
        a.send(ChannelKind.RELIABLE_UNORDERED, "small".encodeToByteArray())
        assertTrue(link.pump(rounds = 500))
        assertEquals(2, link.deliveredToB.size)
        val receivedBig = link.deliveredToB.first { it.payload.size == 5000 }.payload
        assertTrue(big.contentEquals(receivedBig))
        assertFailsWith<IllegalArgumentException> {
            a.send(ChannelKind.RELIABLE_ORDERED, ByteArray(300_000))
        }
    }

    @Test fun `unreliable sequenced drops stale and malformed`() {
        val a = ReliableUdpEndpoint()
        val b = ReliableUdpEndpoint()
        val packets = mutableListOf<ByteArray>()
        repeat(3) { index ->
            a.send(ChannelKind.UNRELIABLE_SEQUENCED, "v$index".encodeToByteArray())
            packets.addAll(a.update(index.toDouble()))
        }
        // Deliver newest first, then stale ones.
        val delivered = mutableListOf<DeliveredMessage>()
        delivered.addAll(b.receive(packets[2], 10.0))
        delivered.addAll(b.receive(packets[0], 11.0))
        delivered.addAll(b.receive(packets[1], 12.0))
        assertEquals(listOf("v2"), delivered.map { it.payload.decodeToString() })
        assertEquals(2L, b.stats().staleDropped)
        assertEquals(emptyList(), b.receive(byteArrayOf(1, 2, 3), 13.0))
        assertEquals(1L, b.stats().malformedDropped)
    }

    @Test fun `packet codec round trip and sequence math`() {
        val packet =
            UdpPacketCodec.Packet(
                channelId = 3,
                packetSequence = -5,
                ack = 100,
                ackBits = 0b1010,
                messageId = 7,
                fragmentIndex = 1,
                fragmentCount = 4,
                payload = byteArrayOf(9, 8, 7),
            )
        val decoded = UdpPacketCodec.decode(UdpPacketCodec.encode(packet))!!
        assertEquals(-5, decoded.packetSequence)
        assertEquals(100, decoded.ack)
        assertEquals(0b1010, decoded.ackBits)
        assertTrue(decoded.payload.contentEquals(byteArrayOf(9, 8, 7)))
        assertTrue(SequenceMath.isAfter(1, -1))
        assertTrue(SequenceMath.isAfter(Int.MIN_VALUE + 5, Int.MAX_VALUE - 5))
        assertFalse(SequenceMath.isAfter(5, 5))
    }

    @Test fun `real udp socket loopback`() {
        UdpSocketTransport().use { receiver ->
            UdpSocketTransport().use { sender ->
                try {
                    sender.send(
                        "hola".encodeToByteArray(),
                        InetAddress.getLoopbackAddress(),
                        receiver.localPort,
                    )
                } catch (denied: java.net.SocketException) {
                    // Sandboxed CI may forbid UDP entirely; the state-machine
                    // tests above cover the transport logic deterministically.
                    return
                }
                var received: ReceivedDatagram? = null
                repeat(100) {
                    if (received == null) {
                        received = receiver.poll()
                        if (received == null) Thread.sleep(5)
                    }
                }
                assertEquals("hola", received!!.bytes.decodeToString())
                assertEquals(sender.localPort, received!!.port)
            }
        }
    }

    private fun snapshotAt(tick: Long): WorldSnapshot =
        WorldSnapshot(
            tick = tick,
            entities =
                listOf(
                    EntitySnapshot(1, Vec3(tick.toFloat(), 0f, 0f), 0f, 100),
                    EntitySnapshot(2, Vec3(0f, 0f, tick.toFloat()), 1f, 80),
                ),
        )

    @Test fun `dedicated server lifecycle inputs snapshots timeout`() {
        val server =
            DedicatedServer(
                DedicatedServerConfig(
                    maxClients = 2,
                    snapshotEveryTicks = 1,
                    clientTimeoutTicks = 5L,
                ),
            ) { tick, _ -> snapshotAt(tick) }
        val alice = server.connect("alice")
        val bob = server.connect("bob")
        assertTrue(alice > 0 && bob > 0)
        assertEquals(-1, server.connect("carol"))
        assertTrue(server.offerInput(alice, InputFrame(1L, 0.5f, 0f, 0f, jump = false)))
        assertFalse(server.offerInput(alice, InputFrame(1L, 0f, 0f, 0f, jump = false)))
        assertFalse(server.offerInput(alice, InputFrame(10_000L, 0f, 0f, 0f, jump = false)))
        val report = server.advanceTick()
        assertEquals(1, report.inputsApplied)
        val packets = server.drainSnapshots()
        assertEquals(2, packets.size)
        assertTrue(packets.all { it.isFull })
        // Alice acks: next snapshot is a delta against her baseline.
        assertTrue(server.acknowledgeSnapshot(alice, 1L))
        server.offerInput(alice, InputFrame(2L, 0f, 0f, 0f, jump = true))
        server.advanceTick()
        val second = server.drainSnapshots()
        val alicePacket = second.first { it.clientId == alice }
        assertFalse(alicePacket.isFull)
        assertEquals(1L, alicePacket.baselineTick)
        val bobPacket = second.first { it.clientId == bob }
        assertTrue(bobPacket.isFull)
        // Delta applies cleanly through the binary codec.
        val delta = BinarySnapshotCodec.decodeDelta(alicePacket.payload)
        val applied = SnapshotCodec.apply(snapshotAt(1L), delta)
        assertEquals(2L, applied.tick)
        // Bob stays silent and times out; alice keeps playing.
        var bobTimedOut = false
        repeat(10) { step ->
            server.offerInput(alice, InputFrame(3L + step, 0f, 0f, 0f, jump = false))
            val tickReport = server.advanceTick()
            if (bob in tickReport.timedOutClients) bobTimedOut = true
            server.drainSnapshots()
        }
        assertTrue(bobTimedOut)
        assertEquals(ClientState.TIMED_OUT, server.clientInfo(bob)?.state)
        assertTrue(server.snapshotKilobitsPerSecond() > 0.0)
    }

    @Test fun `input redundancy codec and buffer`() {
        val frames =
            (1L..4L).map { tick ->
                InputFrame(tick, 0.25f, -0.5f, 1.0f, jump = tick % 2L == 0L, buttons = 3)
            }
        val decoded = InputRedundancyCodec.decode(InputRedundancyCodec.encode(frames))
        assertEquals(frames.map { it.tick }, decoded.map { it.tick })
        assertEquals(frames.map { it.jump }, decoded.map { it.jump })
        assertTrue(kotlin.math.abs(decoded[0].moveX - 0.25f) < 0.01f)
        val buffer = InputRedundancyBuffer(redundancy = 2)
        frames.forEach { buffer.record(it) }
        assertEquals(listOf(2L, 3L, 4L), buffer.frames().map { it.tick })
        assertEquals(3, InputRedundancyCodec.decode(buffer.packet()).size)
    }

    @Test fun `relay rooms quota and broadcast`() {
        val relay = RelayServer(maxPeersPerRoom = 2, quotaBytesPerSecond = 100.0)
        val a = relay.join("match-1")
        val b = relay.join("match-1")
        assertEquals(-1, relay.join("match-1"))
        val other = relay.join("match-2")
        val forwards = relay.forward(a, b, ByteArray(50), nowMs = 0.0)
        assertEquals(1, forwards.size)
        assertEquals(b, forwards[0].toPeer)
        // Cross-room forwarding is refused.
        assertEquals(emptyList(), relay.forward(a, other, ByteArray(10), nowMs = 0.0))
        // Quota: 50 of 100 tokens spent; a 60-byte packet drops, then refills.
        assertEquals(emptyList(), relay.forward(a, b, ByteArray(60), nowMs = 0.0))
        assertEquals(1L, relay.droppedByQuota(a))
        assertEquals(1, relay.forward(a, b, ByteArray(60), nowMs = 1000.0).size)
        val broadcast = relay.forward(b, -1, ByteArray(10), nowMs = 1000.0)
        assertEquals(listOf(a), broadcast.map { it.toPeer })
        assertTrue(relay.leave(b))
        assertEquals(1, relay.roomSize("match-1"))
    }

    @Test fun `ice lite prefers direct and falls back to relay`() {
        val session = IceLiteSession(isControlling = true)
        val host = IceCandidate.of(CandidateKind.HOST, "192.168.1.10", 5000)
        val reflexive = IceCandidate.of(CandidateKind.SERVER_REFLEXIVE, "203.0.113.7", 6000)
        val relayCandidate = IceCandidate.of(CandidateKind.RELAY, "198.51.100.9", 3478)
        val remoteHost = IceCandidate.of(CandidateKind.HOST, "10.0.0.5", 5000)
        val remoteRelay = IceCandidate.of(CandidateKind.RELAY, "198.51.100.9", 3479)
        session.addLocalCandidate(relayCandidate)
        session.addLocalCandidate(host)
        session.addLocalCandidate(reflexive)
        session.addRemoteCandidate(remoteRelay)
        session.addRemoteCandidate(remoteHost)
        session.beginChecks()
        // Relay succeeds first but direct pairs are still unchecked.
        assertEquals(IceState.CHECKING, session.recordCheck(relayCandidate, remoteRelay, success = true))
        assertEquals(IceState.CONNECTED, session.recordCheck(host, remoteHost, success = true))
        assertEquals(host to remoteHost, session.selectedPair)
        assertFalse(session.isRelayed)

        val relayed = IceLiteSession(isControlling = false)
        relayed.addLocalCandidate(host)
        relayed.addLocalCandidate(relayCandidate)
        relayed.addRemoteCandidate(remoteHost)
        relayed.addRemoteCandidate(remoteRelay)
        relayed.beginChecks()
        relayed.recordCheck(host, remoteHost, success = false)
        assertEquals(IceState.RELAYED, relayed.recordCheck(relayCandidate, remoteRelay, success = true))
        assertTrue(relayed.isRelayed)
    }

    @Test fun `host election migration and backfill`() {
        val peers =
            listOf(
                HostElection.PeerQuality(1, pingMs = 80, lossRate = 0.01, cpuHeadroom = 0.5),
                HostElection.PeerQuality(2, pingMs = 20, lossRate = 0.0, cpuHeadroom = 0.9),
                HostElection.PeerQuality(3, pingMs = 10, lossRate = 0.0, cpuHeadroom = 0.9, isRelayed = true),
            )
        assertEquals(2, HostElection.elect(peers)?.peerId)
        assertEquals(1, HostElection.migrate(peers, departedHostId = 2)?.peerId)
        assertEquals(listOf(2, 1, 3), HostElection.successionOrder(peers).map { it.peerId })

        val backfill = MatchBackfill(ratingTolerance = 200.0, maxPingMs = 100)
        backfill.openSlot(
            MatchBackfill.OpenSlot(
                matchId = 9,
                team = 0,
                matchAverageRating = 1500.0,
                region = "sa-east",
                openedAtMs = 0L,
            ),
        )
        val queue =
            listOf(
                QueuedPlayer(id = 1, rating = 1550.0, region = "sa-east", pingMs = 40, queuedAtMs = 0L),
                QueuedPlayer(id = 2, rating = 2400.0, region = "sa-east", pingMs = 40, queuedAtMs = 0L),
                QueuedPlayer(id = 3, rating = 1500.0, region = "eu-west", pingMs = 40, queuedAtMs = 0L),
            )
        val assignments = backfill.assign(queue, nowMs = 1000L)
        assertEquals(1, assignments.size)
        assertEquals(1, assignments[0].second.id)
        assertEquals(0, backfill.openSlotCount)
    }
}

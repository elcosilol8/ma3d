package dev.ma3d.net

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class StunGgpoTest {
    @Test
    public fun typeEncodingRoundTrips() {
        for (method in StunMethod.values()) {
            for (messageClass in StunClass.values()) {
                val (decodedMethod, decodedClass) =
                    StunCodec.decodeType(StunCodec.encodeType(method, messageClass))
                assertEquals(method, decodedMethod)
                assertEquals(messageClass, decodedClass)
            }
        }
        // RFC 5389: binding request type is 0x0001, success response 0x0101.
        assertEquals(0x0001, StunCodec.encodeType(StunMethod.BINDING, StunClass.REQUEST))
        assertEquals(0x0101, StunCodec.encodeType(StunMethod.BINDING, StunClass.SUCCESS_RESPONSE))
        assertEquals(0x0111, StunCodec.encodeType(StunMethod.BINDING, StunClass.ERROR_RESPONSE))
    }

    @Test
    public fun bindingExchangeWithXorMappedAddress() {
        val ids = TransactionIds(seed = 42)
        val transactionId = ids.next()
        val request =
            StunMessage(
                StunMethod.BINDING,
                StunClass.REQUEST,
                transactionId,
                listOf(StunCodec.stringAttribute(StunAttr.SOFTWARE, "ma3d-test")),
            )
        val requestBytes = StunCodec.encode(request)
        assertTrue(StunCodec.isStun(requestBytes))
        assertTrue(StunCodec.verifyFingerprint(requestBytes))
        val decodedRequest = StunCodec.decode(requestBytes)
        assertEquals("ma3d-test", decodedRequest.stringAttribute(StunAttr.SOFTWARE))
        assertTrue(decodedRequest.transactionId.contentEquals(transactionId))

        // Server side: success response with XOR-MAPPED-ADDRESS.
        val mapped = StunAddress.ipv4(203, 0, 113, 7, port = 54321)
        val response =
            StunMessage(
                StunMethod.BINDING,
                StunClass.SUCCESS_RESPONSE,
                transactionId,
                listOf(StunCodec.xorAddressAttribute(StunAttr.XOR_MAPPED_ADDRESS, mapped, transactionId)),
            )
        val responseBytes = StunCodec.encode(response)
        val decoded = StunCodec.decode(responseBytes)
        val recovered =
            StunCodec.decodeXorAddress(
                decoded.attribute(StunAttr.XOR_MAPPED_ADDRESS)!!,
                decoded.transactionId,
            )
        assertEquals(mapped, recovered)
        assertEquals("203.0.113.7", recovered.dottedQuad())
        assertEquals(54321, recovered.port)
    }

    @Test
    public fun messageIntegrityVerifiesAndRejectsTampering() {
        val key = StunCodec.longTermKey("user", "example.org", "secret")
        val transactionId = TransactionIds(1).next()
        val message =
            StunMessage(
                StunMethod.ALLOCATE,
                StunClass.REQUEST,
                transactionId,
                listOf(
                    StunCodec.stringAttribute(StunAttr.USERNAME, "user"),
                    StunCodec.stringAttribute(StunAttr.REALM, "example.org"),
                    StunCodec.uint32Attribute(StunAttr.LIFETIME, 600),
                ),
            )
        val bytes = StunCodec.encode(message, integrityKey = key)
        assertTrue(StunCodec.verifyIntegrity(bytes, key))
        assertTrue(StunCodec.verifyFingerprint(bytes))
        val wrongKey = StunCodec.longTermKey("user", "example.org", "wrong")
        assertTrue(!StunCodec.verifyIntegrity(bytes, wrongKey))
        val tampered = bytes.copyOf()
        tampered[24] = (tampered[24] + 1).toByte()
        assertTrue(!StunCodec.verifyIntegrity(tampered, key))
        assertTrue(!StunCodec.verifyFingerprint(tampered))
        // MD5 long-term key is 16 bytes.
        assertEquals(16, key.size)
    }

    @Test
    public fun errorCodeAndIpv6XorAddress() {
        val transactionId = TransactionIds(2).next()
        val error =
            StunMessage(
                StunMethod.ALLOCATE,
                StunClass.ERROR_RESPONSE,
                transactionId,
                listOf(
                    StunCodec.errorCodeAttribute(401, "Unauthorized"),
                    StunCodec.stringAttribute(StunAttr.REALM, "ma3d.example"),
                    StunCodec.stringAttribute(StunAttr.NONCE, "abc123"),
                ),
            )
        val decoded = StunCodec.decode(StunCodec.encode(error))
        assertEquals(401 to "Unauthorized", decoded.errorCode())
        assertEquals("ma3d.example", decoded.stringAttribute(StunAttr.REALM))

        val ipv6 =
            StunAddress(
                byteArrayOf(0x20, 0x01, 0x0D, 0xB8.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
                port = 3478,
            )
        val attr = StunCodec.xorAddressAttribute(StunAttr.XOR_MAPPED_ADDRESS, ipv6, transactionId)
        assertEquals(ipv6, StunCodec.decodeXorAddress(attr, transactionId))
    }

    @Test
    public fun malformedDatagramsRejected() {
        assertTrue(!StunCodec.isStun(ByteArray(0)))
        assertTrue(!StunCodec.isStun(ByteArray(20) { 0xFF.toByte() }))
        assertFailsWith<StunFormatException> { StunCodec.decode(ByteArray(20)) }
        // ChannelData is not STUN.
        val client = TurnClient("u", "p", seed = 3)
        val channelData = client.encodeChannelData(0x4001, byteArrayOf(1, 2, 3))
        assertTrue(!StunCodec.isStun(channelData))
        val (channel, payload) = client.decodeChannelData(channelData)!!
        assertEquals(0x4001, channel)
        assertTrue(payload.contentEquals(byteArrayOf(1, 2, 3)))
    }

    @Test
    public fun transactionRetransmissionSchedule() {
        val transactionId = TransactionIds(4).next()
        val transaction =
            StunTransaction(
                request = ByteArray(20),
                transactionId = transactionId,
                initialRtoMs = 500,
                maxAttempts = 3,
            )
        assertTrue(transaction.pollSend(0))
        assertTrue(!transaction.pollSend(499))
        assertTrue(transaction.pollSend(500))
        assertTrue(!transaction.pollSend(1499))
        assertTrue(transaction.pollSend(1500))
        assertTrue(!transaction.pollSend(3499))
        assertTrue(!transaction.pollSend(3500))
        assertTrue(transaction.failed)
        assertEquals(3, transaction.attempts)

        // Response matching.
        val ok = StunTransaction(ByteArray(20), transactionId)
        val response =
            StunCodec.encode(
                StunMessage(StunMethod.BINDING, StunClass.SUCCESS_RESPONSE, transactionId, emptyList()),
            )
        assertTrue(ok.acceptResponse(response) != null)
        assertTrue(ok.completed)
        val other = StunTransaction(ByteArray(20), TransactionIds(99).next())
        assertEquals(null, other.acceptResponse(response))
    }

    @Test
    public fun icePrioritiesFollowRfc8445() {
        val host = IcePriority.candidatePriority(IcePriority.TYPE_PREFERENCE_HOST, 65535, 1)
        val srflx = IcePriority.candidatePriority(IcePriority.TYPE_PREFERENCE_SRFLX, 65535, 1)
        val relay = IcePriority.candidatePriority(IcePriority.TYPE_PREFERENCE_RELAY, 65535, 1)
        assertTrue(host > srflx && srflx > relay)
        // Known value: 126*2^24 + 65535*2^8 + 255.
        assertEquals(2130706431L, host)
        val pairA = IcePriority.pairPriority(host, srflx)
        val pairB = IcePriority.pairPriority(srflx, host)
        assertTrue(pairA > pairB, "controlling side breaks the tie")
    }

    @Test
    public fun turnClientChallengeAllocateAndChannelFlow() {
        val client = TurnClient("emanuel", "hunter2", seed = 5)
        // 1. Unauthenticated allocate.
        val first = client.allocateRequest()
        val firstMessage = StunCodec.decode(first.request)
        assertEquals(StunMethod.ALLOCATE, firstMessage.method)
        assertTrue(!firstMessage.hasAttribute(StunAttr.MESSAGE_INTEGRITY))
        // 2. Server challenges with 401 + realm/nonce.
        val challenge =
            StunMessage(
                StunMethod.ALLOCATE,
                StunClass.ERROR_RESPONSE,
                first.transactionId,
                listOf(
                    StunCodec.errorCodeAttribute(401, "Unauthorized"),
                    StunCodec.stringAttribute(StunAttr.REALM, "turn.ma3d.example"),
                    StunCodec.stringAttribute(StunAttr.NONCE, "nonce-1"),
                ),
            )
        assertTrue(client.handleResponse(challenge))
        assertEquals("turn.ma3d.example", client.realm)
        // 3. Authenticated retry carries integrity that verifies.
        val second = client.allocateRequest()
        val key = StunCodec.longTermKey("emanuel", "turn.ma3d.example", "hunter2")
        assertTrue(StunCodec.verifyIntegrity(second.request, key))
        // 4. Success: relayed + mapped addresses, lifetime.
        val relayed = StunAddress.ipv4(198, 51, 100, 20, port = 49152)
        val mapped = StunAddress.ipv4(192, 0, 2, 55, port = 62000)
        val success =
            StunMessage(
                StunMethod.ALLOCATE,
                StunClass.SUCCESS_RESPONSE,
                second.transactionId,
                listOf(
                    StunCodec.xorAddressAttribute(StunAttr.XOR_RELAYED_ADDRESS, relayed, second.transactionId),
                    StunCodec.xorAddressAttribute(StunAttr.XOR_MAPPED_ADDRESS, mapped, second.transactionId),
                    StunCodec.uint32Attribute(StunAttr.LIFETIME, 600),
                ),
            )
        assertTrue(client.handleResponse(success))
        assertTrue(client.allocated)
        assertEquals(relayed, client.relayedAddress)
        assertEquals(mapped, client.mappedAddress)
        assertEquals(600L, client.lifetimeSeconds)
        // 5. Channel bind allocates sequential channels.
        val peer = StunAddress.ipv4(203, 0, 113, 9, port = 7777)
        val (channel, bindTx) = client.channelBindRequest(peer)
        assertEquals(0x4000, channel)
        assertEquals(peer, client.channelPeer(channel))
        assertTrue(StunCodec.verifyIntegrity(bindTx.request, key))
        // 6. Refresh to zero deallocates.
        val refresh = client.deallocateRequest()
        val refreshSuccess =
            StunMessage(
                StunMethod.REFRESH,
                StunClass.SUCCESS_RESPONSE,
                refresh.transactionId,
                listOf(StunCodec.uint32Attribute(StunAttr.LIFETIME, 0)),
            )
        assertTrue(client.handleResponse(refreshSuccess))
        assertTrue(!client.allocated)
    }

    /** Deterministic toy game: positions integrate inputs; checksum mixes all. */
    private class ToyGame(
        private val players: Int,
    ) : RollbackGame {
        val positions = LongArray(players)
        var frame: Long = -1

        override fun saveState(): ByteArray {
            val out = ByteArray(8 + players * 8)
            writeLong(out, 0, frame)
            for (i in 0 until players) writeLong(out, 8 + i * 8, positions[i])
            return out
        }

        override fun loadState(state: ByteArray) {
            frame = readLong(state, 0)
            for (i in 0 until players) positions[i] = readLong(state, 8 + i * 8)
        }

        override fun step(
            frame: Long,
            inputs: Array<ByteArray>,
        ) {
            this.frame = frame
            for (player in 0 until players) {
                val move = if (inputs[player].isEmpty()) 0L else inputs[player][0].toLong()
                positions[player] += move * (player + 1)
            }
            // Cross-player interaction so prediction errors matter.
            positions[0] += positions[players - 1] % 7
        }

        override fun checksum(): Long {
            var hash = frame * 1099511628211L
            for (position in positions) hash = hash xor (position * -7046029254386353131L)
            return hash
        }

        private fun writeLong(
            out: ByteArray,
            offset: Int,
            value: Long,
        ) {
            for (i in 0 until 8) out[offset + i] = (value ushr (56 - 8 * i)).toByte()
        }

        private fun readLong(
            data: ByteArray,
            offset: Int,
        ): Long {
            var value = 0L
            for (i in 0 until 8) value = (value shl 8) or (data[offset + i].toLong() and 0xFF)
            return value
        }
    }

    @Test
    public fun ggpoTwoPeersConvergeDespiteDelayAndMisprediction() {
        val configA = RollbackConfig(playerCount = 2, localPlayer = 0, inputDelayFrames = 2)
        val configB = RollbackConfig(playerCount = 2, localPlayer = 1, inputDelayFrames = 2)
        val gameA = ToyGame(2)
        val gameB = ToyGame(2)
        val sessionA = GgpoSession(configA, gameA)
        val sessionB = GgpoSession(configB, gameB)
        // Inputs in flight, delivered with 5-frame network delay.
        val inFlight = mutableListOf<Triple<Long, GgpoSession, PlayerInput>>()
        val totalFrames = 300
        for (frame in 0 until totalFrames) {
            val inputA = sessionA.addLocalInput(byteArrayOf(((frame * 7) % 5 - 2).toByte()))
            val inputB = sessionB.addLocalInput(byteArrayOf(((frame * 3) % 7 - 3).toByte()))
            inFlight.add(Triple(frame + 5L, sessionB, inputA))
            inFlight.add(Triple(frame + 5L, sessionA, inputB))
            val due = inFlight.filter { it.first == frame.toLong() }
            inFlight.removeAll(due)
            for ((_, target, input) in due) target.addRemoteInput(input)
            assertTrue(sessionA.advance(), "A stalled at $frame")
            assertTrue(sessionB.advance(), "B stalled at $frame")
        }
        // Flush remaining inputs and let confirmation catch up.
        for ((_, target, input) in inFlight) target.addRemoteInput(input)
        assertEquals(sessionA.confirmedFrame, sessionB.confirmedFrame)
        assertTrue(sessionA.confirmedFrame >= totalFrames - 1)
        // Identical confirmed history => identical state and checksums.
        assertTrue(gameA.positions.contentEquals(gameB.positions))
        for (frame in listOf(0L, 50L, 150L, 299L)) {
            assertEquals(sessionA.checksumAt(frame), sessionB.checksumAt(frame), "frame $frame")
        }
        // Mispredictions really happened and were repaired.
        assertTrue(sessionA.stats().rollbackCount > 0)
        assertTrue(sessionA.stats().maxRollbackDepth in 1..8)
        // Hash chains over confirmed frames agree.
        assertEquals(
            sessionA.confirmedHashChain().latestChain,
            sessionB.confirmedHashChain().latestChain,
        )
        // Spectator stream covers confirmed frames for both players.
        val spectator =
            sessionA.spectatorInputs(
                afterFrame = sessionA.confirmedFrame - 10,
                maxFrames = 10,
            )
        assertEquals(20, spectator.size)
        assertTrue(spectator.all { it.frame > sessionA.confirmedFrame - 10 })
    }

    @Test
    public fun ggpoStallsWhenPredictionBudgetExhaustedAndDetectsDesync() {
        val config =
            RollbackConfig(
                playerCount = 2,
                localPlayer = 0,
                inputDelayFrames = 0,
                maxPredictionFrames = 4,
                disconnectTimeoutFrames = 50,
            )
        val game = ToyGame(2)
        val session = GgpoSession(config, game)
        var advanced = 0
        repeat(20) {
            session.addLocalInput(byteArrayOf(1))
            if (session.advance()) advanced++
        }
        assertTrue(advanced in 4..6, "advanced $advanced frames without remote input")
        assertTrue(session.stats().stalls > 0)
        assertTrue(session.drainEvents().any { it is RollbackEvent.PredictionStalled })
        assertTrue(session.frameAdvantage() > 0)
        // Desync detection on a confirmed frame.
        session.addRemoteInput(PlayerInput(1, 0, byteArrayOf(2)))
        val localChecksum = session.checksumAt(0)!!
        assertTrue(session.verifyRemoteChecksum(0, 1, localChecksum))
        assertTrue(!session.verifyRemoteChecksum(0, 1, localChecksum + 1))
        assertTrue(session.drainEvents().any { it is RollbackEvent.DesyncDetected })
    }

    @Test
    public fun syncTestCatchesNondeterminism() {
        val deterministic = SyncTestGame(ToyGame(2))
        val session = GgpoSession(RollbackConfig(2, 0), deterministic)
        repeat(60) { frame ->
            session.addLocalInput(byteArrayOf(1))
            session.addRemoteInput(PlayerInput(1, frame + 2L, byteArrayOf(2)))
            session.advance()
        }
        assertTrue(deterministic.passed)
        assertTrue(deterministic.framesVerified >= 60)

        // A game leaking external mutable state fails the sync test.
        var leak = 0L
        val leaky =
            object : RollbackGame {
                private val inner = ToyGame(2)

                override fun saveState(): ByteArray = inner.saveState()

                override fun loadState(state: ByteArray) = inner.loadState(state)

                override fun step(
                    frame: Long,
                    inputs: Array<ByteArray>,
                ) {
                    inner.step(frame, inputs)
                    inner.positions[0] += leak++
                }

                override fun checksum(): Long = inner.checksum()
            }
        val syncTest = SyncTestGame(leaky)
        syncTest.step(0, arrayOf(byteArrayOf(1), byteArrayOf(2)))
        assertTrue(!syncTest.passed)
        assertEquals(0L, syncTest.firstFailureFrame)
    }

    @Test
    public fun inputBundleCodecRoundTripAndCorruption() {
        val inputs =
            (0 until 5).map { i ->
                PlayerInput(player = 1, frame = 100L + i, data = byteArrayOf(i.toByte(), (i * 2).toByte()))
            }
        val encoded = InputBundleCodec.encode(inputs)
        assertEquals(inputs, InputBundleCodec.decode(encoded))
        val corrupted = encoded.copyOf()
        corrupted[12] = (corrupted[12] + 1).toByte()
        assertFailsWith<IllegalArgumentException> { InputBundleCodec.decode(corrupted) }
    }
}

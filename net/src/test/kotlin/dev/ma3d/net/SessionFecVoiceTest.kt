package dev.ma3d.net

import dev.ma3d.core.CryptoSupport
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionFecVoiceTest {
    @Test
    fun poly1305MatchesRfc8439Vector() {
        val key = CryptoSupport.fromHex("85d6be7857556d337f4452fe42d506a80103808afb0db2fd4abff6af4149f51b")
        val message = "Cryptographic Forum Research Group".encodeToByteArray()
        assertEquals("a8061dc1305136c6c22b8baf0c0127a9", CryptoSupport.toHex(Poly1305.tag(key, message)))
    }

    @Test
    fun aeadMatchesRfc8439VectorAndRejectsTampering() {
        val key = CryptoSupport.fromHex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f")
        val nonce = CryptoSupport.fromHex("070000004041424344454647")
        val plaintext =
            "Ladies and Gentlemen of the class of '99: If I could offer you only one tip for the future, sunscreen would be it."
                .encodeToByteArray()
        val associatedData = CryptoSupport.fromHex("50515253c0c1c2c3c4c5c6c7")
        val sealed = ChaChaPoly1305.seal(key, nonce, plaintext, associatedData)
        val tag = sealed.copyOfRange(sealed.size - 16, sealed.size)
        assertEquals("1ae10b594f09e26a7e902ecbd0600691", CryptoSupport.toHex(tag))
        assertContentEquals(plaintext, ChaChaPoly1305.open(key, nonce, sealed, associatedData))
        val tampered = sealed.copyOf()
        tampered[0] = (tampered[0].toInt() xor 1).toByte()
        assertNull(ChaChaPoly1305.open(key, nonce, tampered, associatedData))
        assertNull(ChaChaPoly1305.open(key, nonce, sealed, "other".encodeToByteArray()))
    }

    @Test
    fun replayWindowRejectsDuplicatesAndOldPackets() {
        val window = ReplayWindow(windowSize = 64)
        assertTrue(window.checkAndRecord(100))
        assertFalse(window.checkAndRecord(100))
        assertTrue(window.checkAndRecord(99))
        assertFalse(window.checkAndRecord(99))
        assertTrue(window.checkAndRecord(200))
        assertFalse(window.checkAndRecord(100))
        assertTrue(window.wouldAccept(201))
        assertFalse(window.wouldAccept(200))
        assertEquals(3L, window.acceptedCount)
    }

    @Test
    fun handshakeEstablishesBidirectionalSession() {
        val initiator = SessionHandshake(SessionRole.INITIATOR, ByteArray(32) { (it + 1).toByte() })
        val responder = SessionHandshake(SessionRole.RESPONDER, ByteArray(32) { (it + 101).toByte() })
        assertTrue(initiator.verifyPeerConfirmation(responder.publicKey, responderMac(initiator, responder)))
        val initiatorSession = assertNotNull(initiator.complete(responder.publicKey)).session
        val responderSession = assertNotNull(responder.complete(initiator.publicKey)).session
        val packet = initiatorSession.seal("hello server".encodeToByteArray(), channel = 1)
        val (sequence, plaintext) = assertNotNull(responderSession.open(packet, channel = 1))
        assertEquals(0L, sequence)
        assertEquals("hello server", plaintext.decodeToString())
        // Replay and wrong channel are rejected.
        assertNull(responderSession.open(packet, channel = 1))
        val second = initiatorSession.seal("again".encodeToByteArray(), channel = 1)
        assertNull(responderSession.open(second, channel = 2))
        assertNotNull(responderSession.open(second, channel = 1))
        // Reply direction works with its own key.
        val reply = responderSession.seal("welcome".encodeToByteArray())
        assertEquals("welcome", assertNotNull(initiatorSession.open(reply)).second.decodeToString())
        // Tampering fails authentication and is counted.
        val forged = initiatorSession.seal("legit".encodeToByteArray())
        forged[forged.size - 1] = (forged[forged.size - 1].toInt() xor 0x40).toByte()
        assertNull(responderSession.open(forged))
        assertEquals(1L, responderSession.authenticationFailures)
    }

    private fun responderMac(
        initiator: SessionHandshake,
        responder: SessionHandshake,
    ): ByteArray {
        // Recompute through a fresh responder handshake with the same key so
        // the confirmation MAC can be checked before completing.
        val fresh = SessionHandshake(SessionRole.RESPONDER, ByteArray(32) { (it + 101).toByte() })
        assertContentEquals(responder.publicKey, fresh.publicKey)
        return assertNotNull(fresh.complete(initiator.publicKey)).confirmationMac
    }

    @Test
    fun coordinatedRekeyKeepsSessionWorking() {
        val initiator = SessionHandshake(SessionRole.INITIATOR, ByteArray(32) { (it + 7).toByte() }, rekeyAfterMessages = 2)
        val responder = SessionHandshake(SessionRole.RESPONDER, ByteArray(32) { (it + 77).toByte() }, rekeyAfterMessages = 2)
        val a = assertNotNull(initiator.complete(responder.publicKey)).session
        val b = assertNotNull(responder.complete(initiator.publicKey)).session
        repeat(2) { assertNotNull(b.open(a.seal("m$it".encodeToByteArray()))) }
        assertTrue(a.needsRekey)
        a.rekey()
        b.rekey()
        assertEquals(1L, a.currentEpoch)
        val after = a.seal("after rekey".encodeToByteArray())
        assertEquals("after rekey", assertNotNull(b.open(after)).second.decodeToString())
        val reply = b.seal("reply".encodeToByteArray())
        assertEquals("reply", assertNotNull(a.open(reply)).second.decodeToString())
    }

    @Test
    fun reedSolomonRecoversFromAnyLossPattern() {
        val codec = ReedSolomon(dataShards = 8, parityShards = 4)
        val data = Array(8) { shard -> ByteArray(64) { ((shard * 31 + it * 7) % 256).toByte() } }
        val parity = codec.encodeParity(data)
        assertTrue(codec.verify(data, parity))
        val all = (data + parity).withIndex().associate { it.index to it.value }
        // Drop every combination of 4 shards out of 12 (495 cases).
        var cases = 0
        for (a in 0 until 12) {
            for (b in a + 1 until 12) {
                for (c in b + 1 until 12) {
                    for (d in c + 1 until 12) {
                        val received = all.filterKeys { it !in setOf(a, b, c, d) }
                        val decoded = assertNotNull(codec.decode(received), "drop $a,$b,$c,$d")
                        for (shard in 0 until 8) assertContentEquals(data[shard], decoded[shard])
                        cases++
                    }
                }
            }
        }
        assertEquals(495, cases)
        assertNull(codec.decode(all.filterKeys { it < 7 }))
    }

    @Test
    fun fecPacketizerRoundTripsWithLoss() {
        val packetizer = FecPacketizer(dataShards = 6, parityShards = 3)
        val payload = ByteArray(1000) { (it * 13 % 251).toByte() }
        val shards = packetizer.packetize(payload)
        assertEquals(9, shards.size)
        val received = shards.withIndex().filter { it.index !in setOf(0, 3, 8) }.associate { it.index to it.value }
        assertContentEquals(payload, packetizer.reassemble(received))
        val tooFew = shards.withIndex().filter { it.index < 5 }.associate { it.index to it.value }
        assertNull(packetizer.reassemble(tooFew))
        assertContentEquals(
            ByteArray(0),
            packetizer.reassemble(
                packetizer.packetize(ByteArray(0)).withIndex().associate {
                    it.index to
                        it.value
                },
            ),
        )
    }

    @Test
    fun rttEstimatorAndCongestionControllerReact() {
        val estimator = RttEstimator()
        repeat(50) { estimator.sample(100.0) }
        assertEquals(100.0, estimator.smoothedRttMillis, 1.0)
        assertTrue(estimator.retransmissionTimeoutMillis() in 100.0..200.0)
        estimator.sample(400.0)
        assertTrue(estimator.smoothedRttMillis > 100.0)
        assertTrue(estimator.queueingDelayMillis() > 0.0)

        val controller = CongestionController(initialWindowBytes = 12_000.0)
        var now = 0L
        repeat(100) {
            controller.onSend(1200)
            now += 10
            controller.onAck(1200, rttSampleMillis = 50.0, nowMillis = now)
        }
        val grownWindow = controller.congestionWindowBytes
        assertTrue(grownWindow > 12_000.0, "window $grownWindow")
        assertTrue(controller.onLoss(now + 1000))
        assertTrue(controller.congestionWindowBytes < grownWindow)
        val afterLoss = controller.congestionWindowBytes
        // Second loss inside one RTT does not cut again.
        assertFalse(controller.onLoss(now + 1010))
        assertEquals(afterLoss, controller.congestionWindowBytes, 1e-9)
        assertTrue(controller.pacingRateBytesPerSecond() > 0.0)
        controller.onTimeout(now + 5000)
        assertTrue(controller.congestionWindowBytes <= 2400.0)
    }

    @Test
    fun jitterBufferOrdersAndSkipsGaps() {
        val buffer = AdaptiveJitterBuffer<String>(targetDelayMillis = 50.0)
        buffer.offer(sequence = 1, senderTimestampMillis = 1000, arrivalMillis = 1100, payload = "b")
        buffer.offer(sequence = 0, senderTimestampMillis = 980, arrivalMillis = 1085, payload = "a")
        assertEquals(emptyList(), buffer.poll(1100))
        assertEquals(listOf("a", "b"), buffer.poll(1200))
        // Sequence 2 never arrives; 3 and 4 play after the delay.
        buffer.offer(sequence = 3, senderTimestampMillis = 1040, arrivalMillis = 1150, payload = "d")
        buffer.offer(sequence = 4, senderTimestampMillis = 1060, arrivalMillis = 1170, payload = "e")
        assertEquals(listOf("d", "e"), buffer.poll(1400))
        assertFalse(buffer.offer(sequence = 2, senderTimestampMillis = 1020, arrivalMillis = 1500, payload = "late"))
        assertEquals(1L, buffer.droppedLateCount)
    }

    @Test
    fun adpcmRoundTripApproximatesSine() {
        val samples = ShortArray(1600) { (sin(2.0 * PI * 440.0 * it / 16000.0) * 20000).toInt().toShort() }
        val encoder = ImaAdpcm.Encoder()
        val coded = encoder.encode(samples)
        assertEquals(800, coded.size)
        val decoded = ImaAdpcm.Decoder().decode(coded, samples.size)
        var errorEnergy = 0.0
        var signalEnergy = 0.0
        for (i in samples.indices) {
            val error = (samples[i] - decoded[i]).toDouble()
            errorEnergy += error * error
            signalEnergy += samples[i].toDouble() * samples[i]
        }
        val snrDb = 10.0 * kotlin.math.log10(signalEnergy / errorEnergy)
        assertTrue(snrDb > 18.0, "ADPCM SNR $snrDb dB")
    }

    @Test
    fun voiceSenderSuppressesSilenceAndReceiverConceals() {
        val sender = VoiceSender(frameSamples = 160)
        val silence = ShortArray(1600)
        assertEquals(0, sender.push(silence).size)
        assertTrue(sender.framesSuppressed >= 10)
        val speech = ShortArray(1600) { (sin(2.0 * PI * 220.0 * it / 16000.0) * 15000).toInt().toShort() }
        val packets = sender.push(speech)
        assertTrue(packets.size >= 8, "packets ${packets.size}")
        val receiver = VoiceReceiver(frameSamples = 160)
        var peak = 0
        for (packet in packets) {
            val decoded = receiver.receive(packet)
            assertEquals(160, decoded.size)
            peak = maxOf(peak, decoded.maxOf { kotlin.math.abs(it.toInt()) })
        }
        assertTrue(peak > 5000)
        val concealed = receiver.conceal()
        assertEquals(160, concealed.size)
        assertTrue(concealed.any { it != 0.toShort() })
        assertEquals(1L, receiver.framesConcealed)
    }

    @Test
    fun voiceActivityAndFrameFormat() {
        val loud = ShortArray(160) { (sin(it * 0.5) * 20000).toInt().toShort() }
        val quiet = ShortArray(160) { 10 }
        assertTrue(VoiceActivity.levelDb(loud) > VoiceActivity.levelDb(quiet) + 30.0)
        assertEquals(-120.0, VoiceActivity.levelDb(ShortArray(160)), 1e-9)
        val vad = VoiceActivity.AdaptiveVad()
        repeat(50) { vad.process(quiet) }
        assertTrue(vad.process(loud))
        val frame = VoiceFrame.Frame(ImaAdpcm.State(-1234, 40), 160, ByteArray(80) { it.toByte() }, silence = false)
        assertEquals(frame, VoiceFrame.unpack(VoiceFrame.pack(frame)))
        assertNull(VoiceFrame.unpack(byteArrayOf(1, 2)))
    }
}

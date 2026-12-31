package dev.ma3d.net

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class QuicMatchReplayTest {
    @Test
    public fun varintRoundTripFuzz() {
        val random = Random(42)
        val values =
            listOf(0L, 1L, 63L, 64L, 16383L, 16384L, 1073741823L, 1073741824L, 4611686018427387903L) +
                List(200) { random.nextLong(0, 1L shl 40) }
        for (value in values) {
            val encoded = QuicVarint.encode(value)
            assertEquals(QuicVarint.encodedSize(value), encoded.size)
            val (decoded, consumed) = QuicVarint.decode(encoded)
            assertEquals(value, decoded)
            assertEquals(encoded.size, consumed)
        }
    }

    /** Pumps packets between endpoints through the link until [untilMs]. */
    private fun pump(
        client: QuicEndpoint,
        server: QuicEndpoint,
        link: SimulatedUdpLink,
        fromMs: Double,
        untilMs: Double,
        stepMs: Double = 5.0,
    ) {
        var now = fromMs
        while (now <= untilMs) {
            for (packet in client.pollOutgoing()) link.send(packet, toServer = true)
            for (packet in server.pollOutgoing()) link.send(packet, toServer = false)
            for ((toServer, packet) in link.advance(now)) {
                if (toServer) server.receive(packet, now) else client.receive(packet, now)
            }
            client.onTick(now)
            server.onTick(now)
            now += stepMs
        }
        for (packet in client.pollOutgoing()) link.send(packet, toServer = true)
        for (packet in server.pollOutgoing()) link.send(packet, toServer = false)
    }

    @Test
    public fun quicHandshakeAndReliableStreamOverLossyLink() {
        val link = SimulatedUdpLink(LinkConfig(latencyMs = 20.0, lossRate = 0.25, seed = 1234L))
        val client = QuicEndpoint(isClient = true)
        val server = QuicEndpoint(isClient = false)
        client.connect(0.0)
        server.connect(0.0)
        pump(client, server, link, 0.0, 2000.0)
        assertEquals(QuicEndpoint.State.CONNECTED, client.state)
        assertEquals(QuicEndpoint.State.CONNECTED, server.state)
        val payload = "hello reliable world ".repeat(20).toByteArray()
        var sent = 0
        var now = 2000.0
        // Send in chunks, pumping between, until all accepted and delivered.
        while (now < 30000.0) {
            if (sent < payload.size) {
                val chunk = payload.copyOfRange(sent, minOf(payload.size, sent + 64))
                val accepted = client.sendStreamData(0L, chunk, fin = sent + chunk.size >= payload.size, nowMs = now)
                sent += accepted
            }
            pump(client, server, link, now, now + 100.0)
            now += 100.0
            if (sent >= payload.size && server.streamBytes(0L).contentEquals(payload)) break
        }
        assertTrue(server.streamBytes(0L).contentEquals(payload), "stream not delivered intact")
        assertTrue(client.smoothedRttMs > 0.0)
        assertTrue(link.droppedPackets > 0, "test should have exercised loss")
        // Bidirectional: server replies on another stream.
        server.sendStreamData(1L, "pong".toByteArray(), fin = true, nowMs = now)
        pump(client, server, link, now, now + 5000.0)
        assertEquals("pong", client.streamBytes(1L).decodeToString())
    }

    @Test
    public fun interestGridHysteresisAndPriority() {
        val grid = InterestGrid(cellSize = 32f, viewRadius = 50f, hysteresis = 10f)
        grid.upsert(InterestEntity(1, Vec3(40f, 0f, 0f)))
        grid.upsert(InterestEntity(2, Vec3(500f, 0f, 0f)))
        grid.upsert(InterestEntity(3, Vec3(45f, 0f, 0f), importance = 10f))
        var update = grid.updateClient(99, Vec3.ZERO)
        assertEquals(listOf(1, 3), update.visible)
        assertEquals(listOf(1, 3), update.entered)
        // Move entity 1 into the hysteresis band: still visible, no flap.
        grid.upsert(InterestEntity(1, Vec3(55f, 0f, 0f)))
        update = grid.updateClient(99, Vec3.ZERO)
        assertEquals(listOf(1, 3), update.visible)
        assertTrue(update.left.isEmpty())
        // Beyond the band: leaves.
        grid.upsert(InterestEntity(1, Vec3(70f, 0f, 0f)))
        update = grid.updateClient(99, Vec3.ZERO)
        assertEquals(listOf(1), update.left)
        // Priority: important entity first under a tight budget.
        assertEquals(listOf(3), grid.prioritised(99, Vec3.ZERO, budget = 1))
        assertTrue(grid.remove(3))
        assertEquals(2, grid.entityCount)
    }

    @Test
    public fun fieldDeltaCodecExactAndQuantised() {
        val baseline =
            mapOf(
                1 to
                    mapOf(
                        "health" to DeltaValue.IntValue(100),
                        "pos" to DeltaValue.Vec3Value(Vec3(1f, 2f, 3f)),
                        "name" to DeltaValue.StringValue("alpha"),
                    ),
                2 to mapOf("health" to DeltaValue.IntValue(50)),
            )
        val current =
            mapOf(
                1 to
                    mapOf(
                        "health" to DeltaValue.IntValue(73),
                        "pos" to DeltaValue.Vec3Value(Vec3(1.5f, 2f, 3f)),
                        "alive" to DeltaValue.BoolValue(true),
                    ),
                3 to mapOf("score" to DeltaValue.FloatValue(9.5f)),
            )
        val decoded = FieldDeltaCodec.decode(baseline, FieldDeltaCodec.encode(baseline, current))
        assertEquals(current, decoded)
        // No change encodes tiny and decodes to baseline.
        val empty = FieldDeltaCodec.encode(baseline, baseline)
        assertEquals(baseline, FieldDeltaCodec.decode(baseline, empty))
        // Quantised floats within quantum; packet smaller than exact for big values.
        val quantum = 0.01f
        val decodedQ =
            FieldDeltaCodec.decode(
                emptyMap(),
                FieldDeltaCodec.encode(emptyMap(), current, floatQuantum = quantum),
                floatQuantum = quantum,
            )
        val pos = (decodedQ[1]?.get("pos") as DeltaValue.Vec3Value).value
        assertTrue(abs(pos.x - 1.5f) <= quantum)
        // Fuzz round-trip.
        val random = Random(7)
        repeat(50) {
            val state =
                (0 until 5).associate { id ->
                    id to
                        mapOf(
                            "hp" to DeltaValue.IntValue(random.nextInt(-100, 1000)),
                            "tag" to DeltaValue.StringValue("t${random.nextInt(4)}"),
                            "on" to DeltaValue.BoolValue(random.nextBoolean()),
                        )
                }
            assertEquals(state, FieldDeltaCodec.decode(emptyMap(), FieldDeltaCodec.encode(emptyMap(), state)))
        }
    }

    @Test
    public fun antiCheatValidation() {
        val validator = AntiCheatValidator(maxSpeedUnitsPerSecond = 10f, tickRate = 60)
        validator.register(PlayerClaim(1, 0, Vec3.ZERO, 0f))
        // Legal move: 0.1 units in one tick.
        assertTrue(validator.validate(PlayerClaim(1, 1, Vec3(0.1f, 0f, 0f), 0f)).isEmpty())
        // Teleport.
        val teleport = validator.validate(PlayerClaim(1, 2, Vec3(500f, 0f, 0f), 0f))
        assertTrue(teleport.any { it.kind == ViolationKind.TELEPORT })
        // Speed hack (moderate).
        val speed = validator.validate(PlayerClaim(1, 3, Vec3(1f, 0f, 0f), 0f))
        assertTrue(speed.any { it.kind == ViolationKind.SPEED })
        // Fire rate: two shots 1 tick apart at max 12/s.
        validator.register(PlayerClaim(2, 0, Vec3.ZERO, 0f))
        validator.validate(PlayerClaim(2, 10, Vec3.ZERO, 0f, fired = true))
        val fire = validator.validate(PlayerClaim(2, 11, Vec3.ZERO, 0f, fired = true))
        assertTrue(fire.any { it.kind == ViolationKind.FIRE_RATE })
        // Impossible stats.
        val stats = validator.validate(PlayerClaim(2, 20, Vec3.ZERO, 0f, health = 9999))
        assertTrue(stats.any { it.kind == ViolationKind.STAT_OUT_OF_RANGE })
        assertTrue(validator.suspicionScore(1) > 0f)
        // Hit validation geometry.
        assertTrue(validator.validateHit(Vec3.ZERO, Vec3(0f, 0f, -1f), Vec3(0.2f, 0f, -10f), hitRadius = 0.5f))
        assertTrue(!validator.validateHit(Vec3.ZERO, Vec3(0f, 0f, -1f), Vec3(5f, 0f, -10f), hitRadius = 0.5f))
        assertTrue(!validator.validateHit(Vec3.ZERO, Vec3(0f, 0f, -1f), Vec3(0f, 0f, 10f), hitRadius = 0.5f))
    }

    @Test
    public fun matchmakingFormsBalancedMatchAndWidens() {
        val matchmaker = Matchmaker(MatchmakingConfig(teamSize = 2, baseRatingTolerance = 100.0))
        // Ratings too far apart for base tolerance.
        matchmaker.enqueue(QueuedPlayer(1, 1000.0, queuedAtMs = 0L))
        matchmaker.enqueue(QueuedPlayer(2, 1050.0, queuedAtMs = 0L))
        matchmaker.enqueue(QueuedPlayer(3, 1400.0, queuedAtMs = 0L))
        matchmaker.enqueue(QueuedPlayer(4, 1450.0, queuedAtMs = 0L))
        assertTrue(matchmaker.formMatches(0L).isEmpty())
        // After waiting, tolerance widens enough.
        val matches = matchmaker.formMatches(60000L)
        assertEquals(1, matches.size)
        assertEquals(0, matchmaker.queueSize)
        val match = matches[0]
        assertEquals(2, match.teamA.size)
        assertEquals(2, match.teamB.size)
        assertTrue(abs(match.averageRatingA() - match.averageRatingB()) < 60.0)
        assertTrue(RatingSystem.winProbability(match.teamA, match.teamB) in 0.3..0.7)
        // Parties stay together.
        val partyMaker = Matchmaker(MatchmakingConfig(teamSize = 3, baseRatingTolerance = 500.0))
        partyMaker.enqueue(QueuedPlayer(1, 1500.0, partyId = 7))
        partyMaker.enqueue(QueuedPlayer(2, 1510.0, partyId = 7))
        for (id in 3..6) partyMaker.enqueue(QueuedPlayer(id, 1500.0 + id * 5))
        val partyMatch = partyMaker.formMatches(0L).single()
        val partyTeam = if (partyMatch.teamA.any { it.id == 1 }) partyMatch.teamA else partyMatch.teamB
        assertTrue(partyTeam.any { it.id == 2 }, "party split across teams")
        partyMaker.enqueue(QueuedPlayer(99, 1500.0))
        assertFailsWith<IllegalArgumentException> { partyMaker.enqueue(QueuedPlayer(99, 1500.0)) }
        // Rating updates.
        val (newA, newB) = RatingSystem.eloUpdate(1600.0, 1400.0, scoreA = 1.0)
        assertTrue(newA > 1600.0 && newB < 1400.0)
        assertTrue(RatingSystem.expectedScore(1600.0, 1400.0) > 0.7)
        val glicko =
            RatingSystem.glickoUpdate(
                RatingSystem.GlickoRating(1500.0, 200.0),
                RatingSystem.GlickoRating(1500.0, 200.0),
                score = 1.0,
            )
        assertTrue(glicko.rating > 1500.0 && glicko.deviation < 200.0)
    }

    @Test
    public fun replayRecordingVerificationAndTamperDetection() {
        val recorder =
            ReplayRecorder(
                ReplayHeader(tickRate = 60, seed = 42L, playerIds = listOf(1, 2), mapName = "arena"),
                snapshotIntervalTicks = 10L,
            )
        var state = 0L

        fun stepHash(inputs: List<InputFrame>): Long {
            for (input in inputs) state = state * 31 + (input.moveX * 100).toLong() + input.buttons
            return state
        }
        for (tick in 0L until 50L) {
            val inputs = listOf(InputFrame(tick, moveX = (tick % 3 - 1).toFloat(), moveZ = 0f, yawRadians = 0f, jump = tick % 17L == 0L))
            recorder.record(tick, inputs, stepHash(inputs), snapshot = byteArrayOf(tick.toByte()))
        }
        assertEquals(50, recorder.frameCount)
        assertTrue(recorder.snapshotTicks().contains(40L))
        assertEquals(40L, recorder.snapshotAtOrBefore(45L)?.first)
        val restored = ReplayRecorder.deserialize(recorder.serialize())
        assertEquals(recorder.finalChainHash, restored.finalChainHash)
        assertEquals(50, restored.frameCount)
        // Verification with the same simulation passes; a different one diverges.
        var verifyState = 0L
        val ok =
            ReplayVerifier.verify(restored) { _, inputs ->
                for (input in inputs) verifyState = verifyState * 31 + (input.moveX * 100).toLong() + input.buttons
                verifyState
            }
        assertTrue(ok.ok)
        val diverged = ReplayVerifier.verify(restored) { tick, _ -> tick }
        assertTrue(!diverged.ok)
        assertTrue(diverged.firstDivergentTick >= 0L)
        // Tampered bytes break the hash chain.
        val bytes = recorder.serialize()
        bytes[bytes.size / 2] = (bytes[bytes.size / 2].toInt() xor 0xFF).toByte()
        assertFailsWith<Exception> { ReplayRecorder.deserialize(bytes) }
        // Spectator delay.
        assertEquals(40, ReplayVerifier.spectatorFrames(restored, currentTick = 49L, delayTicks = 10L).size)
    }
}

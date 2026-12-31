package dev.ma3d.net

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class ReplicationTest {
    private fun snapshot(
        tick: Long,
        count: Int,
        offset: Float = 0f,
    ): WorldSnapshot =
        WorldSnapshot(
            tick,
            (0 until count).map { i ->
                EntitySnapshot(i, Vec3(i * 1.5f + offset, i * 0.1f, -i * 2f), i * 0.1f, 100 - i)
            },
        )

    @Test
    public fun bitWriterReaderRoundtrip() {
        val writer = BitWriter()
        writer.writeBits(0b101, 3)
        writer.writeBoolean(true)
        writer.writeVarUInt(123456789L)
        writer.writeVarInt(-98765L)
        writer.writeFloat(3.14159f)
        writer.writeQuantized(0.25f, -1f, 1f, 12)
        writer.writeString("hola ñandú")
        val reader = BitReader(writer.toByteArray())
        assertEquals(0b101L, reader.readBits(3))
        assertTrue(reader.readBoolean())
        assertEquals(123456789L, reader.readVarUInt())
        assertEquals(-98765L, reader.readVarInt())
        assertEquals(3.14159f, reader.readFloat())
        assertEquals(0.25f, reader.readQuantized(-1f, 1f, 12), 0.001f)
        assertEquals("hola ñandú", reader.readString())
    }

    @Test
    public fun binarySnapshotRoundtripAndSize() {
        val snap = snapshot(100, 20)
        val encoded = BinarySnapshotCodec.encodeFull(snap)
        val decoded = BinarySnapshotCodec.decodeFull(encoded)
        assertEquals(100L, decoded.tick)
        assertEquals(20, decoded.entities.size)
        for ((expected, actual) in snap.entities.zip(decoded.entities)) {
            assertTrue(
                abs(expected.position.x - actual.position.x) <=
                    BinarySnapshotCodec.positionQuantizationError() + 1e-6f,
            )
            assertEquals(expected.health, actual.health)
        }
        val textSize = SnapshotCodec.encode(snap).encodeToByteArray().size
        assertTrue(encoded.size < textSize / 2, "binary ${encoded.size} vs text $textSize")

        val delta = SnapshotCodec.diff(snap, snapshot(101, 20, offset = 0.5f))
        val deltaDecoded = BinarySnapshotCodec.decodeDelta(BinarySnapshotCodec.encodeDelta(delta))
        assertEquals(100L, deltaDecoded.fromTick)
        assertEquals(101L, deltaDecoded.toTick)
        assertEquals(delta.changed.size, deltaDecoded.changed.size)
    }

    @Test
    public fun predictionAndReconciliation() {
        val predictor = ClientPredictor(moveSpeedPerTick = 0.1f)
        for (tick in 0L until 10L) {
            predictor.applyLocalInput(InputFrame(tick, 0f, 1f, 0f, false))
        }
        assertTrue(predictor.predictedPosition.z < -0.9f)
        assertEquals(10, predictor.pendingCount)
        // Server acks tick 5 at a slightly different position.
        val correction = predictor.reconcile(5L, Vec3(0f, 0f, -0.55f))
        assertTrue(correction > 0f)
        assertEquals(4, predictor.pendingCount)
        assertTrue(predictor.predictedPosition.z < -0.9f)
    }

    @Test
    public fun interpolationAndExtrapolation() {
        val buffer = InterpolationBuffer(interpolationDelayTicks = 2)
        buffer.push(snapshot(10, 3, offset = 0f))
        buffer.push(snapshot(12, 3, offset = 2f))
        val mid = buffer.sample(11.0)
        assertEquals(1f, mid.getValue(0).x, 1e-5f)
        val extrapolated = buffer.extrapolate(0, atTick = 14.0)
        assertEquals(4f, extrapolated!!.x, 1e-4f)
        assertEquals(10.0, buffer.renderTickFor(12L))
    }

    @Test
    public fun rollbackResimulatesOnMisprediction() {
        data class State(
            val x: Float,
            val tick: Long,
        )

        fun step(
            state: State,
            local: InputFrame,
            remote: InputFrame,
        ): State = State(state.x + local.moveX + remote.moveX, state.tick + 1)

        val session =
            RollbackSession(
                maxRollbackTicks = 16,
                initialState = State(0f, 0L),
                step = ::step,
                hashState = { it.x.toRawBits().toLong() },
            )
        // Remote inputs unknown: predicted as zero, then repeat last confirmed.
        for (tick in 0L until 10L) {
            session.advance(InputFrame(tick, 1f, 0f, 0f, false))
        }
        assertEquals(10f, session.currentState().x)
        // Real remote input for tick 3 was moveX=5: rollback 7 ticks.
        val resimulated = session.confirmRemoteInput(InputFrame(3L, 5f, 0f, 0f, false))
        assertEquals(7, resimulated)
        assertEquals(15f, session.currentState().x)
        assertEquals(1, session.rollbackCount)
        // Confirming an already-correct prediction does not roll back.
        val session2 =
            RollbackSession(
                maxRollbackTicks = 16,
                initialState = State(0f, 0L),
                step = ::step,
                hashState = { 0L },
            )
        session2.confirmRemoteInput(InputFrame(0L, 2f, 0f, 0f, false))
        session2.advance(InputFrame(0L, 1f, 0f, 0f, false))
        assertEquals(3f, session2.currentState().x)
        assertEquals(0, session2.rollbackCount)
    }

    @Test
    public fun rpcCodecAndDispatch() {
        val call =
            RpcCall(
                method = "applyDamage",
                targetEntity = 42,
                arguments =
                    listOf(
                        RpcArgument.IntArg(25),
                        RpcArgument.FloatArg(1.5f),
                        RpcArgument.BoolArg(true),
                        RpcArgument.StringArg("fire"),
                        RpcArgument.Vec3Arg(Vec3(1f, 2f, 3f)),
                    ),
            )
        val decoded = RpcCodec.decode(RpcCodec.encode(call))
        assertEquals(call, decoded)

        val dispatcher = RpcDispatcher()
        var received: RpcCall? = null
        dispatcher.register("applyDamage") { received = it }
        assertTrue(dispatcher.dispatchEncoded(RpcCodec.encode(call)))
        assertEquals(call, received)
        assertEquals(1, dispatcher.callCount("applyDamage"))
        assertTrue(!dispatcher.dispatch(RpcCall("nope", 0, emptyList())))
        assertEquals(1, dispatcher.unknownCallCount)
    }

    @Test
    public fun lobbyFlow() {
        val lobby = Lobby(maxPlayers = 4, minPlayers = 2, countdownTicks = 3)
        assertTrue(lobby.join(1, "Ana"))
        assertTrue(lobby.join(2, "Beto"))
        assertTrue(!lobby.join(1, "Dup"))
        assertEquals(1, lobby.hostId)
        lobby.setReady(1, true)
        assertEquals(LobbyState.WAITING, lobby.state)
        lobby.setReady(2, true)
        assertEquals(LobbyState.READY_CHECK, lobby.state)
        assertTrue(!lobby.startCountdown(byPlayerId = 2))
        assertTrue(lobby.startCountdown(byPlayerId = 1))
        assertTrue(!lobby.tick())
        assertTrue(!lobby.tick())
        assertTrue(lobby.tick())
        assertEquals(LobbyState.IN_GAME, lobby.state)
        lobby.finishGame()
        assertEquals(LobbyState.FINISHED, lobby.state)
    }

    @Test
    public fun reliableChannelOrdersAndRetransmits() {
        val sender = ReliableChannel(retransmitAfterTicks = 5)
        val receiver = ReliableChannel()
        val packet0 = sender.send("zero".encodeToByteArray(), nowTick = 0)
        val packet1 = sender.send("one".encodeToByteArray(), nowTick = 0)
        val packet2 = sender.send("two".encodeToByteArray(), nowTick = 0)
        // Deliver out of order: 2, 0, 1. Only in-order payloads are delivered.
        assertTrue(receiver.receive(packet2).isEmpty())
        val first = receiver.receive(packet0)
        assertEquals(1, first.size)
        assertEquals("zero", first[0].decodeToString())
        val rest = receiver.receive(packet1)
        assertEquals(listOf("one", "two"), rest.map { it.decodeToString() })
        // Duplicate delivery is ignored.
        assertTrue(receiver.receive(packet1).isEmpty())
        // Ack prunes sender queue.
        sender.receive(receiver.ackPacket())
        assertEquals(0, sender.unackedCount)

        // Retransmission after timeout.
        val sender2 = ReliableChannel(retransmitAfterTicks = 5)
        sender2.send("lost".encodeToByteArray(), nowTick = 0)
        assertTrue(sender2.retransmissions(nowTick = 3).isEmpty())
        assertEquals(1, sender2.retransmissions(nowTick = 6).size)
        assertEquals(1, sender2.retransmitCount)
    }

    @Test
    public fun interestManagementAndLagCompensation() {
        val entities =
            (0 until 50).map { i ->
                EntitySnapshot(i, Vec3(i * 10f, 0f, 0f), 0f, 100)
            }
        val selected = InterestManagement.select(entities, Vec3.ZERO, budget = 5, maxDistance = 100f)
        assertEquals(5, selected.size)
        assertTrue(selected.all { it.entityIndex < 10 })
        val nearby = InterestManagement.nearbyByGrid(entities, Vec3.ZERO, cellSize = 16f)
        assertTrue(nearby.size in 2..4)

        val lag = LagCompensator()
        lag.record(WorldSnapshot(10, listOf(EntitySnapshot(1, Vec3(0f, 0f, -10f), 0f, 100))))
        lag.record(WorldSnapshot(12, listOf(EntitySnapshot(1, Vec3(2f, 0f, -10f), 0f, 100))))
        val rewound = lag.positionAt(1, 11.0)
        assertEquals(1f, rewound!!.x, 1e-5f)
        val hit = lag.raycastAt(Vec3(1f, 0f, 0f), Vec3(0f, 0f, -1f), tick = 11.0)
        assertEquals(1, hit)
        assertEquals(null, lag.raycastAt(Vec3(5f, 0f, 0f), Vec3(0f, 0f, -1f), tick = 11.0))
    }

    @Test
    public fun bandwidthMeter() {
        val meter = BandwidthMeter(budgetBytesPerSecond = 10_000.0, ticksPerSecond = 60.0)
        repeat(100) { meter.recordTick(100) }
        assertEquals(6000.0, meter.bytesPerSecond(), 100.0)
        assertTrue(!meter.overBudget())
        repeat(200) { meter.recordTick(1000) }
        assertTrue(meter.overBudget())
        assertTrue(meter.suggestedRateScale() < 1.0)
    }
}

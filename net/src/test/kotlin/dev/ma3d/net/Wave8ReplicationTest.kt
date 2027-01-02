package dev.ma3d.net

import dev.ma3d.core.DetInputFrame
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedVec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave8ReplicationTest {
    private fun entity(
        id: Int,
        x: Double,
        owner: Int = -1,
    ): ReplicatedEntity = ReplicatedEntity(id, FixedVec3.of(x, 0.0, 0.0), ownerId = owner)

    @Test fun `delta codec round trips spawn move despawn`() {
        val baseline = DetWorldSnapshot(10L, listOf(entity(1, 0.0), entity(2, 5.0), entity(3, 9.0)))
        val current =
            DetWorldSnapshot(
                11L,
                listOf(
                    entity(1, 0.0),
                    entity(2, 5.5).copy(health = Fixed32.HALF),
                    entity(4, 1.0, owner = 7),
                ),
            )
        val encoded = SnapshotDeltaCodec.encode(baseline, current)
        assertEquals(1, encoded.spawnedEntities)
        assertEquals(1, encoded.despawnedEntities)
        assertEquals(2, encoded.changedEntities)
        val decoded = SnapshotDeltaCodec.decode(baseline, encoded.bytes)
        assertEquals(current.hash64(), decoded.hash64())
        // Full snapshot from no baseline.
        val full = SnapshotDeltaCodec.encode(null, current)
        assertEquals(current.hash64(), SnapshotDeltaCodec.decode(null, full.bytes).hash64())
        // Unchanged world encodes to almost nothing.
        val empty = SnapshotDeltaCodec.encode(current, DetWorldSnapshot(12L, current.entities))
        assertEquals(0, empty.changedEntities)
        assertTrue(empty.sizeBytes < 16)
    }

    @Test fun `interest manager hysteresis and priority`() {
        val manager = InterestManager(Fixed32.ofInt(10), Fixed32.ofInt(15), maxEntitiesPerClient = 2)
        val entities = listOf(entity(1, 3.0), entity(2, 8.0), entity(3, 50.0), entity(4, 90.0, owner = 1))
        val result = manager.update(1, FixedVec3.ZERO, entities)
        assertEquals(listOf(4, 1), result.entities.map { it.entityId })
        assertTrue(3 !in result.entities.map { it.entityId })
        // Entity at 12 stays relevant once inside (exit radius 15).
        val moved = listOf(entity(1, 12.0))
        val second = manager.update(1, FixedVec3.ZERO, moved)
        assertEquals(listOf(1), second.entities.map { it.entityId })
        val third = manager.update(1, FixedVec3.ZERO, listOf(entity(1, 20.0)))
        assertTrue(third.entities.isEmpty())
        assertEquals(listOf(1), third.exited)
    }

    @Test fun `interpolator blends and extrapolates`() {
        val interpolator = DetSnapshotInterpolator(interpolationDelayTicks = 0L)
        interpolator.push(DetWorldSnapshot(0L, listOf(entity(1, 0.0).copy(velocity = FixedVec3.of(60.0, 0.0, 0.0)))))
        interpolator.push(DetWorldSnapshot(10L, listOf(entity(1, 10.0).copy(velocity = FixedVec3.of(60.0, 0.0, 0.0)))))
        val middle = interpolator.sample(Fixed32.ofInt(5))
        assertEquals(Fixed32.ofInt(5), middle.first().position.x)
        val ahead = interpolator.sample(Fixed32.ofInt(12))
        assertTrue(ahead.first().position.x > Fixed32.ofInt(10))
    }

    @Test fun `lag compensation rewinds within bounds`() {
        val history = LagCompensationHistory(maxRewindTicks = 16L)
        for (tick in 0L..30L) {
            history.record(DetWorldSnapshot(tick, listOf(entity(5, tick.toDouble()))))
        }
        val hit =
            history.raycastRewound(
                clientTick = 20L,
                currentTick = 30L,
                origin = FixedVec3.of(20.0, 0.0, -10.0),
                direction = FixedVec3.of(0.0, 0.0, 1.0),
                maxDistance = Fixed32.ofInt(50),
            )
        assertNotNull(hit)
        assertEquals(5, hit.first)
        // Ancient tick clamps to the rewind window (tick 14 position).
        val clamped = history.snapshotAt(0L, currentTick = 30L)!!
        assertEquals(14L, clamped.tick)
    }

    @Test fun `client replication baseline follows acks`() {
        val state = ClientReplicationState(1)
        val first = DetWorldSnapshot(1L, listOf(entity(1, 0.0)))
        state.encodeFor(first)
        assertEquals(null, state.lastAckedSnapshot)
        assertTrue(state.onAck(1L))
        assertEquals(1L, state.lastAckedSnapshot!!.tick)
        val second = DetWorldSnapshot(2L, listOf(entity(1, 0.1)))
        val encoded = state.encodeFor(second)
        val decoded = SnapshotDeltaCodec.decode(state.lastAckedSnapshot, encoded.bytes)
        assertEquals(second.hash64(), decoded.hash64())
        assertTrue(state.averagePacketBytes() > 0.0)
    }

    @Test fun `dedicated server steps replicates and predicts missing inputs`() {
        var simulatedTick = -1L
        val server =
            DedicatedServerCore(
                stepGame = { tick, inputs ->
                    simulatedTick = tick
                    inputs.map { input ->
                        ReplicatedEntity(
                            entityId = input.playerId,
                            position = FixedVec3.of(tick.toDouble(), 0.0, 0.0),
                            ownerId = input.playerId,
                        )
                    }
                },
                stateHash = { simulatedTick * 31 },
            )
        server.connect(1)
        server.connect(2)
        server.submitInput(DetInputFrame(0L, 1, buttons = 1))
        val packets = server.step()
        assertEquals(2, packets.size)
        assertEquals(1L, server.inputsApplied)
        assertEquals(1L, server.inputsPredicted)
        assertEquals(1L, server.tick)
        // Client 1 can decode its packet from no baseline.
        val decoded = SnapshotDeltaCodec.decode(null, packets.getValue(1).bytes)
        assertTrue(decoded.entities.any { it.ownerId == 1 })
        assertTrue(server.onAck(1, 0L))
        server.disconnect(2)
        assertEquals(1, server.clientCount)
    }

    @Test fun `bandwidth budget and position quantizer`() {
        val budget = BandwidthBudget(bytesPerSecond = 1000, burstBytes = 250)
        assertTrue(budget.tryConsume(250))
        assertTrue(!budget.tryConsume(10))
        budget.refill(0.5)
        assertTrue(budget.tryConsume(100))
        assertEquals(10, budget.maxSnapshotsPerSecond(100))
        val position = FixedVec3.of(12.34, -56.78, 9.01)
        val decoded = PositionQuantizer.decode(PositionQuantizer.encode(position))
        assertTrue(position.distanceTo(decoded).toDouble() < 0.01)
        assertTrue(PositionQuantizer.maxErrorMeters < 0.01)
    }
}

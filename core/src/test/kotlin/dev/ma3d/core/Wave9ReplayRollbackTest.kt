package dev.ma3d.core

import dev.ma3d.math.DetHash64
import dev.ma3d.math.Fixed32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave9ReplayRollbackTest {
    /** Tiny deterministic sim: positions integrate inputs, integer only. */
    private class ToySim : DetSimulation<LongArray> {
        private var positions = longArrayOf(0L, 0L)
        override var tick: Long = 0L
            private set

        override fun snapshot(): LongArray = longArrayOf(positions[0], positions[1], tick)

        override fun restore(snapshot: LongArray) {
            positions = longArrayOf(snapshot[0], snapshot[1])
            tick = snapshot[2]
        }

        override fun step(inputs: List<DetInputFrame>) {
            for (input in inputs) {
                val index = (input.playerId - 1).coerceIn(0, 1)
                positions[index] += input.axisX.raw.toLong() + input.buttons.toLong()
            }
            tick++
        }

        override fun stateHash(): Long =
            DetHash64()
                .mix(0, tick)
                .mix(1, positions[0])
                .mix(2, positions[1])
                .value

        fun position(player: Int): Long = positions[player - 1]
    }

    private fun frame(
        tick: Long,
        player: Int,
        axis: Double,
    ): DetInputFrame = DetInputFrame(tick, player, 0, axisX = Fixed32.ofDouble(axis))

    @Test
    fun `ggpo prediction rollback matches on-time reference`() {
        val session = GgpoSession(ToySim(), listOf(1, 2), localPlayerId = 1, inputDelayTicks = 0)
        repeat(20) { tick ->
            session.addLocalInput(frame(tick.toLong(), 1, 1.0))
            session.advance()
        }
        val report = session.confirmInput(frame(5, 2, 3.0))
        assertTrue(report.mispredicted)
        assertEquals(15, report.resimulatedTicks)

        val reference = GgpoSession(ToySim(), listOf(1, 2), localPlayerId = 1, inputDelayTicks = 0)
        reference.confirmInput(frame(5, 2, 3.0))
        repeat(20) { tick ->
            reference.addLocalInput(frame(tick.toLong(), 1, 1.0))
            reference.advance()
        }
        assertEquals(reference.hashAt(20), session.hashAt(20))
        val stats = session.stats()
        assertEquals(1, stats.mispredictions)
        assertEquals(15, stats.maxRollbackDepth)
    }

    @Test
    fun `ggpo matching prediction is free and delay applies`() {
        val session = GgpoSession(ToySim(), listOf(1, 2), localPlayerId = 1, inputDelayTicks = 2)
        val effective = session.addLocalInput(frame(0, 1, 1.0))
        assertEquals(2L, effective)
        repeat(5) { session.advance() }
        val report = session.confirmInput(frame(3, 2, 0.0))
        assertFalse(report.mispredicted)
        assertEquals(0, report.resimulatedTicks)
        assertTrue(session.isPredicted(4, 2))
    }

    @Test
    fun `sync test passes for deterministic sim`() {
        val inputs =
            (0L until 50L).associateWith { tick ->
                listOf(frame(tick, 1, 1.0), frame(tick, 2, if (tick % 3L == 0L) 2.0 else 0.0))
            }
        val result = DetSyncTest.run({ ToySim() }, inputs, rollbackEvery = 7, rollbackDepth = 3)
        assertTrue(result.passed, "diverged at ${result.firstDivergentTick}")
        assertEquals(50, result.ticksRun)
    }

    @Test
    fun `replay recorder seek verify encode decode`() {
        val recorder =
            DetReplayRecorder<LongArray>(
                checkpointEvery = 10,
                snapshotEncoder = { snapshot ->
                    val writer = DetByteWriter()
                    for (value in snapshot) writer.writeLong(value)
                    writer.toByteArray()
                },
                snapshotDecoder = { bytes ->
                    val reader = DetByteReader(bytes)
                    longArrayOf(reader.readLong(), reader.readLong(), reader.readLong())
                },
            )
        val sim = ToySim()
        repeat(35) { tick ->
            val inputs = listOf(frame(tick.toLong(), 1, 1.0), frame(tick.toLong(), 2, 0.5))
            recorder.recordTick(sim, inputs)
            sim.step(inputs)
        }
        assertEquals(4, recorder.checkpointCount)
        val seekSim = ToySim()
        val resimulated = recorder.seek(seekSim, 27)
        assertEquals(7, resimulated)
        assertEquals(27L, seekSim.tick)
        assertNull(recorder.verify(ToySim()))

        val encoded = recorder.encode()
        val decoded =
            DetReplayRecorder.decode(
                encoded,
                snapshotEncoder = { snapshot ->
                    val writer = DetByteWriter()
                    for (value in snapshot) writer.writeLong(value)
                    writer.toByteArray()
                },
                snapshotDecoder = { bytes ->
                    val reader = DetByteReader(bytes)
                    longArrayOf(reader.readLong(), reader.readLong(), reader.readLong())
                },
            )
        assertEquals(recorder.tickCount, decoded.tickCount)
        assertEquals(recorder.hashAt(20), decoded.hashAt(20))
        assertNull(decoded.verify(ToySim()))
    }

    @Test
    fun `frame advantage pacing and input delay`() {
        assertEquals(6L, DetFrameAdvantage.advantage(20, 14))
        assertEquals(DetPacingDecision.STALL, DetFrameAdvantage.decide(10))
        assertEquals(DetPacingDecision.NORMAL, DetFrameAdvantage.decide(2))
        assertEquals(DetPacingDecision.SPEED_UP, DetFrameAdvantage.decide(-3))
        assertEquals(2, DetFrameAdvantage.recommendedInputDelay(33, 16))
        assertTrue(DetFrameAdvantage.recommendedInputDelay(500, 16) <= 8)
    }

    @Test
    fun `desync report finds first divergence`() {
        val local = (0L..10L).associateWith { it * 100 }
        val remote = local.toMutableMap()
        remote[7] = 999L
        remote[9] = 888L
        val report = DetDesyncReport.compare(local, remote)
        assertFalse(report.inSync)
        assertEquals(7L, report.firstDivergentTick)
        assertTrue(report.describe().contains("tick 7"))
        val synced = DetDesyncReport.compare(local, local)
        assertTrue(synced.inSync)
        assertNull(synced.firstDivergentTick)
    }

    @Test
    fun `tick accumulator whole ticks alpha and drop`() {
        val accumulator = DetTickAccumulator(tickNanos = 16_000_000, maxTicksPerFrame = 3)
        assertEquals(1, accumulator.advance(20_000_000))
        assertTrue(accumulator.alpha.toDouble() in 0.2..0.3)
        assertEquals(3, accumulator.advance(200_000_000))
        assertTrue(accumulator.droppedNanos > 0)
        assertEquals(4L, accumulator.totalTicks)
        val snapshot = accumulator.snapshot()
        accumulator.reset()
        accumulator.restore(snapshot)
        assertEquals(4L, accumulator.totalTicks)
        assertNotNull(accumulator.alpha)
    }
}

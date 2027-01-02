package dev.ma3d.core

import dev.ma3d.math.Fixed32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Wave8DeterminismReplayTest {
    @Test fun `fixed step clock accumulates and drops excess`() {
        val clock = DetFixedStepClock(ticksPerSecond = 60, maxTicksPerFrame = 5)
        assertEquals(1, clock.advance(clock.tickDurationNanos))
        assertEquals(0, clock.advance(clock.tickDurationNanos / 2))
        assertEquals(1, clock.advance(clock.tickDurationNanos / 2 + 1))
        assertEquals(5, clock.advance(clock.tickDurationNanos * 100))
        assertTrue(clock.droppedNanos > 0)
        clock.paused = true
        assertEquals(0, clock.advance(clock.tickDurationNanos * 10))
        val snapshot = clock.snapshot()
        val restored = DetFixedStepClock()
        restored.restore(snapshot)
        assertEquals(clock.tick, restored.tick)
    }

    @Test fun `byte codec round trips varints and strings`() {
        val writer = DetByteWriter()
        writer.writeVarInt(-123456).writeVarInt(0).writeVarInt(Int.MAX_VALUE)
        writer.writeVarLongSigned(-9_000_000_000L).writeString("ma3d-ñ")
        writer.writeFixed(Fixed32.ofDouble(1.25)).writeLong(-42L)
        val reader = DetByteReader(writer.toByteArray())
        assertEquals(-123456, reader.readVarInt())
        assertEquals(0, reader.readVarInt())
        assertEquals(Int.MAX_VALUE, reader.readVarInt())
        assertEquals(-9_000_000_000L, reader.readVarLongSigned())
        assertEquals("ma3d-ñ", reader.readString())
        assertEquals(Fixed32.ofDouble(1.25), reader.readFixed())
        assertEquals(-42L, reader.readLong())
        assertTrue(reader.exhausted)
    }

    @Test fun `input frame codec and edge detection`() {
        val frame = DetInputFrame(10L, 2, buttons = 0b101, axisX = Fixed32.HALF, yaw = Fixed32.ONE)
        assertEquals(frame, DetInputFrame.decode(frame.encode()))
        val previous = DetInputFrame(9L, 2, buttons = 0b001)
        assertTrue(frame.justPressed(2, previous))
        assertTrue(!frame.justPressed(0, previous))
        assertTrue(DetInputFrame(11L, 2, 0).justReleased(0, frame))
    }

    @Test fun `replay encode decode verify and divergence`() {
        var state = 0L
        val replay = DetReplay(seed = 42L, configHash = 777L, ticksPerSecond = 60)
        replay.metadata = mapOf("map" to "arena", "mode" to "duel")
        for (tick in 0L until 120L) {
            val input = DetInputFrame(tick, 1, buttons = (tick % 4).toInt(), axisX = Fixed32.ofRatio(1, 3))
            replay.recordInput(input)
            state = state * 31 + input.hash64()
            replay.recordHash(tick, state)
        }
        val decoded = DetReplay.decode(replay.encode())
        assertEquals(42L, decoded.seed)
        assertEquals("arena", decoded.metadata["map"])
        assertEquals(replay.chainHash(), decoded.chainHash())

        var verifyState = 0L
        val ok =
            DetReplayVerifier.verify(
                decoded,
                expectedConfigHash = 777L,
                step = { _, inputs -> inputs.forEach { verifyState = verifyState * 31 + it.hash64() } },
                stateHash = { verifyState },
            )
        assertTrue(ok is DetVerifyResult.Ok && ok.ticksVerified == 120L)

        val mismatch = DetReplayVerifier.verify(decoded, 1L, { _, _ -> }, { 0L })
        assertTrue(mismatch is DetVerifyResult.ConfigMismatch)

        var tamperedState = 0L
        val diverged =
            DetReplayVerifier.verify(
                decoded,
                777L,
                step = { tick, inputs ->
                    inputs.forEach { tamperedState = tamperedState * 31 + it.hash64() }
                    if (tick == 50L) tamperedState += 1
                },
                stateHash = { tamperedState },
            )
        assertTrue(diverged is DetVerifyResult.Diverged && diverged.firstTick == 50L)
    }

    @Test fun `first divergence bisection`() {
        val left = (0L until 100L).associateWith { it * 7 }
        val right = left.toMutableMap()
        assertEquals(null, DetReplayVerifier.firstDivergence(left, right))
        right[63L] = -1L
        for (tick in 64L until 100L) right[tick] = -tick
        assertEquals(63L, DetReplayVerifier.firstDivergence(left, right))
    }

    @Test fun `input buffer predicts and detects misprediction`() {
        val buffer = DetInputBuffer(inputDelayTicks = 2)
        assertEquals(12L, buffer.effectiveTick(10L))
        buffer.confirm(DetInputFrame(10L, 1, buttons = 1))
        val predicted = buffer.inputFor(11L, 1)
        assertEquals(1, predicted.buttons)
        assertTrue(!buffer.isConfirmed(11L, 1))
        val matched = buffer.confirm(DetInputFrame(11L, 1, buttons = 1))
        assertTrue(matched)
        buffer.inputFor(12L, 1)
        val mispredicted = buffer.confirm(DetInputFrame(12L, 1, buttons = 2))
        assertTrue(!mispredicted)
        assertEquals(1L, buffer.mispredictions)
    }

    @Test fun `rng streams and event queue are deterministic`() {
        val streams = DetRngStreams(99L)
        val aiFirst = streams.stream("ai").nextInt(1000)
        streams.stream("loot").nextInt(1000)
        val snapshot = streams.snapshot()
        val expected = streams.stream("ai").nextInt(1000)
        streams.restore(snapshot)
        assertEquals(expected, streams.stream("ai").nextInt(1000))
        assertTrue(aiFirst in 0..999)

        val queue = DetEventQueue<String>()
        queue.schedule(10L, "b")
        queue.schedule(5L, "a")
        queue.schedule(10L, "c")
        assertEquals(listOf("a"), queue.drainDue(5L))
        assertEquals(listOf("b", "c"), queue.drainDue(10L))
        assertEquals(0, queue.size)
    }
}

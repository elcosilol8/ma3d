package dev.ma3d.gameplay

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class FixedStepReplayTest {
    @Test
    public fun slicingDoesNotChangeStepSequence() {
        val coarse = FixedStepLoop(stepSeconds = 1.0 / 60.0)
        val fine = FixedStepLoop(stepSeconds = 1.0 / 60.0)
        val coarseSteps = mutableListOf<Long>()
        val fineSteps = mutableListOf<Long>()
        repeat(30) { coarse.advance(1.0 / 30.0) { coarseSteps.add(it) } }
        repeat(60) { fine.advance(1.0 / 60.0) { fineSteps.add(it) } }
        assertEquals((0L until 60L).toList(), coarseSteps)
        assertEquals(coarseSteps, fineSteps)
        // Irregular slicing covering the same total time.
        val irregular = FixedStepLoop(stepSeconds = 1.0 / 60.0)
        val irregularSteps = mutableListOf<Long>()
        for (frame in listOf(0.5, 0.25, 0.125, 0.125)) {
            irregular.advance(frame) { irregularSteps.add(it) }
        }
        assertEquals(20, irregularSteps.size) // capped at maxStepsPerFrame=5 per frame, 4 frames
        assertTrue(irregular.droppedSeconds > 0.0)
    }

    @Test
    public fun accumulatorAlphaAndSpiralGuard() {
        val loop = FixedStepLoop(stepSeconds = 0.1, maxStepsPerFrame = 3)
        assertEquals(0, loop.advance(0.05) {})
        assertEquals(0.5, loop.interpolationAlpha, 0.001)
        assertEquals(1, loop.advance(0.05) {})
        assertEquals(0.0, loop.interpolationAlpha, 0.001)
        assertEquals(3, loop.advance(10.0) {})
        assertTrue(loop.droppedSeconds > 9.0)
        assertEquals(4L, loop.stepsExecuted)
        assertEquals(0.4, loop.simulatedSeconds, 0.001)
    }

    @Test
    public fun pauseStepOnceAndTimeScale() {
        val loop = FixedStepLoop(stepSeconds = 0.1)
        loop.pause()
        assertEquals(0, loop.advance(1.0) {})
        loop.stepOnce()
        loop.stepOnce()
        val seen = mutableListOf<Long>()
        assertEquals(2, loop.advance(0.0) { seen.add(it) })
        assertEquals(listOf(0L, 1L), seen)
        loop.resume()
        loop.timeScale = 0.5
        assertEquals(1, loop.advance(0.2) {})
        loop.timeScale = 2.0
        assertEquals(2, loop.advance(0.1) {})
        assertFailsWith<IllegalArgumentException> { loop.timeScale = -1.0 }
        assertFailsWith<IllegalArgumentException> { loop.advance(-0.1) {} }
    }

    @Test
    public fun runStepsContinuesIndexSequence() {
        val loop = FixedStepLoop(stepSeconds = 0.1)
        loop.advance(0.2) {}
        val seen = mutableListOf<Long>()
        loop.runSteps(3) { seen.add(it) }
        assertEquals(listOf(2L, 3L, 4L), seen)
        assertEquals(5L, FixedStepLoop.stepsFor(0.5, 0.1))
        assertTrue(loop.report().contains("steps=5"))
        loop.reset()
        assertEquals(0L, loop.nextStepIndex)
    }

    @Test
    public fun framePacerAndInterpolator() {
        val pacer = FramePacer(smoothing = 0.5)
        pacer.record(0.016)
        pacer.record(0.032)
        assertEquals(2L, pacer.frames)
        assertEquals(0.024, pacer.averageFrameSeconds, 0.0001)
        assertEquals(0.032, pacer.worstFrameSeconds, 0.0001)
        assertFalse(pacer.meetsTarget(60.0))
        repeat(20) { pacer.record(0.01) }
        assertTrue(pacer.meetsTarget(60.0))
        assertTrue(pacer.report().contains("pacer"))

        val interpolator = StateInterpolator()
        interpolator.push(mapOf("hero" to floatArrayOf(0f, 0f)))
        interpolator.push(mapOf("hero" to floatArrayOf(10f, 4f), "new" to floatArrayOf(7f, 7f)))
        val blended = interpolator.sample("hero", 0.25)!!
        assertEquals(2.5f, blended[0], 0.001f)
        assertEquals(1f, blended[1], 0.001f)
        // Newly spawned keys snap instead of sliding from origin.
        assertEquals(7f, interpolator.sample("new", 0.0)!![0], 0.001f)
        assertNull(interpolator.sample("missing", 0.5))
        // Angle blend takes the short arc across the wrap.
        val angle = StateInterpolator.blendAngle(3.0f, -3.0f, 0.5f)
        assertTrue(kotlin.math.abs(angle) > 3.0f)
    }

    private data class TestInput(
        val moveX: Int,
        val buttons: Int,
    )

    private val codec =
        object : InputCodec<TestInput> {
            override fun encode(input: TestInput): LongArray = longArrayOf(input.moveX.toLong(), input.buttons.toLong())

            override fun decode(words: LongArray): TestInput = TestInput(words[0].toInt(), words[1].toInt())
        }

    /** Tiny deterministic sim: position integrates moveX, hash folds state. */
    private fun simulate(
        seed: Long,
        inputs: List<TestInput>,
    ): List<Long> {
        var position = seed
        var velocity = 0L
        return inputs.map { input ->
            velocity += input.moveX
            if (input.buttons and 1 != 0) velocity = 0L
            position += velocity
            StateHasher.hashOf(position, velocity)
        }
    }

    @Test
    public fun replayRoundTripsAndVerifies() {
        val inputs =
            List(120) { tick ->
                TestInput(moveX = if (tick % 17 == 0) 1 else 0, buttons = if (tick == 60) 1 else 0)
            }
        val hashes = simulate(42L, inputs)
        val recorder = ReplayRecorder(42L, codec)
        inputs.forEachIndexed { tick, input -> recorder.record(input, hashes[tick]) }
        val log = recorder.finish()
        assertEquals(120, log.ticks)
        assertEquals(hashes.last(), log.finalHash)

        val text = log.serialize()
        assertTrue(text.startsWith("MA3D_REPLAY version=1 seed=42 ticks=120"))
        assertTrue(text.contains("run ")) // RLE present for idle stretches
        val parsed = ReplayLog.parse(text, codec)
        assertEquals(log.chainHash, parsed.chainHash)
        assertEquals(inputs, parsed.inputs)
        assertEquals(hashes, parsed.tickHashes)

        var position = 42L
        var velocity = 0L
        val verdict =
            ReplayVerifier.verify(parsed) { _, input ->
                velocity += input.moveX
                if (input.buttons and 1 != 0) velocity = 0L
                position += velocity
                StateHasher.hashOf(position, velocity)
            }
        assertTrue(verdict is ReplayVerdict.Verified)
        assertEquals(120, (verdict as ReplayVerdict.Verified).ticks)
    }

    @Test
    public fun replayDivergenceReportsFirstBadTick() {
        val inputs = List(50) { TestInput(1, 0) }
        val hashes = simulate(7L, inputs)
        val recorder = ReplayRecorder(7L, codec)
        inputs.forEachIndexed { tick, input -> recorder.record(input, hashes[tick]) }
        val log = recorder.finish()
        // Simulate with a bug introduced at tick 20.
        var position = 7L
        var velocity = 0L
        val verdict =
            ReplayVerifier.verify(log) { tick, input ->
                velocity += input.moveX + if (tick == 20) 5 else 0
                position += velocity
                StateHasher.hashOf(position, velocity)
            }
        assertTrue(verdict is ReplayVerdict.Diverged)
        assertEquals(20, (verdict as ReplayVerdict.Diverged).firstDivergentTick)
    }

    @Test
    public fun tamperedReplayFailsChainCheck() {
        val inputs = List(10) { TestInput(0, 0) }
        val hashes = simulate(1L, inputs)
        val recorder = ReplayRecorder(1L, codec)
        inputs.forEachIndexed { tick, input -> recorder.record(input, hashes[tick]) }
        val text = recorder.finish().serialize()
        val tampered = text.replaceFirst("run 10 0,0", "run 10 1,0")
        assertFailsWith<IllegalArgumentException> { ReplayLog.parse(tampered, codec) }
        assertFailsWith<IllegalArgumentException> { ReplayLog.parse("nonsense", codec) }
    }

    @Test
    public fun firstDivergenceBetweenPeers() {
        fun logOf(inputs: List<TestInput>): ReplayLog<TestInput> {
            val hashes = simulate(3L, inputs)
            val recorder = ReplayRecorder(3L, codec)
            inputs.forEachIndexed { tick, input -> recorder.record(input, hashes[tick]) }
            return recorder.finish()
        }
        val a = logOf(List(30) { TestInput(1, 0) })
        val b = logOf(List(30) { tick -> TestInput(if (tick == 12) 2 else 1, 0) })
        assertEquals(12, ReplayVerifier.firstDivergence(a, b, codec))
        assertNull(ReplayVerifier.firstDivergence(a, a, codec))
    }

    @Test
    public fun stateHasherIsStableAndFieldSensitive() {
        val first =
            StateHasher()
                .foldInt(1)
                .foldFloat(2.5f)
                .foldString("ember")
                .result()
        val second =
            StateHasher()
                .foldInt(1)
                .foldFloat(2.5f)
                .foldString("ember")
                .result()
        val different =
            StateHasher()
                .foldInt(1)
                .foldFloat(2.5f)
                .foldString("embers")
                .result()
        assertEquals(first, second)
        assertTrue(first != different)
        assertEquals(16, StateHasher.hex(first).length)
        assertEquals(first, StateHasher.parseHex(StateHasher.hex(first)))
    }
}

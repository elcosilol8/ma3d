package dev.ma3d.testkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class HeadlessSimulationTest {
    private data class Ball(
        val x: Float,
        val velocity: Float,
    )

    private fun ballSimulation(): HeadlessSimulation<Ball> =
        HeadlessSimulation(
            initialState = Ball(0f, 0f),
            step = { state, input, _ ->
                val thrust = input.value("thrust")
                val velocity = (state.velocity + thrust * 0.1f) * 0.99f
                Ball(state.x + velocity, velocity)
            },
            hashState = { state ->
                (state.x.toBits().toLong() shl 32) or (state.velocity.toBits().toLong() and 0xFFFFFFFFL)
            },
            invariants =
                listOf(
                    "finite" to { state: Ball -> state.x.isFinite() && state.velocity.isFinite() },
                    "bounded" to { state: Ball -> kotlin.math.abs(state.x) < 10_000f },
                ),
        )

    @Test
    public fun inputTapeRoundTrips() {
        val tape =
            InputTape.scripted(
                mapOf(
                    0L to mapOf("thrust" to 1f),
                    10L to mapOf("thrust" to 0.5f, "jump" to 1f),
                ),
            )
        val decoded = InputTape.decode(tape.encode())
        assertEquals(2, decoded.frameCount)
        assertEquals(1f, decoded.frameAt(0L).value("thrust"))
        assertTrue(decoded.frameAt(10L).isPressed("jump"))
        assertEquals(0f, decoded.frameAt(5L).value("thrust"))
        assertEquals(10L, decoded.lastTick)
        val truncated = tape.truncatedTo(0L)
        assertEquals(1, truncated.frameCount)
    }

    @Test
    public fun simulationIsDeterministicAndDetectsDivergence() {
        val tape = InputTape.scripted((0L until 60L).associateWith { mapOf("thrust" to 1f) })
        val simulation = ballSimulation()
        val result = simulation.assertDeterministic(tape, ticks = 120L)
        assertTrue(result.passed)
        assertTrue(result.finalState.x > 0f)
        assertEquals(120, result.stateHashes.size)

        val altered =
            tape.withFrame(InputFrame(30L, mapOf("thrust" to -1f)))
        val alteredResult = simulation.run(altered, ticks = 120L)
        assertEquals(30L, result.firstDivergenceFrom(alteredResult))
        assertNull(result.firstDivergenceFrom(simulation.run(tape, 120L)))
    }

    @Test
    public fun invariantViolationsAreCollectedWithTicks() {
        val simulation =
            HeadlessSimulation(
                initialState = 0,
                step = { state, _, _ -> state + 1 },
                hashState = { it.toLong() },
                invariants = listOf("small" to { state: Int -> state < 5 }),
            )
        val result = simulation.run(InputTape(), ticks = 10L)
        assertFalse(result.passed)
        assertTrue(result.invariantViolations.first().contains("tick 4"))
        assertFailsWith<IllegalStateException> {
            simulation.assertDeterministic(InputTape(), ticks = 10L)
        }
    }

    @Test
    public fun recorderProducesSparseTape() {
        val recorder = InputRecorder()
        recorder.record(InputFrame(0L, emptyMap()))
        recorder.record(InputFrame(1L, mapOf("jump" to 1f)))
        recorder.record(InputFrame(1L, mapOf("jump" to 0f, "run" to 1f)))
        val tape = recorder.tape()
        assertEquals(1, tape.frameCount)
        assertEquals(1f, tape.frameAt(1L).value("run"))
    }

    @Test
    public fun faultInjectorIsSeedDeterministic() {
        fun runOnce(): Triple<Int, Int, Int> {
            val injector =
                FaultInjector(
                    seed = 42L,
                    dropRate = 0.1,
                    duplicateRate = 0.1,
                    corruptRate = 0.1,
                    maxDelayTicks = 3,
                )
            var delivered = 0
            for (tick in 0L until 200L) {
                delivered += injector.offer(byteArrayOf(1, 2, 3), tick).size
            }
            delivered += injector.drain().size
            return Triple(delivered, injector.droppedCount, injector.duplicatedCount)
        }
        val first = runOnce()
        val second = runOnce()
        assertEquals(first, second)
        assertTrue(first.second > 0, "some messages dropped")
        assertTrue(first.first > 150, "most messages delivered: $first")
    }

    @Test
    public fun simulatedLinkDeliversWithLatencyAndLoss() {
        val link = SimulatedLink<String>(NetworkProfile.BROADBAND, seed = 7L)
        var sent = 0
        for (i in 0 until 100) {
            if (link.send("msg-$i", nowMillis = 0L)) sent++
        }
        assertTrue(link.poll(nowMillis = 0L).isEmpty(), "nothing arrives instantly")
        val delivered = link.poll(nowMillis = 1_000L)
        assertEquals(sent, delivered.size)
        assertEquals(100, link.sentCount)
        assertTrue(link.estimatedRttMillis() in 60.0..80.0)
        assertTrue(NetworkProfile.all().size >= 5)
        assertTrue(NetworkProfile.SATELLITE.baseLatencyMillis > NetworkProfile.LAN.baseLatencyMillis)
    }

    @Test
    public fun goldenImageDiffToleratesSmallChanges() {
        val expected = IntArray(100) { 0xFF102030.toInt() }
        val identical = GoldenImage.compare(expected, expected.copyOf(), 10, 10)
        assertEquals(0, identical.differingPixels)
        assertTrue(identical.passes())

        val slightlyOff = expected.copyOf()
        slightlyOff[0] = 0xFF142434.toInt()
        val smallDiff = GoldenImage.compare(expected, slightlyOff, 10, 10, channelTolerance = 8)
        assertEquals(0, smallDiff.differingPixels, "within channel tolerance")
        assertTrue(smallDiff.maxChannelDelta <= 8)

        val broken = IntArray(100) { 0xFFFFFFFF.toInt() }
        val bigDiff = GoldenImage.compare(expected, broken, 10, 10)
        assertEquals(100, bigDiff.differingPixels)
        assertFalse(bigDiff.passes())
        assertFailsWith<IllegalStateException> {
            GoldenImage.assertMatches(expected, broken, 10, 10)
        }
        GoldenImage.assertMatches(expected, slightlyOff, 10, 10)
    }

    @Test
    public fun snapshotDiffDescribesChanges() {
        val before = mapOf("hp" to "100", "name" to "hero", "old" to "x")
        val after = mapOf("hp" to "80", "name" to "hero", "new" to "y")
        val changes = SnapshotDiff.diff(before, after)
        assertEquals(3, changes.size)
        val text = SnapshotDiff.describe(before, after)
        assertTrue(text.contains("~ hp: 100 -> 80"), text)
        assertTrue(text.contains("+ new = y"), text)
        assertTrue(text.contains("- old"), text)
        assertTrue(SnapshotDiff.describe(before, before).contains("identical"))
        SnapshotDiff.assertEqual(before, before)
        assertFailsWith<IllegalStateException> {
            SnapshotDiff.assertEqual(before, after)
        }
    }

    @Test
    public fun chaosMonkeyAppliesSeededDisruptions() {
        fun runOnce(): Pair<Int, Int> {
            val monkey =
                ChaosMonkey<Int>(
                    seed = 3L,
                    chaosRatePerTick = 0.5,
                    actions =
                        listOf(
                            "reset" to { _: Int -> 0 },
                            "double" to { state: Int -> state * 2 },
                        ),
                )
            var state = 1
            for (tick in 0L until 100L) {
                state++
                state = monkey.maybeChaos(state, tick)
            }
            return state to monkey.chaosAppliedCount
        }
        assertEquals(runOnce(), runOnce())
        assertTrue(runOnce().second > 10)
    }
}

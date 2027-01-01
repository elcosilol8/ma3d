package dev.ma3d.testkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class TapeAndGoldenDeepTest {
    private fun tapeOf(vararg frames: Pair<Long, Map<String, Float>>): InputTape =
        InputTape(frames.map { (tick, values) -> InputFrame(tick, values) })

    @Test
    public fun tapeSurgeryTransforms() {
        val tape =
            tapeOf(
                0L to mapOf("key.w" to 1f, "pad.left_stick_x" to 0.5f),
                5L to mapOf("key.space" to 1f),
                9L to mapOf("key.w" to 0f),
            )
        assertEquals(3, TapeSurgery.frames(tape).size)
        assertEquals(14L, TapeSurgery.shifted(tape, 5L).lastTick)
        assertEquals(2, TapeSurgery.withoutRange(tape, 5L, 5L).frameCount)
        val onlyJump = TapeSurgery.onlyControls(tape, setOf("key.space"))
        assertEquals(1, onlyJump.frameCount)
        assertEquals(5L, onlyJump.lastTick)
        val scaled = TapeSurgery.scaled(tape, "pad.left_stick_x", 3f)
        assertEquals(1f, scaled.frameAt(0L).value("pad.left_stick_x"))
        val flipped = TapeSurgery.flipped(tape, tick = 5L, controlId = "key.space")
        assertEquals(0f, flipped.frameAt(5L).value("key.space"))
        assertEquals(1f, tape.frameAt(5L).value("key.space"))
    }

    @Test
    public fun tapeMergeReportsClashesAndDiffWorks() {
        val first = tapeOf(0L to mapOf("key.w" to 1f), 2L to mapOf("key.a" to 1f))
        val second = tapeOf(0L to mapOf("key.w" to 0f, "pad.a" to 1f))
        val (merged, clashes) = TapeSurgery.merge(first, second)
        assertEquals(1, clashes.size)
        assertEquals(0f, merged.frameAt(0L).value("key.w"))
        assertEquals(1f, merged.frameAt(0L).value("pad.a"))
        val differences = TapeSurgery.diff(first, merged)
        assertTrue(differences.any { it.contains("key.w") }, differences.toString())
        assertTrue(TapeSurgery.diff(first, first).isEmpty())
    }

    @Test
    public fun minimizerFindsEssentialFrames() {
        val frames =
            (0L until 40L).map { tick ->
                val values =
                    when (tick) {
                        7L -> mapOf("key.space" to 1f)
                        23L -> mapOf("key.shift" to 1f)
                        else -> mapOf("pad.left_stick_x" to 0.1f)
                    }
                InputFrame(tick, values)
            }
        val tape = InputTape(frames)

        fun stillFails(candidate: InputTape): Boolean =
            candidate.frameAt(7L).isPressed("key.space") &&
                candidate.frameAt(23L).isPressed("key.shift")
        val result = TapeMinimizer.minimize(tape, ::stillFails)
        assertEquals(40, result.originalFrames)
        assertEquals(2, result.minimizedFrames)
        assertTrue(result.reductionRatio < 0.1)
        assertTrue(result.predicateEvaluations > 0)
        assertTrue(stillFails(result.tape))
        assertFailsWith<IllegalArgumentException> {
            TapeMinimizer.minimize(tape) { false }
        }
    }

    @Test
    public fun minimizeControlsStripsIrrelevantValues() {
        val tape =
            tapeOf(
                3L to mapOf("key.space" to 1f, "pad.left_stick_x" to 0.9f, "mouse.axis_x" to 0.4f),
            )
        val minimized =
            TapeMinimizer.minimizeControls(tape) { candidate ->
                candidate.frameAt(3L).isPressed("key.space")
            }
        assertEquals(setOf("key.space"), minimized.frameAt(3L).values.keys)
    }

    @Test
    public fun goldenDiffWithNumericTolerance() {
        val expected = "position 1.0000 2.0000\nhealth 100\nname hero"
        val wobbled = "position 1.0001 1.9999\nhealth 100\nname hero"
        assertTrue(GoldenText.matches(expected, wobbled, numericTolerance = 0.001))
        assertFalse(GoldenText.matches(expected, wobbled))
        val changed = "position 1.0000 2.0000\nhealth 55\nname hero\nextra line"
        val diff = GoldenText.diff(expected, changed)
        assertTrue(diff.any { it is DiffLine.Removed && it.text.contains("health 100") })
        assertTrue(diff.any { it is DiffLine.Added && it.text.contains("health 55") })
        assertTrue(diff.any { it is DiffLine.Added && it.text == "extra line" })
        val rendered = GoldenText.render(diff)
        assertTrue(rendered.contains("- health 100"))
        assertTrue(rendered.contains("+ health 55"))
        GoldenText.assertMatches(expected, wobbled, numericTolerance = 0.001)
        assertFailsWith<IllegalStateException> {
            GoldenText.assertMatches(expected, changed)
        }
    }

    @Test
    public fun checkpointBranchingDivergesWhereInputDiffers() {
        val simulation =
            CheckpointedSimulation(
                initialState = 0,
                step = { state: Int, input: InputFrame, _: Long ->
                    state + if (input.isPressed("key.w")) 1 else 0
                },
                hashState = { state: Int -> state.toLong() },
            )
        val prefix = tapeOf(0L to mapOf("key.w" to 1f), 1L to mapOf("key.w" to 1f))
        assertEquals(2, simulation.checkpointAt(prefix, checkpointTick = 2L))
        assertEquals(listOf(2L), simulation.checkpointTicks())
        val branchA = tapeOf(2L to mapOf("key.w" to 1f))
        val branchB = InputTape()
        assertEquals(3, simulation.branch(fromTick = 2L, tape = branchA, ticks = 3L).first)
        assertEquals(2, simulation.branch(fromTick = 2L, tape = branchB, ticks = 3L).first)
        assertEquals(
            2L,
            simulation.firstBranchDivergence(fromTick = 2L, first = branchA, second = branchB, ticks = 3L),
        )
        assertEquals(
            null,
            simulation.firstBranchDivergence(fromTick = 2L, first = branchA, second = branchA, ticks = 3L),
        )
        assertFailsWith<IllegalArgumentException> {
            simulation.branch(fromTick = 99L, tape = branchA, ticks = 1L)
        }
    }

    @Test
    public fun fuzzCorpusKeepsNovelCoverageAndPrunes() {
        val corpus = FuzzCorpus()
        assertTrue(corpus.offer(CorpusEntry(byteArrayOf(1, 2), setOf(1, 2, 3), foundAtSeed = 1L)))
        assertFalse(corpus.offer(CorpusEntry(byteArrayOf(1, 2), setOf(1, 2, 3), foundAtSeed = 2L)))
        assertFalse(corpus.offer(CorpusEntry(byteArrayOf(9), setOf(1, 2), foundAtSeed = 3L)))
        assertTrue(corpus.offer(CorpusEntry(byteArrayOf(3), setOf(3, 4), foundAtSeed = 4L)))
        assertEquals(2, corpus.size)
        assertEquals(setOf(1, 2, 3, 4), corpus.coveredPoints)
        // First entry covers 1,2,3; second covers 3,4: neither is redundant.
        assertEquals(0, corpus.prune())
        assertTrue(corpus.offer(CorpusEntry(byteArrayOf(4, 5, 6, 7), setOf(5), foundAtSeed = 5L)))
        val picked = corpus.pickForMutation(seed = 42L, round = 0)
        assertEquals(picked, corpus.pickForMutation(seed = 42L, round = 0))
    }

    @Test
    public fun byteFuzzMutateDeterministicAndMinimizeCrash() {
        val input = "hello world".encodeToByteArray()
        val first = ByteFuzz.mutate(input, seed = 7L)
        val second = ByteFuzz.mutate(input, seed = 7L)
        assertTrue(first.contentEquals(second))
        assertTrue(ByteFuzz.mutate(ByteArray(0), seed = 1L).isNotEmpty())

        val crashing = byteArrayOf(1, 2, 3, 0x7F, 4, 5, 6, 7, 8)
        val minimized =
            ByteFuzz.minimizeCrash(crashing) { candidate -> candidate.any { it == 0x7F.toByte() } }
        assertEquals(1, minimized.size)
        assertEquals(0x7F.toByte(), minimized[0])
        assertFailsWith<IllegalArgumentException> {
            ByteFuzz.minimizeCrash(crashing) { false }
        }
    }
}

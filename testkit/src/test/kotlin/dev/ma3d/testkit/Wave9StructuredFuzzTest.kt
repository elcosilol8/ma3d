package dev.ma3d.testkit

import dev.ma3d.math.DetRng
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Wave-9 testkit: structure-aware deterministic fuzzing — byte
 * mutators with named strategies, ddmin minimization, the
 * checksummed seed corpus, differential testing, replay-divergence
 * localization, the flakiness probe and the coverage-guided
 * budgeted fuzzer. Every run is seed-reproducible.
 */
public class Wave9StructuredFuzzTest {
    @Test
    public fun mutatorIsDeterministicPerSeed() {
        val mutator = ByteMutator(ByteMutator.rotlangDictionary())
        val input = "scene game { tick { } }".encodeToByteArray()

        fun sequence(seed: Long): List<String> {
            val rng = DetRng.named(seed, "test")
            return List(50) {
                val mutation = mutator.mutate(input, rng)
                mutation.strategy.name + ":" + mutation.bytes.contentHashCode()
            }
        }
        assertEquals(sequence(42L), sequence(42L))
        assertTrue(sequence(42L) != sequence(43L))
    }

    @Test
    public fun everyStrategyProducesBoundedOutput() {
        val mutator = ByteMutator(ByteMutator.rotlangDictionary(), maxLength = 64)
        val input = ByteArray(32) { it.toByte() }
        for (strategy in MutationStrategy.entries) {
            val rng = DetRng.named(7L, strategy.name)
            repeat(100) {
                val mutation = mutator.mutateWith(input, rng, strategy)
                assertEquals(strategy, mutation.strategy)
                assertTrue(mutation.bytes.size <= 64, "$strategy overflowed: ${mutation.bytes.size}")
            }
        }
        // Empty input never crashes the mutator.
        val rng = DetRng.named(1L, "empty")
        repeat(50) { mutator.mutate(ByteArray(0), rng) }
    }

    @Test
    public fun dictionarySplicesTokens() {
        val mutator = ByteMutator(listOf("scene game {".encodeToByteArray()))
        val rng = DetRng.named(3L, "dict")
        var sawToken = false
        repeat(50) {
            val mutation =
                mutator.mutateWith("xx".encodeToByteArray(), rng, MutationStrategy.DICTIONARY)
            if (mutation.bytes.decodeToString().contains("scene game {")) sawToken = true
        }
        assertTrue(sawToken, "dictionary token should splice in")
    }

    @Test
    public fun ddminShrinksToTheEssentialCore() {
        val input = (1..40).toList()
        val minimized =
            CorpusMinimizer.minimize(input) { candidate ->
                7 in candidate && 23 in candidate
            }
        assertEquals(listOf(7, 23), minimized.value)
        assertEquals(40, minimized.originalSize)
        assertTrue(minimized.reductionPercent >= 90)
        assertTrue(minimized.evaluations > 0)
        // Deterministic: same predicate, same repro.
        val again = CorpusMinimizer.minimize(input) { candidate -> 7 in candidate && 23 in candidate }
        assertEquals(minimized.value, again.value)
        assertFailsWith<IllegalArgumentException> {
            CorpusMinimizer.minimize(listOf(1, 2)) { false }
        }
    }

    @Test
    public fun ddminBytesFindsTheCrashingSubstring() {
        val input = "prefix-padding-CRASH-suffix-padding".encodeToByteArray()
        val minimized =
            CorpusMinimizer.minimizeBytes(input) { candidate ->
                candidate.decodeToString().contains("CRASH")
            }
        assertEquals("CRASH", minimized.value.toByteArray().decodeToString())
    }

    @Test
    public fun seedCorpusRoundTripsAndDetectsCorruption() {
        val entries =
            listOf(
                "scene game { }".encodeToByteArray(),
                ByteArray(0),
                byteArrayOf(0, 1, 2, -1, 127),
            )
        val text = SeedCorpus.serialize(entries)
        assertTrue(text.startsWith(SeedCorpus.HEADER))
        val parsed = SeedCorpus.parse(text)
        assertEquals(entries.size, parsed.size)
        for ((expected, actual) in entries.zip(parsed)) {
            assertTrue(expected.contentEquals(actual))
        }
        val corrupted = text.replaceFirst("scene", "scenf").replace(Regex("[0-9a-f]{4}:"), "0000:")
        assertFailsWith<IllegalArgumentException> { SeedCorpus.parse(corrupted) }
        assertFailsWith<IllegalArgumentException> { SeedCorpus.parse("not a corpus") }
    }

    @Test
    public fun differentialTesterFindsFirstDivergence() {
        val tester = DifferentialTester<Int, Int>(seed = 99L)
        val agree =
            tester.run(
                cases = 200,
                generate = { rng -> rng.nextIntIn(-1000, 1000) },
                left = { it * 2 },
                right = { it + it },
            )
        assertNull(agree)
        val divergence =
            tester.run(
                cases = 500,
                generate = { rng -> rng.nextIntIn(0, 100) },
                left = { it },
                right = { if (it == 42) 43 else it },
            )
        assertTrue(divergence != null, "the planted divergence should be found")
        assertEquals(42, divergence!!.input)
        assertEquals(99L, divergence.seed)
        assertFailsWith<AssertionError> {
            tester.assertAgree(
                cases = 500,
                generate = { rng -> rng.nextIntIn(0, 100) },
                left = { it },
                right = { if (it == 42) 43 else it },
            )
        }
    }

    @Test
    public fun replayDivergenceLocalizesTheTick() {
        val expected = listOf(10L, 11L, 12L, 13L, 14L, 15L)
        assertNull(ReplayDivergenceFinder.firstDivergence(expected, expected))
        val actual = listOf(10L, 11L, 12L, 99L, 14L, 15L)
        val divergence = ReplayDivergenceFinder.firstDivergence(expected, actual)
        assertEquals(3L, divergence!!.tick)
        assertEquals(13L, divergence.expectedHash)
        assertEquals(99L, divergence.actualHash)
        assertEquals(listOf(10L, 11L, 12L), divergence.windowBefore)
        val truncated = ReplayDivergenceFinder.firstDivergence(expected, expected.dropLast(2))
        assertEquals(4L, truncated!!.tick)
        assertFailsWith<AssertionError> {
            ReplayDivergenceFinder.assertSameReplay(expected, actual)
        }
    }

    @Test
    public fun flakinessProbeCountsDistinctHashes() {
        val steady = FlakinessProbe.probe(20) { 1234L }
        assertTrue(steady.deterministic)
        assertEquals(1, steady.distinctHashes)
        var counter = 0L
        val flaky = FlakinessProbe.probe(5) { counter++ }
        assertTrue(!flaky.deterministic)
        assertEquals(5, flaky.distinctHashes)
        assertTrue(flaky.summary().contains("FLAKY"))
        assertFailsWith<AssertionError> {
            var tick = 0L
            FlakinessProbe.assertDeterministic(3) { tick++ }
        }
    }

    @Test
    public fun budgetedFuzzerGrowsCorpusByCoverage() {
        val fuzzer = BudgetedFuzzer(seed = 2027L)
        val report =
            fuzzer.run(
                seeds = listOf("scene game { }".encodeToByteArray()),
                iterations = 400,
                coverageOf = { bytes ->
                    // Toy coverage: distinct byte values present.
                    bytes.map { it.toInt() and 0xFF }.toSet()
                },
                target = { bytes ->
                    // Toy parser: rejects cleanly, never crashes.
                    require(bytes.size < 100_000) { "too large" }
                },
            )
        assertTrue(report.clean, report.summary())
        assertEquals(400, report.iterations)
        assertTrue(report.corpusSize > 1, "coverage should grow the corpus: ${report.summary()}")
        assertTrue(report.coverage > 10)
        assertTrue(report.strategiesUsed.isNotEmpty())
        // Same seed, same run.
        val again =
            BudgetedFuzzer(seed = 2027L).run(
                seeds = listOf("scene game { }".encodeToByteArray()),
                iterations = 400,
                coverageOf = { bytes -> bytes.map { it.toInt() and 0xFF }.toSet() },
                target = { },
            )
        assertEquals(report.corpusSize, again.corpusSize)
        assertEquals(report.coverage, again.coverage)
    }

    @Test
    public fun budgetedFuzzerRecordsCrashesWithInputs() {
        val report =
            BudgetedFuzzer(seed = 5L).run(
                seeds = listOf(byteArrayOf(1, 2, 3)),
                iterations = 200,
                coverageOf = { setOf(it.size) },
                target = { bytes ->
                    if (bytes.any { it.toInt() == 0x7F }) {
                        throw IllegalStateException("planted crash")
                    }
                },
            )
        // Crashes may or may not trigger by seed; when they do, the
        // exact input is recorded and really contains the trigger.
        for (crash in report.crashes) {
            assertTrue(crash.any { it.toInt() == 0x7F })
        }
        assertTrue(report.summary().contains("crashes="))
    }

    @Test
    public fun seedSweepCollectsEveryFailingSeed() {
        val report =
            SeedSweep.run(1L..50L) { seed, rng ->
                rng.nextInt(1000)
                seed % 17L != 0L
            }
        assertEquals(50, report.seedsRun)
        assertEquals(listOf(17L, 34L), report.failingSeeds)
        assertTrue(!report.clean)
        assertTrue(report.summary().contains("first=17"))
        val clean = SeedSweep.assertClean(1L..20L) { _, rng -> rng.nextInt(10) in 0..9 }
        assertTrue(clean.clean)
        assertFailsWith<AssertionError> {
            SeedSweep.assertClean(1L..5L) { seed, _ -> seed != 3L }
        }
    }

    @Test
    public fun propertyShrinkerWalksDownhill() {
        val shrunk =
            PropertyShrinker.shrink(
                failing = 1000,
                candidates = { value -> DetShrinkers.intTowardZero(value) },
                stillFails = { value -> value >= 10 },
            )
        assertEquals(10, shrunk)
    }
}

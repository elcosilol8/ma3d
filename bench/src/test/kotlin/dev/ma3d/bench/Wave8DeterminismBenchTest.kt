package dev.ma3d.bench

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Wave8DeterminismBenchTest {
    @Test fun `bench verifies determinism and golden hash`() {
        val bench = DeterminismBench(warmupIterations = 2, measureIterations = 3)
        val sample = bench.run("bodies") { ReferenceWorkloads.fixedPointBodies(64, 30) }
        assertEquals(3, sample.iterations)
        assertTrue(sample.nanosPerIteration > 0.0)
        assertTrue(bench.verifyGolden(sample, sample.stateHash))
        var counter = 0L
        assertFailsWith<IllegalArgumentException> {
            bench.run("nondeterministic") { counter++ }
        }
    }

    @Test fun `reference workloads are reproducible`() {
        assertEquals(
            ReferenceWorkloads.fixedPointBodies(128, 60),
            ReferenceWorkloads.fixedPointBodies(128, 60),
        )
        assertEquals(ReferenceWorkloads.spatialHashPairs(256), ReferenceWorkloads.spatialHashPairs(256))
        assertEquals(ReferenceWorkloads.rngStreams(1000), ReferenceWorkloads.rngStreams(1000))
        assertEquals(ReferenceWorkloads.stateHashing(512), ReferenceWorkloads.stateHashing(512))
    }

    @Test fun `statistics percentiles and noise detection`() {
        val samples = (1..10).map { BenchSample("s", 1, it * 100L, 7L) }
        val stats = DetBenchStatistics(samples)
        assertEquals(100.0, stats.min)
        assertEquals(1000.0, stats.max)
        assertTrue(stats.median in 500.0..600.0)
        assertTrue(stats.percentile(95.0) > stats.median)
        assertTrue(stats.coefficientOfVariation > 0.0)
    }

    @Test fun `regression gate catches slowdowns and hash changes`() {
        val gate = DetRegressionGate(tolerance = 0.10)
        val baseline = BenchSample("b", 10, 1000L, 42L)
        val same = BenchSample("b", 10, 1050L, 42L)
        assertTrue(gate.evaluate(baseline, same).passed)
        val slower = BenchSample("b", 10, 2000L, 42L)
        assertTrue(!gate.evaluate(baseline, slower).passed)
        val changed = BenchSample("b", 10, 900L, 43L)
        val verdict = gate.evaluate(baseline, changed)
        assertTrue(!verdict.passed && !verdict.hashMatches)
    }

    @Test fun `frame budget tracker reports hot systems`() {
        val tracker = DetFrameBudgetTracker(budgetNanos = 1000L)
        tracker.record("physics", 500L)
        tracker.record("physics", 700L)
        tracker.record("ai", 100L)
        assertEquals(600.0, tracker.averageNanos("physics"))
        assertEquals("physics", tracker.hotSystems().first().first)
        tracker.endFrame(2000L)
        tracker.endFrame(500L)
        assertEquals(0.5, tracker.overBudgetFraction)
        val result = tracker.measure("ai") { 41 + 1 }
        assertEquals(42, result)
    }
}

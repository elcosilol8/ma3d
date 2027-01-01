package dev.ma3d.bench

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RegressionBudgetsTest {
    private fun samples(
        centre: Double,
        spread: Double,
        count: Int = 40,
        seed: Long = 7L,
    ): DoubleArray {
        var state = seed

        fun next(): Double {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 33) % 1000L).toDouble() / 1000.0
        }
        return DoubleArray(count) { centre + (next() - 0.5) * 2.0 * spread }
    }

    @Test fun `statistics basics`() {
        val data = doubleArrayOf(1.0, 2.0, 3.0, 4.0, 100.0)
        assertEquals(3.0, BenchStatistics.median(data))
        assertEquals(1.0, BenchStatistics.percentile(data, 0.0))
        assertEquals(100.0, BenchStatistics.percentile(data, 100.0))
        assertTrue(BenchStatistics.coefficientOfVariation(data) > 0.5)
        val trimmed = BenchStatistics.trimOutliers(DoubleArray(41) { if (it == 40) 10000.0 else 10.0 + it % 3 })
        assertTrue(trimmed.max() < 100.0)
        assertTrue(abs(BenchStatistics.normalCdf(0.0) - 0.5) < 1e-6)
        assertTrue(BenchStatistics.normalCdf(1.96) > 0.97)
    }

    @Test fun `mann whitney detects shift and ignores identical`() {
        val baseline = samples(100.0, 5.0)
        val slower = samples(130.0, 5.0, seed = 11L)
        val result = BenchStatistics.mannWhitneyU(baseline, slower)
        assertTrue(result.significant)
        assertTrue(result.pValue < 0.01)
        assertTrue(result.zScore > 0.0)
        val identical = BenchStatistics.mannWhitneyU(baseline, baseline.copyOf())
        assertFalse(identical.significant)
    }

    @Test fun `bootstrap interval is deterministic and brackets ratio`() {
        val baseline = samples(100.0, 4.0)
        val candidate = samples(110.0, 4.0, seed = 13L)
        val first = BenchStatistics.bootstrapMedianRatio(baseline, candidate, resamples = 500)
        val second = BenchStatistics.bootstrapMedianRatio(baseline, candidate, resamples = 500)
        assertEquals(first, second)
        assertTrue(first.lower > 1.0)
        assertTrue(first.contains(first.pointEstimate))
        assertTrue(abs(first.pointEstimate - 1.1) < 0.05)
    }

    @Test fun `baseline store round trips`() {
        val store = BaselineStore()
        store.put(
            BenchBaseline(
                name = "ecs.query",
                medianNanos = 12345.0,
                p95Nanos = 15000.0,
                sampleCount = 100,
                recordedAtEpochMs = 123L,
                machine = "ci linux",
                allocatedBytesPerOp = 0.0,
            ),
        )
        store.put(BenchBaseline("net.delta", 500.0, 700.0, 50))
        val text = store.serialize()
        val parsed = BaselineStore.parse(text)
        assertEquals(listOf("ecs.query", "net.delta"), parsed.names())
        assertEquals(12345.0, parsed.get("ecs.query")?.medianNanos)
        assertEquals("ci_linux", parsed.get("ecs.query")?.machine)
        assertEquals(text, parsed.serialize())
    }

    @Test fun `regression gate verdicts`() {
        val gate = RegressionGate()
        val baseline = samples(100.0, 3.0)
        val same = gate.evaluate("same", baseline, samples(101.0, 3.0, seed = 17L))
        assertEquals(RegressionVerdict.PASS, same.verdict)
        val slower = gate.evaluate("slower", baseline, samples(125.0, 3.0, seed = 19L))
        assertEquals(RegressionVerdict.REGRESSION, slower.verdict)
        val faster = gate.evaluate("faster", baseline, samples(75.0, 3.0, seed = 23L))
        assertEquals(RegressionVerdict.IMPROVEMENT, faster.verdict)
        val missing = gate.evaluate("new", null, baseline)
        assertEquals(RegressionVerdict.MISSING_BASELINE, missing.verdict)
        assertFalse(gate.gatePasses(listOf(same, slower)))
        assertTrue(gate.gatePasses(listOf(same, faster)))
        assertTrue(gate.report(listOf(slower)).contains("FAIL"))
    }

    @Test fun `frame budget plan validation and violations`() {
        val plan = FrameBudgetPlan.engineDefault(DeviceTier.DESKTOP)
        assertTrue(plan.isValid())
        assertTrue(plan.headroomMillis() > 0.0)
        assertTrue(plan.validate().contains("ok"))
        val over =
            FrameBudgetPlan(
                DeviceTier.LOW_END_ANDROID,
                mapOf("simulation" to 40.0, "render" to 40.0),
            )
        assertFalse(over.isValid())
        assertTrue(over.validate().contains("OVER"))
        val violations =
            plan.violations(
                mapOf(
                    "simulation" to plan.allocation("simulation") * 2.0,
                    "audio" to plan.allocation("audio") * 0.5,
                ),
            )
        assertEquals(1, violations.size)
        assertEquals("simulation", violations[0].first)
        assertTrue(DeviceTier.HIGH_REFRESH.frameMillis < DeviceTier.DESKTOP.frameMillis)
    }

    @Test fun `allocation budget history creep and flakiness`() {
        val budget = AllocationBudget(mapOf("ecs.query" to 0.0, "net.encode" to 128.0))
        budget.record("ecs.query", allocatedBytes = 0L, operations = 1000L)
        budget.record("net.encode", allocatedBytes = 256_000L, operations = 1000L)
        assertFalse(budget.withinBudget())
        assertTrue(budget.violations().single().contains("net.encode"))

        val history = BenchHistory("ecs.query")
        for (run in 0 until 10) history.record(1000.0 + run * 30.0)
        assertTrue(history.slopePerRun() > 25.0)
        assertTrue(history.driftRatio() > 1.2)
        assertTrue(history.isCreeping())
        assertTrue(history.describe().contains("CREEPING"))

        val stable = FlakinessCheck.assess(samples(100.0, 2.0))
        assertFalse(stable.flaky)
        val noisy = FlakinessCheck.assess(samples(100.0, 60.0))
        assertTrue(noisy.flaky)
    }
}

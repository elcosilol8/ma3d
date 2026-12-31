package dev.ma3d.bench

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class StatsTest {
    @Test
    public fun sampleStats() {
        val stats = SampleStats.of(doubleArrayOf(1.0, 2.0, 3.0, 4.0, 100.0))
        assertEquals(5, stats.count)
        assertEquals(22.0, stats.mean, 1e-9)
        assertEquals(3.0, stats.median, 1e-9)
        assertEquals(1.0, stats.min, 1e-9)
        assertEquals(100.0, stats.max, 1e-9)
        assertTrue(stats.p95 >= 4.0)
    }

    @Test
    public fun regressionDetection() {
        val baseline = SampleStats.of(DoubleArray(100) { 100.0 + (it % 5) })
        val slower = SampleStats.of(DoubleArray(100) { 130.0 + (it % 5) })
        val verdict = RegressionCheck.compare(baseline, slower, thresholdPercent = 5.0)
        assertTrue(verdict.regressed)
        assertTrue(verdict.changePercent > 20.0)
        val same = RegressionCheck.compare(baseline, baseline)
        assertTrue(!same.regressed)
    }

    @Test
    public fun adaptiveBenchRuns() {
        var counter = 0L
        val result =
            AdaptiveBench(minIterations = 20, maxIterations = 500).measure("counter") {
                counter++
                counter
            }
        assertTrue(result.stats.count >= 20)
        assertTrue(result.stats.mean > 0)
    }

    @Test
    public fun frameBudgetTracker() {
        val tracker = FrameBudgetTracker(targetFps = 60.0)
        repeat(95) { tracker.recordFrame(10.0) }
        repeat(5) { tracker.recordFrame(50.0) }
        assertEquals(100L, tracker.totalFrames)
        assertEquals(5, tracker.hitchCount)
        assertEquals(0.95, tracker.withinBudgetFraction(), 1e-9)
        assertTrue(tracker.onePercentLowFps() < 30.0)
        assertTrue(tracker.report().contains("hitches=5"))
    }

    @Test
    public fun exportRoundtrip() {
        val results =
            listOf(
                BenchResult("alpha", 100, 1000, 2000, 1200),
                BenchResult("beta", 50, 500, 900, 600),
            )
        val csv = BenchExport.toCsv(results)
        assertEquals(results, BenchExport.fromCsv(csv))
        val json = BenchExport.toJson(results)
        assertTrue(json.contains("\"alpha\""))
        assertEquals("1.50 Mops/s", Throughput.formatRate(1_500_000.0))
    }
}

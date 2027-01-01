package dev.ma3d.bench

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class BenchHarnessDeepTest {
    @Test
    public fun medianAndMadAreRobust() {
        assertEquals(3.0, RobustStats.median(doubleArrayOf(1.0, 3.0, 5.0)))
        assertEquals(4.0, RobustStats.median(doubleArrayOf(1.0, 3.0, 5.0, 9.0)))
        assertEquals(1.0, RobustStats.mad(doubleArrayOf(1.0, 2.0, 3.0, 4.0, 100.0)))
        val cleaned =
            RobustStats.rejectOutliers(
                doubleArrayOf(10.0, 11.0, 9.0, 10.5, 10.2, 9.8, 500.0, 10.1),
            )
        assertFalse(cleaned.any { it == 500.0 })
        assertEquals(7, cleaned.size)
        val identical = RobustStats.rejectOutliers(doubleArrayOf(5.0, 5.0, 5.0, 5.0, 9.0))
        assertTrue(identical.all { it == 5.0 })
    }

    @Test
    public fun bootstrapCiIsDeterministicAndBracketsMedian() {
        val samples = DoubleArray(50) { 100.0 + (it % 7) }
        val first = RobustStats.bootstrapMedianCi(samples, seed = 9L)
        val second = RobustStats.bootstrapMedianCi(samples, seed = 9L)
        assertEquals(first, second)
        val median = RobustStats.median(samples)
        assertTrue(first.first <= median && median <= first.second, "$first vs $median")
        assertEquals(7.0 to 7.0, RobustStats.bootstrapMedianCi(doubleArrayOf(7.0)))
    }

    @Test
    public fun signTestDetectsConsistentDifference() {
        val allPositive = DoubleArray(20) { 1.0 }
        assertTrue(RobustStats.signTestPValue(allPositive) < 0.001)
        val balanced = DoubleArray(20) { if (it % 2 == 0) 1.0 else -1.0 }
        assertTrue(RobustStats.signTestPValue(balanced) > 0.5)
        assertEquals(1.0, RobustStats.signTestPValue(DoubleArray(5) { 0.0 }))
    }

    @Test
    public fun pairedComparisonVerdicts() {
        val faster =
            PairedSamples(
                first = DoubleArray(30) { 100.0 + (it % 3) },
                second = DoubleArray(30) { 80.0 + (it % 3) },
            )
        val comparison = RobustStats.comparePaired(faster)
        assertEquals(PairedVerdict.SECOND_FASTER, comparison.verdict)
        assertTrue(comparison.medianRatio < 0.85)
        assertTrue(comparison.describe().contains("second faster"))

        val slower =
            PairedSamples(
                first = DoubleArray(30) { 80.0 + (it % 3) },
                second = DoubleArray(30) { 100.0 + (it % 3) },
            )
        assertEquals(PairedVerdict.SECOND_SLOWER, RobustStats.comparePaired(slower).verdict)

        val noisy =
            PairedSamples(
                first = DoubleArray(30) { 100.0 + if (it % 2 == 0) 20.0 else -20.0 },
                second = DoubleArray(30) { 100.0 + if (it % 2 == 0) -20.0 else 20.0 },
            )
        assertEquals(PairedVerdict.INCONCLUSIVE, RobustStats.comparePaired(noisy).verdict)
    }

    @Test
    public fun interleavedBenchWithManualClock() {
        val clock = ManualClock()
        val bench = InterleavedBench(clock)
        val result =
            bench.run(
                pairs = 10,
                warmupPairs = 2,
                first = {
                    clock.advance(100L)
                    1L
                },
                second = {
                    clock.advance(50L)
                    2L
                },
            )
        assertEquals(10, result.samples.size)
        assertTrue(result.samples.first.all { it == 100.0 })
        assertTrue(result.samples.second.all { it == 50.0 })
        assertEquals(PairedVerdict.SECOND_FASTER, result.comparison.verdict)
        assertEquals(12L, result.checksumFirst)
        assertEquals(24L, result.checksumSecond)
    }

    @Test
    public fun warmupDetectionTrimsSlowPrefix() {
        val samples =
            doubleArrayOf(
                500.0,
                450.0,
                400.0,
                300.0,
                200.0,
                100.0,
                101.0,
                99.0,
                100.0,
                102.0,
                100.0,
                101.0,
                99.0,
                100.0,
                100.0,
            )
        val stableFrom = WarmupDetection.stableFromIndex(samples)
        assertTrue(stableFrom in 5..8, "stableFrom=$stableFrom")
        val trimmed = WarmupDetection.trimWarmup(samples)
        assertTrue(trimmed.all { it <= 102.0 })
        assertEquals(0, WarmupDetection.stableFromIndex(DoubleArray(20) { 100.0 }))
    }

    @Test
    public fun overheadCalibrationWithManualClock() {
        val clock = ManualClock()
        val calibration = OverheadCalibration(clock).calibrate(rounds = 11)
        assertEquals(0.0, calibration.emptyMedianNanos)
        assertTrue(calibration.isTrustworthy(1_000.0))
        assertEquals(900.0, OverheadCalibration.Calibration(100.0, 10L).corrected(1_000.0))
        assertFalse(OverheadCalibration.Calibration(100.0, 10L).isTrustworthy(500.0))
    }

    @Test
    public fun reportRenderingRoundTrips() {
        val rows =
            listOf(
                BenchReportRow.fromSamples(
                    name = "ecs.iterate",
                    samples = DoubleArray(40) { 2_000_000.0 + (it % 5) * 10_000.0 },
                    baselineMedianNanos = 2_200_000.0,
                ),
                BenchReportRow("render.cull", 500_000.0, 480_000.0, 520_000.0, samples = 30),
            )
        val markdown = BenchReport.markdown(rows)
        assertTrue(markdown.contains("| ecs.iterate |"))
        assertTrue(markdown.contains("ms"))
        assertTrue(rows[0].changePercent!! < 0.0)
        val csv = BenchReport.csv(rows)
        val parsed = BenchReport.parseCsv(csv)
        assertEquals(rows.size, parsed.size)
        assertEquals(rows[0].name, parsed[0].name)
        assertEquals(rows[0].medianNanos, parsed[0].medianNanos)
        assertEquals(rows[1].baselineMedianNanos, parsed[1].baselineMedianNanos)
        val json = BenchReport.json(rows)
        assertTrue(json.startsWith("{\"benchmarks\":["))
        assertTrue(json.contains("\"ecs.iterate\""))
    }
}

package dev.ma3d.bench

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Wave-9 bench depth: scaling fits, percentile tails, frame
 * pacing, the checksummed baseline format, the regression suite
 * and the reference-workload catalog. Pure math over samples
 * wherever possible, so nothing here depends on machine speed.
 */
public class Wave9BenchDepthTest {
    private fun sample(
        name: String,
        nanosPerIteration: Long,
        hash: Long = 42L,
    ): BenchSample = BenchSample(name, iterations = 10, totalNanos = nanosPerIteration * 10, stateHash = hash)

    @Test
    public fun scalingFitClassifiesLinearAndQuadratic() {
        val linear =
            ScalingAnalysis.fit(
                "linear",
                listOf(100, 200, 400, 800).map { size ->
                    ScalingPoint(size, size * 10.0, size.toLong())
                },
            )
        assertTrue(linear.exponent in 0.95..1.05, linear.summary())
        assertEquals(ScalingClass.LINEAR, linear.classification)
        assertTrue(linear.predictNanos(1600) in 15_000.0..17_000.0)

        val quadratic =
            ScalingAnalysis.fit(
                "quadratic",
                listOf(100, 200, 400, 800).map { size ->
                    ScalingPoint(size, size.toDouble() * size / 10.0, size.toLong())
                },
            )
        assertTrue(quadratic.exponent in 1.9..2.1, quadratic.summary())
        assertEquals(ScalingClass.QUADRATIC, quadratic.classification)

        val flat =
            ScalingAnalysis.fit(
                "flat",
                listOf(ScalingPoint(100, 500.0, 1L), ScalingPoint(800, 520.0, 2L)),
            )
        assertEquals(ScalingClass.SUBLINEAR, flat.classification)
        assertFailsWith<IllegalArgumentException> {
            ScalingAnalysis.fit("one", listOf(ScalingPoint(100, 1.0, 1L)))
        }
    }

    @Test
    public fun scalingSweepRunsDeterministicWorkloads() {
        val report =
            ScalingAnalysis.sweep(
                name = "state-hashing",
                sizes = listOf(256, 1024, 4096),
                bench = DeterminismBench(warmupIterations = 1, measureIterations = 3),
            ) { size -> ReferenceWorkloads.stateHashing(size) }
        assertEquals(3, report.points.size)
        assertTrue(report.points.all { it.nanosPerIteration > 0.0 })
        assertTrue(report.summary().contains("state-hashing"))
    }

    @Test
    public fun percentilesReportTheTail() {
        val report = Percentiles.of("workload", (1..100).map { it * 100.0 })
        assertEquals(100, report.count)
        assertEquals(100.0, report.minNanos)
        assertEquals(10_000.0, report.maxNanos)
        assertTrue(report.medianNanos in 4_900.0..5_100.0, report.summary())
        assertTrue(report.p99Nanos >= 9_800.0, report.summary())
        assertTrue(report.jitterFraction > 0.5)
        assertTrue(!report.tailWithin(1.5))
        assertTrue(report.tailWithin(3.0))
        val fromSamples = Percentiles.ofSamples(listOf(sample("w", 1000), sample("w", 1100)))
        assertEquals("w", fromSamples.name)
        assertFailsWith<IllegalArgumentException> { Percentiles.of("x", emptyList()) }
    }

    @Test
    public fun framePacingCountsHitchesAndOnePercentLow() {
        val budget = 16_666_667L
        val smooth = FramePacing.analyze(List(600) { budget }, budget)
        assertEquals(0, smooth.hitches)
        assertEquals(0, smooth.overBudget)
        assertTrue(smooth.meanFps in 59.0..61.0, smooth.summary())
        assertTrue(smooth.pacingScore > 0.99)

        val hitchy = FramePacing.analyze(List(590) { budget } + List(10) { budget * 4 }, budget)
        assertEquals(10, hitchy.hitches)
        assertEquals(10, hitchy.overBudget)
        assertTrue(hitchy.onePercentLowFps < 20.0, hitchy.summary())
        assertTrue(hitchy.pacingScore < smooth.pacingScore)
        assertFailsWith<IllegalArgumentException> { FramePacing.analyze(emptyList()) }
    }

    @Test
    public fun baselineFileRoundTripsAndDetectsEdits() {
        val samples = listOf(sample("b-work", 2000, hash = -7L), sample("a-work", 1000, hash = 9L))
        val text = BaselineFile.serialize(samples)
        assertTrue(text.startsWith(BaselineFile.HEADER))
        val parsed = BaselineFile.parse(text)
        assertEquals(listOf("a-work", "b-work"), parsed.map { it.name })
        assertEquals(1000.0, parsed[0].nanosPerIteration)
        assertEquals(-7L, parsed[1].stateHash)
        val edited = text.replace("20000", "10000")
        assertFailsWith<IllegalArgumentException> { BaselineFile.parse(edited) }
        assertFailsWith<IllegalArgumentException> { BaselineFile.parse("nope") }
    }

    @Test
    public fun regressionSuiteVerdicts() {
        val baselines = listOf(sample("fast", 1000), sample("slow", 1000), sample("hashed", 1000, hash = 1L))
        val current =
            listOf(
                sample("fast", 1050),
                sample("slow", 1500),
                sample("hashed", 1000, hash = 2L),
                sample("new-work", 500),
            )
        val verdict = RegressionSuite(tolerance = 0.10).evaluate(baselines, current)
        assertTrue(!verdict.passed)
        assertEquals(listOf("hashed", "slow"), verdict.regressions.sorted())
        assertEquals(listOf("new-work"), verdict.missingBaselines)
        assertTrue(verdict.summary().contains("FAILED"))
        val markdown = verdict.markdown()
        assertTrue(markdown.contains("| fast | ok |"), markdown)
        assertTrue(markdown.contains("REGRESSION"), markdown)

        val green = RegressionSuite().evaluate(baselines, baselines)
        assertTrue(green.passed, green.summary())
        assertTrue(green.summary().contains("OK"))
    }

    @Test
    public fun workloadCatalogIsDeterministic() {
        assertEquals(4, WorkloadCatalog.names.size)
        val first = WorkloadCatalog.goldenHashes()
        val second = WorkloadCatalog.goldenHashes()
        assertEquals(first, second)
        assertTrue(WorkloadCatalog.workload("nope") == null)
        val samples =
            WorkloadCatalog.runAll(DeterminismBench(warmupIterations = 1, measureIterations = 2))
        assertEquals(WorkloadCatalog.names, samples.map { it.name })
        for (sample in samples) {
            assertEquals(first[sample.name], sample.stateHash, sample.name)
            assertTrue(sample.nanosPerIteration > 0.0)
        }
        // The catalog feeds the regression suite end to end.
        val verdict = RegressionSuite(tolerance = 10.0).evaluate(samples, samples)
        assertTrue(verdict.passed, verdict.summary())
        val baselineText = BaselineFile.serialize(samples)
        assertEquals(samples.size, BaselineFile.parse(baselineText).size)
    }
}

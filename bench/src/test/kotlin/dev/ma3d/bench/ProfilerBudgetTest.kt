package dev.ma3d.bench

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class ProfilerBudgetTest {
    private fun frameWith(
        profiler: Profiler,
        clock: ManualClock,
        index: Long,
        physicsMicros: Long,
        entities: Long,
        drawCalls: Long,
    ): FrameSnapshot {
        profiler.beginFrame(index)
        profiler.measure("physics") { clock.advanceMicros(physicsMicros) }
        profiler.gauge("physics", SystemBudget.GAUGE_ENTITIES, entities)
        profiler.measure("render") { clock.advanceMicros(500L) }
        profiler.count("render", SystemBudget.COUNTER_DRAW_CALLS, drawCalls)
        return profiler.endFrame()
    }

    @Test
    public fun manualClockMarksAreExactAndNest() {
        val clock = ManualClock()
        val profiler = Profiler(clock)
        profiler.beginFrame(0L)
        profiler.begin("render")
        clock.advanceMicros(300L)
        profiler.begin("culling")
        clock.advanceMicros(200L)
        assertEquals(200_000L, profiler.end("culling"))
        clock.advanceMicros(100L)
        assertEquals(600_000L, profiler.end("render"))
        val frame = profiler.endFrame()
        assertEquals(600_000L, frame.totalNanos)
        assertEquals(600_000L, frame.system("render")!!.nanos)
        assertEquals(200_000L, frame.system("culling")!!.nanos)
        assertEquals(1L, profiler.framesCompleted)
    }

    @Test
    public fun marksMustNestAndStayInsideFrames() {
        val profiler = Profiler(ManualClock())
        assertFailsWith<IllegalStateException> { profiler.begin("physics") }
        profiler.beginFrame(0L)
        profiler.begin("a")
        profiler.begin("b")
        assertFailsWith<IllegalStateException> { profiler.end("a") }
        profiler.end("b")
        assertFailsWith<IllegalStateException> { profiler.endFrame() }
        profiler.end("a")
        profiler.endFrame()
        assertFailsWith<IllegalStateException> { profiler.endFrame() }
    }

    @Test
    public fun chargeModelsSimulatedCostDeterministically() {
        val clock = ManualClock()
        val profiler = Profiler(clock)
        profiler.beginFrame(7L)
        profiler.charge("audio", 250_000L)
        profiler.charge("audio", 250_000L)
        val frame = profiler.endFrame()
        assertEquals(500_000L, frame.system("audio")!!.nanos)
        assertEquals(2, frame.system("audio")!!.calls)
        val realProfiler = Profiler(SystemNanoClock)
        realProfiler.beginFrame(0L)
        assertFailsWith<IllegalStateException> { realProfiler.charge("audio", 1L) }
        realProfiler.endFrame()
    }

    @Test
    public fun histogramPercentilesAndMerge() {
        val histogram = Histogram()
        repeat(90) { histogram.record(100_000L) }
        repeat(10) { histogram.record(2_000_000L) }
        assertEquals(100L, histogram.count)
        assertEquals(100_000L, histogram.minNanos)
        assertEquals(2_000_000L, histogram.maxNanos)
        assertTrue(histogram.percentile(0.50) in 50_000.0..250_000.0)
        assertTrue(histogram.percentile(0.95) > 1_000_000.0)
        assertEquals(2_000_000.0, histogram.percentile(1.0))
        assertTrue(histogram.fractionBelow(500_000L) > 0.85)
        val other = Histogram()
        other.record(50_000_000L)
        histogram.merge(other)
        assertEquals(101L, histogram.count)
        assertEquals(1L, histogram.overflowCount)
        assertTrue(histogram.render().contains("#"))
        assertFailsWith<IllegalArgumentException> {
            histogram.merge(Histogram(longArrayOf(1_000L)))
        }
    }

    @Test
    public fun statsAggregateAcrossFramesWithBoundedHistory() {
        val clock = ManualClock()
        val profiler = Profiler(clock, historyCapacity = 3)
        for (frame in 0L until 10L) {
            frameWith(profiler, clock, frame, physicsMicros = 100L + frame * 10L, entities = 10L, drawCalls = 5L)
        }
        assertEquals(10L, profiler.framesCompleted)
        assertEquals(3, profiler.recentFrames().size)
        assertEquals(9L, profiler.lastFrame()!!.frameIndex)
        val stats = profiler.stats("physics")!!
        assertEquals(10, stats.frames)
        assertEquals(10L, stats.totalCalls)
        assertTrue(stats.maxNanos > stats.meanNanos)
        val renderStats = profiler.stats("render")!!
        assertEquals(50L, renderStats.counterTotals[SystemBudget.COUNTER_DRAW_CALLS])
        assertEquals(5L, renderStats.counterMaxPerFrame[SystemBudget.COUNTER_DRAW_CALLS])
        assertEquals(9L, profiler.worstFrames(1).first().frameIndex)
        assertTrue(profiler.report().contains("physics"))
        assertTrue(profiler.reportCsv().startsWith("system,frames"))
    }

    @Test
    public fun budgetViolationsCoverTimeCounterAndGauge() {
        val clock = ManualClock()
        val profiler = Profiler(clock)
        val enforcer =
            BudgetEnforcer(
                listOf(
                    SystemBudget.of("physics", maxMillis = 1.0, maxEntities = 100L),
                    SystemBudget.of("render", maxMillis = 4.0, maxDrawCalls = 200L),
                ),
                policy = BudgetPolicy.REPORT,
            )
        val ok = frameWith(profiler, clock, 0L, physicsMicros = 500L, entities = 50L, drawCalls = 100L)
        assertTrue(enforcer.check(ok).withinBudget)
        val over = frameWith(profiler, clock, 1L, physicsMicros = 2_000L, entities = 150L, drawCalls = 300L)
        val report = enforcer.check(over)
        assertFalse(report.withinBudget)
        assertEquals(3, report.violations.size)
        assertEquals(
            setOf(BudgetKind.TIME, BudgetKind.GAUGE, BudgetKind.COUNTER),
            report.violations.map { it.kind }.toSet(),
        )
        assertTrue(report.worstRatio() >= 2.0)
        assertEquals(2L, enforcer.framesChecked)
        assertEquals(1L, enforcer.framesOverBudget)
        assertEquals(2, enforcer.violationCount("physics"))
        assertTrue(enforcer.report().contains("worst:"))
    }

    @Test
    public fun degradeScalesDownAndRecoversGradually() {
        val clock = ManualClock()
        val profiler = Profiler(clock)
        val enforcer =
            BudgetEnforcer(
                listOf(SystemBudget.of("physics", maxMillis = 1.0, maxEntities = 100L)),
                policy = BudgetPolicy.DEGRADE,
                recoveryFrames = 2,
            )
        val over = frameWith(profiler, clock, 0L, physicsMicros = 2_000L, entities = 10L, drawCalls = 0L)
        val report = enforcer.check(over)
        assertEquals(1, report.degradations.size)
        assertTrue(enforcer.isDegraded("physics"))
        assertEquals(0.5, enforcer.scaleFor("physics"), 0.001)
        assertEquals(2, enforcer.timeSliceDivisor("physics"))
        assertTrue(enforcer.shouldRunSliced("physics", 4L))
        assertFalse(enforcer.shouldRunSliced("physics", 5L))
        // Admission control respects the degraded scale.
        assertFalse(enforcer.admitGauge("physics", SystemBudget.GAUGE_ENTITIES, 60L))
        assertTrue(enforcer.admitGauge("physics", SystemBudget.GAUGE_ENTITIES, 50L))
        // Two clean windows recover in steps, not all at once.
        repeat(2) { i ->
            val clean = frameWith(profiler, clock, 1L + i, physicsMicros = 100L, entities = 10L, drawCalls = 0L)
            enforcer.check(clean)
        }
        assertEquals(0.75, enforcer.scaleFor("physics"), 0.001)
        repeat(2) { i ->
            val clean = frameWith(profiler, clock, 3L + i, physicsMicros = 100L, entities = 10L, drawCalls = 0L)
            enforcer.check(clean)
        }
        assertEquals(1.0, enforcer.scaleFor("physics"), 0.001)
        assertFalse(enforcer.isDegraded("physics"))
    }

    @Test
    public fun admitClampsToCounterLimit() {
        val enforcer =
            BudgetEnforcer(
                listOf(SystemBudget.of("net", maxMillis = 1.0).copy(counterLimits = mapOf("entities" to 40L))),
                policy = BudgetPolicy.REPORT,
            )
        assertEquals(40, enforcer.admit("net", "entities", requested = 100))
        assertEquals(10, enforcer.admit("net", "entities", requested = 100, alreadyAdmitted = 30))
        assertEquals(0, enforcer.admit("net", "entities", requested = 100, alreadyAdmitted = 40))
        assertEquals(100, enforcer.admit("unknown", "entities", requested = 100))
        assertEquals(100, enforcer.admit("net", "unlimited", requested = 100))
    }

    @Test
    public fun failFastThrowsWithViolation() {
        val clock = ManualClock()
        val profiler = Profiler(clock)
        val enforcer =
            BudgetEnforcer(
                listOf(SystemBudget.of("physics", maxMillis = 0.5)),
                policy = BudgetPolicy.FAIL_FAST,
            )
        val over = frameWith(profiler, clock, 0L, physicsMicros = 900L, entities = 1L, drawCalls = 0L)
        val error = assertFailsWith<BudgetExceededException> { enforcer.check(over) }
        assertEquals("physics", error.violation.system)
        assertEquals(BudgetKind.TIME, error.violation.kind)
    }

    @Test
    public fun benchSuiteChecksumsAreDeterministicAndReportsRender() {
        val runner = BenchSuiteRunner(warmupIterations = 2, iterations = 5)
        val report =
            runner.run(
                "test-suite",
                EngineBenchSuites.standard(scale = 1).map { case ->
                    // Shrink workloads for the test by reusing the same cases; the
                    // standard sizes are already CI-sized.
                    case
                },
            )
        assertEquals(7, report.results.size)
        for (result in report.results) {
            assertTrue(result.stats.median >= 0.0, result.name)
            assertTrue(result.opsPerSecond > 0.0, result.name)
        }
        assertTrue(report.toMarkdown().contains("| vec3-math |"))
        assertTrue(report.toCsv().startsWith("case,iterations"))
        assertTrue(report.toText().contains("checksum="))
        // Same suite again: checksums must match exactly.
        val again = runner.run("test-suite", EngineBenchSuites.standard(scale = 1))
        for (result in report.results) {
            assertEquals(result.checksum, again.result(result.name).checksum, result.name)
        }
        val comparison = again.compareTo(report)
        assertEquals(7, comparison.size)
        assertTrue(comparison.none { it.contains("CHECKSUM") })
    }

    @Test
    public fun benchRunnerRejectsNonDeterministicWorkload() {
        var calls = 0L
        val case = BenchCase("flaky", "returns a different value each time", 1L) { ++calls }
        val runner = BenchSuiteRunner(warmupIterations = 0, iterations = 3)
        assertFailsWith<IllegalStateException> { runner.runCase(case) }
    }
}

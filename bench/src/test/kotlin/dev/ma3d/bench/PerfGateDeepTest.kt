package dev.ma3d.bench

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class PerfGateDeepTest {
    private fun measurement(
        name: String,
        medianNanos: Long,
        allocBytesPerOp: Long = 0L,
    ): PerfMeasurement =
        PerfMeasurement(
            name = name,
            samplesNanos = List(15) { medianNanos + (it - 7) * 100L },
            allocBytesPerOp = allocBytesPerOp,
        )

    @Test
    public fun gatePassesWithinBudgets() {
        val gate =
            PerfGate(
                listOf(
                    PerfBudget(
                        name = "ecs-step",
                        maxMedianNanos = 2_000_000L,
                        maxP95Nanos = 3_000_000L,
                        maxAllocBytesPerOp = 1024L,
                    ),
                ),
            )
        val findings =
            gate.evaluate(
                listOf(measurement("ecs-step", 1_500_000L, allocBytesPerOp = 512L)),
                baselines = mapOf("ecs-step" to 1_450_000L),
            )
        assertTrue(gate.gatePasses(findings), findings.first().describe())
        assertTrue(findings.first().describe().contains("PASS"))
    }

    @Test
    public fun gateFailsOnBudgetRegressionAndAlloc() {
        val gate =
            PerfGate(
                listOf(
                    PerfBudget(
                        name = "physics",
                        maxMedianNanos = 1_000_000L,
                        maxP95Nanos = 1_500_000L,
                        maxAllocBytesPerOp = 256L,
                        maxRegressionRatio = 1.10,
                    ),
                ),
            )
        val findings =
            gate.evaluate(
                listOf(measurement("physics", 1_300_000L, allocBytesPerOp = 4096L)),
                baselines = mapOf("physics" to 1_000_000L),
            )
        assertFalse(gate.gatePasses(findings))
        val problems = findings.first().problems.joinToString(" ")
        assertTrue(problems.contains("median"), problems)
        assertTrue(problems.contains("alloc"), problems)
        assertTrue(problems.contains("regression"), problems)

        val unknown = gate.evaluate(listOf(measurement("mystery", 100L)))
        assertFalse(unknown.first().passed)
        assertTrue(
            unknown
                .first()
                .problems
                .first()
                .contains("no budget"),
        )
    }

    @Test
    public fun reportsRenderMarkdownAndJson() {
        val gate =
            PerfGate(
                listOf(PerfBudget("a", 1_000L, 2_000L), PerfBudget("b", 1_000L, 2_000L)),
            )
        val findings =
            gate.evaluate(
                listOf(measurement("a", 500L), measurement("b", 5_000L)),
                baselines = mapOf("a" to 450L, "b" to 1_000L),
            )
        val markdown = gate.markdownReport(findings)
        assertTrue(markdown.contains("| a |"), markdown)
        assertTrue(markdown.contains("FAIL"), markdown)
        assertTrue(markdown.contains("### Failures"), markdown)
        val json = gate.jsonReport(findings)
        assertTrue(json.startsWith("{\"passed\":false"), json)
        assertTrue(json.contains("\"name\":\"b\""), json)
    }

    @Test
    public fun spanProfilerAggregatesNestedSpans() {
        val clock = ManualClock()
        val profiler = SpanProfiler(clock)
        profiler.span("frame") {
            profiler.span("update") {
                clock.advance(3_000_000L)
            }
            profiler.span("render") {
                clock.advance(5_000_000L)
                profiler.span("draw") {
                    clock.advance(2_000_000L)
                }
            }
            clock.advance(1_000_000L)
        }
        val frame = profiler.root.children.first()
        assertEquals("frame", frame.name)
        assertEquals(11_000_000L, frame.totalNanos)
        assertEquals(1_000_000L, frame.selfNanos)
        val render = frame.children.first { it.name == "render" }
        assertEquals(7_000_000L, render.totalNanos)
        assertEquals(5_000_000L, render.selfNanos)
        assertEquals(
            listOf("root", "frame", "render", "draw"),
            profiler.root.hottestPath().map { it.name },
        )
        assertEquals("render", profiler.topSelfTime(1).first().name)
        assertTrue(profiler.root.render().contains("frame"))
        assertEquals(0, profiler.depth)
    }

    @Test
    public fun measurementHarnessWarmsUpAndTrims() {
        val clock = ManualClock()
        var calls = 0
        val harness = MeasurementHarness(clock, warmupMaxIterations = 50)
        val outcome =
            harness.measure("work", samples = 15) {
                calls++
                // First calls are slow (JIT), then stable at 1000ns.
                clock.advance(if (calls <= 3) 50_000L else 1_000L)
            }
        assertTrue(outcome.warmupIterations >= 5)
        assertEquals(1_000L, outcome.measurement.medianNanos)
        assertEquals(15, outcome.measurement.samplesNanos.size)

        val trimmed =
            harness.trimOutliers(
                listOf(100L, 101L, 99L, 100L, 102L, 98L, 100L, 100_000L),
            )
        assertEquals(7, trimmed.size)
        assertFalse(100_000L in trimmed)
    }

    @Test
    public fun frameBudgetGateUsesP95AndJank() {
        val smooth = List(600) { 16.0 }
        val verdict = FrameBudgetGate.evaluate(smooth, targetFps = 60)
        assertTrue(verdict.passed, verdict.describe())
        assertEquals(0, verdict.jankFrames)

        val stuttery = List(540) { 16.0 } + List(60) { 50.0 }
        val stutterVerdict = FrameBudgetGate.evaluate(stuttery, targetFps = 60)
        assertFalse(stutterVerdict.passed)
        assertEquals(60, stutterVerdict.jankFrames)
        assertTrue(stutterVerdict.p95Millis > 16.7)

        assertFalse(FrameBudgetGate.evaluate(emptyList()).passed)
        val verdict120 = FrameBudgetGate.evaluate(List(600) { 8.0 }, targetFps = 120)
        assertTrue(verdict120.passed)
    }

    @Test
    public fun allocationTrackerDetectsGrowth() {
        val tracker = AllocationTracker()
        repeat(20) { tracker.record("stable", 100L) }
        repeat(10) { tracker.record("leaky", 100L) }
        repeat(10) { tracker.record("leaky", 400L) }
        assertFalse(tracker.isGrowing("stable"))
        assertTrue(tracker.isGrowing("leaky"))
        assertEquals(2_000L, tracker.totalBytes("stable"))
        assertEquals(100.0, tracker.meanBytes("stable"))
        assertTrue(tracker.report().contains("GROWING"))
    }

    @Test
    public fun measurementNoiseDetection() {
        val stable = measurement("stable", 1_000_000L)
        assertFalse(stable.isNoisy())
        val noisy =
            PerfMeasurement(
                "noisy",
                listOf(100L, 5_000L, 200L, 9_000L, 150L, 7_000L, 300L, 8_000L),
            )
        assertTrue(noisy.isNoisy())
        assertTrue(noisy.coefficientOfVariation() > 0.5)
    }
}

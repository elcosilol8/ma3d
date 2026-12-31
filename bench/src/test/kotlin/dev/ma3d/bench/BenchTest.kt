package dev.ma3d.bench

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class BenchTest {
    @Test
    public fun measureReturnsOrderedPercentiles() {
        var sink = 0
        val result =
            Bench.measure("sum", warmup = 2, iterations = 10) {
                sink += (1..100).sum()
            }
        assertTrue(sink > 0)
        assertEquals(10, result.iterations)
        assertTrue(result.p95Nanos >= result.p50Nanos)
        assertTrue(result.toLine().contains("sum"))
    }

    @Test
    public fun frameTimesReportBudget() {
        val frames = FrameTimes(budgetMillis = 16.6)
        listOf(8.0, 10.0, 12.0, 20.0, 30.0).forEach(frames::record)
        assertEquals(5, frames.count)
        assertEquals(2, frames.overBudgetCount())
        assertTrue(frames.report().contains("over=2"))
    }
}

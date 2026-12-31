package dev.ma3d.core

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ProfilingTest {
    @Test
    public fun timingHistogramPercentiles() {
        val histogram = TimingHistogram()
        repeat(90) { histogram.record(1000L) }
        repeat(10) { histogram.record(1_000_000L) }
        assertEquals(100L, histogram.count)
        assertEquals(1000L, histogram.minNanos)
        assertEquals(1_000_000L, histogram.maxNanos)
        // Bucket lower bounds are <= the true value and within a factor sqrt(2).
        val p50 = histogram.percentileNanos(0.5)
        assertTrue(p50 in 707..1000, "p50 $p50")
        val p99 = histogram.percentileNanos(0.99)
        assertTrue(p99 in 707_106..1_000_000, "p99 $p99")
        assertTrue(abs(histogram.fractionAtLeast(500_000L) - 0.1) < 0.001)
        val merged = TimingHistogram()
        merged.merge(histogram)
        assertEquals(100L, merged.count)
        assertEquals(histogram.meanNanos(), merged.meanNanos())
    }

    @Test
    public fun metricRegistrySnapshots() {
        val registry = MetricRegistry()
        registry.increment("frames")
        registry.increment("frames", 41)
        registry.setGauge("fps", 59.94)
        assertEquals(listOf("fps=59.940 (count=0)", "frames=42"), registry.snapshotLines())
        assertEquals(listOf("fps", "frames"), registry.names())
    }

    @Test
    public fun budgetEnforcerDefersAndDropsDeterministically() {
        val enforcer = BudgetEnforcer(frameBudgetNanos = 16_000_000L, maxDeferrals = 2)
        enforcer.register("ai", allowanceFraction = 0.25, priority = 10)
        enforcer.register("cosmetic", allowanceFraction = 0.05, priority = 1)
        assertEquals(listOf("ai", "cosmetic"), enforcer.systemsByPriority())

        enforcer.beginFrame()
        // First run always allowed (measurement).
        assertEquals(BudgetDecision.RUN, enforcer.decide("ai"))
        enforcer.reportCost("ai", 3_000_000L) // within 4ms allowance
        enforcer.beginFrame()
        assertEquals(BudgetDecision.RUN, enforcer.decide("ai"))
        enforcer.reportCost("ai", 3_000_000L)

        // Cosmetic blows its 0.8ms allowance: defer, defer, drop, re-measure.
        enforcer.beginFrame()
        assertEquals(BudgetDecision.RUN, enforcer.decide("cosmetic"))
        enforcer.reportCost("cosmetic", 5_000_000L)
        val decisions = ArrayList<BudgetDecision>()
        repeat(4) {
            enforcer.beginFrame()
            decisions.add(enforcer.decide("cosmetic"))
        }
        assertEquals(
            listOf(BudgetDecision.DEFER, BudgetDecision.DEFER, BudgetDecision.DROP, BudgetDecision.RUN),
            decisions,
        )
        assertEquals(1L, enforcer.dropCount("cosmetic"))
    }

    @Test
    public fun budgetEnforcerRespectsFrameRemaining() {
        val enforcer = BudgetEnforcer(frameBudgetNanos = 10_000_000L)
        enforcer.register("a", allowanceFraction = 1.0)
        enforcer.register("b", allowanceFraction = 1.0)
        enforcer.beginFrame()
        enforcer.decide("a")
        enforcer.reportCost("a", 6_000_000L)
        enforcer.decide("b")
        enforcer.reportCost("b", 6_000_000L)
        enforcer.beginFrame()
        assertEquals(BudgetDecision.RUN, enforcer.decide("a"))
        enforcer.reportCost("a", 6_000_000L)
        // Only 4ms left, b needs ~6ms: defer.
        assertEquals(BudgetDecision.DEFER, enforcer.decide("b"))
        assertEquals(4_000_000L, enforcer.remainingNanos())
    }

    @Test
    public fun scopeProfilerSelfTimeAndTrace() {
        var now = 0L
        val profiler = ScopeProfiler(clock = { now })
        profiler.begin("frame")
        now += 1000
        profiler.begin("physics")
        now += 4000
        profiler.end("physics")
        now += 1000
        profiler.begin("render")
        now += 2000
        profiler.end("render")
        now += 1000
        val frame = profiler.end("frame")
        assertEquals(9000L, frame.durationNanos)
        assertEquals(3000L, frame.selfNanos)
        val byName = profiler.selfTimeByName().toMap()
        assertEquals(4000L, byName["physics"])
        assertEquals(2000L, byName["render"])
        val json = profiler.toChromeTraceJson()
        assertTrue(json.startsWith("{\"traceEvents\":["))
        assertTrue(json.contains("\"name\":\"physics\""))
        assertTrue(json.contains("\"dur\":4"))
    }

    @Test
    public fun rollingFrameStats() {
        val stats = RollingFrameStats(windowSize = 100)
        repeat(95) { stats.recordFrame(10_000_000L) }
        repeat(5) { stats.recordFrame(50_000_000L) }
        assertEquals(100, stats.size)
        assertEquals(10_000_000L, stats.percentileNanos(0.5))
        assertEquals(50_000_000L, stats.worstNanos())
        assertEquals(5, stats.framesOver(16_666_666L))
        assertTrue(stats.averageFps() in 82.0..85.0, "fps ${stats.averageFps()}")
        assertTrue(stats.jankRatio() > 1.0)
        // Window slides: old frames fall out.
        repeat(100) { stats.recordFrame(10_000_000L) }
        assertEquals(0, stats.framesOver(16_666_666L))
    }

    @Test
    public fun emaTrackerConverges() {
        val ema = EmaTracker(alpha = 0.5)
        assertEquals(10.0, ema.add(10.0), 1e-9)
        repeat(50) { ema.add(20.0) }
        assertEquals(20.0, ema.value(), 1e-6)
    }
}

public class JobsAdvancedTest {
    @Test
    public fun cooperativeSchedulerPriorityAndDependencies() {
        var now = 0L
        val scheduler = CooperativeScheduler(clock = { now })
        val order = ArrayList<String>()
        val low = scheduler.submitOnce("low", priority = 1) { order.add("low") }
        val high = scheduler.submitOnce("high", priority = 10) { order.add("high") }
        scheduler.submitOnce("after-high", priority = 100, dependencies = listOf(high.id)) {
            order.add("after-high")
        }
        scheduler.runUntilIdle()
        assertEquals(listOf("high", "after-high", "low"), order)
        assertTrue(low.isCompleted && high.isCompleted)
        assertTrue(scheduler.isIdle())
    }

    @Test
    public fun cooperativeSchedulerTimeSlicing() {
        var now = 0L
        val scheduler = CooperativeScheduler(clock = { now })
        var steps = 0
        val job =
            scheduler.submit("loader") {
                steps++
                now += 1000 // each step costs 1us on the fake clock
                steps >= 10
            }
        // 3.5us budget: at least one step, then stop when past deadline.
        val ran = scheduler.runSlice(budgetNanos = 3500L)
        assertEquals(4, ran)
        assertFalse(job.isCompleted)
        scheduler.runUntilIdle()
        assertTrue(job.isCompleted)
        assertEquals(10L, scheduler.stepsRun(job.id))
    }

    @Test
    public fun cooperativeSchedulerFailureCancelsDependents() {
        val scheduler = CooperativeScheduler(clock = { 0L })
        val failing =
            scheduler.submitOnce("failing") { throw IllegalStateException("boom") }
        val dependent = scheduler.submitOnce("dependent", dependencies = listOf(failing.id)) { }
        val independent = scheduler.submitOnce("independent") { }
        scheduler.runUntilIdle()
        assertTrue(failing.failure is IllegalStateException)
        assertTrue(dependent.isCancelled)
        assertTrue(independent.isCompleted)
    }

    @Test
    public fun parallelAlgorithmsMatchSequential() {
        val values = DoubleArray(10000) { it * 0.5 }
        val sequentialSum = values.sum()
        assertEquals(sequentialSum, ParallelAlgorithms.sum(values, parallelism = 4), 1e-6)
        val longs = LongArray(1000) { it.toLong() }
        assertEquals(499500L, ParallelAlgorithms.sum(longs, parallelism = 8))
        val prefix = ParallelAlgorithms.prefixSum(longs, parallelism = 4)
        assertEquals(499500L, prefix.last())
        assertEquals(0L, prefix[0])
        assertEquals(45L, prefix[9])
        val evens = ParallelAlgorithms.filter((0 until 100).toList(), parallelism = 4) { it % 2 == 0 }
        assertEquals((0 until 100 step 2).toList(), evens)
        assertEquals(9999, ParallelAlgorithms.argMax(values, parallelism = 4))
        val histogram = ParallelAlgorithms.histogram(values, 0.0, 5000.0, bucketCount = 10, parallelism = 4)
        assertEquals(10000L, histogram.sum())
        assertEquals(
            listOf(0 until 3, 3 until 6, 6 until 8, 8 until 10),
            ParallelAlgorithms.chunks(10, 4),
        )
    }

    @Test
    public fun tokenBucketRefills() {
        val bucket = TokenBucket(capacity = 5.0, refillPerTick = 0.5, startTick = 0L)
        repeat(5) { assertTrue(bucket.tryAcquire(0L)) }
        assertFalse(bucket.tryAcquire(0L))
        assertEquals(2L, bucket.ticksUntilAvailable(0L))
        assertTrue(bucket.tryAcquire(2L))
        // Long idle does not overfill beyond capacity.
        assertEquals(5.0, bucket.available(10000L))
        assertEquals(6L, bucket.totalGranted)
        assertEquals(1L, bucket.totalDenied)
    }

    @Test
    public fun debounceAndThrottle() {
        val debouncer = Debouncer<String>(quietTicks = 10)
        debouncer.offer("a", nowTick = 0L)
        debouncer.offer("b", nowTick = 5L)
        assertNull(debouncer.poll(14L))
        assertEquals("b", debouncer.poll(15L))
        assertNull(debouncer.poll(100L))

        val throttler = Throttler<String>(windowTicks = 10)
        assertEquals("a", throttler.offer("a", nowTick = 0L))
        assertNull(throttler.offer("b", nowTick = 3L))
        assertNull(throttler.offer("c", nowTick = 6L))
        assertNull(throttler.poll(9L))
        assertEquals("c", throttler.poll(10L))
        assertEquals("d", throttler.offer("d", nowTick = 25L))
    }
}

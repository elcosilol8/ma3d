package dev.ma3d.kmp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class RngAdvancedTest {
    @Test
    public fun gaussianMoments() {
        val distributions = Distributions(SplitMix64(12345L))
        val stats = RunningStatsD()
        repeat(20000) { stats.add(distributions.nextGaussian(10.0, 2.0)) }
        assertTrue(abs(stats.mean() - 10.0) < 0.1, "mean ${stats.mean()}")
        assertTrue(abs(stats.stdDev() - 2.0) < 0.1, "stdDev ${stats.stdDev()}")
    }

    @Test
    public fun exponentialAndPoissonMoments() {
        val distributions = Distributions(SplitMix64(999L))
        val expStats = RunningStatsD()
        repeat(20000) { expStats.add(distributions.nextExponential(3.0)) }
        assertTrue(abs(expStats.mean() - 3.0) < 0.15, "exp mean ${expStats.mean()}")

        val poissonStats = RunningStatsD()
        repeat(20000) { poissonStats.add(distributions.nextPoisson(4.0).toDouble()) }
        assertTrue(abs(poissonStats.mean() - 4.0) < 0.15, "poisson mean ${poissonStats.mean()}")
        assertTrue(abs(poissonStats.variance() - 4.0) < 0.4, "poisson var ${poissonStats.variance()}")
    }

    @Test
    public fun triangularAndDiscSampling() {
        val distributions = Distributions(SplitMix64(4242L))
        repeat(1000) {
            val value = distributions.nextTriangular(0.0, 2.0, 10.0)
            assertTrue(value in 0.0..10.0)
            val point = distributions.nextPointInDisc(5f)
            assertTrue(point.length() <= 5.001f)
            val spherePoint = distributions.nextPointOnSphere(2f)
            assertTrue(abs(spherePoint.length() - 2f) < 0.001f)
            assertTrue(distributions.nextPointInSphere(3f).length() <= 3.001f)
        }
    }

    @Test
    public fun aliasSamplerMatchesWeights() {
        val sampler = AliasSampler(doubleArrayOf(1.0, 3.0, 0.0, 6.0))
        val rng = SplitMix64(777L)
        val counts = IntArray(4)
        repeat(40000) { counts[sampler.sample(rng)]++ }
        assertEquals(0, counts[2])
        assertTrue(abs(counts[0] / 40000.0 - 0.1) < 0.02, "bucket0 ${counts[0]}")
        assertTrue(abs(counts[1] / 40000.0 - 0.3) < 0.02, "bucket1 ${counts[1]}")
        assertTrue(abs(counts[3] / 40000.0 - 0.6) < 0.02, "bucket3 ${counts[3]}")
    }

    @Test
    public fun shuffleBagCyclesWithoutRepeats() {
        val bag = ShuffleBag(listOf("a", "b", "c", "d"), SplitMix64(13L))
        var previous: String? = null
        repeat(10) {
            val cycle = bag.drawMany(4)
            assertEquals(setOf("a", "b", "c", "d"), cycle.toSet())
            assertTrue(cycle.first() != previous, "repeat across cycles")
            previous = cycle.last()
        }
    }

    @Test
    public fun lowDiscrepancyCoverage() {
        assertEquals(0.5, LowDiscrepancy.radicalInverse(1, 2))
        assertEquals(0.25, LowDiscrepancy.radicalInverse(2, 2))
        assertEquals(0.75, LowDiscrepancy.radicalInverse(3, 2))
        // Halton points fill quadrants evenly.
        val quadrants = IntArray(4)
        for (i in 1..1024) {
            val point = LowDiscrepancy.halton2d(i)
            val quadrant = (if (point.x >= 0.5f) 1 else 0) + (if (point.y >= 0.5f) 2 else 0)
            quadrants[quadrant]++
        }
        for (count in quadrants) {
            assertTrue(abs(count - 256) < 40, "quadrant imbalance: ${quadrants.toList()}")
        }
        val stratified = LowDiscrepancy.stratified1d(100, SplitMix64(5L))
        val sorted = stratified.sorted()
        for (i in sorted.indices) {
            assertTrue(sorted[i] >= i / 100.0 && sorted[i] < (i + 1) / 100.0)
        }
    }

    @Test
    public fun valueNoiseIsDeterministicAndSmooth() {
        val noise = ValueNoise2d(123L)
        val same = ValueNoise2d(123L)
        assertEquals(noise.sample(3.25f, -7.5f), same.sample(3.25f, -7.5f))
        assertEquals(noise.lattice(4, 5), noise.sample(4f, 5f))
        var previous = noise.sample(0f, 0f)
        for (i in 1..100) {
            val value = noise.sample(i * 0.05f, 0f)
            assertTrue(value in 0f..1f)
            assertTrue(abs(value - previous) < 0.2f, "noise jump too large")
            previous = value
        }
        val fbm = noise.fbm(1.5f, 2.5f, octaves = 4)
        assertTrue(fbm in 0f..1f)
    }
}

public class ScalarMathTest {
    @Test
    public fun scalarHelpers() {
        assertEquals(5f, ScalarMath.lerp(0f, 10f, 0.5f))
        assertEquals(0.25f, ScalarMath.inverseLerp(0f, 10f, 2.5f))
        assertEquals(50f, ScalarMath.remap(5f, 0f, 10f, 0f, 100f))
        assertEquals(0f, ScalarMath.smoothStep(0f, 1f, 0f))
        assertEquals(1f, ScalarMath.smoothStep(0f, 1f, 1f))
        assertEquals(0.5f, ScalarMath.smoothStep(0f, 1f, 0.5f))
        assertEquals(1f, ScalarMath.repeat(7f, 3f))
        assertEquals(2f, ScalarMath.repeat(-1f, 3f))
        assertEquals(0f, ScalarMath.repeat(6f, 3f))
        assertEquals(1f, ScalarMath.pingPong(3f, 2f))
        assertEquals(2f, ScalarMath.pingPong(2f, 2f))
        assertEquals(3f, ScalarMath.moveTowards(0f, 10f, 3f))
        assertEquals(10f, ScalarMath.moveTowards(9f, 10f, 3f))
        assertEquals(2.0f, ScalarMath.quantize(1.9f, 0.5f))
        assertTrue(ScalarMath.approxEqual(1f, 1f + 1e-7f))
    }

    @Test
    public fun dampIsFrameRateIndependent() {
        val oneStep = ScalarMath.damp(0f, 100f, lambda = 2f, deltaSeconds = 1f)
        var manySteps = 0f
        repeat(60) { manySteps = ScalarMath.damp(manySteps, 100f, lambda = 2f, deltaSeconds = 1f / 60f) }
        assertTrue(abs(oneStep - manySteps) < 0.01f, "$oneStep vs $manySteps")
    }

    @Test
    public fun angleHelpers() {
        val pi = PI.toFloat()
        assertTrue(abs(ScalarMath.wrapAngle(3f * pi) - pi) < 1e-5f)
        assertTrue(abs(ScalarMath.angleDifference(0.1f, -0.1f) + 0.2f) < 1e-6f)
        // Shortest arc crosses the -PI/PI seam.
        val mid = ScalarMath.lerpAngle(pi - 0.1f, -pi + 0.1f, 0.5f)
        assertTrue(abs(abs(mid) - pi) < 1e-5f, "mid $mid")
        assertEquals(180f, ScalarMath.radiansToDegrees(pi), 0.001f)
    }

    @Test
    public fun quaternionRotation() {
        val quarter = QuatF.axisAngle(Vec3f.UNIT_Z, (PI / 2).toFloat())
        val rotated = quarter.rotate(Vec3f.UNIT_X)
        assertTrue(abs(rotated.x) < 1e-6f && abs(rotated.y - 1f) < 1e-6f, "rotated $rotated")
        val back = quarter.inverse().rotate(rotated)
        assertTrue(abs(back.x - 1f) < 1e-6f && abs(back.y) < 1e-6f)
        val composed = quarter * quarter
        val halfTurn = composed.rotate(Vec3f.UNIT_X)
        assertTrue(abs(halfTurn.x + 1f) < 1e-6f)
        val fromTo = QuatF.fromToRotation(Vec3f.UNIT_X, Vec3f.UNIT_Y)
        val mapped = fromTo.rotate(Vec3f.UNIT_X)
        assertTrue(abs(mapped.y - 1f) < 1e-6f)
        val opposite = QuatF.fromToRotation(Vec3f.UNIT_X, -Vec3f.UNIT_X)
        assertTrue(abs(opposite.rotate(Vec3f.UNIT_X).x + 1f) < 1e-5f)
        val halfway = QuatF.IDENTITY.slerp(quarter, 0.5f).rotate(Vec3f.UNIT_X)
        assertTrue(abs(halfway.x - sqrt(0.5f)) < 1e-5f && abs(halfway.y - sqrt(0.5f)) < 1e-5f)
    }

    @Test
    public fun transform2fInverseAndCompose() {
        val transform = Transform2f.compose(Vec2f(10f, 20f), 0.7f, Vec2f(2f, 3f))
        val point = Vec2f(1.5f, -2f)
        val roundTrip = transform.inverse()!!.transformPoint(transform.transformPoint(point))
        assertTrue(abs(roundTrip.x - point.x) < 1e-4f && abs(roundTrip.y - point.y) < 1e-4f)
        val composed = Transform2f.translation(Vec2f(1f, 0f)) * Transform2f.scale(2f, 2f)
        assertEquals(Vec2f(3f, 2f), composed.transformPoint(Vec2f(1f, 1f)))
    }

    @Test
    public fun runningStatsAndHistogram() {
        val stats = RunningStatsD()
        stats.addAll(doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0))
        assertEquals(3.0, stats.mean())
        assertEquals(2.0, stats.variance())
        assertEquals(2.5, stats.sampleVariance())
        assertEquals(1.0, stats.min)
        assertEquals(5.0, stats.max)

        val histogram = Histogram(0.0, 100.0, 10)
        repeat(90) { histogram.record(5.0) }
        repeat(10) { histogram.record(95.0) }
        histogram.record(-1.0)
        histogram.record(1000.0)
        assertEquals(102L, histogram.total)
        assertEquals(5.0, histogram.percentile(0.5))
        assertEquals(95.0, histogram.percentile(0.95))
        assertEquals(0.0, histogram.percentile(0.0))
        assertEquals(100.0, histogram.percentile(1.0))
    }
}

public class TimeAdvancedTest {
    @Test
    public fun framePacerSchedule() {
        val pacer = FramePacer(60)
        val budget = pacer.frameBudgetNanos
        assertEquals(0L, pacer.sleepNanosBeforeFrame(1_000_000_000L))
        // Work took 5ms: sleep the rest of the frame.
        val sleep = pacer.sleepNanosBeforeFrame(1_000_000_000L + 5_000_000L)
        assertEquals(budget - 5_000_000L, sleep)
        // Next frame starts exactly on schedule.
        assertEquals(budget, pacer.sleepNanosBeforeFrame(1_000_000_000L + budget))
        // A 100ms stall: no sleep, phase re-anchors.
        val stallStart = 1_000_000_000L + 2 * budget + 100_000_000L
        assertEquals(0L, pacer.sleepNanosBeforeFrame(stallStart))
        assertEquals(budget, pacer.sleepNanosBeforeFrame(stallStart))
        assertTrue(pacer.lateFrames >= 1)
        assertTrue(pacer.smoothedFps() > 0.0)
    }

    @Test
    public fun scaledTickClockExactness() {
        val clock = ScaledTickClock(60)
        clock.setScale(1, 4) // quarter speed
        var total = 0L
        repeat(240) { total += clock.advance(1) }
        assertEquals(60L, total)
        assertEquals(60L, clock.elapsedTicks)
        assertEquals(1.0, clock.elapsedSeconds())
        clock.paused = true
        assertEquals(0L, clock.advance(1000))
        clock.paused = false
        clock.setScale(3, 2)
        assertEquals(3L, clock.advance(2))
    }

    @Test
    public fun scalarTimelineSampling() {
        val timeline = ScalarTimeline(TimelineInterpolation.LINEAR)
        timeline.addKey(0, 0f).addKey(60, 10f).addKey(120, 10f)
        assertEquals(0f, timeline.sample(-10))
        assertEquals(5f, timeline.sample(30))
        assertEquals(10f, timeline.sample(90))
        assertEquals(10f, timeline.sample(9999))
        assertEquals(5f, timeline.sampleLooping(150)) // wraps to tick 30
        val stepped = ScalarTimeline(TimelineInterpolation.STEP)
        stepped.addKey(0, 1f).addKey(10, 2f)
        assertEquals(1f, stepped.sample(9))
        assertEquals(2f, stepped.sample(10))
        val smooth = ScalarTimeline(TimelineInterpolation.SMOOTH)
        smooth.addKey(0, 0f).addKey(10, 10f)
        assertEquals(5f, smooth.sample(5))
        assertTrue(smooth.sample(2) < 2f, "smoothstep eases in")
    }

    @Test
    public fun intervalTimerKeepsPhase() {
        val timer = IntervalTimer(10, startTick = 0)
        assertEquals(0L, timer.poll(9))
        assertEquals(1L, timer.poll(10))
        assertEquals(0L, timer.poll(15))
        assertEquals(3L, timer.poll(45)) // 20, 30, 40 missed in one poll
        assertEquals(5L, timer.ticksUntilNext(45))
        assertEquals(4L, timer.fireCount)
    }

    @Test
    public fun civilTimeRoundTrip() {
        assertEquals(0L, CivilTime.daysFromCivil(1970, 1, 1))
        assertEquals(CivilDate(1970, 1, 1), CivilTime.civilFromDays(0))
        assertEquals(3, CivilDate(1970, 1, 1).dayOfWeek()) // Thursday
        assertEquals(CivilDate(2000, 2, 29), CivilTime.civilFromDays(CivilTime.daysFromCivil(2000, 2, 29)))
        assertTrue(CivilTime.isLeapYear(2000))
        assertTrue(!CivilTime.isLeapYear(1900))
        assertEquals(28, CivilTime.daysInMonth(2023, 2))
        val rng = SplitMix64(20261231L)
        repeat(2000) {
            val day = rng.nextLong(200000L) - 100000L
            val date = CivilTime.civilFromDays(day)
            assertEquals(day, CivilTime.daysFromCivil(date.year, date.month, date.day))
        }
        assertEquals("2026-12-31", CivilDate(2026, 12, 31).toIsoString())
        assertEquals(CivilDate(2027, 1, 1), CivilDate(2026, 12, 31).plusDays(1))
        val (date, time) = CivilTime.fromEpochSeconds(0L)
        assertEquals(CivilDate(1970, 1, 1), date)
        assertEquals(listOf(0, 0, 0), time.toList())
        assertEquals(0L, CivilTime.toEpochSeconds(date, 0, 0, 0))
    }

    @Test
    public fun durationFormatting() {
        assertEquals("12ms", DurationFormat.formatMillis(12))
        assertEquals("1.5s", DurationFormat.formatMillis(1500))
        assertEquals("1:23.4", DurationFormat.formatMillis(83400))
        assertEquals("1:02:03", DurationFormat.formatMillis(3723000))
        assertEquals("-1.5s", DurationFormat.formatMillis(-1500))
        assertEquals("1.0s", DurationFormat.formatTicks(60, 60))
    }

    @Test
    public fun platformActualsAreSane() {
        assertTrue(platformName().isNotEmpty())
        val first = monotonicNanos()
        val second = monotonicNanos()
        assertTrue(second >= first, "monotonic clock went backwards")
    }
}

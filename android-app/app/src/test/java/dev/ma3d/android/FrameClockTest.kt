package dev.ma3d.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

public class FrameClockTest {
    @Test
    public fun firstFrameOnlyBaselines() {
        val clock = FrameClock()
        assertEquals(0, clock.advance(1_000_000_000L))
        assertEquals(0L, clock.totalSteps)
        assertEquals(1L, clock.presentedFrames)
    }

    @Test
    public fun sixtyHertzStepsOncePerFrame() {
        val clock = FrameClock()
        var time = 0L
        clock.advance(time)
        repeat(60) {
            time += FrameClock.DEFAULT_STEP_NANOS
            assertEquals(1, clock.advance(time))
        }
        assertEquals(60L, clock.totalSteps)
        assertEquals(60L * FrameClock.DEFAULT_STEP_NANOS, clock.simulatedNanos)
        assertEquals(0L, clock.droppedNanos)
    }

    @Test
    public fun highRefreshAccumulates() {
        val clock = FrameClock()
        var time = 0L
        clock.advance(time)
        // 120 Hz display, 60 Hz simulation: step every other frame.
        val halfStep = FrameClock.DEFAULT_STEP_NANOS / 2
        var steps = 0
        repeat(120) {
            time += halfStep
            steps += clock.advance(time)
        }
        assertTrue("steps=$steps", steps in 58..60)
        assertTrue(clock.alpha >= 0.0 && clock.alpha < 1.0)
    }

    @Test
    public fun spiralOfDeathGuardDropsExcess() {
        val clock = FrameClock(maxStepsPerFrame = 5)
        clock.advance(0L)
        // One full second in a single frame (backgrounding hitch).
        val steps = clock.advance(1_000_000_000L)
        assertEquals(5, steps)
        assertTrue(clock.droppedNanos > 900_000_000L)
        assertTrue(clock.pendingNanos < FrameClock.DEFAULT_STEP_NANOS)
        // Next normal frame steps once, no catch-up burst.
        assertEquals(1, clock.advance(1_000_000_000L + FrameClock.DEFAULT_STEP_NANOS))
    }

    @Test
    public fun pauseRebaselines() {
        val clock = FrameClock()
        clock.advance(0L)
        assertEquals(1, clock.advance(FrameClock.DEFAULT_STEP_NANOS))
        clock.pause()
        assertEquals(0, clock.advance(10_000_000_000L))
        assertEquals(1, clock.advance(10_000_000_000L + FrameClock.DEFAULT_STEP_NANOS))
        assertEquals(2L, clock.totalSteps)
    }

    @Test
    public fun backwardsTimeIgnored() {
        val clock = FrameClock()
        clock.advance(1_000_000L)
        assertEquals(0, clock.advance(500_000L))
        assertEquals(0L, clock.totalSteps)
    }

    @Test
    public fun atHzAndReset() {
        val clock = FrameClock.atHz(30)
        assertEquals(33_333_333L, clock.stepNanos)
        assertTrue(clock.stepSeconds > 0.033 && clock.stepSeconds < 0.034)
        clock.advance(0L)
        clock.advance(clock.stepNanos)
        clock.reset()
        assertEquals(0L, clock.totalSteps)
        assertEquals(0L, clock.presentedFrames)
        assertEquals(0.0, clock.averageFps(), 0.001)
    }
}

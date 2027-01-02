package dev.ma3d.platformjvm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class DesktopLifecycleTest {
    @Test
    public fun focusLossClearsInputIconifyPauses() {
        val lifecycle = DesktopWindowLifecycle()
        lifecycle.onEvent(DesktopWindowEvent.SHOWN)
        lifecycle.onEvent(DesktopWindowEvent.FOCUS_GAINED)
        assertTrue(lifecycle.isFocused)
        assertTrue(lifecycle.shouldSimulate)
        val lost = lifecycle.onEvent(DesktopWindowEvent.FOCUS_LOST)
        assertTrue(lost.clearHeldInput)
        assertTrue(lost.releasePointerCapture)
        assertFalse(lost.pauseSimulation)
        val iconified = lifecycle.onEvent(DesktopWindowEvent.ICONIFIED)
        assertTrue(iconified.pauseSimulation)
        assertFalse(lifecycle.shouldSimulate)
        val restored = lifecycle.onEvent(DesktopWindowEvent.DEICONIFIED)
        assertTrue(restored.resumeSimulation)
        assertTrue(lifecycle.shouldSimulate)
    }

    @Test
    public fun closeWithUnsavedWorkPromptsFirst() {
        val lifecycle = DesktopWindowLifecycle()
        lifecycle.onEvent(DesktopWindowEvent.SHOWN)
        val vetoed =
            lifecycle.onEvent(
                DesktopWindowEvent.CLOSE_REQUESTED,
                hasUnsavedWork = true,
            )
        assertTrue(vetoed.promptBeforeClose)
        assertTrue(lifecycle.shouldSimulate)
        lifecycle.confirmClose()
        assertEquals(DesktopWindowState.CLOSING, lifecycle.state)
        lifecycle.onEvent(DesktopWindowEvent.CLOSED)
        assertEquals(DesktopWindowState.CLOSED, lifecycle.state)
        // Events after close are ignored.
        assertEquals(
            LifecycleEffects(),
            lifecycle.onEvent(DesktopWindowEvent.FOCUS_GAINED),
        )
    }

    @Test
    public fun fullscreenRestoresPriorState() {
        val lifecycle = DesktopWindowLifecycle()
        lifecycle.onEvent(DesktopWindowEvent.SHOWN)
        lifecycle.onEvent(DesktopWindowEvent.MAXIMIZED)
        lifecycle.onEvent(DesktopWindowEvent.ENTER_FULLSCREEN)
        assertEquals(DesktopWindowState.FULLSCREEN, lifecycle.state)
        lifecycle.onEvent(DesktopWindowEvent.EXIT_FULLSCREEN)
        assertEquals(DesktopWindowState.MAXIMIZED, lifecycle.state)
    }

    @Test
    public fun closeGuardPromptsOnce() {
        val guard = CloseGuard(hasUnsavedWork = true)
        assertEquals(CloseGuard.Decision.PROMPT, guard.requestClose())
        assertEquals(CloseGuard.Decision.ALREADY_PROMPTING, guard.requestClose())
        guard.cancelPrompt()
        assertTrue(guard.hasUnsavedWork)
        assertEquals(CloseGuard.Decision.PROMPT, guard.requestClose())
        assertTrue(guard.resolvePrompt(save = true))
        assertEquals(CloseGuard.Decision.CLOSE_NOW, guard.requestClose())
    }

    @Test
    public fun resizeCoalescerEmitsLatestOncePerInterval() {
        val coalescer = ResizeCoalescer(intervalMillis = 50L)
        coalescer.onResize(800, 600)
        assertEquals(800 to 600, coalescer.poll(nowMillis = 1000L))
        coalescer.onResize(820, 610)
        coalescer.onResize(840, 620)
        coalescer.onResize(860, 630)
        assertNull(coalescer.poll(nowMillis = 1020L))
        assertEquals(860 to 630, coalescer.poll(nowMillis = 1060L))
        assertEquals(2, coalescer.coalescedEvents)
        // Same size never re-emits; tiny sizes clamp to minimum.
        coalescer.onResize(860, 630)
        assertNull(coalescer.poll(nowMillis = 2000L, force = true))
        coalescer.onResize(10, 10)
        assertEquals(320 to 240, coalescer.poll(nowMillis = 3000L, force = true))
        assertEquals(
            1280 to 720,
            coalescer.aspectLocked(1600, 720, aspectWidth = 16, aspectHeight = 9),
        )
    }

    @Test
    public fun restoreGeometryValidatedAgainstMonitors() {
        val monitors =
            listOf(
                MonitorModel(
                    id = "main",
                    widthPixels = 1920,
                    heightPixels = 1080,
                    isPrimary = true,
                ),
                MonitorModel(
                    id = "side",
                    widthPixels = 2560,
                    heightPixels = 1440,
                    xOffsetPixels = 1920,
                ),
            )
        // Saved on a monitor that no longer exists, off-screen.
        val orphan =
            SavedWindowGeometry(x = 9000, y = 9000, width = 1280, height = 720, monitorId = "gone")
        val fixed = WindowRestoreValidator.validate(orphan, monitors)
        assertTrue(WindowRestoreValidator.isVisible(fixed, monitors))
        assertEquals("main", fixed.monitorId)
        // Saved on the side monitor stays there.
        val side =
            SavedWindowGeometry(x = 2100, y = 100, width = 1280, height = 720, monitorId = "side")
        val kept = WindowRestoreValidator.validate(side, monitors)
        assertEquals(2100, kept.x)
        assertEquals("side", kept.monitorId)
        // Encode/decode round trip + corrupt input.
        assertEquals(side, SavedWindowGeometry.decode(side.encode()))
        assertNull(SavedWindowGeometry.decode("banana"))
        assertNull(SavedWindowGeometry.decode("1,2,0,0"))
    }

    @Test
    public fun clockJumpGuardClampsSleepAndBackwardsClock() {
        val guard = ClockJumpGuard(maxDeltaSeconds = 0.25)
        assertEquals(0.016, guard.clamp(0.016), 0.0001)
        assertEquals(0.25, guard.clamp(3600.0), 0.0001) // slept an hour
        assertEquals(1, guard.jumpsDetected)
        assertTrue(guard.totalSkippedSeconds > 3599.0)
        assertEquals(0.0, guard.clamp(-5.0), 0.0001)
        assertEquals(0.0, guard.clamp(Double.NaN), 0.0001)
    }

    @Test
    public fun dpiSnappingAndFullscreenGeometry() {
        assertEquals(1.25f, DpiChangePolicy.snapScale(1.3f))
        assertEquals(2f, DpiChangePolicy.snapScale(1.9f))
        assertEquals(1600 to 900, DpiChangePolicy.physicalSize(1280, 720, 1.25f))
        assertTrue(DpiChangePolicy.needsAssetRebuild(1f, 2f))
        assertFalse(DpiChangePolicy.needsAssetRebuild(1.24f, 1.26f))

        val transition = FullscreenTransition()
        val windowed = SavedWindowGeometry(100, 80, 1280, 720)
        val monitor =
            MonitorModel(id = "main", widthPixels = 1920, heightPixels = 1080, isPrimary = true)
        val full = transition.enter(windowed, monitor)
        assertEquals(1920, full.width)
        assertTrue(transition.isFullscreen)
        assertEquals(windowed, transition.exit())
        assertNull(transition.exit())
    }

    @Test
    public fun inputStateWheelAndNewKeys() {
        val input = InputState()
        input.addWheelDelta(1.0)
        input.addWheelDelta(0.5)
        assertEquals(1.5, input.consumeWheelDelta(), 0.0001)
        assertEquals(0.0, input.consumeWheelDelta(), 0.0001)
        input.keyPressed(Key.R)
        assertTrue(input.isDown(Key.R))
        input.clear()
        assertFalse(input.isDown(Key.R))
        assertEquals(Key.ENTER, KeyMapping.fromKeyCode(java.awt.event.KeyEvent.VK_ENTER))
        assertEquals(Key.DIGIT_1, KeyMapping.fromKeyCode(java.awt.event.KeyEvent.VK_1))
    }
}

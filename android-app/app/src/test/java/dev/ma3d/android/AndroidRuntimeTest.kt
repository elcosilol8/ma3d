package dev.ma3d.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

public class AndroidRuntimeTest {
    private fun resumedWithSurface(): AndroidRuntime {
        val runtime = AndroidRuntime()
        runtime.onStart()
        runtime.onResume()
        runtime.onSurfaceCreated(1920, 1080)
        runtime.onSurfaceChanged(1, 1920, 1080)
        return runtime
    }

    @Test
    public fun rendersOnlyWhenResumedWithSurface() {
        val runtime = AndroidRuntime()
        assertFalse(runtime.canRender)
        assertEquals(-1, runtime.onFrame(0L))
        runtime.onStart()
        runtime.onSurfaceCreated(800, 600)
        assertFalse(runtime.canRender)
        runtime.onResume()
        assertTrue(runtime.canRender)
        assertEquals(0, runtime.onFrame(1_000_000L))
        assertEquals(1, runtime.onFrame(1_000_000L + FrameClock.DEFAULT_STEP_NANOS))
        runtime.onFrameRendered()
        assertEquals(1L, runtime.renderedFrames)
        assertTrue(runtime.isLandscape())
        assertEquals(800f / 600f, runtime.aspectRatio(), 0.001f)
    }

    @Test
    public fun pauseStopsRenderingAndClearsInput() {
        val runtime = resumedWithSurface()
        runtime.gestures.onPointerEvent(
            PointerEvent(0, PointerPhase.DOWN, Vec2(10f, 10f), 0L),
        )
        runtime.gamepad.setButton(GamepadButton.A, down = true)
        runtime.onPause()
        assertFalse(runtime.canRender)
        assertEquals(-1, runtime.onFrame(5_000_000_000L))
        assertFalse(runtime.gestures.isTouching)
        assertFalse(runtime.gamepad.isPressed(GamepadButton.A))
        // Resume after a long background: no catch-up burst.
        runtime.onResume()
        assertEquals(0, runtime.onFrame(60_000_000_000L))
        assertEquals(1, runtime.onFrame(60_000_000_000L + FrameClock.DEFAULT_STEP_NANOS))
    }

    @Test
    public fun surfaceDestroyedWhileResumed() {
        val runtime = resumedWithSurface()
        runtime.onSurfaceDestroyed()
        assertFalse(runtime.canRender)
        assertEquals(SurfaceState.DESTROYED, runtime.surface)
        assertEquals(0, runtime.surfaceWidth)
        // Rotation recreates the surface at the new size.
        runtime.onSurfaceCreated(1080, 1920)
        runtime.onSurfaceChanged(1, 1080, 1920)
        assertTrue(runtime.canRender)
        assertFalse(runtime.isLandscape())
    }

    @Test
    public fun focusLossClearsStuckInput() {
        val runtime = resumedWithSurface()
        runtime.onWindowFocusChanged(true)
        assertTrue(runtime.hasWindowFocus)
        runtime.gestures.onPointerEvent(
            PointerEvent(0, PointerPhase.DOWN, Vec2(10f, 10f), 0L),
        )
        runtime.onWindowFocusChanged(false)
        assertFalse(runtime.gestures.isTouching)
    }

    @Test
    public fun destroyIsTerminal() {
        val runtime = resumedWithSurface()
        runtime.onDestroy()
        assertTrue(runtime.isDestroyed)
        assertFalse(runtime.canRender)
        runtime.onResume()
        assertEquals(LifecycleState.DESTROYED, runtime.lifecycle)
        assertEquals(-1, runtime.onFrame(0L))
    }

    @Test
    public fun displayPolicyDecisions() {
        assertEquals(
            DisplayPolicy.ImmersiveMode.STICKY,
            DisplayPolicy.immersiveMode(hasWindowFocus = true),
        )
        assertEquals(
            DisplayPolicy.ImmersiveMode.NONE,
            DisplayPolicy.immersiveMode(hasWindowFocus = false),
        )
        assertEquals(
            DisplayPolicy.ImmersiveMode.NONE,
            DisplayPolicy.immersiveMode(hasWindowFocus = true, isGame = false),
        )
        assertTrue(DisplayPolicy.usesInsetsController(30))
        assertFalse(DisplayPolicy.usesInsetsController(29))
        // Prefer an exact multiple of the simulation rate.
        assertEquals(
            60f,
            DisplayPolicy.preferredRefreshRate(listOf(60f, 90f, 120f)),
            0.001f,
        )
        assertEquals(
            120f,
            DisplayPolicy.preferredRefreshRate(listOf(90f, 120f)),
            0.001f,
        )
        assertEquals(90f, DisplayPolicy.preferredRefreshRate(listOf(90f)), 0.001f)
        assertEquals(60f, DisplayPolicy.preferredRefreshRate(emptyList()), 0.001f)
        // Render scale caps pixel count, never upscales.
        assertEquals(1f, DisplayPolicy.renderScale(1920, 1080), 0.001f)
        val scale = DisplayPolicy.renderScale(3840, 2160)
        assertTrue(scale < 1f)
        val (width, height) = DisplayPolicy.scaledSize(3840, 2160)
        assertTrue(width.toLong() * height.toLong() <= DisplayPolicy.DEFAULT_MAX_PIXELS + 100_000L)
    }
}

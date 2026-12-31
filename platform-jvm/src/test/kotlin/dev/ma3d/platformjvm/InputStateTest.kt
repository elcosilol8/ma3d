package dev.ma3d.platformjvm

import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.FreeCamera
import java.awt.GraphicsEnvironment
import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InputStateTest {
    @Test fun `key press release and axes`() {
        val input = InputState()
        assertEquals(0f, input.axisForward())
        input.keyPressed(Key.W)
        input.keyPressed(Key.D)
        assertTrue(input.isDown(Key.W))
        assertEquals(1f, input.axisForward())
        assertEquals(1f, input.axisRight())
        // Opposing keys cancel.
        input.keyPressed(Key.S)
        assertEquals(0f, input.axisForward())
        input.keyReleased(Key.W)
        input.keyReleased(Key.S)
        assertEquals(0f, input.axisForward())
        assertEquals(setOf(Key.D), input.downKeys)

        input.keyPressed(Key.SPACE)
        assertEquals(1f, input.axisUp())
        input.keyReleased(Key.SPACE)
        input.keyPressed(Key.SHIFT)
        assertEquals(-1f, input.axisUp())

        input.clear()
        assertTrue(input.downKeys.isEmpty())
        assertEquals(0f, input.axisRight())
    }

    @Test fun `arrow keys mirror wasd`() {
        val input = InputState()
        input.keyPressed(Key.UP)
        input.keyPressed(Key.LEFT)
        assertEquals(1f, input.axisForward())
        assertEquals(-1f, input.axisRight())
    }

    @Test fun `mouse delta accumulates and consume resets`() {
        val input = InputState()
        assertEquals(MouseDelta.ZERO, input.consumeMouseDelta())
        input.addMouseDelta(10, -4)
        input.addMouseDelta(5, 6)
        assertEquals(MouseDelta(15, 2), input.consumeMouseDelta())
        assertEquals(MouseDelta.ZERO, input.consumeMouseDelta())

        input.mouseButtonPressed(1)
        assertTrue(input.isMouseButtonDown(1))
        input.mouseButtonReleased(1)
        assertTrue(!input.isMouseButtonDown(1))
    }

    @Test fun `awt key codes map to logical keys`() {
        assertEquals(Key.W, KeyMapping.fromKeyCode(KeyEvent.VK_W))
        assertEquals(Key.A, KeyMapping.fromKeyCode(KeyEvent.VK_A))
        assertEquals(Key.S, KeyMapping.fromKeyCode(KeyEvent.VK_S))
        assertEquals(Key.D, KeyMapping.fromKeyCode(KeyEvent.VK_D))
        assertEquals(Key.Q, KeyMapping.fromKeyCode(KeyEvent.VK_Q))
        assertEquals(Key.E, KeyMapping.fromKeyCode(KeyEvent.VK_E))
        assertEquals(Key.UP, KeyMapping.fromKeyCode(KeyEvent.VK_UP))
        assertEquals(Key.DOWN, KeyMapping.fromKeyCode(KeyEvent.VK_DOWN))
        assertEquals(Key.LEFT, KeyMapping.fromKeyCode(KeyEvent.VK_LEFT))
        assertEquals(Key.RIGHT, KeyMapping.fromKeyCode(KeyEvent.VK_RIGHT))
        assertEquals(Key.SPACE, KeyMapping.fromKeyCode(KeyEvent.VK_SPACE))
        assertEquals(Key.SHIFT, KeyMapping.fromKeyCode(KeyEvent.VK_SHIFT))
        assertEquals(Key.ESCAPE, KeyMapping.fromKeyCode(KeyEvent.VK_ESCAPE))
        assertNull(KeyMapping.fromKeyCode(KeyEvent.VK_F1))
        assertNull(KeyMapping.fromKeyCode(KeyEvent.VK_Z))
    }

    @Test fun `applying input moves and rotates camera without a window`() {
        val input = InputState()
        val camera = FreeCamera(position = Vec3(0f, 1f, 5f))
        input.keyPressed(Key.W)
        applyInputToCamera(input, camera, deltaSeconds = 0.5f, moveSpeed = 4f)
        // 0.5s at 4 units/s straight forward (-Z).
        assertEquals(Vec3(0f, 1f, 3f), camera.position)

        input.keyReleased(Key.W)
        input.addMouseDelta(100, 0)
        val yawBefore = camera.yawRadians
        applyInputToCamera(input, camera, deltaSeconds = 0.016f)
        // Mouse right turns right, which is negative yaw in FreeCamera convention.
        assertTrue(camera.yawRadians < yawBefore)
        assertTrue(camera.forward().x > 0f)
        // Delta was consumed: applying again does not rotate further.
        val yawAfter = camera.yawRadians
        applyInputToCamera(input, camera, deltaSeconds = 0.016f)
        assertEquals(yawAfter, camera.yawRadians)
    }

    @Test fun `window open is headless safe`() {
        // Loading the classes and checking the display must never throw, and in a
        // headless JVM open() returns null instead of trying to create a JFrame.
        assertEquals(!GraphicsEnvironment.isHeadless(), Display.isAvailable())
        if (GraphicsEnvironment.isHeadless()) {
            assertNull(SwingWindow.open("test", 64, 48))
        }
    }

    @Test fun `framebuffer converts to buffered image headless`() {
        val framebuffer = dev.ma3d.renderpbr.Framebuffer(4, 3)
        framebuffer.clear(Vec3(1f, 0f, 0f))
        val image = framebuffer.toBufferedImage()
        assertEquals(4, image.width)
        assertEquals(3, image.height)
        val rgb = image.getRGB(0, 0)
        val red = (rgb shr 16) and 0xFF
        val green = (rgb shr 8) and 0xFF
        assertTrue(red > 200 && green < 60, "rgb=$rgb")
    }
}

package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class FramebufferTest {
    @Test fun `set get and clear pixels`() {
        val framebuffer = Framebuffer(4, 3)
        framebuffer.setPixel(1, 2, Vec3(0.25f, 0.5f, 2f))
        assertEquals(Vec3(0.25f, 0.5f, 2f), framebuffer.pixel(1, 2))
        assertEquals(Vec3.ZERO, framebuffer.pixel(0, 0))
        framebuffer.clear(Vec3(1f, 1f, 1f))
        assertEquals(Vec3.ONE, framebuffer.pixel(3, 2))
        assertEquals(1f, framebuffer.meanLuminance(), 1e-6f)
        assertTrue(framebuffer.allFinite())
    }

    @Test fun `out of bounds pixel access fails`() {
        val framebuffer = Framebuffer(2, 2)
        assertFailsWith<IllegalArgumentException> { framebuffer.pixel(2, 0) }
        assertFailsWith<IllegalArgumentException> { framebuffer.setPixel(0, -1, Vec3.ZERO) }
        assertFailsWith<IllegalArgumentException> { Framebuffer(0, 2) }
    }

    @Test fun `hash is stable for identical content and changes with pixels`() {
        val first = Framebuffer(3, 2).apply { clear(Vec3(0.1f, 0.2f, 0.3f)) }
        val second = Framebuffer(3, 2).apply { clear(Vec3(0.1f, 0.2f, 0.3f)) }
        assertEquals(first.hashHex(), second.hashHex())
        second.setPixel(0, 0, Vec3(0.9f, 0.2f, 0.3f))
        assertNotEquals(first.hashHex(), second.hashHex())
    }

    @Test fun `ldr bytes apply tonemap and srgb encoding`() {
        val framebuffer = Framebuffer(2, 1)
        framebuffer.setPixel(0, 0, Vec3.ZERO)
        framebuffer.setPixel(1, 0, Vec3(100f, 100f, 100f))
        val bytes = framebuffer.toLdrRgbBytes()
        assertEquals(6, bytes.size)
        assertEquals(0, bytes[0].toInt() and 0xFF)
        // Very bright HDR saturates near white after ACES + sRGB, never wraps.
        assertTrue((bytes[3].toInt() and 0xFF) >= 250)
    }

    @Test fun `ppm and png writing produce valid files`() {
        val directory = Files.createTempDirectory("ma3d-framebuffer-test").toFile()
        try {
            val framebuffer = Framebuffer(8, 6).apply { clear(Vec3(0.4f, 0.2f, 0.1f)) }
            val ppm = directory.resolve("frame.ppm")
            framebuffer.writePpm(ppm)
            val ppmBytes = ppm.readBytes()
            val header = "P6\n8 6\n255\n".encodeToByteArray()
            assertEquals(header.size + 8 * 6 * 3, ppmBytes.size)
            assertTrue(ppmBytes.copyOf(header.size).contentEquals(header))

            val png = directory.resolve("frame.png")
            framebuffer.writePng(png)
            val pngBytes = png.readBytes()
            assertTrue(pngBytes.size > 8)
            // PNG magic number.
            assertEquals(0x89.toByte(), pngBytes[0])
            assertEquals('P'.code.toByte(), pngBytes[1])
            assertEquals('N'.code.toByte(), pngBytes[2])
            assertEquals('G'.code.toByte(), pngBytes[3])
        } finally {
            directory.deleteRecursively()
        }
    }
}

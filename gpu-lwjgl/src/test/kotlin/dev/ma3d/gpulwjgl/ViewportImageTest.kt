package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import dev.ma3d.renderpbr.ScissorRect
import dev.ma3d.renderpbr.Viewport
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ViewportImageTest {
    @Test
    public fun glViewportFlipsY() {
        val viewport = Viewport(10f, 20f, 800f, 600f)
        val gl = ViewportMath.toGlViewport(viewport, framebufferHeight = 720)
        assertEquals(GlViewportRect(10, 100, 800, 600), gl)
        // Full-screen viewport maps to origin 0.
        val full = ViewportMath.toGlViewport(ViewportMath.fullViewport(1280, 720), 720)
        assertEquals(GlViewportRect(0, 0, 1280, 720), full)
    }

    @Test
    public fun glScissorFlipsY() {
        val scissor = ScissorRect(5, 15, 100, 50)
        assertEquals(GlViewportRect(5, 720 - 15 - 50, 100, 50), ViewportMath.toGlScissor(scissor, 720))
    }

    @Test
    public fun vulkanViewportUsesNegativeHeight() {
        val vk = ViewportMath.vulkanViewport(Viewport(0f, 0f, 800f, 600f))
        assertEquals(600f, vk.y)
        assertEquals(-600f, vk.height)
        assertEquals(800f, vk.width)
    }

    @Test
    public fun letterboxCenters() {
        val (viewport, scissor) = ViewportMath.letterbox(1920, 1080, 4f / 3f)
        assertEquals(1440f, viewport.width, 0.01f)
        assertEquals(1080f, viewport.height, 0.01f)
        assertEquals(240f, viewport.x, 0.01f)
        assertEquals(0f, viewport.y, 0.01f)
        assertEquals(1440, scissor.width)
        val (wide, _) = ViewportMath.letterbox(800, 1200, 16f / 9f)
        assertEquals(800f, wide.width, 0.01f)
        assertEquals(450f, wide.height, 0.01f)
    }

    @Test
    public fun clampScissor() {
        assertEquals(
            ScissorRect(0, 0, 100, 100),
            ViewportMath.clampScissor(ScissorRect(0, 0, 500, 500), 100, 100),
        )
        assertNull(ViewportMath.clampScissor(ScissorRect(200, 0, 10, 10), 100, 100))
        assertNull(ViewportMath.clampScissor(ScissorRect(0, 0, 10, 10), 0, 100))
    }

    @Test
    public fun ndcPixelRoundTrip() {
        val viewport = Viewport(100f, 50f, 800f, 600f)
        val ndc = Vec3(0.25f, -0.5f, 0.3f)
        val pixel = ViewportMath.ndcToPixel(ndc, viewport)
        val back = ViewportMath.pixelToNdc(pixel.x, pixel.y, pixel.z, viewport)
        assertEquals(ndc.x, back.x, 0.0001f)
        assertEquals(ndc.y, back.y, 0.0001f)
        // NDC top-left (-1, 1) is the viewport's top-left pixel.
        val topLeft = ViewportMath.ndcToPixel(Vec3(-1f, 1f, 0f), viewport)
        assertEquals(100f, topLeft.x, 0.001f)
        assertEquals(50f, topLeft.y, 0.001f)
    }

    @Test
    public fun projectToPixel() {
        val camera = PbrCamera(position = Vec3(0f, 0f, 5f), target = Vec3.ZERO)
        val vp = camera.viewProjection(16f / 9f)
        val viewport = ViewportMath.fullViewport(1600, 900)
        val center = ViewportMath.projectToPixel(Vec3.ZERO, vp, viewport)
        assertNotNull(center)
        assertEquals(800f, center.x, 1f)
        assertEquals(450f, center.y, 1f)
        // Behind the camera projects to null, not a mirrored marker.
        assertNull(ViewportMath.projectToPixel(Vec3(0f, 0f, 10f), vp, viewport))
    }

    @Test
    public fun fovConversionsRoundTrip() {
        val vertical = (60.0 * PI / 180.0).toFloat()
        val horizontal = ViewportMath.horizontalFov(vertical, 16f / 9f)
        assertTrue(horizontal > vertical)
        val back = ViewportMath.verticalFovForHorizontal(horizontal, 16f / 9f)
        assertEquals(vertical, back, 0.0001f)
    }

    @Test
    public fun depthDistribution() {
        val near = 0.1f
        val far = 100f
        assertEquals(0f, ViewportMath.windowDepth(near, near, far), 0.0001f)
        assertEquals(1f, ViewportMath.windowDepth(far, near, far), 0.0001f)
        // Half the depth precision is spent very close to the camera.
        assertTrue(ViewportMath.windowDepth(1f, near, far) > 0.9f)
        val distance = 7.5f
        val roundTrip =
            ViewportMath.viewDistanceFromWindowDepth(
                ViewportMath.windowDepth(distance, near, far),
                near,
                far,
            )
        assertEquals(distance, roundTrip, 0.01f)
    }

    @Test
    public fun mouseAndContentScale() {
        val ndc = ViewportMath.mouseToNdc(400.0, 150.0, 800, 600)
        assertEquals(0f, ndc.x, 0.001f)
        assertEquals(0.5f, ndc.y, 0.001f)
        val scale = ViewportMath.contentScale(800, 600, 1600, 1200)
        assertEquals(2f, scale.x, 0.001f)
        assertEquals(2f, scale.y, 0.001f)
        assertEquals(1f, ViewportMath.aspect(800, 0), 0.001f)
    }

    @Test
    public fun imageBasicsAndFlip() {
        val image = RgbaImage.solid(4, 2, Color.RED)
        assertEquals(1f, image.pixel(0, 0).r, 0.01f)
        image.setPixel(1, 0, Color.GREEN)
        val flipped = image.flippedVertically()
        assertEquals(1f, flipped.pixel(1, 1).g, 0.01f)
        assertEquals(0f, flipped.pixel(1, 0).g, 0.01f)
        val fromGl = RgbaImage.fromGlReadback(4, 2, image.pixels)
        assertEquals(image.flippedVertically(), fromGl)
        assertTrue(image.fractionDifferentFrom(Color.RED) > 0f)
        assertEquals(0f, RgbaImage.solid(2, 2, Color.BLUE).fractionDifferentFrom(Color.BLUE))
        val bounds = image.contentBounds(Color.RED)
        assertNotNull(bounds)
        assertEquals(1, bounds[0])
        assertEquals(1, bounds[2])
    }

    @Test
    public fun pngEncodingIsDeterministicAndValid() {
        val image = RgbaImage.checkerboard(size = 64, cells = 8)
        val png = image.toPngBytes()
        assertEquals(png.toList(), image.toPngBytes().toList())
        // PNG signature + IHDR dimensions.
        assertEquals(0x89.toByte(), png[0])
        assertEquals('P'.code.toByte(), png[1])
        assertEquals('N'.code.toByte(), png[2])
        assertEquals('G'.code.toByte(), png[3])
        val width =
            ((png[16].toInt() and 0xFF) shl 24) or ((png[17].toInt() and 0xFF) shl 16) or
                ((png[18].toInt() and 0xFF) shl 8) or (png[19].toInt() and 0xFF)
        assertEquals(64, width)
        assertTrue(png.size < image.pixels.size, "checkerboard should compress")
        val ppm = image.toPpmBytes()
        assertEquals("P6\n64 64\n255\n", String(ppm.copyOf(13), Charsets.US_ASCII))
    }

    @Test
    public fun imageDiffMetrics() {
        val a = RgbaImage.solid(8, 8, Color(0.5f, 0.5f, 0.5f))
        val same = diffImages(a, a)
        assertEquals(0, same.differingPixels)
        assertEquals(Double.POSITIVE_INFINITY, same.psnrDb)
        val b = RgbaImage.solid(8, 8, Color.WHITE)
        val diff = diffImages(a, b)
        assertEquals(64, diff.differingPixels)
        assertTrue(diff.meanAbsoluteError > 90.0)
        assertTrue(diff.withinTolerance(1f, 255))
        assertTrue(!diff.withinTolerance(0.1f, 255))
    }

    @Test
    public fun colorTransferRoundTrip() {
        for (value in listOf(0f, 0.01f, 0.18f, 0.5f, 1f)) {
            val roundTrip = ColorTransfer.srgbToLinear(ColorTransfer.linearToSrgb(value))
            assertEquals(value, roundTrip, 0.001f)
        }
        assertEquals(0f, ColorTransfer.acesToneMap(0f), 0.001f)
        assertTrue(ColorTransfer.acesToneMap(10f) <= 1f)
        assertTrue(ColorTransfer.acesToneMap(1f) in 0.5f..0.9f)
        assertEquals(0.2126f, ColorTransfer.luminance(Color.RED), 0.0001f)
    }

    @Test
    public fun checkerboardPattern() {
        val image = RgbaImage.checkerboard(size = 16, cells = 2)
        assertTrue(image.pixel(0, 0).r > 0.8f)
        assertTrue(image.pixel(8, 0).r < 0.2f)
        assertTrue(image.pixel(8, 8).r > 0.8f)
        assertEquals(image.fingerprint(), RgbaImage.checkerboard(16, 2).fingerprint())
    }

    @Test
    public fun mat4PerspectiveSanityForProjection() {
        // The math module's perspective is GL-style: near -> NDC z -1.
        val projection = Mat4.perspective(1f, 1.5f, 0.1f, 100f)
        val nearPoint = projection.transformPoint(Vec3(0f, 0f, -0.1f))
        assertEquals(-1f, nearPoint.z, 0.001f)
        val farPoint = projection.transformPoint(Vec3(0f, 0f, -100f))
        assertEquals(1f, farPoint.z, 0.001f)
    }
}

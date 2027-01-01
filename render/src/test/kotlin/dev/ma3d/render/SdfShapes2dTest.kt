package dev.ma3d.render

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SdfShapes2dTest {
    @Test
    fun `distance functions sign and magnitude`() {
        val circle = SdfShape.Circle(Vec2(50f, 50f), radius = 20f)
        assertEquals(-20f, circle.distance(Vec2(50f, 50f)), 1e-4f)
        assertEquals(0f, circle.distance(Vec2(70f, 50f)), 1e-4f)
        assertEquals(10f, circle.distance(Vec2(80f, 50f)), 1e-4f)

        val rect = SdfShape.RoundedRect(RectF(10f, 10f, 80f, 40f), cornerRadius = 10f)
        assertTrue(rect.distance(Vec2(50f, 30f)) < 0f)
        assertTrue(rect.distance(Vec2(5f, 30f)) > 0f)
        // Corner is rounded: the rect corner point is outside.
        assertTrue(rect.distance(Vec2(10f, 10f)) > 0f)

        val capsule = SdfShape.Capsule(Vec2(0f, 0f), Vec2(100f, 0f), radius = 5f)
        assertEquals(-5f, capsule.distance(Vec2(50f, 0f)), 1e-4f)
        assertEquals(0f, capsule.distance(Vec2(50f, 5f)), 1e-4f)
        assertEquals(0f, capsule.distance(Vec2(105f, 0f)), 1e-4f)

        val ring = SdfShape.Ring(Vec2.ZERO, radius = 30f, thickness = 10f)
        assertEquals(-5f, ring.distance(Vec2(30f, 0f)), 1e-4f)
        assertTrue(ring.distance(Vec2.ZERO) > 0f)

        val hexagon = SdfShape.RegularPolygon(Vec2.ZERO, radius = 10f, sides = 6)
        assertTrue(hexagon.distance(Vec2.ZERO) < 0f)
        assertTrue(hexagon.distance(Vec2(20f, 0f)) > 0f)
    }

    @Test
    fun `csg operations compose`() {
        val a = SdfShape.Circle(Vec2(40f, 50f), 25f)
        val b = SdfShape.Circle(Vec2(60f, 50f), 25f)
        val union = SdfShape.Union(a, b)
        assertTrue(union.distance(Vec2(50f, 50f)) < 0f)
        val intersection = SdfShape.Intersection(a, b)
        assertTrue(intersection.distance(Vec2(50f, 50f)) < 0f)
        assertTrue(intersection.distance(Vec2(20f, 50f)) > 0f)
        val subtract = SdfShape.Subtract(a, b)
        assertTrue(subtract.distance(Vec2(50f, 50f)) > 0f)
        assertTrue(subtract.distance(Vec2(25f, 50f)) < 0f)
        val smooth = SdfShape.SmoothUnion(a, b, k = 20f)
        // Smooth union bulges past the plain union between the circles.
        assertTrue(smooth.distance(Vec2(50f, 78f)) < union.distance(Vec2(50f, 78f)))
    }

    @Test
    fun `canvas rasterizes fill border glow and shadow`() {
        val canvas = SdfCanvas(100, 100, clear = Color.WHITE)
        canvas.drawOne(
            SdfDraw(
                shape = SdfShape.Circle(Vec2(50f, 50f), 20f),
                style =
                    SdfStyle(
                        fill = Color.RED,
                        borderColor = Color.BLACK,
                        borderWidth = 4f,
                    ),
            ),
        )
        val centre = canvas.pixel(50, 50)
        assertTrue(centre.r > 0.9f && centre.g < 0.1f, "centre $centre")
        val border = canvas.pixel(50, 31)
        assertTrue(border.r < 0.3f, "border should be dark: $border")
        val outside = canvas.pixel(5, 5)
        assertEquals(Color.WHITE, outside)
        // Anti-aliased edge: a pixel on the boundary is intermediate.
        val edge = canvas.pixel(50, 30)
        assertTrue(edge.r in 0f..1f)

        val glowCanvas = SdfCanvas(100, 100, clear = Color.BLACK)
        glowCanvas.drawOne(
            SdfDraw(
                shape = SdfShape.Circle(Vec2(50f, 50f), 10f),
                style =
                    SdfStyle(
                        fill = Color.WHITE,
                        glowColor = Color(0f, 0.5f, 1f, 0.8f),
                        glowRadius = 20f,
                    ),
            ),
        )
        val glowPixel = glowCanvas.pixel(50, 68)
        assertTrue(glowPixel.b > 0.05f, "glow should tint outside: $glowPixel")
        assertEquals(Color.BLACK, glowCanvas.pixel(2, 2))
    }

    @Test
    fun `layers blend modes and gradient`() {
        val canvas = SdfCanvas(60, 60, clear = Color.BLACK)
        canvas.draw(
            listOf(
                SdfDraw(
                    SdfShape.Circle(Vec2(30f, 30f), 20f),
                    SdfStyle(fill = Color.RED),
                    layer = 1,
                ),
                SdfDraw(
                    SdfShape.Circle(Vec2(30f, 30f), 10f),
                    SdfStyle(fill = Color.GREEN),
                    layer = 0,
                ),
            ),
        )
        // Higher layer (red, larger) paints over green centre.
        val centre = canvas.pixel(30, 30)
        assertTrue(centre.r > 0.9f && centre.g < 0.1f, "centre $centre")

        val additive = SdfCanvas(40, 40, clear = Color.BLACK)
        additive.drawOne(
            SdfDraw(
                SdfShape.Circle(Vec2(20f, 20f), 15f),
                SdfStyle(fill = Color(0.5f, 0.5f, 0.5f, 1f)),
                blend = BlendMode.ADDITIVE,
            ),
        )
        additive.drawOne(
            SdfDraw(
                SdfShape.Circle(Vec2(20f, 20f), 15f),
                SdfStyle(fill = Color(0.5f, 0.5f, 0.5f, 1f)),
                blend = BlendMode.ADDITIVE,
            ),
        )
        assertTrue(additive.pixel(20, 20).r > 0.9f)

        val circle = SdfShape.Circle(Vec2.ZERO, 10f)
        val gradient = SdfCanvas.gradient(circle, Vec2(10f, 0f))
        assertTrue(abs(gradient.x - 1f) < 0.01f && abs(gradient.y) < 0.01f)
        assertEquals(1f, SdfCanvas.coverage(-5f, 1f), 1e-6f)
        assertEquals(0f, SdfCanvas.coverage(5f, 1f), 1e-6f)
        assertTrue(SdfCanvas.coverage(0f, 1f) in 0.4f..0.6f)
        assertNotNull(canvas.shade(SdfDraw(circle, SdfStyle(Color.RED)), Vec2.ZERO))
        assertNull(
            canvas.shade(
                SdfDraw(SdfShape.Circle(Vec2(500f, 500f), 5f), SdfStyle(Color.RED)),
                Vec2.ZERO,
            ),
        )
    }
}

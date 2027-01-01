package dev.ma3d.render

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Signed-distance-field 2D shapes: resolution-independent UI/gameplay
 * primitives (rounded rects, circles, capsules, rings, lines) with
 * analytic anti-aliasing, borders, glow and drop shadows.
 *
 * The SDF is the single definition: the CPU rasterizer here is the
 * reference, and the GPU path evaluates the same distance functions in
 * the fragment shader (one quad per shape, no tessellation). Distance
 * is in pixels, negative inside.
 */

/** A 2D shape defined by its signed distance function. */
public sealed interface SdfShape {
    public fun distance(point: Vec2): Float

    /** Axis-aligned bounds the shape can affect (including AA margin). */
    public fun bounds(): RectF

    public data class Circle(
        public val center: Vec2,
        public val radius: Float,
    ) : SdfShape {
        init {
            require(radius > 0f) { "radius must be positive" }
        }

        override fun distance(point: Vec2): Float = (point - center).length() - radius

        override fun bounds(): RectF = RectF(center.x - radius, center.y - radius, radius * 2f, radius * 2f)
    }

    public data class RoundedRect(
        public val rect: RectF,
        public val cornerRadius: Float,
    ) : SdfShape {
        init {
            require(cornerRadius >= 0f) { "cornerRadius must be >= 0" }
        }

        override fun distance(point: Vec2): Float {
            val center = rect.center
            val half = Vec2(rect.width * 0.5f, rect.height * 0.5f)
            val radius = min(cornerRadius, min(half.x, half.y))
            val q =
                Vec2(
                    abs(point.x - center.x) - (half.x - radius),
                    abs(point.y - center.y) - (half.y - radius),
                )
            val outside =
                Vec2(max(q.x, 0f), max(q.y, 0f)).length()
            val inside = min(max(q.x, q.y), 0f)
            return outside + inside - radius
        }

        override fun bounds(): RectF = rect
    }

    /** Thick line segment with round caps. */
    public data class Capsule(
        public val start: Vec2,
        public val end: Vec2,
        public val radius: Float,
    ) : SdfShape {
        init {
            require(radius > 0f) { "radius must be positive" }
        }

        override fun distance(point: Vec2): Float {
            val segment = end - start
            val lengthSq = segment.dot(segment)
            val t =
                if (lengthSq == 0f) {
                    0f
                } else {
                    ((point - start).dot(segment) / lengthSq).coerceIn(0f, 1f)
                }
            val closest = start + segment * t
            return (point - closest).length() - radius
        }

        override fun bounds(): RectF {
            val minX = min(start.x, end.x) - radius
            val minY = min(start.y, end.y) - radius
            val maxX = max(start.x, end.x) + radius
            val maxY = max(start.y, end.y) + radius
            return RectF(minX, minY, maxX - minX, maxY - minY)
        }
    }

    /** Ring (annulus) of [thickness] around [radius]. */
    public data class Ring(
        public val center: Vec2,
        public val radius: Float,
        public val thickness: Float,
    ) : SdfShape {
        init {
            require(radius > 0f && thickness > 0f) { "radius/thickness must be positive" }
        }

        override fun distance(point: Vec2): Float = abs((point - center).length() - radius) - thickness * 0.5f

        override fun bounds(): RectF {
            val outer = radius + thickness * 0.5f
            return RectF(center.x - outer, center.y - outer, outer * 2f, outer * 2f)
        }
    }

    /** Regular polygon (hexagons for strategy grids, badges). */
    public data class RegularPolygon(
        public val center: Vec2,
        public val radius: Float,
        public val sides: Int,
        public val rotation: Float = 0f,
    ) : SdfShape {
        init {
            require(radius > 0f && sides >= 3) { "radius > 0 and sides >= 3 required" }
        }

        override fun distance(point: Vec2): Float {
            // Fold the point into one angular sector, then measure
            // distance to that sector's edge segment.
            val local = point - center
            val angle = kotlin.math.atan2(local.y, local.x) - rotation
            val sector = (2.0 * Math.PI / sides).toFloat()
            val folded = ((angle % sector) + sector) % sector - sector * 0.5f
            val length = local.length()
            val px = kotlin.math.cos(folded) * length
            val py = abs(kotlin.math.sin(folded) * length)
            val apothem = radius * kotlin.math.cos(sector * 0.5f)
            val halfEdge = radius * kotlin.math.sin(sector * 0.5f)
            val edgePoint = Vec2(apothem, min(py, halfEdge))
            val delta = Vec2(px, py) - edgePoint
            val sign = if (px > apothem) 1f else -1f
            return sign * delta.length()
        }

        override fun bounds(): RectF = RectF(center.x - radius, center.y - radius, radius * 2f, radius * 2f)
    }

    /** Union of two shapes (CSG). */
    public data class Union(
        public val a: SdfShape,
        public val b: SdfShape,
    ) : SdfShape {
        override fun distance(point: Vec2): Float = min(a.distance(point), b.distance(point))

        override fun bounds(): RectF = a.bounds().union(b.bounds())
    }

    /** Intersection of two shapes (CSG clipping). */
    public data class Intersection(
        public val a: SdfShape,
        public val b: SdfShape,
    ) : SdfShape {
        override fun distance(point: Vec2): Float = max(a.distance(point), b.distance(point))

        override fun bounds(): RectF = a.bounds().intersection(b.bounds()) ?: RectF.EMPTY
    }

    /** a minus b (holes, cutouts). */
    public data class Subtract(
        public val a: SdfShape,
        public val b: SdfShape,
    ) : SdfShape {
        override fun distance(point: Vec2): Float = max(a.distance(point), -b.distance(point))

        override fun bounds(): RectF = a.bounds()
    }

    /** Smooth union with blend radius [k] (metaballs, gooey UI). */
    public data class SmoothUnion(
        public val a: SdfShape,
        public val b: SdfShape,
        public val k: Float,
    ) : SdfShape {
        init {
            require(k > 0f) { "blend radius must be positive" }
        }

        override fun distance(point: Vec2): Float {
            val da = a.distance(point)
            val db = b.distance(point)
            val h = (0.5f + 0.5f * (db - da) / k).coerceIn(0f, 1f)
            return db * (1f - h) + da * h - k * h * (1f - h)
        }

        override fun bounds(): RectF = a.bounds().union(b.bounds()).inflated(k)
    }
}

/** Fill/border/glow/shadow styling for one SDF shape draw. */
public data class SdfStyle(
    public val fill: Color,
    public val borderColor: Color = Color.TRANSPARENT,
    public val borderWidth: Float = 0f,
    public val glowColor: Color = Color.TRANSPARENT,
    public val glowRadius: Float = 0f,
    public val shadowColor: Color = Color(0f, 0f, 0f, 0.35f),
    public val shadowOffset: Vec2 = Vec2.ZERO,
    public val shadowSoftness: Float = 0f,
    /** Anti-aliasing width in pixels. */
    public val aaWidth: Float = 1f,
) {
    init {
        require(borderWidth >= 0f && glowRadius >= 0f && shadowSoftness >= 0f) {
            "style widths must be >= 0"
        }
        require(aaWidth > 0f) { "aaWidth must be positive" }
    }

    /** How far outside the shape bounds this style can paint. */
    public val paintMargin: Float
        get() =
            max(
                glowRadius,
                max(abs(shadowOffset.x), abs(shadowOffset.y)) + shadowSoftness,
            ) + aaWidth
}

/** One shape + style + layer, the unit the rasterizer consumes. */
public data class SdfDraw(
    public val shape: SdfShape,
    public val style: SdfStyle,
    public val layer: Int = 0,
    public val blend: BlendMode = BlendMode.ALPHA,
)

/**
 * CPU SDF rasterizer over an RGBA float canvas. Shapes paint in layer
 * order; coverage comes from the distance field (smoothstep over the
 * AA width), borders from a second distance band, glow/shadow from
 * falloff outside the shape.
 */
public class SdfCanvas(
    public val width: Int,
    public val height: Int,
    clear: Color = Color.TRANSPARENT,
) {
    init {
        require(width > 0 && height > 0) { "canvas size must be positive" }
    }

    public val pixels: Array<Color> = Array(width * height) { clear }

    public fun pixel(
        x: Int,
        y: Int,
    ): Color {
        require(x in 0 until width && y in 0 until height) { "pixel ($x,$y) outside canvas" }
        return pixels[y * width + x]
    }

    public fun draw(draws: List<SdfDraw>) {
        for (draw in draws.sortedBy { it.layer }) {
            drawOne(draw)
        }
    }

    public fun drawOne(draw: SdfDraw) {
        val bounds = draw.shape.bounds().inflated(draw.style.paintMargin)
        val minX = max(0, bounds.left.toInt())
        val minY = max(0, bounds.top.toInt())
        val maxX = min(width - 1, bounds.right.toInt())
        val maxY = min(height - 1, bounds.bottom.toInt())
        if (maxX < minX || maxY < minY) return
        for (y in minY..maxY) {
            for (x in minX..maxX) {
                val point = Vec2(x + 0.5f, y + 0.5f)
                val color = shade(draw, point) ?: continue
                val index = y * width + x
                pixels[index] = blendOver(pixels[index], color, draw.blend)
            }
        }
    }

    /** Colour one shape contributes at [point], or null for no paint. */
    public fun shade(
        draw: SdfDraw,
        point: Vec2,
    ): Color? {
        val style = draw.style
        val distance = draw.shape.distance(point)
        var result: Color? = null
        // Shadow: shape distance at the offset point, soft falloff.
        if (style.shadowSoftness > 0f || style.shadowOffset != Vec2.ZERO) {
            val shadowDistance = draw.shape.distance(point - style.shadowOffset)
            val shadowCoverage =
                coverage(shadowDistance, max(style.shadowSoftness, style.aaWidth))
            if (shadowCoverage > 0f && style.shadowColor.a > 0f) {
                result =
                    style.shadowColor.copy(a = style.shadowColor.a * shadowCoverage)
            }
        }
        // Glow: exponential falloff outside the shape.
        if (style.glowRadius > 0f && distance > 0f && style.glowColor.a > 0f) {
            val falloff = expFalloff(distance, style.glowRadius)
            if (falloff > 0.001f) {
                val glow = style.glowColor.copy(a = style.glowColor.a * falloff)
                result = if (result == null) glow else blendOver(result, glow, BlendMode.ALPHA)
            }
        }
        // Fill + border from distance bands.
        val fillCoverage = coverage(distance, style.aaWidth)
        if (fillCoverage > 0f) {
            var surface = style.fill
            if (style.borderWidth > 0f && style.borderColor.a > 0f) {
                // Border occupies distance in [-borderWidth, 0].
                val borderT =
                    ((distance + style.borderWidth) / style.aaWidth + 0.5f)
                        .coerceIn(0f, 1f)
                surface = surface.lerp(style.borderColor, borderT)
            }
            val painted = surface.copy(a = surface.a * fillCoverage)
            result = if (result == null) painted else blendOver(result, painted, BlendMode.ALPHA)
        }
        return result
    }

    public fun toRgbaBytes(): ByteArray {
        val bytes = ByteArray(width * height * 4)
        for (index in pixels.indices) {
            val color = pixels[index].clamped()
            bytes[index * 4] = (color.r * 255f).toInt().toByte()
            bytes[index * 4 + 1] = (color.g * 255f).toInt().toByte()
            bytes[index * 4 + 2] = (color.b * 255f).toInt().toByte()
            bytes[index * 4 + 3] = (color.a * 255f).toInt().toByte()
        }
        return bytes
    }

    public companion object {
        /** Coverage from signed distance: 1 inside, 0 outside, AA band. */
        public fun coverage(
            distance: Float,
            aaWidth: Float,
        ): Float {
            val t = (0.5f - distance / aaWidth).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        public fun expFalloff(
            distance: Float,
            radius: Float,
        ): Float {
            if (distance >= radius) return 0f
            val t = 1f - distance / radius
            return t * t
        }

        /** Source-over and friends for premultiplied-style colours. */
        public fun blendOver(
            dst: Color,
            src: Color,
            mode: BlendMode,
        ): Color =
            when (mode) {
                BlendMode.ALPHA -> {
                    val a = src.a + dst.a * (1f - src.a)
                    if (a <= 0f) {
                        Color.TRANSPARENT
                    } else {
                        Color(
                            (src.r * src.a + dst.r * dst.a * (1f - src.a)) / a,
                            (src.g * src.a + dst.g * dst.a * (1f - src.a)) / a,
                            (src.b * src.a + dst.b * dst.a * (1f - src.a)) / a,
                            a,
                        )
                    }
                }
                BlendMode.ADDITIVE ->
                    Color(
                        min(dst.r + src.r * src.a, 1f),
                        min(dst.g + src.g * src.a, 1f),
                        min(dst.b + src.b * src.a, 1f),
                        min(dst.a + src.a, 1f),
                    )
                BlendMode.MULTIPLY ->
                    Color(
                        dst.r * (src.r * src.a + (1f - src.a)),
                        dst.g * (src.g * src.a + (1f - src.a)),
                        dst.b * (src.b * src.a + (1f - src.a)),
                        dst.a,
                    )
                BlendMode.SCREEN ->
                    Color(
                        1f - (1f - dst.r) * (1f - src.r * src.a),
                        1f - (1f - dst.g) * (1f - src.g * src.a),
                        1f - (1f - dst.b) * (1f - src.b * src.a),
                        min(dst.a + src.a, 1f),
                    )
                BlendMode.OPAQUE -> src.copy(a = 1f)
                BlendMode.ERASE -> dst.copy(a = dst.a * (1f - src.a))
            }

        /** Distance gradient (normal) of a shape at [point]. */
        public fun gradient(
            shape: SdfShape,
            point: Vec2,
            epsilon: Float = 0.5f,
        ): Vec2 {
            val dx =
                shape.distance(point + Vec2(epsilon, 0f)) -
                    shape.distance(point - Vec2(epsilon, 0f))
            val dy =
                shape.distance(point + Vec2(0f, epsilon)) -
                    shape.distance(point - Vec2(0f, epsilon))
            val length = sqrt(dx * dx + dy * dy)
            return if (length == 0f) Vec2.ZERO else Vec2(dx / length, dy / length)
        }
    }
}

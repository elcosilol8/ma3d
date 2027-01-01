package dev.ma3d.render

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * CPU software renderer for the 2D pipeline: real pixels, no GPU. It is the
 * reference implementation of sprite/tilemap/text/light semantics — golden
 * tests hash its output, headless tools preview scenes with it, and GPU
 * backends are validated against it. Deterministic: fixed iteration order,
 * no parallelism, float math only in a documented order.
 */

/** RGBA8 CPU texture. Pixels are straight-alpha sRGB bytes. */
public class Texture2d(
    public val width: Int,
    public val height: Int,
    pixels: ByteArray = ByteArray(width * height * 4),
) {
    init {
        require(width > 0 && height > 0) { "texture size must be positive" }
        require(pixels.size == width * height * 4) { "pixel buffer size mismatch" }
    }

    public val pixels: ByteArray = pixels.copyOf()

    public fun setPixel(
        x: Int,
        y: Int,
        color: Color,
    ) {
        require(x in 0 until width && y in 0 until height) { "pixel out of bounds" }
        val i = (y * width + x) * 4
        pixels[i] = toByte(color.r)
        pixels[i + 1] = toByte(color.g)
        pixels[i + 2] = toByte(color.b)
        pixels[i + 3] = toByte(color.a)
    }

    public fun pixel(
        x: Int,
        y: Int,
    ): Color {
        val cx = x.coerceIn(0, width - 1)
        val cy = y.coerceIn(0, height - 1)
        val i = (cy * width + cx) * 4
        return Color(
            (pixels[i].toInt() and 0xFF) / 255f,
            (pixels[i + 1].toInt() and 0xFF) / 255f,
            (pixels[i + 2].toInt() and 0xFF) / 255f,
            (pixels[i + 3].toInt() and 0xFF) / 255f,
        )
    }

    /** Nearest sample at normalized UV (clamp-to-edge). */
    public fun sampleNearest(
        u: Float,
        v: Float,
    ): Color {
        val x = floor(u.coerceIn(0f, 0.99999f) * width).toInt()
        val y = floor(v.coerceIn(0f, 0.99999f) * height).toInt()
        return pixel(x, y)
    }

    /** Bilinear sample at normalized UV (clamp-to-edge). */
    public fun sampleBilinear(
        u: Float,
        v: Float,
    ): Color {
        val fx = (u.coerceIn(0f, 1f) * width - 0.5f).coerceIn(0f, (width - 1).toFloat())
        val fy = (v.coerceIn(0f, 1f) * height - 0.5f).coerceIn(0f, (height - 1).toFloat())
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val tx = fx - x0
        val ty = fy - y0
        val top = pixel(x0, y0).lerp(pixel(x1, y0), tx)
        val bottom = pixel(x0, y1).lerp(pixel(x1, y1), tx)
        return top.lerp(bottom, ty)
    }

    public fun fill(color: Color) {
        for (y in 0 until height) {
            for (x in 0 until width) setPixel(x, y, color)
        }
    }

    /** Box-filter downsample by 2 (mip generation), edge-clamped. */
    public fun downsampleHalf(): Texture2d {
        val w = max(1, width / 2)
        val h = max(1, height / 2)
        val result = Texture2d(w, h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val a = pixel(x * 2, y * 2)
                val b = pixel(min(x * 2 + 1, width - 1), y * 2)
                val c = pixel(x * 2, min(y * 2 + 1, height - 1))
                val d = pixel(min(x * 2 + 1, width - 1), min(y * 2 + 1, height - 1))
                result.setPixel(
                    x,
                    y,
                    Color(
                        (a.r + b.r + c.r + d.r) * 0.25f,
                        (a.g + b.g + c.g + d.g) * 0.25f,
                        (a.b + b.b + c.b + d.b) * 0.25f,
                        (a.a + b.a + c.a + d.a) * 0.25f,
                    ),
                )
            }
        }
        return result
    }

    /** Full mip chain down to 1x1, starting with this texture. */
    public fun mipChain(): List<Texture2d> {
        val chain = mutableListOf(this)
        while (chain.last().width > 1 || chain.last().height > 1) {
            chain.add(chain.last().downsampleHalf())
        }
        return chain
    }

    public fun hashHex(): String {
        var hash = -3750763034362895579L
        for (byte in pixels) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash *= 1099511628211L
        }
        return hash.toULong().toString(16).padStart(16, '0')
    }

    public companion object {
        public fun solid(
            width: Int,
            height: Int,
            color: Color,
        ): Texture2d = Texture2d(width, height).also { it.fill(color) }

        public fun checker(
            width: Int,
            height: Int,
            cell: Int,
            a: Color,
            b: Color,
        ): Texture2d {
            val texture = Texture2d(width, height)
            for (y in 0 until height) {
                for (x in 0 until width) {
                    texture.setPixel(x, y, if ((x / cell + y / cell) % 2 == 0) a else b)
                }
            }
            return texture
        }

        internal fun toByte(value: Float): Byte = (value.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
    }
}

/** Blend equation reference implementation. */
public object Blending {
    public fun blend(
        src: Color,
        dst: Color,
        mode: BlendMode,
    ): Color =
        when (mode) {
            BlendMode.OPAQUE -> Color(src.r, src.g, src.b, 1f)
            BlendMode.ALPHA -> {
                val a = src.a
                Color(
                    src.r * a + dst.r * (1f - a),
                    src.g * a + dst.g * (1f - a),
                    src.b * a + dst.b * (1f - a),
                    a + dst.a * (1f - a),
                )
            }
            BlendMode.ADDITIVE ->
                Color(
                    src.r * src.a + dst.r,
                    src.g * src.a + dst.g,
                    src.b * src.a + dst.b,
                    dst.a,
                )
            BlendMode.MULTIPLY ->
                Color(
                    src.r * dst.r * src.a + dst.r * (1f - src.a),
                    src.g * dst.g * src.a + dst.g * (1f - src.a),
                    src.b * dst.b * src.a + dst.b * (1f - src.a),
                    dst.a,
                )
            BlendMode.SCREEN -> {
                fun channel(
                    s: Float,
                    d: Float,
                ): Float {
                    val screened = 1f - (1f - s) * (1f - d)
                    return screened * src.a + d * (1f - src.a)
                }
                Color(channel(src.r, dst.r), channel(src.g, dst.g), channel(src.b, dst.b), dst.a)
            }
            BlendMode.ERASE -> Color(dst.r, dst.g, dst.b, dst.a * (1f - src.a))
        }
}

/**
 * The software renderer. Holds a framebuffer plus a texture registry;
 * [renderBatch] rasterizes a baked [SpriteBatch] through the camera.
 */
public class SoftwareRenderer2d(
    public val width: Int,
    public val height: Int,
) {
    init {
        require(width > 0 && height > 0) { "framebuffer size must be positive" }
    }

    public val framebuffer: Texture2d = Texture2d(width, height)
    private val textures: HashMap<Int, Texture2d> = hashMapOf()

    init {
        textures[TextureId.WHITE.value] = Texture2d.solid(1, 1, Color.WHITE)
    }

    public fun registerTexture(
        id: TextureId,
        texture: Texture2d,
    ) {
        textures[id.value] = texture
    }

    public fun texture(id: TextureId): Texture2d? = textures[id.value]

    public fun clear(color: Color) {
        framebuffer.fill(color)
    }

    /** Blends one pixel (bounds-checked, no-op outside). */
    public fun plot(
        x: Int,
        y: Int,
        color: Color,
        blend: BlendMode = BlendMode.ALPHA,
    ) {
        if (x !in 0 until width || y !in 0 until height) return
        val dst = framebuffer.pixel(x, y)
        framebuffer.setPixel(x, y, Blending.blend(color, dst, blend).clamped())
    }

    /**
     * Rasterizes a sprite batch. Vertices are world space; [camera] maps
     * them to screen. Triangles are scan-converted with barycentric UV and
     * tint interpolation — exactly what a GPU would do, minus perspective.
     */
    public fun renderBatch(
        batch: SpriteBatch,
        camera: Camera2d,
    ) {
        for (run in batch.runs) {
            val texture = textures[run.texture.value] ?: continue
            var i = run.indexStart
            val end = run.indexStart + run.indexCount
            while (i + 2 < end + 1 && i + 2 < batch.indices.size) {
                val a = batch.vertices[batch.indices[i]]
                val b = batch.vertices[batch.indices[i + 1]]
                val c = batch.vertices[batch.indices[i + 2]]
                rasterizeTriangle(a, b, c, texture, run.blend, run.filter, camera)
                i += 3
            }
        }
    }

    private fun rasterizeTriangle(
        a: SpriteVertex,
        b: SpriteVertex,
        c: SpriteVertex,
        texture: Texture2d,
        blend: BlendMode,
        filter: FilterMode,
        camera: Camera2d,
    ) {
        val pa = camera.worldToScreen(Vec2(a.x, a.y))
        val pb = camera.worldToScreen(Vec2(b.x, b.y))
        val pc = camera.worldToScreen(Vec2(c.x, c.y))
        val minX = max(0, floor(min(pa.x, min(pb.x, pc.x))).toInt())
        val maxX = min(width - 1, ceil(max(pa.x, max(pb.x, pc.x))).toInt())
        val minY = max(0, floor(min(pa.y, min(pb.y, pc.y))).toInt())
        val maxY = min(height - 1, ceil(max(pa.y, max(pb.y, pc.y))).toInt())
        val area = edge(pa, pb, pc)
        if (area == 0f) return
        for (y in minY..maxY) {
            for (x in minX..maxX) {
                val p = Vec2(x + 0.5f, y + 0.5f)
                val w0 = edge(pb, pc, p) / area
                val w1 = edge(pc, pa, p) / area
                val w2 = edge(pa, pb, p) / area
                if (w0 < 0f || w1 < 0f || w2 < 0f) continue
                val u = a.u * w0 + b.u * w1 + c.u * w2
                val v = a.v * w0 + b.v * w1 + c.v * w2
                val texel =
                    if (filter == FilterMode.NEAREST) {
                        texture.sampleNearest(u, v)
                    } else {
                        texture.sampleBilinear(u, v)
                    }
                val tint =
                    Color(
                        a.tint.r * w0 + b.tint.r * w1 + c.tint.r * w2,
                        a.tint.g * w0 + b.tint.g * w1 + c.tint.g * w2,
                        a.tint.b * w0 + b.tint.b * w1 + c.tint.b * w2,
                        a.tint.a * w0 + b.tint.a * w1 + c.tint.a * w2,
                    )
                val src =
                    Color(
                        texel.r * tint.r,
                        texel.g * tint.g,
                        texel.b * tint.b,
                        texel.a * tint.a,
                    )
                if (src.a <= 0f && blend != BlendMode.ERASE) continue
                plot(x, y, src, blend)
            }
        }
    }

    private fun edge(
        a: Vec2,
        b: Vec2,
        p: Vec2,
    ): Float = (p.x - a.x) * (b.y - a.y) - (p.y - a.y) * (b.x - a.x)

    /** Filled rectangle in screen space. */
    public fun fillRect(
        rect: RectF,
        color: Color,
        blend: BlendMode = BlendMode.ALPHA,
    ) {
        val x0 = max(0, floor(rect.left).toInt())
        val x1 = min(width - 1, ceil(rect.right).toInt() - 1)
        val y0 = max(0, floor(rect.top).toInt())
        val y1 = min(height - 1, ceil(rect.bottom).toInt() - 1)
        for (y in y0..y1) {
            for (x in x0..x1) plot(x, y, color, blend)
        }
    }

    /** Bresenham line in screen space. */
    public fun drawLine(
        from: Vec2,
        to: Vec2,
        color: Color,
        blend: BlendMode = BlendMode.ALPHA,
    ) {
        var x0 = from.x.roundToInt()
        var y0 = from.y.roundToInt()
        val x1 = to.x.roundToInt()
        val y1 = to.y.roundToInt()
        val dx = abs(x1 - x0)
        val dy = -abs(y1 - y0)
        val sx = if (x0 < x1) 1 else -1
        val sy = if (y0 < y1) 1 else -1
        var error = dx + dy
        while (true) {
            plot(x0, y0, color, blend)
            if (x0 == x1 && y0 == y1) break
            val e2 = 2 * error
            if (e2 >= dy) {
                error += dy
                x0 += sx
            }
            if (e2 <= dx) {
                error += dx
                y0 += sy
            }
        }
    }

    /** Filled circle in screen space (scanline spans). */
    public fun fillCircle(
        center: Vec2,
        radius: Float,
        color: Color,
        blend: BlendMode = BlendMode.ALPHA,
    ) {
        require(radius >= 0f) { "radius must be >= 0" }
        val y0 = max(0, floor(center.y - radius).toInt())
        val y1 = min(height - 1, ceil(center.y + radius).toInt())
        for (y in y0..y1) {
            val dy = (y + 0.5f) - center.y
            val half = sqrt(max(0f, radius * radius - dy * dy))
            val x0 = max(0, floor(center.x - half).toInt())
            val x1 = min(width - 1, ceil(center.x + half).toInt() - 1)
            for (x in x0..x1) plot(x, y, color, blend)
        }
    }

    /** Filled convex/concave polygon (even-odd scanline) in screen space. */
    public fun fillPolygon(
        points: List<Vec2>,
        color: Color,
        blend: BlendMode = BlendMode.ALPHA,
    ) {
        if (points.size < 3) return
        val minY = max(0, floor(points.minOf { it.y }).toInt())
        val maxY = min(height - 1, ceil(points.maxOf { it.y }).toInt())
        for (y in minY..maxY) {
            val scanY = y + 0.5f
            val crossings = mutableListOf<Float>()
            var j = points.lastIndex
            for (i in points.indices) {
                val pi = points[i]
                val pj = points[j]
                if ((pi.y > scanY) != (pj.y > scanY)) {
                    crossings.add(pi.x + (scanY - pi.y) / (pj.y - pi.y) * (pj.x - pi.x))
                }
                j = i
            }
            crossings.sort()
            var k = 0
            while (k + 1 < crossings.size) {
                val x0 = max(0, floor(crossings[k]).toInt())
                val x1 = min(width - 1, ceil(crossings[k + 1]).toInt() - 1)
                for (x in x0..x1) plot(x, y, color, blend)
                k += 2
            }
        }
    }

    /**
     * Multiplies the framebuffer by a light accumulation buffer sampled in
     * world space through [camera] — the 2D lighting composite.
     */
    public fun applyLighting(
        lights: LightAccumulationBuffer,
        camera: Camera2d,
    ) {
        for (y in 0 until height) {
            for (x in 0 until width) {
                val world = camera.screenToWorld(Vec2(x + 0.5f, y + 0.5f))
                val light = lights.sample(world)
                val dst = framebuffer.pixel(x, y)
                framebuffer.setPixel(
                    x,
                    y,
                    Color(
                        dst.r * light.r,
                        dst.g * light.g,
                        dst.b * light.b,
                        dst.a,
                    ).clamped(),
                )
            }
        }
    }

    /** Additive glow pass: adds a blurred copy of bright pixels. */
    public fun applyBloom(
        threshold: Float,
        strength: Float,
        radius: Int,
    ) {
        require(radius >= 1) { "bloom radius must be >= 1" }
        val bright = Texture2d(width, height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val p = framebuffer.pixel(x, y)
                val luminance = 0.2126f * p.r + 0.7152f * p.g + 0.0722f * p.b
                val scale = if (luminance > threshold) (luminance - threshold) else 0f
                bright.setPixel(x, y, Color(p.r * scale, p.g * scale, p.b * scale, 1f))
            }
        }
        val blurred = boxBlur(bright, radius)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val dst = framebuffer.pixel(x, y)
                val glow = blurred.pixel(x, y)
                framebuffer.setPixel(
                    x,
                    y,
                    Color(
                        dst.r + glow.r * strength,
                        dst.g + glow.g * strength,
                        dst.b + glow.b * strength,
                        dst.a,
                    ).clamped(),
                )
            }
        }
    }

    private fun boxBlur(
        source: Texture2d,
        radius: Int,
    ): Texture2d {
        val horizontal = Texture2d(width, height)
        val window = radius * 2 + 1
        for (y in 0 until height) {
            for (x in 0 until width) {
                var r = 0f
                var g = 0f
                var b = 0f
                for (k in -radius..radius) {
                    val p = source.pixel((x + k).coerceIn(0, width - 1), y)
                    r += p.r
                    g += p.g
                    b += p.b
                }
                horizontal.setPixel(x, y, Color(r / window, g / window, b / window, 1f))
            }
        }
        val vertical = Texture2d(width, height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var r = 0f
                var g = 0f
                var b = 0f
                for (k in -radius..radius) {
                    val p = horizontal.pixel(x, (y + k).coerceIn(0, height - 1))
                    r += p.r
                    g += p.g
                    b += p.b
                }
                vertical.setPixel(x, y, Color(r / window, g / window, b / window, 1f))
            }
        }
        return vertical
    }

    /** Binary PPM (P6) export for eyeballing golden frames. */
    public fun toPpm(): ByteArray {
        val header = "P6\n$width $height\n255\n".encodeToByteArray()
        val body = ByteArray(width * height * 3)
        var i = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val p = framebuffer.pixel(x, y)
                body[i++] = Texture2d.toByte(p.r)
                body[i++] = Texture2d.toByte(p.g)
                body[i++] = Texture2d.toByte(p.b)
            }
        }
        return header + body
    }

    public fun hashHex(): String = framebuffer.hashHex()
}

/** Convenience: renders tilemap + sprites + particles + lights in one call. */
public object Scene2dRenderer {
    public fun render(
        renderer: SoftwareRenderer2d,
        camera: Camera2d,
        clearColor: Color,
        tilemap: Tilemap? = null,
        sprites: List<SpriteDraw> = emptyList(),
        particles: List<ParticleSystem2d> = emptyList(),
        lights: List<Light2d> = emptyList(),
        occluders: List<OccluderSegment> = emptyList(),
        ambient: Color = Color.WHITE,
    ) {
        renderer.clear(clearColor)
        val builder = SpriteBatchBuilder(cullRect = camera.viewRect().inflated(64f))
        tilemap?.emitDraws(camera.viewRect(), camera.position, builder)
        builder.drawAll(sprites)
        for (system in particles) system.emitDraws(builder)
        renderer.renderBatch(builder.build(), camera)
        if (lights.isNotEmpty()) {
            val buffer =
                LightAccumulationBuffer(
                    camera.viewRect(),
                    max(2, renderer.width / 2),
                    max(2, renderer.height / 2),
                )
            buffer.clear(ambient)
            buffer.accumulate(lights, occluders)
            renderer.applyLighting(buffer, camera)
        }
    }
}

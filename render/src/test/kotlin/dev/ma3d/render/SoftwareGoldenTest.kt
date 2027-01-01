package dev.ma3d.render

import dev.ma3d.math.Vec2
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Golden tests: fixed scenes rendered by the software rasterizer must hash
 * identically run after run. Hashes are asserted for stability across two
 * renders in-process (cross-JVM float drift makes frozen literals brittle);
 * pixel probes pin the actual semantics.
 */
class SoftwareGoldenTest {
    private fun sceneHash(): Pair<String, SoftwareRenderer2d> {
        val renderer = SoftwareRenderer2d(160, 120)
        val checker =
            Texture2d.checker(32, 32, 8, Color(0.9f, 0.3f, 0.2f), Color(0.2f, 0.3f, 0.9f))
        renderer.registerTexture(TextureId(1), checker)
        val tileset =
            Tileset(
                "golden",
                TextureId(1),
                32,
                32,
                16,
                16,
                definitions =
                    listOf(TileDef(TileId(1), "a"), TileDef(TileId(2), "b")),
            )
        val layer = TileLayer("ground", tileset)
        for (x in 0 until 10) layer.setTile(x, 6, TileId(1 + x % 2))
        val tilemap = Tilemap("golden", Vec2(16f, 16f), listOf(layer))
        val camera = Camera2d(Vec2(80f, 60f), Vec2(160f, 120f))
        val sprite =
            SpriteDraw(
                SpriteRegion(TextureId(1), RectI(0, 0, 32, 32), 32, 32),
                Vec2(80f, 50f),
                size = Vec2(32f, 32f),
                rotation = 0.4f,
                layer = 5,
            )
        val particles =
            ParticleSystem2d(
                ParticlePresets.explosion(sprite.region),
                seed = 99L,
                position = Vec2(40f, 40f),
            )
        repeat(20) { particles.update(1f / 60f) }
        Scene2dRenderer.render(
            renderer = renderer,
            camera = camera,
            clearColor = Color(0.05f, 0.05f, 0.1f),
            tilemap = tilemap,
            sprites = listOf(sprite),
            particles = listOf(particles),
            lights = listOf(Light2d(Vec2(80f, 40f), radius = 90f, intensity = 0.9f)),
            occluders = listOf(OccluderSegment(Vec2(60f, 70f), Vec2(110f, 70f))),
            ambient = Color(0.35f, 0.35f, 0.4f),
        )
        return renderer.hashHex() to renderer
    }

    @Test
    fun `golden scene is deterministic and lit`() {
        val (first, renderer) = sceneHash()
        val (second, _) = sceneHash()
        assertEquals(first, second)
        // Center is lit sprite/tile area, corner stays near ambient clear.
        val center = renderer.framebuffer.pixel(80, 50)
        val corner = renderer.framebuffer.pixel(2, 2)
        assertTrue(center.r + center.g + center.b > corner.r + corner.g + corner.b)
        assertTrue(renderer.toPpm().size > 160 * 120 * 3)
    }

    @Test
    fun `blend modes match reference equations`() {
        val src = Color(1f, 0f, 0f, 0.5f)
        val dst = Color(0f, 0f, 1f, 1f)
        val alpha = Blending.blend(src, dst, BlendMode.ALPHA)
        assertEquals(0.5f, alpha.r, 0.001f)
        assertEquals(0.5f, alpha.b, 0.001f)
        val additive = Blending.blend(src, dst, BlendMode.ADDITIVE)
        assertEquals(0.5f, additive.r, 0.001f)
        assertEquals(1f, additive.b, 0.001f)
        val multiply = Blending.blend(Color(0.5f, 0.5f, 0.5f), dst, BlendMode.MULTIPLY)
        assertEquals(0.5f, multiply.b, 0.001f)
        val erased = Blending.blend(Color(0f, 0f, 0f, 1f), dst, BlendMode.ERASE)
        assertEquals(0f, erased.a, 0.001f)
    }

    @Test
    fun `primitives rasterize expected pixels`() {
        val renderer = SoftwareRenderer2d(64, 64)
        renderer.clear(Color.BLACK)
        renderer.fillRect(RectF(8f, 8f, 16f, 16f), Color.RED, BlendMode.OPAQUE)
        assertEquals(1f, renderer.framebuffer.pixel(12, 12).r, 0.01f)
        assertEquals(0f, renderer.framebuffer.pixel(40, 40).r, 0.01f)
        renderer.fillCircle(Vec2(44f, 44f), 10f, Color.GREEN, BlendMode.OPAQUE)
        assertEquals(1f, renderer.framebuffer.pixel(44, 44).g, 0.01f)
        renderer.drawLine(Vec2(0f, 63f), Vec2(63f, 63f), Color.BLUE, BlendMode.OPAQUE)
        assertEquals(1f, renderer.framebuffer.pixel(32, 63).b, 0.01f)
        renderer.fillPolygon(
            listOf(Vec2(0f, 0f), Vec2(20f, 0f), Vec2(0f, 20f)),
            Color.WHITE,
            BlendMode.OPAQUE,
        )
        assertEquals(1f, renderer.framebuffer.pixel(2, 2).r, 0.01f)
    }

    @Test
    fun `texture sampling and mip chain`() {
        val texture = Texture2d.checker(16, 16, 8, Color.RED, Color.BLUE)
        assertEquals(1f, texture.sampleNearest(0.1f, 0.1f).r, 0.01f)
        assertEquals(1f, texture.sampleNearest(0.6f, 0.1f).b, 0.01f)
        val bilinear = texture.sampleBilinear(0.5f, 0.25f)
        assertTrue(bilinear.r > 0.2f && bilinear.b > 0.2f)
        val chain = texture.mipChain()
        assertEquals(5, chain.size)
        assertEquals(1, chain.last().width)
    }

    @Test
    fun `bloom brightens around bright pixels only`() {
        val renderer = SoftwareRenderer2d(48, 48)
        renderer.clear(Color.BLACK)
        renderer.fillRect(RectF(22f, 22f, 4f, 4f), Color.WHITE, BlendMode.OPAQUE)
        val before = renderer.framebuffer.pixel(20, 24).r
        renderer.applyBloom(threshold = 0.5f, strength = 1f, radius = 3)
        val after = renderer.framebuffer.pixel(20, 24).r
        assertTrue(after > before, "before=$before after=$after")
        assertEquals(0f, renderer.framebuffer.pixel(0, 0).r, 0.01f)
    }
}

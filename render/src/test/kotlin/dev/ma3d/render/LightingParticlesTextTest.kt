package dev.ma3d.render

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LightingParticlesTextTest {
    private fun region(): SpriteRegion = SpriteRegion(TextureId(1), RectI(0, 0, 16, 16), 64, 64)

    @Test
    fun `falloff curves hit endpoints`() {
        for (falloff in LightFalloff.entries) {
            assertEquals(1f, falloff.evaluate(0f, 100f), 0.001f)
            assertEquals(0f, falloff.evaluate(100f, 100f), 0.001f)
            assertEquals(0f, falloff.evaluate(200f, 100f), 0.001f)
            val mid = falloff.evaluate(50f, 100f)
            assertTrue(mid in 0f..1f, "$falloff mid=$mid")
        }
    }

    @Test
    fun `spot cone attenuates outside angle`() {
        val spot =
            Light2d(
                position = Vec2.ZERO,
                radius = 200f,
                direction = Vec2(1f, 0f),
                coneAngle = 0.5f,
            )
        val ahead = spot.irradianceAt(Vec2(50f, 0f))
        val behind = spot.irradianceAt(Vec2(-50f, 0f))
        assertTrue(ahead > 0f)
        assertEquals(0f, behind)
    }

    @Test
    fun `occluder shadows point behind wall only`() {
        val light = Light2d(Vec2(0f, 0f), radius = 300f)
        val wall = listOf(OccluderSegment(Vec2(50f, -40f), Vec2(50f, 40f)))
        assertEquals(
            0f,
            VisibilityPolygon.shadowFactor(light, wall, Vec2(100f, 0f)),
        )
        assertEquals(
            1f,
            VisibilityPolygon.shadowFactor(light, wall, Vec2(100f, 120f)),
        )
        val half = listOf(OccluderSegment(Vec2(50f, -40f), Vec2(50f, 40f), opacity = 0.5f))
        assertEquals(
            0.5f,
            VisibilityPolygon.shadowFactor(light, half, Vec2(100f, 0f)),
        )
    }

    @Test
    fun `visibility polygon excludes shadowed area`() {
        val light = Light2d(Vec2(0f, 0f), radius = 200f)
        val wall = OccluderSegment.fromRect(RectF(40f, -20f, 20f, 40f))
        val polygon = VisibilityPolygon.compute(light, wall)
        assertTrue(polygon.size > 64)
        assertTrue(VisibilityPolygon.contains(polygon, Vec2(20f, 0f)))
        assertTrue(!VisibilityPolygon.contains(polygon, Vec2(150f, 0f)))
        val volumes = ShadowVolumes.extrude(light, wall)
        assertEquals(wall.size * 6, volumes.size)
    }

    @Test
    fun `light accumulation brightens near light and respects shadow`() {
        val buffer = LightAccumulationBuffer(RectF(-100f, -100f, 200f, 200f), 20, 20)
        buffer.clear(Color(0.1f, 0.1f, 0.1f))
        val light = Light2d(Vec2.ZERO, radius = 80f, intensity = 1f)
        val wall = listOf(OccluderSegment(Vec2(20f, -60f), Vec2(20f, 60f)))
        buffer.accumulate(listOf(light), wall)
        val lit = buffer.sample(Vec2(-10f, 0f))
        val shadowed = buffer.sample(Vec2(60f, 0f))
        assertTrue(lit.r > 0.5f, "lit=$lit")
        assertTrue(shadowed.r < 0.2f, "shadowed=$shadowed")
        assertEquals(buffer.hashHex(), buffer.hashHex())
    }

    @Test
    fun `normal shading peaks facing the light`() {
        val light = Light2d(Vec2(0f, -50f), radius = 200f, height = 0.2f)
        val up = NormalShading.lambert(light, Vec2.ZERO, Vec2(0f, -1f), 0.2f)
        val down = NormalShading.lambert(light, Vec2.ZERO, Vec2(0f, 1f), 0.2f)
        assertTrue(up > down)
        val flat = NormalShading.decodeNormal(0.5f, 0.5f, 1f)
        assertTrue(abs(flat.x) < 0.01f && abs(flat.y) < 0.01f)
        assertTrue(NormalShading.decodeNormalZ(0.5f, 0.5f, 1f) > 0.99f)
    }

    @Test
    fun `particles are deterministic per seed`() {
        fun run(seed: Long): String {
            val system =
                ParticleSystem2d(ParticlePresets.explosion(region()), seed = seed)
            repeat(20) { system.update(1f / 60f) }
            return system.hashHex()
        }
        assertEquals(run(42L), run(42L))
        assertTrue(run(42L) != run(43L))
    }

    @Test
    fun `emitter rate burst lifetime and curves`() {
        val config =
            EmitterConfig(
                region = region(),
                rate = 60f,
                lifetime = FloatRange(0.5f, 0.5f),
                gravity = Vec2.ZERO,
                speed = FloatRange(0f, 0f),
            )
        val system = ParticleSystem2d(config, seed = 7L)
        system.update(0.5f)
        assertEquals(30, system.aliveCount)
        system.emitting = false
        system.update(0.6f)
        assertEquals(0, system.aliveCount)

        assertEquals(1f, LifeCurve.FADE_OUT.evaluate(0f))
        assertEquals(0f, LifeCurve.FADE_OUT.evaluate(1f))
        assertEquals(0.5f, LifeCurve.FADE_OUT.evaluate(0.5f))
        val fire = ColorGradient.FIRE.evaluate(0f)
        assertTrue(fire.r > 0.9f)
    }

    @Test
    fun `particles bounce off solid test and attractors pull`() {
        val config =
            EmitterConfig(
                region = region(),
                rate = 0f,
                burstCount = 1,
                lifetime = FloatRange(5f, 5f),
                speed = FloatRange(100f, 100f),
                direction = 1.5707964f,
                spread = 0f,
                gravity = Vec2.ZERO,
                collideWithTiles = true,
                bounce = 0.5f,
            )
        val system = ParticleSystem2d(config, seed = 3L, position = Vec2(0f, 0f))
        system.solidTest = { point -> point.y > 20f }
        repeat(30) { system.update(1f / 60f) }
        val particle = system.particleAt(0)
        assertTrue(particle.position.y <= 20f)
        assertTrue(particle.velocity.y < 0f, "should bounce up: $particle")

        val pulled =
            ParticleSystem2d(
                config.copy(collideWithTiles = false, speed = FloatRange(0f, 0f)),
                seed = 3L,
            )
        pulled.attractors.add(ParticleAttractor(Vec2(100f, 0f), 500f, 300f))
        repeat(30) { pulled.update(1f / 60f) }
        assertTrue(pulled.particleAt(0).position.x > 0f)
    }

    @Test
    fun `trail strip tapers and ages out`() {
        val trail = Trail2d(lifetime = 0.3f, width = 10f, minDistance = 1f)
        trail.addPoint(Vec2(0f, 0f))
        trail.addPoint(Vec2(20f, 0f))
        trail.addPoint(Vec2(40f, 10f))
        assertEquals(6, trail.stripVertices().size)
        trail.update(0.31f)
        assertEquals(0, trail.pointCount)
        assertTrue(trail.stripVertices().isEmpty())
    }

    @Test
    fun `sdf generation signs inside and outside`() {
        val pixels = ByteArray(16 * 16)
        for (y in 4 until 12) {
            for (x in 4 until 12) pixels[y * 16 + x] = 255.toByte()
        }
        val sdf = SdfField.generate(CoverageMask(16, 16, pixels), spread = 4f, padding = 4)
        assertEquals(24, sdf.width)
        assertTrue(sdf.at(12, 12) > 0.9f, "center=${sdf.at(12, 12)}")
        assertTrue(sdf.at(0, 0) < 0.1f, "corner=${sdf.at(0, 0)}")
        assertTrue(sdf.coverageAt(12, 12, 0.1f) > 0.9f)
        assertTrue(sdf.coverageAt(0, 0, 0.1f) < 0.1f)
    }

    @Test
    fun `text layout wraps aligns and hit tests`() {
        val cache = GlyphCache(BuiltinFont(), DynamicAtlas(256, 256), bakePixelSize = 24)
        val layouter = TextLayouter(cache)
        val single = layouter.layout(listOf(TextSpan("HELLO", TextStyle(fontSize = 16f))))
        assertEquals(5, single.glyphs.size)
        assertEquals(1, single.lines.size)
        assertTrue(single.size.x > 0f)

        val wrapped =
            layouter.layout(
                listOf(TextSpan("HELLO WORLD HELLO WORLD", TextStyle(fontSize = 16f))),
                maxWidth = 90f,
            )
        assertTrue(wrapped.lines.size >= 2, "lines=${wrapped.lines.size}")
        assertTrue(wrapped.lines.all { it.width <= 90f + 0.01f })

        val centered =
            layouter.layout(
                listOf(TextSpan("HI", TextStyle(fontSize = 16f))),
                maxWidth = 200f,
                align = TextAlign.CENTER,
            )
        assertTrue(
            centered.glyphs
                .first()
                .position.x > 50f,
        )

        val caret = single.caretAt(0)
        assertEquals(0, single.hitTest(caret))
        val endCaret = single.caretAt(5)
        assertTrue(endCaret.x > caret.x)

        val builder = SpriteBatchBuilder()
        val emitted = TextRenderer.emit(single, cache, Vec2.ZERO, builder)
        assertEquals(5, emitted)
    }

    @Test
    fun `rich text spans keep styles and newline breaks`() {
        val cache = GlyphCache(BuiltinFont(), DynamicAtlas(256, 256), bakePixelSize = 24)
        val layouter = TextLayouter(cache)
        val layout =
            layouter.layout(
                listOf(
                    TextSpan("AB", TextStyle(fontSize = 16f, color = Color.RED)),
                    TextSpan("\nCD", TextStyle(fontSize = 24f, color = Color.BLUE)),
                ),
            )
        assertEquals(2, layout.lines.size)
        assertEquals(Color.RED, layout.glyphs[0].style.color)
        assertEquals(Color.BLUE, layout.glyphs[2].style.color)
        assertEquals(1, layout.glyphs[2].lineIndex)
    }
}

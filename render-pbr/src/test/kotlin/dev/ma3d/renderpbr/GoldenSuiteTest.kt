package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Golden suite (Phase 3 gate evidence): 60 deterministic generated scenes
 * covering metallic/roughness sweeps, albedo hues, light angles, fog and
 * post settings. Each scene renders twice at 48x27 and must be bit-identical,
 * finite, and inside a sane luminance band. Hashes are compared between the
 * two runs (not pinned across JVM architectures); the showcase scene keeps
 * its pinned tolerance golden in SoftwarePbrRendererTest.
 */
class GoldenSuiteTest {
    private fun sceneFor(index: Int): PbrScene {
        val metallic = (index % 5) / 4f
        val roughness = ((index / 5) % 4) / 3f
        val hue = index / 60f
        val albedo = Color(0.25f + 0.7f * hue, 0.75f - 0.5f * hue, 0.35f + 0.4f * ((index % 7) / 6f))
        val lightAngle = index * 0.11f
        return PbrScene(
            primitives =
                listOf(
                    GroundPlane(
                        y = 0f,
                        material = PbrMaterial(Color(0.5f, 0.5f, 0.52f), metallic = 0f, roughness = 0.9f),
                        checkerScale = 1f,
                    ),
                    Sphere(
                        center = Vec3(-0.8f, 0.7f, -2.5f),
                        radius = 0.7f,
                        material = PbrMaterial(albedo, metallic = metallic, roughness = roughness),
                    ),
                    Sphere(
                        center = Vec3(0.9f, 0.5f, -3.2f),
                        radius = 0.5f,
                        material =
                            PbrMaterial(
                                Color(0.9f, 0.75f, 0.3f),
                                metallic = 1f - metallic,
                                roughness = 1f - roughness,
                            ),
                    ),
                    Box(
                        min = Vec3(0.2f, 0f, -1.8f),
                        max = Vec3(0.9f, 0.6f, -1.1f),
                        material = PbrMaterial(Color(0.3f, 0.4f, 0.8f), metallic = 0.1f, roughness = 0.4f),
                    ),
                ),
            light =
                DirectionalLight(
                    directionToLight = Vec3(kotlin.math.sin(lightAngle), 0.8f, 0.45f),
                    intensity = 2.5f + (index % 3) * 0.5f,
                ),
        )
    }

    @Test fun `sixty golden scenes render deterministically`() {
        val renderer = SoftwarePbrRenderer()
        val camera = FreeCamera(position = Vec3(0f, 1.6f, 1.5f), yawRadians = 0f, pitchRadians = -0.18f)
        var distinct = 0
        val seen = mutableSetOf<String>()
        for (index in 0 until 60) {
            val settings =
                RenderSettings(
                    samplesPerPixel = 1,
                    seed = index.toLong(),
                    fogDensity = if (index % 4 == 0) 0.05f else 0.012f,
                )
            val first = renderer.render(sceneFor(index), camera, 48, 27, settings)
            val second = renderer.render(sceneFor(index), camera, 48, 27, settings)
            assertTrue(first.allFinite(), "scene $index non-finite")
            assertEquals(first.hashHex(), second.hashHex(), "scene $index not deterministic")
            val luma = first.meanLuminance()
            assertTrue(luma in 0.02f..2.5f, "scene $index luminance $luma out of band")
            if (seen.add(first.hashHex())) distinct++
        }
        assertTrue(distinct >= 55, "golden scenes should mostly differ, distinct=$distinct")
    }

    @Test fun `post chain is deterministic and bloom lifts bright areas`() {
        val input = Framebuffer(16, 16)
        input.clear(Vec3(0.2f, 0.2f, 0.2f))
        input.setPixel(8, 8, Vec3(4f, 4f, 4f))
        val settings = PostSettings(vignetteStrength = 0f)
        val a = PostChain.apply(input, settings)
        val b = PostChain.apply(input, settings)
        assertEquals(a.hashHex(), b.hashHex())
        assertTrue(a.pixel(7, 8).x > 0.2f, "bloom should lift neighbors")
        assertTrue(a.allFinite())
        val debug = DebugViews.render(input, DebugView.FALSE_COLOR)
        assertTrue(debug.allFinite())
    }

    @Test fun `particles are deterministic and die out`() {
        fun run(): Pair<String, Int> {
            val system = ParticleSystem(seed = 7L)
            system.emit(Vec3(0f, 2f, 0f), count = 200, speed = 3f, lifeSeconds = 1.5f)
            repeat(240) { system.step(1f / 60f) }
            return system.stateHash() to system.aliveCount
        }
        val first = run()
        val second = run()
        assertEquals(first, second)
        assertEquals(0, first.second)
    }
}

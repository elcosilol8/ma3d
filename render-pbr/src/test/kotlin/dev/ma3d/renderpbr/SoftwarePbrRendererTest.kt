package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SoftwarePbrRendererTest {
    private val renderer = SoftwarePbrRenderer()

    private fun luminance(color: Vec3): Float = 0.2126f * color.x + 0.7152f * color.y + 0.0722f * color.z

    @Test fun `demo scene renders finite non-trivial frame`() {
        val frame =
            renderer.render(
                DemoScenes.materialShowcase(),
                DemoScenes.showcaseCamera(),
                width = 64,
                height = 48,
            )
        assertTrue(frame.allFinite())
        assertTrue(frame.meanLuminance() > 0.05f, "mean=${frame.meanLuminance()}")
        // Top corners are sky: blue channel dominates.
        val sky = frame.pixel(2, 2)
        assertTrue(sky.z > sky.x, "expected blueish sky, got $sky")
        // Center of frame hits scene geometry, not sky.
        assertNotEquals(sky, frame.pixel(32, 24))
    }

    @Test fun `render is deterministic and seed only matters with supersampling`() {
        val scene = DemoScenes.materialShowcase()
        val camera = DemoScenes.showcaseCamera()
        val first = renderer.render(scene, camera, 48, 36, RenderSettings(seed = 7L))
        val second = renderer.render(scene, camera, 48, 36, RenderSettings(seed = 7L))
        assertEquals(first.hashHex(), second.hashHex())
        // One sample per pixel ignores the seed entirely (pixel-center sampling).
        val otherSeed = renderer.render(scene, camera, 48, 36, RenderSettings(seed = 99L))
        assertEquals(first.hashHex(), otherSeed.hashHex())

        val jitteredA =
            renderer.render(
                scene,
                camera,
                48,
                36,
                RenderSettings(samplesPerPixel = 4, seed = 7L),
            )
        val jitteredB =
            renderer.render(
                scene,
                camera,
                48,
                36,
                RenderSettings(samplesPerPixel = 4, seed = 7L),
            )
        val jitteredOtherSeed =
            renderer.render(
                scene,
                camera,
                48,
                36,
                RenderSettings(samplesPerPixel = 4, seed = 8L),
            )
        assertEquals(jitteredA.hashHex(), jitteredB.hashHex())
        assertNotEquals(jitteredA.hashHex(), jitteredOtherSeed.hashHex())
    }

    @Test fun `golden frame statistics match within tolerance`() {
        // Tolerance-based golden (not a pinned hash) so the test survives last-bit
        // differences in transcendental math across JVMs/architectures, while any
        // real shading regression moves these numbers far beyond the tolerance.
        val frame =
            renderer.render(
                DemoScenes.materialShowcase(),
                DemoScenes.showcaseCamera(),
                width = 64,
                height = 48,
            )
        val mean = frame.meanLuminance()
        val center = frame.pixel(32, 24)
        val skyPixel = frame.pixel(2, 2)
        assertTrue(
            abs(mean - GOLDEN_MEAN_LUMINANCE) < 0.01f,
            "mean luminance=$mean center=$center sky=$skyPixel",
        )
        assertTrue(
            abs(center.x - GOLDEN_CENTER.x) < 0.02f &&
                abs(center.y - GOLDEN_CENTER.y) < 0.02f &&
                abs(center.z - GOLDEN_CENTER.z) < 0.02f,
            "center pixel=$center",
        )
        val sky = frame.pixel(2, 2)
        assertTrue(
            abs(sky.x - GOLDEN_SKY.x) < 0.02f &&
                abs(sky.y - GOLDEN_SKY.y) < 0.02f &&
                abs(sky.z - GOLDEN_SKY.z) < 0.02f,
            "sky pixel=$sky",
        )
    }

    @Test fun `raycast shadow darkens ground under a sphere`() {
        val scene =
            PbrScene(
                primitives =
                    listOf(
                        GroundPlane(
                            material = PbrMaterial(albedo = Color.WHITE, roughness = 0.95f),
                        ),
                        Sphere(
                            center = Vec3(0f, 1f, 0f),
                            radius = 0.5f,
                            material = PbrMaterial(albedo = Color(0.5f, 0.5f, 0.5f), roughness = 0.6f),
                        ),
                    ),
                light =
                    DirectionalLight(
                        directionToLight = Vec3(0.5f, 1f, 0f),
                        intensity = 3f,
                    ),
                ambient = HemisphereAmbient(intensity = 0.25f),
            )
        // Shadow of the sphere center lands at x = -0.5 on the ground.
        val shadowed = renderer.shade(scene, Ray(Vec3(-0.5f, 5f, 0f), Vec3(0f, -1f, 0f)))
        val lit = renderer.shade(scene, Ray(Vec3(2.5f, 5f, 0f), Vec3(0f, -1f, 0f)))
        assertTrue(
            luminance(shadowed) < luminance(lit) * 0.6f,
            "shadowed=$shadowed lit=$lit",
        )
        // The isShadowed query agrees with the shaded result.
        val groundHit = scene.closestHit(Ray(Vec3(-0.5f, 5f, 0f), Vec3(0f, -1f, 0f)))
        assertTrue(groundHit != null && renderer.isShadowed(scene, groundHit))
        val litHit = scene.closestHit(Ray(Vec3(2.5f, 5f, 0f), Vec3(0f, -1f, 0f)))
        assertTrue(litHit != null && !renderer.isShadowed(scene, litHit))
    }

    @Test fun `box and sphere intersection basics`() {
        val material = PbrMaterial(albedo = Color.RED, roughness = 0.5f)
        val box = Box.centered(Vec3.ZERO, Vec3(0.5f, 0.5f, 0.5f), material)
        val boxHit = box.intersect(Ray(Vec3(0f, 0f, 3f), Vec3(0f, 0f, -1f)), 0.0001f)
        assertTrue(boxHit != null)
        assertEquals(2.5f, boxHit.t, 1e-6f)
        assertEquals(Vec3(0f, 0f, 1f), boxHit.normal)
        assertEquals(null, box.intersect(Ray(Vec3(2f, 0f, 3f), Vec3(0f, 0f, -1f)), 0.0001f))

        val sphere = Sphere(Vec3.ZERO, 1f, material)
        val sphereHit = sphere.intersect(Ray(Vec3(0f, 0f, 3f), Vec3(0f, 0f, -1f)), 0.0001f)
        assertTrue(sphereHit != null)
        assertEquals(2f, sphereHit.t, 1e-6f)
        assertEquals(Vec3(0f, 0f, 1f), sphereHit.normal)
    }

    @Test fun `camera motion changes the rendered frame`() {
        val scene = DemoScenes.materialShowcase()
        val camera = DemoScenes.showcaseCamera()
        val before = renderer.render(scene, camera, 48, 36)
        camera.moveForward(1.5f)
        camera.look(deltaYaw = 0.15f, deltaPitch = 0f)
        val after = renderer.render(scene, camera, 48, 36)
        assertNotEquals(before.hashHex(), after.hashHex())
    }

    private companion object {
        // Recorded from the verified Phase 1 implementation (64x48 demo frame).
        const val GOLDEN_MEAN_LUMINANCE: Float = 0.48694563f
        val GOLDEN_CENTER: Vec3 = Vec3(0.29116789f, 0.3006655f, 0.32258102f)
        val GOLDEN_SKY: Vec3 = Vec3(0.5339905f, 0.62154746f, 0.77732915f)
    }
}

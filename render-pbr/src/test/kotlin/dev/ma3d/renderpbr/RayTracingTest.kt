package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class RayTracingTest {
    private val material: PbrMaterial = PbrMaterial(Color(0.8f, 0.2f, 0.2f), roughness = 0.5f)

    private fun randomScene(
        count: Int,
        seed: Long,
    ): List<Primitive> {
        var state = seed

        fun next(): Float {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 40) and 0xFFFFFF).toFloat() / 0x1000000.toFloat()
        }
        val primitives =
            mutableListOf<Primitive>(
                GroundPlane(0f, PbrMaterial(Color(0.5f, 0.5f, 0.5f)), checkerScale = 1f),
            )
        repeat(count) { i ->
            val center = Vec3(next() * 10f - 5f, next() * 3f + 0.3f, next() * 10f - 5f)
            primitives.add(
                when (i % 3) {
                    0 -> Sphere(center, 0.2f + next() * 0.5f, material)
                    1 -> Box.centered(center, Vec3(0.3f, 0.3f, 0.3f), material)
                    else -> Capsule(center, center + Vec3(0f, 0.8f, 0f), 0.25f, material)
                },
            )
        }
        return primitives
    }

    @Test
    public fun bvhMatchesBruteForce() {
        val primitives = randomScene(120, 42L)
        val bvh = Bvh(primitives)
        val scene = PbrScene(primitives, DirectionalLight(Vec3(0f, 1f, 0f)))
        assertTrue(bvh.nodeCount > 1)
        var hits = 0
        for (y in 0 until 20) {
            for (x in 0 until 20) {
                val origin = Vec3(x * 0.5f - 5f, 4f, 8f)
                val direction = Vec3((x - 10) * 0.02f, -0.45f + y * 0.01f, -1f).normalized()
                val ray = Ray(origin, direction)
                val expected = scene.closestHit(ray)
                val actual = bvh.closestHit(ray)
                assertEquals(expected == null, actual == null, "hit/miss mismatch at $x,$y")
                if (expected != null && actual != null) {
                    hits++
                    assertEquals(expected.t, actual.t, 1e-5f, "t mismatch at $x,$y")
                    assertEquals(expected.point.x, actual.point.x, 1e-4f)
                }
            }
        }
        assertTrue(hits > 100, "expected many hits, got $hits")
    }

    @Test
    public fun triangleAndCapsuleIntersection() {
        val triangle = Triangle(Vec3(-1f, 0f, 0f), Vec3(1f, 0f, 0f), Vec3(0f, 1f, 0f), material)
        val hit = triangle.intersect(Ray(Vec3(0f, 0.25f, 2f), Vec3(0f, 0f, -1f)), 0.0001f)
        assertNotNull(hit)
        assertEquals(2f, hit.t, 1e-5f)
        assertEquals(1.0f, triangle.area(), 1e-5f)
        assertNull(triangle.intersect(Ray(Vec3(2f, 2f, 2f), Vec3(0f, 0f, -1f)), 0.0001f))

        val capsule = Capsule(Vec3(0f, 0f, 0f), Vec3(0f, 2f, 0f), 0.5f, material)
        val capsuleHit = capsule.intersect(Ray(Vec3(3f, 1f, 0f), Vec3(-1f, 0f, 0f)), 0.0001f)
        assertNotNull(capsuleHit)
        assertEquals(2.5f, capsuleHit.t, 1e-4f)
        assertEquals(1f, capsuleHit.normal.x, 1e-4f)
    }

    @Test
    public fun pointAndSpotLightAttenuation() {
        val point = PointLight(Vec3(0f, 2f, 0f), intensity = 10f)
        val near = point.radianceAt(Vec3(0f, 1f, 0f))
        val far = point.radianceAt(Vec3(0f, -2f, 0f))
        assertTrue(near.x > far.x * 10f, "inverse square falloff: $near vs $far")

        val spot =
            SpotLight(
                position = Vec3(0f, 5f, 0f),
                direction = Vec3(0f, -1f, 0f),
                innerConeRadians = 0.3f,
                outerConeRadians = 0.6f,
                intensity = 20f,
            )
        assertEquals(1f, spot.coneFactor(Vec3(0f, 0f, 0f)), 1e-5f)
        assertEquals(0f, spot.coneFactor(Vec3(10f, 0f, 0f)), 1e-5f)
        val edge = spot.coneFactor(Vec3(2.2f, 0f, 0f))
        assertTrue(edge in 0f..1f)
        assertTrue(spot.radianceAt(Vec3(0f, 0f, 0f)).x > 0f)
        assertEquals(0f, spot.radianceAt(Vec3(10f, 0f, 0f)).x, 1e-6f)
    }

    @Test
    public fun environmentMapAndIbl() {
        val env = EnvironmentMap.proceduralSky()
        assertTrue(env.mipCount >= 4)
        val up = env.sample(Vec3.UP)
        val down = env.sample(-Vec3.UP)
        assertTrue(up.z > down.z, "sky should be bluer than ground: $up vs $down")
        val average = env.averageRadiance()
        assertTrue(average.x > 0f && average.isFinite())
        val sharp = env.samplePrefiltered(Vec3(-0.45f, 0.85f, 0.35f).normalized(), 0f)
        val blurred = env.samplePrefiltered(Vec3(-0.45f, 0.85f, 0.35f).normalized(), 1f)
        assertTrue(sharp.x > blurred.x, "sun disc should blur out: $sharp vs $blurred")

        val constant = EnvironmentMap.constant(Vec3(0.5f, 0.5f, 0.5f))
        val diffuse =
            Ibl.evaluate(
                constant,
                PbrMaterial(Color.WHITE, metallic = 0f, roughness = 1f),
                Color.WHITE,
                Vec3.UP,
                Vec3.UP,
            )
        assertTrue(diffuse.x in 0.3f..0.8f, "constant env diffuse: $diffuse")
        val (scale, bias) = Ibl.brdfLutApprox(1f, 0f)
        assertTrue(scale in 0f..1f && bias in 0f..1f)
    }

    @Test
    public fun rayTracerRendersDeterministicGolden() {
        val primitives = DemoScenes.materialShowcase().primitives
        val tracer =
            CpuRayTracer(
                primitives = primitives,
                lights =
                    listOf(
                        DirectionalSceneLight(Vec3(-0.45f, 0.85f, 0.35f), intensity = 3f),
                        PointLight(Vec3(2f, 3f, 2f), Color(1f, 0.6f, 0.3f), intensity = 8f),
                        SpotLight(
                            Vec3(-3f, 4f, 1f),
                            Vec3(0.3f, -1f, 0f),
                            innerConeRadians = 0.4f,
                            outerConeRadians = 0.7f,
                            intensity = 15f,
                        ),
                    ),
                environment = AtmosphereSettings().bakeEnvironment(32, 16),
                settings = RayTraceSettings(maxBounces = 2, shadowSamples = 4, ambientOcclusionSamples = 4),
            )
        val camera = DemoScenes.showcaseCamera()
        val frameA = tracer.render(camera, 48, 32)
        val frameB = tracer.render(camera, 48, 32)
        assertEquals(frameA.hashHex(), frameB.hashHex())
        assertTrue(frameA.allFinite())
        assertTrue(frameA.meanLuminance() > 0.05f, "render too dark: ${frameA.meanLuminance()}")
    }

    @Test
    public fun softShadowsArePartialAtEdge() {
        val primitives =
            listOf(
                GroundPlane(0f, PbrMaterial(Color(0.8f, 0.8f, 0.8f))),
                Sphere(Vec3(0f, 1f, 0f), 0.5f, material),
            )
        val tracer =
            CpuRayTracer(
                primitives,
                lights = listOf(DirectionalSceneLight(Vec3(0f, 1f, 0.2f))),
                settings = RayTraceSettings(shadowSamples = 16, shadowRadius = 0.15f),
            )
        val light = DirectionalSceneLight(Vec3(0f, 1f, 0.2f))
        val underSphere = tracer.shadowVisibility(Vec3(0f, 0f, -0.1f), Vec3.UP, light, 1L)
        val farAway = tracer.shadowVisibility(Vec3(4f, 0f, 4f), Vec3.UP, light, 1L)
        assertTrue(underSphere < 0.5f, "under sphere should be shadowed: $underSphere")
        assertEquals(1f, farAway, 1e-6f)
    }

    @Test
    public fun refractionAndReflectance() {
        val reflected = reflectVec(Vec3(1f, -1f, 0f).normalized(), Vec3.UP)
        assertEquals(0.7071f, reflected.x, 1e-3f)
        assertEquals(0.7071f, reflected.y, 1e-3f)
        val refracted = refractVec(Vec3(0f, -1f, 0f), Vec3.UP, 1f / 1.5f)
        assertNotNull(refracted)
        assertEquals(-1f, refracted.y, 1e-5f)
        // Total internal reflection from inside glass at grazing angle.
        val tir = refractVec(Vec3(0.99f, -0.14f, 0f).normalized(), Vec3.UP, 1.5f)
        assertNull(tir)
        assertTrue(dielectricReflectance(1f, 1f / 1.5f) in 0.03f..0.05f)
        assertTrue(dielectricReflectance(0f, 1f / 1.5f) > 0.99f)
    }

    @Test
    public fun samplerProperties() {
        val points = (0 until 64).map { Sampler.hammersley(it, 64) }
        assertTrue(points.all { it.first in 0f..1f && it.second in 0f..1f })
        assertEquals(0.5f, Sampler.radicalInverse(1, 2), 1e-6f)
        assertEquals(0.25f, Sampler.radicalInverse(2, 2), 1e-6f)
        for (i in 0 until 32) {
            val (u, v) = Sampler.hammersley(i, 32)
            val dir = Sampler.cosineHemisphere(Vec3.UP, u, v)
            assertTrue(dir.y >= 0f, "cosine hemisphere must stay above normal")
            assertEquals(1f, dir.length(), 1e-4f)
        }
        assertEquals(Sampler.hash01(123L), Sampler.hash01(123L))
    }

    @Test
    public fun fogAndAtmosphere() {
        val fog = FogSettings(density = 0.05f)
        val (nearT, _) = fog.apply(1f, 0f, 1f, Vec3(0f, 0f, -1f))
        val (farT, farScatter) = fog.apply(1f, 0f, 100f, Vec3(0f, 0f, -1f))
        assertTrue(nearT > 0.9f && farT < 0.1f, "fog transmittance: $nearT $farT")
        assertTrue(farScatter.x > 0f)
        val composited = fog.composite(Vec3.ZERO, Vec3(0f, 1f, 0f), Vec3(0f, 0f, -1f), 100f)
        assertTrue(composited.x > 0.3f)

        val atmosphere = AtmosphereSettings()
        val zenith = atmosphere.skyRadiance(Vec3.UP)
        val horizon = atmosphere.skyRadiance(Vec3(1f, 0.02f, 0f).normalized())
        assertTrue(zenith.z > zenith.x, "zenith should be blue: $zenith")
        assertTrue(horizon.isFinite() && zenith.isFinite())
        val sunDisc = atmosphere.skyRadiance(Vec3(-0.45f, 0.85f, 0.35f).normalized())
        assertTrue(sunDisc.x > 2f, "sun disc should be bright: $sunDisc")
    }

    @Test
    public fun meshBuildersAndBounds() {
        val sphere = TriangleMesh.uvSphere(Vec3.ZERO, 1f, 16, 12, material)
        assertEquals(16 * 12 * 2, sphere.triangleCount)
        assertTrue(sphere.surfaceArea() in 10f..14f, "sphere area ~4pi: ${sphere.surfaceArea()}")
        val normals = sphere.computeVertexNormals()
        assertEquals(sphere.positions.size, normals.size)
        assertTrue(normals.all { abs(it.length() - 1f) < 1e-3f })

        val box = TriangleMesh.boxMesh(Vec3.ZERO, Vec3(1f, 1f, 1f), material)
        assertEquals(12, box.triangleCount)
        assertEquals(24f, box.surfaceArea(), 1e-4f)

        val aabb = Aabb(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f))
        assertEquals(24f, aabb.surfaceArea, 1e-5f)
        assertTrue(aabb.contains(Vec3.ZERO))
        assertNotNull(aabb.rayEntry(Ray(Vec3(0f, 0f, 5f), Vec3(0f, 0f, -1f)), 0f, 100f))
        assertNull(aabb.rayEntry(Ray(Vec3(5f, 5f, 5f), Vec3(0f, 0f, -1f)), 0f, 100f))
    }
}

public class EnvironmentTest {
    @Test
    public fun noiseIsDeterministicAndBounded() {
        assertEquals(Noise.fbm2(1.3f, 2.7f, seed = 5L), Noise.fbm2(1.3f, 2.7f, seed = 5L))
        for (i in 0 until 100) {
            val value = Noise.fbm2(i * 0.37f, i * 0.73f, seed = 1L)
            assertTrue(value in 0f..1f)
            assertTrue(Noise.ridged2(i * 0.5f, i * 0.25f) in 0f..1f)
            assertTrue(Noise.worley2(i * 0.31f, i * 0.17f) >= 0f)
        }
        // Tileable value noise wraps with period.
        val a = Noise.value2(0.3f, 1.7f, seed = 2L, period = 4)
        val b = Noise.value2(4.3f, 5.7f, seed = 2L, period = 4)
        assertEquals(a, b, 1e-6f)
    }

    @Test
    public fun proceduralTextures() {
        val checker = ProceduralTextures.checker(64, 8, Color.WHITE, Color.BLACK)
        assertEquals(64 * 64 * 3, checker.size)
        val center = ProceduralTextures.sample(checker, 64, 0.01f, 0.01f)
        assertTrue(center.x > 0.9f)
        val marble = ProceduralTextures.marble(32)
        assertTrue(marble.all { it in 0f..1f })
        val brick = ProceduralTextures.brick(64)
        assertTrue(brick.any { it > 0.6f }, "mortar should be bright")
        val normalMap =
            ProceduralTextures.normalFromHeight(32, 2f) { u, v ->
                Noise.fbm2(u * 4f, v * 4f, seed = 3L)
            }
        // Normal map blue channel dominant for gentle heights.
        var blueSum = 0f
        for (i in normalMap.indices step 3) blueSum += normalMap[i + 2]
        assertTrue(blueSum / (32 * 32) > 0.6f)
    }

    @Test
    public fun terrainHeightsLodAndRaycast() {
        val terrain = HeightmapTerrain.procedural(resolution = 65, worldSize = 64f, heightScale = 10f)
        val centerHeight = terrain.heightAtWorld(0f, 0f)
        val edgeHeight = terrain.heightAtWorld(31f, 31f)
        assertTrue(centerHeight > edgeHeight, "island falloff: $centerHeight vs $edgeHeight")
        val normal = terrain.normalAtWorld(0f, 0f)
        assertEquals(1f, normal.length(), 1e-4f)
        val splat = terrain.splatWeights(0f, 0f)
        assertEquals(1f, splat.sum(), 1e-4f)

        val material = PbrMaterial(Color(0.4f, 0.6f, 0.3f))
        val full = terrain.buildMesh(1, material)
        val lod = terrain.buildMesh(4, material)
        assertTrue(lod.triangleCount < full.triangleCount / 8)
        assertEquals(1, terrain.lodStepForDistance(10f))
        assertTrue(terrain.lodStepForDistance(500f) >= 4)

        val downRay = Ray(Vec3(0f, 50f, 0f), Vec3(0f, -1f, 0f))
        val t = terrain.raycast(downRay, maxDistance = 100f)
        assertNotNull(t)
        assertEquals(50f - centerHeight, t, 0.5f)
        assertNull(terrain.raycast(Ray(Vec3(0f, 50f, 0f), Vec3(0f, 1f, 0f)), maxDistance = 20f))
    }

    @Test
    public fun gerstnerWater() {
        val water = WaterSurface.defaultSea()
        var maxHeight = 0f
        var minHeight = 0f
        for (i in 0 until 200) {
            val h = water.heightAt(i * 0.7f, i * 0.3f, i * 0.11f)
            maxHeight = maxOf(maxHeight, h)
            minHeight = minOf(minHeight, h)
            val normal = water.normalAt(i * 0.7f, i * 0.3f, i * 0.11f)
            assertEquals(1f, normal.length(), 1e-3f)
            assertTrue(water.foamFactor(i * 0.7f, i * 0.3f, i * 0.11f) in 0f..1f)
        }
        assertTrue(maxHeight > 0.1f && minHeight < -0.1f, "waves move: $minHeight..$maxHeight")
        val shaded = water.shade(1f, 2f, 0.5f, Vec3(0f, 1f, 0f), Vec3(0.5f, 0.6f, 0.8f))
        assertTrue(shaded.isFinite())
    }

    @Test
    public fun sdfRaymarching() {
        val scene =
            SdfCombine(
                SdfSphere(Vec3(0f, 1f, 0f), 1f),
                SdfBox(Vec3(1.2f, 1f, 0f), Vec3(0.6f, 0.6f, 0.6f), rounding = 0.1f),
                SdfOp.SMOOTH_UNION,
                smoothness = 0.4f,
            )
        val withGround = SdfCombine(scene, SdfPlane(0f), SdfOp.UNION)
        val hit = SdfRaymarcher.march(withGround, Ray(Vec3(0f, 1f, 5f), Vec3(0f, 0f, -1f)))
        assertNotNull(hit)
        assertTrue(hit.t in 3.4f..4.2f, "sphere front at t~4: ${hit.t}")
        assertTrue(hit.normal.z > 0.6f, "normal: ${hit.normal}")
        assertNull(SdfRaymarcher.march(withGround, Ray(Vec3(0f, 5f, 5f), Vec3(0f, 1f, 0f))))

        val shadow =
            SdfRaymarcher.softShadow(
                withGround,
                Vec3(0f, 0.05f, 0f),
                Vec3(0f, 1f, 0f),
            )
        assertTrue(shadow < 0.2f, "point under sphere in shadow: $shadow")
        val lit = SdfRaymarcher.softShadow(withGround, Vec3(5f, 0.05f, 5f), Vec3(0f, 1f, 0f))
        assertTrue(lit > 0.7f, "open point lit: $lit")
        val ao = SdfRaymarcher.ambientOcclusion(withGround, Vec3(0f, 0f, 1.2f), Vec3.UP)
        assertTrue(ao in 0f..1f)
    }

    @Test
    public fun gpuModelParticlesDeterministic() {
        fun run(): GpuModelParticles {
            val particles = GpuModelParticles(capacity = 512, seed = 7L)
            particles.emit(Vec3.ZERO, Vec3.UP, count = 200, speed = 5f, spreadRadians = 0.5f, lifeSeconds = 2f)
            repeat(60) { step ->
                particles.step(1f / 60f, turbulence = 1.5f, timeSeconds = step / 60f)
            }
            return particles
        }
        val a = run()
        val b = run()
        assertEquals(a.stateHash(), b.stateHash())
        assertTrue(a.aliveCount in 1..200)
        assertEquals(200L, a.totalEmitted)
        val frame = Framebuffer(64, 64)
        frame.clear(Vec3.ZERO)
        val camera = FreeCamera(Vec3(0f, 1.5f, 8f))
        val drawn = a.splatInto(frame, camera)
        assertTrue(drawn > 0)
        assertTrue(frame.meanLuminance() > 0f)
    }
}

public class PostFxTest {
    private fun gradientFrame(
        width: Int = 32,
        height: Int = 24,
    ): Framebuffer {
        val frame = Framebuffer(width, height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                frame.setPixel(x, y, Vec3(x.toFloat() / width, y.toFloat() / height, 0.5f))
            }
        }
        return frame
    }

    @Test
    public fun blurPreservesMeanAndSmooths() {
        val frame = Framebuffer(16, 16)
        frame.clear(Vec3.ZERO)
        frame.setPixel(8, 8, Vec3(16f, 16f, 16f))
        val blurred = PostFx.gaussianBlur(frame, 1.5f)
        assertTrue(blurred.pixel(8, 8).x < 16f)
        assertTrue(blurred.pixel(9, 8).x > 0f)
        assertEquals(frame.meanLuminance(), blurred.meanLuminance(), 0.02f)
    }

    @Test
    public fun bloomPyramidAddsGlow() {
        val frame = Framebuffer(32, 32)
        frame.clear(Vec3(0.1f, 0.1f, 0.1f))
        frame.setPixel(16, 16, Vec3(8f, 8f, 8f))
        val bloomed = PostFx.bloomPyramid(frame, threshold = 1f, strength = 0.6f)
        assertTrue(bloomed.pixel(18, 16).x > 0.15f, "glow should spread: ${bloomed.pixel(18, 16)}")
        assertTrue(bloomed.allFinite())
    }

    @Test
    public fun depthOfFieldBlursOutOfFocus() {
        val frame = gradientFrame()
        val depth = FloatArray(frame.width * frame.height) { 20f }
        val dof = PostFx.depthOfField(frame, depth, focusDistance = 5f, aperture = 1f, maxRadius = 4)
        // Out-of-focus gradient should be smoother: center moves toward mean.
        assertTrue(abs(dof.pixel(16, 12).x - 0.5f) <= abs(frame.pixel(16, 12).x - 0.5f) + 0.05f)
        val inFocus =
            PostFx.depthOfField(
                frame,
                FloatArray(frame.width * frame.height) { 5f },
                focusDistance = 5f,
            )
        assertEquals(frame.hashHex(), inFocus.hashHex())
    }

    @Test
    public fun motionBlurAndGrainAndGrade() {
        val frame = gradientFrame()
        val velocity = Array(frame.width * frame.height) { dev.ma3d.math.Vec2(8f, 0f) }
        val blurred = PostFx.motionBlur(frame, velocity, samples = 8)
        assertTrue(blurred.allFinite())
        assertTrue(blurred.hashHex() != frame.hashHex())

        val grainA = PostFx.filmGrain(frame, 0.05f, seed = 3L)
        val grainB = PostFx.filmGrain(frame, 0.05f, seed = 3L)
        assertEquals(grainA.hashHex(), grainB.hashHex())

        val graded = PostFx.colorGrade(frame, temperature = 1f)
        assertTrue(graded.pixel(16, 12).x > frame.pixel(16, 12).x)

        val chain = PostFx.fullChain(frame, frameSeed = 1L)
        assertTrue(chain.allFinite())
        assertTrue(chain.pixel(16, 12).x in 0f..1f)
    }

    @Test
    public fun ssaoDarkensNearOccluders() {
        val gbuffer = GBuffer(16, 16)
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                // Left half close wall, right half far background.
                gbuffer.set(x, y, if (x < 8) 2f else 10f, Vec3(0f, 0f, 1f))
            }
        }
        val ao = gbuffer.ssao(radiusPixels = 4)
        val nearEdge = ao[8 * 16 + 9]
        val farAway = ao[8 * 16 + 15]
        assertTrue(nearEdge < farAway, "SSAO near occluder darker: $nearEdge vs $farAway")
        assertTrue(ao.all { it in 0f..1f })
    }

    @Test
    public fun downsampleUpsampleRoundtrip() {
        val frame = gradientFrame(32, 32)
        val small = PostFx.downsample2x(frame)
        assertEquals(16, small.width)
        val restored = PostFx.upsample(small, 32, 32)
        assertEquals(32, restored.width)
        assertEquals(frame.meanLuminance(), restored.meanLuminance(), 0.03f)
    }
}

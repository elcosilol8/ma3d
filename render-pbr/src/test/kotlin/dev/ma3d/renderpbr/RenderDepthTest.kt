package dev.ma3d.renderpbr

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.math.Vec4
import dev.ma3d.render.Color
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RenderDepthTest {
    @Test fun `sh constant environment gives uniform irradiance`() {
        val sh = SphericalHarmonicsL2.constant(Vec3(0.5f, 0.25f, 0.125f))
        for (normal in listOf(Vec3.UP, Vec3.UNIT_X, Vec3(0f, -1f, 0f))) {
            val irradiance = sh.irradiance(normal)
            assertTrue(abs(irradiance.x - 0.5f * 3.141593f) < 0.05f, "irradiance $irradiance")
        }
        val directional = SphericalHarmonicsL2()
        directional.addDirectional(Vec3.UP, Vec3.ONE, weight = 1f)
        assertTrue(directional.irradiance(Vec3.UP).x > directional.irradiance(Vec3(0f, -1f, 0f)).x)
        assertEquals(Vec3.UP, directional.dominantDirection())
    }

    @Test fun `probe grid interpolates and respects validity`() {
        val grid = IrradianceProbeGrid(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f), Triple(2, 2, 2))
        grid.bake { position ->
            SphericalHarmonicsL2.constant(Vec3(if (position.x < 0f) 1f else 0f, 0.5f, 0f))
        }
        val left = grid.sampleIrradiance(Vec3(-0.9f, 0f, 0f), Vec3.UP, normalBias = 0f)
        val center = grid.sampleIrradiance(Vec3.ZERO, Vec3.UP, normalBias = 0f)
        val right = grid.sampleIrradiance(Vec3(0.9f, 0f, 0f), Vec3.UP, normalBias = 0f)
        assertTrue(left.x > center.x && center.x > right.x, "$left $center $right")
        assertEquals(8, grid.probeCount)
        assertTrue(grid.memoryBytes > 0)
    }

    @Test fun `lightmap atlas packs without overlap and reports full`() {
        val atlas = LightmapAtlas(64, 64, padding = 2)
        val rects = ArrayList<LightmapRect>()
        while (true) {
            val rect = atlas.pack(16, 16) ?: break
            rects.add(rect)
        }
        assertTrue(rects.size >= 9, "packed ${rects.size}")
        for (i in rects.indices) {
            for (j in i + 1 until rects.size) {
                val a = rects[i]
                val b = rects[j]
                val overlap = a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height
                assertTrue(!overlap, "rects $a and $b overlap")
            }
        }
        assertTrue(atlas.occupancy in 0f..1f)
        assertEquals(null, atlas.pack(1000, 16))
        val (offset, scale) = rects[0].uvTransform(64, 64)
        assertTrue(offset.x >= 0f && scale.x == 0.25f)
    }

    @Test fun `lightmap baker shadows and dilates gutters`() {
        val width = 4
        val height = 4
        val positions =
            Array<Vec3?>(width * height) { i ->
                if (i == 0) null else Vec3((i % width).toFloat(), 0f, (i / width).toFloat())
            }
        val normals = Array(width * height) { Vec3.UP }
        val sun = BakeLight(Vec3.ZERO, Vec3.ONE, intensity = 2f, directional = true, directionToLight = Vec3.UP)
        val lit = LightmapBaker.bake(positions, normals, width, height, listOf(sun), ambient = HemisphereAmbient(intensity = 0f))
        assertTrue(lit[5].x > 1.9f, "lit ${lit[5]}")
        assertTrue(lit[0].x > 0f, "gutter texel should be dilated, got ${lit[0]}")
        val shadowed =
            LightmapBaker.bake(
                positions,
                normals,
                width,
                height,
                listOf(sun),
                ambient = HemisphereAmbient(intensity = 0f),
                occluded = { origin, _, _ -> origin.x > 1.5f },
            )
        assertTrue(shadowed[7].x < 0.01f, "shadowed ${shadowed[7]}")
        assertTrue(shadowed[5].x > 1.9f)
    }

    @Test fun `volumetric fog attenuates and phase peaks forward`() {
        val fog = VolumetricFog(VolumetricSettings(density = 0.1f, heightFalloff = 0f, phaseG = 0.5f))
        val near = fog.integrate(Vec3.ZERO, Vec3(0f, 0f, -1f), 5f, Vec3.ONE, Vec3(0f, 0f, -1f))
        val far = fog.integrate(Vec3.ZERO, Vec3(0f, 0f, -1f), 50f, Vec3.ONE, Vec3(0f, 0f, -1f))
        assertTrue(near.transmittance > far.transmittance)
        assertTrue(far.transmittance < 0.05f, "far transmittance ${far.transmittance}")
        assertTrue(far.inScattering.x > near.inScattering.x)
        assertTrue(fog.settings.phase(1f) > fog.settings.phase(0f))
        assertTrue(fog.settings.phase(0f) > fog.settings.phase(-1f))
        val applied = far.applyTo(Vec3.ONE)
        assertTrue(applied.isFinite())
        val grid =
            fog.buildFroxels(
                Vec3.ZERO,
                Vec3(0f, 0f, -1f),
                Vec3.UNIT_X,
                Vec3.UP,
                tanHalfFovY = 0.5f,
                aspect = 1.7f,
                near = 0.5f,
                far = 50f,
                gridX = 4,
                gridY = 2,
                gridZ = 4,
                sunColor = Vec3.ONE,
                lightDirection = Vec3.UP,
            )
        val sampledNear = grid.sample(0f, 0f, 1f)
        val sampledFar = grid.sample(0f, 0f, 40f)
        assertTrue(sampledNear.transmittance > sampledFar.transmittance)
    }

    @Test fun `decals project fade and stack by priority`() {
        val decal =
            Decal(
                center = Vec3.ZERO,
                axisX = Vec3.UNIT_X,
                axisY = Vec3.UNIT_Y,
                axisZ = Vec3.UNIT_Z,
                halfExtents = Vec3(1f, 1f, 0.5f),
                color = Color.RED,
                opacity = 1f,
            )
        val center = decal.project(Vec3.ZERO, Vec3.UNIT_Z)!!
        assertEquals(Vec2(0.5f, 0.5f), center.uv)
        assertTrue(center.fade > 0.9f)
        assertEquals(null, decal.project(Vec3(2f, 0f, 0f), Vec3.UNIT_Z))
        val grazing = decal.project(Vec3.ZERO, Vec3.UNIT_X)!!
        assertTrue(grazing.fade < center.fade)
        val stacked = Decal.applyAll(listOf(decal), Vec3.ZERO, Vec3.UNIT_Z, Color.WHITE)
        assertTrue(stacked.r > 0.9f && stacked.g < 0.1f, "stacked $stacked")
    }

    @Test fun `cascaded shadows split fit project and pcf`() {
        val csm = CascadedShadowMaps(cascadeCount = 4, shadowMapSize = 1024, lambda = 0.7f)
        val splits = csm.splits(0.5f, 100f)
        assertEquals(4, splits.size)
        assertTrue((0 until splits.size - 1).all { splits[it] < splits[it + 1] })
        assertEquals(100f, splits.last())
        assertTrue(splits[0] < 10f, "first split ${splits[0]} should be near")
        assertEquals(0, csm.cascadeForDepth(1f, splits))
        assertEquals(3, csm.cascadeForDepth(90f, splits))
        val cascades =
            csm.fitAll(
                near = 0.5f,
                far = 100f,
                cameraPosition = Vec3.ZERO,
                cameraForward = Vec3(0f, 0f, -1f),
                cameraRight = Vec3.UNIT_X,
                cameraUp = Vec3.UP,
                tanHalfFovY = 0.5f,
                aspect = 1.7f,
                lightDirection = Vec3(0.3f, 1f, 0.2f).normalized(),
            )
        assertEquals(4, cascades.size)
        assertTrue(cascades[0].texelWorldSize < cascades[3].texelWorldSize)
        val (uv, depth, inside) = csm.project(cascades[0], Vec3(0f, 0f, -2f))
        assertTrue(inside, "uv $uv depth $depth")
        val depthMap = FloatArray(16 * 16) { 0.5f }
        assertEquals(1f, csm.samplePcf(depthMap, 16, Vec2(0.5f, 0.5f), receiverDepth = 0.4f, bias = 0.001f))
        assertEquals(0f, csm.samplePcf(depthMap, 16, Vec2(0.5f, 0.5f), receiverDepth = 0.6f, bias = 0.001f))
        val biasFlat = csm.bias(Vec3.UP, Vec3.UP, cascades[0])
        val biasSloped = csm.bias(Vec3(0.9f, 0.1f, 0f).normalized(), Vec3.UP, cascades[0])
        assertTrue(biasSloped > biasFlat)
    }

    @Test fun `taa jitter motion vectors and history resolve`() {
        val jitters = (0 until 8).map { HaltonSequence.jitter(it, 8) }
        assertTrue(jitters.all { it.x in -0.5f..0.5f && it.y in -0.5f..0.5f })
        assertTrue(jitters.distinct().size == 8)
        val motion = MotionVectorField.fromClipPositions(Vec4(0.2f, 0f, 0f, 1f), Vec4(0f, 0f, 0f, 1f))
        assertTrue(abs(motion.x - 0.1f) < 1e-6f)

        val resolver = TaaResolver(4, 4, historyWeight = 0.9f)
        val field = MotionVectorField(4, 4)
        val depth = FloatArray(16) { 1f }
        val first = resolver.resolve(Array(16) { Vec3.ONE }, field, depth)
        assertTrue(first.all { it == Vec3.ONE })
        val second = resolver.resolve(Array(16) { Vec3.ZERO }, field, depth)
        // Neighborhood clamp: history (white) clamps to current neighborhood (black).
        assertTrue(second.all { it.x < 0.01f }, "second ${second[0]}")
        val third = resolver.resolve(Array(16) { Vec3(0.5f, 0.5f, 0.5f) }, field, depth)
        // History (black) clamps into the gray neighborhood, so output stays gray.
        assertTrue(third[0].x in 0.49f..0.51f, "third ${third[0]}")
        // Disocclusion: depth jump rejects history.
        val jumpedDepth = FloatArray(16) { 10f }
        val fourth = resolver.resolve(Array(16) { Vec3.ONE }, field, jumpedDepth)
        assertTrue(fourth.all { it == Vec3.ONE })
        val dilated = field.dilateByDepth(depth)
        assertEquals(0f, dilated.maxMagnitude())
    }
}

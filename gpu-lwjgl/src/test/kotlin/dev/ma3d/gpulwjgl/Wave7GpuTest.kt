package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import dev.ma3d.renderpbr.DecalMaterial
import dev.ma3d.renderpbr.DecalStack
import dev.ma3d.renderpbr.DensityVolume
import dev.ma3d.renderpbr.FroxelGridConfig
import dev.ma3d.renderpbr.PhaseFunction
import dev.ma3d.renderpbr.ProjectedDecal
import dev.ma3d.renderpbr.SsrSettings
import dev.ma3d.renderpbr.VirtualTextureDesc
import dev.ma3d.renderpbr.VolumetricLight
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave 7 pure tests: clustered compute, post passes (TAA/Hi-Z/SSR/
 * froxel/decals/VT), particles, shadow blend and GL CSM wiring.
 *
 * The GPU kernels cannot run here (no device in unit tests), so
 * these tests pin the contract the native tests then execute:
 * every kernel assembles to structurally valid SPIR-V at API 1.0
 * and 1.3, push-constant packing has the exact sizes the shaders
 * declare, and each CPU mirror agrees with the render-pbr model it
 * mirrors. Native dispatch/readback lives in Wave7NativeTest.
 */
public class Wave7GpuTest {
    private fun assertValidSpirv(
        name: String,
        words: IntArray,
    ) {
        val errors = VulkanShaders.validate(words)
        assertTrue(errors.isEmpty(), "$name SPIR-V invalid: ${errors.joinToString("; ")}")
        assertTrue(words.size > 20, "$name suspiciously small: ${words.size} words")
    }

    @Test
    public fun allWave7KernelsAssembleToValidSpirv() {
        for (api in listOf(VulkanVersion(1, 0, 0), VulkanVersion(1, 3, 0))) {
            val kernels =
                mapOf(
                    "clustered" to ClusteredComputeShader.assignment(api),
                    "taa" to TaaResolveShader.resolve(api),
                    "hiz" to HiZBuildShader.buildLevel(api),
                    "ssr" to SsrShader.trace(api),
                    "froxelInject" to FroxelInjectShader.inject(api),
                    "froxelIntegrate" to FroxelIntegrateShader.integrate(api),
                    "froxelComposite" to FroxelCompositeShader.composite(api),
                    "decal" to DecalShader.apply(api),
                    "vtFeedback" to VtFeedbackShader.analyze(api),
                    "vtResolve" to VtResolveShader.resolve(api),
                    "depthUnpack" to DepthUnpackShader.unpack(api),
                    "normalReconstruct" to NormalReconstructShader.reconstruct(api),
                    "compositeVertex" to PostCompositeGraphics.vertex(api),
                    "compositeFragment" to PostCompositeGraphics.fragment(api),
                    "particleEmission" to ParticleEmissionShader.emit(api),
                    "particleCompaction" to ParticleCompactionShader.compact(api),
                    "billboardVertex" to ParticleBillboardShaders.vertex(api),
                    "billboardFragment" to ParticleBillboardShaders.fragment(api),
                    "pbrVertex" to VulkanShaders.pbrVertex(api),
                    "pbrFragment" to VulkanShaders.pbrFragment(api),
                    "shadowVertex" to VulkanShaders.shadowVertex(api),
                )
            for ((name, words) in kernels) {
                assertValidSpirv("$name api=$api", words)
            }
        }
    }

    @Test
    public fun compositeFullscreenTriangleCoversViewport() {
        // Regression: clip = pos - 1 covered only the top-left half
        // (2016/4096 pixel centers at 64x64 on lavapipe). The
        // triangle must overshoot so every viewport corner is
        // inside it and uv spans [0, 1] across the viewport.
        val vertices = (0..2).map { PostCompositeGraphics.fullscreenVertex(it) }
        assertEquals(
            listOf(Vec2(-1f, -1f), Vec2(3f, -1f), Vec2(-1f, 3f)),
            vertices.map { it.first },
        )
        assertEquals(
            listOf(Vec2(0f, 0f), Vec2(2f, 0f), Vec2(0f, 2f)),
            vertices.map { it.second },
        )
        // Barycentric uv at the viewport corners (clip y down):
        // top-left (0,0), top-right (1,0), bottom-left (0,1),
        // bottom-right (1,1) — the last is the centroid-weighted
        // midpoint of the overshoot edge, inside the triangle.

        fun uvAt(
            clipX: Float,
            clipY: Float,
        ): Vec2 {
            // Solve clip = a*v0 + b*v1 + c*v2, a + b + c = 1.
            val b = (clipX + 1f) / 4f
            val c = (clipY + 1f) / 4f
            val a = 1f - b - c
            assertTrue(a >= 0f && b >= 0f && c >= 0f, "corner ($clipX,$clipY) outside triangle")
            return Vec2(
                a * vertices[0].second.x + b * vertices[1].second.x + c * vertices[2].second.x,
                a * vertices[0].second.y + b * vertices[1].second.y + c * vertices[2].second.y,
            )
        }
        assertEquals(Vec2(0f, 0f), uvAt(-1f, -1f))
        assertEquals(Vec2(1f, 0f), uvAt(1f, -1f))
        assertEquals(Vec2(0f, 1f), uvAt(-1f, 1f))
        assertEquals(Vec2(1f, 1f), uvAt(1f, 1f))
    }

    @Test
    public fun dispatchMathCoversExtents() {
        assertEquals(1, ComputeDispatch.groups1d(1, 64))
        assertEquals(1, ComputeDispatch.groups1d(64, 64))
        assertEquals(2, ComputeDispatch.groups1d(65, 64))
        assertEquals(54, ComputeDispatch.groups1d(3456, 64))
        val (gx, gy) = PostKernelShape.groups(1920, 1080)
        assertEquals(240, gx)
        assertEquals(135, gy)
        val (ox, oy) = PostKernelShape.groups(1919, 1079)
        assertTrue(ox * PostKernelShape.LOCAL_X >= 1919)
        assertTrue(oy * PostKernelShape.LOCAL_Y >= 1079)
        assertTrue(ComputeDispatch.fitsSingleDispatch(3456, 64))
    }

    @Test
    public fun clusteredMirrorEqualsCpuAssignment() {
        val config =
            ClusterGridConfig(
                tilesX = 16,
                tilesY = 9,
                depthSlices = 24,
                near = 0.1f,
                far = 100f,
                maxLightsPerCluster = 16,
            )
        val grid = ClusterGrid(config, fovYRadians = 0.9f, aspect = 16f / 9f)
        val camera = PbrCamera(position = Vec3(0f, 1.6f, 6f), target = Vec3(0f, 0.6f, 0f))
        val lights =
            (0 until 40).map { index ->
                val angle = index * 0.7f
                ClusterLight(
                    position =
                        Vec3(
                            kotlin.math.cos(angle) * (2f + index % 5),
                            0.5f + (index % 7) * 0.4f,
                            -index * 0.8f,
                        ),
                    color = Color(1f, 0.8f, 0.6f),
                    intensity = 10f,
                    radius = 3f + (index % 4),
                )
            }
        val cpu = ClusteredLighting.assign(grid, lights, camera.viewMatrix())
        val mirror =
            ClusteredComputeReference.assignShaderMirror(grid, lights, camera.viewMatrix())
        // The shader tests the cluster AABB only; the CPU path also
        // prefilters by projected tile/slice window, which excludes
        // AABB corner volume outside the frustum slice. GPU results
        // are therefore a superset of CPU results — shading-correct
        // (attenuation zeroes distant lights), just less tight.
        var extra = 0
        for (cluster in 0 until config.clusterCount) {
            val gpuSet = mirror.clusterLights[cluster].toSet()
            for (light in cpu.clusterLights[cluster]) {
                // Below the per-cluster cap nothing is lost; at the
                // cap the wider GPU test may spend slots on earlier
                // lights the CPU window excluded.
                assertTrue(
                    light in gpuSet || gpuSet.size >= config.maxLightsPerCluster,
                    "cluster $cluster lost light $light below cap on GPU path",
                )
            }
            extra += gpuSet.size - cpu.clusterLights[cluster].size
        }
        val assigned = cpu.clusterLights.sumOf { it.size }
        assertTrue(assigned > 0, "expected some cluster assignments")
        assertTrue(extra < assigned / 4, "GPU superset too loose: $extra extra of $assigned")
    }

    @Test
    public fun pushConstantPackingSizesMatchShaders() {
        val camera = PbrCamera()
        assertEquals(
            ClusteredComputeShader.PUSH_CONSTANT_BYTES,
            ClusteredComputeShader
                .packPushConstants(
                    config = ClusterGridConfig(),
                    fovYRadians = camera.fovYRadians,
                    aspect = 1.5f,
                    viewMatrix = camera.viewMatrix(),
                    lightCount = 3,
                ).size,
        )
        assertEquals(
            TaaResolveShader.PUSH_CONSTANT_BYTES,
            TaaResolveShader.packPushConstants(64, 64, 0.9f, resetHistory = true).size,
        )
        val layout = HiZPyramidLayout(64, 48)
        assertEquals(
            HiZBuildShader.PUSH_CONSTANT_BYTES,
            HiZBuildShader.packPushConstants(layout.levels[0], layout.levels[1]).size,
        )
        assertEquals(
            SsrShader.PUSH_CONSTANT_BYTES,
            SsrShader
                .packPushConstants(
                    width = 64,
                    height = 64,
                    tanHalfFovY = 0.4f,
                    aspect = 1f,
                    settings = SsrSettings(),
                    hiZCoarse = layout.coarseLevel(2),
                ).size,
        )
        val froxel = FroxelGridConfig(tilesX = 8, tilesY = 8, depthSlices = 8)
        assertEquals(
            FroxelInjectShader.PUSH_CONSTANT_BYTES,
            FroxelInjectShader
                .packPushConstants(
                    config = froxel,
                    anisotropyG = 0.3f,
                    volumeCount = 1,
                    lightCount = 1,
                    cameraPosition = camera.position,
                    inverseViewProjection = Mat4.IDENTITY,
                ).size,
        )
        assertEquals(
            FroxelIntegrateShader.PUSH_CONSTANT_BYTES,
            FroxelIntegrateShader.packPushConstants(froxel).size,
        )
        assertEquals(
            FroxelCompositeShader.PUSH_CONSTANT_BYTES,
            FroxelCompositeShader.packPushConstants(64, 64, froxel, 1f).size,
        )
        assertEquals(
            DecalShader.PUSH_CONSTANT_BYTES,
            DecalShader.packPushConstants(64, 64, 1, 0.1f, 100f, Mat4.IDENTITY).size,
        )
        assertEquals(
            DepthUnpackShader.PUSH_CONSTANT_BYTES,
            DepthUnpackShader.packPushConstants(64, 64, 0.1f, 100f).size,
        )
        assertEquals(
            DepthUnpackShader.MATRICES_BYTES,
            DepthUnpackShader.packMatrices(Mat4.IDENTITY, Mat4.IDENTITY).size,
        )
        assertEquals(
            NormalReconstructShader.PUSH_CONSTANT_BYTES,
            NormalReconstructShader.packPushConstants(64, 64, 0.4f, 1f, 0.25f).size,
        )
        assertEquals(
            PostCompositeGraphics.PUSH_CONSTANT_BYTES,
            PostCompositeGraphics.packPushConstants(1f, encodeSrgb = true, ssrStrength = 1f).size,
        )
        assertEquals(
            ParticleEmissionShader.PUSH_CONSTANT_BYTES,
            ParticleEmissionShader
                .packPushConstants(
                    ParticleEmitterConfig(),
                    budget = 10,
                    frameSeed = 3,
                    origin = Vec3.ZERO,
                ).size,
        )
        assertEquals(
            ParticleCompactionShader.PUSH_CONSTANT_BYTES,
            ParticleCompactionShader.packPushConstants(4096).size,
        )
        assertEquals(
            ParticleBillboardShaders.PUSH_CONSTANT_BYTES,
            ParticleBillboardShaders
                .packPushConstants(
                    viewProjection = Mat4.IDENTITY,
                    cameraRight = Vec3(1f, 0f, 0f),
                    cameraUp = Vec3(0f, 1f, 0f),
                    sizeScale = 1f,
                    fadeSeconds = 0.35f,
                    color = dev.ma3d.math.Vec4(1f, 1f, 1f, 1f),
                ).size,
        )
    }

    @Test
    public fun taaReferenceResetAndConvergence() {
        val width = 8
        val height = 8
        val current = FloatArray(width * height * 4) { 0.25f }
        val history = FloatArray(width * height * 4) { 0.75f }
        val velocityDepth =
            FloatArray(width * height * 4) { index ->
                if (index % 4 == 2) 5f else 0f
            }
        val reset =
            TaaResolveReference.resolve(
                width,
                height,
                current,
                history,
                velocityDepth,
                historyWeight = 0.9f,
                resetHistory = true,
            )
        for (index in reset.indices step 4) {
            assertEquals(0.25f, reset[index], 1e-6f)
            assertEquals(5f, reset[index + 3], 1e-6f)
        }
        // Static scene with neighbourhood variation: history inside
        // the clamp range pulls the result toward it. (Uniform
        // current would clamp history to the current value exactly —
        // that is the anti-ghosting clamp working as designed.)
        val variedCurrent =
            FloatArray(width * height * 4) { index ->
                if (index % 4 == 3) {
                    1f
                } else if ((index / 4) % 2 == 0) {
                    0.2f
                } else {
                    0.4f
                }
            }
        val nearHistory = FloatArray(width * height * 4) { 0.35f }
        for (index in nearHistory.indices step 4) nearHistory[index + 3] = 5f
        val resolved =
            TaaResolveReference.resolve(
                width,
                height,
                variedCurrent,
                nearHistory,
                velocityDepth,
                historyWeight = 0.9f,
                resetHistory = false,
            )
        assertTrue(resolved[0] > 0.2f, "expected history contribution, got ${resolved[0]}")
        assertTrue(resolved[0] <= 0.4f, "clamp violated: ${resolved[0]}")
        // Depth discontinuity rejects history outright.
        val rejectedVelocity =
            FloatArray(width * height * 4) { index ->
                when (index % 4) {
                    0 -> 0.5f
                    2 -> 5f
                    else -> 0f
                }
            }
        val rejectedHistory = FloatArray(width * height * 4) { 0.75f }
        for (index in rejectedHistory.indices step 4) rejectedHistory[index + 3] = 50f
        val rejected =
            TaaResolveReference.resolve(
                width,
                height,
                current,
                rejectedHistory,
                rejectedVelocity,
                historyWeight = 0.9f,
                resetHistory = false,
            )
        assertEquals(0.25f, rejected[0], 1e-5f)
    }

    @Test
    public fun hiZPyramidIsMinDepthAndMatchesLayout() {
        val width = 63
        val height = 47
        val depth = FloatArray(width * height) { index -> 1f + (index % 97) * 0.1f }
        depth[10 * width + 20] = 0.5f
        val layout = HiZPyramidLayout(width, height)
        val pyramid = HiZBuildReference.buildPyramid(layout, depth)
        assertEquals(layout.totalTexels, pyramid.size)
        assertEquals(layout.totalTexels * 4L, layout.bufferBytes)
        // The global minimum survives to the coarsest level.
        val last = layout.levels.last()
        var coarseMin = Float.POSITIVE_INFINITY
        for (index in 0 until last.width * last.height) {
            coarseMin = minOf(coarseMin, pyramid[last.offset + index])
        }
        assertEquals(0.5f, coarseMin, 1e-6f)
        // Every level texel is the min of its 2x2 children (clamped).
        for (level in 1 until layout.levelCount) {
            val src = layout.levels[level - 1]
            val dst = layout.levels[level]
            for (y in 0 until dst.height) {
                for (x in 0 until dst.width) {
                    var expected = Float.POSITIVE_INFINITY
                    for (dy in 0..1) {
                        for (dx in 0..1) {
                            val sx = minOf(x * 2 + dx, src.width - 1)
                            val sy = minOf(y * 2 + dy, src.height - 1)
                            expected = minOf(expected, pyramid[src.offset + sy * src.width + sx])
                        }
                    }
                    assertEquals(
                        expected,
                        pyramid[dst.offset + y * dst.width + x],
                        1e-6f,
                        "level $level texel ($x,$y)",
                    )
                }
            }
        }
        assertEquals(2, layout.coarseLevel(2).let { layout.levels.indexOf(it) })
    }

    @Test
    public fun ssrReferenceEmptySceneHasNoConfidence() {
        val width = 32
        val height = 32
        val color = FloatArray(width * height * 4) { 0.5f }
        val depth = FloatArray(width * height) { 100f }
        val normals = Array(width * height) { Vec3(0f, 1f, 0f) }
        val roughness = FloatArray(width * height) { 0.1f }
        val output =
            SsrReference.render(
                width,
                height,
                color,
                depth,
                normals,
                roughness,
                tanHalfFovY = 0.4f,
                aspect = 1f,
            )
        assertEquals(width * height * 4, output.size)
        var maxConfidence = 0f
        for (index in output.indices step 4) {
            maxConfidence = maxOf(maxConfidence, output[index + 3])
        }
        assertTrue(maxConfidence <= 0.01f, "empty scene confidence $maxConfidence")
    }

    @Test
    public fun froxelPackingAndReferenceAgreeWithModel() {
        val config = FroxelGridConfig(tilesX = 8, tilesY = 8, depthSlices = 16, near = 0.1f, far = 120f)
        for (depth in listOf(0.05f, 0.1f, 1f, 10f, 60f, 120f, 500f)) {
            assertEquals(
                config.sliceForDepth(depth),
                FroxelReference.sliceForDepth(config, depth),
                "slice for depth $depth",
            )
        }
        val volumes =
            listOf(
                DensityVolume.HeightFog(
                    baseDensity = 0.02f,
                    heightFalloff = 0.1f,
                    baseHeight = 0f,
                    albedo = Vec3(0.8f, 0.85f, 0.9f),
                    emission = Vec3.ZERO,
                ),
                DensityVolume.Sphere(
                    center = Vec3(0f, 1f, -5f),
                    radius = 2f,
                    density = 0.1f,
                    softness = 0.5f,
                ),
            )
        val packedVolumes = FroxelPacking.packVolumes(volumes)
        assertEquals(volumes.size * FroxelPacking.VOLUME_FIELDS * 16, packedVolumes.size)
        val lights =
            listOf(
                VolumetricLight.Directional(
                    directionToLight = Vec3(0.5f, 1f, 0.35f).normalized(),
                    radiance = Vec3(3f, 3f, 3f),
                ),
                VolumetricLight.Point(
                    position = Vec3(0f, 2f, -3f),
                    radiance = Vec3(5f, 2f, 1f),
                    range = 10f,
                ),
            )
        val packedLights = FroxelPacking.packLights(lights)
        assertEquals(lights.size * FroxelPacking.LIGHT_FIELDS * 16, packedLights.size)
        val composite =
            FroxelReference.compositePixel(Vec3(1f, 0f, 0f), Vec3(0f, 0.5f, 0f), 0.25f, 2f)
        assertEquals(0.25f, composite.x, 1e-6f)
        assertEquals(1f, composite.y, 1e-6f)
        for (cosTheta in listOf(-1f, -0.5f, 0f, 0.5f, 1f)) {
            assertEquals(
                PhaseFunction.henyeyGreenstein(cosTheta, 0.3f),
                FroxelReference.phase(cosTheta, 0.3f),
                1e-6f,
            )
        }
    }

    @Test
    public fun decalReferenceMatchesStackWeight() {
        val material =
            DecalMaterial(
                albedo = Color(1f, 0f, 0f),
                roughness = 0.5f,
                metallic = 0f,
                emissive = Vec3.ZERO,
                normalStrength = 1f,
                opacity = 0.8f,
            )
        val decal =
            ProjectedDecal.facing(
                id = 1,
                center = Vec3(0f, 0f, 0f),
                surfaceNormal = Vec3(0f, 1f, 0f),
                size = Vec3(2f, 2f, 1f),
                material = material,
            )
        val stack = DecalStack(listOf(decal))
        val packed = DecalPacking.packDecals(stack)
        assertEquals(DecalPacking.DECAL_FIELDS * 16, packed.size)
        val weight = decal.weightAt(Vec3(0f, 0f, 0f), Vec3(0f, 1f, 0f))
        assertTrue(weight > 0.5f, "center weight $weight")
        val applied =
            DecalReference.applyPixel(
                color = Vec3(0f, 0f, 1f),
                world = Vec3(0f, 0f, 0f),
                normal = Vec3(0f, 1f, 0f),
                stack = stack,
            )
        assertTrue(applied.x > 0.3f, "decal albedo not applied: $applied")
        assertTrue(applied.z < 1f, "base colour not blended: $applied")
        val outside =
            DecalReference.applyPixel(
                color = Vec3(0f, 0f, 1f),
                world = Vec3(10f, 0f, 0f),
                normal = Vec3(0f, 1f, 0f),
                stack = stack,
            )
        assertEquals(0f, outside.x, 1e-6f)
        assertEquals(1f, outside.z, 1e-6f)
    }

    @Test
    public fun virtualTextureLayoutEdgeCases() {
        for (width in listOf(640, 639, 129, 128, 127)) {
            val desc = VirtualTextureDesc(textureId = 1, width = width, height = 480, pageSize = 128)
            val layout = VtPageTableLayout(desc)
            var expectedTotal = 0
            for (mip in 0 until desc.mipLevels) {
                expectedTotal += desc.pageCount(mip)
                // Shader-side pagesX formula must equal the model's.
                val shaderPagesX = (desc.pagesX(0) + (1 shl mip) - 1) shr mip
                assertEquals(
                    desc.pagesX(mip),
                    shaderPagesX,
                    "pagesX width=$width mip=$mip",
                )
            }
            assertEquals(expectedTotal, layout.totalPages)
            assertEquals(desc.mipLevels * 4, layout.packOffsets().size)
            assertEquals(layout.totalPages * 4, layout.packPageTable(emptyMap()).size)
        }
        val desc = VirtualTextureDesc(textureId = 1, width = 1024, height = 1024, pageSize = 128)
        val layout = VtPageTableLayout(desc)
        val pageTable = layout.pageTable(mapOf(layout.pageIndex(2, 0, 0) to 7))
        assertEquals(8, pageTable[layout.pageIndex(2, 0, 0)])
        val samples =
            listOf(
                floatArrayOf(0.1f, 0.1f, 0f, 1f),
                floatArrayOf(0.1f, 0.1f, 0f, 1f),
                floatArrayOf(0.9f, 0.9f, 0f, 0f),
            )
        val (coverage, missing) = VtReference.analyzeFeedback(layout, pageTable, samples)
        assertEquals(2, coverage[layout.pageIndexAtUv(0.1f, 0.1f, 0)])
        assertEquals(2, missing[layout.pageIndexAtUv(0.1f, 0.1f, 0)])
        val resolved = VtReference.resolveSample(layout, pageTable, samples[0])
        assertEquals(7f, resolved[0], 1e-6f)
        assertEquals(2f, resolved[1], 1e-6f)
        val unresolved =
            VtReference.resolveSample(layout, IntArray(layout.totalPages), samples[0])
        assertEquals(-1f, unresolved[0], 1e-6f)
    }

    @Test
    public fun postSettingsAndJitterSequence() {
        assertTrue(PostStackSettings().anyPassEnabled)
        assertTrue(!PostStackSettings(taaEnabled = false).anyPassEnabled)
        assertTrue(PostStackSettings(taaEnabled = false, ssrEnabled = true).anyPassEnabled)
        val seen = mutableSetOf<Pair<Float, Float>>()
        for (frame in 0 until TaaSettings.JITTER_PERIOD) {
            val (x, y) = TaaSettings.jitterOffset(frame)
            assertTrue(x in -0.5f..0.5f && y in -0.5f..0.5f, "jitter ($x,$y) out of range")
            seen += x to y
        }
        assertEquals(TaaSettings.JITTER_PERIOD, seen.size)
        assertTrue(PostStackSettings().describe().isNotBlank())
    }

    @Test
    public fun jitteredViewProjectionShiftsClipSpace() {
        val camera = PbrCamera()
        val base = VulkanUniformPacking.jitteredViewProjection(camera, 1.5f, Vec2.ZERO)
        val plain = VulkanClipCorrection.viewProjection(camera, 1.5f)
        for (row in 0..3) {
            for (col in 0..3) {
                assertEquals(plain[row, col], base[row, col], 1e-6f)
            }
        }
        val jitter = Vec2(0.01f, -0.02f)
        val jittered = VulkanUniformPacking.jitteredViewProjection(camera, 1.5f, jitter)
        val point = Vec3(0.5f, 1f, -2f)
        val baseClip = clipOf(base, point)
        val jitteredClip = clipOf(jittered, point)
        assertEquals(baseClip[3], jitteredClip[3], 1e-5f)
        assertEquals(baseClip[0] + jitter.x * baseClip[3], jitteredClip[0], 1e-4f)
        // GL y-up jitter becomes a subtraction after the Vulkan flip.
        assertEquals(baseClip[1] - jitter.y * baseClip[3], jitteredClip[1], 1e-4f)
        assertEquals(baseClip[2], jitteredClip[2], 1e-5f)
    }

    private fun clipOf(
        matrix: Mat4,
        point: Vec3,
    ): FloatArray =
        FloatArray(4) { row ->
            matrix[row, 0] * point.x + matrix[row, 1] * point.y +
                matrix[row, 2] * point.z + matrix[row, 3]
        }

    @Test
    public fun shadowParamsPackingAndBlendMirror() {
        val scene = PbrScene.demo()
        val shadowFrame =
            ShadowFrameData(
                plans = emptyList(),
                splits = floatArrayOf(5f, 15f, 40f, 100f),
                enabled = true,
            )
        val packed =
            VulkanUniformPacking.packScene(
                scene,
                aspect = 1.5f,
                encodeSrgbInShader = false,
                shadows = shadowFrame,
            )
        val buffer = ByteBuffer.wrap(packed).order(ByteOrder.LITTLE_ENDIAN)
        val offset = VulkanShaderLayout.OFFSET_SHADOW_PARAMS
        assertEquals(VulkanUniformPacking.SHADOW_BLEND_FRACTION, buffer.getFloat(offset), 1e-6f)
        assertEquals(
            VulkanUniformPacking.SHADOW_SLOPE_BIAS_SCALE,
            buffer.getFloat(offset + 4),
            1e-6f,
        )
        assertEquals(VulkanUniformPacking.SHADOW_BIAS, buffer.getFloat(offset + 8), 1e-6f)
        val planner = ShadowCascadePlanner(cascadeCount = 4, atlasSize = 2048)
        val splits = floatArrayOf(5f, 15f, 40f, 100f)
        assertEquals(0 to 0f, planner.cascadeBlend(1f, splits))
        val (index, weight) = planner.cascadeBlend(4.9f, splits)
        assertEquals(0, index)
        assertTrue(weight > 0.5f, "blend weight near split: $weight")
        assertEquals(3 to 0f, planner.cascadeBlend(90f, splits))
    }

    @Test
    public fun particleHashAndSpawnAreDeterministicAndInRange() {
        for (index in 0 until 256) {
            for (stream in 0 until 8) {
                val value = ParticleHashRng.stream(index, frameSeed = 7, stream = stream, configSeed = 1337)
                assertTrue(value in 0f..1f, "rand01 out of range: $value")
                assertEquals(
                    value,
                    ParticleHashRng.stream(index, frameSeed = 7, stream = stream, configSeed = 1337),
                    0f,
                )
            }
        }
        for (shape in EmitterShape.entries) {
            val config = ParticleEmitterConfig(shape = shape, capacity = 128)
            for (index in 0 until 128) {
                val particle =
                    ParticleEmissionReference.spawnParticle(config, Vec3.ZERO, index, frameSeed = 3)
                assertTrue(particle.life in config.lifetimeMin..config.lifetimeMax)
                assertTrue(particle.size in config.sizeMin..config.sizeMax)
                val speed = particle.velocity.length()
                assertTrue(
                    speed >= config.speedMin - 1e-4f && speed <= config.speedMax + 1e-4f,
                    "speed $speed shape $shape",
                )
                assertTrue(abs(particle.position.x) <= 1f && abs(particle.position.y) <= 1f)
            }
        }
        val budget =
            ParticleEmissionReference.BudgetAccumulator(
                ParticleEmitterConfig(emissionRate = 240f, capacity = 4096),
            )
        var total = 0
        repeat(60) { total += budget.budgetFor(1f / 60f) }
        assertTrue(total in 235..245, "one second of emission: $total")
        assertEquals(4096, budget.budgetFor(100f).coerceAtMost(4096))
    }

    @Test
    public fun billboardCornersAndFade() {
        val expectedX = listOf(-1f, 1f, -1f, -1f, 1f, 1f)
        val expectedY = listOf(-1f, -1f, 1f, 1f, -1f, 1f)
        for (vertex in 0 until 6) {
            assertEquals(expectedX[vertex], ParticleBillboardShaders.cornerX(vertex), 0f)
            assertEquals(expectedY[vertex], ParticleBillboardShaders.cornerY(vertex), 0f)
        }
        assertEquals(0f, ParticleBillboardShaders.fadeAlpha(0f, 0.35f), 1e-6f)
        assertEquals(0.5f, ParticleBillboardShaders.fadeAlpha(0.175f, 0.35f), 1e-6f)
        assertEquals(1f, ParticleBillboardShaders.fadeAlpha(2f, 0.35f), 1e-6f)
    }

    @Test
    public fun glShadowWiringIsPresentInShaders() {
        val fragment = GlslShaders.PBR_FRAGMENT
        for (uniform in listOf(
            "uShadowAtlas",
            "uCascadeViewProjection",
            "uCascadeUvRect",
            "uCascadeSplits",
            "uShadowParams",
            "uShadowEnabled",
        )) {
            assertTrue(uniform in fragment, "PBR fragment missing $uniform")
        }
        assertTrue("shadowFactor" in fragment)
        val vertex =
            GlslShaders.sourceFor(
                BuiltinProgram.SHADOW_DEPTH,
                dev.ma3d.renderpbr.ShaderStage.VERTEX,
            )
        assertTrue("uCascadeViewProjection" in vertex)
        assertEquals(4, GlShadowConfig().cascadeCount)
        assertTrue(GlShadowConfig().describe().isNotBlank())
    }
}

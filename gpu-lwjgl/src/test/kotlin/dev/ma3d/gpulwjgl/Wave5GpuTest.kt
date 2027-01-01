package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import dev.ma3d.renderpbr.PointLight
import dev.ma3d.renderpbr.SpirvParser
import org.lwjgl.vulkan.VK10
import kotlin.math.abs
import kotlin.math.tan
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave-5 GPU depth tests: compute opcode root cause, ladder planning,
 * frame graph, clustered lights, shadow cascades, culling, particles
 * and the post chain. All CPU-verifiable; native dispatch lives in
 * [VulkanNativeTest] with honest skips.
 */
public class Wave5GpuTest {
    // ----- compute root cause + ladder -----

    @Test
    public fun gradientShaderEmitsOpImageWrite99() {
        for (format in listOf(
            VulkanComputeShaders.IMAGE_FORMAT_RGBA16F,
            VulkanComputeShaders.IMAGE_FORMAT_RGBA8,
        )) {
            for (api in listOf(VulkanVersion(1, 0, 0), VulkanVersion(1, 3, 0))) {
                val words = VulkanComputeShaders.gradient(api, format, 64f, 48f)
                val instructions = SpirvParser.parse(words)
                val writes =
                    instructions.filter { it.opcode == SpirvAssembler.OP_IMAGE_WRITE }
                assertEquals(1, writes.size, "exactly one OpImageWrite (99)")
                assertEquals(3, writes[0].operands.size)
                assertTrue(
                    instructions.none {
                        it.opcode == SpirvAssembler.OP_IMAGE_READ && it.operands.size < 4
                    },
                    "no malformed OpImageRead (98) write encoding",
                )
                assertEquals(
                    emptyList(),
                    VulkanShaders.validate(words),
                    "gradient module must validate (format=$format api=$api)",
                )
            }
        }
    }

    @Test
    public fun validatorRejectsWave4OpcodeEncoding() {
        val words = VulkanComputeShaders.gradient(VulkanVersion(1, 0, 0), 2, 64f, 48f)
        // Re-encode the write as opcode 98, exactly the wave-4 bug.
        val broken = words.copyOf()
        for (index in broken.indices) {
            if ((broken[index] and 0xFFFF) == SpirvAssembler.OP_IMAGE_WRITE) {
                broken[index] = (broken[index] and 0xFFFF0000.toInt()) or SpirvAssembler.OP_IMAGE_READ
            }
        }
        val errors = VulkanShaders.validate(broken)
        assertTrue(
            errors.any { it.contains("OpImageWrite (99)") },
            "validator must name the fix, got $errors",
        )
    }

    @Test
    public fun gradientDeclaresNonReadableWhenWriteOnly() {
        val writeOnly = VulkanComputeShaders.gradient(VulkanVersion(1, 0, 0), 2, 64f, 48f, writeOnly = true)
        val decorations =
            SpirvParser
                .parse(writeOnly)
                .filter { it.opcode == 71 } // OpDecorate
                .map { it.operands[1] }
        assertTrue(
            VulkanComputeShaders.DECORATION_NON_READABLE in decorations,
            "write-only image must carry NonReadable",
        )
        assertFalse(
            VulkanComputeShaders.DECORATION_NON_WRITABLE in decorations,
            "NonWritable would forbid the write",
        )
        val undecorated =
            VulkanComputeShaders.gradient(VulkanVersion(1, 0, 0), 2, 64f, 48f, writeOnly = false)
        val plainDecorations =
            SpirvParser
                .parse(undecorated)
                .filter { it.opcode == 71 }
                .map { it.operands[1] }
        assertFalse(VulkanComputeShaders.DECORATION_NON_READABLE in plainDecorations)
    }

    @Test
    public fun computeLadderOrderAndFiltering() {
        val full =
            ComputeLadder.candidates(
                deviceApiVersion = VulkanVersion(1, 3, 0),
                extendedFormatsEnabled = true,
                rgba16fStorageAndTransfer = true,
                rgba8StorageAndTransfer = true,
            )
        assertEquals(VK10.VK_FORMAT_R16G16B16A16_SFLOAT, full[0].vkFormat)
        assertEquals(VulkanVersion(1, 3, 0), full[0].apiVersion)
        assertTrue(full[0].writeOnly)
        assertEquals(VulkanVersion(1, 0, 0), full[1].apiVersion)
        assertEquals(VK10.VK_FORMAT_R8G8B8A8_UNORM, full[2].vkFormat)
        assertFalse(full.last().writeOnly, "undecorated variant is the last resort")
        assertEquals(full.size, full.distinct().size)

        // Without the extended-formats feature Rgba8 is never declared.
        val noExtended =
            ComputeLadder.candidates(VulkanVersion(1, 2, 0), false, true, true)
        assertTrue(noExtended.all { it.vkFormat == VK10.VK_FORMAT_R16G16B16A16_SFLOAT })

        // Nothing supported: empty ladder, diagnostics say so.
        assertTrue(ComputeLadder.candidates(VulkanVersion(1, 0, 0), false, false, false).isEmpty())

        // A 1.0 device dedupes device-level and legacy candidates.
        val legacy = ComputeLadder.candidates(VulkanVersion(1, 0, 0), true, true, true)
        assertEquals(legacy.size, legacy.distinct().size)
        assertTrue(legacy.size < full.size)
    }

    @Test
    public fun computeBarriersArePreciseAndValid() {
        for (plan in listOf(
            ComputeBarriers.beforeDispatch(),
            ComputeBarriers.beforeReadback(),
            ComputeBarriers.beforeSampling(),
            ComputeBarriers.betweenDispatches(),
        )) {
            assertEquals(emptyList(), ComputeBarriers.validate(plan), "plan $plan")
        }
        val before = ComputeBarriers.beforeDispatch()
        assertEquals(VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, before.dstStageMask)
        assertEquals(VK10.VK_ACCESS_SHADER_WRITE_BIT, before.dstAccessMask)
        val after = ComputeBarriers.beforeReadback()
        assertEquals(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT, after.dstStageMask)
        assertEquals(VK10.VK_ACCESS_TRANSFER_READ_BIT, after.dstAccessMask)
    }

    @Test
    public fun computeDiagnosticsDescribeAttempts() {
        val candidate =
            ComputeCandidate(
                VK10.VK_FORMAT_R16G16B16A16_SFLOAT,
                VulkanComputeShaders.IMAGE_FORMAT_RGBA16F,
                VulkanVersion(1, 3, 0),
                writeOnly = true,
            )
        val diagnostics =
            ComputeDiagnostics(
                deviceName = "llvmpipe",
                deviceApiVersion = VulkanVersion(1, 3, 0),
                extendedFormatsEnabled = true,
                rgba16fStorageAndTransfer = true,
                rgba8StorageAndTransfer = true,
                attempts =
                    listOf(
                        ComputeAttempt(
                            candidate,
                            ComputeStage.PIPELINE_CREATION,
                            VK10.VK_ERROR_UNKNOWN,
                            "vkCreateComputePipelines failed",
                        ),
                    ),
            )
        assertTrue(diagnostics.allRejectedAtCreation)
        assertFalse(diagnostics.succeeded)
        assertTrue(diagnostics.describe().contains("llvmpipe"))
        assertTrue(diagnostics.describe().contains("PIPELINE_CREATION"))
        assertEquals(
            ComputeStage.PIPELINE_CREATION,
            ComputeLadder.stageForOperation("vkCreateComputePipelines(device='x')"),
        )
        assertEquals(
            ComputeStage.SHADER_MODULE,
            ComputeLadder.stageForOperation("vkCreateShaderModule(label='x')"),
        )
    }

    // ----- frame graph -----

    @Test
    public fun standardFrameGraphCompilesWithBarriers() {
        val compiled = StandardFrameGraph.build(1920, 1080).compile()
        val names = compiled.orderedPasses.map { it.name }
        assertTrue(names.indexOf("shadowCascades") < names.indexOf("opaquePbr"))
        assertTrue(names.indexOf("clusterAssign") < names.indexOf("opaquePbr"))
        assertTrue(names.indexOf("depthPrepass") < names.indexOf("opaquePbr"))
        assertTrue(names.indexOf("particleSimulate") < names.indexOf("particleRender"))
        assertTrue(names.indexOf("opaquePbr") < names.indexOf("postComposite"))
        assertEquals("present", names.last())
        assertTrue(compiled.culledPasses.isEmpty(), "standard graph culls nothing: ${compiled.culledPasses}")
        // hdrColor: color-write -> compute-read needs a layout barrier.
        val hdrBarriers = compiled.barriers.filter { it.resource == "hdrColor" }
        assertTrue(hdrBarriers.size >= 2)
        assertTrue(
            hdrBarriers.any {
                it.oldLayout == VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL &&
                    it.newLayout == VK10.VK_IMAGE_LAYOUT_GENERAL
            },
            "hdrColor color->general barrier missing: $hdrBarriers",
        )
        assertTrue(compiled.peakTransientBytes <= compiled.unaliasedTransientBytes)
        assertTrue(compiled.estimatedMicros > 0)
        assertTrue(compiled.describe().contains("frame graph"))
    }

    @Test
    public fun frameGraphCullsUnusedPasses() {
        val graph = RenderGraph()
        graph.colorTarget("used", 64, 64)
        graph.colorTarget("unused", 64, 64)
        graph.resource(
            GraphResource("swapchain", GraphResourceKind.COLOR_IMAGE, imported = true),
        )
        graph.pass(
            GraphPass(
                name = "drawUsed",
                writes = listOf(GraphUse("used", GraphAccess.COLOR_WRITE)),
            ),
        )
        graph.pass(
            GraphPass(
                name = "drawUnused",
                writes = listOf(GraphUse("unused", GraphAccess.COLOR_WRITE)),
            ),
        )
        graph.pass(
            GraphPass(
                name = "present",
                reads = listOf(GraphUse("used", GraphAccess.TRANSFER_READ)),
                writes = listOf(GraphUse("swapchain", GraphAccess.PRESENT)),
                hasSideEffects = true,
            ),
        )
        val compiled = graph.compile()
        assertEquals(listOf("drawUnused"), compiled.culledPasses)
        assertEquals(listOf("drawUsed", "present"), compiled.orderedPasses.map { it.name })
    }

    @Test
    public fun frameGraphValidationCatchesBadUses() {
        val graph = RenderGraph()
        graph.depthTarget("depth", 64, 64)
        graph.pass(
            GraphPass(
                name = "bad",
                reads = listOf(GraphUse("missing", GraphAccess.SHADER_READ)),
                writes = listOf(GraphUse("depth", GraphAccess.COLOR_WRITE)),
                hasSideEffects = true,
            ),
        )
        val errors = graph.validate()
        assertTrue(errors.any { it.contains("undeclared") }, "$errors")
        assertTrue(errors.any { it.contains("color-writes") }, "$errors")
    }

    @Test
    public fun frameGraphAliasingSharesDeadTransients() {
        val graph = RenderGraph()
        graph.storageImage("a", 256, 256)
        graph.storageImage("b", 256, 256)
        graph.storageImage("mid", 256, 256)
        graph.storageImage("out", 256, 256)
        graph.pass(
            GraphPass("writeA", writes = listOf(GraphUse("a", GraphAccess.COMPUTE_WRITE))),
        )
        graph.pass(
            GraphPass(
                "aToOut",
                reads = listOf(GraphUse("a", GraphAccess.COMPUTE_READ)),
                writes = listOf(GraphUse("mid", GraphAccess.COMPUTE_WRITE)),
                hasSideEffects = true,
            ),
        )
        graph.pass(
            GraphPass(
                "writeB",
                reads = listOf(GraphUse("mid", GraphAccess.COMPUTE_READ)),
                writes = listOf(GraphUse("b", GraphAccess.COMPUTE_WRITE)),
            ),
        )
        graph.pass(
            GraphPass(
                "bToOut",
                reads = listOf(GraphUse("b", GraphAccess.COMPUTE_READ)),
                writes = listOf(GraphUse("out", GraphAccess.COMPUTE_WRITE)),
                hasSideEffects = true,
            ),
        )
        val compiled = graph.compile()
        // a dies before b is born: they share a block, peak < unaliased.
        assertTrue(
            compiled.peakTransientBytes < compiled.unaliasedTransientBytes,
            "aliasing must save memory: ${compiled.describe()}",
        )
        val shared =
            compiled.aliasBlocks.any { block ->
                "a" in block.resources && "b" in block.resources
            }
        assertTrue(shared, "a and b should alias: ${compiled.aliasBlocks}")
    }

    // ----- clustered lights -----

    @Test
    public fun clusterGridDepthSlicesAreExponential() {
        val config = ClusterGridConfig(near = 0.1f, far = 200f, depthSlices = 24)
        assertEquals(0.1f, config.sliceDepth(0), 1e-6f)
        assertEquals(200f, config.sliceDepth(24), 1e-3f)
        val firstThickness = config.sliceDepth(1) - config.sliceDepth(0)
        val lastThickness = config.sliceDepth(24) - config.sliceDepth(23)
        assertTrue(lastThickness > firstThickness * 50f, "slices must grow with depth")
        for (slice in 0 until 24) {
            val mid = (config.sliceDepth(slice) + config.sliceDepth(slice + 1)) * 0.5f
            assertEquals(slice, config.sliceForDepth(mid))
        }
        assertEquals(16 * 9 * 24, config.clusterCount)
    }

    @Test
    public fun clusterAssignmentMatchesAllLightsRadiance() {
        val config = ClusterGridConfig(tilesX = 16, tilesY = 9, depthSlices = 24, near = 0.1f, far = 100f)
        val grid = ClusterGrid(config, fovYRadians = 1.0f, aspect = 16f / 9f)
        val random = DeterministicRandom(42)
        val lights =
            List(120) {
                ClusterLight(
                    position =
                        Vec3(
                            random.range(-12f, 12f),
                            random.range(-6f, 6f),
                            random.range(-40f, -2f),
                        ),
                    color = Color(1f, 0.9f, 0.8f),
                    intensity = random.range(2f, 20f),
                    radius = random.range(2f, 9f),
                )
            }
        // Camera at origin looking down -Z: view matrix is identity.
        val assignment = ClusteredLighting.assign(grid, lights, Mat4.IDENTITY)
        assertTrue(assignment.totalAssignments > 0)
        assertTrue(assignment.maxLightsInAnyCluster <= config.maxLightsPerCluster)
        // A point at screen centre, depth 10: its cluster must contain
        // every light that can reach it.
        val point = Vec3(0f, 0f, -10f)
        val cluster = config.clusterForFragment(0.5f, 0.5f, 10f)
        val fromCluster =
            ClusteredLighting.radianceFromCluster(
                lights,
                assignment.clusterLights[cluster],
                point,
                Vec3.UNIT_Z,
            )
        val fromAll = ClusteredLighting.radianceFromAllLights(lights, point, Vec3.UNIT_Z)
        assertEquals(fromAll.x, fromCluster.x, 1e-4f)
        assertEquals(fromAll.y, fromCluster.y, 1e-4f)
        assertEquals(fromAll.z, fromCluster.z, 1e-4f)
        // Packing round-trips.
        val packed = ClusteredLighting.packClusterIndices(assignment)
        assertEquals(config.indexBufferBytes, packed.size.toLong())
        val unpacked = ClusteredLighting.unpackClusterIndices(packed, config)
        for (index in unpacked.indices) {
            assertTrue(
                unpacked[index].contentEquals(assignment.clusterLights[index]),
                "cluster $index round-trip",
            )
        }
        val lightBytes = ClusteredLighting.packLights(lights, Mat4.IDENTITY)
        assertEquals(lights.size * ClusteredLighting.LIGHT_STRIDE_BYTES, lightBytes.size)
    }

    @Test
    public fun clusterOverflowIsCountedNotDroppedSilently() {
        val config =
            ClusterGridConfig(tilesX = 2, tilesY = 2, depthSlices = 2, near = 0.1f, far = 50f, maxLightsPerCluster = 4)
        val grid = ClusterGrid(config, fovYRadians = 1.2f, aspect = 1f)
        val lights =
            List(40) {
                ClusterLight(Vec3(0f, 0f, -5f), Color.WHITE, intensity = 10f, radius = 6f)
            }
        val assignment = ClusteredLighting.assign(grid, lights, Mat4.IDENTITY)
        assertTrue(assignment.overflowTotal > 0, "overflow must be reported")
        assertEquals(4, assignment.maxLightsInAnyCluster)
        assertTrue(assignment.describe().contains("overflow="))
    }

    @Test
    public fun pointLightInfluenceRadius() {
        val light = PointLight(position = Vec3.ZERO, intensity = 25f, range = 0f)
        val cluster = ClusterLight.fromPointLight(light)
        // sqrt(25 / (1/256)) = 80.
        assertEquals(80f, cluster.radius, 0.01f)
        val ranged = ClusterLight.fromPointLight(light.copy(range = 12f))
        assertEquals(12f, ranged.radius, 0.01f)
    }

    // ----- shadow cascades -----

    @Test
    public fun shadowAtlasLayoutQuadrants() {
        val layout = ShadowAtlasLayout(cascadeCount = 4, atlasSize = 4096)
        assertEquals(2, layout.columns)
        assertEquals(2, layout.rows)
        val rects = layout.allRects()
        assertEquals(4, rects.size)
        // Quadrants do not overlap and stay inside the atlas.
        for (rect in rects) {
            assertTrue(rect.x >= 0 && rect.y >= 0)
            assertTrue(rect.x + rect.size <= 4096 && rect.y + rect.size <= 4096)
            assertTrue(rect.uvScale in 0.4f..0.5f)
        }
        val single = ShadowAtlasLayout(cascadeCount = 1, atlasSize = 2048)
        assertTrue(single.cascadeSize > 2000)
        val eight = ShadowAtlasLayout(cascadeCount = 8, atlasSize = 8192)
        assertEquals(4, eight.columns)
        assertEquals(2, eight.rows)
    }

    @Test
    public fun shadowCascadePlanCullsCastersAndPacks() {
        val planner = ShadowCascadePlanner(cascadeCount = 4, atlasSize = 4096)
        val casters =
            listOf(
                CasterBounds(Vec3(0f, 1f, -5f), 1f),
                CasterBounds(Vec3(0f, 1f, -30f), 2f),
                CasterBounds(Vec3(500f, 1f, -5f), 1f),
            )
        val plans =
            planner.plan(
                near = 0.1f,
                far = 120f,
                cameraPosition = Vec3(0f, 2f, 0f),
                cameraForward = Vec3(0f, 0f, -1f),
                cameraRight = Vec3.UNIT_X,
                cameraUp = Vec3.UP,
                tanHalfFovY = tan(0.45f),
                aspect = 16f / 9f,
                lightDirection = Vec3(0.4f, 1f, 0.3f),
                casters = casters,
            )
        assertEquals(4, plans.size)
        // The far-away caster is culled from every cascade.
        assertTrue(plans.all { 2 !in it.casterIndices.toList() })
        // Near caster appears in the first cascade.
        assertTrue(0 in plans[0].casterIndices.toList())
        val splits = planner.splits(0.1f, 120f)
        assertTrue(ShadowCascadeMetrics.splitsMonotonic(splits))
        assertEquals(120f, splits.last(), 1e-3f)
        val packed = ShadowUniformPacking.pack(plans, splits, atlasSize = 4096)
        assertEquals(ShadowUniformPacking.BLOCK_BYTES, packed.size)
        assertTrue(ShadowUniformPacking.unpackSplits(packed, 4).contentEquals(splits))
        // Blend factor ramps inside the last part of a cascade.
        val (index, factor) = planner.cascadeBlend(splits[0] * 0.99f, splits)
        assertEquals(0, index)
        assertTrue(factor > 0.5f, "blend near split: $factor")
        val (_, earlyFactor) = planner.cascadeBlend(splits[0] * 0.3f, splits)
        assertEquals(0f, earlyFactor)
    }

    @Test
    public fun shadowPcfAndPcssReference() {
        val size = 64
        val depth = FloatArray(size * size) { 0.5f }
        // Receiver behind the occluder plane: fully shadowed.
        val shadowed =
            ShadowKernels.samplePcf(depth, size, dev.ma3d.math.Vec2(0.5f, 0.5f), 0.8f, 0.001f)
        assertEquals(0f, shadowed)
        // Receiver in front: fully lit.
        val lit =
            ShadowKernels.samplePcf(depth, size, dev.ma3d.math.Vec2(0.5f, 0.5f), 0.2f, 0.001f)
        assertEquals(1f, lit)
        // Outside the map: lit (no shadow data).
        assertEquals(
            1f,
            ShadowKernels.samplePcf(depth, size, dev.ma3d.math.Vec2(1.5f, 0.5f), 0.8f, 0.001f),
        )
        val pcss =
            ShadowKernels.samplePcss(depth, size, dev.ma3d.math.Vec2(0.5f, 0.5f), 0.8f, 0.001f)
        assertEquals(0f, pcss)
        // Bias grows with cascade index.
        assertTrue(
            ShadowBias.forCascade(3).normalOffsetTexels >
                ShadowBias.forCascade(0).normalOffsetTexels,
        )
        assertEquals(ShadowQuality.ULTRA, ShadowQuality.forBudget(300_000_000L))
        assertEquals(ShadowQuality.LOW, ShadowQuality.forBudget(1L))
    }

    // ----- culling -----

    @Test
    public fun frustumFromCameraAndMatrixAgree() {
        val camera = PbrCamera(position = Vec3(0f, 0f, 0f), target = Vec3(0f, 0f, -1f))
        val viewProjection = camera.viewProjection(16f / 9f)
        val fromMatrix = Frustum.fromViewProjection(viewProjection)
        assertTrue(fromMatrix.containsPoint(Vec3(0f, 0f, -10f)))
        assertFalse(fromMatrix.containsPoint(Vec3(0f, 0f, 10f)))
        assertFalse(fromMatrix.containsPoint(Vec3(100f, 0f, -10f)))
        assertTrue(fromMatrix.intersectsSphere(Vec3(0f, 0f, -10f), 1f))
        assertFalse(fromMatrix.intersectsSphere(Vec3(0f, 0f, 10f), 1f))
        val fromCamera =
            Frustum.fromCamera(
                position = Vec3.ZERO,
                forward = Vec3(0f, 0f, -1f),
                right = Vec3.UNIT_X,
                up = Vec3.UP,
                fovYRadians = camera.fovYRadians,
                aspect = 16f / 9f,
                near = camera.near,
                far = camera.far,
            )
        assertTrue(fromCamera.containsPoint(Vec3(0f, 0f, -10f)))
        assertFalse(fromCamera.containsPoint(Vec3(0f, 0f, 10f)))
        assertFalse(fromCamera.containsPoint(Vec3(100f, 0f, -10f)))
        assertFalse(fromCamera.containsPoint(Vec3(0f, 100f, -10f)))
    }

    @Test
    public fun visibilityCullerSortsAndCompacts() {
        val frustum =
            Frustum.fromCamera(
                Vec3.ZERO,
                Vec3(0f, 0f, -1f),
                Vec3.UNIT_X,
                Vec3.UP,
                fovYRadians = 1.0f,
                aspect = 1.5f,
                near = 0.1f,
                far = 200f,
            )

        fun instance(
            id: Int,
            z: Float,
            transparent: Boolean = false,
        ): CullInstance =
            CullInstance(
                id = id,
                boundsMin = Vec3(-0.5f, -0.5f, z - 0.5f),
                boundsMax = Vec3(0.5f, 0.5f, z + 0.5f),
                indexCount = 36,
                transparent = transparent,
                lodIndexCounts = intArrayOf(3600, 900, 225),
            )
        val instances =
            listOf(
                instance(1, -30f),
                instance(2, -5f),
                instance(3, 10f), // behind camera: culled
                instance(4, -20f, transparent = true),
                instance(5, -8f, transparent = true),
            )
        val result =
            VisibilityCuller().cull(
                instances = instances,
                frustum = frustum,
                cameraPosition = Vec3.ZERO,
                cameraForward = Vec3(0f, 0f, -1f),
                tanHalfFovY = tan(0.5f),
            )
        assertEquals(5, result.tested)
        assertEquals(1, result.frustumCulled)
        assertEquals(4, result.visibleCount)
        // Opaque front-to-back, then transparent back-to-front.
        assertEquals(listOf(2, 1, 4, 5), result.draws.map { it.instanceId })
        val indirect = VisibilityCuller.packIndirectCommands(result.draws)
        val unpacked = VisibilityCuller.unpackIndirectCommands(indirect)
        assertEquals(4, unpacked.size)
        assertEquals(result.draws[0].indexCount, unpacked[0][0])
        assertEquals(1, unpacked[0][1])
    }

    @Test
    public fun lodSelectorHysteresis() {
        val selector = LodSelector()
        assertEquals(0, selector.select(0.9f, lodCount = 4))
        assertEquals(3, selector.select(0.01f, lodCount = 4))
        // Sitting just below the 0.5 boundary keeps LOD 0 with hysteresis.
        assertEquals(0, selector.select(0.49f, lodCount = 4, previousLod = 0))
        // Well below it switches.
        assertTrue(selector.select(0.40f, lodCount = 4, previousLod = 0) > 0)
    }

    @Test
    public fun hiZPyramidOcclusion() {
        val width = 64
        val height = 64
        // Wall at depth 5 covering the centre, background at 100.
        val depth =
            FloatArray(width * height) { index ->
                val x = index % width
                val y = index / width
                if (x in 16..47 && y in 16..47) 5f else 100f
            }
        val pyramid = HiZPyramid(width, height, depth)
        assertTrue(pyramid.mipCount >= 6)
        // Behind the wall: occluded.
        assertTrue(pyramid.isOccluded(24f, 24f, 40f, 40f, nearestDepth = 20f))
        // In front of the wall: visible.
        assertFalse(pyramid.isOccluded(24f, 24f, 40f, 40f, nearestDepth = 3f))
        // Beside the wall: visible.
        assertFalse(pyramid.isOccluded(0f, 0f, 8f, 8f, nearestDepth = 20f))
        assertEquals(
            HiZPyramid.mipSizes(64, 64).size,
            pyramid.mipCount,
        )
    }

    @Test
    public fun boundsMathTransformedCube() {
        val (min, max) =
            BoundsMath.transformedUnitCube(
                Transform(position = Vec3(1f, 2f, 3f), scale = Vec3(2f, 2f, 2f)),
            )
        assertEquals(Vec3(0f, 1f, 2f), min)
        assertEquals(Vec3(2f, 3f, 4f), max)
        assertEquals(8f, BoundsMath.aabbVolume(min, max), 1e-6f)
        assertTrue(BoundsMath.aabbsOverlap(min, max, Vec3(1f, 1f, 1f), Vec3(3f, 3f, 3f)))
    }

    // ----- particles -----

    @Test
    public fun particleSimulationIsDeterministic() {
        val config = ParticleEmitterConfig(capacity = 512, emissionRate = 300f)
        val first = ParticleSimulation(config)
        val second = ParticleSimulation(config)
        repeat(60) {
            first.step(1f / 60f)
            second.step(1f / 60f)
        }
        assertEquals(first.aliveCount, second.aliveCount)
        assertEquals(first.totalSpawned, second.totalSpawned)
        assertTrue(first.aliveCount > 50, "steady state should populate: ${first.aliveCount}")
        for (index in first.particles.indices) {
            assertEquals(first.particles[index].position, second.particles[index].position)
            assertEquals(first.particles[index].life, second.particles[index].life)
        }
        val bounds = first.aliveBounds()
        assertNotNull(bounds)
        val (offsets, totalAlive) = ParticleBufferLayout.compactionPlan(first.particles)
        assertEquals(first.aliveCount, totalAlive)
        assertEquals(ParticleBufferLayout.dispatchGroups(512), offsets.size)
        // Pack/unpack round-trip.
        val packed = ParticleBufferLayout.pack(first.particles)
        val unpacked = ParticleBufferLayout.unpack(packed, 512)
        assertEquals(first.particles[0].position, unpacked[0].position)
        assertEquals(first.particles[0].life, unpacked[0].life)
    }

    @Test
    public fun particleShaderValidates() {
        for (api in listOf(VulkanVersion(1, 0, 0), VulkanVersion(1, 3, 0))) {
            val words = ParticleComputeShader.integrate(api)
            assertEquals(
                emptyList(),
                VulkanShaders.validate(words),
                "particle integrate module must validate (api=$api)",
            )
            val instructions = SpirvParser.parse(words)
            assertTrue(
                instructions.any { it.opcode == SpirvAssembler.OP_TYPE_RUNTIME_ARRAY },
                "SSBO runtime array present",
            )
        }
        val push = ParticleComputeShader.pushConstants(0.016f, 0.1f, Vec3(0f, -9.8f, 0f), 1024)
        assertEquals(ParticleComputeShader.PUSH_CONSTANT_BYTES, push.size)
    }

    // ----- post chain -----

    @Test
    public fun bloomPlanSizesAndWeights() {
        val levels = BloomPlan.levels(1920, 1080, 5)
        assertEquals(5, levels.size)
        assertEquals(960, levels[0].width)
        assertEquals(540, levels[0].height)
        assertEquals(480, levels[1].width)
        val weightSum = levels.sumOf { it.weight.toDouble() }
        assertEquals(1.0, weightSum, 1e-5)
        assertTrue(BloomPlan.totalBytes(levels) > 0)
        // Prefilter: below threshold ~0, well above ~1.
        assertTrue(BloomPlan.prefilterWeight(0.2f, 1f, 0.5f) < 0.05f)
        assertTrue(BloomPlan.prefilterWeight(4f, 1f, 0.5f) > 0.7f)
        val tapWeight = BloomPlan.DOWNSAMPLE_TAPS.sumOf { it.third.toDouble() }
        assertEquals(1.0, tapWeight, 1e-6)
    }

    @Test
    public fun postChainCpuTonemapsAndBlooms() {
        val source = HdrImage(64, 64)
        for (y in 0 until 64) {
            for (x in 0 until 64) {
                source.set(x, y, 0.05f, 0.05f, 0.05f)
            }
        }
        // One very bright pixel: bloom must spread energy to neighbours.
        source.set(32, 32, 40f, 40f, 40f)
        val settings = PostChainSettings(bloomIntensity = 1.2f, grainStrength = 0f)
        val out = PostChainCpu.process(source, settings)
        assertEquals(64, out.width)
        val centre = out.pixel(32, 32)
        val neighbour = out.pixel(36, 32)
        val corner = out.pixel(2, 2)
        assertTrue(centre.r > 0.9f, "bright pixel tonemaps near white: $centre")
        assertTrue(
            neighbour.r > corner.r + 0.02f,
            "bloom spreads: neighbour=$neighbour corner=$corner",
        )
        // Identity settings on mid grey stay in a sane range.
        val grey = HdrImage(8, 8)
        for (index in grey.pixels.indices step 4) {
            grey.pixels[index] = 0.18f
            grey.pixels[index + 1] = 0.18f
            grey.pixels[index + 2] = 0.18f
            grey.pixels[index + 3] = 1f
        }
        val identity = PostChainCpu.process(grey, PostChainSettings.IDENTITY)
        val pixel = identity.pixel(4, 4)
        assertTrue(pixel.r in 0.3f..0.7f, "mid grey after ACES+sRGB: $pixel")
        // Auto-exposure reacts to a dark scene by raising exposure.
        val dark = HdrImage(16, 16)
        for (index in dark.pixels.indices step 4) {
            dark.pixels[index] = 0.001f
            dark.pixels[index + 1] = 0.001f
            dark.pixels[index + 2] = 0.001f
            dark.pixels[index + 3] = 1f
        }
        assertTrue(PostChainCpu.autoExposure(dark, previousExposure = 1f) > 1f)
    }

    @Test
    public fun postCompositeShaderValidates() {
        for (api in listOf(VulkanVersion(1, 0, 0), VulkanVersion(1, 3, 0))) {
            val words = PostCompositeShader.composite(apiVersion = api)
            assertEquals(
                emptyList(),
                VulkanShaders.validate(words),
                "post composite module must validate (api=$api)",
            )
            val instructions = SpirvParser.parse(words)
            assertEquals(
                1,
                instructions.count { it.opcode == SpirvAssembler.OP_IMAGE_WRITE },
            )
            assertEquals(
                1,
                instructions.count { it.opcode == SpirvAssembler.OP_IMAGE_READ },
            )
        }
        // Shader ACES matches the CPU curve shape.
        assertEquals(0f, PostCompositeShader.acesShaderValue(0f, 1f), 0.02f)
        assertTrue(PostCompositeShader.acesShaderValue(10f, 1f) > 0.9f)
        assertTrue(abs(PostCompositeShader.evFromExposure(PostCompositeShader.exposureFromEv(2f)) - 2f) < 1e-4f)
        val packed = PostUniformPacking.pack(PostChainSettings(), frameIndex = 7)
        assertEquals(PostUniformPacking.BLOCK_BYTES, packed.size)
    }

    @Test
    public fun taaJitterAndResolve() {
        val offsets = (0 until TaaSettings.JITTER_PERIOD).map { TaaSettings.jitterOffset(it) }
        assertTrue(offsets.all { it.first in -0.5f..0.5f && it.second in -0.5f..0.5f })
        assertEquals(offsets.size, offsets.distinct().size)
        val resolved =
            TaaSettings.resolvePixel(
                current = floatArrayOf(0.5f, 0.5f, 0.5f),
                history = floatArrayOf(10f, -5f, 0.5f),
                neighbourhoodMin = floatArrayOf(0.4f, 0.4f, 0.4f),
                neighbourhoodMax = floatArrayOf(0.6f, 0.6f, 0.6f),
            )
        assertTrue(resolved.all { it in 0.4f..0.6f }, "history clamped: ${resolved.toList()}")
        assertTrue(TaaSettings.historyValid(0.5f, 0.5f))
        assertFalse(TaaSettings.historyValid(1.5f, 0.5f))
    }

    @Test
    public fun viewportSizingQuantization() {
        assertEquals(640 to 480, ViewportSizingGpu.allocationSize(640, 480, ResizePolicy.EXACT))
        val (width, height) = ViewportSizingGpu.allocationSize(641, 481, ResizePolicy.QUANTIZED_64)
        assertEquals(704, width)
        assertEquals(512, height)
        assertTrue(ViewportSizingGpu.fits(704, 512, 650, 500, ResizePolicy.QUANTIZED_64))
        assertFalse(ViewportSizingGpu.fits(704, 512, 800, 500, ResizePolicy.QUANTIZED_64))
        assertEquals(
            ViewportSizingGpu.MAX_WIDTH,
            ViewportSizingGpu.clamp(99_999, 10).first,
        )
    }
}

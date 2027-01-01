package dev.ma3d.gpulwjgl

import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.PointLight
import dev.ma3d.renderpbr.SpotLight
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Wave6GpuTest {
    @Test
    public fun particleShaderHasNoNestedBlockAndValidates() {
        for (api in listOf(VulkanVersion(1, 0, 0), VulkanVersion(1, 1, 0), VulkanVersion(1, 3, 0))) {
            val words = ParticleComputeShader.integrate(api)
            val errors = VulkanShaders.validate(words)
            assertTrue(errors.isEmpty(), "particle shader api=$api errors=$errors")
        }
    }

    @Test
    public fun validatorRejectsNestedBlockStruct() {
        // Hand-build the old (broken) shape: Block struct containing a
        // runtime array of another Block struct.
        val module = SpirvAssembler()
        module.capability(dev.ma3d.renderpbr.SpirvEnum.CAPABILITY_SHADER)
        val floatType = module.typeFloat()
        val vec4Type = module.typeVector(floatType, 4)
        val inner = module.typeStruct(listOf(vec4Type, vec4Type))
        module.decorate(inner, dev.ma3d.renderpbr.SpirvEnum.DECORATION_BLOCK)
        val array = module.typeRuntimeArray(inner)
        module.decorate(array, 6, 32)
        val outer = module.typeStruct(listOf(array))
        module.decorate(outer, dev.ma3d.renderpbr.SpirvEnum.DECORATION_BLOCK)
        val variable =
            module.globalVariable(dev.ma3d.renderpbr.SpirvEnum.STORAGE_BUFFER, outer, "buf")
        module.decorate(variable, dev.ma3d.renderpbr.SpirvEnum.DECORATION_DESCRIPTOR_SET, 0)
        module.decorate(variable, dev.ma3d.renderpbr.SpirvEnum.DECORATION_BINDING, 0)
        val function = module.function("main")
        module.entryPoint(
            dev.ma3d.renderpbr.SpirvEnum.EXEC_GL_COMPUTE,
            function.functionId,
            "main",
            listOf(variable),
        )
        module.executionMode(function.functionId, dev.ma3d.renderpbr.SpirvEnum.MODE_LOCAL_SIZE, 64, 1, 1)
        function.label()
        function.returnVoid()
        function.finish()
        val errors = VulkanShaders.validate(module.build())
        assertTrue(
            errors.any { it.contains("nested Block") },
            "expected nested Block rejection, got $errors",
        )
    }

    @Test
    public fun particleCpuReferenceMatchesShaderMath() {
        val particles =
            arrayOf(
                Particle(position = Vec3(0f, 1f, 0f), life = 1f, velocity = Vec3(1f, 0f, 0f), size = 0.1f),
                Particle(position = Vec3(5f, 5f, 5f), life = 0f, velocity = Vec3(9f, 9f, 9f)),
            )
        val result =
            VulkanParticleCompute.integrateCpuReference(
                particles,
                dt = 0.1f,
                drag = 0.5f,
                gravity = Vec3(0f, -10f, 0f),
            )
        // velocity = ((1,0,0) + (0,-1,0)) * 0.95; position += v*0.1
        assertEquals(0.95f, result[0].velocity.x, 1e-5f)
        assertEquals(-0.95f, result[0].velocity.y, 1e-5f)
        assertEquals(0.095f, result[0].position.x, 1e-5f)
        assertEquals(0.9f, result[0].life, 1e-5f)
        // Dead particle untouched.
        assertEquals(Vec3(5f, 5f, 5f), result[1].position)
    }

    @Test
    public fun clusteredFramePacksAndAssigns() {
        val scene =
            PbrScene(
                pointLights =
                    listOf(
                        PointLight(Vec3(0f, 1f, 0f), Color.WHITE, intensity = 10f, range = 8f),
                        PointLight(Vec3(3f, 1f, -2f), Color.RED, intensity = 5f, range = 6f),
                    ),
                spotLights =
                    listOf(
                        SpotLight(
                            Vec3(0f, 4f, 0f),
                            Vec3(0f, -1f, 0f),
                            innerConeRadians = 0.3f,
                            outerConeRadians = 0.6f,
                            intensity = 20f,
                            range = 10f,
                        ),
                    ),
                instances = PbrScene.demo().instances,
            )
        val frame = ClusteredPbr.prepareFrame(scene, aspect = 16f / 9f)
        assertEquals(3, frame.punctualCount)
        assertEquals(ClusteredPbrConfig.lightBufferBytes.toInt(), frame.lightBytes.size)
        assertEquals(ClusteredPbrConfig.indexBufferBytes.toInt(), frame.indexBytes.size)
        assertTrue(frame.assignment.totalAssignments > 0, frame.describe())
        // Deterministic: same inputs, byte-identical buffers.
        val again = ClusteredPbr.prepareFrame(scene, aspect = 16f / 9f)
        assertTrue(frame.lightBytes.contentEquals(again.lightBytes))
        assertTrue(frame.indexBytes.contentEquals(again.indexBytes))
        // Round-trip light records.
        val unpacked = ClusteredPbr.unpackLightsWorld(frame.lightBytes, 3)
        assertEquals(Vec3(0f, 1f, 0f), unpacked[0].position)
        assertTrue(unpacked[2].isSpot)
        // Index buffer round-trips through the existing unpacker.
        val indices =
            ClusteredLighting.unpackClusterIndices(frame.indexBytes, frame.assignment.config)
        assertEquals(frame.assignment.clusterLights.size, indices.size)
        assertEquals(
            frame.assignment.totalAssignments,
            indices.sumOf { it.size },
        )
    }

    @Test
    public fun clusteredAssignmentMatchesAllLightsReference() {
        val scene = PbrScene.demo()
        assertTrue(scene.punctualLightCount >= 3, "demo scene must exercise clustered lights")
        val aspect = 16f / 9f
        val frame = ClusteredPbr.prepareFrame(scene, aspect)
        // For points inside the frustum, cluster-filtered radiance must
        // equal all-lights radiance filtered by radius (assignment
        // invariant), at the fragment's own cluster.
        val camera = scene.camera
        val view = camera.viewMatrix()
        val lights = scene.clusterLights()
        for (point in listOf(Vec3(0f, 0.5f, 0f), Vec3(-1f, 1f, 0f), Vec3(1.5f, 0.2f, -1f))) {
            val viewPoint = view.transformPoint(point)
            val depth = -viewPoint.z
            if (depth <= 0f) continue
            // Project to UV with the same fov the grid uses.
            val tanHalf = kotlin.math.tan(camera.fovYRadians * 0.5f)
            val u = 0.5f + 0.5f * (viewPoint.x / (depth * tanHalf * aspect))
            val v = 0.5f - 0.5f * (viewPoint.y / (depth * tanHalf))
            if (u !in 0f..1f || v !in 0f..1f) continue
            val cluster = frame.assignment.config.clusterForFragment(u, v, depth)
            val fromCluster =
                ClusteredLighting.radianceFromCluster(
                    lights,
                    frame.assignment.clusterLights[cluster],
                    point,
                    Vec3.UP,
                )
            val fromAll =
                ClusteredLighting.radianceFromAllLights(lights, point, Vec3.UP)
            assertTrue(
                abs(fromCluster.x - fromAll.x) < 1e-4f &&
                    abs(fromCluster.y - fromAll.y) < 1e-4f &&
                    abs(fromCluster.z - fromAll.z) < 1e-4f,
                "point $point cluster=$fromCluster all=$fromAll",
            )
        }
    }

    @Test
    public fun pbrFragmentDeclaresClusteredBindingsAndValidates() {
        for (api in listOf(VulkanVersion(1, 0, 0), VulkanVersion(1, 3, 0))) {
            val words = VulkanShaders.pbrFragment(api)
            val errors = VulkanShaders.validate(words)
            assertTrue(errors.isEmpty(), "pbr fragment api=$api errors=$errors")
            val vertexErrors = VulkanShaders.validate(VulkanShaders.pbrVertex(api))
            assertTrue(vertexErrors.isEmpty(), "pbr vertex api=$api errors=$vertexErrors")
            val idErrors = VulkanShaders.validate(VulkanShaders.idFragment(api))
            assertTrue(idErrors.isEmpty(), "id fragment api=$api errors=$idErrors")
            val shadowErrors = VulkanShaders.validate(VulkanShaders.shadowVertex(api))
            assertTrue(shadowErrors.isEmpty(), "shadow vertex api=$api errors=$shadowErrors")
            val depthErrors = VulkanShaders.validate(VulkanShaders.depthOnlyFragment(api))
            assertTrue(depthErrors.isEmpty(), "depth fragment api=$api errors=$depthErrors")
        }
        val layout = VulkanSceneResources.descriptorLayoutDesc()
        val bindings = layout.bindings.associateBy { it.binding }
        assertEquals(
            DescriptorKind.STORAGE_BUFFER,
            bindings[VulkanShaderLayout.CLUSTER_LIGHTS_BINDING]?.kind,
        )
        assertEquals(
            DescriptorKind.STORAGE_BUFFER,
            bindings[VulkanShaderLayout.CLUSTER_INDICES_BINDING]?.kind,
        )
    }

    @Test
    public fun uniformPackingCarriesClusterParams() {
        val scene = PbrScene.demo()
        val bytes =
            VulkanUniformPacking.packScene(
                scene,
                aspect = 1.5f,
                encodeSrgbInShader = false,
                viewportWidth = 1280,
                viewportHeight = 720,
            )
        assertEquals(VulkanShaderLayout.UNIFORM_BLOCK_BYTES, bytes.size)
        val buffer =
            java.nio.ByteBuffer
                .wrap(bytes)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.position(VulkanShaderLayout.OFFSET_CLUSTER_GRID)
        assertEquals(VulkanShaderLayout.CLUSTER_TILES_X.toFloat(), buffer.float)
        assertEquals(VulkanShaderLayout.CLUSTER_TILES_Y.toFloat(), buffer.float)
        buffer.position(VulkanShaderLayout.OFFSET_CLUSTER_DEPTH + 12)
        assertEquals(scene.punctualLightCount.toFloat(), buffer.float)
        buffer.position(VulkanShaderLayout.OFFSET_VIEWPORT)
        assertEquals(1280f, buffer.float)
        assertEquals(720f, buffer.float)
        // Push constants carry the instance id in material.w.
        val push = VulkanUniformPacking.packPushConstants(scene.instances[2], instanceId = 3)
        val pushBuffer =
            java.nio.ByteBuffer
                .wrap(push)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
        pushBuffer.position(VulkanShaderLayout.PUSH_OFFSET_MATERIAL + 12)
        assertEquals(3f, pushBuffer.float)
    }

    @Test
    public fun presenterGraphCompilesWithExpectedPassesAndBarriers() {
        val graph = VulkanFrameGraphExecutor.presenterGraph(1280, 720)
        assertEquals(
            listOf("shadowCascades", "clusterUpload", "opaquePbr", "present"),
            graph.orderedPasses.map { it.name },
        )
        assertTrue(graph.culledPasses.isEmpty(), graph.describe())
        val opaqueBarriers = graph.barriersBefore("opaquePbr")
        // clusterLights, clusterIndices, shadowAtlas, swapchain, depth.
        assertEquals(5, opaqueBarriers.size, graph.describe())
        val presentBarriers = graph.barriersBefore("present")
        assertEquals(1, presentBarriers.size)
        assertEquals(
            VulkanMapping.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
            presentBarriers[0].newLayout,
        )
        val offscreen = VulkanFrameGraphExecutor.offscreenGraph(640, 480)
        assertEquals(
            listOf("clusterUpload", "opaquePbr", "readback"),
            offscreen.orderedPasses.map { it.name },
        )
    }

    @Test
    public fun graphExecutorRejectsUnboundAndMissingWork() {
        val graph = VulkanFrameGraphExecutor.presenterGraph(320, 240)
        val executor = VulkanFrameGraphExecutor(graph)
        // Missing callbacks and unbound barriers are reported, never
        // silently skipped.
        val errors = executor.validateExecution(emptyMap(), passWork = emptyMap())
        assertTrue(errors.any { it.contains("shadowCascades") }, "$errors")
        assertTrue(errors.any { it.contains("shadowAtlas") }, "$errors")
        val bindings =
            mapOf(
                "swapchain" to GraphBinding.Image(1L, 1),
                "depth" to GraphBinding.Image(2L, 2),
                "shadowAtlas" to GraphBinding.Image(3L, 2),
                "clusterLights" to GraphBinding.Buffer(4L, 64),
                "clusterIndices" to GraphBinding.Buffer(5L, 64),
            )
        val ok =
            executor.validateExecution(
                bindings,
                externalPasses = setOf("present"),
                passWork =
                    mapOf(
                        "shadowCascades" to {},
                        "clusterUpload" to {},
                        "opaquePbr" to {},
                    ),
            )
        assertTrue(ok.isEmpty(), "$ok")
    }

    @Test
    public fun frameBudgetVerdictsAndLevers() {
        val budget = FrameBudget(targetFps = 60)
        val fast =
            GpuFrameTimings(
                1,
                listOf(
                    GpuPassTiming("opaquePbr", 4000.0),
                    GpuPassTiming("shadowCascades", 900.0),
                ),
            )
        val fastVerdict = budget.evaluate(fast)
        assertTrue(fastVerdict.withinBudget, fastVerdict.describe())
        assertTrue(fastVerdict.suggestedLevers.isEmpty())
        val slow =
            GpuFrameTimings(
                2,
                listOf(
                    GpuPassTiming("opaquePbr", 12000.0),
                    GpuPassTiming("shadowCascades", 4000.0),
                    GpuPassTiming("bloomDown0", 1500.0),
                ),
            )
        val slowVerdict = budget.evaluate(slow)
        assertTrue(!slowVerdict.withinBudget, slowVerdict.describe())
        assertEquals("opaquePbr", slowVerdict.slowestPass)
        assertEquals(BudgetLever.DYNAMIC_RESOLUTION, slowVerdict.suggestedLevers.first())
        assertTrue(BudgetLever.SHADOW_MAP_SIZE in slowVerdict.suggestedLevers)
        assertTrue(BudgetLever.BLOOM_LEVELS in slowVerdict.suggestedLevers)
        // Graph estimates evaluate through the same model.
        val estimate =
            budget.evaluateEstimates(VulkanFrameGraphExecutor.presenterGraph(1280, 720))
        assertTrue(estimate.actualMicros > 0)
    }

    @Test
    public fun profilerHistoryPercentilesAndTickConversion() {
        assertEquals(100.0, VulkanGpuProfiler.ticksToMicros(1000, 100f), 1e-9)
        assertEquals(0.0, VulkanGpuProfiler.ticksToMicros(-5, 100f), 1e-9)
        val history = ProfilerHistory(windowFrames = 10)
        repeat(10) { frame ->
            history.record(
                GpuFrameTimings(
                    frame.toLong(),
                    listOf(GpuPassTiming("opaquePbr", 1000.0 + frame * 100)),
                ),
            )
        }
        assertEquals(10, history.frameCount)
        assertTrue(history.percentileTotalMicros(95.0) >= history.averageTotalMicros())
        assertEquals(1450.0, history.averagePassMicros("opaquePbr"), 1e-9)
        // Window evicts oldest.
        history.record(GpuFrameTimings(99, listOf(GpuPassTiming("opaquePbr", 5000.0))))
        assertEquals(10, history.frameCount)
    }

    @Test
    public fun particleCountShaderValidatesAndIndirectLayout() {
        for (api in listOf(VulkanVersion(1, 0, 0), VulkanVersion(1, 3, 0))) {
            val errors = VulkanShaders.validate(ParticleCountShader.countAlive(api))
            assertTrue(errors.isEmpty(), "count shader api=$api errors=$errors")
        }
        val args = IndirectDrawLayout.expectedArgs(aliveCount = 1234)
        assertEquals(IndirectDrawLayout.BYTES, args.size)
        assertEquals(1234, IndirectDrawLayout.instanceCount(args))
        val particles =
            arrayOf(
                Particle(life = 1f),
                Particle(life = 0f),
                Particle(life = 0.5f),
            )
        assertEquals(2, IndirectDrawLayout.countAliveCpu(particles))
        assertEquals(
            8,
            ParticleCountShader.pushConstants(100).size,
        )
    }
}

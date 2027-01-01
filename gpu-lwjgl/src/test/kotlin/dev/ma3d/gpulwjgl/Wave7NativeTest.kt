package dev.ma3d.gpulwjgl

import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.DecalMaterial
import dev.ma3d.renderpbr.DecalStack
import dev.ma3d.renderpbr.DensityVolume
import dev.ma3d.renderpbr.FroxelGridConfig
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.ProjectedDecal
import dev.ma3d.renderpbr.VirtualTextureDesc
import dev.ma3d.renderpbr.VolumetricLight
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.lwjgl.vulkan.VK10
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Wave 7 native tests: real compute dispatches with readback against
 * the CPU mirrors pinned by Wave7GpuTest.
 *
 * Skip policy mirrors VulkanNativeTest: no usable device skips with
 * the exact reason; a pass whose creation the driver rejects skips
 * only through its createOrNull reason (operation + VkResult +
 * device). Everything else runs for real on lavapipe in CI.
 */
public class Wave7NativeTest {
    private fun backendOrSkip(testName: String): VulkanBackend {
        val (backend, failure) = VulkanBackend.create()
        if (backend == null) {
            System.err.println("Wave7NativeTest.$testName SKIPPED no usable Vulkan device: $failure")
        }
        assumeTrue(backend != null, "no usable Vulkan device: $failure")
        val created = backend!!
        System.err.println(
            "Wave7NativeTest.$testName device='${created.deviceInfo.name}' " +
                "api=${created.features.apiVersion} dynamic=${created.features.dynamicRendering}",
        )
        return created
    }

    private fun <T> native(
        testName: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (failure: VulkanCallException) {
            System.err.println(
                "Wave7NativeTest.$testName FAILED operation=${failure.operation} " +
                    "result=${failure.result} (${VulkanMapping.resultName(failure.result)})",
            )
            failure.printStackTrace()
            throw failure
        }

    private fun storageBuffer(
        backend: VulkanBackend,
        bytes: Long,
        label: String,
    ): VulkanBuffer =
        backend.createBuffer(
            maxOf(bytes, 16L),
            setOf(BufferUsage.STORAGE, BufferUsage.TRANSFER_SRC, BufferUsage.TRANSFER_DST),
            MemoryKind.HOST_COHERENT,
            label,
        )

    private fun writeFloats(
        backend: VulkanBackend,
        buffer: VulkanBuffer,
        values: FloatArray,
    ) {
        val bytes = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { bytes.putFloat(it) }
        backend.writeBuffer(buffer, 0, bytes.array())
    }

    private fun readFloats(
        backend: VulkanBackend,
        buffer: VulkanBuffer,
        count: Int,
    ): FloatArray {
        val bytes = backend.readBuffer(buffer, 0, count * 4)
        val wrapped = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(count) { wrapped.float }
    }

    private fun readInts(
        backend: VulkanBackend,
        buffer: VulkanBuffer,
        count: Int,
    ): IntArray {
        val bytes = backend.readBuffer(buffer, 0, count * 4)
        val wrapped = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return IntArray(count) { wrapped.int }
    }

    @Test
    public fun clusteredComputeDispatchMatchesCpu(): Unit =
        native("clusteredComputeDispatchMatchesCpu") {
            backendOrSkip("clusteredComputeDispatchMatchesCpu").use { backend ->
                val config = ClusteredPbrConfig.gridConfig(PbrCamera())
                val grid = ClusterGrid(config, PbrCamera().fovYRadians, 16f / 9f)
                val camera = PbrCamera()
                val lights =
                    (0 until 24).map { index ->
                        ClusterLight(
                            position = Vec3((index % 6 - 3) * 1.5f, 1f, -index * 0.7f),
                            color = Color(1f, 0.8f, 0.6f),
                            intensity = 10f,
                            radius = 4f,
                        )
                    }
                val lightsBuffer =
                    storageBuffer(
                        backend,
                        ClusteredPbrConfig.lightBufferBytes,
                        "wave7-cluster-lights",
                    )
                val indicesBuffer =
                    storageBuffer(
                        backend,
                        ClusteredPbrConfig.indexBufferBytes,
                        "wave7-cluster-indices",
                    )
                try {
                    backend.writeBuffer(lightsBuffer, 0, ClusteredPbr.packLightsWorld(lights))
                    val (assigner, reason) =
                        VulkanClusterAssigner.createOrNull(backend, slots = 1, config.clusterCount)
                    if (assigner == null) {
                        System.err.println("clustered compute SKIPPED: $reason")
                        assumeTrue(false, reason)
                    }
                    assigner!!.use { created ->
                        created.bindSlot(0, lightsBuffer, indicesBuffer)
                        val push =
                            ClusteredComputeShader.packPushConstants(
                                config = config,
                                fovYRadians = camera.fovYRadians,
                                aspect = 16f / 9f,
                                viewMatrix = camera.viewMatrix(),
                                lightCount = lights.size,
                            )
                        backend.submitAndWait { commandBuffer ->
                            created.record(commandBuffer, 0, push, lightsBuffer, indicesBuffer)
                        }
                        val gpuIndices =
                            ClusteredLighting.unpackClusterIndices(
                                backend.readBuffer(
                                    indicesBuffer,
                                    0,
                                    ClusteredPbrConfig.indexBufferBytes.toInt(),
                                ),
                                config,
                            )
                        val cpu = ClusteredLighting.assign(grid, lights, camera.viewMatrix())
                        // GPU AABB test is a superset of the CPU
                        // tile-window-prefiltered assignment (see
                        // Wave7GpuTest); assert no light is lost.
                        var lost = 0
                        var extra = 0
                        for (cluster in 0 until config.clusterCount) {
                            val gpuSet = gpuIndices[cluster].toSet()
                            if (gpuSet.size < config.maxLightsPerCluster) {
                                lost += cpu.clusterLights[cluster].count { it !in gpuSet }
                            }
                            extra += gpuSet.size - cpu.clusterLights[cluster].size
                        }
                        assertEquals(0, lost, "GPU assignment lost lights below cap vs CPU")
                        System.err.println("clustered GPU superset extra=$extra")
                        val overflow = created.readOverflow(0)
                        assertTrue(
                            overflow.all { it >= 0 },
                            "overflow negative",
                        )
                    }
                } finally {
                    backend.destroyBuffer(indicesBuffer)
                    backend.destroyBuffer(lightsBuffer)
                }
            }
        }

    @Test
    public fun hiZDispatchMatchesReference(): Unit =
        native("hiZDispatchMatchesReference") {
            backendOrSkip("hiZDispatchMatchesReference").use { backend ->
                val width = 63
                val height = 47
                val depth = FloatArray(width * height) { index -> 1f + (index % 89) * 0.05f }
                val layout = HiZPyramidLayout(width, height)
                val pyramid = storageBuffer(backend, layout.bufferBytes, "wave7-hiz")
                try {
                    writeFloats(backend, pyramid, depth)
                    val pass =
                        VulkanComputePass.create(
                            backend,
                            "wave7-hiz",
                            HiZBuildShader.buildLevel(backend.features.apiVersion),
                            HiZBuildShader.bindings(),
                            pushConstantBytes = HiZBuildShader.PUSH_CONSTANT_BYTES,
                            slots = 1,
                        )
                    pass.use {
                        it.writeBuffer(0, HiZBuildShader.PYRAMID_BINDING, pyramid)
                        backend.submitAndWait { commandBuffer ->
                            for (level in 1 until layout.levelCount) {
                                val dst = layout.levels[level]
                                val (gx, gy) = PostKernelShape.groups(dst.width, dst.height)
                                it.recordDispatch(
                                    commandBuffer,
                                    0,
                                    gx,
                                    gy,
                                    pushBytes =
                                        HiZBuildShader.packPushConstants(
                                            layout.levels[level - 1],
                                            dst,
                                        ),
                                )
                                ComputeSync.computeToCompute(commandBuffer)
                            }
                        }
                    }
                    val gpu = readFloats(backend, pyramid, layout.totalTexels)
                    val cpu = HiZBuildReference.buildPyramid(layout, depth)
                    for (index in cpu.indices) {
                        assertEquals(cpu[index], gpu[index], 1e-6f, "pyramid texel $index")
                    }
                } finally {
                    backend.destroyBuffer(pyramid)
                }
            }
        }

    @Test
    public fun taaDispatchMatchesReference(): Unit =
        native("taaDispatchMatchesReference") {
            backendOrSkip("taaDispatchMatchesReference").use { backend ->
                val width = 32
                val height = 32
                val current =
                    FloatArray(width * height * 4) { index ->
                        when (index % 4) {
                            0 -> 0.25f
                            1 -> 0.5f
                            2 -> 0.75f
                            else -> 1f
                        }
                    }
                val history = FloatArray(width * height * 4) { 0.6f }
                for (index in history.indices step 4) history[index + 3] = 5f
                val velocityDepth = FloatArray(width * height * 4)
                for (index in velocityDepth.indices step 4) velocityDepth[index + 2] = 5f
                val usage =
                    VK10.VK_IMAGE_USAGE_STORAGE_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT or
                        VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                val images =
                    List(4) { index ->
                        VulkanImages.create(
                            backend,
                            width,
                            height,
                            VulkanPostStack.HDR_FORMAT,
                            usage,
                            "wave7-taa-$index",
                        )
                    }
                try {
                    fun upload(
                        image: VulkanImage,
                        values: FloatArray,
                    ) {
                        val bytes =
                            ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                        values.forEach { bytes.putShort(HalfFloat.floatToHalf(it).toShort()) }
                        ComputeSync.uploadImageBytes(backend, image, bytes.array())
                    }
                    upload(images[0], current)
                    upload(images[1], history)
                    upload(images[2], velocityDepth)
                    backend.submitAndWait { commandBuffer ->
                        images[3].transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_GENERAL)
                    }
                    val pass =
                        VulkanComputePass.create(
                            backend,
                            "wave7-taa",
                            TaaResolveShader.resolve(backend.features.apiVersion),
                            TaaResolveShader.bindings(),
                            pushConstantBytes = TaaResolveShader.PUSH_CONSTANT_BYTES,
                            slots = 1,
                        )
                    pass.use {
                        it.writeStorageImage(0, TaaResolveShader.CURRENT_BINDING, images[0])
                        it.writeStorageImage(0, TaaResolveShader.HISTORY_BINDING, images[1])
                        it.writeStorageImage(0, TaaResolveShader.VELOCITY_BINDING, images[2])
                        it.writeStorageImage(0, TaaResolveShader.OUTPUT_BINDING, images[3])
                        val (gx, gy) = PostKernelShape.groups(width, height)
                        backend.submitAndWait { commandBuffer ->
                            it.recordDispatch(
                                commandBuffer,
                                0,
                                gx,
                                gy,
                                pushBytes =
                                    TaaResolveShader.packPushConstants(
                                        width,
                                        height,
                                        0.9f,
                                        resetHistory = false,
                                    ),
                            )
                        }
                    }
                    val gpuBytes =
                        ComputeSync.readImageBytes(backend, images[3], width * height * 8)
                    val gpu = HalfFloat.unpackRgba16f(gpuBytes)
                    val cpu =
                        TaaResolveReference.resolve(
                            width,
                            height,
                            current,
                            history,
                            velocityDepth,
                            historyWeight = 0.9f,
                            resetHistory = false,
                        )
                    var maxError = 0f
                    for (index in cpu.indices) {
                        maxError = maxOf(maxError, abs(cpu[index] - gpu[index]))
                    }
                    assertTrue(maxError < 0.01f, "TAA max error $maxError")
                } finally {
                    images.forEach { it.close() }
                }
            }
        }

    @Test
    public fun froxelDispatchProducesFiniteScattering(): Unit =
        native("froxelDispatchProducesFiniteScattering") {
            backendOrSkip("froxelDispatchProducesFiniteScattering").use { backend ->
                val config =
                    FroxelGridConfig(tilesX = 16, tilesY = 9, depthSlices = 16, near = 0.1f, far = 60f)
                val volumes = froxelVolumes()
                val lights = froxelLights()
                val volumeBuffer =
                    storageBuffer(
                        backend,
                        volumes.size.toLong() * FroxelPacking.VOLUME_FIELDS * 16,
                        "wave7-volumes",
                    )
                val lightBuffer =
                    storageBuffer(
                        backend,
                        lights.size.toLong() * FroxelPacking.LIGHT_FIELDS * 16,
                        "wave7-froxel-lights",
                    )
                val froxelBuffer = storageBuffer(backend, config.bufferBytes, "wave7-froxels")
                val integratedBuffer =
                    storageBuffer(backend, config.bufferBytes, "wave7-froxels-integrated")
                try {
                    backend.writeBuffer(volumeBuffer, 0, FroxelPacking.packVolumes(volumes))
                    backend.writeBuffer(lightBuffer, 0, FroxelPacking.packLights(lights))
                    val camera = PbrCamera()
                    val inject =
                        VulkanComputePass.create(
                            backend,
                            "wave7-froxel-inject",
                            FroxelInjectShader.inject(backend.features.apiVersion),
                            FroxelInjectShader.bindings(),
                            pushConstantBytes = FroxelInjectShader.PUSH_CONSTANT_BYTES,
                            slots = 1,
                        )
                    val integrate =
                        VulkanComputePass.create(
                            backend,
                            "wave7-froxel-integrate",
                            FroxelIntegrateShader.integrate(backend.features.apiVersion),
                            FroxelIntegrateShader.bindings(),
                            pushConstantBytes = FroxelIntegrateShader.PUSH_CONSTANT_BYTES,
                            slots = 1,
                        )
                    inject.use {
                        integrate.use { integratePass ->
                            it.writeBuffer(0, FroxelInjectShader.VOLUMES_BINDING, volumeBuffer)
                            it.writeBuffer(0, FroxelInjectShader.LIGHTS_BINDING, lightBuffer)
                            it.writeBuffer(0, FroxelInjectShader.FROXELS_BINDING, froxelBuffer)
                            integratePass.writeBuffer(
                                0,
                                FroxelIntegrateShader.FROXELS_BINDING,
                                froxelBuffer,
                            )
                            integratePass.writeBuffer(
                                0,
                                FroxelIntegrateShader.INTEGRATED_BINDING,
                                integratedBuffer,
                            )
                            backend.submitAndWait { commandBuffer ->
                                it.recordDispatch(
                                    commandBuffer,
                                    0,
                                    groupsX =
                                        ComputeDispatch.groups1d(
                                            config.froxelCount,
                                            FroxelInjectShader.LOCAL_SIZE,
                                        ),
                                    pushBytes =
                                        FroxelInjectShader.packPushConstants(
                                            config = config,
                                            anisotropyG = 0.3f,
                                            volumeCount = volumes.size,
                                            lightCount = lights.size,
                                            cameraPosition = camera.position,
                                            inverseViewProjection =
                                                dev.ma3d.math.Mat4Ops.inverse(
                                                    camera.viewProjection(16f / 9f),
                                                ),
                                        ),
                                )
                                ComputeSync.computeToCompute(commandBuffer)
                                integratePass.recordDispatch(
                                    commandBuffer,
                                    0,
                                    groupsX =
                                        ComputeDispatch.groups1d(
                                            config.tilesX * config.tilesY,
                                            FroxelIntegrateShader.LOCAL_SIZE,
                                        ),
                                    pushBytes = FroxelIntegrateShader.packPushConstants(config),
                                )
                            }
                        }
                    }
                    val integrated =
                        readFloats(backend, integratedBuffer, config.froxelCount * 4)
                    assertFroxelScattering(integrated)
                } finally {
                    backend.destroyBuffer(integratedBuffer)
                    backend.destroyBuffer(froxelBuffer)
                    backend.destroyBuffer(lightBuffer)
                    backend.destroyBuffer(volumeBuffer)
                }
            }
        }

    @Test
    public fun virtualTextureFeedbackAndResolveDispatch(): Unit =
        native("virtualTextureFeedbackAndResolveDispatch") {
            backendOrSkip("virtualTextureFeedbackAndResolveDispatch").use { backend ->
                val desc = VirtualTextureDesc(textureId = 1, width = 1024, height = 1024, pageSize = 128)
                val layout = VtPageTableLayout(desc)
                val residentIndex = layout.pageIndex(2, 0, 0)
                val pageTable = layout.pageTable(mapOf(residentIndex to 7))
                val samples =
                    listOf(
                        floatArrayOf(0.1f, 0.1f, 0f, 1f),
                        floatArrayOf(0.1f, 0.1f, 0f, 1f),
                        floatArrayOf(0.9f, 0.9f, 1f, 1f),
                    )
                val sampleBuffer =
                    storageBuffer(backend, samples.size.toLong() * 16, "wave7-vt-samples")
                val tableBuffer =
                    storageBuffer(backend, layout.totalPages.toLong() * 4, "wave7-vt-table")
                val offsetBuffer =
                    storageBuffer(backend, layout.mipOffsets.size.toLong() * 4, "wave7-vt-offsets")
                val coverageBuffer =
                    storageBuffer(backend, layout.totalPages.toLong() * 4, "wave7-vt-coverage")
                val missingBuffer =
                    storageBuffer(backend, layout.totalPages.toLong() * 4, "wave7-vt-missing")
                val outputBuffer =
                    storageBuffer(backend, samples.size.toLong() * 16, "wave7-vt-output")
                try {
                    backend.writeBuffer(sampleBuffer, 0, VtFeedbackShader.packSamples(samples))
                    backend.writeBuffer(
                        tableBuffer,
                        0,
                        layout.packPageTable(mapOf(residentIndex to 7)),
                    )
                    backend.writeBuffer(offsetBuffer, 0, layout.packOffsets())
                    // Coverage/missing are atomic counters: the shader
                    // increments them, so they must start cleared.
                    // Device memory is uninitialized; without this the
                    // readback is heap garbage plus the increments.
                    backend.writeBuffer(coverageBuffer, 0, ByteArray(layout.totalPages * 4))
                    backend.writeBuffer(missingBuffer, 0, ByteArray(layout.totalPages * 4))
                    val feedback =
                        VulkanComputePass.create(
                            backend,
                            "wave7-vt-feedback",
                            VtFeedbackShader.analyze(backend.features.apiVersion),
                            VtFeedbackShader.bindings(),
                            pushConstantBytes = VtFeedbackShader.PUSH_CONSTANT_BYTES,
                            slots = 1,
                        )
                    val resolve =
                        VulkanComputePass.create(
                            backend,
                            "wave7-vt-resolve",
                            VtResolveShader.resolve(backend.features.apiVersion),
                            VtResolveShader.bindings(),
                            pushConstantBytes = VtResolveShader.PUSH_CONSTANT_BYTES,
                            slots = 1,
                        )
                    feedback.use {
                        resolve.use { resolvePass ->
                            it.writeBuffer(0, VtFeedbackShader.SAMPLES_BINDING, sampleBuffer)
                            it.writeBuffer(0, VtFeedbackShader.PAGE_TABLE_BINDING, tableBuffer)
                            it.writeBuffer(0, VtFeedbackShader.OFFSETS_BINDING, offsetBuffer)
                            it.writeBuffer(0, VtFeedbackShader.COVERAGE_BINDING, coverageBuffer)
                            it.writeBuffer(0, VtFeedbackShader.MISSING_BINDING, missingBuffer)
                            resolvePass.writeBuffer(0, VtResolveShader.SAMPLES_BINDING, sampleBuffer)
                            resolvePass.writeBuffer(0, VtResolveShader.PAGE_TABLE_BINDING, tableBuffer)
                            resolvePass.writeBuffer(0, VtResolveShader.OFFSETS_BINDING, offsetBuffer)
                            resolvePass.writeBuffer(0, VtResolveShader.OUTPUT_BINDING, outputBuffer)
                            backend.submitAndWait { commandBuffer ->
                                it.recordDispatch(
                                    commandBuffer,
                                    0,
                                    groupsX = 1,
                                    pushBytes =
                                        VtFeedbackShader.packPushConstants(samples.size, desc),
                                )
                                resolvePass.recordDispatch(
                                    commandBuffer,
                                    0,
                                    groupsX = 1,
                                    pushBytes =
                                        VtResolveShader.packPushConstants(samples.size, desc),
                                )
                            }
                        }
                    }
                    val (cpuCoverage, cpuMissing) =
                        VtReference.analyzeFeedback(layout, pageTable, samples)
                    val gpuCoverage = readInts(backend, coverageBuffer, layout.totalPages)
                    val gpuMissing = readInts(backend, missingBuffer, layout.totalPages)
                    assertTrue(cpuCoverage.contentEquals(gpuCoverage), "VT coverage mismatch")
                    assertTrue(cpuMissing.contentEquals(gpuMissing), "VT missing mismatch")
                    val gpuOutput = readFloats(backend, outputBuffer, samples.size * 4)
                    val cpuResolved = VtReference.resolveSample(layout, pageTable, samples[0])
                    assertEquals(cpuResolved[0], gpuOutput[0], 1e-6f)
                    assertEquals(cpuResolved[1], gpuOutput[1], 1e-6f)
                } finally {
                    backend.destroyBuffer(outputBuffer)
                    backend.destroyBuffer(missingBuffer)
                    backend.destroyBuffer(coverageBuffer)
                    backend.destroyBuffer(offsetBuffer)
                    backend.destroyBuffer(tableBuffer)
                    backend.destroyBuffer(sampleBuffer)
                }
            }
        }

    @Test
    public fun particleEmissionSimulationAndAliveCount(): Unit =
        native("particleEmissionSimulationAndAliveCount") {
            backendOrSkip("particleEmissionSimulationAndAliveCount").use { backend ->
                val config =
                    ParticleEmitterConfig(capacity = 1024, emissionRate = 600f, seed = 42)
                val (renderer, reason) =
                    ParticleBillboardRenderer.createOrNull(backend, config, slots = 1)
                if (renderer == null) {
                    System.err.println("particles SKIPPED: $reason")
                    assumeTrue(false, reason)
                }
                renderer!!.use { created ->
                    for (frame in 0 until 30) {
                        backend.submitAndWait { commandBuffer ->
                            created.recordSimulate(commandBuffer, 0, 1f / 60f, frame.toLong())
                        }
                    }
                    val alive = created.aliveCount
                    System.err.println("particles alive=$alive after 30 frames")
                    assertTrue(alive > 50, "expected emitted particles alive, got $alive")
                    assertTrue(alive <= config.capacity, "alive $alive over capacity")
                }
            }
        }

    private fun froxelVolumes(): List<DensityVolume> =
        listOf(
            DensityVolume.HeightFog(
                baseDensity = 0.05f,
                heightFalloff = 0.05f,
                baseHeight = 0f,
                albedo = Vec3(0.8f, 0.85f, 0.9f),
                emission = Vec3.ZERO,
            ),
        )

    private fun froxelLights(): List<VolumetricLight> =
        listOf(
            VolumetricLight.Directional(
                directionToLight = Vec3(0.5f, 1f, 0.35f).normalized(),
                radiance = Vec3(3f, 3f, 3f),
            ),
        )

    private fun assertFroxelScattering(integrated: FloatArray) {
        var maxScattering = 0f
        for (index in integrated.indices step 4) {
            assertTrue(integrated[index].isFinite(), "scattering not finite")
            val transmittance = integrated[index + 3]
            assertTrue(
                transmittance in 0f..1.0001f,
                "transmittance $transmittance out of range",
            )
            maxScattering = maxOf(maxScattering, integrated[index])
        }
        assertTrue(maxScattering > 0f, "no scattering produced")
    }

    private fun postStackSettings(): PostStackSettings {
        val decal =
            ProjectedDecal.facing(
                id = 1,
                center = Vec3(0f, 0f, -5f),
                surfaceNormal = Vec3(0f, 0f, 1f),
                size = Vec3(4f, 4f, 2f),
                material =
                    DecalMaterial(
                        albedo = Color(1f, 0f, 0f),
                        roughness = 0.5f,
                        metallic = 0f,
                        emissive = Vec3.ZERO,
                        normalStrength = 1f,
                        opacity = 0.5f,
                    ),
            )
        val settings =
            PostStackSettings(
                taaEnabled = true,
                ssrEnabled = true,
                volumetricsEnabled = true,
                densityVolumes =
                    listOf(
                        DensityVolume.HeightFog(
                            baseDensity = 0.03f,
                            heightFalloff = 0.05f,
                            baseHeight = 0f,
                            albedo = Vec3(0.8f, 0.85f, 0.9f),
                            emission = Vec3.ZERO,
                        ),
                    ),
                volumetricLights =
                    listOf(
                        VolumetricLight.Directional(
                            directionToLight = Vec3(0.5f, 1f, 0.35f).normalized(),
                            radiance = Vec3(3f, 3f, 3f),
                        ),
                    ),
                decalsEnabled = true,
                decalStack = DecalStack(listOf(decal)),
            )
        return settings
    }

    @Test
    public fun postStackRecordsAndCompositesOffscreen(): Unit =
        native("postStackRecordsAndCompositesOffscreen") {
            backendOrSkip("postStackRecordsAndCompositesOffscreen").use { backend ->
                assumeTrue(
                    backend.features.dynamicRendering,
                    "post stack offscreen test needs dynamic rendering on '${backend.deviceInfo.name}'",
                )
                val width = 64
                val height = 64
                val settings = postStackSettings()
                val (stack, reason) =
                    VulkanPostStack.createOrNull(backend, width, height, settings, slots = 1)
                if (stack == null) {
                    System.err.println("post stack SKIPPED: $reason")
                    assumeTrue(false, reason)
                }
                val depthFormat = VulkanImages.sampledDepthFormat(backend)
                assumeTrue(depthFormat != null, "no sampled depth format")
                val depth =
                    VulkanImages.create(
                        backend,
                        width,
                        height,
                        depthFormat!!,
                        VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT or
                            VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                        "wave7-post-depth",
                    )
                val output =
                    VulkanImages.create(
                        backend,
                        width,
                        height,
                        VK10.VK_FORMAT_R8G8B8A8_UNORM,
                        VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or
                            VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
                        "wave7-post-output",
                    )
                try {
                    stack!!.use { created ->
                        val camera = PbrCamera()
                        val params =
                            PostFrameParams(
                                camera = camera,
                                aspect = 1f,
                                exposure = 1f,
                                encodeSrgb = true,
                            )
                        repeat(3) {
                            backend.submitAndWait { commandBuffer ->
                                created.hdrTarget.transition(
                                    commandBuffer,
                                    VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                                )
                                depth.transition(
                                    commandBuffer,
                                    VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                                )
                                VulkanPipelines.beginDynamicRendering(
                                    commandBuffer,
                                    created.hdrTarget.view,
                                    depth.view,
                                    width,
                                    height,
                                    floatArrayOf(0.2f, 0.3f, 0.4f, 1f),
                                    clearDepth = 0.9f,
                                    depthStoreOp = VK10.VK_ATTACHMENT_STORE_OP_STORE,
                                )
                                VulkanPipelines.endDynamicRendering(commandBuffer)
                                created.hdrTarget.layout =
                                    VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL
                                depth.layout =
                                    VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
                                created.record(commandBuffer, 0, depth, params)
                                output.transition(
                                    commandBuffer,
                                    VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                                )
                                VulkanPipelines.beginDynamicRendering(
                                    commandBuffer,
                                    output.view,
                                    VK10.VK_NULL_HANDLE,
                                    width,
                                    height,
                                    floatArrayOf(0f, 0f, 0f, 1f),
                                )
                                VulkanPipelines.setViewportAndScissor(commandBuffer, width, height)
                                created.recordCompositeDraw(
                                    commandBuffer,
                                    0,
                                    created.compositePipeline(
                                        VK10.VK_FORMAT_R8G8B8A8_UNORM,
                                        dynamicRendering = true,
                                    ),
                                    params,
                                )
                                VulkanPipelines.endDynamicRendering(commandBuffer)
                            }
                        }
                        assertEquals(3L, created.framesRecorded)
                        val bytes =
                            ComputeSync.readImageBytes(backend, output, width * height * 4)
                        var nonBlack = 0
                        for (index in bytes.indices step 4) {
                            if (bytes[index].toInt() != 0 || bytes[index + 2].toInt() != 0) {
                                nonBlack++
                            }
                        }
                        assertTrue(
                            nonBlack > width * height / 2,
                            "composite mostly black: $nonBlack/${width * height} non-black",
                        )
                    }
                } finally {
                    output.close()
                    depth.close()
                }
            }
        }
}

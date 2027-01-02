package dev.ma3d.gpulwjgl

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.MemoryKind
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer

/*
 * Offscreen capture through the full presenter frame structure
 * (wave 9): shadow CSM (cached cascades across frames), clustered
 * assignment, VT feedback/streaming, GPU particles, object-velocity
 * prepass, HDR opaque, post stack (merge/dilation/object TAA) and
 * composite into a readback target. This is the lavapipe evidence
 * path for the wiring: CI renders several frames headlessly and
 * checks pixels + the accounting report, no window required.
 *
 * Frames are submitted one at a time (submitAndWait) with a single
 * frame slot: slower than the presenter, exact same recording code.
 */

/** Configuration for [VulkanOffscreenPostCapture]. */
public data class OffscreenPostConfig(
    public val frames: Int = 4,
    public val postSettings: PostStackSettings = PostStackSettings(),
    public val particleConfig: ParticleEmitterConfig? = null,
    public val particleOrigin: Vec3 = Vec3(0f, 0.4f, 0f),
    public val vtConfig: VtPresenterConfig? = null,
    /** Simulated seconds per frame (particles, emission budget). */
    public val dtSeconds: Float = 1f / 60f,
    /**
     * Optional per-frame scene (moving instances): frame index ->
     * scene with the same instance count/order. Push constants are
     * repacked each frame, so velocity/CSM/VT see real motion.
     */
    public val sceneForFrame: ((Int) -> PbrScene)? = null,
) {
    init {
        require(frames > 0) { "frames must be positive" }
        require(dtSeconds >= 0f) { "dtSeconds must be >= 0" }
    }
}

/** Result of an offscreen post capture: pixels + wiring accounting. */
public class OffscreenPostResult(
    public val image: RgbaImage,
    public val deviceName: String,
    public val dynamicRendering: Boolean,
    public val framesRendered: Int,
    public val velocityMode: VelocityMode,
    public val velocityFallbackReason: String?,
    public val vtFallbackReason: String?,
    public val particleFallbackReason: String?,
    public val reportLines: List<String>,
) {
    public fun describe(): String =
        "vulkan offscreen post ${image.width}x${image.height} on '$deviceName' " +
            "dynamicRendering=$dynamicRendering frames=$framesRendered " +
            "velocityMode=$velocityMode fingerprint=${image.fingerprint()}\n" +
            reportLines.joinToString("\n")
}

public object VulkanOffscreenPostCapture {
    /** Captures [scene] or returns null + reason when no device. */
    public fun capture(
        scene: PbrScene,
        width: Int = 640,
        height: Int = 480,
        config: OffscreenPostConfig = OffscreenPostConfig(),
    ): Pair<OffscreenPostResult?, String?> {
        require(width > 0 && height > 0) { "capture extent must be positive" }
        val (backend, failure) = VulkanBackend.create()
        if (backend == null) {
            return null to (failure ?: "no usable Vulkan device")
        }
        backend.use {
            return captureWithBackend(it, scene, width, height, config) to null
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    public fun captureWithBackend(
        backend: VulkanBackend,
        scene: PbrScene,
        width: Int,
        height: Int,
        config: OffscreenPostConfig = OffscreenPostConfig(),
    ): OffscreenPostResult {
        require(width > 0 && height > 0) { "capture extent must be positive" }
        val dynamicRendering = backend.features.dynamicRendering
        val aspect = width.toFloat() / height.toFloat()
        val resources = VulkanSceneResources.create(backend, scene, framesInFlight = 1)
        val sampledDepthFormat = VulkanImages.sampledDepthFormat(backend)
        check(sampledDepthFormat != null) {
            "offscreen post capture needs attachment+sampled depth on '${backend.deviceInfo.name}'"
        }
        val depthTarget =
            VulkanImages.create(
                backend,
                width,
                height,
                sampledDepthFormat,
                VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT or
                    VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                "offscreen-post-depth",
            )
        val (postStack, postReason) =
            VulkanPostStack.createOrNull(backend, width, height, config.postSettings, slots = 1)
        check(postStack != null) { "offscreen post stack unavailable: $postReason" }
        val (particles, particleReason) =
            if (config.particleConfig != null) {
                ParticleBillboardRenderer.createOrNull(
                    backend,
                    config.particleConfig,
                    slots = 1,
                    origin = config.particleOrigin,
                )
            } else {
                null to null
            }
        val (vtSystem, vtReason) =
            if (config.vtConfig != null) {
                VulkanMaterialVtSystem.createOrNull(
                    backend,
                    config.vtConfig.materials,
                    config.vtConfig.pageSource,
                    slots = 1,
                    settings = config.vtConfig.settings,
                )
            } else {
                null to null
            }
        val colorFormat = VulkanImages.supportedColorFormat(backend)
        val colorTarget = VulkanImages.createColorTarget(backend, width, height, colorFormat)
        val readbackBuffer =
            backend.createBuffer(
                width.toLong() * height.toLong() * 4L,
                setOf(BufferUsage.TRANSFER_DST),
                MemoryKind.HOST_COHERENT,
                "offscreen-post-readback",
            )
        var hdrRenderPass: VulkanRenderPass? = null
        var hdrFramebuffer: VulkanFramebuffer? = null
        var compositeRenderPass: VulkanRenderPass? = null
        var compositeFramebuffer: VulkanFramebuffer? = null
        var pipeline: VulkanGraphicsPipeline? = null
        val velocityTracker = SceneVelocityTracker()
        var previousViewProjection: dev.ma3d.math.Mat4? = null
        try {
            if (!dynamicRendering) {
                hdrRenderPass =
                    VulkanRenderPass.create(
                        backend,
                        listOf(
                            VulkanAttachmentDesc(
                                format = VulkanPostStack.HDR_FORMAT,
                                finalLayout = VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                            ),
                            VulkanAttachmentDesc(
                                format = depthTarget.format,
                                finalLayout =
                                    VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                                storeOp = dev.ma3d.renderpbr.StoreOp.STORE,
                            ),
                        ),
                    )
                hdrFramebuffer =
                    VulkanFramebuffer.create(
                        backend,
                        hdrRenderPass,
                        listOf(postStack.hdrTarget.view, depthTarget.view),
                        width,
                        height,
                    )
                compositeRenderPass =
                    VulkanRenderPass.create(
                        backend,
                        listOf(VulkanAttachmentDesc(format = colorFormat)),
                    )
                compositeFramebuffer =
                    VulkanFramebuffer.create(
                        backend,
                        compositeRenderPass,
                        listOf(colorTarget.view),
                        width,
                        height,
                    )
            }
            pipeline =
                resources.createPipeline(
                    colorFormat = VulkanPostStack.HDR_FORMAT,
                    depthFormat = depthTarget.format,
                    dynamicRendering = dynamicRendering,
                    renderPass = hdrRenderPass,
                )
            val clear = scene.clearColor
            val clearColor = floatArrayOf(clear.r, clear.g, clear.b, clear.a)
            for (frame in 0 until config.frames) {
                val frameScene = config.sceneForFrame?.invoke(frame) ?: scene
                if (config.sceneForFrame != null) {
                    resources.updateInstanceModels(frameScene)
                }
                val jitter = postStack.jitterNdc(frame.toLong())
                resources.updateUniforms(
                    frameSlot = 0,
                    currentScene = frameScene,
                    aspect = aspect,
                    encodeSrgbInShader = false,
                    viewportWidth = width,
                    viewportHeight = height,
                    shadowsEnabled = true,
                    jitterNdc = jitter,
                )
                val currentViewProjection =
                    VulkanClipCorrection.viewProjection(frameScene.camera, aspect)
                val velocityPlan =
                    if (postStack.objectVelocityActive) {
                        velocityTracker.planFrame(
                            scene = frameScene,
                            currentViewProjection = currentViewProjection,
                            previousViewProjection =
                                previousViewProjection ?: currentViewProjection,
                        )
                    } else {
                        null
                    }
                previousViewProjection = currentViewProjection
                backend.submitAndWait { commandBuffer ->
                    recordFrame(
                        commandBuffer = commandBuffer,
                        backend = backend,
                        scene = frameScene,
                        resources = resources,
                        postStack = postStack,
                        particles = particles,
                        vtSystem = vtSystem,
                        depthTarget = depthTarget,
                        colorTarget = colorTarget,
                        colorFormat = colorFormat,
                        pipeline = pipeline,
                        hdrRenderPass = hdrRenderPass,
                        hdrFramebuffer = hdrFramebuffer,
                        compositeRenderPass = compositeRenderPass,
                        compositeFramebuffer = compositeFramebuffer,
                        width = width,
                        height = height,
                        aspect = aspect,
                        jitter = jitter,
                        clearColor = clearColor,
                        dynamicRendering = dynamicRendering,
                        velocityPlan = velocityPlan,
                        frameIndex = frame.toLong(),
                        dtSeconds = config.dtSeconds,
                        lastFrame = frame == config.frames - 1,
                        readbackBuffer = readbackBuffer,
                    )
                }
            }
            val bytes = backend.readBuffer(readbackBuffer, 0, width * height * 4)
            val image =
                VulkanReadback.toRgbaImage(
                    bytes,
                    width,
                    height,
                    bgra = ImageBarrierPlanner.isBgraFormat(colorFormat),
                )
            val velocityStats =
                postStack.velocityPrepass?.let { prepass ->
                    VelocityCaptureAnalysis
                        .analyze(
                            prepass.readVelocityBytes(),
                            prepass.readIdBytes(),
                            width,
                            height,
                        ).describe()
                } ?: "velocityCapture: prepass inactive"
            val vtVerify =
                vtSystem?.let { system ->
                    val mismatches = system.verifyPageTable()
                    "vtPageTableVerify mismatches=${mismatches.size}" +
                        if (mismatches.isEmpty()) "" else " first=${mismatches.first()}"
                } ?: "vtPageTableVerify: vt inactive"
            val report =
                listOf(
                    postStack.describe(),
                    velocityStats,
                    vtVerify,
                    velocityTracker.describe(),
                    resources.csmStatsDescribe(),
                    resources.lastShadowFrame?.describe() ?: "shadows: none",
                    particles?.describe() ?: (particleReason ?: "particles: not requested"),
                    vtSystem?.describe() ?: (vtReason ?: "vt: not requested"),
                    vtSystem?.lastReport?.describe() ?: "vtFrame: none",
                )
            return OffscreenPostResult(
                image = image,
                deviceName = backend.deviceInfo.name,
                dynamicRendering = dynamicRendering,
                framesRendered = config.frames,
                velocityMode = postStack.velocityMode,
                velocityFallbackReason = postStack.velocityFallbackReason,
                vtFallbackReason = vtReason,
                particleFallbackReason = particleReason,
                reportLines = report,
            )
        } finally {
            pipeline?.close()
            compositeFramebuffer?.close()
            compositeRenderPass?.close()
            hdrFramebuffer?.close()
            hdrRenderPass?.close()
            backend.destroyBuffer(readbackBuffer)
            colorTarget.close()
            vtSystem?.close()
            particles?.close()
            postStack.close()
            depthTarget.close()
            resources.close()
        }
    }

    @Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod")
    private fun recordFrame(
        commandBuffer: VkCommandBuffer,
        backend: VulkanBackend,
        scene: PbrScene,
        resources: VulkanSceneResources,
        postStack: VulkanPostStack,
        particles: ParticleBillboardRenderer?,
        vtSystem: VulkanMaterialVtSystem?,
        depthTarget: VulkanImage,
        colorTarget: VulkanImage,
        colorFormat: Int,
        pipeline: VulkanGraphicsPipeline,
        hdrRenderPass: VulkanRenderPass?,
        hdrFramebuffer: VulkanFramebuffer?,
        compositeRenderPass: VulkanRenderPass?,
        compositeFramebuffer: VulkanFramebuffer?,
        width: Int,
        height: Int,
        aspect: Float,
        jitter: Vec2,
        clearColor: FloatArray,
        dynamicRendering: Boolean,
        velocityPlan: VelocityPassPlan?,
        frameIndex: Long,
        dtSeconds: Float,
        lastFrame: Boolean,
        readbackBuffer: VulkanBuffer,
    ) {
        vtSystem?.recordFrame(commandBuffer, 0, vtRequests(scene, vtSystem, height))
        if (velocityPlan != null) {
            postStack.recordVelocityPrepass(
                commandBuffer = commandBuffer,
                slot = 0,
                plan = velocityPlan,
                dynamicRendering = dynamicRendering,
            ) { prepassPipeline ->
                resources.recordVelocityDraws(commandBuffer, prepassPipeline, velocityPlan)
            }
        }
        resources.recordShadowPass(commandBuffer, frameSlot = 0, dynamicRendering)
        resources.recordClusterAssignment(commandBuffer, frameSlot = 0)
        particles?.recordSimulate(commandBuffer, slot = 0, dt = dtSeconds, frameIndex = frameIndex)
        if (dynamicRendering) {
            postStack.hdrTarget.transition(
                commandBuffer,
                VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            )
            depthTarget.transition(
                commandBuffer,
                VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
            )
            VulkanPipelines.beginDynamicRendering(
                commandBuffer,
                postStack.hdrTarget.view,
                depthTarget.view,
                width,
                height,
                clearColor,
                depthStoreOp = VK10.VK_ATTACHMENT_STORE_OP_STORE,
            )
        } else {
            hdrRenderPass!!.begin(
                commandBuffer,
                hdrFramebuffer!!.handle,
                width,
                height,
                clearColor,
            )
        }
        VulkanPipelines.setViewportAndScissor(commandBuffer, width, height)
        pipeline.bind(commandBuffer)
        resources.recordDraws(commandBuffer, pipeline, frameSlot = 0)
        particles?.recordDraw(
            commandBuffer = commandBuffer,
            colorFormat = VulkanPostStack.HDR_FORMAT,
            depthFormat = depthTarget.format,
            dynamicRendering = dynamicRendering,
            renderPass = hdrRenderPass,
            camera = scene.camera,
            aspect = aspect,
            jitterNdc = jitter,
        )
        if (dynamicRendering) {
            VulkanPipelines.endDynamicRendering(commandBuffer)
        } else {
            hdrRenderPass!!.end(commandBuffer)
        }
        postStack.hdrTarget.layout = VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL
        depthTarget.layout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
        val params =
            PostFrameParams(
                camera = scene.camera,
                aspect = aspect,
                exposure = 1f,
                encodeSrgb = !ImageBarrierPlanner.isSrgbFormat(colorFormat),
            )
        postStack.record(commandBuffer, slot = 0, depthTarget = depthTarget, params = params)
        if (dynamicRendering) {
            colorTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
            VulkanPipelines.beginDynamicRendering(
                commandBuffer,
                colorTarget.view,
                VK10.VK_NULL_HANDLE,
                width,
                height,
                floatArrayOf(0f, 0f, 0f, 1f),
            )
        } else {
            compositeRenderPass!!.begin(
                commandBuffer,
                compositeFramebuffer!!.handle,
                width,
                height,
                floatArrayOf(0f, 0f, 0f, 1f),
            )
        }
        VulkanPipelines.setViewportAndScissor(commandBuffer, width, height)
        postStack.recordCompositeDraw(
            commandBuffer,
            slot = 0,
            pipeline =
                postStack.compositePipeline(
                    colorFormat,
                    dynamicRendering,
                    compositeRenderPass,
                ),
            params = params,
        )
        if (dynamicRendering) {
            VulkanPipelines.endDynamicRendering(commandBuffer)
            colorTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
        } else {
            compositeRenderPass!!.end(commandBuffer)
            colorTarget.layout = VulkanMapping.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR
            colorTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
        }
        if (lastFrame) {
            MemoryStack.stackPush().use { stack ->
                val region = VkBufferImageCopy.calloc(1, stack)
                region.bufferOffset(0).bufferRowLength(0).bufferImageHeight(0)
                region
                    .imageSubresource()
                    .aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT)
                    .mipLevel(0)
                    .baseArrayLayer(0)
                    .layerCount(1)
                region
                    .imageOffset()
                    .x(0)
                    .y(0)
                    .z(0)
                region
                    .imageExtent()
                    .width(width)
                    .height(height)
                    .depth(1)
                VK10.vkCmdCopyImageToBuffer(
                    commandBuffer,
                    colorTarget.handle,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    readbackBuffer.handle,
                    region,
                )
            }
        }
    }

    private fun vtRequests(
        scene: PbrScene,
        vtSystem: VulkanMaterialVtSystem,
        viewportHeight: Int,
    ): List<VtFeedbackRequest> =
        scene.instances.mapNotNull { instance ->
            if (instance.virtualMaterialId < 0) return@mapNotNull null
            val material =
                vtSystem.material(instance.virtualMaterialId)
                    ?: return@mapNotNull null
            val center =
                Vec3(
                    instance.modelMatrix[0, 3],
                    instance.modelMatrix[1, 3],
                    instance.modelMatrix[2, 3],
                )
            val radius = instance.mesh.vertices.maxOfOrNull { it.position.length() } ?: 1f
            VtFeedbackPacking.footprintRequest(
                material = material,
                instanceCenter = center,
                instanceRadius = radius,
                cameraPosition = scene.camera.position,
                viewportHeight = viewportHeight,
                fovYRadians = scene.camera.fovYRadians,
            )
        }
}

/**
 * Assembles the wave-9 wiring evidence report shared by capture
 * files, CI logs and presenter HUD dumps. Every system states
 * active-or-fallback with its exact reason; nothing is omitted
 * silently, so a lavapipe capture proves which paths really ran.
 */
public object WiringCaptureReport {
    @Suppress("LongParameterList")
    public fun build(
        deviceName: String,
        dynamicRendering: Boolean,
        postDescribe: String?,
        postFallbackReason: String?,
        velocityMode: String,
        velocityStats: String,
        csmStats: String,
        particleStats: String,
        vtStats: String,
        graphPasses: List<String>,
        extraLines: List<String> = emptyList(),
    ): String {
        val lines =
            mutableListOf(
                "ma3d wave9 wiring report",
                "device='$deviceName' dynamicRendering=$dynamicRendering",
                "post ${postDescribe ?: postFallbackReason ?: "direct (no post stack)"}",
                "velocity mode=$velocityMode $velocityStats",
                "csm $csmStats",
                "particles $particleStats",
                "vt $vtStats",
                "graph passes=$graphPasses",
            )
        lines += extraLines
        return lines.joinToString("\n")
    }

    /** True when every wave-9 system reports an active path. */
    public fun allActive(report: String): Boolean =
        !report.contains("unavailable") &&
            !report.contains("fallback") &&
            !report.contains("CAMERA_ONLY") &&
            !report.contains("NO_TAA")
}

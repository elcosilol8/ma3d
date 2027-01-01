package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.CullMode
import dev.ma3d.renderpbr.DescriptorBinding
import dev.ma3d.renderpbr.DescriptorKind
import dev.ma3d.renderpbr.DescriptorSetLayout
import dev.ma3d.renderpbr.FrontFace
import dev.ma3d.renderpbr.IndexType
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.RasterState
import dev.ma3d.renderpbr.SamplerDesc
import dev.ma3d.renderpbr.ShaderStage
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferCopy
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer

/**
 * Scene rendering on Vulkan: the same [PbrScene] the GL backend draws,
 * through real pipelines/descriptor sets/push constants.
 *
 * [VulkanSceneResources] owns everything extent-independent (shader
 * modules, layouts, sampler, textures, vertex/index buffers, per-frame
 * uniform buffers and descriptor sets) and is shared by the offscreen
 * capture path and the swapchain presenter, so both render identical
 * frames. Pipelines are created per target format by the caller because
 * swapchain format can change across recreation.
 *
 * Clip-space correction: Ma3d math produces OpenGL clip coordinates
 * (y up, z in [-1, 1]); Vulkan wants y down, z in [0, 1]. The correction
 * matrix is folded into view-projection on the CPU, which flips triangle
 * winding — hence CLOCKWISE front face in [pipelineConfig]. Readback rows
 * are then already top-first, matching [RgbaImage].
 */
public object VulkanClipCorrection {
    /** Row-major correction: y -> -y, z -> 0.5z + 0.5 (before divide). */
    public fun matrix(): Mat4 =
        Mat4.of(
            floatArrayOf(
                1f,
                0f,
                0f,
                0f,
                0f,
                -1f,
                0f,
                0f,
                0f,
                0f,
                0.5f,
                0.5f,
                0f,
                0f,
                0f,
                1f,
            ),
        )

    public fun viewProjection(
        camera: PbrCamera,
        aspect: Float,
    ): Mat4 = matrix() * camera.viewProjection(aspect)
}

/** CPU packing for the shader blocks; offsets come from [VulkanShaderLayout]. */
public object VulkanUniformPacking {
    public fun packScene(
        scene: PbrScene,
        aspect: Float,
        encodeSrgbInShader: Boolean,
    ): ByteArray {
        val writer = Std140Writer(VulkanShaderLayout.UNIFORM_BLOCK_BYTES)
        writer.putMat4(
            VulkanShaderLayout.OFFSET_VIEW_PROJECTION,
            VulkanClipCorrection.viewProjection(scene.camera, aspect),
        )
        writer.putVec4(
            VulkanShaderLayout.OFFSET_CAMERA_POSITION,
            scene.camera.position.x,
            scene.camera.position.y,
            scene.camera.position.z,
            scene.exposure,
        )
        for (light in 0 until VulkanShaderLayout.MAX_LIGHTS) {
            val direction = scene.lights.getOrNull(light)?.directionToLight
            writer.putVec4(
                VulkanShaderLayout.OFFSET_LIGHT_DIRECTIONS + light * VulkanShaderLayout.LIGHT_ARRAY_STRIDE,
                direction?.x ?: 0f,
                direction?.y ?: 1f,
                direction?.z ?: 0f,
                0f,
            )
            val radiance = scene.lights.getOrNull(light)?.radiance()
            writer.putVec4(
                VulkanShaderLayout.OFFSET_LIGHT_COLORS + light * VulkanShaderLayout.LIGHT_ARRAY_STRIDE,
                radiance?.x ?: 0f,
                radiance?.y ?: 0f,
                radiance?.z ?: 0f,
                0f,
            )
        }
        writer.putVec4(
            VulkanShaderLayout.OFFSET_AMBIENT_SKY,
            scene.ambient.skyColor.x,
            scene.ambient.skyColor.y,
            scene.ambient.skyColor.z,
            scene.ambient.intensity,
        )
        writer.putVec4(
            VulkanShaderLayout.OFFSET_AMBIENT_GROUND,
            scene.ambient.groundColor.x,
            scene.ambient.groundColor.y,
            scene.ambient.groundColor.z,
            0f,
        )
        writer.putVec4(
            VulkanShaderLayout.OFFSET_MISC,
            scene.lights.size.toFloat(),
            0f,
            if (encodeSrgbInShader) 1f else 0f,
            0f,
        )
        return writer.bytes()
    }

    public fun packPushConstants(instance: PbrInstance): ByteArray {
        val writer = Std140Writer(VulkanShaderLayout.PUSH_CONSTANT_BYTES)
        writer.putMat4(VulkanShaderLayout.PUSH_OFFSET_MODEL, instance.modelMatrix)
        val material = instance.material
        writer.putVec4(
            VulkanShaderLayout.PUSH_OFFSET_ALBEDO,
            material.albedo.r,
            material.albedo.g,
            material.albedo.b,
            material.albedo.a,
        )
        writer.putVec4(
            VulkanShaderLayout.PUSH_OFFSET_MATERIAL,
            material.metallic,
            material.roughness,
            if (instance.albedoMap != null) 1f else 0f,
            0f,
        )
        writer.putVec4(
            VulkanShaderLayout.PUSH_OFFSET_EMISSIVE,
            material.emissive.x,
            material.emissive.y,
            material.emissive.z,
            0f,
        )
        return writer.bytes()
    }
}

private class InstanceBuffers(
    val vertexBuffer: VulkanBuffer,
    val indexBuffer: VulkanBuffer,
    val indexCount: Int,
    val indexType: IndexType,
    val texture: VulkanImage,
    val pushConstants: ByteArray,
)

@Suppress("LongParameterList")
public class VulkanSceneResources private constructor(
    private val backend: VulkanBackend,
    public val scene: PbrScene,
    public val framesInFlight: Int,
    private val vertexShader: VulkanShaderModule,
    private val fragmentShader: VulkanShaderModule,
    private val setLayout: VulkanDescriptorSetLayout,
    public val pipelineLayout: VulkanPipelineLayout,
    private val sampler: VulkanSampler,
    private val descriptorPool: VulkanDescriptorPool,
    private val uniformBuffers: List<VulkanBuffer>,
    private val descriptorSets: List<List<Long>>,
    private val instances: List<InstanceBuffers>,
) : AutoCloseable {
    private var closed: Boolean = false

    public val instanceCount: Int
        get() = instances.size

    /** Pipeline for one target format set; caller owns and closes it. */
    public fun createPipeline(
        colorFormat: Int,
        depthFormat: Int?,
        dynamicRendering: Boolean,
        renderPass: VulkanRenderPass? = null,
        cache: VulkanPipelineCache? = null,
    ): VulkanGraphicsPipeline =
        VulkanPipelines.createGraphics(
            backend = backend,
            vertexShader = vertexShader,
            fragmentShader = fragmentShader,
            layout = pipelineLayout,
            config = pipelineConfig(colorFormat, depthFormat, dynamicRendering),
            renderPass = renderPass,
            cache = cache,
        )

    public fun pipelineConfig(
        colorFormat: Int,
        depthFormat: Int?,
        dynamicRendering: Boolean,
    ): VulkanGraphicsPipelineConfig =
        VulkanGraphicsPipelineConfig(
            vertexLayout = VertexPacking.STANDARD_LAYOUT,
            raster =
                RasterState(
                    cullMode = CullMode.BACK,
                    // Winding flips under the y-down clip correction.
                    frontFace = FrontFace.CLOCKWISE,
                ),
            colorFormats = listOf(colorFormat),
            depthFormat = depthFormat,
            dynamicRendering = dynamicRendering,
        )

    /** Writes the scene uniforms for [frameSlot]; call after its fence wait. */
    public fun updateUniforms(
        frameSlot: Int,
        aspect: Float,
        encodeSrgbInShader: Boolean,
    ) {
        updateUniforms(frameSlot, scene, aspect, encodeSrgbInShader)
    }

    /**
     * Writes uniforms from [currentScene] instead of the upload-time
     * scene: camera, lights, ambient, exposure and clear colour may
     * change every frame (editor orbit) without re-uploading meshes.
     * Instance data still comes from the uploaded scene, so callers must
     * keep the same instances for a given revision.
     */
    public fun updateUniforms(
        frameSlot: Int,
        currentScene: PbrScene,
        aspect: Float,
        encodeSrgbInShader: Boolean,
    ) {
        require(frameSlot in uniformBuffers.indices) { "frameSlot $frameSlot out of range" }
        backend.writeBuffer(
            uniformBuffers[frameSlot],
            0,
            VulkanUniformPacking.packScene(currentScene, aspect, encodeSrgbInShader),
        )
    }

    /** Records all instance draws; pipeline/viewport must already be set. */
    public fun recordDraws(
        commandBuffer: VkCommandBuffer,
        pipeline: VulkanGraphicsPipeline,
        frameSlot: Int,
    ) {
        require(frameSlot in descriptorSets.indices) { "frameSlot $frameSlot out of range" }
        instances.forEachIndexed { index, instance ->
            pipeline.bindDescriptorSet(commandBuffer, descriptorSets[frameSlot][index])
            pipeline.pushConstants(
                commandBuffer,
                setOf(ShaderStage.VERTEX, ShaderStage.FRAGMENT),
                0,
                instance.pushConstants,
            )
            MemoryStack.stackPush().use { stack ->
                val buffers = stack.mallocLong(1)
                buffers.put(0, instance.vertexBuffer.handle)
                val offsets = stack.mallocLong(1)
                offsets.put(0, 0L)
                VK10.vkCmdBindVertexBuffers(commandBuffer, 0, buffers, offsets)
            }
            VK10.vkCmdBindIndexBuffer(
                commandBuffer,
                instance.indexBuffer.handle,
                0,
                if (instance.indexType == IndexType.UINT16) {
                    VK10.VK_INDEX_TYPE_UINT16
                } else {
                    VK10.VK_INDEX_TYPE_UINT32
                },
            )
            VK10.vkCmdDrawIndexed(commandBuffer, instance.indexCount, 1, 0, 0, 0)
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { backend.waitIdle() }
        descriptorPool.close()
        for (instance in instances) {
            backend.destroyBuffer(instance.vertexBuffer)
            backend.destroyBuffer(instance.indexBuffer)
            instance.texture.close()
        }
        uniformBuffers.forEach { backend.destroyBuffer(it) }
        sampler.close()
        pipelineLayout.close()
        setLayout.close()
        vertexShader.close()
        fragmentShader.close()
    }

    public companion object {
        public fun descriptorLayoutDesc(): DescriptorSetLayout =
            DescriptorSetLayout(
                listOf(
                    DescriptorBinding(
                        binding = VulkanShaderLayout.UNIFORM_BINDING,
                        kind = DescriptorKind.UNIFORM_BUFFER,
                        stages = setOf(ShaderStage.VERTEX, ShaderStage.FRAGMENT),
                    ),
                    DescriptorBinding(
                        binding = VulkanShaderLayout.SAMPLER_BINDING,
                        kind = DescriptorKind.COMBINED_TEXTURE_SAMPLER,
                        stages = setOf(ShaderStage.FRAGMENT),
                    ),
                ),
            )

        /**
         * Uploads the whole scene. [framesInFlight] uniform buffers and
         * descriptor-set rows are created so the presenter never rewrites
         * uniforms a still-executing frame reads.
         */
        @Suppress("LongMethod")
        public fun create(
            backend: VulkanBackend,
            scene: PbrScene,
            framesInFlight: Int = 1,
        ): VulkanSceneResources {
            require(framesInFlight > 0) { "framesInFlight must be positive" }
            require(scene.instances.isNotEmpty()) { "scene has no instances to upload" }
            val apiVersion = backend.features.apiVersion
            val vertexShader =
                VulkanShaderModule.create(
                    backend,
                    ShaderStage.VERTEX,
                    VulkanShaders.pbrVertex(apiVersion),
                    label = "pbr-vertex",
                )
            val fragmentShader =
                try {
                    VulkanShaderModule.create(
                        backend,
                        ShaderStage.FRAGMENT,
                        VulkanShaders.pbrFragment(apiVersion),
                        label = "pbr-fragment",
                    )
                } catch (failure: Throwable) {
                    vertexShader.close()
                    throw failure
                }
            val setLayoutDesc = descriptorLayoutDesc()
            val setLayout = VulkanDescriptorSetLayout.create(backend, setLayoutDesc)
            val pipelineLayout =
                VulkanPipelineLayout.create(
                    backend,
                    listOf(setLayout),
                    listOf(
                        PushConstantRangeDesc(
                            stages = setOf(ShaderStage.VERTEX, ShaderStage.FRAGMENT),
                            offset = 0,
                            size = VulkanShaderLayout.PUSH_CONSTANT_BYTES,
                        ),
                    ),
                )
            val sampler =
                VulkanImages.createSampler(
                    backend,
                    SamplerDesc(maxAnisotropy = 8f),
                    label = "scene-sampler",
                )
            val whiteTexture = RgbaImage(1, 1).apply { fill(dev.ma3d.render.Color.WHITE) }
            val instances = mutableListOf<InstanceBuffers>()
            val uniformBuffers = mutableListOf<VulkanBuffer>()
            try {
                for (instance in scene.instances) {
                    val vertexBytes = VertexPacking.packVerticesToBytes(instance.mesh.vertices)
                    val indexType = VertexPacking.indexTypeFor(instance.mesh.vertices.size)
                    val indexBytes = VertexPacking.packIndices(instance.mesh.indices, indexType)
                    val vertexBuffer =
                        uploadBuffer(backend, vertexBytes, BufferUsage.VERTEX, "${instance.label}-vertices")
                    val indexBuffer =
                        uploadBuffer(backend, indexBytes, BufferUsage.INDEX, "${instance.label}-indices")
                    val texture =
                        VulkanImages.uploadRgba(
                            backend,
                            instance.albedoMap ?: whiteTexture,
                            label = "${instance.label}-albedo",
                        )
                    instances.add(
                        InstanceBuffers(
                            vertexBuffer = vertexBuffer,
                            indexBuffer = indexBuffer,
                            indexCount = instance.mesh.indices.size,
                            indexType = indexType,
                            texture = texture,
                            pushConstants = VulkanUniformPacking.packPushConstants(instance),
                        ),
                    )
                }
                repeat(framesInFlight) { slot ->
                    uniformBuffers.add(
                        backend.createBuffer(
                            VulkanShaderLayout.UNIFORM_BLOCK_BYTES.toLong(),
                            setOf(BufferUsage.UNIFORM),
                            MemoryKind.HOST_COHERENT,
                            "scene-uniforms-$slot",
                        ),
                    )
                }
                val descriptorPool =
                    VulkanDescriptorPool.create(
                        backend,
                        listOf(setLayoutDesc),
                        setsPerLayout = framesInFlight * instances.size,
                    )
                val descriptorSets =
                    List(framesInFlight) { slot ->
                        instances.map { instance ->
                            val set = descriptorPool.allocate(setLayout)
                            descriptorPool.writeBuffer(
                                set,
                                VulkanShaderLayout.UNIFORM_BINDING,
                                DescriptorKind.UNIFORM_BUFFER,
                                uniformBuffers[slot].handle,
                                offset = 0,
                                range = VulkanShaderLayout.UNIFORM_BLOCK_BYTES.toLong(),
                            )
                            descriptorPool.writeCombinedImageSampler(
                                set,
                                VulkanShaderLayout.SAMPLER_BINDING,
                                instance.texture.view,
                                sampler.handle,
                            )
                            set
                        }
                    }
                return VulkanSceneResources(
                    backend = backend,
                    scene = scene,
                    framesInFlight = framesInFlight,
                    vertexShader = vertexShader,
                    fragmentShader = fragmentShader,
                    setLayout = setLayout,
                    pipelineLayout = pipelineLayout,
                    sampler = sampler,
                    descriptorPool = descriptorPool,
                    uniformBuffers = uniformBuffers,
                    descriptorSets = descriptorSets,
                    instances = instances,
                )
            } catch (failure: Throwable) {
                for (instance in instances) {
                    runCatching { backend.destroyBuffer(instance.vertexBuffer) }
                    runCatching { backend.destroyBuffer(instance.indexBuffer) }
                    runCatching { instance.texture.close() }
                }
                uniformBuffers.forEach { runCatching { backend.destroyBuffer(it) } }
                runCatching { sampler.close() }
                runCatching { pipelineLayout.close() }
                runCatching { setLayout.close() }
                runCatching { vertexShader.close() }
                runCatching { fragmentShader.close() }
                throw failure
            }
        }

        /** Device-local buffer filled through a staging copy. */
        internal fun uploadBuffer(
            backend: VulkanBackend,
            bytes: ByteArray,
            usage: BufferUsage,
            label: String,
        ): VulkanBuffer {
            require(bytes.isNotEmpty()) { "cannot upload an empty buffer ('$label')" }
            val target =
                backend.createBuffer(
                    bytes.size.toLong(),
                    setOf(usage, BufferUsage.TRANSFER_DST),
                    MemoryKind.DEVICE_LOCAL,
                    label,
                )
            val staging =
                backend.createBuffer(
                    bytes.size.toLong(),
                    setOf(BufferUsage.TRANSFER_SRC),
                    MemoryKind.HOST_COHERENT,
                    "$label-staging",
                )
            try {
                backend.writeBuffer(staging, 0, bytes)
                backend.submitAndWait { commandBuffer ->
                    MemoryStack.stackPush().use { stack ->
                        val region =
                            VkBufferCopy
                                .calloc(1, stack)
                                .srcOffset(0)
                                .dstOffset(0)
                                .size(bytes.size.toLong())
                        VK10.vkCmdCopyBuffer(commandBuffer, staging.handle, target.handle, region)
                    }
                }
            } catch (failure: Throwable) {
                backend.destroyBuffer(target)
                throw failure
            } finally {
                backend.destroyBuffer(staging)
            }
            return target
        }
    }
}

/** Outcome of an offscreen Vulkan capture attempt. */
public sealed interface VulkanCaptureResult {
    public data class Success(
        public val image: RgbaImage,
        public val deviceName: String,
        public val dynamicRendering: Boolean,
        public val colorFormat: Int,
        public val depthFormat: Int,
    ) : VulkanCaptureResult {
        public fun describe(): String =
            "vulkan offscreen ${image.width}x${image.height} on '$deviceName' " +
                "dynamicRendering=$dynamicRendering colorFormat=$colorFormat depthFormat=$depthFormat " +
                "fingerprint=${image.fingerprint()}"
    }

    /** No usable Vulkan device here; declared, not an error. */
    public data class Unavailable(
        public val reason: String,
    ) : VulkanCaptureResult
}

/**
 * Headless Vulkan rendering to an image with readback: the evidence path
 * for CI lavapipe, where no surface exists. Renders the scene into an
 * sRGB color target + depth, copies to a host buffer and returns pixels.
 * Uses dynamic rendering when the device reports it, render pass +
 * framebuffer otherwise; both paths are exercised by the same code the
 * presenter uses.
 */
public object VulkanOffscreenRenderer {
    public fun capture(
        scene: PbrScene,
        width: Int = 960,
        height: Int = 720,
    ): VulkanCaptureResult {
        require(width > 0 && height > 0) { "capture extent must be positive" }
        val (backend, failure) = VulkanBackend.create()
        if (backend == null) {
            return VulkanCaptureResult.Unavailable(failure ?: "no usable Vulkan device")
        }
        backend.use { return captureWithBackend(it, scene, width, height) }
    }

    @Suppress("LongMethod")
    public fun captureWithBackend(
        backend: VulkanBackend,
        scene: PbrScene,
        width: Int,
        height: Int,
    ): VulkanCaptureResult.Success {
        require(width > 0 && height > 0) { "capture extent must be positive" }
        // Negotiated against the device: sRGB preferred, UNORM/BGRA
        // fallbacks instead of assuming one format is attachable.
        val colorFormat = VulkanImages.supportedColorFormat(backend)
        val colorTarget = VulkanImages.createColorTarget(backend, width, height, colorFormat)
        val depthTarget = VulkanImages.createDepthTarget(backend, width, height)
        val resources = VulkanSceneResources.create(backend, scene, framesInFlight = 1)
        val dynamicRendering = backend.features.dynamicRendering
        var renderPass: VulkanRenderPass? = null
        var framebuffer: VulkanFramebuffer? = null
        var pipeline: VulkanGraphicsPipeline? = null
        val readbackBuffer =
            backend.createBuffer(
                width.toLong() * height.toLong() * 4L,
                setOf(BufferUsage.TRANSFER_DST),
                MemoryKind.HOST_COHERENT,
                "capture-readback",
            )
        try {
            if (!dynamicRendering) {
                renderPass =
                    VulkanRenderPass.create(
                        backend,
                        listOf(
                            VulkanAttachmentDesc(
                                format = colorFormat,
                                finalLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            ),
                            VulkanAttachmentDesc(
                                format = depthTarget.format,
                                finalLayout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                                storeOp = dev.ma3d.renderpbr.StoreOp.DONT_CARE,
                            ),
                        ),
                    )
                framebuffer =
                    VulkanFramebuffer.create(
                        backend,
                        renderPass,
                        listOf(colorTarget.view, depthTarget.view),
                        width,
                        height,
                    )
            }
            pipeline =
                resources.createPipeline(
                    colorFormat = colorFormat,
                    depthFormat = depthTarget.format,
                    dynamicRendering = dynamicRendering,
                    renderPass = renderPass,
                )
            resources.updateUniforms(
                frameSlot = 0,
                aspect = width.toFloat() / height.toFloat(),
                encodeSrgbInShader = !ImageBarrierPlanner.isSrgbFormat(colorFormat),
            )
            val clear = scene.clearColor
            val clearColor = floatArrayOf(clear.r, clear.g, clear.b, clear.a)
            backend.submitAndWait { commandBuffer ->
                if (dynamicRendering) {
                    colorTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                    depthTarget.transition(
                        commandBuffer,
                        VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                    )
                    VulkanPipelines.beginDynamicRendering(
                        commandBuffer,
                        colorTarget.view,
                        depthTarget.view,
                        width,
                        height,
                        clearColor,
                    )
                } else {
                    // Render pass performs the initial/final transitions;
                    // track the resulting layouts for the copy below.
                    colorTarget.layout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
                    depthTarget.layout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
                    renderPass!!.begin(commandBuffer, framebuffer!!.handle, width, height, clearColor)
                }
                VulkanPipelines.setViewportAndScissor(commandBuffer, width, height)
                pipeline.bind(commandBuffer)
                resources.recordDraws(commandBuffer, pipeline, frameSlot = 0)
                if (dynamicRendering) {
                    VulkanPipelines.endDynamicRendering(commandBuffer)
                    colorTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                } else {
                    renderPass!!.end(commandBuffer)
                }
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
            val bytes = backend.readBuffer(readbackBuffer, 0, width * height * 4)
            val image =
                VulkanReadback.toRgbaImage(
                    bytes,
                    width,
                    height,
                    bgra = ImageBarrierPlanner.isBgraFormat(colorFormat),
                )
            return VulkanCaptureResult.Success(
                image = image,
                deviceName = backend.deviceInfo.name,
                dynamicRendering = dynamicRendering,
                colorFormat = colorFormat,
                depthFormat = depthTarget.format,
            )
        } finally {
            pipeline?.close()
            framebuffer?.close()
            renderPass?.close()
            backend.destroyBuffer(readbackBuffer)
            resources.close()
            depthTarget.close()
            colorTarget.close()
        }
    }

    /**
     * Minimal triangle through the same pipeline machinery but no scene
     * buffers: the smallest end-to-end proof (shader modules, pipeline,
     * dynamic viewport, readback) for bring-up on a new driver.
     */
    @Suppress("LongMethod")
    public fun captureTriangle(
        backend: VulkanBackend,
        width: Int = 256,
        height: Int = 256,
    ): RgbaImage {
        require(width > 0 && height > 0) { "capture extent must be positive" }
        val colorFormat = VulkanImages.supportedColorFormat(backend)
        val colorTarget = VulkanImages.createColorTarget(backend, width, height, colorFormat, "triangle-target")
        val apiVersion = backend.features.apiVersion
        val vertexShader =
            VulkanShaderModule.create(
                backend,
                ShaderStage.VERTEX,
                VulkanShaders.triangleVertex(apiVersion),
                label = "triangle-vertex",
            )
        val fragmentShader =
            VulkanShaderModule.create(
                backend,
                ShaderStage.FRAGMENT,
                VulkanShaders.triangleFragment(apiVersion),
                label = "triangle-fragment",
            )
        val layout =
            VulkanPipelineLayout.create(
                backend,
                emptyList(),
                listOf(
                    PushConstantRangeDesc(
                        stages = setOf(ShaderStage.FRAGMENT),
                        offset = 0,
                        size = VulkanShaderLayout.PUSH_CONSTANT_BYTES,
                    ),
                ),
            )
        val dynamicRendering = backend.features.dynamicRendering
        var renderPass: VulkanRenderPass? = null
        var framebuffer: VulkanFramebuffer? = null
        val readbackBuffer =
            backend.createBuffer(
                width.toLong() * height.toLong() * 4L,
                setOf(BufferUsage.TRANSFER_DST),
                MemoryKind.HOST_COHERENT,
                "triangle-readback",
            )
        try {
            if (!dynamicRendering) {
                renderPass =
                    VulkanRenderPass.create(
                        backend,
                        listOf(
                            VulkanAttachmentDesc(
                                format = colorFormat,
                                finalLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            ),
                        ),
                    )
                framebuffer =
                    VulkanFramebuffer.create(backend, renderPass, listOf(colorTarget.view), width, height)
            }
            val pipeline =
                VulkanPipelines.createGraphics(
                    backend = backend,
                    vertexShader = vertexShader,
                    fragmentShader = fragmentShader,
                    layout = layout,
                    config =
                        VulkanGraphicsPipelineConfig(
                            vertexLayout = null,
                            raster =
                                RasterState(
                                    cullMode = CullMode.NONE,
                                    frontFace = FrontFace.COUNTER_CLOCKWISE,
                                ),
                            depthStencil =
                                dev.ma3d.renderpbr.DepthStencilState(depthTest = false, depthWrite = false),
                            colorFormats = listOf(colorFormat),
                            depthFormat = null,
                            dynamicRendering = dynamicRendering,
                        ),
                    renderPass = renderPass,
                )
            try {
                val push = Std140Writer(VulkanShaderLayout.PUSH_CONSTANT_BYTES)
                push.putVec4(VulkanShaderLayout.PUSH_OFFSET_ALBEDO, 0.9f, 0.35f, 0.15f, 1f)
                backend.submitAndWait { commandBuffer ->
                    if (dynamicRendering) {
                        colorTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        VulkanPipelines.beginDynamicRendering(
                            commandBuffer,
                            colorTarget.view,
                            VK10.VK_NULL_HANDLE,
                            width,
                            height,
                            floatArrayOf(0.05f, 0.07f, 0.10f, 1f),
                        )
                    } else {
                        colorTarget.layout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
                        renderPass!!.begin(
                            commandBuffer,
                            framebuffer!!.handle,
                            width,
                            height,
                            floatArrayOf(0.05f, 0.07f, 0.10f, 1f),
                        )
                    }
                    VulkanPipelines.setViewportAndScissor(commandBuffer, width, height)
                    pipeline.bind(commandBuffer)
                    pipeline.pushConstants(
                        commandBuffer,
                        setOf(ShaderStage.FRAGMENT),
                        0,
                        push.bytes(),
                    )
                    VK10.vkCmdDraw(commandBuffer, 3, 1, 0, 0)
                    if (dynamicRendering) {
                        VulkanPipelines.endDynamicRendering(commandBuffer)
                        colorTarget.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                    } else {
                        renderPass!!.end(commandBuffer)
                    }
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
            } finally {
                pipeline.close()
            }
            val bytes = backend.readBuffer(readbackBuffer, 0, width * height * 4)
            return VulkanReadback.toRgbaImage(
                bytes,
                width,
                height,
                bgra = ImageBarrierPlanner.isBgraFormat(colorFormat),
            )
        } finally {
            framebuffer?.close()
            renderPass?.close()
            backend.destroyBuffer(readbackBuffer)
            layout.close()
            fragmentShader.close()
            vertexShader.close()
            colorTarget.close()
        }
    }
}

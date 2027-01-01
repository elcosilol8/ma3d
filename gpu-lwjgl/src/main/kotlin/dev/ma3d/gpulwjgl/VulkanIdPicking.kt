package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.IdBuffer
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.PickHit
import dev.ma3d.renderpbr.PickId
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy

/*
 * GPU ID picking: renders the scene's instance ids into an UNORM
 * target with depth testing and reads it back into an IdBuffer.
 *
 * This is the primary picking path (editor click/marquee, gameplay
 * hover): exact under occlusion, independent of mesh complexity, and
 * the same buffer serves click, marquee and coverage queries. Instance
 * ids are 1-based in scene order, matching the push-constant encoding
 * in VulkanUniformPacking.packPushConstants.
 */

/** Outcome of a GPU ID capture. */
public sealed interface IdPickingResult {
    public data class Success(
        public val buffer: IdBuffer,
        public val deviceName: String,
    ) : IdPickingResult {
        public fun pick(
            x: Int,
            y: Int,
        ): PickHit = buffer.pick(x, y)

        public fun describe(): String =
            "id picking ${buffer.width}x${buffer.height} on '$deviceName' " +
                "coverage=${buffer.coverage()}"
    }

    public data class Unavailable(
        public val reason: String,
    ) : IdPickingResult
}

public object VulkanIdPicking {
    /** UNORM is mandatory: sRGB would mangle the id encoding. */
    public const val ID_FORMAT: Int = VK10.VK_FORMAT_R8G8B8A8_UNORM

    /**
     * Captures instance ids for [scene] at [width]x[height]. The
     * scene's camera defines the view; pick coordinates are in capture
     * pixels (scale cursor coordinates by capture/display size).
     */
    public fun capture(
        scene: PbrScene,
        width: Int = 960,
        height: Int = 720,
    ): IdPickingResult {
        require(width > 0 && height > 0) { "capture extent must be positive" }
        require(scene.instances.size <= PickId.MAX_ID) {
            "scene has ${scene.instances.size} instances, id space is ${PickId.MAX_ID}"
        }
        val (backend, failure) = VulkanBackend.create()
        if (backend == null) {
            return IdPickingResult.Unavailable(failure ?: "no usable Vulkan device")
        }
        backend.use { return captureWithBackend(it, scene, width, height) }
    }

    @Suppress("LongMethod")
    public fun captureWithBackend(
        backend: VulkanBackend,
        scene: PbrScene,
        width: Int,
        height: Int,
    ): IdPickingResult.Success {
        require(width > 0 && height > 0) { "capture extent must be positive" }
        val colorTarget =
            VulkanImages.createColorTarget(backend, width, height, ID_FORMAT, "id-picking")
        val depthTarget = VulkanImages.createDepthTarget(backend, width, height)
        val resources = VulkanSceneResources.create(backend, scene, framesInFlight = 1)
        val dynamicRendering = backend.features.dynamicRendering
        var renderPass: VulkanRenderPass? = null
        var framebuffer: VulkanFramebuffer? = null
        var pipeline: VulkanGraphicsPipeline? = null
        var idShader: VulkanShaderModule? = null
        val readbackBuffer =
            backend.createBuffer(
                width.toLong() * height.toLong() * 4L,
                setOf(BufferUsage.TRANSFER_DST),
                MemoryKind.HOST_COHERENT,
                "id-readback",
            )
        try {
            if (!dynamicRendering) {
                renderPass =
                    VulkanRenderPass.create(
                        backend,
                        listOf(
                            VulkanAttachmentDesc(
                                format = ID_FORMAT,
                                finalLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                            ),
                            VulkanAttachmentDesc(
                                format = depthTarget.format,
                                finalLayout =
                                    VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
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
            val created =
                resources.createIdPipeline(
                    colorFormat = ID_FORMAT,
                    depthFormat = depthTarget.format,
                    dynamicRendering = dynamicRendering,
                    renderPass = renderPass,
                )
            pipeline = created.first
            idShader = created.second
            resources.updateUniforms(
                frameSlot = 0,
                aspect = width.toFloat() / height.toFloat(),
                encodeSrgbInShader = false,
                viewportWidth = width,
                viewportHeight = height,
            )
            backend.submitAndWait { commandBuffer ->
                if (dynamicRendering) {
                    colorTarget.transition(
                        commandBuffer,
                        VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    )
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
                        floatArrayOf(0f, 0f, 0f, 1f),
                    )
                } else {
                    colorTarget.layout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
                    depthTarget.layout =
                        VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
                    renderPass!!.begin(
                        commandBuffer,
                        framebuffer!!.handle,
                        width,
                        height,
                        floatArrayOf(0f, 0f, 0f, 1f),
                    )
                }
                VulkanPipelines.setViewportAndScissor(commandBuffer, width, height)
                pipeline!!.bind(commandBuffer)
                resources.recordDraws(commandBuffer, pipeline!!, frameSlot = 0)
                if (dynamicRendering) {
                    VulkanPipelines.endDynamicRendering(commandBuffer)
                    colorTarget.transition(
                        commandBuffer,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    )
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
            val buffer = IdBuffer(width, height)
            buffer.loadRgbaBytes(bytes)
            return IdPickingResult.Success(buffer, backend.deviceInfo.name)
        } finally {
            pipeline?.close()
            idShader?.close()
            framebuffer?.close()
            renderPass?.close()
            backend.destroyBuffer(readbackBuffer)
            resources.close()
            depthTarget.close()
            colorTarget.close()
        }
    }

    /**
     * Instance index (0-based) for a pick hit, or null for no hit.
     * Ids are 1-based scene order.
     */
    public fun instanceIndexOf(hit: PickHit): Int? = if (hit.isNone) null else hit.id - 1
}

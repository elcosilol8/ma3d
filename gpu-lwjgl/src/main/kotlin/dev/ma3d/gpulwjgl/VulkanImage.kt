package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.MemoryKind
import dev.ma3d.renderpbr.SamplerDesc
import dev.ma3d.renderpbr.TextureUsage
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkFormatProperties
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkSamplerCreateInfo

/**
 * Device images, samplers and layout transitions.
 *
 * Layout transitions are planned by pure logic ([ImageBarrierPlanner]:
 * old/new layout → stage/access masks) and recorded by one native
 * function, so the synchronization table is unit-tested exhaustively and
 * the recording code cannot invent its own masks. Getting these masks
 * wrong is the most common source of "works on lavapipe, corrupts on a
 * real GPU" bugs, which is exactly why they are data here.
 */
public data class ImageBarrierPlan(
    public val oldLayout: Int,
    public val newLayout: Int,
    public val srcStageMask: Int,
    public val dstStageMask: Int,
    public val srcAccessMask: Int,
    public val dstAccessMask: Int,
)

public object ImageBarrierPlanner {
    private fun stageFor(layout: Int): Int =
        when (layout) {
            VK10.VK_IMAGE_LAYOUT_UNDEFINED -> VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT
            VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL ->
                VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
            VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
            VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL,
            ->
                VK10.VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT or
                    VK10.VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT
            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT
            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            -> VK10.VK_PIPELINE_STAGE_TRANSFER_BIT
            VulkanMapping.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR -> VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT
            VK10.VK_IMAGE_LAYOUT_GENERAL -> VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT
            else -> VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT
        }

    private fun accessFor(
        layout: Int,
        isSource: Boolean,
    ): Int =
        when (layout) {
            VK10.VK_IMAGE_LAYOUT_UNDEFINED -> 0
            VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL ->
                if (isSource) {
                    VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                } else {
                    VK10.VK_ACCESS_COLOR_ATTACHMENT_READ_BIT or VK10.VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                }
            VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
                VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT or
                    VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
            VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL ->
                VK10.VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
            VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL -> VK10.VK_ACCESS_SHADER_READ_BIT
            VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> VK10.VK_ACCESS_TRANSFER_READ_BIT
            VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> VK10.VK_ACCESS_TRANSFER_WRITE_BIT
            VulkanMapping.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR -> 0
            else -> VK10.VK_ACCESS_MEMORY_READ_BIT or VK10.VK_ACCESS_MEMORY_WRITE_BIT
        }

    public fun plan(
        oldLayout: Int,
        newLayout: Int,
    ): ImageBarrierPlan {
        require(oldLayout != newLayout || oldLayout == VK10.VK_IMAGE_LAYOUT_UNDEFINED) {
            "barrier from a layout to itself is meaningless (old=$oldLayout new=$newLayout)"
        }
        return ImageBarrierPlan(
            oldLayout = oldLayout,
            newLayout = newLayout,
            srcStageMask = stageFor(oldLayout),
            dstStageMask = stageFor(newLayout),
            srcAccessMask = accessFor(oldLayout, isSource = true),
            dstAccessMask = accessFor(newLayout, isSource = false),
        )
    }

    /** Aspect mask for a format: depth/stencil formats are not color. */
    public fun aspectMaskFor(format: Int): Int =
        when (format) {
            VK10.VK_FORMAT_D16_UNORM,
            VK10.VK_FORMAT_D32_SFLOAT,
            VK10.VK_FORMAT_X8_D24_UNORM_PACK32,
            -> VK10.VK_IMAGE_ASPECT_DEPTH_BIT
            VK10.VK_FORMAT_D24_UNORM_S8_UINT,
            VK10.VK_FORMAT_D32_SFLOAT_S8_UINT,
            VK10.VK_FORMAT_D16_UNORM_S8_UINT,
            -> VK10.VK_IMAGE_ASPECT_DEPTH_BIT or VK10.VK_IMAGE_ASPECT_STENCIL_BIT
            else -> VK10.VK_IMAGE_ASPECT_COLOR_BIT
        }

    public fun isDepthFormat(format: Int): Boolean = aspectMaskFor(format) and VK10.VK_IMAGE_ASPECT_DEPTH_BIT != 0

    /**
     * Depth format preference: D32 float first (precision, no stencil
     * waste), then D24S8, D16. [supported] is the set of formats whose
     * optimal-tiling features include depth-stencil attachment.
     */
    public fun chooseDepthFormat(supported: Set<Int>): Int? =
        listOf(
            VK10.VK_FORMAT_D32_SFLOAT,
            VK10.VK_FORMAT_D24_UNORM_S8_UINT,
            VK10.VK_FORMAT_D16_UNORM,
        ).firstOrNull { it in supported }

    /**
     * Offscreen color format preference: sRGB first (hardware encode,
     * shader outputs linear), UNORM as the negotiated fallback (the
     * scene shader then encodes sRGB itself). [supported] is the set of
     * formats whose optimal-tiling features include color attachment
     * and transfer source, which is what capture + readback need.
     */
    public fun chooseColorFormat(supported: Set<Int>): Int? =
        listOf(
            VK10.VK_FORMAT_R8G8B8A8_SRGB,
            VK10.VK_FORMAT_R8G8B8A8_UNORM,
            VK10.VK_FORMAT_B8G8R8A8_SRGB,
            VK10.VK_FORMAT_B8G8R8A8_UNORM,
        ).firstOrNull { it in supported }

    /** True for formats whose readback bytes are BGRA-ordered. */
    public fun isBgraFormat(format: Int): Boolean = format == VK10.VK_FORMAT_B8G8R8A8_SRGB || format == VK10.VK_FORMAT_B8G8R8A8_UNORM

    /** True when the framebuffer performs the sRGB encode in hardware. */
    public fun isSrgbFormat(format: Int): Boolean = format == VK10.VK_FORMAT_R8G8B8A8_SRGB || format == VK10.VK_FORMAT_B8G8R8A8_SRGB
}

/** Readback byte manipulation, pure and tested without a device. */
public object VulkanReadback {
    /**
     * Converts tightly-packed or row-padded BGRA/RGBA bytes to the RGBA8
     * rows [RgbaImage] expects (top-first; Vulkan framebuffer rows already
     * are, unlike GL readback).
     */
    public fun toRgbaImage(
        bytes: ByteArray,
        width: Int,
        height: Int,
        rowPitchBytes: Int = width * 4,
        bgra: Boolean = false,
    ): RgbaImage {
        require(width > 0 && height > 0) { "extent must be positive" }
        require(rowPitchBytes >= width * 4) { "row pitch $rowPitchBytes smaller than ${width * 4}" }
        require(bytes.size >= rowPitchBytes * (height - 1) + width * 4) {
            "readback buffer ${bytes.size} bytes too small for ${width}x$height pitch $rowPitchBytes"
        }
        val out = ByteArray(width * height * 4)
        for (y in 0 until height) {
            val srcRow = y * rowPitchBytes
            val dstRow = y * width * 4
            if (bgra) {
                for (x in 0 until width) {
                    val src = srcRow + x * 4
                    val dst = dstRow + x * 4
                    out[dst] = bytes[src + 2]
                    out[dst + 1] = bytes[src + 1]
                    out[dst + 2] = bytes[src]
                    out[dst + 3] = bytes[src + 3]
                }
            } else {
                System.arraycopy(bytes, srcRow, out, dstRow, width * 4)
            }
        }
        return RgbaImage(width, height, out)
    }

    /**
     * Converts tightly-packed RGBA16F readback bytes (little-endian half
     * floats, the mandatory storage-image fallback format) to the RGBA8
     * rows [RgbaImage] expects, clamping to [0, 1].
     */
    public fun fromRgba16f(
        bytes: ByteArray,
        width: Int,
        height: Int,
    ): RgbaImage {
        require(width > 0 && height > 0) { "extent must be positive" }
        require(bytes.size >= width * height * 8) {
            "RGBA16F readback buffer ${bytes.size} bytes too small for ${width}x$height"
        }
        val out = ByteArray(width * height * 4)
        for (index in 0 until width * height * 4) {
            val half =
                (bytes[index * 2].toInt() and 0xFF) or
                    ((bytes[index * 2 + 1].toInt() and 0xFF) shl 8)
            val value = halfToFloat(half).coerceIn(0f, 1f)
            out[index] = (value * 255f + 0.5f).toInt().toByte()
        }
        return RgbaImage(width, height, out)
    }

    /** IEEE 754 binary16 to binary32, including subnormals and NaN. */
    public fun halfToFloat(half: Int): Float {
        val sign = if (half and 0x8000 != 0) -1f else 1f
        val exponent = (half ushr 10) and 0x1F
        val fraction = half and 0x3FF
        return when {
            exponent == 0 -> sign * (fraction / 1024f) * 6.103515625e-5f // 2^-14 subnormal scale
            exponent == 0x1F -> if (fraction == 0) sign * Float.POSITIVE_INFINITY else Float.NaN
            else -> sign * (1f + fraction / 1024f) * Math.pow(2.0, (exponent - 15).toDouble()).toFloat()
        }
    }

    /** Row pitch a copy needs for [width] RGBA8 texels at [alignment]. */
    public fun alignedRowPitch(
        width: Int,
        alignment: Int = 256,
    ): Int {
        require(width > 0 && alignment > 0) { "width/alignment must be positive" }
        val rowBytes = width * 4
        return (rowBytes + alignment - 1) / alignment * alignment
    }
}

public class VulkanImage internal constructor(
    private val backend: VulkanBackend,
    public val handle: Long,
    public val memory: Long,
    public val view: Long,
    public val width: Int,
    public val height: Int,
    public val format: Int,
    public val usage: Int,
    public val label: String,
) : AutoCloseable {
    /** Current layout as tracked by [transition]; starts UNDEFINED. */
    public var layout: Int = VK10.VK_IMAGE_LAYOUT_UNDEFINED
        internal set

    private var closed: Boolean = false

    public val isClosed: Boolean
        get() = closed

    public val aspectMask: Int
        get() = ImageBarrierPlanner.aspectMaskFor(format)

    /** Records a layout transition into [commandBuffer] and tracks it. */
    public fun transition(
        commandBuffer: VkCommandBuffer,
        newLayout: Int,
    ) {
        // Persistent targets (editor viewport) re-enter the same layout
        // every frame; that is a no-op, not a barrier.
        if (layout == newLayout) return
        recordBarrier(backend, commandBuffer, handle, aspectMask, layout, newLayout)
        layout = newLayout
    }

    /**
     * Records a caller-planned barrier (precise stage/access masks, e.g.
     * [ComputeBarriers]) and tracks the resulting layout. The plan's old
     * layout must match the tracked layout, so a stale plan fails here
     * instead of corrupting synchronization on the device.
     */
    public fun transitionPlanned(
        commandBuffer: VkCommandBuffer,
        plan: ImageBarrierPlan,
    ) {
        require(plan.oldLayout == layout) {
            "barrier plan oldLayout=${plan.oldLayout} but image '$label' is in layout $layout"
        }
        recordBarrier(backend, commandBuffer, handle, aspectMask, plan)
        layout = plan.newLayout
    }

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyImageView(backend.device, view, null)
        VK10.vkDestroyImage(backend.device, handle, null)
        VK10.vkFreeMemory(backend.device, memory, null)
    }

    public companion object {
        internal fun recordBarrier(
            backend: VulkanBackend,
            commandBuffer: VkCommandBuffer,
            image: Long,
            aspectMask: Int,
            oldLayout: Int,
            newLayout: Int,
        ) {
            recordBarrier(backend, commandBuffer, image, aspectMask, ImageBarrierPlanner.plan(oldLayout, newLayout))
        }

        internal fun recordBarrier(
            backend: VulkanBackend,
            commandBuffer: VkCommandBuffer,
            image: Long,
            aspectMask: Int,
            plan: ImageBarrierPlan,
        ) {
            MemoryStack.stackPush().use { stack ->
                val barrier =
                    VkImageMemoryBarrier
                        .calloc(1, stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER)
                        .oldLayout(plan.oldLayout)
                        .newLayout(plan.newLayout)
                        .srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED)
                        .image(image)
                        .srcAccessMask(plan.srcAccessMask)
                        .dstAccessMask(plan.dstAccessMask)
                barrier
                    .subresourceRange()
                    .aspectMask(aspectMask)
                    .baseMipLevel(0)
                    .levelCount(1)
                    .baseArrayLayer(0)
                    .layerCount(1)
                VK10.vkCmdPipelineBarrier(
                    commandBuffer,
                    plan.srcStageMask,
                    plan.dstStageMask,
                    0,
                    null,
                    null,
                    barrier,
                )
            }
        }
    }
}

public object VulkanImages {
    public fun create(
        backend: VulkanBackend,
        width: Int,
        height: Int,
        format: Int,
        usage: Int,
        label: String = "",
        sampleCount: Int = VK10.VK_SAMPLE_COUNT_1_BIT,
    ): VulkanImage {
        require(width > 0 && height > 0) { "image extent must be positive" }
        require(usage != 0) { "image usage must not be empty" }
        MemoryStack.stackPush().use { stack ->
            val createInfo =
                VkImageCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO)
                    .imageType(VK10.VK_IMAGE_TYPE_2D)
                    .format(format)
                    .extent { extent -> extent.width(width).height(height).depth(1) }
                    .mipLevels(1)
                    .arrayLayers(1)
                    .samples(sampleCount)
                    .tiling(VK10.VK_IMAGE_TILING_OPTIMAL)
                    .usage(usage)
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK10.VK_IMAGE_LAYOUT_UNDEFINED)
            val imagePointer = stack.mallocLong(1)
            checkVk(
                VK10.vkCreateImage(backend.device, createInfo, null, imagePointer),
                "vkCreateImage(label='$label', ${width}x$height, format=$format, usage=$usage)",
            )
            val image = imagePointer[0]
            try {
                val requirements = VkMemoryRequirements.calloc(stack)
                VK10.vkGetImageMemoryRequirements(backend.device, image, requirements)
                val (memory, _) =
                    backend.allocateMemory(
                        requirements,
                        VK10.VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                        "image '$label' memory",
                    )
                checkVk(VK10.vkBindImageMemory(backend.device, image, memory, 0), "vkBindImageMemory")
                val view =
                    VulkanSwapchain.createImageView(
                        backend,
                        image,
                        format,
                        ImageBarrierPlanner.aspectMaskFor(format),
                    )
                return VulkanImage(backend, image, memory, view, width, height, format, usage, label)
            } catch (failure: Throwable) {
                VK10.vkDestroyImage(backend.device, image, null)
                throw failure
            }
        }
    }

    public fun createColorTarget(
        backend: VulkanBackend,
        width: Int,
        height: Int,
        format: Int = VK10.VK_FORMAT_R8G8B8A8_SRGB,
        label: String = "color-target",
    ): VulkanImage =
        create(
            backend,
            width,
            height,
            format,
            VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or
                VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT or
                VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
            label,
        )

    /** Depth target in the best supported format; typed failure if none. */
    public fun createDepthTarget(
        backend: VulkanBackend,
        width: Int,
        height: Int,
        label: String = "depth-target",
    ): VulkanImage {
        val format =
            supportedDepthFormat(backend)
                ?: throw VulkanCallException(
                    "no depth format supports DEPTH_STENCIL_ATTACHMENT",
                    VK10.VK_ERROR_FORMAT_NOT_SUPPORTED,
                )
        return create(
            backend,
            width,
            height,
            format,
            VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT,
            label,
        )
    }

    /**
     * Shadow atlas: depth attachment that is also sampled by the PBR
     * fragment. Format must support both uses; D32_SFLOAT first.
     */
    public fun createShadowAtlas(
        backend: VulkanBackend,
        size: Int,
        label: String = "shadow-atlas",
    ): VulkanImage {
        require(size > 0) { "shadow atlas size must be positive" }
        val candidates =
            listOf(
                VK10.VK_FORMAT_D32_SFLOAT,
                VK10.VK_FORMAT_D24_UNORM_S8_UINT,
                VK10.VK_FORMAT_D16_UNORM,
            )
        val needed =
            VK10.VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT or
                VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT
        val format =
            candidates.firstOrNull { candidate ->
                formatFeatures(backend, candidate) and needed == needed
            } ?: throw VulkanCallException(
                "no depth format supports attachment+sampled for shadow atlas",
                VK10.VK_ERROR_FORMAT_NOT_SUPPORTED,
            )
        return create(
            backend,
            size,
            size,
            format,
            VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT or
                VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
            label,
        )
    }

    public fun supportedDepthFormat(backend: VulkanBackend): Int? {
        val candidates =
            listOf(
                VK10.VK_FORMAT_D32_SFLOAT,
                VK10.VK_FORMAT_D24_UNORM_S8_UINT,
                VK10.VK_FORMAT_D16_UNORM,
            )
        val supported = mutableSetOf<Int>()
        MemoryStack.stackPush().use { stack ->
            val properties = VkFormatProperties.calloc(stack)
            for (format in candidates) {
                VK10.vkGetPhysicalDeviceFormatProperties(backend.physicalDevice, format, properties)
                val features = properties.optimalTilingFeatures()
                if (features and VK10.VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT != 0) {
                    supported.add(format)
                }
            }
        }
        return ImageBarrierPlanner.chooseDepthFormat(supported)
    }

    /** Whether [format] can be a color attachment with optimal tiling. */
    public fun formatSupportsColorAttachment(
        backend: VulkanBackend,
        format: Int,
    ): Boolean = formatFeatures(backend, format) and VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT != 0

    /** Whether [format] can be sampled (combined image sampler) with optimal tiling. */
    public fun formatSupportsSampledImage(
        backend: VulkanBackend,
        format: Int,
    ): Boolean = formatFeatures(backend, format) and VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT != 0

    /**
     * Best depth format usable both as attachment and as sampled image
     * (post passes read scene depth), or null when the device offers
     * none — the caller declares a post fallback, never fakes depth.
     */
    public fun sampledDepthFormat(backend: VulkanBackend): Int? {
        val candidates =
            listOf(
                VK10.VK_FORMAT_D32_SFLOAT,
                VK10.VK_FORMAT_D24_UNORM_S8_UINT,
                VK10.VK_FORMAT_D16_UNORM,
            )
        val needed =
            VK10.VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT or
                VK10.VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT
        return candidates.firstOrNull { candidate ->
            formatFeatures(backend, candidate) and needed == needed
        }
    }

    /** Whether [format] can back a storage image with optimal tiling. */
    public fun formatSupportsStorageImage(
        backend: VulkanBackend,
        format: Int,
    ): Boolean = formatFeatures(backend, format) and VK10.VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT != 0

    /** Whether [format] can be copied to a buffer with optimal tiling. */
    public fun formatSupportsTransferSource(
        backend: VulkanBackend,
        format: Int,
    ): Boolean = formatFeatures(backend, format) and VK11.VK_FORMAT_FEATURE_TRANSFER_SRC_BIT != 0

    private fun formatFeatures(
        backend: VulkanBackend,
        format: Int,
    ): Int =
        MemoryStack.stackPush().use { stack ->
            val properties = VkFormatProperties.calloc(stack)
            VK10.vkGetPhysicalDeviceFormatProperties(backend.physicalDevice, format, properties)
            properties.optimalTilingFeatures()
        }

    /**
     * Negotiates the offscreen color format against what the device
     * reports (color attachment + transfer source for readback), sRGB
     * preferred. Typed failure naming the device when nothing usable
     * is reported, rather than a driver rejection at image creation.
     */
    public fun supportedColorFormat(backend: VulkanBackend): Int {
        val candidates =
            listOf(
                VK10.VK_FORMAT_R8G8B8A8_SRGB,
                VK10.VK_FORMAT_R8G8B8A8_UNORM,
                VK10.VK_FORMAT_B8G8R8A8_SRGB,
                VK10.VK_FORMAT_B8G8R8A8_UNORM,
            )
        val withTransfer =
            VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT or VK11.VK_FORMAT_FEATURE_TRANSFER_SRC_BIT
        val attachmentOnly = VK10.VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT
        // Prefer formats reporting both attachment and transfer-source;
        // some drivers leave the transfer bit unset for formats that
        // still copy fine, so attachment support alone is the fallback.
        val supported =
            candidates
                .filter { format -> formatFeatures(backend, format) and withTransfer == withTransfer }
                .toSet()
                .ifEmpty {
                    candidates
                        .filter { format -> formatFeatures(backend, format) and attachmentOnly == attachmentOnly }
                        .toSet()
                }
        return ImageBarrierPlanner.chooseColorFormat(supported)
            ?: throw VulkanCallException(
                "no RGBA8/BGRA8 color-attachment format on device '${backend.deviceInfo.name}'",
                VK10.VK_ERROR_FORMAT_NOT_SUPPORTED,
            )
    }

    /**
     * Uploads RGBA8 pixels into a sampled image through a staging buffer:
     * UNDEFINED → TRANSFER_DST, copy, → SHADER_READ_ONLY, one synchronous
     * submission. The image must have TRANSFER_DST + SAMPLED usage.
     */
    public fun uploadRgba(
        backend: VulkanBackend,
        image: RgbaImage,
        format: Int = VK10.VK_FORMAT_R8G8B8A8_SRGB,
        label: String = "texture",
    ): VulkanImage {
        val target =
            create(
                backend,
                image.width,
                image.height,
                format,
                VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT or VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                label,
            )
        val staging =
            backend.createBuffer(
                image.pixels.size.toLong(),
                setOf(BufferUsage.TRANSFER_SRC),
                MemoryKind.HOST_COHERENT,
                "$label-staging",
            )
        try {
            backend.writeBuffer(staging, 0, image.pixels)
            backend.submitAndWait { commandBuffer ->
                target.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                MemoryStack.stackPush().use { stack ->
                    val region = VkBufferImageCopy.calloc(1, stack)
                    region
                        .bufferOffset(0)
                        .bufferRowLength(0)
                        .bufferImageHeight(0)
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
                        .width(image.width)
                        .height(image.height)
                        .depth(1)
                    VK10.vkCmdCopyBufferToImage(
                        commandBuffer,
                        staging.handle,
                        target.handle,
                        VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                        region,
                    )
                }
                target.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
            }
        } catch (failure: Throwable) {
            target.close()
            throw failure
        } finally {
            backend.destroyBuffer(staging)
        }
        return target
    }

    public fun createSampler(
        backend: VulkanBackend,
        desc: SamplerDesc = SamplerDesc(),
        label: String = "sampler",
    ): VulkanSampler {
        val anisotropy =
            if (backend.features.samplerAnisotropy && desc.maxAnisotropy > 1f) {
                minOf(desc.maxAnisotropy, backend.features.maxSamplerAnisotropy)
            } else {
                1f
            }
        MemoryStack.stackPush().use { stack ->
            val createInfo =
                VkSamplerCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO)
                    .magFilter(VulkanMapping.filterMode(desc.magFilter))
                    .minFilter(VulkanMapping.filterMode(desc.minFilter))
                    .mipmapMode(VulkanMapping.mipmapMode(desc.mipFilter))
                    .addressModeU(VulkanMapping.addressMode(desc.addressU))
                    .addressModeV(VulkanMapping.addressMode(desc.addressV))
                    .addressModeW(VulkanMapping.addressMode(desc.addressW))
                    .anisotropyEnable(anisotropy > 1f)
                    .maxAnisotropy(anisotropy)
                    .compareEnable(desc.compareOp != null)
                    .minLod(desc.minLod)
                    .maxLod(desc.maxLod)
                    .borderColor(VK10.VK_BORDER_COLOR_FLOAT_OPAQUE_BLACK)
                    .unnormalizedCoordinates(false)
            val compareOp = desc.compareOp
            if (compareOp != null) {
                createInfo.compareOp(VulkanMapping.compareOp(compareOp))
            }
            val samplerPointer = stack.mallocLong(1)
            checkVk(
                VK10.vkCreateSampler(backend.device, createInfo, null, samplerPointer),
                "vkCreateSampler(label='$label', anisotropy=$anisotropy)",
            )
            return VulkanSampler(backend, samplerPointer[0], anisotropy, label)
        }
    }

    /** Convenience: GpuFormat/TextureUsage vocabulary → native image. */
    public fun createFromDesc(
        backend: VulkanBackend,
        width: Int,
        height: Int,
        format: GpuFormat,
        usage: Set<TextureUsage>,
        label: String = "",
    ): VulkanImage = create(backend, width, height, VulkanMapping.format(format), VulkanMapping.imageUsage(usage), label)
}

public class VulkanSampler internal constructor(
    private val backend: VulkanBackend,
    public val handle: Long,
    public val anisotropy: Float,
    public val label: String,
) : AutoCloseable {
    private var closed: Boolean = false

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroySampler(backend.device, handle, null)
    }
}

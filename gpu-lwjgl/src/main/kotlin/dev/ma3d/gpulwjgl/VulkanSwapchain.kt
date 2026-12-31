package dev.ma3d.gpulwjgl

import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.KHRSurface
import org.lwjgl.vulkan.KHRSwapchain
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkExtent2D
import org.lwjgl.vulkan.VkImageViewCreateInfo
import org.lwjgl.vulkan.VkPresentInfoKHR
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR
import org.lwjgl.vulkan.VkSurfaceFormatKHR
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR

/**
 * Swapchain negotiation and lifecycle.
 *
 * Negotiation is pure: surface capabilities/formats/present modes arrive as
 * data (filled by the native query below) and [SwapchainNegotiation] picks
 * format, present mode, extent, image count, transform, composite alpha and
 * sharing mode deterministically, with a declared failure instead of a
 * guess when the surface cannot satisfy the request. That makes the part
 * of Vulkan presentation that differs most between drivers — and breaks
 * most often on resize — fully unit-testable headless.
 *
 * The native [VulkanSwapchain] then owns exactly one VkSwapchainKHR plus
 * its image views; recreation builds the new swapchain with the old one as
 * `oldSwapchain` (the driver retires it safely) and destroys the old views
 * only after the device is idle, which is the ordering validation layers
 * insist on.
 */
public data class SurfaceFormatChoice(
    public val format: Int,
    public val colorSpace: Int,
) {
    public val isSrgb: Boolean
        get() = format == VK10.VK_FORMAT_B8G8R8A8_SRGB || format == VK10.VK_FORMAT_R8G8B8A8_SRGB

    /** True when readback bytes are BGRA-ordered and need a channel swap. */
    public val isBgra: Boolean
        get() =
            format == VK10.VK_FORMAT_B8G8R8A8_SRGB ||
                format == VK10.VK_FORMAT_B8G8R8A8_UNORM ||
                format == VK10.VK_FORMAT_B8G8R8A8_SNORM
}

public data class SurfaceCapabilitiesData(
    public val minImageCount: Int,
    public val maxImageCount: Int,
    /** -1 when the surface lets the application choose (0xFFFFFFFF sentinel). */
    public val currentExtentWidth: Int,
    public val currentExtentHeight: Int,
    public val minExtentWidth: Int,
    public val minExtentHeight: Int,
    public val maxExtentWidth: Int,
    public val maxExtentHeight: Int,
    public val currentTransform: Int,
    public val supportedTransforms: Int,
    public val supportedCompositeAlpha: Int,
    public val supportedUsageFlags: Int,
) {
    public val extentIsFixed: Boolean
        get() = currentExtentWidth >= 0 && currentExtentHeight >= 0
}

public enum class PresentModePreference {
    /** FIFO: vsync, no tearing, guaranteed by the specification. */
    VSYNC,

    /** MAILBOX when available (low latency, no tearing), else FIFO. */
    LOW_LATENCY,

    /** IMMEDIATE/FIFO_RELAXED when available (tearing possible), else FIFO. */
    UNCAPPED,
}

public data class SwapchainConfig(
    public val desiredWidth: Int,
    public val desiredHeight: Int,
    public val presentMode: PresentModePreference = PresentModePreference.LOW_LATENCY,
    /** 0 = minImageCount + 1 (the usual double/triple-buffer choice). */
    public val desiredImageCount: Int = 0,
    public val preferSrgb: Boolean = true,
) {
    init {
        require(desiredWidth > 0 && desiredHeight > 0) { "desired extent must be positive" }
        require(desiredImageCount >= 0) { "desiredImageCount must be >= 0" }
    }
}

public data class NegotiatedSwapchain(
    public val format: SurfaceFormatChoice,
    public val presentMode: Int,
    public val width: Int,
    public val height: Int,
    public val imageCount: Int,
    public val preTransform: Int,
    public val compositeAlpha: Int,
    public val imageUsage: Int,
    public val sharingMode: Int,
    public val queueFamilyIndices: List<Int>,
) {
    public val presentModeName: String
        get() = SwapchainNegotiation.presentModeName(presentMode)

    public fun describe(): String =
        "${width}x$height format=${format.format} colorSpace=${format.colorSpace} " +
            "present=$presentModeName images=$imageCount sharing=$sharingMode"
}

public sealed interface SwapchainNegotiationResult {
    public data class Success(
        public val negotiated: NegotiatedSwapchain,
    ) : SwapchainNegotiationResult

    public data class Failure(
        public val reason: String,
    ) : SwapchainNegotiationResult
}

public object SwapchainNegotiation {
    public fun presentModeName(mode: Int): String =
        when (mode) {
            KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR -> "IMMEDIATE"
            KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR -> "MAILBOX"
            KHRSurface.VK_PRESENT_MODE_FIFO_KHR -> "FIFO"
            KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR -> "FIFO_RELAXED"
            else -> "PRESENT_MODE_$mode"
        }

    /** Ordered present-mode candidates for a preference; FIFO always last. */
    public fun presentModeCandidates(preference: PresentModePreference): List<Int> =
        when (preference) {
            PresentModePreference.VSYNC ->
                listOf(KHRSurface.VK_PRESENT_MODE_FIFO_KHR)
            PresentModePreference.LOW_LATENCY ->
                listOf(
                    KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR,
                    KHRSurface.VK_PRESENT_MODE_FIFO_KHR,
                )
            PresentModePreference.UNCAPPED ->
                listOf(
                    KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR,
                    KHRSurface.VK_PRESENT_MODE_FIFO_RELAXED_KHR,
                    KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR,
                    KHRSurface.VK_PRESENT_MODE_FIFO_KHR,
                )
        }

    public fun choosePresentMode(
        available: List<Int>,
        preference: PresentModePreference,
    ): Int? = presentModeCandidates(preference).firstOrNull { it in available } ?: available.firstOrNull()

    /**
     * Format choice: sRGB BGRA/RGBA with the sRGB nonlinear color space
     * first (the shader outputs linear and the framebuffer encodes), then
     * any sRGB format, then UNORM variants, then whatever exists. A single
     * VK_FORMAT_UNDEFINED entry means "no preference" per the spec.
     */
    public fun chooseFormat(
        available: List<SurfaceFormatChoice>,
        preferSrgb: Boolean = true,
    ): SurfaceFormatChoice? {
        if (available.isEmpty()) return null
        if (available.size == 1 && available[0].format == VK10.VK_FORMAT_UNDEFINED) {
            return SurfaceFormatChoice(
                if (preferSrgb) VK10.VK_FORMAT_B8G8R8A8_SRGB else VK10.VK_FORMAT_B8G8R8A8_UNORM,
                KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR,
            )
        }
        val srgbSpace = KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
        val preferred =
            if (preferSrgb) {
                listOf(
                    SurfaceFormatChoice(VK10.VK_FORMAT_B8G8R8A8_SRGB, srgbSpace),
                    SurfaceFormatChoice(VK10.VK_FORMAT_R8G8B8A8_SRGB, srgbSpace),
                    SurfaceFormatChoice(VK10.VK_FORMAT_B8G8R8A8_UNORM, srgbSpace),
                    SurfaceFormatChoice(VK10.VK_FORMAT_R8G8B8A8_UNORM, srgbSpace),
                )
            } else {
                listOf(
                    SurfaceFormatChoice(VK10.VK_FORMAT_B8G8R8A8_UNORM, srgbSpace),
                    SurfaceFormatChoice(VK10.VK_FORMAT_R8G8B8A8_UNORM, srgbSpace),
                    SurfaceFormatChoice(VK10.VK_FORMAT_B8G8R8A8_SRGB, srgbSpace),
                    SurfaceFormatChoice(VK10.VK_FORMAT_R8G8B8A8_SRGB, srgbSpace),
                )
            }
        return preferred.firstOrNull { it in available }
            ?: available.firstOrNull { it.colorSpace == srgbSpace }
            ?: available.first()
    }

    public fun chooseExtent(
        capabilities: SurfaceCapabilitiesData,
        config: SwapchainConfig,
    ): Pair<Int, Int> =
        if (capabilities.extentIsFixed) {
            capabilities.currentExtentWidth to capabilities.currentExtentHeight
        } else {
            config.desiredWidth.coerceIn(capabilities.minExtentWidth, capabilities.maxExtentWidth) to
                config.desiredHeight.coerceIn(capabilities.minExtentHeight, capabilities.maxExtentHeight)
        }

    public fun chooseImageCount(
        capabilities: SurfaceCapabilitiesData,
        config: SwapchainConfig,
    ): Int {
        val desired =
            if (config.desiredImageCount > 0) {
                config.desiredImageCount
            } else {
                capabilities.minImageCount + 1
            }
        val atLeastMin = maxOf(desired, capabilities.minImageCount)
        return if (capabilities.maxImageCount > 0) {
            minOf(atLeastMin, capabilities.maxImageCount)
        } else {
            atLeastMin
        }
    }

    public fun chooseCompositeAlpha(supported: Int): Int {
        val order =
            listOf(
                KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
                KHRSurface.VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
                KHRSurface.VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR,
                KHRSurface.VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR,
            )
        return order.firstOrNull { supported and it != 0 } ?: KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR
    }

    public fun chooseTransform(capabilities: SurfaceCapabilitiesData): Int =
        when {
            capabilities.supportedTransforms and capabilities.currentTransform != 0 ->
                capabilities.currentTransform
            capabilities.supportedTransforms and KHRSurface.VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR != 0 ->
                KHRSurface.VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR
            else -> capabilities.currentTransform
        }

    /**
     * Image usage: color attachment always; transfer source when the
     * surface allows it (enables swapchain capture/readback), transfer
     * destination for blit-based clears. Null when color attachment itself
     * is unsupported, which no renderer can work around.
     */
    public fun chooseImageUsage(supportedUsageFlags: Int): Int? {
        if (supportedUsageFlags and VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT == 0) return null
        var usage = VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
        if (supportedUsageFlags and VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT != 0) {
            usage = usage or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
        }
        if (supportedUsageFlags and VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT != 0) {
            usage = usage or VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
        }
        return usage
    }

    public fun negotiate(
        capabilities: SurfaceCapabilitiesData,
        formats: List<SurfaceFormatChoice>,
        presentModes: List<Int>,
        graphicsQueueFamily: Int,
        presentQueueFamily: Int,
        config: SwapchainConfig,
    ): SwapchainNegotiationResult {
        val format =
            chooseFormat(formats, config.preferSrgb)
                ?: return SwapchainNegotiationResult.Failure("surface exposes no formats")
        val presentMode =
            choosePresentMode(presentModes, config.presentMode)
                ?: return SwapchainNegotiationResult.Failure("surface exposes no present modes")
        val usage =
            chooseImageUsage(capabilities.supportedUsageFlags)
                ?: return SwapchainNegotiationResult.Failure(
                    "surface images do not support COLOR_ATTACHMENT usage " +
                        "(supported=0x${capabilities.supportedUsageFlags.toString(16)})",
                )
        val (width, height) = chooseExtent(capabilities, config)
        if (width <= 0 || height <= 0) {
            return SwapchainNegotiationResult.Failure("negotiated extent ${width}x$height is empty (minimized?)")
        }
        val concurrent = graphicsQueueFamily != presentQueueFamily
        return SwapchainNegotiationResult.Success(
            NegotiatedSwapchain(
                format = format,
                presentMode = presentMode,
                width = width,
                height = height,
                imageCount = chooseImageCount(capabilities, config),
                preTransform = chooseTransform(capabilities),
                compositeAlpha = chooseCompositeAlpha(capabilities.supportedCompositeAlpha),
                imageUsage = usage,
                sharingMode =
                    if (concurrent) VK10.VK_SHARING_MODE_CONCURRENT else VK10.VK_SHARING_MODE_EXCLUSIVE,
                queueFamilyIndices =
                    if (concurrent) listOf(graphicsQueueFamily, presentQueueFamily) else emptyList(),
            ),
        )
    }
}

/** Result of one acquire: an image index when usable, plus the classification. */
public data class AcquireResult(
    public val imageIndex: Int,
    public val kind: VulkanResultKind,
    public val rawResult: Int,
) {
    public val isUsable: Boolean
        get() = kind.isUsable && imageIndex >= 0
}

/**
 * One live VkSwapchainKHR with its images and image views. Recreation is
 * explicit: [recreate] builds the replacement with this swapchain as
 * oldSwapchain, then destroys this one (device idle first). The presenter
 * drives that from OUT_OF_DATE/SUBOPTIMAL/resize; nothing here retries on
 * its own, so frame-loop policy stays visible in one place.
 */
public class VulkanSwapchain private constructor(
    private val backend: VulkanBackend,
    public val negotiated: NegotiatedSwapchain,
    public val handle: Long,
    public val images: List<Long>,
    public val imageViews: List<Long>,
) : AutoCloseable {
    private var closed: Boolean = false

    public val width: Int
        get() = negotiated.width

    public val height: Int
        get() = negotiated.height

    public val imageCount: Int
        get() = images.size

    public val isClosed: Boolean
        get() = closed

    /**
     * Acquires the next image, signaling [semaphore] (and [fence] when
     * given). OUT_OF_DATE/SUBOPTIMAL/TIMEOUT are returned, not thrown;
     * terminal results throw [VulkanCallException].
     */
    public fun acquireNextImage(
        semaphore: Long,
        fence: Long = VK10.VK_NULL_HANDLE,
        timeoutNanos: Long = Long.MAX_VALUE,
    ): AcquireResult {
        check(!closed) { "swapchain already closed" }
        MemoryStack.stackPush().use { stack ->
            val imageIndex = stack.mallocInt(1)
            val result =
                KHRSwapchain.vkAcquireNextImageKHR(
                    backend.device,
                    handle,
                    timeoutNanos,
                    semaphore,
                    fence,
                    imageIndex,
                )
            val kind = VulkanResults.classify(result)
            if (kind.isTerminal || kind == VulkanResultKind.OUT_OF_MEMORY) {
                throw VulkanCallException("vkAcquireNextImageKHR", result)
            }
            return AcquireResult(
                imageIndex = if (kind.isUsable) imageIndex[0] else -1,
                kind = kind,
                rawResult = result,
            )
        }
    }

    /**
     * Queues presentation of [imageIndex] after [waitSemaphore] signals.
     * Returns the classification; OUT_OF_DATE/SUBOPTIMAL mean recreate.
     */
    public fun present(
        imageIndex: Int,
        waitSemaphore: Long,
    ): VulkanResultKind {
        check(!closed) { "swapchain already closed" }
        require(imageIndex in images.indices) { "imageIndex $imageIndex outside 0..${images.size - 1}" }
        val presentQueue = backend.presentQueue ?: error("backend has no present queue")
        MemoryStack.stackPush().use { stack ->
            val waitSemaphores = stack.mallocLong(1)
            waitSemaphores.put(0, waitSemaphore)
            val swapchains = stack.mallocLong(1)
            swapchains.put(0, handle)
            val imageIndices = stack.mallocInt(1)
            imageIndices.put(0, imageIndex)
            val presentInfo =
                VkPresentInfoKHR
                    .calloc(stack)
                    .sType(KHRSwapchain.VK_STRUCTURE_TYPE_PRESENT_INFO_KHR)
                    .pWaitSemaphores(waitSemaphores)
                    .swapchainCount(1)
                    .pSwapchains(swapchains)
                    .pImageIndices(imageIndices)
            val result = KHRSwapchain.vkQueuePresentKHR(presentQueue, presentInfo)
            val kind = VulkanResults.classify(result)
            if (kind.isTerminal || kind == VulkanResultKind.OUT_OF_MEMORY) {
                throw VulkanCallException("vkQueuePresentKHR", result)
            }
            return kind
        }
    }

    /**
     * Builds a replacement swapchain for [config] from fresh surface data
     * and retires this one. Caller must have waited for the device to idle
     * (frame resources referencing old views are the caller's to rebuild).
     */
    public fun recreate(config: SwapchainConfig): VulkanSwapchain {
        check(!closed) { "swapchain already closed" }
        val replacement = create(backend, config, oldSwapchain = handle)
        close()
        return replacement
    }

    override fun close() {
        if (closed) return
        closed = true
        for (view in imageViews) {
            VK10.vkDestroyImageView(backend.device, view, null)
        }
        KHRSwapchain.vkDestroySwapchainKHR(backend.device, handle, null)
    }

    public companion object {
        /** Raw surface data for negotiation; throws typed on driver failure. */
        public fun querySurface(backend: VulkanBackend): SurfaceQuery {
            require(backend.hasSurface) { "backend was not created for a surface" }
            MemoryStack.stackPush().use { stack ->
                val capabilities = VkSurfaceCapabilitiesKHR.calloc(stack)
                checkVk(
                    KHRSurface.vkGetPhysicalDeviceSurfaceCapabilitiesKHR(
                        backend.physicalDevice,
                        backend.surface,
                        capabilities,
                    ),
                    "vkGetPhysicalDeviceSurfaceCapabilitiesKHR",
                )
                val formatCount = stack.mallocInt(1)
                checkVk(
                    KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(
                        backend.physicalDevice,
                        backend.surface,
                        formatCount,
                        null,
                    ),
                    "vkGetPhysicalDeviceSurfaceFormatsKHR(count)",
                )
                val formatBuffer = VkSurfaceFormatKHR.calloc(formatCount[0], stack)
                checkVk(
                    KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(
                        backend.physicalDevice,
                        backend.surface,
                        formatCount,
                        formatBuffer,
                    ),
                    "vkGetPhysicalDeviceSurfaceFormatsKHR",
                )
                val formats =
                    List(formatCount[0]) { index ->
                        SurfaceFormatChoice(formatBuffer[index].format(), formatBuffer[index].colorSpace())
                    }
                val modeCount = stack.mallocInt(1)
                checkVk(
                    KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(
                        backend.physicalDevice,
                        backend.surface,
                        modeCount,
                        null,
                    ),
                    "vkGetPhysicalDeviceSurfacePresentModesKHR(count)",
                )
                val modeBuffer = stack.mallocInt(modeCount[0])
                checkVk(
                    KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(
                        backend.physicalDevice,
                        backend.surface,
                        modeCount,
                        modeBuffer,
                    ),
                    "vkGetPhysicalDeviceSurfacePresentModesKHR",
                )
                val presentModes = List(modeCount[0]) { modeBuffer[it] }
                val currentExtent: VkExtent2D = capabilities.currentExtent()
                val sentinel = -1
                val data =
                    SurfaceCapabilitiesData(
                        minImageCount = capabilities.minImageCount(),
                        maxImageCount = capabilities.maxImageCount(),
                        currentExtentWidth =
                            if (currentExtent.width() == sentinel) -1 else currentExtent.width(),
                        currentExtentHeight =
                            if (currentExtent.height() == sentinel) -1 else currentExtent.height(),
                        minExtentWidth = capabilities.minImageExtent().width(),
                        minExtentHeight = capabilities.minImageExtent().height(),
                        maxExtentWidth = capabilities.maxImageExtent().width(),
                        maxExtentHeight = capabilities.maxImageExtent().height(),
                        currentTransform = capabilities.currentTransform(),
                        supportedTransforms = capabilities.supportedTransforms(),
                        supportedCompositeAlpha = capabilities.supportedCompositeAlpha(),
                        supportedUsageFlags = capabilities.supportedUsageFlags(),
                    )
                return SurfaceQuery(data, formats, presentModes)
            }
        }

        public fun create(
            backend: VulkanBackend,
            config: SwapchainConfig,
            oldSwapchain: Long = VK10.VK_NULL_HANDLE,
        ): VulkanSwapchain {
            require(backend.hasSurface) { "backend was not created for a surface" }
            require(backend.hasSwapchainExtension) { "VK_KHR_swapchain was not enabled on this device" }
            val query = querySurface(backend)
            val negotiated =
                when (
                    val result =
                        SwapchainNegotiation.negotiate(
                            query.capabilities,
                            query.formats,
                            query.presentModes,
                            backend.graphicsQueueFamily,
                            backend.presentQueueFamily,
                            config,
                        )
                ) {
                    is SwapchainNegotiationResult.Success -> result.negotiated
                    is SwapchainNegotiationResult.Failure ->
                        throw VulkanCallException(
                            "swapchain negotiation: ${result.reason}",
                            KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR,
                        )
                }
            return createNegotiated(backend, negotiated, oldSwapchain)
        }

        internal fun createNegotiated(
            backend: VulkanBackend,
            negotiated: NegotiatedSwapchain,
            oldSwapchain: Long,
        ): VulkanSwapchain {
            MemoryStack.stackPush().use { stack ->
                val createInfo =
                    VkSwapchainCreateInfoKHR
                        .calloc(stack)
                        .sType(KHRSwapchain.VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR)
                        .surface(backend.surface)
                        .minImageCount(negotiated.imageCount)
                        .imageFormat(negotiated.format.format)
                        .imageColorSpace(negotiated.format.colorSpace)
                        .imageExtent { extent ->
                            extent.width(negotiated.width).height(negotiated.height)
                        }.imageArrayLayers(1)
                        .imageUsage(negotiated.imageUsage)
                        .imageSharingMode(negotiated.sharingMode)
                        .preTransform(negotiated.preTransform)
                        .compositeAlpha(negotiated.compositeAlpha)
                        .presentMode(negotiated.presentMode)
                        .clipped(true)
                        .oldSwapchain(oldSwapchain)
                if (negotiated.queueFamilyIndices.isNotEmpty()) {
                    val families = stack.mallocInt(negotiated.queueFamilyIndices.size)
                    negotiated.queueFamilyIndices.forEach { families.put(it) }
                    families.flip()
                    createInfo.pQueueFamilyIndices(families)
                }
                val swapchainPointer = stack.mallocLong(1)
                checkVk(
                    KHRSwapchain.vkCreateSwapchainKHR(backend.device, createInfo, null, swapchainPointer),
                    "vkCreateSwapchainKHR",
                )
                val handle = swapchainPointer[0]
                try {
                    val imageCount = stack.mallocInt(1)
                    checkVk(
                        KHRSwapchain.vkGetSwapchainImagesKHR(backend.device, handle, imageCount, null),
                        "vkGetSwapchainImagesKHR(count)",
                    )
                    val imageBuffer = stack.mallocLong(imageCount[0])
                    checkVk(
                        KHRSwapchain.vkGetSwapchainImagesKHR(backend.device, handle, imageCount, imageBuffer),
                        "vkGetSwapchainImagesKHR",
                    )
                    val images = List(imageCount[0]) { imageBuffer[it] }
                    val views = images.map { image -> createImageView(backend, image, negotiated.format.format) }
                    return VulkanSwapchain(backend, negotiated, handle, images, views)
                } catch (failure: Throwable) {
                    KHRSwapchain.vkDestroySwapchainKHR(backend.device, handle, null)
                    throw failure
                }
            }
        }

        internal fun createImageView(
            backend: VulkanBackend,
            image: Long,
            format: Int,
            aspectMask: Int = VK10.VK_IMAGE_ASPECT_COLOR_BIT,
        ): Long {
            MemoryStack.stackPush().use { stack ->
                val createInfo =
                    VkImageViewCreateInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO)
                        .image(image)
                        .viewType(VK10.VK_IMAGE_VIEW_TYPE_2D)
                        .format(format)
                        .subresourceRange { range ->
                            range
                                .aspectMask(aspectMask)
                                .baseMipLevel(0)
                                .levelCount(1)
                                .baseArrayLayer(0)
                                .layerCount(1)
                        }
                val viewPointer = stack.mallocLong(1)
                checkVk(VK10.vkCreateImageView(backend.device, createInfo, null, viewPointer), "vkCreateImageView")
                return viewPointer[0]
            }
        }
    }
}

public data class SurfaceQuery(
    public val capabilities: SurfaceCapabilitiesData,
    public val formats: List<SurfaceFormatChoice>,
    public val presentModes: List<Int>,
)

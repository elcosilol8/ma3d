package dev.ma3d.gpulwjgl

import org.lwjgl.vulkan.KHRSurface
import org.lwjgl.vulkan.VK10
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Swapchain negotiation, result classification, device selection and the
 * frame/lifecycle state machines: all pure, all exercised without a driver.
 */
public class VulkanSwapchainNegotiationTest {
    private fun capabilities(
        minImageCount: Int = 2,
        maxImageCount: Int = 0,
        currentWidth: Int = -1,
        currentHeight: Int = -1,
        usage: Int = VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
        compositeAlpha: Int = KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
        currentTransform: Int = KHRSurface.VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR,
        supportedTransforms: Int = KHRSurface.VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR,
    ): SurfaceCapabilitiesData =
        SurfaceCapabilitiesData(
            minImageCount = minImageCount,
            maxImageCount = maxImageCount,
            currentExtentWidth = currentWidth,
            currentExtentHeight = currentHeight,
            minExtentWidth = 64,
            minExtentHeight = 64,
            maxExtentWidth = 4096,
            maxExtentHeight = 4096,
            currentTransform = currentTransform,
            supportedTransforms = supportedTransforms,
            supportedCompositeAlpha = compositeAlpha,
            supportedUsageFlags = usage,
        )

    private val srgbFormats =
        listOf(
            SurfaceFormatChoice(VK10.VK_FORMAT_B8G8R8A8_UNORM, KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR),
            SurfaceFormatChoice(VK10.VK_FORMAT_B8G8R8A8_SRGB, KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR),
            SurfaceFormatChoice(VK10.VK_FORMAT_R8G8B8A8_SRGB, KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR),
        )

    @Test
    public fun formatPreference() {
        val chosen = SwapchainNegotiation.chooseFormat(srgbFormats)
        assertEquals(VK10.VK_FORMAT_B8G8R8A8_SRGB, chosen?.format)
        assertTrue(chosen!!.isSrgb)
        assertTrue(chosen.isBgra)
        val unorm = SwapchainNegotiation.chooseFormat(srgbFormats, preferSrgb = false)
        assertEquals(VK10.VK_FORMAT_B8G8R8A8_UNORM, unorm?.format)
        assertFalse(unorm!!.isSrgb)
        // RGBA-only surface still negotiates.
        val rgbaOnly =
            listOf(
                SurfaceFormatChoice(
                    VK10.VK_FORMAT_R8G8B8A8_SRGB,
                    KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR,
                ),
            )
        assertEquals(VK10.VK_FORMAT_R8G8B8A8_SRGB, SwapchainNegotiation.chooseFormat(rgbaOnly)?.format)
        assertFalse(SwapchainNegotiation.chooseFormat(rgbaOnly)!!.isBgra)
        assertNull(SwapchainNegotiation.chooseFormat(emptyList()))
    }

    @Test
    public fun undefinedFormatMeansAny() {
        val any =
            listOf(SurfaceFormatChoice(VK10.VK_FORMAT_UNDEFINED, KHRSurface.VK_COLOR_SPACE_SRGB_NONLINEAR_KHR))
        assertEquals(VK10.VK_FORMAT_B8G8R8A8_SRGB, SwapchainNegotiation.chooseFormat(any)?.format)
        assertEquals(
            VK10.VK_FORMAT_B8G8R8A8_UNORM,
            SwapchainNegotiation.chooseFormat(any, preferSrgb = false)?.format,
        )
    }

    @Test
    public fun presentModePreference() {
        val all =
            listOf(
                KHRSurface.VK_PRESENT_MODE_FIFO_KHR,
                KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR,
                KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR,
            )
        assertEquals(
            KHRSurface.VK_PRESENT_MODE_FIFO_KHR,
            SwapchainNegotiation.choosePresentMode(all, PresentModePreference.VSYNC),
        )
        assertEquals(
            KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR,
            SwapchainNegotiation.choosePresentMode(all, PresentModePreference.LOW_LATENCY),
        )
        assertEquals(
            KHRSurface.VK_PRESENT_MODE_IMMEDIATE_KHR,
            SwapchainNegotiation.choosePresentMode(all, PresentModePreference.UNCAPPED),
        )
        // FIFO is the only guaranteed mode; every preference falls back to it.
        val fifoOnly = listOf(KHRSurface.VK_PRESENT_MODE_FIFO_KHR)
        for (preference in PresentModePreference.entries) {
            assertEquals(KHRSurface.VK_PRESENT_MODE_FIFO_KHR, SwapchainNegotiation.choosePresentMode(fifoOnly, preference))
        }
        assertNull(SwapchainNegotiation.choosePresentMode(emptyList(), PresentModePreference.VSYNC))
        assertEquals("MAILBOX", SwapchainNegotiation.presentModeName(KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR))
    }

    @Test
    public fun extentNegotiation() {
        val config = SwapchainConfig(desiredWidth = 1280, desiredHeight = 720)
        assertEquals(1280 to 720, SwapchainNegotiation.chooseExtent(capabilities(), config))
        // Fixed current extent wins over the desire (Wayland-style).
        assertEquals(
            800 to 600,
            SwapchainNegotiation.chooseExtent(capabilities(currentWidth = 800, currentHeight = 600), config),
        )
        // Desired extent clamps into the supported range.
        val huge = SwapchainConfig(desiredWidth = 99999, desiredHeight = 10)
        assertEquals(4096 to 64, SwapchainNegotiation.chooseExtent(capabilities(), huge))
    }

    @Test
    public fun imageCountNegotiation() {
        val config = SwapchainConfig(desiredWidth = 640, desiredHeight = 480)
        assertEquals(3, SwapchainNegotiation.chooseImageCount(capabilities(minImageCount = 2), config))
        assertEquals(
            2,
            SwapchainNegotiation.chooseImageCount(capabilities(minImageCount = 2, maxImageCount = 2), config),
        )
        val explicit = SwapchainConfig(desiredWidth = 640, desiredHeight = 480, desiredImageCount = 4)
        assertEquals(4, SwapchainNegotiation.chooseImageCount(capabilities(minImageCount = 1), explicit))
        assertEquals(
            3,
            SwapchainNegotiation.chooseImageCount(capabilities(minImageCount = 3), explicit.copy(desiredImageCount = 1)),
        )
    }

    @Test
    public fun compositeAlphaAndTransform() {
        assertEquals(
            KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR,
            SwapchainNegotiation.chooseCompositeAlpha(
                KHRSurface.VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR or
                    KHRSurface.VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR,
            ),
        )
        assertEquals(
            KHRSurface.VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR,
            SwapchainNegotiation.chooseCompositeAlpha(
                KHRSurface.VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR or
                    KHRSurface.VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR,
            ),
        )
        val rotated =
            capabilities(
                currentTransform = KHRSurface.VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR,
                supportedTransforms =
                    KHRSurface.VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR or
                        KHRSurface.VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR,
            )
        assertEquals(KHRSurface.VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR, SwapchainNegotiation.chooseTransform(rotated))
    }

    @Test
    public fun imageUsageNegotiation() {
        val full =
            SwapchainNegotiation.chooseImageUsage(
                VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT or
                    VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT or
                    VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT or
                    VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
            )
        assertTrue(full!! and VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT != 0)
        assertTrue(full and VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT != 0)
        assertTrue(full and VK10.VK_IMAGE_USAGE_SAMPLED_BIT == 0)
        assertNull(SwapchainNegotiation.chooseImageUsage(VK10.VK_IMAGE_USAGE_SAMPLED_BIT))
    }

    @Test
    public fun fullNegotiationExclusiveAndConcurrent() {
        val config = SwapchainConfig(desiredWidth = 1024, desiredHeight = 768)
        val modes = listOf(KHRSurface.VK_PRESENT_MODE_FIFO_KHR, KHRSurface.VK_PRESENT_MODE_MAILBOX_KHR)
        val exclusive =
            SwapchainNegotiation.negotiate(capabilities(), srgbFormats, modes, 0, 0, config)
        assertTrue(exclusive is SwapchainNegotiationResult.Success)
        val negotiated = (exclusive as SwapchainNegotiationResult.Success).negotiated
        assertEquals(VK10.VK_SHARING_MODE_EXCLUSIVE, negotiated.sharingMode)
        assertTrue(negotiated.queueFamilyIndices.isEmpty())
        assertEquals(1024, negotiated.width)
        assertEquals("MAILBOX", negotiated.presentModeName)

        val concurrent =
            SwapchainNegotiation.negotiate(capabilities(), srgbFormats, modes, 0, 2, config)
        val concurrentNegotiated = (concurrent as SwapchainNegotiationResult.Success).negotiated
        assertEquals(VK10.VK_SHARING_MODE_CONCURRENT, concurrentNegotiated.sharingMode)
        assertEquals(listOf(0, 2), concurrentNegotiated.queueFamilyIndices)
    }

    @Test
    public fun negotiationFailuresAreDeclared() {
        val config = SwapchainConfig(desiredWidth = 640, desiredHeight = 480)
        val noFormats =
            SwapchainNegotiation.negotiate(
                capabilities(),
                emptyList(),
                listOf(KHRSurface.VK_PRESENT_MODE_FIFO_KHR),
                0,
                0,
                config,
            )
        assertTrue(noFormats is SwapchainNegotiationResult.Failure)
        val noModes = SwapchainNegotiation.negotiate(capabilities(), srgbFormats, emptyList(), 0, 0, config)
        assertTrue(noModes is SwapchainNegotiationResult.Failure)
        val noUsage =
            SwapchainNegotiation.negotiate(
                capabilities(usage = VK10.VK_IMAGE_USAGE_SAMPLED_BIT),
                srgbFormats,
                listOf(KHRSurface.VK_PRESENT_MODE_FIFO_KHR),
                0,
                0,
                config,
            )
        assertTrue(noUsage is SwapchainNegotiationResult.Failure)
        assertTrue((noUsage as SwapchainNegotiationResult.Failure).reason.contains("COLOR_ATTACHMENT"))
    }

    @Test
    public fun resultClassification() {
        assertEquals(VulkanResultKind.SUCCESS, VulkanResults.classify(VK10.VK_SUCCESS))
        assertEquals(
            VulkanResultKind.SUBOPTIMAL,
            VulkanResults.classify(org.lwjgl.vulkan.KHRSwapchain.VK_SUBOPTIMAL_KHR),
        )
        assertEquals(
            VulkanResultKind.OUT_OF_DATE,
            VulkanResults.classify(org.lwjgl.vulkan.KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR),
        )
        assertEquals(VulkanResultKind.TIMEOUT, VulkanResults.classify(VK10.VK_TIMEOUT))
        assertEquals(VulkanResultKind.DEVICE_LOST, VulkanResults.classify(VK10.VK_ERROR_DEVICE_LOST))
        assertEquals(
            VulkanResultKind.OUT_OF_MEMORY,
            VulkanResults.classify(VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY),
        )
        assertEquals(VulkanResultKind.FATAL, VulkanResults.classify(VK10.VK_ERROR_FORMAT_NOT_SUPPORTED))
        assertTrue(VulkanResultKind.SUBOPTIMAL.isUsable)
        assertTrue(VulkanResultKind.SUBOPTIMAL.needsSwapchainRecreate)
        assertFalse(VulkanResultKind.OUT_OF_DATE.isUsable)
        assertTrue(VulkanResultKind.DEVICE_LOST.isTerminal)
        assertEquals(
            VulkanRecovery.RECREATE_BEFORE_FRAME,
            VulkanResults.recoveryFor(org.lwjgl.vulkan.KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR),
        )
        assertEquals(VulkanRecovery.CONTINUE, VulkanResults.recoveryFor(VK10.VK_SUCCESS))
        val exception = VulkanCallException("vkAcquireNextImageKHR", VK10.VK_ERROR_DEVICE_LOST)
        assertEquals(VulkanResultKind.DEVICE_LOST, exception.kind)
        assertTrue(exception.message!!.contains("VK_ERROR_DEVICE_LOST"))
    }

    @Test
    public fun retryPolicy() {
        val policy = VulkanRetryPolicy(maxAttempts = 3, maxRecreatesPerFrame = 2)
        assertTrue(policy.shouldRetry(VK10.VK_TIMEOUT, attempt = 0))
        assertFalse(policy.shouldRetry(VK10.VK_TIMEOUT, attempt = 3))
        assertFalse(policy.shouldRetry(VK10.VK_ERROR_DEVICE_LOST, attempt = 0))
        assertTrue(
            policy.shouldRecreate(
                org.lwjgl.vulkan.KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR,
                recreatesThisFrame = 1,
            ),
        )
        assertFalse(
            policy.shouldRecreate(
                org.lwjgl.vulkan.KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR,
                recreatesThisFrame = 2,
            ),
        )
        assertFailsWith<IllegalArgumentException> { VulkanRetryPolicy(maxAttempts = 0) }
    }

    private fun deviceInfo(
        name: String,
        type: VulkanDeviceType,
        extensions: Set<String> = setOf("VK_KHR_swapchain"),
        graphics: Boolean = true,
    ): VulkanDeviceInfo =
        VulkanDeviceInfo(
            name = name,
            type = type,
            apiVersion = VulkanVersion(1, 3, 0),
            vendorId = 0,
            deviceId = 0,
            driverVersion = 0,
            queueFamilies = listOf(VulkanQueueFamily(0, 1, graphics, graphics, graphics, false, 64)),
            memoryHeapBytes = listOf(4L * 1024 * 1024 * 1024),
            deviceLocalHeapBytes = 4L * 1024 * 1024 * 1024,
            maxImageDimension2D = 16384,
            maxUniformBufferRange = 65536,
            extensions = extensions,
        )

    @Test
    public fun deviceSelectionRequirements() {
        val requirements =
            VulkanDeviceRequirements(
                requireSwapchainExtension = true,
                requirePresentQueue = true,
                requireSurfaceFormats = true,
            )
        val discreteNoPresent =
            VulkanDeviceCandidate(deviceInfo("discrete", VulkanDeviceType.DISCRETE_GPU), emptySet(), 4, 2)
        val integratedPresent =
            VulkanDeviceCandidate(deviceInfo("integrated", VulkanDeviceType.INTEGRATED_GPU), setOf(0), 4, 2)
        val cpuPresent =
            VulkanDeviceCandidate(deviceInfo("lavapipe", VulkanDeviceType.CPU), setOf(0), 2, 1)
        val selected =
            VulkanDeviceSelection.select(
                listOf(discreteNoPresent, cpuPresent, integratedPresent),
                requirements,
            )
        // The discrete GPU cannot present; the integrated one wins over CPU.
        assertEquals("integrated", selected?.info?.name)
        assertTrue(
            VulkanDeviceSelection
                .rejectionReasons(discreteNoPresent, requirements)
                .any { it.contains("present") },
        )
        assertEquals(0, integratedPresent.unifiedGraphicsPresentFamily)
        assertTrue(integratedPresent.canPresent)
        assertFalse(discreteNoPresent.canPresent)
        // No eligible device: null, with reasons for every candidate.
        assertNull(VulkanDeviceSelection.select(listOf(discreteNoPresent), requirements))
        val noSwapchain =
            VulkanDeviceCandidate(
                deviceInfo("old", VulkanDeviceType.DISCRETE_GPU, extensions = emptySet()),
                setOf(0),
                4,
                2,
            )
        assertTrue(
            VulkanDeviceSelection
                .rejectionReasons(noSwapchain, requirements)
                .any { it.contains("VK_KHR_swapchain") },
        )
        val ranked =
            VulkanDeviceSelection.rank(
                listOf(cpuPresent, integratedPresent, discreteNoPresent),
                requirements,
            )
        assertEquals(listOf("integrated", "lavapipe"), ranked.map { it.info.name })
    }

    @Test
    public fun framesInFlightRing() {
        val ring = FramesInFlightRing(slotCount = 2)
        assertEquals(0, ring.currentSlot)
        ring.beginCurrentSlot()
        ring.markAcquired()
        ring.markSubmitted()
        ring.markPresented()
        assertEquals(1, ring.advanceAfterPresent())
        ring.beginCurrentSlot()
        ring.markAcquired()
        ring.markSubmitted()
        ring.markPresented()
        assertEquals(0, ring.advanceAfterPresent())
        // Reusing slot 0 completes its first frame.
        ring.beginCurrentSlot()
        assertEquals(1, ring.framesCompleted)
        assertEquals(FrameSlotState.IDLE, ring.stateOf(0))
        // Illegal transitions are caught, not silently accepted.
        assertFailsWith<IllegalStateException> { ring.markSubmitted() }
        assertFailsWith<IllegalStateException> { ring.advanceAfterPresent() }
        ring.markAcquired()
        ring.abandon()
        assertEquals(FrameSlotState.IDLE, ring.stateOf(0))
        assertFailsWith<IllegalArgumentException> { FramesInFlightRing(slotCount = 0) }
        assertFailsWith<IllegalArgumentException> { FramesInFlightRing(slotCount = 5) }
    }

    @Test
    public fun swapchainLifecycle() {
        val lifecycle = SwapchainLifecycle(1280, 720)
        assertEquals(SwapchainAction.RENDER, lifecycle.nextAction())
        lifecycle.onFramebufferResized(1024, 768)
        assertEquals(SwapchainAction.RECREATE_THEN_RENDER, lifecycle.nextAction())
        lifecycle.markRecreated(1024, 768)
        assertEquals(SwapchainAction.RENDER, lifecycle.nextAction())
        assertEquals(1, lifecycle.recreates)
        // Minimized: skip, never recreate at 0 extent.
        lifecycle.onFramebufferResized(0, 0)
        assertTrue(lifecycle.isMinimized)
        assertEquals(SwapchainAction.SKIP_MINIMIZED, lifecycle.nextAction())
        lifecycle.onFramebufferResized(800, 600)
        assertEquals(SwapchainAction.RECREATE_THEN_RENDER, lifecycle.nextAction())
        lifecycle.markRecreated(800, 600)
        // Out-of-date present schedules recreation for the next frame.
        lifecycle.onPresentResult(VulkanResultKind.OUT_OF_DATE)
        assertEquals(SwapchainAction.RECREATE_THEN_RENDER, lifecycle.nextAction())
        lifecycle.markRecreated(800, 600)
        lifecycle.onAcquireResult(VulkanResultKind.SUBOPTIMAL)
        assertTrue(lifecycle.recreatePending)
        lifecycle.markRecreated(800, 600)
        lifecycle.onPresentResult(VulkanResultKind.SUCCESS)
        assertEquals(SwapchainAction.RENDER, lifecycle.nextAction())
        // Same-size resize event is not a recreate.
        lifecycle.onFramebufferResized(800, 600)
        assertFalse(lifecycle.recreatePending)
    }
}

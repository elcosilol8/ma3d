package dev.ma3d.gpulwjgl

/**
 * Robust physical-device selection for presentation and rendering.
 *
 * [VulkanMapping.scoreDevice] ranks devices, but ranking alone is not
 * selection: a discrete GPU without a present queue for the surface, or
 * without VK_KHR_swapchain, cannot present at all, and picking it produces
 * a crash three calls later instead of a declared fallback now. This layer
 * separates hard requirements (with human-readable rejection reasons, so
 * the fallback report says *why* each device was skipped) from the soft
 * score, and is pure: candidates are data, so every combination is
 * unit-tested without a driver. The native bring-up fills candidates from
 * vkGetPhysicalDeviceSurfaceSupportKHR and the surface format/mode counts.
 */
public data class VulkanDeviceCandidate(
    public val info: VulkanDeviceInfo,
    public val presentQueueFamilies: Set<Int> = emptySet(),
    public val surfaceFormats: Int = 0,
    public val surfacePresentModes: Int = 0,
) {
    public val graphicsFamily: Int
        get() = info.graphicsQueueFamily?.index ?: -1

    /** A family that can both render and present, or -1. */
    public val unifiedGraphicsPresentFamily: Int
        get() = if (graphicsFamily >= 0 && graphicsFamily in presentQueueFamilies) graphicsFamily else -1

    public val canPresent: Boolean
        get() = presentQueueFamilies.isNotEmpty() && surfaceFormats > 0 && surfacePresentModes > 0
}

public data class VulkanDeviceRequirements(
    public val requireSwapchainExtension: Boolean = false,
    public val requirePresentQueue: Boolean = false,
    public val requireSurfaceFormats: Boolean = false,
    public val requiredExtensions: Set<String> = emptySet(),
    public val minimumApiVersion: VulkanVersion = VulkanVersion(1, 0, 0),
    public val preferUnifiedQueue: Boolean = true,
)

public object VulkanDeviceSelection {
    /** Every hard-requirement failure for [candidate]; empty means eligible. */
    public fun rejectionReasons(
        candidate: VulkanDeviceCandidate,
        requirements: VulkanDeviceRequirements,
    ): List<String> {
        val reasons = mutableListOf<String>()
        val info = candidate.info
        if (info.graphicsQueueFamily == null) reasons.add("no graphics queue family")
        if (info.apiVersion < requirements.minimumApiVersion) {
            reasons.add("Vulkan ${info.apiVersion} below required ${requirements.minimumApiVersion}")
        }
        if (requirements.requireSwapchainExtension && "VK_KHR_swapchain" !in info.extensions) {
            reasons.add("VK_KHR_swapchain not supported")
        }
        for (extension in requirements.requiredExtensions.sorted()) {
            if (extension !in info.extensions) reasons.add("$extension not supported")
        }
        if (requirements.requirePresentQueue && candidate.presentQueueFamilies.isEmpty()) {
            reasons.add("no queue family can present to the surface")
        }
        if (requirements.requireSurfaceFormats) {
            if (candidate.surfaceFormats <= 0) reasons.add("surface exposes no formats")
            if (candidate.surfacePresentModes <= 0) reasons.add("surface exposes no present modes")
        }
        return reasons
    }

    public fun isEligible(
        candidate: VulkanDeviceCandidate,
        requirements: VulkanDeviceRequirements,
    ): Boolean = rejectionReasons(candidate, requirements).isEmpty()

    /**
     * Score for eligible candidates: the shared device score plus present
     * bonuses. A unified graphics+present family is worth real points
     * because it allows EXCLUSIVE swapchain sharing and avoids queue
     * ownership transfers on every frame.
     */
    public fun score(
        candidate: VulkanDeviceCandidate,
        requirements: VulkanDeviceRequirements,
    ): Int {
        if (!isEligible(candidate, requirements)) return -1
        var score = VulkanMapping.scoreDevice(candidate.info)
        if (candidate.unifiedGraphicsPresentFamily >= 0) {
            score += if (requirements.preferUnifiedQueue) 400 else 100
        } else if (candidate.presentQueueFamilies.isNotEmpty()) {
            score += 100
        }
        if (candidate.info.apiVersion >= VulkanVersion(1, 3, 0)) score += 200
        return score
    }

    /** Best eligible candidate, or null with [rejectionReasons] explaining why. */
    public fun select(
        candidates: List<VulkanDeviceCandidate>,
        requirements: VulkanDeviceRequirements,
    ): VulkanDeviceCandidate? =
        candidates
            .filter { isEligible(it, requirements) }
            .maxByOrNull { score(it, requirements) }

    /** Ranked eligible candidates, best first (for diagnostics and fallback). */
    public fun rank(
        candidates: List<VulkanDeviceCandidate>,
        requirements: VulkanDeviceRequirements,
    ): List<VulkanDeviceCandidate> =
        candidates
            .filter { isEligible(it, requirements) }
            .sortedByDescending { score(it, requirements) }
}

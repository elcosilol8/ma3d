package dev.ma3d.gpulwjgl

import org.lwjgl.vulkan.KHRSurface
import org.lwjgl.vulkan.KHRSwapchain
import org.lwjgl.vulkan.VK10

/**
 * Typed classification of every VkResult the presenting path can observe.
 *
 * Vulkan's result codes are not a boolean: acquire/present routinely return
 * VK_SUBOPTIMAL_KHR and VK_ERROR_OUT_OF_DATE_KHR as part of normal resize
 * handling, VK_TIMEOUT is flow control, and only a handful of codes mean
 * "this device/surface is gone". Treating all non-zero results as fatal is
 * the classic bug that makes a renderer die on the first window resize, so
 * the classification lives here as pure logic, unit-tested without a driver,
 * and every native call site switches on it instead of comparing to
 * VK_SUCCESS by hand.
 */
public enum class VulkanResultKind {
    /** VK_SUCCESS: the operation completed. */
    SUCCESS,

    /** VK_SUBOPTIMAL_KHR: usable, but the swapchain no longer matches the surface; recreate soon. */
    SUBOPTIMAL,

    /** VK_ERROR_OUT_OF_DATE_KHR: swapchain cannot be used; recreate before the next acquire/present. */
    OUT_OF_DATE,

    /** VK_TIMEOUT / VK_NOT_READY: a bounded wait expired; retrying is legitimate flow control. */
    TIMEOUT,

    /** VK_ERROR_SURFACE_LOST_KHR: the surface is gone; the window must be recreated. */
    SURFACE_LOST,

    /** VK_ERROR_DEVICE_LOST: the device is gone; only full backend recreation can recover. */
    DEVICE_LOST,

    /** Out of host/device memory: allocation failed, existing objects stay valid. */
    OUT_OF_MEMORY,

    /** Anything else: a programming error or an unrecoverable driver failure. */
    FATAL,
    ;

    /** True when rendering may proceed with the current swapchain image. */
    public val isUsable: Boolean
        get() = this == SUCCESS || this == SUBOPTIMAL

    /** True when the swapchain must be recreated before it is used again. */
    public val needsSwapchainRecreate: Boolean
        get() = this == SUBOPTIMAL || this == OUT_OF_DATE

    /** True when no retry on this backend can succeed. */
    public val isTerminal: Boolean
        get() = this == SURFACE_LOST || this == DEVICE_LOST || this == FATAL
}

public object VulkanResults {
    public fun classify(result: Int): VulkanResultKind =
        when (result) {
            VK10.VK_SUCCESS -> VulkanResultKind.SUCCESS
            KHRSwapchain.VK_SUBOPTIMAL_KHR -> VulkanResultKind.SUBOPTIMAL
            KHRSwapchain.VK_ERROR_OUT_OF_DATE_KHR -> VulkanResultKind.OUT_OF_DATE
            VK10.VK_TIMEOUT, VK10.VK_NOT_READY -> VulkanResultKind.TIMEOUT
            KHRSurface.VK_ERROR_SURFACE_LOST_KHR -> VulkanResultKind.SURFACE_LOST
            VK10.VK_ERROR_DEVICE_LOST -> VulkanResultKind.DEVICE_LOST
            VK10.VK_ERROR_OUT_OF_HOST_MEMORY,
            VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY,
            VK10.VK_ERROR_TOO_MANY_OBJECTS,
            -> VulkanResultKind.OUT_OF_MEMORY
            else -> VulkanResultKind.FATAL
        }

    /** Human-readable name, delegating to the shared mapping table. */
    public fun name(result: Int): String = VulkanMapping.resultName(result)

    /**
     * What the frame loop should do after an acquire/present returned
     * [result]. Pure decision table so the presenter state machine and its
     * tests share exactly one definition of recovery.
     */
    public fun recoveryFor(result: Int): VulkanRecovery =
        when (classify(result)) {
            VulkanResultKind.SUCCESS -> VulkanRecovery.CONTINUE
            VulkanResultKind.SUBOPTIMAL -> VulkanRecovery.RECREATE_AFTER_FRAME
            VulkanResultKind.OUT_OF_DATE -> VulkanRecovery.RECREATE_BEFORE_FRAME
            VulkanResultKind.TIMEOUT -> VulkanRecovery.RETRY
            VulkanResultKind.SURFACE_LOST -> VulkanRecovery.RECREATE_SURFACE
            VulkanResultKind.DEVICE_LOST -> VulkanRecovery.RECREATE_DEVICE
            VulkanResultKind.OUT_OF_MEMORY -> VulkanRecovery.FAIL_FRAME
            VulkanResultKind.FATAL -> VulkanRecovery.FAIL_FRAME
        }
}

public enum class VulkanRecovery {
    CONTINUE,
    RETRY,
    RECREATE_AFTER_FRAME,
    RECREATE_BEFORE_FRAME,
    RECREATE_SURFACE,
    RECREATE_DEVICE,
    FAIL_FRAME,
}

/**
 * A Vulkan call failure with the result classified, so callers can branch on
 * [kind] instead of parsing messages. [operation] names the entry point.
 */
public open class VulkanCallException(
    public val operation: String,
    public val result: Int,
) : RuntimeException("$operation failed: ${VulkanMapping.resultName(result)} ($result)") {
    public val kind: VulkanResultKind = VulkanResults.classify(result)

    public val recovery: VulkanRecovery = VulkanResults.recoveryFor(result)
}

/** Throws [VulkanCallException] unless [result] is VK_SUCCESS. */
internal fun checkVk(
    result: Int,
    operation: String,
) {
    if (result != VK10.VK_SUCCESS) throw VulkanCallException(operation, result)
}

/**
 * Bounded retry policy for operations that may legitimately return
 * VK_TIMEOUT / VK_ERROR_OUT_OF_DATE_KHR while a resize settles. The policy
 * is pure data: the presenter asks it whether another attempt is allowed
 * instead of open-coding counters that drift between call sites.
 */
public data class VulkanRetryPolicy(
    public val maxAttempts: Int = 3,
    public val maxRecreatesPerFrame: Int = 2,
) {
    init {
        require(maxAttempts > 0) { "maxAttempts must be positive" }
        require(maxRecreatesPerFrame >= 0) { "maxRecreatesPerFrame must be >= 0" }
    }

    public fun shouldRetry(
        result: Int,
        attempt: Int,
    ): Boolean {
        if (attempt >= maxAttempts) return false
        return when (VulkanResults.classify(result)) {
            VulkanResultKind.TIMEOUT, VulkanResultKind.OUT_OF_DATE -> true
            else -> false
        }
    }

    public fun shouldRecreate(
        result: Int,
        recreatesThisFrame: Int,
    ): Boolean =
        recreatesThisFrame < maxRecreatesPerFrame &&
            VulkanResults.classify(result).needsSwapchainRecreate
}

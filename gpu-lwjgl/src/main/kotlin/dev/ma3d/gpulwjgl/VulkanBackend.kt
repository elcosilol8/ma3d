package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.MemoryKind
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.KHRSurface
import org.lwjgl.vulkan.VK
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VK11
import org.lwjgl.vulkan.VK13
import org.lwjgl.vulkan.VkApplicationInfo
import org.lwjgl.vulkan.VkBufferCreateInfo
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo
import org.lwjgl.vulkan.VkCommandBufferBeginInfo
import org.lwjgl.vulkan.VkCommandPoolCreateInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceCreateInfo
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo
import org.lwjgl.vulkan.VkExtensionProperties
import org.lwjgl.vulkan.VkFenceCreateInfo
import org.lwjgl.vulkan.VkInstance
import org.lwjgl.vulkan.VkInstanceCreateInfo
import org.lwjgl.vulkan.VkMappedMemoryRange
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan13Features
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkQueueFamilyProperties
import org.lwjgl.vulkan.VkSemaphoreCreateInfo
import org.lwjgl.vulkan.VkSubmitInfo
import java.nio.ByteBuffer

/**
 * Vulkan layer over LWJGL: instance creation, physical-device and queue
 * enumeration, logical device with graphics/compute/transfer queues,
 * command pools/buffers, fences/semaphores, and buffer allocation with
 * real device memory.
 *
 * Swapchain presentation lives in [VulkanPresenter], graphics pipelines in
 * [VulkanPipelines] and the offscreen scene renderer in
 * [VulkanSceneRenderer]; this class owns instance/device/queues and the
 * surface (when created for one) so teardown order stays in one place.
 *
 * Every entry point degrades gracefully: a missing loader, no ICD, or an
 * incompatible driver becomes a declared failure string, never a crash.
 * That is the normal state of headless CI without lavapipe installed.
 */
public data class VulkanProbeAttempt(
    public val capabilities: VulkanCapabilities?,
    public val failure: String?,
)

/**
 * Backend-side Vulkan failure. A [VulkanCallException] subclass (with
 * the historical result-first constructor) so every native failure in
 * the module carries operation + VkResult in one type, instead of two
 * exception classes splitting the CI log by call site.
 */
public class VulkanException(
    result: Int,
    operation: String,
) : VulkanCallException(operation, result)

internal class VulkanInstance internal constructor(
    val instance: VkInstance,
    val capabilities: VulkanCapabilities,
    val physicalDevices: List<VkPhysicalDevice>,
    val requestedApiVersion: VulkanVersion,
) : AutoCloseable {
    private var closed: Boolean = false

    override fun close() {
        if (closed) return
        closed = true
        VK10.vkDestroyInstance(instance, null)
    }
}

public class VulkanBuffer internal constructor(
    public val handle: Long,
    public val memory: Long,
    public val sizeBytes: Long,
    public val memoryTypeIndex: Int,
    public val hostVisible: Boolean,
    public val label: String,
)

/** Device features negotiated at creation; pipelines consult this, never assume. */
public data class VulkanDeviceFeatures(
    public val dynamicRendering: Boolean,
    public val samplerAnisotropy: Boolean,
    public val fillModeNonSolid: Boolean,
    public val maxPushConstantsSize: Int,
    public val maxSamplerAnisotropy: Float,
    public val apiVersion: VulkanVersion,
    /**
     * True when shaderStorageImageExtendedFormats was reported *and*
     * enabled. Without it a shader may only declare storage images in
     * the three mandatory formats (R32F, RGBA16F, RGBA32F); declaring
     * Rgba8 then fails at compute-pipeline creation even on devices
     * whose format properties report STORAGE_IMAGE for R8G8B8A8_UNORM
     * (lavapipe in CI, SwiftShader locally) — the wave-4 compute
     * failure. [VulkanCompute] consults this before choosing a format.
     */
    public val shaderStorageImageExtendedFormats: Boolean = false,
)

/**
 * Pure feature-negotiation rules, unit-tested without a driver. Every
 * optional feature is enabled only when the device reports it *and* the
 * API versions in play can actually carry the enabling struct;
 * otherwise the renderer takes the classic path (render pass +
 * framebuffer) instead of discovering the gap at pipeline creation.
 */
public object VulkanFeatureNegotiation {
    /**
     * Dynamic rendering may be enabled only when the instance was
     * created at API 1.3+ (so VkPhysicalDeviceVulkan13Features in the
     * vkCreateDevice pNext chain is recognized), the device itself is
     * 1.3+, and the device reports the feature. A 1.3 device behind a
     * 1.1 loader must not be treated as dynamic-rendering capable: the
     * enabling struct would be ignored and pipelines would fail.
     */
    public fun dynamicRendering(
        instanceApiVersion: VulkanVersion,
        deviceApiVersion: VulkanVersion,
        reportedByDevice: Boolean,
    ): Boolean =
        reportedByDevice &&
            instanceApiVersion >= VulkanVersion(1, 3, 0) &&
            deviceApiVersion >= VulkanVersion(1, 3, 0)
}

@Suppress("TooManyFunctions", "LongParameterList")
public class VulkanBackend private constructor(
    private val vulkanInstance: VulkanInstance,
    public val deviceInfo: VulkanDeviceInfo,
    internal val physicalDevice: VkPhysicalDevice,
    internal val device: VkDevice,
    internal val graphicsQueue: VkQueue,
    private val computeQueue: VkQueue?,
    private val transferQueue: VkQueue?,
    internal val memoryTypeProperties: List<Int>,
    public val features: VulkanDeviceFeatures,
    public val surface: Long = VK10.VK_NULL_HANDLE,
    internal val presentQueue: VkQueue? = null,
    public val presentQueueFamily: Int = -1,
    public val enabledDeviceExtensions: Set<String> = emptySet(),
) : AutoCloseable {
    internal val instance: VkInstance
        get() = vulkanInstance.instance

    public val hasSurface: Boolean
        get() = surface != VK10.VK_NULL_HANDLE

    public val hasSwapchainExtension: Boolean
        get() = "VK_KHR_swapchain" in enabledDeviceExtensions
    public val capabilities: VulkanCapabilities
        get() = vulkanInstance.capabilities

    public val nativeRegistry: NativeResourceRegistry = NativeResourceRegistry()
    private val buffers: MutableList<VulkanBuffer> = mutableListOf()
    private val syncHandles: MutableMap<Long, NativeHandle> = mutableMapOf()
    private val bufferHandles: MutableMap<VulkanBuffer, NativeHandle> = mutableMapOf()
    private var commandPool: Long = VK10.VK_NULL_HANDLE
    private var closed: Boolean = false

    public val isClosed: Boolean
        get() = closed

    public val graphicsQueueFamily: Int
        get() = deviceInfo.graphicsQueueFamily?.index ?: -1

    /** Creates (once) the graphics command pool with resettable buffers. */
    public fun commandPool(): Long {
        checkOpen()
        if (commandPool != VK10.VK_NULL_HANDLE) return commandPool
        MemoryStack.stackPush().use { stack ->
            val createInfo =
                VkCommandPoolCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO)
                    .flags(VK10.VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                    .queueFamilyIndex(graphicsQueueFamily)
            val pool = stack.mallocLong(1)
            checkResult(VK10.vkCreateCommandPool(device, createInfo, null, pool), "vkCreateCommandPool")
            commandPool = pool[0]
        }
        val pool = commandPool
        syncHandles[pool] =
            nativeRegistry.create(NativeResourceKind.SYNC, pool, "command-pool") {
                VK10.vkDestroyCommandPool(device, it, null)
            }
        return pool
    }

    public fun allocateCommandBuffers(count: Int): List<VkCommandBuffer> {
        checkOpen()
        require(count > 0) { "count must be positive" }
        val pool = commandPool()
        MemoryStack.stackPush().use { stack ->
            val allocateInfo =
                VkCommandBufferAllocateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO)
                    .commandPool(pool)
                    .level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(count)
            val buffers = stack.mallocPointer(count)
            checkResult(
                VK10.vkAllocateCommandBuffers(device, allocateInfo, buffers),
                "vkAllocateCommandBuffers",
            )
            return List(count) { VkCommandBuffer(buffers[it], device) }
        }
    }

    public fun freeCommandBuffers(commandBuffers: List<VkCommandBuffer>) {
        if (commandBuffers.isEmpty()) return
        MemoryStack.stackPush().use { stack ->
            val pointers = stack.mallocPointer(commandBuffers.size)
            commandBuffers.forEach { pointers.put(it.address()) }
            pointers.flip()
            VK10.vkFreeCommandBuffers(device, commandPool(), pointers)
        }
    }

    public fun createFence(signaled: Boolean = false): Long {
        checkOpen()
        MemoryStack.stackPush().use { stack ->
            val createInfo =
                VkFenceCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_FENCE_CREATE_INFO)
                    .flags(if (signaled) VK10.VK_FENCE_CREATE_SIGNALED_BIT else 0)
            val fence = stack.mallocLong(1)
            checkResult(VK10.vkCreateFence(device, createInfo, null, fence), "vkCreateFence")
            val handle = fence[0]
            syncHandles[handle] =
                nativeRegistry.create(NativeResourceKind.SYNC, handle, "fence") {
                    VK10.vkDestroyFence(device, it, null)
                }
            return handle
        }
    }

    public fun createSemaphore(): Long {
        checkOpen()
        MemoryStack.stackPush().use { stack ->
            val createInfo =
                VkSemaphoreCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO)
            val semaphore = stack.mallocLong(1)
            checkResult(VK10.vkCreateSemaphore(device, createInfo, null, semaphore), "vkCreateSemaphore")
            val handle = semaphore[0]
            syncHandles[handle] =
                nativeRegistry.create(NativeResourceKind.SYNC, handle, "semaphore") {
                    VK10.vkDestroySemaphore(device, it, null)
                }
            return handle
        }
    }

    public fun waitForFence(
        fence: Long,
        timeoutNanos: Long = Long.MAX_VALUE,
    ): Boolean {
        MemoryStack.stackPush().use { stack ->
            val fences = stack.mallocLong(1)
            fences.put(0, fence)
            val result = VK10.vkWaitForFences(device, fences, true, timeoutNanos)
            return when (result) {
                VK10.VK_SUCCESS -> true
                VK10.VK_TIMEOUT -> false
                else -> throw VulkanException(result, "vkWaitForFences")
            }
        }
    }

    public fun resetFence(fence: Long) {
        MemoryStack.stackPush().use { stack ->
            val fences = stack.mallocLong(1)
            fences.put(0, fence)
            checkResult(VK10.vkResetFences(device, fences), "vkResetFences")
        }
    }

    /**
     * Records [record] into a one-time command buffer, submits it on the
     * graphics queue and waits on a fence. The synchronous upload path.
     */
    public fun submitAndWait(record: (VkCommandBuffer) -> Unit) {
        checkOpen()
        val commandBuffer = allocateCommandBuffers(1).first()
        val fence = createFence()
        try {
            MemoryStack.stackPush().use { stack ->
                val beginInfo =
                    VkCommandBufferBeginInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
                        .flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)
                checkResult(VK10.vkBeginCommandBuffer(commandBuffer, beginInfo), "vkBeginCommandBuffer")
                record(commandBuffer)
                checkResult(VK10.vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer")

                val commandBuffers = stack.mallocPointer(1)
                commandBuffers.put(0, commandBuffer.address())
                val submitInfo =
                    VkSubmitInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                        .pCommandBuffers(commandBuffers)
                checkResult(VK10.vkQueueSubmit(graphicsQueue, submitInfo, fence), "vkQueueSubmit")
            }
            waitForFence(fence)
        } finally {
            freeCommandBuffers(listOf(commandBuffer))
            destroySyncObject(fence)
        }
    }

    /** Destroys a fence/semaphore through the registry (exactly once). */
    public fun destroySyncObject(handle: Long) {
        val nativeHandle = syncHandles.remove(handle)
        if (nativeHandle != null && nativeRegistry.isLive(NativeResourceKind.SYNC, nativeHandle)) {
            nativeRegistry.destroy(NativeResourceKind.SYNC, nativeHandle)
        }
    }

    /**
     * Creates a buffer and binds real device memory of the requested kind.
     * Host-visible buffers can be written/read through [writeBuffer] /
     * [readBuffer] (mapped memory, flushed when not coherent).
     */
    public fun createBuffer(
        sizeBytes: Long,
        usage: Set<BufferUsage>,
        memory: MemoryKind = MemoryKind.HOST_COHERENT,
        label: String = "",
    ): VulkanBuffer {
        checkOpen()
        require(sizeBytes > 0) { "sizeBytes must be positive" }
        MemoryStack.stackPush().use { stack ->
            val createInfo =
                VkBufferCreateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO)
                    .size(sizeBytes)
                    .usage(VulkanMapping.bufferUsage(usage))
                    .sharingMode(VK10.VK_SHARING_MODE_EXCLUSIVE)
            val bufferPointer = stack.mallocLong(1)
            checkResult(VK10.vkCreateBuffer(device, createInfo, null, bufferPointer), "vkCreateBuffer")
            val buffer = bufferPointer[0]

            val requirements = VkMemoryRequirements.calloc(stack)
            VK10.vkGetBufferMemoryRequirements(device, buffer, requirements)
            val requiredProperties = VulkanMapping.memoryProperties(memory)
            val memoryType =
                VulkanMapping.findMemoryType(
                    requirements.memoryTypeBits(),
                    requiredProperties,
                    memoryTypeProperties,
                )
            if (memoryType < 0) {
                VK10.vkDestroyBuffer(device, buffer, null)
                throw VulkanException(
                    VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY,
                    "no memory type for $memory (filter=${requirements.memoryTypeBits()})",
                )
            }
            val allocateInfo =
                VkMemoryAllocateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                    .allocationSize(requirements.size())
                    .memoryTypeIndex(memoryType)
            val memoryPointer = stack.mallocLong(1)
            val allocateResult = VK10.vkAllocateMemory(device, allocateInfo, null, memoryPointer)
            if (allocateResult != VK10.VK_SUCCESS) {
                VK10.vkDestroyBuffer(device, buffer, null)
                throw VulkanException(allocateResult, "vkAllocateMemory")
            }
            val deviceMemory = memoryPointer[0]
            checkResult(VK10.vkBindBufferMemory(device, buffer, deviceMemory, 0), "vkBindBufferMemory")

            val hostVisible =
                memoryTypeProperties[memoryType] and VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT != 0
            val result = VulkanBuffer(buffer, deviceMemory, sizeBytes, memoryType, hostVisible, label)
            buffers.add(result)
            bufferHandles[result] =
                nativeRegistry.create(NativeResourceKind.BUFFER, result, label) { toDestroy ->
                    VK10.vkDestroyBuffer(device, toDestroy.handle, null)
                    VK10.vkFreeMemory(device, toDestroy.memory, null)
                }
            return result
        }
    }

    public fun writeBuffer(
        buffer: VulkanBuffer,
        offset: Long,
        data: ByteArray,
    ) {
        checkOpen()
        require(buffer.hostVisible) { "buffer '${buffer.label}' is not host-visible" }
        require(offset >= 0 && offset + data.size <= buffer.sizeBytes) { "write outside buffer" }
        MemoryStack.stackPush().use { stack ->
            val mapped = stack.mallocPointer(1)
            checkResult(
                VK10.vkMapMemory(device, buffer.memory, offset, data.size.toLong(), 0, mapped),
                "vkMapMemory",
            )
            val target = MemoryUtil.memByteBuffer(mapped[0], data.size)
            target.put(data)
            flushIfNeeded(stack, buffer, offset, data.size.toLong())
            VK10.vkUnmapMemory(device, buffer.memory)
        }
    }

    public fun readBuffer(
        buffer: VulkanBuffer,
        offset: Long,
        size: Int,
    ): ByteArray {
        checkOpen()
        require(buffer.hostVisible) { "buffer '${buffer.label}' is not host-visible" }
        require(offset >= 0 && offset + size <= buffer.sizeBytes) { "read outside buffer" }
        MemoryStack.stackPush().use { stack ->
            val mapped = stack.mallocPointer(1)
            checkResult(
                VK10.vkMapMemory(device, buffer.memory, offset, size.toLong(), 0, mapped),
                "vkMapMemory",
            )
            val source = MemoryUtil.memByteBuffer(mapped[0], size)
            val out = ByteArray(size)
            source.get(out)
            VK10.vkUnmapMemory(device, buffer.memory)
            return out
        }
    }

    private fun flushIfNeeded(
        stack: MemoryStack,
        buffer: VulkanBuffer,
        offset: Long,
        size: Long,
    ) {
        val coherent =
            memoryTypeProperties[buffer.memoryTypeIndex] and VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT != 0
        if (coherent) return
        val range =
            VkMappedMemoryRange
                .calloc(1, stack)
                .sType(VK10.VK_STRUCTURE_TYPE_MAPPED_MEMORY_RANGE)
                .memory(buffer.memory)
                .offset(offset)
                .size(size)
        checkResult(VK10.vkFlushMappedMemoryRanges(device, range), "vkFlushMappedMemoryRanges")
    }

    public fun destroyBuffer(buffer: VulkanBuffer) {
        buffers.remove(buffer)
        val nativeHandle = bufferHandles.remove(buffer)
        if (nativeHandle != null && nativeRegistry.isLive(NativeResourceKind.BUFFER, nativeHandle)) {
            nativeRegistry.destroy(NativeResourceKind.BUFFER, nativeHandle)
        }
        // No else-destroy: every buffer from createBuffer is
        // registered, so a missing/dead handle means this buffer was
        // already destroyed (or the registry tore it down in
        // close()). Destroying the raw handles again would be a
        // double vkDestroyBuffer/vkFreeMemory on freed driver
        // objects — a use-after-free segfault on lavapipe.
    }

    /**
     * Submits one command buffer with binary-semaphore waits/signals and an
     * optional fence: the present-path submission shape. Wait stages are
     * per-semaphore; counts must match.
     */
    public fun submit(
        commandBuffer: VkCommandBuffer,
        waitSemaphores: List<Long> = emptyList(),
        waitStages: List<Int> = emptyList(),
        signalSemaphores: List<Long> = emptyList(),
        fence: Long = VK10.VK_NULL_HANDLE,
    ) {
        checkOpen()
        require(waitSemaphores.size == waitStages.size) { "wait semaphores/stages size mismatch" }
        MemoryStack.stackPush().use { stack ->
            val commandBuffers = stack.mallocPointer(1)
            commandBuffers.put(0, commandBuffer.address())
            val submitInfo =
                VkSubmitInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_SUBMIT_INFO)
                    .pCommandBuffers(commandBuffers)
            if (waitSemaphores.isNotEmpty()) {
                val waits = stack.mallocLong(waitSemaphores.size)
                waitSemaphores.forEach { waits.put(it) }
                waits.flip()
                val stages = stack.mallocInt(waitStages.size)
                waitStages.forEach { stages.put(it) }
                stages.flip()
                submitInfo.pWaitSemaphores(waits).pWaitDstStageMask(stages)
            }
            if (signalSemaphores.isNotEmpty()) {
                val signals = stack.mallocLong(signalSemaphores.size)
                signalSemaphores.forEach { signals.put(it) }
                signals.flip()
                submitInfo.pSignalSemaphores(signals)
            }
            checkVk(VK10.vkQueueSubmit(graphicsQueue, submitInfo, fence), "vkQueueSubmit")
        }
    }

    /** Begins recording [commandBuffer] (resetting it first). */
    public fun beginCommandBuffer(commandBuffer: VkCommandBuffer) {
        checkOpen()
        checkVk(VK10.vkResetCommandBuffer(commandBuffer, 0), "vkResetCommandBuffer")
        MemoryStack.stackPush().use { stack ->
            val beginInfo =
                VkCommandBufferBeginInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO)
            checkVk(VK10.vkBeginCommandBuffer(commandBuffer, beginInfo), "vkBeginCommandBuffer")
        }
    }

    public fun endCommandBuffer(commandBuffer: VkCommandBuffer) {
        checkVk(VK10.vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer")
    }

    /** Allocates device memory for [requirements]; throws typed on failure. */
    internal fun allocateMemory(
        requirements: VkMemoryRequirements,
        requiredProperties: Int,
        operation: String,
    ): Pair<Long, Int> {
        val memoryType =
            VulkanMapping.findMemoryType(
                requirements.memoryTypeBits(),
                requiredProperties,
                memoryTypeProperties,
            )
        if (memoryType < 0) {
            throw VulkanCallException(operation, VK10.VK_ERROR_OUT_OF_DEVICE_MEMORY)
        }
        MemoryStack.stackPush().use { stack ->
            val allocateInfo =
                VkMemoryAllocateInfo
                    .calloc(stack)
                    .sType(VK10.VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO)
                    .allocationSize(requirements.size())
                    .memoryTypeIndex(memoryType)
            val memoryPointer = stack.mallocLong(1)
            checkVk(VK10.vkAllocateMemory(device, allocateInfo, null, memoryPointer), "vkAllocateMemory")
            return memoryPointer[0] to memoryType
        }
    }

    public fun waitIdle() {
        checkOpen()
        checkResult(VK10.vkDeviceWaitIdle(device), "vkDeviceWaitIdle")
    }

    public fun queueWaitIdle() {
        checkResult(VK10.vkQueueWaitIdle(graphicsQueue), "vkQueueWaitIdle")
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            VK10.vkDeviceWaitIdle(device)
        } catch (ignored: Throwable) {
            // Continue teardown.
        }
        // Registry teardown order destroys buffers before sync objects and
        // the command pool; individually destroyed objects are already
        // gone from the tables, so nothing is double-destroyed.
        buffers.clear()
        bufferHandles.clear()
        syncHandles.clear()
        try {
            nativeRegistry.disposeAll()
        } catch (ignored: Throwable) {
            // Continue to device destruction regardless.
        }
        VK10.vkDestroyDevice(device, null)
        if (surface != VK10.VK_NULL_HANDLE) {
            KHRSurface.vkDestroySurfaceKHR(vulkanInstance.instance, surface, null)
        }
        vulkanInstance.close()
    }

    private fun checkOpen() {
        check(!closed) { "Vulkan backend already closed" }
    }

    public companion object {
        private var loaderCreated: Boolean = false

        internal fun checkResult(
            result: Int,
            operation: String,
        ) {
            if (result != VK10.VK_SUCCESS) throw VulkanException(result, operation)
        }

        /**
         * Creates an instance and enumerates devices, then destroys the
         * instance. Declared failure when the loader/ICD is missing.
         */
        public fun probeCapabilities(): VulkanProbeAttempt {
            val attempt = createInstance(emptyList())
            val instance = attempt.first ?: return VulkanProbeAttempt(null, attempt.second)
            val capabilities = instance.capabilities
            instance.close()
            return VulkanProbeAttempt(capabilities, null)
        }

        /**
         * Full bring-up: instance + best device (by [VulkanMapping.scoreDevice])
         * + logical device + queues. Declared failure, never a crash.
         */
        public fun create(): Pair<VulkanBackend?, String?> {
            val attempt = createInstance(emptyList())
            val instance = attempt.first ?: return null to attempt.second
            try {
                val selected =
                    VulkanMapping.selectDevice(instance.capabilities.devices)
                        ?: run {
                            instance.close()
                            return null to "no Vulkan device with a graphics queue " +
                                "(${instance.capabilities.devices.size} device(s) enumerated)"
                        }
                val physicalIndex = instance.capabilities.devices.indexOf(selected)
                val physicalDevice = instance.physicalDevices[physicalIndex]
                return createDevice(instance, selected, physicalDevice, VK10.VK_NULL_HANDLE) to null
            } catch (failure: Throwable) {
                instance.close()
                return null to "Vulkan device creation failed: ${failure.message}"
            }
        }

        /**
         * Bring-up for presentation: the instance is created with the
         * windowing system's required extensions, [createSurface] builds the
         * VkSurfaceKHR from it (GLFW's glfwCreateWindowSurface in practice),
         * and only devices with a graphics queue, a present queue for that
         * surface and VK_KHR_swapchain are eligible. The backend owns the
         * surface and destroys it in [close]. Declared failure, never a
         * crash: headless machines without a display land here.
         */
        public fun createForSurface(
            requiredInstanceExtensions: List<String>,
            createSurface: (VkInstance) -> Long,
        ): Pair<VulkanBackend?, String?> {
            val attempt = createInstance(requiredInstanceExtensions)
            val instance = attempt.first ?: return null to attempt.second
            var surface = VK10.VK_NULL_HANDLE
            try {
                surface = createSurface(instance.instance)
                if (surface == VK10.VK_NULL_HANDLE) {
                    instance.close()
                    return null to "surface creation returned VK_NULL_HANDLE"
                }
                val candidates =
                    instance.capabilities.devices.mapIndexed { index, info ->
                        val physical = instance.physicalDevices[index]
                        VulkanDeviceCandidate(
                            info = info,
                            presentQueueFamilies = presentFamilies(physical, info, surface),
                            surfaceFormats = surfaceFormatCount(physical, surface),
                            surfacePresentModes = surfacePresentModeCount(physical, surface),
                        )
                    }
                val requirements =
                    VulkanDeviceRequirements(
                        requireSwapchainExtension = true,
                        requirePresentQueue = true,
                        requireSurfaceFormats = true,
                    )
                val selected =
                    VulkanDeviceSelection.select(candidates, requirements)
                        ?: run {
                            val reasons =
                                candidates.joinToString("; ") { candidate ->
                                    "${candidate.info.name}: " +
                                        VulkanDeviceSelection
                                            .rejectionReasons(candidate, requirements)
                                            .joinToString(", ")
                                            .ifEmpty { "eligible but not selected" }
                                }
                            KHRSurface.vkDestroySurfaceKHR(instance.instance, surface, null)
                            instance.close()
                            return null to "no Vulkan device can present to this surface ($reasons)"
                        }
                val physicalIndex = instance.capabilities.devices.indexOf(selected.info)
                val physicalDevice = instance.physicalDevices[physicalIndex]
                return createDevice(instance, selected.info, physicalDevice, surface) to null
            } catch (failure: Throwable) {
                if (surface != VK10.VK_NULL_HANDLE) {
                    runCatching { KHRSurface.vkDestroySurfaceKHR(instance.instance, surface, null) }
                }
                instance.close()
                return null to "Vulkan surface device creation failed: ${failure.message}"
            }
        }

        private fun presentFamilies(
            physical: VkPhysicalDevice,
            info: VulkanDeviceInfo,
            surface: Long,
        ): Set<Int> {
            val families = mutableSetOf<Int>()
            MemoryStack.stackPush().use { stack ->
                val supported = stack.mallocInt(1)
                for (family in info.queueFamilies) {
                    val result =
                        KHRSurface.vkGetPhysicalDeviceSurfaceSupportKHR(
                            physical,
                            family.index,
                            surface,
                            supported,
                        )
                    if (result == VK10.VK_SUCCESS && supported[0] != 0) families.add(family.index)
                }
            }
            return families
        }

        private fun surfaceFormatCount(
            physical: VkPhysicalDevice,
            surface: Long,
        ): Int =
            MemoryStack.stackPush().use { stack ->
                val count = stack.mallocInt(1)
                val result = KHRSurface.vkGetPhysicalDeviceSurfaceFormatsKHR(physical, surface, count, null)
                if (result == VK10.VK_SUCCESS) count[0] else 0
            }

        private fun surfacePresentModeCount(
            physical: VkPhysicalDevice,
            surface: Long,
        ): Int =
            MemoryStack.stackPush().use { stack ->
                val count = stack.mallocInt(1)
                val result = KHRSurface.vkGetPhysicalDeviceSurfacePresentModesKHR(physical, surface, count, null)
                if (result == VK10.VK_SUCCESS) count[0] else 0
            }

        private fun createInstance(requiredExtensions: List<String>): Pair<VulkanInstance?, String?> {
            // VK.create() loads the loader once per process; a second call
            // throws "already been created", which is success for us.
            synchronized(VulkanBackend::class.java) {
                if (!loaderCreated) {
                    try {
                        VK.create()
                        loaderCreated = true
                    } catch (failure: Throwable) {
                        if (failure.message?.contains("already been created") == true) {
                            loaderCreated = true
                        } else {
                            return null to "Vulkan loader unavailable: " +
                                "${failure.javaClass.simpleName}: ${failure.message}"
                        }
                    }
                }
            }
            try {
                val loaderVersion =
                    try {
                        VulkanVersion.unpack(VK.getInstanceVersionSupported())
                    } catch (failure: Throwable) {
                        VulkanVersion(1, 0, 0)
                    }
                val instanceExtensions = enumerateInstanceExtensions()
                val missing = requiredExtensions.filter { it !in instanceExtensions }
                if (missing.isNotEmpty()) {
                    return null to "required instance extension(s) unavailable: ${missing.joinToString(", ")} " +
                        "(loader $loaderVersion)"
                }
                // Request the newest core version the loader supports, up
                // to 1.3: dynamic rendering and SPIR-V 1.6 unlock there,
                // and older devices still enumerate fine under it.
                val requestedApi =
                    when {
                        loaderVersion >= VulkanVersion(1, 3, 0) -> VulkanVersion(1, 3, 0)
                        loaderVersion >= VulkanVersion(1, 2, 0) -> VulkanVersion(1, 2, 0)
                        loaderVersion >= VulkanVersion(1, 1, 0) -> VulkanVersion(1, 1, 0)
                        else -> VulkanVersion(1, 0, 0)
                    }
                MemoryStack.stackPush().use { stack ->
                    val appInfo =
                        VkApplicationInfo
                            .calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_APPLICATION_INFO)
                            .pApplicationName(stack.UTF8("Ma3d"))
                            .applicationVersion(VulkanVersion.pack(0, 1, 0))
                            .pEngineName(stack.UTF8("Ma3d"))
                            .engineVersion(VulkanVersion.pack(0, 1, 0))
                            .apiVersion(VulkanVersion.pack(requestedApi.major, requestedApi.minor, requestedApi.patch))

                    val enabledExtensions = requiredExtensions.toMutableList()
                    var flags = 0
                    if ("VK_KHR_portability_enumeration" in instanceExtensions) {
                        // MoltenVK on macOS: required to see the device.
                        enabledExtensions.add("VK_KHR_portability_enumeration")
                        flags = flags or VK_INSTANCE_CREATE_ENUMERATE_PORTABILITY_BIT_KHR
                    }
                    val extensionNames = stack.mallocPointer(enabledExtensions.size)
                    enabledExtensions.forEach { extensionNames.put(stack.UTF8(it)) }
                    extensionNames.flip()

                    val createInfo =
                        VkInstanceCreateInfo
                            .calloc(stack)
                            .sType(VK10.VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO)
                            .flags(flags)
                            .pApplicationInfo(appInfo)
                            .ppEnabledExtensionNames(extensionNames)
                    val instancePointer = stack.mallocPointer(1)
                    val result = VK10.vkCreateInstance(createInfo, null, instancePointer)
                    if (result != VK10.VK_SUCCESS) {
                        return null to "vkCreateInstance failed: ${VulkanMapping.resultName(result)} " +
                            "(loader $loaderVersion, no ICD installed?)"
                    }
                    val instance = VkInstance(instancePointer[0], createInfo)
                    val devices = enumeratePhysicalDevices(instance)
                    val capabilities =
                        VulkanCapabilities(
                            loaderApiVersion = loaderVersion,
                            instanceExtensions = instanceExtensions,
                            devices = devices.map { it.second },
                        )
                    return VulkanInstance(
                        instance,
                        capabilities,
                        devices.map { it.first },
                        requestedApi,
                    ) to null
                }
            } catch (failure: Throwable) {
                return null to "Vulkan instance creation threw ${failure.javaClass.simpleName}: ${failure.message}"
            }
        }

        private fun enumerateInstanceExtensions(): Set<String> {
            MemoryStack.stackPush().use { stack ->
                val count = stack.mallocInt(1)
                val result = VK10.vkEnumerateInstanceExtensionProperties(null as ByteBuffer?, count, null)
                if (result != VK10.VK_SUCCESS || count[0] == 0) return emptySet()
                val properties = VkExtensionProperties.calloc(count[0], stack)
                VK10.vkEnumerateInstanceExtensionProperties(null as ByteBuffer?, count, properties)
                val names = mutableSetOf<String>()
                for (i in 0 until count[0]) {
                    names.add(properties[i].extensionNameString())
                }
                return names
            }
        }

        private fun enumeratePhysicalDevices(instance: VkInstance): List<Pair<VkPhysicalDevice, VulkanDeviceInfo>> {
            MemoryStack.stackPush().use { stack ->
                val count = stack.mallocInt(1)
                val result = VK10.vkEnumeratePhysicalDevices(instance, count, null)
                if (result != VK10.VK_SUCCESS || count[0] == 0) return emptyList()
                val devicePointers = stack.mallocPointer(count[0])
                VK10.vkEnumeratePhysicalDevices(instance, count, devicePointers)
                val devices = mutableListOf<Pair<VkPhysicalDevice, VulkanDeviceInfo>>()
                for (i in 0 until count[0]) {
                    val physical = VkPhysicalDevice(devicePointers[i], instance)
                    devices.add(physical to describeDevice(physical))
                }
                return devices
            }
        }

        private fun describeDevice(physical: VkPhysicalDevice): VulkanDeviceInfo {
            MemoryStack.stackPush().use { stack ->
                val properties = VkPhysicalDeviceProperties.calloc(stack)
                VK10.vkGetPhysicalDeviceProperties(physical, properties)

                val queueCount = stack.mallocInt(1)
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(physical, queueCount, null)
                val queueProperties = VkQueueFamilyProperties.calloc(queueCount[0], stack)
                VK10.vkGetPhysicalDeviceQueueFamilyProperties(physical, queueCount, queueProperties)
                val queues =
                    List(queueCount[0]) { index ->
                        val family = queueProperties[index]
                        val flags = family.queueFlags()
                        VulkanQueueFamily(
                            index = index,
                            queueCount = family.queueCount(),
                            graphics = flags and VK10.VK_QUEUE_GRAPHICS_BIT != 0,
                            compute = flags and VK10.VK_QUEUE_COMPUTE_BIT != 0,
                            transfer = flags and VK10.VK_QUEUE_TRANSFER_BIT != 0,
                            sparseBinding = flags and VK10.VK_QUEUE_SPARSE_BINDING_BIT != 0,
                            timestampValidBits = family.timestampValidBits(),
                        )
                    }

                val memoryProperties = VkPhysicalDeviceMemoryProperties.calloc(stack)
                VK10.vkGetPhysicalDeviceMemoryProperties(physical, memoryProperties)
                val heapBytes = mutableListOf<Long>()
                var deviceLocalBytes = 0L
                for (heap in 0 until memoryProperties.memoryHeapCount()) {
                    val memoryHeap = memoryProperties.memoryHeaps(heap)
                    heapBytes.add(memoryHeap.size())
                    if (memoryHeap.flags() and VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT != 0) {
                        deviceLocalBytes += memoryHeap.size()
                    }
                }

                val extensions = enumerateDeviceExtensions(physical)
                val limits = properties.limits()
                return VulkanDeviceInfo(
                    name = properties.deviceNameString(),
                    type = VulkanMapping.deviceType(properties.deviceType()),
                    apiVersion = VulkanVersion.unpack(properties.apiVersion()),
                    vendorId = properties.vendorID(),
                    deviceId = properties.deviceID(),
                    driverVersion = properties.driverVersion(),
                    queueFamilies = queues,
                    memoryHeapBytes = heapBytes,
                    deviceLocalHeapBytes = deviceLocalBytes,
                    maxImageDimension2D = limits.maxImageDimension2D(),
                    maxUniformBufferRange = limits.maxUniformBufferRange().toLong(),
                    extensions = extensions,
                )
            }
        }

        private fun enumerateDeviceExtensions(physical: VkPhysicalDevice): Set<String> {
            MemoryStack.stackPush().use { stack ->
                val count = stack.mallocInt(1)
                val result =
                    VK10.vkEnumerateDeviceExtensionProperties(physical, null as ByteBuffer?, count, null)
                if (result != VK10.VK_SUCCESS || count[0] == 0) return emptySet()
                val properties = VkExtensionProperties.calloc(count[0], stack)
                VK10.vkEnumerateDeviceExtensionProperties(physical, null as ByteBuffer?, count, properties)
                val names = mutableSetOf<String>()
                for (i in 0 until count[0]) {
                    names.add(properties[i].extensionNameString())
                }
                return names
            }
        }

        /**
         * Device creation with a classic-render-pass fallback: if
         * enabling dynamic rendering makes vkCreateDevice fail on a
         * driver that reported the feature (or the pNext chain is not
         * honored), retry once without it and let
         * [VulkanDeviceFeatures.dynamicRendering] tell the truth about
         * which path pipelines must take.
         */
        private fun createDevice(
            instance: VulkanInstance,
            info: VulkanDeviceInfo,
            physical: VkPhysicalDevice,
            surface: Long,
        ): VulkanBackend =
            try {
                createDeviceAttempt(instance, info, physical, surface, allowDynamicRendering = true)
            } catch (failure: VulkanCallException) {
                try {
                    createDeviceAttempt(instance, info, physical, surface, allowDynamicRendering = false)
                } catch (retryFailure: VulkanCallException) {
                    retryFailure.addSuppressed(failure)
                    throw retryFailure
                }
            }

        @Suppress("LongMethod")
        private fun createDeviceAttempt(
            instance: VulkanInstance,
            info: VulkanDeviceInfo,
            physical: VkPhysicalDevice,
            surface: Long,
            allowDynamicRendering: Boolean,
        ): VulkanBackend {
            val graphicsFamily =
                info.graphicsQueueFamily
                    ?: throw VulkanException(VK10.VK_ERROR_INITIALIZATION_FAILED, "no graphics queue family")
            val presentFamilyIndex =
                if (surface != VK10.VK_NULL_HANDLE) {
                    val present = presentFamilies(physical, info, surface)
                    // Prefer a family that is both graphics and present:
                    // one queue, EXCLUSIVE swapchain sharing, no ownership
                    // transfers. Fall back to any present family.
                    when {
                        graphicsFamily.index in present -> graphicsFamily.index
                        present.isNotEmpty() -> present.min()
                        else ->
                            throw VulkanException(
                                VK10.VK_ERROR_INITIALIZATION_FAILED,
                                "no present queue family for surface",
                            )
                    }
                } else {
                    -1
                }
            val familyIndices =
                linkedSetOf(
                    graphicsFamily.index,
                    presentFamilyIndex,
                    info.computeQueueFamily?.index ?: -1,
                    info.transferQueueFamily?.index ?: -1,
                ).filter { it >= 0 }
            MemoryStack.stackPush().use { stack ->
                val queueCreateInfos = VkDeviceQueueCreateInfo.calloc(familyIndices.size, stack)
                familyIndices.forEachIndexed { index, familyIndex ->
                    val priorities = stack.mallocFloat(1)
                    priorities.put(0, 1f)
                    queueCreateInfos[index]
                        .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO)
                        .queueFamilyIndex(familyIndex)
                        .pQueuePriorities(priorities)
                }
                val enabledExtensions = mutableListOf<String>()
                if ("VK_KHR_portability_subset" in info.extensions) {
                    enabledExtensions.add("VK_KHR_portability_subset")
                }
                if ("VK_KHR_swapchain" in info.extensions) {
                    enabledExtensions.add("VK_KHR_swapchain")
                }
                val extensionNames = stack.mallocPointer(enabledExtensions.size)
                enabledExtensions.forEach { extensionNames.put(stack.UTF8(it)) }
                extensionNames.flip()

                // Feature negotiation: enable only what the device reports.
                // Dynamic rendering (core 1.3) selects the render-pass-free
                // path; sampler anisotropy and non-solid fill are optional
                // pipeline features pipelines must check before using.
                val supportedFeatures = VkPhysicalDeviceFeatures.calloc(stack)
                VK10.vkGetPhysicalDeviceFeatures(physical, supportedFeatures)
                val enabledFeatures =
                    VkPhysicalDeviceFeatures
                        .calloc(stack)
                        .samplerAnisotropy(supportedFeatures.samplerAnisotropy())
                        .fillModeNonSolid(supportedFeatures.fillModeNonSolid())
                        // Required before any shader may declare a storage
                        // image format beyond R32F/RGBA16F/RGBA32F (the
                        // compute gradient declares Rgba8). Reporting the
                        // format as storage-capable is not enough: with
                        // the feature disabled, pipeline creation is
                        // rejected by strict drivers.
                        .shaderStorageImageExtendedFormats(
                            supportedFeatures.shaderStorageImageExtendedFormats(),
                        )
                var dynamicRendering = false
                var features13: VkPhysicalDeviceVulkan13Features? = null
                if (allowDynamicRendering && info.apiVersion >= VulkanVersion(1, 3, 0)) {
                    val queried13 =
                        VkPhysicalDeviceVulkan13Features
                            .calloc(stack)
                            .sType(VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES)
                    val features2 =
                        VkPhysicalDeviceFeatures2
                            .calloc(stack)
                            .sType(VK11.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_FEATURES_2)
                            .pNext(queried13.address())
                    VK11.vkGetPhysicalDeviceFeatures2(physical, features2)
                    dynamicRendering =
                        VulkanFeatureNegotiation.dynamicRendering(
                            instanceApiVersion = instance.requestedApiVersion,
                            deviceApiVersion = info.apiVersion,
                            reportedByDevice = queried13.dynamicRendering(),
                        )
                    if (dynamicRendering) {
                        features13 =
                            VkPhysicalDeviceVulkan13Features
                                .calloc(stack)
                                .sType(VK13.VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_VULKAN_1_3_FEATURES)
                                .dynamicRendering(true)
                    }
                }

                val createInfo =
                    VkDeviceCreateInfo
                        .calloc(stack)
                        .sType(VK10.VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO)
                        .pQueueCreateInfos(queueCreateInfos)
                        .ppEnabledExtensionNames(extensionNames)
                        .pEnabledFeatures(enabledFeatures)
                if (features13 != null) createInfo.pNext(features13.address())
                val devicePointer = stack.mallocPointer(1)
                checkResult(
                    VK10.vkCreateDevice(physical, createInfo, null, devicePointer),
                    "vkCreateDevice(device='${info.name}', api=${info.apiVersion}, " +
                        "instanceApi=${instance.requestedApiVersion}, dynamicRendering=$dynamicRendering, " +
                        "extensions=$enabledExtensions)",
                )
                val device = VkDevice(devicePointer[0], physical, createInfo)

                fun queue(familyIndex: Int): VkQueue {
                    val queuePointer = stack.mallocPointer(1)
                    VK10.vkGetDeviceQueue(device, familyIndex, 0, queuePointer)
                    return VkQueue(queuePointer[0], device)
                }

                val memoryProperties = VkPhysicalDeviceMemoryProperties.calloc(stack)
                VK10.vkGetPhysicalDeviceMemoryProperties(physical, memoryProperties)
                val typeProperties =
                    List(memoryProperties.memoryTypeCount()) { index ->
                        memoryProperties.memoryTypes(index).propertyFlags()
                    }
                val properties = VkPhysicalDeviceProperties.calloc(stack)
                VK10.vkGetPhysicalDeviceProperties(physical, properties)
                val limits = properties.limits()

                return VulkanBackend(
                    vulkanInstance = instance,
                    deviceInfo = info,
                    physicalDevice = physical,
                    device = device,
                    graphicsQueue = queue(graphicsFamily.index),
                    computeQueue = info.computeQueueFamily?.let { queue(it.index) },
                    transferQueue = info.transferQueueFamily?.let { queue(it.index) },
                    memoryTypeProperties = typeProperties,
                    features =
                        VulkanDeviceFeatures(
                            dynamicRendering = dynamicRendering,
                            samplerAnisotropy = supportedFeatures.samplerAnisotropy(),
                            fillModeNonSolid = supportedFeatures.fillModeNonSolid(),
                            maxPushConstantsSize = limits.maxPushConstantsSize(),
                            maxSamplerAnisotropy = limits.maxSamplerAnisotropy(),
                            apiVersion = info.apiVersion,
                            shaderStorageImageExtendedFormats =
                                supportedFeatures.shaderStorageImageExtendedFormats(),
                        ),
                    surface = surface,
                    presentQueue = if (presentFamilyIndex >= 0) queue(presentFamilyIndex) else null,
                    presentQueueFamily = presentFamilyIndex,
                    enabledDeviceExtensions = enabledExtensions.toSet(),
                )
            }
        }

        public const val VK_INSTANCE_CREATE_ENUMERATE_PORTABILITY_BIT_KHR: Int = 0x00000001
    }
}

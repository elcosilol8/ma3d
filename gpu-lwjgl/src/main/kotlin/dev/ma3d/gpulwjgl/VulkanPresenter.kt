package dev.ma3d.gpulwjgl

import org.lwjgl.glfw.GLFW
import org.lwjgl.glfw.GLFWFramebufferSizeCallback
import org.lwjgl.glfw.GLFWVulkan
import org.lwjgl.glfw.GLFWWindowCloseCallback
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkInstance

/**
 * Swapchain presentation: GLFW window without a GL context, Vulkan surface,
 * frames-in-flight synchronization and resize recreation.
 *
 * The policy half is pure ([FramesInFlightRing], [SwapchainLifecycle]) so
 * resize/out-of-date/minimized handling is unit-tested as a state machine;
 * the native half only executes the actions the machine returns. Sync
 * follows the modern recipe: per-frame image-available semaphore + fence,
 * per-swapchain-image render-finished semaphore (a per-frame one can be
 * re-signaled while a previous present still waits on it).
 */
public enum class FrameSlotState {
    IDLE,
    ACQUIRED,
    SUBMITTED,
    PRESENTED,
}

public class FramesInFlightRing(
    public val slotCount: Int = 2,
) {
    init {
        require(slotCount in 1..4) { "frames in flight must be in 1..4, got $slotCount" }
    }

    private val states: Array<FrameSlotState> = Array(slotCount) { FrameSlotState.IDLE }
    private var current: Int = 0

    public var framesCompleted: Long = 0
        private set

    public val currentSlot: Int
        get() = current

    public fun stateOf(slot: Int): FrameSlotState {
        require(slot in 0 until slotCount) { "slot $slot out of range" }
        return states[slot]
    }

    /** The slot must be IDLE (its fence was waited) before acquiring into it. */
    public fun markAcquired(slot: Int = current) {
        check(states[slot] == FrameSlotState.IDLE) {
            "frame slot $slot acquired while ${states[slot]} (fence not waited?)"
        }
        states[slot] = FrameSlotState.ACQUIRED
    }

    public fun markSubmitted(slot: Int = current) {
        check(states[slot] == FrameSlotState.ACQUIRED) {
            "frame slot $slot submitted while ${states[slot]}"
        }
        states[slot] = FrameSlotState.SUBMITTED
    }

    public fun markPresented(slot: Int = current) {
        check(states[slot] == FrameSlotState.SUBMITTED) {
            "frame slot $slot presented while ${states[slot]}"
        }
        states[slot] = FrameSlotState.PRESENTED
    }

    /**
     * Starts reuse of the current slot after its fence was waited: a
     * PRESENTED slot completes here (that is when its GPU work is known
     * done), an IDLE slot is first use.
     */
    public fun beginCurrentSlot(): Int {
        check(states[current] == FrameSlotState.PRESENTED || states[current] == FrameSlotState.IDLE) {
            "frame slot $current begun while ${states[current]}"
        }
        if (states[current] == FrameSlotState.PRESENTED) framesCompleted++
        states[current] = FrameSlotState.IDLE
        return current
    }

    /** Moves to the next slot after presenting; its fence gates reuse. */
    public fun advanceAfterPresent(): Int {
        check(states[current] == FrameSlotState.PRESENTED) {
            "frame slot $current advanced while ${states[current]}"
        }
        current = (current + 1) % slotCount
        return current
    }

    /** Abandons an acquired-but-not-submitted frame (out-of-date acquire). */
    public fun abandon(slot: Int = current) {
        check(states[slot] == FrameSlotState.ACQUIRED || states[slot] == FrameSlotState.IDLE) {
            "frame slot $slot abandoned while ${states[slot]}"
        }
        states[slot] = FrameSlotState.IDLE
    }
}

public enum class SwapchainAction {
    RENDER,
    SKIP_MINIMIZED,
    RECREATE_THEN_RENDER,
    RECREATE_AFTER_FRAME,
    FAIL,
}

/**
 * Resize/recreate policy. Events feed in from the window and from
 * acquire/present results; [nextAction] is what the frame loop does.
 * Minimized (0 extent) never recreates — creating a 0-size swapchain is
 * invalid — it skips until the window has area again.
 */
public class SwapchainLifecycle(
    initialWidth: Int,
    initialHeight: Int,
) {
    public var width: Int = initialWidth
        private set
    public var height: Int = initialHeight
        private set
    public var recreatePending: Boolean = false
        private set
    public var recreates: Long = 0
        private set

    public val isMinimized: Boolean
        get() = width <= 0 || height <= 0

    public fun onFramebufferResized(
        newWidth: Int,
        newHeight: Int,
    ) {
        if (newWidth != width || newHeight != height) {
            width = newWidth
            height = newHeight
            if (!isMinimized) recreatePending = true
        }
    }

    public fun onAcquireResult(kind: VulkanResultKind) {
        when (kind) {
            VulkanResultKind.OUT_OF_DATE -> recreatePending = true
            VulkanResultKind.SUBOPTIMAL -> recreatePending = true
            else -> Unit
        }
    }

    public fun onPresentResult(kind: VulkanResultKind) {
        when (kind) {
            VulkanResultKind.OUT_OF_DATE, VulkanResultKind.SUBOPTIMAL -> recreatePending = true
            else -> Unit
        }
    }

    public fun nextAction(): SwapchainAction =
        when {
            isMinimized -> SwapchainAction.SKIP_MINIMIZED
            recreatePending -> SwapchainAction.RECREATE_THEN_RENDER
            else -> SwapchainAction.RENDER
        }

    public fun markRecreated(
        newWidth: Int,
        newHeight: Int,
    ) {
        width = newWidth
        height = newHeight
        recreatePending = false
        recreates++
    }
}

/** GLFW window created with GLFW_NO_API: a surface host, no GL context. */
public class VulkanWindow private constructor(
    public val handle: Long,
    public val config: WindowConfig,
) : AutoCloseable {
    private val callbacks: MutableList<org.lwjgl.system.Callback> = mutableListOf()
    private val eventQueue: MutableList<WindowEvent> = mutableListOf()
    private var closed: Boolean = false

    public val input: InputState = InputState()

    public var framebufferWidth: Int = 0
        private set
    public var framebufferHeight: Int = 0
        private set

    public val shouldClose: Boolean
        get() = closed || GLFW.glfwWindowShouldClose(handle)

    public val isMinimized: Boolean
        get() = framebufferWidth <= 0 || framebufferHeight <= 0

    init {
        val size = framebufferSize()
        framebufferWidth = size.first
        framebufferHeight = size.second
        val framebufferCallback =
            GLFWFramebufferSizeCallback.create { _, width, height ->
                framebufferWidth = width
                framebufferHeight = height
                eventQueue.add(WindowEvent.FramebufferResized(width, height))
            }
        GLFW.glfwSetFramebufferSizeCallback(handle, framebufferCallback)
        callbacks.add(framebufferCallback)
        val closeCallback =
            GLFWWindowCloseCallback.create {
                eventQueue.add(WindowEvent.CloseRequested)
            }
        GLFW.glfwSetWindowCloseCallback(handle, closeCallback)
        callbacks.add(closeCallback)
    }

    public fun framebufferSize(): Pair<Int, Int> {
        val width = IntArray(1)
        val height = IntArray(1)
        GLFW.glfwGetFramebufferSize(handle, width, height)
        return width[0] to height[0]
    }

    public fun pollEvents(): List<WindowEvent> {
        GLFW.glfwPollEvents()
        // Framebuffer size is also read directly: some platforms deliver
        // the resize only through the size query, not the callback.
        val size = framebufferSize()
        framebufferWidth = size.first
        framebufferHeight = size.second
        if (eventQueue.isEmpty()) return emptyList()
        val events = eventQueue.toList()
        eventQueue.clear()
        events.forEach { input.apply(it) }
        return events
    }

    public fun requestClose() {
        GLFW.glfwSetWindowShouldClose(handle, true)
    }

    override fun close() {
        if (closed) return
        closed = true
        callbacks.forEach { it.free() }
        callbacks.clear()
        GLFW.glfwDestroyWindow(handle)
    }

    public companion object {
        /** Instance extensions GLFW needs for surface creation on this platform. */
        public fun requiredInstanceExtensions(): List<String> {
            val extensions = GLFWVulkan.glfwGetRequiredInstanceExtensions() ?: return emptyList()
            val names = mutableListOf<String>()
            for (index in 0 until extensions.remaining()) {
                names.add(MemoryUtil.memUTF8(extensions[index]))
            }
            return names
        }

        public fun vulkanSupported(): Boolean =
            try {
                GLFWVulkan.glfwVulkanSupported()
            } catch (failure: Throwable) {
                false
            }

        /** Creates the window; failure is declared, never thrown. */
        public fun create(
            config: WindowConfig = WindowConfig(),
            visible: Boolean = true,
        ): Pair<VulkanWindow?, String?> {
            val initFailure = GlfwRuntime.ensureInitialized()
            if (initFailure != null) return null to initFailure
            if (!vulkanSupported()) {
                return null to "GLFW reports no Vulkan support on this platform/session"
            }
            return try {
                GLFW.glfwDefaultWindowHints()
                GLFW.glfwWindowHint(GLFW.GLFW_CLIENT_API, GLFW.GLFW_NO_API)
                GLFW.glfwWindowHint(GLFW.GLFW_VISIBLE, if (visible) GLFW.GLFW_TRUE else GLFW.GLFW_FALSE)
                GLFW.glfwWindowHint(GLFW.GLFW_RESIZABLE, if (config.resizable) GLFW.GLFW_TRUE else GLFW.GLFW_FALSE)
                val handle =
                    GLFW.glfwCreateWindow(config.width, config.height, config.title, MemoryUtil.NULL, MemoryUtil.NULL)
                if (handle == MemoryUtil.NULL) {
                    null to (GlfwRuntime.lastError ?: "glfwCreateWindow (NO_API) failed")
                } else {
                    VulkanWindow(handle, config) to null
                }
            } catch (failure: Throwable) {
                null to "Vulkan window creation threw ${failure.javaClass.simpleName}: ${failure.message}"
            }
        }

        /** glfwCreateWindowSurface bound to [window]; 0 on failure. */
        public fun createSurface(
            instance: VkInstance,
            window: VulkanWindow,
        ): Long =
            MemoryStack.stackPush().use { stack ->
                val surfacePointer = stack.mallocLong(1)
                val result =
                    GLFWVulkan.glfwCreateWindowSurface(instance, window.handle, null, surfacePointer)
                if (result == VK10.VK_SUCCESS) surfacePointer[0] else VK10.VK_NULL_HANDLE
            }
    }
}

public enum class PresentOutcome {
    PRESENTED,
    PRESENTED_SUBOPTIMAL,
    RECREATED,
    SKIPPED_MINIMIZED,
    SKIPPED_OUT_OF_DATE,
}

private class FrameSync(
    val commandBuffer: VkCommandBuffer,
    var imageAvailable: Long,
    val inFlightFence: Long,
)

/**
 * Presents a [PbrScene] to a window through a real swapchain. One
 * [renderFrame] call is one frame: poll, maybe recreate, wait the slot
 * fence, acquire, record, submit with semaphores, present. Outcomes are
 * typed so the game loop can tell a resize skip from a presented frame.
 */
public class VulkanPresenter private constructor(
    public val window: VulkanWindow,
    private val backend: VulkanBackend,
    private val scene: PbrScene,
    private val config: SwapchainConfig,
    private val resources: VulkanSceneResources,
    private val frames: List<FrameSync>,
    private val ring: FramesInFlightRing,
    private val lifecycle: SwapchainLifecycle,
) : AutoCloseable {
    private var swapchain: VulkanSwapchain? = null
    private var depthTarget: VulkanImage? = null
    private var renderPass: VulkanRenderPass? = null
    private var framebuffers: List<VulkanFramebuffer> = emptyList()
    private var pipeline: VulkanGraphicsPipeline? = null
    private var renderFinishedSemaphores: List<Long> = emptyList()
    private var closed: Boolean = false

    public val stats: FrameStats = FrameStats()
    private val timer: FrameTimer = FrameTimer()
    private var frameIndex: Long = 0

    public val framesPresented: Long
        get() = frameIndex

    public val recreates: Long
        get() = lifecycle.recreates

    public val swapchainDescription: String
        get() = swapchain?.negotiated?.describe() ?: "no swapchain"

    public val deviceName: String
        get() = backend.deviceInfo.name

    public val dynamicRendering: Boolean
        get() = backend.features.dynamicRendering

    /**
     * Frame graph compiled for the current swapchain extent. The
     * dynamic-rendering path records its barriers through
     * [VulkanFrameGraphExecutor]; the render-pass path lets the render
     * pass perform attachment transitions (graph still describes the
     * frame and drives the budget estimate).
     */
    public var frameGraph: CompiledGraph? = null
        private set

    /** Barriers recorded through the graph executor last frame. */
    public var lastGraphBarriersRecorded: Int = 0
        private set

    private fun buildSwapchainResources() {
        val current = swapchain ?: error("swapchain not created")
        val depth = VulkanImages.createDepthTarget(backend, current.width, current.height, "present-depth")
        depthTarget = depth
        if (dynamicRendering) {
            pipeline =
                resources.createPipeline(
                    colorFormat = current.negotiated.format.format,
                    depthFormat = depth.format,
                    dynamicRendering = true,
                )
        } else {
            val pass =
                VulkanRenderPass.create(
                    backend,
                    listOf(
                        VulkanAttachmentDesc(format = current.negotiated.format.format),
                        VulkanAttachmentDesc(
                            format = depth.format,
                            finalLayout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                            storeOp = dev.ma3d.renderpbr.StoreOp.DONT_CARE,
                        ),
                    ),
                )
            renderPass = pass
            framebuffers =
                current.imageViews.map { view ->
                    VulkanFramebuffer.create(
                        backend,
                        pass,
                        listOf(view, depth.view),
                        current.width,
                        current.height,
                    )
                }
            pipeline =
                resources.createPipeline(
                    colorFormat = current.negotiated.format.format,
                    depthFormat = depth.format,
                    dynamicRendering = false,
                    renderPass = pass,
                )
        }
        renderFinishedSemaphores = current.images.map { backend.createSemaphore() }
        frameGraph =
            VulkanFrameGraphExecutor.presenterGraph(current.width, current.height)
    }

    private fun destroySwapchainResources() {
        pipeline?.close()
        pipeline = null
        framebuffers.forEach { it.close() }
        framebuffers = emptyList()
        renderPass?.close()
        renderPass = null
        depthTarget?.close()
        depthTarget = null
        renderFinishedSemaphores.forEach { backend.destroySyncObject(it) }
        renderFinishedSemaphores = emptyList()
    }

    private fun recreateSwapchain() {
        backend.waitIdle()
        destroySwapchainResources()
        val size = window.framebufferSize()
        val newConfig =
            config.copy(desiredWidth = maxOf(size.first, 1), desiredHeight = maxOf(size.second, 1))
        val old = swapchain
        swapchain = if (old == null) VulkanSwapchain.create(backend, newConfig) else old.recreate(newConfig)
        buildSwapchainResources()
        lifecycle.markRecreated(swapchain!!.width, swapchain!!.height)
    }

    public fun renderFrame(): PresentOutcome {
        check(!closed) { "presenter already closed" }
        timer.begin()
        window.pollEvents()
        lifecycle.onFramebufferResized(window.framebufferWidth, window.framebufferHeight)
        when (lifecycle.nextAction()) {
            SwapchainAction.SKIP_MINIMIZED -> {
                stats.record(timer.finish(frameIndex))
                return PresentOutcome.SKIPPED_MINIMIZED
            }
            SwapchainAction.RECREATE_THEN_RENDER -> recreateSwapchain()
            else -> Unit
        }
        val currentSwapchain =
            swapchain ?: run {
                recreateSwapchain()
                swapchain!!
            }
        val activeSlot = ring.currentSlot
        val activeFrame = frames[activeSlot]
        backend.waitForFence(activeFrame.inFlightFence)
        ring.beginCurrentSlot()

        val acquire = currentSwapchain.acquireNextImage(activeFrame.imageAvailable)
        lifecycle.onAcquireResult(acquire.kind)
        if (!acquire.isUsable) {
            // OUT_OF_DATE: nothing was acquired, but the semaphore may
            // still have been signaled by the failed call; replace it so
            // the next acquire cannot wait on a stale signal, then
            // recreate and let the next frame retry.
            backend.destroySyncObject(activeFrame.imageAvailable)
            activeFrame.imageAvailable = backend.createSemaphore()
            recreateSwapchain()
            stats.record(timer.finish(frameIndex))
            return PresentOutcome.SKIPPED_OUT_OF_DATE
        }
        ring.markAcquired(activeSlot)
        backend.resetFence(activeFrame.inFlightFence)
        val imageIndex = acquire.imageIndex
        val depth = depthTarget!!
        val activePipeline = pipeline!!
        resources.updateUniforms(
            frameSlot = activeSlot,
            aspect = currentSwapchain.width.toFloat() / currentSwapchain.height.toFloat(),
            encodeSrgbInShader = !currentSwapchain.negotiated.format.isSrgb,
            viewportWidth = currentSwapchain.width,
            viewportHeight = currentSwapchain.height,
            shadowsEnabled = true,
        )
        backend.beginCommandBuffer(activeFrame.commandBuffer)
        val commandBuffer = activeFrame.commandBuffer
        recordFramePass(commandBuffer, currentSwapchain, imageIndex, depth, activePipeline, activeSlot)
        return submitAndPresent(commandBuffer, activeFrame, activeSlot, currentSwapchain, imageIndex)
    }

    /** Records shadow + opaque passes, via frame graph (dynamic) or render pass. */
    private fun recordFramePass(
        commandBuffer: VkCommandBuffer,
        currentSwapchain: VulkanSwapchain,
        imageIndex: Int,
        depth: VulkanImage,
        activePipeline: VulkanGraphicsPipeline,
        activeSlot: Int,
    ) {
        lastGraphBarriersRecorded = 0
        if (dynamicRendering) {
            // Barriers come from the compiled frame graph: cluster SSBO
            // upload->fragment hazard, swapchain UNDEFINED->COLOR,
            // depth UNDEFINED->DEPTH. Depth layout tracking follows the
            // graph through the binding callback.
            val executor = VulkanFrameGraphExecutor(frameGraph!!)
            val (lightHandle, indexHandle) = resources.clusterBufferHandles(activeSlot)
            val bindings =
                mapOf(
                    "swapchain" to
                        GraphBinding.Image(
                            currentSwapchain.images[imageIndex],
                            VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                        ),
                    "depth" to
                        GraphBinding.Image(depth.handle, depth.aspectMask) { layout ->
                            depth.layout = layout
                        },
                    "clusterLights" to
                        GraphBinding.Buffer(lightHandle, ClusteredPbrConfig.lightBufferBytes),
                    "clusterIndices" to
                        GraphBinding.Buffer(indexHandle, ClusteredPbrConfig.indexBufferBytes),
                    "shadowAtlas" to
                        GraphBinding.Image(
                            resources.shadowAtlas.handle,
                            resources.shadowAtlas.aspectMask,
                        ) { layout -> resources.shadowAtlas.layout = layout },
                )
            lastGraphBarriersRecorded +=
                executor.recordBarriersBefore(commandBuffer, "shadowCascades", bindings)
            resources.recordShadowPass(
                commandBuffer,
                frameSlot = activeSlot,
                dynamicRendering = true,
                initialTransition = false,
                finalTransition = false,
            )
            lastGraphBarriersRecorded +=
                executor.recordBarriersBefore(commandBuffer, "clusterUpload", bindings)
            lastGraphBarriersRecorded +=
                executor.recordBarriersBefore(commandBuffer, "opaquePbr", bindings)
            VulkanPipelines.beginDynamicRendering(
                commandBuffer,
                currentSwapchain.imageViews[imageIndex],
                depth.view,
                currentSwapchain.width,
                currentSwapchain.height,
                clearColorArray(),
            )
        } else {
            resources.recordShadowPass(
                commandBuffer,
                frameSlot = activeSlot,
                dynamicRendering = false,
            )
            depth.layout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
            renderPass!!.begin(
                commandBuffer,
                framebuffers[imageIndex].handle,
                currentSwapchain.width,
                currentSwapchain.height,
                clearColorArray(),
            )
        }
        VulkanPipelines.setViewportAndScissor(commandBuffer, currentSwapchain.width, currentSwapchain.height)
        activePipeline.bind(commandBuffer)
        resources.recordDraws(commandBuffer, activePipeline, activeSlot)
        if (dynamicRendering) {
            VulkanPipelines.endDynamicRendering(commandBuffer)
            val executor = VulkanFrameGraphExecutor(frameGraph!!)
            lastGraphBarriersRecorded +=
                executor.recordBarriersBefore(
                    commandBuffer,
                    "present",
                    mapOf(
                        "swapchain" to
                            GraphBinding.Image(
                                currentSwapchain.images[imageIndex],
                                VK10.VK_IMAGE_ASPECT_COLOR_BIT,
                            ),
                    ),
                )
            // Depth returns to UNDEFINED for the next frame's clear.
            depth.layout = VK10.VK_IMAGE_LAYOUT_UNDEFINED
        } else {
            renderPass!!.end(commandBuffer)
            depth.layout = VK10.VK_IMAGE_LAYOUT_UNDEFINED
        }
    }

    private fun submitAndPresent(
        commandBuffer: VkCommandBuffer,
        activeFrame: FrameSync,
        activeSlot: Int,
        currentSwapchain: VulkanSwapchain,
        imageIndex: Int,
    ): PresentOutcome {
        backend.endCommandBuffer(commandBuffer)
        backend.submit(
            commandBuffer = commandBuffer,
            waitSemaphores = listOf(activeFrame.imageAvailable),
            waitStages = listOf(VK10.VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT),
            signalSemaphores = listOf(renderFinishedSemaphores[imageIndex]),
            fence = activeFrame.inFlightFence,
        )
        ring.markSubmitted(activeSlot)
        val presentKind = currentSwapchain.present(imageIndex, renderFinishedSemaphores[imageIndex])
        lifecycle.onPresentResult(presentKind)
        ring.markPresented(activeSlot)
        ring.advanceAfterPresent()
        frameIndex++
        stats.record(timer.finish(frameIndex))
        window.input.endFrame()
        return if (presentKind == VulkanResultKind.SUBOPTIMAL) {
            PresentOutcome.PRESENTED_SUBOPTIMAL
        } else {
            PresentOutcome.PRESENTED
        }
    }

    private fun clearColorArray(): FloatArray {
        val clear = scene.clearColor
        return floatArrayOf(clear.r, clear.g, clear.b, clear.a)
    }

    /** Runs up to [maxFrames] frames or until the window closes. */
    public fun runFrames(maxFrames: Int): Int {
        require(maxFrames > 0) { "maxFrames must be positive" }
        var presented = 0
        var attempts = 0
        while (presented < maxFrames && !window.shouldClose && attempts < maxFrames * 4) {
            attempts++
            when (renderFrame()) {
                PresentOutcome.PRESENTED, PresentOutcome.PRESENTED_SUBOPTIMAL -> presented++
                else -> Unit
            }
        }
        return presented
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { backend.waitIdle() }
        destroySwapchainResources()
        swapchain?.close()
        swapchain = null
        for (frame in frames) {
            backend.freeCommandBuffers(listOf(frame.commandBuffer))
            backend.destroySyncObject(frame.imageAvailable)
            backend.destroySyncObject(frame.inFlightFence)
        }
        resources.close()
        backend.close()
        window.close()
    }

    public companion object {
        /**
         * Full bring-up: window (unless [existingWindow] is given), surface,
         * device with present support, swapchain, scene resources. Every
         * environment failure is a declared reason, never a crash — the
         * headless-CI outcome.
         */
        public fun create(
            scene: PbrScene,
            windowConfig: WindowConfig = WindowConfig(),
            swapchainConfig: SwapchainConfig? = null,
            framesInFlight: Int = 2,
            visible: Boolean = true,
        ): Pair<VulkanPresenter?, String?> {
            val (window, windowFailure) = VulkanWindow.create(windowConfig, visible)
            if (window == null) return null to windowFailure
            return createForWindow(window, scene, swapchainConfig, framesInFlight)
        }

        public fun createForWindow(
            window: VulkanWindow,
            scene: PbrScene,
            swapchainConfig: SwapchainConfig? = null,
            framesInFlight: Int = 2,
        ): Pair<VulkanPresenter?, String?> {
            val extensions = VulkanWindow.requiredInstanceExtensions()
            if (extensions.isEmpty()) {
                window.close()
                return null to "GLFW returned no required Vulkan instance extensions"
            }
            val (backend, failure) =
                VulkanBackend.createForSurface(extensions) { instance ->
                    VulkanWindow.createSurface(instance, window)
                }
            if (backend == null) {
                window.close()
                return null to failure
            }
            try {
                val size = window.framebufferSize()
                val config =
                    swapchainConfig
                        ?: SwapchainConfig(
                            desiredWidth = maxOf(size.first, 1),
                            desiredHeight = maxOf(size.second, 1),
                        )
                val resources = VulkanSceneResources.create(backend, scene, framesInFlight)
                val commandBuffers = backend.allocateCommandBuffers(framesInFlight)
                val frames =
                    commandBuffers.map { commandBuffer ->
                        FrameSync(
                            commandBuffer = commandBuffer,
                            imageAvailable = backend.createSemaphore(),
                            inFlightFence = backend.createFence(signaled = true),
                        )
                    }
                val presenter =
                    VulkanPresenter(
                        window = window,
                        backend = backend,
                        scene = scene,
                        config = config,
                        resources = resources,
                        frames = frames,
                        ring = FramesInFlightRing(framesInFlight),
                        lifecycle = SwapchainLifecycle(size.first, size.second),
                    )
                presenter.recreateSwapchain()
                return presenter to null
            } catch (failure: Throwable) {
                backend.close()
                window.close()
                return null to "Vulkan presenter creation failed: ${failure.message}"
            }
        }
    }
}

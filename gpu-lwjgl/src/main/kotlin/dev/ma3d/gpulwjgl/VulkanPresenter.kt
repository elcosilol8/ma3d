package dev.ma3d.gpulwjgl

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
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
 *
 * Wave 7 frame structure: shadow cascades, GPU clustered light
 * assignment (CPU fallback declared in [clusterFallbackReason]),
 * optional persistent particles (emission + integration + compaction
 * + billboards), then either the direct opaque pass into the
 * swapchain or — when [postSettings] enables any pass and the device
 * cooperates — opaque into an HDR target, the [VulkanPostStack]
 * compute chain (decals, froxel volumetrics, SSR, TAA) and an
 * ACES/sRGB composite into the swapchain. Post/particle/profiler
 * creation failures are declared reasons with the direct path still
 * presenting, never a silent fake. Per-slot GPU timestamp profilers
 * bracket shadow/cluster/particles/opaque/post/composite and resolve
 * after the slot fence wait into [lastGpuTimings]/[profilerHistory].
 */
@Suppress("LongParameterList")
public class VulkanPresenter private constructor(
    public val window: VulkanWindow,
    private val backend: VulkanBackend,
    private val scene: PbrScene,
    private val config: SwapchainConfig,
    private val resources: VulkanSceneResources,
    private val frames: List<FrameSync>,
    private val ring: FramesInFlightRing,
    private val lifecycle: SwapchainLifecycle,
    private val postSettings: PostStackSettings = PostStackSettings(),
    private val particles: ParticleBillboardRenderer? = null,
    /** Exact driver failure when particles were requested but rejected. */
    public val particleFallbackReason: String? = null,
    private val profilers: List<VulkanGpuProfiler?> = emptyList(),
    /** Exact reason when GPU timestamp profiling is unavailable. */
    public val profilerFallbackReason: String? = null,
    private val vtSystem: VulkanMaterialVtSystem? = null,
    /** Exact driver failure when VT was requested but rejected. */
    public val vtFallbackReason: String? = null,
) : AutoCloseable {
    private var swapchain: VulkanSwapchain? = null

    /**
     * Scene rendered this frame. Starts as the creation scene;
     * [setInstanceTransforms] swaps in moved instances (same meshes /
     * materials / order) so object velocity, CSM dynamic casters and
     * VT footprints see real motion.
     */
    public var currentScene: PbrScene = scene
        private set

    /**
     * Moves instances for subsequent frames. [models] must match the
     * creation scene's instance count/order. Call between frames
     * (push constants are host-side, no GPU synchronization needed
     * beyond the usual slot fence the frame loop already waits).
     */
    public fun setInstanceTransforms(models: List<dev.ma3d.math.Mat4>) {
        check(!closed) { "presenter already closed" }
        require(models.size == scene.instances.size) {
            "models ${models.size} != instances ${scene.instances.size}"
        }
        val moved =
            scene.instances.mapIndexed { index, instance ->
                PbrInstance(
                    mesh = instance.mesh,
                    material = instance.material,
                    modelMatrix = models[index],
                    albedoMap = instance.albedoMap,
                    label = instance.label,
                    velocityKind = instance.velocityKind,
                    reactive = instance.reactive,
                    dynamicCaster = instance.dynamicCaster,
                    virtualMaterialId = instance.virtualMaterialId,
                )
            }
        currentScene =
            PbrScene(
                camera = scene.camera,
                lights = scene.lights,
                ambient = scene.ambient,
                instances = moved,
                clearColor = scene.clearColor,
                exposure = scene.exposure,
                drawSky = scene.drawSky,
                pointLights = scene.pointLights,
                spotLights = scene.spotLights,
            )
        resources.updateInstanceModels(currentScene)
    }

    /** Camera cut: next frame's TAA history is invalid everywhere. */
    public fun notifyCameraCut() {
        velocityTracker.notifyCameraCut()
        postStack?.resetHistory()
        previousViewProjection = null
    }

    private var depthTarget: VulkanImage? = null
    private var renderPass: VulkanRenderPass? = null
    private var framebuffers: List<VulkanFramebuffer> = emptyList()
    private var pipeline: VulkanGraphicsPipeline? = null
    private var renderFinishedSemaphores: List<Long> = emptyList()
    private var closed: Boolean = false
    private var postStack: VulkanPostStack? = null
    private var hdrRenderPass: VulkanRenderPass? = null
    private var hdrFramebuffer: VulkanFramebuffer? = null
    private var compositeRenderPass: VulkanRenderPass? = null
    private var compositeFramebuffers: List<VulkanFramebuffer> = emptyList()
    private var lastRenderNanos: Long = 0

    /** Exact driver failure when the post stack fell back to direct. */
    public var postFallbackReason: String? = null
        private set

    /** True when frames go through the HDR post stack. */
    public val postActive: Boolean
        get() = postStack != null

    /** True when persistent particles simulate and draw each frame. */
    public val particlesActive: Boolean
        get() = particles != null

    /** Particle dispatch accounting (emission budget, alive count). */
    public fun particleStatsDescribe(): String = particles?.describe() ?: (particleFallbackReason ?: "particles not requested")

    /** True when VT feedback/streaming records each frame. */
    public val vtActive: Boolean
        get() = vtSystem != null

    /** VT streaming accounting + last frame report. */
    public fun vtStatsDescribe(): String =
        vtSystem?.let { system ->
            system.describe() + " last=" + (system.lastReport?.describe() ?: "none")
        } ?: (vtFallbackReason ?: "virtual texturing not requested")

    /** CSM cache accounting (redrawn vs cached cascades). */
    public fun csmStatsDescribe(): String = resources.csmStatsDescribe()

    /** Object-velocity mode of the active post stack, if any. */
    public val velocityMode: VelocityMode
        get() = postStack?.velocityMode ?: VelocityMode.NO_TAA

    /** Exact reason object velocity fell back, when it did. */
    public val velocityFallbackReason: String?
        get() = postStack?.velocityFallbackReason

    /** Velocity tracker + prepass accounting. */
    public fun velocityStatsDescribe(): String =
        velocityTracker.describe() +
            (postStack?.velocityPrepass?.let { " ${it.describe()}" } ?: " prepass inactive")

    /** Clustered assignment path actually in use. */
    public val clusterAssignmentMode: ClusterAssignmentMode
        get() = resources.clusterAssignmentMode

    /** Exact driver failure when clustered assignment fell back to CPU. */
    public val clusterFallbackReason: String?
        get() = resources.clusterFallbackReason

    /** Most recent resolved GPU pass timings, when profiling works. */
    public var lastGpuTimings: GpuFrameTimings? = null
        private set

    /** Rolling GPU timing history for budget checks. */
    public val profilerHistory: ProfilerHistory = ProfilerHistory()

    public val stats: FrameStats = FrameStats()
    private val timer: FrameTimer = FrameTimer()
    private var frameIndex: Long = 0
    private val velocityTracker: SceneVelocityTracker = SceneVelocityTracker()
    private var previousViewProjection: dev.ma3d.math.Mat4? = null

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

    @Suppress("LongMethod")
    private fun buildSwapchainResources() {
        val current = swapchain ?: error("swapchain not created")
        postStack = null
        postFallbackReason = null
        var sampledDepth: VulkanImage? = null
        if (postSettings.anyPassEnabled) {
            val sampledFormat = VulkanImages.sampledDepthFormat(backend)
            if (sampledFormat == null) {
                postFallbackReason =
                    "post stack unavailable: no depth format supports " +
                    "attachment+sampled on '${backend.deviceInfo.name}'"
            } else {
                sampledDepth =
                    VulkanImages.create(
                        backend,
                        current.width,
                        current.height,
                        sampledFormat,
                        VK10.VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT or
                            VK10.VK_IMAGE_USAGE_SAMPLED_BIT,
                        "present-depth",
                    )
                val (stack, reason) =
                    VulkanPostStack.createOrNull(
                        backend,
                        current.width,
                        current.height,
                        postSettings,
                        slots = frames.size,
                    )
                postStack = stack
                postFallbackReason = reason
                if (stack == null) {
                    System.err.println("ma3d presenter: $reason; presenting direct")
                }
            }
        }
        val depth =
            sampledDepth
                ?: VulkanImages.createDepthTarget(
                    backend,
                    current.width,
                    current.height,
                    "present-depth",
                )
        depthTarget = depth
        val sceneColorFormat =
            if (postStack != null) {
                VulkanPostStack.HDR_FORMAT
            } else {
                current.negotiated.format.format
            }
        if (dynamicRendering) {
            pipeline =
                resources.createPipeline(
                    colorFormat = sceneColorFormat,
                    depthFormat = depth.format,
                    dynamicRendering = true,
                )
        } else if (postStack != null) {
            val hdrPass =
                VulkanRenderPass.create(
                    backend,
                    listOf(
                        VulkanAttachmentDesc(
                            format = VulkanPostStack.HDR_FORMAT,
                            finalLayout = VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                        ),
                        VulkanAttachmentDesc(
                            format = depth.format,
                            finalLayout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                            storeOp = dev.ma3d.renderpbr.StoreOp.STORE,
                        ),
                    ),
                )
            hdrRenderPass = hdrPass
            hdrFramebuffer =
                VulkanFramebuffer.create(
                    backend,
                    hdrPass,
                    listOf(postStack!!.hdrTarget.view, depth.view),
                    current.width,
                    current.height,
                )
            val compositePass =
                VulkanRenderPass.create(
                    backend,
                    listOf(VulkanAttachmentDesc(format = current.negotiated.format.format)),
                )
            compositeRenderPass = compositePass
            compositeFramebuffers =
                current.imageViews.map { view ->
                    VulkanFramebuffer.create(
                        backend,
                        compositePass,
                        listOf(view),
                        current.width,
                        current.height,
                    )
                }
            pipeline =
                resources.createPipeline(
                    colorFormat = sceneColorFormat,
                    depthFormat = depth.format,
                    dynamicRendering = false,
                    renderPass = hdrPass,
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
                    colorFormat = sceneColorFormat,
                    depthFormat = depth.format,
                    dynamicRendering = false,
                    renderPass = pass,
                )
        }
        renderFinishedSemaphores = current.images.map { backend.createSemaphore() }
        frameGraph =
            VulkanFrameGraphExecutor.presenterGraph(
                current.width,
                current.height,
                vtEnabled = vtSystem != null,
                particlesEnabled = particles != null,
            )
    }

    private fun destroySwapchainResources() {
        pipeline?.close()
        pipeline = null
        framebuffers.forEach { it.close() }
        framebuffers = emptyList()
        renderPass?.close()
        renderPass = null
        compositeFramebuffers.forEach { it.close() }
        compositeFramebuffers = emptyList()
        compositeRenderPass?.close()
        compositeRenderPass = null
        hdrFramebuffer?.close()
        hdrFramebuffer = null
        hdrRenderPass?.close()
        hdrRenderPass = null
        postStack?.close()
        postStack = null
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
        // The slot fence signalled, so its profiler queries from
        // frames.size frames ago are readable now.
        if (frameIndex >= frames.size) {
            profilers
                .getOrNull(activeSlot)
                ?.resolve(frameIndex - frames.size)
                ?.let { timings ->
                    lastGpuTimings = timings
                    profilerHistory.record(timings)
                }
        }
        val nowNanos = System.nanoTime()
        val dtSeconds =
            if (lastRenderNanos == 0L) {
                1f / 60f
            } else {
                ((nowNanos - lastRenderNanos) / 1_000_000_000.0).toFloat().coerceIn(0f, 0.05f)
            }
        lastRenderNanos = nowNanos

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
            currentScene = currentScene,
            aspect = currentSwapchain.width.toFloat() / currentSwapchain.height.toFloat(),
            // With the post stack the scene renders linear HDR and
            // the composite encodes; direct keeps the old behaviour.
            encodeSrgbInShader =
                postStack == null && !currentSwapchain.negotiated.format.isSrgb,
            viewportWidth = currentSwapchain.width,
            viewportHeight = currentSwapchain.height,
            shadowsEnabled = true,
            jitterNdc = postStack?.jitterNdc(frameIndex) ?: Vec2.ZERO,
        )
        backend.beginCommandBuffer(activeFrame.commandBuffer)
        val commandBuffer = activeFrame.commandBuffer
        recordFramePass(
            commandBuffer,
            currentSwapchain,
            imageIndex,
            depth,
            activePipeline,
            activeSlot,
            dtSeconds,
        )
        return submitAndPresent(commandBuffer, activeFrame, activeSlot, currentSwapchain, imageIndex)
    }

    /**
     * Records one frame: shadow, clustered assignment, particles,
     * opaque (HDR or swapchain), post chain + composite when active.
     * The dynamic direct path still records frame-graph barriers; the
     * post path transitions explicitly because its resources are not
     * in the presenter graph yet.
     */
    @Suppress("LongMethod", "CyclomaticComplexMethod", "LongParameterList")
    private fun recordFramePass(
        commandBuffer: VkCommandBuffer,
        currentSwapchain: VulkanSwapchain,
        imageIndex: Int,
        depth: VulkanImage,
        activePipeline: VulkanGraphicsPipeline,
        activeSlot: Int,
        dtSeconds: Float,
    ) {
        lastGraphBarriersRecorded = 0
        val profiler = profilers.getOrNull(activeSlot)
        profiler?.reset(commandBuffer)

        fun profiled(
            name: String,
            block: () -> Unit,
        ) {
            profiler?.beginPass(commandBuffer, name)
            block()
            profiler?.endPass(commandBuffer)
        }
        val aspect = currentSwapchain.width.toFloat() / currentSwapchain.height.toFloat()
        val jitter = postStack?.jitterNdc(frameIndex) ?: Vec2.ZERO

        fun drawParticles(
            colorFormat: Int,
            renderPass: VulkanRenderPass?,
        ) {
            particles?.recordDraw(
                commandBuffer = commandBuffer,
                colorFormat = colorFormat,
                depthFormat = depth.format,
                dynamicRendering = dynamicRendering,
                renderPass = renderPass,
                camera = currentScene.camera,
                aspect = aspect,
                jitterNdc = jitter,
            )
        }
        // VT feedback/streaming records in every path (direct too):
        // residency work is independent of the post stack.
        vtSystem?.let { system ->
            profiled("vt") {
                system.recordFrame(commandBuffer, activeSlot, vtRequests(currentSwapchain))
            }
        }
        val post = postStack
        if (post != null) {
            if (post.objectVelocityActive) {
                profiled("velocity") {
                    recordVelocityPrepass(commandBuffer, post, activeSlot, aspect)
                }
            }
            profiled("shadow") {
                resources.recordShadowPass(commandBuffer, activeSlot, dynamicRendering)
            }
            profiled("cluster") {
                resources.recordClusterAssignment(commandBuffer, activeSlot)
            }
            particles?.let { renderer ->
                profiled("particles") {
                    renderer.recordSimulate(commandBuffer, activeSlot, dtSeconds, frameIndex)
                }
            }
            profiled("opaque") {
                if (dynamicRendering) {
                    post.hdrTarget.transition(
                        commandBuffer,
                        VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    )
                    depth.transition(
                        commandBuffer,
                        VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                    )
                    VulkanPipelines.beginDynamicRendering(
                        commandBuffer,
                        post.hdrTarget.view,
                        depth.view,
                        currentSwapchain.width,
                        currentSwapchain.height,
                        clearColorArray(),
                        depthStoreOp = VK10.VK_ATTACHMENT_STORE_OP_STORE,
                    )
                    VulkanPipelines.setViewportAndScissor(
                        commandBuffer,
                        currentSwapchain.width,
                        currentSwapchain.height,
                    )
                    activePipeline.bind(commandBuffer)
                    resources.recordDraws(commandBuffer, activePipeline, activeSlot)
                    drawParticles(VulkanPostStack.HDR_FORMAT, null)
                    VulkanPipelines.endDynamicRendering(commandBuffer)
                } else {
                    hdrRenderPass!!.begin(
                        commandBuffer,
                        hdrFramebuffer!!.handle,
                        currentSwapchain.width,
                        currentSwapchain.height,
                        clearColorArray(),
                    )
                    VulkanPipelines.setViewportAndScissor(
                        commandBuffer,
                        currentSwapchain.width,
                        currentSwapchain.height,
                    )
                    activePipeline.bind(commandBuffer)
                    resources.recordDraws(commandBuffer, activePipeline, activeSlot)
                    drawParticles(VulkanPostStack.HDR_FORMAT, hdrRenderPass)
                    hdrRenderPass!!.end(commandBuffer)
                }
                post.hdrTarget.layout = VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL
                depth.layout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
            }
            // Scene exposure already applied in the PBR fragment;
            // composite exposure stays 1 to avoid double application.
            val params =
                PostFrameParams(
                    camera = currentScene.camera,
                    aspect = aspect,
                    exposure = 1f,
                    encodeSrgb = !currentSwapchain.negotiated.format.isSrgb,
                )
            profiled("post") {
                post.record(commandBuffer, activeSlot, depth, params)
            }
            profiled("composite") {
                if (dynamicRendering) {
                    recordSwapchainBarrier(
                        commandBuffer,
                        currentSwapchain.images[imageIndex],
                        VK10.VK_IMAGE_LAYOUT_UNDEFINED,
                        VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                    )
                    VulkanPipelines.beginDynamicRendering(
                        commandBuffer,
                        currentSwapchain.imageViews[imageIndex],
                        VK10.VK_NULL_HANDLE,
                        currentSwapchain.width,
                        currentSwapchain.height,
                        floatArrayOf(0f, 0f, 0f, 1f),
                    )
                    VulkanPipelines.setViewportAndScissor(
                        commandBuffer,
                        currentSwapchain.width,
                        currentSwapchain.height,
                    )
                    post.recordCompositeDraw(
                        commandBuffer,
                        activeSlot,
                        post.compositePipeline(currentSwapchain.negotiated.format.format, true),
                        params,
                    )
                    VulkanPipelines.endDynamicRendering(commandBuffer)
                    recordSwapchainBarrier(
                        commandBuffer,
                        currentSwapchain.images[imageIndex],
                        VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
                        VulkanMapping.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
                    )
                } else {
                    compositeRenderPass!!.begin(
                        commandBuffer,
                        compositeFramebuffers[imageIndex].handle,
                        currentSwapchain.width,
                        currentSwapchain.height,
                        floatArrayOf(0f, 0f, 0f, 1f),
                    )
                    VulkanPipelines.setViewportAndScissor(
                        commandBuffer,
                        currentSwapchain.width,
                        currentSwapchain.height,
                    )
                    post.recordCompositeDraw(
                        commandBuffer,
                        activeSlot,
                        post.compositePipeline(
                            currentSwapchain.negotiated.format.format,
                            false,
                            compositeRenderPass,
                        ),
                        params,
                    )
                    compositeRenderPass!!.end(commandBuffer)
                }
            }
            return
        }
        if (dynamicRendering) {
            // Barriers come from the compiled frame graph: cluster SSBO
            // upload->fragment hazard, swapchain UNDEFINED->COLOR,
            // depth UNDEFINED->DEPTH. Depth layout tracking follows the
            // graph through the binding callback. The GPU cluster
            // dispatch records its own precise barriers inside.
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
                ) +
                    listOfNotNull(
                        vtSystem?.let { system ->
                            "vtPageTable" to
                                GraphBinding.Buffer(system.pageTableHandle, system.pageTableBytes)
                        },
                        particles?.let { renderer ->
                            "particleBuffer" to
                                GraphBinding.Buffer(
                                    renderer.particleBufferHandle,
                                    renderer.particleBufferBytes,
                                )
                        },
                    ).toMap()
            // VT already recorded above (before the post/direct split).
            lastGraphBarriersRecorded +=
                executor.recordBarriersBefore(commandBuffer, "shadowCascades", bindings)
            profiled("shadow") {
                resources.recordShadowPass(
                    commandBuffer,
                    frameSlot = activeSlot,
                    dynamicRendering = true,
                    initialTransition = false,
                    finalTransition = false,
                )
            }
            lastGraphBarriersRecorded +=
                executor.recordBarriersBefore(commandBuffer, "clusterUpload", bindings)
            profiled("cluster") {
                resources.recordClusterAssignment(commandBuffer, activeSlot)
            }
            particles?.let { renderer ->
                profiled("particles") {
                    renderer.recordSimulate(commandBuffer, activeSlot, dtSeconds, frameIndex)
                }
            }
            lastGraphBarriersRecorded +=
                executor.recordBarriersBefore(commandBuffer, "opaquePbr", bindings)
            profiled("opaque") {
                VulkanPipelines.beginDynamicRendering(
                    commandBuffer,
                    currentSwapchain.imageViews[imageIndex],
                    depth.view,
                    currentSwapchain.width,
                    currentSwapchain.height,
                    clearColorArray(),
                )
                VulkanPipelines.setViewportAndScissor(
                    commandBuffer,
                    currentSwapchain.width,
                    currentSwapchain.height,
                )
                activePipeline.bind(commandBuffer)
                resources.recordDraws(commandBuffer, activePipeline, activeSlot)
                drawParticles(currentSwapchain.negotiated.format.format, null)
                VulkanPipelines.endDynamicRendering(commandBuffer)
            }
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
            profiled("shadow") {
                resources.recordShadowPass(
                    commandBuffer,
                    frameSlot = activeSlot,
                    dynamicRendering = false,
                )
            }
            profiled("cluster") {
                resources.recordClusterAssignment(commandBuffer, activeSlot)
            }
            particles?.let { renderer ->
                profiled("particles") {
                    renderer.recordSimulate(commandBuffer, activeSlot, dtSeconds, frameIndex)
                }
            }
            depth.layout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
            profiled("opaque") {
                renderPass!!.begin(
                    commandBuffer,
                    framebuffers[imageIndex].handle,
                    currentSwapchain.width,
                    currentSwapchain.height,
                    clearColorArray(),
                )
                VulkanPipelines.setViewportAndScissor(
                    commandBuffer,
                    currentSwapchain.width,
                    currentSwapchain.height,
                )
                activePipeline.bind(commandBuffer)
                resources.recordDraws(commandBuffer, activePipeline, activeSlot)
                drawParticles(currentSwapchain.negotiated.format.format, renderPass)
                renderPass!!.end(commandBuffer)
            }
            depth.layout = VK10.VK_IMAGE_LAYOUT_UNDEFINED
        }
    }

    /** Plans + records the object-velocity prepass for this frame. */
    private fun recordVelocityPrepass(
        commandBuffer: VkCommandBuffer,
        post: VulkanPostStack,
        activeSlot: Int,
        aspect: Float,
    ) {
        val currentViewProjection = VulkanClipCorrection.viewProjection(currentScene.camera, aspect)
        val plan =
            velocityTracker.planFrame(
                scene = currentScene,
                currentViewProjection = currentViewProjection,
                previousViewProjection = previousViewProjection ?: currentViewProjection,
                capabilities =
                    VelocityCapabilities(
                        velocityTargetRg16f = true,
                        objectIdAttachment = true,
                        computeShaders = true,
                        skinnedVelocity = false,
                    ),
            )
        previousViewProjection = currentViewProjection
        if (plan.draws.size > post.settings.maxVelocityObjects) {
            System.err.println(
                "ma3d presenter: velocity plan ${plan.draws.size} draws exceeds " +
                    "capacity ${post.settings.maxVelocityObjects}; camera-only this frame",
            )
            return
        }
        post.recordVelocityPrepass(
            commandBuffer = commandBuffer,
            slot = activeSlot,
            plan = plan,
            dynamicRendering = dynamicRendering,
        ) { pipeline ->
            resources.recordVelocityDraws(commandBuffer, pipeline, plan)
        }
    }

    /** Footprint feedback requests for streamed instances. */
    private fun vtRequests(currentSwapchain: VulkanSwapchain): List<VtFeedbackRequest> {
        val system = vtSystem ?: return emptyList()
        return currentScene.instances.mapNotNull { instance ->
            if (instance.virtualMaterialId < 0) return@mapNotNull null
            val material =
                system.material(instance.virtualMaterialId)
                    ?: return@mapNotNull null
            val center =
                dev.ma3d.math.Vec3(
                    instance.modelMatrix[0, 3],
                    instance.modelMatrix[1, 3],
                    instance.modelMatrix[2, 3],
                )
            val radius =
                instance.mesh.vertices.maxOfOrNull { it.position.length() } ?: 1f
            VtFeedbackPacking.footprintRequest(
                material = material,
                instanceCenter = center,
                instanceRadius = radius,
                cameraPosition = currentScene.camera.position,
                viewportHeight = currentSwapchain.height,
                fovYRadians = currentScene.camera.fovYRadians,
            )
        }
    }

    private fun recordSwapchainBarrier(
        commandBuffer: VkCommandBuffer,
        image: Long,
        oldLayout: Int,
        newLayout: Int,
    ) {
        VulkanImage.recordBarrier(
            backend,
            commandBuffer,
            image,
            VK10.VK_IMAGE_ASPECT_COLOR_BIT,
            ImageBarrierPlanner.plan(oldLayout, newLayout),
        )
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
        val clear = currentScene.clearColor
        return floatArrayOf(clear.r, clear.g, clear.b, clear.a)
    }

    /**
     * One-line-per-system wiring report for HUD/logs/capture files:
     * every wave-9 system states whether it is active or exactly why
     * it fell back.
     */
    public fun wiringReport(): String =
        listOf(
            "presenter device='$deviceName' dynamicRendering=$dynamicRendering " +
                "swapchain=$swapchainDescription frames=$framesPresented recreates=$recreates",
            "post active=$postActive ${postStack?.describe() ?: postFallbackReason ?: "direct"}",
            "velocity mode=$velocityMode ${velocityStatsDescribe()}",
            "csm ${csmStatsDescribe()}",
            "cluster mode=$clusterAssignmentMode " +
                (clusterFallbackReason ?: "gpu assignment"),
            "particles active=$particlesActive ${particleStatsDescribe()}",
            "vt active=$vtActive ${vtStatsDescribe()}",
            "graph barriersLastFrame=$lastGraphBarriersRecorded " +
                "passes=${frameGraph?.orderedPasses?.map { it.name } ?: emptyList()}",
        ).joinToString("\n")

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
        profilers.forEach { it?.close() }
        vtSystem?.close()
        particles?.close()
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
        @Suppress("LongParameterList")
        public fun create(
            scene: PbrScene,
            windowConfig: WindowConfig = WindowConfig(),
            swapchainConfig: SwapchainConfig? = null,
            framesInFlight: Int = 2,
            visible: Boolean = true,
            postSettings: PostStackSettings = PostStackSettings(),
            particleConfig: ParticleEmitterConfig? = null,
            particleOrigin: Vec3 = Vec3.ZERO,
            profilerEnabled: Boolean = true,
            vtConfig: VtPresenterConfig? = null,
        ): Pair<VulkanPresenter?, String?> {
            val (window, windowFailure) = VulkanWindow.create(windowConfig, visible)
            if (window == null) return null to windowFailure
            return createForWindow(
                window,
                scene,
                swapchainConfig,
                framesInFlight,
                postSettings,
                particleConfig,
                particleOrigin,
                profilerEnabled,
                vtConfig,
            )
        }

        @Suppress("LongParameterList", "LongMethod")
        public fun createForWindow(
            window: VulkanWindow,
            scene: PbrScene,
            swapchainConfig: SwapchainConfig? = null,
            framesInFlight: Int = 2,
            postSettings: PostStackSettings = PostStackSettings(),
            particleConfig: ParticleEmitterConfig? = null,
            particleOrigin: Vec3 = Vec3.ZERO,
            profilerEnabled: Boolean = true,
            vtConfig: VtPresenterConfig? = null,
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
            var particleRenderer: ParticleBillboardRenderer? = null
            var vtSystem: VulkanMaterialVtSystem? = null
            var slotProfilers: List<VulkanGpuProfiler?> = emptyList()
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
                val profilerResults =
                    if (profilerEnabled) {
                        List(framesInFlight) { VulkanGpuProfiler.create(backend) }
                    } else {
                        emptyList()
                    }
                slotProfilers = profilerResults.map { it.first }
                val profilerReason = profilerResults.firstNotNullOfOrNull { it.second }
                val (createdParticles, particleReason) =
                    if (particleConfig != null) {
                        ParticleBillboardRenderer.createOrNull(
                            backend,
                            particleConfig,
                            framesInFlight,
                            particleOrigin,
                        )
                    } else {
                        null to null
                    }
                particleRenderer = createdParticles
                if (particleReason != null) {
                    System.err.println("ma3d presenter: $particleReason; presenting without particles")
                }
                val (createdVt, vtReason) =
                    if (vtConfig != null) {
                        VulkanMaterialVtSystem.createOrNull(
                            backend,
                            vtConfig.materials,
                            vtConfig.pageSource,
                            framesInFlight,
                            vtConfig.settings,
                        )
                    } else {
                        null to null
                    }
                vtSystem = createdVt
                if (vtReason != null) {
                    System.err.println("ma3d presenter: $vtReason; presenting without VT")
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
                        postSettings = postSettings,
                        particles = particleRenderer,
                        particleFallbackReason = particleReason,
                        profilers = slotProfilers,
                        profilerFallbackReason = profilerReason,
                        vtSystem = vtSystem,
                        vtFallbackReason = vtReason,
                    )
                presenter.recreateSwapchain()
                return presenter to null
            } catch (failure: Throwable) {
                runCatching { vtSystem?.close() }
                runCatching { particleRenderer?.close() }
                slotProfilers.forEach { profiler -> runCatching { profiler?.close() } }
                backend.close()
                window.close()
                return null to "Vulkan presenter creation failed: ${failure.message}"
            }
        }
    }
}

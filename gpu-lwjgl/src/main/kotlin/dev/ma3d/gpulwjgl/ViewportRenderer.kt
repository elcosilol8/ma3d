package dev.ma3d.gpulwjgl

import dev.ma3d.renderpbr.BufferUsage
import dev.ma3d.renderpbr.MemoryKind
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkBufferImageCopy

/*
 * Persistent offscreen viewport renderer: the frame source the editor
 * embeds. Unlike the one-shot captures ([VulkanOffscreenRenderer],
 * [OffscreenRenderer.capture]), this keeps the device, scene resources
 * and render targets alive across frames, recreates only what a resize
 * or scene revision invalidates, and reports per-frame timing.
 *
 * Backend selection is explicit and honest: Vulkan first (lavapipe /
 * MoltenVK / real GPU), then a hidden OpenGL context, then a declared
 * unavailable result the editor turns into its software rasterizer.
 * Every failure names the backend and the reason; nothing silently
 * renders black.
 */

/** Which native backend a viewport renderer is running on. */
public enum class ViewportBackendKind {
    VULKAN,
    OPENGL,
    UNAVAILABLE,
}

/** One rendered viewport frame plus provenance. */
public data class ViewportFrame(
    public val image: RgbaImage,
    public val backend: ViewportBackendKind,
    public val deviceName: String,
    public val renderMillis: Double,
    public val drawCalls: Int,
    public val triangles: Int,
    public val sequence: Long,
    public val sceneRevision: Int,
    public val resized: Boolean,
)

/** Outcome of creating a viewport renderer. */
public sealed interface ViewportRendererResult {
    public data class Ready(
        public val renderer: ViewportRenderer,
    ) : ViewportRendererResult

    public data class Unavailable(
        public val reasons: List<String>,
    ) : ViewportRendererResult {
        public fun describe(): String = reasons.joinToString("; ")
    }
}

/** Resize policy: exact, or quantized to reduce target recreation. */
public enum class ResizePolicy {
    /** Recreate targets at the exact requested size. */
    EXACT,

    /**
     * Round target sizes up to 64px steps; the frame is cropped to the
     * requested size. Dragging a window edge then recreates targets a
     * handful of times instead of every pixel.
     */
    QUANTIZED_64,
}

public object ViewportSizingGpu {
    public const val MAX_WIDTH: Int = 3840
    public const val MAX_HEIGHT: Int = 2160
    public const val MIN_WIDTH: Int = 16
    public const val MIN_HEIGHT: Int = 16

    /** Clamps a requested size into the supported range. */
    public fun clamp(
        width: Int,
        height: Int,
    ): Pair<Int, Int> = width.coerceIn(MIN_WIDTH, MAX_WIDTH) to height.coerceIn(MIN_HEIGHT, MAX_HEIGHT)

    /** Target allocation size for a request under [policy]. */
    public fun allocationSize(
        width: Int,
        height: Int,
        policy: ResizePolicy,
    ): Pair<Int, Int> {
        val (clampedWidth, clampedHeight) = clamp(width, height)
        return when (policy) {
            ResizePolicy.EXACT -> clampedWidth to clampedHeight
            ResizePolicy.QUANTIZED_64 ->
                quantize(clampedWidth) to quantize(clampedHeight)
        }
    }

    private fun quantize(value: Int): Int = minOf(MAX_WIDTH, ((value + 63) / 64) * 64)

    /** True when [allocated] can serve [requested] without recreation. */
    public fun fits(
        allocatedWidth: Int,
        allocatedHeight: Int,
        requestedWidth: Int,
        requestedHeight: Int,
        policy: ResizePolicy,
    ): Boolean =
        when (policy) {
            ResizePolicy.EXACT ->
                allocatedWidth == requestedWidth && allocatedHeight == requestedHeight
            ResizePolicy.QUANTIZED_64 ->
                allocatedWidth >= requestedWidth &&
                    allocatedHeight >= requestedHeight &&
                    allocatedWidth - requestedWidth < 128 &&
                    allocatedHeight - requestedHeight < 128
        }
}

/**
 * Common contract. Implementations are single-threaded: the editor
 * calls [render] on its UI thread, which is also where GLFW/GL context
 * affinity lives.
 */
public interface ViewportRenderer : AutoCloseable {
    public val backendKind: ViewportBackendKind
    public val deviceName: String
    public val framesRendered: Long
    public val resizeCount: Int

    /**
     * Renders [scene] at [width]x[height]. [sceneRevision] identifies
     * the scene contents: same revision reuses uploaded resources, a new
     * revision re-uploads. Camera-only changes keep the revision.
     */
    public fun render(
        scene: PbrScene,
        sceneRevision: Int,
        width: Int,
        height: Int,
    ): ViewportFrame
}

/**
 * Vulkan implementation: persistent backend + targets + scene
 * resources. Targets are recreated on resize, resources on revision
 * change, the pipeline on either (it is tied to target formats only,
 * so resize alone keeps it).
 */
public class VulkanViewportRenderer private constructor(
    private val backend: VulkanBackend,
    private val resizePolicy: ResizePolicy,
) : ViewportRenderer {
    override val backendKind: ViewportBackendKind = ViewportBackendKind.VULKAN
    override val deviceName: String
        get() = backend.deviceInfo.name

    override var framesRendered: Long = 0L
        private set
    override var resizeCount: Int = 0
        private set

    private var closed: Boolean = false
    private var colorTarget: VulkanImage? = null
    private var depthTarget: VulkanImage? = null
    private var readbackBuffer: VulkanBuffer? = null
    private var allocatedWidth: Int = 0
    private var allocatedHeight: Int = 0
    private var colorFormat: Int = 0
    private var resources: VulkanSceneResources? = null
    private var resourcesRevision: Int = Int.MIN_VALUE
    private var pipeline: VulkanGraphicsPipeline? = null
    private var renderPass: VulkanRenderPass? = null
    private var framebuffer: VulkanFramebuffer? = null

    override fun render(
        scene: PbrScene,
        sceneRevision: Int,
        width: Int,
        height: Int,
    ): ViewportFrame {
        check(!closed) { "viewport renderer already closed" }
        val started = System.nanoTime()
        val (requestWidth, requestHeight) = ViewportSizingGpu.clamp(width, height)
        val resized = ensureTargets(requestWidth, requestHeight)
        val sceneResources = ensureResources(scene, sceneRevision)
        val color = colorTarget ?: error("color target missing after ensureTargets")
        val depth = depthTarget ?: error("depth target missing after ensureTargets")
        val readback = readbackBuffer ?: error("readback buffer missing after ensureTargets")
        val graphicsPipeline = ensurePipeline(sceneResources, depth.format)
        sceneResources.updateUniforms(
            frameSlot = 0,
            currentScene = scene,
            aspect = requestWidth.toFloat() / requestHeight.toFloat(),
            encodeSrgbInShader = !ImageBarrierPlanner.isSrgbFormat(colorFormat),
            viewportWidth = requestWidth,
            viewportHeight = requestHeight,
            shadowsEnabled = true,
        )
        val clear = scene.clearColor
        val clearColor = floatArrayOf(clear.r, clear.g, clear.b, clear.a)
        val dynamicRendering = backend.features.dynamicRendering
        backend.submitAndWait { commandBuffer ->
            sceneResources.recordShadowPass(commandBuffer, frameSlot = 0, dynamicRendering)
            sceneResources.recordClusterAssignment(commandBuffer, frameSlot = 0)
            if (dynamicRendering) {
                color.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                depth.transition(
                    commandBuffer,
                    VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                )
                VulkanPipelines.beginDynamicRendering(
                    commandBuffer,
                    color.view,
                    depth.view,
                    allocatedWidth,
                    allocatedHeight,
                    clearColor,
                )
            } else {
                color.layout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL
                depth.layout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
                val pass = renderPass ?: error("render pass missing")
                val target = framebuffer ?: error("framebuffer missing")
                pass.begin(commandBuffer, target.handle, allocatedWidth, allocatedHeight, clearColor)
            }
            VulkanPipelines.setViewportAndScissor(commandBuffer, requestWidth, requestHeight)
            graphicsPipeline.bind(commandBuffer)
            sceneResources.recordDraws(commandBuffer, graphicsPipeline, frameSlot = 0)
            if (dynamicRendering) {
                VulkanPipelines.endDynamicRendering(commandBuffer)
                color.transition(commandBuffer, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
            } else {
                renderPass?.end(commandBuffer)
            }
            recordCopyToBuffer(commandBuffer, color, readback, requestWidth, requestHeight)
        }
        val bytes = backend.readBuffer(readback, 0, requestWidth * requestHeight * 4)
        val image =
            VulkanReadback.toRgbaImage(
                bytes,
                requestWidth,
                requestHeight,
                bgra = ImageBarrierPlanner.isBgraFormat(colorFormat),
            )
        framesRendered++
        val millis = (System.nanoTime() - started) / 1_000_000.0
        return ViewportFrame(
            image = image,
            backend = backendKind,
            deviceName = deviceName,
            renderMillis = millis,
            drawCalls = scene.instances.size,
            triangles = scene.totalTriangles,
            sequence = framesRendered,
            sceneRevision = sceneRevision,
            resized = resized,
        )
    }

    private fun recordCopyToBuffer(
        commandBuffer: org.lwjgl.vulkan.VkCommandBuffer,
        color: VulkanImage,
        readback: VulkanBuffer,
        width: Int,
        height: Int,
    ) {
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
                color.handle,
                VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                readback.handle,
                region,
            )
        }
    }

    /** Returns true when targets were (re)created for this request. */
    private fun ensureTargets(
        requestWidth: Int,
        requestHeight: Int,
    ): Boolean {
        if (colorTarget != null &&
            ViewportSizingGpu.fits(
                allocatedWidth,
                allocatedHeight,
                requestWidth,
                requestHeight,
                resizePolicy,
            )
        ) {
            return false
        }
        backend.waitIdle()
        destroyTargets()
        val (allocWidth, allocHeight) =
            ViewportSizingGpu.allocationSize(requestWidth, requestHeight, resizePolicy)
        colorFormat = VulkanImages.supportedColorFormat(backend)
        colorTarget = VulkanImages.createColorTarget(backend, allocWidth, allocHeight, colorFormat)
        depthTarget = VulkanImages.createDepthTarget(backend, allocWidth, allocHeight)
        readbackBuffer =
            backend.createBuffer(
                allocWidth.toLong() * allocHeight.toLong() * 4L,
                setOf(BufferUsage.TRANSFER_DST),
                MemoryKind.HOST_COHERENT,
                "viewport-readback",
            )
        allocatedWidth = allocWidth
        allocatedHeight = allocHeight
        resizeCount++
        // Framebuffer binds target views; pipeline formats are unchanged
        // by a pure resize, so only the framebuffer is rebuilt.
        framebuffer?.close()
        framebuffer = null
        if (!backend.features.dynamicRendering) {
            val pass = ensureRenderPass(depthTarget!!.format)
            framebuffer =
                VulkanFramebuffer.create(
                    backend,
                    pass,
                    listOf(colorTarget!!.view, depthTarget!!.view),
                    allocWidth,
                    allocHeight,
                )
        }
        return true
    }

    private fun ensureRenderPass(depthFormat: Int): VulkanRenderPass {
        renderPass?.let { return it }
        val created =
            VulkanRenderPass.create(
                backend,
                listOf(
                    VulkanAttachmentDesc(
                        format = colorFormat,
                        finalLayout = VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    ),
                    VulkanAttachmentDesc(
                        format = depthFormat,
                        finalLayout = VK10.VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
                        storeOp = dev.ma3d.renderpbr.StoreOp.DONT_CARE,
                    ),
                ),
            )
        renderPass = created
        return created
    }

    private fun ensureResources(
        scene: PbrScene,
        sceneRevision: Int,
    ): VulkanSceneResources {
        val existing = resources
        if (existing != null && resourcesRevision == sceneRevision) return existing
        backend.waitIdle()
        pipeline?.close()
        pipeline = null
        existing?.close()
        val created = VulkanSceneResources.create(backend, scene, framesInFlight = 1)
        resources = created
        resourcesRevision = sceneRevision
        return created
    }

    private fun ensurePipeline(
        sceneResources: VulkanSceneResources,
        depthFormat: Int,
    ): VulkanGraphicsPipeline {
        pipeline?.let { return it }
        val dynamicRendering = backend.features.dynamicRendering
        val created =
            sceneResources.createPipeline(
                colorFormat = colorFormat,
                depthFormat = depthFormat,
                dynamicRendering = dynamicRendering,
                renderPass = if (dynamicRendering) null else ensureRenderPass(depthFormat),
            )
        pipeline = created
        return created
    }

    private fun destroyTargets() {
        framebuffer?.close()
        framebuffer = null
        readbackBuffer?.let { backend.destroyBuffer(it) }
        readbackBuffer = null
        depthTarget?.close()
        depthTarget = null
        colorTarget?.close()
        colorTarget = null
        allocatedWidth = 0
        allocatedHeight = 0
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { backend.waitIdle() }
        pipeline?.close()
        resources?.close()
        destroyTargets()
        renderPass?.close()
        backend.close()
    }

    public companion object {
        /** Creates a renderer or reports why Vulkan is unavailable. */
        public fun create(resizePolicy: ResizePolicy = ResizePolicy.QUANTIZED_64): Pair<VulkanViewportRenderer?, String?> {
            val (backend, failure) = VulkanBackend.create()
            if (backend == null) return null to (failure ?: "no usable Vulkan device")
            return VulkanViewportRenderer(backend, resizePolicy) to null
        }
    }
}

/**
 * OpenGL implementation over a hidden GLFW context + [OffscreenRenderer].
 * The fallback when Vulkan has no ICD (older laptops, some CI images).
 */
public class GlViewportRenderer private constructor(
    private val backend: GlBackend,
    private val renderer: OffscreenRenderer,
    override val deviceName: String,
) : ViewportRenderer {
    override val backendKind: ViewportBackendKind = ViewportBackendKind.OPENGL
    override var framesRendered: Long = 0L
        private set
    override var resizeCount: Int = 0
        private set

    private var closed: Boolean = false
    private var lastWidth: Int = 0
    private var lastHeight: Int = 0

    override fun render(
        scene: PbrScene,
        sceneRevision: Int,
        width: Int,
        height: Int,
    ): ViewportFrame {
        check(!closed) { "viewport renderer already closed" }
        val started = System.nanoTime()
        val (requestWidth, requestHeight) = ViewportSizingGpu.clamp(width, height)
        val resized = requestWidth != lastWidth || requestHeight != lastHeight
        if (resized) {
            renderer.resize(requestWidth, requestHeight)
            lastWidth = requestWidth
            lastHeight = requestHeight
            resizeCount++
        }
        val image = renderer.render(scene)
        framesRendered++
        return ViewportFrame(
            image = image,
            backend = backendKind,
            deviceName = deviceName,
            renderMillis = (System.nanoTime() - started) / 1_000_000.0,
            drawCalls = scene.instances.size,
            triangles = scene.totalTriangles,
            sequence = framesRendered,
            sceneRevision = sceneRevision,
            resized = resized,
        )
    }

    override fun close() {
        if (closed) return
        closed = true
        renderer.close()
        backend.close()
    }

    public companion object {
        public fun create(sampleCount: Int = 1): Pair<GlViewportRenderer?, String?> {
            val (backend, failure) = GlBackend.createHidden()
            if (backend == null) return null to (failure ?: "no OpenGL context")
            return try {
                val renderer = OffscreenRenderer(backend, 64, 64, sampleCount)
                val caps = backend.capabilities
                val description =
                    listOf(caps.renderer, caps.vendor, caps.versionString)
                        .filter { it.isNotBlank() }
                        .joinToString(" / ")
                        .ifBlank { "OpenGL ${caps.version}" }
                GlViewportRenderer(backend, renderer, description) to null
            } catch (error: Throwable) {
                backend.close()
                null to "GL viewport init failed: ${error.javaClass.simpleName}: ${error.message}"
            }
        }
    }
}

/** Backend selection with declared reasons, in preference order. */
public object ViewportRenderers {
    /**
     * Tries Vulkan, then OpenGL. [preferGl] flips the order (driver
     * debugging, MoltenVK workarounds). Unavailable carries both reasons.
     */
    public fun create(
        preferGl: Boolean = false,
        resizePolicy: ResizePolicy = ResizePolicy.QUANTIZED_64,
    ): ViewportRendererResult {
        val reasons = mutableListOf<String>()
        val attempts: List<() -> Pair<ViewportRenderer?, String?>> =
            if (preferGl) {
                listOf(
                    { GlViewportRenderer.create() },
                    { VulkanViewportRenderer.create(resizePolicy) },
                )
            } else {
                listOf(
                    { VulkanViewportRenderer.create(resizePolicy) },
                    { GlViewportRenderer.create() },
                )
            }
        for (attempt in attempts) {
            val (renderer, failure) =
                try {
                    attempt()
                } catch (error: Throwable) {
                    null to "${error.javaClass.simpleName}: ${error.message}"
                }
            if (renderer != null) return ViewportRendererResult.Ready(renderer)
            reasons += failure ?: "unknown failure"
        }
        return ViewportRendererResult.Unavailable(reasons)
    }
}

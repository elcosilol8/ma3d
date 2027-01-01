package dev.ma3d.editor.gui

import dev.ma3d.gpulwjgl.ColorTransfer
import dev.ma3d.gpulwjgl.PbrCamera
import dev.ma3d.gpulwjgl.PbrInstance
import dev.ma3d.gpulwjgl.PbrScene
import dev.ma3d.gpulwjgl.ResizePolicy
import dev.ma3d.gpulwjgl.RgbaImage
import dev.ma3d.gpulwjgl.ViewportBackendKind
import dev.ma3d.gpulwjgl.ViewportRenderer
import dev.ma3d.gpulwjgl.ViewportRendererResult
import dev.ma3d.gpulwjgl.ViewportRenderers
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import dev.ma3d.render.Mesh
import dev.ma3d.renderpbr.DirectionalLight
import dev.ma3d.renderpbr.HemisphereAmbient
import dev.ma3d.renderpbr.PbrMaterial
import kotlin.math.PI

/**
 * Real GPU frame source for the editor viewport: implements
 * [ViewportFrameSource] over gpu-lwjgl's persistent offscreen renderer
 * (Vulkan first, OpenGL fallback), converting each immutable frame
 * request — node boxes + orbit camera — into a [PbrScene] and the
 * readback pixels into a [RenderedFrame] the Compose panel blits.
 *
 * Failure policy is honest and bounded: when no device exists, or a
 * render throws (device lost, driver reset), the adapter records the
 * reason, serves frames from the deterministic software rasterizer, and
 * retries the GPU after a cooldown instead of hammering a broken
 * driver every frame. The stats overlay always names the source that
 * actually produced the frame, including the fallback reason.
 */
public class GpuViewportAdapter(
    private val preferGl: Boolean = false,
    private val resizePolicy: ResizePolicy = ResizePolicy.QUANTIZED_64,
    private val fallback: ViewportFrameSource = SoftwareFrameSource(),
    /** Frames to serve from fallback before retrying GPU creation. */
    public val retryCooldownFrames: Int = 240,
    /** Renderer factory seam for tests; production uses [ViewportRenderers]. */
    private val rendererFactory: () -> ViewportRendererResult = {
        ViewportRenderers.create(preferGl, resizePolicy)
    },
) : ViewportFrameSource {
    init {
        require(retryCooldownFrames > 0) { "retryCooldownFrames must be positive" }
    }

    private var renderer: ViewportRenderer? = null
    private var sequence: Long = 0L
    private var framesSinceFailure: Int = Int.MAX_VALUE
    private var closed: Boolean = false

    /** Last GPU failure reason, or null when the GPU path is healthy. */
    public var lastFailure: String? = null
        private set

    /** Backend that produced the most recent frame. */
    public var activeBackend: ViewportBackendKind = ViewportBackendKind.UNAVAILABLE
        private set

    public var gpuFrames: Long = 0L
        private set

    public var fallbackFrames: Long = 0L
        private set

    public var gpuAttempts: Int = 0
        private set

    /** Device name of the active GPU renderer, when one exists. */
    public val deviceName: String?
        get() = renderer?.deviceName

    /** Target recreations on the active renderer (resize evidence). */
    public val resizeCount: Int
        get() = renderer?.resizeCount ?: 0

    override val name: String
        get() {
            val active = renderer
            return if (active != null) {
                when (active.backendKind) {
                    ViewportBackendKind.VULKAN -> "gpu-vulkan (${active.deviceName})"
                    ViewportBackendKind.OPENGL -> "gpu-opengl (${active.deviceName})"
                    ViewportBackendKind.UNAVAILABLE -> "gpu-unavailable"
                }
            } else {
                val reason = lastFailure
                if (reason == null) {
                    "gpu (not yet probed)"
                } else {
                    "software-fallback ($reason)"
                }
            }
        }

    override val isGpu: Boolean
        get() = renderer != null

    override fun render(request: ViewportFrameRequest): RenderedFrame {
        check(!closed) { "GPU viewport adapter already closed" }
        val active = ensureRenderer()
        if (active == null) {
            return fallbackFrame(request)
        }
        val started = System.nanoTime()
        return try {
            val scene = GpuSceneConversion.toPbrScene(request)
            val frame =
                active.render(
                    scene = scene,
                    sceneRevision = GpuSceneConversion.contentRevision(request),
                    width = request.widthPx,
                    height = request.heightPx,
                )
            sequence++
            gpuFrames++
            activeBackend = frame.backend
            lastFailure = null
            framesSinceFailure = Int.MAX_VALUE
            RenderedFrame(
                requestId = request.requestId,
                sequence = sequence,
                widthPx = frame.image.width,
                heightPx = frame.image.height,
                pixels = frame.image.pixels,
                format = FramePixelFormat.RGBA8,
                stats =
                    FrameRenderStats(
                        renderMillis = frame.renderMillis,
                        drawCalls = frame.drawCalls,
                        triangles = frame.triangles,
                        sourceName = name,
                    ),
            )
        } catch (failure: Throwable) {
            // Device lost / driver reset / OOM: drop the renderer, serve
            // this frame from software, retry after the cooldown. The
            // editor never dies because the GPU did.
            val reason =
                "${active.backendKind} render failed: " +
                    "${failure.javaClass.simpleName}: ${failure.message}"
            System.err.println("GpuViewportAdapter: $reason")
            runCatching { active.close() }
            renderer = null
            lastFailure = reason
            framesSinceFailure = 0
            activeBackend = ViewportBackendKind.UNAVAILABLE
            val elapsed = (System.nanoTime() - started) / 1_000_000.0
            val frame = fallbackFrame(request)
            RenderedFrame(
                requestId = frame.requestId,
                sequence = frame.sequence,
                widthPx = frame.widthPx,
                heightPx = frame.heightPx,
                pixels = frame.pixels,
                stride = frame.stride,
                format = frame.format,
                stats =
                    frame.stats.copy(
                        renderMillis = frame.stats.renderMillis + elapsed,
                        sourceName = name,
                    ),
            )
        }
    }

    private fun fallbackFrame(request: ViewportFrameRequest): RenderedFrame {
        val frame = fallback.render(request)
        sequence = maxOf(sequence, frame.sequence)
        fallbackFrames++
        if (framesSinceFailure != Int.MAX_VALUE) framesSinceFailure++
        return RenderedFrame(
            requestId = frame.requestId,
            sequence = frame.sequence,
            widthPx = frame.widthPx,
            heightPx = frame.heightPx,
            pixels = frame.pixels,
            stride = frame.stride,
            format = frame.format,
            stats = frame.stats.copy(sourceName = name),
        )
    }

    private fun ensureRenderer(): ViewportRenderer? {
        renderer?.let { return it }
        if (lastFailure != null && framesSinceFailure < retryCooldownFrames) {
            return null
        }
        gpuAttempts++
        return when (val result = rendererFactory()) {
            is ViewportRendererResult.Ready -> {
                renderer = result.renderer
                activeBackend = result.renderer.backendKind
                lastFailure = null
                result.renderer
            }
            is ViewportRendererResult.Unavailable -> {
                lastFailure = result.describe()
                framesSinceFailure = 0
                activeBackend = ViewportBackendKind.UNAVAILABLE
                System.err.println("GpuViewportAdapter: no GPU viewport: ${result.describe()}")
                null
            }
        }
    }

    /** Forces the next render to retry GPU creation (device plugged in). */
    public fun retryNow() {
        framesSinceFailure = Int.MAX_VALUE
        if (renderer == null) lastFailure = null
    }

    public fun diagnostics(): String =
        "adapter backend=$activeBackend device=${deviceName ?: "none"} " +
            "gpuFrames=$gpuFrames fallbackFrames=$fallbackFrames " +
            "attempts=$gpuAttempts resizes=$resizeCount " +
            "lastFailure=${lastFailure ?: "none"}"

    override fun close() {
        if (closed) return
        closed = true
        renderer?.let { runCatching { it.close() } }
        renderer = null
        fallback.close()
    }
}

/**
 * Request -> PbrScene conversion. Pure and shared with tests: node
 * boxes become unit-cube instances (the same geometry the software
 * rasterizer draws, so GPU and fallback frames agree on layout),
 * identity colours become PBR albedo, selection becomes emissive, and
 * the orbit camera becomes the PBR camera.
 */
public object GpuSceneConversion {
    private val cubeMesh: Mesh by lazy { Mesh.cube(size = 1f) }
    private val groundMesh: Mesh by lazy { Mesh.plane(width = 28f, depth = 28f) }

    public fun toPbrScene(request: ViewportFrameRequest): PbrScene {
        val instances = mutableListOf<PbrInstance>()
        if (request.showGrid) {
            instances +=
                PbrInstance(
                    mesh = groundMesh,
                    material =
                        PbrMaterial(
                            albedo = Color(0.10f, 0.12f, 0.15f),
                            metallic = 0f,
                            roughness = 0.92f,
                        ),
                    label = "ground-grid",
                )
        }
        for (node in request.nodes) {
            instances +=
                PbrInstance(
                    mesh = cubeMesh,
                    material = materialFor(node),
                    modelMatrix = node.worldTransform.toMatrix(),
                    label = node.name,
                )
        }
        if (instances.isEmpty()) {
            // VulkanSceneResources requires at least one instance; an
            // empty scene still renders sky + ground.
            instances +=
                PbrInstance(
                    mesh = groundMesh,
                    material = PbrMaterial(albedo = Color(0.10f, 0.12f, 0.15f), roughness = 0.92f),
                    label = "ground-grid",
                )
        }
        return PbrScene(
            camera = toPbrCamera(request.camera),
            lights =
                listOf(
                    DirectionalLight(Vec3(0.55f, 1f, 0.4f), Color.WHITE, 3.0f),
                    DirectionalLight(Vec3(-0.7f, 0.35f, -0.4f), Color(0.55f, 0.7f, 1f), 1.0f),
                ),
            ambient =
                HemisphereAmbient(
                    skyColor = Vec3(0.35f, 0.45f, 0.60f),
                    groundColor = Vec3(0.12f, 0.10f, 0.09f),
                    intensity = 0.55f,
                ),
            instances = instances,
            clearColor =
                if (request.playing) {
                    Color(0.04f, 0.09f, 0.08f)
                } else {
                    Color(0.03f, 0.05f, 0.08f)
                },
            exposure = 1f,
            drawSky = true,
        )
    }

    public fun toPbrCamera(camera: OrbitCamera): PbrCamera =
        PbrCamera(
            position = camera.eye(),
            target = camera.target,
            up = Vec3.UP,
            fovYRadians = (camera.fovDegrees * PI / 180.0).toFloat(),
            near = camera.near,
            far = camera.far,
        )

    /** Material for one node box: identity colour, selection emissive. */
    public fun materialFor(node: FrameNodeBox): PbrMaterial {
        val albedo = argbToLinearColor(node.colorArgb)
        val emissive =
            when {
                node.primary -> Vec3(0.45f, 0.22f, 0.02f)
                node.selected -> Vec3(0.28f, 0.18f, 0.02f)
                node.isVolume -> Vec3(0.02f, 0.10f, 0.14f)
                else -> Vec3.ZERO
            }
        return PbrMaterial(
            albedo = albedo,
            metallic = if (node.isVolume) 0f else 0.15f,
            roughness = if (node.isVolume) 0.35f else 0.62f,
            emissive = emissive,
        )
    }

    /** Packed ARGB (sRGB bytes) to linear HDR colour. */
    public fun argbToLinearColor(argb: Int): Color {
        val r = ((argb shr 16) and 0xFF) / 255f
        val g = ((argb shr 8) and 0xFF) / 255f
        val b = (argb and 0xFF) / 255f
        val a = ((argb ushr 24) and 0xFF) / 255f
        return Color(
            ColorTransfer.srgbToLinear(r),
            ColorTransfer.srgbToLinear(g),
            ColorTransfer.srgbToLinear(b),
            a,
        )
    }

    /**
     * Content revision for GPU resource reuse: hash of everything that
     * changes uploaded instance data (nodes, grid, play state) but not
     * the camera, so orbiting never re-uploads the scene.
     */
    public fun contentRevision(request: ViewportFrameRequest): Int {
        var hash = 17
        hash = 31 * hash + if (request.showGrid) 1 else 0
        hash = 31 * hash + if (request.playing) 1 else 0
        for (node in request.nodes) {
            hash = 31 * hash + node.name.hashCode()
            hash = 31 * hash + node.colorArgb
            hash = 31 * hash + if (node.selected) 1 else 0
            hash = 31 * hash + if (node.primary) 1 else 0
            hash = 31 * hash + if (node.isVolume) 1 else 0
            val transform = node.worldTransform
            hash = 31 * hash + transform.position.x.toRawBits()
            hash = 31 * hash + transform.position.y.toRawBits()
            hash = 31 * hash + transform.position.z.toRawBits()
            hash = 31 * hash + transform.rotation.x.toRawBits()
            hash = 31 * hash + transform.rotation.y.toRawBits()
            hash = 31 * hash + transform.rotation.z.toRawBits()
            hash = 31 * hash + transform.rotation.w.toRawBits()
            hash = 31 * hash + transform.scale.x.toRawBits()
            hash = 31 * hash + transform.scale.y.toRawBits()
            hash = 31 * hash + transform.scale.z.toRawBits()
        }
        return hash
    }

    /** Converts readback pixels to a frame (shared with tests). */
    public fun frameFromImage(
        request: ViewportFrameRequest,
        image: RgbaImage,
        sequence: Long,
        sourceName: String,
        renderMillis: Double,
    ): RenderedFrame =
        RenderedFrame(
            requestId = request.requestId,
            sequence = sequence,
            widthPx = image.width,
            heightPx = image.height,
            pixels = image.pixels,
            format = FramePixelFormat.RGBA8,
            stats =
                FrameRenderStats(
                    renderMillis = renderMillis,
                    sourceName = sourceName,
                ),
        )
}

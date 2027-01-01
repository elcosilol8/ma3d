package dev.ma3d.editor.gui

import dev.ma3d.editor.GizmoMode
import dev.ma3d.gpulwjgl.PbrScene
import dev.ma3d.gpulwjgl.RgbaImage
import dev.ma3d.gpulwjgl.ViewportBackendKind
import dev.ma3d.gpulwjgl.ViewportFrame
import dev.ma3d.gpulwjgl.ViewportRenderer
import dev.ma3d.gpulwjgl.ViewportRendererResult
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * GPU viewport adapter tests with fake renderers: backend selection,
 * honest software fallback with the reason in the source name, retry
 * cooldown, device-loss recovery, scene conversion, ID picking and
 * gizmo overlay geometry. Native rendering is covered in gpu-lwjgl.
 */
public class GpuViewportAdapterTest {
    private fun request(
        requestId: Long = 1L,
        camera: OrbitCamera = OrbitCamera(),
        nodes: List<FrameNodeBox> = demoNodes(),
        width: Int = 320,
        height: Int = 240,
    ): ViewportFrameRequest =
        ViewportFrameRequest(
            requestId = requestId,
            sceneRevision = 1,
            camera = camera,
            widthPx = width,
            heightPx = height,
            densityScale = 1f,
            nodes = nodes,
            showGrid = true,
            playing = false,
        )

    private fun demoNodes(): List<FrameNodeBox> =
        listOf(
            FrameNodeBox(
                name = "Cube",
                worldTransform = Transform(position = Vec3(0f, 0.5f, 0f)),
                selected = true,
                primary = true,
                depth = 1,
                colorArgb = nodeColorArgb("Cube", selected = true, primary = true),
            ),
            FrameNodeBox(
                name = "Sphere",
                worldTransform = Transform(position = Vec3(2f, 0.5f, -1f)),
                selected = false,
                primary = false,
                depth = 1,
                colorArgb = nodeColorArgb("Sphere"),
            ),
        )

    /** Fake renderer: solid colour frames, optional failure injection. */
    private class FakeRenderer(
        override val backendKind: ViewportBackendKind = ViewportBackendKind.VULKAN,
        override val deviceName: String = "FakeGPU",
        var failOnRender: Boolean = false,
    ) : ViewportRenderer {
        override var framesRendered: Long = 0L
            private set
        override var resizeCount: Int = 0
            private set
        var closed: Boolean = false
            private set
        var lastRevision: Int = Int.MIN_VALUE
            private set
        private var lastWidth: Int = 0
        private var lastHeight: Int = 0

        override fun render(
            scene: PbrScene,
            sceneRevision: Int,
            width: Int,
            height: Int,
        ): ViewportFrame {
            if (failOnRender) throw RuntimeException("VK_ERROR_DEVICE_LOST")
            if (width != lastWidth || height != lastHeight) {
                resizeCount++
                lastWidth = width
                lastHeight = height
            }
            lastRevision = sceneRevision
            framesRendered++
            val image = RgbaImage(width, height)
            image.fill(dev.ma3d.render.Color(0.2f, 0.4f, 0.6f, 1f))
            return ViewportFrame(
                image = image,
                backend = backendKind,
                deviceName = deviceName,
                renderMillis = 1.5,
                drawCalls = scene.instances.size,
                triangles = scene.totalTriangles,
                sequence = framesRendered,
                sceneRevision = sceneRevision,
                resized = false,
            )
        }

        override fun close() {
            closed = true
        }
    }

    @Test
    public fun gpuFramesFlowThroughAdapter() {
        val fake = FakeRenderer()
        val adapter =
            GpuViewportAdapter(rendererFactory = { ViewportRendererResult.Ready(fake) })
        val frame = adapter.render(request())
        assertEquals(320, frame.widthPx)
        assertEquals(240, frame.heightPx)
        assertTrue(adapter.isGpu)
        assertEquals(ViewportBackendKind.VULKAN, adapter.activeBackend)
        assertTrue(frame.stats.sourceName.contains("gpu-vulkan"), frame.stats.sourceName)
        assertTrue(frame.stats.sourceName.contains("FakeGPU"), frame.stats.sourceName)
        assertEquals(1L, adapter.gpuFrames)
        assertEquals(0L, adapter.fallbackFrames)
        assertNull(adapter.lastFailure)
        adapter.close()
        assertTrue(fake.closed)
    }

    @Test
    public fun unavailableGpuFallsBackWithReason() {
        var attempts = 0
        val adapter =
            GpuViewportAdapter(
                retryCooldownFrames = 3,
                rendererFactory = {
                    attempts++
                    ViewportRendererResult.Unavailable(
                        listOf("no Vulkan ICD", "no GL context"),
                    )
                },
            )
        val frame = adapter.render(request())
        assertFalse(adapter.isGpu)
        assertEquals(1L, adapter.fallbackFrames)
        assertTrue(
            frame.stats.sourceName.contains("software-fallback"),
            frame.stats.sourceName,
        )
        assertTrue(frame.stats.sourceName.contains("no Vulkan ICD"), frame.stats.sourceName)
        assertNotNull(adapter.lastFailure)
        // Cooldown: next frames do not re-probe the GPU immediately.
        adapter.render(request(requestId = 2L))
        adapter.render(request(requestId = 3L))
        assertEquals(1, attempts)
        // After the cooldown the adapter retries (device may appear).
        adapter.render(request(requestId = 4L))
        adapter.render(request(requestId = 5L))
        assertTrue(attempts >= 2, "expected retry after cooldown, attempts=$attempts")
        adapter.close()
    }

    @Test
    public fun deviceLossRecoversThroughFallback() {
        val fake = FakeRenderer(failOnRender = true)
        var factoryCalls = 0
        val adapter =
            GpuViewportAdapter(
                retryCooldownFrames = 2,
                rendererFactory = {
                    factoryCalls++
                    if (factoryCalls == 1) {
                        ViewportRendererResult.Ready(fake)
                    } else {
                        ViewportRendererResult.Ready(FakeRenderer(deviceName = "RecoveredGPU"))
                    }
                },
            )
        val first = adapter.render(request())
        assertTrue(fake.closed, "failed renderer must be closed")
        assertTrue(first.stats.sourceName.contains("software-fallback"), first.stats.sourceName)
        assertTrue(
            adapter.lastFailure?.contains("DEVICE_LOST") == true,
            "failure reason recorded: ${adapter.lastFailure}",
        )
        // Cooldown frames, then a fresh renderer takes over.
        adapter.render(request(requestId = 2L))
        adapter.render(request(requestId = 3L))
        val recovered = adapter.render(request(requestId = 4L))
        assertTrue(adapter.isGpu, adapter.diagnostics())
        assertTrue(recovered.stats.sourceName.contains("RecoveredGPU"), recovered.stats.sourceName)
        assertNull(adapter.lastFailure)
        adapter.close()
    }

    @Test
    public fun sceneConversionMatchesRequest() {
        val scene = GpuSceneConversion.toPbrScene(request())
        // Ground + 2 nodes.
        assertEquals(3, scene.instances.size)
        assertEquals("ground-grid", scene.instances[0].label)
        assertEquals("Cube", scene.instances[1].label)
        // Primary selection carries emissive; plain node does not.
        assertTrue(
            scene.instances[1]
                .material.emissive
                .length() > 0f,
        )
        assertEquals(
            0f,
            scene.instances[2]
                .material.emissive
                .length(),
        )
        // Camera conversion keeps eye/target/fov.
        val camera = OrbitCamera(target = Vec3(1f, 2f, 3f), distance = 10f, fovDegrees = 60f)
        val pbrCamera = GpuSceneConversion.toPbrCamera(camera)
        assertEquals(camera.eye(), pbrCamera.position)
        assertEquals(camera.target, pbrCamera.target)
        assertEquals(60f * Math.PI.toFloat() / 180f, pbrCamera.fovYRadians, 1e-5f)
        // Empty scene still yields a renderable instance list.
        val empty = GpuSceneConversion.toPbrScene(request(nodes = emptyList()))
        assertTrue(empty.instances.isNotEmpty())
    }

    @Test
    public fun contentRevisionIgnoresCameraButTracksNodes() {
        val base = request()
        val orbited = request(camera = OrbitCamera(yawDegrees = 40f, distance = 20f))
        assertEquals(
            GpuSceneConversion.contentRevision(base),
            GpuSceneConversion.contentRevision(orbited),
            "orbiting must not re-upload the scene",
        )
        val moved =
            request(
                nodes =
                    demoNodes().mapIndexed { index, node ->
                        if (index == 0) {
                            node.copy(
                                worldTransform =
                                    Transform(position = Vec3(1f, 0.5f, 0f)),
                            )
                        } else {
                            node
                        }
                    },
            )
        assertTrue(
            GpuSceneConversion.contentRevision(base) !=
                GpuSceneConversion.contentRevision(moved),
            "moving a node must change the revision",
        )
    }

    @Test
    public fun argbConversionIsLinear() {
        val white = GpuSceneConversion.argbToLinearColor(0xFFFFFFFF.toInt())
        assertEquals(1f, white.r, 1e-6f)
        val mid = GpuSceneConversion.argbToLinearColor(0xFF808080.toInt())
        // sRGB 0.5 -> linear ~0.214.
        assertEquals(0.214f, mid.r, 0.01f)
        val black = GpuSceneConversion.argbToLinearColor(0xFF000000.toInt())
        assertEquals(0f, black.r, 1e-6f)
    }

    @Test
    public fun idPickingOcclusionAndEncoding() {
        // Round-trip the 24-bit encoding.
        for (index in listOf(0, 1, 255, 65_535, 1_000_000)) {
            assertEquals(index, PickIdEncoding.decodeArgb(PickIdEncoding.encode(index)))
        }
        assertEquals(-1, PickIdEncoding.decodeArgb(0xFF000000.toInt()))
        val camera = OrbitCamera(target = Vec3.ZERO, distance = 12f, yawDegrees = 0f, pitchDegrees = 10f)
        val nodes =
            listOf(
                FrameNodeBox(
                    name = "Front",
                    worldTransform = Transform(position = Vec3(0f, 0f, 2f), scale = Vec3(2f, 2f, 2f)),
                    selected = false,
                    primary = false,
                    depth = 1,
                    colorArgb = 0xFFFF0000.toInt(),
                ),
                FrameNodeBox(
                    name = "Back",
                    worldTransform = Transform(position = Vec3(0f, 0f, -3f), scale = Vec3(3f, 3f, 3f)),
                    selected = false,
                    primary = false,
                    depth = 1,
                    colorArgb = 0xFF00FF00.toInt(),
                ),
            )
        val buffer = IdPickBuffer(320, 240)
        val covered = buffer.render(camera, nodes)
        assertTrue(covered > 1000, "boxes cover pixels: $covered")
        // Centre pixel belongs to the front box (occlusion).
        assertEquals(0, buffer.pick(160, 120))
        // Corner is background; radius search finds nothing there either.
        assertEquals(-1, buffer.pick(2, 2))
        assertEquals(-1, buffer.pickWithRadius(2, 2, 4))
        val coverage = buffer.coverageByNode(2)
        assertTrue(coverage[0] > 0)
        assertNotNull(buffer.boundsOf(0))
        assertNull(buffer.boundsOf(7))
        assertTrue(buffer.depthAt(160, 120) < buffer.depthAt(2, 2))
    }

    @Test
    public fun gizmoOverlayGeometryAndHitTest() {
        val camera = OrbitCamera(target = Vec3.ZERO, distance = 12f, yawDegrees = -30f, pitchDegrees = 20f)
        val translate =
            GizmoOverlayGeometry.build(
                camera = camera,
                pivot = Vec3.ZERO,
                mode = GizmoMode.TRANSLATE,
                viewportWidth = 800f,
                viewportHeight = 600f,
            )
        assertNotNull(translate)
        assertEquals(3, translate.quads.size)
        assertTrue(translate.segments.size >= 6)
        // Centre hits CENTER; far away hits nothing.
        assertEquals(
            GizmoHandle.CENTER,
            translate.hitTest(translate.centreX, translate.centreY),
        )
        assertEquals(GizmoHandle.NONE, translate.hitTest(5f, 5f))
        // A point on the X axis segment hits AXIS_X (or its plane quad).
        val xSegment = translate.segments.first { it.handle == GizmoHandle.AXIS_X }
        val midX = (xSegment.x0 + xSegment.x1) * 0.5f
        val midY = (xSegment.y0 + xSegment.y1) * 0.5f
        val hit = translate.hitTest(midX, midY, thresholdPx = 6f)
        assertTrue(
            hit == GizmoHandle.AXIS_X || hit == GizmoHandle.PLANE_XY || hit == GizmoHandle.PLANE_XZ,
            "mid X axis hit: $hit",
        )
        // Rotate mode builds three rings, no plane quads.
        val rotate =
            GizmoOverlayGeometry.build(
                camera = camera,
                pivot = Vec3.ZERO,
                mode = GizmoMode.ROTATE,
                viewportWidth = 800f,
                viewportHeight = 600f,
                ringSegments = 32,
            )
        assertNotNull(rotate)
        assertTrue(rotate.quads.isEmpty())
        assertEquals(3 * 32, rotate.segments.size)
        // Active handle is highlighted white.
        val active =
            GizmoOverlayGeometry.build(
                camera = camera,
                pivot = Vec3.ZERO,
                mode = GizmoMode.TRANSLATE,
                viewportWidth = 800f,
                viewportHeight = 600f,
                activeHandle = GizmoHandle.AXIS_Y,
            )
        assertNotNull(active)
        assertTrue(
            active.segments
                .filter { it.handle == GizmoHandle.AXIS_Y }
                .all { it.colorArgb == GizmoOverlayGeometry.COLOR_ACTIVE },
        )
    }
}

package dev.ma3d.editor.gui

import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

public class ViewportFrameTest {
    private fun request(
        id: Long = 1L,
        width: Int = 320,
        height: Int = 240,
        camera: OrbitCamera = OrbitCamera(),
    ): ViewportFrameRequest {
        val state = EditorGuiState()
        return ViewportFrameRequest(
            requestId = id,
            sceneRevision = 0,
            camera = camera,
            widthPx = width,
            heightPx = height,
            densityScale = 1f,
            nodes = frameNodeBoxes(state.session.scene.root, state.selection()),
            showGrid = true,
            playing = false,
        )
    }

    @Test
    public fun softwareSourceRendersDeterministicFrame() {
        val source = SoftwareFrameSource()
        val first = source.render(request())
        val second = source.render(request(id = 2L))
        assertEquals(320, first.widthPx)
        assertEquals(240, first.heightPx)
        assertEquals(first.checksum(), second.checksum())
        assertTrue(first.stats.triangles > 100, "triangles=${first.stats.triangles}")
        assertTrue(first.stats.drawCalls > 10)
        // The frame is not a flat colour: sky, ground and boxes differ.
        val colours = mutableSetOf<Int>()
        for (y in 0 until first.heightPx step 8) {
            for (x in 0 until first.widthPx step 8) {
                colours.add(first.argbAt(x, y))
            }
        }
        assertTrue(colours.size > 12, "only ${colours.size} colours sampled")
    }

    @Test
    public fun cameraMoveChangesFrame() {
        val source = SoftwareFrameSource()
        val first = source.render(request())
        val moved =
            source.render(
                request(id = 2L, camera = OrbitCamera(yawDegrees = 40f, pitchDegrees = 10f)),
            )
        assertTrue(first.differenceRatio(moved) > 0.05f)
        assertTrue(first.checksum() != moved.checksum())
    }

    @Test
    public fun frameFormatConversion() {
        // BGRA frame with stride padding.
        val stride = 2 * 4 + 4
        val pixels = ByteArray(stride * 2)
        // Pixel (0,0): B=10,G=20,R=30,A=255. Pixel (1,0): B=40,G=50,R=60,A=128.
        pixels[0] = 10
        pixels[1] = 20
        pixels[2] = 30
        pixels[3] = 255.toByte()
        pixels[4] = 40
        pixels[5] = 50
        pixels[6] = 60
        pixels[7] = 128.toByte()
        val frame =
            RenderedFrame(
                requestId = 1L,
                sequence = 1L,
                widthPx = 2,
                heightPx = 2,
                pixels = pixels,
                stride = stride,
                format = FramePixelFormat.BGRA8,
            )
        assertEquals(0xFF1E140A.toInt(), frame.argbAt(0, 0))
        val rgba = frame.toRgbaBytes()
        assertEquals(30, rgba[0].toInt() and 0xFF)
        assertEquals(10, rgba[2].toInt() and 0xFF)
        assertEquals(2 * 2 * 4, rgba.size)
    }

    @Test
    public fun mailboxDropsStaleFrames() {
        val mailbox = FrameMailbox()
        val firstRequest = mailbox.beginRequest(320, 240)
        val secondRequest = mailbox.beginRequest(640, 480)

        fun frame(requestId: Long): RenderedFrame =
            RenderedFrame(
                requestId = requestId,
                sequence = requestId,
                widthPx = 4,
                heightPx = 4,
                pixels = ByteArray(4 * 4 * 4),
                stats = FrameRenderStats(renderMillis = 2.0),
            )
        assertFalse(mailbox.offer(frame(firstRequest)))
        assertEquals(1, mailbox.droppedStaleFrames)
        assertTrue(mailbox.offer(frame(secondRequest)))
        assertEquals(1L, mailbox.acceptedFrames)
        assertFalse(mailbox.isWaiting)
        assertTrue(mailbox.isStaleSize)
        assertEquals(listOf(2.0), mailbox.frameTimes())
    }

    @Test
    public fun viewportSizingDpiAndCaps() {
        val normal = ViewportSizing.physicalSize(800f, 600f, densityScale = 2f)
        assertEquals(1600, normal.widthPx)
        assertEquals(1200, normal.heightPx)
        val scaled =
            ViewportSizing.physicalSize(800f, 600f, densityScale = 2f, renderScale = 0.5f)
        assertEquals(800, scaled.widthPx)
        val capped = ViewportSizing.physicalSize(4000f, 3000f, densityScale = 2f)
        assertTrue(capped.widthPx <= ViewportSizing.MAX_FRAME_WIDTH)
        assertTrue(capped.heightPx <= ViewportSizing.MAX_FRAME_HEIGHT)
        // Aspect preserved under the cap.
        assertEquals(4f / 3f, capped.widthPx.toFloat() / capped.heightPx, 0.01f)
        val fit = ViewportSizing.fitRect(800f, 600f, 1600, 900)
        assertEquals(800f, fit[2], 0.01f)
        assertEquals(450f, fit[3], 0.01f)
        assertEquals(75f, fit[1], 0.01f)
    }

    @Test
    public fun frameTimeStatsAndBudgets() {
        val summary = FrameTimeStats.summarize(listOf(8.0, 9.0, 10.0, 30.0, 8.5))
        assertEquals(5, summary.count)
        assertEquals(30.0, summary.maxMillis, 0.001)
        assertTrue(summary.p95Millis >= 10.0)
        assertEquals(
            FrameTimeStats.BudgetVerdict.COMFORTABLE,
            FrameTimeStats.verdict(5.0, 16.7),
        )
        assertEquals(
            FrameTimeStats.BudgetVerdict.OVER_BUDGET,
            FrameTimeStats.verdict(20.0, 16.7),
        )
        assertEquals(
            FrameTimeStats.BudgetVerdict.SEVERE,
            FrameTimeStats.verdict(60.0, 16.7),
        )
        assertEquals(1, FrameTimeStats.hitchCount(listOf(8.0, 20.0, 9.0), 16.7))
    }

    @Test
    public fun bridgeRendersOnDemandAndCaches() {
        val state = EditorGuiState()
        val bridge = state.viewportBridge
        assertTrue(bridge.renderIfNeeded(state, 640f, 480f, 1f))
        val frame = bridge.mailbox.latest
        assertNotNull(frame)
        assertEquals(640, frame.widthPx)
        // Same state again: no new frame.
        assertFalse(bridge.renderIfNeeded(state, 640f, 480f, 1f))
        // Camera move: new frame.
        state.setCamera(state.camera.orbit(10f, 0f))
        assertTrue(bridge.renderIfNeeded(state, 640f, 480f, 1f))
        // Resize: new frame at the new size.
        assertTrue(bridge.renderIfNeeded(state, 800f, 600f, 1f))
        assertEquals(800, bridge.mailbox.latest?.widthPx)
        assertFalse(bridge.mailbox.isStaleSize)
    }

    @Test
    public fun bridgeSurvivesBrokenSource() {
        val state = EditorGuiState()
        val broken =
            object : ViewportFrameSource {
                override val name: String = "broken-gpu"
                override val isGpu: Boolean = true

                override fun render(request: ViewportFrameRequest): RenderedFrame = throw IllegalStateException("device lost")
            }
        state.viewportBridge.connectSource(broken)
        assertFalse(state.viewportBridge.renderIfNeeded(state, 320f, 240f, 1f))
        assertTrue(state.viewportBridge.lastError?.contains("device lost") == true)
        // Reconnecting the software source recovers.
        state.viewportBridge.connectSource(SoftwareFrameSource())
        assertTrue(state.viewportBridge.renderIfNeeded(state, 320f, 240f, 1f))
        assertEquals(null, state.viewportBridge.lastError)
    }

    @Test
    public fun nodeBoxesSnapshotSelection() {
        val state = EditorGuiState()
        val boxes = frameNodeBoxes(state.session.scene.root, state.selection())
        assertTrue(boxes.size > 20)
        val primary = boxes.first { it.primary }
        assertEquals("Player", primary.name)
        assertEquals(0xFFF0A840.toInt(), primary.colorArgb)
        // Identity colours are stable.
        assertEquals(nodeColorArgb("Crate_A"), nodeColorArgb("Crate_A"))
        assertTrue(nodeColorArgb("Crate_A") != nodeColorArgb("Barrel"))
    }

    @Test
    public fun requestLogicalSize() {
        val request =
            ViewportFrameRequest(
                requestId = 1L,
                sceneRevision = 0,
                camera = OrbitCamera(),
                widthPx = 1600,
                heightPx = 1200,
                densityScale = 2f,
                nodes =
                    listOf(
                        FrameNodeBox("A", Transform(position = Vec3.ZERO), false, false, 1, 0),
                    ),
                showGrid = true,
                playing = false,
            )
        assertEquals(800f, request.widthDp, 0.001f)
        assertEquals(600f, request.heightDp, 0.001f)
    }
}

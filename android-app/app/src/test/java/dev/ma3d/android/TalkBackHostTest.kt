package dev.ma3d.android

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class TalkBackHostTest {
    private fun host(language: String = "en"): Pair<DemoScene, TalkBackHost> {
        val scene = DemoScene()
        scene.resize(1080, 600)
        val host = TalkBackHost(scene, TalkBackStrings.forLanguage(language))
        host.refresh(1080, 600, density = 2f)
        return scene to host
    }

    @Test
    public fun treeHasHeadingStatusButtonsAndSlider() {
        val (_, host) = host()
        val ids = host.focusOrder().map { it.id }
        assertEquals(
            listOf(
                DemoSemantics.HEADING_ID,
                DemoSemantics.STATUS_ID,
                DemoSemantics.BURST_ID,
                DemoSemantics.PAUSE_ID,
                DemoSemantics.ZOOM_ID,
            ),
            ids,
        )
        assertTrue(host.audit(density = 2f).isEmpty(), host.audit(2f).toString())
        val slider = host.node(DemoSemantics.ZOOM_ID)!!
        val fields = TalkBackBridge.fieldsFor(slider)
        assertEquals("android.widget.SeekBar", fields.className)
        assertTrue("scroll_forward" in fields.actions)
    }

    @Test
    public fun clickActionsMutateSceneAndAnnounce() {
        val (scene, host) = host()
        val burst = host.performAction(DemoSemantics.BURST_ID, TalkBackAction.CLICK)
        assertTrue(burst.handled)
        assertEquals(1, scene.burstCount)
        assertEquals("Burst", host.nextAnnouncement()?.text)

        val pause = host.performAction(DemoSemantics.PAUSE_ID, TalkBackAction.CLICK)
        assertTrue(pause.handled)
        assertTrue(scene.paused)
        val announcement = host.nextAnnouncement()
        assertEquals("Paused", announcement?.text)
        assertEquals(AnnouncementPoliteness.ASSERTIVE, announcement?.politeness)

        host.refresh(1080, 600, density = 2f)
        // Burst/zoom disabled while paused; pause becomes Resume.
        assertFalse(host.performAction(DemoSemantics.BURST_ID, TalkBackAction.CLICK).handled)
        assertEquals("Resume", host.node(DemoSemantics.PAUSE_ID)?.label)
    }

    @Test
    public fun sliderScrollAndSetProgressAdjustZoom() {
        val (scene, host) = host()
        val before = scene.zoomPercent()
        assertTrue(
            host.performAction(DemoSemantics.ZOOM_ID, TalkBackAction.SCROLL_FORWARD).handled,
        )
        assertEquals(before + 10f, scene.zoomPercent(), 0.01f)
        assertTrue(
            host
                .performAction(
                    DemoSemantics.ZOOM_ID,
                    TalkBackAction.SET_PROGRESS,
                    progressPercent = 100f,
                ).handled,
        )
        assertEquals(100f, scene.zoomPercent(), 0.01f)
        // Rapid zoom announcements coalesce into one.
        assertEquals(1, host.pendingAnnouncements)
        assertTrue(host.nextAnnouncement()?.text?.contains("100") == true)
    }

    @Test
    public fun focusMovesWrapsAndSurvivesRefresh() {
        val (_, host) = host()
        assertEquals(
            DemoSemantics.HEADING_ID,
            host.moveFocus(forward = true),
        )
        assertEquals(DemoSemantics.STATUS_ID, host.moveFocus(forward = true))
        host.performAction(DemoSemantics.ZOOM_ID, TalkBackAction.ACCESSIBILITY_FOCUS)
        assertEquals(DemoSemantics.ZOOM_ID, host.focusedNodeId)
        assertEquals(DemoSemantics.HEADING_ID, host.moveFocus(forward = true))
        assertEquals(DemoSemantics.ZOOM_ID, host.moveFocus(forward = false))
        host.refresh(1080, 600, density = 2f)
        assertEquals(DemoSemantics.ZOOM_ID, host.focusedNodeId)
        // Pausing disables zoom under focus: focus falls back, not nowhere.
        host.performAction(DemoSemantics.PAUSE_ID, TalkBackAction.CLICK)
        host.refresh(1080, 600, density = 2f)
        assertTrue(host.focusedNodeId != DemoSemantics.ZOOM_ID)
        assertTrue(host.focusedNodeId != null)
    }

    @Test
    public fun spanishTreeAndStatus() {
        val (scene, host) = host("es-AR")
        assertEquals("Explosión", host.node(DemoSemantics.BURST_ID)?.label)
        assertEquals("Pausar", host.node(DemoSemantics.PAUSE_ID)?.label)
        val status = DemoSemantics.statusText(scene, host.strings)
        assertTrue(status.contains("cuerpos"), status)
        assertTrue(status.contains("por ciento"), status)
    }

    @Test
    public fun unknownNodesAndActionsRefuse() {
        val (_, host) = host()
        assertFalse(host.performAction("nope", TalkBackAction.CLICK).handled)
        assertFalse(
            host.performAction(DemoSemantics.HEADING_ID, TalkBackAction.CLICK).handled,
        )
        assertNull(host.node("nope"))
        assertEquals(
            DemoSemantics.BURST_ID,
            DemoSemantics.nodeId(DemoSemantics.virtualId(DemoSemantics.BURST_ID)!!),
        )
    }
}

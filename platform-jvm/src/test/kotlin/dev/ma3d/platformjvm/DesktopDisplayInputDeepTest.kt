package dev.ma3d.platformjvm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class DesktopDisplayInputDeepTest {
    private val primary =
        MonitorModel("main", 1920, 1080, refreshRateHz = 144f, scaleFactor = 1f, isPrimary = true)
    private val secondary =
        MonitorModel(
            "side",
            2560,
            1440,
            refreshRateHz = 60f,
            scaleFactor = 2f,
            xOffsetPixels = 1920,
            yOffsetPixels = -200,
        )
    private val layout = MonitorLayout(listOf(primary, secondary))

    @Test
    public fun monitorAtAndWindowOwnership() {
        assertEquals("main", layout.monitorAt(100, 100).id)
        assertEquals("side", layout.monitorAt(2000, 0).id)
        assertEquals("main", layout.monitorAt(-5000, 100).id)
        val spanning = DesktopRect(x = 1800, y = 0, width = 600, height = 600)
        assertEquals("side", layout.monitorForWindow(spanning).id)
        assertEquals(DesktopRect(0, -200, 4480, 1440), layout.virtualBounds())
    }

    @Test
    public fun restoreWindowFromDisconnectedMonitor() {
        val savedOnGoneMonitor = DesktopRect(x = 6000, y = 3000, width = 800, height = 600)
        val restored = layout.restoreWindowRect(savedOnGoneMonitor)
        assertTrue(layout.rectOf(primary).contains(restored.x, restored.y))
        assertEquals(800, restored.width)
        val stillVisible = DesktopRect(x = 100, y = 100, width = 800, height = 600)
        assertEquals(stillVisible, layout.restoreWindowRect(stillVisible))
        val clamped =
            DesktopRect(x = 1900, y = 1000, width = 400, height = 400)
                .clampedInside(layout.rectOf(primary))
        assertEquals(1520, clamped.x)
        assertEquals(680, clamped.y)
    }

    @Test
    public fun dpiConversionAcrossMonitors() {
        assertEquals(400, layout.logicalToPhysical(200, secondary))
        assertEquals(200, layout.physicalToLogical(400, secondary))
        assertEquals(200, layout.logicalToPhysical(200, primary))
    }

    @Test
    public fun displayModeChoice() {
        val modes =
            listOf(
                DisplayMode(1920, 1080, 60f),
                DisplayMode(1920, 1080, 144f, isNative = true),
                DisplayMode(2560, 1440, 60f),
                DisplayMode(1280, 720, 60f),
            )
        assertEquals(
            144f,
            DisplayModeNegotiation.choose(modes, 1920, 1080).refreshRateHz,
        )
        assertEquals(
            2560,
            DisplayModeNegotiation.choose(modes, 2000, 1200).widthPixels,
        )
        assertEquals(
            2560,
            DisplayModeNegotiation.choose(modes, 3840, 2160).widthPixels,
        )
    }

    @Test
    public fun framePacingAlignmentAndVrr() {
        assertEquals(72.0, DisplayModeNegotiation.alignedSimulationRate(144f, targetHz = 72.0))
        assertEquals(60.0, DisplayModeNegotiation.alignedSimulationRate(144f, targetHz = 60.0))
        assertEquals(60.0, DisplayModeNegotiation.alignedSimulationRate(120f, targetHz = 60.0))
        assertTrue(DisplayModeNegotiation.insideVrrWindow(90.0, minHz = 48f, maxHz = 144f))
        assertFalse(DisplayModeNegotiation.insideVrrWindow(200.0, minHz = 48f, maxHz = 144f))
        val cap = DisplayModeNegotiation.vrrFrameCap(144f)
        assertTrue(cap < 144.0 && cap > 135.0, "cap=$cap")
    }

    @Test
    public fun imeCompositionLifecycle() {
        val ime = ImeModel()
        ime.onPreedit("にほ", cursor = 2)
        assertTrue(ime.isComposing)
        ime.onBackspace()
        assertEquals("に", ime.composition.preedit)
        ime.onPreedit("日本", cursor = 2)
        assertEquals("日本", ime.onCommit())
        assertFalse(ime.isComposing)
        ime.onPreedit("ご", cursor = 1)
        ime.onCancel()
        assertEquals("日本", ime.composition.committed)
        ime.onBackspace()
        assertEquals("日", ime.composition.committed)
    }

    @Test
    public fun deadKeysCompose() {
        val composer = DeadKeyComposer()
        assertEquals("", composer.feed('´'))
        assertTrue(composer.isPending)
        assertEquals("é", composer.feed('e'))
        assertEquals("", composer.feed('~'))
        assertEquals("ñ", composer.feed('n'))
        assertEquals("", composer.feed('´'))
        assertEquals("´x", composer.feed('x'))
        assertEquals("", composer.feed('^'))
        assertEquals("^", composer.flush())
        assertEquals("a", composer.feed('a'))
    }

    @Test
    public fun inputRoutingAndEscapePriority() {
        val router = InputRouter()
        assertTrue(router.gameplayReceivesKeys())
        router.textFieldFocused = true
        assertEquals(InputRoute.TEXT_FIELD, router.route())
        assertFalse(router.gameplayReceivesKeys())
        router.ime.onPreedit("か", cursor = 1)
        assertEquals(InputRoute.IME_COMPOSITION, router.route())
        assertEquals(InputRoute.IME_COMPOSITION, router.onEscape())
        assertEquals(InputRoute.TEXT_FIELD, router.route())
        assertEquals(InputRoute.TEXT_FIELD, router.onEscape())
        assertEquals(InputRoute.GAMEPLAY, router.route())
        assertEquals(InputRoute.GAMEPLAY, router.onEscape())
    }

    @Test
    public fun pointerConfinementAndCursorVisibility() {
        val confinement = PointerConfinement(DesktopRect(0, 0, 100, 100))
        assertEquals(49 to 0, confinement.applyDelta(500, 0))
        assertEquals(99, confinement.cursorX)
        confinement.capture()
        assertEquals(500 to -500, confinement.applyDelta(500, -500))
        confinement.release()

        val cursor = CursorVisibility(hideAfterIdleMillis = 3000L)
        assertTrue(cursor.isVisible(nowMillis = 0L))
        cursor.setGameplayActive(true)
        assertFalse(cursor.isVisible(nowMillis = 0L))
        cursor.onMouseMoved(nowMillis = 1000L)
        assertTrue(cursor.isVisible(nowMillis = 2000L))
        assertFalse(cursor.isVisible(nowMillis = 5000L))
        cursor.setGameplayActive(false)
        assertTrue(cursor.isVisible(nowMillis = 999_999L))
    }
}

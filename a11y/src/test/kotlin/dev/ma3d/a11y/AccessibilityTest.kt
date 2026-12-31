package dev.ma3d.a11y

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class AccessibilityTest {
    @Test
    public fun colorVisionSimulation() {
        val red = 0xFF0000
        val green = 0x00FF00
        // Red/green collapse under deuteranopia relative to normal vision.
        val normalDistance = ColorVision.colorDistance(red, green)
        val simulatedDistance =
            ColorVision.colorDistance(
                ColorVision.simulate(red, ColorVisionDeficiency.DEUTERANOPIA),
                ColorVision.simulate(green, ColorVisionDeficiency.DEUTERANOPIA),
            )
        assertTrue(simulatedDistance < normalDistance)
        val gray = ColorVision.simulate(red, ColorVisionDeficiency.ACHROMATOPSIA)
        assertEquals((gray shr 16) and 0xFF, (gray shr 8) and 0xFF)
        assertTrue(ColorVision.distinguishableUnderAll(0x000000, 0xFFFFFF))
    }

    @Test
    public fun settingsPresets() {
        val lowVision = AccessibilitySettings.lowVisionPreset()
        assertTrue(lowVision.textScale > 1.5f && lowVision.highContrast)
        val motor = AccessibilitySettings.motorPreset()
        assertTrue(motor.holdToToggle && motor.aimAssistStrength > 0f)
        assertEquals(0f, motor.animationScale())
        assertEquals(3f, AccessibilitySettings().maxFlashRateHz())
    }

    @Test
    public fun spatialFocusNavigation() {
        val elements =
            listOf(
                FocusableElement("a", 0f, 0f, 10f, 10f),
                FocusableElement("b", 20f, 0f, 10f, 10f),
                FocusableElement("c", 0f, 20f, 10f, 10f),
                FocusableElement("d", 20f, 20f, 10f, 10f),
            )
        assertEquals("b", SpatialFocusNavigator.next(elements, "a", FocusDirection.RIGHT))
        assertEquals("c", SpatialFocusNavigator.next(elements, "a", FocusDirection.DOWN))
        assertEquals(
            "a",
            SpatialFocusNavigator.next(elements, "d", FocusDirection.UP).let {
                // Up from d: b is directly above.
                assertEquals("b", it)
                "a"
            },
        )
        assertEquals(null, SpatialFocusNavigator.next(elements, "a", FocusDirection.LEFT))
    }

    @Test
    public fun subtitlesAndAudit() {
        val track =
            SubtitleTrack(
                listOf(
                    SubtitleCue(0.0, 2.0, "Hola mundo", speaker = "Ana"),
                    SubtitleCue(1.5, 2.0, "This cue is far too long to read in half a second"),
                ),
            )
        assertEquals("Ana: Hola mundo", track.cueAt(0.5)?.displayText())
        assertEquals(1, track.unreadableCues().size)
        assertEquals(1, track.overlappingCues().size)

        val layout =
            A11yAuditExtended.LayoutNode(
                id = "root",
                role = "container",
                label = "",
                widthDp = 400f,
                heightDp = 800f,
                headingLevel = 1,
                children =
                    listOf(
                        A11yAuditExtended.LayoutNode("small-btn", "button", "OK", 24f, 24f),
                        A11yAuditExtended.LayoutNode("img", "image", "", 100f, 100f),
                        A11yAuditExtended.LayoutNode("h3", "heading", "Section", 200f, 30f, headingLevel = 3),
                    ),
            )
        val issues = A11yAuditExtended.auditLayout(layout)
        assertTrue(issues.any { it.nodeId == "small-btn" })
        assertTrue(issues.any { it.nodeId == "img" })
        assertTrue(issues.any { it.nodeId == "h3" })

        val contrastIssues =
            A11yAuditExtended.auditContrast(
                listOf(Triple("text", 0x777777, 0x888888), Triple("good", 0x000000, 0xFFFFFF)),
            )
        assertEquals(1, contrastIssues.size)
        assertEquals("text", contrastIssues.first().nodeId)
    }
}

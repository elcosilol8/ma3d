package dev.ma3d.sample.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UiHudTest {
    @Test fun `ui sample scores and passes a11y`() {
        val report = runUiSample()
        // 12 taps * 10 + bonuses at tap 5 and 10 = 120 + 100
        assertEquals(220L, report.score)
        assertEquals(0, report.a11yIssues)
        assertEquals(listOf("play", "save"), report.focusOrder)
        assertTrue(report.joystick.first > 0f)
    }
}

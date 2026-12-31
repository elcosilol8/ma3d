package dev.ma3d.sample.slice

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class VerticalSliceTest {
    @Test fun `slice runs end to end deterministically`() {
        val first = runSlice(ticks = 600)
        val second = runSlice(ticks = 600)
        assertEquals(1L, first.pickups)
        assertEquals(100L, first.hudScore)
        assertEquals(3.0, first.speedBeforeReload)
        assertEquals(6.0, first.speedAfterReload)
        assertTrue("pickups" in first.hotReloadPreserved)
        assertTrue(first.characterEnd.z < -20f, "character should travel far, got ${first.characterEnd}")
        assertTrue(first.editorRoundTripExact)
        assertTrue(first.audioPeak > 0f)
        assertEquals(first.frameHash, second.frameHash)
        assertEquals(first.characterEnd, second.characterEnd)
    }
}

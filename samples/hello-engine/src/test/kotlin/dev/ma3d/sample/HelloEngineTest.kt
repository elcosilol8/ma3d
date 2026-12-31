package dev.ma3d.sample

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HelloEngineTest {
    @Test fun `same seed same hash`() {
        val first = HelloEngine.run(seed = 42, ticks = 600)
        val second = HelloEngine.run(seed = 42, ticks = 600)
        assertEquals(first.stateHash, second.stateHash)
        assertEquals(first, second)
        assertEquals(600L, first.ticks)
        assertEquals(HelloEngine.ENTITY_COUNT, first.entityCount)
        assertEquals(10, first.framesSubmitted)
        assertEquals(10 * HelloEngine.ENTITY_COUNT, first.drawCommands)
    }

    @Test fun `different seed different hash`() {
        val a = HelloEngine.run(seed = 42, ticks = 120)
        val b = HelloEngine.run(seed = 43, ticks = 120)
        assertTrue(a.stateHash != b.stateHash)
    }
}

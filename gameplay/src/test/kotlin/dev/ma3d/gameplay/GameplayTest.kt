package dev.ma3d.gameplay

import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class GameplayTest {
    @Test
    public fun locomotionTransitionsAndBlends() {
        val animator = LocomotionAnimator()
        animator.update(0f, grounded = true, dtSeconds = 0.1f)
        assertEquals(LocomotionState.IDLE, animator.state)
        animator.update(2f, grounded = true, dtSeconds = 0.1f)
        assertEquals(LocomotionState.WALK, animator.state)
        repeat(30) { animator.update(6f, grounded = true, dtSeconds = 0.1f) }
        assertEquals(LocomotionState.RUN, animator.state)
        assertTrue(animator.weightOf(LocomotionState.RUN) > 0.9f)
        animator.update(6f, grounded = false, dtSeconds = 0.1f)
        assertEquals(LocomotionState.AIRBORNE, animator.state)
    }

    @Test
    public fun pickupCollectsOnceAndRespawns() {
        val pickup = Pickup(Vec3(0f, 1f, 0f), radius = 1f, respawnSeconds = 1f)
        assertFalse(pickup.tryCollect(Vec3(5f, 1f, 0f)))
        assertTrue(pickup.tryCollect(Vec3(0.5f, 1f, 0f)))
        assertFalse(pickup.tryCollect(Vec3(0f, 1f, 0f)))
        assertFalse(pickup.update(0.5f))
        assertTrue(pickup.update(0.6f))
        assertTrue(pickup.tryCollect(Vec3.ZERO))
    }

    @Test
    public fun hudScoreAndMessageExpiry() {
        val hud = HudModel()
        hud.addScore(3)
        hud.showMessage("Picked up", seconds = 1f)
        assertEquals("Score: 3", hud.scoreLine())
        assertEquals(listOf("Picked up"), hud.visibleMessages())
        hud.update(1.1f)
        assertEquals(emptyList(), hud.visibleMessages())
    }
}

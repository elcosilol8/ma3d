package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class RemoveBodyTest {
    private fun worldWithGround(): PhysicsWorld {
        val world = PhysicsWorld()
        world.addStaticPlane(Plane.ground(0f))
        return world
    }

    @Test
    public fun removedBodyStopsSimulatingAndIdsAreNotReused() {
        val world = worldWithGround()
        val falling = world.addSphere(Vec3(0f, 5f, 0f), radius = 0.5f)
        val resting = world.addSphere(Vec3(3f, 0.5f, 0f), radius = 0.5f)
        repeat(10) { world.step() }
        val frozenPosition = falling.position
        assertTrue(world.removeBody(falling))
        assertTrue(falling.isRemoved)
        assertFalse(world.isAlive(falling.id))
        assertTrue(world.isAlive(resting.id))
        assertEquals(1, world.aliveBodyCount)
        assertEquals(2, world.createdBodyCount)
        assertEquals(listOf(resting.id), world.bodies().map { it.id })
        repeat(30) { world.step() }
        assertEquals(frozenPosition, falling.position)
        // New bodies get fresh ids, never the tombstoned one.
        val spawned = world.addSphere(Vec3(6f, 2f, 0f), radius = 0.5f)
        assertEquals(2, spawned.id)
        assertEquals(2, world.aliveBodyCount)
    }

    @Test
    public fun removeIsIdempotentAndRejectsUnknownIds() {
        val world = worldWithGround()
        val body = world.addSphere(Vec3(0f, 1f, 0f), radius = 0.5f)
        assertTrue(world.removeBody(body.id))
        assertFalse(world.removeBody(body.id))
        assertFalse(world.removeBody(999))
        assertFalse(world.removeBody(-1))
        assertEquals(0, world.aliveBodyCount)
    }

    @Test
    public fun removedBodyDoesNotCollideOrRaycast() {
        val world = PhysicsWorld(gravity = Vec3.ZERO)
        val blocker = world.addSphere(Vec3(0f, 0f, 0f), radius = 1f, mass = Float.POSITIVE_INFINITY)
        val mover = world.addSphere(Vec3(-3f, 0f, 0f), radius = 0.5f, velocity = Vec3(2f, 0f, 0f))
        val ray = Ray(Vec3(-5f, 0f, 0f), Vec3(1f, 0f, 0f))
        val hitBefore = world.raycast(ray)
        assertEquals(mover.id, hitBefore?.bodyId)
        assertTrue(world.removeBody(mover))
        assertTrue(world.removeBody(blocker))
        assertEquals(null, world.raycast(ray))
        // A fresh mover passes through where the blocker used to be.
        val passer = world.addSphere(Vec3(-3f, 0f, 0f), radius = 0.5f, velocity = Vec3(2f, 0f, 0f))
        repeat(120) { world.step() }
        assertTrue(passer.position.x > 0.5f, "passer x=${passer.position.x}")
    }

    @Test
    public fun removalIsPartOfDeterministicStateHash() {
        fun run(remove: Boolean): Long {
            val world = worldWithGround()
            val a = world.addSphere(Vec3(0f, 3f, 0f), radius = 0.5f)
            world.addSphere(Vec3(2f, 3f, 0f), radius = 0.5f)
            repeat(20) { world.step() }
            if (remove) world.removeBody(a)
            repeat(20) { world.step() }
            return world.stateHash()
        }
        assertEquals(run(remove = true), run(remove = true))
        assertTrue(run(remove = true) != run(remove = false))
    }

    @Test
    public fun contactsNeverReferenceRemovedBodies() {
        val world = worldWithGround()
        val body = world.addSphere(Vec3(0f, 0.6f, 0f), radius = 0.5f)
        repeat(30) { world.step() }
        assertTrue(world.contacts().any { it.bodyId == body.id })
        world.removeBody(body)
        world.step()
        assertTrue(world.contacts().none { it.bodyId == body.id })
    }
}

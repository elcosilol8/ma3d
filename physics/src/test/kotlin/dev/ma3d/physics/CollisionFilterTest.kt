package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class CollisionFilterTest {
    @Test
    public fun ghostBodyDoesNotBlockDynamics() {
        val world = PhysicsWorld(gravity = Vec3.ZERO, fixedTimeStep = 1f / 60f)
        // NPC-style ghost: on layer 2, colliding with nothing dynamic.
        val ghost =
            world.addSphere(
                position = Vec3.ZERO,
                radius = 0.5f,
                mass = Float.POSITIVE_INFINITY,
                collisionLayer = 2,
                collisionMask = 0,
            )
        val mover =
            world.addSphere(
                position = Vec3(-2f, 0f, 0f),
                radius = 0.5f,
                velocity = Vec3(3f, 0f, 0f),
                collisionLayer = 1,
                collisionMask = 1,
            )
        repeat(120) { world.step() }
        assertTrue(mover.position.x > 2f, "mover passed through ghost: ${mover.position}")
        assertEquals(Vec3.ZERO, ghost.position)
    }

    @Test
    public fun sameLayerBodiesStillCollide() {
        val world = PhysicsWorld(gravity = Vec3.ZERO, fixedTimeStep = 1f / 60f)
        world.addSphere(
            position = Vec3.ZERO,
            radius = 0.5f,
            mass = Float.POSITIVE_INFINITY,
            collisionLayer = 1,
            collisionMask = 1,
        )
        val mover =
            world.addSphere(
                position = Vec3(-2f, 0f, 0f),
                radius = 0.5f,
                velocity = Vec3(3f, 0f, 0f),
                collisionLayer = 1,
                collisionMask = 1,
            )
        repeat(120) { world.step() }
        assertTrue(mover.position.x < -0.9f, "mover blocked: ${mover.position}")
    }

    @Test
    public fun raycastRespectsLayerMask() {
        val world = PhysicsWorld(gravity = Vec3.ZERO, fixedTimeStep = 1f / 60f)
        world.addSphere(
            position = Vec3(5f, 0f, 0f),
            radius = 1f,
            collisionLayer = 2,
            collisionMask = 0,
        )
        val ray = Ray(Vec3.ZERO, Vec3(1f, 0f, 0f))
        assertNotNull(world.raycast(ray, maxDistance = 20f))
        assertNull(world.raycast(ray, maxDistance = 20f, layerMask = 1))
        assertNotNull(world.raycast(ray, maxDistance = 20f, layerMask = 2))
    }

    @Test
    public fun defaultBodiesCollideWithEverything() {
        val world = PhysicsWorld(gravity = Vec3.ZERO, fixedTimeStep = 1f / 60f)
        val a = world.addSphere(position = Vec3.ZERO, radius = 0.5f)
        assertEquals(-1, a.collisionLayer)
        assertEquals(-1, a.collisionMask)
    }
}

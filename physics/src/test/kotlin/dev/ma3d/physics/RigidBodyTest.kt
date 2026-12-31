package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RigidBodyTest {
    @Test fun `free fall integrates semi implicit euler at fixed step`() {
        val world = PhysicsWorld()
        val body = world.addSphere(Vec3(0f, 10f, 0f), radius = 0.5f)
        repeat(60) { world.step() }
        // v = g * t after 1 s; semi-implicit position: y0 - g*dt^2 * n(n+1)/2.
        assertEquals(-9.81f, body.velocity.y, 1e-3f)
        val expectedY = 10f - 9.81f * (1f / 3600f) * (60f * 61f / 2f)
        assertEquals(expectedY, body.position.y, 1e-3f)
        assertEquals(60L, world.stepCount)
    }

    @Test fun `sphere rests on ground plane without sinking or jitter`() {
        val world = PhysicsWorld()
        world.addStaticPlane(Plane.ground())
        val body = world.addSphere(Vec3(0f, 2f, 0f), radius = 0.5f)
        repeat(300) { world.step() }
        assertEquals(0.5f, body.position.y, 1e-4f)
        assertEquals(0f, body.velocity.y, 1e-4f)
        assertTrue(body.isGrounded)
        assertTrue(world.contacts().any { it.bodyId == body.id && it.normal == Vec3.UP })
        val settledY = body.position.y
        repeat(120) { world.step() }
        assertEquals(settledY, body.position.y, 1e-6f)
    }

    @Test fun `restitution bounces and low speed impacts do not`() {
        val world = PhysicsWorld()
        world.addStaticPlane(Plane.ground())
        val body =
            world.addSphere(
                Vec3(0f, 3f, 0f),
                radius = 0.5f,
                restitution = 0.5f,
                friction = 0f,
            )
        var maxBounceVelocity = 0f
        repeat(90) {
            world.step()
            if (body.velocity.y > maxBounceVelocity) maxBounceVelocity = body.velocity.y
        }
        // Impact speed from 2.5 m fall ~ 7 m/s; bounce ~ half of that.
        assertTrue(maxBounceVelocity in 2.5f..4.5f, "bounce velocity $maxBounceVelocity")
        // Eventually settles: restitution cutoff kills micro-bounces.
        repeat(600) { world.step() }
        assertEquals(0.5f, body.position.y, 1e-3f)
        assertTrue(abs(body.velocity.y) < 0.2f, "vy=${body.velocity.y}")
    }

    @Test fun `friction decelerates a sliding body to rest`() {
        val world = PhysicsWorld()
        world.addStaticPlane(Plane.ground())
        val body =
            world.addSphere(
                Vec3(0f, 0.5f, 0f),
                radius = 0.5f,
                velocity = Vec3(5f, 0f, 0f),
                friction = 0.5f,
            )
        repeat(30) { world.step() }
        // Coulomb: decel = mu * g = 4.905 m/s^2, after 0.5 s v ~ 2.55 m/s.
        assertTrue(body.velocity.x in 2f..3.1f, "vx=${body.velocity.x}")
        repeat(300) { world.step() }
        assertEquals(0f, body.velocity.x, 1e-3f)
        assertEquals(0.5f, body.position.y, 1e-4f)
    }

    @Test fun `box body rests on static box and sphere collides with static box wall`() {
        val world = PhysicsWorld()
        world.addStaticPlane(Plane.ground())
        world.addStaticBox(Aabb(Vec3(-2f, 0f, -2f), Vec3(2f, 1f, 2f)))
        val crate = world.addBox(Vec3(0f, 3f, 0f), halfExtents = Vec3(0.5f, 0.5f, 0.5f))
        val ball =
            world.addSphere(
                Vec3(5f, 0.5f, 0f),
                radius = 0.5f,
                velocity = Vec3(-6f, 0f, 0f),
                friction = 0f,
            )
        repeat(240) { world.step() }
        assertEquals(1.5f, crate.position.y, 1e-3f)
        assertTrue(crate.isGrounded)
        // Ball stopped against the box side (x = 2 + radius), not inside it.
        assertTrue(ball.position.x >= 2.5f - 1e-3f, "ball x=${ball.position.x}")
        assertTrue(ball.velocity.x >= -1e-3f, "ball vx=${ball.velocity.x}")
    }

    @Test fun `dynamic spheres exchange momentum head on`() {
        val world = PhysicsWorld(gravity = Vec3.ZERO)
        val a =
            world.addSphere(
                Vec3(-2f, 0f, 0f),
                radius = 0.5f,
                velocity = Vec3(3f, 0f, 0f),
                restitution = 1f,
            )
        val b =
            world.addSphere(
                Vec3(2f, 0f, 0f),
                radius = 0.5f,
                velocity = Vec3(-3f, 0f, 0f),
                restitution = 1f,
            )
        repeat(120) { world.step() }
        // Equal masses, elastic: velocities swap.
        assertEquals(-3f, a.velocity.x, 1e-3f)
        assertEquals(3f, b.velocity.x, 1e-3f)
        assertTrue(a.position.x < -1f && b.position.x > 1f)
    }

    @Test fun `mass inverse mass forces and impulses`() {
        val world = PhysicsWorld(gravity = Vec3.ZERO)
        val heavy = world.addSphere(Vec3.ZERO, radius = 1f, mass = 4f)
        assertEquals(0.25f, heavy.inverseMass, 1e-6f)
        heavy.applyImpulse(Vec3(8f, 0f, 0f))
        assertEquals(2f, heavy.velocity.x, 1e-6f)
        heavy.applyForce(Vec3(4f, 0f, 0f)) // a = 1 m/s^2 for one step
        world.step()
        assertEquals(2f + 1f / 60f, heavy.velocity.x, 1e-5f)
        world.step() // force was cleared after one step
        assertEquals(2f + 1f / 60f, heavy.velocity.x, 1e-5f)

        val immovable =
            world.addSphere(
                Vec3(10f, 10f, 0f),
                radius = 1f,
                mass = Float.POSITIVE_INFINITY,
            )
        assertEquals(0f, immovable.inverseMass, 0f)
        immovable.applyImpulse(Vec3(100f, 0f, 0f))
        repeat(60) { world.step() }
        assertEquals(Vec3(10f, 10f, 0f), immovable.position)
    }

    @Test fun `advance accumulator runs whole fixed steps and caps the spiral`() {
        val world = PhysicsWorld()
        world.addSphere(Vec3(0f, 10f, 0f), radius = 0.5f)
        assertEquals(0, world.advance(1f / 120f))
        assertEquals(1, world.advance(1f / 120f))
        assertEquals(3, world.advance(3f / 60f))
        assertEquals(5, world.advance(10f, maxSteps = 5))
        assertEquals(9L, world.stepCount)
        assertFailsWith<IllegalArgumentException> { world.advance(-1f) }
    }

    @Test fun `invalid body parameters are rejected`() {
        val world = PhysicsWorld()
        assertFailsWith<IllegalArgumentException> {
            world.addSphere(Vec3.ZERO, radius = 1f, mass = 0f)
        }
        assertFailsWith<IllegalArgumentException> {
            world.addSphere(Vec3.ZERO, radius = 1f, restitution = 1.5f)
        }
        assertFailsWith<IllegalArgumentException> { PhysicsWorld(fixedTimeStep = 0f) }
    }

    /**
     * The determinism contract: same seed, same scripted inputs, 10,000 fixed
     * steps => identical state hash and bit-identical body states. A different
     * seed must diverge. The RNG is a local LCG; nothing reads a clock.
     */
    @Test fun `ten thousand steps are bit deterministic for same seed and inputs`() {
        val first = runSeededScenario(seed = 123456789L)
        val second = runSeededScenario(seed = 123456789L)
        assertEquals(first.first, second.first, "state hash diverged between identical runs")
        assertEquals(first.second, second.second, "body states diverged between identical runs")

        val different = runSeededScenario(seed = 987654321L)
        assertTrue(first.first != different.first, "different seed produced identical hash")
    }

    private fun runSeededScenario(seed: Long): Pair<Long, List<Pair<Vec3, Vec3>>> {
        var state = seed

        fun nextFloat(): Float {
            // 64-bit LCG (Knuth constants); top 24 bits -> [0, 1).
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 40) and 0xFFFFFFL).toFloat() / 16777216f
        }
        val world = PhysicsWorld()
        world.addStaticPlane(Plane.ground())
        // Arena walls so bodies keep interacting for the whole run.
        // Thick walls overlapping at the corners: no diagonal corner gap and
        // no thin-wall pop-through under pile pressure.
        world.addStaticBox(Aabb(Vec3(-7f, 0f, -7f), Vec3(7f, 4f, -6f)))
        world.addStaticBox(Aabb(Vec3(-7f, 0f, 6f), Vec3(7f, 4f, 7f)))
        world.addStaticBox(Aabb(Vec3(-7f, 0f, -7f), Vec3(-6f, 4f, 7f)))
        world.addStaticBox(Aabb(Vec3(6f, 0f, -7f), Vec3(7f, 4f, 7f)))
        world.addStaticBox(Aabb(Vec3(-1f, 0f, -1f), Vec3(1f, 1f, 1f)))
        val bodies =
            (0 until 24).map { i ->
                world
                    .addSphere(
                        position =
                            Vec3(
                                -4.5f + nextFloat() * 9f,
                                1f + nextFloat() * 5f,
                                -4.5f + nextFloat() * 9f,
                            ),
                        radius = 0.25f + nextFloat() * 0.35f,
                        mass = 0.5f + nextFloat() * 2f,
                        velocity =
                            Vec3(
                                (nextFloat() - 0.5f) * 6f,
                                nextFloat() * 3f,
                                (nextFloat() - 0.5f) * 6f,
                            ),
                        restitution = 0.3f + nextFloat() * 0.5f,
                        friction = 0.2f + nextFloat() * 0.6f,
                    ).also { check(it.id == i) }
            }
        for (step in 1..10_000) {
            if (step % 500 == 0) {
                // Scripted input: deterministic impulses from the same LCG stream.
                for (body in bodies) {
                    body.applyImpulse(
                        Vec3(
                            (nextFloat() - 0.5f) * 2f,
                            nextFloat() * 3f,
                            (nextFloat() - 0.5f) * 2f,
                        ),
                    )
                }
            }
            world.step()
        }
        assertEquals(10_000L, world.stepCount)
        // Sanity: nothing escaped the arena or went non-finite in 10k steps.
        for (body in bodies) {
            assertTrue(body.position.isFinite() && body.velocity.isFinite(), "non-finite $body")
            assertTrue(body.position.y >= body.radius - 1e-3f, "sank through floor: $body")
            assertTrue(abs(body.position.x) <= 6f + 1e-3f, "escaped arena: $body")
            assertTrue(abs(body.position.z) <= 6f + 1e-3f, "escaped arena: $body")
        }
        return world.stateHash() to bodies.map { it.position to it.velocity }
    }
}

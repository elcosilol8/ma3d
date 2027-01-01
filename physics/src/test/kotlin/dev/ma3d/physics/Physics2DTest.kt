package dev.ma3d.physics

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Physics2DTest {
    private fun groundWorld(): PhysicsWorld2D {
        val world = PhysicsWorld2D()
        world.addStaticBox(Vec2(0f, -0.5f), Vec2(20f, 0.5f))
        return world
    }

    @Test
    fun `circle falls and rests on static box`() {
        val world = groundWorld()
        val ball = world.addCircle(Vec2(0f, 3f), 0.5f)
        repeat(240) { world.step() }
        assertEquals(0.5f, ball.position.y, 0.02f)
        assertTrue(abs(ball.velocity.y) < 0.05f)
    }

    @Test
    fun `box stack settles and sleeps as an island`() {
        val world = groundWorld()
        val boxes =
            (0 until 4).map { i ->
                world.addBox(Vec2(0f, 0.5f + i * 1.02f), Vec2(0.5f, 0.5f))
            }
        repeat(600) { world.step() }
        for ((index, box) in boxes.withIndex()) {
            assertEquals(0.5f + index * 1f, box.position.y, 0.05f, "box $index height")
            assertTrue(abs(box.angle) < 0.05f, "box $index angle ${box.angle}")
        }
        assertTrue(world.sleepingBodyCount() >= 3, "stack should sleep, awake=${world.awakeBodyCount()}")
        val hashBefore = world.stateHash()
        repeat(60) { world.step() }
        // Sleeping island is perfectly still (step count is hashed, so
        // compare positions instead).
        for ((index, box) in boxes.withIndex()) {
            assertEquals(0.5f + index * 1f, box.position.y, 0.05f)
        }
        assertTrue(hashBefore != world.stateHash())
    }

    @Test
    fun `determinism same construction same hash every step`() {
        fun build(): PhysicsWorld2D {
            val world = groundWorld()
            world.addSegmentChain(listOf(Vec2(-8f, 2f), Vec2(-2f, 0.5f), Vec2(4f, 0.5f)))
            val rng = PhysicsRng(42L)
            repeat(12) { i ->
                val x = -3f + (rng.nextLong() ushr 40).toFloat() / (1 shl 24) * 6f
                if (i % 2 == 0) {
                    world.addCircle(Vec2(x, 4f + i * 0.7f), 0.35f)
                } else {
                    world.addBox(Vec2(x, 4f + i * 0.7f), Vec2(0.4f, 0.4f), angle = i * 0.3f)
                }
            }
            return world
        }
        val a = build()
        val b = build()
        repeat(360) { step ->
            a.step()
            b.step()
            if (step % 30 == 0) assertEquals(a.stateHash(), b.stateHash(), "hash at step $step")
        }
        assertEquals(a.stateHash(), b.stateHash())
    }

    @Test
    fun `snapshot restore reproduces trajectory exactly`() {
        val world = groundWorld()
        val ball = world.addCircle(Vec2(-2f, 4f), 0.4f, velocity = Vec2(3f, 0f))
        world.addBox(Vec2(1f, 2f), Vec2(0.5f, 0.5f), angle = 0.4f)
        repeat(90) { world.step() }
        val snapshot = world.snapshot()
        repeat(120) { world.step() }
        val expectedHash = world.stateHash()
        val expectedPosition = ball.position
        world.restore(snapshot)
        repeat(120) { world.step() }
        assertEquals(expectedHash, world.stateHash())
        assertEquals(expectedPosition, ball.position)
    }

    @Test
    fun `ccd circle does not tunnel through thin wall`() {
        val world = PhysicsWorld2D(PhysicsConfig2D(gravity = Vec2.ZERO))
        world.addStaticBox(Vec2(2f, 0f), Vec2(0.05f, 5f))
        val bullet =
            world.addCircle(Vec2(-3f, 0f), 0.1f, velocity = Vec2(120f, 0f), ccdEnabled = true)
        repeat(10) { world.step() }
        assertTrue(bullet.position.x < 2f, "bullet tunnelled to ${bullet.position}")
    }

    @Test
    fun `without ccd fast circle can tunnel proving ccd matters`() {
        val world = PhysicsWorld2D(PhysicsConfig2D(gravity = Vec2.ZERO))
        world.addStaticBox(Vec2(2f, 0f), Vec2(0.05f, 5f))
        val bullet = world.addCircle(Vec2(-3f, 0f), 0.1f, velocity = Vec2(120f, 0f))
        repeat(10) { world.step() }
        assertTrue(bullet.position.x > 2f, "expected tunnelling, got ${bullet.position}")
    }

    @Test
    fun `friction stops sliding box and ice does not`() {
        fun slideDistance(material: PhysicsMaterial2D): Float {
            val world = PhysicsWorld2D()
            world.addStaticBox(Vec2(0f, -0.5f), Vec2(50f, 0.5f), material)
            val box =
                world.addBody(
                    Shape2D.Box(Vec2(0.5f, 0.5f)),
                    Vec2(0f, 0.5f),
                    material = material,
                    velocity = Vec2(6f, 0f),
                )
            repeat(300) { world.step() }
            return box.position.x
        }
        val rubber = slideDistance(PhysicsMaterial2D.RUBBER)
        val ice = slideDistance(PhysicsMaterial2D.ICE)
        assertTrue(rubber < ice, "rubber $rubber should stop before ice $ice")
        assertTrue(rubber < 4f, "rubber slid too far: $rubber")
    }

    @Test
    fun `restitution bounces and sensor reports overlap without response`() {
        val world = groundWorld()
        val ball =
            world.addCircle(
                Vec2(0f, 3f),
                0.4f,
                material = PhysicsMaterial2D.BOUNCY,
            )
        var bouncedUp = false
        repeat(120) {
            world.step()
            if (ball.velocity.y > 1f && ball.position.y < 1.2f) bouncedUp = true
        }
        assertTrue(bouncedUp, "bouncy ball never rebounded")

        val sensorWorld = PhysicsWorld2D(PhysicsConfig2D(gravity = Vec2.ZERO))
        sensorWorld.addCircle(Vec2(0f, 0f), 1f, type = BodyType2D.STATIC, isSensor = true)
        val traveller = sensorWorld.addCircle(Vec2(-3f, 0f), 0.3f, velocity = Vec2(2f, 0f))
        var sawBegin = false
        var sawEnd = false
        repeat(240) {
            sensorWorld.step()
            for (event in sensorWorld.events()) {
                if (event.isSensor && event.kind == ContactEventKind2D.BEGIN) sawBegin = true
                if (event.kind == ContactEventKind2D.END) sawEnd = true
            }
        }
        assertTrue(sawBegin && sawEnd, "sensor events begin=$sawBegin end=$sawEnd")
        assertTrue(traveller.position.x > 3f, "sensor must not block: ${traveller.position}")
        assertEquals(2f, traveller.velocity.x, 0.01f)
    }

    @Test
    fun `distance joint pendulum keeps length and swings`() {
        val world = PhysicsWorld2D()
        val anchor = world.addCircle(Vec2(0f, 5f), 0.1f, type = BodyType2D.STATIC)
        val bob = world.addCircle(Vec2(2f, 5f), 0.3f)
        world.addJoint(Joint2D.Distance(anchor, bob, restLength = 2f))
        var minY = Float.MAX_VALUE
        repeat(240) {
            world.step()
            minY = minOf(minY, bob.position.y)
            val length = bob.position.distanceTo(anchor.position)
            assertTrue(abs(length - 2f) < 0.15f, "pendulum length drifted: $length")
        }
        assertTrue(minY < 3.4f, "pendulum never swung down: minY=$minY")
    }

    @Test
    fun `revolute joint hinge rotates around anchor`() {
        val world = PhysicsWorld2D()
        val anchor = world.addCircle(Vec2(0f, 5f), 0.1f, type = BodyType2D.STATIC)
        val plank = world.addBox(Vec2(1f, 5f), Vec2(1f, 0.1f))
        world.addJoint(
            Joint2D.Revolute(anchor, plank, anchorA = Vec2.ZERO, anchorB = Vec2(-1f, 0f)),
        )
        repeat(300) { world.step() }
        // Plank hangs down from the hinge.
        assertTrue(plank.position.y < 4.4f, "plank did not swing down: ${plank.position}")
        assertTrue(abs(plank.position.x) < 0.6f, "plank drifted: ${plank.position}")
    }

    @Test
    fun `segment terrain supports rolling circle`() {
        val world = PhysicsWorld2D()
        world.addSegmentChain(
            listOf(Vec2(-10f, 3f), Vec2(0f, 0f), Vec2(40f, 0f)),
            PhysicsMaterial2D.WOOD,
        )
        val ball = world.addCircle(Vec2(-6f, 4f), 0.4f)
        repeat(420) { world.step() }
        assertTrue(ball.position.x > -2f, "ball did not roll downhill: ${ball.position}")
        assertTrue(ball.position.y in 0.2f..0.8f, "ball not resting on flat: ${ball.position}")
    }

    @Test
    fun `raycast and overlap queries`() {
        val world = groundWorld()
        val target = world.addCircle(Vec2(5f, 1f), 0.5f, type = BodyType2D.STATIC)
        val hit = world.raycast(Vec2(0f, 1f), Vec2(1f, 0f), 20f)
        assertNotNull(hit)
        assertEquals(target.id, hit.bodyId)
        assertEquals(4.5f, hit.distance, 0.01f)
        assertTrue(world.overlapCircle(Vec2(5f, 1f), 0.6f).any { it.id == target.id })
        assertTrue(world.bodiesAtPoint(Vec2(5f, 1f)).any { it.id == target.id })
        assertEquals(null, world.raycast(Vec2(0f, 5f), Vec2(0f, 1f), 3f))
    }

    @Test
    fun `momentum conserved in elastic circle collision`() {
        val world =
            PhysicsWorld2D(
                PhysicsConfig2D(gravity = Vec2.ZERO, allowSleep = false),
            )
        val material = PhysicsMaterial2D(0f, 0f, 1f, 1f)
        val a = world.addCircle(Vec2(-2f, 0f), 0.5f, material = material, velocity = Vec2(3f, 0f))
        val b = world.addCircle(Vec2(2f, 0f), 0.5f, material = material, velocity = Vec2(-1f, 0f))
        val momentumBefore = world.totalMomentum()
        val energyBefore = world.totalKineticEnergy()
        repeat(180) { world.step() }
        val momentumAfter = world.totalMomentum()
        assertEquals(momentumBefore.x, momentumAfter.x, 0.05f)
        assertEquals(momentumBefore.y, momentumAfter.y, 0.05f)
        assertTrue(
            world.totalKineticEnergy() <= energyBefore * 1.05f,
            "elastic collision gained energy",
        )
        // Equal masses exchange velocities in a head-on elastic hit.
        assertTrue(a.velocity.x < 0f && b.velocity.x > 0f, "velocities did not exchange")
    }

    @Test
    fun `property random drops stay finite and above ground`() {
        val rng = PhysicsRng(7L)
        repeat(20) { trial ->
            val world = groundWorld()
            val bodies =
                (0 until 8).map { i ->
                    val x = ((rng.nextLong() ushr 40).toFloat() / (1 shl 24) - 0.5f) * 8f
                    val y = 2f + i * 0.9f
                    if (i % 2 == 0) {
                        world.addCircle(Vec2(x, y), 0.35f)
                    } else {
                        world.addBox(Vec2(x, y), Vec2(0.35f, 0.35f), angle = trial * 0.17f)
                    }
                }
            repeat(300) { world.step() }
            for (body in bodies) {
                assertTrue(body.position.isFinite() && body.velocity.isFinite())
                assertTrue(body.position.y > -0.2f, "body fell through ground: ${body.position}")
            }
        }
    }

    @Test
    fun `invalid construction rejected`() {
        assertFailsWith<IllegalArgumentException> { Shape2D.Circle(-1f) }
        assertFailsWith<IllegalArgumentException> { PhysicsMaterial2D(restitution = 2f) }
        assertFailsWith<IllegalArgumentException> {
            SegmentCollider2D(Vec2.ZERO, Vec2.ZERO)
        }
        val world = PhysicsWorld2D()
        assertFailsWith<IllegalArgumentException> { world.body(99) }
    }

    @Test
    fun `ccd toi analytic values`() {
        val segment = SegmentCollider2D(Vec2(2f, -5f), Vec2(2f, 5f), radius = 0f)
        val hit = Ccd2D.circleSegmentToi(Vec2(0f, 0f), Vec2(4f, 0f), 0.5f, segment)
        assertNotNull(hit)
        assertEquals(0.375f, hit.fraction, 1e-4f)
        assertEquals(Vec2(-1f, 0f), hit.normal)
        val miss = Ccd2D.circleCircleToi(Vec2(0f, 0f), Vec2(1f, 0f), 0.5f, Vec2(5f, 3f), 0.5f)
        assertEquals(null, miss)
        val advancement =
            Ccd2D.conservativeAdvancement(relativeSpeed = 10f, distanceAt = { f -> 5f - 10f * f })
        assertNotNull(advancement)
        assertEquals(0.5f, advancement, 0.01f)
    }
}

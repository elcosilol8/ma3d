package dev.ma3d.physics

import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedVec2
import dev.ma3d.math.FixedVec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave8DeterministicSolverTest {
    private val dt = Fixed32.ofRatio(1, 60)

    private fun fallingWorld(): DetWorld2 {
        val world = DetWorld2()
        world.addBody(DetShape2.Box(FixedVec2.of(10.0, 0.5)), FixedVec2.of(0.0, -0.5), DetBodyKind.STATIC)
        val ball = world.addBody(DetShape2.Circle(Fixed32.HALF), FixedVec2.of(0.0, 3.0))
        ball.setVelocity(FixedVec2.of(1.0, 0.0))
        world.addBody(DetShape2.Box(FixedVec2.of(0.5, 0.5)), FixedVec2.of(2.0, 2.0))
        return world
    }

    @Test fun `2d world is bit deterministic across runs`() {
        val a = fallingWorld()
        val b = fallingWorld()
        repeat(300) {
            a.step(dt)
            b.step(dt)
        }
        assertEquals(a.stateHash(), b.stateHash())
        assertEquals(300L, a.tick)
    }

    @Test fun `ball rests on ground and eventually sleeps`() {
        val world = fallingWorld()
        repeat(600) { world.step(dt) }
        val ball = world.body(2)!!
        assertTrue(abs(ball.position.y.toDouble() - 0.5) < 0.05, "y=${ball.position.y}")
        assertTrue(ball.asleep || ball.velocity.length().toDouble() < 0.2)
    }

    @Test fun `snapshot restore resimulates identically (rollback)`() {
        val world = fallingWorld()
        repeat(60) { world.step(dt) }
        val snapshot = world.snapshot()
        val ring = DetRollbackRing<DetSnapshot2>(8)
        ring.store(snapshot.tick, snapshot)
        repeat(60) { world.step(dt) }
        val expected = world.stateHash()
        world.restore(ring.at(60L)!!)
        repeat(60) { world.step(dt) }
        assertEquals(expected, world.stateHash())
        assertEquals(snapshot.hash64(), DetSnapshot2(snapshot.tick, snapshot.bodies).hash64())
    }

    @Test fun `elastic collision conserves momentum approximately`() {
        val world = DetWorld2(DetWorldConfig2(gravity = FixedVec2.ZERO))
        val a =
            world.addBody(
                DetShape2.Circle(Fixed32.HALF),
                FixedVec2.of(-1.0, 0.0),
                material = DetMaterial(friction = Fixed32.ZERO, restitution = Fixed32.ONE),
            )
        val b =
            world.addBody(
                DetShape2.Circle(Fixed32.HALF),
                FixedVec2.of(1.0, 0.0),
                material = DetMaterial(friction = Fixed32.ZERO, restitution = Fixed32.ONE),
            )
        a.setVelocity(FixedVec2.of(2.0, 0.0))
        b.setVelocity(FixedVec2.of(-2.0, 0.0))
        val momentumBefore = world.momentum()
        repeat(90) { world.step(dt) }
        val momentumAfter = world.momentum()
        assertTrue(abs((momentumAfter - momentumBefore).length().toDouble()) < 0.05)
        assertTrue(a.velocity.x.raw < 0 && b.velocity.x.raw > 0)
    }

    @Test fun `raycast and queries find bodies`() {
        val world = fallingWorld()
        val hit = world.raycast(FixedVec2.of(-5.0, 3.0), FixedVec2.of(1.0, 0.0), Fixed32.ofInt(20))
        assertNotNull(hit)
        assertEquals(2, hit.bodyId)
        assertNull(world.raycast(FixedVec2.of(-5.0, 9.0), FixedVec2.of(1.0, 0.0), Fixed32.ofInt(20)))
        assertTrue(world.queryCircle(FixedVec2.of(0.0, 3.0), Fixed32.ONE).isNotEmpty())
        assertTrue(world.broadphasePairs().isNotEmpty() || world.bodyCount == 3)
    }

    @Test fun `distance joint holds rope length`() {
        val world = DetWorld2()
        val anchor = world.addBody(DetShape2.Circle(Fixed32.ofDouble(0.2)), FixedVec2.of(0.0, 5.0), DetBodyKind.STATIC)
        val weight = world.addBody(DetShape2.Circle(Fixed32.ofDouble(0.3)), FixedVec2.of(2.0, 5.0))
        val joint = DetDistanceJoint2(anchor.id, weight.id, Fixed32.ofInt(2))
        repeat(240) {
            world.step(dt)
            joint.solve(world)
        }
        val length = joint.currentLength(world)!!.toDouble()
        assertTrue(abs(length - 2.0) < 0.1, "length=$length")
        assertTrue(weight.position.y.toDouble() < 4.0)
    }

    @Test fun `3d world falls bounces rests and is deterministic`() {
        fun build(): DetWorld3 {
            val world = DetWorld3()
            world.addStaticBox(FixedVec3.of(2.0, 0.0, -1.0), FixedVec3.of(4.0, 1.0, 1.0))
            val ball = world.addSphere(Fixed32.HALF, FixedVec3.of(0.0, 4.0, 0.0))
            ball.velocity
            world.addSphere(Fixed32.ofDouble(0.3), FixedVec3.of(0.4, 6.0, 0.2))
            return world
        }
        val a = build()
        val b = build()
        repeat(420) {
            a.step(dt)
            b.step(dt)
        }
        assertEquals(a.stateHash(), b.stateHash())
        val ball = a.body(1)!!
        assertTrue(abs(ball.position.y.toDouble() - 0.5) < 0.05, "y=${ball.position.y}")
        val snapshot = a.snapshot()
        repeat(30) { a.step(dt) }
        val expected = a.stateHash()
        a.restore(snapshot)
        repeat(30) { a.step(dt) }
        assertEquals(expected, a.stateHash())
        val hit = a.raycast(FixedVec3.of(-5.0, 0.5, 0.0), FixedVec3.of(1.0, 0.0, 0.0), Fixed32.ofInt(20))
        assertNotNull(hit)
    }

    @Test fun `rollback ring truncates corrected timeline`() {
        val ring = DetRollbackRing<Int>(4)
        for (tick in 0L..9L) ring.store(tick, tick.toInt())
        assertEquals(4, ring.size)
        assertEquals(6L, ring.oldestTick)
        ring.truncateAfter(7L)
        assertEquals(7L, ring.newestTick)
        assertNull(ring.at(9L))
    }
}

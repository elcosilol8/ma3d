package dev.ma3d.physics

import dev.ma3d.math.DetRot2
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedAabb2
import dev.ma3d.math.FixedQuat
import dev.ma3d.math.FixedTrig
import dev.ma3d.math.FixedVec2
import dev.ma3d.math.FixedVec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave9OrientedDynamicsTest {
    private val dt = Fixed32.ofRatio(1, 60)

    private fun groundWorld(): RotWorld2 {
        val world = RotWorld2()
        world.addBody(
            DetShapeRot2.Box(FixedVec2.of(10.0, 0.5)),
            FixedVec2.of(0.0, -0.5),
            kind = DetBodyKind.STATIC,
        )
        return world
    }

    @Test
    fun `oriented box falls rests flat and sleeps`() {
        val world = groundWorld()
        val box =
            world.addBody(
                DetShapeRot2.Box(FixedVec2.of(0.5, 0.5)),
                FixedVec2.of(0.0, 2.0),
                rotation = DetRot2.fromAngle(Fixed32.ofDouble(0.05)),
            )
        repeat(600) { world.step(dt) }
        assertTrue(abs(box.position.y.toDouble() - 0.5) < 0.08, "y=${box.position.y}")
        assertTrue(abs(box.angle().toDouble()) < 0.1, "angle=${box.angle()}")
        assertTrue(box.asleep || box.velocity.length().toDouble() < 0.1)
    }

    @Test
    fun `torque spins body and impulse at point creates rotation`() {
        val world = RotWorld2(RotWorldConfig2(gravity = FixedVec2.ZERO))
        val box = world.addBody(DetShapeRot2.Box(FixedVec2.of(0.5, 0.5)), FixedVec2.ZERO)
        box.applyImpulseAtPoint(FixedVec2.of(0.0, 1.0), FixedVec2.of(0.5, 0.0))
        assertTrue(box.angularVelocity.raw > 0, "omega=${box.angularVelocity}")
        repeat(60) { world.step(dt) }
        assertTrue(box.angle().toDouble() > 0.1, "angle=${box.angle()}")
    }

    @Test
    fun `world is bit deterministic and snapshot rollback resimulates`() {
        fun build(): RotWorld2 {
            val world = groundWorld()
            val polygon =
                world.addBody(
                    DetShapeRot2.Polygon.regular(5, Fixed32.ofDouble(0.6)),
                    FixedVec2.of(-1.0, 3.0),
                    rotation = DetRot2.fromAngle(Fixed32.ofDouble(0.4)),
                )
            polygon.setVelocity(FixedVec2.of(1.5, 0.0))
            polygon.setAngularVelocity(Fixed32.ofDouble(2.0))
            world.addBody(DetShapeRot2.Circle(Fixed32.HALF), FixedVec2.of(1.0, 2.0))
            return world
        }
        val a = build()
        val b = build()
        repeat(240) {
            a.step(dt)
            b.step(dt)
        }
        assertEquals(a.stateHash(), b.stateHash())
        val snapshot = a.snapshot()
        repeat(120) { a.step(dt) }
        val expected = a.stateHash()
        a.restore(snapshot)
        repeat(120) { a.step(dt) }
        assertEquals(expected, a.stateHash())
    }

    @Test
    fun `revolute pendulum keeps anchor distance and swings`() {
        val world = RotWorld2()
        val anchor = world.addBody(DetShapeRot2.Circle(Fixed32.ofDouble(0.1)), FixedVec2.of(0.0, 3.0), kind = DetBodyKind.STATIC)
        val bob = world.addBody(DetShapeRot2.Circle(Fixed32.ofDouble(0.3)), FixedVec2.of(1.5, 3.0))
        world.addJoint(
            DetRevoluteJoint2(
                world.allocateJointId(),
                anchor.id,
                bob.id,
                FixedVec2.ZERO,
                FixedVec2.of(-1.5, 0.0),
            ),
        )
        var minY = bob.position.y.toDouble()
        repeat(300) {
            world.step(dt)
            if (bob.position.y.toDouble() < minY) minY = bob.position.y.toDouble()
            val distance = bob.localToWorld(FixedVec2.of(-1.5, 0.0)).distanceTo(anchor.position)
            assertTrue(abs(distance.toDouble()) < 0.15, "anchor error $distance at tick ${world.tick}")
        }
        assertTrue(minY < 2.0, "pendulum should swing down, minY=$minY")
    }

    @Test
    fun `revolute motor and limits`() {
        val world = RotWorld2(RotWorldConfig2(gravity = FixedVec2.ZERO))
        val base = world.addBody(DetShapeRot2.Circle(Fixed32.ofDouble(0.1)), FixedVec2.ZERO, kind = DetBodyKind.STATIC)
        val arm = world.addBody(DetShapeRot2.Box(FixedVec2.of(1.0, 0.1)), FixedVec2.ZERO)
        val joint =
            DetRevoluteJoint2(
                world.allocateJointId(),
                base.id,
                arm.id,
                FixedVec2.ZERO,
                FixedVec2.ZERO,
                DetRevoluteConfig2(
                    enableLimit = true,
                    lowerAngle = Fixed32.ofDouble(-0.5),
                    upperAngle = Fixed32.ofDouble(0.5),
                    motorSpeed = Fixed32.ofDouble(3.0),
                    maxMotorTorque = Fixed32.ofInt(50),
                ),
            )
        world.addJoint(joint)
        repeat(300) { world.step(dt) }
        val angle = joint.jointAngle(world)!!.toDouble()
        assertTrue(angle > 0.3, "motor should drive to limit, angle=$angle")
        assertTrue(angle < 0.65, "limit should clamp, angle=$angle")
    }

    @Test
    fun `prismatic slider moves along axis only`() {
        val world = RotWorld2(RotWorldConfig2(gravity = FixedVec2.ZERO))
        val rail = world.addBody(DetShapeRot2.Circle(Fixed32.ofDouble(0.1)), FixedVec2.ZERO, kind = DetBodyKind.STATIC)
        val carriage = world.addBody(DetShapeRot2.Box(FixedVec2.of(0.3, 0.3)), FixedVec2.ZERO)
        val joint =
            DetPrismaticJoint2(
                world.allocateJointId(),
                rail.id,
                carriage.id,
                FixedVec2.ZERO,
                FixedVec2.ZERO,
                FixedVec2.of(1.0, 0.0),
                DetPrismaticConfig2(
                    enableLimit = true,
                    lowerTranslation = Fixed32.ofDouble(-1.0),
                    upperTranslation = Fixed32.ofDouble(1.0),
                    motorSpeed = Fixed32.ONE,
                    maxMotorForce = Fixed32.ofInt(100),
                ),
            )
        world.addJoint(joint)
        carriage.applyImpulse(FixedVec2.of(0.0, 5.0))
        repeat(300) { world.step(dt) }
        assertTrue(abs(carriage.position.y.toDouble()) < 0.2, "y=${carriage.position.y}")
        assertTrue(carriage.position.x.toDouble() > 0.7, "x=${carriage.position.x}")
        assertTrue(carriage.position.x.toDouble() < 1.3, "x=${carriage.position.x}")
    }

    @Test
    fun `rope and spring joints`() {
        val world = RotWorld2()
        val anchor = world.addBody(DetShapeRot2.Circle(Fixed32.ofDouble(0.1)), FixedVec2.of(0.0, 4.0), kind = DetBodyKind.STATIC)
        val weight = world.addBody(DetShapeRot2.Circle(Fixed32.ofDouble(0.3)), FixedVec2.of(0.0, 1.0))
        val rope =
            DetRopeJoint2(
                world.allocateJointId(),
                anchor.id,
                weight.id,
                FixedVec2.ZERO,
                FixedVec2.ZERO,
                Fixed32.ofInt(2),
            )
        world.addJoint(rope)
        repeat(300) { world.step(dt) }
        assertTrue(rope.currentLength(world)!!.toDouble() < 2.2, "rope stretched ${rope.currentLength(world)}")
        assertTrue(weight.position.y.toDouble() > 1.6, "y=${weight.position.y}")

        val springWorld = RotWorld2(RotWorldConfig2(gravity = FixedVec2.ZERO))
        val fixed = springWorld.addBody(DetShapeRot2.Circle(Fixed32.ofDouble(0.1)), FixedVec2.ZERO, kind = DetBodyKind.STATIC)
        val mass = springWorld.addBody(DetShapeRot2.Circle(Fixed32.ofDouble(0.3)), FixedVec2.of(3.0, 0.0))
        springWorld.addJoint(
            DetSpringJoint2(
                springWorld.allocateJointId(),
                fixed.id,
                mass.id,
                FixedVec2.ZERO,
                FixedVec2.ZERO,
                restLength = Fixed32.ONE,
                stiffness = Fixed32.ofInt(30),
                damping = Fixed32.ofDouble(2.0),
            ),
        )
        repeat(600) { springWorld.step(dt) }
        assertTrue(abs(mass.position.length().toDouble() - 1.0) < 0.35, "r=${mass.position.length()}")
    }

    @Test
    fun `ccd toi queries and fast body does not tunnel`() {
        val toi =
            DetCcd2.sweptCircleVsAabb(
                FixedVec2.of(0.0, 0.0),
                Fixed32.ofDouble(0.25),
                FixedVec2.of(4.0, 0.0),
                FixedAabb2(FixedVec2.of(2.0, -1.0), FixedVec2.of(2.2, 1.0)),
            )
        assertNotNull(toi)
        assertTrue(abs(toi.fraction.toDouble() - 0.4375) < 0.02, "fraction=${toi.fraction}")
        assertTrue(toi.normal.x.toDouble() < -0.9)
        val circleToi =
            DetCcd2.sweptCircleVsCircle(
                FixedVec2.ZERO,
                Fixed32.HALF,
                FixedVec2.of(4.0, 0.0),
                FixedVec2.of(3.0, 0.0),
                Fixed32.HALF,
                FixedVec2.ZERO,
            )
        assertNotNull(circleToi)
        assertTrue(abs(circleToi.fraction.toDouble() - 0.5) < 0.02)

        val world = RotWorld2(RotWorldConfig2(gravity = FixedVec2.ZERO))
        world.addBody(
            DetShapeRot2.Box(FixedVec2.of(0.1, 3.0)),
            FixedVec2.of(2.0, 0.0),
            kind = DetBodyKind.STATIC,
        )
        val bullet = world.addBody(DetShapeRot2.Circle(Fixed32.ofDouble(0.1)), FixedVec2.of(-2.0, 0.0))
        bullet.ccdEnabled = true
        bullet.setVelocity(FixedVec2.of(60.0, 0.0))
        repeat(30) { world.step(dt) }
        assertTrue(bullet.position.x.toDouble() < 2.0, "bullet tunneled to ${bullet.position.x}")
        assertTrue(world.lastSubsteps >= 1)
    }

    @Test
    fun `raycast oriented box and explosion`() {
        val world = RotWorld2(RotWorldConfig2(gravity = FixedVec2.ZERO))
        val box =
            world.addBody(
                DetShapeRot2.Box(FixedVec2.of(0.5, 0.5)),
                FixedVec2.of(3.0, 0.0),
                rotation = DetRot2.fromAngle(FixedTrig.HALF_PI * Fixed32.HALF),
            )
        val hit = world.raycast(FixedVec2.ZERO, FixedVec2.of(1.0, 0.0), Fixed32.ofInt(10))
        assertNotNull(hit)
        assertEquals(box.id, hit.bodyId)
        assertTrue(hit.distance.toDouble() in 2.0..2.6, "distance=${hit.distance}")
        assertNull(world.raycast(FixedVec2.ZERO, FixedVec2.of(0.0, 1.0), Fixed32.ofInt(10)))
        val affected = world.applyExplosion(FixedVec2.of(3.0, -2.0), Fixed32.ofInt(4), Fixed32.ofInt(2))
        assertEquals(1, affected)
        assertTrue(box.velocity.y.raw > 0)
    }

    @Test
    fun `rollback session prediction confirmation resimulation`() {
        fun build(): Pair<RotWorld2, Int> {
            val world = groundWorld()
            val ball = world.addBody(DetShapeRot2.Circle(Fixed32.HALF), FixedVec2.of(0.0, 2.0))
            return world to ball.id
        }
        val (world, ballId) = build()
        val session = RotRollbackSession2(world, dt, listOf(1, 2), inputDelayTicks = 0)
        repeat(30) { session.advance() }
        val predictedHash = session.hashAt(30)
        val report =
            session.confirmRemoteInput(
                RotInputFrame2(
                    tick = 10,
                    playerId = 2,
                    impulses = mapOf(ballId to FixedVec2.of(2.0, 1.0)),
                ),
            )
        assertTrue(report.mispredicted)
        assertEquals(20, report.resimulatedTicks)
        assertTrue(report.stateHash != predictedHash)

        // Reference: same input applied on time must reach the same hash.
        val (referenceWorld, referenceBall) = build()
        val reference = RotRollbackSession2(referenceWorld, dt, listOf(1, 2), inputDelayTicks = 0)
        reference.confirmRemoteInput(
            RotInputFrame2(10, 2, mapOf(referenceBall to FixedVec2.of(2.0, 1.0))),
        )
        repeat(30) { reference.advance() }
        assertEquals(reference.hashAt(30), session.hashAt(30))
        assertNull(session.firstDivergence(reference.hashChain()))
    }

    @Test
    fun `3d box rests on ground and sphere bounces`() {
        val world = RotWorld3()
        val box =
            world.addBody(
                DetShapeRot3.Box(FixedVec3.of(0.5, 0.5, 0.5)),
                FixedVec3.of(0.0, 2.0, 0.0),
                rotation = FixedQuat.axisAngle(FixedVec3.of(1.0, 0.0, 0.0), Fixed32.ofDouble(0.05)),
            )
        val ball =
            world.addBody(
                DetShapeRot3.Sphere(Fixed32.HALF),
                FixedVec3.of(2.0, 2.0, 0.0),
                material = DetMaterial(restitution = Fixed32.ofDouble(0.6)),
            )
        var ballBounced = false
        repeat(600) {
            world.step(dt)
            if (world.tick > 30 && ball.velocity.y.toDouble() > 0.5) ballBounced = true
        }
        assertTrue(abs(box.position.y.toDouble() - 0.5) < 0.12, "box y=${box.position.y}")
        assertTrue(ballBounced, "ball should bounce")
        assertTrue(ball.position.y.toDouble() > 0.3, "ball y=${ball.position.y}")
    }

    @Test
    fun `3d torque free precession conserves angular momentum`() {
        val world = RotWorld3(RotWorldConfig3(gravity = FixedVec3.ZERO, groundY = null))
        val body =
            world.addBody(
                DetShapeRot3.Box(FixedVec3.of(1.0, 0.3, 0.5)),
                FixedVec3.ZERO,
            )
        body.setAngularVelocity(FixedVec3.of(1.0, 2.0, 0.5))
        val initialMomentum = body.angularMomentum().length().toDouble()
        repeat(300) { world.step(dt) }
        val finalMomentum = body.angularMomentum().length().toDouble()
        assertTrue(
            abs(finalMomentum - initialMomentum) / initialMomentum < 0.15,
            "momentum $initialMomentum -> $finalMomentum",
        )
        val snapshot = world.snapshot()
        repeat(60) { world.step(dt) }
        val expected = world.stateHash()
        world.restore(snapshot)
        repeat(60) { world.step(dt) }
        assertEquals(expected, world.stateHash())
    }

    @Test
    fun `3d ball socket and hinge joints`() {
        val world = RotWorld3()
        val anchor =
            world.addBody(
                DetShapeRot3.Sphere(Fixed32.ofDouble(0.1)),
                FixedVec3.of(0.0, 3.0, 0.0),
                kind = DetBodyKind.STATIC,
            )
        val limb =
            world.addBody(
                DetShapeRot3.Capsule(Fixed32.ofDouble(0.2), Fixed32.ofDouble(0.6)),
                FixedVec3.of(1.0, 3.0, 0.0),
            )
        val joint =
            DetBallSocketJoint3(
                world.allocateJointId(),
                anchor.id,
                limb.id,
                FixedVec3.ZERO,
                FixedVec3.of(-1.0, 0.0, 0.0),
            )
        world.addJoint(joint)
        var minY = limb.position.y.toDouble()
        repeat(300) {
            world.step(dt)
            if (limb.position.y.toDouble() < minY) minY = limb.position.y.toDouble()
        }
        assertTrue(joint.anchorError(world)!!.toDouble() < 0.2, "error=${joint.anchorError(world)}")
        assertTrue(minY < 2.2, "limb should swing down, minY=$minY")

        val hingeWorld = RotWorld3(RotWorldConfig3(gravity = FixedVec3.ZERO, groundY = null))
        val base =
            hingeWorld.addBody(
                DetShapeRot3.Sphere(Fixed32.ofDouble(0.1)),
                FixedVec3.ZERO,
                kind = DetBodyKind.STATIC,
            )
        val door =
            hingeWorld.addBody(
                DetShapeRot3.Box(FixedVec3.of(0.8, 1.0, 0.05)),
                FixedVec3.ZERO,
            )
        val hinge =
            DetHingeJoint3(
                hingeWorld.allocateJointId(),
                base.id,
                door.id,
                FixedVec3.ZERO,
                FixedVec3.ZERO,
                FixedVec3.of(0.0, 1.0, 0.0),
                DetHingeConfig3(
                    motorSpeed = Fixed32.ONE,
                    maxMotorTorque = Fixed32.ofInt(100),
                ),
            )
        hingeWorld.addJoint(hinge)
        repeat(120) { hingeWorld.step(dt) }
        val angle = hinge.jointAngle(hingeWorld)!!.toDouble()
        assertTrue(angle > 0.5, "hinge motor should rotate door, angle=$angle")
    }

    @Test
    fun `3d capsule and box collision`() {
        val world = RotWorld3()
        val crate =
            world.addBody(
                DetShapeRot3.Box(FixedVec3.of(1.0, 0.5, 1.0)),
                FixedVec3.of(0.0, 0.5, 0.0),
                kind = DetBodyKind.STATIC,
            )
        val capsule =
            world.addBody(
                DetShapeRot3.Capsule(Fixed32.ofDouble(0.3), Fixed32.ofDouble(0.5)),
                FixedVec3.of(0.0, 3.0, 0.0),
            )
        repeat(400) { world.step(dt) }
        assertTrue(capsule.position.y.toDouble() > 1.0, "capsule y=${capsule.position.y}")
        assertTrue(capsule.position.y.toDouble() < 2.2, "capsule y=${capsule.position.y}")
        assertEquals(2, world.bodyCount)
        assertTrue(crate.position.y.toDouble() == 0.5)
    }
}

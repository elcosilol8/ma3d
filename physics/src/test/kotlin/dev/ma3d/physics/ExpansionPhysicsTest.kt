package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class ExpansionPhysicsTest {
    private fun assertClose(
        expected: Float,
        actual: Float,
        epsilon: Float = 1e-4f,
    ) {
        assertTrue(abs(expected - actual) <= epsilon, "expected $expected, got $actual")
    }

    private fun assertVecClose(
        expected: Vec3,
        actual: Vec3,
        epsilon: Float = 1e-4f,
    ) {
        assertTrue(
            expected.distanceTo(actual) <= epsilon,
            "expected $expected, got $actual",
        )
    }

    // ---- Inertia ----

    @Test
    public fun solidSphereInertiaMatchesFormula() {
        val tensor = InertiaTensor.solidSphere(mass = 5f, radius = 2f)
        assertClose(0.4f * 5f * 4f, tensor.ixx)
        assertClose(tensor.ixx, tensor.iyy)
        assertClose(tensor.ixx, tensor.izz)
        assertTrue(tensor.isDiagonal())
    }

    @Test
    public fun hollowSphereExceedsSolid() {
        val solid = InertiaTensor.solidSphere(3f, 1.5f)
        val hollow = InertiaTensor.hollowSphere(3f, 1.5f)
        assertTrue(hollow.ixx > solid.ixx)
        assertClose((2f / 3f) * 3f * 2.25f, hollow.ixx)
    }

    @Test
    public fun solidBoxInertiaMatchesFormula() {
        val tensor = InertiaTensor.solidBox(6f, Vec3(1f, 2f, 3f))
        assertClose(2f * (4f + 9f), tensor.ixx)
        assertClose(2f * (1f + 9f), tensor.iyy)
        assertClose(2f * (1f + 4f), tensor.izz)
    }

    @Test
    public fun cylinderAndConeAndRodFormulas() {
        val cylinder = InertiaTensor.solidCylinderY(2f, 1f, 4f)
        assertClose(1f, cylinder.iyy)
        assertClose(2f * (3f + 16f) / 12f, cylinder.ixx)
        val tube = InertiaTensor.hollowCylinderY(2f, 1f, 4f)
        assertClose(2f, tube.iyy)
        assertTrue(tube.ixx > cylinder.ixx)
        val cone = InertiaTensor.solidConeY(10f, 1f, 2f)
        assertClose(3f, cone.iyy)
        val rod = InertiaTensor.rodX(3f, 2f)
        assertClose(0f, rod.ixx)
        assertClose(1f, rod.iyy)
        assertClose(1f, rod.izz)
    }

    @Test
    public fun capsuleInertiaBetweenSphereAndCylinder() {
        val capsule = InertiaTensor.capsuleY(4f, 0.5f, 1f)
        assertTrue(capsule.ixx > capsule.iyy)
        assertClose(capsule.ixx, capsule.izz)
        val sphereOnly = InertiaTensor.capsuleY(4f, 0.5f, 0f)
        assertClose(InertiaTensor.solidSphere(4f, 0.5f).ixx, sphereOnly.ixx)
    }

    @Test
    public fun parallelAxisShiftIncreasesMoment() {
        val base = InertiaTensor.solidSphere(2f, 1f)
        val shifted = base.shifted(2f, Vec3(3f, 0f, 0f))
        assertClose(base.ixx, shifted.ixx)
        assertClose(base.iyy + 2f * 9f, shifted.iyy)
        assertClose(base.izz + 2f * 9f, shifted.izz)
    }

    @Test
    public fun inverseTensorRoundTrips() {
        val tensor = InertiaTensor(2f, 3f, 4f, ixy = 0.5f)
        val inverse = tensor.inverse()
        val omega = Vec3(0.3f, -0.7f, 1.1f)
        val momentum = tensor.angularMomentum(omega)
        assertVecClose(omega, inverse.angularMomentum(momentum), 1e-5f)
        assertEquals(InertiaTensor.ZERO, InertiaTensor.ZERO.inverse())
    }

    @Test
    public fun rotatedTensorPreservesTraceAndMomentum() {
        val tensor = InertiaTensor.solidBox(2f, Vec3(1f, 0.5f, 0.25f))
        val rotation = Quat.axisAngle(Vec3(1f, 2f, 3f), 0.9f)
        val rotated = tensor.rotated(rotation)
        assertClose(tensor.trace(), rotated.trace(), 1e-4f)
        assertClose(tensor.determinant(), rotated.determinant(), 1e-4f)
        val omegaLocal = Vec3(0.4f, -0.2f, 0.9f)
        val omegaWorld = rotation.rotate(omegaLocal)
        val momentumWorld = rotated.angularMomentum(omegaWorld)
        val expected = rotation.rotate(tensor.angularMomentum(omegaLocal))
        assertVecClose(expected, momentumWorld, 1e-4f)
    }

    @Test
    public fun compositeAndCentreOfMass() {
        val com =
            InertiaTensor.centreOfMass(
                listOf(1f, 3f),
                listOf(Vec3.ZERO, Vec3(4f, 0f, 0f)),
            )
        assertVecClose(Vec3(3f, 0f, 0f), com)
        val dumbbell =
            InertiaTensor.composite(
                listOf(
                    InertiaPart(1f, InertiaTensor.ZERO, Vec3(-1f, 0f, 0f)),
                    InertiaPart(1f, InertiaTensor.ZERO, Vec3(1f, 0f, 0f)),
                ),
            )
        assertClose(0f, dumbbell.ixx)
        assertClose(2f, dumbbell.iyy)
        assertClose(2f, dumbbell.izz)
        assertClose(1f, InertiaTensor.radiusOfGyration(2f, 2f))
    }

    @Test
    public fun rotationalEnergyMatchesHalfOmegaDotL() {
        val tensor = InertiaTensor.diagonal(2f, 3f, 4f)
        val omega = Vec3(1f, 2f, 0f)
        assertClose(0.5f * (2f + 12f), tensor.rotationalEnergy(omega))
    }

    @Test
    public fun inertiaRejectsInvalidInput() {
        assertFailsWith<IllegalArgumentException> { InertiaTensor.solidSphere(0f, 1f) }
        assertFailsWith<IllegalArgumentException> { InertiaTensor.solidBox(1f, Vec3.ZERO) }
        assertFailsWith<IllegalArgumentException> { InertiaTensor(-1f, 1f, 1f) }
    }

    // ---- RigidBody3D ----

    @Test
    public fun freeFallIntegratesGravity() {
        val body = RigidBody3D.sphere(0, Vec3(0f, 10f, 0f), 0.5f)
        body.canSleep = false
        repeat(60) { body.integrate(1f / 60f) }
        assertClose(-9.81f, body.velocity.y, 0.05f)
        assertTrue(body.position.y < 5.2f && body.position.y > 4.8f)
    }

    @Test
    public fun impulseAtPointCreatesTorque() {
        val body = RigidBody3D.box(0, Vec3.ZERO, Vec3(0.5f, 0.5f, 0.5f), mass = 2f)
        body.applyImpulseAtPoint(Vec3(0f, 0f, -2f), Vec3(0.5f, 0f, 0f))
        assertClose(-1f, body.velocity.z)
        assertTrue(body.angularVelocity.y > 0f)
        assertClose(0f, body.angularVelocity.x)
    }

    @Test
    public fun angularMomentumConservedWithoutTorque() {
        val body =
            RigidBody3D(
                id = 0,
                position = Vec3.ZERO,
                mass = 2f,
                inertia = InertiaTensor.solidBox(2f, Vec3(1f, 0.4f, 0.2f)),
                angularVelocity = Vec3(0.5f, 2f, 0.3f),
            )
        body.canSleep = false
        val before = body.angularMomentum()
        repeat(600) { body.integrate(1f / 240f, Vec3.ZERO) }
        val after = body.angularMomentum()
        assertTrue(
            before.distanceTo(after) < 0.05f,
            "angular momentum drifted: $before -> $after",
        )
        assertClose(1f, body.orientation.length(), 1e-5f)
    }

    @Test
    public fun sleepingBodyStopsAndWakesOnImpulse() {
        val body = RigidBody3D.sphere(0, Vec3.ZERO, 0.5f)
        body.sleepDelaySeconds = 0.1f
        repeat(30) { body.integrate(1f / 60f, Vec3.ZERO) }
        assertTrue(body.isSleeping)
        val position = body.position
        repeat(30) { body.integrate(1f / 60f) }
        assertEquals(position, body.position)
        body.applyImpulse(Vec3(1f, 0f, 0f))
        assertFalse(body.isSleeping)
        assertTrue(body.velocity.x > 0f)
    }

    @Test
    public fun axisLocksFreezeComponents() {
        val body = RigidBody3D.sphere(0, Vec3.ZERO, 0.5f)
        body.linearAxisLock = Vec3(1f, 1f, 0f)
        body.angularAxisLock = Vec3(0f, 1f, 0f)
        body.applyImpulse(Vec3(1f, 1f, 1f))
        assertClose(0f, body.velocity.z)
        body.applyAngularImpulse(Vec3(1f, 1f, 1f))
        assertClose(0f, body.angularVelocity.x)
        assertClose(0f, body.angularVelocity.z)
        assertTrue(body.angularVelocity.y > 0f)
    }

    @Test
    public fun effectiveMassAtCentreEqualsMass() {
        val body = RigidBody3D.box(0, Vec3.ZERO, Vec3.ONE, mass = 4f)
        assertClose(4f, body.effectiveMassAtPoint(Vec3.ZERO, Vec3.UNIT_X))
        val atCorner = body.effectiveMassAtPoint(Vec3(1f, 1f, 0f), Vec3.UNIT_X)
        assertTrue(atCorner < 4f && atCorner > 0f)
        val staticBody = RigidBody3D.staticBody(1, Vec3.ZERO)
        assertClose(0f, staticBody.effectiveMassAtPoint(Vec3.ZERO, Vec3.UNIT_X))
    }

    @Test
    public fun kineticEnergyAndMomentumAggregates() {
        val a = RigidBody3D.sphere(0, Vec3.ZERO, 0.5f, mass = 2f, velocity = Vec3(3f, 0f, 0f))
        val b = RigidBody3D.sphere(1, Vec3(2f, 0f, 0f), 0.5f, mass = 2f, velocity = Vec3(-3f, 0f, 0f))
        assertVecClose(Vec3.ZERO, RigidBody3D.totalMomentum(listOf(a, b)))
        assertClose(18f, RigidBody3D.totalKineticEnergy(listOf(a, b)))
        assertVecClose(Vec3(1f, 0f, 0f), RigidBody3D.centreOfMass(listOf(a, b)))
        assertTrue(RigidBody3D.isAtRest(RigidBody3D.sphere(2, Vec3.ZERO, 0.5f)))
    }

    @Test
    public fun kinematicBodyMovesWithoutForces() {
        val body =
            RigidBody3D(
                id = 0,
                position = Vec3.ZERO,
                mass = 1f,
                inertia = InertiaTensor.ZERO,
                velocity = Vec3(1f, 0f, 0f),
                motionType = BodyMotionType.KINEMATIC,
            )
        body.applyForce(Vec3(100f, 0f, 0f))
        body.integrate(0.5f, Vec3.ZERO)
        assertClose(0.5f, body.position.x)
        assertClose(1f, body.velocity.x)
    }

    @Test
    public fun localWorldTransformsRoundTrip() {
        val body =
            RigidBody3D.box(
                0,
                Vec3(1f, 2f, 3f),
                Vec3.ONE,
                orientation = Quat.axisAngle(Vec3.UNIT_Y, 1.1f),
            )
        val local = Vec3(0.3f, -0.2f, 0.7f)
        assertVecClose(local, body.worldToLocal(body.localToWorld(local)), 1e-5f)
    }

    @Test
    public fun determinismHashStableAcrossIdenticalRuns() {
        fun run(): Long {
            val body =
                RigidBody3D.box(
                    0,
                    Vec3(0f, 5f, 0f),
                    Vec3(0.5f, 0.5f, 0.5f),
                    velocity = Vec3(1f, 0f, 0.5f),
                )
            body.angularVelocity = Vec3(0.2f, 0.4f, 0f)
            repeat(120) { body.integrate(1f / 60f) }
            return body.stateHash()
        }
        assertEquals(run(), run())
    }

    // ---- Constraints ----

    @Test
    public fun pendulumKeepsRodLength() {
        val world = JointWorld(iterations = 20)
        val anchor = world.addBody(RigidBody3D.staticBody(0, Vec3(0f, 3f, 0f)))
        val bob =
            world.addBody(
                RigidBody3D.sphere(1, Vec3(1.5f, 3f, 0f), 0.2f, mass = 1f),
            )
        bob.canSleep = false
        val rod = world.addJoint(DistanceJoint.rod(anchor, bob))
        repeat(240) { world.step(1f / 60f) }
        assertClose(1.5f, rod.currentDistance(), 0.05f)
        assertTrue(bob.position.y < 3f)
        assertTrue(BodyDiagnostics.allFinite(world.bodies()))
    }

    @Test
    public fun ropeOnlyResistsStretching() {
        val world = JointWorld(gravity = Vec3.ZERO, iterations = 10)
        val anchor = world.addBody(RigidBody3D.staticBody(0, Vec3.ZERO))
        val body =
            world.addBody(
                RigidBody3D.sphere(1, Vec3(0.5f, 0f, 0f), 0.2f, velocity = Vec3(-1f, 0f, 0f)),
            )
        body.canSleep = false
        val rope = world.addJoint(DistanceJoint.rope(anchor, body, 2f))
        repeat(30) { world.step(1f / 60f) }
        assertClose(0f, rope.error())
        assertTrue(body.position.x < 0.5f)
    }

    @Test
    public fun ballSocketKeepsAnchorsTogether() {
        val world = JointWorld(iterations = 20)
        val anchor = world.addBody(RigidBody3D.staticBody(0, Vec3(0f, 2f, 0f)))
        val arm =
            world.addBody(
                RigidBody3D.box(1, Vec3(0.5f, 2f, 0f), Vec3(0.5f, 0.1f, 0.1f), mass = 1f),
            )
        arm.canSleep = false
        val joint =
            world.addJoint(
                BallSocketJoint(anchor, arm, Vec3.ZERO, Vec3(-0.5f, 0f, 0f)),
            )
        repeat(240) { world.step(1f / 60f) }
        assertTrue(joint.error() < 0.05f, "anchor error ${joint.error()}")
        assertTrue(arm.position.y < 2f)
    }

    @Test
    public fun hingeDoorSwingsWithinLimits() {
        val world = JointWorld(gravity = Vec3.ZERO, iterations = 20)
        val frame = world.addBody(RigidBody3D.staticBody(0, Vec3.ZERO))
        val door =
            world.addBody(
                RigidBody3D.box(1, Vec3(0.5f, 0f, 0f), Vec3(0.5f, 1f, 0.05f), mass = 5f),
            )
        door.canSleep = false
        val hinge =
            world.addJoint(
                HingeJoint(
                    frame,
                    door,
                    localAnchorA = Vec3.ZERO,
                    localAnchorB = Vec3(-0.5f, 0f, 0f),
                    localAxisA = Vec3.UNIT_Y,
                    localAxisB = Vec3.UNIT_Y,
                    minAngle = -0.2f,
                    maxAngle = 1.0f,
                ),
            )
        door.angularVelocity = Vec3(0f, 3f, 0f)
        repeat(240) { world.step(1f / 60f) }
        assertTrue(hinge.angle() <= 1.05f, "angle ${hinge.angle()} beyond limit")
        assertTrue(hinge.error() < 0.1f)
    }

    @Test
    public fun hingeMotorDrivesAngularSpeed() {
        val world = JointWorld(gravity = Vec3.ZERO, iterations = 10)
        val frame = world.addBody(RigidBody3D.staticBody(0, Vec3.ZERO))
        val wheel =
            world.addBody(
                RigidBody3D.box(1, Vec3.ZERO, Vec3(0.5f, 0.5f, 0.1f), mass = 2f),
            )
        wheel.canSleep = false
        val hinge =
            world.addJoint(
                HingeJoint(
                    frame,
                    wheel,
                    localAxisA = Vec3.UNIT_Z,
                    localAxisB = Vec3.UNIT_Z,
                    localReferenceA = Vec3.UNIT_X,
                    localReferenceB = Vec3.UNIT_X,
                ),
            )
        hinge.motorTargetSpeed = 2f
        hinge.motorMaxImpulse = 10f
        repeat(120) { world.step(1f / 60f) }
        assertClose(2f, hinge.angularSpeed(), 0.2f)
    }

    @Test
    public fun sliderMovesAlongAxisOnly() {
        val world = JointWorld(gravity = Vec3(0f, -9.81f, 0f), iterations = 20)
        val rail = world.addBody(RigidBody3D.staticBody(0, Vec3.ZERO))
        val cart =
            world.addBody(
                RigidBody3D.box(1, Vec3.ZERO, Vec3(0.3f, 0.3f, 0.3f), mass = 2f),
            )
        cart.canSleep = false
        val slider =
            world.addJoint(
                SliderJoint(
                    rail,
                    cart,
                    localAxisA = Vec3.UNIT_X,
                    minTranslation = -1f,
                    maxTranslation = 1f,
                ),
            )
        slider.motorTargetSpeed = 0.5f
        slider.motorMaxImpulse = 50f
        repeat(240) { world.step(1f / 60f) }
        assertTrue(abs(cart.position.y) < 0.05f, "cart fell off rail: ${cart.position}")
        assertTrue(slider.relativeTranslation() <= 1.05f)
        assertTrue(slider.relativeTranslation() > 0.5f)
    }

    @Test
    public fun fixedJointWeldsBodies() {
        val world = JointWorld(iterations = 20)
        val a = world.addBody(RigidBody3D.box(0, Vec3(0f, 3f, 0f), Vec3(0.5f, 0.5f, 0.5f)))
        val b = world.addBody(RigidBody3D.box(1, Vec3(1f, 3f, 0f), Vec3(0.5f, 0.5f, 0.5f)))
        a.canSleep = false
        b.canSleep = false
        val joint =
            world.addJoint(
                FixedJoint(a, b, Vec3(0.5f, 0f, 0f), Vec3(-0.5f, 0f, 0f)),
            )
        repeat(120) { world.step(1f / 60f) }
        assertTrue(joint.error() < 0.05f, "weld error ${joint.error()}")
        assertClose(1f, a.position.distanceTo(b.position), 0.05f)
        assertClose(a.position.y, b.position.y, 0.05f)
    }

    @Test
    public fun springOscillatesAroundRestLength() {
        val world = JointWorld(gravity = Vec3.ZERO, iterations = 1)
        val anchor = world.addBody(RigidBody3D.staticBody(0, Vec3.ZERO))
        val body = world.addBody(RigidBody3D.sphere(1, Vec3(2f, 0f, 0f), 0.2f, mass = 1f))
        body.canSleep = false
        val spring =
            world.addJoint(
                SpringJoint(anchor, body, restLength = 1f, stiffness = 50f, damping = 0.5f),
            )
        var minDistance = Float.MAX_VALUE
        var maxDistance = 0f
        repeat(600) {
            world.step(1f / 240f)
            minDistance = minOf(minDistance, spring.currentLength())
            maxDistance = maxOf(maxDistance, spring.currentLength())
        }
        assertTrue(minDistance < 1f && maxDistance > 1.2f)
        assertTrue(spring.potentialEnergy() >= 0f)
        assertClose(
            2f * sqrt(50f),
            SpringJoint.criticalDamping(50f, 1f, Float.POSITIVE_INFINITY),
            0.01f,
        )
    }

    @Test
    public fun coneTwistLimitsSwing() {
        val world = JointWorld(gravity = Vec3.ZERO, iterations = 20)
        val torso = world.addBody(RigidBody3D.staticBody(0, Vec3.ZERO))
        val limb =
            world.addBody(
                RigidBody3D.box(1, Vec3(0.5f, 0f, 0f), Vec3(0.5f, 0.1f, 0.1f), mass = 1f),
            )
        limb.canSleep = false
        val joint =
            world.addJoint(
                ConeTwistJoint(
                    torso,
                    limb,
                    localAnchorA = Vec3.ZERO,
                    localAnchorB = Vec3(-0.5f, 0f, 0f),
                    localAxisA = Vec3.UNIT_X,
                    localAxisB = Vec3.UNIT_X,
                    coneAngle = 0.5f,
                    twistAngle = 0.5f,
                ),
            )
        limb.angularVelocity = Vec3(0f, 0f, 4f)
        repeat(240) { world.step(1f / 60f) }
        assertTrue(joint.swingAngle() < 0.75f, "swing ${joint.swingAngle()}")
    }

    @Test
    public fun pulleyAndGearConstraints() {
        val world = JointWorld(iterations = 20)
        val a = world.addBody(RigidBody3D.sphere(0, Vec3(-1f, 2f, 0f), 0.2f, mass = 1f))
        val b = world.addBody(RigidBody3D.sphere(1, Vec3(1f, 2f, 0f), 0.2f, mass = 3f))
        a.canSleep = false
        b.canSleep = false
        val pulley =
            world.addJoint(
                PulleyJoint(
                    a,
                    b,
                    pulleyPointA = Vec3(-1f, 4f, 0f),
                    pulleyPointB = Vec3(1f, 4f, 0f),
                    totalLength = 4f,
                ),
            )
        repeat(240) { world.step(1f / 60f) }
        assertTrue(pulley.error() < 0.1f, "pulley error ${pulley.error()}")
        assertTrue(a.position.y > b.position.y)

        val gearWorld = JointWorld(gravity = Vec3.ZERO, iterations = 10)
        val g1 = gearWorld.addBody(RigidBody3D.box(0, Vec3(-1f, 0f, 0f), Vec3(0.5f, 0.1f, 0.5f)))
        val g2 = gearWorld.addBody(RigidBody3D.box(1, Vec3(1f, 0f, 0f), Vec3(0.5f, 0.1f, 0.5f)))
        g1.canSleep = false
        g2.canSleep = false
        val gear = gearWorld.addJoint(GearJoint(g1, g2, ratio = 2f))
        g1.angularVelocity = Vec3(0f, 1f, 0f)
        repeat(60) { gearWorld.step(1f / 60f) }
        assertTrue(gear.error() < 0.05f, "gear error ${gear.error()}")
        assertTrue(gear.speedB() < 0f)
    }

    @Test
    public fun breakableJointBreaksUnderLoad() {
        val world = JointWorld(iterations = 5)
        val anchor = world.addBody(RigidBody3D.staticBody(0, Vec3(0f, 3f, 0f)))
        val heavy =
            world.addBody(
                RigidBody3D.sphere(1, Vec3(0f, 1f, 0f), 0.3f, mass = 100f),
            )
        heavy.canSleep = false
        val joint = world.addJoint(DistanceJoint.rod(anchor, heavy))
        joint.breakImpulse = 0.001f
        repeat(10) { world.step(1f / 60f) }
        assertTrue(joint.isBroken)
        assertFalse(joint.enabled)
        joint.repair()
        assertTrue(joint.enabled && !joint.isBroken)
    }

    @Test
    public fun jointWorldDeterministic() {
        fun run(): Long {
            val world = JointWorld(iterations = 10)
            val anchor = world.addBody(RigidBody3D.staticBody(0, Vec3(0f, 3f, 0f)))
            var previous = anchor
            for (i in 1..5) {
                val link =
                    world.addBody(
                        RigidBody3D.sphere(i, Vec3(i * 0.5f, 3f, 0f), 0.15f, mass = 1f),
                    )
                link.canSleep = false
                world.addJoint(DistanceJoint.rod(previous, link))
                previous = link
            }
            repeat(180) { world.step(1f / 60f) }
            return world.stateHash()
        }
        assertEquals(run(), run())
    }
}

package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    // ---- Broadphase ----

    private fun sampleEntries(): List<BroadphaseEntry> {
        val entries = mutableListOf<BroadphaseEntry>()
        var id = 0
        for (x in 0..4) {
            for (y in 0..4) {
                val centre = Vec3(x * 1.2f, y * 1.2f, (x + y) * 0.3f)
                entries.add(
                    BroadphaseEntry(
                        id++,
                        Aabb.fromCenterHalfExtents(centre, Vec3(0.7f, 0.7f, 0.7f)),
                    ),
                )
            }
        }
        entries.add(
            BroadphaseEntry(
                id,
                Aabb.fromCenterHalfExtents(Vec3(100f, 100f, 100f), Vec3.ONE),
            ),
        )
        return entries
    }

    @Test
    public fun broadphasesAgreeWithBruteForce() {
        val entries = sampleEntries()
        val expected = BruteForceBroadphase.pairs(entries)
        assertTrue(expected.isNotEmpty())
        assertEquals(expected, SweepAndPrune(0).pairs(entries))
        assertEquals(expected, SweepAndPrune(1).pairs(entries))
        assertEquals(expected, SweepAndPrune(2).pairs(entries))
        assertEquals(expected, UniformGrid(1.5f).pairs(entries))
        assertEquals(expected, UniformGrid(0.4f).pairs(entries))
        assertEquals(expected.sorted(), expected)
        assertTrue(expected.all { it.first < it.second })
    }

    @Test
    public fun broadphaseQueryAndDiagnostics() {
        val entries = sampleEntries()
        val query = Aabb.fromCenterHalfExtents(Vec3.ZERO, Vec3(1f, 1f, 1f))
        val hits = UniformGrid(1.5f).query(entries, query)
        assertEquals(BruteForceBroadphase.query(entries, query), hits)
        assertTrue(0 in hits)
        assertTrue(UniformGrid.suggestedCellSize(entries) > 0f)
        assertTrue(UniformGrid(1f).cellCountFor(query) >= 8)
        assertTrue(SweepAndPrune.bestAxis(entries) in 0..2)
    }

    @Test
    public fun pairTrackerDiffs() {
        val tracker = PairTracker()
        val first = tracker.update(listOf(BroadphasePair(0, 1), BroadphasePair(1, 2)))
        assertEquals(2, first.added.size)
        val second = tracker.update(listOf(BroadphasePair(1, 2), BroadphasePair(2, 3)))
        assertEquals(listOf(BroadphasePair(2, 3)), second.added)
        assertEquals(listOf(BroadphasePair(0, 1)), second.removed)
        assertEquals(listOf(BroadphasePair(1, 2)), second.persisting)
    }

    @Test
    public fun aabbOverlapHelpers() {
        val a = Aabb(Vec3.ZERO, Vec3(2f, 2f, 2f))
        val b = Aabb(Vec3(1f, 1f, 1f), Vec3(3f, 3f, 3f))
        assertTrue(AabbOverlap.overlaps(a, b))
        assertClose(1f, AabbOverlap.overlapVolume(a, b))
        assertNotNull(AabbOverlap.intersection(a, b))
        assertClose(24f, AabbOverlap.surfaceArea(a))
        assertClose(8f, AabbOverlap.volume(a))
        assertClose(0f, AabbOverlap.distance(a, Vec3(1f, 1f, 1f)))
        assertClose(1f, AabbOverlap.distance(a, Vec3(3f, 1f, 1f)))
        val far = Aabb(Vec3(10f, 0f, 0f), Vec3(11f, 1f, 1f))
        assertFalse(AabbOverlap.overlaps(a, far))
        assertNull(AabbOverlap.intersection(a, far))
    }

    // ---- Queries ----

    private fun sampleScene(): QueryScene {
        val scene = QueryScene()
        scene.add(QueryCollider.ofSphere(0, Sphere(Vec3(5f, 0f, 0f), 1f), bodyId = 10))
        scene.add(
            QueryCollider.ofAabb(
                1,
                Aabb.fromCenterHalfExtents(Vec3(10f, 0f, 0f), Vec3.ONE),
                layerMask = Layers.layer(1),
            ),
        )
        scene.add(QueryCollider.ofPlane(2, Plane.ground(-1f)))
        scene.add(
            QueryCollider.ofCapsule(
                3,
                Capsule(Vec3(0f, 5f, 0f), Vec3(0f, 7f, 0f), 0.5f),
            ),
        )
        return scene
    }

    @Test
    public fun raycastNearestAndAllSorted() {
        val scene = sampleScene()
        val ray = Ray(Vec3.ZERO, Vec3.UNIT_X)
        val nearest = scene.raycast(ray, 100f)
        assertNotNull(nearest)
        assertEquals(0, nearest.colliderId)
        assertClose(4f, nearest.distance)
        val all = scene.raycastAll(ray, 100f)
        assertEquals(listOf(0, 1), all.map { it.colliderId })
        assertTrue(all[0].distance < all[1].distance)
    }

    @Test
    public fun raycastLayerMaskAndIgnoreBody() {
        val scene = sampleScene()
        val ray = Ray(Vec3.ZERO, Vec3.UNIT_X)
        val masked = scene.raycast(ray, 100f, mask = Layers.layer(1))
        assertNotNull(masked)
        assertEquals(1, masked.colliderId)
        val ignored = scene.raycast(ray, 100f, ignoreBodyId = 10)
        assertNotNull(ignored)
        assertEquals(1, ignored.colliderId)
        assertNull(scene.raycast(ray, 100f, mask = Layers.NONE))
    }

    @Test
    public fun rayCapsuleHits() {
        val scene = sampleScene()
        val hit = scene.raycast(Ray(Vec3(-5f, 6f, 0f), Vec3.UNIT_X), 100f)
        assertNotNull(hit)
        assertEquals(3, hit.colliderId)
        assertClose(4.5f, hit.distance, 0.01f)
        assertClose(-1f, hit.normal.x, 0.01f)
    }

    @Test
    public fun overlapQueries() {
        val scene = sampleScene()
        val sphereHits = scene.overlapSphere(Sphere(Vec3(5f, 0f, 0f), 0.5f))
        assertEquals(listOf(0), sphereHits.map { it.id })
        val pointHits = scene.overlapPoint(Vec3(10f, 0f, 0f))
        assertTrue(pointHits.any { it.id == 1 })
        val capsuleHits =
            scene.overlapCapsule(
                Capsule(Vec3(4f, 0f, 0f), Vec3(6f, 0f, 0f), 0.4f),
            )
        assertTrue(capsuleHits.any { it.id == 0 })
        val aabbHits =
            scene.overlapAabb(
                Aabb.fromCenterHalfExtents(Vec3(10f, 0f, 0f), Vec3(0.5f, 0.5f, 0.5f)),
            )
        assertTrue(aabbHits.any { it.id == 1 })
    }

    @Test
    public fun sweepSphereFindsTimeOfImpact() {
        val scene = sampleScene()
        val hit = scene.sweepSphere(Vec3.ZERO, 0.5f, Vec3(10f, 0f, 0f))
        assertNotNull(hit)
        assertEquals(0, hit.colliderId)
        assertClose(3.5f, hit.distance, 0.01f)
        assertClose(0.35f, hit.fraction, 0.01f)
        assertNull(scene.sweepSphere(Vec3.ZERO, 0.5f, Vec3(0f, 0f, 10f)))
    }

    @Test
    public fun lineOfSightAndMovingSphereToi() {
        val scene = sampleScene()
        assertFalse(scene.hasLineOfSight(Vec3.ZERO, Vec3(10f, 0f, 0f)))
        assertTrue(scene.hasLineOfSight(Vec3.ZERO, Vec3(0f, 3f, 0f)))
        val toi =
            Sweeps.sphereSphereToi(
                Vec3.ZERO,
                1f,
                Vec3(10f, 0f, 0f),
                Vec3(5f, 0f, 0f),
                1f,
                Vec3.ZERO,
            )
        assertNotNull(toi)
        assertClose(0.3f, toi, 0.001f)
        assertNull(
            Sweeps.sphereSphereToi(
                Vec3.ZERO,
                1f,
                Vec3(-10f, 0f, 0f),
                Vec3(5f, 0f, 0f),
                1f,
                Vec3.ZERO,
            ),
        )
        assertClose(
            0f,
            Sweeps.closestApproachDistance(
                Vec3.ZERO,
                Vec3(2f, 0f, 0f),
                Vec3(1f, 1f, 0f),
                Vec3(0f, -2f, 0f),
            ),
            0.001f,
        )
    }

    @Test
    public fun layersHelpers() {
        assertEquals(0b101, Layers.maskOf(0, 2))
        assertTrue(Layers.matches(Layers.layer(2), Layers.maskOf(1, 2)))
        assertFalse(Layers.matches(Layers.layer(0), Layers.layer(1)))
        assertTrue(
            Layers.shouldCollide(
                Layers.layer(0),
                Layers.layer(1),
                Layers.layer(1),
                Layers.layer(0),
            ),
        )
        assertFailsWith<IllegalArgumentException> { Layers.layer(31) }
    }

    // ---- Materials / environment ----

    @Test
    public fun materialCombineModes() {
        assertClose(0.5f, PhysicsMaterial.combine(0.25f, 0.75f, CombineMode.AVERAGE))
        assertClose(0.25f, PhysicsMaterial.combine(0.25f, 0.75f, CombineMode.MINIMUM))
        assertClose(0.75f, PhysicsMaterial.combine(0.25f, 0.75f, CombineMode.MAXIMUM))
        assertClose(0.1875f, PhysicsMaterial.combine(0.25f, 0.75f, CombineMode.MULTIPLY))
        assertClose(
            sqrt(0.1875f),
            PhysicsMaterial.combine(0.25f, 0.75f, CombineMode.GEOMETRIC_MEAN),
        )
        assertNotNull(PhysicsMaterial.preset("ice"))
        assertTrue(PhysicsMaterial.ICE.staticFriction < PhysicsMaterial.RUBBER.staticFriction)
        assertTrue(PhysicsMaterial.BOUNCY.restitution > PhysicsMaterial.SAND.restitution)
    }

    @Test
    public fun shapeVolumesAndSubmergedFractions() {
        assertClose(4.18879f, ShapeVolumes.sphere(1f), 0.001f)
        assertClose(8f, ShapeVolumes.box(Vec3.ONE))
        assertClose(0.5f, ShapeVolumes.sphereSubmergedFraction(0f, 1f, 0f), 0.001f)
        assertClose(0f, ShapeVolumes.sphereSubmergedFraction(2f, 1f, 0f))
        assertClose(1f, ShapeVolumes.sphereSubmergedFraction(-2f, 1f, 0f))
        assertClose(
            0.5f,
            ShapeVolumes.boxSubmergedFraction(
                Aabb(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f)),
                0f,
            ),
        )
    }

    @Test
    public fun buoyantBodyFloatsToEquilibrium() {
        val water = BuoyancyVolume(surfaceY = 0f, fluidDensity = 1000f)
        val body = RigidBody3D.sphere(0, Vec3(0f, 0.5f, 0f), 0.5f, mass = 100f)
        body.canSleep = false
        val volume = ShapeVolumes.sphere(0.5f)
        repeat(600) {
            val fraction = ShapeVolumes.sphereSubmergedFraction(body.position.y, 0.5f, 0f)
            water.applyTo(body, volume, fraction)
            body.integrate(1f / 120f)
        }
        // Density 100 / 0.524 m^3 = 191 kg/m^3: floats high, centre above water.
        assertTrue(body.position.y > 0f && body.position.y < 0.5f, "y=${body.position.y}")
        assertTrue(abs(body.velocity.y) < 0.5f)
        assertTrue(water.floats(500f))
        assertFalse(water.floats(1500f))
        assertClose(0.5f, water.equilibriumFraction(500f))
    }

    @Test
    public fun dragAndTerminalVelocity() {
        val force = Drag.quadraticForce(Vec3(10f, 0f, 0f), 1.225f, 0.5f, 1f)
        assertTrue(force.x < 0f)
        assertClose(0.5f * 1.225f * 0.5f * 100f, -force.x, 0.01f)
        val terminal = Drag.terminalVelocity(80f, 9.81f, 1.225f, 0.7f, 0.7f)
        val dragAtTerminal =
            Drag.quadraticForce(
                Vec3(0f, -terminal, 0f),
                1.225f,
                0.7f,
                0.7f,
            )
        assertClose(80f * 9.81f, dragAtTerminal.y, 1f)
        assertClose(1f, Drag.dampingFactor(0f, 1f))
        assertTrue(Drag.dampingFactor(2f, 1f) < 0.2f)
    }

    @Test
    public fun gravityZonesAndPointGravity() {
        val field = GravityField()
        field.addZone(
            GravityZone(
                Aabb(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f)),
                Vec3(0f, 9.81f, 0f),
                priority = 1,
            ),
        )
        assertClose(9.81f, field.gravityAt(Vec3.ZERO).y)
        assertClose(-9.81f, field.gravityAt(Vec3(5f, 0f, 0f)).y)
        val body = RigidBody3D.sphere(0, Vec3(2f, 0f, 0f), 0.5f, mass = 1f)
        assertTrue(field.applyPointGravity(body, Vec3.ZERO, 100f))
        body.integrate(0.1f, Vec3.ZERO)
        assertTrue(body.velocity.x < 0f)
    }

    @Test
    public fun explosionFalloffAndApplication() {
        assertClose(1f, Explosions.falloffFactor(0f, 10f, Explosions.Falloff.LINEAR))
        assertClose(0.5f, Explosions.falloffFactor(5f, 10f, Explosions.Falloff.LINEAR))
        assertClose(0.25f, Explosions.falloffFactor(5f, 10f, Explosions.Falloff.QUADRATIC))
        assertClose(0f, Explosions.falloffFactor(10f, 10f, Explosions.Falloff.LINEAR))
        val bodies =
            listOf(
                RigidBody3D.sphere(0, Vec3(2f, 0f, 0f), 0.5f, mass = 1f),
                RigidBody3D.sphere(1, Vec3(20f, 0f, 0f), 0.5f, mass = 1f),
                RigidBody3D.staticBody(2, Vec3(1f, 0f, 0f)),
            )
        val affected = Explosions.applyToBodies(Vec3.ZERO, bodies, 10f, 100f)
        assertEquals(listOf(0), affected)
        assertTrue(bodies[0].velocity.x > 50f)
        val occluded =
            Explosions.applyToBodies(
                Vec3.ZERO,
                bodies,
                10f,
                100f,
                occlusion = { 0f },
            )
        assertTrue(occluded.isEmpty())
        assertClose(
            5f,
            Explosions.radiusForFraction(10f, 0.5f, Explosions.Falloff.LINEAR),
        )
    }

    // ---- Soft body / cloth ----

    @Test
    public fun clothHangsFromPinnedRow() {
        val cloth = SoftBody.cloth(columns = 8, rows = 8, spacing = 0.25f)
        val initialBottom = cloth.particle(7 * 8).position.y
        repeat(240) { cloth.step(1f / 60f) }
        assertTrue(cloth.meanStretchError() < 0.2f, "stretch ${cloth.meanStretchError()}")
        assertTrue(cloth.particle(0).position.y == 0f)
        assertTrue(cloth.particle(7 * 8).position.y <= initialBottom + 0.1f)
        assertTrue(SoftBody.clothArea(cloth, 8, 8) > 1f)
    }

    @Test
    public fun clothRestsOnGroundPlane() {
        val cloth =
            SoftBody.cloth(
                columns = 6,
                rows = 6,
                spacing = 0.3f,
                origin = Vec3(0f, 0.2f, 0f),
                pinTopRow = false,
            )
        repeat(240) { cloth.step(1f / 60f, groundPlane = Plane.ground(0f)) }
        for (particle in cloth.particles()) {
            assertTrue(particle.position.y >= -0.01f, "below ground: ${particle.position}")
        }
    }

    @Test
    public fun ropeSwingsAndKeepsLength() {
        val rope =
            SoftBody.rope(
                segments = 10,
                segmentLength = 0.2f,
                start = Vec3(0f, 2f, 0f),
                direction = Vec3(1f, 0f, 0f),
            )
        repeat(240) { rope.step(1f / 60f) }
        assertTrue(rope.maxStretch() < 1.3f, "stretch ${rope.maxStretch()}")
        assertTrue(rope.particle(10).position.y < 2f)
        assertEquals(Vec3(0f, 2f, 0f), rope.particle(0).position)
    }

    @Test
    public fun jellyCubeSettlesOnGround() {
        val jelly =
            SoftBody.jellyCube(
                resolution = 3,
                size = 0.6f,
                centre = Vec3(0f, 0.8f, 0f),
            )
        repeat(300) { jelly.step(1f / 60f, groundPlane = Plane.ground(0f)) }
        val com = jelly.centreOfMass()
        assertTrue(com.y > 0.05f && com.y < 0.8f, "com y ${com.y}")
        for (particle in jelly.particles()) {
            assertTrue(particle.position.y >= -0.05f)
            assertTrue(particle.position.isFinite())
        }
    }

    @Test
    public fun clothTearsUnderExtremeStretch() {
        val cloth = SoftBody.cloth(columns = 4, rows = 4, spacing = 0.25f)
        cloth.tearFactor = 1.5f
        val bottom = cloth.particle(15)
        bottom.pin(Vec3(0.75f, -5f, 0f))
        repeat(30) { cloth.step(1f / 60f) }
        assertTrue(cloth.intactSpringCount < cloth.springCount)
        cloth.repairAll()
        assertEquals(cloth.springCount, cloth.intactSpringCount)
    }

    @Test
    public fun softBodyDeterministic() {
        fun run(): Long {
            val cloth = SoftBody.cloth(columns = 6, rows = 6, spacing = 0.25f)
            repeat(120) {
                cloth.applyUniformForce(Vec3(2f, 0f, 1f))
                cloth.step(1f / 60f)
            }
            return cloth.stateHash()
        }
        assertEquals(run(), run())
    }

    // ---- SPH ----

    @Test
    public fun sphKernelsBehave() {
        val h = 0.1f
        assertTrue(SphKernels.poly6(0f, h) > 0f)
        assertClose(0f, SphKernels.poly6(h * h, h))
        assertTrue(SphKernels.spikyGradientFactor(0.05f, h) < 0f)
        assertClose(0f, SphKernels.spikyGradientFactor(h, h))
        assertTrue(SphKernels.viscosityLaplacian(0.05f, h) > 0f)
        assertClose(0f, SphKernels.viscosityLaplacian(h, h))
    }

    @Test
    public fun sphFluidSettlesInContainer() {
        val fluid =
            SphFluid(
                smoothingRadius = 0.12f,
                particleMass = SphFluid.massForSpacing(1000f, 0.06f),
                restDensity = 1000f,
                gasConstant = 30f,
                viscosity = 1.0f,
            )
        fluid.bounds = Aabb(Vec3(-0.5f, 0f, -0.5f), Vec3(0.5f, 2f, 0.5f))
        val added =
            fluid.addBlock(
                Vec3(-0.3f, 0.3f, -0.3f),
                Vec3(0.3f, 0.9f, 0.3f),
                spacing = 0.06f,
            )
        assertTrue(added > 100)
        val initialCom = fluid.centreOfMass()
        repeat(240) { fluid.step(1f / 240f) }
        val com = fluid.centreOfMass()
        assertTrue(com.y < initialCom.y, "fluid did not fall: $initialCom -> $com")
        assertTrue(com.y > 0f)
        for (particle in fluid.particles()) {
            assertTrue(particle.position.isFinite())
            assertTrue(particle.position.y >= -0.001f)
            assertTrue(abs(particle.position.x) <= 0.501f)
        }
        assertTrue(fluid.meanDensity() > 0f)
    }

    @Test
    public fun sph2dKeepsZZeroAndDeterministic() {
        fun run(): Long {
            val fluid =
                SphFluid(
                    smoothingRadius = 0.15f,
                    particleMass = 0.5f,
                    restDensity = 100f,
                    gasConstant = 100f,
                    viscosity = 0.2f,
                    twoDimensional = true,
                )
            fluid.bounds = Aabb(Vec3(-1f, 0f, -1f), Vec3(1f, 3f, 1f))
            fluid.addBlock(Vec3(-0.4f, 0.5f, 0f), Vec3(0.4f, 1.2f, 0f), spacing = 0.09f)
            repeat(120) { fluid.step(1f / 240f) }
            for (particle in fluid.particles()) {
                assertClose(0f, particle.position.z)
                assertClose(0f, particle.velocity.z)
            }
            return fluid.stateHash()
        }
        assertEquals(run(), run())
    }

    @Test
    public fun sphNeighbourSearchFindsCloseParticles() {
        val fluid = SphFluid(smoothingRadius = 0.2f)
        val a = fluid.addParticle(Vec3.ZERO)
        fluid.addParticle(Vec3(0.1f, 0f, 0f))
        fluid.addParticle(Vec3(5f, 0f, 0f))
        val neighbours = fluid.neighboursOf(a)
        assertEquals(listOf(0, 1), neighbours)
        assertTrue(SphFluid.suggestedTimeStep(0.1f, 2000f, 5f) > 0f)
    }

    // ---- Vehicle ----

    @Test
    public fun carSettlesOnSuspension() {
        val vehicle = RaycastVehicle.car(0, Vec3(0f, 1.2f, 0f))
        vehicle.chassis.canSleep = false
        val ground = RaycastVehicle.flatGround(0f)
        repeat(300) { vehicle.step(1f / 120f, VehicleInput.NONE, ground) }
        assertEquals(4, vehicle.groundedWheelCount())
        assertTrue(vehicle.chassis.position.y in 0.2f..1.0f, "y=${vehicle.chassis.position.y}")
        assertTrue(abs(vehicle.chassis.velocity.y) < 0.5f)
        for (wheel in vehicle.wheels) {
            assertTrue(wheel.load > 0f)
            assertTrue(wheel.compressionFraction() in 0f..1f)
        }
    }

    @Test
    public fun carAcceleratesAndBrakes() {
        val vehicle = RaycastVehicle.car(0, Vec3(0f, 0.8f, 0f))
        vehicle.chassis.canSleep = false
        val ground = RaycastVehicle.flatGround(0f)
        repeat(120) { vehicle.step(1f / 120f, VehicleInput.NONE, ground) }
        repeat(360) {
            vehicle.step(1f / 120f, VehicleInput(throttle = 1f), ground)
        }
        val speed = vehicle.forwardSpeed()
        assertTrue(speed > 3f, "car did not accelerate: $speed m/s")
        assertTrue(vehicle.chassis.position.z < -2f)
        repeat(360) {
            vehicle.step(1f / 120f, VehicleInput(brake = 1f), ground)
        }
        assertTrue(abs(vehicle.forwardSpeed()) < abs(speed) * 0.5f)
    }

    @Test
    public fun ackermannInnerWheelTurnsMore() {
        val vehicle = RaycastVehicle.car(0, Vec3(0f, 0.8f, 0f))
        val (left, right) = vehicle.ackermannAngles(0.4f)
        // Turning right: right (inner) wheel angle larger.
        assertTrue(right > left, "left=$left right=$right")
        assertTrue(left > 0f)
        val (leftNeg, rightNeg) = vehicle.ackermannAngles(-0.4f)
        assertTrue(abs(leftNeg) > abs(rightNeg))
        assertTrue(
            RaycastVehicle.turningRadius(vehicle.wheelbase(), 0.55f) > vehicle.wheelbase(),
        )
    }

    @Test
    public fun carSteersWhileDriving() {
        val vehicle = RaycastVehicle.car(0, Vec3(0f, 0.8f, 0f))
        vehicle.chassis.canSleep = false
        val ground = RaycastVehicle.flatGround(0f)
        repeat(120) { vehicle.step(1f / 120f, VehicleInput.NONE, ground) }
        repeat(240) {
            vehicle.step(
                1f / 120f,
                VehicleInput(throttle = 0.7f, steering = 1f),
                ground,
            )
        }
        assertTrue(vehicle.forwardSpeed() > 1f)
        assertTrue(
            abs(vehicle.chassis.angularVelocity.y) > 0.01f,
            "car did not yaw: ${vehicle.chassis.angularVelocity}",
        )
    }

    @Test
    public fun heightfieldSamplerInterpolates() {
        val heights =
            floatArrayOf(
                0f,
                1f,
                2f,
                3f,
            )
        val sampler = RaycastVehicle.heightfieldGround(heights, 2, 2, 10f)
        val centre = sampler.sample(Vec3(5f, 0f, 5f))
        assertNotNull(centre)
        assertClose(1.5f, centre.height, 0.01f)
        assertTrue(centre.normal.y > 0f && centre.normal.y < 1f)
    }

    // ---- Islands ----

    @Test
    public fun islandBuilderGroupsDeterministically() {
        val islands =
            IslandBuilder.build(
                listOf(0, 1, 2, 3, 4),
                listOf(BodyLink(0, 1), BodyLink(1, 2), BodyLink(3, 4)),
            )
        assertEquals(2, islands.size)
        assertEquals(listOf(0, 1, 2), islands[0].bodyIds)
        assertEquals(listOf(3, 4), islands[1].bodyIds)
        val singletons = IslandBuilder.build(listOf(5, 3), emptyList())
        assertEquals(listOf(3), singletons[0].bodyIds)
        assertFailsWith<IllegalArgumentException> {
            IslandBuilder.build(listOf(0), listOf(BodyLink(0, 9)))
        }
    }

    @Test
    public fun islandSleepAndWakePropagation() {
        val bodies = (0..2).map { RigidBody3D.sphere(it, Vec3(it * 1f, 0f, 0f), 0.5f) }
        val byId = bodies.associateBy { it.id }
        val islands =
            IslandBuilder.build(
                listOf(0, 1, 2),
                listOf(BodyLink(0, 1), BodyLink(1, 2)),
            )
        val manager = IslandSleepManager(sleepDelaySeconds = 0.2f)
        var fellAsleep: List<Int> = emptyList()
        repeat(30) { fellAsleep = manager.update(islands, byId, 1f / 60f) }
        assertTrue(bodies.all { it.isSleeping })
        assertTrue(fellAsleep.isEmpty() || fellAsleep == listOf(0))
        assertTrue(manager.wakeIslandOf(1, islands, byId))
        assertTrue(bodies.none { it.isSleeping })
        // Fast member keeps island awake and wakes sleepers.
        bodies[0].sleep()
        bodies[1].velocity = Vec3(5f, 0f, 0f)
        manager.update(islands, byId, 1f / 60f)
        assertFalse(bodies[0].isSleeping)
        assertEquals(3, BodyDiagnostics.awakeDynamicCount(bodies))
        assertNotNull(BodyDiagnostics.boundsOf(bodies, 0.5f))
    }
}

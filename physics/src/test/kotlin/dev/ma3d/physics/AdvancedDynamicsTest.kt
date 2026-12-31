package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdvancedDynamicsTest {
    @Test
    fun `velocity motor spins hinge toward target speed and respects cap`() {
        val anchor = RigidBody3D.staticBody(1, Vec3.ZERO)
        val arm = RigidBody3D.box(2, Vec3(0.5f, 0f, 0f), Vec3(0.5f, 0.05f, 0.05f), mass = 2f)
        val hinge =
            MotorizedHinge(
                anchor,
                arm,
                Vec3.UNIT_Z,
                MotorProfile(mode = MotorMode.VELOCITY, targetSpeed = 3f, maxImpulse = 0.05f),
            )
        hinge.solve(1f / 60f)
        assertTrue(hinge.isStalled, "tiny cap must stall against inertia")
        assertTrue(arm.angularVelocity.z > 0f)
        hinge.profile = MotorProfile(mode = MotorMode.VELOCITY, targetSpeed = 3f, maxImpulse = 100f)
        repeat(30) { hinge.solve(1f / 60f) }
        assertEquals(3f, hinge.angularSpeed(), 0.05f)
        assertFalse(hinge.isStalled)
    }

    @Test
    fun `position motor drives hinge angle to target`() {
        val anchor = RigidBody3D.staticBody(1, Vec3.ZERO)
        val arm = RigidBody3D.box(2, Vec3(0.5f, 0f, 0f), Vec3(0.5f, 0.05f, 0.05f), mass = 1f)
        val hinge =
            MotorizedHinge(
                anchor,
                arm,
                Vec3.UNIT_Z,
                MotorProfile(mode = MotorMode.POSITION, targetPosition = 1.0f, maxImpulse = 50f, maxSpeed = 3f),
            )
        repeat(240) {
            hinge.solve(1f / 60f)
            arm.integrate(1f / 60f, Vec3.ZERO)
        }
        assertEquals(1.0f, hinge.angle(), 0.08f, "angle=${hinge.angle()}")
    }

    @Test
    fun `hinge limits stop rotation beyond max angle`() {
        val anchor = RigidBody3D.staticBody(1, Vec3.ZERO)
        val arm = RigidBody3D.box(2, Vec3(0.5f, 0f, 0f), Vec3(0.5f, 0.05f, 0.05f), mass = 1f)
        val hinge =
            MotorizedHinge(
                anchor,
                arm,
                Vec3.UNIT_Z,
                MotorProfile(mode = MotorMode.DISABLED),
                minAngle = -0.5f,
                maxAngle = 0.5f,
            )
        // Limits are relative to the construction pose; rotate past them.
        arm.orientation = Quat.axisAngle(Vec3.UNIT_Z, 0.6f)
        arm.angularVelocity = Vec3(0f, 0f, 5f)
        assertTrue(hinge.atLimit())
        hinge.solve(1f / 60f)
        assertTrue(hinge.angularSpeed() < 0f, "limit must push back, speed=${hinge.angularSpeed()}")
        assertTrue(hinge.lastLimitImpulse != 0f)
    }

    @Test
    fun `slider motor moves elevator and enforces travel limits`() {
        val shaft = RigidBody3D.staticBody(1, Vec3.ZERO)
        val cabin = RigidBody3D.box(2, Vec3(0f, 0f, 0f), Vec3(1f, 1f, 1f), mass = 100f)
        val slider =
            MotorizedSlider(
                shaft,
                cabin,
                Vec3.UP,
                MotorProfile(mode = MotorMode.POSITION, targetPosition = 5f, maxImpulse = 100_000f, maxSpeed = 2f),
                minOffset = 0f,
                maxOffset = 5f,
            )
        repeat(600) {
            slider.solve(1f / 60f)
            cabin.integrate(1f / 60f, Vec3.ZERO)
        }
        assertEquals(5f, slider.offset(), 0.15f, "offset=${slider.offset()}")
        assertTrue(abs(slider.speed()) < 0.3f)
    }

    @Test
    fun `humanoid ragdoll masses sum and bones are placed`() {
        val ragdoll = RagdollBuilder.humanoid(totalMass = 80f, origin = Vec3(10f, 0f, 0f))
        assertEquals(11, ragdoll.bodies.size)
        assertEquals(80f, ragdoll.totalMass(), 0.01f)
        assertEquals(10f, ragdoll.body("pelvis").position.x, 1e-4f)
        val com = ragdoll.centreOfMass()
        assertTrue(com.y in 0.7f..1.3f, "com y=${com.y}")
        assertTrue(ragdoll.isAtRest())
        ragdoll.applyImpulseToBone("head", Vec3(0f, 0f, -40f))
        assertFalse(ragdoll.isAtRest())
        assertFailsWith<IllegalArgumentException> { ragdoll.body("tail") }
    }

    @Test
    fun `ragdoll builder validates hierarchy`() {
        assertFailsWith<IllegalArgumentException> {
            RagdollBuilder.build(
                listOf(RagdollBoneDef("a", "missing", Vec3.ZERO, Vec3.UP, 0.1f, 1f)),
                emptyList(),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            RagdollBuilder.build(
                listOf(
                    RagdollBoneDef("a", null, Vec3.ZERO, Vec3.UP, 0.1f, 1f),
                    RagdollBoneDef("a", null, Vec3.ZERO, Vec3.UP, 0.1f, 1f),
                ),
                emptyList(),
            )
        }
    }

    @Test
    fun `ragdoll limits push an over bent joint back`() {
        val ragdoll = RagdollBuilder.humanoid()
        val shin = ragdoll.body("shinL")
        // Bend the shin 2.5 rad sideways, beyond its 2.2 swing limit... use head instead (0.7 limit).
        val head = ragdoll.body("head")
        head.orientation = Quat.axisAngle(Vec3.UNIT_X, 1.4f)
        val violation = ragdoll.applyLimits(1f / 60f)
        assertTrue(violation > 0.5f, "violation=$violation")
        assertTrue(head.angularVelocity.x < 0f, "corrective spin expected, w=${head.angularVelocity}")
        assertEquals(0f, shin.angularVelocity.length(), 1e-6f)
    }

    @Test
    fun `sampled buoyancy floats a light box and sinks a dense one`() {
        val surface = WaveSurface.calm(0f)
        val buoyancy = SampledBuoyancy(surface, fluidDensity = 1000f, dragCoefficient = 0f)
        val half = Vec3(0.5f, 0.5f, 0.5f)
        val samples = SampledBuoyancy.boxSamples(half, divisions = 4)
        val volume = ShapeVolumes.box(half)
        // Wood-density box half submerged: buoyancy balances weight.
        val wood = RigidBody3D.box(1, Vec3(0f, 0f, 0f), half, mass = 500f)
        val report = buoyancy.applyTo(wood, volume, samples, timeSeconds = 0f)
        assertTrue(report.submergedFraction in 0.4f..0.6f, "fraction=${report.submergedFraction}")
        assertEquals(500f * 9.81f, report.buoyantForce.y, 60f)
        // Fully submerged dense box: buoyancy < weight.
        val steel = RigidBody3D.box(2, Vec3(0f, -2f, 0f), half, mass = 7800f)
        val steelReport = buoyancy.applyTo(steel, volume, samples, timeSeconds = 0f)
        assertEquals(1f, steelReport.submergedFraction, 1e-6f)
        assertTrue(steelReport.buoyantForce.y < 7800f * 9.81f)
        // Dry box: nothing.
        val dry = RigidBody3D.box(3, Vec3(0f, 5f, 0f), half, mass = 10f)
        assertEquals(0f, buoyancy.applyTo(dry, volume, samples, 0f).submergedFraction, 1e-6f)
    }

    @Test
    fun `sampled buoyancy rights a heeled boat`() {
        val buoyancy = SampledBuoyancy(WaveSurface.calm(0f), dragCoefficient = 0f)
        val half = Vec3(1.5f, 0.4f, 0.6f)
        val boat =
            RigidBody3D.box(
                1,
                Vec3(0f, 0f, 0f),
                half,
                mass = 400f,
                orientation = Quat.axisAngle(Vec3.UNIT_Z, 0.4f),
            )
        val report =
            buoyancy.applyTo(boat, ShapeVolumes.box(half), SampledBuoyancy.boxSamples(half, 5), timeSeconds = 0f)
        assertTrue(report.submergedFraction in 0.2f..0.8f)
        // Centre of buoyancy shifts toward the immersed (low) side: heeled
        // +Z rotation lowers the -X side, so buoyancy centre x < 0, which
        // creates a righting torque about Z (positive? sign checked via force application).
        assertTrue(report.centreOfBuoyancy.x < 0f, "cob=${report.centreOfBuoyancy}")
        boat.integrate(1f / 60f, Vec3.ZERO)
        // Righting: angular velocity should oppose the heel (negative Z spin
        // would increase heel for +Z rotation? heel angle decreases when w_z < 0).
        assertTrue(boat.angularVelocity.z < 0f, "w=${boat.angularVelocity}")
    }

    @Test
    fun `wave surface is deterministic and bounded`() {
        val sea = WaveSurface.gentleSea(2f)
        val h1 = sea.heightAt(3f, -4f, 1.5f)
        val h2 = sea.heightAt(3f, -4f, 1.5f)
        assertEquals(h1, h2, 0f)
        assertTrue(abs(h1 - 2f) <= 0.21f)
        val normal = sea.normalAt(3f, -4f, 1.5f)
        assertEquals(1f, normal.length(), 1e-5f)
        assertTrue(normal.y > 0.9f)
    }

    @Test
    fun `wing lift grows with angle then stalls`() {
        val wing = WingProfile(area = 10f)
        val cl0 = wing.liftCoefficient(0f)
        val clSmall = wing.liftCoefficient(0.1f)
        val clStall = wing.liftCoefficient(0.26f)
        val clDeep = wing.liftCoefficient(0.8f)
        assertEquals(0f, cl0, 1e-6f)
        assertTrue(clSmall > 0.4f)
        assertTrue(clStall >= clSmall)
        assertTrue(clDeep < clStall, "post-stall lift must drop: $clDeep vs $clStall")
        assertTrue(wing.dragCoefficient(0.8f) > wing.dragCoefficient(0.1f))
    }

    @Test
    fun `wing forces point up in level flight and drag opposes motion`() {
        val wing = WingProfile(area = 16f)
        // Flying toward -Z at 50 m/s, slight nose-up via velocity tilt.
        val forces =
            Aerodynamics.wingForces(
                profile = wing,
                velocity = Vec3(0f, -2f, -50f),
                forward = Vec3.FORWARD,
                up = Vec3.UP,
            )
        assertTrue(forces.lift.y > 0f, "lift=${forces.lift}")
        assertTrue(forces.drag.z > 0f, "drag must oppose -Z motion: ${forces.drag}")
        assertFalse(forces.stalled)
        val stalled =
            Aerodynamics.wingForces(wing, Vec3(0f, -30f, -20f), Vec3.FORWARD, Vec3.UP)
        assertTrue(stalled.stalled, "aoa=${stalled.angleOfAttack}")
        assertEquals(0f, Aerodynamics.wingForces(wing, Vec3.ZERO, Vec3.FORWARD, Vec3.UP).total.length(), 1e-6f)
    }

    @Test
    fun `magnus force curves a spinning ball sideways`() {
        // Topspin while moving -Z is -X angular velocity (top of the ball
        // moves forward): Magnus force pushes down.
        val force = Aerodynamics.magnusForce(Vec3(-10f, 0f, 0f), Vec3(0f, 0f, -20f), coefficient = 0.01f)
        assertTrue(force.y < 0f, "topspin dips: $force")
        // Backspin lifts.
        val backspin = Aerodynamics.magnusForce(Vec3(10f, 0f, 0f), Vec3(0f, 0f, -20f), 0.01f)
        assertTrue(backspin.y > 0f)
        assertTrue(Aerodynamics.airDensityAtAltitude(8500f) < Aerodynamics.SEA_LEVEL_DENSITY * 0.4f)
        val stall = Aerodynamics.stallSpeed(WingProfile(area = 16f), mass = 1000f)
        assertTrue(stall in 20f..35f, "stall speed $stall")
    }

    @Test
    fun `wind field shear and gusts are deterministic`() {
        val wind = WindField(Vec3(5f, 0f, 0f), shearPerMetre = 0.1f, gustAmplitude = 2f, seed = 7L)
        val low = wind.velocityAt(Vec3(0f, 0f, 0f), 1f)
        val high = wind.velocityAt(Vec3(0f, 100f, 0f), 1f)
        assertTrue(high.x > low.x + 5f, "shear: low=$low high=$high")
        assertEquals(low, wind.velocityAt(Vec3(0f, 0f, 0f), 1f))
        val calm = WindField(Vec3(1f, 2f, 3f))
        assertEquals(Vec3(1f, 2f, 3f), calm.velocityAt(Vec3(9f, 9f, 9f), 99f))
    }
}

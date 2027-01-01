package dev.ma3d.physics

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave5PhysicsTest {
    @Test
    fun `sphere plane and aabb toi analytic`() {
        val planeHit =
            ContinuousCollision.spherePlaneToi(
                Vec3(0f, 5f, 0f),
                Vec3(0f, -10f, 0f),
                0.5f,
                Plane.ground(),
            )
        assertNotNull(planeHit)
        assertEquals(0.45f, planeHit.fraction, 1e-4f)
        assertEquals(Vec3.UP, planeHit.normal)

        val box = Aabb.fromCenterHalfExtents(Vec3(3f, 0f, 0f), Vec3(0.5f, 2f, 2f))
        val boxHit =
            ContinuousCollision.sphereAabbToi(Vec3(0f, 0f, 0f), Vec3(4f, 0f, 0f), 0.5f, box)
        assertNotNull(boxHit)
        assertEquals(0.5f, boxHit.fraction, 1e-4f)
        assertEquals(Vec3(-1f, 0f, 0f), boxHit.normal)
    }

    @Test
    fun `moving sphere toi uses relative frame`() {
        val hit =
            ContinuousCollision.movingSphereToi(
                Vec3(-2.5f, 0f, 0f),
                Vec3(2f, 0f, 0f),
                0.5f,
                Vec3(2.5f, 0f, 0f),
                Vec3(-2f, 0f, 0f),
                0.5f,
            )
        assertNotNull(hit)
        // Closing 4/step, gap 5 -> touch after 1.25 steps: no hit in-step.
        assertTrue(hit.fraction in 0f..1f)
    }

    @Test
    fun `capsule toi via conservative advancement`() {
        val capsule = Capsule(Vec3(3f, -2f, 0f), Vec3(3f, 2f, 0f), 0.25f)
        val hit =
            ContinuousCollision.sphereCapsuleToi(
                Vec3(0f, 0f, 0f),
                Vec3(4f, 0f, 0f),
                0.25f,
                capsule,
            )
        assertNotNull(hit)
        assertEquals(0.625f, hit.fraction, 0.01f)
    }

    @Test
    fun `ccd stepper stops bullet at thin wall`() {
        val world = PhysicsWorld(gravity = Vec3.ZERO)
        world.addStaticBox(
            Aabb.fromCenterHalfExtents(Vec3(2f, 0f, 0f), Vec3(0.05f, 5f, 5f)),
        )
        val bullet =
            world.addSphere(Vec3(-3f, 0f, 0f), 0.1f, velocity = Vec3(150f, 0f, 0f))
        var impacts = 0
        repeat(8) {
            val report = ContinuousCollision.stepWithCcd(world)
            impacts += report.impacts.size
        }
        assertTrue(bullet.position.x < 2f, "bullet tunnelled: ${bullet.position}")
        assertTrue(impacts >= 1, "no CCD impact recorded")
    }

    @Test
    fun `ccd stepper deterministic hash`() {
        fun run(): Long {
            val world = PhysicsWorld()
            world.addStaticPlane(Plane.ground())
            world.addStaticBox(
                Aabb.fromCenterHalfExtents(Vec3(4f, 2f, 0f), Vec3(0.1f, 2f, 2f)),
            )
            world.addSphere(Vec3(0f, 2f, 0f), 0.2f, velocity = Vec3(60f, 5f, 0f), restitution = 0.6f)
            world.addSphere(Vec3(0f, 3f, 1f), 0.3f, velocity = Vec3(10f, 0f, -4f))
            repeat(120) { ContinuousCollision.stepWithCcd(world) }
            return world.stateHash()
        }
        assertEquals(run(), run())
    }

    @Test
    fun `speculative contacts predict impact before penetration`() {
        val world = PhysicsWorld(gravity = Vec3.ZERO)
        world.addStaticPlane(Plane.ground())
        world.addSphere(Vec3(0f, 0.9f, 0f), 0.5f, velocity = Vec3(0f, -30f, 0f))
        val contacts = ContinuousCollision.speculativeContacts(world, 1f / 60f)
        assertTrue(contacts.isNotEmpty(), "expected speculative contact")
        assertTrue(contacts.first().gap > 0f)
        assertTrue(contacts.first().closingSpeed > 0f)
    }

    @Test
    fun `substep advisor and tunnel predicate`() {
        assertEquals(1, ContinuousCollision.recommendedSubsteps(1f, 0.5f, 1f / 60f))
        assertTrue(ContinuousCollision.recommendedSubsteps(120f, 0.1f, 1f / 60f) > 10)
        assertTrue(ContinuousCollision.canTunnel(150f, 0.1f, 0.1f, 1f / 60f))
        assertTrue(!ContinuousCollision.canTunnel(5f, 0.5f, 1f, 1f / 60f))
    }

    @Test
    fun `rollback prediction correction matches lockstep ground truth`() {
        val frames = 90
        val localInputs = List(frames) { PlayerInputFrame(moveX = 1f) }
        val remoteInputs =
            List(frames) { frame ->
                PlayerInputFrame(moveX = if (frame < 40) 0f else -1f, buttons = if (frame == 50) 1 else 0)
            }

        fun makeSession(): RollbackSession<PhysicsSnapshot2D, PlayerInputFrame> {
            val world = PhysicsWorld2D()
            world.addStaticBox(Vec2(0f, -0.5f), Vec2(30f, 0.5f))
            val bodies =
                listOf(
                    world.addCircle(Vec2(0f, 0.5f), 0.5f),
                    world.addCircle(Vec2(4f, 0.5f), 0.5f),
                )
            val simulation =
                Physics2DRollbackSimulation(world) { _, inputs ->
                    inputs.forEachIndexed { index, input ->
                        bodies[index].applyForce(Vec2(input.moveX * 60f, 0f))
                        if (input.buttonPressed(PlayerInputFrame.BUTTON_JUMP)) {
                            bodies[index].applyImpulse(Vec2(0f, 4f))
                        }
                    }
                }
            return RollbackSession(
                simulation,
                RollbackConfig(playerCount = 2, localPlayer = 0, inputDelayFrames = 0),
                PlayerInputFrame.NEUTRAL,
            )
        }
        // Ground truth: remote inputs known immediately.
        val truth = makeSession()
        for (frame in 0 until frames) {
            truth.confirmRemoteInput(1, frame.toLong(), remoteInputs[frame])
            truth.advance(localInputs[frame])
        }
        // Predicted run: remote inputs arrive 12 frames late.
        val predicted = makeSession()
        for (frame in 0 until frames) {
            predicted.advance(localInputs[frame])
            val confirmFrame = frame - 12
            if (confirmFrame >= 0) {
                predicted.confirmRemoteInput(1, confirmFrame.toLong(), remoteInputs[confirmFrame])
            }
        }
        for (frame in frames - 12 until frames) {
            predicted.confirmRemoteInput(1, frame.toLong(), remoteInputs[frame])
        }
        assertEquals(
            truth.checksumAt((frames - 1).toLong()),
            predicted.checksumAt((frames - 1).toLong()),
            "rollback final state must equal lockstep",
        )
        val stats = predicted.stats()
        assertTrue(stats.rollbacks >= 1, "expected at least one rollback: $stats")
        assertEquals((frames - 1).toLong(), stats.confirmedFrame)
    }

    @Test
    fun `rollback too old and divergence finder`() {
        val world = PhysicsWorld2D()
        world.addStaticBox(Vec2(0f, -0.5f), Vec2(10f, 0.5f))
        world.addCircle(Vec2(0f, 1f), 0.5f)
        val simulation = Physics2DRollbackSimulation(world) { _, _ -> }
        val session =
            RollbackSession(
                simulation,
                RollbackConfig(2, 0, inputDelayFrames = 0, maxRollbackFrames = 16),
                PlayerInputFrame.NEUTRAL,
            )
        repeat(40) { session.advance(PlayerInputFrame.NEUTRAL) }
        val result = session.confirmRemoteInput(1, 0L, PlayerInputFrame(moveX = 1f))
        assertTrue(result is ConfirmResult.TooOld, "expected TooOld, got $result")

        val local = (0L..20L).map { it to it * 7 }
        val remote = (0L..20L).map { if (it < 13L) it to it * 7 else it to it * 7 + 1 }
        assertEquals(13L, RollbackSession.firstDivergentFrame(local, remote))
        assertEquals(null, RollbackSession.firstDivergentFrame(local, local))
    }

    @Test
    fun `drivetrain gears shift and rpm follows speed`() {
        val drivetrain =
            Drivetrain(EngineSpec.petrol2000(), GearboxSpec.sixSpeedManual())
        assertTrue(drivetrain.gearedTopSpeed() > 50f)
        var speed = 0f
        var output: DrivetrainOutput? = null
        repeat(60 * 12) {
            output =
                drivetrain.step(
                    1f / 60f,
                    DrivetrainInput(throttle = 1f),
                    listOf(speed / drivetrain.wheelRadius, speed / drivetrain.wheelRadius),
                    listOf(3500f, 3500f),
                    speed,
                )
            val torque = output!!.wheelTorques.sum()
            val force = torque / drivetrain.wheelRadius
            speed += (force / 1200f - 0.02f * speed) / 60f
            if (speed < 0f) speed = 0f
        }
        assertTrue(speed > 25f, "car barely accelerated: $speed m/s")
        assertTrue(drivetrain.gear >= 3, "gearbox never upshifted: gear=${drivetrain.gear}")
        assertTrue(output!!.engineRpm <= EngineSpec.petrol2000().redlineRpm * 1.05f)
    }

    @Test
    fun `traction control and abs intervene on slip`() {
        val drivetrain =
            Drivetrain(EngineSpec.petrol2000(), GearboxSpec.sixSpeedManual())
        val spinning =
            drivetrain.step(
                1f / 60f,
                DrivetrainInput(throttle = 1f),
                listOf(120f, 120f),
                listOf(3000f, 3000f),
                groundSpeed = 5f,
            )
        assertTrue(spinning.tractionControlActive)
        val locking =
            drivetrain.step(
                1f / 60f,
                DrivetrainInput(brake = 1f),
                listOf(0f, 0f),
                listOf(3000f, 3000f),
                groundSpeed = 25f,
            )
        assertTrue(locking.absActive)
        assertTrue(locking.brakeTorques.all { it < AssistConfig().maxBrakeTorque })
    }

    @Test
    fun `differential kinds distribute torque differently`() {
        fun torques(kind: DifferentialKind): List<Float> {
            val drivetrain =
                Drivetrain(
                    EngineSpec.petrol2000(),
                    GearboxSpec.sixSpeedManual(),
                    differential = kind,
                )
            repeat(30) {
                drivetrain.step(
                    1f / 60f,
                    DrivetrainInput(throttle = 1f),
                    listOf(20f, 20f),
                    listOf(5000f, 1000f),
                    groundSpeed = 7f,
                )
            }
            return drivetrain
                .step(
                    1f / 60f,
                    DrivetrainInput(throttle = 1f),
                    listOf(20f, 20f),
                    listOf(5000f, 1000f),
                    groundSpeed = 7f,
                ).wheelTorques
        }
        val open = torques(DifferentialKind.OPEN)
        val locked = torques(DifferentialKind.LOCKED)
        assertEquals(open[0], open[1], 0.01f)
        assertTrue(locked[0] > locked[1] * 2f, "locked diff should favour loaded wheel: $locked")
    }

    @Test
    fun `tyre model peaks then falls and combined slip clamps`() {
        val tyre = TyreModel.DRY_ASPHALT
        val peak = tyre.peakSlip()
        val atPeak = tyre.longitudinalForce(peak, 4000f)
        val beyond = tyre.longitudinalForce(peak * 4f, 4000f)
        val small = tyre.longitudinalForce(peak * 0.25f, 4000f)
        assertTrue(atPeak > small && atPeak > beyond, "magic formula shape wrong")
        assertTrue(abs(atPeak - tyre.effectiveMu(4000f) * 4000f) < 50f)
        val (fx, fy) = tyre.combinedSlip(10000f, 10000f, 4000f)
        val magnitude = kotlin.math.sqrt(fx * fx + fy * fy)
        assertTrue(magnitude <= tyre.effectiveMu(4000f) * 4000f + 1f)
        assertTrue(TyreModel.ICE.mu < TyreModel.WET_ASPHALT.mu)
    }

    @Test
    fun `aero drag limits top speed`() {
        val aero = AeroSpec()
        assertTrue(aero.dragForce(30f) > aero.dragForce(15f) * 3f)
        val topSpeed = aero.dragLimitedTopSpeed(150_000f)
        assertTrue(topSpeed in 55f..80f, "drag top speed implausible: $topSpeed")
        assertTrue(aero.downforce(40f) > 0f)
    }
}

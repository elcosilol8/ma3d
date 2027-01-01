package dev.ma3d.physics

import dev.ma3d.ecs.World
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave7PhysicsTest {
    private fun coupledTank(): CoupledSoftFluidSystem {
        val system =
            CoupledSoftFluidSystem(
                config = SoftFluidCouplingConfig(particleVolume = 0.00006f),
            )
        system.pbf.addContainer(Aabb(Vec3(-0.6f, 0f, -0.6f), Vec3(0.6f, 1.2f, 0.6f)))
        system.pbf.fillBlock(Vec3(-0.4f, 0.05f, -0.4f), Vec3(0.4f, 0.45f, 0.4f), spacing = 0.1f)
        return system
    }

    @Test
    fun `xpbd particle submerged in pbf fluid receives buoyancy`() {
        val system = coupledTank()
        val floater = system.xpbd.addParticle(Vec3(0f, 0.25f, 0f), mass = 0.05f, radius = 0.08f)
        var report = system.step(1f / 60f)
        repeat(30) { report = system.step(1f / 60f) }
        assertTrue(system.isFinite())
        assertTrue(report.submergedParticles >= 1, "expected submerged particle, got $report")
        assertTrue(system.submergedFraction(floater) > 0f)
        assertTrue(report.totalBuoyancyForce > 0f)
        // Buoyancy should keep it from sinking to the tank floor.
        assertTrue(
            system.xpbd.particles[floater]
                .position.y > 0.02f,
        )
    }

    @Test
    fun `coupled system syncs ecs components and presenter frame`() {
        val system = coupledTank()
        val rope =
            XpbdWorld.buildRope(
                system.xpbd,
                Vec3(-0.5f, 0.9f, 0f),
                Vec3(0.5f, 0.9f, 0f),
                segments = 8,
                totalMass = 0.5f,
                pinStart = true,
                pinEnd = true,
            )
        val ecs = World()
        val ropeEntity = ecs.createEntity()
        ecs.set(ropeEntity, SoftBodyComponent(rope.first(), rope.size, "rope"))
        val particleEntity = ecs.createEntity()
        ecs.set(particleEntity, XpbdParticleComponent(rope[4]))
        val fluidEntity = ecs.createEntity()
        ecs.set(fluidEntity, PbfParticleComponent(0))
        repeat(20) { system.step(1f / 60f, ecs) }
        val presenter = assertNotNull(ecs.get<SoftBodyPresenterComponent>(ropeEntity))
        assertTrue(presenter.boundsSize().x > 0.5f)
        val particleState = assertNotNull(ecs.get<ParticleStateComponent>(particleEntity))
        assertEquals(ParticleSolverKind.XPBD, particleState.kind)
        val interpolated = particleState.interpolated(0.5f)
        assertTrue(interpolated.isFinite())
        val frame = system.presenterFrame()
        assertEquals(system.xpbd.particles.size, frame.countOf(ParticleSolverKind.XPBD))
        assertEquals(system.pbf.particles.size, frame.countOf(ParticleSolverKind.PBF))
        assertEquals(frame.particleCount, frame.interpolatedPositions(0.5f).size)
        assertTrue(frame.bounds().second.y >= frame.bounds().first.y)
        assertTrue(frame.sampleVelocity(frame.centroid(), 2f).isFinite())
    }

    @Test
    fun `kinematic anchor drags pin at clamped speed and emitter spawns fluid`() {
        val system = CoupledSoftFluidSystem()
        val anchorParticle = system.xpbd.addPinnedParticle(Vec3(0f, 1f, 0f))
        val hanging = system.xpbd.addParticle(Vec3(0f, 0.6f, 0f), mass = 0.2f)
        system.xpbd.addDistance(anchorParticle, hanging)
        val ecs = World()
        val anchorEntity = ecs.createEntity()
        ecs.set(
            anchorEntity,
            KinematicAnchorComponent(anchorParticle, Vec3(5f, 1f, 0f), maxSpeed = 1f),
        )
        val emitterEntity = ecs.createEntity()
        ecs.set(
            emitterEntity,
            FluidEmitterComponent(
                origin = Vec3(0f, 2f, 0f),
                direction = Vec3(0f, -1f, 0f),
                speed = 1f,
                particlesPerSecond = 60f,
            ),
        )
        val report = system.step(1f / 60f, ecs)
        // Anchor moved at most maxSpeed * dt toward the far target.
        assertTrue(
            system.xpbd.particles[anchorParticle]
                .position.x <= 1f / 60f + 1e-5f,
        )
        assertTrue(report.emittedParticles >= 1)
        assertTrue(system.pbf.particles.isNotEmpty())
    }

    @Test
    fun `coupled snapshot restore reproduces hash`() {
        val system = coupledTank()
        XpbdWorld.buildRope(
            system.xpbd,
            Vec3(-0.5f, 0.9f, 0f),
            Vec3(0.5f, 0.9f, 0f),
            segments = 6,
            totalMass = 0.4f,
            pinStart = true,
            pinEnd = true,
        )
        repeat(30) { system.step(1f / 60f) }
        val snapshot = system.snapshot()
        val hashAtSnapshot = system.stateHash()
        repeat(30) { system.step(1f / 60f) }
        val hashAfter = system.stateHash()
        system.restore(snapshot)
        assertEquals(hashAtSnapshot, system.stateHash())
        repeat(30) { system.step(1f / 60f) }
        assertEquals(hashAfter, system.stateHash())
    }

    @Test
    fun `deep vehicle accelerates steers and brakes`() {
        val vehicle = DeepVehicleSimulation.hatchback()
        val ground = RaycastVehicle.flatGround(0f)
        repeat(30) { vehicle.step(1f / 60f, DeepVehicleInput.NONE, ground) }
        val settledY = vehicle.chassis.position.y
        assertTrue(settledY > 0.2f && settledY < 1.2f, "chassis settled at $settledY")
        repeat(240) {
            vehicle.step(1f / 60f, DeepVehicleInput(throttle = 1f), ground)
        }
        val speedAfterLaunch = vehicle.forwardSpeed()
        assertTrue(speedAfterLaunch > 5f, "launch speed $speedAfterLaunch")
        assertTrue(vehicle.telemetry()!!.groundedWheels >= 3)
        val yawBefore = vehicle.chassis.orientation.y
        repeat(120) {
            vehicle.step(
                1f / 60f,
                DeepVehicleInput(throttle = 0.5f, steering = 0.7f),
                ground,
            )
        }
        assertTrue(abs(vehicle.chassis.orientation.y - yawBefore) > 0.01f, "vehicle should yaw")
        repeat(300) {
            vehicle.step(1f / 60f, DeepVehicleInput(brake = 1f), ground)
        }
        assertTrue(abs(vehicle.forwardSpeed()) < speedAfterLaunch * 0.4f)
        assertTrue(vehicle.chassis.position.isFinite())
    }

    @Test
    fun `deep vehicle load transfer and esc reference`() {
        val vehicle = DeepVehicleSimulation.hatchback()
        val staticLoads = vehicle.estimatedLoads(0f, 0f)
        assertTrue(staticLoads.all { it > 0f })
        val brakingLoads = vehicle.estimatedLoads(-6f, 0f)
        // Braking transfers load to the front axle (wheels 0,1).
        assertTrue(brakingLoads[0] + brakingLoads[1] > staticLoads[0] + staticLoads[1])
        val corneringLoads = vehicle.estimatedLoads(0f, 5f)
        assertTrue(corneringLoads[0] != corneringLoads[1])
        assertEquals(0f, vehicle.referenceYawRate(0.5f))
        vehicle.chassis.velocity = Vec3(0f, 0f, -12f)
        val reference = vehicle.referenceYawRate(0.4f)
        assertTrue(reference != 0f)
        assertTrue(abs(reference) <= 1.2f)
    }

    @Test
    fun `deep vehicle deterministic hash and snapshot bytes`() {
        fun run(): Pair<Long, DeepVehicleKernel> {
            val kernel = DeepVehicleKernel(DeepVehicleSimulation.hatchback())
            repeat(180) { step ->
                val input =
                    if (step < 90) {
                        floatArrayOf(1f, 0f, 0f, 0f)
                    } else {
                        floatArrayOf(0.5f, 0f, 0.4f, 0f)
                    }
                kernel.step(1f / 60f, input)
            }
            return kernel.stateHash() to kernel
        }
        val (hashA, kernelA) = run()
        val (hashB, _) = run()
        assertEquals(hashA, hashB)
        val bytes = kernelA.snapshotBytes()
        val restored = DeepVehicleKernel(DeepVehicleSimulation.hatchback())
        restored.restoreBytes(bytes)
        assertEquals(kernelA.vehicle.chassis.position, restored.vehicle.chassis.position)
        assertEquals(kernelA.vehicle.wheels[0].angularVelocity, restored.vehicle.wheels[0].angularVelocity)
    }

    @Test
    fun `deep cloth hangs in wind and presenter mesh is sane`() {
        val world = XpbdWorld()
        world.addCollider(XpbdPlaneCollider(Plane(Vec3.UP, 0f)))
        val cloth =
            DeepCloth(
                world = world,
                origin = Vec3(-0.5f, 1.6f, 0f),
                right = Vec3(1f, 0f, 0f),
                down = Vec3(0f, -1f, 0f),
                columns = 8,
                rows = 6,
                totalMass = 0.6f,
            )
        val wind = ClothWindField { _, _ -> Vec3(4f, 0f, 7f) }
        var report = cloth.step(1f / 60f, wind)
        repeat(180) { report = cloth.step(1f / 60f, wind) }
        assertTrue(report.centroid.isFinite())
        assertTrue(report.maxStrain < 0.6f, "cloth strain ${report.maxStrain}")
        // Wind pushes the free edge downwind (+Z).
        val bottomMiddle = world.particles[cloth.particleAt(6, 4)].position
        assertTrue(bottomMiddle.z > 0.05f, "cloth should billow downwind, z=${bottomMiddle.z}")
        val mesh = cloth.presenterMesh()
        assertEquals(cloth.particleIndices.size, mesh.positions.size)
        assertTrue(mesh.triangleCount > 0)
        assertTrue(mesh.surfaceArea() > 0.2f)
        assertTrue(mesh.normals.all { abs(it.length() - 1f) < 0.01f })
    }

    @Test
    fun `deep cloth tears under extreme stretch and repairs`() {
        val world = XpbdWorld(gravity = Vec3.ZERO)
        val cloth =
            DeepCloth(
                world = world,
                origin = Vec3(0f, 1f, 0f),
                right = Vec3(0.6f, 0f, 0f),
                down = Vec3(0f, -0.6f, 0f),
                columns = 4,
                rows = 4,
                totalMass = 0.4f,
                config = DeepClothConfig(tearStrain = 0.25f, fatigueRate = 50f),
                pinFirstRow = false,
            )
        cloth.pin(0, 0, Vec3(0f, 1f, 0f))
        cloth.pin(0, 4, Vec3(0.6f, 1f, 0f))
        // Yank the bottom row far away: structural links must tear.
        for (col in 0..4) {
            val particle = world.particles[cloth.particleAt(4, col)]
            particle.teleport(Vec3(col * 0.15f, -1.5f, 0f))
        }
        repeat(30) { cloth.step(1f / 60f) }
        assertTrue(cloth.tornCount() > 0, "expected torn constraints")
        val meshAfterTear = cloth.presenterMesh()
        cloth.repair()
        assertEquals(0, cloth.tornCount())
        assertTrue(cloth.presenterMesh().triangleCount >= meshAfterTear.triangleCount)
    }

    @Test
    fun `active ragdoll muscles hold pose hit limps limb and get up recovers`() {
        val ragdoll = RagdollBuilder.humanoid()
        val controller = ActiveRagdollController(ragdoll)
        val targets = ActiveRagdollController.standingTargets()
        controller.setSupportCentre(Vec3(0f, 0f, 0f))
        var report = controller.step(1f / 60f, targets)
        repeat(90) { report = controller.step(1f / 60f, targets) }
        assertEquals(RagdollMode.ANIMATED, report.mode)
        assertTrue(report.centreOfMass.y > 0.5f, "ragdoll should stay standing, com=${report.centreOfMass}")
        assertTrue(report.meanPoseError < 0.6f)
        controller.applyHit("forearmL", Vec3(2f, 1f, 0f))
        assertTrue(controller.isLimp("forearmL"))
        assertEquals(RagdollMode.PARTIAL, controller.mode)
        repeat(120) { controller.step(1f / 60f, targets) }
        assertFalse(controller.isLimp("forearmL"))
        controller.knockDown()
        assertEquals(RagdollMode.RAGDOLL, controller.mode)
        assertEquals(0f, controller.strengthScale)
        repeat(30) { controller.step(1f / 60f, targets) }
        assertTrue(controller.beginGetUp())
        repeat(180) { report = controller.step(1f / 60f, targets) }
        assertEquals(RagdollMode.ANIMATED, controller.mode)
        assertEquals(1f, controller.strengthScale)
    }

    @Test
    fun `equivalence vectors are reproducible and registry is honest`() {
        for (vector in PhysicsEquivalenceVectors.all()) {
            assertTrue(vector.isReproducible(), "vector ${vector.id} not reproducible")
            assertTrue(vector.finalHash() != 0L)
        }
        val ready = PhysicsMigrationRegistry.readySystems()
        assertTrue(ready.isNotEmpty())
        assertTrue(ready.all { it.deterministic && it.hashCovered })
        assertTrue(PhysicsMigrationRegistry.entries.all { it.portOrder > 0 })
        // Snapshot byte roundtrip on the cloth kernel.
        val kernel =
            DeepClothKernel(
                DeepCloth(
                    world = XpbdWorld(),
                    origin = Vec3(-0.5f, 1.6f, 0f),
                    right = Vec3(1f, 0f, 0f),
                    down = Vec3(0f, -1f, 0f),
                    columns = 4,
                    rows = 3,
                    totalMass = 0.3f,
                ),
            )
        repeat(30) { kernel.step(1f / 60f, floatArrayOf(1f, 0f, 0f)) }
        val bytes = kernel.snapshotBytes()
        val hashBefore = kernel.stateHash()
        repeat(30) { kernel.step(1f / 60f, floatArrayOf(1f, 0f, 0f)) }
        kernel.restoreBytes(bytes)
        assertEquals(hashBefore, kernel.stateHash())
    }
}

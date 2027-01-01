package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave6PhysicsTest {
    @Test
    fun `xpbd rope hangs and keeps segment lengths`() {
        val world = XpbdWorld()
        val rope =
            XpbdWorld.buildRope(
                world,
                Vec3(0f, 2f, 0f),
                Vec3(2f, 2f, 0f),
                segments = 10,
                totalMass = 1f,
                pinStart = true,
                pinEnd = true,
            )
        // Introduce slack: move the pinned end closer than the rope length.
        world.particles[rope.last()].teleport(Vec3(1.4f, 2f, 0f))
        repeat(240) { world.step(1f / 60f, substeps = 20) }
        val middle = world.particles[rope[5]].position
        assertTrue(middle.y < 1.8f, "rope should sag, middle y=${middle.y}")
        assertTrue(middle.y > 1.0f, "rope sagged too far, middle y=${middle.y}")
        assertTrue(XpbdMaterials.maxStretch(world) < 1.05f)
        assertEquals(Vec3(0f, 2f, 0f), world.particles[rope.first()].position)
    }

    @Test
    fun `xpbd compliance is timestep independent`() {
        fun stretchAt(
            dt: Float,
            substeps: Int,
        ): Float {
            val world = XpbdWorld(dampingPerSecond = 2f)
            val anchor = world.addPinnedParticle(Vec3.ZERO)
            val mass = world.addParticle(Vec3(0f, -1f, 0f), mass = 10f)
            world.addDistance(anchor, mass, compliance = 0.001f, restLength = 1f)
            repeat((4f / dt).toInt()) { world.step(dt, substeps) }
            return world.particles[mass].position.length()
        }
        val coarse = stretchAt(1f / 30f, 10)
        val fine = stretchAt(1f / 120f, 10)
        // Analytic: stretch = m*g*alpha = 10*9.81*0.001 = 0.0981 beyond rest.
        assertEquals(1.098f, coarse, 0.03f)
        assertEquals(coarse, fine, 0.03f)
    }

    @Test
    fun `xpbd cloth falls onto plane and settles`() {
        val world = XpbdWorld()
        world.addCollider(XpbdPlaneCollider(Plane.ground(), friction = 0.8f))
        XpbdWorld.buildCloth(
            world,
            origin = Vec3(-0.5f, 0.6f, -0.5f),
            right = Vec3(1f, 0f, 0f),
            down = Vec3(0f, 0f, 1f),
            columns = 6,
            rows = 6,
            totalMass = 0.5f,
            pinFirstRow = false,
        )
        repeat(300) { world.step(1f / 60f, substeps = 10) }
        for (particle in world.particles) {
            assertTrue(particle.position.y >= particle.radius - 0.01f)
            assertTrue(particle.position.y < 0.25f, "cloth should rest on ground, y=${particle.position.y}")
        }
        assertTrue(world.kineticEnergy() < 0.05f)
    }

    @Test
    fun `xpbd soft box keeps volume under gravity`() {
        val world = XpbdWorld()
        world.addCollider(XpbdPlaneCollider(Plane.ground()))
        val box =
            XpbdWorld.buildSoftBox(world, Vec3(0f, 0.55f, 0f), Vec3(0.5f, 0.5f, 0.5f), totalMass = 2f)
        repeat(300) { world.step(1f / 60f, substeps = 20) }
        val bounds = world.bounds()
        assertTrue(bounds.min.y >= -0.02f)
        assertTrue(bounds.max.y in 0.6f..1.15f, "box height ${bounds.max.y}")
        assertEquals(8, box.size)
        assertTrue(world.centroid().y in 0.3f..0.7f)
    }

    @Test
    fun `xpbd determinism 10k steps and snapshot restore`() {
        fun build(): XpbdWorld {
            val world = XpbdWorld()
            world.addCollider(XpbdPlaneCollider(Plane.ground()))
            world.addCollider(XpbdSphereCollider(Vec3(0.4f, 0.3f, 0f), 0.3f))
            XpbdWorld.buildRope(
                world,
                Vec3(-1f, 1.5f, 0f),
                Vec3(1f, 1.5f, 0f),
                segments = 12,
                totalMass = 1.2f,
                bendingCompliance = 1e-4f,
            )
            return world
        }
        val first = build()
        val second = build()
        repeat(10_000) {
            first.step(1f / 60f, substeps = 5)
            second.step(1f / 60f, substeps = 5)
        }
        assertEquals(first.stateHash(), second.stateHash())
        val snapshot = first.snapshot()
        val hashAtSnapshot = first.stateHash()
        repeat(120) { first.step(1f / 60f, substeps = 5) }
        first.restore(snapshot)
        assertEquals(hashAtSnapshot, first.stateHash())
    }

    @Test
    fun `dynamic aabb tree query raycast pairs and validate`() {
        val tree = DynamicAabbTree(fatMargin = 0.05f)
        val rng = PhysicsRng(42L)
        val boxes = mutableMapOf<Int, Aabb>()
        repeat(200) { id ->
            val center =
                Vec3(
                    rng.nextFloatInRange(-10f, 10f),
                    rng.nextFloatInRange(-2f, 2f),
                    rng.nextFloatInRange(-10f, 10f),
                )
            val box = Aabb.fromCenterHalfExtents(center, Vec3(0.4f, 0.4f, 0.4f))
            boxes[id] = box
            tree.insert(id, box)
        }
        assertEquals(200, tree.leafCount)
        assertTrue(tree.validate().isEmpty(), tree.validate().joinToString())
        assertTrue(tree.height() in 5..20, "height ${tree.height()}")
        val queryBox = Aabb.fromCenterHalfExtents(Vec3.ZERO, Vec3(3f, 3f, 3f))
        val found = tree.query(queryBox).toSet()
        val expected =
            boxes.filterValues { DynamicAabbTree.overlaps(it.expanded(0.05f), queryBox) }.keys
        assertEquals(expected, found)
        val hits = tree.raycast(Vec3(-20f, 0f, 0f), Vec3(40f, 0f, 0f))
        assertTrue(hits.zipWithNext().all { (a, b) -> a.fraction <= b.fraction })
        val closest = tree.raycast(Vec3(-20f, 0f, 0f), Vec3(40f, 0f, 0f), closestOnly = true)
        assertTrue(closest.size <= 1)
        if (hits.isNotEmpty()) assertEquals(hits.first().userId, closest.first().userId)
        for ((a, b) in tree.overlappingPairs()) {
            assertTrue(a < b)
            assertTrue(
                DynamicAabbTree.overlaps(
                    boxes.getValue(a).expanded(0.05f),
                    boxes.getValue(b).expanded(0.05f),
                ),
            )
        }
        // Move within fat box is free; move far reinserts.
        val smallMove = boxes.getValue(0).translated(Vec3(0.01f, 0f, 0f))
        assertFalse(tree.move(0, smallMove))
        assertTrue(tree.move(0, Aabb.fromCenterHalfExtents(Vec3(50f, 0f, 0f), Vec3.ONE * 0.4f)))
        assertTrue(tree.queryPoint(Vec3(50f, 0f, 0f)).contains(0))
        assertTrue(tree.remove(0))
        assertFalse(tree.remove(0))
        assertTrue(tree.validate().isEmpty())
        assertEquals(199, tree.stats().leafCount)
    }

    @Test
    fun `heightfield sampling normals raycast and deformation`() {
        val terrain =
            HeightfieldTerrain.fromFunction(33, 33, 1f) { x, z ->
                2f + 0.1f * x + 0.05f * z
            }
        assertEquals(2f, terrain.heightAt(0f, 0f), 1e-4f)
        assertEquals(2f + 0.1f * 10f + 0.05f * 4f, terrain.heightAt(10f, 4f), 1e-3f)
        val normal = terrain.normalAt(16f, 16f)
        assertTrue(normal.y > 0.99f)
        assertTrue(normal.x < 0f)
        assertTrue(terrain.slopeAt(16f, 16f) in 0.05f..0.2f)
        assertTrue(terrain.isWalkable(16f, 16f))
        val hit = terrain.raycast(Vec3(16f, 30f, 16f), Vec3(0f, -1f, 0f))
        assertNotNull(hit)
        assertEquals(terrain.heightAt(16f, 16f), hit.point.y, 0.05f)
        assertNull(terrain.raycast(Vec3(16f, 30f, 16f), Vec3(0f, 1f, 0f), maxDistance = 10f))
        val contact = terrain.sphereContact(Vec3(16f, terrain.heightAt(16f, 16f) + 0.2f, 16f), 0.5f)
        assertNotNull(contact)
        assertTrue(contact.depth > 0.2f)
        val hashBefore = terrain.stateHash()
        val versionBefore = terrain.version
        terrain.applyCrater(16f, 16f, radius = 4f, depth = 1.5f)
        assertTrue(terrain.version > versionBefore)
        assertTrue(terrain.stateHash() != hashBefore)
        assertTrue(terrain.heightAt(16f, 16f) < 2f + 0.1f * 16f + 0.05f * 16f - 1f)
        terrain.flattenDisc(16f, 16f, radius = 3f, targetHeight = 5f)
        assertEquals(5f, terrain.heightAt(16f, 16f), 0.2f)
        assertEquals(
            TerrainMaterial.ROCK,
            run {
                val steep = HeightfieldTerrain.fromFunction(17, 17, 1f) { x, _ -> x * 3f }
                steep.materialAt(8f, 8f)
            },
        )
        assertTrue(terrain.frictionFor(TerrainMaterial.SNOW) < terrain.frictionFor(TerrainMaterial.ROCK))
        assertTrue(abs(terrain.bounds().max.x - 32f) < 1e-4f)
        assertTrue(terrain.contains(1f, 1f))
        assertFalse(terrain.contains(-5f, 1f))
        val capsule =
            terrain.capsuleContact(Vec3(8f, terrain.heightAt(8f, 8f) + 0.1f, 8f), Vec3(9f, terrain.heightAt(9f, 8f) + 0.1f, 8f), 0.4f)
        assertNotNull(capsule)
        val box = terrain.boxContact(Vec3(8f, terrain.heightAt(8f, 8f) + 0.2f, 8f), Vec3(0.5f, 0.5f, 0.5f))
        assertNotNull(box)
    }

    @Test
    fun `pbf fluid settles in tank and is deterministic`() {
        fun build(): PositionBasedFluid {
            val config = PbfConfig(smoothingRadius = 0.25f, solverIterations = 3)
            val mass = PositionBasedFluid.massForSpacing(0.12f, config)
            val fluid = PositionBasedFluid(config, mass)
            fluid.addContainer(Aabb(Vec3(-0.6f, 0f, -0.6f), Vec3(0.6f, 2f, 0.6f)))
            fluid.fillBlock(Vec3(-0.48f, 0.06f, -0.48f), Vec3(0.48f, 0.66f, 0.48f), spacing = 0.12f)
            return fluid
        }
        val fluid = build()
        assertTrue(fluid.particles.size > 200, "particles ${fluid.particles.size}")
        var report = fluid.step(1f / 60f)
        repeat(240) { report = fluid.step(1f / 60f) }
        for (particle in fluid.particles) {
            assertTrue(particle.position.y >= -0.01f)
            assertTrue(abs(particle.position.x) <= 0.61f)
            assertTrue(particle.position.isFinite())
        }
        assertTrue(fluid.centroid().y < 0.45f, "centroid y ${fluid.centroid().y}")
        assertTrue(report.meanDensityError < 0.6f, "density error ${report.meanDensityError}")
        val twin = build()
        repeat(241) { twin.step(1f / 60f) }
        assertEquals(fluid.stateHash(), twin.stateHash())
        assertTrue(fluid.surfaceHeight() > 0.2f)
    }

    @Test
    fun `snapshot delta codec roundtrip compression and corruption`() {
        fun snapshot(
            tick: Long,
            shift: Float,
        ): NetSnapshot =
            NetSnapshot(
                tick,
                (0 until 50).map { id ->
                    NetBodyState(
                        id = id,
                        position = Vec3(id * 1.5f + shift, id * 0.1f, -id.toFloat()),
                        orientation = Quat.axisAngle(Vec3.UP, id * 0.1f + shift),
                        velocity = Vec3(shift, 0f, 0f),
                        angularVelocity = Vec3.ZERO,
                        sleeping = id % 7 == 0,
                    )
                },
            )
        val baseline = snapshot(100L, 0f)
        val current = snapshot(101L, 0.016f)
        val keyframe = SnapshotDeltaCodec.encode(baseline, null)
        val decodedKeyframe = SnapshotDeltaCodec.decode(keyframe, null)
        assertEquals(baseline.tick, decodedKeyframe.tick)
        assertEquals(baseline.bodies.size, decodedKeyframe.bodies.size)
        for (body in baseline.bodies) {
            val decoded = decodedKeyframe.body(body.id)
            assertNotNull(decoded)
            assertEquals(body.position.x, decoded.position.x, 0.001f)
            assertEquals(body.sleeping, decoded.sleeping)
            assertTrue(abs(decoded.orientation.dot(body.orientation)) > 0.999f)
        }
        val delta = SnapshotDeltaCodec.encode(current, baseline)
        val decodedDelta = SnapshotDeltaCodec.decode(delta, baseline)
        assertEquals(101L, decodedDelta.tick)
        assertEquals(current.body(10)!!.position.x, decodedDelta.body(10)!!.position.x, 0.001f)
        // Identical snapshot delta is tiny compared to a keyframe.
        val unchanged = SnapshotDeltaCodec.encode(baseline, baseline)
        assertTrue(unchanged.size < keyframe.size / 3, "unchanged ${unchanged.size} vs key ${keyframe.size}")
        assertTrue(SnapshotDeltaCodec.deltaRatio(baseline, baseline) < 0.34f)
        // Removal.
        val smaller = NetSnapshot(102L, current.bodies.drop(5))
        val decodedSmaller = SnapshotDeltaCodec.decode(SnapshotDeltaCodec.encode(smaller, current), current)
        assertEquals(45, decodedSmaller.bodies.size)
        assertNull(decodedSmaller.body(0))
        // Corruption is detected, never silently applied.
        val corrupted = delta.copyOf()
        corrupted[3] = (corrupted[3].toInt() xor 0xFF).toByte()
        var threw = false
        try {
            SnapshotDeltaCodec.decode(corrupted, baseline)
        } catch (expected: SnapshotCodecException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals(0L, SnapshotDeltaCodec.unzigzag(SnapshotDeltaCodec.zigzag(0L)))
        assertEquals(-123456L, SnapshotDeltaCodec.unzigzag(SnapshotDeltaCodec.zigzag(-123456L)))
    }

    @Test
    fun `snapshot interpolator hermite extrapolation and jitter buffer`() {
        val interpolator = SnapshotInterpolator(interpolationDelaySeconds = 0.1f)

        fun snap(
            tick: Long,
            x: Float,
            vx: Float,
        ): NetSnapshot =
            NetSnapshot(
                tick,
                listOf(NetBodyState(1, Vec3(x, 0f, 0f), Quat.IDENTITY, Vec3(vx, 0f, 0f), Vec3.ZERO)),
            )
        assertTrue(interpolator.push(0.0, snap(0L, 0f, 10f)))
        assertTrue(interpolator.push(0.1, snap(1L, 1f, 10f)))
        assertFalse(interpolator.push(0.05, snap(2L, 99f, 0f)))
        val middle = interpolator.sampleAt(0.05)
        assertEquals(0.5f, middle.first().position.x, 0.05f)
        val rendered = interpolator.sample(0.15)
        assertEquals(0.5f, rendered.first().position.x, 0.05f)
        val extrapolated = interpolator.sampleAt(0.2)
        assertEquals(2f, extrapolated.first().position.x, 0.01f)
        val frozen = interpolator.sampleAt(10.0)
        assertTrue(frozen.first().position.x <= 1f + 10f * 0.25f + 0.01f)
        assertEquals(2, interpolator.bufferedCount)
        assertTrue(SnapshotInterpolator.recommendedDelay(0.05f, 0.02f) in 0.05f..0.3f)
        val hermite = interpolator.hermite(Vec3.ZERO, Vec3(10f, 0f, 0f), Vec3(1f, 0f, 0f), Vec3(10f, 0f, 0f), 0.1f, 0.5f)
        assertEquals(0.5f, hermite.x, 1e-4f)
    }

    @Test
    fun `xpbd materials and colliders`() {
        assertEquals(0.001f, XpbdMaterials.complianceFromStiffness(1000f), 1e-9f)
        val steel = XpbdMaterials.rodCompliance(200e9f, 1e-4f, 2f)
        assertTrue(steel < 1e-6f)
        val sphere = XpbdSphereCollider(Vec3.ZERO, 1f)
        val pushed = sphere.project(Vec3(0.5f, 0f, 0f), 0.1f)
        assertEquals(1.1f, pushed.length(), 1e-4f)
        val box = XpbdBoxCollider(Aabb(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f)))
        val out = box.project(Vec3(0.9f, 0f, 0f), 0.1f)
        assertEquals(1.1f, out.x, 1e-4f)
        val capsule = XpbdCapsuleCollider(Vec3(0f, -1f, 0f), Vec3(0f, 1f, 0f), 0.5f)
        assertEquals(0.6f, capsule.project(Vec3(0.3f, 0f, 0f), 0.1f).x, 1e-4f)
        val world = XpbdWorld(gravity = Vec3.ZERO)
        val a = world.addPinnedParticle(Vec3.ZERO)
        val b = world.addParticle(Vec3(2f, 0f, 0f), mass = 1f)
        world.addConstraint(XpbdPinConstraint(b, Vec3(1f, 0f, 0f), compliance = 0.01f))
        world.addDistance(a, b, compliance = 0.01f, restLength = 2f)
        repeat(240) { world.step(1f / 60f, substeps = 10) }
        assertTrue(
            world.particles[b].position.x in 1.1f..1.9f,
            "compliant pin/distance equilibrium x=${world.particles[b].position.x}",
        )
        assertTrue(Vec2(1f, 2f).length() > 0f)
    }
}

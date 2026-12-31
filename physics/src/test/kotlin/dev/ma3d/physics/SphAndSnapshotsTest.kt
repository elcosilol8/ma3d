package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SphAndSnapshotsTest {
    @Test
    fun `spatial hash finds exactly the brute force neighbours`() {
        val rng = PhysicsRng(5L)
        val positions = List(300) { rng.nextVec3InBox(Vec3(1f, 1f, 1f)) }
        val radius = 0.35f
        val hash = SphSpatialHash(radius)
        hash.build(positions)
        for ((index, position) in positions.withIndex()) {
            val found = hash.neighbours(position, radius, excludeIndex = index)
            val brute =
                positions.indices.filter { other ->
                    other != index && (positions[other] - position).length() <= radius
                }
            assertEquals(brute, found, "neighbour mismatch at $index")
        }
        assertTrue(hash.occupiedCells > 1)
    }

    @Test
    fun `neighbourhood densities are positive and tait pressure stiffens`() {
        val positions = mutableListOf<Vec3>()
        for (x in 0..3) {
            for (y in 0..3) {
                for (z in 0..3) {
                    positions += Vec3(x * 0.05f, y * 0.05f, z * 0.05f)
                }
            }
        }
        val neighbourhoods = SphNeighbourhoods.build(positions, smoothingRadius = 0.12f)
        assertTrue(SphNeighbourhoods.meanNeighbourCount(neighbourhoods) > 5f)
        val densities = SphNeighbourhoods.computeDensities(positions, neighbourhoods, 0.02f, 0.12f)
        assertTrue(densities.all { it > 0f })
        // Interior particles are denser than corner particles.
        assertTrue(densities.max() > densities.min())
        assertEquals(0f, SphNeighbourhoods.taitPressure(900f, 1000f, 100f), 1e-6f)
        val slight = SphNeighbourhoods.taitPressure(1010f, 1000f, 100f)
        val strong = SphNeighbourhoods.taitPressure(1100f, 1000f, 100f)
        assertTrue(strong > slight * 5f, "Tait must stiffen sharply: $slight vs $strong")
        val surface = SphNeighbourhoods.surfaceParticles(neighbourhoods, maxNeighboursForSurface = 30)
        assertTrue(surface.isNotEmpty())
        val (meanError, worstError) = SphEnhancements.densityError(listOf(1000f, 1100f, 900f), 1000f)
        assertEquals(0.0667f, meanError, 0.001f)
        assertEquals(0.1f, worstError, 1e-5f)
    }

    @Test
    fun `cfl timestep shrinks with speed and acceleration`() {
        val slow = SphEnhancements.cflTimeStep(0.1f, maxSpeed = 1f, maxAcceleration = 10f)
        val fast = SphEnhancements.cflTimeStep(0.1f, maxSpeed = 20f, maxAcceleration = 10f)
        assertTrue(fast < slow)
        assertEquals(0.25f * 0.1f / 20f, fast, 1e-7f)
        val still = SphEnhancements.cflTimeStep(0.1f, maxSpeed = 0f, maxAcceleration = 0f)
        assertEquals(0.025f, still, 1e-7f)
    }

    @Test
    fun `xsph smoothing reduces velocity variance`() {
        val positions = List(10) { Vec3(it * 0.05f, 0f, 0f) }
        val velocities = MutableList(10) { if (it % 2 == 0) Vec3(2f, 0f, 0f) else Vec3(-2f, 0f, 0f) }
        val densities = List(10) { 1000f }
        val neighbourhoods = SphNeighbourhoods.build(positions, 0.12f)
        val varianceBefore = velocities.map { it.x * it.x }.average()
        SphEnhancements.xsphSmooth(positions, velocities, densities, neighbourhoods, 0.02f, 0.12f, epsilon = 0.5f)
        val varianceAfter = velocities.map { it.x * it.x }.average()
        assertTrue(varianceAfter < varianceBefore, "variance $varianceBefore -> $varianceAfter")
    }

    @Test
    fun `boundary force pushes away from walls only inside margin`() {
        val bounds = Aabb(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f))
        val centre = SphEnhancements.boundaryForce(Vec3.ZERO, bounds, margin = 0.2f, stiffness = 100f)
        assertEquals(0f, centre.length(), 1e-6f)
        val nearFloor = SphEnhancements.boundaryForce(Vec3(0f, -0.95f, 0f), bounds, 0.2f, 100f)
        assertTrue(nearFloor.y > 0f)
        val nearCeiling = SphEnhancements.boundaryForce(Vec3(0f, 0.95f, 0f), bounds, 0.2f, 100f)
        assertTrue(nearCeiling.y < 0f)
    }

    @Test
    fun `snapshot capture restore reproduces state and checksum`() {
        val body = RigidBody3D.sphere(1, Vec3(1f, 2f, 3f), 0.5f, velocity = Vec3(1f, 0f, -1f))
        body.angularVelocity = Vec3(0f, 2f, 0f)
        val rng = PhysicsRng(99L)
        rng.nextLong()
        val snapshot = PhysicsSnapshot.capture(step = 10L, bodies = listOf(body), rng = rng)
        val savedPosition = body.position
        // Mutate, then restore.
        repeat(60) { body.integrate(1f / 60f) }
        rng.nextLong()
        assertTrue(body.position != savedPosition)
        PhysicsSnapshot.restore(snapshot, listOf(body), rng = rng)
        assertEquals(savedPosition, body.position)
        assertEquals(Vec3(1f, 0f, -1f), body.velocity)
        val recaptured = PhysicsSnapshot.capture(step = 10L, bodies = listOf(body), rng = rng)
        assertTrue(snapshot.matches(recaptured))
        assertEquals(0f, snapshot.maxPositionDivergence(recaptured), 1e-7f)
    }

    @Test
    fun `rollback resimulation is deterministic`() {
        fun simulate(
            body: RigidBody3D,
            steps: Int,
            impulseAtStep: Int,
        ) {
            repeat(steps) { step ->
                if (step == impulseAtStep) body.applyImpulse(Vec3(0.5f, 2f, 0f))
                body.integrate(1f / 60f)
            }
        }
        val body = RigidBody3D.sphere(1, Vec3(0f, 5f, 0f), 0.5f)
        val buffer = RollbackBuffer(capacity = 10)
        buffer.push(PhysicsSnapshot.capture(0L, listOf(body)))
        simulate(body, steps = 60, impulseAtStep = 10)
        val firstRun = PhysicsSnapshot.capture(60L, listOf(body))
        // Roll back and resimulate with the same input: identical result.
        val restored = buffer.rollbackTo(0L, listOf(body))
        assertNotNull(restored)
        simulate(body, steps = 60, impulseAtStep = 10)
        val secondRun = PhysicsSnapshot.capture(60L, listOf(body))
        assertTrue(firstRun.matches(secondRun), "rollback must be bit deterministic")
        // Different input diverges (snapshot at step 0 is still buffered).
        buffer.rollbackTo(0L, listOf(body))
        simulate(body, steps = 60, impulseAtStep = 20)
        val diverged = PhysicsSnapshot.capture(60L, listOf(body))
        assertFalse(firstRun.matches(diverged))
        assertTrue(firstRun.maxPositionDivergence(diverged) > 0.01f)
    }

    @Test
    fun `rollback buffer evicts old steps and verifies checksums`() {
        val body = RigidBody3D.sphere(1, Vec3.ZERO, 0.5f)
        val buffer = RollbackBuffer(capacity = 3)
        for (step in 0L..5L) {
            body.position = Vec3(step.toFloat(), 0f, 0f)
            buffer.push(PhysicsSnapshot.capture(step, listOf(body)))
        }
        assertEquals(3, buffer.size)
        assertEquals(3L, buffer.oldestStep)
        assertEquals(5L, buffer.newestStep)
        assertNull(buffer.snapshotAt(0L))
        assertNull(buffer.rollbackTo(0L, listOf(body)))
        val checksum = buffer.snapshotAt(4L)!!.checksum
        assertTrue(buffer.verifyChecksum(4L, checksum))
        assertFalse(buffer.verifyChecksum(4L, checksum + 1))
        buffer.truncateAfter(4L)
        assertEquals(4L, buffer.newestStep)
        assertFailsWith<IllegalArgumentException> {
            buffer.push(PhysicsSnapshot.capture(4L, listOf(body)))
        }
    }

    @Test
    fun `snapshot codec round trips and rejects corruption`() {
        val ground = RigidBody3D.staticBody(1, Vec3.ZERO)
        val body = RigidBody3D.box(2, Vec3(0f, 0.5f, 0f), Vec3(0.5f, 0.5f, 0.5f))
        body.orientation = Quat.axisAngle(Vec3.UP, 0.3f)
        val manifold =
            ContactManifold(
                ground,
                body,
                Vec3.UP,
                listOf(ManifoldPoint(Vec3.ZERO, 0.01f, ContactFeatureId(3, 4))),
                CombinedMaterial(0.5f, 0.4f, 0f),
            )
        manifold.points[0].normalImpulse = 2.5f
        val snapshot = PhysicsSnapshot.capture(42L, listOf(ground, body), listOf(manifold), PhysicsRng(7L))
        val bytes = SnapshotCodec.encode(snapshot)
        val decoded = SnapshotCodec.decode(bytes)
        assertTrue(snapshot.matches(decoded))
        assertEquals(42L, decoded.step)
        assertEquals(2, decoded.bodies.size)
        assertEquals(2.5f, decoded.manifoldImpulses[listOf(1, 2, 3, 4)]!![0], 1e-7f)
        // Corrupt one payload byte: checksum must catch it.
        val corrupted = bytes.copyOf()
        corrupted[20] = (corrupted[20] + 1).toByte()
        assertFailsWith<IllegalArgumentException> { SnapshotCodec.decode(corrupted) }
        assertFailsWith<IllegalArgumentException> { SnapshotCodec.decode(byteArrayOf(1, 2, 3)) }
        // Manifold impulses restore into live manifolds.
        manifold.points[0].normalImpulse = 0f
        PhysicsSnapshot.restore(decoded, listOf(ground, body), listOf(manifold))
        assertEquals(2.5f, manifold.points[0].normalImpulse, 1e-7f)
    }

    @Test
    fun `snapshot interpolation blends positions and orientations`() {
        val a =
            PhysicsSnapshot(
                0L,
                listOf(BodySnapshot(1, Vec3.ZERO, Quat.IDENTITY, Vec3.ZERO, Vec3.ZERO, false)),
                emptyMap(),
                0L,
            )
        val b =
            PhysicsSnapshot(
                1L,
                listOf(
                    BodySnapshot(
                        1,
                        Vec3(2f, 0f, 0f),
                        Quat.axisAngle(Vec3.UP, 1.0f),
                        Vec3(2f, 0f, 0f),
                        Vec3.ZERO,
                        false,
                    ),
                ),
                emptyMap(),
                0L,
            )
        val mid = a.interpolated(b, 0.5f)[0]
        assertEquals(1f, mid.position.x, 1e-6f)
        assertEquals(1f, mid.velocity.x, 1e-6f)
        assertTrue(abs(mid.orientation.y) > 0.1f)
        assertEquals(Vec3.ZERO, a.interpolated(b, 0f)[0].position)
    }

    @Test
    fun `input log records replays and evicts`() {
        val log = InputLog(maxFrames = 3)
        for (step in 1L..5L) {
            log.record(InputFrame(step, listOf(step.toInt(), 0)))
        }
        assertEquals(3, log.size)
        assertNull(log.frameAt(1L))
        assertEquals(listOf(3, 0), log.frameAt(3L)!!.inputs)
        val seen = mutableListOf<Long>()
        val replayed =
            log.replay(fromStep = 2L, toStep = 5L) { frame ->
                seen += frame?.step ?: -1L
            }
        assertEquals(3, replayed)
        assertEquals(listOf(3L, 4L, 5L), seen)
        // Late confirmed input replaces a prediction.
        log.record(InputFrame(5L, listOf(99, 1)))
        assertEquals(99, log.frameAt(5L)!!.inputs[0])
    }
}

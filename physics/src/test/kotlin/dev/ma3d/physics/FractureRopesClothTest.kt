package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FractureRopesClothTest {
    @Test
    fun `voronoi fragments conserve box volume and mass`() {
        val half = Vec3(1f, 0.5f, 0.75f)
        val rng = PhysicsRng(42L)
        val seeds = VoronoiFracture.uniformSeeds(half, count = 16, rng = rng)
        val fragments = VoronoiFracture.fractureBox(half, seeds)
        assertTrue(fragments.size >= 12, "fragments=${fragments.size}")
        val boxVolume = ShapeVolumes.box(half)
        val fragmentVolume = fragments.sumOf { it.volume.toDouble() }.toFloat()
        assertEquals(boxVolume, fragmentVolume, boxVolume * 0.02f, "volumes must sum to the box")
        for (fragment in fragments) {
            assertTrue(fragment.volume > 0f)
            assertTrue(abs(fragment.centroid.x) <= half.x + 1e-4f)
            assertTrue(fragment.boundingRadius > 0f)
            assertEquals(fragment.volume * 700f, fragment.mass(700f), 1e-3f)
        }
        // Single seed = whole box.
        val whole = VoronoiFracture.fractureBox(half, listOf(Vec3.ZERO))
        assertEquals(1, whole.size)
        assertEquals(boxVolume, whole[0].volume, 1e-4f)
        assertEquals(0f, whole[0].centroid.length(), 1e-4f)
    }

    @Test
    fun `impact seeds cluster near the hit point`() {
        val half = Vec3(2f, 1f, 1f)
        val impact = Vec3(1.8f, 0f, 0f)
        val seeds = VoronoiFracture.impactSeeds(half, impact, count = 40, rng = PhysicsRng(7L))
        assertEquals(40, seeds.size)
        val meanDistance = seeds.map { (it - impact).length() }.average()
        val uniform = VoronoiFracture.uniformSeeds(half, 40, PhysicsRng(7L))
        val uniformMean = uniform.map { (it - impact).length() }.average()
        assertTrue(meanDistance < uniformMean, "impact seeds must cluster: $meanDistance vs $uniformMean")
        for (seed in seeds) {
            assertTrue(abs(seed.x) <= half.x && abs(seed.y) <= half.y && abs(seed.z) <= half.z)
        }
    }

    @Test
    fun `destructible breaks only after enough accumulated damage`() {
        val crate =
            Destructible(
                halfExtents = Vec3(0.5f, 0.5f, 0.5f),
                density = 700f,
                fractureEnergy = 100f,
                fragmentCount = 8,
            )
        val rng = PhysicsRng(1L)
        assertNull(crate.applyImpact(40f, Vec3(0.5f, 0f, 0f), rng))
        assertEquals(0.4f, crate.damageFraction, 1e-6f)
        assertNull(crate.applyImpact(40f, Vec3(0.5f, 0f, 0f), rng))
        val fragments = crate.applyImpact(40f, Vec3(0.5f, 0f, 0f), rng)
        assertNotNull(fragments)
        assertTrue(crate.isBroken)
        assertTrue(fragments.size >= 6)
        assertNull(crate.applyImpact(1000f, Vec3.ZERO, rng), "already broken")
        crate.repair()
        assertFalse(crate.isBroken)
        assertEquals(0f, crate.damageFraction, 1e-6f)
        assertEquals(50f, Destructible.impactEnergy(mass = 4f, speed = 5f), 1e-6f)
    }

    @Test
    fun `debris velocities burst outward from impact`() {
        val half = Vec3(0.5f, 0.5f, 0.5f)
        val fragments =
            VoronoiFracture.fractureBox(half, VoronoiFracture.uniformSeeds(half, 10, PhysicsRng(3L)))
        val velocities =
            Destructible.debrisVelocities(
                fragments = fragments,
                parentVelocity = Vec3(1f, 0f, 0f),
                impactPointWorld = Vec3(0.5f, 0f, 0f),
                origin = Vec3.ZERO,
                burstSpeed = 6f,
                rng = PhysicsRng(9L),
            )
        assertEquals(fragments.size, velocities.size)
        // Impact on the +X face bursts debris toward -X, against the
        // parent's +X motion.
        val meanX = velocities.map { it.x }.average()
        assertTrue(meanX < 1f, "mean vx=$meanX")
        assertTrue(velocities.all { it.isFinite() })
        val body = fragments[0].toBody(id = 99, density = 700f, origin = Vec3(0f, 3f, 0f), velocity = velocities[0])
        assertTrue(body.mass > 0f)
        assertEquals(3f + fragments[0].centroid.y, body.position.y, 1e-4f)
    }

    @Test
    fun `rope hangs with sag and keeps segment lengths`() {
        val rope = RopeCable.hanging(Vec3(-2f, 3f, 0f), Vec3(2f, 3f, 0f), segmentCount = 16, sag = 0.5f)
        rope.particles.first().pin()
        rope.particles.last().pin()
        repeat(240) { rope.step(1f / 60f) }
        val middle = rope.particles[8].position
        assertTrue(middle.y < 2.9f, "rope must sag, middle=$middle")
        assertTrue(middle.y > 1.5f, "rope must not fall through, middle=$middle")
        assertTrue(rope.stretchRatio() in 0.95f..1.15f, "stretch=${rope.stretchRatio()}")
        assertFalse(rope.isBroken)
    }

    @Test
    fun `rope swings a attached body and reports tension`() {
        val anchorBody = RigidBody3D.staticBody(1, Vec3(0f, 5f, 0f))
        val weight = RigidBody3D.sphere(2, Vec3(2f, 3f, 0f), radius = 0.2f, mass = 5f)
        val rope = RopeCable(Vec3(0f, 5f, 0f), Vec3(2f, 3f, 0f), segmentCount = 10, totalMass = 0.5f)
        rope.particles.first().pin(Vec3(0f, 5f, 0f))
        rope.attach(particleIndex = 10, body = weight, localAnchor = Vec3.ZERO)
        repeat(120) {
            rope.step(1f / 60f)
            weight.integrate(1f / 60f)
        }
        assertTrue(weight.position.isFinite())
        assertTrue(weight.position.y < 5f)
        assertTrue(rope.maxTension(1f / 60f) >= 0f)
        assertEquals(10, rope.segmentTensions(1f / 60f).size)
        assertTrue(anchorBody.isDynamic.not())
    }

    @Test
    fun `rope breaks under excessive tension`() {
        val rope =
            RopeCable(
                Vec3(0f, 3f, 0f),
                Vec3(0f, 1f, 0f),
                segmentCount = 4,
                totalMass = 1f,
                breakTension = 1f,
            )
        rope.particles.first().pin()
        // Yank the free end far away.
        rope.particles.last().position = Vec3(0f, -4f, 0f)
        rope.particles.last().previousPosition = Vec3(0f, -4f, 0f)
        rope.step(1f / 60f)
        assertTrue(rope.isBroken, "overstretched rope must snap")
        assertTrue(rope.breakSegment in 0 until 4)
    }

    @Test
    fun `cloth drapes over a sphere collider`() {
        val cloth = CollidingCloth(columns = 9, rows = 9, origin = Vec3(-0.8f, 1.2f, -0.8f), spacingX = 0.2f, spacingY = 0.2f)
        // Rotate the grid to horizontal by hand: cloth starts vertical (XY);
        // instead pin nothing and let it fall onto the sphere from above by
        // repositioning particles into the XZ plane.
        for (row in 0 until cloth.rows) {
            for (column in 0 until cloth.columns) {
                val particle = cloth.particle(column, row)
                particle.position = Vec3(-0.8f + column * 0.2f, 1.2f, -0.8f + row * 0.2f)
                particle.previousPosition = particle.position
            }
        }
        val sphere = SphereCollider(Vec3(0f, 0.4f, 0f), radius = 0.5f)
        val floor = PlaneCollider(Vec3(0f, 0f, 0f), Vec3.UP)
        repeat(240) {
            cloth.step(1f / 60f, colliders = listOf(sphere, floor), friction = 0.4f)
        }
        val centre = cloth.particle(4, 4).position
        assertTrue(centre.y > 0.6f, "cloth centre drapes over sphere, y=${centre.y}")
        val corner = cloth.particle(0, 0).position
        assertTrue(corner.y < centre.y, "corners drape down: corner=$corner centre=$centre")
        assertTrue(cloth.particles.all { it.position.y >= -0.01f }, "nothing below floor")
        assertTrue(cloth.maxStretch() < 1.6f, "stretch=${cloth.maxStretch()}")
    }

    @Test
    fun `cloth tears when overstretched and pins hold`() {
        val cloth =
            CollidingCloth(
                columns = 5,
                rows = 5,
                origin = Vec3.ZERO,
                spacingX = 0.2f,
                spacingY = 0.2f,
                tearStretch = 1.8f,
            )
        cloth.pinTopRow()
        val before = cloth.intactConstraintCount
        // Drag the bottom row far down.
        for (column in 0 until cloth.columns) {
            cloth.particle(column, 4).position = Vec3(column * 0.2f, -3f, 0f)
        }
        cloth.step(1f / 60f)
        assertTrue(cloth.intactConstraintCount < before, "constraints must tear")
        assertEquals(0f, cloth.particle(0, 0).position.y, 1e-6f)
    }

    @Test
    fun `particle colliders push out of capsule box and plane`() {
        val particle = VerletParticle(Vec3(0f, 0.1f, 0f))
        val capsule = CapsuleCollider(Vec3(-1f, 0f, 0f), Vec3(1f, 0f, 0f), radius = 0.3f)
        val penetration = capsule.collide(particle, friction = 0f)
        assertTrue(penetration > 0f)
        assertEquals(0.3f, particle.position.y, 1e-5f)

        val inside = VerletParticle(Vec3(0.1f, 0f, 0f))
        val box = BoxCollider(Vec3.ZERO, Vec3(0.5f, 0.5f, 0.5f))
        assertTrue(box.collide(inside, 0f) > 0f)
        assertTrue(abs(inside.position.x) >= 0.5f - 1e-5f || abs(inside.position.y) >= 0.5f - 1e-5f)

        val below = VerletParticle(Vec3(0f, -0.2f, 0f))
        val plane = PlaneCollider(Vec3.ZERO, Vec3.UP)
        assertEquals(0.2f, plane.collide(below, 0f), 1e-5f)
        assertEquals(0f, below.position.y, 1e-6f)
    }

    @Test
    fun `physics rng is deterministic and restorable`() {
        val a = PhysicsRng(123L)
        val b = PhysicsRng(123L)
        repeat(100) { assertEquals(a.nextLong(), b.nextLong()) }
        val saved = a.snapshotState()
        val expected = a.nextFloat()
        a.restoreState(saved)
        assertEquals(expected, a.nextFloat(), 0f)
        repeat(1000) {
            val value = a.nextFloat()
            assertTrue(value in 0f..1f)
        }
    }
}

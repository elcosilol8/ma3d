package dev.ma3d.physics

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ContactManifoldsTest {
    private fun groundManifold(
        body: RigidBody3D,
        ground: RigidBody3D,
        penetration: Float = 0.01f,
        material: CombinedMaterial = CombinedMaterial(0.5f, 0.4f, 0f),
        point: Vec3 = Vec3(body.position.x, 0f, body.position.z),
    ): ContactManifold =
        ContactManifold(
            bodyA = ground,
            bodyB = body,
            normal = Vec3.UP,
            points = listOf(ManifoldPoint(point, penetration, ContactFeatureId(1, 2))),
            material = material,
        )

    @Test
    fun `tangent basis is orthonormal for axis and diagonal normals`() {
        for (normal in listOf(Vec3.UP, Vec3.UNIT_X, Vec3(1f, 1f, 1f), Vec3(-0.3f, 0.8f, -0.52f))) {
            val basis = TangentBasis.fromNormal(normal)
            assertEquals(1f, basis.normal.length(), 1e-5f)
            assertEquals(1f, basis.tangent1.length(), 1e-5f)
            assertEquals(1f, basis.tangent2.length(), 1e-5f)
            assertEquals(0f, basis.normal.dot(basis.tangent1), 1e-5f)
            assertEquals(0f, basis.normal.dot(basis.tangent2), 1e-5f)
            assertEquals(0f, basis.tangent1.dot(basis.tangent2), 1e-5f)
            val v = Vec3(0.4f, -1.2f, 2f)
            val roundTrip = basis.fromTangent(basis.toTangent(v)) + basis.normal * v.dot(basis.normal)
            assertEquals(v.x, roundTrip.x, 1e-5f)
            assertEquals(v.y, roundTrip.y, 1e-5f)
            assertEquals(v.z, roundTrip.z, 1e-5f)
        }
    }

    @Test
    fun `point reduction keeps deepest and spreads support`() {
        val candidates =
            buildList {
                for (x in -2..2) {
                    for (z in -2..2) {
                        add(ManifoldPoint(Vec3(x * 0.25f, 0f, z * 0.25f), penetration = 0.01f))
                    }
                }
                add(ManifoldPoint(Vec3.ZERO, penetration = 0.05f))
            }
        val reduced = ContactManifold.reducePoints(candidates, Vec3.UP)
        assertEquals(ContactManifold.MAX_POINTS, reduced.size)
        assertEquals(0.05f, reduced.first().penetration, 1e-6f)
        // Support points should reach near the corners, not cluster at centre.
        val maxRadius = reduced.maxOf { it.point.length() }
        assertTrue(maxRadius > 0.6f, "support radius $maxRadius")
        // Deterministic: same input, same selection.
        val again = ContactManifold.reducePoints(candidates, Vec3.UP)
        assertEquals(reduced.map { it.point }, again.map { it.point })
    }

    @Test
    fun `material pair table overrides combine rules per unordered pair`() {
        val table = MaterialPairTable()
        val grippy = CombinedMaterial(0.9f, 0.8f, 0.1f)
        table.add(MaterialPairOverride("ice", "rubber", grippy))
        assertEquals(grippy, table.resolve(PhysicsMaterial.ICE, PhysicsMaterial.RUBBER))
        assertEquals(grippy, table.resolve(PhysicsMaterial.RUBBER, PhysicsMaterial.ICE))
        val combined = table.resolve(PhysicsMaterial.ICE, PhysicsMaterial.WOOD)
        assertEquals(PhysicsMaterial.ICE.combinedStaticFriction(PhysicsMaterial.WOOD), combined.staticFriction, 1e-6f)
        assertTrue(table.remove("rubber", "ice"))
        assertNull(table.overrideFor("ice", "rubber"))
    }

    @Test
    fun `friction cone clamps isotropically and anisotropically`() {
        val clamped = FrictionCone.clamp(Vec2(10f, 0f), mu = 0.5f, normalImpulse = 4f)
        assertEquals(2f, clamped.length(), 1e-5f)
        val inside = FrictionCone.clamp(Vec2(0.3f, 0.4f), mu = 0.5f, normalImpulse = 4f)
        assertEquals(Vec2(0.3f, 0.4f), inside)
        // Anisotropic: twice the grip along x, half along y.
        val aniso = FrictionCone.clamp(Vec2(10f, 0f), 0.5f, 4f, Vec2(2f, 0.5f))
        assertEquals(4f, aniso.x, 1e-5f)
        val anisoY = FrictionCone.clamp(Vec2(0f, 10f), 0.5f, 4f, Vec2(2f, 0.5f))
        assertEquals(1f, anisoY.y, 1e-5f)
        assertTrue(FrictionCone.isInside(Vec2(3.9f, 0f), 0.5f, 4f, Vec2(2f, 0.5f)))
        assertFalse(FrictionCone.isInside(Vec2(0f, 1.1f), 0.5f, 4f, Vec2(2f, 0.5f)))
        assertEquals(Vec2.ZERO, FrictionCone.clamp(Vec2(1f, 1f), 0.5f, 0f))
    }

    @Test
    fun `effective mu blends from static to dynamic`() {
        val material = CombinedMaterial(0.8f, 0.4f, 0f)
        assertEquals(0.8f, FrictionCone.effectiveMu(material, 0f), 1e-6f)
        assertEquals(0.4f, FrictionCone.effectiveMu(material, 1f), 1e-6f)
        val mid = FrictionCone.effectiveMu(material, 0.1f)
        assertTrue(mid in 0.4f..0.8f)
    }

    @Test
    fun `solver stops penetration and friction stops sliding`() {
        val ground = RigidBody3D.staticBody(1, Vec3.ZERO)
        val body = RigidBody3D.sphere(2, Vec3(0f, 0.49f, 0f), radius = 0.5f, velocity = Vec3(2f, -1f, 0f))
        val manifold = groundManifold(body, ground)
        val report = ManifoldSolver().solve(listOf(manifold), dt = 1f / 60f)
        assertEquals(1, report.points)
        assertTrue(body.velocity.y >= -0.01f, "vy=${body.velocity.y}")
        assertTrue(abs(body.velocity.x) < 2f, "friction should slow sliding, vx=${body.velocity.x}")
        assertTrue(manifold.points[0].normalImpulse > 0f)
        assertTrue(
            FrictionCone.isInside(manifold.points[0].tangentImpulse, 0.5f, manifold.points[0].normalImpulse),
        )
    }

    @Test
    fun `restitution fires only above velocity threshold`() {
        val ground = RigidBody3D.staticBody(1, Vec3.ZERO)
        val material = CombinedMaterial(0f, 0f, restitution = 0.5f, restitutionVelocityThreshold = 1f)
        val fast = RigidBody3D.sphere(2, Vec3(0f, 0.49f, 0f), 0.5f, velocity = Vec3(0f, -4f, 0f))
        ManifoldSolver().solve(listOf(groundManifold(fast, ground, material = material)), 1f / 60f)
        assertEquals(2f, fast.velocity.y, 0.05f)
        val slow = RigidBody3D.sphere(3, Vec3(0f, 0.49f, 0f), 0.5f, velocity = Vec3(0f, -0.5f, 0f))
        ManifoldSolver().solve(listOf(groundManifold(slow, ground, material = material)), 1f / 60f)
        assertTrue(slow.velocity.y in -0.05f..0.2f, "slow impact must not bounce, vy=${slow.velocity.y}")
    }

    @Test
    fun `warm starting converges a resting stack faster than cold`() {
        fun runStack(warm: Boolean): Float {
            val ground = RigidBody3D.staticBody(1, Vec3.ZERO)
            val lower = RigidBody3D.box(2, Vec3(0f, 0.5f, 0f), Vec3(0.5f, 0.5f, 0.5f))
            val upper = RigidBody3D.box(3, Vec3(0f, 1.5f, 0f), Vec3(0.5f, 0.5f, 0.5f))
            val cache = ManifoldCache()
            val solver = ManifoldSolver(ManifoldSolverConfig(iterations = 4, warmStart = warm))
            var residual = 0f
            repeat(120) {
                lower.velocity += Vec3(0f, -9.81f / 60f, 0f)
                upper.velocity += Vec3(0f, -9.81f / 60f, 0f)
                val manifolds =
                    cache.update(
                        listOf(
                            ContactManifold(
                                ground,
                                lower,
                                Vec3.UP,
                                listOf(ManifoldPoint(Vec3(0f, 0f, 0f), 0.01f, ContactFeatureId(1, 1))),
                                CombinedMaterial(0.6f, 0.5f, 0f),
                            ),
                            ContactManifold(
                                lower,
                                upper,
                                Vec3.UP,
                                listOf(ManifoldPoint(Vec3(0f, 1f, 0f), 0.01f, ContactFeatureId(2, 2))),
                                CombinedMaterial(0.6f, 0.5f, 0f),
                            ),
                        ),
                    )
                residual = solver.solve(manifolds, 1f / 60f).maxResidualPenetrationSpeed
            }
            assertTrue(abs(lower.velocity.y) < 0.2f, "lower vy=${lower.velocity.y}")
            assertTrue(abs(upper.velocity.y) < 0.2f, "upper vy=${upper.velocity.y}")
            return residual
        }
        val warmResidual = runStack(warm = true)
        val coldResidual = runStack(warm = false)
        assertTrue(warmResidual <= coldResidual + 1e-4f, "warm=$warmResidual cold=$coldResidual")
    }

    @Test
    fun `cache inherits impulses by feature id and ages points`() {
        val ground = RigidBody3D.staticBody(1, Vec3.ZERO)
        val body = RigidBody3D.sphere(2, Vec3(0f, 0.5f, 0f), 0.5f)
        val cache = ManifoldCache(maxAbsentFrames = 1)
        val first = cache.update(listOf(groundManifold(body, ground)))
        first[0].points[0].normalImpulse = 3f
        first[0].points[0].tangentImpulse = Vec2(0.5f, -0.25f)
        // Point moved a little; feature id still matches.
        val moved = groundManifold(body, ground, point = Vec3(0.02f, 0f, 0f))
        val second = cache.update(listOf(moved))
        assertEquals(3f, second[0].points[0].normalImpulse, 1e-6f)
        assertEquals(1, second[0].points[0].ageFrames)
        assertNotNull(cache.manifoldFor(2, 1))
        // Absent frames evict after the grace period.
        cache.update(emptyList())
        assertEquals(1, cache.size)
        cache.update(emptyList())
        assertEquals(0, cache.size)
    }

    @Test
    fun `cache rejects duplicate pairs and removes bodies`() {
        val ground = RigidBody3D.staticBody(1, Vec3.ZERO)
        val body = RigidBody3D.sphere(2, Vec3(0f, 0.5f, 0f), 0.5f)
        val cache = ManifoldCache()
        assertFailsWith<IllegalArgumentException> {
            cache.update(listOf(groundManifold(body, ground), groundManifold(body, ground)))
        }
        cache.update(listOf(groundManifold(body, ground)))
        assertEquals(1, cache.removeBody(2))
        assertEquals(0, cache.size)
    }

    @Test
    fun `sleep heuristics require persistence and low energy`() {
        val ground = RigidBody3D.staticBody(1, Vec3.ZERO)
        val body = RigidBody3D.sphere(2, Vec3(0f, 0.5f, 0f), 0.5f)
        val manifold = groundManifold(body, ground)
        assertFalse(ContactSleepHeuristics.canSleep(body, listOf(manifold)))
        repeat(15) { manifold.points[0].ageFrames++ }
        assertTrue(ContactSleepHeuristics.canSleep(body, listOf(manifold)))
        body.velocity = Vec3(2f, 0f, 0f)
        assertFalse(ContactSleepHeuristics.canSleep(body, listOf(manifold)))
        manifold.points[0].normalImpulse = 600f
        assertTrue(ContactSleepHeuristics.shouldBreak(manifold, dt = 1f / 60f, breakForce = 10_000f))
        assertFalse(ContactSleepHeuristics.shouldBreak(manifold, dt = 1f / 60f, breakForce = 100_000f))
    }

    @Test
    fun `fuzz friction cone never exceeds its radius`() {
        var state = 0x123456789L

        fun nextFloat(): Float {
            state = state * 6364136223846793005L + 1442695040888963407L
            return ((state ushr 40).toFloat() / (1 shl 24).toFloat()) * 2f - 1f
        }
        repeat(2000) {
            val impulse = Vec2(nextFloat() * 10f, nextFloat() * 10f)
            val mu = abs(nextFloat())
            val normal = abs(nextFloat()) * 5f
            val aniso = Vec2(0.25f + abs(nextFloat()) * 2f, 0.25f + abs(nextFloat()) * 2f)
            val clamped = FrictionCone.clamp(impulse, mu, normal, aniso)
            assertTrue(FrictionCone.isInside(clamped, mu, normal, aniso), "clamped $clamped outside cone")
            if (FrictionCone.isInside(impulse, mu, normal, aniso)) {
                assertEquals(impulse, clamped)
            }
        }
    }
}

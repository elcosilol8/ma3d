package dev.ma3d.physics

import dev.ma3d.math.MathKit
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CollisionTest {
    private fun assertVec(
        expected: Vec3,
        actual: Vec3,
        eps: Float = 1e-5f,
    ) {
        assertTrue(MathKit.approxEquals(expected, actual, eps), "expected $expected got $actual")
    }

    @Test fun `sphere sphere penetration normal and depth`() {
        val a = Sphere(Vec3(0f, 0f, 0f), 1f)
        val b = Sphere(Vec3(1.5f, 0f, 0f), 1f)
        val hit = assertNotNull(Collisions.collide(a, b))
        assertVec(Vec3(-1f, 0f, 0f), hit.normal)
        assertEquals(0.5f, hit.depth, 1e-6f)
        assertVec(Vec3(0.5f, 0f, 0f), hit.point)
        assertTrue(Collisions.intersects(a, b))
    }

    @Test fun `separated and exactly touching shapes do not collide`() {
        val a = Sphere(Vec3.ZERO, 1f)
        assertNull(Collisions.collide(a, Sphere(Vec3(3f, 0f, 0f), 1f)))
        assertNull(Collisions.collide(a, Sphere(Vec3(2f, 0f, 0f), 1f)))
        assertFalse(Collisions.intersects(a, Sphere(Vec3(2f, 0f, 0f), 1f)))
        assertNull(Collisions.collide(a, Plane.ground(-1f)))
        assertNull(
            Collisions.collide(
                Aabb(Vec3.ZERO, Vec3.ONE),
                Aabb(Vec3(1f, 0f, 0f), Vec3(2f, 1f, 1f)),
            ),
        )
    }

    @Test fun `coincident spheres get a deterministic fallback normal`() {
        val hit =
            assertNotNull(
                Collisions.collide(Sphere(Vec3.ZERO, 1f), Sphere(Vec3.ZERO, 2f)),
            )
        assertVec(Vec3.UP, hit.normal)
        assertEquals(3f, hit.depth, 1e-6f)
    }

    @Test fun `sphere aabb face and corner contacts`() {
        val box = Aabb(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f))
        val face = assertNotNull(Collisions.collide(Sphere(Vec3(0f, 1.4f, 0f), 0.5f), box))
        assertVec(Vec3.UP, face.normal)
        assertEquals(0.1f, face.depth, 1e-5f)
        assertVec(Vec3(0f, 1f, 0f), face.point)

        // Corner: centre diagonal from (1,1,0) at distance sqrt(0.18) ~ 0.424 < 0.5.
        val corner = assertNotNull(Collisions.collide(Sphere(Vec3(1.3f, 1.3f, 0f), 0.5f), box))
        assertVec(Vec3(0.7071068f, 0.7071068f, 0f), corner.normal, 1e-5f)
        assertEquals(0.5f - 0.4242641f, corner.depth, 1e-5f)

        val flipped = assertNotNull(Collisions.collide(box, Sphere(Vec3(0f, 1.4f, 0f), 0.5f)))
        assertVec(Vec3(0f, -1f, 0f), flipped.normal)
        assertEquals(face.depth, flipped.depth, 1e-6f)
    }

    @Test fun `sphere centre inside aabb exits along least travel axis`() {
        val box = Aabb(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f))
        val hit = assertNotNull(Collisions.collide(Sphere(Vec3(0f, 0.8f, 0f), 0.5f), box))
        assertVec(Vec3.UP, hit.normal)
        assertEquals(0.7f, hit.depth, 1e-5f) // 1 - 0.8 + radius
    }

    @Test fun `sphere plane and aabb plane`() {
        val ground = Plane.ground(0f)
        val sphereHit = assertNotNull(Collisions.collide(Sphere(Vec3(2f, 0.3f, 0f), 0.5f), ground))
        assertVec(Vec3.UP, sphereHit.normal)
        assertEquals(0.2f, sphereHit.depth, 1e-6f)
        assertVec(Vec3(2f, 0f, 0f), sphereHit.point)

        val box = Aabb(Vec3(-1f, -0.25f, -1f), Vec3(1f, 0.75f, 1f))
        val boxHit = assertNotNull(Collisions.collide(box, ground))
        assertVec(Vec3.UP, boxHit.normal)
        assertEquals(0.25f, boxHit.depth, 1e-6f)
    }

    @Test fun `aabb aabb picks minimum overlap axis with sign`() {
        val a = Aabb(Vec3(0f, 0f, 0f), Vec3(2f, 2f, 2f))
        val b = Aabb(Vec3(1.5f, 0.5f, 0.5f), Vec3(3.5f, 2.5f, 2.5f))
        val hit = assertNotNull(Collisions.collide(a, b))
        assertVec(Vec3(-1f, 0f, 0f), hit.normal)
        assertEquals(0.5f, hit.depth, 1e-6f)
        val reverse = assertNotNull(Collisions.collide(b, a))
        assertVec(Vec3.UNIT_X, reverse.normal)
    }

    @Test fun `capsule sphere capsule and plane`() {
        val capsule = Capsule.vertical(Vec3.ZERO, radius = 0.5f, height = 2f)
        val sphereHit =
            assertNotNull(
                Collisions.collide(capsule, Sphere(Vec3(0.8f, 1f, 0f), 0.5f)),
            )
        assertVec(Vec3(-1f, 0f, 0f), sphereHit.normal)
        assertEquals(0.2f, sphereHit.depth, 1e-5f)

        val other = Capsule.vertical(Vec3(0.9f, 0f, 0f), radius = 0.5f, height = 2f)
        val capsuleHit = assertNotNull(Collisions.collide(capsule, other))
        assertVec(Vec3(-1f, 0f, 0f), capsuleHit.normal)
        assertEquals(0.1f, capsuleHit.depth, 1e-5f)

        val sunk = Capsule.vertical(Vec3(0f, -0.2f, 0f), radius = 0.5f, height = 2f)
        val planeHit = assertNotNull(Collisions.collide(sunk, Plane.ground()))
        assertVec(Vec3.UP, planeHit.normal)
        assertEquals(0.2f, planeHit.depth, 1e-5f)
        assertNull(Collisions.collide(capsule, Plane.ground()))
    }

    @Test fun `capsule aabb side top and deep penetration`() {
        val capsule = Capsule.vertical(Vec3.ZERO, radius = 0.5f, height = 2f)
        val wall = Aabb(Vec3(0.4f, 0f, -1f), Vec3(2f, 3f, 1f))
        val side = assertNotNull(Collisions.collide(capsule, wall))
        assertVec(Vec3(-1f, 0f, 0f), side.normal)
        assertEquals(0.1f, side.depth, 1e-5f)

        val floorBox = Aabb(Vec3(-2f, -1f, -2f), Vec3(2f, 0.1f, 2f))
        val top = assertNotNull(Collisions.collide(capsule, floorBox))
        assertVec(Vec3.UP, top.normal)
        assertEquals(0.1f, top.depth, 1e-5f)

        // Axis segment inside the box: min axis exit + radius.
        val bigBox = Aabb(Vec3(-1f, -1f, -1f), Vec3(1f, 3f, 1f))
        val deep = assertNotNull(Collisions.collide(capsule, bigBox))
        assertEquals(1.5f, deep.depth, 1e-5f)
        assertTrue(abs(deep.normal.x) == 1f || abs(deep.normal.z) == 1f)
        // Applying the correction separates the shapes.
        val moved = capsule.translated(deep.normal * deep.depth)
        assertNull(Collisions.collide(moved, bigBox))
    }

    @Test fun `moving by normal times depth separates every pair`() {
        val sphere = Sphere(Vec3(0.2f, 0.9f, 0f), 0.6f)
        val box = Aabb(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f))
        val hit = assertNotNull(Collisions.collide(sphere, box))
        val moved = Sphere(sphere.center + hit.normal * hit.depth, sphere.radius)
        assertNull(Collisions.collide(moved, box))

        val capsule = Capsule.vertical(Vec3(0.8f, 0f, 0f), radius = 0.4f, height = 1.8f)
        val capsuleHit = assertNotNull(Collisions.collide(capsule, box))
        assertNull(Collisions.collide(capsule.translated(capsuleHit.normal * capsuleHit.depth), box))
    }

    @Test fun `invalid shapes are rejected`() {
        assertFailsWith<IllegalArgumentException> { Sphere(Vec3.ZERO, 0f) }
        assertFailsWith<IllegalArgumentException> { Aabb(Vec3.ONE, Vec3.ZERO) }
        assertFailsWith<IllegalArgumentException> { Plane(Vec3(0f, 2f, 0f), 0f) }
        assertFailsWith<IllegalArgumentException> { Capsule.vertical(Vec3.ZERO, 0.5f, 0.9f) }
        assertFailsWith<IllegalArgumentException> {
            Sphere(Vec3(Float.NaN, 0f, 0f), 1f)
        }
    }

    private fun abs(v: Float): Float = if (v < 0f) -v else v
}

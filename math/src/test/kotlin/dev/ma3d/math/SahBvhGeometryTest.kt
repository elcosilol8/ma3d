package dev.ma3d.math

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class SahBvhTest {
    private fun randomBoxes(
        count: Int,
        seed: Int,
    ): List<Aabb3> {
        val random = Random(seed)
        return List(count) {
            val center =
                Vec3(
                    random.nextFloat() * 100f - 50f,
                    random.nextFloat() * 100f - 50f,
                    random.nextFloat() * 100f - 50f,
                )
            val half = Vec3(random.nextFloat() * 3f + 0.1f, random.nextFloat() * 3f + 0.1f, random.nextFloat() * 3f + 0.1f)
            Aabb3(center - half, center + half)
        }
    }

    @Test
    public fun raycastMatchesBruteForce() {
        val boxes = randomBoxes(500, seed = 42)
        val bvh = SahBvh(boxes)
        val random = Random(7)
        repeat(200) {
            val origin = Vec3(random.nextFloat() * 120f - 60f, random.nextFloat() * 120f - 60f, -80f)
            val direction = Vec3(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, 1f)
            val ray = Ray3(origin, direction)
            val hit = bvh.raycastClosest(ray)
            // Brute force with the same slab test via a 1-box BVH per box is
            // overkill; use overlap of a thin box along the ray instead.
            var bruteBest: Pair<Int, Float>? = null
            for ((index, box) in boxes.withIndex()) {
                val single = SahBvh(listOf(box)).raycastClosest(ray)
                if (single != null && (bruteBest == null || single.second < bruteBest.second)) {
                    bruteBest = index to single.second
                }
            }
            if (bruteBest == null) {
                assertNull(hit)
            } else {
                assertNotNull(hit)
                assertEquals(bruteBest.first, hit.first)
                assertTrue(abs(bruteBest.second - hit.second) < 1e-4f)
            }
            assertEquals(bruteBest != null, bvh.raycastAny(ray))
        }
    }

    @Test
    public fun overlapAndPointQueriesMatchBruteForce() {
        val boxes = randomBoxes(300, seed = 1)
        val bvh = SahBvh(boxes)
        val query = Aabb3(Vec3(-10f, -10f, -10f), Vec3(10f, 10f, 10f))
        val expected = boxes.indices.filter { boxes[it].intersects(query) }
        assertEquals(expected, bvh.queryOverlap(query))
        val point = Vec3(0f, 0f, 0f)
        assertEquals(boxes.indices.filter { boxes[it].contains(point) }, bvh.queryPoint(point))
        assertTrue(bvh.lastStats.nodesVisited > 0)
    }

    @Test
    public fun refitAfterMovingBoxes() {
        val boxes = randomBoxes(100, seed = 3).toMutableList()
        val bvh = SahBvh(boxes)
        val moved = Aabb3(Vec3(1000f, 1000f, 1000f), Vec3(1002f, 1002f, 1002f))
        bvh.updateBox(0, moved)
        boxes[0] = moved
        assertEquals(listOf(0), bvh.queryPoint(Vec3(1001f, 1001f, 1001f)))
        val query = Aabb3(Vec3(-5f, -5f, -5f), Vec3(5f, 5f, 5f))
        assertEquals(boxes.indices.filter { boxes[it].intersects(query) }, bvh.queryOverlap(query))
        assertTrue(bvh.bounds()!!.contains(Vec3(1001f, 1001f, 1001f)))
    }

    @Test
    public fun emptyAndSingleBox() {
        val empty = SahBvh(emptyList())
        assertNull(empty.raycastClosest(Ray3(Vec3.ZERO, Vec3.UNIT_Z)))
        assertEquals(emptyList(), empty.queryOverlap(Aabb3(Vec3.ZERO, Vec3.ONE)))
        assertEquals(0, empty.depth())
        val single = SahBvh(listOf(Aabb3(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f))))
        val hit = single.raycastClosest(Ray3(Vec3(0f, 0f, -5f), Vec3.UNIT_Z))
        assertNotNull(hit)
        assertEquals(0, hit.first)
        assertTrue(abs(hit.second - 4f) < 1e-5f)
        assertEquals(1, single.depth())
    }

    @Test
    public fun frustumQueryIsConservativeAndComplete() {
        val boxes = randomBoxes(200, seed = 9)
        val bvh = SahBvh(boxes)
        val viewProjection =
            Mat4.perspective(MathKit.PI / 3f, 1f, 0.1f, 200f) *
                Mat4Ops.lookAt(Vec3(0f, 0f, 80f), Vec3.ZERO, Vec3.UNIT_Y)
        val frustum = Frustum.fromViewProjection(viewProjection)
        val expected = boxes.indices.filter { frustum.intersectsAabb(boxes[it]) }
        assertEquals(expected, bvh.queryFrustum(frustum))
    }

    @Test
    public fun mortonOrderIsPermutation() {
        val boxes = randomBoxes(128, seed = 5)
        val order = SahBvh.mortonOrder(boxes)
        assertEquals(boxes.indices.toList(), order.sorted())
        assertTrue(bvhCostIsFinite(boxes))
    }

    private fun bvhCostIsFinite(boxes: List<Aabb3>): Boolean {
        val bvh = SahBvh(boxes)
        return bvh.sahCost().isFinite() && bvh.sahCost() > 0f && bvh.leafCount() > 1
    }
}

public class Geometry3dAdvancedTest {
    @Test
    public fun obbContainsClosestAndRaycast() {
        val obb =
            Obb.fromTransform(
                Transform(position = Vec3(1f, 0f, 0f), rotation = Quat.axisAngle(Vec3.UNIT_Z, MathKit.PI / 4f)),
                Vec3(2f, 0.5f, 0.5f),
            )
        assertTrue(obb.contains(Vec3(1f, 0f, 0f)))
        assertFalse(obb.contains(Vec3(10f, 0f, 0f)))
        assertEquals(8, obb.corners().size)
        assertTrue(obb.toAabb().contains(obb.center))
        val t = obb.raycast(Ray3(Vec3(1f, -10f, 0f), Vec3.UNIT_Y))
        assertNotNull(t)
        assertTrue(t in 8f..10f)
        assertTrue(obb.distanceTo(Vec3(1f, 10f, 0f)) > 8f)
    }

    @Test
    public fun obbSatPenetration() {
        val a = Obb.fromAabb(Aabb3(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f)))
        val overlapping = Obb.fromAabb(Aabb3(Vec3(0.5f, -1f, -1f), Vec3(2.5f, 1f, 1f)))
        val separated = Obb.fromAabb(Aabb3(Vec3(5f, -1f, -1f), Vec3(7f, 1f, 1f)))
        assertTrue(a.intersects(overlapping))
        assertTrue(abs((a.penetrationDepth(overlapping) ?: -1f) - 0.5f) < 1e-5f)
        assertFalse(a.intersects(separated))
        assertNull(a.penetrationDepth(separated))
        val rotated =
            Obb.fromTransform(
                Transform(position = Vec3(1.8f, 0f, 0f), rotation = Quat.axisAngle(Vec3.UNIT_Z, MathKit.PI / 4f)),
                Vec3(1f, 1f, 1f),
            )
        assertTrue(a.intersects(rotated))
    }

    @Test
    public fun obbFitToPointsContainsAll() {
        val random = Random(11)
        val points =
            List(200) {
                Vec3(random.nextFloat() * 10f, random.nextFloat() * 2f, random.nextFloat() * 2f)
            }
        val obb = Obb.fitToPoints(points)
        for (point in points) {
            val local = obb.toLocal(point)
            assertTrue(abs(local.x) <= obb.halfExtents.x + 1e-4f, "x outside: $local vs ${obb.halfExtents}")
            assertTrue(abs(local.y) <= obb.halfExtents.y + 1e-4f)
            assertTrue(abs(local.z) <= obb.halfExtents.z + 1e-4f)
        }
        // PCA should find the long axis: largest extent along local X.
        assertTrue(obb.halfExtents.x >= obb.halfExtents.y)
        assertTrue(obb.halfExtents.x >= obb.halfExtents.z)
    }

    @Test
    public fun capsuleQueries() {
        val capsule = Capsule(Vec3(0f, 0f, 0f), Vec3(0f, 2f, 0f), radius = 0.5f)
        assertTrue(capsule.contains(Vec3(0.4f, 1f, 0f)))
        assertFalse(capsule.contains(Vec3(0.6f, 1f, 0f)))
        assertTrue(abs(capsule.distanceTo(Vec3(1.5f, 1f, 0f)) - 1f) < 1e-5f)
        assertTrue(capsule.intersectsSphere(Sphere(Vec3(0.9f, 1f, 0f), 0.5f)))
        assertTrue(capsule.intersectsCapsule(Capsule(Vec3(0.8f, 0f, 0f), Vec3(0.8f, 2f, 0f), 0.5f)))
        assertFalse(capsule.intersectsCapsule(Capsule(Vec3(2f, 0f, 0f), Vec3(2f, 2f, 0f), 0.5f)))
        val t = capsule.raycast(Ray3(Vec3(-5f, 1f, 0f), Vec3.UNIT_X))
        assertNotNull(t)
        assertTrue(abs(t - 4.5f) < 1e-4f)
    }

    @Test
    public fun triangleQueries() {
        val triangle = Triangle3(Vec3(0f, 0f, 0f), Vec3(2f, 0f, 0f), Vec3(0f, 2f, 0f))
        assertTrue(abs(triangle.area - 2f) < 1e-6f)
        val barycentric = triangle.barycentric(Vec3(0.5f, 0.5f, 0f))
        assertTrue(abs(barycentric.x + barycentric.y + barycentric.z - 1f) < 1e-6f)
        assertTrue(triangle.pointAt(barycentric).distanceTo(Vec3(0.5f, 0.5f, 0f)) < 1e-5f)
        assertTrue(triangle.closestPoint(Vec3(0.5f, 0.5f, 3f)).distanceTo(Vec3(0.5f, 0.5f, 0f)) < 1e-5f)
        assertTrue(triangle.closestPoint(Vec3(-1f, -1f, 0f)).distanceTo(Vec3.ZERO) < 1e-5f)
        val hit = triangle.raycast(Ray3(Vec3(0.5f, 0.5f, -1f), Vec3.UNIT_Z))
        assertNotNull(hit)
        assertTrue(abs(hit.first - 1f) < 1e-6f)
        assertNull(triangle.raycast(Ray3(Vec3(3f, 3f, -1f), Vec3.UNIT_Z)))
    }

    @Test
    public fun segmentSegmentClosest() {
        val (first, second, distance) =
            segmentSegmentClosest(
                Vec3(-1f, 0f, 0f),
                Vec3(1f, 0f, 0f),
                Vec3(0f, 1f, -1f),
                Vec3(0f, 1f, 1f),
            )
        assertTrue(abs(distance - 1f) < 1e-6f)
        assertTrue(first.distanceTo(Vec3.ZERO) < 1e-6f)
        assertTrue(second.distanceTo(Vec3(0f, 1f, 0f)) < 1e-6f)
        val parallel =
            segmentSegmentClosest(Vec3.ZERO, Vec3.UNIT_X, Vec3(0f, 2f, 0f), Vec3(1f, 2f, 0f))
        assertTrue(abs(parallel.third - 2f) < 1e-6f)
    }

    @Test
    public fun frustumClassificationAndLod() {
        val viewProjection =
            Mat4.perspective(MathKit.PI / 2f, 1f, 0.1f, 100f) *
                Mat4Ops.lookAt(Vec3.ZERO, Vec3(0f, 0f, -1f), Vec3.UNIT_Y)
        val frustum = Frustum.fromViewProjection(viewProjection)
        assertEquals(
            FrustumClassification.INSIDE,
            FrustumCulling.classifySphere(frustum, Sphere(Vec3(0f, 0f, -10f), 1f)),
        )
        assertEquals(
            FrustumClassification.OUTSIDE,
            FrustumCulling.classifySphere(frustum, Sphere(Vec3(0f, 0f, 10f), 1f)),
        )
        assertEquals(
            FrustumClassification.INTERSECTING,
            FrustumCulling.classifyAabb(frustum, Aabb3(Vec3(-1f, -1f, -1f), Vec3(1f, 1f, 1f))),
        )
        val fraction = FrustumCulling.screenHeightFraction(Sphere(Vec3(0f, 0f, -10f), 1f), Vec3.ZERO, MathKit.PI / 2f)
        assertTrue(abs(fraction - 0.1f) < 1e-5f)
        assertEquals(0, FrustumCulling.selectLod(0.5f, listOf(0.25f, 0.1f, 0.02f)))
        assertEquals(2, FrustumCulling.selectLod(0.05f, listOf(0.25f, 0.1f, 0.02f)))
        assertEquals(3, FrustumCulling.selectLod(0.01f, listOf(0.25f, 0.1f, 0.02f)))
    }
}

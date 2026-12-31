package dev.ma3d.kmp

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class GeometryTest {
    @Test
    public fun vec2Arithmetic() {
        val a = Vec2f(3f, 4f)
        assertEquals(5f, a.length())
        assertEquals(Vec2f(4f, 6f), a + Vec2f(1f, 2f))
        assertEquals(11f, a.dot(Vec2f(1f, 2f)))
        assertEquals(2f, a.cross(Vec2f(1f, 2f)))
        assertEquals(Vec2f.ZERO, Vec2f.ZERO.normalizedOrZero())
        assertEquals(Vec2f(-4f, 3f), a.perpendicular())
    }

    @Test
    public fun vec3CrossIsOrthogonal() {
        val x = Vec3f.UNIT_X
        val y = Vec3f.UNIT_Y
        assertEquals(Vec3f.UNIT_Z, x.cross(y))
        val rng = SplitMix64(42L)
        repeat(200) {
            val a = Vec3f(rng.nextFloat() - 0.5f, rng.nextFloat() - 0.5f, rng.nextFloat() - 0.5f)
            val b = Vec3f(rng.nextFloat() - 0.5f, rng.nextFloat() - 0.5f, rng.nextFloat() - 0.5f)
            val c = a.cross(b)
            assertTrue(abs(c.dot(a)) < 1e-5f, "cross not orthogonal to a")
            assertTrue(abs(c.dot(b)) < 1e-5f, "cross not orthogonal to b")
        }
    }

    @Test
    public fun aabbOperations() {
        val box = Aabb2f(Vec2f(0f, 0f), Vec2f(10f, 4f))
        assertTrue(box.contains(Vec2f(10f, 4f)))
        assertFalse(box.contains(Vec2f(10.1f, 2f)))
        assertEquals(40f, box.area())
        val other = Aabb2f(Vec2f(5f, 2f), Vec2f(20f, 9f))
        assertEquals(Aabb2f(Vec2f(5f, 2f), Vec2f(10f, 4f)), box.intersection(other))
        assertNull(box.intersection(Aabb2f(Vec2f(11f, 0f), Vec2f(12f, 1f))))
        assertEquals(Vec2f(10f, 0f), box.clampPoint(Vec2f(99f, -3f)))
        assertEquals(25f, box.distanceSquaredTo(Vec2f(15f, 2f)))
        assertEquals(box, Aabb2f.ofPoints(listOf(Vec2f(0f, 4f), Vec2f(10f, 0f), Vec2f(5f, 2f))))
    }

    @Test
    public fun rayIntersections() {
        val ray = Ray2f(Vec2f(-5f, 0f), Vec2f(1f, 0f))
        assertEquals(3f, ray.intersect(CircleF(Vec2f(0f, 0f), 2f)))
        assertNull(ray.intersect(CircleF(Vec2f(0f, 5f), 2f)))
        assertEquals(5f, ray.intersect(Aabb2f(Vec2f(0f, -1f), Vec2f(2f, 1f))))
        assertEquals(0f, Ray2f(Vec2f(1f, 0f), Vec2f(1f, 0f)).intersect(Aabb2f(Vec2f(0f, -1f), Vec2f(2f, 1f))))
        assertEquals(5f, ray.intersectSegment(Vec2f(0f, -1f), Vec2f(0f, 1f)))
        assertNull(ray.intersectSegment(Vec2f(0f, 2f), Vec2f(0f, 3f)))

        val ray3 = Ray3f(Vec3f(0f, 0f, -5f), Vec3f(0f, 0f, 1f))
        assertEquals(5f, ray3.intersectTriangle(Vec3f(-1f, -1f, 0f), Vec3f(1f, -1f, 0f), Vec3f(0f, 1f, 0f)))
        assertNull(ray3.intersectTriangle(Vec3f(2f, 2f, 0f), Vec3f(3f, 2f, 0f), Vec3f(2f, 3f, 0f)))
        assertEquals(4f, ray3.intersect(SphereF(Vec3f.ZERO, 1f)))
    }

    @Test
    public fun segmentIntersectionCases() {
        assertEquals(
            Vec2f(1f, 1f),
            Segment2f.intersection(Vec2f(0f, 0f), Vec2f(2f, 2f), Vec2f(0f, 2f), Vec2f(2f, 0f)),
        )
        assertNull(Segment2f.intersection(Vec2f(0f, 0f), Vec2f(1f, 0f), Vec2f(0f, 1f), Vec2f(1f, 1f)))
        // Collinear overlap and disjoint collinear.
        assertEquals(Vec2f(1f, 0f), Segment2f.intersection(Vec2f(0f, 0f), Vec2f(3f, 0f), Vec2f(1f, 0f), Vec2f(2f, 0f)))
        assertNull(Segment2f.intersection(Vec2f(0f, 0f), Vec2f(1f, 0f), Vec2f(2f, 0f), Vec2f(3f, 0f)))
        assertEquals(Vec2f(1f, 0f), Segment2f.closestPoint(Vec2f(0f, 0f), Vec2f(2f, 0f), Vec2f(1f, 5f)))
        assertEquals(Vec2f(2f, 0f), Segment2f.closestPoint(Vec2f(0f, 0f), Vec2f(2f, 0f), Vec2f(9f, 5f)))
    }

    @Test
    public fun polygonQueries() {
        val square = listOf(Vec2f(0f, 0f), Vec2f(4f, 0f), Vec2f(4f, 4f), Vec2f(0f, 4f))
        assertEquals(16f, Polygon2f.signedArea(square))
        assertTrue(Polygon2f.isCounterClockwise(square))
        assertEquals(Vec2f(2f, 2f), Polygon2f.centroid(square))
        assertEquals(16f, Polygon2f.perimeter(square))
        assertTrue(Polygon2f.containsPoint(square, Vec2f(2f, 2f)))
        assertTrue(Polygon2f.containsPoint(square, Vec2f(0f, 2f))) // on edge
        assertFalse(Polygon2f.containsPoint(square, Vec2f(5f, 2f)))
        val bary = Polygon2f.barycentric(Vec2f(1f, 1f), Vec2f(0f, 0f), Vec2f(4f, 0f), Vec2f(0f, 4f))!!
        assertTrue(abs(bary.first + bary.second + bary.third - 1f) < 1e-6f)
        assertEquals(0.5f, bary.first)
    }

    @Test
    public fun convexHullContainsAllPoints() {
        val rng = SplitMix64(7L)
        val points = List(500) { Vec2f(rng.nextFloat() * 100f, rng.nextFloat() * 100f) }
        val hull = Polygon2f.convexHull(points)
        assertTrue(hull.size >= 3)
        assertTrue(Polygon2f.isCounterClockwise(hull))
        for (point in points) {
            assertTrue(Polygon2f.containsPoint(hull, point), "point $point outside hull")
        }
        // Square with interior and collinear edge points: hull is the 4 corners.
        val square =
            listOf(
                Vec2f(0f, 0f),
                Vec2f(2f, 0f),
                Vec2f(1f, 0f),
                Vec2f(2f, 2f),
                Vec2f(0f, 2f),
                Vec2f(1f, 1f),
            )
        assertEquals(4, Polygon2f.convexHull(square).size)
    }
}

public class OrderedCollectionsTest {
    @Test
    public fun binaryHeapDrainsSorted() {
        val rng = SplitMix64(99L)
        val heap = BinaryHeap<Int>(naturalOrder())
        val values = List(1000) { rng.nextInt(100000) }
        values.forEach { heap.push(it) }
        assertEquals(values.sorted(), heap.drainSorted())
        assertTrue(heap.isEmpty)
        assertNull(heap.pop())
    }

    @Test
    public fun indexedPriorityQueueDecreaseKey() {
        val queue = IndexedPriorityQueue()
        queue.pushOrUpdate(1, 10f)
        queue.pushOrUpdate(2, 5f)
        queue.pushOrUpdate(3, 7f)
        assertEquals(2, queue.peekId())
        queue.pushOrUpdate(1, 1f) // decrease-key
        assertEquals(1, queue.popId())
        queue.pushOrUpdate(2, 20f) // increase-key
        assertEquals(3, queue.popId())
        assertEquals(2, queue.popId())
        assertTrue(queue.isEmpty)
        // Large sparse ids grow the index arrays.
        queue.pushOrUpdate(100000, 1f)
        assertTrue(queue.contains(100000))
        assertTrue(queue.remove(100000))
        assertFalse(queue.contains(100000))
    }

    @Test
    public fun indexedPriorityQueueMatchesSortedOracle() {
        val rng = SplitMix64(1234L)
        val queue = IndexedPriorityQueue()
        val priorities = HashMap<Int, Float>()
        repeat(2000) {
            val id = rng.nextInt(300)
            val priority = rng.nextFloat() * 100f
            queue.pushOrUpdate(id, priority)
            priorities[id] = priority
        }
        var previous = -1f
        while (!queue.isEmpty) {
            val id = queue.popId()!!
            val priority = priorities.remove(id)!!
            assertTrue(priority >= previous, "pop order violated")
            previous = priority
        }
        assertTrue(priorities.isEmpty())
    }

    @Test
    public fun lruCacheEvictsOldest() {
        val evicted = ArrayList<Pair<String, Int>>()
        val cache = LruCache<String, Int>(3) { k, v -> evicted.add(k to v) }
        cache.put("a", 1)
        cache.put("b", 2)
        cache.put("c", 3)
        assertEquals(1, cache.get("a")) // a becomes most-recent
        cache.put("d", 4) // evicts b
        assertEquals(listOf("b" to 2), evicted)
        assertEquals(listOf("c", "a", "d"), cache.keysOldestFirst())
        assertNull(cache.get("b"))
        assertEquals(1L, cache.missCount)
        assertEquals(3, cache.peek("c"))
        assertEquals(listOf("c", "a", "d"), cache.keysOldestFirst()) // peek does not promote
        assertEquals(4, cache.getOrPut("d") { 99 })
        assertEquals(5, cache.getOrPut("e") { 5 })
    }

    @Test
    public fun intervalSetMergesAndSplits() {
        val set = IntervalSet()
        set.add(0, 10)
        set.add(20, 30)
        set.add(10, 20) // bridges both
        assertEquals(listOf(0 to 30), set.intervals())
        assertEquals(30L, set.coveredCount())
        set.remove(5, 25)
        assertEquals(listOf(0 to 5, 25 to 30), set.intervals())
        assertTrue(set.contains(4))
        assertFalse(set.contains(5))
        assertTrue(set.containsRange(25, 30))
        assertEquals(5, set.firstGap(10, 0, 100))
        assertEquals(30, set.firstGap(25, 0, 100))
        assertNull(set.firstGap(80, 0, 100))
    }

    @Test
    public fun intervalSetMatchesBooleanOracle() {
        val rng = SplitMix64(555L)
        val set = IntervalSet()
        val oracle = BooleanArray(200)
        repeat(500) {
            val start = rng.nextInt(180)
            val end = start + 1 + rng.nextInt(20)
            if (rng.nextBoolean()) {
                set.add(start, end)
                for (i in start until end) oracle[i] = true
            } else {
                set.remove(start, end)
                for (i in start until end) oracle[i] = false
            }
        }
        for (i in oracle.indices) {
            assertEquals(oracle[i], set.contains(i), "mismatch at $i")
        }
        assertEquals(oracle.count { it }.toLong(), set.coveredCount())
    }

    @Test
    public fun unionFindGroups() {
        val uf = UnionFind(6)
        assertEquals(6, uf.componentCount)
        assertTrue(uf.union(0, 1))
        assertTrue(uf.union(1, 2))
        assertFalse(uf.union(0, 2))
        assertTrue(uf.union(4, 5))
        assertEquals(3, uf.componentCount)
        assertTrue(uf.connected(0, 2))
        assertFalse(uf.connected(0, 3))
        assertEquals(listOf(listOf(0, 1, 2), listOf(3), listOf(4, 5)), uf.groups())
        uf.ensureSize(8)
        assertEquals(5, uf.componentCount)
    }
}

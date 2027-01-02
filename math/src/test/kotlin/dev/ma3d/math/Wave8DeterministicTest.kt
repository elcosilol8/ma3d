package dev.ma3d.math

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class Wave8DeterministicTest {
    @Test fun `hash framing distinguishes field boundaries`() {
        assertNotEquals(DetHash64.of(1L, 23L), DetHash64.of(12L, 3L))
        val a = DetHash64().mixString(0, "ab").mixString(1, "c")
        val b = DetHash64().mixString(0, "a").mixString(1, "bc")
        assertNotEquals(a.value, b.value)
        assertEquals(DetHash64.of(7L, 8L), DetHash64.of(7L, 8L))
    }

    @Test fun `rng is reproducible and streams are independent`() {
        val a = DetRng(42L, 1L)
        val b = DetRng(42L, 1L)
        repeat(100) { assertEquals(a.nextUInt(), b.nextUInt()) }
        val parent = DetRng(9L)
        val childA = parent.stream(1L)
        val childB = parent.stream(2L)
        assertNotEquals(childA.nextUInt(), childB.nextUInt())
        // Consuming a child never shifts the parent sequence.
        val reference = DetRng(9L)
        assertEquals(reference.nextUInt(), parent.nextUInt())
    }

    @Test fun `rng snapshot restores exact sequence`() {
        val rng = DetRng.named(123L, "loot")
        repeat(10) { rng.nextInt(1000) }
        val snapshot = rng.snapshot()
        val expected = List(10) { rng.nextInt(1000) }
        val restored = DetRng.restore(snapshot)
        assertEquals(expected, List(10) { restored.nextInt(1000) })
    }

    @Test fun `rng ranges and weighted picks stay in bounds`() {
        val rng = DetRng(7L)
        repeat(1000) {
            assertTrue(rng.nextInt(6) in 0..5)
            assertTrue(rng.nextIntIn(-3, 3) in -3..3)
            val fixed = rng.nextFixed01()
            assertTrue(fixed.raw in 0 until Fixed32.ONE_RAW)
        }
        val weights = listOf(Fixed32.ZERO, Fixed32.ONE, Fixed32.ZERO)
        repeat(50) { assertEquals(1, rng.pickWeighted(weights)) }
        assertEquals((1..20).toList(), rng.shuffled((1..20).toList()).sorted())
        assertFailsWith<IllegalArgumentException> { rng.nextInt(0) }
    }

    @Test fun `fixed aabb operations`() {
        val a = FixedAabb2.around(FixedVec2.of(0.0, 0.0), FixedVec2.of(1.0, 2.0))
        val b = FixedAabb2.around(FixedVec2.of(1.5, 0.0), FixedVec2.of(1.0, 1.0))
        assertTrue(a.contains(FixedVec2.ZERO))
        assertTrue(a.overlaps(b))
        assertEquals(Fixed32.ofInt(8), a.area)
        assertTrue(a.intersection(b) != null)
        assertTrue(a.union(b).contains(FixedVec2.of(2.5, 0.0)))
        assertEquals(Fixed32.ZERO, a.distanceSquaredTo(FixedVec2.ZERO))
        assertTrue(a.swept(FixedVec2.of(5.0, 0.0)).contains(FixedVec2.of(5.5, 0.0)))
        val box3 = FixedAabb3.around(FixedVec3.ZERO, FixedVec3.of(1.0, 2.0, 3.0))
        assertEquals(2, box3.longestAxis())
        assertTrue(box3.contains(FixedVec3.of(0.5, 0.5, 0.5)))
    }

    @Test fun `exact geometry predicates`() {
        val a = FixedVec2.of(0.0, 0.0)
        val b = FixedVec2.of(2.0, 2.0)
        val c = FixedVec2.of(0.0, 2.0)
        val d = FixedVec2.of(2.0, 0.0)
        assertTrue(DetGeometry2.segmentsIntersect(a, b, c, d))
        assertEquals(0, DetGeometry2.orientation(a, FixedVec2.of(1.0, 1.0), b))
        val square =
            listOf(
                FixedVec2.of(0.0, 0.0),
                FixedVec2.of(4.0, 0.0),
                FixedVec2.of(4.0, 4.0),
                FixedVec2.of(0.0, 4.0),
            )
        assertTrue(DetGeometry2.pointInPolygon(FixedVec2.of(2.0, 2.0), square))
        assertTrue(!DetGeometry2.pointInPolygon(FixedVec2.of(5.0, 2.0), square))
        assertEquals(Fixed32.ofInt(16), DetGeometry2.signedArea(square))
        val hull = DetGeometry2.convexHull(square + FixedVec2.of(2.0, 2.0))
        assertEquals(4, hull.size)
        val (closest, t) = DetGeometry2.closestOnSegment(a, b, FixedVec2.of(2.0, 0.0))
        assertEquals(Fixed32.HALF, t)
        assertEquals(FixedVec2.of(1.0, 1.0), closest)
    }

    @Test fun `curves and damping are monotonic and bounded`() {
        var previous = Fixed32.ZERO
        for (step in 0..20) {
            val t = Fixed32.ofRatio(step, 20)
            val value = DetCurves.smoothstep(Fixed32.ZERO, Fixed32.ONE, t)
            assertTrue(value >= previous)
            previous = value
        }
        assertEquals(Fixed32.ONE, DetCurves.expNeg(Fixed32.ZERO))
        assertTrue(abs(DetCurves.expNeg(Fixed32.ONE).toDouble() - 0.3679) < 0.01)
        val damped = DetCurves.damp(Fixed32.ZERO, Fixed32.ofInt(10), Fixed32.ofInt(5), Fixed32.ofRatio(1, 60))
        assertTrue(damped.raw > 0 && damped < Fixed32.ofInt(10))
        assertEquals(Fixed32.ONE, DetCurves.falloff(Fixed32.ZERO, Fixed32.ONE, Fixed32.ofInt(5)))
        assertEquals(Fixed32.ZERO, DetCurves.falloff(Fixed32.ofInt(9), Fixed32.ONE, Fixed32.ofInt(5)))
        val piecewise =
            DetCurves.piecewise(
                listOf(Fixed32.ZERO to Fixed32.ZERO, Fixed32.ONE to Fixed32.ofInt(2)),
                Fixed32.HALF,
            )
        assertEquals(Fixed32.ONE, piecewise)
    }

    @Test fun `kalman converges and saturating math never wraps`() {
        val filter = DetKalman1D()
        repeat(100) { filter.update(Fixed32.ofInt(5)) }
        assertTrue(abs(filter.estimate.toDouble() - 5.0) < 0.1)
        assertEquals(Fixed32.MAX, DetSaturating.add(Fixed32.MAX, Fixed32.ONE))
        assertEquals(Fixed32.ofInt(3), DetSaturating.moveTowards(Fixed32.ZERO, Fixed32.ofInt(10), Fixed32.ofInt(3)))
        val cell = DetCell.of2D(FixedVec2.of(3.5, -1.5), 17)
        assertEquals(DetCell(1, -1), cell)
        assertEquals(9, cell.neighbors2D().size)
        assertEquals(27, cell.neighbors3D().size)
    }
}

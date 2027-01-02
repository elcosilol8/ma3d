package dev.ma3d.ecs

import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedAabb2
import dev.ma3d.math.FixedVec2
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave9SoaQueriesTest {
    @Test
    fun `allocator reuses ids fifo with generations`() {
        val allocator = DetEntityAllocator()
        val a = allocator.allocate()
        val b = allocator.allocate()
        val c = allocator.allocate()
        assertTrue(allocator.free(b))
        assertFalse(allocator.isAlive(b))
        val d = allocator.allocate()
        assertEquals(b.index, d.index)
        assertEquals(b.generation + 1, d.generation)
        assertFalse(allocator.free(b))
        assertEquals(listOf(a, c, d).sortedBy { it.index }, allocator.aliveEntities())
        val snapshot = allocator.snapshot()
        allocator.free(a)
        allocator.restore(snapshot)
        assertTrue(allocator.isAlive(a))
    }

    private fun table(): FixedSoaTable {
        val table = FixedSoaTable(listOf("x", "y", "vx", "vy", "health"))
        for (entity in listOf(5, 1, 3)) {
            table.addRow(entity, tick = 1)
            table.set(entity, "x", Fixed32.ofInt(entity), tick = 1)
            table.set(entity, "vx", Fixed32.ONE, tick = 1)
            table.set(entity, "health", Fixed32.ofInt(10 - entity), tick = 1)
        }
        return table
    }

    @Test
    fun `soa table sorted rows kernels and stats`() {
        val table = table()
        assertEquals(listOf(1, 3, 5), table.entityIndices())
        table.integrate("x", "vx", Fixed32.HALF, tick = 2)
        assertEquals(Fixed32.ofDouble(1.5), table.get(1, "x"))
        table.addAll("health", Fixed32.ofInt(-1), tick = 3)
        assertEquals(Fixed32.ofInt(8), table.get(1, "health"))
        table.clampAll("health", Fixed32.ZERO, Fixed32.ofInt(5), tick = 4)
        assertEquals(Fixed32.ofInt(5), table.get(1, "health"))
        assertEquals(listOf(1, 3, 5), table.changedSince(2))
        val stats = table.columnStats("x")
        assertEquals(3, stats.count)
        assertTrue(abs(stats.mean.toDouble() - 3.5) < 0.01)
        assertTrue(table.removeRow(3))
        assertEquals(listOf(1, 5), table.entityIndices())
        assertNull(table.get(3, "x"))
    }

    @Test
    fun `snapshot delta round trip`() {
        val table = table()
        val before = table.snapshot(tick = 10)
        table.set(1, "health", Fixed32.ofInt(3), tick = 11)
        table.addRow(7, tick = 11)
        table.set(7, "x", Fixed32.ofInt(7), tick = 11)
        table.removeRow(5)
        val after = table.snapshot(tick = 11)
        val delta = before.deltaTo(after)
        assertFalse(delta.isEmpty)
        val restored = FixedSoaTable(table.columnNames)
        restored.restore(before)
        delta.applyTo(restored)
        assertEquals(after.hash64(), restored.snapshot(tick = 11).hash64())
        assertEquals(table.hash64(), restored.hash64())
    }

    @Test
    fun `spatial hash radius rect pairs nearest`() {
        val table = FixedSoaTable(listOf("x", "y"))
        val positions =
            mapOf(
                1 to (0.0 to 0.0),
                2 to (1.0 to 0.0),
                3 to (5.0 to 5.0),
                4 to (0.5 to 0.5),
            )
        for ((entity, position) in positions) {
            table.set(entity, "x", Fixed32.ofDouble(position.first), tick = 0)
            table.set(entity, "y", Fixed32.ofDouble(position.second), tick = 0)
        }
        val hash = SoaSpatialHash(Fixed32.ONE)
        hash.rebuild(table, "x", "y")
        assertEquals(listOf(1, 2, 4), hash.queryRadius(FixedVec2.ZERO, Fixed32.ofDouble(1.1)))
        assertEquals(
            listOf(3),
            hash.queryRect(FixedAabb2(FixedVec2.of(4.0, 4.0), FixedVec2.of(6.0, 6.0))),
        )
        val pairs = hash.neighborPairs(Fixed32.ofDouble(1.1))
        assertTrue((1 to 2) in pairs && (1 to 4) in pairs)
        assertEquals(4, hash.nearest(FixedVec2.of(0.4, 0.4), Fixed32.ofInt(2)))
        assertNull(hash.nearest(FixedVec2.of(20.0, 20.0), Fixed32.ONE))
    }

    @Test
    fun `sorted index range and extremes`() {
        val table = table()
        val index = SoaSortedIndex(table, "health")
        assertEquals(listOf(5), index.range(Fixed32.ofInt(5), Fixed32.ofInt(5)))
        assertEquals(listOf(5, 3), index.smallest(2))
        assertEquals(listOf(1), index.largest(1))
        assertNotNull(index.median())
        table.addRow(9, tick = 5)
        assertTrue(index.isStale)
        assertEquals(4, index.smallest(10).size)
    }

    @Test
    fun `partition ranges and worker independent reduction`() {
        val ranges = DetPartition.ranges(10, 3)
        assertEquals(listOf(0 until 4, 4 until 7, 7 until 10), ranges)
        assertEquals(3, DetPartition.chunks(10, 4).size)
        val values = IntArray(100) { Fixed32.ofRatio(it, 7).raw }
        val sequential = DetPartition.sumFixed(values, 100, 1)
        for (workers in listOf(2, 3, 7, 16)) {
            assertEquals(sequential, DetPartition.sumFixed(values, 100, workers))
            assertEquals(0, DetPartition.argMin(values, 100, workers))
        }
    }

    @Test
    fun `soa query across archetypes`() {
        val withHealth = table()
        val noHealth = FixedSoaTable(listOf("x", "y"))
        noHealth.addRow(2, tick = 1)
        val query = SoaQuery(required = listOf("x"), excluded = listOf("health"))
        assertFalse(query.matches(withHealth))
        assertTrue(query.matches(noHealth))
        assertEquals(1, query.countIn(listOf(withHealth, noHealth)))
        assertTrue(query.describe().contains("without(health)"))
        val changed = SoaQuery(required = listOf("x"), changedSinceTick = 0)
        assertEquals(3, changed.entitiesIn(withHealth).size)
    }
}

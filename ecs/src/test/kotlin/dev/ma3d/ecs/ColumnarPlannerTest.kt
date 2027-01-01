package dev.ma3d.ecs

import dev.ma3d.math.Pcg32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class ColumnarPlannerTest {
    private fun table(capacity: Int = 8): ColumnarTable =
        ColumnarTable(
            listOf(
                ColumnDef("x", ColumnKind.FLOAT),
                ColumnDef("y", ColumnKind.FLOAT),
                ColumnDef("health", ColumnKind.INT),
                ColumnDef("flags", ColumnKind.BOOLEAN),
            ),
            chunkCapacity = capacity,
        )

    @Test
    public fun addRemoveSwapRemoveKeepsIdsStable() {
        val table = table(capacity = 4)
        val ids =
            (0 until 10).map { i ->
                val id = table.addRow(tick = 1)
                table.setFloat(id, 0, i.toFloat(), tick = 1)
                table.setInt(id, 2, 100 - i, tick = 1)
                id
            }
        assertEquals(10, table.rowCount)
        assertEquals(3, table.chunkCount)
        // Remove from the middle of chunk 0 and chunk 1.
        assertTrue(table.removeRow(ids[1]))
        assertTrue(table.removeRow(ids[5]))
        assertFalse(table.removeRow(ids[1]))
        assertEquals(8, table.rowCount)
        for ((index, id) in ids.withIndex()) {
            if (index == 1 || index == 5) {
                assertFalse(table.contains(id))
            } else {
                assertEquals(index.toFloat(), table.getFloat(id, 0))
                assertEquals(100 - index, table.getInt(id, 2))
            }
        }
        // New rows reuse freed slots before growing.
        val chunksBefore = table.chunkCount
        table.addRow(tick = 2)
        table.addRow(tick = 2)
        assertEquals(chunksBefore, table.chunkCount)
        assertEquals(10, table.rowCount)
    }

    @Test
    public fun chunkIterationAndChangedPruning() {
        val table = table(capacity = 16)
        val ids =
            table.addRows(64, tick = 1) { id, view, row ->
                view.floats(0)[row] = id.toFloat()
                view.markWritten(0, 1)
            }
        assertEquals(64, ids.size)
        var sum = 0f
        table.forEachChunk { view ->
            val xs = view.floats(0)
            for (row in 0 until view.count) sum += xs[row]
        }
        assertEquals((0 until 64).sum().toFloat(), sum)
        // Nothing changed after tick 1.
        assertEquals(0, table.changedChunkCount(intArrayOf(0), sinceTick = 1))
        // Touch one row in one chunk at tick 5.
        table.setFloat(ids[40], 0, 999f, tick = 5)
        assertEquals(1, table.changedChunkCount(intArrayOf(0), sinceTick = 1))
        var visitedRows = 0
        val visited =
            table.forEachChangedChunk(intArrayOf(0), sinceTick = 1) { view ->
                visitedRows += view.count
            }
        assertEquals(1, visited)
        assertEquals(16, visitedRows)
        // Other column untouched.
        assertEquals(0, table.changedChunkCount(intArrayOf(2), sinceTick = 1))
    }

    @Test
    public fun compactAndSortAreDeterministic() {
        val random = Pcg32(9)

        fun build(): ColumnarTable {
            val t = table(capacity = 8)
            val r = Pcg32(9)
            repeat(50) {
                val id = t.addRow(tick = 0)
                t.setFloat(id, 0, r.nextFloat() * 100f, tick = 0)
                t.setInt(id, 2, it, tick = 0)
            }
            // Punch holes.
            for (id in listOf(3, 7, 8, 20, 21, 49)) t.removeRow(id)
            return t
        }
        val a = build()
        val b = build()
        assertEquals(a.fingerprint(), b.fingerprint(), "same history, same fingerprint")
        a.compact()
        assertEquals(44, a.rowCount)
        assertEquals(6, a.chunkCount)
        assertTrue(a.stats().occupancy > 0.9)
        // Values survive compaction.
        for (id in a.rowIds()) {
            assertEquals(id, a.getInt(id, 2))
        }
        a.sortByFloatColumn(0)
        val sorted = a.rowIds().map { a.getFloat(it, 0) }
        assertEquals(sorted.sorted(), sorted)
        // Sorting is a pure reorder: fingerprint of multiset preserved via ids.
        assertEquals(44, a.rowIds().distinct().size)
        assertTrue(random.nextFloat() >= 0f)
    }

    @Test
    public fun capacityForBytesAndStats() {
        val defs =
            listOf(
                ColumnDef("a", ColumnKind.FLOAT),
                ColumnDef("b", ColumnKind.FLOAT),
                ColumnDef("c", ColumnKind.INT),
                ColumnDef("d", ColumnKind.INT),
            )
        assertEquals(1024, ColumnarTable.capacityForBytes(defs, 16 * 1024))
        val table = table(capacity = 10)
        repeat(25) { table.addRow() }
        val stats = table.stats()
        assertEquals(25, stats.rows)
        assertEquals(3, stats.chunks)
        assertEquals(5, stats.wastedSlots)
        assertEquals(13, stats.bytesPerRow)
    }

    @Test
    public fun plannerMatchesCachesAndOrders() {
        val catalog = ArchetypeCatalog()
        // bits: 0=Position 1=Velocity 2=Health 3=Renderable
        catalog.upsert(ArchetypeInfo(0, 0b0011, entityCount = 1000, chunkCount = 1))
        catalog.upsert(ArchetypeInfo(1, 0b0111, entityCount = 500, chunkCount = 1))
        catalog.upsert(ArchetypeInfo(2, 0b1001, entityCount = 2000, chunkCount = 2))
        catalog.upsert(ArchetypeInfo(3, 0b0100, entityCount = 50, chunkCount = 1))
        val planner = QueryPlanner(catalog)
        val query = PlannedQuery(requiredMask = 0b0001, excludedMask = 0b1000)
        val plan = planner.plan(query)
        assertEquals(listOf(0, 1), plan.steps.map { it.archetypeId })
        assertEquals(1500, plan.estimatedRows)
        val again = planner.plan(query)
        assertEquals(1L, planner.cacheHits)
        assertEquals(plan.steps, again.steps)
        // Structural change invalidates.
        catalog.upsert(ArchetypeInfo(4, 0b0001, entityCount = 10, chunkCount = 1))
        val rebuilt = planner.plan(query)
        assertEquals(listOf(0, 1, 4), rebuilt.steps.map { it.archetypeId })
        // Cheapest-first ordering.
        val cheap = QueryPlanner(catalog, QueryPlanner.Order.CHEAPEST_FIRST)
        val cheapPlan = cheap.plan(PlannedQuery(requiredMask = 0b0001))
        assertEquals(cheapPlan.steps.map { it.estimatedRows }.sorted(), cheapPlan.steps.map { it.estimatedRows })
        // Selectivity estimate.
        val frequency = catalog.componentFrequency(0)
        assertTrue(frequency > 0.95)
        assertTrue(planner.estimateSelectivity(0b0100) < 0.2)
        assertTrue(plan.explain().contains("archetype 0"))
    }

    @Test
    public fun partitionCoversRowsInOrderForAnyWorkerCount() {
        val catalog = ArchetypeCatalog()
        catalog.upsert(ArchetypeInfo(0, 0b1, entityCount = 100, chunkCount = 4))
        catalog.upsert(ArchetypeInfo(1, 0b1, entityCount = 37, chunkCount = 2))
        val planner = QueryPlanner(catalog)
        val plan = planner.plan(PlannedQuery(requiredMask = 0b1))
        val chunkRows =
            mapOf(
                (0 to 0) to 25,
                (0 to 1) to 25,
                (0 to 2) to 25,
                (0 to 3) to 25,
                (1 to 0) to 25,
                (1 to 1) to 12,
            )
        for (workers in listOf(1, 2, 3, 4, 8)) {
            val buckets =
                plan.partition(workers) { archetype, chunk ->
                    chunkRows.getValue(archetype to chunk)
                }
            assertEquals(workers, buckets.size)
            val flattened = buckets.flatten()
            assertEquals(137, flattened.sumOf { it.rows }, "workers=$workers")
            // Concatenated ranges are in plan order and gap-free per chunk.
            var lastKey = -1L
            for (range in flattened) {
                val key = range.archetypeId * 1_000_000L + range.chunkIndex * 1_000L + range.rowStart
                assertTrue(key > lastKey, "ranges out of order at workers=$workers")
                lastKey = key
            }
            // Balance: no bucket exceeds ceil + one chunk remainder.
            val sizes = buckets.map { bucket -> bucket.sumOf { it.rows } }
            assertTrue(sizes.max() - sizes.min() <= 25, "imbalance $sizes workers=$workers")
        }
    }

    @Test
    public fun chunkWorkPlannerPrunesUnchangedChunks() {
        val tableA = table(capacity = 16)
        tableA.addRows(64, tick = 1) { _, _, _ -> }
        val tableB = table(capacity = 16)
        tableB.addRows(32, tick = 1) { _, _, _ -> }
        // Touch one chunk of A at tick 10.
        tableA.setFloat(tableA.rowIds()[20], 0, 1f, tick = 10)
        val catalog = ArchetypeCatalog()
        catalog.upsert(ArchetypeInfo(0, 0b1, entityCount = 64, chunkCount = 4))
        catalog.upsert(ArchetypeInfo(1, 0b1, entityCount = 32, chunkCount = 2))
        val planner = QueryPlanner(catalog)
        val tables = mapOf(0 to tableA, 1 to tableB)
        val all = planner.plan(PlannedQuery(requiredMask = 0b1))
        assertEquals(96, ChunkWorkPlanner.visitedRows(all, tables))
        val changed =
            planner.plan(
                PlannedQuery(requiredMask = 0b1, changedMask = 0b1, changedSinceTick = 5),
            )
        val changedColumns = mapOf(0 to intArrayOf(0), 1 to intArrayOf(0))
        assertEquals(16, ChunkWorkPlanner.visitedRows(changed, tables, changedColumns))
    }

    @Test
    public fun deterministicReduceRangesAndKahan() {
        for (workers in listOf(1, 2, 3, 7, 16)) {
            val ranges = DeterministicReduce.ranges(1000, workers)
            assertEquals(1000, ranges.sumOf { if (it.isEmpty()) 0 else it.last - it.first + 1 })
            assertEquals(0, ranges.first().first)
        }
        // Kahan recovers the small terms a naive sum loses.
        val values = DoubleArray(10001) { if (it == 0) 1e16 else 1.0 }
        val naive = values.sum()
        val kahan = DeterministicReduce.kahanSum(values.size) { values[it] }
        assertEquals(1e16 + 10000.0, kahan, 1.0)
        assertTrue(abs(naive - (1e16 + 10000.0)) > abs(kahan - (1e16 + 10000.0)))
        val partitioned = DeterministicReduce.sum(1000, workers = 4) { it.toDouble() }
        assertEquals((0 until 1000).sum().toDouble(), partitioned, 1e-9)
    }

    private fun abs(value: Double): Double = kotlin.math.abs(value)
}

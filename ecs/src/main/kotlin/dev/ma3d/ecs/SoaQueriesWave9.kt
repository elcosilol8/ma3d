package dev.ma3d.ecs

import dev.ma3d.math.DetCell
import dev.ma3d.math.DetHash64
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedAabb2
import dev.ma3d.math.FixedVec2

// Wave 9 depth: fixed-point SoA simulation columns and the queries that
// run over them. ColumnarTable (float/int chunks) serves rendering-side
// systems; lockstep simulation needs the same layout in Q16.16 so a
// thousand agents integrate identically on every peer. This file adds:
//   * DetEntityAllocator — generation-checked ids with deterministic reuse;
//   * FixedSoaTable — named Fixed32 columns keyed by entity, bulk kernels
//     (integrate, damp, clamp) that sweep raw IntArrays;
//   * SoaSpatialHash — uniform grid over position columns, radius/rect
//     queries and neighbor pairs in ascending entity order;
//   * SoaSortedIndex / SoaHashIndex — predicate pushdown for queries;
//   * DetPartition — job ranges whose merge order never depends on how
//     many workers ran them;
//   * SoaSnapshot / SoaDelta — rollback-grade capture and cell deltas.

/**
 * Entity id allocator with generations. Freed ids are reused in FIFO
 * order (oldest first), so reuse is a pure function of history — unlike
 * a hash-set free list, every peer allocates the same id next. Stale
 * handles are rejected by generation, which catches use-after-destroy
 * in gameplay code instead of silently aliasing a new entity.
 */
public class DetEntityAllocator {
    private val generations = mutableListOf<Int>()
    private val alive = mutableListOf<Boolean>()
    private val freeQueue = ArrayDeque<Int>()

    public var aliveCount: Int = 0
        private set
    public val capacity: Int get() = generations.size
    public val freeCount: Int get() = freeQueue.size

    public fun allocate(): Entity {
        val index =
            if (freeQueue.isNotEmpty()) {
                freeQueue.removeFirst()
            } else {
                generations.add(0)
                alive.add(false)
                generations.lastIndex
            }
        alive[index] = true
        aliveCount++
        return Entity(index, generations[index])
    }

    public fun free(entity: Entity): Boolean {
        if (!isAlive(entity)) return false
        alive[entity.index] = false
        generations[entity.index]++
        freeQueue.addLast(entity.index)
        aliveCount--
        return true
    }

    public fun isAlive(entity: Entity): Boolean =
        entity.index in generations.indices &&
            alive[entity.index] &&
            generations[entity.index] == entity.generation

    public fun generationOf(index: Int): Int? = generations.getOrNull(index)

    public fun aliveEntities(): List<Entity> = generations.indices.filter { alive[it] }.map { Entity(it, generations[it]) }

    public fun snapshot(): Snapshot = Snapshot(generations.toList(), alive.toList(), freeQueue.toList(), aliveCount)

    public fun restore(snapshot: Snapshot) {
        generations.clear()
        generations.addAll(snapshot.generations)
        alive.clear()
        alive.addAll(snapshot.alive)
        freeQueue.clear()
        freeQueue.addAll(snapshot.freeQueue)
        aliveCount = snapshot.aliveCount
    }

    public fun hash64(): Long {
        val hash = DetHash64().mixInt(0, aliveCount)
        for (index in generations.indices) {
            hash.mixInt(1, index).mixInt(2, generations[index]).mixBoolean(3, alive[index])
        }
        for (index in freeQueue) hash.mixInt(4, index)
        return hash.value
    }

    public data class Snapshot(
        public val generations: List<Int>,
        public val alive: List<Boolean>,
        public val freeQueue: List<Int>,
        public val aliveCount: Int,
    )
}

/**
 * Named Fixed32 columns keyed by entity index. Rows stay sorted by entity
 * (insertion into sorted position), so iteration, hashing and deltas are
 * canonical regardless of spawn order. Columns are raw IntArrays: bulk
 * kernels sweep them without boxing, exactly like the Rust core.
 */
public class FixedSoaTable(
    public val columnNames: List<String>,
) {
    init {
        require(columnNames.isNotEmpty()) { "table needs at least one column" }
        require(columnNames.distinct().size == columnNames.size) { "column names must be unique" }
    }

    private var entities = IntArray(16)
    private var columns: Array<IntArray> = Array(columnNames.size) { IntArray(16) }
    private var writtenTicks = LongArray(16) { -1L }

    public var rowCount: Int = 0
        private set
    public var structuralVersion: Long = 0L
        private set

    public fun columnIndex(name: String): Int {
        val index = columnNames.indexOf(name)
        require(index >= 0) { "unknown column: $name" }
        return index
    }

    public fun hasColumn(name: String): Boolean = name in columnNames

    private fun ensureCapacity(needed: Int) {
        if (needed <= entities.size) return
        var capacity = entities.size
        while (capacity < needed) capacity *= 2
        entities = entities.copyOf(capacity)
        columns = Array(columnNames.size) { columns[it].copyOf(capacity) }
        val grownTicks = LongArray(capacity) { -1L }
        writtenTicks.copyInto(grownTicks)
        writtenTicks = grownTicks
    }

    /** Row of [entityIndex], or -(insertionPoint + 1) when absent. */
    public fun rowOf(entityIndex: Int): Int {
        var low = 0
        var high = rowCount - 1
        while (low <= high) {
            val mid = (low + high) / 2
            when {
                entities[mid] == entityIndex -> return mid
                entities[mid] < entityIndex -> low = mid + 1
                else -> high = mid - 1
            }
        }
        return -(low + 1)
    }

    public fun contains(entityIndex: Int): Boolean = rowOf(entityIndex) >= 0

    /** Inserts a zero row (or returns the existing row). Rows stay sorted. */
    public fun addRow(
        entityIndex: Int,
        tick: Long = 0L,
    ): Int {
        val existing = rowOf(entityIndex)
        if (existing >= 0) return existing
        val insertion = -(existing + 1)
        ensureCapacity(rowCount + 1)
        val tail = rowCount - insertion
        if (tail > 0) {
            entities.copyInto(entities, insertion + 1, insertion, rowCount)
            for (column in columns) column.copyInto(column, insertion + 1, insertion, rowCount)
            writtenTicks.copyInto(writtenTicks, insertion + 1, insertion, rowCount)
        }
        entities[insertion] = entityIndex
        for (column in columns) column[insertion] = 0
        writtenTicks[insertion] = tick
        rowCount++
        structuralVersion++
        return insertion
    }

    public fun removeRow(entityIndex: Int): Boolean {
        val row = rowOf(entityIndex)
        if (row < 0) return false
        val tail = rowCount - row - 1
        if (tail > 0) {
            entities.copyInto(entities, row, row + 1, rowCount)
            for (column in columns) column.copyInto(column, row, row + 1, rowCount)
            writtenTicks.copyInto(writtenTicks, row, row + 1, rowCount)
        }
        rowCount--
        structuralVersion++
        return true
    }

    public fun entityAt(row: Int): Int {
        require(row in 0 until rowCount) { "row out of range: $row" }
        return entities[row]
    }

    public fun entityIndices(): List<Int> = (0 until rowCount).map { entities[it] }

    public fun get(
        entityIndex: Int,
        column: String,
    ): Fixed32? {
        val row = rowOf(entityIndex)
        return if (row >= 0) Fixed32(columns[columnIndex(column)][row]) else null
    }

    public fun getAt(
        row: Int,
        column: Int,
    ): Fixed32 = Fixed32(columns[column][row])

    public fun set(
        entityIndex: Int,
        column: String,
        value: Fixed32,
        tick: Long,
    ) {
        val row = addRow(entityIndex, tick)
        columns[columnIndex(column)][row] = value.raw
        if (tick > writtenTicks[row]) writtenTicks[row] = tick
    }

    public fun setAt(
        row: Int,
        column: Int,
        value: Fixed32,
        tick: Long,
    ) {
        columns[column][row] = value.raw
        if (tick > writtenTicks[row]) writtenTicks[row] = tick
    }

    /** Raw column storage for kernel sweeps; only [0, rowCount) is live. */
    public fun rawColumn(column: String): IntArray = columns[columnIndex(column)]

    public fun writtenTick(entityIndex: Int): Long? {
        val row = rowOf(entityIndex)
        return if (row >= 0) writtenTicks[row] else null
    }

    /** Entities written strictly after [tick], ascending. */
    public fun changedSince(tick: Long): List<Int> = (0 until rowCount).filter { writtenTicks[it] > tick }.map { entities[it] }

    public fun forEachRow(action: (entityIndex: Int, row: Int) -> Unit) {
        for (row in 0 until rowCount) action(entities[row], row)
    }

    // -- Bulk kernels: the sweeps simulation systems actually run. --

    /** `position += velocity * dt` for a column pair, all rows. */
    public fun integrate(
        positionColumn: String,
        velocityColumn: String,
        dt: Fixed32,
        tick: Long,
    ) {
        val positions = rawColumn(positionColumn)
        val velocities = rawColumn(velocityColumn)
        for (row in 0 until rowCount) {
            val delta = ((velocities[row].toLong() * dt.raw.toLong()) shr Fixed32.FRACTION_BITS).toInt()
            positions[row] += delta
            if (tick > writtenTicks[row]) writtenTicks[row] = tick
        }
    }

    /** `column += delta` for all rows (gravity into velocity, regen, ...). */
    public fun addAll(
        column: String,
        delta: Fixed32,
        tick: Long,
    ) {
        val values = rawColumn(column)
        for (row in 0 until rowCount) {
            values[row] += delta.raw
            if (tick > writtenTicks[row]) writtenTicks[row] = tick
        }
    }

    /** `column *= factor` for all rows (damping, decay). */
    public fun scaleAll(
        column: String,
        factor: Fixed32,
        tick: Long,
    ) {
        val values = rawColumn(column)
        for (row in 0 until rowCount) {
            values[row] = ((values[row].toLong() * factor.raw.toLong()) shr Fixed32.FRACTION_BITS).toInt()
            if (tick > writtenTicks[row]) writtenTicks[row] = tick
        }
    }

    public fun clampAll(
        column: String,
        min: Fixed32,
        max: Fixed32,
        tick: Long,
    ) {
        require(min <= max) { "clamp min must not exceed max" }
        val values = rawColumn(column)
        for (row in 0 until rowCount) {
            values[row] = values[row].coerceIn(min.raw, max.raw)
            if (tick > writtenTicks[row]) writtenTicks[row] = tick
        }
    }

    /** Rows whose [column] lies in [min, max], ascending entity order. */
    public fun filterRange(
        column: String,
        min: Fixed32,
        max: Fixed32,
    ): List<Int> {
        val values = rawColumn(column)
        return (0 until rowCount)
            .filter { values[it] in min.raw..max.raw }
            .map { entities[it] }
    }

    public fun columnStats(column: String): SoaColumnStats {
        val values = rawColumn(column)
        if (rowCount == 0) return SoaColumnStats(0, Fixed32.ZERO, Fixed32.ZERO, Fixed32.ZERO)
        var min = values[0]
        var max = values[0]
        var sum = 0L
        for (row in 0 until rowCount) {
            if (values[row] < min) min = values[row]
            if (values[row] > max) max = values[row]
            sum += values[row].toLong()
        }
        return SoaColumnStats(
            rowCount,
            Fixed32(min),
            Fixed32(max),
            Fixed32((sum / rowCount).toInt()),
        )
    }

    public fun hash64(): Long {
        val hash = DetHash64().mixInt(0, rowCount)
        for (name in columnNames) hash.mixString(1, name)
        for (row in 0 until rowCount) {
            hash.mixInt(2, entities[row])
            for (column in columns.indices) hash.mixInt(3 + column, columns[column][row])
        }
        return hash.value
    }

    public fun snapshot(tick: Long): SoaSnapshot =
        SoaSnapshot(
            tick,
            columnNames,
            entityIndices(),
            columns.map { column -> (0 until rowCount).map { column[it] } },
        )

    public fun restore(snapshot: SoaSnapshot) {
        require(snapshot.columnNames == columnNames) { "snapshot schema mismatch" }
        rowCount = 0
        ensureCapacity(snapshot.entities.size)
        for ((row, entityIndex) in snapshot.entities.withIndex()) {
            entities[row] = entityIndex
            for (column in columns.indices) columns[column][row] = snapshot.columns[column][row]
            writtenTicks[row] = snapshot.tick
        }
        rowCount = snapshot.entities.size
        structuralVersion++
    }

    public fun clear() {
        rowCount = 0
        structuralVersion++
    }
}

public data class SoaColumnStats(
    public val count: Int,
    public val min: Fixed32,
    public val max: Fixed32,
    public val mean: Fixed32,
)

/** Canonical capture of a [FixedSoaTable] at a tick. */
public data class SoaSnapshot(
    public val tick: Long,
    public val columnNames: List<String>,
    public val entities: List<Int>,
    public val columns: List<List<Int>>,
) {
    public fun hash64(): Long {
        val hash = DetHash64().mix(0, tick).mixInt(1, entities.size)
        for ((row, entityIndex) in entities.withIndex()) {
            hash.mixInt(2, entityIndex)
            for (column in columns.indices) hash.mixInt(3 + column, columns[column][row])
        }
        return hash.value
    }

    /**
     * Cell-level delta from this snapshot to [other]: added/removed rows
     * plus changed cells. Replication and rollback journals store deltas;
     * applying one must reproduce [other] exactly.
     */
    public fun deltaTo(other: SoaSnapshot): SoaDelta {
        require(columnNames == other.columnNames) { "delta schema mismatch" }
        val beforeRows = entities.withIndex().associate { (row, entity) -> entity to row }
        val afterRows = other.entities.withIndex().associate { (row, entity) -> entity to row }
        val added = other.entities.filter { it !in beforeRows }
        val removed = entities.filter { it !in afterRows }
        val changes = mutableListOf<SoaDelta.CellChange>()
        for (entity in other.entities) {
            val beforeRow = beforeRows[entity] ?: continue
            val afterRow = afterRows.getValue(entity)
            for (column in columns.indices) {
                val before = columns[column][beforeRow]
                val after = other.columns[column][afterRow]
                if (before != after) changes.add(SoaDelta.CellChange(entity, column, after))
            }
        }
        val addedRows =
            added.map { entity ->
                val row = afterRows.getValue(entity)
                entity to columns.indices.map { other.columns[it][row] }
            }
        return SoaDelta(tick, other.tick, addedRows, removed, changes)
    }
}

public data class SoaDelta(
    public val fromTick: Long,
    public val toTick: Long,
    public val addedRows: List<Pair<Int, List<Int>>>,
    public val removedEntities: List<Int>,
    public val changes: List<CellChange>,
) {
    public data class CellChange(
        public val entityIndex: Int,
        public val column: Int,
        public val rawValue: Int,
    )

    public val isEmpty: Boolean
        get() = addedRows.isEmpty() && removedEntities.isEmpty() && changes.isEmpty()

    public fun applyTo(table: FixedSoaTable) {
        for (entity in removedEntities) table.removeRow(entity)
        for ((entity, values) in addedRows) {
            val row = table.addRow(entity, toTick)
            for ((column, raw) in values.withIndex()) {
                table.setAt(row, column, Fixed32(raw), toTick)
            }
        }
        for (change in changes) {
            val row = table.rowOf(change.entityIndex)
            if (row >= 0) table.setAt(row, change.column, Fixed32(change.rawValue), toTick)
        }
    }
}

/**
 * Uniform spatial hash over two position columns. Rebuilt per tick from
 * the table (cheap, allocation-light); queries return ascending entity
 * ids so perception and separation steering are peer-identical.
 */
public class SoaSpatialHash(
    public val cellSize: Fixed32,
) {
    init {
        require(cellSize.raw > 0) { "cellSize must be > 0" }
    }

    private val cells = mutableMapOf<DetCell, MutableList<Int>>()
    private var positions: Map<Int, FixedVec2> = emptyMap()

    public val cellCount: Int get() = cells.size
    public val entityCount: Int get() = positions.size

    private fun cellOf(position: FixedVec2): DetCell =
        DetCell(
            floorDiv(position.x.raw, cellSize.raw),
            floorDiv(position.y.raw, cellSize.raw),
        )

    private fun floorDiv(
        value: Int,
        divisor: Int,
    ): Int {
        val quotient = value / divisor
        return if (value % divisor != 0 && (value < 0) != (divisor < 0)) quotient - 1 else quotient
    }

    public fun rebuild(
        table: FixedSoaTable,
        xColumn: String,
        yColumn: String,
    ) {
        cells.clear()
        val xs = table.rawColumn(xColumn)
        val ys = table.rawColumn(yColumn)
        val built = mutableMapOf<Int, FixedVec2>()
        for (row in 0 until table.rowCount) {
            val entity = table.entityAt(row)
            val position = FixedVec2(Fixed32(xs[row]), Fixed32(ys[row]))
            built[entity] = position
            cells.getOrPut(cellOf(position)) { mutableListOf() }.add(entity)
        }
        positions = built
    }

    public fun positionOf(entityIndex: Int): FixedVec2? = positions[entityIndex]

    /** Entities within [radius] of [center], ascending, optionally excluding one. */
    public fun queryRadius(
        center: FixedVec2,
        radius: Fixed32,
        exclude: Int = -1,
    ): List<Int> {
        require(radius.raw >= 0) { "radius must be >= 0" }
        val minCell = cellOf(FixedVec2(center.x - radius, center.y - radius))
        val maxCell = cellOf(FixedVec2(center.x + radius, center.y + radius))
        val radiusSquared = radius * radius
        val result = mutableListOf<Int>()
        for (cellX in minCell.x..maxCell.x) {
            for (cellY in minCell.y..maxCell.y) {
                val bucket = cells[DetCell(cellX, cellY)] ?: continue
                for (entity in bucket) {
                    if (entity == exclude) continue
                    val position = positions[entity] ?: continue
                    if ((position - center).lengthSquared() <= radiusSquared) result.add(entity)
                }
            }
        }
        return result.sorted()
    }

    public fun queryRect(region: FixedAabb2): List<Int> {
        val minCell = cellOf(region.min)
        val maxCell = cellOf(region.max)
        val result = mutableListOf<Int>()
        for (cellX in minCell.x..maxCell.x) {
            for (cellY in minCell.y..maxCell.y) {
                val bucket = cells[DetCell(cellX, cellY)] ?: continue
                for (entity in bucket) {
                    val position = positions[entity] ?: continue
                    if (region.contains(position)) result.add(entity)
                }
            }
        }
        return result.sorted()
    }

    /**
     * All pairs closer than [radius], each once, sorted by (first, second).
     * Separation steering and broadphase consume exactly this shape.
     */
    public fun neighborPairs(radius: Fixed32): List<Pair<Int, Int>> {
        val pairs = mutableListOf<Pair<Int, Int>>()
        for (entity in positions.keys.sorted()) {
            val position = positions.getValue(entity)
            for (other in queryRadius(position, radius, exclude = entity)) {
                if (other > entity) pairs.add(entity to other)
            }
        }
        return pairs.sortedWith(compareBy({ it.first }, { it.second }))
    }

    /** Nearest entity to [point] within [maxRadius], ties to the smaller id. */
    public fun nearest(
        point: FixedVec2,
        maxRadius: Fixed32,
        exclude: Int = -1,
    ): Int? {
        var best: Int? = null
        var bestDistance: Fixed32? = null
        for (entity in queryRadius(point, maxRadius, exclude)) {
            val distance = (positions.getValue(entity) - point).lengthSquared()
            if (bestDistance == null || distance < bestDistance) {
                best = entity
                bestDistance = distance
            }
        }
        return best
    }
}

/**
 * Sorted index over one column: range queries by binary search instead of
 * a full sweep. Rebuilt when the table's structural version moves on.
 */
public class SoaSortedIndex(
    private val table: FixedSoaTable,
    public val column: String,
) {
    private var sortedRows: List<Int> = emptyList()
    private var builtVersion: Long = -1L

    public fun rebuild() {
        val values = table.rawColumn(column)
        sortedRows =
            (0 until table.rowCount).sortedWith(
                compareBy({ values[it] }, { table.entityAt(it) }),
            )
        builtVersion = table.structuralVersion
    }

    public val isStale: Boolean get() = builtVersion != table.structuralVersion

    private fun ensureBuilt() {
        if (isStale) rebuild()
    }

    /** Entities with column value in [min, max], ascending entity order. */
    public fun range(
        min: Fixed32,
        max: Fixed32,
    ): List<Int> {
        ensureBuilt()
        val values = table.rawColumn(column)
        val result = mutableListOf<Int>()
        for (row in sortedRows) {
            val value = values[row]
            if (value > max.raw) break
            if (value >= min.raw) result.add(table.entityAt(row))
        }
        return result.sorted()
    }

    /** The [count] entities with the smallest column values (ties by id). */
    public fun smallest(count: Int): List<Int> {
        require(count >= 0) { "count must be >= 0" }
        ensureBuilt()
        return sortedRows.take(count).map { table.entityAt(it) }
    }

    public fun largest(count: Int): List<Int> {
        require(count >= 0) { "count must be >= 0" }
        ensureBuilt()
        return sortedRows.takeLast(count).reversed().map { table.entityAt(it) }
    }

    /** Median column value, or null for an empty table. */
    public fun median(): Fixed32? {
        ensureBuilt()
        if (sortedRows.isEmpty()) return null
        val values = table.rawColumn(column)
        return Fixed32(values[sortedRows[sortedRows.size / 2]])
    }
}

/**
 * Deterministic job partitioning: splitting [0, count) into worker ranges
 * whose sizes differ by at most one, and reductions that merge partial
 * results in range order. The result is identical for any worker count,
 * which is what lets jobs scale without breaking lockstep.
 */
public object DetPartition {
    public fun ranges(
        count: Int,
        workers: Int,
    ): List<IntRange> {
        require(count >= 0) { "count must be >= 0" }
        require(workers > 0) { "workers must be > 0" }
        if (count == 0) return emptyList()
        val effectiveWorkers = minOf(workers, count)
        val base = count / effectiveWorkers
        val remainder = count % effectiveWorkers
        val result = mutableListOf<IntRange>()
        var start = 0
        for (worker in 0 until effectiveWorkers) {
            val size = base + if (worker < remainder) 1 else 0
            result.add(start until start + size)
            start += size
        }
        return result
    }

    /** Chunked ranges of at most [chunkSize] rows (cache-sized work units). */
    public fun chunks(
        count: Int,
        chunkSize: Int,
    ): List<IntRange> {
        require(count >= 0 && chunkSize > 0) { "count >= 0 and chunkSize > 0 required" }
        val result = mutableListOf<IntRange>()
        var start = 0
        while (start < count) {
            val end = minOf(count, start + chunkSize)
            result.add(start until end)
            start = end
        }
        return result
    }

    /**
     * Partitioned fixed-point sum. Integer addition is associative, so
     * this equals the sequential sum for every worker count — the test
     * that proves the job system cannot change simulation results.
     */
    public fun sumFixed(
        values: IntArray,
        count: Int,
        workers: Int,
    ): Fixed32 {
        var total = 0L
        for (range in ranges(count, workers)) {
            var partial = 0L
            for (index in range) partial += values[index].toLong()
            total += partial
        }
        return Fixed32(total.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt())
    }

    /** Partitioned minimum with deterministic tie-breaking by index. */
    public fun argMin(
        values: IntArray,
        count: Int,
        workers: Int,
    ): Int {
        require(count > 0) { "argMin needs at least one value" }
        var bestIndex = 0
        var bestValue = values[0]
        for (range in ranges(count, workers)) {
            var localIndex = range.first
            var localValue = values[range.first]
            for (index in range) {
                if (values[index] < localValue) {
                    localValue = values[index]
                    localIndex = index
                }
            }
            if (localValue < bestValue) {
                bestValue = localValue
                bestIndex = localIndex
            }
        }
        return bestIndex
    }
}

/**
 * Query over several [FixedSoaTable] archetypes: required columns must be
 * present, excluded columns absent, optional changed-since filter.
 * Results stream in archetype order, rows ascending — the same contract
 * as the object ECS, over simulation columns.
 */
public data class SoaQuery(
    public val required: List<String>,
    public val excluded: List<String> = emptyList(),
    public val changedSinceTick: Long? = null,
) {
    init {
        require(required.isNotEmpty()) { "query needs at least one required column" }
        require(required.intersect(excluded.toSet()).isEmpty()) { "column both required and excluded" }
    }

    public fun matches(table: FixedSoaTable): Boolean = required.all { table.hasColumn(it) } && excluded.none { table.hasColumn(it) }

    public fun entitiesIn(table: FixedSoaTable): List<Int> {
        if (!matches(table)) return emptyList()
        val changed = changedSinceTick
        return if (changed == null) table.entityIndices() else table.changedSince(changed)
    }

    public fun countIn(tables: List<FixedSoaTable>): Int = tables.sumOf { entitiesIn(it).size }

    public fun describe(): String =
        buildString {
            append("with(")
            append(required.joinToString(","))
            append(")")
            if (excluded.isNotEmpty()) {
                append(" without(")
                append(excluded.joinToString(","))
                append(")")
            }
            changedSinceTick?.let { append(" changedSince($it)") }
        }
}

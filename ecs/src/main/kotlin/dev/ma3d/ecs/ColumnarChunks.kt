package dev.ma3d.ecs

// Columnar (structure-of-arrays) chunk storage: the perf core under the
// archetype world.
//
// ArchetypeWorld stores components as objects in rows; at flagship scale
// (tens of thousands of entities updated per tick) systems want typed
// primitive columns they can sweep without pointer chasing or boxing. A
// ColumnarTable is one archetype's worth of typed columns split into
// fixed-capacity chunks. Rows have stable ids; removal is swap-remove
// inside the chunk with an id->location index fixup, so iteration order is
// deterministic for a given operation history and identical on every peer.
//
// Each column in each chunk carries a version stamp (the tick of its last
// write). Change-filtered systems and replication skip whole chunks whose
// stamps predate their last run — the same trick Bevy/Unity DOTS use, here
// with explicit deterministic ticks instead of wall time.

/** Primitive column types supported by [ColumnarTable]. */
public enum class ColumnKind(
    public val bytesPerRow: Int,
) {
    FLOAT(4),
    DOUBLE(8),
    INT(4),
    LONG(8),
    BOOLEAN(1),
    BYTE(1),
}

/** One named, typed column of a [ColumnarTable]. */
public data class ColumnDef(
    public val name: String,
    public val kind: ColumnKind,
) {
    init {
        require(name.isNotBlank()) { "column name must not be blank" }
    }
}

/** Where a row currently lives: chunk index + row inside the chunk. */
public data class RowLocation(
    public val chunk: Int,
    public val row: Int,
)

/** Occupancy and memory accounting for a [ColumnarTable]. */
public data class ColumnarStats(
    public val rows: Int,
    public val chunks: Int,
    public val chunkCapacity: Int,
    public val wastedSlots: Int,
    public val columnBytes: Long,
    public val bytesPerRow: Int,
) {
    public val occupancy: Double
        get() = if (chunks == 0) 1.0 else rows.toDouble() / (chunks * chunkCapacity)
}

/**
 * Read/write view of one chunk handed to iteration callbacks. Arrays are
 * the live storage: writing through them is the fast path, and the caller
 * must then call [markWritten] so version stamps stay honest.
 */
public class ChunkView internal constructor(
    public val chunkIndex: Int,
    public val count: Int,
    public val entityIds: IntArray,
    private val columns: Array<Any>,
    private val defs: List<ColumnDef>,
    private val versions: LongArray,
) {
    public fun floats(column: Int): FloatArray {
        require(defs[column].kind == ColumnKind.FLOAT) { "column $column is not FLOAT" }
        return columns[column] as FloatArray
    }

    public fun doubles(column: Int): DoubleArray {
        require(defs[column].kind == ColumnKind.DOUBLE) { "column $column is not DOUBLE" }
        return columns[column] as DoubleArray
    }

    public fun ints(column: Int): IntArray {
        require(defs[column].kind == ColumnKind.INT) { "column $column is not INT" }
        return columns[column] as IntArray
    }

    public fun longs(column: Int): LongArray {
        require(defs[column].kind == ColumnKind.LONG) { "column $column is not LONG" }
        return columns[column] as LongArray
    }

    public fun booleans(column: Int): BooleanArray {
        require(defs[column].kind == ColumnKind.BOOLEAN) { "column $column is not BOOLEAN" }
        return columns[column] as BooleanArray
    }

    public fun bytes(column: Int): ByteArray {
        require(defs[column].kind == ColumnKind.BYTE) { "column $column is not BYTE" }
        return columns[column] as ByteArray
    }

    /** Tick of the last write to [column] in this chunk (-1 = never). */
    public fun columnVersion(column: Int): Long = versions[column]

    public fun markWritten(
        column: Int,
        tick: Long,
    ) {
        if (tick > versions[column]) versions[column] = tick
    }

    public fun markAllWritten(tick: Long) {
        for (column in versions.indices) markWritten(column, tick)
    }
}

/**
 * One archetype's typed columns in fixed-capacity chunks.
 *
 * Row ids are allocated monotonically and never reused within the table's
 * lifetime, which keeps replication ids and rollback references stable.
 * Iteration visits chunks in index order and rows in storage order:
 * deterministic for a given history of adds/removes.
 */
public class ColumnarTable(
    public val defs: List<ColumnDef>,
    public val chunkCapacity: Int = DEFAULT_CHUNK_CAPACITY,
) {
    init {
        require(defs.isNotEmpty()) { "table needs at least one column" }
        require(defs.map { it.name }.distinct().size == defs.size) { "column names must be unique" }
        require(chunkCapacity >= 1) { "chunkCapacity must be positive" }
    }

    private class Chunk(
        capacity: Int,
        defs: List<ColumnDef>,
    ) {
        var count: Int = 0
        val entityIds: IntArray = IntArray(capacity)
        val columns: Array<Any> =
            Array(defs.size) { column ->
                when (defs[column].kind) {
                    ColumnKind.FLOAT -> FloatArray(capacity)
                    ColumnKind.DOUBLE -> DoubleArray(capacity)
                    ColumnKind.INT -> IntArray(capacity)
                    ColumnKind.LONG -> LongArray(capacity)
                    ColumnKind.BOOLEAN -> BooleanArray(capacity)
                    ColumnKind.BYTE -> ByteArray(capacity)
                }
            }
        val versions: LongArray = LongArray(defs.size) { -1L }
    }

    private val chunks: MutableList<Chunk> = mutableListOf()
    private var locationChunk: IntArray = IntArray(64) { -1 }
    private var locationRow: IntArray = IntArray(64) { -1 }
    private var nextId: Int = 0

    public var rowCount: Int = 0
        private set

    /** Bumped on every structural change (add/remove/compact/sort). */
    public var structuralVersion: Long = 0L
        private set

    public val chunkCount: Int get() = chunks.size
    public val columnCount: Int get() = defs.size
    public val bytesPerRow: Int get() = defs.sumOf { it.kind.bytesPerRow }

    public fun columnIndex(name: String): Int {
        val index = defs.indexOfFirst { it.name == name }
        require(index >= 0) { "unknown column: $name" }
        return index
    }

    private fun ensureLocationCapacity(id: Int) {
        if (id >= locationChunk.size) {
            val grown = maxOf(id + 1, locationChunk.size * 2)
            locationChunk = locationChunk.copyOf(grown).also { it.fill(-1, locationChunk.size) }
            locationRow = locationRow.copyOf(grown).also { it.fill(-1, locationRow.size) }
        }
    }

    /** Appends a zero-initialised row; returns its stable id. */
    public fun addRow(tick: Long = 0L): Int {
        val chunkIndex =
            chunks
                .indexOfFirst { it.count < chunkCapacity }
                .let { if (it >= 0) it else chunks.size }
        if (chunkIndex == chunks.size) {
            chunks.add(Chunk(chunkCapacity, defs))
        }
        val chunk = chunks[chunkIndex]
        val row = chunk.count++
        val id = nextId++
        ensureLocationCapacity(id)
        locationChunk[id] = chunkIndex
        locationRow[id] = row
        chunk.entityIds[row] = id
        zeroRow(chunk, row)
        for (column in defs.indices) {
            if (tick > chunk.versions[column]) chunk.versions[column] = tick
        }
        rowCount++
        structuralVersion++
        return id
    }

    /** Adds [count] rows, invoking [initialise] with (id, chunk view, row). */
    public fun addRows(
        count: Int,
        tick: Long = 0L,
        initialise: (Int, ChunkView, Int) -> Unit,
    ): IntArray {
        require(count >= 0) { "count must be >= 0" }
        val ids = IntArray(count) { addRow(tick) }
        for (id in ids) {
            val location = locationOf(id)!!
            initialise(id, chunkView(location.chunk), location.row)
        }
        return ids
    }

    private fun zeroRow(
        chunk: Chunk,
        row: Int,
    ) {
        for (column in defs.indices) {
            when (val storage = chunk.columns[column]) {
                is FloatArray -> storage[row] = 0f
                is DoubleArray -> storage[row] = 0.0
                is IntArray -> storage[row] = 0
                is LongArray -> storage[row] = 0L
                is BooleanArray -> storage[row] = false
                is ByteArray -> storage[row] = 0
            }
        }
    }

    public fun contains(id: Int): Boolean = id in 0 until nextId && locationChunk[id] >= 0

    public fun locationOf(id: Int): RowLocation? = if (contains(id)) RowLocation(locationChunk[id], locationRow[id]) else null

    /**
     * Removes a row by swapping the chunk's last row into its slot. The
     * moved row keeps its id; only its location changes. Returns false when
     * the id is unknown.
     */
    public fun removeRow(id: Int): Boolean {
        if (!contains(id)) return false
        val chunkIndex = locationChunk[id]
        val row = locationRow[id]
        val chunk = chunks[chunkIndex]
        val last = chunk.count - 1
        if (row != last) {
            copyRow(chunk, last, chunk, row)
            val movedId = chunk.entityIds[last]
            chunk.entityIds[row] = movedId
            locationRow[movedId] = row
        }
        chunk.count--
        locationChunk[id] = -1
        locationRow[id] = -1
        rowCount--
        structuralVersion++
        return true
    }

    private fun copyRow(
        from: Chunk,
        fromRow: Int,
        to: Chunk,
        toRow: Int,
    ) {
        for (column in defs.indices) {
            when (val source = from.columns[column]) {
                is FloatArray -> (to.columns[column] as FloatArray)[toRow] = source[fromRow]
                is DoubleArray -> (to.columns[column] as DoubleArray)[toRow] = source[fromRow]
                is IntArray -> (to.columns[column] as IntArray)[toRow] = source[fromRow]
                is LongArray -> (to.columns[column] as LongArray)[toRow] = source[fromRow]
                is BooleanArray -> (to.columns[column] as BooleanArray)[toRow] = source[fromRow]
                is ByteArray -> (to.columns[column] as ByteArray)[toRow] = source[fromRow]
            }
        }
    }

    private fun chunkOf(id: Int): Chunk {
        require(contains(id)) { "unknown row id: $id" }
        return chunks[locationChunk[id]]
    }

    public fun getFloat(
        id: Int,
        column: Int,
    ): Float = (chunkOf(id).columns[column] as FloatArray)[locationRow[id]]

    public fun setFloat(
        id: Int,
        column: Int,
        value: Float,
        tick: Long,
    ) {
        val chunk = chunkOf(id)
        (chunk.columns[column] as FloatArray)[locationRow[id]] = value
        if (tick > chunk.versions[column]) chunk.versions[column] = tick
    }

    public fun getDouble(
        id: Int,
        column: Int,
    ): Double = (chunkOf(id).columns[column] as DoubleArray)[locationRow[id]]

    public fun setDouble(
        id: Int,
        column: Int,
        value: Double,
        tick: Long,
    ) {
        val chunk = chunkOf(id)
        (chunk.columns[column] as DoubleArray)[locationRow[id]] = value
        if (tick > chunk.versions[column]) chunk.versions[column] = tick
    }

    public fun getInt(
        id: Int,
        column: Int,
    ): Int = (chunkOf(id).columns[column] as IntArray)[locationRow[id]]

    public fun setInt(
        id: Int,
        column: Int,
        value: Int,
        tick: Long,
    ) {
        val chunk = chunkOf(id)
        (chunk.columns[column] as IntArray)[locationRow[id]] = value
        if (tick > chunk.versions[column]) chunk.versions[column] = tick
    }

    public fun getLong(
        id: Int,
        column: Int,
    ): Long = (chunkOf(id).columns[column] as LongArray)[locationRow[id]]

    public fun setLong(
        id: Int,
        column: Int,
        value: Long,
        tick: Long,
    ) {
        val chunk = chunkOf(id)
        (chunk.columns[column] as LongArray)[locationRow[id]] = value
        if (tick > chunk.versions[column]) chunk.versions[column] = tick
    }

    public fun getBoolean(
        id: Int,
        column: Int,
    ): Boolean = (chunkOf(id).columns[column] as BooleanArray)[locationRow[id]]

    public fun setBoolean(
        id: Int,
        column: Int,
        value: Boolean,
        tick: Long,
    ) {
        val chunk = chunkOf(id)
        (chunk.columns[column] as BooleanArray)[locationRow[id]] = value
        if (tick > chunk.versions[column]) chunk.versions[column] = tick
    }

    public fun getByte(
        id: Int,
        column: Int,
    ): Byte = (chunkOf(id).columns[column] as ByteArray)[locationRow[id]]

    public fun setByte(
        id: Int,
        column: Int,
        value: Byte,
        tick: Long,
    ) {
        val chunk = chunkOf(id)
        (chunk.columns[column] as ByteArray)[locationRow[id]] = value
        if (tick > chunk.versions[column]) chunk.versions[column] = tick
    }

    public fun chunkView(chunkIndex: Int): ChunkView {
        val chunk = chunks[chunkIndex]
        return ChunkView(chunkIndex, chunk.count, chunk.entityIds, chunk.columns, defs, chunk.versions)
    }

    /** Visits every non-empty chunk in deterministic order. */
    public fun forEachChunk(action: (ChunkView) -> Unit) {
        for (index in chunks.indices) {
            if (chunks[index].count > 0) action(chunkView(index))
        }
    }

    /**
     * Visits only chunks where at least one of [columns] was written after
     * [sinceTick]. This is the change-filter fast path: untouched chunks
     * cost one version comparison each.
     */
    public fun forEachChangedChunk(
        columns: IntArray,
        sinceTick: Long,
        action: (ChunkView) -> Unit,
    ): Int {
        var visited = 0
        for (index in chunks.indices) {
            val chunk = chunks[index]
            if (chunk.count == 0) continue
            if (columns.any { chunk.versions[it] > sinceTick }) {
                visited++
                action(chunkView(index))
            }
        }
        return visited
    }

    public fun changedChunkCount(
        columns: IntArray,
        sinceTick: Long,
    ): Int {
        var count = 0
        for (chunk in chunks) {
            if (chunk.count > 0 && columns.any { chunk.versions[it] > sinceTick }) count++
        }
        return count
    }

    /** All live row ids in iteration order. */
    public fun rowIds(): IntArray {
        val ids = IntArray(rowCount)
        var pos = 0
        for (chunk in chunks) {
            for (row in 0 until chunk.count) ids[pos++] = chunk.entityIds[row]
        }
        return ids
    }

    /**
     * Repacks rows into the fewest chunks, preserving iteration order.
     * Empty trailing chunks are dropped. Deterministic.
     */
    public fun compact() {
        reorder(rowIds().toList())
    }

    /**
     * Sorts rows by a FLOAT column (ascending, id as tie-break) and
     * repacks. Spatially coherent order improves cache behaviour for
     * neighbour queries and makes render submission cheaper. Deterministic
     * even with equal keys and NaNs (NaNs sort last).
     */
    public fun sortByFloatColumn(column: Int) {
        require(defs[column].kind == ColumnKind.FLOAT) { "column $column is not FLOAT" }
        val ids =
            rowIds().toList().sortedWith { a, b ->
                val va = getFloat(a, column)
                val vb = getFloat(b, column)
                val byValue =
                    when {
                        va.isNaN() && vb.isNaN() -> 0
                        va.isNaN() -> 1
                        vb.isNaN() -> -1
                        else -> va.compareTo(vb)
                    }
                if (byValue != 0) byValue else a.compareTo(b)
            }
        reorder(ids)
    }

    /** Sorts rows by an INT column (ascending, id as tie-break) and repacks. */
    public fun sortByIntColumn(column: Int) {
        require(defs[column].kind == ColumnKind.INT) { "column $column is not INT" }
        val ids =
            rowIds().toList().sortedWith { a, b ->
                val byValue = getInt(a, column).compareTo(getInt(b, column))
                if (byValue != 0) byValue else a.compareTo(b)
            }
        reorder(ids)
    }

    private fun reorder(ids: List<Int>) {
        // Reuse compact's snapshot machinery by staging order through a
        // temporary permutation of locations: simplest correct path is to
        // snapshot, clear, and rewrite in the requested order.
        val snapshot = HashMap<Int, Array<Any>>()
        for (id in ids) {
            val chunk = chunks[locationChunk[id]]
            val row = locationRow[id]
            snapshot[id] =
                Array(defs.size) { column ->
                    when (val storage = chunk.columns[column]) {
                        is FloatArray -> storage[row]
                        is DoubleArray -> storage[row]
                        is IntArray -> storage[row]
                        is LongArray -> storage[row]
                        is BooleanArray -> storage[row]
                        is ByteArray -> storage[row]
                        else -> error("unknown column storage")
                    }
                }
        }
        val versions =
            LongArray(defs.size) { column ->
                chunks.maxOfOrNull { it.versions[column] } ?: -1L
            }
        chunks.clear()
        var pos = 0
        while (pos < ids.size) {
            val chunk = Chunk(chunkCapacity, defs)
            val take = minOf(chunkCapacity, ids.size - pos)
            chunk.count = take
            for (row in 0 until take) {
                val id = ids[pos + row]
                chunk.entityIds[row] = id
                locationChunk[id] = chunks.size
                locationRow[id] = row
                val values = snapshot.getValue(id)
                for (column in defs.indices) {
                    when (val storage = chunk.columns[column]) {
                        is FloatArray -> storage[row] = values[column] as Float
                        is DoubleArray -> storage[row] = values[column] as Double
                        is IntArray -> storage[row] = values[column] as Int
                        is LongArray -> storage[row] = values[column] as Long
                        is BooleanArray -> storage[row] = values[column] as Boolean
                        is ByteArray -> storage[row] = values[column] as Byte
                    }
                }
            }
            versions.copyInto(chunk.versions)
            chunks.add(chunk)
            pos += take
        }
        structuralVersion++
    }

    public fun stats(): ColumnarStats {
        val wasted = chunks.sumOf { chunkCapacity - it.count }
        return ColumnarStats(
            rows = rowCount,
            chunks = chunks.size,
            chunkCapacity = chunkCapacity,
            wastedSlots = wasted,
            columnBytes = chunks.size.toLong() * chunkCapacity * bytesPerRow,
            bytesPerRow = bytesPerRow,
        )
    }

    /**
     * Deterministic fingerprint over ids and column bits in iteration
     * order. Two peers with the same history produce the same value; used
     * by desync detection and rollback verification.
     */
    public fun fingerprint(): Long {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            hash = (hash xor value) * 1099511628211L
            hash = hash xor (hash ushr 29)
        }
        for (chunk in chunks) {
            for (row in 0 until chunk.count) {
                mix(chunk.entityIds[row].toLong())
                for (column in defs.indices) {
                    when (val storage = chunk.columns[column]) {
                        is FloatArray -> mix(storage[row].toRawBits().toLong())
                        is DoubleArray -> mix(storage[row].toRawBits())
                        is IntArray -> mix(storage[row].toLong())
                        is LongArray -> mix(storage[row])
                        is BooleanArray -> mix(if (storage[row]) 1L else 0L)
                        is ByteArray -> mix(storage[row].toLong())
                    }
                }
            }
        }
        return hash
    }

    public companion object {
        /** 16 KiB of rows at 16 bytes/row; tuned to L1-resident sweeps. */
        public const val DEFAULT_CHUNK_CAPACITY: Int = 1024

        /** Chunk capacity that keeps one chunk near [targetBytes]. */
        public fun capacityForBytes(
            defs: List<ColumnDef>,
            targetBytes: Int = 16 * 1024,
        ): Int {
            val perRow = defs.sumOf { it.kind.bytesPerRow }.coerceAtLeast(1)
            return (targetBytes / perRow).coerceIn(16, 65536)
        }
    }
}

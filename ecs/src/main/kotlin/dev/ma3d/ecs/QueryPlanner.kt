package dev.ma3d.ecs

// Query planning over archetype masks: selectivity estimation, plan caching
// keyed by structural version, change-based chunk pruning and deterministic
// work partitioning for parallel systems.
//
// QueryCacheDelta caches *results*; this layer decides *how* to iterate:
// which archetypes match, in which order (cheapest selectivity first for
// early-out filters, stable id order for deterministic simulation), which
// chunks can be skipped because nothing changed since the system last ran,
// and how to split rows across workers so the merge order — and therefore
// every floating-point reduction — is identical for any worker count.

/** Snapshot of one archetype for planning: mask, size, chunk layout. */
public data class ArchetypeInfo(
    public val archetypeId: Int,
    public val componentMask: Long,
    public val entityCount: Int,
    public val chunkCount: Int,
    public val chunkCapacity: Int = ColumnarTable.DEFAULT_CHUNK_CAPACITY,
) {
    init {
        require(entityCount >= 0 && chunkCount >= 0) { "counts must be >= 0" }
    }
}

/**
 * A planned query: component terms as masks over the ComponentRegistry ids.
 * [changedMask] + [changedSinceTick] request change filtering; archetypes
 * whose chunks were not written after that tick are pruned at plan use.
 */
public data class PlannedQuery(
    public val requiredMask: Long,
    public val optionalMask: Long = 0L,
    public val excludedMask: Long = 0L,
    public val changedMask: Long = 0L,
    public val changedSinceTick: Long = -1L,
) {
    init {
        require(requiredMask != 0L || optionalMask != 0L) { "query needs at least one term" }
        require(requiredMask and excludedMask == 0L) { "component both required and excluded" }
    }

    public fun matches(componentMask: Long): Boolean =
        componentMask and requiredMask == requiredMask &&
            componentMask and excludedMask == 0L &&
            (optionalMask == 0L || componentMask and optionalMask != 0L)

    /** Cache key: everything except the change tick, which varies per run. */
    public fun structuralKey(): Long {
        var hash = requiredMask * 1099511628211L
        hash = hash xor (optionalMask * -7046029254386353131L)
        hash = hash xor (excludedMask * -4658895280553007687L)
        hash = hash xor (changedMask * -7723592293110705685L)
        return hash
    }
}

/** One archetype's slice of a plan. */
public data class PlanStep(
    public val archetypeId: Int,
    public val componentMask: Long,
    public val estimatedRows: Int,
    public val chunkCount: Int,
    public val selectivity: Double,
)

/** A deterministic slice of rows for one worker. */
public data class WorkRange(
    public val archetypeId: Int,
    public val chunkIndex: Int,
    public val rowStart: Int,
    public val rowEnd: Int,
) {
    public val rows: Int get() = rowEnd - rowStart
}

/** Immutable execution plan for a [PlannedQuery] against a catalog state. */
public class QueryPlan internal constructor(
    public val query: PlannedQuery,
    public val steps: List<PlanStep>,
    public val catalogVersion: Long,
) {
    public val estimatedRows: Int get() = steps.sumOf { it.estimatedRows }
    public val archetypeCount: Int get() = steps.size

    /**
     * Splits the plan's rows into at most [workers] contiguous ranges per
     * archetype chunk, balanced by row count. Ranges are emitted in plan
     * order; concatenating per-range results in range order reproduces the
     * single-threaded iteration order exactly, for any worker count.
     */
    public fun partition(
        workers: Int,
        chunkRowCounts: (Int, Int) -> Int,
    ): List<List<WorkRange>> {
        require(workers >= 1) { "workers must be >= 1" }
        val ranges = mutableListOf<WorkRange>()
        for (step in steps) {
            for (chunk in 0 until step.chunkCount) {
                val rows = chunkRowCounts(step.archetypeId, chunk)
                if (rows > 0) {
                    ranges.add(WorkRange(step.archetypeId, chunk, 0, rows))
                }
            }
        }
        if (ranges.isEmpty()) return List(workers) { emptyList() }
        val totalRows = ranges.sumOf { it.rows }
        val target = maxOf(1, (totalRows + workers - 1) / workers)
        val buckets = MutableList(workers) { mutableListOf<WorkRange>() }
        var bucket = 0
        var bucketRows = 0
        for (range in ranges) {
            var start = range.rowStart
            while (start < range.rowEnd) {
                if (bucketRows >= target && bucket < workers - 1) {
                    bucket++
                    bucketRows = 0
                }
                val take =
                    minOf(range.rowEnd - start, target - bucketRows)
                        .coerceAtLeast(1)
                buckets[bucket].add(WorkRange(range.archetypeId, range.chunkIndex, start, start + take))
                bucketRows += take
                start += take
            }
        }
        return buckets
    }

    /** Human-readable plan dump for Studio's query inspector. */
    public fun explain(): String {
        val builder = StringBuilder()
        builder.append("QueryPlan(required=0x").append(requiredMaskHex())
        builder.append(", excluded=0x").append(query.excludedMask.toString(16))
        builder.append(", archetypes=").append(steps.size)
        builder.append(", estRows=").append(estimatedRows).append(")\n")
        for (step in steps) {
            builder.append("  archetype ").append(step.archetypeId)
            builder.append(" mask=0x").append(step.componentMask.toString(16))
            builder.append(" rows=").append(step.estimatedRows)
            builder.append(" chunks=").append(step.chunkCount)
            builder.append(" selectivity=").append(step.selectivity).append('\n')
        }
        return builder.toString()
    }

    private fun requiredMaskHex(): String = query.requiredMask.toString(16)
}

/**
 * Catalog of archetypes the planner reasons about. The world bumps
 * [version] on structural change; cached plans stamped with an older
 * version are rebuilt lazily.
 */
public class ArchetypeCatalog {
    private val archetypes: MutableMap<Int, ArchetypeInfo> = mutableMapOf()

    public var version: Long = 0L
        private set

    public val size: Int get() = archetypes.size
    public val totalEntities: Int get() = archetypes.values.sumOf { it.entityCount }

    public fun upsert(info: ArchetypeInfo) {
        val previous = archetypes.put(info.archetypeId, info)
        if (previous == null || previous.componentMask != info.componentMask) {
            version++
        }
    }

    public fun remove(archetypeId: Int): Boolean {
        val removed = archetypes.remove(archetypeId) != null
        if (removed) version++
        return removed
    }

    public fun get(archetypeId: Int): ArchetypeInfo? = archetypes[archetypeId]

    /** All archetypes in ascending id order (deterministic). */
    public fun all(): List<ArchetypeInfo> = archetypes.values.sortedBy { it.archetypeId }

    /** Fraction of entities carrying [componentBit] — planner selectivity. */
    public fun componentFrequency(componentBit: Int): Double {
        val total = totalEntities
        if (total == 0) return 0.0
        val mask = 1L shl componentBit
        val carrying =
            archetypes.values
                .filter { it.componentMask and mask != 0L }
                .sumOf { it.entityCount }
        return carrying.toDouble() / total
    }
}

/**
 * Builds and caches [QueryPlan]s. Two orderings: [Order.DETERMINISTIC]
 * (archetype id order — required for simulation) and [Order.CHEAPEST_FIRST]
 * (ascending estimated rows — for editor/analytics queries with early exit).
 */
public class QueryPlanner(
    private val catalog: ArchetypeCatalog,
    public val order: Order = Order.DETERMINISTIC,
) {
    public enum class Order {
        DETERMINISTIC,
        CHEAPEST_FIRST,
    }

    private data class CacheEntry(
        val plan: QueryPlan,
        val catalogVersion: Long,
    )

    private val cache: MutableMap<Long, CacheEntry> = mutableMapOf()

    public var cacheHits: Long = 0L
        private set
    public var cacheMisses: Long = 0L
        private set

    public fun plan(query: PlannedQuery): QueryPlan {
        val key = query.structuralKey()
        val cached = cache[key]
        if (cached != null && cached.catalogVersion == catalog.version) {
            cacheHits++
            // Re-stamp with the caller's change tick; steps are shared.
            return if (cached.plan.query == query) {
                cached.plan
            } else {
                QueryPlan(query, cached.plan.steps, cached.catalogVersion)
            }
        }
        cacheMisses++
        val built = build(query)
        cache[key] = CacheEntry(built, catalog.version)
        return built
    }

    private fun build(query: PlannedQuery): QueryPlan {
        val total = catalog.totalEntities.coerceAtLeast(1)
        val steps =
            catalog
                .all()
                .filter { query.matches(it.componentMask) }
                .map { info ->
                    PlanStep(
                        archetypeId = info.archetypeId,
                        componentMask = info.componentMask,
                        estimatedRows = info.entityCount,
                        chunkCount = info.chunkCount,
                        selectivity = info.entityCount.toDouble() / total,
                    )
                }
        val ordered =
            when (order) {
                Order.DETERMINISTIC -> steps.sortedBy { it.archetypeId }
                Order.CHEAPEST_FIRST ->
                    steps.sortedWith(
                        compareBy({ it.estimatedRows }, { it.archetypeId }),
                    )
            }
        return QueryPlan(query, ordered, catalog.version)
    }

    /**
     * Estimated selectivity of a required-mask from per-component
     * frequencies, assuming independence — the classic planner estimate,
     * exposed so Studio can warn about near-full-scan queries.
     */
    public fun estimateSelectivity(requiredMask: Long): Double {
        var estimate = 1.0
        for (bit in 0 until 64) {
            if (requiredMask and (1L shl bit) != 0L) {
                estimate *= catalog.componentFrequency(bit)
            }
        }
        return estimate
    }

    public fun invalidate() {
        cache.clear()
    }

    public val cachedPlans: Int get() = cache.size
}

/**
 * Bridges plans and [ColumnarTable]s: given the tables behind a plan's
 * archetypes, produces the exact chunk work list after change pruning.
 */
public object ChunkWorkPlanner {
    /**
     * Work ranges for [plan] over [tables] (archetypeId -> table). When the
     * query carries a changed-mask, [changedColumns] maps archetypeId to
     * the table columns backing those components; chunks untouched since
     * the query's tick are skipped.
     */
    public fun workRanges(
        plan: QueryPlan,
        tables: Map<Int, ColumnarTable>,
        changedColumns: Map<Int, IntArray> = emptyMap(),
    ): List<WorkRange> {
        val ranges = mutableListOf<WorkRange>()
        for (step in plan.steps) {
            val table = tables[step.archetypeId] ?: continue
            val columns = changedColumns[step.archetypeId]
            val prune = plan.query.changedMask != 0L && columns != null && columns.isNotEmpty()
            for (chunkIndex in 0 until table.chunkCount) {
                val view = table.chunkView(chunkIndex)
                if (view.count == 0) continue
                if (prune && columns.none { view.columnVersion(it) > plan.query.changedSinceTick }) {
                    continue
                }
                ranges.add(WorkRange(step.archetypeId, chunkIndex, 0, view.count))
            }
        }
        return ranges
    }

    /** Rows that would actually be visited after pruning (plan cost check). */
    public fun visitedRows(
        plan: QueryPlan,
        tables: Map<Int, ColumnarTable>,
        changedColumns: Map<Int, IntArray> = emptyMap(),
    ): Int = workRanges(plan, tables, changedColumns).sumOf { it.rows }
}

/**
 * Deterministic parallel reduction helper: partitions [count] items into
 * [workers] contiguous ranges and folds partial results in range order.
 * Floating-point sums are therefore identical for a fixed worker count and
 * — because ranges are contiguous and merged in order — reproducible when
 * the worker count is part of the recorded session config.
 */
public object DeterministicReduce {
    public fun ranges(
        count: Int,
        workers: Int,
    ): List<IntRange> {
        require(count >= 0 && workers >= 1) { "invalid count/workers" }
        if (count == 0) return List(workers) { IntRange.EMPTY }
        val base = count / workers
        val extra = count % workers
        val result = mutableListOf<IntRange>()
        var start = 0
        for (worker in 0 until workers) {
            val size = base + if (worker < extra) 1 else 0
            result.add(if (size == 0) IntRange.EMPTY else start until start + size)
            start += size
        }
        return result
    }

    public fun sum(
        count: Int,
        workers: Int,
        valueAt: (Int) -> Double,
    ): Double {
        var total = 0.0
        for (range in ranges(count, workers)) {
            var partial = 0.0
            for (i in range) partial += valueAt(i)
            total += partial
        }
        return total
    }

    /** Kahan-compensated sum in index order: the deterministic baseline. */
    public fun kahanSum(
        count: Int,
        valueAt: (Int) -> Double,
    ): Double {
        var sum = 0.0
        var compensation = 0.0
        for (i in 0 until count) {
            val y = valueAt(i) - compensation
            val t = sum + y
            compensation = (t - sum) - y
            sum = t
        }
        return sum
    }
}

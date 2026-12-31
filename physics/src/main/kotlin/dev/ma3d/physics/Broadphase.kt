package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.floor

/**
 * Broadphase collision pair generation.
 *
 * Three deterministic strategies share one contract: given (id, AABB) entries
 * they return every pair of ids whose AABBs overlap, sorted ascending by
 * (first, second) with first < second, duplicates removed. Determinism is a
 * hard requirement (replay), so no hash-map iteration order ever leaks into
 * the output: candidate pairs are collected in a sorted set.
 *
 * - [SweepAndPrune]: sort endpoints on one axis, sweep with an active list.
 *   Best when bodies are spread along the axis; the axis can be chosen by
 *   variance via [SweepAndPrune.bestAxis].
 * - [UniformGrid]: spatial hash grid; best for roughly uniform body sizes.
 * - [BruteForceBroadphase]: O(n^2) reference implementation used to validate
 *   the other two in tests (and fine for tiny scenes).
 */

public data class BroadphaseEntry(
    public val id: Int,
    public val aabb: Aabb,
) {
    init {
        require(id >= 0) { "entry id must be >= 0, got $id" }
    }
}

/** An overlapping pair of entry ids, always with [first] < [second]. */
public data class BroadphasePair(
    public val first: Int,
    public val second: Int,
) : Comparable<BroadphasePair> {
    init {
        require(first < second) { "pair must have first < second, got $first, $second" }
    }

    override fun compareTo(other: BroadphasePair): Int =
        if (first != other.first) {
            first.compareTo(other.first)
        } else {
            second.compareTo(other.second)
        }

    public companion object {
        public fun of(
            a: Int,
            b: Int,
        ): BroadphasePair = if (a < b) BroadphasePair(a, b) else BroadphasePair(b, a)
    }
}

public interface Broadphase {
    /** All overlapping pairs among [entries], sorted, no duplicates. */
    public fun pairs(entries: List<BroadphaseEntry>): List<BroadphasePair>

    /** Ids whose AABB overlaps [query], ascending, excluding [excludeId]. */
    public fun query(
        entries: List<BroadphaseEntry>,
        query: Aabb,
        excludeId: Int = -1,
    ): List<Int>
}

/** AABB overlap test shared by every broadphase (touching counts as overlap). */
public object AabbOverlap {
    public fun overlaps(
        a: Aabb,
        b: Aabb,
    ): Boolean =
        a.min.x <= b.max.x &&
            b.min.x <= a.max.x &&
            a.min.y <= b.max.y &&
            b.min.y <= a.max.y &&
            a.min.z <= b.max.z &&
            b.min.z <= a.max.z

    /** Overlap volume; 0 when the boxes only touch or are separated. */
    public fun overlapVolume(
        a: Aabb,
        b: Aabb,
    ): Float {
        val dx = minOf(a.max.x, b.max.x) - maxOf(a.min.x, b.min.x)
        val dy = minOf(a.max.y, b.max.y) - maxOf(a.min.y, b.min.y)
        val dz = minOf(a.max.z, b.max.z) - maxOf(a.min.z, b.min.z)
        if (dx <= 0f || dy <= 0f || dz <= 0f) return 0f
        return dx * dy * dz
    }

    /** Intersection box, or null when separated. */
    public fun intersection(
        a: Aabb,
        b: Aabb,
    ): Aabb? {
        val min = a.min.componentMax(b.min)
        val max = a.max.componentMin(b.max)
        if (min.x > max.x || min.y > max.y || min.z > max.z) return null
        return Aabb(min, max)
    }

    /** Smallest box containing both inputs. */
    public fun union(
        a: Aabb,
        b: Aabb,
    ): Aabb = Aabb(a.min.componentMin(b.min), a.max.componentMax(b.max))

    /** Surface area, the SAH cost metric for BVH-style structures. */
    public fun surfaceArea(a: Aabb): Float {
        val s = a.size()
        return 2f * (s.x * s.y + s.y * s.z + s.z * s.x)
    }

    public fun volume(a: Aabb): Float {
        val s = a.size()
        return s.x * s.y * s.z
    }

    /** Squared distance from [point] to the box; 0 when inside. */
    public fun distanceSquared(
        a: Aabb,
        point: Vec3,
    ): Float {
        val closest = a.closestPoint(point)
        return (point - closest).lengthSquared()
    }

    public fun distance(
        a: Aabb,
        point: Vec3,
    ): Float = kotlin.math.sqrt(distanceSquared(a, point))
}

private fun validateEntries(entries: List<BroadphaseEntry>) {
    val seen = HashSet<Int>()
    for (entry in entries) {
        require(seen.add(entry.id)) { "duplicate broadphase entry id ${entry.id}" }
    }
}

private fun queryLinear(
    entries: List<BroadphaseEntry>,
    query: Aabb,
    excludeId: Int,
): List<Int> =
    entries
        .filter { it.id != excludeId && AabbOverlap.overlaps(it.aabb, query) }
        .map { it.id }
        .sorted()

/** O(n^2) reference broadphase. */
public object BruteForceBroadphase : Broadphase {
    public override fun pairs(entries: List<BroadphaseEntry>): List<BroadphasePair> {
        validateEntries(entries)
        val out = mutableListOf<BroadphasePair>()
        for (i in entries.indices) {
            for (j in i + 1 until entries.size) {
                if (AabbOverlap.overlaps(entries[i].aabb, entries[j].aabb)) {
                    out.add(BroadphasePair.of(entries[i].id, entries[j].id))
                }
            }
        }
        return out.sorted()
    }

    public override fun query(
        entries: List<BroadphaseEntry>,
        query: Aabb,
        excludeId: Int,
    ): List<Int> = queryLinear(entries, query, excludeId)
}

/**
 * Sweep and prune on one axis (0 = X, 1 = Y, 2 = Z). Endpoints are sorted by
 * (value, isMax, id) so ties resolve deterministically; a pair becomes a
 * candidate while intervals overlap on the sweep axis and is confirmed with a
 * full AABB test.
 */
public class SweepAndPrune(
    public val axis: Int = 0,
) : Broadphase {
    init {
        require(axis in 0..2) { "axis must be 0, 1 or 2, got $axis" }
    }

    private data class Endpoint(
        val value: Float,
        val isMax: Boolean,
        val entryIndex: Int,
    )

    public override fun pairs(entries: List<BroadphaseEntry>): List<BroadphasePair> {
        validateEntries(entries)
        if (entries.size < 2) return emptyList()
        val endpoints = ArrayList<Endpoint>(entries.size * 2)
        entries.forEachIndexed { index, entry ->
            endpoints.add(Endpoint(component(entry.aabb.min, axis), false, index))
            endpoints.add(Endpoint(component(entry.aabb.max, axis), true, index))
        }
        endpoints.sortWith(
            compareBy<Endpoint> { it.value }
                .thenBy { it.isMax }
                .thenBy { entries[it.entryIndex].id },
        )
        val active = mutableListOf<Int>()
        val found = sortedSetOf<BroadphasePair>()
        for (endpoint in endpoints) {
            if (!endpoint.isMax) {
                val entry = entries[endpoint.entryIndex]
                for (otherIndex in active) {
                    val other = entries[otherIndex]
                    if (AabbOverlap.overlaps(entry.aabb, other.aabb)) {
                        found.add(BroadphasePair.of(entry.id, other.id))
                    }
                }
                active.add(endpoint.entryIndex)
            } else {
                active.remove(endpoint.entryIndex)
            }
        }
        return found.toList()
    }

    public override fun query(
        entries: List<BroadphaseEntry>,
        query: Aabb,
        excludeId: Int,
    ): List<Int> = queryLinear(entries, query, excludeId)

    public companion object {
        /** Axis with the largest spread of centres; usually the best sweep axis. */
        public fun bestAxis(entries: List<BroadphaseEntry>): Int {
            if (entries.isEmpty()) return 0
            var best = 0
            var bestSpread = -1f
            for (axis in 0..2) {
                var min = Float.MAX_VALUE
                var max = -Float.MAX_VALUE
                for (entry in entries) {
                    val c = component(entry.aabb.center(), axis)
                    if (c < min) min = c
                    if (c > max) max = c
                }
                val spread = max - min
                if (spread > bestSpread) {
                    bestSpread = spread
                    best = axis
                }
            }
            return best
        }

        internal fun component(
            v: Vec3,
            axis: Int,
        ): Float =
            when (axis) {
                0 -> v.x
                1 -> v.y
                else -> v.z
            }
    }
}

/**
 * Uniform spatial hash grid. Each entry is inserted into every cell its AABB
 * touches; pairs sharing a cell are confirmed with a full overlap test.
 * [cellSize] should be near the typical body diameter: too small explodes
 * insertion counts for big bodies, too large degenerates to brute force.
 */
public class UniformGrid(
    public val cellSize: Float,
) : Broadphase {
    init {
        require(cellSize.isFinite() && cellSize > 0f) {
            "cellSize must be positive and finite, got $cellSize"
        }
    }

    private data class CellKey(
        val x: Int,
        val y: Int,
        val z: Int,
    )

    private fun cellCoord(value: Float): Int = floor(value / cellSize).toInt()

    private fun cellsFor(aabb: Aabb): List<CellKey> {
        val x0 = cellCoord(aabb.min.x)
        val x1 = cellCoord(aabb.max.x)
        val y0 = cellCoord(aabb.min.y)
        val y1 = cellCoord(aabb.max.y)
        val z0 = cellCoord(aabb.min.z)
        val z1 = cellCoord(aabb.max.z)
        val cells = ArrayList<CellKey>((x1 - x0 + 1) * (y1 - y0 + 1) * (z1 - z0 + 1))
        for (x in x0..x1) {
            for (y in y0..y1) {
                for (z in z0..z1) {
                    cells.add(CellKey(x, y, z))
                }
            }
        }
        return cells
    }

    public override fun pairs(entries: List<BroadphaseEntry>): List<BroadphasePair> {
        validateEntries(entries)
        if (entries.size < 2) return emptyList()
        val grid = HashMap<CellKey, MutableList<Int>>()
        entries.forEachIndexed { index, entry ->
            for (cell in cellsFor(entry.aabb)) {
                grid.getOrPut(cell) { mutableListOf() }.add(index)
            }
        }
        val byId = entries.associateBy { it.id }
        val found = sortedSetOf<BroadphasePair>()
        for ((_, indices) in grid) {
            for (i in indices.indices) {
                for (j in i + 1 until indices.size) {
                    val a = entries[indices[i]]
                    val b = entries[indices[j]]
                    if (a.id == b.id) continue
                    val pair = BroadphasePair.of(a.id, b.id)
                    if (pair !in found &&
                        AabbOverlap.overlaps(
                            byId.getValue(pair.first).aabb,
                            byId.getValue(pair.second).aabb,
                        )
                    ) {
                        found.add(pair)
                    }
                }
            }
        }
        return found.toList()
    }

    public override fun query(
        entries: List<BroadphaseEntry>,
        query: Aabb,
        excludeId: Int,
    ): List<Int> {
        validateEntries(entries)
        val queryCells = cellsFor(query).toSet()
        val hits = sortedSetOf<Int>()
        for (entry in entries) {
            if (entry.id == excludeId) continue
            if (!AabbOverlap.overlaps(entry.aabb, query)) continue
            if (cellsFor(entry.aabb).any { it in queryCells }) {
                hits.add(entry.id)
            }
        }
        return hits.toList()
    }

    /** Number of cells an AABB would occupy; a tuning diagnostic. */
    public fun cellCountFor(aabb: Aabb): Int = cellsFor(aabb).size

    public companion object {
        /**
         * Heuristic cell size: mean body diameter (largest extent), clamped
         * to a sane range. Returns 1 for an empty scene.
         */
        public fun suggestedCellSize(entries: List<BroadphaseEntry>): Float {
            if (entries.isEmpty()) return 1f
            var sum = 0f
            for (entry in entries) {
                val s = entry.aabb.size()
                sum += maxOf(s.x, s.y, s.z)
            }
            val mean = sum / entries.size
            return mean.coerceIn(0.05f, 100f)
        }
    }
}

/**
 * Incremental pair tracker: diffs successive broadphase results into
 * added/removed pair events, the input contact manifolds and trigger
 * systems need. Deterministic: events are sorted.
 */
public class PairTracker {
    private var current: Set<BroadphasePair> = emptySet()

    public data class Diff(
        public val added: List<BroadphasePair>,
        public val removed: List<BroadphasePair>,
        public val persisting: List<BroadphasePair>,
    )

    public fun update(pairs: List<BroadphasePair>): Diff {
        val next = pairs.toSet()
        val added = (next - current).sorted()
        val removed = (current - next).sorted()
        val persisting = (next intersect current).sorted()
        current = next
        return Diff(added, removed, persisting)
    }

    public fun currentPairs(): List<BroadphasePair> = current.sorted()

    public fun clear() {
        current = emptySet()
    }
}

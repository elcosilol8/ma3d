package dev.ma3d.gameplay

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow

// Wave 7 WFC depth: complete backtracking solver.
//
// The base [WaveFunctionCollapse] propagates arc consistency and, on
// contradiction, gives up -- callers retry with another seed. For the
// flagship worlds that is not enough: a dungeon with a pinned boss door,
// a border rule and an exact treasure-room count either has a tiling or
// provably does not, and "try another seed" cannot distinguish the two.
//
// [BacktrackingWfc] is a complete solver over the same [WfcTile] socket
// model:
//  * chronological backtracking with a trail (every domain change is
//    recorded and undone in O(changes), no grid copies);
//  * conflict recording: wiped domains record which neighbouring
//    decisions constrained them, feeding nogood learning; unwinding
//    stays chronological so completeness never depends on conflict-set
//    accuracy;
//  * nogood learning (optional): failed partial assignments are recorded
//    and pruned when they recur under a different decision order;
//  * global constraints the base solver cannot express: exact/min/max
//    tile counts, border socket rules, symmetry of the finished grid,
//    and pinned cells;
//  * MRV + weighted-entropy cell choice and weighted value ordering, all
//    driven by [DeterministicRng] so a seed still reproduces a world;
//  * a node budget: exhausting it reports BUDGET_EXHAUSTED, never a
//    false "unsatisfiable".
//
// Result status distinguishes SOLVED / UNSATISFIABLE (proven) /
// BUDGET_EXHAUSTED, with search statistics for level-design tooling.

public enum class WfcSolveStatus {
    SOLVED,
    UNSATISFIABLE,
    BUDGET_EXHAUSTED,
}

/** Global constraints layered over socket adjacency. */
public data class WfcConstraints(
    /** Pinned tile ids at (x, y). */
    public val fixedCells: Map<Pair<Int, Int>, Int> = emptyMap(),
    /** Exact count per tile id in the finished grid. */
    public val exactCounts: Map<Int, Int> = emptyMap(),
    /** Minimum count per tile id. */
    public val minCounts: Map<Int, Int> = emptyMap(),
    /** Maximum count per tile id. */
    public val maxCounts: Map<Int, Int> = emptyMap(),
    /**
     * Socket every border edge must expose (e.g. 0 = deep water around an
     * island, or a wall socket around a dungeon). Null = unconstrained.
     */
    public val borderSocket: Int? = null,
    /** Finished grid must be symmetric left-right. */
    public val mirrorX: Boolean = false,
    /** Finished grid must be symmetric top-bottom. */
    public val mirrorY: Boolean = false,
) {
    init {
        for ((tile, count) in exactCounts) {
            require(count >= 0) { "exact count for tile $tile must be >= 0" }
        }
        for ((tile, count) in minCounts) {
            require(count >= 0) { "min count for tile $tile must be >= 0" }
        }
        for ((tile, count) in maxCounts) {
            require(count >= 0) { "max count for tile $tile must be >= 0" }
        }
    }
}

/** Solver tuning. */
public data class WfcSolverConfig(
    /** Max decision nodes before BUDGET_EXHAUSTED. */
    public val nodeBudget: Int = 200_000,
    /** Learn nogoods from conflicts (memory vs speed trade-off). */
    public val learnNogoods: Boolean = true,
    /** Cap on stored nogoods; oldest are dropped. */
    public val maxNogoods: Int = 4096,
    /** Record conflict sets for nogood learning/diagnostics. */
    public val recordConflicts: Boolean = true,
) {
    init {
        require(nodeBudget >= 1) { "nodeBudget must be >= 1" }
        require(maxNogoods >= 0) { "maxNogoods >= 0" }
    }
}

/** Search statistics for tooling and tests. */
public data class WfcSearchStats(
    public val nodes: Int,
    public val backtracks: Int,
    public val propagations: Int,
    public val nogoodsLearned: Int,
    public val nogoodHits: Int,
    public val maxDepth: Int,
)

/** Outcome of a complete WFC solve. */
public class WfcSolveResult(
    public val status: WfcSolveStatus,
    public val width: Int,
    public val height: Int,
    /** Tile id per cell row-major; -1 unless SOLVED. */
    public val cells: IntArray,
    public val stats: WfcSearchStats,
) {
    public val solved: Boolean
        get() = status == WfcSolveStatus.SOLVED

    public fun tileAt(
        x: Int,
        y: Int,
    ): Int {
        require(x in 0 until width && y in 0 until height) { "cell ($x,$y) out of range" }
        return cells[y * width + x]
    }

    public fun countOf(tileId: Int): Int = cells.count { it == tileId }

    /** Full validation: sockets, counts, border, symmetry, pins. */
    public fun validate(
        tiles: List<WfcTile>,
        constraints: WfcConstraints = WfcConstraints(),
    ): Boolean {
        if (!solved) return false
        val byId = tiles.associateBy { it.id }
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (!validateCell(x, y, byId, constraints)) return false
            }
        }
        return validatePinsAndCounts(constraints)
    }

    private fun validateCell(
        x: Int,
        y: Int,
        byId: Map<Int, WfcTile>,
        constraints: WfcConstraints,
    ): Boolean {
        val tile = byId[tileAt(x, y)] ?: return false
        if (x + 1 < width) {
            val east = byId[tileAt(x + 1, y)] ?: return false
            if (tile.eastSocket != east.westSocket) return false
        }
        if (y + 1 < height) {
            val south = byId[tileAt(x, y + 1)] ?: return false
            if (tile.southSocket != south.northSocket) return false
        }
        val border = constraints.borderSocket
        if (border != null) {
            if (y == 0 && tile.northSocket != border) return false
            if (y == height - 1 && tile.southSocket != border) return false
            if (x == 0 && tile.westSocket != border) return false
            if (x == width - 1 && tile.eastSocket != border) return false
        }
        if (constraints.mirrorX && tileAt(x, y) != tileAt(width - 1 - x, y)) return false
        if (constraints.mirrorY && tileAt(x, y) != tileAt(x, height - 1 - y)) return false
        return true
    }

    private fun validatePinsAndCounts(constraints: WfcConstraints): Boolean {
        for ((position, tileId) in constraints.fixedCells) {
            if (tileAt(position.first, position.second) != tileId) return false
        }
        for ((tileId, count) in constraints.exactCounts) {
            if (countOf(tileId) != count) return false
        }
        for ((tileId, count) in constraints.minCounts) {
            if (countOf(tileId) < count) return false
        }
        for ((tileId, count) in constraints.maxCounts) {
            if (countOf(tileId) > count) return false
        }
        return true
    }

    /** Deterministic hash of the tiling (replay/world-seed checks). */
    public fun stateHash(): Long {
        var hash = -3750763034362895579L
        hash = hash * 1099511628211L xor width.toLong()
        hash = hash * 1099511628211L xor height.toLong()
        for (cell in cells) {
            hash = hash * 1099511628211L xor (cell.toLong() and 0xFFFFFFFFL)
        }
        return hash
    }
}

/**
 * Complete WFC solver. One instance per tile set; [solve] is re-entrant
 * in the sense that all search state is local to the call.
 */
public class BacktrackingWfc(
    public val tiles: List<WfcTile>,
    public val config: WfcSolverConfig = WfcSolverConfig(),
) {
    init {
        require(tiles.isNotEmpty()) { "WFC needs at least one tile" }
        require(tiles.size <= 64) { "WFC supports at most 64 tiles, got ${tiles.size}" }
        require(tiles.map { it.id }.distinct().size == tiles.size) { "duplicate tile id" }
    }

    private val indexById: Map<Int, Int> = tiles.mapIndexed { index, tile -> tile.id to index }.toMap()

    // support[direction][tileIndex] = mask of tiles that may sit in that
    // direction from tileIndex (touching sockets equal).
    private val support: Array<LongArray> =
        Array(4) { direction ->
            LongArray(tiles.size) { tileIndex ->
                var mask = 0L
                val socket = tiles[tileIndex].socket(direction)
                val opposite = (direction + 2) % 4
                for (other in tiles.indices) {
                    if (tiles[other].socket(opposite) == socket) {
                        mask = mask or (1L shl other)
                    }
                }
                mask
            }
        }

    private class TrailEntry(
        val cell: Int,
        val previousMask: Long,
    )

    private class Decision(
        val cell: Int,
        val remainingValues: ArrayDeque<Int>,
        val trailMark: Int,
        /** Decision indices that constrained this cell (conflict diagnostics). */
        val conflictSet: MutableSet<Int> = mutableSetOf(),
    )

    /**
     * Solves a [width] x [height] grid under [constraints]. [rng] drives
     * tie-breaking and value ordering; the same seed reproduces the same
     * tiling and the same search path.
     *
     * Complete backtracking search: propagation, nogoods and conflict
     * analysis are local closures over the shared domains/trail, which
     * is what keeps the search path (and its hash) deterministic.
     */
    @Suppress("CyclomaticComplexMethod")
    public fun solve(
        width: Int,
        height: Int,
        rng: DeterministicRng,
        constraints: WfcConstraints = WfcConstraints(),
    ): WfcSolveResult {
        require(width >= 1 && height >= 1) { "grid must be at least 1x1" }
        val cellCount = width * height
        val fullMask = if (tiles.size == 64) -1L else (1L shl tiles.size) - 1L
        val domains = LongArray(cellCount) { fullMask }
        val trail = mutableListOf<TrailEntry>()
        var nodes = 0
        var backtracks = 0
        var propagations = 0
        var nogoodHits = 0
        var maxDepth = 0
        val nogoods = mutableListOf<Set<Pair<Int, Int>>>()

        fun stats(): WfcSearchStats =
            WfcSearchStats(
                nodes = nodes,
                backtracks = backtracks,
                propagations = propagations,
                nogoodsLearned = nogoods.size,
                nogoodHits = nogoodHits,
                maxDepth = maxDepth,
            )

        fun result(status: WfcSolveStatus): WfcSolveResult {
            val cells =
                if (status == WfcSolveStatus.SOLVED) {
                    IntArray(cellCount) { cell -> tiles[domains[cell].countTrailingZeroBits()].id }
                } else {
                    IntArray(cellCount) { -1 }
                }
            return WfcSolveResult(status, width, height, cells, stats())
        }

        // ---- initial domains from pins and border rule ----
        for ((position, tileId) in constraints.fixedCells) {
            val (x, y) = position
            require(x in 0 until width && y in 0 until height) { "fixed cell out of range" }
            val index =
                indexById[tileId]
                    ?: throw IllegalArgumentException("unknown fixed tile $tileId")
            domains[y * width + x] = 1L shl index
        }
        val border = constraints.borderSocket
        if (border != null) {
            for (y in 0 until height) {
                for (x in 0 until width) {
                    var mask = domains[y * width + x]
                    for (tileIndex in tiles.indices) {
                        val tile = tiles[tileIndex]
                        val violates =
                            (y == 0 && tile.northSocket != border) ||
                                (y == height - 1 && tile.southSocket != border) ||
                                (x == 0 && tile.westSocket != border) ||
                                (x == width - 1 && tile.eastSocket != border)
                        if (violates) mask = mask and (1L shl tileIndex).inv()
                    }
                    domains[y * width + x] = mask
                    if (mask == 0L) return result(WfcSolveStatus.UNSATISFIABLE)
                }
            }
        }
        // Symmetry: mirrored cells share a domain from the start; the
        // propagator keeps them equal by intersecting on assignment.
        val mirrorOf =
            IntArray(cellCount) { cell ->
                val x = cell % width
                val y = cell / width
                val mx = if (constraints.mirrorX) width - 1 - x else x
                val my = if (constraints.mirrorY) height - 1 - y else y
                my * width + mx
            }
        if (constraints.mirrorX || constraints.mirrorY) {
            for (cell in 0 until cellCount) {
                val mirror = mirrorOf[cell]
                val intersection = domains[cell] and domains[mirror]
                if (intersection == 0L) return result(WfcSolveStatus.UNSATISFIABLE)
                domains[cell] = intersection
                domains[mirror] = intersection
            }
        }

        // ---- propagation (arc consistency + count bounds + symmetry) ----
        fun assignedCount(tileIndex: Int): Int {
            val bit = 1L shl tileIndex
            var count = 0
            for (domain in domains) if (domain == bit) count++
            return count
        }

        fun possibleCount(tileIndex: Int): Int {
            val bit = 1L shl tileIndex
            var count = 0
            for (domain in domains) if (domain and bit != 0L) count++
            return count
        }

        /**
         * Propagates from [queue]; returns the wiped cell index or -1.
         * Every domain change is trailed for undo.
         */
        fun propagate(queue: ArrayDeque<Int>): Int {
            val inQueue = BooleanArray(cellCount)
            for (cell in queue) inQueue[cell] = true
            while (queue.isNotEmpty()) {
                val cell = queue.removeFirst()
                inQueue[cell] = false
                propagations++
                val x = cell % width
                val y = cell / width
                // Symmetry partner must keep the identical domain.
                val mirror = mirrorOf[cell]
                if (mirror != cell && domains[mirror] != domains[cell]) {
                    val intersection = domains[mirror] and domains[cell]
                    if (intersection == 0L) return mirror
                    if (intersection != domains[mirror]) {
                        trail.add(TrailEntry(mirror, domains[mirror]))
                        domains[mirror] = intersection
                        if (!inQueue[mirror]) {
                            queue.add(mirror)
                            inQueue[mirror] = true
                        }
                    }
                    if (intersection != domains[cell]) {
                        trail.add(TrailEntry(cell, domains[cell]))
                        domains[cell] = intersection
                    }
                }
                for (direction in 0..3) {
                    val nx = x + DIRECTION_X[direction]
                    val ny = y + DIRECTION_Y[direction]
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val neighbour = ny * width + nx
                    // Union of support masks of remaining values.
                    var allowed = 0L
                    var remaining = domains[cell]
                    while (remaining != 0L) {
                        val tileIndex = remaining.countTrailingZeroBits()
                        allowed = allowed or support[direction][tileIndex]
                        remaining = remaining and (remaining - 1)
                    }
                    val newMask = domains[neighbour] and allowed
                    if (newMask == 0L) return neighbour
                    if (newMask != domains[neighbour]) {
                        trail.add(TrailEntry(neighbour, domains[neighbour]))
                        domains[neighbour] = newMask
                        if (!inQueue[neighbour]) {
                            queue.add(neighbour)
                            inQueue[neighbour] = true
                        }
                    }
                }
            }
            // Count bounds: exact/min/max pruning.
            for ((tileId, exact) in constraints.exactCounts) {
                val tileIndex = indexById[tileId] ?: continue
                if (assignedCount(tileIndex) > exact) return firstCellWith(tileIndex, domains)
                if (possibleCount(tileIndex) < exact) return firstCellWith(tileIndex, domains)
                if (assignedCount(tileIndex) == exact) {
                    val bit = 1L shl tileIndex
                    for (cell in 0 until cellCount) {
                        if (domains[cell] != bit && domains[cell] and bit != 0L) {
                            trail.add(TrailEntry(cell, domains[cell]))
                            domains[cell] = domains[cell] and bit.inv()
                            if (domains[cell] == 0L) return cell
                        }
                    }
                }
            }
            for ((tileId, minimum) in constraints.minCounts) {
                val tileIndex = indexById[tileId] ?: continue
                if (possibleCount(tileIndex) < minimum) return firstCellWith(tileIndex, domains)
            }
            for ((tileId, maximum) in constraints.maxCounts) {
                val tileIndex = indexById[tileId] ?: continue
                if (assignedCount(tileIndex) > maximum) return firstCellWith(tileIndex, domains)
                if (assignedCount(tileIndex) == maximum) {
                    val bit = 1L shl tileIndex
                    for (cell in 0 until cellCount) {
                        if (domains[cell] != bit && domains[cell] and bit != 0L) {
                            trail.add(TrailEntry(cell, domains[cell]))
                            domains[cell] = domains[cell] and bit.inv()
                            if (domains[cell] == 0L) return cell
                        }
                    }
                }
            }
            return -1
        }

        fun undoTo(mark: Int) {
            while (trail.size > mark) {
                val entry = trail.removeAt(trail.lastIndex)
                domains[entry.cell] = entry.previousMask
            }
        }

        fun selectCell(): Int {
            var best = -1
            var bestEntropy = Float.POSITIVE_INFINITY
            var bestOptions = Int.MAX_VALUE
            for (cell in 0 until cellCount) {
                val options = domains[cell].countOneBits()
                if (options <= 1) continue
                // MRV first, weighted entropy as tie-break.
                var weightSum = 0f
                var weightedLogSum = 0f
                var remaining = domains[cell]
                while (remaining != 0L) {
                    val tileIndex = remaining.countTrailingZeroBits()
                    val weight = tiles[tileIndex].weight
                    weightSum += weight
                    weightedLogSum += weight * ln(weight)
                    remaining = remaining and (remaining - 1)
                }
                val entropy = ln(weightSum) - weightedLogSum / weightSum
                val jittered = entropy + rng.nextFloat() * 1e-4f
                if (options < bestOptions || (options == bestOptions && jittered < bestEntropy)) {
                    best = cell
                    bestOptions = options
                    bestEntropy = jittered
                }
            }
            return best
        }

        fun orderedValues(mask: Long): ArrayDeque<Int> {
            // Weighted random order without replacement (Efraimidis-Spirakis
            // keys): heavier tiles tend to be tried first.
            val scored = mutableListOf<Pair<Float, Int>>()
            var remaining = mask
            while (remaining != 0L) {
                val tileIndex = remaining.countTrailingZeroBits()
                val roll = max(1e-9f, rng.nextFloat())
                val key = roll.toDouble().pow(1.0 / tiles[tileIndex].weight)
                scored.add(key.toFloat() to tileIndex)
                remaining = remaining and (remaining - 1)
            }
            scored.sortByDescending { it.first }
            return ArrayDeque(scored.map { it.second })
        }

        fun currentAssignments(decisions: List<Decision>): Set<Pair<Int, Int>> =
            decisions
                .map { decision ->
                    val domain = domains[decision.cell]
                    decision.cell to if (domain.countOneBits() == 1) domain.countTrailingZeroBits() else -1
                }.filter { it.second >= 0 }
                .toSet()

        // Initial propagation from every constrained cell.
        val initialQueue = ArrayDeque<Int>()
        for (cell in 0 until cellCount) {
            if (domains[cell].countOneBits() == 1) initialQueue.add(cell)
        }
        if (border != null || constraints.mirrorX || constraints.mirrorY) {
            for (cell in 0 until cellCount) {
                if (cell !in initialQueue) initialQueue.add(cell)
            }
        }
        if (propagate(initialQueue) >= 0) {
            return result(WfcSolveStatus.UNSATISFIABLE)
        }
        trail.clear()

        val decisions = mutableListOf<Decision>()

        // Places the next untried value of the top decision; false when
        // the decision is exhausted (caller then unwinds one level).
        fun advanceTop(): Boolean {
            val decision = decisions.last()
            while (decision.remainingValues.isNotEmpty()) {
                if (nodes >= config.nodeBudget) return false
                nodes++
                val value = decision.remainingValues.removeFirst()
                undoTo(decision.trailMark)
                trail.add(TrailEntry(decision.cell, domains[decision.cell]))
                domains[decision.cell] = 1L shl value
                if (config.learnNogoods && nogoods.isNotEmpty()) {
                    val assignments = currentAssignments(decisions)
                    if (nogoods.any { nogood -> assignments.containsAll(nogood) }) {
                        nogoodHits++
                        continue
                    }
                }
                val queue = ArrayDeque<Int>()
                queue.add(decision.cell)
                val conflict = propagate(queue)
                if (conflict < 0) return true
                if (config.learnNogoods && config.maxNogoods > 0) {
                    val assignments = currentAssignments(decisions)
                    // Sound nogood: the full partial assignment. Any
                    // superset containing it propagates to the same wipe.
                    val relevant = assignments
                    if (relevant.isNotEmpty() && relevant !in nogoods) {
                        nogoods.add(relevant)
                        if (nogoods.size > config.maxNogoods) nogoods.removeAt(0)
                    }
                }
                if (config.recordConflicts) {
                    for ((index, earlier) in decisions.withIndex()) {
                        if (index == decisions.lastIndex) continue
                        if (manhattan(earlier.cell, conflict, width) <= 1) {
                            decision.conflictSet.add(index)
                        }
                    }
                }
            }
            undoTo(decision.trailMark)
            return false
        }

        // Chronological unwind: pop exhausted decisions until one can
        // advance. Conflict sets are recorded for diagnostics/nogoods;
        // unwinding stays chronological so completeness never depends on
        // conflict-set accuracy.
        fun unwind(): Boolean {
            while (decisions.isNotEmpty()) {
                if (nodes >= config.nodeBudget) return false
                val exhausted = decisions.removeAt(decisions.lastIndex)
                undoTo(exhausted.trailMark)
                backtracks++
                if (decisions.isEmpty()) return false
                if (advanceTop()) return true
            }
            return false
        }

        while (true) {
            if (nodes >= config.nodeBudget) return result(WfcSolveStatus.BUDGET_EXHAUSTED)
            val cell = selectCell()
            if (cell < 0) {
                val exactOk =
                    constraints.exactCounts.all { (tileId, exact) ->
                        val tileIndex = indexById[tileId]
                        tileIndex != null && assignedCount(tileIndex) == exact
                    }
                val minOk =
                    constraints.minCounts.all { (tileId, minimum) ->
                        val tileIndex = indexById[tileId]
                        tileIndex != null && assignedCount(tileIndex) >= minimum
                    }
                if (exactOk && minOk) return result(WfcSolveStatus.SOLVED)
                if (!unwind()) {
                    return if (nodes >= config.nodeBudget) {
                        result(WfcSolveStatus.BUDGET_EXHAUSTED)
                    } else {
                        result(WfcSolveStatus.UNSATISFIABLE)
                    }
                }
                continue
            }
            decisions.add(
                Decision(
                    cell = cell,
                    remainingValues = orderedValues(domains[cell]),
                    trailMark = trail.size,
                ),
            )
            maxDepth = max(maxDepth, decisions.size)
            if (!advanceTop()) {
                if (!unwind()) {
                    return if (nodes >= config.nodeBudget) {
                        result(WfcSolveStatus.BUDGET_EXHAUSTED)
                    } else {
                        result(WfcSolveStatus.UNSATISFIABLE)
                    }
                }
            }
        }
    }

    private fun firstCellWith(
        tileIndex: Int,
        domains: LongArray,
    ): Int {
        val bit = 1L shl tileIndex
        for (cell in domains.indices) {
            if (domains[cell] and bit != 0L) return cell
        }
        return 0
    }

    private fun manhattan(
        a: Int,
        b: Int,
        width: Int,
    ): Int {
        val ax = a % width
        val ay = a / width
        val bx = b % width
        val by = b / width
        return kotlin.math.abs(ax - bx) + kotlin.math.abs(ay - by)
    }

    private companion object {
        private val DIRECTION_X = intArrayOf(0, 1, 0, -1)
        private val DIRECTION_Y = intArrayOf(-1, 0, 1, 0)
    }
}

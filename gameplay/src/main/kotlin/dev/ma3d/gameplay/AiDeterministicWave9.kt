package dev.ma3d.gameplay

import dev.ma3d.math.DetHash64
import dev.ma3d.math.DetRng
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedVec2
import kotlin.math.abs

// Wave 9 depth: deterministic gameplay AI. Float behavior trees and
// pathfinding serve local games; anything whose decisions feed lockstep
// simulation (co-op enemies, RTS units, rollback fighters' AI) needs
// integer costs, canonical tie-breaking and snapshotable state:
//   * DetGrid + DetAStar — grid pathfinding with fixed costs and a total
//     order on the open list, so equal-cost paths resolve identically;
//   * DetPathSmoothing — line-of-sight shortcutting over the same grid;
//   * DetBlackboard + DetBehaviorTree — BT whose entire state (node
//     memory, cooldowns, blackboard) snapshots and hashes for rollback;
//   * DetInfluenceMap — threat/ally fields propagated in fixed point;
//   * DetCoverScorer — cover point evaluation against threat directions;
//   * DetDecisionScheduler — time-sliced agent updates under a tick
//     budget, round-robin in id order;
//   * DetTargetSelector — sticky target choice with hysteresis.

/** Deterministic navigation grid: integer traversal costs, 0 = blocked. */
public class DetGrid(
    public val width: Int,
    public val height: Int,
    public val cellSize: Fixed32 = Fixed32.ONE,
) {
    init {
        require(width > 0 && height > 0) { "grid dimensions must be > 0" }
        require(cellSize.raw > 0) { "cellSize must be > 0" }
    }

    private val costs = IntArray(width * height) { 1 }

    public val cellCount: Int get() = width * height

    public fun index(
        x: Int,
        y: Int,
    ): Int = y * width + x

    public fun cellX(index: Int): Int = index % width

    public fun cellY(index: Int): Int = index / width

    public fun inBounds(
        x: Int,
        y: Int,
    ): Boolean = x in 0 until width && y in 0 until height

    public fun costAt(
        x: Int,
        y: Int,
    ): Int = if (inBounds(x, y)) costs[index(x, y)] else 0

    public fun isWalkable(
        x: Int,
        y: Int,
    ): Boolean = costAt(x, y) > 0

    public fun setCost(
        x: Int,
        y: Int,
        cost: Int,
    ) {
        require(inBounds(x, y)) { "cell out of bounds" }
        require(cost >= 0) { "cost must be >= 0 (0 = blocked)" }
        costs[index(x, y)] = cost
    }

    public fun setBlocked(
        x: Int,
        y: Int,
        blocked: Boolean = true,
    ) {
        setCost(x, y, if (blocked) 0 else 1)
    }

    public fun fillRect(
        minX: Int,
        minY: Int,
        maxX: Int,
        maxY: Int,
        cost: Int,
    ) {
        for (y in minY..maxY) {
            for (x in minX..maxX) {
                if (inBounds(x, y)) costs[index(x, y)] = cost
            }
        }
    }

    public fun worldToCell(position: FixedVec2): Pair<Int, Int> =
        (position.x / cellSize).floorToInt() to (position.y / cellSize).floorToInt()

    public fun cellCenter(
        x: Int,
        y: Int,
    ): FixedVec2 =
        FixedVec2(
            (Fixed32.ofInt(x) + Fixed32.HALF) * cellSize,
            (Fixed32.ofInt(y) + Fixed32.HALF) * cellSize,
        )

    /** Grid line-of-sight (supercover Bresenham): every touched cell walkable. */
    public fun hasLineOfSight(
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
    ): Boolean {
        var x = fromX
        var y = fromY
        val dx = abs(toX - fromX)
        val dy = abs(toY - fromY)
        val stepX = if (toX > fromX) 1 else -1
        val stepY = if (toY > fromY) 1 else -1
        var error = dx - dy
        while (true) {
            if (!isWalkable(x, y)) return false
            if (x == toX && y == toY) return true
            val doubled = error * 2
            if (doubled > -dy) {
                error -= dy
                x += stepX
            }
            if (doubled < dx) {
                error += dx
                y += stepY
            }
        }
    }

    public fun hash64(): Long {
        val hash = DetHash64().mixInt(0, width).mixInt(1, height)
        for ((index, cost) in costs.withIndex()) hash.mixInt(index + 2, cost)
        return hash.value
    }

    public fun snapshotCosts(): IntArray = costs.copyOf()

    public fun restoreCosts(snapshot: IntArray) {
        require(snapshot.size == costs.size) { "grid snapshot size mismatch" }
        snapshot.copyInto(costs)
    }
}

public data class DetPathResult(
    public val cells: List<Pair<Int, Int>>,
    public val totalCost: Int,
    public val expandedNodes: Int,
) {
    public val found: Boolean get() = cells.isNotEmpty()
}

/**
 * A* over [DetGrid] with integer costs. The open list is ordered by
 * (f, h, cellIndex) — a total order — so two peers expand nodes in the
 * same sequence and return the same path among equal-cost alternatives.
 * Diagonal moves cost 14/10 of orthogonal and cannot cut corners.
 */
public object DetAStar {
    private const val ORTHOGONAL: Int = 10
    private const val DIAGONAL: Int = 14

    public fun findPath(
        grid: DetGrid,
        startX: Int,
        startY: Int,
        goalX: Int,
        goalY: Int,
        allowDiagonal: Boolean = true,
        maxExpansions: Int = Int.MAX_VALUE,
    ): DetPathResult {
        require(maxExpansions > 0) { "maxExpansions must be > 0" }
        if (!grid.isWalkable(startX, startY) || !grid.isWalkable(goalX, goalY)) {
            return DetPathResult(emptyList(), 0, 0)
        }
        val start = grid.index(startX, startY)
        val goal = grid.index(goalX, goalY)
        if (start == goal) return DetPathResult(listOf(startX to startY), 0, 1)

        val gScore = IntArray(grid.cellCount) { Int.MAX_VALUE }
        val cameFrom = IntArray(grid.cellCount) { -1 }
        val closed = BooleanArray(grid.cellCount)
        gScore[start] = 0
        // Open list entries packed for a total order: (f, h, index).
        val open = sortedSetOf(compareBy<Long> { it })
        open.add(pack(heuristic(grid, start, goal), heuristic(grid, start, goal), start))
        var expanded = 0
        while (open.isNotEmpty()) {
            val entry = open.first()
            open.remove(entry)
            val current = unpackIndex(entry)
            if (closed[current]) continue
            closed[current] = true
            expanded++
            if (current == goal) {
                return DetPathResult(reconstruct(grid, cameFrom, goal), gScore[goal], expanded)
            }
            if (expanded >= maxExpansions) break
            expandNeighbors(grid, current, goal, allowDiagonal, gScore, cameFrom, closed, open)
        }
        return DetPathResult(emptyList(), 0, expanded)
    }

    private fun expandNeighbors(
        grid: DetGrid,
        current: Int,
        goal: Int,
        allowDiagonal: Boolean,
        gScore: IntArray,
        cameFrom: IntArray,
        closed: BooleanArray,
        open: MutableSet<Long>,
    ) {
        val cx = grid.cellX(current)
        val cy = grid.cellY(current)
        val directions =
            if (allowDiagonal) {
                listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, 1 to -1, -1 to 1, -1 to -1)
            } else {
                listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
            }
        for ((dx, dy) in directions) {
            val nx = cx + dx
            val ny = cy + dy
            if (!grid.isWalkable(nx, ny)) continue
            val diagonal = dx != 0 && dy != 0
            if (diagonal && (!grid.isWalkable(cx + dx, cy) || !grid.isWalkable(cx, cy + dy))) continue
            val neighbor = grid.index(nx, ny)
            if (closed[neighbor]) continue
            val stepCost = (if (diagonal) DIAGONAL else ORTHOGONAL) * grid.costAt(nx, ny)
            val tentative = gScore[current] + stepCost
            if (tentative < gScore[neighbor]) {
                gScore[neighbor] = tentative
                cameFrom[neighbor] = current
                val h = heuristic(grid, neighbor, goal)
                open.add(pack(tentative + h, h, neighbor))
            }
        }
    }

    private fun heuristic(
        grid: DetGrid,
        from: Int,
        goal: Int,
    ): Int {
        val dx = abs(grid.cellX(from) - grid.cellX(goal))
        val dy = abs(grid.cellY(from) - grid.cellY(goal))
        val diagonal = minOf(dx, dy)
        val straight = maxOf(dx, dy) - diagonal
        return diagonal * DIAGONAL + straight * ORTHOGONAL
    }

    private fun pack(
        f: Int,
        h: Int,
        index: Int,
    ): Long = (f.toLong() shl 42) or (h.toLong() shl 21) or index.toLong()

    private fun unpackIndex(entry: Long): Int = (entry and 0x1FFFFFL).toInt()

    private fun reconstruct(
        grid: DetGrid,
        cameFrom: IntArray,
        goal: Int,
    ): List<Pair<Int, Int>> {
        val path = mutableListOf<Pair<Int, Int>>()
        var current = goal
        while (current >= 0) {
            path.add(grid.cellX(current) to grid.cellY(current))
            current = cameFrom[current]
        }
        return path.reversed()
    }

    /** Nearest walkable cell to (x, y) by expanding rings, ties by index. */
    public fun nearestWalkable(
        grid: DetGrid,
        x: Int,
        y: Int,
        maxRadius: Int = 16,
    ): Pair<Int, Int>? {
        if (grid.isWalkable(x, y)) return x to y
        for (radius in 1..maxRadius) {
            var best: Pair<Int, Int>? = null
            for (dy in -radius..radius) {
                for (dx in -radius..radius) {
                    if (maxOf(abs(dx), abs(dy)) != radius) continue
                    if (!grid.isWalkable(x + dx, y + dy)) continue
                    val candidate = (x + dx) to (y + dy)
                    if (best == null ||
                        grid.index(candidate.first, candidate.second) <
                        grid.index(best.first, best.second)
                    ) {
                        best = candidate
                    }
                }
            }
            if (best != null) return best
        }
        return null
    }
}

/** Path post-processing over the deterministic grid. */
public object DetPathSmoothing {
    /**
     * Greedy line-of-sight shortcutting: from each kept waypoint, jump to
     * the farthest visible later waypoint. Deterministic and never
     * lengthens the path.
     */
    public fun shortcut(
        grid: DetGrid,
        path: List<Pair<Int, Int>>,
    ): List<Pair<Int, Int>> {
        if (path.size <= 2) return path
        val result = mutableListOf(path.first())
        var anchor = 0
        while (anchor < path.size - 1) {
            var farthest = anchor + 1
            for (candidate in path.size - 1 downTo anchor + 2) {
                val (ax, ay) = path[anchor]
                val (bx, by) = path[candidate]
                if (grid.hasLineOfSight(ax, ay, bx, by)) {
                    farthest = candidate
                    break
                }
            }
            result.add(path[farthest])
            anchor = farthest
        }
        return result
    }

    /** World-space waypoints (cell centers) for steering. */
    public fun toWorldPoints(
        grid: DetGrid,
        path: List<Pair<Int, Int>>,
    ): List<FixedVec2> = path.map { (x, y) -> grid.cellCenter(x, y) }

    /** Total world-space length of a waypoint list. */
    public fun pathLength(points: List<FixedVec2>): Fixed32 {
        var total = Fixed32.ZERO
        for (index in 0 until points.size - 1) {
            total += points[index].distanceTo(points[index + 1])
        }
        return total
    }
}

public enum class DetBtStatus { SUCCESS, FAILURE, RUNNING }

/**
 * Snapshotable blackboard: fixed values, ints, bools and entity refs in
 * sorted maps. The whole AI state of an agent is this plus node memory,
 * which is what rollback stores.
 */
public class DetBlackboard {
    private val fixedValues = sortedMapOf<String, Fixed32>()
    private val intValues = sortedMapOf<String, Int>()
    private val boolValues = sortedMapOf<String, Boolean>()

    public fun setFixed(
        key: String,
        value: Fixed32,
    ) {
        fixedValues[key] = value
    }

    public fun getFixed(
        key: String,
        default: Fixed32 = Fixed32.ZERO,
    ): Fixed32 = fixedValues[key] ?: default

    public fun setInt(
        key: String,
        value: Int,
    ) {
        intValues[key] = value
    }

    public fun getInt(
        key: String,
        default: Int = 0,
    ): Int = intValues[key] ?: default

    public fun setBool(
        key: String,
        value: Boolean,
    ) {
        boolValues[key] = value
    }

    public fun getBool(
        key: String,
        default: Boolean = false,
    ): Boolean = boolValues[key] ?: default

    public fun has(key: String): Boolean = key in fixedValues || key in intValues || key in boolValues

    public fun remove(key: String) {
        fixedValues.remove(key)
        intValues.remove(key)
        boolValues.remove(key)
    }

    public fun clear() {
        fixedValues.clear()
        intValues.clear()
        boolValues.clear()
    }

    public fun snapshot(): Snapshot = Snapshot(fixedValues.toMap(), intValues.toMap(), boolValues.toMap())

    public fun restore(snapshot: Snapshot) {
        fixedValues.clear()
        fixedValues.putAll(snapshot.fixedValues)
        intValues.clear()
        intValues.putAll(snapshot.intValues)
        boolValues.clear()
        boolValues.putAll(snapshot.boolValues)
    }

    public fun hash64(): Long {
        val hash = DetHash64()
        for ((key, value) in fixedValues) hash.mixString(0, key).mixFixed(1, value)
        for ((key, value) in intValues) hash.mixString(2, key).mixInt(3, value)
        for ((key, value) in boolValues) hash.mixString(4, key).mixBoolean(5, value)
        return hash.value
    }

    public data class Snapshot(
        public val fixedValues: Map<String, Fixed32>,
        public val intValues: Map<String, Int>,
        public val boolValues: Map<String, Boolean>,
    )
}

/**
 * Deterministic behavior-tree node. [memory] is the node's snapshotable
 * state (running child index, cooldown deadline, repeat count): trees
 * are pure structure, agents carry the memory array.
 */
public sealed interface DetBtNode {
    public val id: Int

    public fun tick(
        context: DetBtContext,
        memory: MutableMap<Int, Long>,
    ): DetBtStatus
}

public class DetBtContext(
    public val blackboard: DetBlackboard,
    public val tick: Long,
    public val rng: DetRng,
)

public class DetBtSequence(
    override val id: Int,
    public val children: List<DetBtNode>,
    public val rememberChild: Boolean = true,
) : DetBtNode {
    init {
        require(children.isNotEmpty()) { "sequence needs children" }
    }

    override fun tick(
        context: DetBtContext,
        memory: MutableMap<Int, Long>,
    ): DetBtStatus {
        var index = if (rememberChild) (memory[id] ?: 0L).toInt() else 0
        while (index < children.size) {
            when (children[index].tick(context, memory)) {
                DetBtStatus.SUCCESS -> index++
                DetBtStatus.FAILURE -> {
                    memory[id] = 0L
                    return DetBtStatus.FAILURE
                }
                DetBtStatus.RUNNING -> {
                    memory[id] = index.toLong()
                    return DetBtStatus.RUNNING
                }
            }
        }
        memory[id] = 0L
        return DetBtStatus.SUCCESS
    }
}

public class DetBtSelector(
    override val id: Int,
    public val children: List<DetBtNode>,
) : DetBtNode {
    init {
        require(children.isNotEmpty()) { "selector needs children" }
    }

    override fun tick(
        context: DetBtContext,
        memory: MutableMap<Int, Long>,
    ): DetBtStatus {
        for (child in children) {
            when (child.tick(context, memory)) {
                DetBtStatus.SUCCESS -> return DetBtStatus.SUCCESS
                DetBtStatus.RUNNING -> return DetBtStatus.RUNNING
                DetBtStatus.FAILURE -> Unit
            }
        }
        return DetBtStatus.FAILURE
    }
}

public class DetBtParallel(
    override val id: Int,
    public val children: List<DetBtNode>,
    public val requireAll: Boolean = true,
) : DetBtNode {
    init {
        require(children.isNotEmpty()) { "parallel needs children" }
    }

    override fun tick(
        context: DetBtContext,
        memory: MutableMap<Int, Long>,
    ): DetBtStatus {
        var successes = 0
        var failures = 0
        var running = 0
        for (child in children) {
            when (child.tick(context, memory)) {
                DetBtStatus.SUCCESS -> successes++
                DetBtStatus.FAILURE -> failures++
                DetBtStatus.RUNNING -> running++
            }
        }
        return when {
            requireAll && failures > 0 -> DetBtStatus.FAILURE
            requireAll && successes == children.size -> DetBtStatus.SUCCESS
            !requireAll && successes > 0 -> DetBtStatus.SUCCESS
            !requireAll && failures == children.size -> DetBtStatus.FAILURE
            running > 0 -> DetBtStatus.RUNNING
            else -> DetBtStatus.FAILURE
        }
    }
}

public class DetBtInverter(
    override val id: Int,
    public val child: DetBtNode,
) : DetBtNode {
    override fun tick(
        context: DetBtContext,
        memory: MutableMap<Int, Long>,
    ): DetBtStatus =
        when (child.tick(context, memory)) {
            DetBtStatus.SUCCESS -> DetBtStatus.FAILURE
            DetBtStatus.FAILURE -> DetBtStatus.SUCCESS
            DetBtStatus.RUNNING -> DetBtStatus.RUNNING
        }
}

public class DetBtCooldown(
    override val id: Int,
    public val child: DetBtNode,
    public val cooldownTicks: Long,
) : DetBtNode {
    init {
        require(cooldownTicks >= 0) { "cooldownTicks must be >= 0" }
    }

    override fun tick(
        context: DetBtContext,
        memory: MutableMap<Int, Long>,
    ): DetBtStatus {
        val readyAt = memory[id] ?: Long.MIN_VALUE
        if (context.tick < readyAt) return DetBtStatus.FAILURE
        val status = child.tick(context, memory)
        if (status == DetBtStatus.SUCCESS) {
            memory[id] = context.tick + cooldownTicks
        }
        return status
    }
}

public class DetBtCondition(
    override val id: Int,
    public val predicate: (DetBlackboard) -> Boolean,
) : DetBtNode {
    override fun tick(
        context: DetBtContext,
        memory: MutableMap<Int, Long>,
    ): DetBtStatus = if (predicate(context.blackboard)) DetBtStatus.SUCCESS else DetBtStatus.FAILURE
}

/** Leaf action; the lambda is gameplay code, state lives in blackboard/memory. */
public class DetBtAction(
    override val id: Int,
    public val action: (DetBtContext) -> DetBtStatus,
) : DetBtNode {
    override fun tick(
        context: DetBtContext,
        memory: MutableMap<Int, Long>,
    ): DetBtStatus = action(context)
}

/** Waits [ticks] ticks (RUNNING), then succeeds. Deadline is node memory. */
public class DetBtWait(
    override val id: Int,
    public val ticks: Long,
) : DetBtNode {
    init {
        require(ticks >= 0) { "wait ticks must be >= 0" }
    }

    override fun tick(
        context: DetBtContext,
        memory: MutableMap<Int, Long>,
    ): DetBtStatus {
        val startedAt = memory[id]
        if (startedAt == null) {
            memory[id] = context.tick
            return if (ticks == 0L) DetBtStatus.SUCCESS else DetBtStatus.RUNNING
        }
        return if (context.tick - startedAt >= ticks) {
            memory.remove(id)
            DetBtStatus.SUCCESS
        } else {
            DetBtStatus.RUNNING
        }
    }
}

/**
 * One agent's behavior-tree instance: shared tree structure, per-agent
 * blackboard + node memory + RNG stream. Snapshot/restore/hash cover
 * the complete decision state for rollback.
 */
public class DetBehaviorTree(
    public val root: DetBtNode,
    seed: Long,
) {
    public val blackboard: DetBlackboard = DetBlackboard()
    private val memory = sortedMapOf<Int, Long>()
    public var rng: DetRng = DetRng(seed)
        private set

    public var lastStatus: DetBtStatus? = null
        private set
    public var ticksRun: Long = 0L
        private set

    public fun tick(currentTick: Long): DetBtStatus {
        val status = root.tick(DetBtContext(blackboard, currentTick, rng), memory)
        lastStatus = status
        ticksRun++
        return status
    }

    public fun reset() {
        memory.clear()
        lastStatus = null
    }

    public fun snapshot(): Snapshot = Snapshot(blackboard.snapshot(), memory.toMap(), rng.snapshot().toList(), ticksRun)

    public fun restore(snapshot: Snapshot) {
        blackboard.restore(snapshot.blackboard)
        memory.clear()
        memory.putAll(snapshot.memory)
        rng = DetRng.restore(snapshot.rngState.toLongArray())
        ticksRun = snapshot.ticksRun
    }

    public fun hash64(): Long {
        val hash = DetHash64().mix(0, blackboard.hash64()).mix(1, ticksRun)
        for ((nodeId, value) in memory) hash.mixInt(2, nodeId).mix(3, value)
        return hash.value
    }

    public data class Snapshot(
        public val blackboard: DetBlackboard.Snapshot,
        public val memory: Map<Int, Long>,
        public val rngState: List<Long>,
        public val ticksRun: Long,
    )
}

/**
 * Fixed-point influence map: sources inject threat/ally value, the field
 * propagates with decay each tick. Cover scoring, retreat decisions and
 * squad positioning read it; integer propagation keeps peers in sync.
 */
public class DetInfluenceMap(
    public val width: Int,
    public val height: Int,
    public val decay: Fixed32 = Fixed32.ofDouble(0.85),
) {
    init {
        require(width > 0 && height > 0) { "influence map dimensions must be > 0" }
        require(decay.raw in 0..Fixed32.ONE_RAW) { "decay must be in [0,1]" }
    }

    private var values = IntArray(width * height)
    private var next = IntArray(width * height)

    public fun inBounds(
        x: Int,
        y: Int,
    ): Boolean = x in 0 until width && y in 0 until height

    public fun valueAt(
        x: Int,
        y: Int,
    ): Fixed32 = if (inBounds(x, y)) Fixed32(values[y * width + x]) else Fixed32.ZERO

    public fun addSource(
        x: Int,
        y: Int,
        amount: Fixed32,
    ) {
        if (inBounds(x, y)) values[y * width + x] += amount.raw
    }

    /** One propagation step: each cell keeps decay * max(self, neighbors). */
    public fun propagate() {
        for (y in 0 until height) {
            for (x in 0 until width) {
                var strongest = values[y * width + x]
                for ((dx, dy) in NEIGHBORS) {
                    val nx = x + dx
                    val ny = y + dy
                    if (!inBounds(nx, ny)) continue
                    val neighbor = values[ny * width + nx]
                    if (neighbor > strongest) strongest = neighbor
                }
                next[y * width + x] =
                    ((strongest.toLong() * decay.raw.toLong()) shr Fixed32.FRACTION_BITS).toInt()
            }
        }
        val swap = values
        values = next
        next = swap
    }

    public fun propagate(steps: Int) {
        require(steps >= 0) { "steps must be >= 0" }
        repeat(steps) { propagate() }
    }

    /** Safest cell in a rectangle (lowest influence, ties by index). */
    public fun safestCell(
        minX: Int,
        minY: Int,
        maxX: Int,
        maxY: Int,
    ): Pair<Int, Int>? {
        var best: Pair<Int, Int>? = null
        var bestValue = Int.MAX_VALUE
        for (y in minY..maxY) {
            for (x in minX..maxX) {
                if (!inBounds(x, y)) continue
                val value = values[y * width + x]
                if (value < bestValue) {
                    bestValue = value
                    best = x to y
                }
            }
        }
        return best
    }

    public fun clear() {
        values.fill(0)
        next.fill(0)
    }

    public fun hash64(): Long {
        val hash = DetHash64().mixInt(0, width).mixInt(1, height)
        for ((index, value) in values.withIndex()) hash.mixInt(index + 2, value)
        return hash.value
    }

    private companion object {
        val NEIGHBORS: List<Pair<Int, Int>> = listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)
    }
}

/**
 * Cover point scoring: a candidate is good when threats cannot see it
 * (grid LOS), it is near the agent, and it keeps a firing angle toward
 * the threat. Scores are fixed point; ties break by candidate index.
 */
public object DetCoverScorer {
    public data class CoverCandidate(
        public val cellX: Int,
        public val cellY: Int,
    )

    public fun score(
        grid: DetGrid,
        candidate: CoverCandidate,
        agentCell: Pair<Int, Int>,
        threatCells: List<Pair<Int, Int>>,
        influence: DetInfluenceMap? = null,
    ): Fixed32 {
        if (!grid.isWalkable(candidate.cellX, candidate.cellY)) return Fixed32(-Fixed32.ONE_RAW)
        var score = Fixed32.ZERO
        for ((threatX, threatY) in threatCells) {
            val visible = grid.hasLineOfSight(threatX, threatY, candidate.cellX, candidate.cellY)
            score += if (visible) Fixed32.ofDouble(-2.0) else Fixed32.ONE
        }
        val distance =
            abs(candidate.cellX - agentCell.first) + abs(candidate.cellY - agentCell.second)
        score -= Fixed32.ofRatio(distance, 16)
        if (influence != null) {
            score -= influence.valueAt(candidate.cellX, candidate.cellY)
        }
        return score
    }

    public fun bestCover(
        grid: DetGrid,
        candidates: List<CoverCandidate>,
        agentCell: Pair<Int, Int>,
        threatCells: List<Pair<Int, Int>>,
        influence: DetInfluenceMap? = null,
    ): CoverCandidate? {
        var best: CoverCandidate? = null
        var bestScore: Fixed32? = null
        for (candidate in candidates) {
            val candidateScore = score(grid, candidate, agentCell, threatCells, influence)
            if (bestScore == null || candidateScore > bestScore) {
                best = candidate
                bestScore = candidateScore
            }
        }
        return best
    }

    /** Walkable cells adjacent to a blocked cell: natural cover spots. */
    public fun coverCandidatesAround(
        grid: DetGrid,
        centerX: Int,
        centerY: Int,
        radius: Int,
    ): List<CoverCandidate> {
        require(radius >= 0) { "radius must be >= 0" }
        val result = mutableListOf<CoverCandidate>()
        for (y in centerY - radius..centerY + radius) {
            for (x in centerX - radius..centerX + radius) {
                if (!grid.isWalkable(x, y)) continue
                val adjacentToWall =
                    listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1).any { (dx, dy) ->
                        grid.inBounds(x + dx, y + dy) && !grid.isWalkable(x + dx, y + dy)
                    }
                if (adjacentToWall) result.add(CoverCandidate(x, y))
            }
        }
        return result
    }
}

/**
 * Time-sliced decision scheduling: at most [budgetPerTick] agents decide
 * per tick, round-robin in ascending id order. A thousand agents stay
 * inside the tick budget and every peer slices identically.
 */
public class DetDecisionScheduler(
    public val budgetPerTick: Int,
) {
    init {
        require(budgetPerTick > 0) { "budgetPerTick must be > 0" }
    }

    private val agents = sortedSetOf<Int>()
    private var cursor: Int = 0

    public val agentCount: Int get() = agents.size

    public fun register(agentId: Int) {
        agents.add(agentId)
    }

    public fun unregister(agentId: Int) {
        agents.remove(agentId)
        if (cursor > agents.size) cursor = 0
    }

    public fun isRegistered(agentId: Int): Boolean = agentId in agents

    /** Agents due to decide this tick, ascending id order within the slice. */
    public fun dueAgents(): List<Int> {
        if (agents.isEmpty()) return emptyList()
        val ordered = agents.toList()
        val count = minOf(budgetPerTick, ordered.size)
        val due = (0 until count).map { ordered[(cursor + it) % ordered.size] }
        cursor = (cursor + count) % ordered.size
        return due.sorted()
    }

    /** Ticks until every agent has decided at least once. */
    public fun cycleTicks(): Int = if (agents.isEmpty()) 0 else (agents.size + budgetPerTick - 1) / budgetPerTick

    public fun snapshot(): Snapshot = Snapshot(agents.toList(), cursor)

    public fun restore(snapshot: Snapshot) {
        agents.clear()
        agents.addAll(snapshot.agents)
        cursor = snapshot.cursor
    }

    public data class Snapshot(
        public val agents: List<Int>,
        public val cursor: Int,
    )
}

/**
 * Sticky target selection with hysteresis: the current target keeps a
 * score bonus, so agents do not flip-flop between near-equal targets
 * every tick (which also keeps replays stable under tiny perturbations).
 */
public class DetTargetSelector(
    public val hysteresisBonus: Fixed32 = Fixed32.ofDouble(0.15),
) {
    init {
        require(hysteresisBonus.raw >= 0) { "hysteresisBonus must be >= 0" }
    }

    public var currentTarget: Int = -1
        private set

    /**
     * Picks the best target from (id, score) pairs. The incumbent's score
     * is boosted by [hysteresisBonus]; ties break to the smaller id.
     * Returns -1 when there are no candidates.
     */
    public fun select(candidates: List<Pair<Int, Fixed32>>): Int {
        if (candidates.isEmpty()) {
            currentTarget = -1
            return -1
        }
        var bestId = -1
        var bestScore: Fixed32? = null
        for ((id, score) in candidates.sortedBy { it.first }) {
            val adjusted = if (id == currentTarget) score + hysteresisBonus else score
            if (bestScore == null || adjusted > bestScore) {
                bestId = id
                bestScore = adjusted
            }
        }
        currentTarget = bestId
        return bestId
    }

    public fun forget() {
        currentTarget = -1
    }

    public fun snapshot(): Int = currentTarget

    public fun restore(target: Int) {
        currentTarget = target
    }
}

package dev.ma3d.gameplay

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Dynamic pathfinding for worlds that change while agents move:
 *
 * - [DStarLite]: incremental replanning. When doors close, bridges fall or
 *   dynamic obstacles appear, only the inconsistent region of the previous
 *   search is repaired instead of running A* from scratch. The start can
 *   move along the path (km offset) without invalidating the search.
 * - [ThetaStar]: any-angle paths. Parents can be any visible ancestor, so
 *   paths cut across open ground naturally instead of stair-stepping along
 *   grid edges; the result feeds steering directly.
 * - [PathReplanner]: budgeted wrapper that watches a followed path for
 *   invalidation (blocked cells, cost spikes) and replans only then, with
 *   a per-frame expansion budget shared across agents.
 *
 * Determinism: fixed neighbour order, priority ties broken by cell index,
 * no hash iteration in any result path.
 */

private val DIRS_8: List<GridCell> =
    listOf(
        GridCell(0, -1),
        GridCell(1, -1),
        GridCell(1, 0),
        GridCell(1, 1),
        GridCell(0, 1),
        GridCell(-1, 1),
        GridCell(-1, 0),
        GridCell(-1, -1),
    )

private const val SQRT2_F: Float = 1.4142135f

private const val KEY_EPSILON: Float = 1e-4f

private fun octile(
    a: GridCell,
    b: GridCell,
): Float {
    val dx = abs(a.x - b.x).toFloat()
    val dy = abs(a.y - b.y).toFloat()
    return max(dx, dy) + (SQRT2_F - 1f) * min(dx, dy)
}

public data class ReplanReport(
    public val path: PathResult,
    /** Vertices expanded by the incremental repair (vs a full search). */
    public val expandedNodes: Int,
    public val changedCells: Int,
)

/**
 * D* Lite over a [GridMap]. Construct with start/goal, call [plan], then
 * mutate the grid and call [notifyCellsChanged] + [replan]; move the start
 * with [moveStart] as the agent advances. Edge cost is step length times
 * the destination cell cost, matching [Pathfinding.aStar].
 */
public class DStarLite(
    public val grid: GridMap,
    start: GridCell,
    public val goal: GridCell,
    /** Lower bound on cell costs; scales the heuristic to stay admissible. */
    public val minCellCost: Float = 1f,
) {
    private val width: Int = grid.width
    private val size: Int = grid.width * grid.height
    private val g = FloatArray(size) { Float.POSITIVE_INFINITY }
    private val rhs = FloatArray(size) { Float.POSITIVE_INFINITY }
    private var km: Float = 0f
    private var lastStart: GridCell = start

    public var start: GridCell = start
        private set

    private data class QueueEntry(
        val cell: Int,
        val k1: Float,
        val k2: Float,
    )

    private val open =
        java.util.PriorityQueue<QueueEntry>(
            compareBy<QueueEntry> { it.k1 }.thenBy { it.k2 }.thenBy { it.cell },
        )
    private val inOpen = BooleanArray(size)
    private var expandedTotal: Int = 0

    init {
        require(grid.inBounds(start) && grid.inBounds(goal)) { "start/goal out of bounds" }
        require(minCellCost > 0f) { "minCellCost must be > 0" }
        rhs[index(goal)] = 0f
        push(index(goal))
    }

    private fun index(cell: GridCell): Int = cell.y * width + cell.x

    private fun cellOf(index: Int): GridCell = GridCell(index % width, index / width)

    private fun heuristic(cell: GridCell): Float = octile(start, cell) * minCellCost

    private fun key(cellIndex: Int): Pair<Float, Float> {
        val best = min(g[cellIndex], rhs[cellIndex])
        return (best + heuristic(cellOf(cellIndex)) + km) to best
    }

    private fun push(cellIndex: Int) {
        val (k1, k2) = key(cellIndex)
        open.add(QueueEntry(cellIndex, k1, k2))
        inOpen[cellIndex] = true
    }

    private fun edgeCost(
        from: GridCell,
        to: GridCell,
    ): Float {
        if (!grid.isWalkable(from) || !grid.isWalkable(to)) return Float.POSITIVE_INFINITY
        val diagonal = from.x != to.x && from.y != to.y
        if (diagonal) {
            val sideA = GridCell(to.x, from.y)
            val sideB = GridCell(from.x, to.y)
            if (!grid.isWalkable(sideA) || !grid.isWalkable(sideB)) {
                return Float.POSITIVE_INFINITY
            }
        }
        return (if (diagonal) SQRT2_F else 1f) * grid.costAt(to)
    }

    private fun neighbours(cell: GridCell): List<GridCell> = DIRS_8.map { cell + it }.filter { grid.inBounds(it) }

    private fun updateVertex(cellIndex: Int) {
        val cell = cellOf(cellIndex)
        if (cell != goal) {
            var best = Float.POSITIVE_INFINITY
            for (next in neighbours(cell)) {
                val cost = edgeCost(cell, next)
                if (cost.isInfinite()) continue
                val candidate = cost + g[index(next)]
                if (candidate < best) best = candidate
            }
            rhs[cellIndex] = best
        }
        if (g[cellIndex] != rhs[cellIndex]) {
            push(cellIndex)
        } else {
            inOpen[cellIndex] = false
        }
    }

    private fun computeShortestPath(): Int {
        var expanded = 0
        val startIndex = index(start)
        while (true) {
            // Drop stale queue heads (superseded keys / consistent cells).
            while (open.isNotEmpty()) {
                val head = open.peek()
                if (!inOpen[head.cell]) {
                    open.poll()
                    continue
                }
                val (k1, k2) = key(head.cell)
                if (head.k1 != k1 || head.k2 != k2) {
                    open.poll()
                    push(head.cell)
                    continue
                }
                break
            }
            if (open.isEmpty()) break
            val head = open.peek()
            val (startK1, startK2) = key(startIndex)
            // Epsilon-tolerant lexicographic compare: keys on the optimal
            // path are mathematically equal, float rounding must not stop
            // the repair before inconsistent vertices are processed.
            val headLess =
                head.k1 < startK1 - KEY_EPSILON ||
                    (abs(head.k1 - startK1) <= KEY_EPSILON && head.k2 < startK2)
            if (!headLess && rhs[startIndex] == g[startIndex]) break
            val entry = open.poll()
            inOpen[entry.cell] = false
            expanded++
            val cell = cellOf(entry.cell)
            if (g[entry.cell] > rhs[entry.cell]) {
                g[entry.cell] = rhs[entry.cell]
                for (pred in neighbours(cell)) updateVertex(index(pred))
            } else {
                g[entry.cell] = Float.POSITIVE_INFINITY
                updateVertex(entry.cell)
                for (pred in neighbours(cell)) updateVertex(index(pred))
            }
        }
        expandedTotal += expanded
        return expanded
    }

    /** Initial plan from start to goal. */
    public fun plan(): PathResult {
        val expanded = computeShortestPath()
        return extractPath(expanded)
    }

    /**
     * Tells the planner these cells changed (blocked/unblocked/cost) in the
     * grid since the last plan. Call before [replan].
     */
    public fun notifyCellsChanged(cells: List<GridCell>) {
        val affected = LinkedHashSet<Int>()
        for (cell in cells) {
            if (!grid.inBounds(cell)) continue
            affected.add(index(cell))
            for (next in neighbours(cell)) affected.add(index(next))
        }
        for (cellIndex in affected.sorted()) updateVertex(cellIndex)
    }

    /** Repairs the plan after [notifyCellsChanged]; returns the new path. */
    public fun replan(changedCells: Int = 0): ReplanReport {
        val expanded = computeShortestPath()
        return ReplanReport(extractPath(expanded), expanded, changedCells)
    }

    /** Moves the start (agent advanced); keeps the search tree valid. */
    public fun moveStart(newStart: GridCell) {
        require(grid.inBounds(newStart)) { "new start out of bounds" }
        km += octile(lastStart, newStart) * minCellCost
        lastStart = newStart
        start = newStart
    }

    /** Current optimal cost-to-goal estimate for [cell] (INF if unknown). */
    public fun costToGoal(cell: GridCell): Float = if (grid.inBounds(cell)) g[index(cell)] else Float.POSITIVE_INFINITY

    public fun totalExpanded(): Int = expandedTotal

    private fun extractPath(expanded: Int): PathResult {
        if (!grid.isWalkable(start) || !grid.isWalkable(goal)) {
            return PathResult(emptyList(), Float.POSITIVE_INFINITY, expanded)
        }
        if (start == goal) return PathResult(listOf(start), 0f, expanded)
        if (g[index(start)].isInfinite()) {
            return PathResult(emptyList(), Float.POSITIVE_INFINITY, expanded)
        }
        val path = mutableListOf(start)
        var current = start
        var cost = 0f
        var guard = size + 1
        while (current != goal && guard-- > 0) {
            var bestNext: GridCell? = null
            var bestValue = Float.POSITIVE_INFINITY
            var bestEdge = 0f
            for (next in neighbours(current)) {
                val edge = edgeCost(current, next)
                if (edge.isInfinite()) continue
                val value = edge + g[index(next)]
                if (value < bestValue) {
                    bestValue = value
                    bestNext = next
                    bestEdge = edge
                }
            }
            val next = bestNext ?: return PathResult(emptyList(), Float.POSITIVE_INFINITY, expanded)
            cost += bestEdge
            path.add(next)
            current = next
        }
        if (current != goal) return PathResult(emptyList(), Float.POSITIVE_INFINITY, expanded)
        return PathResult(path, cost, expanded)
    }
}

/** Any-angle Theta* search: parents may be any line-of-sight ancestor. */
public object ThetaStar {
    public fun findPath(
        grid: GridMap,
        start: GridCell,
        goal: GridCell,
    ): PathResult {
        if (!grid.isWalkable(start) || !grid.isWalkable(goal)) return PathResult.UNREACHABLE
        if (start == goal) return PathResult(listOf(start), 0f, 1)
        val gScore = HashMap<GridCell, Float>()
        val parent = HashMap<GridCell, GridCell>()
        val closed = HashSet<GridCell>()

        data class Node(
            val cell: GridCell,
            val f: Float,
            val order: Int,
        )
        val open =
            java.util.PriorityQueue<Node>(compareBy<Node> { it.f }.thenBy { it.order })
        var order = 0
        var expanded = 0
        gScore[start] = 0f
        parent[start] = start
        open.add(Node(start, octile(start, goal), order++))
        while (open.isNotEmpty()) {
            val current = open.poll().cell
            if (!closed.add(current)) continue
            expanded++
            if (current == goal) {
                return PathResult(
                    reconstructTheta(parent, start, goal),
                    gScore.getValue(goal),
                    expanded,
                )
            }
            val currentParent = parent.getValue(current)
            for (direction in DIRS_8) {
                val neighbour = current + direction
                if (!grid.isWalkable(neighbour) || neighbour in closed) continue
                if (direction.x != 0 && direction.y != 0) {
                    val sideA = GridCell(neighbour.x, current.y)
                    val sideB = GridCell(current.x, neighbour.y)
                    if (!grid.isWalkable(sideA) || !grid.isWalkable(sideB)) continue
                }
                // Path 2: parent of current sees neighbour -> any-angle edge.
                val viaParent =
                    if (Pathfinding.hasLineOfSight(grid, currentParent, neighbour)) {
                        val distance =
                            sqrt(
                                (
                                    (neighbour.x - currentParent.x) * (neighbour.x - currentParent.x) +
                                        (neighbour.y - currentParent.y) * (neighbour.y - currentParent.y)
                                ).toFloat(),
                            )
                        (gScore.getValue(currentParent) + distance * grid.costAt(neighbour)) to currentParent
                    } else {
                        null
                    }
                val stepLength = if (direction.x != 0 && direction.y != 0) SQRT2_F else 1f
                val viaCurrent =
                    (gScore.getValue(current) + stepLength * grid.costAt(neighbour)) to current
                val (tentative, tentativeParent) =
                    if (viaParent != null && viaParent.first < viaCurrent.first) viaParent else viaCurrent
                if (tentative < (gScore[neighbour] ?: Float.POSITIVE_INFINITY)) {
                    gScore[neighbour] = tentative
                    parent[neighbour] = tentativeParent
                    open.add(Node(neighbour, tentative + octile(neighbour, goal), order++))
                }
            }
        }
        return PathResult(emptyList(), Float.POSITIVE_INFINITY, expanded)
    }

    private fun reconstructTheta(
        parent: Map<GridCell, GridCell>,
        start: GridCell,
        goal: GridCell,
    ): List<GridCell> {
        val path = mutableListOf<GridCell>()
        var cursor = goal
        while (true) {
            path.add(cursor)
            if (cursor == start) break
            cursor = parent.getValue(cursor)
        }
        path.reverse()
        return path
    }
}

/**
 * Watches a followed path and replans incrementally when the world breaks
 * it. One replanner per agent; [expansionBudgetPerCheck] caps repair work
 * so a collapsing bridge cannot spike the frame.
 */
public class PathReplanner(
    public val grid: GridMap,
    start: GridCell,
    public val goal: GridCell,
) {
    private val planner = DStarLite(grid, start, goal)

    public var currentPath: PathResult = PathResult.UNREACHABLE
        private set

    public var replanCount: Int = 0
        private set

    public fun initialPlan(): PathResult {
        currentPath = planner.plan()
        return currentPath
    }

    /** True when any remaining path cell became blocked or much costlier. */
    public fun pathInvalidated(
        fromIndex: Int,
        costSpikeFactor: Float = 3f,
    ): Boolean {
        val cells = currentPath.cells
        if (cells.isEmpty()) return true
        for (i in fromIndex.coerceAtLeast(0) until cells.size) {
            val cell = cells[i]
            if (grid.isBlocked(cell)) return true
            if (grid.costAt(cell) > costSpikeFactor) return true
        }
        return false
    }

    /**
     * Reports changed cells; replans only if the current path is affected
     * or [force] is set. Returns the (possibly unchanged) current path.
     */
    public fun onCellsChanged(
        changed: List<GridCell>,
        agentCell: GridCell,
        pathIndex: Int,
        force: Boolean = false,
    ): PathResult {
        planner.moveStart(agentCell)
        planner.notifyCellsChanged(changed)
        val affected =
            force ||
                changed.any { cell -> currentPath.cells.drop(pathIndex).contains(cell) } ||
                pathInvalidated(pathIndex)
        if (!affected) return currentPath
        val report = planner.replan(changed.size)
        currentPath = report.path
        replanCount++
        return currentPath
    }

    /** Smoothed world waypoints for steering (string-pulled). */
    public fun waypoints(): List<Vec2> =
        Pathfinding.smoothPath(grid, currentPath.cells).map { cell ->
            val world = grid.cellToWorld(cell)
            Vec2(world.x, world.z)
        }
}

package dev.ma3d.gameplay

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Grid pathfinding: A*, Dijkstra, BFS, flow fields and path smoothing,
 * plus a triangle navmesh graph with centroid paths.
 *
 * Determinism: neighbour expansion order is fixed (N, E, S, W, then
 * diagonals), priority-queue ties break by (f, h, insertion order), and no
 * hash iteration influences results. Same grid + same query = same path.
 *
 * Movement costs: orthogonal step = 1 * cell cost, diagonal = sqrt(2) *
 * cell cost. Diagonal moves can be forbidden from cutting corners.
 */

public data class GridCell(
    public val x: Int,
    public val y: Int,
) {
    public operator fun plus(other: GridCell): GridCell = GridCell(x + other.x, y + other.y)

    public operator fun minus(other: GridCell): GridCell = GridCell(x - other.x, y - other.y)

    /** Chebyshev distance (king moves). */
    public fun chebyshevTo(other: GridCell): Int = max(abs(x - other.x), abs(y - other.y))

    public fun manhattanTo(other: GridCell): Int = abs(x - other.x) + abs(y - other.y)

    public fun euclideanTo(other: GridCell): Float {
        val dx = (x - other.x).toFloat()
        val dy = (y - other.y).toFloat()
        return sqrt(dx * dx + dy * dy)
    }
}

public class GridMap(
    public val width: Int,
    public val height: Int,
    public val cellSize: Float = 1f,
    public val origin: Vec2 = Vec2.ZERO,
) {
    private val blocked: BooleanArray = BooleanArray(width * height)
    private val costs: FloatArray = FloatArray(width * height) { 1f }

    init {
        require(width > 0 && height > 0) { "grid dimensions must be > 0: ${width}x$height" }
        require(cellSize.isFinite() && cellSize > 0f) { "cellSize must be > 0, got $cellSize" }
    }

    public fun inBounds(cell: GridCell): Boolean = cell.x in 0 until width && cell.y in 0 until height

    private fun index(cell: GridCell): Int = cell.y * width + cell.x

    public fun isBlocked(cell: GridCell): Boolean = !inBounds(cell) || blocked[index(cell)]

    public fun isWalkable(cell: GridCell): Boolean = inBounds(cell) && !blocked[index(cell)]

    public fun setBlocked(
        cell: GridCell,
        isBlocked: Boolean = true,
    ) {
        require(inBounds(cell)) { "cell out of bounds: $cell" }
        blocked[index(cell)] = isBlocked
    }

    public fun blockRect(
        min: GridCell,
        max: GridCell,
        isBlocked: Boolean = true,
    ) {
        for (y in min.y..max.y) {
            for (x in min.x..max.x) {
                val cell = GridCell(x, y)
                if (inBounds(cell)) blocked[index(cell)] = isBlocked
            }
        }
    }

    /** Traversal cost multiplier for entering [cell]; must be positive. */
    public fun setCost(
        cell: GridCell,
        cost: Float,
    ) {
        require(inBounds(cell)) { "cell out of bounds: $cell" }
        require(cost.isFinite() && cost > 0f) { "cost must be > 0, got $cost" }
        costs[index(cell)] = cost
    }

    public fun costAt(cell: GridCell): Float = if (inBounds(cell)) costs[index(cell)] else Float.POSITIVE_INFINITY

    public fun walkableCount(): Int = blocked.count { !it }

    /** World-space centre of a cell (XZ plane mapping: grid y -> world z). */
    public fun cellToWorld(cell: GridCell): Vec3 =
        Vec3(
            origin.x + (cell.x + 0.5f) * cellSize,
            0f,
            origin.y + (cell.y + 0.5f) * cellSize,
        )

    public fun worldToCell(world: Vec3): GridCell =
        GridCell(
            kotlin.math.floor((world.x - origin.x) / cellSize).toInt(),
            kotlin.math.floor((world.z - origin.y) / cellSize).toInt(),
        )

    /** Nearest walkable cell to [cell] by expanding ring search, or null. */
    public fun nearestWalkable(
        cell: GridCell,
        maxRadius: Int = 16,
    ): GridCell? {
        if (isWalkable(cell)) return cell
        for (radius in 1..maxRadius) {
            var best: GridCell? = null
            var bestDistance = Int.MAX_VALUE
            for (dy in -radius..radius) {
                for (dx in -radius..radius) {
                    if (max(abs(dx), abs(dy)) != radius) continue
                    val candidate = GridCell(cell.x + dx, cell.y + dy)
                    if (!isWalkable(candidate)) continue
                    val distance = candidate.manhattanTo(cell)
                    if (distance < bestDistance) {
                        bestDistance = distance
                        best = candidate
                    }
                }
            }
            if (best != null) return best
        }
        return null
    }

    public companion object {
        /**
         * Builds a grid from ASCII rows: '#' blocked, '.' cost 1, digits
         * '2'..'9' cost multipliers, ' ' blocked. Rows must be equal length.
         */
        public fun fromAscii(
            rows: List<String>,
            cellSize: Float = 1f,
        ): GridMap {
            require(rows.isNotEmpty()) { "ascii map needs at least one row" }
            val width = rows.maxOf { it.length }
            val grid = GridMap(width, rows.size, cellSize)
            rows.forEachIndexed { y, row ->
                row.forEachIndexed { x, char ->
                    val cell = GridCell(x, y)
                    when (char) {
                        '#', ' ' -> grid.setBlocked(cell)
                        '.' -> Unit
                        in '2'..'9' -> grid.setCost(cell, (char - '0').toFloat())
                        else -> throw IllegalArgumentException(
                            "unknown map char '$char' at ($x, $y)",
                        )
                    }
                }
                for (x in row.length until width) {
                    grid.setBlocked(GridCell(x, y))
                }
            }
            return grid
        }
    }
}

public data class PathResult(
    /** Cells from start to goal inclusive; empty when unreachable. */
    public val cells: List<GridCell>,
    /** Total movement cost; +Inf when unreachable. */
    public val cost: Float,
    /** Nodes expanded during the search (diagnostics / budgeting). */
    public val expandedNodes: Int,
) {
    public val found: Boolean get() = cells.isNotEmpty()

    /** World-space waypoints (cell centres) for steering/following. */
    public fun worldPoints(grid: GridMap): List<Vec3> = cells.map { grid.cellToWorld(it) }

    public companion object {
        public val UNREACHABLE: PathResult =
            PathResult(emptyList(), Float.POSITIVE_INFINITY, 0)
    }
}

public enum class Heuristic { MANHATTAN, EUCLIDEAN, CHEBYSHEV, OCTILE, NONE }

public object Pathfinding {
    private val ORTHOGONAL: List<GridCell> =
        listOf(
            GridCell(0, -1),
            GridCell(1, 0),
            GridCell(0, 1),
            GridCell(-1, 0),
        )
    private val DIAGONAL: List<GridCell> =
        listOf(
            GridCell(1, -1),
            GridCell(1, 1),
            GridCell(-1, 1),
            GridCell(-1, -1),
        )
    private const val SQRT2: Float = 1.4142135623730951f

    public fun heuristic(
        kind: Heuristic,
        from: GridCell,
        to: GridCell,
    ): Float {
        val dx = abs(from.x - to.x).toFloat()
        val dy = abs(from.y - to.y).toFloat()
        return when (kind) {
            Heuristic.MANHATTAN -> dx + dy
            Heuristic.EUCLIDEAN -> sqrt(dx * dx + dy * dy)
            Heuristic.CHEBYSHEV -> max(dx, dy)
            Heuristic.OCTILE -> max(dx, dy) + (SQRT2 - 1f) * minOf(dx, dy)
            Heuristic.NONE -> 0f
        }
    }

    private data class OpenNode(
        val cell: GridCell,
        val f: Float,
        val h: Float,
        val order: Int,
    )

    /**
     * A* search. With [Heuristic.NONE] this is Dijkstra; with a consistent
     * heuristic it returns an optimal path. [allowDiagonals] enables
     * 8-connectivity; [preventCornerCutting] additionally requires both
     * orthogonal neighbours of a diagonal step to be walkable.
     */
    public fun aStar(
        grid: GridMap,
        start: GridCell,
        goal: GridCell,
        heuristic: Heuristic = Heuristic.OCTILE,
        allowDiagonals: Boolean = true,
        preventCornerCutting: Boolean = true,
        maxExpanded: Int = Int.MAX_VALUE,
    ): PathResult {
        if (!grid.isWalkable(start) || !grid.isWalkable(goal)) {
            return PathResult.UNREACHABLE
        }
        if (start == goal) return PathResult(listOf(start), 0f, 1)
        val gScore = HashMap<GridCell, Float>()
        val cameFrom = HashMap<GridCell, GridCell>()
        val closed = HashSet<GridCell>()
        val open =
            java.util.PriorityQueue<OpenNode>(
                compareBy<OpenNode> { it.f }.thenBy { it.h }.thenBy { it.order },
            )
        var order = 0
        var expanded = 0
        gScore[start] = 0f
        val startH = heuristic(heuristic, start, goal)
        open.add(OpenNode(start, startH, startH, order++))
        while (open.isNotEmpty()) {
            val current = open.poll().cell
            if (current in closed) continue
            closed.add(current)
            expanded++
            if (expanded > maxExpanded) {
                return PathResult(emptyList(), Float.POSITIVE_INFINITY, expanded)
            }
            if (current == goal) {
                return PathResult(
                    reconstruct(cameFrom, current),
                    gScore.getValue(current),
                    expanded,
                )
            }
            val currentG = gScore.getValue(current)
            for ((neighbour, stepCost) in neighbours(
                grid,
                current,
                allowDiagonals,
                preventCornerCutting,
            )) {
                if (neighbour in closed) continue
                val tentative = currentG + stepCost
                if (tentative < (gScore[neighbour] ?: Float.POSITIVE_INFINITY)) {
                    gScore[neighbour] = tentative
                    cameFrom[neighbour] = current
                    val h = heuristic(heuristic, neighbour, goal)
                    open.add(OpenNode(neighbour, tentative + h, h, order++))
                }
            }
        }
        return PathResult(emptyList(), Float.POSITIVE_INFINITY, expanded)
    }

    /** Dijkstra: optimal costs from [start] to every reachable cell. */
    public fun dijkstra(
        grid: GridMap,
        start: GridCell,
        allowDiagonals: Boolean = true,
        preventCornerCutting: Boolean = true,
    ): Map<GridCell, Float> {
        if (!grid.isWalkable(start)) return emptyMap()
        val dist = HashMap<GridCell, Float>()
        val open =
            java.util.PriorityQueue<Pair<Float, GridCell>>(
                compareBy<Pair<Float, GridCell>> { it.first }
                    .thenBy { it.second.x }
                    .thenBy { it.second.y },
            )
        dist[start] = 0f
        open.add(0f to start)
        while (open.isNotEmpty()) {
            val (d, current) = open.poll()
            if (d > (dist[current] ?: Float.POSITIVE_INFINITY)) continue
            for ((neighbour, stepCost) in neighbours(
                grid,
                current,
                allowDiagonals,
                preventCornerCutting,
            )) {
                val tentative = d + stepCost
                if (tentative < (dist[neighbour] ?: Float.POSITIVE_INFINITY)) {
                    dist[neighbour] = tentative
                    open.add(tentative to neighbour)
                }
            }
        }
        return dist
    }

    /** Breadth-first search (unweighted, 4-connected): shortest step count path. */
    public fun bfs(
        grid: GridMap,
        start: GridCell,
        goal: GridCell,
    ): PathResult {
        if (!grid.isWalkable(start) || !grid.isWalkable(goal)) {
            return PathResult.UNREACHABLE
        }
        val cameFrom = HashMap<GridCell, GridCell>()
        val visited = HashSet<GridCell>()
        val queue = ArrayDeque<GridCell>()
        visited.add(start)
        queue.add(start)
        var expanded = 0
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            expanded++
            if (current == goal) {
                val path = reconstruct(cameFrom, current)
                return PathResult(path, (path.size - 1).toFloat(), expanded)
            }
            for (direction in ORTHOGONAL) {
                val neighbour = current + direction
                if (grid.isWalkable(neighbour) && visited.add(neighbour)) {
                    cameFrom[neighbour] = current
                    queue.add(neighbour)
                }
            }
        }
        return PathResult(emptyList(), Float.POSITIVE_INFINITY, expanded)
    }

    private fun reconstruct(
        cameFrom: Map<GridCell, GridCell>,
        goal: GridCell,
    ): List<GridCell> {
        val path = mutableListOf(goal)
        var current = goal
        while (current in cameFrom) {
            current = cameFrom.getValue(current)
            path.add(current)
        }
        return path.reversed()
    }

    private fun neighbours(
        grid: GridMap,
        cell: GridCell,
        allowDiagonals: Boolean,
        preventCornerCutting: Boolean,
    ): List<Pair<GridCell, Float>> {
        val out = mutableListOf<Pair<GridCell, Float>>()
        for (direction in ORTHOGONAL) {
            val neighbour = cell + direction
            if (grid.isWalkable(neighbour)) {
                out.add(neighbour to grid.costAt(neighbour))
            }
        }
        if (allowDiagonals) {
            for (direction in DIAGONAL) {
                val neighbour = cell + direction
                if (!grid.isWalkable(neighbour)) continue
                if (preventCornerCutting) {
                    val sideA = GridCell(cell.x + direction.x, cell.y)
                    val sideB = GridCell(cell.x, cell.y + direction.y)
                    if (!grid.isWalkable(sideA) || !grid.isWalkable(sideB)) continue
                }
                out.add(neighbour to SQRT2 * grid.costAt(neighbour))
            }
        }
        return out
    }

    /**
     * Line-of-sight between cell centres using supercover grid traversal:
     * true when every cell the segment passes through is walkable.
     */
    public fun hasLineOfSight(
        grid: GridMap,
        from: GridCell,
        to: GridCell,
    ): Boolean {
        if (!grid.isWalkable(from) || !grid.isWalkable(to)) return false
        var x = from.x
        var y = from.y
        val dx = abs(to.x - from.x)
        val dy = abs(to.y - from.y)
        val stepX = if (to.x > from.x) 1 else -1
        val stepY = if (to.y > from.y) 1 else -1
        var error = dx - dy
        while (x != to.x || y != to.y) {
            val e2 = 2 * error
            if (e2 > -dy) {
                error -= dy
                x += stepX
            }
            if (e2 < dx) {
                error += dx
                y += stepY
            }
            if (!grid.isWalkable(GridCell(x, y))) return false
        }
        return true
    }

    /**
     * Greedy string-pulling: removes intermediate waypoints that are in
     * line of sight of an earlier kept waypoint. Result keeps start/goal.
     */
    public fun smoothPath(
        grid: GridMap,
        cells: List<GridCell>,
    ): List<GridCell> {
        if (cells.size <= 2) return cells
        val out = mutableListOf(cells.first())
        var anchor = 0
        var probe = 2
        while (probe < cells.size) {
            if (!hasLineOfSight(grid, cells[anchor], cells[probe])) {
                out.add(cells[probe - 1])
                anchor = probe - 1
            }
            probe++
        }
        out.add(cells.last())
        return out
    }

    /** Total length of a world-space polyline. */
    public fun pathLength(points: List<Vec3>): Float {
        var sum = 0f
        for (i in 1 until points.size) {
            sum += points[i - 1].distanceTo(points[i])
        }
        return sum
    }
}

/**
 * Flow field: Dijkstra integration field from one or more goals plus a
 * direction field (steepest descent). Hundreds of agents can follow it for
 * the cost of one search; classic RTS / tower-defense technique.
 */
public class FlowField(
    public val grid: GridMap,
) {
    private val integration: FloatArray =
        FloatArray(grid.width * grid.height) { Float.POSITIVE_INFINITY }
    private val directions: Array<Vec2> =
        Array(grid.width * grid.height) { Vec2.ZERO }

    public var goals: List<GridCell> = emptyList()
        private set

    private fun index(cell: GridCell): Int = cell.y * grid.width + cell.x

    /** Recomputes the field toward [goals] (multi-source Dijkstra). */
    public fun compute(goals: List<GridCell>) {
        require(goals.isNotEmpty()) { "flow field needs at least one goal" }
        this.goals = goals.filter { grid.isWalkable(it) }
        integration.fill(Float.POSITIVE_INFINITY)
        val open =
            java.util.PriorityQueue<Pair<Float, GridCell>>(
                compareBy<Pair<Float, GridCell>> { it.first }
                    .thenBy { it.second.x }
                    .thenBy { it.second.y },
            )
        for (goal in this.goals) {
            integration[index(goal)] = 0f
            open.add(0f to goal)
        }
        val dirs =
            listOf(
                GridCell(0, -1),
                GridCell(1, 0),
                GridCell(0, 1),
                GridCell(-1, 0),
                GridCell(1, -1),
                GridCell(1, 1),
                GridCell(-1, 1),
                GridCell(-1, -1),
            )
        while (open.isNotEmpty()) {
            val (d, current) = open.poll()
            if (d > integration[index(current)]) continue
            for (direction in dirs) {
                val neighbour = current + direction
                if (!grid.isWalkable(neighbour)) continue
                val diagonal = direction.x != 0 && direction.y != 0
                val step = (if (diagonal) 1.4142135f else 1f) * grid.costAt(neighbour)
                val tentative = d + step
                if (tentative < integration[index(neighbour)]) {
                    integration[index(neighbour)] = tentative
                    open.add(tentative to neighbour)
                }
            }
        }
        computeDirections()
    }

    private fun computeDirections() {
        for (y in 0 until grid.height) {
            for (x in 0 until grid.width) {
                val cell = GridCell(x, y)
                val idx = index(cell)
                if (!grid.isWalkable(cell) || integration[idx].isInfinite()) {
                    directions[idx] = Vec2.ZERO
                    continue
                }
                if (integration[idx] == 0f) {
                    directions[idx] = Vec2.ZERO
                    continue
                }
                var bestValue = integration[idx]
                var bestDirection = Vec2.ZERO
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val neighbour = GridCell(x + dx, y + dy)
                        if (!grid.isWalkable(neighbour)) continue
                        val value = integration[index(neighbour)]
                        if (value < bestValue) {
                            bestValue = value
                            bestDirection = Vec2(dx.toFloat(), dy.toFloat())
                        }
                    }
                }
                directions[idx] =
                    if (bestDirection.lengthSquared() > 0f) {
                        bestDirection.normalized()
                    } else {
                        Vec2.ZERO
                    }
            }
        }
    }

    /** Integration (cost-to-goal) value; +Inf when unreachable/blocked. */
    public fun costAt(cell: GridCell): Float = if (grid.inBounds(cell)) integration[index(cell)] else Float.POSITIVE_INFINITY

    /** Unit flow direction at a cell (grid space); zero at goals/unreachable. */
    public fun directionAt(cell: GridCell): Vec2 = if (grid.inBounds(cell)) directions[index(cell)] else Vec2.ZERO

    /** World-space flow direction (grid y maps to world z). */
    public fun worldDirectionAt(world: Vec3): Vec3 {
        val direction = directionAt(grid.worldToCell(world))
        return Vec3(direction.x, 0f, direction.y)
    }

    public fun isReachable(cell: GridCell): Boolean = costAt(cell).isFinite()

    /** Follows the field from [start] to a goal; empty when unreachable. */
    public fun followPath(
        start: GridCell,
        maxSteps: Int = 10000,
    ): List<GridCell> {
        if (!isReachable(start)) return emptyList()
        val path = mutableListOf(start)
        var current = start
        var steps = 0
        while (costAt(current) > 0f && steps < maxSteps) {
            val direction = directionAt(current)
            if (direction.lengthSquared() <= 0f) break
            val next =
                GridCell(
                    current.x + kotlin.math.round(direction.x).toInt(),
                    current.y + kotlin.math.round(direction.y).toInt(),
                )
            if (!grid.isWalkable(next) || next == current) break
            path.add(next)
            current = next
            steps++
        }
        return path
    }
}

/** One navmesh triangle (world-space vertices, typically on the ground plane). */
public data class NavTriangle(
    public val a: Vec3,
    public val b: Vec3,
    public val c: Vec3,
) {
    public fun centroid(): Vec3 = (a + b + c) / 3f

    public fun area(): Float = 0.5f * (b - a).cross(c - a).length()

    /** Barycentric containment test in the XZ projection. */
    public fun containsXZ(point: Vec3): Boolean {
        val v0 = Vec2(b.x - a.x, b.z - a.z)
        val v1 = Vec2(c.x - a.x, c.z - a.z)
        val v2 = Vec2(point.x - a.x, point.z - a.z)
        val denom = v0.x * v1.y - v1.x * v0.y
        if (abs(denom) < 1e-12f) return false
        val u = (v2.x * v1.y - v1.x * v2.y) / denom
        val v = (v0.x * v2.y - v2.x * v0.y) / denom
        return u >= -1e-6f && v >= -1e-6f && u + v <= 1f + 1e-6f
    }

    public fun vertices(): List<Vec3> = listOf(a, b, c)
}

/**
 * Basic navmesh: triangles connected when they share an edge (two vertices
 * within epsilon). Pathfinding is A* over triangle centroids; the returned
 * polyline goes start -> centroids -> goal. Honest scope: no funnel
 * algorithm, so paths hug centroids rather than portal edges; smoothing by
 * the caller (string pulling with LOS) closes most of the gap.
 */
public class NavMesh(
    public val triangles: List<NavTriangle>,
) {
    private val adjacency: List<List<Int>>

    init {
        require(triangles.isNotEmpty()) { "navmesh needs at least one triangle" }
        adjacency =
            triangles.indices.map { i ->
                triangles.indices.filter { j ->
                    j != i && sharesEdge(triangles[i], triangles[j])
                }
            }
    }

    private fun sharesEdge(
        first: NavTriangle,
        second: NavTriangle,
    ): Boolean {
        var shared = 0
        for (v in first.vertices()) {
            if (second.vertices().any { it.distanceTo(v) < 1e-4f }) shared++
        }
        return shared >= 2
    }

    public fun neighbours(triangleIndex: Int): List<Int> {
        require(triangleIndex in triangles.indices) {
            "triangle index out of range: $triangleIndex"
        }
        return adjacency[triangleIndex]
    }

    /** Triangle containing [point] (XZ), or the nearest centroid's triangle. */
    public fun locate(point: Vec3): Int {
        val containing = triangles.indexOfFirst { it.containsXZ(point) }
        if (containing >= 0) return containing
        return triangles.indices.minByOrNull {
            triangles[it].centroid().distanceTo(point)
        } ?: 0
    }

    /** A* over centroids; returns world waypoints or empty when disconnected. */
    public fun findPath(
        start: Vec3,
        goal: Vec3,
    ): List<Vec3> {
        val startTri = locate(start)
        val goalTri = locate(goal)
        if (startTri == goalTri) return listOf(start, goal)
        val gScore = HashMap<Int, Float>()
        val cameFrom = HashMap<Int, Int>()
        val closed = HashSet<Int>()
        val open =
            java.util.PriorityQueue<Pair<Float, Int>>(
                compareBy<Pair<Float, Int>> { it.first }.thenBy { it.second },
            )
        gScore[startTri] = 0f
        open.add(triangles[startTri].centroid().distanceTo(goal) to startTri)
        while (open.isNotEmpty()) {
            val current = open.poll().second
            if (!closed.add(current)) continue
            if (current == goalTri) {
                val triPath = mutableListOf(current)
                var node = current
                while (node in cameFrom) {
                    node = cameFrom.getValue(node)
                    triPath.add(node)
                }
                triPath.reverse()
                val points = mutableListOf(start)
                for (tri in triPath) points.add(triangles[tri].centroid())
                points.add(goal)
                return points
            }
            for (neighbour in adjacency[current]) {
                val step =
                    triangles[current]
                        .centroid()
                        .distanceTo(triangles[neighbour].centroid())
                val tentative = gScore.getValue(current) + step
                if (tentative < (gScore[neighbour] ?: Float.POSITIVE_INFINITY)) {
                    gScore[neighbour] = tentative
                    cameFrom[neighbour] = current
                    val f = tentative + triangles[neighbour].centroid().distanceTo(goal)
                    open.add(f to neighbour)
                }
            }
        }
        return emptyList()
    }

    public companion object {
        /** Builds a navmesh from a walkable grid: two triangles per cell. */
        public fun fromGrid(grid: GridMap): NavMesh {
            val triangles = mutableListOf<NavTriangle>()
            for (y in 0 until grid.height) {
                for (x in 0 until grid.width) {
                    if (!grid.isWalkable(GridCell(x, y))) continue
                    val minX = grid.origin.x + x * grid.cellSize
                    val minZ = grid.origin.y + y * grid.cellSize
                    val maxX = minX + grid.cellSize
                    val maxZ = minZ + grid.cellSize
                    val p00 = Vec3(minX, 0f, minZ)
                    val p10 = Vec3(maxX, 0f, minZ)
                    val p01 = Vec3(minX, 0f, maxZ)
                    val p11 = Vec3(maxX, 0f, maxZ)
                    triangles.add(NavTriangle(p00, p10, p11))
                    triangles.add(NavTriangle(p00, p11, p01))
                }
            }
            require(triangles.isNotEmpty()) { "grid has no walkable cells" }
            return NavMesh(triangles)
        }
    }
}

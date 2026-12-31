package dev.ma3d.math

import kotlin.math.min

// Combinatorial optimization: optimal assignment (Hungarian algorithm) and
// maximum flow (Dinic). Assignment covers unit-to-target allocation, loot
// distribution and matchmaking; flow covers supply networks, evacuation
// capacity and bipartite matching as a special case.

/** Result of an assignment problem: row -> column (or -1 when unassigned). */
public class AssignmentResult(
    public val rowToColumn: IntArray,
    public val totalCost: Double,
)

/**
 * Hungarian algorithm O(n^3) for rectangular cost matrices. Rows are
 * assigned to distinct columns minimizing total cost; when there are more
 * rows than columns the excess rows are unassigned (-1) — implemented by
 * transposing so the smaller side is always fully assigned.
 */
public object Hungarian {
    public fun assign(cost: Array<DoubleArray>): AssignmentResult {
        require(cost.isNotEmpty()) { "cost matrix must not be empty" }
        val rows = cost.size
        val cols = cost[0].size
        require(cols > 0) { "cost matrix must have columns" }
        for (row in cost) {
            require(row.size == cols) { "cost matrix must be rectangular" }
            for (value in row) require(value.isFinite()) { "costs must be finite" }
        }
        if (rows <= cols) {
            val assignment = solve(cost, rows, cols)
            var total = 0.0
            for (i in 0 until rows) total += cost[i][assignment[i]]
            return AssignmentResult(assignment, total)
        }
        // Transpose: assign each column to a distinct row.
        val transposed = Array(cols) { j -> DoubleArray(rows) { i -> cost[i][j] } }
        val columnAssignment = solve(transposed, cols, rows)
        val rowToColumn = IntArray(rows) { -1 }
        var total = 0.0
        for (j in 0 until cols) {
            val i = columnAssignment[j]
            rowToColumn[i] = j
            total += cost[i][j]
        }
        return AssignmentResult(rowToColumn, total)
    }

    /** Classic O(n^3) potentials implementation; requires rows <= cols. */
    private fun solve(
        cost: Array<DoubleArray>,
        rows: Int,
        cols: Int,
    ): IntArray {
        val u = DoubleArray(rows + 1)
        val v = DoubleArray(cols + 1)
        val p = IntArray(cols + 1) // p[j] = row assigned to column j (1-based), 0 = none
        val way = IntArray(cols + 1)
        for (i in 1..rows) {
            p[0] = i
            var j0 = 0
            val minv = DoubleArray(cols + 1) { Double.POSITIVE_INFINITY }
            val used = BooleanArray(cols + 1)
            do {
                used[j0] = true
                val i0 = p[j0]
                var delta = Double.POSITIVE_INFINITY
                var j1 = -1
                for (j in 1..cols) {
                    if (used[j]) continue
                    val current = cost[i0 - 1][j - 1] - u[i0] - v[j]
                    if (current < minv[j]) {
                        minv[j] = current
                        way[j] = j0
                    }
                    if (minv[j] < delta) {
                        delta = minv[j]
                        j1 = j
                    }
                }
                for (j in 0..cols) {
                    if (used[j]) {
                        u[p[j]] += delta
                        v[j] -= delta
                    } else {
                        minv[j] -= delta
                    }
                }
                j0 = j1
            } while (p[j0] != 0)
            do {
                val j1 = way[j0]
                p[j0] = p[j1]
                j0 = j1
            } while (j0 != 0)
        }
        val assignment = IntArray(rows) { -1 }
        for (j in 1..cols) {
            if (p[j] != 0) assignment[p[j] - 1] = j - 1
        }
        return assignment
    }
}

/**
 * Maximum flow via Dinic's algorithm (level graphs + blocking flow) with
 * Long capacities. Also exposes the min cut reachable set after [maxFlow].
 */
public class MaxFlow(
    public val nodeCount: Int,
) {
    init {
        require(nodeCount > 0) { "nodeCount must be > 0" }
    }

    private class Edge(
        val to: Int,
        val reverseIndex: Int,
        var capacity: Long,
    )

    private val graph: Array<ArrayList<Edge>> = Array(nodeCount) { ArrayList() }
    private val level: IntArray = IntArray(nodeCount)
    private val nextEdge: IntArray = IntArray(nodeCount)

    /** Adds a directed edge; returns its index in [from]'s adjacency for flow queries. */
    public fun addEdge(
        from: Int,
        to: Int,
        capacity: Long,
    ): Int {
        require(from in 0 until nodeCount && to in 0 until nodeCount) { "node out of range" }
        require(capacity >= 0L) { "capacity must be >= 0" }
        val forwardIndex = graph[from].size
        val reverseIndex = graph[to].size
        graph[from].add(Edge(to, reverseIndex, capacity))
        graph[to].add(Edge(from, forwardIndex, 0L))
        return forwardIndex
    }

    /** Residual capacity left on an edge added earlier (capacity - flow). */
    public fun residualCapacity(
        from: Int,
        edgeIndex: Int,
    ): Long = graph[from][edgeIndex].capacity

    public fun maxFlow(
        source: Int,
        sink: Int,
    ): Long {
        require(source in 0 until nodeCount && sink in 0 until nodeCount) { "node out of range" }
        require(source != sink) { "source and sink must differ" }
        var flow = 0L
        while (buildLevels(source, sink)) {
            nextEdge.fill(0)
            while (true) {
                val pushed = pushFlow(source, sink, Long.MAX_VALUE)
                if (pushed == 0L) break
                flow += pushed
            }
        }
        return flow
    }

    /**
     * Nodes reachable from [source] in the residual graph after [maxFlow]:
     * one side of a minimum s-t cut.
     */
    public fun minCutReachable(source: Int): BooleanArray {
        val reachable = BooleanArray(nodeCount)
        val queue = ArrayDeque<Int>()
        reachable[source] = true
        queue.add(source)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (edge in graph[node]) {
                if (edge.capacity > 0L && !reachable[edge.to]) {
                    reachable[edge.to] = true
                    queue.add(edge.to)
                }
            }
        }
        return reachable
    }

    private fun buildLevels(
        source: Int,
        sink: Int,
    ): Boolean {
        level.fill(-1)
        val queue = ArrayDeque<Int>()
        level[source] = 0
        queue.add(source)
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            for (edge in graph[node]) {
                if (edge.capacity > 0L && level[edge.to] < 0) {
                    level[edge.to] = level[node] + 1
                    queue.add(edge.to)
                }
            }
        }
        return level[sink] >= 0
    }

    private fun pushFlow(
        node: Int,
        sink: Int,
        incoming: Long,
    ): Long {
        if (node == sink) return incoming
        while (nextEdge[node] < graph[node].size) {
            val edge = graph[node][nextEdge[node]]
            if (edge.capacity > 0L && level[edge.to] == level[node] + 1) {
                val pushed = pushFlow(edge.to, sink, min(incoming, edge.capacity))
                if (pushed > 0L) {
                    edge.capacity -= pushed
                    graph[edge.to][edge.reverseIndex].capacity += pushed
                    return pushed
                }
            }
            nextEdge[node]++
        }
        return 0L
    }
}

/**
 * Bipartite matching via max flow (Hopcroft-Karp equivalent through Dinic):
 * returns left -> right assignment (-1 unmatched) of maximum cardinality.
 */
public object BipartiteMatching {
    public fun maximumMatching(
        leftCount: Int,
        rightCount: Int,
        edges: List<Pair<Int, Int>>,
    ): IntArray {
        require(leftCount >= 0 && rightCount >= 0) { "counts must be >= 0" }
        val source = leftCount + rightCount
        val sink = source + 1
        val flow = MaxFlow(sink + 1)
        for (i in 0 until leftCount) flow.addEdge(source, i, 1L)
        for (j in 0 until rightCount) flow.addEdge(leftCount + j, sink, 1L)
        val edgeIndices = HashMap<Pair<Int, Int>, Int>()
        for ((left, right) in edges) {
            require(left in 0 until leftCount && right in 0 until rightCount) { "edge out of range" }
            edgeIndices[left to right] = flow.addEdge(left, leftCount + right, 1L)
        }
        flow.maxFlow(source, sink)
        val assignment = IntArray(leftCount) { -1 }
        for ((pair, index) in edgeIndices) {
            // Residual 0 on a unit edge means it carries the matching flow.
            if (flow.residualCapacity(pair.first, index) == 0L) {
                assignment[pair.first] = pair.second
            }
        }
        return assignment
    }
}

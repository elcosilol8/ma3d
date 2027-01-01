package dev.ma3d.math

import kotlin.math.abs

/**
 * Structural graph analysis on top of [WeightedGraph]: connectivity,
 * strongly connected components, articulation points, centrality, community
 * detection and travelling-salesman heuristics.
 *
 * These are the algorithms gameplay and tooling keep needing — navmesh region
 * analysis, quest dependency validation, level connectivity checks, patrol
 * route optimisation — and every one of them is deterministic: ties always
 * break toward the lower node index so results are identical across runs,
 * platforms and replays.
 */
public object GraphAnalysis {
    /** Undirected adjacency derived from a graph's edges (both directions). */
    private fun undirectedAdjacency(graph: WeightedGraph): Array<MutableList<Int>> {
        val adjacency = Array(graph.nodeCount) { mutableListOf<Int>() }
        for (edge in graph.edges()) {
            adjacency[edge.from].add(edge.to)
            if (edge.to != edge.from) adjacency[edge.to].add(edge.from)
        }
        for (neighbours in adjacency) neighbours.sort()
        return adjacency
    }

    private fun directedAdjacency(graph: WeightedGraph): Array<MutableList<Int>> {
        val adjacency = Array(graph.nodeCount) { mutableListOf<Int>() }
        for (edge in graph.edges()) adjacency[edge.from].add(edge.to)
        for (neighbours in adjacency) neighbours.sort()
        return adjacency
    }

    /**
     * Connected components treating edges as undirected. Each component is
     * sorted ascending and components are ordered by their smallest member.
     */
    public fun connectedComponents(graph: WeightedGraph): List<List<Int>> {
        val adjacency = undirectedAdjacency(graph)
        val seen = BooleanArray(graph.nodeCount)
        val components = ArrayList<List<Int>>()
        for (start in 0 until graph.nodeCount) {
            if (seen[start]) continue
            val component = ArrayList<Int>()
            val stack = ArrayDeque<Int>()
            stack.addLast(start)
            seen[start] = true
            while (stack.isNotEmpty()) {
                val node = stack.removeLast()
                component.add(node)
                for (next in adjacency[node]) {
                    if (!seen[next]) {
                        seen[next] = true
                        stack.addLast(next)
                    }
                }
            }
            component.sort()
            components.add(component)
        }
        return components
    }

    public fun isConnected(graph: WeightedGraph): Boolean = connectedComponents(graph).size <= 1

    /**
     * Strongly connected components of the directed graph (Tarjan). A
     * component with more than one node, or a self-loop, is a dependency
     * cycle — exactly what quest and system-graph validation looks for.
     */
    public fun stronglyConnectedComponents(graph: WeightedGraph): List<List<Int>> {
        val adjacency = directedAdjacency(graph)
        val index = IntArray(graph.nodeCount) { -1 }
        val lowLink = IntArray(graph.nodeCount)
        val onStack = BooleanArray(graph.nodeCount)
        val stack = ArrayDeque<Int>()
        val components = ArrayList<List<Int>>()
        var nextIndex = 0

        fun visit(node: Int) {
            index[node] = nextIndex
            lowLink[node] = nextIndex
            nextIndex++
            stack.addLast(node)
            onStack[node] = true
            for (next in adjacency[node]) {
                if (index[next] < 0) {
                    visit(next)
                    lowLink[node] = minOf(lowLink[node], lowLink[next])
                } else if (onStack[next]) {
                    lowLink[node] = minOf(lowLink[node], index[next])
                }
            }
            if (lowLink[node] == index[node]) {
                val component = ArrayList<Int>()
                while (true) {
                    val member = stack.removeLast()
                    onStack[member] = false
                    component.add(member)
                    if (member == node) break
                }
                component.sort()
                components.add(component)
            }
        }
        for (node in 0 until graph.nodeCount) {
            if (index[node] < 0) visit(node)
        }
        components.sortBy { it.first() }
        return components
    }

    /** True when the directed graph has any cycle (including self-loops). */
    public fun hasCycle(graph: WeightedGraph): Boolean {
        for (edge in graph.edges()) if (edge.from == edge.to) return true
        return stronglyConnectedComponents(graph).any { it.size > 1 }
    }

    /**
     * Topological order of a directed acyclic graph (Kahn's algorithm with
     * lowest-index-first selection), or null when a cycle makes one
     * impossible. Used to schedule systems and asset build steps.
     */
    public fun topologicalOrder(graph: WeightedGraph): List<Int>? {
        val adjacency = directedAdjacency(graph)
        val inDegree = IntArray(graph.nodeCount)
        for (edge in graph.edges()) inDegree[edge.to]++
        val ready = sortedSetOf<Int>()
        for (node in 0 until graph.nodeCount) if (inDegree[node] == 0) ready.add(node)
        val order = ArrayList<Int>(graph.nodeCount)
        while (ready.isNotEmpty()) {
            val node = ready.first()
            ready.remove(node)
            order.add(node)
            for (next in adjacency[node]) {
                inDegree[next]--
                if (inDegree[next] == 0) ready.add(next)
            }
        }
        return if (order.size == graph.nodeCount) order else null
    }

    /**
     * Longest path (by edge weight) in a DAG from any source, returning the
     * distance to every node and one predecessor per node. This is the
     * critical-path computation behind parallel system scheduling.
     */
    public fun dagLongestPaths(graph: WeightedGraph): Pair<DoubleArray, IntArray> {
        val order = topologicalOrder(graph) ?: throw IllegalArgumentException("graph has a cycle")
        val distance = DoubleArray(graph.nodeCount) { Double.NEGATIVE_INFINITY }
        val predecessor = IntArray(graph.nodeCount) { -1 }
        for (node in order) {
            if (distance[node] == Double.NEGATIVE_INFINITY) distance[node] = 0.0
            for (edge in graph.neighbors(node)) {
                val candidate = distance[node] + edge.weight
                if (candidate > distance[edge.to]) {
                    distance[edge.to] = candidate
                    predecessor[edge.to] = node
                }
            }
        }
        return distance to predecessor
    }

    /** Transitive closure as bitsets: `result[a]` has bit b set when a reaches b. */
    public fun transitiveClosure(graph: WeightedGraph): Array<LongArray> {
        val words = (graph.nodeCount + 63) / 64
        val reach = Array(graph.nodeCount) { LongArray(words) }
        val adjacency = directedAdjacency(graph)
        for (source in 0 until graph.nodeCount) {
            val seen = BooleanArray(graph.nodeCount)
            val stack = ArrayDeque<Int>()
            for (next in adjacency[source]) {
                if (!seen[next]) {
                    seen[next] = true
                    stack.addLast(next)
                }
            }
            while (stack.isNotEmpty()) {
                val node = stack.removeLast()
                reach[source][node ushr 6] = reach[source][node ushr 6] or (1L shl (node and 63))
                for (next in adjacency[node]) {
                    if (!seen[next]) {
                        seen[next] = true
                        stack.addLast(next)
                    }
                }
            }
        }
        return reach
    }

    public fun reaches(
        closure: Array<LongArray>,
        from: Int,
        to: Int,
    ): Boolean = closure[from][to ushr 6] and (1L shl (to and 63)) != 0L

    /**
     * Articulation points of the undirected graph: nodes whose removal
     * disconnects it. In a level graph these are chokepoints worth a design
     * look; in a network graph they are single points of failure.
     */
    public fun articulationPoints(graph: WeightedGraph): Set<Int> {
        val adjacency = undirectedAdjacency(graph)
        val discovery = IntArray(graph.nodeCount) { -1 }
        val low = IntArray(graph.nodeCount)
        val points = sortedSetOf<Int>()
        var timer = 0

        fun visit(
            node: Int,
            parent: Int,
        ) {
            discovery[node] = timer
            low[node] = timer
            timer++
            var children = 0
            for (next in adjacency[node]) {
                if (next == parent) continue
                if (discovery[next] >= 0) {
                    low[node] = minOf(low[node], discovery[next])
                } else {
                    children++
                    visit(next, node)
                    low[node] = minOf(low[node], low[next])
                    if (parent >= 0 && low[next] >= discovery[node]) points.add(node)
                }
            }
            if (parent < 0 && children > 1) points.add(node)
        }
        for (node in 0 until graph.nodeCount) {
            if (discovery[node] < 0) visit(node, -1)
        }
        return points
    }

    /** Bridges of the undirected graph as (min, max) endpoint pairs, sorted. */
    public fun bridges(graph: WeightedGraph): List<Pair<Int, Int>> {
        val adjacency = undirectedAdjacency(graph)
        val discovery = IntArray(graph.nodeCount) { -1 }
        val low = IntArray(graph.nodeCount)
        val result = ArrayList<Pair<Int, Int>>()
        var timer = 0

        fun visit(
            node: Int,
            parent: Int,
        ) {
            discovery[node] = timer
            low[node] = timer
            timer++
            for (next in adjacency[node]) {
                if (next == parent) continue
                if (discovery[next] >= 0) {
                    low[node] = minOf(low[node], discovery[next])
                } else {
                    visit(next, node)
                    low[node] = minOf(low[node], low[next])
                    if (low[next] > discovery[node]) {
                        result.add(minOf(node, next) to maxOf(node, next))
                    }
                }
            }
        }
        for (node in 0 until graph.nodeCount) {
            if (discovery[node] < 0) visit(node, -1)
        }
        result.sortWith(compareBy({ it.first }, { it.second }))
        return result
    }

    /**
     * Two-colouring of the undirected graph, or null when it contains an odd
     * cycle. Colours are 0/1 per node; isolated nodes get 0.
     */
    public fun bipartiteColoring(graph: WeightedGraph): IntArray? {
        val adjacency = undirectedAdjacency(graph)
        val color = IntArray(graph.nodeCount) { -1 }
        for (start in 0 until graph.nodeCount) {
            if (color[start] >= 0) continue
            color[start] = 0
            val queue = ArrayDeque<Int>()
            queue.addLast(start)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                for (next in adjacency[node]) {
                    if (color[next] < 0) {
                        color[next] = 1 - color[node]
                        queue.addLast(next)
                    } else if (color[next] == color[node]) {
                        return null
                    }
                }
            }
        }
        return color
    }

    /**
     * Greedy graph colouring with DSATUR ordering (most saturated node first,
     * lowest index breaks ties). Returns a colour per node using few colours
     * in practice; used to batch non-conflicting systems and render passes.
     */
    public fun dsaturColoring(graph: WeightedGraph): IntArray {
        val adjacency = undirectedAdjacency(graph)
        val color = IntArray(graph.nodeCount) { -1 }
        val saturation = Array(graph.nodeCount) { sortedSetOf<Int>() }
        repeat(graph.nodeCount) {
            var chosen = -1
            var bestSaturation = -1
            var bestDegree = -1
            for (node in 0 until graph.nodeCount) {
                if (color[node] >= 0) continue
                val sat = saturation[node].size
                val degree = adjacency[node].size
                if (sat > bestSaturation || (sat == bestSaturation && degree > bestDegree)) {
                    chosen = node
                    bestSaturation = sat
                    bestDegree = degree
                }
            }
            var candidate = 0
            while (candidate in saturation[chosen]) candidate++
            color[chosen] = candidate
            for (next in adjacency[chosen]) {
                if (color[next] < 0) saturation[next].add(candidate)
            }
        }
        return color
    }

    /**
     * Eulerian trail in the undirected graph (Hierholzer), returned as the
     * node sequence, or null when zero/two odd-degree nodes do not hold or
     * the edges span several components.
     */
    public fun eulerianTrail(graph: WeightedGraph): List<Int>? {
        val adjacency = Array(graph.nodeCount) { mutableListOf<Int>() }
        var edgeCount = 0
        for (edge in graph.edges()) {
            adjacency[edge.from].add(edge.to)
            adjacency[edge.to].add(edge.from)
            edgeCount++
        }
        if (edgeCount == 0) return listOf(0)
        val odd = (0 until graph.nodeCount).filter { adjacency[it].size % 2 == 1 }
        if (odd.size != 0 && odd.size != 2) return null
        val start = if (odd.isNotEmpty()) odd[0] else (0 until graph.nodeCount).first { adjacency[it].isNotEmpty() }
        for (neighbours in adjacency) neighbours.sortDescending()
        val stack = ArrayDeque<Int>()
        val trail = ArrayList<Int>()
        stack.addLast(start)
        while (stack.isNotEmpty()) {
            val node = stack.last()
            if (adjacency[node].isEmpty()) {
                trail.add(stack.removeLast())
            } else {
                val next = adjacency[node].removeLast()
                adjacency[next].remove(node)
                stack.addLast(next)
            }
        }
        if (trail.size != edgeCount + 1) return null
        trail.reverse()
        return trail
    }

    /**
     * PageRank with the standard damping factor; dangling nodes redistribute
     * uniformly. Iterates to convergence so the result is a fixed point, not
     * an artefact of an iteration budget.
     */
    public fun pageRank(
        graph: WeightedGraph,
        damping: Double = 0.85,
        tolerance: Double = 1e-12,
        maxIterations: Int = 1000,
    ): DoubleArray {
        require(damping in 0.0..1.0) { "damping out of range" }
        val n = graph.nodeCount
        val outDegree = IntArray(n)
        val incoming = Array(n) { mutableListOf<Int>() }
        for (edge in graph.edges()) {
            outDegree[edge.from]++
            incoming[edge.to].add(edge.from)
        }
        var rank = DoubleArray(n) { 1.0 / n }
        repeat(maxIterations) {
            var danglingSum = 0.0
            for (node in 0 until n) if (outDegree[node] == 0) danglingSum += rank[node]
            val next = DoubleArray(n)
            var maxChange = 0.0
            for (node in 0 until n) {
                var sum = danglingSum / n
                for (source in incoming[node]) sum += rank[source] / outDegree[source]
                next[node] = (1.0 - damping) / n + damping * sum
                maxChange = maxOf(maxChange, abs(next[node] - rank[node]))
            }
            rank = next
            if (maxChange < tolerance) return rank
        }
        return rank
    }

    /**
     * Betweenness centrality (Brandes' algorithm, unweighted directed).
     * Identifies relay and hub nodes in a peer graph.
     */
    public fun betweennessCentrality(graph: WeightedGraph): DoubleArray {
        val adjacency = directedAdjacency(graph)
        val centrality = DoubleArray(graph.nodeCount)
        val stack = ArrayDeque<Int>()
        val predecessors = Array(graph.nodeCount) { mutableListOf<Int>() }
        val sigma = DoubleArray(graph.nodeCount)
        val distance = IntArray(graph.nodeCount)
        val queue = ArrayDeque<Int>()
        for (source in 0 until graph.nodeCount) {
            for (node in 0 until graph.nodeCount) {
                predecessors[node].clear()
                sigma[node] = 0.0
                distance[node] = -1
            }
            sigma[source] = 1.0
            distance[source] = 0
            queue.clear()
            queue.addLast(source)
            stack.clear()
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst()
                stack.addLast(node)
                for (next in adjacency[node]) {
                    if (distance[next] < 0) {
                        distance[next] = distance[node] + 1
                        queue.addLast(next)
                    }
                    if (distance[next] == distance[node] + 1) {
                        sigma[next] += sigma[node]
                        predecessors[next].add(node)
                    }
                }
            }
            val delta = DoubleArray(graph.nodeCount)
            while (stack.isNotEmpty()) {
                val node = stack.removeLast()
                for (predecessor in predecessors[node]) {
                    delta[predecessor] += (sigma[predecessor] / sigma[node]) * (1.0 + delta[node])
                }
                if (node != source) centrality[node] += delta[node]
            }
        }
        return centrality
    }

    /** Result of a travelling-salesman heuristic run. */
    public data class TspTour(
        public val order: List<Int>,
        public val totalDistance: Double,
    )

    /**
     * Nearest-neighbour tour improved by 2-opt until no reversal helps.
     * [distance] must be symmetric; the tour starts and ends at [start] but
     * the start is listed once.
     */
    public fun travellingSalesman(
        nodeCount: Int,
        start: Int = 0,
        distance: (Int, Int) -> Double,
    ): TspTour {
        require(nodeCount >= 1) { "nodeCount must be positive" }
        require(start in 0 until nodeCount) { "start out of range" }
        if (nodeCount == 1) return TspTour(listOf(start), 0.0)
        val visited = BooleanArray(nodeCount)
        val order = ArrayList<Int>(nodeCount)
        var current = start
        visited[current] = true
        order.add(current)
        repeat(nodeCount - 1) {
            var best = -1
            var bestDistance = Double.POSITIVE_INFINITY
            for (candidate in 0 until nodeCount) {
                if (visited[candidate]) continue
                val d = distance(current, candidate)
                if (d < bestDistance) {
                    bestDistance = d
                    best = candidate
                }
            }
            visited[best] = true
            order.add(best)
            current = best
        }
        var improved = true
        while (improved) {
            improved = false
            for (i in 0 until nodeCount - 1) {
                for (j in i + 2 until nodeCount) {
                    if (i == 0 && j == nodeCount - 1) continue
                    val a = order[i]
                    val b = order[(i + 1) % nodeCount]
                    val c = order[j]
                    val d = order[(j + 1) % nodeCount]
                    val before = distance(a, b) + distance(c, d)
                    val after = distance(a, c) + distance(b, d)
                    if (after < before - 1e-12) {
                        var lo = i + 1
                        var hi = j
                        while (lo < hi) {
                            val temp = order[lo]
                            order[lo] = order[hi]
                            order[hi] = temp
                            lo++
                            hi--
                        }
                        improved = true
                    }
                }
            }
        }
        var total = 0.0
        for (i in 0 until nodeCount) total += distance(order[i], order[(i + 1) % nodeCount])
        return TspTour(order.toList(), total)
    }
}

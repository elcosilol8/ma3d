package dev.ma3d.math

import kotlin.math.floor

/** Static k-d tree over 3D points with nearest-neighbor and radius queries. */
public class KdTree(
    points: List<Vec3>,
) {
    private class Node(
        val point: Vec3,
        val index: Int,
        val axis: Int,
        val left: Node?,
        val right: Node?,
    )

    private val root: Node?
    public val size: Int = points.size

    init {
        val indexed = points.mapIndexed { index, point -> point to index }
        root = build(indexed, 0)
    }

    private fun build(
        points: List<Pair<Vec3, Int>>,
        depth: Int,
    ): Node? {
        if (points.isEmpty()) return null
        val axis = depth % 3
        val sorted = points.sortedBy { coordinate(it.first, axis) }
        val median = sorted.size / 2
        return Node(
            point = sorted[median].first,
            index = sorted[median].second,
            axis = axis,
            left = build(sorted.subList(0, median), depth + 1),
            right = build(sorted.subList(median + 1, sorted.size), depth + 1),
        )
    }

    private fun coordinate(
        p: Vec3,
        axis: Int,
    ): Float =
        when (axis) {
            0 -> p.x
            1 -> p.y
            else -> p.z
        }

    /** Index of the nearest point, or -1 when empty. */
    public fun nearest(query: Vec3): Int {
        var bestIndex = -1
        var bestDistanceSq = Float.MAX_VALUE

        fun visit(node: Node?) {
            if (node == null) return
            val distanceSq = (node.point - query).lengthSquared()
            if (distanceSq < bestDistanceSq) {
                bestDistanceSq = distanceSq
                bestIndex = node.index
            }
            val diff = coordinate(query, node.axis) - coordinate(node.point, node.axis)
            val near = if (diff < 0f) node.left else node.right
            val far = if (diff < 0f) node.right else node.left
            visit(near)
            if (diff * diff < bestDistanceSq) visit(far)
        }
        visit(root)
        return bestIndex
    }

    /** Indices of the k nearest points, nearest first. */
    public fun kNearest(
        query: Vec3,
        k: Int,
    ): List<Int> {
        require(k >= 1) { "k must be >= 1" }
        val best = mutableListOf<Pair<Float, Int>>()

        fun visit(node: Node?) {
            if (node == null) return
            val distanceSq = (node.point - query).lengthSquared()
            best.add(distanceSq to node.index)
            best.sortBy { it.first }
            while (best.size > k) best.removeAt(best.size - 1)
            val diff = coordinate(query, node.axis) - coordinate(node.point, node.axis)
            val near = if (diff < 0f) node.left else node.right
            val far = if (diff < 0f) node.right else node.left
            visit(near)
            val worst = if (best.size < k) Float.MAX_VALUE else best[best.size - 1].first
            if (diff * diff < worst) visit(far)
        }
        visit(root)
        return best.map { it.second }
    }

    /** Indices of all points within [radius] of [query]. */
    public fun withinRadius(
        query: Vec3,
        radius: Float,
    ): List<Int> {
        val radiusSq = radius * radius
        val result = mutableListOf<Int>()

        fun visit(node: Node?) {
            if (node == null) return
            if ((node.point - query).lengthSquared() <= radiusSq) result.add(node.index)
            val diff = coordinate(query, node.axis) - coordinate(node.point, node.axis)
            val near = if (diff < 0f) node.left else node.right
            val far = if (diff < 0f) node.right else node.left
            visit(near)
            if (diff * diff <= radiusSq) visit(far)
        }
        visit(root)
        return result
    }
}

/** Uniform spatial hash grid for broad-phase neighbor queries in 3D. */
public class SpatialHashGrid(
    public val cellSize: Float,
) {
    init {
        require(cellSize > 0f) { "cellSize must be positive" }
    }

    private val cells: MutableMap<Long, MutableList<Int>> = mutableMapOf()
    private val positions: MutableMap<Int, Vec3> = mutableMapOf()

    public val size: Int get() = positions.size

    private fun cellCoordinate(value: Float): Int = floor(value / cellSize).toInt()

    private fun cellKey(
        cx: Int,
        cy: Int,
        cz: Int,
    ): Long {
        var hash = cx.toLong() * 73856093L
        hash = hash xor (cy.toLong() * 19349663L)
        hash = hash xor (cz.toLong() * 83492791L)
        return hash
    }

    public fun insert(
        id: Int,
        position: Vec3,
    ) {
        remove(id)
        positions[id] = position
        val key =
            cellKey(
                cellCoordinate(position.x),
                cellCoordinate(position.y),
                cellCoordinate(position.z),
            )
        cells.getOrPut(key) { mutableListOf() }.add(id)
    }

    public fun remove(id: Int): Boolean {
        val position = positions.remove(id) ?: return false
        val key =
            cellKey(
                cellCoordinate(position.x),
                cellCoordinate(position.y),
                cellCoordinate(position.z),
            )
        cells[key]?.remove(id)
        return true
    }

    public fun clear() {
        cells.clear()
        positions.clear()
    }

    /** Ids within [radius] of [center] (exact distance check after cell culling). */
    public fun queryRadius(
        center: Vec3,
        radius: Float,
    ): List<Int> {
        val result = mutableListOf<Int>()
        val minCx = cellCoordinate(center.x - radius)
        val maxCx = cellCoordinate(center.x + radius)
        val minCy = cellCoordinate(center.y - radius)
        val maxCy = cellCoordinate(center.y + radius)
        val minCz = cellCoordinate(center.z - radius)
        val maxCz = cellCoordinate(center.z + radius)
        val radiusSq = radius * radius
        for (cx in minCx..maxCx) {
            for (cy in minCy..maxCy) {
                for (cz in minCz..maxCz) {
                    val bucket = cells[cellKey(cx, cy, cz)] ?: continue
                    for (id in bucket) {
                        val position = positions[id] ?: continue
                        if ((position - center).lengthSquared() <= radiusSq) result.add(id)
                    }
                }
            }
        }
        return result
    }

    public fun queryBox(box: Aabb3): List<Int> {
        val result = mutableListOf<Int>()
        for (cx in cellCoordinate(box.min.x)..cellCoordinate(box.max.x)) {
            for (cy in cellCoordinate(box.min.y)..cellCoordinate(box.max.y)) {
                for (cz in cellCoordinate(box.min.z)..cellCoordinate(box.max.z)) {
                    val bucket = cells[cellKey(cx, cy, cz)] ?: continue
                    for (id in bucket) {
                        val position = positions[id] ?: continue
                        if (box.contains(position)) result.add(id)
                    }
                }
            }
        }
        return result
    }
}

/** Bounding volume hierarchy over AABBs with ray and overlap queries. */
public class Bvh(
    boxes: List<Aabb3>,
) {
    private class Node(
        val bounds: Aabb3,
        val left: Node?,
        val right: Node?,
        val indices: List<Int>,
    )

    private val boxes: List<Aabb3> = boxes.toList()
    private val root: Node?
    public val size: Int = boxes.size

    init {
        root = build(boxes.indices.toList())
    }

    private fun build(indices: List<Int>): Node? {
        if (indices.isEmpty()) return null
        var bounds = boxes[indices[0]]
        for (index in indices) bounds = bounds.union(boxes[index])
        if (indices.size <= 4) return Node(bounds, null, null, indices)
        val size = bounds.size
        val axis =
            when {
                size.x >= size.y && size.x >= size.z -> 0
                size.y >= size.z -> 1
                else -> 2
            }
        val sorted =
            indices.sortedBy { index ->
                val center = boxes[index].center
                when (axis) {
                    0 -> center.x
                    1 -> center.y
                    else -> center.z
                }
            }
        val median = sorted.size / 2
        val left = build(sorted.subList(0, median))
        val right = build(sorted.subList(median, sorted.size))
        return Node(bounds, left, right, emptyList())
    }

    public fun queryOverlap(box: Aabb3): List<Int> {
        val result = mutableListOf<Int>()

        fun visit(node: Node?) {
            if (node == null || !node.bounds.intersects(box)) return
            if (node.left == null && node.right == null) {
                for (index in node.indices) {
                    if (boxes[index].intersects(box)) result.add(index)
                }
                return
            }
            visit(node.left)
            visit(node.right)
        }
        visit(root)
        return result
    }

    /** Closest ray hit: (box index, distance) or null. */
    public fun raycast(ray: Ray3): Pair<Int, Float>? {
        var bestIndex = -1
        var bestDistance = Float.MAX_VALUE

        fun visit(node: Node?) {
            if (node == null) return
            val nodeDistance = Intersections.rayAabb(ray, node.bounds) ?: return
            if (nodeDistance > bestDistance) return
            if (node.left == null && node.right == null) {
                for (index in node.indices) {
                    val distance = Intersections.rayAabb(ray, boxes[index])
                    if (distance != null && distance < bestDistance) {
                        bestDistance = distance
                        bestIndex = index
                    }
                }
                return
            }
            visit(node.left)
            visit(node.right)
        }
        visit(root)
        return if (bestIndex >= 0) bestIndex to bestDistance else null
    }

    public fun bounds(): Aabb3? = root?.bounds
}

/** Quadtree over 2D points with rectangle and radius queries. */
public class Quadtree(
    public val bounds: Aabb2,
    public val capacity: Int = 8,
    public val maxDepth: Int = 12,
) {
    private class Entry(
        val id: Int,
        val point: Vec2,
    )

    private class Node(
        val bounds: Aabb2,
        val depth: Int,
    ) {
        val entries: MutableList<Entry> = mutableListOf()
        var children: Array<Node>? = null
    }

    private val root: Node = Node(bounds, 0)
    public var size: Int = 0
        private set

    public fun insert(
        id: Int,
        point: Vec2,
    ): Boolean {
        if (!bounds.contains(point)) return false
        insertInto(root, Entry(id, point))
        size++
        return true
    }

    private fun insertInto(
        node: Node,
        entry: Entry,
    ) {
        val children = node.children
        if (children != null) {
            val child = children.firstOrNull { it.bounds.contains(entry.point) }
            if (child != null) {
                insertInto(child, entry)
                return
            }
            node.entries.add(entry)
            return
        }
        node.entries.add(entry)
        if (node.entries.size > capacity && node.depth < maxDepth) {
            subdivide(node)
        }
    }

    private fun subdivide(node: Node) {
        val center = node.bounds.center
        val min = node.bounds.min
        val max = node.bounds.max
        val children =
            arrayOf(
                Node(Aabb2(min, center), node.depth + 1),
                Node(Aabb2(Vec2(center.x, min.y), Vec2(max.x, center.y)), node.depth + 1),
                Node(Aabb2(Vec2(min.x, center.y), Vec2(center.x, max.y)), node.depth + 1),
                Node(Aabb2(center, max), node.depth + 1),
            )
        node.children = children
        val entries = node.entries.toList()
        node.entries.clear()
        for (entry in entries) {
            val child = children.firstOrNull { it.bounds.contains(entry.point) }
            if (child != null) insertInto(child, entry) else node.entries.add(entry)
        }
    }

    public fun queryRect(rect: Aabb2): List<Int> {
        val result = mutableListOf<Int>()

        fun visit(node: Node) {
            if (!node.bounds.intersects(rect)) return
            for (entry in node.entries) {
                if (rect.contains(entry.point)) result.add(entry.id)
            }
            node.children?.forEach { visit(it) }
        }
        visit(root)
        return result
    }

    public fun queryRadius(
        center: Vec2,
        radius: Float,
    ): List<Int> {
        val rect =
            Aabb2(
                Vec2(center.x - radius, center.y - radius),
                Vec2(center.x + radius, center.y + radius),
            )
        val result = mutableListOf<Int>()

        fun visit(node: Node) {
            if (!node.bounds.intersects(rect)) return
            for (entry in node.entries) {
                if (entry.point.distanceTo(center) <= radius) result.add(entry.id)
            }
            node.children?.forEach { visit(it) }
        }
        visit(root)
        return result
    }

    public fun clear() {
        fun clearNode(node: Node) {
            node.entries.clear()
            node.children?.forEach { clearNode(it) }
            node.children = null
        }
        clearNode(root)
        size = 0
    }
}

/** Weighted graph algorithms: Dijkstra, A*, Bellman-Ford, MST, topological sort. */
public class WeightedGraph(
    public val nodeCount: Int,
) {
    public data class Edge(
        public val from: Int,
        public val to: Int,
        public val weight: Double,
    )

    private val adjacency: Array<MutableList<Edge>> = Array(nodeCount) { mutableListOf() }
    private val allEdges: MutableList<Edge> = mutableListOf()

    init {
        require(nodeCount > 0) { "nodeCount must be positive" }
    }

    public val edgeCount: Int get() = allEdges.size

    public fun addEdge(
        from: Int,
        to: Int,
        weight: Double,
        bidirectional: Boolean = false,
    ) {
        require(from in 0 until nodeCount && to in 0 until nodeCount) { "edge endpoint out of range" }
        val edge = Edge(from, to, weight)
        adjacency[from].add(edge)
        allEdges.add(edge)
        if (bidirectional) {
            val reverse = Edge(to, from, weight)
            adjacency[to].add(reverse)
            allEdges.add(reverse)
        }
    }

    public fun neighbors(node: Int): List<Edge> = adjacency[node].toList()

    public fun edges(): List<Edge> = allEdges.toList()

    public data class PathResult(
        public val distance: Double,
        public val path: List<Int>,
    )

    /** Dijkstra shortest paths from [source]; unreachable nodes get +infinity. */
    public fun dijkstra(source: Int): Pair<DoubleArray, IntArray> {
        val distances = DoubleArray(nodeCount) { Double.POSITIVE_INFINITY }
        val previous = IntArray(nodeCount) { -1 }
        val visited = BooleanArray(nodeCount)
        distances[source] = 0.0
        val heap = MinHeap()
        heap.push(source, 0.0)
        while (!heap.isEmpty()) {
            val (node, distance) = heap.pop()
            if (visited[node]) continue
            visited[node] = true
            if (distance > distances[node]) continue
            for (edge in adjacency[node]) {
                require(edge.weight >= 0.0) { "dijkstra needs non-negative weights" }
                val candidate = distance + edge.weight
                if (candidate < distances[edge.to]) {
                    distances[edge.to] = candidate
                    previous[edge.to] = node
                    heap.push(edge.to, candidate)
                }
            }
        }
        return distances to previous
    }

    public fun shortestPath(
        source: Int,
        target: Int,
    ): PathResult {
        val (distances, previous) = dijkstra(source)
        if (distances[target].isInfinite()) return PathResult(Double.POSITIVE_INFINITY, emptyList())
        val path = mutableListOf<Int>()
        var cursor = target
        while (cursor != -1) {
            path.add(cursor)
            if (cursor == source) break
            cursor = previous[cursor]
        }
        return PathResult(distances[target], path.asReversed())
    }

    /** A* search; [heuristic] must be admissible for optimality. */
    public fun aStar(
        source: Int,
        target: Int,
        heuristic: (Int) -> Double,
    ): PathResult {
        val gScore = DoubleArray(nodeCount) { Double.POSITIVE_INFINITY }
        val previous = IntArray(nodeCount) { -1 }
        val closed = BooleanArray(nodeCount)
        gScore[source] = 0.0
        val heap = MinHeap()
        heap.push(source, heuristic(source))
        while (!heap.isEmpty()) {
            val (node, _) = heap.pop()
            if (node == target) break
            if (closed[node]) continue
            closed[node] = true
            for (edge in adjacency[node]) {
                val candidate = gScore[node] + edge.weight
                if (candidate < gScore[edge.to]) {
                    gScore[edge.to] = candidate
                    previous[edge.to] = node
                    heap.push(edge.to, candidate + heuristic(edge.to))
                }
            }
        }
        if (gScore[target].isInfinite()) return PathResult(Double.POSITIVE_INFINITY, emptyList())
        val path = mutableListOf<Int>()
        var cursor = target
        while (cursor != -1) {
            path.add(cursor)
            if (cursor == source) break
            cursor = previous[cursor]
        }
        return PathResult(gScore[target], path.asReversed())
    }

    /** Bellman-Ford: handles negative weights, detects negative cycles. */
    public fun bellmanFord(source: Int): DoubleArray {
        val distances = DoubleArray(nodeCount) { Double.POSITIVE_INFINITY }
        distances[source] = 0.0
        for (iteration in 0 until nodeCount - 1) {
            var changed = false
            for (edge in allEdges) {
                if (distances[edge.from] != Double.POSITIVE_INFINITY &&
                    distances[edge.from] + edge.weight < distances[edge.to]
                ) {
                    distances[edge.to] = distances[edge.from] + edge.weight
                    changed = true
                }
            }
            if (!changed) break
        }
        for (edge in allEdges) {
            require(
                distances[edge.from] == Double.POSITIVE_INFINITY ||
                    distances[edge.from] + edge.weight >= distances[edge.to],
            ) { "negative cycle detected" }
        }
        return distances
    }

    /** Floyd-Warshall all-pairs shortest paths. */
    public fun floydWarshall(): Array<DoubleArray> {
        val distances =
            Array(nodeCount) { i ->
                DoubleArray(nodeCount) { j -> if (i == j) 0.0 else Double.POSITIVE_INFINITY }
            }
        for (edge in allEdges) {
            distances[edge.from][edge.to] = minOf(distances[edge.from][edge.to], edge.weight)
        }
        for (k in 0 until nodeCount) {
            for (i in 0 until nodeCount) {
                for (j in 0 until nodeCount) {
                    val through = distances[i][k] + distances[k][j]
                    if (through < distances[i][j]) distances[i][j] = through
                }
            }
        }
        return distances
    }

    /** Kruskal minimum spanning tree (treats edges as undirected). */
    public fun minimumSpanningTree(): List<Edge> {
        val parent = IntArray(nodeCount) { it }

        fun find(x: Int): Int {
            var root = x
            while (parent[root] != root) root = parent[root]
            var cursor = x
            while (parent[cursor] != root) {
                val next = parent[cursor]
                parent[cursor] = root
                cursor = next
            }
            return root
        }
        val result = mutableListOf<Edge>()
        for (edge in allEdges.sortedBy { it.weight }) {
            val rootFrom = find(edge.from)
            val rootTo = find(edge.to)
            if (rootFrom != rootTo) {
                parent[rootFrom] = rootTo
                result.add(edge)
                if (result.size == nodeCount - 1) break
            }
        }
        return result
    }

    /** Kahn topological sort; null when the graph has a cycle. */
    public fun topologicalSort(): List<Int>? {
        val inDegree = IntArray(nodeCount)
        for (edge in allEdges) inDegree[edge.to]++
        val queue = ArrayDeque<Int>()
        for (node in 0 until nodeCount) {
            if (inDegree[node] == 0) queue.add(node)
        }
        val result = mutableListOf<Int>()
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            result.add(node)
            for (edge in adjacency[node]) {
                inDegree[edge.to]--
                if (inDegree[edge.to] == 0) queue.add(edge.to)
            }
        }
        return if (result.size == nodeCount) result else null
    }

    public fun breadthFirstSearch(source: Int): List<Int> {
        val visited = BooleanArray(nodeCount)
        val result = mutableListOf<Int>()
        val queue = ArrayDeque<Int>()
        queue.add(source)
        visited[source] = true
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            result.add(node)
            for (edge in adjacency[node]) {
                if (!visited[edge.to]) {
                    visited[edge.to] = true
                    queue.add(edge.to)
                }
            }
        }
        return result
    }

    public fun depthFirstSearch(source: Int): List<Int> {
        val visited = BooleanArray(nodeCount)
        val result = mutableListOf<Int>()

        fun visit(node: Int) {
            visited[node] = true
            result.add(node)
            for (edge in adjacency[node]) {
                if (!visited[edge.to]) visit(edge.to)
            }
        }
        visit(source)
        return result
    }

    /** Strongly connected components (Tarjan). */
    public fun stronglyConnectedComponents(): List<List<Int>> {
        val index = IntArray(nodeCount) { -1 }
        val lowLink = IntArray(nodeCount)
        val onStack = BooleanArray(nodeCount)
        val stack = ArrayDeque<Int>()
        var counter = 0
        val components = mutableListOf<List<Int>>()

        fun strongConnect(node: Int) {
            index[node] = counter
            lowLink[node] = counter
            counter++
            stack.add(node)
            onStack[node] = true
            for (edge in adjacency[node]) {
                val next = edge.to
                if (index[next] == -1) {
                    strongConnect(next)
                    lowLink[node] = minOf(lowLink[node], lowLink[next])
                } else if (onStack[next]) {
                    lowLink[node] = minOf(lowLink[node], index[next])
                }
            }
            if (lowLink[node] == index[node]) {
                val component = mutableListOf<Int>()
                while (true) {
                    val member = stack.removeLast()
                    onStack[member] = false
                    component.add(member)
                    if (member == node) break
                }
                components.add(component)
            }
        }
        for (node in 0 until nodeCount) {
            if (index[node] == -1) strongConnect(node)
        }
        return components
    }

    /** Connected components treating edges as undirected. */
    public fun connectedComponents(): List<List<Int>> {
        val parent = IntArray(nodeCount) { it }

        fun find(x: Int): Int {
            var root = x
            while (parent[root] != root) root = parent[root]
            return root
        }
        for (edge in allEdges) {
            val a = find(edge.from)
            val b = find(edge.to)
            if (a != b) parent[a] = b
        }
        return (0 until nodeCount).groupBy { find(it) }.values.map { it.toList() }
    }
}

/** Binary min-heap keyed by double priority, storing int payloads. */
public class MinHeap {
    private val priorities: MutableList<Double> = mutableListOf()
    private val values: MutableList<Int> = mutableListOf()

    public val size: Int get() = values.size

    public fun isEmpty(): Boolean = values.isEmpty()

    public fun push(
        value: Int,
        priority: Double,
    ) {
        values.add(value)
        priorities.add(priority)
        var index = values.size - 1
        while (index > 0) {
            val parent = (index - 1) / 2
            if (priorities[parent] <= priorities[index]) break
            swap(parent, index)
            index = parent
        }
    }

    public fun pop(): Pair<Int, Double> {
        require(values.isNotEmpty()) { "pop from empty heap" }
        val topValue = values[0]
        val topPriority = priorities[0]
        val lastValue = values.removeAt(values.size - 1)
        val lastPriority = priorities.removeAt(priorities.size - 1)
        if (values.isNotEmpty()) {
            values[0] = lastValue
            priorities[0] = lastPriority
            var index = 0
            while (true) {
                val left = 2 * index + 1
                val right = 2 * index + 2
                var smallest = index
                if (left < values.size && priorities[left] < priorities[smallest]) smallest = left
                if (right < values.size && priorities[right] < priorities[smallest]) smallest = right
                if (smallest == index) break
                swap(index, smallest)
                index = smallest
            }
        }
        return topValue to topPriority
    }

    public fun peek(): Pair<Int, Double>? = if (values.isEmpty()) null else values[0] to priorities[0]

    private fun swap(
        a: Int,
        b: Int,
    ) {
        val tmpValue = values[a]
        values[a] = values[b]
        values[b] = tmpValue
        val tmpPriority = priorities[a]
        priorities[a] = priorities[b]
        priorities[b] = tmpPriority
    }
}

/** Union-find with path compression and union by rank. */
public class DisjointSet(
    public val size: Int,
) {
    private val parent: IntArray = IntArray(size) { it }
    private val rank: IntArray = IntArray(size)
    public var componentCount: Int = size
        private set

    public fun find(x: Int): Int {
        require(x in 0 until size) { "element out of range" }
        var root = x
        while (parent[root] != root) root = parent[root]
        var cursor = x
        while (parent[cursor] != root) {
            val next = parent[cursor]
            parent[cursor] = root
            cursor = next
        }
        return root
    }

    public fun union(
        a: Int,
        b: Int,
    ): Boolean {
        val rootA = find(a)
        val rootB = find(b)
        if (rootA == rootB) return false
        when {
            rank[rootA] < rank[rootB] -> parent[rootA] = rootB
            rank[rootA] > rank[rootB] -> parent[rootB] = rootA
            else -> {
                parent[rootB] = rootA
                rank[rootA]++
            }
        }
        componentCount--
        return true
    }

    public fun connected(
        a: Int,
        b: Int,
    ): Boolean = find(a) == find(b)

    public fun componentSize(x: Int): Int {
        val root = find(x)
        var count = 0
        for (i in 0 until size) if (find(i) == root) count++
        return count
    }
}

/** Sweep-and-prune broad phase on one axis for AABB overlap pairs. */
public object SweepAndPrune {
    public fun overlapPairs(boxes: List<Aabb3>): List<Pair<Int, Int>> {
        data class Endpoint(
            val value: Float,
            val index: Int,
            val isMin: Boolean,
        )

        val endpoints = mutableListOf<Endpoint>()
        boxes.forEachIndexed { index, box ->
            endpoints.add(Endpoint(box.min.x, index, true))
            endpoints.add(Endpoint(box.max.x, index, false))
        }
        endpoints.sortWith(compareBy({ it.value }, { if (it.isMin) 0 else 1 }))
        val active = mutableSetOf<Int>()
        val pairs = mutableListOf<Pair<Int, Int>>()
        for (endpoint in endpoints) {
            if (endpoint.isMin) {
                for (other in active) {
                    if (boxes[other].intersects(boxes[endpoint.index])) {
                        pairs.add(minOf(other, endpoint.index) to maxOf(other, endpoint.index))
                    }
                }
                active.add(endpoint.index)
            } else {
                active.remove(endpoint.index)
            }
        }
        return pairs
    }

    public fun maxOverlapDepth(intervals: List<Pair<Float, Float>>): Int {
        val events = mutableListOf<Pair<Float, Int>>()
        for ((start, end) in intervals) {
            require(end >= start) { "interval end before start" }
            events.add(start to 1)
            events.add(end to -1)
        }
        events.sortWith(compareBy({ it.first }, { -it.second }))
        var current = 0
        var best = 0
        for ((_, delta) in events) {
            current += delta
            best = maxOf(best, current)
        }
        return best
    }
}

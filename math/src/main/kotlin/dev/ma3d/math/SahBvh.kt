package dev.ma3d.math

import kotlin.math.abs

/**
 * Surface-area-heuristic BVH over AABBs, with refit for animated scenes.
 *
 * The plain [Bvh] splits at the median; this one evaluates binned SAH splits
 * (the standard ray-tracing/culling build), stores nodes in flat arrays for
 * cache-friendly traversal, and supports [refit] — recomputing bounds bottom-up
 * after objects move, without rebuilding topology. Traversal offers closest
 * ray hit, any-hit (shadow rays), frustum culling and overlap queries, all
 * with visit statistics for tuning.
 */
public class SahBvh(
    boxes: List<Aabb3>,
    public val maxLeafSize: Int = 4,
) {
    init {
        require(maxLeafSize >= 1) { "maxLeafSize must be >= 1" }
    }

    private class Node {
        var bounds: Aabb3 = Aabb3(Vec3.ZERO, Vec3.ZERO)
        var left: Int = -1
        var right: Int = -1
        var firstIndex: Int = 0
        var indexCount: Int = 0

        val isLeaf: Boolean get() = left < 0
    }

    private val boxes: MutableList<Aabb3> = boxes.toMutableList()
    private val nodes: MutableList<Node> = mutableListOf()
    private val order: MutableList<Int> = mutableListOf()

    public val size: Int get() = boxes.size
    public val nodeCount: Int get() = nodes.size

    public class Stats(
        public val nodesVisited: Int,
        public val leavesTested: Int,
        public val primitivesTested: Int,
    )

    public var lastStats: Stats = Stats(0, 0, 0)
        private set

    init {
        if (boxes.isNotEmpty()) {
            build(boxes.indices.toMutableList())
        }
    }

    public fun bounds(): Aabb3? = nodes.firstOrNull()?.bounds

    public fun boxAt(index: Int): Aabb3 = boxes[index]

    /** Depth of the tree (0 for empty, 1 for a single leaf). */
    public fun depth(): Int {
        if (nodes.isEmpty()) return 0

        fun depthOf(nodeIndex: Int): Int {
            val node = nodes[nodeIndex]
            return if (node.isLeaf) 1 else 1 + maxOf(depthOf(node.left), depthOf(node.right))
        }
        return depthOf(0)
    }

    public fun leafCount(): Int = nodes.count { it.isLeaf }

    /**
     * Moves one primitive and refits bounds up the tree. Topology is kept,
     * so quality degrades gracefully; rebuild when [surfaceArea] grows too
     * much versus a fresh build.
     */
    public fun updateBox(
        index: Int,
        newBox: Aabb3,
    ) {
        require(index in boxes.indices) { "index $index out of bounds" }
        boxes[index] = newBox
        refit()
    }

    /** Recomputes every node's bounds from current primitive boxes. */
    public fun refit() {
        for (nodeIndex in nodes.indices.reversed()) {
            val node = nodes[nodeIndex]
            node.bounds =
                if (node.isLeaf) {
                    var bounds = boxes[order[node.firstIndex]]
                    for (i in 1 until node.indexCount) {
                        bounds = bounds.union(boxes[order[node.firstIndex + i]])
                    }
                    bounds
                } else {
                    nodes[node.left].bounds.union(nodes[node.right].bounds)
                }
        }
    }

    /** Root surface area: the SAH cost proxy used to decide rebuilds. */
    public fun surfaceArea(): Float = bounds()?.surfaceArea ?: 0f

    /** Closest ray hit as (primitive index, t), or null. Direction need not be unit. */
    public fun raycastClosest(
        ray: Ray3,
        maxDistance: Float = Float.POSITIVE_INFINITY,
    ): Pair<Int, Float>? {
        if (nodes.isEmpty()) return null
        var bestIndex = -1
        var bestT = maxDistance
        var nodesVisited = 0
        var leavesTested = 0
        var primitivesTested = 0
        val stack = ArrayDeque<Int>()
        stack.addLast(0)
        while (stack.isNotEmpty()) {
            val node = nodes[stack.removeLast()]
            nodesVisited++
            val nodeT = rayAabb(ray, node.bounds) ?: continue
            if (nodeT > bestT) continue
            if (node.isLeaf) {
                leavesTested++
                for (i in 0 until node.indexCount) {
                    val primitiveIndex = order[node.firstIndex + i]
                    primitivesTested++
                    val t = rayAabb(ray, boxes[primitiveIndex]) ?: continue
                    if (t < bestT || (t == bestT && primitiveIndex < bestIndex)) {
                        bestT = t
                        bestIndex = primitiveIndex
                    }
                }
            } else {
                // Visit the nearer child last so it pops first.
                val leftT = rayAabb(ray, nodes[node.left].bounds)
                val rightT = rayAabb(ray, nodes[node.right].bounds)
                if (leftT != null && rightT != null) {
                    if (leftT < rightT) {
                        stack.addLast(node.right)
                        stack.addLast(node.left)
                    } else {
                        stack.addLast(node.left)
                        stack.addLast(node.right)
                    }
                } else if (leftT != null) {
                    stack.addLast(node.left)
                } else if (rightT != null) {
                    stack.addLast(node.right)
                }
            }
        }
        lastStats = Stats(nodesVisited, leavesTested, primitivesTested)
        return if (bestIndex >= 0) bestIndex to bestT else null
    }

    /** Any hit within [maxDistance] (shadow-ray query); exits at first hit. */
    public fun raycastAny(
        ray: Ray3,
        maxDistance: Float = Float.POSITIVE_INFINITY,
    ): Boolean {
        if (nodes.isEmpty()) return false
        val stack = ArrayDeque<Int>()
        stack.addLast(0)
        while (stack.isNotEmpty()) {
            val node = nodes[stack.removeLast()]
            val nodeT = rayAabb(ray, node.bounds) ?: continue
            if (nodeT > maxDistance) continue
            if (node.isLeaf) {
                for (i in 0 until node.indexCount) {
                    val t = rayAabb(ray, boxes[order[node.firstIndex + i]])
                    if (t != null && t <= maxDistance) return true
                }
            } else {
                stack.addLast(node.left)
                stack.addLast(node.right)
            }
        }
        return false
    }

    /** All primitive indices whose boxes intersect [query], ascending. */
    public fun queryOverlap(query: Aabb3): List<Int> {
        if (nodes.isEmpty()) return emptyList()
        val result = mutableListOf<Int>()
        var nodesVisited = 0
        var primitivesTested = 0
        val stack = ArrayDeque<Int>()
        stack.addLast(0)
        while (stack.isNotEmpty()) {
            val node = nodes[stack.removeLast()]
            nodesVisited++
            if (!node.bounds.intersects(query)) continue
            if (node.isLeaf) {
                for (i in 0 until node.indexCount) {
                    val primitiveIndex = order[node.firstIndex + i]
                    primitivesTested++
                    if (boxes[primitiveIndex].intersects(query)) result.add(primitiveIndex)
                }
            } else {
                stack.addLast(node.left)
                stack.addLast(node.right)
            }
        }
        lastStats = Stats(nodesVisited, 0, primitivesTested)
        return result.sorted()
    }

    /** Primitive indices visible in [frustum] (conservative), ascending. */
    public fun queryFrustum(frustum: Frustum): List<Int> {
        if (nodes.isEmpty()) return emptyList()
        val result = mutableListOf<Int>()
        val stack = ArrayDeque<Int>()
        stack.addLast(0)
        while (stack.isNotEmpty()) {
            val node = nodes[stack.removeLast()]
            if (!frustum.intersectsAabb(node.bounds)) continue
            if (node.isLeaf) {
                for (i in 0 until node.indexCount) {
                    val primitiveIndex = order[node.firstIndex + i]
                    if (frustum.intersectsAabb(boxes[primitiveIndex])) result.add(primitiveIndex)
                }
            } else {
                stack.addLast(node.left)
                stack.addLast(node.right)
            }
        }
        return result.sorted()
    }

    /** Primitive indices whose boxes contain [point], ascending. */
    public fun queryPoint(point: Vec3): List<Int> {
        if (nodes.isEmpty()) return emptyList()
        val result = mutableListOf<Int>()
        val stack = ArrayDeque<Int>()
        stack.addLast(0)
        while (stack.isNotEmpty()) {
            val node = nodes[stack.removeLast()]
            if (!node.bounds.contains(point)) continue
            if (node.isLeaf) {
                for (i in 0 until node.indexCount) {
                    val primitiveIndex = order[node.firstIndex + i]
                    if (boxes[primitiveIndex].contains(point)) result.add(primitiveIndex)
                }
            } else {
                stack.addLast(node.left)
                stack.addLast(node.right)
            }
        }
        return result.sorted()
    }

    /** Estimated SAH traversal cost of the current tree (lower is better). */
    public fun sahCost(): Float {
        if (nodes.isEmpty()) return 0f
        val rootArea = nodes[0].bounds.surfaceArea
        if (rootArea <= 0f) return 0f
        var cost = 0f
        for (node in nodes) {
            val areaRatio = node.bounds.surfaceArea / rootArea
            cost += if (node.isLeaf) areaRatio * node.indexCount else areaRatio
        }
        return cost
    }

    private fun build(indices: MutableList<Int>): Int {
        val nodeIndex = nodes.size
        val node = Node()
        nodes.add(node)
        var bounds = boxes[indices[0]]
        var centroidBounds = Aabb3(boxes[indices[0]].center, boxes[indices[0]].center)
        for (index in indices) {
            bounds = bounds.union(boxes[index])
            centroidBounds = centroidBounds.expandedToInclude(boxes[index].center)
        }
        node.bounds = bounds
        if (indices.size <= maxLeafSize) {
            node.firstIndex = order.size
            node.indexCount = indices.size
            order.addAll(indices)
            return nodeIndex
        }
        val split = findSahSplit(indices, centroidBounds)
        if (split == null) {
            node.firstIndex = order.size
            node.indexCount = indices.size
            order.addAll(indices)
            return nodeIndex
        }
        val (axis, binThreshold) = split
        val leftIndices = mutableListOf<Int>()
        val rightIndices = mutableListOf<Int>()
        for (index in indices) {
            val center = boxes[index].center
            val coordinate = coordinate(center, axis)
            if (coordinate < binThreshold) leftIndices.add(index) else rightIndices.add(index)
        }
        if (leftIndices.isEmpty() || rightIndices.isEmpty()) {
            val sorted = indices.sortedBy { coordinate(boxes[it].center, axis) }
            val mid = sorted.size / 2
            leftIndices.clear()
            rightIndices.clear()
            leftIndices.addAll(sorted.subList(0, mid))
            rightIndices.addAll(sorted.subList(mid, sorted.size))
        }
        node.left = build(leftIndices)
        node.right = build(rightIndices)
        return nodeIndex
    }

    /**
     * Binned SAH: 12 bins per axis, cost = area(left)*count(left) +
     * area(right)*count(right). Returns (axis, split coordinate) or null
     * when no split beats making a leaf.
     */
    private fun findSahSplit(
        indices: List<Int>,
        centroidBounds: Aabb3,
    ): Pair<Int, Float>? {
        val binCount = 12
        var bestCost = Float.POSITIVE_INFINITY
        var bestAxis = -1
        var bestThreshold = 0f
        val parentArea = nodes.last().bounds.surfaceArea
        val leafCost = indices.size.toFloat()
        for (axis in 0 until 3) {
            val min = coordinate(centroidBounds.min, axis)
            val max = coordinate(centroidBounds.max, axis)
            if (max - min < 1e-9f) continue
            val scale = binCount / (max - min)
            val binCounts = IntArray(binCount)
            val binBounds = arrayOfNulls<Aabb3>(binCount)
            for (index in indices) {
                val bin = ((coordinate(boxes[index].center, axis) - min) * scale).toInt().coerceIn(0, binCount - 1)
                binCounts[bin]++
                binBounds[bin] = binBounds[bin]?.union(boxes[index]) ?: boxes[index]
            }
            // Sweep split positions accumulating left/right areas and counts.
            for (splitBin in 0 until binCount - 1) {
                var leftBounds: Aabb3? = null
                var rightBounds: Aabb3? = null
                var leftCount = 0
                var rightCount = 0
                for (bin in 0..splitBin) {
                    leftCount += binCounts[bin]
                    binBounds[bin]?.let { leftBounds = leftBounds?.union(it) ?: it }
                }
                for (bin in splitBin + 1 until binCount) {
                    rightCount += binCounts[bin]
                    binBounds[bin]?.let { rightBounds = rightBounds?.union(it) ?: it }
                }
                if (leftCount == 0 || rightCount == 0) continue
                val cost =
                    (leftBounds?.surfaceArea ?: 0f) * leftCount +
                        (rightBounds?.surfaceArea ?: 0f) * rightCount
                if (cost < bestCost) {
                    bestCost = cost
                    bestAxis = axis
                    bestThreshold = min + (splitBin + 1) / scale
                }
            }
        }
        if (bestAxis < 0) return null
        // Split only when SAH says it beats a leaf (traversal cost 1 per node).
        val splitCost = if (parentArea > 0f) 1f + bestCost / parentArea else Float.POSITIVE_INFINITY
        return if (splitCost < leafCost || indices.size > maxLeafSize * 4) {
            bestAxis to bestThreshold
        } else {
            null
        }
    }

    private fun coordinate(
        point: Vec3,
        axis: Int,
    ): Float =
        when (axis) {
            0 -> point.x
            1 -> point.y
            else -> point.z
        }

    private fun rayAabb(
        ray: Ray3,
        box: Aabb3,
    ): Float? {
        var tMin = 0f
        var tMax = Float.POSITIVE_INFINITY
        val origins = floatArrayOf(ray.origin.x, ray.origin.y, ray.origin.z)
        val directions = floatArrayOf(ray.direction.x, ray.direction.y, ray.direction.z)
        val mins = floatArrayOf(box.min.x, box.min.y, box.min.z)
        val maxs = floatArrayOf(box.max.x, box.max.y, box.max.z)
        for (axis in 0 until 3) {
            val direction = directions[axis]
            if (abs(direction) < 1e-12f) {
                if (origins[axis] < mins[axis] || origins[axis] > maxs[axis]) return null
            } else {
                val inv = 1f / direction
                var t0 = (mins[axis] - origins[axis]) * inv
                var t1 = (maxs[axis] - origins[axis]) * inv
                if (t0 > t1) {
                    val tmp = t0
                    t0 = t1
                    t1 = tmp
                }
                tMin = maxOf(tMin, t0)
                tMax = minOf(tMax, t1)
                if (tMin > tMax) return null
            }
        }
        return tMin
    }

    public companion object {
        /**
         * Morton-code (LBVH-style) ordering of box centers: spatially coherent
         * order for cache-friendly primitive storage or parallel builds.
         */
        public fun mortonOrder(boxes: List<Aabb3>): List<Int> {
            if (boxes.isEmpty()) return emptyList()
            var bounds = Aabb3(boxes[0].center, boxes[0].center)
            for (box in boxes) bounds = bounds.expandedToInclude(box.center)
            val size = bounds.size

            fun normalize(
                value: Float,
                min: Float,
                extent: Float,
            ): Int = if (extent <= 0f) 0 else (((value - min) / extent) * 1023f).toInt().coerceIn(0, 1023)
            return boxes.indices.sortedBy { index ->
                val center = boxes[index].center
                morton3(
                    normalize(center.x, bounds.min.x, size.x),
                    normalize(center.y, bounds.min.y, size.y),
                    normalize(center.z, bounds.min.z, size.z),
                )
            }
        }

        private fun morton3(
            x: Int,
            y: Int,
            z: Int,
        ): Int = expandBits(x) or (expandBits(y) shl 1) or (expandBits(z) shl 2)

        private fun expandBits(value: Int): Int {
            var v = value and 0x3FF
            v = (v or (v shl 16)) and 0x30000FF
            v = (v or (v shl 8)) and 0x300F00F
            v = (v or (v shl 4)) and 0x30C30C3
            v = (v or (v shl 2)) and 0x9249249
            return v
        }
    }
}

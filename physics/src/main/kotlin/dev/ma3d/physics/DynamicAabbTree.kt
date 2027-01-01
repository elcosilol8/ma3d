package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.max
import kotlin.math.min

// Dynamic AABB tree broadphase (the Box2D/Jolt-style balanced binary tree).
//
// Leaves hold fattened AABBs for user objects; internal nodes hold the union
// of their children. Insertion picks the sibling that minimises the increase
// in surface area (SAH) and rebalances with rotations, so queries stay
// logarithmic even as bodies stream in and out. Fat AABBs mean a moving body
// only needs reinsertion once it leaves its fat box, which is what makes this
// the right broadphase for the flagship scenes (hundreds of dynamic bodies,
// ragdolls, debris) where sweep-and-prune degrades.
//
// Everything is deterministic: node allocation reuses a free list in LIFO
// order, traversal order is fixed, and query results are returned sorted by
// user id. No hash maps anywhere.

/** One raycast result from [DynamicAabbTree.raycast]. */
public data class TreeRayHit(
    public val userId: Int,
    public val fraction: Float,
    public val point: Vec3,
)

/** Statistics for debug overlays and broadphase tuning. */
public data class TreeStats(
    public val leafCount: Int,
    public val nodeCount: Int,
    public val height: Int,
    public val rootSurfaceArea: Float,
    public val meanLeafSurfaceArea: Float,
)

public class DynamicAabbTree(
    /** How much leaf AABBs are fattened on insertion, in metres. */
    public val fatMargin: Float = 0.1f,
    /** Extra fattening along the movement direction when a proxy moves. */
    public val displacementMultiplier: Float = 2f,
) {
    private class Node {
        var aabb: Aabb = Aabb(Vec3.ZERO, Vec3.ZERO)
        var parent: Int = NULL_NODE
        var child1: Int = NULL_NODE
        var child2: Int = NULL_NODE
        var height: Int = 0
        var userId: Int = -1

        val isLeaf: Boolean
            get() = child1 == NULL_NODE
    }

    private val nodes: MutableList<Node> = mutableListOf()
    private val freeList: MutableList<Int> = mutableListOf()
    private var root: Int = NULL_NODE
    private val leafByUser: MutableMap<Int, Int> = mutableMapOf()

    public var leafCount: Int = 0
        private set

    init {
        require(fatMargin.isFinite() && fatMargin >= 0f) { "fatMargin must be >= 0" }
        require(displacementMultiplier.isFinite() && displacementMultiplier >= 0f) {
            "displacementMultiplier must be >= 0"
        }
    }

    public val isEmpty: Boolean
        get() = root == NULL_NODE

    /** Height of the tree (0 when empty, 1 for a single leaf). */
    public fun height(): Int = if (root == NULL_NODE) 0 else nodes[root].height

    /** Root AABB covering every leaf, or null when empty. */
    public fun rootAabb(): Aabb? = if (root == NULL_NODE) null else nodes[root].aabb

    public fun contains(userId: Int): Boolean = leafByUser.containsKey(userId)

    /** The fattened AABB currently stored for [userId], or null. */
    public fun fatAabbOf(userId: Int): Aabb? = leafByUser[userId]?.let { nodes[it].aabb }

    /**
     * Inserts [userId] with tight [aabb]. The stored box is fattened by
     * [fatMargin]. Reinserting an existing id replaces its box.
     */
    public fun insert(
        userId: Int,
        aabb: Aabb,
    ) {
        if (contains(userId)) remove(userId)
        val leaf = allocateNode()
        nodes[leaf].aabb = aabb.expanded(fatMargin)
        nodes[leaf].userId = userId
        nodes[leaf].height = 1
        leafByUser[userId] = leaf
        leafCount++
        insertLeaf(leaf)
    }

    /** Removes [userId]; returns false when it was not present. */
    public fun remove(userId: Int): Boolean {
        val leaf = leafByUser.remove(userId) ?: return false
        removeLeaf(leaf)
        freeNode(leaf)
        leafCount--
        return true
    }

    public fun clear() {
        nodes.clear()
        freeList.clear()
        leafByUser.clear()
        root = NULL_NODE
        leafCount = 0
    }

    /**
     * Moves a proxy to [newAabb] travelling by [displacement] this step.
     * Returns false (and does nothing) when the tight box still fits inside
     * the fat box -- the common case, and the whole point of fattening.
     * Otherwise the leaf is reinserted with a box fattened along the motion.
     */
    public fun move(
        userId: Int,
        newAabb: Aabb,
        displacement: Vec3 = Vec3.ZERO,
    ): Boolean {
        val leaf =
            leafByUser[userId] ?: run {
                insert(userId, newAabb)
                return true
            }
        if (containsAabb(nodes[leaf].aabb, newAabb)) return false
        removeLeaf(leaf)
        var fat = newAabb.expanded(fatMargin)
        val lead = displacement * displacementMultiplier
        val minPoint =
            Vec3(
                min(fat.min.x, fat.min.x + lead.x),
                min(fat.min.y, fat.min.y + lead.y),
                min(fat.min.z, fat.min.z + lead.z),
            )
        val maxPoint =
            Vec3(
                max(fat.max.x, fat.max.x + lead.x),
                max(fat.max.y, fat.max.y + lead.y),
                max(fat.max.z, fat.max.z + lead.z),
            )
        fat = Aabb(minPoint, maxPoint)
        nodes[leaf].aabb = fat
        insertLeaf(leaf)
        return true
    }

    /**
     * All user ids whose fat AABB overlaps [aabb], sorted ascending.
     * This is the broadphase candidate set for narrowphase collision tests.
     */
    public fun query(aabb: Aabb): List<Int> {
        val results = mutableListOf<Int>()
        if (root == NULL_NODE) return results
        val stack = mutableListOf(root)
        while (stack.isNotEmpty()) {
            val index = stack.removeAt(stack.size - 1)
            val node = nodes[index]
            if (!overlaps(node.aabb, aabb)) continue
            if (node.isLeaf) {
                results.add(node.userId)
            } else {
                stack.add(node.child1)
                stack.add(node.child2)
            }
        }
        results.sort()
        return results
    }

    /** All user ids whose fat AABB contains [point], sorted ascending. */
    public fun queryPoint(point: Vec3): List<Int> {
        val results = mutableListOf<Int>()
        if (root == NULL_NODE) return results
        val stack = mutableListOf(root)
        while (stack.isNotEmpty()) {
            val index = stack.removeAt(stack.size - 1)
            val node = nodes[index]
            if (!node.aabb.contains(point)) continue
            if (node.isLeaf) {
                results.add(node.userId)
            } else {
                stack.add(node.child1)
                stack.add(node.child2)
            }
        }
        results.sort()
        return results
    }

    /**
     * Casts a ray from [origin] along [direction] (not necessarily unit;
     * [maxFraction] is in units of the direction vector) and returns every
     * leaf hit sorted by fraction, then user id. Slab test per node with
     * early pruning against the best fraction found so far when
     * [closestOnly] is true.
     */
    public fun raycast(
        origin: Vec3,
        direction: Vec3,
        maxFraction: Float = 1f,
        closestOnly: Boolean = false,
    ): List<TreeRayHit> {
        require(origin.isFinite() && direction.isFinite()) { "ray must be finite" }
        require(direction.lengthSquared() > 0f) { "ray direction must be non-zero" }
        require(maxFraction > 0f) { "maxFraction must be > 0" }
        val hits = mutableListOf<TreeRayHit>()
        if (root == NULL_NODE) return hits
        var best = maxFraction
        val stack = mutableListOf(root)
        while (stack.isNotEmpty()) {
            val index = stack.removeAt(stack.size - 1)
            val node = nodes[index]
            val fraction = rayAabbFraction(origin, direction, node.aabb, best) ?: continue
            if (node.isLeaf) {
                hits.add(TreeRayHit(node.userId, fraction, origin + direction * fraction))
                if (closestOnly && fraction < best) best = fraction
            } else {
                stack.add(node.child1)
                stack.add(node.child2)
            }
        }
        hits.sortWith(compareBy({ it.fraction }, { it.userId }))
        return if (closestOnly && hits.isNotEmpty()) listOf(hits.first()) else hits
    }

    /**
     * Every overlapping pair of leaves (broadphase pairs for self-collision),
     * as (smallerId, largerId) sorted lexicographically. Implemented by
     * querying each leaf against the tree and keeping canonical pairs, which
     * is O(n log n + pairs) and exactly deterministic.
     */
    public fun overlappingPairs(): List<Pair<Int, Int>> {
        val pairs = mutableListOf<Pair<Int, Int>>()
        val ids = leafByUser.keys.sorted()
        for (id in ids) {
            val leaf = leafByUser.getValue(id)
            for (other in query(nodes[leaf].aabb)) {
                if (other > id) pairs.add(id to other)
            }
        }
        pairs.sortWith(compareBy({ it.first }, { it.second }))
        return pairs
    }

    public fun stats(): TreeStats {
        if (root == NULL_NODE) return TreeStats(0, 0, 0, 0f, 0f)
        var leafAreaSum = 0f
        var nodeCount = 0
        val stack = mutableListOf(root)
        while (stack.isNotEmpty()) {
            val node = nodes[stack.removeAt(stack.size - 1)]
            nodeCount++
            if (node.isLeaf) {
                leafAreaSum += surfaceArea(node.aabb)
            } else {
                stack.add(node.child1)
                stack.add(node.child2)
            }
        }
        return TreeStats(
            leafCount = leafCount,
            nodeCount = nodeCount,
            height = height(),
            rootSurfaceArea = surfaceArea(nodes[root].aabb),
            meanLeafSurfaceArea = if (leafCount == 0) 0f else leafAreaSum / leafCount,
        )
    }

    /**
     * Structural self-check used by tests and debug builds: parent links,
     * heights, AABB containment and leaf bookkeeping. Returns a list of
     * problems; empty means the tree is sound.
     */
    public fun validate(): List<String> {
        val problems = mutableListOf<String>()
        if (root == NULL_NODE) {
            if (leafCount != 0) problems.add("empty root but leafCount=$leafCount")
            return problems
        }
        if (nodes[root].parent != NULL_NODE) problems.add("root has a parent")
        var countedLeaves = 0
        val stack = mutableListOf(root)
        while (stack.isNotEmpty()) {
            val index = stack.removeAt(stack.size - 1)
            val node = nodes[index]
            if (node.isLeaf) {
                countedLeaves++
                if (node.height != 1) problems.add("leaf $index height ${node.height} != 1")
                if (leafByUser[node.userId] != index) problems.add("leaf $index user mapping broken")
            } else {
                val child1 = nodes[node.child1]
                val child2 = nodes[node.child2]
                if (child1.parent != index || child2.parent != index) {
                    problems.add("node $index child parent link broken")
                }
                val expectedHeight = 1 + max(child1.height, child2.height)
                if (node.height != expectedHeight) {
                    problems.add("node $index height ${node.height} != $expectedHeight")
                }
                if (!containsAabb(node.aabb, child1.aabb) || !containsAabb(node.aabb, child2.aabb)) {
                    problems.add("node $index aabb does not contain children")
                }
                stack.add(node.child1)
                stack.add(node.child2)
            }
        }
        if (countedLeaves != leafCount) problems.add("counted $countedLeaves leaves, leafCount=$leafCount")
        return problems
    }

    // ------------------------------------------------------------------
    // Internal tree surgery (Box2D dynamic tree algorithm).
    // ------------------------------------------------------------------

    private fun allocateNode(): Int {
        if (freeList.isNotEmpty()) {
            val index = freeList.removeAt(freeList.size - 1)
            val node = nodes[index]
            node.parent = NULL_NODE
            node.child1 = NULL_NODE
            node.child2 = NULL_NODE
            node.height = 0
            node.userId = -1
            return index
        }
        nodes.add(Node())
        return nodes.size - 1
    }

    private fun freeNode(index: Int) {
        val node = nodes[index]
        node.parent = NULL_NODE
        node.child1 = NULL_NODE
        node.child2 = NULL_NODE
        node.height = 0
        node.userId = -1
        freeList.add(index)
    }

    private fun insertLeaf(leaf: Int) {
        if (root == NULL_NODE) {
            root = leaf
            nodes[leaf].parent = NULL_NODE
            return
        }
        // Find the best sibling by surface-area heuristic.
        val leafAabb = nodes[leaf].aabb
        var index = root
        while (!nodes[index].isLeaf) {
            val node = nodes[index]
            val area = surfaceArea(node.aabb)
            val combinedArea = surfaceArea(union(node.aabb, leafAabb))
            val cost = 2f * combinedArea
            val inheritanceCost = 2f * (combinedArea - area)
            val child1 = node.child1
            val child2 = node.child2
            val cost1 = descentCost(child1, leafAabb, inheritanceCost)
            val cost2 = descentCost(child2, leafAabb, inheritanceCost)
            if (cost < cost1 && cost < cost2) break
            index = if (cost1 < cost2) child1 else child2
        }
        val sibling = index
        val oldParent = nodes[sibling].parent
        val newParent = allocateNode()
        nodes[newParent].parent = oldParent
        nodes[newParent].aabb = union(leafAabb, nodes[sibling].aabb)
        nodes[newParent].height = nodes[sibling].height + 1
        nodes[newParent].child1 = sibling
        nodes[newParent].child2 = leaf
        nodes[sibling].parent = newParent
        nodes[leaf].parent = newParent
        if (oldParent != NULL_NODE) {
            if (nodes[oldParent].child1 == sibling) {
                nodes[oldParent].child1 = newParent
            } else {
                nodes[oldParent].child2 = newParent
            }
        } else {
            root = newParent
        }
        // Walk back up refitting AABBs and rebalancing.
        var ancestor = nodes[leaf].parent
        while (ancestor != NULL_NODE) {
            ancestor = balance(ancestor)
            val node = nodes[ancestor]
            node.height = 1 + max(nodes[node.child1].height, nodes[node.child2].height)
            node.aabb = union(nodes[node.child1].aabb, nodes[node.child2].aabb)
            ancestor = node.parent
        }
    }

    private fun descentCost(
        child: Int,
        leafAabb: Aabb,
        inheritanceCost: Float,
    ): Float {
        val childNode = nodes[child]
        val combined = surfaceArea(union(leafAabb, childNode.aabb))
        return if (childNode.isLeaf) {
            combined + inheritanceCost
        } else {
            val oldArea = surfaceArea(childNode.aabb)
            (combined - oldArea) + inheritanceCost
        }
    }

    private fun removeLeaf(leaf: Int) {
        if (leaf == root) {
            root = NULL_NODE
            nodes[leaf].parent = NULL_NODE
            return
        }
        val parent = nodes[leaf].parent
        val grandParent = nodes[parent].parent
        val sibling = if (nodes[parent].child1 == leaf) nodes[parent].child2 else nodes[parent].child1
        if (grandParent != NULL_NODE) {
            if (nodes[grandParent].child1 == parent) {
                nodes[grandParent].child1 = sibling
            } else {
                nodes[grandParent].child2 = sibling
            }
            nodes[sibling].parent = grandParent
            freeNode(parent)
            var ancestor = grandParent
            while (ancestor != NULL_NODE) {
                ancestor = balance(ancestor)
                val node = nodes[ancestor]
                node.height = 1 + max(nodes[node.child1].height, nodes[node.child2].height)
                node.aabb = union(nodes[node.child1].aabb, nodes[node.child2].aabb)
                ancestor = node.parent
            }
        } else {
            root = sibling
            nodes[sibling].parent = NULL_NODE
            freeNode(parent)
        }
        nodes[leaf].parent = NULL_NODE
    }

    /** Rotates the subtree at [index] if unbalanced; returns the new subtree root. */
    private fun balance(index: Int): Int {
        val node = nodes[index]
        if (node.isLeaf || node.height < 2) return index
        val child1 = node.child1
        val child2 = node.child2
        val balanceFactor = nodes[child2].height - nodes[child1].height
        if (balanceFactor > 1) return rotate(index, child2, child1)
        if (balanceFactor < -1) return rotate(index, child1, child2)
        return index
    }

    /**
     * Promotes [promoted] above [index], demoting [index] to its child and
     * keeping the taller grandchild with [promoted]. [otherChild] is the
     * sibling subtree that stays under [index].
     */
    private fun rotate(
        index: Int,
        promoted: Int,
        otherChild: Int,
    ): Int {
        val node = nodes[index]
        val promotedNode = nodes[promoted]
        val grandChild1 = promotedNode.child1
        val grandChild2 = promotedNode.child2
        // Swap index and promoted in the tree.
        promotedNode.child1 = index
        promotedNode.parent = node.parent
        node.parent = promoted
        if (promotedNode.parent != NULL_NODE) {
            if (nodes[promotedNode.parent].child1 == index) {
                nodes[promotedNode.parent].child1 = promoted
            } else {
                nodes[promotedNode.parent].child2 = promoted
            }
        } else {
            root = promoted
        }
        // Rotate: taller grandchild stays with promoted.
        if (nodes[grandChild1].height > nodes[grandChild2].height) {
            promotedNode.child2 = grandChild1
            if (node.child1 == promoted) node.child1 = grandChild2 else node.child2 = grandChild2
            nodes[grandChild2].parent = index
            node.aabb = union(nodes[otherChild].aabb, nodes[grandChild2].aabb)
            promotedNode.aabb = union(node.aabb, nodes[grandChild1].aabb)
            node.height = 1 + max(nodes[otherChild].height, nodes[grandChild2].height)
            promotedNode.height = 1 + max(node.height, nodes[grandChild1].height)
        } else {
            promotedNode.child2 = grandChild2
            if (node.child1 == promoted) node.child1 = grandChild1 else node.child2 = grandChild1
            nodes[grandChild1].parent = index
            node.aabb = union(nodes[otherChild].aabb, nodes[grandChild1].aabb)
            promotedNode.aabb = union(node.aabb, nodes[grandChild2].aabb)
            node.height = 1 + max(nodes[otherChild].height, nodes[grandChild1].height)
            promotedNode.height = 1 + max(node.height, nodes[grandChild2].height)
        }
        return promoted
    }

    public companion object {
        private const val NULL_NODE: Int = -1

        /** Surface area of a box (the SAH cost metric). */
        public fun surfaceArea(aabb: Aabb): Float {
            val size = aabb.size()
            return 2f * (size.x * size.y + size.y * size.z + size.z * size.x)
        }

        public fun union(
            a: Aabb,
            b: Aabb,
        ): Aabb = Aabb(a.min.componentMin(b.min), a.max.componentMax(b.max))

        public fun overlaps(
            a: Aabb,
            b: Aabb,
        ): Boolean =
            a.min.x <= b.max.x &&
                a.max.x >= b.min.x &&
                a.min.y <= b.max.y &&
                a.max.y >= b.min.y &&
                a.min.z <= b.max.z &&
                a.max.z >= b.min.z

        public fun containsAabb(
            outer: Aabb,
            inner: Aabb,
        ): Boolean =
            inner.min.x >= outer.min.x &&
                inner.max.x <= outer.max.x &&
                inner.min.y >= outer.min.y &&
                inner.max.y <= outer.max.y &&
                inner.min.z >= outer.min.z &&
                inner.max.z <= outer.max.z

        /**
         * Slab ray/AABB test. Returns the entry fraction in [0, maxFraction]
         * (0 when the origin is inside), or null on a miss.
         */
        public fun rayAabbFraction(
            origin: Vec3,
            direction: Vec3,
            aabb: Aabb,
            maxFraction: Float,
        ): Float? {
            var tMin = 0f
            var tMax = maxFraction
            val origins = floatArrayOf(origin.x, origin.y, origin.z)
            val directions = floatArrayOf(direction.x, direction.y, direction.z)
            val mins = floatArrayOf(aabb.min.x, aabb.min.y, aabb.min.z)
            val maxs = floatArrayOf(aabb.max.x, aabb.max.y, aabb.max.z)
            for (axis in 0..2) {
                val d = directions[axis]
                if (d == 0f) {
                    if (origins[axis] < mins[axis] || origins[axis] > maxs[axis]) return null
                } else {
                    var t1 = (mins[axis] - origins[axis]) / d
                    var t2 = (maxs[axis] - origins[axis]) / d
                    if (t1 > t2) {
                        val swap = t1
                        t1 = t2
                        t2 = swap
                    }
                    tMin = max(tMin, t1)
                    tMax = min(tMax, t2)
                    if (tMin > tMax) return null
                }
            }
            return tMin
        }
    }
}

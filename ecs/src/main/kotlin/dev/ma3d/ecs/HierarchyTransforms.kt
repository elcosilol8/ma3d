package dev.ma3d.ecs

import dev.ma3d.math.Mat4
import dev.ma3d.math.Mat4Ops
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3

/**
 * Scene hierarchy over ECS entities: friendly parent/child structure on top of
 * the flat archetype world, as decided for Ma3d (ECS underneath, scenes above).
 *
 * Local transforms compose down the tree into cached world transforms. Edits
 * mark only the affected subtree dirty, and [updateWorldTransforms]
 * recomputes exactly those nodes in parent-before-child order, returning how
 * many were touched so profiling can prove the dirty tracking works.
 * Reparenting can preserve the world transform, cycles are rejected, and
 * removing a node reparents or destroys its subtree explicitly — never
 * silently.
 */
public class HierarchyTransforms {
    private class Node(
        val entity: Entity,
        var local: Transform,
        var parent: Entity?,
    ) {
        val children: MutableList<Entity> = mutableListOf()
        var world: Transform = local
        var worldMatrix: Mat4 = local.toMatrix()
        var dirty: Boolean = true
    }

    private val nodes: LinkedHashMap<Entity, Node> = linkedMapOf()

    public val nodeCount: Int get() = nodes.size

    public fun contains(entity: Entity): Boolean = entity in nodes

    /** Adds a node; [parent] must already exist when given. */
    public fun add(
        entity: Entity,
        local: Transform = Transform.IDENTITY,
        parent: Entity? = null,
    ) {
        require(entity !in nodes) { "entity $entity already in hierarchy" }
        if (parent != null) require(parent in nodes) { "parent $parent not in hierarchy" }
        nodes[entity] = Node(entity, local, parent)
        if (parent != null) nodes.getValue(parent).children.add(entity)
    }

    public fun parentOf(entity: Entity): Entity? = node(entity).parent

    public fun childrenOf(entity: Entity): List<Entity> = node(entity).children.toList()

    public fun localTransform(entity: Entity): Transform = node(entity).local

    /** Roots in insertion order. */
    public fun roots(): List<Entity> = nodes.values.filter { it.parent == null }.map { it.entity }

    /** Depth of a node (roots are 0). */
    public fun depthOf(entity: Entity): Int {
        var depth = 0
        var cursor = node(entity).parent
        while (cursor != null) {
            depth++
            cursor = nodes.getValue(cursor).parent
        }
        return depth
    }

    /** True when [candidate] is [entity] itself or one of its descendants. */
    public fun isDescendantOf(
        candidate: Entity,
        entity: Entity,
    ): Boolean {
        var cursor: Entity? = candidate
        while (cursor != null) {
            if (cursor == entity) return true
            cursor = nodes[cursor]?.parent
        }
        return false
    }

    /** Subtree rooted at [entity], parent before children, siblings in insertion order. */
    public fun subtree(entity: Entity): List<Entity> {
        node(entity)
        val out = ArrayList<Entity>()
        val stack = ArrayDeque<Entity>()
        stack.addLast(entity)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            out.add(current)
            val children = nodes.getValue(current).children
            for (i in children.indices.reversed()) stack.addLast(children[i])
        }
        return out
    }

    /** Ancestors from the immediate parent up to the root. */
    public fun ancestors(entity: Entity): List<Entity> {
        val out = ArrayList<Entity>()
        var cursor = node(entity).parent
        while (cursor != null) {
            out.add(cursor)
            cursor = nodes.getValue(cursor).parent
        }
        return out
    }

    /** Sets the local transform and dirties the subtree. */
    public fun setLocalTransform(
        entity: Entity,
        local: Transform,
    ) {
        val node = node(entity)
        node.local = local
        markDirty(entity)
    }

    public fun setLocalPosition(
        entity: Entity,
        position: Vec3,
    ) {
        val node = node(entity)
        setLocalTransform(entity, node.local.copy(position = position))
    }

    public fun setLocalRotation(
        entity: Entity,
        rotation: Quat,
    ) {
        val node = node(entity)
        setLocalTransform(entity, node.local.copy(rotation = rotation.normalized()))
    }

    public fun setLocalScale(
        entity: Entity,
        scale: Vec3,
    ) {
        val node = node(entity)
        setLocalTransform(entity, node.local.copy(scale = scale))
    }

    /**
     * Moves [entity] under [newParent] (null for root). With
     * [keepWorldTransform] the local transform is recomputed so the node does
     * not visibly move; this needs world transforms to be current, so the
     * hierarchy updates first. Cycles are rejected.
     */
    public fun reparent(
        entity: Entity,
        newParent: Entity?,
        keepWorldTransform: Boolean = false,
    ) {
        val node = node(entity)
        if (newParent != null) {
            require(newParent in nodes) { "parent $newParent not in hierarchy" }
            require(!isDescendantOf(newParent, entity)) { "reparenting $entity under $newParent would create a cycle" }
        }
        if (node.parent == newParent) return
        val preservedWorld =
            if (keepWorldTransform) {
                updateWorldTransforms()
                node.worldMatrix
            } else {
                null
            }
        node.parent?.let { nodes.getValue(it).children.remove(entity) }
        node.parent = newParent
        if (newParent != null) nodes.getValue(newParent).children.add(entity)
        if (preservedWorld != null) {
            val parentWorld = if (newParent != null) nodes.getValue(newParent).worldMatrix else Mat4.IDENTITY
            val localMatrix = Mat4Ops.inverse(parentWorld) * preservedWorld
            node.local = Mat4Ops.decompose(localMatrix)
        }
        markDirty(entity)
    }

    /** How a removed node's children are handled. */
    public enum class RemovalPolicy {
        /** Children move up to the removed node's parent (or become roots). */
        REPARENT_TO_PARENT,

        /** The whole subtree is removed. */
        DESTROY_SUBTREE,

        /** Removal fails while the node still has children. */
        REQUIRE_LEAF,
    }

    /** Removes a node according to [policy]; returns every removed entity. */
    public fun remove(
        entity: Entity,
        policy: RemovalPolicy = RemovalPolicy.REPARENT_TO_PARENT,
    ): List<Entity> {
        val node = node(entity)
        return when (policy) {
            RemovalPolicy.REQUIRE_LEAF -> {
                require(node.children.isEmpty()) { "entity $entity still has children" }
                detach(entity)
                listOf(entity)
            }
            RemovalPolicy.DESTROY_SUBTREE -> {
                val removed = subtree(entity)
                detach(entity)
                for (member in removed) nodes.remove(member)
                removed
            }
            RemovalPolicy.REPARENT_TO_PARENT -> {
                val children = node.children.toList()
                val parent = node.parent
                detach(entity)
                nodes.remove(entity)
                for (child in children) {
                    val childNode = nodes.getValue(child)
                    childNode.parent = parent
                    if (parent != null) nodes.getValue(parent).children.add(child)
                    markDirty(child)
                }
                listOf(entity)
            }
        }
    }

    private fun detach(entity: Entity) {
        val node = nodes.getValue(entity)
        node.parent?.let { nodes.getValue(it).children.remove(entity) }
        node.parent = null
    }

    private fun markDirty(entity: Entity) {
        val stack = ArrayDeque<Entity>()
        stack.addLast(entity)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val node = nodes.getValue(current)
            node.dirty = true
            for (child in node.children) stack.addLast(child)
        }
    }

    public fun isDirty(entity: Entity): Boolean = node(entity).dirty

    /**
     * Recomputes world transforms for dirty nodes, parents first. Returns the
     * number of nodes recomputed; a clean hierarchy returns 0.
     */
    public fun updateWorldTransforms(): Int {
        var recomputed = 0
        // Insertion order is not guaranteed parent-first after reparenting, so
        // walk from the roots.
        val stack = ArrayDeque<Entity>()
        for (root in roots().asReversed()) stack.addLast(root)
        while (stack.isNotEmpty()) {
            val entity = stack.removeLast()
            val node = nodes.getValue(entity)
            if (node.dirty) {
                val parent = node.parent
                if (parent == null) {
                    node.world = node.local
                    node.worldMatrix = node.local.toMatrix()
                } else {
                    val parentNode = nodes.getValue(parent)
                    node.world = parentNode.world.compose(node.local)
                    node.worldMatrix = parentNode.worldMatrix * node.local.toMatrix()
                }
                node.dirty = false
                recomputed++
            }
            for (i in node.children.indices.reversed()) stack.addLast(node.children[i])
        }
        return recomputed
    }

    /** World transform, updating dirty nodes first. */
    public fun worldTransform(entity: Entity): Transform {
        updateWorldTransforms()
        return node(entity).world
    }

    /** World matrix, updating dirty nodes first. */
    public fun worldMatrix(entity: Entity): Mat4 {
        updateWorldTransforms()
        return node(entity).worldMatrix
    }

    public fun worldPosition(entity: Entity): Vec3 = worldTransform(entity).position

    /** Converts a world-space point into [entity]'s local space. */
    public fun worldToLocal(
        entity: Entity,
        point: Vec3,
    ): Vec3 = Mat4Ops.inverse(worldMatrix(entity)).transformPoint(point)

    /** Converts a local-space point of [entity] into world space. */
    public fun localToWorld(
        entity: Entity,
        point: Vec3,
    ): Vec3 = worldMatrix(entity).transformPoint(point)

    /**
     * Axis-aligned bounds of the subtree's world positions, expanded by
     * [padding]. Returns null for an empty hierarchy.
     */
    public fun subtreeBounds(
        entity: Entity,
        padding: Float = 0f,
    ): Pair<Vec3, Vec3>? {
        val members = subtree(entity)
        if (members.isEmpty()) return null
        updateWorldTransforms()
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        for (member in members) {
            val position = nodes.getValue(member).world.position
            minX = minOf(minX, position.x)
            minY = minOf(minY, position.y)
            minZ = minOf(minZ, position.z)
            maxX = maxOf(maxX, position.x)
            maxY = maxOf(maxY, position.y)
            maxZ = maxOf(maxZ, position.z)
        }
        return Vec3(minX - padding, minY - padding, minZ - padding) to
            Vec3(maxX + padding, maxY + padding, maxZ + padding)
    }

    /**
     * Finds the deepest node whose world position is within [radius] of
     * [point] — the picking helper Studio uses for viewport clicks. Ties go
     * to the deeper node, then to insertion order.
     */
    public fun pickNearest(
        point: Vec3,
        radius: Float,
    ): Entity? {
        require(radius >= 0f) { "radius must not be negative" }
        updateWorldTransforms()
        var best: Entity? = null
        var bestDistance = radius
        var bestDepth = -1
        for (node in nodes.values) {
            val distance = node.world.position.distanceTo(point)
            val depth = depthOf(node.entity)
            if (distance < bestDistance || (distance == bestDistance && depth > bestDepth)) {
                best = node.entity
                bestDistance = distance
                bestDepth = depth
            }
        }
        return best
    }

    /** Structural validation: parent/child links agree and no cycles exist. */
    public fun validate(): List<String> {
        val problems = ArrayList<String>()
        for (node in nodes.values) {
            val parent = node.parent
            if (parent != null) {
                val parentNode = nodes[parent]
                if (parentNode == null) {
                    problems.add("${node.entity} has missing parent $parent")
                } else if (node.entity !in parentNode.children) {
                    problems.add("${node.entity} not listed among children of $parent")
                }
            }
            for (child in node.children) {
                val childNode = nodes[child]
                if (childNode == null) {
                    problems.add("${node.entity} lists missing child $child")
                } else if (childNode.parent != node.entity) {
                    problems.add("child $child of ${node.entity} points at ${childNode.parent}")
                }
            }
            if (isDescendantOf(node.entity, node.entity) && node.parent != null) {
                // isDescendantOf(x, x) is trivially true; check the parent chain length instead.
                var cursor = node.parent
                var steps = 0
                while (cursor != null && steps <= nodes.size) {
                    cursor = nodes[cursor]?.parent
                    steps++
                }
                if (steps > nodes.size) problems.add("cycle in ancestry of ${node.entity}")
            }
        }
        return problems
    }

    private fun node(entity: Entity): Node = nodes[entity] ?: throw NoSuchElementException("entity $entity not in hierarchy")
}

/**
 * Ghost entities: lightweight predicted copies of remote entities that exist
 * only for interpolation and prediction, never in the authoritative world.
 * A ghost mirrors a source entity's transform with an offset and a lifetime;
 * when the authoritative state arrives the ghost blends into it and retires,
 * which hides correction pops. Ghosts are identified by negative indices so
 * they can never collide with real entities.
 */
public class GhostEntityPool(
    public val maxGhosts: Int = 1024,
) {
    /** One ghost: what it mirrors, where it renders, and how it fades out. */
    public data class Ghost(
        public val ghost: Entity,
        public val source: Entity,
        public var transform: Transform,
        public var authoritative: Transform,
        public var blend: Float,
        public var ageTicks: Int,
    )

    private val ghosts: LinkedHashMap<Entity, Ghost> = linkedMapOf()
    private var nextGhostIndex: Int = -1

    public val ghostCount: Int get() = ghosts.size

    init {
        require(maxGhosts >= 1) { "maxGhosts must be positive" }
    }

    /**
     * Spawns a ghost mirroring [source] at [predicted]; returns null when the
     * pool is full (the caller then renders the authoritative state directly).
     */
    public fun spawn(
        source: Entity,
        predicted: Transform,
    ): Entity? {
        if (ghosts.size >= maxGhosts) return null
        val ghostEntity = Entity(-nextGhostIndex, 0)
        nextGhostIndex--
        // Ghost ids use the generation field as a marker: real entities from
        // the world use generation >= 0 with small indices; ghosts carry a
        // monotonically increasing index offset by GHOST_INDEX_BASE.
        val marked = Entity(GHOST_INDEX_BASE + ghostEntity.index, GHOST_GENERATION)
        ghosts[marked] = Ghost(marked, source, predicted, predicted, 0f, 0)
        return marked
    }

    public fun isGhost(entity: Entity): Boolean = entity.generation == GHOST_GENERATION && entity in ghosts

    public fun ghost(entity: Entity): Ghost? = ghosts[entity]

    public fun ghostForSource(source: Entity): Ghost? = ghosts.values.firstOrNull { it.source == source }

    /** Feeds the authoritative transform; the ghost blends toward it. */
    public fun reconcile(
        ghost: Entity,
        authoritative: Transform,
    ) {
        ghosts[ghost]?.authoritative = authoritative
    }

    /**
     * Advances blending by [blendPerTick] and ages ghosts; ghosts that fully
     * blended or exceeded [maxAgeTicks] retire and are returned.
     */
    public fun tick(
        blendPerTick: Float,
        maxAgeTicks: Int = Int.MAX_VALUE,
    ): List<Entity> {
        require(blendPerTick in 0f..1f) { "blendPerTick out of range" }
        val retired = ArrayList<Entity>()
        val iterator = ghosts.entries.iterator()
        while (iterator.hasNext()) {
            val (entity, ghost) = iterator.next()
            ghost.ageTicks++
            ghost.blend = minOf(1f, ghost.blend + blendPerTick)
            ghost.transform = blendTransforms(ghost.transform, ghost.authoritative, ghost.blend)
            if (ghost.blend >= 1f || ghost.ageTicks > maxAgeTicks) {
                retired.add(entity)
                iterator.remove()
            }
        }
        return retired
    }

    public fun retire(ghost: Entity): Boolean = ghosts.remove(ghost) != null

    public fun clear() {
        ghosts.clear()
    }

    private fun blendTransforms(
        from: Transform,
        to: Transform,
        t: Float,
    ): Transform =
        Transform(
            position = from.position.lerp(to.position, t),
            rotation = from.rotation.slerp(to.rotation, t),
            scale = from.scale.lerp(to.scale, t),
        )

    public companion object {
        /** Generation marker distinguishing ghosts from authoritative entities. */
        public const val GHOST_GENERATION: Int = Int.MAX_VALUE

        /** Index offset so ghost indices never collide with world indices. */
        public const val GHOST_INDEX_BASE: Int = 1_000_000_000
    }
}

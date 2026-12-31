package dev.ma3d.ecs

/**
 * Entity relations and hierarchy.
 *
 * [RelationStore] holds typed (source, target) pairs: parent/child,
 * owns, targets, attached-to, etc. Queries are deterministic (ascending
 * entity index). [Hierarchy] specialises the parent relation with cycle
 * prevention, traversal, reparenting and subtree operations.
 */

public data class Relation(
    public val kind: String,
    public val source: Entity,
    public val target: Entity,
) {
    init {
        require(kind.isNotBlank()) { "relation kind must not be blank" }
    }
}

public class RelationStore {
    private val relations: MutableSet<Relation> = mutableSetOf()

    public fun add(
        kind: String,
        source: Entity,
        target: Entity,
    ): Boolean = relations.add(Relation(kind, source, target))

    public fun remove(
        kind: String,
        source: Entity,
        target: Entity,
    ): Boolean = relations.remove(Relation(kind, source, target))

    public fun has(
        kind: String,
        source: Entity,
        target: Entity,
    ): Boolean = Relation(kind, source, target) in relations

    /** Targets of [source] under [kind], ascending by index. */
    public fun targetsOf(
        kind: String,
        source: Entity,
    ): List<Entity> =
        relations
            .filter { it.kind == kind && it.source == source }
            .map { it.target }
            .sortedBy { it.index }

    /** Sources pointing at [target] under [kind], ascending by index. */
    public fun sourcesOf(
        kind: String,
        target: Entity,
    ): List<Entity> =
        relations
            .filter { it.kind == kind && it.target == target }
            .map { it.source }
            .sortedBy { it.index }

    public fun relationsOf(kind: String): List<Relation> =
        relations
            .filter { it.kind == kind }
            .sortedWith(compareBy<Relation> { it.source.index }.thenBy { it.target.index })

    public fun kinds(): List<String> = relations.map { it.kind }.distinct().sorted()

    public val size: Int get() = relations.size

    /** Removes every relation touching [entity] (call on destroy). */
    public fun removeAllFor(entity: Entity): Int {
        val before = relations.size
        relations.removeAll { it.source == entity || it.target == entity }
        return before - relations.size
    }

    public fun removeKind(kind: String): Int {
        val before = relations.size
        relations.removeAll { it.kind == kind }
        return before - relations.size
    }

    public fun clear() {
        relations.clear()
    }

    /** Entities reachable from [start] following [kind] edges (BFS, sorted). */
    public fun reachable(
        kind: String,
        start: Entity,
    ): List<Entity> {
        val visited = mutableSetOf<Entity>()
        val queue = ArrayDeque<Entity>()
        queue.add(start)
        visited.add(start)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (target in targetsOf(kind, current)) {
                if (visited.add(target)) queue.add(target)
            }
        }
        visited.remove(start)
        return visited.sortedBy { it.index }
    }
}

/**
 * Parent/child hierarchy over entities. Each child has at most one parent;
 * cycles are rejected. Traversal is deterministic: children ascending by
 * index, depth-first pre-order.
 */
public class Hierarchy {
    private val parentOf: MutableMap<Entity, Entity> = mutableMapOf()
    private val childrenOf: MutableMap<Entity, MutableSet<Entity>> = mutableMapOf()

    public companion object {
        public const val PARENT_KIND: String = "parent"
    }

    /**
     * Sets [child]'s parent to [parent] (null detaches). Returns false when
     * the change would create a cycle or parent == child.
     */
    public fun setParent(
        child: Entity,
        parent: Entity?,
    ): Boolean {
        if (parent == child) return false
        if (parent != null && isAncestorOf(child, parent)) return false
        val oldParent = parentOf[child]
        if (oldParent == parent) return true
        if (oldParent != null) {
            childrenOf[oldParent]?.remove(child)
        }
        if (parent == null) {
            parentOf.remove(child)
        } else {
            parentOf[child] = parent
            childrenOf.getOrPut(parent) { mutableSetOf() }.add(child)
        }
        return true
    }

    public fun parent(entity: Entity): Entity? = parentOf[entity]

    public fun children(entity: Entity): List<Entity> = (childrenOf[entity] ?: emptySet()).sortedBy { it.index }

    public fun hasParent(entity: Entity): Boolean = entity in parentOf

    public fun isRoot(entity: Entity): Boolean = entity !in parentOf

    /** Ancestors from immediate parent up to the root. */
    public fun ancestors(entity: Entity): List<Entity> {
        val out = mutableListOf<Entity>()
        var current = parentOf[entity]
        while (current != null) {
            out.add(current)
            current = parentOf[current]
        }
        return out
    }

    public fun rootOf(entity: Entity): Entity = ancestors(entity).lastOrNull() ?: entity

    public fun depthOf(entity: Entity): Int = ancestors(entity).size

    /** True when [candidate] is an ancestor of [entity] (strict). */
    public fun isAncestorOf(
        candidate: Entity,
        entity: Entity,
    ): Boolean = candidate in ancestors(entity)

    public fun isDescendantOf(
        entity: Entity,
        candidate: Entity,
    ): Boolean = isAncestorOf(candidate, entity)

    /** All descendants, depth-first pre-order, children ascending. */
    public fun descendants(entity: Entity): List<Entity> {
        val out = mutableListOf<Entity>()

        fun visit(current: Entity) {
            for (child in children(current)) {
                out.add(child)
                visit(child)
            }
        }
        visit(entity)
        return out
    }

    /** Subtree including [entity] itself, pre-order. */
    public fun subtree(entity: Entity): List<Entity> = listOf(entity) + descendants(entity)

    public fun siblings(entity: Entity): List<Entity> {
        val parent = parentOf[entity] ?: return emptyList()
        return children(parent).filter { it != entity }
    }

    /** Lowest common ancestor, or null when in different trees. */
    public fun lowestCommonAncestor(
        a: Entity,
        b: Entity,
    ): Entity? {
        if (a == b) return a
        val ancestorsA = (listOf(a) + ancestors(a)).toSet()
        var current: Entity? = b
        while (current != null) {
            if (current in ancestorsA) return current
            current = parentOf[current]
        }
        return null
    }

    /**
     * Removes [entity] from the hierarchy. Children are reparented to
     * [entity]'s parent when [reparentChildren] is set, else detached.
     * Returns the affected children.
     */
    public fun remove(
        entity: Entity,
        reparentChildren: Boolean = true,
    ): List<Entity> {
        val kids = children(entity)
        val parent = parentOf[entity]
        for (kid in kids) {
            setParent(kid, if (reparentChildren) parent else null)
        }
        setParent(entity, null)
        childrenOf.remove(entity)
        return kids
    }

    /** All roots among [entities], ascending. */
    public fun roots(entities: List<Entity>): List<Entity> = entities.filter { isRoot(it) }.sortedBy { it.index }

    /** Exports parent relations into a [RelationStore]. */
    public fun exportTo(store: RelationStore) {
        for ((child, parent) in parentOf.entries.sortedBy { it.key.index }) {
            store.add(PARENT_KIND, child, parent)
        }
    }

    public fun clear() {
        parentOf.clear()
        childrenOf.clear()
    }
}

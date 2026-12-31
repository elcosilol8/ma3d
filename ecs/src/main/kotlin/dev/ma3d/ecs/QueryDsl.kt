package dev.ma3d.ecs

import kotlin.reflect.KClass

// Composable query filters beyond [QuerySpec]'s withAll/withAny/without:
// boolean algebra over component presence, value predicates, change
// detection, sorting, pagination and grouping. Every result is ascending by
// entity index unless an explicit sort is requested, keeping the module's
// determinism contract.

/** Predicate over (world, entity) with boolean combinators. */
public fun interface EntityFilter {
    public fun matches(
        world: World,
        entity: Entity,
    ): Boolean

    public infix fun and(other: EntityFilter): EntityFilter =
        EntityFilter { world, entity -> matches(world, entity) && other.matches(world, entity) }

    public infix fun or(other: EntityFilter): EntityFilter =
        EntityFilter { world, entity -> matches(world, entity) || other.matches(world, entity) }

    public fun not(): EntityFilter = EntityFilter { world, entity -> !matches(world, entity) }
}

public object Filters {
    public fun all(): EntityFilter = EntityFilter { _, _ -> true }

    public fun none(): EntityFilter = EntityFilter { _, _ -> false }

    public fun has(type: KClass<*>): EntityFilter = EntityFilter { world, entity -> world.has(entity, type) }

    public inline fun <reified T : Component> has(): EntityFilter = has(T::class)

    public fun hasAll(vararg types: KClass<*>): EntityFilter = EntityFilter { world, entity -> types.all { world.has(entity, it) } }

    public fun hasAny(vararg types: KClass<*>): EntityFilter = EntityFilter { world, entity -> types.any { world.has(entity, it) } }

    public fun hasNone(vararg types: KClass<*>): EntityFilter = EntityFilter { world, entity -> types.none { world.has(entity, it) } }

    /** Exactly [count] of [types] present (e.g. exactly one of a marker set). */
    public fun hasExactly(
        count: Int,
        vararg types: KClass<*>,
    ): EntityFilter {
        require(count in 0..types.size) { "count must be in 0..${types.size}" }
        return EntityFilter { world, entity -> types.count { world.has(entity, it) } == count }
    }

    /** Component value predicate; entities without the component do not match. */
    public fun <T : Component> where(
        type: KClass<T>,
        predicate: (T) -> Boolean,
    ): EntityFilter =
        EntityFilter { world, entity ->
            val component = world.get(entity, type)
            component != null && predicate(component)
        }

    public inline fun <reified T : Component> where(noinline predicate: (T) -> Boolean): EntityFilter = where(T::class, predicate)

    public fun indexIn(range: IntRange): EntityFilter = EntityFilter { _, entity -> entity.index in range }

    public fun fromSpec(spec: QuerySpec): EntityFilter = EntityFilter { world, entity -> spec.matches(world, entity) }
}

/** Fluent query over a [World]: filter, sort, paginate, project. */
public class WorldQuery(
    public val world: World,
    private val filter: EntityFilter = Filters.all(),
) {
    private var comparator: Comparator<Entity>? = null
    private var offset: Int = 0
    private var limit: Int = Int.MAX_VALUE

    public fun filter(filter: EntityFilter): WorldQuery = WorldQuery(world, this.filter and filter).also { it.copyWindowFrom(this) }

    public fun where(filter: EntityFilter): WorldQuery = filter(filter)

    public fun sortedBy(comparator: Comparator<Entity>): WorldQuery {
        this.comparator = comparator
        return this
    }

    public fun <K : Comparable<K>> sortedByKey(key: (World, Entity) -> K): WorldQuery {
        comparator = compareBy { entity -> key(world, entity) }
        return this
    }

    public fun offset(count: Int): WorldQuery {
        require(count >= 0) { "offset must be >= 0" }
        offset = count
        return this
    }

    public fun limit(count: Int): WorldQuery {
        require(count >= 0) { "limit must be >= 0" }
        limit = count
        return this
    }

    public fun page(
        pageIndex: Int,
        pageSize: Int,
    ): WorldQuery {
        require(pageIndex >= 0 && pageSize > 0) { "invalid page $pageIndex/$pageSize" }
        offset = pageIndex * pageSize
        limit = pageSize
        return this
    }

    /** Matching entities: filtered, sorted (index order by default), windowed. */
    public fun entities(): List<Entity> {
        var result = world.entities().filter { filter.matches(world, it) }
        comparator?.let { result = result.sortedWith(it) }
        if (offset > 0) result = result.drop(offset)
        if (limit != Int.MAX_VALUE) result = result.take(limit)
        return result
    }

    /** Count ignoring offset/limit. */
    public fun count(): Int = world.entities().count { filter.matches(world, it) }

    public fun firstOrNull(): Entity? = entities().firstOrNull()

    public fun any(): Boolean = world.entities().any { filter.matches(world, it) }

    public fun forEach(visitor: (Entity) -> Unit) {
        for (entity in entities()) visitor(entity)
    }

    public fun <R> map(transform: (World, Entity) -> R): List<R> = entities().map { transform(world, it) }

    /** Groups matches by a key; groups appear in first-match order. */
    public fun <K> groupBy(key: (World, Entity) -> K): Map<K, List<Entity>> {
        val groups = linkedMapOf<K, MutableList<Entity>>()
        for (entity in entities()) {
            groups.getOrPut(key(world, entity)) { mutableListOf() }.add(entity)
        }
        return groups
    }

    /** Splits matches into (matching [predicate], the rest), order preserved. */
    public fun partition(predicate: (World, Entity) -> Boolean): Pair<List<Entity>, List<Entity>> {
        val yes = mutableListOf<Entity>()
        val no = mutableListOf<Entity>()
        for (entity in entities()) {
            if (predicate(world, entity)) yes.add(entity) else no.add(entity)
        }
        return yes to no
    }

    private fun copyWindowFrom(other: WorldQuery) {
        comparator = other.comparator
        offset = other.offset
        limit = other.limit
    }
}

public fun World.query(): WorldQuery = WorldQuery(this)

public fun World.query(filter: EntityFilter): WorldQuery = WorldQuery(this, filter)

/**
 * Change detection over a [World] by snapshot diffing: remembers component
 * presence/value identity per entity and reports added/removed/changed since
 * the last [snapshot]. Components are compared by equality, so immutable
 * data-class components give precise change sets without tick bookkeeping.
 */
public class ChangeTracker(
    public val world: World,
    public val trackedTypes: List<KClass<*>>,
) {
    private var baseline: Map<Entity, Map<KClass<*>, Any>> = emptyMap()

    public class ChangeSet(
        public val added: Map<Entity, List<KClass<*>>>,
        public val removed: Map<Entity, List<KClass<*>>>,
        public val changed: Map<Entity, List<KClass<*>>>,
        public val spawned: List<Entity>,
        public val destroyed: List<Entity>,
    ) {
        public val isEmpty: Boolean
            get() = added.isEmpty() && removed.isEmpty() && changed.isEmpty() && spawned.isEmpty() && destroyed.isEmpty()

        /** Entities touched in any way, ascending by index. */
        public fun touchedEntities(): List<Entity> =
            (added.keys + removed.keys + changed.keys + spawned + destroyed).toSet().sortedBy { it.index }
    }

    /** Records the current state as the new baseline. */
    public fun snapshot() {
        baseline = capture()
    }

    /** Diffs current state against the baseline without moving the baseline. */
    public fun diff(): ChangeSet {
        val current = capture()
        val added = mutableMapOf<Entity, List<KClass<*>>>()
        val removed = mutableMapOf<Entity, List<KClass<*>>>()
        val changed = mutableMapOf<Entity, List<KClass<*>>>()
        for ((entity, components) in current) {
            val before = baseline[entity] ?: continue
            val addedTypes = components.keys.filter { it !in before }
            val removedTypes = before.keys.filter { it !in components }
            val changedTypes = components.keys.filter { it in before && before[it] != components[it] }
            if (addedTypes.isNotEmpty()) added[entity] = addedTypes.sortedBy { it.qualifiedName ?: "" }
            if (removedTypes.isNotEmpty()) removed[entity] = removedTypes.sortedBy { it.qualifiedName ?: "" }
            if (changedTypes.isNotEmpty()) changed[entity] = changedTypes.sortedBy { it.qualifiedName ?: "" }
        }
        val spawned = current.keys.filter { it !in baseline }.sortedBy { it.index }
        val destroyed = baseline.keys.filter { it !in current }.sortedBy { it.index }
        return ChangeSet(added, removed, changed, spawned, destroyed)
    }

    /** Diffs and advances the baseline in one step (per-frame usage). */
    public fun poll(): ChangeSet {
        val result = diff()
        snapshot()
        return result
    }

    private fun capture(): Map<Entity, Map<KClass<*>, Any>> {
        val result = mutableMapOf<Entity, Map<KClass<*>, Any>>()
        for (entity in world.entities()) {
            val components = mutableMapOf<KClass<*>, Any>()
            for (type in trackedTypes) {
                @Suppress("UNCHECKED_CAST")
                val component = world.get(entity, type as KClass<Component>)
                if (component != null) components[type] = component
            }
            result[entity] = components
        }
        return result
    }
}

/** Entities whose [type] component changed in [world] since [tracker] baselined. */
public fun ChangeTracker.entitiesWithChanged(type: KClass<*>): List<Entity> {
    val changeSet = diff()
    return (changeSet.added.entries + changeSet.changed.entries)
        .filter { type in it.value }
        .map { it.key }
        .sortedBy { it.index }
}

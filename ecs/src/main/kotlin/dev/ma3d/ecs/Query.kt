package dev.ma3d.ecs

import kotlin.reflect.KClass

/**
 * Advanced queries over [World] and [ArchetypeWorld].
 *
 * [QuerySpec] expresses withAll / withAny / without component filters.
 * Results are always ascending by entity index (the module determinism
 * contract), regardless of storage layout. Typed helpers query2..query4
 * cover the common system signatures without manual get() chains.
 */

public class QuerySpec(
    public val withAll: List<KClass<*>> = emptyList(),
    public val withAny: List<KClass<*>> = emptyList(),
    public val without: List<KClass<*>> = emptyList(),
) {
    public fun matches(
        world: World,
        entity: Entity,
    ): Boolean {
        for (type in withAll) {
            if (!world.has(entity, type)) return false
        }
        if (withAny.isNotEmpty() && withAny.none { world.has(entity, it) }) {
            return false
        }
        for (type in without) {
            if (world.has(entity, type)) return false
        }
        return true
    }

    public fun matchesArchetype(
        world: ArchetypeWorld,
        entity: Entity,
    ): Boolean {
        val types = world.componentsOf(entity).map { it::class }.toSet()
        if (!types.containsAll(withAll)) return false
        if (withAny.isNotEmpty() && withAny.none { it in types }) return false
        if (without.any { it in types }) return false
        return true
    }

    public class Builder {
        private val all: MutableList<KClass<*>> = mutableListOf()
        private val any: MutableList<KClass<*>> = mutableListOf()
        private val none: MutableList<KClass<*>> = mutableListOf()

        public fun withAll(vararg types: KClass<*>): Builder {
            all.addAll(types)
            return this
        }

        public inline fun <reified T : Component> with(): Builder = withAll(T::class)

        public fun withAny(vararg types: KClass<*>): Builder {
            any.addAll(types)
            return this
        }

        public fun without(vararg types: KClass<*>): Builder {
            none.addAll(types)
            return this
        }

        public inline fun <reified T : Component> withoutType(): Builder = without(T::class)

        public fun build(): QuerySpec = QuerySpec(all.toList(), any.toList(), none.toList())
    }

    public companion object {
        public fun builder(): Builder = Builder()

        public fun allOf(vararg types: KClass<*>): QuerySpec = QuerySpec(withAll = types.toList())
    }
}

/** Entities matching [spec], ascending by index. */
public fun World.query(spec: QuerySpec): List<Entity> = entities().filter { spec.matches(this, it) }

public fun World.queryCount(spec: QuerySpec): Int = query(spec).size

public fun World.queryFirst(spec: QuerySpec): Entity? = query(spec).firstOrNull()

public fun World.queryAny(spec: QuerySpec): Boolean = entities().any { spec.matches(this, it) }

public fun World.forEachQuery(
    spec: QuerySpec,
    visitor: (Entity) -> Unit,
) {
    for (entity in query(spec)) visitor(entity)
}

/** Entities matching [spec] in an archetype world, ascending by index. */
public fun ArchetypeWorld.query(spec: QuerySpec): List<Entity> = entities().filter { spec.matchesArchetype(this, it) }

/** Three-component query, ascending by entity index. */
public inline fun <reified A : Component, reified B : Component, reified C : Component> World.query3(
    crossinline visitor: (Entity, A, B, C) -> Unit,
) {
    forEach<A> { entity, a ->
        val b = get<B>(entity) ?: return@forEach
        val c = get<C>(entity) ?: return@forEach
        visitor(entity, a, b, c)
    }
}

/** Four-component query, ascending by entity index. */
public inline fun <
    reified A : Component,
    reified B : Component,
    reified C : Component,
    reified D : Component,
> World.query4(
    crossinline visitor: (Entity, A, B, C, D) -> Unit,
) {
    forEach<A> { entity, a ->
        val b = get<B>(entity) ?: return@forEach
        val c = get<C>(entity) ?: return@forEach
        val d = get<D>(entity) ?: return@forEach
        visitor(entity, a, b, c, d)
    }
}

/** Collects query2 results into a list (snapshot semantics). */
public inline fun <reified A : Component, reified B : Component> World.query2List(): List<Triple<Entity, A, B>> {
    val out = mutableListOf<Triple<Entity, A, B>>()
    query2<A, B> { entity, a, b -> out.add(Triple(entity, a, b)) }
    return out
}

/** Component types present on an entity, sorted by qualified name. */
public fun World.componentTypesOf(
    entity: Entity,
    knownTypes: List<KClass<*>>,
): List<KClass<*>> =
    knownTypes
        .filter { has(entity, it) }
        .sortedBy { it.qualifiedName ?: it.simpleName ?: "" }

/** Entities having exactly the given component set (among [knownTypes]). */
public fun World.queryExact(
    types: List<KClass<*>>,
    knownTypes: List<KClass<*>>,
): List<Entity> {
    val wanted = types.toSet()
    return entities().filter { entity ->
        componentTypesOf(entity, knownTypes).toSet() == wanted
    }
}

/** Groups entities by their component-type signature (archetype preview). */
public fun World.groupBySignature(knownTypes: List<KClass<*>>): Map<List<KClass<*>>, List<Entity>> {
    val groups = mutableMapOf<List<KClass<*>>, MutableList<Entity>>()
    for (entity in entities()) {
        val signature = componentTypesOf(entity, knownTypes)
        groups.getOrPut(signature) { mutableListOf() }.add(entity)
    }
    return groups
}

/**
 * Cached query: recomputes only when the world entity count or a manual
 * [invalidate] says the membership may have changed. Cheap approximation of
 * archetype query caching for the simple [World] storage; callers invalidate
 * after structural changes (spawn/destroy/component add-remove).
 */
public class CachedQuery(
    public val world: World,
    public val spec: QuerySpec,
) {
    private var cached: List<Entity> = emptyList()
    private var cachedEntityCount: Int = -1
    private var dirty: Boolean = true

    public var recomputeCount: Int = 0
        private set

    public fun invalidate() {
        dirty = true
    }

    public fun entities(): List<Entity> {
        if (dirty || world.entityCount != cachedEntityCount) {
            cached = world.query(spec)
            cachedEntityCount = world.entityCount
            dirty = false
            recomputeCount++
        }
        return cached
    }

    public fun forEach(visitor: (Entity) -> Unit) {
        for (entity in entities()) visitor(entity)
    }
}

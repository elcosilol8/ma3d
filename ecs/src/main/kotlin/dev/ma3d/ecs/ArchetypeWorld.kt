package dev.ma3d.ecs

import kotlin.reflect.KClass

/**
 * Archetype-style column storage for Phase 2.
 *
 * Entities sharing the same component-type set live in one archetype with one
 * column list per type. Iteration is deterministic: archetypes in creation
 * order, rows in insertion order, and query results sorted by entity index
 * when the caller asks for sorted output. Change ticks record the world tick
 * at which each component row was last written.
 */
public class ArchetypeWorld {
    private class Archetype(
        val types: List<KClass<*>>,
    ) {
        val entities = mutableListOf<Entity>()
        val columns: MutableMap<KClass<*>, MutableList<Any>> =
            types.associateWith { mutableListOf<Any>() }.toMutableMap()
        val changedAt: MutableMap<KClass<*>, MutableList<Long>> =
            types.associateWith { mutableListOf<Long>() }.toMutableMap()
    }

    private var nextIndex: Int = 0
    private val archetypes = mutableListOf<Archetype>()
    private val location = mutableMapOf<Entity, Pair<Archetype, Int>>()

    public var tick: Long = 0L
        private set

    public val entityCount: Int get() = location.size

    public fun advanceTick() {
        tick++
    }

    public fun createEntity(components: List<Component>): Entity {
        val entity = Entity(nextIndex++)
        insert(entity, components)
        return entity
    }

    public fun destroyEntity(entity: Entity): Boolean {
        val (archetype, row) = location.remove(entity) ?: return false
        removeRow(archetype, row)
        return true
    }

    public fun isAlive(entity: Entity): Boolean = entity in location

    public fun <T : Component> get(
        entity: Entity,
        type: KClass<T>,
    ): T? {
        val (archetype, row) = location[entity] ?: return null
        val column = archetype.columns[type] ?: return null
        @Suppress("UNCHECKED_CAST")
        return column[row] as T
    }

    public inline fun <reified T : Component> get(entity: Entity): T? = get(entity, T::class)

    /** Replaces or adds a component, moving the entity between archetypes. */
    public fun set(
        entity: Entity,
        component: Component,
    ) {
        val current = componentsOf(entity)
        val replaced = current.filter { it::class != component::class } + component
        val (archetype, row) = location.getValue(entity)
        removeRow(archetype, row)
        insert(entity, replaced)
    }

    public fun remove(
        entity: Entity,
        type: KClass<*>,
    ): Boolean {
        val current = componentsOf(entity)
        if (current.none { it::class == type }) return false
        val (archetype, row) = location.getValue(entity)
        removeRow(archetype, row)
        insert(entity, current.filter { it::class != type })
        return true
    }

    public fun componentsOf(entity: Entity): List<Component> {
        val (archetype, row) = location[entity] ?: return emptyList()
        return archetype.types.map { type -> archetype.columns.getValue(type)[row] as Component }
    }

    /** Tick at which [type] on [entity] was last written, or -1. */
    public fun changedAt(
        entity: Entity,
        type: KClass<*>,
    ): Long {
        val (archetype, row) = location[entity] ?: return -1L
        return archetype.changedAt[type]?.get(row) ?: -1L
    }

    /** Entities with [type] changed after [sinceTick], ascending by index. */
    public fun changedSince(
        type: KClass<*>,
        sinceTick: Long,
    ): List<Entity> {
        val out = mutableListOf<Entity>()
        for (archetype in archetypes) {
            val ticks = archetype.changedAt[type] ?: continue
            for (row in archetype.entities.indices) {
                if (ticks[row] > sinceTick) out.add(archetype.entities[row])
            }
        }
        return out.sortedBy { it.index }
    }

    /** Visits entities having [type], archetype by archetype, rows in order. */
    public fun <T : Component> forEach(
        type: KClass<T>,
        visitor: (Entity, T) -> Unit,
    ) {
        for (archetype in archetypes) {
            val column = archetype.columns[type] ?: continue
            for (row in archetype.entities.indices) {
                @Suppress("UNCHECKED_CAST")
                visitor(archetype.entities[row], column[row] as T)
            }
        }
    }

    public inline fun <reified T : Component> forEach(crossinline visitor: (Entity, T) -> Unit): Unit =
        forEach(T::class) { entity, component -> visitor(entity, component) }

    public fun count(type: KClass<*>): Int = archetypes.filter { type in it.types }.sumOf { it.entities.size }

    public val archetypeCount: Int get() = archetypes.count { it.entities.isNotEmpty() }

    /** All alive entities, ascending by index (snapshot copy). */
    public fun entities(): List<Entity> = location.keys.sortedBy { it.index }

    /** True when [entity] has a component of [type]. */
    public fun has(
        entity: Entity,
        type: KClass<*>,
    ): Boolean {
        val (archetype, _) = location[entity] ?: return false
        return type in archetype.types
    }

    private fun insert(
        entity: Entity,
        components: List<Component>,
    ) {
        val types = components.map { it::class }.sortedBy { it.qualifiedName ?: it.simpleName ?: "" }
        require(types.distinct().size == types.size) { "duplicate component type for $entity" }
        val archetype =
            archetypes.firstOrNull { it.types == types }
                ?: Archetype(types).also { archetypes.add(it) }
        val row = archetype.entities.size
        archetype.entities.add(entity)
        for (component in components) {
            archetype.columns.getValue(component::class).add(component)
            archetype.changedAt.getValue(component::class).add(tick)
        }
        location[entity] = archetype to row
    }

    private fun removeRow(
        archetype: Archetype,
        row: Int,
    ) {
        val last = archetype.entities.size - 1
        if (row != last) {
            val moved = archetype.entities[last]
            archetype.entities[row] = moved
            for (type in archetype.types) {
                archetype.columns.getValue(type)[row] = archetype.columns.getValue(type)[last]
                archetype.changedAt.getValue(type)[row] = archetype.changedAt.getValue(type)[last]
            }
            location[moved] = archetype to row
        }
        archetype.entities.removeAt(last)
        for (type in archetype.types) {
            archetype.columns.getValue(type).removeAt(last)
            archetype.changedAt.getValue(type).removeAt(last)
        }
    }
}

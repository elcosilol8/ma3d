package dev.ma3d.ecs

import kotlin.reflect.KClass

/**
 * Stable entity handle. [index] is never reused within a [World] lifetime in Phase 0,
 * which keeps iteration and replay trivially deterministic. [generation] is carried
 * now so the frozen contract does not change when slot reuse arrives in Phase 2.
 */
public data class Entity(
    public val index: Int,
    public val generation: Int = 0,
) {
    init {
        require(index >= 0) { "Entity index must be >= 0" }
        require(generation >= 0) { "Entity generation must be >= 0" }
    }

    override fun toString(): String = "Entity($index:$generation)"
}

/** Marker for component payloads. Components are plain immutable data by convention. */
public interface Component

/**
 * Deterministic Phase 0 ECS world.
 *
 * Storage is deliberately simple (one sorted map per component type). The frozen
 * contract is the API and its iteration guarantee: every query visits entities in
 * ascending [Entity.index] order, regardless of insertion or removal order.
 * Archetype storage is a Phase 2 replacement behind this same API.
 */
public class World {
    private var nextIndex: Int = 0
    private val alive: MutableSet<Entity> = sortedSetOf(compareBy { it.index })
    private val stores: MutableMap<KClass<*>, MutableMap<Entity, Any>> = mutableMapOf()

    public val entityCount: Int
        get() = alive.size

    public fun createEntity(): Entity {
        val entity = Entity(nextIndex++)
        alive.add(entity)
        return entity
    }

    public fun isAlive(entity: Entity): Boolean = entity in alive

    /** Destroys [entity] and all of its components. Returns false if it was not alive. */
    public fun destroyEntity(entity: Entity): Boolean {
        if (!alive.remove(entity)) return false
        for (store in stores.values) {
            store.remove(entity)
        }
        return true
    }

    public fun <T : Component> set(
        entity: Entity,
        component: T,
    ): T {
        requireAlive(entity)
        storeFor(component::class)[entity] = component
        return component
    }

    public inline fun <reified T : Component> get(entity: Entity): T? = get(entity, T::class)

    public fun <T : Component> get(
        entity: Entity,
        type: KClass<T>,
    ): T? {
        @Suppress("UNCHECKED_CAST")
        return stores[type]?.get(entity) as T?
    }

    public inline fun <reified T : Component> has(entity: Entity): Boolean = has(entity, T::class)

    public fun has(
        entity: Entity,
        type: KClass<*>,
    ): Boolean = stores[type]?.containsKey(entity) == true

    public inline fun <reified T : Component> remove(entity: Entity): T? = remove(entity, T::class)

    public fun <T : Component> remove(
        entity: Entity,
        type: KClass<T>,
    ): T? {
        @Suppress("UNCHECKED_CAST")
        return stores[type]?.remove(entity) as T?
    }

    /** All alive entities, ascending by index. Returns a snapshot copy. */
    public fun entities(): List<Entity> = alive.toList()

    /**
     * Visits every alive entity that has component [T], ascending by entity index.
     * The visitor may set components of other types; destroying entities during
     * iteration is rejected by snapshot semantics (the visited set is fixed upfront).
     */
    public inline fun <reified T : Component> forEach(crossinline visitor: (Entity, T) -> Unit): Unit =
        forEach(T::class) { entity, component -> visitor(entity, component) }

    public fun <T : Component> forEach(
        type: KClass<T>,
        visitor: (Entity, T) -> Unit,
    ) {
        val store = stores[type] ?: return
        val snapshot =
            store.entries
                .filter { it.key in alive }
                .sortedBy { it.key.index }
        for ((entity, component) in snapshot) {
            @Suppress("UNCHECKED_CAST")
            visitor(entity, component as T)
        }
    }

    /** Entities having both [A] and [B], ascending by index, with both components. */
    public inline fun <reified A : Component, reified B : Component> query2(crossinline visitor: (Entity, A, B) -> Unit) {
        forEach<A> { entity, a ->
            val b = get<B>(entity)
            if (b != null) visitor(entity, a, b)
        }
    }

    /** Count of entities having component [T]. */
    public inline fun <reified T : Component> count(): Int = count(T::class)

    public fun count(type: KClass<*>): Int = stores[type]?.keys?.count { it in alive } ?: 0

    /** Removes every entity and component and resets the index counter. */
    public fun clear() {
        alive.clear()
        stores.clear()
        nextIndex = 0
    }

    private fun requireAlive(entity: Entity) {
        require(entity in alive) { "Entity $entity is not alive in this World" }
    }

    private fun storeFor(type: KClass<*>): MutableMap<Entity, Any> = stores.getOrPut(type) { mutableMapOf() }
}

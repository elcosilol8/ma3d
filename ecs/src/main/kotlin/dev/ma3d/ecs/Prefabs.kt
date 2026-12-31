package dev.ma3d.ecs

import kotlin.reflect.KClass

/**
 * Prefabs: named component templates instantiated into a [World].
 *
 * Components are produced by factory lambdas so every instance gets fresh
 * values (no shared mutable state). Overrides replace components by type at
 * instantiation; nested prefabs compose by including a base prefab whose
 * components are overridden/extended by the derived one.
 */

public class Prefab(
    public val name: String,
    private val factories: List<() -> Component>,
    public val base: Prefab? = null,
) {
    init {
        require(name.isNotBlank()) { "prefab name must not be blank" }
    }

    /** Fresh component instances, base first, derived overriding by type. */
    public fun createComponents(): List<Component> {
        val byType = LinkedHashMap<KClass<*>, Component>()
        if (base != null) {
            for (component in base.createComponents()) {
                byType[component::class] = component
            }
        }
        for (factory in factories) {
            val component = factory()
            byType[component::class] = component
        }
        return byType.values.toList()
    }

    public fun componentTypes(): List<KClass<*>> =
        createComponents()
            .map { it::class }
            .sortedBy { it.qualifiedName ?: it.simpleName ?: "" }

    /** Derived prefab extending this one with extra/overriding components. */
    public fun extend(
        name: String,
        vararg factories: () -> Component,
    ): Prefab = Prefab(name, factories.toList(), base = this)

    public class Builder(
        private val name: String,
    ) {
        private val factories: MutableList<() -> Component> = mutableListOf()
        private var base: Prefab? = null

        public fun base(prefab: Prefab): Builder {
            base = prefab
            return this
        }

        public fun component(factory: () -> Component): Builder {
            factories.add(factory)
            return this
        }

        /** Adds an immutable component value (shared only if it is immutable). */
        public fun componentValue(component: Component): Builder {
            factories.add { component }
            return this
        }

        public fun build(): Prefab = Prefab(name, factories.toList(), base)
    }

    public companion object {
        public fun builder(name: String): Builder = Builder(name)

        public fun of(
            name: String,
            vararg factories: () -> Component,
        ): Prefab = Prefab(name, factories.toList())
    }
}

/** Registry of prefabs plus instantiation helpers. */
public class PrefabLibrary {
    private val prefabs: MutableMap<String, Prefab> = mutableMapOf()

    public fun register(prefab: Prefab): Prefab {
        require(prefab.name !in prefabs) { "duplicate prefab: ${prefab.name}" }
        prefabs[prefab.name] = prefab
        return prefab
    }

    public fun get(name: String): Prefab = prefabs[name] ?: throw IllegalArgumentException("unknown prefab: $name")

    public fun find(name: String): Prefab? = prefabs[name]

    public fun names(): List<String> = prefabs.keys.sorted()

    /**
     * Instantiates [prefabName] into [world]. [overrides] replace prefab
     * components of the same type and may add new ones.
     */
    public fun instantiate(
        world: World,
        prefabName: String,
        overrides: List<Component> = emptyList(),
    ): Entity = instantiate(world, get(prefabName), overrides)

    public fun instantiate(
        world: World,
        prefab: Prefab,
        overrides: List<Component> = emptyList(),
    ): Entity {
        val entity = world.createEntity()
        val byType = LinkedHashMap<KClass<*>, Component>()
        for (component in prefab.createComponents()) {
            byType[component::class] = component
        }
        for (override in overrides) {
            byType[override::class] = override
        }
        for (component in byType.values) {
            world.set(entity, component)
        }
        return entity
    }

    /** Instantiates [count] copies; returns the entities in creation order. */
    public fun instantiateMany(
        world: World,
        prefabName: String,
        count: Int,
        overridesFor: (Int) -> List<Component> = { emptyList() },
    ): List<Entity> {
        require(count >= 0) { "count must be >= 0, got $count" }
        return (0 until count).map { index ->
            instantiate(world, prefabName, overridesFor(index))
        }
    }
}

/**
 * Deferred structural changes: systems record spawn/destroy/set/remove
 * operations during iteration and play them back at a safe point, in
 * recording order. Spawned entities are referenced by placeholder handles
 * resolved at playback.
 */
public class CommandBuffer {
    public sealed interface Command {
        public data class Spawn(
            public val placeholder: Int,
        ) : Command

        public data class Destroy(
            public val entity: Entity,
        ) : Command

        public data class SetComponent(
            public val entity: Entity?,
            public val placeholder: Int,
            public val component: Component,
        ) : Command

        public data class RemoveComponent(
            public val entity: Entity,
            public val type: KClass<*>,
        ) : Command
    }

    private val commands: MutableList<Command> = mutableListOf()
    private var nextPlaceholder: Int = 0

    public val size: Int get() = commands.size

    public fun isEmpty(): Boolean = commands.isEmpty()

    /** Records a spawn; returns a placeholder id for attaching components. */
    public fun spawn(): Int {
        val placeholder = nextPlaceholder++
        commands.add(Command.Spawn(placeholder))
        return placeholder
    }

    /** Records a spawn with components in one call. */
    public fun spawnWith(vararg components: Component): Int {
        val placeholder = spawn()
        for (component in components) {
            commands.add(Command.SetComponent(null, placeholder, component))
        }
        return placeholder
    }

    public fun destroy(entity: Entity) {
        commands.add(Command.Destroy(entity))
    }

    public fun set(
        entity: Entity,
        component: Component,
    ) {
        commands.add(Command.SetComponent(entity, -1, component))
    }

    public fun setOnSpawned(
        placeholder: Int,
        component: Component,
    ) {
        commands.add(Command.SetComponent(null, placeholder, component))
    }

    public fun remove(
        entity: Entity,
        type: KClass<*>,
    ) {
        commands.add(Command.RemoveComponent(entity, type))
    }

    public inline fun <reified T : Component> remove(entity: Entity) {
        remove(entity, T::class)
    }

    /**
     * Applies all commands to [world] in order and clears the buffer.
     * Returns placeholder -> created entity mapping.
     */
    public fun playback(world: World): Map<Int, Entity> {
        val spawned = mutableMapOf<Int, Entity>()
        for (command in commands) {
            when (command) {
                is Command.Spawn -> {
                    spawned[command.placeholder] = world.createEntity()
                }
                is Command.Destroy -> world.destroyEntity(command.entity)
                is Command.SetComponent -> {
                    val entity =
                        command.entity
                            ?: spawned[command.placeholder]
                            ?: throw IllegalStateException(
                                "unknown spawn placeholder ${command.placeholder}",
                            )
                    if (world.isAlive(entity)) {
                        world.set(entity, command.component)
                    }
                }
                is Command.RemoveComponent -> {
                    @Suppress("UNCHECKED_CAST")
                    world.remove(command.entity, command.type as KClass<Component>)
                }
            }
        }
        commands.clear()
        nextPlaceholder = 0
        return spawned
    }

    public fun clear() {
        commands.clear()
        nextPlaceholder = 0
    }
}

/**
 * Singleton resources (global state: time, config, RNG handles) stored by
 * type with a change tick, mirroring Bevy resources.
 */
public class Resources {
    private val values: MutableMap<KClass<*>, Any> = mutableMapOf()
    private val changedAt: MutableMap<KClass<*>, Long> = mutableMapOf()

    public var tick: Long = 0L
        private set

    public fun advanceTick() {
        tick++
    }

    public inline fun <reified T : Any> insert(value: T): T = insert(T::class, value)

    public fun <T : Any> insert(
        type: KClass<T>,
        value: T,
    ): T {
        values[type] = value
        changedAt[type] = tick
        return value
    }

    public inline fun <reified T : Any> get(): T? = get(T::class)

    @Suppress("UNCHECKED_CAST")
    public fun <T : Any> get(type: KClass<T>): T? = values[type] as T?

    public inline fun <reified T : Any> getOrPut(factory: () -> T): T = get<T>() ?: insert(factory())

    public fun contains(type: KClass<*>): Boolean = type in values

    public inline fun <reified T : Any> remove(): T? = remove(T::class)

    @Suppress("UNCHECKED_CAST")
    public fun <T : Any> remove(type: KClass<T>): T? {
        changedAt.remove(type)
        return values.remove(type) as T?
    }

    /** Tick at which the resource was last inserted, or -1. */
    public fun changedAt(type: KClass<*>): Long = changedAt[type] ?: -1L

    public fun types(): List<KClass<*>> = values.keys.sortedBy { it.qualifiedName ?: it.simpleName ?: "" }

    public fun clear() {
        values.clear()
        changedAt.clear()
    }
}

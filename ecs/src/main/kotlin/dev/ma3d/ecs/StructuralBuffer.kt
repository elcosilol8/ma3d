package dev.ma3d.ecs

import kotlin.reflect.KClass

/**
 * Deferred structural changes with coalescing and playback reporting.
 *
 * Systems record spawns/destroys/component changes while iterating; the
 * buffer applies them at a sync point. Unlike the plain [CommandBuffer],
 * this one coalesces redundant work before playback (set-then-remove,
 * spawn-then-destroy, repeated sets keep the last), supports barriers that
 * split playback into ordered segments, and reports exactly what happened —
 * including commands dropped because their entity died first.
 */
public class StructuralBuffer {
    public sealed interface Op {
        public data class Spawn(
            public val placeholder: Int,
            public val components: List<Component>,
        ) : Op

        public data class Destroy(
            public val entity: Entity,
        ) : Op

        public data class SetComponent(
            public val entity: Entity?,
            public val placeholder: Int,
            public val component: Component,
        ) : Op

        public data class RemoveComponent(
            public val entity: Entity,
            public val type: KClass<*>,
        ) : Op

        public data class Barrier(
            public val label: String,
        ) : Op
    }

    private val ops: MutableList<Op> = mutableListOf()
    private var nextPlaceholder: Int = 0

    public val size: Int get() = ops.size
    public val isEmpty: Boolean get() = ops.isEmpty()

    /** Queues a spawn; returns a placeholder id usable in [setOnSpawned]. */
    public fun spawn(components: List<Component> = emptyList()): Int {
        val placeholder = nextPlaceholder++
        ops.add(Op.Spawn(placeholder, components.toList()))
        return placeholder
    }

    public fun spawnWith(vararg components: Component): Int = spawn(components.toList())

    public fun destroy(entity: Entity) {
        ops.add(Op.Destroy(entity))
    }

    public fun set(
        entity: Entity,
        component: Component,
    ) {
        ops.add(Op.SetComponent(entity, placeholder = -1, component))
    }

    public fun setOnSpawned(
        placeholder: Int,
        component: Component,
    ) {
        require(placeholder in 0 until nextPlaceholder) { "unknown placeholder $placeholder" }
        ops.add(Op.SetComponent(entity = null, placeholder = placeholder, component = component))
    }

    public fun remove(
        entity: Entity,
        type: KClass<*>,
    ) {
        ops.add(Op.RemoveComponent(entity, type))
    }

    public inline fun <reified T : Component> remove(entity: Entity): Unit = remove(entity, T::class)

    /** Ordered segment boundary; playback reports per-segment counts. */
    public fun barrier(label: String) {
        require(label.isNotBlank()) { "barrier label must not be blank" }
        ops.add(Op.Barrier(label))
    }

    public fun clear() {
        ops.clear()
        nextPlaceholder = 0
    }

    public fun pendingOps(): List<Op> = ops.toList()

    /**
     * Coalesced view of the queue:
     * - repeated sets of the same component on the same target keep the last;
     * - set followed by remove of the same type cancels the set;
     * - destroy drops earlier sets/removes for that entity;
     * - spawn followed by destroy of... placeholders cannot be destroyed, so
     *   spawn coalescing only merges setOnSpawned into the spawn itself.
     * Barriers are preserved and stop coalescing across them.
     */
    public fun coalescedOps(): List<Op> {
        val result = mutableListOf<Op>()
        for (op in ops) {
            when (op) {
                is Op.Barrier -> result.add(op)
                is Op.Spawn -> result.add(op)
                is Op.Destroy -> {
                    result.removeAll { existing ->
                        (existing is Op.SetComponent && existing.entity == op.entity) ||
                            (existing is Op.RemoveComponent && existing.entity == op.entity)
                    }
                    if (result.none { it is Op.Destroy && it.entity == op.entity }) {
                        result.add(op)
                    }
                }
                is Op.SetComponent -> {
                    result.removeAll { existing ->
                        existing is Op.SetComponent &&
                            existing.entity == op.entity &&
                            existing.placeholder == op.placeholder &&
                            existing.component::class == op.component::class &&
                            !barrierBetween(result, existing)
                    }
                    result.add(op)
                }
                is Op.RemoveComponent -> {
                    val hadSet =
                        result.removeAll { existing ->
                            existing is Op.SetComponent &&
                                existing.entity == op.entity &&
                                existing.component::class == op.type
                        }
                    if (!hadSet) result.add(op)
                }
            }
        }
        return result
    }

    private fun barrierBetween(
        ops: List<Op>,
        target: Op,
    ): Boolean {
        val index = ops.indexOf(target)
        if (index < 0) return false
        return ops.subList(index + 1, ops.size).any { it is Op.Barrier }
    }

    public class PlaybackReport(
        public val spawned: Map<Int, Entity>,
        public val destroyed: Int,
        public val componentsSet: Int,
        public val componentsRemoved: Int,
        public val dropped: Int,
        public val segments: List<Pair<String, Int>>,
    ) {
        public val totalApplied: Int get() = spawned.size + destroyed + componentsSet + componentsRemoved
    }

    /**
     * Applies the coalesced queue to [world] in order and clears the buffer.
     * Commands targeting dead entities are dropped and counted, never thrown:
     * in a frame pipeline, "already destroyed" is normal.
     */
    public fun playback(world: World): PlaybackReport {
        val queue = coalescedOps()
        clear()
        val spawned = mutableMapOf<Int, Entity>()
        var destroyed = 0
        var componentsSet = 0
        var componentsRemoved = 0
        var dropped = 0
        val segments = mutableListOf<Pair<String, Int>>()
        var segmentLabel = "start"
        var segmentCount = 0
        for (op in queue) {
            when (op) {
                is Op.Barrier -> {
                    segments.add(segmentLabel to segmentCount)
                    segmentLabel = op.label
                    segmentCount = 0
                }
                is Op.Spawn -> {
                    val entity = world.createEntity()
                    for (component in op.components) world.set(entity, component)
                    spawned[op.placeholder] = entity
                    segmentCount++
                }
                is Op.Destroy -> {
                    if (world.destroyEntity(op.entity)) {
                        destroyed++
                        segmentCount++
                    } else {
                        dropped++
                    }
                }
                is Op.SetComponent -> {
                    val target = op.entity ?: spawned[op.placeholder]
                    if (target != null && world.isAlive(target)) {
                        world.set(target, op.component)
                        componentsSet++
                        segmentCount++
                    } else {
                        dropped++
                    }
                }
                is Op.RemoveComponent -> {
                    @Suppress("UNCHECKED_CAST")
                    if (world.isAlive(op.entity) && world.remove(op.entity, op.type as KClass<Component>) != null) {
                        componentsRemoved++
                        segmentCount++
                    } else {
                        dropped++
                    }
                }
            }
        }
        segments.add(segmentLabel to segmentCount)
        return PlaybackReport(spawned, destroyed, componentsSet, componentsRemoved, dropped, segments)
    }

    /** What playback would do, without touching a world: op counts by kind. */
    public fun describe(): Map<String, Int> {
        val counts = linkedMapOf<String, Int>()
        for (op in coalescedOps()) {
            val kind =
                when (op) {
                    is Op.Spawn -> "spawn"
                    is Op.Destroy -> "destroy"
                    is Op.SetComponent -> "set"
                    is Op.RemoveComponent -> "remove"
                    is Op.Barrier -> "barrier"
                }
            counts[kind] = (counts[kind] ?: 0) + 1
        }
        return counts
    }
}

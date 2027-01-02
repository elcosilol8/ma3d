package dev.ma3d.ecs

import dev.ma3d.math.DetHash64
import dev.ma3d.math.Fixed32
import kotlin.reflect.KClass

// Wave 8 depth: the ECS query + jobs interface the Rust core mirrors.
// Contract (identical in Kotlin and Rust):
//  * iteration is always ascending Entity.index — parallelism partitions
//    the sorted range, it never reorders it;
//  * structural changes during iteration go through a command buffer and
//    apply at a sync point in recorded order;
//  * change detection is tick-based: a component remembers the tick it was
//    last written, systems remember the tick they last ran;
//  * jobs declare read/write component sets; the scheduler derives a
//    deterministic execution order and conflict-free batches from them.

/** Component type id assigned in registration order; stable within a run. */
public class ColumnComponentRegistry {
    private val ids = mutableMapOf<KClass<*>, Int>()
    private val types = mutableListOf<KClass<*>>()

    public val size: Int get() = types.size

    public fun idOf(type: KClass<*>): Int =
        ids.getOrPut(type) {
            types.add(type)
            types.lastIndex
        }

    public inline fun <reified T : Component> idOf(): Int = idOf(T::class)

    public fun typeOf(id: Int): KClass<*> {
        require(id in types.indices) { "unknown component id $id" }
        return types[id]
    }

    /** Bitmask of component ids (first 64 types); the query fast path. */
    public fun maskOf(vararg types: KClass<*>): Long {
        var mask = 0L
        for (type in types) {
            val id = idOf(type)
            require(id < 64) { "maskOf supports 64 component types" }
            mask = mask or (1L shl id)
        }
        return mask
    }
}

/**
 * Columnar store for one component type: parallel arrays of entity index,
 * value and last-written tick, kept sorted by entity. This is the layout
 * the Rust core uses (SoA), so query cost and cache behaviour match.
 */
public class ComponentColumn<T : Component>(
    public val type: KClass<T>,
) {
    private val entities = mutableListOf<Int>()
    private val values = mutableListOf<T>()
    private val writtenTicks = mutableListOf<Long>()

    public val size: Int get() = entities.size
    public val isEmpty: Boolean get() = entities.isEmpty()

    private fun slotOf(entityIndex: Int): Int {
        var low = 0
        var high = entities.lastIndex
        while (low <= high) {
            val mid = (low + high) / 2
            when {
                entities[mid] == entityIndex -> return mid
                entities[mid] < entityIndex -> low = mid + 1
                else -> high = mid - 1
            }
        }
        return -(low + 1)
    }

    public fun contains(entityIndex: Int): Boolean = slotOf(entityIndex) >= 0

    public fun get(entityIndex: Int): T? {
        val slot = slotOf(entityIndex)
        return if (slot >= 0) values[slot] else null
    }

    public fun writtenTick(entityIndex: Int): Long? {
        val slot = slotOf(entityIndex)
        return if (slot >= 0) writtenTicks[slot] else null
    }

    public fun set(
        entityIndex: Int,
        value: T,
        tick: Long,
    ) {
        val slot = slotOf(entityIndex)
        if (slot >= 0) {
            values[slot] = value
            writtenTicks[slot] = tick
        } else {
            val insertion = -(slot + 1)
            entities.add(insertion, entityIndex)
            values.add(insertion, value)
            writtenTicks.add(insertion, tick)
        }
    }

    public fun remove(entityIndex: Int): Boolean {
        val slot = slotOf(entityIndex)
        if (slot < 0) return false
        entities.removeAt(slot)
        values.removeAt(slot)
        writtenTicks.removeAt(slot)
        return true
    }

    public fun entityIndices(): List<Int> = entities.toList()

    public fun forEach(action: (entityIndex: Int, value: T) -> Unit) {
        for (index in entities.indices) action(entities[index], values[index])
    }

    /** Entities written strictly after [tick]: the change-detection query. */
    public fun changedSince(tick: Long): List<Int> = entities.filterIndexed { index, _ -> writtenTicks[index] > tick }

    public fun clear() {
        entities.clear()
        values.clear()
        writtenTicks.clear()
    }
}

/**
 * Query description: required / optional / excluded component types plus an
 * optional changed-since filter. Queries are values, so they can be cached
 * and hashed; the planner picks the smallest required column as the driver.
 */
public data class EcsQuery(
    public val required: List<KClass<*>>,
    public val optional: List<KClass<*>> = emptyList(),
    public val excluded: List<KClass<*>> = emptyList(),
    public val changedSinceTick: Long? = null,
) {
    init {
        require(required.isNotEmpty()) { "query needs at least one required component" }
        require(required.intersect(excluded.toSet()).isEmpty()) { "component both required and excluded" }
    }

    public fun describe(): String =
        buildString {
            append("with(")
            append(required.joinToString(",") { it.simpleName ?: "?" })
            append(")")
            if (optional.isNotEmpty()) {
                append(" maybe(")
                append(optional.joinToString(",") { it.simpleName ?: "?" })
                append(")")
            }
            if (excluded.isNotEmpty()) {
                append(" without(")
                append(excluded.joinToString(",") { it.simpleName ?: "?" })
                append(")")
            }
            changedSinceTick?.let { append(" changedSince($it)") }
        }

    public companion object {
        public inline fun <reified A : Component> of(): EcsQuery = EcsQuery(listOf(A::class))

        public inline fun <reified A : Component, reified B : Component> of2(): EcsQuery = EcsQuery(listOf(A::class, B::class))

        public inline fun <reified A : Component, reified B : Component, reified C : Component> of3(): EcsQuery =
            EcsQuery(listOf(A::class, B::class, C::class))
    }
}

/**
 * Columnar world: the Wave 8 storage behind the same iteration contract as
 * [World]. Entities are never reused (index grows monotonically), which
 * keeps replays and network ids trivially stable.
 */
public class ColumnWorld {
    public val registry: ColumnComponentRegistry = ColumnComponentRegistry()
    private val columns = mutableMapOf<KClass<*>, ComponentColumn<*>>()
    private val alive = sortedSetOf<Int>()
    private val generations = mutableMapOf<Int, Int>()
    private var nextIndex = 0

    public var currentTick: Long = 0L
        private set
    public val entityCount: Int get() = alive.size

    public fun advanceTick(): Long {
        currentTick++
        return currentTick
    }

    public fun createEntity(): Entity {
        val index = nextIndex++
        alive.add(index)
        generations[index] = 0
        return Entity(index, 0)
    }

    public fun isAlive(entity: Entity): Boolean = entity.index in alive && generations[entity.index] == entity.generation

    public fun destroyEntity(entity: Entity): Boolean {
        if (!isAlive(entity)) return false
        alive.remove(entity.index)
        for (column in columns.values) column.remove(entity.index)
        return true
    }

    @Suppress("UNCHECKED_CAST")
    public fun <T : Component> column(type: KClass<T>): ComponentColumn<T> =
        columns.getOrPut(type) {
            registry.idOf(type)
            ComponentColumn(type)
        } as ComponentColumn<T>

    public inline fun <reified T : Component> column(): ComponentColumn<T> = column(T::class)

    public fun <T : Component> set(
        entity: Entity,
        component: T,
    ): T {
        require(isAlive(entity)) { "set on dead entity $entity" }
        @Suppress("UNCHECKED_CAST")
        val column = column(component::class as KClass<T>)
        column.set(entity.index, component, currentTick)
        return component
    }

    public fun <T : Component> get(
        entity: Entity,
        type: KClass<T>,
    ): T? = if (isAlive(entity)) column(type).get(entity.index) else null

    public inline fun <reified T : Component> get(entity: Entity): T? = get(entity, T::class)

    public fun has(
        entity: Entity,
        type: KClass<*>,
    ): Boolean = isAlive(entity) && columns[type]?.contains(entity.index) == true

    public fun <T : Component> remove(
        entity: Entity,
        type: KClass<T>,
    ): Boolean = columns[type]?.remove(entity.index) == true

    /** Component mask of an entity (first 64 registered types). */
    public fun maskOf(entity: Entity): Long {
        var mask = 0L
        for ((type, column) in columns) {
            if (column.contains(entity.index)) {
                val id = registry.idOf(type)
                if (id < 64) mask = mask or (1L shl id)
            }
        }
        return mask
    }

    /**
     * Executes [query]: driver = smallest required column, candidates in
     * ascending entity order, filters applied in a fixed order. Returns
     * matching entity indices.
     */
    public fun query(query: EcsQuery): List<Int> {
        val requiredColumns = query.required.map { columns[it] ?: return emptyList() }
        val driver = requiredColumns.minBy { it.size }
        val excludedColumns = query.excluded.mapNotNull { columns[it] }
        val result = mutableListOf<Int>()
        for (entityIndex in driver.entityIndices()) {
            if (entityIndex !in alive) continue
            if (!requiredColumns.all { it.contains(entityIndex) }) continue
            if (excludedColumns.any { it.contains(entityIndex) }) continue
            val changedSince = query.changedSinceTick
            if (changedSince != null) {
                val anyChanged =
                    requiredColumns.any { (it.writtenTick(entityIndex) ?: -1L) > changedSince }
                if (!anyChanged) continue
            }
            result.add(entityIndex)
        }
        return result
    }

    /** Typed iteration helper for the common two-component system shape. */
    public inline fun <reified A : Component, reified B : Component> forEach2(action: (entity: Entity, a: A, b: B) -> Unit) {
        val columnA = column<A>()
        val columnB = column<B>()
        for (entityIndex in query(EcsQuery.of2<A, B>())) {
            val a = columnA.get(entityIndex) ?: continue
            val b = columnB.get(entityIndex) ?: continue
            action(Entity(entityIndex, 0), a, b)
        }
    }

    /** Deterministic partition of a query result for parallel jobs. */
    public fun partition(
        entityIndices: List<Int>,
        partitions: Int,
    ): List<List<Int>> {
        require(partitions > 0) { "partitions must be > 0" }
        if (entityIndices.isEmpty()) return List(partitions) { emptyList() }
        val chunkSize = (entityIndices.size + partitions - 1) / partitions
        return entityIndices.chunked(chunkSize)
    }

    /** State hash over structure + write ticks (values hash via [valueHash]). */
    public fun structureHash(valueHash: (entityIndex: Int, type: KClass<*>) -> Long): Long {
        val hash = DetHash64().mix(0, currentTick)
        for (entityIndex in alive) hash.mixInt(1, entityIndex)
        val sortedTypes = columns.keys.sortedBy { registry.idOf(it) }
        for (type in sortedTypes) {
            val column = columns.getValue(type)
            hash.mixInt(2, registry.idOf(type))
            column.forEach { entityIndex, _ ->
                hash.mixInt(3, entityIndex)
                hash.mix(4, valueHash(entityIndex, type))
                hash.mix(5, column.writtenTick(entityIndex) ?: -1L)
            }
        }
        return hash.value
    }

    public fun clear() {
        columns.values.forEach { it.clear() }
        alive.clear()
        generations.clear()
        nextIndex = 0
        currentTick = 0L
    }
}

/**
 * Deferred structural changes. Systems record commands while iterating;
 * [apply] replays them in recorded order at the sync point. Spawned
 * entities get placeholder ids that resolve after apply, so a system can
 * wire parent/child relations in one pass.
 */
public class EcsCommandBuffer {
    public sealed interface Command {
        public data class Spawn(
            public val placeholder: Int,
            public val components: List<Component>,
        ) : Command

        public data class Despawn(
            public val entity: Entity,
        ) : Command

        public data class Insert(
            public val entity: Entity,
            public val component: Component,
        ) : Command

        public data class Remove(
            public val entity: Entity,
            public val type: KClass<*>,
        ) : Command
    }

    private val commands = mutableListOf<Command>()
    private var nextPlaceholder = -1

    public val size: Int get() = commands.size
    public val isEmpty: Boolean get() = commands.isEmpty()

    /** Returns a placeholder Entity (negative index) resolved by [apply]. */
    public fun spawn(vararg components: Component): Entity {
        val placeholder = nextPlaceholder--
        commands.add(Command.Spawn(placeholder, components.toList()))
        return Entity(-placeholder, 0)
    }

    public fun despawn(entity: Entity) {
        commands.add(Command.Despawn(entity))
    }

    public fun insert(
        entity: Entity,
        component: Component,
    ) {
        commands.add(Command.Insert(entity, component))
    }

    public fun remove(
        entity: Entity,
        type: KClass<*>,
    ) {
        commands.add(Command.Remove(entity, type))
    }

    /**
     * Applies all commands in order; returns placeholder-index -> real
     * entity for spawns. Commands targeting dead entities are skipped and
     * counted in the result.
     */
    @Suppress("UNCHECKED_CAST")
    public fun apply(world: ColumnWorld): ApplyResult {
        val spawned = mutableMapOf<Int, Entity>()
        var skipped = 0
        for (command in commands) {
            when (command) {
                is Command.Spawn -> {
                    val entity = world.createEntity()
                    for (component in command.components) world.set(entity, component)
                    spawned[-command.placeholder] = entity
                }
                is Command.Despawn -> if (!world.destroyEntity(command.entity)) skipped++
                is Command.Insert ->
                    if (world.isAlive(command.entity)) {
                        world.set(command.entity, command.component)
                    } else {
                        skipped++
                    }
                is Command.Remove ->
                    if (!world.remove(command.entity, command.type as KClass<Component>)) skipped++
            }
        }
        commands.clear()
        nextPlaceholder = -1
        return ApplyResult(spawned, skipped)
    }

    public data class ApplyResult(
        public val spawned: Map<Int, Entity>,
        public val skipped: Int,
    ) {
        public fun resolve(placeholder: Entity): Entity? = spawned[placeholder.index]
    }
}

/** A unit of ECS work with declared component access (the Rust mirror). */
public class EcsJob(
    public val name: String,
    public val reads: Set<KClass<*>>,
    public val writes: Set<KClass<*>>,
    public val run: (ColumnWorld, EcsCommandBuffer) -> Unit,
) {
    init {
        require(name.isNotBlank()) { "job name must not be blank" }
    }

    /** Two jobs conflict if one's writes intersect the other's reads/writes. */
    public fun conflictsWith(other: EcsJob): Boolean =
        writes.intersect(other.reads + other.writes).isNotEmpty() ||
            other.writes.intersect(reads).isNotEmpty()
}

/**
 * Deterministic job scheduler: topological order by explicit dependencies,
 * then greedy batching of conflict-free jobs. The same job set always
 * produces the same batches, so parallel execution (Rust core, worker
 * threads) cannot change simulation results: batches are barriers, and
 * within a batch jobs touch disjoint components.
 */
public class EcsJobScheduler {
    private val jobs = mutableMapOf<String, EcsJob>()
    private val dependencies = mutableMapOf<String, MutableSet<String>>()

    public val jobCount: Int get() = jobs.size

    public fun add(
        job: EcsJob,
        after: List<String> = emptyList(),
    ): EcsJobScheduler {
        require(job.name !in jobs) { "duplicate job ${job.name}" }
        jobs[job.name] = job
        dependencies[job.name] = after.toMutableSet()
        return this
    }

    /** Kahn topological sort with name tie-break: fully deterministic. */
    public fun order(): List<EcsJob> {
        val remaining = jobs.keys.toMutableSet()
        val done = mutableSetOf<String>()
        val result = mutableListOf<EcsJob>()
        while (remaining.isNotEmpty()) {
            val ready =
                remaining
                    .filter { name -> dependencies[name].orEmpty().all { it in done } }
                    .sorted()
            require(ready.isNotEmpty()) { "job dependency cycle among $remaining" }
            val next = ready.first()
            remaining.remove(next)
            done.add(next)
            result.add(jobs.getValue(next))
        }
        return result
    }

    /**
     * Groups the ordered jobs into batches: a job joins the current batch
     * only if it conflicts with nothing already there and its dependencies
     * are in earlier batches.
     */
    public fun batches(): List<List<EcsJob>> {
        val batches = mutableListOf<MutableList<EcsJob>>()
        val batchOf = mutableMapOf<String, Int>()
        for (job in order()) {
            val earliest =
                (dependencies[job.name].orEmpty().maxOfOrNull { (batchOf[it] ?: -1) + 1 } ?: 0)
            var placed = false
            for (index in earliest until batches.size) {
                if (batches[index].none { it.conflictsWith(job) }) {
                    batches[index].add(job)
                    batchOf[job.name] = index
                    placed = true
                    break
                }
            }
            if (!placed) {
                while (batches.size <= earliest) batches.add(mutableListOf())
                batches.add(mutableListOf(job))
                batchOf[job.name] = batches.lastIndex
            }
        }
        return batches.filter { it.isNotEmpty() }
    }

    /**
     * Runs batches sequentially (Kotlin reference semantics). The Rust core
     * runs each batch in parallel; results are identical by construction.
     * Command buffers apply between batches.
     */
    public fun runAll(world: ColumnWorld): JobRunReport {
        val started = System.nanoTime()
        var commandsApplied = 0
        val batchSizes = mutableListOf<Int>()
        for (batch in batches()) {
            batchSizes.add(batch.size)
            val buffers = batch.map { EcsCommandBuffer() }
            batch.forEachIndexed { index, job -> job.run(world, buffers[index]) }
            for (buffer in buffers) {
                commandsApplied += buffer.size
                buffer.apply(world)
            }
        }
        return JobRunReport(
            jobsRun = jobs.size,
            batchSizes = batchSizes,
            commandsApplied = commandsApplied,
            elapsedNanos = System.nanoTime() - started,
        )
    }
}

public data class JobRunReport(
    public val jobsRun: Int,
    public val batchSizes: List<Int>,
    public val commandsApplied: Int,
    public val elapsedNanos: Long,
)

/**
 * Fixed-point transform hierarchy helpers over [ColumnWorld]: parent links
 * as data, world positions resolved in depth order with cycle detection.
 * Deterministic because resolution order is (depth, entity index).
 */
public data class DetParent(
    public val parentIndex: Int,
) : Component

public data class DetLocalPosition(
    public val x: Fixed32,
    public val y: Fixed32,
    public val z: Fixed32 = Fixed32.ZERO,
) : Component

public object DetHierarchy {
    public fun depthOf(
        world: ColumnWorld,
        entityIndex: Int,
    ): Int {
        var depth = 0
        var current = entityIndex
        val seen = mutableSetOf<Int>()
        while (true) {
            val parent = world.column<DetParent>().get(current) ?: return depth
            require(seen.add(current)) { "hierarchy cycle at entity $current" }
            current = parent.parentIndex
            depth++
            require(depth <= 1024) { "hierarchy too deep" }
        }
    }

    /** World positions for every entity with a local position, sorted. */
    public fun resolveWorldPositions(world: ColumnWorld): Map<Int, DetLocalPosition> {
        val locals = world.column<DetLocalPosition>()
        val parents = world.column<DetParent>()
        val indices = locals.entityIndices()
        val byDepth = indices.sortedWith(compareBy({ depthOf(world, it) }, { it }))
        val resolved = mutableMapOf<Int, DetLocalPosition>()
        for (index in byDepth) {
            val local = locals.get(index) ?: continue
            val parent = parents.get(index)
            val parentPosition = parent?.let { resolved[it.parentIndex] }
            resolved[index] =
                if (parentPosition == null) {
                    local
                } else {
                    DetLocalPosition(
                        parentPosition.x + local.x,
                        parentPosition.y + local.y,
                        parentPosition.z + local.z,
                    )
                }
        }
        return resolved.toSortedMap()
    }

    public fun childrenOf(
        world: ColumnWorld,
        parentIndex: Int,
    ): List<Int> {
        val result = mutableListOf<Int>()
        world.column<DetParent>().forEach { entityIndex, parent ->
            if (parent.parentIndex == parentIndex) result.add(entityIndex)
        }
        return result
    }

    /** All descendants in breadth-first, index-sorted order. */
    public fun descendantsOf(
        world: ColumnWorld,
        rootIndex: Int,
    ): List<Int> {
        val result = mutableListOf<Int>()
        var frontier = childrenOf(world, rootIndex)
        val seen = mutableSetOf(rootIndex)
        while (frontier.isNotEmpty()) {
            val next = mutableListOf<Int>()
            for (index in frontier.sorted()) {
                if (!seen.add(index)) continue
                result.add(index)
                next.addAll(childrenOf(world, index))
            }
            frontier = next
        }
        return result
    }
}

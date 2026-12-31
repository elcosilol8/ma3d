package dev.ma3d.ecs

import kotlin.reflect.KClass

// Tick-versioned change detection and snapshot history.
//
// ChangeTracker (QueryDsl.kt) diffs whole-world baselines, which is O(world)
// per query. The journal here records mutations as they happen through a
// thin wrapper API, so "what changed since tick T" costs O(changes), the
// property replication and reactive systems actually need at scale.

/** Kind of mutation recorded in a [ChangeJournal]. */
public enum class ChangeKind {
    SPAWNED,
    DESTROYED,
    COMPONENT_ADDED,
    COMPONENT_CHANGED,
    COMPONENT_REMOVED,
}

/** One recorded mutation. [componentType] is null for spawn/destroy. */
public data class ChangeRecord(
    public val tick: Long,
    public val sequence: Long,
    public val kind: ChangeKind,
    public val entity: Entity,
    public val componentType: KClass<*>?,
)

/**
 * Append-only journal of world mutations with tick stamps. Writers call the
 * record* methods (or use [JournaledWorld]); readers query by tick window
 * and optionally by component type. [compact] drops history older than the
 * oldest tick any reader still needs.
 */
public class ChangeJournal {
    private val records: ArrayList<ChangeRecord> = ArrayList()
    private var nextSequence: Long = 0L

    public var currentTick: Long = 0L
        private set

    public val size: Int get() = records.size

    /** Oldest tick still retained, or [currentTick] when empty. */
    public val oldestTick: Long get() = records.firstOrNull()?.tick ?: currentTick

    public fun advanceTick(toTick: Long) {
        require(toTick >= currentTick) { "tick must not go backwards: $toTick < $currentTick" }
        currentTick = toTick
    }

    public fun recordSpawned(entity: Entity) {
        append(ChangeKind.SPAWNED, entity, null)
    }

    public fun recordDestroyed(entity: Entity) {
        append(ChangeKind.DESTROYED, entity, null)
    }

    public fun recordComponentSet(
        entity: Entity,
        type: KClass<*>,
        existedBefore: Boolean,
    ) {
        append(
            if (existedBefore) ChangeKind.COMPONENT_CHANGED else ChangeKind.COMPONENT_ADDED,
            entity,
            type,
        )
    }

    public fun recordComponentRemoved(
        entity: Entity,
        type: KClass<*>,
    ) {
        append(ChangeKind.COMPONENT_REMOVED, entity, type)
    }

    private fun append(
        kind: ChangeKind,
        entity: Entity,
        type: KClass<*>?,
    ) {
        records.add(ChangeRecord(currentTick, nextSequence++, kind, entity, type))
    }

    /** Records with tick > [tick], in recording order. */
    public fun since(tick: Long): List<ChangeRecord> = records.filter { it.tick > tick }

    /** Records in (fromTick, toTick], in recording order. */
    public fun between(
        fromTick: Long,
        toTick: Long,
    ): List<ChangeRecord> = records.filter { it.tick > fromTick && it.tick <= toTick }

    /**
     * Entities whose [type] component was added or changed after [tick],
     * ascending by index, deduplicated. This is the reactive-system query:
     * run only for entities that actually changed.
     */
    public fun changedEntities(
        type: KClass<*>,
        sinceTick: Long,
    ): List<Entity> {
        val seen = sortedSetOf<Entity>(compareBy { it.index })
        for (record in records) {
            if (record.tick <= sinceTick) continue
            if (record.componentType != type) continue
            if (record.kind == ChangeKind.COMPONENT_ADDED || record.kind == ChangeKind.COMPONENT_CHANGED) {
                seen.add(record.entity)
            }
        }
        return seen.toList()
    }

    /** Entities spawned after [tick], ascending by index. */
    public fun spawnedSince(tick: Long): List<Entity> =
        records
            .filter { it.tick > tick && it.kind == ChangeKind.SPAWNED }
            .map { it.entity }
            .sortedBy { it.index }

    /** Entities destroyed after [tick], ascending by index. */
    public fun destroyedSince(tick: Long): List<Entity> =
        records
            .filter { it.tick > tick && it.kind == ChangeKind.DESTROYED }
            .map { it.entity }
            .sortedBy { it.index }

    /** Per-type change counts after [tick], for replication budgeting. */
    public fun changeCountsByType(sinceTick: Long): Map<KClass<*>, Int> {
        val counts = HashMap<KClass<*>, Int>()
        for (record in records) {
            if (record.tick <= sinceTick) continue
            val type = record.componentType ?: continue
            counts[type] = (counts[type] ?: 0) + 1
        }
        return counts
    }

    /**
     * The latest version tick per (entity, type) pair touched after
     * [sinceTick]: a compact "dirty set" for delta replication that folds
     * repeated writes to the same component into one entry.
     */
    public fun dirtyComponents(sinceTick: Long): Map<Pair<Entity, KClass<*>>, Long> {
        val dirty = LinkedHashMap<Pair<Entity, KClass<*>>, Long>()
        for (record in records) {
            if (record.tick <= sinceTick) continue
            val type = record.componentType ?: continue
            dirty[record.entity to type] = record.tick
        }
        return dirty
    }

    /** Drops records at or before [tick]; returns how many were dropped. */
    public fun compact(throughTick: Long): Int {
        val before = records.size
        records.removeAll { it.tick <= throughTick }
        return before - records.size
    }

    public fun clear() {
        records.clear()
    }
}

/**
 * A [World] wrapper that journals every mutation. Systems that mutate
 * through this wrapper get O(changes) change detection; direct [world]
 * access remains available for reads (and is documented as unjournaled).
 */
public class JournaledWorld(
    public val world: World = World(),
    public val journal: ChangeJournal = ChangeJournal(),
) {
    public fun advanceTick(toTick: Long) {
        journal.advanceTick(toTick)
    }

    public fun createEntity(): Entity {
        val entity = world.createEntity()
        journal.recordSpawned(entity)
        return entity
    }

    public fun destroyEntity(entity: Entity): Boolean {
        val destroyed = world.destroyEntity(entity)
        if (destroyed) journal.recordDestroyed(entity)
        return destroyed
    }

    public inline fun <reified T : Component> set(
        entity: Entity,
        component: T,
    ) {
        val existed = world.has(entity, T::class)
        world.set(entity, component)
        journal.recordComponentSet(entity, T::class, existed)
    }

    public inline fun <reified T : Component> remove(entity: Entity): Boolean {
        val removed = world.remove<T>(entity) != null
        if (removed) journal.recordComponentRemoved(entity, T::class)
        return removed
    }

    public inline fun <reified T : Component> get(entity: Entity): T? = world.get(entity)

    public inline fun <reified T : Component> changedSince(sinceTick: Long): List<Entity> = journal.changedEntities(T::class, sinceTick)
}

/**
 * Ring of world snapshots with delta-chain storage: the oldest retained
 * entry is a full [WorldSnapshot], later entries store [WorldDelta]s against
 * their predecessor. Restoring tick T replays deltas from the base, which
 * bounds memory for rollback/replay buffers while keeping exact states.
 */
public class SnapshotRing(
    public val capacity: Int,
) {
    init {
        require(capacity > 0) { "capacity must be > 0" }
    }

    private class Entry(
        val tick: Long,
        val snapshot: WorldSnapshot?,
        val delta: WorldDelta?,
        val stateHash: Long,
    )

    private val entries: ArrayList<Entry> = ArrayList()

    public val size: Int get() = entries.size

    public val oldestTick: Long? get() = entries.firstOrNull()?.tick

    public val newestTick: Long? get() = entries.lastOrNull()?.tick

    /**
     * Stores [snapshot] at [tick] (ticks must increase). When the ring is
     * full the oldest entry is evicted and the next entry is materialized
     * into a full snapshot so the chain stays valid.
     */
    public fun store(
        tick: Long,
        snapshot: WorldSnapshot,
    ) {
        val lastTick = entries.lastOrNull()?.tick
        require(lastTick == null || tick > lastTick) { "snapshot ticks must increase: $tick after $lastTick" }
        if (entries.isEmpty()) {
            entries.add(Entry(tick, snapshot, null, snapshot.stateHash()))
        } else {
            val previous = materialize(entries.size - 1)
            val delta = WorldDelta.between(previous, snapshot)
            entries.add(Entry(tick, null, delta, snapshot.stateHash()))
        }
        while (entries.size > capacity) {
            // Materialize the second entry before dropping the base.
            val second = entries[1]
            if (second.snapshot == null) {
                val full = materialize(1)
                entries[1] = Entry(second.tick, full, null, second.stateHash)
            }
            entries.removeAt(0)
        }
    }

    /** Exact snapshot at [tick], or null when not retained. */
    public fun snapshotAt(tick: Long): WorldSnapshot? {
        val index = entries.indexOfFirst { it.tick == tick }
        return if (index < 0) null else materialize(index)
    }

    /** Snapshot at the newest retained tick <= [tick] (rollback target). */
    public fun snapshotAtOrBefore(tick: Long): Pair<Long, WorldSnapshot>? {
        var index = -1
        for (i in entries.indices) {
            if (entries[i].tick <= tick) index = i else break
        }
        return if (index < 0) null else entries[index].tick to materialize(index)
    }

    public fun stateHashAt(tick: Long): Long? = entries.firstOrNull { it.tick == tick }?.stateHash

    /** Retained ticks, ascending. */
    public fun ticks(): List<Long> = entries.map { it.tick }

    /** Estimated stored bytes: full base + delta payloads. */
    public fun estimatedBytes(): Int {
        var total = 0
        for (entry in entries) {
            total += entry.snapshot?.entities?.values?.sumOf { components ->
                components.values.sumOf { it.size + 8 }
            } ?: entry.delta?.estimatedBytes() ?: 0
        }
        return total
    }

    /**
     * Verifies the whole chain: every materialized snapshot's hash must
     * match the hash recorded at store time. Returns the first bad tick.
     */
    public fun verifyChain(): Long? {
        for (i in entries.indices) {
            if (materialize(i).stateHash() != entries[i].stateHash) return entries[i].tick
        }
        return null
    }

    private fun materialize(index: Int): WorldSnapshot {
        var baseIndex = index
        while (entries[baseIndex].snapshot == null) baseIndex--
        var current = entries[baseIndex].snapshot!!
        for (i in baseIndex + 1..index) {
            current = entries[i].delta!!.applyTo(current)
        }
        return current
    }
}

/**
 * Validates a [WorldDelta] against a base snapshot before applying it over
 * the network: catches deltas built for a different base (the classic
 * replication desync) instead of silently corrupting state.
 */
public object DeltaValidator {
    public class ValidationResult(
        public val valid: Boolean,
        public val problems: List<String>,
    )

    public fun validate(
        base: WorldSnapshot,
        delta: WorldDelta,
        expectedResultHash: Long? = null,
    ): ValidationResult {
        val problems = ArrayList<String>()
        for (index in delta.destroyed) {
            if (index !in base.entities) {
                problems.add("destroyed entity $index not in base snapshot")
            }
        }
        for (index in delta.spawned.keys) {
            if (index in base.entities && index !in delta.destroyed) {
                problems.add("spawned entity $index already exists in base snapshot")
            }
        }
        for (index in delta.changed.keys) {
            if (index !in base.entities && index !in delta.spawned) {
                problems.add("changed entity $index not in base snapshot")
            }
            if (index in delta.destroyed) {
                problems.add("entity $index both destroyed and changed")
            }
        }
        if (problems.isEmpty() && expectedResultHash != null) {
            val resultHash = delta.applyTo(base).stateHash()
            if (resultHash != expectedResultHash) {
                problems.add("result hash $resultHash != expected $expectedResultHash")
            }
        }
        return ValidationResult(problems.isEmpty(), problems)
    }
}

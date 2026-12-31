package dev.ma3d.ecs

import kotlin.reflect.KClass

// Ordered event streams and relation-graph analytics.
//
// EventBus/EventChannel (Events.kt) deliver immediately or per-frame; what
// replication, replay and undo need instead is a durable, totally ordered
// log with cursors: every event gets (tick, sequence), readers consume from
// their own cursor, and two logs merge deterministically.

/** An event in a [SequencedEventLog] with its total-order stamp. */
public data class SequencedEvent<T>(
    public val tick: Long,
    public val sequence: Long,
    public val source: Int,
    public val event: T,
)

/**
 * Append-only totally ordered event log. [source] distinguishes producers
 * (e.g. peer id in lockstep) so merging logs from several sources has a
 * deterministic tie-break: (tick, source, sequence).
 */
public class SequencedEventLog<T>(
    public val source: Int = 0,
) {
    private val events: ArrayList<SequencedEvent<T>> = ArrayList()
    private var nextSequence: Long = 0L

    public var currentTick: Long = 0L
        private set

    public val size: Int get() = events.size

    public val lastSequence: Long get() = nextSequence - 1

    public fun advanceTick(toTick: Long) {
        require(toTick >= currentTick) { "tick must not go backwards" }
        currentTick = toTick
    }

    public fun append(event: T): SequencedEvent<T> {
        val sequenced = SequencedEvent(currentTick, nextSequence++, source, event)
        events.add(sequenced)
        return sequenced
    }

    public fun appendAt(
        tick: Long,
        event: T,
    ): SequencedEvent<T> {
        advanceTick(tick)
        return append(event)
    }

    /** Events with sequence > [afterSequence] from this log's source. */
    public fun since(afterSequence: Long): List<SequencedEvent<T>> = events.filter { it.sequence > afterSequence }

    /** Events in (fromTick, toTick]. */
    public fun between(
        fromTick: Long,
        toTick: Long,
    ): List<SequencedEvent<T>> = events.filter { it.tick > fromTick && it.tick <= toTick }

    public fun all(): List<SequencedEvent<T>> = events.toList()

    /** Drops events at or before [tick] (all cursors must have passed it). */
    public fun compact(throughTick: Long): Int {
        val before = events.size
        events.removeAll { it.tick <= throughTick }
        return before - events.size
    }

    public fun clear() {
        events.clear()
    }

    public companion object {
        /**
         * Deterministic merge of several sources' logs into one total order:
         * ascending (tick, source, sequence). The same input set always
         * produces the same output regardless of argument order.
         */
        public fun <T> merge(logs: List<SequencedEventLog<T>>): List<SequencedEvent<T>> =
            logs
                .flatMap { it.all() }
                .sortedWith(
                    compareBy<SequencedEvent<T>> { it.tick }
                        .thenBy { it.source }
                        .thenBy { it.sequence },
                )
    }
}

/**
 * A reader cursor over a [SequencedEventLog]: each consumer tracks its own
 * position and polls for new events, the pull-based counterpart of
 * subscriptions (no callbacks, no reentrancy surprises).
 */
public class EventCursor<T>(
    private val log: SequencedEventLog<T>,
    startAfterSequence: Long = -1L,
) {
    public var position: Long = startAfterSequence
        private set

    /** New events since the last poll; advances the cursor past them. */
    public fun poll(): List<SequencedEvent<T>> {
        val fresh = log.since(position)
        if (fresh.isNotEmpty()) position = fresh.last().sequence
        return fresh
    }

    /** New events without advancing. */
    public fun peek(): List<SequencedEvent<T>> = log.since(position)

    public fun hasPending(): Boolean = log.lastSequence > position

    /** Skips everything currently in the log. */
    public fun skipToEnd() {
        position = log.lastSequence
    }

    public fun reset() {
        position = -1L
    }
}

/**
 * Priority-ordered event dispatch queue for a single tick: events carry a
 * priority and a sequence; draining yields highest priority first, FIFO
 * within a priority — deterministic even when producers interleave.
 */
public class PriorityEventQueue<T> {
    private class Entry<T>(
        val priority: Int,
        val sequence: Long,
        val event: T,
    )

    private val entries: ArrayList<Entry<T>> = ArrayList()
    private var nextSequence: Long = 0L

    public val size: Int get() = entries.size

    public val isEmpty: Boolean get() = entries.isEmpty()

    public fun enqueue(
        event: T,
        priority: Int = 0,
    ) {
        entries.add(Entry(priority, nextSequence++, event))
    }

    /** Removes and returns all events in dispatch order. */
    public fun drain(): List<T> {
        val sorted =
            entries.sortedWith(
                compareByDescending<Entry<T>> { it.priority }.thenBy { it.sequence },
            )
        entries.clear()
        return sorted.map { it.event }
    }

    /** Removes and returns up to [maxCount] events in dispatch order. */
    public fun drainUpTo(maxCount: Int): List<T> {
        require(maxCount >= 0) { "maxCount must be >= 0" }
        val sorted =
            entries.sortedWith(
                compareByDescending<Entry<T>> { it.priority }.thenBy { it.sequence },
            )
        val taken = sorted.take(maxCount)
        entries.removeAll(taken.toSet())
        return taken.map { it.event }
    }

    public fun clear() {
        entries.clear()
    }
}

/**
 * Graph analytics over a [RelationStore] kind: shortest paths, topological
 * order, cycle detection, connected components and degree statistics.
 * All results are deterministic (ascending entity index tie-breaks).
 */
public object RelationGraph {
    /** Shortest path from [from] to [to] following [kind] edges, or null. */
    public fun shortestPath(
        store: RelationStore,
        kind: String,
        from: Entity,
        to: Entity,
    ): List<Entity>? {
        if (from == to) return listOf(from)
        val parent = HashMap<Entity, Entity>()
        val visited = HashSet<Entity>()
        val queue = ArrayDeque<Entity>()
        visited.add(from)
        queue.add(from)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (target in store.targetsOf(kind, current)) {
                if (!visited.add(target)) continue
                parent[target] = current
                if (target == to) {
                    val path = ArrayList<Entity>()
                    var node: Entity? = to
                    while (node != null) {
                        path.add(node)
                        node = parent[node]
                    }
                    return path.reversed()
                }
                queue.add(target)
            }
        }
        return null
    }

    /** All entities participating in [kind] relations, ascending. */
    public fun participants(
        store: RelationStore,
        kind: String,
    ): List<Entity> {
        val seen = sortedSetOf<Entity>(compareBy { it.index })
        for (relation in store.relationsOf(kind)) {
            seen.add(relation.source)
            seen.add(relation.target)
        }
        return seen.toList()
    }

    /**
     * Topological order of the [kind] graph (sources before targets), or
     * null when the graph has a cycle. Kahn's algorithm with ascending-index
     * tie-breaking.
     */
    public fun topologicalOrder(
        store: RelationStore,
        kind: String,
    ): List<Entity>? {
        val nodes = participants(store, kind)
        val inDegree = HashMap<Entity, Int>()
        for (node in nodes) inDegree[node] = 0
        for (relation in store.relationsOf(kind)) {
            inDegree[relation.target] = (inDegree[relation.target] ?: 0) + 1
        }
        val ready = sortedSetOf<Entity>(compareBy { it.index })
        for (node in nodes) if (inDegree[node] == 0) ready.add(node)
        val order = ArrayList<Entity>(nodes.size)
        while (ready.isNotEmpty()) {
            val node = ready.first()
            ready.remove(node)
            order.add(node)
            for (target in store.targetsOf(kind, node)) {
                val degree = (inDegree[target] ?: 0) - 1
                inDegree[target] = degree
                if (degree == 0) ready.add(target)
            }
        }
        return if (order.size == nodes.size) order else null
    }

    public fun hasCycle(
        store: RelationStore,
        kind: String,
    ): Boolean = topologicalOrder(store, kind) == null

    /**
     * One concrete cycle as a node list (first == last), or null when
     * acyclic. Useful for error messages ("parent cycle: 3 -> 5 -> 3").
     */
    public fun findCycle(
        store: RelationStore,
        kind: String,
    ): List<Entity>? {
        val state = HashMap<Entity, Int>() // 0 unvisited, 1 in stack, 2 done
        val stack = ArrayList<Entity>()

        fun visit(node: Entity): List<Entity>? {
            state[node] = 1
            stack.add(node)
            for (target in store.targetsOf(kind, node)) {
                when (state[target] ?: 0) {
                    1 -> {
                        val start = stack.indexOf(target)
                        return stack.subList(start, stack.size).toList() + target
                    }
                    0 -> visit(target)?.let { return it }
                }
            }
            stack.removeAt(stack.size - 1)
            state[node] = 2
            return null
        }
        for (node in participants(store, kind)) {
            if ((state[node] ?: 0) == 0) {
                visit(node)?.let { return it }
            }
        }
        return null
    }

    /**
     * Weakly connected components (edges treated as undirected), each
     * ascending, components ordered by smallest member.
     */
    public fun connectedComponents(
        store: RelationStore,
        kind: String,
    ): List<List<Entity>> {
        val adjacency = HashMap<Entity, MutableSet<Entity>>()
        for (relation in store.relationsOf(kind)) {
            adjacency.getOrPut(relation.source) { HashSet() }.add(relation.target)
            adjacency.getOrPut(relation.target) { HashSet() }.add(relation.source)
        }
        val visited = HashSet<Entity>()
        val components = ArrayList<List<Entity>>()
        for (node in participants(store, kind)) {
            if (node in visited) continue
            val component = ArrayList<Entity>()
            val queue = ArrayDeque<Entity>()
            queue.add(node)
            visited.add(node)
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                component.add(current)
                for (neighbor in (adjacency[current] ?: emptySet()).sortedBy { it.index }) {
                    if (visited.add(neighbor)) queue.add(neighbor)
                }
            }
            components.add(component.sortedBy { it.index })
        }
        return components.sortedBy { it.first().index }
    }

    /** In/out degree per participant. */
    public fun degrees(
        store: RelationStore,
        kind: String,
    ): Map<Entity, Pair<Int, Int>> {
        val result = LinkedHashMap<Entity, Pair<Int, Int>>()
        for (node in participants(store, kind)) {
            result[node] = store.sourcesOf(kind, node).size to store.targetsOf(kind, node).size
        }
        return result
    }

    /**
     * Transitive reduction: edges whose removal keeps reachability identical
     * (edge a->b is redundant when another a..b path exists). Returns the
     * redundant edges; the caller decides whether to remove them.
     */
    public fun redundantEdges(
        store: RelationStore,
        kind: String,
    ): List<Relation> {
        val redundant = ArrayList<Relation>()
        for (relation in store.relationsOf(kind)) {
            // Is target reachable from source without this direct edge?
            val visited = HashSet<Entity>()
            val queue = ArrayDeque<Entity>()
            for (target in store.targetsOf(kind, relation.source)) {
                if (target != relation.target && visited.add(target)) queue.add(target)
            }
            var reachableWithout = false
            while (queue.isNotEmpty() && !reachableWithout) {
                val current = queue.removeFirst()
                if (current == relation.target) {
                    reachableWithout = true
                    break
                }
                for (target in store.targetsOf(kind, current)) {
                    if (visited.add(target)) queue.add(target)
                }
            }
            if (reachableWithout) redundant.add(relation)
        }
        return redundant
    }
}

/**
 * Diagnostics snapshot of a [World]: entity/component counts and signature
 * histogram, for editor inspectors and perf overlays. [knownTypes] bounds
 * the scan (the world does not enumerate its stores publicly).
 */
public class WorldDiagnostics(
    public val entityCount: Int,
    public val componentCounts: Map<KClass<*>, Int>,
    public val signatureHistogram: Map<List<KClass<*>>, Int>,
) {
    public val totalComponents: Int get() = componentCounts.values.sum()

    public fun averageComponentsPerEntity(): Double = if (entityCount == 0) 0.0 else totalComponents.toDouble() / entityCount

    /** Most common signature and its entity count, or null for empty worlds. */
    public fun dominantSignature(): Pair<List<KClass<*>>, Int>? =
        signatureHistogram.entries.maxByOrNull { it.value }?.let { it.key to it.value }

    /** Human-readable summary lines, deterministic order. */
    public fun summaryLines(): List<String> {
        val lines = ArrayList<String>()
        lines.add("entities=$entityCount components=$totalComponents signatures=${signatureHistogram.size}")
        val sortedCounts =
            componentCounts.entries.sortedWith(
                compareByDescending<Map.Entry<KClass<*>, Int>> { it.value }
                    .thenBy { it.key.simpleName ?: "" },
            )
        for ((type, count) in sortedCounts) {
            lines.add("  ${type.simpleName}: $count")
        }
        return lines
    }

    public companion object {
        public fun capture(
            world: World,
            knownTypes: List<KClass<*>>,
        ): WorldDiagnostics {
            val counts = LinkedHashMap<KClass<*>, Int>()
            for (type in knownTypes) {
                counts[type] = world.count(type)
            }
            val histogram = HashMap<List<KClass<*>>, Int>()
            for (entity in world.entities()) {
                val signature = knownTypes.filter { world.has(entity, it) }
                histogram[signature] = (histogram[signature] ?: 0) + 1
            }
            return WorldDiagnostics(world.entityCount, counts, histogram)
        }
    }
}

package dev.ma3d.ecs

import kotlin.reflect.KClass

// Cached queries, change-filtered queries and ack-based delta snapshots.
//
// ArchetypeWorld answers queries by scanning; at tens of thousands of
// entities systems need the answer cached and invalidated precisely, not
// recomputed per system per tick. VersionedArchetypeWorld wraps the world
// with a structural version counter (spawn/destroy/add/remove) separate from
// the value version (component writes), so a query cache keyed on the
// structural version stays valid across pure value updates — the common case
// in a running simulation — while change queries use the value ticks the
// archetype storage already records.
//
// DeltaSnapshotter is the replication half: per client it keeps the last
// acknowledged baseline snapshot, diffs the current snapshot against it with
// WorldDelta, and encodes the delta in a compact canonical binary form with
// a CRC. A client that stops acking eventually forces a full snapshot
// instead of an ever-growing delta chain.

/**
 * Stable component-type registry: assigns each registered type a dense id and
 * a bit in a 64-bit signature mask. Registration order defines ids, so a game
 * registers its component types once at startup in a fixed order and masks
 * are then comparable across peers and saves.
 */
public class ComponentRegistry {
    private val idsByType: MutableMap<KClass<*>, Int> = mutableMapOf()
    private val typesById: MutableList<KClass<*>> = mutableListOf()
    private val namesById: MutableList<String> = mutableListOf()

    public val size: Int get() = typesById.size

    public fun register(type: KClass<*>): Int {
        idsByType[type]?.let { return it }
        require(typesById.size < MAX_TYPES) {
            "ComponentRegistry holds at most $MAX_TYPES types (one mask bit each)"
        }
        val id = typesById.size
        idsByType[type] = id
        typesById.add(type)
        namesById.add(type.qualifiedName ?: type.simpleName ?: "type$id")
        return id
    }

    public inline fun <reified T : Component> register(): Int = register(T::class)

    public fun registerAll(types: Iterable<KClass<*>>): List<Int> = types.map { register(it) }

    public fun idOf(type: KClass<*>): Int =
        idsByType[type] ?: throw IllegalArgumentException("unregistered component type: ${type.qualifiedName}")

    public fun idOrNull(type: KClass<*>): Int? = idsByType[type]

    public fun typeOf(id: Int): KClass<*> {
        require(id in typesById.indices) { "component id $id out of range" }
        return typesById[id]
    }

    public fun nameOf(id: Int): String {
        require(id in namesById.indices) { "component id $id out of range" }
        return namesById[id]
    }

    public fun types(): List<KClass<*>> = typesById.toList()

    public fun names(): List<String> = namesById.toList()

    /** Signature mask for a set of types; unknown types are an error. */
    public fun maskOf(types: Iterable<KClass<*>>): Long {
        var mask = 0L
        for (type in types) {
            mask = mask or (1L shl idOf(type))
        }
        return mask
    }

    public fun maskOfEntity(
        world: ArchetypeWorld,
        entity: Entity,
    ): Long = maskOf(world.componentsOf(entity).map { it::class })

    /** Types present in [mask], ascending by id. */
    public fun typesInMask(mask: Long): List<KClass<*>> = typesById.filterIndexed { id, _ -> mask and (1L shl id) != 0L }

    public fun describeMask(mask: Long): String =
        namesById
            .filterIndexed { id, _ -> mask and (1L shl id) != 0L }
            .joinToString("+")
            .ifEmpty { "<empty>" }

    public companion object {
        public const val MAX_TYPES: Int = 64
    }
}

/** A query expressed as signature masks, matched with three integer ops. */
public data class MaskQuery(
    public val allMask: Long = 0L,
    public val anyMask: Long = 0L,
    public val noneMask: Long = 0L,
) {
    public fun matches(signature: Long): Boolean {
        if (signature and allMask != allMask) return false
        if (anyMask != 0L && signature and anyMask == 0L) return false
        if (signature and noneMask != 0L) return false
        return true
    }

    public fun isUnconstrained(): Boolean = allMask == 0L && anyMask == 0L && noneMask == 0L

    public companion object {
        public fun fromSpec(
            registry: ComponentRegistry,
            spec: QuerySpec,
        ): MaskQuery =
            MaskQuery(
                allMask = registry.maskOf(spec.withAll),
                anyMask = registry.maskOf(spec.withAny),
                noneMask = registry.maskOf(spec.without),
            )
    }
}

/** Cache statistics for one [QueryCache]; hit rate drives cache sizing. */
public data class QueryCacheStats(
    public val hits: Long,
    public val misses: Long,
    public val evictions: Long,
    public val entries: Int,
    public val capacity: Int,
) {
    public val hitRate: Double
        get() = if (hits + misses == 0L) 0.0 else hits.toDouble() / (hits + misses).toDouble()
}

/**
 * LRU cache from [MaskQuery] to the entity list that matched at a given
 * structural version. Entries from an older version are never served; they
 * are dropped lazily on access or eagerly by [invalidateAll].
 */
public class QueryCache(
    public val capacity: Int = 128,
) {
    init {
        require(capacity > 0) { "QueryCache capacity must be positive" }
    }

    private data class Entry(
        val structuralVersion: Long,
        val entities: List<Entity>,
    )

    private val entries: LinkedHashMap<MaskQuery, Entry> = LinkedHashMap()
    private var hits: Long = 0L
    private var misses: Long = 0L
    private var evictions: Long = 0L

    public fun get(
        query: MaskQuery,
        structuralVersion: Long,
    ): List<Entity>? {
        val entry = entries[query]
        if (entry == null || entry.structuralVersion != structuralVersion) {
            if (entry != null) entries.remove(query)
            misses++
            return null
        }
        // Refresh LRU order.
        entries.remove(query)
        entries[query] = entry
        hits++
        return entry.entities
    }

    public fun put(
        query: MaskQuery,
        structuralVersion: Long,
        entities: List<Entity>,
    ) {
        entries.remove(query)
        entries[query] = Entry(structuralVersion, entities)
        while (entries.size > capacity) {
            val eldest = entries.keys.first()
            entries.remove(eldest)
            evictions++
        }
    }

    public fun invalidateAll() {
        entries.clear()
    }

    public fun invalidate(query: MaskQuery): Boolean = entries.remove(query) != null

    public val size: Int get() = entries.size

    public fun stats(): QueryCacheStats =
        QueryCacheStats(
            hits = hits,
            misses = misses,
            evictions = evictions,
            entries = entries.size,
            capacity = capacity,
        )

    public fun resetStats() {
        hits = 0L
        misses = 0L
        evictions = 0L
    }
}

/**
 * [ArchetypeWorld] plus versioning and cached mask queries.
 *
 * Structural changes (spawn, destroy, component add/remove) bump
 * [structuralVersion] and invalidate cached membership. Value writes through
 * [setValue] bump only [valueVersion] and advance the world tick stamps used
 * by change detection, so membership caches survive them. Systems read via
 * [query]; reactive systems read via [changedSince] / [queryChanged].
 */
public class VersionedArchetypeWorld(
    public val world: ArchetypeWorld = ArchetypeWorld(),
    public val registry: ComponentRegistry = ComponentRegistry(),
    cacheCapacity: Int = 128,
) {
    private val cache: QueryCache = QueryCache(cacheCapacity)

    public var structuralVersion: Long = 0L
        private set

    public var valueVersion: Long = 0L
        private set

    public val tick: Long get() = world.tick

    public val entityCount: Int get() = world.entityCount

    public fun advanceTick() {
        world.advanceTick()
    }

    public fun createEntity(components: List<Component>): Entity {
        for (component in components) registry.register(component::class)
        val entity = world.createEntity(components)
        structuralVersion++
        return entity
    }

    public fun createEntity(vararg components: Component): Entity = createEntity(components.toList())

    public fun destroyEntity(entity: Entity): Boolean {
        val destroyed = world.destroyEntity(entity)
        if (destroyed) structuralVersion++
        return destroyed
    }

    /**
     * Writes a component. Adding a new type is structural; replacing an
     * existing type is a value write and keeps query caches warm.
     */
    public fun set(
        entity: Entity,
        component: Component,
    ) {
        registry.register(component::class)
        val existed = world.has(entity, component::class)
        world.set(entity, component)
        if (existed) {
            valueVersion++
        } else {
            structuralVersion++
        }
    }

    /** Value write that requires the component to already exist. */
    public fun setValue(
        entity: Entity,
        component: Component,
    ) {
        require(world.has(entity, component::class)) {
            "setValue on $entity without ${component::class.simpleName}; use set() to add"
        }
        world.set(entity, component)
        valueVersion++
    }

    public fun remove(
        entity: Entity,
        type: KClass<*>,
    ): Boolean {
        val removed = world.remove(entity, type)
        if (removed) structuralVersion++
        return removed
    }

    public inline fun <reified T : Component> remove(entity: Entity): Boolean = remove(entity, T::class)

    public fun isAlive(entity: Entity): Boolean = world.isAlive(entity)

    public fun <T : Component> get(
        entity: Entity,
        type: KClass<T>,
    ): T? = world.get(entity, type)

    public inline fun <reified T : Component> get(entity: Entity): T? = world.get(entity, T::class)

    public fun signatureOf(entity: Entity): Long = registry.maskOfEntity(world, entity)

    /** Cached membership query; results ascending by entity index. */
    public fun query(query: MaskQuery): List<Entity> {
        cache.get(query, structuralVersion)?.let { return it }
        val result =
            world
                .entities()
                .filter { entity -> query.matches(registry.maskOfEntity(world, entity)) }
        cache.put(query, structuralVersion, result)
        return result
    }

    public fun query(spec: QuerySpec): List<Entity> = query(MaskQuery.fromSpec(registry, spec))

    public fun queryCount(query: MaskQuery): Int = query(query).size

    public fun queryFirst(query: MaskQuery): Entity? = query(query).firstOrNull()

    public fun forEach(
        query: MaskQuery,
        visitor: (Entity) -> Unit,
    ) {
        for (entity in query(query)) visitor(entity)
    }

    /** Typed iteration over a cached membership list, ascending by index. */
    public inline fun <reified T : Component> forEachComponent(
        query: MaskQuery,
        crossinline visitor: (Entity, T) -> Unit,
    ) {
        for (entity in query(query)) {
            val component = get<T>(entity)
            if (component != null) visitor(entity, component)
        }
    }

    /** Entities whose [type] component changed after [sinceTick]. */
    public fun changedSince(
        type: KClass<*>,
        sinceTick: Long,
    ): List<Entity> = world.changedSince(type, sinceTick)

    public inline fun <reified T : Component> changedSince(sinceTick: Long): List<Entity> = changedSince(T::class, sinceTick)

    /**
     * Membership query restricted to entities where at least one of
     * [changedTypes] changed after [sinceTick]: the reactive-system query.
     * Membership comes from the cache; the change filter is applied on top.
     */
    public fun queryChanged(
        query: MaskQuery,
        changedTypes: List<KClass<*>>,
        sinceTick: Long,
    ): List<Entity> {
        if (changedTypes.isEmpty()) return query(query)
        val changed = HashSet<Entity>()
        for (type in changedTypes) {
            changed.addAll(world.changedSince(type, sinceTick))
        }
        if (changed.isEmpty()) return emptyList()
        return query(query).filter { it in changed }
    }

    /** Per-type changed-entity counts after [sinceTick], for budgeting. */
    public fun changeCounts(
        types: List<KClass<*>>,
        sinceTick: Long,
    ): Map<KClass<*>, Int> = types.associateWith { world.changedSince(it, sinceTick).size }

    public fun cacheStats(): QueryCacheStats = cache.stats()

    public fun invalidateCache() {
        cache.invalidateAll()
    }

    /**
     * Distinct signatures currently alive with their entity counts, sorted by
     * mask: the archetype census a profiler or Studio inspector displays.
     */
    public fun signatureCensus(): Map<Long, Int> {
        val census = sortedMapOf<Long, Int>()
        for (entity in world.entities()) {
            val mask = registry.maskOfEntity(world, entity)
            census[mask] = (census[mask] ?: 0) + 1
        }
        return census
    }

    public fun describeCensus(): List<String> = signatureCensus().map { (mask, count) -> "${registry.describeMask(mask)} x$count" }
}

/** What a [DeltaSnapshotter] decided to send one client this tick. */
public sealed interface SnapshotPayload {
    public val tick: Long

    public val byteSize: Int

    /** Full snapshot: new client, lost baseline, or forced resync. */
    public data class Full(
        override val tick: Long,
        public val bytes: ByteArray,
    ) : SnapshotPayload {
        override val byteSize: Int get() = bytes.size

        override fun equals(other: Any?): Boolean = other is Full && tick == other.tick && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = 31 * tick.hashCode() + bytes.contentHashCode()
    }

    /** Delta against the client's acknowledged baseline tick. */
    public data class Delta(
        override val tick: Long,
        public val baselineTick: Long,
        public val bytes: ByteArray,
        public val spawned: Int,
        public val destroyed: Int,
        public val changedComponents: Int,
    ) : SnapshotPayload {
        override val byteSize: Int get() = bytes.size

        override fun equals(other: Any?): Boolean =
            other is Delta &&
                tick == other.tick &&
                baselineTick == other.baselineTick &&
                bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = 31 * tick.hashCode() + bytes.contentHashCode()
    }
}

/**
 * Canonical binary encoding of a [WorldDelta]: type table, varint entity
 * ids, length-prefixed payloads, CRC-32 trailer. Same delta, same bytes.
 * Payloads are opaque codec bytes from [WorldBinarySerializer] capture.
 */
public object WorldDeltaCodec {
    public const val MAGIC: Int = 0x4D334444 // "M3DD"
    public const val VERSION: Int = 1

    public fun encode(
        delta: WorldDelta,
        fromTick: Long,
        toTick: Long,
    ): ByteArray {
        val typeNames =
            (
                delta.spawned.values.flatMap { it.keys } +
                    delta.changed.values.flatMap { it.keys }
            ).toSet().sorted()
        val typeIndex = typeNames.withIndex().associate { it.value to it.index }
        val writer = BinaryWriter()
        writer.writeInt(MAGIC)
        writer.writeVarUInt(VERSION.toLong())
        writer.writeVarUInt(fromTick)
        writer.writeVarUInt(toTick)
        writer.writeVarUInt(typeNames.size.toLong())
        for (name in typeNames) writer.writeString(name)
        writer.writeVarUInt(delta.destroyed.size.toLong())
        var previous = 0
        for (index in delta.destroyed.sorted()) {
            writer.writeVarUInt((index - previous).toLong())
            previous = index
        }
        writeEntityMap(writer, delta.spawned, typeIndex)
        val changedSorted = delta.changed.entries.sortedBy { it.key }
        writer.writeVarUInt(changedSorted.size.toLong())
        previous = 0
        for ((entityIndex, changes) in changedSorted) {
            writer.writeVarUInt((entityIndex - previous).toLong())
            previous = entityIndex
            val sortedChanges = changes.entries.sortedBy { it.key }
            writer.writeVarUInt(sortedChanges.size.toLong())
            for ((typeName, payload) in sortedChanges) {
                writer.writeVarUInt(typeIndex.getValue(typeName).toLong())
                if (payload == null) {
                    writer.writeVarUInt(0L) // removal marker: length 0, flag below
                    writer.writeVarUInt(1L)
                } else {
                    writer.writeVarUInt((payload.size + 1).toLong())
                    writer.writeBytes(payload)
                }
            }
        }
        val body = writer.toByteArray()
        val trailer = BinaryWriter()
        trailer.writeBytes(body)
        trailer.writeInt(crc32(body))
        return trailer.toByteArray()
    }

    private fun writeEntityMap(
        writer: BinaryWriter,
        entities: Map<Int, Map<String, ByteArray>>,
        typeIndex: Map<String, Int>,
    ) {
        val sorted = entities.entries.sortedBy { it.key }
        writer.writeVarUInt(sorted.size.toLong())
        var previous = 0
        for ((entityIndex, components) in sorted) {
            writer.writeVarUInt((entityIndex - previous).toLong())
            previous = entityIndex
            val sortedComponents = components.entries.sortedBy { it.key }
            writer.writeVarUInt(sortedComponents.size.toLong())
            for ((typeName, payload) in sortedComponents) {
                writer.writeVarUInt(typeIndex.getValue(typeName).toLong())
                writer.writeVarUInt(payload.size.toLong())
                writer.writeBytes(payload)
            }
        }
    }

    public data class DecodedDelta(
        public val fromTick: Long,
        public val toTick: Long,
        public val delta: WorldDelta,
    )

    public fun decode(bytes: ByteArray): DecodedDelta {
        if (bytes.size < 8) throw WorldBinaryException("delta too short: ${bytes.size} bytes")
        val body = bytes.copyOfRange(0, bytes.size - 4)
        val storedCrc = BinaryReader(bytes.copyOfRange(bytes.size - 4, bytes.size)).readInt()
        if (storedCrc != crc32(body)) throw WorldBinaryException("delta crc mismatch")
        val reader = BinaryReader(body)
        val magic = reader.readInt()
        if (magic != MAGIC) throw WorldBinaryException("bad delta magic 0x${magic.toString(16)}")
        val version = reader.readVarUInt()
        if (version != VERSION.toLong()) throw WorldBinaryException("unsupported delta version $version")
        val fromTick = reader.readVarUInt()
        val toTick = reader.readVarUInt()
        val typeCount = reader.readCount("type count")
        val typeNames = List(typeCount) { reader.readString() }
        val destroyedCount = reader.readCount("destroyed count")
        val destroyed = mutableListOf<Int>()
        var index = 0
        repeat(destroyedCount) {
            index += reader.readCount("destroyed delta")
            destroyed.add(index)
        }
        val spawned = readEntityMap(reader, typeNames)
        val changedCount = reader.readCount("changed count")
        val changed = mutableMapOf<Int, Map<String, ByteArray?>>()
        index = 0
        repeat(changedCount) {
            index += reader.readCount("changed entity delta")
            val componentCount = reader.readCount("changed component count")
            val changes = mutableMapOf<String, ByteArray?>()
            repeat(componentCount) {
                val typeIdx = reader.readCount("type index")
                if (typeIdx !in typeNames.indices) {
                    throw WorldBinaryException("delta type index $typeIdx out of range")
                }
                val lengthPlusOne = reader.readCount("payload length")
                changes[typeNames[typeIdx]] =
                    if (lengthPlusOne == 0) {
                        val flag = reader.readCount("removal flag")
                        if (flag != 1) throw WorldBinaryException("bad removal flag $flag")
                        null
                    } else {
                        reader.readBytes(lengthPlusOne - 1)
                    }
            }
            changed[index] = changes
        }
        reader.requireExhausted()
        return DecodedDelta(fromTick, toTick, WorldDelta(spawned, destroyed, changed))
    }

    private fun readEntityMap(
        reader: BinaryReader,
        typeNames: List<String>,
    ): Map<Int, Map<String, ByteArray>> {
        val count = reader.readCount("spawned count")
        val entities = mutableMapOf<Int, Map<String, ByteArray>>()
        var index = 0
        repeat(count) {
            index += reader.readCount("spawned entity delta")
            val componentCount = reader.readCount("spawned component count")
            val components = mutableMapOf<String, ByteArray>()
            repeat(componentCount) {
                val typeIdx = reader.readCount("type index")
                if (typeIdx !in typeNames.indices) {
                    throw WorldBinaryException("delta type index $typeIdx out of range")
                }
                val length = reader.readCount("payload length")
                components[typeNames[typeIdx]] = reader.readBytes(length)
            }
            entities[index] = components
        }
        return entities
    }
}

/**
 * Per-client delta replication against acknowledged baselines.
 *
 * The server calls [recordSnapshot] every tick, [payloadFor] per client to
 * get the bytes to send, and [acknowledge] when a client confirms it applied
 * a tick. Baselines older than [maxBaselineAgeTicks] are abandoned and the
 * client gets a full snapshot, bounding delta size after packet loss. The
 * same class serves single-player replay recording (one local "client").
 */
public class DeltaSnapshotter(
    public val maxBaselineAgeTicks: Long = 120L,
    public val historyTicks: Int = 256,
) {
    init {
        require(maxBaselineAgeTicks > 0L) { "maxBaselineAgeTicks must be positive" }
        require(historyTicks > 0) { "historyTicks must be positive" }
    }

    private val history: LinkedHashMap<Long, WorldSnapshot> = LinkedHashMap()
    private val baselines: MutableMap<Int, Long> = mutableMapOf()
    private val forcedFull: MutableSet<Int> = mutableSetOf()

    public var latestTick: Long = -1L
        private set

    public var fullSnapshotsSent: Long = 0L
        private set

    public var deltasSent: Long = 0L
        private set

    public var totalBytesSent: Long = 0L
        private set

    public fun recordSnapshot(
        tick: Long,
        snapshot: WorldSnapshot,
    ) {
        require(tick > latestTick) { "snapshot ticks must increase: $tick after $latestTick" }
        history[tick] = snapshot
        latestTick = tick
        while (history.size > historyTicks) {
            history.remove(history.keys.first())
        }
    }

    public fun snapshotAt(tick: Long): WorldSnapshot? = history[tick]

    public fun baselineOf(clientId: Int): Long? = baselines[clientId]

    public fun acknowledge(
        clientId: Int,
        tick: Long,
    ): Boolean {
        if (tick !in history) return false
        val current = baselines[clientId]
        if (current != null && tick < current) return false
        baselines[clientId] = tick
        forcedFull.remove(clientId)
        return true
    }

    /** Client reports its baseline is unusable (desync): next payload is full. */
    public fun requestFullSnapshot(clientId: Int) {
        forcedFull.add(clientId)
        baselines.remove(clientId)
    }

    public fun forgetClient(clientId: Int) {
        baselines.remove(clientId)
        forcedFull.remove(clientId)
    }

    public fun clientCount(): Int = (baselines.keys + forcedFull).size

    /**
     * Bytes to send [clientId] for the latest recorded snapshot: a delta
     * against its acked baseline when one is usable, otherwise full.
     */
    public fun payloadFor(clientId: Int): SnapshotPayload {
        check(latestTick >= 0L) { "no snapshot recorded yet" }
        val current = history.getValue(latestTick)
        val baselineTick = baselines[clientId]
        val baseline = baselineTick?.let { history[it] }
        if (baselineTick == null ||
            baseline == null ||
            clientId in forcedFull ||
            latestTick - baselineTick > maxBaselineAgeTicks
        ) {
            val bytes = current.encode()
            fullSnapshotsSent++
            totalBytesSent += bytes.size
            return SnapshotPayload.Full(latestTick, bytes)
        }
        val delta = WorldDelta.between(baseline, current)
        val bytes = WorldDeltaCodec.encode(delta, baselineTick, latestTick)
        // A delta larger than the full snapshot is never worth sending.
        val fullBytes = current.encode()
        if (bytes.size >= fullBytes.size && delta.spawned.isNotEmpty()) {
            fullSnapshotsSent++
            totalBytesSent += fullBytes.size
            return SnapshotPayload.Full(latestTick, fullBytes)
        }
        deltasSent++
        totalBytesSent += bytes.size
        return SnapshotPayload.Delta(
            tick = latestTick,
            baselineTick = baselineTick,
            bytes = bytes,
            spawned = delta.spawned.size,
            destroyed = delta.destroyed.size,
            changedComponents = delta.changed.values.sumOf { it.size },
        )
    }

    /** Mean bytes per payload sent; the bandwidth figure budgets check. */
    public fun meanPayloadBytes(): Double {
        val payloads = fullSnapshotsSent + deltasSent
        return if (payloads == 0L) 0.0 else totalBytesSent.toDouble() / payloads.toDouble()
    }
}

/**
 * Client side of delta replication: holds the current snapshot, applies
 * full/delta payloads, and reports which tick to acknowledge. Applying a
 * delta against the wrong baseline is rejected with a resync request instead
 * of corrupting state.
 */
public class DeltaReceiver {
    public var currentTick: Long = -1L
        private set

    public var snapshot: WorldSnapshot? = null
        private set

    public var appliedFull: Long = 0L
        private set

    public var appliedDeltas: Long = 0L
        private set

    public var rejectedDeltas: Long = 0L
        private set

    public sealed interface ApplyResult {
        public data class Applied(
            public val tick: Long,
        ) : ApplyResult

        public data class NeedsFullSnapshot(
            public val reason: String,
        ) : ApplyResult
    }

    public fun apply(payload: SnapshotPayload): ApplyResult =
        when (payload) {
            is SnapshotPayload.Full -> applyFull(payload.tick, payload.bytes)
            is SnapshotPayload.Delta -> applyDelta(payload.bytes)
        }

    public fun applyFull(
        tick: Long,
        bytes: ByteArray,
    ): ApplyResult {
        val decoded = WorldSnapshot.decode(bytes)
        snapshot = decoded
        currentTick = tick
        appliedFull++
        return ApplyResult.Applied(tick)
    }

    public fun applyDelta(bytes: ByteArray): ApplyResult {
        val decoded = WorldDeltaCodec.decode(bytes)
        val base = snapshot
        if (base == null || decoded.fromTick != currentTick) {
            rejectedDeltas++
            return ApplyResult.NeedsFullSnapshot(
                "delta baseline ${decoded.fromTick} does not match current $currentTick",
            )
        }
        snapshot = decoded.delta.applyTo(base)
        currentTick = decoded.toTick
        appliedDeltas++
        return ApplyResult.Applied(decoded.toTick)
    }

    /** State hash of the held snapshot, for desync comparison with the server. */
    public fun stateHash(): Long? = snapshot?.stateHash()

    public fun reset() {
        snapshot = null
        currentTick = -1L
    }
}

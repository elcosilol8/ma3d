package dev.ma3d.ecs

import kotlin.reflect.KClass

// Binary world snapshots and deltas.
//
// [WorldSerializer] is the human-readable text format; this is the compact
// binary one for network replication and fast saves: varint entity ids,
// a component-type table, length-prefixed codec payloads and a CRC-32 over
// the whole snapshot. Snapshots diff into [WorldDelta]s (spawned/destroyed
// entities, changed components) so replication sends only what moved.
// Encoding is canonical — same world, same bytes, on any machine.

/** Byte codec for one component type; the game owns its component codecs. */
public interface BinaryComponentCodec<T : Component> {
    public val type: KClass<T>
    public val typeName: String
        get() = type.qualifiedName ?: type.simpleName ?: "unknown"

    public fun encode(component: T): ByteArray

    public fun decode(bytes: ByteArray): T
}

public class LambdaBinaryCodec<T : Component>(
    public override val type: KClass<T>,
    public override val typeName: String,
    private val encoder: (T) -> ByteArray,
    private val decoder: (ByteArray) -> T,
) : BinaryComponentCodec<T> {
    public override fun encode(component: T): ByteArray = encoder(component)

    public override fun decode(bytes: ByteArray): T = decoder(bytes)
}

public class WorldBinaryException(
    message: String,
) : Exception(message)

/** In-memory snapshot: entity index -> (type name -> encoded payload). */
public class WorldSnapshot(
    public val entities: Map<Int, Map<String, ByteArray>>,
) {
    public val entityCount: Int get() = entities.size
    public val componentCount: Int get() = entities.values.sumOf { it.size }

    /** Canonical byte encoding (see file header); includes CRC-32 trailer. */
    public fun encode(): ByteArray {
        val typeNames =
            entities.values
                .flatMap { it.keys }
                .toSet()
                .sorted()
        val typeIndex = typeNames.withIndex().associate { it.value to it.index }
        val writer = BinaryWriter()
        writer.writeInt(MAGIC)
        writer.writeVarUInt(VERSION.toLong())
        writer.writeVarUInt(typeNames.size.toLong())
        for (name in typeNames) writer.writeString(name)
        val sortedEntities = entities.entries.sortedBy { it.key }
        writer.writeVarUInt(sortedEntities.size.toLong())
        var previousIndex = 0
        for ((entityIndex, components) in sortedEntities) {
            writer.writeVarUInt((entityIndex - previousIndex).toLong())
            previousIndex = entityIndex
            val sortedComponents = components.entries.sortedBy { it.key }
            writer.writeVarUInt(sortedComponents.size.toLong())
            for ((typeName, payload) in sortedComponents) {
                writer.writeVarUInt(typeIndex.getValue(typeName).toLong())
                writer.writeVarUInt(payload.size.toLong())
                writer.writeBytes(payload)
            }
        }
        val body = writer.toByteArray()
        val trailer = BinaryWriter()
        trailer.writeBytes(body)
        trailer.writeInt(crc32(body))
        return trailer.toByteArray()
    }

    /** Stable hash of the canonical encoding, for desync detection. */
    public fun stateHash(): Long {
        var hash = -3750763034362895579L
        for (byte in encode()) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash *= 1099511628211L
        }
        return hash
    }

    public companion object {
        public const val MAGIC: Int = 0x4D335753 // "M3WS"
        public const val VERSION: Int = 1

        public fun decode(bytes: ByteArray): WorldSnapshot {
            if (bytes.size < 8) throw WorldBinaryException("snapshot too short: ${bytes.size} bytes")
            val body = bytes.copyOfRange(0, bytes.size - 4)
            val storedCrc = BinaryReader(bytes.copyOfRange(bytes.size - 4, bytes.size)).readInt()
            val actualCrc = crc32(body)
            if (storedCrc != actualCrc) {
                throw WorldBinaryException("snapshot crc mismatch: stored $storedCrc, computed $actualCrc")
            }
            val reader = BinaryReader(body)
            val magic = reader.readInt()
            if (magic != MAGIC) throw WorldBinaryException("bad snapshot magic 0x${magic.toString(16)}")
            val version = reader.readVarUInt()
            if (version != VERSION.toLong()) throw WorldBinaryException("unsupported snapshot version $version")
            val typeCount = reader.readCount("type count")
            val typeNames = List(typeCount) { reader.readString() }
            val entityCount = reader.readCount("entity count")
            val entities = mutableMapOf<Int, Map<String, ByteArray>>()
            var entityIndex = 0
            repeat(entityCount) {
                entityIndex += reader.readCount("entity delta")
                val componentCount = reader.readCount("component count")
                val components = mutableMapOf<String, ByteArray>()
                repeat(componentCount) {
                    val typeIdx = reader.readCount("type index")
                    if (typeIdx !in typeNames.indices) {
                        throw WorldBinaryException("type index $typeIdx out of range")
                    }
                    val payloadLength = reader.readCount("payload length")
                    components[typeNames[typeIdx]] = reader.readBytes(payloadLength)
                }
                entities[entityIndex] = components
            }
            reader.requireExhausted()
            return WorldSnapshot(entities)
        }
    }
}

/** Difference between two snapshots: the replication payload. */
public class WorldDelta(
    public val spawned: Map<Int, Map<String, ByteArray>>,
    public val destroyed: List<Int>,
    public val changed: Map<Int, Map<String, ByteArray?>>,
) {
    public val isEmpty: Boolean get() = spawned.isEmpty() && destroyed.isEmpty() && changed.isEmpty()

    /** Approximate wire size in bytes (payloads + ids), for budget checks. */
    public fun estimatedBytes(): Int {
        var total = destroyed.size * 4
        for (components in spawned.values) {
            total += 4 + components.values.sumOf { it.size + 8 }
        }
        for (components in changed.values) {
            total += 4 + components.values.sumOf { (it?.size ?: 0) + 8 }
        }
        return total
    }

    /** Applies this delta to [base], producing the target snapshot. */
    public fun applyTo(base: WorldSnapshot): WorldSnapshot {
        val entities = base.entities.mapValues { it.value.toMutableMap() }.toMutableMap()
        for (index in destroyed) entities.remove(index)
        for ((index, components) in spawned) {
            entities[index] = components.toMutableMap()
        }
        for ((index, changes) in changed) {
            val target = entities.getOrPut(index) { mutableMapOf() }
            for ((typeName, payload) in changes) {
                if (payload == null) {
                    target.remove(typeName)
                } else {
                    target[typeName] = payload
                }
            }
        }
        return WorldSnapshot(entities)
    }

    public companion object {
        /** Computes the delta that turns [from] into [to]. */
        public fun between(
            from: WorldSnapshot,
            to: WorldSnapshot,
        ): WorldDelta {
            val spawned = to.entities.filterKeys { it !in from.entities }
            val destroyed =
                from.entities.keys
                    .filter { it !in to.entities }
                    .sorted()
            val changed = mutableMapOf<Int, Map<String, ByteArray?>>()
            for ((index, targetComponents) in to.entities) {
                val baseComponents = from.entities[index] ?: continue
                val changes = mutableMapOf<String, ByteArray?>()
                for ((typeName, payload) in targetComponents) {
                    val basePayload = baseComponents[typeName]
                    if (basePayload == null || !basePayload.contentEquals(payload)) {
                        changes[typeName] = payload
                    }
                }
                for (typeName in baseComponents.keys) {
                    if (typeName !in targetComponents) changes[typeName] = null
                }
                if (changes.isNotEmpty()) changed[index] = changes
            }
            return WorldDelta(spawned, destroyed, changed)
        }
    }
}

/** Captures/restores [World]s through registered binary codecs. */
public class WorldBinarySerializer {
    private val codecsByType: MutableMap<KClass<*>, BinaryComponentCodec<*>> = mutableMapOf()
    private val codecsByName: MutableMap<String, BinaryComponentCodec<*>> = mutableMapOf()

    public fun <T : Component> register(codec: BinaryComponentCodec<T>): BinaryComponentCodec<T> {
        require(codec.type !in codecsByType) { "duplicate binary codec for ${codec.typeName}" }
        require(codec.typeName !in codecsByName) { "duplicate binary codec name ${codec.typeName}" }
        codecsByType[codec.type] = codec
        codecsByName[codec.typeName] = codec
        return codec
    }

    public inline fun <reified T : Component> register(
        typeName: String,
        noinline encoder: (T) -> ByteArray,
        noinline decoder: (ByteArray) -> T,
    ): BinaryComponentCodec<T> = register(LambdaBinaryCodec(T::class, typeName, encoder, decoder))

    public fun registeredTypes(): List<KClass<*>> = codecsByType.keys.sortedBy { it.qualifiedName ?: "" }

    /** Snapshot of [world]; only registered component types are captured. */
    public fun capture(world: World): WorldSnapshot {
        val entities = mutableMapOf<Int, Map<String, ByteArray>>()
        for (entity in world.entities()) {
            val components = mutableMapOf<String, ByteArray>()
            for ((type, codec) in codecsByType) {
                @Suppress("UNCHECKED_CAST")
                val component = world.get(entity, type as KClass<Component>) ?: continue
                @Suppress("UNCHECKED_CAST")
                components[codec.typeName] = (codec as BinaryComponentCodec<Component>).encode(component)
            }
            entities[entity.index] = components
        }
        return WorldSnapshot(entities)
    }

    /**
     * Rebuilds a world from [snapshot]. Entity indices are preserved by
     * creating (and, for gaps, destroying) entities in order; unknown type
     * names are an error, never silently dropped.
     */
    public fun restore(snapshot: WorldSnapshot): World {
        val world = World()
        if (snapshot.entities.isEmpty()) return world
        val maxIndex = snapshot.entities.keys.max()
        val created = mutableMapOf<Int, Entity>()
        for (index in 0..maxIndex) {
            val entity = world.createEntity()
            if (index in snapshot.entities) {
                created[index] = entity
            } else {
                world.destroyEntity(entity)
            }
        }
        for ((index, components) in snapshot.entities) {
            val entity = created.getValue(index)
            for ((typeName, payload) in components) {
                val codec =
                    codecsByName[typeName]
                        ?: throw WorldBinaryException("no binary codec registered for '$typeName'")
                world.set(entity, codec.decode(payload))
            }
        }
        return world
    }

    public fun encodeWorld(world: World): ByteArray = capture(world).encode()

    public fun decodeWorld(bytes: ByteArray): World = restore(WorldSnapshot.decode(bytes))
}

// Minimal canonical binary IO local to this file (ecs has no core dependency
// on the kmp-core writer; formats must stay stable regardless).
internal class BinaryWriter {
    private var buffer: ByteArray = ByteArray(256)
    private var size: Int = 0

    fun writeInt(value: Int) {
        ensure(4)
        for (i in 0 until 4) buffer[size++] = ((value ushr (i * 8)) and 0xFF).toByte()
    }

    fun writeVarUInt(value: Long) {
        var remaining = value
        while (true) {
            val low = (remaining and 0x7F).toInt()
            remaining = remaining ushr 7
            ensure(1)
            if (remaining == 0L) {
                buffer[size++] = low.toByte()
                return
            }
            buffer[size++] = (low or 0x80).toByte()
        }
    }

    fun writeBytes(bytes: ByteArray) {
        ensure(bytes.size)
        bytes.copyInto(buffer, size)
        size += bytes.size
    }

    fun writeString(text: String) {
        val bytes = text.encodeToByteArray()
        writeVarUInt(bytes.size.toLong())
        writeBytes(bytes)
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)

    private fun ensure(extra: Int) {
        if (size + extra <= buffer.size) return
        var newSize = buffer.size
        while (newSize < size + extra) newSize *= 2
        buffer = buffer.copyOf(newSize)
    }
}

internal class BinaryReader(
    private val bytes: ByteArray,
) {
    private var position: Int = 0

    fun readInt(): Int {
        requireAvailable(4)
        var result = 0
        for (i in 0 until 4) {
            result = result or ((bytes[position++].toInt() and 0xFF) shl (i * 8))
        }
        return result
    }

    fun readVarUInt(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            requireAvailable(1)
            val byte = bytes[position++].toInt() and 0xFF
            result = result or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return result
            shift += 7
            if (shift >= 70) throw WorldBinaryException("varuint too long at $position")
        }
    }

    fun readCount(what: String): Int {
        val value = readVarUInt()
        if (value < 0 || value > Int.MAX_VALUE) throw WorldBinaryException("$what out of range: $value")
        return value.toInt()
    }

    fun readBytes(count: Int): ByteArray {
        requireAvailable(count)
        val out = bytes.copyOfRange(position, position + count)
        position += count
        return out
    }

    fun readString(): String {
        val length = readCount("string length")
        return readBytes(length).decodeToString()
    }

    fun requireExhausted() {
        if (position != bytes.size) {
            throw WorldBinaryException("${bytes.size - position} trailing bytes in snapshot")
        }
    }

    private fun requireAvailable(count: Int) {
        if (position + count > bytes.size) {
            throw WorldBinaryException("snapshot truncated at $position (need $count, have ${bytes.size - position})")
        }
    }
}

internal fun crc32(bytes: ByteArray): Int {
    var crc = -1
    for (byte in bytes) {
        crc = crc xor (byte.toInt() and 0xFF)
        repeat(8) {
            crc = if (crc and 1 != 0) (crc ushr 1) xor -306674912 else crc ushr 1
        }
    }
    return crc xor -1
}

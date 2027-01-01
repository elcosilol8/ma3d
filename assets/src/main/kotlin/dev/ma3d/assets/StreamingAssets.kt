package dev.ma3d.assets

/**
 * Runtime asset streaming: priority load queue with a per-frame byte
 * budget, reference-counted handles with deferred unload, hot-reload
 * diffing, binary delta patches for bundle updates and format-version
 * negotiation. The loader itself is injected (disk, package, network);
 * this layer owns scheduling and lifetime, deterministically.
 */

public enum class LoadPriority(
    public val rank: Int,
) {
    CRITICAL(0),
    HIGH(1),
    NORMAL(2),
    LOW(3),
    BACKGROUND(4),
}

/** Lifecycle of one streamed asset. */
public enum class AssetLoadState { UNLOADED, QUEUED, LOADING, READY, FAILED }

/** Injected byte source. Implementations may block; called on pump. */
public interface AssetByteSource {
    public fun load(assetId: String): ByteArray?

    public fun sizeOf(assetId: String): Long
}

/** In-memory source for tests and embedded assets. */
public class MemoryAssetSource(
    assets: Map<String, ByteArray> = emptyMap(),
) : AssetByteSource {
    private val assets: HashMap<String, ByteArray> =
        HashMap(assets.mapValues { it.value.copyOf() })

    public fun put(
        assetId: String,
        bytes: ByteArray,
    ) {
        assets[assetId] = bytes.copyOf()
    }

    public fun remove(assetId: String) {
        assets.remove(assetId)
    }

    override fun load(assetId: String): ByteArray? = assets[assetId]?.copyOf()

    override fun sizeOf(assetId: String): Long = assets[assetId]?.size?.toLong() ?: -1L
}

/**
 * Reference-counted handle. [release] is idempotent; the asset unloads
 * when the last handle goes away (after the grace period, if any).
 */
public class AssetHandle internal constructor(
    public val assetId: String,
    private val streamer: AssetStreamer,
) {
    public var released: Boolean = false
        private set

    public val state: AssetLoadState get() = streamer.stateOf(assetId)

    public val isReady: Boolean get() = state == AssetLoadState.READY

    /** Bytes when ready, null while queued/loading/failed. */
    public fun bytes(): ByteArray? = streamer.bytesOf(assetId)

    public fun release() {
        if (released) return
        released = true
        streamer.releaseReference(assetId)
    }
}

/**
 * Streaming scheduler. [request] queues; [pump] loads in priority order
 * (FIFO inside a priority) until the byte budget is spent, always loading
 * at least one asset so progress is guaranteed. Unreferenced ready assets
 * unload after [unloadGracePumps] pumps, newest-dead last.
 */
public class AssetStreamer(
    public val source: AssetByteSource,
    public val unloadGracePumps: Int = 30,
    public val maxResidentBytes: Long = 256L * 1024 * 1024,
) {
    private class Entry(
        var state: AssetLoadState,
        var priority: LoadPriority,
        var sequence: Long,
        var refCount: Int = 0,
        var bytes: ByteArray? = null,
        var deadForPumps: Int = 0,
        var error: String? = null,
    )

    private val entries: LinkedHashMap<String, Entry> = linkedMapOf()
    private var sequence: Long = 0L

    public var totalLoaded: Int = 0
        private set
    public var totalFailed: Int = 0
        private set
    public var totalUnloaded: Int = 0
        private set

    public fun request(
        assetId: String,
        priority: LoadPriority = LoadPriority.NORMAL,
    ): AssetHandle {
        val entry =
            entries.getOrPut(assetId) {
                Entry(AssetLoadState.QUEUED, priority, sequence++)
            }
        entry.refCount++
        entry.deadForPumps = 0
        if (entry.state == AssetLoadState.UNLOADED ||
            entry.state == AssetLoadState.FAILED
        ) {
            entry.state = AssetLoadState.QUEUED
            entry.sequence = sequence++
            entry.error = null
        }
        if (priority.rank < entry.priority.rank) entry.priority = priority
        return AssetHandle(assetId, this)
    }

    /** Loads queued assets within [byteBudget]; returns how many finished. */
    public fun pump(byteBudget: Long = Long.MAX_VALUE): Int {
        var spent = 0L
        var finished = 0
        while (true) {
            val next =
                entries.entries
                    .filter { it.value.state == AssetLoadState.QUEUED }
                    .minWithOrNull(
                        compareBy({ it.value.priority.rank }, { it.value.sequence }),
                    )
                    ?: break
            val size = source.sizeOf(next.key).coerceAtLeast(0L)
            if (finished > 0 && spent >= byteBudget) break
            loadOne(next.key, next.value)
            spent += size
            finished++
        }
        ageDeadEntries()
        enforceResidentBudget()
        return finished
    }

    private fun loadOne(
        assetId: String,
        entry: Entry,
    ) {
        entry.state = AssetLoadState.LOADING
        val bytes =
            try {
                source.load(assetId)
            } catch (e: Exception) {
                entry.state = AssetLoadState.FAILED
                entry.error = e.message ?: e.toString()
                totalFailed++
                return
            }
        if (bytes == null) {
            entry.state = AssetLoadState.FAILED
            entry.error = "asset not found: $assetId"
            totalFailed++
            return
        }
        entry.bytes = bytes
        entry.state = AssetLoadState.READY
        totalLoaded++
    }

    private fun ageDeadEntries() {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val (_, entry) = iterator.next()
            if (entry.refCount == 0 && entry.state == AssetLoadState.READY) {
                entry.deadForPumps++
                if (entry.deadForPumps > unloadGracePumps) {
                    entry.bytes = null
                    entry.state = AssetLoadState.UNLOADED
                    totalUnloaded++
                }
            }
        }
    }

    private fun enforceResidentBudget() {
        while (residentBytes() > maxResidentBytes) {
            val victim =
                entries.entries
                    .filter { it.value.state == AssetLoadState.READY && it.value.refCount == 0 }
                    .maxByOrNull { it.value.deadForPumps }
                    ?: return
            victim.value.bytes = null
            victim.value.state = AssetLoadState.UNLOADED
            totalUnloaded++
        }
    }

    internal fun releaseReference(assetId: String) {
        val entry = entries[assetId] ?: return
        entry.refCount = maxOf(0, entry.refCount - 1)
        if (entry.refCount == 0) entry.deadForPumps = 0
    }

    public fun stateOf(assetId: String): AssetLoadState = entries[assetId]?.state ?: AssetLoadState.UNLOADED

    public fun bytesOf(assetId: String): ByteArray? {
        val entry = entries[assetId] ?: return null
        return if (entry.state == AssetLoadState.READY) entry.bytes?.copyOf() else null
    }

    public fun errorOf(assetId: String): String? = entries[assetId]?.error

    public fun refCountOf(assetId: String): Int = entries[assetId]?.refCount ?: 0

    public fun queuedCount(): Int = entries.values.count { it.state == AssetLoadState.QUEUED }

    public fun readyCount(): Int = entries.values.count { it.state == AssetLoadState.READY }

    public fun residentBytes(): Long = entries.values.sumOf { it.bytes?.size?.toLong() ?: 0L }

    /** Promotes/demotes a queued asset (e.g. player walks toward it). */
    public fun setPriority(
        assetId: String,
        priority: LoadPriority,
    ) {
        entries[assetId]?.priority = priority
    }

    /** Forces unload regardless of references (level teardown). */
    public fun unloadAll() {
        for (entry in entries.values) {
            if (entry.state == AssetLoadState.READY) {
                entry.bytes = null
                entry.state = AssetLoadState.UNLOADED
                totalUnloaded++
            } else if (entry.state == AssetLoadState.QUEUED) {
                entry.state = AssetLoadState.UNLOADED
            }
        }
    }
}

/** Result of diffing two asset manifests for hot reload / patching. */
public data class ManifestDelta(
    public val added: List<String>,
    public val removed: List<String>,
    public val changed: List<String>,
    public val unchanged: List<String>,
) {
    public val isEmpty: Boolean
        get() = added.isEmpty() && removed.isEmpty() && changed.isEmpty()
}

/** Manifest = assetId -> content hash hex. */
public object AssetManifests {
    public fun hashOf(bytes: ByteArray): String =
        Checksums
            .fnv1a64(bytes)
            .toULong()
            .toString(16)
            .padStart(16, '0')

    public fun build(assets: Map<String, ByteArray>): Map<String, String> =
        assets.entries
            .sortedBy { it.key }
            .associate { it.key to hashOf(it.value) }

    public fun diff(
        old: Map<String, String>,
        new: Map<String, String>,
    ): ManifestDelta {
        val added = (new.keys - old.keys).sorted()
        val removed = (old.keys - new.keys).sorted()
        val common = old.keys intersect new.keys
        val changed = common.filter { old[it] != new[it] }.sorted()
        val unchanged = common.filter { old[it] == new[it] }.sorted()
        return ManifestDelta(added, removed, changed, unchanged)
    }

    /** Stable text form: "hash  assetId" lines, sorted by assetId. */
    public fun toText(manifest: Map<String, String>): String =
        manifest.entries
            .sortedBy { it.key }
            .joinToString("\n") { "${it.value}  ${it.key}" }

    public fun parseText(text: String): Map<String, String> {
        val manifest = linkedMapOf<String, String>()
        for (line in text.lineSequence()) {
            if (line.isBlank()) continue
            val separator = line.indexOf("  ")
            require(separator > 0) { "bad manifest line: $line" }
            manifest[line.substring(separator + 2)] = line.substring(0, separator)
        }
        return manifest
    }
}

/**
 * Binary delta patch: sequence of COPY (from old) and INSERT (literal)
 * ops found by rolling-hash block matching. Applying a patch to the exact
 * old bytes reproduces the new bytes; checksums guard both ends.
 */
public object DeltaPatch {
    private const val BLOCK: Int = 64
    private const val OP_COPY: Int = 1
    private const val OP_INSERT: Int = 2

    public fun create(
        old: ByteArray,
        new: ByteArray,
    ): ByteArray {
        val writer = BinaryWriter()
        writer.writeInt(old.size)
        writer.writeInt(Checksums.crc32(old))
        writer.writeInt(new.size)
        writer.writeInt(Checksums.crc32(new))
        val index = HashMap<Long, MutableList<Int>>()
        var blockStart = 0
        while (blockStart + BLOCK <= old.size) {
            val hash = blockHash(old, blockStart)
            index.getOrPut(hash) { mutableListOf() }.add(blockStart)
            blockStart += BLOCK
        }
        var i = 0
        var literalStart = 0

        fun flushLiteral(end: Int) {
            if (end > literalStart) {
                writer.writeByte(OP_INSERT)
                writer.writeVarUInt((end - literalStart).toLong())
                writer.writeBytes(new.copyOfRange(literalStart, end))
            }
        }
        while (i + BLOCK <= new.size) {
            val candidates = index[blockHash(new, i)].orEmpty()
            var bestOffset = -1
            var bestLength = 0
            for (candidate in candidates) {
                var length = 0
                while (candidate + length < old.size &&
                    i + length < new.size &&
                    old[candidate + length] == new[i + length]
                ) {
                    length++
                }
                if (length > bestLength) {
                    bestLength = length
                    bestOffset = candidate
                }
            }
            if (bestLength >= BLOCK) {
                flushLiteral(i)
                writer.writeByte(OP_COPY)
                writer.writeVarUInt(bestOffset.toLong())
                writer.writeVarUInt(bestLength.toLong())
                i += bestLength
                literalStart = i
            } else {
                i++
            }
        }
        flushLiteral(new.size)
        return writer.toByteArray()
    }

    public fun apply(
        old: ByteArray,
        patch: ByteArray,
    ): ByteArray {
        val reader = BinaryReader(patch)
        val oldSize = reader.readInt()
        val oldCrc = reader.readInt()
        val newSize = reader.readInt()
        val newCrc = reader.readInt()
        if (old.size != oldSize || Checksums.crc32(old) != oldCrc) {
            throw BinaryFormatException("delta patch does not match source bytes")
        }
        if (newSize < 0 || newSize > 512 * 1024 * 1024) {
            throw BinaryFormatException("delta patch target size out of range: $newSize")
        }
        val out = ByteArray(newSize)
        var written = 0
        while (written < newSize) {
            when (val op = reader.readByte()) {
                OP_COPY -> {
                    val offset = reader.readVarUInt()
                    val length = reader.readVarUInt()
                    if (offset < 0 ||
                        length <= 0 ||
                        offset + length > old.size ||
                        written + length > newSize
                    ) {
                        throw BinaryFormatException("delta COPY out of range")
                    }
                    old.copyInto(out, written, offset.toInt(), (offset + length).toInt())
                    written += length.toInt()
                }
                OP_INSERT -> {
                    val length = reader.readVarUInt()
                    if (length <= 0 || written + length > newSize) {
                        throw BinaryFormatException("delta INSERT out of range")
                    }
                    val literal = reader.readBytes(length.toInt())
                    literal.copyInto(out, written)
                    written += length.toInt()
                }
                else -> throw BinaryFormatException("unknown delta op $op")
            }
        }
        if (Checksums.crc32(out) != newCrc) {
            throw BinaryFormatException("delta patch result CRC mismatch")
        }
        return out
    }

    private fun blockHash(
        bytes: ByteArray,
        offset: Int,
    ): Long {
        var hash = -3750763034362895579L
        for (i in offset until offset + BLOCK) {
            hash = hash xor (bytes[i].toLong() and 0xFF)
            hash *= 1099511628211L
        }
        return hash
    }
}

/**
 * Format-version negotiation between a cooked bundle and the runtime:
 * the runtime advertises [minSupported]..[maxSupported] per kind; a bundle
 * is loadable when every kind it carries falls in range, migratable when
 * it is older than max but at least min.
 */
public data class VersionRange(
    public val minSupported: Int,
    public val maxSupported: Int,
) {
    init {
        require(minSupported >= 1 && maxSupported >= minSupported) {
            "invalid version range $minSupported..$maxSupported"
        }
    }

    public fun supports(version: Int): Boolean = version in minSupported..maxSupported

    public fun needsMigration(version: Int): Boolean = version in minSupported until maxSupported
}

public object VersionNegotiation {
    public enum class Verdict { CURRENT, MIGRATABLE, TOO_OLD, TOO_NEW, UNKNOWN_KIND }

    public fun verdict(
        kind: String,
        version: Int,
        supported: Map<String, VersionRange>,
    ): Verdict {
        val range = supported[kind] ?: return Verdict.UNKNOWN_KIND
        return when {
            version > range.maxSupported -> Verdict.TOO_NEW
            version < range.minSupported -> Verdict.TOO_OLD
            version < range.maxSupported -> Verdict.MIGRATABLE
            else -> Verdict.CURRENT
        }
    }

    /** Worst verdict across a bundle, with per-kind detail. */
    public fun checkBundle(
        bundle: Map<String, Int>,
        supported: Map<String, VersionRange>,
    ): Map<String, Verdict> =
        bundle.entries
            .sortedBy { it.key }
            .associate { it.key to verdict(it.key, it.value, supported) }

    public fun isLoadable(verdicts: Map<String, Verdict>): Boolean =
        verdicts.values.all { it == Verdict.CURRENT || it == Verdict.MIGRATABLE }
}

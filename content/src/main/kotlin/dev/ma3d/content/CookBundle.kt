package dev.ma3d.content

import dev.ma3d.assets.XxHash64
import dev.ma3d.assets.Zstd
import dev.ma3d.assets.ZstdEncoder

/**
 * Cooked-asset bundle format: many cooked outputs in one file with a
 * random-access index, per-entry content hash and optional Zstd
 * compression — what the cooker ships instead of a directory of loose
 * files.
 *
 * Layout (all integers little-endian):
 * - header: magic "MA3DBND1", entry count u32, index offset u64,
 * - payloads: entry bytes concatenated (raw or one Zstd frame each),
 * - index at [index offset]: per entry, id length u16 + id UTF-8,
 *   combined hash i64, payload offset u64, stored size u32, original
 *   size u32, codec u8 (0 raw, 1 zstd), xxHash64 of original bytes,
 * - footer: index offset u64 repeated + magic "MA3DBND1" again, so a
 *   reader can start from either end and detect truncation.
 *
 * Entries are stored sorted by id and payloads in id order, so the
 * same cooked set always produces byte-identical bundles (the
 * incremental cooker's determinism extends to shipping). Reading
 * verifies offsets, sizes and the per-entry hash; a corrupted bundle
 * fails loudly instead of serving wrong assets.
 */
public data class CookBundleEntry(
    public val id: String,
    public val combinedHash: Long,
    public val storedSize: Int,
    public val originalSize: Int,
    public val compressed: Boolean,
)

public class CookBundle(
    public val entries: List<CookBundleEntry>,
    private val payloads: Map<String, ByteArray>,
) {
    public val ids: List<String> get() = entries.map { it.id }
    public val totalOriginalBytes: Long get() = entries.sumOf { it.originalSize.toLong() }
    public val totalStoredBytes: Long get() = entries.sumOf { it.storedSize.toLong() }

    public fun contains(id: String): Boolean = payloads.containsKey(id)

    public fun entry(id: String): CookBundleEntry? = entries.firstOrNull { it.id == id }

    /** Decompressed bytes for [id], hash-verified at read time. */
    public fun read(id: String): ByteArray = payloads[id]?.copyOf() ?: throw ImportException("cook bundle has no entry '$id'")

    public fun describe(): String {
        val builder = StringBuilder()
        builder.append("cook bundle: ${entries.size} entries, ")
        builder.append("$totalStoredBytes stored / $totalOriginalBytes original bytes\n")
        for (entry in entries) {
            builder
                .append("  ${entry.id} hash=${ContentHash.hex(entry.combinedHash).take(12)}")
                .append(" ${entry.storedSize}/${entry.originalSize}B")
                .append(if (entry.compressed) " zstd\n" else " raw\n")
        }
        return builder.toString()
    }
}

public object CookBundleCodec {
    private val MAGIC: ByteArray = "MA3DBND1".encodeToByteArray()
    private const val HEADER_SIZE: Int = 8 + 4 + 8
    private const val FOOTER_SIZE: Int = 8 + 8

    /**
     * Packs [outputs] (node id to cooked bytes) with their combined
     * hashes from [manifest]. Entries whose Zstd frame is not smaller
     * than the raw bytes are stored raw.
     */
    public fun pack(
        outputs: Map<String, ByteArray>,
        manifest: CookManifest,
        compress: Boolean = true,
    ): ByteArray {
        val ids = outputs.keys.sorted()
        val sink = Sink()
        sink.bytes(MAGIC)
        sink.u32(ids.size)
        sink.u64(0) // index offset, patched below
        val entries = mutableListOf<CookBundleEntry>()
        val offsets = mutableListOf<Long>()
        for (id in ids) {
            val data = outputs.getValue(id)
            val hash =
                manifest.hashes[id]
                    ?: throw ImportException("cook bundle entry '$id' has no manifest hash")
            val compressed = if (compress && data.isNotEmpty()) ZstdEncoder.compress(data) else null
            val useCompressed = compressed != null && compressed.size < data.size
            offsets += sink.size.toLong()
            if (useCompressed) {
                sink.bytes(compressed)
            } else {
                sink.bytes(data)
            }
            entries +=
                CookBundleEntry(
                    id = id,
                    combinedHash = hash,
                    storedSize = if (useCompressed) compressed.size else data.size,
                    originalSize = data.size,
                    compressed = useCompressed,
                )
        }
        val indexOffset = sink.size.toLong()
        for ((index, entry) in entries.withIndex()) {
            val idBytes = entry.id.encodeToByteArray()
            require(idBytes.size <= 0xFFFF) { "cook bundle entry id too long: ${entry.id}" }
            sink.u16(idBytes.size)
            sink.bytes(idBytes)
            sink.u64(entry.combinedHash)
            sink.u64(offsets[index])
            sink.u32(entry.storedSize)
            sink.u32(entry.originalSize)
            sink.u8(if (entry.compressed) 1 else 0)
            sink.u64(XxHash64.hash(outputs.getValue(entry.id)))
        }
        sink.u64(indexOffset)
        sink.bytes(MAGIC)
        val out = sink.toByteArray()
        writeU64(out, 12, indexOffset)
        return out
    }

    /** Parses and fully verifies a bundle (offsets, sizes, hashes). */
    public fun unpack(bytes: ByteArray): CookBundle {
        if (bytes.size < HEADER_SIZE + FOOTER_SIZE) {
            throw ImportException("cook bundle too small: ${bytes.size} bytes")
        }
        if (!bytes.copyOfRange(0, 8).contentEquals(MAGIC)) {
            throw ImportException("not a cook bundle (bad header magic)")
        }
        if (!bytes.copyOfRange(bytes.size - 8, bytes.size).contentEquals(MAGIC)) {
            throw ImportException("cook bundle truncated (bad footer magic)")
        }
        val entryCount = readU32(bytes, 8)
        val indexOffset = readU64(bytes, 12)
        val footerIndexOffset = readU64(bytes, bytes.size - FOOTER_SIZE)
        if (indexOffset != footerIndexOffset) {
            throw ImportException("cook bundle index offset mismatch: header $indexOffset, footer $footerIndexOffset")
        }
        if (indexOffset < HEADER_SIZE || indexOffset > bytes.size - FOOTER_SIZE) {
            throw ImportException("cook bundle index offset $indexOffset outside file")
        }
        if (entryCount < 0 || entryCount > 1_000_000) {
            throw ImportException("cook bundle entry count $entryCount implausible")
        }
        var cursor = indexOffset.toInt()
        val indexEnd = bytes.size - FOOTER_SIZE
        val entries = mutableListOf<CookBundleEntry>()
        val payloads = LinkedHashMap<String, ByteArray>()
        repeat(entryCount) {
            if (cursor + 2 > indexEnd) throw ImportException("cook bundle index truncated")
            val idLength = readU16(bytes, cursor)
            cursor += 2
            if (cursor + idLength + 8 + 8 + 4 + 4 + 1 + 8 > indexEnd) {
                throw ImportException("cook bundle index entry truncated")
            }
            val id = bytes.copyOfRange(cursor, cursor + idLength).decodeToString()
            cursor += idLength
            val combinedHash = readU64(bytes, cursor)
            cursor += 8
            val payloadOffset = readU64(bytes, cursor)
            cursor += 8
            val storedSize = readU32(bytes, cursor)
            cursor += 4
            val originalSize = readU32(bytes, cursor)
            cursor += 4
            val codec = bytes[cursor].toInt() and 0xFF
            cursor += 1
            val contentHash = readU64(bytes, cursor)
            cursor += 8
            if (id in payloads) throw ImportException("cook bundle duplicate entry '$id'")
            if (payloadOffset < HEADER_SIZE ||
                storedSize < 0 ||
                originalSize < 0 ||
                payloadOffset + storedSize > indexOffset
            ) {
                throw ImportException("cook bundle entry '$id' payload range outside file")
            }
            val stored =
                bytes.copyOfRange(payloadOffset.toInt(), (payloadOffset + storedSize).toInt())
            val data =
                when (codec) {
                    0 -> stored
                    1 -> Zstd.decompress(stored)
                    else -> throw ImportException("cook bundle entry '$id' unknown codec $codec")
                }
            if (data.size != originalSize) {
                throw ImportException(
                    "cook bundle entry '$id' decoded to ${data.size} bytes, expected $originalSize",
                )
            }
            if (XxHash64.hash(data) != contentHash) {
                throw ImportException("cook bundle entry '$id' content hash mismatch (corrupt bundle)")
            }
            entries += CookBundleEntry(id, combinedHash, storedSize, originalSize, codec == 1)
            payloads[id] = data
        }
        if (cursor != indexEnd) {
            throw ImportException("cook bundle index has ${indexEnd - cursor} trailing bytes")
        }
        return CookBundle(entries, payloads)
    }

    /** Header-only check without decoding payloads. */
    public fun isBundle(bytes: ByteArray): Boolean =
        bytes.size >= HEADER_SIZE + FOOTER_SIZE &&
            bytes.copyOfRange(0, 8).contentEquals(MAGIC) &&
            bytes.copyOfRange(bytes.size - 8, bytes.size).contentEquals(MAGIC)

    private fun readU16(
        bytes: ByteArray,
        offset: Int,
    ): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun readU64(
        bytes: ByteArray,
        offset: Int,
    ): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = value or ((bytes[offset + index].toInt() and 0xFF).toLong() shl (8 * index))
        }
        return value
    }

    private fun writeU64(
        bytes: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (index in 0 until 8) {
            bytes[offset + index] = (value ushr (8 * index)).toByte()
        }
    }

    private class Sink {
        private var buffer: ByteArray = ByteArray(8192)
        var size: Int = 0
            private set

        private fun ensure(extra: Int) {
            if (size + extra > buffer.size) {
                buffer = buffer.copyOf(maxOf(buffer.size * 2, size + extra))
            }
        }

        fun u8(value: Int) {
            ensure(1)
            buffer[size++] = value.toByte()
        }

        fun u16(value: Int) {
            u8(value)
            u8(value ushr 8)
        }

        fun u32(value: Int) {
            for (shift in 0..24 step 8) u8(value ushr shift)
        }

        fun u64(value: Long) {
            for (shift in 0..56 step 8) u8((value ushr shift).toInt())
        }

        fun bytes(data: ByteArray) {
            ensure(data.size)
            data.copyInto(buffer, size)
            size += data.size
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }
}

/**
 * Byte-budget LRU eviction for the cook cache, with pinning: entries
 * a running cook depends on are never evicted, and eviction order is
 * deterministic (least recently used, ties by hash) so cache behavior
 * reproduces across machines.
 */
public class CookCacheEviction(
    public val maxBytes: Long,
) {
    private class Entry(
        var sizeBytes: Long,
        var lastUsedTick: Long,
        var pinned: Boolean,
    )

    private val entries = mutableMapOf<Long, Entry>()
    private var tick: Long = 0

    init {
        require(maxBytes > 0) { "maxBytes must be > 0" }
    }

    public val entryCount: Int get() = entries.size
    public val totalBytes: Long get() = entries.values.sumOf { it.sizeBytes }
    public val pinnedBytes: Long get() = entries.values.filter { it.pinned }.sumOf { it.sizeBytes }

    public fun record(
        hash: Long,
        sizeBytes: Long,
        pinned: Boolean = false,
    ) {
        require(sizeBytes >= 0) { "sizeBytes must be >= 0" }
        val existing = entries[hash]
        if (existing == null) {
            entries[hash] = Entry(sizeBytes, ++tick, pinned)
        } else {
            existing.sizeBytes = sizeBytes
            existing.lastUsedTick = ++tick
            existing.pinned = existing.pinned || pinned
        }
    }

    public fun touch(hash: Long) {
        entries[hash]?.let { it.lastUsedTick = ++tick }
    }

    public fun pin(hash: Long) {
        entries[hash]?.pinned = true
    }

    public fun unpin(hash: Long) {
        entries[hash]?.pinned = false
    }

    public fun contains(hash: Long): Boolean = entries.containsKey(hash)

    /**
     * Evicts least-recently-used unpinned entries until the cache is
     * within budget or only pinned entries remain. Returns evicted
     * hashes in eviction order.
     */
    public fun evictToBudget(): List<Long> {
        val evicted = mutableListOf<Long>()
        while (totalBytes > maxBytes) {
            val victim =
                entries.entries
                    .filter { !it.value.pinned }
                    .minWithOrNull(compareBy({ it.value.lastUsedTick }, { it.key }))
                    ?: break
            entries.remove(victim.key)
            evicted += victim.key
        }
        return evicted
    }

    /** Hashes that would be evicted, without mutating the cache. */
    public fun previewEviction(): List<Long> {
        var remaining = totalBytes
        val evicted = mutableListOf<Long>()
        val candidates =
            entries.entries
                .filter { !it.value.pinned }
                .sortedWith(compareBy({ it.value.lastUsedTick }, { it.key }))
        for (candidate in candidates) {
            if (remaining <= maxBytes) break
            evicted += candidate.key
            remaining -= candidate.value.sizeBytes
        }
        return evicted
    }
}

/** Deterministic text form of a [CookPlan] for CI logs and diffs. */
public object CookPlanSerializer {
    public fun serialize(plan: CookPlan): String {
        val builder = StringBuilder()
        builder.append("ma3d-cook-plan v1\n")
        for (entry in plan.entries) {
            builder
                .append(entry.action.name)
                .append(' ')
                .append(entry.nodeId)
                .append(' ')
                .append(ContentHash.hex(entry.combinedHash))
                .append(' ')
                .append(entry.reason.replace('\n', ' '))
                .append('\n')
        }
        for (removed in plan.removedNodeIds) {
            builder.append("REMOVE ").append(removed).append('\n')
        }
        return builder.toString()
    }

    public fun parse(text: String): CookPlan {
        val lines = text.lines().filter { it.isNotBlank() }
        require(lines.isNotEmpty() && lines.first() == "ma3d-cook-plan v1") {
            "not a serialized cook plan"
        }
        val entries = mutableListOf<CookPlanEntry>()
        val removed = mutableListOf<String>()
        for (line in lines.drop(1)) {
            val parts = line.split(" ", limit = 4)
            when (parts[0]) {
                "REMOVE" -> {
                    require(parts.size == 2) { "bad cook plan line: $line" }
                    removed += parts[1]
                }
                else -> {
                    require(parts.size == 4) { "bad cook plan line: $line" }
                    val action =
                        CookAction.entries.firstOrNull { it.name == parts[0] }
                            ?: throw IllegalArgumentException("unknown cook action ${parts[0]}")
                    val hash =
                        parts[2].toULongOrNull(16)
                            ?: throw IllegalArgumentException("bad hash in cook plan line: $line")
                    entries += CookPlanEntry(parts[1], action, hash.toLong(), parts[3])
                }
            }
        }
        return CookPlan(entries, removed)
    }

    /** Lines that differ between two plans, for CI change summaries. */
    public fun diff(
        before: CookPlan,
        after: CookPlan,
    ): List<String> {
        val beforeById = before.entries.associateBy { it.nodeId }
        val afterById = after.entries.associateBy { it.nodeId }
        val changes = mutableListOf<String>()
        for (id in (beforeById.keys + afterById.keys).sorted()) {
            val old = beforeById[id]
            val new = afterById[id]
            when {
                old == null -> changes += "+ $id ${new!!.action}"
                new == null -> changes += "- $id ${old.action}"
                old.action != new.action ->
                    changes += "~ $id ${old.action} -> ${new.action} (${new.reason})"
                old.combinedHash != new.combinedHash ->
                    changes += "~ $id hash changed (${new.reason})"
            }
        }
        return changes
    }
}

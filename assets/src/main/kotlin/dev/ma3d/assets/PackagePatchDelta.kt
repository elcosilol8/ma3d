package dev.ma3d.assets

import kotlin.math.max
import kotlin.math.min

/**
 * Binary and package deltas for patching cooked content without
 * re-downloading whole packages.
 *
 * [ByteDelta] encodes the difference between two byte arrays as
 * copy-from-base and insert-literal operations, found with a
 * rolling-hash block matcher: the base is indexed by 16-byte
 * block hashes, the target is scanned for matches, and matches
 * are extended in both directions. Every delta carries the base
 * and target content hashes; applying a delta to the wrong base
 * or producing a corrupted target is a named error, never a
 * silently wrong asset.
 *
 * [PackagePatchDelta] lifts that to whole [AssetPackage]s: entries
 * are added, removed, kept (identical hash) or replaced (byte
 * delta when it beats storing the new payload, full payload
 * otherwise). Applying a package delta rebuilds a normal
 * package through [PackageBuilder], so the result verifies with
 * the usual package machinery.
 */
public object ByteDelta {
    public const val MAGIC: String = "MDLT"
    public const val VERSION: Int = 1

    private const val BLOCK_SIZE: Int = 16
    private const val OP_COPY: Int = 0
    private const val OP_INSERT: Int = 1

    public class Stats(
        public val baseSize: Int,
        public val targetSize: Int,
        public val deltaSize: Int,
        public val copyOperations: Int,
        public val insertOperations: Int,
        public val copiedBytes: Int,
        public val insertedBytes: Int,
    ) {
        public val savingsFraction: Double
            get() = if (targetSize == 0) 0.0 else 1.0 - deltaSize.toDouble() / targetSize
    }

    /** Encodes [target] as a delta against [base]. */
    public fun encode(
        base: ByteArray,
        target: ByteArray,
    ): ByteArray {
        val operations = diff(base, target)
        val writer = BinaryWriter()
        writer.writeString(ContentHash.of(base).hex)
        writer.writeVarUInt(base.size.toLong())
        writer.writeString(ContentHash.of(target).hex)
        writer.writeVarUInt(target.size.toLong())
        writer.writeVarUInt(operations.size.toLong())
        for (operation in operations) {
            when (operation) {
                is Operation.Copy -> {
                    writer.writeByte(OP_COPY)
                    writer.writeVarUInt(operation.offset.toLong())
                    writer.writeVarUInt(operation.length.toLong())
                }
                is Operation.Insert -> {
                    writer.writeByte(OP_INSERT)
                    writer.writeByteArray(operation.data)
                }
            }
        }
        return BinaryEnvelope.wrap(MAGIC, VERSION, writer.toByteArray())
    }

    /** Applies [delta] to [base], verifying both hashes. */
    public fun apply(
        base: ByteArray,
        delta: ByteArray,
    ): ByteArray {
        val envelope = BinaryEnvelope.unwrap(MAGIC, VERSION, delta)
        val reader = BinaryReader(envelope.payload)
        val baseHash = reader.readString()
        val baseSize = reader.readVarUInt().toInt()
        val targetHash = reader.readString()
        val targetSize = reader.readVarUInt().toInt()
        if (base.size != baseSize || ContentHash.of(base).hex != baseHash) {
            throw BinaryFormatException("delta base mismatch: expected $baseHash/$baseSize bytes")
        }
        val operationCount = reader.readVarUInt().toInt()
        val out = ByteArray(targetSize)
        var cursor = 0
        repeat(operationCount) {
            when (val op = reader.readByte()) {
                OP_COPY -> {
                    val offset = reader.readVarUInt().toInt()
                    val length = reader.readVarUInt().toInt()
                    if (offset < 0 || length < 0 || offset + length > base.size) {
                        throw BinaryFormatException("delta copy [$offset, ${offset + length}) outside base")
                    }
                    if (cursor + length > targetSize) {
                        throw BinaryFormatException("delta overruns target size $targetSize")
                    }
                    base.copyInto(out, cursor, offset, offset + length)
                    cursor += length
                }
                OP_INSERT -> {
                    val data = reader.readByteArray()
                    if (cursor + data.size > targetSize) {
                        throw BinaryFormatException("delta overruns target size $targetSize")
                    }
                    data.copyInto(out, cursor)
                    cursor += data.size
                }
                else -> throw BinaryFormatException("unknown delta operation $op")
            }
        }
        if (cursor != targetSize) {
            throw BinaryFormatException("delta produced $cursor bytes, expected $targetSize")
        }
        if (ContentHash.of(out).hex != targetHash) {
            throw BinaryFormatException("delta target hash mismatch (corrupted delta)")
        }
        return out
    }

    public fun stats(
        base: ByteArray,
        target: ByteArray,
        delta: ByteArray,
    ): Stats {
        val operations = diff(base, target)
        return Stats(
            baseSize = base.size,
            targetSize = target.size,
            deltaSize = delta.size,
            copyOperations = operations.count { it is Operation.Copy },
            insertOperations = operations.count { it is Operation.Insert },
            copiedBytes = operations.filterIsInstance<Operation.Copy>().sumOf { it.length },
            insertedBytes = operations.filterIsInstance<Operation.Insert>().sumOf { it.data.size },
        )
    }

    private sealed class Operation {
        class Copy(
            val offset: Int,
            val length: Int,
        ) : Operation()

        class Insert(
            val data: ByteArray,
        ) : Operation()
    }

    private fun blockHash(
        data: ByteArray,
        offset: Int,
        length: Int,
    ): Long {
        // FNV-1a over the block; collisions are resolved by the
        // byte comparison during match extension.
        var hash = -3750763034362895579L
        for (index in offset until offset + length) {
            hash = hash xor (data[index].toLong() and 0xFF)
            hash *= 1099511628211L
        }
        return hash
    }

    private fun diff(
        base: ByteArray,
        target: ByteArray,
    ): List<Operation> {
        if (target.isEmpty()) return emptyList()
        if (base.size < BLOCK_SIZE || target.size < BLOCK_SIZE) {
            return listOf(Operation.Insert(target.copyOf()))
        }
        val index = HashMap<Long, MutableList<Int>>()
        var baseOffset = 0
        while (baseOffset + BLOCK_SIZE <= base.size) {
            index.getOrPut(blockHash(base, baseOffset, BLOCK_SIZE)) { mutableListOf() } += baseOffset
            baseOffset += BLOCK_SIZE
        }
        val operations = mutableListOf<Operation>()
        var literalStart = 0
        var cursor = 0

        fun flushLiteral(until: Int) {
            if (until > literalStart) {
                operations += Operation.Insert(target.copyOfRange(literalStart, until))
            }
        }
        while (cursor + BLOCK_SIZE <= target.size) {
            val candidates = index[blockHash(target, cursor, BLOCK_SIZE)]
            var bestOffset = -1
            var bestLength = 0
            var bestBackExtension = 0
            if (candidates != null) {
                for (candidate in candidates) {
                    if (!base.regionMatches(candidate, target, cursor, BLOCK_SIZE)) continue
                    var length = BLOCK_SIZE
                    while (cursor + length < target.size &&
                        candidate + length < base.size &&
                        base[candidate + length] == target[cursor + length]
                    ) {
                        length++
                    }
                    var back = 0
                    while (cursor - back - 1 >= literalStart &&
                        candidate - back - 1 >= 0 &&
                        base[candidate - back - 1] == target[cursor - back - 1]
                    ) {
                        back++
                    }
                    if (length + back > bestLength + bestBackExtension) {
                        bestOffset = candidate
                        bestLength = length
                        bestBackExtension = back
                    }
                }
            }
            if (bestOffset >= 0 && bestLength + bestBackExtension >= BLOCK_SIZE) {
                val matchStart = cursor - bestBackExtension
                flushLiteral(matchStart)
                operations +=
                    Operation.Copy(
                        offset = bestOffset - bestBackExtension,
                        length = bestLength + bestBackExtension,
                    )
                cursor += bestLength
                literalStart = cursor
            } else {
                cursor++
            }
        }
        flushLiteral(target.size)
        return operations
    }

    private fun ByteArray.regionMatches(
        offset: Int,
        other: ByteArray,
        otherOffset: Int,
        length: Int,
    ): Boolean {
        for (index in 0 until length) {
            if (this[offset + index] != other[otherOffset + index]) return false
        }
        return true
    }
}

public class PackagePatchDeltaStats(
    public val addedEntries: Int,
    public val removedEntries: Int,
    public val keptEntries: Int,
    public val replacedEntries: Int,
    public val deltaBytes: Int,
    public val targetPackageBytes: Int,
) {
    public val savingsFraction: Double
        get() =
            if (targetPackageBytes == 0) {
                0.0
            } else {
                1.0 - deltaBytes.toDouble() / targetPackageBytes
            }

    public fun describe(): String =
        "package delta: +$addedEntries -$removedEntries =$keptEntries ~$replacedEntries entries, " +
            "${deltaBytes}B vs ${targetPackageBytes}B target " +
            "(${String.format(java.util.Locale.ROOT, "%.1f", savingsFraction * 100)}% saved)"
}

public object PackagePatchDelta {
    public const val MAGIC: String = "MPDL"
    public const val VERSION: Int = 1

    private const val ENTRY_KEPT: Int = 0
    private const val ENTRY_FULL: Int = 1
    private const val ENTRY_DELTA: Int = 2
    private const val ENTRY_REMOVED: Int = 3

    /**
     * Encodes the difference from [base] to [target] (both raw
     * package bytes as produced by [PackageBuilder.build]).
     */
    public fun encode(
        base: ByteArray,
        target: ByteArray,
    ): ByteArray {
        val basePackage = AssetPackage.read(base)
        val targetPackage = AssetPackage.read(target)
        val writer = BinaryWriter()
        writer.writeString(ContentHash.of(base).hex)
        writer.writeString(ContentHash.of(target).hex)
        val targetPaths = targetPackage.paths().toSet()
        val removed = basePackage.paths().filter { it !in targetPaths }
        writer.writeVarUInt((targetPackage.size + removed.size).toLong())
        for (path in removed) {
            writer.writeByte(ENTRY_REMOVED)
            writer.writeString(path)
        }
        for (entry in targetPackage.entries) {
            val baseEntry = basePackage.entry(entry.path)
            when {
                baseEntry != null && baseEntry.contentHash == entry.contentHash -> {
                    writer.writeByte(ENTRY_KEPT)
                    writer.writeString(entry.path)
                    writer.writeString(entry.kind)
                }
                baseEntry != null -> {
                    val baseData = basePackage.extract(entry.path)
                    val targetData = targetPackage.extract(entry.path)
                    val delta = ByteDelta.encode(baseData, targetData)
                    if (delta.size < targetData.size) {
                        writer.writeByte(ENTRY_DELTA)
                        writer.writeString(entry.path)
                        writer.writeString(entry.kind)
                        writer.writeByteArray(delta)
                    } else {
                        writer.writeByte(ENTRY_FULL)
                        writer.writeString(entry.path)
                        writer.writeString(entry.kind)
                        writer.writeByteArray(targetData)
                    }
                }
                else -> {
                    writer.writeByte(ENTRY_FULL)
                    writer.writeString(entry.path)
                    writer.writeString(entry.kind)
                    writer.writeByteArray(targetPackage.extract(entry.path))
                }
            }
        }
        return BinaryEnvelope.wrap(MAGIC, VERSION, writer.toByteArray())
    }

    /**
     * Applies [delta] to [base] package bytes and returns the new
     * package bytes. The base hash must match the one the delta
     * was built against.
     */
    public fun apply(
        base: ByteArray,
        delta: ByteArray,
    ): ByteArray {
        val envelope = BinaryEnvelope.unwrap(MAGIC, VERSION, delta)
        val reader = BinaryReader(envelope.payload)
        val baseHash = reader.readString()
        reader.readString() // target package hash, informational
        if (ContentHash.of(base).hex != baseHash) {
            throw BinaryFormatException("package delta base mismatch: expected $baseHash")
        }
        val basePackage = AssetPackage.read(base)
        val builder = PackageBuilder()
        val entryCount = reader.readVarUInt().toInt()
        repeat(entryCount) {
            when (val kind = reader.readByte()) {
                ENTRY_REMOVED -> reader.readString()
                ENTRY_KEPT -> {
                    val path = reader.readString()
                    val entryKind = reader.readString()
                    builder.add(path, entryKind, basePackage.extract(path))
                }
                ENTRY_FULL -> {
                    val path = reader.readString()
                    val entryKind = reader.readString()
                    builder.add(path, entryKind, reader.readByteArray())
                }
                ENTRY_DELTA -> {
                    val path = reader.readString()
                    val entryKind = reader.readString()
                    val entryDelta = reader.readByteArray()
                    builder.add(path, entryKind, ByteDelta.apply(basePackage.extract(path), entryDelta))
                }
                else -> throw BinaryFormatException("unknown package delta entry kind $kind")
            }
        }
        return builder.build()
    }

    public fun stats(
        base: ByteArray,
        target: ByteArray,
        delta: ByteArray,
    ): PackagePatchDeltaStats {
        val basePackage = AssetPackage.read(base)
        val targetPackage = AssetPackage.read(target)
        var added = 0
        var kept = 0
        var replaced = 0
        for (entry in targetPackage.entries) {
            val baseEntry = basePackage.entry(entry.path)
            when {
                baseEntry == null -> added++
                baseEntry.contentHash == entry.contentHash -> kept++
                else -> replaced++
            }
        }
        val removed = basePackage.paths().count { targetPackage.entry(it) == null }
        return PackagePatchDeltaStats(
            addedEntries = added,
            removedEntries = removed,
            keptEntries = kept,
            replacedEntries = replaced,
            deltaBytes = delta.size,
            targetPackageBytes = target.size,
        )
    }

    /** True when [bytes] is a package delta. */
    public fun isDelta(bytes: ByteArray): Boolean =
        try {
            BinaryEnvelope.unwrap(MAGIC, VERSION, bytes)
            true
        } catch (e: BinaryFormatException) {
            false
        }

    internal fun maxDeltaSavings(
        base: ByteArray,
        target: ByteArray,
    ): Int = max(0, target.size - encode(base, target).size)

    internal fun minEntrySize(pack: AssetPackage): Int = pack.entries.minOfOrNull { it.originalSize } ?: 0

    internal fun clampEntryCount(count: Int): Int = min(count, Int.MAX_VALUE)
}

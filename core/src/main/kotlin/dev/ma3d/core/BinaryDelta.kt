package dev.ma3d.core

// Binary delta patches: encode the difference between two byte blobs as
// copy/insert operations found by rolling-hash block matching (the bsdiff
// idea, simplified and deterministic).
//
// Uses in Ma3d: save-game incremental backups, replay/state snapshot
// deltas for rollback resync, asset hot-reload patches and dedicated
// server world-state catch-up. The format is self-verifying: source and
// target CRC-32s are embedded, so applying a patch to the wrong base
// fails loudly instead of corrupting state.
//
// Like DesyncForensics, this is a stable byte-level contract: the future
// Rust core must produce patches that this decoder accepts and vice
// versa. Golden vectors in the tests pin the format.

/** One patch operation. */
public sealed interface DeltaOp {
    /** Copy [length] bytes from the source at [sourceOffset]. */
    public data class Copy(
        public val sourceOffset: Int,
        public val length: Int,
    ) : DeltaOp

    /** Insert literal [bytes]. */
    public class Insert(
        public val bytes: ByteArray,
    ) : DeltaOp {
        override fun equals(other: Any?): Boolean = other is Insert && bytes.contentEquals(other.bytes)

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Insert(${bytes.size} bytes)"
    }
}

/** A decoded patch: operations plus integrity metadata. */
public class BinaryPatch internal constructor(
    public val sourceSize: Int,
    public val targetSize: Int,
    public val sourceCrc: Int,
    public val targetCrc: Int,
    public val ops: List<DeltaOp>,
) {
    public val copiedBytes: Int get() = ops.filterIsInstance<DeltaOp.Copy>().sumOf { it.length }
    public val insertedBytes: Int get() = ops.filterIsInstance<DeltaOp.Insert>().sumOf { it.bytes.size }

    /** Fraction of the target recovered by copying (1.0 = identical). */
    public val copyRatio: Double
        get() = if (targetSize == 0) 1.0 else copiedBytes.toDouble() / targetSize
}

public object BinaryDelta {
    private const val MAGIC: Int = 0x4D334450 // "M3DP"
    private const val VERSION: Int = 1
    private const val OP_COPY: Int = 0
    private const val OP_INSERT: Int = 1

    /** Minimum match worth a copy op; shorter runs become inserts. */
    public const val MIN_MATCH: Int = 16

    private const val BLOCK: Int = 16
    private const val HASH_BASE: Long = 1099511628211L

    /**
     * Computes a patch transforming [source] into [target]. Matching uses
     * an index of source blocks keyed by a polynomial rolling hash;
     * candidate matches are verified byte-for-byte and extended in both
     * directions. Deterministic: ties resolve to the lowest source offset.
     */
    public fun diff(
        source: ByteArray,
        target: ByteArray,
    ): BinaryPatch {
        val index = HashMap<Long, MutableList<Int>>()
        if (source.size >= BLOCK) {
            var hash = blockHash(source, 0)
            index.getOrPut(hash) { mutableListOf() }.add(0)
            val highPower = powBase(BLOCK - 1)
            for (offset in 1..source.size - BLOCK) {
                hash = roll(hash, source[offset - 1], source[offset + BLOCK - 1], highPower)
                index.getOrPut(hash) { mutableListOf() }.add(offset)
            }
        }
        val ops = mutableListOf<DeltaOp>()
        var pos = 0
        var pendingInsertStart = 0

        fun flushInsert(until: Int) {
            if (until > pendingInsertStart) {
                ops.add(DeltaOp.Insert(target.copyOfRange(pendingInsertStart, until)))
            }
        }
        while (pos < target.size) {
            val match =
                if (pos + BLOCK <= target.size) {
                    findMatch(source, target, pos, index)
                } else {
                    null
                }
            if (match == null) {
                pos++
                continue
            }
            val (sourceOffset, length) = match
            flushInsert(pos)
            ops.add(DeltaOp.Copy(sourceOffset, length))
            pos += length
            pendingInsertStart = pos
        }
        flushInsert(target.size)
        return BinaryPatch(
            sourceSize = source.size,
            targetSize = target.size,
            sourceCrc = Checksums.crc32(source),
            targetCrc = Checksums.crc32(target),
            ops = mergeAdjacentCopies(ops),
        )
    }

    private fun mergeAdjacentCopies(ops: List<DeltaOp>): List<DeltaOp> {
        val merged = mutableListOf<DeltaOp>()
        for (op in ops) {
            val last = merged.lastOrNull()
            if (op is DeltaOp.Copy &&
                last is DeltaOp.Copy &&
                last.sourceOffset + last.length == op.sourceOffset
            ) {
                merged[merged.size - 1] = DeltaOp.Copy(last.sourceOffset, last.length + op.length)
            } else {
                merged.add(op)
            }
        }
        return merged
    }

    private fun powBase(exponent: Int): Long {
        var result = 1L
        repeat(exponent) { result *= HASH_BASE }
        return result
    }

    private fun blockHash(
        data: ByteArray,
        offset: Int,
    ): Long {
        var hash = 0L
        for (i in 0 until BLOCK) {
            hash = hash * HASH_BASE + (data[offset + i].toLong() and 0xFF) + 1
        }
        return hash
    }

    private fun roll(
        hash: Long,
        outByte: Byte,
        inByte: Byte,
        highPower: Long,
    ): Long {
        val removed = ((outByte.toLong() and 0xFF) + 1) * highPower
        return (hash - removed) * HASH_BASE + (inByte.toLong() and 0xFF) + 1
    }

    /** Longest verified match at [targetPos], or null below [MIN_MATCH]. */
    private fun findMatch(
        source: ByteArray,
        target: ByteArray,
        targetPos: Int,
        index: Map<Long, List<Int>>,
    ): Pair<Int, Int>? {
        val candidates = index[blockHash(target, targetPos)] ?: return null
        var bestOffset = -1
        var bestLength = 0
        // Cap candidate checks for pathological inputs (e.g. all zeros);
        // lowest offsets are checked first, keeping results deterministic.
        var checked = 0
        for (candidate in candidates) {
            if (++checked > 64) break
            var length = 0
            while (candidate + length < source.size &&
                targetPos + length < target.size &&
                source[candidate + length] == target[targetPos + length]
            ) {
                length++
            }
            if (length > bestLength) {
                bestLength = length
                bestOffset = candidate
            }
        }
        return if (bestLength >= MIN_MATCH) bestOffset to bestLength else null
    }

    /**
     * Applies [patch] to [source]. Verifies source size/CRC before and
     * target CRC after; throws IllegalArgumentException on any mismatch.
     */
    public fun apply(
        source: ByteArray,
        patch: BinaryPatch,
    ): ByteArray {
        require(source.size == patch.sourceSize) {
            "source size ${source.size} != patch base ${patch.sourceSize}"
        }
        require(Checksums.crc32(source) == patch.sourceCrc) { "source CRC mismatch: wrong base blob" }
        val out = ByteArray(patch.targetSize)
        var pos = 0
        for (op in patch.ops) {
            when (op) {
                is DeltaOp.Copy -> {
                    require(op.sourceOffset >= 0 && op.sourceOffset + op.length <= source.size) {
                        "copy op out of source bounds"
                    }
                    require(pos + op.length <= out.size) { "patch overruns target" }
                    source.copyInto(out, pos, op.sourceOffset, op.sourceOffset + op.length)
                    pos += op.length
                }
                is DeltaOp.Insert -> {
                    require(pos + op.bytes.size <= out.size) { "patch overruns target" }
                    op.bytes.copyInto(out, pos)
                    pos += op.bytes.size
                }
            }
        }
        require(pos == out.size) { "patch produced $pos of ${out.size} bytes" }
        require(Checksums.crc32(out) == patch.targetCrc) { "target CRC mismatch: corrupt patch" }
        return out
    }

    /** Serialises a patch: header, varint ops, CRC trailer. */
    public fun encode(patch: BinaryPatch): ByteArray {
        val out = mutableListOf<Byte>()

        fun putInt(value: Int) {
            for (shift in 24 downTo 0 step 8) out.add((value ushr shift).toByte())
        }

        fun putVarint(value: Long) {
            var remaining = value
            while (true) {
                val bits = (remaining and 0x7F).toInt()
                remaining = remaining ushr 7
                if (remaining == 0L) {
                    out.add(bits.toByte())
                    break
                }
                out.add((bits or 0x80).toByte())
            }
        }
        putInt(MAGIC)
        out.add(VERSION.toByte())
        putVarint(patch.sourceSize.toLong())
        putVarint(patch.targetSize.toLong())
        putInt(patch.sourceCrc)
        putInt(patch.targetCrc)
        putVarint(patch.ops.size.toLong())
        var lastCopyEnd = 0
        for (op in patch.ops) {
            when (op) {
                is DeltaOp.Copy -> {
                    out.add(OP_COPY.toByte())
                    // Zigzag delta from the previous copy end: sequential
                    // copies (the common case) encode in one byte.
                    val delta = op.sourceOffset - lastCopyEnd
                    putVarint(((delta shl 1) xor (delta shr 31)).toLong() and 0xFFFFFFFFL)
                    putVarint(op.length.toLong())
                    lastCopyEnd = op.sourceOffset + op.length
                }
                is DeltaOp.Insert -> {
                    out.add(OP_INSERT.toByte())
                    putVarint(op.bytes.size.toLong())
                    for (byte in op.bytes) out.add(byte)
                }
            }
        }
        val body = out.toByteArray()
        val crc = Checksums.crc32(body)
        val result = ByteArray(body.size + 4)
        body.copyInto(result)
        for (i in 0 until 4) {
            result[body.size + i] = (crc ushr (24 - 8 * i)).toByte()
        }
        return result
    }

    public fun decode(bytes: ByteArray): BinaryPatch {
        require(bytes.size >= 4 + 1 + 4) { "patch payload too short" }
        val body = bytes.copyOf(bytes.size - 4)
        var storedCrc = 0
        for (i in 0 until 4) {
            storedCrc = (storedCrc shl 8) or (bytes[bytes.size - 4 + i].toInt() and 0xFF)
        }
        require(Checksums.crc32(body) == storedCrc) { "patch CRC mismatch" }
        var pos = 0

        fun getInt(): Int {
            require(pos + 4 <= body.size) { "truncated patch" }
            var value = 0
            repeat(4) { value = (value shl 8) or (body[pos++].toInt() and 0xFF) }
            return value
        }

        fun getVarint(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                require(pos < body.size) { "truncated varint" }
                val byte = body[pos++].toInt() and 0xFF
                value = value or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) break
                shift += 7
                require(shift < 64) { "varint too long" }
            }
            return value
        }
        require(getInt() == MAGIC) { "bad patch magic" }
        require(body[pos++].toInt() == VERSION) { "unsupported patch version" }
        val sourceSize = getVarint()
        val targetSize = getVarint()
        require(sourceSize in 0..Int.MAX_VALUE && targetSize in 0..Int.MAX_VALUE) { "implausible sizes" }
        val sourceCrc = getInt()
        val targetCrc = getInt()
        val opCount = getVarint()
        require(opCount in 0..10_000_000) { "implausible op count" }
        val ops = mutableListOf<DeltaOp>()
        var lastCopyEnd = 0
        repeat(opCount.toInt()) {
            require(pos < body.size) { "truncated op" }
            when (body[pos++].toInt()) {
                OP_COPY -> {
                    val zigzag = getVarint().toInt()
                    val delta = (zigzag ushr 1) xor -(zigzag and 1)
                    val offset = lastCopyEnd + delta
                    val length = getVarint()
                    require(offset >= 0 && length in 0..Int.MAX_VALUE) { "invalid copy op" }
                    ops.add(DeltaOp.Copy(offset, length.toInt()))
                    lastCopyEnd = offset + length.toInt()
                }
                OP_INSERT -> {
                    val length = getVarint()
                    require(length in 0..Int.MAX_VALUE && pos + length <= body.size) { "invalid insert op" }
                    ops.add(DeltaOp.Insert(body.copyOfRange(pos, pos + length.toInt())))
                    pos += length.toInt()
                }
                else -> throw IllegalArgumentException("unknown patch op")
            }
        }
        require(pos == body.size) { "trailing bytes in patch payload" }
        return BinaryPatch(sourceSize.toInt(), targetSize.toInt(), sourceCrc, targetCrc, ops)
    }

    /** Convenience: diff + encode in one call. */
    public fun diffEncoded(
        source: ByteArray,
        target: ByteArray,
    ): ByteArray = encode(diff(source, target))

    /** Convenience: decode + apply in one call. */
    public fun applyEncoded(
        source: ByteArray,
        encoded: ByteArray,
    ): ByteArray = apply(source, decode(encoded))
}

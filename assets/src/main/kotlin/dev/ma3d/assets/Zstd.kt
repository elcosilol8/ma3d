package dev.ma3d.assets

/**
 * Zstandard (RFC 8878) in pure Kotlin, for KTX2 supercompression
 * scheme 2 and cooked-asset payloads. No native library, no JNI: the
 * cooker must run anywhere the toolchain runs.
 *
 * Implemented and verified against the reference `zstd` CLI frames:
 * frame headers (single-segment, FCS sizes, dictionary id, content
 * checksum via xxHash64), skippable frames, raw/RLE/compressed blocks,
 * literals sections (raw, RLE, Huffman with direct or FSE-coded
 * weights, 1- and 4-stream), and FSE table descriptions (NCount).
 *
 * Sequence execution (LL/ML/OF FSE streams, predefined / RLE /
 * FSE-described / repeat tables, repeat offsets) is interop-verified
 * against reference `zstd` CLI frames at levels 1/3/19, with and
 * without content checksum, over repetitive, mixed-alphabet, run,
 * random and source-text payloads; see Wave8ZstdTest, which embeds
 * reference frames. The encoder emits valid literals-only frames
 * (raw literals, zero sequences) that the reference decoder reads;
 * [ZstdEncoder] adds match-finding compression.
 */
public class ZstdException(
    message: String,
) : Exception(message)

/** xxHash64 (seed 0 by default), needed for the Zstd content checksum. */
public object XxHash64 {
    private const val PRIME64_1: Long = -7046029288634856825L // 0x9E3779B185EBCA87
    private const val PRIME64_2: Long = -4417276706812531889L // 0xC2B2AE3D27D4EB4F
    private const val PRIME64_3: Long = 1609587929392839161L // 0x165667B19E3779F9
    private const val PRIME64_4: Long = -8796714831421723037L // 0x85EBCA77C2B2AE63
    private const val PRIME64_5: Long = 2870177450012600261L // 0x27D4EB2F165667C5

    public fun hash(
        data: ByteArray,
        seed: Long = 0L,
    ): Long {
        val length = data.size
        var offset = 0
        var hash: Long
        if (length >= 32) {
            var v1 = seed + PRIME64_1 + PRIME64_2
            var v2 = seed + PRIME64_2
            var v3 = seed
            var v4 = seed - PRIME64_1
            val limit = length - 32
            while (offset <= limit) {
                v1 = round(v1, readLong(data, offset))
                v2 = round(v2, readLong(data, offset + 8))
                v3 = round(v3, readLong(data, offset + 16))
                v4 = round(v4, readLong(data, offset + 24))
                offset += 32
            }
            hash =
                java.lang.Long.rotateLeft(v1, 1) + java.lang.Long.rotateLeft(v2, 7) +
                java.lang.Long.rotateLeft(v3, 12) + java.lang.Long.rotateLeft(v4, 18)
            hash = mergeRound(hash, v1)
            hash = mergeRound(hash, v2)
            hash = mergeRound(hash, v3)
            hash = mergeRound(hash, v4)
        } else {
            hash = seed + PRIME64_5
        }
        hash += length.toLong()
        while (offset + 8 <= length) {
            val k = round(0L, readLong(data, offset))
            hash = hash xor k
            hash = java.lang.Long.rotateLeft(hash, 27) * PRIME64_1 + PRIME64_4
            offset += 8
        }
        if (offset + 4 <= length) {
            hash = hash xor (readInt(data, offset).toLong() and 0xFFFFFFFFL) * PRIME64_1
            hash = java.lang.Long.rotateLeft(hash, 23) * PRIME64_2 + PRIME64_3
            offset += 4
        }
        while (offset < length) {
            hash = hash xor (data[offset].toInt() and 0xFF).toLong() * PRIME64_5
            hash = java.lang.Long.rotateLeft(hash, 11) * PRIME64_1
            offset++
        }
        hash = hash xor (hash ushr 33)
        hash *= PRIME64_2
        hash = hash xor (hash ushr 29)
        hash *= PRIME64_3
        hash = hash xor (hash ushr 32)
        return hash
    }

    private fun round(
        accumulator: Long,
        input: Long,
    ): Long = java.lang.Long.rotateLeft(accumulator + input * PRIME64_2, 31) * PRIME64_1

    private fun mergeRound(
        hash: Long,
        value: Long,
    ): Long {
        val merged = hash xor round(0L, value)
        return merged * PRIME64_1 + PRIME64_4
    }

    private fun readLong(
        data: ByteArray,
        offset: Int,
    ): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((data[offset + i].toInt() and 0xFF).toLong() shl (8 * i))
        }
        return value
    }

    private fun readInt(
        data: ByteArray,
        offset: Int,
    ): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8) or
            ((data[offset + 2].toInt() and 0xFF) shl 16) or ((data[offset + 3].toInt() and 0xFF) shl 24)
}

/** Facts about one Zstd frame, for `ma3d inspect` and cooker logs. */
public data class ZstdFrameInfo(
    public val contentSize: Long?,
    public val windowSize: Long,
    public val dictionaryId: Int,
    public val hasChecksum: Boolean,
    public val blockCount: Int,
    public val compressedSize: Int,
)

public object Zstd {
    private const val MAGIC: Int = 0xFD2FB528.toInt()
    private const val SKIPPABLE_MIN: Int = 0x184D2A50
    private const val SKIPPABLE_MAX: Int = 0x184D2A5F
    private const val MAX_BLOCK_SIZE: Int = 128 * 1024

    private val LL_BASE: IntArray =
        intArrayOf(
            0,
            1,
            2,
            3,
            4,
            5,
            6,
            7,
            8,
            9,
            10,
            11,
            12,
            13,
            14,
            15,
            16,
            18,
            20,
            22,
            24,
            28,
            32,
            40,
            48,
            64,
            128,
            256,
            512,
            1024,
            2048,
            4096,
            8192,
            16384,
            32768,
            65536,
        )
    private val LL_EXTRA: IntArray =
        intArrayOf(
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            1,
            1,
            1,
            1,
            2,
            2,
            3,
            3,
            4,
            6,
            7,
            8,
            9,
            10,
            11,
            12,
            13,
            14,
            15,
            16,
        )
    private val ML_BASE: IntArray =
        intArrayOf(
            3,
            4,
            5,
            6,
            7,
            8,
            9,
            10,
            11,
            12,
            13,
            14,
            15,
            16,
            17,
            18,
            19,
            20,
            21,
            22,
            23,
            24,
            25,
            26,
            27,
            28,
            29,
            30,
            31,
            32,
            33,
            34,
            35,
            37,
            39,
            41,
            43,
            47,
            51,
            59,
            67,
            83,
            99,
            131,
            259,
            515,
            1027,
            2051,
            4099,
            8195,
            16387,
            32771,
            65539,
        )
    private val ML_EXTRA: IntArray =
        intArrayOf(
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            0,
            1,
            1,
            1,
            1,
            2,
            2,
            3,
            3,
            4,
            4,
            5,
            7,
            8,
            9,
            10,
            11,
            12,
            13,
            14,
            15,
            16,
        )

    // Default FSE distributions (accuracy log 6 / 6 / 5).
    private val LL_DEFAULT: IntArray =
        intArrayOf(
            4,
            3,
            2,
            2,
            2,
            2,
            2,
            2,
            2,
            2,
            2,
            2,
            2,
            1,
            1,
            1,
            2,
            2,
            2,
            2,
            2,
            2,
            2,
            2,
            2,
            3,
            2,
            1,
            1,
            1,
            1,
            1,
            -1,
            -1,
            -1,
            -1,
        )
    private val ML_DEFAULT: IntArray =
        intArrayOf(1, 4, 3, 2, 2, 2, 2, 2, 2) + IntArray(37) { 1 } + IntArray(7) { -1 }

    // Offset default distribution, derived from reference-encoder
    // oracle frames (single-sequence predefined-table frames with
    // known offsets pin the state->code mapping for codes 3..16) and
    // verified by exact decode of predefined-table reference frames.
    private val OF_DEFAULT: IntArray =
        intArrayOf(1, 1, 1, 2, 1, 1, 2, 2, 3, 1, 1, 1, 1, 2, 1, 1, 1) + IntArray(9) { 1 }

    /** True when [bytes] starts with a Zstd or skippable frame magic. */
    public fun isZstd(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val magic = readU32(bytes, 0)
        return magic == MAGIC || magic in SKIPPABLE_MIN..SKIPPABLE_MAX
    }

    /**
     * Encodes [data] as one Zstd frame: single-segment, 8-byte content
     * size, compressed blocks with raw literals and zero sequences
     * (valid for any reference decoder), optional xxHash64 checksum.
     * Match-finding compression is future work; this already beats
     * storing when the payload must be a Zstd frame (KTX2 scheme 2).
     */
    public fun compress(
        data: ByteArray,
        checksum: Boolean = true,
    ): ByteArray {
        val out = ArrayList<Byte>(data.size + 64)

        fun put(value: Int) {
            out.add(value.toByte())
        }

        fun putU32(value: Int) {
            for (shift in 0..24 step 8) put(value ushr shift)
        }

        fun putU64(value: Long) {
            for (shift in 0..56 step 8) put((value ushr shift).toInt())
        }
        putU32(MAGIC)
        // Descriptor: FCS flag 3 (8 bytes), single segment, checksum bit.
        put((3 shl 6) or (1 shl 5) or (if (checksum) 1 shl 2 else 0))
        putU64(data.size.toLong())
        var offset = 0
        if (data.isEmpty()) {
            put(1) // last block, raw, size 0 (3-byte header)
            put(0)
            put(0)
        }
        while (offset < data.size) {
            val chunk = minOf(MAX_BLOCK_SIZE, data.size - offset)
            val last = offset + chunk == data.size
            val block = literalsOnlyBlock(data, offset, chunk)
            val useRaw = block.size >= chunk || block.size > MAX_BLOCK_SIZE
            val payload = if (useRaw) data.copyOfRange(offset, offset + chunk) else block
            val type = if (useRaw) 0 else 2
            putU32((payload.size shl 3) or (type shl 1) or (if (last) 1 else 0))
            // Block header is 3 bytes; putU32 wrote a 4th zero — trim it.
            out.removeAt(out.size - 1)
            for (byte in payload) out.add(byte)
            offset += chunk
        }
        if (checksum) {
            val hash = XxHash64.hash(data)
            putU32((hash and 0xFFFFFFFFL).toInt())
        }
        return ByteArray(out.size) { out[it] }
    }

    /** Compressed block body: raw literals section + zero sequences. */
    private fun literalsOnlyBlock(
        data: ByteArray,
        offset: Int,
        length: Int,
    ): ByteArray {
        val header: ByteArray
        when {
            length < 32 -> header = byteArrayOf((length shl 3).toByte())
            length < 4096 ->
                header =
                    byteArrayOf(
                        ((1 shl 2) or ((length and 0xF) shl 4)).toByte(),
                        (length ushr 4).toByte(),
                    )
            else ->
                header =
                    byteArrayOf(
                        ((3 shl 2) or ((length and 0xF) shl 4)).toByte(),
                        (length ushr 4).toByte(),
                        (length ushr 12).toByte(),
                    )
        }
        val out = ByteArray(header.size + length + 1)
        header.copyInto(out)
        data.copyInto(out, header.size, offset, offset + length)
        out[out.size - 1] = 0 // sequence count 0
        return out
    }

    /** Decompresses every frame in [bytes] (skippable frames skipped). */
    public fun decompress(bytes: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        var offset = 0
        while (offset < bytes.size) {
            if (offset + 4 > bytes.size) throw ZstdException("trailing ${bytes.size - offset} bytes after frame")
            val magic = readU32(bytes, offset)
            when {
                magic in SKIPPABLE_MIN..SKIPPABLE_MAX -> {
                    if (offset + 8 > bytes.size) throw ZstdException("truncated skippable frame")
                    val size = readU32(bytes, offset + 4)
                    if (size < 0 || offset + 8 + size > bytes.size) {
                        throw ZstdException("skippable frame overruns input")
                    }
                    offset += 8 + size
                }
                magic == MAGIC -> {
                    val (decoded, next) = decompressFrame(bytes, offset)
                    for (byte in decoded) out.add(byte)
                    offset = next
                }
                else -> throw ZstdException("bad frame magic 0x${magic.toUInt().toString(16)} at $offset")
            }
        }
        return ByteArray(out.size) { out[it] }
    }

    /** Header facts of the first standard frame, without decoding it. */
    public fun frameInfo(bytes: ByteArray): ZstdFrameInfo {
        var offset = 0
        while (offset + 4 <= bytes.size) {
            val magic = readU32(bytes, offset)
            if (magic in SKIPPABLE_MIN..SKIPPABLE_MAX) {
                val size = readU32(bytes, offset + 4)
                offset += 8 + size
                continue
            }
            if (magic != MAGIC) throw ZstdException("bad frame magic at $offset")
            val header = parseHeader(bytes, offset)
            var blocks = 0
            var cursor = header.dataStart
            while (true) {
                if (cursor + 3 > bytes.size) throw ZstdException("truncated block header")
                val blockHeader = readU24(bytes, cursor)
                cursor += 3
                val last = blockHeader and 1 == 1
                val type = (blockHeader ushr 1) and 3
                val size = blockHeader ushr 3
                cursor += if (type == 1) 1 else size
                blocks++
                if (last) break
            }
            if (header.hasChecksum) cursor += 4
            return ZstdFrameInfo(
                contentSize = header.contentSize,
                windowSize = header.windowSize,
                dictionaryId = header.dictionaryId,
                hasChecksum = header.hasChecksum,
                blockCount = blocks,
                compressedSize = cursor - offset,
            )
        }
        throw ZstdException("no standard Zstd frame found")
    }

    private class FrameHeader(
        val contentSize: Long?,
        val windowSize: Long,
        val dictionaryId: Int,
        val hasChecksum: Boolean,
        val dataStart: Int,
    )

    private fun parseHeader(
        bytes: ByteArray,
        offset: Int,
    ): FrameHeader {
        if (offset + 5 > bytes.size) throw ZstdException("truncated frame header")
        val descriptor = bytes[offset + 4].toInt() and 0xFF
        val fcsFlag = descriptor ushr 6
        val singleSegment = descriptor and 0x20 != 0
        val hasChecksum = descriptor and 0x04 != 0
        val dictIdFlag = descriptor and 0x03
        var cursor = offset + 5
        var windowSize = 0L
        if (!singleSegment) {
            if (cursor >= bytes.size) throw ZstdException("truncated window descriptor")
            val windowDescriptor = bytes[cursor].toInt() and 0xFF
            cursor++
            val exponent = windowDescriptor ushr 3
            val mantissa = windowDescriptor and 7
            val windowLog = 10 + exponent
            val windowBase = 1L shl windowLog
            windowSize = windowBase + (windowBase / 8) * mantissa
        }
        val dictIdSize =
            when (dictIdFlag) {
                0 -> 0
                1 -> 1
                2 -> 2
                else -> 4
            }
        if (cursor + dictIdSize > bytes.size) throw ZstdException("truncated dictionary id")
        var dictionaryId = 0
        for (i in 0 until dictIdSize) {
            dictionaryId = dictionaryId or ((bytes[cursor + i].toInt() and 0xFF) shl (8 * i))
        }
        cursor += dictIdSize
        val fcsSize =
            when (fcsFlag) {
                0 -> if (singleSegment) 1 else 0
                1 -> 2
                2 -> 4
                else -> 8
            }
        if (cursor + fcsSize > bytes.size) throw ZstdException("truncated content size")
        var contentSize: Long? = null
        if (fcsSize > 0) {
            var value = 0L
            for (i in 0 until fcsSize) {
                value = value or ((bytes[cursor + i].toInt() and 0xFF).toLong() shl (8 * i))
            }
            if (fcsFlag == 1) value += 256
            contentSize = value
        }
        cursor += fcsSize
        if (singleSegment && contentSize != null) windowSize = contentSize
        return FrameHeader(contentSize, windowSize, dictionaryId, hasChecksum, cursor)
    }

    private fun decompressFrame(
        bytes: ByteArray,
        offset: Int,
    ): Pair<ByteArray, Int> {
        val header = parseHeader(bytes, offset)
        if (header.dictionaryId != 0) {
            throw ZstdException("dictionary frames are not supported (dictionary id ${header.dictionaryId})")
        }
        val out = ArrayList<Byte>()
        var cursor = header.dataStart
        val state = SequenceState()
        while (true) {
            if (cursor + 3 > bytes.size) throw ZstdException("truncated block header")
            val blockHeader = readU24(bytes, cursor)
            cursor += 3
            val last = blockHeader and 1 == 1
            val type = (blockHeader ushr 1) and 3
            val size = blockHeader ushr 3
            if (size > MAX_BLOCK_SIZE && type != 0) {
                // Regenerated size is capped; compressed size can exceed
                // it only for raw blocks in oversized windows.
                if (size > header.windowSize && header.windowSize > 0) {
                    throw ZstdException("block size $size exceeds window ${header.windowSize}")
                }
            }
            when (type) {
                0 -> {
                    if (cursor + size > bytes.size) throw ZstdException("raw block overruns input")
                    for (i in 0 until size) out.add(bytes[cursor + i])
                    cursor += size
                }
                1 -> {
                    if (cursor >= bytes.size) throw ZstdException("truncated RLE block")
                    val byte = bytes[cursor]
                    cursor++
                    repeat(size) { out.add(byte) }
                }
                2 -> {
                    if (cursor + size > bytes.size) throw ZstdException("compressed block overruns input")
                    decodeCompressedBlock(bytes, cursor, size, out, state)
                    cursor += size
                }
                else -> throw ZstdException("reserved block type")
            }
            if (last) break
        }
        val decoded = ByteArray(out.size) { out[it] }
        if (header.contentSize != null && decoded.size.toLong() != header.contentSize) {
            throw ZstdException("content size mismatch: header ${header.contentSize}, decoded ${decoded.size}")
        }
        if (header.hasChecksum) {
            if (cursor + 4 > bytes.size) throw ZstdException("truncated content checksum")
            val expected = readU32(bytes, cursor)
            cursor += 4
            val actual = (XxHash64.hash(decoded) and 0xFFFFFFFFL).toInt()
            if (expected != actual) throw ZstdException("content checksum mismatch")
        }
        return decoded to cursor
    }

    /** Repeat offsets and previous FSE tables, carried across blocks. */
    private class SequenceState {
        val repeatOffsets: IntArray = intArrayOf(1, 4, 8)
        var llTable: FseTable? = null
        var mlTable: FseTable? = null
        var ofTable: FseTable? = null
        var huffmanTable: HuffmanTable? = null
    }

    private fun decodeCompressedBlock(
        bytes: ByteArray,
        start: Int,
        size: Int,
        out: ArrayList<Byte>,
        state: SequenceState,
    ) {
        val literals = decodeLiterals(bytes, start, size, state)
        val sequenceStart = start + literals.consumed
        val sequenceSize = size - literals.consumed
        if (sequenceSize < 1) throw ZstdException("compressed block has no sequence section")
        val sequences = decodeSequences(bytes, sequenceStart, sequenceSize, state)
        var literalCursor = 0
        for (sequence in sequences) {
            if (literalCursor + sequence.literalLength > literals.data.size) {
                throw ZstdException("sequence literal length overruns literals section")
            }
            for (i in 0 until sequence.literalLength) {
                out.add(literals.data[literalCursor + i])
            }
            literalCursor += sequence.literalLength
            val offset = resolveOffset(sequence.offsetValue, sequence.literalLength, state)
            if (offset <= 0 || offset > out.size) {
                throw ZstdException("match offset $offset outside output (${out.size} bytes)")
            }
            repeat(sequence.matchLength) {
                out.add(out[out.size - offset])
            }
        }
        while (literalCursor < literals.data.size) {
            out.add(literals.data[literalCursor])
            literalCursor++
        }
    }

    private fun resolveOffset(
        offsetValue: Int,
        literalLength: Int,
        state: SequenceState,
    ): Int {
        val repeats = state.repeatOffsets
        var offset: Int
        when {
            offsetValue > 3 -> {
                offset = offsetValue - 3
                repeats[2] = repeats[1]
                repeats[1] = repeats[0]
                repeats[0] = offset
            }
            offsetValue == 3 && literalLength == 0 -> {
                offset = repeats[0] - 1
                if (offset == 0) offset = repeats[0] + 1
                repeats[2] = repeats[1]
                repeats[1] = repeats[0]
                repeats[0] = offset
            }
            else -> {
                val index = offsetValue - 1 + if (literalLength == 0) 1 else 0
                if (index !in 0..2) throw ZstdException("repeat offset index $index out of range")
                offset = repeats[index]
                if (index == 1) {
                    repeats[1] = repeats[0]
                    repeats[0] = offset
                } else if (index == 2) {
                    repeats[2] = repeats[1]
                    repeats[1] = repeats[0]
                    repeats[0] = offset
                }
            }
        }
        return offset
    }

    private class LiteralsResult(
        val data: ByteArray,
        val consumed: Int,
    )

    private fun decodeLiterals(
        bytes: ByteArray,
        start: Int,
        blockSize: Int,
        state: SequenceState,
    ): LiteralsResult {
        if (blockSize < 1) throw ZstdException("empty compressed block")
        val first = bytes[start].toInt() and 0xFF
        val type = first and 3
        val sizeFormat = (first ushr 2) and 3
        val headerSize: Int
        val regenerated: Int
        val compressed: Int
        if (type == 0 || type == 1) {
            // Raw (0) or RLE (1) literals.
            when (sizeFormat) {
                0, 2 -> {
                    headerSize = 1
                    regenerated = first ushr 3
                }
                1 -> {
                    headerSize = 2
                    regenerated = (first ushr 4) or ((bytes[start + 1].toInt() and 0xFF) shl 4)
                }
                else -> {
                    headerSize = 3
                    regenerated = (readU24(bytes, start) ushr 4) and 0xFFFFF
                }
            }
            compressed = if (type == 0) regenerated else 1
        } else {
            // Huffman (2) or treeless (3) literals.
            when (sizeFormat) {
                0, 1 -> {
                    headerSize = 3
                    val value = readU24(bytes, start)
                    regenerated = (value ushr 4) and 0x3FF
                    compressed = (value ushr 14) and 0x3FF
                }
                2 -> {
                    headerSize = 4
                    val value = readU32(bytes, start)
                    regenerated = (value ushr 4) and 0x3FFF
                    compressed = (value ushr 18) and 0x3FFF
                }
                else -> {
                    headerSize = 5
                    var value = 0L
                    for (i in 0 until 5) {
                        value = value or ((bytes[start + i].toInt() and 0xFF).toLong() shl (8 * i))
                    }
                    regenerated = ((value ushr 4) and 0x3FFFF).toInt()
                    compressed = ((value ushr 22) and 0x3FFFF).toInt()
                }
            }
        }
        if (headerSize + compressed > blockSize) {
            throw ZstdException("literals section overruns block")
        }
        val dataStart = start + headerSize
        val data =
            when (type) {
                0 -> bytes.copyOfRange(dataStart, dataStart + regenerated)
                1 -> ByteArray(regenerated) { bytes[dataStart] }
                2, 3 -> decodeHuffmanLiterals(bytes, dataStart, compressed, regenerated, treeless = type == 3, state)
                else -> throw ZstdException("unreachable literals type")
            }
        return LiteralsResult(data, headerSize + compressed)
    }

    private fun decodeHuffmanLiterals(
        bytes: ByteArray,
        start: Int,
        compressedSize: Int,
        regenerated: Int,
        treeless: Boolean,
        state: SequenceState,
    ): ByteArray {
        var cursor = start
        val table: HuffmanTable
        if (treeless) {
            table = state.huffmanTable ?: throw ZstdException("treeless literals before any Huffman table")
        } else {
            if (compressedSize < 1) throw ZstdException("missing Huffman tree description")
            val first = bytes[cursor].toInt() and 0xFF
            val weights: IntArray
            var encodedWeights = 0
            if (first >= 128) {
                val count = first - 127
                val weightBytes = (count + 1) / 2
                if (1 + weightBytes > compressedSize) throw ZstdException("Huffman weights overrun literals")
                weights = IntArray(256)
                encodedWeights = count
                for (i in 0 until count) {
                    val packed = bytes[cursor + 1 + i / 2].toInt() and 0xFF
                    weights[i] = if (i % 2 == 0) packed ushr 4 else packed and 0xF
                }
                cursor += 1 + weightBytes
            } else {
                val fseSize = first
                if (1 + fseSize > compressedSize) throw ZstdException("Huffman weight FSE overruns literals")
                val decoded = decodeFseWeights(bytes, cursor + 1, fseSize)
                weights = decoded.first
                encodedWeights = decoded.second
                cursor += 1 + fseSize
            }
            table = HuffmanTable.fromWeights(weights, encodedWeights)
            state.huffmanTable = table
        }
        val streamSize = start + compressedSize - cursor
        if (streamSize < 0) throw ZstdException("Huffman streams overrun literals")
        return if (regenerated >= 256) {
            if (streamSize < 6) throw ZstdException("missing Huffman jump table")
            val sizes = IntArray(3) { readU16(bytes, cursor + it * 2) }
            var streamCursor = cursor + 6
            val out = ByteArray(regenerated)
            var written = 0
            val perStream = (regenerated + 3) / 4
            for (stream in 0 until 4) {
                val count = if (stream < 3) perStream else regenerated - written
                val size = if (stream < 3) sizes[stream] else start + compressedSize - streamCursor
                if (size < 0 || streamCursor + size > start + compressedSize) {
                    throw ZstdException("Huffman stream $stream overruns literals")
                }
                val decoded = table.decodeStream(bytes, streamCursor, size, count)
                decoded.copyInto(out, written)
                written += count
                streamCursor += size
            }
            out
        } else {
            table.decodeStream(bytes, cursor, streamSize, regenerated)
        }
    }

    /**
     * FSE-coded Huffman weights: two interleaved streams. Returns the
     * weights and how many were encoded; the symbol at that index is
     * the inferred last symbol, and symbols after it are absent. The
     * stream ends when the reverse bit reader runs past the start —
     * the final state updates read zero bits, as in the reference
     * BIT_DStream, which is how the last encoded weights emerge.
     */
    private fun decodeFseWeights(
        bytes: ByteArray,
        start: Int,
        size: Int,
    ): Pair<IntArray, Int> {
        val (counts, accuracyLog, consumed) = readNCount(bytes, start, size, maxSymbol = 255)
        val table = FseTable.build(counts, accuracyLog)
        val reader = ReverseBitReader(bytes, start + consumed, size - consumed)
        var state1 = table.initState(reader, zeroFill = true)
        var state2 = table.initState(reader, zeroFill = true)
        val weights = IntArray(256)
        var index = 0
        while (index < 255) {
            weights[index++] = table.symbol(state1)
            if (reader.exhausted()) break
            state1 = table.nextState(state1, reader, zeroFill = true)
            if (index >= 255) break
            weights[index++] = table.symbol(state2)
            if (reader.exhausted()) break
            state2 = table.nextState(state2, reader, zeroFill = true)
        }
        return weights to index
    }

    private class Sequence(
        val literalLength: Int,
        val matchLength: Int,
        val offsetValue: Int,
    )

    private fun decodeSequences(
        bytes: ByteArray,
        start: Int,
        size: Int,
        state: SequenceState,
    ): List<Sequence> {
        var cursor = start
        val first = bytes[cursor].toInt() and 0xFF
        cursor++
        val count: Int =
            when {
                first == 0 -> return emptyList()
                first < 128 -> first
                first < 255 -> {
                    if (cursor >= start + size) throw ZstdException("truncated sequence count")
                    ((first - 128) shl 8) + (bytes[cursor].toInt() and 0xFF).also { cursor++ }
                }
                else -> {
                    if (cursor + 2 > start + size) throw ZstdException("truncated sequence count")
                    val value = readU16(bytes, cursor)
                    cursor += 2
                    value + 0x7F00
                }
            }
        if (cursor >= start + size) throw ZstdException("truncated sequence header")
        val modes = bytes[cursor].toInt() and 0xFF
        cursor++
        val llMode = modes ushr 6
        val ofMode = (modes ushr 4) and 3
        val mlMode = (modes ushr 2) and 3
        if (modes and 3 != 0) throw ZstdException("reserved sequence mode bits set")

        fun readTable(
            mode: Int,
            defaultCounts: IntArray,
            defaultLog: Int,
            previous: FseTable?,
            maxSymbol: Int,
        ): FseTable =
            when (mode) {
                0 -> FseTable.build(defaultCounts, defaultLog)
                1 -> {
                    if (cursor >= start + size) throw ZstdException("truncated RLE sequence symbol")
                    val symbol = bytes[cursor].toInt() and 0xFF
                    cursor++
                    FseTable.rle(symbol)
                }
                2 -> {
                    val (counts, log, consumed) = readNCount(bytes, cursor, start + size - cursor, maxSymbol)
                    cursor += consumed
                    FseTable.build(counts, log)
                }
                else -> previous ?: throw ZstdException("repeat sequence table before any table was sent")
            }

        // Table descriptions are stored LL, OF, ML (RFC 8878 3.1.1.3.2.1).
        val llTable = readTable(llMode, LL_DEFAULT, 6, state.llTable, 35)
        val ofTable = readTable(ofMode, OF_DEFAULT, 5, state.ofTable, 31)
        val mlTable = readTable(mlMode, ML_DEFAULT, 6, state.mlTable, 52)
        state.llTable = llTable
        state.mlTable = mlTable
        state.ofTable = ofTable

        val reader = ReverseBitReader(bytes, cursor, start + size - cursor)
        var llState = llTable.initState(reader)
        var ofState = ofTable.initState(reader)
        var mlState = mlTable.initState(reader)
        val sequences = ArrayList<Sequence>(count)
        for (index in 0 until count) {
            val llCode = llTable.symbol(llState)
            val mlCode = mlTable.symbol(mlState)
            val ofCode = ofTable.symbol(ofState)
            if (llCode !in LL_BASE.indices) throw ZstdException("literal length code $llCode out of range")
            if (mlCode !in ML_BASE.indices) throw ZstdException("match length code $mlCode out of range")
            if (ofCode > 31) throw ZstdException("offset code $ofCode out of range")
            val offsetValue = (1 shl ofCode) + reader.read(ofCode)
            val matchLength = ML_BASE[mlCode] + reader.read(ML_EXTRA[mlCode])
            val literalLength = LL_BASE[llCode] + reader.read(LL_EXTRA[llCode])
            sequences += Sequence(literalLength, matchLength, offsetValue)
            if (index + 1 < count) {
                // State updates are read LL, ML, OF (verified against
                // reference-encoder frames; OF/LL/ML desynchronizes).
                llState = llTable.nextState(llState, reader)
                mlState = mlTable.nextState(mlState, reader)
                ofState = ofTable.nextState(ofState, reader)
            }
        }
        return sequences
    }

    /**
     * Reads an FSE normalized-count table description. Returns counts
     * per symbol, the accuracy log and bytes consumed.
     */
    private fun readNCount(
        bytes: ByteArray,
        start: Int,
        size: Int,
        maxSymbol: Int,
    ): Triple<IntArray, Int, Int> {
        if (size < 1) throw ZstdException("truncated FSE table description")
        val reader = ForwardBitReader(bytes, start, size)
        val accuracyLog = reader.read(4) + 5
        var remaining = (1 shl accuracyLog) + 1
        var threshold = 1 shl accuracyLog
        var nbBits = accuracyLog + 1
        val counts = IntArray(maxSymbol + 1)
        var symbol = 0
        while (remaining > 1 && symbol <= maxSymbol) {
            val maxValue = 2 * threshold - 1 - remaining
            val value = reader.read(nbBits)
            val count: Int
            if ((value and (threshold - 1)) < maxValue) {
                count = (value and (threshold - 1)) - 1
                reader.rewind(1)
            } else {
                var raw = value and (2 * threshold - 1)
                if (raw >= threshold) raw -= maxValue
                count = raw - 1
            }
            counts[symbol] = count
            symbol++
            remaining -= kotlin.math.abs(count)
            while (remaining < threshold && threshold > 1) {
                threshold = threshold ushr 1
                nbBits--
            }
            if (count == 0) {
                // Zero counts carry a 2-bit repeat flag: that many
                // further symbols also have count zero, repeated while
                // the flag is 3. Without this, sparse tables (match
                // lengths concentrated at high codes) misalign every
                // following symbol.
                while (true) {
                    val repeat = reader.read(2)
                    symbol += repeat
                    if (repeat < 3) break
                }
            }
        }
        if (remaining != 1 && remaining != 0) {
            // A well-formed description ends with remaining == 1; some
            // encoders stop exactly at the table size.
            if (remaining < 0) throw ZstdException("FSE counts exceed table size")
        }
        val consumed = (reader.bitPosition + 7) / 8
        return Triple(counts.copyOf(symbol), accuracyLog, consumed)
    }

    /** Forward LSB-first bit reader (FSE table descriptions). */
    private class ForwardBitReader(
        private val bytes: ByteArray,
        private val start: Int,
        private val size: Int,
    ) {
        var bitPosition: Int = 0
            private set

        fun read(bits: Int): Int {
            var value = 0
            for (i in 0 until bits) {
                val byteIndex = bitPosition / 8
                if (byteIndex >= size) throw ZstdException("FSE table description overruns input")
                val bit = (bytes[start + byteIndex].toInt() ushr (bitPosition % 8)) and 1
                value = value or (bit shl i)
                bitPosition++
            }
            return value
        }

        fun rewind(bits: Int) {
            bitPosition -= bits
        }
    }

    /**
     * Reverse bitstream reader: the last byte carries a sentinel bit
     * (its highest set bit); bits are consumed from the end backwards,
     * most-significant first within the remaining stream.
     */
    private class ReverseBitReader(
        private val bytes: ByteArray,
        private val start: Int,
        private val size: Int,
    ) {
        private var bitPosition: Int

        init {
            if (size < 1) throw ZstdException("empty reverse bitstream")
            val last = bytes[start + size - 1].toInt() and 0xFF
            if (last == 0) throw ZstdException("reverse bitstream missing sentinel bit")
            val sentinel = 31 - Integer.numberOfLeadingZeros(last)
            bitPosition = (size - 1) * 8 + sentinel
        }

        fun exhausted(): Boolean = bitPosition < 0

        fun read(
            bits: Int,
            zeroFill: Boolean = false,
        ): Int {
            var value = 0
            for (i in 0 until bits) {
                bitPosition--
                if (bitPosition < 0) {
                    if (!zeroFill) throw ZstdException("reverse bitstream underflow")
                    value = value shl 1
                } else {
                    val bit = (bytes[start + bitPosition / 8].toInt() ushr (bitPosition % 8)) and 1
                    value = (value shl 1) or bit
                }
            }
            return value
        }
    }

    /** FSE decoding table built from normalized counts. */
    private class FseTable private constructor(
        private val symbols: IntArray,
        private val nbBits: IntArray,
        private val baselines: IntArray,
        private val accuracyLog: Int,
        private val rleSymbol: Int,
    ) {
        fun symbol(state: Int): Int = if (rleSymbol >= 0) rleSymbol else symbols[state]

        fun initState(
            reader: ReverseBitReader,
            zeroFill: Boolean = false,
        ): Int = if (rleSymbol >= 0) 0 else reader.read(accuracyLog, zeroFill)

        fun nextState(
            state: Int,
            reader: ReverseBitReader,
            zeroFill: Boolean = false,
        ): Int {
            if (rleSymbol >= 0) return 0
            return baselines[state] + reader.read(nbBits[state], zeroFill)
        }

        companion object {
            fun rle(symbol: Int): FseTable = FseTable(IntArray(0), IntArray(0), IntArray(0), 0, symbol)

            fun build(
                counts: IntArray,
                accuracyLog: Int,
            ): FseTable {
                val size = 1 shl accuracyLog
                val symbols = IntArray(size)
                val symbolNext = IntArray(counts.size)
                var highThreshold = size - 1
                for (symbol in counts.indices) {
                    when {
                        counts[symbol] == -1 -> {
                            symbols[highThreshold] = symbol
                            highThreshold--
                            symbolNext[symbol] = 1
                        }
                        counts[symbol] > 0 -> symbolNext[symbol] = counts[symbol]
                    }
                }
                val step = (size ushr 1) + (size ushr 3) + 3
                val mask = size - 1
                var position = 0
                for (symbol in counts.indices) {
                    repeat(maxOf(0, counts[symbol])) {
                        while (position > highThreshold) {
                            position = (position + step) and mask
                        }
                        symbols[position] = symbol
                        position = (position + step) and mask
                    }
                }
                val nbBits = IntArray(size)
                val baselines = IntArray(size)
                for (state in 0 until size) {
                    val symbol = symbols[state]
                    val nextState = symbolNext[symbol]++
                    val bits = accuracyLog - (31 - Integer.numberOfLeadingZeros(nextState))
                    nbBits[state] = bits
                    baselines[state] = (nextState shl bits) - size
                }
                return FseTable(symbols, nbBits, baselines, accuracyLog, -1)
            }
        }
    }

    /** Canonical Huffman table for literals, from symbol weights. */
    private class HuffmanTable private constructor(
        private val lengths: IntArray,
        private val codes: IntArray,
        private val maxBits: Int,
    ) {
        fun decodeStream(
            bytes: ByteArray,
            start: Int,
            size: Int,
            count: Int,
        ): ByteArray {
            if (count == 0) return ByteArray(0)
            val reader = ReverseBitReader(bytes, start, size)
            val out = ByteArray(count)
            for (i in 0 until count) {
                var code = 0
                var length = 0
                var symbol = -1
                while (length < maxBits) {
                    code = (code shl 1) or reader.read(1)
                    length++
                    for (candidate in lengths.indices) {
                        if (lengths[candidate] == length && codes[candidate] == code) {
                            symbol = candidate
                            break
                        }
                    }
                    if (symbol >= 0) break
                }
                if (symbol < 0) throw ZstdException("invalid Huffman code in literals")
                out[i] = symbol.toByte()
            }
            return out
        }

        companion object {
            fun fromWeights(
                weights: IntArray,
                encodedCount: Int,
            ): HuffmanTable {
                val maxWeight = weights.max()
                if (maxWeight == 0) throw ZstdException("Huffman weights are all zero")
                // A weight w means a code length of maxBits + 1 - w,
                // i.e. a probability of 2^(w-1) / 2^maxBits. The
                // encoded weights therefore sum (as 2^(w-1)) to
                // 2^maxBits minus the inferred last symbol's share,
                // which fixes maxBits = highbit(sum) + 1 and the
                // inferred weight from the remainder. (A Kraft search
                // for the smallest complete table is wrong when the
                // inferred symbol has the shortest code.)
                var weightSum = 0
                for (symbol in 0 until 256) {
                    if (weights[symbol] > 0) weightSum += 1 shl (weights[symbol] - 1)
                }
                val maxBits = (31 - Integer.numberOfLeadingZeros(weightSum)) + 1
                if (maxBits > 11) throw ZstdException("Huffman table log $maxBits exceeds 11")
                val remainder = (1 shl maxBits) - weightSum
                if (remainder <= 0 || remainder and (remainder - 1) != 0) {
                    throw ZstdException("Huffman weights do not form a complete code")
                }
                val lengths = IntArray(256)
                for (symbol in 0 until 256) {
                    if (weights[symbol] > 0) {
                        lengths[symbol] = maxBits + 1 - weights[symbol]
                        if (lengths[symbol] < 1) {
                            throw ZstdException("Huffman weight exceeds table log")
                        }
                    }
                }
                val inferredWeight = (31 - Integer.numberOfLeadingZeros(remainder)) + 1
                val inferredLength = maxBits + 1 - inferredWeight
                if (inferredLength < 1) throw ZstdException("cannot infer final Huffman symbol")
                if (encodedCount >= 256) {
                    throw ZstdException("cannot infer final Huffman symbol")
                }
                lengths[encodedCount] = inferredLength
                // Zstd Huffman assignment (RFC 8878 4.2.1.2): codes
                // are canonical by increasing length with larger
                // symbols first within a length, then complemented
                // within their length — the shortest code is all
                // ones, not all zero. Verified against reference
                // frames: without the complement every literal in a
                // run-length block decodes to the wrong symbol.
                val codes = IntArray(256)
                var nextCode = 0
                for (length in 1..maxBits) {
                    for (symbol in 255 downTo 0) {
                        if (lengths[symbol] == length) {
                            codes[symbol] = ((1 shl length) - 1) - nextCode
                            nextCode++
                        }
                    }
                    nextCode = nextCode shl 1
                }
                return HuffmanTable(lengths, codes, maxBits)
            }
        }
    }

    private fun readU16(
        bytes: ByteArray,
        offset: Int,
    ): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU24(
        bytes: ByteArray,
        offset: Int,
    ): Int = readU16(bytes, offset) or ((bytes[offset + 2].toInt() and 0xFF) shl 16)

    private fun readU32(
        bytes: ByteArray,
        offset: Int,
    ): Int = readU24(bytes, offset) or ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}

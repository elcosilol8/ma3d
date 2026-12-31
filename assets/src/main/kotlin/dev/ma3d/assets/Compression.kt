package dev.ma3d.assets

/**
 * Compression codecs implemented from their specifications:
 * PackBits-style RLE, LZ77 with a sliding window, canonical Huffman coding,
 * delta+varint integer streams, and a full DEFLATE (RFC 1951) inflater plus
 * a fixed-Huffman deflater, so PNG/ZIP/gzip data can be handled without
 * platform libraries.
 */
public object Rle {
    /** PackBits: header 0..127 = literal run, 129..255 = repeat next byte, 128 = no-op. */
    public fun encode(data: ByteArray): ByteArray {
        val writer = BinaryWriter(data.size + data.size / 128 + 2)
        var i = 0
        while (i < data.size) {
            var runLength = 1
            while (i + runLength < data.size &&
                data[i + runLength] == data[i] &&
                runLength < 128
            ) {
                runLength++
            }
            if (runLength >= 3) {
                writer.writeByte(257 - runLength)
                writer.writeByte(data[i].toInt())
                i += runLength
            } else {
                val literalStart = i
                var literalLength = 0
                while (i < data.size && literalLength < 128) {
                    var lookaheadRun = 1
                    while (i + lookaheadRun < data.size &&
                        data[i + lookaheadRun] == data[i] &&
                        lookaheadRun < 3
                    ) {
                        lookaheadRun++
                    }
                    if (lookaheadRun >= 3 && literalLength > 0) break
                    i++
                    literalLength++
                }
                writer.writeByte(literalLength - 1)
                writer.writeBytes(data.copyOfRange(literalStart, literalStart + literalLength))
            }
        }
        return writer.toByteArray()
    }

    public fun decode(
        data: ByteArray,
        expectedSize: Int = -1,
    ): ByteArray {
        val result = mutableListOf<Byte>()
        var i = 0
        while (i < data.size) {
            val header = data[i].toInt() and 0xFF
            i++
            when {
                header <= 127 -> {
                    val count = header + 1
                    if (i + count > data.size) throw BinaryFormatException("RLE literal overruns input")
                    for (k in 0 until count) result.add(data[i + k])
                    i += count
                }
                header == 128 -> Unit
                else -> {
                    if (i >= data.size) throw BinaryFormatException("RLE repeat missing byte")
                    val count = 257 - header
                    repeat(count) { result.add(data[i]) }
                    i++
                }
            }
        }
        if (expectedSize >= 0 && result.size != expectedSize) {
            throw BinaryFormatException("RLE decoded size ${result.size} != expected $expectedSize")
        }
        return ByteArray(result.size) { result[it] }
    }
}

/**
 * LZ77 with 32 KiB window: flag bytes group 8 tokens; a token is either a
 * literal byte or a (distance, length) pair packed in 2 bytes
 * (12-bit distance-1, 4-bit length-3, length 18 escapes to an extra byte).
 */
public object Lz77 {
    public fun encode(data: ByteArray): ByteArray {
        val writer = BinaryWriter()
        writer.writeVarUInt(data.size.toLong())
        var position = 0
        while (position < data.size) {
            val flagPosition = writer.size
            writer.writeByte(0)
            var flags = 0
            for (bit in 0 until 8) {
                if (position >= data.size) break
                val match = findMatch(data, position)
                if (match != null && match.second >= 3) {
                    val (distance, length) = match
                    val packed = ((distance - 1) shl 4) or minOf(length - 3, 15)
                    writer.writeByte(packed shr 8)
                    writer.writeByte(packed and 0xFF)
                    if (length - 3 >= 15) writer.writeByte(length - 18)
                    position += length
                } else {
                    flags = flags or (1 shl bit)
                    writer.writeByte(data[position].toInt())
                    position++
                }
            }
            val bytes = writer.toByteArray()
            bytes[flagPosition] = flags.toByte()
            // Rebuild writer state with patched flag byte.
            writer.clear()
            writer.writeBytes(bytes)
        }
        return writer.toByteArray()
    }

    private fun findMatch(
        data: ByteArray,
        position: Int,
    ): Pair<Int, Int>? {
        val maxDistance = minOf(position, 4096)
        val maxLength = minOf(data.size - position, 18 + 255)
        if (maxLength < 3 || maxDistance == 0) return null
        var bestDistance = 0
        var bestLength = 0
        for (distance in 1..maxDistance) {
            var length = 0
            while (length < maxLength &&
                data[position + length] == data[position + length - distance]
            ) {
                length++
            }
            if (length > bestLength) {
                bestLength = length
                bestDistance = distance
                if (bestLength >= maxLength) break
            }
        }
        return if (bestLength >= 3) bestDistance to bestLength else null
    }

    public fun decode(data: ByteArray): ByteArray {
        val reader = BinaryReader(data)
        val expectedSize = reader.readVarUInt().toInt()
        val result = ByteArray(expectedSize)
        var position = 0
        while (position < expectedSize) {
            val flags = reader.readByte()
            for (bit in 0 until 8) {
                if (position >= expectedSize) break
                if (flags and (1 shl bit) != 0) {
                    result[position++] = reader.readByte().toByte()
                } else {
                    val packed = (reader.readByte() shl 8) or reader.readByte()
                    val distance = (packed shr 4) + 1
                    var length = (packed and 0x0F) + 3
                    if (length == 18) length += reader.readByte()
                    if (distance > position) {
                        throw BinaryFormatException("LZ77 distance $distance beyond output $position")
                    }
                    if (position + length > expectedSize) {
                        throw BinaryFormatException("LZ77 match overruns expected size")
                    }
                    for (k in 0 until length) {
                        result[position] = result[position - distance]
                        position++
                    }
                }
            }
        }
        return result
    }
}

/** Canonical Huffman coding over the 256 byte values. */
public object Huffman {
    public class CodeTable(
        public val codeLengths: IntArray,
        public val codes: IntArray,
    )

    public fun buildCodeLengths(
        frequencies: LongArray,
        maxLength: Int = 15,
    ): IntArray {
        require(frequencies.size == 256) { "frequencies must cover 256 symbols" }
        val lengths = IntArray(256)
        val present = frequencies.indices.filter { frequencies[it] > 0 }
        if (present.isEmpty()) return lengths
        if (present.size == 1) {
            lengths[present[0]] = 1
            return lengths
        }

        data class Node(
            val weight: Long,
            val symbol: Int,
            val left: Node?,
            val right: Node?,
        )
        val heap = java.util.PriorityQueue<Node>(compareBy { it.weight })
        for (symbol in present) heap.add(Node(frequencies[symbol], symbol, null, null))
        while (heap.size > 1) {
            val a = heap.poll()
            val b = heap.poll()
            heap.add(Node(a.weight + b.weight, -1, a, b))
        }

        fun assign(
            node: Node,
            depth: Int,
        ) {
            if (node.symbol >= 0) {
                lengths[node.symbol] = maxOf(1, depth)
                return
            }
            assign(node.left!!, depth + 1)
            assign(node.right!!, depth + 1)
        }
        assign(heap.poll(), 0)
        // Clamp to maxLength and repair Kraft sum by lengthening shortest codes.
        var overflow = false
        for (i in lengths.indices) {
            if (lengths[i] > maxLength) {
                lengths[i] = maxLength
                overflow = true
            }
        }
        if (overflow) {
            while (true) {
                var kraft = 0L
                for (length in lengths) {
                    if (length > 0) kraft += 1L shl (maxLength - length)
                }
                if (kraft <= (1L shl maxLength)) break
                var candidate = -1
                for (i in lengths.indices) {
                    if (lengths[i] in 1 until maxLength) {
                        if (candidate < 0 || lengths[i] > lengths[candidate]) candidate = i
                    }
                }
                check(candidate >= 0) { "cannot repair Huffman code lengths" }
                lengths[candidate]++
            }
        }
        return lengths
    }

    /** Canonical codes from lengths (symbols ordered by length, then symbol). */
    public fun canonicalCodes(codeLengths: IntArray): IntArray {
        val maxLength = codeLengths.max()
        val blCount = IntArray(maxLength + 1)
        for (length in codeLengths) {
            if (length > 0) blCount[length]++
        }
        val nextCode = IntArray(maxLength + 1)
        var code = 0
        for (bits in 1..maxLength) {
            code = (code + blCount[bits - 1]) shl 1
            nextCode[bits] = code
        }
        val codes = IntArray(codeLengths.size)
        for (symbol in codeLengths.indices) {
            val length = codeLengths[symbol]
            if (length > 0) {
                codes[symbol] = nextCode[length]++
            }
        }
        return codes
    }

    /** Format: 256 code-length bytes + varint symbol count + bit stream. */
    public fun encode(data: ByteArray): ByteArray {
        val frequencies = LongArray(256)
        for (byte in data) frequencies[byte.toInt() and 0xFF]++
        val lengths = buildCodeLengths(frequencies)
        val codes = canonicalCodes(lengths)
        val writer = BinaryWriter()
        for (length in lengths) writer.writeByte(length)
        writer.writeVarUInt(data.size.toLong())
        val bitWriter = BitWriter()
        for (byte in data) {
            val symbol = byte.toInt() and 0xFF
            bitWriter.writeBitsMsb(codes[symbol].toLong(), lengths[symbol])
        }
        writer.writeBytes(bitWriter.toByteArray())
        return writer.toByteArray()
    }

    public fun decode(data: ByteArray): ByteArray {
        val reader = BinaryReader(data)
        val lengths = IntArray(256) { reader.readByte() }
        val count = reader.readVarUInt().toInt()
        val codes = canonicalCodes(lengths)
        val decodeMap = mutableMapOf<Pair<Int, Int>, Int>()
        var maxLength = 0
        for (symbol in 0 until 256) {
            if (lengths[symbol] > 0) {
                decodeMap[lengths[symbol] to codes[symbol]] = symbol
                maxLength = maxOf(maxLength, lengths[symbol])
            }
        }
        val bitReader = BitReader(reader.readBytes(reader.remaining))
        val result = ByteArray(count)
        for (i in 0 until count) {
            var code = 0
            var length = 0
            var symbol: Int? = null
            while (length < maxLength) {
                code = (code shl 1) or if (bitReader.readBit()) 1 else 0
                length++
                symbol = decodeMap[length to code]
                if (symbol != null) break
            }
            result[i] =
                (
                    symbol
                        ?: throw BinaryFormatException("invalid Huffman code at symbol $i")
                ).toByte()
        }
        return result
    }
}

/** Delta + zigzag varint encoding for integer streams (indices, timestamps). */
public object DeltaVarint {
    public fun encode(values: IntArray): ByteArray {
        val writer = BinaryWriter()
        writer.writeVarUInt(values.size.toLong())
        var previous = 0
        for (value in values) {
            writer.writeVarInt32(value - previous)
            previous = value
        }
        return writer.toByteArray()
    }

    public fun decode(data: ByteArray): IntArray {
        val reader = BinaryReader(data)
        val count = reader.readVarUInt().toInt()
        val result = IntArray(count)
        var previous = 0
        for (i in 0 until count) {
            previous += reader.readVarInt32()
            result[i] = previous
        }
        return result
    }

    public fun encodeLongs(values: LongArray): ByteArray {
        val writer = BinaryWriter()
        writer.writeVarUInt(values.size.toLong())
        var previous = 0L
        for (value in values) {
            writer.writeVarInt(value - previous)
            previous = value
        }
        return writer.toByteArray()
    }

    public fun decodeLongs(data: ByteArray): LongArray {
        val reader = BinaryReader(data)
        val count = reader.readVarUInt().toInt()
        val result = LongArray(count)
        var previous = 0L
        for (i in 0 until count) {
            previous += reader.readVarInt()
            result[i] = previous
        }
        return result
    }
}

/**
 * DEFLATE (RFC 1951): full inflater (stored, fixed and dynamic Huffman
 * blocks) and a deflater emitting fixed-Huffman blocks over LZ77 matches,
 * plus zlib (RFC 1950) and gzip (RFC 1952) wrappers.
 */
public object Deflate {
    private val LENGTH_BASE: IntArray =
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
            13,
            15,
            17,
            19,
            23,
            27,
            31,
            35,
            43,
            51,
            59,
            67,
            83,
            99,
            115,
            131,
            163,
            195,
            227,
            258,
        )
    private val LENGTH_EXTRA: IntArray =
        intArrayOf(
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
            2,
            2,
            3,
            3,
            3,
            3,
            4,
            4,
            4,
            4,
            5,
            5,
            5,
            5,
            0,
        )
    private val DISTANCE_BASE: IntArray =
        intArrayOf(
            1,
            2,
            3,
            4,
            5,
            7,
            9,
            13,
            17,
            25,
            33,
            49,
            65,
            97,
            129,
            193,
            257,
            385,
            513,
            769,
            1025,
            1537,
            2049,
            3073,
            4097,
            6145,
            8193,
            12289,
            16385,
            24577,
        )
    private val DISTANCE_EXTRA: IntArray =
        intArrayOf(
            0,
            0,
            0,
            0,
            1,
            1,
            2,
            2,
            3,
            3,
            4,
            4,
            5,
            5,
            6,
            6,
            7,
            7,
            8,
            8,
            9,
            9,
            10,
            10,
            11,
            11,
            12,
            12,
            13,
            13,
        )
    private val CODE_LENGTH_ORDER: IntArray =
        intArrayOf(16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15)

    private class BitSource(
        private val data: ByteArray,
        private var bytePosition: Int = 0,
    ) {
        private var bitBuffer: Int = 0
        private var bitCount: Int = 0

        fun readBits(count: Int): Int {
            while (bitCount < count) {
                if (bytePosition >= data.size) {
                    throw BinaryFormatException("deflate stream truncated")
                }
                bitBuffer = bitBuffer or ((data[bytePosition].toInt() and 0xFF) shl bitCount)
                bytePosition++
                bitCount += 8
            }
            val value = bitBuffer and ((1 shl count) - 1)
            bitBuffer = bitBuffer ushr count
            bitCount -= count
            return value
        }

        fun alignToByte() {
            val drop = bitCount % 8
            bitBuffer = bitBuffer ushr drop
            bitCount -= drop
        }

        fun readAlignedByte(): Int {
            alignToByte()
            return readBits(8)
        }

        fun bytesConsumed(): Int = bytePosition - bitCount / 8
    }

    private class HuffmanDecoder(
        codeLengths: IntArray,
    ) {
        private val maxLength: Int = codeLengths.max()
        private val counts: IntArray = IntArray(maxLength + 1)
        private val symbols: IntArray

        init {
            for (length in codeLengths) {
                if (length > 0) counts[length]++
            }
            val offsets = IntArray(maxLength + 1)
            for (length in 1 until maxLength) {
                offsets[length + 1] = offsets[length] + counts[length]
            }
            symbols = IntArray(codeLengths.count { it > 0 })
            val nextOffset = offsets.copyOf()
            for (symbol in codeLengths.indices) {
                val length = codeLengths[symbol]
                if (length > 0) {
                    symbols[nextOffset[length]++] = symbol
                }
            }
        }

        fun decode(source: BitSource): Int {
            var code = 0
            var first = 0
            var index = 0
            for (length in 1..maxLength) {
                code = code or source.readBits(1)
                val count = counts[length]
                if (code - first < count) {
                    return symbols[index + (code - first)]
                }
                index += count
                first = (first + count) shl 1
                code = code shl 1
            }
            throw BinaryFormatException("invalid Huffman code in deflate stream")
        }
    }

    public fun inflate(
        data: ByteArray,
        expectedSize: Int = -1,
    ): ByteArray {
        val source = BitSource(data)
        val output = mutableListOf<Byte>()
        while (true) {
            val isFinal = source.readBits(1) == 1
            when (val blockType = source.readBits(2)) {
                0 -> {
                    source.alignToByte()
                    val length = source.readAlignedByte() or (source.readAlignedByte() shl 8)
                    val complement = source.readAlignedByte() or (source.readAlignedByte() shl 8)
                    if (length != (complement xor 0xFFFF)) {
                        throw BinaryFormatException("stored block length check failed")
                    }
                    repeat(length) { output.add(source.readAlignedByte().toByte()) }
                }
                1, 2 -> {
                    val literalLengths: IntArray
                    val distanceLengths: IntArray
                    if (blockType == 1) {
                        literalLengths =
                            IntArray(288) { index ->
                                when (index) {
                                    in 0..143 -> 8
                                    in 144..255 -> 9
                                    in 256..279 -> 7
                                    else -> 8
                                }
                            }
                        distanceLengths = IntArray(32) { 5 }
                    } else {
                        val literalCount = source.readBits(5) + 257
                        val distanceCount = source.readBits(5) + 1
                        val codeLengthCount = source.readBits(4) + 4
                        val codeLengthLengths = IntArray(19)
                        for (i in 0 until codeLengthCount) {
                            codeLengthLengths[CODE_LENGTH_ORDER[i]] = source.readBits(3)
                        }
                        val codeLengthDecoder = HuffmanDecoder(codeLengthLengths)
                        val allLengths = IntArray(literalCount + distanceCount)
                        var index = 0
                        while (index < allLengths.size) {
                            val symbol = codeLengthDecoder.decode(source)
                            when {
                                symbol < 16 -> allLengths[index++] = symbol
                                symbol == 16 -> {
                                    if (index == 0) {
                                        throw BinaryFormatException("repeat code with no previous length")
                                    }
                                    val previous = allLengths[index - 1]
                                    val repeat = 3 + source.readBits(2)
                                    repeat(repeat) { allLengths[index++] = previous }
                                }
                                symbol == 17 -> {
                                    val repeat = 3 + source.readBits(3)
                                    repeat(repeat) { allLengths[index++] = 0 }
                                }
                                else -> {
                                    val repeat = 11 + source.readBits(7)
                                    repeat(repeat) { allLengths[index++] = 0 }
                                }
                            }
                        }
                        literalLengths = allLengths.copyOfRange(0, literalCount)
                        distanceLengths = allLengths.copyOfRange(literalCount, allLengths.size)
                    }
                    val literalDecoder = HuffmanDecoder(literalLengths)
                    val distanceDecoder = HuffmanDecoder(distanceLengths)
                    while (true) {
                        val symbol = literalDecoder.decode(source)
                        when {
                            symbol < 256 -> output.add(symbol.toByte())
                            symbol == 256 -> break
                            else -> {
                                val lengthIndex = symbol - 257
                                if (lengthIndex >= LENGTH_BASE.size) {
                                    throw BinaryFormatException("bad length symbol $symbol")
                                }
                                var length = LENGTH_BASE[lengthIndex]
                                if (LENGTH_EXTRA[lengthIndex] > 0) {
                                    length += source.readBits(LENGTH_EXTRA[lengthIndex])
                                }
                                val distanceSymbol = distanceDecoder.decode(source)
                                if (distanceSymbol >= DISTANCE_BASE.size) {
                                    throw BinaryFormatException("bad distance symbol $distanceSymbol")
                                }
                                var distance = DISTANCE_BASE[distanceSymbol]
                                if (DISTANCE_EXTRA[distanceSymbol] > 0) {
                                    distance += source.readBits(DISTANCE_EXTRA[distanceSymbol])
                                }
                                if (distance > output.size) {
                                    throw BinaryFormatException(
                                        "deflate distance $distance beyond output ${output.size}",
                                    )
                                }
                                repeat(length) {
                                    output.add(output[output.size - distance])
                                }
                            }
                        }
                    }
                }
                else -> throw BinaryFormatException("invalid deflate block type $blockType")
            }
            if (isFinal) break
        }
        val result = ByteArray(output.size) { output[it] }
        if (expectedSize >= 0 && result.size != expectedSize) {
            throw BinaryFormatException("inflated size ${result.size} != expected $expectedSize")
        }
        return result
    }

    /** Fixed-Huffman deflate with greedy LZ77 matching (hash chains). */
    public fun deflate(data: ByteArray): ByteArray {
        val literalLengths =
            IntArray(288) { index ->
                when (index) {
                    in 0..143 -> 8
                    in 144..255 -> 9
                    in 256..279 -> 7
                    else -> 8
                }
            }
        val distanceLengths = IntArray(32) { 5 }
        val literalCodes = Huffman.canonicalCodes(literalLengths)
        val distanceCodes = Huffman.canonicalCodes(distanceLengths)
        val bitWriter = BitWriter()
        bitWriter.writeBits(1, 1)
        bitWriter.writeBits(1, 2)

        fun writeLiteral(symbol: Int) {
            bitWriter.writeBitsMsb(literalCodes[symbol].toLong(), literalLengths[symbol])
        }
        val hashTable = IntArray(1 shl 15) { -1 }

        fun hashAt(position: Int): Int {
            val value =
                ((data[position].toInt() and 0xFF) shl 16) or
                    ((data[position + 1].toInt() and 0xFF) shl 8) or
                    (data[position + 2].toInt() and 0xFF)
            return (value * 0x9E3779B1.toInt() ushr 17) and 0x7FFF
        }
        var position = 0
        while (position < data.size) {
            var bestLength = 0
            var bestDistance = 0
            if (position + 3 <= data.size) {
                val hash = hashAt(position)
                val candidate = hashTable[hash]
                hashTable[hash] = position
                if (candidate >= 0 && position - candidate <= 32768) {
                    val maxLength = minOf(258, data.size - position)
                    var length = 0
                    while (length < maxLength &&
                        data[candidate + length] == data[position + length]
                    ) {
                        length++
                    }
                    if (length >= 3) {
                        bestLength = length
                        bestDistance = position - candidate
                    }
                }
            }
            if (bestLength >= 3) {
                var lengthIndex = LENGTH_BASE.size - 1
                while (LENGTH_BASE[lengthIndex] > bestLength) lengthIndex--
                writeLiteral(257 + lengthIndex)
                if (LENGTH_EXTRA[lengthIndex] > 0) {
                    bitWriter.writeBits(
                        (bestLength - LENGTH_BASE[lengthIndex]).toLong(),
                        LENGTH_EXTRA[lengthIndex],
                    )
                }
                var distanceIndex = DISTANCE_BASE.size - 1
                while (DISTANCE_BASE[distanceIndex] > bestDistance) distanceIndex--
                bitWriter.writeBitsMsb(
                    distanceCodes[distanceIndex].toLong(),
                    distanceLengths[distanceIndex],
                )
                if (DISTANCE_EXTRA[distanceIndex] > 0) {
                    bitWriter.writeBits(
                        (bestDistance - DISTANCE_BASE[distanceIndex]).toLong(),
                        DISTANCE_EXTRA[distanceIndex],
                    )
                }
                position += bestLength
            } else {
                writeLiteral(data[position].toInt() and 0xFF)
                position++
            }
        }
        writeLiteral(256)
        return bitWriter.toByteArray()
    }

    public fun zlibCompress(data: ByteArray): ByteArray {
        val writer = BinaryWriter()
        writer.writeByte(0x78)
        writer.writeByte(0x9C)
        writer.writeBytes(deflate(data))
        writer.writeIntBE(Checksums.adler32(data))
        return writer.toByteArray()
    }

    public fun zlibDecompress(
        data: ByteArray,
        expectedSize: Int = -1,
    ): ByteArray {
        if (data.size < 6) throw BinaryFormatException("zlib stream too small")
        val cmf = data[0].toInt() and 0xFF
        val flg = data[1].toInt() and 0xFF
        if ((cmf * 256 + flg) % 31 != 0) throw BinaryFormatException("zlib header check failed")
        if (cmf and 0x0F != 8) throw BinaryFormatException("zlib compression method is not deflate")
        if (flg and 0x20 != 0) throw BinaryFormatException("zlib preset dictionary unsupported")
        val result = inflate(data.copyOfRange(2, data.size - 4), expectedSize)
        val storedAdler = BinaryReader(data, data.size - 4).readIntBE()
        if (storedAdler != Checksums.adler32(result)) {
            throw BinaryFormatException("zlib Adler-32 mismatch")
        }
        return result
    }

    public fun gzipCompress(
        data: ByteArray,
        fileName: String = "",
    ): ByteArray {
        val writer = BinaryWriter()
        writer.writeByte(0x1F)
        writer.writeByte(0x8B)
        writer.writeByte(8)
        writer.writeByte(if (fileName.isEmpty()) 0 else 0x08)
        writer.writeInt(0)
        writer.writeByte(0)
        writer.writeByte(3)
        if (fileName.isNotEmpty()) {
            writer.writeBytes(fileName.encodeToByteArray())
            writer.writeByte(0)
        }
        writer.writeBytes(deflate(data))
        writer.writeInt(Checksums.crc32(data))
        writer.writeInt(data.size)
        return writer.toByteArray()
    }

    public fun gzipDecompress(data: ByteArray): ByteArray {
        if (data.size < 18) throw BinaryFormatException("gzip stream too small")
        if ((data[0].toInt() and 0xFF) != 0x1F || (data[1].toInt() and 0xFF) != 0x8B) {
            throw BinaryFormatException("not a gzip stream")
        }
        if ((data[2].toInt() and 0xFF) != 8) throw BinaryFormatException("gzip method is not deflate")
        val flags = data[3].toInt() and 0xFF
        var offset = 10
        if (flags and 0x04 != 0) {
            val extraLength =
                (data[offset].toInt() and 0xFF) or
                    ((data[offset + 1].toInt() and 0xFF) shl 8)
            offset += 2 + extraLength
        }
        if (flags and 0x08 != 0) {
            while (data[offset].toInt() != 0) offset++
            offset++
        }
        if (flags and 0x10 != 0) {
            while (data[offset].toInt() != 0) offset++
            offset++
        }
        if (flags and 0x02 != 0) offset += 2
        val trailer = BinaryReader(data, data.size - 8)
        val storedCrc = trailer.readInt()
        val storedSize = trailer.readInt()
        val result = inflate(data.copyOfRange(offset, data.size - 8))
        if (result.size != storedSize) {
            throw BinaryFormatException("gzip size mismatch: ${result.size} != $storedSize")
        }
        if (Checksums.crc32(result) != storedCrc) {
            throw BinaryFormatException("gzip CRC mismatch")
        }
        return result
    }
}

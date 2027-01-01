package dev.ma3d.core

/**
 * Deterministic compression for save files, asset bundles, replays and
 * snapshot payloads.
 *
 * [Ma3dDeflate] is an LZ77 matcher (hash chains over a 32 KiB window) feeding
 * canonical Huffman codes for literals/lengths and distances, in the spirit of
 * DEFLATE but with a simpler, fully documented container so every platform
 * produces byte-identical output for the same input. Determinism matters:
 * replays and lockstep checks hash compressed payloads, so the encoder must
 * never depend on hash-map iteration order or wall-clock budgets.
 *
 * Container layout (all integers little-endian unless noted):
 * magic "M3DZ", version byte, original size as unsigned LEB128, CRC-32 of the
 * original data (4 bytes), then one Huffman block: 288 literal/length code
 * lengths packed as nibbles, 32 distance code lengths as nibbles, then the
 * bit stream (LSB-first) of tokens terminated by the end-of-block symbol.
 */
public object Checksums {
    private val crcTable: IntArray = buildCrcTable()

    private fun buildCrcTable(): IntArray {
        val table = IntArray(256)
        for (i in 0 until 256) {
            var value = i
            repeat(8) {
                value = if (value and 1 != 0) (value ushr 1) xor 0xEDB88320.toInt() else value ushr 1
            }
            table[i] = value
        }
        return table
    }

    /** CRC-32 (IEEE 802.3 polynomial), matching the value stored in containers. */
    public fun crc32(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ): Int {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) { "crc32 range out of bounds" }
        var crc = -1
        for (i in offset until offset + length) {
            crc = (crc ushr 8) xor crcTable[(crc xor data[i].toInt()) and 0xFF]
        }
        return crc xor -1
    }

    /** Adler-32, cheap enough for per-packet integrity where CRC is overkill. */
    public fun adler32(data: ByteArray): Int {
        var a = 1
        var b = 0
        var index = 0
        while (index < data.size) {
            val chunkEnd = minOf(index + 5552, data.size)
            while (index < chunkEnd) {
                a += data[index].toInt() and 0xFF
                b += a
                index++
            }
            a %= 65521
            b %= 65521
        }
        return (b shl 16) or a
    }

    /** FNV-1a 64-bit, for hash tables and content addressing of small blobs. */
    public fun fnv1a64(data: ByteArray): Long {
        var hash = -3750763034362895579L
        for (byte in data) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash *= 1099511628211L
        }
        return hash
    }
}

/** Thrown when a compressed container is truncated, corrupt or from a newer format. */
public class CompressionException(
    message: String,
) : Exception(message)

/** LZ77 + canonical Huffman compressor; see the file header for the container format. */
public object Ma3dDeflate {
    private const val WINDOW_SIZE: Int = 32768
    private const val MIN_MATCH: Int = 3
    private const val MAX_MATCH: Int = 258
    private const val HASH_BITS: Int = 15
    private const val HASH_SIZE: Int = 1 shl HASH_BITS
    private const val MAX_CHAIN: Int = 128
    private const val MAX_CODE_LENGTH: Int = 15
    private const val LITERAL_SYMBOLS: Int = 288
    private const val DISTANCE_SYMBOLS: Int = 32
    private const val END_OF_BLOCK: Int = 256
    private const val FORMAT_VERSION: Int = 1

    private val lengthBase: IntArray =
        intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258)
    private val lengthExtra: IntArray =
        intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0)
    private val distanceBase: IntArray =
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
    private val distanceExtra: IntArray =
        intArrayOf(0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13)

    private class Token(
        val literal: Int,
        val length: Int,
        val distance: Int,
    )

    /** Compresses [data]; empty input round-trips through a valid container. */
    public fun compress(data: ByteArray): ByteArray {
        val tokens = tokenize(data)
        val literalFrequencies = LongArray(LITERAL_SYMBOLS)
        val distanceFrequencies = LongArray(DISTANCE_SYMBOLS)
        for (token in tokens) {
            if (token.length == 0) {
                literalFrequencies[token.literal]++
            } else {
                literalFrequencies[257 + lengthCode(token.length)]++
                distanceFrequencies[distanceCode(token.distance)]++
            }
        }
        literalFrequencies[END_OF_BLOCK] = 1
        if (distanceFrequencies.all { it == 0L }) distanceFrequencies[0] = 1
        val literalLengths = Huffman.codeLengths(literalFrequencies, MAX_CODE_LENGTH)
        val distanceLengths = Huffman.codeLengths(distanceFrequencies, MAX_CODE_LENGTH)
        val literalCodes = Huffman.canonicalCodes(literalLengths)
        val distanceCodes = Huffman.canonicalCodes(distanceLengths)

        val out = ByteSink()
        out.writeBytes(byteArrayOf('M'.code.toByte(), '3'.code.toByte(), 'D'.code.toByte(), 'Z'.code.toByte()))
        out.writeByte(FORMAT_VERSION)
        out.writeUleb128(data.size.toLong())
        val crc = Checksums.crc32(data)
        for (shift in 0 until 32 step 8) out.writeByte((crc ushr shift) and 0xFF)
        writeNibbles(out, literalLengths)
        writeNibbles(out, distanceLengths)
        val bits = BitWriter(out)
        for (token in tokens) {
            if (token.length == 0) {
                bits.writeCode(literalCodes[token.literal], literalLengths[token.literal])
            } else {
                val lengthIndex = lengthCode(token.length)
                val symbol = 257 + lengthIndex
                bits.writeCode(literalCodes[symbol], literalLengths[symbol])
                if (lengthExtra[lengthIndex] > 0) {
                    bits.writeBits(token.length - lengthBase[lengthIndex], lengthExtra[lengthIndex])
                }
                val distanceIndex = distanceCode(token.distance)
                bits.writeCode(distanceCodes[distanceIndex], distanceLengths[distanceIndex])
                if (distanceExtra[distanceIndex] > 0) {
                    bits.writeBits(token.distance - distanceBase[distanceIndex], distanceExtra[distanceIndex])
                }
            }
        }
        bits.writeCode(literalCodes[END_OF_BLOCK], literalLengths[END_OF_BLOCK])
        bits.flush()
        return out.toByteArray()
    }

    /** Decompresses a container produced by [compress], verifying size and CRC-32. */
    public fun decompress(container: ByteArray): ByteArray {
        val reader = ByteReader(container)
        val magic = reader.readBytes(4)
        if (!magic.contentEquals(byteArrayOf('M'.code.toByte(), '3'.code.toByte(), 'D'.code.toByte(), 'Z'.code.toByte()))) {
            throw CompressionException("bad magic, not an M3DZ container")
        }
        val version = reader.readByte()
        if (version != FORMAT_VERSION) throw CompressionException("unsupported M3DZ version $version")
        val originalSize = reader.readUleb128()
        if (originalSize < 0 || originalSize > MAX_DECOMPRESSED_BYTES) {
            throw CompressionException("declared size $originalSize out of supported range")
        }
        var expectedCrc = 0
        for (shift in 0 until 32 step 8) expectedCrc = expectedCrc or (reader.readByte() shl shift)
        val literalLengths = readNibbles(reader, LITERAL_SYMBOLS)
        val distanceLengths = readNibbles(reader, DISTANCE_SYMBOLS)
        val literalDecoder = Huffman.Decoder(literalLengths)
        val distanceDecoder = Huffman.Decoder(distanceLengths)
        val bits = BitReader(reader)
        val out = ByteArray(originalSize.toInt())
        var written = 0
        while (true) {
            val symbol = literalDecoder.decode(bits)
            when {
                symbol < END_OF_BLOCK -> {
                    if (written >= out.size) throw CompressionException("literal overruns declared size")
                    out[written++] = symbol.toByte()
                }
                symbol == END_OF_BLOCK -> {
                    if (written != out.size) {
                        throw CompressionException("stream ended at $written of ${out.size} bytes")
                    }
                    if (Checksums.crc32(out) != expectedCrc) throw CompressionException("CRC-32 mismatch")
                    return out
                }
                symbol <= 285 -> {
                    val lengthIndex = symbol - 257
                    if (lengthIndex >= lengthBase.size) throw CompressionException("invalid length symbol $symbol")
                    var length = lengthBase[lengthIndex]
                    if (lengthExtra[lengthIndex] > 0) length += bits.readBits(lengthExtra[lengthIndex])
                    val distanceIndex = distanceDecoder.decode(bits)
                    if (distanceIndex >= distanceBase.size) {
                        throw CompressionException("invalid distance symbol $distanceIndex")
                    }
                    var distance = distanceBase[distanceIndex]
                    if (distanceExtra[distanceIndex] > 0) distance += bits.readBits(distanceExtra[distanceIndex])
                    if (distance > written) throw CompressionException("distance $distance beyond start of output")
                    if (written + length > out.size) throw CompressionException("match overruns declared size")
                    var source = written - distance
                    repeat(length) {
                        out[written++] = out[source++]
                    }
                }
                else -> throw CompressionException("invalid literal/length symbol $symbol")
            }
        }
    }

    /** Upper bound accepted by [decompress], guarding against zip-bomb containers. */
    public const val MAX_DECOMPRESSED_BYTES: Long = 512L * 1024 * 1024

    private fun tokenize(data: ByteArray): List<Token> {
        val tokens = ArrayList<Token>()
        if (data.isEmpty()) return tokens
        val heads = IntArray(HASH_SIZE) { -1 }
        val previous = IntArray(data.size) { -1 }
        var position = 0
        while (position < data.size) {
            var bestLength = 0
            var bestDistance = 0
            if (position + MIN_MATCH <= data.size) {
                var candidate = heads[hash(data, position)]
                var chain = 0
                while (candidate >= 0 && position - candidate <= WINDOW_SIZE && chain < MAX_CHAIN) {
                    val length = matchLength(data, candidate, position)
                    if (length > bestLength) {
                        bestLength = length
                        bestDistance = position - candidate
                        if (length >= MAX_MATCH) break
                    }
                    candidate = previous[candidate]
                    chain++
                }
            }
            if (bestLength >= MIN_MATCH) {
                tokens.add(Token(0, bestLength, bestDistance))
                val end = position + bestLength
                while (position < end) {
                    insert(data, position, heads, previous)
                    position++
                }
            } else {
                tokens.add(Token(data[position].toInt() and 0xFF, 0, 0))
                insert(data, position, heads, previous)
                position++
            }
        }
        return tokens
    }

    private fun insert(
        data: ByteArray,
        position: Int,
        heads: IntArray,
        previous: IntArray,
    ) {
        if (position + MIN_MATCH > data.size) return
        val bucket = hash(data, position)
        previous[position] = heads[bucket]
        heads[bucket] = position
    }

    private fun hash(
        data: ByteArray,
        position: Int,
    ): Int {
        val value =
            ((data[position].toInt() and 0xFF) shl 16) or
                ((data[position + 1].toInt() and 0xFF) shl 8) or
                (data[position + 2].toInt() and 0xFF)
        return (value * -1640531527) ushr (32 - HASH_BITS)
    }

    private fun matchLength(
        data: ByteArray,
        candidate: Int,
        position: Int,
    ): Int {
        val limit = minOf(MAX_MATCH, data.size - position)
        var length = 0
        while (length < limit && data[candidate + length] == data[position + length]) length++
        return length
    }

    private fun lengthCode(length: Int): Int {
        var index = lengthBase.size - 1
        while (lengthBase[index] > length) index--
        return index
    }

    private fun distanceCode(distance: Int): Int {
        var index = distanceBase.size - 1
        while (distanceBase[index] > distance) index--
        return index
    }

    private fun writeNibbles(
        out: ByteSink,
        lengths: IntArray,
    ) {
        var index = 0
        while (index < lengths.size) {
            val low = lengths[index]
            val high = if (index + 1 < lengths.size) lengths[index + 1] else 0
            out.writeByte(low or (high shl 4))
            index += 2
        }
    }

    private fun readNibbles(
        reader: ByteReader,
        count: Int,
    ): IntArray {
        val lengths = IntArray(count)
        var index = 0
        while (index < count) {
            val packed = reader.readByte()
            lengths[index] = packed and 0x0F
            if (index + 1 < count) lengths[index + 1] = (packed ushr 4) and 0x0F
            index += 2
        }
        return lengths
    }

    private class ByteSink {
        private var buffer: ByteArray = ByteArray(1024)
        private var size: Int = 0

        fun writeByte(value: Int) {
            if (size == buffer.size) buffer = buffer.copyOf(buffer.size * 2)
            buffer[size++] = value.toByte()
        }

        fun writeBytes(bytes: ByteArray) {
            for (byte in bytes) writeByte(byte.toInt())
        }

        fun writeUleb128(value: Long) {
            var remaining = value
            while (true) {
                val low = (remaining and 0x7F).toInt()
                remaining = remaining ushr 7
                if (remaining == 0L) {
                    writeByte(low)
                    return
                }
                writeByte(low or 0x80)
            }
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }

    private class ByteReader(
        private val data: ByteArray,
    ) {
        private var position: Int = 0

        fun readByte(): Int {
            if (position >= data.size) throw CompressionException("unexpected end of container")
            return data[position++].toInt() and 0xFF
        }

        fun readBytes(count: Int): ByteArray {
            if (position + count > data.size) throw CompressionException("unexpected end of container")
            val out = data.copyOfRange(position, position + count)
            position += count
            return out
        }

        fun readUleb128(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val byte = readByte()
                result = result or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
                if (shift > 63) throw CompressionException("LEB128 value too large")
            }
        }

        fun hasMore(): Boolean = position < data.size
    }

    private class BitWriter(
        private val sink: ByteSink,
    ) {
        private var accumulator: Int = 0
        private var bitCount: Int = 0

        fun writeBits(
            value: Int,
            count: Int,
        ) {
            accumulator = accumulator or (value shl bitCount)
            bitCount += count
            while (bitCount >= 8) {
                sink.writeByte(accumulator and 0xFF)
                accumulator = accumulator ushr 8
                bitCount -= 8
            }
        }

        /** Huffman codes are written most-significant-bit first within the LSB-first stream. */
        fun writeCode(
            code: Int,
            length: Int,
        ) {
            var reversed = 0
            for (i in 0 until length) {
                reversed = (reversed shl 1) or ((code ushr i) and 1)
            }
            writeBits(reversed, length)
        }

        fun flush() {
            if (bitCount > 0) {
                sink.writeByte(accumulator and 0xFF)
                accumulator = 0
                bitCount = 0
            }
        }
    }

    private class BitReader(
        private val reader: ByteReader,
    ) {
        private var accumulator: Int = 0
        private var bitCount: Int = 0

        fun readBit(): Int {
            if (bitCount == 0) {
                accumulator = if (reader.hasMore()) reader.readByte() else 0
                bitCount = 8
            }
            val bit = accumulator and 1
            accumulator = accumulator ushr 1
            bitCount--
            return bit
        }

        fun readBits(count: Int): Int {
            var value = 0
            for (i in 0 until count) value = value or (readBit() shl i)
            return value
        }
    }

    /** Canonical Huffman construction shared by both alphabets. */
    private object Huffman {
        /**
         * Length-limited code lengths from symbol frequencies. Frequencies are
         * halved and retried when the natural tree exceeds [maxLength], which
         * keeps the result deterministic and near-optimal for skewed inputs.
         */
        fun codeLengths(
            frequencies: LongArray,
            maxLength: Int,
        ): IntArray {
            val lengths = IntArray(frequencies.size)
            val used = frequencies.indices.filter { frequencies[it] > 0 }
            if (used.isEmpty()) return lengths
            if (used.size == 1) {
                lengths[used[0]] = 1
                return lengths
            }
            var scaled = frequencies.copyOf()
            while (true) {
                val depths = treeDepths(scaled)
                if (depths.max() <= maxLength) {
                    depths.copyInto(lengths)
                    return lengths
                }
                scaled = LongArray(scaled.size) { if (scaled[it] > 0) maxOf(1L, scaled[it] / 2) else 0L }
            }
        }

        private fun treeDepths(frequencies: LongArray): IntArray {
            val depths = IntArray(frequencies.size)
            // Node ids: 0..n-1 leaves, then internal nodes appended in merge order.
            val weights = ArrayList<Long>()
            val parents = ArrayList<Int>()
            for (frequency in frequencies) {
                weights.add(frequency)
                parents.add(-1)
            }
            val active = frequencies.indices.filter { frequencies[it] > 0 }.toMutableList()
            while (active.size > 1) {
                active.sortWith(compareBy({ weights[it] }, { it }))
                val first = active.removeAt(0)
                val second = active.removeAt(0)
                val merged = weights.size
                weights.add(weights[first] + weights[second])
                parents.add(-1)
                parents[first] = merged
                parents[second] = merged
                active.add(merged)
            }
            for (leaf in frequencies.indices) {
                if (frequencies[leaf] == 0L) continue
                var depth = 0
                var node = leaf
                while (parents[node] >= 0) {
                    depth++
                    node = parents[node]
                }
                depths[leaf] = depth
            }
            return depths
        }

        /** Canonical codes: symbols ordered by (length, symbol), codes assigned incrementally. */
        fun canonicalCodes(lengths: IntArray): IntArray {
            val maxLength = lengths.max()
            val blCount = IntArray(maxLength + 1)
            for (length in lengths) if (length > 0) blCount[length]++
            val nextCode = IntArray(maxLength + 1)
            var code = 0
            for (bits in 1..maxLength) {
                code = (code + blCount[bits - 1]) shl 1
                nextCode[bits] = code
            }
            val codes = IntArray(lengths.size)
            for (symbol in lengths.indices) {
                val length = lengths[symbol]
                if (length > 0) codes[symbol] = nextCode[length]++
            }
            return codes
        }

        /** Bit-by-bit canonical decoder; simple and fast enough for payload sizes here. */
        class Decoder(
            lengths: IntArray,
        ) {
            private val counts: IntArray
            private val symbolsByCode: IntArray
            private val maxLength: Int

            init {
                maxLength = lengths.max()
                if (maxLength == 0) throw CompressionException("empty Huffman alphabet")
                counts = IntArray(maxLength + 1)
                for (length in lengths) if (length > 0) counts[length]++
                val offsets = IntArray(maxLength + 1)
                for (bits in 1 until maxLength) offsets[bits + 1] = offsets[bits] + counts[bits]
                symbolsByCode = IntArray(lengths.count { it > 0 })
                for (symbol in lengths.indices) {
                    val length = lengths[symbol]
                    if (length > 0) symbolsByCode[offsets[length]++] = symbol
                }
            }

            fun decode(bits: BitReader): Int {
                var code = 0
                var first = 0
                var index = 0
                for (length in 1..maxLength) {
                    code = (code shl 1) or bits.readBit()
                    val count = counts[length]
                    if (code - first < count) return symbolsByCode[index + (code - first)]
                    index += count
                    first = (first + count) shl 1
                }
                throw CompressionException("invalid Huffman code in stream")
            }
        }
    }
}

/**
 * Integer-sequence codecs for ECS snapshots and input logs: zigzag varints
 * with optional delta and frame-of-reference packing. All formats are
 * self-delimiting and decode exactly or throw [CompressionException].
 */
public object IntSequenceCodec {
    /** Zigzag + unsigned LEB128 for each value. */
    public fun encodeVarints(values: IntArray): ByteArray {
        val out = ArrayList<Byte>(values.size + 8)
        for (value in values) writeUleb128(out, zigzagEncode(value).toLong())
        return out.toByteArray()
    }

    /** Inverse of [encodeVarints]; [count] values are read. */
    public fun decodeVarints(
        data: ByteArray,
        count: Int,
    ): IntArray {
        val cursor = intArrayOf(0)
        return IntArray(count) { zigzagDecode(readUleb128(data, cursor).toInt()) }
    }

    /** Delta encoding: first value raw, then differences, all zigzag varints. */
    public fun encodeDeltas(values: IntArray): ByteArray {
        if (values.isEmpty()) return ByteArray(0)
        val deltas = IntArray(values.size)
        deltas[0] = values[0]
        for (i in 1 until values.size) deltas[i] = values[i] - values[i - 1]
        return encodeVarints(deltas)
    }

    /** Inverse of [encodeDeltas]. */
    public fun decodeDeltas(
        data: ByteArray,
        count: Int,
    ): IntArray {
        val deltas = decodeVarints(data, count)
        for (i in 1 until deltas.size) deltas[i] += deltas[i - 1]
        return deltas
    }

    /**
     * Frame-of-reference bit packing: stores the minimum once, then each
     * offset in the smallest fixed bit width that covers the range. Ideal for
     * entity ids and quantized positions inside a snapshot chunk.
     */
    public fun encodeFrameOfReference(values: IntArray): ByteArray {
        val out = ArrayList<Byte>()
        writeUleb128(out, values.size.toLong())
        if (values.isEmpty()) return out.toByteArray()
        val minimum = values.min()
        val maximum = values.max()
        writeUleb128(out, zigzagEncode(minimum).toLong())
        val range = (maximum.toLong() - minimum.toLong())
        val bitWidth = if (range == 0L) 0 else 64 - range.countLeadingZeroBits()
        out.add(bitWidth.toByte())
        var accumulator = 0L
        var accumulatorBits = 0
        for (value in values) {
            if (bitWidth == 0) break
            accumulator = accumulator or ((value.toLong() - minimum.toLong()) shl accumulatorBits)
            accumulatorBits += bitWidth
            while (accumulatorBits >= 8) {
                out.add((accumulator and 0xFF).toByte())
                accumulator = accumulator ushr 8
                accumulatorBits -= 8
            }
        }
        if (accumulatorBits > 0) out.add((accumulator and 0xFF).toByte())
        return out.toByteArray()
    }

    /** Inverse of [encodeFrameOfReference]; the count is read from the header. */
    public fun decodeFrameOfReference(data: ByteArray): IntArray {
        val cursor = intArrayOf(0)
        val count = readUleb128(data, cursor).toInt()
        if (count == 0) return IntArray(0)
        if (count < 0 || count > 100_000_000) throw CompressionException("implausible element count $count")
        val minimum = zigzagDecode(readUleb128(data, cursor).toInt())
        if (cursor[0] >= data.size) throw CompressionException("truncated frame-of-reference header")
        val bitWidth = data[cursor[0]++].toInt() and 0xFF
        if (bitWidth > 32) throw CompressionException("invalid bit width $bitWidth")
        val values = IntArray(count)
        var accumulator = 0L
        var accumulatorBits = 0
        val mask = if (bitWidth == 32) 0xFFFF_FFFFL else (1L shl bitWidth) - 1
        for (i in 0 until count) {
            while (accumulatorBits < bitWidth) {
                if (cursor[0] >= data.size) throw CompressionException("truncated frame-of-reference payload")
                accumulator = accumulator or ((data[cursor[0]++].toLong() and 0xFF) shl accumulatorBits)
                accumulatorBits += 8
            }
            values[i] = minimum + (accumulator and mask).toInt()
            accumulator = accumulator ushr bitWidth
            accumulatorBits -= bitWidth
        }
        return values
    }

    /** Run-length encoding for byte planes (masks, tile maps): (count, value) varint pairs. */
    public fun encodeRunLength(data: ByteArray): ByteArray {
        val out = ArrayList<Byte>()
        var index = 0
        while (index < data.size) {
            var run = 1
            while (index + run < data.size && data[index + run] == data[index] && run < Int.MAX_VALUE) run++
            writeUleb128(out, run.toLong())
            out.add(data[index])
            index += run
        }
        return out.toByteArray()
    }

    /** Inverse of [encodeRunLength], producing exactly [expectedSize] bytes. */
    public fun decodeRunLength(
        data: ByteArray,
        expectedSize: Int,
    ): ByteArray {
        val out = ByteArray(expectedSize)
        val cursor = intArrayOf(0)
        var written = 0
        while (written < expectedSize) {
            val run = readUleb128(data, cursor)
            if (run <= 0 || written + run > expectedSize) throw CompressionException("run length $run overruns output")
            if (cursor[0] >= data.size) throw CompressionException("truncated run-length stream")
            val value = data[cursor[0]++]
            out.fill(value, written, (written + run).toInt())
            written += run.toInt()
        }
        return out
    }

    private fun zigzagEncode(value: Int): Int = (value shl 1) xor (value shr 31)

    private fun zigzagDecode(value: Int): Int = (value ushr 1) xor -(value and 1)

    private fun writeUleb128(
        out: MutableList<Byte>,
        value: Long,
    ) {
        var remaining = value
        while (true) {
            val low = (remaining and 0x7F).toInt()
            remaining = remaining ushr 7
            if (remaining == 0L) {
                out.add(low.toByte())
                return
            }
            out.add((low or 0x80).toByte())
        }
    }

    private fun readUleb128(
        data: ByteArray,
        cursor: IntArray,
    ): Long {
        var result = 0L
        var shift = 0
        while (true) {
            if (cursor[0] >= data.size) throw CompressionException("truncated varint")
            val byte = data[cursor[0]++].toInt() and 0xFF
            result = result or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return result
            shift += 7
            if (shift > 63) throw CompressionException("varint too large")
        }
    }

    private fun MutableList<Byte>.toByteArray(): ByteArray = ByteArray(size) { this[it] }
}

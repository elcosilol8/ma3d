package dev.ma3d.assets

import kotlin.math.max
import kotlin.math.min

/**
 * Match-finding Zstandard encoder (RFC 8878), the compression half of
 * the interop pair whose decoder lives in [Zstd].
 *
 * What it emits, per block of at most 128 KiB regenerated:
 * - hash-chain match search (4-byte hash, lazy evaluation, repeat
 *   offset candidates) producing literal/match sequences,
 * - literals as raw, RLE, or Huffman-coded with direct weights
 *   (1-stream below 256 literals, 4-stream with jump table above),
 *   whichever is smallest,
 * - sequences with FSE-described LL/OF/ML tables (normalized counts
 *   written as NCount table descriptions, including the zero-count
 *   repeat flags), or RLE table mode when a stream uses one code.
 *
 * Frames are single-segment with an explicit content size and an
 * optional xxHash64 content checksum, so any reference decoder reads
 * them; Wave8ZstdTest round-trips through [Zstd] and the frames
 * were verified against the reference `zstd` CLI during development.
 *
 * Honest limits: no dictionary support, no window larger than the
 * content (single segment), Huffman literals only when the alphabet
 * fits direct weights (largest literal byte <= 128), and the match
 * search is a good hash chain, not an optimal parser. Levels map to
 * search effort only.
 */
public object ZstdEncoder {
    private const val MAGIC: Int = 0xFD2FB528.toInt()
    private const val MAX_BLOCK_SIZE: Int = 128 * 1024
    private const val MIN_MATCH: Int = 4
    private const val HASH_BITS: Int = 15
    private const val HASH_SIZE: Int = 1 shl HASH_BITS

    // Literal-length and match-length code tables (RFC 8878 3.1.1.3.2).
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

    /** Search effort per level: hash-chain candidates examined. */
    private fun maxChain(level: Int): Int =
        when {
            level <= 1 -> 4
            level <= 3 -> 16
            level <= 6 -> 64
            level <= 9 -> 256
            level <= 13 -> 1024
            level <= 16 -> 4096
            else -> 16384
        }

    /**
     * Compresses [data] into one Zstd frame. [level] (1..19) trades
     * search effort for ratio; [checksum] appends the xxHash64 content
     * checksum reference decoders verify.
     */
    public fun compress(
        data: ByteArray,
        level: Int = 3,
        checksum: Boolean = true,
    ): ByteArray {
        require(level in 1..19) { "zstd level must be in 1..19, was $level" }
        val out = ByteSink(data.size / 2 + 64)
        out.putU32(MAGIC)
        // Descriptor: FCS flag 3 (8-byte content size), single segment.
        out.put((3 shl 6) or (1 shl 5) or (if (checksum) 1 shl 2 else 0))
        out.putU64(data.size.toLong())
        if (data.isEmpty()) {
            out.put(1) // last block, raw, size 0
            out.put(0)
            out.put(0)
        }
        val matcher = Matcher(data, maxChain(level))
        var offset = 0
        while (offset < data.size) {
            val blockLength = min(MAX_BLOCK_SIZE, data.size - offset)
            val last = offset + blockLength == data.size
            val block = compressBlock(data, offset, blockLength, matcher)
            val useRaw = block.size >= blockLength
            val payload = if (useRaw) data.copyOfRange(offset, offset + blockLength) else block
            val type = if (useRaw) 0 else 2
            val header = (payload.size shl 3) or (type shl 1) or (if (last) 1 else 0)
            out.put(header)
            out.put(header ushr 8)
            out.put(header ushr 16)
            out.putBytes(payload)
            offset += blockLength
        }
        if (checksum) {
            out.putU32((XxHash64.hash(data) and 0xFFFFFFFFL).toInt())
        }
        return out.toByteArray()
    }

    /** Upper bound on [compress] output size for [dataSize] input bytes. */
    public fun maxCompressedSize(dataSize: Int): Int {
        require(dataSize >= 0) { "dataSize must be >= 0" }
        val blocks = max(1, (dataSize + MAX_BLOCK_SIZE - 1) / MAX_BLOCK_SIZE)
        return dataSize + blocks * 3 + 32
    }

    // ------------------------------------------------------------------
    // Block compression
    // ------------------------------------------------------------------

    private class Sequence(
        val literalLength: Int,
        val matchLength: Int,
        val offset: Int,
    )

    private fun compressBlock(
        data: ByteArray,
        start: Int,
        length: Int,
        matcher: Matcher,
    ): ByteArray {
        val end = start + length
        val sequences = mutableListOf<Sequence>()
        val literals = ByteSink(length)
        var anchor = start
        var position = start
        // Repeat offsets carried across the whole frame, as the
        // decoder tracks them; the matcher only proposes offsets, the
        // repeat encoding is chosen when sequences are written. The
        // matcher needs the current repeat[0] to test cheap matches.
        while (position < end) {
            val match = matcher.findMatch(position, end, matcher.repeatOffset)
            if (match == null) {
                matcher.insert(position)
                position++
                continue
            }
            // Lazy evaluation: a longer match one byte later usually
            // wins over taking this one now.
            if (position + 1 < end && match.length < 128) {
                matcher.insert(position)
                val next = matcher.findMatch(position + 1, end, matcher.repeatOffset)
                if (next != null && next.length > match.length + 1) {
                    position++
                    continue
                }
            }
            val literalLength = position - anchor
            literals.putBytes(data, anchor, literalLength)
            sequences += Sequence(literalLength, match.length, match.offset)
            matcher.noteMatch(match.offset)
            // Index the matched region sparsely: every position for
            // short matches, strided for long ones.
            val stride = if (match.length > 64) 8 else 1
            var index = position
            while (index < position + match.length) {
                matcher.insert(index)
                index += stride
            }
            position += match.length
            anchor = position
        }
        literals.putBytes(data, anchor, end - anchor)
        val literalBytes = literals.toByteArray()
        val literalsSection = encodeLiterals(literalBytes)
        val sequenceSection = encodeSequences(sequences)
        val out = ByteSink(literalsSection.size + sequenceSection.size)
        out.putBytes(literalsSection)
        out.putBytes(sequenceSection)
        return out.toByteArray()
    }

    /** Hash-chain matcher over the whole input (offsets may cross blocks). */
    private class Matcher(
        private val data: ByteArray,
        private val maxChain: Int,
    ) {
        private val head: IntArray = IntArray(HASH_SIZE) { -1 }
        private val previous: IntArray = IntArray(data.size) { -1 }

        /** Most recent match offset, for repeat-offset candidates. */
        var repeatOffset: Int = 1
            private set

        fun noteMatch(offset: Int) {
            repeatOffset = offset
        }

        private fun hash(position: Int): Int {
            val value =
                (data[position].toInt() and 0xFF) or
                    ((data[position + 1].toInt() and 0xFF) shl 8) or
                    ((data[position + 2].toInt() and 0xFF) shl 16) or
                    ((data[position + 3].toInt() and 0xFF) shl 24)
            return (value * -1640531527) ushr (32 - HASH_BITS)
        }

        fun insert(position: Int) {
            if (position + MIN_MATCH > data.size) return
            val bucket = hash(position)
            previous[position] = head[bucket]
            head[bucket] = position
        }

        class Match(
            val length: Int,
            val offset: Int,
        )

        fun findMatch(
            position: Int,
            end: Int,
            repeat: Int,
        ): Match? {
            if (position + MIN_MATCH > end) return null
            var bestLength = MIN_MATCH - 1
            var bestOffset = 0
            // Repeat-offset match: cheapest to encode, check first.
            if (repeat in 1..position) {
                val length = matchLength(position, position - repeat, end)
                if (length >= MIN_MATCH) {
                    bestLength = length
                    bestOffset = repeat
                }
            }
            var candidate = head[hash(position)]
            var chain = maxChain
            while (candidate >= 0 && chain-- > 0) {
                val offset = position - candidate
                if (offset <= 0) break
                // Quick reject on the byte that would extend the best.
                if (position + bestLength < end &&
                    data[candidate + bestLength] == data[position + bestLength]
                ) {
                    val length = matchLength(position, candidate, end)
                    if (length > bestLength) {
                        bestLength = length
                        bestOffset = offset
                        if (position + bestLength >= end) break
                    }
                }
                candidate = previous[candidate]
            }
            return if (bestLength >= MIN_MATCH) Match(bestLength, bestOffset) else null
        }

        private fun matchLength(
            position: Int,
            candidate: Int,
            end: Int,
        ): Int {
            var length = 0
            while (position + length < end && data[candidate + length] == data[position + length]) {
                length++
            }
            return length
        }
    }

    // ------------------------------------------------------------------
    // Literals section
    // ------------------------------------------------------------------

    private fun encodeLiterals(literals: ByteArray): ByteArray {
        if (literals.isEmpty()) {
            // Raw literals, size 0 (size format 0, one header byte).
            return byteArrayOf(0)
        }
        val raw = literalsHeader(type = 0, regenerated = literals.size, compressed = literals.size) + literals
        // RLE literals when every byte is the same.
        if (literals.all { it == literals[0] }) {
            val rle = literalsHeader(type = 1, regenerated = literals.size, compressed = 1)
            return rle + byteArrayOf(literals[0])
        }
        val huffman = encodeHuffmanLiterals(literals)
        return if (huffman != null && huffman.size < raw.size) huffman else raw
    }

    private fun literalsHeader(
        type: Int,
        regenerated: Int,
        compressed: Int,
    ): ByteArray {
        if (type == 0 || type == 1) {
            return when {
                regenerated < 32 -> byteArrayOf((type or (regenerated shl 3)).toByte())
                regenerated < 4096 ->
                    byteArrayOf(
                        (type or (1 shl 2) or ((regenerated and 0xF) shl 4)).toByte(),
                        (regenerated ushr 4).toByte(),
                    )
                else ->
                    byteArrayOf(
                        (type or (3 shl 2) or ((regenerated and 0xF) shl 4)).toByte(),
                        (regenerated ushr 4).toByte(),
                        (regenerated ushr 12).toByte(),
                    )
            }
        }
        // Huffman / treeless: size formats carry both sizes.
        return when {
            regenerated < 1024 && compressed < 1024 -> {
                val value = type or (regenerated shl 4) or (compressed shl 14)
                byteArrayOf(value.toByte(), (value ushr 8).toByte(), (value ushr 16).toByte())
            }
            regenerated < 16384 && compressed < 16384 -> {
                val value = type or (2 shl 2) or (regenerated shl 4) or (compressed shl 18)
                byteArrayOf(
                    value.toByte(),
                    (value ushr 8).toByte(),
                    (value ushr 16).toByte(),
                    (value ushr 24).toByte(),
                )
            }
            else -> {
                val value =
                    type.toLong() or (3L shl 2) or (regenerated.toLong() shl 4) or
                        (compressed.toLong() shl 22)
                ByteArray(5) { (value ushr (8 * it)).toByte() }
            }
        }
    }

    /**
     * Huffman literals with direct weights, or null when the alphabet
     * does not fit (largest byte > 128, or a single distinct byte,
     * which RLE already covers better).
     */
    private fun encodeHuffmanLiterals(literals: ByteArray): ByteArray? {
        val frequencies = IntArray(256)
        var maxSymbol = 0
        var distinct = 0
        for (byte in literals) {
            val symbol = byte.toInt() and 0xFF
            if (frequencies[symbol] == 0) distinct++
            frequencies[symbol]++
            if (symbol > maxSymbol) maxSymbol = symbol
        }
        if (distinct < 2 || maxSymbol > 128) return null
        val lengths = huffmanLengths(frequencies, maxLength = 11)
        val maxBits = lengths.max()
        // Weights for symbols below the largest; the largest symbol is
        // the inferred one the decoder reconstructs from completeness.
        val encodedCount = maxSymbol
        val tree = ByteSink(encodedCount / 2 + 2)
        tree.put(encodedCount + 127)
        var index = 0
        while (index < encodedCount) {
            val high = if (lengths[index] > 0) maxBits + 1 - lengths[index] else 0
            val low =
                if (index + 1 < encodedCount && lengths[index + 1] > 0) {
                    maxBits + 1 - lengths[index + 1]
                } else {
                    0
                }
            tree.put((high shl 4) or low)
            index += 2
        }
        val codes = huffmanCodes(lengths, maxBits)
        val streams: ByteArray
        if (literals.size >= 256) {
            // Four streams, each covering ceil(size/4) literals except
            // the last; jump table holds the first three stream sizes.
            val perStream = (literals.size + 3) / 4
            val parts = ArrayList<ByteArray>(4)
            var offset = 0
            for (stream in 0 until 4) {
                val count = if (stream < 3) perStream else literals.size - offset
                parts += huffmanStream(literals, offset, count, codes, lengths)
                offset += count
            }
            val sink = ByteSink(parts.sumOf { it.size } + 6)
            for (stream in 0 until 3) {
                sink.put(parts[stream].size)
                sink.put(parts[stream].size ushr 8)
            }
            for (part in parts) sink.putBytes(part)
            streams = sink.toByteArray()
        } else {
            streams = huffmanStream(literals, 0, literals.size, codes, lengths)
        }
        val body = tree.toByteArray() + streams
        return literalsHeader(type = 2, regenerated = literals.size, compressed = body.size) + body
    }

    /**
     * Canonical codes as the decoder assigns them: by increasing
     * length, larger symbols first within a length, complemented
     * within the length (shortest code is all ones).
     */
    private fun huffmanCodes(
        lengths: IntArray,
        maxBits: Int,
    ): IntArray {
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
        return codes
    }

    private fun huffmanStream(
        literals: ByteArray,
        offset: Int,
        count: Int,
        codes: IntArray,
        lengths: IntArray,
    ): ByteArray {
        val bits = BitList(count * 4)
        for (i in 0 until count) {
            val symbol = literals[offset + i].toInt() and 0xFF
            bits.add(codes[symbol], lengths[symbol])
        }
        return bits.toReverseStream()
    }

    /** Length-limited Huffman code lengths via package-merge. */
    private fun huffmanLengths(
        frequencies: IntArray,
        maxLength: Int,
    ): IntArray {
        val lengths = IntArray(256)
        val symbols = (0 until 256).filter { frequencies[it] > 0 }
        if (symbols.size == 1) {
            lengths[symbols[0]] = 1
            return lengths
        }

        // Package-merge: repeatedly package pairs of the smallest
        // weights; a symbol's code length is how many packages it
        // appears in across the maxLength rounds.
        class Node(
            val weight: Long,
            val members: List<Int>,
        )
        val leaves = symbols.map { Node(frequencies[it].toLong(), listOf(it)) }.sortedBy { it.weight }
        var current = leaves
        repeat(maxLength - 1) {
            val packaged = mutableListOf<Node>()
            var index = 0
            while (index + 1 < current.size) {
                packaged +=
                    Node(
                        current[index].weight + current[index + 1].weight,
                        current[index].members + current[index + 1].members,
                    )
                index += 2
            }
            current = (leaves + packaged).sortedBy { it.weight }
        }
        // The first 2*symbols-2 items of the final list give lengths.
        val take = min(current.size, 2 * symbols.size - 2)
        for (item in 0 until take) {
            for (symbol in current[item].members) {
                lengths[symbol]++
            }
        }
        return lengths
    }

    // ------------------------------------------------------------------
    // Sequence section
    // ------------------------------------------------------------------

    private fun encodeSequences(sequences: List<Sequence>): ByteArray {
        if (sequences.isEmpty()) return byteArrayOf(0)
        // Resolve repeat-offset encoding first: offsetValue 1..3 are
        // repeat codes whose meaning depends on literal length.
        val repeats = intArrayOf(1, 4, 8)
        val llCodes = IntArray(sequences.size)
        val mlCodes = IntArray(sequences.size)
        val ofCodes = IntArray(sequences.size)
        val llExtra = IntArray(sequences.size)
        val mlExtra = IntArray(sequences.size)
        val ofExtra = IntArray(sequences.size)
        for ((index, sequence) in sequences.withIndex()) {
            val offsetValue = encodeOffsetValue(sequence, repeats)
            llCodes[index] = codeFor(LL_BASE, sequence.literalLength)
            llExtra[index] = sequence.literalLength - LL_BASE[llCodes[index]]
            mlCodes[index] = codeFor(ML_BASE, sequence.matchLength)
            mlExtra[index] = sequence.matchLength - ML_BASE[mlCodes[index]]
            ofCodes[index] = 31 - Integer.numberOfLeadingZeros(offsetValue)
            ofExtra[index] = offsetValue - (1 shl ofCodes[index])
        }
        val llStream = FseStreamEncoder(llCodes, maxAccuracyLog = 9)
        val ofStream = FseStreamEncoder(ofCodes, maxAccuracyLog = 8)
        val mlStream = FseStreamEncoder(mlCodes, maxAccuracyLog = 9)
        // Decoder bit order: initial states LL, OF, ML; then per
        // sequence extra bits OF, ML, LL and state updates LL, ML, OF
        // (except after the last). Collect groups in that order; the
        // reverse stream is their exact bit reversal.
        val bits = BitList(sequences.size * 16)
        llStream.writeInitialState(bits)
        ofStream.writeInitialState(bits)
        mlStream.writeInitialState(bits)
        for (index in sequences.indices) {
            bits.add(ofExtra[index], ofCodes[index])
            bits.add(mlExtra[index], ML_EXTRA[mlCodes[index]])
            bits.add(llExtra[index], LL_EXTRA[llCodes[index]])
            if (index + 1 < sequences.size) {
                llStream.writeTransition(bits, index)
                mlStream.writeTransition(bits, index)
                ofStream.writeTransition(bits, index)
            }
        }
        val sink = ByteSink(bits.byteSize() + 64)
        when {
            sequences.size < 128 -> sink.put(sequences.size)
            sequences.size < 0x7F00 -> {
                sink.put(128 + (sequences.size ushr 8))
                sink.put(sequences.size)
            }
            else -> {
                sink.put(255)
                val value = sequences.size - 0x7F00
                sink.put(value)
                sink.put(value ushr 8)
            }
        }
        sink.put((llStream.mode shl 6) or (ofStream.mode shl 4) or (mlStream.mode shl 2))
        // Table descriptions are stored LL, OF, ML.
        llStream.writeDescription(sink)
        ofStream.writeDescription(sink)
        mlStream.writeDescription(sink)
        sink.putBytes(bits.toReverseStream())
        return sink.toByteArray()
    }

    private fun codeFor(
        base: IntArray,
        value: Int,
    ): Int {
        var code = base.size - 1
        while (code > 0 && base[code] > value) code--
        return code
    }

    /**
     * Chooses the offset value for [sequence] and updates [repeats]
     * exactly as the decoder does, preferring repeat codes.
     */
    private fun encodeOffsetValue(
        sequence: Sequence,
        repeats: IntArray,
    ): Int {
        val offset = sequence.offset
        val literalLength = sequence.literalLength
        val value: Int
        when {
            literalLength > 0 && offset == repeats[0] -> value = 1
            literalLength > 0 && offset == repeats[1] -> value = 2
            literalLength > 0 && offset == repeats[2] -> value = 3
            literalLength == 0 && offset == repeats[1] -> value = 1
            literalLength == 0 && offset == repeats[2] -> value = 2
            literalLength == 0 && offset == repeats[0] - 1 && offset > 0 -> value = 3
            literalLength == 0 && repeats[0] == 1 && offset == repeats[0] + 1 -> value = 3
            else -> value = offset + 3
        }
        updateRepeats(repeats, value, literalLength, offset)
        return value
    }

    /** Mirrors the decoder's repeat-offset bookkeeping after a sequence. */
    private fun updateRepeats(
        repeats: IntArray,
        value: Int,
        literalLength: Int,
        offset: Int,
    ) {
        when {
            value > 3 || (value == 3 && literalLength == 0) -> {
                repeats[2] = repeats[1]
                repeats[1] = repeats[0]
                repeats[0] = offset
            }
            else -> {
                val index = value - 1 + if (literalLength == 0) 1 else 0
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
    }

    /**
     * FSE encoding of one code stream. Builds the same decoding table
     * the decoder builds, then walks the codes backwards choosing, for
     * each position, the predecessor state whose transition range
     * contains the following state — the ranges of one symbol partition
     * the state space, so the predecessor is unique.
     */
    private class FseStreamEncoder(
        private val codes: IntArray,
        maxAccuracyLog: Int,
    ) {
        val mode: Int
        private val accuracyLog: Int
        private val counts: IntArray
        private val states: IntArray
        private val transitionBits: IntArray
        private val transitionValues: IntArray

        init {
            val maxSymbol = codes.max()
            val frequencies = IntArray(maxSymbol + 1)
            for (code in codes) frequencies[code]++
            val distinct = frequencies.count { it > 0 }
            if (distinct == 1) {
                mode = 1 // RLE symbol
                accuracyLog = 0
                counts = intArrayOf()
                states = IntArray(codes.size)
                transitionBits = IntArray(codes.size)
                transitionValues = IntArray(codes.size)
            } else {
                mode = 2 // FSE-described table
                var log = 5
                while (log < maxAccuracyLog && (1 shl log) < codes.size) log++
                while ((1 shl log) < distinct) log++
                accuracyLog = log
                counts = normalizeCounts(frequencies, 1 shl log)
                val table = DecodeTable(counts, log)
                states = IntArray(codes.size)
                transitionBits = IntArray(codes.size)
                transitionValues = IntArray(codes.size)
                // Final state: any state carrying the last code.
                var current = table.firstStateOf(codes[codes.size - 1])
                states[codes.size - 1] = current
                for (index in codes.size - 2 downTo 0) {
                    val predecessor = table.predecessor(codes[index], current)
                    states[index] = predecessor.state
                    transitionBits[index] = predecessor.bits
                    transitionValues[index] = predecessor.value
                    current = predecessor.state
                }
            }
        }

        fun writeInitialState(bits: BitList) {
            if (mode == 2) bits.add(states[0], accuracyLog)
        }

        fun writeTransition(
            bits: BitList,
            index: Int,
        ) {
            if (mode == 2) bits.add(transitionValues[index], transitionBits[index])
        }

        fun writeDescription(sink: ByteSink) {
            if (mode == 1) {
                sink.put(codes[0])
                return
            }
            sink.putBytes(writeNCount(counts, accuracyLog))
        }

        /** Scales frequencies to normalized counts summing to [size]. */
        private fun normalizeCounts(
            frequencies: IntArray,
            size: Int,
        ): IntArray {
            val total = frequencies.sum()
            val counts = IntArray(frequencies.size)
            var assigned = 0
            for (symbol in frequencies.indices) {
                if (frequencies[symbol] == 0) continue
                counts[symbol] = max(1, (frequencies[symbol].toLong() * size / total).toInt())
                assigned += counts[symbol]
            }
            // Fix the sum on the most frequent symbols, never below 1
            // for a symbol that occurs.
            val byFrequency = frequencies.indices.sortedByDescending { frequencies[it] }
            var cursor = 0
            while (assigned < size) {
                counts[byFrequency[cursor % byFrequency.size]]++
                assigned++
                cursor++
            }
            cursor = 0
            while (assigned > size) {
                val symbol = byFrequency[cursor % byFrequency.size]
                if (counts[symbol] > 1) {
                    counts[symbol]--
                    assigned--
                }
                cursor++
                check(cursor < 100000) { "cannot normalize FSE counts" }
            }
            return counts
        }

        /**
         * Writes an NCount table description: accuracy log, then per
         * symbol a count encoded against the shrinking remaining /
         * threshold pair, with 2-bit repeat flags after zero counts.
         * Mirror image of the decoder's reader.
         */
        private fun writeNCount(
            counts: IntArray,
            accuracyLog: Int,
        ): ByteArray {
            val writer = ForwardBitWriter()
            writer.write(accuracyLog - 5, 4)
            var remaining = (1 shl accuracyLog) + 1
            var threshold = 1 shl accuracyLog
            var nbBits = accuracyLog + 1
            var symbol = 0
            while (remaining > 1 && symbol < counts.size) {
                val count = counts[symbol]
                val maxValue = 2 * threshold - 1 - remaining
                var value = count + 1
                if (value >= threshold) value += maxValue
                if (value < maxValue) {
                    writer.write(value, nbBits - 1)
                } else {
                    writer.write(value, nbBits)
                }
                remaining -= kotlin.math.abs(count)
                while (remaining < threshold && threshold > 1) {
                    threshold = threshold ushr 1
                    nbBits--
                }
                symbol++
                if (count == 0) {
                    // Additional consecutive zero counts ride in the
                    // repeat flag, three at a time.
                    var additional = 0
                    while (symbol + additional < counts.size && counts[symbol + additional] == 0) {
                        additional++
                    }
                    var left = additional
                    while (left >= 3) {
                        writer.write(3, 2)
                        left -= 3
                    }
                    writer.write(left, 2)
                    symbol += additional
                }
            }
            return writer.toByteArray()
        }
    }

    /** The decoder's FSE table, rebuilt for predecessor search. */
    private class DecodeTable(
        counts: IntArray,
        accuracyLog: Int,
    ) {
        private val size: Int = 1 shl accuracyLog
        private val symbols: IntArray = IntArray(size)
        private val nbBits: IntArray = IntArray(size)
        private val baselines: IntArray = IntArray(size)
        private val predecessorState: Array<IntArray>
        private val predecessorBits: Array<IntArray>
        private val predecessorValue: Array<IntArray>

        class Predecessor(
            val state: Int,
            val bits: Int,
            val value: Int,
        )

        init {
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
                repeat(max(0, counts[symbol])) {
                    while (position > highThreshold) {
                        position = (position + step) and mask
                    }
                    symbols[position] = symbol
                    position = (position + step) and mask
                }
            }
            for (state in 0 until size) {
                val symbol = symbols[state]
                val nextState = symbolNext[symbol]++
                val bits = accuracyLog - (31 - Integer.numberOfLeadingZeros(nextState))
                nbBits[state] = bits
                baselines[state] = (nextState shl bits) - size
            }
            predecessorState = Array(counts.size) { IntArray(size) { -1 } }
            predecessorBits = Array(counts.size) { IntArray(size) }
            predecessorValue = Array(counts.size) { IntArray(size) }
            for (state in 0 until size) {
                val symbol = symbols[state]
                val range = 1 shl nbBits[state]
                for (value in 0 until range) {
                    val next = baselines[state] + value
                    predecessorState[symbol][next] = state
                    predecessorBits[symbol][next] = nbBits[state]
                    predecessorValue[symbol][next] = value
                }
            }
        }

        fun firstStateOf(symbol: Int): Int {
            for (state in 0 until size) {
                if (symbols[state] == symbol) return state
            }
            throw IllegalStateException("no FSE state for symbol $symbol")
        }

        fun predecessor(
            symbol: Int,
            nextState: Int,
        ): Predecessor {
            val state = predecessorState[symbol][nextState]
            check(state >= 0) { "no FSE predecessor for symbol $symbol into state $nextState" }
            return Predecessor(state, predecessorBits[symbol][nextState], predecessorValue[symbol][nextState])
        }
    }

    // ------------------------------------------------------------------
    // Bit and byte sinks
    // ------------------------------------------------------------------

    /**
     * Bits in decoder-read order. A reverse bitstream is the exact
     * reversal of that order plus a sentinel bit, packed LSB-first.
     */
    private class BitList(
        capacity: Int,
    ) {
        private var bits: BooleanArray = BooleanArray(max(64, capacity))
        private var size: Int = 0

        fun add(
            value: Int,
            count: Int,
        ) {
            if (size + count > bits.size) {
                bits = bits.copyOf(max(bits.size * 2, size + count))
            }
            for (shift in count - 1 downTo 0) {
                bits[size++] = ((value ushr shift) and 1) == 1
            }
        }

        fun byteSize(): Int = (size + 8) / 8

        fun toReverseStream(): ByteArray {
            // Forward bits = reversed decoder bits, then sentinel 1.
            val totalBits = size + 1
            val out = ByteArray((totalBits + 7) / 8)
            for (index in 0 until size) {
                if (bits[size - 1 - index]) {
                    out[index / 8] = (out[index / 8].toInt() or (1 shl (index % 8))).toByte()
                }
            }
            out[size / 8] = (out[size / 8].toInt() or (1 shl (size % 8))).toByte()
            return out
        }
    }

    /** Forward LSB-first bit writer (NCount descriptions). */
    private class ForwardBitWriter {
        private val bytes = mutableListOf<Byte>()
        private var current: Int = 0
        private var filled: Int = 0

        fun write(
            value: Int,
            count: Int,
        ) {
            for (shift in 0 until count) {
                if (((value ushr shift) and 1) == 1) {
                    current = current or (1 shl filled)
                }
                filled++
                if (filled == 8) {
                    bytes += current.toByte()
                    current = 0
                    filled = 0
                }
            }
        }

        fun toByteArray(): ByteArray {
            val out = ByteArray(bytes.size + if (filled > 0) 1 else 0)
            for ((index, byte) in bytes.withIndex()) out[index] = byte
            if (filled > 0) out[bytes.size] = current.toByte()
            return out
        }
    }

    private class ByteSink(
        capacity: Int,
    ) {
        private var buffer: ByteArray = ByteArray(max(64, capacity))
        private var size: Int = 0

        private fun ensure(extra: Int) {
            if (size + extra > buffer.size) {
                buffer = buffer.copyOf(max(buffer.size * 2, size + extra))
            }
        }

        fun put(value: Int) {
            ensure(1)
            buffer[size++] = value.toByte()
        }

        fun putU32(value: Int) {
            for (shift in 0..24 step 8) put(value ushr shift)
        }

        fun putU64(value: Long) {
            for (shift in 0..56 step 8) put((value ushr shift).toInt())
        }

        fun putBytes(bytes: ByteArray) {
            ensure(bytes.size)
            bytes.copyInto(buffer, size)
            size += bytes.size
        }

        fun putBytes(
            bytes: ByteArray,
            offset: Int,
            length: Int,
        ) {
            ensure(length)
            bytes.copyInto(buffer, size, offset, offset + length)
            size += length
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }
}

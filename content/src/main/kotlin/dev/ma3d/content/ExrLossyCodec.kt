package dev.ma3d.content

import dev.ma3d.assets.Deflate
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * OpenEXR lossy scanline compressions PXR24, B44 and B44A, plus a
 * unified scanline reader/writer covering every compression the
 * cooker supports.
 *
 * The chunk formats were derived from, and are verified against,
 * reference files written by the OpenEXR library (see
 * Wave9ExrTest, whose embedded fixtures come from OpenEXR 3.5):
 *
 * PXR24 (16 lines per chunk): each scanline, each channel in
 * alphabetical order, is converted to integers — FLOAT channels to
 * 24 bits by rounding the low mantissa byte away, HALF to 16 bits,
 * UINT stays 32 bits — then stored as integer differences from the
 * previous sample in the row, split into byte planes from most to
 * least significant byte, and zlib-compressed. When the compressed
 * chunk would not be smaller than the raw scanline layout, the raw
 * layout is stored instead (the decoder tells them apart by size,
 * exactly like the reference implementation).
 *
 * B44/B44A (32 lines per chunk): HALF channels are packed in 4x4
 * blocks, 14 bytes per block (3 bytes for a flat B44A block). The
 * first sample is stored as its sign-biased half bits, big-endian;
 * the other fifteen are 6-bit quantized differences against the
 * left neighbour (above neighbour in the first column), visited
 * column by column, centred on 32, with a shared 6-bit shift.
 * FLOAT and UINT channels are stored raw after the half blocks of
 * the preceding channels. A chunk that would not shrink is stored
 * in the raw scanline layout.
 *
 * DWAA/DWAB are deliberately not decoded here: they need the full
 * DCT + Huffman pipeline of the reference library, and pretending
 * otherwise would corrupt HDR data silently. [read] rejects them
 * with a named error.
 */
public object ExrLossyCodec {
    private const val MAGIC: Int = 0x01312F76
    private const val TILED_FLAG: Int = 0x200

    /** Compressions [read] and [write] handle end to end. */
    public val supported: Set<ExrCompression> =
        setOf(
            ExrCompression.NONE,
            ExrCompression.RLE,
            ExrCompression.ZIPS,
            ExrCompression.ZIP,
            ExrCompression.PIZ,
            ExrCompression.PXR24,
            ExrCompression.B44,
            ExrCompression.B44A,
        )

    /**
     * Reads a scanline EXR of any supported compression. Tiled
     * files and the lossless/PIZ paths delegate to
     * [ExrTiledCodec.readAny]; PXR24/B44/B44A decode here.
     */
    public fun read(bytes: ByteArray): ExrImage {
        val header = parseHeader(bytes)
        return when {
            header.tiled -> ExrTiledCodec.readAny(bytes)
            header.compression == ExrCompression.PXR24 ||
                header.compression == ExrCompression.B44 ||
                header.compression == ExrCompression.B44A -> readLossy(bytes, header)
            header.compression == ExrCompression.DWAA || header.compression == ExrCompression.DWAB ->
                throw ImportException(
                    "EXR compression ${header.compression} (DWA) is not decoded by the cooker; " +
                        "re-export the asset as PIZ, ZIP, PXR24 or B44",
                )
            else -> ExrTiledCodec.readAny(bytes)
        }
    }

    /**
     * Writes a scanline EXR. [channels] maps channel names to
     * row-major samples; [pixelTypes] picks the stored type per
     * channel (HALF by default). Channel sampling is 1x1: the
     * writer is for cooked textures, and subsampled authoring
     * belongs to the DCC.
     */
    public fun write(
        width: Int,
        height: Int,
        channels: Map<String, FloatArray>,
        compression: ExrCompression = ExrCompression.PXR24,
        pixelTypes: Map<String, ExrPixelType> = emptyMap(),
    ): ByteArray {
        require(width > 0 && height > 0) { "EXR dimensions must be positive" }
        require(channels.isNotEmpty()) { "EXR needs at least one channel" }
        require(compression in supported) { "cooker does not write EXR compression $compression" }
        for ((name, data) in channels) {
            require(data.size == width * height) { "EXR channel '$name' size ${data.size} != ${width * height}" }
        }
        if (compression == ExrCompression.PIZ) {
            val image =
                ExrImage(
                    width = width,
                    height = height,
                    channels = channels.keys.sorted().map { ExrChannel(it, pixelTypes[it] ?: ExrPixelType.HALF) },
                    channelData = channels,
                    compression = compression,
                    attributes = emptyMap(),
                )
            return ExrTiledCodec.writeScanlinePiz(
                image,
                floatChannels = pixelTypes.values.any { it == ExrPixelType.FLOAT },
            )
        }
        val sortedChannels =
            channels.keys.sorted().map { name -> ExrChannel(name, pixelTypes[name] ?: ExrPixelType.HALF) }
        val headerBytes = buildHeader(sortedChannels, compression, width, height)
        val linesPerChunk = compression.linesPerChunk
        val chunkCount = (height + linesPerChunk - 1) / linesPerChunk
        val chunks =
            (0 until chunkCount).map { chunk ->
                val firstLine = chunk * linesPerChunk
                val lineCount = min(linesPerChunk, height - firstLine)
                val packed =
                    encodeChunk(
                        channels = sortedChannels,
                        width = width,
                        minX = 0,
                        firstY = firstLine,
                        lineCount = lineCount,
                        compression = compression,
                        sample = { channel, x, y -> channels.getValue(channel.name)[y * width + x] },
                    )
                val chunkBytes = ByteArray(8 + packed.size)
                Ktx2Codec.writeU32(chunkBytes, 0, firstLine)
                Ktx2Codec.writeU32(chunkBytes, 4, packed.size)
                packed.copyInto(chunkBytes, 8)
                chunkBytes
            }
        var nextOffset = headerBytes.size + chunkCount * 8
        val out = ByteArray(nextOffset + chunks.sumOf { it.size })
        headerBytes.copyInto(out)
        for ((index, chunk) in chunks.withIndex()) {
            Ktx2Codec.writeU64(out, headerBytes.size + index * 8, nextOffset.toLong())
            chunk.copyInto(out, nextOffset)
            nextOffset += chunk.size
        }
        return out
    }

    /**
     * Encodes one chunk (without the y/size prefix) from a sample
     * source. [sample] receives the channel and absolute pixel
     * coordinates inside the data window; subsampled channels are
     * only queried at their sampled positions.
     */
    public fun encodeChunk(
        channels: List<ExrChannel>,
        width: Int,
        minX: Int,
        firstY: Int,
        lineCount: Int,
        compression: ExrCompression,
        sample: (ExrChannel, Int, Int) -> Float,
    ): ByteArray {
        val sorted = channels.sortedBy { it.name }
        val raw = rawChunk(sorted, width, minX, firstY, lineCount, sample)
        val packed =
            when (compression) {
                ExrCompression.NONE -> raw
                ExrCompression.RLE -> ExrCodec.exrRleEncode(raw)
                ExrCompression.ZIP, ExrCompression.ZIPS -> ExrCodec.exrZipEncode(raw)
                ExrCompression.PXR24 -> pxr24Encode(sorted, width, minX, firstY, lineCount, sample)
                ExrCompression.B44, ExrCompression.B44A ->
                    b44Encode(sorted, width, minX, firstY, lineCount, compression == ExrCompression.B44A, sample)
                else -> throw ImportException("EXR compression $compression is not encoded by the cooker")
            }
        // The reference implementation stores the raw layout when
        // compression does not shrink the chunk; decoders key on
        // the stored size equalling the raw size.
        return if (packed.size < raw.size) packed else raw
    }

    /**
     * Decodes one chunk into per-channel sample rows for the lines
     * [firstY, firstY + lineCount). The returned map holds, per
     * channel, the sampled rows present in this chunk concatenated
     * (sampledWidth * sampledRows entries).
     */
    public fun decodeChunk(
        packed: ByteArray,
        channels: List<ExrChannel>,
        width: Int,
        minX: Int,
        firstY: Int,
        lineCount: Int,
        compression: ExrCompression,
    ): Map<String, FloatArray> {
        val sorted = channels.sortedBy { it.name }
        val rawSize = rawChunkSize(sorted, width, minX, firstY, lineCount)
        if (packed.size == rawSize || compression == ExrCompression.NONE) {
            return scatterRaw(packed, sorted, width, minX, firstY, lineCount)
        }
        return when (compression) {
            ExrCompression.RLE -> scatterRaw(ExrCodec.exrRleDecode(packed, rawSize), sorted, width, minX, firstY, lineCount)
            ExrCompression.ZIP, ExrCompression.ZIPS ->
                scatterRaw(ExrCodec.exrZipDecode(packed, rawSize), sorted, width, minX, firstY, lineCount)
            ExrCompression.PXR24 -> pxr24Decode(packed, sorted, width, minX, firstY, lineCount)
            ExrCompression.B44, ExrCompression.B44A -> b44Decode(packed, sorted, width, minX, firstY, lineCount)
            else -> throw ImportException("EXR compression $compression is not decoded by the cooker")
        }
    }

    // ---- PXR24 ----

    private fun pxr24BytesPerSample(pixelType: ExrPixelType): Int =
        when (pixelType) {
            ExrPixelType.HALF -> 2
            ExrPixelType.FLOAT -> 3
            ExrPixelType.UINT -> 4
        }

    private fun pxr24Encode(
        channels: List<ExrChannel>,
        width: Int,
        minX: Int,
        firstY: Int,
        lineCount: Int,
        sample: (ExrChannel, Int, Int) -> Float,
    ): ByteArray {
        val sink = ByteSink()
        for (line in 0 until lineCount) {
            val y = firstY + line
            for (channel in channels) {
                if (y % channel.ySampling != 0) continue
                val sampledWidth = sampledSize(width, minX, channel.xSampling)
                val byteCount = pxr24BytesPerSample(channel.pixelType)
                val mask = (1L shl (8 * byteCount)) - 1
                val diffs = LongArray(sampledWidth)
                var previous = 0L
                for (index in 0 until sampledWidth) {
                    val x = sampledCoordinate(minX, index, channel.xSampling)
                    val value = pxr24Value(sample(channel, x, y), channel.pixelType)
                    diffs[index] = (value - previous) and mask
                    previous = value
                }
                for (plane in byteCount - 1 downTo 0) {
                    val shift = plane * 8
                    for (diff in diffs) sink.byte((diff ushr shift).toInt())
                }
            }
        }
        return Deflate.zlibCompress(sink.toByteArray())
    }

    private fun pxr24Decode(
        packed: ByteArray,
        channels: List<ExrChannel>,
        width: Int,
        minX: Int,
        firstY: Int,
        lineCount: Int,
    ): Map<String, FloatArray> {
        var expected = 0
        for (line in 0 until lineCount) {
            val y = firstY + line
            for (channel in channels) {
                if (y % channel.ySampling != 0) continue
                expected += sampledSize(width, minX, channel.xSampling) * pxr24BytesPerSample(channel.pixelType)
            }
        }
        val raw = Deflate.zlibDecompress(packed, expected)
        if (raw.size < expected) {
            throw ImportException("PXR24 chunk decoded short: ${raw.size} < $expected")
        }
        val out = allocateChunkPlanes(channels, width, minX, firstY, lineCount)
        val rowCursor = HashMap<String, Int>()
        var cursor = 0
        for (line in 0 until lineCount) {
            val y = firstY + line
            for (channel in channels) {
                if (y % channel.ySampling != 0) continue
                val sampledWidth = sampledSize(width, minX, channel.xSampling)
                val byteCount = pxr24BytesPerSample(channel.pixelType)
                val mask = (1L shl (8 * byteCount)) - 1
                val diffs = LongArray(sampledWidth)
                for (plane in byteCount - 1 downTo 0) {
                    val shift = plane * 8
                    for (index in 0 until sampledWidth) {
                        diffs[index] = diffs[index] or ((raw[cursor++].toInt() and 0xFF).toLong() shl shift)
                    }
                }
                val target = out.getValue(channel.name)
                var writeAt = rowCursor.getOrPut(channel.name) { 0 }
                var accumulator = 0L
                for (diff in diffs) {
                    accumulator = (accumulator + diff) and mask
                    target[writeAt++] = pxr24Float(accumulator, channel.pixelType)
                }
                rowCursor[channel.name] = writeAt
            }
        }
        return out
    }

    /** Sample to its PXR24 integer form (float rounded to 24 bits). */
    internal fun pxr24Value(
        value: Float,
        pixelType: ExrPixelType,
    ): Long =
        when (pixelType) {
            ExrPixelType.HALF -> HalfFloat.fromFloat(value).toLong()
            ExrPixelType.FLOAT -> ((value.toRawBits().toLong() and 0xFFFFFFFFL) + 0x80) ushr 8 and 0xFFFFFFL
            ExrPixelType.UINT -> value.toLong() and 0xFFFFFFFFL
        }

    internal fun pxr24Float(
        value: Long,
        pixelType: ExrPixelType,
    ): Float =
        when (pixelType) {
            ExrPixelType.HALF -> HalfFloat.toFloat(value.toInt())
            ExrPixelType.FLOAT -> Float.fromBits((value shl 8).toInt())
            ExrPixelType.UINT -> value.toFloat()
        }

    // ---- B44 / B44A ----

    /**
     * Visit order inside a 4x4 block after the first sample:
     * column by column. The predictor of a sample is its left
     * neighbour, or the sample above in the first column.
     */
    private val b44Order: List<Pair<Int, Int>> =
        buildList {
            for (x in 0 until 4) {
                for (y in 0 until 4) {
                    if (x == 0 && y == 0) continue
                    add(x to y)
                }
            }
        }

    private fun biasHalf(bits: Int): Int = if (bits and 0x8000 != 0) bits.inv() and 0xFFFF else bits or 0x8000

    private fun unbiasHalf(biased: Int): Int = if (biased and 0x8000 != 0) biased and 0x7FFF else biased.inv() and 0xFFFF

    /**
     * Packs one 4x4 block of half-bit values (row-major). With
     * [flatAllowed] an exactly constant block becomes the 3-byte
     * B44A flat form. The shift is chosen by squared error in a
     * window around the smallest shift that keeps every
     * quantized difference inside the 6-bit centred range, and
     * quantization is closed-loop against reconstructed
     * predictors so error does not accumulate across the block.
     */
    internal fun b44PackBlock(
        halfBits: IntArray,
        flatAllowed: Boolean,
    ): ByteArray {
        require(halfBits.size == 16) { "B44 block needs 16 samples" }
        val biased = IntArray(16) { biasHalf(halfBits[it] and 0xFFFF) }
        if (flatAllowed && biased.all { it == biased[0] }) {
            return byteArrayOf((biased[0] ushr 8).toByte(), biased[0].toByte(), 0xFC.toByte())
        }

        fun predictorIndex(
            x: Int,
            y: Int,
        ): Int = if (x > 0) y * 4 + (x - 1) else (y - 1) * 4
        var minimalShift = 0
        while (minimalShift < 15) {
            val limitPositive = 31 shl minimalShift
            val limitNegative = 32 shl minimalShift
            var fits = true
            for ((x, y) in b44Order) {
                val diff = biased[y * 4 + x] - biased[predictorIndex(x, y)]
                val halfStep = (1 shl minimalShift) / 2
                if (diff > limitPositive + halfStep || diff < -limitNegative - halfStep) {
                    fits = false
                    break
                }
            }
            if (fits) break
            minimalShift++
        }

        // A smaller shift than the minimum clips the largest
        // differences but quantizes the rest more finely; try a
        // window around the minimum and keep the lowest squared
        // error in float space, like the reference encoder's
        // rate-distortion choice.
        fun quantize(candidateShift: Int): Pair<IntArray, Double> {
            val reconstructed = IntArray(16)
            reconstructed[0] = biased[0]
            val quantized = IntArray(15)
            for ((index, position) in b44Order.withIndex()) {
                val (x, y) = position
                val predicted = reconstructed[predictorIndex(x, y)]
                val diff = biased[y * 4 + x] - predicted
                val step = 1 shl candidateShift
                var q = if (diff >= 0) (diff + step / 2) / step else -((-diff + step / 2) / step)
                q = q.coerceIn(-32, 31)
                quantized[index] = q + 32
                reconstructed[y * 4 + x] = (predicted + (q shl candidateShift)) and 0xFFFF
            }
            var error = 0.0
            for (i in 0 until 16) {
                val original = HalfFloat.toFloat(halfBits[i] and 0xFFFF).toDouble()
                val decoded = HalfFloat.toFloat(unbiasHalf(reconstructed[i])).toDouble()
                val diff = original - decoded
                error += diff * diff
            }
            return quantized to error
        }
        var shift = minimalShift
        var quantized = quantize(minimalShift).first
        var bestError = quantize(minimalShift).second
        for (candidate in maxOf(0, minimalShift - 3)..minOf(15, minimalShift + 1)) {
            val (candidateQuantized, candidateError) = quantize(candidate)
            if (candidateError < bestError) {
                bestError = candidateError
                shift = candidate
                quantized = candidateQuantized
            }
        }
        val out = ByteArray(14)
        out[0] = (biased[0] ushr 8).toByte()
        out[1] = biased[0].toByte()
        var bitCursor = 16

        fun writeBits(
            value: Int,
            count: Int,
        ) {
            for (bit in count - 1 downTo 0) {
                if ((value ushr bit) and 1 == 1) {
                    out[bitCursor / 8] = (out[bitCursor / 8].toInt() or (1 shl (7 - bitCursor % 8))).toByte()
                }
                bitCursor++
            }
        }
        writeBits(shift, 6)
        for (q in quantized) writeBits(q, 6)
        return out
    }

    /** Unpacks one B44/B44A block into 16 half-bit values. */
    internal fun b44UnpackBlock(
        data: ByteArray,
        offset: Int,
    ): Pair<IntArray, Int> {
        if (offset + 3 > data.size) throw ImportException("B44 block truncated at $offset")
        val first = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
        var bitCursor = (offset + 2) * 8

        fun readBits(count: Int): Int {
            var value = 0
            repeat(count) {
                val byteIndex = bitCursor / 8
                if (byteIndex >= data.size) throw ImportException("B44 block overruns chunk")
                val bit = (data[byteIndex].toInt() ushr (7 - bitCursor % 8)) and 1
                value = (value shl 1) or bit
                bitCursor++
            }
            return value
        }
        val shift = readBits(6)
        val biased = IntArray(16)
        biased[0] = first
        if (shift == 63) {
            // B44A flat block: 3 bytes total, every sample equal.
            biased.fill(first)
            return IntArray(16) { unbiasHalf(biased[it]) } to 3
        }
        for ((x, y) in b44Order) {
            val q = readBits(6) - 32
            val predictor = if (x > 0) biased[y * 4 + (x - 1)] else biased[(y - 1) * 4]
            biased[y * 4 + x] = (predictor + (q shl shift)) and 0xFFFF
        }
        return IntArray(16) { unbiasHalf(biased[it]) } to 14
    }

    private fun b44Encode(
        channels: List<ExrChannel>,
        width: Int,
        minX: Int,
        firstY: Int,
        lineCount: Int,
        flatAllowed: Boolean,
        sample: (ExrChannel, Int, Int) -> Float,
    ): ByteArray {
        val sink = ByteSink()
        for (channel in channels) {
            val rows = sampledRows(firstY, lineCount, channel.ySampling)
            if (rows.isEmpty()) continue
            val sampledWidth = sampledSize(width, minX, channel.xSampling)
            if (channel.pixelType != ExrPixelType.HALF) {
                for (y in rows) {
                    for (index in 0 until sampledWidth) {
                        val x = sampledCoordinate(minX, index, channel.xSampling)
                        sink.u32(
                            sample(channel, x, y).let {
                                if (channel.pixelType == ExrPixelType.FLOAT) it.toRawBits() else it.toLong().toInt()
                            },
                        )
                    }
                }
                continue
            }
            val blocksX = max(1, (sampledWidth + 3) / 4)
            val blocksY = max(1, (rows.size + 3) / 4)
            for (blockY in 0 until blocksY) {
                for (blockX in 0 until blocksX) {
                    val block = IntArray(16)
                    for (y in 0 until 4) {
                        val rowIndex = min(rows.size - 1, blockY * 4 + y)
                        for (x in 0 until 4) {
                            val columnIndex = min(sampledWidth - 1, blockX * 4 + x)
                            val pixelX = sampledCoordinate(minX, columnIndex, channel.xSampling)
                            block[y * 4 + x] = HalfFloat.fromFloat(sample(channel, pixelX, rows[rowIndex]))
                        }
                    }
                    sink.bytes(b44PackBlock(block, flatAllowed))
                }
            }
        }
        return sink.toByteArray()
    }

    @Suppress("NestedBlockDepth") // channel/block/sample nesting mirrors the format
    private fun b44Decode(
        packed: ByteArray,
        channels: List<ExrChannel>,
        width: Int,
        minX: Int,
        firstY: Int,
        lineCount: Int,
    ): Map<String, FloatArray> {
        val out = allocateChunkPlanes(channels, width, minX, firstY, lineCount)
        var cursor = 0
        for (channel in channels) {
            val rows = sampledRows(firstY, lineCount, channel.ySampling)
            if (rows.isEmpty()) continue
            val sampledWidth = sampledSize(width, minX, channel.xSampling)
            val target = out.getValue(channel.name)
            if (channel.pixelType != ExrPixelType.HALF) {
                var writeAt = 0
                repeat(rows.size * sampledWidth) {
                    if (cursor + 4 > packed.size) throw ImportException("B44 raw channel '${channel.name}' truncated")
                    val bits = Ktx2Codec.readU32(packed, cursor)
                    cursor += 4
                    target[writeAt++] =
                        if (channel.pixelType == ExrPixelType.FLOAT) {
                            Float.fromBits(bits)
                        } else {
                            (bits.toLong() and 0xFFFFFFFFL).toFloat()
                        }
                }
                continue
            }
            val blocksX = max(1, (sampledWidth + 3) / 4)
            val blocksY = max(1, (rows.size + 3) / 4)
            for (blockY in 0 until blocksY) {
                for (blockX in 0 until blocksX) {
                    val (block, consumed) = b44UnpackBlock(packed, cursor)
                    cursor += consumed
                    for (y in 0 until 4) {
                        val rowIndex = blockY * 4 + y
                        if (rowIndex >= rows.size) continue
                        for (x in 0 until 4) {
                            val columnIndex = blockX * 4 + x
                            if (columnIndex >= sampledWidth) continue
                            target[rowIndex * sampledWidth + columnIndex] = HalfFloat.toFloat(block[y * 4 + x])
                        }
                    }
                }
            }
        }
        return out
    }

    // ---- shared chunk plumbing ----

    private fun sampledRows(
        firstY: Int,
        lineCount: Int,
        ySampling: Int,
    ): List<Int> = (firstY until firstY + lineCount).filter { it % ySampling == 0 }

    private fun sampledSize(
        size: Int,
        minimum: Int,
        sampling: Int,
    ): Int {
        if (sampling <= 1) return size
        val first = sampledCoordinate(minimum, 0, sampling)
        if (first >= minimum + size) return 0
        return (minimum + size - 1 - first) / sampling + 1
    }

    private fun sampledCoordinate(
        minimum: Int,
        index: Int,
        sampling: Int,
    ): Int {
        if (sampling <= 1) return minimum + index
        val first = ((minimum + sampling - 1) / sampling) * sampling
        return first + index * sampling
    }

    private fun allocateChunkPlanes(
        channels: List<ExrChannel>,
        width: Int,
        minX: Int,
        firstY: Int,
        lineCount: Int,
    ): Map<String, FloatArray> =
        channels.associate { channel ->
            val rows = sampledRows(firstY, lineCount, channel.ySampling).size
            channel.name to FloatArray(sampledSize(width, minX, channel.xSampling) * rows)
        }

    private fun rawChunkSize(
        channels: List<ExrChannel>,
        width: Int,
        minX: Int,
        firstY: Int,
        lineCount: Int,
    ): Int {
        var total = 0
        for (line in 0 until lineCount) {
            val y = firstY + line
            for (channel in channels) {
                if (y % channel.ySampling == 0) {
                    total += sampledSize(width, minX, channel.xSampling) * channel.pixelType.byteSize
                }
            }
        }
        return total
    }

    private fun rawChunk(
        channels: List<ExrChannel>,
        width: Int,
        minX: Int,
        firstY: Int,
        lineCount: Int,
        sample: (ExrChannel, Int, Int) -> Float,
    ): ByteArray {
        val sink = ByteSink()
        for (line in 0 until lineCount) {
            val y = firstY + line
            for (channel in channels) {
                if (y % channel.ySampling != 0) continue
                val sampledWidth = sampledSize(width, minX, channel.xSampling)
                for (index in 0 until sampledWidth) {
                    val x = sampledCoordinate(minX, index, channel.xSampling)
                    val value = sample(channel, x, y)
                    when (channel.pixelType) {
                        ExrPixelType.HALF -> sink.u16(HalfFloat.fromFloat(value))
                        ExrPixelType.FLOAT -> sink.u32(value.toRawBits())
                        ExrPixelType.UINT -> sink.u32(value.toLong().toInt())
                    }
                }
            }
        }
        return sink.toByteArray()
    }

    private fun scatterRaw(
        raw: ByteArray,
        channels: List<ExrChannel>,
        width: Int,
        minX: Int,
        firstY: Int,
        lineCount: Int,
    ): Map<String, FloatArray> {
        val out = allocateChunkPlanes(channels, width, minX, firstY, lineCount)
        val rowCursor = HashMap<String, Int>()
        var cursor = 0
        for (line in 0 until lineCount) {
            val y = firstY + line
            for (channel in channels) {
                if (y % channel.ySampling != 0) continue
                val sampledWidth = sampledSize(width, minX, channel.xSampling)
                val target = out.getValue(channel.name)
                var writeAt = rowCursor.getOrPut(channel.name) { 0 }
                repeat(sampledWidth) {
                    target[writeAt++] =
                        when (channel.pixelType) {
                            ExrPixelType.HALF -> {
                                if (cursor + 2 > raw.size) throw ImportException("EXR raw chunk truncated")
                                val bits = (raw[cursor].toInt() and 0xFF) or ((raw[cursor + 1].toInt() and 0xFF) shl 8)
                                cursor += 2
                                HalfFloat.toFloat(bits)
                            }
                            ExrPixelType.FLOAT -> {
                                if (cursor + 4 > raw.size) throw ImportException("EXR raw chunk truncated")
                                val value = Float.fromBits(Ktx2Codec.readU32(raw, cursor))
                                cursor += 4
                                value
                            }
                            ExrPixelType.UINT -> {
                                if (cursor + 4 > raw.size) throw ImportException("EXR raw chunk truncated")
                                val value = (Ktx2Codec.readU32(raw, cursor).toLong() and 0xFFFFFFFFL).toFloat()
                                cursor += 4
                                value
                            }
                        }
                }
                rowCursor[channel.name] = writeAt
            }
        }
        return out
    }

    // ---- file level ----

    private class Header(
        val channels: List<ExrChannel>,
        val compression: ExrCompression,
        val dataWindow: IntArray,
        val attributes: Map<String, String>,
        val tiled: Boolean,
        val chunkTableOffset: Int,
    )

    private fun readLossy(
        bytes: ByteArray,
        header: Header,
    ): ExrImage {
        val minX = header.dataWindow[0]
        val minY = header.dataWindow[1]
        val width = header.dataWindow[2] - minX + 1
        val height = header.dataWindow[3] - minY + 1
        if (width <= 0 || height <= 0 || width > 65536 || height > 65536) {
            throw ImportException("EXR has invalid dimensions ${width}x$height")
        }
        val sorted = header.channels.sortedBy { it.name }
        if (sorted.isEmpty()) throw ImportException("EXR has no channels")
        val linesPerChunk = header.compression.linesPerChunk
        val chunkCount = (height + linesPerChunk - 1) / linesPerChunk
        if (header.chunkTableOffset + chunkCount * 8 > bytes.size) {
            throw ImportException("EXR chunk offset table truncated")
        }
        val channelData =
            sorted.associate { channel ->
                channel.name to
                    FloatArray(
                        sampledSize(width, minX, channel.xSampling) *
                            sampledSize(height, minY, channel.ySampling),
                    )
            }
        val rowCursor = HashMap<String, Int>()
        for (chunk in 0 until chunkCount) {
            val offset = Ktx2Codec.readU64(bytes, header.chunkTableOffset + chunk * 8).toInt()
            if (offset < 0 || offset + 8 > bytes.size) throw ImportException("EXR chunk $chunk offset invalid")
            val yCoordinate = Ktx2Codec.readU32(bytes, offset)
            val dataSize = Ktx2Codec.readU32(bytes, offset + 4)
            if (dataSize < 0 || offset + 8 + dataSize > bytes.size) {
                throw ImportException("EXR chunk $chunk overruns file")
            }
            val firstLine = yCoordinate - minY
            val lineCount = min(linesPerChunk, height - firstLine)
            if (firstLine < 0 || lineCount <= 0) throw ImportException("EXR chunk $chunk y=$yCoordinate outside window")
            val packed = bytes.copyOfRange(offset + 8, offset + 8 + dataSize)
            val planes = decodeChunk(packed, sorted, width, minX, yCoordinate, lineCount, header.compression)
            for (channel in sorted) {
                val plane = planes.getValue(channel.name)
                val target = channelData.getValue(channel.name)
                val writeAt = rowCursor.getOrPut(channel.name) { 0 }
                if (writeAt + plane.size > target.size) {
                    throw ImportException("EXR channel '${channel.name}' received too many samples")
                }
                plane.copyInto(target, writeAt)
                rowCursor[channel.name] = writeAt + plane.size
            }
        }
        return ExrImage(width, height, sorted, channelData, header.compression, header.attributes)
    }

    private fun parseHeader(bytes: ByteArray): Header {
        if (bytes.size < 8) throw ImportException("EXR file too small")
        if (Ktx2Codec.readU32(bytes, 0) != MAGIC) throw ImportException("not an EXR file (bad magic)")
        val version = Ktx2Codec.readU32(bytes, 4)
        if (version and 0xFF != 2) throw ImportException("unsupported EXR version ${version and 0xFF}")
        var offset = 8
        var channels: List<ExrChannel> = emptyList()
        var compression = ExrCompression.NONE
        var dataWindow: IntArray? = null
        val attributes = LinkedHashMap<String, String>()
        while (true) {
            if (offset >= bytes.size) throw ImportException("EXR header not terminated")
            if (bytes[offset].toInt() == 0) {
                offset++
                break
            }
            val nameEnd = indexOfZero(bytes, offset)
            val name = bytes.copyOfRange(offset, nameEnd).decodeToString()
            offset = nameEnd + 1
            val typeEnd = indexOfZero(bytes, offset)
            val type = bytes.copyOfRange(offset, typeEnd).decodeToString()
            offset = typeEnd + 1
            if (offset + 4 > bytes.size) throw ImportException("EXR attribute '$name' truncated")
            val size = Ktx2Codec.readU32(bytes, offset)
            offset += 4
            if (size < 0 || offset + size > bytes.size) throw ImportException("EXR attribute '$name' overruns file")
            val value = bytes.copyOfRange(offset, offset + size)
            offset += size
            when (name) {
                "channels" -> channels = parseChannelList(value)
                "compression" -> compression = ExrCompression.fromCode(value.firstOrNull()?.toInt()?.and(0xFF) ?: 0)
                "dataWindow" -> {
                    if (value.size < 16) throw ImportException("EXR dataWindow too small")
                    dataWindow = IntArray(4) { Ktx2Codec.readU32(value, it * 4) }
                }
                else -> attributes[name] = if (type == "string") value.decodeToString() else "$type(${value.size} bytes)"
            }
        }
        val window = dataWindow ?: throw ImportException("EXR missing dataWindow")
        return Header(channels, compression, window, attributes, version and TILED_FLAG != 0, offset)
    }

    private fun parseChannelList(value: ByteArray): List<ExrChannel> {
        val channels = mutableListOf<ExrChannel>()
        var offset = 0
        while (offset < value.size && value[offset].toInt() != 0) {
            val nameEnd = indexOfZero(value, offset)
            val name = value.copyOfRange(offset, nameEnd).decodeToString()
            offset = nameEnd + 1
            if (offset + 16 > value.size) throw ImportException("EXR channel '$name' truncated")
            channels +=
                ExrChannel(
                    name = name,
                    pixelType = ExrPixelType.fromCode(Ktx2Codec.readU32(value, offset)),
                    xSampling = max(1, Ktx2Codec.readU32(value, offset + 8)),
                    ySampling = max(1, Ktx2Codec.readU32(value, offset + 12)),
                )
            offset += 16
        }
        return channels
    }

    private fun buildHeader(
        channels: List<ExrChannel>,
        compression: ExrCompression,
        width: Int,
        height: Int,
    ): ByteArray {
        val sink = ByteSink()
        sink.u32(MAGIC)
        sink.u32(2)

        fun attribute(
            name: String,
            type: String,
            value: ByteArray,
        ) {
            sink.bytes(name.encodeToByteArray())
            sink.byte(0)
            sink.bytes(type.encodeToByteArray())
            sink.byte(0)
            sink.u32(value.size)
            sink.bytes(value)
        }
        val channelList = ByteSink()
        for (channel in channels) {
            channelList.bytes(channel.name.encodeToByteArray())
            channelList.byte(0)
            channelList.u32(channel.pixelType.code)
            channelList.byte(0)
            channelList.bytes(ByteArray(3))
            channelList.u32(channel.xSampling)
            channelList.u32(channel.ySampling)
        }
        channelList.byte(0)
        attribute("channels", "chlist", channelList.toByteArray())
        attribute("compression", "compression", byteArrayOf(compression.code.toByte()))
        val window = ByteArray(16)
        Ktx2Codec.writeU32(window, 8, width - 1)
        Ktx2Codec.writeU32(window, 12, height - 1)
        attribute("dataWindow", "box2i", window)
        attribute("displayWindow", "box2i", window)
        attribute("lineOrder", "lineOrder", byteArrayOf(0))
        val ratio = ByteArray(4)
        Ktx2Codec.writeU32(ratio, 0, 1.0f.toRawBits())
        attribute("pixelAspectRatio", "float", ratio)
        attribute("screenWindowCenter", "v2f", ByteArray(8))
        attribute("screenWindowWidth", "float", ratio)
        sink.byte(0)
        return sink.toByteArray()
    }

    private fun indexOfZero(
        bytes: ByteArray,
        from: Int,
    ): Int {
        var index = from
        while (index < bytes.size && bytes[index].toInt() != 0) index++
        if (index >= bytes.size) throw ImportException("EXR header string not terminated")
        return index
    }

    /** Worst absolute error [compression] introduces on [image] channels. */
    public fun measureError(
        width: Int,
        height: Int,
        channels: Map<String, FloatArray>,
        compression: ExrCompression,
        pixelTypes: Map<String, ExrPixelType> = emptyMap(),
    ): Double {
        val decoded = read(write(width, height, channels, compression, pixelTypes))
        var worst = 0.0
        for ((name, data) in channels) {
            val roundTripped = decoded.channel(name)
            for (index in data.indices) {
                worst = max(worst, abs(data[index] - roundTripped[index]).toDouble())
            }
        }
        return worst
    }

    private class ByteSink {
        private var buffer = ByteArray(4096)
        private var size = 0

        private fun ensure(extra: Int) {
            if (size + extra > buffer.size) buffer = buffer.copyOf(max(buffer.size * 2, size + extra))
        }

        fun byte(value: Int) {
            ensure(1)
            buffer[size++] = value.toByte()
        }

        fun bytes(data: ByteArray) {
            ensure(data.size)
            data.copyInto(buffer, size)
            size += data.size
        }

        fun u16(value: Int) {
            byte(value)
            byte(value ushr 8)
        }

        fun u32(value: Int) {
            for (shift in 0..24 step 8) byte(value ushr shift)
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }
}

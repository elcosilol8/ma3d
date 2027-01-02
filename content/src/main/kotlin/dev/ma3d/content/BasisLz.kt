package dev.ma3d.content

import kotlin.math.max

/**
 * BasisLZ (KTX2 supercompression scheme 1, ETC1S) inspection — the
 * honest subset of Basis support in the cooker.
 *
 * What this does:
 * - parses and validates the KTX2 container header, level index and
 *   Data Format Descriptor of a BasisLZ file,
 * - parses the supercompression global data: endpoint/selector
 *   codebook sizes, tables and extended data lengths, and the
 *   per-image slice descriptors (RGB and alpha slice offsets/lengths
 *   within each level),
 * - validates every offset and length against the file and level
 *   sizes, and reports slice statistics (bytes per 4x4 block, entropy
 *   estimate) the cooker can use for budgeting and diagnostics,
 * - extracts raw slice bytes for a future transcoder.
 *
 * What this deliberately does NOT do: ETC1S transcoding to ETC2/BC/
 * ASTC/RGBA. That requires the full Basis endpoint/selector decoding
 * and is not implemented; [Ktx2Codec.read] rejects BasisLZ payloads
 * with a pointer here instead of silently mis-decoding them. No
 * reference Basis encoder was available in the build environment, so
 * the parser is verified against synthetic containers built to the
 * KTX2 specification layout (see Wave8TextureTest), not against
 * files from the reference `basisu`/`toktx` tools — treat field
 * offsets as spec-derived until a reference file is checked.
 */
@Suppress("LongParameterList") // KTX2 header + global-data record
public class BasisLzReport(
    public val width: Int,
    public val height: Int,
    public val depth: Int,
    public val layerCount: Int,
    public val faceCount: Int,
    public val levelCount: Int,
    public val vkFormat: Int,
    public val dfdModel: Int,
    public val dfdPrimaries: Int,
    public val dfdTransfer: Int,
    public val endpointCount: Int,
    public val selectorCount: Int,
    public val endpointsByteLength: Int,
    public val selectorsByteLength: Int,
    public val tablesByteLength: Int,
    public val extendedByteLength: Int,
    public val images: List<BasisLzImage>,
    public val levels: List<BasisLzLevel>,
    public val warnings: List<String>,
) {
    public val hasAlpha: Boolean get() = images.any { it.alphaSliceByteLength > 0 }
    public val totalSliceBytes: Long
        get() = images.sumOf { it.rgbSliceByteLength.toLong() + it.alphaSliceByteLength }

    /** Human-readable summary for cook logs and diagnostics. */
    public fun describe(): String {
        val builder = StringBuilder()
        builder
            .append("BasisLZ KTX2 ${width}x$height")
            .append(" levels=$levelCount layers=$layerCount faces=$faceCount")
            .append(" alpha=$hasAlpha\n")
        builder
            .append("  codebooks: endpoints=$endpointCount (${endpointsByteLength}B)")
            .append(" selectors=$selectorCount (${selectorsByteLength}B)")
            .append(" tables=${tablesByteLength}B extended=${extendedByteLength}B\n")
        builder.append("  DFD model=$dfdModel primaries=$dfdPrimaries transfer=$dfdTransfer vkFormat=$vkFormat\n")
        for (level in levels) {
            builder
                .append("  level ${level.level}: ${level.width}x${level.height}")
                .append(" stored=${level.storedBytes}B uncompressed=${level.uncompressedBytes}B")
                .append(" bytesPerBlock=${"%.2f".format(level.bytesPerBlock)}\n")
        }
        for (warning in warnings) {
            builder.append("  warning: $warning\n")
        }
        return builder.toString()
    }
}

/** One image descriptor from the BasisLZ global data. */
public data class BasisLzImage(
    public val index: Int,
    public val level: Int,
    public val imageFlags: Int,
    public val rgbSliceByteOffset: Int,
    public val rgbSliceByteLength: Int,
    public val alphaSliceByteOffset: Int,
    public val alphaSliceByteLength: Int,
) {
    public val hasAlpha: Boolean get() = alphaSliceByteLength > 0
}

public data class BasisLzLevel(
    public val level: Int,
    public val width: Int,
    public val height: Int,
    public val storedBytes: Long,
    public val uncompressedBytes: Long,
    public val sliceBytes: Long,
) {
    /** ETC1S slice bytes per 4x4 texel block (RGB + alpha). */
    public val bytesPerBlock: Double
        get() {
            val blocks = max(1, (width + 3) / 4) * max(1, (height + 3) / 4)
            return sliceBytes.toDouble() / blocks
        }
}

public object BasisLzInspector {
    /** Khronos DFD color model for ETC1S. */
    public const val DFD_MODEL_ETC1S: Int = 163

    private val IDENTIFIER: ByteArray =
        byteArrayOf(
            0xAB.toByte(),
            0x4B,
            0x54,
            0x58,
            0x20,
            0x32,
            0x30,
            0xBB.toByte(),
            0x0D,
            0x0A,
            0x1A,
            0x0A,
        )

    /** True when [bytes] is a KTX2 file with BasisLZ supercompression. */
    public fun isBasisLz(bytes: ByteArray): Boolean {
        if (bytes.size < 80) return false
        for (index in IDENTIFIER.indices) {
            if (bytes[index] != IDENTIFIER[index]) return false
        }
        return readU32(bytes, 44) == Ktx2Supercompression.BASIS_LZ.code
    }

    /**
     * Parses and validates a BasisLZ KTX2 file. Structural problems
     * (truncation, offsets outside the file, inconsistent lengths)
     * throw [ImportException]; spec deviations that a transcoder
     * might still accept are collected as report warnings.
     */
    public fun inspect(bytes: ByteArray): BasisLzReport {
        if (bytes.size < 80) throw ImportException("KTX2 file too small: ${bytes.size} bytes")
        for (index in IDENTIFIER.indices) {
            if (bytes[index] != IDENTIFIER[index]) throw ImportException("not a KTX2 file (bad identifier)")
        }
        val vkFormat = readU32(bytes, 12)
        val typeSize = readU32(bytes, 16)
        val width = readU32(bytes, 20)
        val height = readU32(bytes, 24)
        val depth = max(1, readU32(bytes, 28))
        val layerCount = readU32(bytes, 32)
        val faceCount = readU32(bytes, 36)
        val levelCount = max(1, readU32(bytes, 40))
        val scheme = readU32(bytes, 44)
        if (scheme != Ktx2Supercompression.BASIS_LZ.code) {
            throw ImportException("KTX2 supercompression scheme $scheme is not BasisLZ (1)")
        }
        if (width <= 0 || height <= 0) throw ImportException("KTX2 has invalid dimensions ${width}x$height")
        if (faceCount != 1 && faceCount != 6) throw ImportException("KTX2 faceCount $faceCount is not 1 or 6")
        val warnings = mutableListOf<String>()
        if (vkFormat != 0) warnings += "vkFormat is $vkFormat, BasisLZ files normally use VK_FORMAT_UNDEFINED (0)"
        if (typeSize != 1) warnings += "typeSize is $typeSize, BasisLZ files normally use 1"

        val dfdOffset = readU32(bytes, 48)
        val dfdLength = readU32(bytes, 52)
        val (dfdModel, dfdPrimaries, dfdTransfer) = parseDfd(bytes, dfdOffset, dfdLength, warnings)

        val sgdOffset = readU64(bytes, 64)
        val sgdLength = readU64(bytes, 72)
        if (sgdOffset <= 0 || sgdLength <= 0 || sgdOffset + sgdLength > bytes.size) {
            throw ImportException(
                "KTX2 BasisLZ global data range [$sgdOffset, ${sgdOffset + sgdLength}) outside file",
            )
        }
        if (80 + levelCount * 24 > bytes.size) throw ImportException("KTX2 level index overruns file")
        val levelOffsets = LongArray(levelCount)
        val levelStored = LongArray(levelCount)
        val levelUncompressed = LongArray(levelCount)
        for (level in 0 until levelCount) {
            val indexOffset = 80 + level * 24
            levelOffsets[level] = readU64(bytes, indexOffset)
            levelStored[level] = readU64(bytes, indexOffset + 8)
            levelUncompressed[level] = readU64(bytes, indexOffset + 16)
            if (levelOffsets[level] < 0 ||
                levelStored[level] < 0 ||
                levelOffsets[level] + levelStored[level] > bytes.size
            ) {
                throw ImportException("KTX2 level $level data range overruns file")
            }
        }

        val global =
            parseGlobalData(
                bytes,
                sgdOffset.toInt(),
                sgdLength.toInt(),
                levelCount,
                max(1, layerCount),
                faceCount,
                levelStored,
                warnings,
            )
        val levels =
            (0 until levelCount).map { level ->
                BasisLzLevel(
                    level = level,
                    width = max(1, width shr level),
                    height = max(1, height shr level),
                    storedBytes = levelStored[level],
                    uncompressedBytes = levelUncompressed[level],
                    sliceBytes =
                        global.images
                            .filter { it.level == level }
                            .sumOf { it.rgbSliceByteLength.toLong() + it.alphaSliceByteLength },
                )
            }
        return BasisLzReport(
            width = width,
            height = height,
            depth = depth,
            layerCount = layerCount,
            faceCount = faceCount,
            levelCount = levelCount,
            vkFormat = vkFormat,
            dfdModel = dfdModel,
            dfdPrimaries = dfdPrimaries,
            dfdTransfer = dfdTransfer,
            endpointCount = global.endpointCount,
            selectorCount = global.selectorCount,
            endpointsByteLength = global.endpointsByteLength,
            selectorsByteLength = global.selectorsByteLength,
            tablesByteLength = global.tablesByteLength,
            extendedByteLength = global.extendedByteLength,
            images = global.images,
            levels = levels,
            warnings = warnings,
        )
    }

    /**
     * Raw ETC1S slice bytes for one image descriptor, for a future
     * transcoder or for byte-level diagnostics. Offsets in the
     * descriptor are relative to the start of the level's data.
     */
    public fun sliceData(
        bytes: ByteArray,
        image: BasisLzImage,
        alpha: Boolean = false,
    ): ByteArray {
        val levelCount = max(1, readU32(bytes, 40))
        require(image.level in 0 until levelCount) { "image level ${image.level} out of range" }
        val levelOffset = readU64(bytes, 80 + image.level * 24)
        val offset = if (alpha) image.alphaSliceByteOffset else image.rgbSliceByteOffset
        val length = if (alpha) image.alphaSliceByteLength else image.rgbSliceByteLength
        val start = levelOffset + offset
        if (start < 0 || length < 0 || start + length > bytes.size) {
            throw ImportException("BasisLZ slice range [$start, ${start + length}) outside file")
        }
        return bytes.copyOfRange(start.toInt(), (start + length).toInt())
    }

    /** Shannon entropy estimate of [data] in bits per byte (0..8). */
    public fun entropyBitsPerByte(data: ByteArray): Double {
        if (data.isEmpty()) return 0.0
        val counts = IntArray(256)
        for (byte in data) counts[byte.toInt() and 0xFF]++
        var entropy = 0.0
        for (count in counts) {
            if (count == 0) continue
            val probability = count.toDouble() / data.size
            entropy -= probability * (kotlin.math.ln(probability) / kotlin.math.ln(2.0))
        }
        return entropy
    }

    private class GlobalData(
        val endpointCount: Int,
        val selectorCount: Int,
        val endpointsByteLength: Int,
        val selectorsByteLength: Int,
        val tablesByteLength: Int,
        val extendedByteLength: Int,
        val images: List<BasisLzImage>,
    )

    private fun parseGlobalData(
        bytes: ByteArray,
        start: Int,
        length: Int,
        levelCount: Int,
        layerCount: Int,
        faceCount: Int,
        levelStored: LongArray,
        warnings: MutableList<String>,
    ): GlobalData {
        // Layout: u16 endpointCount, u16 selectorCount, then u32
        // endpoints/selectors/tables/extended byte lengths, then one
        // 20-byte image descriptor per level/layer/face image, then
        // the codebook, selector, table and extended payloads.
        if (length < 20) throw ImportException("BasisLZ global data too small: $length bytes")
        val endpointCount = readU16(bytes, start)
        val selectorCount = readU16(bytes, start + 2)
        val endpointsByteLength = readU32(bytes, start + 4)
        val selectorsByteLength = readU32(bytes, start + 8)
        val tablesByteLength = readU32(bytes, start + 12)
        val extendedByteLength = readU32(bytes, start + 16)
        for ((name, value) in listOf(
            "endpoints" to endpointsByteLength,
            "selectors" to selectorsByteLength,
            "tables" to tablesByteLength,
            "extended" to extendedByteLength,
        )) {
            if (value < 0) throw ImportException("BasisLZ $name byte length is negative")
        }
        if (endpointCount == 0) warnings += "endpointCount is zero"
        if (selectorCount == 0) warnings += "selectorCount is zero"
        val imageCount = levelCount * layerCount * faceCount
        val descriptorsBytes = imageCount * 20
        val payloadBytes =
            endpointsByteLength.toLong() + selectorsByteLength + tablesByteLength + extendedByteLength
        val expectedLength = 20L + descriptorsBytes + payloadBytes
        if (expectedLength != length.toLong()) {
            throw ImportException(
                "BasisLZ global data length $length does not match layout " +
                    "(header 20 + descriptors $descriptorsBytes + payloads $payloadBytes = $expectedLength)",
            )
        }
        val images = mutableListOf<BasisLzImage>()
        var cursor = start + 20
        for (index in 0 until imageCount) {
            val level = index / (layerCount * faceCount)
            val image =
                BasisLzImage(
                    index = index,
                    level = level,
                    imageFlags = readU32(bytes, cursor),
                    rgbSliceByteOffset = readU32(bytes, cursor + 4),
                    rgbSliceByteLength = readU32(bytes, cursor + 8),
                    alphaSliceByteOffset = readU32(bytes, cursor + 12),
                    alphaSliceByteLength = readU32(bytes, cursor + 16),
                )
            cursor += 20
            validateSlice(image, "RGB", image.rgbSliceByteOffset, image.rgbSliceByteLength, levelStored)
            validateSlice(image, "alpha", image.alphaSliceByteOffset, image.alphaSliceByteLength, levelStored)
            if (image.rgbSliceByteLength == 0) {
                warnings += "image $index (level $level) has an empty RGB slice"
            }
            images += image
        }
        return GlobalData(
            endpointCount,
            selectorCount,
            endpointsByteLength,
            selectorsByteLength,
            tablesByteLength,
            extendedByteLength,
            images,
        )
    }

    private fun validateSlice(
        image: BasisLzImage,
        name: String,
        offset: Int,
        length: Int,
        levelStored: LongArray,
    ) {
        if (offset < 0 || length < 0) {
            throw ImportException("BasisLZ image ${image.index} $name slice has negative offset/length")
        }
        if (length > 0 && offset.toLong() + length > levelStored[image.level]) {
            throw ImportException(
                "BasisLZ image ${image.index} $name slice [$offset, ${offset + length}) " +
                    "overruns level ${image.level} stored size ${levelStored[image.level]}",
            )
        }
    }

    private fun parseDfd(
        bytes: ByteArray,
        offset: Int,
        length: Int,
        warnings: MutableList<String>,
    ): Triple<Int, Int, Int> {
        if (offset <= 0 || length < 24 || offset + length > bytes.size) {
            warnings += "DFD range [$offset, ${offset + length}) is missing or truncated"
            return Triple(-1, -1, -1)
        }
        val totalSize = readU32(bytes, offset)
        if (totalSize != length) {
            warnings += "DFD totalSize $totalSize does not match dfdByteLength $length"
        }
        // After totalSize/vendor/descriptorType/version/blockSize
        // (4 + 2+2+2+2 bytes) come model, primaries, transfer, flags.
        val model = bytes[offset + 12].toInt() and 0xFF
        val primaries = bytes[offset + 13].toInt() and 0xFF
        val transfer = bytes[offset + 14].toInt() and 0xFF
        if (model != DFD_MODEL_ETC1S) {
            warnings += "DFD color model $model is not ETC1S ($DFD_MODEL_ETC1S)"
        }
        return Triple(model, primaries, transfer)
    }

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
}

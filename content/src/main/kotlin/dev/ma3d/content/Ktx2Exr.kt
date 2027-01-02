package dev.ma3d.content

import dev.ma3d.assets.Deflate
import dev.ma3d.assets.Zstd
import dev.ma3d.assets.ZstdEncoder
import kotlin.math.max

/**
 * KTX2 container read/write and OpenEXR scanline read/write.
 *
 * KTX2 is the interchange container for cooked textures: the cooker emits
 * BC/ASTC/ETC payloads with a full mip chain, a basic Data Format Descriptor
 * and key/value metadata (`KTXwriter`, `KTXorientation`, color space), with
 * optional zlib (scheme 3) or Zstd (scheme 2) supercompression, both
 * decoded on read and written on request. BasisLZ payloads (scheme 1)
 * are inspected and reported via [BasisLzInspector], not silently
 * mis-decoded: ETC1S transcoding is not implemented.
 *
 * EXR support covers scanline images with HALF/FLOAT/UINT channels and
 * NO_COMPRESSION / RLE / ZIP (via the in-house DEFLATE) — the subset DCC
 * tools emit for HDR environment and lightmap sources.
 */
public enum class Ktx2Format(
    public val vkFormat: Int,
    public val typeSize: Int,
    public val blockWidth: Int,
    public val blockHeight: Int,
    public val blockBytes: Int,
    public val srgb: Boolean,
) {
    R8_UNORM(9, 1, 1, 1, 1, false),
    R8G8_UNORM(16, 1, 1, 1, 2, false),
    R8G8B8A8_UNORM(44, 1, 1, 1, 4, false),
    R8G8B8A8_SRGB(43, 1, 1, 1, 4, true),
    B8G8R8A8_UNORM(44 + 6, 1, 1, 1, 4, false),
    R16G16B16A16_SFLOAT(97, 2, 1, 1, 8, false),
    R32G32B32A32_SFLOAT(109, 4, 1, 1, 16, false),
    BC1_RGB_UNORM(131, 1, 4, 4, 8, false),
    BC1_RGB_SRGB(132, 1, 4, 4, 8, true),
    BC1_RGBA_UNORM(133, 1, 4, 4, 8, false),
    BC1_RGBA_SRGB(134, 1, 4, 4, 8, true),
    BC3_UNORM(137, 1, 4, 4, 16, false),
    BC3_SRGB(138, 1, 4, 4, 16, true),
    BC4_UNORM(139, 1, 4, 4, 8, false),
    BC5_UNORM(141, 1, 4, 4, 16, false),
    BC7_UNORM(145, 1, 4, 4, 16, false),
    BC7_SRGB(146, 1, 4, 4, 16, true),
    ETC2_R8G8B8_UNORM(147, 1, 4, 4, 8, false),
    ETC2_R8G8B8A8_UNORM(151, 1, 4, 4, 16, false),
    EAC_R11_UNORM(153, 1, 4, 4, 8, false),
    EAC_R11G11_UNORM(155, 1, 4, 4, 16, false),
    ASTC_4X4_UNORM(157, 1, 4, 4, 16, false),
    ASTC_4X4_SRGB(158, 1, 4, 4, 16, true),
    ASTC_6X6_UNORM(163, 1, 6, 6, 16, false),
    ASTC_8X8_UNORM(171, 1, 8, 8, 16, false),
    ;

    public fun levelByteSize(
        width: Int,
        height: Int,
        depth: Int = 1,
    ): Int {
        val blocksX = max(1, (width + blockWidth - 1) / blockWidth)
        val blocksY = max(1, (height + blockHeight - 1) / blockHeight)
        return blocksX * blocksY * max(1, depth) * blockBytes
    }

    public companion object {
        public fun fromVkFormat(vkFormat: Int): Ktx2Format? = entries.firstOrNull { it.vkFormat == vkFormat }
    }
}

public enum class Ktx2Supercompression(
    public val code: Int,
) {
    NONE(0),
    BASIS_LZ(1),
    ZSTD(2),
    ZLIB(3),
    ;

    public companion object {
        public fun fromCode(code: Int): Ktx2Supercompression =
            entries.firstOrNull { it.code == code }
                ?: throw ImportException("unknown KTX2 supercompression scheme $code")
    }
}

@Suppress("LongParameterList") // KTX2 header record: one field per header word
public class Ktx2Image(
    public val format: Ktx2Format?,
    public val vkFormat: Int,
    public val width: Int,
    public val height: Int,
    public val depth: Int,
    public val layerCount: Int,
    public val faceCount: Int,
    public val levels: List<ByteArray>,
    public val supercompression: Ktx2Supercompression,
    public val keyValues: Map<String, String>,
    public val colorPrimaries: Int,
    public val transferFunction: Int,
) {
    public val levelCount: Int get() = levels.size
    public val isCubemap: Boolean get() = faceCount == 6

    public fun levelDimensions(level: Int): Triple<Int, Int, Int> =
        Triple(
            max(1, width shr level),
            max(1, height shr level),
            max(1, depth shr level),
        )

    /** Decodes an uncompressed RGBA8 base level to [TextureData]. */
    public fun toTextureData(): TextureData {
        val resolved = format ?: throw ImportException("unknown vkFormat $vkFormat cannot decode to TextureData")
        val level = levels.firstOrNull() ?: throw ImportException("KTX2 has no levels")
        return when (resolved) {
            Ktx2Format.R8G8B8A8_UNORM, Ktx2Format.R8G8B8A8_SRGB -> TextureData(width, height, level.copyOf(width * height * 4))
            Ktx2Format.B8G8R8A8_UNORM -> {
                val out = ByteArray(width * height * 4)
                for (i in 0 until width * height) {
                    out[i * 4] = level[i * 4 + 2]
                    out[i * 4 + 1] = level[i * 4 + 1]
                    out[i * 4 + 2] = level[i * 4]
                    out[i * 4 + 3] = level[i * 4 + 3]
                }
                TextureData(width, height, out)
            }
            Ktx2Format.R8_UNORM -> {
                val out = ByteArray(width * height * 4)
                for (i in 0 until width * height) {
                    out[i * 4] = level[i]
                    out[i * 4 + 1] = level[i]
                    out[i * 4 + 2] = level[i]
                    out[i * 4 + 3] = 0xFF.toByte()
                }
                TextureData(width, height, out)
            }
            Ktx2Format.BC1_RGB_UNORM, Ktx2Format.BC1_RGB_SRGB,
            Ktx2Format.BC1_RGBA_UNORM, Ktx2Format.BC1_RGBA_SRGB,
            -> BcCodec.decode(CompressedTexture(BlockFormat.BC1, width, height, level.copyOf()))
            Ktx2Format.BC3_UNORM, Ktx2Format.BC3_SRGB ->
                BcCodec.decode(CompressedTexture(BlockFormat.BC3, width, height, level.copyOf()))
            Ktx2Format.BC4_UNORM -> BcCodec.decode(CompressedTexture(BlockFormat.BC4, width, height, level.copyOf()))
            Ktx2Format.BC5_UNORM -> BcCodec.decode(CompressedTexture(BlockFormat.BC5, width, height, level.copyOf()))
            else -> throw ImportException("KTX2 format $resolved has no CPU decode path in the cooker")
        }
    }
}

public object Ktx2Codec {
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

    // Khronos DFD: color model / primaries / transfer values we emit.
    public const val DFD_MODEL_RGBSDA: Int = 1
    public const val DFD_PRIMARIES_BT709: Int = 1
    public const val DFD_TRANSFER_LINEAR: Int = 1
    public const val DFD_TRANSFER_SRGB: Int = 2

    public fun write(
        format: Ktx2Format,
        width: Int,
        height: Int,
        levels: List<ByteArray>,
        depth: Int = 1,
        layerCount: Int = 0,
        faceCount: Int = 1,
        supercompression: Ktx2Supercompression = Ktx2Supercompression.NONE,
        keyValues: Map<String, String> = emptyMap(),
    ): ByteArray {
        require(width > 0 && height > 0) { "KTX2 dimensions must be positive" }
        require(levels.isNotEmpty()) { "KTX2 needs at least one level" }
        require(faceCount == 1 || faceCount == 6) { "faceCount must be 1 or 6" }
        require(supercompression != Ktx2Supercompression.BASIS_LZ) {
            "cooker does not write BasisLZ supercompression (no ETC1S encoder)"
        }
        for ((level, data) in levels.withIndex()) {
            val levelWidth = max(1, width shr level)
            val levelHeight = max(1, height shr level)
            val levelDepth = max(1, depth shr level)
            val expected =
                format.levelByteSize(levelWidth, levelHeight, levelDepth) *
                    max(1, layerCount) * faceCount
            require(data.size == expected) {
                "KTX2 level $level has ${data.size} bytes, expected $expected for $format ${levelWidth}x$levelHeight"
            }
        }
        val storedLevels =
            levels.map { data ->
                when (supercompression) {
                    Ktx2Supercompression.ZLIB -> Deflate.zlibCompress(data)
                    Ktx2Supercompression.ZSTD -> ZstdEncoder.compress(data)
                    else -> data
                }
            }
        val dfd = buildDfd(format)
        val kvd = buildKeyValues(keyValues)
        val headerSize = 80
        val levelIndexSize = levels.size * 24
        val dfdOffset = headerSize + levelIndexSize
        val kvdOffset = if (kvd.isEmpty()) 0 else dfdOffset + dfd.size
        var dataOffset = dfdOffset + dfd.size + kvd.size
        // Level data is stored smallest-first in the file; the index still
        // lists level 0 first. Offsets must be 8-byte aligned for the
        // largest typeSize; we align every level to 8.
        val levelOffsets = LongArray(levels.size)
        val writeOrder = levels.indices.reversed()
        val padding = mutableMapOf<Int, Int>()
        for (level in writeOrder) {
            val aligned = (dataOffset + 7) / 8 * 8
            padding[level] = aligned - dataOffset
            dataOffset = aligned
            levelOffsets[level] = dataOffset.toLong()
            dataOffset += storedLevels[level].size
        }
        val out = ByteArray(dataOffset)
        IDENTIFIER.copyInto(out)
        var cursor = 12

        fun putU32(value: Int) {
            writeU32(out, cursor, value)
            cursor += 4
        }

        fun putU64(value: Long) {
            writeU64(out, cursor, value)
            cursor += 8
        }
        putU32(format.vkFormat)
        putU32(format.typeSize)
        putU32(width)
        putU32(height)
        putU32(if (depth > 1) depth else 0)
        putU32(layerCount)
        putU32(faceCount)
        putU32(levels.size)
        putU32(supercompression.code)
        putU32(dfdOffset)
        putU32(dfd.size)
        putU32(kvdOffset)
        putU32(kvd.size)
        putU64(0L) // supercompressionGlobalDataOffset
        putU64(0L) // supercompressionGlobalDataLength
        check(cursor == headerSize) { "KTX2 header size drift: $cursor" }
        for (level in levels.indices) {
            putU64(levelOffsets[level])
            putU64(storedLevels[level].size.toLong())
            putU64(levels[level].size.toLong())
        }
        dfd.copyInto(out, dfdOffset)
        if (kvd.isNotEmpty()) kvd.copyInto(out, kvdOffset)
        for (level in levels.indices) {
            storedLevels[level].copyInto(out, levelOffsets[level].toInt())
        }
        return out
    }

    /** Convenience: RGBA8 texture plus its full mip chain, sRGB or linear. */
    public fun writeTexture(
        texture: TextureData,
        srgb: Boolean = true,
        supercompression: Ktx2Supercompression = Ktx2Supercompression.NONE,
        keyValues: Map<String, String> = emptyMap(),
    ): ByteArray {
        val levels = texture.mipChain().map { it.rgba.copyOf() }
        return write(
            format = if (srgb) Ktx2Format.R8G8B8A8_SRGB else Ktx2Format.R8G8B8A8_UNORM,
            width = texture.width,
            height = texture.height,
            levels = levels,
            supercompression = supercompression,
            keyValues = keyValues + ("KTXwriter" to "Ma3d cooker"),
        )
    }

    public fun read(bytes: ByteArray): Ktx2Image {
        if (bytes.size < 80) throw ImportException("KTX2 file too small: ${bytes.size} bytes")
        for (i in IDENTIFIER.indices) {
            if (bytes[i] != IDENTIFIER[i]) throw ImportException("not a KTX2 file (bad identifier)")
        }

        fun u32(offset: Int): Int = readU32(bytes, offset)

        fun u64(offset: Int): Long = readU64(bytes, offset)
        val vkFormat = u32(12)
        val width = u32(20)
        val height = u32(24)
        val depth = max(1, u32(28))
        val layerCount = u32(32)
        val faceCount = u32(36)
        val levelCount = max(1, u32(40))
        val supercompression = Ktx2Supercompression.fromCode(u32(44))
        val dfdOffset = u32(48)
        val dfdLength = u32(52)
        val kvdOffset = u32(56)
        val kvdLength = u32(60)
        if (width <= 0 || height <= 0) throw ImportException("KTX2 has invalid dimensions ${width}x$height")
        if (80 + levelCount * 24 > bytes.size) throw ImportException("KTX2 level index overruns file")
        val levels = mutableListOf<ByteArray>()
        for (level in 0 until levelCount) {
            val indexOffset = 80 + level * 24
            val byteOffset = u64(indexOffset)
            val byteLength = u64(indexOffset + 8)
            val uncompressedLength = u64(indexOffset + 16)
            if (byteOffset < 0 || byteLength < 0 || byteOffset + byteLength > bytes.size) {
                throw ImportException("KTX2 level $level overruns file")
            }
            val stored = bytes.copyOfRange(byteOffset.toInt(), (byteOffset + byteLength).toInt())
            val data =
                when (supercompression) {
                    Ktx2Supercompression.NONE -> stored
                    Ktx2Supercompression.ZLIB -> Deflate.zlibDecompress(stored, uncompressedLength.toInt())
                    Ktx2Supercompression.BASIS_LZ ->
                        throw ImportException(
                            "KTX2 BasisLZ supercompression needs the ETC1S transcoder; " +
                                "inspect the file with BasisLzInspector for codebook/slice metadata",
                        )
                    Ktx2Supercompression.ZSTD -> Zstd.decompress(stored)
                }
            if (data.size.toLong() != uncompressedLength) {
                throw ImportException("KTX2 level $level decoded to ${data.size}, expected $uncompressedLength")
            }
            levels.add(data)
        }
        var primaries = DFD_PRIMARIES_BT709
        var transfer = DFD_TRANSFER_LINEAR
        if (dfdOffset > 0 && dfdLength >= 28 && dfdOffset + dfdLength <= bytes.size) {
            // DFD: totalSize u32, then descriptor block; primaries/transfer
            // sit at block offsets 13/14.
            primaries = bytes[dfdOffset + 4 + 9].toInt() and 0xFF
            transfer = bytes[dfdOffset + 4 + 10].toInt() and 0xFF
        }
        val keyValues =
            if (kvdOffset > 0 && kvdLength > 0 && kvdOffset + kvdLength <= bytes.size) {
                parseKeyValues(bytes.copyOfRange(kvdOffset, kvdOffset + kvdLength))
            } else {
                emptyMap()
            }
        return Ktx2Image(
            format = Ktx2Format.fromVkFormat(vkFormat),
            vkFormat = vkFormat,
            width = width,
            height = height,
            depth = depth,
            layerCount = layerCount,
            faceCount = faceCount,
            levels = levels,
            supercompression = supercompression,
            keyValues = keyValues,
            colorPrimaries = primaries,
            transferFunction = transfer,
        )
    }

    private fun buildDfd(format: Ktx2Format): ByteArray {
        // Basic DFD: one descriptor block, one sample per channel-ish.
        val samples = if (format.blockBytes >= 4 && format.blockWidth == 1) 4 else 1
        val blockSize = 24 + samples * 16
        val totalSize = 4 + blockSize
        val out = ByteArray(totalSize)
        writeU32(out, 0, totalSize)
        writeU16(out, 4, 0) // vendorId: Khronos
        writeU16(out, 6, 0) // descriptorType: basic
        writeU16(out, 8, 2) // versionNumber
        writeU16(out, 10, blockSize)
        out[12] = DFD_MODEL_RGBSDA.toByte()
        out[13] = DFD_PRIMARIES_BT709.toByte()
        out[14] = (if (format.srgb) DFD_TRANSFER_SRGB else DFD_TRANSFER_LINEAR).toByte()
        out[15] = 0 // flags: alpha straight
        out[16] = (format.blockWidth - 1).toByte()
        out[17] = (format.blockHeight - 1).toByte()
        out[18] = 0 // texelBlockDimension2
        out[19] = 0 // texelBlockDimension3
        out[20] = format.blockBytes.toByte() // bytesPlane0
        for (sample in 0 until samples) {
            val offset = 28 + sample * 16
            writeU16(out, offset, sample * format.typeSize * 8) // bitOffset
            out[offset + 2] = (format.typeSize * 8 - 1).toByte() // bitLength - 1
            out[offset + 3] = sample.toByte() // channel id
            // sample lower/upper bounds left zero (normalized formats).
        }
        return out
    }

    private fun buildKeyValues(keyValues: Map<String, String>): ByteArray {
        if (keyValues.isEmpty()) return ByteArray(0)
        val out = ArrayList<Byte>()
        for ((key, value) in keyValues.toSortedMap()) {
            val entry = key.encodeToByteArray() + byteArrayOf(0) + value.encodeToByteArray() + byteArrayOf(0)
            val sizeBytes = ByteArray(4)
            writeU32(sizeBytes, 0, entry.size)
            for (byte in sizeBytes) out.add(byte)
            for (byte in entry) out.add(byte)
            val padding = (4 - entry.size % 4) % 4
            repeat(padding) { out.add(0) }
        }
        return ByteArray(out.size) { out[it] }
    }

    private fun parseKeyValues(bytes: ByteArray): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        var offset = 0
        while (offset + 4 <= bytes.size) {
            val size = readU32(bytes, offset)
            offset += 4
            if (size <= 0 || offset + size > bytes.size) break
            val entry = bytes.copyOfRange(offset, offset + size)
            val separator = entry.indexOf(0)
            if (separator > 0) {
                val key = entry.copyOfRange(0, separator).decodeToString()
                var valueBytes = entry.copyOfRange(separator + 1, entry.size)
                if (valueBytes.isNotEmpty() && valueBytes[valueBytes.size - 1].toInt() == 0) {
                    valueBytes = valueBytes.copyOf(valueBytes.size - 1)
                }
                result[key] = valueBytes.decodeToString()
            }
            offset += size + (4 - size % 4) % 4
        }
        return result
    }

    internal fun writeU32(
        bytes: ByteArray,
        offset: Int,
        value: Int,
    ) {
        for (i in 0 until 4) bytes[offset + i] = (value ushr (i * 8)).toByte()
    }

    internal fun writeU16(
        bytes: ByteArray,
        offset: Int,
        value: Int,
    ) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
    }

    internal fun writeU64(
        bytes: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) bytes[offset + i] = (value ushr (i * 8)).toByte()
    }

    internal fun readU32(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    internal fun readU64(
        bytes: ByteArray,
        offset: Int,
    ): Long {
        var value = 0L
        for (i in 7 downTo 0) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
        }
        return value
    }
}

/** IEEE 754 binary16 conversion, round-to-nearest-even. */
public object HalfFloat {
    public fun toFloat(bits: Int): Float {
        val sign = (bits ushr 15) and 1
        val exponent = (bits ushr 10) and 0x1F
        val fraction = bits and 0x3FF
        val value =
            when {
                exponent == 0 -> {
                    if (fraction == 0) {
                        0f
                    } else {
                        // Subnormal: normalize.
                        var mantissa = fraction
                        var exp = -14
                        while (mantissa and 0x400 == 0) {
                            mantissa = mantissa shl 1
                            exp--
                        }
                        mantissa = mantissa and 0x3FF
                        Float.fromBits(((exp + 127) shl 23) or (mantissa shl 13))
                    }
                }
                exponent == 31 -> if (fraction == 0) Float.POSITIVE_INFINITY else Float.NaN
                else -> Float.fromBits(((exponent - 15 + 127) shl 23) or (fraction shl 13))
            }
        return if (sign == 1) -value else value
    }

    public fun fromFloat(value: Float): Int {
        if (value.isNaN()) return 0x7E00
        val bits = value.toRawBits()
        val sign = (bits ushr 16) and 0x8000
        val exponent = ((bits ushr 23) and 0xFF) - 127
        val fraction = bits and 0x7FFFFF
        return when {
            exponent >= 16 -> sign or 0x7C00
            exponent >= -14 -> {
                var halfExponent = exponent + 15
                var halfFraction = fraction ushr 13
                // Round to nearest even on the dropped bits.
                val dropped = fraction and 0x1FFF
                if (dropped > 0x1000 || (dropped == 0x1000 && halfFraction and 1 == 1)) {
                    halfFraction++
                    if (halfFraction == 0x400) {
                        halfFraction = 0
                        halfExponent++
                        if (halfExponent >= 31) return sign or 0x7C00
                    }
                }
                sign or (halfExponent shl 10) or halfFraction
            }
            exponent >= -24 -> {
                val mantissa = fraction or 0x800000
                val shift = -14 - exponent
                var halfFraction = mantissa ushr (13 + shift)
                val droppedMask = (1 shl (13 + shift)) - 1
                val dropped = mantissa and droppedMask
                val halfway = 1 shl (12 + shift)
                if (dropped > halfway || (dropped == halfway && halfFraction and 1 == 1)) {
                    halfFraction++
                }
                sign or halfFraction
            }
            else -> sign
        }
    }
}

public enum class ExrCompression(
    public val code: Int,
    public val linesPerChunk: Int,
) {
    NONE(0, 1),
    RLE(1, 1),
    ZIPS(2, 1),
    ZIP(3, 16),
    PIZ(4, 32),
    PXR24(5, 16),
    B44(6, 32),
    B44A(7, 32),
    DWAA(8, 32),
    DWAB(9, 256),
    ;

    public companion object {
        public fun fromCode(code: Int): ExrCompression =
            entries.firstOrNull { it.code == code }
                ?: throw ImportException("unknown EXR compression $code")
    }
}

public enum class ExrPixelType(
    public val code: Int,
    public val byteSize: Int,
) {
    UINT(0, 4),
    HALF(1, 2),
    FLOAT(2, 4),
    ;

    public companion object {
        public fun fromCode(code: Int): ExrPixelType =
            entries.firstOrNull { it.code == code }
                ?: throw ImportException("unknown EXR pixel type $code")
    }
}

public data class ExrChannel(
    public val name: String,
    public val pixelType: ExrPixelType,
    public val xSampling: Int = 1,
    public val ySampling: Int = 1,
)

public class ExrImage(
    public val width: Int,
    public val height: Int,
    public val channels: List<ExrChannel>,
    public val channelData: Map<String, FloatArray>,
    public val compression: ExrCompression,
    public val attributes: Map<String, String>,
) {
    public fun channel(name: String): FloatArray = channelData[name] ?: throw ImportException("EXR has no channel '$name'")

    /** RGB(A) float image; missing alpha becomes 1, missing color 0. */
    public fun toHdrImage(): HdrImage {
        val red = channelData["R"]
        val green = channelData["G"]
        val blue = channelData["B"]
        val luminance = channelData["Y"]
        val rgb = FloatArray(width * height * 3)
        for (i in 0 until width * height) {
            rgb[i * 3] = red?.getOrElse(i) { 0f } ?: luminance?.getOrElse(i) { 0f } ?: 0f
            rgb[i * 3 + 1] = green?.getOrElse(i) { 0f } ?: luminance?.getOrElse(i) { 0f } ?: 0f
            rgb[i * 3 + 2] = blue?.getOrElse(i) { 0f } ?: luminance?.getOrElse(i) { 0f } ?: 0f
        }
        return HdrImage(width, height, rgb)
    }
}

public object ExrCodec {
    // File bytes are 76 2F 31 01; read/written little-endian this is
    // the integer below. (The previous value byte-swapped the magic:
    // self-consistent, but no reference EXR reader accepted it.)
    private const val MAGIC: Int = 0x01312F76

    private class ExrHeader(
        val channels: List<ExrChannel>,
        val compression: ExrCompression,
        val dataWindow: IntArray,
        val attributes: Map<String, String>,
        val chunkTableOffset: Int,
    )

    public fun read(bytes: ByteArray): ExrImage {
        val header = parseHeader(bytes)
        val window = header.dataWindow
        val minX = window[0]
        val minY = window[1]
        val width = window[2] - window[0] + 1
        val height = window[3] - window[1] + 1
        if (width <= 0 || height <= 0 || width > 65536 || height > 65536) {
            throw ImportException("EXR has invalid dimensions ${width}x$height")
        }
        if (header.channels.isEmpty()) throw ImportException("EXR has no channels")
        val linesPerChunk = header.compression.linesPerChunk
        val chunkCount = (height + linesPerChunk - 1) / linesPerChunk
        val offset = header.chunkTableOffset
        if (offset + chunkCount * 8 > bytes.size) throw ImportException("EXR chunk offset table truncated")
        val chunkOffsets = LongArray(chunkCount) { Ktx2Codec.readU64(bytes, offset + it * 8) }
        val sortedChannels = header.channels.sortedBy { it.name }
        val channelData =
            sortedChannels.associate { channel ->
                val sampledWidth = sampledSize(width, minX, channel.xSampling)
                val sampledHeight = sampledSize(height, minY, channel.ySampling)
                channel.name to FloatArray(sampledWidth * sampledHeight)
            }
        for (chunk in 0 until chunkCount) {
            decodeChunk(bytes, chunk, chunkOffsets, header, sortedChannels, channelData)
        }
        return ExrImage(width, height, sortedChannels, channelData, header.compression, header.attributes)
    }

    private fun parseHeader(bytes: ByteArray): ExrHeader {
        if (bytes.size < 8) throw ImportException("EXR file too small")
        if (Ktx2Codec.readU32(bytes, 0) != MAGIC) throw ImportException("not an EXR file (bad magic)")
        val version = Ktx2Codec.readU32(bytes, 4)
        if (version and 0xFF != 2) throw ImportException("unsupported EXR version ${version and 0xFF}")
        if (version and 0x200 != 0) throw ImportException("tiled EXR is not supported by the cooker importer")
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
        return ExrHeader(channels, compression, window, attributes, offset)
    }

    private fun decodeChunk(
        bytes: ByteArray,
        chunk: Int,
        chunkOffsets: LongArray,
        header: ExrHeader,
        sortedChannels: List<ExrChannel>,
        channelData: Map<String, FloatArray>,
    ) {
        val window = header.dataWindow
        val minX = window[0]
        val minY = window[1]
        val width = window[2] - window[0] + 1
        val height = window[3] - window[1] + 1
        val linesPerChunk = header.compression.linesPerChunk
        val chunkOffset = chunkOffsets[chunk].toInt()
        if (chunkOffset < 0 || chunkOffset + 8 > bytes.size) throw ImportException("EXR chunk $chunk offset invalid")
        val yCoordinate = Ktx2Codec.readU32(bytes, chunkOffset)
        val dataSize = Ktx2Codec.readU32(bytes, chunkOffset + 4)
        if (dataSize < 0 || chunkOffset + 8 + dataSize > bytes.size) {
            throw ImportException("EXR chunk $chunk overruns file")
        }
        val packed = bytes.copyOfRange(chunkOffset + 8, chunkOffset + 8 + dataSize)
        val firstLine = yCoordinate - minY
        val lineCount = minOf(linesPerChunk, height - firstLine)
        val rawSize = rawChunkSize(sortedChannels, width, minX, minY + firstLine, lineCount)
        val raw = unpackChunk(packed, header.compression, rawSize)
        if (raw.size < rawSize) throw ImportException("EXR chunk $chunk decoded short: ${raw.size} < $rawSize")
        scatterChunk(raw, sortedChannels, channelData, width, minX, minY, firstLine, lineCount)
    }

    private fun unpackChunk(
        packed: ByteArray,
        compression: ExrCompression,
        rawSize: Int,
    ): ByteArray =
        when (compression) {
            ExrCompression.NONE -> packed
            ExrCompression.RLE -> if (packed.size == rawSize) packed else exrRleDecode(packed, rawSize)
            ExrCompression.ZIP, ExrCompression.ZIPS ->
                if (packed.size == rawSize) packed else exrZipDecode(packed, rawSize)
            else -> throw ImportException("EXR compression $compression is not decoded by the cooker")
        }

    private fun scatterChunk(
        raw: ByteArray,
        sortedChannels: List<ExrChannel>,
        channelData: Map<String, FloatArray>,
        width: Int,
        minX: Int,
        minY: Int,
        firstLine: Int,
        lineCount: Int,
    ) {
        var cursor = 0
        for (line in 0 until lineCount) {
            val y = minY + firstLine + line
            for (channel in sortedChannels) {
                if (y % channel.ySampling != 0) continue
                val sampledWidth = sampledSize(width, minX, channel.xSampling)
                val row = (y - minY) / channel.ySampling
                val target = channelData.getValue(channel.name)
                for (x in 0 until sampledWidth) {
                    val (value, next) = readSample(raw, cursor, channel.pixelType)
                    target[row * sampledWidth + x] = value
                    cursor = next
                }
            }
        }
    }

    private fun readSample(
        raw: ByteArray,
        cursor: Int,
        pixelType: ExrPixelType,
    ): Pair<Float, Int> =
        when (pixelType) {
            ExrPixelType.HALF -> {
                val bits = (raw[cursor].toInt() and 0xFF) or ((raw[cursor + 1].toInt() and 0xFF) shl 8)
                HalfFloat.toFloat(bits) to cursor + 2
            }
            ExrPixelType.FLOAT -> Float.fromBits(Ktx2Codec.readU32(raw, cursor)) to cursor + 4
            ExrPixelType.UINT -> (Ktx2Codec.readU32(raw, cursor).toLong() and 0xFFFFFFFFL).toFloat() to cursor + 4
        }

    /** Writes a scanline EXR with HALF channels (R,G,B[,A]) and ZIP. */
    public fun write(
        width: Int,
        height: Int,
        channels: Map<String, FloatArray>,
        compression: ExrCompression = ExrCompression.ZIP,
        pixelType: ExrPixelType = ExrPixelType.HALF,
    ): ByteArray {
        require(width > 0 && height > 0) { "EXR dimensions must be positive" }
        require(channels.isNotEmpty()) { "EXR needs at least one channel" }
        for ((name, data) in channels) {
            require(data.size == width * height) { "EXR channel '$name' size ${data.size} != ${width * height}" }
        }
        require(
            compression == ExrCompression.NONE ||
                compression == ExrCompression.ZIP ||
                compression == ExrCompression.ZIPS ||
                compression == ExrCompression.RLE,
        ) { "cooker writes NONE/RLE/ZIP EXR, not $compression" }
        val sortedNames = channels.keys.sorted()
        val headerBytes = buildHeader(sortedNames, pixelType, compression, width, height)
        val linesPerChunk = compression.linesPerChunk
        val chunkCount = (height + linesPerChunk - 1) / linesPerChunk
        val chunks =
            (0 until chunkCount).map { chunk ->
                val firstLine = chunk * linesPerChunk
                val lineCount = minOf(linesPerChunk, height - firstLine)
                encodeChunk(width, sortedNames, channels, pixelType, compression, firstLine, lineCount)
            }
        val tableSize = chunkCount * 8
        var nextOffset = headerBytes.size + tableSize
        val out = ByteArray(nextOffset + chunks.sumOf { it.size })
        headerBytes.copyInto(out)
        for ((index, chunk) in chunks.withIndex()) {
            Ktx2Codec.writeU64(out, headerBytes.size + index * 8, nextOffset.toLong())
            chunk.copyInto(out, nextOffset)
            nextOffset += chunk.size
        }
        return out
    }

    private fun buildHeader(
        sortedNames: List<String>,
        pixelType: ExrPixelType,
        compression: ExrCompression,
        width: Int,
        height: Int,
    ): ByteArray {
        val header = ArrayList<Byte>()

        fun addBytes(data: ByteArray) {
            for (byte in data) header.add(byte)
        }

        fun addU32(value: Int) {
            val bytes = ByteArray(4)
            Ktx2Codec.writeU32(bytes, 0, value)
            addBytes(bytes)
        }

        fun attribute(
            name: String,
            type: String,
            value: ByteArray,
        ) {
            addBytes(name.encodeToByteArray())
            header.add(0)
            addBytes(type.encodeToByteArray())
            header.add(0)
            addU32(value.size)
            addBytes(value)
        }
        addU32(MAGIC)
        addU32(2)
        val channelList = ArrayList<Byte>()
        for (name in sortedNames) {
            for (byte in name.encodeToByteArray()) channelList.add(byte)
            channelList.add(0)
            val entry = ByteArray(16)
            Ktx2Codec.writeU32(entry, 0, pixelType.code)
            entry[4] = 0
            Ktx2Codec.writeU32(entry, 8, 1)
            Ktx2Codec.writeU32(entry, 12, 1)
            for (byte in entry) channelList.add(byte)
        }
        channelList.add(0)
        attribute("channels", "chlist", ByteArray(channelList.size) { channelList[it] })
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
        header.add(0)
        return ByteArray(header.size) { header[it] }
    }

    private fun encodeChunk(
        width: Int,
        sortedNames: List<String>,
        channels: Map<String, FloatArray>,
        pixelType: ExrPixelType,
        compression: ExrCompression,
        firstLine: Int,
        lineCount: Int,
    ): ByteArray {
        val raw = ArrayList<Byte>()
        for (line in 0 until lineCount) {
            val y = firstLine + line
            for (name in sortedNames) {
                val data = channels.getValue(name)
                for (x in 0 until width) {
                    appendSample(raw, data[y * width + x], pixelType)
                }
            }
        }
        val rawBytes = ByteArray(raw.size) { raw[it] }
        val packed =
            when (compression) {
                ExrCompression.NONE -> rawBytes
                ExrCompression.RLE -> exrRleEncode(rawBytes).takeIf { it.size < rawBytes.size } ?: rawBytes
                else -> exrZipEncode(rawBytes).takeIf { it.size < rawBytes.size } ?: rawBytes
            }
        val chunkBytes = ByteArray(8 + packed.size)
        Ktx2Codec.writeU32(chunkBytes, 0, firstLine)
        Ktx2Codec.writeU32(chunkBytes, 4, packed.size)
        packed.copyInto(chunkBytes, 8)
        return chunkBytes
    }

    private fun appendSample(
        raw: ArrayList<Byte>,
        value: Float,
        pixelType: ExrPixelType,
    ) {
        when (pixelType) {
            ExrPixelType.HALF -> {
                val bits = HalfFloat.fromFloat(value)
                raw.add(bits.toByte())
                raw.add((bits ushr 8).toByte())
            }
            ExrPixelType.FLOAT -> {
                val bytes = ByteArray(4)
                Ktx2Codec.writeU32(bytes, 0, value.toRawBits())
                for (byte in bytes) raw.add(byte)
            }
            ExrPixelType.UINT -> {
                val bytes = ByteArray(4)
                Ktx2Codec.writeU32(bytes, 0, value.toLong().toInt())
                for (byte in bytes) raw.add(byte)
            }
        }
    }

    private fun parseChannelList(value: ByteArray): List<ExrChannel> {
        val channels = mutableListOf<ExrChannel>()
        var offset = 0
        while (offset < value.size && value[offset].toInt() != 0) {
            val nameEnd = indexOfZero(value, offset)
            val name = value.copyOfRange(offset, nameEnd).decodeToString()
            offset = nameEnd + 1
            if (offset + 12 > value.size) throw ImportException("EXR channel '$name' truncated")
            val pixelType = ExrPixelType.fromCode(Ktx2Codec.readU32(value, offset))
            val xSampling = Ktx2Codec.readU32(value, offset + 8)
            val ySampling = if (offset + 16 <= value.size) Ktx2Codec.readU32(value, offset + 12) else 1
            // Entry layout: type(4) pLinear(1) reserved(3) xSampling(4) ySampling(4).
            channels.add(ExrChannel(name, pixelType, max(1, xSampling), max(1, ySampling)))
            offset += 16
        }
        return channels
    }

    private fun sampledSize(
        size: Int,
        minimum: Int,
        sampling: Int,
    ): Int {
        if (sampling <= 1) return size
        val first = ((minimum + sampling - 1) / sampling) * sampling
        if (first >= minimum + size) return 0
        return (minimum + size - 1 - first) / sampling + 1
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

    /** EXR ZIP: split even/odd bytes, delta-predict, zlib. */
    internal fun exrZipEncode(raw: ByteArray): ByteArray {
        val reordered = ByteArray(raw.size)
        var writeIndex = 0
        var readIndex = 0
        while (readIndex < raw.size) {
            reordered[writeIndex++] = raw[readIndex]
            readIndex += 2
        }
        readIndex = 1
        while (readIndex < raw.size) {
            reordered[writeIndex++] = raw[readIndex]
            readIndex += 2
        }
        var previous = reordered[0].toInt() and 0xFF
        for (i in 1 until reordered.size) {
            val current = reordered[i].toInt() and 0xFF
            reordered[i] = (current - previous + 128).toByte()
            previous = current
        }
        return Deflate.zlibCompress(reordered)
    }

    internal fun exrZipDecode(
        packed: ByteArray,
        rawSize: Int,
    ): ByteArray {
        val reordered = Deflate.zlibDecompress(packed, rawSize)
        if (reordered.isEmpty()) return reordered
        var previous = reordered[0].toInt() and 0xFF
        for (i in 1 until reordered.size) {
            val delta = (reordered[i].toInt() and 0xFF) - 128
            val current = (previous + delta) and 0xFF
            reordered[i] = current.toByte()
            previous = current
        }
        val out = ByteArray(reordered.size)
        val half = (reordered.size + 1) / 2
        var readIndex = 0
        var writeIndex = 0
        while (writeIndex < reordered.size) {
            out[writeIndex] = reordered[readIndex++]
            writeIndex += 2
        }
        writeIndex = 1
        while (writeIndex < reordered.size) {
            out[writeIndex] = reordered[half + (writeIndex - 1) / 2]
            writeIndex += 2
        }
        return out
    }

    /** EXR RLE: signed count byte, negative = literal run. */
    internal fun exrRleEncode(raw: ByteArray): ByteArray {
        // Apply the same even/odd split + delta predictor as ZIP first;
        // that is what the EXR RLE scheme actually compresses.
        val reordered = ByteArray(raw.size)
        var writeIndex = 0
        var readIndex = 0
        while (readIndex < raw.size) {
            reordered[writeIndex++] = raw[readIndex]
            readIndex += 2
        }
        readIndex = 1
        while (readIndex < raw.size) {
            reordered[writeIndex++] = raw[readIndex]
            readIndex += 2
        }
        if (reordered.isNotEmpty()) {
            var previous = reordered[0].toInt() and 0xFF
            for (i in 1 until reordered.size) {
                val current = reordered[i].toInt() and 0xFF
                reordered[i] = (current - previous + 128).toByte()
                previous = current
            }
        }
        val out = ArrayList<Byte>()
        var index = 0
        while (index < reordered.size) {
            var runLength = 1
            while (index + runLength < reordered.size &&
                reordered[index + runLength] == reordered[index] &&
                runLength < 127
            ) {
                runLength++
            }
            if (runLength >= 3) {
                out.add((runLength - 1).toByte())
                out.add(reordered[index])
                index += runLength
            } else {
                val literalStart = index
                index++
                while (index < reordered.size && index - literalStart < 128) {
                    var ahead = 1
                    while (index + ahead < reordered.size &&
                        reordered[index + ahead] == reordered[index] &&
                        ahead < 3
                    ) {
                        ahead++
                    }
                    if (ahead >= 3) break
                    index++
                }
                val literalLength = index - literalStart
                out.add((-(literalLength)).toByte())
                for (i in literalStart until index) out.add(reordered[i])
            }
        }
        return ByteArray(out.size) { out[it] }
    }

    internal fun exrRleDecode(
        packed: ByteArray,
        rawSize: Int,
    ): ByteArray {
        val reordered = ArrayList<Byte>(rawSize)
        var index = 0
        while (index < packed.size) {
            val count = packed[index].toInt()
            index++
            if (count < 0) {
                val length = -count
                if (index + length > packed.size) throw ImportException("EXR RLE literal overruns chunk")
                repeat(length) { reordered.add(packed[index++]) }
            } else {
                if (index >= packed.size) throw ImportException("EXR RLE run missing value")
                val value = packed[index++]
                repeat(count + 1) { reordered.add(value) }
            }
        }
        val bytes = ByteArray(reordered.size) { reordered[it] }
        if (bytes.isEmpty()) return bytes
        var previous = bytes[0].toInt() and 0xFF
        for (i in 1 until bytes.size) {
            val delta = (bytes[i].toInt() and 0xFF) - 128
            val current = (previous + delta) and 0xFF
            bytes[i] = current.toByte()
            previous = current
        }
        val out = ByteArray(bytes.size)
        val half = (bytes.size + 1) / 2
        var readIndex = 0
        var writeIndex = 0
        while (writeIndex < bytes.size) {
            out[writeIndex] = bytes[readIndex++]
            writeIndex += 2
        }
        writeIndex = 1
        while (writeIndex < bytes.size) {
            out[writeIndex] = bytes[half + (writeIndex - 1) / 2]
            writeIndex += 2
        }
        return out
    }

    private fun indexOfZero(
        bytes: ByteArray,
        from: Int,
    ): Int {
        var index = from
        while (index < bytes.size && bytes[index].toInt() != 0) index++
        if (index >= bytes.size) throw ImportException("unterminated EXR header string")
        return index
    }
}

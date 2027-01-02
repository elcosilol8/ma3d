package dev.ma3d.content

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * BC1-BC5 block compression variants and the DDS container.
 *
 * This complements the cook pipeline's BcCodec (BC1/BC3/BC4/BC5)
 * with the variants it does not cover: BC2 explicit alpha, the
 * SNORM forms of BC4/BC5, 16-bit channel decode, and DDS files.
 *
 * Decoding follows the DirectX BC specification exactly: RGB565
 * endpoints with the two interpolation modes, BC2 explicit alpha,
 * BC3/BC4/BC5 interpolated alpha/channel blocks in both the
 * 8-value and the 6-value-plus-extremes modes, and signed (SNORM)
 * variants of BC4/BC5. Encoding is a quality baseline, not a
 * production compressor: colour endpoints come from the block's
 * bounding box in RGB565 space with the classic inset, alpha/channel
 * endpoints from the value range, and every pixel picks its nearest
 * interpolated value. That is honest, deterministic and good enough
 * for previews and tests; it does not cluster-search like bcenc or
 * ISPC, and BC6H/BC7 are not implemented (the DDS reader reports
 * them and refuses to decode rather than faking pixels).
 *
 * Verification: hand-derived block vectors from the specification
 * (endpoint interpolation, both alpha modes, punch-through alpha,
 * SNORM expansion) plus encode/decode PSNR bounds and DDS
 * write/parse round-trips in Wave8BcDdsTest. No reference DDS file
 * was available in this environment, so container field offsets are
 * spec-derived.
 */
public enum class BcVariant(
    public val blockBytes: Int,
    public val channels: Int,
    public val isSigned: Boolean,
) {
    BC1(8, 4, false),
    BC2(16, 4, false),
    BC3(16, 4, false),
    BC4(8, 1, false),
    BC4_SNORM(8, 1, true),
    BC5(16, 2, false),
    BC5_SNORM(16, 2, true),
}

/** A BC-compressed texture: [data] holds 4x4 blocks, row-major. */
public class BcVariantTexture(
    public val format: BcVariant,
    public val width: Int,
    public val height: Int,
    public val data: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "BC texture dimensions must be positive" }
        require(data.size == expectedBytes(format, width, height)) {
            "BC data size ${data.size} does not match $format ${width}x$height"
        }
    }

    public val blocksX: Int get() = (width + 3) / 4
    public val blocksY: Int get() = (height + 3) / 4

    public companion object {
        public fun expectedBytes(
            format: BcVariant,
            width: Int,
            height: Int,
        ): Int = ((width + 3) / 4) * ((height + 3) / 4) * format.blockBytes
    }
}

public object BcVariantCodec {
    /** Decodes to RGBA8. BC4 fills G/B with 0; BC5 fills B with 0. */
    public fun decode(texture: BcVariantTexture): TextureData {
        val rgba = ByteArray(texture.width * texture.height * 4)
        var offset = 0
        for (by in 0 until texture.blocksY) {
            for (bx in 0 until texture.blocksX) {
                val block = texture.data.copyOfRange(offset, offset + texture.format.blockBytes)
                offset += texture.format.blockBytes
                val pixels = decodeBlockRgba(texture.format, block)
                scatter(texture, rgba, pixels, bx, by)
            }
        }
        return TextureData(texture.width, texture.height, rgba)
    }

    /**
     * Decodes BC4/BC5 (either signedness) to interleaved 16-bit
     * samples: UNORM expands to 0..65535, SNORM to -32768..32767.
     */
    public fun decodeToS16(texture: BcVariantTexture): ShortArray {
        require(texture.format.channels in 1..2) { "decodeToS16 needs BC4/BC5, got ${texture.format}" }
        val channels = texture.format.channels
        val out = ShortArray(texture.width * texture.height * channels)
        var offset = 0
        for (by in 0 until texture.blocksY) {
            for (bx in 0 until texture.blocksX) {
                val block = texture.data.copyOfRange(offset, offset + texture.format.blockBytes)
                offset += texture.format.blockBytes
                val values = decodeBlockChannels(texture.format, block)
                scatterS16(texture, out, values, bx, by)
            }
        }
        return out
    }

    private fun scatterS16(
        texture: BcVariantTexture,
        out: ShortArray,
        values: IntArray,
        bx: Int,
        by: Int,
    ) {
        val channels = texture.format.channels
        for (y in 0 until 4) {
            for (x in 0 until 4) {
                val sx = bx * 4 + x
                val sy = by * 4 + y
                if (sx < texture.width && sy < texture.height) {
                    for (channel in 0 until channels) {
                        val raw = values[(y * 4 + x) * channels + channel]
                        out[(sy * texture.width + sx) * channels + channel] =
                            expandChannel(texture.format.isSigned, raw).toShort()
                    }
                }
            }
        }
    }

    /** Encodes RGBA8. For BC4 the R channel is used; BC5 uses R and G. */
    public fun encode(
        texture: TextureData,
        format: BcVariant,
    ): BcVariantTexture {
        val out = ByteArray(BcVariantTexture.expectedBytes(format, texture.width, texture.height))
        var offset = 0
        val blocksX = (texture.width + 3) / 4
        val blocksY = (texture.height + 3) / 4
        for (by in 0 until blocksY) {
            for (bx in 0 until blocksX) {
                val pixels = gather(texture, bx, by)
                encodeBlock(format, pixels).copyInto(out, offset)
                offset += format.blockBytes
            }
        }
        return BcVariantTexture(format, texture.width, texture.height, out)
    }

    /** Encodes a full mip chain, level 0 first. */
    public fun encodeMipChain(
        texture: TextureData,
        format: BcVariant,
    ): List<BcVariantTexture> = texture.mipChain().map { encode(it, format) }

    /** PSNR in dB of [decoded] against [original]; +inf when identical. */
    public fun psnr(
        original: TextureData,
        decoded: TextureData,
    ): Double {
        require(original.width == decoded.width && original.height == decoded.height) {
            "PSNR needs matching dimensions"
        }
        var squaredError = 0.0
        for (index in original.rgba.indices) {
            val diff = (original.rgba[index].toInt() and 0xFF) - (decoded.rgba[index].toInt() and 0xFF)
            squaredError += diff.toDouble() * diff
        }
        if (squaredError == 0.0) return Double.POSITIVE_INFINITY
        val mse = squaredError / original.rgba.size
        return 10.0 * log10(255.0 * 255.0 / mse)
    }

    /** RMSE over all RGBA channels. */
    public fun rmse(
        original: TextureData,
        decoded: TextureData,
    ): Double {
        val value = psnr(original, decoded)
        return if (value.isInfinite()) 0.0 else 255.0 / Math.pow(10.0, value / 20.0)
    }

    // ------------------------------------------------------------------
    // Block decode
    // ------------------------------------------------------------------

    /** Decodes one block to 16 RGBA pixels (64 bytes), row-major. */
    public fun decodeBlockRgba(
        format: BcVariant,
        block: ByteArray,
    ): ByteArray {
        require(block.size == format.blockBytes) { "BC block must be ${format.blockBytes} bytes" }
        val out = ByteArray(64)
        when (format) {
            BcVariant.BC1 -> decodeColorBlock(block, 0, punchThrough = true, out)
            BcVariant.BC2 -> {
                decodeColorBlock(block, 8, punchThrough = false, out)
                for (pixel in 0 until 16) {
                    val byte = block[pixel / 2].toInt() and 0xFF
                    val nibble = if (pixel % 2 == 0) byte and 15 else byte shr 4
                    out[pixel * 4 + 3] = (nibble * 17).toByte()
                }
            }
            BcVariant.BC3 -> {
                decodeColorBlock(block, 8, punchThrough = false, out)
                val alpha = decodeChannelBlock(block, 0, signed = false)
                for (pixel in 0 until 16) out[pixel * 4 + 3] = alpha[pixel].toByte()
            }
            BcVariant.BC4, BcVariant.BC4_SNORM, BcVariant.BC5, BcVariant.BC5_SNORM -> {
                val values = decodeBlockChannels(format, block)
                for (pixel in 0 until 16) {
                    for (channel in 0 until 3) {
                        val raw =
                            if (channel < format.channels) {
                                values[pixel * format.channels + channel]
                            } else {
                                0
                            }
                        out[pixel * 4 + channel] = channelToByte(format.isSigned, raw).toByte()
                    }
                    out[pixel * 4 + 3] = 0xFF.toByte()
                }
            }
        }
        return out
    }

    /**
     * Decodes one BC4/BC5 block to interleaved channel values in the
     * native domain: 0..255 unsigned, -128..127 signed.
     */
    public fun decodeBlockChannels(
        format: BcVariant,
        block: ByteArray,
    ): IntArray {
        require(format.channels in 1..2) { "channel decode needs BC4/BC5, got $format" }
        require(block.size == format.blockBytes) { "BC block must be ${format.blockBytes} bytes" }
        val first = decodeChannelBlock(block, 0, format.isSigned)
        if (format.channels == 1) return first
        val second = decodeChannelBlock(block, 8, format.isSigned)
        val out = IntArray(32)
        for (pixel in 0 until 16) {
            out[pixel * 2] = first[pixel]
            out[pixel * 2 + 1] = second[pixel]
        }
        return out
    }

    private fun decodeColorBlock(
        block: ByteArray,
        offset: Int,
        punchThrough: Boolean,
        out: ByteArray,
    ) {
        val c0 = readU16(block, offset)
        val c1 = readU16(block, offset + 2)
        val colors = colorPalette(c0, c1, punchThrough)
        val indices = readU32(block, offset + 4)
        for (pixel in 0 until 16) {
            val index = ((indices ushr (pixel * 2)) and 3).toInt()
            val color = colors[index]
            out[pixel * 4] = color[0].toByte()
            out[pixel * 4 + 1] = color[1].toByte()
            out[pixel * 4 + 2] = color[2].toByte()
            out[pixel * 4 + 3] = color[3].toByte()
        }
    }

    /** The four interpolated RGBA colours of a BC colour block. */
    public fun colorPalette(
        c0: Int,
        c1: Int,
        punchThrough: Boolean,
    ): Array<IntArray> {
        val first = expand565(c0)
        val second = expand565(c1)
        return if (c0 > c1 || !punchThrough) {
            arrayOf(
                intArrayOf(first[0], first[1], first[2], 255),
                intArrayOf(second[0], second[1], second[2], 255),
                intArrayOf(
                    (2 * first[0] + second[0]) / 3,
                    (2 * first[1] + second[1]) / 3,
                    (2 * first[2] + second[2]) / 3,
                    255,
                ),
                intArrayOf(
                    (first[0] + 2 * second[0]) / 3,
                    (first[1] + 2 * second[1]) / 3,
                    (first[2] + 2 * second[2]) / 3,
                    255,
                ),
            )
        } else {
            arrayOf(
                intArrayOf(first[0], first[1], first[2], 255),
                intArrayOf(second[0], second[1], second[2], 255),
                intArrayOf(
                    (first[0] + second[0]) / 2,
                    (first[1] + second[1]) / 2,
                    (first[2] + second[2]) / 2,
                    255,
                ),
                intArrayOf(0, 0, 0, 0),
            )
        }
    }

    /** RGB565 to 8-bit channels with bit replication. */
    public fun expand565(value: Int): IntArray {
        val r5 = (value shr 11) and 31
        val g6 = (value shr 5) and 63
        val b5 = value and 31
        return intArrayOf(
            (r5 shl 3) or (r5 shr 2),
            (g6 shl 2) or (g6 shr 4),
            (b5 shl 3) or (b5 shr 2),
        )
    }

    /** 8-bit channels to the nearest RGB565 value (truncating quantize). */
    public fun pack565(
        r: Int,
        g: Int,
        b: Int,
    ): Int = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)

    /**
     * The eight interpolated values of a BC3-alpha/BC4 channel block
     * for endpoints [a0]/[a1] in the native domain.
     */
    public fun channelPalette(
        a0: Int,
        a1: Int,
        signed: Boolean,
    ): IntArray {
        val palette = IntArray(8)
        palette[0] = a0
        palette[1] = a1
        if (a0 > a1) {
            for (index in 1..6) {
                palette[index + 1] = ((7 - index) * a0 + index * a1) / 7
            }
        } else {
            for (index in 1..4) {
                palette[index + 1] = ((5 - index) * a0 + index * a1) / 5
            }
            palette[6] = if (signed) -128 else 0
            palette[7] = if (signed) 127 else 255
        }
        return palette
    }

    private fun decodeChannelBlock(
        block: ByteArray,
        offset: Int,
        signed: Boolean,
    ): IntArray {
        val a0 = if (signed) block[offset].toInt() else block[offset].toInt() and 0xFF
        val a1 = if (signed) block[offset + 1].toInt() else block[offset + 1].toInt() and 0xFF
        val palette = channelPalette(a0, a1, signed)
        var bits = 0L
        for (index in 0 until 6) {
            bits = bits or ((block[offset + 2 + index].toLong() and 0xFF) shl (8 * index))
        }
        return IntArray(16) { pixel -> palette[((bits ushr (pixel * 3)) and 7).toInt()] }
    }

    private fun expandChannel(
        signed: Boolean,
        raw: Int,
    ): Int =
        if (signed) {
            if (raw == -128) -32768 else (raw * 32767) / 127
        } else {
            raw * 257
        }

    private fun channelToByte(
        signed: Boolean,
        raw: Int,
    ): Int = if (signed) ((raw + 128) * 255 / 255).coerceIn(0, 255) else raw

    // ------------------------------------------------------------------
    // Block encode
    // ------------------------------------------------------------------

    /** Encodes 16 RGBA pixels (64 bytes, row-major) into one block. */
    public fun encodeBlock(
        format: BcVariant,
        pixels: ByteArray,
    ): ByteArray {
        require(pixels.size == 64) { "BC encode needs 16 RGBA pixels" }
        val out = ByteArray(format.blockBytes)
        when (format) {
            BcVariant.BC1 -> encodeColorBlock(pixels, out, 0, punchThrough = true)
            BcVariant.BC2 -> {
                for (pixel in 0 until 16) {
                    val alpha = pixels[pixel * 4 + 3].toInt() and 0xFF
                    val nibble = (alpha * 15 + 127) / 255
                    val byteIndex = pixel / 2
                    out[byteIndex] =
                        if (pixel % 2 == 0) {
                            (out[byteIndex].toInt() or nibble).toByte()
                        } else {
                            (out[byteIndex].toInt() or (nibble shl 4)).toByte()
                        }
                }
                encodeColorBlock(pixels, out, 8, punchThrough = false)
            }
            BcVariant.BC3 -> {
                encodeChannelBlock(channelValues(pixels, 3, signed = false), out, 0, signed = false)
                encodeColorBlock(pixels, out, 8, punchThrough = false)
            }
            BcVariant.BC4, BcVariant.BC4_SNORM ->
                encodeChannelBlock(channelValues(pixels, 0, format.isSigned), out, 0, format.isSigned)
            BcVariant.BC5, BcVariant.BC5_SNORM -> {
                encodeChannelBlock(channelValues(pixels, 0, format.isSigned), out, 0, format.isSigned)
                encodeChannelBlock(channelValues(pixels, 1, format.isSigned), out, 8, format.isSigned)
            }
        }
        return out
    }

    private fun channelValues(
        pixels: ByteArray,
        channel: Int,
        signed: Boolean,
    ): IntArray =
        IntArray(16) { pixel ->
            val value = pixels[pixel * 4 + channel].toInt() and 0xFF
            if (signed) value - 128 else value
        }

    private fun encodeColorBlock(
        pixels: ByteArray,
        out: ByteArray,
        offset: Int,
        punchThrough: Boolean,
    ) {
        var minR = 255
        var minG = 255
        var minB = 255
        var maxR = 0
        var maxG = 0
        var maxB = 0
        var hasTransparent = false
        var hasOpaque = false
        for (pixel in 0 until 16) {
            val alpha = pixels[pixel * 4 + 3].toInt() and 0xFF
            if (punchThrough && alpha < 128) {
                hasTransparent = true
                continue
            }
            hasOpaque = true
            val r = pixels[pixel * 4].toInt() and 0xFF
            val g = pixels[pixel * 4 + 1].toInt() and 0xFF
            val b = pixels[pixel * 4 + 2].toInt() and 0xFF
            minR = min(minR, r)
            minG = min(minG, g)
            minB = min(minB, b)
            maxR = max(maxR, r)
            maxG = max(maxG, g)
            maxB = max(maxB, b)
        }
        if (!hasOpaque) {
            // Fully transparent BC1 block: c0 <= c1, all index 3.
            writeU16(out, offset, 0)
            writeU16(out, offset + 2, 0)
            writeU32(out, offset + 4, 0xFFFFFFFFL)
            return
        }
        // Bounding-box endpoints with the classic 1/16 inset, which
        // compensates for interpolation pulling values inward.
        val insetR = (maxR - minR) shr 4
        val insetG = (maxG - minG) shr 4
        val insetB = (maxB - minB) shr 4
        var c0 =
            pack565(
                (maxR - insetR).coerceIn(0, 255),
                (maxG - insetG).coerceIn(0, 255),
                (maxB - insetB).coerceIn(0, 255),
            )
        var c1 =
            pack565(
                (minR + insetR).coerceIn(0, 255),
                (minG + insetG).coerceIn(0, 255),
                (minB + insetB).coerceIn(0, 255),
            )
        val wantPunchThrough = punchThrough && hasTransparent
        if (wantPunchThrough) {
            if (c0 > c1) {
                val swap = c0
                c0 = c1
                c1 = swap
            }
        } else if (c0 < c1) {
            val swap = c0
            c0 = c1
            c1 = swap
        }
        if (!wantPunchThrough && c0 == c1) {
            // Keep the 4-colour mode unambiguous.
            if (c0 > 0) c1 = c0 - 1 else c0 = 1
        }
        val palette = colorPalette(c0, c1, punchThrough)
        var indices = 0L
        for (pixel in 0 until 16) {
            val alpha = pixels[pixel * 4 + 3].toInt() and 0xFF
            val index =
                if (wantPunchThrough && alpha < 128) {
                    3
                } else {
                    nearestColor(palette, pixels, pixel, if (wantPunchThrough) 3 else 4)
                }
            indices = indices or (index.toLong() shl (pixel * 2))
        }
        writeU16(out, offset, c0)
        writeU16(out, offset + 2, c1)
        writeU32(out, offset + 4, indices)
    }

    private fun nearestColor(
        palette: Array<IntArray>,
        pixels: ByteArray,
        pixel: Int,
        count: Int,
    ): Int {
        val r = pixels[pixel * 4].toInt() and 0xFF
        val g = pixels[pixel * 4 + 1].toInt() and 0xFF
        val b = pixels[pixel * 4 + 2].toInt() and 0xFF
        var best = 0
        var bestError = Int.MAX_VALUE
        for (index in 0 until count) {
            val dr = palette[index][0] - r
            val dg = palette[index][1] - g
            val db = palette[index][2] - b
            // Luma-weighted distance matches perceived error better.
            val error = dr * dr * 3 + dg * dg * 6 + db * db
            if (error < bestError) {
                bestError = error
                best = index
            }
        }
        return best
    }

    private fun encodeChannelBlock(
        values: IntArray,
        out: ByteArray,
        offset: Int,
        signed: Boolean,
    ) {
        var minValue = values[0]
        var maxValue = values[0]
        for (value in values) {
            minValue = min(minValue, value)
            maxValue = max(maxValue, value)
        }
        // Endpoints are the range extremes; a0 > a1 selects the
        // 8-value interpolation mode. A constant block collapses to
        // a0 == a1 with every index 0.
        val a0 = maxValue
        val a1 = minValue
        val palette = channelPalette(a0, a1, signed)
        var bits = 0L
        for (pixel in 0 until 16) {
            var best = 0
            var bestError = Int.MAX_VALUE
            for (index in 0 until 8) {
                val error = abs(palette[index] - values[pixel])
                if (error < bestError) {
                    bestError = error
                    best = index
                }
            }
            bits = bits or (best.toLong() shl (pixel * 3))
        }
        out[offset] = a0.toByte()
        out[offset + 1] = a1.toByte()
        for (index in 0 until 6) {
            out[offset + 2 + index] = (bits ushr (8 * index)).toByte()
        }
    }

    private fun gather(
        texture: TextureData,
        bx: Int,
        by: Int,
    ): ByteArray {
        val pixels = ByteArray(64)
        for (y in 0 until 4) {
            for (x in 0 until 4) {
                val sx = min(texture.width - 1, bx * 4 + x)
                val sy = min(texture.height - 1, by * 4 + y)
                val source = (sy * texture.width + sx) * 4
                val target = (y * 4 + x) * 4
                texture.rgba.copyInto(pixels, target, source, source + 4)
            }
        }
        return pixels
    }

    private fun scatter(
        texture: BcVariantTexture,
        rgba: ByteArray,
        pixels: ByteArray,
        bx: Int,
        by: Int,
    ) {
        for (y in 0 until 4) {
            for (x in 0 until 4) {
                val sx = bx * 4 + x
                val sy = by * 4 + y
                if (sx < texture.width && sy < texture.height) {
                    val source = (y * 4 + x) * 4
                    val target = (sy * texture.width + sx) * 4
                    pixels.copyInto(rgba, target, source, source + 4)
                }
            }
        }
    }

    private fun readU16(
        bytes: ByteArray,
        offset: Int,
    ): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun readU32(
        bytes: ByteArray,
        offset: Int,
    ): Long {
        var value = 0L
        for (index in 0 until 4) {
            value = value or ((bytes[offset + index].toLong() and 0xFF) shl (8 * index))
        }
        return value
    }

    private fun writeU16(
        bytes: ByteArray,
        offset: Int,
        value: Int,
    ) {
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value ushr 8).toByte()
    }

    private fun writeU32(
        bytes: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (index in 0 until 4) bytes[offset + index] = (value ushr (8 * index)).toByte()
    }
}

/** A parsed DDS file: header facts plus one [BcVariantTexture] per mip level. */
public class DdsImage(
    public val format: BcVariant,
    public val width: Int,
    public val height: Int,
    public val levels: List<BcVariantTexture>,
    public val isDx10: Boolean,
    public val dxgiFormat: Int?,
) {
    public val mipCount: Int get() = levels.size

    public fun decode(level: Int = 0): TextureData = BcVariantCodec.decode(levels[level])

    public fun describe(): String =
        "DDS ${width}x$height $format, $mipCount mip level(s)" +
            if (isDx10) ", DX10 dxgi=$dxgiFormat" else ", legacy FourCC"
}

public object DdsCodec {
    private const val HEADER_SIZE: Int = 124
    private const val DDSD_CAPS: Int = 0x1
    private const val DDSD_HEIGHT: Int = 0x2
    private const val DDSD_WIDTH: Int = 0x4
    private const val DDSD_PIXELFORMAT: Int = 0x1000
    private const val DDSD_MIPMAPCOUNT: Int = 0x20000
    private const val DDSD_LINEARSIZE: Int = 0x80000
    private const val DDPF_FOURCC: Int = 0x4
    private const val DDSCAPS_TEXTURE: Int = 0x1000
    private const val DDSCAPS_MIPMAP: Int = 0x400000
    private const val DDSCAPS_COMPLEX: Int = 0x8

    public fun isDds(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 'D'.code.toByte() &&
            bytes[1] == 'D'.code.toByte() &&
            bytes[2] == 'S'.code.toByte() &&
            bytes[3] == ' '.code.toByte()

    /** Parses a DDS file. BC6H/BC7 and uncompressed formats throw. */
    public fun read(bytes: ByteArray): DdsImage {
        if (!isDds(bytes)) throw ImportException("not a DDS file (bad magic)")
        if (bytes.size < 4 + HEADER_SIZE) throw ImportException("truncated DDS header")
        val headerSize = readU32(bytes, 4)
        if (headerSize != HEADER_SIZE) throw ImportException("DDS header size $headerSize, expected 124")
        val height = readU32(bytes, 12)
        val width = readU32(bytes, 16)
        if (width <= 0 || height <= 0) throw ImportException("DDS dimensions ${width}x$height")
        val mipCount = max(1, readU32(bytes, 28))
        val pixelFormatSize = readU32(bytes, 76)
        if (pixelFormatSize != 32) throw ImportException("DDS pixel format size $pixelFormatSize")
        val fourCc = String(bytes, 84, 4, Charsets.US_ASCII)
        var offset = 4 + HEADER_SIZE
        var isDx10 = false
        var dxgiFormat: Int? = null
        val format: BcVariant =
            if (fourCc == "DX10") {
                isDx10 = true
                if (bytes.size < offset + 20) throw ImportException("truncated DDS DX10 header")
                val dxgi = readU32(bytes, offset)
                dxgiFormat = dxgi
                offset += 20
                formatForDxgi(dxgi)
            } else {
                formatForFourCc(fourCc)
            }
        val levels = mutableListOf<BcVariantTexture>()
        var levelWidth = width
        var levelHeight = height
        for (level in 0 until mipCount) {
            val size = BcVariantTexture.expectedBytes(format, levelWidth, levelHeight)
            if (offset + size > bytes.size) {
                throw ImportException(
                    "DDS mip level $level truncated: need $size bytes at $offset, file is ${bytes.size}",
                )
            }
            levels.add(BcVariantTexture(format, levelWidth, levelHeight, bytes.copyOfRange(offset, offset + size)))
            offset += size
            levelWidth = max(1, levelWidth / 2)
            levelHeight = max(1, levelHeight / 2)
        }
        return DdsImage(format, width, height, levels, isDx10, dxgiFormat)
    }

    /** Writes a legacy-FourCC DDS file from a mip chain (level 0 first). */
    public fun write(levels: List<BcVariantTexture>): ByteArray {
        require(levels.isNotEmpty()) { "DDS needs at least one mip level" }
        val first = levels[0]
        val fourCc =
            when (first.format) {
                BcVariant.BC1 -> "DXT1"
                BcVariant.BC2 -> "DXT3"
                BcVariant.BC3 -> "DXT5"
                BcVariant.BC4 -> "ATI1"
                BcVariant.BC5 -> "ATI2"
                BcVariant.BC4_SNORM, BcVariant.BC5_SNORM ->
                    throw ImportException("SNORM BC formats need a DX10 DDS header; use writeDx10")
            }
        val totalSize = 4 + HEADER_SIZE + levels.sumOf { it.data.size }
        val out = ByteArray(totalSize)
        writeHeader(out, first, levels.size, fourCc)
        var offset = 4 + HEADER_SIZE
        for (level in levels) {
            level.data.copyInto(out, offset)
            offset += level.data.size
        }
        return out
    }

    /** Writes a DX10 DDS file, required for the SNORM BC variants. */
    public fun writeDx10(levels: List<BcVariantTexture>): ByteArray {
        require(levels.isNotEmpty()) { "DDS needs at least one mip level" }
        val first = levels[0]
        val dxgi =
            when (first.format) {
                BcVariant.BC1 -> 71
                BcVariant.BC2 -> 74
                BcVariant.BC3 -> 77
                BcVariant.BC4 -> 80
                BcVariant.BC4_SNORM -> 81
                BcVariant.BC5 -> 83
                BcVariant.BC5_SNORM -> 84
            }
        val totalSize = 4 + HEADER_SIZE + 20 + levels.sumOf { it.data.size }
        val out = ByteArray(totalSize)
        writeHeader(out, first, levels.size, "DX10")
        var offset = 4 + HEADER_SIZE
        writeU32(out, offset, dxgi)
        writeU32(out, offset + 4, 3) // D3D10_RESOURCE_DIMENSION_TEXTURE2D
        writeU32(out, offset + 8, 0) // miscFlag
        writeU32(out, offset + 12, 1) // arraySize
        writeU32(out, offset + 16, 0) // miscFlags2 (alpha mode unknown)
        offset += 20
        for (level in levels) {
            level.data.copyInto(out, offset)
            offset += level.data.size
        }
        return out
    }

    /** Encodes [texture] with its mip chain straight to DDS bytes. */
    public fun encodeTexture(
        texture: TextureData,
        format: BcVariant,
        mipChain: Boolean = true,
    ): ByteArray {
        val levels = if (mipChain) BcVariantCodec.encodeMipChain(texture, format) else listOf(BcVariantCodec.encode(texture, format))
        return if (format.isSigned) writeDx10(levels) else write(levels)
    }

    private fun writeHeader(
        out: ByteArray,
        first: BcVariantTexture,
        mipCount: Int,
        fourCc: String,
    ) {
        out[0] = 'D'.code.toByte()
        out[1] = 'D'.code.toByte()
        out[2] = 'S'.code.toByte()
        out[3] = ' '.code.toByte()
        writeU32(out, 4, HEADER_SIZE)
        var flags = DDSD_CAPS or DDSD_HEIGHT or DDSD_WIDTH or DDSD_PIXELFORMAT or DDSD_LINEARSIZE
        if (mipCount > 1) flags = flags or DDSD_MIPMAPCOUNT
        writeU32(out, 8, flags)
        writeU32(out, 12, first.height)
        writeU32(out, 16, first.width)
        writeU32(out, 20, first.data.size) // pitchOrLinearSize
        writeU32(out, 24, 0) // depth
        writeU32(out, 28, mipCount)
        // 44..75 reserved.
        writeU32(out, 76, 32) // pixel format size
        writeU32(out, 80, DDPF_FOURCC)
        fourCc.encodeToByteArray().copyInto(out, 84)
        var caps = DDSCAPS_TEXTURE
        if (mipCount > 1) caps = caps or DDSCAPS_MIPMAP or DDSCAPS_COMPLEX
        writeU32(out, 108, caps)
    }

    private fun formatForFourCc(fourCc: String): BcVariant =
        when (fourCc) {
            "DXT1" -> BcVariant.BC1
            "DXT2", "DXT3" -> BcVariant.BC2
            "DXT4", "DXT5" -> BcVariant.BC3
            "ATI1", "BC4U" -> BcVariant.BC4
            "BC4S" -> BcVariant.BC4_SNORM
            "ATI2", "BC5U" -> BcVariant.BC5
            "BC5S" -> BcVariant.BC5_SNORM
            else -> throw ImportException("unsupported DDS FourCC '$fourCc'")
        }

    private fun formatForDxgi(dxgi: Int): BcVariant =
        when (dxgi) {
            71, 72 -> BcVariant.BC1
            74, 75 -> BcVariant.BC2
            77, 78 -> BcVariant.BC3
            80 -> BcVariant.BC4
            81 -> BcVariant.BC4_SNORM
            83 -> BcVariant.BC5
            84 -> BcVariant.BC5_SNORM
            95, 96 -> throw ImportException("BC6H DDS decoding is not implemented")
            98, 99 -> throw ImportException("BC7 DDS decoding is not implemented")
            else -> throw ImportException("unsupported DXGI format $dxgi in DDS")
        }

    private fun readU32(
        bytes: ByteArray,
        offset: Int,
    ): Int {
        var value = 0
        for (index in 0 until 4) {
            value = value or ((bytes[offset + index].toInt() and 0xFF) shl (8 * index))
        }
        return value
    }

    private fun writeU32(
        bytes: ByteArray,
        offset: Int,
        value: Int,
    ) {
        for (index in 0 until 4) bytes[offset + index] = (value ushr (8 * index)).toByte()
    }
}

/** Small analysis helpers for choosing a BC format for a texture. */
public object BcVariantAdvisor {
    public class Candidate(
        public val format: BcVariant,
        public val byteSize: Int,
        public val psnrDb: Double,
    )

    /** Encodes [texture] in every BC format and measures the error. */
    public fun evaluate(texture: TextureData): List<Candidate> =
        BcVariant.entries.map { format ->
            val encoded = BcVariantCodec.encode(texture, format)
            val decoded = BcVariantCodec.decode(encoded)
            Candidate(format, encoded.data.size, BcVariantCodec.psnr(texture, decoded))
        }

    /** Smallest format meeting [minPsnrDb], else the best PSNR. */
    public fun recommend(
        texture: TextureData,
        minPsnrDb: Double,
    ): Candidate {
        val candidates = evaluate(texture)
        val meeting = candidates.filter { it.psnrDb >= minPsnrDb }
        return meeting.minByOrNull { it.byteSize }
            ?: candidates.maxByOrNull { it.psnrDb }
            ?: throw IllegalStateException("no BC candidates")
    }

    /** Mean absolute error of one channel after a BC4 round-trip. */
    public fun channelMae(
        texture: TextureData,
        channel: Int,
    ): Double {
        val single =
            TextureData(
                texture.width,
                texture.height,
                ByteArray(texture.rgba.size) { index ->
                    if (index % 4 == 0) texture.rgba[index - index % 4 + channel] else 0xFF.toByte()
                },
            )
        val decoded = BcVariantCodec.decode(BcVariantCodec.encode(single, BcVariant.BC4))
        var total = 0.0
        for (pixel in 0 until texture.width * texture.height) {
            val original = texture.rgba[pixel * 4 + channel].toInt() and 0xFF
            val roundTrip = decoded.rgba[pixel * 4].toInt() and 0xFF
            total += abs(original - roundTrip)
        }
        return total / (texture.width * texture.height)
    }

    /** Bits per pixel of [format] (4 for BC1/BC4, 8 for the rest). */
    public fun bitsPerPixel(format: BcVariant): Double = format.blockBytes * 8.0 / 16.0

    /** Compression ratio against RGBA8 at [width]x[height]. */
    public fun compressionRatio(
        format: BcVariant,
        width: Int,
        height: Int,
    ): Double {
        val compressed = BcVariantTexture.expectedBytes(format, width, height)
        val raw = width * height * 4
        return raw.toDouble() / compressed
    }

    /** RMS of the alpha channel, to decide if BC1 punch-through suffices. */
    public fun alphaStats(texture: TextureData): DoubleArray {
        var minAlpha = 255
        var maxAlpha = 0
        var sum = 0.0
        var transparent = 0
        val pixels = texture.width * texture.height
        for (pixel in 0 until pixels) {
            val alpha = texture.rgba[pixel * 4 + 3].toInt() and 0xFF
            minAlpha = min(minAlpha, alpha)
            maxAlpha = max(maxAlpha, alpha)
            sum += alpha
            if (alpha < 128) transparent++
        }
        val mean = sum / pixels
        var variance = 0.0
        for (pixel in 0 until pixels) {
            val alpha = texture.rgba[pixel * 4 + 3].toInt() and 0xFF
            variance += (alpha - mean) * (alpha - mean)
        }
        return doubleArrayOf(
            minAlpha.toDouble(),
            maxAlpha.toDouble(),
            mean,
            sqrt(variance / pixels),
            transparent.toDouble() / pixels,
        )
    }

    /** True when alpha is effectively binary (BC1 punch-through). */
    public fun alphaIsBinary(texture: TextureData): Boolean {
        for (pixel in 0 until texture.width * texture.height) {
            val alpha = texture.rgba[pixel * 4 + 3].toInt() and 0xFF
            if (alpha in 16..239) return false
        }
        return true
    }

    /** Rounded PSNR for display, capped at 99 dB. */
    public fun displayPsnr(psnrDb: Double): Double = if (psnrDb.isInfinite()) 99.0 else (psnrDb * 10).roundToInt() / 10.0
}

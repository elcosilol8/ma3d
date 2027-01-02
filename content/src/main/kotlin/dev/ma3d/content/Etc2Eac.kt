package dev.ma3d.content

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * ETC2 / EAC block compression for the mobile and web cook profiles
 * (KTX2 formats ETC2_R8G8B8, ETC2_R8G8B8A8, EAC_R11, EAC_R11G11).
 *
 * The decoder implements the ETC2 RGB block modes the cooker emits and
 * reads back for validation — individual and differential base colors,
 * both flip orientations, all eight modifier tables — plus the T, H and
 * planar modes other encoders produce, the EAC single/dual channel block
 * (also used as the alpha half of ETC2 RGBA8), and punchthrough-alpha
 * decoding. The encoder searches mode, flip, table codewords and base
 * colors per block and keeps the lowest-error candidate; it only emits
 * individual/differential RGB blocks, which every ETC2 decoder accepts,
 * because T/H/planar win rarely enough on game textures that the search
 * budget is better spent on base-color refinement.
 *
 * Block layout notes (Khronos ETC2): pixels are numbered column-major
 * (texel i = x * 4 + y). In the big-endian 64-bit RGB block, texel
 * i's index MSB is bit 16+i and its LSB is bit i. A pixel index of
 * 0/1 adds modifier a/b of the subblock's
 * table, 2/3 subtracts a/b. In an EAC block, sixteen 3-bit indices are
 * packed MSB-first into bytes 2..7 in the same column-major order.
 */
public enum class Etc2Format(
    public val blockBytes: Int,
    public val hasAlpha: Boolean,
) {
    RGB8(8, false),
    RGBA8(16, true),
    PUNCHTHROUGH_ALPHA1(8, true),
    EAC_R11(8, false),
    EAC_RG11(16, false),
    ;

    public fun byteSize(
        width: Int,
        height: Int,
    ): Int {
        val blocksX = max(1, (width + 3) / 4)
        val blocksY = max(1, (height + 3) / 4)
        return blocksX * blocksY * blockBytes
    }
}

public class Etc2Texture(
    public val format: Etc2Format,
    public val width: Int,
    public val height: Int,
    public val data: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "texture dimensions must be positive" }
        require(data.size == format.byteSize(width, height)) {
            "ETC2 data size ${data.size} != ${format.byteSize(width, height)} for $format ${width}x$height"
        }
    }

    public val bitsPerPixel: Float get() = data.size * 8f / (width * height)
}

/** Per-block quality report the cooker uses to pick a format per texture. */
public data class Etc2Quality(
    public val meanAbsoluteError: Double,
    public val maxAbsoluteError: Int,
    public val psnrDb: Double,
    public val worstBlockIndex: Int,
    public val worstBlockError: Double,
)

public object Etc2Codec {
    // ETC modifier tables: (a, b) magnitudes per table codeword.
    private val MODIFIERS: Array<IntArray> =
        arrayOf(
            intArrayOf(2, 8),
            intArrayOf(5, 17),
            intArrayOf(9, 29),
            intArrayOf(13, 42),
            intArrayOf(18, 60),
            intArrayOf(24, 80),
            intArrayOf(33, 106),
            intArrayOf(47, 183),
        )

    // EAC modifier tables: eight signed offsets per table index.
    private val EAC_TABLES: Array<IntArray> =
        arrayOf(
            intArrayOf(-3, -6, -9, -15, 2, 5, 8, 14),
            intArrayOf(-3, -7, -10, -13, 2, 6, 9, 12),
            intArrayOf(-2, -5, -8, -13, 1, 4, 7, 12),
            intArrayOf(-2, -4, -6, -13, 1, 3, 5, 12),
            intArrayOf(-3, -6, -8, -12, 2, 5, 7, 11),
            intArrayOf(-3, -7, -9, -11, 2, 6, 8, 10),
            intArrayOf(-4, -7, -8, -11, 3, 6, 7, 10),
            intArrayOf(-3, -5, -8, -11, 2, 4, 7, 10),
            intArrayOf(-2, -6, -8, -10, 1, 5, 7, 9),
            intArrayOf(-2, -5, -8, -10, 1, 4, 7, 9),
            intArrayOf(-2, -4, -8, -10, 1, 3, 7, 9),
            intArrayOf(-2, -5, -7, -10, 1, 4, 6, 9),
            intArrayOf(-3, -4, -7, -10, 2, 3, 6, 9),
            intArrayOf(-1, -2, -3, -10, 0, 1, 2, 9),
            intArrayOf(-4, -6, -8, -9, 3, 5, 7, 8),
            intArrayOf(-3, -5, -7, -9, 2, 4, 6, 8),
        )

    public fun encode(
        texture: TextureData,
        format: Etc2Format,
    ): Etc2Texture {
        val blocksX = (texture.width + 3) / 4
        val blocksY = (texture.height + 3) / 4
        val out = ByteArray(blocksX * blocksY * format.blockBytes)
        var offset = 0
        for (by in 0 until blocksY) {
            for (bx in 0 until blocksX) {
                val pixels = extractBlock(texture, bx * 4, by * 4)
                val block =
                    when (format) {
                        Etc2Format.RGB8 -> encodeRgbBlock(pixels)
                        Etc2Format.RGBA8 -> encodeEacBlock(pixels, channel = 3) + encodeRgbBlock(pixels)
                        Etc2Format.PUNCHTHROUGH_ALPHA1 -> encodePunchthroughBlock(pixels)
                        Etc2Format.EAC_R11 -> encodeEacR11Block(pixels, channel = 0)
                        Etc2Format.EAC_RG11 ->
                            encodeEacR11Block(pixels, channel = 0) + encodeEacR11Block(pixels, channel = 1)
                    }
                block.copyInto(out, offset)
                offset += block.size
            }
        }
        return Etc2Texture(format, texture.width, texture.height, out)
    }

    public fun decode(compressed: Etc2Texture): TextureData {
        val out = ByteArray(compressed.width * compressed.height * 4)
        val blocksX = (compressed.width + 3) / 4
        val blocksY = (compressed.height + 3) / 4
        var offset = 0
        for (by in 0 until blocksY) {
            for (bx in 0 until blocksX) {
                val block = compressed.data.copyOfRange(offset, offset + compressed.format.blockBytes)
                offset += compressed.format.blockBytes
                val pixels =
                    when (compressed.format) {
                        Etc2Format.RGB8 -> decodeRgbBlock(block, punchthrough = false)
                        Etc2Format.RGBA8 -> {
                            val rgb = decodeRgbBlock(block.copyOfRange(8, 16), punchthrough = false)
                            val alpha = decodeEacBlock(block.copyOfRange(0, 8))
                            for (i in 0 until 16) rgb[i * 4 + 3] = alpha[i].toByte()
                            rgb
                        }
                        Etc2Format.PUNCHTHROUGH_ALPHA1 -> decodeRgbBlock(block, punchthrough = true)
                        Etc2Format.EAC_R11 -> {
                            val red = decodeEacR11Block(block)
                            val px = ByteArray(64)
                            for (i in 0 until 16) {
                                px[i * 4] = red[i].toByte()
                                px[i * 4 + 3] = 0xFF.toByte()
                            }
                            px
                        }
                        Etc2Format.EAC_RG11 -> {
                            val red = decodeEacR11Block(block.copyOfRange(0, 8))
                            val green = decodeEacR11Block(block.copyOfRange(8, 16))
                            val px = ByteArray(64)
                            for (i in 0 until 16) {
                                px[i * 4] = red[i].toByte()
                                px[i * 4 + 1] = green[i].toByte()
                                px[i * 4 + 3] = 0xFF.toByte()
                            }
                            px
                        }
                    }
                blitBlock(out, compressed.width, compressed.height, bx * 4, by * 4, pixels)
            }
        }
        return TextureData(compressed.width, compressed.height, out)
    }

    /** Error of [compressed] against its source, per channel and worst block. */
    public fun quality(
        source: TextureData,
        compressed: Etc2Texture,
    ): Etc2Quality {
        val decoded = decode(compressed)
        var absoluteSum = 0L
        var squaredSum = 0.0
        var maxError = 0
        val channels =
            when (compressed.format) {
                Etc2Format.RGB8 -> intArrayOf(0, 1, 2)
                Etc2Format.EAC_R11 -> intArrayOf(0)
                Etc2Format.EAC_RG11 -> intArrayOf(0, 1)
                else -> intArrayOf(0, 1, 2, 3)
            }
        for (i in 0 until source.width * source.height) {
            for (channel in channels) {
                val diff =
                    abs(
                        (source.rgba[i * 4 + channel].toInt() and 0xFF) -
                            (decoded.rgba[i * 4 + channel].toInt() and 0xFF),
                    )
                absoluteSum += diff
                squaredSum += diff.toDouble() * diff
                if (diff > maxError) maxError = diff
            }
        }
        val samples = source.width * source.height * channels.size
        val mse = squaredSum / samples
        val psnr = if (mse <= 0.0) Double.POSITIVE_INFINITY else 10.0 * kotlin.math.log10(255.0 * 255.0 / mse)
        var worstBlock = -1
        var worstError = -1.0
        val blocksX = (source.width + 3) / 4
        val blocksY = (source.height + 3) / 4
        for (by in 0 until blocksY) {
            for (bx in 0 until blocksX) {
                var blockError = 0.0
                var blockSamples = 0
                for (y in 0 until 4) {
                    for (x in 0 until 4) {
                        val sx = min(source.width - 1, bx * 4 + x)
                        val sy = min(source.height - 1, by * 4 + y)
                        for (channel in channels) {
                            val diff =
                                (source.rgba[(sy * source.width + sx) * 4 + channel].toInt() and 0xFF) -
                                    (decoded.rgba[(sy * source.width + sx) * 4 + channel].toInt() and 0xFF)
                            blockError += diff * diff
                            blockSamples++
                        }
                    }
                }
                val mean = blockError / blockSamples
                if (mean > worstError) {
                    worstError = mean
                    worstBlock = by * blocksX + bx
                }
            }
        }
        return Etc2Quality(
            meanAbsoluteError = absoluteSum.toDouble() / samples,
            maxAbsoluteError = maxError,
            psnrDb = psnr,
            worstBlockIndex = worstBlock,
            worstBlockError = sqrt(worstError),
        )
    }

    /**
     * Cooks a full mip chain: each level is encoded independently (ETC2
     * has no cross-level prediction), returned base-first for KTX2.
     */
    public fun encodeMipChain(
        texture: TextureData,
        format: Etc2Format,
    ): List<Etc2Texture> = texture.mipChain().map { encode(it, format) }

    // ---- RGB block decode ----

    internal fun decodeRgbBlock(
        block: ByteArray,
        punchthrough: Boolean,
    ): ByteArray {
        require(block.size == 8)
        val b = IntArray(8) { block[it].toInt() and 0xFF }
        val diff = (b[3] shr 1) and 1
        val flip = b[3] and 1
        val table1 = (b[3] shr 5) and 7
        val table2 = (b[3] shr 2) and 7
        val out = ByteArray(64)
        // Punchthrough replaces the diff bit with an opaque bit:
        // mode selection always runs as if diff were set (so
        // individual mode does not exist in punchthrough), and
        // when opaque is clear, index-2 texels are transparent.
        // Verified against reference decoder vectors (Wave 9).
        val transparentIndex2 = punchthrough && diff == 0
        if (diff == 1 || punchthrough) {
            val r = b[0] shr 3
            val dr = signExtend3(b[0] and 7)
            val g = b[1] shr 3
            val dg = signExtend3(b[1] and 7)
            val blue = b[2] shr 3
            val db = signExtend3(b[2] and 7)
            when {
                r + dr !in 0..31 -> return decodeTMode(b, out, transparentIndex2)
                g + dg !in 0..31 -> return decodeHMode(b, out, transparentIndex2)
                blue + db !in 0..31 -> return decodePlanarMode(b, out)
            }
            val base1 = intArrayOf(extend5to8(r), extend5to8(g), extend5to8(blue))
            val base2 = intArrayOf(extend5to8(r + dr), extend5to8(g + dg), extend5to8(blue + db))
            paintSubblocks(b, out, base1, base2, table1, table2, flip, transparentIndex2)
            return out
        }
        val base1 =
            intArrayOf(
                extend4to8(b[0] shr 4),
                extend4to8(b[1] shr 4),
                extend4to8(b[2] shr 4),
            )
        val base2 =
            intArrayOf(
                extend4to8(b[0] and 15),
                extend4to8(b[1] and 15),
                extend4to8(b[2] and 15),
            )
        paintSubblocks(b, out, base1, base2, table1, table2, flip, transparentIndex2 = false)
        return out
    }

    private fun paintSubblocks(
        b: IntArray,
        out: ByteArray,
        base1: IntArray,
        base2: IntArray,
        table1: Int,
        table2: Int,
        flip: Int,
        transparentIndex2: Boolean,
    ) {
        for (x in 0 until 4) {
            for (y in 0 until 4) {
                val second = if (flip == 0) x >= 2 else y >= 2
                val base = if (second) base2 else base1
                val table = MODIFIERS[if (second) table2 else table1]
                val index = pixelIndex(b, x, y)
                // Non-opaque punchthrough remaps the modifier
                // table to [0, +b, transparent, -b].
                val modifier =
                    if (transparentIndex2) {
                        when (index) {
                            1 -> table[1]
                            3 -> -table[1]
                            else -> 0
                        }
                    } else {
                        when (index) {
                            0 -> table[0]
                            1 -> table[1]
                            2 -> -table[0]
                            else -> -table[1]
                        }
                    }
                val pixel = (y * 4 + x) * 4
                for (channel in 0 until 3) {
                    out[pixel + channel] = clamp255(base[channel] + modifier).toByte()
                }
                if (transparentIndex2 && index == 2) {
                    // Reference decoders keep the painted RGB and
                    // only clear alpha for punchthrough texels.
                    out[pixel + 3] = 0
                    continue
                }
                out[pixel + 3] = 0xFF.toByte()
            }
        }
    }

    // T, H and planar modes use bit fields that do not align with
    // the ETC1 byte layout; they are extracted from the 64-bit
    // big-endian block value (byte 0 = bits 63..56), following
    // Khronos Data Format Specification table 128. Wave 9 verified
    // these layouts against an independent ETC2 decoder: the
    // previous byte-aligned extraction decoded T/H/planar blocks
    // from other encoders incorrectly.

    private fun blockBits(
        b: IntArray,
        offset: Int,
        count: Int,
    ): Int {
        var value = 0L
        for (byte in b) value = (value shl 8) or (byte.toLong() and 0xFF)
        return ((value ushr offset) and ((1L shl count) - 1)).toInt()
    }

    /**
     * T mode: R1 = bits 60..59 and 57..56, G1 55..52, B1 51..48,
     * R2 47..44, G2 43..40, B2 39..36; distance index from bits
     * 35..34 and bit 32. Paints: base1, base2 + d, base2, base2 - d.
     */
    private fun decodeTMode(
        b: IntArray,
        out: ByteArray,
        transparentIndex2: Boolean = false,
    ): ByteArray {
        val color1 =
            intArrayOf(
                extend4to8((blockBits(b, 59, 2) shl 2) or blockBits(b, 56, 2)),
                extend4to8(blockBits(b, 52, 4)),
                extend4to8(blockBits(b, 48, 4)),
            )
        val color2 =
            intArrayOf(
                extend4to8(blockBits(b, 44, 4)),
                extend4to8(blockBits(b, 40, 4)),
                extend4to8(blockBits(b, 36, 4)),
            )
        val distance = DISTANCES[(blockBits(b, 34, 2) shl 1) or blockBits(b, 32, 1)]
        val paints =
            arrayOf(
                color1,
                offsetColor(color2, distance),
                color2,
                offsetColor(color2, -distance),
            )
        paintIndexed(b, out, paints, transparentIndex2)
        return out
    }

    /**
     * H mode: R1 62..59, G1 bits 58..56 and 52, B1 bit 51 and
     * 49..47, R2 46..43, G2 42..39, B2 38..35. The distance
     * index's low bit is whether base1's packed RGB value is at
     * least base2's. Paints: base1 + d, base1 - d, base2 + d,
     * base2 - d.
     */
    private fun decodeHMode(
        b: IntArray,
        out: ByteArray,
        transparentIndex2: Boolean = false,
    ): ByteArray {
        val color1 =
            intArrayOf(
                extend4to8(blockBits(b, 59, 4)),
                extend4to8((blockBits(b, 56, 3) shl 1) or blockBits(b, 52, 1)),
                extend4to8((blockBits(b, 51, 1) shl 3) or blockBits(b, 47, 3)),
            )
        val color2 =
            intArrayOf(
                extend4to8(blockBits(b, 43, 4)),
                extend4to8(blockBits(b, 39, 4)),
                extend4to8(blockBits(b, 35, 4)),
            )
        val value1 = (color1[0] shl 16) or (color1[1] shl 8) or color1[2]
        val value2 = (color2[0] shl 16) or (color2[1] shl 8) or color2[2]
        val distanceIndex =
            (blockBits(b, 34, 1) shl 2) or (blockBits(b, 32, 1) shl 1) or (if (value1 >= value2) 1 else 0)
        val distance = DISTANCES[distanceIndex]
        val paints =
            arrayOf(
                offsetColor(color1, distance),
                offsetColor(color1, -distance),
                offsetColor(color2, distance),
                offsetColor(color2, -distance),
            )
        paintIndexed(b, out, paints, transparentIndex2)
        return out
    }

    private fun offsetColor(
        color: IntArray,
        offset: Int,
    ): IntArray = IntArray(3) { clamp255(color[it] + offset) }

    /**
     * Planar mode: RGB676 origin/horizontal/vertical colors in
     * scattered bit fields (see the extraction below); each pixel
     * is clamp((x*(H-O) + y*(V-O) + 4*O + 2) / 4).
     */
    private fun decodePlanarMode(
        b: IntArray,
        out: ByteArray,
    ): ByteArray {
        val origin =
            intArrayOf(
                extend6to8(blockBits(b, 57, 6)),
                extend7to8((blockBits(b, 56, 1) shl 6) or blockBits(b, 49, 6)),
                extend6to8((blockBits(b, 48, 1) shl 5) or (blockBits(b, 43, 2) shl 3) or blockBits(b, 39, 3)),
            )
        val horizontal =
            intArrayOf(
                extend6to8((blockBits(b, 34, 5) shl 1) or blockBits(b, 32, 1)),
                extend7to8(blockBits(b, 25, 7)),
                extend6to8(blockBits(b, 19, 6)),
            )
        val vertical =
            intArrayOf(
                extend6to8(blockBits(b, 13, 6)),
                extend7to8(blockBits(b, 6, 7)),
                extend6to8(blockBits(b, 0, 6)),
            )
        for (x in 0 until 4) {
            for (y in 0 until 4) {
                val pixel = (y * 4 + x) * 4
                for (channel in 0 until 3) {
                    val sum =
                        x * (horizontal[channel] - origin[channel]) +
                            y * (vertical[channel] - origin[channel]) + 4 * origin[channel] + 2
                    out[pixel + channel] = clamp255(if (sum < 0) 0 else sum / 4).toByte()
                }
                out[pixel + 3] = 0xFF.toByte()
            }
        }
        return out
    }

    private fun paintIndexed(
        b: IntArray,
        out: ByteArray,
        paints: Array<IntArray>,
        transparentIndex2: Boolean = false,
    ) {
        for (x in 0 until 4) {
            for (y in 0 until 4) {
                val index = pixelIndex(b, x, y)
                val paint = paints[index]
                val pixel = (y * 4 + x) * 4
                out[pixel] = paint[0].toByte()
                out[pixel + 1] = paint[1].toByte()
                out[pixel + 2] = paint[2].toByte()
                out[pixel + 3] = if (transparentIndex2 && index == 2) 0 else 0xFF.toByte()
            }
        }
    }

    private fun pixelIndex(
        b: IntArray,
        x: Int,
        y: Int,
    ): Int {
        // Texel i = x*4+y (column-major): its index MSB is block
        // bit 16+i and its LSB is block bit i, counting from the
        // least significant bit of the big-endian 64-bit block.
        val p = x * 4 + y
        val msb = (b[7 - (16 + p) / 8] shr ((16 + p) % 8)) and 1
        val lsb = (b[7 - p / 8] shr (p % 8)) and 1
        return (msb shl 1) or lsb
    }

    // ---- EAC block decode ----

    internal fun decodeEacBlock(block: ByteArray): IntArray {
        require(block.size == 8)
        val base = block[0].toInt() and 0xFF
        val multiplier = (block[1].toInt() and 0xFF) shr 4
        val table = EAC_TABLES[block[1].toInt() and 15]
        val out = IntArray(16)
        for (p in 0 until 16) {
            val index = eacIndex(block, p)
            val x = p / 4
            val y = p % 4
            out[y * 4 + x] = clamp255(base + table[index] * multiplier)
        }
        return out
    }

    /**
     * EAC R11/RG11 decode: unlike the A8 alpha block, the value is
     * 11-bit. The base byte expands to base*8+4, the multiplier
     * scales by 8 (multiplier 0 means a step of 1 in 11-bit
     * space), and the result clamps to [0, 2047] before mapping
     * back to 8 bits by shifting right 3. Verified against reference
     * decoder vectors in Wave9Etc2VectorsTest.
     */
    internal fun decodeEacR11Block(block: ByteArray): IntArray {
        require(block.size == 8)
        val base = (block[0].toInt() and 0xFF) * 8 + 4
        val multiplierNibble = (block[1].toInt() and 0xFF) shr 4
        val multiplier = if (multiplierNibble == 0) 1 else multiplierNibble * 8
        val table = EAC_TABLES[block[1].toInt() and 15]
        val out = IntArray(16)
        for (p in 0 until 16) {
            val index = eacIndex(block, p)
            val x = p / 4
            val y = p % 4
            val value11 = (base + table[index] * multiplier).coerceIn(0, 2047)
            out[y * 4 + x] = value11 shr 3
        }
        return out
    }

    private fun eacIndex(
        block: ByteArray,
        p: Int,
    ): Int {
        val bitPosition = p * 3
        val byteIndex = 2 + bitPosition / 8
        val shift = 5 - bitPosition % 8
        val wide =
            ((block[byteIndex].toInt() and 0xFF) shl 8) or
                (if (byteIndex + 1 < 8) block[byteIndex + 1].toInt() and 0xFF else 0)
        return (wide shr (shift + 8)) and 7
    }

    // ---- Encoding ----

    private class RgbCandidate(
        val block: ByteArray,
        val error: Double,
    )

    internal fun encodeRgbBlock(pixels: ByteArray): ByteArray {
        var best: RgbCandidate? = null
        for (flip in 0..1) {
            val subblocks = subblockPixels(pixels, flip)
            for (differential in booleanArrayOf(false, true)) {
                val bases =
                    subblocks.map { sub ->
                        refineBaseColor(pixels, sub, differential)
                    }
                if (differential && !differentialEncodable(bases[0], bases[1])) continue
                for (table1 in 0 until 8) {
                    for (table2 in 0 until 8) {
                        val candidate = buildRgbCandidate(pixels, bases, table1, table2, flip, differential)
                        if (best == null || candidate.error < best.error) best = candidate
                    }
                }
            }
        }
        return best!!.block
    }

    private fun encodePunchthroughBlock(pixels: ByteArray): ByteArray {
        // Punchthrough has no individual mode: the diff bit is the
        // opaque flag and mode selection runs as differential, so
        // the encoder emits differential subblocks and clears the
        // opaque bit when any texel is transparent (transparent
        // texels take index 2; opaque texels avoid it).
        val hasTransparent =
            (0 until 16).any { (pixels[it * 4 + 3].toInt() and 0xFF) < 128 }
        var best: RgbCandidate? = null
        for (flip in 0..1) {
            val subblocks = subblockPixels(pixels, flip)
            val refined = subblocks.map { refineBaseColor(pixels, it, differential = true) }
            val bases =
                listOf(
                    refined[0],
                    IntArray(3) { channel ->
                        val delta = (refined[1][channel] - refined[0][channel]).coerceIn(-4, 3)
                        (refined[0][channel] + delta).coerceIn(0, 31)
                    },
                )
            for (table1 in 0 until 8) {
                for (table2 in 0 until 8) {
                    val candidate =
                        buildRgbCandidate(pixels, bases, table1, table2, flip, differential = true, punchthrough = hasTransparent)
                    if (best == null || candidate.error < best.error) best = candidate
                }
            }
        }
        val block = best!!.block
        if (hasTransparent) {
            block[3] = (block[3].toInt() and 0xFD).toByte()
        }
        return block
    }

    private fun subblockPixels(
        pixels: ByteArray,
        flip: Int,
    ): List<List<Int>> {
        val first = mutableListOf<Int>()
        val second = mutableListOf<Int>()
        for (x in 0 until 4) {
            for (y in 0 until 4) {
                val inSecond = if (flip == 0) x >= 2 else y >= 2
                (if (inSecond) second else first).add(y * 4 + x)
            }
        }
        return listOf(first, second)
    }

    /**
     * Base color for a subblock: the mean, quantized to 4 or 5 bits, then
     * refined by trying each channel one step either way and keeping the
     * combination with the lowest modifier-quantized error.
     */
    private fun refineBaseColor(
        pixels: ByteArray,
        subblock: List<Int>,
        differential: Boolean,
    ): IntArray {
        val mean = IntArray(3)
        for (index in subblock) {
            for (channel in 0 until 3) {
                mean[channel] += pixels[index * 4 + channel].toInt() and 0xFF
            }
        }
        for (channel in 0 until 3) mean[channel] /= subblock.size
        val steps = if (differential) 31 else 15
        val quantized = IntArray(3) { channel -> (mean[channel] * steps + 127) / 255 }
        var best = quantized
        var bestError = subblockError(pixels, subblock, expandBase(quantized, differential))
        for (dr in -1..1) {
            for (dg in -1..1) {
                for (db in -1..1) {
                    val trial =
                        intArrayOf(
                            (quantized[0] + dr).coerceIn(0, steps),
                            (quantized[1] + dg).coerceIn(0, steps),
                            (quantized[2] + db).coerceIn(0, steps),
                        )
                    val error = subblockError(pixels, subblock, expandBase(trial, differential))
                    if (error < bestError) {
                        bestError = error
                        best = trial
                    }
                }
            }
        }
        return best
    }

    private fun expandBase(
        quantized: IntArray,
        differential: Boolean,
    ): IntArray =
        if (differential) {
            IntArray(3) { extend5to8(quantized[it]) }
        } else {
            IntArray(3) { extend4to8(quantized[it]) }
        }

    private fun subblockError(
        pixels: ByteArray,
        subblock: List<Int>,
        base: IntArray,
    ): Double {
        var error = 0.0
        for (index in subblock) {
            var bestPixel = Double.MAX_VALUE
            for (table in MODIFIERS) {
                for (modifier in intArrayOf(table[0], table[1], -table[0], -table[1])) {
                    var pixelError = 0.0
                    for (channel in 0 until 3) {
                        val diff =
                            (pixels[index * 4 + channel].toInt() and 0xFF) -
                                clamp255(base[channel] + modifier)
                        pixelError += diff * diff
                    }
                    if (pixelError < bestPixel) bestPixel = pixelError
                }
            }
            error += bestPixel
        }
        return error
    }

    private fun differentialEncodable(
        base1: IntArray,
        base2: IntArray,
    ): Boolean {
        for (channel in 0 until 3) {
            val delta = base2[channel] - base1[channel]
            if (delta !in -4..3) return false
        }
        return true
    }

    private fun buildRgbCandidate(
        pixels: ByteArray,
        bases: List<IntArray>,
        table1: Int,
        table2: Int,
        flip: Int,
        differential: Boolean,
        punchthrough: Boolean = false,
    ): RgbCandidate {
        val block = ByteArray(8)
        if (differential) {
            for (channel in 0 until 3) {
                val delta = bases[1][channel] - bases[0][channel]
                block[channel] = ((bases[0][channel] shl 3) or (delta and 7)).toByte()
            }
        } else {
            for (channel in 0 until 3) {
                block[channel] = ((bases[0][channel] shl 4) or bases[1][channel]).toByte()
            }
        }
        block[3] =
            ((table1 shl 5) or (table2 shl 2) or (if (differential) 2 else 0) or flip).toByte()
        val expanded = bases.map { expandBase(it, differential) }
        var error = 0.0
        for (x in 0 until 4) {
            for (y in 0 until 4) {
                val second = if (flip == 0) x >= 2 else y >= 2
                val base = expanded[if (second) 1 else 0]
                val table = MODIFIERS[if (second) table2 else table1]
                val pixelIndex = y * 4 + x
                val transparent = punchthrough && (pixels[pixelIndex * 4 + 3].toInt() and 0xFF) < 128
                val (bestIndex, bestError) =
                    bestRgbPixelIndex(pixels, pixelIndex, base, table, transparent, punchthrough)
                error += bestError
                writePixelIndex(block, x, y, bestIndex)
            }
        }
        return RgbCandidate(block, error)
    }

    /** Best modifier index (and its error) for one pixel of an RGB candidate. */
    private fun bestRgbPixelIndex(
        pixels: ByteArray,
        pixelIndex: Int,
        base: IntArray,
        table: IntArray,
        transparent: Boolean,
        punchthrough: Boolean,
    ): Pair<Int, Double> {
        var bestIndex = 0
        var bestError = Double.MAX_VALUE
        for (index in 0 until 4) {
            if (transparent && index != 2) continue
            if (!transparent && punchthrough && index == 2) continue
            val modifier =
                if (punchthrough) {
                    when (index) {
                        1 -> table[1]
                        3 -> -table[1]
                        else -> 0
                    }
                } else {
                    when (index) {
                        0 -> table[0]
                        1 -> table[1]
                        2 -> -table[0]
                        else -> -table[1]
                    }
                }
            var pixelError = 0.0
            if (!transparent) {
                for (channel in 0 until 3) {
                    val diff =
                        (pixels[pixelIndex * 4 + channel].toInt() and 0xFF) -
                            clamp255(base[channel] + modifier)
                    pixelError += diff * diff
                }
            }
            if (pixelError < bestError) {
                bestError = pixelError
                bestIndex = index
            }
        }
        return bestIndex to bestError
    }

    private fun writePixelIndex(
        block: ByteArray,
        x: Int,
        y: Int,
        index: Int,
    ) {
        val p = x * 4 + y
        if ((index shr 1) and 1 == 1) {
            val byteIndex = 7 - (16 + p) / 8
            block[byteIndex] = (block[byteIndex].toInt() or (1 shl ((16 + p) % 8))).toByte()
        }
        if (index and 1 == 1) {
            val byteIndex = 7 - p / 8
            block[byteIndex] = (block[byteIndex].toInt() or (1 shl (p % 8))).toByte()
        }
    }

    internal fun encodeEacBlock(
        pixels: ByteArray,
        channel: Int,
    ): ByteArray {
        val values = IntArray(16) { pixels[it * 4 + channel].toInt() and 0xFF }
        val mean = values.average().toInt()
        var bestBlock: ByteArray? = null
        var bestError = Double.MAX_VALUE
        for (base in max(0, mean - 16)..min(255, mean + 16)) {
            for (multiplier in 0..15) {
                for (tableIndex in 0 until 16) {
                    val (error, indices) = evaluateEacCandidate(values, base, multiplier, EAC_TABLES[tableIndex])
                    if (error < bestError) {
                        bestError = error
                        bestBlock = packEacBlock(base, multiplier, tableIndex, indices)
                        if (error == 0.0) return bestBlock
                    }
                }
            }
        }
        return bestBlock!!
    }

    /**
     * EAC R11/RG11 encode: searches base, multiplier and table
     * under the 11-bit reconstruction in [decodeEacR11Block], so
     * multiplier 0 (fine 11-bit steps) is available for smooth
     * single-channel data.
     */
    @Suppress("NestedBlockDepth") // exhaustive encoder search loops
    internal fun encodeEacR11Block(
        pixels: ByteArray,
        channel: Int,
    ): ByteArray {
        val values = IntArray(16) { pixels[it * 4 + channel].toInt() and 0xFF }
        val mean = values.average().toInt()
        var bestBlock: ByteArray? = null
        var bestError = Double.MAX_VALUE
        for (base in max(0, mean - 16)..min(255, mean + 16)) {
            for (multiplierNibble in 0..15) {
                val multiplier = if (multiplierNibble == 0) 1 else multiplierNibble * 8
                for (tableIndex in 0 until 16) {
                    val table = EAC_TABLES[tableIndex]
                    var error = 0.0
                    val indices = IntArray(16)
                    for (i in 0 until 16) {
                        var bestIndex = 0
                        var bestPixelError = Int.MAX_VALUE
                        for (index in 0 until 8) {
                            val value11 = (base * 8 + 4 + table[index] * multiplier).coerceIn(0, 2047)
                            val decoded = value11 shr 3
                            val diff = values[i] - decoded
                            if (diff * diff < bestPixelError) {
                                bestPixelError = diff * diff
                                bestIndex = index
                            }
                        }
                        indices[i] = bestIndex
                        error += bestPixelError
                    }
                    if (error < bestError) {
                        bestError = error
                        bestBlock = packEacBlock(base, multiplierNibble, tableIndex, indices)
                        if (error == 0.0) return bestBlock
                    }
                }
            }
        }
        return bestBlock!!
    }

    /** Error and per-pixel indices for one (base, multiplier, table) EAC candidate. */
    private fun evaluateEacCandidate(
        values: IntArray,
        base: Int,
        multiplier: Int,
        table: IntArray,
    ): Pair<Double, IntArray> {
        var error = 0.0
        val indices = IntArray(16)
        for (i in 0 until 16) {
            var bestIndex = 0
            var bestPixelError = Int.MAX_VALUE
            for (index in 0 until 8) {
                val decoded = clamp255(base + table[index] * multiplier)
                val diff = values[i] - decoded
                if (diff * diff < bestPixelError) {
                    bestPixelError = diff * diff
                    bestIndex = index
                }
            }
            indices[i] = bestIndex
            error += bestPixelError
        }
        return error to indices
    }

    private fun packEacBlock(
        base: Int,
        multiplier: Int,
        tableIndex: Int,
        indices: IntArray,
    ): ByteArray {
        val block = ByteArray(8)
        block[0] = base.toByte()
        block[1] = ((multiplier shl 4) or tableIndex).toByte()
        for (p in 0 until 16) {
            val x = p / 4
            val y = p % 4
            val index = indices[y * 4 + x]
            val bitPosition = p * 3
            val byteIndex = 2 + bitPosition / 8
            val shift = 5 - bitPosition % 8
            if (shift >= 0) {
                block[byteIndex] =
                    (block[byteIndex].toInt() or (index shl shift)).toByte()
            } else {
                block[byteIndex] =
                    (block[byteIndex].toInt() or (index ushr -shift)).toByte()
                if (byteIndex + 1 < 8) {
                    block[byteIndex + 1] =
                        (block[byteIndex + 1].toInt() or (index shl (8 + shift))).toByte()
                }
            }
        }
        return block
    }

    // ---- Helpers ----

    private val DISTANCES: IntArray = intArrayOf(3, 6, 11, 16, 23, 32, 41, 64)

    private fun extractBlock(
        texture: TextureData,
        originX: Int,
        originY: Int,
    ): ByteArray {
        val pixels = ByteArray(64)
        for (y in 0 until 4) {
            for (x in 0 until 4) {
                val sx = min(texture.width - 1, originX + x)
                val sy = min(texture.height - 1, originY + y)
                val source = (sy * texture.width + sx) * 4
                val target = (y * 4 + x) * 4
                for (channel in 0 until 4) pixels[target + channel] = texture.rgba[source + channel]
            }
        }
        return pixels
    }

    private fun blitBlock(
        out: ByteArray,
        width: Int,
        height: Int,
        originX: Int,
        originY: Int,
        pixels: ByteArray,
    ) {
        for (y in 0 until 4) {
            for (x in 0 until 4) {
                val dx = originX + x
                val dy = originY + y
                if (dx >= width || dy >= height) continue
                val source = (y * 4 + x) * 4
                val target = (dy * width + dx) * 4
                for (channel in 0 until 4) out[target + channel] = pixels[source + channel]
            }
        }
    }

    private fun clamp255(value: Int): Int = value.coerceIn(0, 255)

    private fun extend4to8(value: Int): Int = (value shl 4) or value

    private fun extend5to8(value: Int): Int = (value shl 3) or (value shr 2)

    private fun extend6to8(value: Int): Int = (value shl 2) or (value shr 4)

    private fun extend7to8(value: Int): Int = (value shl 1) or (value shr 6)

    private fun signExtend3(value: Int): Int = if (value >= 4) value - 8 else value
}

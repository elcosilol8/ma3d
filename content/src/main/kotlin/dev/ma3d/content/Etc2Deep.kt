package dev.ma3d.content

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * ETC2/EAC depth beyond [Etc2Codec]: signed EAC (R11/RG11 SNORM, the
 * normal-map formats), block-mode analysis of encoded textures, and
 * format recommendation by measured quality.
 *
 * Signed EAC shares the unsigned block layout (base byte, multiplier
 * and table nibbles, sixteen 3-bit indices column-major); the base is
 * interpreted as a signed byte and the reconstructed value clamps to
 * [-128, 127]. Samples are exposed as 16-bit signed values using the
 * SNORM convention: -128 maps to -32768, other values scale by
 * 32767/127. The encoder searches base, multiplier and table for the
 * lowest squared error, like the unsigned path.
 *
 * Verification: hand-derived block vectors (individual, differential
 * and EAC layouts computed from the specification tables) plus
 * round-trip quality bounds in Wave8TextureTest. No reference ETC2
 * encoder was available in the build environment, so T/H/planar
 * decoding in [Etc2Codec] remains spec-derived, not
 * reference-verified; the analyzer only classifies those modes by
 * their trigger conditions, which are unambiguous.
 *
 * Signed single/dual channel EAC texture (R11 / RG11 SNORM). */
public class SignedEacTexture(
    public val channels: Int,
    public val width: Int,
    public val height: Int,
    public val data: ByteArray,
) {
    init {
        require(channels == 1 || channels == 2) { "signed EAC channels must be 1 or 2" }
        require(width > 0 && height > 0) { "texture dimensions must be positive" }
        require(data.size == byteSize(channels, width, height)) {
            "signed EAC data size ${data.size} != ${byteSize(channels, width, height)}"
        }
    }

    public companion object {
        public fun byteSize(
            channels: Int,
            width: Int,
            height: Int,
        ): Int = max(1, (width + 3) / 4) * max(1, (height + 3) / 4) * 8 * channels
    }
}

public object SignedEacCodec {
    // EAC modifier tables: eight signed offsets per table index.
    private val TABLES: Array<IntArray> =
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

    /** Converts an 8-bit signed-domain value to 16-bit SNORM. */
    public fun expandSigned(value: Int): Int =
        if (value <= -128) {
            -32768
        } else {
            (value.coerceIn(-127, 127) * 32767.0 / 127.0).roundToInt()
        }

    /** Converts a 16-bit SNORM sample to the 8-bit signed domain. */
    public fun contractSigned(sample: Int): Int =
        if (sample <= -32768) {
            -128
        } else {
            (sample.coerceIn(-32767, 32767) * 127.0 / 32767.0).roundToInt()
        }

    /**
     * Encodes interleaved 16-bit signed samples ([channels] per pixel,
     * row-major) into signed EAC blocks.
     */
    public fun encode(
        samples: ShortArray,
        channels: Int,
        width: Int,
        height: Int,
    ): SignedEacTexture {
        require(samples.size == width * height * channels) {
            "sample count ${samples.size} != $width*$height*$channels"
        }
        val blocksX = (width + 3) / 4
        val blocksY = (height + 3) / 4
        val out = ByteArray(SignedEacTexture.byteSize(channels, width, height))
        var offset = 0
        for (by in 0 until blocksY) {
            for (bx in 0 until blocksX) {
                for (channel in 0 until channels) {
                    val values = IntArray(16)
                    for (y in 0 until 4) {
                        for (x in 0 until 4) {
                            val sx = min(width - 1, bx * 4 + x)
                            val sy = min(height - 1, by * 4 + y)
                            values[y * 4 + x] =
                                contractSigned(samples[(sy * width + sx) * channels + channel].toInt())
                        }
                    }
                    encodeBlock(values).copyInto(out, offset)
                    offset += 8
                }
            }
        }
        return SignedEacTexture(channels, width, height, out)
    }

    /** Decodes to interleaved 16-bit signed samples, row-major. */
    public fun decode(texture: SignedEacTexture): ShortArray {
        val out = ShortArray(texture.width * texture.height * texture.channels)
        val blocksX = (texture.width + 3) / 4
        val blocksY = (texture.height + 3) / 4
        var offset = 0
        for (by in 0 until blocksY) {
            for (bx in 0 until blocksX) {
                for (channel in 0 until texture.channels) {
                    val values = decodeBlock(texture.data.copyOfRange(offset, offset + 8))
                    offset += 8
                    scatterBlock(texture, out, values, bx, by, channel)
                }
            }
        }
        return out
    }

    private fun scatterBlock(
        texture: SignedEacTexture,
        out: ShortArray,
        values: IntArray,
        bx: Int,
        by: Int,
        channel: Int,
    ) {
        for (y in 0 until 4) {
            for (x in 0 until 4) {
                val sx = bx * 4 + x
                val sy = by * 4 + y
                if (sx < texture.width && sy < texture.height) {
                    out[(sy * texture.width + sx) * texture.channels + channel] =
                        expandSigned(values[y * 4 + x]).toShort()
                }
            }
        }
    }

    /** Decodes one 8-byte block to 16 signed-domain values, row-major. */
    public fun decodeBlock(block: ByteArray): IntArray {
        require(block.size == 8) { "EAC block must be 8 bytes" }
        val base = block[0].toInt() // signed byte interpretation
        val multiplier = (block[1].toInt() and 0xFF) shr 4
        val table = TABLES[block[1].toInt() and 15]
        val out = IntArray(16)
        for (p in 0 until 16) {
            val index = blockIndex(block, p)
            val x = p / 4
            val y = p % 4
            out[y * 4 + x] = (base + table[index] * multiplier).coerceIn(-128, 127)
        }
        return out
    }

    /** Encodes 16 signed-domain values (row-major) into one block. */
    public fun encodeBlock(values: IntArray): ByteArray {
        require(values.size == 16) { "EAC block needs 16 values" }
        val mean = values.average().roundToInt()
        var bestBlock: ByteArray? = null
        var bestError = Double.MAX_VALUE
        for (base in max(-128, mean - 24)..min(127, mean + 24)) {
            for (multiplier in 0..15) {
                for (tableIndex in 0 until 16) {
                    val indices = IntArray(16)
                    val error = candidateError(values, base, multiplier, TABLES[tableIndex], indices)
                    if (error < bestError) {
                        bestError = error
                        bestBlock = packBlock(base, multiplier, tableIndex, indices)
                        if (error == 0.0) return bestBlock
                    }
                }
            }
        }
        return bestBlock!!
    }

    /** Squared error of one candidate, filling [indices] with its best picks. */
    private fun candidateError(
        values: IntArray,
        base: Int,
        multiplier: Int,
        table: IntArray,
        indices: IntArray,
    ): Double {
        var error = 0.0
        for (p in 0 until 16) {
            val target = values[(p % 4) * 4 + p / 4]
            var bestIndex = 0
            var bestValue = Int.MAX_VALUE
            for (index in 0 until 8) {
                val decoded = (base + table[index] * multiplier).coerceIn(-128, 127)
                val diff = abs(decoded - target)
                if (diff < bestValue) {
                    bestValue = diff
                    bestIndex = index
                }
            }
            indices[p] = bestIndex
            error += bestValue.toDouble() * bestValue
        }
        return error
    }

    private fun packBlock(
        base: Int,
        multiplier: Int,
        tableIndex: Int,
        indices: IntArray,
    ): ByteArray {
        val block = ByteArray(8)
        block[0] = base.toByte()
        block[1] = ((multiplier shl 4) or tableIndex).toByte()
        for (p in 0 until 16) {
            val bitPosition = p * 3
            val byteIndex = 2 + bitPosition / 8
            val shift = 5 - bitPosition % 8
            val wide = indices[p] shl (shift + 8)
            block[byteIndex] = (block[byteIndex].toInt() or (wide shr 8)).toByte()
            if (byteIndex + 1 < 8) {
                block[byteIndex + 1] = (block[byteIndex + 1].toInt() or (wide and 0xFF)).toByte()
            }
        }
        return block
    }

    private fun blockIndex(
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
}

/** ETC2 RGB block modes, classified by their trigger conditions. */
public enum class Etc2BlockMode {
    INDIVIDUAL,
    DIFFERENTIAL,
    T,
    H,
    PLANAR,
}

public class Etc2Analysis(
    public val format: Etc2Format,
    public val blockCount: Int,
    public val modeCounts: Map<Etc2BlockMode, Int>,
    public val flipCount: Int,
    public val eacTableCounts: IntArray,
    public val eacMultiplierHistogram: IntArray,
    public val meanEacMultiplier: Double,
) {
    public fun describe(): String {
        val builder = StringBuilder()
        builder.append("ETC2 $format blocks=$blockCount flip=$flipCount\n")
        for ((mode, count) in modeCounts.entries.sortedByDescending { it.value }) {
            val percent = if (blockCount == 0) 0.0 else count * 100.0 / blockCount
            builder.append("  mode $mode: $count (${"%.1f".format(percent)}%)\n")
        }
        val eacBlocks = eacTableCounts.sum()
        if (eacBlocks > 0) {
            builder.append("  EAC blocks=$eacBlocks meanMultiplier=${"%.2f".format(meanEacMultiplier)}\n")
            builder.append("  EAC tables=${eacTableCounts.joinToString(",")}\n")
        }
        return builder.toString()
    }
}

public object Etc2Analyzer {
    /**
     * Classifies every block of [texture]. RGB modes follow the
     * differential-overflow triggers: R+dR out of range is T mode,
     * G+dG is H mode, B+dB is planar; otherwise differential, and
     * diff=0 is individual. EAC halves contribute table/multiplier
     * histograms.
     */
    public fun analyze(texture: Etc2Texture): Etc2Analysis {
        val blocksX = (texture.width + 3) / 4
        val blocksY = (texture.height + 3) / 4
        val blockCount = blocksX * blocksY
        val modeCounts = mutableMapOf<Etc2BlockMode, Int>()
        val eacTables = IntArray(16)
        val eacMultipliers = IntArray(16)
        var flipCount = 0
        var multiplierSum = 0
        var eacBlocks = 0
        var offset = 0
        repeat(blockCount) {
            val block = texture.data.copyOfRange(offset, offset + texture.format.blockBytes)
            offset += texture.format.blockBytes
            when (texture.format) {
                Etc2Format.RGB8, Etc2Format.PUNCHTHROUGH_ALPHA1 -> {
                    val mode = classifyRgb(block)
                    modeCounts[mode] = (modeCounts[mode] ?: 0) + 1
                    if (block[3].toInt() and 1 == 1) flipCount++
                }
                Etc2Format.RGBA8 -> {
                    recordEac(block.copyOfRange(0, 8), eacTables, eacMultipliers)
                    eacBlocks++
                    multiplierSum += (block[1].toInt() and 0xFF) shr 4
                    val rgb = block.copyOfRange(8, 16)
                    val mode = classifyRgb(rgb)
                    modeCounts[mode] = (modeCounts[mode] ?: 0) + 1
                    if (rgb[3].toInt() and 1 == 1) flipCount++
                }
                Etc2Format.EAC_R11 -> {
                    recordEac(block, eacTables, eacMultipliers)
                    eacBlocks++
                    multiplierSum += (block[1].toInt() and 0xFF) shr 4
                }
                Etc2Format.EAC_RG11 -> {
                    recordEac(block.copyOfRange(0, 8), eacTables, eacMultipliers)
                    recordEac(block.copyOfRange(8, 16), eacTables, eacMultipliers)
                    eacBlocks += 2
                    multiplierSum += ((block[1].toInt() and 0xFF) shr 4) +
                        ((block[9].toInt() and 0xFF) shr 4)
                }
            }
        }
        return Etc2Analysis(
            format = texture.format,
            blockCount = blockCount,
            modeCounts = modeCounts,
            flipCount = flipCount,
            eacTableCounts = eacTables,
            eacMultiplierHistogram = eacMultipliers,
            meanEacMultiplier = if (eacBlocks == 0) 0.0 else multiplierSum.toDouble() / eacBlocks,
        )
    }

    /** Mode of one 8-byte ETC2 RGB block by its trigger conditions. */
    public fun classifyRgb(block: ByteArray): Etc2BlockMode {
        require(block.size == 8) { "ETC2 RGB block must be 8 bytes" }
        val b = IntArray(8) { block[it].toInt() and 0xFF }
        val diff = (b[3] shr 1) and 1
        if (diff == 0) return Etc2BlockMode.INDIVIDUAL

        fun signExtend3(value: Int): Int = if (value >= 4) value - 8 else value
        val r = b[0] shr 3
        val g = b[1] shr 3
        val blue = b[2] shr 3
        return when {
            r + signExtend3(b[0] and 7) !in 0..31 -> Etc2BlockMode.T
            g + signExtend3(b[1] and 7) !in 0..31 -> Etc2BlockMode.H
            blue + signExtend3(b[2] and 7) !in 0..31 -> Etc2BlockMode.PLANAR
            else -> Etc2BlockMode.DIFFERENTIAL
        }
    }

    private fun recordEac(
        block: ByteArray,
        tables: IntArray,
        multipliers: IntArray,
    ) {
        multipliers[(block[1].toInt() and 0xFF) shr 4]++
        tables[block[1].toInt() and 15]++
    }
}

/** One format candidate measured against a source texture. */
public data class Etc2FormatCandidate(
    public val format: Etc2Format,
    public val byteSize: Int,
    public val bitsPerPixel: Double,
    public val quality: Etc2Quality,
)

public object Etc2FormatAdvisor {
    /**
     * Encodes [texture] in every format that can represent it and
     * measures quality, so the cooker picks by budget instead of by
     * habit. Alpha-bearing sources skip RGB8/EAC; single-channel
     * intent should pass [candidates] explicitly.
     */
    public fun evaluate(
        texture: TextureData,
        candidates: List<Etc2Format> = Etc2Format.entries,
    ): List<Etc2FormatCandidate> =
        candidates.map { format ->
            val encoded = Etc2Codec.encode(texture, format)
            Etc2FormatCandidate(
                format = format,
                byteSize = encoded.data.size,
                bitsPerPixel = encoded.bitsPerPixel.toDouble(),
                quality = Etc2Codec.quality(texture, encoded),
            )
        }

    /**
     * Smallest candidate whose PSNR meets [minPsnrDb], or the
     * highest-PSNR candidate when none meets it.
     */
    public fun recommend(
        texture: TextureData,
        minPsnrDb: Double,
        candidates: List<Etc2Format> = Etc2Format.entries,
    ): Etc2FormatCandidate {
        val evaluated = evaluate(texture, candidates)
        val meeting = evaluated.filter { it.quality.psnrDb >= minPsnrDb }
        return meeting.minByOrNull { it.byteSize }
            ?: evaluated.maxByOrNull { it.quality.psnrDb }
            ?: throw ImportException("no ETC2 format candidates")
    }

    /** Root-mean-square error helper for signed sample comparisons. */
    public fun signedRmse(
        expected: ShortArray,
        actual: ShortArray,
    ): Double {
        require(expected.size == actual.size) { "sample counts differ" }
        if (expected.isEmpty()) return 0.0
        var sum = 0.0
        for (index in expected.indices) {
            val diff = expected[index].toDouble() - actual[index].toDouble()
            sum += diff * diff
        }
        return sqrt(sum / expected.size)
    }
}

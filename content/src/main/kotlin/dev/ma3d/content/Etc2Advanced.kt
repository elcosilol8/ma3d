package dev.ma3d.content

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * ETC2 RGB encoder with the full mode set: individual and
 * differential (via [Etc2Codec]) plus T, H and planar modes,
 * which the base encoder deliberately skipped.
 *
 * Wave 9 first verified the decoder against an independent ETC2
 * decoder (texture2ddecoder) with seeded random blocks: the
 * T/H/planar bit extraction and the pixel-index planes in
 * [Etc2Codec] were wrong and are now fixed to the Khronos Data
 * Format Specification layout (texel i = x*4+y, index MSB at
 * block bit 16+i, LSB at bit i). The reference vectors live in
 * Wave9Etc2VectorsTest. This encoder packs the same layouts, so
 * its output decodes identically in reference decoders; the test
 * suite checks mode classification and that advanced encoding
 * never loses to the base encoder on the same texture.
 *
 * Mode search per block:
 * - T/H: two 4-bit base colors seeded from a median split of the
 *   block along its principal color axis, all eight distances,
 *   then coordinate-descent refinement of both base colors.
 * - Planar: least-squares fit of origin/horizontal/vertical
 *   colors, quantized to RGB676, then per-channel refinement.
 * - The best candidate by squared error wins; ties keep the
 *   simpler mode.
 *
 * Packing T/H/planar must also satisfy the mode trigger
 * conditions (the differential-overflow encoding): free bits in
 * each layout are searched so the block classifies as the
 * intended mode. A planar candidate whose colors cannot trigger
 * planar mode is discarded rather than emitted misclassified.
 */
public enum class Etc2RgbMode { INDIVIDUAL, DIFFERENTIAL, T, H, PLANAR }

public class Etc2AdvancedResult(
    public val texture: Etc2Texture,
    public val modeHistogram: Map<Etc2RgbMode, Int>,
    public val meanSquaredError: Double,
    public val baseMeanSquaredError: Double,
) {
    /** Fraction of blocks that used T, H or planar mode. */
    public val advancedFraction: Double
        get() {
            val total = modeHistogram.values.sum()
            if (total == 0) return 0.0
            val advanced =
                (modeHistogram[Etc2RgbMode.T] ?: 0) +
                    (modeHistogram[Etc2RgbMode.H] ?: 0) +
                    (modeHistogram[Etc2RgbMode.PLANAR] ?: 0)
            return advanced.toDouble() / total
        }
}

public object Etc2AdvancedEncoder {
    private val DISTANCES: IntArray = intArrayOf(3, 6, 11, 16, 23, 32, 41, 64)

    /**
     * Encodes an RGB8 or RGBA8 texture, choosing the best ETC2
     * RGB mode per block. Alpha (RGBA8) uses the existing EAC
     * encoder. The result reports the mode histogram and the
     * error against the base encoder for cook diagnostics.
     */
    public fun encode(
        texture: TextureData,
        format: Etc2Format = Etc2Format.RGB8,
    ): Etc2AdvancedResult {
        require(format == Etc2Format.RGB8 || format == Etc2Format.RGBA8) {
            "advanced encoder supports RGB8/RGBA8, not $format"
        }
        val blocksX = (texture.width + 3) / 4
        val blocksY = (texture.height + 3) / 4
        val out = ByteArray(blocksX * blocksY * format.blockBytes)
        val histogram = mutableMapOf<Etc2RgbMode, Int>()
        var offset = 0
        var totalError = 0.0
        var baseError = 0.0
        for (by in 0 until blocksY) {
            for (bx in 0 until blocksX) {
                val pixels = extractBlock(texture, bx * 4, by * 4)
                val (block, mode, error) = encodeRgbBlock(pixels)
                histogram[mode] = (histogram[mode] ?: 0) + 1
                totalError += error
                baseError += blockError(pixels, Etc2Codec.encodeRgbBlock(pixels))
                if (format == Etc2Format.RGBA8) {
                    Etc2Codec.encodeEacBlock(pixels, channel = 3).copyInto(out, offset)
                    offset += 8
                }
                block.copyInto(out, offset)
                offset += 8
            }
        }
        val samples = blocksX * blocksY * 16 * 3
        return Etc2AdvancedResult(
            texture = Etc2Texture(format, texture.width, texture.height, out),
            modeHistogram = histogram,
            meanSquaredError = totalError / samples,
            baseMeanSquaredError = baseError / samples,
        )
    }

    /** Classifies an encoded RGB block by its trigger conditions. */
    public fun classify(block: ByteArray): Etc2RgbMode {
        require(block.size == 8) { "ETC2 RGB block must be 8 bytes" }
        val b = IntArray(8) { block[it].toInt() and 0xFF }
        if ((b[3] shr 1) and 1 == 0) return Etc2RgbMode.INDIVIDUAL

        fun overflow(channel: Int): Boolean {
            val base = b[channel] shr 3
            val delta = signExtend3(b[channel] and 7)
            return base + delta !in 0..31
        }
        return when {
            overflow(0) -> Etc2RgbMode.T
            overflow(1) -> Etc2RgbMode.H
            overflow(2) -> Etc2RgbMode.PLANAR
            else -> Etc2RgbMode.DIFFERENTIAL
        }
    }

    internal fun encodeRgbBlock(pixels: ByteArray): Triple<ByteArray, Etc2RgbMode, Double> {
        val baseBlock = Etc2Codec.encodeRgbBlock(pixels)
        var bestBlock = baseBlock
        var bestMode = classify(baseBlock)
        var bestError = blockError(pixels, baseBlock)
        for ((candidate, mode) in listOfNotNull(
            encodeTMode(pixels)?.let { it to Etc2RgbMode.T },
            encodeHMode(pixels)?.let { it to Etc2RgbMode.H },
            encodePlanarMode(pixels)?.let { it to Etc2RgbMode.PLANAR },
        )) {
            val error = blockError(pixels, candidate)
            if (error < bestError) {
                bestBlock = candidate
                bestMode = mode
                bestError = error
            }
        }
        return Triple(bestBlock, bestMode, bestError)
    }

    internal fun blockError(
        pixels: ByteArray,
        block: ByteArray,
    ): Double {
        val decoded = Etc2Codec.decodeRgbBlock(block, punchthrough = false)
        var error = 0.0
        for (index in 0 until 16) {
            for (channel in 0 until 3) {
                val diff =
                    (pixels[index * 4 + channel].toInt() and 0xFF) -
                        (decoded[index * 4 + channel].toInt() and 0xFF)
                error += diff * diff
            }
        }
        return error
    }

    // ---- T and H modes ----

    private fun encodeTMode(pixels: ByteArray): ByteArray? {
        val seeds = seedBaseColors(pixels)
        var best: ByteArray? = null
        var bestError = Double.MAX_VALUE
        for (distanceIndex in 0 until 8) {
            val refined =
                refinePaintColors(pixels, seeds) { c1, c2 ->
                    arrayOf(c1, offset(c2, DISTANCES[distanceIndex]), c2, offset(c2, -DISTANCES[distanceIndex]))
                }
            val block = packTMode(refined.first, refined.second, distanceIndex, pixels)
            val error = blockError(pixels, block)
            if (error < bestError) {
                bestError = error
                best = block
            }
        }
        return best
    }

    private fun encodeHMode(pixels: ByteArray): ByteArray? {
        val seeds = seedBaseColors(pixels)
        var best: ByteArray? = null
        var bestError = Double.MAX_VALUE
        for (distanceIndex in 0 until 8) {
            val refined =
                refinePaintColors(pixels, seeds) { c1, c2 ->
                    arrayOf(
                        offset(c1, DISTANCES[distanceIndex]),
                        offset(c1, -DISTANCES[distanceIndex]),
                        offset(c2, DISTANCES[distanceIndex]),
                        offset(c2, -DISTANCES[distanceIndex]),
                    )
                }
            val block = packHMode(refined.first, refined.second, distanceIndex, pixels) ?: continue
            val error = blockError(pixels, block)
            if (error < bestError) {
                bestError = error
                best = block
            }
        }
        return best
    }

    /**
     * Two 4-bit base colors from a median split along the channel
     * with the largest variance, plus the swapped assignment.
     */
    private fun seedBaseColors(pixels: ByteArray): Pair<IntArray, IntArray> {
        val means = DoubleArray(3)
        for (index in 0 until 16) {
            for (channel in 0 until 3) means[channel] += pixels[index * 4 + channel].toInt() and 0xFF
        }
        for (channel in 0 until 3) means[channel] /= 16
        val variances = DoubleArray(3)
        for (index in 0 until 16) {
            for (channel in 0 until 3) {
                val diff = (pixels[index * 4 + channel].toInt() and 0xFF) - means[channel]
                variances[channel] += diff * diff
            }
        }
        val axis = (0 until 3).maxByOrNull { variances[it] } ?: 0
        val order = (0 until 16).sortedBy { pixels[it * 4 + axis].toInt() and 0xFF }

        fun meanColor(indices: List<Int>): IntArray {
            val sums = IntArray(3)
            for (index in indices) {
                for (channel in 0 until 3) sums[channel] += pixels[index * 4 + channel].toInt() and 0xFF
            }
            return IntArray(3) { quantize4(sums[it].toDouble() / indices.size) }
        }
        return meanColor(order.subList(0, 8)) to meanColor(order.subList(8, 16))
    }

    /**
     * Coordinate descent on two 4-bit base colors against the
     * paint set they generate. Paints are expanded 8-bit colors;
     * each pixel takes its nearest paint.
     */
    private fun refinePaintColors(
        pixels: ByteArray,
        seeds: Pair<IntArray, IntArray>,
        paintsOf: (IntArray, IntArray) -> Array<IntArray>,
    ): Pair<IntArray, IntArray> {
        fun errorOf(
            c1: IntArray,
            c2: IntArray,
        ): Double {
            val paints = paintsOf(expand4(c1), expand4(c2))
            var error = 0.0
            for (index in 0 until 16) {
                var best = Double.MAX_VALUE
                for (paint in paints) {
                    var pixelError = 0.0
                    for (channel in 0 until 3) {
                        val diff = (pixels[index * 4 + channel].toInt() and 0xFF) - paint[channel]
                        pixelError += diff * diff
                    }
                    if (pixelError < best) best = pixelError
                }
                error += best
            }
            return error
        }
        var c1 = seeds.first.copyOf()
        var c2 = seeds.second.copyOf()
        var bestError = errorOf(c1, c2)
        // The swapped assignment is a different candidate for T
        // mode (base1 is a single paint, base2 has three).
        val swappedError = errorOf(c2, c1)
        if (swappedError < bestError) {
            val swap = c1
            c1 = c2
            c2 = swap
            bestError = swappedError
        }
        var improved = true
        var rounds = 0
        while (improved && rounds < 4) {
            improved = false
            rounds++
            for (which in 0..1) {
                for (channel in 0 until 3) {
                    for (step in intArrayOf(-1, 1)) {
                        val trial1 = c1.copyOf()
                        val trial2 = c2.copyOf()
                        if (which == 0) {
                            trial1[channel] = (trial1[channel] + step).coerceIn(0, 15)
                        } else {
                            trial2[channel] = (trial2[channel] + step).coerceIn(0, 15)
                        }
                        val error = errorOf(trial1, trial2)
                        if (error < bestError) {
                            c1 = trial1
                            c2 = trial2
                            bestError = error
                            improved = true
                        }
                    }
                }
            }
        }
        return c1 to c2
    }

    private fun packTMode(
        c1: IntArray,
        c2: IntArray,
        distanceIndex: Int,
        pixels: ByteArray,
    ): ByteArray {
        var value = 0L

        fun setBits(
            offset: Int,
            count: Int,
            field: Int,
        ) {
            value = value or ((field.toLong() and ((1L shl count) - 1)) shl offset)
        }
        setBits(59, 2, c1[0] shr 2)
        setBits(56, 2, c1[0] and 3)
        setBits(52, 4, c1[1])
        setBits(48, 4, c1[2])
        setBits(44, 4, c2[0])
        setBits(40, 4, c2[1])
        setBits(36, 4, c2[2])
        setBits(34, 2, distanceIndex shr 1)
        setBits(33, 1, 1)
        setBits(32, 1, distanceIndex and 1)
        // Free bits 63..61 and 58 must trigger T mode (R overflow).
        val paints =
            arrayOf(
                expand4(c1),
                offset(expand4(c2), DISTANCES[distanceIndex]),
                expand4(c2),
                offset(expand4(c2), -DISTANCES[distanceIndex]),
            )
        value = withPaintIndices(value, pixels, paints)
        for (free in 0 until 16) {
            var trial = value
            trial = trial or ((free.toLong() and 7) shl 61)
            trial = trial or (((free shr 3).toLong() and 1) shl 58)
            val block = longToBlock(trial)
            if (classify(block) == Etc2RgbMode.T) return block
        }
        // The search above always has a solution (see file header);
        // reaching here means a packing bug, not bad input.
        throw IllegalStateException("could not pack T mode block")
    }

    private fun packHMode(
        c1: IntArray,
        c2: IntArray,
        distanceIndex: Int,
        pixels: ByteArray,
    ): ByteArray? {
        // The distance index low bit is derived from the base
        // color ordering, so only indices with matching parity
        // are encodable for a given pair.
        val value1 = (expand4(c1)[0] shl 16) or (expand4(c1)[1] shl 8) or expand4(c1)[2]
        val value2 = (expand4(c2)[0] shl 16) or (expand4(c2)[1] shl 8) or expand4(c2)[2]
        val parity = if (value1 >= value2) 1 else 0
        if ((distanceIndex and 1) != parity) return null
        var value = 0L

        fun setBits(
            offset: Int,
            count: Int,
            field: Int,
        ) {
            value = value or ((field.toLong() and ((1L shl count) - 1)) shl offset)
        }
        setBits(59, 4, c1[0])
        setBits(56, 3, c1[1] shr 1)
        setBits(52, 1, c1[1] and 1)
        setBits(51, 1, c1[2] shr 3)
        setBits(47, 3, c1[2] and 7)
        setBits(43, 4, c2[0])
        setBits(39, 4, c2[1])
        setBits(35, 4, c2[2])
        setBits(34, 1, distanceIndex shr 2)
        setBits(33, 1, 1)
        setBits(32, 1, (distanceIndex shr 1) and 1)
        val paints =
            arrayOf(
                offset(expand4(c1), DISTANCES[distanceIndex]),
                offset(expand4(c1), -DISTANCES[distanceIndex]),
                offset(expand4(c2), DISTANCES[distanceIndex]),
                offset(expand4(c2), -DISTANCES[distanceIndex]),
            )
        value = withPaintIndices(value, pixels, paints)
        // Free bits 63, 55, 54, 53, 50 must trigger H mode: R in
        // range, G overflowing.
        val freeOffsets = intArrayOf(63, 55, 54, 53, 50)
        for (free in 0 until 32) {
            var trial = value
            for ((index, offset) in freeOffsets.withIndex()) {
                if ((free shr index) and 1 == 1) trial = trial or (1L shl offset)
            }
            val block = longToBlock(trial)
            if (classify(block) == Etc2RgbMode.H) return block
        }
        return null
    }

    private fun withPaintIndices(
        value: Long,
        pixels: ByteArray,
        paints: Array<IntArray>,
    ): Long {
        var result = value
        for (x in 0 until 4) {
            for (y in 0 until 4) {
                val index = y * 4 + x
                var bestPaint = 0
                var bestError = Double.MAX_VALUE
                for ((paintIndex, paint) in paints.withIndex()) {
                    var error = 0.0
                    for (channel in 0 until 3) {
                        val diff = (pixels[index * 4 + channel].toInt() and 0xFF) - paint[channel]
                        error += diff * diff
                    }
                    if (error < bestError) {
                        bestError = error
                        bestPaint = paintIndex
                    }
                }
                val texel = x * 4 + y
                if ((bestPaint shr 1) and 1 == 1) result = result or (1L shl (16 + texel))
                if (bestPaint and 1 == 1) result = result or (1L shl texel)
            }
        }
        return result
    }

    // ---- Planar mode ----

    private fun encodePlanarMode(pixels: ByteArray): ByteArray? {
        // Least squares per channel: value ~= a + b*x + c*y, then
        // O = a, H = a + 4b, V = a + 4c in the decoder's model
        // (x*(H-O) + y*(V-O) + 4O + 2) / 4.
        val origin = IntArray(3)
        val horizontal = IntArray(3)
        val vertical = IntArray(3)
        for (channel in 0 until 3) {
            var sum = 0.0
            var sumX = 0.0
            var sumY = 0.0
            var sumXX = 0.0
            var sumYY = 0.0
            var sumXY = 0.0
            var sumV = 0.0
            var sumXV = 0.0
            var sumYV = 0.0
            for (x in 0 until 4) {
                for (y in 0 until 4) {
                    val v = (pixels[(y * 4 + x) * 4 + channel].toInt() and 0xFF).toDouble()
                    sum += 1
                    sumX += x
                    sumY += y
                    sumXX += x * x
                    sumYY += y * y
                    sumXY += x * y
                    sumV += v
                    sumXV += x * v
                    sumYV += y * v
                }
            }
            val solution =
                solve3(
                    arrayOf(
                        doubleArrayOf(sum, sumX, sumY, sumV),
                        doubleArrayOf(sumX, sumXX, sumXY, sumXV),
                        doubleArrayOf(sumY, sumXY, sumYY, sumYV),
                    ),
                ) ?: return null
            val a = solution[0]
            val b = solution[1]
            val c = solution[2]
            origin[channel] = a.roundToInt().coerceIn(0, 255)
            horizontal[channel] = (a + 4 * b).roundToInt().coerceIn(0, 255)
            vertical[channel] = (a + 4 * c).roundToInt().coerceIn(0, 255)
        }
        var best: ByteArray? = null
        var bestError = Double.MAX_VALUE
        // Refine each quantized channel of O/H/V by one step.
        val quantized =
            arrayOf(
                quantize676(origin),
                quantize676(horizontal),
                quantize676(vertical),
            )

        fun evaluate(colors: Array<IntArray>): ByteArray? = packPlanarMode(colors[0], colors[1], colors[2])
        var current = quantized
        var currentBlock = evaluate(current)
        var currentError = currentBlock?.let { blockError(pixels, it) } ?: Double.MAX_VALUE
        var improved = true
        var rounds = 0
        while (improved && rounds < 3) {
            improved = false
            rounds++
            for (which in 0 until 3) {
                for (channel in 0 until 3) {
                    for (step in intArrayOf(-1, 1)) {
                        val trial = Array(3) { current[it].copyOf() }
                        val limit = if (channel == 1) 127 else 63
                        trial[which][channel] = (trial[which][channel] + step).coerceIn(0, limit)
                        val block = evaluate(trial) ?: continue
                        val error = blockError(pixels, block)
                        if (error < currentError) {
                            current = trial
                            currentBlock = block
                            currentError = error
                            improved = true
                        }
                    }
                }
            }
        }
        if (currentBlock != null && currentError < bestError) {
            best = currentBlock
            bestError = currentError
        }
        return best
    }

    private fun packPlanarMode(
        origin: IntArray,
        horizontal: IntArray,
        vertical: IntArray,
    ): ByteArray? {
        var value = 0L

        fun setBits(
            offset: Int,
            count: Int,
            field: Int,
        ) {
            value = value or ((field.toLong() and ((1L shl count) - 1)) shl offset)
        }
        setBits(57, 6, origin[0])
        setBits(56, 1, origin[1] shr 6)
        setBits(49, 6, origin[1] and 63)
        setBits(48, 1, origin[2] shr 5)
        setBits(43, 2, (origin[2] shr 3) and 3)
        setBits(39, 3, origin[2] and 7)
        setBits(34, 5, horizontal[0] shr 1)
        setBits(33, 1, 1)
        setBits(32, 1, horizontal[0] and 1)
        setBits(25, 7, horizontal[1])
        setBits(19, 6, horizontal[2])
        setBits(13, 6, vertical[0])
        setBits(6, 7, vertical[1])
        setBits(0, 6, vertical[2])
        // Free bits must trigger planar: R and G in range, B out.
        val freeOffsets = intArrayOf(63, 55, 47, 46, 45, 42, 40)
        for (free in 0 until 128) {
            var trial = value
            for ((index, offset) in freeOffsets.withIndex()) {
                if ((free shr index) and 1 == 1) trial = trial or (1L shl offset)
            }
            val block = longToBlock(trial)
            if (classify(block) == Etc2RgbMode.PLANAR) return block
        }
        return null
    }

    private fun solve3(rows: Array<DoubleArray>): DoubleArray? {
        val a = Array(3) { rows[it].copyOf() }
        for (column in 0 until 3) {
            var pivot = column
            for (row in column + 1 until 3) {
                if (abs(a[row][column]) > abs(a[pivot][column])) pivot = row
            }
            if (abs(a[pivot][column]) < 1e-9) return null
            val swap = a[column]
            a[column] = a[pivot]
            a[pivot] = swap
            for (row in 0 until 3) {
                if (row == column) continue
                val factor = a[row][column] / a[column][column]
                for (index in column until 4) a[row][index] -= factor * a[column][index]
            }
        }
        return DoubleArray(3) { a[it][3] / a[it][it] }
    }

    // ---- helpers ----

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

    private fun longToBlock(value: Long): ByteArray = ByteArray(8) { index -> (value ushr (56 - index * 8)).toByte() }

    private fun quantize4(value: Double): Int = (value * 15 / 255).roundToInt().coerceIn(0, 15)

    private fun quantize676(color: IntArray): IntArray =
        intArrayOf(
            (color[0] * 63 / 255.0).roundToInt().coerceIn(0, 63),
            (color[1] * 127 / 255.0).roundToInt().coerceIn(0, 127),
            (color[2] * 63 / 255.0).roundToInt().coerceIn(0, 63),
        )

    private fun expand4(color: IntArray): IntArray = IntArray(3) { (color[it] shl 4) or color[it] }

    private fun offset(
        color: IntArray,
        delta: Int,
    ): IntArray = IntArray(3) { (color[it] + delta).coerceIn(0, 255) }

    private fun signExtend3(value: Int): Int = if (value >= 4) value - 8 else value

    /** Worst-block error location, for cook quality gates. */
    public fun worstBlock(
        texture: TextureData,
        encoded: Etc2Texture,
    ): Pair<Int, Double> {
        val decoded = Etc2Codec.decode(encoded)
        val blocksX = (texture.width + 3) / 4
        val blocksY = (texture.height + 3) / 4
        var worstIndex = -1
        var worstError = -1.0
        for (by in 0 until blocksY) {
            for (bx in 0 until blocksX) {
                var error = 0.0
                for (y in 0 until 4) {
                    for (x in 0 until 4) {
                        val sx = min(texture.width - 1, bx * 4 + x)
                        val sy = min(texture.height - 1, by * 4 + y)
                        for (channel in 0 until 3) {
                            val diff =
                                (texture.rgba[(sy * texture.width + sx) * 4 + channel].toInt() and 0xFF) -
                                    (decoded.rgba[(sy * texture.width + sx) * 4 + channel].toInt() and 0xFF)
                            error += diff * diff
                        }
                    }
                }
                if (error > worstError) {
                    worstError = error
                    worstIndex = by * blocksX + bx
                }
            }
        }
        return worstIndex to max(0.0, worstError)
    }
}

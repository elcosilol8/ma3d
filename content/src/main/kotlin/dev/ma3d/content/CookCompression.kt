package dev.ma3d.content

import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/*
 * Texture atlas packing (MaxRects), software block compression
 * (BC1/BC3/BC4/BC5 codecs plus an ASTC-shaped 16-byte block codec — see
 * [AstcStyleCodec] for its honest limits) and an incremental cook pipeline
 * with a dependency graph, content hashing and a serialisable cache.
 */

public data class AtlasRect(
    public val name: String,
    public val width: Int,
    public val height: Int,
) {
    init {
        require(name.isNotBlank() && width > 0 && height > 0) { "atlas rect needs name and positive size" }
    }
}

public data class AtlasPlacement(
    public val name: String,
    public val page: Int,
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
    public val rotated: Boolean = false,
) {
    public fun u0(pageWidth: Int): Float = x.toFloat() / pageWidth

    public fun v0(pageHeight: Int): Float = y.toFloat() / pageHeight

    public fun u1(pageWidth: Int): Float = (x + width).toFloat() / pageWidth

    public fun v1(pageHeight: Int): Float = (y + height).toFloat() / pageHeight
}

public class AtlasResult(
    public val pageWidth: Int,
    public val pageHeight: Int,
    public val placements: List<AtlasPlacement>,
    public val pageCount: Int,
) {
    public fun placement(name: String): AtlasPlacement? = placements.firstOrNull { it.name == name }

    /** Fraction of atlas area covered by sprites (padding excluded). */
    public fun occupancy(): Float {
        val used = placements.sumOf { it.width.toLong() * it.height }
        val total = pageWidth.toLong() * pageHeight * max(1, pageCount)
        return used.toFloat() / total
    }
}

/**
 * MaxRects bin packing with best-area-fit, optional 90° rotation, padding
 * (bleed guard) and multi-page spill. Deterministic: input is sorted by
 * descending area, ties by name.
 */
public class AtlasPacker(
    public val pageWidth: Int = 2048,
    public val pageHeight: Int = 2048,
    public val padding: Int = 2,
    public val allowRotation: Boolean = false,
) {
    init {
        require(pageWidth > 0 && pageHeight > 0) { "page size must be positive" }
        require(padding >= 0) { "padding must be >= 0" }
    }

    private data class FreeRect(
        var x: Int,
        var y: Int,
        var width: Int,
        var height: Int,
    )

    public fun pack(rects: List<AtlasRect>): AtlasResult {
        require(rects.map { it.name }.distinct().size == rects.size) { "duplicate atlas rect names" }
        for (rect in rects) {
            val fits = rect.width + padding <= pageWidth && rect.height + padding <= pageHeight
            val fitsRotated = allowRotation && rect.height + padding <= pageWidth && rect.width + padding <= pageHeight
            require(fits || fitsRotated) { "rect '${rect.name}' (${rect.width}x${rect.height}) exceeds atlas page" }
        }
        val sorted =
            rects.sortedWith(
                compareByDescending<AtlasRect> { it.width.toLong() * it.height }.thenBy { it.name },
            )
        val pages = mutableListOf<MutableList<FreeRect>>()
        val placements = mutableListOf<AtlasPlacement>()
        for (rect in sorted) {
            var placed = false
            for ((pageIndex, freeRects) in pages.withIndex()) {
                val spot = findSpot(freeRects, rect) ?: continue
                place(freeRects, spot)
                placements.add(
                    AtlasPlacement(
                        rect.name,
                        pageIndex,
                        spot.x,
                        spot.y,
                        if (spot.rotated) rect.height else rect.width,
                        if (spot.rotated) rect.width else rect.height,
                        spot.rotated,
                    ),
                )
                placed = true
                break
            }
            if (!placed) {
                val freeRects = mutableListOf(FreeRect(0, 0, pageWidth, pageHeight))
                pages.add(freeRects)
                val spot =
                    findSpot(freeRects, rect)
                        ?: throw IllegalStateException("rect '${rect.name}' does not fit an empty page")
                place(freeRects, spot)
                placements.add(
                    AtlasPlacement(
                        rect.name,
                        pages.lastIndex,
                        spot.x,
                        spot.y,
                        if (spot.rotated) rect.height else rect.width,
                        if (spot.rotated) rect.width else rect.height,
                        spot.rotated,
                    ),
                )
            }
        }
        return AtlasResult(pageWidth, pageHeight, placements, max(1, pages.size))
    }

    private data class Spot(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val rotated: Boolean,
    )

    private fun findSpot(
        freeRects: List<FreeRect>,
        rect: AtlasRect,
    ): Spot? {
        var best: Spot? = null
        var bestWaste = Long.MAX_VALUE
        for (free in freeRects) {
            for (rotated in listOf(false, true)) {
                if (rotated && !allowRotation) continue
                val w = (if (rotated) rect.height else rect.width) + padding
                val h = (if (rotated) rect.width else rect.height) + padding
                if (w <= free.width && h <= free.height) {
                    val waste = free.width.toLong() * free.height - w.toLong() * h
                    if (waste < bestWaste) {
                        bestWaste = waste
                        best = Spot(free.x, free.y, w, h, rotated)
                    }
                }
            }
        }
        return best
    }

    private fun place(
        freeRects: MutableList<FreeRect>,
        spot: Spot,
    ) {
        val used = FreeRect(spot.x, spot.y, spot.width, spot.height)
        val next = mutableListOf<FreeRect>()
        for (free in freeRects) {
            if (!intersects(free, used)) {
                next.add(free)
                continue
            }
            // Split the free rect around the used area (up to 4 remainders).
            if (used.x > free.x) next.add(FreeRect(free.x, free.y, used.x - free.x, free.height))
            if (used.x + used.width < free.x + free.width) {
                next.add(
                    FreeRect(
                        used.x + used.width,
                        free.y,
                        free.x + free.width - (used.x + used.width),
                        free.height,
                    ),
                )
            }
            if (used.y > free.y) next.add(FreeRect(free.x, free.y, free.width, used.y - free.y))
            if (used.y + used.height < free.y + free.height) {
                next.add(
                    FreeRect(
                        free.x,
                        used.y + used.height,
                        free.width,
                        free.y + free.height - (used.y + used.height),
                    ),
                )
            }
        }
        // Prune contained rectangles.
        val pruned =
            next.filter { candidate ->
                next.none { other -> other !== candidate && contains(other, candidate) }
            }
        freeRects.clear()
        freeRects.addAll(pruned)
    }

    private fun intersects(
        a: FreeRect,
        b: FreeRect,
    ): Boolean = a.x < b.x + b.width && b.x < a.x + a.width && a.y < b.y + b.height && b.y < a.y + a.height

    private fun contains(
        outer: FreeRect,
        inner: FreeRect,
    ): Boolean =
        inner.x >= outer.x &&
            inner.y >= outer.y &&
            inner.x + inner.width <= outer.x + outer.width &&
            inner.y + inner.height <= outer.y + outer.height

    /** Blits sprite pixels into atlas pages; returns one [TextureData] per page. */
    public fun compose(
        result: AtlasResult,
        sprites: Map<String, TextureData>,
    ): List<TextureData> {
        val pages =
            (0 until result.pageCount).map {
                TextureData(result.pageWidth, result.pageHeight, ByteArray(result.pageWidth * result.pageHeight * 4))
            }
        for (placement in result.placements) {
            val sprite = sprites[placement.name] ?: continue
            val page = pages[placement.page]
            for (y in 0 until placement.height) {
                for (x in 0 until placement.width) {
                    val sx = if (placement.rotated) y else x
                    val sy = if (placement.rotated) sprite.height - 1 - x else y
                    if (sx !in 0 until sprite.width || sy !in 0 until sprite.height) continue
                    val src = (sy * sprite.width + sx) * 4
                    val dst = ((placement.y + y) * result.pageWidth + (placement.x + x)) * 4
                    for (c in 0 until 4) page.rgba[dst + c] = sprite.rgba[src + c]
                }
            }
        }
        return pages
    }
}

// ------------------------------------------------------- block compression

public enum class BlockFormat(
    public val blockBytes: Int,
    public val blockWidth: Int = 4,
    public val blockHeight: Int = 4,
) {
    BC1(8),
    BC3(16),
    BC4(8),
    BC5(16),
    ASTC_STYLE_4X4(16),
}

public class CompressedTexture(
    public val format: BlockFormat,
    public val width: Int,
    public val height: Int,
    public val data: ByteArray,
) {
    init {
        val blocksX = (width + format.blockWidth - 1) / format.blockWidth
        val blocksY = (height + format.blockHeight - 1) / format.blockHeight
        require(data.size == blocksX * blocksY * format.blockBytes) {
            "compressed size ${data.size} != ${blocksX * blocksY * format.blockBytes} for $format ${width}x$height"
        }
    }

    public val bytesPerPixel: Float get() = data.size.toFloat() / (width * height)
}

/**
 * Software BC1/BC3/BC4/BC5 encoder+decoder (DXT1/DXT5/ATI1/ATI2 layouts,
 * spec-compatible block formats). Encoding uses bounding-box endpoints with
 * inset and nearest-index assignment — decent quality, not optimal search.
 */
public object BcCodec {
    public fun encode(
        texture: TextureData,
        format: BlockFormat,
    ): CompressedTexture {
        require(format != BlockFormat.ASTC_STYLE_4X4) { "use AstcStyleCodec for ASTC_STYLE_4X4" }
        val blocksX = (texture.width + 3) / 4
        val blocksY = (texture.height + 3) / 4
        val out = ByteArray(blocksX * blocksY * format.blockBytes)
        var offset = 0
        for (by in 0 until blocksY) {
            for (bx in 0 until blocksX) {
                val pixels = extractBlock(texture, bx * 4, by * 4)
                val block =
                    when (format) {
                        BlockFormat.BC1 -> encodeColorBlock(pixels, allowAlpha = true)
                        BlockFormat.BC3 -> encodeAlphaBlock(pixels, channel = 3) + encodeColorBlock(pixels, allowAlpha = false)
                        BlockFormat.BC4 -> encodeAlphaBlock(pixels, channel = 0)
                        BlockFormat.BC5 -> encodeAlphaBlock(pixels, channel = 0) + encodeAlphaBlock(pixels, channel = 1)
                        BlockFormat.ASTC_STYLE_4X4 -> error("unreachable")
                    }
                block.copyInto(out, offset)
                offset += block.size
            }
        }
        return CompressedTexture(format, texture.width, texture.height, out)
    }

    public fun decode(compressed: CompressedTexture): TextureData {
        require(compressed.format != BlockFormat.ASTC_STYLE_4X4) { "use AstcStyleCodec for ASTC_STYLE_4X4" }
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
                        BlockFormat.BC1 -> decodeColorBlock(block, 0)
                        BlockFormat.BC3 -> {
                            val alpha = decodeAlphaBlock(block, 0)
                            val color = decodeColorBlock(block, 8)
                            for (i in 0 until 16) color[i * 4 + 3] = alpha[i].toByte()
                            color
                        }
                        BlockFormat.BC4 -> {
                            val red = decodeAlphaBlock(block, 0)
                            val px = ByteArray(64)
                            for (i in 0 until 16) {
                                px[i * 4] = red[i].toByte()
                                px[i * 4 + 3] = 0xFF.toByte()
                            }
                            px
                        }
                        BlockFormat.BC5 -> {
                            val red = decodeAlphaBlock(block, 0)
                            val green = decodeAlphaBlock(block, 8)
                            val px = ByteArray(64)
                            for (i in 0 until 16) {
                                px[i * 4] = red[i].toByte()
                                px[i * 4 + 1] = green[i].toByte()
                                px[i * 4 + 3] = 0xFF.toByte()
                            }
                            px
                        }
                        BlockFormat.ASTC_STYLE_4X4 -> error("unreachable")
                    }
                blitBlock(out, compressed.width, compressed.height, bx * 4, by * 4, pixels)
            }
        }
        return TextureData(compressed.width, compressed.height, out)
    }

    /** Mean absolute per-channel error between two same-size textures. */
    public fun meanAbsoluteError(
        a: TextureData,
        b: TextureData,
    ): Double {
        require(a.width == b.width && a.height == b.height) { "texture sizes differ" }
        var sum = 0L
        for (i in a.rgba.indices) {
            sum += abs((a.rgba[i].toInt() and 0xFF) - (b.rgba[i].toInt() and 0xFF))
        }
        return sum.toDouble() / a.rgba.size
    }

    internal fun extractBlock(
        texture: TextureData,
        originX: Int,
        originY: Int,
    ): IntArray {
        val pixels = IntArray(64)
        for (y in 0 until 4) {
            for (x in 0 until 4) {
                val sx = min(originX + x, texture.width - 1)
                val sy = min(originY + y, texture.height - 1)
                val src = (sy * texture.width + sx) * 4
                val dst = (y * 4 + x) * 4
                for (c in 0 until 4) pixels[dst + c] = texture.rgba[src + c].toInt() and 0xFF
            }
        }
        return pixels
    }

    internal fun blitBlock(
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
                val src = (y * 4 + x) * 4
                val dst = (dy * width + dx) * 4
                for (c in 0 until 4) out[dst + c] = pixels[src + c]
            }
        }
    }

    private fun rgb565(
        r: Int,
        g: Int,
        b: Int,
    ): Int = ((r shr 3) shl 11) or ((g shr 2) shl 5) or (b shr 3)

    private fun expand565(value: Int): IntArray {
        val r5 = (value shr 11) and 0x1F
        val g6 = (value shr 5) and 0x3F
        val b5 = value and 0x1F
        return intArrayOf((r5 shl 3) or (r5 shr 2), (g6 shl 2) or (g6 shr 4), (b5 shl 3) or (b5 shr 2))
    }

    private fun encodeColorBlock(
        pixels: IntArray,
        allowAlpha: Boolean,
    ): ByteArray {
        var minR = 255
        var minG = 255
        var minB = 255
        var maxR = 0
        var maxG = 0
        var maxB = 0
        var anyTransparent = false
        for (i in 0 until 16) {
            if (allowAlpha && pixels[i * 4 + 3] < 128) {
                anyTransparent = true
                continue
            }
            minR = min(minR, pixels[i * 4])
            minG = min(minG, pixels[i * 4 + 1])
            minB = min(minB, pixels[i * 4 + 2])
            maxR = max(maxR, pixels[i * 4])
            maxG = max(maxG, pixels[i * 4 + 1])
            maxB = max(maxB, pixels[i * 4 + 2])
        }
        if (maxR < minR) {
            minR = 0
            minG = 0
            minB = 0
            maxR = 0
            maxG = 0
            maxB = 0
        }

        // Inset the bounding box slightly, as classic DXT encoders do.
        fun insetMin(
            v: Int,
            hi: Int,
        ): Int = min(255, v + (hi - v) / 16)

        fun insetMax(
            v: Int,
            lo: Int,
        ): Int = max(0, v - (v - lo) / 16)
        var c0 = rgb565(insetMax(maxR, minR), insetMax(maxG, minG), insetMax(maxB, minB))
        var c1 = rgb565(insetMin(minR, maxR), insetMin(minG, maxG), insetMin(minB, maxB))
        if (anyTransparent) {
            if (c0 > c1) {
                val tmp = c0
                c0 = c1
                c1 = tmp
            }
        } else if (c0 < c1) {
            val tmp = c0
            c0 = c1
            c1 = tmp
        }
        val palette = colorPalette(c0, c1)
        var indices = 0
        for (i in 0 until 16) {
            val index =
                if (allowAlpha && anyTransparent && pixels[i * 4 + 3] < 128) {
                    3
                } else {
                    nearestColor(palette, pixels[i * 4], pixels[i * 4 + 1], pixels[i * 4 + 2], if (anyTransparent) 3 else 4)
                }
            indices = indices or (index shl (i * 2))
        }
        val out = ByteArray(8)
        out[0] = (c0 and 0xFF).toByte()
        out[1] = (c0 shr 8).toByte()
        out[2] = (c1 and 0xFF).toByte()
        out[3] = (c1 shr 8).toByte()
        for (i in 0 until 4) out[4 + i] = (indices shr (i * 8)).toByte()
        return out
    }

    private fun colorPalette(
        c0: Int,
        c1: Int,
    ): Array<IntArray> {
        val a = expand565(c0)
        val b = expand565(c1)
        return if (c0 > c1) {
            arrayOf(
                a,
                b,
                intArrayOf((2 * a[0] + b[0]) / 3, (2 * a[1] + b[1]) / 3, (2 * a[2] + b[2]) / 3),
                intArrayOf((a[0] + 2 * b[0]) / 3, (a[1] + 2 * b[1]) / 3, (a[2] + 2 * b[2]) / 3),
            )
        } else {
            arrayOf(
                a,
                b,
                intArrayOf((a[0] + b[0]) / 2, (a[1] + b[1]) / 2, (a[2] + b[2]) / 2),
                intArrayOf(0, 0, 0),
            )
        }
    }

    private fun nearestColor(
        palette: Array<IntArray>,
        r: Int,
        g: Int,
        b: Int,
        count: Int,
    ): Int {
        var best = 0
        var bestDist = Int.MAX_VALUE
        for (i in 0 until count) {
            val dr = r - palette[i][0]
            val dg = g - palette[i][1]
            val db = b - palette[i][2]
            val dist = dr * dr + dg * dg + db * db
            if (dist < bestDist) {
                bestDist = dist
                best = i
            }
        }
        return best
    }

    private fun decodeColorBlock(
        block: ByteArray,
        offset: Int,
    ): ByteArray {
        val c0 = (block[offset].toInt() and 0xFF) or ((block[offset + 1].toInt() and 0xFF) shl 8)
        val c1 = (block[offset + 2].toInt() and 0xFF) or ((block[offset + 3].toInt() and 0xFF) shl 8)
        var indices = 0
        for (i in 0 until 4) indices = indices or ((block[offset + 4 + i].toInt() and 0xFF) shl (i * 8))
        val palette = colorPalette(c0, c1)
        val out = ByteArray(64)
        for (i in 0 until 16) {
            val index = (indices shr (i * 2)) and 0x3
            val transparent = c0 <= c1 && index == 3
            out[i * 4] = palette[index][0].toByte()
            out[i * 4 + 1] = palette[index][1].toByte()
            out[i * 4 + 2] = palette[index][2].toByte()
            out[i * 4 + 3] = if (transparent) 0 else 0xFF.toByte()
        }
        return out
    }

    private fun encodeAlphaBlock(
        pixels: IntArray,
        channel: Int,
    ): ByteArray {
        var lo = 255
        var hi = 0
        for (i in 0 until 16) {
            val v = pixels[i * 4 + channel]
            lo = min(lo, v)
            hi = max(hi, v)
        }
        val palette = alphaPalette(hi, lo)
        var indices = 0L
        for (i in 0 until 16) {
            val v = pixels[i * 4 + channel]
            var best = 0
            var bestDist = Int.MAX_VALUE
            for (p in 0 until 8) {
                val dist = abs(v - palette[p])
                if (dist < bestDist) {
                    bestDist = dist
                    best = p
                }
            }
            indices = indices or (best.toLong() shl (i * 3))
        }
        val out = ByteArray(8)
        out[0] = hi.toByte()
        out[1] = lo.toByte()
        for (i in 0 until 6) out[2 + i] = (indices shr (i * 8)).toByte()
        return out
    }

    private fun alphaPalette(
        a0: Int,
        a1: Int,
    ): IntArray =
        if (a0 > a1) {
            intArrayOf(
                a0,
                a1,
                (6 * a0 + a1) / 7,
                (5 * a0 + 2 * a1) / 7,
                (4 * a0 + 3 * a1) / 7,
                (3 * a0 + 4 * a1) / 7,
                (2 * a0 + 5 * a1) / 7,
                (a0 + 6 * a1) / 7,
            )
        } else {
            intArrayOf(
                a0,
                a1,
                (4 * a0 + a1) / 5,
                (3 * a0 + 2 * a1) / 5,
                (2 * a0 + 3 * a1) / 5,
                (a0 + 4 * a1) / 5,
                0,
                255,
            )
        }

    private fun decodeAlphaBlock(
        block: ByteArray,
        offset: Int,
    ): IntArray {
        val a0 = block[offset].toInt() and 0xFF
        val a1 = block[offset + 1].toInt() and 0xFF
        var indices = 0L
        for (i in 0 until 6) indices = indices or ((block[offset + 2 + i].toLong() and 0xFF) shl (i * 8))
        val palette = alphaPalette(a0, a1)
        return IntArray(16) { i -> palette[((indices shr (i * 3)) and 0x7).toInt()] }
    }
}

/**
 * ASTC-shaped block codec: 4x4 texels in 16 bytes, two RGBA endpoints
 * (8-bit channels) plus 4-bit per-texel weights — the same budget and
 * interpolation model as ASTC, but NOT bit-compatible with the Khronos
 * ASTC specification (no integer-sequence encoding, partitions or HDR
 * modes). It exists so the pipeline can budget/measure ASTC-class
 * compression today; a spec encoder is future work, declared as such.
 */
public object AstcStyleCodec {
    public fun encode(texture: TextureData): CompressedTexture {
        val blocksX = (texture.width + 3) / 4
        val blocksY = (texture.height + 3) / 4
        val out = ByteArray(blocksX * blocksY * 16)
        var offset = 0
        for (by in 0 until blocksY) {
            for (bx in 0 until blocksX) {
                val pixels = BcCodec.extractBlock(texture, bx * 4, by * 4)
                // Endpoints: min/max luminance texels (simple, deterministic).
                var loIndex = 0
                var hiIndex = 0
                var loLum = Int.MAX_VALUE
                var hiLum = Int.MIN_VALUE
                for (i in 0 until 16) {
                    val lum = pixels[i * 4] * 3 + pixels[i * 4 + 1] * 6 + pixels[i * 4 + 2]
                    if (lum < loLum) {
                        loLum = lum
                        loIndex = i
                    }
                    if (lum > hiLum) {
                        hiLum = lum
                        hiIndex = i
                    }
                }
                val lo = IntArray(4) { pixels[loIndex * 4 + it] }
                val hi = IntArray(4) { pixels[hiIndex * 4 + it] }
                for (c in 0 until 4) {
                    out[offset + c] = lo[c].toByte()
                    out[offset + 4 + c] = hi[c].toByte()
                }
                // Project each texel onto the endpoint segment, quantise 0..15.
                val dir = DoubleArray(4) { (hi[it] - lo[it]).toDouble() }
                val dirLenSq = dir.sumOf { it * it }
                for (i in 0 until 16) {
                    val t =
                        if (dirLenSq < 1e-9) {
                            0.0
                        } else {
                            var dot = 0.0
                            for (c in 0 until 4) dot += (pixels[i * 4 + c] - lo[c]) * dir[c]
                            (dot / dirLenSq).coerceIn(0.0, 1.0)
                        }
                    val weight = (t * 15.0 + 0.5).toInt().coerceIn(0, 15)
                    val byteIndex = offset + 8 + i / 2
                    out[byteIndex] =
                        if (i % 2 == 0) {
                            (out[byteIndex].toInt() or weight).toByte()
                        } else {
                            (out[byteIndex].toInt() or (weight shl 4)).toByte()
                        }
                }
                offset += 16
            }
        }
        return CompressedTexture(BlockFormat.ASTC_STYLE_4X4, texture.width, texture.height, out)
    }

    public fun decode(compressed: CompressedTexture): TextureData {
        require(compressed.format == BlockFormat.ASTC_STYLE_4X4) { "expected ASTC_STYLE_4X4" }
        val out = ByteArray(compressed.width * compressed.height * 4)
        val blocksX = (compressed.width + 3) / 4
        val blocksY = (compressed.height + 3) / 4
        var offset = 0
        for (by in 0 until blocksY) {
            for (bx in 0 until blocksX) {
                val pixels = ByteArray(64)
                for (i in 0 until 16) {
                    val packed = compressed.data[offset + 8 + i / 2].toInt() and 0xFF
                    val weight = if (i % 2 == 0) packed and 0xF else packed shr 4
                    val t = weight / 15f
                    for (c in 0 until 4) {
                        val lo = compressed.data[offset + c].toInt() and 0xFF
                        val hi = compressed.data[offset + 4 + c].toInt() and 0xFF
                        pixels[i * 4 + c] = (lo + (hi - lo) * t + 0.5f).toInt().coerceIn(0, 255).toByte()
                    }
                }
                BcCodec.blitBlock(out, compressed.width, compressed.height, bx * 4, by * 4, pixels)
                offset += 16
            }
        }
        return TextureData(compressed.width, compressed.height, out)
    }
}

// ------------------------------------------------------------- cook graph

public data class CookNode(
    public val id: String,
    public val dependencies: List<String> = emptyList(),
    public val recipeVersion: Int = 1,
) {
    init {
        require(id.isNotBlank()) { "cook node id must not be blank" }
    }
}

public data class CookCacheEntry(
    public val nodeId: String,
    public val inputHash: String,
    public val outputHash: String,
    public val outputSize: Int,
)

public data class CookReport(
    public val cooked: List<String>,
    public val skippedClean: List<String>,
    public val levels: List<List<String>>,
    public val totalOutputBytes: Long,
)

/**
 * Incremental cook pipeline: a DAG of assets, each cooked from its own
 * source bytes plus dependency outputs. A node is dirty when its combined
 * input hash (source + recipe version + dependency output hashes) differs
 * from the cache, so editing a leaf recooks exactly its dependents.
 * Execution is level-by-level (parallel-ready) and deterministic.
 */
public class CookPipeline {
    private val nodes: LinkedHashMap<String, CookNode> = LinkedHashMap()
    private val cache: LinkedHashMap<String, CookCacheEntry> = LinkedHashMap()
    private val outputs: HashMap<String, ByteArray> = HashMap()

    public fun addNode(node: CookNode): CookNode {
        require(node.id !in nodes) { "duplicate cook node: ${node.id}" }
        nodes[node.id] = node
        return node
    }

    public fun node(id: String): CookNode? = nodes[id]

    public fun nodeIds(): List<String> = nodes.keys.toList()

    public fun cacheEntry(id: String): CookCacheEntry? = cache[id]

    public fun output(id: String): ByteArray? = outputs[id]?.copyOf()

    /** Direct dependents of [id] (reverse edges). */
    public fun dependentsOf(id: String): List<String> =
        nodes.values
            .filter { id in it.dependencies }
            .map { it.id }
            .sorted()

    /** All transitive dependents, i.e. what an edit to [id] invalidates. */
    public fun transitiveDependents(id: String): Set<String> {
        val out = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(id)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            for (dependent in dependentsOf(current)) {
                if (out.add(dependent)) queue.add(dependent)
            }
        }
        return out
    }

    /** Topological levels; throws on cycles or missing dependencies. */
    public fun levels(): List<List<String>> {
        for (node in nodes.values) {
            for (dep in node.dependencies) {
                require(dep in nodes) { "cook node '${node.id}' depends on missing '$dep'" }
            }
        }
        val remaining = nodes.keys.toMutableSet()
        val done = HashSet<String>()
        val levels = mutableListOf<List<String>>()
        while (remaining.isNotEmpty()) {
            val level = remaining.filter { id -> nodes[id]!!.dependencies.all { it in done } }.sorted()
            require(level.isNotEmpty()) { "cook graph has a cycle involving $remaining" }
            levels.add(level)
            done.addAll(level)
            remaining.removeAll(level.toSet())
        }
        return levels
    }

    /**
     * Cooks everything dirty. [source] supplies raw input bytes per node;
     * [cook] transforms (node, source, dependency outputs) into output
     * bytes. Clean nodes reuse cached outputs and are not re-cooked.
     */
    public fun cook(
        source: (String) -> ByteArray,
        cook: (CookNode, ByteArray, Map<String, ByteArray>) -> ByteArray,
    ): CookReport {
        val levels = levels()
        val cooked = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        var totalBytes = 0L
        for (level in levels) {
            for (id in level) {
                val node = nodes[id]!!
                val sourceBytes = source(id)
                val depOutputs =
                    node.dependencies.associateWith { dep ->
                        outputs[dep] ?: throw IllegalStateException("dependency $dep of $id has no output")
                    }
                val inputHash = hashInputs(node, sourceBytes, depOutputs)
                val cached = cache[id]
                if (cached != null && cached.inputHash == inputHash && outputs.containsKey(id)) {
                    skipped.add(id)
                    totalBytes += cached.outputSize
                    continue
                }
                val output = cook(node, sourceBytes, depOutputs)
                outputs[id] = output
                cache[id] = CookCacheEntry(id, inputHash, sha256Hex(output), output.size)
                cooked.add(id)
                totalBytes += output.size
            }
        }
        return CookReport(cooked, skipped, levels, totalBytes)
    }

    /** Nodes that would cook given current [source], without cooking. */
    public fun dirtyNodes(source: (String) -> ByteArray): List<String> {
        val dirty = LinkedHashSet<String>()
        for (level in levels()) {
            for (id in level) {
                val node = nodes[id]!!
                val depDirty = node.dependencies.any { it in dirty }
                val cached = cache[id]
                val depOutputs = node.dependencies.associateWith { outputs[it] ?: ByteArray(0) }
                val inputHash = hashInputs(node, source(id), depOutputs)
                if (depDirty || cached == null || cached.inputHash != inputHash || !outputs.containsKey(id)) {
                    dirty.add(id)
                }
            }
        }
        return dirty.toList()
    }

    public fun invalidate(id: String) {
        cache.remove(id)
        outputs.remove(id)
        for (dependent in transitiveDependents(id)) {
            cache.remove(dependent)
            outputs.remove(dependent)
        }
    }

    public fun clearCache() {
        cache.clear()
        outputs.clear()
    }

    /** Serialises the cache manifest (not outputs) for persistence. */
    public fun exportManifest(): String {
        val sb = StringBuilder()
        sb.appendLine("# ma3d cook manifest v1")
        for (entry in cache.values.sortedBy { it.nodeId }) {
            sb.appendLine("${entry.nodeId}\t${entry.inputHash}\t${entry.outputHash}\t${entry.outputSize}")
        }
        return sb.toString()
    }

    /**
     * Restores manifest entries. Outputs are not restored, so nodes still
     * cook once to repopulate them, but unchanged hashes are detectable
     * via [CookCacheEntry.inputHash] comparison by callers with a store.
     */
    public fun importManifest(text: String): Int {
        var count = 0
        for (line in text.lines()) {
            if (line.isBlank() || line.startsWith("#")) continue
            val parts = line.split("\t")
            require(parts.size == 4) { "malformed cook manifest line: $line" }
            cache[parts[0]] = CookCacheEntry(parts[0], parts[1], parts[2], parts[3].toInt())
            count++
        }
        return count
    }

    private fun hashInputs(
        node: CookNode,
        sourceBytes: ByteArray,
        depOutputs: Map<String, ByteArray>,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(node.id.toByteArray(Charsets.UTF_8))
        digest.update(node.recipeVersion.toString().toByteArray(Charsets.UTF_8))
        digest.update(sourceBytes)
        for (dep in node.dependencies.sorted()) {
            digest.update(dep.toByteArray(Charsets.UTF_8))
            digest.update(sha256Hex(depOutputs[dep] ?: ByteArray(0)).toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    public companion object {
        public fun sha256Hex(data: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }

        /** Simple deterministic "cook" transform used by samples/tests: header + payload. */
        public fun stampOutput(
            node: CookNode,
            sourceBytes: ByteArray,
            depOutputs: Map<String, ByteArray>,
        ): ByteArray {
            val depDigest =
                depOutputs
                    .toSortedMap()
                    .entries
                    .joinToString(",") { (dep, bytes) -> "$dep=${sha256Hex(bytes).take(8)}" }
            val header =
                "COOKED:${node.id}:v${node.recipeVersion}:$depDigest:"
                    .toByteArray(Charsets.UTF_8)
            return header + sourceBytes
        }

        public fun compressionRatio(
            originalBytes: Int,
            compressedBytes: Int,
        ): Double {
            require(originalBytes > 0 && compressedBytes > 0) { "sizes must be positive" }
            return originalBytes.toDouble() / compressedBytes
        }

        public fun psnrDb(
            a: TextureData,
            b: TextureData,
        ): Double {
            require(a.width == b.width && a.height == b.height) { "texture sizes differ" }
            var sumSquares = 0.0
            for (i in a.rgba.indices) {
                val diff = (a.rgba[i].toInt() and 0xFF) - (b.rgba[i].toInt() and 0xFF)
                sumSquares += diff.toDouble() * diff
            }
            val mse = sumSquares / a.rgba.size
            if (mse <= 0.0) return Double.POSITIVE_INFINITY
            return 10.0 * kotlin.math.log10(255.0 * 255.0 / mse)
        }

        public fun estimateMipChainBytes(
            width: Int,
            height: Int,
            format: BlockFormat,
        ): Long {
            var total = 0L
            var w = width
            var h = height
            while (true) {
                val blocksX = max(1, (w + format.blockWidth - 1) / format.blockWidth)
                val blocksY = max(1, (h + format.blockHeight - 1) / format.blockHeight)
                total += blocksX.toLong() * blocksY * format.blockBytes
                if (w == 1 && h == 1) break
                w = max(1, w / 2)
                h = max(1, h / 2)
            }
            return total
        }

        public fun blockCount(
            width: Int,
            height: Int,
            format: BlockFormat,
        ): Int {
            val blocksX = (width + format.blockWidth - 1) / format.blockWidth
            val blocksY = (height + format.blockHeight - 1) / format.blockHeight
            return blocksX * blocksY
        }
    }
}

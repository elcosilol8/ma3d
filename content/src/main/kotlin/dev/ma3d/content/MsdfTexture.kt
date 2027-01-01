package dev.ma3d.content

import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Multi-channel signed distance field (MSDF) font cooking plus the texture
 * processing the cooker needs around it: gamma-correct mip generation,
 * normal-map derivation/renormalization, alpha dilation (bleed padding so
 * mip sampling never pulls transparent black into edges), premultiplication,
 * sRGB/linear conversion and a skyline atlas packer.
 *
 * MSDF generation follows the standard approach: glyph contours are
 * flattened, edges are colored so corners stay sharp (each smooth run gets
 * one channel combination), and every texel stores the signed distance to
 * the closest edge of each color in R/G/B. The shader reconstructs coverage
 * with `median(r, g, b)`.
 */
public enum class MsdfEdgeColor(
    public val red: Boolean,
    public val green: Boolean,
    public val blue: Boolean,
) {
    CYAN(false, true, true),
    MAGENTA(true, false, true),
    YELLOW(true, true, false),
    WHITE(true, true, true),
}

public class MsdfSegment(
    public val start: Vec2,
    public val end: Vec2,
    public val color: MsdfEdgeColor,
) {
    public fun closestPoint(point: Vec2): Vec2 {
        val edgeX = end.x - start.x
        val edgeY = end.y - start.y
        val lengthSquared = edgeX * edgeX + edgeY * edgeY
        if (lengthSquared <= 0f) return start
        val t =
            (((point.x - start.x) * edgeX + (point.y - start.y) * edgeY) / lengthSquared)
                .coerceIn(0f, 1f)
        return Vec2(start.x + edgeX * t, start.y + edgeY * t)
    }

    public fun distanceTo(point: Vec2): Float {
        val closest = closestPoint(point)
        val dx = point.x - closest.x
        val dy = point.y - closest.y
        return sqrt(dx * dx + dy * dy)
    }

    /** Sign from the edge direction: left of the edge is inside (CCW glyph). */
    public fun signedDistanceTo(point: Vec2): Float {
        val closest = closestPoint(point)
        val edgeX = end.x - start.x
        val edgeY = end.y - start.y
        val cross = edgeX * (point.y - closest.y) - edgeY * (point.x - closest.x)
        val distance = distanceTo(point)
        return if (cross >= 0f) distance else -distance
    }
}

public class MsdfGlyph(
    public val codePoint: Int,
    public val width: Int,
    public val height: Int,
    public val rgba: ByteArray,
    public val advanceWidth: Float,
    public val bearingX: Float,
    public val bearingY: Float,
    public val planeBounds: FloatArray,
) {
    public fun toTextureData(): TextureData = TextureData(width, height, rgba.copyOf())
}

public object MsdfGenerator {
    /**
     * Colors contour edges: a new color starts at every corner sharper than
     * [cornerThresholdDegrees], cycling cyan -> magenta -> yellow so adjacent
     * runs always differ in at least one channel.
     */
    public fun colorEdges(
        contours: List<List<Vec2>>,
        cornerThresholdDegrees: Float = 30f,
    ): List<MsdfSegment> {
        val cycle = listOf(MsdfEdgeColor.CYAN, MsdfEdgeColor.MAGENTA, MsdfEdgeColor.YELLOW)
        val segments = mutableListOf<MsdfSegment>()
        val threshold = cornerThresholdDegrees * kotlin.math.PI.toFloat() / 180f
        for (contour in contours) {
            if (contour.size < 2) continue
            val segmentsBefore = segments.size
            var colorIndex = 0
            // Find a starting corner so coloring is stable around the loop.
            var startIndex = 0
            for (i in contour.indices) {
                if (isCorner(contour, i, threshold)) {
                    startIndex = i
                    break
                }
            }
            var currentColor = cycle[colorIndex]
            for (step in contour.indices) {
                val i = (startIndex + step) % contour.size
                val next = (i + 1) % contour.size
                if (step > 0 && isCorner(contour, i, threshold)) {
                    colorIndex = (colorIndex + 1) % cycle.size
                    currentColor = cycle[colorIndex]
                }
                if (contour[i] != contour[next]) {
                    segments.add(MsdfSegment(contour[i], contour[next], currentColor))
                }
            }
            // If the loop ended on the starting color adjacent to itself at a
            // corner, recolor the final run white (all channels) — the
            // standard fix so the corner does not round off.
            val contourSegments = segments.subList(segmentsBefore, segments.size)
            if (contourSegments.size > 1 &&
                contourSegments.first().color == contourSegments.last().color &&
                isCorner(contour, startIndex, threshold)
            ) {
                val last = segments[segments.size - 1]
                segments[segments.size - 1] = MsdfSegment(last.start, last.end, MsdfEdgeColor.WHITE)
            }
        }
        return segments
    }

    private fun isCorner(
        contour: List<Vec2>,
        index: Int,
        thresholdRadians: Float,
    ): Boolean {
        val size = contour.size
        val previous = contour[(index - 1 + size) % size]
        val current = contour[index]
        val next = contour[(index + 1) % size]
        val inX = current.x - previous.x
        val inY = current.y - previous.y
        val outX = next.x - current.x
        val outY = next.y - current.y
        val inLength = sqrt(inX * inX + inY * inY)
        val outLength = sqrt(outX * outX + outY * outY)
        if (inLength <= 0f || outLength <= 0f) return false
        val dot = ((inX * outX + inY * outY) / (inLength * outLength)).coerceIn(-1f, 1f)
        return acos(dot) > thresholdRadians
    }

    /**
     * Renders one glyph outline to an MSDF bitmap. [pixelRange] is the
     * distance range in texels mapped to [0,1]; [scale] converts font units
     * to texels. The glyph is padded by [pixelRange] on every side.
     */
    public fun renderGlyph(
        outline: GlyphOutline,
        codePoint: Int,
        scale: Float,
        pixelRange: Float = 4f,
    ): MsdfGlyph {
        require(scale > 0f) { "scale must be positive" }
        require(pixelRange > 0f) { "pixelRange must be positive" }
        val contours = outline.flatten(segmentsPerCurve = 16)
        val advance = outline.advanceWidth * scale
        if (contours.all { it.isEmpty() }) {
            val size = max(1, (pixelRange * 2).roundToInt())
            return MsdfGlyph(
                codePoint = codePoint,
                width = size,
                height = size,
                rgba = ByteArray(size * size * 4),
                advanceWidth = advance,
                bearingX = 0f,
                bearingY = 0f,
                planeBounds = floatArrayOf(0f, 0f, 0f, 0f),
            )
        }
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (contour in contours) {
            for (point in contour) {
                minX = min(minX, point.x)
                minY = min(minY, point.y)
                maxX = max(maxX, point.x)
                maxY = max(maxY, point.y)
            }
        }
        val padding = pixelRange / scale
        val planeLeft = minX - padding
        val planeBottom = minY - padding
        val planeRight = maxX + padding
        val planeTop = maxY + padding
        val width = max(1, ceil((planeRight - planeLeft) * scale).toInt())
        val height = max(1, ceil((planeTop - planeBottom) * scale).toInt())
        val segments = colorEdges(contours)
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            // Bitmap row 0 is the top; glyph space Y grows upward.
            val glyphY = planeTop - (y + 0.5f) / scale
            for (x in 0 until width) {
                val glyphX = planeLeft + (x + 0.5f) / scale
                val point = Vec2(glyphX, glyphY)
                var red = Float.POSITIVE_INFINITY
                var green = Float.POSITIVE_INFINITY
                var blue = Float.POSITIVE_INFINITY
                for (segment in segments) {
                    val distance = segment.signedDistanceTo(point) * scale
                    if (segment.color.red && abs(distance) < abs(red)) red = distance
                    if (segment.color.green && abs(distance) < abs(green)) green = distance
                    if (segment.color.blue && abs(distance) < abs(blue)) blue = distance
                }
                val offset = (y * width + x) * 4
                rgba[offset] = encodeDistance(red, pixelRange)
                rgba[offset + 1] = encodeDistance(green, pixelRange)
                rgba[offset + 2] = encodeDistance(blue, pixelRange)
                rgba[offset + 3] = 0xFF.toByte()
            }
        }
        return MsdfGlyph(
            codePoint = codePoint,
            width = width,
            height = height,
            rgba = rgba,
            advanceWidth = advance,
            bearingX = planeLeft * scale,
            bearingY = planeTop * scale,
            planeBounds = floatArrayOf(planeLeft, planeBottom, planeRight, planeTop),
        )
    }

    private fun encodeDistance(
        distanceTexels: Float,
        pixelRange: Float,
    ): Byte {
        if (!distanceTexels.isFinite()) return 0
        val normalized = (distanceTexels / pixelRange + 0.5f).coerceIn(0f, 1f)
        return (normalized * 255f).roundToInt().toByte()
    }

    /** Coverage reconstruction exactly as the runtime shader does it. */
    public fun coverageAt(
        glyph: MsdfGlyph,
        x: Int,
        y: Int,
    ): Float {
        val offset = (y * glyph.width + x) * 4
        val red = (glyph.rgba[offset].toInt() and 0xFF) / 255f
        val green = (glyph.rgba[offset + 1].toInt() and 0xFF) / 255f
        val blue = (glyph.rgba[offset + 2].toInt() and 0xFF) / 255f
        return median(red, green, blue)
    }

    public fun median(
        a: Float,
        b: Float,
        c: Float,
    ): Float = max(min(a, b), min(max(a, b), c))
}

/** Shelf-packed MSDF atlas with per-glyph UVs and metrics for the runtime. */
public class MsdfAtlas(
    public val texture: TextureData,
    public val placements: Map<Int, AtlasPlacement>,
    public val glyphs: Map<Int, MsdfGlyph>,
    public val pixelRange: Float,
    public val fontSize: Float,
) {
    public fun metricsJson(): String {
        val out = StringBuilder()
        out
            .append("{\"atlas\":{\"width\":")
            .append(texture.width)
            .append(",\"height\":")
            .append(texture.height)
            .append(",\"pixelRange\":")
            .append(pixelRange)
            .append(",\"fontSize\":")
            .append(fontSize)
            .append("},\"glyphs\":[")
        var first = true
        for ((codePoint, glyph) in glyphs.toSortedMap()) {
            val placement = placements[codePoint] ?: continue
            if (!first) out.append(',')
            first = false
            out
                .append("{\"unicode\":")
                .append(codePoint)
                .append(",\"advance\":")
                .append(glyph.advanceWidth)
                .append(",\"planeBounds\":[")
                .append(glyph.planeBounds.joinToString(","))
                .append("],\"atlasBounds\":[")
                .append(placement.x)
                .append(',')
                .append(placement.y)
                .append(',')
                .append(placement.x + placement.width)
                .append(',')
                .append(placement.y + placement.height)
                .append("]}")
        }
        out.append("]}")
        return out.toString()
    }
}

public object MsdfAtlasBuilder {
    public fun build(
        font: TrueTypeFont,
        codePoints: List<Int>,
        fontSize: Float = 48f,
        pixelRange: Float = 4f,
        atlasWidth: Int = 1024,
        padding: Int = 2,
    ): MsdfAtlas {
        require(fontSize > 0f) { "fontSize must be positive" }
        val scale = fontSize / font.unitsPerEm
        val glyphs = LinkedHashMap<Int, MsdfGlyph>()
        for (codePoint in codePoints.distinct()) {
            glyphs[codePoint] = MsdfGenerator.renderGlyph(font.outlineForCodePoint(codePoint), codePoint, scale, pixelRange)
        }
        val rects =
            glyphs.map { (codePoint, glyph) ->
                AtlasRect(codePoint.toString(), glyph.width + padding * 2, glyph.height + padding * 2)
            }
        val packed = SkylinePacker(atlasWidth, padding = 0).pack(rects)
        val atlasHeight = max(1, packed.placements.maxOfOrNull { it.y + it.height } ?: 1)
        val rgba = ByteArray(atlasWidth * atlasHeight * 4)
        val placements = mutableMapOf<Int, AtlasPlacement>()
        for ((codePoint, glyph) in glyphs) {
            val placement =
                packed.placement(codePoint.toString())
                    ?: throw ImportException("MSDF atlas packing failed for U+$codePoint")
            val inner =
                AtlasPlacement(
                    name = placement.name,
                    page = 0,
                    x = placement.x + padding,
                    y = placement.y + padding,
                    width = glyph.width,
                    height = glyph.height,
                    rotated = false,
                )
            placements[codePoint] = inner
            for (y in 0 until glyph.height) {
                val sourceOffset = y * glyph.width * 4
                val targetOffset = ((inner.y + y) * atlasWidth + inner.x) * 4
                glyph.rgba.copyInto(rgba, targetOffset, sourceOffset, sourceOffset + glyph.width * 4)
            }
        }
        return MsdfAtlas(
            texture = TextureData(atlasWidth, atlasHeight, rgba),
            placements = placements,
            glyphs = glyphs,
            pixelRange = pixelRange,
            fontSize = fontSize,
        )
    }
}

/** Texture cooking operations that operate on decoded RGBA8. */
public object TextureCookOps {
    public fun srgbToLinear(value: Float): Float = if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)

    public fun linearToSrgb(value: Float): Float = if (value <= 0.0031308f) value * 12.92f else 1.055f * value.pow(1f / 2.4f) - 0.055f

    /**
     * Mip chain filtered in linear space. Filtering sRGB bytes directly
     * darkens mips (the classic bug); alpha stays linear as stored.
     */
    public fun gammaMipChain(
        texture: TextureData,
        srgb: Boolean = true,
    ): List<TextureData> {
        val chain = mutableListOf(texture)
        var current = texture
        while (current.width > 1 || current.height > 1) {
            current = downsampleGamma(current, srgb)
            chain.add(current)
        }
        return chain
    }

    public fun downsampleGamma(
        texture: TextureData,
        srgb: Boolean = true,
    ): TextureData {
        val newWidth = max(1, texture.width / 2)
        val newHeight = max(1, texture.height / 2)
        val out = ByteArray(newWidth * newHeight * 4)
        for (y in 0 until newHeight) {
            for (x in 0 until newWidth) {
                downsampleBlock(texture, x, y, srgb, out, (y * newWidth + x) * 4)
            }
        }
        return TextureData(newWidth, newHeight, out)
    }

    /** Averages the 2x2 block at ([x], [y]) in linear space into [out]. */
    private fun downsampleBlock(
        texture: TextureData,
        x: Int,
        y: Int,
        srgb: Boolean,
        out: ByteArray,
        target: Int,
    ) {
        val sums = DoubleArray(4)
        var samples = 0
        for (dy in 0..1) {
            for (dx in 0..1) {
                val sourceX = min(texture.width - 1, x * 2 + dx)
                val sourceY = min(texture.height - 1, y * 2 + dy)
                val offset = (sourceY * texture.width + sourceX) * 4
                for (channel in 0 until 3) {
                    val byte = (texture.rgba[offset + channel].toInt() and 0xFF) / 255f
                    sums[channel] += if (srgb) srgbToLinear(byte) else byte
                }
                sums[3] += (texture.rgba[offset + 3].toInt() and 0xFF) / 255f
                samples++
            }
        }
        for (channel in 0 until 3) {
            val average = (sums[channel] / samples).toFloat()
            val encoded = if (srgb) linearToSrgb(average) else average
            out[target + channel] = (encoded.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
        }
        out[target + 3] = ((sums[3] / samples).coerceIn(0.0, 1.0) * 255.0).roundToInt().toByte()
    }

    public fun premultiply(texture: TextureData): TextureData {
        val out = ByteArray(texture.rgba.size)
        for (i in 0 until texture.width * texture.height) {
            val alpha = (texture.rgba[i * 4 + 3].toInt() and 0xFF) / 255f
            for (channel in 0 until 3) {
                val value = (texture.rgba[i * 4 + channel].toInt() and 0xFF) * alpha
                out[i * 4 + channel] = value.roundToInt().coerceIn(0, 255).toByte()
            }
            out[i * 4 + 3] = texture.rgba[i * 4 + 3]
        }
        return TextureData(texture.width, texture.height, out)
    }

    public fun unpremultiply(texture: TextureData): TextureData {
        val out = ByteArray(texture.rgba.size)
        for (i in 0 until texture.width * texture.height) {
            val alpha = (texture.rgba[i * 4 + 3].toInt() and 0xFF) / 255f
            for (channel in 0 until 3) {
                val value = texture.rgba[i * 4 + channel].toInt() and 0xFF
                out[i * 4 + channel] =
                    if (alpha > 0f) (value / alpha).roundToInt().coerceIn(0, 255).toByte() else 0
            }
            out[i * 4 + 3] = texture.rgba[i * 4 + 3]
        }
        return TextureData(texture.width, texture.height, out)
    }

    /**
     * Dilates opaque colors into transparent texels (alpha unchanged) so
     * bilinear/mip sampling at sprite edges never bleeds transparent black.
     * Iterates until every texel has a color or [maxIterations] is hit.
     */
    public fun dilate(
        texture: TextureData,
        maxIterations: Int = 64,
    ): TextureData {
        val width = texture.width
        val height = texture.height
        val rgba = texture.rgba.copyOf()
        val filled = BooleanArray(width * height) { (rgba[it * 4 + 3].toInt() and 0xFF) > 0 }
        var iteration = 0
        while (iteration < maxIterations && filled.any { !it }) {
            val newlyFilled = mutableListOf<Int>()
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val index = y * width + x
                    if (filled[index]) continue
                    var red = 0
                    var green = 0
                    var blue = 0
                    var neighbours = 0
                    for ((dx, dy) in NEIGHBOURS) {
                        val nx = x + dx
                        val ny = y + dy
                        if (nx !in 0 until width || ny !in 0 until height) continue
                        val neighbour = ny * width + nx
                        if (!filled[neighbour]) continue
                        red += rgba[neighbour * 4].toInt() and 0xFF
                        green += rgba[neighbour * 4 + 1].toInt() and 0xFF
                        blue += rgba[neighbour * 4 + 2].toInt() and 0xFF
                        neighbours++
                    }
                    if (neighbours > 0) {
                        rgba[index * 4] = (red / neighbours).toByte()
                        rgba[index * 4 + 1] = (green / neighbours).toByte()
                        rgba[index * 4 + 2] = (blue / neighbours).toByte()
                        newlyFilled.add(index)
                    }
                }
            }
            if (newlyFilled.isEmpty()) break
            for (index in newlyFilled) filled[index] = true
            iteration++
        }
        return TextureData(width, height, rgba)
    }

    private val NEIGHBOURS: List<Pair<Int, Int>> =
        listOf(-1 to 0, 1 to 0, 0 to -1, 0 to 1, -1 to -1, 1 to -1, -1 to 1, 1 to 1)

    /** Height map (red channel) to tangent-space normal map via Sobel. */
    public fun heightToNormal(
        texture: TextureData,
        strength: Float = 2f,
        wrap: Boolean = true,
        flipGreen: Boolean = false,
    ): TextureData {
        val width = texture.width
        val height = texture.height

        fun heightAt(
            x: Int,
            y: Int,
        ): Float {
            val wrappedX = if (wrap) ((x % width) + width) % width else x.coerceIn(0, width - 1)
            val wrappedY = if (wrap) ((y % height) + height) % height else y.coerceIn(0, height - 1)
            return (texture.rgba[(wrappedY * width + wrappedX) * 4].toInt() and 0xFF) / 255f
        }
        val out = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val dx =
                    (heightAt(x + 1, y - 1) + 2f * heightAt(x + 1, y) + heightAt(x + 1, y + 1)) -
                        (heightAt(x - 1, y - 1) + 2f * heightAt(x - 1, y) + heightAt(x - 1, y + 1))
                var dy =
                    (heightAt(x - 1, y + 1) + 2f * heightAt(x, y + 1) + heightAt(x + 1, y + 1)) -
                        (heightAt(x - 1, y - 1) + 2f * heightAt(x, y - 1) + heightAt(x + 1, y - 1))
                if (flipGreen) dy = -dy
                var normalX = -dx * strength
                var normalY = dy * strength
                var normalZ = 1f
                val length = sqrt(normalX * normalX + normalY * normalY + normalZ * normalZ)
                normalX /= length
                normalY /= length
                normalZ /= length
                val offset = (y * width + x) * 4
                out[offset] = ((normalX * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255).toByte()
                out[offset + 1] = ((normalY * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255).toByte()
                out[offset + 2] = ((normalZ * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255).toByte()
                out[offset + 3] = 0xFF.toByte()
            }
        }
        return TextureData(width, height, out)
    }

    /** Renormalizes a normal map after filtering/resizing damaged lengths. */
    public fun renormalizeNormals(
        texture: TextureData,
        flipGreen: Boolean = false,
    ): TextureData {
        val out = ByteArray(texture.rgba.size)
        for (i in 0 until texture.width * texture.height) {
            var x = (texture.rgba[i * 4].toInt() and 0xFF) / 255f * 2f - 1f
            var y = (texture.rgba[i * 4 + 1].toInt() and 0xFF) / 255f * 2f - 1f
            var z = (texture.rgba[i * 4 + 2].toInt() and 0xFF) / 255f * 2f - 1f
            if (flipGreen) y = -y
            val length = sqrt(x * x + y * y + z * z)
            if (length > 1e-6f) {
                x /= length
                y /= length
                z /= length
            } else {
                x = 0f
                y = 0f
                z = 1f
            }
            out[i * 4] = ((x * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255).toByte()
            out[i * 4 + 1] = ((y * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255).toByte()
            out[i * 4 + 2] = ((z * 0.5f + 0.5f) * 255f).roundToInt().coerceIn(0, 255).toByte()
            out[i * 4 + 3] = texture.rgba[i * 4 + 3]
        }
        return TextureData(texture.width, texture.height, out)
    }

    /** Packs roughness/metalness/AO style masks into one RGB texture. */
    public fun packChannels(
        red: TextureData,
        green: TextureData,
        blue: TextureData,
        alpha: TextureData? = null,
    ): TextureData {
        require(red.width == green.width && red.height == green.height) { "channel sizes must match" }
        require(red.width == blue.width && red.height == blue.height) { "channel sizes must match" }
        if (alpha != null) {
            require(red.width == alpha.width && red.height == alpha.height) { "channel sizes must match" }
        }
        val out = ByteArray(red.width * red.height * 4)
        for (i in 0 until red.width * red.height) {
            out[i * 4] = red.rgba[i * 4]
            out[i * 4 + 1] = green.rgba[i * 4]
            out[i * 4 + 2] = blue.rgba[i * 4]
            out[i * 4 + 3] = alpha?.rgba?.get(i * 4) ?: 0xFF.toByte()
        }
        return TextureData(red.width, red.height, out)
    }

    /** Mean absolute edge discontinuity; 0 means perfectly tileable. */
    public fun seamError(texture: TextureData): Float {
        var total = 0f
        var count = 0
        for (y in 0 until texture.height) {
            for (channel in 0 until 4) {
                val left = texture.rgba[(y * texture.width) * 4 + channel].toInt() and 0xFF
                val right = texture.rgba[(y * texture.width + texture.width - 1) * 4 + channel].toInt() and 0xFF
                total += abs(left - right) / 255f
                count++
            }
        }
        for (x in 0 until texture.width) {
            for (channel in 0 until 4) {
                val top = texture.rgba[x * 4 + channel].toInt() and 0xFF
                val bottom = texture.rgba[((texture.height - 1) * texture.width + x) * 4 + channel].toInt() and 0xFF
                total += abs(top - bottom) / 255f
                count++
            }
        }
        return if (count == 0) 0f else total / count
    }

    /** Cross-blends opposite edges over [blendWidth] texels to hide seams. */
    public fun makeTileable(
        texture: TextureData,
        blendWidth: Int = 16,
    ): TextureData {
        val width = texture.width
        val height = texture.height
        val blend = min(blendWidth, min(width, height) / 2)
        if (blend <= 0) return TextureData(width, height, texture.rgba.copyOf())
        val out = texture.rgba.copyOf()
        for (y in 0 until height) {
            for (i in 0 until blend) {
                val t = 0.5f * (blend - i) / blend
                for (channel in 0 until 4) {
                    val leftIndex = (y * width + i) * 4 + channel
                    val rightIndex = (y * width + (width - 1 - i)) * 4 + channel
                    val left = texture.rgba[leftIndex].toInt() and 0xFF
                    val right = texture.rgba[rightIndex].toInt() and 0xFF
                    out[leftIndex] = (left * (1f - t) + right * t).roundToInt().toByte()
                    out[rightIndex] = (right * (1f - t) + left * t).roundToInt().toByte()
                }
            }
        }
        val intermediate = out.copyOf()
        for (x in 0 until width) {
            for (i in 0 until blend) {
                val t = 0.5f * (blend - i) / blend
                for (channel in 0 until 4) {
                    val topIndex = (i * width + x) * 4 + channel
                    val bottomIndex = ((height - 1 - i) * width + x) * 4 + channel
                    val top = intermediate[topIndex].toInt() and 0xFF
                    val bottom = intermediate[bottomIndex].toInt() and 0xFF
                    out[topIndex] = (top * (1f - t) + bottom * t).roundToInt().toByte()
                    out[bottomIndex] = (bottom * (1f - t) + top * t).roundToInt().toByte()
                }
            }
        }
        return TextureData(width, height, out)
    }

    /** Angle of the dominant gradient, used to auto-orient normal bakes. */
    public fun dominantGradientAngle(texture: TextureData): Float {
        var sumX = 0.0
        var sumY = 0.0
        for (y in 1 until texture.height - 1) {
            for (x in 1 until texture.width - 1) {
                val center = (y * texture.width + x) * 4
                val dx = ((texture.rgba[center + 4].toInt() and 0xFF) - (texture.rgba[center - 4].toInt() and 0xFF)).toDouble()
                val dy =
                    (
                        (texture.rgba[center + texture.width * 4].toInt() and 0xFF) -
                            (texture.rgba[center - texture.width * 4].toInt() and 0xFF)
                    ).toDouble()
                sumX += dx
                sumY += dy
            }
        }
        return atan2(sumY, sumX).toFloat()
    }
}

/**
 * Skyline bottom-left atlas packer: better occupancy than shelves for mixed
 * sprite sizes, deterministic for a given input order (sorted by height).
 */
public class SkylinePacker(
    public val width: Int,
    public val maxHeight: Int = 8192,
    public val padding: Int = 1,
) {
    private data class SkylineNode(
        val x: Int,
        val y: Int,
        val width: Int,
    )

    public fun pack(rects: List<AtlasRect>): AtlasResult {
        require(width > 0) { "atlas width must be positive" }
        val skyline = mutableListOf(SkylineNode(0, 0, width))
        val placements = LinkedHashMap<String, AtlasPlacement>()
        val sorted = rects.sortedWith(compareByDescending<AtlasRect> { it.height }.thenByDescending { it.width }.thenBy { it.name })
        var usedHeight = 0
        for (rect in sorted) {
            val paddedWidth = rect.width + padding
            val paddedHeight = rect.height + padding
            require(paddedWidth <= width) { "rect '${rect.name}' wider than atlas" }
            var bestIndex = -1
            var bestY = Int.MAX_VALUE
            var bestX = Int.MAX_VALUE
            for (index in skyline.indices) {
                val y = fitHeight(skyline, index, paddedWidth) ?: continue
                if (y + paddedHeight > maxHeight) continue
                val x = skyline[index].x
                if (y < bestY || (y == bestY && x < bestX)) {
                    bestIndex = index
                    bestY = y
                    bestX = x
                }
            }
            if (bestIndex < 0) {
                throw ImportException("atlas ${width}x$maxHeight cannot fit rect '${rect.name}' (${rect.width}x${rect.height})")
            }
            placements[rect.name] = AtlasPlacement(rect.name, 0, bestX, bestY, rect.width, rect.height, false)
            usedHeight = max(usedHeight, bestY + rect.height)
            addSkylineLevel(skyline, bestIndex, bestX, bestY + paddedHeight, paddedWidth)
        }
        return AtlasResult(width, max(1, usedHeight), placements.values.toList(), 1)
    }

    private fun fitHeight(
        skyline: List<SkylineNode>,
        index: Int,
        widthNeeded: Int,
    ): Int? {
        val x = skyline[index].x
        if (x + widthNeeded > width) return null
        var remaining = widthNeeded
        var y = skyline[index].y
        var current = index
        while (remaining > 0) {
            if (current >= skyline.size) return null
            y = max(y, skyline[current].y)
            remaining -= skyline[current].width
            current++
        }
        return y
    }

    private fun addSkylineLevel(
        skyline: MutableList<SkylineNode>,
        index: Int,
        x: Int,
        y: Int,
        widthUsed: Int,
    ) {
        val newNode = SkylineNode(x, y, widthUsed)
        skyline.add(index, newNode)
        var current = index + 1
        while (current < skyline.size) {
            val node = skyline[current]
            val previous = skyline[current - 1]
            if (node.x < previous.x + previous.width) {
                val shrink = previous.x + previous.width - node.x
                if (node.width <= shrink) {
                    skyline.removeAt(current)
                    continue
                }
                skyline[current] = SkylineNode(node.x + shrink, node.y, node.width - shrink)
            }
            current++
        }
        // Merge adjacent nodes at the same height.
        var mergeIndex = 0
        while (mergeIndex + 1 < skyline.size) {
            val a = skyline[mergeIndex]
            val b = skyline[mergeIndex + 1]
            if (a.y == b.y) {
                skyline[mergeIndex] = SkylineNode(a.x, a.y, a.width + b.width)
                skyline.removeAt(mergeIndex + 1)
            } else {
                mergeIndex++
            }
        }
    }
}

package dev.ma3d.render

import dev.ma3d.math.Vec2
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/*
 * Text rendering for the 2D pipeline: signed-distance-field glyph atlas
 * generation (exact Euclidean distance transform), glyph cache over a
 * [DynamicAtlas], layout with wrapping/alignment/kerning, rich-text spans
 * and caret hit-testing. Layout is pure and deterministic; rasterization of
 * outlines happens in the content pipeline, here we consume coverage masks.
 */

/** One glyph's metrics in em-relative units scaled by font size at layout. */
public data class GlyphMetrics(
    public val codePoint: Int,
    public val advance: Float,
    public val bearingX: Float,
    public val bearingY: Float,
    public val width: Float,
    public val height: Float,
)

/** Source of glyph coverage masks (row-major, 0..255) and metrics. */
public interface GlyphSource {
    public val unitsPerEm: Float
    public val ascent: Float
    public val descent: Float
    public val lineGap: Float

    public fun metrics(codePoint: Int): GlyphMetrics?

    /** Coverage mask at [pixelSize] em height, or null for blank glyphs. */
    public fun coverage(
        codePoint: Int,
        pixelSize: Int,
    ): CoverageMask?

    public fun kerning(
        left: Int,
        right: Int,
    ): Float = 0f
}

public class CoverageMask(
    public val width: Int,
    public val height: Int,
    public val pixels: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "mask size must be positive" }
        require(pixels.size == width * height) { "mask pixel count mismatch" }
    }

    public fun at(
        x: Int,
        y: Int,
    ): Int = pixels[y * width + x].toInt() and 0xFF
}

/**
 * Exact signed distance field generation via the Felzenszwalb–Huttenlocher
 * separable EDT. Output is normalized: 0.5 = glyph edge, values above are
 * inside. [spread] is the distance (in source pixels) mapped to [0, 1].
 */
public object SdfField {
    public fun generate(
        mask: CoverageMask,
        spread: Float,
        padding: Int,
    ): SdfBitmap {
        require(spread > 0f) { "spread must be positive" }
        require(padding >= 0) { "padding must be >= 0" }
        val width = mask.width + padding * 2
        val height = mask.height + padding * 2
        val inside = BooleanArray(width * height)
        for (y in 0 until mask.height) {
            for (x in 0 until mask.width) {
                inside[(y + padding) * width + (x + padding)] = mask.at(x, y) >= 128
            }
        }
        val distOutside = distanceTransform(inside, width, height, target = true)
        val distInside = distanceTransform(inside, width, height, target = false)
        val values = FloatArray(width * height)
        for (i in values.indices) {
            val signed = sqrt(distInside[i]) - sqrt(distOutside[i])
            values[i] = (0.5f + signed / (2f * spread)).coerceIn(0f, 1f)
        }
        return SdfBitmap(width, height, values, spread)
    }

    /** Squared distance to the nearest cell where inside == [target]. */
    private fun distanceTransform(
        inside: BooleanArray,
        width: Int,
        height: Int,
        target: Boolean,
    ): FloatArray {
        val inf = 1e20f
        val grid = FloatArray(width * height) { i -> if (inside[i] == target) 0f else inf }
        val column = FloatArray(height)
        val columnOut = FloatArray(height)
        for (x in 0 until width) {
            for (y in 0 until height) column[y] = grid[y * width + x]
            edt1d(column, columnOut)
            for (y in 0 until height) grid[y * width + x] = columnOut[y]
        }
        val row = FloatArray(width)
        val rowOut = FloatArray(width)
        for (y in 0 until height) {
            for (x in 0 until width) row[x] = grid[y * width + x]
            edt1d(row, rowOut)
            for (x in 0 until width) grid[y * width + x] = rowOut[x]
        }
        return grid
    }

    private fun edt1d(
        input: FloatArray,
        output: FloatArray,
    ) {
        val n = input.size
        val v = IntArray(n)
        val z = FloatArray(n + 1)
        var k = 0
        v[0] = 0
        z[0] = Float.NEGATIVE_INFINITY
        z[1] = Float.POSITIVE_INFINITY
        for (q in 1 until n) {
            var s = intersection(input, v[k], q)
            while (s <= z[k]) {
                k--
                s = intersection(input, v[k], q)
            }
            k++
            v[k] = q
            z[k] = s
            z[k + 1] = Float.POSITIVE_INFINITY
        }
        k = 0
        for (q in 0 until n) {
            while (z[k + 1] < q) k++
            val d = (q - v[k]).toFloat()
            output[q] = d * d + input[v[k]]
        }
    }

    private fun intersection(
        f: FloatArray,
        p: Int,
        q: Int,
    ): Float = ((f[q] + q * q) - (f[p] + p * p)) / (2f * q - 2f * p)
}

/** Generated SDF bitmap, values in [0, 1], 0.5 at the edge. */
public class SdfBitmap(
    public val width: Int,
    public val height: Int,
    public val values: FloatArray,
    public val spread: Float,
) {
    init {
        require(values.size == width * height) { "sdf value count mismatch" }
    }

    public fun at(
        x: Int,
        y: Int,
    ): Float = values[y * width + x]

    /** Coverage estimate at a texel with edge softness [smoothing]. */
    public fun coverageAt(
        x: Int,
        y: Int,
        smoothing: Float,
    ): Float {
        val v = at(x, y)
        val lo = 0.5f - smoothing
        val hi = 0.5f + smoothing
        return ((v - lo) / (hi - lo)).coerceIn(0f, 1f)
    }

    public fun toBytes(): ByteArray = ByteArray(values.size) { i -> (values[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte() }
}

/** A glyph baked into the atlas: region + layout metrics at bake size. */
public data class CachedGlyph(
    public val codePoint: Int,
    public val region: SpriteRegion?,
    public val advance: Float,
    public val bearing: Vec2,
    public val size: Vec2,
    public val sdf: SdfBitmap?,
)

/**
 * Glyph cache: bakes SDFs on demand into a [DynamicAtlas], evicting LRU
 * glyphs when full. Bake size is fixed per cache; layout scales from it.
 */
public class GlyphCache(
    public val source: GlyphSource,
    public val atlas: DynamicAtlas,
    public val bakePixelSize: Int = 48,
    public val spread: Float = 6f,
) {
    init {
        require(bakePixelSize > 0) { "bakePixelSize must be positive" }
    }

    private val cache: HashMap<Int, CachedGlyph> = hashMapOf()

    public val cachedCount: Int get() = cache.size

    public fun glyph(codePoint: Int): CachedGlyph {
        cache[codePoint]?.let { cached ->
            atlas.region(atlasName(codePoint))
            return cached
        }
        val metrics =
            source.metrics(codePoint)
                ?: source.metrics('?'.code)
                ?: GlyphMetrics(codePoint, source.unitsPerEm * 0.5f, 0f, 0f, 0f, 0f)
        val scale = bakePixelSize / source.unitsPerEm
        val mask = source.coverage(codePoint, bakePixelSize)
        var region: SpriteRegion? = null
        var sdf: SdfBitmap? = null
        var size = Vec2.ZERO
        var bearing = Vec2(metrics.bearingX * scale, metrics.bearingY * scale)
        if (mask != null) {
            val padding = ceil(spread).toInt()
            sdf = SdfField.generate(mask, spread, padding)
            region = atlas.allocate(atlasName(codePoint), sdf.width, sdf.height, evict = true)
            size = Vec2(sdf.width.toFloat(), sdf.height.toFloat())
            bearing = Vec2(bearing.x - padding, bearing.y + padding)
        }
        val cached =
            CachedGlyph(
                codePoint,
                region,
                metrics.advance * scale,
                bearing,
                size,
                sdf,
            )
        cache[codePoint] = cached
        return cached
    }

    public fun advance(
        codePoint: Int,
        fontSize: Float,
    ): Float = glyph(codePoint).advance * (fontSize / bakePixelSize)

    private fun atlasName(codePoint: Int): String = "glyph:$codePoint"
}

public enum class TextAlign { LEFT, CENTER, RIGHT, JUSTIFY }

/** Style for a run of text. */
public data class TextStyle(
    public val fontSize: Float = 16f,
    public val color: Color = Color.WHITE,
    public val letterSpacing: Float = 0f,
    public val outlineWidth: Float = 0f,
    public val outlineColor: Color = Color.BLACK,
    public val shadowOffset: Vec2 = Vec2.ZERO,
    public val shadowColor: Color = Color(0f, 0f, 0f, 0.5f),
) {
    init {
        require(fontSize > 0f) { "fontSize must be positive" }
    }
}

/** A styled span; layout input is a list of these. */
public data class TextSpan(
    public val text: String,
    public val style: TextStyle = TextStyle(),
)

/** One placed glyph quad from layout. */
public data class PlacedGlyphQuad(
    public val codePoint: Int,
    public val position: Vec2,
    public val size: Vec2,
    public val style: TextStyle,
    public val charIndex: Int,
    public val lineIndex: Int,
)

/** One laid-out line. */
public data class TextLine(
    public val index: Int,
    public val baselineY: Float,
    public val width: Float,
    public val startChar: Int,
    public val endChar: Int,
)

/** Layout output: glyph quads, lines, total size, caret geometry. */
public class TextLayoutResult(
    public val glyphs: List<PlacedGlyphQuad>,
    public val lines: List<TextLine>,
    public val size: Vec2,
    private val caretPositions: List<Vec2>,
    private val lineHeight: Float,
) {
    /** Caret position (top of caret) before character [index]. */
    public fun caretAt(index: Int): Vec2 {
        require(caretPositions.isNotEmpty()) { "empty layout has no carets" }
        return caretPositions[index.coerceIn(0, caretPositions.lastIndex)]
    }

    /** Character index nearest to a point in layout space. */
    public fun hitTest(point: Vec2): Int {
        if (caretPositions.isEmpty()) return 0
        var best = 0
        var bestDistance = Float.POSITIVE_INFINITY
        for ((index, caret) in caretPositions.withIndex()) {
            val dy = point.y - (caret.y + lineHeight * 0.5f)
            val dx = point.x - caret.x
            val distance = dx * dx + dy * dy * 4f
            if (distance < bestDistance) {
                bestDistance = distance
                best = index
            }
        }
        return best
    }
}

/**
 * Greedy word-wrap layout over styled spans. Handles explicit newlines,
 * tabs (4-space stops), kerning, letter spacing, alignment and justify.
 * Pure function of (spans, maxWidth, cache metrics).
 */
public class TextLayouter(
    public val cache: GlyphCache,
    public val lineHeightScale: Float = 1.2f,
) {
    private class Atom(
        val codePoint: Int,
        val style: TextStyle,
        val charIndex: Int,
        val advance: Float,
        val isSpace: Boolean,
        val isNewline: Boolean,
    )

    public fun layout(
        spans: List<TextSpan>,
        maxWidth: Float = Float.POSITIVE_INFINITY,
        align: TextAlign = TextAlign.LEFT,
    ): TextLayoutResult {
        val atoms = atomize(spans)
        val baseFontSize = spans.firstOrNull()?.style?.fontSize ?: 16f
        val lineHeight = baseFontSize * lineHeightScale
        val rawLines = wrap(atoms, maxWidth)
        val glyphs = mutableListOf<PlacedGlyphQuad>()
        val lines = mutableListOf<TextLine>()
        val carets = MutableList(atoms.size + 1) { Vec2.ZERO }
        var maxLineWidth = 0f
        for ((lineIndex, lineAtoms) in rawLines.withIndex()) {
            val baselineY = lineIndex * lineHeight + baseFontSize
            val lineWidth = lineAtoms.sumOf { it.advance.toDouble() }.toFloat()
            maxLineWidth = max(maxLineWidth, lineWidth)
            val isLast = lineIndex == rawLines.lastIndex
            val extraPerSpace =
                if (align == TextAlign.JUSTIFY && !isLast && maxWidth.isFinite()) {
                    val spaces = lineAtoms.count { it.isSpace }
                    if (spaces > 0) max(0f, (maxWidth - lineWidth) / spaces) else 0f
                } else {
                    0f
                }
            var x =
                when (align) {
                    TextAlign.LEFT, TextAlign.JUSTIFY -> 0f
                    TextAlign.CENTER ->
                        if (maxWidth.isFinite()) (maxWidth - lineWidth) * 0.5f else 0f
                    TextAlign.RIGHT -> if (maxWidth.isFinite()) maxWidth - lineWidth else 0f
                }
            for (atom in lineAtoms) {
                carets[atom.charIndex] = Vec2(x, lineIndex * lineHeight)
                if (!atom.isSpace && !atom.isNewline) {
                    val cached = cache.glyph(atom.codePoint)
                    val scale = atom.style.fontSize / cache.bakePixelSize
                    glyphs.add(
                        PlacedGlyphQuad(
                            atom.codePoint,
                            Vec2(
                                x + cached.bearing.x * scale,
                                baselineY - cached.bearing.y * scale,
                            ),
                            Vec2(cached.size.x * scale, cached.size.y * scale),
                            atom.style,
                            atom.charIndex,
                            lineIndex,
                        ),
                    )
                }
                x += atom.advance + if (atom.isSpace) extraPerSpace else 0f
            }
            val startChar = lineAtoms.firstOrNull()?.charIndex ?: 0
            val endChar = (lineAtoms.lastOrNull()?.charIndex ?: -1) + 1
            carets[endChar.coerceAtMost(atoms.size)] = Vec2(x, lineIndex * lineHeight)
            lines.add(TextLine(lineIndex, baselineY, lineWidth, startChar, endChar))
        }
        if (rawLines.isEmpty()) {
            lines.add(TextLine(0, baseFontSize, 0f, 0, 0))
            carets[0] = Vec2.ZERO
        }
        val height = max(1, lines.size) * lineHeight
        val width = if (maxWidth.isFinite()) maxWidth else maxLineWidth
        return TextLayoutResult(glyphs, lines, Vec2(width, height), carets, lineHeight)
    }

    public fun measure(
        text: String,
        style: TextStyle = TextStyle(),
    ): Vec2 = layout(listOf(TextSpan(text, style))).size

    private fun atomize(spans: List<TextSpan>): List<Atom> {
        val atoms = mutableListOf<Atom>()
        var charIndex = 0
        var previous: Int? = null
        for (span in spans) {
            var i = 0
            while (i < span.text.length) {
                val codePoint = span.text.codePointAt(i)
                i += Character.charCount(codePoint)
                val isNewline = codePoint == '\n'.code
                val isSpace = codePoint == ' '.code || codePoint == '\t'.code
                var advance =
                    when {
                        isNewline -> 0f
                        codePoint == '\t'.code ->
                            cache.advance(' '.code, span.style.fontSize) * 4f
                        else -> cache.advance(codePoint, span.style.fontSize)
                    }
                val prev = previous
                if (prev != null && !isNewline) {
                    advance += cache.source.kerning(prev, codePoint) *
                        (span.style.fontSize / cache.source.unitsPerEm)
                }
                advance += span.style.letterSpacing
                atoms.add(Atom(codePoint, span.style, charIndex, advance, isSpace, isNewline))
                previous = if (isNewline) null else codePoint
                charIndex++
            }
        }
        return atoms
    }

    private fun wrap(
        atoms: List<Atom>,
        maxWidth: Float,
    ): List<List<Atom>> {
        if (atoms.isEmpty()) return emptyList()
        val lines = mutableListOf<List<Atom>>()
        var current = mutableListOf<Atom>()
        var currentWidth = 0f
        var word = mutableListOf<Atom>()
        var wordWidth = 0f

        fun flushWord() {
            if (word.isEmpty()) return
            if (current.isNotEmpty() && currentWidth + wordWidth > maxWidth) {
                lines.add(trimTrailingSpaces(current))
                current = mutableListOf()
                currentWidth = 0f
            }
            current.addAll(word)
            currentWidth += wordWidth
            word = mutableListOf()
            wordWidth = 0f
        }
        for (atom in atoms) {
            when {
                atom.isNewline -> {
                    flushWord()
                    lines.add(trimTrailingSpaces(current))
                    current = mutableListOf()
                    currentWidth = 0f
                }
                atom.isSpace -> {
                    flushWord()
                    if (current.isNotEmpty() || lines.isEmpty()) {
                        current.add(atom)
                        currentWidth += atom.advance
                    }
                }
                else -> {
                    // Hard-break words longer than a whole line.
                    if (wordWidth + atom.advance > maxWidth && word.isNotEmpty()) {
                        flushWord()
                        lines.add(trimTrailingSpaces(current))
                        current = mutableListOf()
                        currentWidth = 0f
                    }
                    word.add(atom)
                    wordWidth += atom.advance
                }
            }
        }
        flushWord()
        if (current.isNotEmpty() || lines.isEmpty()) {
            lines.add(trimTrailingSpaces(current))
        }
        return lines
    }

    private fun trimTrailingSpaces(line: List<Atom>): List<Atom> {
        var end = line.size
        while (end > 0 && line[end - 1].isSpace) end--
        return line.subList(0, end)
    }
}

/** Emits laid-out glyphs (plus shadow/outline passes) into a batch. */
public object TextRenderer {
    public fun emit(
        layout: TextLayoutResult,
        cache: GlyphCache,
        origin: Vec2,
        builder: SpriteBatchBuilder,
        layer: Int = 100,
    ): Int {
        var emitted = 0
        for (glyph in layout.glyphs) {
            val region = cache.glyph(glyph.codePoint).region ?: continue
            val style = glyph.style
            if (style.shadowOffset != Vec2.ZERO) {
                builder.draw(
                    SpriteDraw(
                        region = region,
                        position = origin + glyph.position + style.shadowOffset,
                        size = glyph.size,
                        pivot = Vec2.ZERO,
                        tint = style.shadowColor,
                        layer = layer,
                        blend = BlendMode.ALPHA,
                        filter = FilterMode.LINEAR,
                    ),
                )
                emitted++
            }
            if (style.outlineWidth > 0f) {
                val w = style.outlineWidth
                for (offset in OUTLINE_OFFSETS) {
                    builder.draw(
                        SpriteDraw(
                            region = region,
                            position = origin + glyph.position + offset * w,
                            size = glyph.size,
                            pivot = Vec2.ZERO,
                            tint = style.outlineColor,
                            layer = layer,
                            blend = BlendMode.ALPHA,
                            filter = FilterMode.LINEAR,
                        ),
                    )
                    emitted++
                }
            }
            builder.draw(
                SpriteDraw(
                    region = region,
                    position = origin + glyph.position,
                    size = glyph.size,
                    pivot = Vec2.ZERO,
                    tint = style.color,
                    layer = layer,
                    blend = BlendMode.ALPHA,
                    filter = FilterMode.LINEAR,
                ),
            )
            emitted++
        }
        return emitted
    }

    private val OUTLINE_OFFSETS: List<Vec2> =
        listOf(
            Vec2(-1f, 0f),
            Vec2(1f, 0f),
            Vec2(0f, -1f),
            Vec2(0f, 1f),
            Vec2(-0.7071f, -0.7071f),
            Vec2(0.7071f, -0.7071f),
            Vec2(-0.7071f, 0.7071f),
            Vec2(0.7071f, 0.7071f),
        )
}

/**
 * Built-in 5x7 bitmap glyph source (ASCII) so text works with zero assets:
 * debug overlays, tests, fallback UI. Coverage is nearest-neighbor scaled.
 */
public class BuiltinFont : GlyphSource {
    override val unitsPerEm: Float = 8f
    override val ascent: Float = 7f
    override val descent: Float = 1f
    override val lineGap: Float = 1f

    override fun metrics(codePoint: Int): GlyphMetrics? {
        if (codePoint !in 32..126) return null
        return GlyphMetrics(codePoint, 6f, 0f, 7f, 5f, 7f)
    }

    override fun coverage(
        codePoint: Int,
        pixelSize: Int,
    ): CoverageMask? {
        val rows = GLYPHS[codePoint] ?: return null
        val scale = max(1, pixelSize / 8)
        val width = 5 * scale
        val height = 7 * scale
        val pixels = ByteArray(width * height)
        for (y in 0 until height) {
            val row = rows[y / scale]
            for (x in 0 until width) {
                val bit = (row shr (4 - x / scale)) and 1
                pixels[y * width + x] = if (bit == 1) 255.toByte() else 0
            }
        }
        return CoverageMask(width, height, pixels)
    }

    private companion object {
        // 5x7 glyphs, one Int per row, MSB = leftmost pixel. Subset: the
        // printable ASCII needed for debug text; unknown chars use '?'.
        val GLYPHS: Map<Int, IntArray> =
            mapOf(
                ' '.code to intArrayOf(0, 0, 0, 0, 0, 0, 0),
                '!'.code to intArrayOf(0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0, 0b00100),
                '?'.code to intArrayOf(0b01110, 0b10001, 0b00001, 0b00010, 0b00100, 0, 0b00100),
                '0'.code to intArrayOf(0b01110, 0b10001, 0b10011, 0b10101, 0b11001, 0b10001, 0b01110),
                '1'.code to intArrayOf(0b00100, 0b01100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110),
                '2'.code to intArrayOf(0b01110, 0b10001, 0b00001, 0b00010, 0b00100, 0b01000, 0b11111),
                '3'.code to intArrayOf(0b11111, 0b00010, 0b00100, 0b00010, 0b00001, 0b10001, 0b01110),
                'A'.code to intArrayOf(0b01110, 0b10001, 0b10001, 0b11111, 0b10001, 0b10001, 0b10001),
                'B'.code to intArrayOf(0b11110, 0b10001, 0b10001, 0b11110, 0b10001, 0b10001, 0b11110),
                'C'.code to intArrayOf(0b01110, 0b10001, 0b10000, 0b10000, 0b10000, 0b10001, 0b01110),
                'D'.code to intArrayOf(0b11100, 0b10010, 0b10001, 0b10001, 0b10001, 0b10010, 0b11100),
                'E'.code to intArrayOf(0b11111, 0b10000, 0b10000, 0b11110, 0b10000, 0b10000, 0b11111),
                'F'.code to intArrayOf(0b11111, 0b10000, 0b10000, 0b11110, 0b10000, 0b10000, 0b10000),
                'G'.code to intArrayOf(0b01110, 0b10001, 0b10000, 0b10111, 0b10001, 0b10001, 0b01111),
                'H'.code to intArrayOf(0b10001, 0b10001, 0b10001, 0b11111, 0b10001, 0b10001, 0b10001),
                'I'.code to intArrayOf(0b01110, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110),
                'L'.code to intArrayOf(0b10000, 0b10000, 0b10000, 0b10000, 0b10000, 0b10000, 0b11111),
                'M'.code to intArrayOf(0b10001, 0b11011, 0b10101, 0b10101, 0b10001, 0b10001, 0b10001),
                'N'.code to intArrayOf(0b10001, 0b11001, 0b10101, 0b10011, 0b10001, 0b10001, 0b10001),
                'O'.code to intArrayOf(0b01110, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01110),
                'P'.code to intArrayOf(0b11110, 0b10001, 0b10001, 0b11110, 0b10000, 0b10000, 0b10000),
                'R'.code to intArrayOf(0b11110, 0b10001, 0b10001, 0b11110, 0b10100, 0b10010, 0b10001),
                'S'.code to intArrayOf(0b01111, 0b10000, 0b10000, 0b01110, 0b00001, 0b00001, 0b11110),
                'T'.code to intArrayOf(0b11111, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100),
                'U'.code to intArrayOf(0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01110),
                'V'.code to intArrayOf(0b10001, 0b10001, 0b10001, 0b10001, 0b10001, 0b01010, 0b00100),
                'W'.code to intArrayOf(0b10001, 0b10001, 0b10001, 0b10101, 0b10101, 0b10101, 0b01010),
                'X'.code to intArrayOf(0b10001, 0b01010, 0b00100, 0b00100, 0b00100, 0b01010, 0b10001),
                'Y'.code to intArrayOf(0b10001, 0b10001, 0b01010, 0b00100, 0b00100, 0b00100, 0b00100),
                'a'.code to intArrayOf(0, 0, 0b01110, 0b00001, 0b01111, 0b10001, 0b01111),
                'b'.code to intArrayOf(0b10000, 0b10000, 0b10110, 0b11001, 0b10001, 0b10001, 0b11110),
                'c'.code to intArrayOf(0, 0, 0b01110, 0b10000, 0b10000, 0b10001, 0b01110),
                'd'.code to intArrayOf(0b00001, 0b00001, 0b01101, 0b10011, 0b10001, 0b10001, 0b01111),
                'e'.code to intArrayOf(0, 0, 0b01110, 0b10001, 0b11111, 0b10000, 0b01110),
                'f'.code to intArrayOf(0b00110, 0b01001, 0b01000, 0b11110, 0b01000, 0b01000, 0b01000),
                'g'.code to intArrayOf(0, 0, 0b01111, 0b10001, 0b01111, 0b00001, 0b01110),
                'h'.code to intArrayOf(0b10000, 0b10000, 0b10110, 0b11001, 0b10001, 0b10001, 0b10001),
                'i'.code to intArrayOf(0b00100, 0, 0b01100, 0b00100, 0b00100, 0b00100, 0b01110),
                'l'.code to intArrayOf(0b01100, 0b00100, 0b00100, 0b00100, 0b00100, 0b00100, 0b01110),
                'm'.code to intArrayOf(0, 0, 0b11010, 0b10101, 0b10101, 0b10101, 0b10101),
                'n'.code to intArrayOf(0, 0, 0b10110, 0b11001, 0b10001, 0b10001, 0b10001),
                'o'.code to intArrayOf(0, 0, 0b01110, 0b10001, 0b10001, 0b10001, 0b01110),
                'p'.code to intArrayOf(0, 0, 0b11110, 0b10001, 0b11110, 0b10000, 0b10000),
                'r'.code to intArrayOf(0, 0, 0b10110, 0b11001, 0b10000, 0b10000, 0b10000),
                's'.code to intArrayOf(0, 0, 0b01111, 0b10000, 0b01110, 0b00001, 0b11110),
                't'.code to intArrayOf(0b01000, 0b01000, 0b11100, 0b01000, 0b01000, 0b01001, 0b00110),
                'u'.code to intArrayOf(0, 0, 0b10001, 0b10001, 0b10001, 0b10011, 0b01101),
                'v'.code to intArrayOf(0, 0, 0b10001, 0b10001, 0b10001, 0b01010, 0b00100),
                'w'.code to intArrayOf(0, 0, 0b10001, 0b10101, 0b10101, 0b10101, 0b01010),
                'x'.code to intArrayOf(0, 0, 0b10001, 0b01010, 0b00100, 0b01010, 0b10001),
                'y'.code to intArrayOf(0, 0, 0b10001, 0b10001, 0b01111, 0b00001, 0b01110),
                '.'.code to intArrayOf(0, 0, 0, 0, 0, 0b01100, 0b01100),
                ','.code to intArrayOf(0, 0, 0, 0, 0b01100, 0b00100, 0b01000),
                ':'.code to intArrayOf(0, 0b01100, 0b01100, 0, 0b01100, 0b01100, 0),
                '-'.code to intArrayOf(0, 0, 0, 0b01110, 0, 0, 0),
                '+'.code to intArrayOf(0, 0b00100, 0b00100, 0b01110, 0b00100, 0b00100, 0),
                '/'.code to intArrayOf(0b00001, 0b00010, 0b00010, 0b00100, 0b01000, 0b01000, 0b10000),
                '('.code to intArrayOf(0b00010, 0b00100, 0b01000, 0b01000, 0b01000, 0b00100, 0b00010),
                ')'.code to intArrayOf(0b01000, 0b00100, 0b00010, 0b00010, 0b00010, 0b00100, 0b01000),
            )
    }
}

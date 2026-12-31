package dev.ma3d.content

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

public data class SvgShape(
    public val id: String,
    public val fill: String,
    public val stroke: String,
    public val strokeWidth: Float,
    public val polylines: List<List<SvgPoint>>,
    public val closed: Boolean,
) {
    public fun bounds(): Pair<SvgPoint, SvgPoint> {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (line in polylines) {
            for (p in line) {
                minX = min(minX, p.x)
                minY = min(minY, p.y)
                maxX = max(maxX, p.x)
                maxY = max(maxY, p.y)
            }
        }
        if (minX == Float.POSITIVE_INFINITY) return SvgPoint(0f, 0f) to SvgPoint(0f, 0f)
        return SvgPoint(minX, minY) to SvgPoint(maxX, maxY)
    }

    public fun pathLength(): Float {
        var total = 0f
        for (line in polylines) {
            for (i in 1 until line.size) total += line[i].distanceTo(line[i - 1])
            if (closed && line.size > 2) total += line.first().distanceTo(line.last())
        }
        return total
    }

    /** Signed area (shoelace) of the first closed polyline; 0 if open. */
    public fun signedArea(): Float {
        val line = polylines.firstOrNull() ?: return 0f
        if (line.size < 3) return 0f
        var sum = 0f
        for (i in line.indices) {
            val a = line[i]
            val b = line[(i + 1) % line.size]
            sum += a.x * b.y - b.x * a.y
        }
        return sum / 2f
    }
}

public class SvgDocument(
    public val width: Float,
    public val height: Float,
    public val viewBox: FloatArray?,
    public val shapes: List<SvgShape>,
) {
    public fun shapeById(id: String): SvgShape? = shapes.firstOrNull { it.id == id }

    public fun bounds(): Pair<SvgPoint, SvgPoint> {
        var result: Pair<SvgPoint, SvgPoint>? = null
        for (shape in shapes) {
            val b = shape.bounds()
            result =
                if (result == null) {
                    b
                } else {
                    SvgPoint(min(result.first.x, b.first.x), min(result.first.y, b.first.y)) to
                        SvgPoint(max(result.second.x, b.second.x), max(result.second.y, b.second.y))
                }
        }
        return result ?: (SvgPoint(0f, 0f) to SvgPoint(0f, 0f))
    }
}

/** 2D affine transform for SVG `transform` attributes. */
public data class SvgTransform(
    public val a: Float = 1f,
    public val b: Float = 0f,
    public val c: Float = 0f,
    public val d: Float = 1f,
    public val e: Float = 0f,
    public val f: Float = 0f,
) {
    public fun apply(p: SvgPoint): SvgPoint = SvgPoint(a * p.x + c * p.y + e, b * p.x + d * p.y + f)

    public operator fun times(other: SvgTransform): SvgTransform =
        SvgTransform(
            a = a * other.a + c * other.b,
            b = b * other.a + d * other.b,
            c = a * other.c + c * other.d,
            d = b * other.c + d * other.d,
            e = a * other.e + c * other.f + e,
            f = b * other.e + d * other.f + f,
        )

    public companion object {
        public val IDENTITY: SvgTransform = SvgTransform()

        public fun parse(text: String): SvgTransform {
            var result = IDENTITY
            val pattern = Regex("""(translate|scale|rotate|matrix|skewX|skewY)\s*\(([^)]*)\)""")
            for (match in pattern.findAll(text)) {
                val args =
                    match.groupValues[2]
                        .split(Regex("[,\\s]+"))
                        .filter { it.isNotEmpty() }
                        .map { it.toFloatOrNull() ?: throw ImportException("bad SVG transform number: $it") }
                val step =
                    when (match.groupValues[1]) {
                        "translate" -> SvgTransform(e = args.getOrElse(0) { 0f }, f = args.getOrElse(1) { 0f })
                        "scale" -> SvgTransform(a = args.getOrElse(0) { 1f }, d = args.getOrElse(1) { args.getOrElse(0) { 1f } })
                        "rotate" -> {
                            val rad = Math.toRadians(args.getOrElse(0) { 0f }.toDouble())
                            val cosA = cos(rad).toFloat()
                            val sinA = sin(rad).toFloat()
                            val rotation = SvgTransform(a = cosA, b = sinA, c = -sinA, d = cosA)
                            if (args.size >= 3) {
                                val cx = args[1]
                                val cy = args[2]
                                SvgTransform(e = cx, f = cy) * rotation * SvgTransform(e = -cx, f = -cy)
                            } else {
                                rotation
                            }
                        }
                        "matrix" -> {
                            require(args.size == 6) { "SVG matrix needs 6 numbers" }
                            SvgTransform(args[0], args[1], args[2], args[3], args[4], args[5])
                        }
                        "skewX" -> SvgTransform(c = kotlin.math.tan(Math.toRadians(args[0].toDouble())).toFloat())
                        "skewY" -> SvgTransform(b = kotlin.math.tan(Math.toRadians(args[0].toDouble())).toFloat())
                        else -> IDENTITY
                    }
                result = result * step
            }
            return result
        }
    }
}

/**
 * SVG importer flattening path/rect/circle/ellipse/line/polyline/polygon
 * into polylines (curves subdivided adaptively by [curveSegments]).
 * Supports M/L/H/V/C/S/Q/T/A/Z absolute+relative, group transforms and
 * inherited fill/stroke. Text, gradients and filters are ignored.
 */
public object SvgImporter {
    public fun parse(
        text: String,
        curveSegments: Int = 16,
    ): SvgDocument {
        require(curveSegments >= 2) { "curveSegments must be >= 2" }
        val root = XmlParser.parse(text)
        require(root.name == "svg") { "root element must be <svg>, was <${root.name}>" }
        val width = root.attributes["width"]?.let { parseLength(it) } ?: 0f
        val height = root.attributes["height"]?.let { parseLength(it) } ?: 0f
        val viewBox =
            root.attributes["viewBox"]
                ?.split(Regex("[,\\s]+"))
                ?.filter { it.isNotEmpty() }
                ?.mapNotNull { it.toFloatOrNull() }
                ?.takeIf { it.size == 4 }
                ?.toFloatArray()
        val shapes = mutableListOf<SvgShape>()
        walk(root, SvgTransform.IDENTITY, inheritedFill = "#000000", inheritedStroke = "none", curveSegments, shapes)
        return SvgDocument(width, height, viewBox, shapes)
    }

    private fun parseLength(raw: String): Float =
        raw
            .trim()
            .removeSuffix("px")
            .removeSuffix("pt")
            .toFloatOrNull() ?: 0f

    private fun walk(
        element: XmlElement,
        parentTransform: SvgTransform,
        inheritedFill: String,
        inheritedStroke: String,
        curveSegments: Int,
        out: MutableList<SvgShape>,
    ) {
        val transform = element.attributes["transform"]?.let { parentTransform * SvgTransform.parse(it) } ?: parentTransform
        val fill = element.attributes["fill"] ?: inheritedFill
        val stroke = element.attributes["stroke"] ?: inheritedStroke
        val strokeWidth = element.attributes["stroke-width"]?.toFloatOrNull() ?: 1f
        val id = element.attributes["id"] ?: ""

        fun num(
            name: String,
            fallback: Float = 0f,
        ): Float = element.attributes[name]?.toFloatOrNull() ?: fallback

        fun shape(
            polylines: List<List<SvgPoint>>,
            closed: Boolean,
        ) {
            if (polylines.any { it.isNotEmpty() }) {
                out.add(
                    SvgShape(
                        id,
                        fill,
                        stroke,
                        strokeWidth,
                        polylines.map { line -> line.map { transform.apply(it) } },
                        closed,
                    ),
                )
            }
        }
        when (element.name) {
            "rect" -> {
                val x = num("x")
                val y = num("y")
                val w = num("width")
                val h = num("height")
                shape(
                    listOf(listOf(SvgPoint(x, y), SvgPoint(x + w, y), SvgPoint(x + w, y + h), SvgPoint(x, y + h))),
                    closed = true,
                )
            }
            "circle" -> shape(listOf(ellipsePoints(num("cx"), num("cy"), num("r"), num("r"), curveSegments * 2)), closed = true)
            "ellipse" ->
                shape(listOf(ellipsePoints(num("cx"), num("cy"), num("rx"), num("ry"), curveSegments * 2)), closed = true)
            "line" -> shape(listOf(listOf(SvgPoint(num("x1"), num("y1")), SvgPoint(num("x2"), num("y2")))), closed = false)
            "polyline", "polygon" -> {
                val points = parsePoints(element.attributes["points"] ?: "")
                shape(listOf(points), closed = element.name == "polygon")
            }
            "path" -> {
                val d = element.attributes["d"] ?: ""
                val subpaths = SvgPathFlattener.flatten(d, curveSegments)
                shape(subpaths.map { it.points }, closed = subpaths.any { it.closed })
            }
        }
        for (child in element.children) {
            walk(child, transform, fill, stroke, curveSegments, out)
        }
    }

    private fun ellipsePoints(
        cx: Float,
        cy: Float,
        rx: Float,
        ry: Float,
        segments: Int,
    ): List<SvgPoint> =
        (0 until segments).map { i ->
            val angle = (i.toFloat() / segments) * 2f * Math.PI.toFloat()
            SvgPoint(cx + rx * cos(angle), cy + ry * sin(angle))
        }

    private fun parsePoints(raw: String): List<SvgPoint> {
        val nums = raw.split(Regex("[,\\s]+")).filter { it.isNotEmpty() }.mapNotNull { it.toFloatOrNull() }
        return (0 until nums.size - 1 step 2).map { SvgPoint(nums[it], nums[it + 1]) }
    }
}

public data class SvgSubpath(
    public val points: List<SvgPoint>,
    public val closed: Boolean,
)

/** SVG path-data flattener: all commands, arcs via endpoint parametrisation. */
public object SvgPathFlattener {
    @Suppress("CyclomaticComplexMethod") // SVG command dispatch table.
    public fun flatten(
        d: String,
        curveSegments: Int = 16,
    ): List<SvgSubpath> {
        val tokens = tokenize(d)
        val subpaths = mutableListOf<SvgSubpath>()
        var current = mutableListOf<SvgPoint>()
        var closed = false
        var pos = SvgPoint(0f, 0f)
        var start = pos
        var lastControl: SvgPoint? = null
        var lastCommand = ' '
        var i = 0

        fun flush() {
            if (current.isNotEmpty()) subpaths.add(SvgSubpath(current.toList(), closed))
            current = mutableListOf()
            closed = false
        }

        fun numbers(count: Int): List<Float> {
            require(i + count <= tokens.size) { "SVG path truncated" }
            val out =
                (0 until count).map { k ->
                    tokens[i + k].toFloatOrNull() ?: throw ImportException("SVG path expected number, was '${tokens[i + k]}'")
                }
            i += count
            return out
        }

        fun lineTo(p: SvgPoint) {
            pos = p
            current.add(p)
        }

        while (i < tokens.size) {
            val token = tokens[i]
            val command: Char
            if (token.length == 1 && token[0].isLetter()) {
                command = token[0]
                i++
            } else {
                // Implicit repetition; moveto degrades to lineto.
                command =
                    when (lastCommand) {
                        'M' -> 'L'
                        'm' -> 'l'
                        else -> lastCommand
                    }
                require(command != ' ') { "SVG path must start with a command" }
            }
            val relative = command.isLowerCase()

            fun point(
                x: Float,
                y: Float,
            ): SvgPoint = if (relative) SvgPoint(pos.x + x, pos.y + y) else SvgPoint(x, y)
            when (command.uppercaseChar()) {
                'M' -> {
                    val n = numbers(2)
                    flush()
                    pos = point(n[0], n[1])
                    start = pos
                    current.add(pos)
                    lastControl = null
                }
                'L' -> {
                    val n = numbers(2)
                    lineTo(point(n[0], n[1]))
                    lastControl = null
                }
                'H' -> {
                    val n = numbers(1)
                    lineTo(SvgPoint(if (relative) pos.x + n[0] else n[0], pos.y))
                    lastControl = null
                }
                'V' -> {
                    val n = numbers(1)
                    lineTo(SvgPoint(pos.x, if (relative) pos.y + n[0] else n[0]))
                    lastControl = null
                }
                'C' -> {
                    val n = numbers(6)
                    val c1 = point(n[0], n[1])
                    val c2 = point(n[2], n[3])
                    val end = point(n[4], n[5])
                    flattenCubic(pos, c1, c2, end, curveSegments, current)
                    pos = end
                    lastControl = c2
                }
                'S' -> {
                    val n = numbers(4)
                    val c1 =
                        if (lastControl != null && (lastCommand in "CcSs")) {
                            SvgPoint(2f * pos.x - lastControl!!.x, 2f * pos.y - lastControl!!.y)
                        } else {
                            pos
                        }
                    val c2 = point(n[0], n[1])
                    val end = point(n[2], n[3])
                    flattenCubic(pos, c1, c2, end, curveSegments, current)
                    pos = end
                    lastControl = c2
                }
                'Q' -> {
                    val n = numbers(4)
                    val c = point(n[0], n[1])
                    val end = point(n[2], n[3])
                    flattenQuadratic(pos, c, end, curveSegments, current)
                    pos = end
                    lastControl = c
                }
                'T' -> {
                    val n = numbers(2)
                    val c =
                        if (lastControl != null && (lastCommand in "QqTt")) {
                            SvgPoint(2f * pos.x - lastControl!!.x, 2f * pos.y - lastControl!!.y)
                        } else {
                            pos
                        }
                    val end = point(n[0], n[1])
                    flattenQuadratic(pos, c, end, curveSegments, current)
                    pos = end
                    lastControl = c
                }
                'A' -> {
                    val n = numbers(7)
                    val end = point(n[5], n[6])
                    flattenArc(pos, abs(n[0]), abs(n[1]), n[2], n[3] != 0f, n[4] != 0f, end, curveSegments, current)
                    pos = end
                    lastControl = null
                }
                'Z' -> {
                    closed = true
                    pos = start
                    flush()
                    lastControl = null
                }
                else -> throw ImportException("unsupported SVG path command: $command")
            }
            lastCommand = command
        }
        flush()
        return subpaths
    }

    private fun tokenize(d: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < d.length) {
            val c = d[i]
            when {
                c.isWhitespace() || c == ',' -> i++
                c.isLetter() -> {
                    out.add(c.toString())
                    i++
                }
                else -> {
                    val start = i
                    if (c == '+' || c == '-') i++
                    var seenDot = false
                    while (i < d.length && (d[i].isDigit() || d[i] == '.')) {
                        if (d[i] == '.') {
                            if (seenDot) break
                            seenDot = true
                        }
                        i++
                    }
                    if (i < d.length && (d[i] == 'e' || d[i] == 'E')) {
                        i++
                        if (i < d.length && (d[i] == '+' || d[i] == '-')) i++
                        while (i < d.length && d[i].isDigit()) i++
                    }
                    require(i > start) { "bad SVG path character: '$c'" }
                    out.add(d.substring(start, i))
                }
            }
        }
        return out
    }

    private fun flattenCubic(
        p0: SvgPoint,
        p1: SvgPoint,
        p2: SvgPoint,
        p3: SvgPoint,
        segments: Int,
        out: MutableList<SvgPoint>,
    ) {
        for (s in 1..segments) {
            val t = s.toFloat() / segments
            val u = 1f - t
            val x = u * u * u * p0.x + 3f * u * u * t * p1.x + 3f * u * t * t * p2.x + t * t * t * p3.x
            val y = u * u * u * p0.y + 3f * u * u * t * p1.y + 3f * u * t * t * p2.y + t * t * t * p3.y
            out.add(SvgPoint(x, y))
        }
    }

    private fun flattenQuadratic(
        p0: SvgPoint,
        p1: SvgPoint,
        p2: SvgPoint,
        segments: Int,
        out: MutableList<SvgPoint>,
    ) {
        for (s in 1..segments) {
            val t = s.toFloat() / segments
            val u = 1f - t
            out.add(
                SvgPoint(
                    u * u * p0.x + 2f * u * t * p1.x + t * t * p2.x,
                    u * u * p0.y + 2f * u * t * p1.y + t * t * p2.y,
                ),
            )
        }
    }

    private fun flattenArc(
        from: SvgPoint,
        rxIn: Float,
        ryIn: Float,
        xAxisRotationDeg: Float,
        largeArc: Boolean,
        sweep: Boolean,
        to: SvgPoint,
        segments: Int,
        out: MutableList<SvgPoint>,
    ) {
        if (rxIn == 0f || ryIn == 0f || from == to) {
            out.add(to)
            return
        }
        var rx = rxIn
        var ry = ryIn
        val phi = Math.toRadians(xAxisRotationDeg.toDouble())
        val cosPhi = cos(phi).toFloat()
        val sinPhi = sin(phi).toFloat()
        val dx = (from.x - to.x) / 2f
        val dy = (from.y - to.y) / 2f
        val x1p = cosPhi * dx + sinPhi * dy
        val y1p = -sinPhi * dx + cosPhi * dy
        val lambda = (x1p * x1p) / (rx * rx) + (y1p * y1p) / (ry * ry)
        if (lambda > 1f) {
            val scale = sqrt(lambda)
            rx *= scale
            ry *= scale
        }
        val numerator = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
        val denominator = rx * rx * y1p * y1p + ry * ry * x1p * x1p
        var factor = sqrt(max(0f, numerator / max(denominator, 1e-12f)))
        if (largeArc == sweep) factor = -factor
        val cxp = factor * rx * y1p / ry
        val cyp = -factor * ry * x1p / rx
        val cx = cosPhi * cxp - sinPhi * cyp + (from.x + to.x) / 2f
        val cy = sinPhi * cxp + cosPhi * cyp + (from.y + to.y) / 2f

        fun angle(
            ux: Float,
            uy: Float,
            vx: Float,
            vy: Float,
        ): Float {
            val dot = (ux * vx + uy * vy) / (sqrt(ux * ux + uy * uy) * sqrt(vx * vx + vy * vy))
            var a = kotlin.math.acos(dot.coerceIn(-1f, 1f))
            if (ux * vy - uy * vx < 0f) a = -a
            return a
        }
        val startAngle = angle(1f, 0f, (x1p - cxp) / rx, (y1p - cyp) / ry)
        var delta = angle((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
        val twoPi = 2f * Math.PI.toFloat()
        if (!sweep && delta > 0f) delta -= twoPi
        if (sweep && delta < 0f) delta += twoPi
        val steps = max(2, (segments * abs(delta) / (Math.PI.toFloat() / 2f)).toInt())
        for (s in 1..steps) {
            val theta = startAngle + delta * (s.toFloat() / steps)
            val ex = rx * cos(theta)
            val ey = ry * sin(theta)
            out.add(SvgPoint(cx + cosPhi * ex - sinPhi * ey, cy + sinPhi * ex + cosPhi * ey))
        }
    }
}

// ------------------------------------------------------------- bitmap font

public data class BitmapGlyph(
    public val id: Int,
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
    public val xOffset: Int,
    public val yOffset: Int,
    public val xAdvance: Int,
    public val page: Int = 0,
)

public data class PlacedGlyph(
    public val glyph: BitmapGlyph,
    public val x: Float,
    public val y: Float,
    public val u0: Float,
    public val v0: Float,
    public val u1: Float,
    public val v1: Float,
)

public data class TextLayout(
    public val glyphs: List<PlacedGlyph>,
    public val width: Float,
    public val height: Float,
    public val lineCount: Int,
)

/**
 * BMFont text-format (`.fnt`) bitmap font: glyph metrics, kerning pairs,
 * page list, and layout with word wrap, alignment and scaling. The atlas
 * image itself is loaded by the image pipeline; this is metrics only.
 */
public class BitmapFont(
    public val face: String,
    public val size: Int,
    public val lineHeight: Int,
    public val base: Int,
    public val scaleW: Int,
    public val scaleH: Int,
    public val pages: List<String>,
    private val glyphs: Map<Int, BitmapGlyph>,
    private val kerning: Map<Pair<Int, Int>, Int>,
) {
    public val glyphCount: Int get() = glyphs.size

    public fun glyph(codePoint: Int): BitmapGlyph? = glyphs[codePoint]

    public fun kerningBetween(
        first: Int,
        second: Int,
    ): Int = kerning[first to second] ?: 0

    public fun measure(
        text: String,
        scale: Float = 1f,
    ): Float {
        var width = 0f
        var previous = -1
        for (c in text) {
            if (c == '\n') continue
            val glyph = glyphs[c.code] ?: glyphs['?'.code] ?: continue
            if (previous >= 0) width += kerningBetween(previous, c.code)
            width += glyph.xAdvance
            previous = c.code
        }
        return width * scale
    }

    /**
     * Lays out [text] with optional word wrap at [maxWidth] (in scaled
     * pixels) and horizontal alignment 0=left, 0.5=center, 1=right.
     */
    public fun layout(
        text: String,
        scale: Float = 1f,
        maxWidth: Float = Float.POSITIVE_INFINITY,
        align: Float = 0f,
    ): TextLayout {
        require(scale > 0f) { "scale must be positive" }
        val lines = wrapLines(text, scale, maxWidth)
        val placed = mutableListOf<PlacedGlyph>()
        var maxLineWidth = 0f
        for ((lineIndex, line) in lines.withIndex()) {
            val lineWidth = measure(line, scale)
            maxLineWidth = max(maxLineWidth, lineWidth)
            var cursorX = if (maxWidth.isFinite()) (maxWidth - lineWidth) * align.coerceIn(0f, 1f) else 0f
            val cursorY = lineIndex * lineHeight * scale
            var previous = -1
            for (c in line) {
                val glyph = glyphs[c.code] ?: glyphs['?'.code] ?: continue
                if (previous >= 0) cursorX += kerningBetween(previous, c.code) * scale
                placed.add(
                    PlacedGlyph(
                        glyph = glyph,
                        x = cursorX + glyph.xOffset * scale,
                        y = cursorY + glyph.yOffset * scale,
                        u0 = if (scaleW > 0) glyph.x.toFloat() / scaleW else 0f,
                        v0 = if (scaleH > 0) glyph.y.toFloat() / scaleH else 0f,
                        u1 = if (scaleW > 0) (glyph.x + glyph.width).toFloat() / scaleW else 0f,
                        v1 = if (scaleH > 0) (glyph.y + glyph.height).toFloat() / scaleH else 0f,
                    ),
                )
                cursorX += glyph.xAdvance * scale
                previous = c.code
            }
        }
        return TextLayout(placed, maxLineWidth, lines.size * lineHeight * scale, lines.size)
    }

    private fun wrapLines(
        text: String,
        scale: Float,
        maxWidth: Float,
    ): List<String> {
        val out = mutableListOf<String>()
        for (paragraph in text.split("\n")) {
            if (!maxWidth.isFinite() || measure(paragraph, scale) <= maxWidth) {
                out.add(paragraph)
                continue
            }
            var current = ""
            for (word in paragraph.split(" ")) {
                val candidate = if (current.isEmpty()) word else "$current $word"
                if (measure(candidate, scale) <= maxWidth || current.isEmpty()) {
                    current = candidate
                } else {
                    out.add(current)
                    current = word
                }
            }
            out.add(current)
        }
        return out.ifEmpty { listOf("") }
    }

    public companion object {
        @Suppress("CyclomaticComplexMethod") // BMFont key dispatch table.
        public fun parse(text: String): BitmapFont {
            var face = ""
            var size = 0
            var lineHeight = 0
            var base = 0
            var scaleW = 0
            var scaleH = 0
            val pages = mutableListOf<String>()
            val glyphs = LinkedHashMap<Int, BitmapGlyph>()
            val kerning = HashMap<Pair<Int, Int>, Int>()
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                val fields = parseFields(line)
                when (line.substringBefore(' ')) {
                    "info" -> {
                        face = fields["face"] ?: ""
                        size = fields["size"]?.toIntOrNull() ?: 0
                    }
                    "common" -> {
                        lineHeight = fields["lineHeight"]?.toIntOrNull() ?: 0
                        base = fields["base"]?.toIntOrNull() ?: 0
                        scaleW = fields["scaleW"]?.toIntOrNull() ?: 0
                        scaleH = fields["scaleH"]?.toIntOrNull() ?: 0
                    }
                    "page" -> pages.add(fields["file"] ?: "")
                    "char" -> {
                        val id = fields["id"]?.toIntOrNull() ?: continue
                        glyphs[id] =
                            BitmapGlyph(
                                id = id,
                                x = fields["x"]?.toIntOrNull() ?: 0,
                                y = fields["y"]?.toIntOrNull() ?: 0,
                                width = fields["width"]?.toIntOrNull() ?: 0,
                                height = fields["height"]?.toIntOrNull() ?: 0,
                                xOffset = fields["xoffset"]?.toIntOrNull() ?: 0,
                                yOffset = fields["yoffset"]?.toIntOrNull() ?: 0,
                                xAdvance = fields["xadvance"]?.toIntOrNull() ?: 0,
                                page = fields["page"]?.toIntOrNull() ?: 0,
                            )
                    }
                    "kerning" -> {
                        val first = fields["first"]?.toIntOrNull()
                        val second = fields["second"]?.toIntOrNull()
                        val amount = fields["amount"]?.toIntOrNull()
                        if (first != null && second != null && amount != null) {
                            kerning[first to second] = amount
                        }
                    }
                }
            }
            require(glyphs.isNotEmpty()) { "BMFont has no char entries" }
            return BitmapFont(face, size, lineHeight, base, scaleW, scaleH, pages, glyphs, kerning)
        }

        private fun parseFields(line: String): Map<String, String> {
            val out = HashMap<String, String>()
            val pattern = Regex("""(\w+)=("[^"]*"|\S+)""")
            for (match in pattern.findAll(line)) {
                out[match.groupValues[1]] = match.groupValues[2].trim('"')
            }
            return out
        }
    }
}

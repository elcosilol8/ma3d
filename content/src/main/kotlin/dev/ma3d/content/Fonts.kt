package dev.ma3d.content

import dev.ma3d.assets.BinaryReader
import dev.ma3d.math.Vec2

/**
 * TrueType/OpenType font reader: sfnt table directory, head/maxp/hhea/hmtx
 * metrics, cmap formats 4 and 12, glyf simple and composite outlines, name
 * table. Outlines are returned as quadratic contours ready for rasterization
 * or SDF generation.
 */
public data class GlyphPoint(
    public val position: Vec2,
    public val onCurve: Boolean,
)

public class GlyphOutline(
    public val contours: List<List<GlyphPoint>>,
    public val advanceWidth: Int,
    public val leftSideBearing: Int,
) {
    public val isEmpty: Boolean get() = contours.isEmpty()

    /** Flattens quadratic contours into polylines (closed, first point not repeated). */
    public fun flatten(segmentsPerCurve: Int = 8): List<List<Vec2>> {
        require(segmentsPerCurve >= 1) { "segmentsPerCurve must be >= 1" }
        return contours.map { contour -> flattenContour(contour, segmentsPerCurve) }
    }

    private fun flattenContour(
        contour: List<GlyphPoint>,
        segments: Int,
    ): List<Vec2> {
        if (contour.isEmpty()) return emptyList()
        val expanded = mutableListOf<GlyphPoint>()
        for (i in contour.indices) {
            val current = contour[i]
            val next = contour[(i + 1) % contour.size]
            expanded.add(current)
            if (!current.onCurve && !next.onCurve) {
                val midpoint = (current.position + next.position) * 0.5f
                expanded.add(GlyphPoint(midpoint, true))
            }
        }
        var startIndex = expanded.indexOfFirst { it.onCurve }
        if (startIndex < 0) {
            val midpoint = (expanded[0].position + expanded[expanded.size - 1].position) * 0.5f
            expanded.add(0, GlyphPoint(midpoint, true))
            startIndex = 0
        }
        val rotated = expanded.subList(startIndex, expanded.size) + expanded.subList(0, startIndex)
        val result = mutableListOf<Vec2>()
        var currentPoint = rotated[0].position
        result.add(currentPoint)
        var i = 1
        while (i < rotated.size) {
            val point = rotated[i]
            if (point.onCurve) {
                result.add(point.position)
                currentPoint = point.position
                i++
            } else {
                val end = if (i + 1 < rotated.size) rotated[i + 1].position else rotated[0].position
                for (segment in 1..segments) {
                    val t = segment.toFloat() / segments
                    val inverse = 1f - t
                    val interpolated =
                        currentPoint * (inverse * inverse) +
                            point.position * (2f * inverse * t) +
                            end * (t * t)
                    result.add(interpolated)
                }
                currentPoint = end
                i += 2
            }
        }
        if (result.size > 1 && result[result.size - 1] == result[0]) {
            result.removeAt(result.size - 1)
        }
        return result
    }
}

public class TrueTypeFont private constructor(
    private val bytes: ByteArray,
    private val tables: Map<String, Pair<Int, Int>>,
    public val unitsPerEm: Int,
    public val glyphCount: Int,
    public val ascender: Int,
    public val descender: Int,
    public val lineGap: Int,
    private val advanceWidths: IntArray,
    private val leftSideBearings: IntArray,
    private val cmapFormat4Offset: Int,
    private val cmapFormat12Offset: Int,
    private val locaOffsets: IntArray,
    public val familyName: String?,
    public val fullName: String?,
) {
    public fun glyphIndex(codePoint: Int): Int {
        if (cmapFormat12Offset >= 0) {
            val reader = BinaryReader(bytes, cmapFormat12Offset)
            reader.skip(12)
            val groupCount = reader.readIntBE()
            var low = 0
            var high = groupCount - 1
            while (low <= high) {
                val mid = (low + high) / 2
                val groupReader = BinaryReader(bytes, cmapFormat12Offset + 16 + mid * 12)
                val startChar = groupReader.readIntBE()
                val endChar = groupReader.readIntBE()
                val startGlyph = groupReader.readIntBE()
                when {
                    codePoint < startChar -> high = mid - 1
                    codePoint > endChar -> low = mid + 1
                    else -> return startGlyph + (codePoint - startChar)
                }
            }
            return 0
        }
        if (cmapFormat4Offset < 0) return 0
        if (codePoint > 0xFFFF) return 0
        val reader = BinaryReader(bytes, cmapFormat4Offset)
        reader.skip(6)
        val segmentCount = reader.readShortBE() / 2
        val endCodesOffset = cmapFormat4Offset + 14
        var segment = -1
        for (i in 0 until segmentCount) {
            val endCode = BinaryReader(bytes, endCodesOffset + i * 2).readShortBE()
            if (codePoint <= endCode) {
                segment = i
                break
            }
        }
        if (segment < 0) return 0
        val startCodesOffset = endCodesOffset + segmentCount * 2 + 2
        val startCode = BinaryReader(bytes, startCodesOffset + segment * 2).readShortBE()
        if (codePoint < startCode) return 0
        val idDeltasOffset = startCodesOffset + segmentCount * 2
        val idDelta = BinaryReader(bytes, idDeltasOffset + segment * 2).readShortBE()
        val signedDelta = if (idDelta >= 0x8000) idDelta - 0x10000 else idDelta
        val idRangeOffsetsOffset = idDeltasOffset + segmentCount * 2
        val idRangeOffset =
            BinaryReader(
                bytes,
                idRangeOffsetsOffset + segment * 2,
            ).readShortBE()
        if (idRangeOffset == 0) {
            return (codePoint + signedDelta) and 0xFFFF
        }
        val glyphIndexOffset =
            idRangeOffsetsOffset + segment * 2 + idRangeOffset +
                (codePoint - startCode) * 2
        if (glyphIndexOffset + 2 > bytes.size) return 0
        val glyphIndex = BinaryReader(bytes, glyphIndexOffset).readShortBE()
        return if (glyphIndex == 0) 0 else (glyphIndex + signedDelta) and 0xFFFF
    }

    public fun advanceWidth(glyphIndex: Int): Int = advanceWidths.getOrElse(glyphIndex) { advanceWidths.lastOrNull() ?: unitsPerEm }

    public fun outline(glyphIndex: Int): GlyphOutline {
        require(glyphIndex in 0 until glyphCount) { "glyph index out of range" }
        val advance = advanceWidth(glyphIndex)
        val bearing = leftSideBearings.getOrElse(glyphIndex) { 0 }
        val glyfTable = tables["glyf"] ?: return GlyphOutline(emptyList(), advance, bearing)
        if (glyphIndex + 1 >= locaOffsets.size) return GlyphOutline(emptyList(), advance, bearing)
        val glyphStart = locaOffsets[glyphIndex]
        val glyphEnd = locaOffsets[glyphIndex + 1]
        if (glyphStart == glyphEnd) return GlyphOutline(emptyList(), advance, bearing)
        val contours = readGlyph(glyfTable.first + glyphStart, depth = 0)
        return GlyphOutline(contours, advance, bearing)
    }

    public fun outlineForCodePoint(codePoint: Int): GlyphOutline = outline(glyphIndex(codePoint))

    private fun readGlyph(
        offset: Int,
        depth: Int,
    ): List<List<GlyphPoint>> {
        require(depth <= 4) { "composite glyph nesting too deep" }
        val reader = BinaryReader(bytes, offset)
        val contourCount = reader.readSignedShortBE()
        reader.skip(8)
        if (contourCount >= 0) return readSimpleGlyph(reader, contourCount)
        return readCompositeGlyph(reader, depth)
    }

    private fun readSimpleGlyph(
        reader: BinaryReader,
        contourCount: Int,
    ): List<List<GlyphPoint>> {
        val endPoints = IntArray(contourCount) { reader.readShortBE() }
        val instructionLength = reader.readShortBE()
        reader.skip(instructionLength)
        val pointCount = if (contourCount == 0) 0 else endPoints[contourCount - 1] + 1
        val flags = IntArray(pointCount)
        var flagIndex = 0
        while (flagIndex < pointCount) {
            val flag = reader.readByte()
            flags[flagIndex++] = flag
            if (flag and 0x08 != 0) {
                val repeat = reader.readByte()
                repeat(repeat) {
                    if (flagIndex < pointCount) flags[flagIndex++] = flag
                }
            }
        }
        val xs = IntArray(pointCount)
        var x = 0
        for (i in 0 until pointCount) {
            val flag = flags[i]
            when {
                flag and 0x02 != 0 -> {
                    val delta = reader.readByte()
                    x += if (flag and 0x10 != 0) delta else -delta
                }
                flag and 0x10 == 0 -> x += reader.readSignedShortBE()
            }
            xs[i] = x
        }
        val ys = IntArray(pointCount)
        var y = 0
        for (i in 0 until pointCount) {
            val flag = flags[i]
            when {
                flag and 0x04 != 0 -> {
                    val delta = reader.readByte()
                    y += if (flag and 0x20 != 0) delta else -delta
                }
                flag and 0x20 == 0 -> y += reader.readSignedShortBE()
            }
            ys[i] = y
        }
        val contours = mutableListOf<List<GlyphPoint>>()
        var start = 0
        for (contour in 0 until contourCount) {
            val end = endPoints[contour]
            val points =
                (start..end).map { index ->
                    GlyphPoint(
                        Vec2(xs[index].toFloat(), ys[index].toFloat()),
                        flags[index] and 0x01 != 0,
                    )
                }
            contours.add(points)
            start = end + 1
        }
        return contours
    }

    private fun readCompositeGlyph(
        reader: BinaryReader,
        depth: Int,
    ): List<List<GlyphPoint>> {
        val contours = mutableListOf<List<GlyphPoint>>()
        var flags: Int
        do {
            flags = reader.readShortBE()
            val componentGlyph = reader.readShortBE()
            val arg1: Int
            val arg2: Int
            if (flags and 0x0001 != 0) {
                arg1 = reader.readSignedShortBE()
                arg2 = reader.readSignedShortBE()
            } else {
                arg1 = reader.readSignedByte()
                arg2 = reader.readSignedByte()
            }
            var scaleX = 1f
            var scaleY = 1f
            var scale01 = 0f
            var scale10 = 0f
            when {
                flags and 0x0008 != 0 -> {
                    val scale = reader.readSignedShortBE() / 16384f
                    scaleX = scale
                    scaleY = scale
                }
                flags and 0x0040 != 0 -> {
                    scaleX = reader.readSignedShortBE() / 16384f
                    scaleY = reader.readSignedShortBE() / 16384f
                }
                flags and 0x0080 != 0 -> {
                    scaleX = reader.readSignedShortBE() / 16384f
                    scale01 = reader.readSignedShortBE() / 16384f
                    scale10 = reader.readSignedShortBE() / 16384f
                    scaleY = reader.readSignedShortBE() / 16384f
                }
            }
            val glyfTable = tables.getValue("glyf")
            val componentContours =
                readGlyph(
                    glyfTable.first + locaOffsets[componentGlyph],
                    depth + 1,
                )
            val offsetX = if (flags and 0x0002 != 0) arg1.toFloat() else 0f
            val offsetY = if (flags and 0x0002 != 0) arg2.toFloat() else 0f
            for (contour in componentContours) {
                contours.add(
                    contour.map { point ->
                        GlyphPoint(
                            Vec2(
                                point.position.x * scaleX + point.position.y * scale01 + offsetX,
                                point.position.x * scale10 + point.position.y * scaleY + offsetY,
                            ),
                            point.onCurve,
                        )
                    },
                )
            }
        } while (flags and 0x0020 != 0)
        return contours
    }

    /** Kerning from the kern table (format 0), in font units. */
    public fun kerning(
        leftGlyph: Int,
        rightGlyph: Int,
    ): Int {
        val kernTable = tables["kern"] ?: return 0
        val reader = BinaryReader(bytes, kernTable.first)
        reader.skip(2)
        val subtableCount = reader.readShortBE()
        var offset = kernTable.first + 4
        repeat(subtableCount) {
            val subReader = BinaryReader(bytes, offset)
            subReader.skip(2)
            val length = subReader.readShortBE()
            val coverage = subReader.readShortBE()
            if (coverage and 0xFF == 0) {
                val pairCount = subReader.readShortBE()
                subReader.skip(6)
                var low = 0
                var high = pairCount - 1
                val target = (leftGlyph shl 16) or rightGlyph
                while (low <= high) {
                    val mid = (low + high) / 2
                    val pairReader = BinaryReader(bytes, subReader.offset + mid * 6)
                    val left = pairReader.readShortBE()
                    val right = pairReader.readShortBE()
                    val value = pairReader.readSignedShortBE()
                    val key = (left shl 16) or right
                    when {
                        target < key -> high = mid - 1
                        target > key -> low = mid + 1
                        else -> return value
                    }
                }
            }
            offset += length
        }
        return 0
    }

    public companion object {
        public fun parse(bytes: ByteArray): TrueTypeFont {
            if (bytes.size < 12) throw ImportException("font file too small")
            val reader = BinaryReader(bytes)
            val scalerType = reader.readBytes(4).decodeToString()
            val isCollection = scalerType == "ttcf"
            var tableDirectoryOffset = 0
            if (isCollection) {
                reader.skip(8)
                tableDirectoryOffset = reader.readIntBE()
            }
            val directoryReader = BinaryReader(bytes, tableDirectoryOffset)
            directoryReader.skip(4)
            val tableCount = directoryReader.readShortBE()
            directoryReader.skip(6)
            val tables = mutableMapOf<String, Pair<Int, Int>>()
            repeat(tableCount) {
                val tag = directoryReader.readBytes(4).decodeToString()
                directoryReader.skip(4)
                val offset = directoryReader.readIntBE()
                val length = directoryReader.readIntBE()
                tables[tag] = offset to length
            }

            fun tableReader(tag: String): BinaryReader {
                val table = tables[tag] ?: throw ImportException("font missing $tag table")
                return BinaryReader(bytes, table.first)
            }
            val head = tableReader("head")
            head.skip(18)
            val unitsPerEm = head.readShortBE()
            head.skip(30)
            val indexToLocFormat = head.readSignedShortBE()
            val maxp = tableReader("maxp")
            maxp.skip(4)
            val glyphCount = maxp.readShortBE()
            val hhea = tableReader("hhea")
            hhea.skip(4)
            val ascender = hhea.readSignedShortBE()
            val descender = hhea.readSignedShortBE()
            val lineGap = hhea.readSignedShortBE()
            hhea.skip(24)
            val horizontalMetricsCount = hhea.readShortBE()
            val hmtx = tableReader("hmtx")
            val advanceWidths = IntArray(glyphCount)
            val leftSideBearings = IntArray(glyphCount)
            var lastAdvance = unitsPerEm
            for (i in 0 until glyphCount) {
                if (i < horizontalMetricsCount) {
                    lastAdvance = hmtx.readShortBE()
                    leftSideBearings[i] = hmtx.readSignedShortBE()
                } else {
                    leftSideBearings[i] = hmtx.readSignedShortBE()
                }
                advanceWidths[i] = lastAdvance
            }
            var cmapFormat4Offset = -1
            var cmapFormat12Offset = -1
            val cmapTable = tables["cmap"]
            if (cmapTable != null) {
                val cmapReader = BinaryReader(bytes, cmapTable.first)
                cmapReader.skip(2)
                val subtableCount = cmapReader.readShortBE()
                var bestScore = -1
                repeat(subtableCount) {
                    val platformId = cmapReader.readShortBE()
                    val encodingId = cmapReader.readShortBE()
                    val subtableOffset = cmapReader.readIntBE()
                    val absoluteOffset = cmapTable.first + subtableOffset
                    if (absoluteOffset + 2 <= bytes.size) {
                        val format = BinaryReader(bytes, absoluteOffset).readShortBE()
                        val score =
                            when {
                                platformId == 3 && encodingId == 10 -> 4
                                platformId == 0 -> 3
                                platformId == 3 && encodingId == 1 -> 2
                                else -> 1
                            }
                        if (format == 12 && score >= bestScore) {
                            cmapFormat12Offset = absoluteOffset
                            bestScore = score
                        } else if (format == 4 && cmapFormat12Offset < 0 && score >= bestScore) {
                            cmapFormat4Offset = absoluteOffset
                            bestScore = score
                        }
                    }
                }
            }
            val locaOffsets = IntArray(glyphCount + 1)
            val locaTable = tables["loca"]
            if (locaTable != null) {
                val locaReader = BinaryReader(bytes, locaTable.first)
                for (i in 0..glyphCount) {
                    locaOffsets[i] =
                        if (indexToLocFormat == 0) {
                            locaReader.readShortBE() * 2
                        } else {
                            locaReader.readIntBE()
                        }
                }
            }
            var familyName: String? = null
            var fullName: String? = null
            val nameTable = tables["name"]
            if (nameTable != null) {
                val nameReader = BinaryReader(bytes, nameTable.first)
                nameReader.skip(2)
                val recordCount = nameReader.readShortBE()
                val storageOffset = nameReader.readShortBE()
                repeat(recordCount) {
                    val platformId = nameReader.readShortBE()
                    nameReader.skip(4)
                    val nameId = nameReader.readShortBE()
                    val length = nameReader.readShortBE()
                    val offset = nameReader.readShortBE()
                    if (nameId == 1 || nameId == 4) {
                        val stringOffset = nameTable.first + storageOffset + offset
                        if (stringOffset + length <= bytes.size) {
                            val raw = bytes.copyOfRange(stringOffset, stringOffset + length)
                            val value =
                                if (platformId == 3 || platformId == 0) {
                                    dev.ma3d.assets.Encodings
                                        .utf16Decode(raw, littleEndian = false)
                                } else {
                                    raw.decodeToString()
                                }
                            if (nameId == 1 && familyName == null) familyName = value
                            if (nameId == 4 && fullName == null) fullName = value
                        }
                    }
                }
            }
            return TrueTypeFont(
                bytes = bytes,
                tables = tables,
                unitsPerEm = unitsPerEm,
                glyphCount = glyphCount,
                ascender = ascender,
                descender = descender,
                lineGap = lineGap,
                advanceWidths = advanceWidths,
                leftSideBearings = leftSideBearings,
                cmapFormat4Offset = cmapFormat4Offset,
                cmapFormat12Offset = cmapFormat12Offset,
                locaOffsets = locaOffsets,
                familyName = familyName,
                fullName = fullName,
            )
        }
    }
}

private fun BinaryReader.readSignedShortBE(): Int {
    val value = readShortBE()
    return if (value >= 0x8000) value - 0x10000 else value
}

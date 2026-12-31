package dev.ma3d.content

import dev.ma3d.math.Vec3
import kotlin.math.pow

/*
 * Importers the pipeline was missing after the wave-3 review. Existing
 * coverage: OBJ/MTL, STL, PLY, glTF, FBX-ASCII, USD-ASCII, SVG, PNG, BMP,
 * TGA, Netpbm, WAV, MIDI, TTF, CSV/XML/INI/TOML/JSON, ZIP. This file adds
 * the formats a real asset drop still hits:
 * - QOI (Quite OK Image): lossless, trivially fast, common in tooling.
 * - Radiance HDR (.hdr / RGBE): the classic environment-map format.
 * - OFF meshes: geometry-processing interchange.
 * - .cube LUTs: colour-grading look-up tables for post-processing.
 * - SRT / WebVTT subtitles: cutscene and accessibility text.
 * - DDS headers: describe (not decode) block-compressed textures so the
 *   cook step can validate dimensions/mips before handing bytes to the GPU.
 *
 * Every parser validates its magic/structure and raises [ImportException]
 * with a specific reason; nothing is silently repaired.
 */

/** QOI colour space tag (header byte 12). */
public enum class QoiColorSpace {
    SRGB,
    LINEAR,
}

/**
 * QOI codec (spec: qoiformat.org). Encoder emits the canonical op stream
 * (INDEX/DIFF/LUMA/RUN/RGB/RGBA) so output is byte-deterministic for a
 * given image; decoder accepts any spec-valid stream.
 */
public object QoiCodec {
    private val MAGIC: ByteArray = byteArrayOf('q'.code.toByte(), 'o'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte())
    private val END_MARKER: ByteArray = byteArrayOf(0, 0, 0, 0, 0, 0, 0, 1)

    /** Encodes [texture] as QOI bytes. */
    public fun encode(
        texture: TextureData,
        colorSpace: QoiColorSpace = QoiColorSpace.SRGB,
    ): ByteArray {
        val out = mutableListOf<Byte>()

        fun emit(byte: Int) {
            out.add(byte.toByte())
        }
        for (byte in MAGIC) emit(byte.toInt())
        emit(texture.width ushr 24)
        emit(texture.width ushr 16)
        emit(texture.width ushr 8)
        emit(texture.width)
        emit(texture.height ushr 24)
        emit(texture.height ushr 16)
        emit(texture.height ushr 8)
        emit(texture.height)
        emit(4) // channels: RGBA
        emit(if (colorSpace == QoiColorSpace.SRGB) 0 else 1)

        val index = Array(64) { intArrayOf(0, 0, 0, 0) }
        var pr = 0
        var pg = 0
        var pb = 0
        var pa = 255
        var run = 0
        val pixelCount = texture.width * texture.height
        for (pixel in 0 until pixelCount) {
            val offset = pixel * 4
            val r = texture.rgba[offset].toInt() and 0xFF
            val g = texture.rgba[offset + 1].toInt() and 0xFF
            val b = texture.rgba[offset + 2].toInt() and 0xFF
            val a = texture.rgba[offset + 3].toInt() and 0xFF
            val last = pixel == pixelCount - 1
            if (r == pr && g == pg && b == pb && a == pa) {
                run++
                if (run == 62 || last) {
                    emit(0xC0 or (run - 1))
                    run = 0
                }
                continue
            }
            if (run > 0) {
                emit(0xC0 or (run - 1))
                run = 0
            }
            val hash = (r * 3 + g * 5 + b * 7 + a * 11) % 64
            val cached = index[hash]
            if (cached[0] == r && cached[1] == g && cached[2] == b && cached[3] == a) {
                emit(hash)
            } else {
                index[hash] = intArrayOf(r, g, b, a)
                for (byte in pixelOp(pr, pg, pb, pa, r, g, b, a)) emit(byte)
            }
            pr = r
            pg = g
            pb = b
            pa = a
        }
        for (byte in END_MARKER) emit(byte.toInt())
        return ByteArray(out.size) { out[it] }
    }

    /** Canonical op bytes for one non-run, non-index pixel. */
    private fun pixelOp(
        pr: Int,
        pg: Int,
        pb: Int,
        pa: Int,
        r: Int,
        g: Int,
        b: Int,
        a: Int,
    ): List<Int> {
        if (a != pa) return listOf(0xFF, r, g, b, a)
        val dr = r - pr
        val dg = g - pg
        val db = b - pb
        val drDg = dr - dg
        val dbDg = db - dg
        return when {
            dr in -2..1 && dg in -2..1 && db in -2..1 ->
                listOf(0x40 or ((dr + 2) shl 4) or ((dg + 2) shl 2) or (db + 2))
            dg in -32..31 && drDg in -8..7 && dbDg in -8..7 ->
                listOf(0x80 or (dg + 32), ((drDg + 8) shl 4) or (dbDg + 8))
            else -> listOf(0xFE, r, g, b)
        }
    }

    /** Decoded QOI image plus its header tags. */
    public data class Decoded(
        public val texture: TextureData,
        public val channels: Int,
        public val colorSpace: QoiColorSpace,
    )

    private fun parseHeaderTags(bytes: ByteArray): Pair<Int, QoiColorSpace> {
        val channels = bytes[12].toInt() and 0xFF
        if (channels != 3 && channels != 4) {
            throw ImportException("QOI channels must be 3 or 4, was $channels")
        }
        val colorSpace =
            when (bytes[13].toInt() and 0xFF) {
                0 -> QoiColorSpace.SRGB
                1 -> QoiColorSpace.LINEAR
                else -> throw ImportException("QOI colour space byte invalid")
            }
        return channels to colorSpace
    }

    /** Decodes QOI [bytes]; RGB images get alpha 255. */
    public fun decode(bytes: ByteArray): Decoded {
        if (bytes.size < 14 + END_MARKER.size) {
            throw ImportException("QOI too small: ${bytes.size} bytes")
        }
        for (i in MAGIC.indices) {
            if (bytes[i] != MAGIC[i]) throw ImportException("not a QOI file (bad magic)")
        }

        fun u32(offset: Int): Int =
            ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)
        val width = u32(4)
        val height = u32(8)
        if (width <= 0 || height <= 0 || width > 65536 || height > 65536) {
            throw ImportException("QOI dimensions invalid: ${width}x$height")
        }
        val (channels, colorSpace) = parseHeaderTags(bytes)
        val rgba = ByteArray(width * height * 4)
        val index = Array(64) { intArrayOf(0, 0, 0, 0) }
        var r = 0
        var g = 0
        var b = 0
        var a = 255
        var run = 0
        var pos = 14
        val limit = bytes.size - END_MARKER.size
        for (pixel in 0 until width * height) {
            if (run > 0) {
                run--
            } else {
                if (pos >= limit) throw ImportException("QOI stream ended early at pixel $pixel")
                val tag = bytes[pos].toInt() and 0xFF
                pos++
                when {
                    tag == 0xFE -> {
                        if (pos + 3 > limit) throw ImportException("QOI RGB op truncated")
                        r = bytes[pos].toInt() and 0xFF
                        g = bytes[pos + 1].toInt() and 0xFF
                        b = bytes[pos + 2].toInt() and 0xFF
                        pos += 3
                    }
                    tag == 0xFF -> {
                        if (pos + 4 > limit) throw ImportException("QOI RGBA op truncated")
                        r = bytes[pos].toInt() and 0xFF
                        g = bytes[pos + 1].toInt() and 0xFF
                        b = bytes[pos + 2].toInt() and 0xFF
                        a = bytes[pos + 3].toInt() and 0xFF
                        pos += 4
                    }
                    tag and 0xC0 == 0x00 -> {
                        val cached = index[tag and 0x3F]
                        r = cached[0]
                        g = cached[1]
                        b = cached[2]
                        a = cached[3]
                    }
                    tag and 0xC0 == 0x40 -> {
                        r = (r + (((tag shr 4) and 0x03) - 2)) and 0xFF
                        g = (g + (((tag shr 2) and 0x03) - 2)) and 0xFF
                        b = (b + ((tag and 0x03) - 2)) and 0xFF
                    }
                    tag and 0xC0 == 0x80 -> {
                        if (pos >= limit) throw ImportException("QOI LUMA op truncated")
                        val second = bytes[pos].toInt() and 0xFF
                        pos++
                        val dg = (tag and 0x3F) - 32
                        r = (r + dg + (((second shr 4) and 0x0F) - 8)) and 0xFF
                        g = (g + dg) and 0xFF
                        b = (b + dg + ((second and 0x0F) - 8)) and 0xFF
                    }
                    else -> run = tag and 0x3F
                }
                val hash = (r * 3 + g * 5 + b * 7 + a * 11) % 64
                index[hash] = intArrayOf(r, g, b, a)
            }
            val offset = pixel * 4
            rgba[offset] = r.toByte()
            rgba[offset + 1] = g.toByte()
            rgba[offset + 2] = b.toByte()
            rgba[offset + 3] = a.toByte()
        }
        return Decoded(TextureData(width, height, rgba), channels, colorSpace)
    }
}

/** Floating-point RGB image (linear), row-major, 3 floats per texel. */
public class HdrImage(
    public val width: Int,
    public val height: Int,
    public val rgb: FloatArray,
) {
    init {
        require(width > 0 && height > 0) { "HDR dimensions must be positive" }
        require(rgb.size == width * height * 3) { "rgb size must be width*height*3" }
    }

    /** Linear RGB at ([x], [y]) as a [Vec3]. */
    public fun texel(
        x: Int,
        y: Int,
    ): Vec3 {
        require(x in 0 until width && y in 0 until height) { "texel ($x,$y) outside ${width}x$height" }
        val offset = (y * width + x) * 3
        return Vec3(rgb[offset], rgb[offset + 1], rgb[offset + 2])
    }

    /** Brightest luminance in the image (exposure reference). */
    public fun maxLuminance(): Float {
        var max = 0f
        var offset = 0
        while (offset < rgb.size) {
            val luminance =
                0.2126f * rgb[offset] + 0.7152f * rgb[offset + 1] + 0.0722f * rgb[offset + 2]
            if (luminance > max) max = luminance
            offset += 3
        }
        return max
    }

    /**
     * Reinhard tone-maps to an 8-bit [TextureData] for previews:
     * `c / (1 + c)` after [exposure] scaling, gamma 1/2.2.
     */
    public fun toneMapped(exposure: Float = 1f): TextureData {
        require(exposure > 0f) { "exposure must be positive" }
        val rgba = ByteArray(width * height * 4)
        for (pixel in 0 until width * height) {
            for (channel in 0 until 3) {
                val linear = rgb[pixel * 3 + channel] * exposure
                val mapped = linear / (1f + linear)
                val gamma = mapped.coerceIn(0f, 1f).pow(1f / 2.2f)
                rgba[pixel * 4 + channel] = (gamma * 255f).toInt().coerceIn(0, 255).toByte()
            }
            rgba[pixel * 4 + 3] = 255.toByte()
        }
        return TextureData(width, height, rgba)
    }
}

/**
 * Radiance HDR (.hdr, RGBE) decoder: header lines, `-Y h +X w` resolution,
 * old flat and new RLE scanlines. Only the standard orientation
 * (`-Y +X`, top row first) is accepted; other orientations raise instead
 * of silently flipping an environment map.
 */
public object RadianceHdrImporter {
    /** Decodes Radiance HDR [bytes] to linear float RGB. */
    public fun decode(bytes: ByteArray): HdrImage {
        val text = bytes.decodeToString()
        val headerEnd = text.indexOf("\n\n")
        if (headerEnd < 0) throw ImportException("HDR header not terminated")
        val header = text.substring(0, headerEnd)
        if (!header.startsWith("#?")) {
            throw ImportException("not a Radiance HDR file (missing #? magic)")
        }
        val formatLine =
            header.lines().firstOrNull { it.startsWith("FORMAT=") }
                ?: throw ImportException("HDR missing FORMAT line")
        if (!formatLine.contains("32-bit_rle_rgbe")) {
            throw ImportException("unsupported HDR format: $formatLine")
        }
        val resolutionStart = headerEnd + 2
        val resolutionEnd = text.indexOf('\n', resolutionStart)
        if (resolutionEnd < 0) throw ImportException("HDR missing resolution line")
        val resolution = text.substring(resolutionStart, resolutionEnd).trim()
        val parts = resolution.split(Regex("\\s+"))
        if (parts.size != 4 || parts[0] != "-Y" || parts[2] != "+X") {
            throw ImportException("unsupported HDR orientation: '$resolution' (need -Y h +X w)")
        }
        val height = parts[1].toIntOrNull() ?: throw ImportException("bad HDR height: ${parts[1]}")
        val width = parts[3].toIntOrNull() ?: throw ImportException("bad HDR width: ${parts[3]}")
        if (width <= 0 || height <= 0) throw ImportException("HDR dimensions invalid: ${width}x$height")
        // Header is ASCII, so char offsets equal byte offsets here.
        var pos = resolutionEnd + 1
        val rgb = FloatArray(width * height * 3)
        val scanline = ByteArray(width * 4)
        for (y in 0 until height) {
            pos = readScanline(bytes, pos, width, scanline)
            for (x in 0 until width) {
                val r = scanline[x * 4].toInt() and 0xFF
                val g = scanline[x * 4 + 1].toInt() and 0xFF
                val b = scanline[x * 4 + 2].toInt() and 0xFF
                val e = scanline[x * 4 + 3].toInt() and 0xFF
                val offset = (y * width + x) * 3
                if (e == 0) {
                    rgb[offset] = 0f
                    rgb[offset + 1] = 0f
                    rgb[offset + 2] = 0f
                } else {
                    val scale = 2.0.pow(e - 136).toFloat()
                    rgb[offset] = r * scale
                    rgb[offset + 1] = g * scale
                    rgb[offset + 2] = b * scale
                }
            }
        }
        return HdrImage(width, height, rgb)
    }

    private fun readScanline(
        bytes: ByteArray,
        start: Int,
        width: Int,
        out: ByteArray,
    ): Int {
        if (width < 8 || width > 0x7FFF) {
            // Flat scanline: width RGBE quads verbatim.
            val needed = width * 4
            if (start + needed > bytes.size) throw ImportException("HDR scanline truncated")
            bytes.copyInto(out, 0, start, start + needed)
            return start + needed
        }
        if (start + 4 > bytes.size) throw ImportException("HDR scanline truncated")
        val marker0 = bytes[start].toInt() and 0xFF
        val marker1 = bytes[start + 1].toInt() and 0xFF
        if (marker0 != 2 || marker1 != 2 || (bytes[start + 2].toInt() and 0x80) != 0) {
            // Old RLE / flat fallback for this scanline.
            val needed = width * 4
            if (start + needed > bytes.size) throw ImportException("HDR scanline truncated")
            bytes.copyInto(out, 0, start, start + needed)
            return start + needed
        }
        val declaredWidth =
            ((bytes[start + 2].toInt() and 0xFF) shl 8) or (bytes[start + 3].toInt() and 0xFF)
        if (declaredWidth != width) {
            throw ImportException("HDR scanline width $declaredWidth != header width $width")
        }
        var pos = start + 4
        for (channel in 0 until 4) {
            var x = 0
            while (x < width) {
                if (pos >= bytes.size) throw ImportException("HDR RLE truncated")
                val count = bytes[pos].toInt() and 0xFF
                pos++
                if (count > 128) {
                    if (pos >= bytes.size) throw ImportException("HDR RLE run truncated")
                    val value = bytes[pos]
                    pos++
                    val runLength = count - 128
                    if (x + runLength > width) throw ImportException("HDR RLE run overflows scanline")
                    for (i in 0 until runLength) {
                        out[(x + i) * 4 + channel] = value
                    }
                    x += runLength
                } else {
                    if (count == 0 || x + count > width || pos + count > bytes.size) {
                        throw ImportException("HDR RLE literal invalid")
                    }
                    for (i in 0 until count) {
                        out[(x + i) * 4 + channel] = bytes[pos + i]
                    }
                    pos += count
                    x += count
                }
            }
        }
        return pos
    }
}

/**
 * OFF mesh importer (Object File Format): `OFF` header, vertex/face counts,
 * vertex lines, face lines (`n i0 i1 …`, fan-triangulated). Comments (`#`)
 * and blank lines are skipped anywhere.
 */
public object OffImporter {
    /** Parses OFF [text] into a [MeshData] with computed smooth normals. */
    public fun parse(text: String): MeshData {
        val lines =
            text
                .lines()
                .map { it.substringBefore('#').trim() }
                .filter { it.isNotEmpty() }
        if (lines.isEmpty()) throw ImportException("empty OFF file")
        var cursor = 0
        val first = lines[cursor++]
        val countsLine =
            when {
                first == "OFF" || first == "STOFF" || first == "NOFF" ->
                    lines.getOrNull(cursor++) ?: throw ImportException("OFF missing counts line")
                first.startsWith("OFF") -> first.removePrefix("OFF").trim()
                else -> throw ImportException("not an OFF file (first line '$first')")
            }
        val counts = countsLine.split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
        if (counts.size < 2) throw ImportException("OFF counts line invalid: '$countsLine'")
        val vertexCount = counts[0]
        val faceCount = counts[1]
        if (vertexCount <= 0 || faceCount < 0) {
            throw ImportException("OFF counts invalid: $vertexCount vertices, $faceCount faces")
        }
        val positions = mutableListOf<Vec3>()
        for (i in 0 until vertexCount) {
            val line = lines.getOrNull(cursor++) ?: throw ImportException("OFF vertex $i missing")
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 3) throw ImportException("OFF vertex $i needs 3 coordinates: '$line'")
            val coords =
                parts.take(3).map { token ->
                    token.toFloatOrNull() ?: throw ImportException("OFF vertex $i bad number: $token")
                }
            positions += Vec3(coords[0], coords[1], coords[2])
        }
        val indices = mutableListOf<Int>()
        for (face in 0 until faceCount) {
            val line = lines.getOrNull(cursor++) ?: throw ImportException("OFF face $face missing")
            val parts = line.split(Regex("\\s+"))
            val arity =
                parts.firstOrNull()?.toIntOrNull()
                    ?: throw ImportException("OFF face $face missing vertex count")
            if (arity < 3) throw ImportException("OFF face $face has $arity vertices")
            if (parts.size < arity + 1) {
                throw ImportException("OFF face $face declares $arity vertices, has ${parts.size - 1}")
            }
            val faceIndices =
                parts.drop(1).take(arity).map { token ->
                    val index =
                        token.toIntOrNull()
                            ?: throw ImportException("OFF face $face bad index: $token")
                    if (index !in positions.indices) {
                        throw ImportException("OFF face $face index $index out of range")
                    }
                    index
                }
            for (i in 1 until faceIndices.size - 1) {
                indices += faceIndices[0]
                indices += faceIndices[i]
                indices += faceIndices[i + 1]
            }
        }
        val normals = MeshOps.computeSmoothNormals(positions, indices)
        return MeshData(positions, indices, normals)
    }
}

/** A 3D colour look-up table from a .cube file. */
public class CubeLut(
    public val title: String,
    public val size: Int,
    public val domainMin: Vec3,
    public val domainMax: Vec3,
    private val entries: FloatArray,
) {
    init {
        require(size >= 2) { "LUT size must be >= 2" }
        require(entries.size == size * size * size * 3) { "LUT entry count mismatch" }
    }

    /**
     * Trilinearly samples the LUT at linear/sRGB colour ([r], [g], [b])
     * (clamped to the LUT domain). Returns the graded colour.
     */
    public fun sample(
        r: Float,
        g: Float,
        b: Float,
    ): Vec3 {
        fun axis(
            value: Float,
            min: Float,
            max: Float,
        ): Float {
            val span = if (max > min) max - min else 1f
            return ((value - min) / span).coerceIn(0f, 1f) * (size - 1)
        }
        val x = axis(r, domainMin.x, domainMax.x)
        val y = axis(g, domainMin.y, domainMax.y)
        val z = axis(b, domainMin.z, domainMax.z)
        val x0 = x.toInt().coerceAtMost(size - 2)
        val y0 = y.toInt().coerceAtMost(size - 2)
        val z0 = z.toInt().coerceAtMost(size - 2)
        val fx = x - x0
        val fy = y - y0
        val fz = z - z0
        var result = Vec3.ZERO
        for (dz in 0..1) {
            for (dy in 0..1) {
                for (dx in 0..1) {
                    val weight =
                        (if (dx == 0) 1f - fx else fx) *
                            (if (dy == 0) 1f - fy else fy) *
                            (if (dz == 0) 1f - fz else fz)
                    result += entry(x0 + dx, y0 + dy, z0 + dz) * weight
                }
            }
        }
        return result
    }

    /** Raw entry at lattice point ([x], [y], [z]) — red fastest, per spec. */
    public fun entry(
        x: Int,
        y: Int,
        z: Int,
    ): Vec3 {
        require(x in 0 until size && y in 0 until size && z in 0 until size) {
            "LUT lattice point ($x,$y,$z) outside size $size"
        }
        val offset = ((z * size + y) * size + x) * 3
        return Vec3(entries[offset], entries[offset + 1], entries[offset + 2])
    }

    /** True when the LUT is (near) identity: grading changes nothing. */
    public fun isIdentity(tolerance: Float = 0.001f): Boolean {
        for (z in 0 until size) {
            for (y in 0 until size) {
                for (x in 0 until size) {
                    val expected =
                        Vec3(
                            x.toFloat() / (size - 1),
                            y.toFloat() / (size - 1),
                            z.toFloat() / (size - 1),
                        )
                    val actual = entry(x, y, z)
                    if ((actual - expected).length() > tolerance) return false
                }
            }
        }
        return true
    }
}

/** .cube LUT parser (Adobe Cube LUT specification subset). */
public object CubeLutImporter {
    /** Parses .cube [text]. 1D LUTs are rejected with a clear reason. */
    public fun parse(text: String): CubeLut {
        var title = ""
        var size = -1
        var domainMin = Vec3.ZERO
        var domainMax = Vec3.ONE
        val values = mutableListOf<Float>()
        for ((lineNumber, raw) in text.lines().withIndex()) {
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val parts = line.split(Regex("\\s+"))
            when (parts[0].uppercase()) {
                "TITLE" -> title = line.substringAfter(' ').trim().trim('"')
                "LUT_3D_SIZE" ->
                    size =
                        parts.getOrNull(1)?.toIntOrNull()
                            ?: throw ImportException("line ${lineNumber + 1}: bad LUT_3D_SIZE")
                "LUT_1D_SIZE" ->
                    throw ImportException("1D LUTs are not supported (line ${lineNumber + 1})")
                "DOMAIN_MIN" -> domainMin = parseVec3(parts, lineNumber)
                "DOMAIN_MAX" -> domainMax = parseVec3(parts, lineNumber)
                else -> {
                    if (parts.size != 3) {
                        throw ImportException("line ${lineNumber + 1}: expected RGB triple, got '$line'")
                    }
                    for (part in parts) {
                        values +=
                            part.toFloatOrNull()
                                ?: throw ImportException("line ${lineNumber + 1}: bad number '$part'")
                    }
                }
            }
        }
        if (size < 2) throw ImportException(".cube missing LUT_3D_SIZE")
        val expected = size * size * size * 3
        if (values.size != expected) {
            throw ImportException(".cube size $size needs $expected values, found ${values.size}")
        }
        return CubeLut(title, size, domainMin, domainMax, values.toFloatArray())
    }

    private fun parseVec3(
        parts: List<String>,
        lineNumber: Int,
    ): Vec3 {
        if (parts.size < 4) throw ImportException("line ${lineNumber + 1}: domain needs 3 numbers")
        val coords =
            parts.drop(1).take(3).map { token ->
                token.toFloatOrNull()
                    ?: throw ImportException("line ${lineNumber + 1}: bad number '$token'")
            }
        return Vec3(coords[0], coords[1], coords[2])
    }
}

/** One subtitle cue with times in seconds. */
public data class SubtitleCue(
    public val startSeconds: Double,
    public val endSeconds: Double,
    public val text: String,
    public val speaker: String = "",
) {
    init {
        require(endSeconds >= startSeconds) { "cue ends before it starts" }
    }

    public val durationSeconds: Double
        get() = endSeconds - startSeconds

    /** True when [timeSeconds] falls inside the cue. */
    public fun isActiveAt(timeSeconds: Double): Boolean = timeSeconds >= startSeconds && timeSeconds < endSeconds
}

/** A parsed subtitle track with lookup helpers for cutscene playback. */
public class SubtitleTrack(
    cues: List<SubtitleCue>,
) {
    /** Cues sorted by start time. */
    public val cues: List<SubtitleCue> = cues.sortedBy { it.startSeconds }

    public val durationSeconds: Double
        get() = cues.maxOfOrNull { it.endSeconds } ?: 0.0

    /** Cue active at [timeSeconds], or null in a gap. */
    public fun cueAt(timeSeconds: Double): SubtitleCue? =
        cues.lastOrNull { it.startSeconds <= timeSeconds }?.takeIf { it.isActiveAt(timeSeconds) }

    /** Cues overlapping the window [[fromSeconds], [toSeconds]). */
    public fun cuesIn(
        fromSeconds: Double,
        toSeconds: Double,
    ): List<SubtitleCue> = cues.filter { it.endSeconds > fromSeconds && it.startSeconds < toSeconds }

    /** Overlapping cue pairs (usually an authoring error), as index pairs. */
    public fun overlaps(): List<Pair<Int, Int>> {
        val result = mutableListOf<Pair<Int, Int>>()
        for (i in 1 until cues.size) {
            if (cues[i].startSeconds < cues[i - 1].endSeconds) {
                result += (i - 1) to i
            }
        }
        return result
    }
}

/** SRT and WebVTT subtitle parsers. */
public object SubtitleImporter {
    /** Parses SubRip (.srt) [text]. */
    public fun parseSrt(text: String): SubtitleTrack {
        val cues = mutableListOf<SubtitleCue>()
        val blocks = text.replace("\r\n", "\n").split(Regex("\n\\s*\n"))
        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            val timingIndex = lines.indexOfFirst { it.contains("-->") }
            if (timingIndex < 0) {
                throw ImportException("SRT block missing timing line: '${lines.first()}'")
            }
            val (start, end) = parseTiming(lines[timingIndex], ',')
            val body = lines.drop(timingIndex + 1).joinToString("\n")
            if (body.isEmpty()) throw ImportException("SRT cue at $start has no text")
            cues += SubtitleCue(start, end, stripTags(body))
        }
        if (cues.isEmpty()) throw ImportException("no cues in SRT file")
        return SubtitleTrack(cues)
    }

    /** Parses WebVTT (.vtt) [text], including `<v Speaker>` voice tags. */
    public fun parseVtt(text: String): SubtitleTrack {
        val normalized = text.replace("\r\n", "\n").removePrefix("\uFEFF")
        if (!normalized.startsWith("WEBVTT")) {
            throw ImportException("not a WebVTT file (missing WEBVTT header)")
        }
        val cues = mutableListOf<SubtitleCue>()
        val blocks = normalized.split(Regex("\n\\s*\n"))
        for (block in blocks.drop(1)) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.isEmpty()) continue
            if (lines.first().startsWith("NOTE") || lines.first().startsWith("STYLE")) continue
            val timingIndex = lines.indexOfFirst { it.contains("-->") }
            if (timingIndex < 0) continue
            val (start, end) = parseTiming(lines[timingIndex], '.')
            val body = lines.drop(timingIndex + 1).joinToString("\n")
            if (body.isEmpty()) continue
            val speaker =
                Regex("<v\\s+([^>]+)>")
                    .find(body)
                    ?.groupValues
                    ?.get(1)
                    ?.trim()
                    .orEmpty()
            cues += SubtitleCue(start, end, stripTags(body), speaker)
        }
        if (cues.isEmpty()) throw ImportException("no cues in WebVTT file")
        return SubtitleTrack(cues)
    }

    private fun parseTiming(
        line: String,
        millisSeparator: Char,
    ): Pair<Double, Double> {
        val parts = line.split("-->")
        if (parts.size != 2) throw ImportException("bad subtitle timing: '$line'")
        return parseTimestamp(parts[0].trim(), millisSeparator) to
            parseTimestamp(parts[1].trim().split(Regex("\\s+")).first(), millisSeparator)
    }

    private fun parseTimestamp(
        token: String,
        millisSeparator: Char,
    ): Double {
        val normalized = token.replace(millisSeparator, '.')
        val segments = normalized.split(':')
        val seconds =
            when (segments.size) {
                3 -> {
                    val hours = segments[0].toIntOrNull()
                    val minutes = segments[1].toIntOrNull()
                    val secs = segments[2].toDoubleOrNull()
                    if (hours == null || minutes == null || secs == null) {
                        throw ImportException("bad subtitle timestamp: '$token'")
                    }
                    hours * 3600.0 + minutes * 60.0 + secs
                }
                2 -> {
                    val minutes = segments[0].toIntOrNull()
                    val secs = segments[1].toDoubleOrNull()
                    if (minutes == null || secs == null) {
                        throw ImportException("bad subtitle timestamp: '$token'")
                    }
                    minutes * 60.0 + secs
                }
                else -> throw ImportException("bad subtitle timestamp: '$token'")
            }
        if (seconds < 0.0) throw ImportException("negative subtitle timestamp: '$token'")
        return seconds
    }

    private fun stripTags(body: String): String =
        body
            .replace(Regex("</?[^>]+>"), "")
            .replace(Regex("\\{\\\\[^}]+}"), "")
            .trim()
}

/** DDS pixel format summary (header only; payload stays compressed). */
public data class DdsInfo(
    public val width: Int,
    public val height: Int,
    public val mipCount: Int,
    public val fourCc: String,
    public val isCubeMap: Boolean,
    public val isVolume: Boolean,
    public val depth: Int,
    public val dataBytes: Int,
) {
    /** Block-compressed format name, or "uncompressed" for RGB(A) DDS. */
    public val formatName: String
        get() =
            when (fourCc) {
                "DXT1" -> "BC1"
                "DXT3" -> "BC2"
                "DXT5" -> "BC3"
                "ATI1", "BC4U" -> "BC4"
                "ATI2", "BC5U" -> "BC5"
                "DX10" -> "DX10 (see DXGI header)"
                "" -> "uncompressed"
                else -> fourCc
            }

    /** Expected payload bytes for BC1/BC3-style blocks, when computable. */
    public fun expectedBlockBytes(): Int? {
        val blockBytes =
            when (formatName) {
                "BC1", "BC4" -> 8
                "BC2", "BC3", "BC5" -> 16
                else -> return null
            }
        var total = 0
        var w = width
        var h = height
        repeat(maxOf(1, mipCount)) {
            val blocksX = maxOf(1, (w + 3) / 4)
            val blocksY = maxOf(1, (h + 3) / 4)
            total += blocksX * blocksY * blockBytes
            w = maxOf(1, w / 2)
            h = maxOf(1, h / 2)
        }
        return total * if (isCubeMap) 6 else 1
    }
}

/**
 * DDS header parser: validates magic/header sizes and reports dimensions,
 * mip count, FourCC and cube/volume flags so the cook validator can check
 * a .dds against budgets without decoding blocks.
 */
public object DdsHeaderParser {
    private const val HEADER_SIZE: Int = 124
    private const val PIXEL_FORMAT_OFFSET: Int = 76
    private const val CAPS2_OFFSET: Int = 112

    /** Parses the DDS header of [bytes]. */
    public fun parse(bytes: ByteArray): DdsInfo {
        if (bytes.size < 128) throw ImportException("DDS too small: ${bytes.size} bytes")
        if (bytes[0] != 'D'.code.toByte() ||
            bytes[1] != 'D'.code.toByte() ||
            bytes[2] != 'S'.code.toByte() ||
            bytes[3] != ' '.code.toByte()
        ) {
            throw ImportException("not a DDS file (bad magic)")
        }

        fun u32(offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)
        val headerSize = u32(4)
        if (headerSize != HEADER_SIZE) {
            throw ImportException("DDS header size $headerSize != $HEADER_SIZE")
        }
        val height = u32(12)
        val width = u32(16)
        if (width <= 0 || height <= 0) {
            throw ImportException("DDS dimensions invalid: ${width}x$height")
        }
        val depth = u32(24)
        val mipCount = u32(28)
        val pixelFormatSize = u32(PIXEL_FORMAT_OFFSET)
        if (pixelFormatSize != 32) {
            throw ImportException("DDS pixel-format size $pixelFormatSize != 32")
        }
        val fourCcBytes = bytes.copyOfRange(PIXEL_FORMAT_OFFSET + 8, PIXEL_FORMAT_OFFSET + 12)
        val fourCc =
            if (fourCcBytes.all { it == 0.toByte() }) {
                ""
            } else {
                fourCcBytes.decodeToString().trimEnd('\u0000')
            }
        val caps2 = u32(CAPS2_OFFSET)
        val isCubeMap = caps2 and 0x200 != 0
        val isVolume = caps2 and 0x200000 != 0
        return DdsInfo(
            width = width,
            height = height,
            mipCount = maxOf(1, mipCount),
            fourCc = fourCc,
            isCubeMap = isCubeMap,
            isVolume = isVolume,
            depth = depth,
            dataBytes = bytes.size - 128,
        )
    }
}

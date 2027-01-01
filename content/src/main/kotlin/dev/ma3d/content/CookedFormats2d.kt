package dev.ma3d.content

import dev.ma3d.assets.BinaryFormatException
import dev.ma3d.assets.BinaryReader
import dev.ma3d.assets.BinaryWriter
import dev.ma3d.assets.Checksums
import dev.ma3d.assets.Deflate

/**
 * Versioned cooked formats for the 2D pipeline. Open source formats
 * (PNG/Tiled/Aseprite/...) cook into these compact, checksummed,
 * little-endian binaries; the runtime only ever reads cooked data.
 *
 * Envelope: magic "M3CK", kind byte, version byte, flags short, payload
 * length int, payload, CRC32 of payload. Readers reject truncation,
 * corruption and future versions with [CookedFormatException] — never
 * with incidental JVM exceptions — so fuzzed/corrupt files are safe.
 * Older versions migrate forward in memory (see texture v1 -> v2).
 */

public class CookedFormatException(
    message: String,
) : Exception(message)

public enum class CookedKind(
    public val code: Int,
) {
    TEXTURE(1),
    ATLAS(2),
    TILEMAP(3),
    FONT_SDF(4),
    ;

    public companion object {
        public fun fromCode(code: Int): CookedKind =
            entries.firstOrNull { it.code == code }
                ?: throw CookedFormatException("unknown cooked kind $code")
    }
}

/** Envelope header shared by every cooked format. */
public data class CookedHeader(
    public val kind: CookedKind,
    public val version: Int,
    public val flags: Int,
    public val payloadLength: Int,
)

public object CookedEnvelope {
    public const val MAGIC: Int = 0x4B43334D // "M3CK" little-endian
    public const val HEADER_BYTES: Int = 12
    public const val FLAG_COMPRESSED: Int = 1

    public fun wrap(
        kind: CookedKind,
        version: Int,
        payload: ByteArray,
        compress: Boolean = false,
    ): ByteArray {
        require(version in 1..255) { "version must fit in a byte" }
        val body = if (compress) Deflate.zlibCompress(payload) else payload
        val writer = BinaryWriter()
        writer.writeInt(MAGIC)
        writer.writeByte(kind.code)
        writer.writeByte(version)
        writer.writeShort(if (compress) FLAG_COMPRESSED else 0)
        writer.writeInt(body.size)
        writer.writeBytes(body)
        writer.writeInt(Checksums.crc32(body))
        return writer.toByteArray()
    }

    /** Validates envelope + CRC and returns header + raw payload. */
    public fun unwrap(
        bytes: ByteArray,
        expectedKind: CookedKind? = null,
    ): Pair<CookedHeader, ByteArray> {
        if (bytes.size < HEADER_BYTES + 4) {
            throw CookedFormatException("cooked file too small: ${bytes.size} bytes")
        }
        val reader = BinaryReader(bytes)
        val magic =
            try {
                reader.readInt()
            } catch (e: BinaryFormatException) {
                throw CookedFormatException("truncated cooked header: ${e.message}")
            }
        if (magic != MAGIC) throw CookedFormatException("bad cooked magic")
        val kind = CookedKind.fromCode(reader.readByte())
        if (expectedKind != null && kind != expectedKind) {
            throw CookedFormatException("expected $expectedKind, got $kind")
        }
        val version = reader.readByte()
        val flags = reader.readShort()
        val payloadLength = reader.readInt()
        if (payloadLength < 0 || bytes.size != HEADER_BYTES + payloadLength + 4) {
            throw CookedFormatException(
                "payload length $payloadLength does not match file size ${bytes.size}",
            )
        }
        val body = reader.readBytes(payloadLength)
        val storedCrc = reader.readInt()
        if (Checksums.crc32(body) != storedCrc) {
            throw CookedFormatException("cooked payload CRC mismatch")
        }
        val payload =
            if (flags and FLAG_COMPRESSED != 0) {
                try {
                    Deflate.zlibDecompress(body)
                } catch (e: Exception) {
                    throw CookedFormatException("cooked payload decompression failed: ${e.message}")
                }
            } else {
                body
            }
        return CookedHeader(kind, version, flags, payloadLength) to payload
    }

    public fun peekHeader(bytes: ByteArray): CookedHeader = unwrap(bytes).first
}

/** Cooked texture: RGBA8 base + full mip chain, optional premultiply. */
public class CookedTexture(
    public val width: Int,
    public val height: Int,
    public val premultiplied: Boolean,
    public val srgb: Boolean,
    public val mips: List<ByteArray>,
) {
    init {
        require(width > 0 && height > 0) { "texture size must be positive" }
        require(mips.isNotEmpty()) { "texture needs at least the base mip" }
    }

    public fun mipSize(level: Int): Pair<Int, Int> = maxOf(1, width shr level) to maxOf(1, height shr level)

    public fun toTextureData(): TextureData = TextureData(width, height, mips[0].copyOf())

    public companion object {
        public const val CURRENT_VERSION: Int = 2

        public fun cook(
            source: TextureData,
            premultiply: Boolean = false,
            srgb: Boolean = true,
            generateMips: Boolean = true,
            compress: Boolean = true,
        ): ByteArray {
            val chain = if (generateMips) source.mipChain() else listOf(source)
            val writer = BinaryWriter()
            writer.writeInt(source.width)
            writer.writeInt(source.height)
            writer.writeBoolean(premultiply)
            writer.writeBoolean(srgb)
            writer.writeInt(chain.size)
            for (mip in chain) {
                val pixels = if (premultiply) premultiply(mip.rgba) else mip.rgba
                writer.writeByteArray(pixels)
            }
            return CookedEnvelope.wrap(
                CookedKind.TEXTURE,
                CURRENT_VERSION,
                writer.toByteArray(),
                compress,
            )
        }

        public fun read(bytes: ByteArray): CookedTexture {
            val (header, payload) = CookedEnvelope.unwrap(bytes, CookedKind.TEXTURE)
            try {
                return when (header.version) {
                    1 -> readV1(payload)
                    2 -> readV2(payload)
                    else -> throw CookedFormatException(
                        "unsupported cooked texture version ${header.version}",
                    )
                }
            } catch (e: BinaryFormatException) {
                throw CookedFormatException("truncated cooked texture: ${e.message}")
            }
        }

        private fun readV2(payload: ByteArray): CookedTexture {
            val reader = payloadReader(payload)
            val width = readDimension(reader, "width")
            val height = readDimension(reader, "height")
            val premultiplied = reader.readBoolean()
            val srgb = reader.readBoolean()
            val mipCount = reader.readInt()
            if (mipCount !in 1..16) throw CookedFormatException("bad mip count $mipCount")
            val mips = mutableListOf<ByteArray>()
            for (level in 0 until mipCount) {
                val expected = maxOf(1, width shr level) * maxOf(1, height shr level) * 4
                val mip = reader.readByteArray()
                if (mip.size != expected) {
                    throw CookedFormatException(
                        "mip $level size ${mip.size}, expected $expected",
                    )
                }
                mips.add(mip)
            }
            return CookedTexture(width, height, premultiplied, srgb, mips)
        }

        /** v1: width, height, single RGBA blob; migrates to v2 in memory. */
        private fun readV1(payload: ByteArray): CookedTexture {
            val reader = payloadReader(payload)
            val width = readDimension(reader, "width")
            val height = readDimension(reader, "height")
            val pixels = reader.readByteArray()
            if (pixels.size != width * height * 4) {
                throw CookedFormatException("v1 texture pixel size mismatch")
            }
            val base = TextureData(width, height, pixels)
            val mips = base.mipChain().map { it.rgba }
            return CookedTexture(width, height, false, true, mips)
        }

        private fun premultiply(rgba: ByteArray): ByteArray {
            val out = rgba.copyOf()
            var i = 0
            while (i < out.size) {
                val a = out[i + 3].toInt() and 0xFF
                out[i] = (((out[i].toInt() and 0xFF) * a) / 255).toByte()
                out[i + 1] = (((out[i + 1].toInt() and 0xFF) * a) / 255).toByte()
                out[i + 2] = (((out[i + 2].toInt() and 0xFF) * a) / 255).toByte()
                i += 4
            }
            return out
        }
    }
}

internal fun payloadReader(payload: ByteArray): BinaryReader = BinaryReader(payload)

internal fun readDimension(
    reader: BinaryReader,
    name: String,
): Int {
    val value =
        try {
            reader.readInt()
        } catch (e: BinaryFormatException) {
            throw CookedFormatException("truncated cooked payload reading $name")
        }
    if (value !in 1..16384) throw CookedFormatException("bad $name $value")
    return value
}

/** One sprite region inside a cooked atlas. */
public data class CookedAtlasRegion(
    public val name: String,
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
    public val trimOffsetX: Int = 0,
    public val trimOffsetY: Int = 0,
    public val sourceWidth: Int = width,
    public val sourceHeight: Int = height,
    public val pivotX: Float = 0.5f,
    public val pivotY: Float = 0.5f,
)

/** One animation clip inside a cooked atlas. */
public data class CookedAtlasClip(
    public val name: String,
    public val frameRegions: List<String>,
    public val frameDurations: List<Float>,
    public val loopMode: Int = 1,
)

/** Cooked sprite atlas: page size, regions, clips. */
public class CookedAtlas(
    public val pageWidth: Int,
    public val pageHeight: Int,
    public val regions: List<CookedAtlasRegion>,
    public val clips: List<CookedAtlasClip>,
) {
    private val byName: Map<String, CookedAtlasRegion> = regions.associateBy { it.name }

    public fun region(name: String): CookedAtlasRegion? = byName[name]

    public fun clip(name: String): CookedAtlasClip? = clips.firstOrNull { it.name == name }

    public companion object {
        public const val CURRENT_VERSION: Int = 1

        public fun cook(
            atlas: CookedAtlas,
            compress: Boolean = true,
        ): ByteArray {
            val writer = BinaryWriter()
            writer.writeInt(atlas.pageWidth)
            writer.writeInt(atlas.pageHeight)
            writer.writeInt(atlas.regions.size)
            for (region in atlas.regions) {
                writer.writeString(region.name)
                writer.writeInt(region.x)
                writer.writeInt(region.y)
                writer.writeInt(region.width)
                writer.writeInt(region.height)
                writer.writeInt(region.trimOffsetX)
                writer.writeInt(region.trimOffsetY)
                writer.writeInt(region.sourceWidth)
                writer.writeInt(region.sourceHeight)
                writer.writeFloat(region.pivotX)
                writer.writeFloat(region.pivotY)
            }
            writer.writeInt(atlas.clips.size)
            for (clip in atlas.clips) {
                writer.writeString(clip.name)
                writer.writeInt(clip.loopMode)
                writer.writeInt(clip.frameRegions.size)
                for ((index, frame) in clip.frameRegions.withIndex()) {
                    writer.writeString(frame)
                    writer.writeFloat(clip.frameDurations.getOrElse(index) { 0.1f })
                }
            }
            return CookedEnvelope.wrap(
                CookedKind.ATLAS,
                CURRENT_VERSION,
                writer.toByteArray(),
                compress,
            )
        }

        public fun read(bytes: ByteArray): CookedAtlas {
            val (header, payload) = CookedEnvelope.unwrap(bytes, CookedKind.ATLAS)
            if (header.version != CURRENT_VERSION) {
                throw CookedFormatException("unsupported cooked atlas version ${header.version}")
            }
            try {
                val reader = BinaryReader(payload)
                val pageWidth = readDimension(reader, "pageWidth")
                val pageHeight = readDimension(reader, "pageHeight")
                val regionCount = reader.readInt()
                if (regionCount !in 0..1_000_000) {
                    throw CookedFormatException("bad region count $regionCount")
                }
                val regions =
                    List(regionCount) {
                        CookedAtlasRegion(
                            name = reader.readString(),
                            x = reader.readInt(),
                            y = reader.readInt(),
                            width = reader.readInt(),
                            height = reader.readInt(),
                            trimOffsetX = reader.readInt(),
                            trimOffsetY = reader.readInt(),
                            sourceWidth = reader.readInt(),
                            sourceHeight = reader.readInt(),
                            pivotX = reader.readFloat(),
                            pivotY = reader.readFloat(),
                        )
                    }
                for (region in regions) {
                    if (region.x < 0 ||
                        region.y < 0 ||
                        region.x + region.width > pageWidth ||
                        region.y + region.height > pageHeight
                    ) {
                        throw CookedFormatException("region ${region.name} escapes atlas page")
                    }
                }
                val clipCount = reader.readInt()
                if (clipCount !in 0..100_000) {
                    throw CookedFormatException("bad clip count $clipCount")
                }
                val clips =
                    List(clipCount) {
                        val name = reader.readString()
                        val loopMode = reader.readInt()
                        val frameCount = reader.readInt()
                        if (frameCount !in 0..100_000) {
                            throw CookedFormatException("bad frame count $frameCount")
                        }
                        val frames = mutableListOf<String>()
                        val durations = mutableListOf<Float>()
                        repeat(frameCount) {
                            frames.add(reader.readString())
                            durations.add(reader.readFloat())
                        }
                        CookedAtlasClip(name, frames, durations, loopMode)
                    }
                return CookedAtlas(pageWidth, pageHeight, regions, clips)
            } catch (e: BinaryFormatException) {
                throw CookedFormatException("truncated cooked atlas: ${e.message}")
            }
        }
    }
}

/** Presentation fields of a cooked tile layer. */
public data class CookedLayerStyle(
    public val parallaxX: Float = 1f,
    public val parallaxY: Float = 1f,
    public val opacity: Float = 1f,
    public val zOrder: Int = 0,
)

/** One cooked tilemap layer: RLE-encoded cells over its painted bounds. */
public class CookedTileLayer(
    public val name: String,
    public val tilesetName: String,
    public val originX: Int,
    public val originY: Int,
    public val width: Int,
    public val height: Int,
    public val cells: IntArray,
    public val style: CookedLayerStyle = CookedLayerStyle(),
    public val properties: Map<String, String> = emptyMap(),
) {
    init {
        require(cells.size == width * height) { "cell count mismatch" }
    }

    public val parallaxX: Float get() = style.parallaxX
    public val parallaxY: Float get() = style.parallaxY
    public val opacity: Float get() = style.opacity
    public val zOrder: Int get() = style.zOrder

    public fun tileAt(
        x: Int,
        y: Int,
    ): Int {
        val lx = x - originX
        val ly = y - originY
        if (lx !in 0 until width || ly !in 0 until height) return 0
        return cells[ly * width + lx]
    }
}

/** Cooked tilemap: tile size + layers + object spawns. */
public class CookedTilemap(
    public val tileWidth: Int,
    public val tileHeight: Int,
    public val layers: List<CookedTileLayer>,
    public val objects: List<CookedMapObject> = emptyList(),
) {
    public fun layer(name: String): CookedTileLayer? = layers.firstOrNull { it.name == name }

    public companion object {
        public const val CURRENT_VERSION: Int = 1

        public fun cook(
            map: CookedTilemap,
            compress: Boolean = true,
        ): ByteArray {
            val writer = BinaryWriter()
            writer.writeInt(map.tileWidth)
            writer.writeInt(map.tileHeight)
            writer.writeInt(map.layers.size)
            for (layer in map.layers) {
                writer.writeString(layer.name)
                writer.writeString(layer.tilesetName)
                writer.writeInt(layer.originX)
                writer.writeInt(layer.originY)
                writer.writeInt(layer.width)
                writer.writeInt(layer.height)
                writer.writeFloat(layer.parallaxX)
                writer.writeFloat(layer.parallaxY)
                writer.writeFloat(layer.opacity)
                writer.writeInt(layer.zOrder)
                writer.writeInt(layer.properties.size)
                for ((key, value) in layer.properties.entries.sortedBy { it.key }) {
                    writer.writeString(key)
                    writer.writeString(value)
                }
                writeRle(writer, layer.cells)
            }
            writer.writeInt(map.objects.size)
            for (obj in map.objects) {
                writer.writeString(obj.name)
                writer.writeString(obj.type)
                writer.writeFloat(obj.x)
                writer.writeFloat(obj.y)
                writer.writeFloat(obj.width)
                writer.writeFloat(obj.height)
                writer.writeInt(obj.properties.size)
                for ((key, value) in obj.properties.entries.sortedBy { it.key }) {
                    writer.writeString(key)
                    writer.writeString(value)
                }
            }
            return CookedEnvelope.wrap(
                CookedKind.TILEMAP,
                CURRENT_VERSION,
                writer.toByteArray(),
                compress,
            )
        }

        public fun read(bytes: ByteArray): CookedTilemap {
            val (header, payload) = CookedEnvelope.unwrap(bytes, CookedKind.TILEMAP)
            if (header.version != CURRENT_VERSION) {
                throw CookedFormatException("unsupported cooked tilemap version ${header.version}")
            }
            try {
                val reader = BinaryReader(payload)
                val tileWidth = readDimension(reader, "tileWidth")
                val tileHeight = readDimension(reader, "tileHeight")
                val layerCount = reader.readInt()
                if (layerCount !in 0..1024) {
                    throw CookedFormatException("bad layer count $layerCount")
                }
                val layers = List(layerCount) { readLayer(reader) }
                val objectCount = reader.readInt()
                if (objectCount !in 0..1_000_000) {
                    throw CookedFormatException("bad object count $objectCount")
                }
                val objects =
                    List(objectCount) {
                        val name = reader.readString()
                        val type = reader.readString()
                        val x = reader.readFloat()
                        val y = reader.readFloat()
                        val w = reader.readFloat()
                        val h = reader.readFloat()
                        CookedMapObject(name, type, x, y, w, h, readProperties(reader))
                    }
                return CookedTilemap(tileWidth, tileHeight, layers, objects)
            } catch (e: BinaryFormatException) {
                throw CookedFormatException("truncated cooked tilemap: ${e.message}")
            }
        }

        private fun readLayer(reader: BinaryReader): CookedTileLayer {
            val name = reader.readString()
            val tilesetName = reader.readString()
            val originX = reader.readInt()
            val originY = reader.readInt()
            val width = reader.readInt()
            val height = reader.readInt()
            if (width !in 0..65536 || height !in 0..65536) {
                throw CookedFormatException("bad layer size ${width}x$height")
            }
            val parallaxX = reader.readFloat()
            val parallaxY = reader.readFloat()
            val opacity = reader.readFloat()
            val zOrder = reader.readInt()
            val properties = readProperties(reader)
            val cells = readRle(reader, width * height)
            return CookedTileLayer(
                name,
                tilesetName,
                originX,
                originY,
                width,
                height,
                cells,
                CookedLayerStyle(parallaxX, parallaxY, opacity, zOrder),
                properties,
            )
        }

        private fun readProperties(reader: BinaryReader): Map<String, String> {
            val count = reader.readInt()
            if (count !in 0..100_000) throw CookedFormatException("bad property count $count")
            val properties = linkedMapOf<String, String>()
            repeat(count) { properties[reader.readString()] = reader.readString() }
            return properties
        }

        internal fun writeRle(
            writer: BinaryWriter,
            cells: IntArray,
        ) {
            var i = 0
            var runs = 0
            val body = BinaryWriter()
            while (i < cells.size) {
                var run = 1
                while (i + run < cells.size && cells[i + run] == cells[i]) run++
                body.writeVarUInt(run.toLong())
                body.writeVarUInt(cells[i].toLong() and 0xFFFFFFFFL)
                runs++
                i += run
            }
            writer.writeInt(runs)
            writer.writeBytes(body.toByteArray())
        }

        internal fun readRle(
            reader: BinaryReader,
            expectedCells: Int,
        ): IntArray {
            val runs = reader.readInt()
            if (runs !in 0..expectedCells.coerceAtLeast(1)) {
                throw CookedFormatException("bad RLE run count $runs")
            }
            val cells = IntArray(expectedCells)
            var index = 0
            repeat(runs) {
                val run = reader.readVarUInt()
                val value = reader.readVarUInt().toInt()
                if (run <= 0 || index + run > expectedCells) {
                    throw CookedFormatException("RLE run overflows layer")
                }
                for (k in 0 until run.toInt()) cells[index++] = value
            }
            if (index != expectedCells) {
                throw CookedFormatException("RLE decoded $index of $expectedCells cells")
            }
            return cells
        }
    }
}

/** Spawn/trigger object placed in a map (Tiled/LDtk object layers). */
public data class CookedMapObject(
    public val name: String,
    public val type: String,
    public val x: Float,
    public val y: Float,
    public val width: Float,
    public val height: Float,
    public val properties: Map<String, String> = emptyMap(),
)

/** One glyph in a cooked SDF font. */
public data class CookedGlyph(
    public val codePoint: Int,
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
    public val advance: Float,
    public val bearingX: Float,
    public val bearingY: Float,
)

/** Cooked SDF font: atlas page reference + glyph table + kerning pairs. */
public class CookedFontSdf(
    public val atlasWidth: Int,
    public val atlasHeight: Int,
    public val bakePixelSize: Int,
    public val spread: Float,
    public val ascent: Float,
    public val descent: Float,
    public val glyphs: List<CookedGlyph>,
    public val kerning: Map<Long, Float> = emptyMap(),
) {
    private val byCodePoint: Map<Int, CookedGlyph> = glyphs.associateBy { it.codePoint }

    public fun glyph(codePoint: Int): CookedGlyph? = byCodePoint[codePoint]

    public fun kern(
        left: Int,
        right: Int,
    ): Float = kerning[(left.toLong() shl 32) or (right.toLong() and 0xFFFFFFFFL)] ?: 0f

    public companion object {
        public const val CURRENT_VERSION: Int = 1

        public fun kerningKey(
            left: Int,
            right: Int,
        ): Long = (left.toLong() shl 32) or (right.toLong() and 0xFFFFFFFFL)

        public fun cook(
            font: CookedFontSdf,
            compress: Boolean = true,
        ): ByteArray {
            val writer = BinaryWriter()
            writer.writeInt(font.atlasWidth)
            writer.writeInt(font.atlasHeight)
            writer.writeInt(font.bakePixelSize)
            writer.writeFloat(font.spread)
            writer.writeFloat(font.ascent)
            writer.writeFloat(font.descent)
            writer.writeInt(font.glyphs.size)
            for (glyph in font.glyphs.sortedBy { it.codePoint }) {
                writer.writeInt(glyph.codePoint)
                writer.writeInt(glyph.x)
                writer.writeInt(glyph.y)
                writer.writeInt(glyph.width)
                writer.writeInt(glyph.height)
                writer.writeFloat(glyph.advance)
                writer.writeFloat(glyph.bearingX)
                writer.writeFloat(glyph.bearingY)
            }
            writer.writeInt(font.kerning.size)
            for ((key, value) in font.kerning.entries.sortedBy { it.key }) {
                writer.writeLong(key)
                writer.writeFloat(value)
            }
            return CookedEnvelope.wrap(
                CookedKind.FONT_SDF,
                CURRENT_VERSION,
                writer.toByteArray(),
                compress,
            )
        }

        public fun read(bytes: ByteArray): CookedFontSdf {
            val (header, payload) = CookedEnvelope.unwrap(bytes, CookedKind.FONT_SDF)
            if (header.version != CURRENT_VERSION) {
                throw CookedFormatException("unsupported cooked font version ${header.version}")
            }
            try {
                val reader = BinaryReader(payload)
                val atlasWidth = readDimension(reader, "atlasWidth")
                val atlasHeight = readDimension(reader, "atlasHeight")
                val bakePixelSize = reader.readInt()
                val spread = reader.readFloat()
                val ascent = reader.readFloat()
                val descent = reader.readFloat()
                val glyphCount = reader.readInt()
                if (glyphCount !in 0..1_000_000) {
                    throw CookedFormatException("bad glyph count $glyphCount")
                }
                val glyphs =
                    List(glyphCount) {
                        CookedGlyph(
                            reader.readInt(),
                            reader.readInt(),
                            reader.readInt(),
                            reader.readInt(),
                            reader.readInt(),
                            reader.readFloat(),
                            reader.readFloat(),
                            reader.readFloat(),
                        )
                    }
                val kernCount = reader.readInt()
                if (kernCount !in 0..1_000_000) {
                    throw CookedFormatException("bad kerning count $kernCount")
                }
                val kerning = hashMapOf<Long, Float>()
                repeat(kernCount) { kerning[reader.readLong()] = reader.readFloat() }
                return CookedFontSdf(
                    atlasWidth,
                    atlasHeight,
                    bakePixelSize,
                    spread,
                    ascent,
                    descent,
                    glyphs,
                    kerning,
                )
            } catch (e: BinaryFormatException) {
                throw CookedFormatException("truncated cooked font: ${e.message}")
            }
        }
    }
}

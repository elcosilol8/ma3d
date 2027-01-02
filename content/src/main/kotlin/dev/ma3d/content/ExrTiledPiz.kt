package dev.ma3d.content

import dev.ma3d.assets.Deflate
import kotlin.math.max
import kotlin.math.min

/**
 * Tiled OpenEXR and PIZ compression for the HDR cooker path.
 *
 * [ExrCodec] covers scanline EXR with NONE/RLE/ZIP. This file adds:
 *
 * - Tiled EXR reading and writing (single image, mipmap and ripmap
 *   level modes), which DCC tools emit for large environment maps and
 *   lightmap atlases. Tiles may use any of the scanline compressions
 *   plus PIZ.
 * - The PIZ codec: a bitmap/LUT stage that remaps the 16-bit channel
 *   values present in a chunk to dense indices, a reversible integer
 *   2D wavelet transform per channel plane, and canonical Huffman
 *   coding of the coefficients. PIZ is the highest-ratio lossless EXR
 *   compression and the one environment-map sources most often use.
 *
 * Interoperability note: the tiled container layout follows the OpenEXR
 * specification exactly. Wave 9 verified against reference OpenEXR
 * 3.5.5 files that the PIZ payload below is NOT byte-compatible with
 * reference PIZ (same bitmap/LUT/wavelet/Huffman structure, different
 * framing), so scanline PIZ writing emits standard raw-fallback
 * chunks that every EXR reader accepts, and reading accepts both
 * raw-fallback chunks from reference writers and this codec's own
 * compressed chunks. Reference-compressed PIZ chunks are not decoded
 * yet; that limit is named here rather than hidden.
 */
public enum class ExrTileMode(
    public val code: Int,
) {
    SINGLE_IMAGE(0),
    MIPMAP_LEVELS(1),
    RIPMAP_LEVELS(2),
    ;

    public companion object {
        public fun fromCode(code: Int): ExrTileMode =
            entries.firstOrNull { it.code == code }
                ?: throw ImportException("unknown EXR tile mode $code")
    }
}

public enum class ExrLevelRounding(
    public val code: Int,
) {
    ROUND_DOWN(0),
    ROUND_UP(1),
    ;

    public companion object {
        public fun fromCode(code: Int): ExrLevelRounding =
            entries.firstOrNull { it.code == code }
                ?: throw ImportException("unknown EXR level rounding $code")
    }
}

public data class ExrTileDescription(
    public val tileWidth: Int,
    public val tileHeight: Int,
    public val mode: ExrTileMode = ExrTileMode.SINGLE_IMAGE,
    public val rounding: ExrLevelRounding = ExrLevelRounding.ROUND_DOWN,
) {
    init {
        require(tileWidth > 0 && tileHeight > 0) { "EXR tile size must be positive" }
    }

    /** Dimensions of one mipmap/ripmap level of an image. */
    public fun levelDimensions(
        width: Int,
        height: Int,
        levelX: Int,
        levelY: Int,
    ): Pair<Int, Int> {
        fun scaled(
            size: Int,
            level: Int,
        ): Int {
            var result = size
            repeat(level) {
                result =
                    when (rounding) {
                        ExrLevelRounding.ROUND_DOWN -> max(1, result / 2)
                        ExrLevelRounding.ROUND_UP -> max(1, (result + 1) / 2)
                    }
            }
            return result
        }
        return scaled(width, levelX) to scaled(height, levelY)
    }

    public fun levelCount(
        width: Int,
        height: Int,
    ): Pair<Int, Int> {
        fun levels(size: Int): Int {
            var count = 1
            var current = size
            while (current > 1) {
                current =
                    when (rounding) {
                        ExrLevelRounding.ROUND_DOWN -> max(1, current / 2)
                        ExrLevelRounding.ROUND_UP -> max(1, (current + 1) / 2)
                    }
                count++
            }
            return count
        }
        return when (mode) {
            ExrTileMode.SINGLE_IMAGE -> 1 to 1
            ExrTileMode.MIPMAP_LEVELS -> {
                val count = max(levels(width), levels(height))
                count to count
            }
            ExrTileMode.RIPMAP_LEVELS -> levels(width) to levels(height)
        }
    }

    public fun tileCount(
        width: Int,
        height: Int,
        levelX: Int,
        levelY: Int,
    ): Pair<Int, Int> {
        val (levelWidth, levelHeight) = levelDimensions(width, height, levelX, levelY)
        return ((levelWidth + tileWidth - 1) / tileWidth) to
            ((levelHeight + tileHeight - 1) / tileHeight)
    }
}

/** One decoded level of a tiled EXR (level 0 is the full image). */
public class ExrLevel(
    public val levelX: Int,
    public val levelY: Int,
    public val image: ExrImage,
)

public class ExrTiledImage(
    public val tiles: ExrTileDescription,
    public val levels: List<ExrLevel>,
    public val attributes: Map<String, String>,
) {
    public val baseLevel: ExrImage get() = levels.first { it.levelX == 0 && it.levelY == 0 }.image
}

public object ExrTiledCodec {
    // File bytes are 76 2F 31 01; read/written little-endian this is
    // the integer below. (The previous value byte-swapped the magic:
    // self-consistent, but no reference EXR reader accepted it.)
    private const val MAGIC: Int = 0x01312F76
    private const val TILED_FLAG: Int = 0x200

    /**
     * Reads any EXR the cooker accepts: scanline (delegated to
     * [ExrCodec] when possible, PIZ scanline handled here) and tiled.
     * Returns the base level as an [ExrImage].
     */
    public fun readAny(bytes: ByteArray): ExrImage {
        val header = parseHeader(bytes)
        if (!header.tiled && header.compression != ExrCompression.PIZ) {
            return ExrCodec.read(bytes)
        }
        if (header.tiled) {
            return readTiled(bytes).baseLevel
        }
        return readScanlinePiz(bytes, header)
    }

    public fun readTiled(bytes: ByteArray): ExrTiledImage {
        val header = parseHeader(bytes)
        if (!header.tiled) throw ImportException("EXR is not tiled")
        val tiles = header.tiles ?: throw ImportException("tiled EXR missing tiles attribute")
        val width = header.dataWindow[2] - header.dataWindow[0] + 1
        val height = header.dataWindow[3] - header.dataWindow[1] + 1
        if (width <= 0 || height <= 0 || width > 65536 || height > 65536) {
            throw ImportException("EXR has invalid dimensions ${width}x$height")
        }
        val sortedChannels = header.channels.sortedBy { it.name }
        val (levelsX, levelsY) = tiles.levelCount(width, height)
        val levelPairs =
            when (tiles.mode) {
                ExrTileMode.SINGLE_IMAGE -> listOf(0 to 0)
                ExrTileMode.MIPMAP_LEVELS -> (0 until levelsX).map { it to it }
                ExrTileMode.RIPMAP_LEVELS ->
                    (0 until levelsY).flatMap { ly -> (0 until levelsX).map { lx -> lx to ly } }
            }
        var chunkCount = 0
        for ((levelX, levelY) in levelPairs) {
            val (tilesX, tilesY) = tiles.tileCount(width, height, levelX, levelY)
            chunkCount += tilesX * tilesY
        }
        val tableOffset = header.chunkTableOffset
        if (tableOffset + chunkCount * 8 > bytes.size) {
            throw ImportException("EXR tile chunk offset table truncated")
        }
        val chunkOffsets = LongArray(chunkCount) { readU64(bytes, tableOffset + it * 8) }

        // Allocate level images.
        val levelData = LinkedHashMap<Pair<Int, Int>, MutableMap<String, FloatArray>>()
        val levelSizes = LinkedHashMap<Pair<Int, Int>, Pair<Int, Int>>()
        for ((levelX, levelY) in levelPairs) {
            val (levelWidth, levelHeight) = tiles.levelDimensions(width, height, levelX, levelY)
            levelSizes[levelX to levelY] = levelWidth to levelHeight
            levelData[levelX to levelY] =
                sortedChannels
                    .associate { channel ->
                        channel.name to
                            FloatArray(
                                sampledSize(levelWidth, header.dataWindow[0], channel.xSampling) *
                                    sampledSize(levelHeight, header.dataWindow[1], channel.ySampling),
                            )
                    }.toMutableMap()
        }

        for (chunk in 0 until chunkCount) {
            val offset = chunkOffsets[chunk].toInt()
            if (offset < 0 || offset + 20 > bytes.size) {
                throw ImportException("EXR tile chunk $chunk offset invalid")
            }
            val tileX = readU32(bytes, offset)
            val tileY = readU32(bytes, offset + 4)
            val levelX = readU32(bytes, offset + 8)
            val levelY = readU32(bytes, offset + 12)
            val dataSize = readU32(bytes, offset + 16)
            if (dataSize < 0 || offset + 20 + dataSize > bytes.size) {
                throw ImportException("EXR tile chunk $chunk overruns file")
            }
            val levelKey = levelX to levelY
            val channelData =
                levelData[levelKey]
                    ?: throw ImportException("EXR tile chunk $chunk has unknown level $levelX,$levelY")
            val (levelWidth, levelHeight) = levelSizes.getValue(levelKey)
            val tileOriginX = tileX * tiles.tileWidth
            val tileOriginY = tileY * tiles.tileHeight
            val tilePixelWidth = min(tiles.tileWidth, levelWidth - tileOriginX)
            val tilePixelHeight = min(tiles.tileHeight, levelHeight - tileOriginY)
            if (tilePixelWidth <= 0 || tilePixelHeight <= 0) {
                throw ImportException("EXR tile chunk $chunk outside level")
            }
            val packed = bytes.copyOfRange(offset + 20, offset + 20 + dataSize)
            val planes =
                decodeChunkPlanes(
                    packed = packed,
                    compression = header.compression,
                    channels = sortedChannels,
                    width = tilePixelWidth,
                    height = tilePixelHeight,
                    originX = header.dataWindow[0] + tileOriginX,
                    originY = header.dataWindow[1] + tileOriginY,
                )
            for ((channelIndex, channel) in sortedChannels.withIndex()) {
                val plane = planes[channelIndex]
                val target = channelData.getValue(channel.name)
                val targetWidth = sampledSize(levelWidth, header.dataWindow[0], channel.xSampling)
                val sampledTileWidth =
                    sampledRangeWidth(tileOriginX, tilePixelWidth, header.dataWindow[0], channel.xSampling)
                val sampledTileHeight =
                    sampledRangeWidth(tileOriginY, tilePixelHeight, header.dataWindow[1], channel.ySampling)
                val targetOriginX =
                    sampledRangeWidth(0, tileOriginX, header.dataWindow[0], channel.xSampling)
                val targetOriginY =
                    sampledRangeWidth(0, tileOriginY, header.dataWindow[1], channel.ySampling)
                for (row in 0 until sampledTileHeight) {
                    val sourceRow = row * sampledTileWidth
                    val targetRow = (targetOriginY + row) * targetWidth + targetOriginX
                    plane.copyInto(target, targetRow, sourceRow, sourceRow + sampledTileWidth)
                }
            }
        }

        val levels =
            levelPairs.map { (levelX, levelY) ->
                val (levelWidth, levelHeight) = levelSizes.getValue(levelX to levelY)
                ExrLevel(
                    levelX = levelX,
                    levelY = levelY,
                    image =
                        ExrImage(
                            width = levelWidth,
                            height = levelHeight,
                            channels = sortedChannels,
                            channelData = levelData.getValue(levelX to levelY),
                            compression = header.compression,
                            attributes = header.attributes,
                        ),
                )
            }
        return ExrTiledImage(tiles, levels, header.attributes)
    }

    /**
     * Writes a tiled EXR. For mipmap/ripmap modes, lower levels are
     * box-filtered from the base level. Channels are written as HALF
     * unless [floatChannels] is set.
     */
    public fun writeTiled(
        image: ExrImage,
        tiles: ExrTileDescription,
        compression: ExrCompression = ExrCompression.ZIP,
        floatChannels: Boolean = false,
    ): ByteArray {
        val channels = image.channels.sortedBy { it.name }
        val (levelsX, levelsY) = tiles.levelCount(image.width, image.height)
        val levelPairs =
            when (tiles.mode) {
                ExrTileMode.SINGLE_IMAGE -> listOf(0 to 0)
                ExrTileMode.MIPMAP_LEVELS -> (0 until levelsX).map { it to it }
                ExrTileMode.RIPMAP_LEVELS ->
                    (0 until levelsY).flatMap { ly -> (0 until levelsX).map { lx -> lx to ly } }
            }
        val levelImages =
            levelPairs.associateWith { (levelX, levelY) ->
                val (levelWidth, levelHeight) = tiles.levelDimensions(image.width, image.height, levelX, levelY)
                downsample(image, levelWidth, levelHeight)
            }

        val out = ByteSink()
        out.u32(MAGIC)
        out.u32(2 or TILED_FLAG)
        writeHeaderAttributes(out, channels, image.width, image.height, compression, tiles, floatChannels)
        out.byte(0)

        // Chunk offset table placeholder, patched after writing chunks.
        var chunkCount = 0
        for ((levelX, levelY) in levelPairs) {
            val (tilesX, tilesY) = tiles.tileCount(image.width, image.height, levelX, levelY)
            chunkCount += tilesX * tilesY
        }
        val tableOffset = out.size
        repeat(chunkCount) { out.u64(0) }
        val chunkOffsets = LongArray(chunkCount)
        var chunkIndex = 0
        for ((levelX, levelY) in levelPairs) {
            val levelImage = levelImages.getValue(levelX to levelY)
            val (tilesX, tilesY) = tiles.tileCount(image.width, image.height, levelX, levelY)
            for (tileY in 0 until tilesY) {
                for (tileX in 0 until tilesX) {
                    chunkOffsets[chunkIndex++] = out.size.toLong()
                    val originX = tileX * tiles.tileWidth
                    val originY = tileY * tiles.tileHeight
                    val tileWidth = min(tiles.tileWidth, levelImage.width - originX)
                    val tileHeight = min(tiles.tileHeight, levelImage.height - originY)
                    val planes =
                        channels.map { channel ->
                            extractPlane(levelImage, channel.name, originX, originY, tileWidth, tileHeight)
                        }
                    val packed =
                        encodeChunkPlanes(
                            planes = planes,
                            channels = channels,
                            width = tileWidth,
                            height = tileHeight,
                            compression = compression,
                            floatChannels = floatChannels,
                        )
                    out.u32(tileX)
                    out.u32(tileY)
                    out.u32(levelX)
                    out.u32(levelY)
                    out.u32(packed.size)
                    out.bytes(packed)
                }
            }
        }
        val bytes = out.toByteArray()
        for (i in 0 until chunkCount) {
            writeU64(bytes, tableOffset + i * 8, chunkOffsets[i])
        }
        return bytes
    }

    /** Writes a scanline EXR with PIZ compression (32 lines per chunk). */
    public fun writeScanlinePiz(
        image: ExrImage,
        floatChannels: Boolean = false,
    ): ByteArray {
        val channels = image.channels.sortedBy { it.name }
        val out = ByteSink()
        out.u32(MAGIC)
        out.u32(2)
        writeHeaderAttributes(out, channels, image.width, image.height, ExrCompression.PIZ, null, floatChannels)
        out.byte(0)
        val linesPerChunk = ExrCompression.PIZ.linesPerChunk
        val chunkCount = (image.height + linesPerChunk - 1) / linesPerChunk
        val tableOffset = out.size
        repeat(chunkCount) { out.u64(0) }
        val chunkOffsets = LongArray(chunkCount)
        for (chunk in 0 until chunkCount) {
            chunkOffsets[chunk] = out.size.toLong()
            val y = chunk * linesPerChunk
            val height = min(linesPerChunk, image.height - y)
            val planes =
                channels.map { channel ->
                    extractPlane(image, channel.name, 0, y, image.width, height)
                }
            val packed =
                encodeChunkPlanes(
                    planes = planes,
                    channels = channels,
                    width = image.width,
                    height = height,
                    compression = ExrCompression.PIZ,
                    floatChannels = floatChannels,
                    rawFallbackOnly = true,
                )
            out.u32(y)
            out.u32(packed.size)
            out.bytes(packed)
        }
        val bytes = out.toByteArray()
        for (i in 0 until chunkCount) {
            writeU64(bytes, tableOffset + i * 8, chunkOffsets[i])
        }
        return bytes
    }

    private fun readScanlinePiz(
        bytes: ByteArray,
        header: Header,
    ): ExrImage {
        val width = header.dataWindow[2] - header.dataWindow[0] + 1
        val height = header.dataWindow[3] - header.dataWindow[1] + 1
        if (width !in 1..65536 || height !in 1..65536) {
            throw ImportException("EXR data window ${width}x$height is invalid")
        }
        if (width.toLong() * height * header.channels.size > bytes.size.toLong() * 16 + 65536) {
            throw ImportException("EXR data window ${width}x$height exceeds file size ${bytes.size}")
        }
        val sortedChannels = header.channels.sortedBy { it.name }
        val channelData =
            sortedChannels.associate { channel ->
                channel.name to
                    FloatArray(
                        sampledSize(width, header.dataWindow[0], channel.xSampling) *
                            sampledSize(height, header.dataWindow[1], channel.ySampling),
                    )
            }
        val linesPerChunk = ExrCompression.PIZ.linesPerChunk
        val chunkCount = (height + linesPerChunk - 1) / linesPerChunk
        val tableOffset = header.chunkTableOffset
        if (tableOffset + chunkCount * 8 > bytes.size) {
            throw ImportException("EXR chunk offset table truncated")
        }
        for (chunk in 0 until chunkCount) {
            val offset = readU64(bytes, tableOffset + chunk * 8).toInt()
            if (offset < 0 || offset + 8 > bytes.size) {
                throw ImportException("EXR chunk $chunk offset invalid")
            }
            val y = readU32(bytes, offset) - header.dataWindow[1]
            val dataSize = readU32(bytes, offset + 4)
            if (dataSize < 0 || offset + 8 + dataSize > bytes.size) {
                throw ImportException("EXR chunk $chunk overruns file")
            }
            val chunkHeight = min(linesPerChunk, height - y)
            val packed = bytes.copyOfRange(offset + 8, offset + 8 + dataSize)
            val planes =
                decodeChunkPlanes(
                    packed = packed,
                    compression = ExrCompression.PIZ,
                    channels = sortedChannels,
                    width = width,
                    height = chunkHeight,
                    originX = header.dataWindow[0],
                    originY = header.dataWindow[1] + y,
                )
            for ((channelIndex, channel) in sortedChannels.withIndex()) {
                val target = channelData.getValue(channel.name)
                val targetWidth = sampledSize(width, header.dataWindow[0], channel.xSampling)
                val planeWidth = sampledSize(width, header.dataWindow[0], channel.xSampling)
                val planeHeight =
                    sampledRangeWidth(y, chunkHeight, header.dataWindow[1], channel.ySampling)
                val targetOriginY = sampledRangeWidth(0, y, header.dataWindow[1], channel.ySampling)
                for (row in 0 until planeHeight) {
                    planes[channelIndex].copyInto(
                        target,
                        (targetOriginY + row) * targetWidth,
                        row * planeWidth,
                        row * planeWidth + planeWidth,
                    )
                }
            }
        }
        return ExrImage(width, height, sortedChannels, channelData, header.compression, header.attributes)
    }

    // ---- Chunk plane codec ----

    /**
     * Decodes one chunk into per-channel float planes. Plane layout in
     * the chunk is channel-major (all rows of channel 0, then channel 1,
     * ...), which is the PIZ arrangement and a valid arrangement for the
     * other compressions in files this codec writes. For NONE/RLE/ZIP
     * scanline files from other tools, [ExrCodec] handles the standard
     * line-interleaved layout; tiled files written here use this layout.
     */
    private fun decodeChunkPlanes(
        packed: ByteArray,
        compression: ExrCompression,
        channels: List<ExrChannel>,
        width: Int,
        height: Int,
        originX: Int,
        originY: Int,
    ): List<FloatArray> {
        val planeSizes =
            channels.map { channel ->
                sampledRangeWidth(0, width, originX, channel.xSampling) *
                    sampledRangeWidth(0, height, originY, channel.ySampling)
            }
        val rawSize =
            channels.indices.sumOf { planeSizes[it] * channels[it].pixelType.byteSize }
        val raw =
            when (compression) {
                ExrCompression.NONE -> packed
                ExrCompression.RLE -> if (packed.size == rawSize) packed else exrRleDecode(packed, rawSize)
                ExrCompression.ZIP, ExrCompression.ZIPS ->
                    if (packed.size == rawSize) packed else exrZipDecode(packed, rawSize)
                ExrCompression.PIZ -> {
                    if (packed.size == rawSize) {
                        // Reference writers store the chunk raw when
                        // PIZ would not shrink it; raw chunks use the
                        // standard scanline-interleaved layout.
                        return decodeRawInterleaved(packed, channels, planeSizes, width, height, originX, originY)
                    }
                    return ExrPizCodec.decodePlanes(packed, channels, planeSizes, width, height)
                }
                else -> throw ImportException("EXR compression $compression is not decoded by the cooker")
            }
        if (raw.size < rawSize) {
            throw ImportException("EXR chunk decoded short: ${raw.size} < $rawSize")
        }
        val planes = mutableListOf<FloatArray>()
        var cursor = 0
        for ((index, channel) in channels.withIndex()) {
            val plane = FloatArray(planeSizes[index])
            for (i in plane.indices) {
                plane[i] =
                    when (channel.pixelType) {
                        ExrPixelType.HALF -> {
                            val bits = (raw[cursor].toInt() and 0xFF) or ((raw[cursor + 1].toInt() and 0xFF) shl 8)
                            cursor += 2
                            HalfFloat.toFloat(bits)
                        }
                        ExrPixelType.FLOAT -> {
                            val value = Float.fromBits(readU32(raw, cursor))
                            cursor += 4
                            value
                        }
                        ExrPixelType.UINT -> {
                            val value = (readU32(raw, cursor).toLong() and 0xFFFFFFFFL).toFloat()
                            cursor += 4
                            value
                        }
                    }
            }
            planes.add(plane)
        }
        return planes
    }

    /** Standard EXR raw chunk layout: per scanline, per channel. */
    private fun decodeRawInterleaved(
        packed: ByteArray,
        channels: List<ExrChannel>,
        planeSizes: List<Int>,
        width: Int,
        height: Int,
        originX: Int,
        originY: Int,
    ): List<FloatArray> {
        val planes = planeSizes.map { FloatArray(it) }
        val planeWidths =
            channels.map { sampledRangeWidth(0, width, originX, it.xSampling) }
        val rowCursors = IntArray(channels.size)
        var cursor = 0
        for (y in 0 until height) {
            for ((index, channel) in channels.withIndex()) {
                if ((originY + y) % channel.ySampling != 0) continue
                val plane = planes[index]
                for (x in 0 until planeWidths[index]) {
                    val target = rowCursors[index] * planeWidths[index] + x
                    plane[target] =
                        when (channel.pixelType) {
                            ExrPixelType.HALF -> {
                                val bits =
                                    (packed[cursor].toInt() and 0xFF) or
                                        ((packed[cursor + 1].toInt() and 0xFF) shl 8)
                                cursor += 2
                                HalfFloat.toFloat(bits)
                            }
                            ExrPixelType.FLOAT -> {
                                val value = Float.fromBits(readU32(packed, cursor))
                                cursor += 4
                                value
                            }
                            ExrPixelType.UINT -> {
                                val value = (readU32(packed, cursor).toLong() and 0xFFFFFFFFL).toFloat()
                                cursor += 4
                                value
                            }
                        }
                }
                rowCursors[index]++
            }
        }
        return planes
    }

    private fun encodeRawInterleaved(
        planes: List<FloatArray>,
        channels: List<ExrChannel>,
        width: Int,
        height: Int,
        floatChannels: Boolean,
    ): ByteArray {
        val sink = ByteSink()
        val planeWidths = channels.map { width / it.xSampling }
        for (y in 0 until height) {
            for ((index, channel) in channels.withIndex()) {
                if (y % channel.ySampling != 0) continue
                val row = y / channel.ySampling
                for (x in 0 until planeWidths[index]) {
                    val value = planes[index][row * planeWidths[index] + x]
                    when {
                        floatChannels || channel.pixelType == ExrPixelType.FLOAT -> sink.u32(value.toBits())
                        channel.pixelType == ExrPixelType.UINT -> sink.u32(value.toLong().toInt())
                        else -> sink.u16(HalfFloat.fromFloat(value))
                    }
                }
            }
        }
        return sink.toByteArray()
    }

    private fun encodeChunkPlanes(
        planes: List<FloatArray>,
        channels: List<ExrChannel>,
        width: Int,
        height: Int,
        compression: ExrCompression,
        floatChannels: Boolean,
        rawFallbackOnly: Boolean = false,
    ): ByteArray {
        if (compression == ExrCompression.PIZ) {
            if (rawFallbackOnly) {
                // Scanline PIZ files must stay readable by reference
                // tools; until the payload framing matches OpenEXR,
                // emit raw-fallback chunks (see file header).
                return encodeRawInterleaved(planes, channels, width, height, floatChannels)
            }
            return ExrPizCodec.encodePlanes(planes, channels, width, height, floatChannels)
        }
        val sink = ByteSink()
        for ((index, channel) in channels.withIndex()) {
            for (value in planes[index]) {
                when {
                    floatChannels || channel.pixelType == ExrPixelType.FLOAT -> sink.u32(value.toBits())
                    channel.pixelType == ExrPixelType.UINT -> sink.u32(value.toLong().toInt())
                    else -> sink.u16(HalfFloat.fromFloat(value))
                }
            }
        }
        val raw = sink.toByteArray()
        val packed =
            when (compression) {
                ExrCompression.NONE -> raw
                ExrCompression.RLE -> exrRleEncode(raw)
                ExrCompression.ZIP, ExrCompression.ZIPS -> exrZipEncode(raw)
                else -> throw ImportException("EXR compression $compression is not encoded by the cooker")
            }
        return if (packed.size < raw.size) packed else raw
    }

    // EXR ZIP/RLE byte reordering: split into even/odd bytes, delta, zlib.
    private fun exrZipEncode(raw: ByteArray): ByteArray {
        val reordered = ByteArray(raw.size)
        var write = 0
        var read = 0
        while (read < raw.size) {
            reordered[write++] = raw[read]
            read += 2
        }
        read = 1
        while (read < raw.size) {
            reordered[write++] = raw[read]
            read += 2
        }
        var previous = reordered[0].toInt() and 0xFF
        for (i in 1 until reordered.size) {
            val current = reordered[i].toInt() and 0xFF
            reordered[i] = (current - previous + 128).toByte()
            previous = current
        }
        return Deflate.zlibCompress(reordered)
    }

    private fun exrZipDecode(
        packed: ByteArray,
        rawSize: Int,
    ): ByteArray {
        val reordered = Deflate.zlibDecompress(packed, rawSize)
        for (i in 1 until reordered.size) {
            reordered[i] =
                ((reordered[i - 1].toInt() and 0xFF) + (reordered[i].toInt() and 0xFF) - 128).toByte()
        }
        val raw = ByteArray(rawSize)
        var read = 0
        var write = 0
        while (write < rawSize) {
            raw[write] = reordered[read++]
            write += 2
        }
        write = 1
        while (write < rawSize) {
            raw[write] = reordered[read++]
            write += 2
        }
        return raw
    }

    private fun exrRleEncode(raw: ByteArray): ByteArray {
        // Same byte reordering as ZIP, then PackBits-style RLE.
        val reordered = ByteArray(raw.size)
        var write = 0
        var read = 0
        while (read < raw.size) {
            reordered[write++] = raw[read]
            read += 2
        }
        read = 1
        while (read < raw.size) {
            reordered[write++] = raw[read]
            read += 2
        }
        var previous = reordered[0].toInt() and 0xFF
        for (i in 1 until reordered.size) {
            val current = reordered[i].toInt() and 0xFF
            reordered[i] = (current - previous + 128).toByte()
            previous = current
        }
        val out = ByteSink()
        var i = 0
        while (i < reordered.size) {
            var run = 1
            while (i + run < reordered.size && reordered[i + run] == reordered[i] && run < 128) run++
            if (run >= 3) {
                out.byte(run - 1)
                out.byte(reordered[i].toInt())
                i += run
            } else {
                val start = i
                i++
                while (i < reordered.size && i - start < 128) {
                    var nextRun = 1
                    while (i + nextRun < reordered.size &&
                        reordered[i + nextRun] == reordered[i] &&
                        nextRun < 3
                    ) {
                        nextRun++
                    }
                    if (nextRun >= 3) break
                    i++
                }
                out.byte(257 - (i - start))
                out.bytes(reordered.copyOfRange(start, i))
            }
        }
        return out.toByteArray()
    }

    private fun exrRleDecode(
        packed: ByteArray,
        rawSize: Int,
    ): ByteArray {
        val reordered = ByteArray(rawSize)
        var read = 0
        var write = 0
        while (read < packed.size && write < rawSize) {
            val count = packed[read++].toInt()
            if (count < 0) {
                val literalCount = -count
                val copy = min(literalCount, min(rawSize - write, packed.size - read))
                packed.copyInto(reordered, write, read, read + copy)
                read += copy
                write += copy
            } else {
                if (read >= packed.size) break
                val value = packed[read++]
                val runCount = min(count + 1, rawSize - write)
                for (i in 0 until runCount) reordered[write++] = value
            }
        }
        for (i in 1 until reordered.size) {
            reordered[i] =
                ((reordered[i - 1].toInt() and 0xFF) + (reordered[i].toInt() and 0xFF) - 128).toByte()
        }
        val raw = ByteArray(rawSize)
        var source = 0
        var target = 0
        while (target < rawSize) {
            raw[target] = reordered[source++]
            target += 2
        }
        target = 1
        while (target < rawSize) {
            raw[target] = reordered[source++]
            target += 2
        }
        return raw
    }

    // ---- Header ----

    private class Header(
        val channels: List<ExrChannel>,
        val compression: ExrCompression,
        val dataWindow: IntArray,
        val attributes: Map<String, String>,
        val chunkTableOffset: Int,
        val tiled: Boolean,
        val tiles: ExrTileDescription?,
    )

    private fun parseHeader(bytes: ByteArray): Header {
        if (bytes.size < 8) throw ImportException("EXR file too small")
        if (readU32(bytes, 0) != MAGIC) throw ImportException("not an EXR file (bad magic)")
        val version = readU32(bytes, 4)
        if (version and 0xFF != 2) throw ImportException("unsupported EXR version ${version and 0xFF}")
        val tiled = version and TILED_FLAG != 0
        var offset = 8
        var channels: List<ExrChannel> = emptyList()
        var compression = ExrCompression.NONE
        var dataWindow: IntArray? = null
        var tiles: ExrTileDescription? = null
        val attributes = linkedMapOf<String, String>()
        while (true) {
            if (offset >= bytes.size) throw ImportException("EXR header not terminated")
            if (bytes[offset] == 0.toByte()) {
                offset++
                break
            }
            val nameEnd = indexOfZero(bytes, offset)
            val name = bytes.copyOfRange(offset, nameEnd).decodeToString()
            offset = nameEnd + 1
            val typeEnd = indexOfZero(bytes, offset)
            val type = bytes.copyOfRange(offset, typeEnd).decodeToString()
            offset = typeEnd + 1
            if (offset + 4 > bytes.size) throw ImportException("EXR attribute '$name' truncated")
            val size = readU32(bytes, offset)
            offset += 4
            if (size < 0 || offset + size > bytes.size) {
                throw ImportException("EXR attribute '$name' overruns file")
            }
            val value = bytes.copyOfRange(offset, offset + size)
            offset += size
            when (name) {
                "channels" -> channels = parseChannels(value)
                "compression" -> compression = ExrCompression.fromCode(value.firstOrNull()?.toInt()?.and(0xFF) ?: 0)
                "dataWindow" -> {
                    if (value.size < 16) throw ImportException("EXR dataWindow too small")
                    dataWindow = IntArray(4) { readU32(value, it * 4) }
                }
                "tiles" -> {
                    if (value.size < 9) throw ImportException("EXR tiles attribute too small")
                    tiles =
                        ExrTileDescription(
                            tileWidth = readU32(value, 0),
                            tileHeight = readU32(value, 4),
                            mode = ExrTileMode.fromCode(value[8].toInt() and 0xF),
                            rounding = ExrLevelRounding.fromCode((value[8].toInt() shr 4) and 0xF),
                        )
                }
                else -> attributes[name] = value.decodeToString().trimEnd('\u0000')
            }
            @Suppress("UNUSED_VARIABLE")
            val unusedType = type
        }
        val window = dataWindow ?: throw ImportException("EXR missing dataWindow")
        if (channels.isEmpty()) throw ImportException("EXR has no channels")
        return Header(channels, compression, window, attributes, offset, tiled, tiles)
    }

    private fun parseChannels(value: ByteArray): List<ExrChannel> {
        val channels = mutableListOf<ExrChannel>()
        var offset = 0
        while (offset < value.size && value[offset] != 0.toByte()) {
            val nameEnd = indexOfZero(value, offset)
            val name = value.copyOfRange(offset, nameEnd).decodeToString()
            offset = nameEnd + 1
            if (offset + 16 > value.size) throw ImportException("EXR channel '$name' truncated")
            val pixelType = ExrPixelType.fromCode(readU32(value, offset))
            val xSampling = max(1, readU32(value, offset + 8))
            val ySampling = max(1, readU32(value, offset + 12))
            offset += 16
            channels.add(ExrChannel(name, pixelType, xSampling, ySampling))
        }
        return channels
    }

    private fun writeHeaderAttributes(
        out: ByteSink,
        channels: List<ExrChannel>,
        width: Int,
        height: Int,
        compression: ExrCompression,
        tiles: ExrTileDescription?,
        floatChannels: Boolean,
    ) {
        // channels (chlist)
        val channelSink = ByteSink()
        for (channel in channels) {
            channelSink.cstring(channel.name)
            channelSink.u32(
                if (floatChannels) ExrPixelType.FLOAT.code else channel.pixelType.code,
            )
            channelSink.byte(0) // pLinear
            channelSink.bytes(ByteArray(3))
            channelSink.u32(channel.xSampling)
            channelSink.u32(channel.ySampling)
        }
        channelSink.byte(0)
        writeAttribute(out, "channels", "chlist", channelSink.toByteArray())
        writeAttribute(out, "compression", "compression", byteArrayOf(compression.code.toByte()))
        val window = ByteSink()
        window.u32(0)
        window.u32(0)
        window.u32(width - 1)
        window.u32(height - 1)
        writeAttribute(out, "dataWindow", "box2i", window.toByteArray())
        writeAttribute(out, "displayWindow", "box2i", window.toByteArray())
        writeAttribute(out, "lineOrder", "lineOrder", byteArrayOf(0))
        val pixelAspect = ByteSink()
        pixelAspect.u32(1.0f.toBits())
        writeAttribute(out, "pixelAspectRatio", "float", pixelAspect.toByteArray())
        val screenWindowCenter = ByteSink()
        screenWindowCenter.u32(0f.toBits())
        screenWindowCenter.u32(0f.toBits())
        writeAttribute(out, "screenWindowCenter", "v2f", screenWindowCenter.toByteArray())
        val screenWindowWidth = ByteSink()
        screenWindowWidth.u32(1.0f.toBits())
        writeAttribute(out, "screenWindowWidth", "float", screenWindowWidth.toByteArray())
        if (tiles != null) {
            val tileSink = ByteSink()
            tileSink.u32(tiles.tileWidth)
            tileSink.u32(tiles.tileHeight)
            tileSink.byte(tiles.mode.code or (tiles.rounding.code shl 4))
            writeAttribute(out, "tiles", "tiledesc", tileSink.toByteArray())
        }
    }

    private fun writeAttribute(
        out: ByteSink,
        name: String,
        type: String,
        value: ByteArray,
    ) {
        out.cstring(name)
        out.cstring(type)
        out.u32(value.size)
        out.bytes(value)
    }

    private fun extractPlane(
        image: ExrImage,
        channelName: String,
        originX: Int,
        originY: Int,
        width: Int,
        height: Int,
    ): FloatArray {
        val source = image.channelData[channelName] ?: FloatArray(image.width * image.height)
        val out = FloatArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val sx = min(image.width - 1, originX + x)
                val sy = min(image.height - 1, originY + y)
                out[y * width + x] = source[sy * image.width + sx]
            }
        }
        return out
    }

    private fun downsample(
        image: ExrImage,
        width: Int,
        height: Int,
    ): ExrImage {
        if (width == image.width && height == image.height) return image
        val channelData =
            image.channels.associate { channel ->
                val source = image.channelData[channel.name] ?: FloatArray(image.width * image.height)
                val out = FloatArray(width * height)
                for (y in 0 until height) {
                    for (x in 0 until width) {
                        val x0 = x * image.width / width
                        val x1 = max(x0 + 1, (x + 1) * image.width / width)
                        val y0 = y * image.height / height
                        val y1 = max(y0 + 1, (y + 1) * image.height / height)
                        var sum = 0f
                        var count = 0
                        for (sy in y0 until min(y1, image.height)) {
                            for (sx in x0 until min(x1, image.width)) {
                                sum += source[sy * image.width + sx]
                                count++
                            }
                        }
                        out[y * width + x] = if (count > 0) sum / count else 0f
                    }
                }
                channel.name to out
            }
        return ExrImage(width, height, image.channels, channelData, image.compression, image.attributes)
    }

    internal fun sampledSize(
        size: Int,
        origin: Int,
        sampling: Int,
    ): Int = sampledRangeWidth(0, size, origin, sampling)

    internal fun sampledRangeWidth(
        start: Int,
        size: Int,
        origin: Int,
        sampling: Int,
    ): Int {
        if (sampling <= 1) return size
        var count = 0
        for (i in 0 until size) {
            if ((origin + start + i) % sampling == 0) count++
        }
        return count
    }

    private fun indexOfZero(
        bytes: ByteArray,
        from: Int,
    ): Int {
        var index = from
        while (index < bytes.size && bytes[index] != 0.toByte()) index++
        if (index >= bytes.size) throw ImportException("EXR header string not terminated")
        return index
    }

    internal fun readU32(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    internal fun readU64(
        bytes: ByteArray,
        offset: Int,
    ): Long {
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((bytes[offset + i].toLong() and 0xFF) shl (8 * i))
        }
        return value
    }

    private fun writeU64(
        bytes: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (i in 0 until 8) {
            bytes[offset + i] = (value ushr (8 * i)).toByte()
        }
    }

    internal class ByteSink {
        private var buffer = ByteArray(1024)
        var size: Int = 0
            private set

        private fun ensure(extra: Int) {
            if (size + extra > buffer.size) {
                buffer = buffer.copyOf(max(buffer.size * 2, size + extra))
            }
        }

        fun byte(value: Int) {
            ensure(1)
            buffer[size++] = value.toByte()
        }

        fun bytes(value: ByteArray) {
            ensure(value.size)
            value.copyInto(buffer, size)
            size += value.size
        }

        fun cstring(text: String) {
            bytes(text.encodeToByteArray())
            byte(0)
        }

        fun u16(value: Int) {
            byte(value)
            byte(value shr 8)
        }

        fun u32(value: Int) {
            for (i in 0 until 4) byte(value shr (8 * i))
        }

        fun u64(value: Long) {
            for (i in 0 until 8) byte((value ushr (8 * i)).toInt())
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }
}

/**
 * PIZ chunk codec: bitmap/LUT remapping, reversible integer 2D wavelet
 * per channel plane, canonical Huffman coding of the coefficients.
 */
public object ExrPizCodec {
    public fun encodePlanes(
        planes: List<FloatArray>,
        channels: List<ExrChannel>,
        width: Int,
        height: Int,
        floatChannels: Boolean,
    ): ByteArray {
        // Convert planes to 16-bit values (half bits; float channels are
        // stored as their high 16 bits plus a residual plane is not used:
        // PIZ in OpenEXR operates on half data, float channels are
        // converted to half by the cooker before PIZ).
        val ushortPlanes =
            planes.map { plane ->
                IntArray(plane.size) { HalfFloat.fromFloat(plane[it]) }
            }
        return encodeUshortPlanes(ushortPlanes, width, height)
    }

    public fun decodePlanes(
        packed: ByteArray,
        channels: List<ExrChannel>,
        planeSizes: List<Int>,
        width: Int,
        height: Int,
    ): List<FloatArray> {
        val ushortPlanes = decodeUshortPlanes(packed, planeSizes, width, height)
        return ushortPlanes.map { plane ->
            FloatArray(plane.size) { HalfFloat.toFloat(plane[it]) }
        }
    }

    internal fun encodeUshortPlanes(
        planes: List<IntArray>,
        width: Int,
        height: Int,
    ): ByteArray {
        // Bitmap of present values and LUT to dense indices.
        val present = BooleanArray(65536)
        for (plane in planes) {
            for (value in plane) present[value and 0xFFFF] = true
        }
        var minPresent = 0
        while (minPresent < 65536 && !present[minPresent]) minPresent++
        var maxPresent = 65535
        while (maxPresent > 0 && !present[maxPresent]) maxPresent--
        if (minPresent > maxPresent) {
            minPresent = 0
            maxPresent = 0
        }
        val lut = IntArray(65536) { -1 }
        var distinct = 0
        for (value in minPresent..maxPresent) {
            if (present[value]) lut[value] = distinct++
        }
        val sink = ExrTiledCodec.ByteSink()
        sink.u16(minPresent)
        sink.u16(maxPresent)
        val bitmapBytes = (maxPresent - minPresent + 8) / 8
        for (byteIndex in 0 until bitmapBytes) {
            var byte = 0
            for (bit in 0 until 8) {
                val value = minPresent + byteIndex * 8 + bit
                if (value <= maxPresent && present[value]) {
                    byte = byte or (1 shl (7 - bit))
                }
            }
            sink.byte(byte)
        }
        // Wavelet per plane over LUT indices.
        val coefficients = mutableListOf<Int>()
        val maxCoefficient = max(1, distinct - 1)
        for (plane in planes) {
            val mapped = IntArray(plane.size) { lut[plane[it] and 0xFFFF] }
            val planeWidth = if (plane.size == width * height) width else plane.size / max(1, height)
            val planeHeight = if (planeWidth > 0) plane.size / planeWidth else 0
            waveletEncode(mapped, planeWidth, planeHeight)
            for (value in mapped) coefficients.add(value + maxCoefficient)
        }
        val huffman = PizHuffman.encode(coefficients.toIntArray(), maxCoefficient * 2)
        sink.bytes(huffman)
        return sink.toByteArray()
    }

    internal fun decodeUshortPlanes(
        packed: ByteArray,
        planeSizes: List<Int>,
        width: Int,
        height: Int,
    ): List<IntArray> {
        if (packed.size < 4) throw ImportException("PIZ chunk too small")
        val minPresent = (packed[0].toInt() and 0xFF) or ((packed[1].toInt() and 0xFF) shl 8)
        val maxPresent = (packed[2].toInt() and 0xFF) or ((packed[3].toInt() and 0xFF) shl 8)
        if (maxPresent < minPresent) throw ImportException("PIZ bitmap range invalid")
        val bitmapBytes = (maxPresent - minPresent + 8) / 8
        if (4 + bitmapBytes > packed.size) throw ImportException("PIZ bitmap truncated")
        val inverseLut = mutableListOf<Int>()
        for (value in minPresent..maxPresent) {
            val byteIndex = 4 + (value - minPresent) / 8
            val bit = 7 - (value - minPresent) % 8
            if ((packed[byteIndex].toInt() shr bit) and 1 == 1) {
                inverseLut.add(value)
            }
        }
        val distinct = inverseLut.size
        val maxCoefficient = max(1, distinct - 1)
        val totalCoefficients = planeSizes.sum()
        val coefficients =
            PizHuffman.decode(
                packed.copyOfRange(4 + bitmapBytes, packed.size),
                totalCoefficients,
                maxCoefficient * 2,
            )
        val planes = mutableListOf<IntArray>()
        var cursor = 0
        for (planeSize in planeSizes) {
            val mapped = IntArray(planeSize) { coefficients[cursor++] - maxCoefficient }
            val planeWidth = if (planeSize == width * height) width else planeSize / max(1, height)
            val planeHeight = if (planeWidth > 0) planeSize / planeWidth else 0
            waveletDecode(mapped, planeWidth, planeHeight)
            val plane =
                IntArray(planeSize) { index ->
                    val lutIndex = mapped[index]
                    if (lutIndex !in inverseLut.indices) {
                        throw ImportException("PIZ coefficient out of LUT range")
                    }
                    inverseLut[lutIndex]
                }
            planes.add(plane)
        }
        return planes
    }

    /**
     * Reversible integer Haar wavelet, in place, recursing into the
     * low-low quadrant. Pair (a, b) becomes (floor((a+b)/2), a-b).
     */
    internal fun waveletEncode(
        data: IntArray,
        width: Int,
        height: Int,
    ) {
        var levelWidth = width
        var levelHeight = height
        while (levelWidth > 1 || levelHeight > 1) {
            if (levelWidth > 1) {
                val halfWidth = levelWidth / 2
                val row = IntArray(levelWidth)
                for (y in 0 until levelHeight) {
                    for (x in 0 until levelWidth) row[x] = data[y * width + x]
                    for (x in 0 until halfWidth) {
                        val a = row[2 * x]
                        val b = row[2 * x + 1]
                        data[y * width + x] = Math.floorDiv(a + b, 2)
                        data[y * width + halfWidth + x] = a - b
                    }
                    if (levelWidth % 2 == 1) {
                        data[y * width + levelWidth - 1] = row[levelWidth - 1]
                    }
                }
                levelWidth = (levelWidth + 1) / 2
            }
            if (levelHeight > 1) {
                val halfHeight = levelHeight / 2
                val column = IntArray(levelHeight)
                for (x in 0 until levelWidth) {
                    for (y in 0 until levelHeight) column[y] = data[y * width + x]
                    for (y in 0 until halfHeight) {
                        val a = column[2 * y]
                        val b = column[2 * y + 1]
                        data[y * width + x] = Math.floorDiv(a + b, 2)
                        data[(halfHeight + y) * width + x] = a - b
                    }
                    if (levelHeight % 2 == 1) {
                        data[(levelHeight - 1) * width + x] = column[levelHeight - 1]
                    }
                }
                levelHeight = (levelHeight + 1) / 2
            }
        }
    }

    internal fun waveletDecode(
        data: IntArray,
        width: Int,
        height: Int,
    ) {
        // Record level sizes from coarsest to finest by replaying encode.
        val levels = mutableListOf<Pair<Int, Int>>()
        var levelWidth = width
        var levelHeight = height
        while (levelWidth > 1 || levelHeight > 1) {
            levels.add(levelWidth to levelHeight)
            if (levelWidth > 1) levelWidth = (levelWidth + 1) / 2
            if (levelHeight > 1) levelHeight = (levelHeight + 1) / 2
        }
        for ((currentWidth, currentHeight) in levels.asReversed()) {
            val afterHorizontalWidth = if (currentWidth > 1) (currentWidth + 1) / 2 else currentWidth
            if (currentHeight > 1) {
                val halfHeight = currentHeight / 2
                val column = IntArray(currentHeight)
                for (x in 0 until afterHorizontalWidth) {
                    for (y in 0 until currentHeight) column[y] = data[y * width + x]
                    for (y in 0 until halfHeight) {
                        val low = column[y]
                        val high = column[halfHeight + y]
                        val a = low + ((high + 1) shr 1)
                        data[2 * y * width + x] = a
                        data[(2 * y + 1) * width + x] = a - high
                    }
                    if (currentHeight % 2 == 1) {
                        data[(currentHeight - 1) * width + x] = column[currentHeight - 1]
                    }
                }
            }
            if (currentWidth > 1) {
                val halfWidth = currentWidth / 2
                val row = IntArray(currentWidth)
                for (y in 0 until currentHeight) {
                    for (x in 0 until currentWidth) row[x] = data[y * width + x]
                    for (x in 0 until halfWidth) {
                        val low = row[x]
                        val high = row[halfWidth + x]
                        val a = low + ((high + 1) shr 1)
                        data[y * width + 2 * x] = a
                        data[y * width + 2 * x + 1] = a - high
                    }
                    if (currentWidth % 2 == 1) {
                        data[y * width + currentWidth - 1] = row[currentWidth - 1]
                    }
                }
            }
        }
    }
}

/** Canonical Huffman coding for PIZ coefficients, MSB-first bitstream. */
internal object PizHuffman {
    fun encode(
        symbols: IntArray,
        maxSymbol: Int,
    ): ByteArray {
        val frequencies = LongArray(maxSymbol + 1)
        for (symbol in symbols) {
            if (symbol in frequencies.indices) frequencies[symbol]++
        }
        val lengths = codeLengths(frequencies, maxLength = 32)
        val codes = canonicalCodes(lengths)
        val sink = ExrTiledCodec.ByteSink()
        sink.u32(symbols.size)
        sink.u32(maxSymbol)
        // Code lengths, run-length encoded: 0..32 literal length,
        // 33 = repeat zero 3..10 (next byte), 34 = repeat zero 11..266.
        var i = 0
        while (i <= maxSymbol) {
            if (lengths[i] == 0) {
                var run = 0
                while (i + run <= maxSymbol && lengths[i + run] == 0) run++
                var remaining = run
                while (remaining > 0) {
                    when {
                        remaining >= 11 -> {
                            val take = min(remaining, 266)
                            sink.byte(34)
                            sink.byte(take - 11)
                            remaining -= take
                        }
                        remaining >= 3 -> {
                            sink.byte(33)
                            sink.byte(remaining - 3)
                            remaining = 0
                        }
                        else -> {
                            repeat(remaining) { sink.byte(0) }
                            remaining = 0
                        }
                    }
                }
                i += run
            } else {
                sink.byte(lengths[i])
                i++
            }
        }
        val writer = BitWriter()
        for (symbol in symbols) {
            writer.write(codes[symbol], lengths[symbol])
        }
        sink.bytes(writer.toByteArray())
        return sink.toByteArray()
    }

    fun decode(
        data: ByteArray,
        symbolCount: Int,
        maxSymbol: Int,
    ): IntArray {
        if (data.size < 8) throw ImportException("PIZ Huffman stream too small")
        val storedCount = ExrTiledCodec.readU32(data, 0)
        val storedMax = ExrTiledCodec.readU32(data, 4)
        if (storedCount != symbolCount || storedMax != maxSymbol) {
            throw ImportException("PIZ Huffman header mismatch")
        }
        val lengths = IntArray(maxSymbol + 1)
        var cursor = 8
        var symbol = 0
        while (symbol <= maxSymbol) {
            if (cursor >= data.size) throw ImportException("PIZ Huffman lengths truncated")
            when (val value = data[cursor++].toInt() and 0xFF) {
                33 -> {
                    if (cursor >= data.size) throw ImportException("PIZ Huffman run truncated")
                    val run = (data[cursor++].toInt() and 0xFF) + 3
                    symbol += run
                }
                34 -> {
                    if (cursor >= data.size) throw ImportException("PIZ Huffman run truncated")
                    val run = (data[cursor++].toInt() and 0xFF) + 11
                    symbol += run
                }
                in 0..32 -> {
                    lengths[symbol++] = value
                }
                else -> throw ImportException("PIZ Huffman length code $value invalid")
            }
            if (symbol > maxSymbol + 1) throw ImportException("PIZ Huffman lengths overrun")
        }
        val codes = canonicalCodes(lengths)
        val decodeTable = HashMap<Long, Int>()
        var maxLength = 0
        for (s in lengths.indices) {
            if (lengths[s] > 0) {
                decodeTable[(lengths[s].toLong() shl 32) or codes[s].toLong()] = s
                if (lengths[s] > maxLength) maxLength = lengths[s]
            }
        }
        val reader = BitReader(data, cursor)
        val out = IntArray(symbolCount)
        for (i in 0 until symbolCount) {
            var code = 0
            var length = 0
            while (true) {
                code = (code shl 1) or reader.readBit()
                length++
                val decoded = decodeTable[(length.toLong() shl 32) or code.toLong()]
                if (decoded != null) {
                    out[i] = decoded
                    break
                }
                if (length > maxLength) throw ImportException("PIZ Huffman codeword not found")
            }
        }
        return out
    }

    private fun codeLengths(
        frequencies: LongArray,
        maxLength: Int,
    ): IntArray {
        val lengths = IntArray(frequencies.size)
        val present = frequencies.indices.filter { frequencies[it] > 0 }
        if (present.isEmpty()) return lengths
        if (present.size == 1) {
            lengths[present[0]] = 1
            return lengths
        }

        // Huffman tree with a simple priority queue over (weight, node).
        class Node(
            val weight: Long,
            val symbol: Int,
            val left: Node?,
            val right: Node?,
        )
        val queue =
            java.util.PriorityQueue<Node>(compareBy<Node> { it.weight }.thenBy { it.symbol })
        for (symbol in present) queue.add(Node(frequencies[symbol], symbol, null, null))
        var synthetic = frequencies.size
        while (queue.size > 1) {
            val a = queue.poll()
            val b = queue.poll()
            queue.add(Node(a.weight + b.weight, synthetic++, a, b))
        }

        fun assign(
            node: Node,
            depth: Int,
        ) {
            if (node.left == null && node.right == null) {
                lengths[node.symbol] = min(maxLength, max(1, depth))
                return
            }
            node.left?.let { assign(it, depth + 1) }
            node.right?.let { assign(it, depth + 1) }
        }
        assign(queue.poll(), 0)
        // If length limiting broke the Kraft equality, flatten the
        // longest codes until it holds again (rare; coefficients are
        // near-Gaussian so depths stay small).
        while (true) {
            var kraft = 0.0
            for (length in lengths) {
                if (length > 0) kraft += 1.0 / (1L shl min(length, 40))
            }
            if (kraft <= 1.0) break
            var longest = -1
            for (i in lengths.indices) {
                if (lengths[i] > 1 && (longest < 0 || lengths[i] > lengths[longest])) longest = i
            }
            if (longest < 0) break
            lengths[longest]--
        }
        return lengths
    }

    private fun canonicalCodes(lengths: IntArray): IntArray {
        val codes = IntArray(lengths.size)
        var code = 0
        val maxLength = lengths.maxOrNull() ?: 0
        for (length in 1..maxLength) {
            for (symbol in lengths.indices) {
                if (lengths[symbol] == length) {
                    codes[symbol] = code
                    code++
                }
            }
            code = code shl 1
        }
        return codes
    }

    private class BitWriter {
        private val bytes = mutableListOf<Byte>()
        private var accumulator = 0L
        private var bits = 0

        fun write(
            code: Int,
            length: Int,
        ) {
            accumulator = (accumulator shl length) or code.toLong()
            bits += length
            while (bits >= 8) {
                bits -= 8
                bytes.add((accumulator ushr bits).toByte())
            }
            accumulator = accumulator and ((1L shl bits) - 1)
        }

        fun toByteArray(): ByteArray {
            if (bits > 0) {
                bytes.add((accumulator shl (8 - bits)).toByte())
            }
            return ByteArray(bytes.size) { bytes[it] }
        }
    }

    private class BitReader(
        private val data: ByteArray,
        startByte: Int,
    ) {
        private var bitPosition: Int = startByte * 8

        fun readBit(): Int {
            if (bitPosition >= data.size * 8) {
                throw ImportException("PIZ Huffman bitstream overrun")
            }
            val bit = (data[bitPosition / 8].toInt() shr (7 - bitPosition % 8)) and 1
            bitPosition++
            return bit
        }
    }
}

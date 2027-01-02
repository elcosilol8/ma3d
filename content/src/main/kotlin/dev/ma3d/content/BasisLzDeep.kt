package dev.ma3d.content

import kotlin.math.max

/**
 * Deep BasisLZ (KTX2 / ETC1S) container work: full structural
 * parse, validation, lossless transmuxing and transcode planning.
 *
 * Honest scope, unchanged from [BasisLzInspector]: the cooker does
 * not decode ETC1S pixels. ETC1S transcoding needs the endpoint /
 * selector codebook decoding and the slice Huffman stream of the
 * reference transcoder; no reference encoder was available in the
 * build environment to verify a reimplementation against, so
 * [BasisLzTransmux.decodeToRgba] fails with a named error instead
 * of producing wrong pixels. What is real and verified here:
 *
 * - a complete parse of the KTX2 header, level index, Data Format
 *   Descriptor (including sample records), key/value data and the
 *   supercompression global data sections,
 * - structural validation beyond the inspector: section overlap,
 *   slice overlap/gaps inside levels, descriptor coverage of
 *   levels/layers/faces, mip-chain consistency,
 * - lossless transmuxing that rebuilds the container without
 *   touching slice or codebook bytes: extract one
 *   level/layer/face as a standalone BasisLZ file, strip mip
 *   levels, and edit key/value metadata. The output re-parses
 *   through [BasisLzInspector] and keeps every payload byte,
 * - a transcode plan: exact output sizes per level for the
 *   formats a runtime transcoder would target, so the cooker can
 *   budget GPU memory before shipping a BasisLZ asset.
 */
public class BasisLzDfdSample(
    public val bitOffset: Int,
    public val bitLength: Int,
    public val channelId: Int,
    public val lower: Int,
    public val upper: Int,
)

@Suppress("LongParameterList") // DFD record: one field per spec word
public class BasisLzDfd(
    public val vendorId: Int,
    public val descriptorType: Int,
    public val version: Int,
    public val blockSize: Int,
    public val colorModel: Int,
    public val colorPrimaries: Int,
    public val transferFunction: Int,
    public val flags: Int,
    public val texelBlockWidth: Int,
    public val texelBlockHeight: Int,
    public val texelBlockDepth: Int,
    public val bytesPlane: IntArray,
    public val samples: List<BasisLzDfdSample>,
    public val raw: ByteArray,
) {
    /** True when the DFD declares the ETC1S colour model (163). */
    public val isEtc1s: Boolean get() = colorModel == BasisLzInspector.DFD_MODEL_ETC1S

    /** True when any sample is the alpha channel (id 15 in ETC1S DFDs). */
    public val hasAlphaSample: Boolean get() = samples.any { it.channelId == 15 }
}

public class BasisLzGlobalData(
    public val endpointCount: Int,
    public val selectorCount: Int,
    public val endpoints: ByteArray,
    public val selectors: ByteArray,
    public val tables: ByteArray,
    public val extended: ByteArray,
    public val images: List<BasisLzImage>,
) {
    /** Serialized size of the global data block. */
    public val byteLength: Int
        get() = 20 + images.size * 20 + endpoints.size + selectors.size + tables.size + extended.size

    public fun toByteArray(): ByteArray {
        val out = ByteArray(byteLength)
        writeU16(out, 0, endpointCount)
        writeU16(out, 2, selectorCount)
        writeU32(out, 4, endpoints.size)
        writeU32(out, 8, selectors.size)
        writeU32(out, 12, tables.size)
        writeU32(out, 16, extended.size)
        var cursor = 20
        for (image in images) {
            writeU32(out, cursor, image.imageFlags)
            writeU32(out, cursor + 4, image.rgbSliceByteOffset)
            writeU32(out, cursor + 8, image.rgbSliceByteLength)
            writeU32(out, cursor + 12, image.alphaSliceByteOffset)
            writeU32(out, cursor + 16, image.alphaSliceByteLength)
            cursor += 20
        }
        for (section in listOf(endpoints, selectors, tables, extended)) {
            section.copyInto(out, cursor)
            cursor += section.size
        }
        return out
    }
}

@Suppress("LongParameterList") // KTX2 container record
public class BasisLzContainer(
    public val width: Int,
    public val height: Int,
    public val depth: Int,
    public val layerCount: Int,
    public val faceCount: Int,
    public val levelCount: Int,
    public val vkFormat: Int,
    public val dfd: BasisLzDfd,
    public val keyValues: Map<String, ByteArray>,
    public val globalData: BasisLzGlobalData,
    /** Stored bytes per mip level, base level first. */
    public val levelData: List<ByteArray>,
    /** Uncompressed byte length recorded per level in the index. */
    public val levelUncompressed: LongArray,
) {
    public val hasAlpha: Boolean get() = globalData.images.any { it.hasAlpha }

    public fun levelWidth(level: Int): Int = max(1, width shr level)

    public fun levelHeight(level: Int): Int = max(1, height shr level)

    /** Image descriptors belonging to one level, in file order. */
    public fun imagesAtLevel(level: Int): List<BasisLzImage> = globalData.images.filter { it.level == level }

    /**
     * Descriptor for one image. Descriptors are ordered level by
     * level, then layer, then face, as the KTX2 specification
     * lays out the global data.
     */
    public fun image(
        level: Int,
        layer: Int,
        face: Int,
    ): BasisLzImage {
        val layers = max(1, layerCount)
        require(level in 0 until levelCount) { "level $level outside 0..<$levelCount" }
        require(layer in 0 until layers) { "layer $layer outside 0..<$layers" }
        require(face in 0 until faceCount) { "face $face outside 0..<$faceCount" }
        return globalData.images[(level * layers + layer) * faceCount + face]
    }

    /** Raw RGB or alpha slice bytes of one image. */
    public fun sliceBytes(
        image: BasisLzImage,
        alpha: Boolean = false,
    ): ByteArray {
        val level = levelData[image.level]
        val offset = if (alpha) image.alphaSliceByteOffset else image.rgbSliceByteOffset
        val length = if (alpha) image.alphaSliceByteLength else image.rgbSliceByteLength
        if (offset < 0 || length < 0 || offset + length > level.size) {
            throw ImportException("BasisLZ slice [$offset, ${offset + length}) outside level ${image.level}")
        }
        return level.copyOfRange(offset, offset + length)
    }

    /** Rebuilds the KTX2 file from the parsed parts. */
    public fun toByteArray(): ByteArray =
        BasisLzTransmux.assemble(
            width = width,
            height = height,
            depth = depth,
            layerCount = layerCount,
            faceCount = faceCount,
            vkFormat = vkFormat,
            dfd = dfd.raw,
            keyValues = keyValues,
            globalData = globalData,
            levelData = levelData,
            levelUncompressed = levelUncompressed,
        )
}

public object BasisLzDeep {
    private val IDENTIFIER: ByteArray =
        byteArrayOf(0xAB.toByte(), 0x4B, 0x54, 0x58, 0x20, 0x32, 0x30, 0xBB.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)

    /** Full structural parse; throws [ImportException] on corruption. */
    public fun parse(bytes: ByteArray): BasisLzContainer {
        if (!BasisLzInspector.isBasisLz(bytes)) {
            throw ImportException("not a BasisLZ KTX2 file")
        }
        // The inspector validates the layout first; the deep parse
        // then trusts its ranges and only adds section extraction.
        val report = BasisLzInspector.inspect(bytes)
        val dfdOffset = readU32(bytes, 48)
        val dfdLength = readU32(bytes, 52)
        val kvdOffset = readU32(bytes, 56)
        val kvdLength = readU32(bytes, 60)
        val sgdOffset = readU64(bytes, 64).toInt()
        val sgdLength = readU64(bytes, 72).toInt()
        val dfd = parseDfd(bytes.copyOfRange(dfdOffset, dfdOffset + dfdLength))
        val keyValues =
            if (kvdOffset > 0 && kvdLength > 0) {
                parseKeyValues(bytes.copyOfRange(kvdOffset, kvdOffset + kvdLength))
            } else {
                emptyMap()
            }
        val globalData = parseGlobalData(bytes, sgdOffset, sgdLength, report.images)
        val levelData = mutableListOf<ByteArray>()
        val levelUncompressed = LongArray(report.levelCount)
        for (level in 0 until report.levelCount) {
            val indexOffset = 80 + level * 24
            val offset = readU64(bytes, indexOffset).toInt()
            val stored = readU64(bytes, indexOffset + 8).toInt()
            levelUncompressed[level] = readU64(bytes, indexOffset + 16)
            levelData += bytes.copyOfRange(offset, offset + stored)
        }
        return BasisLzContainer(
            width = report.width,
            height = report.height,
            depth = report.depth,
            layerCount = report.layerCount,
            faceCount = report.faceCount,
            levelCount = report.levelCount,
            vkFormat = report.vkFormat,
            dfd = dfd,
            keyValues = keyValues,
            globalData = globalData,
            levelData = levelData,
            levelUncompressed = levelUncompressed,
        )
    }

    private fun parseDfd(raw: ByteArray): BasisLzDfd {
        if (raw.size < 24) throw ImportException("BasisLZ DFD too small: ${raw.size} bytes")
        val blockSize = readU16(raw, 10)
        val samples = mutableListOf<BasisLzDfdSample>()
        var cursor = 28
        // Sample records are 16 bytes each after the 28-byte fixed
        // part (header 12 + model..flags 4 + texel dims 3 +
        // bytesPlane 8 + one reserved byte). Guard against a
        // blockSize that disagrees with the actual DFD length.
        val sampleBytes = minOf(blockSize + 4, raw.size) - cursor
        if (sampleBytes > 0 && sampleBytes % 16 == 0) {
            while (cursor + 16 <= raw.size && cursor + 16 <= blockSize + 4) {
                samples +=
                    BasisLzDfdSample(
                        bitOffset = readU16(raw, cursor),
                        bitLength = raw[cursor + 2].toInt() and 0xFF,
                        channelId = raw[cursor + 3].toInt() and 0x0F,
                        lower = readU32(raw, cursor + 4),
                        upper = readU32(raw, cursor + 8),
                    )
                cursor += 16
            }
        }
        return BasisLzDfd(
            vendorId = readU16(raw, 4),
            descriptorType = readU16(raw, 6),
            version = readU16(raw, 8),
            blockSize = blockSize,
            colorModel = raw[12].toInt() and 0xFF,
            colorPrimaries = raw[13].toInt() and 0xFF,
            transferFunction = raw[14].toInt() and 0xFF,
            flags = raw[15].toInt() and 0xFF,
            texelBlockWidth = (raw[16].toInt() and 0xFF) + 1,
            texelBlockHeight = (raw[17].toInt() and 0xFF) + 1,
            texelBlockDepth = (raw[18].toInt() and 0xFF) + 1,
            bytesPlane = IntArray(8) { if (20 + it < raw.size) raw[20 + it].toInt() and 0xFF else 0 },
            samples = samples,
            raw = raw,
        )
    }

    private fun parseKeyValues(raw: ByteArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        var cursor = 0
        while (cursor + 4 <= raw.size) {
            val length = readU32(raw, cursor)
            cursor += 4
            if (length <= 0) break
            if (cursor + length > raw.size) throw ImportException("KTX2 key/value entry overruns KVD")
            val entry = raw.copyOfRange(cursor, cursor + length)
            val separator = entry.indexOf(0)
            if (separator < 0) throw ImportException("KTX2 key/value entry has no NUL separator")
            val key = entry.copyOfRange(0, separator).decodeToString()
            var value = entry.copyOfRange(separator + 1, entry.size)
            if (value.isNotEmpty() && value[value.size - 1].toInt() == 0) {
                value = value.copyOf(value.size - 1)
            }
            out[key] = value
            cursor += length
            // Entries are padded to a multiple of 4 bytes.
            val padding = (4 - (length % 4)) % 4
            cursor += padding
        }
        return out
    }

    private fun parseGlobalData(
        bytes: ByteArray,
        start: Int,
        length: Int,
        images: List<BasisLzImage>,
    ): BasisLzGlobalData {
        val endpointCount = readU16(bytes, start)
        val selectorCount = readU16(bytes, start + 2)
        val endpointsLength = readU32(bytes, start + 4)
        val selectorsLength = readU32(bytes, start + 8)
        val tablesLength = readU32(bytes, start + 12)
        val extendedLength = readU32(bytes, start + 16)
        var cursor = start + 20 + images.size * 20

        fun section(size: Int): ByteArray {
            if (cursor + size > start + length) throw ImportException("BasisLZ global data section overruns block")
            val data = bytes.copyOfRange(cursor, cursor + size)
            cursor += size
            return data
        }
        return BasisLzGlobalData(
            endpointCount = endpointCount,
            selectorCount = selectorCount,
            endpoints = section(endpointsLength),
            selectors = section(selectorsLength),
            tables = section(tablesLength),
            extended = section(extendedLength),
            images = images,
        )
    }

    /**
     * Deep validation findings. An empty list means the container
     * is structurally sound for a runtime transcoder; findings are
     * problems a transcoder would trip over or silent waste the
     * cooker should know about.
     */
    public fun validate(container: BasisLzContainer): List<String> {
        val findings = mutableListOf<String>()
        if (!container.dfd.isEtc1s) {
            findings += "DFD color model ${container.dfd.colorModel} is not ETC1S"
        }
        if (container.dfd.hasAlphaSample != container.hasAlpha) {
            findings += "DFD alpha sample presence (${container.dfd.hasAlphaSample}) disagrees with slices (${container.hasAlpha})"
        }
        if (container.globalData.endpointCount == 0) findings += "endpoint codebook is empty"
        if (container.globalData.selectorCount == 0) findings += "selector codebook is empty"
        if (container.globalData.tables.isEmpty()) findings += "Huffman tables section is empty"
        val expectedImages = container.levelCount * max(1, container.layerCount) * container.faceCount
        if (container.globalData.images.size != expectedImages) {
            findings += "image descriptor count ${container.globalData.images.size} != levels*layers*faces $expectedImages"
        }
        for (level in 0 until container.levelCount) {
            val levelBytes = container.levelData[level].size
            val ranges = mutableListOf<IntRange>()
            for (image in container.imagesAtLevel(level)) {
                if (image.rgbSliceByteLength == 0) {
                    findings += "image ${image.index} (level $level) has an empty RGB slice"
                }
                if (image.rgbSliceByteLength > 0) {
                    ranges += image.rgbSliceByteOffset until image.rgbSliceByteOffset + image.rgbSliceByteLength
                }
                if (image.alphaSliceByteLength > 0) {
                    ranges += image.alphaSliceByteOffset until image.alphaSliceByteOffset + image.alphaSliceByteLength
                }
            }
            val sorted = ranges.sortedBy { it.first }
            var covered = 0
            var previousEnd = 0
            for (range in sorted) {
                if (range.first < previousEnd) {
                    findings += "level $level slices overlap at byte ${range.first}"
                }
                if (range.first > previousEnd) {
                    findings += "level $level has ${range.first - previousEnd} unreferenced bytes at $previousEnd"
                }
                covered += range.last - range.first + 1
                previousEnd = max(previousEnd, range.last + 1)
            }
            if (previousEnd < levelBytes) {
                findings += "level $level has ${levelBytes - previousEnd} trailing unreferenced bytes"
            }
            if (container.levelUncompressed[level] != levelBytes.toLong() &&
                container.levelUncompressed[level] != covered.toLong()
            ) {
                findings +=
                    "level $level uncompressedByteLength ${container.levelUncompressed[level]} " +
                    "matches neither stored ($levelBytes) nor slice bytes ($covered)"
            }
        }
        // Mip chain sanity: a level larger than its parent, or a
        // chain that stops before 1x1, is legal KTX2 but usually a
        // cook mistake worth surfacing.
        for (level in 1 until container.levelCount) {
            if (container.levelData[level].size > container.levelData[level - 1].size) {
                findings += "level $level stored bytes exceed level ${level - 1}"
            }
        }
        if (container.levelCount > 1 &&
            (container.levelWidth(container.levelCount - 1) > 1 || container.levelHeight(container.levelCount - 1) > 1)
        ) {
            findings += "mip chain stops at ${container.levelWidth(container.levelCount - 1)}x" +
                "${container.levelHeight(container.levelCount - 1)} instead of 1x1"
        }
        return findings
    }

    /** Per-slice statistics for cook budgeting and diagnostics. */
    public fun sliceStatistics(container: BasisLzContainer): List<BasisLzSliceStats> =
        container.globalData.images.flatMap { image ->
            val stats = mutableListOf<BasisLzSliceStats>()
            val rgb = container.sliceBytes(image)
            stats += statsFor(image, alpha = false, data = rgb, container = container)
            if (image.hasAlpha) {
                stats += statsFor(image, alpha = true, data = container.sliceBytes(image, alpha = true), container = container)
            }
            stats
        }

    private fun statsFor(
        image: BasisLzImage,
        alpha: Boolean,
        data: ByteArray,
        container: BasisLzContainer,
    ): BasisLzSliceStats {
        val blocks =
            max(1, (container.levelWidth(image.level) + 3) / 4) *
                max(1, (container.levelHeight(image.level) + 3) / 4)
        var zeroBytes = 0
        var longestZeroRun = 0
        var currentRun = 0
        for (byte in data) {
            if (byte.toInt() == 0) {
                zeroBytes++
                currentRun++
                longestZeroRun = max(longestZeroRun, currentRun)
            } else {
                currentRun = 0
            }
        }
        return BasisLzSliceStats(
            imageIndex = image.index,
            level = image.level,
            alpha = alpha,
            byteLength = data.size,
            bytesPerBlock = data.size.toDouble() / blocks,
            entropyBitsPerByte = BasisLzInspector.entropyBitsPerByte(data),
            zeroFraction = if (data.isEmpty()) 0.0 else zeroBytes.toDouble() / data.size,
            longestZeroRun = longestZeroRun,
        )
    }
}

public data class BasisLzSliceStats(
    public val imageIndex: Int,
    public val level: Int,
    public val alpha: Boolean,
    public val byteLength: Int,
    public val bytesPerBlock: Double,
    public val entropyBitsPerByte: Double,
    public val zeroFraction: Double,
    public val longestZeroRun: Int,
)

/** GPU formats a BasisLZ runtime transcoder can target. */
public enum class BasisTranscodeTarget(
    public val blockWidth: Int,
    public val blockHeight: Int,
    public val blockBytes: Int,
    public val hasAlpha: Boolean,
) {
    ETC2_RGB(4, 4, 8, false),
    ETC2_RGBA(4, 4, 16, true),
    BC1(4, 4, 8, false),
    BC3(4, 4, 16, true),
    BC7(4, 4, 16, true),
    ASTC_4X4(4, 4, 16, true),
    ASTC_6X6(6, 6, 16, true),
    ASTC_8X8(8, 8, 16, true),
    RGBA8(1, 1, 4, true),
    RGB8(1, 1, 3, false),
    ;

    public fun byteSize(
        width: Int,
        height: Int,
    ): Long {
        val blocksX = max(1, (width + blockWidth - 1) / blockWidth)
        val blocksY = max(1, (height + blockHeight - 1) / blockHeight)
        return blocksX.toLong() * blocksY * blockBytes
    }
}

public class BasisTranscodePlan(
    public val target: BasisTranscodeTarget,
    public val levelBytes: List<Long>,
    public val storedBytes: Long,
) {
    public val totalBytes: Long get() = levelBytes.sum()

    /** Expansion factor from stored BasisLZ bytes to GPU bytes. */
    public val expansion: Double get() = if (storedBytes == 0L) 0.0 else totalBytes.toDouble() / storedBytes

    public fun describe(): String =
        "BasisLZ -> $target: ${totalBytes}B GPU (${levelBytes.joinToString("+")}) from ${storedBytes}B stored " +
            "(${String.format(java.util.Locale.ROOT, "%.2f", expansion)}x)"
}

public object BasisLzTransmux {
    /** Exact GPU-memory plan for transcoding [container] to [target]. */
    public fun plan(
        container: BasisLzContainer,
        target: BasisTranscodeTarget,
    ): BasisTranscodePlan {
        val imagesPerLevel = max(1, container.layerCount) * container.faceCount
        val levelBytes =
            (0 until container.levelCount).map { level ->
                target.byteSize(container.levelWidth(level), container.levelHeight(level)) * imagesPerLevel
            }
        return BasisTranscodePlan(
            target = target,
            levelBytes = levelBytes,
            storedBytes = container.levelData.sumOf { it.size.toLong() } + container.globalData.byteLength,
        )
    }

    /** Plans for every target, cheapest GPU footprint first. */
    public fun planAll(container: BasisLzContainer): List<BasisTranscodePlan> =
        BasisTranscodeTarget.entries
            .filter { !container.hasAlpha || it.hasAlpha }
            .map { plan(container, it) }
            .sortedBy { it.totalBytes }

    /**
     * Extracts one image as a standalone single-level BasisLZ
     * file. Slice and codebook bytes are copied verbatim; only
     * container bookkeeping changes.
     */
    public fun extractImage(
        container: BasisLzContainer,
        level: Int,
        layer: Int = 0,
        face: Int = 0,
    ): ByteArray {
        val image = container.image(level, layer, face)
        val rgb = container.sliceBytes(image)
        val alpha = if (image.hasAlpha) container.sliceBytes(image, alpha = true) else ByteArray(0)
        val levelData = rgb + alpha
        val descriptor =
            BasisLzImage(
                index = 0,
                level = 0,
                imageFlags = image.imageFlags,
                rgbSliceByteOffset = 0,
                rgbSliceByteLength = rgb.size,
                alphaSliceByteOffset = if (alpha.isEmpty()) 0 else rgb.size,
                alphaSliceByteLength = alpha.size,
            )
        val globalData =
            BasisLzGlobalData(
                endpointCount = container.globalData.endpointCount,
                selectorCount = container.globalData.selectorCount,
                endpoints = container.globalData.endpoints,
                selectors = container.globalData.selectors,
                tables = container.globalData.tables,
                extended = container.globalData.extended,
                images = listOf(descriptor),
            )
        return assemble(
            width = container.levelWidth(level),
            height = container.levelHeight(level),
            depth = 1,
            layerCount = 1,
            faceCount = 1,
            vkFormat = container.vkFormat,
            dfd = container.dfd.raw,
            keyValues = container.keyValues,
            globalData = globalData,
            levelData = listOf(levelData),
            levelUncompressed = longArrayOf(levelData.size.toLong()),
        )
    }

    /** Keeps levels 0..[maxLevel], dropping the smaller mips. */
    public fun stripLevels(
        container: BasisLzContainer,
        maxLevel: Int,
    ): ByteArray {
        require(maxLevel in 0 until container.levelCount) { "maxLevel $maxLevel outside chain" }
        val keptImages = container.globalData.images.filter { it.level <= maxLevel }
        val globalData =
            BasisLzGlobalData(
                endpointCount = container.globalData.endpointCount,
                selectorCount = container.globalData.selectorCount,
                endpoints = container.globalData.endpoints,
                selectors = container.globalData.selectors,
                tables = container.globalData.tables,
                extended = container.globalData.extended,
                images = keptImages,
            )
        return assemble(
            width = container.width,
            height = container.height,
            depth = container.depth,
            layerCount = container.layerCount,
            faceCount = container.faceCount,
            vkFormat = container.vkFormat,
            dfd = container.dfd.raw,
            keyValues = container.keyValues,
            globalData = globalData,
            levelData = container.levelData.subList(0, maxLevel + 1),
            levelUncompressed = container.levelUncompressed.copyOf(maxLevel + 1),
        )
    }

    /** Returns the container with one key/value entry set or removed. */
    public fun withKeyValue(
        container: BasisLzContainer,
        key: String,
        value: ByteArray?,
    ): ByteArray {
        val updated = LinkedHashMap(container.keyValues)
        if (value == null) updated.remove(key) else updated[key] = value
        return assemble(
            width = container.width,
            height = container.height,
            depth = container.depth,
            layerCount = container.layerCount,
            faceCount = container.faceCount,
            vkFormat = container.vkFormat,
            dfd = container.dfd.raw,
            keyValues = updated,
            globalData = container.globalData,
            levelData = container.levelData,
            levelUncompressed = container.levelUncompressed,
        )
    }

    /**
     * ETC1S pixel decoding is not implemented in the cooker (see
     * the file header). This entry point exists so call sites get
     * a named, actionable failure with the transcode plan instead
     * of silently wrong pixels.
     */
    public fun decodeToRgba(container: BasisLzContainer): TextureData {
        val plan = plan(container, BasisTranscodeTarget.RGBA8)
        throw ImportException(
            "BasisLZ ETC1S pixel decoding is not implemented in the cooker; " +
                "ship the BasisLZ asset for runtime transcoding (${plan.describe()}) " +
                "or cook this texture to ETC2/BC/ASTC instead",
        )
    }

    @Suppress("LongParameterList") // container assembly inputs
    internal fun assemble(
        width: Int,
        height: Int,
        depth: Int,
        layerCount: Int,
        faceCount: Int,
        vkFormat: Int,
        dfd: ByteArray,
        keyValues: Map<String, ByteArray>,
        globalData: BasisLzGlobalData,
        levelData: List<ByteArray>,
        levelUncompressed: LongArray,
    ): ByteArray {
        val levelCount = levelData.size
        val kvd = buildKeyValues(keyValues)
        val sgd = globalData.toByteArray()
        val headerSize = 80 + levelCount * 24
        val dfdOffset = headerSize
        val kvdOffset = if (kvd.isEmpty()) 0 else dfdOffset + dfd.size
        val sgdOffset = dfdOffset + dfd.size + kvd.size
        var levelOffset = sgdOffset + sgd.size
        val levelOffsets = LongArray(levelCount)
        // KTX2 stores mip data smallest-first; the index points at
        // each level wherever it lives.
        for (level in levelCount - 1 downTo 0) {
            levelOffsets[level] = levelOffset.toLong()
            levelOffset += levelData[level].size
        }
        val out = ByteArray(levelOffset)
        IDENTIFIER.copyInto(out)
        writeU32(out, 12, vkFormat)
        writeU32(out, 16, 1)
        writeU32(out, 20, width)
        writeU32(out, 24, height)
        writeU32(out, 28, depth)
        writeU32(out, 32, layerCount)
        writeU32(out, 36, faceCount)
        writeU32(out, 40, levelCount)
        writeU32(out, 44, Ktx2Supercompression.BASIS_LZ.code)
        writeU32(out, 48, dfdOffset)
        writeU32(out, 52, dfd.size)
        writeU32(out, 56, kvdOffset)
        writeU32(out, 60, kvd.size)
        writeU64(out, 64, sgdOffset.toLong())
        writeU64(out, 72, sgd.size.toLong())
        for (level in 0 until levelCount) {
            val indexOffset = 80 + level * 24
            writeU64(out, indexOffset, levelOffsets[level])
            writeU64(out, indexOffset + 8, levelData[level].size.toLong())
            writeU64(out, indexOffset + 16, levelUncompressed[level])
            levelData[level].copyInto(out, levelOffsets[level].toInt())
        }
        dfd.copyInto(out, dfdOffset)
        if (kvd.isNotEmpty()) kvd.copyInto(out, kvdOffset)
        sgd.copyInto(out, sgdOffset)
        return out
    }

    private fun buildKeyValues(keyValues: Map<String, ByteArray>): ByteArray {
        if (keyValues.isEmpty()) return ByteArray(0)
        val sink = mutableListOf<Byte>()
        for ((key, value) in keyValues) {
            val entry = key.encodeToByteArray() + byteArrayOf(0) + value + byteArrayOf(0)
            val lengthBytes = ByteArray(4)
            writeU32(lengthBytes, 0, entry.size)
            sink += lengthBytes.toList()
            sink += entry.toList()
            val padding = (4 - (entry.size % 4)) % 4
            repeat(padding) { sink.add(0) }
        }
        return ByteArray(sink.size) { sink[it] }
    }

    private val IDENTIFIER: ByteArray =
        byteArrayOf(0xAB.toByte(), 0x4B, 0x54, 0x58, 0x20, 0x32, 0x30, 0xBB.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
}

private fun readU16(
    bytes: ByteArray,
    offset: Int,
): Int = (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

private fun readU32(
    bytes: ByteArray,
    offset: Int,
): Int =
    (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)

private fun readU64(
    bytes: ByteArray,
    offset: Int,
): Long {
    var value = 0L
    for (index in 0 until 8) {
        value = value or ((bytes[offset + index].toInt() and 0xFF).toLong() shl (8 * index))
    }
    return value
}

private fun writeU16(
    bytes: ByteArray,
    offset: Int,
    value: Int,
) {
    bytes[offset] = value.toByte()
    bytes[offset + 1] = (value ushr 8).toByte()
}

private fun writeU32(
    bytes: ByteArray,
    offset: Int,
    value: Int,
) {
    for (shift in 0..24 step 8) bytes[offset + shift / 8] = (value ushr shift).toByte()
}

private fun writeU64(
    bytes: ByteArray,
    offset: Int,
    value: Long,
) {
    for (index in 0 until 8) bytes[offset + index] = (value ushr (8 * index)).toByte()
}

package dev.ma3d.content

import dev.ma3d.assets.BinaryFormatException
import dev.ma3d.assets.BinaryReader
import dev.ma3d.assets.BinaryWriter
import dev.ma3d.assets.Checksums
import dev.ma3d.assets.Deflate
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Image codecs written from their specifications on top of the in-house
 * DEFLATE implementation: PNG decode (all color types, bit depths 1/2/4/8/16,
 * interlacing rejected explicitly) and encode, BMP, TGA and Netpbm (PPM/PGM).
 * Everything decodes to [TextureData] RGBA8.
 */
public object PngCodec {
    private val SIGNATURE: ByteArray =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    public data class PngInfo(
        public val width: Int,
        public val height: Int,
        public val bitDepth: Int,
        public val colorType: Int,
        public val interlaced: Boolean,
        public val textChunks: Map<String, String>,
        public val gamma: Double?,
    )

    public fun info(bytes: ByteArray): PngInfo {
        val chunks = readChunks(bytes)
        val ihdr =
            chunks.firstOrNull { it.first == "IHDR" }?.second
                ?: throw ImportException("PNG missing IHDR")
        val reader = BinaryReader(ihdr)
        val width = reader.readIntBE()
        val height = reader.readIntBE()
        val bitDepth = reader.readByte()
        val colorType = reader.readByte()
        reader.skip(2)
        val interlace = reader.readByte()
        val text = mutableMapOf<String, String>()
        var gamma: Double? = null
        for ((type, data) in chunks) {
            when (type) {
                "tEXt" -> {
                    val separator = data.indexOf(0)
                    if (separator > 0) {
                        val key = data.copyOf(separator).decodeToString()
                        val value = data.copyOfRange(separator + 1, data.size).decodeToString()
                        text[key] = value
                    }
                }
                "gAMA" -> gamma = BinaryReader(data).readIntBE() / 100000.0
            }
        }
        return PngInfo(width, height, bitDepth, colorType, interlace != 0, text, gamma)
    }

    private fun readChunks(bytes: ByteArray): List<Pair<String, ByteArray>> {
        if (bytes.size < 8 || !bytes.copyOf(8).contentEquals(SIGNATURE)) {
            throw ImportException("not a PNG file (bad signature)")
        }
        val chunks = mutableListOf<Pair<String, ByteArray>>()
        var offset = 8
        while (offset + 12 <= bytes.size) {
            val reader = BinaryReader(bytes, offset)
            val length = reader.readIntBE()
            if (length < 0 || offset + 12 + length > bytes.size) {
                throw ImportException("PNG chunk overruns file at offset $offset")
            }
            val type = bytes.copyOfRange(offset + 4, offset + 8).decodeToString()
            val data = bytes.copyOfRange(offset + 8, offset + 8 + length)
            val storedCrc = BinaryReader(bytes, offset + 8 + length).readIntBE()
            val crcInput = bytes.copyOfRange(offset + 4, offset + 8 + length)
            if (Checksums.crc32(crcInput) != storedCrc) {
                throw ImportException("PNG chunk $type CRC mismatch")
            }
            chunks.add(type to data)
            offset += 12 + length
            if (type == "IEND") break
        }
        return chunks
    }

    public fun decode(bytes: ByteArray): TextureData {
        val header = info(bytes)
        if (header.interlaced) {
            throw ImportException("interlaced PNG (Adam7) is not supported")
        }
        require(header.width > 0 && header.height > 0) { "PNG dimensions must be positive" }
        val chunks = readChunks(bytes)
        val palette = chunks.firstOrNull { it.first == "PLTE" }?.second
        val transparency = chunks.firstOrNull { it.first == "tRNS" }?.second
        val idat = chunks.filter { it.first == "IDAT" }.map { it.second }
        if (idat.isEmpty()) throw ImportException("PNG missing IDAT")
        val compressed = ByteArray(idat.sumOf { it.size })
        var copyOffset = 0
        for (part in idat) {
            part.copyInto(compressed, copyOffset)
            copyOffset += part.size
        }
        val channels =
            when (header.colorType) {
                0 -> 1
                2 -> 3
                3 -> 1
                4 -> 2
                6 -> 4
                else -> throw ImportException("unsupported PNG color type ${header.colorType}")
            }
        val bitsPerPixel = channels * header.bitDepth
        val rowBytes = (header.width * bitsPerPixel + 7) / 8
        val raw =
            try {
                Deflate.zlibDecompress(compressed, (rowBytes + 1) * header.height)
            } catch (e: BinaryFormatException) {
                throw ImportException("PNG IDAT inflate failed: ${e.message}")
            }
        val unfiltered = unfilter(raw, header.width, header.height, rowBytes, bitsPerPixel)
        val rgba = ByteArray(header.width * header.height * 4)
        for (y in 0 until header.height) {
            for (x in 0 until header.width) {
                val samples = readSamples(unfiltered, y * rowBytes, x, channels, header.bitDepth)
                val outIndex = (y * header.width + x) * 4
                when (header.colorType) {
                    0 -> {
                        val gray = scaleSample(samples[0], header.bitDepth)
                        rgba[outIndex] = gray.toByte()
                        rgba[outIndex + 1] = gray.toByte()
                        rgba[outIndex + 2] = gray.toByte()
                        rgba[outIndex + 3] = alphaFromTrns(transparency, samples[0], header.bitDepth)
                    }
                    2 -> {
                        rgba[outIndex] = scaleSample(samples[0], header.bitDepth).toByte()
                        rgba[outIndex + 1] = scaleSample(samples[1], header.bitDepth).toByte()
                        rgba[outIndex + 2] = scaleSample(samples[2], header.bitDepth).toByte()
                        rgba[outIndex + 3] = 0xFF.toByte()
                    }
                    3 -> {
                        val paletteData =
                            palette
                                ?: throw ImportException("indexed PNG missing PLTE")
                        val index = samples[0]
                        if (index * 3 + 2 >= paletteData.size) {
                            throw ImportException("PNG palette index $index out of range")
                        }
                        rgba[outIndex] = paletteData[index * 3]
                        rgba[outIndex + 1] = paletteData[index * 3 + 1]
                        rgba[outIndex + 2] = paletteData[index * 3 + 2]
                        rgba[outIndex + 3] =
                            if (transparency != null && index < transparency.size) {
                                transparency[index]
                            } else {
                                0xFF.toByte()
                            }
                    }
                    4 -> {
                        val gray = scaleSample(samples[0], header.bitDepth)
                        rgba[outIndex] = gray.toByte()
                        rgba[outIndex + 1] = gray.toByte()
                        rgba[outIndex + 2] = gray.toByte()
                        rgba[outIndex + 3] = scaleSample(samples[1], header.bitDepth).toByte()
                    }
                    6 -> {
                        rgba[outIndex] = scaleSample(samples[0], header.bitDepth).toByte()
                        rgba[outIndex + 1] = scaleSample(samples[1], header.bitDepth).toByte()
                        rgba[outIndex + 2] = scaleSample(samples[2], header.bitDepth).toByte()
                        rgba[outIndex + 3] = scaleSample(samples[3], header.bitDepth).toByte()
                    }
                }
            }
        }
        return TextureData(header.width, header.height, rgba)
    }

    private fun alphaFromTrns(
        transparency: ByteArray?,
        sample: Int,
        bitDepth: Int,
    ): Byte {
        if (transparency == null || transparency.size < 2) return 0xFF.toByte()
        val transparentSample = BinaryReader(transparency).readShortBE()
        val compared = if (bitDepth == 16) sample else sample
        return if (compared == transparentSample) 0 else 0xFF.toByte()
    }

    private fun scaleSample(
        sample: Int,
        bitDepth: Int,
    ): Int =
        when (bitDepth) {
            1 -> sample * 255
            2 -> sample * 85
            4 -> sample * 17
            8 -> sample
            16 -> sample shr 8
            else -> throw ImportException("unsupported PNG bit depth $bitDepth")
        }

    private fun readSamples(
        rowData: ByteArray,
        rowStart: Int,
        x: Int,
        channels: Int,
        bitDepth: Int,
    ): IntArray {
        val result = IntArray(channels)
        when (bitDepth) {
            8 -> {
                for (channel in 0 until channels) {
                    result[channel] = rowData[rowStart + x * channels + channel].toInt() and 0xFF
                }
            }
            16 -> {
                for (channel in 0 until channels) {
                    val offset = rowStart + (x * channels + channel) * 2
                    result[channel] = ((rowData[offset].toInt() and 0xFF) shl 8) or
                        (rowData[offset + 1].toInt() and 0xFF)
                }
            }
            1, 2, 4 -> {
                val bitPosition = x * bitDepth
                val byte = rowData[rowStart + bitPosition / 8].toInt() and 0xFF
                val shift = 8 - bitDepth - (bitPosition % 8)
                result[0] = (byte shr shift) and ((1 shl bitDepth) - 1)
            }
            else -> throw ImportException("unsupported PNG bit depth $bitDepth")
        }
        return result
    }

    private fun unfilter(
        raw: ByteArray,
        width: Int,
        height: Int,
        rowBytes: Int,
        bitsPerPixel: Int,
    ): ByteArray {
        val bytesPerPixel = max(1, bitsPerPixel / 8)
        val result = ByteArray(rowBytes * height)
        for (y in 0 until height) {
            val filterType = raw[y * (rowBytes + 1)].toInt() and 0xFF
            val rowStart = y * (rowBytes + 1) + 1
            val outStart = y * rowBytes
            for (i in 0 until rowBytes) {
                val rawByte = raw[rowStart + i].toInt() and 0xFF
                val left = if (i >= bytesPerPixel) result[outStart + i - bytesPerPixel].toInt() and 0xFF else 0
                val up = if (y > 0) result[outStart - rowBytes + i].toInt() and 0xFF else 0
                val upLeft =
                    if (y > 0 && i >= bytesPerPixel) {
                        result[outStart - rowBytes + i - bytesPerPixel].toInt() and 0xFF
                    } else {
                        0
                    }
                val value =
                    when (filterType) {
                        0 -> rawByte
                        1 -> rawByte + left
                        2 -> rawByte + up
                        3 -> rawByte + (left + up) / 2
                        4 -> rawByte + paeth(left, up, upLeft)
                        else -> throw ImportException("unknown PNG filter type $filterType")
                    }
                result[outStart + i] = value.toByte()
            }
        }
        return result
    }

    private fun paeth(
        a: Int,
        b: Int,
        c: Int,
    ): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }

    /** Encodes RGBA8 as a color-type-6 PNG with per-row filter selection. */
    public fun encode(texture: TextureData): ByteArray {
        val writer = BinaryWriter()
        writer.writeBytes(SIGNATURE)
        val ihdr = BinaryWriter()
        ihdr.writeIntBE(texture.width)
        ihdr.writeIntBE(texture.height)
        ihdr.writeByte(8)
        ihdr.writeByte(6)
        ihdr.writeByte(0)
        ihdr.writeByte(0)
        ihdr.writeByte(0)
        writeChunk(writer, "IHDR", ihdr.toByteArray())
        val rowBytes = texture.width * 4
        val filtered = ByteArray((rowBytes + 1) * texture.height)
        for (y in 0 until texture.height) {
            var bestFilter = 0
            var bestScore = Long.MAX_VALUE
            var bestRow = ByteArray(rowBytes)
            for (filterType in 0..4) {
                val candidate = ByteArray(rowBytes)
                var score = 0L
                for (i in 0 until rowBytes) {
                    val rawByte = texture.rgba[y * rowBytes + i].toInt() and 0xFF
                    val left = if (i >= 4) texture.rgba[y * rowBytes + i - 4].toInt() and 0xFF else 0
                    val up = if (y > 0) texture.rgba[(y - 1) * rowBytes + i].toInt() and 0xFF else 0
                    val upLeft =
                        if (y > 0 && i >= 4) {
                            texture.rgba[(y - 1) * rowBytes + i - 4].toInt() and 0xFF
                        } else {
                            0
                        }
                    val predictor =
                        when (filterType) {
                            0 -> 0
                            1 -> left
                            2 -> up
                            3 -> (left + up) / 2
                            else -> paeth(left, up, upLeft)
                        }
                    val filteredByte = (rawByte - predictor) and 0xFF
                    candidate[i] = filteredByte.toByte()
                    score += min(filteredByte, 256 - filteredByte)
                }
                if (score < bestScore) {
                    bestScore = score
                    bestFilter = filterType
                    bestRow = candidate
                }
            }
            filtered[y * (rowBytes + 1)] = bestFilter.toByte()
            bestRow.copyInto(filtered, y * (rowBytes + 1) + 1)
        }
        writeChunk(writer, "IDAT", Deflate.zlibCompress(filtered))
        writeChunk(writer, "IEND", ByteArray(0))
        return writer.toByteArray()
    }

    private fun writeChunk(
        writer: BinaryWriter,
        type: String,
        data: ByteArray,
    ) {
        writer.writeIntBE(data.size)
        val typeBytes = type.encodeToByteArray()
        writer.writeBytes(typeBytes)
        writer.writeBytes(data)
        writer.writeIntBE(Checksums.crc32(typeBytes + data))
    }
}

/** BMP (BITMAPINFOHEADER, uncompressed 24/32 bpp) decode and 32 bpp encode. */
public object BmpCodec {
    public fun decode(bytes: ByteArray): TextureData {
        if (bytes.size < 54 || bytes[0] != 'B'.code.toByte() || bytes[1] != 'M'.code.toByte()) {
            throw ImportException("not a BMP file")
        }
        val reader = BinaryReader(bytes)
        reader.skip(10)
        val dataOffset = reader.readInt()
        val headerSize = reader.readInt()
        if (headerSize < 40) throw ImportException("unsupported BMP header size $headerSize")
        val width = reader.readInt()
        val rawHeight = reader.readInt()
        val planes = reader.readShort()
        val bitsPerPixel = reader.readShort()
        val compression = reader.readInt()
        if (planes != 1) throw ImportException("BMP planes must be 1")
        if (compression != 0) throw ImportException("compressed BMP is not supported")
        if (bitsPerPixel != 24 && bitsPerPixel != 32) {
            throw ImportException("only 24/32 bpp BMP supported, got $bitsPerPixel")
        }
        val topDown = rawHeight < 0
        val height = abs(rawHeight)
        require(width > 0 && height > 0) { "BMP dimensions must be positive" }
        val bytesPerPixel = bitsPerPixel / 8
        val rowStride = ((width * bytesPerPixel + 3) / 4) * 4
        if (dataOffset + rowStride * height > bytes.size) {
            throw ImportException("BMP pixel data overruns file")
        }
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            val sourceRow = if (topDown) y else height - 1 - y
            for (x in 0 until width) {
                val source = dataOffset + sourceRow * rowStride + x * bytesPerPixel
                val dest = (y * width + x) * 4
                rgba[dest] = bytes[source + 2]
                rgba[dest + 1] = bytes[source + 1]
                rgba[dest + 2] = bytes[source]
                rgba[dest + 3] = if (bytesPerPixel == 4) bytes[source + 3] else 0xFF.toByte()
            }
        }
        return TextureData(width, height, rgba)
    }

    public fun encode(texture: TextureData): ByteArray {
        val rowStride = texture.width * 4
        val imageSize = rowStride * texture.height
        val writer = BinaryWriter()
        writer.writeByte('B'.code)
        writer.writeByte('M'.code)
        writer.writeInt(54 + imageSize)
        writer.writeInt(0)
        writer.writeInt(54)
        writer.writeInt(40)
        writer.writeInt(texture.width)
        writer.writeInt(texture.height)
        writer.writeShort(1)
        writer.writeShort(32)
        writer.writeInt(0)
        writer.writeInt(imageSize)
        writer.writeInt(2835)
        writer.writeInt(2835)
        writer.writeInt(0)
        writer.writeInt(0)
        for (y in texture.height - 1 downTo 0) {
            for (x in 0 until texture.width) {
                val source = (y * texture.width + x) * 4
                writer.writeByte(texture.rgba[source + 2].toInt())
                writer.writeByte(texture.rgba[source + 1].toInt())
                writer.writeByte(texture.rgba[source].toInt())
                writer.writeByte(texture.rgba[source + 3].toInt())
            }
        }
        return writer.toByteArray()
    }
}

/** TGA truecolor (types 2 and 10 RLE), 24/32 bpp, plus grayscale type 3/11. */
public object TgaCodec {
    public fun decode(bytes: ByteArray): TextureData {
        if (bytes.size < 18) throw ImportException("TGA too small")
        val reader = BinaryReader(bytes)
        val idLength = reader.readByte()
        val colorMapType = reader.readByte()
        val imageType = reader.readByte()
        reader.skip(5)
        reader.skip(4)
        val width = reader.readShort()
        val height = reader.readShort()
        val bitsPerPixel = reader.readByte()
        val descriptor = reader.readByte()
        if (colorMapType != 0) throw ImportException("color-mapped TGA is not supported")
        if (imageType !in intArrayOf(2, 3, 10, 11)) {
            throw ImportException("unsupported TGA image type $imageType")
        }
        require(width > 0 && height > 0) { "TGA dimensions must be positive" }
        reader.skip(idLength)
        val bytesPerPixel = bitsPerPixel / 8
        if (bytesPerPixel !in 1..4) throw ImportException("unsupported TGA depth $bitsPerPixel")
        val pixelCount = width * height
        val pixels = ByteArray(pixelCount * bytesPerPixel)
        if (imageType == 10 || imageType == 11) {
            var written = 0
            while (written < pixelCount) {
                val packet = reader.readByte()
                val count = (packet and 0x7F) + 1
                if (packet and 0x80 != 0) {
                    val pixel = reader.readBytes(bytesPerPixel)
                    repeat(count) {
                        pixel.copyInto(pixels, written * bytesPerPixel)
                        written++
                    }
                } else {
                    val raw = reader.readBytes(count * bytesPerPixel)
                    raw.copyInto(pixels, written * bytesPerPixel)
                    written += count
                }
            }
        } else {
            val raw = reader.readBytes(pixelCount * bytesPerPixel)
            raw.copyInto(pixels)
        }
        val topOrigin = descriptor and 0x20 != 0
        val rightOrigin = descriptor and 0x10 != 0
        val rgba = ByteArray(pixelCount * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val sourceX = if (rightOrigin) width - 1 - x else x
                val sourceY = if (topOrigin) y else height - 1 - y
                val source = (sourceY * width + sourceX) * bytesPerPixel
                val dest = (y * width + x) * 4
                when (bytesPerPixel) {
                    1 -> {
                        rgba[dest] = pixels[source]
                        rgba[dest + 1] = pixels[source]
                        rgba[dest + 2] = pixels[source]
                        rgba[dest + 3] = 0xFF.toByte()
                    }
                    3 -> {
                        rgba[dest] = pixels[source + 2]
                        rgba[dest + 1] = pixels[source + 1]
                        rgba[dest + 2] = pixels[source]
                        rgba[dest + 3] = 0xFF.toByte()
                    }
                    4 -> {
                        rgba[dest] = pixels[source + 2]
                        rgba[dest + 1] = pixels[source + 1]
                        rgba[dest + 2] = pixels[source]
                        rgba[dest + 3] = pixels[source + 3]
                    }
                    else -> throw ImportException("unsupported TGA bytes per pixel $bytesPerPixel")
                }
            }
        }
        return TextureData(width, height, rgba)
    }

    public fun encode(texture: TextureData): ByteArray {
        val writer = BinaryWriter()
        writer.writeByte(0)
        writer.writeByte(0)
        writer.writeByte(2)
        repeat(9) { writer.writeByte(0) }
        writer.writeShort(texture.width)
        writer.writeShort(texture.height)
        writer.writeByte(32)
        writer.writeByte(0x28)
        for (y in 0 until texture.height) {
            for (x in 0 until texture.width) {
                val source = (y * texture.width + x) * 4
                writer.writeByte(texture.rgba[source + 2].toInt())
                writer.writeByte(texture.rgba[source + 1].toInt())
                writer.writeByte(texture.rgba[source].toInt())
                writer.writeByte(texture.rgba[source + 3].toInt())
            }
        }
        return writer.toByteArray()
    }
}

/** Netpbm PPM/PGM, binary (P6/P5) and ASCII (P3/P2) forms. */
public object NetpbmCodec {
    public fun decode(bytes: ByteArray): TextureData {
        val header = HeaderReader(bytes)
        val magic = header.nextToken()
        if (magic !in listOf("P2", "P3", "P5", "P6")) {
            throw ImportException("not a Netpbm file: $magic")
        }
        val width =
            header.nextToken().toIntOrNull()
                ?: throw ImportException("bad Netpbm width")
        val height =
            header.nextToken().toIntOrNull()
                ?: throw ImportException("bad Netpbm height")
        val maxValue =
            header.nextToken().toIntOrNull()
                ?: throw ImportException("bad Netpbm max value")
        require(width > 0 && height > 0 && maxValue in 1..65535) { "bad Netpbm header" }
        val channels = if (magic == "P3" || magic == "P6") 3 else 1
        val rgba = ByteArray(width * height * 4)

        fun scale(value: Int): Byte = (value * 255 / maxValue).toByte()
        if (magic == "P2" || magic == "P3") {
            for (i in 0 until width * height) {
                val dest = i * 4
                if (channels == 3) {
                    rgba[dest] = scale(header.nextToken().toInt())
                    rgba[dest + 1] = scale(header.nextToken().toInt())
                    rgba[dest + 2] = scale(header.nextToken().toInt())
                } else {
                    val gray = scale(header.nextToken().toInt())
                    rgba[dest] = gray
                    rgba[dest + 1] = gray
                    rgba[dest + 2] = gray
                }
                rgba[dest + 3] = 0xFF.toByte()
            }
        } else {
            header.skipSingleWhitespace()
            val bytesPerSample = if (maxValue > 255) 2 else 1
            val needed = width * height * channels * bytesPerSample
            if (header.position + needed > bytes.size) {
                throw ImportException("Netpbm pixel data truncated")
            }
            var offset = header.position

            fun readSample(): Int =
                if (bytesPerSample == 1) {
                    bytes[offset++].toInt() and 0xFF
                } else {
                    val value =
                        ((bytes[offset].toInt() and 0xFF) shl 8) or
                            (bytes[offset + 1].toInt() and 0xFF)
                    offset += 2
                    value
                }
            for (i in 0 until width * height) {
                val dest = i * 4
                if (channels == 3) {
                    rgba[dest] = scale(readSample())
                    rgba[dest + 1] = scale(readSample())
                    rgba[dest + 2] = scale(readSample())
                } else {
                    val gray = scale(readSample())
                    rgba[dest] = gray
                    rgba[dest + 1] = gray
                    rgba[dest + 2] = gray
                }
                rgba[dest + 3] = 0xFF.toByte()
            }
        }
        return TextureData(width, height, rgba)
    }

    private class HeaderReader(
        private val bytes: ByteArray,
    ) {
        var position: Int = 0
            private set

        fun nextToken(): String {
            skipWhitespaceAndComments()
            val start = position
            while (position < bytes.size && !bytes[position].toInt().toChar().isWhitespace()) {
                position++
            }
            if (start == position) throw ImportException("unexpected end of Netpbm header")
            return bytes.copyOfRange(start, position).decodeToString()
        }

        fun skipSingleWhitespace() {
            if (position < bytes.size && bytes[position].toInt().toChar().isWhitespace()) {
                position++
            }
        }

        private fun skipWhitespaceAndComments() {
            while (position < bytes.size) {
                val c = bytes[position].toInt().toChar()
                when {
                    c.isWhitespace() -> position++
                    c == '#' -> {
                        while (position < bytes.size && bytes[position] != '\n'.code.toByte()) {
                            position++
                        }
                    }
                    else -> return
                }
            }
        }
    }

    public fun encodePpm(texture: TextureData): ByteArray {
        val writer = BinaryWriter()
        writer.writeBytes("P6\n${texture.width} ${texture.height}\n255\n".encodeToByteArray())
        for (i in 0 until texture.width * texture.height) {
            writer.writeByte(texture.rgba[i * 4].toInt())
            writer.writeByte(texture.rgba[i * 4 + 1].toInt())
            writer.writeByte(texture.rgba[i * 4 + 2].toInt())
        }
        return writer.toByteArray()
    }
}

/** Image operations on [TextureData]: resize, filters, quantization, atlas packing. */
public object ImageOps {
    public enum class ResizeFilter { NEAREST, BILINEAR }

    public fun resize(
        texture: TextureData,
        newWidth: Int,
        newHeight: Int,
        filter: ResizeFilter = ResizeFilter.BILINEAR,
    ): TextureData {
        require(newWidth > 0 && newHeight > 0) { "resize target must be positive" }
        val out = ByteArray(newWidth * newHeight * 4)
        for (y in 0 until newHeight) {
            for (x in 0 until newWidth) {
                val dest = (y * newWidth + x) * 4
                when (filter) {
                    ResizeFilter.NEAREST -> {
                        val sourceX = x * texture.width / newWidth
                        val sourceY = y * texture.height / newHeight
                        val source = (sourceY * texture.width + sourceX) * 4
                        texture.rgba.copyInto(out, dest, source, source + 4)
                    }
                    ResizeFilter.BILINEAR -> {
                        val sourceX = (x + 0.5f) * texture.width / newWidth - 0.5f
                        val sourceY = (y + 0.5f) * texture.height / newHeight - 0.5f
                        val x0 = kotlin.math.floor(sourceX).toInt()
                        val y0 = kotlin.math.floor(sourceY).toInt()
                        val fx = sourceX - x0
                        val fy = sourceY - y0
                        for (channel in 0 until 4) {
                            fun sample(
                                sx: Int,
                                sy: Int,
                            ): Float {
                                val clampedX = sx.coerceIn(0, texture.width - 1)
                                val clampedY = sy.coerceIn(0, texture.height - 1)
                                return (
                                    texture.rgba[(clampedY * texture.width + clampedX) * 4 + channel]
                                        .toInt() and 0xFF
                                ).toFloat()
                            }
                            val top = sample(x0, y0) * (1f - fx) + sample(x0 + 1, y0) * fx
                            val bottom = sample(x0, y0 + 1) * (1f - fx) + sample(x0 + 1, y0 + 1) * fx
                            out[dest + channel] = (top * (1f - fy) + bottom * fy).roundToInt().toByte()
                        }
                    }
                }
            }
        }
        return TextureData(newWidth, newHeight, out)
    }

    public fun flipHorizontal(texture: TextureData): TextureData {
        val out = ByteArray(texture.rgba.size)
        for (y in 0 until texture.height) {
            for (x in 0 until texture.width) {
                val source = (y * texture.width + (texture.width - 1 - x)) * 4
                val dest = (y * texture.width + x) * 4
                texture.rgba.copyInto(out, dest, source, source + 4)
            }
        }
        return TextureData(texture.width, texture.height, out)
    }

    public fun flipVertical(texture: TextureData): TextureData {
        val out = ByteArray(texture.rgba.size)
        val rowBytes = texture.width * 4
        for (y in 0 until texture.height) {
            texture.rgba.copyInto(
                out,
                y * rowBytes,
                (texture.height - 1 - y) * rowBytes,
                (texture.height - y) * rowBytes,
            )
        }
        return TextureData(texture.width, texture.height, out)
    }

    public fun rotate90(
        texture: TextureData,
        clockwise: Boolean = true,
    ): TextureData {
        val out = ByteArray(texture.rgba.size)
        for (y in 0 until texture.height) {
            for (x in 0 until texture.width) {
                val destX = if (clockwise) texture.height - 1 - y else y
                val destY = if (clockwise) x else texture.width - 1 - x
                val source = (y * texture.width + x) * 4
                val dest = (destY * texture.height + destX) * 4
                texture.rgba.copyInto(out, dest, source, source + 4)
            }
        }
        return TextureData(texture.height, texture.width, out)
    }

    public fun crop(
        texture: TextureData,
        x: Int,
        y: Int,
        width: Int,
        height: Int,
    ): TextureData {
        require(x >= 0 && y >= 0 && x + width <= texture.width && y + height <= texture.height) {
            "crop rectangle outside texture"
        }
        val out = ByteArray(width * height * 4)
        for (row in 0 until height) {
            val source = ((y + row) * texture.width + x) * 4
            texture.rgba.copyInto(out, row * width * 4, source, source + width * 4)
        }
        return TextureData(width, height, out)
    }

    public fun grayscale(texture: TextureData): TextureData {
        val out = texture.rgba.copyOf()
        for (i in 0 until texture.width * texture.height) {
            val r = out[i * 4].toInt() and 0xFF
            val g = out[i * 4 + 1].toInt() and 0xFF
            val b = out[i * 4 + 2].toInt() and 0xFF
            val gray = (0.299 * r + 0.587 * g + 0.114 * b).roundToInt()
            out[i * 4] = gray.toByte()
            out[i * 4 + 1] = gray.toByte()
            out[i * 4 + 2] = gray.toByte()
        }
        return TextureData(texture.width, texture.height, out)
    }

    /** 3x3 convolution with edge clamping; alpha is preserved. */
    public fun convolve3x3(
        texture: TextureData,
        kernel: FloatArray,
        divisor: Float = 0f,
    ): TextureData {
        require(kernel.size == 9) { "kernel must be 3x3" }
        val effectiveDivisor =
            if (divisor == 0f) {
                val sum = kernel.sum()
                if (sum == 0f) 1f else sum
            } else {
                divisor
            }
        val out = texture.rgba.copyOf()
        for (y in 0 until texture.height) {
            for (x in 0 until texture.width) {
                for (channel in 0 until 3) {
                    var sum = 0f
                    for (ky in -1..1) {
                        for (kx in -1..1) {
                            val sx = (x + kx).coerceIn(0, texture.width - 1)
                            val sy = (y + ky).coerceIn(0, texture.height - 1)
                            val value =
                                texture.rgba[(sy * texture.width + sx) * 4 + channel]
                                    .toInt() and 0xFF
                            sum += value * kernel[(ky + 1) * 3 + (kx + 1)]
                        }
                    }
                    out[(y * texture.width + x) * 4 + channel] =
                        (sum / effectiveDivisor).roundToInt().coerceIn(0, 255).toByte()
                }
            }
        }
        return TextureData(texture.width, texture.height, out)
    }

    public fun boxBlur(
        texture: TextureData,
        radius: Int,
    ): TextureData {
        require(radius >= 1) { "radius must be >= 1" }
        val horizontal = blurPass(texture, radius, horizontal = true)
        return blurPass(horizontal, radius, horizontal = false)
    }

    private fun blurPass(
        texture: TextureData,
        radius: Int,
        horizontal: Boolean,
    ): TextureData {
        val out = ByteArray(texture.rgba.size)
        val windowSize = radius * 2 + 1
        for (y in 0 until texture.height) {
            for (x in 0 until texture.width) {
                for (channel in 0 until 4) {
                    var sum = 0
                    for (offset in -radius..radius) {
                        val sx = if (horizontal) (x + offset).coerceIn(0, texture.width - 1) else x
                        val sy = if (horizontal) y else (y + offset).coerceIn(0, texture.height - 1)
                        sum += texture.rgba[(sy * texture.width + sx) * 4 + channel].toInt() and 0xFF
                    }
                    out[(y * texture.width + x) * 4 + channel] = (sum / windowSize).toByte()
                }
            }
        }
        return TextureData(texture.width, texture.height, out)
    }

    public fun gaussianBlur(
        texture: TextureData,
        sigma: Float,
    ): TextureData {
        require(sigma > 0f) { "sigma must be positive" }
        val radius = max(1, (sigma * 3).roundToInt())
        val weights =
            FloatArray(radius * 2 + 1) { index ->
                val offset = index - radius
                kotlin.math.exp(-offset * offset / (2f * sigma * sigma))
            }
        val weightSum = weights.sum()
        for (i in weights.indices) weights[i] /= weightSum

        fun pass(
            source: TextureData,
            horizontal: Boolean,
        ): TextureData {
            val out = ByteArray(source.rgba.size)
            for (y in 0 until source.height) {
                for (x in 0 until source.width) {
                    for (channel in 0 until 4) {
                        var sum = 0f
                        for (offset in -radius..radius) {
                            val sx = if (horizontal) (x + offset).coerceIn(0, source.width - 1) else x
                            val sy = if (horizontal) y else (y + offset).coerceIn(0, source.height - 1)
                            val value =
                                source.rgba[(sy * source.width + sx) * 4 + channel]
                                    .toInt() and 0xFF
                            sum += value * weights[offset + radius]
                        }
                        out[(y * source.width + x) * 4 + channel] =
                            sum.roundToInt().coerceIn(0, 255).toByte()
                    }
                }
            }
            return TextureData(source.width, source.height, out)
        }
        return pass(pass(texture, true), false)
    }

    public fun sharpen(texture: TextureData): TextureData =
        convolve3x3(
            texture,
            floatArrayOf(0f, -1f, 0f, -1f, 5f, -1f, 0f, -1f, 0f),
            divisor = 1f,
        )

    /** Sobel edge magnitude as a grayscale image. */
    public fun sobelEdges(texture: TextureData): TextureData {
        val gray = grayscale(texture)
        val out = ByteArray(texture.rgba.size)

        fun luminance(
            x: Int,
            y: Int,
        ): Int {
            val sx = x.coerceIn(0, texture.width - 1)
            val sy = y.coerceIn(0, texture.height - 1)
            return gray.rgba[(sy * texture.width + sx) * 4].toInt() and 0xFF
        }
        for (y in 0 until texture.height) {
            for (x in 0 until texture.width) {
                val gx =
                    -luminance(x - 1, y - 1) - 2 * luminance(x - 1, y) - luminance(x - 1, y + 1) +
                        luminance(x + 1, y - 1) + 2 * luminance(x + 1, y) + luminance(x + 1, y + 1)
                val gy =
                    -luminance(x - 1, y - 1) - 2 * luminance(x, y - 1) - luminance(x + 1, y - 1) +
                        luminance(x - 1, y + 1) + 2 * luminance(x, y + 1) + luminance(x + 1, y + 1)
                val magnitude = sqrt((gx * gx + gy * gy).toFloat()).roundToInt().coerceIn(0, 255)
                val dest = (y * texture.width + x) * 4
                out[dest] = magnitude.toByte()
                out[dest + 1] = magnitude.toByte()
                out[dest + 2] = magnitude.toByte()
                out[dest + 3] = 0xFF.toByte()
            }
        }
        return TextureData(texture.width, texture.height, out)
    }

    /** Median-cut color quantization to at most [maxColors] palette entries. */
    public fun quantizePalette(
        texture: TextureData,
        maxColors: Int,
    ): List<IntArray> {
        require(maxColors >= 1) { "maxColors must be >= 1" }

        data class Box(
            val pixels: List<IntArray>,
        )
        val pixels =
            List(texture.width * texture.height) { i ->
                intArrayOf(
                    texture.rgba[i * 4].toInt() and 0xFF,
                    texture.rgba[i * 4 + 1].toInt() and 0xFF,
                    texture.rgba[i * 4 + 2].toInt() and 0xFF,
                )
            }
        val boxes = mutableListOf(Box(pixels))
        while (boxes.size < maxColors) {
            var splitIndex = -1
            var splitRange = 0
            var splitChannel = 0
            boxes.forEachIndexed { index, box ->
                if (box.pixels.size < 2) return@forEachIndexed
                for (channel in 0 until 3) {
                    val minValue = box.pixels.minOf { it[channel] }
                    val maxValue = box.pixels.maxOf { it[channel] }
                    if (maxValue - minValue > splitRange) {
                        splitRange = maxValue - minValue
                        splitIndex = index
                        splitChannel = channel
                    }
                }
            }
            if (splitIndex < 0 || splitRange == 0) break
            val box = boxes.removeAt(splitIndex)
            val sorted = box.pixels.sortedBy { it[splitChannel] }
            val median = sorted.size / 2
            boxes.add(Box(sorted.subList(0, median)))
            boxes.add(Box(sorted.subList(median, sorted.size)))
        }
        return boxes.map { box ->
            IntArray(3) { channel ->
                box.pixels.sumOf { it[channel] } / max(1, box.pixels.size)
            }
        }
    }

    /** Applies a palette with optional Floyd-Steinberg dithering. */
    public fun applyPalette(
        texture: TextureData,
        palette: List<IntArray>,
        dither: Boolean = false,
    ): TextureData {
        require(palette.isNotEmpty()) { "palette must not be empty" }
        val work =
            FloatArray(texture.width * texture.height * 3) { index ->
                val pixel = index / 3
                val channel = index % 3
                (texture.rgba[pixel * 4 + channel].toInt() and 0xFF).toFloat()
            }
        val out = texture.rgba.copyOf()
        for (y in 0 until texture.height) {
            for (x in 0 until texture.width) {
                applyPalettePixel(texture, palette, dither, work, out, x, y)
            }
        }
        return TextureData(texture.width, texture.height, out)
    }

    private fun applyPalettePixel(
        texture: TextureData,
        palette: List<IntArray>,
        dither: Boolean,
        work: FloatArray,
        out: ByteArray,
        x: Int,
        y: Int,
    ) {
        val pixelIndex = y * texture.width + x
        val r = work[pixelIndex * 3]
        val g = work[pixelIndex * 3 + 1]
        val b = work[pixelIndex * 3 + 2]
        val best = nearestPaletteColor(palette, r, g, b)
        out[pixelIndex * 4] = best[0].toByte()
        out[pixelIndex * 4 + 1] = best[1].toByte()
        out[pixelIndex * 4 + 2] = best[2].toByte()
        if (dither) {
            diffusePaletteError(texture, work, x, y, floatArrayOf(r - best[0], g - best[1], b - best[2]))
        }
    }

    private fun nearestPaletteColor(
        palette: List<IntArray>,
        r: Float,
        g: Float,
        b: Float,
    ): IntArray {
        var best = palette[0]
        var bestDistance = Float.MAX_VALUE
        for (color in palette) {
            val dr = r - color[0]
            val dg = g - color[1]
            val db = b - color[2]
            val distance = dr * dr + dg * dg + db * db
            if (distance < bestDistance) {
                bestDistance = distance
                best = color
            }
        }
        return best
    }

    /** Floyd-Steinberg error diffusion to the not-yet-visited neighbours. */
    private fun diffusePaletteError(
        texture: TextureData,
        work: FloatArray,
        x: Int,
        y: Int,
        errors: FloatArray,
    ) {
        val distribution =
            listOf(
                Triple(1, 0, 7f / 16f),
                Triple(-1, 1, 3f / 16f),
                Triple(0, 1, 5f / 16f),
                Triple(1, 1, 1f / 16f),
            )
        for ((dx, dy, factor) in distribution) {
            val nx = x + dx
            val ny = y + dy
            if (nx in 0 until texture.width && ny < texture.height) {
                val neighbor = ny * texture.width + nx
                for (channel in 0 until 3) {
                    work[neighbor * 3 + channel] += errors[channel] * factor
                }
            }
        }
    }

    /** Flood fill from a seed pixel with a color tolerance. Returns pixels changed. */
    public fun floodFill(
        texture: TextureData,
        startX: Int,
        startY: Int,
        fillRgba: ByteArray,
        tolerance: Int = 0,
    ): Pair<TextureData, Int> {
        require(fillRgba.size == 4) { "fill color must be RGBA" }
        require(startX in 0 until texture.width && startY in 0 until texture.height) {
            "flood fill start outside texture"
        }
        val out = texture.rgba.copyOf()
        val target =
            IntArray(4) { channel ->
                texture.rgba[(startY * texture.width + startX) * 4 + channel].toInt() and 0xFF
            }
        val visited = BooleanArray(texture.width * texture.height)
        val stack = ArrayDeque<Pair<Int, Int>>()
        stack.add(startX to startY)
        var changed = 0
        while (stack.isNotEmpty()) {
            val (x, y) = stack.removeLast()
            if (x !in 0 until texture.width || y !in 0 until texture.height) continue
            val index = y * texture.width + x
            if (visited[index]) continue
            visited[index] = true
            var matches = true
            for (channel in 0 until 4) {
                val value = texture.rgba[index * 4 + channel].toInt() and 0xFF
                if (abs(value - target[channel]) > tolerance) {
                    matches = false
                    break
                }
            }
            if (!matches) continue
            fillRgba.copyInto(out, index * 4)
            changed++
            stack.add(x + 1 to y)
            stack.add(x - 1 to y)
            stack.add(x to y + 1)
            stack.add(x to y - 1)
        }
        return TextureData(texture.width, texture.height, out) to changed
    }

    public data class AtlasPlacement(
        public val index: Int,
        public val x: Int,
        public val y: Int,
        public val width: Int,
        public val height: Int,
    )

    public data class AtlasResult(
        public val texture: TextureData,
        public val placements: List<AtlasPlacement>,
    )

    /** Shelf-packing texture atlas with padding; fails when it does not fit. */
    public fun packAtlas(
        textures: List<TextureData>,
        atlasWidth: Int,
        atlasHeight: Int,
        padding: Int = 1,
    ): AtlasResult {
        require(atlasWidth > 0 && atlasHeight > 0) { "atlas dimensions must be positive" }
        val order = textures.indices.sortedByDescending { textures[it].height }
        val placements = arrayOfNulls<AtlasPlacement>(textures.size)
        var shelfY = 0
        var shelfHeight = 0
        var cursorX = 0
        for (index in order) {
            val texture = textures[index]
            if (cursorX + texture.width > atlasWidth) {
                shelfY += shelfHeight + padding
                shelfHeight = 0
                cursorX = 0
            }
            if (shelfY + texture.height > atlasHeight || texture.width > atlasWidth) {
                throw ImportException("texture $index does not fit in atlas ${atlasWidth}x$atlasHeight")
            }
            placements[index] = AtlasPlacement(index, cursorX, shelfY, texture.width, texture.height)
            cursorX += texture.width + padding
            shelfHeight = max(shelfHeight, texture.height)
        }
        val atlas = ByteArray(atlasWidth * atlasHeight * 4)
        for (placement in placements) {
            val placed = placement!!
            val texture = textures[placed.index]
            for (y in 0 until texture.height) {
                val source = y * texture.width * 4
                val dest = ((placed.y + y) * atlasWidth + placed.x) * 4
                texture.rgba.copyInto(atlas, dest, source, source + texture.width * 4)
            }
        }
        return AtlasResult(
            TextureData(atlasWidth, atlasHeight, atlas),
            placements.map { it!! },
        )
    }
}

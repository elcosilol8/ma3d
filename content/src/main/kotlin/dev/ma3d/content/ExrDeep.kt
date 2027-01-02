package dev.ma3d.content

import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * OpenEXR depth beyond [ExrCodec]: header inspection with typed
 * attributes, per-channel statistics, exposure analysis and tone
 * mapping to LDR textures for preview/cooking.
 *
 * Interop status: scanline reading/writing is verified against
 * ffmpeg's OpenEXR codec (none/RLE/ZIP1/ZIP16, half and float) in
 * Wave8TextureTest. Tiled/PIZ ([ExrTiledCodec]) remains
 * spec-derived and not reference-verified; the inspector reports
 * tiled files as such instead of pretending to decode them.
 *
 * Typed view of an EXR header. */
public class ExrHeaderInfo(
    public val version: Int,
    public val isTiled: Boolean,
    public val isDeep: Boolean,
    public val channels: List<ExrChannel>,
    public val compression: ExrCompression,
    public val dataWindow: IntArray,
    public val displayWindow: IntArray?,
    public val lineOrder: Int,
    public val pixelAspectRatio: Float,
    public val attributes: Map<String, String>,
) {
    public val width: Int get() = dataWindow[2] - dataWindow[0] + 1
    public val height: Int get() = dataWindow[3] - dataWindow[1] + 1

    public fun describe(): String {
        val builder = StringBuilder()
        builder.append("EXR ${width}x$height compression=$compression")
        if (isTiled) builder.append(" tiled")
        if (isDeep) builder.append(" deep")
        builder.append('\n')
        for (channel in channels) {
            builder
                .append("  channel ${channel.name}: ${channel.pixelType}")
                .append(" sampling ${channel.xSampling}x${channel.ySampling}\n")
        }
        for ((name, value) in attributes.entries.sortedBy { it.key }) {
            builder.append("  $name = $value\n")
        }
        return builder.toString()
    }
}

public data class ExrChannelStats(
    public val name: String,
    public val min: Float,
    public val max: Float,
    public val mean: Double,
    public val rms: Double,
    public val nanCount: Int,
    public val infiniteCount: Int,
    public val negativeCount: Int,
)

public enum class ToneMapOperator {
    /** value / (1 + value), classic photographic shoulder. */
    REINHARD,

    /** Stephen Hill's ACES fitted curve approximation. */
    ACES,

    /** Exponential filmic: 1 - exp(-value). */
    EXPONENTIAL,

    /** Plain clamp, for data inspection. */
    CLAMP,
}

public object ExrInspector {
    private const val MAGIC_BYTES: String = "762f3101"

    public fun isExr(bytes: ByteArray): Boolean =
        bytes.size >= 4 &&
            bytes[0] == 0x76.toByte() &&
            bytes[1] == 0x2F.toByte() &&
            bytes[2] == 0x31.toByte() &&
            bytes[3] == 0x01.toByte()

    /**
     * Parses the header without decoding chunks. Works for scanline
     * and tiled files; deep files are flagged.
     */
    public fun inspect(bytes: ByteArray): ExrHeaderInfo {
        if (!isExr(bytes)) throw ImportException("not an EXR file (bad magic, expected $MAGIC_BYTES)")
        if (bytes.size < 8) throw ImportException("EXR file too small")
        val versionWord = readU32(bytes, 4)
        val version = versionWord and 0xFF
        val isTiled = versionWord and 0x200 != 0
        val isDeep = versionWord and 0x800 != 0
        var offset = 8
        var channels: List<ExrChannel> = emptyList()
        var compression = ExrCompression.NONE
        var dataWindow: IntArray? = null
        var displayWindow: IntArray? = null
        var lineOrder = 0
        var pixelAspectRatio = 1f
        val attributes = LinkedHashMap<String, String>()
        while (true) {
            if (offset >= bytes.size) throw ImportException("EXR header not terminated")
            if (bytes[offset].toInt() == 0) break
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
                "channels" -> channels = parseChannelList(value)
                "compression" ->
                    compression = ExrCompression.fromCode(value.firstOrNull()?.toInt()?.and(0xFF) ?: 0)
                "dataWindow" -> dataWindow = parseWindow(value, name)
                "displayWindow" -> displayWindow = parseWindow(value, name)
                "lineOrder" -> lineOrder = value.firstOrNull()?.toInt()?.and(0xFF) ?: 0
                "pixelAspectRatio" ->
                    if (value.size >= 4) pixelAspectRatio = Float.fromBits(readU32(value, 0))
                else -> attributes[name] = formatAttribute(type, value)
            }
        }
        val window = dataWindow ?: throw ImportException("EXR missing dataWindow")
        return ExrHeaderInfo(
            version = version,
            isTiled = isTiled,
            isDeep = isDeep,
            channels = channels,
            compression = compression,
            dataWindow = window,
            displayWindow = displayWindow,
            lineOrder = lineOrder,
            pixelAspectRatio = pixelAspectRatio,
            attributes = attributes,
        )
    }

    private fun parseWindow(
        value: ByteArray,
        name: String,
    ): IntArray {
        if (value.size < 16) throw ImportException("EXR $name too small")
        return IntArray(4) { readU32(value, it * 4) }
    }

    private fun parseChannelList(value: ByteArray): List<ExrChannel> {
        val channels = mutableListOf<ExrChannel>()
        var offset = 0
        while (offset < value.size && value[offset].toInt() != 0) {
            val nameEnd = indexOfZero(value, offset)
            val name = value.copyOfRange(offset, nameEnd).decodeToString()
            offset = nameEnd + 1
            if (offset + 16 > value.size) throw ImportException("EXR channel '$name' truncated")
            val pixelType = ExrPixelType.fromCode(readU32(value, offset))
            val xSampling = readU32(value, offset + 8)
            val ySampling = readU32(value, offset + 12)
            channels += ExrChannel(name, pixelType, max(1, xSampling), max(1, ySampling))
            offset += 16
        }
        return channels
    }

    private fun formatAttribute(
        type: String,
        value: ByteArray,
    ): String =
        when (type) {
            "string" -> value.decodeToString()
            "int" -> if (value.size >= 4) readU32(value, 0).toString() else "$type(${value.size} bytes)"
            "float" ->
                if (value.size >= 4) Float.fromBits(readU32(value, 0)).toString() else "$type(${value.size} bytes)"
            "rational" ->
                if (value.size >= 8) {
                    "${readU32(value, 0)}/${readU32(value, 4)}"
                } else {
                    "$type(${value.size} bytes)"
                }
            "v2f" ->
                if (value.size >= 8) {
                    "(${Float.fromBits(readU32(value, 0))}, ${Float.fromBits(readU32(value, 4))})"
                } else {
                    "$type(${value.size} bytes)"
                }
            "box2i" ->
                if (value.size >= 16) {
                    val window = IntArray(4) { readU32(value, it * 4) }
                    "[${window[0]},${window[1]} - ${window[2]},${window[3]}]"
                } else {
                    "$type(${value.size} bytes)"
                }
            "chromaticities" ->
                if (value.size >= 32) {
                    (0 until 8).joinToString(", ", "(", ")") {
                        "%.4f".format(Float.fromBits(readU32(value, it * 4)))
                    }
                } else {
                    "$type(${value.size} bytes)"
                }
            else -> "$type(${value.size} bytes)"
        }

    private fun indexOfZero(
        bytes: ByteArray,
        start: Int,
    ): Int {
        var index = start
        while (index < bytes.size && bytes[index].toInt() != 0) index++
        if (index >= bytes.size) throw ImportException("EXR header string not terminated")
        return index
    }

    private fun readU32(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}

public object ExrAnalysis {
    /** Per-channel range/mean/RMS and non-finite counts. */
    public fun channelStats(image: ExrImage): List<ExrChannelStats> =
        image.channels.map { channel ->
            val data = image.channelData[channel.name] ?: FloatArray(0)
            var min = Float.POSITIVE_INFINITY
            var max = Float.NEGATIVE_INFINITY
            var sum = 0.0
            var squareSum = 0.0
            var finite = 0
            var nan = 0
            var infinite = 0
            var negative = 0
            for (value in data) {
                when {
                    value.isNaN() -> nan++
                    value.isInfinite() -> infinite++
                    else -> {
                        finite++
                        if (value < min) min = value
                        if (value > max) max = value
                        if (value < 0f) negative++
                        sum += value
                        squareSum += value.toDouble() * value
                    }
                }
            }
            ExrChannelStats(
                name = channel.name,
                min = if (finite == 0) 0f else min,
                max = if (finite == 0) 0f else max,
                mean = if (finite == 0) 0.0 else sum / finite,
                rms = if (finite == 0) 0.0 else sqrt(squareSum / finite),
                nanCount = nan,
                infiniteCount = infinite,
                negativeCount = negative,
            )
        }

    /**
     * Geometric-mean luminance of the RGB channels, the usual
     * auto-exposure reference. Returns 0 for an all-black image.
     */
    public fun geometricMeanLuminance(image: ExrImage): Double {
        val hdr = image.toHdrImage()
        var logSum = 0.0
        var count = 0
        for (index in 0 until image.width * image.height) {
            val luminance =
                0.2126 * hdr.rgb[index * 3] + 0.7152 * hdr.rgb[index * 3 + 1] +
                    0.0722 * hdr.rgb[index * 3 + 2]
            if (luminance > 0f && luminance.isFinite()) {
                logSum += ln(luminance.toDouble())
                count++
            }
        }
        return if (count == 0) 0.0 else exp(logSum / count)
    }

    /** Exposure multiplier that maps geometric-mean luminance to 0.18. */
    public fun autoExposure(image: ExrImage): Double {
        val mean = geometricMeanLuminance(image)
        return if (mean <= 0.0) 1.0 else 0.18 / mean
    }

    /**
     * Tone maps to an LDR RGBA8 texture: exposure, operator, then
     * linear-to-sRGB. Alpha comes from the A channel when present.
     */
    public fun toneMap(
        image: ExrImage,
        operator: ToneMapOperator = ToneMapOperator.ACES,
        exposure: Double = 1.0,
    ): TextureData {
        val hdr = image.toHdrImage()
        val alpha = image.channelData["A"]
        val out = ByteArray(image.width * image.height * 4)
        for (index in 0 until image.width * image.height) {
            for (channel in 0 until 3) {
                val linear = hdr.rgb[index * 3 + channel] * exposure
                val mapped = applyOperator(operator, linear)
                out[index * 4 + channel] =
                    (linearToSrgb(mapped) * 255.0 + 0.5)
                        .toInt()
                        .coerceIn(0, 255)
                        .toByte()
            }
            val alphaValue = alpha?.getOrElse(index) { 1f } ?: 1f
            out[index * 4 + 3] = (alphaValue.coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
        }
        return TextureData(image.width, image.height, out)
    }

    public fun applyOperator(
        operator: ToneMapOperator,
        value: Double,
    ): Double {
        val clamped = if (value.isNaN()) 0.0 else max(0.0, value)
        return when (operator) {
            ToneMapOperator.REINHARD -> clamped / (1.0 + clamped)
            ToneMapOperator.EXPONENTIAL -> 1.0 - exp(-clamped)
            ToneMapOperator.CLAMP -> minOf(1.0, clamped)
            ToneMapOperator.ACES -> {
                // Stephen Hill ACES fitted curve.
                val a = 2.51
                val b = 0.03
                val c = 2.43
                val d = 0.59
                val e = 0.14
                ((clamped * (a * clamped + b)) / (clamped * (c * clamped + d) + e))
                    .coerceIn(0.0, 1.0)
            }
        }
    }

    public fun linearToSrgb(value: Double): Double {
        val clamped = value.coerceIn(0.0, 1.0)
        return if (clamped <= 0.0031308) {
            clamped * 12.92
        } else {
            1.055 * clamped.pow(1.0 / 2.4) - 0.055
        }
    }

    public fun srgbToLinear(value: Double): Double {
        val clamped = value.coerceIn(0.0, 1.0)
        return if (clamped <= 0.04045) {
            clamped / 12.92
        } else {
            ((clamped + 0.055) / 1.055).pow(2.4)
        }
    }

    /**
     * Builds an [ExrImage] from an LDR texture (sRGB decoded to
     * linear), ready for [ExrCodec.write].
     */
    public fun fromTexture(texture: TextureData): ExrImage {
        val size = texture.width * texture.height
        val channels =
            listOf("R", "G", "B", "A")
                .map { name ->
                    val data = FloatArray(size)
                    val channelIndex = "RGBA".indexOf(name)
                    for (index in 0 until size) {
                        val byte = texture.rgba[index * 4 + channelIndex].toInt() and 0xFF
                        data[index] =
                            if (name == "A") {
                                byte / 255f
                            } else {
                                srgbToLinear(byte / 255.0).toFloat()
                            }
                    }
                    name to data
                }.toMap()
        return ExrImage(
            width = texture.width,
            height = texture.height,
            channels = listOf("A", "B", "G", "R").map { ExrChannel(it, ExrPixelType.HALF) },
            channelData = channels,
            compression = ExrCompression.ZIP,
            attributes = emptyMap(),
        )
    }
}

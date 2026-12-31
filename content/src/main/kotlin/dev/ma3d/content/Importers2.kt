package dev.ma3d.content

import dev.ma3d.math.Vec3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Phase 5 importers: 16-bit PCM WAV decoding, glTF embedded-buffer accessor
 * decoding (float32 VEC3 positions + uint16/uint32 indices), and a bitmap
 * font signed-distance-field generator. Malformed input raises
 * [ImportException] with a specific reason; nothing is silently repaired.
 */
public data class WavData(
    public val sampleRate: Int,
    public val channels: Int,
    public val samples: FloatArray,
) {
    public val frameCount: Int get() = if (channels == 0) 0 else samples.size / channels

    override fun equals(other: Any?): Boolean =
        other is WavData &&
            sampleRate == other.sampleRate &&
            channels == other.channels &&
            samples.contentEquals(other.samples)

    override fun hashCode(): Int = 31 * (31 * sampleRate + channels) + samples.contentHashCode()
}

public object WavDecoder {
    public fun decode(bytes: ByteArray): WavData {
        if (bytes.size < 44) throw ImportException("WAV too small: ${bytes.size} bytes")

        fun ascii(
            offset: Int,
            length: Int,
        ): String = String(bytes, offset, length, Charsets.US_ASCII)
        if (ascii(0, 4) != "RIFF" || ascii(8, 4) != "WAVE") {
            throw ImportException("not a RIFF/WAVE file")
        }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var sampleRate = 0
        var channels = 0
        var bitsPerSample = 0
        var audioFormat = 0
        var dataStart = -1
        var dataLength = 0
        while (offset + 8 <= bytes.size) {
            val chunkId = ascii(offset, 4)
            val chunkSize = buffer.getInt(offset + 4)
            if (chunkSize < 0 || offset + 8 + chunkSize > bytes.size + 1) {
                throw ImportException("WAV chunk $chunkId overruns file")
            }
            when (chunkId) {
                "fmt " -> {
                    audioFormat = buffer.getShort(offset + 8).toInt()
                    channels = buffer.getShort(offset + 10).toInt()
                    sampleRate = buffer.getInt(offset + 12)
                    bitsPerSample = buffer.getShort(offset + 22).toInt()
                }
                "data" -> {
                    dataStart = offset + 8
                    dataLength = min(chunkSize, bytes.size - dataStart)
                }
            }
            offset += 8 + chunkSize + (chunkSize % 2)
        }
        if (audioFormat != 1) throw ImportException("only PCM WAV supported, format=$audioFormat")
        if (bitsPerSample != 16) throw ImportException("only 16-bit WAV supported, bits=$bitsPerSample")
        if (channels <= 0 || sampleRate <= 0) throw ImportException("WAV missing fmt chunk")
        if (dataStart < 0) throw ImportException("WAV missing data chunk")
        val count = dataLength / 2
        val samples =
            FloatArray(count) { i ->
                buffer.getShort(dataStart + i * 2).toFloat() / 32768f
            }
        return WavData(sampleRate, channels, samples)
    }
}

/**
 * Decodes the first mesh primitive of a glTF 2.0 document whose buffer is an
 * embedded base64 data URI. External buffers, sparse accessors, skins and
 * animations are declared unsupported, not faked.
 */
public object GltfMeshDecoder {
    public fun decodeFirstMesh(json: String): MeshData {
        val uri =
            Regex(""""uri"\s*:\s*"data:[^;]*;base64,([^"]+)"""")
                .find(json)
                ?.groupValues
                ?.get(1)
                ?: throw ImportException("glTF has no embedded base64 buffer")
        val bufferBytes =
            try {
                Base64.getDecoder().decode(uri)
            } catch (e: IllegalArgumentException) {
                throw ImportException("glTF buffer is not valid base64: ${e.message}")
            }
        val accessors = parseObjects(json, "accessors")
        val bufferViews = parseObjects(json, "bufferViews")
        if (accessors.isEmpty() || bufferViews.isEmpty()) {
            throw ImportException("glTF missing accessors/bufferViews")
        }
        val positionAccessorIndex =
            Regex(""""POSITION"\s*:\s*(\d+)""")
                .find(json)
                ?.groupValues
                ?.get(1)
                ?.toInt()
                ?: throw ImportException("glTF primitive missing POSITION")
        val indicesAccessorIndex =
            Regex(""""indices"\s*:\s*(\d+)""")
                .find(json)
                ?.groupValues
                ?.get(1)
                ?.toInt()

        val positions = decodeVec3Accessor(accessors, bufferViews, bufferBytes, positionAccessorIndex)
        val indices =
            if (indicesAccessorIndex != null) {
                decodeIndexAccessor(accessors, bufferViews, bufferBytes, indicesAccessorIndex)
            } else {
                positions.indices.toList()
            }
        if (indices.any { it !in positions.indices }) {
            throw ImportException("glTF index out of range")
        }
        return MeshData(positions, indices)
    }

    private fun parseObjects(
        json: String,
        key: String,
    ): List<Map<String, String>> {
        val start = Regex(""""$key"\s*:\s*\[""").find(json)?.range?.last ?: return emptyList()
        val objects = mutableListOf<Map<String, String>>()
        var depth = 0
        var objectStart = -1
        var inString = false
        var escaped = false
        for (i in start until json.length) {
            val c = json[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return objects
                }
                '{' -> {
                    if (depth == 1) objectStart = i
                    depth++
                }
                '}' -> {
                    depth--
                    if (depth == 1 && objectStart >= 0) {
                        val body = json.substring(objectStart, i + 1)
                        val fields = mutableMapOf<String, String>()
                        Regex(""""(\w+)"\s*:\s*("[^"]*"|-?\d+(?:\.\d+)?)""")
                            .findAll(body)
                            .forEach { fields[it.groupValues[1]] = it.groupValues[2].trim('"') }
                        objects += fields
                        objectStart = -1
                    }
                }
            }
        }
        throw ImportException("unterminated glTF array: $key")
    }

    private fun accessorSlice(
        accessors: List<Map<String, String>>,
        bufferViews: List<Map<String, String>>,
        bufferBytes: ByteArray,
        accessorIndex: Int,
    ): Triple<ByteBuffer, Int, Map<String, String>> {
        val accessor =
            accessors.getOrNull(accessorIndex)
                ?: throw ImportException("glTF accessor $accessorIndex missing")
        val viewIndex =
            accessor["bufferView"]?.toInt()
                ?: throw ImportException("glTF accessor missing bufferView")
        val view =
            bufferViews.getOrNull(viewIndex)
                ?: throw ImportException("glTF bufferView $viewIndex missing")
        val viewOffset = view["byteOffset"]?.toInt() ?: 0
        val accessorOffset = accessor["byteOffset"]?.toInt() ?: 0
        val count =
            accessor["count"]?.toInt()
                ?: throw ImportException("glTF accessor missing count")
        val start = viewOffset + accessorOffset
        if (start < 0 || start > bufferBytes.size) {
            throw ImportException("glTF accessor offset out of buffer")
        }
        val buffer = ByteBuffer.wrap(bufferBytes).order(ByteOrder.LITTLE_ENDIAN)
        return Triple(buffer, start, accessor + ("_count" to count.toString()))
    }

    private fun decodeVec3Accessor(
        accessors: List<Map<String, String>>,
        bufferViews: List<Map<String, String>>,
        bufferBytes: ByteArray,
        accessorIndex: Int,
    ): List<Vec3> {
        val (buffer, start, accessor) = accessorSlice(accessors, bufferViews, bufferBytes, accessorIndex)
        if (accessor["componentType"] != "5126" || accessor["type"] != "VEC3") {
            throw ImportException("only float32 VEC3 POSITION supported")
        }
        val count = accessor.getValue("_count").toInt()
        if (start + count * 12 > bufferBytes.size) {
            throw ImportException("glTF POSITION accessor overruns buffer")
        }
        return List(count) { i ->
            val base = start + i * 12
            Vec3(buffer.getFloat(base), buffer.getFloat(base + 4), buffer.getFloat(base + 8))
        }
    }

    private fun decodeIndexAccessor(
        accessors: List<Map<String, String>>,
        bufferViews: List<Map<String, String>>,
        bufferBytes: ByteArray,
        accessorIndex: Int,
    ): List<Int> {
        val (buffer, start, accessor) = accessorSlice(accessors, bufferViews, bufferBytes, accessorIndex)
        val count = accessor.getValue("_count").toInt()
        return when (accessor["componentType"]) {
            "5123" -> {
                if (start + count * 2 > bufferBytes.size) {
                    throw ImportException("glTF index accessor overruns buffer")
                }
                List(count) { buffer.getShort(start + it * 2).toInt() and 0xFFFF }
            }
            "5125" -> {
                if (start + count * 4 > bufferBytes.size) {
                    throw ImportException("glTF index accessor overruns buffer")
                }
                List(count) { buffer.getInt(start + it * 4) }
            }
            else -> throw ImportException(
                "only uint16/uint32 indices supported, got ${accessor["componentType"]}",
            )
        }
    }
}

/**
 * Signed distance field from a boolean glyph bitmap (Phase 5 font pipeline
 * model): positive inside, negative outside, exact Euclidean distance to
 * the nearest opposite pixel, clamped to [spread]. O(w*h*boundary) brute
 * force, correct for atlas-sized glyphs and testable exactly.
 */
public object SdfGenerator {
    public fun generate(
        bitmap: BooleanArray,
        width: Int,
        height: Int,
        spread: Float = 4f,
    ): FloatArray {
        require(width > 0 && height > 0 && bitmap.size == width * height) {
            "bitmap size must be width*height"
        }
        require(spread > 0f) { "spread must be positive" }
        val out = FloatArray(width * height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val inside = bitmap[y * width + x]
                var best = Float.MAX_VALUE
                for (oy in 0 until height) {
                    for (ox in 0 until width) {
                        if (bitmap[oy * width + ox] == inside) continue
                        val dx = (x - ox).toFloat()
                        val dy = (y - oy).toFloat()
                        val d = sqrt(dx * dx + dy * dy)
                        if (d < best) best = d
                    }
                }
                val signed = if (best == Float.MAX_VALUE) spread else min(best, spread)
                out[y * width + x] = if (inside) signed else -signed
            }
        }
        return out
    }
}

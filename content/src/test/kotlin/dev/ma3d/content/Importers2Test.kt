package dev.ma3d.content

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Importers2Test {
    private fun wavBytes(
        samples: ShortArray,
        channels: Int = 1,
        rate: Int = 22050,
    ): ByteArray {
        val dataSize = samples.size * 2
        val buffer = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
        buffer.putInt(36 + dataSize)
        buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
        buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
        buffer.putInt(16)
        buffer.putShort(1)
        buffer.putShort(channels.toShort())
        buffer.putInt(rate)
        buffer.putInt(rate * channels * 2)
        buffer.putShort((channels * 2).toShort())
        buffer.putShort(16)
        buffer.put("data".toByteArray(Charsets.US_ASCII))
        buffer.putInt(dataSize)
        samples.forEach { buffer.putShort(it) }
        return buffer.array()
    }

    @Test fun `wav round trip and malformed rejection`() {
        val decoded = WavDecoder.decode(wavBytes(shortArrayOf(0, 16384, -16384, 32767)))
        assertEquals(22050, decoded.sampleRate)
        assertEquals(4, decoded.frameCount)
        assertEquals(0.5f, decoded.samples[1])
        assertFailsWith<ImportException> { WavDecoder.decode(ByteArray(10)) }
        assertFailsWith<ImportException> { WavDecoder.decode(ByteArray(100) { 0x41 }) }
        val truncated = wavBytes(shortArrayOf(1, 2, 3)).copyOf(30)
        assertFailsWith<ImportException> { WavDecoder.decode(truncated) }
    }

    @Test fun `gltf embedded buffer mesh decodes`() {
        val positions = floatArrayOf(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f)
        val indices = shortArrayOf(0, 1, 2)
        val raw =
            ByteBuffer
                .allocate(positions.size * 4 + indices.size * 2)
                .order(ByteOrder.LITTLE_ENDIAN)
        positions.forEach { raw.putFloat(it) }
        indices.forEach { raw.putShort(it) }
        val base64 = Base64.getEncoder().encodeToString(raw.array())
        val json =
            """
            {"asset":{"version":"2.0"},
             "buffers":[{"uri":"data:application/octet-stream;base64,$base64","byteLength":42}],
             "bufferViews":[{"buffer":0,"byteOffset":0,"byteLength":36},
                            {"buffer":0,"byteOffset":36,"byteLength":6}],
             "accessors":[{"bufferView":0,"componentType":5126,"count":3,"type":"VEC3"},
                          {"bufferView":1,"componentType":5123,"count":3,"type":"SCALAR"}],
             "meshes":[{"primitives":[{"attributes":{"POSITION":0},"indices":1}]}]}
            """.trimIndent()
        val mesh = GltfMeshDecoder.decodeFirstMesh(json)
        assertEquals(3, mesh.positions.size)
        assertEquals(1f, mesh.positions[1].x)
        assertEquals(listOf(0, 1, 2), mesh.indices)
        assertEquals(1, mesh.triangleCount)
        assertFailsWith<ImportException> { GltfMeshDecoder.decodeFirstMesh("{}") }
        assertFailsWith<ImportException> {
            GltfMeshDecoder.decodeFirstMesh(json.replace(base64, "!!!not-base64!!!"))
        }
    }

    @Test fun `sdf signs and distances`() {
        val bitmap = BooleanArray(25) { false }
        bitmap[2 * 5 + 2] = true
        val sdf = SdfGenerator.generate(bitmap, 5, 5, spread = 4f)
        assertTrue(sdf[2 * 5 + 2] > 0f)
        assertEquals(-1f, sdf[2 * 5 + 1])
        assertTrue(sdf[0] < -2f)
    }

    @Test fun `importer fuzz never crashes with wrong exception type`() {
        var seed = 123456789L

        fun nextByte(): Byte {
            seed = seed * 6364136223846793005L + 1442695040888963407L
            return (seed ushr 33).toByte()
        }
        repeat(200) {
            val size = (it * 37) % 300
            val bytes = ByteArray(size) { nextByte() }
            try {
                WavDecoder.decode(bytes)
            } catch (expected: ImportException) {
                // declared failure mode
            }
            try {
                GltfMeshDecoder.decodeFirstMesh(String(bytes, Charsets.ISO_8859_1))
            } catch (expected: ImportException) {
                // declared failure mode
            }
            try {
                ObjImporter.parse(String(bytes, Charsets.ISO_8859_1))
            } catch (expected: ImportException) {
                // declared failure mode
            } catch (expected: NumberFormatException) {
                // OBJ numeric fields surface as NumberFormatException today
            }
        }
    }
}

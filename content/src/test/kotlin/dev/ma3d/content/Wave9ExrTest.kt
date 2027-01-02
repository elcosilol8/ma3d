package dev.ma3d.content

import java.util.Base64
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Wave 9 EXR: PXR24/B44/B44A against reference files written by
 * OpenEXR 3.5 (21x13 gradient, R = x/20*2-0.5, G = y/12,
 * B = ((x*7+y*13)%17)/16, A = 1), plus writer round-trips and
 * error bounds. Our writer output was additionally decoded by
 * OpenEXR during development.
 */
public class Wave9ExrTest {
    private fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)

    private fun assertGradient(
        image: ExrImage,
        tolerance: Double,
    ) {
        assertEquals(21, image.width)
        assertEquals(13, image.height)
        var maxError = 0.0
        for (y in 0 until 13) {
            for (x in 0 until 21) {
                val index = y * 21 + x
                maxError = maxOf(maxError, abs(image.channel("R")[index] - (x / 20.0 * 2 - 0.5)))
                maxError = maxOf(maxError, abs(image.channel("G")[index] - y / 12.0))
                maxError = maxOf(maxError, abs(image.channel("B")[index] - ((x * 7 + y * 13) % 17) / 16.0))
                maxError = maxOf(maxError, abs(image.channel("A")[index] - 1.0))
            }
        }
        assertTrue(maxError < tolerance, "maxError=$maxError tolerance=$tolerance")
    }

    @Test
    public fun pxr24ReferenceHalfDecodes() {
        val image = ExrLossyCodec.read(decodeBase64(EXR_PXR24_HALF))
        assertEquals(ExrCompression.PXR24, image.compression)
        assertGradient(image, 0.001)
    }

    @Test
    public fun pxr24ReferenceFloatDecodes() {
        val image = ExrLossyCodec.read(decodeBase64(EXR_PXR24_FLOAT))
        assertEquals(ExrCompression.PXR24, image.compression)
        assertGradient(image, 0.0001)
    }

    @Test
    public fun b44ReferenceDecodes() {
        val image = ExrLossyCodec.read(decodeBase64(EXR_B44_HALF))
        assertEquals(ExrCompression.B44, image.compression)
        assertGradient(image, 0.13) // B44 on the discontinuous B pattern: reference encoder also reaches 0.125
    }

    @Test
    public fun b44aReferenceDecodes() {
        val image = ExrLossyCodec.read(decodeBase64(EXR_B44A_HALF))
        assertEquals(ExrCompression.B44A, image.compression)
        assertGradient(image, 0.13) // B44 on the discontinuous B pattern: reference encoder also reaches 0.125
    }

    @Test
    public fun pizReferenceDecodesThroughUnifiedReader() {
        val half = ExrLossyCodec.read(decodeBase64(EXR_PIZ_HALF))
        assertEquals(ExrCompression.PIZ, half.compression)
        assertGradient(half, 0.001)
        val float = ExrLossyCodec.read(decodeBase64(EXR_PIZ_FLOAT))
        assertGradient(float, 0.001)
    }

    private fun gradientChannels(): Map<String, FloatArray> {
        val width = 37
        val height = 29

        fun channel(fn: (Int, Int) -> Float): FloatArray = FloatArray(width * height) { index -> fn(index % width, index / width) }
        return mapOf(
            "R" to channel { x, _ -> x / 36f * 2 - 0.5f },
            "G" to channel { _, y -> y / 28f },
            "B" to channel { x, y -> ((x * 7 + y * 13) % 17) / 16f },
            "A" to channel { _, _ -> 1f },
        )
    }

    @Test
    public fun writerRoundTripsEverySupportedCompression() {
        val channels = gradientChannels()
        val tolerances =
            mapOf(
                ExrCompression.NONE to 0.001,
                ExrCompression.RLE to 0.001,
                ExrCompression.ZIPS to 0.001,
                ExrCompression.ZIP to 0.001,
                ExrCompression.PIZ to 0.001,
                ExrCompression.PXR24 to 0.001,
                ExrCompression.B44 to 0.13,
                ExrCompression.B44A to 0.13,
            )
        for ((compression, tolerance) in tolerances) {
            val bytes = ExrLossyCodec.write(37, 29, channels, compression)
            val image = ExrLossyCodec.read(bytes)
            assertEquals(compression, image.compression, "$compression")
            assertEquals(37, image.width)
            assertEquals(29, image.height)
            var maxError = 0.0
            for ((name, data) in channels) {
                val decoded = image.channel(name)
                for (index in data.indices) {
                    maxError = maxOf(maxError, abs(data[index] - decoded[index]).toDouble())
                }
            }
            assertTrue(maxError < tolerance, "$compression maxError=$maxError")
        }
    }

    @Test
    public fun pxr24FloatWriterKeeps24BitPrecision() {
        val channels = gradientChannels()
        val floatTypes = channels.keys.associateWith { ExrPixelType.FLOAT }
        val bytes = ExrLossyCodec.write(37, 29, channels, ExrCompression.PXR24, floatTypes)
        val image = ExrLossyCodec.read(bytes)
        var maxError = 0.0
        for ((name, data) in channels) {
            val decoded = image.channel(name)
            for (index in data.indices) {
                maxError = maxOf(maxError, abs(data[index] - decoded[index]).toDouble())
            }
        }
        assertTrue(maxError < 0.0001, "maxError=$maxError")
    }

    @Test
    public fun b44FlatBlocksAndEdgeSizes() {
        // Constant image: B44A must use flat blocks and be exact.
        val constant = mapOf("Y" to FloatArray(16 * 16) { 0.5f })
        val flatBytes = ExrLossyCodec.write(16, 16, constant, ExrCompression.B44A)
        val flat = ExrLossyCodec.read(flatBytes)
        assertTrue(flat.channel("Y").all { it == 0.5f })
        val b44Bytes = ExrLossyCodec.write(16, 16, constant, ExrCompression.B44)
        assertTrue(flatBytes.size < b44Bytes.size, "flat ${flatBytes.size} vs b44 ${b44Bytes.size}")
        // Odd sizes exercise partial blocks and raw fallback.
        for ((width, height) in listOf(1 to 1, 2 to 2, 5 to 3, 3 to 33, 64 to 1)) {
            val data = FloatArray(width * height) { (it % 7) / 6f }
            for (compression in listOf(ExrCompression.B44, ExrCompression.B44A, ExrCompression.PXR24)) {
                val image = ExrLossyCodec.read(ExrLossyCodec.write(width, height, mapOf("Y" to data), compression))
                assertEquals(width, image.width, "$compression ${width}x$height")
                assertEquals(height, image.height)
                var maxError = 0.0
                for (index in data.indices) {
                    maxError = maxOf(maxError, abs(data[index] - image.channel("Y")[index]).toDouble())
                }
                assertTrue(maxError < 0.1, "$compression ${width}x$height maxError=$maxError")
            }
        }
    }

    @Test
    public fun b44BlockPackUnpackRoundTrip() {
        val values = FloatArray(16) { it / 8f - 0.5f }
        val halfBits = IntArray(16) { HalfFloat.fromFloat(values[it]) }
        for (flatAllowed in listOf(false, true)) {
            val packed = ExrLossyCodec.b44PackBlock(halfBits, flatAllowed)
            assertEquals(14, packed.size)
            val (unpacked, consumed) = ExrLossyCodec.b44UnpackBlock(packed, 0)
            assertEquals(14, consumed)
            var totalError = 0f
            for (index in 0 until 16) {
                val error = abs(values[index] - HalfFloat.toFloat(unpacked[index]))
                totalError += error
                assertTrue(error < 0.26f, "index $index error $error")
            }
            assertTrue(totalError / 16 < 0.05f, "mean error ${totalError / 16}")
        }
        val flat = ExrLossyCodec.b44PackBlock(IntArray(16) { HalfFloat.fromFloat(2f) }, flatAllowed = true)
        assertEquals(3, flat.size)
        val (flatValues, flatConsumed) = ExrLossyCodec.b44UnpackBlock(flat, 0)
        assertEquals(3, flatConsumed)
        assertTrue(flatValues.all { HalfFloat.toFloat(it) == 2f })
    }

    @Test
    public fun pxr24ValueRoundingMatchesReference() {
        // Reference behaviour: low mantissa byte rounds to nearest.
        assertEquals(0x3F8001L, ExrLossyCodec.pxr24Value(Float.fromBits(0x3F8000FF), ExrPixelType.FLOAT))
        assertEquals(0x3F8001L, ExrLossyCodec.pxr24Value(Float.fromBits(0x3F800080), ExrPixelType.FLOAT))
        assertEquals(0x3F8000L, ExrLossyCodec.pxr24Value(Float.fromBits(0x3F80007F), ExrPixelType.FLOAT))
        assertEquals(1.0f, ExrLossyCodec.pxr24Float(0x3F8000L, ExrPixelType.FLOAT))
    }

    @Test
    public fun dwaIsRejectedWithNamedError() {
        val bytes = ExrLossyCodec.write(4, 4, mapOf("Y" to FloatArray(16) { 1f }), ExrCompression.ZIP)
        // Patch the compression attribute byte to DWAA (8): find
        // the "compression" attribute value in the header.
        val patched = bytes.copyOf()
        val marker = "compression\u0000compression\u0000".encodeToByteArray()
        var found = -1
        for (index in 0..patched.size - marker.size) {
            if (marker.indices.all { patched[index + it] == marker[it] }) {
                found = index + marker.size + 4
                break
            }
        }
        assertTrue(found > 0, "compression attribute not found")
        patched[found] = ExrCompression.DWAA.code.toByte()
        val failure = assertFailsWith<ImportException> { ExrLossyCodec.read(patched) }
        assertTrue(failure.message!!.contains("DWAA"), failure.message)
    }

    @Test
    public fun measureErrorReportsLossyBounds() {
        val channels = gradientChannels()
        val pxrError = ExrLossyCodec.measureError(37, 29, channels, ExrCompression.PXR24)
        val b44Error = ExrLossyCodec.measureError(37, 29, channels, ExrCompression.B44)
        val zipError = ExrLossyCodec.measureError(37, 29, channels, ExrCompression.ZIP)
        assertTrue(zipError < 0.001, "zip $zipError")
        assertTrue(pxrError < 0.001, "pxr $pxrError")
        assertTrue(b44Error in 0.0..0.13, "b44 $b44Error")
    }

    private companion object {
        private val EXR_PXR24_HALF: String =
            "di8xAQIAAABjaGFubmVscwBjaGxpc3QASQAAAEEAAQAAAAAAAAABAAAAAQAAAEIAAQAAAAAAAAABAAAAAQAAAEcAAQAAAAAAAAAB" +
                "AAAAAQAAAFIAAQAAAAAAAAABAAAAAQAAAABjb21wcmVzc2lvbgBjb21wcmVzc2lvbgABAAAABWRhdGFXaW5kb3cAYm94MmkAEAAA" +
                "AAAAAAAAAAAAFAAAAAwAAABkaXNwbGF5V2luZG93AGJveDJpABAAAAAAAAAAAAAAABQAAAAMAAAAbGluZU9yZGVyAGxpbmVPcmRl" +
                "cgABAAAAAHBpeGVsQXNwZWN0UmF0aW8AZmxvYXQABAAAAAAAgD9zY3JlZW5XaW5kb3dDZW50ZXIAdjJmAAgAAAAAAAAAAAAAAHNj" +
                "cmVlbldpbmRvd1dpZHRoAGZsb2F0AAQAAAAAAIA/AFMBAAAAAAAAAAAAABIBAAB4Xr2VwQ3CMAxFPzQVHBgFECCgFFiCAyuka2QN" +
                "WIEF2IALXYYDqAgQUgptGruoHBJfItn60ZPtL6/ROCKRhZdekIXXbnAXt84pEhkAKAWliuevOL5ez8dmKNqtlpGVyQ57iWS3T9Nz" +
                "mspEJnJt1H/HMieron7IqqgDogWwZXJOOBdFEw3UsokG6phofXLOzHl/UUtAA3VKtHXhgrNvraZG1XA26oxoffZzRV0UXhgXKTUn" +
                "WgAHJueEM6YuioSu2KgLW1obLjjn1EW3jr2a+mE5vfVzRF0U3O3V1E9MtJ73kxqecRGwJNq6cMEZUxf1AsZFUCynt7lzZzPkzqZa" +
                "Ea3PuU+YsxnlJQu1+Z/NOd/3jHpL"
        private val EXR_PXR24_FLOAT: String =
            "di8xAQIAAABjaGFubmVscwBjaGxpc3QASQAAAEEAAgAAAAAAAAABAAAAAQAAAEIAAgAAAAAAAAABAAAAAQAAAEcAAgAAAAAAAAAB" +
                "AAAAAQAAAFIAAgAAAAAAAAABAAAAAQAAAABjb21wcmVzc2lvbgBjb21wcmVzc2lvbgABAAAABWRhdGFXaW5kb3cAYm94MmkAEAAA" +
                "AAAAAAAAAAAAFAAAAAwAAABkaXNwbGF5V2luZG93AGJveDJpABAAAAAAAAAAAAAAABQAAAAMAAAAbGluZU9yZGVyAGxpbmVPcmRl" +
                "cgABAAAAAHBpeGVsQXNwZWN0UmF0aW8AZmxvYXQABAAAAAAAgD9zY3JlZW5XaW5kb3dDZW50ZXIAdjJmAAgAAAAAAAAAAAAAAHNj" +
                "cmVlbldpbmRvd1dpZHRoAGZsb2F0AAQAAAAAAIA/AFMBAAAAAAAAAAAAAFcBAAB4XtWWIW6EQBiFHx5RU4FDV20yeodNdQWmvrqK" +
                "I8wRaheFbg1JD1AOwMj6OcKegGlCtwvMvEloVgz7C8RLHj8f8/8vU4CUIlqgJCyG5PJAJ2FhVN6Wqto13V11eDsZY1ROvFfXl7XW" +
                "Pu4dte8/lejVkxBZlmVZmqZpCq0FhIYWoj7Wx1rrXuvCMY61nr040y7wy1/aJT4xA+5nj/VONHwQLTb7dNgT/nTYM3xiBiTR8EC0" +
                "LbLLxayf8Zv5rP/hE3OAfX33uOx7d9WHBFY5qz7iE3OA/WZmniTd8OInXVsSc4D9m2h4Jlpsdj/pJHI/6Qx/Je2+vuKySz/pBnR+" +
                "0p14ztPu90Tb4rlLP+kCQU/MAfZbyfnLvs/xSdI1HTEH2PlvYhWZ3U+6BDs/6VRFzAF2Ot5bnHk/6fiVtiXmAPsr0bY485IknTyQ" +
                "K+0/sm599yvZfwBtpC7t"
        private val EXR_B44_HALF: String =
            "di8xAQIAAABjaGFubmVscwBjaGxpc3QASQAAAEEAAQAAAAAAAAABAAAAAQAAAEIAAQAAAAAAAAABAAAAAQAAAEcAAQAAAAAAAAAB" +
                "AAAAAQAAAFIAAQAAAAAAAAABAAAAAQAAAABjb21wcmVzc2lvbgBjb21wcmVzc2lvbgABAAAABmRhdGFXaW5kb3cAYm94MmkAEAAA" +
                "AAAAAAAAAAAAFAAAAAwAAABkaXNwbGF5V2luZG93AGJveDJpABAAAAAAAAAAAAAAABQAAAAMAAAAbGluZU9yZGVyAGxpbmVPcmRl" +
                "cgABAAAAAHBpeGVsQXNwZWN0UmF0aW8AZmxvYXQABAAAAAAAgD9zY3JlZW5XaW5kb3dDZW50ZXIAdjJmAAgAAAAAAAAAAAAAAHNj" +
                "cmVlbldpbmRvd1dpZHRoAGZsb2F0AAQAAAAAAIA/AFMBAAAAAAAAAAAAAEAFAAC8AAIIIIIIIIIIIIIIILwAAggggggggggggggg" +
                "vAACCCCCCCCCCCCCCCC8AAIIIIIIIIIIIIIIILwAAgggggggggggggggvAACCCCCCCCCCCCCCCC8AAIIIIIIIIIIIIIIILwAAggg" +
                "ggggggggggggvAACCCCCCCCCCCCCCCC8AAIIIIIIIIIIIIIIILwAAgggggggggggggggvAACCCCCCCCCCCCCCCC8AAIIIIIIIIII" +
                "IIIIILwAAgggggggggggggggvAACCCCCCCCCCCCCCCC8AAIIIIIIIIIIIIIIILwAAgggggggggggggggvAACCCCCCCCCCCCCCCC8" +
                "AAIIIIIIIIIIIIIIILwAAgggggggggggggggvAACCCCCCCCCCCCCCCC8AAIIIIIIIIIIIIIIILwAAgggggggggggggggvAACCCCC" +
                "CCCCCCCCCCCAACfX3vHIo4o3W3BIpLoAJfdlZijdmcEiij8ctYAluh+KZwNuKPyR1mK8AB3HGFDJ66cUxT56uLgAJfdmEikc8cij" +
                "ijdbtIAkb1+CCCCCCCCCCCCrgCaH3pnA44o/G3WYpLoAJfeGbij8kcZiijmctgAdTdynFMU+eri5QyeAACfX3vHIo4o3W3BIpLoA" +
                "JfdlZijdmcEiij8ctQAc75yCCCCCCCCCCCCwAB93G8UxaJ6uElDJ67oAJfeccijmjdbiEikcuAAl2V+KN1twSKSPxyKrgCaH3pnA" +
                "44o/G3WYpLoAJfeGbij8kcZiijmctgAdTdyCCCCCCCCCCCCxACYIIJJJJBBBBO+++7sAHgggSSSSrrrrFFFFuAAaCCC6664YYYbT" +
                "TTSwAB4IIMcccZ5551FFFLqAJgggccccjjjjEEEEtwACCCCCCCCCCCCCCCCAACd4oYIIIIIIIIIIIIAAJ3ihgggggggggggggAAn" +
                "eKGCCCCCCCCCCCCAACd4oYIIIIIIIIIIIIAAJ3ihgggggggggggggAAneKGCCCCCCCCCCCC1WxNda4IIIIIIIIIIILVbE11rgggg" +
                "ggggggggtVsTXWuCCCCCCCCCCCC1WxNda4IIIIIIIIIIILVbE11rggggggggggggtVsTXWuCCCCCCCCCCCC5VQ9dtYIIIIIIIIII" +
                "ILlVD121gggggggggggguVUPXbWCCCCCCCCCCCC5VQ9dtYIIIIIIIIIIILlVD121gggggggggggguVUPXbWCCCCCCCCCCCC8AAII" +
                "IIIIIIIIIIIIILwAAgggggggggggggggvAACCCCCCCCCCCCCCCC8AAIIIIIIIIIIIIIIILwAAgggggggggggggggvAACCCCCCCCC" +
                "CCCCCCBH+RYIILbbbbbbbc8881JmJggg33333333iiiitM0SCCDrrrrnnnm22225mA4IIOuuuueeeeuuurxmCggg666655556666" +
                "vgACCCCCCCCCCCCCCCBH+RYIILbbbbbbbc8881JmJggg33333333iiiitM0SCCDrrrrnnnm22225mA4IIOuuuueeeeuuurxmCggg" +
                "666655556666vgACCCCCCCCCCCCCCCBH+RYIILbbbbbbbc8881JmJggg33333333iiiitM0SCCDrrrrnnnm22225mA4IIOuuuuee" +
                "eeuuurxmCggg666655556666vgACCCCCCCCCCCCCCCBH+RYIILbbbbbbbc8881JmJggg33333333iiiitM0SCCDrrrrnnnm22225" +
                "mA4IIOuuuueeeeuuurxmCggg666655556666vgACCCCCCCCCCCCCCCA="
        private val EXR_B44A_HALF: String =
            "di8xAQIAAABjaGFubmVscwBjaGxpc3QASQAAAEEAAQAAAAAAAAABAAAAAQAAAEIAAQAAAAAAAAABAAAAAQAAAEcAAQAAAAAAAAAB" +
                "AAAAAQAAAFIAAQAAAAAAAAABAAAAAQAAAABjb21wcmVzc2lvbgBjb21wcmVzc2lvbgABAAAAB2RhdGFXaW5kb3cAYm94MmkAEAAA" +
                "AAAAAAAAAAAAFAAAAAwAAABkaXNwbGF5V2luZG93AGJveDJpABAAAAAAAAAAAAAAABQAAAAMAAAAbGluZU9yZGVyAGxpbmVPcmRl" +
                "cgABAAAAAHBpeGVsQXNwZWN0UmF0aW8AZmxvYXQABAAAAAAAgD9zY3JlZW5XaW5kb3dDZW50ZXIAdjJmAAgAAAAAAAAAAAAAAHNj" +
                "cmVlbldpbmRvd1dpZHRoAGZsb2F0AAQAAAAAAIA/AFMBAAAAAAAAAAAAAL8DAAC8APy8APy8APy8APy8APy8APy8APy8APy8APy8" +
                "APy8APy8APy8APy8APy8APy8APy8APy8APy8APy8APy8APy8APy8APy8APyAACfX3vHIo4o3W3BIpLoAJfdlZijdmcEiij8ctYAl" +
                "uh+KZwNuKPyR1mK8AB3HGFDJ66cUxT56uLgAJfdmEikc8cijijdbtIAkb1+CCCCCCCCCCCCrgCaH3pnA44o/G3WYpLoAJfeGbij8" +
                "kcZiijmctgAdTdynFMU+eri5QyeAACfX3vHIo4o3W3BIpLoAJfdlZijdmcEiij8ctQAc75yCCCCCCCCCCCCwAB93G8UxaJ6uElDJ" +
                "67oAJfeccijmjdbiEikcuAAl2V+KN1twSKSPxyKrgCaH3pnA44o/G3WYpLoAJfeGbij8kcZiijmctgAdTdyCCCCCCCCCCCCxACYI" +
                "IJJJJBBBBO+++7sAHgggSSSSrrrrFFFFuAAaCCC6664YYYbTTTSwAB4IIMcccZ5551FFFLqAJgggccccjjjjEEEEtwD8gAAneKGC" +
                "CCCCCCCCCCCAACd4oYIIIIIIIIIIIIAAJ3ihgggggggggggggAAneKGCCCCCCCCCCCCAACd4oYIIIIIIIIIIIIAAJ3ihgggggggg" +
                "ggggtVsTXWuCCCCCCCCCCCC1WxNda4IIIIIIIIIIILVbE11rggggggggggggtVsTXWuCCCCCCCCCCCC1WxNda4IIIIIIIIIIILVb" +
                "E11rgggggggggggguVUPXbWCCCCCCCCCCCC5VQ9dtYIIIIIIIIIIILlVD121gggggggggggguVUPXbWCCCCCCCCCCCC5VQ9dtYII" +
                "IIIIIIIIILlVD121ggggggggggggvAD8vAD8vAD8vAD8vAD8vAD8R/kWCCC22222223PPPNSZiYIIN99999994ooorTNEggg6666" +
                "5555ttttuZgOCCDrrrrnnnnrrrq8ZgoIIOuuuueeeeuuur4A/Ef5FgggttttttttzzzzUmYmCCDfffffffeKKKK0zRIIIOuuuuee" +
                "ebbbbbmYDggg666655556666vGYKCCDrrrrnnnnrrrq+APxH+RYIILbbbbbbbc8881JmJggg33333333iiiitM0SCCDrrrrnnnm2" +
                "2225mA4IIOuuuueeeeuuurxmCggg666655556666vgD8R/kWCCC22222223PPPNSZiYIIN99999994ooorTNEggg66665555tttt" +
                "uZgOCCDrrrrnnnnrrrq8ZgoIIOuuuueeeeuuur4A/A=="
        private val EXR_PIZ_HALF: String =
            "di8xAQIAAABjaGFubmVscwBjaGxpc3QASQAAAEEAAQAAAAAAAAABAAAAAQAAAEIAAQAAAAAAAAABAAAAAQAAAEcAAQAAAAAAAAAB" +
                "AAAAAQAAAFIAAQAAAAAAAAABAAAAAQAAAABjb21wcmVzc2lvbgBjb21wcmVzc2lvbgABAAAABGRhdGFXaW5kb3cAYm94MmkAEAAA" +
                "AAAAAAAAAAAAFAAAAAwAAABkaXNwbGF5V2luZG93AGJveDJpABAAAAAAAAAAAAAAABQAAAAMAAAAbGluZU9yZGVyAGxpbmVPcmRl" +
                "cgABAAAAAHBpeGVsQXNwZWN0UmF0aW8AZmxvYXQABAAAAAAAgD9zY3JlZW5XaW5kb3dDZW50ZXIAdjJmAAgAAAAAAAAAAAAAAHNj" +
                "cmVlbldpbmRvd1dpZHRoAGZsb2F0AAQAAAAAAIA/AFMBAAAAAAAAAAAAAIgIAAAAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8" +
                "ADwAPAA8ADwAPAA8ADwAAAA3ADsANIA5ACwAOIA7ADUAOgAwgDgAPAA2gDoAMgA5AAAANwA7ADQAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAuGa2zbRmsmauAABmLmYyzTRmNgA4zTiaOWY6MzsAPGY8zTwzPZo9AD4APAA8ADwAPAA8" +
                "ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADyAOgAyADkAAAA3ADsANIA5ACwAOIA7ADUAOgAwgDgAPAA2gDoAMgA5AABV" +
                "LVUtVS1VLVUtVS1VLVUtVS1VLVUtVS1VLVUtVS1VLVUtVS1VLVUtVS0AuGa2zbRmsmauAABmLmYyzTRmNgA4zTiaOWY6MzsAPGY8" +
                "zTwzPZo9AD4APAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADyAOAA8ADaAOgAyADkAAAA3ADsANIA5ACwA" +
                "OIA7ADUAOgAwgDgAPAA2gDpVMVUxVTFVMVUxVTFVMVUxVTFVMVUxVTFVMVUxVTFVMVUxVTFVMVUxVTEAuGa2zbRmsmauAABmLmYy" +
                "zTRmNgA4zTiaOWY6MzsAPGY8zTwzPZo9AD4APAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwANQA6ADCA" +
                "OAA8ADaAOgAyADkAAAA3ADsANIA5ACwAOIA7ADUAOgAwgDgANAA0ADQANAA0ADQANAA0ADQANAA0ADQANAA0ADQANAA0ADQANAA0" +
                "ADQAuGa2zbRmsmauAABmLmYyzTRmNgA4zTiaOWY6MzsAPGY8zTwzPZo9AD4APAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwA" +
                "PAA8ADwAPAA8ADwALAA4gDsANQA6ADCAOAA8ADaAOgAyADkAAAA3ADsANIA5ACwAOIA7ADVVNVU1VTVVNVU1VTVVNVU1VTVVNVU1" +
                "VTVVNVU1VTVVNVU1VTVVNVU1VTUAuGa2zbRmsmauAABmLmYyzTRmNgA4zTiaOWY6MzsAPGY8zTwzPZo9AD4APAA8ADwAPAA8ADwA" +
                "PAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAOwA0gDkALAA4gDsANQA6ADCAOAA8ADaAOgAyADkAAAA3ADsANIA5ACyrNqs2" +
                "qzarNqs2qzarNqs2qzarNqs2qzarNqs2qzarNqs2qzarNqs2qzYAuGa2zbRmsmauAABmLmYyzTRmNgA4zTiaOWY6MzsAPGY8zTwz" +
                "PZo9AD4APAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAOQAAADcAOwA0gDkALAA4gDsANQA6ADCAOAA8" +
                "ADaAOgAyADkAAAA3ADsAOAA4ADgAOAA4ADgAOAA4ADgAOAA4ADgAOAA4ADgAOAA4ADgAOAA4ADgAuGa2zbRmsmauAABmLmYyzTRm" +
                "NgA4zTiaOWY6MzsAPGY8zTwzPZo9AD4APAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwANoA6ADIAOQAA" +
                "ADcAOwA0gDkALAA4gDsANQA6ADCAOAA8ADaAOgAyADmrOKs4qzirOKs4qzirOKs4qzirOKs4qzirOKs4qzirOKs4qzirOKs4qzgA" +
                "uGa2zbRmsmauAABmLmYyzTRmNgA4zTiaOWY6MzsAPGY8zTwzPZo9AD4APAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8" +
                "ADwAPAA8ADwAMIA4ADwANoA6ADIAOQAAADcAOwA0gDkALAA4gDsANQA6ADCAOAA8ADZVOVU5VTlVOVU5VTlVOVU5VTlVOVU5VTlV" +
                "OVU5VTlVOVU5VTlVOVU5VTkAuGa2zbRmsmauAABmLmYyzTRmNgA4zTiaOWY6MzsAPGY8zTwzPZo9AD4APAA8ADwAPAA8ADwAPAA8" +
                "ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADyAOwA1ADoAMIA4ADwANoA6ADIAOQAAADcAOwA0gDkALAA4gDsANQA6ADAAOgA6ADoA" +
                "OgA6ADoAOgA6ADoAOgA6ADoAOgA6ADoAOgA6ADoAOgA6ADoAuGa2zbRmsmauAABmLmYyzTRmNgA4zTiaOWY6MzsAPGY8zTwzPZo9" +
                "AD4APAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADyAOQAsADiAOwA1ADoAMIA4ADwANoA6ADIAOQAAADcA" +
                "OwA0gDkALAA4gDurOqs6qzqrOqs6qzqrOqs6qzqrOqs6qzqrOqs6qzqrOqs6qzqrOqs6qzoAuGa2zbRmsmauAABmLmYyzTRmNgA4" +
                "zTiaOWY6MzsAPGY8zTwzPZo9AD4APAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwANwA7ADSAOQAsADiA" +
                "OwA1ADoAMIA4ADwANoA6ADIAOQAAADcAOwA0gDlVO1U7VTtVO1U7VTtVO1U7VTtVO1U7VTtVO1U7VTtVO1U7VTtVO1U7VTsAuGa2" +
                "zbRmsmauAABmLmYyzTRmNgA4zTiaOWY6MzsAPGY8zTwzPZo9AD4APAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwA" +
                "PAA8ADwAMgA5AAAANwA7ADSAOQAsADiAOwA1ADoAMIA4ADwANoA6ADIAOQAAADcAPAA8ADwAPAA8ADwAPAA8ADwAPAA8ADwAPAA8" +
                "ADwAPAA8ADwAPAA8ADwAuGa2zbRmsmauAABmLmYyzTRmNgA4zTiaOWY6MzsAPGY8zTwzPZo9AD4="
        private val EXR_PIZ_FLOAT: String =
            "di8xAQIAAABjaGFubmVscwBjaGxpc3QASQAAAEEAAgAAAAAAAAABAAAAAQAAAEIAAgAAAAAAAAABAAAAAQAAAEcAAgAAAAAAAAAB" +
                "AAAAAQAAAFIAAgAAAAAAAAABAAAAAQAAAABjb21wcmVzc2lvbgBjb21wcmVzc2lvbgABAAAABGRhdGFXaW5kb3cAYm94MmkAEAAA" +
                "AAAAAAAAAAAAFAAAAAwAAABkaXNwbGF5V2luZG93AGJveDJpABAAAAAAAAAAAAAAABQAAAAMAAAAbGluZU9yZGVyAGxpbmVPcmRl" +
                "cgABAAAAAHBpeGVsQXNwZWN0UmF0aW8AZmxvYXQABAAAAAAAgD9zY3JlZW5XaW5kb3dDZW50ZXIAdjJmAAgAAAAAAAAAAAAAAHNj" +
                "cmVlbldpbmRvd1dpZHRoAGZsb2F0AAQAAAAAAIA/AFMBAAAAAAAAAAAAABARAAAAAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/" +
                "AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAAAAAADgPgAAYD8AAIA+AAAw" +
                "PwAAgD0AAAA/AABwPwAAoD4AAEA/AAAAPgAAED8AAIA/AADAPgAAUD8AAEA+AAAgPwAAAAAAAOA+AABgPwAAgD4AAAAAAAAAAAAA" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA" +
                "AAC/zczMvpqZmb7NzEy+zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+AAAAP5qZGT8zMzM/zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/" +
                "MzOzPwAAwD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACA" +
                "PwAAgD8AAIA/AACAPwAAgD8AAFA/AABAPgAAID8AAAAAAADgPgAAYD8AAIA+AAAwPwAAgD0AAAA/AABwPwAAoD4AAEA/AAAAPgAA" +
                "ED8AAIA/AADAPgAAUD8AAEA+AAAgPwAAAACrqqo9q6qqPauqqj2rqqo9q6qqPauqqj2rqqo9q6qqPauqqj2rqqo9q6qqPauqqj2r" +
                "qqo9q6qqPauqqj2rqqo9q6qqPauqqj2rqqo9q6qqPauqqj0AAAC/zczMvpqZmb7NzEy+zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+" +
                "AAAAP5qZGT8zMzM/zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOzPwAAwD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACA" +
                "PwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AABA/AACAPwAAwD4AAFA/AABAPgAA" +
                "ID8AAAAAAADgPgAAYD8AAIA+AAAwPwAAgD0AAAA/AABwPwAAoD4AAEA/AAAAPgAAED8AAIA/AADAPgAAUD+rqio+q6oqPquqKj6r" +
                "qio+q6oqPquqKj6rqio+q6oqPquqKj6rqio+q6oqPquqKj6rqio+q6oqPquqKj6rqio+q6oqPquqKj6rqio+q6oqPquqKj4AAAC/" +
                "zczMvpqZmb7NzEy+zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+AAAAP5qZGT8zMzM/zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOz" +
                "PwAAwD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAA" +
                "gD8AAIA/AACAPwAAgD8AAKA+AABAPwAAAD4AABA/AACAPwAAwD4AAFA/AABAPgAAID8AAAAAAADgPgAAYD8AAIA+AAAwPwAAgD0A" +
                "AAA/AABwPwAAoD4AAEA/AAAAPgAAED8AAIA+AACAPgAAgD4AAIA+AACAPgAAgD4AAIA+AACAPgAAgD4AAIA+AACAPgAAgD4AAIA+" +
                "AACAPgAAgD4AAIA+AACAPgAAgD4AAIA+AACAPgAAgD4AAAC/zczMvpqZmb7NzEy+zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+AAAA" +
                "P5qZGT8zMzM/zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOzPwAAwD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAA" +
                "gD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA9AAAAPwAAcD8AAKA+AABAPwAAAD4A" +
                "ABA/AACAPwAAwD4AAFA/AABAPgAAID8AAAAAAADgPgAAYD8AAIA+AAAwPwAAgD0AAAA/AABwPwAAoD6rqqo+q6qqPquqqj6rqqo+" +
                "q6qqPquqqj6rqqo+q6qqPquqqj6rqqo+q6qqPquqqj6rqqo+q6qqPquqqj6rqqo+q6qqPquqqj6rqqo+q6qqPquqqj4AAAC/zczM" +
                "vpqZmb7NzEy+zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+AAAAP5qZGT8zMzM/zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOzPwAA" +
                "wD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8A" +
                "AIA/AACAPwAAgD8AAGA/AACAPgAAMD8AAIA9AAAAPwAAcD8AAKA+AABAPwAAAD4AABA/AACAPwAAwD4AAFA/AABAPgAAID8AAAAA" +
                "AADgPgAAYD8AAIA+AAAwPwAAgD1VVdU+VVXVPlVV1T5VVdU+VVXVPlVV1T5VVdU+VVXVPlVV1T5VVdU+VVXVPlVV1T5VVdU+VVXV" +
                "PlVV1T5VVdU+VVXVPlVV1T5VVdU+VVXVPlVV1T4AAAC/zczMvpqZmb7NzEy+zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+AAAAP5qZ" +
                "GT8zMzM/zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOzPwAAwD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8A" +
                "AIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AACA/AAAAAAAA4D4AAGA/AACAPgAAMD8AAIA9" +
                "AAAAPwAAcD8AAKA+AABAPwAAAD4AABA/AACAPwAAwD4AAFA/AABAPgAAID8AAAAAAADgPgAAYD8AAAA/AAAAPwAAAD8AAAA/AAAA" +
                "PwAAAD8AAAA/AAAAPwAAAD8AAAA/AAAAPwAAAD8AAAA/AAAAPwAAAD8AAAA/AAAAPwAAAD8AAAA/AAAAPwAAAD8AAAC/zczMvpqZ" +
                "mb7NzEy+zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+AAAAP5qZGT8zMzM/zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOzPwAAwD8A" +
                "AIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/" +
                "AACAPwAAgD8AAMA+AABQPwAAQD4AACA/AAAAAAAA4D4AAGA/AACAPgAAMD8AAIA9AAAAPwAAcD8AAKA+AABAPwAAAD4AABA/AACA" +
                "PwAAwD4AAFA/AABAPgAAID9VVRU/VVUVP1VVFT9VVRU/VVUVP1VVFT9VVRU/VVUVP1VVFT9VVRU/VVUVP1VVFT9VVRU/VVUVP1VV" +
                "FT9VVRU/VVUVP1VVFT9VVRU/VVUVP1VVFT8AAAC/zczMvpqZmb7NzEy+zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+AAAAP5qZGT8z" +
                "MzM/zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOzPwAAwD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/" +
                "AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAAA+AAAQPwAAgD8AAMA+AABQPwAAQD4AACA/AAAA" +
                "AAAA4D4AAGA/AACAPgAAMD8AAIA9AAAAPwAAcD8AAKA+AABAPwAAAD4AABA/AACAPwAAwD6rqio/q6oqP6uqKj+rqio/q6oqP6uq" +
                "Kj+rqio/q6oqP6uqKj+rqio/q6oqP6uqKj+rqio/q6oqP6uqKj+rqio/q6oqP6uqKj+rqio/q6oqP6uqKj8AAAC/zczMvpqZmb7N" +
                "zEy+zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+AAAAP5qZGT8zMzM/zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOzPwAAwD8AAIA/" +
                "AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACA" +
                "PwAAgD8AAHA/AACgPgAAQD8AAAA+AAAQPwAAgD8AAMA+AABQPwAAQD4AACA/AAAAAAAA4D4AAGA/AACAPgAAMD8AAIA9AAAAPwAA" +
                "cD8AAKA+AABAPwAAAD4AAEA/AABAPwAAQD8AAEA/AABAPwAAQD8AAEA/AABAPwAAQD8AAEA/AABAPwAAQD8AAEA/AABAPwAAQD8A" +
                "AEA/AABAPwAAQD8AAEA/AABAPwAAQD8AAAC/zczMvpqZmb7NzEy+zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+AAAAP5qZGT8zMzM/" +
                "zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOzPwAAwD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACA" +
                "PwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AADA/AACAPQAAAD8AAHA/AACgPgAAQD8AAAA+AAAQPwAA" +
                "gD8AAMA+AABQPwAAQD4AACA/AAAAAAAA4D4AAGA/AACAPgAAMD8AAIA9AAAAPwAAcD9VVVU/VVVVP1VVVT9VVVU/VVVVP1VVVT9V" +
                "VVU/VVVVP1VVVT9VVVU/VVVVP1VVVT9VVVU/VVVVP1VVVT9VVVU/VVVVP1VVVT9VVVU/VVVVP1VVVT8AAAC/zczMvpqZmb7NzEy+" +
                "zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+AAAAP5qZGT8zMzM/zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOzPwAAwD8AAIA/AACA" +
                "PwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAA" +
                "gD8AAOA+AABgPwAAgD4AADA/AACAPQAAAD8AAHA/AACgPgAAQD8AAAA+AAAQPwAAgD8AAMA+AABQPwAAQD4AACA/AAAAAAAA4D4A" +
                "AGA/AACAPgAAMD+rqmo/q6pqP6uqaj+rqmo/q6pqP6uqaj+rqmo/q6pqP6uqaj+rqmo/q6pqP6uqaj+rqmo/q6pqP6uqaj+rqmo/" +
                "q6pqP6uqaj+rqmo/q6pqP6uqaj8AAAC/zczMvpqZmb7NzEy+zczMvQAAAADNzMw9zcxMPpqZmT7NzMw+AAAAP5qZGT8zMzM/zcxM" +
                "P2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOzPwAAwD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAA" +
                "gD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAEA+AAAgPwAAAAAAAOA+AABgPwAAgD4AADA/AACAPQAAAD8A" +
                "AHA/AACgPgAAQD8AAAA+AAAQPwAAgD8AAMA+AABQPwAAQD4AACA/AAAAAAAA4D4AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/" +
                "AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAIA/AACAPwAAgD8AAAC/zczMvpqZmb7NzEy+zczM" +
                "vQAAAADNzMw9zcxMPpqZmT7NzMw+AAAAP5qZGT8zMzM/zcxMP2ZmZj8AAIA/zcyMP5qZmT9mZqY/MzOzPwAAwD8="
    }
}

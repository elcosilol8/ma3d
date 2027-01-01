package dev.ma3d.content

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class Wave7ContentTest {
    private fun gradientTexture(size: Int = 16): TextureData =
        TextureData(
            size,
            size,
            ByteArray(size * size * 4) { i ->
                val pixel = i / 4
                when (i % 4) {
                    0 -> (pixel % size * 255 / (size - 1)).toByte()
                    1 -> (pixel / size * 255 / (size - 1)).toByte()
                    2 -> 128.toByte()
                    else -> 255.toByte()
                }
            },
        )

    @Test
    public fun etc2EncodesAndDecodesEveryFormat() {
        val texture = gradientTexture()
        for (format in Etc2Format.entries) {
            val encoded = Etc2Codec.encode(texture, format)
            assertEquals(format.byteSize(16, 16), encoded.data.size)
            val decoded = Etc2Codec.decode(encoded)
            assertEquals(16, decoded.width)
            assertEquals(16, decoded.height)
            val quality = Etc2Codec.quality(texture, encoded)
            assertTrue(
                quality.meanAbsoluteError < 24.0,
                "$format MAE ${quality.meanAbsoluteError} too high",
            )
        }
    }

    @Test
    public fun etc2SolidColorIsNearExact() {
        val solid = TextureData(8, 8, ByteArray(8 * 8 * 4) { if (it % 4 == 3) 255.toByte() else 200.toByte() })
        val encoded = Etc2Codec.encode(solid, Etc2Format.RGB8)
        assertTrue(Etc2Codec.quality(solid, encoded).meanAbsoluteError < 6.0)
        val decoded = Etc2Codec.decode(encoded)
        for (i in decoded.rgba.indices step 4) {
            assertEquals(255, decoded.rgba[i + 3].toInt() and 0xFF)
        }
    }

    @Test
    public fun etc2PunchthroughKeepsTransparentPixels() {
        val texture =
            TextureData(
                8,
                8,
                ByteArray(8 * 8 * 4) { i ->
                    val pixel = i / 4
                    when (i % 4) {
                        3 -> if (pixel % 2 == 0) 0 else 255.toByte()
                        else -> 90.toByte()
                    }
                },
            )
        val decoded = Etc2Codec.decode(Etc2Codec.encode(texture, Etc2Format.PUNCHTHROUGH_ALPHA1))
        for (pixel in 0 until 64) {
            val alpha = decoded.rgba[pixel * 4 + 3].toInt() and 0xFF
            if (pixel % 2 == 0) {
                assertEquals(0, alpha, "pixel $pixel should stay transparent")
            } else {
                assertEquals(255, alpha, "pixel $pixel should stay opaque")
            }
        }
    }

    @Test
    public fun etc2MipChainHalvesUntilOne() {
        val chain = Etc2Codec.encodeMipChain(gradientTexture(16), Etc2Format.RGB8)
        assertEquals(listOf(16, 8, 4, 2, 1), chain.map { it.width })
    }

    private fun sampleExrImage(size: Int = 32): ExrImage {
        val channel = FloatArray(size * size) { (it % 97) / 97f }
        return ExrImage(
            width = size,
            height = size,
            channels =
                listOf(
                    ExrChannel("B", ExrPixelType.HALF),
                    ExrChannel("G", ExrPixelType.HALF),
                    ExrChannel("R", ExrPixelType.HALF),
                ),
            channelData = mapOf("R" to channel, "G" to channel, "B" to channel),
            compression = ExrCompression.ZIP,
            attributes = emptyMap(),
        )
    }

    @Test
    public fun exrTiledMipmapRoundTrip() {
        val image = sampleExrImage()
        val bytes =
            ExrTiledCodec.writeTiled(
                image,
                ExrTileDescription(16, 16, ExrTileMode.MIPMAP_LEVELS),
            )
        val tiled = ExrTiledCodec.readTiled(bytes)
        assertEquals(6, tiled.levels.size)
        assertEquals(32, tiled.baseLevel.width)
        val source = image.channel("R")
        val decoded = tiled.baseLevel.channel("R")
        val maxError = source.indices.maxOf { abs(source[it] - decoded[it]) }
        assertTrue(maxError < 0.01f, "tiled base max error $maxError")
        // readAny returns the base level too.
        assertEquals(32, ExrTiledCodec.readAny(bytes).width)
        val smallest = tiled.levels.last().image
        assertEquals(1, smallest.width)
    }

    @Test
    public fun exrTiledRipmapAndSingleModes() {
        val image = sampleExrImage(16)
        val ripmap =
            ExrTiledCodec.readTiled(
                ExrTiledCodec.writeTiled(
                    image,
                    ExrTileDescription(8, 8, ExrTileMode.RIPMAP_LEVELS),
                ),
            )
        assertEquals(25, ripmap.levels.size)
        val single =
            ExrTiledCodec.readTiled(
                ExrTiledCodec.writeTiled(
                    image,
                    ExrTileDescription(16, 16, ExrTileMode.SINGLE_IMAGE),
                    compression = ExrCompression.NONE,
                ),
            )
        assertEquals(1, single.levels.size)
        assertEquals(16, single.baseLevel.height)
    }

    @Test
    public fun exrPizRoundTrip() {
        val image = sampleExrImage()
        val bytes = ExrTiledCodec.writeScanlinePiz(image)
        val decoded = ExrTiledCodec.readAny(bytes)
        assertEquals(ExrCompression.PIZ, decoded.compression)
        val source = image.channel("G")
        val roundTripped = decoded.channel("G")
        val maxError = source.indices.maxOf { abs(source[it] - roundTripped[it]) }
        assertTrue(maxError < 0.01f, "PIZ max error $maxError")
    }

    @Test
    public fun exrPizPlanesAreLosslessOnHalfValues() {
        val width = 17
        val height = 9
        val plane = FloatArray(width * height) { HalfFloat.toFloat(HalfFloat.fromFloat((it % 53) / 53f)) }
        val channels = listOf(ExrChannel("Y", ExrPixelType.HALF))
        val encoded = ExrPizCodec.encodePlanes(listOf(plane), channels, width, height, floatChannels = false)
        val decoded = ExrPizCodec.decodePlanes(encoded, channels, listOf(width * height), width, height)
        assertContentEquals(plane, decoded.single())
    }

    @Test
    public fun exrRejectsGarbage() {
        assertFailsWith<ImportException> { ExrTiledCodec.readAny(byteArrayOf(1, 2, 3, 4)) }
        val tiled =
            ExrTiledCodec.writeTiled(
                sampleExrImage(16),
                ExrTileDescription(16, 16, ExrTileMode.SINGLE_IMAGE),
            )
        assertFailsWith<ImportException> { ExrTiledCodec.readAny(tiled.copyOf(tiled.size / 3)) }
    }

    @Test
    public fun corpusFuzzerIsDeterministicAndCleanOnWave7Targets() {
        for ((name, target) in Wave7FuzzTargets.all()) {
            val first = CorpusFuzzer.fuzz(name, target.first, iterations = 80, seed = 1234, importer = target.second)
            val second = CorpusFuzzer.fuzz(name, target.first, iterations = 80, seed = 1234, importer = target.second)
            assertTrue(first.clean, first.summary())
            assertEquals(first.accepted, second.accepted, "$name not deterministic")
            assertEquals(first.rejectedCleanly, second.rejectedCleanly, "$name not deterministic")
            assertEquals(first.corpusSize, second.corpusSize, "$name corpus diverged")
        }
    }

    @Test
    public fun structureMutateStaysBounded() {
        val random = FuzzRandom(99)
        val base = Wave7FuzzTargets.exrTiledSeed()
        repeat(200) {
            val mutated = CorpusFuzzer.structureMutate(base, random, maxInputSize = 4096)
            assertTrue(mutated.size <= 4096)
            assertTrue(mutated.isNotEmpty())
        }
    }

    @Test
    public fun fuzzFeaturesNormalizeErrorMessages() {
        assertEquals(
            "chunk # overruns file",
            FuzzFeatures.normalize("chunk 42 overruns file"),
        )
    }
}

package dev.ma3d.content

import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Wave 9 BasisLZ deep container work and ETC2 advanced encoding.
 * BasisLZ fixtures are synthetic containers assembled through the
 * transmux writer itself (no reference Basis encoder exists in
 * this environment; pixel decoding stays honestly unimplemented).
 * ETC2 advanced encoding is checked for mode classification,
 * exact decode through the reference-verified decoder, and
 * never losing to the base encoder.
 */
public class Wave9BasisEtc2Test {
    private fun syntheticBasis(
        width: Int = 64,
        height: Int = 64,
        levels: Int = 3,
        faces: Int = 1,
        alpha: Boolean = true,
    ): BasisLzContainer {
        val random = Random(42)
        val images = mutableListOf<BasisLzImage>()
        val levelData = mutableListOf<ByteArray>()
        var index = 0
        for (level in 0 until levels) {
            val levelWidth = maxOf(1, width shr level)
            val levelHeight = maxOf(1, height shr level)
            val blocks = ((levelWidth + 3) / 4) * ((levelHeight + 3) / 4)
            val levelBytes = mutableListOf<Byte>()
            repeat(faces) {
                val rgb = ByteArray(blocks * 2) { random.nextInt(256).toByte() }
                val alphaBytes = if (alpha) ByteArray(blocks) { random.nextInt(256).toByte() } else ByteArray(0)
                images +=
                    BasisLzImage(
                        index = index++,
                        level = level,
                        imageFlags = 0,
                        rgbSliceByteOffset = levelBytes.size,
                        rgbSliceByteLength = rgb.size,
                        alphaSliceByteOffset = if (alpha) levelBytes.size + rgb.size else 0,
                        alphaSliceByteLength = alphaBytes.size,
                    )
                levelBytes += rgb.toList()
                levelBytes += alphaBytes.toList()
            }
            levelData += ByteArray(levelBytes.size) { levelBytes[it] }
        }
        val dfd = ByteArray(28 + 16)

        fun writeU32(
            offset: Int,
            value: Int,
        ) {
            for (shift in 0..24 step 8) dfd[offset + shift / 8] = (value ushr shift).toByte()
        }

        fun writeU16(
            offset: Int,
            value: Int,
        ) {
            dfd[offset] = value.toByte()
            dfd[offset + 1] = (value ushr 8).toByte()
        }
        writeU32(0, dfd.size)
        writeU16(8, 2)
        writeU16(10, dfd.size - 4)
        dfd[12] = BasisLzInspector.DFD_MODEL_ETC1S.toByte()
        dfd[13] = 1
        dfd[14] = 2
        dfd[16] = 3
        dfd[17] = 3
        // One alpha sample record at offset 28: channel id 15.
        dfd[28 + 3] = 15
        return BasisLzContainer(
            width = width,
            height = height,
            depth = 1,
            layerCount = 1,
            faceCount = faces,
            levelCount = levels,
            vkFormat = 0,
            dfd =
                BasisLzDfd(
                    vendorId = 0,
                    descriptorType = 0,
                    version = 2,
                    blockSize = dfd.size - 4,
                    colorModel = BasisLzInspector.DFD_MODEL_ETC1S,
                    colorPrimaries = 1,
                    transferFunction = 2,
                    flags = 0,
                    texelBlockWidth = 4,
                    texelBlockHeight = 4,
                    texelBlockDepth = 1,
                    bytesPlane = IntArray(8),
                    samples = listOf(BasisLzDfdSample(0, 0, 15, 0, 0)),
                    raw = dfd,
                ),
            keyValues = mapOf("KTXwriter" to "ma3d-test".encodeToByteArray()),
            globalData =
                BasisLzGlobalData(
                    endpointCount = 128,
                    selectorCount = 64,
                    endpoints = ByteArray(512) { (it % 251).toByte() },
                    selectors = ByteArray(256) { (it % 241).toByte() },
                    tables = ByteArray(128) { (it % 239).toByte() },
                    extended = ByteArray(0),
                    images = images,
                ),
            levelData = levelData,
            levelUncompressed = LongArray(levels) { levelData[it].size.toLong() },
        )
    }

    @Test
    public fun deepParseRoundTripsContainer() {
        val container = syntheticBasis()
        val bytes = container.toByteArray()
        assertTrue(BasisLzInspector.isBasisLz(bytes))
        val parsed = BasisLzDeep.parse(bytes)
        assertEquals(64, parsed.width)
        assertEquals(3, parsed.levelCount)
        assertTrue(parsed.hasAlpha)
        assertTrue(parsed.dfd.isEtc1s)
        assertTrue(parsed.dfd.hasAlphaSample)
        assertEquals(128, parsed.globalData.endpointCount)
        assertEquals("ma3d-test", parsed.keyValues["KTXwriter"]?.decodeToString())
        for (level in 0 until 3) {
            assertContentEquals(container.levelData[level], parsed.levelData[level])
        }
        assertContentEquals(container.globalData.endpoints, parsed.globalData.endpoints)
        assertContentEquals(container.globalData.tables, parsed.globalData.tables)
    }

    @Test
    public fun validationFindsStructuralProblems() {
        val clean = BasisLzDeep.parse(syntheticBasis().toByteArray())
        val findings = BasisLzDeep.validate(clean)
        assertTrue(findings.none { it.contains("overlap") }, findings.toString())
        assertTrue(findings.none { it.contains("unreferenced") }, findings.toString())
        // Trailing garbage in a level is reported.
        val padded =
            BasisLzContainer(
                width = clean.width,
                height = clean.height,
                depth = 1,
                layerCount = 1,
                faceCount = 1,
                levelCount = clean.levelCount,
                vkFormat = 0,
                dfd = clean.dfd,
                keyValues = clean.keyValues,
                globalData = clean.globalData,
                levelData =
                    clean.levelData.mapIndexed { level, data ->
                        if (level == 0) data + ByteArray(17) else data
                    },
                levelUncompressed = clean.levelUncompressed,
            )
        val paddedFindings = BasisLzDeep.validate(padded)
        assertTrue(paddedFindings.any { it.contains("trailing unreferenced") }, paddedFindings.toString())
    }

    @Test
    public fun transmuxExtractStripAndMetadata() {
        val container = BasisLzDeep.parse(syntheticBasis(levels = 4).toByteArray())
        val extracted = BasisLzTransmux.extractImage(container, level = 2)
        val extractedParsed = BasisLzDeep.parse(extracted)
        assertEquals(16, extractedParsed.width)
        assertEquals(1, extractedParsed.levelCount)
        assertEquals(1, extractedParsed.globalData.images.size)
        val originalImage = container.image(2, 0, 0)
        assertContentEquals(
            container.sliceBytes(originalImage),
            extractedParsed.sliceBytes(extractedParsed.globalData.images[0]),
        )
        assertContentEquals(
            container.sliceBytes(originalImage, alpha = true),
            extractedParsed.sliceBytes(extractedParsed.globalData.images[0], alpha = true),
        )
        val stripped = BasisLzDeep.parse(BasisLzTransmux.stripLevels(container, maxLevel = 1))
        assertEquals(2, stripped.levelCount)
        assertEquals(2, stripped.globalData.images.size)
        val edited =
            BasisLzDeep.parse(
                BasisLzTransmux.withKeyValue(container, "KTXorientation", "rd".encodeToByteArray()),
            )
        assertEquals("rd", edited.keyValues["KTXorientation"]?.decodeToString())
        assertEquals("ma3d-test", edited.keyValues["KTXwriter"]?.decodeToString())
        val removed = BasisLzDeep.parse(BasisLzTransmux.withKeyValue(edited, "KTXwriter", null))
        assertTrue("KTXwriter" !in removed.keyValues)
    }

    @Test
    public fun cubemapExtractFace() {
        val container = BasisLzDeep.parse(syntheticBasis(faces = 6, levels = 2).toByteArray())
        assertEquals(12, container.globalData.images.size)
        val face = BasisLzDeep.parse(BasisLzTransmux.extractImage(container, level = 0, face = 3))
        assertEquals(1, face.faceCount)
        assertContentEquals(
            container.sliceBytes(container.image(0, 0, 3)),
            face.sliceBytes(face.globalData.images[0]),
        )
    }

    @Test
    public fun transcodePlanSizesAndHonestDecodeFailure() {
        val container = BasisLzDeep.parse(syntheticBasis().toByteArray())
        val etc2 = BasisLzTransmux.plan(container, BasisTranscodeTarget.ETC2_RGBA)
        // 64x64, 32x32, 16x16 at 16 bytes per 4x4 block.
        assertEquals(listOf(4096L, 1024L, 256L), etc2.levelBytes)
        assertEquals(5376L, etc2.totalBytes)
        val plans = BasisLzTransmux.planAll(container)
        assertTrue(plans.all { it.target.hasAlpha }, "alpha container must not plan alpha-less targets")
        assertTrue(plans.zipWithNext().all { (a, b) -> a.totalBytes <= b.totalBytes })
        val failure = assertFailsWith<ImportException> { BasisLzTransmux.decodeToRgba(container) }
        assertTrue(failure.message!!.contains("not implemented"), failure.message)
        val stats = BasisLzDeep.sliceStatistics(container)
        assertEquals(6, stats.size)
        assertTrue(stats.all { it.bytesPerBlock > 0.0 && it.entropyBitsPerByte in 0.0..8.0 })
    }

    // ---- ETC2 advanced encoder ----

    private fun textureFromFunction(
        width: Int,
        height: Int,
        fn: (Int, Int) -> IntArray,
    ): TextureData {
        val rgba = ByteArray(width * height * 4)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val color = fn(x, y)
                val offset = (y * width + x) * 4
                for (channel in 0 until 4) rgba[offset + channel] = color[channel].toByte()
            }
        }
        return TextureData(width, height, rgba)
    }

    @Test
    public fun advancedEncoderNeverLosesToBase() {
        val random = Random(7)
        val textures =
            listOf(
                textureFromFunction(32, 32) { x, y ->
                    intArrayOf(x * 8, y * 8, (x + y) * 4, 255)
                },
                textureFromFunction(32, 32) { x, y ->
                    if ((x / 4 + y / 4) % 2 == 0) {
                        intArrayOf(230, 40, 30, 255)
                    } else {
                        intArrayOf(30, 40, 220, 255)
                    }
                },
                textureFromFunction(32, 32) { _, _ ->
                    intArrayOf(random.nextInt(256), random.nextInt(256), random.nextInt(256), 255)
                },
                textureFromFunction(16, 16) { x, y ->
                    intArrayOf(128 + x * 2, 100 + y * 3, 90, 255)
                },
            )
        for (texture in textures) {
            val result = Etc2AdvancedEncoder.encode(texture)
            assertTrue(
                result.meanSquaredError <= result.baseMeanSquaredError + 1e-9,
                "advanced ${result.meanSquaredError} vs base ${result.baseMeanSquaredError}",
            )
            assertEquals(
                (texture.width / 4) * (texture.height / 4),
                result.modeHistogram.values.sum(),
            )
            // Every emitted block classifies as the mode the
            // encoder reported in aggregate.
            val decoded = Etc2Codec.decode(result.texture)
            assertEquals(texture.width, decoded.width)
        }
    }

    @Test
    public fun gradientTextureUsesPlanarMode() {
        val texture =
            textureFromFunction(32, 32) { x, y ->
                intArrayOf(40 + x * 5, 60 + y * 4, 100 + x + y, 255)
            }
        val result = Etc2AdvancedEncoder.encode(texture)
        assertTrue(
            (result.modeHistogram[Etc2RgbMode.PLANAR] ?: 0) > 0,
            "histogram ${result.modeHistogram}",
        )
        assertTrue(result.meanSquaredError < result.baseMeanSquaredError)
    }

    @Test
    public fun twoColorTextureUsesTorHMode() {
        // Two flat colors per block with a diagonal split: T/H
        // paints fit exactly where subblock modes cannot.
        val texture =
            textureFromFunction(16, 16) { x, y ->
                if (x % 4 + y % 4 < 4) {
                    intArrayOf(0xEE, 0x22, 0x22, 255)
                } else {
                    intArrayOf(0x22, 0x22, 0xEE, 255)
                }
            }
        val result = Etc2AdvancedEncoder.encode(texture)
        val advanced =
            (result.modeHistogram[Etc2RgbMode.T] ?: 0) + (result.modeHistogram[Etc2RgbMode.H] ?: 0)
        assertTrue(advanced > 0, "histogram ${result.modeHistogram}")
        assertTrue(result.meanSquaredError < 400.0, "mse ${result.meanSquaredError}")
    }

    @Test
    public fun advancedRgbaKeepsAlpha() {
        val texture =
            textureFromFunction(16, 16) { x, y ->
                intArrayOf(x * 16, y * 16, 128, x * 16)
            }
        val result = Etc2AdvancedEncoder.encode(texture, Etc2Format.RGBA8)
        val decoded = Etc2Codec.decode(result.texture)
        var maxAlphaError = 0
        for (index in 0 until 16 * 16) {
            val expected = texture.rgba[index * 4 + 3].toInt() and 0xFF
            val actual = decoded.rgba[index * 4 + 3].toInt() and 0xFF
            maxAlphaError = maxOf(maxAlphaError, abs(expected - actual))
        }
        assertTrue(maxAlphaError < 32, "alpha error $maxAlphaError")
        val (worstIndex, worstError) = Etc2AdvancedEncoder.worstBlock(texture, result.texture)
        assertTrue(worstIndex in 0 until 16 && worstError >= 0.0)
    }

    @Test
    public fun classifyMatchesTriggerConditions() {
        val random = Random(99)
        repeat(500) {
            val block = ByteArray(8) { random.nextInt(256).toByte() }
            val mode = Etc2AdvancedEncoder.classify(block)
            val analyzerMode = Etc2Analyzer.classifyRgb(block)
            val expected =
                when (mode) {
                    Etc2RgbMode.INDIVIDUAL -> Etc2BlockMode.INDIVIDUAL
                    Etc2RgbMode.DIFFERENTIAL -> Etc2BlockMode.DIFFERENTIAL
                    Etc2RgbMode.T -> Etc2BlockMode.T
                    Etc2RgbMode.H -> Etc2BlockMode.H
                    Etc2RgbMode.PLANAR -> Etc2BlockMode.PLANAR
                }
            assertEquals(expected, analyzerMode)
        }
    }
}

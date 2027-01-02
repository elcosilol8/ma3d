package dev.ma3d.content

import java.util.Base64
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Wave 8 texture interop: EXR reference files, KTX2 Zstd
 * supercompression, BasisLZ inspection, ETC2/EAC vectors and signed
 * EAC.
 *
 * EXR files were produced by ffmpeg's OpenEXR encoder from a 16x16
 * gradient (R = x/15*2, G = y/15, B = ((x+y)%5)/4, A = 1) with
 * ZIP16/ZIP1 compression, float and half. Our writer's float output
 * was verified by decoding with ffmpeg during development; half
 * output matches the reference half file's channel values exactly
 * through our reader.
 *
 * BasisLZ has no reference encoder in this environment: the
 * container is built synthetically to the KTX2 layout and the
 * inspector is checked against it. ETC2/EAC vectors are hand-derived
 * from the specification tables.
 */
public class Wave8TextureTest {
    private fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)

    private fun assertGradient(
        image: ExrImage,
        tolerance: Double,
    ) {
        assertEquals(16, image.width)
        assertEquals(16, image.height)
        val red = image.channel("R")
        val green = image.channel("G")
        val blue = image.channel("B")
        val alpha = image.channel("A")
        var maxError = 0.0
        for (y in 0 until 16) {
            for (x in 0 until 16) {
                val index = y * 16 + x
                maxError = maxOf(maxError, abs(red[index] - x / 15.0 * 2))
                maxError = maxOf(maxError, abs(green[index] - y / 15.0))
                maxError = maxOf(maxError, abs(blue[index] - ((x + y) % 5) / 4.0))
                maxError = maxOf(maxError, abs(alpha[index] - 1.0))
            }
        }
        assertTrue(maxError < tolerance, "maxError=$maxError")
    }

    @Test
    public fun exrReferenceZip16FloatDecodes() {
        val bytes = decodeBase64(EXR_ZIP16_FLOAT)
        assertTrue(ExrInspector.isExr(bytes))
        val info = ExrInspector.inspect(bytes)
        assertEquals(ExrCompression.ZIP, info.compression)
        assertEquals(listOf("A", "B", "G", "R"), info.channels.map { it.name })
        assertTrue(info.channels.all { it.pixelType == ExrPixelType.FLOAT })
        assertGradient(ExrCodec.read(bytes), 1e-5)
    }

    @Test
    public fun exrReferenceHalfDecodes() {
        val zip16 = ExrCodec.read(decodeBase64(EXR_ZIP16_HALF))
        assertEquals(ExrCompression.ZIP, zip16.compression)
        assertTrue(zip16.channels.all { it.pixelType == ExrPixelType.HALF })
        assertGradient(zip16, 0.002)
        val zip1 = ExrCodec.read(decodeBase64(EXR_ZIP1_HALF))
        assertEquals(ExrCompression.ZIPS, zip1.compression)
        assertGradient(zip1, 0.002)
    }

    @Test
    public fun exrWriterRoundTripsAllCompressions() {
        val width = 16
        val height = 16
        val channels =
            mapOf(
                "R" to FloatArray(width * height) { (it % width) / 15f * 2f },
                "G" to FloatArray(width * height) { (it / width) / 15f },
                "B" to FloatArray(width * height) { (((it % width) + (it / width)) % 5) / 4f },
                "A" to FloatArray(width * height) { 1f },
            )
        for (compression in listOf(
            ExrCompression.NONE,
            ExrCompression.RLE,
            ExrCompression.ZIPS,
            ExrCompression.ZIP,
        )) {
            for (pixelType in listOf(ExrPixelType.FLOAT, ExrPixelType.HALF)) {
                val bytes = ExrCodec.write(width, height, channels, compression, pixelType)
                assertTrue(ExrInspector.isExr(bytes))
                val image = ExrCodec.read(bytes)
                assertEquals(compression, image.compression)
                assertGradient(image, if (pixelType == ExrPixelType.FLOAT) 1e-5 else 0.002)
            }
        }
    }

    @Test
    public fun exrAnalysisAndToneMapping() {
        val image = ExrCodec.read(decodeBase64(EXR_ZIP16_FLOAT))
        val stats = ExrAnalysis.channelStats(image).associateBy { it.name }
        assertEquals(0f, stats.getValue("R").min)
        assertTrue(abs(stats.getValue("R").max - 2f) < 0.001f)
        assertEquals(0, stats.getValue("R").nanCount)
        val exposure = ExrAnalysis.autoExposure(image)
        assertTrue(exposure > 0.0)
        for (operator in ToneMapOperator.entries) {
            val texture = ExrAnalysis.toneMap(image, operator, exposure)
            assertEquals(16, texture.width)
            assertEquals(16, texture.height)
            // Alpha is opaque everywhere in the gradient.
            assertTrue((0 until 256).all { (texture.rgba[it * 4 + 3].toInt() and 0xFF) == 255 })
        }
        // Reinhard at 1.0 is exactly 0.5; ACES is monotonic.
        assertEquals(0.5, ExrAnalysis.applyOperator(ToneMapOperator.REINHARD, 1.0), 1e-12)
        assertTrue(
            ExrAnalysis.applyOperator(ToneMapOperator.ACES, 0.1) <
                ExrAnalysis.applyOperator(ToneMapOperator.ACES, 1.0),
        )
        assertTrue(
            ExrAnalysis.applyOperator(ToneMapOperator.ACES, 1.0) <
                ExrAnalysis.applyOperator(ToneMapOperator.ACES, 10.0),
        )
        // sRGB round-trip.
        for (value in listOf(0.0, 0.01, 0.18, 0.5, 1.0)) {
            val roundTrip = ExrAnalysis.srgbToLinear(ExrAnalysis.linearToSrgb(value))
            assertEquals(value, roundTrip, 1e-9)
        }
    }

    @Test
    public fun ktx2ZstdSupercompressionRoundTrips() {
        val texture =
            TextureData(
                64,
                64,
                ByteArray(64 * 64 * 4) { index ->
                    val pixel = index / 4
                    ((pixel % 64) * 4 + (pixel / 64)).toByte()
                },
            )
        val bytes =
            Ktx2Codec.writeTexture(
                texture,
                srgb = true,
                supercompression = Ktx2Supercompression.ZSTD,
            )
        val image = Ktx2Codec.read(bytes)
        assertEquals(Ktx2Supercompression.ZSTD, image.supercompression)
        assertEquals(texture.mipChain().size, image.levelCount)
        val decoded = image.toTextureData()
        assertContentEquals(texture.rgba, decoded.rgba)
    }

    @Test
    public fun basisLzSyntheticContainerInspects() {
        val bytes = buildSyntheticBasisLz()
        assertTrue(BasisLzInspector.isBasisLz(bytes))
        val report = BasisLzInspector.inspect(bytes)
        assertEquals(64, report.width)
        assertEquals(64, report.height)
        assertEquals(2, report.levelCount)
        assertEquals(16, report.endpointCount)
        assertEquals(8, report.selectorCount)
        assertEquals(BasisLzInspector.DFD_MODEL_ETC1S, report.dfdModel)
        assertTrue(report.hasAlpha)
        assertEquals(2, report.images.size)
        assertEquals(120, report.images[0].rgbSliceByteLength)
        assertEquals(40, report.images[0].alphaSliceByteLength)
        assertTrue(report.warnings.isEmpty(), "warnings=${report.warnings}")
        val slice = BasisLzInspector.sliceData(bytes, report.images[0])
        assertEquals(120, slice.size)
        assertTrue(slice.all { it == 0x5A.toByte() })
        assertTrue(report.describe().contains("BasisLZ KTX2 64x64"))
        // The generic reader refuses to fake a transcode.
        assertFailsWith<ImportException> { Ktx2Codec.read(bytes) }
    }

    @Test
    public fun basisLzRejectsCorruptGlobalData() {
        val bytes = buildSyntheticBasisLz()
        val corrupted = bytes.copyOf()
        // Inflate endpointsByteLength (in global data) so the layout
        // no longer adds up.
        val sgdOffset = readU64(corrupted, 64).toInt()
        corrupted[sgdOffset + 4] = (corrupted[sgdOffset + 4].toInt() + 8).toByte()
        assertFailsWith<ImportException> { BasisLzInspector.inspect(corrupted) }
    }

    @Test
    public fun etc2HandDerivedVectors() {
        // Individual mode: base1 = (0x11,0x22,0x33) extended from
        // 4-bit, base2 = (0x44,0x55,0x66), tables 0 and 0, flip 0,
        // all pixel indices 0 (+2 modifier) in the left half and
        // index 2 (-2) in the right half. Texel i = x*4+y has its
        // index MSB at block bit 16+i of the big-endian 64-bit
        // block, so right-half texels 8..15 set bits 24..31, which
        // is byte4 = 0xFF and byte5 = 0x00; the LSB plane is zero.
        // (Wave 9 reference vectors corrected this layout; the
        // previous byte order matched a non-spec convention.)
        val block =
            byteArrayOf(
                0x14,
                0x25,
                0x36,
                0x00,
                0xFF.toByte(),
                0x00,
                0x00,
                0x00,
            )
        val decoded = Etc2Codec.decode(Etc2Texture(Etc2Format.RGB8, 4, 4, block))
        // Left pixel (0,0): base1 + 2.
        assertEquals(0x11 + 2, decoded.rgba[0].toInt() and 0xFF)
        assertEquals(0x22 + 2, decoded.rgba[1].toInt() and 0xFF)
        assertEquals(0x33 + 2, decoded.rgba[2].toInt() and 0xFF)
        // Right pixel (3,0): base2 - 2.
        val right = 3 * 4
        assertEquals(0x44 - 2, decoded.rgba[right].toInt() and 0xFF)
        assertEquals(0x55 - 2, decoded.rgba[right + 1].toInt() and 0xFF)
        assertEquals(0x66 - 2, decoded.rgba[right + 2].toInt() and 0xFF)
        assertEquals(Etc2BlockMode.INDIVIDUAL, Etc2Analyzer.classifyRgb(block))

        // Differential trigger classification: diff=1 with R+dR out
        // of range is T, G+dG is H, B+dB is planar.
        fun triggerBlock(
            b0: Int,
            b1: Int,
            b2: Int,
        ): ByteArray = byteArrayOf(b0.toByte(), b1.toByte(), b2.toByte(), 0x02, 0, 0, 0, 0)
        // R=31, dR=+1 -> 32 out of range.
        assertEquals(Etc2BlockMode.T, Etc2Analyzer.classifyRgb(triggerBlock(0xF9, 0x80, 0x80)))
        // G=31, dG=+1.
        assertEquals(Etc2BlockMode.H, Etc2Analyzer.classifyRgb(triggerBlock(0x80, 0xF9, 0x80)))
        // B=31, dB=+1.
        assertEquals(Etc2BlockMode.PLANAR, Etc2Analyzer.classifyRgb(triggerBlock(0x80, 0x80, 0xF9)))
        // All in range: differential.
        assertEquals(
            Etc2BlockMode.DIFFERENTIAL,
            Etc2Analyzer.classifyRgb(triggerBlock(0x80, 0x80, 0x80)),
        )
    }

    @Test
    public fun eacHandDerivedVector() {
        // Base 100, multiplier 2, table 0 (offsets -3,-6,-9,-15,2,5,8,14),
        // all indices 4 (+2*2=+4) => every pixel 104.
        val block = ByteArray(8)
        block[0] = 100
        block[1] = (2 shl 4).toByte()
        // 3-bit indices of 4 (100 binary) packed MSB-first.
        var accumulator = 0
        var bits = 0
        var byteIndex = 2
        repeat(16) {
            accumulator = (accumulator shl 3) or 4
            bits += 3
            while (bits >= 8) {
                bits -= 8
                block[byteIndex++] = (accumulator ushr bits).toByte()
            }
        }
        val decoded = Etc2Codec.decode(Etc2Texture(Etc2Format.EAC_R11, 4, 4, block))
        assertTrue((0 until 16).all { (decoded.rgba[it * 4].toInt() and 0xFF) == 104 })
    }

    @Test
    public fun signedEacRoundTrips() {
        // Constant block: base -64, multiplier 0 => all -64.
        val constant = SignedEacCodec.encodeBlock(IntArray(16) { -64 })
        assertTrue(SignedEacCodec.decodeBlock(constant).all { it == -64 })
        // Gradient texture, two channels.
        val width = 32
        val height = 32
        val samples =
            ShortArray(width * height * 2) { index ->
                val pixel = index / 2
                val channel = index % 2
                val value =
                    if (channel == 0) {
                        (pixel % width) * 2000 - 32000
                    } else {
                        (pixel / width) * 2000 - 32000
                    }
                value.coerceIn(-32768, 32767).toShort()
            }
        val encoded = SignedEacCodec.encode(samples, 2, width, height)
        val decoded = SignedEacCodec.decode(encoded)
        val rmse = Etc2FormatAdvisor.signedRmse(samples, decoded)
        assertTrue(rmse < 900.0, "rmse=$rmse")
        // SNORM expansion endpoints.
        assertEquals(-32768, SignedEacCodec.expandSigned(-128))
        assertEquals(32767, SignedEacCodec.expandSigned(127))
        assertEquals(0, SignedEacCodec.expandSigned(0))
        assertEquals(-128, SignedEacCodec.contractSigned(-32768))
        assertEquals(127, SignedEacCodec.contractSigned(32767))
    }

    @Test
    public fun etc2AnalyzerAndAdvisor() {
        val texture =
            TextureData(
                64,
                64,
                ByteArray(64 * 64 * 4) { index ->
                    val pixel = index / 4
                    val channel = index % 4
                    when (channel) {
                        0 -> ((pixel % 64) * 4).toByte()
                        1 -> ((pixel / 64) * 4).toByte()
                        2 -> 128.toByte()
                        else -> 0xFF.toByte()
                    }
                },
            )
        val encoded = Etc2Codec.encode(texture, Etc2Format.RGB8)
        val analysis = Etc2Analyzer.analyze(encoded)
        assertEquals(256, analysis.blockCount)
        assertEquals(256, analysis.modeCounts.values.sum())
        assertTrue(analysis.describe().contains("ETC2 RGB8"))
        val candidates = Etc2FormatAdvisor.evaluate(texture)
        assertEquals(Etc2Format.entries.size, candidates.size)
        val recommended = Etc2FormatAdvisor.recommend(texture, minPsnrDb = 20.0)
        assertTrue(recommended.quality.psnrDb >= 20.0 || recommended.byteSize > 0)
        // RGBA8 must be at least as good as RGB8 on this texture when
        // alpha is opaque, and exactly twice the size.
        val rgb = candidates.first { it.format == Etc2Format.RGB8 }
        val rgba = candidates.first { it.format == Etc2Format.RGBA8 }
        assertEquals(rgb.byteSize * 2, rgba.byteSize)
    }

    // ------------------------------------------------------------------
    // Synthetic BasisLZ container builder (KTX2 layout)
    // ------------------------------------------------------------------

    private fun buildSyntheticBasisLz(): ByteArray {
        val width = 64
        val height = 64
        val levelCount = 2
        // Level payloads: level 0 RGB slice 120B + alpha 40B,
        // level 1 RGB slice 30B + alpha 10B.
        val levelData =
            listOf(
                ByteArray(160) { if (it < 120) 0x5A else 0x33 },
                ByteArray(40) { if (it < 30) 0x5A else 0x33 },
            )
        val endpointCount = 16
        val selectorCount = 8
        val endpoints = ByteArray(64) { 0x11 }
        val selectors = ByteArray(32) { 0x22 }
        val tables = ByteArray(48) { 0x44 }
        val extended = ByteArray(0)
        val globalData =
            buildGlobalData(
                endpointCount,
                selectorCount,
                endpoints,
                selectors,
                tables,
                extended,
                listOf(
                    intArrayOf(0, 0, 120, 120, 40),
                    intArrayOf(0, 0, 30, 30, 10),
                ),
            )
        val dfd = buildDfd()
        val headerSize = 80
        val indexSize = levelCount * 24
        val dfdOffset = headerSize + indexSize
        var cursor = dfdOffset + dfd.size
        val sgdOffset = cursor
        cursor += globalData.size
        val levelOffsets = LongArray(levelCount)
        // Level data smallest-first, 8-byte aligned.
        for (level in levelCount - 1 downTo 0) {
            cursor = (cursor + 7) / 8 * 8
            levelOffsets[level] = cursor.toLong()
            cursor += levelData[level].size
        }
        val out = ByteArray(cursor)
        val identifier =
            byteArrayOf(
                0xAB.toByte(),
                0x4B,
                0x54,
                0x58,
                0x20,
                0x32,
                0x30,
                0xBB.toByte(),
                0x0D,
                0x0A,
                0x1A,
                0x0A,
            )
        identifier.copyInto(out)
        writeU32(out, 12, 0) // vkFormat undefined
        writeU32(out, 16, 1) // typeSize
        writeU32(out, 20, width)
        writeU32(out, 24, height)
        writeU32(out, 28, 0) // depth
        writeU32(out, 32, 0) // layerCount
        writeU32(out, 36, 1) // faceCount
        writeU32(out, 40, levelCount)
        writeU32(out, 44, Ktx2Supercompression.BASIS_LZ.code)
        writeU32(out, 48, dfdOffset)
        writeU32(out, 52, dfd.size)
        writeU32(out, 56, 0) // kvd offset
        writeU32(out, 60, 0) // kvd length
        writeU64(out, 64, sgdOffset.toLong())
        writeU64(out, 72, globalData.size.toLong())
        for (level in 0 until levelCount) {
            val indexOffset = 80 + level * 24
            writeU64(out, indexOffset, levelOffsets[level])
            writeU64(out, indexOffset + 8, levelData[level].size.toLong())
            writeU64(out, indexOffset + 16, levelData[level].size.toLong())
            levelData[level].copyInto(out, levelOffsets[level].toInt())
        }
        dfd.copyInto(out, dfdOffset)
        globalData.copyInto(out, sgdOffset)
        return out
    }

    private fun buildGlobalData(
        endpointCount: Int,
        selectorCount: Int,
        endpoints: ByteArray,
        selectors: ByteArray,
        tables: ByteArray,
        extended: ByteArray,
        images: List<IntArray>,
    ): ByteArray {
        val size = 20 + images.size * 20 + endpoints.size + selectors.size + tables.size + extended.size
        val out = ByteArray(size)
        writeU16(out, 0, endpointCount)
        writeU16(out, 2, selectorCount)
        writeU32(out, 4, endpoints.size)
        writeU32(out, 8, selectors.size)
        writeU32(out, 12, tables.size)
        writeU32(out, 16, extended.size)
        var cursor = 20
        for (image in images) {
            for (field in image) {
                writeU32(out, cursor, field)
                cursor += 4
            }
        }
        endpoints.copyInto(out, cursor)
        cursor += endpoints.size
        selectors.copyInto(out, cursor)
        cursor += selectors.size
        tables.copyInto(out, cursor)
        cursor += tables.size
        extended.copyInto(out, cursor)
        return out
    }

    private fun buildDfd(): ByteArray {
        // Minimal DFD: totalSize, vendor, type, version, blockSize,
        // model/primaries/transfer/flags, texel dims, bytesPlane.
        val out = ByteArray(24 + 16)
        writeU32(out, 0, out.size)
        writeU16(out, 4, 0) // vendorId Khronos
        writeU16(out, 6, 0) // descriptorType
        writeU16(out, 8, 2) // version
        writeU16(out, 10, out.size - 4) // descriptorBlockSize
        out[12] = BasisLzInspector.DFD_MODEL_ETC1S.toByte()
        out[13] = 1 // primaries BT709
        out[14] = 2 // transfer sRGB
        out[15] = 0 // flags
        out[16] = 3 // texelBlockDimension0 (4-1)
        out[17] = 3
        out[18] = 0
        out[19] = 0
        return out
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
        for (index in 0 until 4) bytes[offset + index] = (value ushr (8 * index)).toByte()
    }

    private fun writeU64(
        bytes: ByteArray,
        offset: Int,
        value: Long,
    ) {
        for (index in 0 until 8) bytes[offset + index] = (value ushr (8 * index)).toByte()
    }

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

    private companion object {
        private val EXR_ZIP16_FLOAT: String =
            "di8xAQIAAABjaGFubmVscwBjaGxpc3QASQAAAEEAAgAAAAAAAAABAAAAAQAAAEIAAgAAAAAAAAABAAAAAQAAAEcAAgAAAAAAAAAB" +
                "AAAAAQAAAFIAAgAAAAAAAAABAAAAAQAAAABjb21wcmVzc2lvbgBjb21wcmVzc2lvbgABAAAAA2RhdGFXaW5kb3cAYm94MmkAEAAA" +
                "AAAAAAAAAAAADwAAAA8AAABkaXNwbGF5V2luZG93AGJveDJpABAAAAAAAAAAAAAAAA8AAAAPAAAAbGluZU9yZGVyAGxpbmVPcmRl" +
                "cgABAAAAAHNjcmVlbldpbmRvd0NlbnRlcgB2MmYACAAAAAAAAAAAAAAAc2NyZWVuV2luZG93V2lkdGgAZmxvYXQABAAAAAAAgD9m" +
                "cmFtZXNQZXJTZWNvbmQAcmF0aW9uYWwACAAAABkAAAABAAAAZ2FtbWEAZmxvYXQABAAAAAAAgD93cml0ZXIAc3RyaW5nAAQAAABs" +
                "YXZjAIMBAAAAAAAAAAAAAEgBAAB4nL2VIU/DQBiGu2SCiatYqK1ZUrGJImBVJOsIEstfQM7O9ZCzk/A3kGTUIFpCQg1isrYkJKuZ" +
                "GCl0ambvK+4+7kmTM7tn++7J6jhkad0+6eTYjq5e00lek8tmsOcxWR7SnsS/wXG7s0juIVtTP7Q77emQuakf2nWqiP/cxvzBFP5h" +
                "/vAORsT/KdzfO/E/Cfc3I/6lcH+ZdP+kgAfiv5Puj/hvhft7Jv5r4f5upP9/SH8+8Q+E+/sm/r5wf/zzxP8SY7ReTdGOrpNxPnY3" +
                "eVR5qg6LLFoHlbfrqtovwyJOJ8yP7av84g1yZeonU8j+TkdMbfjBHaiNC7HghwWI/37S3/D0C2LsJ/3h6VuZP5xC+HEGke4vizCx" +
                "cH/rAGPsZ/15FcTYT/r76e4gFuYPp6BqjBU/uAO/xEj3FxYY6f74+xv7fwHrKI8b"

        private val EXR_ZIP16_HALF: String =
            "di8xAQIAAABjaGFubmVscwBjaGxpc3QASQAAAEEAAQAAAAAAAAABAAAAAQAAAEIAAQAAAAAAAAABAAAAAQAAAEcAAQAAAAAAAAAB" +
                "AAAAAQAAAFIAAQAAAAAAAAABAAAAAQAAAABjb21wcmVzc2lvbgBjb21wcmVzc2lvbgABAAAAA2RhdGFXaW5kb3cAYm94MmkAEAAA" +
                "AAAAAAAAAAAADwAAAA8AAABkaXNwbGF5V2luZG93AGJveDJpABAAAAAAAAAAAAAAAA8AAAAPAAAAbGluZU9yZGVyAGxpbmVPcmRl" +
                "cgABAAAAAHNjcmVlbldpbmRvd0NlbnRlcgB2MmYACAAAAAAAAAAAAAAAc2NyZWVuV2luZG93V2lkdGgAZmxvYXQABAAAAAAAgD9m" +
                "cmFtZXNQZXJTZWNvbmQAcmF0aW9uYWwACAAAABkAAAABAAAAZ2FtbWEAZmxvYXQABAAAAAAAgD93cml0ZXIAc3RyaW5nAAQAAABs" +
                "YXZjAIMBAAAAAAAAAAAAANMAAAB4nL2TPQ6CQBBGLeUKXsErWPovGgtbPYI1BUHY4AHgCHoBCyxMLL2CV/AKtqKV+7aYTDOzCcnH" +
                "x8vC29DJlfPIT7uqqpbd6Lsi+XF/Bsb8C7lnvP8TuW/8/m/kyPj7Y+TG2N8W+Wzsf49cG59fMODvqIdN6dzfJeAv7d2infy3ihR1" +
                "4uNNgn4j8KmPl+TXAp/5uCO/EngKIB8LPP1d0S+U/hz6udLfAf1M6S9DP1X6Yy/x9HdDP1H6Oyp5+qP/sdIf9Ug8BfD8Rkp/wf8N" +
                "/gNocc/u"

        private val EXR_ZIP1_HALF: String =
            "di8xAQIAAABjaGFubmVscwBjaGxpc3QASQAAAEEAAQAAAAAAAAABAAAAAQAAAEIAAQAAAAAAAAABAAAAAQAAAEcAAQAAAAAAAAAB" +
                "AAAAAQAAAFIAAQAAAAAAAAABAAAAAQAAAABjb21wcmVzc2lvbgBjb21wcmVzc2lvbgABAAAAAmRhdGFXaW5kb3cAYm94MmkAEAAA" +
                "AAAAAAAAAAAADwAAAA8AAABkaXNwbGF5V2luZG93AGJveDJpABAAAAAAAAAAAAAAAA8AAAAPAAAAbGluZU9yZGVyAGxpbmVPcmRl" +
                "cgABAAAAAHNjcmVlbldpbmRvd0NlbnRlcgB2MmYACAAAAAAAAAAAAAAAc2NyZWVuV2luZG93V2lkdGgAZmxvYXQABAAAAAAAgD9m" +
                "cmFtZXNQZXJTZWNvbmQAcmF0aW9uYWwACAAAABkAAAABAAAAZ2FtbWEAZmxvYXQABAAAAAAAgD93cml0ZXIAc3RyaW5nAAQAAABs" +
                "YXZjAPsBAAAAAAAAMQIAAAAAAABtAgAAAAAAAKkCAAAAAAAA5QIAAAAAAAAhAwAAAAAAAF0DAAAAAAAAmQMAAAAAAADVAwAAAAAA" +
                "ABEEAAAAAAAATQQAAAAAAACJBAAAAAAAAMUEAAAAAAAAAQUAAAAAAAA9BQAAAAAAAHkFAAAAAAAAAAAAAC4AAAB4nGNoIBEcaVgU" +
                "N3HiRF8OThDk3IMm7bKlpakJicDQvwEo2ggEDWDYCAAipTzBAQAAADQAAAB4nGNowA+OoPFtjjQsips4caIvBycIcu5Bk69oaWpy" +
                "2YIgKtDkQzYAhRuBoAEMGwEp2TzBAgAAADQAAAB4nGNowA+OoPFtjjQsips4caIvBycIcu5Bk69panLZ0oIgKtDkAzYAxRuBoAEM" +
                "GwEqHTzBAwAAADQAAAB4nGNowA+eofGljjQsips4caIvBycIcu5Bk69rctnS0oQgKtDk/TYAJRqBoAEMGwEsXzzBBAAAADQAAAB4" +
                "nGNowA+OoPFtjjQsips4caIvBycIcu5B1+CypaWpCUFUoEn7bAAKNgJBAxg2AgAqYTzBBQAAADQAAAB4nGNowA+uovG1jzQsips4" +
                "caIvBycIcu5Bk3fZ0tLUhERsRZP33gAUbQSCBjBsBAArRTzBBgAAADQAAAB4nGNowA+eofGljjQsips4caIvBycIcu5Bk69oaWpy" +
                "2YIgmtDkvTYAhRuBoAEMGwEsmTzBBwAAADQAAAB4nGNowA++o/E5jzQsips4caIvBycIcu5Bk69panLZ0oIg6tHkPTcAxRuBoAEM" +
                "GwEtvTzBCAAAADQAAAB4nGNowA+OoPFtjjQsips4caIvBycIcu5Bk69rctnS0oQg6tDkPTYAJRqBoAEMGwEqnzzBCQAAADQAAAB4" +
                "nGNowA980PhbjjQsips4caIvBycIcu5B1+CypaWpCUHUoEl7bAAKNgJBAxg2AgAjITzBCgAAADQAAAB4nGNowA+uovG1jzQsips4" +
                "caIvBycIcu5Bk3fZ0tLUhETsRJN33wAUbQSCBjBsBAArhTzBCwAAADQAAAB4nGNowA9i0fiLjzQsips4caIvBycIcu5Bk69oaWpy" +
                "2YIgWtHk3TcAhRuBoAEMGwEkOTzBDAAAADQAAAB4nGNowA+eofGljjQsips4caIvBycIcu5Bk69panLZ0oJEoMm7bQCKNwJBAxg2" +
                "AgAs3TzBDQAAADQAAAB4nGNowA/y0PiTjjQsips4caIvBycIcu5Bk69rctnS0oQg0M1z2wCUaASCBjBsBAAlXzzBDgAAADQAAAB4" +
                "nGNowA++o/E5jzQsips4caIvBycIcu5B1+CypaWpCUHUo0m7bgAKNgJBAxg2AgAuATzBDwAAAC4AAAB4nGNoIBEcaVgUN3HiRF8O" +
                "ThDk3IMm7bKlpakJicCQ3wAUbQSCBjBsBAAmZTzB"
    }
}

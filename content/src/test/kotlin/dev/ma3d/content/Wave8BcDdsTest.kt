package dev.ma3d.content

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Wave 8 BC/DDS vectors, hand-derived from the DirectX BC
 * specification: endpoint interpolation, punch-through alpha, both
 * channel-block modes, SNORM expansion, plus encode quality bounds
 * and DDS container round-trips (legacy FourCC and DX10).
 */
public class Wave8BcDdsTest {
    private fun gradientTexture(size: Int = 64): TextureData =
        TextureData(
            size,
            size,
            ByteArray(size * size * 4) { index ->
                val pixel = index / 4
                when (index % 4) {
                    0 -> ((pixel % size) * 255 / (size - 1)).toByte()
                    1 -> ((pixel / size) * 255 / (size - 1)).toByte()
                    2 -> 160.toByte()
                    else -> 0xFF.toByte()
                }
            },
        )

    @Test
    public fun bc1HandDerivedVector() {
        // c0 = red 0xF800, c1 = blue 0x001F, c0 > c1 so the palette
        // is [red, blue, (2R+B)/3, (R+2B)/3]. Indices: pixel p uses
        // index p%4, packed 2 bits each little-endian.
        val block = ByteArray(8)
        block[0] = 0x00
        block[1] = 0xF8.toByte()
        block[2] = 0x1F
        block[3] = 0x00
        var indices = 0L
        for (pixel in 0 until 16) indices = indices or ((pixel % 4).toLong() shl (pixel * 2))
        for (index in 0 until 4) block[4 + index] = (indices ushr (8 * index)).toByte()
        val decoded = BcVariantCodec.decode(BcVariantTexture(BcVariant.BC1, 4, 4, block))
        // Pixel 0: pure red.
        assertEquals(255, decoded.rgba[0].toInt() and 0xFF)
        assertEquals(0, decoded.rgba[2].toInt() and 0xFF)
        assertEquals(255, decoded.rgba[3].toInt() and 0xFF)
        // Pixel 1: pure blue.
        assertEquals(0, decoded.rgba[4].toInt() and 0xFF)
        assertEquals(255, decoded.rgba[6].toInt() and 0xFF)
        // Pixel 2: (2*255+0)/3 = 170 red, (2*0+255)/3 = 85 blue.
        assertEquals(170, decoded.rgba[8].toInt() and 0xFF)
        assertEquals(85, decoded.rgba[10].toInt() and 0xFF)
        // Pixel 3: 85 red, 170 blue.
        assertEquals(85, decoded.rgba[12].toInt() and 0xFF)
        assertEquals(170, decoded.rgba[14].toInt() and 0xFF)
    }

    @Test
    public fun bc1PunchThroughVector() {
        // c0 <= c1 selects 3-colour + transparent mode.
        val palette = BcVariantCodec.colorPalette(0x001F, 0xF800, punchThrough = true)
        assertEquals(0, palette[3][3])
        assertEquals(127, palette[2][0])
        assertEquals(127, palette[2][2])
        val opaque = BcVariantCodec.colorPalette(0x001F, 0xF800, punchThrough = false)
        assertEquals(255, opaque[3][3])
    }

    @Test
    public fun bc4ChannelPalettes() {
        // a0 > a1: 8-value interpolation.
        val eight = BcVariantCodec.channelPalette(255, 0, signed = false)
        assertContentEquals(intArrayOf(255, 0, 218, 182, 145, 109, 72, 36), eight)
        // a0 <= a1: 6 values plus 0 and 255 extremes.
        val six = BcVariantCodec.channelPalette(0, 255, signed = false)
        assertContentEquals(intArrayOf(0, 255, 51, 102, 153, 204, 0, 255), six)
        // Signed extremes.
        val signed = BcVariantCodec.channelPalette(-128, 127, signed = true)
        assertEquals(-128, signed[6])
        assertEquals(127, signed[7])
    }

    @Test
    public fun bc3AlphaAndBc5Channels() {
        val texture = gradientTexture()
        val bc3 = BcVariantCodec.encode(texture, BcVariant.BC3)
        val decoded3 = BcVariantCodec.decode(bc3)
        assertTrue(BcVariantCodec.psnr(texture, decoded3) > 30.0, "psnr=${BcVariantCodec.psnr(texture, decoded3)}")
        val bc5 = BcVariantCodec.encode(texture, BcVariant.BC5)
        val channels = BcVariantCodec.decodeToS16(bc5)
        assertEquals(64 * 64 * 2, channels.size)
        // R increases with x: sample two pixels on the first row.
        val left = channels[0].toInt() and 0xFFFF
        val right = channels[63 * 2].toInt() and 0xFFFF
        assertTrue(right > left + 40000, "left=$left right=$right")
    }

    @Test
    public fun bcEncodeQualityBounds() {
        val texture = gradientTexture()
        for (format in BcVariant.entries) {
            val encoded = BcVariantCodec.encode(texture, format)
            assertEquals(BcVariantTexture.expectedBytes(format, 64, 64), encoded.data.size)
            val decoded = BcVariantCodec.decode(encoded)
            assertEquals(64, decoded.width)
        }
        val bc1Psnr = BcVariantCodec.psnr(texture, BcVariantCodec.decode(BcVariantCodec.encode(texture, BcVariant.BC1)))
        assertTrue(bc1Psnr > 28.0, "bc1 psnr=$bc1Psnr")
        // Constant colour is (near-)lossless in BC1.
        val flat =
            TextureData(
                16,
                16,
                ByteArray(16 * 16 * 4) { index ->
                    when (index % 4) {
                        0 -> 200.toByte()
                        1 -> 100.toByte()
                        2 -> 50.toByte()
                        else -> 0xFF.toByte()
                    }
                },
            )
        val flatDecoded = BcVariantCodec.decode(BcVariantCodec.encode(flat, BcVariant.BC1))
        assertTrue(BcVariantCodec.rmse(flat, flatDecoded) < 6.0)
    }

    @Test
    public fun bcSnormRoundTrip() {
        // R channel sweeps the full byte range; SNORM stores it
        // centred, decodeToS16 must recover the sign.
        val texture = gradientTexture(32)
        val encoded = BcVariantCodec.encode(texture, BcVariant.BC4_SNORM)
        val samples = BcVariantCodec.decodeToS16(encoded)
        assertTrue(samples[0] < -20000, "first=${samples[0]}")
        assertTrue(samples[31] > 20000, "last=${samples[31]}")
    }

    @Test
    public fun ddsLegacyRoundTrip() {
        val texture = gradientTexture()
        val bytes = DdsCodec.encodeTexture(texture, BcVariant.BC3)
        assertTrue(DdsCodec.isDds(bytes))
        val image = DdsCodec.read(bytes)
        assertEquals(BcVariant.BC3, image.format)
        assertEquals(64, image.width)
        assertEquals(7, image.mipCount)
        assertTrue(!image.isDx10)
        val decoded = image.decode()
        assertTrue(BcVariantCodec.psnr(texture, decoded) > 30.0)
        assertEquals(32, image.levels[1].width)
        assertEquals(1, image.levels[6].width)
        assertTrue(image.describe().contains("BC3"))
    }

    @Test
    public fun ddsDx10SnormRoundTrip() {
        val texture = gradientTexture(32)
        val bytes = DdsCodec.encodeTexture(texture, BcVariant.BC5_SNORM)
        val image = DdsCodec.read(bytes)
        assertTrue(image.isDx10)
        assertEquals(84, image.dxgiFormat)
        assertEquals(BcVariant.BC5_SNORM, image.format)
        assertEquals(6, image.mipCount)
    }

    @Test
    public fun ddsRejectsGarbageAndBc7() {
        assertFailsWith<ImportException> { DdsCodec.read(byteArrayOf(1, 2, 3, 4)) }
        val texture = gradientTexture(16)
        val bytes = DdsCodec.encodeTexture(texture, BcVariant.BC5_SNORM, mipChain = false)
        // Rewrite the DXGI format to BC7 (98): reader must refuse.
        val corrupted = bytes.copyOf()
        corrupted[128] = 98
        corrupted[129] = 0
        corrupted[130] = 0
        corrupted[131] = 0
        assertFailsWith<ImportException> { DdsCodec.read(corrupted) }
        // Truncation inside mip data is reported, not padded.
        assertFailsWith<ImportException> { DdsCodec.read(bytes.copyOf(bytes.size - 10)) }
    }

    @Test
    public fun bcAdvisorAndAlphaStats() {
        val texture = gradientTexture()
        val candidates = BcVariantAdvisor.evaluate(texture)
        assertEquals(BcVariant.entries.size, candidates.size)
        assertEquals(4.0, BcVariantAdvisor.bitsPerPixel(BcVariant.BC1), 1e-9)
        assertEquals(8.0, BcVariantAdvisor.bitsPerPixel(BcVariant.BC3), 1e-9)
        assertTrue(BcVariantAdvisor.compressionRatio(BcVariant.BC1, 64, 64) > 7.0)
        assertTrue(BcVariantAdvisor.alphaIsBinary(texture))
        val stats = BcVariantAdvisor.alphaStats(texture)
        assertEquals(255.0, stats[0], 1e-9)
        assertEquals(255.0, stats[1], 1e-9)
        val mae = BcVariantAdvisor.channelMae(texture, 0)
        assertTrue(mae < 12.0, "mae=$mae")
        val recommended = BcVariantAdvisor.recommend(texture, minPsnrDb = 25.0)
        assertTrue(recommended.psnrDb >= 25.0)
        assertTrue(abs(BcVariantAdvisor.displayPsnr(30.04) - 30.0) < 1e-9)
    }
}

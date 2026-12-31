package dev.ma3d.kmp

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class HashingAdvancedTest {
    @Test
    public fun sha256KnownVectors() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Sha256.hashHex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.hashHex("abc"),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            Sha256.hashHex("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"),
        )
        // One million 'a' (FIPS example), fed incrementally in odd chunks.
        val hasher = Sha256()
        val chunk = ByteArray(997) { 'a'.code.toByte() }
        var remaining = 1_000_000
        while (remaining > 0) {
            val n = minOf(remaining, chunk.size)
            hasher.update(chunk, 0, n)
            remaining -= n
        }
        assertEquals(
            "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
            hasher.digestHex(),
        )
        // digest() does not consume state.
        assertEquals(hasher.digestHex(), hasher.digestHex())
    }

    @Test
    public fun hmacSha256Rfc4231() {
        val key = ByteArray(20) { 0x0b }
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            HmacSha256.macHex(key, "Hi There".encodeToByteArray()),
        )
        // Key longer than the block size is hashed first.
        val longKey = ByteArray(131) { 0xaa.toByte() }
        assertEquals(
            "60e431591ee0b67f0d8a26aacbf5b77f8e0bc6213728c5140546040f0ee37f54",
            HmacSha256.macHex(
                longKey,
                "Test Using Larger Than Block-Size Key - Hash Key First".encodeToByteArray(),
            ),
        )
        assertTrue(HmacSha256.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1, 2)))
        assertFalse(HmacSha256.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1, 3)))
    }

    @Test
    public fun xxHash64KnownVectors() {
        // Reference values from the xxHash specification test suite.
        assertEquals(-1205034819632174695L, XxHash64.hash(ByteArray(0)))
        assertEquals(-3292477735350538661L, XxHash64.hash("a".encodeToByteArray()))
        assertEquals(4952883123889572249L, XxHash64.hash("abc".encodeToByteArray()))
        val long = ByteArray(100) { it.toByte() }
        assertEquals(XxHash64.hash(long, 42L), XxHash64.hash(long.copyOf(), 42L))
        assertTrue(XxHash64.hash(long, 1L) != XxHash64.hash(long, 2L))
    }

    @Test
    public fun crcKnownVectors() {
        val digits = "123456789".encodeToByteArray()
        assertEquals(0xE3069283.toInt(), Crc.crc32c(digits))
        assertEquals(0x995DC9BBDF1939FAuL.toLong(), Crc.crc64(digits))
        assertEquals(0, Crc.crc32c(ByteArray(0)))
        assertEquals(0L, Crc.crc64(ByteArray(0)))
    }

    @Test
    public fun bloomFilterHasNoFalseNegatives() {
        val filter = BloomFilter.forCapacity(1000, 0.01)
        val rng = SplitMix64(2024L)
        val inserted = LongArray(1000) { rng.nextLong() }
        for (value in inserted) filter.add(value)
        for (value in inserted) {
            assertTrue(filter.mightContain(value), "false negative")
        }
        var falsePositives = 0
        repeat(10000) {
            if (filter.mightContain(rng.nextLong())) falsePositives++
        }
        // Expected ~1%; allow generous slack for the seeded stream.
        assertTrue(falsePositives < 400, "false positive rate too high: $falsePositives/10000")
        assertTrue(filter.fillRatio() in 0.2..0.8)
    }

    @Test
    public fun countMinSketchNeverUndercounts() {
        val sketch = CountMinSketch(width = 512, depth = 4)
        val rng = SplitMix64(31L)
        val truth = HashMap<Long, Int>()
        repeat(5000) {
            val key = rng.nextInt(50).toLong()
            sketch.add(key)
            truth[key] = (truth[key] ?: 0) + 1
        }
        for ((key, count) in truth) {
            val estimate = sketch.estimate(key)
            assertTrue(estimate >= count, "undercount for $key: $estimate < $count")
            assertTrue(estimate <= count + 50, "overcount too large for $key: $estimate vs $count")
        }
        assertEquals(5000L, sketch.totalCount)
    }

    @Test
    public fun hexCodecRoundTrip() {
        val rng = SplitMix64(8L)
        val bytes = ByteArray(257)
        rng.fillBytes(bytes)
        assertContentEquals(bytes, HexCodec.decode(HexCodec.encode(bytes)))
        assertEquals("00ff10", HexCodec.encode(byteArrayOf(0, -1, 16)))
        assertFailsWith<IllegalArgumentException> { HexCodec.decode("abc") }
        assertFailsWith<IllegalArgumentException> { HexCodec.decode("zz") }
    }
}

public class SerializationAdvancedTest {
    @Test
    public fun taggedRoundTripWithUnknownFieldSkipping() {
        val nested = TaggedWriter().writeStringField(1, "inner").writeVarIntField(2, -42L)
        val bytes =
            TaggedWriter()
                .writeStringField(1, "hero")
                .writeVarIntField(2, 123456789L)
                .writeFloatField(3, 1.5f)
                .writeBooleanField(4, true)
                .writeMessageField(5, nested)
                .writeFixedField(6, Fixed.fromRatio(3, 2))
                .writeDoubleField(7, -0.25)
                .toByteArray()

        // Reader that only knows fields 1, 2 and 5 (older schema).
        val reader = TaggedReader(bytes)
        var name = ""
        var score = 0L
        var innerName = ""
        while (reader.hasNext()) {
            when (reader.nextField()) {
                1 -> name = reader.readString()
                2 -> score = reader.readVarInt()
                5 -> {
                    val inner = reader.readMessage()
                    while (inner.hasNext()) {
                        when (inner.nextField()) {
                            1 -> innerName = inner.readString()
                            else -> inner.skipField()
                        }
                    }
                }
                else -> reader.skipField()
            }
        }
        assertEquals("hero", name)
        assertEquals(123456789L, score)
        assertEquals("inner", innerName)
    }

    @Test
    public fun taggedReaderRejectsWrongWireType() {
        val bytes = TaggedWriter().writeStringField(1, "x").toByteArray()
        val reader = TaggedReader(bytes)
        reader.nextField()
        assertFailsWith<BinaryFormatException> { reader.readVarInt() }
    }

    @Test
    public fun deltaCodecsRoundTrip() {
        val rng = SplitMix64(64L)
        val ints = IntArray(1000)
        var current = 0
        for (i in ints.indices) {
            current += rng.nextIntIn(-5, 6)
            ints[i] = current
        }
        val encoded = DeltaCodec.encodeInts(ints)
        assertContentEquals(ints, DeltaCodec.decodeInts(encoded))
        assertTrue(encoded.size < ints.size * 2, "delta encoding should be compact: ${encoded.size}")

        val longs = LongArray(100) { it * 1_000_000_000L }
        assertContentEquals(longs, DeltaCodec.decodeLongs(DeltaCodec.encodeLongs(longs)))

        val floats = FloatArray(100) { 1f + it * 0.001f }
        assertContentEquals(floats, DeltaCodec.decodeFloats(DeltaCodec.encodeFloats(floats)))
        assertContentEquals(IntArray(0), DeltaCodec.decodeInts(DeltaCodec.encodeInts(IntArray(0))))
    }

    @Test
    public fun rleRoundTripAndCompression() {
        val rng = SplitMix64(17L)
        val random = ByteArray(5000)
        rng.fillBytes(random)
        assertContentEquals(random, RleCodec.decode(RleCodec.encode(random)))
        val runs = ByteArray(10000) { (it / 500).toByte() }
        val encoded = RleCodec.encode(runs)
        assertTrue(encoded.size < 200, "runs should compress hard: ${encoded.size}")
        assertContentEquals(runs, RleCodec.decode(encoded))
        assertContentEquals(ByteArray(0), RleCodec.decode(RleCodec.encode(ByteArray(0))))
    }

    @Test
    public fun lzRoundTripFuzz() {
        val rng = SplitMix64(2718L)
        // Random data (incompressible), structured data, and empty.
        val random = ByteArray(20000)
        rng.fillBytes(random)
        assertContentEquals(random, LzCodec.decompress(LzCodec.compress(random)))

        val text = "the quick brown fox jumps over the lazy dog. ".repeat(400).encodeToByteArray()
        val compressed = LzCodec.compress(text)
        assertTrue(compressed.size < text.size / 4, "text should compress: ${compressed.size} vs ${text.size}")
        assertContentEquals(text, LzCodec.decompress(compressed))

        assertContentEquals(ByteArray(0), LzCodec.decompress(LzCodec.compress(ByteArray(0))))
        assertContentEquals(byteArrayOf(7), LzCodec.decompress(LzCodec.compress(byteArrayOf(7))))

        // Semi-structured fuzz: small alphabet forces many matches.
        repeat(50) {
            val size = rng.nextInt(3000)
            val data = ByteArray(size) { rng.nextInt(4).toByte() }
            assertContentEquals(data, LzCodec.decompress(LzCodec.compress(data)))
        }
    }

    @Test
    public fun lzRejectsCorruption() {
        val compressed = LzCodec.compress("hello hello hello hello".encodeToByteArray())
        val truncated = compressed.copyOf(compressed.size - 2)
        assertFailsWith<Exception> { LzCodec.decompress(truncated) }
    }

    @Test
    public fun base64KnownVectorsAndRoundTrip() {
        assertEquals("", Base64Codec.encode(ByteArray(0)))
        assertEquals("Zg==", Base64Codec.encode("f".encodeToByteArray()))
        assertEquals("Zm8=", Base64Codec.encode("fo".encodeToByteArray()))
        assertEquals("Zm9v", Base64Codec.encode("foo".encodeToByteArray()))
        assertEquals("Zm9vYg==", Base64Codec.encode("foob".encodeToByteArray()))
        assertEquals("Zm9vYmFy", Base64Codec.encode("foobar".encodeToByteArray()))
        val rng = SplitMix64(3L)
        for (size in 0..65) {
            val bytes = ByteArray(size)
            rng.fillBytes(bytes)
            assertContentEquals(bytes, Base64Codec.decode(Base64Codec.encode(bytes)))
            assertContentEquals(bytes, Base64Codec.decodeUrlSafe(Base64Codec.encodeUrlSafe(bytes)))
        }
        assertFalse(Base64Codec.encodeUrlSafe(byteArrayOf(-5, -1, -1)).contains('+'))
    }

    @Test
    public fun bitPackingRoundTrip() {
        val rng = SplitMix64(11L)
        for (bits in 1..32) {
            val mask = if (bits == 32) -1 else (1 shl bits) - 1
            val values = IntArray(333) { rng.nextInt() and mask }
            val packed = BitPacking.pack(values, bits)
            assertEquals(BitPacking.packedSize(values.size, bits), packed.size)
            assertContentEquals(values, BitPacking.unpack(packed, values.size, bits))
        }
        assertEquals(1, BitPacking.requiredBits(intArrayOf(0, 1)))
        assertEquals(8, BitPacking.requiredBits(intArrayOf(0, 255)))
        assertEquals(9, BitPacking.requiredBits(intArrayOf(256)))
    }
}

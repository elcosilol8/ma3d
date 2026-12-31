package dev.ma3d.assets

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HashingTest {
    @Test fun `known checksum vectors`() {
        val data = "123456789".encodeToByteArray()
        assertEquals(0xCBF43926.toInt(), Checksums.crc32(data))
        assertEquals(0xE3069283.toInt(), Checksums.crc32c(data))
        assertEquals(0x29B1, Checksums.crc16Ccitt(data))
        assertEquals(0xBB3D, Checksums.crc16Arc(data))
        assertEquals(0x11E60398, Checksums.adler32("Wikipedia".encodeToByteArray()))
        assertEquals(0x811C9DC5.toInt(), Checksums.fnv1a32(ByteArray(0)))
        assertEquals(0xE40C292C.toInt(), Checksums.fnv1a32("a".encodeToByteArray()))
    }

    @Test fun `sha256 and sha1 and md5 known vectors`() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Sha256.hexDigest(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256.hexDigest("abc"),
        )
        assertEquals(
            "a9993e364706816aba3e25717850c26c9cd0d89d",
            Sha1.hexDigest("abc".encodeToByteArray()),
        )
        assertEquals(
            "900150983cd24fb0d6963f7d28e17f72",
            Md5.hexDigest("abc".encodeToByteArray()),
        )
        assertEquals(
            "d41d8cd98f00b204e9800998ecf8427e",
            Md5.hexDigest(ByteArray(0)),
        )
    }

    @Test fun `hmac sha256 rfc4231 vector`() {
        val key = ByteArray(20) { 0x0B }
        val mac = HmacSha256.hexMac(key, "Hi There".encodeToByteArray())
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            mac,
        )
        assertTrue(HmacSha256.verify(key, "Hi There".encodeToByteArray(), Encodings.hexDecode(mac)))
    }

    @Test fun `murmur and xxhash are deterministic and avalanche`() {
        val data = "hello world".encodeToByteArray()
        assertEquals(Checksums.xxHash64(data), Checksums.xxHash64(data))
        assertTrue(Checksums.xxHash64(data) != Checksums.xxHash64("hello worle".encodeToByteArray()))
        val (h1, h2) = Checksums.murmur3x64128(data)
        val (g1, g2) = Checksums.murmur3x64128(data)
        assertEquals(h1, g1)
        assertEquals(h2, g2)
        val longData = ByteArray(100) { it.toByte() }
        assertTrue(Checksums.xxHash64(longData) != Checksums.xxHash64(longData, seed = 1L))
    }

    @Test fun `incremental crc matches one shot`() {
        val data = ByteArray(1000) { (it * 31 % 256).toByte() }
        val crc = Crc32()
        crc.update(data, 0, 300)
        crc.update(data, 300, 700)
        assertEquals(Checksums.crc32(data), crc.value())
    }
}

class EncodingsTest {
    @Test fun `base64 round trip and vectors`() {
        assertEquals("TWFu", Encodings.base64Encode("Man".encodeToByteArray()))
        assertEquals("TWE=", Encodings.base64Encode("Ma".encodeToByteArray()))
        assertEquals("TQ==", Encodings.base64Encode("M".encodeToByteArray()))
        assertEquals("Man", Encodings.base64Decode("TWFu").decodeToString())
        val data = ByteArray(256) { it.toByte() }
        assertTrue(Encodings.base64Decode(Encodings.base64Encode(data)).contentEquals(data))
        assertTrue(
            Encodings
                .base64Decode(Encodings.base64Encode(data, urlSafe = true, padding = false))
                .contentEquals(data),
        )
        assertFailsWith<IllegalArgumentException> { Encodings.base64Decode("not!base64") }
    }

    @Test fun `base32 and hex vectors`() {
        assertEquals("MZXW6===", Encodings.base32Encode("foo".encodeToByteArray()))
        assertEquals("foo", Encodings.base32Decode("MZXW6===").decodeToString())
        assertEquals(
            "deadbeef",
            Encodings.hexEncode(
                byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()),
            ),
        )
        assertTrue(
            Encodings.hexDecode("DEADbeef").contentEquals(
                byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte()),
            ),
        )
    }

    @Test fun `percent encoding round trip`() {
        val text = "hello world/ñandú?x=1&y=2"
        val encoded = Encodings.percentEncode(text)
        assertTrue(' ' !in encoded && '/' !in encoded)
        assertEquals(text, Encodings.percentDecode(encoded))
    }

    @Test fun `utf8 validation and code points`() {
        assertTrue(Encodings.isValidUtf8("héllo 🌍".encodeToByteArray()))
        assertTrue(!Encodings.isValidUtf8(byteArrayOf(0xC0.toByte(), 0x80.toByte())))
        assertTrue(!Encodings.isValidUtf8(byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte())))
        assertTrue(!Encodings.isValidUtf8(byteArrayOf(0xE2.toByte(), 0x82.toByte())))
        val codePoints = Encodings.utf8CodePoints("aé🌍".encodeToByteArray())
        assertEquals(listOf(97, 233, 127757), codePoints.toList())
        assertEquals(
            "aé🌍",
            Encodings.utf8EncodeCodePoints(codePoints).decodeToString(),
        )
        val utf16 = Encodings.utf16Encode("héllo 🌍", littleEndian = false)
        assertEquals("héllo 🌍", Encodings.utf16Decode(utf16, littleEndian = false))
    }

    @Test fun `uuid v4 v5 and parsing`() {
        val uuid = Uuid.parse("6ba7b810-9dad-11d1-80b4-00c04fd430c8")
        assertEquals("6ba7b810-9dad-11d1-80b4-00c04fd430c8", uuid.toString())
        assertEquals(1, uuid.version)
        val v4 = Uuid.v4(ByteArray(16) { it.toByte() })
        assertEquals(4, v4.version)
        assertEquals(2, v4.variant)
        val v5 = Uuid.v5(Uuid.NAMESPACE_DNS, "python.org")
        assertEquals("886313e1-3b8a-5372-9b90-0c9aee199e5d", v5.toString())
        assertEquals(v5, Uuid.parse(v5.toString()))
        assertTrue(Uuid.fromBytes(v5.toBytes()) == v5)
    }
}

class BinaryIoTest {
    @Test fun `writer reader round trip all types`() {
        val writer = BinaryWriter()
        writer.writeByte(200)
        writer.writeShort(60000)
        writer.writeInt(-123456789)
        writer.writeLong(1234567890123456789L)
        writer.writeFloat(3.25f)
        writer.writeDouble(-2.5)
        writer.writeVarUInt(300L)
        writer.writeVarInt(-12345L)
        writer.writeString("héllo")
        writer.writeByteArray(byteArrayOf(1, 2, 3))
        writer.writeBoolean(true)
        val reader = BinaryReader(writer.toByteArray())
        assertEquals(200, reader.readByte())
        assertEquals(60000, reader.readShort())
        assertEquals(-123456789, reader.readInt())
        assertEquals(1234567890123456789L, reader.readLong())
        assertEquals(3.25f, reader.readFloat())
        assertEquals(-2.5, reader.readDouble())
        assertEquals(300L, reader.readVarUInt())
        assertEquals(-12345L, reader.readVarInt())
        assertEquals("héllo", reader.readString())
        assertTrue(reader.readByteArray().contentEquals(byteArrayOf(1, 2, 3)))
        assertTrue(reader.readBoolean())
        reader.expectExhausted()
    }

    @Test fun `reader rejects truncation`() {
        val reader = BinaryReader(byteArrayOf(1, 2))
        assertFailsWith<BinaryFormatException> { reader.readInt() }
        val stringReader = BinaryReader(BinaryWriter().writeVarUInt(100).toByteArray())
        assertFailsWith<BinaryFormatException> { stringReader.readString() }
    }

    @Test fun `bit writer reader round trip`() {
        val writer = BitWriter()
        writer.writeBitsMsb(0b1011, 4)
        writer.writeBits(0b110, 3)
        writer.writeBit(true)
        val reader = BitReader(writer.toByteArray())
        assertEquals(0b1011L, reader.readBitsMsb(4))
        assertEquals(0b110L, reader.readBits(3))
        assertTrue(reader.readBit())
    }

    @Test fun `envelope version and crc protection`() {
        val wrapped = BinaryEnvelope.wrap("TEST", 2, "payload".encodeToByteArray())
        val envelope = BinaryEnvelope.unwrap("TEST", 2, wrapped)
        assertEquals(2, envelope.version)
        assertEquals("payload", envelope.payload.decodeToString())
        assertFailsWith<BinaryFormatException> { BinaryEnvelope.unwrap("TEST", 1, wrapped) }
        val corrupted = wrapped.copyOf()
        corrupted[corrupted.size - 5] = (corrupted[corrupted.size - 5].toInt() xor 1).toByte()
        assertFailsWith<BinaryFormatException> { BinaryEnvelope.unwrap("TEST", 2, corrupted) }
        assertFailsWith<BinaryFormatException> { BinaryEnvelope.unwrap("XXXX", 2, wrapped) }
    }
}

class CompressionTest {
    private fun sampleData(): ByteArray {
        val builder = StringBuilder()
        repeat(50) { builder.append("the quick brown fox jumps over the lazy dog. ") }
        return builder.toString().encodeToByteArray()
    }

    @Test fun `rle round trip`() {
        val data = ByteArray(1000) { if (it % 100 < 50) 7 else (it % 251).toByte() }
        val encoded = Rle.encode(data)
        assertTrue(encoded.size < data.size)
        assertTrue(Rle.decode(encoded).contentEquals(data))
        assertTrue(Rle.decode(Rle.encode(ByteArray(0))).isEmpty())
    }

    @Test fun `lz77 round trip and compresses`() {
        val data = sampleData()
        val encoded = Lz77.encode(data)
        assertTrue(encoded.size < data.size / 2, "lz77 ${encoded.size} vs ${data.size}")
        assertTrue(Lz77.decode(encoded).contentEquals(data))
        val random = ByteArray(500) { (it * 167 + 13).toByte() }
        assertTrue(Lz77.decode(Lz77.encode(random)).contentEquals(random))
        assertTrue(Lz77.decode(Lz77.encode(ByteArray(0))).isEmpty())
    }

    @Test fun `huffman round trip`() {
        val data = sampleData()
        val encoded = Huffman.encode(data)
        assertTrue(Huffman.decode(encoded).contentEquals(data))
        val single = ByteArray(100) { 42 }
        assertTrue(Huffman.decode(Huffman.encode(single)).contentEquals(single))
    }

    @Test fun `delta varint round trip`() {
        val values = intArrayOf(0, 1, 3, 6, 10, 1000, 1001, -500)
        assertTrue(DeltaVarint.decode(DeltaVarint.encode(values)).contentEquals(values))
        val longs = longArrayOf(0L, 10000000000L, 10000000001L, -5L)
        assertTrue(DeltaVarint.decodeLongs(DeltaVarint.encodeLongs(longs)).contentEquals(longs))
    }

    @Test fun `deflate inflate round trip`() {
        val data = sampleData()
        val compressed = Deflate.deflate(data)
        assertTrue(compressed.size < data.size / 2)
        assertTrue(Deflate.inflate(compressed).contentEquals(data))
        val random = ByteArray(2000) { ((it * 1103515245 + 12345) shr 16).toByte() }
        assertTrue(Deflate.inflate(Deflate.deflate(random)).contentEquals(random))
        assertTrue(Deflate.inflate(Deflate.deflate(ByteArray(0))).isEmpty())
        assertTrue(Deflate.inflate(Deflate.deflate(byteArrayOf(65))).contentEquals(byteArrayOf(65)))
    }

    @Test fun `zlib and gzip wrappers round trip`() {
        val data = sampleData()
        assertTrue(Deflate.zlibDecompress(Deflate.zlibCompress(data)).contentEquals(data))
        assertTrue(Deflate.gzipDecompress(Deflate.gzipCompress(data, "fox.txt")).contentEquals(data))
        val corrupted = Deflate.zlibCompress(data)
        corrupted[corrupted.size - 1] = (corrupted[corrupted.size - 1].toInt() xor 1).toByte()
        assertFailsWith<BinaryFormatException> { Deflate.zlibDecompress(corrupted) }
    }

    @Test fun `inflate handles stored blocks`() {
        val data = "stored block payload".encodeToByteArray()
        val writer = BinaryWriter()
        val bitWriter = BitWriter()
        bitWriter.writeBits(1, 1)
        bitWriter.writeBits(0, 2)
        bitWriter.alignToByte()
        writer.writeBytes(bitWriter.toByteArray())
        writer.writeShort(data.size)
        writer.writeShort(data.size xor 0xFFFF)
        writer.writeBytes(data)
        assertTrue(Deflate.inflate(writer.toByteArray()).contentEquals(data))
    }
}

class PackageTest {
    @Test fun `package build read extract verify`() {
        val builder = PackageBuilder()
        builder.addText("textures/hero.txt", "text", "hero texture placeholder")
        builder.add("meshes/cube.bin", "mesh", ByteArray(500) { (it % 7).toByte() })
        builder.add("meshes/cube-copy.bin", "mesh", ByteArray(500) { (it % 7).toByte() })
        val bytes = builder.build()
        val pack = AssetPackage.read(bytes)
        assertEquals(3, pack.size)
        assertEquals("hero texture placeholder", pack.extractText("textures/hero.txt"))
        assertEquals(500, pack.extract("meshes/cube.bin").size)
        assertTrue(pack.verify().isEmpty())
        assertTrue(pack.contains("meshes/cube-copy.bin"))
        assertFailsWith<BinaryFormatException> { pack.extract("missing.bin") }
        // Dedup: the identical cube payload is stored once, so a package
        // with two copies is barely larger than one with a single copy.
        val single =
            PackageBuilder()
                .add("meshes/cube.bin", "mesh", ByteArray(500) { (it % 7).toByte() })
                .build()
        val doubled =
            PackageBuilder()
                .add("meshes/cube.bin", "mesh", ByteArray(500) { (it % 7).toByte() })
                .add("meshes/cube-copy.bin", "mesh", ByteArray(500) { (it % 7).toByte() })
                .build()
        assertTrue(doubled.size - single.size < 80, "dedup growth ${doubled.size - single.size}")
    }

    @Test fun `dependency graph order and invalidation`() {
        val graph = DependencyGraph()
        graph.addDependency("scene", "mesh")
        graph.addDependency("scene", "material")
        graph.addDependency("material", "texture")
        graph.addDependency("mesh", "texture")
        val order = graph.topologicalOrder()!!
        assertTrue(order.indexOf("texture") < order.indexOf("material"))
        assertTrue(order.indexOf("material") < order.indexOf("scene"))
        assertEquals(
            setOf("texture", "material", "mesh", "scene"),
            graph.invalidationSet(listOf("texture")),
        )
        assertEquals(setOf("mesh", "material", "texture"), graph.transitiveDependencies("scene"))
        val cyclic = DependencyGraph()
        cyclic.addDependency("a", "b")
        cyclic.addDependency("b", "a")
        assertTrue(cyclic.topologicalOrder() == null)
        assertTrue(cyclic.findCycle() != null)
    }

    @Test fun `lru cache evicts oldest and tracks stats`() {
        val cache = LruCache<String, Int>(maxEntries = 2)
        cache.put("a", 1)
        cache.put("b", 2)
        assertEquals(1, cache.get("a"))
        cache.put("c", 3)
        assertEquals(null, cache.peek("b"))
        assertEquals(1, cache.peek("a"))
        assertEquals(1L, cache.evictions)
        assertEquals(3, cache.getOrPut("c") { 99 })
        assertEquals(4, cache.getOrPut("d") { 4 })
    }

    @Test fun `handle registry ref counting`() {
        val registry = HandleRegistry<String>()
        var loads = 0
        val first =
            registry.acquire("hero") {
                loads++
                "hero-data"
            }
        val second =
            registry.acquire("hero") {
                loads++
                "other"
            }
        assertEquals(1, loads)
        assertEquals(2, registry.refCount("hero"))
        first.close()
        assertTrue(registry.isLoaded("hero"))
        assertEquals("hero-data", second.value)
        second.close()
        assertTrue(!registry.isLoaded("hero"))
    }

    @Test fun `glob matching`() {
        assertTrue(Glob.matches("textures/*.png", "textures/hero.png"))
        assertTrue(!Glob.matches("textures/*.png", "textures/sub/hero.png"))
        assertTrue(Glob.matches("textures/**/*.png", "textures/sub/hero.png"))
        assertTrue(Glob.matches("**/*.png", "a/b/c.png"))
        assertTrue(Glob.matches("mesh_?.bin", "mesh_1.bin"))
        assertTrue(Glob.matches("mesh_[0-9].bin", "mesh_7.bin"))
        assertTrue(!Glob.matches("mesh_[!0-9].bin", "mesh_7.bin"))
    }

    @Test fun `format sniffing`() {
        assertEquals(
            FormatSniff.Format.PNG,
            FormatSniff.sniff(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D)),
        )
        assertEquals(
            FormatSniff.Format.ZIP,
            FormatSniff.sniff(byteArrayOf(0x50, 0x4B, 0x03, 0x04)),
        )
        assertEquals(
            FormatSniff.Format.JSON,
            FormatSniff.sniff("{\"a\":1}".encodeToByteArray()),
        )
        assertEquals("image/png", FormatSniff.mimeType(FormatSniff.Format.PNG))
    }
}

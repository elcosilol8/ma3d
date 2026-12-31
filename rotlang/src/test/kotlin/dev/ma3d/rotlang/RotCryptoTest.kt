package dev.ma3d.rotlang

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class RotCryptoTest {
    @Test
    public fun knownDigestVectors() {
        assertEquals("900150983cd24fb0d6963f7d28e17f72", RotCrypto.digestHex(RotDigestAlgorithm.MD5, "abc"))
        assertEquals(
            "a9993e364706816aba3e25717850c26c9cd0d89d",
            RotCrypto.digestHex(RotDigestAlgorithm.SHA1, "abc"),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            RotCrypto.sha256Hex("abc"),
        )
        assertEquals(
            "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2" +
                "192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
            RotCrypto.sha512Hex("abc"),
        )
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", RotCrypto.digestHex(RotDigestAlgorithm.MD5, ""))
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            RotCrypto.sha256Hex(""),
        )
        assertEquals(
            "cf83e1357eefb8bdf1542850d66d8007d620e4050b5715dc83f4a921d36ce9ce47d0d13c" +
                "5d85f2b0ff8318d2877eec2f63b931bd47417a81a538327af927da3e",
            RotCrypto.sha512Hex(""),
        )
    }

    @Test
    public fun incrementalMatchesOneShotAtBlockBoundaries() {
        val random = kotlin.random.Random(7)
        for (algorithm in RotDigestAlgorithm.entries) {
            for (size in listOf(0, 1, 55, 56, 63, 64, 65, 111, 112, 127, 128, 129, 1000)) {
                val data = ByteArray(size) { random.nextInt(256).toByte() }
                val oneShot = RotCrypto.digest(algorithm, data)
                for (chunk in listOf(1, 3, 64, 200)) {
                    val digest = RotDigest(algorithm)
                    var offset = 0
                    while (offset < data.size) {
                        val take = minOf(chunk, data.size - offset)
                        digest.update(data, offset, take)
                        offset += take
                    }
                    assertContentEquals(oneShot, digest.digest(), "$algorithm size=$size chunk=$chunk")
                    assertEquals(size.toLong(), digest.bytesHashed)
                }
            }
        }
    }

    @Test
    public fun digestDoesNotDisturbStreamAndResetWorks() {
        val digest = RotDigest(RotDigestAlgorithm.SHA256)
        digest.update("ab")
        val prefix = digest.digestHex()
        assertEquals(RotCrypto.sha256Hex("ab"), prefix)
        digest.update("c")
        assertEquals(RotCrypto.sha256Hex("abc"), digest.digestHex())
        digest.reset()
        assertEquals(0L, digest.bytesHashed)
        digest.update("abc")
        assertEquals(RotCrypto.sha256Hex("abc"), digest.digestHex())
    }

    @Test
    public fun millionA() {
        val digest = RotDigest(RotDigestAlgorithm.SHA256)
        val chunk = ByteArray(1000) { 'a'.code.toByte() }
        repeat(1000) { digest.update(chunk) }
        assertEquals(
            "cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0",
            digest.digestHex(),
        )
    }

    @Test
    public fun hmacRfc4231Vectors() {
        val case1 =
            RotCrypto.hmac(
                RotDigestAlgorithm.SHA256,
                ByteArray(20) { 0x0B },
                "Hi There".toByteArray(Charsets.UTF_8),
            )
        assertEquals("b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7", RotCrypto.hexEncode(case1))
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            RotCrypto.hmacHex(RotDigestAlgorithm.SHA256, "Jefe", "what do ya want for nothing?"),
        )
        // A key longer than the block size is hashed first; both spellings agree
        // with the manual construction.
        val longKey = ByteArray(200) { it.toByte() }
        val viaApi = RotCrypto.hmac(RotDigestAlgorithm.SHA256, longKey, byteArrayOf(1, 2, 3))
        val hashedKey = RotCrypto.sha256(longKey)
        val manual = RotCrypto.hmac(RotDigestAlgorithm.SHA256, hashedKey, byteArrayOf(1, 2, 3))
        assertContentEquals(manual, viaApi)
    }

    @Test
    public fun hkdfRfc5869Vector() {
        val okm =
            RotCrypto.hkdf(
                RotDigestAlgorithm.SHA256,
                ByteArray(22) { 0x0B },
                RotCrypto.hexDecode("000102030405060708090a0b0c")!!,
                RotCrypto.hexDecode("f0f1f2f3f4f5f6f7f8f9")!!,
                42,
            )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            RotCrypto.hexEncode(okm),
        )
        val emptySalt = RotCrypto.hkdf(RotDigestAlgorithm.SHA256, byteArrayOf(9), ByteArray(0), ByteArray(0), 32)
        assertEquals(32, emptySalt.size)
        assertFalse(emptySalt.contentEquals(okm.copyOf(32)))
    }

    @Test
    public fun pbkdf2Vectors() {
        val one =
            RotCrypto.pbkdf2(
                RotDigestAlgorithm.SHA256,
                "password".toByteArray(Charsets.UTF_8),
                "salt".toByteArray(Charsets.UTF_8),
                1,
                32,
            )
        assertEquals("120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b", RotCrypto.hexEncode(one))
        val many =
            RotCrypto.pbkdf2(
                RotDigestAlgorithm.SHA256,
                "password".toByteArray(Charsets.UTF_8),
                "salt".toByteArray(Charsets.UTF_8),
                4096,
                32,
            )
        assertEquals("c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a", RotCrypto.hexEncode(many))
        // Longer keys extend shorter ones block by block.
        val longer =
            RotCrypto.pbkdf2(
                RotDigestAlgorithm.SHA256,
                "password".toByteArray(Charsets.UTF_8),
                "salt".toByteArray(Charsets.UTF_8),
                2,
                64,
            )
        val shorter =
            RotCrypto.pbkdf2(
                RotDigestAlgorithm.SHA256,
                "password".toByteArray(Charsets.UTF_8),
                "salt".toByteArray(Charsets.UTF_8),
                2,
                32,
            )
        assertContentEquals(shorter, longer.copyOf(32))
    }

    @Test
    public fun checksums() {
        assertEquals(0xCBF43926L, RotCrypto.crc32("123456789".toByteArray(Charsets.UTF_8)))
        assertEquals(0xE3069283L, RotCrypto.crc32c("123456789".toByteArray(Charsets.UTF_8)))
        assertEquals(0L, RotCrypto.crc32(ByteArray(0)))
        assertEquals(0x11E60398L, RotCrypto.adler32("Wikipedia".toByteArray(Charsets.UTF_8)))
        assertEquals(1L, RotCrypto.adler32(ByteArray(0)))
        assertEquals(-3750763034362895579L, RotCrypto.fnv1a64(""))
        assertTrue(RotCrypto.fnv1a64("rotlang") != RotCrypto.fnv1a64("rotlang!"))
    }

    @Test
    public fun hexRoundTripAndStrictness() {
        val data = ByteArray(256) { it.toByte() }
        assertContentEquals(data, RotCrypto.hexDecode(RotCrypto.hexEncode(data)))
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0xCD.toByte()), RotCrypto.hexDecode("0xABCD"))
        assertNull(RotCrypto.hexDecode("abc"))
        assertNull(RotCrypto.hexDecode("zz"))
        assertContentEquals(ByteArray(0), RotCrypto.hexDecode(""))
    }

    @Test
    public fun base32VectorsAndRoundTrip() {
        assertEquals("", RotCrypto.base32Encode(ByteArray(0)))
        assertEquals("MY======", RotCrypto.base32Encode("f".toByteArray(Charsets.UTF_8)))
        assertEquals("MZXQ====", RotCrypto.base32Encode("fo".toByteArray(Charsets.UTF_8)))
        assertEquals("MZXW6YTBOI======", RotCrypto.base32Encode("foobar".toByteArray(Charsets.UTF_8)))
        val random = kotlin.random.Random(3)
        for (size in 0..40) {
            val data = ByteArray(size) { random.nextInt(256).toByte() }
            assertContentEquals(data, RotCrypto.base32Decode(RotCrypto.base32Encode(data)), "size=$size")
            assertContentEquals(data, RotCrypto.base32Decode(RotCrypto.base32Encode(data).trimEnd('=').lowercase()))
        }
        assertNull(RotCrypto.base32Decode("MZX"))
        assertNull(RotCrypto.base32Decode("MZXW6Y!"))
    }

    @Test
    public fun base58VectorsAndRoundTrip() {
        assertEquals("", RotCrypto.base58Encode(ByteArray(0)))
        assertEquals("1", RotCrypto.base58Encode(byteArrayOf(0)))
        assertEquals("111", RotCrypto.base58Encode(ByteArray(3)))
        assertEquals("2g", RotCrypto.base58Encode(byteArrayOf(0x61)))
        assertEquals("ZiCa", RotCrypto.base58Encode("abc".toByteArray(Charsets.UTF_8)))
        assertEquals("StV1DL6CwTryKyV", RotCrypto.base58Encode("hello world".toByteArray(Charsets.UTF_8)))
        val random = kotlin.random.Random(11)
        for (size in 0..32) {
            val data = ByteArray(size) { random.nextInt(256).toByte() }
            assertContentEquals(data, RotCrypto.base58Decode(RotCrypto.base58Encode(data)), "size=$size")
        }
        assertNull(RotCrypto.base58Decode("0OIl"))
    }

    @Test
    public fun constantTimeEqualsSemantics() {
        assertTrue(RotCrypto.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1, 2)))
        assertFalse(RotCrypto.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1, 3)))
        assertFalse(RotCrypto.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1, 2, 0)))
        assertTrue(RotCrypto.constantTimeEquals(ByteArray(0), ByteArray(0)))
    }

    @Test
    public fun valueDigestIsStructural() {
        val a = RotValues.map("hp" to RotValues.int(10), "name" to RotValues.string("ada"))
        val b = RotValues.map("hp" to RotValues.int(10), "name" to RotValues.string("ada"))
        val c = RotValues.map("hp" to RotValues.int(11), "name" to RotValues.string("ada"))
        assertEquals(
            RotCrypto.digestValueHex(RotDigestAlgorithm.SHA256, a),
            RotCrypto.digestValueHex(RotDigestAlgorithm.SHA256, b),
        )
        assertTrue(
            RotCrypto.digestValueHex(RotDigestAlgorithm.SHA256, a) !=
                RotCrypto.digestValueHex(RotDigestAlgorithm.SHA256, c),
        )
    }
}

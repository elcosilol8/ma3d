package dev.ma3d.assets

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class Wave7AssetsTest {
    @Test
    public fun ed25519FastMatchesRfc8032Vector() {
        val seed = Encodings.hexDecode("9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60")
        val keyPair = Ed25519Fast.keyPairFromSeed(seed)
        assertEquals(
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
            Encodings.hexEncode(keyPair.publicKey),
        )
        val signature = Ed25519Fast.sign(keyPair, ByteArray(0))
        assertEquals(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            Encodings.hexEncode(signature),
        )
        assertTrue(Ed25519Fast.verify(keyPair.publicKey, ByteArray(0), signature))
        assertFalse(Ed25519Fast.verify(keyPair.publicKey, byteArrayOf(1), signature))
    }

    @Test
    public fun ed25519FastCrossChecksWithBigIntegerImplementation() {
        val seed = ByteArray(32) { (it * 13 + 7).toByte() }
        val fast = Ed25519Fast.keyPairFromSeed(seed)
        val message = "ma3d open registry".encodeToByteArray()
        val fastSignature = Ed25519Fast.sign(fast, message)
        assertTrue(Ed25519.verify(fast.publicKey, message, fastSignature))
        val slow = Ed25519.keyPairFromSeed(seed)
        assertContentEquals(fast.publicKey, slow.publicKey)
        val slowSignature = Ed25519.sign(slow, message)
        assertTrue(Ed25519Fast.verify(slow.publicKey, message, slowSignature))
    }

    @Test
    public fun ed25519BatchAndPrehashed() {
        val entries = mutableListOf<Ed25519Fast.BatchEntry>()
        for (i in 0 until 4) {
            val keyPair = Ed25519Fast.keyPairFromSeed(ByteArray(32) { (it + i * 31).toByte() })
            val message = "package-$i".encodeToByteArray()
            entries += Ed25519Fast.BatchEntry(keyPair.publicKey, message, Ed25519Fast.sign(keyPair, message))
        }
        assertTrue(Ed25519Fast.verifyBatch(entries))
        assertTrue(Ed25519Fast.verifyBatch(emptyList()))
        val forged = entries.toMutableList()
        forged[1] =
            Ed25519Fast.BatchEntry(
                forged[1].publicKey,
                "forged".encodeToByteArray(),
                forged[1].signature,
            )
        assertFalse(Ed25519Fast.verifyBatch(forged))

        val keyPair = Ed25519Fast.keyPairFromSeed(ByteArray(32) { 42 })
        val context = "ma3d-registry".encodeToByteArray()
        val signature = Ed25519Fast.signPrehashed(keyPair, "payload".encodeToByteArray(), context)
        assertTrue(Ed25519Fast.verifyPrehashed(keyPair.publicKey, "payload".encodeToByteArray(), signature, context))
        assertFalse(
            Ed25519Fast.verifyPrehashed(
                keyPair.publicKey,
                "payload".encodeToByteArray(),
                signature,
                "other".encodeToByteArray(),
            ),
        )
    }

    @Test
    public fun ed25519RejectsMalformedInput() {
        val keyPair = Ed25519Fast.keyPairFromSeed(ByteArray(32) { 1 })
        val signature = Ed25519Fast.sign(keyPair, byteArrayOf(9))
        assertFalse(Ed25519Fast.verify(ByteArray(31), byteArrayOf(9), signature))
        assertFalse(Ed25519Fast.verify(keyPair.publicKey, byteArrayOf(9), ByteArray(63)))
        val inflatedS = signature.copyOf()
        for (i in 32 until 64) inflatedS[i] = 0xFF.toByte()
        assertFalse(Ed25519Fast.verify(keyPair.publicKey, byteArrayOf(9), inflatedS))
        assertFalse(Ed25519Fast.verify(ByteArray(32), byteArrayOf(9), signature))
    }

    @Test
    public fun x25519MatchesRfc7748Vector() {
        val alicePrivate =
            Encodings.hexDecode("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bobPrivate =
            Encodings.hexDecode("5dab087eb51a8a4b789aa7b1a4d1a5c7a3b36b2a1c0f0e0d0c0b0a0908070605")
        val alicePublic = Ed25519Fast.x25519PublicKey(alicePrivate)
        assertEquals(
            "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a",
            Encodings.hexEncode(alicePublic),
        )
        val bobPublic = Ed25519Fast.x25519PublicKey(bobPrivate)
        assertContentEquals(
            Ed25519Fast.x25519(alicePrivate, bobPublic),
            Ed25519Fast.x25519(bobPrivate, alicePublic),
        )
    }

    @Test
    public fun xxHash64KnownVectors() {
        assertEquals(0xEF46DB3751D8E999uL.toLong(), XxHash64.hash(ByteArray(0)))
        assertEquals(0xD24EC4F1A98C6E5BuL.toLong(), XxHash64.hash("a".encodeToByteArray()))
        val long = ByteArray(1000) { (it % 251).toByte() }
        assertEquals(XxHash64.hash(long), XxHash64.hash(long.copyOf()))
    }

    @Test
    public fun zstdRoundTripsOwnFrames() {
        for (size in listOf(0, 1, 31, 32, 100, 4095, 4096, 65536, 200_000)) {
            val data = ByteArray(size) { (it * 31 % 251).toByte() }
            val frame = Zstd.compress(data)
            assertTrue(Zstd.isZstd(frame))
            assertContentEquals(data, Zstd.decompress(frame), "size $size")
            val info = Zstd.frameInfo(frame)
            assertEquals(size.toLong(), info.contentSize)
            assertTrue(info.hasChecksum)
        }
        val noChecksum = Zstd.compress("hello ma3d".encodeToByteArray(), checksum = false)
        assertContentEquals("hello ma3d".encodeToByteArray(), Zstd.decompress(noChecksum))
        assertFalse(Zstd.frameInfo(noChecksum).hasChecksum)
    }

    @Test
    public fun zstdSkipsSkippableFramesAndConcatenatedFrames() {
        val first = Zstd.compress("one".encodeToByteArray())
        val second = Zstd.compress("two".encodeToByteArray())
        val skippable = ByteArray(8 + 5)
        // Magic 0x184D2A50 little-endian, then size 5.
        skippable[0] = 0x50
        skippable[1] = 0x2A
        skippable[2] = 0x4D
        skippable[3] = 0x18
        skippable[4] = 5
        assertContentEquals(
            "onetwo".encodeToByteArray(),
            Zstd.decompress(first + skippable + second),
        )
    }

    @Test
    public fun zstdRejectsCorruptFrames() {
        val frame = Zstd.compress(ByteArray(1000) { it.toByte() })
        val corruptChecksum = frame.copyOf()
        corruptChecksum[corruptChecksum.size - 1] =
            (corruptChecksum[corruptChecksum.size - 1].toInt() xor 0xFF).toByte()
        assertFailsWith<ZstdException> { Zstd.decompress(corruptChecksum) }
        assertFailsWith<ZstdException> { Zstd.decompress(byteArrayOf(1, 2, 3, 4, 5)) }
        assertFailsWith<ZstdException> { Zstd.decompress(frame.copyOf(frame.size / 2)) }
        assertFalse(Zstd.isZstd(byteArrayOf(1, 2, 3)))
    }
}

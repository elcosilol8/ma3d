package dev.ma3d.core

import org.junit.jupiter.api.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CryptoCompressionStructuresTest {
    private fun hex(data: ByteArray): String = CryptoSupport.toHex(data)

    @Test
    fun sha256MatchesFipsVectors() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            hex(Sha256.hash(ByteArray(0))),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            hex(Sha256.hash("abc")),
        )
        assertEquals(
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
            hex(Sha256.hash("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq")),
        )
    }

    @Test
    fun sha256StreamingEqualsOneShotAtEverySplit() {
        val data = ByteArray(1000) { (it * 37 % 251).toByte() }
        val expected = Sha256.hash(data)
        for (split in listOf(0, 1, 55, 56, 63, 64, 65, 127, 128, 999, 1000)) {
            val hasher = Sha256()
            hasher.update(data, 0, split)
            hasher.update(data, split, data.size - split)
            assertContentEquals(expected, hasher.digest(), "split $split")
        }
        val branched = Sha256().update("ab".encodeToByteArray())
        assertContentEquals(Sha256.hash("abc"), branched.copy().update("c".encodeToByteArray()).digest())
        assertContentEquals(Sha256.hash("abd"), branched.update("d".encodeToByteArray()).digest())
    }

    @Test
    fun hmacMatchesRfc4231() {
        val key = ByteArray(20) { 0x0b }
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            hex(KeyDerivation.hmacSha256(key, "Hi There".encodeToByteArray())),
        )
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            hex(KeyDerivation.hmacSha256("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray())),
        )
    }

    @Test
    fun hkdfMatchesRfc5869Case1() {
        val okm =
            KeyDerivation.hkdfSha256(
                inputKeyMaterial = ByteArray(22) { 0x0b },
                salt = CryptoSupport.fromHex("000102030405060708090a0b0c"),
                info = CryptoSupport.fromHex("f0f1f2f3f4f5f6f7f8f9"),
                length = 42,
            )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            hex(okm),
        )
    }

    @Test
    fun pbkdf2MatchesKnownVector() {
        val derived =
            KeyDerivation.pbkdf2Sha256(
                password = "password".encodeToByteArray(),
                salt = "salt".encodeToByteArray(),
                iterations = 4096,
                length = 32,
            )
        assertEquals("c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a", hex(derived))
    }

    @Test
    fun chaCha20MatchesRfc8439BlockVector() {
        val key = CryptoSupport.fromHex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f")
        val nonce = CryptoSupport.fromHex("000000090000004a00000000")
        val block = ChaCha20(key, nonce).block(1)
        assertEquals(
            "10f1e7e4d13b5915500fdd1fa32071c4c7d1f4c733c068030422aa9ac3d46c4e" +
                "d2826446079faa0914c2d705d98b02a2b5129cd1de164eb9cbd083e8a2503c4e",
            hex(block),
        )
    }

    @Test
    fun chaCha20RoundTripsAcrossBlockBoundaries() {
        val key = ByteArray(32) { it.toByte() }
        val nonce = ByteArray(12) { (it * 3).toByte() }
        val plaintext = ByteArray(500) { (it % 256).toByte() }
        val ciphertext = ChaCha20(key, nonce).process(plaintext)
        assertFalse(ciphertext.contentEquals(plaintext))
        assertContentEquals(plaintext, ChaCha20(key, nonce).process(ciphertext))
        // Streaming in odd chunks equals one shot.
        val streaming = ChaCha20(key, nonce)
        val pieces = ArrayList<Byte>()
        var offset = 0
        for (chunk in listOf(1, 63, 64, 65, 200, 107)) {
            pieces.addAll(streaming.process(plaintext.copyOfRange(offset, offset + chunk)).toList())
            offset += chunk
        }
        assertContentEquals(ciphertext, ByteArray(pieces.size) { pieces[it] })
    }

    @Test
    fun x25519MatchesRfc7748() {
        val alicePrivate = CryptoSupport.fromHex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val alicePublic = CryptoSupport.fromHex("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        val bobPrivate = CryptoSupport.fromHex("5dab087ebb8a309f627bba1a7f5c1a0d4e2f3a5b6c7d8e9f0a1b2c3d4e5f6a7b")
        assertContentEquals(alicePublic, X25519.publicKey(alicePrivate))
        val bobPublic = X25519.publicKey(bobPrivate)
        val sharedAlice = X25519.sharedSecret(alicePrivate, bobPublic)
        val sharedBob = X25519.sharedSecret(bobPrivate, alicePublic)
        assertContentEquals(sharedAlice, sharedBob)
        assertTrue(sharedAlice!!.any { it != 0.toByte() })
        // Small-order point (all zero) must be rejected.
        assertNull(X25519.sharedSecret(alicePrivate, ByteArray(32)))
    }

    @Test
    fun compressionRoundTripsVariedPayloads() {
        val cases =
            listOf(
                ByteArray(0),
                byteArrayOf(42),
                "hello hello hello hello world world".encodeToByteArray(),
                ByteArray(100_000) { (it / 100 % 7).toByte() },
                ByteArray(50_000) { ((it * 1103515245 + 12345) ushr 16 % 256).toByte() },
                ByteArray(10_000) { 0 },
                (0 until 256).map { it.toByte() }.toByteArray(),
            )
        for ((index, data) in cases.withIndex()) {
            val compressed = Ma3dDeflate.compress(data)
            assertContentEquals(data, Ma3dDeflate.decompress(compressed), "case $index")
            // Deterministic: same input, same bytes.
            assertContentEquals(compressed, Ma3dDeflate.compress(data), "determinism case $index")
        }
    }

    @Test
    fun compressionActuallyCompressesText() {
        val text = ("the quick brown fox jumps over the lazy dog. ".repeat(200)).encodeToByteArray()
        val compressed = Ma3dDeflate.compress(text)
        assertTrue(compressed.size < text.size / 4, "compressed ${compressed.size} vs ${text.size}")
    }

    @Test
    fun compressionRejectsCorruption() {
        val data = "some payload worth protecting".encodeToByteArray()
        val compressed = Ma3dDeflate.compress(data)
        val corrupted = compressed.copyOf()
        corrupted[corrupted.size - 1] = (corrupted[corrupted.size - 1].toInt() xor 0xFF).toByte()
        assertFailsWith<CompressionException> { Ma3dDeflate.decompress(corrupted) }
        assertFailsWith<CompressionException> { Ma3dDeflate.decompress(byteArrayOf(1, 2, 3)) }
        assertFailsWith<CompressionException> { Ma3dDeflate.decompress(compressed.copyOf(10)) }
    }

    @Test
    fun checksumsMatchKnownValues() {
        assertEquals(0xCBF43926.toInt(), Checksums.crc32("123456789".encodeToByteArray()))
        assertEquals(0x11E60398, Checksums.adler32("Wikipedia".encodeToByteArray()))
    }

    @Test
    fun intSequenceCodecsRoundTrip() {
        val values = intArrayOf(0, 1, -1, 63, 64, -64, 1000, -100000, Int.MAX_VALUE, Int.MIN_VALUE)
        assertContentEquals(
            values,
            IntSequenceCodec.decodeVarints(IntSequenceCodec.encodeVarints(values), values.size),
        )
        val monotonic = IntArray(1000) { it * 3 - 500 }
        assertContentEquals(
            monotonic,
            IntSequenceCodec.decodeDeltas(IntSequenceCodec.encodeDeltas(monotonic), monotonic.size),
        )
        val clustered = IntArray(500) { 10_000 + (it * 7 % 100) }
        val packed = IntSequenceCodec.encodeFrameOfReference(clustered)
        assertContentEquals(clustered, IntSequenceCodec.decodeFrameOfReference(packed))
        assertTrue(packed.size < clustered.size, "frame-of-reference should pack tightly")
        assertContentEquals(IntArray(0), IntSequenceCodec.decodeFrameOfReference(IntSequenceCodec.encodeFrameOfReference(IntArray(0))))
        val constant = IntArray(100) { 7 }
        assertContentEquals(constant, IntSequenceCodec.decodeFrameOfReference(IntSequenceCodec.encodeFrameOfReference(constant)))
        val runs = byteArrayOf(1, 1, 1, 2, 2, 3, 3, 3, 3, 3)
        assertContentEquals(runs, IntSequenceCodec.decodeRunLength(IntSequenceCodec.encodeRunLength(runs), runs.size))
    }

    @Test
    fun robinHoodMapBehavesLikeAMapUnderChurn() {
        val map = RobinHoodMap<Int, String>()
        val reference = HashMap<Int, String>()
        var state = 12345L

        fun nextRandom(): Long {
            state = state * 6364136223846793005L + 1442695040888963407L
            return state ushr 33
        }
        repeat(20_000) {
            val key = (nextRandom() % 500).toInt()
            if (nextRandom() % 3L == 0L) {
                assertEquals(reference.remove(key), map.remove(key))
            } else {
                val value = "v$it"
                assertEquals(reference.put(key, value), map.put(key, value))
            }
        }
        assertEquals(reference.size, map.size)
        for ((key, value) in reference) assertEquals(value, map[key])
        assertTrue(map.maxProbeDistance() < 32, "probe distance ${map.maxProbeDistance()}")
    }

    @Test
    fun skipListMaintainsOrderAndRanges() {
        val list = DeterministicSkipList<Int, String>(seed = 5L)
        for (key in listOf(50, 20, 80, 10, 30, 90, 40, 60, 70, 0)) list.put(key, "v$key")
        assertEquals(10, list.size)
        assertEquals((0..90 step 10).toList(), list.entries().map { it.first })
        assertEquals(0, list.firstKey())
        assertEquals(90, list.lastKey())
        assertEquals(40, list.floorKey(45))
        assertEquals(listOf(30, 40, 50), list.range(25, 55).map { it.first })
        assertEquals("v30", list.remove(30))
        assertNull(list[30])
        assertEquals(9, list.size)
        // Same seed and insertion order rebuild the identical structure.
        val rebuilt = DeterministicSkipList<Int, String>(seed = 5L)
        for (key in listOf(50, 20, 80, 10, 30, 90, 40, 60, 70, 0)) rebuilt.put(key, "v$key")
        rebuilt.remove(30)
        assertEquals(list.entries(), rebuilt.entries())
    }

    @Test
    fun lruCacheEvictsLeastRecentlyUsed() {
        val evicted = ArrayList<Int>()
        val cache = LruCache<Int, String>(maxEntries = 3) { key, _ -> evicted.add(key) }
        cache.put(1, "a")
        cache.put(2, "b")
        cache.put(3, "c")
        assertEquals("a", cache[1])
        cache.put(4, "d")
        assertEquals(listOf(2), evicted)
        assertNull(cache.peek(2))
        assertEquals(listOf(4, 1, 3), cache.keysMostRecentFirst())
        assertEquals(1L, cache.evictions)
    }

    @Test
    fun timerWheelFiresInDeadlineThenInsertionOrder() {
        val wheel = TimerWheel<String>(slots = 64, tickDuration = 10L)
        wheel.scheduleAt(100, "c")
        wheel.scheduleAt(50, "a")
        wheel.scheduleAt(50, "b")
        val cancelled = wheel.scheduleAt(60, "x")
        assertTrue(wheel.cancel(cancelled))
        assertFalse(wheel.cancel(cancelled))
        assertEquals(listOf("a", "b"), wheel.advanceTo(50))
        assertEquals(emptyList(), wheel.advanceTo(99))
        assertEquals(listOf("c"), wheel.advanceTo(1000))
        assertEquals(0, wheel.pendingCount)
        wheel.scheduleAfter(5, "soon")
        assertEquals(1005L, wheel.nextDeadline())
        // A deadline already in the past fires on the next advance.
        wheel.scheduleAt(10, "overdue")
        assertEquals(listOf("overdue", "soon"), wheel.advanceTo(1005))
    }

    @Test
    fun bloomFilterHasNoFalseNegatives() {
        val filter = BloomFilter(expectedElements = 1000, falsePositiveRate = 0.01)
        for (i in 0 until 1000) filter.add("item-$i".encodeToByteArray())
        for (i in 0 until 1000) assertTrue(filter.mightContain("item-$i".encodeToByteArray()))
        var falsePositives = 0
        for (i in 1000 until 3000) {
            if (filter.mightContain("item-$i".encodeToByteArray())) falsePositives++
        }
        assertTrue(falsePositives < 100, "false positives $falsePositives")
        assertTrue(filter.fillRatio() in 0.1..0.9)
    }
}

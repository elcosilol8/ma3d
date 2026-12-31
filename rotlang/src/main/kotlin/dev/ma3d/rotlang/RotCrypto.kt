package dev.ma3d.rotlang

/*
 * Pure-Kotlin cryptographic hashes and encodings for Rotlang hosts.
 *
 * The digests (MD5, SHA-1, SHA-256, SHA-512) are implemented from their
 * specifications with no platform dependency, so a script sandbox, a game
 * save file and a desktop tool all agree bit for bit, and so the code can be
 * audited in one place. MD5 and SHA-1 are collision-broken and are provided
 * only for legacy checksums and content addressing of trusted data; use
 * SHA-256 or SHA-512 for anything security relevant. Nothing here generates
 * randomness or touches a key store: keys are byte arrays the host owns.
 *
 * On top of the digests sit HMAC (RFC 2104), HKDF (RFC 5869), PBKDF2
 * (RFC 8018), the CRC-32 / CRC-32C / Adler-32 checksums, FNV-1a, and the
 * hex, Base32 (RFC 4648) and Base58 text encodings used to print digests.
 */
public enum class RotDigestAlgorithm(
    public val outputSize: Int,
    public val blockSize: Int,
) {
    MD5(16, 64),
    SHA1(20, 64),
    SHA256(32, 64),
    SHA512(64, 128),
}

/**
 * Incremental message digest. Feed bytes with [update] in any chunking; the
 * result of [digest] depends only on the concatenated input. [digest] does
 * not reset the state, so a prefix digest can be taken mid-stream and the
 * stream continued; call [reset] to start over. Not thread-safe.
 */
public class RotDigest(
    public val algorithm: RotDigestAlgorithm,
) {
    private var state32: IntArray = initialState32(algorithm)
    private var state64: LongArray = initialState64(algorithm)
    private val buffer: ByteArray = ByteArray(algorithm.blockSize)
    private var bufferLength: Int = 0
    private var totalLength: Long = 0

    /** Total bytes fed so far, not counting padding. */
    public val bytesHashed: Long
        get() = totalLength

    public fun update(bytes: ByteArray): RotDigest = update(bytes, 0, bytes.size)

    public fun update(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): RotDigest {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) {
            "update range out of bounds"
        }
        totalLength += length
        var position = offset
        var remaining = length
        if (bufferLength > 0) {
            val take = minOf(algorithm.blockSize - bufferLength, remaining)
            bytes.copyInto(buffer, bufferLength, position, position + take)
            bufferLength += take
            position += take
            remaining -= take
            if (bufferLength == algorithm.blockSize) {
                compress(buffer, 0)
                bufferLength = 0
            }
        }
        while (remaining >= algorithm.blockSize) {
            compress(bytes, position)
            position += algorithm.blockSize
            remaining -= algorithm.blockSize
        }
        if (remaining > 0) {
            bytes.copyInto(buffer, 0, position, position + remaining)
            bufferLength = remaining
        }
        return this
    }

    public fun update(text: String): RotDigest = update(text.toByteArray(Charsets.UTF_8))

    /** Digest of everything fed so far; the stream stays usable afterwards. */
    public fun digest(): ByteArray {
        val saved32 = state32.copyOf()
        val saved64 = state64.copyOf()
        val savedBuffer = buffer.copyOf()
        val savedBufferLength = bufferLength
        val savedTotal = totalLength
        pad()
        val result = renderState()
        state32 = saved32
        state64 = saved64
        savedBuffer.copyInto(buffer)
        bufferLength = savedBufferLength
        totalLength = savedTotal
        return result
    }

    public fun digestHex(): String = RotCrypto.hexEncode(digest())

    public fun reset() {
        state32 = initialState32(algorithm)
        state64 = initialState64(algorithm)
        buffer.fill(0)
        bufferLength = 0
        totalLength = 0
    }

    private fun pad() {
        val bitLength = totalLength * 8
        val lengthFieldSize = if (algorithm == RotDigestAlgorithm.SHA512) 16 else 8
        update(byteArrayOf(0x80.toByte()))
        while (bufferLength != algorithm.blockSize - lengthFieldSize) {
            update(byteArrayOf(0))
        }
        val lengthBytes = ByteArray(lengthFieldSize)
        if (algorithm == RotDigestAlgorithm.MD5) {
            for (i in 0 until 8) lengthBytes[i] = (bitLength ushr (8 * i)).toByte()
        } else {
            for (i in 0 until 8) {
                lengthBytes[lengthFieldSize - 1 - i] = (bitLength ushr (8 * i)).toByte()
            }
        }
        // Feed the length field without disturbing the recorded total.
        val recorded = totalLength
        update(lengthBytes)
        totalLength = recorded
    }

    private fun renderState(): ByteArray {
        val out = ByteArray(algorithm.outputSize)
        when (algorithm) {
            RotDigestAlgorithm.MD5 ->
                for (i in state32.indices) {
                    for (j in 0 until 4) out[i * 4 + j] = (state32[i] ushr (8 * j)).toByte()
                }
            RotDigestAlgorithm.SHA1, RotDigestAlgorithm.SHA256 ->
                for (i in state32.indices) {
                    for (j in 0 until 4) out[i * 4 + j] = (state32[i] ushr (24 - 8 * j)).toByte()
                }
            RotDigestAlgorithm.SHA512 ->
                for (i in state64.indices) {
                    for (j in 0 until 8) out[i * 8 + j] = (state64[i] ushr (56 - 8 * j)).toByte()
                }
        }
        return out
    }

    private fun compress(
        block: ByteArray,
        offset: Int,
    ) {
        when (algorithm) {
            RotDigestAlgorithm.MD5 -> compressMd5(block, offset)
            RotDigestAlgorithm.SHA1 -> compressSha1(block, offset)
            RotDigestAlgorithm.SHA256 -> compressSha256(block, offset)
            RotDigestAlgorithm.SHA512 -> compressSha512(block, offset)
        }
    }

    private fun compressMd5(
        block: ByteArray,
        offset: Int,
    ) {
        val words = IntArray(16) { i -> readLittleEndian32(block, offset + i * 4) }
        var a = state32[0]
        var b = state32[1]
        var c = state32[2]
        var d = state32[3]
        for (i in 0 until 64) {
            val f: Int
            val g: Int
            when (i / 16) {
                0 -> {
                    f = (b and c) or (b.inv() and d)
                    g = i
                }
                1 -> {
                    f = (d and b) or (d.inv() and c)
                    g = (5 * i + 1) % 16
                }
                2 -> {
                    f = b xor c xor d
                    g = (3 * i + 5) % 16
                }
                else -> {
                    f = c xor (b or d.inv())
                    g = (7 * i) % 16
                }
            }
            val sum = a + f + MD5_K[i] + words[g]
            a = d
            d = c
            c = b
            b += Integer.rotateLeft(sum, MD5_S[i])
        }
        state32[0] += a
        state32[1] += b
        state32[2] += c
        state32[3] += d
    }

    private fun compressSha1(
        block: ByteArray,
        offset: Int,
    ) {
        val words = IntArray(80)
        for (i in 0 until 16) words[i] = readBigEndian32(block, offset + i * 4)
        for (i in 16 until 80) {
            words[i] = Integer.rotateLeft(words[i - 3] xor words[i - 8] xor words[i - 14] xor words[i - 16], 1)
        }
        var a = state32[0]
        var b = state32[1]
        var c = state32[2]
        var d = state32[3]
        var e = state32[4]
        for (i in 0 until 80) {
            val f: Int
            val k: Int
            when (i / 20) {
                0 -> {
                    f = (b and c) or (b.inv() and d)
                    k = 0x5A827999
                }
                1 -> {
                    f = b xor c xor d
                    k = 0x6ED9EBA1
                }
                2 -> {
                    f = (b and c) or (b and d) or (c and d)
                    k = 0x8F1BBCDC.toInt()
                }
                else -> {
                    f = b xor c xor d
                    k = 0xCA62C1D6.toInt()
                }
            }
            val temp = Integer.rotateLeft(a, 5) + f + e + k + words[i]
            e = d
            d = c
            c = Integer.rotateLeft(b, 30)
            b = a
            a = temp
        }
        state32[0] += a
        state32[1] += b
        state32[2] += c
        state32[3] += d
        state32[4] += e
    }

    private fun compressSha256(
        block: ByteArray,
        offset: Int,
    ) {
        val words = IntArray(64)
        for (i in 0 until 16) words[i] = readBigEndian32(block, offset + i * 4)
        for (i in 16 until 64) {
            val s0 =
                Integer.rotateRight(words[i - 15], 7) xor
                    Integer.rotateRight(words[i - 15], 18) xor (words[i - 15] ushr 3)
            val s1 =
                Integer.rotateRight(words[i - 2], 17) xor
                    Integer.rotateRight(words[i - 2], 19) xor (words[i - 2] ushr 10)
            words[i] = words[i - 16] + s0 + words[i - 7] + s1
        }
        var a = state32[0]
        var b = state32[1]
        var c = state32[2]
        var d = state32[3]
        var e = state32[4]
        var f = state32[5]
        var g = state32[6]
        var h = state32[7]
        for (i in 0 until 64) {
            val bigS1 = Integer.rotateRight(e, 6) xor Integer.rotateRight(e, 11) xor Integer.rotateRight(e, 25)
            val choose = (e and f) xor (e.inv() and g)
            val temp1 = h + bigS1 + choose + SHA256_K[i] + words[i]
            val bigS0 = Integer.rotateRight(a, 2) xor Integer.rotateRight(a, 13) xor Integer.rotateRight(a, 22)
            val majority = (a and b) xor (a and c) xor (b and c)
            val temp2 = bigS0 + majority
            h = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }
        state32[0] += a
        state32[1] += b
        state32[2] += c
        state32[3] += d
        state32[4] += e
        state32[5] += f
        state32[6] += g
        state32[7] += h
    }

    private fun compressSha512(
        block: ByteArray,
        offset: Int,
    ) {
        val words = LongArray(80)
        for (i in 0 until 16) words[i] = readBigEndian64(block, offset + i * 8)
        for (i in 16 until 80) {
            val s0 =
                java.lang.Long.rotateRight(words[i - 15], 1) xor
                    java.lang.Long.rotateRight(words[i - 15], 8) xor (words[i - 15] ushr 7)
            val s1 =
                java.lang.Long.rotateRight(words[i - 2], 19) xor
                    java.lang.Long.rotateRight(words[i - 2], 61) xor (words[i - 2] ushr 6)
            words[i] = words[i - 16] + s0 + words[i - 7] + s1
        }
        var a = state64[0]
        var b = state64[1]
        var c = state64[2]
        var d = state64[3]
        var e = state64[4]
        var f = state64[5]
        var g = state64[6]
        var h = state64[7]
        for (i in 0 until 80) {
            val bigS1 =
                java.lang.Long.rotateRight(e, 14) xor
                    java.lang.Long.rotateRight(e, 18) xor java.lang.Long.rotateRight(e, 41)
            val choose = (e and f) xor (e.inv() and g)
            val temp1 = h + bigS1 + choose + SHA512_K[i] + words[i]
            val bigS0 =
                java.lang.Long.rotateRight(a, 28) xor
                    java.lang.Long.rotateRight(a, 34) xor java.lang.Long.rotateRight(a, 39)
            val majority = (a and b) xor (a and c) xor (b and c)
            val temp2 = bigS0 + majority
            h = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }
        state64[0] += a
        state64[1] += b
        state64[2] += c
        state64[3] += d
        state64[4] += e
        state64[5] += f
        state64[6] += g
        state64[7] += h
    }

    private companion object {
        fun initialState32(algorithm: RotDigestAlgorithm): IntArray =
            when (algorithm) {
                RotDigestAlgorithm.MD5 ->
                    intArrayOf(0x67452301, 0xEFCDAB89.toInt(), 0x98BADCFE.toInt(), 0x10325476)
                RotDigestAlgorithm.SHA1 ->
                    intArrayOf(0x67452301, 0xEFCDAB89.toInt(), 0x98BADCFE.toInt(), 0x10325476, 0xC3D2E1F0.toInt())
                RotDigestAlgorithm.SHA256 ->
                    intArrayOf(
                        0x6A09E667,
                        0xBB67AE85.toInt(),
                        0x3C6EF372,
                        0xA54FF53A.toInt(),
                        0x510E527F,
                        0x9B05688C.toInt(),
                        0x1F83D9AB,
                        0x5BE0CD19,
                    )
                RotDigestAlgorithm.SHA512 -> IntArray(0)
            }

        fun initialState64(algorithm: RotDigestAlgorithm): LongArray =
            if (algorithm == RotDigestAlgorithm.SHA512) {
                longArrayOf(
                    0x6A09E667F3BCC908uL.toLong(),
                    0xBB67AE8584CAA73BuL.toLong(),
                    0x3C6EF372FE94F82BuL.toLong(),
                    0xA54FF53A5F1D36F1uL.toLong(),
                    0x510E527FADE682D1uL.toLong(),
                    0x9B05688C2B3E6C1FuL.toLong(),
                    0x1F83D9ABFB41BD6BuL.toLong(),
                    0x5BE0CD19137E2179uL.toLong(),
                )
            } else {
                LongArray(0)
            }

        fun readBigEndian32(
            bytes: ByteArray,
            offset: Int,
        ): Int =
            ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)

        fun readLittleEndian32(
            bytes: ByteArray,
            offset: Int,
        ): Int =
            (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)

        fun readBigEndian64(
            bytes: ByteArray,
            offset: Int,
        ): Long {
            var value = 0L
            for (i in 0 until 8) value = (value shl 8) or (bytes[offset + i].toLong() and 0xFF)
            return value
        }

        val MD5_S: IntArray =
            intArrayOf(7, 12, 17, 22, 5, 9, 14, 20, 4, 11, 16, 23, 6, 10, 15, 21)
                .let { shifts -> IntArray(64) { shifts[(it / 16) * 4 + it % 4] } }

        val MD5_K: IntArray =
            hexInts(
                "d76aa478 e8c7b756 242070db c1bdceee f57c0faf 4787c62a a8304613 fd469501 " +
                    "698098d8 8b44f7af ffff5bb1 895cd7be 6b901122 fd987193 a679438e 49b40821 " +
                    "f61e2562 c040b340 265e5a51 e9b6c7aa d62f105d 02441453 d8a1e681 e7d3fbc8 " +
                    "21e1cde6 c33707d6 f4d50d87 455a14ed a9e3e905 fcefa3f8 676f02d9 8d2a4c8a " +
                    "fffa3942 8771f681 6d9d6122 fde5380c a4beea44 4bdecfa9 f6bb4b60 bebfbc70 " +
                    "289b7ec6 eaa127fa d4ef3085 04881d05 d9d4d039 e6db99e5 1fa27cf8 c4ac5665 " +
                    "f4292244 432aff97 ab9423a7 fc93a039 655b59c3 8f0ccc92 ffeff47d 85845dd1 " +
                    "6fa87e4f fe2ce6e0 a3014314 4e0811a1 f7537e82 bd3af235 2ad7d2bb eb86d391",
            )

        val SHA256_K: IntArray =
            hexInts(
                "428a2f98 71374491 b5c0fbcf e9b5dba5 3956c25b 59f111f1 923f82a4 ab1c5ed5 " +
                    "d807aa98 12835b01 243185be 550c7dc3 72be5d74 80deb1fe 9bdc06a7 c19bf174 " +
                    "e49b69c1 efbe4786 0fc19dc6 240ca1cc 2de92c6f 4a7484aa 5cb0a9dc 76f988da " +
                    "983e5152 a831c66d b00327c8 bf597fc7 c6e00bf3 d5a79147 06ca6351 14292967 " +
                    "27b70a85 2e1b2138 4d2c6dfc 53380d13 650a7354 766a0abb 81c2c92e 92722c85 " +
                    "a2bfe8a1 a81a664b c24b8b70 c76c51a3 d192e819 d6990624 f40e3585 106aa070 " +
                    "19a4c116 1e376c08 2748774c 34b0bcb5 391c0cb3 4ed8aa4a 5b9cca4f 682e6ff3 " +
                    "748f82ee 78a5636f 84c87814 8cc70208 90befffa a4506ceb bef9a3f7 c67178f2",
            )

        val SHA512_K: LongArray =
            hexLongs(
                "428a2f98d728ae22 7137449123ef65cd b5c0fbcfec4d3b2f e9b5dba58189dbbc " +
                    "3956c25bf348b538 59f111f1b605d019 923f82a4af194f9b ab1c5ed5da6d8118 " +
                    "d807aa98a3030242 12835b0145706fbe 243185be4ee4b28c 550c7dc3d5ffb4e2 " +
                    "72be5d74f27b896f 80deb1fe3b1696b1 9bdc06a725c71235 c19bf174cf692694 " +
                    "e49b69c19ef14ad2 efbe4786384f25e3 0fc19dc68b8cd5b5 240ca1cc77ac9c65 " +
                    "2de92c6f592b0275 4a7484aa6ea6e483 5cb0a9dcbd41fbd4 76f988da831153b5 " +
                    "983e5152ee66dfab a831c66d2db43210 b00327c898fb213f bf597fc7beef0ee4 " +
                    "c6e00bf33da88fc2 d5a79147930aa725 06ca6351e003826f 142929670a0e6e70 " +
                    "27b70a8546d22ffc 2e1b21385c26c926 4d2c6dfc5ac42aed 53380d139d95b3df " +
                    "650a73548baf63de 766a0abb3c77b2a8 81c2c92e47edaee6 92722c851482353b " +
                    "a2bfe8a14cf10364 a81a664bbc423001 c24b8b70d0f89791 c76c51a30654be30 " +
                    "d192e819d6ef5218 d69906245565a910 f40e35855771202a 106aa07032bbd1b8 " +
                    "19a4c116b8d2d0c8 1e376c085141ab53 2748774cdf8eeb99 34b0bcb5e19b48a8 " +
                    "391c0cb3c5c95a63 4ed8aa4ae3418acb 5b9cca4f7763e373 682e6ff3d6b2b8a3 " +
                    "748f82ee5defb2fc 78a5636f43172f60 84c87814a1f0ab72 8cc702081a6439ec " +
                    "90befffa23631e28 a4506cebde82bde9 bef9a3f7b2c67915 c67178f2e372532b " +
                    "ca273eceea26619c d186b8c721c0c207 eada7dd6cde0eb1e f57d4f7fee6ed178 " +
                    "06f067aa72176fba 0a637dc5a2c898a6 113f9804bef90dae 1b710b35131c471b " +
                    "28db77f523047d84 32caab7b40c72493 3c9ebe0a15c9bebc 431d67c49c100d4c " +
                    "4cc5d4becb3e42b6 597f299cfc657e2a 5fcb6fab3ad6faec 6c44198c4a475817",
            )

        /** Parses space-separated hex words; keeps the constant tables auditable. */
        fun hexInts(text: String): IntArray =
            text
                .trim()
                .split(Regex("\\s+"))
                .map { it.toLong(16).toInt() }
                .toIntArray()

        fun hexLongs(text: String): LongArray =
            text
                .trim()
                .split(Regex("\\s+"))
                .map { it.toULong(16).toLong() }
                .toLongArray()
    }
}

/** One-shot hashes, MACs, key derivation, checksums and digest encodings. */
public object RotCrypto {
    public fun digest(
        algorithm: RotDigestAlgorithm,
        bytes: ByteArray,
    ): ByteArray = RotDigest(algorithm).update(bytes).digest()

    public fun digestHex(
        algorithm: RotDigestAlgorithm,
        text: String,
    ): String = RotDigest(algorithm).update(text).digestHex()

    public fun sha256(bytes: ByteArray): ByteArray = digest(RotDigestAlgorithm.SHA256, bytes)

    public fun sha256Hex(text: String): String = digestHex(RotDigestAlgorithm.SHA256, text)

    public fun sha512Hex(text: String): String = digestHex(RotDigestAlgorithm.SHA512, text)

    /** HMAC with [algorithm]; keys longer than the block size are hashed first. */
    public fun hmac(
        algorithm: RotDigestAlgorithm,
        key: ByteArray,
        message: ByteArray,
    ): ByteArray {
        val blockSize = algorithm.blockSize
        val effectiveKey = if (key.size > blockSize) digest(algorithm, key) else key
        val innerPad =
            ByteArray(blockSize) { i ->
                ((if (i < effectiveKey.size) effectiveKey[i].toInt() else 0) xor 0x36).toByte()
            }
        val outerPad =
            ByteArray(blockSize) { i ->
                ((if (i < effectiveKey.size) effectiveKey[i].toInt() else 0) xor 0x5C).toByte()
            }
        val inner = RotDigest(algorithm).update(innerPad).update(message).digest()
        return RotDigest(algorithm).update(outerPad).update(inner).digest()
    }

    public fun hmacHex(
        algorithm: RotDigestAlgorithm,
        key: String,
        message: String,
    ): String =
        hexEncode(
            hmac(
                algorithm,
                key.toByteArray(Charsets.UTF_8),
                message.toByteArray(Charsets.UTF_8),
            ),
        )

    /**
     * HKDF extract-then-expand. [salt] may be empty (a zero salt of hash
     * length is used, per RFC 5869); [info] binds the output to a context.
     */
    public fun hkdf(
        algorithm: RotDigestAlgorithm,
        inputKeyMaterial: ByteArray,
        salt: ByteArray,
        info: ByteArray,
        length: Int,
    ): ByteArray {
        require(length in 1..255 * algorithm.outputSize) { "HKDF length out of range" }
        val effectiveSalt = if (salt.isEmpty()) ByteArray(algorithm.outputSize) else salt
        val pseudoRandomKey = hmac(algorithm, effectiveSalt, inputKeyMaterial)
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var written = 0
        var counter = 1
        while (written < length) {
            previous = hmac(algorithm, pseudoRandomKey, previous + info + byteArrayOf(counter.toByte()))
            val take = minOf(previous.size, length - written)
            previous.copyInto(out, written, 0, take)
            written += take
            counter++
        }
        return out
    }

    /** PBKDF2 with HMAC-[algorithm] as the pseudorandom function. */
    public fun pbkdf2(
        algorithm: RotDigestAlgorithm,
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        keyLength: Int,
    ): ByteArray {
        require(iterations >= 1) { "PBKDF2 needs at least one iteration" }
        require(keyLength >= 1) { "PBKDF2 key length must be positive" }
        val out = ByteArray(keyLength)
        var written = 0
        var blockIndex = 1
        while (written < keyLength) {
            val blockSalt =
                salt +
                    byteArrayOf(
                        (blockIndex ushr 24).toByte(),
                        (blockIndex ushr 16).toByte(),
                        (blockIndex ushr 8).toByte(),
                        blockIndex.toByte(),
                    )
            var u = hmac(algorithm, password, blockSalt)
            val block = u.copyOf()
            repeat(iterations - 1) {
                u = hmac(algorithm, password, u)
                for (i in block.indices) block[i] = (block[i].toInt() xor u[i].toInt()).toByte()
            }
            val take = minOf(block.size, keyLength - written)
            block.copyInto(out, written, 0, take)
            written += take
            blockIndex++
        }
        return out
    }

    /**
     * Equality without early exit, for comparing MACs and digests. The length
     * difference is folded in, but lengths themselves are not secret here.
     */
    public fun constantTimeEquals(
        left: ByteArray,
        right: ByteArray,
    ): Boolean {
        var difference = left.size xor right.size
        val common = minOf(left.size, right.size)
        for (i in 0 until common) {
            difference = difference or (left[i].toInt() xor right[i].toInt())
        }
        return difference == 0
    }

    /** CRC-32 (IEEE 802.3 polynomial, as in ZIP and PNG), unsigned result. */
    public fun crc32(bytes: ByteArray): Long = crc(bytes, CRC32_TABLE)

    /** CRC-32C (Castagnoli polynomial, as in iSCSI and ext4), unsigned result. */
    public fun crc32c(bytes: ByteArray): Long = crc(bytes, CRC32C_TABLE)

    private fun crc(
        bytes: ByteArray,
        table: IntArray,
    ): Long {
        var crc = -1
        for (byte in bytes) {
            crc = (crc ushr 8) xor table[(crc xor byte.toInt()) and 0xFF]
        }
        return (crc xor -1).toLong() and 0xFFFFFFFFL
    }

    /** Adler-32 checksum (RFC 1950), unsigned result. */
    public fun adler32(bytes: ByteArray): Long {
        var a = 1
        var b = 0
        for (byte in bytes) {
            a = (a + (byte.toInt() and 0xFF)) % 65521
            b = (b + a) % 65521
        }
        return (b.toLong() shl 16) or a.toLong()
    }

    /** FNV-1a 64-bit; fast non-cryptographic hash for tables and change checks. */
    public fun fnv1a64(bytes: ByteArray): Long {
        var hash = -3750763034362895579L
        for (byte in bytes) {
            hash = hash xor (byte.toLong() and 0xFF)
            hash *= 1099511628211L
        }
        return hash
    }

    public fun fnv1a64(text: String): Long = fnv1a64(text.toByteArray(Charsets.UTF_8))

    public fun hexEncode(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(digits[value ushr 4]).append(digits[value and 0xF])
        }
        return out.toString()
    }

    /** Strict hex decoding: even length, hex digits only, optional `0x` prefix. */
    public fun hexDecode(text: String): ByteArray? {
        val body = if (text.startsWith("0x") || text.startsWith("0X")) text.substring(2) else text
        if (body.length % 2 != 0) return null
        val out = ByteArray(body.length / 2)
        for (i in out.indices) {
            val high = hexDigit(body[i * 2]) ?: return null
            val low = hexDigit(body[i * 2 + 1]) ?: return null
            out[i] = ((high shl 4) or low).toByte()
        }
        return out
    }

    private fun hexDigit(char: Char): Int? =
        when (char) {
            in '0'..'9' -> char - '0'
            in 'a'..'f' -> char - 'a' + 10
            in 'A'..'F' -> char - 'A' + 10
            else -> null
        }

    /** Base32 (RFC 4648, uppercase alphabet, `=` padding). */
    public fun base32Encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder()
        var index = 0
        while (index < bytes.size) {
            val chunk = minOf(5, bytes.size - index)
            var bits = 0L
            for (i in 0 until 5) {
                bits = (bits shl 8) or if (i < chunk) (bytes[index + i].toLong() and 0xFF) else 0L
            }
            val chars =
                when (chunk) {
                    1 -> 2
                    2 -> 4
                    3 -> 5
                    4 -> 7
                    else -> 8
                }
            for (i in 0 until 8) {
                if (i < chars) {
                    out.append(BASE32_ALPHABET[((bits ushr (35 - 5 * i)) and 0x1F).toInt()])
                } else {
                    out.append('=')
                }
            }
            index += chunk
        }
        return out.toString()
    }

    /** Base32 decoding; case-insensitive, padding optional, null on bad input. */
    public fun base32Decode(text: String): ByteArray? {
        val body = text.trimEnd('=').uppercase()
        if (body.isEmpty()) return ByteArray(0)
        val out = mutableListOf<Byte>()
        var index = 0
        while (index < body.length) {
            val chunk = minOf(8, body.length - index)
            val byteCount =
                when (chunk) {
                    2 -> 1
                    4 -> 2
                    5 -> 3
                    7 -> 4
                    8 -> 5
                    else -> return null
                }
            var bits = 0L
            for (i in 0 until 8) {
                val value =
                    if (i < chunk) {
                        BASE32_ALPHABET.indexOf(body[index + i]).also { if (it < 0) return null }
                    } else {
                        0
                    }
                bits = (bits shl 5) or value.toLong()
            }
            for (i in 0 until byteCount) {
                out += ((bits ushr (32 - 8 * i)) and 0xFF).toByte()
            }
            index += chunk
        }
        return ByteArray(out.size) { out[it] }
    }

    /** Base58 (Bitcoin alphabet); leading zero bytes become leading `1`s. */
    public fun base58Encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        var leadingZeros = 0
        while (leadingZeros < bytes.size && bytes[leadingZeros].toInt() == 0) leadingZeros++
        if (leadingZeros == bytes.size) return "1".repeat(bytes.size)
        val digits = mutableListOf<Int>()
        for (byte in bytes) {
            var carry = byte.toInt() and 0xFF
            for (i in digits.indices) {
                carry += digits[i] shl 8
                digits[i] = carry % 58
                carry /= 58
            }
            while (carry > 0) {
                digits += carry % 58
                carry /= 58
            }
        }
        val out = StringBuilder()
        repeat(leadingZeros) { out.append('1') }
        for (i in digits.indices.reversed()) out.append(BASE58_ALPHABET[digits[i]])
        return out.toString()
    }

    public fun base58Decode(text: String): ByteArray? {
        if (text.isEmpty()) return ByteArray(0)
        var leadingOnes = 0
        while (leadingOnes < text.length && text[leadingOnes] == '1') leadingOnes++
        val bytes = mutableListOf<Int>()
        for (char in text) {
            val value = BASE58_ALPHABET.indexOf(char)
            if (value < 0) return null
            var carry = value
            for (i in bytes.indices) {
                carry += bytes[i] * 58
                bytes[i] = carry and 0xFF
                carry = carry ushr 8
            }
            while (carry > 0) {
                bytes += carry and 0xFF
                carry = carry ushr 8
            }
        }
        val body = bytes.reversed()
        val out = ByteArray(leadingOnes + body.size)
        body.forEachIndexed { index, value -> out[leadingOnes + index] = value.toByte() }
        return out
    }

    /**
     * Digest of a script value's canonical debug form. Equal values (including
     * map key order as inserted) digest equally; functions digest by name and
     * captures, matching [RotValues.deepEquals].
     */
    public fun digestValue(
        algorithm: RotDigestAlgorithm,
        value: RotValue,
    ): ByteArray = digest(algorithm, RotValues.debug(value).toByteArray(Charsets.UTF_8))

    public fun digestValueHex(
        algorithm: RotDigestAlgorithm,
        value: RotValue,
    ): String = hexEncode(digestValue(algorithm, value))

    private const val BASE32_ALPHABET: String = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val BASE58_ALPHABET: String = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

    private val CRC32_TABLE: IntArray = buildCrcTable(0xEDB88320.toInt())
    private val CRC32C_TABLE: IntArray = buildCrcTable(0x82F63B78.toInt())

    private fun buildCrcTable(polynomial: Int): IntArray =
        IntArray(256) { index ->
            var crc = index
            repeat(8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor polynomial else crc ushr 1
            }
            crc
        }
}

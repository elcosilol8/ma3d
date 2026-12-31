package dev.ma3d.assets

/**
 * Checksums and digests implemented from their specifications, with no
 * dependency on java.security so cooked assets hash identically everywhere:
 * CRC-32 (IEEE), CRC-32C (Castagnoli), Adler-32, FNV-1a 32/64, MurmurHash3
 * x64 128, xxHash64, SHA-1, SHA-256 and MD5.
 */
public object Checksums {
    private val CRC32_TABLE: IntArray = buildCrcTable(0xEDB88320.toInt())
    private val CRC32C_TABLE: IntArray = buildCrcTable(0x82F63B78.toInt())

    private fun buildCrcTable(polynomial: Int): IntArray {
        val table = IntArray(256)
        for (i in 0 until 256) {
            var crc = i
            repeat(8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor polynomial else crc ushr 1
            }
            table[i] = crc
        }
        return table
    }

    public fun crc32(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): Int {
        var crc = -1
        for (i in offset until offset + length) {
            crc = CRC32_TABLE[(crc xor bytes[i].toInt()) and 0xFF] xor (crc ushr 8)
        }
        return crc xor -1
    }

    public fun crc32c(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): Int {
        var crc = -1
        for (i in offset until offset + length) {
            crc = CRC32C_TABLE[(crc xor bytes[i].toInt()) and 0xFF] xor (crc ushr 8)
        }
        return crc xor -1
    }

    /** CRC-16/CCITT-FALSE (poly 0x1021, init 0xFFFF). */
    public fun crc16Ccitt(bytes: ByteArray): Int {
        var crc = 0xFFFF
        for (byte in bytes) {
            crc = crc xor ((byte.toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) (crc shl 1) xor 0x1021 else crc shl 1
                crc = crc and 0xFFFF
            }
        }
        return crc
    }

    /** CRC-16/ARC (poly 0x8005 reflected, init 0). */
    public fun crc16Arc(bytes: ByteArray): Int {
        var crc = 0
        for (byte in bytes) {
            crc = crc xor (byte.toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        return crc and 0xFFFF
    }

    public fun adler32(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ): Int {
        var a = 1
        var b = 0
        for (i in offset until offset + length) {
            a = (a + (bytes[i].toInt() and 0xFF)) % 65521
            b = (b + a) % 65521
        }
        return (b shl 16) or a
    }

    public fun fnv1a32(bytes: ByteArray): Int {
        var hash = -375076303 // 0x811C9DC5 as signed
        hash = 0x811C9DC5.toInt()
        for (byte in bytes) {
            hash = hash xor (byte.toInt() and 0xFF)
            hash *= 0x01000193
        }
        return hash
    }

    public fun fnv1a64(bytes: ByteArray): Long {
        var hash = -3750763034362895579L
        for (byte in bytes) {
            hash = hash xor (byte.toInt() and 0xFF).toLong()
            hash *= 1099511628211L
        }
        return hash
    }

    public fun fnv164(bytes: ByteArray): Long {
        var hash = -3750763034362895579L
        for (byte in bytes) {
            hash *= 1099511628211L
            hash = hash xor (byte.toInt() and 0xFF).toLong()
        }
        return hash
    }

    private fun readLongLittleEndian(
        bytes: ByteArray,
        offset: Int,
    ): Long {
        var result = 0L
        for (i in 7 downTo 0) {
            result = (result shl 8) or (bytes[offset + i].toLong() and 0xFF)
        }
        return result
    }

    private fun rotateLeft(
        value: Long,
        bits: Int,
    ): Long = (value shl bits) or (value ushr (64 - bits))

    /** MurmurHash3 x64 128-bit; returns (h1, h2). */
    public fun murmur3x64128(
        bytes: ByteArray,
        seed: Int = 0,
    ): Pair<Long, Long> {
        var h1 = seed.toLong()
        var h2 = seed.toLong()
        val c1 = -8663945395140668459L
        val c2 = 5545529020109919103L
        val blockCount = bytes.size / 16
        for (block in 0 until blockCount) {
            var k1 = readLongLittleEndian(bytes, block * 16)
            var k2 = readLongLittleEndian(bytes, block * 16 + 8)
            k1 *= c1
            k1 = rotateLeft(k1, 31)
            k1 *= c2
            h1 = h1 xor k1
            h1 = rotateLeft(h1, 27)
            h1 += h2
            h1 = h1 * 5 + 0x52DCE729
            k2 *= c2
            k2 = rotateLeft(k2, 33)
            k2 *= c1
            h2 = h2 xor k2
            h2 = rotateLeft(h2, 31)
            h2 += h1
            h2 = h2 * 5 + 0x38495AB5
        }
        val tailStart = blockCount * 16
        var k1 = 0L
        var k2 = 0L
        val remaining = bytes.size - tailStart
        for (i in remaining - 1 downTo 0) {
            val byte = bytes[tailStart + i].toLong() and 0xFF
            if (i >= 8) {
                k2 = k2 xor (byte shl (8 * (i - 8)))
            } else {
                k1 = k1 xor (byte shl (8 * i))
            }
        }
        if (remaining > 8) {
            k2 *= c2
            k2 = rotateLeft(k2, 33)
            k2 *= c1
            h2 = h2 xor k2
        }
        if (remaining > 0) {
            k1 *= c1
            k1 = rotateLeft(k1, 31)
            k1 *= c2
            h1 = h1 xor k1
        }
        h1 = h1 xor bytes.size.toLong()
        h2 = h2 xor bytes.size.toLong()
        h1 += h2
        h2 += h1
        h1 = fmix64(h1)
        h2 = fmix64(h2)
        h1 += h2
        h2 += h1
        return h1 to h2
    }

    private fun fmix64(value: Long): Long {
        var k = value
        k = k xor (k ushr 33)
        k *= -49064778989728563L
        k = k xor (k ushr 33)
        k *= -4265267296055464877L
        k = k xor (k ushr 33)
        return k
    }

    /** xxHash64 with the given seed. */
    public fun xxHash64(
        bytes: ByteArray,
        seed: Long = 0L,
    ): Long {
        val prime1 = -7046029288634856825L
        val prime2 = -4417276706812531889L
        val prime3 = 1609587929392839161L
        val prime4 = -8796714831421723037L
        val prime5 = 2870177450012600261L
        val length = bytes.size
        var index = 0
        var hash: Long
        if (length >= 32) {
            var v1 = seed + prime1 + prime2
            var v2 = seed + prime2
            var v3 = seed
            var v4 = seed - prime1
            val limit = length - 32
            while (index <= limit) {
                v1 = roundXx(v1, readLongLittleEndian(bytes, index), prime1, prime2)
                v2 = roundXx(v2, readLongLittleEndian(bytes, index + 8), prime1, prime2)
                v3 = roundXx(v3, readLongLittleEndian(bytes, index + 16), prime1, prime2)
                v4 = roundXx(v4, readLongLittleEndian(bytes, index + 24), prime1, prime2)
                index += 32
            }
            hash = rotateLeft(v1, 1) + rotateLeft(v2, 7) + rotateLeft(v3, 12) + rotateLeft(v4, 18)
            hash = mergeRoundXx(hash, v1, prime1, prime2)
            hash = mergeRoundXx(hash, v2, prime1, prime2)
            hash = mergeRoundXx(hash, v3, prime1, prime2)
            hash = mergeRoundXx(hash, v4, prime1, prime2)
        } else {
            hash = seed + prime5
        }
        hash += length.toLong()
        while (index + 8 <= length) {
            val k = roundXx(0L, readLongLittleEndian(bytes, index), prime1, prime2)
            hash = hash xor k
            hash = rotateLeft(hash, 27) * prime1 + prime4
            index += 8
        }
        if (index + 4 <= length) {
            var intValue = 0L
            for (i in 3 downTo 0) {
                intValue = (intValue shl 8) or (bytes[index + i].toLong() and 0xFF)
            }
            hash = hash xor (intValue * prime1)
            hash = rotateLeft(hash, 23) * prime2 + prime3
            index += 4
        }
        while (index < length) {
            hash = hash xor ((bytes[index].toLong() and 0xFF) * prime5)
            hash = rotateLeft(hash, 11) * prime1
            index++
        }
        hash = hash xor (hash ushr 33)
        hash *= prime2
        hash = hash xor (hash ushr 29)
        hash *= prime3
        hash = hash xor (hash ushr 32)
        return hash
    }

    private fun roundXx(
        accumulator: Long,
        input: Long,
        prime1: Long,
        prime2: Long,
    ): Long {
        var result = accumulator + input * prime2
        result = rotateLeft(result, 31)
        result *= prime1
        return result
    }

    private fun mergeRoundXx(
        hash: Long,
        value: Long,
        prime1: Long,
        prime2: Long,
    ): Long {
        val merged = roundXx(0L, value, prime1, prime2)
        val prime4 = -8796714831421723037L
        return (hash xor merged) * prime1 + prime4
    }
}

/** Incremental CRC-32 for streaming data. */
public class Crc32 {
    private var crc: Int = -1

    public fun update(
        bytes: ByteArray,
        offset: Int = 0,
        length: Int = bytes.size - offset,
    ) {
        for (i in offset until offset + length) {
            crc = crc xor (bytes[i].toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor 0xEDB88320.toInt() else crc ushr 1
            }
        }
    }

    public fun update(byte: Int) {
        crc = crc xor (byte and 0xFF)
        repeat(8) {
            crc = if (crc and 1 != 0) (crc ushr 1) xor 0xEDB88320.toInt() else crc ushr 1
        }
    }

    public fun value(): Int = crc xor -1

    public fun reset() {
        crc = -1
    }
}

/** SHA-256 (FIPS 180-4), implemented from the specification. */
public object Sha256 {
    private val K: IntArray =
        intArrayOf(
            0x428a2f98,
            0x71374491,
            0xb5c0fbcf.toInt(),
            0xe9b5dba5.toInt(),
            0x3956c25b,
            0x59f111f1,
            0x923f82a4.toInt(),
            0xab1c5ed5.toInt(),
            0xd807aa98.toInt(),
            0x12835b01,
            0x243185be,
            0x550c7dc3,
            0x72be5d74,
            0x80deb1fe.toInt(),
            0x9bdc06a7.toInt(),
            0xc19bf174.toInt(),
            0xe49b69c1.toInt(),
            0xefbe4786.toInt(),
            0x0fc19dc6,
            0x240ca1cc,
            0x2de92c6f,
            0x4a7484aa,
            0x5cb0a9dc,
            0x76f988da,
            0x983e5152.toInt(),
            0xa831c66d.toInt(),
            0xb00327c8.toInt(),
            0xbf597fc7.toInt(),
            0xc6e00bf3.toInt(),
            0xd5a79147.toInt(),
            0x06ca6351,
            0x14292967,
            0x27b70a85,
            0x2e1b2138,
            0x4d2c6dfc,
            0x53380d13,
            0x650a7354,
            0x766a0abb,
            0x81c2c92e.toInt(),
            0x92722c85.toInt(),
            0xa2bfe8a1.toInt(),
            0xa81a664b.toInt(),
            0xc24b8b70.toInt(),
            0xc76c51a3.toInt(),
            0xd192e819.toInt(),
            0xd6990624.toInt(),
            0xf40e3585.toInt(),
            0x106aa070,
            0x19a4c116,
            0x1e376c08,
            0x2748774c,
            0x34b0bcb5,
            0x391c0cb3,
            0x4ed8aa4a,
            0x5b9cca4f,
            0x682e6ff3,
            0x748f82ee,
            0x78a5636f,
            0x84c87814.toInt(),
            0x8cc70208.toInt(),
            0x90befffa.toInt(),
            0xa4506ceb.toInt(),
            0xbef9a3f7.toInt(),
            0xc67178f2.toInt(),
        )

    public fun digest(bytes: ByteArray): ByteArray {
        val hash =
            intArrayOf(
                0x6a09e667,
                0xbb67ae85.toInt(),
                0x3c6ef372,
                0xa54ff53a.toInt(),
                0x510e527f,
                0x9b05688c.toInt(),
                0x1f83d9ab,
                0x5be0cd19,
            )
        val padded = padMessage(bytes, littleEndianLength = false)
        val w = IntArray(64)
        for (blockStart in padded.indices step 64) {
            for (i in 0 until 16) {
                val offset = blockStart + i * 4
                w[i] = ((padded[offset].toInt() and 0xFF) shl 24) or
                    ((padded[offset + 1].toInt() and 0xFF) shl 16) or
                    ((padded[offset + 2].toInt() and 0xFF) shl 8) or
                    (padded[offset + 3].toInt() and 0xFF)
            }
            for (i in 16 until 64) {
                val s0 = rotateRight(w[i - 15], 7) xor rotateRight(w[i - 15], 18) xor (w[i - 15] ushr 3)
                val s1 = rotateRight(w[i - 2], 17) xor rotateRight(w[i - 2], 19) xor (w[i - 2] ushr 10)
                w[i] = w[i - 16] + s0 + w[i - 7] + s1
            }
            var a = hash[0]
            var b = hash[1]
            var c = hash[2]
            var d = hash[3]
            var e = hash[4]
            var f = hash[5]
            var g = hash[6]
            var h = hash[7]
            for (i in 0 until 64) {
                val s1 = rotateRight(e, 6) xor rotateRight(e, 11) xor rotateRight(e, 25)
                val ch = (e and f) xor (e.inv() and g)
                val temp1 = h + s1 + ch + K[i] + w[i]
                val s0 = rotateRight(a, 2) xor rotateRight(a, 13) xor rotateRight(a, 22)
                val maj = (a and b) xor (a and c) xor (b and c)
                val temp2 = s0 + maj
                h = g
                g = f
                f = e
                e = d + temp1
                d = c
                c = b
                b = a
                a = temp1 + temp2
            }
            hash[0] += a
            hash[1] += b
            hash[2] += c
            hash[3] += d
            hash[4] += e
            hash[5] += f
            hash[6] += g
            hash[7] += h
        }
        val result = ByteArray(32)
        for (i in 0 until 8) {
            result[i * 4] = (hash[i] ushr 24).toByte()
            result[i * 4 + 1] = (hash[i] ushr 16).toByte()
            result[i * 4 + 2] = (hash[i] ushr 8).toByte()
            result[i * 4 + 3] = hash[i].toByte()
        }
        return result
    }

    public fun hexDigest(bytes: ByteArray): String = Encodings.hexEncode(digest(bytes))

    public fun hexDigest(text: String): String = hexDigest(text.encodeToByteArray())

    internal fun rotateRight(
        value: Int,
        bits: Int,
    ): Int = (value ushr bits) or (value shl (32 - bits))

    internal fun padMessage(
        bytes: ByteArray,
        littleEndianLength: Boolean,
    ): ByteArray {
        val bitLength = bytes.size.toLong() * 8
        val paddedSize = ((bytes.size + 9 + 63) / 64) * 64
        val padded = ByteArray(paddedSize)
        bytes.copyInto(padded)
        padded[bytes.size] = 0x80.toByte()
        for (i in 0 until 8) {
            val shift = if (littleEndianLength) i * 8 else (7 - i) * 8
            padded[paddedSize - 8 + i] = (bitLength ushr shift).toByte()
        }
        return padded
    }
}

/** SHA-1 (FIPS 180-4). Needed for UUIDv5 and legacy asset verification. */
public object Sha1 {
    public fun digest(bytes: ByteArray): ByteArray {
        var h0 = 0x67452301
        var h1 = 0xEFCDAB89.toInt()
        var h2 = 0x98BADCFE.toInt()
        var h3 = 0x10325476
        var h4 = 0xC3D2E1F0.toInt()
        val padded = Sha256.padMessage(bytes, littleEndianLength = false)
        val w = IntArray(80)
        for (blockStart in padded.indices step 64) {
            for (i in 0 until 16) {
                val offset = blockStart + i * 4
                w[i] = ((padded[offset].toInt() and 0xFF) shl 24) or
                    ((padded[offset + 1].toInt() and 0xFF) shl 16) or
                    ((padded[offset + 2].toInt() and 0xFF) shl 8) or
                    (padded[offset + 3].toInt() and 0xFF)
            }
            for (i in 16 until 80) {
                val value = w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]
                w[i] = (value shl 1) or (value ushr 31)
            }
            var a = h0
            var b = h1
            var c = h2
            var d = h3
            var e = h4
            for (i in 0 until 80) {
                val f: Int
                val k: Int
                when {
                    i < 20 -> {
                        f = (b and c) or (b.inv() and d)
                        k = 0x5A827999
                    }
                    i < 40 -> {
                        f = b xor c xor d
                        k = 0x6ED9EBA1
                    }
                    i < 60 -> {
                        f = (b and c) or (b and d) or (c and d)
                        k = 0x8F1BBCDC.toInt()
                    }
                    else -> {
                        f = b xor c xor d
                        k = 0xCA62C1D6.toInt()
                    }
                }
                val temp = ((a shl 5) or (a ushr 27)) + f + e + k + w[i]
                e = d
                d = c
                c = (b shl 30) or (b ushr 2)
                b = a
                a = temp
            }
            h0 += a
            h1 += b
            h2 += c
            h3 += d
            h4 += e
        }
        val result = ByteArray(20)
        val hash = intArrayOf(h0, h1, h2, h3, h4)
        for (i in 0 until 5) {
            result[i * 4] = (hash[i] ushr 24).toByte()
            result[i * 4 + 1] = (hash[i] ushr 16).toByte()
            result[i * 4 + 2] = (hash[i] ushr 8).toByte()
            result[i * 4 + 3] = hash[i].toByte()
        }
        return result
    }

    public fun hexDigest(bytes: ByteArray): String = Encodings.hexEncode(digest(bytes))
}

/** MD5 (RFC 1321). Legacy verification only; not for security. */
public object Md5 {
    private val S: IntArray =
        intArrayOf(
            7,
            12,
            17,
            22,
            7,
            12,
            17,
            22,
            7,
            12,
            17,
            22,
            7,
            12,
            17,
            22,
            5,
            9,
            14,
            20,
            5,
            9,
            14,
            20,
            5,
            9,
            14,
            20,
            5,
            9,
            14,
            20,
            4,
            11,
            16,
            23,
            4,
            11,
            16,
            23,
            4,
            11,
            16,
            23,
            4,
            11,
            16,
            23,
            6,
            10,
            15,
            21,
            6,
            10,
            15,
            21,
            6,
            10,
            15,
            21,
            6,
            10,
            15,
            21,
        )

    private val K: IntArray =
        IntArray(64) { i ->
            val value = kotlin.math.abs(kotlin.math.sin(i + 1.0)) * 4294967296.0
            value.toLong().toInt()
        }

    public fun digest(bytes: ByteArray): ByteArray {
        var a0 = 0x67452301
        var b0 = 0xEFCDAB89.toInt()
        var c0 = 0x98BADCFE.toInt()
        var d0 = 0x10325476
        val padded = Sha256.padMessage(bytes, littleEndianLength = true)
        for (blockStart in padded.indices step 64) {
            val m =
                IntArray(16) { i ->
                    val offset = blockStart + i * 4
                    (padded[offset].toInt() and 0xFF) or
                        ((padded[offset + 1].toInt() and 0xFF) shl 8) or
                        ((padded[offset + 2].toInt() and 0xFF) shl 16) or
                        ((padded[offset + 3].toInt() and 0xFF) shl 24)
                }
            var a = a0
            var b = b0
            var c = c0
            var d = d0
            for (i in 0 until 64) {
                val f: Int
                val g: Int
                when {
                    i < 16 -> {
                        f = (b and c) or (b.inv() and d)
                        g = i
                    }
                    i < 32 -> {
                        f = (d and b) or (d.inv() and c)
                        g = (5 * i + 1) % 16
                    }
                    i < 48 -> {
                        f = b xor c xor d
                        g = (3 * i + 5) % 16
                    }
                    else -> {
                        f = c xor (b or d.inv())
                        g = (7 * i) % 16
                    }
                }
                val temp = d
                d = c
                c = b
                val sum = a + f + K[i] + m[g]
                b += (sum shl S[i]) or (sum ushr (32 - S[i]))
                a = temp
            }
            a0 += a
            b0 += b
            c0 += c
            d0 += d
        }
        val result = ByteArray(16)
        val hash = intArrayOf(a0, b0, c0, d0)
        for (i in 0 until 4) {
            result[i * 4] = hash[i].toByte()
            result[i * 4 + 1] = (hash[i] ushr 8).toByte()
            result[i * 4 + 2] = (hash[i] ushr 16).toByte()
            result[i * 4 + 3] = (hash[i] ushr 24).toByte()
        }
        return result
    }

    public fun hexDigest(bytes: ByteArray): String = Encodings.hexEncode(digest(bytes))
}

/** HMAC-SHA256 (RFC 2104) for signed asset manifests. */
public object HmacSha256 {
    public fun mac(
        key: ByteArray,
        message: ByteArray,
    ): ByteArray {
        val blockSize = 64
        val normalizedKey = if (key.size > blockSize) Sha256.digest(key) else key
        val innerPad =
            ByteArray(blockSize) { index ->
                val keyByte = if (index < normalizedKey.size) normalizedKey[index].toInt() else 0
                (keyByte xor 0x36).toByte()
            }
        val outerPad =
            ByteArray(blockSize) { index ->
                val keyByte = if (index < normalizedKey.size) normalizedKey[index].toInt() else 0
                (keyByte xor 0x5C).toByte()
            }
        val innerHash = Sha256.digest(innerPad + message)
        return Sha256.digest(outerPad + innerHash)
    }

    public fun hexMac(
        key: ByteArray,
        message: ByteArray,
    ): String = Encodings.hexEncode(mac(key, message))

    /** Constant-time comparison for MAC verification. */
    public fun verify(
        key: ByteArray,
        message: ByteArray,
        expected: ByteArray,
    ): Boolean {
        val actual = mac(key, message)
        if (actual.size != expected.size) return false
        var difference = 0
        for (i in actual.indices) {
            difference = difference or (actual[i].toInt() xor expected[i].toInt())
        }
        return difference == 0
    }
}

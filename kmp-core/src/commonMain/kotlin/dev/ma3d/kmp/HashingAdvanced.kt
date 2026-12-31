package dev.ma3d.kmp

// Cryptographic and high-throughput hashing in pure common code: identical
// digests on every target, no platform crypto provider required. SHA-256 is
// here for content addressing (asset ids, save integrity, replay checksums),
// not as a substitute for a vetted TLS/secret-handling stack.

/**
 * Incremental SHA-256 (FIPS 180-4). Feed bytes with [update], read the digest
 * with [digest]; [digest] does not reset the state, call [reset] to reuse.
 */
public class Sha256 {
    private val state: IntArray = INITIAL.copyOf()
    private val block: ByteArray = ByteArray(64)
    private var blockLength: Int = 0
    private var totalLength: Long = 0L

    public fun reset() {
        INITIAL.copyInto(state)
        blockLength = 0
        totalLength = 0L
    }

    public fun update(bytes: ByteArray) {
        update(bytes, 0, bytes.size)
    }

    public fun update(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        require(offset >= 0 && length >= 0 && offset + length <= bytes.size) { "range out of bounds" }
        totalLength += length
        var i = offset
        val end = offset + length
        if (blockLength > 0) {
            while (blockLength < 64 && i < end) {
                block[blockLength++] = bytes[i++]
            }
            if (blockLength == 64) {
                compress(block, 0)
                blockLength = 0
            }
        }
        while (i + 64 <= end) {
            compress(bytes, i)
            i += 64
        }
        while (i < end) {
            block[blockLength++] = bytes[i++]
        }
    }

    public fun updateByte(value: Int) {
        update(byteArrayOf(value.toByte()))
    }

    /** 32-byte digest of everything fed so far; the hasher stays usable. */
    public fun digest(): ByteArray {
        val savedState = state.copyOf()
        val savedBlock = block.copyOf()
        val savedBlockLength = blockLength
        val savedTotal = totalLength
        // Padding: 0x80, zeros, then the bit length as 64-bit big-endian.
        val bitLength = totalLength * 8
        update(byteArrayOf(0x80.toByte()))
        while (blockLength != 56) {
            update(byteArrayOf(0))
        }
        val lengthBytes = ByteArray(8)
        for (i in 0..7) {
            lengthBytes[i] = (bitLength ushr (56 - i * 8)).toByte()
        }
        update(lengthBytes)
        val out = ByteArray(32)
        for (i in 0..7) {
            out[i * 4] = (state[i] ushr 24).toByte()
            out[i * 4 + 1] = (state[i] ushr 16).toByte()
            out[i * 4 + 2] = (state[i] ushr 8).toByte()
            out[i * 4 + 3] = state[i].toByte()
        }
        savedState.copyInto(state)
        savedBlock.copyInto(block)
        blockLength = savedBlockLength
        totalLength = savedTotal
        return out
    }

    public fun digestHex(): String = HexCodec.encode(digest())

    private fun compress(
        data: ByteArray,
        offset: Int,
    ) {
        val w = IntArray(64)
        for (i in 0..15) {
            val j = offset + i * 4
            w[i] = ((data[j].toInt() and 0xFF) shl 24) or
                ((data[j + 1].toInt() and 0xFF) shl 16) or
                ((data[j + 2].toInt() and 0xFF) shl 8) or
                (data[j + 3].toInt() and 0xFF)
        }
        for (i in 16..63) {
            val s0 = w[i - 15].rotateRight(7) xor w[i - 15].rotateRight(18) xor (w[i - 15] ushr 3)
            val s1 = w[i - 2].rotateRight(17) xor w[i - 2].rotateRight(19) xor (w[i - 2] ushr 10)
            w[i] = w[i - 16] + s0 + w[i - 7] + s1
        }
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        for (i in 0..63) {
            val sum1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val choose = (e and f) xor (e.inv() and g)
            val temp1 = h + sum1 + choose + K[i] + w[i]
            val sum0 = a.rotateRight(2) xor a.rotateRight(13) xor a.rotateRight(22)
            val majority = (a and b) xor (a and c) xor (b and c)
            val temp2 = sum0 + majority
            h = g
            g = f
            f = e
            e = d + temp1
            d = c
            c = b
            b = a
            a = temp1 + temp2
        }
        state[0] += a
        state[1] += b
        state[2] += c
        state[3] += d
        state[4] += e
        state[5] += f
        state[6] += g
        state[7] += h
    }

    public companion object {
        private val INITIAL: IntArray =
            intArrayOf(
                0x6a09e667,
                -0x4498517b,
                0x3c6ef372,
                -0x5ab00ac6,
                0x510e527f,
                -0x64fa9774,
                0x1f83d9ab,
                0x5be0cd19,
            )

        private val K: IntArray =
            intArrayOf(
                0x428a2f98,
                0x71374491,
                -0x4a3f0431,
                -0x164a245b,
                0x3956c25b,
                0x59f111f1,
                -0x6dc07d5c,
                -0x54e3a12b,
                -0x27f85568,
                0x12835b01,
                0x243185be,
                0x550c7dc3,
                0x72be5d74,
                -0x7f214e02,
                -0x6423f959,
                -0x3e640e8c,
                -0x1b64963f,
                -0x1041b87a,
                0x0fc19dc6,
                0x240ca1cc,
                0x2de92c6f,
                0x4a7484aa,
                0x5cb0a9dc,
                0x76f988da,
                -0x67c1aeae,
                -0x57ce3993,
                -0x4ffcd838,
                -0x40a68039,
                -0x391ff40d,
                -0x2a586eb9,
                0x06ca6351,
                0x14292967,
                0x27b70a85,
                0x2e1b2138,
                0x4d2c6dfc,
                0x53380d13,
                0x650a7354,
                0x766a0abb,
                -0x7e3d36d2,
                -0x6d8dd37b,
                -0x5d40175f,
                -0x57e599b5,
                -0x3db47490,
                -0x3893ae5d,
                -0x2e6d17e7,
                -0x2966f9dc,
                -0x0bf1ca7b,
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
                -0x7b3787ec,
                -0x7338fdf8,
                -0x6f410006,
                -0x5baf9315,
                -0x41065c09,
                -0x398e870e,
            )

        /** One-shot digest. */
        public fun hash(bytes: ByteArray): ByteArray {
            val hasher = Sha256()
            hasher.update(bytes)
            return hasher.digest()
        }

        public fun hashHex(bytes: ByteArray): String = HexCodec.encode(hash(bytes))

        public fun hashHex(text: String): String = hashHex(text.encodeToByteArray())
    }
}

/** HMAC-SHA256 (RFC 2104) over the common [Sha256]. */
public object HmacSha256 {
    public fun mac(
        key: ByteArray,
        message: ByteArray,
    ): ByteArray {
        val blockKey = ByteArray(64)
        if (key.size > 64) {
            Sha256.hash(key).copyInto(blockKey)
        } else {
            key.copyInto(blockKey)
        }
        val innerPad = ByteArray(64) { (blockKey[it].toInt() xor 0x36).toByte() }
        val outerPad = ByteArray(64) { (blockKey[it].toInt() xor 0x5C).toByte() }
        val inner = Sha256()
        inner.update(innerPad)
        inner.update(message)
        val outer = Sha256()
        outer.update(outerPad)
        outer.update(inner.digest())
        return outer.digest()
    }

    public fun macHex(
        key: ByteArray,
        message: ByteArray,
    ): String = HexCodec.encode(mac(key, message))

    /** Constant-time equality for MAC/digest comparison. */
    public fun constantTimeEquals(
        a: ByteArray,
        b: ByteArray,
    ): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) {
            diff = diff or (a[i].toInt() xor b[i].toInt())
        }
        return diff == 0
    }
}

/**
 * xxHash64: fast non-cryptographic 64-bit hash for large buffers (asset
 * blobs, terrain chunks) where FNV-1a byte-at-a-time is too slow. Reference
 * algorithm, seedable; results are platform-identical.
 */
public object XxHash64 {
    private const val PRIME1: Long = -7046029288634856825L
    private const val PRIME2: Long = -4417276706812531889L
    private const val PRIME3: Long = 1609587929392839161L
    private const val PRIME4: Long = -8796714831421723037L
    private const val PRIME5: Long = 2870177450012600261L

    public fun hash(
        bytes: ByteArray,
        seed: Long = 0L,
    ): Long {
        val length = bytes.size
        var index = 0
        var hash: Long
        if (length >= 32) {
            var v1 = seed + PRIME1 + PRIME2
            var v2 = seed + PRIME2
            var v3 = seed
            var v4 = seed - PRIME1
            val limit = length - 32
            while (index <= limit) {
                v1 = round(v1, readLongLE(bytes, index))
                v2 = round(v2, readLongLE(bytes, index + 8))
                v3 = round(v3, readLongLE(bytes, index + 16))
                v4 = round(v4, readLongLE(bytes, index + 24))
                index += 32
            }
            hash = v1.rotateLeft(1) + v2.rotateLeft(7) + v3.rotateLeft(12) + v4.rotateLeft(18)
            hash = mergeRound(hash, v1)
            hash = mergeRound(hash, v2)
            hash = mergeRound(hash, v3)
            hash = mergeRound(hash, v4)
        } else {
            hash = seed + PRIME5
        }
        hash += length.toLong()
        while (index + 8 <= length) {
            val k = round(0L, readLongLE(bytes, index))
            hash = hash xor k
            hash = hash.rotateLeft(27) * PRIME1 + PRIME4
            index += 8
        }
        if (index + 4 <= length) {
            hash = hash xor (readIntLE(bytes, index).toLong() and 0xFFFFFFFFL) * PRIME1
            hash = hash.rotateLeft(23) * PRIME2 + PRIME3
            index += 4
        }
        while (index < length) {
            hash = hash xor (bytes[index].toLong() and 0xFF) * PRIME5
            hash = hash.rotateLeft(11) * PRIME1
            index++
        }
        // Avalanche.
        hash = hash xor (hash ushr 33)
        hash *= PRIME2
        hash = hash xor (hash ushr 29)
        hash *= PRIME3
        hash = hash xor (hash ushr 32)
        return hash
    }

    public fun hash(
        text: String,
        seed: Long = 0L,
    ): Long = hash(text.encodeToByteArray(), seed)

    private fun round(
        accumulator: Long,
        input: Long,
    ): Long = (accumulator + input * PRIME2).rotateLeft(31) * PRIME1

    private fun mergeRound(
        hash: Long,
        value: Long,
    ): Long {
        val merged = hash xor round(0L, value)
        return merged * PRIME1 + PRIME4
    }

    private fun readLongLE(
        bytes: ByteArray,
        offset: Int,
    ): Long {
        var result = 0L
        for (i in 7 downTo 0) {
            result = (result shl 8) or (bytes[offset + i].toLong() and 0xFF)
        }
        return result
    }

    private fun readIntLE(
        bytes: ByteArray,
        offset: Int,
    ): Int {
        var result = 0
        for (i in 3 downTo 0) {
            result = (result shl 8) or (bytes[offset + i].toInt() and 0xFF)
        }
        return result
    }
}

/** CRC-32C (Castagnoli) and CRC-64/XZ checksums, table-driven. */
public object Crc {
    private val TABLE32C: IntArray = buildTable32(0x82F63B78.toInt())
    private val TABLE64: LongArray = buildTable64(-0x3693a86a2878f0beL)

    /** CRC-32C as used by iSCSI/ext4; better error detection than IEEE CRC-32. */
    public fun crc32c(bytes: ByteArray): Int {
        var crc = -1
        for (b in bytes) {
            crc = TABLE32C[(crc xor b.toInt()) and 0xFF] xor (crc ushr 8)
        }
        return crc xor -1
    }

    /** CRC-64/XZ (ECMA polynomial, reflected) for large save/asset blobs. */
    public fun crc64(bytes: ByteArray): Long {
        var crc = -1L
        for (b in bytes) {
            crc = TABLE64[((crc xor b.toLong()) and 0xFF).toInt()] xor (crc ushr 8)
        }
        return crc xor -1L
    }

    private fun buildTable32(polynomial: Int): IntArray {
        val table = IntArray(256)
        for (i in 0..255) {
            var crc = i
            repeat(8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor polynomial else crc ushr 1
            }
            table[i] = crc
        }
        return table
    }

    private fun buildTable64(polynomial: Long): LongArray {
        val table = LongArray(256)
        for (i in 0..255) {
            var crc = i.toLong()
            repeat(8) {
                crc = if (crc and 1L != 0L) (crc ushr 1) xor polynomial else crc ushr 1
            }
            table[i] = crc
        }
        return table
    }
}

/**
 * Deterministic Bloom filter over 64-bit hashes: no false negatives, false
 * positive rate governed by [bitCount]/[hashCount]. Membership tests are
 * identical on every platform because the probe sequence derives from
 * [StableHash.mix64] double hashing.
 */
public class BloomFilter(
    public val bitCount: Int,
    public val hashCount: Int,
) {
    init {
        require(bitCount > 0) { "bitCount must be > 0" }
        require(hashCount > 0) { "hashCount must be > 0" }
    }

    private val words: LongArray = LongArray((bitCount + 63) / 64)

    public var insertedCount: Long = 0L
        private set

    public fun add(hash: Long) {
        val h1 = StableHash.mix64(hash)
        val h2 = StableHash.mix64(h1) or 1L
        for (i in 0 until hashCount) {
            val bit = ((h1 + i * h2) and Long.MAX_VALUE) % bitCount
            words[(bit / 64).toInt()] = words[(bit / 64).toInt()] or (1L shl (bit % 64).toInt())
        }
        insertedCount++
    }

    public fun add(bytes: ByteArray) {
        add(XxHash64.hash(bytes))
    }

    public fun mightContain(hash: Long): Boolean {
        val h1 = StableHash.mix64(hash)
        val h2 = StableHash.mix64(h1) or 1L
        for (i in 0 until hashCount) {
            val bit = ((h1 + i * h2) and Long.MAX_VALUE) % bitCount
            if (words[(bit / 64).toInt()] and (1L shl (bit % 64).toInt()) == 0L) return false
        }
        return true
    }

    public fun mightContain(bytes: ByteArray): Boolean = mightContain(XxHash64.hash(bytes))

    /** Fraction of bits set; near 1.0 the filter is saturated. */
    public fun fillRatio(): Double {
        var set = 0L
        for (word in words) set += word.countOneBits()
        return set.toDouble() / bitCount
    }

    public fun clear() {
        words.fill(0L)
        insertedCount = 0L
    }

    public companion object {
        /** Sizes a filter for [expectedInsertions] at roughly [falsePositiveRate]. */
        public fun forCapacity(
            expectedInsertions: Int,
            falsePositiveRate: Double,
        ): BloomFilter {
            require(expectedInsertions > 0) { "expectedInsertions must be > 0" }
            require(falsePositiveRate in 0.0001..0.5) { "falsePositiveRate out of range" }
            // m = -n ln p / (ln 2)^2 ; k = (m/n) ln 2, computed without
            // transcendentals beyond ln, which only sizes the filter.
            val lnP = kotlin.math.ln(falsePositiveRate)
            val bits = (-expectedInsertions * lnP / 0.4804530139182014).toInt().coerceAtLeast(64)
            val hashes = (bits.toDouble() / expectedInsertions * 0.6931471805599453).toInt().coerceIn(1, 32)
            return BloomFilter(bits, hashes)
        }
    }
}

/**
 * Count-min sketch: approximate frequency counter with bounded memory, for
 * telemetry-style "which assets/events are hot" queries. Estimates never
 * undercount; overcount shrinks with [width].
 */
public class CountMinSketch(
    public val width: Int,
    public val depth: Int,
) {
    init {
        require(width > 0 && depth > 0) { "width/depth must be > 0" }
    }

    private val table: IntArray = IntArray(width * depth)

    public var totalCount: Long = 0L
        private set

    public fun add(
        hash: Long,
        count: Int = 1,
    ) {
        require(count > 0) { "count must be > 0" }
        for (row in 0 until depth) {
            val column = columnFor(hash, row)
            val index = row * width + column
            table[index] = (table[index].toLong() + count).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
        totalCount += count
    }

    public fun add(
        bytes: ByteArray,
        count: Int = 1,
    ) {
        add(XxHash64.hash(bytes), count)
    }

    public fun estimate(hash: Long): Int {
        var best = Int.MAX_VALUE
        for (row in 0 until depth) {
            best = minOf(best, table[row * width + columnFor(hash, row)])
        }
        return best
    }

    public fun estimate(bytes: ByteArray): Int = estimate(XxHash64.hash(bytes))

    private fun columnFor(
        hash: Long,
        row: Int,
    ): Int {
        val mixed = StableHash.mix64(hash + row * -7046029254386353131L)
        return ((mixed and Long.MAX_VALUE) % width).toInt()
    }
}

/** Lowercase hex codec; strict decoder (rejects odd length and non-hex). */
public object HexCodec {
    private const val DIGITS: String = "0123456789abcdef"

    public fun encode(bytes: ByteArray): String {
        val out = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val value = b.toInt() and 0xFF
            out.append(DIGITS[value ushr 4])
            out.append(DIGITS[value and 0xF])
        }
        return out.toString()
    }

    public fun decode(text: String): ByteArray {
        require(text.length % 2 == 0) { "hex text must have even length" }
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            out[i] = ((digitValue(text[i * 2]) shl 4) or digitValue(text[i * 2 + 1])).toByte()
        }
        return out
    }

    private fun digitValue(c: Char): Int =
        when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> throw IllegalArgumentException("not a hex digit: $c")
        }
}

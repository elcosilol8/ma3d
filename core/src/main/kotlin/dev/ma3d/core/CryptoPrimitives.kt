package dev.ma3d.core

import java.math.BigInteger

/*
 * Self-contained cryptographic primitives for Ma3d session security.
 *
 * Everything here is implemented from the public specifications (FIPS 180-4,
 * RFC 2104, RFC 5869, RFC 8018, RFC 8439 and RFC 7748) so the engine does not
 * depend on a platform crypto provider whose availability and behaviour differ
 * between desktop, Android and headless servers. The implementations favour
 * clarity and determinism over raw speed: they run at handshake time and on
 * small control packets, not on the per-frame hot path.
 *
 * No telemetry, no network access and no ambient randomness live in this file:
 * callers supply key material explicitly, which keeps replays and tests fully
 * deterministic.
 */

/** Streaming SHA-256 hasher (FIPS 180-4). Instances are single-use after [digest]. */
public class Sha256 {
    private val state: IntArray = INITIAL_STATE.copyOf()
    private val block: ByteArray = ByteArray(BLOCK_BYTES)
    private var blockLength: Int = 0
    private var totalLength: Long = 0L
    private var finished: Boolean = false

    /** Feeds [length] bytes of [data] starting at [offset] into the hash. */
    public fun update(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ): Sha256 {
        check(!finished) { "Sha256 already finished" }
        require(offset >= 0 && length >= 0 && offset + length <= data.size) { "update range out of bounds" }
        totalLength += length
        var position = offset
        var remaining = length
        if (blockLength > 0) {
            val take = minOf(BLOCK_BYTES - blockLength, remaining)
            data.copyInto(block, blockLength, position, position + take)
            blockLength += take
            position += take
            remaining -= take
            if (blockLength == BLOCK_BYTES) {
                compress(block, 0)
                blockLength = 0
            }
        }
        while (remaining >= BLOCK_BYTES) {
            compress(data, position)
            position += BLOCK_BYTES
            remaining -= BLOCK_BYTES
        }
        if (remaining > 0) {
            data.copyInto(block, 0, position, position + remaining)
            blockLength = remaining
        }
        return this
    }

    /** Feeds a single byte into the hash. */
    public fun update(byte: Byte): Sha256 = update(byteArrayOf(byte))

    /** Returns a copy of the current state so a prefix hash can branch. */
    public fun copy(): Sha256 {
        val clone = Sha256()
        state.copyInto(clone.state)
        block.copyInto(clone.block)
        clone.blockLength = blockLength
        clone.totalLength = totalLength
        clone.finished = finished
        return clone
    }

    /** Finalises and returns the 32-byte digest. The hasher cannot be reused afterwards. */
    public fun digest(): ByteArray {
        check(!finished) { "Sha256 already finished" }
        finished = true
        val bitLength = totalLength * 8L
        block[blockLength++] = 0x80.toByte()
        if (blockLength > BLOCK_BYTES - LENGTH_BYTES) {
            while (blockLength < BLOCK_BYTES) block[blockLength++] = 0
            compress(block, 0)
            blockLength = 0
        }
        while (blockLength < BLOCK_BYTES - LENGTH_BYTES) block[blockLength++] = 0
        for (i in 0 until LENGTH_BYTES) {
            block[BLOCK_BYTES - LENGTH_BYTES + i] = (bitLength ushr (56 - i * 8)).toByte()
        }
        compress(block, 0)
        val out = ByteArray(DIGEST_BYTES)
        for (i in state.indices) {
            out[i * 4] = (state[i] ushr 24).toByte()
            out[i * 4 + 1] = (state[i] ushr 16).toByte()
            out[i * 4 + 2] = (state[i] ushr 8).toByte()
            out[i * 4 + 3] = state[i].toByte()
        }
        return out
    }

    private fun compress(
        data: ByteArray,
        offset: Int,
    ) {
        val w = IntArray(64)
        for (i in 0 until 16) {
            val j = offset + i * 4
            w[i] = ((data[j].toInt() and 0xFF) shl 24) or
                ((data[j + 1].toInt() and 0xFF) shl 16) or
                ((data[j + 2].toInt() and 0xFF) shl 8) or
                (data[j + 3].toInt() and 0xFF)
        }
        for (i in 16 until 64) {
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
        for (i in 0 until 64) {
            val sum1 = e.rotateRight(6) xor e.rotateRight(11) xor e.rotateRight(25)
            val choose = (e and f) xor (e.inv() and g)
            val temp1 = h + sum1 + choose + ROUND_CONSTANTS[i] + w[i]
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
        public const val DIGEST_BYTES: Int = 32
        public const val BLOCK_BYTES: Int = 64
        private const val LENGTH_BYTES: Int = 8

        private val INITIAL_STATE: IntArray =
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

        private val ROUND_CONSTANTS: IntArray =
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

        /** One-shot SHA-256 of [data]. */
        public fun hash(data: ByteArray): ByteArray = Sha256().update(data).digest()

        /** One-shot SHA-256 of the UTF-8 encoding of [text]. */
        public fun hash(text: String): ByteArray = hash(text.encodeToByteArray())
    }
}

/** HMAC-SHA256 (RFC 2104), HKDF (RFC 5869) and PBKDF2 (RFC 8018) key derivation. */
public object KeyDerivation {
    private const val BLOCK_BYTES: Int = 64

    /** HMAC-SHA256 of [message] under [key]; keys longer than the block size are hashed first. */
    public fun hmacSha256(
        key: ByteArray,
        message: ByteArray,
    ): ByteArray {
        val effectiveKey = if (key.size > BLOCK_BYTES) Sha256.hash(key) else key
        val innerPad = ByteArray(BLOCK_BYTES)
        val outerPad = ByteArray(BLOCK_BYTES)
        for (i in 0 until BLOCK_BYTES) {
            val keyByte = if (i < effectiveKey.size) effectiveKey[i].toInt() else 0
            innerPad[i] = (keyByte xor 0x36).toByte()
            outerPad[i] = (keyByte xor 0x5C).toByte()
        }
        val inner = Sha256().update(innerPad).update(message).digest()
        return Sha256().update(outerPad).update(inner).digest()
    }

    /**
     * HKDF-SHA256: extracts a pseudorandom key from [inputKeyMaterial] with
     * [salt] (zero salt when empty), then expands [length] bytes bound to [info].
     */
    public fun hkdfSha256(
        inputKeyMaterial: ByteArray,
        salt: ByteArray = ByteArray(0),
        info: ByteArray = ByteArray(0),
        length: Int,
    ): ByteArray {
        require(length in 1..(255 * Sha256.DIGEST_BYTES)) { "HKDF length out of range" }
        val effectiveSalt = if (salt.isEmpty()) ByteArray(Sha256.DIGEST_BYTES) else salt
        val pseudorandomKey = hmacSha256(effectiveSalt, inputKeyMaterial)
        val out = ByteArray(length)
        var previous = ByteArray(0)
        var written = 0
        var counter = 1
        while (written < length) {
            val block = hmacSha256(pseudorandomKey, previous + info + byteArrayOf(counter.toByte()))
            val take = minOf(block.size, length - written)
            block.copyInto(out, written, 0, take)
            written += take
            previous = block
            counter++
        }
        return out
    }

    /** PBKDF2-HMAC-SHA256 for password-based save-file protection. */
    public fun pbkdf2Sha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        length: Int,
    ): ByteArray {
        require(iterations >= 1) { "iterations must be positive" }
        require(length >= 1) { "length must be positive" }
        val out = ByteArray(length)
        var written = 0
        var blockIndex = 1
        while (written < length) {
            val indexBytes =
                byteArrayOf(
                    (blockIndex ushr 24).toByte(),
                    (blockIndex ushr 16).toByte(),
                    (blockIndex ushr 8).toByte(),
                    blockIndex.toByte(),
                )
            var u = hmacSha256(password, salt + indexBytes)
            val accumulator = u.copyOf()
            repeat(iterations - 1) {
                u = hmacSha256(password, u)
                for (i in accumulator.indices) accumulator[i] = (accumulator[i].toInt() xor u[i].toInt()).toByte()
            }
            val take = minOf(accumulator.size, length - written)
            accumulator.copyInto(out, written, 0, take)
            written += take
            blockIndex++
        }
        return out
    }
}

/**
 * ChaCha20 stream cipher (RFC 8439) with a 96-bit nonce and 32-bit block
 * counter. Encryption and decryption are the same operation.
 */
public class ChaCha20(
    key: ByteArray,
    nonce: ByteArray,
    initialCounter: Int = 0,
) {
    private val keyWords: IntArray = IntArray(8)
    private val nonceWords: IntArray = IntArray(3)
    private var counter: Int = initialCounter
    private var keyStream: ByteArray = ByteArray(0)
    private var keyStreamPosition: Int = 0

    init {
        require(key.size == KEY_BYTES) { "ChaCha20 key must be $KEY_BYTES bytes" }
        require(nonce.size == NONCE_BYTES) { "ChaCha20 nonce must be $NONCE_BYTES bytes" }
        for (i in 0 until 8) keyWords[i] = readLittleEndian(key, i * 4)
        for (i in 0 until 3) nonceWords[i] = readLittleEndian(nonce, i * 4)
    }

    /** XORs [data] with the keystream, advancing the stream position. */
    public fun process(data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        processInto(data, 0, out, 0, data.size)
        return out
    }

    /** XORs a range of [input] into [output] without allocating. */
    public fun processInto(
        input: ByteArray,
        inputOffset: Int,
        output: ByteArray,
        outputOffset: Int,
        length: Int,
    ) {
        require(inputOffset >= 0 && outputOffset >= 0 && length >= 0) { "negative range" }
        require(inputOffset + length <= input.size && outputOffset + length <= output.size) { "range out of bounds" }
        var done = 0
        while (done < length) {
            if (keyStreamPosition >= keyStream.size) {
                keyStream = block(counter)
                counter++
                keyStreamPosition = 0
            }
            val take = minOf(keyStream.size - keyStreamPosition, length - done)
            for (i in 0 until take) {
                output[outputOffset + done + i] =
                    (input[inputOffset + done + i].toInt() xor keyStream[keyStreamPosition + i].toInt()).toByte()
            }
            keyStreamPosition += take
            done += take
        }
    }

    /** Generates one 64-byte keystream block for an explicit [blockCounter]. */
    public fun block(blockCounter: Int): ByteArray {
        val state = IntArray(16)
        state[0] = 0x61707865
        state[1] = 0x3320646e
        state[2] = 0x79622d32
        state[3] = 0x6b206574
        keyWords.copyInto(state, 4)
        state[12] = blockCounter
        nonceWords.copyInto(state, 13)
        val working = state.copyOf()
        repeat(10) {
            quarterRound(working, 0, 4, 8, 12)
            quarterRound(working, 1, 5, 9, 13)
            quarterRound(working, 2, 6, 10, 14)
            quarterRound(working, 3, 7, 11, 15)
            quarterRound(working, 0, 5, 10, 15)
            quarterRound(working, 1, 6, 11, 12)
            quarterRound(working, 2, 7, 8, 13)
            quarterRound(working, 3, 4, 9, 14)
        }
        val out = ByteArray(BLOCK_BYTES)
        for (i in 0 until 16) writeLittleEndian(out, i * 4, working[i] + state[i])
        return out
    }

    private fun quarterRound(
        state: IntArray,
        a: Int,
        b: Int,
        c: Int,
        d: Int,
    ) {
        state[a] += state[b]
        state[d] = (state[d] xor state[a]).rotateLeft(16)
        state[c] += state[d]
        state[b] = (state[b] xor state[c]).rotateLeft(12)
        state[a] += state[b]
        state[d] = (state[d] xor state[a]).rotateLeft(8)
        state[c] += state[d]
        state[b] = (state[b] xor state[c]).rotateLeft(7)
    }

    public companion object {
        public const val KEY_BYTES: Int = 32
        public const val NONCE_BYTES: Int = 12
        public const val BLOCK_BYTES: Int = 64

        internal fun readLittleEndian(
            data: ByteArray,
            offset: Int,
        ): Int =
            (data[offset].toInt() and 0xFF) or
                ((data[offset + 1].toInt() and 0xFF) shl 8) or
                ((data[offset + 2].toInt() and 0xFF) shl 16) or
                ((data[offset + 3].toInt() and 0xFF) shl 24)

        internal fun writeLittleEndian(
            data: ByteArray,
            offset: Int,
            value: Int,
        ) {
            data[offset] = value.toByte()
            data[offset + 1] = (value ushr 8).toByte()
            data[offset + 2] = (value ushr 16).toByte()
            data[offset + 3] = (value ushr 24).toByte()
        }
    }
}

/**
 * X25519 Diffie-Hellman (RFC 7748) over Curve25519.
 *
 * The Montgomery ladder runs on [BigInteger] field arithmetic. That is slower
 * than a limb implementation but exact, portable and only used once per
 * session handshake. Callers must reject an all-zero shared secret, which
 * [sharedSecret] already does by returning null for small-order points.
 */
public object X25519 {
    public const val KEY_BYTES: Int = 32

    private val prime: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val a24: BigInteger = BigInteger.valueOf(121665)
    private val basePoint: ByteArray = ByteArray(KEY_BYTES).also { it[0] = 9 }

    /** Derives the public key for a 32-byte private key (clamping applied internally). */
    public fun publicKey(privateKey: ByteArray): ByteArray {
        require(privateKey.size == KEY_BYTES) { "X25519 private key must be $KEY_BYTES bytes" }
        return scalarMultiply(privateKey, basePoint)
    }

    /**
     * Computes the shared secret, or null when the peer public key is a
     * small-order point that would force a predictable secret.
     */
    public fun sharedSecret(
        privateKey: ByteArray,
        peerPublicKey: ByteArray,
    ): ByteArray? {
        require(privateKey.size == KEY_BYTES) { "X25519 private key must be $KEY_BYTES bytes" }
        require(peerPublicKey.size == KEY_BYTES) { "X25519 public key must be $KEY_BYTES bytes" }
        val secret = scalarMultiply(privateKey, peerPublicKey)
        return if (secret.all { it == 0.toByte() }) null else secret
    }

    private fun scalarMultiply(
        scalarBytes: ByteArray,
        uBytes: ByteArray,
    ): ByteArray {
        val clamped = scalarBytes.copyOf()
        clamped[0] = (clamped[0].toInt() and 248).toByte()
        clamped[31] = ((clamped[31].toInt() and 127) or 64).toByte()
        val scalar = decodeLittleEndian(clamped)
        val maskedU = uBytes.copyOf()
        maskedU[31] = (maskedU[31].toInt() and 127).toByte()
        val x1 = decodeLittleEndian(maskedU).mod(prime)
        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0
        for (bitIndex in 254 downTo 0) {
            val bit = if (scalar.testBit(bitIndex)) 1 else 0
            swap = swap xor bit
            if (swap == 1) {
                val tempX = x2
                x2 = x3
                x3 = tempX
                val tempZ = z2
                z2 = z3
                z3 = tempZ
            }
            swap = bit
            val a = x2.add(z2).mod(prime)
            val aa = a.multiply(a).mod(prime)
            val b = x2.subtract(z2).mod(prime)
            val bb = b.multiply(b).mod(prime)
            val e = aa.subtract(bb).mod(prime)
            val c = x3.add(z3).mod(prime)
            val d = x3.subtract(z3).mod(prime)
            val da = d.multiply(a).mod(prime)
            val cb = c.multiply(b).mod(prime)
            x3 = da.add(cb).mod(prime).let { it.multiply(it).mod(prime) }
            z3 = x1.multiply(da.subtract(cb).mod(prime).let { it.multiply(it).mod(prime) }).mod(prime)
            x2 = aa.multiply(bb).mod(prime)
            z2 = e.multiply(aa.add(a24.multiply(e)).mod(prime)).mod(prime)
        }
        if (swap == 1) {
            val tempX = x2
            x2 = x3
            x3 = tempX
            val tempZ = z2
            z2 = z3
            z3 = tempZ
        }
        val result = x2.multiply(z2.modPow(prime.subtract(BigInteger.TWO), prime)).mod(prime)
        return encodeLittleEndian(result)
    }

    private fun decodeLittleEndian(bytes: ByteArray): BigInteger {
        var value = BigInteger.ZERO
        for (i in bytes.indices.reversed()) {
            value = value.shiftLeft(8).add(BigInteger.valueOf((bytes[i].toInt() and 0xFF).toLong()))
        }
        return value
    }

    private fun encodeLittleEndian(value: BigInteger): ByteArray {
        val out = ByteArray(KEY_BYTES)
        var remaining = value
        for (i in 0 until KEY_BYTES) {
            out[i] = remaining.and(BigInteger.valueOf(0xFF)).toByte()
            remaining = remaining.shiftRight(8)
        }
        return out
    }
}

/** Small helpers shared by the session layer. */
public object CryptoSupport {
    /** Constant-time equality for MAC and tag comparison. */
    public fun constantTimeEquals(
        left: ByteArray,
        right: ByteArray,
    ): Boolean {
        var difference = left.size xor right.size
        val length = minOf(left.size, right.size)
        for (i in 0 until length) {
            difference = difference or (left[i].toInt() xor right[i].toInt())
        }
        return difference == 0
    }

    /** Overwrites key material in place; best effort, the GC may keep copies. */
    public fun wipe(data: ByteArray) {
        data.fill(0)
    }

    /** Lowercase hex encoding, used for fingerprints shown to players. */
    public fun toHex(data: ByteArray): String {
        val digits = "0123456789abcdef"
        val builder = StringBuilder(data.size * 2)
        for (byte in data) {
            val value = byte.toInt() and 0xFF
            builder.append(digits[value ushr 4])
            builder.append(digits[value and 0x0F])
        }
        return builder.toString()
    }

    /** Parses lowercase or uppercase hex; throws on odd length or bad digits. */
    public fun fromHex(text: String): ByteArray {
        require(text.length % 2 == 0) { "hex string must have even length" }
        val out = ByteArray(text.length / 2)
        for (i in out.indices) {
            val high = Character.digit(text[i * 2], 16)
            val low = Character.digit(text[i * 2 + 1], 16)
            require(high >= 0 && low >= 0) { "invalid hex digit at ${i * 2}" }
            out[i] = ((high shl 4) or low).toByte()
        }
        return out
    }

    /**
     * Short human-checkable fingerprint of a public key: the first eight bytes
     * of its SHA-256, grouped for reading aloud when joining a P2P session.
     */
    public fun fingerprint(publicKey: ByteArray): String {
        val digest = Sha256.hash(publicKey)
        val hex = toHex(digest.copyOfRange(0, 8)).uppercase()
        return hex.chunked(4).joinToString("-")
    }
}

package dev.ma3d.assets

/**
 * Fast Ed25519 (RFC 8032) and X25519 (RFC 7748) on radix-2^26 field
 * arithmetic: ten 26-bit limbs in [Long]s, extended twisted-Edwards
 * coordinates, and scalar arithmetic modulo the group order L done with
 * 32-bit limbs. No [java.math.BigInteger] anywhere on the hot path, so
 * signing and verifying a package manifest costs well under a millisecond
 * of arithmetic instead of the tens of milliseconds the reference
 * implementation in [Ed25519] spends in bignum modular inverses (one per
 * point addition there, none here).
 *
 * The two implementations are wire-compatible: keys, signatures and
 * verification verdicts are identical, and the test suite cross-checks
 * them against each other and against the RFC 8032 / RFC 7748 vectors.
 * [Ed25519] stays as the readable specification; this object is what the
 * registry, the exporter and the runtime call.
 *
 * Field representation: an element is `sum h[i] * 2^(26i)` for i in 0..9,
 * modulo p = 2^255 - 19. Since 2^260 = 608 (mod p), carries out of the
 * top limb fold back multiplied by 608. Limbs are kept loosely reduced:
 * after a carry pass every limb is in [0, 2^26); additions and
 * subtractions may push limbs a few bits past that (or negative), which
 * the multiplication absorbs by carry-normalizing its inputs first. A
 * product of two normalized limbs is below 2^52 and a ten-term dot
 * product below 2^56, comfortably inside a signed 64-bit word — that is
 * the whole reason for radix 2^26 on a JVM without 128-bit integers.
 *
 * Scalar multiplication is double-and-add-always with conditional swaps,
 * so the sequence of field operations does not depend on secret bits.
 * (The JVM JIT and GC make no hard constant-time promise; this removes
 * the algorithmic leak, which is the part under our control.)
 */
public object Ed25519Fast {
    /** A key pair derived from a 32-byte seed, wire-compatible with [Ed25519.KeyPair]. */
    public class KeyPair(
        public val seed: ByteArray,
        public val publicKey: ByteArray,
    ) {
        public fun fingerprint(): String = Encodings.hexEncode(Sha256.digest(publicKey)).substring(0, 16)
    }

    /** One signature to check in [verifyBatch]. */
    public class BatchEntry(
        public val publicKey: ByteArray,
        public val message: ByteArray,
        public val signature: ByteArray,
    )

    public fun keyPairFromSeed(seed: ByteArray): KeyPair {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val hashed = Sha512.digest(seed)
        val scalar = clamp(hashed.copyOfRange(0, 32))
        val publicPoint = scalarMultiplyBase(scalar)
        return KeyPair(seed.copyOf(), encodePoint(publicPoint))
    }

    /** RFC 8032 pure Ed25519 signature (64 bytes) over [message]. */
    public fun sign(
        keyPair: KeyPair,
        message: ByteArray,
    ): ByteArray = signInternal(keyPair, message, context = null, prehashed = false)

    /**
     * RFC 8032 Ed25519ph: signs SHA-512([message]) under the dom2 domain
     * separator with an optional context of at most 255 bytes. Use this
     * when the message is a large package that was already hashed.
     */
    public fun signPrehashed(
        keyPair: KeyPair,
        message: ByteArray,
        context: ByteArray = ByteArray(0),
    ): ByteArray {
        require(context.size <= 255) { "Ed25519ph context must be at most 255 bytes" }
        return signInternal(keyPair, Sha512.digest(message), context, prehashed = true)
    }

    private fun signInternal(
        keyPair: KeyPair,
        message: ByteArray,
        context: ByteArray?,
        prehashed: Boolean,
    ): ByteArray {
        val hashed = Sha512.digest(keyPair.seed)
        val scalar = clamp(hashed.copyOfRange(0, 32))
        val prefix = hashed.copyOfRange(32, 64)
        val dom = if (context == null) ByteArray(0) else domainSeparator(context, prehashed)
        val nonce = Scalar.reduce64(Sha512.digest(dom + prefix + message))
        val rEncoded = encodePoint(scalarMultiplyBase(Scalar.toBytes(nonce)))
        val challenge = Scalar.reduce64(Sha512.digest(dom + rEncoded + keyPair.publicKey + message))
        val s = Scalar.addMul(nonce, challenge, Scalar.fromBytes(scalar))
        return rEncoded + Scalar.toBytes(s)
    }

    private fun domainSeparator(
        context: ByteArray,
        prehashed: Boolean,
    ): ByteArray {
        val dom = "SigEd25519 no Ed25519 collisions".encodeToByteArray()
        return dom + byteArrayOf(if (prehashed) 1 else 0, context.size.toByte()) + context
    }

    /** RFC 8032 verification, strict: canonical encodings, S < L, no small-order points. */
    public fun verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean = verifyInternal(publicKey, message, signature, context = null, prehashed = false)

    /** Verification counterpart of [signPrehashed]. */
    public fun verifyPrehashed(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
        context: ByteArray = ByteArray(0),
    ): Boolean {
        if (context.size > 255) return false
        return verifyInternal(publicKey, Sha512.digest(message), signature, context, prehashed = true)
    }

    private fun verifyInternal(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
        context: ByteArray?,
        prehashed: Boolean,
    ): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        val sBytes = signature.copyOfRange(32, 64)
        if (!Scalar.isBelowL(sBytes)) return false
        val publicPoint = decodePoint(publicKey) ?: return false
        val rPoint = decodePoint(signature.copyOfRange(0, 32)) ?: return false
        if (isSmallOrder(publicPoint) || isSmallOrder(rPoint)) return false
        val dom = if (context == null) ByteArray(0) else domainSeparator(context, prehashed)
        val challenge =
            Scalar.reduce64(
                Sha512.digest(dom + signature.copyOfRange(0, 32) + publicKey + message),
            )
        val left = scalarMultiplyBase(sBytes)
        val right = addPoints(rPoint, scalarMultiply(publicPoint, Scalar.toBytes(challenge)))
        return encodePoint(left).contentEquals(encodePoint(right))
    }

    /**
     * Batch verification for registry index checks: one multi-scalar
     * multiplication instead of two per signature. Coefficients are
     * derived deterministically from a transcript hash of every entry, so
     * a forged entry cannot be cancelled by a colluding second entry
     * without breaking SHA-512. Returns false if any entry is malformed
     * (bad sizes, S >= L, non-canonical or small-order points); an empty
     * batch verifies vacuously.
     */
    public fun verifyBatch(entries: List<BatchEntry>): Boolean {
        if (entries.isEmpty()) return true
        val points = ArrayList<Point>()
        val scalars = ArrayList<ByteArray>()
        // Transcript binds coefficients to the exact batch contents.
        var transcript = Sha512.digest("ma3d-ed25519-batch-v1".encodeToByteArray())
        for (entry in entries) {
            if (entry.publicKey.size != 32 || entry.signature.size != 64) return false
            transcript = Sha512.digest(transcript + entry.publicKey + entry.signature + entry.message)
        }
        var leftScalar = Scalar.zero()
        for ((index, entry) in entries.withIndex()) {
            val sBytes = entry.signature.copyOfRange(32, 64)
            if (!Scalar.isBelowL(sBytes)) return false
            val publicPoint = decodePoint(entry.publicKey) ?: return false
            val rPoint = decodePoint(entry.signature.copyOfRange(0, 32)) ?: return false
            if (isSmallOrder(publicPoint) || isSmallOrder(rPoint)) return false
            val coefficient =
                Scalar.reduce64(
                    Sha512.digest(transcript + byteArrayOf(index.toByte(), (index ushr 8).toByte())),
                )
            val challenge =
                Scalar.reduce64(
                    Sha512.digest(entry.signature.copyOfRange(0, 32) + entry.publicKey + entry.message),
                )
            // sum z_i*[S_i]B == sum z_i*R_i + sum (z_i*k_i)*A_i
            leftScalar = Scalar.addMul(leftScalar, coefficient, Scalar.fromBytes(sBytes))
            points.add(rPoint)
            scalars.add(Scalar.toBytes(coefficient))
            points.add(publicPoint)
            scalars.add(Scalar.toBytes(Scalar.mul(coefficient, challenge)))
        }
        val left = scalarMultiplyBase(Scalar.toBytes(leftScalar))
        var right = identity()
        for (i in points.indices) {
            right = addPoints(right, scalarMultiply(points[i], scalars[i]))
        }
        return encodePoint(left).contentEquals(encodePoint(right))
    }

    /**
     * X25519 (RFC 7748) over the same field arithmetic: Montgomery ladder
     * on Curve25519. [privateKey] is clamped internally; [peerPublicKey]
     * is the peer's 32-byte u-coordinate. Returns null for the all-zero
     * output that small-order peer keys produce, which callers must
     * reject rather than use as a shared secret.
     */
    public fun x25519(
        privateKey: ByteArray,
        peerPublicKey: ByteArray,
    ): ByteArray? {
        require(privateKey.size == 32) { "X25519 private key must be 32 bytes" }
        if (peerPublicKey.size != 32) return null
        val scalar = privateKey.copyOf()
        scalar[0] = (scalar[0].toInt() and 248).toByte()
        scalar[31] = ((scalar[31].toInt() and 127) or 64).toByte()
        val uBytes = peerPublicKey.copyOf()
        uBytes[31] = (uBytes[31].toInt() and 0x7F).toByte()
        val x1 = Fe.fromBytes(uBytes)
        var x2 = Fe.one()
        var z2 = Fe.zero()
        var x3 = x1.copy()
        var z3 = Fe.one()
        var swap = 0
        for (bitIndex in 254 downTo 0) {
            val bit = (scalar[bitIndex / 8].toInt() ushr (bitIndex % 8)) and 1
            swap = swap xor bit
            Fe.cswap(x2, x3, swap)
            Fe.cswap(z2, z3, swap)
            swap = bit
            // Ladder step with a24 = (486662 - 2) / 4 = 121665.
            val a = Fe.add(x2, z2)
            val aa = Fe.square(a)
            val b = Fe.sub(x2, z2)
            val bb = Fe.square(b)
            val e = Fe.sub(aa, bb)
            val c = Fe.add(x3, z3)
            val d = Fe.sub(x3, z3)
            val da = Fe.mul(d, a)
            val cb = Fe.mul(c, b)
            x3 = Fe.square(Fe.add(da, cb))
            z3 = Fe.mul(x1, Fe.square(Fe.sub(da, cb)))
            x2 = Fe.mul(aa, bb)
            z2 = Fe.mul(e, Fe.add(aa, Fe.mulSmall(e, 121665)))
        }
        Fe.cswap(x2, x3, swap)
        Fe.cswap(z2, z3, swap)
        val result = Fe.mul(x2, Fe.invert(z2)).toBytes()
        if (result.all { it == 0.toByte() }) return null
        return result
    }

    /** X25519 public key for a private key (base point u = 9). */
    public fun x25519PublicKey(privateKey: ByteArray): ByteArray {
        val base = ByteArray(32)
        base[0] = 9
        return x25519(privateKey, base) ?: throw IllegalStateException("X25519 base point produced zero")
    }

    private fun clamp(bytes: ByteArray): ByteArray {
        val clamped = bytes.copyOf()
        clamped[0] = (clamped[0].toInt() and 248).toByte()
        clamped[31] = ((clamped[31].toInt() and 63) or 64).toByte()
        return clamped
    }

    // ---- Extended twisted-Edwards points: x = X/Z, y = Y/Z, T = XY/Z ----

    private class Point(
        val x: Fe,
        val y: Fe,
        val z: Fe,
        val t: Fe,
    )

    private fun identity(): Point = Point(Fe.zero(), Fe.one(), Fe.one(), Fe.zero())

    private fun basePoint(): Point {
        val x = Fe.fromLimbs51(BASE_X_51)
        val y = Fe.fromLimbs51(BASE_Y_51)
        return Point(x, y, Fe.one(), Fe.mul(x, y))
    }

    private fun addPoints(
        a: Point,
        b: Point,
    ): Point {
        // Hisil et al. unified addition for a = -1, using 2d.
        val aProd = Fe.mul(Fe.sub(a.y, a.x), Fe.sub(b.y, b.x))
        val bProd = Fe.mul(Fe.add(a.y, a.x), Fe.add(b.y, b.x))
        val cProd = Fe.mul(Fe.mul(a.t, b.t), Fe.fromLimbs51(D2_51))
        val dProd = Fe.mul(Fe.add(a.z, a.z), b.z)
        val e = Fe.sub(bProd, aProd)
        val f = Fe.sub(dProd, cProd)
        val g = Fe.add(dProd, cProd)
        val h = Fe.add(bProd, aProd)
        return Point(Fe.mul(e, f), Fe.mul(g, h), Fe.mul(f, g), Fe.mul(e, h))
    }

    private fun doublePoint(a: Point): Point {
        val aSq = Fe.square(a.x)
        val bSq = Fe.square(a.y)
        val cSq = Fe.mulSmall(Fe.square(a.z), 2)
        val dNeg = Fe.neg(aSq)
        val e = Fe.sub(Fe.sub(Fe.square(Fe.add(a.x, a.y)), aSq), bSq)
        val g = Fe.add(dNeg, bSq)
        val f = Fe.sub(g, cSq)
        val h = Fe.sub(dNeg, bSq)
        return Point(Fe.mul(e, f), Fe.mul(g, h), Fe.mul(f, g), Fe.mul(e, h))
    }

    private fun cswapPoints(
        a: Point,
        b: Point,
        swap: Int,
    ): Pair<Point, Point> {
        Fe.cswap(a.x, b.x, swap)
        Fe.cswap(a.y, b.y, swap)
        Fe.cswap(a.z, b.z, swap)
        Fe.cswap(a.t, b.t, swap)
        return a to b
    }

    private fun scalarMultiply(
        point: Point,
        scalar: ByteArray,
    ): Point {
        var result = identity()
        var addend = Point(point.x.copy(), point.y.copy(), point.z.copy(), point.t.copy())
        for (bitIndex in 0 until 256) {
            val bit = (scalar[bitIndex / 8].toInt() ushr (bitIndex % 8)) and 1
            // Always add, then swap the outcome away if the bit was clear:
            // the field-operation sequence is bit-independent.
            val sum = addPoints(result, addend)
            val (kept, discarded) = cswapPoints(sum, result, bit xor 1)
            result = kept
            @Suppress("UNUSED_VARIABLE")
            val unused = discarded
            addend = doublePoint(addend)
        }
        return result
    }

    private fun scalarMultiplyBase(scalar: ByteArray): Point = scalarMultiply(basePoint(), scalar)

    private fun encodePoint(point: Point): ByteArray {
        val zInverse = Fe.invert(point.z)
        val x = Fe.mul(point.x, zInverse)
        val y = Fe.mul(point.y, zInverse)
        val bytes = y.toBytes()
        if (x.isNegative()) {
            bytes[31] = (bytes[31].toInt() or 0x80).toByte()
        }
        return bytes
    }

    private fun decodePoint(bytes: ByteArray): Point? {
        val sign = (bytes[31].toInt() ushr 7) and 1
        val yBytes = bytes.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
        val y = Fe.fromBytes(yBytes)
        // Canonical encoding only: y must be below p, which holds exactly
        // when re-encoding the parsed value reproduces the input.
        if (!y.toBytes().contentEquals(yBytes)) return null
        val ySquared = Fe.square(y)
        val numerator = Fe.sub(ySquared, Fe.one())
        val denominator = Fe.add(Fe.mul(Fe.fromLimbs51(D_51), ySquared), Fe.one())
        val ratio = Fe.mul(numerator, Fe.invert(denominator))
        var x = Fe.pow2523(ratio)
        val check = Fe.sub(Fe.square(x), ratio)
        if (!check.isZero()) {
            x = Fe.mul(x, Fe.fromLimbs51(SQRT_M1_51))
            val recheck = Fe.sub(Fe.square(x), ratio)
            if (!recheck.isZero()) return null
        }
        if (x.isZero() && sign == 1) return null
        if (x.isNegative() != (sign == 1)) x = Fe.neg(x)
        return Point(x, y, Fe.one(), Fe.mul(x, y))
    }

    private fun isSmallOrder(point: Point): Boolean {
        var result = point
        repeat(3) { result = doublePoint(result) }
        return encodePoint(result).contentEquals(encodePoint(identity()))
    }

    // Curve constants in radix-2^51 limbs, converted by Fe.fromLimbs51.
    private val D_51: LongArray =
        longArrayOf(929955233495203, 466365720129213, 1662059464998953, 2033849074728123, 1442794654840575)
    private val D2_51: LongArray =
        longArrayOf(1859910466990425, 932731440258426, 1072319116312658, 1815898335770999, 633789495995903)
    private val SQRT_M1_51: LongArray =
        longArrayOf(1718705420411056, 234908883556509, 2233514472574048, 2117202627021982, 765476049583133)
    private val BASE_X_51: LongArray =
        longArrayOf(1738742601995546, 1146398526822698, 2070867633025821, 562264141797630, 587772402128613)
    private val BASE_Y_51: LongArray =
        longArrayOf(1801439850948184, 1351079888211148, 450359962737049, 900719925474099, 1801439850948198)

    /**
     * Field element modulo 2^255 - 19 in ten radix-2^26 limbs. Operations
     * return fresh elements; inputs are never mutated except by [cswap]
     * and the internal carry pass on private copies.
     */
    private class Fe(
        private val h: LongArray,
    ) {
        fun copy(): Fe = Fe(h.copyOf())

        /** Carry-normalizes in place: every limb lands in [0, 2^26). */
        private fun carry() {
            repeat(2) {
                for (i in 0 until 9) {
                    val c = h[i] shr 26
                    h[i] -= c shl 26
                    h[i + 1] += c
                }
                val c = h[9] shr 26
                h[9] -= c shl 26
                h[0] += c * 608 // 2^260 mod p
            }
        }

        private fun normalized(): LongArray {
            val copy = h.copyOf()
            Fe(copy).carry()
            return copy
        }

        /** Canonical 32-byte little-endian encoding (value fully reduced). */
        fun toBytes(): ByteArray {
            val limbs = normalized()
            // Fold bits at or above 2^255 back with 2^255 = 19 (mod p),
            // twice: the first fold can carry into the top limb again.
            repeat(2) {
                val high = limbs[9] ushr 21
                limbs[9] = limbs[9] and ((1L shl 21) - 1)
                limbs[0] += high * 19
                Fe(limbs).carry()
            }
            // Subtract p conditionally: compute limbs - p and select.
            val pLimbs = LongArray(10) { (1L shl 26) - 1 }
            pLimbs[0] = (1L shl 26) - 19
            pLimbs[9] = (1L shl 21) - 1 // 2^255 occupies bit 21 of limb 9
            val diff = LongArray(10)
            var borrow = 0L
            for (i in 0 until 10) {
                var value = limbs[i] - pLimbs[i] - borrow
                borrow = if (value < 0) 1 else 0
                if (value < 0) value += 1L shl 26
                diff[i] = value
            }
            var chosen = if (borrow == 0L) diff else limbs
            // Defensive: subtract again while still at or above p.
            while (true) {
                var borrowAgain = 0L
                val diffAgain = LongArray(10)
                for (i in 0 until 10) {
                    var value = chosen[i] - pLimbs[i] - borrowAgain
                    borrowAgain = if (value < 0) 1 else 0
                    if (value < 0) value += 1L shl 26
                    diffAgain[i] = value
                }
                if (borrowAgain != 0L) break
                chosen = diffAgain
            }
            val out = ByteArray(32)
            var accumulator = 0L
            var accumulatorBits = 0
            var outIndex = 0
            for (i in 0 until 10) {
                accumulator = accumulator or (chosen[i] shl accumulatorBits)
                accumulatorBits += 26
                while (accumulatorBits >= 8 && outIndex < 32) {
                    out[outIndex++] = (accumulator and 0xFF).toByte()
                    accumulator = accumulator ushr 8
                    accumulatorBits -= 8
                }
            }
            if (outIndex < 32) out[outIndex] = (accumulator and 0xFF).toByte()
            return out
        }

        fun isZero(): Boolean = toBytes().all { it == 0.toByte() }

        /** True when the canonical representative is odd (Ed25519 "negative"). */
        fun isNegative(): Boolean = toBytes()[0].toInt() and 1 == 1

        companion object {
            fun zero(): Fe = Fe(LongArray(10))

            fun one(): Fe = Fe(longArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 0, 0))

            fun fromBytes(bytes: ByteArray): Fe {
                require(bytes.size == 32)
                val limbs = LongArray(10)
                var accumulator = 0L
                var accumulatorBits = 0
                var limbIndex = 0
                for (byte in bytes) {
                    accumulator = accumulator or ((byte.toLong() and 0xFF) shl accumulatorBits)
                    accumulatorBits += 8
                    if (accumulatorBits >= 26 && limbIndex < 10) {
                        limbs[limbIndex++] = accumulator and ((1L shl 26) - 1)
                        accumulator = accumulator ushr 26
                        accumulatorBits -= 26
                    }
                }
                if (limbIndex < 10) limbs[limbIndex] = accumulator
                return Fe(limbs)
            }

            /** Converts a constant given in five radix-2^51 limbs. */
            fun fromLimbs51(limbs51: LongArray): Fe {
                val bytes = ByteArray(32)
                var accumulator = 0L
                var accumulatorBits = 0
                var outIndex = 0
                for (limb in limbs51) {
                    // Feed the 51-bit limb in two chunks that fit the accumulator.
                    var remaining = limb
                    var remainingBits = 51
                    while (remainingBits > 0) {
                        val take = minOf(remainingBits, 56 - accumulatorBits)
                        val chunk = remaining and ((1L shl take) - 1)
                        accumulator = accumulator or (chunk shl accumulatorBits)
                        accumulatorBits += take
                        remaining = remaining ushr take
                        remainingBits -= take
                        while (accumulatorBits >= 8 && outIndex < 32) {
                            bytes[outIndex++] = (accumulator and 0xFF).toByte()
                            accumulator = accumulator ushr 8
                            accumulatorBits -= 8
                        }
                    }
                }
                if (outIndex < 32 && accumulatorBits > 0) {
                    bytes[outIndex] = (accumulator and 0xFF).toByte()
                }
                return fromBytes(bytes)
            }

            fun add(
                a: Fe,
                b: Fe,
            ): Fe = Fe(LongArray(10) { a.h[it] + b.h[it] })

            fun sub(
                a: Fe,
                b: Fe,
            ): Fe = Fe(LongArray(10) { a.h[it] - b.h[it] })

            fun neg(a: Fe): Fe = Fe(LongArray(10) { -a.h[it] })

            fun mulSmall(
                a: Fe,
                small: Long,
            ): Fe {
                val limbs = a.normalized()
                return Fe(LongArray(10) { limbs[it] * small })
            }

            fun mul(
                a: Fe,
                b: Fe,
            ): Fe {
                val x = a.normalized()
                val y = b.normalized()
                val s = LongArray(19)
                for (i in 0 until 10) {
                    if (x[i] == 0L) continue
                    for (j in 0 until 10) {
                        s[i + j] += x[i] * y[j]
                    }
                }
                return fold(s)
            }

            fun square(a: Fe): Fe {
                val x = a.normalized()
                val s = LongArray(19)
                for (i in 0 until 10) {
                    s[2 * i] += x[i] * x[i]
                    for (j in i + 1 until 10) {
                        s[i + j] += 2 * x[i] * x[j]
                    }
                }
                return fold(s)
            }

            /**
             * Folds limbs 10..18 back with the 608 factor. The high limbs
             * are carry-reduced first so the 608 multiplication cannot
             * overflow: after reduction each is below 2^27.
             */
            private fun fold(s: LongArray): Fe {
                for (i in 0 until 18) {
                    val c = s[i] shr 26
                    s[i] -= c shl 26
                    s[i + 1] += c
                }
                val out = LongArray(10)
                for (i in 0 until 10) out[i] = s[i]
                for (i in 10 until 19) {
                    out[i - 10] += s[i] * 608
                }
                val result = Fe(out)
                result.carry()
                return result
            }

            /** a^(p-2) by square-and-multiply over the exponent bits. */
            fun invert(a: Fe): Fe = pow(a, P_MINUS_2)

            /** a^((p+3)/8), the square-root candidate exponent for p = 5 mod 8. */
            fun pow2523(a: Fe): Fe = pow(a, P_MINUS_5_OVER_8)

            private fun pow(
                base: Fe,
                exponent: ByteArray,
            ): Fe {
                var result = one()
                for (bitIndex in 254 downTo 0) {
                    result = square(result)
                    val bit = (exponent[bitIndex / 8].toInt() ushr (bitIndex % 8)) and 1
                    if (bit == 1) result = mul(result, base)
                }
                return result
            }

            /** Conditional swap without a data-dependent branch on [swap]. */
            fun cswap(
                a: Fe,
                b: Fe,
                swap: Int,
            ) {
                val mask = -swap.toLong()
                for (i in 0 until 10) {
                    val diff = mask and (a.h[i] xor b.h[i])
                    a.h[i] = a.h[i] xor diff
                    b.h[i] = b.h[i] xor diff
                }
            }

            // p - 2 = 2^255 - 21, little-endian.
            private val P_MINUS_2: ByteArray =
                ByteArray(32) { index ->
                    when (index) {
                        0 -> 0xEB.toByte()
                        31 -> 0x7F
                        else -> 0xFF.toByte()
                    }
                }

            // (p + 3) / 8 = 2^252 - 2, little-endian.
            private val P_MINUS_5_OVER_8: ByteArray =
                ByteArray(32) { index ->
                    when (index) {
                        0 -> 0xFE.toByte()
                        31 -> 0x0F
                        else -> 0xFF.toByte()
                    }
                }
        }
    }

    /**
     * Scalars modulo L = 2^252 + 27742317777372353535851937790883648493,
     * as eight 32-bit limbs. Reduction of a 512-bit hash is bit-serial
     * (512 shift/subtract steps on 8 limbs); multiplication is
     * double-and-add. Both run in microseconds and are far simpler to
     * audit than a Barrett reduction, which matters more here than the
     * last factor of two.
     */
    private object Scalar {
        private val L: LongArray =
            longArrayOf(
                0x5CF5D3ED,
                0x5812631A,
                0xA2F79CD6,
                0x14DEF9DE,
                0x00000000,
                0x00000000,
                0x00000000,
                0x10000000,
            )

        fun zero(): LongArray = LongArray(8)

        fun fromBytes(bytes: ByteArray): LongArray {
            require(bytes.size == 32)
            return LongArray(8) { limb ->
                var value = 0L
                for (i in 0 until 4) {
                    value = value or ((bytes[limb * 4 + i].toLong() and 0xFF) shl (8 * i))
                }
                value
            }
        }

        fun toBytes(scalar: LongArray): ByteArray {
            val out = ByteArray(32)
            for (limb in 0 until 8) {
                for (i in 0 until 4) {
                    out[limb * 4 + i] = (scalar[limb] ushr (8 * i)).toByte()
                }
            }
            return out
        }

        fun isBelowL(bytes: ByteArray): Boolean = compare(fromBytes(bytes), L) < 0

        /** Reduces a 64-byte little-endian value modulo L. */
        fun reduce64(bytes: ByteArray): LongArray {
            require(bytes.size == 64)
            var remainder = LongArray(8)
            for (bitIndex in 511 downTo 0) {
                remainder = shiftLeftOne(remainder)
                val bit = (bytes[bitIndex / 8].toInt() ushr (bitIndex % 8)) and 1
                remainder[0] = remainder[0] or bit.toLong()
                if (compare(remainder, L) >= 0) {
                    remainder = subtract(remainder, L)
                }
            }
            return remainder
        }

        fun add(
            a: LongArray,
            b: LongArray,
        ): LongArray {
            var sum = addRaw(a, b)
            if (compare(sum, L) >= 0) sum = subtract(sum, L)
            return sum
        }

        fun mul(
            a: LongArray,
            b: LongArray,
        ): LongArray {
            var result = LongArray(8)
            var addend = a.copyOf()
            for (bitIndex in 0 until 256) {
                val bit = (b[bitIndex / 32] ushr (bitIndex % 32)) and 1
                if (bit == 1L) result = add(result, addend)
                addend = add(addend, addend)
            }
            return result
        }

        /** a + b*c (mod L), the signature equation's shape. */
        fun addMul(
            a: LongArray,
            b: LongArray,
            c: LongArray,
        ): LongArray = add(a, mul(b, c))

        private fun compare(
            a: LongArray,
            b: LongArray,
        ): Int {
            for (i in 7 downTo 0) {
                if (a[i] != b[i]) return if (a[i] < b[i]) -1 else 1
            }
            return 0
        }

        private fun addRaw(
            a: LongArray,
            b: LongArray,
        ): LongArray {
            val out = LongArray(8)
            var carry = 0L
            for (i in 0 until 8) {
                val sum = a[i] + b[i] + carry
                out[i] = sum and 0xFFFFFFFF
                carry = sum ushr 32
            }
            return out
        }

        private fun subtract(
            a: LongArray,
            b: LongArray,
        ): LongArray {
            val out = LongArray(8)
            var borrow = 0L
            for (i in 0 until 8) {
                var diff = a[i] - b[i] - borrow
                borrow = if (diff < 0) 1 else 0
                if (diff < 0) diff += 1L shl 32
                out[i] = diff
            }
            return out
        }

        private fun shiftLeftOne(a: LongArray): LongArray {
            val out = LongArray(8)
            var carry = 0L
            for (i in 0 until 8) {
                out[i] = ((a[i] shl 1) or carry) and 0xFFFFFFFF
                carry = a[i] ushr 31
            }
            return out
        }
    }
}

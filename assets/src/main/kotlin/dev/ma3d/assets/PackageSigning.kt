package dev.ma3d.assets

import java.math.BigInteger

/**
 * Package signing and delta updates for `.ma3dpak`.
 *
 * Signing is Ed25519 (RFC 8032) implemented from the specification on
 * [BigInteger] field arithmetic with an in-house SHA-512, so signed packages
 * verify identically on every platform the runtime ships on, with no
 * dependency on JCA provider availability (Android's Ed25519 support arrived
 * late and unevenly). The registry and the export pipeline sign a canonical
 * manifest of entry hashes; verification checks the signature *and* that
 * every entry still hashes to the signed value.
 *
 * Delta packages carry only what changed between two package versions:
 * added entries whole, changed entries as [DeltaPatch] payloads when that is
 * smaller, removed entries by name. Applying a delta to the wrong base is
 * rejected by content hash, never silently merged.
 */
public object Sha512 {
    private val INITIAL: LongArray =
        longArrayOf(
            0x6a09e667f3bcc908uL.toLong(),
            0xbb67ae8584caa73buL.toLong(),
            0x3c6ef372fe94f82buL.toLong(),
            0xa54ff53a5f1d36f1uL.toLong(),
            0x510e527fade682d1uL.toLong(),
            0x9b05688c2b3e6c1fuL.toLong(),
            0x1f83d9abfb41bd6buL.toLong(),
            0x5be0cd19137e2179uL.toLong(),
        )

    private val K: LongArray =
        longArrayOf(
            0x428a2f98d728ae22uL.toLong(),
            0x7137449123ef65cduL.toLong(),
            0xb5c0fbcfec4d3b2fuL.toLong(),
            0xe9b5dba58189dbbcuL.toLong(),
            0x3956c25bf348b538uL.toLong(),
            0x59f111f1b605d019uL.toLong(),
            0x923f82a4af194f9buL.toLong(),
            0xab1c5ed5da6d8118uL.toLong(),
            0xd807aa98a3030242uL.toLong(),
            0x12835b0145706fbeuL.toLong(),
            0x243185be4ee4b28cuL.toLong(),
            0x550c7dc3d5ffb4e2uL.toLong(),
            0x72be5d74f27b896fuL.toLong(),
            0x80deb1fe3b1696b1uL.toLong(),
            0x9bdc06a725c71235uL.toLong(),
            0xc19bf174cf692694uL.toLong(),
            0xe49b69c19ef14ad2uL.toLong(),
            0xefbe4786384f25e3uL.toLong(),
            0x0fc19dc68b8cd5b5uL.toLong(),
            0x240ca1cc77ac9c65uL.toLong(),
            0x2de92c6f592b0275uL.toLong(),
            0x4a7484aa6ea6e483uL.toLong(),
            0x5cb0a9dcbd41fbd4uL.toLong(),
            0x76f988da831153b5uL.toLong(),
            0x983e5152ee66dfabuL.toLong(),
            0xa831c66d2db43210uL.toLong(),
            0xb00327c898fb213fuL.toLong(),
            0xbf597fc7beef0ee4uL.toLong(),
            0xc6e00bf33da88fc2uL.toLong(),
            0xd5a79147930aa725uL.toLong(),
            0x06ca6351e003826fuL.toLong(),
            0x142929670a0e6e70uL.toLong(),
            0x27b70a8546d22ffcuL.toLong(),
            0x2e1b21385c26c926uL.toLong(),
            0x4d2c6dfc5ac42aeduL.toLong(),
            0x53380d139d95b3dfuL.toLong(),
            0x650a73548baf63deuL.toLong(),
            0x766a0abb3c77b2a8uL.toLong(),
            0x81c2c92e47edaee6uL.toLong(),
            0x92722c851482353buL.toLong(),
            0xa2bfe8a14cf10364uL.toLong(),
            0xa81a664bbc423001uL.toLong(),
            0xc24b8b70d0f89791uL.toLong(),
            0xc76c51a30654be30uL.toLong(),
            0xd192e819d6ef5218uL.toLong(),
            0xd69906245565a910uL.toLong(),
            0xf40e35855771202auL.toLong(),
            0x106aa07032bbd1b8uL.toLong(),
            0x19a4c116b8d2d0c8uL.toLong(),
            0x1e376c085141ab53uL.toLong(),
            0x2748774cdf8eeb99uL.toLong(),
            0x34b0bcb5e19b48a8uL.toLong(),
            0x391c0cb3c5c95a63uL.toLong(),
            0x4ed8aa4ae3418acbuL.toLong(),
            0x5b9cca4f7763e373uL.toLong(),
            0x682e6ff3d6b2b8a3uL.toLong(),
            0x748f82ee5defb2fcuL.toLong(),
            0x78a5636f43172f60uL.toLong(),
            0x84c87814a1f0ab72uL.toLong(),
            0x8cc702081a6439ecuL.toLong(),
            0x90befffa23631e28uL.toLong(),
            0xa4506cebde82bde9uL.toLong(),
            0xbef9a3f7b2c67915uL.toLong(),
            0xc67178f2e372532buL.toLong(),
            0xca273eceea26619cuL.toLong(),
            0xd186b8c721c0c207uL.toLong(),
            0xeada7dd6cde0eb1euL.toLong(),
            0xf57d4f7fee6ed178uL.toLong(),
            0x06f067aa72176fbauL.toLong(),
            0x0a637dc5a2c898a6uL.toLong(),
            0x113f9804bef90daeuL.toLong(),
            0x1b710b35131c471buL.toLong(),
            0x28db77f523047d84uL.toLong(),
            0x32caab7b40c72493uL.toLong(),
            0x3c9ebe0a15c9bebcuL.toLong(),
            0x431d67c49c100d4cuL.toLong(),
            0x4cc5d4becb3e42b6uL.toLong(),
            0x597f299cfc657e2auL.toLong(),
            0x5fcb6fab3ad6faecuL.toLong(),
            0x6c44198c4a475817uL.toLong(),
        )

    public fun digest(data: ByteArray): ByteArray {
        val state = INITIAL.copyOf()
        val bitLength = data.size.toLong() * 8
        val paddedLength = ((data.size + 16) / 128 + 1) * 128
        val padded = ByteArray(paddedLength)
        data.copyInto(padded)
        padded[data.size] = 0x80.toByte()
        for (i in 0 until 8) {
            padded[paddedLength - 1 - i] = (bitLength ushr (i * 8)).toByte()
        }
        val words = LongArray(80)
        var blockStart = 0
        while (blockStart < paddedLength) {
            for (i in 0 until 16) {
                var word = 0L
                for (j in 0 until 8) {
                    word = (word shl 8) or (padded[blockStart + i * 8 + j].toLong() and 0xFF)
                }
                words[i] = word
            }
            for (i in 16 until 80) {
                val s0 = rotateRight(words[i - 15], 1) xor rotateRight(words[i - 15], 8) xor (words[i - 15] ushr 7)
                val s1 = rotateRight(words[i - 2], 19) xor rotateRight(words[i - 2], 61) xor (words[i - 2] ushr 6)
                words[i] = words[i - 16] + s0 + words[i - 7] + s1
            }
            var a = state[0]
            var b = state[1]
            var c = state[2]
            var d = state[3]
            var e = state[4]
            var f = state[5]
            var g = state[6]
            var h = state[7]
            for (i in 0 until 80) {
                val sum1 = rotateRight(e, 14) xor rotateRight(e, 18) xor rotateRight(e, 41)
                val choose = (e and f) xor (e.inv() and g)
                val temp1 = h + sum1 + choose + K[i] + words[i]
                val sum0 = rotateRight(a, 28) xor rotateRight(a, 34) xor rotateRight(a, 39)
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
            blockStart += 128
        }
        val out = ByteArray(64)
        for (i in 0 until 8) {
            for (j in 0 until 8) {
                out[i * 8 + j] = (state[i] ushr (56 - j * 8)).toByte()
            }
        }
        return out
    }

    public fun hexDigest(data: ByteArray): String = Encodings.hexEncode(digest(data))

    private fun rotateRight(
        value: Long,
        bits: Int,
    ): Long = (value ushr bits) or (value shl (64 - bits))
}

/**
 * Ed25519 per RFC 8032. Keys are 32-byte seeds; signatures are 64 bytes
 * (R || S). Verification uses the cofactorless equation [S]B = R + [k]A and
 * rejects non-canonical S and small-order public keys.
 */
public object Ed25519 {
    private val P: BigInteger = BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)
    private val L: BigInteger =
        BigInteger.ONE.shiftLeft(252) + BigInteger("27742317777372353535851937790883648493")
    private val D: BigInteger =
        BigInteger("-121665").mod(P) * BigInteger("121666").modInverse(P) % P
    private val I: BigInteger = BigInteger.TWO.modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
    private val BASE_Y: BigInteger = BigInteger.valueOf(4) * BigInteger.valueOf(5).modInverse(P) % P
    private val BASE_X: BigInteger = recoverX(BASE_Y, sign = 0)

    private class Point(
        val x: BigInteger,
        val y: BigInteger,
    )

    private val BASE: Point = Point(BASE_X, BASE_Y)
    private val IDENTITY: Point = Point(BigInteger.ZERO, BigInteger.ONE)

    public class KeyPair(
        public val seed: ByteArray,
        public val publicKey: ByteArray,
    ) {
        public fun fingerprint(): String = Encodings.hexEncode(Sha256.digest(publicKey)).substring(0, 16)
    }

    public fun keyPairFromSeed(seed: ByteArray): KeyPair {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val hashed = Sha512.digest(seed)
        val scalar = clampScalar(hashed.copyOfRange(0, 32))
        val publicPoint = scalarMultiply(BASE, scalar)
        return KeyPair(seed.copyOf(), encodePoint(publicPoint))
    }

    public fun sign(
        keyPair: KeyPair,
        message: ByteArray,
    ): ByteArray {
        val hashed = Sha512.digest(keyPair.seed)
        val scalar = clampScalar(hashed.copyOfRange(0, 32))
        val prefix = hashed.copyOfRange(32, 64)
        val nonce = hashToScalar(prefix + message)
        val rPoint = scalarMultiply(BASE, nonce)
        val rEncoded = encodePoint(rPoint)
        val challenge = hashToScalar(rEncoded + keyPair.publicKey + message)
        val s = (nonce + challenge * scalar) % L
        return rEncoded + encodeLittleEndian(s, 32)
    }

    public fun verify(
        publicKey: ByteArray,
        message: ByteArray,
        signature: ByteArray,
    ): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        val s = decodeLittleEndian(signature.copyOfRange(32, 64))
        if (s >= L) return false
        val publicPoint = decodePoint(publicKey) ?: return false
        val rPoint = decodePoint(signature.copyOfRange(0, 32)) ?: return false
        if (isSmallOrder(publicPoint) || isSmallOrder(rPoint)) return false
        val challenge = hashToScalar(signature.copyOfRange(0, 32) + publicKey + message)
        val left = scalarMultiply(BASE, s)
        val right = addPoints(rPoint, scalarMultiply(publicPoint, challenge))
        return left.x == right.x && left.y == right.y
    }

    private fun clampScalar(bytes: ByteArray): BigInteger {
        val clamped = bytes.copyOf()
        clamped[0] = (clamped[0].toInt() and 248).toByte()
        clamped[31] = ((clamped[31].toInt() and 63) or 64).toByte()
        return decodeLittleEndian(clamped)
    }

    private fun hashToScalar(data: ByteArray): BigInteger = decodeLittleEndian(Sha512.digest(data)) % L

    private fun recoverX(
        y: BigInteger,
        sign: Int,
    ): BigInteger {
        val ySquared = y * y % P
        val numerator = (ySquared - BigInteger.ONE).mod(P)
        val denominator = (D * ySquared + BigInteger.ONE).mod(P)
        var x = numerator * denominator.modInverse(P) % P
        x = x.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P)
        val check = (x * x % P - numerator * denominator.modInverse(P)).mod(P)
        if (check != BigInteger.ZERO) {
            x = x * I % P
        }
        if ((x.testBit(0) && sign == 0) || (!x.testBit(0) && sign == 1)) {
            x = P - x
        }
        return x
    }

    private fun encodePoint(point: Point): ByteArray {
        val bytes = encodeLittleEndian(point.y, 32)
        if (point.x.testBit(0)) {
            bytes[31] = (bytes[31].toInt() or 0x80).toByte()
        }
        return bytes
    }

    private fun decodePoint(bytes: ByteArray): Point? {
        val sign = (bytes[31].toInt() ushr 7) and 1
        val yBytes = bytes.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
        val y = decodeLittleEndian(yBytes)
        if (y >= P) return null
        val x = recoverX(y, sign)
        // Confirm the point is on the curve: -x^2 + y^2 = 1 + d x^2 y^2.
        val xSquared = x * x % P
        val ySquared = y * y % P
        val left = (ySquared - xSquared).mod(P)
        val right = (BigInteger.ONE + D * xSquared % P * ySquared).mod(P)
        if (left != right) return null
        if (x == BigInteger.ZERO && sign == 1) return null
        return Point(x, y)
    }

    private fun isSmallOrder(point: Point): Boolean {
        // [8]P == identity marks the small-order subgroup.
        var result = point
        repeat(3) { result = addPoints(result, result) }
        return result.x == BigInteger.ZERO && result.y == BigInteger.ONE
    }

    private fun addPoints(
        a: Point,
        b: Point,
    ): Point {
        val x1x2 = a.x * b.x % P
        val y1y2 = a.y * b.y % P
        val dxxyy = D * x1x2 % P * y1y2 % P
        val xNumerator = (a.x * b.y + b.x * a.y).mod(P)
        val yNumerator = (y1y2 + x1x2).mod(P)
        val x = xNumerator * (BigInteger.ONE + dxxyy).mod(P).modInverse(P) % P
        val y = yNumerator * (BigInteger.ONE - dxxyy).mod(P).modInverse(P) % P
        return Point(x, y)
    }

    private fun scalarMultiply(
        point: Point,
        scalar: BigInteger,
    ): Point {
        var result = IDENTITY
        var addend = point
        var remaining = scalar
        while (remaining > BigInteger.ZERO) {
            if (remaining.testBit(0)) {
                result = addPoints(result, addend)
            }
            addend = addPoints(addend, addend)
            remaining = remaining.shiftRight(1)
        }
        return result
    }

    private fun encodeLittleEndian(
        value: BigInteger,
        size: Int,
    ): ByteArray {
        val out = ByteArray(size)
        var remaining = value
        for (i in 0 until size) {
            out[i] = remaining.and(BigInteger.valueOf(0xFF)).toByte()
            remaining = remaining.shiftRight(8)
        }
        return out
    }

    private fun decodeLittleEndian(bytes: ByteArray): BigInteger {
        var value = BigInteger.ZERO
        for (i in bytes.size - 1 downTo 0) {
            value = value.shiftLeft(8) + BigInteger.valueOf(bytes[i].toLong() and 0xFF)
        }
        return value
    }
}

/** Canonical signed manifest over a package's entries. */
public class PackageManifest(
    public val packageName: String,
    public val version: String,
    public val entries: List<ManifestEntry>,
) {
    public data class ManifestEntry(
        public val path: String,
        public val kind: String,
        public val size: Int,
        public val sha256Hex: String,
    )

    /** Deterministic text form; this exact byte string is what gets signed. */
    public fun canonicalText(): String {
        val out = StringBuilder()
        out.append("ma3dpak-manifest/1\n")
        out.append("name:").append(packageName).append('\n')
        out.append("version:").append(version).append('\n')
        for (entry in entries.sortedBy { it.path }) {
            out
                .append(entry.sha256Hex)
                .append(' ')
                .append(entry.size)
                .append(' ')
                .append(entry.kind)
                .append(' ')
                .append(entry.path)
                .append('\n')
        }
        return out.toString()
    }

    public fun digestHex(): String = Sha256.hexDigest(canonicalText())

    public companion object {
        public fun of(
            packageName: String,
            version: String,
            assetPackage: AssetPackage,
        ): PackageManifest =
            PackageManifest(
                packageName,
                version,
                assetPackage.entries.map { entry ->
                    ManifestEntry(
                        path = entry.path,
                        kind = entry.kind,
                        size = entry.originalSize,
                        sha256Hex = Sha256.hexDigest(assetPackage.extract(entry.path)),
                    )
                },
            )

        public fun parse(text: String): PackageManifest {
            val lines = text.split('\n').filter { it.isNotEmpty() }
            if (lines.isEmpty() || lines[0] != "ma3dpak-manifest/1") {
                throw BinaryFormatException("not a ma3dpak manifest")
            }
            var name = ""
            var version = ""
            val entries = mutableListOf<ManifestEntry>()
            for (line in lines.drop(1)) {
                when {
                    line.startsWith("name:") -> name = line.substring(5)
                    line.startsWith("version:") -> version = line.substring(8)
                    else -> {
                        val parts = line.split(' ', limit = 4)
                        if (parts.size != 4) throw BinaryFormatException("malformed manifest line: $line")
                        entries.add(
                            ManifestEntry(
                                path = parts[3],
                                kind = parts[2],
                                size =
                                    parts[1].toIntOrNull()
                                        ?: throw BinaryFormatException("manifest size not a number: $line"),
                                sha256Hex = parts[0],
                            ),
                        )
                    }
                }
            }
            return PackageManifest(name, version, entries)
        }
    }
}

public data class SignedPackage(
    public val packageBytes: ByteArray,
    public val manifest: PackageManifest,
    public val publicKey: ByteArray,
    public val signature: ByteArray,
) {
    public fun signerFingerprint(): String = Encodings.hexEncode(Sha256.digest(publicKey)).substring(0, 16)
}

public object PackageSigner {
    public fun sign(
        packageName: String,
        version: String,
        packageBytes: ByteArray,
        keyPair: Ed25519.KeyPair,
    ): SignedPackage {
        val assetPackage = AssetPackage.read(packageBytes)
        val manifest = PackageManifest.of(packageName, version, assetPackage)
        val signature = Ed25519.sign(keyPair, manifest.canonicalText().encodeToByteArray())
        return SignedPackage(packageBytes.copyOf(), manifest, keyPair.publicKey.copyOf(), signature)
    }

    /**
     * Verifies signature and content: the manifest must match the package
     * entry-for-entry and the signature must verify under [trustedKeys]
     * (empty means "any key, but report which one signed").
     */
    public fun verify(
        signed: SignedPackage,
        trustedKeys: List<ByteArray> = emptyList(),
    ): List<String> {
        val problems = mutableListOf<String>()
        if (trustedKeys.isNotEmpty() && trustedKeys.none { it.contentEquals(signed.publicKey) }) {
            problems.add("signer ${signed.signerFingerprint()} is not in the trust store")
        }
        val signatureValid =
            Ed25519.verify(
                signed.publicKey,
                signed.manifest.canonicalText().encodeToByteArray(),
                signed.signature,
            )
        if (!signatureValid) {
            problems.add("manifest signature does not verify")
        }
        val assetPackage =
            try {
                AssetPackage.read(signed.packageBytes)
            } catch (error: BinaryFormatException) {
                problems.add("package unreadable: ${error.message}")
                return problems
            }
        val actual = PackageManifest.of(signed.manifest.packageName, signed.manifest.version, assetPackage)
        val expectedByPath = signed.manifest.entries.associateBy { it.path }
        val actualByPath = actual.entries.associateBy { it.path }
        for (path in expectedByPath.keys - actualByPath.keys) {
            problems.add("signed entry missing from package: $path")
        }
        for (path in actualByPath.keys - expectedByPath.keys) {
            problems.add("unsigned entry present in package: $path")
        }
        for ((path, expected) in expectedByPath) {
            val found = actualByPath[path] ?: continue
            if (found.sha256Hex != expected.sha256Hex || found.size != expected.size) {
                problems.add("entry content differs from signed manifest: $path")
            }
        }
        return problems
    }

    /** Serializes a signed package: manifest, key, signature, then payload. */
    public fun encode(signed: SignedPackage): ByteArray {
        val writer = BinaryWriter()
        writer.writeString(signed.manifest.canonicalText())
        writer.writeByteArray(signed.publicKey)
        writer.writeByteArray(signed.signature)
        writer.writeByteArray(signed.packageBytes)
        return BinaryEnvelope.wrap(SIGNED_MAGIC, 1, writer.toByteArray())
    }

    public fun decode(bytes: ByteArray): SignedPackage {
        val payload = BinaryEnvelope.unwrap(SIGNED_MAGIC, 1, bytes).payload
        val reader = BinaryReader(payload)
        val manifest = PackageManifest.parse(reader.readString())
        val publicKey = reader.readByteArray()
        val signature = reader.readByteArray()
        val packageBytes = reader.readByteArray()
        return SignedPackage(packageBytes, manifest, publicKey, signature)
    }

    private const val SIGNED_MAGIC: String = "MSIG"
}

/** Entry-level delta between two package versions. */
public class PackageDelta(
    public val baseManifestDigest: String,
    public val targetManifestDigest: String,
    public val added: List<DeltaEntry>,
    public val changed: List<DeltaEntry>,
    public val removed: List<String>,
) {
    public class DeltaEntry(
        public val path: String,
        public val kind: String,
        public val isPatch: Boolean,
        public val payload: ByteArray,
        public val targetSha256Hex: String,
    )

    public val totalPayloadBytes: Int
        get() = added.sumOf { it.payload.size } + changed.sumOf { it.payload.size }

    public fun encode(): ByteArray {
        val writer = BinaryWriter()
        writer.writeString(baseManifestDigest)
        writer.writeString(targetManifestDigest)

        fun writeEntries(entries: List<DeltaEntry>) {
            writer.writeVarUInt(entries.size.toLong())
            for (entry in entries) {
                writer.writeString(entry.path)
                writer.writeString(entry.kind)
                writer.writeBoolean(entry.isPatch)
                writer.writeString(entry.targetSha256Hex)
                writer.writeByteArray(entry.payload)
            }
        }
        writeEntries(added)
        writeEntries(changed)
        writer.writeVarUInt(removed.size.toLong())
        for (path in removed) writer.writeString(path)
        return BinaryEnvelope.wrap(DELTA_MAGIC, 1, writer.toByteArray())
    }

    public companion object {
        private const val DELTA_MAGIC: String = "MDLT"

        public fun decode(bytes: ByteArray): PackageDelta {
            val payload = BinaryEnvelope.unwrap(DELTA_MAGIC, 1, bytes).payload
            val reader = BinaryReader(payload)
            val baseDigest = reader.readString()
            val targetDigest = reader.readString()

            fun readEntries(): List<DeltaEntry> {
                val count = reader.readVarUInt().toInt()
                if (count < 0 || count > 1_000_000) throw BinaryFormatException("implausible delta entry count $count")
                return List(count) {
                    DeltaEntry(
                        path = reader.readString(),
                        kind = reader.readString(),
                        isPatch = reader.readBoolean(),
                        targetSha256Hex = reader.readString(),
                        payload = reader.readByteArray(),
                    )
                }
            }
            val added = readEntries()
            val changed = readEntries()
            val removedCount = reader.readVarUInt().toInt()
            if (removedCount < 0 || removedCount > 1_000_000) {
                throw BinaryFormatException("implausible delta removal count $removedCount")
            }
            val removed = List(removedCount) { reader.readString() }
            return PackageDelta(baseDigest, targetDigest, added, changed, removed)
        }
    }
}

public object PackageDeltas {
    public fun create(
        baseName: String,
        baseVersion: String,
        baseBytes: ByteArray,
        targetName: String,
        targetVersion: String,
        targetBytes: ByteArray,
    ): PackageDelta {
        val base = AssetPackage.read(baseBytes)
        val target = AssetPackage.read(targetBytes)
        val baseManifest = PackageManifest.of(baseName, baseVersion, base)
        val targetManifest = PackageManifest.of(targetName, targetVersion, target)
        val basePaths = base.paths().toSet()
        val targetPaths = target.paths().toSet()
        val added = mutableListOf<PackageDelta.DeltaEntry>()
        val changed = mutableListOf<PackageDelta.DeltaEntry>()
        for (entry in target.entries) {
            val targetData = target.extract(entry.path)
            val targetHash = Sha256.hexDigest(targetData)
            when {
                entry.path !in basePaths ->
                    added.add(PackageDelta.DeltaEntry(entry.path, entry.kind, false, targetData, targetHash))
                else -> {
                    val baseData = base.extract(entry.path)
                    if (!baseData.contentEquals(targetData)) {
                        val patch = DeltaPatch.create(baseData, targetData)
                        if (patch.size < targetData.size) {
                            changed.add(PackageDelta.DeltaEntry(entry.path, entry.kind, true, patch, targetHash))
                        } else {
                            changed.add(PackageDelta.DeltaEntry(entry.path, entry.kind, false, targetData, targetHash))
                        }
                    }
                }
            }
        }
        val removed = (basePaths - targetPaths).sorted()
        return PackageDelta(
            baseManifestDigest = baseManifest.digestHex(),
            targetManifestDigest = targetManifest.digestHex(),
            added = added,
            changed = changed,
            removed = removed,
        )
    }

    /**
     * Applies [delta] to [baseBytes], producing the target package bytes.
     * The base must hash to the delta's base digest and every produced entry
     * to its signed target hash.
     */
    public fun apply(
        baseName: String,
        baseVersion: String,
        baseBytes: ByteArray,
        delta: PackageDelta,
    ): ByteArray {
        val base = AssetPackage.read(baseBytes)
        val baseManifest = PackageManifest.of(baseName, baseVersion, base)
        if (baseManifest.digestHex() != delta.baseManifestDigest) {
            throw BinaryFormatException("delta base digest mismatch: wrong base package version")
        }
        val contents = LinkedHashMap<String, Pair<String, ByteArray>>()
        for (entry in base.entries) {
            contents[entry.path] = entry.kind to base.extract(entry.path)
        }
        for (path in delta.removed) {
            contents.remove(path)
        }
        for (entry in delta.added) {
            verifyEntryHash(entry, entry.payload)
            contents[entry.path] = entry.kind to entry.payload.copyOf()
        }
        for (entry in delta.changed) {
            val baseData =
                contents[entry.path]?.second
                    ?: throw BinaryFormatException("delta changes missing entry: ${entry.path}")
            val targetData = if (entry.isPatch) DeltaPatch.apply(baseData, entry.payload) else entry.payload
            verifyEntryHash(entry, targetData)
            contents[entry.path] = entry.kind to targetData.copyOf()
        }
        val builder = PackageBuilder()
        for ((path, kindAndData) in contents.toSortedMap()) {
            builder.add(path, kindAndData.first, kindAndData.second)
        }
        return builder.build()
    }

    private fun verifyEntryHash(
        entry: PackageDelta.DeltaEntry,
        data: ByteArray,
    ) {
        if (Sha256.hexDigest(data) != entry.targetSha256Hex) {
            throw BinaryFormatException("delta entry ${entry.path} does not hash to its target")
        }
    }
}

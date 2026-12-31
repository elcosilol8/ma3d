package dev.ma3d.assets

/**
 * Text encodings implemented from their RFCs: Base64 (standard and URL-safe),
 * Base32, Base16/hex, percent-encoding, and strict UTF-8 validation/decoding.
 */
public object Encodings {
    private const val BASE64_ALPHABET: String =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val BASE64_URL_ALPHABET: String =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private const val BASE32_ALPHABET: String = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val HEX_DIGITS: String = "0123456789abcdef"

    public fun base64Encode(
        bytes: ByteArray,
        urlSafe: Boolean = false,
        padding: Boolean = true,
    ): String {
        val alphabet = if (urlSafe) BASE64_URL_ALPHABET else BASE64_ALPHABET
        val builder = StringBuilder()
        var i = 0
        while (i + 3 <= bytes.size) {
            val triple =
                ((bytes[i].toInt() and 0xFF) shl 16) or
                    ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                    (bytes[i + 2].toInt() and 0xFF)
            builder.append(alphabet[(triple shr 18) and 0x3F])
            builder.append(alphabet[(triple shr 12) and 0x3F])
            builder.append(alphabet[(triple shr 6) and 0x3F])
            builder.append(alphabet[triple and 0x3F])
            i += 3
        }
        val remaining = bytes.size - i
        if (remaining == 1) {
            val value = (bytes[i].toInt() and 0xFF) shl 16
            builder.append(alphabet[(value shr 18) and 0x3F])
            builder.append(alphabet[(value shr 12) and 0x3F])
            if (padding) builder.append("==")
        } else if (remaining == 2) {
            val value =
                ((bytes[i].toInt() and 0xFF) shl 16) or
                    ((bytes[i + 1].toInt() and 0xFF) shl 8)
            builder.append(alphabet[(value shr 18) and 0x3F])
            builder.append(alphabet[(value shr 12) and 0x3F])
            builder.append(alphabet[(value shr 6) and 0x3F])
            if (padding) builder.append('=')
        }
        return builder.toString()
    }

    public fun base64Decode(text: String): ByteArray {
        val cleaned = text.filter { !it.isWhitespace() }
        val values = IntArray(cleaned.length)
        var paddingCount = 0
        for (i in cleaned.indices) {
            val c = cleaned[i]
            values[i] =
                when {
                    c == '=' -> {
                        paddingCount++
                        0
                    }
                    c in 'A'..'Z' -> c - 'A'
                    c in 'a'..'z' -> c - 'a' + 26
                    c in '0'..'9' -> c - '0' + 52
                    c == '+' || c == '-' -> 62
                    c == '/' || c == '_' -> 63
                    else -> throw IllegalArgumentException("invalid base64 character: $c")
                }
        }
        require(paddingCount <= 2) { "too much base64 padding" }
        val fullGroups = cleaned.length / 4
        val remainder = cleaned.length % 4
        require(remainder != 1) { "invalid base64 length" }
        val outputSize =
            fullGroups * 3 - paddingCount +
                when (remainder) {
                    2 -> 1
                    3 -> 2
                    else -> 0
                }
        val result = ByteArray(outputSize)
        var outIndex = 0
        var i = 0
        while (i + 4 <= cleaned.length) {
            val triple =
                (values[i] shl 18) or (values[i + 1] shl 12) or
                    (values[i + 2] shl 6) or values[i + 3]
            if (outIndex < outputSize) result[outIndex++] = (triple shr 16).toByte()
            if (outIndex < outputSize) result[outIndex++] = (triple shr 8).toByte()
            if (outIndex < outputSize) result[outIndex++] = triple.toByte()
            i += 4
        }
        if (remainder == 2) {
            val value = (values[i] shl 18) or (values[i + 1] shl 12)
            result[outIndex] = (value shr 16).toByte()
        } else if (remainder == 3) {
            val value = (values[i] shl 18) or (values[i + 1] shl 12) or (values[i + 2] shl 6)
            result[outIndex] = (value shr 16).toByte()
            result[outIndex + 1] = (value shr 8).toByte()
        }
        return result
    }

    public fun base32Encode(
        bytes: ByteArray,
        padding: Boolean = true,
    ): String {
        val builder = StringBuilder()
        var buffer = 0
        var bitsLeft = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                bitsLeft -= 5
                builder.append(BASE32_ALPHABET[(buffer shr bitsLeft) and 0x1F])
            }
        }
        if (bitsLeft > 0) {
            builder.append(BASE32_ALPHABET[(buffer shl (5 - bitsLeft)) and 0x1F])
        }
        if (padding) {
            while (builder.length % 8 != 0) builder.append('=')
        }
        return builder.toString()
    }

    public fun base32Decode(text: String): ByteArray {
        val cleaned = text.filter { !it.isWhitespace() && it != '=' }.uppercase()
        val result = mutableListOf<Byte>()
        var buffer = 0
        var bitsLeft = 0
        for (c in cleaned) {
            val value = BASE32_ALPHABET.indexOf(c)
            require(value >= 0) { "invalid base32 character: $c" }
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                result.add((buffer shr bitsLeft).toByte())
            }
        }
        return ByteArray(result.size) { result[it] }
    }

    public fun hexEncode(
        bytes: ByteArray,
        uppercase: Boolean = false,
    ): String {
        val builder = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            builder.append(HEX_DIGITS[value shr 4])
            builder.append(HEX_DIGITS[value and 0x0F])
        }
        val result = builder.toString()
        return if (uppercase) result.uppercase() else result
    }

    public fun hexDecode(text: String): ByteArray {
        val cleaned =
            text
                .trim()
                .removePrefix("0x")
                .removePrefix("0X")
                .filter { !it.isWhitespace() }
        require(cleaned.length % 2 == 0) { "hex string must have even length" }
        return ByteArray(cleaned.length / 2) { i ->
            val high = hexValue(cleaned[i * 2])
            val low = hexValue(cleaned[i * 2 + 1])
            ((high shl 4) or low).toByte()
        }
    }

    private fun hexValue(c: Char): Int =
        when (c) {
            in '0'..'9' -> c - '0'
            in 'a'..'f' -> c - 'a' + 10
            in 'A'..'F' -> c - 'A' + 10
            else -> throw IllegalArgumentException("invalid hex character: $c")
        }

    /** RFC 3986 percent-encoding of the UTF-8 form; unreserved chars pass through. */
    public fun percentEncode(text: String): String {
        val builder = StringBuilder()
        for (byte in text.encodeToByteArray()) {
            val value = byte.toInt() and 0xFF
            val c = value.toChar()
            if (c in 'A'..'Z' ||
                c in 'a'..'z' ||
                c in '0'..'9' ||
                c == '-' ||
                c == '_' ||
                c == '.' ||
                c == '~'
            ) {
                builder.append(c)
            } else {
                builder.append('%')
                builder.append(HEX_DIGITS[value shr 4].uppercaseChar())
                builder.append(HEX_DIGITS[value and 0x0F].uppercaseChar())
            }
        }
        return builder.toString()
    }

    public fun percentDecode(text: String): String {
        val bytes = mutableListOf<Byte>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                c == '%' -> {
                    require(i + 2 < text.length) { "truncated percent escape" }
                    val value = hexValue(text[i + 1]) * 16 + hexValue(text[i + 2])
                    bytes.add(value.toByte())
                    i += 3
                }
                c == '+' -> {
                    bytes.add(' '.code.toByte())
                    i++
                }
                else -> {
                    for (byte in c.toString().encodeToByteArray()) bytes.add(byte)
                    i++
                }
            }
        }
        return ByteArray(bytes.size) { bytes[it] }.decodeToString()
    }

    /** Strict UTF-8 validation: rejects overlong forms, surrogates and truncation. */
    public fun isValidUtf8(bytes: ByteArray): Boolean {
        var i = 0
        while (i < bytes.size) {
            val first = bytes[i].toInt() and 0xFF
            when {
                first < 0x80 -> i++
                first in 0xC2..0xDF -> {
                    if (i + 1 >= bytes.size || !isContinuation(bytes[i + 1])) return false
                    i += 2
                }
                first == 0xE0 -> {
                    if (i + 2 >= bytes.size) return false
                    val second = bytes[i + 1].toInt() and 0xFF
                    if (second !in 0xA0..0xBF || !isContinuation(bytes[i + 2])) return false
                    i += 3
                }
                first in 0xE1..0xEC || first in 0xEE..0xEF -> {
                    if (i + 2 >= bytes.size) return false
                    if (!isContinuation(bytes[i + 1]) || !isContinuation(bytes[i + 2])) return false
                    i += 3
                }
                first == 0xED -> {
                    if (i + 2 >= bytes.size) return false
                    val second = bytes[i + 1].toInt() and 0xFF
                    if (second !in 0x80..0x9F || !isContinuation(bytes[i + 2])) return false
                    i += 3
                }
                first == 0xF0 -> {
                    if (i + 3 >= bytes.size) return false
                    val second = bytes[i + 1].toInt() and 0xFF
                    if (second !in 0x90..0xBF) return false
                    if (!isContinuation(bytes[i + 2]) || !isContinuation(bytes[i + 3])) return false
                    i += 4
                }
                first in 0xF1..0xF3 -> {
                    if (i + 3 >= bytes.size) return false
                    if (!isContinuation(bytes[i + 1]) ||
                        !isContinuation(bytes[i + 2]) ||
                        !isContinuation(bytes[i + 3])
                    ) {
                        return false
                    }
                    i += 4
                }
                first == 0xF4 -> {
                    if (i + 3 >= bytes.size) return false
                    val second = bytes[i + 1].toInt() and 0xFF
                    if (second !in 0x80..0x8F) return false
                    if (!isContinuation(bytes[i + 2]) || !isContinuation(bytes[i + 3])) return false
                    i += 4
                }
                else -> return false
            }
        }
        return true
    }

    private fun isContinuation(byte: Byte): Boolean = (byte.toInt() and 0xC0) == 0x80

    /** Decodes UTF-8 code points (validates first). */
    public fun utf8CodePoints(bytes: ByteArray): IntArray {
        require(isValidUtf8(bytes)) { "invalid UTF-8" }
        val result = mutableListOf<Int>()
        var i = 0
        while (i < bytes.size) {
            val first = bytes[i].toInt() and 0xFF
            when {
                first < 0x80 -> {
                    result.add(first)
                    i++
                }
                first < 0xE0 -> {
                    result.add(((first and 0x1F) shl 6) or (bytes[i + 1].toInt() and 0x3F))
                    i += 2
                }
                first < 0xF0 -> {
                    result.add(
                        ((first and 0x0F) shl 12) or
                            ((bytes[i + 1].toInt() and 0x3F) shl 6) or
                            (bytes[i + 2].toInt() and 0x3F),
                    )
                    i += 3
                }
                else -> {
                    result.add(
                        ((first and 0x07) shl 18) or
                            ((bytes[i + 1].toInt() and 0x3F) shl 12) or
                            ((bytes[i + 2].toInt() and 0x3F) shl 6) or
                            (bytes[i + 3].toInt() and 0x3F),
                    )
                    i += 4
                }
            }
        }
        return result.toIntArray()
    }

    public fun utf8EncodeCodePoints(codePoints: IntArray): ByteArray {
        val result = mutableListOf<Byte>()
        for (codePoint in codePoints) {
            require(codePoint in 0..0x10FFFF && codePoint !in 0xD800..0xDFFF) {
                "invalid code point: $codePoint"
            }
            when {
                codePoint < 0x80 -> result.add(codePoint.toByte())
                codePoint < 0x800 -> {
                    result.add((0xC0 or (codePoint shr 6)).toByte())
                    result.add((0x80 or (codePoint and 0x3F)).toByte())
                }
                codePoint < 0x10000 -> {
                    result.add((0xE0 or (codePoint shr 12)).toByte())
                    result.add((0x80 or ((codePoint shr 6) and 0x3F)).toByte())
                    result.add((0x80 or (codePoint and 0x3F)).toByte())
                }
                else -> {
                    result.add((0xF0 or (codePoint shr 18)).toByte())
                    result.add((0x80 or ((codePoint shr 12) and 0x3F)).toByte())
                    result.add((0x80 or ((codePoint shr 6) and 0x3F)).toByte())
                    result.add((0x80 or (codePoint and 0x3F)).toByte())
                }
            }
        }
        return ByteArray(result.size) { result[it] }
    }

    /** UTF-16LE/BE decoding with surrogate pair handling. */
    public fun utf16Decode(
        bytes: ByteArray,
        littleEndian: Boolean = true,
    ): String {
        require(bytes.size % 2 == 0) { "UTF-16 byte count must be even" }
        val builder = StringBuilder()
        var i = 0
        while (i < bytes.size) {
            val unit = readUtf16Unit(bytes, i, littleEndian)
            i += 2
            if (unit in 0xD800..0xDBFF && i < bytes.size) {
                val next = readUtf16Unit(bytes, i, littleEndian)
                require(next in 0xDC00..0xDFFF) { "unpaired high surrogate in UTF-16" }
                i += 2
                val codePoint = 0x10000 + ((unit - 0xD800) shl 10) + (next - 0xDC00)
                builder.appendCodePoint(codePoint)
            } else {
                require(unit !in 0xDC00..0xDFFF) { "unpaired low surrogate in UTF-16" }
                builder.append(unit.toChar())
            }
        }
        return builder.toString()
    }

    private fun readUtf16Unit(
        bytes: ByteArray,
        offset: Int,
        littleEndian: Boolean,
    ): Int {
        val first = bytes[offset].toInt() and 0xFF
        val second = bytes[offset + 1].toInt() and 0xFF
        return if (littleEndian) first or (second shl 8) else (first shl 8) or second
    }

    public fun utf16Encode(
        text: String,
        littleEndian: Boolean = true,
    ): ByteArray {
        val result = ByteArray(text.length * 2)
        for (i in text.indices) {
            val unit = text[i].code
            if (littleEndian) {
                result[i * 2] = (unit and 0xFF).toByte()
                result[i * 2 + 1] = (unit shr 8).toByte()
            } else {
                result[i * 2] = (unit shr 8).toByte()
                result[i * 2 + 1] = (unit and 0xFF).toByte()
            }
        }
        return result
    }
}

private fun StringBuilder.appendCodePoint(codePoint: Int) {
    if (codePoint < 0x10000) {
        append(codePoint.toChar())
    } else {
        val value = codePoint - 0x10000
        append((0xD800 + (value shr 10)).toChar())
        append((0xDC00 + (value and 0x3FF)).toChar())
    }
}

/** RFC 4122 UUID: parsing, formatting, v4 from supplied randomness, v5 name-based. */
public data class Uuid(
    public val mostSignificantBits: Long,
    public val leastSignificantBits: Long,
) {
    public val version: Int get() = ((mostSignificantBits ushr 12) and 0xF).toInt()
    public val variant: Int get() = ((leastSignificantBits ushr 62) and 0x3).toInt()

    override fun toString(): String {
        fun hex(
            value: Long,
            digits: Int,
        ): String =
            value
                .toULong()
                .toString(16)
                .padStart(digits, '0')
                .takeLast(digits)
        return hex(mostSignificantBits ushr 32, 8) + "-" +
            hex(mostSignificantBits ushr 16, 4) + "-" +
            hex(mostSignificantBits, 4) + "-" +
            hex(leastSignificantBits ushr 48, 4) + "-" +
            hex(leastSignificantBits, 12)
    }

    public fun toBytes(): ByteArray {
        val result = ByteArray(16)
        for (i in 0 until 8) {
            result[i] = (mostSignificantBits ushr (56 - i * 8)).toByte()
            result[8 + i] = (leastSignificantBits ushr (56 - i * 8)).toByte()
        }
        return result
    }

    public companion object {
        public val NIL: Uuid = Uuid(0L, 0L)
        public val NAMESPACE_DNS: Uuid = parse("6ba7b810-9dad-11d1-80b4-00c04fd430c8")
        public val NAMESPACE_URL: Uuid = parse("6ba7b811-9dad-11d1-80b4-00c04fd430c8")
        public val NAMESPACE_OID: Uuid = parse("6ba7b812-9dad-11d1-80b4-00c04fd430c8")
        public val NAMESPACE_X500: Uuid = parse("6ba7b814-9dad-11d1-80b4-00c04fd430c8")

        public fun parse(text: String): Uuid {
            val cleaned = text.trim().removeSurrounding("{", "}").replace("-", "")
            require(cleaned.length == 32) { "UUID must have 32 hex digits: $text" }
            val bytes = Encodings.hexDecode(cleaned)
            return fromBytes(bytes)
        }

        public fun fromBytes(bytes: ByteArray): Uuid {
            require(bytes.size == 16) { "UUID needs 16 bytes" }
            var msb = 0L
            var lsb = 0L
            for (i in 0 until 8) {
                msb = (msb shl 8) or (bytes[i].toLong() and 0xFF)
                lsb = (lsb shl 8) or (bytes[8 + i].toLong() and 0xFF)
            }
            return Uuid(msb, lsb)
        }

        /** Version 4 from 16 caller-supplied random bytes (deterministic in tests). */
        public fun v4(randomBytes: ByteArray): Uuid {
            require(randomBytes.size == 16) { "v4 needs 16 random bytes" }
            val bytes = randomBytes.copyOf()
            bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x40).toByte()
            bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
            return fromBytes(bytes)
        }

        /** Version 5: SHA-1 of namespace bytes + name, per RFC 4122 section 4.3. */
        public fun v5(
            namespace: Uuid,
            name: String,
        ): Uuid {
            val hash = Sha1.digest(namespace.toBytes() + name.encodeToByteArray())
            val bytes = hash.copyOf(16)
            bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x50).toByte()
            bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte()
            return fromBytes(bytes)
        }

        /** Deterministic asset UUID from a logical path (v5 over the URL namespace). */
        public fun forAssetPath(logicalPath: String): Uuid = v5(NAMESPACE_URL, AssetId.normalizePath(logicalPath))
    }
}

package dev.ma3d.rotlang

import java.security.MessageDigest
import java.util.zip.CRC32

/**
 * Canonical binary encoding of [RotValue] data: the byte form save games,
 * replay logs, network snapshots and asset cooking store when JSON text is
 * too large or too loose.
 *
 * Canonical means one value has exactly one encoding: map keys are sorted,
 * integers use minimal-length zigzag varints, floats keep their exact IEEE
 * bits (so `-0.0` and every NaN payload survive a round trip), and strings
 * are length-prefixed UTF-8. Two encodings are therefore byte-equal exactly
 * when the values are structurally equal, which is what makes
 * [RotBinary.fingerprint] usable as a content hash for determinism checks
 * and replay verification.
 *
 * Frame layout:
 *
 * ```
 * magic "ROTB" | version byte | payload | CRC-32 of everything before it
 * ```
 *
 * Payload tags: `0` null, `1` unit, `2` false, `3` true, `4` int
 * (zigzag varint), `5` float (8 bytes, big-endian raw bits), `6` string
 * (varint byte length + UTF-8), `7` list (varint count + items), `8` map
 * (varint count + sorted key/value pairs; keys are raw length-prefixed
 * UTF-8 without a tag).
 *
 * Function values are not data and are rejected with a typed
 * `binary.function_not_serializable` error instead of being silently
 * dropped: a save file must never resurrect a closure. Every failure is a
 * [RotError] value, never an exception, and decoding enforces size, depth
 * and element limits before allocating, so a corrupt or hostile save cannot
 * exhaust memory.
 */
public object RotBinary {
    /** Current frame version written by [encode]. */
    public const val VERSION: Int = 1

    private val MAGIC: ByteArray = byteArrayOf('R'.code.toByte(), 'O'.code.toByte(), 'T'.code.toByte(), 'B'.code.toByte())

    private const val TAG_NULL: Int = 0
    private const val TAG_UNIT: Int = 1
    private const val TAG_FALSE: Int = 2
    private const val TAG_TRUE: Int = 3
    private const val TAG_INT: Int = 4
    private const val TAG_FLOAT: Int = 5
    private const val TAG_STRING: Int = 6
    private const val TAG_LIST: Int = 7
    private const val TAG_MAP: Int = 8

    /** Resource limits applied by [encode] and [decode]. */
    public data class Limits(
        /** Largest accepted frame (encode result or decode input), in bytes. */
        public val maxBytes: Int = 16 * 1024 * 1024,
        /** Deepest list/map nesting accepted. */
        public val maxDepth: Int = 128,
        /** Largest element count of any single list or map. */
        public val maxElements: Int = 1_000_000,
        /** Largest single string, in UTF-8 bytes. */
        public val maxStringBytes: Int = 4 * 1024 * 1024,
    ) {
        init {
            require(maxBytes >= 16) { "maxBytes must hold at least a minimal frame" }
            require(maxDepth >= 1) { "maxDepth must be positive" }
            require(maxElements >= 0) { "maxElements must not be negative" }
            require(maxStringBytes >= 0) { "maxStringBytes must not be negative" }
        }
    }

    /** Encodes [value] into a complete frame, or a typed error. */
    public fun encode(
        value: RotValue,
        limits: Limits = Limits(),
    ): RotOutcome<ByteArray> {
        val writer = Writer(limits)
        val failure = writer.writeValue(value, depth = 0)
        if (failure != null) return rotErr(failure)
        val payload = writer.bytes()
        val frameSize = MAGIC.size + 1 + payload.size + 4
        if (frameSize > limits.maxBytes) {
            return rotErr(RotError.limitExceeded("binary frame of $frameSize bytes", limits.maxBytes.toLong()))
        }
        val frame = ByteArray(frameSize)
        MAGIC.copyInto(frame, 0)
        frame[MAGIC.size] = VERSION.toByte()
        payload.copyInto(frame, MAGIC.size + 1)
        val crc = CRC32()
        crc.update(frame, 0, frameSize - 4)
        writeInt32(frame, frameSize - 4, crc.value.toInt())
        return rotOk(frame)
    }

    /** Decodes a complete frame produced by [encode], or a typed error. */
    public fun decode(
        frame: ByteArray,
        limits: Limits = Limits(),
    ): RotOutcome<RotValue> {
        if (frame.size > limits.maxBytes) {
            return rotErr(RotError.limitExceeded("binary frame of ${frame.size} bytes", limits.maxBytes.toLong()))
        }
        val minimum = MAGIC.size + 1 + 1 + 4
        if (frame.size < minimum) {
            return rotErr(corrupt("frame of ${frame.size} bytes is shorter than the $minimum-byte minimum"))
        }
        for (index in MAGIC.indices) {
            if (frame[index] != MAGIC[index]) return rotErr(corrupt("bad magic; not a RotBinary frame"))
        }
        val version = frame[MAGIC.size].toInt() and 0xFF
        if (version != VERSION) {
            return rotErr(
                RotError(
                    "binary.unsupported_version",
                    "RotBinary frame version $version is not supported (expected $VERSION)",
                    mapOf("version" to RotValue.IntValue(version.toLong())),
                ),
            )
        }
        val storedCrc = readInt32(frame, frame.size - 4)
        val crc = CRC32()
        crc.update(frame, 0, frame.size - 4)
        if (crc.value.toInt() != storedCrc) {
            return rotErr(corrupt("CRC-32 mismatch; the frame is damaged or truncated"))
        }
        val reader = Reader(frame, MAGIC.size + 1, frame.size - 4, limits)
        val value =
            when (val result = reader.readValue(depth = 0)) {
                is RotResult.Ok -> result.value
                is RotResult.Err -> return rotErr(result.error)
            }
        if (!reader.exhausted()) {
            return rotErr(corrupt("${reader.remaining()} trailing byte(s) after the payload value"))
        }
        return rotOk(value)
    }

    /**
     * True when [frame] decodes and re-encodes to the identical bytes,
     * i.e. it is the canonical form of its value. Non-canonical frames
     * (unsorted map keys, overlong varints) still decode, but tooling that
     * hashes saves should insist on canonical input.
     */
    public fun isCanonical(frame: ByteArray): Boolean =
        when (val decoded = decode(frame)) {
            is RotResult.Err -> false
            is RotResult.Ok ->
                when (val encoded = encode(decoded.value)) {
                    is RotResult.Err -> false
                    is RotResult.Ok -> encoded.value.contentEquals(frame)
                }
        }

    /** Exact encoded size of [value] in bytes, or null when it cannot encode. */
    public fun encodedSize(
        value: RotValue,
        limits: Limits = Limits(),
    ): Int? = (encode(value, limits) as? RotResult.Ok)?.value?.size

    /**
     * SHA-256 hex fingerprint of the canonical encoding. Equal values
     * fingerprint equally regardless of map insertion order, so this is the
     * hash replays and lockstep networking compare per tick.
     */
    public fun fingerprint(value: RotValue): RotOutcome<String> =
        when (val encoded = encode(value)) {
            is RotResult.Err -> rotErr(encoded.error)
            is RotResult.Ok -> rotOk(sha256Hex(encoded.value))
        }

    /** Lowercase hex of [bytes]; the text form of a frame for logs and fixtures. */
    public fun toHex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            out.append(digits[value ushr 4])
            out.append(digits[value and 0x0F])
        }
        return out.toString()
    }

    /** Parses hex (either case, no separators) back to bytes, or a typed error. */
    public fun fromHex(text: String): RotOutcome<ByteArray> {
        if (text.length % 2 != 0) return rotErr(corrupt("hex text has odd length ${text.length}"))
        val out = ByteArray(text.length / 2)
        var index = 0
        while (index < out.size) {
            val high = hexDigit(text[index * 2]) ?: return rotErr(corrupt("invalid hex digit '${text[index * 2]}'"))
            val low = hexDigit(text[index * 2 + 1]) ?: return rotErr(corrupt("invalid hex digit '${text[index * 2 + 1]}'"))
            out[index] = ((high shl 4) or low).toByte()
            index += 1
        }
        return rotOk(out)
    }

    /** Encodes [value] and renders the frame as hex, or a typed error. */
    public fun encodeToHex(value: RotValue): RotOutcome<String> =
        when (val encoded = encode(value)) {
            is RotResult.Err -> rotErr(encoded.error)
            is RotResult.Ok -> rotOk(toHex(encoded.value))
        }

    /** Parses hex text and decodes the frame it holds, or a typed error. */
    public fun decodeHex(text: String): RotOutcome<RotValue> =
        when (val bytes = fromHex(text)) {
            is RotResult.Err -> rotErr(bytes.error)
            is RotResult.Ok -> decode(bytes.value)
        }

    private fun hexDigit(char: Char): Int? =
        when (char) {
            in '0'..'9' -> char - '0'
            in 'a'..'f' -> char - 'a' + 10
            in 'A'..'F' -> char - 'A' + 10
            else -> null
        }

    private fun corrupt(message: String): RotError = RotError("binary.corrupt", message)

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { byte -> "%02x".format(byte) }

    private fun writeInt32(
        target: ByteArray,
        offset: Int,
        value: Int,
    ) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }

    private fun readInt32(
        source: ByteArray,
        offset: Int,
    ): Int =
        ((source[offset].toInt() and 0xFF) shl 24) or
            ((source[offset + 1].toInt() and 0xFF) shl 16) or
            ((source[offset + 2].toInt() and 0xFF) shl 8) or
            (source[offset + 3].toInt() and 0xFF)

    private class Writer(
        private val limits: Limits,
    ) {
        private var buffer = ByteArray(256)
        private var size = 0

        fun bytes(): ByteArray = buffer.copyOf(size)

        private fun push(byte: Int) {
            if (size == buffer.size) buffer = buffer.copyOf(buffer.size * 2)
            buffer[size] = byte.toByte()
            size += 1
        }

        private fun pushAll(bytes: ByteArray) {
            for (byte in bytes) push(byte.toInt())
        }

        private fun writeVarint(value: Long) {
            var remaining = value
            while (true) {
                val low = (remaining and 0x7F).toInt()
                remaining = remaining ushr 7
                if (remaining == 0L) {
                    push(low)
                    return
                }
                push(low or 0x80)
            }
        }

        private fun writeZigzag(value: Long) = writeVarint((value shl 1) xor (value shr 63))

        /** Returns the failure, or null after writing [value] completely. */
        fun writeValue(
            value: RotValue,
            depth: Int,
        ): RotError? {
            if (depth > limits.maxDepth) {
                return RotError.limitExceeded("value nested deeper than ${limits.maxDepth}", limits.maxDepth.toLong())
            }
            return when (value) {
                RotValue.NullValue -> {
                    push(TAG_NULL)
                    null
                }
                RotValue.UnitValue -> {
                    push(TAG_UNIT)
                    null
                }
                is RotValue.BoolValue -> {
                    push(if (value.value) TAG_TRUE else TAG_FALSE)
                    null
                }
                is RotValue.IntValue -> {
                    push(TAG_INT)
                    writeZigzag(value.value)
                    null
                }
                is RotValue.FloatValue -> {
                    push(TAG_FLOAT)
                    val bits = value.value.toRawBits()
                    for (shift in 56 downTo 0 step 8) push((bits ushr shift).toInt())
                    null
                }
                is RotValue.StringValue -> writeString(value.value, tagged = true)
                is RotValue.ListValue -> writeList(value, depth)
                is RotValue.MapValue -> writeMap(value, depth)
                is RotValue.FunctionValue ->
                    RotError(
                        "binary.function_not_serializable",
                        "function '${value.functionName}' is behaviour, not data, and cannot be stored",
                        mapOf("function" to RotValue.StringValue(value.functionName)),
                    )
            }
        }

        private fun writeString(
            text: String,
            tagged: Boolean,
        ): RotError? {
            val utf8 = text.toByteArray(Charsets.UTF_8)
            if (utf8.size > limits.maxStringBytes) {
                return RotError.limitExceeded("string of ${utf8.size} bytes", limits.maxStringBytes.toLong())
            }
            if (tagged) push(TAG_STRING)
            writeVarint(utf8.size.toLong())
            pushAll(utf8)
            return null
        }

        private fun writeList(
            value: RotValue.ListValue,
            depth: Int,
        ): RotError? {
            if (value.values.size > limits.maxElements) {
                return RotError.limitExceeded("list of ${value.values.size} elements", limits.maxElements.toLong())
            }
            push(TAG_LIST)
            writeVarint(value.values.size.toLong())
            for (element in value.values) {
                val failure = writeValue(element, depth + 1)
                if (failure != null) return failure
            }
            return null
        }

        private fun writeMap(
            value: RotValue.MapValue,
            depth: Int,
        ): RotError? {
            if (value.entries.size > limits.maxElements) {
                return RotError.limitExceeded("map of ${value.entries.size} entries", limits.maxElements.toLong())
            }
            push(TAG_MAP)
            writeVarint(value.entries.size.toLong())
            // Canonical order: keys sorted by their UTF-8 bytes, which for
            // valid UTF-8 is also code-point order.
            val sorted = value.entries.entries.sortedWith { left, right -> compareUtf8(left.key, right.key) }
            for ((key, entryValue) in sorted) {
                val keyFailure = writeString(key, tagged = false)
                if (keyFailure != null) return keyFailure
                val valueFailure = writeValue(entryValue, depth + 1)
                if (valueFailure != null) return valueFailure
            }
            return null
        }

        private fun compareUtf8(
            left: String,
            right: String,
        ): Int {
            val a = left.toByteArray(Charsets.UTF_8)
            val b = right.toByteArray(Charsets.UTF_8)
            val common = minOf(a.size, b.size)
            for (index in 0 until common) {
                val diff = (a[index].toInt() and 0xFF) - (b[index].toInt() and 0xFF)
                if (diff != 0) return diff
            }
            return a.size - b.size
        }
    }

    private class Reader(
        private val source: ByteArray,
        start: Int,
        private val end: Int,
        private val limits: Limits,
    ) {
        private var position = start

        fun exhausted(): Boolean = position >= end

        fun remaining(): Int = end - position

        private fun readByte(): Int? = if (position >= end) null else source[position++].toInt() and 0xFF

        private fun readVarint(): Long? {
            var result = 0L
            var shift = 0
            while (true) {
                val byte = readByte() ?: return null
                if (shift == 63 && byte > 1) return null // would overflow 64 bits
                result = result or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
                if (shift > 63) return null
            }
        }

        private fun readCount(what: String): RotOutcome<Int> {
            val count = readVarint() ?: return rotErr(corrupt("truncated $what count"))
            if (count < 0 || count > limits.maxElements) {
                return rotErr(RotError.limitExceeded("$what count $count", limits.maxElements.toLong()))
            }
            return rotOk(count.toInt())
        }

        private fun readRawString(): RotOutcome<String> {
            val length = readVarint() ?: return rotErr(corrupt("truncated string length"))
            if (length < 0 || length > limits.maxStringBytes) {
                return rotErr(RotError.limitExceeded("string of $length bytes", limits.maxStringBytes.toLong()))
            }
            if (length > remaining()) return rotErr(corrupt("string of $length bytes overruns the frame"))
            val bytes = source.copyOfRange(position, position + length.toInt())
            position += length.toInt()
            val text = String(bytes, Charsets.UTF_8)
            // Reject invalid UTF-8 instead of silently storing replacement
            // characters: re-encoding must reproduce the input bytes.
            if (!text.toByteArray(Charsets.UTF_8).contentEquals(bytes)) {
                return rotErr(corrupt("string payload is not valid UTF-8"))
            }
            return rotOk(text)
        }

        fun readValue(depth: Int): RotOutcome<RotValue> {
            if (depth > limits.maxDepth) {
                return rotErr(RotError.limitExceeded("value nested deeper than ${limits.maxDepth}", limits.maxDepth.toLong()))
            }
            val tag = readByte() ?: return rotErr(corrupt("truncated payload"))
            return when (tag) {
                TAG_NULL -> rotOk(RotValue.NullValue)
                TAG_UNIT -> rotOk(RotValue.UnitValue)
                TAG_FALSE -> rotOk(RotValue.BoolValue(false))
                TAG_TRUE -> rotOk(RotValue.BoolValue(true))
                TAG_INT -> readInt()
                TAG_FLOAT -> readFloat()
                TAG_STRING ->
                    when (val text = readRawString()) {
                        is RotResult.Ok -> rotOk(RotValue.StringValue(text.value))
                        is RotResult.Err -> rotErr(text.error)
                    }
                TAG_LIST -> readList(depth)
                TAG_MAP -> readMap(depth)
                else -> rotErr(corrupt("unknown payload tag $tag"))
            }
        }

        private fun readInt(): RotOutcome<RotValue> {
            val raw = readVarint() ?: return rotErr(corrupt("truncated integer"))
            return rotOk(RotValue.IntValue((raw ushr 1) xor -(raw and 1)))
        }

        private fun readFloat(): RotOutcome<RotValue> {
            if (remaining() < 8) return rotErr(corrupt("truncated float"))
            var bits = 0L
            repeat(8) { bits = (bits shl 8) or (readByte()!!.toLong()) }
            return rotOk(RotValue.FloatValue(Double.fromBits(bits)))
        }

        private fun readList(depth: Int): RotOutcome<RotValue> {
            val count =
                when (val result = readCount("list")) {
                    is RotResult.Ok -> result.value
                    is RotResult.Err -> return rotErr(result.error)
                }
            val values = ArrayList<RotValue>(count)
            repeat(count) {
                when (val element = readValue(depth + 1)) {
                    is RotResult.Ok -> values += element.value
                    is RotResult.Err -> return rotErr(element.error)
                }
            }
            return rotOk(RotValue.ListValue(values))
        }

        private fun readMap(depth: Int): RotOutcome<RotValue> {
            val count =
                when (val result = readCount("map")) {
                    is RotResult.Ok -> result.value
                    is RotResult.Err -> return rotErr(result.error)
                }
            val entries = LinkedHashMap<String, RotValue>()
            repeat(count) {
                val key =
                    when (val result = readRawString()) {
                        is RotResult.Ok -> result.value
                        is RotResult.Err -> return rotErr(result.error)
                    }
                if (key in entries) return rotErr(corrupt("duplicate map key '$key'"))
                when (val entryValue = readValue(depth + 1)) {
                    is RotResult.Ok -> entries[key] = entryValue.value
                    is RotResult.Err -> return rotErr(entryValue.error)
                }
            }
            return rotOk(RotValue.MapValue(entries))
        }
    }
}

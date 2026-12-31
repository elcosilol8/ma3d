package dev.ma3d.kmp

// Schema-evolvable serialization and compression codecs for the common layer.
// Tagged fields let old readers skip fields written by newer builds (and vice
// versa), which save games and network snapshots need across versions.

/** Wire types for [TaggedWriter]/[TaggedReader], protobuf-inspired. */
public enum class WireType(
    public val id: Int,
) {
    VARINT(0),
    FIXED32(1),
    FIXED64(2),
    LENGTH_DELIMITED(3),
    ;

    public companion object {
        public fun fromId(id: Int): WireType =
            entries.firstOrNull { it.id == id }
                ?: throw BinaryFormatException("unknown wire type id $id")
    }
}

/**
 * Writes (fieldNumber, wireType, payload) triples. Field numbers are stable
 * schema ids chosen by the caller; never reuse a retired number.
 */
public class TaggedWriter {
    private val writer: ByteWriter = ByteWriter()

    public val size: Int get() = writer.size

    public fun writeVarIntField(
        field: Int,
        value: Long,
    ): TaggedWriter {
        writeTag(field, WireType.VARINT)
        writer.writeVarInt(value)
        return this
    }

    public fun writeVarUIntField(
        field: Int,
        value: Long,
    ): TaggedWriter {
        writeTag(field, WireType.VARINT)
        writer.writeVarUInt(value)
        return this
    }

    public fun writeBooleanField(
        field: Int,
        value: Boolean,
    ): TaggedWriter = writeVarUIntField(field, if (value) 1L else 0L)

    public fun writeFloatField(
        field: Int,
        value: Float,
    ): TaggedWriter {
        writeTag(field, WireType.FIXED32)
        writer.writeFloat(value)
        return this
    }

    public fun writeIntField(
        field: Int,
        value: Int,
    ): TaggedWriter {
        writeTag(field, WireType.FIXED32)
        writer.writeInt(value)
        return this
    }

    public fun writeDoubleField(
        field: Int,
        value: Double,
    ): TaggedWriter {
        writeTag(field, WireType.FIXED64)
        writer.writeDouble(value)
        return this
    }

    public fun writeLongField(
        field: Int,
        value: Long,
    ): TaggedWriter {
        writeTag(field, WireType.FIXED64)
        writer.writeLong(value)
        return this
    }

    public fun writeBytesField(
        field: Int,
        value: ByteArray,
    ): TaggedWriter {
        writeTag(field, WireType.LENGTH_DELIMITED)
        writer.writeBlob(value)
        return this
    }

    public fun writeStringField(
        field: Int,
        value: String,
    ): TaggedWriter {
        writeTag(field, WireType.LENGTH_DELIMITED)
        writer.writeString(value)
        return this
    }

    /** Writes a nested tagged message as a length-delimited field. */
    public fun writeMessageField(
        field: Int,
        nested: TaggedWriter,
    ): TaggedWriter = writeBytesField(field, nested.toByteArray())

    public fun writeFixedField(
        field: Int,
        value: Fixed,
    ): TaggedWriter = writeIntField(field, value.raw)

    public fun toByteArray(): ByteArray = writer.toByteArray()

    private fun writeTag(
        field: Int,
        type: WireType,
    ) {
        require(field > 0) { "field number must be > 0" }
        writer.writeVarUInt(((field.toLong() shl 3) or type.id.toLong()))
    }
}

/**
 * Reads tagged fields in wire order. Unknown fields are skipped with
 * [skipField], so a reader only handles the fields it knows:
 *
 * ```
 * val reader = TaggedReader(bytes)
 * while (reader.hasNext()) {
 *     when (reader.nextField()) {
 *         1 -> name = reader.readString()
 *         2 -> level = reader.readVarInt()
 *         else -> reader.skipField()
 *     }
 * }
 * ```
 */
public class TaggedReader(
    bytes: ByteArray,
) {
    private val reader: ByteReader = ByteReader(bytes)

    public var currentField: Int = 0
        private set

    public var currentWireType: WireType = WireType.VARINT
        private set

    public fun hasNext(): Boolean = !reader.isExhausted

    /** Advances to the next field header and returns its field number. */
    public fun nextField(): Int {
        val tag = reader.readVarUInt()
        currentField = (tag ushr 3).toInt()
        currentWireType = WireType.fromId((tag and 0x7).toInt())
        if (currentField <= 0) throw BinaryFormatException("invalid field number $currentField")
        return currentField
    }

    public fun readVarInt(): Long {
        expect(WireType.VARINT)
        return reader.readVarInt()
    }

    public fun readVarUInt(): Long {
        expect(WireType.VARINT)
        return reader.readVarUInt()
    }

    public fun readBoolean(): Boolean = readVarUInt() != 0L

    public fun readFloat(): Float {
        expect(WireType.FIXED32)
        return reader.readFloat()
    }

    public fun readInt(): Int {
        expect(WireType.FIXED32)
        return reader.readInt()
    }

    public fun readDouble(): Double {
        expect(WireType.FIXED64)
        return reader.readDouble()
    }

    public fun readLong(): Long {
        expect(WireType.FIXED64)
        return reader.readLong()
    }

    public fun readBytes(): ByteArray {
        expect(WireType.LENGTH_DELIMITED)
        return reader.readBlob()
    }

    public fun readString(): String {
        expect(WireType.LENGTH_DELIMITED)
        return reader.readString()
    }

    public fun readMessage(): TaggedReader = TaggedReader(readBytes())

    public fun readFixed(): Fixed = Fixed(readInt())

    /** Skips the payload of the current field, whatever its wire type. */
    public fun skipField() {
        when (currentWireType) {
            WireType.VARINT -> reader.readVarUInt()
            WireType.FIXED32 -> reader.skip(4)
            WireType.FIXED64 -> reader.skip(8)
            WireType.LENGTH_DELIMITED -> reader.skip(reader.readBlob().size)
        }
    }

    private fun expect(type: WireType) {
        if (currentWireType != type) {
            throw BinaryFormatException("field $currentField is $currentWireType, expected $type")
        }
    }
}

/**
 * Delta + zigzag-varint encoding for integer series (entity ids, tick
 * stamps, quantized positions): smooth series compress to ~1 byte/value.
 */
public object DeltaCodec {
    public fun encodeInts(values: IntArray): ByteArray {
        val writer = ByteWriter()
        writer.writeVarUInt(values.size.toLong())
        var previous = 0L
        for (value in values) {
            writer.writeVarInt(value.toLong() - previous)
            previous = value.toLong()
        }
        return writer.toByteArray()
    }

    public fun decodeInts(bytes: ByteArray): IntArray {
        val reader = ByteReader(bytes)
        val count = reader.readVarUInt()
        if (count < 0 || count > Int.MAX_VALUE) throw BinaryFormatException("delta count $count")
        val out = IntArray(count.toInt())
        var previous = 0L
        for (i in out.indices) {
            previous += reader.readVarInt()
            out[i] = previous.toInt()
        }
        reader.requireExhausted()
        return out
    }

    public fun encodeLongs(values: LongArray): ByteArray {
        val writer = ByteWriter()
        writer.writeVarUInt(values.size.toLong())
        var previous = 0L
        for (value in values) {
            writer.writeVarInt(value - previous)
            previous = value
        }
        return writer.toByteArray()
    }

    public fun decodeLongs(bytes: ByteArray): LongArray {
        val reader = ByteReader(bytes)
        val count = reader.readVarUInt()
        if (count < 0 || count > Int.MAX_VALUE) throw BinaryFormatException("delta count $count")
        val out = LongArray(count.toInt())
        var previous = 0L
        for (i in out.indices) {
            previous += reader.readVarInt()
            out[i] = previous
        }
        reader.requireExhausted()
        return out
    }

    /**
     * XOR-delta encoding for float series (Gorilla-style, simplified): each
     * value is XORed with the previous raw bits and stored as a varint, so
     * slowly-varying floats cost 1-3 bytes.
     */
    public fun encodeFloats(values: FloatArray): ByteArray {
        val writer = ByteWriter()
        writer.writeVarUInt(values.size.toLong())
        var previousBits = 0
        for (value in values) {
            val bits = value.toRawBits()
            writer.writeVarUInt((bits xor previousBits).toLong() and 0xFFFFFFFFL)
            previousBits = bits
        }
        return writer.toByteArray()
    }

    public fun decodeFloats(bytes: ByteArray): FloatArray {
        val reader = ByteReader(bytes)
        val count = reader.readVarUInt()
        if (count < 0 || count > Int.MAX_VALUE) throw BinaryFormatException("delta count $count")
        val out = FloatArray(count.toInt())
        var previousBits = 0
        for (i in out.indices) {
            previousBits = previousBits xor reader.readVarUInt().toInt()
            out[i] = Float.fromBits(previousBits)
        }
        reader.requireExhausted()
        return out
    }
}

/**
 * PackBits-style run-length encoding. Header byte 0..127 copies that many+1
 * literal bytes; 129..255 repeats the next byte 257-header times; 128 is a
 * no-op (never emitted, accepted on decode for compatibility).
 */
public object RleCodec {
    public fun encode(bytes: ByteArray): ByteArray {
        val out = ByteWriter()
        var i = 0
        while (i < bytes.size) {
            var run = 1
            while (i + run < bytes.size && bytes[i + run] == bytes[i] && run < 128) run++
            if (run >= 3) {
                out.writeByte(257 - run)
                out.writeByte(bytes[i].toInt())
                i += run
            } else {
                val literalStart = i
                i += run
                while (i < bytes.size && i - literalStart < 128) {
                    var nextRun = 1
                    while (i + nextRun < bytes.size && bytes[i + nextRun] == bytes[i] && nextRun < 3) nextRun++
                    if (nextRun >= 3) break
                    i += nextRun
                }
                val count = i - literalStart
                out.writeByte(count - 1)
                for (j in literalStart until i) out.writeByte(bytes[j].toInt())
            }
        }
        return out.toByteArray()
    }

    public fun decode(bytes: ByteArray): ByteArray {
        val out = ByteWriter()
        var i = 0
        while (i < bytes.size) {
            val header = bytes[i++].toInt() and 0xFF
            when {
                header <= 127 -> {
                    val count = header + 1
                    if (i + count > bytes.size) throw BinaryFormatException("RLE literal overruns input")
                    for (j in 0 until count) out.writeByte(bytes[i + j].toInt())
                    i += count
                }
                header == 128 -> Unit // no-op
                else -> {
                    if (i >= bytes.size) throw BinaryFormatException("RLE run missing byte")
                    val count = 257 - header
                    repeat(count) { out.writeByte(bytes[i].toInt()) }
                    i++
                }
            }
        }
        return out.toByteArray()
    }
}

/**
 * Small deterministic LZ77 codec (hash-chain match search, 64 KiB window)
 * for save files and network snapshots where pulling in a platform zlib is
 * not possible in common code. Format: a varint original size, then tokens:
 * control byte < 128 introduces that many+1 literals; control byte >= 128
 * introduces a match of length (control-128)+3 followed by a 16-bit
 * little-endian distance-1.
 */
public object LzCodec {
    private const val MAX_MATCH: Int = 130
    private const val MIN_MATCH: Int = 3
    private const val WINDOW: Int = 65536

    public fun compress(bytes: ByteArray): ByteArray {
        val out = ByteWriter()
        out.writeVarUInt(bytes.size.toLong())
        val table = IntArray(1 shl 15) { -1 }
        var i = 0
        var literalStart = 0

        fun flushLiterals(until: Int) {
            var start = literalStart
            while (start < until) {
                val count = minOf(128, until - start)
                out.writeByte(count - 1)
                for (j in start until start + count) out.writeByte(bytes[j].toInt())
                start += count
            }
        }
        while (i + MIN_MATCH <= bytes.size) {
            val hash = hash3(bytes, i)
            val candidate = table[hash]
            table[hash] = i
            if (candidate >= 0 && i - candidate <= WINDOW) {
                var length = 0
                while (i + length < bytes.size &&
                    length < MAX_MATCH &&
                    bytes[candidate + length] == bytes[i + length]
                ) {
                    length++
                }
                if (length >= MIN_MATCH) {
                    flushLiterals(i)
                    out.writeByte(128 + (length - MIN_MATCH))
                    val distanceMinusOne = i - candidate - 1
                    out.writeByte(distanceMinusOne and 0xFF)
                    out.writeByte((distanceMinusOne ushr 8) and 0xFF)
                    // Index the tail of the match so later matches stay dense.
                    val tail = i + length - 2
                    if (tail > i && tail + MIN_MATCH <= bytes.size) {
                        table[hash3(bytes, tail)] = tail
                    }
                    i += length
                    literalStart = i
                    continue
                }
            }
            i++
        }
        flushLiterals(bytes.size)
        return out.toByteArray()
    }

    public fun decompress(bytes: ByteArray): ByteArray {
        val reader = ByteReader(bytes)
        val expectedSize = reader.readVarUInt()
        if (expectedSize < 0 || expectedSize > Int.MAX_VALUE) {
            throw BinaryFormatException("LZ size $expectedSize")
        }
        val out = ByteArray(expectedSize.toInt())
        var produced = 0
        while (!reader.isExhausted) {
            val control = reader.readByte() and 0xFF
            if (control < 128) {
                val count = control + 1
                if (produced + count > out.size) throw BinaryFormatException("LZ literal overruns output")
                val literals = reader.readBytes(count)
                literals.copyInto(out, produced)
                produced += count
            } else {
                val length = control - 128 + MIN_MATCH
                val distance = (reader.readByte() and 0xFF) or ((reader.readByte() and 0xFF) shl 8)
                val start = produced - distance - 1
                if (start < 0) throw BinaryFormatException("LZ distance before output start")
                if (produced + length > out.size) throw BinaryFormatException("LZ match overruns output")
                for (j in 0 until length) {
                    out[produced] = out[start + j]
                    produced++
                }
            }
        }
        if (produced != out.size) {
            throw BinaryFormatException("LZ produced $produced bytes, expected ${out.size}")
        }
        return out
    }

    private fun hash3(
        bytes: ByteArray,
        offset: Int,
    ): Int {
        val value =
            (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16)
        return (value * -1640531527) ushr 17 and 0x7FFF
    }
}

/** RFC 4648 base64 (standard alphabet, padded) and base32hex-free base32. */
public object Base64Codec {
    private const val ALPHABET: String = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    public fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var i = 0
        while (i + 3 <= bytes.size) {
            val value =
                ((bytes[i].toInt() and 0xFF) shl 16) or
                    ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                    (bytes[i + 2].toInt() and 0xFF)
            out.append(ALPHABET[value ushr 18 and 0x3F])
            out.append(ALPHABET[value ushr 12 and 0x3F])
            out.append(ALPHABET[value ushr 6 and 0x3F])
            out.append(ALPHABET[value and 0x3F])
            i += 3
        }
        val remaining = bytes.size - i
        if (remaining == 1) {
            val value = (bytes[i].toInt() and 0xFF) shl 16
            out.append(ALPHABET[value ushr 18 and 0x3F])
            out.append(ALPHABET[value ushr 12 and 0x3F])
            out.append("==")
        } else if (remaining == 2) {
            val value = ((bytes[i].toInt() and 0xFF) shl 16) or ((bytes[i + 1].toInt() and 0xFF) shl 8)
            out.append(ALPHABET[value ushr 18 and 0x3F])
            out.append(ALPHABET[value ushr 12 and 0x3F])
            out.append(ALPHABET[value ushr 6 and 0x3F])
            out.append('=')
        }
        return out.toString()
    }

    public fun decode(text: String): ByteArray {
        val clean = text.filter { it != '\n' && it != '\r' && it != ' ' }
        require(clean.length % 4 == 0) { "base64 length must be a multiple of 4" }
        if (clean.isEmpty()) return ByteArray(0)
        val padding =
            when {
                clean.endsWith("==") -> 2
                clean.endsWith("=") -> 1
                else -> 0
            }
        val out = ByteArray(clean.length / 4 * 3 - padding)
        var outIndex = 0
        var i = 0
        while (i < clean.length) {
            var value = 0
            for (j in 0..3) {
                val c = clean[i + j]
                value = (value shl 6) or if (c == '=') 0 else valueOf(c)
            }
            if (outIndex < out.size) out[outIndex++] = (value ushr 16).toByte()
            if (outIndex < out.size) out[outIndex++] = (value ushr 8).toByte()
            if (outIndex < out.size) out[outIndex++] = value.toByte()
            i += 4
        }
        return out
    }

    /** URL-safe variant without padding, for ids in URLs and file names. */
    public fun encodeUrlSafe(bytes: ByteArray): String = encode(bytes).replace('+', '-').replace('/', '_').trimEnd('=')

    public fun decodeUrlSafe(text: String): ByteArray {
        val restored = text.replace('-', '+').replace('_', '/')
        val padded = restored + "=".repeat((4 - restored.length % 4) % 4)
        return decode(padded)
    }

    private fun valueOf(c: Char): Int =
        when (c) {
            in 'A'..'Z' -> c - 'A'
            in 'a'..'z' -> c - 'a' + 26
            in '0'..'9' -> c - '0' + 52
            '+' -> 62
            '/' -> 63
            else -> throw IllegalArgumentException("not a base64 character: $c")
        }
}

/**
 * Packs unsigned integers of a fixed bit width (1..32) LSB-first, the layout
 * used by voxel/chunk storage. Round-trips exactly; values are masked.
 */
public object BitPacking {
    public fun packedSize(
        count: Int,
        bitsPerValue: Int,
    ): Int {
        require(bitsPerValue in 1..32) { "bitsPerValue must be in 1..32" }
        require(count >= 0) { "count must be >= 0" }
        return ((count.toLong() * bitsPerValue + 7) / 8).toInt()
    }

    public fun pack(
        values: IntArray,
        bitsPerValue: Int,
    ): ByteArray {
        val out = ByteArray(packedSize(values.size, bitsPerValue))
        val mask = if (bitsPerValue == 32) -1 else (1 shl bitsPerValue) - 1
        var bitPosition = 0
        for (value in values) {
            val masked = value and mask
            for (bit in 0 until bitsPerValue) {
                if (masked ushr bit and 1 != 0) {
                    out[bitPosition / 8] = (out[bitPosition / 8].toInt() or (1 shl (bitPosition % 8))).toByte()
                }
                bitPosition++
            }
        }
        return out
    }

    public fun unpack(
        bytes: ByteArray,
        count: Int,
        bitsPerValue: Int,
    ): IntArray {
        require(bytes.size >= packedSize(count, bitsPerValue)) { "packed data too short" }
        val out = IntArray(count)
        var bitPosition = 0
        for (i in 0 until count) {
            var value = 0
            for (bit in 0 until bitsPerValue) {
                if (bytes[bitPosition / 8].toInt() ushr (bitPosition % 8) and 1 != 0) {
                    value = value or (1 shl bit)
                }
                bitPosition++
            }
            out[i] = value
        }
        return out
    }

    /** Smallest width that holds every value in [values] (at least 1). */
    public fun requiredBits(values: IntArray): Int {
        var max = 0
        for (value in values) {
            require(value >= 0) { "BitPacking only packs unsigned values" }
            if (value > max) max = value
        }
        var bits = 1
        while (bits < 32 && (1 shl bits) <= max) bits++
        return bits
    }
}

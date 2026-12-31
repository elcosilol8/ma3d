package dev.ma3d.assets

/**
 * Little-endian binary writer/reader with varints (LEB128), zigzag signed
 * encoding, length-prefixed strings/bytes and bit-level access. This is the
 * foundation of every cooked-asset format in Ma3d.
 */
public class BinaryWriter(
    initialCapacity: Int = 256,
) {
    private var buffer: ByteArray = ByteArray(maxOf(16, initialCapacity))
    public var size: Int = 0
        private set

    private fun ensureCapacity(extra: Int) {
        if (size + extra > buffer.size) {
            var newSize = buffer.size * 2
            while (newSize < size + extra) newSize *= 2
            buffer = buffer.copyOf(newSize)
        }
    }

    public fun writeByte(value: Int): BinaryWriter {
        ensureCapacity(1)
        buffer[size++] = value.toByte()
        return this
    }

    public fun writeBytes(bytes: ByteArray): BinaryWriter {
        ensureCapacity(bytes.size)
        bytes.copyInto(buffer, size)
        size += bytes.size
        return this
    }

    public fun writeBoolean(value: Boolean): BinaryWriter = writeByte(if (value) 1 else 0)

    public fun writeShort(value: Int): BinaryWriter {
        ensureCapacity(2)
        buffer[size++] = value.toByte()
        buffer[size++] = (value shr 8).toByte()
        return this
    }

    public fun writeShortBE(value: Int): BinaryWriter {
        ensureCapacity(2)
        buffer[size++] = (value shr 8).toByte()
        buffer[size++] = value.toByte()
        return this
    }

    public fun writeInt(value: Int): BinaryWriter {
        ensureCapacity(4)
        for (i in 0 until 4) buffer[size++] = (value shr (i * 8)).toByte()
        return this
    }

    public fun writeIntBE(value: Int): BinaryWriter {
        ensureCapacity(4)
        for (i in 3 downTo 0) buffer[size++] = (value shr (i * 8)).toByte()
        return this
    }

    public fun writeLong(value: Long): BinaryWriter {
        ensureCapacity(8)
        for (i in 0 until 8) buffer[size++] = (value shr (i * 8)).toByte()
        return this
    }

    public fun writeLongBE(value: Long): BinaryWriter {
        ensureCapacity(8)
        for (i in 7 downTo 0) buffer[size++] = (value shr (i * 8)).toByte()
        return this
    }

    public fun writeFloat(value: Float): BinaryWriter = writeInt(value.toRawBits())

    public fun writeDouble(value: Double): BinaryWriter = writeLong(value.toRawBits())

    /** Unsigned LEB128. */
    public fun writeVarUInt(value: Long): BinaryWriter {
        require(value >= 0) { "writeVarUInt needs a non-negative value" }
        var remaining = value
        while (true) {
            val byte = (remaining and 0x7F).toInt()
            remaining = remaining ushr 7
            if (remaining == 0L) {
                writeByte(byte)
                return this
            }
            writeByte(byte or 0x80)
        }
    }

    /** Zigzag + LEB128 signed encoding (small magnitudes stay short). */
    public fun writeVarInt(value: Long): BinaryWriter = writeVarUInt((value shl 1) xor (value shr 63))

    public fun writeVarInt32(value: Int): BinaryWriter = writeVarUInt(((value shl 1) xor (value shr 31)).toLong() and 0xFFFFFFFFL)

    public fun writeString(value: String): BinaryWriter {
        val bytes = value.encodeToByteArray()
        writeVarUInt(bytes.size.toLong())
        return writeBytes(bytes)
    }

    public fun writeFixedString(
        value: String,
        length: Int,
    ): BinaryWriter {
        val bytes = value.encodeToByteArray()
        require(bytes.size <= length) { "fixed string too long: ${bytes.size} > $length" }
        writeBytes(bytes)
        repeat(length - bytes.size) { writeByte(0) }
        return this
    }

    public fun writeByteArray(bytes: ByteArray): BinaryWriter {
        writeVarUInt(bytes.size.toLong())
        return writeBytes(bytes)
    }

    public fun writeIntArray(values: IntArray): BinaryWriter {
        writeVarUInt(values.size.toLong())
        for (value in values) writeInt(value)
        return this
    }

    public fun writeFloatArray(values: FloatArray): BinaryWriter {
        writeVarUInt(values.size.toLong())
        for (value in values) writeFloat(value)
        return this
    }

    public fun writeDoubleArray(values: DoubleArray): BinaryWriter {
        writeVarUInt(values.size.toLong())
        for (value in values) writeDouble(value)
        return this
    }

    /** Pads with zeros until size is a multiple of [alignment]. */
    public fun align(alignment: Int): BinaryWriter {
        require(alignment > 0) { "alignment must be positive" }
        while (size % alignment != 0) writeByte(0)
        return this
    }

    public fun toByteArray(): ByteArray = buffer.copyOf(size)

    public fun clear() {
        size = 0
    }
}

/** Bounds-checked little-endian reader; every overrun raises [BinaryFormatException]. */
public class BinaryReader(
    private val bytes: ByteArray,
    private var position: Int = 0,
    private val limit: Int = bytes.size,
) {
    init {
        require(position in 0..limit && limit <= bytes.size) { "reader bounds out of range" }
    }

    public val remaining: Int get() = limit - position
    public val offset: Int get() = position
    public val isExhausted: Boolean get() = position >= limit

    private fun requireBytes(
        count: Int,
        what: String,
    ) {
        if (remaining < count) {
            throw BinaryFormatException(
                "unexpected end of data reading $what: need $count bytes, have $remaining at offset $position",
            )
        }
    }

    public fun readByte(): Int {
        requireBytes(1, "byte")
        return bytes[position++].toInt() and 0xFF
    }

    public fun readSignedByte(): Int {
        requireBytes(1, "byte")
        return bytes[position++].toInt()
    }

    public fun readBytes(count: Int): ByteArray {
        require(count >= 0) { "count must be >= 0" }
        requireBytes(count, "bytes")
        val result = bytes.copyOfRange(position, position + count)
        position += count
        return result
    }

    public fun peekByte(): Int {
        requireBytes(1, "peek")
        return bytes[position].toInt() and 0xFF
    }

    public fun readBoolean(): Boolean = readByte() != 0

    public fun readShort(): Int {
        requireBytes(2, "short")
        val value =
            (bytes[position].toInt() and 0xFF) or
                ((bytes[position + 1].toInt() and 0xFF) shl 8)
        position += 2
        return value
    }

    public fun readSignedShort(): Int {
        val value = readShort()
        return if (value >= 0x8000) value - 0x10000 else value
    }

    public fun readShortBE(): Int {
        requireBytes(2, "short BE")
        val value =
            ((bytes[position].toInt() and 0xFF) shl 8) or
                (bytes[position + 1].toInt() and 0xFF)
        position += 2
        return value
    }

    public fun readInt(): Int {
        requireBytes(4, "int")
        var value = 0
        for (i in 0 until 4) {
            value = value or ((bytes[position + i].toInt() and 0xFF) shl (i * 8))
        }
        position += 4
        return value
    }

    public fun readIntBE(): Int {
        requireBytes(4, "int BE")
        var value = 0
        for (i in 0 until 4) {
            value = (value shl 8) or (bytes[position + i].toInt() and 0xFF)
        }
        position += 4
        return value
    }

    public fun readLong(): Long {
        requireBytes(8, "long")
        var value = 0L
        for (i in 0 until 8) {
            value = value or ((bytes[position + i].toLong() and 0xFF) shl (i * 8))
        }
        position += 8
        return value
    }

    public fun readLongBE(): Long {
        requireBytes(8, "long BE")
        var value = 0L
        for (i in 0 until 8) {
            value = (value shl 8) or (bytes[position + i].toLong() and 0xFF)
        }
        position += 8
        return value
    }

    public fun readFloat(): Float = Float.fromBits(readInt())

    public fun readDouble(): Double = Double.fromBits(readLong())

    public fun readVarUInt(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val byte = readByte()
            result = result or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return result
            shift += 7
            if (shift >= 64) throw BinaryFormatException("varint too long at offset $position")
        }
    }

    public fun readVarInt(): Long {
        val encoded = readVarUInt()
        return (encoded ushr 1) xor -(encoded and 1L)
    }

    public fun readVarInt32(): Int {
        val encoded = readVarUInt().toInt()
        return (encoded ushr 1) xor -(encoded and 1)
    }

    public fun readString(): String {
        val length = readVarUInt()
        if (length > remaining) {
            throw BinaryFormatException("string length $length exceeds remaining $remaining")
        }
        val bytes = readBytes(length.toInt())
        if (!Encodings.isValidUtf8(bytes)) {
            throw BinaryFormatException("invalid UTF-8 in string at offset $position")
        }
        return bytes.decodeToString()
    }

    public fun readFixedString(length: Int): String {
        val bytes = readBytes(length)
        val end = bytes.indexOf(0).let { if (it < 0) length else it }
        return bytes.copyOf(end).decodeToString()
    }

    public fun readByteArray(): ByteArray {
        val length = readVarUInt()
        if (length > remaining) {
            throw BinaryFormatException("byte array length $length exceeds remaining $remaining")
        }
        return readBytes(length.toInt())
    }

    public fun readIntArray(): IntArray {
        val count = readVarUInt()
        if (count > remaining / 4) throw BinaryFormatException("int array too large: $count")
        return IntArray(count.toInt()) { readInt() }
    }

    public fun readFloatArray(): FloatArray {
        val count = readVarUInt()
        if (count > remaining / 4) throw BinaryFormatException("float array too large: $count")
        return FloatArray(count.toInt()) { readFloat() }
    }

    public fun readDoubleArray(): DoubleArray {
        val count = readVarUInt()
        if (count > remaining / 8) throw BinaryFormatException("double array too large: $count")
        return DoubleArray(count.toInt()) { readDouble() }
    }

    public fun skip(count: Int) {
        requireBytes(count, "skip")
        position += count
    }

    public fun align(alignment: Int) {
        require(alignment > 0) { "alignment must be positive" }
        val padding = (alignment - position % alignment) % alignment
        skip(padding)
    }

    public fun seek(newPosition: Int) {
        require(newPosition in 0..limit) { "seek out of range: $newPosition" }
        position = newPosition
    }

    /** Sub-reader over the next [length] bytes; advances this reader past them. */
    public fun slice(length: Int): BinaryReader {
        requireBytes(length, "slice")
        val sub = BinaryReader(bytes, position, position + length)
        position += length
        return sub
    }

    public fun expectMagic(magic: ByteArray) {
        val actual = readBytes(magic.size)
        if (!actual.contentEquals(magic)) {
            throw BinaryFormatException(
                "bad magic: expected ${Encodings.hexEncode(magic)}, got ${Encodings.hexEncode(actual)}",
            )
        }
    }

    public fun expectExhausted() {
        if (!isExhausted) {
            throw BinaryFormatException("$remaining trailing bytes at offset $position")
        }
    }
}

public class BinaryFormatException(
    message: String,
) : Exception(message)

/** Bit-level writer (LSB-first within each byte), for Huffman-style streams. */
public class BitWriter {
    private val bytes: MutableList<Byte> = mutableListOf()
    private var current: Int = 0
    private var bitsFilled: Int = 0
    public var totalBits: Long = 0L
        private set

    public fun writeBit(bit: Boolean): BitWriter {
        if (bit) current = current or (1 shl bitsFilled)
        bitsFilled++
        totalBits++
        if (bitsFilled == 8) {
            bytes.add(current.toByte())
            current = 0
            bitsFilled = 0
        }
        return this
    }

    /** Writes the low [count] bits of [value], least significant bit first. */
    public fun writeBits(
        value: Long,
        count: Int,
    ): BitWriter {
        require(count in 0..64) { "bit count out of range" }
        for (i in 0 until count) {
            writeBit(((value ushr i) and 1L) == 1L)
        }
        return this
    }

    /** Writes bits most-significant first (Huffman code order). */
    public fun writeBitsMsb(
        value: Long,
        count: Int,
    ): BitWriter {
        require(count in 0..64) { "bit count out of range" }
        for (i in count - 1 downTo 0) {
            writeBit(((value ushr i) and 1L) == 1L)
        }
        return this
    }

    public fun alignToByte(): BitWriter {
        while (bitsFilled != 0) writeBit(false)
        return this
    }

    public fun toByteArray(): ByteArray {
        val result = ByteArray(bytes.size + if (bitsFilled > 0) 1 else 0)
        bytes.forEachIndexed { index, byte -> result[index] = byte }
        if (bitsFilled > 0) result[bytes.size] = current.toByte()
        return result
    }
}

public class BitReader(
    private val bytes: ByteArray,
) {
    private var position: Int = 0
    public val totalBits: Int = bytes.size * 8
    public val bitsRead: Int get() = position
    public val remainingBits: Int get() = totalBits - position

    public fun readBit(): Boolean {
        if (position >= totalBits) throw BinaryFormatException("bit reader exhausted")
        val byte = bytes[position / 8].toInt()
        val bit = (byte shr (position % 8)) and 1
        position++
        return bit == 1
    }

    public fun readBits(count: Int): Long {
        require(count in 0..64) { "bit count out of range" }
        var result = 0L
        for (i in 0 until count) {
            if (readBit()) result = result or (1L shl i)
        }
        return result
    }

    public fun readBitsMsb(count: Int): Long {
        require(count in 0..64) { "bit count out of range" }
        var result = 0L
        repeat(count) {
            result = (result shl 1) or if (readBit()) 1L else 0L
        }
        return result
    }

    public fun alignToByte() {
        while (position % 8 != 0) readBit()
    }
}

/**
 * Versioned envelope for cooked assets:
 * magic (4) + version (varint) + payload length (varint) + payload + CRC-32.
 * Readers reject unknown magic, future versions and corrupted payloads.
 */
public object BinaryEnvelope {
    public class Envelope(
        public val version: Int,
        public val payload: ByteArray,
    )

    public fun wrap(
        magic: String,
        version: Int,
        payload: ByteArray,
    ): ByteArray {
        require(magic.length == 4) { "envelope magic must be 4 characters" }
        require(version >= 0) { "version must be >= 0" }
        val writer = BinaryWriter(payload.size + 16)
        writer.writeBytes(magic.encodeToByteArray())
        writer.writeVarUInt(version.toLong())
        writer.writeVarUInt(payload.size.toLong())
        writer.writeBytes(payload)
        writer.writeInt(Checksums.crc32(payload))
        return writer.toByteArray()
    }

    public fun unwrap(
        magic: String,
        maxSupportedVersion: Int,
        bytes: ByteArray,
    ): Envelope {
        require(magic.length == 4) { "envelope magic must be 4 characters" }
        val reader = BinaryReader(bytes)
        reader.expectMagic(magic.encodeToByteArray())
        val version = reader.readVarUInt()
        if (version > maxSupportedVersion) {
            throw BinaryFormatException(
                "unsupported $magic version $version (max supported $maxSupportedVersion)",
            )
        }
        val length = reader.readVarUInt()
        if (length > reader.remaining - 4) {
            throw BinaryFormatException("$magic payload length $length exceeds data")
        }
        val payload = reader.readBytes(length.toInt())
        val storedCrc = reader.readInt()
        val actualCrc = Checksums.crc32(payload)
        if (storedCrc != actualCrc) {
            throw BinaryFormatException("$magic payload CRC mismatch (corrupted asset)")
        }
        reader.expectExhausted()
        return Envelope(version.toInt(), payload)
    }
}

/** A typed binary codec: encode/decode pair with a stable format name and version. */
public interface BinaryCodec<T> {
    public val formatName: String
    public val version: Int

    public fun encode(
        value: T,
        writer: BinaryWriter,
    )

    public fun decode(
        reader: BinaryReader,
        version: Int,
    ): T

    public fun encodeToBytes(value: T): ByteArray {
        val payloadWriter = BinaryWriter()
        encode(value, payloadWriter)
        return BinaryEnvelope.wrap(formatName, version, payloadWriter.toByteArray())
    }

    public fun decodeFromBytes(bytes: ByteArray): T {
        val envelope = BinaryEnvelope.unwrap(formatName, version, bytes)
        val reader = BinaryReader(envelope.payload)
        val value = decode(reader, envelope.version)
        reader.expectExhausted()
        return value
    }
}

/** Registry of codecs by format name, for generic asset loading. */
public class CodecRegistry {
    private val codecs: MutableMap<String, BinaryCodec<*>> = mutableMapOf()

    public fun <T> register(codec: BinaryCodec<T>): CodecRegistry {
        require(codec.formatName.length == 4) { "codec format name must be 4 characters" }
        codecs[codec.formatName] = codec
        return this
    }

    public fun codecFor(formatName: String): BinaryCodec<*>? = codecs[formatName]

    public fun formatNames(): List<String> = codecs.keys.sorted()

    /** Peeks at the magic of an envelope without decoding it. */
    public fun sniffFormat(bytes: ByteArray): String? {
        if (bytes.size < 4) return null
        val magic = bytes.copyOf(4).decodeToString()
        return if (magic in codecs) magic else null
    }
}

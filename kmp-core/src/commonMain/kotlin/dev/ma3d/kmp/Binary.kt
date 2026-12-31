package dev.ma3d.kmp

/**
 * Common binary serialization: explicit byte order, varints, checksummed
 * frames. The same bytes come out on every platform, which is what save
 * files, network packets and replay logs require. No reflection, no platform
 * APIs: codecs are written by hand against [ByteWriter]/[ByteReader].
 */

public enum class ByteOrder {
    LITTLE_ENDIAN,
    BIG_ENDIAN,
}

/** Thrown when a byte stream is truncated, corrupt or fails its checksum. */
public class BinaryFormatException(
    message: String,
) : Exception(message)

/** Growable byte sink with explicit-order primitive writers. */
public class ByteWriter(
    public val order: ByteOrder = ByteOrder.LITTLE_ENDIAN,
    initialCapacity: Int = 256,
) {
    init {
        require(initialCapacity > 0) { "initialCapacity must be > 0" }
    }

    private var buffer: ByteArray = ByteArray(initialCapacity)

    public var size: Int = 0
        private set

    public fun writeByte(value: Int): ByteWriter {
        ensure(1)
        buffer[size++] = value.toByte()
        return this
    }

    public fun writeBytes(bytes: ByteArray): ByteWriter {
        ensure(bytes.size)
        bytes.copyInto(buffer, size)
        size += bytes.size
        return this
    }

    public fun writeBoolean(value: Boolean): ByteWriter = writeByte(if (value) 1 else 0)

    public fun writeShort(value: Int): ByteWriter = writeOrdered(value.toLong(), 2)

    public fun writeInt(value: Int): ByteWriter = writeOrdered(value.toLong(), 4)

    public fun writeLong(value: Long): ByteWriter = writeOrdered(value, 8)

    public fun writeFloat(value: Float): ByteWriter = writeInt(value.toRawBits())

    public fun writeDouble(value: Double): ByteWriter = writeLong(value.toRawBits())

    public fun writeFixed(value: Fixed): ByteWriter = writeInt(value.raw)

    public fun writeFixedVec2(value: FixedVec2): ByteWriter {
        writeFixed(value.x)
        writeFixed(value.y)
        return this
    }

    public fun writeFixedVec3(value: FixedVec3): ByteWriter {
        writeFixed(value.x)
        writeFixed(value.y)
        writeFixed(value.z)
        return this
    }

    /** Unsigned LEB128: small values take one byte, large ones up to ten. */
    public fun writeVarUInt(value: Long): ByteWriter {
        var remaining = value
        while (true) {
            val low = (remaining and 0x7F).toInt()
            remaining = remaining ushr 7
            if (remaining == 0L) {
                writeByte(low)
                return this
            }
            writeByte(low or 0x80)
        }
    }

    /** Signed varint via zigzag encoding, so small magnitudes stay short. */
    public fun writeVarInt(value: Long): ByteWriter = writeVarUInt((value shl 1) xor (value shr 63))

    /** Length-prefixed UTF-8 string. */
    public fun writeString(text: String): ByteWriter {
        val bytes = text.encodeToByteArray()
        writeVarUInt(bytes.size.toLong())
        writeBytes(bytes)
        return this
    }

    /** Length-prefixed byte blob. */
    public fun writeBlob(bytes: ByteArray): ByteWriter {
        writeVarUInt(bytes.size.toLong())
        writeBytes(bytes)
        return this
    }

    public fun toByteArray(): ByteArray = buffer.copyOf(size)

    public fun clear() {
        size = 0
    }

    private fun writeOrdered(
        value: Long,
        byteCount: Int,
    ): ByteWriter {
        ensure(byteCount)
        for (i in 0 until byteCount) {
            val shift = if (order == ByteOrder.LITTLE_ENDIAN) i * 8 else (byteCount - 1 - i) * 8
            buffer[size++] = ((value ushr shift) and 0xFF).toByte()
        }
        return this
    }

    private fun ensure(extra: Int) {
        if (size + extra <= buffer.size) return
        var newSize = buffer.size
        while (newSize < size + extra) newSize *= 2
        buffer = buffer.copyOf(newSize)
    }
}

/** Cursor over a byte array with explicit-order primitive readers. */
public class ByteReader(
    private val bytes: ByteArray,
    public val order: ByteOrder = ByteOrder.LITTLE_ENDIAN,
) {
    public var position: Int = 0
        private set

    public val remaining: Int get() = bytes.size - position
    public val isExhausted: Boolean get() = remaining == 0

    public fun readByte(): Int {
        requireAvailable(1)
        return bytes[position++].toInt() and 0xFF
    }

    public fun readBytes(count: Int): ByteArray {
        require(count >= 0) { "count must be >= 0" }
        requireAvailable(count)
        val out = bytes.copyOfRange(position, position + count)
        position += count
        return out
    }

    public fun readBoolean(): Boolean =
        when (val value = readByte()) {
            0 -> false
            1 -> true
            else -> throw BinaryFormatException("invalid boolean byte $value at ${position - 1}")
        }

    public fun readShort(): Int = readOrdered(2).toInt()

    public fun readInt(): Int = readOrdered(4).toInt()

    public fun readLong(): Long = readOrdered(8)

    public fun readFloat(): Float = Float.fromBits(readInt())

    public fun readDouble(): Double = Double.fromBits(readLong())

    public fun readFixed(): Fixed = Fixed(readInt())

    public fun readFixedVec2(): FixedVec2 = FixedVec2(readFixed(), readFixed())

    public fun readFixedVec3(): FixedVec3 = FixedVec3(readFixed(), readFixed(), readFixed())

    public fun readVarUInt(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val byte = readByte()
            if (shift == 63 && byte > 1) {
                throw BinaryFormatException("varuint overflows 64 bits at $position")
            }
            result = result or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return result
            shift += 7
            if (shift >= 70) throw BinaryFormatException("varuint too long at $position")
        }
    }

    public fun readVarInt(): Long {
        val zigzag = readVarUInt()
        return (zigzag ushr 1) xor -(zigzag and 1L)
    }

    public fun readString(): String {
        val length = readLength()
        return readBytes(length).decodeToString()
    }

    public fun readBlob(): ByteArray = readBytes(readLength())

    public fun skip(count: Int) {
        require(count >= 0) { "count must be >= 0" }
        requireAvailable(count)
        position += count
    }

    /** Fails unless the stream was consumed exactly; catches format drift. */
    public fun requireExhausted() {
        if (!isExhausted) {
            throw BinaryFormatException("$remaining trailing bytes at position $position")
        }
    }

    private fun readLength(): Int {
        val length = readVarUInt()
        if (length < 0 || length > remaining) {
            throw BinaryFormatException("length $length exceeds remaining $remaining at $position")
        }
        return length.toInt()
    }

    private fun readOrdered(byteCount: Int): Long {
        requireAvailable(byteCount)
        var result = 0L
        for (i in 0 until byteCount) {
            val shift = if (order == ByteOrder.LITTLE_ENDIAN) i * 8 else (byteCount - 1 - i) * 8
            result = result or ((bytes[position++].toLong() and 0xFF) shl shift)
        }
        if (byteCount < 8) {
            val signBit = 1L shl (byteCount * 8 - 1)
            if (result and signBit != 0L) result = result or (-1L shl (byteCount * 8))
        }
        return result
    }

    private fun requireAvailable(count: Int) {
        if (count > remaining) {
            throw BinaryFormatException("need $count bytes at $position, only $remaining remain")
        }
    }
}

/**
 * Checksummed framing for packets and save chunks:
 * magic(4) + version(varuint) + payload length(varuint) + payload + crc32(4, LE).
 * Corruption is detected before any payload byte is interpreted.
 */
public object BinaryFrame {
    public const val MAGIC: Int = 0x4D413344 // "MA3D"
    public const val CURRENT_VERSION: Long = 1L

    public fun encode(
        payload: ByteArray,
        version: Long = CURRENT_VERSION,
    ): ByteArray {
        val writer = ByteWriter()
        writer.writeInt(MAGIC)
        writer.writeVarUInt(version)
        writer.writeVarUInt(payload.size.toLong())
        writer.writeBytes(payload)
        writer.writeInt(StableHash.crc32(payload))
        return writer.toByteArray()
    }

    public class Decoded(
        public val version: Long,
        public val payload: ByteArray,
    )

    public fun decode(bytes: ByteArray): Decoded {
        val reader = ByteReader(bytes)
        val magic = reader.readInt()
        if (magic != MAGIC) {
            throw BinaryFormatException("bad frame magic 0x${magic.toString(16)}")
        }
        val version = reader.readVarUInt()
        val length = reader.readVarUInt()
        if (length < 0 || length > reader.remaining - 4) {
            throw BinaryFormatException("frame length $length exceeds available ${reader.remaining - 4}")
        }
        val payload = reader.readBytes(length.toInt())
        val expectedCrc = reader.readInt()
        reader.requireExhausted()
        val actualCrc = StableHash.crc32(payload)
        if (actualCrc != expectedCrc) {
            throw BinaryFormatException("frame crc mismatch: stored $expectedCrc, computed $actualCrc")
        }
        return Decoded(version, payload)
    }
}

/** Bit-level writer for compact network state (flags, quantized values). */
public class BitWriter(
    initialCapacity: Int = 64,
) {
    private var buffer: ByteArray = ByteArray(initialCapacity)

    public var bitCount: Int = 0
        private set

    public fun writeBit(value: Boolean): BitWriter {
        ensure(bitCount / 8 + 1)
        if (value) {
            buffer[bitCount / 8] = (buffer[bitCount / 8].toInt() or (1 shl (bitCount % 8))).toByte()
        }
        bitCount++
        return this
    }

    /** Writes the low [bits] bits of [value], least significant first. */
    public fun writeBits(
        value: Long,
        bits: Int,
    ): BitWriter {
        require(bits in 1..64) { "bits must be in 1..64" }
        for (i in 0 until bits) {
            writeBit(value and (1L shl i) != 0L)
        }
        return this
    }

    /** Quantizes [value] in [min, max] into [bits] bits; pair with BitReader.readQuantized. */
    public fun writeQuantized(
        value: Fixed,
        min: Fixed,
        max: Fixed,
        bits: Int,
    ): BitWriter {
        require(min < max) { "quantize range must be increasing" }
        require(bits in 1..31) { "bits must be in 1..31" }
        val levels = (1L shl bits) - 1
        val fraction = (value.clamp(min, max) - min) / (max - min)
        val quantized = (fraction.raw.toLong() * levels + Fixed.SCALE / 2) / Fixed.SCALE
        return writeBits(quantized, bits)
    }

    public fun toByteArray(): ByteArray = buffer.copyOf((bitCount + 7) / 8)

    private fun ensure(bytes: Int) {
        if (bytes <= buffer.size) return
        var newSize = buffer.size
        while (newSize < bytes) newSize *= 2
        buffer = buffer.copyOf(newSize)
    }
}

/** Bit-level reader matching [BitWriter]. */
public class BitReader(
    private val bytes: ByteArray,
) {
    public var bitPosition: Int = 0
        private set

    public val remainingBits: Int get() = bytes.size * 8 - bitPosition

    public fun readBit(): Boolean {
        if (bitPosition >= bytes.size * 8) {
            throw BinaryFormatException("bit reader exhausted at $bitPosition")
        }
        val value = bytes[bitPosition / 8].toInt() and (1 shl (bitPosition % 8)) != 0
        bitPosition++
        return value
    }

    public fun readBits(bits: Int): Long {
        require(bits in 1..64) { "bits must be in 1..64" }
        var result = 0L
        for (i in 0 until bits) {
            if (readBit()) result = result or (1L shl i)
        }
        return result
    }

    public fun readQuantized(
        min: Fixed,
        max: Fixed,
        bits: Int,
    ): Fixed {
        require(min < max) { "quantize range must be increasing" }
        require(bits in 1..31) { "bits must be in 1..31" }
        val levels = (1L shl bits) - 1
        val quantized = readBits(bits)
        val fractionRaw = (quantized * Fixed.SCALE + levels / 2) / levels
        return min + (max - min) * Fixed(fractionRaw.toInt())
    }
}

package dev.ma3d.core

import dev.ma3d.ecs.Entity
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3

/**
 * Versioned binary scene serialization ("MSCN" envelope): magic, version,
 * payload, CRC-32. Nodes are stored in depth-first order with parent indices,
 * local transforms and optional ECS entity references. Version 1 is the
 * current format; readers accept version 1 and reject anything newer with a
 * specific error instead of guessing.
 */
public object SceneBinary {
    public const val MAGIC: String = "MSCN"
    public const val VERSION: Int = 1

    public fun serialize(scene: Scene): ByteArray {
        val nodes = mutableListOf<Pair<SceneNode, Int>>()

        fun collect(
            node: SceneNode,
            parentIndex: Int,
        ) {
            val index = nodes.size
            nodes.add(node to parentIndex)
            for (child in node.children) collect(child, index)
        }
        collect(scene.root, -1)
        val payload = CoreBinaryWriter()
        payload.writeString(scene.name)
        payload.writeVarUInt(nodes.size.toLong())
        for ((node, parentIndex) in nodes) {
            payload.writeString(node.name)
            payload.writeVarInt(parentIndex.toLong())
            val transform = node.localTransform
            payload.writeFloat(transform.position.x)
            payload.writeFloat(transform.position.y)
            payload.writeFloat(transform.position.z)
            payload.writeFloat(transform.rotation.x)
            payload.writeFloat(transform.rotation.y)
            payload.writeFloat(transform.rotation.z)
            payload.writeFloat(transform.rotation.w)
            payload.writeFloat(transform.scale.x)
            payload.writeFloat(transform.scale.y)
            payload.writeFloat(transform.scale.z)
            val entity = node.entity
            payload.writeBoolean(entity != null)
            if (entity != null) {
                payload.writeVarInt(entity.index.toLong())
                payload.writeVarInt(entity.generation.toLong())
            }
        }
        return CoreEnvelope.wrap(MAGIC, VERSION, payload.toByteArray())
    }

    public fun deserialize(bytes: ByteArray): Scene {
        val envelope = CoreEnvelope.unwrap(MAGIC, VERSION, bytes)
        val reader = CoreBinaryReader(envelope.payload)
        val sceneName = reader.readString()
        val nodeCount = reader.readVarUInt().toInt()
        if (nodeCount < 1) throw CoreFormatException("scene has no root node")
        val scene = Scene(sceneName)
        val nodes = mutableListOf<SceneNode>()
        for (index in 0 until nodeCount) {
            val name = reader.readString()
            val parentIndex = reader.readVarInt().toInt()
            val position = Vec3(reader.readFloat(), reader.readFloat(), reader.readFloat())
            val rotation =
                Quat(
                    reader.readFloat(),
                    reader.readFloat(),
                    reader.readFloat(),
                    reader.readFloat(),
                )
            val scale = Vec3(reader.readFloat(), reader.readFloat(), reader.readFloat())
            val hasEntity = reader.readBoolean()
            val entity =
                if (hasEntity) {
                    Entity(reader.readVarInt().toInt(), reader.readVarInt().toInt())
                } else {
                    null
                }
            val transform = Transform(position, rotation, scale)
            val node =
                if (index == 0) {
                    if (parentIndex != -1) {
                        throw CoreFormatException("scene root must have parent index -1")
                    }
                    scene.root.localTransform = transform
                    scene.root
                } else {
                    if (parentIndex !in nodes.indices) {
                        throw CoreFormatException("scene node $index has bad parent index $parentIndex")
                    }
                    val created = SceneNode(name, transform, entity)
                    nodes[parentIndex].addChild(created)
                    created
                }
            nodes.add(node)
        }
        reader.expectExhausted()
        return scene
    }

    /** Structural fingerprint: hash of names, hierarchy and transforms. */
    public fun fingerprint(scene: Scene): String {
        val hasher = StateHasher()
        scene.root.walk { node, depth ->
            hasher.addInt(depth)
            hasher.addString(node.name)
            hasher.addVec3(node.localTransform.position)
            hasher.addFloat(node.localTransform.rotation.x)
            hasher.addFloat(node.localTransform.rotation.y)
            hasher.addFloat(node.localTransform.rotation.z)
            hasher.addFloat(node.localTransform.rotation.w)
            hasher.addVec3(node.localTransform.scale)
            hasher.addInt(node.entity?.index ?: -1)
            hasher.addInt(node.entity?.generation ?: -1)
        }
        return hasher.resultHex()
    }
}

public class CoreFormatException(
    message: String,
) : Exception(message)

/**
 * Minimal binary writer for core formats. Core intentionally does not depend
 * on the assets module, so the envelope/varint primitives live here too;
 * the wire format matches dev.ma3d.assets.BinaryEnvelope exactly.
 */
public class CoreBinaryWriter {
    private var buffer: ByteArray = ByteArray(256)
    public var size: Int = 0
        private set

    private fun ensureCapacity(extra: Int) {
        if (size + extra > buffer.size) {
            var newSize = buffer.size * 2
            while (newSize < size + extra) newSize *= 2
            buffer = buffer.copyOf(newSize)
        }
    }

    public fun writeByte(value: Int): CoreBinaryWriter {
        ensureCapacity(1)
        buffer[size++] = value.toByte()
        return this
    }

    public fun writeBytes(bytes: ByteArray): CoreBinaryWriter {
        ensureCapacity(bytes.size)
        bytes.copyInto(buffer, size)
        size += bytes.size
        return this
    }

    public fun writeBoolean(value: Boolean): CoreBinaryWriter = writeByte(if (value) 1 else 0)

    public fun writeInt(value: Int): CoreBinaryWriter {
        ensureCapacity(4)
        for (i in 0 until 4) buffer[size++] = (value shr (i * 8)).toByte()
        return this
    }

    public fun writeLong(value: Long): CoreBinaryWriter {
        ensureCapacity(8)
        for (i in 0 until 8) buffer[size++] = (value shr (i * 8)).toByte()
        return this
    }

    public fun writeFloat(value: Float): CoreBinaryWriter = writeInt(value.toRawBits())

    public fun writeDouble(value: Double): CoreBinaryWriter = writeLong(value.toRawBits())

    public fun writeVarUInt(value: Long): CoreBinaryWriter {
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

    public fun writeVarInt(value: Long): CoreBinaryWriter = writeVarUInt((value shl 1) xor (value shr 63))

    public fun writeString(value: String): CoreBinaryWriter {
        val bytes = value.encodeToByteArray()
        writeVarUInt(bytes.size.toLong())
        return writeBytes(bytes)
    }

    public fun writeByteArray(bytes: ByteArray): CoreBinaryWriter {
        writeVarUInt(bytes.size.toLong())
        return writeBytes(bytes)
    }

    public fun toByteArray(): ByteArray = buffer.copyOf(size)
}

public class CoreBinaryReader(
    private val bytes: ByteArray,
) {
    private var position: Int = 0
    public val remaining: Int get() = bytes.size - position
    public val offset: Int get() = position

    private fun requireBytes(
        count: Int,
        what: String,
    ) {
        if (remaining < count) {
            throw CoreFormatException(
                "unexpected end of data reading $what at offset $position",
            )
        }
    }

    public fun readByte(): Int {
        requireBytes(1, "byte")
        return bytes[position++].toInt() and 0xFF
    }

    public fun readBytes(count: Int): ByteArray {
        requireBytes(count, "bytes")
        val result = bytes.copyOfRange(position, position + count)
        position += count
        return result
    }

    public fun readBoolean(): Boolean = readByte() != 0

    public fun readInt(): Int {
        requireBytes(4, "int")
        var value = 0
        for (i in 0 until 4) {
            value = value or ((bytes[position + i].toInt() and 0xFF) shl (i * 8))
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
            if (shift >= 64) throw CoreFormatException("varint too long")
        }
    }

    public fun readVarInt(): Long {
        val encoded = readVarUInt()
        return (encoded ushr 1) xor -(encoded and 1L)
    }

    public fun readString(): String {
        val length = readVarUInt()
        if (length > remaining) {
            throw CoreFormatException("string length $length exceeds remaining $remaining")
        }
        return readBytes(length.toInt()).decodeToString()
    }

    public fun readByteArray(): ByteArray {
        val length = readVarUInt()
        if (length > remaining) {
            throw CoreFormatException("byte array length $length exceeds remaining $remaining")
        }
        return readBytes(length.toInt())
    }

    public fun expectExhausted() {
        if (remaining != 0) {
            throw CoreFormatException("$remaining trailing bytes at offset $position")
        }
    }
}

/** CRC-32 (IEEE) and the versioned envelope, matching the assets module wire format. */
public object CoreEnvelope {
    public class Envelope(
        public val version: Int,
        public val payload: ByteArray,
    )

    public fun crc32(bytes: ByteArray): Int {
        var crc = -1
        for (byte in bytes) {
            crc = crc xor (byte.toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor 0xEDB88320.toInt() else crc ushr 1
            }
        }
        return crc xor -1
    }

    public fun wrap(
        magic: String,
        version: Int,
        payload: ByteArray,
    ): ByteArray {
        require(magic.length == 4) { "envelope magic must be 4 characters" }
        val writer = CoreBinaryWriter()
        writer.writeBytes(magic.encodeToByteArray())
        writer.writeVarUInt(version.toLong())
        writer.writeVarUInt(payload.size.toLong())
        writer.writeBytes(payload)
        writer.writeInt(crc32(payload))
        return writer.toByteArray()
    }

    public fun unwrap(
        magic: String,
        maxSupportedVersion: Int,
        bytes: ByteArray,
    ): Envelope {
        require(magic.length == 4) { "envelope magic must be 4 characters" }
        val reader = CoreBinaryReader(bytes)
        val actualMagic = reader.readBytes(4).decodeToString()
        if (actualMagic != magic) {
            throw CoreFormatException("bad magic: expected $magic, got $actualMagic")
        }
        val version = reader.readVarUInt()
        if (version > maxSupportedVersion) {
            throw CoreFormatException(
                "unsupported $magic version $version (max supported $maxSupportedVersion)",
            )
        }
        val length = reader.readVarUInt()
        if (length > reader.remaining - 4) {
            throw CoreFormatException("$magic payload length $length exceeds data")
        }
        val payload = reader.readBytes(length.toInt())
        val storedCrc = reader.readInt()
        if (storedCrc != crc32(payload)) {
            throw CoreFormatException("$magic payload CRC mismatch (corrupted data)")
        }
        reader.expectExhausted()
        return Envelope(version.toInt(), payload)
    }
}

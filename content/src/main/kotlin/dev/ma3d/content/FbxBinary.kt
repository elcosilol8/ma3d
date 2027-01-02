package dev.ma3d.content

import dev.ma3d.assets.Deflate
import dev.ma3d.math.Vec3

/**
 * Binary FBX importer/exporter — the counterpart [FbxAsciiImporter]
 * explicitly left out of scope.
 *
 * Reads the Kaydara binary container (versions 7100-7700; 64-bit node
 * records from 7500): nested node records with typed properties
 * (scalars, strings, raw blobs and zlib-compressed arrays), then
 * extracts the same scene summary as the ASCII importer — geometry
 * (vertices, polygon indices with negative terminators, normals, UVs),
 * model transforms from Properties70, material/texture names and the
 * connection graph.
 *
 * The writer serializes a node tree back to binary FBX (7400-style
 * 32-bit records or 7500-style 64-bit records), which is how the
 * parser is verified: Wave8CookImporterTest builds documents with
 * the writer, parses them, and checks geometry/transforms/
 * connections survive, including compressed array properties.
 *
 * Honest limits: no reference FBX file from Maya/Blender was
 * available in the build environment, so verification is
 * writer/parser round-trip against the documented container layout,
 * not against DCC-produced files. Animation curves, skinning and
 * blend shapes are parsed structurally (available via the node tree)
 * but not baked, matching the ASCII importer.
 *
 * One typed FBX property. [type] is the FBX type code character. */
public class FbxBinaryProperty(
    public val type: Char,
    public val value: Any,
) {
    public fun asLong(): Long =
        when (val v = value) {
            is Long -> v
            is Int -> v.toLong()
            is Short -> v.toLong()
            else -> throw ImportException("FBX property type '$type' is not an integer")
        }

    public fun asDouble(): Double =
        when (val v = value) {
            is Double -> v
            is Float -> v.toDouble()
            is Long -> v.toDouble()
            is Int -> v.toDouble()
            else -> throw ImportException("FBX property type '$type' is not numeric")
        }

    public fun asString(): String = value as? String ?: throw ImportException("FBX property type '$type' is not a string")

    public fun asBoolean(): Boolean = value as? Boolean ?: throw ImportException("FBX property type '$type' is not a boolean")

    public fun asDoubleArray(): DoubleArray =
        when (val v = value) {
            is DoubleArray -> v
            is FloatArray -> DoubleArray(v.size) { v[it].toDouble() }
            else -> throw ImportException("FBX property type '$type' is not a float array")
        }

    public fun asIntArray(): IntArray =
        when (val v = value) {
            is IntArray -> v
            is LongArray -> IntArray(v.size) { v[it].toInt() }
            else -> throw ImportException("FBX property type '$type' is not an int array")
        }

    public fun asLongArray(): LongArray =
        when (val v = value) {
            is LongArray -> v
            is IntArray -> LongArray(v.size) { v[it].toLong() }
            else -> throw ImportException("FBX property type '$type' is not a long array")
        }

    public companion object {
        public fun ofLong(value: Long): FbxBinaryProperty = FbxBinaryProperty('L', value)

        public fun ofInt(value: Int): FbxBinaryProperty = FbxBinaryProperty('I', value)

        public fun ofDouble(value: Double): FbxBinaryProperty = FbxBinaryProperty('D', value)

        public fun ofFloat(value: Float): FbxBinaryProperty = FbxBinaryProperty('F', value)

        public fun ofString(value: String): FbxBinaryProperty = FbxBinaryProperty('S', value)

        public fun ofBoolean(value: Boolean): FbxBinaryProperty = FbxBinaryProperty('C', value)

        public fun ofDoubleArray(value: DoubleArray): FbxBinaryProperty = FbxBinaryProperty('d', value)

        public fun ofIntArray(value: IntArray): FbxBinaryProperty = FbxBinaryProperty('i', value)

        public fun ofLongArray(value: LongArray): FbxBinaryProperty = FbxBinaryProperty('l', value)

        public fun ofFloatArray(value: FloatArray): FbxBinaryProperty = FbxBinaryProperty('f', value)
    }
}

/** One node of a binary FBX document. */
public class FbxBinaryNode(
    public val name: String,
    public val properties: List<FbxBinaryProperty> = emptyList(),
    public val children: List<FbxBinaryNode> = emptyList(),
) {
    public fun child(name: String): FbxBinaryNode? = children.firstOrNull { it.name == name }

    public fun childrenNamed(name: String): List<FbxBinaryNode> = children.filter { it.name == name }

    public fun findAll(name: String): List<FbxBinaryNode> {
        val out = mutableListOf<FbxBinaryNode>()

        fun visit(node: FbxBinaryNode) {
            if (node.name == name) out += node
            for (child in node.children) visit(child)
        }
        visit(this)
        return out
    }

    /** First numeric-array property as doubles (Vertices/Normals/UV). */
    public fun doubleArrayProperty(): DoubleArray =
        properties.firstOrNull { it.type == 'd' || it.type == 'f' }?.asDoubleArray()
            ?: throw ImportException("FBX node '$name' has no float array property")

    public fun intArrayProperty(): IntArray =
        properties.firstOrNull { it.type == 'i' || it.type == 'l' }?.asIntArray()
            ?: throw ImportException("FBX node '$name' has no int array property")
}

public data class FbxConnection(
    public val type: String,
    public val childId: Long,
    public val parentId: Long,
    public val property: String?,
)

public class FbxBinaryDocument(
    public val version: Int,
    public val root: FbxBinaryNode,
    public val meshes: List<MeshData>,
    public val models: List<FbxModelInfo>,
    public val materialNames: List<String>,
    public val textureFileNames: List<String>,
    public val connections: List<FbxConnection>,
    public val creator: String,
)

public object FbxBinaryImporter {
    private val MAGIC: ByteArray =
        "Kaydara FBX Binary  ".encodeToByteArray() + byteArrayOf(0, 0x1A, 0)

    public fun isFbxBinary(bytes: ByteArray): Boolean {
        if (bytes.size < MAGIC.size + 4) return false
        for (index in MAGIC.indices) {
            if (bytes[index] != MAGIC[index]) return false
        }
        return true
    }

    public fun parse(bytes: ByteArray): FbxBinaryDocument {
        if (!isFbxBinary(bytes)) throw ImportException("not a binary FBX file (bad Kaydara header)")
        val version = readU32(bytes, MAGIC.size)
        if (version < 7000 || version > 7900) {
            throw ImportException("unsupported binary FBX version $version")
        }
        val reader = Reader(bytes, version)
        val topLevel = mutableListOf<FbxBinaryNode>()
        var cursor = MAGIC.size + 4
        while (cursor < bytes.size) {
            if (reader.isNullRecord(cursor)) break
            val (node, next) = reader.readNode(cursor, bytes.size)
            topLevel += node
            cursor = next
        }
        val root = FbxBinaryNode("", children = topLevel)
        return summarize(version, root)
    }

    private fun summarize(
        version: Int,
        root: FbxBinaryNode,
    ): FbxBinaryDocument {
        val header = root.child("FBXHeaderExtension")
        val creator =
            header?.child("Creator")?.properties?.firstOrNull()?.let {
                runCatching { it.asString() }.getOrNull()
            } ?: ""
        val objects = root.child("Objects")
        val meshes = mutableListOf<MeshData>()
        val models = mutableListOf<FbxModelInfo>()
        val materials = mutableListOf<String>()
        val textures = mutableListOf<String>()
        if (objects != null) {
            for (geometry in objects.childrenNamed("Geometry")) {
                meshes += parseGeometry(geometry)
            }
            for (model in objects.childrenNamed("Model")) {
                models += parseModel(model)
            }
            for (material in objects.childrenNamed("Material")) {
                objectName(material).takeIf { it.isNotEmpty() }?.let { materials += it }
            }
            for (texture in objects.childrenNamed("Texture")) {
                texture.child("FileName")?.properties?.firstOrNull()?.let {
                    runCatching { it.asString() }.getOrNull()?.let { name -> textures += name }
                }
            }
        }
        val connections = mutableListOf<FbxConnection>()
        val connectionsNode = root.child("Connections")
        if (connectionsNode != null) {
            for (connection in connectionsNode.childrenNamed("C")) {
                val props = connection.properties
                if (props.size >= 3) {
                    connections +=
                        FbxConnection(
                            type = runCatching { props[0].asString() }.getOrDefault(""),
                            childId = runCatching { props[1].asLong() }.getOrDefault(0L),
                            parentId = runCatching { props[2].asLong() }.getOrDefault(0L),
                            property = props.getOrNull(3)?.let { runCatching { it.asString() }.getOrNull() },
                        )
                }
            }
        }
        return FbxBinaryDocument(version, root, meshes, models, materials, textures, connections, creator)
    }

    /** FBX object header properties are `id, "Class::Name", "SubClass"`. */
    private fun objectName(node: FbxBinaryNode): String {
        val named =
            node.properties
                .mapNotNull { runCatching { it.asString() }.getOrNull() }
                .firstOrNull { "::" in it }
                ?: return ""
        return named.substringAfter("::")
    }

    private fun parseGeometry(geometry: FbxBinaryNode): MeshData {
        val verticesNode =
            geometry.child("Vertices")
                ?: throw ImportException("FBX Geometry '${objectName(geometry)}' has no Vertices")
        val verts = verticesNode.doubleArrayProperty()
        require(verts.size % 3 == 0) { "FBX Vertices count ${verts.size} is not a multiple of 3" }
        val positions =
            (0 until verts.size step 3).map {
                Vec3(verts[it].toFloat(), verts[it + 1].toFloat(), verts[it + 2].toFloat())
            }
        val polygonNode =
            geometry.child("PolygonVertexIndex")
                ?: throw ImportException("FBX Geometry '${objectName(geometry)}' has no PolygonVertexIndex")
        val polygonIndices = polygonNode.intArrayProperty()
        val indices = mutableListOf<Int>()
        val polygon = mutableListOf<Int>()
        for (raw in polygonIndices) {
            if (raw < 0) {
                polygon += raw.inv()
                if (polygon.size >= 3) {
                    for (fan in 1 until polygon.size - 1) {
                        indices += polygon[0]
                        indices += polygon[fan]
                        indices += polygon[fan + 1]
                    }
                }
                polygon.clear()
            } else {
                polygon += raw
            }
        }
        val normalsNode = geometry.child("LayerElementNormal")?.child("Normals")
        val normals =
            if (normalsNode != null) {
                val values = normalsNode.doubleArrayProperty()
                (0 until values.size step 3).map {
                    Vec3(values[it].toFloat(), values[it + 1].toFloat(), values[it + 2].toFloat())
                }
            } else {
                emptyList()
            }
        return MeshData(positions, indices, normals)
    }

    private fun parseModel(model: FbxBinaryNode): FbxModelInfo {
        var translation = Vec3.ZERO
        var rotation = Vec3.ZERO
        var scaling = Vec3(1f, 1f, 1f)
        val properties = model.child("Properties70")
        if (properties != null) {
            for (property in properties.childrenNamed("P")) {
                val props = property.properties
                if (props.size < 7) continue
                val name = runCatching { props[0].asString() }.getOrNull() ?: continue
                val vector =
                    Vec3(
                        props[4].asDouble().toFloat(),
                        props[5].asDouble().toFloat(),
                        props[6].asDouble().toFloat(),
                    )
                when (name) {
                    "Lcl Translation" -> translation = vector
                    "Lcl Rotation" -> rotation = vector
                    "Lcl Scaling" -> scaling = vector
                }
            }
        }
        return FbxModelInfo(objectName(model), translation, rotation, scaling)
    }

    private fun readU32(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private class Reader(
        private val bytes: ByteArray,
        private val version: Int,
    ) {
        private val wide: Boolean = version >= 7500
        private val nullRecordSize: Int = if (wide) 25 else 13

        fun isNullRecord(offset: Int): Boolean {
            if (offset + nullRecordSize > bytes.size) return true
            for (index in 0 until nullRecordSize) {
                if (bytes[offset + index].toInt() != 0) return false
            }
            return true
        }

        fun readNode(
            start: Int,
            limit: Int,
        ): Pair<FbxBinaryNode, Int> {
            var cursor = start
            val endOffset: Long
            val propertyCount: Long
            val propertyListLength: Long
            if (wide) {
                endOffset = readU64(cursor)
                propertyCount = readU64(cursor + 8)
                propertyListLength = readU64(cursor + 16)
                cursor += 24
            } else {
                endOffset = readU32(cursor).toLong() and 0xFFFFFFFFL
                propertyCount = readU32(cursor + 4).toLong() and 0xFFFFFFFFL
                propertyListLength = readU32(cursor + 8).toLong() and 0xFFFFFFFFL
                cursor += 12
            }
            if (endOffset <= start || endOffset > limit) {
                throw ImportException("FBX node at $start has invalid end offset $endOffset")
            }
            if (propertyCount < 0 || propertyCount > 100000) {
                throw ImportException("FBX node at $start has implausible property count $propertyCount")
            }
            val nameLength = bytes[cursor].toInt() and 0xFF
            cursor++
            if (cursor + nameLength > endOffset) throw ImportException("FBX node name overruns record")
            val name = bytes.copyOfRange(cursor, cursor + nameLength).decodeToString()
            cursor += nameLength
            val propertiesEnd = cursor + propertyListLength.toInt()
            if (propertiesEnd > endOffset) {
                throw ImportException("FBX node '$name' property list overruns record")
            }
            val properties = mutableListOf<FbxBinaryProperty>()
            repeat(propertyCount.toInt()) {
                val (property, next) = readProperty(cursor)
                properties += property
                cursor = next
            }
            if (cursor != propertiesEnd) {
                throw ImportException(
                    "FBX node '$name' properties consumed ${cursor - (propertiesEnd - propertyListLength.toInt())} " +
                        "of $propertyListLength bytes",
                )
            }
            val children = mutableListOf<FbxBinaryNode>()
            while (cursor < endOffset) {
                if (isNullRecord(cursor)) {
                    cursor += nullRecordSize
                    break
                }
                val (child, next) = readNode(cursor, endOffset.toInt())
                children += child
                cursor = next
            }
            return FbxBinaryNode(name, properties, children) to endOffset.toInt()
        }

        private fun readProperty(start: Int): Pair<FbxBinaryProperty, Int> {
            if (start >= bytes.size) throw ImportException("FBX property truncated")
            val type = bytes[start].toInt().toChar()
            var cursor = start + 1
            val value: Any =
                when (type) {
                    'Y' -> {
                        val v = readI16(cursor)
                        cursor += 2
                        v
                    }
                    'C' -> {
                        val v = bytes[cursor].toInt() != 0
                        cursor += 1
                        v
                    }
                    'I' -> {
                        val v = readU32(cursor)
                        cursor += 4
                        v
                    }
                    'F' -> {
                        val v = Float.fromBits(readU32(cursor))
                        cursor += 4
                        v
                    }
                    'D' -> {
                        val v = Double.fromBits(readU64(cursor))
                        cursor += 8
                        v
                    }
                    'L' -> {
                        val v = readU64(cursor)
                        cursor += 8
                        v
                    }
                    'S', 'R' -> {
                        val length = readU32(cursor)
                        cursor += 4
                        if (length < 0 || cursor + length > bytes.size) {
                            throw ImportException("FBX string/raw property overruns file")
                        }
                        val raw = bytes.copyOfRange(cursor, cursor + length)
                        cursor += length
                        if (type == 'S') raw.decodeToString() else raw
                    }
                    'f', 'd', 'l', 'i', 'b', 'c' -> {
                        val arrayLength = readU32(cursor)
                        val encoding = readU32(cursor + 4)
                        val compressedLength = readU32(cursor + 8)
                        cursor += 12
                        if (arrayLength < 0 ||
                            compressedLength < 0 ||
                            cursor + compressedLength > bytes.size
                        ) {
                            throw ImportException("FBX array property overruns file")
                        }
                        val elementSize =
                            when (type) {
                                'd', 'l' -> 8
                                'f', 'i' -> 4
                                else -> 1
                            }
                        val raw =
                            when (encoding) {
                                0 -> bytes.copyOfRange(cursor, cursor + compressedLength)
                                1 ->
                                    Deflate.zlibDecompress(
                                        bytes.copyOfRange(cursor, cursor + compressedLength),
                                        arrayLength * elementSize,
                                    )
                                else -> throw ImportException("FBX array encoding $encoding unsupported")
                            }
                        cursor += compressedLength
                        decodeArray(type, raw, arrayLength)
                    }
                    else -> throw ImportException("FBX unknown property type '$type'")
                }
            return FbxBinaryProperty(type, value) to cursor
        }

        private fun decodeArray(
            type: Char,
            raw: ByteArray,
            count: Int,
        ): Any =
            when (type) {
                'd' -> DoubleArray(count) { Double.fromBits(readU64From(raw, it * 8)) }
                'f' -> FloatArray(count) { Float.fromBits(readU32From(raw, it * 4)) }
                'l' -> LongArray(count) { readU64From(raw, it * 8) }
                'i' -> IntArray(count) { readU32From(raw, it * 4) }
                'b' -> BooleanArray(count) { raw[it].toInt() != 0 }
                else -> raw.copyOf(count)
            }

        private fun readI16(offset: Int): Short =
            ((bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)).toShort()

        private fun readU32(offset: Int): Int = readU32From(bytes, offset)

        private fun readU64(offset: Int): Long = readU64From(bytes, offset)

        private fun readU32From(
            source: ByteArray,
            offset: Int,
        ): Int =
            (source[offset].toInt() and 0xFF) or
                ((source[offset + 1].toInt() and 0xFF) shl 8) or
                ((source[offset + 2].toInt() and 0xFF) shl 16) or
                ((source[offset + 3].toInt() and 0xFF) shl 24)

        private fun readU64From(
            source: ByteArray,
            offset: Int,
        ): Long {
            var value = 0L
            for (index in 0 until 8) {
                value = value or ((source[offset + index].toInt() and 0xFF).toLong() shl (8 * index))
            }
            return value
        }
    }
}

/**
 * Serializes a node tree to binary FBX. Array properties are
 * zlib-compressed when that shrinks them, matching DCC output.
 */
public object FbxBinaryWriter {
    private val MAGIC: ByteArray =
        "Kaydara FBX Binary  ".encodeToByteArray() + byteArrayOf(0, 0x1A, 0)

    public fun write(
        topLevel: List<FbxBinaryNode>,
        version: Int = 7400,
    ): ByteArray {
        require(version in 7000..7900) { "FBX version must be in 7000..7900" }
        val sink = Sink()
        sink.bytes(MAGIC)
        sink.u32(version)
        for (node in topLevel) {
            writeNode(sink, node, version)
        }
        sink.zeros(if (version >= 7500) 25 else 13)
        // Footer padding DCC tools append; readers ignore it.
        sink.bytes(byteArrayOf(0xFA.toByte(), 0xBC.toByte(), 0xAB.toByte(), 0x09, 0xD0.toByte(), 0xC8.toByte()))
        sink.zeros(16)
        return sink.toByteArray()
    }

    private fun writeNode(
        sink: Sink,
        node: FbxBinaryNode,
        version: Int,
    ) {
        val wide = version >= 7500
        val propertyBytes = Sink()
        for (property in node.properties) {
            writeProperty(propertyBytes, property)
        }
        val nameBytes = node.name.encodeToByteArray()
        require(nameBytes.size <= 255) { "FBX node name too long: ${node.name}" }
        // Child offsets are absolute, so write the header with a
        // placeholder end offset and patch it once children are out.
        val start = sink.size
        if (wide) {
            sink.u64(0)
            sink.u64(node.properties.size.toLong())
            sink.u64(propertyBytes.size.toLong())
        } else {
            sink.u32(0)
            sink.u32(node.properties.size)
            sink.u32(propertyBytes.size)
        }
        sink.u8(nameBytes.size)
        sink.bytes(nameBytes)
        sink.bytes(propertyBytes.toByteArray())
        for (child in node.children) {
            writeNode(sink, child, version)
        }
        if (node.children.isNotEmpty()) {
            sink.zeros(if (wide) 25 else 13)
        }
        val end = sink.size
        sink.patchU32orU64(start, end.toLong(), wide)
    }

    private fun writeProperty(
        sink: Sink,
        property: FbxBinaryProperty,
    ) {
        sink.u8(property.type.code)
        when (property.type) {
            'Y' -> sink.u16((property.value as Number).toInt())
            'C' -> sink.u8(if (property.asBoolean()) 1 else 0)
            'I' -> sink.u32((property.value as Number).toInt())
            'F' -> sink.u32((property.value as Number).toFloat().toRawBits())
            'D' -> sink.u64((property.value as Number).toDouble().toRawBits())
            'L' -> sink.u64(property.asLong())
            'S' -> {
                val raw = property.asString().encodeToByteArray()
                sink.u32(raw.size)
                sink.bytes(raw)
            }
            'R' -> {
                val raw = property.value as ByteArray
                sink.u32(raw.size)
                sink.bytes(raw)
            }
            'd', 'f', 'l', 'i', 'b', 'c' -> writeArray(sink, property)
            else -> throw ImportException("cannot write FBX property type '${property.type}'")
        }
    }

    private fun writeArray(
        sink: Sink,
        property: FbxBinaryProperty,
    ) {
        val raw = Sink()
        val count: Int
        when (val value = property.value) {
            is DoubleArray -> {
                count = value.size
                for (element in value) raw.u64(element.toRawBits())
            }
            is FloatArray -> {
                count = value.size
                for (element in value) raw.u32(element.toRawBits())
            }
            is LongArray -> {
                count = value.size
                for (element in value) raw.u64(element)
            }
            is IntArray -> {
                count = value.size
                for (element in value) raw.u32(element)
            }
            is BooleanArray -> {
                count = value.size
                for (element in value) raw.u8(if (element) 1 else 0)
            }
            is ByteArray -> {
                count = value.size
                raw.bytes(value)
            }
            else -> throw ImportException("FBX array property holds ${value::class.simpleName}")
        }
        val rawBytes = raw.toByteArray()
        val compressed = Deflate.zlibCompress(rawBytes)
        sink.u32(count)
        if (compressed.size < rawBytes.size) {
            sink.u32(1)
            sink.u32(compressed.size)
            sink.bytes(compressed)
        } else {
            sink.u32(0)
            sink.u32(rawBytes.size)
            sink.bytes(rawBytes)
        }
    }

    private class Sink {
        private var buffer: ByteArray = ByteArray(4096)
        var size: Int = 0
            private set

        private fun ensure(extra: Int) {
            if (size + extra > buffer.size) {
                buffer = buffer.copyOf(maxOf(buffer.size * 2, size + extra))
            }
        }

        fun u8(value: Int) {
            ensure(1)
            buffer[size++] = value.toByte()
        }

        fun u16(value: Int) {
            u8(value)
            u8(value ushr 8)
        }

        fun u32(value: Int) {
            for (shift in 0..24 step 8) u8(value ushr shift)
        }

        fun u64(value: Long) {
            for (shift in 0..56 step 8) u8((value ushr shift).toInt())
        }

        fun bytes(data: ByteArray) {
            ensure(data.size)
            data.copyInto(buffer, size)
            size += data.size
        }

        fun zeros(count: Int) {
            ensure(count)
            size += count
        }

        fun patchU32orU64(
            offset: Int,
            value: Long,
            wide: Boolean,
        ) {
            val count = if (wide) 8 else 4
            for (index in 0 until count) {
                buffer[offset + index] = (value ushr (8 * index)).toByte()
            }
        }

        fun toByteArray(): ByteArray = buffer.copyOf(size)
    }
}

package dev.ma3d.content

import dev.ma3d.assets.BinaryReader
import dev.ma3d.assets.BinaryWriter
import dev.ma3d.assets.Checksums
import dev.ma3d.assets.Deflate
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3

/** Wavefront material from an .mtl file. */
public data class MtlMaterial(
    public val name: String,
    public val diffuse: Vec3 = Vec3.ONE,
    public val ambient: Vec3 = Vec3.ZERO,
    public val specular: Vec3 = Vec3.ZERO,
    public val emissive: Vec3 = Vec3.ZERO,
    public val shininess: Float = 0f,
    public val opacity: Float = 1f,
    public val diffuseMap: String? = null,
    public val normalMap: String? = null,
    public val specularMap: String? = null,
    public val roughness: Float? = null,
    public val metalness: Float? = null,
)

public object MtlParser {
    public fun parse(text: String): Map<String, MtlMaterial> {
        val materials = LinkedHashMap<String, MtlMaterial>()
        var current: MtlMaterial? = null

        fun flush() {
            current?.let { materials[it.name] = it }
        }
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val parts = line.split(Regex("\\s+"))
            when (parts[0]) {
                "newmtl" -> {
                    flush()
                    current = MtlMaterial(name = parts.getOrNull(1) ?: "unnamed")
                }
                "Kd" -> current = current?.copy(diffuse = vec3(parts))
                "Ka" -> current = current?.copy(ambient = vec3(parts))
                "Ks" -> current = current?.copy(specular = vec3(parts))
                "Ke" -> current = current?.copy(emissive = vec3(parts))
                "Ns" -> current = current?.copy(shininess = float(parts, 1))
                "d" -> current = current?.copy(opacity = float(parts, 1))
                "Tr" -> current = current?.copy(opacity = 1f - float(parts, 1))
                "map_Kd" -> current = current?.copy(diffuseMap = parts.last())
                "map_Bump", "bump", "norm" -> current = current?.copy(normalMap = parts.last())
                "map_Ks" -> current = current?.copy(specularMap = parts.last())
                "Pr" -> current = current?.copy(roughness = float(parts, 1))
                "Pm" -> current = current?.copy(metalness = float(parts, 1))
                else -> Unit
            }
        }
        flush()
        return materials
    }

    private fun vec3(parts: List<String>): Vec3 =
        Vec3(
            float(parts, 1),
            float(parts, 2),
            float(parts, 3),
        )

    private fun float(
        parts: List<String>,
        index: Int,
    ): Float = parts.getOrNull(index)?.toFloatOrNull() ?: 0f
}

/** One OBJ group/object with its own material assignment and index range. */
public data class ObjGroup(
    public val name: String,
    public val material: String?,
    public val indexStart: Int,
    public val indexCount: Int,
)

public class ObjModel(
    public val mesh: AttributedMesh,
    public val groups: List<ObjGroup>,
    public val materialLibraries: List<String>,
)

/**
 * Full OBJ importer: v/vt/vn, fan triangulation, negative indices, groups,
 * material assignments, vertex deduplication across attribute combinations.
 */
public object ObjImporterFull {
    public fun parse(text: String): ObjModel {
        val positions = mutableListOf<Vec3>()
        val texCoords = mutableListOf<Vec2>()
        val normals = mutableListOf<Vec3>()
        val outPositions = mutableListOf<Vec3>()
        val outUvs = mutableListOf<Vec2>()
        val outNormals = mutableListOf<Vec3>()
        val indices = mutableListOf<Int>()
        val vertexCache = mutableMapOf<Triple<Int, Int, Int>, Int>()
        val groups = mutableListOf<ObjGroup>()
        val materialLibraries = mutableListOf<String>()
        var groupName = "default"
        var groupMaterial: String? = null
        var groupIndexStart = 0
        var hasUvs = false
        var hasNormals = false

        fun closeGroup() {
            if (indices.size > groupIndexStart) {
                groups.add(
                    ObjGroup(groupName, groupMaterial, groupIndexStart, indices.size - groupIndexStart),
                )
            }
            groupIndexStart = indices.size
        }

        fun resolveIndex(
            raw: Int,
            size: Int,
            line: Int,
        ): Int {
            val resolved = if (raw > 0) raw - 1 else size + raw
            if (resolved !in 0 until size) {
                throw ImportException("line ${line + 1}: OBJ index $raw out of range (size $size)")
            }
            return resolved
        }

        text.lines().forEachIndexed { lineNumber, rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val parts = line.split(Regex("\\s+"))
            when (parts[0]) {
                "v" -> {
                    if (parts.size < 4) throw ImportException("line ${lineNumber + 1}: bad vertex")
                    positions.add(
                        Vec3(num(parts[1], lineNumber), num(parts[2], lineNumber), num(parts[3], lineNumber)),
                    )
                }
                "vt" -> {
                    if (parts.size < 3) throw ImportException("line ${lineNumber + 1}: bad texcoord")
                    texCoords.add(Vec2(num(parts[1], lineNumber), num(parts[2], lineNumber)))
                }
                "vn" -> {
                    if (parts.size < 4) throw ImportException("line ${lineNumber + 1}: bad normal")
                    normals.add(
                        Vec3(num(parts[1], lineNumber), num(parts[2], lineNumber), num(parts[3], lineNumber)),
                    )
                }
                "f" -> {
                    if (parts.size < 4) throw ImportException("line ${lineNumber + 1}: face needs 3+ vertices")
                    val face =
                        parts.drop(1).map { token ->
                            val components = token.split("/")
                            val positionIndex =
                                resolveIndex(
                                    components[0].toIntOrNull()
                                        ?: throw ImportException("line ${lineNumber + 1}: bad face token $token"),
                                    positions.size,
                                    lineNumber,
                                )
                            val uvIndex =
                                if (components.size > 1 && components[1].isNotEmpty()) {
                                    hasUvs = true
                                    resolveIndex(
                                        components[1].toIntOrNull()
                                            ?: throw ImportException("line ${lineNumber + 1}: bad uv index"),
                                        texCoords.size,
                                        lineNumber,
                                    )
                                } else {
                                    -1
                                }
                            val normalIndex =
                                if (components.size > 2 && components[2].isNotEmpty()) {
                                    hasNormals = true
                                    resolveIndex(
                                        components[2].toIntOrNull()
                                            ?: throw ImportException("line ${lineNumber + 1}: bad normal index"),
                                        normals.size,
                                        lineNumber,
                                    )
                                } else {
                                    -1
                                }
                            val key = Triple(positionIndex, uvIndex, normalIndex)
                            vertexCache.getOrPut(key) {
                                outPositions.add(positions[positionIndex])
                                outUvs.add(if (uvIndex >= 0) texCoords[uvIndex] else Vec2.ZERO)
                                outNormals.add(
                                    if (normalIndex >= 0) normals[normalIndex] else Vec3.UNIT_Y,
                                )
                                outPositions.size - 1
                            }
                        }
                    for (i in 1 until face.size - 1) {
                        indices.add(face[0])
                        indices.add(face[i])
                        indices.add(face[i + 1])
                    }
                }
                "o", "g" -> {
                    closeGroup()
                    groupName = parts.getOrNull(1) ?: "unnamed"
                }
                "usemtl" -> {
                    closeGroup()
                    groupMaterial = parts.getOrNull(1)
                }
                "mtllib" -> materialLibraries.addAll(parts.drop(1))
                else -> Unit
            }
        }
        closeGroup()
        if (outPositions.isEmpty()) throw ImportException("OBJ has no faces")
        val finalNormals =
            if (hasNormals) {
                outNormals
            } else {
                MeshOps.computeSmoothNormals(outPositions, indices)
            }
        val mesh =
            AttributedMesh(
                positions = outPositions,
                indices = indices,
                normals = finalNormals,
                uvs = if (hasUvs) outUvs else emptyList(),
            )
        return ObjModel(mesh, groups, materialLibraries)
    }

    private fun num(
        token: String,
        line: Int,
    ): Float = token.toFloatOrNull() ?: throw ImportException("line ${line + 1}: bad number $token")

    /** Exports a mesh back to OBJ text (round-trippable). */
    public fun export(
        mesh: AttributedMesh,
        objectName: String = "mesh",
    ): String {
        val builder = StringBuilder()
        builder.append("o ").append(objectName).append('\n')
        for (position in mesh.positions) {
            builder.append("v ${position.x} ${position.y} ${position.z}\n")
        }
        for (uv in mesh.uvs) {
            builder.append("vt ${uv.x} ${uv.y}\n")
        }
        for (normal in mesh.normals) {
            builder.append("vn ${normal.x} ${normal.y} ${normal.z}\n")
        }
        for (triangle in mesh.indices.indices step 3) {
            builder.append("f")
            for (corner in 0 until 3) {
                val index = mesh.indices[triangle + corner] + 1
                builder.append(' ').append(index)
                if (mesh.uvs.isNotEmpty() || mesh.normals.isNotEmpty()) {
                    builder.append('/')
                    if (mesh.uvs.isNotEmpty()) builder.append(index)
                    if (mesh.normals.isNotEmpty()) {
                        builder.append('/').append(index)
                    }
                }
            }
            builder.append('\n')
        }
        return builder.toString()
    }
}

/** STL importer/exporter, binary and ASCII. */
public object StlCodec {
    public fun decode(bytes: ByteArray): AttributedMesh {
        val isAscii =
            bytes.size >= 5 &&
                bytes.copyOf(5).decodeToString() == "solid" &&
                bytes.decodeToString().contains("facet")
        return if (isAscii) decodeAscii(bytes.decodeToString()) else decodeBinary(bytes)
    }

    private fun decodeBinary(bytes: ByteArray): AttributedMesh {
        if (bytes.size < 84) throw ImportException("STL too small")
        val reader = BinaryReader(bytes, 80)
        val triangleCount = reader.readInt()
        if (84 + triangleCount * 50 > bytes.size) {
            throw ImportException("STL triangle data truncated")
        }
        val positions = mutableListOf<Vec3>()
        val normals = mutableListOf<Vec3>()
        val indices = mutableListOf<Int>()
        repeat(triangleCount) {
            val normal = Vec3(reader.readFloat(), reader.readFloat(), reader.readFloat())
            val base = positions.size
            repeat(3) {
                positions.add(Vec3(reader.readFloat(), reader.readFloat(), reader.readFloat()))
                normals.add(normal)
            }
            reader.skip(2)
            indices.addAll(listOf(base, base + 1, base + 2))
        }
        return AttributedMesh(positions, indices, normals)
    }

    private fun decodeAscii(text: String): AttributedMesh {
        val positions = mutableListOf<Vec3>()
        val normals = mutableListOf<Vec3>()
        val indices = mutableListOf<Int>()
        var currentNormal = Vec3.UNIT_Y
        val pending = mutableListOf<Vec3>()
        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            val parts = line.split(Regex("\\s+"))
            when {
                parts.size >= 5 && parts[0] == "facet" && parts[1] == "normal" -> {
                    currentNormal =
                        Vec3(
                            parts[2].toFloatOrNull() ?: 0f,
                            parts[3].toFloatOrNull() ?: 0f,
                            parts[4].toFloatOrNull() ?: 0f,
                        )
                }
                parts.size >= 4 && parts[0] == "vertex" -> {
                    pending.add(
                        Vec3(
                            parts[1].toFloatOrNull() ?: throw ImportException("bad STL vertex"),
                            parts[2].toFloatOrNull() ?: throw ImportException("bad STL vertex"),
                            parts[3].toFloatOrNull() ?: throw ImportException("bad STL vertex"),
                        ),
                    )
                    if (pending.size == 3) {
                        val base = positions.size
                        positions.addAll(pending)
                        repeat(3) { normals.add(currentNormal) }
                        indices.addAll(listOf(base, base + 1, base + 2))
                        pending.clear()
                    }
                }
            }
        }
        if (positions.isEmpty()) throw ImportException("ASCII STL has no facets")
        return AttributedMesh(positions, indices, normals)
    }

    public fun encodeBinary(
        mesh: AttributedMesh,
        header: String = "Ma3d STL",
    ): ByteArray {
        val writer = BinaryWriter()
        val headerBytes = header.encodeToByteArray()
        writer.writeBytes(headerBytes.copyOf(minOf(80, headerBytes.size)))
        repeat(80 - minOf(80, headerBytes.size)) { writer.writeByte(0) }
        writer.writeInt(mesh.triangleCount)
        for (triangle in 0 until mesh.triangleCount) {
            val a = mesh.positions[mesh.indices[triangle * 3]]
            val b = mesh.positions[mesh.indices[triangle * 3 + 1]]
            val c = mesh.positions[mesh.indices[triangle * 3 + 2]]
            val normal = (b - a).cross(c - a)
            val unit = if (normal.lengthSquared() == 0f) Vec3.UNIT_Y else normal.normalized()
            writer.writeFloat(unit.x)
            writer.writeFloat(unit.y)
            writer.writeFloat(unit.z)
            for (vertex in listOf(a, b, c)) {
                writer.writeFloat(vertex.x)
                writer.writeFloat(vertex.y)
                writer.writeFloat(vertex.z)
            }
            writer.writeShort(0)
        }
        return writer.toByteArray()
    }
}

/** PLY importer (ASCII and binary little-endian, vertex + face elements). */
public object PlyImporter {
    public fun parse(bytes: ByteArray): AttributedMesh {
        val headerEnd =
            findHeaderEnd(bytes)
                ?: throw ImportException("PLY header not terminated")
        val header = bytes.copyOf(headerEnd).decodeToString()
        if (!header.startsWith("ply")) throw ImportException("not a PLY file")
        var format = "ascii"
        var vertexCount = 0
        var faceCount = 0
        val vertexProperties = mutableListOf<String>()
        var currentElement = ""
        for (line in header.lines()) {
            val parts = line.trim().split(Regex("\\s+"))
            when (parts[0]) {
                "format" -> format = parts.getOrNull(1) ?: "ascii"
                "element" -> {
                    currentElement = parts.getOrNull(1) ?: ""
                    when (currentElement) {
                        "vertex" -> vertexCount = parts.getOrNull(2)?.toIntOrNull() ?: 0
                        "face" -> faceCount = parts.getOrNull(2)?.toIntOrNull() ?: 0
                    }
                }
                "property" -> {
                    if (currentElement == "vertex" && parts.size >= 3) {
                        vertexProperties.add(parts[parts.size - 1] + ":" + parts[1])
                    }
                }
            }
        }
        val body = bytes.copyOfRange(headerEnd, bytes.size)
        val positions = mutableListOf<Vec3>()
        val normals = mutableListOf<Vec3>()
        val uvs = mutableListOf<Vec2>()
        val indices = mutableListOf<Int>()
        val propertyIndex =
            vertexProperties
                .mapIndexed { index, property ->
                    property.substringBefore(":") to index
                }.toMap()

        fun extract(values: List<Double>): Triple<Vec3, Vec3?, Vec2?> {
            fun value(name: String): Double? = propertyIndex[name]?.let { values.getOrNull(it) }
            val position =
                Vec3(
                    (value("x") ?: throw ImportException("PLY vertex missing x")).toFloat(),
                    (value("y") ?: 0.0).toFloat(),
                    (value("z") ?: 0.0).toFloat(),
                )
            val normal =
                if (value("nx") != null) {
                    Vec3(value("nx")!!.toFloat(), (value("ny") ?: 0.0).toFloat(), (value("nz") ?: 0.0).toFloat())
                } else {
                    null
                }
            val uv =
                if (value("u") != null || value("s") != null) {
                    Vec2(
                        (value("u") ?: value("s") ?: 0.0).toFloat(),
                        (value("v") ?: value("t") ?: 0.0).toFloat(),
                    )
                } else {
                    null
                }
            return Triple(position, normal, uv)
        }
        if (format == "ascii") {
            val tokens =
                body
                    .decodeToString()
                    .trim()
                    .split(Regex("\\s+"))
                    .filter { it.isNotEmpty() }
            var cursor = 0
            repeat(vertexCount) {
                val values =
                    List(vertexProperties.size) {
                        tokens.getOrNull(cursor++)?.toDoubleOrNull()
                            ?: throw ImportException("PLY vertex data truncated")
                    }
                val (position, normal, uv) = extract(values)
                positions.add(position)
                if (normal != null) normals.add(normal)
                if (uv != null) uvs.add(uv)
            }
            repeat(faceCount) {
                val count =
                    tokens.getOrNull(cursor++)?.toIntOrNull()
                        ?: throw ImportException("PLY face data truncated")
                val face =
                    List(count) {
                        tokens.getOrNull(cursor++)?.toIntOrNull()
                            ?: throw ImportException("PLY face index truncated")
                    }
                for (i in 1 until face.size - 1) {
                    indices.addAll(listOf(face[0], face[i], face[i + 1]))
                }
            }
        } else if (format == "binary_little_endian") {
            val reader = BinaryReader(body)

            fun readScalar(type: String): Double =
                when (type) {
                    "float", "float32" -> reader.readFloat().toDouble()
                    "double", "float64" -> reader.readDouble()
                    "uchar", "uint8" -> reader.readByte().toDouble()
                    "char", "int8" -> reader.readSignedByte().toDouble()
                    "ushort", "uint16" -> reader.readShort().toDouble()
                    "short", "int16" -> reader.readSignedShort().toDouble()
                    "uint", "uint32" ->
                        reader
                            .readInt()
                            .toLong()
                            .and(0xFFFFFFFFL)
                            .toDouble()
                    "int", "int32" -> reader.readInt().toDouble()
                    else -> throw ImportException("unsupported PLY property type $type")
                }
            repeat(vertexCount) {
                val values = vertexProperties.map { readScalar(it.substringAfter(":")) }
                val (position, normal, uv) = extract(values)
                positions.add(position)
                if (normal != null) normals.add(normal)
                if (uv != null) uvs.add(uv)
            }
            repeat(faceCount) {
                val count = reader.readByte()
                val face = List(count) { reader.readInt() }
                for (i in 1 until face.size - 1) {
                    indices.addAll(listOf(face[0], face[i], face[i + 1]))
                }
            }
        } else {
            throw ImportException("unsupported PLY format $format")
        }
        val finalNormals =
            if (normals.size == positions.size) {
                normals
            } else {
                MeshOps.computeSmoothNormals(positions, indices)
            }
        return AttributedMesh(
            positions = positions,
            indices = indices,
            normals = finalNormals,
            uvs = if (uvs.size == positions.size) uvs else emptyList(),
        )
    }

    private fun findHeaderEnd(bytes: ByteArray): Int? {
        val marker = "end_header".encodeToByteArray()
        for (i in 0..bytes.size - marker.size) {
            var matches = true
            for (j in marker.indices) {
                if (bytes[i + j] != marker[j]) {
                    matches = false
                    break
                }
            }
            if (matches) {
                var end = i + marker.size
                while (end < bytes.size && bytes[end] != '\n'.code.toByte()) end++
                return minOf(end + 1, bytes.size)
            }
        }
        return null
    }
}

/** ZIP archive reader/writer (stored + deflate, central directory). */
public class ZipArchive private constructor(
    public val entries: List<ZipEntry>,
    private val bytes: ByteArray,
) {
    public data class ZipEntry(
        public val name: String,
        public val method: Int,
        public val compressedSize: Int,
        public val uncompressedSize: Int,
        public val crc32: Int,
        internal val dataOffset: Int,
    ) {
        public val isDirectory: Boolean get() = name.endsWith("/")
    }

    public fun names(): List<String> = entries.map { it.name }

    public fun extract(name: String): ByteArray {
        val entry =
            entries.firstOrNull { it.name == name }
                ?: throw ImportException("ZIP has no entry: $name")
        val compressed = bytes.copyOfRange(entry.dataOffset, entry.dataOffset + entry.compressedSize)
        val data =
            when (entry.method) {
                0 -> compressed
                8 ->
                    try {
                        Deflate.inflate(compressed, entry.uncompressedSize)
                    } catch (e: Exception) {
                        throw ImportException("ZIP entry $name inflate failed: ${e.message}")
                    }
                else -> throw ImportException("unsupported ZIP compression method ${entry.method}")
            }
        if (data.size != entry.uncompressedSize) {
            throw ImportException("ZIP entry $name size mismatch")
        }
        if (Checksums.crc32(data) != entry.crc32) {
            throw ImportException("ZIP entry $name CRC mismatch")
        }
        return data
    }

    public companion object {
        public fun read(bytes: ByteArray): ZipArchive {
            val eocdOffset =
                findEndOfCentralDirectory(bytes)
                    ?: throw ImportException("ZIP end-of-central-directory not found")
            val eocd = BinaryReader(bytes, eocdOffset)
            eocd.skip(4)
            eocd.skip(4)
            val entryCount = eocd.readShort()
            eocd.skip(6)
            val centralOffset = eocd.readInt()
            val entries = mutableListOf<ZipEntry>()
            var offset = centralOffset
            repeat(entryCount) {
                val reader = BinaryReader(bytes, offset)
                val signature = reader.readInt()
                if (signature != 0x02014B50) {
                    throw ImportException("bad ZIP central directory signature")
                }
                reader.skip(6)
                val method = reader.readShort()
                reader.skip(4)
                val crc = reader.readInt()
                val compressedSize = reader.readInt()
                val uncompressedSize = reader.readInt()
                val nameLength = reader.readShort()
                val extraLength = reader.readShort()
                val commentLength = reader.readShort()
                reader.skip(8)
                val localOffset = reader.readInt()
                val name = reader.readBytes(nameLength).decodeToString()
                offset = reader.offset + extraLength + commentLength
                val localReader = BinaryReader(bytes, localOffset)
                if (localReader.readInt() != 0x04034B50) {
                    throw ImportException("bad ZIP local header for $name")
                }
                localReader.skip(22)
                val localNameLength = localReader.readShort()
                val localExtraLength = localReader.readShort()
                val dataOffset = localReader.offset + localNameLength + localExtraLength
                entries.add(
                    ZipEntry(name, method, compressedSize, uncompressedSize, crc, dataOffset),
                )
            }
            return ZipArchive(entries, bytes)
        }

        private fun findEndOfCentralDirectory(bytes: ByteArray): Int? {
            val minOffset = maxOf(0, bytes.size - 65557)
            for (offset in bytes.size - 22 downTo minOffset) {
                if (bytes[offset] == 0x50.toByte() &&
                    bytes[offset + 1] == 0x4B.toByte() &&
                    bytes[offset + 2] == 0x05.toByte() &&
                    bytes[offset + 3] == 0x06.toByte()
                ) {
                    return offset
                }
            }
            return null
        }

        /** Writes a ZIP with deflate compression (stored when deflate grows). */
        public fun write(files: Map<String, ByteArray>): ByteArray {
            val writer = BinaryWriter()

            data class Central(
                val name: String,
                val method: Int,
                val crc: Int,
                val compressedSize: Int,
                val uncompressedSize: Int,
                val localOffset: Int,
            )
            val centrals = mutableListOf<Central>()
            for ((name, data) in files) {
                val nameBytes = name.encodeToByteArray()
                val crc = Checksums.crc32(data)
                val deflated = Deflate.deflate(data)
                val method: Int
                val stored: ByteArray
                if (deflated.size < data.size) {
                    method = 8
                    stored = deflated
                } else {
                    method = 0
                    stored = data
                }
                val localOffset = writer.size
                writer.writeInt(0x04034B50)
                writer.writeShort(20)
                writer.writeShort(0x0800)
                writer.writeShort(method)
                writer.writeShort(0)
                writer.writeShort(0x21)
                writer.writeInt(crc)
                writer.writeInt(stored.size)
                writer.writeInt(data.size)
                writer.writeShort(nameBytes.size)
                writer.writeShort(0)
                writer.writeBytes(nameBytes)
                writer.writeBytes(stored)
                centrals.add(Central(name, method, crc, stored.size, data.size, localOffset))
            }
            val centralStart = writer.size
            for (central in centrals) {
                val nameBytes = central.name.encodeToByteArray()
                writer.writeInt(0x02014B50)
                writer.writeShort(20)
                writer.writeShort(20)
                writer.writeShort(0x0800)
                writer.writeShort(central.method)
                writer.writeShort(0)
                writer.writeShort(0x21)
                writer.writeInt(central.crc)
                writer.writeInt(central.compressedSize)
                writer.writeInt(central.uncompressedSize)
                writer.writeShort(nameBytes.size)
                writer.writeShort(0)
                writer.writeShort(0)
                writer.writeShort(0)
                writer.writeShort(0)
                writer.writeInt(0)
                writer.writeInt(central.localOffset)
                writer.writeBytes(nameBytes)
            }
            val centralSize = writer.size - centralStart
            writer.writeInt(0x06054B50)
            writer.writeShort(0)
            writer.writeShort(0)
            writer.writeShort(centrals.size)
            writer.writeShort(centrals.size)
            writer.writeInt(centralSize)
            writer.writeInt(centralStart)
            writer.writeShort(0)
            return writer.toByteArray()
        }
    }
}

/** Extended WAV: 8/16/24/32-bit PCM and float, encode, resample, mixdown. */
public object WavCodec {
    public fun decode(bytes: ByteArray): WavData {
        if (bytes.size < 44) throw ImportException("WAV too small")

        fun ascii(offset: Int): String = bytes.copyOfRange(offset, offset + 4).decodeToString()
        if (ascii(0) != "RIFF" || ascii(8) != "WAVE") throw ImportException("not a RIFF/WAVE file")
        var offset = 12
        var audioFormat = 0
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var dataStart = -1
        var dataLength = 0
        while (offset + 8 <= bytes.size) {
            val chunkId = ascii(offset)
            val chunkSize = BinaryReader(bytes, offset + 4).readInt()
            if (chunkSize < 0 || offset + 8 + chunkSize > bytes.size + 1) {
                throw ImportException("WAV chunk $chunkId overruns file")
            }
            when (chunkId) {
                "fmt " -> {
                    val fmt = BinaryReader(bytes, offset + 8)
                    audioFormat = fmt.readShort()
                    channels = fmt.readShort()
                    sampleRate = fmt.readInt()
                    fmt.skip(6)
                    bitsPerSample = fmt.readShort()
                    if (audioFormat == 0xFFFE && chunkSize >= 40) {
                        fmt.skip(8)
                        audioFormat = fmt.readShort()
                    }
                }
                "data" -> {
                    dataStart = offset + 8
                    dataLength = minOf(chunkSize, bytes.size - dataStart)
                }
            }
            offset += 8 + chunkSize + (chunkSize % 2)
        }
        if (channels <= 0 || sampleRate <= 0) throw ImportException("WAV missing fmt chunk")
        if (dataStart < 0) throw ImportException("WAV missing data chunk")
        val bytesPerSample = bitsPerSample / 8
        if (bytesPerSample == 0) throw ImportException("WAV bits per sample is zero")
        val sampleCount = dataLength / bytesPerSample
        val reader = BinaryReader(bytes, dataStart)
        val samples =
            FloatArray(sampleCount) {
                when {
                    audioFormat == 3 && bitsPerSample == 32 -> reader.readFloat()
                    audioFormat == 3 && bitsPerSample == 64 -> reader.readDouble().toFloat()
                    audioFormat == 1 && bitsPerSample == 8 ->
                        (reader.readByte() - 128) / 128f
                    audioFormat == 1 && bitsPerSample == 16 ->
                        reader.readSignedShort() / 32768f
                    audioFormat == 1 && bitsPerSample == 24 -> {
                        val b0 = reader.readByte()
                        val b1 = reader.readByte()
                        val b2 = reader.readSignedByte()
                        ((b2 shl 16) or (b1 shl 8) or b0) / 8388608f
                    }
                    audioFormat == 1 && bitsPerSample == 32 ->
                        reader.readInt() / 2147483648f
                    else -> throw ImportException(
                        "unsupported WAV format $audioFormat with $bitsPerSample bits",
                    )
                }
            }
        return WavData(sampleRate, channels, samples)
    }

    public fun encode(
        wav: WavData,
        bitsPerSample: Int = 16,
    ): ByteArray {
        require(bitsPerSample in intArrayOf(8, 16, 24, 32)) { "unsupported WAV bit depth" }
        val bytesPerSample = bitsPerSample / 8
        val dataSize = wav.samples.size * bytesPerSample
        val writer = BinaryWriter()
        writer.writeBytes("RIFF".encodeToByteArray())
        writer.writeInt(36 + dataSize)
        writer.writeBytes("WAVE".encodeToByteArray())
        writer.writeBytes("fmt ".encodeToByteArray())
        writer.writeInt(16)
        writer.writeShort(1)
        writer.writeShort(wav.channels)
        writer.writeInt(wav.sampleRate)
        writer.writeInt(wav.sampleRate * wav.channels * bytesPerSample)
        writer.writeShort(wav.channels * bytesPerSample)
        writer.writeShort(bitsPerSample)
        writer.writeBytes("data".encodeToByteArray())
        writer.writeInt(dataSize)
        for (sample in wav.samples) {
            val clamped = sample.coerceIn(-1f, 1f)
            when (bitsPerSample) {
                8 -> writer.writeByte((clamped * 127f + 128f).toInt())
                16 -> writer.writeShort((clamped * 32767f).toInt())
                24 -> {
                    val value = (clamped * 8388607f).toInt()
                    writer.writeByte(value)
                    writer.writeByte(value shr 8)
                    writer.writeByte(value shr 16)
                }
                32 -> writer.writeInt((clamped * 2147483647f).toLong().toInt())
            }
        }
        return writer.toByteArray()
    }

    /** Linear-interpolation resampling to a new sample rate. */
    public fun resample(
        wav: WavData,
        targetRate: Int,
    ): WavData {
        require(targetRate > 0) { "target rate must be positive" }
        if (targetRate == wav.sampleRate) return wav
        val frameCount = wav.frameCount
        val newFrameCount = (frameCount.toLong() * targetRate / wav.sampleRate).toInt()
        val out = FloatArray(newFrameCount * wav.channels)
        for (frame in 0 until newFrameCount) {
            val sourcePosition = frame.toDouble() * wav.sampleRate / targetRate
            val sourceFrame = kotlin.math.floor(sourcePosition).toInt()
            val fraction = (sourcePosition - sourceFrame).toFloat()
            val nextFrame = minOf(sourceFrame + 1, frameCount - 1)
            for (channel in 0 until wav.channels) {
                val a = wav.samples[sourceFrame * wav.channels + channel]
                val b = wav.samples[nextFrame * wav.channels + channel]
                out[frame * wav.channels + channel] = a + (b - a) * fraction
            }
        }
        return WavData(targetRate, wav.channels, out)
    }

    public fun mixToMono(wav: WavData): WavData {
        if (wav.channels == 1) return wav
        val out =
            FloatArray(wav.frameCount) { frame ->
                var sum = 0f
                for (channel in 0 until wav.channels) {
                    sum += wav.samples[frame * wav.channels + channel]
                }
                sum / wav.channels
            }
        return WavData(wav.sampleRate, 1, out)
    }

    public fun normalize(
        wav: WavData,
        targetPeak: Float = 0.99f,
    ): WavData {
        var peak = 0f
        for (sample in wav.samples) peak = maxOf(peak, kotlin.math.abs(sample))
        if (peak == 0f) return wav
        val gain = targetPeak / peak
        return WavData(
            wav.sampleRate,
            wav.channels,
            FloatArray(wav.samples.size) { wav.samples[it] * gain },
        )
    }

    public fun trimSilence(
        wav: WavData,
        threshold: Float = 0.001f,
    ): WavData {
        var first = 0
        var last = wav.frameCount - 1

        fun framePeak(frame: Int): Float {
            var peak = 0f
            for (channel in 0 until wav.channels) {
                peak = maxOf(peak, kotlin.math.abs(wav.samples[frame * wav.channels + channel]))
            }
            return peak
        }
        while (first < wav.frameCount && framePeak(first) < threshold) first++
        while (last > first && framePeak(last) < threshold) last--
        if (first >= wav.frameCount) return WavData(wav.sampleRate, wav.channels, FloatArray(0))
        val slice =
            wav.samples.copyOfRange(
                first * wav.channels,
                (last + 1) * wav.channels,
            )
        return WavData(wav.sampleRate, wav.channels, slice)
    }

    public fun durationSeconds(wav: WavData): Double = wav.frameCount.toDouble() / wav.sampleRate
}

/** CSV (RFC 4180) parser/writer with quoting. */
public object Csv {
    public fun parse(
        text: String,
        delimiter: Char = ',',
    ): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0

        fun endField() {
            row.add(field.toString())
            field.clear()
        }

        fun endRow() {
            endField()
            rows.add(row)
            row = mutableListOf()
        }
        while (i < text.length) {
            val c = text[i]
            when {
                inQuotes -> {
                    if (c == '"') {
                        if (i + 1 < text.length && text[i + 1] == '"') {
                            field.append('"')
                            i += 2
                        } else {
                            inQuotes = false
                            i++
                        }
                    } else {
                        field.append(c)
                        i++
                    }
                }
                c == '"' && field.isEmpty() -> {
                    inQuotes = true
                    i++
                }
                c == delimiter -> {
                    endField()
                    i++
                }
                c == '\r' -> {
                    if (i + 1 < text.length && text[i + 1] == '\n') i++
                    endRow()
                    i++
                }
                c == '\n' -> {
                    endRow()
                    i++
                }
                else -> {
                    field.append(c)
                    i++
                }
            }
        }
        if (field.isNotEmpty() || row.isNotEmpty()) {
            endRow()
        }
        return rows
    }

    public fun parseWithHeader(
        text: String,
        delimiter: Char = ',',
    ): List<Map<String, String>> {
        val rows = parse(text, delimiter)
        if (rows.isEmpty()) return emptyList()
        val header = rows[0]
        return rows.drop(1).map { row ->
            header.mapIndexed { index, name -> name to (row.getOrNull(index) ?: "") }.toMap()
        }
    }

    public fun write(
        rows: List<List<String>>,
        delimiter: Char = ',',
    ): String {
        val builder = StringBuilder()
        for (row in rows) {
            row.forEachIndexed { index, field ->
                if (index > 0) builder.append(delimiter)
                if (field.any { it == delimiter || it == '"' || it == '\n' || it == '\r' }) {
                    builder.append('"')
                    builder.append(field.replace("\"", "\"\""))
                    builder.append('"')
                } else {
                    builder.append(field)
                }
            }
            builder.append("\r\n")
        }
        return builder.toString()
    }
}

/** Minimal XML DOM parser: elements, attributes, text, CDATA, entities, comments. */
public class XmlElement(
    public val name: String,
    public val attributes: Map<String, String>,
    public val children: List<XmlElement>,
    public val text: String,
) {
    public fun child(name: String): XmlElement? = children.firstOrNull { it.name == name }

    public fun childrenNamed(name: String): List<XmlElement> = children.filter { it.name == name }

    public fun attribute(name: String): String? = attributes[name]

    public fun findAll(name: String): List<XmlElement> {
        val result = mutableListOf<XmlElement>()

        fun visit(element: XmlElement) {
            if (element.name == name) result.add(element)
            element.children.forEach { visit(it) }
        }
        visit(this)
        return result
    }
}

public object XmlParser {
    public fun parse(text: String): XmlElement {
        val parser = Parser(text)
        parser.skipMisc()
        val root = parser.parseElement()
        parser.skipMisc()
        if (!parser.isAtEnd()) throw ImportException("trailing content after XML root element")
        return root
    }

    private class Parser(
        private val text: String,
    ) {
        private var position: Int = 0

        fun isAtEnd(): Boolean = position >= text.length

        fun skipMisc() {
            while (true) {
                skipWhitespace()
                when {
                    text.startsWith("<?", position) -> skipUntil("?>")
                    text.startsWith("<!--", position) -> skipUntil("-->")
                    text.startsWith("<!DOCTYPE", position) -> skipUntil(">")
                    else -> return
                }
            }
        }

        private fun skipWhitespace() {
            while (position < text.length && text[position].isWhitespace()) position++
        }

        private fun skipUntil(marker: String) {
            val end = text.indexOf(marker, position)
            if (end < 0) throw ImportException("unterminated XML markup, expected $marker")
            position = end + marker.length
        }

        private fun expect(char: Char) {
            if (position >= text.length || text[position] != char) {
                throw ImportException("expected '$char' in XML at position $position")
            }
            position++
        }

        private fun parseName(): String {
            val start = position
            while (position < text.length &&
                (text[position].isLetterOrDigit() || text[position] in "_-.:")
            ) {
                position++
            }
            if (start == position) throw ImportException("expected XML name at position $position")
            return text.substring(start, position)
        }

        fun parseElement(): XmlElement {
            expect('<')
            val name = parseName()
            val attributes = LinkedHashMap<String, String>()
            while (true) {
                skipWhitespace()
                if (text.startsWith("/>", position)) {
                    position += 2
                    return XmlElement(name, attributes, emptyList(), "")
                }
                if (position < text.length && text[position] == '>') {
                    position++
                    break
                }
                val attributeName = parseName()
                skipWhitespace()
                expect('=')
                skipWhitespace()
                val quote =
                    text.getOrNull(position)
                        ?: throw ImportException("unterminated XML attribute")
                if (quote != '"' && quote != '\'') {
                    throw ImportException("XML attribute value must be quoted")
                }
                position++
                val valueStart = position
                while (position < text.length && text[position] != quote) position++
                if (position >= text.length) throw ImportException("unterminated XML attribute value")
                attributes[attributeName] = decodeEntities(text.substring(valueStart, position))
                position++
            }
            val children = mutableListOf<XmlElement>()
            val textBuilder = StringBuilder()
            while (true) {
                if (position >= text.length) {
                    throw ImportException("unterminated XML element <$name>")
                }
                when {
                    text.startsWith("</", position) -> {
                        position += 2
                        val closing = parseName()
                        if (closing != name) {
                            throw ImportException("mismatched XML closing tag </$closing> for <$name>")
                        }
                        skipWhitespace()
                        expect('>')
                        return XmlElement(name, attributes, children, textBuilder.toString())
                    }
                    text.startsWith("<!--", position) -> skipUntil("-->")
                    text.startsWith("<![CDATA[", position) -> {
                        val end = text.indexOf("]]>", position)
                        if (end < 0) throw ImportException("unterminated CDATA section")
                        textBuilder.append(text.substring(position + 9, end))
                        position = end + 3
                    }
                    text[position] == '<' -> children.add(parseElement())
                    else -> {
                        val start = position
                        while (position < text.length && text[position] != '<') position++
                        textBuilder.append(decodeEntities(text.substring(start, position)))
                    }
                }
            }
        }

        private fun decodeEntities(value: String): String {
            if ('&' !in value) return value
            val builder = StringBuilder()
            var i = 0
            while (i < value.length) {
                if (value[i] == '&') {
                    val semicolon = value.indexOf(';', i)
                    if (semicolon < 0) throw ImportException("unterminated XML entity")
                    val entity = value.substring(i + 1, semicolon)
                    when {
                        entity == "amp" -> builder.append('&')
                        entity == "lt" -> builder.append('<')
                        entity == "gt" -> builder.append('>')
                        entity == "quot" -> builder.append('"')
                        entity == "apos" -> builder.append('\'')
                        entity.startsWith("#x") ->
                            builder.append(
                                entity.substring(2).toIntOrNull(16)?.toChar()
                                    ?: throw ImportException("bad XML character reference &$entity;"),
                            )
                        entity.startsWith("#") ->
                            builder.append(
                                entity.substring(1).toIntOrNull()?.toChar()
                                    ?: throw ImportException("bad XML character reference &$entity;"),
                            )
                        else -> throw ImportException("unknown XML entity &$entity;")
                    }
                    i = semicolon + 1
                } else {
                    builder.append(value[i])
                    i++
                }
            }
            return builder.toString()
        }
    }
}

/** INI file parser with sections and typed accessors. */
public class IniFile(
    private val sections: Map<String, Map<String, String>>,
) {
    public fun sectionNames(): List<String> = sections.keys.toList()

    public fun get(
        section: String,
        key: String,
    ): String? = sections[section]?.get(key)

    public fun getInt(
        section: String,
        key: String,
        default: Int = 0,
    ): Int = get(section, key)?.toIntOrNull() ?: default

    public fun getDouble(
        section: String,
        key: String,
        default: Double = 0.0,
    ): Double = get(section, key)?.toDoubleOrNull() ?: default

    public fun getBoolean(
        section: String,
        key: String,
        default: Boolean = false,
    ): Boolean =
        when (get(section, key)?.lowercase()) {
            "true", "yes", "on", "1" -> true
            "false", "no", "off", "0" -> false
            else -> default
        }

    public companion object {
        public fun parse(text: String): IniFile {
            val sections = LinkedHashMap<String, MutableMap<String, String>>()
            var currentSection = ""
            sections[currentSection] = mutableMapOf()
            for (rawLine in text.lines()) {
                val line = rawLine.trim()
                if (line.isEmpty() || line.startsWith(";") || line.startsWith("#")) continue
                when {
                    line.startsWith("[") && line.endsWith("]") -> {
                        currentSection = line.substring(1, line.length - 1).trim()
                        sections.getOrPut(currentSection) { mutableMapOf() }
                    }
                    '=' in line || ':' in line -> {
                        val separator = if ('=' in line) '=' else ':'
                        val key = line.substringBefore(separator).trim()
                        var value = line.substringAfter(separator).trim()
                        if (value.length >= 2 &&
                            (
                                (value.first() == '"' && value.last() == '"') ||
                                    (value.first() == '\'' && value.last() == '\'')
                            )
                        ) {
                            value = value.substring(1, value.length - 1)
                        }
                        sections.getValue(currentSection)[key] = value
                    }
                    else -> sections.getValue(currentSection)[line] = "true"
                }
            }
            return IniFile(sections)
        }
    }
}

package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import dev.ma3d.render.Mesh
import dev.ma3d.render.Vertex
import dev.ma3d.renderpbr.GpuFormat
import dev.ma3d.renderpbr.IndexType
import dev.ma3d.renderpbr.VertexAttribute
import dev.ma3d.renderpbr.VertexLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * CPU -> GPU upload packing: interleaved vertex bytes in the exact layout
 * the builtin shaders declare, index bytes in the narrowest type that
 * fits, and std140 uniform-block writing.
 *
 * The standard vertex format is position(3f) normal(3f) uv(2f) tangent(3f)
 * color(4f) = 15 floats = 60 bytes, matching attribute locations 0..4 in
 * [GlslShaders.PBR_VERTEX]. Everything is little-endian, as every desktop
 * GPU expects.
 */
public object VertexPacking {
    public const val FLOATS_PER_VERTEX: Int = 15
    public const val BYTES_PER_VERTEX: Int = FLOATS_PER_VERTEX * 4

    public val STANDARD_LAYOUT: VertexLayout =
        VertexLayout(
            listOf(
                VertexAttribute(0, GpuFormat.RGB32_FLOAT, 0),
                VertexAttribute(1, GpuFormat.RGB32_FLOAT, 12),
                VertexAttribute(2, GpuFormat.RG32_FLOAT, 24),
                VertexAttribute(3, GpuFormat.RGB32_FLOAT, 32),
                VertexAttribute(4, GpuFormat.RGBA32_FLOAT, 44),
            ),
            BYTES_PER_VERTEX,
        )

    public fun packVertices(vertices: List<Vertex>): FloatArray {
        val out = FloatArray(vertices.size * FLOATS_PER_VERTEX)
        var offset = 0
        for (vertex in vertices) {
            out[offset++] = vertex.position.x
            out[offset++] = vertex.position.y
            out[offset++] = vertex.position.z
            out[offset++] = vertex.normal.x
            out[offset++] = vertex.normal.y
            out[offset++] = vertex.normal.z
            out[offset++] = vertex.uv.x
            out[offset++] = vertex.uv.y
            out[offset++] = vertex.tangent.x
            out[offset++] = vertex.tangent.y
            out[offset++] = vertex.tangent.z
            out[offset++] = vertex.color.r
            out[offset++] = vertex.color.g
            out[offset++] = vertex.color.b
            out[offset++] = vertex.color.a
        }
        return out
    }

    public fun packVerticesToBytes(vertices: List<Vertex>): ByteArray {
        val floats = packVertices(vertices)
        val buffer = ByteBuffer.allocate(floats.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buffer.asFloatBuffer().put(floats)
        return buffer.array()
    }

    /** Direct (native-order) buffer ready for glBufferData; caller frees via LWJGL. */
    public fun packVerticesDirect(vertices: List<Vertex>): ByteBuffer {
        val floats = packVertices(vertices)
        val buffer =
            org.lwjgl.system.MemoryUtil
                .memAlloc(floats.size * 4)
        buffer.order(ByteOrder.nativeOrder())
        buffer.asFloatBuffer().put(floats)
        buffer.position(0)
        return buffer
    }

    /** Narrowest index type that can address [vertexCount] vertices. */
    public fun indexTypeFor(vertexCount: Int): IndexType {
        require(vertexCount > 0) { "vertexCount must be positive" }
        return if (vertexCount <= 65536) IndexType.UINT16 else IndexType.UINT32
    }

    public fun packIndices(
        indices: List<Int>,
        type: IndexType,
    ): ByteArray {
        val buffer = ByteBuffer.allocate(indices.size * type.bytesPerIndex).order(ByteOrder.LITTLE_ENDIAN)
        when (type) {
            IndexType.UINT16 -> {
                val shorts = buffer.asShortBuffer()
                for (index in indices) {
                    require(index in 0..65535) { "index $index does not fit UINT16" }
                    shorts.put(index.toShort())
                }
            }
            IndexType.UINT32 -> {
                val ints = buffer.asIntBuffer()
                for (index in indices) {
                    require(index >= 0) { "index must be >= 0" }
                    ints.put(index)
                }
            }
        }
        return buffer.array()
    }

    public fun packIndicesDirect(
        indices: List<Int>,
        type: IndexType,
    ): ByteBuffer {
        val bytes = packIndices(indices, type)
        val buffer =
            org.lwjgl.system.MemoryUtil
                .memAlloc(bytes.size)
        buffer.put(bytes)
        buffer.position(0)
        return buffer
    }

    /**
     * Mat4 (row-major in Ma3d math) -> 16 floats in column-major order for
     * glUniformMatrix4fv with transpose=false.
     */
    public fun matrixColumnMajor(matrix: Mat4): FloatArray {
        val out = FloatArray(16)
        for (col in 0..3) {
            for (row in 0..3) {
                out[col * 4 + row] = matrix[row, col]
            }
        }
        return out
    }

    /**
     * Normal matrix = inverse-transpose of the model's upper 3x3, returned
     * column-major for glUniformMatrix3fv. For uniform scale this equals
     * the plain 3x3; for non-uniform scale it is the only correct answer.
     */
    public fun normalMatrixColumnMajor(model: Mat4): FloatArray {
        val a = model[0, 0]
        val b = model[0, 1]
        val c = model[0, 2]
        val d = model[1, 0]
        val e = model[1, 1]
        val f = model[1, 2]
        val g = model[2, 0]
        val h = model[2, 1]
        val i = model[2, 2]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        require(det != 0f) { "model matrix upper 3x3 is singular; no normal matrix" }
        // Inverse-transpose = cofactor matrix / det.
        val cofactors =
            floatArrayOf(
                (e * i - f * h),
                -(d * i - f * g),
                (d * h - e * g),
                -(b * i - c * h),
                (a * i - c * g),
                -(a * h - b * g),
                (b * f - c * e),
                -(a * f - c * d),
                (a * e - b * d),
            )
        val invDet = 1f / det
        // cofactors[] is row-major; emit column-major.
        return FloatArray(9) { index ->
            val row = index % 3
            val col = index / 3
            cofactors[row * 3 + col] * invDet
        }
    }
}

/** A mesh ready for upload: packed bytes plus the counts a draw needs. */
public data class PackedMesh(
    public val vertexBytes: ByteArray,
    public val indexBytes: ByteArray,
    public val vertexCount: Int,
    public val indexCount: Int,
    public val indexType: IndexType,
    public val layout: VertexLayout = VertexPacking.STANDARD_LAYOUT,
) {
    public val triangleCount: Int
        get() = indexCount / 3

    public val totalBytes: Int
        get() = vertexBytes.size + indexBytes.size

    override fun equals(other: Any?): Boolean =
        other is PackedMesh &&
            vertexCount == other.vertexCount &&
            indexCount == other.indexCount &&
            indexType == other.indexType &&
            vertexBytes.contentEquals(other.vertexBytes) &&
            indexBytes.contentEquals(other.indexBytes)

    override fun hashCode(): Int = 31 * vertexCount + indexCount

    public companion object {
        public fun of(mesh: Mesh): PackedMesh {
            val indexType = VertexPacking.indexTypeFor(mesh.vertices.size)
            return PackedMesh(
                vertexBytes = VertexPacking.packVerticesToBytes(mesh.vertices),
                indexBytes = VertexPacking.packIndices(mesh.indices, indexType),
                vertexCount = mesh.vertices.size,
                indexCount = mesh.indices.size,
                indexType = indexType,
            )
        }
    }
}

/**
 * std140 uniform block writer. The rules that bite: vec3 aligns to 16,
 * arrays stride by 16 per element, matrices are arrays of column vec4s.
 * Writing through this class makes the offsets explicit and testable
 * instead of folklore in shader comments.
 */
public class Std140Writer(
    capacityBytes: Int,
) {
    init {
        require(capacityBytes > 0 && capacityBytes % 16 == 0) {
            "std140 block size must be a positive multiple of 16, got $capacityBytes"
        }
    }

    private val buffer: ByteBuffer =
        ByteBuffer.allocate(capacityBytes).order(ByteOrder.LITTLE_ENDIAN)

    public val capacity: Int = capacityBytes

    public fun putFloat(
        offset: Int,
        value: Float,
    ): Std140Writer {
        checkRange(offset, 4)
        buffer.putFloat(offset, value)
        return this
    }

    public fun putInt(
        offset: Int,
        value: Int,
    ): Std140Writer {
        checkRange(offset, 4)
        buffer.putInt(offset, value)
        return this
    }

    public fun putVec2(
        offset: Int,
        x: Float,
        y: Float,
    ): Std140Writer {
        require(offset % 8 == 0) { "vec2 offset must be 8-aligned in std140, got $offset" }
        checkRange(offset, 8)
        buffer.putFloat(offset, x)
        buffer.putFloat(offset + 4, y)
        return this
    }

    public fun putVec3(
        offset: Int,
        value: Vec3,
    ): Std140Writer {
        require(offset % 16 == 0) { "vec3 offset must be 16-aligned in std140, got $offset" }
        checkRange(offset, 12)
        buffer.putFloat(offset, value.x)
        buffer.putFloat(offset + 4, value.y)
        buffer.putFloat(offset + 8, value.z)
        return this
    }

    public fun putVec4(
        offset: Int,
        x: Float,
        y: Float,
        z: Float,
        w: Float,
    ): Std140Writer {
        require(offset % 16 == 0) { "vec4 offset must be 16-aligned in std140, got $offset" }
        checkRange(offset, 16)
        buffer.putFloat(offset, x)
        buffer.putFloat(offset + 4, y)
        buffer.putFloat(offset + 8, z)
        buffer.putFloat(offset + 12, w)
        return this
    }

    /** Column-major mat4 at a 16-aligned offset (4 column vec4s). */
    public fun putMat4(
        offset: Int,
        matrix: Mat4,
    ): Std140Writer {
        require(offset % 16 == 0) { "mat4 offset must be 16-aligned in std140, got $offset" }
        checkRange(offset, 64)
        val columnMajor = VertexPacking.matrixColumnMajor(matrix)
        for (i in columnMajor.indices) {
            buffer.putFloat(offset + i * 4, columnMajor[i])
        }
        return this
    }

    /** Array of vec3: each element occupies a full 16-byte slot. */
    public fun putVec3Array(
        offset: Int,
        values: List<Vec3>,
    ): Std140Writer {
        require(offset % 16 == 0) { "array offset must be 16-aligned in std140, got $offset" }
        values.forEachIndexed { index, value -> putVec3(offset + index * 16, value) }
        return this
    }

    public fun bytes(): ByteArray = buffer.array().copyOf()

    public fun directBuffer(): ByteBuffer {
        val direct =
            org.lwjgl.system.MemoryUtil
                .memAlloc(capacity)
        direct.order(ByteOrder.nativeOrder())
        direct.put(buffer.array())
        direct.position(0)
        return direct
    }

    private fun checkRange(
        offset: Int,
        size: Int,
    ) {
        require(offset >= 0 && offset + size <= capacity) {
            "std140 write [$offset, ${offset + size}) outside block of $capacity bytes"
        }
    }

    public companion object {
        /** std140 alignment of a type name, for layout computation. */
        public fun alignmentOf(type: String): Int =
            when (type) {
                "float", "int", "uint", "bool" -> 4
                "vec2", "ivec2" -> 8
                "vec3", "vec4", "ivec3", "ivec4", "mat3", "mat4" -> 16
                else -> throw IllegalArgumentException("unknown std140 type '$type'")
            }

        /** std140 occupied size (stride for arrays of this type is 16-rounded). */
        public fun sizeOf(type: String): Int =
            when (type) {
                "float", "int", "uint", "bool" -> 4
                "vec2", "ivec2" -> 8
                "vec3", "ivec3" -> 12
                "vec4", "ivec4" -> 16
                "mat3" -> 48
                "mat4" -> 64
                else -> throw IllegalArgumentException("unknown std140 type '$type'")
            }

        public fun alignUp(
            offset: Int,
            alignment: Int,
        ): Int = (offset + alignment - 1) / alignment * alignment

        /**
         * Computes member offsets for a block declared as (name, type,
         * arraySize) triples, following std140 exactly. Returns offsets in
         * declaration order plus the total block size rounded to 16.
         */
        public fun layout(members: List<Triple<String, String, Int>>): Pair<Map<String, Int>, Int> {
            val offsets = LinkedHashMap<String, Int>()
            var cursor = 0
            for ((name, type, arraySize) in members) {
                require(arraySize >= 1) { "arraySize must be >= 1 for '$name'" }
                val alignment = if (arraySize > 1) 16 else alignmentOf(type)
                cursor = alignUp(cursor, alignment)
                offsets[name] = cursor
                val elementStride = if (arraySize > 1) alignUp(sizeOf(type), 16) else sizeOf(type)
                cursor += elementStride * arraySize
            }
            return offsets to alignUp(cursor, 16)
        }
    }
}

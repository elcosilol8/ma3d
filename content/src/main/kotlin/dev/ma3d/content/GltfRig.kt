package dev.ma3d.content

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Deep glTF 2.0 rig evaluation: accessor decoding (interleaved, normalized,
 * sparse, data-URI and GLB buffers), node hierarchy, skins with inverse bind
 * matrices, morph targets and animation sampling (STEP / LINEAR /
 * CUBICSPLINE) evaluated on the CPU. This is the cooked-side reference the
 * runtime skinning path is verified against: a cooked `.ma3dmesh` plus a
 * cooked clip must reproduce these transforms bit-for-bit within float error.
 *
 * Matrices are column-major ([Mat4f]), matching glTF's own layout, so an
 * inverse bind matrix read from an accessor needs no transposition.
 */
public class Mat4f(
    public val elements: FloatArray,
) {
    init {
        require(elements.size == 16) { "Mat4f needs 16 elements, got ${elements.size}" }
    }

    public operator fun get(
        row: Int,
        col: Int,
    ): Float = elements[col * 4 + row]

    public operator fun times(other: Mat4f): Mat4f {
        val out = FloatArray(16)
        for (col in 0 until 4) {
            for (row in 0 until 4) {
                var sum = 0f
                for (k in 0 until 4) {
                    sum += this[row, k] * other[k, col]
                }
                out[col * 4 + row] = sum
            }
        }
        return Mat4f(out)
    }

    public fun transformPoint(point: Vec3): Vec3 {
        val x = this[0, 0] * point.x + this[0, 1] * point.y + this[0, 2] * point.z + this[0, 3]
        val y = this[1, 0] * point.x + this[1, 1] * point.y + this[1, 2] * point.z + this[1, 3]
        val z = this[2, 0] * point.x + this[2, 1] * point.y + this[2, 2] * point.z + this[2, 3]
        val w = this[3, 0] * point.x + this[3, 1] * point.y + this[3, 2] * point.z + this[3, 3]
        return if (w != 0f && w != 1f) Vec3(x / w, y / w, z / w) else Vec3(x, y, z)
    }

    public fun transformDirection(direction: Vec3): Vec3 =
        Vec3(
            this[0, 0] * direction.x + this[0, 1] * direction.y + this[0, 2] * direction.z,
            this[1, 0] * direction.x + this[1, 1] * direction.y + this[1, 2] * direction.z,
            this[2, 0] * direction.x + this[2, 1] * direction.y + this[2, 2] * direction.z,
        )

    public fun translation(): Vec3 = Vec3(this[0, 3], this[1, 3], this[2, 3])

    public fun transposed(): Mat4f {
        val out = FloatArray(16)
        for (row in 0 until 4) {
            for (col in 0 until 4) {
                out[row * 4 + col] = this[row, col]
            }
        }
        return Mat4f(out)
    }

    public fun determinant(): Float {
        val a = this[0, 0]
        val b = this[0, 1]
        val c = this[0, 2]
        val d = this[0, 3]
        return a * minor(0, 0) - b * minor(0, 1) + c * minor(0, 2) - d * minor(0, 3)
    }

    private fun minor(
        skipRow: Int,
        skipCol: Int,
    ): Float {
        val m = FloatArray(9)
        var index = 0
        for (row in 0 until 4) {
            if (row == skipRow) continue
            for (col in 0 until 4) {
                if (col == skipCol) continue
                m[index++] = this[row, col]
            }
        }
        return m[0] * (m[4] * m[8] - m[5] * m[7]) -
            m[1] * (m[3] * m[8] - m[5] * m[6]) +
            m[2] * (m[3] * m[7] - m[4] * m[6])
    }

    /** General inverse via the adjugate; throws on a singular matrix. */
    public fun inverse(): Mat4f {
        val det = determinant()
        if (abs(det) < 1e-12f) {
            throw ImportException("matrix is singular and cannot be inverted")
        }
        val out = FloatArray(16)
        for (row in 0 until 4) {
            for (col in 0 until 4) {
                val sign = if ((row + col) % 2 == 0) 1f else -1f
                out[col * 4 + row] = sign * minor(col, row) / det
            }
        }
        return Mat4f(out)
    }

    public fun approxEquals(
        other: Mat4f,
        epsilon: Float = 1e-5f,
    ): Boolean {
        for (i in 0 until 16) {
            if (abs(elements[i] - other.elements[i]) > epsilon) return false
        }
        return true
    }

    public companion object {
        public fun identity(): Mat4f =
            Mat4f(
                floatArrayOf(
                    1f,
                    0f,
                    0f,
                    0f,
                    0f,
                    1f,
                    0f,
                    0f,
                    0f,
                    0f,
                    1f,
                    0f,
                    0f,
                    0f,
                    0f,
                    1f,
                ),
            )

        public fun translation(offset: Vec3): Mat4f {
            val out = identity().elements.copyOf()
            out[12] = offset.x
            out[13] = offset.y
            out[14] = offset.z
            return Mat4f(out)
        }

        public fun scaling(scale: Vec3): Mat4f {
            val out = FloatArray(16)
            out[0] = scale.x
            out[5] = scale.y
            out[10] = scale.z
            out[15] = 1f
            return Mat4f(out)
        }

        public fun rotation(rotation: Quat): Mat4f {
            val length = sqrt(rotation.x * rotation.x + rotation.y * rotation.y + rotation.z * rotation.z + rotation.w * rotation.w)
            val x = if (length > 0f) rotation.x / length else 0f
            val y = if (length > 0f) rotation.y / length else 0f
            val z = if (length > 0f) rotation.z / length else 0f
            val w = if (length > 0f) rotation.w / length else 1f
            val xx = x * x
            val yy = y * y
            val zz = z * z
            val xy = x * y
            val xz = x * z
            val yz = y * z
            val wx = w * x
            val wy = w * y
            val wz = w * z
            return Mat4f(
                floatArrayOf(
                    1f - 2f * (yy + zz),
                    2f * (xy + wz),
                    2f * (xz - wy),
                    0f,
                    2f * (xy - wz),
                    1f - 2f * (xx + zz),
                    2f * (yz + wx),
                    0f,
                    2f * (xz + wy),
                    2f * (yz - wx),
                    1f - 2f * (xx + yy),
                    0f,
                    0f,
                    0f,
                    0f,
                    1f,
                ),
            )
        }

        public fun fromTrs(
            translation: Vec3,
            rotation: Quat,
            scale: Vec3,
        ): Mat4f = translation(translation) * rotation(rotation) * scaling(scale)
    }
}

public enum class GltfComponentType(
    public val code: Int,
    public val byteSize: Int,
) {
    BYTE(5120, 1),
    UNSIGNED_BYTE(5121, 1),
    SHORT(5122, 2),
    UNSIGNED_SHORT(5123, 2),
    UNSIGNED_INT(5125, 4),
    FLOAT(5126, 4),
    ;

    public companion object {
        public fun fromCode(code: Int): GltfComponentType =
            entries.firstOrNull { it.code == code }
                ?: throw ImportException("unsupported glTF componentType $code")
    }
}

public enum class GltfAccessorType(
    public val components: Int,
) {
    SCALAR(1),
    VEC2(2),
    VEC3(3),
    VEC4(4),
    MAT2(4),
    MAT3(9),
    MAT4(16),
    ;

    public companion object {
        public fun fromName(name: String): GltfAccessorType =
            entries.firstOrNull { it.name == name }
                ?: throw ImportException("unsupported glTF accessor type '$name'")
    }
}

/** One decoded accessor: [values] is count * components, row per element. */
public class GltfAccessorData(
    public val componentType: GltfComponentType,
    public val type: GltfAccessorType,
    public val count: Int,
    public val values: FloatArray,
    public val normalized: Boolean,
) {
    init {
        require(values.size == count * type.components) { "accessor value count mismatch" }
    }

    public fun scalar(index: Int): Float = values[index]

    public fun vec3(index: Int): Vec3 {
        val offset = index * type.components
        return Vec3(values[offset], values[offset + 1], values[offset + 2])
    }

    public fun quat(index: Int): Quat {
        val offset = index * type.components
        return Quat(values[offset], values[offset + 1], values[offset + 2], values[offset + 3])
    }

    public fun mat4(index: Int): Mat4f = Mat4f(values.copyOfRange(index * 16, index * 16 + 16))

    public fun intValues(): IntArray = IntArray(values.size) { values[it].toInt() }
}

/**
 * Decodes glTF accessors against resolved buffers. Handles interleaving
 * (`byteStride`), normalized integer attributes, sparse accessors and every
 * component type. Integer accessors surface as exact floats (indices up to
 * 2^24) plus [GltfAccessorData.intValues] for the rest.
 */
public object GltfAccessorDecoder {
    public fun decode(
        document: JsonValue.JsonObject,
        buffers: List<ByteArray>,
        accessorIndex: Int,
    ): GltfAccessorData {
        val accessors = document.array("accessors") ?: throw ImportException("glTF has no accessors")
        val accessor =
            accessors.getOrNull(accessorIndex) as? JsonValue.JsonObject
                ?: throw ImportException("glTF accessor $accessorIndex missing")
        return decodeAccessor(document, buffers, accessor)
    }

    public fun decodeAccessor(
        document: JsonValue.JsonObject,
        buffers: List<ByteArray>,
        accessor: JsonValue.JsonObject,
    ): GltfAccessorData {
        val componentType =
            GltfComponentType.fromCode(
                accessor.int("componentType") ?: throw ImportException("accessor missing componentType"),
            )
        val type = GltfAccessorType.fromName(accessor.string("type") ?: throw ImportException("accessor missing type"))
        val count = accessor.int("count") ?: throw ImportException("accessor missing count")
        require(count >= 0) { "accessor count must not be negative" }
        val normalized = accessor.boolean("normalized") ?: false
        val values = FloatArray(count * type.components)
        val bufferViewIndex = accessor.int("bufferView")
        if (bufferViewIndex != null) {
            val view = bufferView(document, bufferViewIndex)
            val bufferIndex = view.int("buffer") ?: 0
            val buffer =
                buffers.getOrNull(bufferIndex)
                    ?: throw ImportException("glTF buffer $bufferIndex was not resolved")
            val viewOffset = view.int("byteOffset") ?: 0
            val viewLength = view.int("byteLength") ?: (buffer.size - viewOffset)
            val stride = view.int("byteStride") ?: (componentType.byteSize * type.components)
            val accessorOffset = accessor.int("byteOffset") ?: 0
            val elementBytes = componentType.byteSize * type.components
            require(stride >= elementBytes) { "bufferView byteStride $stride smaller than element $elementBytes" }
            for (element in 0 until count) {
                val base = viewOffset + accessorOffset + element * stride
                if (base + elementBytes > viewOffset + viewLength || base + elementBytes > buffer.size) {
                    throw ImportException("accessor element $element overruns its bufferView")
                }
                for (component in 0 until type.components) {
                    values[element * type.components + component] =
                        readComponent(buffer, base + component * componentType.byteSize, componentType, normalized)
                }
            }
        }
        val sparse = accessor.obj("sparse")
        if (sparse != null) {
            applySparse(document, buffers, sparse, componentType, type, normalized, values)
        }
        return GltfAccessorData(componentType, type, count, values, normalized)
    }

    private fun bufferView(
        document: JsonValue.JsonObject,
        index: Int,
    ): JsonValue.JsonObject {
        val views = document.array("bufferViews") ?: throw ImportException("glTF has no bufferViews")
        return views.getOrNull(index) as? JsonValue.JsonObject
            ?: throw ImportException("glTF bufferView $index missing")
    }

    private fun applySparse(
        document: JsonValue.JsonObject,
        buffers: List<ByteArray>,
        sparse: JsonValue.JsonObject,
        componentType: GltfComponentType,
        type: GltfAccessorType,
        normalized: Boolean,
        values: FloatArray,
    ) {
        val sparseCount = sparse.int("count") ?: throw ImportException("sparse accessor missing count")
        val indices = sparse.obj("indices") ?: throw ImportException("sparse accessor missing indices")
        val sparseValues = sparse.obj("values") ?: throw ImportException("sparse accessor missing values")
        val indexType =
            GltfComponentType.fromCode(
                indices.int("componentType") ?: throw ImportException("sparse indices missing componentType"),
            )
        val indexView = bufferView(document, indices.int("bufferView") ?: throw ImportException("sparse indices missing bufferView"))
        val valueView = bufferView(document, sparseValues.int("bufferView") ?: throw ImportException("sparse values missing bufferView"))
        val indexBuffer = buffers.getOrNull(indexView.int("buffer") ?: 0) ?: throw ImportException("sparse index buffer unresolved")
        val valueBuffer = buffers.getOrNull(valueView.int("buffer") ?: 0) ?: throw ImportException("sparse value buffer unresolved")
        val indexBase = (indexView.int("byteOffset") ?: 0) + (indices.int("byteOffset") ?: 0)
        val valueBase = (valueView.int("byteOffset") ?: 0) + (sparseValues.int("byteOffset") ?: 0)
        for (entry in 0 until sparseCount) {
            val elementIndex =
                readComponent(indexBuffer, indexBase + entry * indexType.byteSize, indexType, false).toInt()
            if (elementIndex < 0 || (elementIndex + 1) * type.components > values.size) {
                throw ImportException("sparse accessor index $elementIndex out of range")
            }
            for (component in 0 until type.components) {
                val offset = valueBase + (entry * type.components + component) * componentType.byteSize
                values[elementIndex * type.components + component] =
                    readComponent(valueBuffer, offset, componentType, normalized)
            }
        }
    }

    private fun readComponent(
        buffer: ByteArray,
        offset: Int,
        componentType: GltfComponentType,
        normalized: Boolean,
    ): Float {
        if (offset < 0 || offset + componentType.byteSize > buffer.size) {
            throw ImportException("accessor read at $offset overruns buffer of ${buffer.size}")
        }

        fun byteAt(index: Int): Int = buffer[offset + index].toInt() and 0xFF
        val raw: Float =
            when (componentType) {
                GltfComponentType.BYTE -> buffer[offset].toFloat()
                GltfComponentType.UNSIGNED_BYTE -> byteAt(0).toFloat()
                GltfComponentType.SHORT -> {
                    val bits = byteAt(0) or (byteAt(1) shl 8)
                    (if (bits >= 0x8000) bits - 0x10000 else bits).toFloat()
                }
                GltfComponentType.UNSIGNED_SHORT -> (byteAt(0) or (byteAt(1) shl 8)).toFloat()
                GltfComponentType.UNSIGNED_INT -> {
                    val bits =
                        byteAt(0).toLong() or (byteAt(1).toLong() shl 8) or
                            (byteAt(2).toLong() shl 16) or (byteAt(3).toLong() shl 24)
                    bits.toFloat()
                }
                GltfComponentType.FLOAT -> {
                    val bits = byteAt(0) or (byteAt(1) shl 8) or (byteAt(2) shl 16) or (byteAt(3) shl 24)
                    Float.fromBits(bits)
                }
            }
        if (!normalized || componentType == GltfComponentType.FLOAT) return raw
        return when (componentType) {
            GltfComponentType.BYTE -> max(-1f, raw / 127f)
            GltfComponentType.UNSIGNED_BYTE -> raw / 255f
            GltfComponentType.SHORT -> max(-1f, raw / 32767f)
            GltfComponentType.UNSIGNED_SHORT -> raw / 65535f
            GltfComponentType.UNSIGNED_INT -> (raw / 4294967295.0).toFloat()
            GltfComponentType.FLOAT -> raw
        }
    }

    /** Resolves `buffers[]`: data URIs inline, GLB binary chunk, else [external]. */
    public fun resolveBuffers(
        document: JsonValue.JsonObject,
        external: Map<String, ByteArray> = emptyMap(),
        glbBinary: ByteArray? = null,
    ): List<ByteArray> {
        val buffers = document.array("buffers") ?: return emptyList()
        return buffers.mapIndexed { index, entry ->
            val buffer = entry as? JsonValue.JsonObject ?: throw ImportException("glTF buffer $index is not an object")
            val uri = buffer.string("uri")
            val declaredLength = buffer.int("byteLength")
            val bytes =
                when {
                    uri == null -> glbBinary ?: throw ImportException("glTF buffer $index has no uri and no GLB chunk was supplied")
                    uri.startsWith("data:") -> decodeDataUri(uri)
                    else ->
                        external[uri] ?: external[uri.substringAfterLast('/')]
                            ?: throw ImportException("glTF external buffer '$uri' was not supplied")
                }
            if (declaredLength != null && bytes.size < declaredLength) {
                throw ImportException("glTF buffer $index declares $declaredLength bytes, got ${bytes.size}")
            }
            if (declaredLength != null && bytes.size > declaredLength) bytes.copyOf(declaredLength) else bytes
        }
    }

    public fun decodeDataUri(uri: String): ByteArray {
        val comma = uri.indexOf(',')
        if (comma < 0) throw ImportException("malformed data URI in glTF buffer")
        val metadata = uri.substring(5, comma)
        val payload = uri.substring(comma + 1)
        return if (metadata.endsWith(";base64")) {
            Base64Codec.decode(payload)
        } else {
            percentDecode(payload)
        }
    }

    private fun percentDecode(text: String): ByteArray {
        val out = ArrayList<Byte>(text.length)
        var index = 0
        while (index < text.length) {
            val char = text[index]
            if (char == '%' && index + 2 < text.length) {
                val value = text.substring(index + 1, index + 3).toIntOrNull(16)
                if (value != null) {
                    out.add(value.toByte())
                    index += 3
                    continue
                }
            }
            for (byte in char.toString().encodeToByteArray()) out.add(byte)
            index++
        }
        return ByteArray(out.size) { out[it] }
    }
}

/** RFC 4648 base64, standard and URL-safe alphabets, whitespace tolerant. */
public object Base64Codec {
    private const val ALPHABET: String = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    public fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var index = 0
        while (index + 3 <= bytes.size) {
            val bits =
                ((bytes[index].toInt() and 0xFF) shl 16) or
                    ((bytes[index + 1].toInt() and 0xFF) shl 8) or
                    (bytes[index + 2].toInt() and 0xFF)
            out.append(ALPHABET[(bits shr 18) and 63])
            out.append(ALPHABET[(bits shr 12) and 63])
            out.append(ALPHABET[(bits shr 6) and 63])
            out.append(ALPHABET[bits and 63])
            index += 3
        }
        val remaining = bytes.size - index
        if (remaining == 1) {
            val bits = (bytes[index].toInt() and 0xFF) shl 16
            out.append(ALPHABET[(bits shr 18) and 63])
            out.append(ALPHABET[(bits shr 12) and 63])
            out.append("==")
        } else if (remaining == 2) {
            val bits = ((bytes[index].toInt() and 0xFF) shl 16) or ((bytes[index + 1].toInt() and 0xFF) shl 8)
            out.append(ALPHABET[(bits shr 18) and 63])
            out.append(ALPHABET[(bits shr 12) and 63])
            out.append(ALPHABET[(bits shr 6) and 63])
            out.append('=')
        }
        return out.toString()
    }

    public fun decode(text: String): ByteArray {
        val values = ArrayList<Int>(text.length)
        for (char in text) {
            when {
                char in 'A'..'Z' -> values.add(char - 'A')
                char in 'a'..'z' -> values.add(char - 'a' + 26)
                char in '0'..'9' -> values.add(char - '0' + 52)
                char == '+' || char == '-' -> values.add(62)
                char == '/' || char == '_' -> values.add(63)
                char == '=' || char.isWhitespace() -> Unit
                else -> throw ImportException("invalid base64 character '$char'")
            }
        }
        if (values.size % 4 == 1) throw ImportException("invalid base64 length ${values.size}")
        val out = ArrayList<Byte>(values.size * 3 / 4)
        var index = 0
        while (index + 4 <= values.size) {
            val bits = (values[index] shl 18) or (values[index + 1] shl 12) or (values[index + 2] shl 6) or values[index + 3]
            out.add((bits shr 16).toByte())
            out.add((bits shr 8).toByte())
            out.add(bits.toByte())
            index += 4
        }
        val remaining = values.size - index
        if (remaining == 2) {
            val bits = (values[index] shl 18) or (values[index + 1] shl 12)
            out.add((bits shr 16).toByte())
        } else if (remaining == 3) {
            val bits = (values[index] shl 18) or (values[index + 1] shl 12) or (values[index + 2] shl 6)
            out.add((bits shr 16).toByte())
            out.add((bits shr 8).toByte())
        }
        return ByteArray(out.size) { out[it] }
    }
}

public data class GltfRigNode(
    public val name: String?,
    public val children: List<Int>,
    public val translation: Vec3,
    public val rotation: Quat,
    public val scale: Vec3,
    public val matrix: Mat4f?,
    public val meshIndex: Int?,
    public val skinIndex: Int?,
    public val weights: FloatArray?,
) {
    public fun localMatrix(): Mat4f = matrix ?: Mat4f.fromTrs(translation, rotation, scale)
}

public class GltfSkin(
    public val name: String?,
    public val joints: List<Int>,
    public val inverseBindMatrices: List<Mat4f>,
    public val skeletonRoot: Int?,
)

public enum class GltfAnimationPath { TRANSLATION, ROTATION, SCALE, WEIGHTS }

public enum class GltfInterpolation { STEP, LINEAR, CUBICSPLINE }

public class GltfRigSampler(
    public val times: FloatArray,
    public val values: FloatArray,
    public val components: Int,
    public val interpolation: GltfInterpolation,
) {
    public val duration: Float get() = if (times.isEmpty()) 0f else times[times.size - 1] - times[0]

    /** Samples [components] floats at [time], clamped to the key range. */
    public fun sample(time: Float): FloatArray {
        require(times.isNotEmpty()) { "animation sampler has no keys" }
        val stride = if (interpolation == GltfInterpolation.CUBICSPLINE) components * 3 else components
        require(values.size == times.size * stride) { "animation sampler value count mismatch" }
        if (time <= times[0] || times.size == 1) return keyValue(0, stride)
        if (time >= times[times.size - 1]) return keyValue(times.size - 1, stride)
        var low = 0
        var high = times.size - 1
        while (high - low > 1) {
            val mid = (low + high) / 2
            if (times[mid] <= time) low = mid else high = mid
        }
        val span = times[high] - times[low]
        val t = if (span > 0f) (time - times[low]) / span else 0f
        return when (interpolation) {
            GltfInterpolation.STEP -> keyValue(low, stride)
            GltfInterpolation.LINEAR -> {
                val from = keyValue(low, stride)
                val to = keyValue(high, stride)
                FloatArray(components) { from[it] + (to[it] - from[it]) * t }
            }
            GltfInterpolation.CUBICSPLINE -> {
                val out = FloatArray(components)
                val t2 = t * t
                val t3 = t2 * t
                for (component in 0 until components) {
                    val p0 = values[low * stride + components + component]
                    val m0 = values[low * stride + components * 2 + component] * span
                    val p1 = values[high * stride + components + component]
                    val m1 = values[high * stride + component] * span
                    out[component] =
                        (2f * t3 - 3f * t2 + 1f) * p0 + (t3 - 2f * t2 + t) * m0 +
                        (-2f * t3 + 3f * t2) * p1 + (t3 - t2) * m1
                }
                out
            }
        }
    }

    private fun keyValue(
        key: Int,
        stride: Int,
    ): FloatArray {
        val offset = if (interpolation == GltfInterpolation.CUBICSPLINE) key * stride + components else key * stride
        return values.copyOfRange(offset, offset + components)
    }
}

public data class GltfRigChannel(
    public val nodeIndex: Int,
    public val path: GltfAnimationPath,
    public val sampler: GltfRigSampler,
)

public class GltfClip(
    public val name: String?,
    public val channels: List<GltfRigChannel>,
) {
    public val duration: Float
        get() = channels.maxOfOrNull { it.sampler.times.lastOrNull() ?: 0f } ?: 0f
}

/** Morph target deltas for one primitive, already decoded. */
public class GltfMorphTargets(
    public val positionDeltas: List<FloatArray>,
    public val normalDeltas: List<FloatArray>,
    public val defaultWeights: FloatArray,
)

public class GltfRigScene(
    public val nodes: List<GltfRigNode>,
    public val skins: List<GltfSkin>,
    public val clips: List<GltfClip>,
    public val sceneRoots: List<Int>,
    public val morphTargetsByMesh: Map<Int, GltfMorphTargets>,
) {
    /** Parent of each node, -1 for roots; computed once from children lists. */
    public val parents: IntArray by lazy {
        val result = IntArray(nodes.size) { -1 }
        for ((index, node) in nodes.withIndex()) {
            for (child in node.children) {
                if (child in nodes.indices) result[child] = index
            }
        }
        result
    }

    public fun clipNamed(name: String): GltfClip? = clips.firstOrNull { it.name == name }

    /** World matrices in bind pose (no animation applied). */
    public fun bindWorldMatrices(): List<Mat4f> = worldMatrices(emptyMap())

    /**
     * World matrices with [pose] overrides keyed by node index. Nodes absent
     * from the pose keep their bind local transform.
     */
    public fun worldMatrices(pose: Map<Int, GltfNodePose>): List<Mat4f> {
        val world = arrayOfNulls<Mat4f>(nodes.size)

        fun resolve(
            index: Int,
            visiting: MutableSet<Int>,
        ): Mat4f {
            world[index]?.let { return it }
            if (!visiting.add(index)) throw ImportException("glTF node hierarchy has a cycle at node $index")
            val node = nodes[index]
            val override = pose[index]
            val local =
                if (override == null) {
                    node.localMatrix()
                } else {
                    Mat4f.fromTrs(
                        override.translation ?: node.translation,
                        override.rotation ?: node.rotation,
                        override.scale ?: node.scale,
                    )
                }
            val parent = parents[index]
            val result = if (parent < 0) local else resolve(parent, visiting) * local
            visiting.remove(index)
            world[index] = result
            return result
        }
        return List(nodes.size) { resolve(it, mutableSetOf()) }
    }

    /** Joint matrices for [skin] under [pose]: world(joint) * inverseBind. */
    public fun jointMatrices(
        skin: GltfSkin,
        pose: Map<Int, GltfNodePose> = emptyMap(),
    ): List<Mat4f> {
        val world = worldMatrices(pose)
        return skin.joints.mapIndexed { index, joint ->
            val jointWorld = world.getOrNull(joint) ?: throw ImportException("skin joint node $joint out of range")
            jointWorld * skin.inverseBindMatrices[index]
        }
    }
}

public data class GltfNodePose(
    public val translation: Vec3? = null,
    public val rotation: Quat? = null,
    public val scale: Vec3? = null,
    public val weights: FloatArray? = null,
)

public object GltfRigLoader {
    public fun load(
        jsonText: String,
        externalBuffers: Map<String, ByteArray> = emptyMap(),
        glbBinary: ByteArray? = null,
    ): GltfRigScene {
        val document = Json.parseObject(jsonText)
        val buffers = GltfAccessorDecoder.resolveBuffers(document, externalBuffers, glbBinary)
        return load(document, buffers)
    }

    /** Loads from a GLB container: JSON chunk plus optional BIN chunk. */
    public fun loadGlb(bytes: ByteArray): GltfRigScene {
        if (bytes.size < 20) throw ImportException("GLB too small: ${bytes.size} bytes")

        fun u32(offset: Int): Int =
            (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or ((bytes[offset + 3].toInt() and 0xFF) shl 24)
        if (u32(0) != 0x46546C67) throw ImportException("not a GLB file (bad magic)")
        val version = u32(4)
        if (version != 2) throw ImportException("unsupported GLB version $version")
        var offset = 12
        var json: String? = null
        var binary: ByteArray? = null
        while (offset + 8 <= bytes.size) {
            val length = u32(offset)
            val type = u32(offset + 4)
            if (length < 0 || offset + 8 + length > bytes.size) throw ImportException("GLB chunk overruns file")
            val chunk = bytes.copyOfRange(offset + 8, offset + 8 + length)
            when (type) {
                0x4E4F534A -> json = chunk.decodeToString().trimEnd(' ', '\u0000')
                0x004E4942 -> binary = chunk
            }
            offset += 8 + length
        }
        val jsonText = json ?: throw ImportException("GLB has no JSON chunk")
        return load(jsonText, glbBinary = binary)
    }

    public fun load(
        document: JsonValue.JsonObject,
        buffers: List<ByteArray>,
    ): GltfRigScene {
        val nodes = parseNodes(document)
        val skins = parseSkins(document, buffers)
        val clips = parseClips(document, buffers)
        val morphs = parseMorphs(document, buffers)
        val scenes = document.array("scenes")
        val defaultScene = document.int("scene") ?: 0
        val roots =
            (scenes?.getOrNull(defaultScene) as? JsonValue.JsonObject)
                ?.array("nodes")
                ?.mapNotNull { (it as? JsonValue.JsonNumber)?.intValue }
                ?: nodes.indices.filter { index -> nodes.none { index in it.children } }
        return GltfRigScene(nodes, skins, clips, roots, morphs)
    }

    private fun floatArray(
        value: JsonValue?,
        size: Int,
    ): FloatArray? {
        val array = (value as? JsonValue.JsonArray)?.elements ?: return null
        if (array.size < size) return null
        return FloatArray(size) { (array[it] as? JsonValue.JsonNumber)?.doubleValue?.toFloat() ?: 0f }
    }

    private fun parseNodes(document: JsonValue.JsonObject): List<GltfRigNode> {
        val nodes = document.array("nodes") ?: return emptyList()
        return nodes.map { entry ->
            val node = entry as? JsonValue.JsonObject ?: throw ImportException("glTF node is not an object")
            val translation = floatArray(node["translation"], 3)
            val rotation = floatArray(node["rotation"], 4)
            val scale = floatArray(node["scale"], 3)
            val matrix = floatArray(node["matrix"], 16)
            val weights =
                (node.array("weights"))?.let { array ->
                    FloatArray(array.size) { (array[it] as? JsonValue.JsonNumber)?.doubleValue?.toFloat() ?: 0f }
                }
            GltfRigNode(
                name = node.string("name"),
                children = node.array("children")?.mapNotNull { (it as? JsonValue.JsonNumber)?.intValue } ?: emptyList(),
                translation = translation?.let { Vec3(it[0], it[1], it[2]) } ?: Vec3(0f, 0f, 0f),
                rotation = rotation?.let { Quat(it[0], it[1], it[2], it[3]) } ?: Quat(0f, 0f, 0f, 1f),
                scale = scale?.let { Vec3(it[0], it[1], it[2]) } ?: Vec3(1f, 1f, 1f),
                matrix = matrix?.let { Mat4f(it) },
                meshIndex = node.int("mesh"),
                skinIndex = node.int("skin"),
                weights = weights,
            )
        }
    }

    private fun parseSkins(
        document: JsonValue.JsonObject,
        buffers: List<ByteArray>,
    ): List<GltfSkin> {
        val skins = document.array("skins") ?: return emptyList()
        return skins.map { entry ->
            val skin = entry as? JsonValue.JsonObject ?: throw ImportException("glTF skin is not an object")
            val joints =
                skin.array("joints")?.mapNotNull { (it as? JsonValue.JsonNumber)?.intValue }
                    ?: throw ImportException("glTF skin missing joints")
            val inverseBind =
                skin.int("inverseBindMatrices")?.let { accessorIndex ->
                    val data = GltfAccessorDecoder.decode(document, buffers, accessorIndex)
                    if (data.type != GltfAccessorType.MAT4) throw ImportException("inverseBindMatrices must be MAT4")
                    List(data.count) { data.mat4(it) }
                } ?: List(joints.size) { Mat4f.identity() }
            if (inverseBind.size != joints.size) {
                throw ImportException("skin has ${joints.size} joints but ${inverseBind.size} inverse bind matrices")
            }
            GltfSkin(skin.string("name"), joints, inverseBind, skin.int("skeleton"))
        }
    }

    private fun parseClips(
        document: JsonValue.JsonObject,
        buffers: List<ByteArray>,
    ): List<GltfClip> {
        val animations = document.array("animations") ?: return emptyList()
        return animations.map { entry ->
            val animation = entry as? JsonValue.JsonObject ?: throw ImportException("glTF animation is not an object")
            val samplers =
                (animation.array("samplers") ?: emptyList()).map { samplerEntry ->
                    val sampler = samplerEntry as? JsonValue.JsonObject ?: throw ImportException("animation sampler is not an object")
                    val input =
                        GltfAccessorDecoder.decode(
                            document,
                            buffers,
                            sampler.int("input") ?: throw ImportException("sampler missing input"),
                        )
                    val output =
                        GltfAccessorDecoder.decode(
                            document,
                            buffers,
                            sampler.int("output") ?: throw ImportException("sampler missing output"),
                        )
                    val interpolation =
                        when (sampler.string("interpolation") ?: "LINEAR") {
                            "STEP" -> GltfInterpolation.STEP
                            "LINEAR" -> GltfInterpolation.LINEAR
                            "CUBICSPLINE" -> GltfInterpolation.CUBICSPLINE
                            else -> throw ImportException("unsupported interpolation '${sampler.string("interpolation")}'")
                        }
                    GltfRigSampler(input.values.copyOf(), output.values.copyOf(), output.type.components, interpolation)
                }
            val channels =
                (animation.array("channels") ?: emptyList()).mapNotNull { channelEntry ->
                    val channel = channelEntry as? JsonValue.JsonObject ?: return@mapNotNull null
                    val target = channel.obj("target") ?: return@mapNotNull null
                    val nodeIndex = target.int("node") ?: return@mapNotNull null
                    val path =
                        when (target.string("path")) {
                            "translation" -> GltfAnimationPath.TRANSLATION
                            "rotation" -> GltfAnimationPath.ROTATION
                            "scale" -> GltfAnimationPath.SCALE
                            "weights" -> GltfAnimationPath.WEIGHTS
                            else -> return@mapNotNull null
                        }
                    val samplerIndex = channel.int("sampler") ?: return@mapNotNull null
                    val sampler = samplers.getOrNull(samplerIndex) ?: throw ImportException("channel sampler $samplerIndex out of range")
                    GltfRigChannel(nodeIndex, path, sampler)
                }
            GltfClip(animation.string("name"), channels)
        }
    }

    private fun parseMorphs(
        document: JsonValue.JsonObject,
        buffers: List<ByteArray>,
    ): Map<Int, GltfMorphTargets> {
        val meshes = document.array("meshes") ?: return emptyMap()
        val result = mutableMapOf<Int, GltfMorphTargets>()
        for ((meshIndex, entry) in meshes.withIndex()) {
            val mesh = entry as? JsonValue.JsonObject ?: continue
            val primitives = mesh.array("primitives") ?: continue
            val positionDeltas = mutableListOf<FloatArray>()
            val normalDeltas = mutableListOf<FloatArray>()
            for (primitiveEntry in primitives) {
                val primitive = primitiveEntry as? JsonValue.JsonObject ?: continue
                val targets = primitive.array("targets") ?: continue
                for (targetEntry in targets) {
                    val target = targetEntry as? JsonValue.JsonObject ?: continue
                    target.int("POSITION")?.let {
                        positionDeltas.add(GltfAccessorDecoder.decode(document, buffers, it).values.copyOf())
                    }
                    target.int("NORMAL")?.let {
                        normalDeltas.add(GltfAccessorDecoder.decode(document, buffers, it).values.copyOf())
                    }
                }
            }
            if (positionDeltas.isEmpty() && normalDeltas.isEmpty()) continue
            val weights =
                mesh.array("weights")?.let { array ->
                    FloatArray(array.size) { (array[it] as? JsonValue.JsonNumber)?.doubleValue?.toFloat() ?: 0f }
                } ?: FloatArray(max(positionDeltas.size, normalDeltas.size))
            result[meshIndex] = GltfMorphTargets(positionDeltas, normalDeltas, weights)
        }
        return result
    }
}

/** CPU evaluation of clips, skinning and morph blending. */
public object GltfRigEvaluator {
    /**
     * Samples [clip] at [timeSeconds]. With [loop] the time wraps over the
     * clip duration; otherwise it clamps. Rotation channels slerp between
     * keys (the sampler's component lerp is only correct for the other
     * paths), so rotation is sampled from the two surrounding keys here.
     */
    public fun samplePose(
        clip: GltfClip,
        timeSeconds: Float,
        loop: Boolean = false,
    ): Map<Int, GltfNodePose> {
        val duration = clip.duration
        val time =
            when {
                duration <= 0f -> 0f
                loop -> {
                    val wrapped = timeSeconds % duration
                    if (wrapped < 0f) wrapped + duration else wrapped
                }
                else -> timeSeconds.coerceIn(0f, duration)
            }
        val translations = mutableMapOf<Int, Vec3>()
        val rotations = mutableMapOf<Int, Quat>()
        val scales = mutableMapOf<Int, Vec3>()
        val weights = mutableMapOf<Int, FloatArray>()
        for (channel in clip.channels) {
            when (channel.path) {
                GltfAnimationPath.TRANSLATION -> {
                    val value = channel.sampler.sample(time)
                    translations[channel.nodeIndex] = Vec3(value[0], value[1], value[2])
                }
                GltfAnimationPath.SCALE -> {
                    val value = channel.sampler.sample(time)
                    scales[channel.nodeIndex] = Vec3(value[0], value[1], value[2])
                }
                GltfAnimationPath.WEIGHTS -> weights[channel.nodeIndex] = channel.sampler.sample(time)
                GltfAnimationPath.ROTATION -> rotations[channel.nodeIndex] = sampleRotation(channel.sampler, time)
            }
        }
        val nodeIndices = translations.keys + rotations.keys + scales.keys + weights.keys
        return nodeIndices.associateWith { index ->
            GltfNodePose(translations[index], rotations[index], scales[index], weights[index])
        }
    }

    public fun sampleRotation(
        sampler: GltfRigSampler,
        time: Float,
    ): Quat {
        if (sampler.interpolation != GltfInterpolation.LINEAR) {
            val value = sampler.sample(time)
            return normalizeQuat(Quat(value[0], value[1], value[2], value[3]))
        }
        val times = sampler.times
        if (time <= times[0] || times.size == 1) return quatAt(sampler, 0)
        if (time >= times[times.size - 1]) return quatAt(sampler, times.size - 1)
        var low = 0
        var high = times.size - 1
        while (high - low > 1) {
            val mid = (low + high) / 2
            if (times[mid] <= time) low = mid else high = mid
        }
        val span = times[high] - times[low]
        val t = if (span > 0f) (time - times[low]) / span else 0f
        return slerp(quatAt(sampler, low), quatAt(sampler, high), t)
    }

    private fun quatAt(
        sampler: GltfRigSampler,
        key: Int,
    ): Quat {
        val offset = key * 4
        return normalizeQuat(
            Quat(sampler.values[offset], sampler.values[offset + 1], sampler.values[offset + 2], sampler.values[offset + 3]),
        )
    }

    public fun normalizeQuat(quat: Quat): Quat {
        val length = sqrt(quat.x * quat.x + quat.y * quat.y + quat.z * quat.z + quat.w * quat.w)
        return if (length > 0f) Quat(quat.x / length, quat.y / length, quat.z / length, quat.w / length) else Quat(0f, 0f, 0f, 1f)
    }

    public fun slerp(
        from: Quat,
        to: Quat,
        t: Float,
    ): Quat {
        var dot = from.x * to.x + from.y * to.y + from.z * to.z + from.w * to.w
        var target = to
        if (dot < 0f) {
            dot = -dot
            target = Quat(-to.x, -to.y, -to.z, -to.w)
        }
        if (dot > 0.9995f) {
            return normalizeQuat(
                Quat(
                    from.x + (target.x - from.x) * t,
                    from.y + (target.y - from.y) * t,
                    from.z + (target.z - from.z) * t,
                    from.w + (target.w - from.w) * t,
                ),
            )
        }
        val theta = acos(dot.coerceIn(-1f, 1f))
        val sinTheta = sin(theta)
        val a = sin((1f - t) * theta) / sinTheta
        val b = sin(t * theta) / sinTheta
        return Quat(
            a * from.x + b * target.x,
            a * from.y + b * target.y,
            a * from.z + b * target.z,
            a * from.w + b * target.w,
        )
    }

    /** Blends two poses; missing components fall back to [base] then bind. */
    public fun blendPoses(
        base: Map<Int, GltfNodePose>,
        overlay: Map<Int, GltfNodePose>,
        weight: Float,
    ): Map<Int, GltfNodePose> {
        val w = weight.coerceIn(0f, 1f)
        val keys = base.keys + overlay.keys
        return keys.associateWith { index ->
            val a = base[index]
            val b = overlay[index]
            GltfNodePose(
                translation = blendVec3(a?.translation, b?.translation, w),
                rotation =
                    when {
                        a?.rotation != null && b?.rotation != null -> slerp(a.rotation, b.rotation, w)
                        else -> b?.rotation ?: a?.rotation
                    },
                scale = blendVec3(a?.scale, b?.scale, w),
                weights =
                    when {
                        a?.weights != null && b?.weights != null -> {
                            val size = max(a.weights.size, b.weights.size)
                            FloatArray(size) { i ->
                                val av = a.weights.getOrElse(i) { 0f }
                                val bv = b.weights.getOrElse(i) { 0f }
                                av + (bv - av) * w
                            }
                        }
                        else -> b?.weights ?: a?.weights
                    },
            )
        }
    }

    private fun blendVec3(
        a: Vec3?,
        b: Vec3?,
        w: Float,
    ): Vec3? =
        when {
            a != null && b != null -> Vec3(a.x + (b.x - a.x) * w, a.y + (b.y - a.y) * w, a.z + (b.z - a.z) * w)
            else -> b ?: a
        }

    /**
     * Linear-blend skinning. [positions] is xyz per vertex, [joints] four
     * joint indices per vertex, [weights] four weights per vertex (renormalized
     * here, so unnormalized cooked weights still skin correctly).
     */
    public fun skinPositions(
        positions: FloatArray,
        joints: IntArray,
        weights: FloatArray,
        jointMatrices: List<Mat4f>,
    ): FloatArray {
        val vertexCount = positions.size / 3
        require(joints.size == vertexCount * 4 && weights.size == vertexCount * 4) {
            "joints/weights must hold 4 entries per vertex"
        }
        val out = FloatArray(positions.size)
        for (vertex in 0 until vertexCount) {
            val point = Vec3(positions[vertex * 3], positions[vertex * 3 + 1], positions[vertex * 3 + 2])
            var totalWeight = 0f
            for (influence in 0 until 4) totalWeight += weights[vertex * 4 + influence]
            if (totalWeight <= 0f) {
                out[vertex * 3] = point.x
                out[vertex * 3 + 1] = point.y
                out[vertex * 3 + 2] = point.z
                continue
            }
            var x = 0f
            var y = 0f
            var z = 0f
            for (influence in 0 until 4) {
                val weight = weights[vertex * 4 + influence] / totalWeight
                if (weight == 0f) continue
                val joint = joints[vertex * 4 + influence]
                val matrix =
                    jointMatrices.getOrNull(joint)
                        ?: throw ImportException("vertex $vertex references joint $joint, skin has ${jointMatrices.size}")
                val transformed = matrix.transformPoint(point)
                x += transformed.x * weight
                y += transformed.y * weight
                z += transformed.z * weight
            }
            out[vertex * 3] = x
            out[vertex * 3 + 1] = y
            out[vertex * 3 + 2] = z
        }
        return out
    }

    /** Skins normals with the upper 3x3 of each joint matrix, renormalized. */
    public fun skinNormals(
        normals: FloatArray,
        joints: IntArray,
        weights: FloatArray,
        jointMatrices: List<Mat4f>,
    ): FloatArray {
        val vertexCount = normals.size / 3
        require(joints.size == vertexCount * 4 && weights.size == vertexCount * 4) {
            "joints/weights must hold 4 entries per vertex"
        }
        val out = FloatArray(normals.size)
        for (vertex in 0 until vertexCount) {
            val normal = Vec3(normals[vertex * 3], normals[vertex * 3 + 1], normals[vertex * 3 + 2])
            var totalWeight = 0f
            for (influence in 0 until 4) totalWeight += weights[vertex * 4 + influence]
            var x = 0f
            var y = 0f
            var z = 0f
            if (totalWeight > 0f) {
                for (influence in 0 until 4) {
                    val weight = weights[vertex * 4 + influence] / totalWeight
                    if (weight == 0f) continue
                    val matrix =
                        jointMatrices.getOrNull(joints[vertex * 4 + influence])
                            ?: throw ImportException("vertex $vertex references an unknown joint")
                    val transformed = matrix.transformDirection(normal)
                    x += transformed.x * weight
                    y += transformed.y * weight
                    z += transformed.z * weight
                }
            } else {
                x = normal.x
                y = normal.y
                z = normal.z
            }
            val length = sqrt(x * x + y * y + z * z)
            if (length > 0f) {
                x /= length
                y /= length
                z /= length
            }
            out[vertex * 3] = x
            out[vertex * 3 + 1] = y
            out[vertex * 3 + 2] = z
        }
        return out
    }

    /** Applies morph [deltas] to [base] with [weights]; returns a new array. */
    public fun applyMorphs(
        base: FloatArray,
        deltas: List<FloatArray>,
        weights: FloatArray,
    ): FloatArray {
        val out = base.copyOf()
        for ((index, delta) in deltas.withIndex()) {
            val weight = weights.getOrElse(index) { 0f }
            if (weight == 0f) continue
            require(delta.size == base.size) { "morph delta $index size ${delta.size} != base ${base.size}" }
            for (i in out.indices) {
                out[i] += delta[i] * weight
            }
        }
        return out
    }

    /** Angle in radians of a rotation quaternion, for clip validation. */
    public fun rotationAngle(quat: Quat): Float {
        val normalized = normalizeQuat(quat)
        return 2f * acos(min(1f, abs(normalized.w)))
    }

    /** Peak joint translation over a clip, sampled at [samplesPerSecond]. */
    public fun peakJointTravel(
        scene: GltfRigScene,
        clip: GltfClip,
        samplesPerSecond: Int = 30,
    ): Float {
        require(samplesPerSecond > 0) { "samplesPerSecond must be positive" }
        if (clip.duration <= 0f) return 0f
        val bind = scene.bindWorldMatrices().map { it.translation() }
        var peak = 0f
        val steps = max(1, (clip.duration * samplesPerSecond).toInt())
        for (step in 0..steps) {
            val time = clip.duration * step / steps
            val world = scene.worldMatrices(samplePose(clip, time))
            for (index in world.indices) {
                val moved = world[index].translation()
                val origin = bind[index]
                val dx = moved.x - origin.x
                val dy = moved.y - origin.y
                val dz = moved.z - origin.z
                peak = max(peak, sqrt(dx * dx + dy * dy + dz * dz))
            }
        }
        return peak
    }
}

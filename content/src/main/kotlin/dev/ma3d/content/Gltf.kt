package dev.ma3d.content

import dev.ma3d.assets.BinaryReader
import dev.ma3d.assets.Encodings
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3

/**
 * glTF 2.0 loader built on the in-house JSON parser: buffers (embedded
 * base64, GLB binary chunk, or caller-supplied external data), buffer views,
 * accessors of every component type, meshes with all standard attributes,
 * node hierarchy with TRS/matrix transforms, materials (metallic-roughness),
 * skins and animation channel/sampler structure.
 */
public data class GltfMaterial(
    public val name: String,
    public val baseColorFactor: FloatArray,
    public val metallicFactor: Float,
    public val roughnessFactor: Float,
    public val emissiveFactor: Vec3,
    public val alphaMode: String,
    public val doubleSided: Boolean,
    public val baseColorTexture: Int?,
    public val normalTexture: Int?,
) {
    override fun equals(other: Any?): Boolean =
        other is GltfMaterial &&
            name == other.name &&
            baseColorFactor.contentEquals(other.baseColorFactor) &&
            metallicFactor == other.metallicFactor &&
            roughnessFactor == other.roughnessFactor

    override fun hashCode(): Int = 31 * name.hashCode() + baseColorFactor.contentHashCode()
}

public data class GltfPrimitive(
    public val mesh: AttributedMesh,
    public val materialIndex: Int?,
    public val mode: Int,
)

public data class GltfNode(
    public val name: String,
    public val transform: Transform,
    public val meshIndex: Int?,
    public val skinIndex: Int?,
    public val children: List<Int>,
    public val cameraIndex: Int?,
)

public data class GltfAnimationChannel(
    public val samplerIndex: Int,
    public val targetNode: Int?,
    public val targetPath: String,
)

public data class GltfAnimationSampler(
    public val inputAccessor: Int,
    public val outputAccessor: Int,
    public val interpolation: String,
)

public data class GltfAnimation(
    public val name: String,
    public val channels: List<GltfAnimationChannel>,
    public val samplers: List<GltfAnimationSampler>,
)

public class GltfDocument(
    public val assetVersion: String,
    public val meshes: List<List<GltfPrimitive>>,
    public val meshNames: List<String>,
    public val nodes: List<GltfNode>,
    public val sceneRoots: List<Int>,
    public val materials: List<GltfMaterial>,
    public val animations: List<GltfAnimation>,
    public val imageCount: Int,
    public val textureCount: Int,
    public val skinCount: Int,
    public val cameraCount: Int,
    private val accessorData: List<AccessorData>,
) {
    public class AccessorData(
        public val componentType: Int,
        public val count: Int,
        public val type: String,
        public val normalized: Boolean,
        internal val values: DoubleArray,
    ) {
        public val componentsPerElement: Int
            get() =
                when (type) {
                    "SCALAR" -> 1
                    "VEC2" -> 2
                    "VEC3" -> 3
                    "VEC4", "MAT2" -> 4
                    "MAT3" -> 9
                    "MAT4" -> 16
                    else -> throw ImportException("unknown glTF accessor type $type")
                }

        public fun doubleAt(
            element: Int,
            component: Int,
        ): Double = values[element * componentsPerElement + component]

        public fun vec3At(element: Int): Vec3 =
            Vec3(
                doubleAt(element, 0).toFloat(),
                doubleAt(element, 1).toFloat(),
                doubleAt(element, 2).toFloat(),
            )

        public fun floatArray(): FloatArray = FloatArray(values.size) { values[it].toFloat() }
    }

    public fun accessor(index: Int): AccessorData = accessorData[index]

    /** World transform of a node, composing ancestors from the scene roots. */
    public fun worldTransform(nodeIndex: Int): Transform {
        val parentOf = mutableMapOf<Int, Int>()
        nodes.forEachIndexed { index, node ->
            for (child in node.children) parentOf[child] = index
        }
        val chain = mutableListOf<Int>()
        var cursor: Int? = nodeIndex
        while (cursor != null) {
            chain.add(cursor)
            cursor = parentOf[cursor]
        }
        var result = Transform.IDENTITY
        for (index in chain.asReversed()) {
            result = result.compose(nodes[index].transform)
        }
        return result
    }

    /** All primitives flattened with world transforms applied. */
    public fun flattenedPrimitives(): List<Pair<AttributedMesh, Int?>> {
        val result = mutableListOf<Pair<AttributedMesh, Int?>>()

        fun visit(
            nodeIndex: Int,
            parentTransform: Transform,
        ) {
            val node = nodes[nodeIndex]
            val world = parentTransform.compose(node.transform)
            val meshIndex = node.meshIndex
            if (meshIndex != null) {
                for (primitive in meshes[meshIndex]) {
                    val transformed =
                        MeshOps.transform(
                            primitive.mesh,
                            world.toMatrix(),
                        )
                    result.add(transformed to primitive.materialIndex)
                }
            }
            for (child in node.children) visit(child, world)
        }
        for (root in sceneRoots) visit(root, Transform.IDENTITY)
        return result
    }
}

public object GltfLoader {
    /** Parses a .gltf JSON document; external buffers come from [externalBuffers] by URI. */
    public fun parse(
        json: String,
        externalBuffers: Map<String, ByteArray> = emptyMap(),
    ): GltfDocument {
        val root = Json.parseObject(json)
        return buildDocument(root, null, externalBuffers)
    }

    /** Parses a binary GLB container (header + JSON chunk + BIN chunk). */
    public fun parseGlb(bytes: ByteArray): GltfDocument {
        if (bytes.size < 20) throw ImportException("GLB too small")
        val reader = BinaryReader(bytes)
        val magic = reader.readBytes(4).decodeToString()
        if (magic != "glTF") throw ImportException("not a GLB file (magic $magic)")
        val version = reader.readInt()
        if (version != 2) throw ImportException("unsupported GLB version $version")
        val totalLength = reader.readInt()
        if (totalLength > bytes.size) throw ImportException("GLB length exceeds data")
        var jsonText: String? = null
        var binaryChunk: ByteArray? = null
        while (reader.remaining >= 8) {
            val chunkLength = reader.readInt()
            val chunkType = reader.readBytes(4).decodeToString()
            if (chunkLength < 0 || chunkLength > reader.remaining) {
                throw ImportException("GLB chunk $chunkType overruns file")
            }
            val chunkData = reader.readBytes(chunkLength)
            when (chunkType) {
                "JSON" -> jsonText = chunkData.decodeToString()
                "BIN\u0000" -> binaryChunk = chunkData
                else -> Unit
            }
        }
        val json = jsonText ?: throw ImportException("GLB missing JSON chunk")
        return buildDocument(Json.parseObject(json), binaryChunk, emptyMap())
    }

    /** Writes a minimal GLB container around a glTF JSON document and binary buffer. */
    public fun writeGlb(
        json: String,
        binaryBuffer: ByteArray,
    ): ByteArray {
        val jsonBytes = json.encodeToByteArray()
        val jsonPadding = (4 - jsonBytes.size % 4) % 4
        val binPadding = (4 - binaryBuffer.size % 4) % 4
        val totalLength =
            12 + 8 + jsonBytes.size + jsonPadding +
                8 + binaryBuffer.size + binPadding
        val writer = dev.ma3d.assets.BinaryWriter()
        writer.writeBytes("glTF".encodeToByteArray())
        writer.writeInt(2)
        writer.writeInt(totalLength)
        writer.writeInt(jsonBytes.size + jsonPadding)
        writer.writeBytes("JSON".encodeToByteArray())
        writer.writeBytes(jsonBytes)
        repeat(jsonPadding) { writer.writeByte(' '.code) }
        writer.writeInt(binaryBuffer.size + binPadding)
        writer.writeBytes(byteArrayOf('B'.code.toByte(), 'I'.code.toByte(), 'N'.code.toByte(), 0))
        writer.writeBytes(binaryBuffer)
        repeat(binPadding) { writer.writeByte(0) }
        return writer.toByteArray()
    }

    private fun buildDocument(
        root: JsonValue.JsonObject,
        binaryChunk: ByteArray?,
        externalBuffers: Map<String, ByteArray>,
    ): GltfDocument {
        val asset = root.obj("asset") ?: throw ImportException("glTF missing asset object")
        val version =
            asset.string("version")
                ?: throw ImportException("glTF missing asset.version")
        if (!version.startsWith("2")) throw ImportException("unsupported glTF version $version")

        val buffers = mutableListOf<ByteArray>()
        for (bufferValue in root.array("buffers") ?: emptyList()) {
            val buffer = bufferValue as JsonValue.JsonObject
            val byteLength = buffer.int("byteLength") ?: 0
            val uri = buffer.string("uri")
            val data =
                when {
                    uri == null ->
                        binaryChunk
                            ?: throw ImportException("glTF buffer without URI needs a GLB binary chunk")
                    uri.startsWith("data:") -> {
                        val comma = uri.indexOf(',')
                        if (comma < 0) throw ImportException("malformed glTF data URI")
                        try {
                            Encodings.base64Decode(uri.substring(comma + 1))
                        } catch (e: IllegalArgumentException) {
                            throw ImportException("glTF buffer is not valid base64: ${e.message}")
                        }
                    }
                    else ->
                        externalBuffers[uri]
                            ?: throw ImportException("glTF external buffer not supplied: $uri")
                }
            if (data.size < byteLength) {
                throw ImportException("glTF buffer shorter than declared byteLength")
            }
            buffers.add(data)
        }

        val bufferViews =
            (root.array("bufferViews") ?: emptyList()).map { value ->
                val view = value as JsonValue.JsonObject
                BufferView(
                    buffer = view.int("buffer") ?: 0,
                    byteOffset = view.int("byteOffset") ?: 0,
                    byteLength =
                        view.int("byteLength")
                            ?: throw ImportException("bufferView missing byteLength"),
                    byteStride = view.int("byteStride"),
                )
            }

        val accessors =
            (root.array("accessors") ?: emptyList()).map { value ->
                val accessor = value as JsonValue.JsonObject
                decodeAccessor(accessor, bufferViews, buffers)
            }

        val materials =
            (root.array("materials") ?: emptyList()).map { value ->
                val material = value as JsonValue.JsonObject
                val pbr = material.obj("pbrMetallicRoughness")
                val baseColor =
                    pbr?.array("baseColorFactor")?.map {
                        (it as JsonValue.JsonNumber).doubleValue.toFloat()
                    } ?: listOf(1f, 1f, 1f, 1f)
                val emissive =
                    material.array("emissiveFactor")?.map {
                        (it as JsonValue.JsonNumber).doubleValue.toFloat()
                    } ?: listOf(0f, 0f, 0f)
                GltfMaterial(
                    name = material.string("name") ?: "",
                    baseColorFactor = FloatArray(4) { baseColor.getOrElse(it) { 1f } },
                    metallicFactor = pbr?.double("metallicFactor")?.toFloat() ?: 1f,
                    roughnessFactor = pbr?.double("roughnessFactor")?.toFloat() ?: 1f,
                    emissiveFactor =
                        Vec3(
                            emissive.getOrElse(0) { 0f },
                            emissive.getOrElse(1) { 0f },
                            emissive.getOrElse(2) { 0f },
                        ),
                    alphaMode = material.string("alphaMode") ?: "OPAQUE",
                    doubleSided = material.boolean("doubleSided") ?: false,
                    baseColorTexture = pbr?.obj("baseColorTexture")?.int("index"),
                    normalTexture = material.obj("normalTexture")?.int("index"),
                )
            }

        val meshNames = mutableListOf<String>()
        val meshes =
            (root.array("meshes") ?: emptyList()).map { value ->
                val mesh = value as JsonValue.JsonObject
                meshNames.add(mesh.string("name") ?: "")
                (mesh.array("primitives") ?: emptyList()).map { primitiveValue ->
                    val primitive = primitiveValue as JsonValue.JsonObject
                    decodePrimitive(primitive, accessors)
                }
            }

        val nodes =
            (root.array("nodes") ?: emptyList()).map { value ->
                val node = value as JsonValue.JsonObject
                GltfNode(
                    name = node.string("name") ?: "",
                    transform = decodeNodeTransform(node),
                    meshIndex = node.int("mesh"),
                    skinIndex = node.int("skin"),
                    children =
                        (node.array("children") ?: emptyList()).map {
                            (it as JsonValue.JsonNumber).intValue
                        },
                    cameraIndex = node.int("camera"),
                )
            }

        val scenes = root.array("scenes") ?: emptyList()
        val sceneIndex = root.int("scene") ?: 0
        val sceneRoots =
            if (scenes.isNotEmpty()) {
                val scene = scenes.getOrNull(sceneIndex) as? JsonValue.JsonObject
                (scene?.array("nodes") ?: emptyList()).map {
                    (it as JsonValue.JsonNumber).intValue
                }
            } else {
                nodes.indices.filter { index ->
                    nodes.none { index in it.children }
                }
            }

        val animations =
            (root.array("animations") ?: emptyList()).map { value ->
                val animation = value as JsonValue.JsonObject
                GltfAnimation(
                    name = animation.string("name") ?: "",
                    channels =
                        (animation.array("channels") ?: emptyList()).map { channelValue ->
                            val channel = channelValue as JsonValue.JsonObject
                            val target = channel.obj("target")
                            GltfAnimationChannel(
                                samplerIndex = channel.int("sampler") ?: 0,
                                targetNode = target?.int("node"),
                                targetPath = target?.string("path") ?: "",
                            )
                        },
                    samplers =
                        (animation.array("samplers") ?: emptyList()).map { samplerValue ->
                            val sampler = samplerValue as JsonValue.JsonObject
                            GltfAnimationSampler(
                                inputAccessor = sampler.int("input") ?: 0,
                                outputAccessor = sampler.int("output") ?: 0,
                                interpolation = sampler.string("interpolation") ?: "LINEAR",
                            )
                        },
                )
            }

        return GltfDocument(
            assetVersion = version,
            meshes = meshes,
            meshNames = meshNames,
            nodes = nodes,
            sceneRoots = sceneRoots,
            materials = materials,
            animations = animations,
            imageCount = (root.array("images") ?: emptyList()).size,
            textureCount = (root.array("textures") ?: emptyList()).size,
            skinCount = (root.array("skins") ?: emptyList()).size,
            cameraCount = (root.array("cameras") ?: emptyList()).size,
            accessorData = accessors,
        )
    }

    private data class BufferView(
        val buffer: Int,
        val byteOffset: Int,
        val byteLength: Int,
        val byteStride: Int?,
    )

    private fun decodeAccessor(
        accessor: JsonValue.JsonObject,
        bufferViews: List<BufferView>,
        buffers: List<ByteArray>,
    ): GltfDocument.AccessorData {
        val componentType =
            accessor.int("componentType")
                ?: throw ImportException("accessor missing componentType")
        val count = accessor.int("count") ?: throw ImportException("accessor missing count")
        val type = accessor.string("type") ?: throw ImportException("accessor missing type")
        val normalized = accessor.boolean("normalized") ?: false
        val components =
            when (type) {
                "SCALAR" -> 1
                "VEC2" -> 2
                "VEC3" -> 3
                "VEC4", "MAT2" -> 4
                "MAT3" -> 9
                "MAT4" -> 16
                else -> throw ImportException("unknown accessor type $type")
            }
        val componentSize =
            when (componentType) {
                5120, 5121 -> 1
                5122, 5123 -> 2
                5125, 5126 -> 4
                else -> throw ImportException("unknown accessor componentType $componentType")
            }
        val values = DoubleArray(count * components)
        val bufferViewIndex = accessor.int("bufferView")
        if (bufferViewIndex != null) {
            val view =
                bufferViews.getOrNull(bufferViewIndex)
                    ?: throw ImportException("accessor bufferView $bufferViewIndex out of range")
            val buffer =
                buffers.getOrNull(view.buffer)
                    ?: throw ImportException("bufferView buffer ${view.buffer} out of range")
            val accessorOffset = accessor.int("byteOffset") ?: 0
            val stride = view.byteStride ?: (componentSize * components)
            val start = view.byteOffset + accessorOffset
            for (element in 0 until count) {
                for (component in 0 until components) {
                    val offset = start + element * stride + component * componentSize
                    if (offset + componentSize > buffer.size) {
                        throw ImportException("accessor data overruns buffer")
                    }
                    values[element * components + component] =
                        readComponent(
                            buffer,
                            offset,
                            componentType,
                            normalized,
                        )
                }
            }
        }
        val sparse = accessor.obj("sparse")
        if (sparse != null) {
            val sparseCount = sparse.int("count") ?: 0
            val indicesObject =
                sparse.obj("indices")
                    ?: throw ImportException("sparse accessor missing indices")
            val valuesObject =
                sparse.obj("values")
                    ?: throw ImportException("sparse accessor missing values")
            val indicesView = bufferViews[indicesObject.int("bufferView") ?: 0]
            val valuesView = bufferViews[valuesObject.int("bufferView") ?: 0]
            val indicesBuffer = buffers[indicesView.buffer]
            val valuesBuffer = buffers[valuesView.buffer]
            val indexComponentType = indicesObject.int("componentType") ?: 5123
            val indexSize =
                when (indexComponentType) {
                    5121 -> 1
                    5123 -> 2
                    5125 -> 4
                    else -> throw ImportException("bad sparse index componentType")
                }
            for (i in 0 until sparseCount) {
                val indexOffset =
                    indicesView.byteOffset +
                        (indicesObject.int("byteOffset") ?: 0) + i * indexSize
                val elementIndex =
                    readComponent(
                        indicesBuffer,
                        indexOffset,
                        indexComponentType,
                        false,
                    ).toInt()
                for (component in 0 until components) {
                    val valueOffset =
                        valuesView.byteOffset +
                            (valuesObject.int("byteOffset") ?: 0) +
                            (i * components + component) * componentSize
                    values[elementIndex * components + component] =
                        readComponent(
                            valuesBuffer,
                            valueOffset,
                            componentType,
                            normalized,
                        )
                }
            }
        }
        return GltfDocument.AccessorData(componentType, count, type, normalized, values)
    }

    private fun readComponent(
        buffer: ByteArray,
        offset: Int,
        componentType: Int,
        normalized: Boolean,
    ): Double {
        val reader = BinaryReader(buffer, offset)
        val raw =
            when (componentType) {
                5120 -> reader.readSignedByte().toDouble()
                5121 -> reader.readByte().toDouble()
                5122 -> reader.readSignedShort().toDouble()
                5123 -> reader.readShort().toDouble()
                5125 -> (reader.readInt().toLong() and 0xFFFFFFFFL).toDouble()
                5126 -> reader.readFloat().toDouble()
                else -> throw ImportException("unknown componentType $componentType")
            }
        if (!normalized) return raw
        return when (componentType) {
            5120 -> maxOf(raw / 127.0, -1.0)
            5121 -> raw / 255.0
            5122 -> maxOf(raw / 32767.0, -1.0)
            5123 -> raw / 65535.0
            else -> raw
        }
    }

    private fun decodePrimitive(
        primitive: JsonValue.JsonObject,
        accessors: List<GltfDocument.AccessorData>,
    ): GltfPrimitive {
        val attributes =
            primitive.obj("attributes")
                ?: throw ImportException("glTF primitive missing attributes")
        val positionAccessorIndex =
            attributes.int("POSITION")
                ?: throw ImportException("glTF primitive missing POSITION")
        val positionAccessor = accessors[positionAccessorIndex]
        val positions = List(positionAccessor.count) { positionAccessor.vec3At(it) }
        val normals =
            attributes.int("NORMAL")?.let { accessorIndex ->
                val accessor = accessors[accessorIndex]
                List(accessor.count) { accessor.vec3At(it) }
            } ?: MeshOps.computeSmoothNormals(
                positions,
                decodeIndices(primitive, accessors, positions.size),
            )
        val uvs =
            attributes.int("TEXCOORD_0")?.let { accessorIndex ->
                val accessor = accessors[accessorIndex]
                List(accessor.count) {
                    Vec2(accessor.doubleAt(it, 0).toFloat(), accessor.doubleAt(it, 1).toFloat())
                }
            } ?: emptyList()
        val colors =
            attributes.int("COLOR_0")?.let { accessorIndex ->
                val accessor = accessors[accessorIndex]
                List(accessor.count) { element ->
                    val r = (accessor.doubleAt(element, 0) * 255).toInt().coerceIn(0, 255)
                    val g = (accessor.doubleAt(element, 1) * 255).toInt().coerceIn(0, 255)
                    val b = (accessor.doubleAt(element, 2) * 255).toInt().coerceIn(0, 255)
                    val a =
                        if (accessor.componentsPerElement > 3) {
                            (accessor.doubleAt(element, 3) * 255).toInt().coerceIn(0, 255)
                        } else {
                            255
                        }
                    (a shl 24) or (r shl 16) or (g shl 8) or b
                }
            } ?: emptyList()
        val mode = primitive.int("mode") ?: 4
        val rawIndices = decodeIndices(primitive, accessors, positions.size)
        val indices =
            when (mode) {
                4 -> rawIndices
                5 -> {
                    val result = mutableListOf<Int>()
                    for (i in 0 until rawIndices.size - 2) {
                        if (i % 2 == 0) {
                            result.addAll(listOf(rawIndices[i], rawIndices[i + 1], rawIndices[i + 2]))
                        } else {
                            result.addAll(listOf(rawIndices[i + 1], rawIndices[i], rawIndices[i + 2]))
                        }
                    }
                    result
                }
                6 -> {
                    val result = mutableListOf<Int>()
                    for (i in 1 until rawIndices.size - 1) {
                        result.addAll(listOf(rawIndices[0], rawIndices[i], rawIndices[i + 1]))
                    }
                    result
                }
                else -> throw ImportException("unsupported glTF primitive mode $mode")
            }
        return GltfPrimitive(
            mesh = AttributedMesh(positions, indices, normals, uvs, colors),
            materialIndex = primitive.int("material"),
            mode = mode,
        )
    }

    private fun decodeIndices(
        primitive: JsonValue.JsonObject,
        accessors: List<GltfDocument.AccessorData>,
        vertexCount: Int,
    ): List<Int> {
        val indicesAccessorIndex =
            primitive.int("indices")
                ?: return (0 until vertexCount).toList()
        val accessor = accessors[indicesAccessorIndex]
        return List(accessor.count) { accessor.doubleAt(it, 0).toInt() }
    }

    private fun decodeNodeTransform(node: JsonValue.JsonObject): Transform {
        val matrix = node.array("matrix")
        if (matrix != null) {
            val values = matrix.map { (it as JsonValue.JsonNumber).doubleValue.toFloat() }
            if (values.size != 16) throw ImportException("glTF node matrix must have 16 elements")
            val mat4 =
                dev.ma3d.math.Mat4.of(
                    FloatArray(16) { index ->
                        val row = index / 4
                        val col = index % 4
                        values[col * 4 + row]
                    },
                )
            return dev.ma3d.math.Mat4Ops
                .decompose(mat4)
        }
        val translation =
            node.array("translation")?.map {
                (it as JsonValue.JsonNumber).doubleValue.toFloat()
            } ?: listOf(0f, 0f, 0f)
        val rotation =
            node.array("rotation")?.map {
                (it as JsonValue.JsonNumber).doubleValue.toFloat()
            } ?: listOf(0f, 0f, 0f, 1f)
        val scale =
            node.array("scale")?.map {
                (it as JsonValue.JsonNumber).doubleValue.toFloat()
            } ?: listOf(1f, 1f, 1f)
        return Transform(
            position =
                Vec3(
                    translation.getOrElse(0) { 0f },
                    translation.getOrElse(1) { 0f },
                    translation.getOrElse(2) { 0f },
                ),
            rotation =
                Quat(
                    rotation.getOrElse(0) { 0f },
                    rotation.getOrElse(1) { 0f },
                    rotation.getOrElse(2) { 0f },
                    rotation.getOrElse(3) { 1f },
                ).normalized(),
            scale =
                Vec3(
                    scale.getOrElse(0) { 1f },
                    scale.getOrElse(1) { 1f },
                    scale.getOrElse(2) { 1f },
                ),
        )
    }
}

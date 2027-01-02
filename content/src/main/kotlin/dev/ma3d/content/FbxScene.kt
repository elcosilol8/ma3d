package dev.ma3d.content

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Scene-level FBX extraction on top of the binary node parser:
 * the model hierarchy with world transforms, geometry with
 * layered normals/UVs/materials, materials with texture links,
 * and animation stacks sampled to TRS overrides.
 *
 * This mirrors what DCC exporters (Blender, Maya) actually write:
 * objects under `Objects` identified by numeric ids, hierarchy
 * and attachments expressed as `Connections` (OO = object to
 * object, OP = object to property), transforms and material
 * parameters in `Properties70`, geometry layers with
 * MappingInformationType / ReferenceInformationType pairs, and
 * animation as AnimationStack -> AnimationLayer ->
 * AnimationCurveNode (per TRS channel group) -> AnimationCurve
 * (per component), with key times in FBX time units
 * (1/46186158000 s).
 *
 * [FbxDccFixture] builds Blender-shaped documents through
 * [FbxBinaryWriter] so the extractor is tested against the same
 * structures real exporters emit, round-tripped through the
 * binary format. No DCC tool was available in the build
 * environment to produce a reference file, so fixture fidelity
 * is structural, not byte-level.
 */
public enum class FbxRotationOrder { XYZ, XZY, YXZ, YZX, ZXY, ZYX }

public class FbxTransform(
    public val translation: Vec3 = Vec3.ZERO,
    public val rotationEulerDegrees: Vec3 = Vec3.ZERO,
    public val scaling: Vec3 = Vec3.ONE,
    public val preRotationDegrees: Vec3 = Vec3.ZERO,
    public val postRotationDegrees: Vec3 = Vec3.ZERO,
    public val rotationOrder: FbxRotationOrder = FbxRotationOrder.XYZ,
) {
    /** Local matrix: T * Rpre * R * Rpost * S (FBX convention). */
    public fun toMatrix(): Mat4 {
        var matrix = Mat4.translation(translation)
        matrix *= eulerMatrix(preRotationDegrees, FbxRotationOrder.XYZ)
        matrix *= eulerMatrix(rotationEulerDegrees, rotationOrder)
        matrix *= eulerMatrix(postRotationDegrees, FbxRotationOrder.XYZ)
        matrix *=
            Mat4.of(
                floatArrayOf(
                    scaling.x,
                    0f,
                    0f,
                    0f,
                    0f,
                    scaling.y,
                    0f,
                    0f,
                    0f,
                    0f,
                    scaling.z,
                    0f,
                    0f,
                    0f,
                    0f,
                    1f,
                ),
            )
        return matrix
    }

    public companion object {
        public fun eulerMatrix(
            degrees: Vec3,
            order: FbxRotationOrder,
        ): Mat4 {
            val rx = axisRotation(0, degrees.x)
            val ry = axisRotation(1, degrees.y)
            val rz = axisRotation(2, degrees.z)
            return when (order) {
                FbxRotationOrder.XYZ -> rz * ry * rx
                FbxRotationOrder.XZY -> ry * rz * rx
                FbxRotationOrder.YXZ -> rz * rx * ry
                FbxRotationOrder.YZX -> rx * rz * ry
                FbxRotationOrder.ZXY -> ry * rx * rz
                FbxRotationOrder.ZYX -> rx * ry * rz
            }
        }

        private fun axisRotation(
            axis: Int,
            degrees: Float,
        ): Mat4 {
            val radians = degrees * PI.toFloat() / 180f
            val c = cos(radians)
            val s = sin(radians)
            val elements = FloatArray(16)
            elements[15] = 1f
            when (axis) {
                0 -> {
                    elements[0] = 1f
                    elements[5] = c
                    elements[6] = -s
                    elements[9] = s
                    elements[10] = c
                }
                1 -> {
                    elements[0] = c
                    elements[2] = s
                    elements[5] = 1f
                    elements[8] = -s
                    elements[10] = c
                }
                else -> {
                    elements[0] = c
                    elements[1] = -s
                    elements[4] = s
                    elements[5] = c
                    elements[10] = 1f
                }
            }
            return Mat4.of(elements)
        }
    }
}

public class FbxSceneNode(
    public val id: Long,
    public val name: String,
    public val className: String,
    public val transform: FbxTransform,
    public val parentId: Long?,
    public val geometryId: Long?,
    public val materialIds: List<Long>,
    public val properties: Map<String, List<Any>>,
) {
    public var worldMatrix: Mat4 = Mat4.IDENTITY
        internal set

    public val worldPosition: Vec3
        get() = Vec3(worldMatrix[0, 3], worldMatrix[1, 3], worldMatrix[2, 3])
}

public class FbxMaterial(
    public val id: Long,
    public val name: String,
    public val diffuseColor: Vec3,
    public val specularColor: Vec3,
    public val emissiveColor: Vec3,
    public val shininess: Double,
    public val opacity: Double,
    public val diffuseTextureId: Long?,
    public val properties: Map<String, List<Any>>,
)

public class FbxTextureInfo(
    public val id: Long,
    public val name: String,
    public val fileName: String,
    public val relativeFileName: String,
)

public class FbxGeometryData(
    public val id: Long,
    public val name: String,
    /** Control points, before any node transform. */
    public val positions: List<Vec3>,
    /** Polygons as control-point index lists (fan-triangulatable). */
    public val polygons: List<IntArray>,
    /** Per-corner normals after layer mapping resolution, or empty. */
    public val cornerNormals: List<Vec3>,
    /** Per-corner UVs (u, v) after layer mapping resolution, or empty. */
    public val cornerUvs: List<Pair<Float, Float>>,
    /** Per-corner vertex colors, or empty. */
    public val cornerColors: List<Vec3>,
    /** Material slot per polygon, or empty when unassigned. */
    public val polygonMaterials: IntArray,
) {
    public val cornerCount: Int get() = polygons.sumOf { it.size }
    public val triangleCount: Int get() = polygons.sumOf { max(0, it.size - 2) }

    /**
     * Expands to an indexed triangle mesh with one vertex per
     * corner (the layout GPU upload wants when normals/UVs are
     * per-corner), applying [matrix] to positions.
     */
    public fun toMeshData(matrix: Mat4 = Mat4.IDENTITY): MeshData {
        val outPositions = mutableListOf<Vec3>()
        val outNormals = mutableListOf<Vec3>()
        val indices = mutableListOf<Int>()
        var cornerBase = 0
        for (polygon in polygons) {
            for (corner in polygon.indices) {
                outPositions += matrix.transformPoint(positions[polygon[corner]])
                if (cornerNormals.isNotEmpty()) {
                    outNormals += matrix.transformDirection(cornerNormals[cornerBase + corner])
                }
            }
            for (triangle in 1 until polygon.size - 1) {
                indices += cornerBase
                indices += cornerBase + triangle
                indices += cornerBase + triangle + 1
            }
            cornerBase += polygon.size
        }
        return MeshData(outPositions, indices, outNormals)
    }

    /** Triangle index ranges grouped by material slot. */
    public fun materialGroups(): Map<Int, IntRange> {
        if (polygonMaterials.isEmpty()) return mapOf(0 to (0 until triangleCount))
        val groups = LinkedHashMap<Int, MutableList<Int>>()
        var triangle = 0
        for ((polygonIndex, polygon) in polygons.withIndex()) {
            val slot = polygonMaterials.getOrElse(polygonIndex) { 0 }
            repeat(max(0, polygon.size - 2)) {
                groups.getOrPut(slot) { mutableListOf() } += triangle
                triangle++
            }
        }
        return groups.mapValues { (_, triangles) -> triangles.first()..triangles.last() }
    }
}

public class FbxAnimationCurve(
    public val timesSeconds: DoubleArray,
    public val values: FloatArray,
    public val defaultValue: Float,
) {
    /** Linear interpolation, clamped outside the key range. */
    public fun sample(timeSeconds: Double): Float {
        if (timesSeconds.isEmpty()) return defaultValue
        if (timeSeconds <= timesSeconds.first()) return values.first()
        if (timeSeconds >= timesSeconds.last()) return values.last()
        var low = 0
        var high = timesSeconds.size - 1
        while (high - low > 1) {
            val mid = (low + high) / 2
            if (timesSeconds[mid] <= timeSeconds) low = mid else high = mid
        }
        val span = timesSeconds[high] - timesSeconds[low]
        if (span <= 0.0) return values[high]
        val t = ((timeSeconds - timesSeconds[low]) / span).toFloat()
        return values[low] + (values[high] - values[low]) * t
    }
}

public class FbxAnimationChannel(
    public val modelId: Long,
    /** "Lcl Translation", "Lcl Rotation" or "Lcl Scaling". */
    public val property: String,
    public val curves: Map<String, FbxAnimationCurve>,
    public val defaults: Vec3,
) {
    public fun sample(timeSeconds: Double): Vec3 =
        Vec3(
            curves["d|X"]?.sample(timeSeconds) ?: defaults.x,
            curves["d|Y"]?.sample(timeSeconds) ?: defaults.y,
            curves["d|Z"]?.sample(timeSeconds) ?: defaults.z,
        )
}

public class FbxAnimationStack(
    public val id: Long,
    public val name: String,
    public val channels: List<FbxAnimationChannel>,
    public val startSeconds: Double,
    public val stopSeconds: Double,
) {
    /** Sampled TRS overrides per model id at [timeSeconds]. */
    public fun sample(timeSeconds: Double): Map<Long, FbxTransform> {
        val byModel = channels.groupBy { it.modelId }
        return byModel.mapValues { (_, modelChannels) ->
            var translation = Vec3.ZERO
            var rotation = Vec3.ZERO
            var scaling = Vec3.ONE
            for (channel in modelChannels) {
                when (channel.property) {
                    "Lcl Translation" -> translation = channel.sample(timeSeconds)
                    "Lcl Rotation" -> rotation = channel.sample(timeSeconds)
                    "Lcl Scaling" -> scaling = channel.sample(timeSeconds)
                }
            }
            FbxTransform(translation, rotation, scaling)
        }
    }
}

public class FbxScene(
    public val nodes: List<FbxSceneNode>,
    public val geometries: Map<Long, FbxGeometryData>,
    public val materials: Map<Long, FbxMaterial>,
    public val textures: Map<Long, FbxTextureInfo>,
    public val animations: List<FbxAnimationStack>,
    public val creator: String,
    public val unitScaleFactor: Double,
    public val upAxis: Int,
) {
    public fun node(name: String): FbxSceneNode? = nodes.firstOrNull { it.name == name }

    public fun roots(): List<FbxSceneNode> = nodes.filter { it.parentId == null || it.parentId == 0L }

    public fun childrenOf(id: Long): List<FbxSceneNode> = nodes.filter { it.parentId == id }

    /** Depth-first node list with world matrices already resolved. */
    public fun describe(): String {
        val builder = StringBuilder()
        builder.append("FBX scene by $creator: ${nodes.size} models, ${geometries.size} geometries, ")
        builder.append("${materials.size} materials, ${animations.size} animation stacks\n")

        fun visit(
            node: FbxSceneNode,
            depth: Int,
        ) {
            builder.append("  ".repeat(depth))
            builder.append("${node.name} (${node.className}) at ${node.worldPosition}")
            node.geometryId?.let { builder.append(" geometry=$it") }
            if (node.materialIds.isNotEmpty()) builder.append(" materials=${node.materialIds}")
            builder.append('\n')
            for (child in childrenOf(node.id)) visit(child, depth + 1)
        }
        for (root in roots()) visit(root, 0)
        return builder.toString()
    }
}

public object FbxSceneImporter {
    /** FBX time units per second. */
    public const val FBX_TIME_PER_SECOND: Double = 46186158000.0

    public fun parse(bytes: ByteArray): FbxScene {
        val document = FbxBinaryImporter.parse(bytes)
        return extract(document)
    }

    public fun extract(document: FbxBinaryDocument): FbxScene {
        val root = document.root
        val objects = root.child("Objects")?.children ?: emptyList()
        val connections = document.connections
        val byId = objects.associateBy { objectId(it) }

        val globalSettings = root.child("GlobalSettings")
        val globalProperties = globalSettings?.let { properties70(it) } ?: emptyMap()
        val unitScale = globalProperties["UnitScaleFactor"]?.firstOrNull()?.let { asDouble(it) } ?: 1.0
        val upAxis = globalProperties["UpAxis"]?.firstOrNull()?.let { asDouble(it).toInt() } ?: 1

        val geometries = LinkedHashMap<Long, FbxGeometryData>()
        val materials = LinkedHashMap<Long, FbxMaterial>()
        val textures = LinkedHashMap<Long, FbxTextureInfo>()
        for (node in objects) {
            when (node.name) {
                "Geometry" -> geometries[objectId(node)] = extractGeometry(node)
                "Texture" -> textures[objectId(node)] = extractTexture(node)
            }
        }
        for (node in objects) {
            if (node.name == "Material") {
                materials[objectId(node)] = extractMaterial(node, connections)
            }
        }

        val nodes = mutableListOf<FbxSceneNode>()
        for (node in objects) {
            if (node.name != "Model") continue
            val id = objectId(node)
            val properties = properties70(node)
            val parent =
                connections
                    .firstOrNull {
                        it.type == "OO" && it.childId == id && byId[it.parentId]?.name == "Model"
                    }?.parentId
            val geometryId =
                connections
                    .firstOrNull {
                        it.type == "OO" && it.parentId == id && byId[it.childId]?.name == "Geometry"
                    }?.childId
            val materialIds =
                connections
                    .filter { it.type == "OO" && it.parentId == id && byId[it.childId]?.name == "Material" }
                    .map { it.childId }
            nodes +=
                FbxSceneNode(
                    id = id,
                    name = objectName(node),
                    className = node.properties.getOrNull(2)?.asString() ?: "",
                    transform = extractTransform(properties),
                    parentId = parent,
                    geometryId = geometryId,
                    materialIds = materialIds,
                    properties = properties,
                )
        }
        resolveWorldMatrices(nodes)
        val animations = extractAnimations(objects, byId, connections, nodes)
        return FbxScene(
            nodes = nodes,
            geometries = geometries,
            materials = materials,
            textures = textures,
            animations = animations,
            creator = document.creator,
            unitScaleFactor = unitScale,
            upAxis = upAxis,
        )
    }

    private fun resolveWorldMatrices(nodes: List<FbxSceneNode>) {
        val byId = nodes.associateBy { it.id }
        val resolved = HashSet<Long>()

        fun resolve(
            node: FbxSceneNode,
            depth: Int,
        ) {
            if (node.id in resolved) return
            if (depth > 512) throw ImportException("FBX model hierarchy cycle at '${node.name}'")
            val parent = node.parentId?.let { byId[it] }
            if (parent != null) {
                resolve(parent, depth + 1)
                node.worldMatrix = parent.worldMatrix * node.transform.toMatrix()
            } else {
                node.worldMatrix = node.transform.toMatrix()
            }
            resolved += node.id
        }
        for (node in nodes) resolve(node, 0)
    }

    private fun extractTransform(properties: Map<String, List<Any>>): FbxTransform {
        fun vec3(
            name: String,
            fallback: Vec3,
        ): Vec3 {
            val values = properties[name] ?: return fallback
            if (values.size < 3) return fallback
            return Vec3(asDouble(values[0]).toFloat(), asDouble(values[1]).toFloat(), asDouble(values[2]).toFloat())
        }
        val orderIndex = properties["RotationOrder"]?.firstOrNull()?.let { asDouble(it).toInt() } ?: 0
        return FbxTransform(
            translation = vec3("Lcl Translation", Vec3.ZERO),
            rotationEulerDegrees = vec3("Lcl Rotation", Vec3.ZERO),
            scaling = vec3("Lcl Scaling", Vec3.ONE),
            preRotationDegrees = vec3("PreRotation", Vec3.ZERO),
            postRotationDegrees = vec3("PostRotation", Vec3.ZERO),
            rotationOrder = FbxRotationOrder.entries.getOrElse(orderIndex) { FbxRotationOrder.XYZ },
        )
    }

    private fun extractGeometry(node: FbxBinaryNode): FbxGeometryData {
        val vertices = node.child("Vertices")?.doubleArrayProperty() ?: DoubleArray(0)
        val positions =
            (0 until vertices.size / 3).map {
                Vec3(vertices[it * 3].toFloat(), vertices[it * 3 + 1].toFloat(), vertices[it * 3 + 2].toFloat())
            }
        val polygonIndices = node.child("PolygonVertexIndex")?.intArrayProperty() ?: IntArray(0)
        val polygons = mutableListOf<IntArray>()
        var current = mutableListOf<Int>()
        for (raw in polygonIndices) {
            if (raw < 0) {
                current += raw.inv()
                polygons += current.toIntArray()
                current = mutableListOf()
            } else {
                current += raw
            }
        }
        if (current.isNotEmpty()) polygons += current.toIntArray()
        val cornerCount = polygons.sumOf { it.size }
        val cornerControlPoints = IntArray(cornerCount)
        var cursor = 0
        for (polygon in polygons) {
            for (index in polygon) cornerControlPoints[cursor++] = index
        }

        fun layerVec3(
            layerName: String,
            dataName: String,
            indexName: String,
        ): List<Vec3> {
            val layer = node.child(layerName) ?: return emptyList()
            val data = layer.child(dataName)?.doubleArrayProperty() ?: return emptyList()
            val resolved = resolveLayer(layer, data.size / 3, polygons, cornerControlPoints, indexName)
            return resolved.map { element ->
                Vec3(
                    data[element * 3].toFloat(),
                    data[element * 3 + 1].toFloat(),
                    data[element * 3 + 2].toFloat(),
                )
            }
        }
        val normals = layerVec3("LayerElementNormal", "Normals", "NormalsIndex")
        val colors = layerVec3("LayerElementColor", "Colors", "ColorIndex")
        val uvs = mutableListOf<Pair<Float, Float>>()
        node.child("LayerElementUV")?.let { layer ->
            val data = layer.child("UV")?.doubleArrayProperty() ?: DoubleArray(0)
            val resolved = resolveLayer(layer, data.size / 2, polygons, cornerControlPoints, "UVIndex")
            for (element in resolved) {
                uvs += data[element * 2].toFloat() to data[element * 2 + 1].toFloat()
            }
        }
        var polygonMaterials = IntArray(0)
        node.child("LayerElementMaterial")?.let { layer ->
            val data = layer.child("Materials")?.intArrayProperty() ?: IntArray(0)
            val mapping =
                layer
                    .child("MappingInformationType")
                    ?.properties
                    ?.firstOrNull()
                    ?.asString() ?: "ByPolygon"
            polygonMaterials =
                when (mapping) {
                    "AllSame" -> IntArray(polygons.size) { data.firstOrNull() ?: 0 }
                    else -> IntArray(polygons.size) { data.getOrElse(it) { 0 } }
                }
        }
        return FbxGeometryData(
            id = objectId(node),
            name = objectName(node),
            positions = positions,
            polygons = polygons,
            cornerNormals = normals,
            cornerUvs = uvs,
            cornerColors = colors,
            polygonMaterials = polygonMaterials,
        )
    }

    /**
     * Resolves a geometry layer to one element index per corner,
     * honouring MappingInformationType (ByPolygonVertex, ByVertex /
     * ByVertice, ByPolygon, AllSame) and ReferenceInformationType
     * (Direct, IndexToDirect).
     */
    private fun resolveLayer(
        layer: FbxBinaryNode,
        elementCount: Int,
        polygons: List<IntArray>,
        cornerControlPoints: IntArray,
        indexName: String,
    ): IntArray {
        val mapping =
            layer
                .child("MappingInformationType")
                ?.properties
                ?.firstOrNull()
                ?.asString() ?: "ByPolygonVertex"
        val reference =
            layer
                .child("ReferenceInformationType")
                ?.properties
                ?.firstOrNull()
                ?.asString() ?: "Direct"
        val indices =
            if (reference == "IndexToDirect") {
                layer.child(indexName)?.intArrayProperty() ?: IntArray(0)
            } else {
                IntArray(0)
            }

        fun dereference(raw: Int): Int {
            val element = if (reference == "IndexToDirect") indices.getOrElse(raw) { 0 } else raw
            return element.coerceIn(0, max(0, elementCount - 1))
        }
        val out = IntArray(cornerControlPoints.size)
        when (mapping) {
            "ByVertex", "ByVertice" -> {
                for (corner in out.indices) out[corner] = dereference(cornerControlPoints[corner])
            }
            "ByPolygon" -> {
                var corner = 0
                for ((polygonIndex, polygon) in polygons.withIndex()) {
                    repeat(polygon.size) { out[corner++] = dereference(polygonIndex) }
                }
            }
            "AllSame" -> out.fill(dereference(0))
            else -> {
                // ByPolygonVertex (and anything unknown): one
                // element or index per corner, in corner order.
                for (corner in out.indices) out[corner] = dereference(corner)
            }
        }
        return out
    }

    private fun extractMaterial(
        node: FbxBinaryNode,
        connections: List<FbxConnection>,
    ): FbxMaterial {
        val properties = properties70(node)

        fun color(
            name: String,
            fallback: Vec3,
        ): Vec3 {
            val values = properties[name] ?: return fallback
            if (values.size < 3) return fallback
            return Vec3(asDouble(values[0]).toFloat(), asDouble(values[1]).toFloat(), asDouble(values[2]).toFloat())
        }

        fun scalar(
            name: String,
            fallback: Double,
        ): Double = properties[name]?.firstOrNull()?.let { asDouble(it) } ?: fallback
        val id = objectId(node)
        val diffuseTexture =
            connections
                .firstOrNull {
                    it.type == "OP" && it.parentId == id && it.property == "DiffuseColor"
                }?.childId
        return FbxMaterial(
            id = id,
            name = objectName(node),
            diffuseColor = color("DiffuseColor", Vec3(0.8f, 0.8f, 0.8f)),
            specularColor = color("SpecularColor", Vec3.ZERO),
            emissiveColor = color("EmissiveColor", Vec3.ZERO),
            shininess = scalar("ShininessExponent", scalar("Shininess", 0.0)),
            opacity = scalar("Opacity", 1.0),
            diffuseTextureId = diffuseTexture,
            properties = properties,
        )
    }

    private fun extractTexture(node: FbxBinaryNode): FbxTextureInfo {
        val properties = properties70(node)

        fun stringProperty(name: String): String =
            node
                .child(name)
                ?.properties
                ?.firstOrNull()
                ?.asString()
                ?: properties[name]?.firstOrNull()?.toString()
                ?: ""
        return FbxTextureInfo(
            id = objectId(node),
            name = objectName(node),
            fileName = stringProperty("FileName"),
            relativeFileName = stringProperty("RelativeFilename"),
        )
    }

    @Suppress("CyclomaticComplexMethod") // animation graph walk with named fallbacks
    private fun extractAnimations(
        objects: List<FbxBinaryNode>,
        byId: Map<Long, FbxBinaryNode>,
        connections: List<FbxConnection>,
        models: List<FbxSceneNode>,
    ): List<FbxAnimationStack> {
        val modelById = models.associateBy { it.id }
        val stacks = mutableListOf<FbxAnimationStack>()
        for (stackNode in objects.filter { it.name == "AnimationStack" }) {
            val stackId = objectId(stackNode)
            val layerIds =
                connections
                    .filter { it.type == "OO" && it.parentId == stackId && byId[it.childId]?.name == "AnimationLayer" }
                    .map { it.childId }
            val channels = mutableListOf<FbxAnimationChannel>()
            var start = Double.POSITIVE_INFINITY
            var stop = Double.NEGATIVE_INFINITY
            for (layerId in layerIds) {
                val curveNodeIds =
                    connections
                        .filter {
                            it.type == "OO" && it.parentId == layerId && byId[it.childId]?.name == "AnimationCurveNode"
                        }.map { it.childId }
                for (curveNodeId in curveNodeIds) {
                    val curveNode = byId[curveNodeId] ?: continue
                    val target =
                        connections.firstOrNull {
                            it.type == "OP" && it.childId == curveNodeId && modelById.containsKey(it.parentId)
                        } ?: continue
                    val property = target.property ?: continue
                    val model = modelById.getValue(target.parentId)
                    val defaults =
                        when (property) {
                            "Lcl Translation" -> model.transform.translation
                            "Lcl Rotation" -> model.transform.rotationEulerDegrees
                            "Lcl Scaling" -> model.transform.scaling
                            else -> Vec3.ZERO
                        }
                    val curves = LinkedHashMap<String, FbxAnimationCurve>()
                    val curveConnections =
                        connections.filter {
                            it.type == "OP" && it.parentId == curveNodeId && byId[it.childId]?.name == "AnimationCurve"
                        }
                    for (connection in curveConnections) {
                        val curveNodeObject = byId[connection.childId] ?: continue
                        val curve = extractCurve(curveNodeObject)
                        curves[connection.property ?: "d|X"] = curve
                        if (curve.timesSeconds.isNotEmpty()) {
                            start = min(start, curve.timesSeconds.first())
                            stop = max(stop, curve.timesSeconds.last())
                        }
                    }
                    if (curves.isNotEmpty()) {
                        channels += FbxAnimationChannel(target.parentId, property, curves, defaults)
                    }
                }
            }
            stacks +=
                FbxAnimationStack(
                    id = stackId,
                    name = objectName(stackNode),
                    channels = channels,
                    startSeconds = if (start.isFinite()) start else 0.0,
                    stopSeconds = if (stop.isFinite()) stop else 0.0,
                )
        }
        return stacks
    }

    private fun extractCurve(node: FbxBinaryNode): FbxAnimationCurve {
        val keyTimes = node.child("KeyTime")?.longArrayProperty() ?: LongArray(0)
        val keyValues = node.child("KeyValueFloat")?.doubleArrayProperty() ?: DoubleArray(0)
        val count = min(keyTimes.size, keyValues.size)
        val default = properties70(node)["Default"]?.firstOrNull()?.let { asDouble(it).toFloat() } ?: 0f
        return FbxAnimationCurve(
            timesSeconds = DoubleArray(count) { keyTimes[it] / FBX_TIME_PER_SECOND },
            values = FloatArray(count) { keyValues[it].toFloat() },
            defaultValue = default,
        )
    }

    internal fun objectId(node: FbxBinaryNode): Long =
        node.properties.firstOrNull()?.let {
            try {
                it.asLong()
            } catch (e: ImportException) {
                0L
            }
        } ?: 0L

    internal fun objectName(node: FbxBinaryNode): String {
        val raw = node.properties.getOrNull(1)?.asString() ?: return node.name
        // Binary FBX stores "Name\0\1Class"; ASCII-derived trees
        // use "Class::Name". Accept both.
        val beforeNul = raw.substringBefore('\u0000')
        return if ("::" in beforeNul) beforeNul.substringAfter("::") else beforeNul
    }

    /** Properties70 as name -> value list (values after the 4 header fields). */
    internal fun properties70(node: FbxBinaryNode): Map<String, List<Any>> {
        val propertiesNode = node.child("Properties70") ?: return emptyMap()
        val out = LinkedHashMap<String, List<Any>>()
        for (property in propertiesNode.childrenNamed("P")) {
            if (property.properties.size < 4) continue
            val name = property.properties[0].asString()
            out[name] = property.properties.drop(4).map { it.value }
        }
        return out
    }

    private fun asDouble(value: Any): Double =
        when (value) {
            is Number -> value.toDouble()
            is Boolean -> if (value) 1.0 else 0.0
            else -> value.toString().toDoubleOrNull() ?: 0.0
        }

    private fun FbxBinaryNode.longArrayProperty(): LongArray =
        properties.firstOrNull { it.type == 'l' || it.type == 'i' }?.asLongArray() ?: LongArray(0)
}

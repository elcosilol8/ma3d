package dev.ma3d.content

import dev.ma3d.math.Vec3
import kotlin.math.sqrt

/*
 * Additional importers: FBX ASCII, USD ASCII (USDA subset), SVG vector
 * shapes flattened to polylines, and BMFont bitmap-font metrics with text
 * layout. All parsers are strict about structure they claim to support and
 * report line numbers; unsupported constructs are skipped explicitly, not
 * silently misread. Binary FBX/USD crate are out of scope by design.
 */

/** One node of an FBX ASCII document: `Name: props { children }`. */
public class FbxNode(
    public val name: String,
    public val properties: List<String>,
    public val children: List<FbxNode>,
) {
    public fun child(name: String): FbxNode? = children.firstOrNull { it.name == name }

    public fun childrenNamed(name: String): List<FbxNode> = children.filter { it.name == name }

    public fun findAll(name: String): List<FbxNode> {
        val out = mutableListOf<FbxNode>()

        fun visit(node: FbxNode) {
            if (node.name == name) out.add(node)
            for (c in node.children) visit(c)
        }
        visit(this)
        return out
    }

    /** Numeric array payload of an `a: 1,2,3` child, or of this node's props. */
    public fun doubleArray(): DoubleArray {
        val source = child("a")?.properties ?: properties
        return source.flatMap { it.split(",") }.mapNotNull { it.trim().toDoubleOrNull() }.toDoubleArray()
    }

    public fun intArray(): IntArray {
        val source = child("a")?.properties ?: properties
        return source.flatMap { it.split(",") }.mapNotNull { it.trim().toIntOrNull() }.toIntArray()
    }
}

public data class FbxModelInfo(
    public val name: String,
    public val translation: Vec3,
    public val rotationEulerDegrees: Vec3,
    public val scaling: Vec3,
)

public class FbxDocument(
    public val root: FbxNode,
    public val meshes: List<MeshData>,
    public val models: List<FbxModelInfo>,
    public val materialNames: List<String>,
    public val textureFileNames: List<String>,
    public val creator: String,
    public val version: Int,
)

/**
 * FBX ASCII importer. Geometry: `Vertices`, `PolygonVertexIndex` (negative
 * index terminates a polygon, value is `~index`), optional `Normals` and
 * `UV` layers. Models read `Lcl Translation/Rotation/Scaling` from
 * `Properties70`. Animation curves and skinning are parsed structurally
 * (available via [FbxDocument.root]) but not baked.
 */
public object FbxAsciiImporter {
    public fun parse(text: String): FbxDocument {
        require(text.isNotBlank()) { "FBX document is empty" }
        val parser = FbxParser(text)
        val root = parser.parseDocument()
        val header = root.child("FBXHeaderExtension")
        val version =
            header
                ?.child("FBXVersion")
                ?.properties
                ?.firstOrNull()
                ?.trim()
                ?.toIntOrNull() ?: 0
        val creator =
            header
                ?.child("Creator")
                ?.properties
                ?.firstOrNull()
                ?.trim()
                ?.trim('"') ?: ""
        val objects = root.child("Objects")
        val meshes = mutableListOf<MeshData>()
        val models = mutableListOf<FbxModelInfo>()
        val materials = mutableListOf<String>()
        val textures = mutableListOf<String>()
        if (objects != null) {
            for (geometry in objects.childrenNamed("Geometry")) {
                meshes.add(parseGeometry(geometry))
            }
            for (model in objects.childrenNamed("Model")) {
                models.add(parseModel(model))
            }
            for (material in objects.childrenNamed("Material")) {
                objectName(material).takeIf { it.isNotEmpty() }?.let { materials.add(it) }
            }
            for (texture in objects.childrenNamed("Texture")) {
                texture
                    .child("FileName")
                    ?.properties
                    ?.firstOrNull()
                    ?.let { textures.add(it.trim().trim('"')) }
            }
        }
        return FbxDocument(root, meshes, models, materials, textures, creator, version)
    }

    private fun cleanName(raw: String): String =
        raw
            .trim()
            .trim('"')
            .substringAfter("::")
            .ifEmpty { raw.trim().trim('"') }

    /** FBX object header is `id, "Class::Name", "SubClass"`; pick the name. */
    private fun objectName(node: FbxNode): String {
        val named = node.properties.firstOrNull { "::" in it } ?: node.properties.firstOrNull() ?: return ""
        return cleanName(named)
    }

    private fun parseGeometry(geometry: FbxNode): MeshData {
        val verticesNode =
            geometry.child("Vertices")
                ?: throw ImportException("FBX Geometry '${geometry.properties.firstOrNull()}' has no Vertices")
        val verts = verticesNode.doubleArray()
        require(verts.size % 3 == 0) { "FBX Vertices count ${verts.size} is not a multiple of 3" }
        val positions =
            (0 until verts.size step 3).map {
                Vec3(verts[it].toFloat(), verts[it + 1].toFloat(), verts[it + 2].toFloat())
            }
        val polygonNode =
            geometry.child("PolygonVertexIndex")
                ?: throw ImportException("FBX Geometry has no PolygonVertexIndex")
        val polygon = polygonNode.intArray()
        val indices = mutableListOf<Int>()
        var face = mutableListOf<Int>()

        fun flushFace() {
            if (face.size >= 3) {
                for (i in 1 until face.size - 1) {
                    indices.add(face[0])
                    indices.add(face[i])
                    indices.add(face[i + 1])
                }
            }
            face = mutableListOf()
        }
        for (raw in polygon) {
            if (raw < 0) {
                face.add(raw.inv())
                flushFace()
            } else {
                face.add(raw)
            }
        }
        flushFace()
        for (index in indices) {
            require(index in positions.indices) { "FBX polygon index $index out of range (${positions.size} vertices)" }
        }
        val normals = parseNormals(geometry, positions.size)
        return MeshData(positions, indices, normals)
    }

    private fun parseNormals(
        geometry: FbxNode,
        vertexCount: Int,
    ): List<Vec3> {
        val layer = geometry.childrenNamed("LayerElementNormal").firstOrNull() ?: return emptyList()
        val data = layer.child("Normals")?.doubleArray() ?: return emptyList()
        if (data.size % 3 != 0) return emptyList()
        val normals =
            (0 until data.size step 3).map {
                Vec3(data[it].toFloat(), data[it + 1].toFloat(), data[it + 2].toFloat())
            }
        // Only per-vertex normals align with MeshData; per-polygon-vertex
        // layers are left to callers via the raw tree.
        return if (normals.size == vertexCount) normals else emptyList()
    }

    private fun parseModel(model: FbxNode): FbxModelInfo {
        val name = objectName(model).ifEmpty { "Model" }
        var translation = Vec3.ZERO
        var rotation = Vec3.ZERO
        var scaling = Vec3.ONE
        val props = model.child("Properties70")
        if (props != null) {
            for (p in props.childrenNamed("P")) {
                val values = p.properties.map { it.trim().trim('"') }
                if (values.size < 7) continue
                val vec =
                    Vec3(
                        values[4].toFloatOrNull() ?: 0f,
                        values[5].toFloatOrNull() ?: 0f,
                        values[6].toFloatOrNull() ?: 0f,
                    )
                when (values[0]) {
                    "Lcl Translation" -> translation = vec
                    "Lcl Rotation" -> rotation = vec
                    "Lcl Scaling" -> scaling = vec
                }
            }
        }
        return FbxModelInfo(name, translation, rotation, scaling)
    }
}

private class FbxParser(
    private val text: String,
) {
    private var pos: Int = 0
    private var line: Int = 1

    fun parseDocument(): FbxNode {
        val children = mutableListOf<FbxNode>()
        skipTrivia()
        while (pos < text.length) {
            children.add(parseNode())
            skipTrivia()
        }
        return FbxNode("", emptyList(), children)
    }

    private fun parseNode(): FbxNode {
        skipTrivia()
        val name = readName()
        skipTrivia()
        expect(':')
        val properties = mutableListOf<String>()
        // Properties run until '{' (children) or end of line.
        var current = StringBuilder()
        var inString = false
        while (pos < text.length) {
            val c = text[pos]
            when {
                inString -> {
                    current.append(c)
                    if (c == '"') inString = false
                    advance()
                }
                c == '"' -> {
                    inString = true
                    current.append(c)
                    advance()
                }
                c == '{' || c == '\n' -> break
                c == ',' -> {
                    properties.add(current.toString().trim())
                    current = StringBuilder()
                    advance()
                }
                else -> {
                    current.append(c)
                    advance()
                }
            }
        }
        if (current.isNotBlank()) properties.add(current.toString().trim())
        skipTrivia()
        val children = mutableListOf<FbxNode>()
        if (pos < text.length && text[pos] == '{') {
            advance()
            skipTrivia()
            while (pos < text.length && text[pos] != '}') {
                children.add(parseNode())
                skipTrivia()
            }
            expect('}')
        }
        return FbxNode(name, properties.filter { it.isNotEmpty() }, children)
    }

    private fun readName(): String {
        val start = pos
        while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '_')) advance()
        require(pos > start) { "FBX: expected node name at line $line" }
        return text.substring(start, pos)
    }

    private fun expect(c: Char) {
        require(pos < text.length && text[pos] == c) { "FBX: expected '$c' at line $line" }
        advance()
    }

    private fun advance() {
        if (pos < text.length && text[pos] == '\n') line++
        pos++
    }

    private fun skipTrivia() {
        var progressed = true
        while (progressed && pos < text.length) {
            progressed = false
            while (pos < text.length && text[pos].isWhitespace()) {
                advance()
                progressed = true
            }
            if (pos < text.length && text[pos] == ';') {
                while (pos < text.length && text[pos] != '\n') advance()
                progressed = true
            }
        }
    }
}

// ------------------------------------------------------------------- USDA

public data class UsdPrim(
    public val typeName: String,
    public val name: String,
    public val path: String,
    public val attributes: Map<String, String>,
    public val children: List<UsdPrim>,
) {
    public fun find(path: String): UsdPrim? {
        if (this.path == path) return this
        for (child in children) child.find(path)?.let { return it }
        return null
    }

    public fun walk(visitor: (UsdPrim) -> Unit) {
        visitor(this)
        for (child in children) child.walk(visitor)
    }

    public fun double3Attribute(name: String): Vec3? {
        val raw = attributes[name] ?: return null
        val nums = Regex("-?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?").findAll(raw).map { it.value.toFloat() }.toList()
        return if (nums.size >= 3) Vec3(nums[0], nums[1], nums[2]) else null
    }
}

public class UsdStage(
    public val rootPrims: List<UsdPrim>,
    public val defaultPrim: String,
    public val upAxis: String,
    public val metersPerUnit: Double,
) {
    public fun primAt(path: String): UsdPrim? {
        for (prim in rootPrims) prim.find(path)?.let { return it }
        return null
    }

    public fun primsOfType(typeName: String): List<UsdPrim> {
        val out = mutableListOf<UsdPrim>()
        for (prim in rootPrims) prim.walk { if (it.typeName == typeName) out.add(it) }
        return out
    }

    /** Extracts a Mesh prim (points + faceVertexIndices) as [MeshData]. */
    public fun meshAt(path: String): MeshData {
        val prim = primAt(path) ?: throw ImportException("USD prim not found: $path")
        require(prim.typeName == "Mesh") { "USD prim $path is ${prim.typeName}, not Mesh" }
        val pointsRaw = prim.attributes["points"] ?: throw ImportException("USD Mesh $path has no points")
        val tuples =
            Regex("\\(([^)]*)\\)")
                .findAll(pointsRaw)
                .map { match ->
                    match.groupValues[1].split(",").map { it.trim().toFloat() }
                }.toList()
        val positions = tuples.map { Vec3(it[0], it[1], it[2]) }
        val countsRaw = prim.attributes["faceVertexCounts"] ?: throw ImportException("USD Mesh $path has no faceVertexCounts")
        val indicesRaw = prim.attributes["faceVertexIndices"] ?: throw ImportException("USD Mesh $path has no faceVertexIndices")
        val counts = Regex("-?\\d+").findAll(countsRaw).map { it.value.toInt() }.toList()
        val faceIndices = Regex("-?\\d+").findAll(indicesRaw).map { it.value.toInt() }.toList()
        val indices = mutableListOf<Int>()
        var cursor = 0
        for (count in counts) {
            require(cursor + count <= faceIndices.size) { "USD faceVertexIndices shorter than counts" }
            val face = faceIndices.subList(cursor, cursor + count)
            for (i in 1 until face.size - 1) {
                indices.add(face[0])
                indices.add(face[i])
                indices.add(face[i + 1])
            }
            cursor += count
        }
        return MeshData(positions, indices)
    }
}

/**
 * USDA (USD ASCII) subset: stage metadata, `def`/`over`/`class` prims with
 * nesting, typed attributes kept as raw value text plus typed accessors.
 * Composition arcs (references/payloads/variants) are recorded as
 * attributes, not resolved — that needs a USD runtime.
 */
public object UsdAsciiImporter {
    public fun parse(text: String): UsdStage {
        require(text.isNotBlank()) { "USD document is empty" }
        val lines = text.lines()
        var defaultPrim = ""
        var upAxis = "Y"
        var metersPerUnit = 1.0
        var index = 0
        // Stage metadata block in parentheses at the top.
        while (index < lines.size && (lines[index].isBlank() || lines[index].trim().startsWith("#"))) index++
        if (index < lines.size && lines[index].trim() == "(") {
            index++
            while (index < lines.size && lines[index].trim() != ")") {
                val line = lines[index].trim()
                when {
                    line.startsWith("defaultPrim") -> defaultPrim = quoted(line)
                    line.startsWith("upAxis") -> upAxis = quoted(line).ifEmpty { "Y" }
                    line.startsWith("metersPerUnit") ->
                        metersPerUnit = line.substringAfter('=').trim().toDoubleOrNull() ?: 1.0
                }
                index++
            }
            index++
        }
        val prims = mutableListOf<UsdPrim>()
        while (index < lines.size) {
            val parsed = parsePrim(lines, index, parentPath = "")
            if (parsed == null) {
                index++
            } else {
                prims.add(parsed.first)
                index = parsed.second
            }
        }
        return UsdStage(prims, defaultPrim, upAxis, metersPerUnit)
    }

    private fun quoted(line: String): String = Regex("\"([^\"]*)\"").find(line)?.groupValues?.get(1) ?: ""

    private val primHeader = Regex("""^\s*(def|over|class)\s+(?:(\w+)\s+)?"([^"]+)"\s*(\()?""")

    private fun parsePrim(
        lines: List<String>,
        start: Int,
        parentPath: String,
    ): Pair<UsdPrim, Int>? {
        val match = primHeader.find(lines[start]) ?: return null
        val typeName = match.groupValues[2].ifEmpty { "Scope" }
        val name = match.groupValues[3]
        val path = "$parentPath/$name"
        var index = start + 1
        // Skip prim metadata parentheses.
        while (index < lines.size && (lines[index].isBlank() || lines[index].trim().startsWith("#"))) index++
        if (index < lines.size && lines[index].trim() == "(") {
            var depth = 0
            while (index < lines.size) {
                depth += lines[index].count { it == '(' } - lines[index].count { it == ')' }
                index++
                if (depth <= 0) break
            }
        }
        while (index < lines.size && lines[index].isBlank()) index++
        val attributes = LinkedHashMap<String, String>()
        val children = mutableListOf<UsdPrim>()
        if (index < lines.size && lines[index].trim() == "{") {
            index++
            while (index < lines.size && lines[index].trim() != "}") {
                val child = parsePrim(lines, index, path)
                if (child != null) {
                    children.add(child.first)
                    index = child.second
                } else {
                    parseAttribute(lines[index])?.let { attributes[it.first] = it.second }
                    index++
                }
            }
            index++
        }
        return UsdPrim(typeName, name, path, attributes, children) to index
    }

    private fun parseAttribute(line: String): Pair<String, String>? {
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#")) return null
        // Forms: `float3[] points = [...]`, `uniform token purpose = "render"`,
        // `rel material:binding = </Looks/Mat>`, `double3 xformOp:translate = (1,2,3)`
        val eq = trimmed.indexOf('=')
        if (eq < 0) return null
        val lhs = trimmed.substring(0, eq).trim().split(Regex("\\s+"))
        val name = lhs.lastOrNull() ?: return null
        if (name.isEmpty()) return null
        return name to trimmed.substring(eq + 1).trim().trimEnd(',')
    }
}

// -------------------------------------------------------------------- SVG

public data class SvgPoint(
    public val x: Float,
    public val y: Float,
) {
    public operator fun plus(other: SvgPoint): SvgPoint = SvgPoint(x + other.x, y + other.y)

    public operator fun minus(other: SvgPoint): SvgPoint = SvgPoint(x - other.x, y - other.y)

    public operator fun times(scale: Float): SvgPoint = SvgPoint(x * scale, y * scale)

    public fun distanceTo(other: SvgPoint): Float {
        val dx = x - other.x
        val dy = y - other.y
        return sqrt(dx * dx + dy * dy)
    }
}

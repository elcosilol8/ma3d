package dev.ma3d.content

import dev.ma3d.math.Vec3

/** Indexed triangle mesh produced by importers. */
public class MeshData(
    public val positions: List<Vec3>,
    public val indices: List<Int>,
    public val normals: List<Vec3> = emptyList(),
) {
    public val triangleCount: Int get() = indices.size / 3

    init {
        require(indices.size % 3 == 0) { "indices must form triangles" }
        require(indices.all { it in positions.indices }) { "index out of range" }
    }

    public fun bounds(): Pair<Vec3, Vec3> {
        var min = positions.firstOrNull() ?: Vec3.ZERO
        var max = min
        for (p in positions) {
            min = min.componentMin(p)
            max = max.componentMax(p)
        }
        return min to max
    }
}

public class ImportException(
    message: String,
) : Exception(message)

/** Wavefront OBJ importer: v/vn/f lines, fan triangulation, negative indices. */
public object ObjImporter {
    public fun parse(text: String): MeshData {
        val positions = mutableListOf<Vec3>()
        val normals = mutableListOf<Vec3>()
        val indices = mutableListOf<Int>()
        text.lines().forEachIndexed { lineNumber, raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEachIndexed
            val parts = line.split(Regex("\\s+"))
            when (parts[0]) {
                "v" -> {
                    if (parts.size < 4) fail(lineNumber, "vertex needs 3 coordinates")
                    positions.add(Vec3(num(parts[1], lineNumber), num(parts[2], lineNumber), num(parts[3], lineNumber)))
                }
                "vn" -> {
                    if (parts.size < 4) fail(lineNumber, "normal needs 3 coordinates")
                    normals.add(Vec3(num(parts[1], lineNumber), num(parts[2], lineNumber), num(parts[3], lineNumber)))
                }
                "f" -> {
                    if (parts.size < 4) fail(lineNumber, "face needs at least 3 vertices")
                    val face =
                        parts.drop(1).map { token ->
                            val rawIndex =
                                token.split("/")[0].toIntOrNull()
                                    ?: fail(lineNumber, "bad face index: $token")
                            if (rawIndex > 0) rawIndex - 1 else positions.size + rawIndex
                        }
                    for (i in 1 until face.size - 1) {
                        indices.add(face[0])
                        indices.add(face[i])
                        indices.add(face[i + 1])
                    }
                }
                else -> Unit
            }
        }
        if (positions.isEmpty()) throw ImportException("OBJ has no vertices")
        return MeshData(positions, indices, normals)
    }

    private fun num(
        token: String,
        line: Int,
    ): Float = token.toFloatOrNull() ?: fail(line, "bad number: $token")

    private fun fail(
        line: Int,
        message: String,
    ): Nothing = throw ImportException("line ${line + 1}: $message")
}

/** Summary extracted from a glTF JSON document without a JSON library. */
public data class GltfSummary(
    public val assetVersion: String,
    public val meshCount: Int,
    public val nodeCount: Int,
    public val materialCount: Int,
    public val animationCount: Int,
)

/**
 * glTF 2.0 structural reader. This validates the document shape and counts
 * top-level arrays; binary buffer decoding is a later pipeline stage and is
 * declared as such, not faked.
 */
public object GltfReader {
    public fun summarize(json: String): GltfSummary {
        val version =
            Regex("\"version\"\\s*:\\s*\"([^\"]+)\"").find(json)?.groupValues?.get(1)
                ?: throw ImportException("glTF missing asset.version")
        if (!version.startsWith("2")) throw ImportException("unsupported glTF version: $version")
        return GltfSummary(
            assetVersion = version,
            meshCount = countTopLevelObjects(json, "meshes"),
            nodeCount = countTopLevelObjects(json, "nodes"),
            materialCount = countTopLevelObjects(json, "materials"),
            animationCount = countTopLevelObjects(json, "animations"),
        )
    }

    private fun countTopLevelObjects(
        json: String,
        key: String,
    ): Int {
        val arrayStart = Regex("\"$key\"\\s*:\\s*\\[").find(json)?.range?.last ?: return 0
        var depth = 0
        var count = 0
        var inString = false
        var escaped = false
        for (i in arrayStart until json.length) {
            val c = json[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == '"') {
                    inString = false
                }
                continue
            }
            when (c) {
                '"' -> inString = true
                '[' -> depth++
                ']' -> {
                    depth--
                    if (depth == 0) return count
                }
                '{' -> if (depth == 1) count++
            }
        }
        throw ImportException("unterminated array: $key")
    }
}

/** RGBA8 texture with box-filter mip generation. */
public class TextureData(
    public val width: Int,
    public val height: Int,
    public val rgba: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "texture dimensions must be positive" }
        require(rgba.size == width * height * 4) { "rgba size must be width*height*4" }
    }

    public fun mipChain(): List<TextureData> {
        val chain = mutableListOf(this)
        var current = this
        while (current.width > 1 || current.height > 1) {
            current = current.downsample()
            chain.add(current)
        }
        return chain
    }

    public fun downsample(): TextureData {
        val newWidth = maxOf(1, width / 2)
        val newHeight = maxOf(1, height / 2)
        val out = ByteArray(newWidth * newHeight * 4)
        for (y in 0 until newHeight) {
            for (x in 0 until newWidth) {
                for (channel in 0 until 4) {
                    var sum = 0
                    var samples = 0
                    for (dy in 0..1) {
                        for (dx in 0..1) {
                            val sx = minOf(width - 1, x * 2 + dx)
                            val sy = minOf(height - 1, y * 2 + dy)
                            sum += rgba[(sy * width + sx) * 4 + channel].toInt() and 0xFF
                            samples++
                        }
                    }
                    out[(y * newWidth + x) * 4 + channel] = (sum / samples).toByte()
                }
            }
        }
        return TextureData(newWidth, newHeight, out)
    }
}

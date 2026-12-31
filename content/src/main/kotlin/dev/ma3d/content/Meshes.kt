package dev.ma3d.content

import dev.ma3d.math.Mat4
import dev.ma3d.math.Sphere
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Full vertex-attribute mesh used by importers and mesh processing. */
public class AttributedMesh(
    public val positions: List<Vec3>,
    public val indices: List<Int>,
    public val normals: List<Vec3> = emptyList(),
    public val uvs: List<Vec2> = emptyList(),
    public val colors: List<Int> = emptyList(),
) {
    public val vertexCount: Int get() = positions.size
    public val triangleCount: Int get() = indices.size / 3

    init {
        require(indices.size % 3 == 0) { "indices must form triangles" }
        require(indices.all { it in positions.indices }) { "index out of range" }
        require(normals.isEmpty() || normals.size == positions.size) { "normals size mismatch" }
        require(uvs.isEmpty() || uvs.size == positions.size) { "uvs size mismatch" }
        require(colors.isEmpty() || colors.size == positions.size) { "colors size mismatch" }
    }

    public fun toMeshData(): MeshData = MeshData(positions, indices, normals)

    public fun bounds(): Pair<Vec3, Vec3> = toMeshData().bounds()

    public fun boundingSphere(): Sphere = if (positions.isEmpty()) Sphere(Vec3.ZERO, 0f) else Sphere.bounding(positions)

    public fun surfaceArea(): Float {
        var total = 0f
        for (triangle in 0 until triangleCount) {
            val a = positions[indices[triangle * 3]]
            val b = positions[indices[triangle * 3 + 1]]
            val c = positions[indices[triangle * 3 + 2]]
            total += (b - a).cross(c - a).length() * 0.5f
        }
        return total
    }

    /** Signed volume (positive for outward-wound closed meshes). */
    public fun signedVolume(): Float {
        var total = 0f
        for (triangle in 0 until triangleCount) {
            val a = positions[indices[triangle * 3]]
            val b = positions[indices[triangle * 3 + 1]]
            val c = positions[indices[triangle * 3 + 2]]
            total += a.dot(b.cross(c)) / 6f
        }
        return total
    }

    public fun centroid(): Vec3 {
        if (positions.isEmpty()) return Vec3.ZERO
        var sum = Vec3.ZERO
        for (position in positions) sum += position
        return sum / positions.size.toFloat()
    }
}

/** Mesh processing: normals, tangents, welding, cache optimization, simplification. */
public object MeshOps {
    /** Smooth vertex normals by area-weighted face normal accumulation. */
    public fun computeSmoothNormals(
        positions: List<Vec3>,
        indices: List<Int>,
    ): List<Vec3> {
        val accumulators = Array(positions.size) { Vec3.ZERO }
        for (triangle in indices.indices step 3) {
            val i0 = indices[triangle]
            val i1 = indices[triangle + 1]
            val i2 = indices[triangle + 2]
            val faceNormal =
                (positions[i1] - positions[i0])
                    .cross(positions[i2] - positions[i0])
            accumulators[i0] += faceNormal
            accumulators[i1] += faceNormal
            accumulators[i2] += faceNormal
        }
        return accumulators.map { normal ->
            if (normal.lengthSquared() == 0f) Vec3.UNIT_Y else normal.normalized()
        }
    }

    public fun computeFlatNormals(
        positions: List<Vec3>,
        indices: List<Int>,
    ): AttributedMesh {
        val flatPositions = mutableListOf<Vec3>()
        val flatNormals = mutableListOf<Vec3>()
        val flatIndices = mutableListOf<Int>()
        for (triangle in indices.indices step 3) {
            val a = positions[indices[triangle]]
            val b = positions[indices[triangle + 1]]
            val c = positions[indices[triangle + 2]]
            val normal = (b - a).cross(c - a)
            val unit = if (normal.lengthSquared() == 0f) Vec3.UNIT_Y else normal.normalized()
            val base = flatPositions.size
            flatPositions.addAll(listOf(a, b, c))
            repeat(3) { flatNormals.add(unit) }
            flatIndices.addAll(listOf(base, base + 1, base + 2))
        }
        return AttributedMesh(flatPositions, flatIndices, flatNormals)
    }

    /** Per-vertex tangents (xyz) and handedness (w) from positions/normals/uvs. */
    public fun computeTangents(mesh: AttributedMesh): List<FloatArray> {
        require(mesh.normals.isNotEmpty() && mesh.uvs.isNotEmpty()) {
            "tangents need normals and uvs"
        }
        val tangentAccum = Array(mesh.vertexCount) { Vec3.ZERO }
        val bitangentAccum = Array(mesh.vertexCount) { Vec3.ZERO }
        for (triangle in mesh.indices.indices step 3) {
            val i0 = mesh.indices[triangle]
            val i1 = mesh.indices[triangle + 1]
            val i2 = mesh.indices[triangle + 2]
            val edge1 = mesh.positions[i1] - mesh.positions[i0]
            val edge2 = mesh.positions[i2] - mesh.positions[i0]
            val deltaUv1 = mesh.uvs[i1] - mesh.uvs[i0]
            val deltaUv2 = mesh.uvs[i2] - mesh.uvs[i0]
            val determinant = deltaUv1.x * deltaUv2.y - deltaUv2.x * deltaUv1.y
            if (abs(determinant) < 1e-12f) continue
            val factor = 1f / determinant
            val tangent = (edge1 * deltaUv2.y - edge2 * deltaUv1.y) * factor
            val bitangent = (edge2 * deltaUv1.x - edge1 * deltaUv2.x) * factor
            for (index in listOf(i0, i1, i2)) {
                tangentAccum[index] += tangent
                bitangentAccum[index] += bitangent
            }
        }
        return List(mesh.vertexCount) { index ->
            val normal = mesh.normals[index]
            var tangent = tangentAccum[index] - normal * normal.dot(tangentAccum[index])
            if (tangent.lengthSquared() == 0f) {
                tangent =
                    dev.ma3d.math.Vec3Ops
                        .anyPerpendicular(normal)
            } else {
                tangent = tangent.normalized()
            }
            val handedness = if (normal.cross(tangent).dot(bitangentAccum[index]) < 0f) -1f else 1f
            floatArrayOf(tangent.x, tangent.y, tangent.z, handedness)
        }
    }

    /**
     * Welds vertices whose positions coincide within epsilon (attributes of
     * the first occurrence win). Pass includeUvs to also split on uv seams.
     */
    public fun weld(
        mesh: AttributedMesh,
        epsilon: Float = 1e-6f,
        includeUvs: Boolean = false,
    ): AttributedMesh {
        val remap = IntArray(mesh.vertexCount)
        val newPositions = mutableListOf<Vec3>()
        val newNormals = mutableListOf<Vec3>()
        val newUvs = mutableListOf<Vec2>()
        val lookup = mutableMapOf<String, Int>()

        fun key(index: Int): String {
            val position = mesh.positions[index]
            val scale = if (epsilon > 0f) 1f / epsilon else 1f
            val base =
                "${(position.x * scale).toLong()},${(position.y * scale).toLong()}," +
                    "${(position.z * scale).toLong()}"
            return if (includeUvs && mesh.uvs.isNotEmpty()) {
                val uv = mesh.uvs[index]
                base + ",${(uv.x * scale).toLong()},${(uv.y * scale).toLong()}"
            } else {
                base
            }
        }
        for (index in 0 until mesh.vertexCount) {
            val vertexKey = key(index)
            val existing = lookup[vertexKey]
            if (existing != null) {
                remap[index] = existing
            } else {
                val newIndex = newPositions.size
                lookup[vertexKey] = newIndex
                remap[index] = newIndex
                newPositions.add(mesh.positions[index])
                if (mesh.normals.isNotEmpty()) newNormals.add(mesh.normals[index])
                if (mesh.uvs.isNotEmpty()) newUvs.add(mesh.uvs[index])
            }
        }
        val newIndices = mutableListOf<Int>()
        for (triangle in mesh.indices.indices step 3) {
            val a = remap[mesh.indices[triangle]]
            val b = remap[mesh.indices[triangle + 1]]
            val c = remap[mesh.indices[triangle + 2]]
            if (a != b && b != c && a != c) {
                newIndices.addAll(listOf(a, b, c))
            }
        }
        return AttributedMesh(newPositions, newIndices, newNormals, newUvs)
    }

    /**
     * Vertex-cache optimization (Tipsify-lite): greedily emits triangles that
     * reuse recently used vertices, improving GPU post-transform cache hits.
     */
    public fun optimizeVertexCache(
        mesh: AttributedMesh,
        cacheSize: Int = 32,
    ): AttributedMesh {
        require(cacheSize >= 3) { "cacheSize must be >= 3" }
        val triangleCount = mesh.triangleCount
        val adjacency = Array(mesh.vertexCount) { mutableListOf<Int>() }
        for (triangle in 0 until triangleCount) {
            for (corner in 0 until 3) {
                adjacency[mesh.indices[triangle * 3 + corner]].add(triangle)
            }
        }
        val emitted = BooleanArray(triangleCount)
        val cache = ArrayDeque<Int>()
        val inCache = BooleanArray(mesh.vertexCount)
        val resultIndices = mutableListOf<Int>()

        fun cacheScore(triangle: Int): Int {
            var score = 0
            for (corner in 0 until 3) {
                if (inCache[mesh.indices[triangle * 3 + corner]]) score++
            }
            return score
        }
        var remaining = triangleCount
        var nextSeed = 0
        while (remaining > 0) {
            var bestTriangle = -1
            var bestScore = -1
            val candidates = mutableSetOf<Int>()
            for (vertex in cache) {
                for (triangle in adjacency[vertex]) {
                    if (!emitted[triangle]) candidates.add(triangle)
                }
            }
            if (candidates.isEmpty()) {
                while (nextSeed < triangleCount && emitted[nextSeed]) nextSeed++
                if (nextSeed < triangleCount) candidates.add(nextSeed)
            }
            for (triangle in candidates) {
                val score = cacheScore(triangle)
                if (score > bestScore) {
                    bestScore = score
                    bestTriangle = triangle
                }
            }
            check(bestTriangle >= 0) { "vertex cache optimization stalled" }
            emitted[bestTriangle] = true
            remaining--
            for (corner in 0 until 3) {
                val vertex = mesh.indices[bestTriangle * 3 + corner]
                resultIndices.add(vertex)
                if (!inCache[vertex]) {
                    cache.add(vertex)
                    inCache[vertex] = true
                    if (cache.size > cacheSize) {
                        inCache[cache.removeFirst()] = false
                    }
                }
            }
        }
        return AttributedMesh(
            mesh.positions,
            resultIndices,
            mesh.normals,
            mesh.uvs,
            mesh.colors,
        )
    }

    /** Average cache-miss ratio (ACMR) for a given cache size; lower is better. */
    public fun averageCacheMissRatio(
        indices: List<Int>,
        cacheSize: Int = 32,
    ): Float {
        if (indices.isEmpty()) return 0f
        val cache = ArrayDeque<Int>()
        val inCache = mutableSetOf<Int>()
        var misses = 0
        for (index in indices) {
            if (index !in inCache) {
                misses++
                cache.add(index)
                inCache.add(index)
                if (cache.size > cacheSize) {
                    inCache.remove(cache.removeFirst())
                }
            }
        }
        return misses.toFloat() / (indices.size / 3)
    }

    /** Grid-clustering simplification: snaps vertices to a grid and rewelds. */
    public fun simplifyByClustering(
        mesh: AttributedMesh,
        cellSize: Float,
    ): AttributedMesh {
        require(cellSize > 0f) { "cellSize must be positive" }
        val snapped =
            mesh.positions.map { position ->
                Vec3(
                    kotlin.math.round(position.x / cellSize) * cellSize,
                    kotlin.math.round(position.y / cellSize) * cellSize,
                    kotlin.math.round(position.z / cellSize) * cellSize,
                )
            }
        val snappedMesh = AttributedMesh(snapped, mesh.indices, mesh.normals, mesh.uvs)
        val welded = weld(snappedMesh, epsilon = cellSize * 0.01f)
        val normals = computeSmoothNormals(welded.positions, welded.indices)
        return AttributedMesh(welded.positions, welded.indices, normals, welded.uvs)
    }

    public fun transform(
        mesh: AttributedMesh,
        matrix: Mat4,
    ): AttributedMesh {
        val positions = mesh.positions.map { matrix.transformPoint(it) }
        val normals =
            if (mesh.normals.isEmpty()) {
                emptyList()
            } else {
                val normalMatrix =
                    dev.ma3d.math.Mat3
                        .fromMat4(matrix)
                        .normalMatrix()
                mesh.normals.map { (normalMatrix * it).normalized() }
            }
        return AttributedMesh(positions, mesh.indices, normals, mesh.uvs, mesh.colors)
    }

    public fun flipWinding(mesh: AttributedMesh): AttributedMesh {
        val indices = mesh.indices.toMutableList()
        for (triangle in indices.indices step 3) {
            val tmp = indices[triangle + 1]
            indices[triangle + 1] = indices[triangle + 2]
            indices[triangle + 2] = tmp
        }
        val normals = mesh.normals.map { -it }
        return AttributedMesh(mesh.positions, indices, normals, mesh.uvs, mesh.colors)
    }

    public fun merge(meshes: List<AttributedMesh>): AttributedMesh {
        val positions = mutableListOf<Vec3>()
        val indices = mutableListOf<Int>()
        val normals = mutableListOf<Vec3>()
        val uvs = mutableListOf<Vec2>()
        val hasNormals = meshes.all { it.normals.isNotEmpty() }
        val hasUvs = meshes.all { it.uvs.isNotEmpty() }
        for (mesh in meshes) {
            val base = positions.size
            positions.addAll(mesh.positions)
            indices.addAll(mesh.indices.map { it + base })
            if (hasNormals) normals.addAll(mesh.normals)
            if (hasUvs) uvs.addAll(mesh.uvs)
        }
        return AttributedMesh(positions, indices, normals, uvs)
    }

    /** Removes degenerate triangles and unreferenced vertices. */
    public fun cleanup(mesh: AttributedMesh): AttributedMesh {
        val keptIndices = mutableListOf<Int>()
        for (triangle in mesh.indices.indices step 3) {
            val a = mesh.indices[triangle]
            val b = mesh.indices[triangle + 1]
            val c = mesh.indices[triangle + 2]
            if (a == b || b == c || a == c) continue
            val area =
                (mesh.positions[b] - mesh.positions[a])
                    .cross(mesh.positions[c] - mesh.positions[a])
                    .length()
            if (area == 0f) continue
            keptIndices.addAll(listOf(a, b, c))
        }
        val used = keptIndices.toSortedSet()
        val remap = mutableMapOf<Int, Int>()
        used.forEachIndexed { newIndex, oldIndex -> remap[oldIndex] = newIndex }
        return AttributedMesh(
            positions = used.map { mesh.positions[it] },
            indices = keptIndices.map { remap.getValue(it) },
            normals = if (mesh.normals.isEmpty()) emptyList() else used.map { mesh.normals[it] },
            uvs = if (mesh.uvs.isEmpty()) emptyList() else used.map { mesh.uvs[it] },
        )
    }

    /** Box-projected UVs based on the dominant normal axis. */
    public fun boxProjectUvs(
        mesh: AttributedMesh,
        scale: Float = 1f,
    ): AttributedMesh {
        val normals =
            if (mesh.normals.isNotEmpty()) {
                mesh.normals
            } else {
                computeSmoothNormals(mesh.positions, mesh.indices)
            }
        val uvs =
            mesh.positions.mapIndexed { index, position ->
                val normal = normals[index]
                val ax = abs(normal.x)
                val ay = abs(normal.y)
                val az = abs(normal.z)
                when {
                    ax >= ay && ax >= az -> Vec2(position.z * scale, position.y * scale)
                    ay >= az -> Vec2(position.x * scale, position.z * scale)
                    else -> Vec2(position.x * scale, position.y * scale)
                }
            }
        return AttributedMesh(mesh.positions, mesh.indices, normals, uvs, mesh.colors)
    }

    public fun isWatertight(mesh: AttributedMesh): Boolean {
        val edgeCounts = mutableMapOf<Pair<Int, Int>, Int>()
        for (triangle in mesh.indices.indices step 3) {
            for (corner in 0 until 3) {
                val a = mesh.indices[triangle + corner]
                val b = mesh.indices[triangle + (corner + 1) % 3]
                val key = if (a < b) a to b else b to a
                edgeCounts[key] = (edgeCounts[key] ?: 0) + 1
            }
        }
        return edgeCounts.values.all { it == 2 }
    }

    /** Euler characteristic V - E + F (2 for a closed genus-0 mesh). */
    public fun eulerCharacteristic(mesh: AttributedMesh): Int {
        val edges = mutableSetOf<Pair<Int, Int>>()
        for (triangle in mesh.indices.indices step 3) {
            for (corner in 0 until 3) {
                val a = mesh.indices[triangle + corner]
                val b = mesh.indices[triangle + (corner + 1) % 3]
                edges.add(if (a < b) a to b else b to a)
            }
        }
        return mesh.vertexCount - edges.size + mesh.triangleCount
    }
}

/** Procedural primitive meshes with normals and UVs. */
public object Primitives {
    public fun plane(
        width: Float = 1f,
        depth: Float = 1f,
        segmentsX: Int = 1,
        segmentsZ: Int = 1,
    ): AttributedMesh {
        require(segmentsX >= 1 && segmentsZ >= 1) { "segments must be >= 1" }
        val positions = mutableListOf<Vec3>()
        val normals = mutableListOf<Vec3>()
        val uvs = mutableListOf<Vec2>()
        for (z in 0..segmentsZ) {
            for (x in 0..segmentsX) {
                val u = x.toFloat() / segmentsX
                val v = z.toFloat() / segmentsZ
                positions.add(Vec3((u - 0.5f) * width, 0f, (v - 0.5f) * depth))
                normals.add(Vec3.UNIT_Y)
                uvs.add(Vec2(u, v))
            }
        }
        val indices = mutableListOf<Int>()
        val rowWidth = segmentsX + 1
        for (z in 0 until segmentsZ) {
            for (x in 0 until segmentsX) {
                val a = z * rowWidth + x
                val b = a + 1
                val c = a + rowWidth
                val d = c + 1
                indices.addAll(listOf(a, c, b, b, c, d))
            }
        }
        return AttributedMesh(positions, indices, normals, uvs)
    }

    public fun box(size: Vec3 = Vec3.ONE): AttributedMesh {
        val half = size * 0.5f

        data class Face(
            val normal: Vec3,
            val corners: List<Vec3>,
        )
        val faces =
            listOf(
                Face(
                    Vec3.UNIT_X,
                    listOf(
                        Vec3(half.x, -half.y, half.z),
                        Vec3(half.x, -half.y, -half.z),
                        Vec3(half.x, half.y, -half.z),
                        Vec3(half.x, half.y, half.z),
                    ),
                ),
                Face(
                    -Vec3.UNIT_X,
                    listOf(
                        Vec3(-half.x, -half.y, -half.z),
                        Vec3(-half.x, -half.y, half.z),
                        Vec3(-half.x, half.y, half.z),
                        Vec3(-half.x, half.y, -half.z),
                    ),
                ),
                Face(
                    Vec3.UNIT_Y,
                    listOf(
                        Vec3(-half.x, half.y, half.z),
                        Vec3(half.x, half.y, half.z),
                        Vec3(half.x, half.y, -half.z),
                        Vec3(-half.x, half.y, -half.z),
                    ),
                ),
                Face(
                    -Vec3.UNIT_Y,
                    listOf(
                        Vec3(-half.x, -half.y, -half.z),
                        Vec3(half.x, -half.y, -half.z),
                        Vec3(half.x, -half.y, half.z),
                        Vec3(-half.x, -half.y, half.z),
                    ),
                ),
                Face(
                    Vec3.UNIT_Z,
                    listOf(
                        Vec3(-half.x, -half.y, half.z),
                        Vec3(half.x, -half.y, half.z),
                        Vec3(half.x, half.y, half.z),
                        Vec3(-half.x, half.y, half.z),
                    ),
                ),
                Face(
                    -Vec3.UNIT_Z,
                    listOf(
                        Vec3(half.x, -half.y, -half.z),
                        Vec3(-half.x, -half.y, -half.z),
                        Vec3(-half.x, half.y, -half.z),
                        Vec3(half.x, half.y, -half.z),
                    ),
                ),
            )
        val positions = mutableListOf<Vec3>()
        val normals = mutableListOf<Vec3>()
        val uvs = mutableListOf<Vec2>()
        val indices = mutableListOf<Int>()
        val faceUvs = listOf(Vec2(0f, 0f), Vec2(1f, 0f), Vec2(1f, 1f), Vec2(0f, 1f))
        faces.forEach { face ->
            val base = positions.size
            positions.addAll(face.corners)
            repeat(4) { normals.add(face.normal) }
            uvs.addAll(faceUvs)
            indices.addAll(listOf(base, base + 1, base + 2, base, base + 2, base + 3))
        }
        return AttributedMesh(positions, indices, normals, uvs)
    }

    public fun sphere(
        radius: Float = 0.5f,
        widthSegments: Int = 32,
        heightSegments: Int = 16,
    ): AttributedMesh {
        require(widthSegments >= 3 && heightSegments >= 2) { "sphere segments too small" }
        val positions = mutableListOf<Vec3>()
        val normals = mutableListOf<Vec3>()
        val uvs = mutableListOf<Vec2>()
        for (y in 0..heightSegments) {
            val v = y.toFloat() / heightSegments
            val phi = v * PI.toFloat()
            for (x in 0..widthSegments) {
                val u = x.toFloat() / widthSegments
                val theta = u * 2f * PI.toFloat()
                val direction =
                    Vec3(
                        -cos(theta) * sin(phi),
                        cos(phi),
                        sin(theta) * sin(phi),
                    )
                positions.add(direction * radius)
                normals.add(direction)
                uvs.add(Vec2(u, 1f - v))
            }
        }
        val indices = mutableListOf<Int>()
        val rowWidth = widthSegments + 1
        for (y in 0 until heightSegments) {
            for (x in 0 until widthSegments) {
                val a = y * rowWidth + x
                val b = a + 1
                val c = a + rowWidth
                val d = c + 1
                if (y != 0) indices.addAll(listOf(a, d, b))
                if (y != heightSegments - 1) indices.addAll(listOf(a, c, d))
            }
        }
        return AttributedMesh(positions, indices, normals, uvs)
    }

    /** Icosphere by subdividing an icosahedron [subdivisions] times. */
    public fun icosphere(
        radius: Float = 0.5f,
        subdivisions: Int = 2,
    ): AttributedMesh {
        require(subdivisions in 0..6) { "subdivisions out of range" }
        val t = (1f + sqrt(5f)) / 2f
        var positions =
            listOf(
                Vec3(-1f, t, 0f),
                Vec3(1f, t, 0f),
                Vec3(-1f, -t, 0f),
                Vec3(1f, -t, 0f),
                Vec3(0f, -1f, t),
                Vec3(0f, 1f, t),
                Vec3(0f, -1f, -t),
                Vec3(0f, 1f, -t),
                Vec3(t, 0f, -1f),
                Vec3(t, 0f, 1f),
                Vec3(-t, 0f, -1f),
                Vec3(-t, 0f, 1f),
            ).map { it.normalized() * radius }
        var indices =
            listOf(
                0,
                11,
                5,
                0,
                5,
                1,
                0,
                1,
                7,
                0,
                7,
                10,
                0,
                10,
                11,
                1,
                5,
                9,
                5,
                11,
                4,
                11,
                10,
                2,
                10,
                7,
                6,
                7,
                1,
                8,
                3,
                9,
                4,
                3,
                4,
                2,
                3,
                2,
                6,
                3,
                6,
                8,
                3,
                8,
                9,
                4,
                9,
                5,
                2,
                4,
                11,
                6,
                2,
                10,
                8,
                6,
                7,
                9,
                8,
                1,
            )
        repeat(subdivisions) {
            val midpointCache = mutableMapOf<Pair<Int, Int>, Int>()
            val newPositions = positions.toMutableList()

            fun midpoint(
                a: Int,
                b: Int,
            ): Int {
                val key = if (a < b) a to b else b to a
                return midpointCache.getOrPut(key) {
                    val mid = (positions[a] + positions[b]).normalized() * radius
                    newPositions.add(mid)
                    newPositions.size - 1
                }
            }
            val newIndices = mutableListOf<Int>()
            for (triangle in indices.indices step 3) {
                val a = indices[triangle]
                val b = indices[triangle + 1]
                val c = indices[triangle + 2]
                val ab = midpoint(a, b)
                val bc = midpoint(b, c)
                val ca = midpoint(c, a)
                newIndices.addAll(
                    listOf(
                        a,
                        ab,
                        ca,
                        b,
                        bc,
                        ab,
                        c,
                        ca,
                        bc,
                        ab,
                        bc,
                        ca,
                    ),
                )
            }
            positions = newPositions
            indices = newIndices
        }
        val normals = positions.map { it.normalized() }
        val uvs =
            positions.map { position ->
                val direction = position.normalized()
                Vec2(
                    0.5f + kotlin.math.atan2(direction.z, direction.x) / (2f * PI.toFloat()),
                    0.5f - kotlin.math.asin(direction.y) / PI.toFloat(),
                )
            }
        return AttributedMesh(positions, indices, normals, uvs)
    }

    public fun cylinder(
        radiusTop: Float = 0.5f,
        radiusBottom: Float = 0.5f,
        height: Float = 1f,
        radialSegments: Int = 32,
        capped: Boolean = true,
    ): AttributedMesh {
        require(radialSegments >= 3) { "radialSegments must be >= 3" }
        val positions = mutableListOf<Vec3>()
        val normals = mutableListOf<Vec3>()
        val uvs = mutableListOf<Vec2>()
        val indices = mutableListOf<Int>()
        val slope = (radiusBottom - radiusTop) / height
        for (y in 0..1) {
            val radius = if (y == 0) radiusBottom else radiusTop
            val yPosition = if (y == 0) -height / 2f else height / 2f
            for (x in 0..radialSegments) {
                val u = x.toFloat() / radialSegments
                val theta = u * 2f * PI.toFloat()
                val sinTheta = sin(theta)
                val cosTheta = cos(theta)
                positions.add(Vec3(radius * sinTheta, yPosition, radius * cosTheta))
                normals.add(Vec3(sinTheta, slope, cosTheta).normalized())
                uvs.add(Vec2(u, y.toFloat()))
            }
        }
        val rowWidth = radialSegments + 1
        for (x in 0 until radialSegments) {
            val a = x
            val b = x + 1
            val c = x + rowWidth
            val d = c + 1
            indices.addAll(listOf(a, b, d, a, d, c))
        }
        if (capped) {
            for (cap in 0..1) {
                val radius = if (cap == 0) radiusBottom else radiusTop
                val yPosition = if (cap == 0) -height / 2f else height / 2f
                val normal = if (cap == 0) -Vec3.UNIT_Y else Vec3.UNIT_Y
                val centerIndex = positions.size
                positions.add(Vec3(0f, yPosition, 0f))
                normals.add(normal)
                uvs.add(Vec2(0.5f, 0.5f))
                val ringStart = positions.size
                for (x in 0..radialSegments) {
                    val theta = x.toFloat() / radialSegments * 2f * PI.toFloat()
                    positions.add(Vec3(radius * sin(theta), yPosition, radius * cos(theta)))
                    normals.add(normal)
                    uvs.add(Vec2(0.5f + 0.5f * sin(theta), 0.5f + 0.5f * cos(theta)))
                }
                for (x in 0 until radialSegments) {
                    if (cap == 0) {
                        indices.addAll(listOf(centerIndex, ringStart + x + 1, ringStart + x))
                    } else {
                        indices.addAll(listOf(centerIndex, ringStart + x, ringStart + x + 1))
                    }
                }
            }
        }
        return AttributedMesh(positions, indices, normals, uvs)
    }

    public fun cone(
        radius: Float = 0.5f,
        height: Float = 1f,
        radialSegments: Int = 32,
    ): AttributedMesh = cylinder(0f, radius, height, radialSegments, capped = true)

    public fun torus(
        majorRadius: Float = 0.5f,
        minorRadius: Float = 0.2f,
        majorSegments: Int = 48,
        minorSegments: Int = 24,
    ): AttributedMesh {
        require(majorSegments >= 3 && minorSegments >= 3) { "torus segments too small" }
        val positions = mutableListOf<Vec3>()
        val normals = mutableListOf<Vec3>()
        val uvs = mutableListOf<Vec2>()
        for (i in 0..majorSegments) {
            val u = i.toFloat() / majorSegments
            val theta = u * 2f * PI.toFloat()
            for (j in 0..minorSegments) {
                val v = j.toFloat() / minorSegments
                val phi = v * 2f * PI.toFloat()
                val center = Vec3(majorRadius * cos(theta), 0f, majorRadius * sin(theta))
                val normal =
                    Vec3(
                        cos(phi) * cos(theta),
                        sin(phi),
                        cos(phi) * sin(theta),
                    )
                positions.add(center + normal * minorRadius)
                normals.add(normal)
                uvs.add(Vec2(u, v))
            }
        }
        val indices = mutableListOf<Int>()
        val rowWidth = minorSegments + 1
        for (i in 0 until majorSegments) {
            for (j in 0 until minorSegments) {
                val a = i * rowWidth + j
                val b = a + rowWidth
                val c = a + 1
                val d = b + 1
                indices.addAll(listOf(a, d, b, a, c, d))
            }
        }
        return AttributedMesh(positions, indices, normals, uvs)
    }

    public fun capsule(
        radius: Float = 0.5f,
        length: Float = 1f,
        segments: Int = 24,
    ): AttributedMesh {
        require(segments >= 4) { "segments must be >= 4" }
        val positions = mutableListOf<Vec3>()
        val normals = mutableListOf<Vec3>()
        val uvs = mutableListOf<Vec2>()
        val rings = segments
        for (ring in 0..rings) {
            val v = ring.toFloat() / rings
            val phi = v * PI.toFloat()
            val yOffset =
                when {
                    phi < PI.toFloat() / 2f -> length / 2f
                    else -> -length / 2f
                }
            val ringRadius = radius * sin(phi)
            val y = radius * cos(phi) + yOffset
            for (x in 0..segments) {
                val u = x.toFloat() / segments
                val theta = u * 2f * PI.toFloat()
                val normal = Vec3(-cos(theta) * sin(phi), cos(phi), sin(theta) * sin(phi))
                positions.add(Vec3(ringRadius * -cos(theta), y, ringRadius * sin(theta)))
                normals.add(normal)
                uvs.add(Vec2(u, 1f - v))
            }
        }
        val indices = mutableListOf<Int>()
        val rowWidth = segments + 1
        for (ring in 0 until rings) {
            for (x in 0 until segments) {
                val a = ring * rowWidth + x
                val b = a + 1
                val c = a + rowWidth
                val d = c + 1
                if (ring != 0) indices.addAll(listOf(a, d, b))
                if (ring != rings - 1) indices.addAll(listOf(a, c, d))
            }
        }
        return AttributedMesh(positions, indices, normals, uvs)
    }

    /** Heightfield grid from a height function over [0,1]x[0,1]. */
    public fun heightfield(
        size: Float,
        segments: Int,
        heightAt: (Float, Float) -> Float,
    ): AttributedMesh {
        require(segments >= 1) { "segments must be >= 1" }
        val positions = mutableListOf<Vec3>()
        val uvs = mutableListOf<Vec2>()
        for (z in 0..segments) {
            for (x in 0..segments) {
                val u = x.toFloat() / segments
                val v = z.toFloat() / segments
                positions.add(
                    Vec3((u - 0.5f) * size, heightAt(u, v), (v - 0.5f) * size),
                )
                uvs.add(Vec2(u, v))
            }
        }
        val indices = mutableListOf<Int>()
        val rowWidth = segments + 1
        for (z in 0 until segments) {
            for (x in 0 until segments) {
                val a = z * rowWidth + x
                val b = a + 1
                val c = a + rowWidth
                val d = c + 1
                indices.addAll(listOf(a, c, b, b, c, d))
            }
        }
        val normals = MeshOps.computeSmoothNormals(positions, indices)
        return AttributedMesh(positions, indices, normals, uvs)
    }
}

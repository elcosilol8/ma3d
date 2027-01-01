package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

// Triangle-mesh processing: quadric-error edge-collapse simplification,
// Laplacian/Taubin smoothing, vertex normals, tangent frames and topology
// analysis (manifold check, Euler characteristic, boundary loops).
//
// Flagship relevance: LOD generation for Emberfall-scale scenes, terrain
// and prop cleanup in Studio, normal/tangent generation for imported
// assets. Everything is deterministic — collapse order ties break by
// vertex index, never by hash iteration — so generated LODs are identical
// on every machine and in CI.

/** Indexed triangle mesh, positions as parallel arrays. */
public class TriangleMesh(
    public val positions: FloatArray,
    public val indices: IntArray,
) {
    init {
        require(positions.size % 3 == 0) { "positions must be xyz triples" }
        require(indices.size % 3 == 0) { "indices must be triangle triples" }
        require(indices.all { it in 0 until vertexCount }) { "index out of range" }
    }

    public val vertexCount: Int get() = positions.size / 3
    public val triangleCount: Int get() = indices.size / 3

    public fun vertex(index: Int): Vec3 =
        Vec3(
            positions[index * 3],
            positions[index * 3 + 1],
            positions[index * 3 + 2],
        )

    public fun triangle(index: Int): Triple<Int, Int, Int> =
        Triple(
            indices[index * 3],
            indices[index * 3 + 1],
            indices[index * 3 + 2],
        )

    public fun bounds(): Aabb3 {
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var minZ = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxZ = Float.NEGATIVE_INFINITY
        for (i in 0 until vertexCount) {
            minX = minOf(minX, positions[i * 3])
            minY = minOf(minY, positions[i * 3 + 1])
            minZ = minOf(minZ, positions[i * 3 + 2])
            maxX = maxOf(maxX, positions[i * 3])
            maxY = maxOf(maxY, positions[i * 3 + 1])
            maxZ = maxOf(maxZ, positions[i * 3 + 2])
        }
        return Aabb3(Vec3(minX, minY, minZ), Vec3(maxX, maxY, maxZ))
    }

    public fun surfaceArea(): Double {
        var area = 0.0
        for (t in 0 until triangleCount) {
            val (a, b, c) = triangle(t)
            val ab = vertex(b) - vertex(a)
            val ac = vertex(c) - vertex(a)
            area += 0.5 * ab.cross(ac).length()
        }
        return area
    }

    /** Signed volume; positive for outward-wound closed meshes. */
    public fun signedVolume(): Double {
        var volume = 0.0
        for (t in 0 until triangleCount) {
            val (a, b, c) = triangle(t)
            val va = vertex(a)
            val vb = vertex(b)
            val vc = vertex(c)
            volume += va.dot(vb.cross(vc)).toDouble() / 6.0
        }
        return volume
    }

    /** Deterministic fingerprint over positions (bits) and indices. */
    public fun fingerprint(): Long {
        var hash = -3750763034362895579L

        fun mix(value: Long) {
            hash = (hash xor value) * 1099511628211L
        }
        for (value in positions) mix(value.toRawBits().toLong())
        for (index in indices) mix(index.toLong())
        return hash
    }

    public companion object {
        /** UV sphere with shared pole vertices; deterministic order. */
        public fun uvSphere(
            radius: Float,
            widthSegments: Int,
            heightSegments: Int,
        ): TriangleMesh {
            require(widthSegments >= 3 && heightSegments >= 2) { "segments too small" }
            val positions = mutableListOf<Float>()
            val indices = mutableListOf<Int>()
            // Top pole, then rings, then bottom pole.
            positions.addAll(listOf(0f, radius, 0f))
            for (y in 1 until heightSegments) {
                val phi = (y.toFloat() / heightSegments * Math.PI).toFloat()
                for (x in 0 until widthSegments) {
                    val theta = (x.toFloat() / widthSegments * 2.0 * Math.PI).toFloat()
                    positions.add(radius * kotlin.math.sin(phi) * kotlin.math.cos(theta))
                    positions.add(radius * kotlin.math.cos(phi))
                    positions.add(radius * kotlin.math.sin(phi) * kotlin.math.sin(theta))
                }
            }
            val bottomPole = positions.size / 3
            positions.addAll(listOf(0f, -radius, 0f))

            fun ringVertex(
                ring: Int,
                x: Int,
            ): Int = 1 + (ring - 1) * widthSegments + (x % widthSegments)
            // Top fan.
            for (x in 0 until widthSegments) {
                indices.add(0)
                indices.add(ringVertex(1, x + 1))
                indices.add(ringVertex(1, x))
            }
            // Middle quads.
            for (ring in 1 until heightSegments - 1) {
                for (x in 0 until widthSegments) {
                    val a = ringVertex(ring, x)
                    val b = ringVertex(ring, x + 1)
                    val c = ringVertex(ring + 1, x)
                    val d = ringVertex(ring + 1, x + 1)
                    indices.add(a)
                    indices.add(b)
                    indices.add(c)
                    indices.add(b)
                    indices.add(d)
                    indices.add(c)
                }
            }
            // Bottom fan.
            val lastRing = heightSegments - 1
            for (x in 0 until widthSegments) {
                indices.add(bottomPole)
                indices.add(ringVertex(lastRing, x))
                indices.add(ringVertex(lastRing, x + 1))
            }
            return TriangleMesh(positions.toFloatArray(), indices.toIntArray())
        }

        /** Axis-aligned box centred at origin with outward winding. */
        public fun box(
            sizeX: Float,
            sizeY: Float,
            sizeZ: Float,
        ): TriangleMesh {
            val x = sizeX / 2
            val y = sizeY / 2
            val z = sizeZ / 2
            val corners =
                arrayOf(
                    Vec3(-x, -y, -z),
                    Vec3(x, -y, -z),
                    Vec3(x, y, -z),
                    Vec3(-x, y, -z),
                    Vec3(-x, -y, z),
                    Vec3(x, -y, z),
                    Vec3(x, y, z),
                    Vec3(-x, y, z),
                )
            val faces =
                arrayOf(
                    intArrayOf(0, 2, 1, 0, 3, 2), // -Z
                    intArrayOf(4, 5, 6, 4, 6, 7), // +Z
                    intArrayOf(0, 1, 5, 0, 5, 4), // -Y
                    intArrayOf(3, 7, 6, 3, 6, 2), // +Y
                    intArrayOf(0, 4, 7, 0, 7, 3), // -X
                    intArrayOf(1, 2, 6, 1, 6, 5), // +X
                )
            val positions = FloatArray(24)
            for (i in corners.indices) {
                positions[i * 3] = corners[i].x
                positions[i * 3 + 1] = corners[i].y
                positions[i * 3 + 2] = corners[i].z
            }
            val indices = faces.flatMap { it.toList() }.toIntArray()
            return TriangleMesh(positions, indices)
        }
    }
}

/** Topology summary of a mesh. */
public data class MeshTopology(
    public val vertexCount: Int,
    public val edgeCount: Int,
    public val triangleCount: Int,
    public val boundaryEdgeCount: Int,
    public val nonManifoldEdgeCount: Int,
    public val degenerateTriangleCount: Int,
    public val eulerCharacteristic: Int,
) {
    public val isClosedManifold: Boolean
        get() = boundaryEdgeCount == 0 && nonManifoldEdgeCount == 0

    /** Genus for a closed orientable manifold: g = (2 - chi) / 2. */
    public val genus: Int get() = (2 - eulerCharacteristic) / 2
}

public object MeshAnalysis {
    /** Undirected edge key packed into a Long. */
    internal fun edgeKey(
        a: Int,
        b: Int,
    ): Long {
        val lo = minOf(a, b)
        val hi = maxOf(a, b)
        return (lo.toLong() shl 32) or (hi.toLong() and 0xFFFFFFFFL)
    }

    public fun topology(mesh: TriangleMesh): MeshTopology {
        val edgeUse = HashMap<Long, Int>()
        var degenerate = 0
        for (t in 0 until mesh.triangleCount) {
            val (a, b, c) = mesh.triangle(t)
            if (a == b || b == c || a == c) {
                degenerate++
                continue
            }
            val ab = mesh.vertex(b) - mesh.vertex(a)
            val ac = mesh.vertex(c) - mesh.vertex(a)
            if (ab.cross(ac).lengthSquared() == 0f) degenerate++
            for ((u, v) in listOf(a to b, b to c, c to a)) {
                val key = edgeKey(u, v)
                edgeUse[key] = (edgeUse[key] ?: 0) + 1
            }
        }
        val boundary = edgeUse.values.count { it == 1 }
        val nonManifold = edgeUse.values.count { it > 2 }
        return MeshTopology(
            vertexCount = mesh.vertexCount,
            edgeCount = edgeUse.size,
            triangleCount = mesh.triangleCount,
            boundaryEdgeCount = boundary,
            nonManifoldEdgeCount = nonManifold,
            degenerateTriangleCount = degenerate,
            eulerCharacteristic = mesh.vertexCount - edgeUse.size + mesh.triangleCount,
        )
    }

    /** Vertex adjacency, sorted neighbour lists (deterministic). */
    public fun adjacency(mesh: TriangleMesh): List<IntArray> {
        val sets = Array(mesh.vertexCount) { sortedSetOf<Int>() }
        for (t in 0 until mesh.triangleCount) {
            val (a, b, c) = mesh.triangle(t)
            sets[a].add(b)
            sets[a].add(c)
            sets[b].add(a)
            sets[b].add(c)
            sets[c].add(a)
            sets[c].add(b)
        }
        return sets.map { it.toIntArray() }
    }

    /** Area-weighted smooth vertex normals. */
    public fun vertexNormals(mesh: TriangleMesh): FloatArray {
        val normals = FloatArray(mesh.positions.size)
        for (t in 0 until mesh.triangleCount) {
            val (a, b, c) = mesh.triangle(t)
            val ab = mesh.vertex(b) - mesh.vertex(a)
            val ac = mesh.vertex(c) - mesh.vertex(a)
            val normal = ab.cross(ac)
            for (vertex in listOf(a, b, c)) {
                normals[vertex * 3] += normal.x
                normals[vertex * 3 + 1] += normal.y
                normals[vertex * 3 + 2] += normal.z
            }
        }
        for (i in 0 until mesh.vertexCount) {
            val nx = normals[i * 3]
            val ny = normals[i * 3 + 1]
            val nz = normals[i * 3 + 2]
            val length = sqrt(nx * nx + ny * ny + nz * nz)
            if (length > 0f) {
                normals[i * 3] = nx / length
                normals[i * 3 + 1] = ny / length
                normals[i * 3 + 2] = nz / length
            }
        }
        return normals
    }

    /**
     * Tangent frames from UVs (Lengyel's method): returns xyz tangent +
     * handedness w per vertex, orthogonalised against [normals].
     */
    public fun tangents(
        mesh: TriangleMesh,
        uvs: FloatArray,
        normals: FloatArray,
    ): FloatArray {
        require(uvs.size == mesh.vertexCount * 2) { "uv count mismatch" }
        require(normals.size == mesh.positions.size) { "normal count mismatch" }
        val tan1 = FloatArray(mesh.positions.size)
        val tan2 = FloatArray(mesh.positions.size)
        for (t in 0 until mesh.triangleCount) {
            val (a, b, c) = mesh.triangle(t)
            val pa = mesh.vertex(a)
            val pb = mesh.vertex(b)
            val pc = mesh.vertex(c)
            val duv1x = uvs[b * 2] - uvs[a * 2]
            val duv1y = uvs[b * 2 + 1] - uvs[a * 2 + 1]
            val duv2x = uvs[c * 2] - uvs[a * 2]
            val duv2y = uvs[c * 2 + 1] - uvs[a * 2 + 1]
            val determinant = duv1x * duv2y - duv2x * duv1y
            if (abs(determinant) < 1e-12f) continue
            val r = 1f / determinant
            val edge1 = pb - pa
            val edge2 = pc - pa
            val sDir =
                Vec3(
                    (edge1.x * duv2y - edge2.x * duv1y) * r,
                    (edge1.y * duv2y - edge2.y * duv1y) * r,
                    (edge1.z * duv2y - edge2.z * duv1y) * r,
                )
            val tDir =
                Vec3(
                    (edge2.x * duv1x - edge1.x * duv2x) * r,
                    (edge2.y * duv1x - edge1.y * duv2x) * r,
                    (edge2.z * duv1x - edge1.z * duv2x) * r,
                )
            for (vertex in listOf(a, b, c)) {
                tan1[vertex * 3] += sDir.x
                tan1[vertex * 3 + 1] += sDir.y
                tan1[vertex * 3 + 2] += sDir.z
                tan2[vertex * 3] += tDir.x
                tan2[vertex * 3 + 1] += tDir.y
                tan2[vertex * 3 + 2] += tDir.z
            }
        }
        val out = FloatArray(mesh.vertexCount * 4)
        for (i in 0 until mesh.vertexCount) {
            val normal = Vec3(normals[i * 3], normals[i * 3 + 1], normals[i * 3 + 2])
            val tangent = Vec3(tan1[i * 3], tan1[i * 3 + 1], tan1[i * 3 + 2])
            val bitangent = Vec3(tan2[i * 3], tan2[i * 3 + 1], tan2[i * 3 + 2])
            // Gram-Schmidt orthogonalisation.
            val orthogonal = tangent - normal * normal.dot(tangent)
            val length = orthogonal.length()
            val unit = if (length > 1e-12f) orthogonal / length else arbitraryPerpendicular(normal)
            val handedness = if (normal.cross(tangent).dot(bitangent) < 0f) -1f else 1f
            out[i * 4] = unit.x
            out[i * 4 + 1] = unit.y
            out[i * 4 + 2] = unit.z
            out[i * 4 + 3] = handedness
        }
        return out
    }

    private fun arbitraryPerpendicular(normal: Vec3): Vec3 {
        val axis = if (abs(normal.x) < 0.9f) Vec3(1f, 0f, 0f) else Vec3(0f, 1f, 0f)
        val perpendicular = axis - normal * normal.dot(axis)
        val length = perpendicular.length()
        return if (length > 0f) perpendicular / length else Vec3(1f, 0f, 0f)
    }

    /**
     * Taubin smoothing (lambda/mu pair): shrinks far less than plain
     * Laplacian while removing high-frequency noise. [iterations] passes,
     * boundary vertices can be pinned.
     */
    public fun taubinSmooth(
        mesh: TriangleMesh,
        iterations: Int,
        lambda: Float = 0.5f,
        mu: Float = -0.53f,
        pinBoundary: Boolean = true,
    ): TriangleMesh {
        require(iterations >= 0) { "iterations must be >= 0" }
        val neighbours = adjacency(mesh)
        val pinned = if (pinBoundary) boundaryVertices(mesh) else BooleanArray(mesh.vertexCount)
        var positions = mesh.positions.copyOf()
        repeat(iterations) {
            positions = laplacianStep(positions, neighbours, pinned, lambda)
            positions = laplacianStep(positions, neighbours, pinned, mu)
        }
        return TriangleMesh(positions, mesh.indices.copyOf())
    }

    public fun laplacianSmooth(
        mesh: TriangleMesh,
        iterations: Int,
        lambda: Float = 0.5f,
        pinBoundary: Boolean = true,
    ): TriangleMesh {
        val neighbours = adjacency(mesh)
        val pinned = if (pinBoundary) boundaryVertices(mesh) else BooleanArray(mesh.vertexCount)
        var positions = mesh.positions.copyOf()
        repeat(iterations) {
            positions = laplacianStep(positions, neighbours, pinned, lambda)
        }
        return TriangleMesh(positions, mesh.indices.copyOf())
    }

    private fun laplacianStep(
        positions: FloatArray,
        neighbours: List<IntArray>,
        pinned: BooleanArray,
        factor: Float,
    ): FloatArray {
        val out = positions.copyOf()
        for (vertex in neighbours.indices) {
            if (pinned[vertex] || neighbours[vertex].isEmpty()) continue
            var cx = 0f
            var cy = 0f
            var cz = 0f
            for (neighbour in neighbours[vertex]) {
                cx += positions[neighbour * 3]
                cy += positions[neighbour * 3 + 1]
                cz += positions[neighbour * 3 + 2]
            }
            val count = neighbours[vertex].size.toFloat()
            out[vertex * 3] = positions[vertex * 3] + factor * (cx / count - positions[vertex * 3])
            out[vertex * 3 + 1] =
                positions[vertex * 3 + 1] + factor * (cy / count - positions[vertex * 3 + 1])
            out[vertex * 3 + 2] =
                positions[vertex * 3 + 2] + factor * (cz / count - positions[vertex * 3 + 2])
        }
        return out
    }

    /** Vertices touching a boundary edge (edge used by one triangle). */
    public fun boundaryVertices(mesh: TriangleMesh): BooleanArray {
        val edgeUse = HashMap<Long, Int>()
        val edgeEnds = HashMap<Long, Pair<Int, Int>>()
        for (t in 0 until mesh.triangleCount) {
            val (a, b, c) = mesh.triangle(t)
            for ((u, v) in listOf(a to b, b to c, c to a)) {
                val key = edgeKey(u, v)
                edgeUse[key] = (edgeUse[key] ?: 0) + 1
                edgeEnds[key] = u to v
            }
        }
        val boundary = BooleanArray(mesh.vertexCount)
        for ((key, count) in edgeUse) {
            if (count == 1) {
                val (u, v) = edgeEnds.getValue(key)
                boundary[u] = true
                boundary[v] = true
            }
        }
        return boundary
    }
}

/** Symmetric 4x4 quadric for QEM simplification (upper triangle stored). */
internal class Quadric {
    val m: DoubleArray = DoubleArray(10)

    fun addPlane(
        a: Double,
        b: Double,
        c: Double,
        d: Double,
        weight: Double,
    ) {
        val p = doubleArrayOf(a, b, c, d)
        var index = 0
        for (i in 0 until 4) {
            for (j in i until 4) {
                m[index++] += weight * p[i] * p[j]
            }
        }
    }

    fun add(other: Quadric) {
        for (i in m.indices) m[i] += other.m[i]
    }

    /** Point minimising the quadric, or null when the system is singular. */
    fun optimalPoint(): Vec3? {
        // Solve A x = -b, A = top-left 3x3, b = (m03, m13, m23).
        val a00 = m[0]
        val a01 = m[1]
        val a02 = m[2]
        val a11 = m[4]
        val a12 = m[5]
        val a22 = m[7]
        val determinant =
            a00 * (a11 * a22 - a12 * a12) -
                a01 * (a01 * a22 - a12 * a02) +
                a02 * (a01 * a12 - a11 * a02)
        if (abs(determinant) < 1e-14) return null
        val bx = -m[3]
        val by = -m[6]
        val bz = -m[8]
        val x =
            (
                bx * (a11 * a22 - a12 * a12) -
                    a01 * (by * a22 - a12 * bz) +
                    a02 * (by * a12 - a11 * bz)
            ) / determinant
        val y =
            (
                a00 * (by * a22 - a12 * bz) -
                    bx * (a01 * a22 - a12 * a02) +
                    a02 * (a01 * bz - by * a02)
            ) / determinant
        val z =
            (
                a00 * (a11 * bz - by * a12) -
                    a01 * (a01 * bz - by * a02) +
                    bx * (a01 * a12 - a11 * a02)
            ) / determinant
        if (!x.isFinite() || !y.isFinite() || !z.isFinite()) return null
        return Vec3(x.toFloat(), y.toFloat(), z.toFloat())
    }

    fun copy(): Quadric {
        val quadric = Quadric()
        m.copyInto(quadric.m)
        return quadric
    }

    /** Error at point (x,y,z): v^T Q v with v=(x,y,z,1). */
    fun error(
        x: Double,
        y: Double,
        z: Double,
    ): Double {
        val v = doubleArrayOf(x, y, z, 1.0)
        var sum = 0.0
        var index = 0
        for (i in 0 until 4) {
            for (j in i until 4) {
                val coefficient = if (i == j) 1.0 else 2.0
                sum += coefficient * m[index++] * v[i] * v[j]
            }
        }
        return sum
    }
}

/**
 * Quadric-error-metric edge-collapse simplification (Garland-Heckbert).
 * Collapses cheapest edges first until [targetTriangles] remain or the
 * error exceeds [maxError]. Deterministic tie-breaking by (error, a, b).
 */
public object MeshSimplifier {
    /** Mutable simplification state, grouped to keep steps readable. */
    private class State(
        mesh: TriangleMesh,
        preserveBoundary: Boolean,
    ) {
        val positions: Array<Vec3> = Array(mesh.vertexCount) { mesh.vertex(it) }
        val alive: BooleanArray = BooleanArray(mesh.vertexCount) { true }
        val triangles: MutableList<Triple<Int, Int, Int>> =
            MutableList(mesh.triangleCount) { mesh.triangle(it) }
        val triangleAlive: BooleanArray = BooleanArray(mesh.triangleCount) { true }
        val quadrics: Array<Quadric> = buildQuadrics(mesh, positions, triangles)
        val boundary: BooleanArray =
            if (preserveBoundary) {
                MeshAnalysis.boundaryVertices(mesh)
            } else {
                BooleanArray(mesh.vertexCount)
            }
        var aliveTriangles: Int = mesh.triangleCount
    }

    private fun buildQuadrics(
        mesh: TriangleMesh,
        positions: Array<Vec3>,
        triangles: List<Triple<Int, Int, Int>>,
    ): Array<Quadric> {
        val quadrics = Array(mesh.vertexCount) { Quadric() }
        for ((a, b, c) in triangles) {
            val pa = positions[a]
            val normal = (positions[b] - pa).cross(positions[c] - pa)
            val area2 = normal.length()
            if (area2 == 0f) continue
            val unit = normal / area2
            val d = -unit.dot(pa).toDouble()
            val weight = area2.toDouble() / 2.0
            for (vertex in listOf(a, b, c)) {
                quadrics[vertex].addPlane(
                    unit.x.toDouble(),
                    unit.y.toDouble(),
                    unit.z.toDouble(),
                    d,
                    weight,
                )
            }
        }
        return quadrics
    }

    public fun simplify(
        mesh: TriangleMesh,
        targetTriangles: Int,
        maxError: Double = Double.POSITIVE_INFINITY,
        preserveBoundary: Boolean = true,
    ): TriangleMesh {
        require(targetTriangles >= 0) { "targetTriangles must be >= 0" }
        if (mesh.triangleCount <= targetTriangles) return mesh
        val state = State(mesh, preserveBoundary)
        var guard = 0
        while (state.aliveTriangles > targetTriangles && guard++ < mesh.vertexCount) {
            // Cheapest legal collapse, recomputed each iteration: O(V*E)
            // worst case, fine for Studio-scale meshes and exactly
            // deterministic.
            val best = cheapestCollapse(state) ?: break
            if (best.error > maxError) break
            applyCollapse(state, best)
        }
        return compact(state)
    }

    private class Collapse(
        val a: Int,
        val b: Int,
        val point: Vec3,
        val error: Double,
    )

    private fun cheapestCollapse(state: State): Collapse? {
        val edges = sortedSetOf<Long>()
        for (t in state.triangles.indices) {
            if (!state.triangleAlive[t]) continue
            val (a, b, c) = state.triangles[t]
            edges.add(MeshAnalysis.edgeKey(a, b))
            edges.add(MeshAnalysis.edgeKey(b, c))
            edges.add(MeshAnalysis.edgeKey(c, a))
        }
        var best: Collapse? = null
        for (key in edges) {
            val a = (key ushr 32).toInt()
            val b = (key and 0xFFFFFFFFL).toInt()
            if (!state.alive[a] || !state.alive[b]) continue
            if (state.boundary[a] && state.boundary[b]) continue
            val candidate = collapseCandidate(state, a, b)
            if (best == null || candidate.error < best.error - 1e-15) {
                best = candidate
            }
        }
        return best
    }

    private fun collapseCandidate(
        state: State,
        a: Int,
        b: Int,
    ): Collapse {
        val combined = state.quadrics[a].copy().also { it.add(state.quadrics[b]) }
        val candidates =
            mutableListOf(
                state.positions[a],
                state.positions[b],
                (state.positions[a] + state.positions[b]) * 0.5f,
            )
        combined.optimalPoint()?.let { candidates.add(it) }
        var bestPoint = candidates[0]
        var bestError = Double.POSITIVE_INFINITY
        for (candidate in candidates) {
            val error =
                combined.error(
                    candidate.x.toDouble(),
                    candidate.y.toDouble(),
                    candidate.z.toDouble(),
                )
            if (error < bestError) {
                bestError = error
                bestPoint = candidate
            }
        }
        return Collapse(a, b, bestPoint, bestError)
    }

    private fun applyCollapse(
        state: State,
        collapse: Collapse,
    ) {
        // Collapse b into a at the chosen point.
        state.positions[collapse.a] = collapse.point
        state.quadrics[collapse.a].add(state.quadrics[collapse.b])
        state.alive[collapse.b] = false
        for (t in state.triangles.indices) {
            if (!state.triangleAlive[t]) continue
            val (a, b, c) = state.triangles[t]
            val na = if (a == collapse.b) collapse.a else a
            val nb = if (b == collapse.b) collapse.a else b
            val nc = if (c == collapse.b) collapse.a else c
            if (na == nb || nb == nc || na == nc) {
                state.triangleAlive[t] = false
                state.aliveTriangles--
            } else {
                state.triangles[t] = Triple(na, nb, nc)
            }
        }
    }

    private fun compact(state: State): TriangleMesh {
        val remap = IntArray(state.positions.size) { -1 }
        val outPositions = mutableListOf<Float>()
        for (vertex in state.positions.indices) {
            if (state.alive[vertex]) {
                remap[vertex] = outPositions.size / 3
                outPositions.add(state.positions[vertex].x)
                outPositions.add(state.positions[vertex].y)
                outPositions.add(state.positions[vertex].z)
            }
        }
        val outIndices = mutableListOf<Int>()
        for (t in state.triangles.indices) {
            if (!state.triangleAlive[t]) continue
            val (a, b, c) = state.triangles[t]
            outIndices.add(remap[a])
            outIndices.add(remap[b])
            outIndices.add(remap[c])
        }
        return TriangleMesh(outPositions.toFloatArray(), outIndices.toIntArray())
    }

    /** Builds a LOD chain: each level roughly [ratio] of the previous. */
    public fun lodChain(
        mesh: TriangleMesh,
        levels: Int,
        ratio: Double = 0.5,
    ): List<TriangleMesh> {
        require(levels >= 1) { "levels must be >= 1" }
        require(ratio in 0.05..0.95) { "ratio must be in (0,1)" }
        val chain = mutableListOf(mesh)
        var current = mesh
        repeat(levels - 1) {
            val target = max(4, (current.triangleCount * ratio).toInt())
            current = simplify(current, target)
            chain.add(current)
        }
        return chain
    }
}

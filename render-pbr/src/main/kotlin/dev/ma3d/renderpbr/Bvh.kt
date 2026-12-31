package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Axis-aligned bounding box used by the BVH and by frustum/ray queries. */
public data class Aabb(
    public val min: Vec3,
    public val max: Vec3,
) {
    init {
        require(min.x <= max.x && min.y <= max.y && min.z <= max.z) { "Aabb min must be <= max" }
    }

    public val center: Vec3 get() = (min + max) * 0.5f
    public val extents: Vec3 get() = max - min
    public val surfaceArea: Float
        get() {
            val e = extents
            return 2f * (e.x * e.y + e.y * e.z + e.z * e.x)
        }
    public val volume: Float get() = extents.let { it.x * it.y * it.z }

    public fun union(other: Aabb): Aabb = Aabb(min.componentMin(other.min), max.componentMax(other.max))

    public fun expanded(margin: Float): Aabb {
        require(margin >= 0f) { "margin must be >= 0" }
        val m = Vec3(margin, margin, margin)
        return Aabb(min - m, max + m)
    }

    public fun contains(point: Vec3): Boolean = point.x in min.x..max.x && point.y in min.y..max.y && point.z in min.z..max.z

    public fun overlaps(other: Aabb): Boolean =
        min.x <= other.max.x &&
            max.x >= other.min.x &&
            min.y <= other.max.y &&
            max.y >= other.min.y &&
            min.z <= other.max.z &&
            max.z >= other.min.z

    /** Slab test. Returns entry t (may be < tMin if origin inside) or null on miss. */
    public fun rayEntry(
        ray: Ray,
        tMin: Float,
        tMax: Float,
    ): Float? {
        var near = tMin
        var far = tMax
        val o = floatArrayOf(ray.origin.x, ray.origin.y, ray.origin.z)
        val d = floatArrayOf(ray.direction.x, ray.direction.y, ray.direction.z)
        val lo = floatArrayOf(min.x, min.y, min.z)
        val hi = floatArrayOf(max.x, max.y, max.z)
        for (axis in 0..2) {
            if (abs(d[axis]) < 1e-12f) {
                if (o[axis] < lo[axis] || o[axis] > hi[axis]) return null
            } else {
                val inv = 1f / d[axis]
                var t0 = (lo[axis] - o[axis]) * inv
                var t1 = (hi[axis] - o[axis]) * inv
                if (t0 > t1) {
                    val tmp = t0
                    t0 = t1
                    t1 = tmp
                }
                near = max(near, t0)
                far = min(far, t1)
                if (near > far) return null
            }
        }
        return near
    }

    public companion object {
        public fun ofPoints(points: List<Vec3>): Aabb {
            require(points.isNotEmpty()) { "ofPoints needs at least one point" }
            var lo = points[0]
            var hi = points[0]
            for (p in points) {
                lo = lo.componentMin(p)
                hi = hi.componentMax(p)
            }
            return Aabb(lo, hi)
        }

        public fun aroundSphere(
            center: Vec3,
            radius: Float,
        ): Aabb {
            require(radius >= 0f) { "radius must be >= 0" }
            val r = Vec3(radius, radius, radius)
            return Aabb(center - r, center + r)
        }
    }
}

/** Bounds of an analytic primitive; infinite primitives report null. */
public fun Primitive.bounds(): Aabb? =
    when (this) {
        is Sphere -> Aabb.aroundSphere(center, radius)
        is Box -> Aabb(min, max)
        is GroundPlane -> null
        is Triangle -> Aabb.ofPoints(listOf(a, b, c)).expanded(1e-5f)
        is Capsule -> Aabb.ofPoints(listOf(a, b)).expanded(radius)
    }

/** Single triangle, Moller-Trumbore intersection, optional smooth vertex normals/uv. */
public data class Triangle(
    public val a: Vec3,
    public val b: Vec3,
    public val c: Vec3,
    override val material: PbrMaterial,
    public val normalA: Vec3? = null,
    public val normalB: Vec3? = null,
    public val normalC: Vec3? = null,
) : Primitive {
    public fun geometricNormal(): Vec3 {
        val n = (b - a).cross(c - a)
        val len = n.length()
        return if (len == 0f) Vec3.UP else n / len
    }

    public fun area(): Float = (b - a).cross(c - a).length() * 0.5f

    /** Barycentric coordinates of [point] projected on the triangle plane. */
    public fun barycentric(point: Vec3): Vec3 {
        val v0 = b - a
        val v1 = c - a
        val v2 = point - a
        val d00 = v0.dot(v0)
        val d01 = v0.dot(v1)
        val d11 = v1.dot(v1)
        val d20 = v2.dot(v0)
        val d21 = v2.dot(v1)
        val denom = d00 * d11 - d01 * d01
        if (abs(denom) < 1e-12f) return Vec3(1f, 0f, 0f)
        val v = (d11 * d20 - d01 * d21) / denom
        val w = (d00 * d21 - d01 * d20) / denom
        return Vec3(1f - v - w, v, w)
    }

    override fun intersect(
        ray: Ray,
        tMin: Float,
    ): Hit? {
        val edge1 = b - a
        val edge2 = c - a
        val pvec = ray.direction.cross(edge2)
        val det = edge1.dot(pvec)
        if (abs(det) < 1e-9f) return null
        val invDet = 1f / det
        val tvec = ray.origin - a
        val u = tvec.dot(pvec) * invDet
        if (u < 0f || u > 1f) return null
        val qvec = tvec.cross(edge1)
        val v = ray.direction.dot(qvec) * invDet
        if (v < 0f || u + v > 1f) return null
        val t = edge2.dot(qvec) * invDet
        if (t <= tMin) return null
        val point = ray.at(t)
        val w = 1f - u - v
        val normal =
            if (normalA != null && normalB != null && normalC != null) {
                val n = normalA * w + normalB * u + normalC * v
                if (n.lengthSquared() == 0f) geometricNormal() else n.normalized()
            } else {
                geometricNormal()
            }
        val facing = if (normal.dot(ray.direction) > 0f) -normal else normal
        return Hit(t, point, facing, material, material.albedo)
    }
}

/** Capsule between segment [a]-[b] with [radius]; analytic via closest-point quadratic. */
public data class Capsule(
    public val a: Vec3,
    public val b: Vec3,
    public val radius: Float,
    override val material: PbrMaterial,
) : Primitive {
    init {
        require(radius > 0f) { "radius must be positive" }
    }

    override fun intersect(
        ray: Ray,
        tMin: Float,
    ): Hit? {
        // Sample-free approach: solve against the infinite cylinder, then clamp,
        // falling back to the two end spheres; take the closest valid candidate.
        var best: Hit? = null

        fun consider(candidate: Hit?) {
            if (candidate != null && (best == null || candidate.t < best!!.t)) best = candidate
        }
        consider(Sphere(a, radius, material).intersect(ray, tMin))
        consider(Sphere(b, radius, material).intersect(ray, tMin))
        val axis = b - a
        val axisLenSq = axis.lengthSquared()
        if (axisLenSq > 0f) {
            val axisDir = axis / sqrt(axisLenSq)
            val oc = ray.origin - a
            val dPerp = ray.direction - axisDir * ray.direction.dot(axisDir)
            val oPerp = oc - axisDir * oc.dot(axisDir)
            val qa = dPerp.dot(dPerp)
            if (qa > 1e-12f) {
                val halfB = oPerp.dot(dPerp)
                val qc = oPerp.dot(oPerp) - radius * radius
                val disc = halfB * halfB - qa * qc
                if (disc >= 0f) {
                    val root = sqrt(disc)
                    for (t in floatArrayOf((-halfB - root) / qa, (-halfB + root) / qa)) {
                        if (t <= tMin) continue
                        val point = ray.at(t)
                        val s = (point - a).dot(axisDir)
                        if (s < 0f || s > sqrt(axisLenSq)) continue
                        val closest = a + axisDir * s
                        val normal = (point - closest) / radius
                        consider(Hit(t, point, normal, material, material.albedo))
                        break
                    }
                }
            }
        }
        return best
    }
}

/**
 * Bounding-volume hierarchy over bounded primitives with SAH-binned splits.
 * Unbounded primitives (ground planes) are kept in a side list tested linearly.
 * Traversal is iterative and deterministic; results match brute force exactly
 * (same closest-hit rule, ties keep the earlier primitive in input order).
 */
public class Bvh(
    primitives: List<Primitive>,
    public val leafSize: Int = 4,
) {
    init {
        require(leafSize >= 1) { "leafSize must be >= 1" }
    }

    private class Node(
        val bounds: Aabb,
        val left: Node?,
        val right: Node?,
        val items: List<Int>,
    )

    private val all: List<Primitive> = primitives.toList()
    private val unbounded: List<Int>
    private val root: Node?

    public val primitiveCount: Int get() = all.size
    public var nodeCount: Int = 0
        private set
    public var maxDepth: Int = 0
        private set

    init {
        val bounded = mutableListOf<Int>()
        val free = mutableListOf<Int>()
        all.forEachIndexed { index, primitive ->
            if (primitive.bounds() == null) free.add(index) else bounded.add(index)
        }
        unbounded = free
        root = if (bounded.isEmpty()) null else build(bounded, 0)
    }

    private fun boundsOf(indices: List<Int>): Aabb {
        var result: Aabb? = null
        for (index in indices) {
            val b = all[index].bounds() ?: continue
            result = result?.union(b) ?: b
        }
        return result ?: Aabb(Vec3.ZERO, Vec3.ZERO)
    }

    private fun build(
        indices: List<Int>,
        depth: Int,
    ): Node {
        nodeCount++
        maxDepth = max(maxDepth, depth)
        val bounds = boundsOf(indices)
        if (indices.size <= leafSize) return Node(bounds, null, null, indices)
        // Binned SAH over the widest centroid axis.
        val centroids = indices.map { all[it].bounds()!!.center }
        val centroidBounds = Aabb.ofPoints(centroids)
        val extents = centroidBounds.extents
        val axis =
            when {
                extents.x >= extents.y && extents.x >= extents.z -> 0
                extents.y >= extents.z -> 1
                else -> 2
            }

        fun coord(v: Vec3): Float =
            when (axis) {
                0 -> v.x
                1 -> v.y
                else -> v.z
            }
        val lo = coord(centroidBounds.min)
        val hi = coord(centroidBounds.max)
        if (hi - lo < 1e-9f) return Node(bounds, null, null, indices)
        val binCount = 8
        val binItems = Array(binCount) { mutableListOf<Int>() }
        for ((position, index) in indices.withIndex()) {
            val t = (coord(centroids[position]) - lo) / (hi - lo)
            val bin = min(binCount - 1, (t * binCount).toInt())
            binItems[bin].add(index)
        }
        var bestSplit = -1
        var bestCost = Float.POSITIVE_INFINITY
        for (split in 0 until binCount - 1) {
            val leftItems = (0..split).flatMap { binItems[it] }
            val rightItems = (split + 1 until binCount).flatMap { binItems[it] }
            if (leftItems.isEmpty() || rightItems.isEmpty()) continue
            val cost =
                boundsOf(leftItems).surfaceArea * leftItems.size +
                    boundsOf(rightItems).surfaceArea * rightItems.size
            if (cost < bestCost) {
                bestCost = cost
                bestSplit = split
            }
        }
        if (bestSplit < 0) return Node(bounds, null, null, indices)
        val leftItems = (0..bestSplit).flatMap { binItems[it] }
        val rightItems = (bestSplit + 1 until binCount).flatMap { binItems[it] }
        // Guard against degenerate SAH choices that do not shrink the problem.
        if (leftItems.size == indices.size || rightItems.size == indices.size) {
            val sorted = indices.sortedBy { coord(all[it].bounds()!!.center) }
            val mid = sorted.size / 2
            return Node(
                bounds,
                build(sorted.subList(0, mid), depth + 1),
                build(sorted.subList(mid, sorted.size), depth + 1),
                emptyList(),
            )
        }
        return Node(bounds, build(leftItems, depth + 1), build(rightItems, depth + 1), emptyList())
    }

    /** Closest hit, identical semantics to [PbrScene.closestHit]. */
    public fun closestHit(
        ray: Ray,
        tMin: Float = PbrScene.DEFAULT_T_MIN,
    ): Hit? {
        var best: Hit? = null
        var bestIndex = Int.MAX_VALUE

        fun consider(index: Int) {
            val hit = all[index].intersect(ray, tMin) ?: return
            val current = best
            if (current == null || hit.t < current.t || (hit.t == current.t && index < bestIndex)) {
                best = hit
                bestIndex = index
            }
        }
        for (index in unbounded) consider(index)
        val start = root ?: return best
        val stack = ArrayDeque<Node>()
        stack.addLast(start)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            val limit = best?.t ?: Float.POSITIVE_INFINITY
            if (node.bounds.rayEntry(ray, tMin, limit) == null) continue
            if (node.left == null) {
                for (index in node.items) consider(index)
            } else {
                // Visit nearer child first for better pruning (order does not
                // affect the result thanks to the tie rule in consider()).
                val leftEntry = node.left.bounds.rayEntry(ray, tMin, limit)
                val rightEntry = node.right!!.bounds.rayEntry(ray, tMin, limit)
                if (leftEntry != null && rightEntry != null) {
                    if (leftEntry <= rightEntry) {
                        stack.addLast(node.right)
                        stack.addLast(node.left)
                    } else {
                        stack.addLast(node.left)
                        stack.addLast(node.right)
                    }
                } else if (leftEntry != null) {
                    stack.addLast(node.left)
                } else if (rightEntry != null) {
                    stack.addLast(node.right)
                }
            }
        }
        return best
    }

    /** Any-hit query for shadow rays, with an explicit maximum distance. */
    public fun anyHit(
        ray: Ray,
        tMin: Float,
        tMax: Float,
    ): Boolean {
        for (index in unbounded) {
            val hit = all[index].intersect(ray, tMin)
            if (hit != null && hit.t < tMax) return true
        }
        val start = root ?: return false
        val stack = ArrayDeque<Node>()
        stack.addLast(start)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (node.bounds.rayEntry(ray, tMin, tMax) == null) continue
            if (node.left == null) {
                for (index in node.items) {
                    val hit = all[index].intersect(ray, tMin)
                    if (hit != null && hit.t < tMax) return true
                }
            } else {
                stack.addLast(node.left)
                stack.addLast(node.right!!)
            }
        }
        return false
    }

    /** Indices whose bounds overlap [region] (broad-phase query for culling). */
    public fun queryOverlap(region: Aabb): List<Int> {
        val result = mutableListOf<Int>()
        result.addAll(unbounded)
        val start = root ?: return result.sorted()
        val stack = ArrayDeque<Node>()
        stack.addLast(start)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (!node.bounds.overlaps(region)) continue
            if (node.left == null) {
                for (index in node.items) {
                    if (all[index].bounds()?.overlaps(region) == true) result.add(index)
                }
            } else {
                stack.addLast(node.left)
                stack.addLast(node.right!!)
            }
        }
        return result.sorted()
    }
}

/** Triangle mesh as a flat primitive list plus its BVH, built from index data. */
public class TriangleMesh(
    public val positions: List<Vec3>,
    public val indices: List<Int>,
    public val material: PbrMaterial,
    public val normals: List<Vec3> = emptyList(),
) {
    init {
        require(indices.size % 3 == 0) { "indices must be triangles" }
        require(indices.all { it in positions.indices }) { "index out of range" }
        require(normals.isEmpty() || normals.size == positions.size) { "normals must match positions" }
    }

    public val triangleCount: Int get() = indices.size / 3
    public val bounds: Aabb get() = Aabb.ofPoints(positions)

    public fun triangles(): List<Triangle> =
        (0 until triangleCount).map { tri ->
            val i0 = indices[tri * 3]
            val i1 = indices[tri * 3 + 1]
            val i2 = indices[tri * 3 + 2]
            Triangle(
                positions[i0],
                positions[i1],
                positions[i2],
                material,
                normals.getOrNull(i0),
                normals.getOrNull(i1),
                normals.getOrNull(i2),
            )
        }

    public fun surfaceArea(): Float = triangles().sumOf { it.area().toDouble() }.toFloat()

    /** Area-weighted vertex normals (smooth shading normals). */
    public fun computeVertexNormals(): List<Vec3> {
        val acc = Array(positions.size) { Vec3.ZERO }
        for (tri in 0 until triangleCount) {
            val i0 = indices[tri * 3]
            val i1 = indices[tri * 3 + 1]
            val i2 = indices[tri * 3 + 2]
            val n = (positions[i1] - positions[i0]).cross(positions[i2] - positions[i0])
            acc[i0] += n
            acc[i1] += n
            acc[i2] += n
        }
        return acc.map { if (it.lengthSquared() == 0f) Vec3.UP else it.normalized() }
    }

    public companion object {
        /** UV sphere mesh; poles are duplicated vertices, standard for texturing. */
        public fun uvSphere(
            center: Vec3,
            radius: Float,
            widthSegments: Int,
            heightSegments: Int,
            material: PbrMaterial,
        ): TriangleMesh {
            require(widthSegments >= 3 && heightSegments >= 2) { "segments too small" }
            val positions = mutableListOf<Vec3>()
            val normals = mutableListOf<Vec3>()
            for (y in 0..heightSegments) {
                val v = y.toFloat() / heightSegments
                val phi = v * Math.PI.toFloat()
                for (x in 0..widthSegments) {
                    val u = x.toFloat() / widthSegments
                    val theta = u * 2f * Math.PI.toFloat()
                    val dir =
                        Vec3(
                            kotlin.math.sin(phi) * kotlin.math.cos(theta),
                            kotlin.math.cos(phi),
                            kotlin.math.sin(phi) * kotlin.math.sin(theta),
                        )
                    positions.add(center + dir * radius)
                    normals.add(dir)
                }
            }
            val indices = mutableListOf<Int>()
            val stride = widthSegments + 1
            for (y in 0 until heightSegments) {
                for (x in 0 until widthSegments) {
                    val a = y * stride + x
                    val b = a + 1
                    val c = a + stride
                    val d = c + 1
                    indices.addAll(listOf(a, c, b, b, c, d))
                }
            }
            return TriangleMesh(positions, indices, material, normals)
        }

        /** Axis-aligned box mesh (24 vertices, flat normals). */
        public fun boxMesh(
            center: Vec3,
            halfExtents: Vec3,
            material: PbrMaterial,
        ): TriangleMesh {
            val faces =
                listOf(
                    Vec3.UNIT_X to listOf(Vec3(1f, -1f, -1f), Vec3(1f, 1f, -1f), Vec3(1f, 1f, 1f), Vec3(1f, -1f, 1f)),
                    -Vec3.UNIT_X to listOf(Vec3(-1f, -1f, 1f), Vec3(-1f, 1f, 1f), Vec3(-1f, 1f, -1f), Vec3(-1f, -1f, -1f)),
                    Vec3.UNIT_Y to listOf(Vec3(-1f, 1f, -1f), Vec3(-1f, 1f, 1f), Vec3(1f, 1f, 1f), Vec3(1f, 1f, -1f)),
                    -Vec3.UNIT_Y to listOf(Vec3(-1f, -1f, 1f), Vec3(-1f, -1f, -1f), Vec3(1f, -1f, -1f), Vec3(1f, -1f, 1f)),
                    Vec3.UNIT_Z to listOf(Vec3(-1f, -1f, 1f), Vec3(1f, -1f, 1f), Vec3(1f, 1f, 1f), Vec3(-1f, 1f, 1f)),
                    -Vec3.UNIT_Z to listOf(Vec3(1f, -1f, -1f), Vec3(-1f, -1f, -1f), Vec3(-1f, 1f, -1f), Vec3(1f, 1f, -1f)),
                )
            val positions = mutableListOf<Vec3>()
            val normals = mutableListOf<Vec3>()
            val indices = mutableListOf<Int>()
            for ((normal, corners) in faces) {
                val base = positions.size
                for (corner in corners) {
                    positions.add(
                        center +
                            Vec3(
                                corner.x * halfExtents.x,
                                corner.y * halfExtents.y,
                                corner.z * halfExtents.z,
                            ),
                    )
                    normals.add(normal)
                }
                indices.addAll(listOf(base, base + 1, base + 2, base, base + 2, base + 3))
            }
            return TriangleMesh(positions, indices, material, normals)
        }
    }
}

/** Reflect [incident] (pointing into the surface) about unit [normal]. */
public fun reflectVec(
    incident: Vec3,
    normal: Vec3,
): Vec3 = incident - normal * (2f * incident.dot(normal))

/** Snell refraction; null on total internal reflection. [eta] = nIncident / nTransmitted. */
public fun refractVec(
    incident: Vec3,
    normal: Vec3,
    eta: Float,
): Vec3? {
    val cosTheta = min((-incident).dot(normal), 1f)
    val rPerp = (incident + normal * cosTheta) * eta
    val rPerpLenSq = rPerp.lengthSquared()
    if (rPerpLenSq > 1f) return null
    val rParallel = normal * -sqrt(abs(1f - rPerpLenSq))
    return rPerp + rParallel
}

/** Schlick reflectance for a dielectric interface with relative index [eta]. */
public fun dielectricReflectance(
    cosTheta: Float,
    eta: Float,
): Float {
    var r0 = (1f - eta) / (1f + eta)
    r0 *= r0
    val m = 1f - cosTheta.coerceIn(0f, 1f)
    return r0 + (1f - r0) * m * m * m * m * m
}

public fun Color.toVec3(): Vec3 = Vec3(r, g, b)

public fun Vec3.toColor(alpha: Float = 1f): Color = Color(x, y, z, alpha)

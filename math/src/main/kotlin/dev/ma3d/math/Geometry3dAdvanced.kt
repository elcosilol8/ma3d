package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.sqrt

// Advanced 3D geometry: oriented boxes (SAT), capsules, triangles, segment
// closest points and frustum classification for culling/LOD decisions.
// Complements the AABB/sphere/plane primitives in Geometry.kt.

/** Oriented bounding box: center, orthonormal axes, half extents. */
public data class Obb(
    public val center: Vec3,
    public val axisX: Vec3,
    public val axisY: Vec3,
    public val axisZ: Vec3,
    public val halfExtents: Vec3,
) {
    init {
        require(halfExtents.x >= 0f && halfExtents.y >= 0f && halfExtents.z >= 0f) {
            "halfExtents must be >= 0"
        }
    }

    public val volume: Float get() = 8f * halfExtents.x * halfExtents.y * halfExtents.z

    public fun corners(): List<Vec3> {
        val result = mutableListOf<Vec3>()
        for (sx in listOf(-1f, 1f)) {
            for (sy in listOf(-1f, 1f)) {
                for (sz in listOf(-1f, 1f)) {
                    result.add(
                        center +
                            axisX * (sx * halfExtents.x) +
                            axisY * (sy * halfExtents.y) +
                            axisZ * (sz * halfExtents.z),
                    )
                }
            }
        }
        return result
    }

    public fun toAabb(): Aabb3 = Aabb3.ofPoints(corners())

    public fun boundingSphere(): Sphere = Sphere(center, halfExtents.length())

    /** Point in OBB-local coordinates. */
    public fun toLocal(point: Vec3): Vec3 {
        val delta = point - center
        return Vec3(delta.dot(axisX), delta.dot(axisY), delta.dot(axisZ))
    }

    public fun contains(point: Vec3): Boolean {
        val local = toLocal(point)
        return abs(local.x) <= halfExtents.x && abs(local.y) <= halfExtents.y && abs(local.z) <= halfExtents.z
    }

    public fun closestPoint(point: Vec3): Vec3 {
        val local = toLocal(point)
        val clamped =
            Vec3(
                local.x.coerceIn(-halfExtents.x, halfExtents.x),
                local.y.coerceIn(-halfExtents.y, halfExtents.y),
                local.z.coerceIn(-halfExtents.z, halfExtents.z),
            )
        return center + axisX * clamped.x + axisY * clamped.y + axisZ * clamped.z
    }

    public fun distanceTo(point: Vec3): Float = closestPoint(point).distanceTo(point)

    public fun intersectsSphere(sphere: Sphere): Boolean = distanceTo(sphere.center) <= sphere.radius

    public fun intersectsAabb(box: Aabb3): Boolean = intersects(Obb.fromAabb(box))

    /**
     * Separating-axis test against another OBB: 3+3 face axes and 9 edge
     * cross axes. Returns the minimum penetration depth when overlapping
     * (useful for collision response), or null when separated.
     */
    public fun penetrationDepth(other: Obb): Float? {
        val axes = mutableListOf<Vec3>()
        axes.addAll(listOf(axisX, axisY, axisZ, other.axisX, other.axisY, other.axisZ))
        for (a in listOf(axisX, axisY, axisZ)) {
            for (b in listOf(other.axisX, other.axisY, other.axisZ)) {
                val cross = a.cross(b)
                if (cross.lengthSquared() > 1e-8f) axes.add(cross.normalized())
            }
        }
        val delta = other.center - center
        var minOverlap = Float.POSITIVE_INFINITY
        for (axis in axes) {
            val distance = abs(delta.dot(axis))
            val radiusA = projectedRadius(axis)
            val radiusB = other.projectedRadius(axis)
            val overlap = radiusA + radiusB - distance
            if (overlap < 0f) return null
            if (overlap < minOverlap) minOverlap = overlap
        }
        return minOverlap
    }

    public fun intersects(other: Obb): Boolean = penetrationDepth(other) != null

    /** Radius of this box projected onto [axis] (axis need not be unit). */
    public fun projectedRadius(axis: Vec3): Float {
        val unit = axis.normalized()
        return halfExtents.x * abs(axisX.dot(unit)) +
            halfExtents.y * abs(axisY.dot(unit)) +
            halfExtents.z * abs(axisZ.dot(unit))
    }

    /** Ray intersection distance (entry t >= 0), or null. */
    public fun raycast(ray: Ray3): Float? {
        val localOrigin = toLocal(ray.origin)
        val localDirection =
            Vec3(
                ray.direction.dot(axisX),
                ray.direction.dot(axisY),
                ray.direction.dot(axisZ),
            )
        val localBox = Aabb3(-halfExtents, halfExtents)
        return rayAabbDistance(Ray3(localOrigin, localDirection), localBox)
    }

    public fun transformed(transform: Transform): Obb {
        val rotation = transform.rotation.normalized()
        return Obb(
            center = transform.transformPoint(center),
            axisX = rotation.rotate(axisX),
            axisY = rotation.rotate(axisY),
            axisZ = rotation.rotate(axisZ),
            halfExtents =
                Vec3(
                    halfExtents.x * abs(transform.scale.x),
                    halfExtents.y * abs(transform.scale.y),
                    halfExtents.z * abs(transform.scale.z),
                ),
        )
    }

    public companion object {
        public fun fromAabb(box: Aabb3): Obb =
            Obb(
                center = box.center,
                axisX = Vec3.UNIT_X,
                axisY = Vec3.UNIT_Y,
                axisZ = Vec3.UNIT_Z,
                halfExtents = box.size * 0.5f,
            )

        public fun fromTransform(
            transform: Transform,
            halfExtents: Vec3,
        ): Obb =
            Obb(
                center = transform.position,
                axisX = transform.rotation.rotate(Vec3.UNIT_X),
                axisY = transform.rotation.rotate(Vec3.UNIT_Y),
                axisZ = transform.rotation.rotate(Vec3.UNIT_Z),
                halfExtents = halfExtents,
            )

        /**
         * PCA-oriented box around [points]: covariance eigenvectors via cyclic
         * Jacobi rotations. Deterministic (fixed sweep order and sign choice).
         */
        public fun fitToPoints(points: List<Vec3>): Obb {
            require(points.isNotEmpty()) { "cannot fit an OBB to no points" }
            val centroid = points.fold(Vec3.ZERO) { acc, point -> acc + point } / points.size.toFloat()
            var xx = 0f
            var xy = 0f
            var xz = 0f
            var yy = 0f
            var yz = 0f
            var zz = 0f
            for (point in points) {
                val d = point - centroid
                xx += d.x * d.x
                xy += d.x * d.y
                xz += d.x * d.z
                yy += d.y * d.y
                yz += d.y * d.z
                zz += d.z * d.z
            }
            val covariance =
                arrayOf(
                    floatArrayOf(xx, xy, xz),
                    floatArrayOf(xy, yy, yz),
                    floatArrayOf(xz, yz, zz),
                )
            val eigenvectors = jacobiEigenvectors(covariance)
            val axes = eigenvectors.map { it.normalized() }.toMutableList()
            // Force right-handed frame.
            if (axes[0].cross(axes[1]).dot(axes[2]) < 0f) axes[2] = -axes[2]
            var min = Vec3(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
            var max = Vec3(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY)
            for (point in points) {
                val delta = point - centroid
                val local = Vec3(delta.dot(axes[0]), delta.dot(axes[1]), delta.dot(axes[2]))
                min = min.componentMin(local)
                max = max.componentMax(local)
            }
            val localCenter = (min + max) * 0.5f
            val half = (max - min) * 0.5f
            return Obb(
                center = centroid + axes[0] * localCenter.x + axes[1] * localCenter.y + axes[2] * localCenter.z,
                axisX = axes[0],
                axisY = axes[1],
                axisZ = axes[2],
                halfExtents = half,
            )
        }

        private fun jacobiEigenvectors(matrix: Array<FloatArray>): List<Vec3> {
            val a = Array(3) { row -> matrix[row].copyOf() }
            val v =
                arrayOf(
                    floatArrayOf(1f, 0f, 0f),
                    floatArrayOf(0f, 1f, 0f),
                    floatArrayOf(0f, 0f, 1f),
                )
            repeat(24) {
                // Largest off-diagonal element.
                var p = 0
                var q = 1
                var largest = abs(a[0][1])
                if (abs(a[0][2]) > largest) {
                    p = 0
                    q = 2
                    largest = abs(a[0][2])
                }
                if (abs(a[1][2]) > largest) {
                    p = 1
                    q = 2
                    largest = abs(a[1][2])
                }
                if (largest < 1e-12f) return@repeat
                val theta = 0.5f * kotlin.math.atan2(2f * a[p][q], a[q][q] - a[p][p])
                val c = kotlin.math.cos(theta)
                val s = kotlin.math.sin(theta)
                for (k in 0 until 3) {
                    val akp = a[k][p]
                    val akq = a[k][q]
                    a[k][p] = c * akp - s * akq
                    a[k][q] = s * akp + c * akq
                }
                for (k in 0 until 3) {
                    val apk = a[p][k]
                    val aqk = a[q][k]
                    a[p][k] = c * apk - s * aqk
                    a[q][k] = s * apk + c * aqk
                }
                for (k in 0 until 3) {
                    val vkp = v[k][p]
                    val vkq = v[k][q]
                    v[k][p] = c * vkp - s * vkq
                    v[k][q] = s * vkp + c * vkq
                }
            }
            // Columns of v are eigenvectors; sort by eigenvalue descending.
            val order = (0 until 3).sortedByDescending { a[it][it] }
            return order.map { column -> Vec3(v[0][column], v[1][column], v[2][column]) }
        }
    }
}

/** Capsule: segment swept by a sphere. The standard character collider. */
public data class Capsule(
    public val start: Vec3,
    public val end: Vec3,
    public val radius: Float,
) {
    init {
        require(radius >= 0f) { "radius must be >= 0" }
    }

    public val length: Float get() = start.distanceTo(end)
    public val volume: Float
        get() = MathKit.PI * radius * radius * length + 4f / 3f * MathKit.PI * radius * radius * radius

    public fun closestPointOnSegment(point: Vec3): Vec3 = closestPointOnSegment3(start, end, point)

    public fun distanceTo(point: Vec3): Float = maxOf(0f, closestPointOnSegment(point).distanceTo(point) - radius)

    public fun contains(point: Vec3): Boolean = closestPointOnSegment(point).distanceTo(point) <= radius

    public fun intersectsSphere(sphere: Sphere): Boolean =
        closestPointOnSegment(sphere.center).distanceTo(sphere.center) <= radius + sphere.radius

    public fun intersectsCapsule(other: Capsule): Boolean {
        val (_, _, distance) = segmentSegmentClosest(start, end, other.start, other.end)
        return distance <= radius + other.radius
    }

    public fun intersectsAabb(box: Aabb3): Boolean {
        // Conservative exact-enough test: distance from segment to box.
        val clampedStart = box.closestPoint(start)
        val clampedEnd = box.closestPoint(end)
        val (_, _, distance) = segmentSegmentClosest(start, end, clampedStart, clampedEnd)
        return distance <= radius || box.contains(start) || box.contains(end)
    }

    public fun toAabb(): Aabb3 {
        val margin = Vec3(radius, radius, radius)
        return Aabb3(start.componentMin(end) - margin, start.componentMax(end) + margin)
    }

    /** Ray entry distance against the capsule (cylinder + end spheres). */
    public fun raycast(ray: Ray3): Float? {
        var best: Float? = null
        for (center in listOf(start, end)) {
            val t = Intersections.raySphere(ray, Sphere(center, radius))
            if (t != null && (best == null || t < best)) best = t
        }
        val axis = end - start
        val axisLengthSq = axis.lengthSquared()
        if (axisLengthSq > 1e-12f) {
            val oc = ray.origin - start
            val d = ray.direction
            val axisUnit = axis / sqrt(axisLengthSq)
            val dPerp = d - axisUnit * d.dot(axisUnit)
            val ocPerp = oc - axisUnit * oc.dot(axisUnit)
            val a = dPerp.dot(dPerp)
            if (a > 1e-12f) {
                val b = 2f * dPerp.dot(ocPerp)
                val c = ocPerp.dot(ocPerp) - radius * radius
                val discriminant = b * b - 4f * a * c
                if (discriminant >= 0f) {
                    val t = (-b - sqrt(discriminant)) / (2f * a)
                    if (t >= 0f) {
                        val hit = ray.at(t)
                        val along = (hit - start).dot(axisUnit)
                        if (along in 0f..sqrt(axisLengthSq) && (best == null || t < best)) best = t
                    }
                }
            }
        }
        return best
    }
}

/** Triangle with closest-point, barycentric and ray queries. */
public data class Triangle3(
    public val a: Vec3,
    public val b: Vec3,
    public val c: Vec3,
) {
    public val edgeAB: Vec3 get() = b - a
    public val edgeAC: Vec3 get() = c - a
    public val normal: Vec3 get() = edgeAB.cross(edgeAC)
    public val area: Float get() = 0.5f * normal.length()
    public val centroid: Vec3 get() = (a + b + c) / 3f

    public fun unitNormal(): Vec3 = normal.normalized()

    public fun barycentric(point: Vec3): Vec3 {
        val v0 = edgeAB
        val v1 = edgeAC
        val v2 = point - a
        val d00 = v0.dot(v0)
        val d01 = v0.dot(v1)
        val d11 = v1.dot(v1)
        val d20 = v2.dot(v0)
        val d21 = v2.dot(v1)
        val denominator = d00 * d11 - d01 * d01
        require(abs(denominator) > 1e-12f) { "degenerate triangle" }
        val v = (d11 * d20 - d01 * d21) / denominator
        val w = (d00 * d21 - d01 * d20) / denominator
        return Vec3(1f - v - w, v, w)
    }

    public fun pointAt(barycentric: Vec3): Vec3 = a * barycentric.x + b * barycentric.y + c * barycentric.z

    /** Closest point on the triangle (Ericson region tests). */
    public fun closestPoint(point: Vec3): Vec3 {
        val ab = edgeAB
        val ac = edgeAC
        val ap = point - a
        val d1 = ab.dot(ap)
        val d2 = ac.dot(ap)
        if (d1 <= 0f && d2 <= 0f) return a
        val bp = point - b
        val d3 = ab.dot(bp)
        val d4 = ac.dot(bp)
        if (d3 >= 0f && d4 <= d3) return b
        val vc = d1 * d4 - d3 * d2
        if (vc <= 0f && d1 >= 0f && d3 <= 0f) {
            return a + ab * (d1 / (d1 - d3))
        }
        val cp = point - c
        val d5 = ab.dot(cp)
        val d6 = ac.dot(cp)
        if (d6 >= 0f && d5 <= d6) return c
        val vb = d5 * d2 - d1 * d6
        if (vb <= 0f && d2 >= 0f && d6 <= 0f) {
            return a + ac * (d2 / (d2 - d6))
        }
        val va = d3 * d6 - d5 * d4
        if (va <= 0f && (d4 - d3) >= 0f && (d5 - d6) >= 0f) {
            val w = (d4 - d3) / ((d4 - d3) + (d5 - d6))
            return b + (c - b) * w
        }
        val denominator = 1f / (va + vb + vc)
        return a + ab * (vb * denominator) + ac * (vc * denominator)
    }

    public fun distanceTo(point: Vec3): Float = closestPoint(point).distanceTo(point)

    /** Möller–Trumbore ray intersection; returns (t, barycentric) or null. */
    public fun raycast(
        ray: Ray3,
        cullBackFaces: Boolean = false,
    ): Pair<Float, Vec3>? {
        val pvec = ray.direction.cross(edgeAC)
        val determinant = edgeAB.dot(pvec)
        if (cullBackFaces && determinant < 1e-9f) return null
        if (abs(determinant) < 1e-9f) return null
        val invDeterminant = 1f / determinant
        val tvec = ray.origin - a
        val u = tvec.dot(pvec) * invDeterminant
        if (u < 0f || u > 1f) return null
        val qvec = tvec.cross(edgeAB)
        val v = ray.direction.dot(qvec) * invDeterminant
        if (v < 0f || u + v > 1f) return null
        val t = edgeAC.dot(qvec) * invDeterminant
        if (t < 0f) return null
        return t to Vec3(1f - u - v, u, v)
    }

    public fun intersectsSphere(sphere: Sphere): Boolean = distanceTo(sphere.center) <= sphere.radius

    public fun toAabb(): Aabb3 = Aabb3.ofPoints(listOf(a, b, c))
}

/** Closest point on segment [start, end] to [point]. */
public fun closestPointOnSegment3(
    start: Vec3,
    end: Vec3,
    point: Vec3,
): Vec3 {
    val segment = end - start
    val lengthSq = segment.lengthSquared()
    if (lengthSq <= 1e-12f) return start
    val t = ((point - start).dot(segment) / lengthSq).coerceIn(0f, 1f)
    return start + segment * t
}

/**
 * Closest points between two segments: returns (pointOnFirst, pointOnSecond,
 * distance). Handles parallel and degenerate segments.
 */
public fun segmentSegmentClosest(
    p1: Vec3,
    q1: Vec3,
    p2: Vec3,
    q2: Vec3,
): Triple<Vec3, Vec3, Float> {
    val d1 = q1 - p1
    val d2 = q2 - p2
    val r = p1 - p2
    val a = d1.dot(d1)
    val e = d2.dot(d2)
    val f = d2.dot(r)
    var s: Float
    var t: Float
    if (a <= 1e-12f && e <= 1e-12f) {
        return Triple(p1, p2, p1.distanceTo(p2))
    }
    if (a <= 1e-12f) {
        s = 0f
        t = (f / e).coerceIn(0f, 1f)
    } else {
        val c = d1.dot(r)
        if (e <= 1e-12f) {
            t = 0f
            s = (-c / a).coerceIn(0f, 1f)
        } else {
            val b = d1.dot(d2)
            val denominator = a * e - b * b
            s = if (denominator > 1e-12f) ((b * f - c * e) / denominator).coerceIn(0f, 1f) else 0f
            t = (b * s + f) / e
            if (t < 0f) {
                t = 0f
                s = (-c / a).coerceIn(0f, 1f)
            } else if (t > 1f) {
                t = 1f
                s = ((b - c) / a).coerceIn(0f, 1f)
            }
        }
    }
    val closest1 = p1 + d1 * s
    val closest2 = p2 + d2 * t
    return Triple(closest1, closest2, closest1.distanceTo(closest2))
}

public enum class FrustumClassification {
    OUTSIDE,
    INTERSECTING,
    INSIDE,
}

/**
 * Frustum culling decisions beyond boolean intersection: classification
 * (fully inside subtrees skip per-object tests), sphere/AABB/OBB variants,
 * and screen-size LOD selection.
 */
public object FrustumCulling {
    public fun classifySphere(
        frustum: Frustum,
        sphere: Sphere,
    ): FrustumClassification {
        var intersecting = false
        for (plane in frustum.planes) {
            val distance = plane.signedDistance(sphere.center)
            if (distance < -sphere.radius) return FrustumClassification.OUTSIDE
            if (distance < sphere.radius) intersecting = true
        }
        return if (intersecting) FrustumClassification.INTERSECTING else FrustumClassification.INSIDE
    }

    public fun classifyAabb(
        frustum: Frustum,
        box: Aabb3,
    ): FrustumClassification {
        var intersecting = false
        for (plane in frustum.planes) {
            val positive =
                Vec3(
                    if (plane.normal.x >= 0f) box.max.x else box.min.x,
                    if (plane.normal.y >= 0f) box.max.y else box.min.y,
                    if (plane.normal.z >= 0f) box.max.z else box.min.z,
                )
            if (plane.signedDistance(positive) < 0f) return FrustumClassification.OUTSIDE
            val negative =
                Vec3(
                    if (plane.normal.x >= 0f) box.min.x else box.max.x,
                    if (plane.normal.y >= 0f) box.min.y else box.max.y,
                    if (plane.normal.z >= 0f) box.min.z else box.max.z,
                )
            if (plane.signedDistance(negative) < 0f) intersecting = true
        }
        return if (intersecting) FrustumClassification.INTERSECTING else FrustumClassification.INSIDE
    }

    public fun classifyObb(
        frustum: Frustum,
        obb: Obb,
    ): FrustumClassification {
        var intersecting = false
        for (plane in frustum.planes) {
            val distance = plane.signedDistance(obb.center)
            val radius = obb.projectedRadius(plane.normal)
            if (distance < -radius) return FrustumClassification.OUTSIDE
            if (distance < radius) intersecting = true
        }
        return if (intersecting) FrustumClassification.INTERSECTING else FrustumClassification.INSIDE
    }

    /**
     * Fraction of screen height a sphere covers, for LOD selection:
     * radius / (distance * tan(fov/2)). Values > 1 fill the screen.
     */
    public fun screenHeightFraction(
        sphere: Sphere,
        cameraPosition: Vec3,
        verticalFovRadians: Float,
    ): Float {
        require(verticalFovRadians > 0f && verticalFovRadians < MathKit.PI) { "invalid fov" }
        val distance = sphere.center.distanceTo(cameraPosition)
        if (distance <= sphere.radius) return Float.POSITIVE_INFINITY
        return sphere.radius / (distance * kotlin.math.tan(verticalFovRadians * 0.5f))
    }

    /**
     * Picks a LOD index from descending screen-fraction thresholds:
     * thresholds[0] is the minimum fraction for LOD 0 (most detailed).
     * Returns thresholds.size when below every threshold (culled/smallest).
     */
    public fun selectLod(
        screenFraction: Float,
        thresholds: List<Float>,
    ): Int {
        for ((index, threshold) in thresholds.withIndex()) {
            if (screenFraction >= threshold) return index
        }
        return thresholds.size
    }
}

internal fun rayAabbDistance(
    ray: Ray3,
    box: Aabb3,
): Float? {
    var tMin = 0f
    var tMax = Float.POSITIVE_INFINITY
    val origins = floatArrayOf(ray.origin.x, ray.origin.y, ray.origin.z)
    val directions = floatArrayOf(ray.direction.x, ray.direction.y, ray.direction.z)
    val mins = floatArrayOf(box.min.x, box.min.y, box.min.z)
    val maxs = floatArrayOf(box.max.x, box.max.y, box.max.z)
    for (axis in 0 until 3) {
        if (abs(directions[axis]) < 1e-12f) {
            if (origins[axis] < mins[axis] || origins[axis] > maxs[axis]) return null
        } else {
            val inv = 1f / directions[axis]
            var t0 = (mins[axis] - origins[axis]) * inv
            var t1 = (maxs[axis] - origins[axis]) * inv
            if (t0 > t1) {
                val tmp = t0
                t0 = t1
                t1 = tmp
            }
            tMin = maxOf(tMin, t0)
            tMax = minOf(tMax, t1)
            if (tMin > tMax) return null
        }
    }
    return tMin
}

package dev.ma3d.math

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** 2D helpers that complement [Vec2]: rotation, perpendiculars, angles, reflection. */
public object Vec2Ops {
    public fun perpendicular(v: Vec2): Vec2 = Vec2(-v.y, v.x)

    public fun cross(
        a: Vec2,
        b: Vec2,
    ): Float = a.x * b.y - a.y * b.x

    public fun rotate(
        v: Vec2,
        radians: Float,
    ): Vec2 {
        val c = cos(radians)
        val s = sin(radians)
        return Vec2(v.x * c - v.y * s, v.x * s + v.y * c)
    }

    public fun angleOf(v: Vec2): Float = atan2(v.y, v.x)

    public fun fromAngle(
        radians: Float,
        length: Float = 1f,
    ): Vec2 = Vec2(cos(radians) * length, sin(radians) * length)

    public fun angleBetween(
        a: Vec2,
        b: Vec2,
    ): Float {
        val denom = a.length() * b.length()
        require(denom > 0f) { "angleBetween needs non-zero vectors" }
        return acos((a.dot(b) / denom).coerceIn(-1f, 1f))
    }

    public fun signedAngleBetween(
        a: Vec2,
        b: Vec2,
    ): Float = atan2(cross(a, b), a.dot(b))

    public fun reflect(
        v: Vec2,
        normal: Vec2,
    ): Vec2 {
        val n = normal.normalized()
        return v - n * (2f * v.dot(n))
    }

    public fun project(
        v: Vec2,
        onto: Vec2,
    ): Vec2 {
        val denom = onto.lengthSquared()
        require(denom > 0f) { "cannot project onto a zero vector" }
        return onto * (v.dot(onto) / denom)
    }

    public fun reject(
        v: Vec2,
        from: Vec2,
    ): Vec2 = v - project(v, from)

    public fun clampLength(
        v: Vec2,
        maxLength: Float,
    ): Vec2 {
        require(maxLength >= 0f) { "maxLength must be >= 0" }
        val len = v.length()
        return if (len <= maxLength || len == 0f) v else v * (maxLength / len)
    }

    public fun moveTowards(
        current: Vec2,
        target: Vec2,
        maxDelta: Float,
    ): Vec2 {
        val delta = target - current
        val dist = delta.length()
        return if (dist <= maxDelta || dist == 0f) target else current + delta * (maxDelta / dist)
    }

    public fun smoothDamp(
        current: Float,
        target: Float,
        velocity: Float,
        smoothTime: Float,
        dt: Float,
    ): Pair<Float, Float> {
        require(smoothTime > 0f && dt >= 0f) { "smoothDamp needs smoothTime > 0 and dt >= 0" }
        val omega = 2f / smoothTime
        val x = omega * dt
        val exp = 1f / (1f + x + 0.48f * x * x + 0.235f * x * x * x)
        val change = current - target
        val temp = (velocity + omega * change) * dt
        val newVelocity = (velocity - omega * temp) * exp
        var output = target + (change + temp) * exp
        if ((target - current > 0f) == (output > target)) {
            output = target
            return output to 0f
        }
        return output to newVelocity
    }
}

/** 3D helpers that complement [Vec3]. */
public object Vec3Ops {
    public fun reflect(
        v: Vec3,
        normal: Vec3,
    ): Vec3 {
        val n = normal.normalized()
        return v - n * (2f * v.dot(n))
    }

    public fun refract(
        v: Vec3,
        normal: Vec3,
        eta: Float,
    ): Vec3? {
        val n = normal.normalized()
        val cosTheta = minOf((-v).dot(n), 1f)
        val rPerp = (v + n * cosTheta) * eta
        val rParallelSq = 1f - rPerp.lengthSquared()
        if (rParallelSq < 0f) return null
        return rPerp - n * sqrt(rParallelSq)
    }

    public fun angleBetween(
        a: Vec3,
        b: Vec3,
    ): Float {
        val denom = a.length() * b.length()
        require(denom > 0f) { "angleBetween needs non-zero vectors" }
        return acos((a.dot(b) / denom).coerceIn(-1f, 1f))
    }

    public fun project(
        v: Vec3,
        onto: Vec3,
    ): Vec3 {
        val denom = onto.lengthSquared()
        require(denom > 0f) { "cannot project onto a zero vector" }
        return onto * (v.dot(onto) / denom)
    }

    /** Any unit vector perpendicular to [v] (stable branch selection). */
    public fun anyPerpendicular(v: Vec3): Vec3 {
        val n = v.normalized()
        val axis = if (abs(n.y) < 0.9f) Vec3.UNIT_Y else Vec3.UNIT_X
        return n.cross(axis).normalized()
    }

    /** Builds an orthonormal basis (tangent, bitangent) around unit [normal]. */
    public fun orthonormalBasis(normal: Vec3): Pair<Vec3, Vec3> {
        val n = normal.normalized()
        val sign = if (n.z >= 0f) 1f else -1f
        val a = -1f / (sign + n.z)
        val b = n.x * n.y * a
        val tangent = Vec3(1f + sign * n.x * n.x * a, sign * b, -sign * n.x)
        val bitangent = Vec3(b, sign + n.y * n.y * a, -n.y)
        return tangent to bitangent
    }

    public fun slerpDirection(
        a: Vec3,
        b: Vec3,
        t: Float,
    ): Vec3 {
        val na = a.normalized()
        val nb = b.normalized()
        val dot = na.dot(nb).coerceIn(-1f, 1f)
        if (dot > 0.9995f) return na.lerp(nb, t).normalized()
        val theta = acos(dot)
        val sinTheta = sin(theta)
        val wa = sin((1f - t) * theta) / sinTheta
        val wb = sin(t * theta) / sinTheta
        return na * wa + nb * wb
    }

    public fun tripleProduct(
        a: Vec3,
        b: Vec3,
        c: Vec3,
    ): Float = a.dot(b.cross(c))

    public fun barycentric(
        p: Vec3,
        a: Vec3,
        b: Vec3,
        c: Vec3,
    ): Vec3 {
        val v0 = b - a
        val v1 = c - a
        val v2 = p - a
        val d00 = v0.dot(v0)
        val d01 = v0.dot(v1)
        val d11 = v1.dot(v1)
        val d20 = v2.dot(v0)
        val d21 = v2.dot(v1)
        val denom = d00 * d11 - d01 * d01
        require(abs(denom) > 1e-12f) { "degenerate triangle" }
        val v = (d11 * d20 - d01 * d21) / denom
        val w = (d00 * d21 - d01 * d20) / denom
        return Vec3(1f - v - w, v, w)
    }
}

/** Axis-aligned box in 2D. */
public data class Aabb2(
    public val min: Vec2,
    public val max: Vec2,
) {
    init {
        require(min.x <= max.x && min.y <= max.y) { "Aabb2 min must be <= max" }
    }

    public val width: Float get() = max.x - min.x
    public val height: Float get() = max.y - min.y
    public val center: Vec2 get() = (min + max) * 0.5f
    public val area: Float get() = width * height

    public fun contains(p: Vec2): Boolean = p.x in min.x..max.x && p.y in min.y..max.y

    public fun intersects(other: Aabb2): Boolean =
        min.x <= other.max.x && max.x >= other.min.x && min.y <= other.max.y && max.y >= other.min.y

    public fun intersection(other: Aabb2): Aabb2? {
        if (!intersects(other)) return null
        return Aabb2(
            Vec2(maxOf(min.x, other.min.x), maxOf(min.y, other.min.y)),
            Vec2(minOf(max.x, other.max.x), minOf(max.y, other.max.y)),
        )
    }

    public fun union(other: Aabb2): Aabb2 =
        Aabb2(
            Vec2(minOf(min.x, other.min.x), minOf(min.y, other.min.y)),
            Vec2(maxOf(max.x, other.max.x), maxOf(max.y, other.max.y)),
        )

    public fun expanded(margin: Float): Aabb2 = Aabb2(min - Vec2(margin, margin), max + Vec2(margin, margin))

    public fun expandedToInclude(p: Vec2): Aabb2 =
        Aabb2(
            Vec2(minOf(min.x, p.x), minOf(min.y, p.y)),
            Vec2(maxOf(max.x, p.x), maxOf(max.y, p.y)),
        )

    public fun closestPoint(p: Vec2): Vec2 = Vec2(p.x.coerceIn(min.x, max.x), p.y.coerceIn(min.y, max.y))

    public fun distanceTo(p: Vec2): Float = closestPoint(p).distanceTo(p)

    public companion object {
        public fun ofPoints(points: List<Vec2>): Aabb2 {
            require(points.isNotEmpty()) { "ofPoints needs at least one point" }
            var box = Aabb2(points[0], points[0])
            for (p in points) box = box.expandedToInclude(p)
            return box
        }

        public fun centered(
            center: Vec2,
            halfExtents: Vec2,
        ): Aabb2 = Aabb2(center - halfExtents, center + halfExtents)
    }
}

/** Axis-aligned box in 3D. */
public data class Aabb3(
    public val min: Vec3,
    public val max: Vec3,
) {
    init {
        require(min.x <= max.x && min.y <= max.y && min.z <= max.z) { "Aabb3 min must be <= max" }
    }

    public val size: Vec3 get() = max - min
    public val center: Vec3 get() = (min + max) * 0.5f
    public val volume: Float get() = size.x * size.y * size.z
    public val surfaceArea: Float
        get() = 2f * (size.x * size.y + size.y * size.z + size.z * size.x)

    public fun contains(p: Vec3): Boolean = p.x in min.x..max.x && p.y in min.y..max.y && p.z in min.z..max.z

    public fun intersects(other: Aabb3): Boolean =
        min.x <= other.max.x &&
            max.x >= other.min.x &&
            min.y <= other.max.y &&
            max.y >= other.min.y &&
            min.z <= other.max.z &&
            max.z >= other.min.z

    public fun intersection(other: Aabb3): Aabb3? {
        if (!intersects(other)) return null
        return Aabb3(min.componentMax(other.min), max.componentMin(other.max))
    }

    public fun union(other: Aabb3): Aabb3 = Aabb3(min.componentMin(other.min), max.componentMax(other.max))

    public fun expanded(margin: Float): Aabb3 {
        val m = Vec3(margin, margin, margin)
        return Aabb3(min - m, max + m)
    }

    public fun expandedToInclude(p: Vec3): Aabb3 = Aabb3(min.componentMin(p), max.componentMax(p))

    public fun closestPoint(p: Vec3): Vec3 =
        Vec3(
            p.x.coerceIn(min.x, max.x),
            p.y.coerceIn(min.y, max.y),
            p.z.coerceIn(min.z, max.z),
        )

    public fun distanceTo(p: Vec3): Float = closestPoint(p).distanceTo(p)

    public fun corners(): List<Vec3> =
        listOf(
            Vec3(min.x, min.y, min.z),
            Vec3(max.x, min.y, min.z),
            Vec3(min.x, max.y, min.z),
            Vec3(max.x, max.y, min.z),
            Vec3(min.x, min.y, max.z),
            Vec3(max.x, min.y, max.z),
            Vec3(min.x, max.y, max.z),
            Vec3(max.x, max.y, max.z),
        )

    public fun transformed(matrix: Mat4): Aabb3 = ofPoints(corners().map { matrix.transformPoint(it) })

    public companion object {
        public fun ofPoints(points: List<Vec3>): Aabb3 {
            require(points.isNotEmpty()) { "ofPoints needs at least one point" }
            var box = Aabb3(points[0], points[0])
            for (p in points) box = box.expandedToInclude(p)
            return box
        }

        public fun centered(
            center: Vec3,
            halfExtents: Vec3,
        ): Aabb3 = Aabb3(center - halfExtents, center + halfExtents)
    }
}

public data class Circle(
    public val center: Vec2,
    public val radius: Float,
) {
    init {
        require(radius >= 0f) { "radius must be >= 0" }
    }

    public val area: Float get() = MathKit.PI * radius * radius
    public val circumference: Float get() = MathKit.TAU * radius

    public fun contains(p: Vec2): Boolean = center.distanceTo(p) <= radius

    public fun intersects(other: Circle): Boolean = center.distanceTo(other.center) <= radius + other.radius

    /** The 0, 1 or 2 intersection points of two circle outlines. */
    public fun outlineIntersections(other: Circle): List<Vec2> {
        val d = center.distanceTo(other.center)
        if (d > radius + other.radius || d < abs(radius - other.radius) || d == 0f) return emptyList()
        val a = (radius * radius - other.radius * other.radius + d * d) / (2f * d)
        val hSq = radius * radius - a * a
        val direction = (other.center - center) / d
        val mid = center + direction * a
        if (hSq <= 0f) return listOf(mid)
        val h = sqrt(hSq)
        val perp = Vec2Ops.perpendicular(direction)
        return listOf(mid + perp * h, mid - perp * h)
    }
}

public data class Sphere(
    public val center: Vec3,
    public val radius: Float,
) {
    init {
        require(radius >= 0f) { "radius must be >= 0" }
    }

    public val volume: Float get() = 4f / 3f * MathKit.PI * radius * radius * radius
    public val surfaceArea: Float get() = 4f * MathKit.PI * radius * radius

    public fun contains(p: Vec3): Boolean = center.distanceTo(p) <= radius

    public fun intersects(other: Sphere): Boolean = center.distanceTo(other.center) <= radius + other.radius

    public fun intersects(box: Aabb3): Boolean = box.distanceTo(center) <= radius

    public fun union(other: Sphere): Sphere {
        val delta = other.center - center
        val dist = delta.length()
        if (dist + minOf(radius, other.radius) <= maxOf(radius, other.radius)) {
            return if (radius >= other.radius) this else other
        }
        val newRadius = (dist + radius + other.radius) * 0.5f
        val direction = if (dist == 0f) Vec3.UNIT_X else delta / dist
        val newCenter = center + direction * (newRadius - radius)
        return Sphere(newCenter, newRadius)
    }

    public companion object {
        /** Ritter's bounding sphere: fast, near-minimal, deterministic. */
        public fun bounding(points: List<Vec3>): Sphere {
            require(points.isNotEmpty()) { "bounding needs points" }
            var minX = points[0]
            var maxX = points[0]
            var minY = points[0]
            var maxY = points[0]
            var minZ = points[0]
            var maxZ = points[0]
            for (p in points) {
                if (p.x < minX.x) minX = p
                if (p.x > maxX.x) maxX = p
                if (p.y < minY.y) minY = p
                if (p.y > maxY.y) maxY = p
                if (p.z < minZ.z) minZ = p
                if (p.z > maxZ.z) maxZ = p
            }
            val spanX = maxX.distanceTo(minX)
            val spanY = maxY.distanceTo(minY)
            val spanZ = maxZ.distanceTo(minZ)
            var sphere =
                when {
                    spanX >= spanY && spanX >= spanZ ->
                        Sphere((minX + maxX) * 0.5f, spanX * 0.5f)
                    spanY >= spanZ -> Sphere((minY + maxY) * 0.5f, spanY * 0.5f)
                    else -> Sphere((minZ + maxZ) * 0.5f, spanZ * 0.5f)
                }
            for (p in points) {
                val dist = sphere.center.distanceTo(p)
                if (dist > sphere.radius) {
                    val newRadius = (sphere.radius + dist) * 0.5f
                    val direction = (p - sphere.center) / dist
                    sphere = Sphere(sphere.center + direction * (newRadius - sphere.radius), newRadius)
                }
            }
            return sphere
        }
    }
}

/** Plane with unit normal: points p satisfy normal . p = distance. */
public data class Plane(
    public val normal: Vec3,
    public val distance: Float,
) {
    init {
        require(abs(normal.length() - 1f) < 1e-4f) { "Plane normal must be unit length" }
    }

    public fun signedDistance(p: Vec3): Float = normal.dot(p) - distance

    public fun closestPoint(p: Vec3): Vec3 = p - normal * signedDistance(p)

    public fun reflect(p: Vec3): Vec3 = p - normal * (2f * signedDistance(p))

    public fun flipped(): Plane = Plane(-normal, -distance)

    public companion object {
        public fun fromPointNormal(
            point: Vec3,
            normal: Vec3,
        ): Plane {
            val n = normal.normalized()
            return Plane(n, n.dot(point))
        }

        public fun fromPoints(
            a: Vec3,
            b: Vec3,
            c: Vec3,
        ): Plane = fromPointNormal(a, (b - a).cross(c - a))
    }
}

public data class Ray2(
    public val origin: Vec2,
    public val direction: Vec2,
) {
    init {
        require(direction.lengthSquared() > 0f) { "Ray2 direction must be non-zero" }
    }

    public fun at(t: Float): Vec2 = origin + direction * t

    public fun normalized(): Ray2 = Ray2(origin, direction.normalized())
}

public data class Ray3(
    public val origin: Vec3,
    public val direction: Vec3,
) {
    init {
        require(direction.lengthSquared() > 0f) { "Ray3 direction must be non-zero" }
    }

    public fun at(t: Float): Vec3 = origin + direction * t

    public fun normalized(): Ray3 = Ray3(origin, direction.normalized())
}

/** Intersection queries. Distances are along the (not necessarily unit) ray direction. */
public object Intersections {
    public fun rayPlane(
        ray: Ray3,
        plane: Plane,
    ): Float? {
        val denom = plane.normal.dot(ray.direction)
        if (abs(denom) < 1e-9f) return null
        val t = (plane.distance - plane.normal.dot(ray.origin)) / denom
        return if (t >= 0f) t else null
    }

    public fun raySphere(
        ray: Ray3,
        sphere: Sphere,
    ): Float? {
        val oc = ray.origin - sphere.center
        val a = ray.direction.dot(ray.direction)
        val b = 2f * oc.dot(ray.direction)
        val c = oc.dot(oc) - sphere.radius * sphere.radius
        val discriminant = b * b - 4f * a * c
        if (discriminant < 0f) return null
        val sqrtDisc = sqrt(discriminant)
        val t1 = (-b - sqrtDisc) / (2f * a)
        if (t1 >= 0f) return t1
        val t2 = (-b + sqrtDisc) / (2f * a)
        return if (t2 >= 0f) t2 else null
    }

    public fun rayAabb(
        ray: Ray3,
        box: Aabb3,
    ): Float? {
        var tMin = 0f
        var tMax = Float.POSITIVE_INFINITY
        val origins = floatArrayOf(ray.origin.x, ray.origin.y, ray.origin.z)
        val directions = floatArrayOf(ray.direction.x, ray.direction.y, ray.direction.z)
        val mins = floatArrayOf(box.min.x, box.min.y, box.min.z)
        val maxs = floatArrayOf(box.max.x, box.max.y, box.max.z)
        for (axis in 0..2) {
            if (abs(directions[axis]) < 1e-12f) {
                if (origins[axis] < mins[axis] || origins[axis] > maxs[axis]) return null
            } else {
                var t1 = (mins[axis] - origins[axis]) / directions[axis]
                var t2 = (maxs[axis] - origins[axis]) / directions[axis]
                if (t1 > t2) {
                    val tmp = t1
                    t1 = t2
                    t2 = tmp
                }
                tMin = maxOf(tMin, t1)
                tMax = minOf(tMax, t2)
                if (tMin > tMax) return null
            }
        }
        return tMin
    }

    /** Moller-Trumbore. Returns (t, u, v) or null. */
    public fun rayTriangle(
        ray: Ray3,
        a: Vec3,
        b: Vec3,
        c: Vec3,
    ): Triple<Float, Float, Float>? {
        val edge1 = b - a
        val edge2 = c - a
        val pVec = ray.direction.cross(edge2)
        val det = edge1.dot(pVec)
        if (abs(det) < 1e-9f) return null
        val invDet = 1f / det
        val tVec = ray.origin - a
        val u = tVec.dot(pVec) * invDet
        if (u < 0f || u > 1f) return null
        val qVec = tVec.cross(edge1)
        val v = ray.direction.dot(qVec) * invDet
        if (v < 0f || u + v > 1f) return null
        val t = edge2.dot(qVec) * invDet
        return if (t >= 0f) Triple(t, u, v) else null
    }

    public fun rayCircle(
        ray: Ray2,
        circle: Circle,
    ): Float? {
        val oc = ray.origin - circle.center
        val a = ray.direction.dot(ray.direction)
        val b = 2f * oc.dot(ray.direction)
        val c = oc.dot(oc) - circle.radius * circle.radius
        val discriminant = b * b - 4f * a * c
        if (discriminant < 0f) return null
        val sqrtDisc = sqrt(discriminant)
        val t1 = (-b - sqrtDisc) / (2f * a)
        if (t1 >= 0f) return t1
        val t2 = (-b + sqrtDisc) / (2f * a)
        return if (t2 >= 0f) t2 else null
    }

    /** Segment-segment intersection point in 2D, or null when parallel/disjoint. */
    public fun segmentSegment(
        a1: Vec2,
        a2: Vec2,
        b1: Vec2,
        b2: Vec2,
    ): Vec2? {
        val r = a2 - a1
        val s = b2 - b1
        val denom = Vec2Ops.cross(r, s)
        if (abs(denom) < 1e-12f) return null
        val qp = b1 - a1
        val t = Vec2Ops.cross(qp, s) / denom
        val u = Vec2Ops.cross(qp, r) / denom
        return if (t in 0f..1f && u in 0f..1f) a1 + r * t else null
    }

    public fun closestPointOnSegment(
        p: Vec2,
        a: Vec2,
        b: Vec2,
    ): Vec2 {
        val ab = b - a
        val denom = ab.lengthSquared()
        if (denom == 0f) return a
        val t = ((p - a).dot(ab) / denom).coerceIn(0f, 1f)
        return a + ab * t
    }

    public fun closestPointOnSegment(
        p: Vec3,
        a: Vec3,
        b: Vec3,
    ): Vec3 {
        val ab = b - a
        val denom = ab.lengthSquared()
        if (denom == 0f) return a
        val t = ((p - a).dot(ab) / denom).coerceIn(0f, 1f)
        return a + ab * t
    }

    public fun distancePointSegment(
        p: Vec2,
        a: Vec2,
        b: Vec2,
    ): Float = p.distanceTo(closestPointOnSegment(p, a, b))

    public fun distancePointSegment(
        p: Vec3,
        a: Vec3,
        b: Vec3,
    ): Float = p.distanceTo(closestPointOnSegment(p, a, b))

    /** Closest points between two 3D segments: (pointOnFirst, pointOnSecond, distance). */
    public fun segmentSegment3D(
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
                val denom = a * e - b * b
                s = if (denom > 1e-12f) ((b * f - c * e) / denom).coerceIn(0f, 1f) else 0f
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
        val c1 = p1 + d1 * s
        val c2 = p2 + d2 * t
        return Triple(c1, c2, c1.distanceTo(c2))
    }
}

/** Polygon algorithms for simple polygons (either winding unless noted). */
public object Polygon {
    public fun signedArea(points: List<Vec2>): Float {
        var sum = 0f
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % points.size]
            sum += a.x * b.y - b.x * a.y
        }
        return sum * 0.5f
    }

    public fun area(points: List<Vec2>): Float = abs(signedArea(points))

    public fun isCounterClockwise(points: List<Vec2>): Boolean = signedArea(points) > 0f

    public fun centroid(points: List<Vec2>): Vec2 {
        require(points.isNotEmpty()) { "centroid needs points" }
        var cx = 0f
        var cy = 0f
        var crossSum = 0f
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % points.size]
            val cross = a.x * b.y - b.x * a.y
            crossSum += cross
            cx += (a.x + b.x) * cross
            cy += (a.y + b.y) * cross
        }
        if (abs(crossSum) < 1e-12f) {
            var sum = Vec2.ZERO
            for (p in points) sum += p
            return sum / points.size.toFloat()
        }
        val factor = 1f / (3f * crossSum)
        return Vec2(cx * factor, cy * factor)
    }

    public fun perimeter(points: List<Vec2>): Float {
        var sum = 0f
        for (i in points.indices) {
            sum += points[i].distanceTo(points[(i + 1) % points.size])
        }
        return sum
    }

    /** Even-odd ray casting; boundary points count as inside within epsilon. */
    public fun contains(
        points: List<Vec2>,
        point: Vec2,
    ): Boolean {
        if (points.size < 3) return false
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % points.size]
            if (Intersections.distancePointSegment(point, a, b) < 1e-6f) return true
        }
        var inside = false
        var j = points.size - 1
        for (i in points.indices) {
            val pi = points[i]
            val pj = points[j]
            if ((pi.y > point.y) != (pj.y > point.y)) {
                val xIntersect = (pj.x - pi.x) * (point.y - pi.y) / (pj.y - pi.y) + pi.x
                if (point.x < xIntersect) inside = !inside
            }
            j = i
        }
        return inside
    }

    public fun isConvex(points: List<Vec2>): Boolean {
        if (points.size < 3) return false
        var sign = 0f
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % points.size]
            val c = points[(i + 2) % points.size]
            val cross = Vec2Ops.cross(b - a, c - b)
            if (abs(cross) < 1e-12f) continue
            if (sign == 0f) {
                sign = cross
            } else if (cross * sign < 0f) {
                return false
            }
        }
        return true
    }

    /** Andrew monotone chain. Returns hull vertices counter-clockwise, no repeated endpoint. */
    public fun convexHull(points: List<Vec2>): List<Vec2> {
        val sorted = points.distinct().sortedWith(compareBy({ it.x }, { it.y }))
        if (sorted.size <= 1) return sorted

        fun cross(
            o: Vec2,
            a: Vec2,
            b: Vec2,
        ): Float = Vec2Ops.cross(a - o, b - o)
        val lower = mutableListOf<Vec2>()
        for (p in sorted) {
            while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0f) {
                lower.removeAt(lower.size - 1)
            }
            lower.add(p)
        }
        val upper = mutableListOf<Vec2>()
        for (p in sorted.asReversed()) {
            while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0f) {
                upper.removeAt(upper.size - 1)
            }
            upper.add(p)
        }
        lower.removeAt(lower.size - 1)
        upper.removeAt(upper.size - 1)
        return lower + upper
    }

    /**
     * Ear-clipping triangulation of a simple polygon. Returns index triples
     * into [points]. O(n^2), exact for the polygon sizes editors produce.
     */
    public fun triangulate(points: List<Vec2>): List<Triple<Int, Int, Int>> {
        require(points.size >= 3) { "triangulate needs at least 3 points" }
        val indices = points.indices.toMutableList()
        if (!isCounterClockwise(points)) indices.reverse()
        val triangles = mutableListOf<Triple<Int, Int, Int>>()
        var guard = 0
        while (indices.size > 3) {
            guard++
            require(guard <= points.size * points.size + 16) {
                "triangulation failed: polygon may be self-intersecting"
            }
            var clipped = false
            for (i in indices.indices) {
                val prev = indices[(i + indices.size - 1) % indices.size]
                val current = indices[i]
                val next = indices[(i + 1) % indices.size]
                val a = points[prev]
                val b = points[current]
                val c = points[next]
                if (Vec2Ops.cross(b - a, c - b) <= 0f) continue
                var ear = true
                for (other in indices) {
                    if (other == prev || other == current || other == next) continue
                    if (pointInTriangle(points[other], a, b, c)) {
                        ear = false
                        break
                    }
                }
                if (!ear) continue
                triangles.add(Triple(prev, current, next))
                indices.removeAt(i)
                clipped = true
                break
            }
            require(clipped) { "triangulation failed: no ear found" }
        }
        triangles.add(Triple(indices[0], indices[1], indices[2]))
        return triangles
    }

    public fun pointInTriangle(
        p: Vec2,
        a: Vec2,
        b: Vec2,
        c: Vec2,
    ): Boolean {
        val d1 = Vec2Ops.cross(b - a, p - a)
        val d2 = Vec2Ops.cross(c - b, p - b)
        val d3 = Vec2Ops.cross(a - c, p - c)
        val hasNegative = d1 < -1e-9f || d2 < -1e-9f || d3 < -1e-9f
        val hasPositive = d1 > 1e-9f || d2 > 1e-9f || d3 > 1e-9f
        return !(hasNegative && hasPositive)
    }

    /** Sutherland-Hodgman clipping of a polygon against a convex clip polygon (CCW). */
    public fun clipConvex(
        subject: List<Vec2>,
        clip: List<Vec2>,
    ): List<Vec2> {
        require(clip.size >= 3) { "clip polygon needs at least 3 points" }
        var output = subject
        val clipCcw = if (isCounterClockwise(clip)) clip else clip.asReversed()
        for (i in clipCcw.indices) {
            if (output.isEmpty()) break
            val edgeStart = clipCcw[i]
            val edgeEnd = clipCcw[(i + 1) % clipCcw.size]
            val input = output
            output = mutableListOf()

            fun inside(p: Vec2): Boolean = Vec2Ops.cross(edgeEnd - edgeStart, p - edgeStart) >= -1e-9f
            var previous = input[input.size - 1]
            var previousInside = inside(previous)
            for (current in input) {
                val currentInside = inside(current)
                if (currentInside != previousInside) {
                    val denom = Vec2Ops.cross(edgeEnd - edgeStart, current - previous)
                    if (abs(denom) > 1e-12f) {
                        val t = Vec2Ops.cross(edgeEnd - edgeStart, edgeStart - previous) / denom
                        output.add(previous + (current - previous) * t)
                    }
                }
                if (currentInside) output.add(current)
                previous = current
                previousInside = currentInside
            }
        }
        return output
    }

    /** Douglas-Peucker simplification keeping endpoints. */
    public fun simplify(
        points: List<Vec2>,
        epsilon: Float,
    ): List<Vec2> {
        require(epsilon >= 0f) { "epsilon must be >= 0" }
        if (points.size <= 2) return points
        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.size - 1] = true

        fun recurse(
            from: Int,
            to: Int,
        ) {
            var maxDist = 0f
            var index = -1
            for (i in from + 1 until to) {
                val dist = Intersections.distancePointSegment(points[i], points[from], points[to])
                if (dist > maxDist) {
                    maxDist = dist
                    index = i
                }
            }
            if (index >= 0 && maxDist > epsilon) {
                keep[index] = true
                recurse(from, index)
                recurse(index, to)
            }
        }
        recurse(0, points.size - 1)
        return points.filterIndexed { index, _ -> keep[index] }
    }

    /**
     * Delaunay triangulation (Bowyer-Watson) of a point set.
     * Returns index triples into [points].
     */
    public fun delaunay(points: List<Vec2>): List<Triple<Int, Int, Int>> {
        require(points.size >= 3) { "delaunay needs at least 3 points" }
        val box = Aabb2.ofPoints(points)
        val span = maxOf(box.width, box.height, 1f) * 100f
        val center = box.center
        val extended =
            points +
                listOf(
                    Vec2(center.x - span, center.y - span),
                    Vec2(center.x, center.y + span),
                    Vec2(center.x + span, center.y - span),
                )
        val superIndices = listOf(points.size, points.size + 1, points.size + 2)
        var triangles = mutableListOf(Triple(superIndices[0], superIndices[1], superIndices[2]))

        fun circumcircleContains(
            tri: Triple<Int, Int, Int>,
            p: Vec2,
        ): Boolean {
            val a = extended[tri.first]
            val b = extended[tri.second]
            val c = extended[tri.third]
            val d = 2f * (a.x * (b.y - c.y) + b.x * (c.y - a.y) + c.x * (a.y - b.y))
            if (abs(d) < 1e-12f) return false
            val aSq = a.x * a.x + a.y * a.y
            val bSq = b.x * b.x + b.y * b.y
            val cSq = c.x * c.x + c.y * c.y
            val ux = (aSq * (b.y - c.y) + bSq * (c.y - a.y) + cSq * (a.y - b.y)) / d
            val uy = (aSq * (c.x - b.x) + bSq * (a.x - c.x) + cSq * (b.x - a.x)) / d
            val centerPoint = Vec2(ux, uy)
            return centerPoint.distanceTo(p) < centerPoint.distanceTo(a) - 1e-9f
        }
        for (pointIndex in points.indices) {
            val point = points[pointIndex]
            val bad = triangles.filter { circumcircleContains(it, point) }
            val edgeCounts = mutableMapOf<Pair<Int, Int>, Int>()
            val directedEdges = mutableListOf<Pair<Int, Int>>()
            for (tri in bad) {
                val edges =
                    listOf(
                        tri.first to tri.second,
                        tri.second to tri.third,
                        tri.third to tri.first,
                    )
                for (edge in edges) {
                    val key = if (edge.first < edge.second) edge else edge.second to edge.first
                    edgeCounts[key] = (edgeCounts[key] ?: 0) + 1
                    directedEdges.add(edge)
                }
            }
            triangles = triangles.filter { it !in bad }.toMutableList()
            for (edge in directedEdges) {
                val key = if (edge.first < edge.second) edge else edge.second to edge.first
                if (edgeCounts[key] == 1) {
                    triangles.add(Triple(edge.first, edge.second, pointIndex))
                }
            }
        }
        return triangles.filter { tri ->
            tri.first < points.size && tri.second < points.size && tri.third < points.size
        }
    }
}

/** View frustum as six planes (inward normals), extracted from a view-projection matrix. */
public class Frustum(
    public val planes: List<Plane>,
) {
    init {
        require(planes.size == 6) { "Frustum needs exactly 6 planes" }
    }

    public fun containsPoint(p: Vec3): Boolean = planes.all { it.signedDistance(p) >= 0f }

    public fun intersectsSphere(sphere: Sphere): Boolean = planes.all { it.signedDistance(sphere.center) >= -sphere.radius }

    public fun intersectsAabb(box: Aabb3): Boolean {
        for (plane in planes) {
            val positive =
                Vec3(
                    if (plane.normal.x >= 0f) box.max.x else box.min.x,
                    if (plane.normal.y >= 0f) box.max.y else box.min.y,
                    if (plane.normal.z >= 0f) box.max.z else box.min.z,
                )
            if (plane.signedDistance(positive) < 0f) return false
        }
        return true
    }

    public companion object {
        /** Gribb-Hartmann extraction for row-major matrices with clip depth in [-1, 1]. */
        public fun fromViewProjection(m: Mat4): Frustum {
            fun row(r: Int): FloatArray = floatArrayOf(m[r, 0], m[r, 1], m[r, 2], m[r, 3])

            fun combine(
                a: FloatArray,
                b: FloatArray,
                sign: Float,
            ): Plane {
                val normal = Vec3(a[0] + sign * b[0], a[1] + sign * b[1], a[2] + sign * b[2])
                val length = normal.length()
                require(length > 0f) { "degenerate frustum plane" }
                return Plane(normal / length, -(a[3] + sign * b[3]) / length)
            }
            val r0 = row(0)
            val r1 = row(1)
            val r2 = row(2)
            val r3 = row(3)
            return Frustum(
                listOf(
                    combine(r3, r0, 1f),
                    combine(r3, r0, -1f),
                    combine(r3, r1, 1f),
                    combine(r3, r1, -1f),
                    combine(r3, r2, 1f),
                    combine(r3, r2, -1f),
                ),
            )
        }
    }
}

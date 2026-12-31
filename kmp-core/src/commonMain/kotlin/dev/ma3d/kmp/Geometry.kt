package dev.ma3d.kmp

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Float geometry for the common layer: rendering-adjacent math that must give
// bit-identical results on JVM, JS, Wasm and Native for replay/lockstep
// checks. Only operations with exactly-specified IEEE-754 semantics are used
// (add/mul/div/sqrt); no transcendentals, whose last-bit results differ per
// platform libm. For simulation state prefer Fixed/FixedVec2/FixedVec3.

/** Immutable 2D float vector. */
public data class Vec2f(
    public val x: Float,
    public val y: Float,
) {
    public operator fun plus(other: Vec2f): Vec2f = Vec2f(x + other.x, y + other.y)

    public operator fun minus(other: Vec2f): Vec2f = Vec2f(x - other.x, y - other.y)

    public operator fun times(scale: Float): Vec2f = Vec2f(x * scale, y * scale)

    public operator fun div(scale: Float): Vec2f = Vec2f(x / scale, y / scale)

    public operator fun unaryMinus(): Vec2f = Vec2f(-x, -y)

    public fun dot(other: Vec2f): Float = x * other.x + y * other.y

    /** Z component of the 3D cross product; positive when [other] is CCW from this. */
    public fun cross(other: Vec2f): Float = x * other.y - y * other.x

    public fun lengthSquared(): Float = x * x + y * y

    public fun length(): Float = sqrt(lengthSquared())

    public fun distanceTo(other: Vec2f): Float = (this - other).length()

    public fun distanceSquaredTo(other: Vec2f): Float = (this - other).lengthSquared()

    /** Unit vector, or [ZERO] when the length is zero (never NaN). */
    public fun normalizedOrZero(): Vec2f {
        val len = length()
        return if (len == 0f) ZERO else this / len
    }

    /** Left-hand perpendicular (rotated +90 degrees). */
    public fun perpendicular(): Vec2f = Vec2f(-y, x)

    public fun lerp(
        other: Vec2f,
        t: Float,
    ): Vec2f = Vec2f(x + (other.x - x) * t, y + (other.y - y) * t)

    public fun componentMin(other: Vec2f): Vec2f = Vec2f(min(x, other.x), min(y, other.y))

    public fun componentMax(other: Vec2f): Vec2f = Vec2f(max(x, other.x), max(y, other.y))

    public fun isFinite(): Boolean = x.isFinite() && y.isFinite()

    public companion object {
        public val ZERO: Vec2f = Vec2f(0f, 0f)
        public val ONE: Vec2f = Vec2f(1f, 1f)
        public val UNIT_X: Vec2f = Vec2f(1f, 0f)
        public val UNIT_Y: Vec2f = Vec2f(0f, 1f)
    }
}

/** Immutable 3D float vector. */
public data class Vec3f(
    public val x: Float,
    public val y: Float,
    public val z: Float,
) {
    public operator fun plus(other: Vec3f): Vec3f = Vec3f(x + other.x, y + other.y, z + other.z)

    public operator fun minus(other: Vec3f): Vec3f = Vec3f(x - other.x, y - other.y, z - other.z)

    public operator fun times(scale: Float): Vec3f = Vec3f(x * scale, y * scale, z * scale)

    public operator fun div(scale: Float): Vec3f = Vec3f(x / scale, y / scale, z / scale)

    public operator fun unaryMinus(): Vec3f = Vec3f(-x, -y, -z)

    public fun dot(other: Vec3f): Float = x * other.x + y * other.y + z * other.z

    public fun cross(other: Vec3f): Vec3f =
        Vec3f(
            y * other.z - z * other.y,
            z * other.x - x * other.z,
            x * other.y - y * other.x,
        )

    public fun lengthSquared(): Float = x * x + y * y + z * z

    public fun length(): Float = sqrt(lengthSquared())

    public fun distanceTo(other: Vec3f): Float = (this - other).length()

    public fun normalizedOrZero(): Vec3f {
        val len = length()
        return if (len == 0f) ZERO else this / len
    }

    public fun lerp(
        other: Vec3f,
        t: Float,
    ): Vec3f = Vec3f(x + (other.x - x) * t, y + (other.y - y) * t, z + (other.z - z) * t)

    public fun componentMin(other: Vec3f): Vec3f = Vec3f(min(x, other.x), min(y, other.y), min(z, other.z))

    public fun componentMax(other: Vec3f): Vec3f = Vec3f(max(x, other.x), max(y, other.y), max(z, other.z))

    public fun isFinite(): Boolean = x.isFinite() && y.isFinite() && z.isFinite()

    public fun xy(): Vec2f = Vec2f(x, y)

    public companion object {
        public val ZERO: Vec3f = Vec3f(0f, 0f, 0f)
        public val ONE: Vec3f = Vec3f(1f, 1f, 1f)
        public val UNIT_X: Vec3f = Vec3f(1f, 0f, 0f)
        public val UNIT_Y: Vec3f = Vec3f(0f, 1f, 0f)
        public val UNIT_Z: Vec3f = Vec3f(0f, 0f, 1f)
    }
}

/** Axis-aligned bounding box in 2D. Invariant: min <= max componentwise. */
public data class Aabb2f(
    public val min: Vec2f,
    public val max: Vec2f,
) {
    init {
        require(min.x <= max.x && min.y <= max.y) { "Aabb2f min must be <= max, got $min..$max" }
    }

    public fun size(): Vec2f = max - min

    public fun center(): Vec2f = (min + max) * 0.5f

    public fun area(): Float = (max.x - min.x) * (max.y - min.y)

    public fun contains(point: Vec2f): Boolean = point.x >= min.x && point.x <= max.x && point.y >= min.y && point.y <= max.y

    public fun contains(other: Aabb2f): Boolean = contains(other.min) && contains(other.max)

    public fun intersects(other: Aabb2f): Boolean =
        min.x <= other.max.x && max.x >= other.min.x && min.y <= other.max.y && max.y >= other.min.y

    public fun intersection(other: Aabb2f): Aabb2f? {
        if (!intersects(other)) return null
        return Aabb2f(min.componentMax(other.min), max.componentMin(other.max))
    }

    public fun union(other: Aabb2f): Aabb2f = Aabb2f(min.componentMin(other.min), max.componentMax(other.max))

    public fun expanded(margin: Float): Aabb2f = Aabb2f(min - Vec2f(margin, margin), max + Vec2f(margin, margin))

    public fun expandedToInclude(point: Vec2f): Aabb2f = Aabb2f(min.componentMin(point), max.componentMax(point))

    public fun clampPoint(point: Vec2f): Vec2f = Vec2f(point.x.coerceIn(min.x, max.x), point.y.coerceIn(min.y, max.y))

    /** Squared distance from [point] to the box; 0 when inside. */
    public fun distanceSquaredTo(point: Vec2f): Float = (clampPoint(point) - point).lengthSquared()

    public companion object {
        public fun ofPoints(points: List<Vec2f>): Aabb2f {
            require(points.isNotEmpty()) { "Aabb2f.ofPoints needs at least one point" }
            var lo = points[0]
            var hi = points[0]
            for (i in 1 until points.size) {
                lo = lo.componentMin(points[i])
                hi = hi.componentMax(points[i])
            }
            return Aabb2f(lo, hi)
        }

        public fun fromCenterSize(
            center: Vec2f,
            size: Vec2f,
        ): Aabb2f {
            val half = size * 0.5f
            return Aabb2f(center - half, center + half)
        }
    }
}

/** Axis-aligned bounding box in 3D. Invariant: min <= max componentwise. */
public data class Aabb3f(
    public val min: Vec3f,
    public val max: Vec3f,
) {
    init {
        require(min.x <= max.x && min.y <= max.y && min.z <= max.z) { "Aabb3f min must be <= max" }
    }

    public fun size(): Vec3f = max - min

    public fun center(): Vec3f = (min + max) * 0.5f

    public fun volume(): Float {
        val s = size()
        return s.x * s.y * s.z
    }

    public fun surfaceArea(): Float {
        val s = size()
        return 2f * (s.x * s.y + s.y * s.z + s.z * s.x)
    }

    public fun contains(point: Vec3f): Boolean =
        point.x >= min.x &&
            point.x <= max.x &&
            point.y >= min.y &&
            point.y <= max.y &&
            point.z >= min.z &&
            point.z <= max.z

    public fun intersects(other: Aabb3f): Boolean =
        min.x <= other.max.x &&
            max.x >= other.min.x &&
            min.y <= other.max.y &&
            max.y >= other.min.y &&
            min.z <= other.max.z &&
            max.z >= other.min.z

    public fun union(other: Aabb3f): Aabb3f = Aabb3f(min.componentMin(other.min), max.componentMax(other.max))

    public fun expanded(margin: Float): Aabb3f {
        val m = Vec3f(margin, margin, margin)
        return Aabb3f(min - m, max + m)
    }

    public fun clampPoint(point: Vec3f): Vec3f =
        Vec3f(
            point.x.coerceIn(min.x, max.x),
            point.y.coerceIn(min.y, max.y),
            point.z.coerceIn(min.z, max.z),
        )

    public fun distanceSquaredTo(point: Vec3f): Float = (clampPoint(point) - point).lengthSquared()

    /** The 8 corners, in a stable order (x fastest, then y, then z). */
    public fun corners(): List<Vec3f> {
        val out = ArrayList<Vec3f>(8)
        for (zi in 0..1) {
            for (yi in 0..1) {
                for (xi in 0..1) {
                    out.add(
                        Vec3f(
                            if (xi == 0) min.x else max.x,
                            if (yi == 0) min.y else max.y,
                            if (zi == 0) min.z else max.z,
                        ),
                    )
                }
            }
        }
        return out
    }

    public companion object {
        public fun ofPoints(points: List<Vec3f>): Aabb3f {
            require(points.isNotEmpty()) { "Aabb3f.ofPoints needs at least one point" }
            var lo = points[0]
            var hi = points[0]
            for (i in 1 until points.size) {
                lo = lo.componentMin(points[i])
                hi = hi.componentMax(points[i])
            }
            return Aabb3f(lo, hi)
        }
    }
}

/** Circle in 2D. */
public data class CircleF(
    public val center: Vec2f,
    public val radius: Float,
) {
    init {
        require(radius >= 0f) { "radius must be >= 0" }
    }

    public fun contains(point: Vec2f): Boolean = center.distanceSquaredTo(point) <= radius * radius

    public fun intersects(other: CircleF): Boolean {
        val r = radius + other.radius
        return center.distanceSquaredTo(other.center) <= r * r
    }

    public fun bounds(): Aabb2f = Aabb2f.fromCenterSize(center, Vec2f(radius * 2f, radius * 2f))
}

/** Sphere in 3D. */
public data class SphereF(
    public val center: Vec3f,
    public val radius: Float,
) {
    init {
        require(radius >= 0f) { "radius must be >= 0" }
    }

    public fun contains(point: Vec3f): Boolean = (point - center).lengthSquared() <= radius * radius

    public fun intersects(other: SphereF): Boolean {
        val r = radius + other.radius
        return (center - other.center).lengthSquared() <= r * r
    }

    public fun intersects(box: Aabb3f): Boolean = box.distanceSquaredTo(center) <= radius * radius

    public fun bounds(): Aabb3f {
        val r = Vec3f(radius, radius, radius)
        return Aabb3f(center - r, center + r)
    }
}

/** Ray in 2D; [direction] need not be normalized, t is measured in direction units. */
public data class Ray2f(
    public val origin: Vec2f,
    public val direction: Vec2f,
) {
    public fun pointAt(t: Float): Vec2f = origin + direction * t

    /** Smallest t >= 0 hitting [circle], or null. Tangent counts as a hit. */
    public fun intersect(circle: CircleF): Float? {
        val oc = origin - circle.center
        val a = direction.dot(direction)
        if (a == 0f) return null
        val b = 2f * oc.dot(direction)
        val c = oc.dot(oc) - circle.radius * circle.radius
        val disc = b * b - 4f * a * c
        if (disc < 0f) return null
        val root = sqrt(disc)
        val t0 = (-b - root) / (2f * a)
        if (t0 >= 0f) return t0
        val t1 = (-b + root) / (2f * a)
        return if (t1 >= 0f) t1 else null
    }

    /** Entry t >= 0 into [box] (slab method), 0 when the origin is inside, or null. */
    public fun intersect(box: Aabb2f): Float? {
        var tMin = 0f
        var tMax = Float.POSITIVE_INFINITY
        // X slab
        if (direction.x == 0f) {
            if (origin.x < box.min.x || origin.x > box.max.x) return null
        } else {
            var t1 = (box.min.x - origin.x) / direction.x
            var t2 = (box.max.x - origin.x) / direction.x
            if (t1 > t2) {
                val tmp = t1
                t1 = t2
                t2 = tmp
            }
            tMin = max(tMin, t1)
            tMax = min(tMax, t2)
            if (tMin > tMax) return null
        }
        // Y slab
        if (direction.y == 0f) {
            if (origin.y < box.min.y || origin.y > box.max.y) return null
        } else {
            var t1 = (box.min.y - origin.y) / direction.y
            var t2 = (box.max.y - origin.y) / direction.y
            if (t1 > t2) {
                val tmp = t1
                t1 = t2
                t2 = tmp
            }
            tMin = max(tMin, t1)
            tMax = min(tMax, t2)
            if (tMin > tMax) return null
        }
        return tMin
    }

    /**
     * t along this ray where it crosses segment [a]..[b], or null when parallel
     * or when the crossing falls outside the segment / behind the origin.
     */
    public fun intersectSegment(
        a: Vec2f,
        b: Vec2f,
    ): Float? {
        val edge = b - a
        val denom = direction.cross(edge)
        if (denom == 0f) return null
        val ao = a - origin
        val t = ao.cross(edge) / denom
        val u = ao.cross(direction) / denom
        return if (t >= 0f && u >= 0f && u <= 1f) t else null
    }
}

/** Ray in 3D; [direction] need not be normalized. */
public data class Ray3f(
    public val origin: Vec3f,
    public val direction: Vec3f,
) {
    public fun pointAt(t: Float): Vec3f = origin + direction * t

    public fun intersect(sphere: SphereF): Float? {
        val oc = origin - sphere.center
        val a = direction.dot(direction)
        if (a == 0f) return null
        val b = 2f * oc.dot(direction)
        val c = oc.dot(oc) - sphere.radius * sphere.radius
        val disc = b * b - 4f * a * c
        if (disc < 0f) return null
        val root = sqrt(disc)
        val t0 = (-b - root) / (2f * a)
        if (t0 >= 0f) return t0
        val t1 = (-b + root) / (2f * a)
        return if (t1 >= 0f) t1 else null
    }

    /** Entry t >= 0 into [box] (slab method), 0 when inside, or null. */
    public fun intersect(box: Aabb3f): Float? {
        var tMin = 0f
        var tMax = Float.POSITIVE_INFINITY
        val o = floatArrayOf(origin.x, origin.y, origin.z)
        val d = floatArrayOf(direction.x, direction.y, direction.z)
        val lo = floatArrayOf(box.min.x, box.min.y, box.min.z)
        val hi = floatArrayOf(box.max.x, box.max.y, box.max.z)
        for (axis in 0..2) {
            if (d[axis] == 0f) {
                if (o[axis] < lo[axis] || o[axis] > hi[axis]) return null
            } else {
                var t1 = (lo[axis] - o[axis]) / d[axis]
                var t2 = (hi[axis] - o[axis]) / d[axis]
                if (t1 > t2) {
                    val tmp = t1
                    t1 = t2
                    t2 = tmp
                }
                tMin = max(tMin, t1)
                tMax = min(tMax, t2)
                if (tMin > tMax) return null
            }
        }
        return tMin
    }

    /**
     * Moller-Trumbore triangle intersection. Returns t >= 0, or null.
     * Both windings are accepted (no back-face culling) so picking works on
     * double-sided geometry.
     */
    public fun intersectTriangle(
        a: Vec3f,
        b: Vec3f,
        c: Vec3f,
    ): Float? {
        val edge1 = b - a
        val edge2 = c - a
        val p = direction.cross(edge2)
        val det = edge1.dot(p)
        if (abs(det) < 1e-12f) return null
        val invDet = 1f / det
        val tv = origin - a
        val u = tv.dot(p) * invDet
        if (u < 0f || u > 1f) return null
        val q = tv.cross(edge1)
        val v = direction.dot(q) * invDet
        if (v < 0f || u + v > 1f) return null
        val t = edge2.dot(q) * invDet
        return if (t >= 0f) t else null
    }
}

/** Segment/segment and point/segment queries in 2D. */
public object Segment2f {
    /** Closest point on segment [a]..[b] to [point]; degenerate segment returns [a]. */
    public fun closestPoint(
        a: Vec2f,
        b: Vec2f,
        point: Vec2f,
    ): Vec2f {
        val ab = b - a
        val lenSq = ab.lengthSquared()
        if (lenSq == 0f) return a
        val t = ((point - a).dot(ab) / lenSq).coerceIn(0f, 1f)
        return a + ab * t
    }

    public fun distanceToPoint(
        a: Vec2f,
        b: Vec2f,
        point: Vec2f,
    ): Float = closestPoint(a, b, point).distanceTo(point)

    /**
     * Proper intersection point of segments [a]..[b] and [c]..[d], including
     * endpoint touches. Collinear overlapping segments return the first
     * overlapping endpoint of the second segment, or null when disjoint.
     */
    public fun intersection(
        a: Vec2f,
        b: Vec2f,
        c: Vec2f,
        d: Vec2f,
    ): Vec2f? {
        val r = b - a
        val s = d - c
        val denom = r.cross(s)
        val ca = c - a
        if (denom == 0f) {
            if (ca.cross(r) != 0f) return null // parallel, distinct lines
            // Collinear: report c if it lies on a..b, else d, else a if on c..d.
            if (onSegment(a, b, c)) return c
            if (onSegment(a, b, d)) return d
            if (onSegment(c, d, a)) return a
            return null
        }
        val t = ca.cross(s) / denom
        val u = ca.cross(r) / denom
        return if (t in 0f..1f && u in 0f..1f) a + r * t else null
    }

    public fun intersects(
        a: Vec2f,
        b: Vec2f,
        c: Vec2f,
        d: Vec2f,
    ): Boolean = intersection(a, b, c, d) != null

    private fun onSegment(
        a: Vec2f,
        b: Vec2f,
        p: Vec2f,
    ): Boolean {
        if ((p - a).cross(b - a) != 0f) return false
        return p.x >= min(a.x, b.x) &&
            p.x <= max(a.x, b.x) &&
            p.y >= min(a.y, b.y) &&
            p.y <= max(a.y, b.y)
    }
}

/** Polygon queries over a simple polygon given as an ordered vertex ring. */
public object Polygon2f {
    /** Signed area; positive for counter-clockwise winding. */
    public fun signedArea(vertices: List<Vec2f>): Float {
        var sum = 0f
        for (i in vertices.indices) {
            val p = vertices[i]
            val q = vertices[(i + 1) % vertices.size]
            sum += p.x * q.y - q.x * p.y
        }
        return sum * 0.5f
    }

    public fun area(vertices: List<Vec2f>): Float = abs(signedArea(vertices))

    public fun isCounterClockwise(vertices: List<Vec2f>): Boolean = signedArea(vertices) > 0f

    /** Area centroid; falls back to the vertex average for degenerate (zero-area) rings. */
    public fun centroid(vertices: List<Vec2f>): Vec2f {
        require(vertices.isNotEmpty()) { "centroid of empty polygon" }
        var crossSum = 0f
        var cx = 0f
        var cy = 0f
        for (i in vertices.indices) {
            val p = vertices[i]
            val q = vertices[(i + 1) % vertices.size]
            val cr = p.x * q.y - q.x * p.y
            crossSum += cr
            cx += (p.x + q.x) * cr
            cy += (p.y + q.y) * cr
        }
        if (crossSum == 0f) {
            var avg = Vec2f.ZERO
            for (v in vertices) avg += v
            return avg / vertices.size.toFloat()
        }
        val factor = 1f / (3f * crossSum)
        return Vec2f(cx * factor, cy * factor)
    }

    public fun perimeter(vertices: List<Vec2f>): Float {
        var sum = 0f
        for (i in vertices.indices) {
            sum += vertices[i].distanceTo(vertices[(i + 1) % vertices.size])
        }
        return sum
    }

    /** Even-odd ray cast; points exactly on an edge count as inside. */
    public fun containsPoint(
        vertices: List<Vec2f>,
        point: Vec2f,
    ): Boolean {
        if (vertices.size < 3) return false
        var inside = false
        var j = vertices.size - 1
        for (i in vertices.indices) {
            val pi = vertices[i]
            val pj = vertices[j]
            if (Segment2f.distanceToPoint(pi, pj, point) == 0f) return true
            if ((pi.y > point.y) != (pj.y > point.y)) {
                val xCross = pi.x + (point.y - pi.y) / (pj.y - pi.y) * (pj.x - pi.x)
                if (point.x < xCross) inside = !inside
            }
            j = i
        }
        return inside
    }

    /**
     * Andrew monotone-chain convex hull, counter-clockwise, without repeating
     * the first point. Collinear points on hull edges are dropped. Fewer than
     * 3 distinct points returns the distinct points sorted lexicographically.
     */
    public fun convexHull(points: List<Vec2f>): List<Vec2f> {
        val sorted = points.distinct().sortedWith(compareBy({ it.x }, { it.y }))
        if (sorted.size < 3) return sorted

        fun cross(
            o: Vec2f,
            a: Vec2f,
            b: Vec2f,
        ): Float = (a - o).cross(b - o)
        val lower = ArrayList<Vec2f>()
        for (p in sorted) {
            while (lower.size >= 2 && cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0f) {
                lower.removeAt(lower.size - 1)
            }
            lower.add(p)
        }
        val upper = ArrayList<Vec2f>()
        for (i in sorted.indices.reversed()) {
            val p = sorted[i]
            while (upper.size >= 2 && cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0f) {
                upper.removeAt(upper.size - 1)
            }
            upper.add(p)
        }
        // Drop the last point of each chain: it repeats the other's first.
        lower.removeAt(lower.size - 1)
        upper.removeAt(upper.size - 1)
        return lower + upper
    }

    /** Barycentric coordinates of [point] in triangle a,b,c as (wa, wb, wc); null if degenerate. */
    public fun barycentric(
        point: Vec2f,
        a: Vec2f,
        b: Vec2f,
        c: Vec2f,
    ): Triple<Float, Float, Float>? {
        val v0 = b - a
        val v1 = c - a
        val v2 = point - a
        val denom = v0.cross(v1)
        if (denom == 0f) return null
        val wb = v2.cross(v1) / denom
        val wc = v0.cross(v2) / denom
        return Triple(1f - wb - wc, wb, wc)
    }
}

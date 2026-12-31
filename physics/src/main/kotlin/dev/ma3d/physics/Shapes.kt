package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs

/**
 * Collision shapes and penetration queries for Ma3d physics (Fase 1+2).
 *
 * Conventions, shared by every query in this module:
 * - Right-handed coordinates, Y up, units are metres, angles are radians.
 * - [Collision.normal] is the unit direction in which the FIRST shape must move
 *   to separate from the second shape; [Collision.depth] is how far (> 0).
 *   Touching exactly (depth == 0) is not a collision and returns null.
 * - [Collision.point] is an approximate contact point on the second shape.
 * - All queries are pure functions of their inputs: no wall-clock, no hash-map
 *   iteration, no hidden state. Same inputs, same bits out, on the same JVM.
 */

private fun requireFinite(
    v: Vec3,
    name: String,
) {
    require(v.isFinite()) { "$name must be finite, got $v" }
}

private fun requirePositiveFinite(
    value: Float,
    name: String,
) {
    require(value.isFinite() && value > 0f) { "$name must be positive and finite, got $value" }
}

/** Sphere shape. */
public data class Sphere(
    public val center: Vec3,
    public val radius: Float,
) {
    init {
        requireFinite(center, "Sphere.center")
        requirePositiveFinite(radius, "Sphere.radius")
    }
}

/** Axis-aligned box. [min] must be component-wise <= [max]. */
public data class Aabb(
    public val min: Vec3,
    public val max: Vec3,
) {
    init {
        requireFinite(min, "Aabb.min")
        requireFinite(max, "Aabb.max")
        require(min.x <= max.x && min.y <= max.y && min.z <= max.z) {
            "Aabb.min must be <= max component-wise, got min=$min max=$max"
        }
    }

    public fun center(): Vec3 = (min + max) * 0.5f

    public fun halfExtents(): Vec3 = (max - min) * 0.5f

    public fun size(): Vec3 = max - min

    public fun contains(point: Vec3): Boolean =
        point.x >= min.x &&
            point.x <= max.x &&
            point.y >= min.y &&
            point.y <= max.y &&
            point.z >= min.z &&
            point.z <= max.z

    /** Closest point of the box to [point]; [point] itself when inside. */
    public fun closestPoint(point: Vec3): Vec3 =
        Vec3(
            point.x.coerceIn(min.x, max.x),
            point.y.coerceIn(min.y, max.y),
            point.z.coerceIn(min.z, max.z),
        )

    /** Box grown by [amount] on every side (Minkowski sum with a cube). */
    public fun expanded(amount: Float): Aabb {
        require(amount.isFinite() && amount >= 0f) { "amount must be >= 0, got $amount" }
        val e = Vec3(amount, amount, amount)
        return Aabb(min - e, max + e)
    }

    public fun translated(offset: Vec3): Aabb = Aabb(min + offset, max + offset)

    public companion object {
        public fun fromCenterHalfExtents(
            center: Vec3,
            halfExtents: Vec3,
        ): Aabb {
            requireFinite(halfExtents, "halfExtents")
            require(halfExtents.x >= 0f && halfExtents.y >= 0f && halfExtents.z >= 0f) {
                "halfExtents must be >= 0, got $halfExtents"
            }
            return Aabb(center - halfExtents, center + halfExtents)
        }
    }
}

/**
 * Infinite plane: points p with normal . p == [distance]. [normal] must be unit
 * length (use [fromPointNormal] to build one from arbitrary input). The solid
 * side is the negative side; shapes are pushed toward [normal].
 */
public data class Plane(
    public val normal: Vec3,
    public val distance: Float,
) {
    init {
        requireFinite(normal, "Plane.normal")
        require(distance.isFinite()) { "Plane.distance must be finite, got $distance" }
        require(abs(normal.length() - 1f) <= 1e-4f) { "Plane.normal must be unit length, got $normal" }
    }

    /** Signed distance from [point] to the plane; positive on the normal side. */
    public fun signedDistance(point: Vec3): Float = normal.dot(point) - distance

    public fun closestPoint(point: Vec3): Vec3 = point - normal * signedDistance(point)

    public companion object {
        /** Horizontal ground plane at height [y], normal pointing up. */
        public fun ground(y: Float = 0f): Plane = Plane(Vec3.UP, y)

        public fun fromPointNormal(
            point: Vec3,
            normal: Vec3,
        ): Plane {
            val n = normal.normalized()
            return Plane(n, n.dot(point))
        }
    }
}

/**
 * Capsule: segment [start]-[end] swept by [radius]. A zero-length segment is a
 * sphere. The character controller uses a vertical capsule (see [vertical]).
 */
public data class Capsule(
    public val start: Vec3,
    public val end: Vec3,
    public val radius: Float,
) {
    init {
        requireFinite(start, "Capsule.start")
        requireFinite(end, "Capsule.end")
        requirePositiveFinite(radius, "Capsule.radius")
    }

    public fun center(): Vec3 = (start + end) * 0.5f

    /** Closest point on the capsule axis segment to [point]. */
    public fun closestPointOnAxis(point: Vec3): Vec3 = Geom.closestPointOnSegment(point, start, end)

    public fun translated(offset: Vec3): Capsule = Capsule(start + offset, end + offset, radius)

    public companion object {
        /**
         * Vertical capsule standing on [feet]: bottom of the capsule is exactly
         * at feet.y, top at feet.y + [height]. Requires height >= 2 * radius.
         */
        public fun vertical(
            feet: Vec3,
            radius: Float,
            height: Float,
        ): Capsule {
            requirePositiveFinite(height, "height")
            require(height >= 2f * radius) { "height ($height) must be >= 2*radius (${2f * radius})" }
            return Capsule(
                Vec3(feet.x, feet.y + radius, feet.z),
                Vec3(feet.x, feet.y + height - radius, feet.z),
                radius,
            )
        }
    }
}

/**
 * Penetration result. Move the first shape by normal * depth to separate it.
 * [point] approximates the contact point on the second shape's surface.
 */
public data class Collision(
    public val normal: Vec3,
    public val depth: Float,
    public val point: Vec3,
) {
    init {
        requireFinite(normal, "Collision.normal")
        require(depth.isFinite() && depth > 0f) { "Collision.depth must be > 0, got $depth" }
    }

    /** Same contact seen from the other shape (normal reversed). */
    public fun flipped(): Collision = Collision(-normal, depth, point)
}

/** Deterministic closest-point helpers. Internal: not part of the frozen API. */
internal object Geom {
    private const val EPS: Float = 1e-9f

    public fun closestPointOnSegment(
        point: Vec3,
        a: Vec3,
        b: Vec3,
    ): Vec3 {
        val ab = b - a
        val lenSq = ab.lengthSquared()
        if (lenSq <= EPS) return a
        val t = ((point - a).dot(ab) / lenSq).coerceIn(0f, 1f)
        return a + ab * t
    }

    /** Closest points between segments p1-q1 and p2-q2 (Ericson, RTCD 5.1.9). */
    public fun segmentSegmentClosest(
        p1: Vec3,
        q1: Vec3,
        p2: Vec3,
        q2: Vec3,
    ): Pair<Vec3, Vec3> {
        val d1 = q1 - p1
        val d2 = q2 - p2
        val r = p1 - p2
        val a = d1.dot(d1)
        val e = d2.dot(d2)
        val f = d2.dot(r)
        var s: Float
        var t: Float
        if (a <= EPS && e <= EPS) {
            return p1 to p2
        }
        if (a <= EPS) {
            s = 0f
            t = (f / e).coerceIn(0f, 1f)
        } else {
            val c = d1.dot(r)
            if (e <= EPS) {
                t = 0f
                s = (-c / a).coerceIn(0f, 1f)
            } else {
                val b = d1.dot(d2)
                val denom = a * e - b * b
                s = if (denom > EPS) ((b * f - c * e) / denom).coerceIn(0f, 1f) else 0f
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
        return (p1 + d1 * s) to (p2 + d2 * t)
    }

    /**
     * Closest points between segment a-b and [box]: (pointOnSegment, pointOnBox).
     * Alternating projection on two convex sets, fixed iteration count, so the
     * result is a deterministic function of the inputs. When the segment
     * intersects the box both points coincide (distance zero).
     */
    public fun segmentAabbClosest(
        a: Vec3,
        b: Vec3,
        box: Aabb,
    ): Pair<Vec3, Vec3> {
        var onSegment = (a + b) * 0.5f
        var onBox = box.closestPoint(onSegment)
        repeat(16) {
            onSegment = closestPointOnSegment(onBox, a, b)
            onBox = box.closestPoint(onSegment)
        }
        return onSegment to onBox
    }

    public fun segmentAabbDistance(
        a: Vec3,
        b: Vec3,
        box: Aabb,
    ): Float {
        val (onSegment, onBox) = segmentAabbClosest(a, b, box)
        return onSegment.distanceTo(onBox)
    }

    /** Unit vector in the direction of [v], or [fallback] when [v] is ~zero. */
    public fun normalizedOr(
        v: Vec3,
        fallback: Vec3,
    ): Vec3 {
        val len = v.length()
        return if (len > 1e-9f) v / len else fallback
    }
}

package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * A ray with a unit-length [direction]; the constructor normalizes the input.
 * Distances along the ray are therefore in metres.
 */
public class Ray(
    public val origin: Vec3,
    direction: Vec3,
) {
    public val direction: Vec3 = direction.normalized()

    init {
        require(origin.isFinite()) { "Ray.origin must be finite, got $origin" }
        require(direction.isFinite()) { "Ray.direction must be finite, got $direction" }
    }

    public fun pointAt(distance: Float): Vec3 = origin + direction * distance

    override fun equals(other: Any?): Boolean = other is Ray && origin == other.origin && direction == other.direction

    override fun hashCode(): Int = 31 * origin.hashCode() + direction.hashCode()

    override fun toString(): String = "Ray(origin=$origin, direction=$direction)"
}

/**
 * Nearest ray hit. [bodyId] is set when a dynamic body was hit, [staticIndex]
 * when a static collider was hit; both are null for standalone [Raycasts]
 * queries. [normal] faces against the ray (dot(normal, direction) <= 0).
 */
public data class RayHit(
    public val distance: Float,
    public val point: Vec3,
    public val normal: Vec3,
    public val bodyId: Int? = null,
    public val staticIndex: Int? = null,
)

/**
 * Ray queries against sphere, AABB and plane. A ray whose origin is inside a
 * sphere/AABB reports a hit at distance 0 with normal = -direction (documented
 * convention, so gameplay code never has to special-case "inside"). Planes are
 * double-sided; the returned normal is flipped to face the incoming ray.
 */
public object Raycasts {
    private const val EPS: Float = 1e-9f

    public fun raySphere(
        ray: Ray,
        sphere: Sphere,
        maxDistance: Float,
    ): RayHit? {
        requireMaxDistance(maxDistance)
        val oc = ray.origin - sphere.center
        val b = oc.dot(ray.direction)
        val c = oc.lengthSquared() - sphere.radius * sphere.radius
        if (c <= 0f) return insideHit(ray)
        val discriminant = b * b - c
        if (discriminant < 0f) return null
        val t = -b - sqrt(discriminant)
        if (t < 0f || t > maxDistance) return null
        val point = ray.pointAt(t)
        return RayHit(t, point, (point - sphere.center) / sphere.radius)
    }

    public fun rayAabb(
        ray: Ray,
        box: Aabb,
        maxDistance: Float,
    ): RayHit? {
        requireMaxDistance(maxDistance)
        if (box.contains(ray.origin)) return insideHit(ray)
        var tMin = 0f
        var tMax = maxDistance
        var hitAxis = -1
        var hitSign = 0f
        val o = floatArrayOf(ray.origin.x, ray.origin.y, ray.origin.z)
        val d = floatArrayOf(ray.direction.x, ray.direction.y, ray.direction.z)
        val lo = floatArrayOf(box.min.x, box.min.y, box.min.z)
        val hi = floatArrayOf(box.max.x, box.max.y, box.max.z)
        for (axis in 0..2) {
            if (abs(d[axis]) < EPS) {
                if (o[axis] < lo[axis] || o[axis] > hi[axis]) return null
            } else {
                val inv = 1f / d[axis]
                var t1 = (lo[axis] - o[axis]) * inv
                var t2 = (hi[axis] - o[axis]) * inv
                var sign = -1f
                if (t1 > t2) {
                    val tmp = t1
                    t1 = t2
                    t2 = tmp
                    sign = 1f
                }
                if (t1 > tMin) {
                    tMin = t1
                    hitAxis = axis
                    hitSign = sign
                }
                if (t2 < tMax) tMax = t2
                if (tMin > tMax) return null
            }
        }
        if (hitAxis < 0 || tMin > maxDistance) return null
        val normal =
            when (hitAxis) {
                0 -> Vec3(hitSign, 0f, 0f)
                1 -> Vec3(0f, hitSign, 0f)
                else -> Vec3(0f, 0f, hitSign)
            }
        return RayHit(tMin, ray.pointAt(tMin), normal)
    }

    public fun rayPlane(
        ray: Ray,
        plane: Plane,
        maxDistance: Float,
    ): RayHit? {
        requireMaxDistance(maxDistance)
        val denom = plane.normal.dot(ray.direction)
        if (abs(denom) < EPS) return null
        val t = (plane.distance - plane.normal.dot(ray.origin)) / denom
        if (t < 0f || t > maxDistance) return null
        val normal = if (denom < 0f) plane.normal else -plane.normal
        return RayHit(t, ray.pointAt(t), normal)
    }

    private fun insideHit(ray: Ray): RayHit = RayHit(0f, ray.origin, -ray.direction)

    private fun requireMaxDistance(maxDistance: Float) {
        require(maxDistance.isFinite() && maxDistance > 0f) {
            "maxDistance must be positive and finite, got $maxDistance"
        }
    }
}

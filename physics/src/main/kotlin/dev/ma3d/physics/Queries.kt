package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Scene queries: raycasts (nearest / all), overlap tests and swept-shape
 * time-of-impact queries against a set of colliders.
 *
 * Colliders are plain data ([QueryCollider]) so any system can build a query
 * scene from its own storage: static geometry, dynamic bodies, triggers.
 * Layer filtering uses bitmasks: a collider is visible when
 * (collider.layerMask and queryMask) != 0. Results are deterministic:
 * sorted by (distance, collider id), ties never depend on insertion order
 * beyond the id the caller assigned.
 */

public enum class QueryShapeKind { SPHERE, AABB, CAPSULE, PLANE }

public data class QueryCollider(
    public val id: Int,
    public val kind: QueryShapeKind,
    public val sphere: Sphere? = null,
    public val aabb: Aabb? = null,
    public val capsule: Capsule? = null,
    public val plane: Plane? = null,
    public val layerMask: Int = 1,
    /** Owning body id when this collider belongs to a dynamic body, else -1. */
    public val bodyId: Int = -1,
) {
    init {
        require(id >= 0) { "collider id must >= 0, got $id" }
        when (kind) {
            QueryShapeKind.SPHERE -> require(sphere != null) { "SPHERE collider needs sphere" }
            QueryShapeKind.AABB -> require(aabb != null) { "AABB collider needs aabb" }
            QueryShapeKind.CAPSULE -> require(capsule != null) { "CAPSULE collider needs capsule" }
            QueryShapeKind.PLANE -> require(plane != null) { "PLANE collider needs plane" }
        }
    }

    /** World AABB of the shape (planes get a huge thin box; treat with care). */
    public fun worldAabb(): Aabb =
        when (kind) {
            QueryShapeKind.SPHERE -> {
                val s = sphere!!
                Aabb.fromCenterHalfExtents(s.center, Vec3(s.radius, s.radius, s.radius))
            }
            QueryShapeKind.AABB -> aabb!!
            QueryShapeKind.CAPSULE -> {
                val c = capsule!!
                val min = c.start.componentMin(c.end) - Vec3(c.radius, c.radius, c.radius)
                val max = c.start.componentMax(c.end) + Vec3(c.radius, c.radius, c.radius)
                Aabb(min, max)
            }
            QueryShapeKind.PLANE -> {
                val p = plane!!
                val centre = p.normal * p.distance
                val extent = 10000f
                Aabb(
                    centre - Vec3(extent, extent, extent),
                    centre + Vec3(extent, extent, extent),
                )
            }
        }

    public companion object {
        public fun ofSphere(
            id: Int,
            sphere: Sphere,
            layerMask: Int = 1,
            bodyId: Int = -1,
        ): QueryCollider = QueryCollider(id, QueryShapeKind.SPHERE, sphere = sphere, layerMask = layerMask, bodyId = bodyId)

        public fun ofAabb(
            id: Int,
            aabb: Aabb,
            layerMask: Int = 1,
            bodyId: Int = -1,
        ): QueryCollider = QueryCollider(id, QueryShapeKind.AABB, aabb = aabb, layerMask = layerMask, bodyId = bodyId)

        public fun ofCapsule(
            id: Int,
            capsule: Capsule,
            layerMask: Int = 1,
            bodyId: Int = -1,
        ): QueryCollider = QueryCollider(id, QueryShapeKind.CAPSULE, capsule = capsule, layerMask = layerMask, bodyId = bodyId)

        public fun ofPlane(
            id: Int,
            plane: Plane,
            layerMask: Int = 1,
            bodyId: Int = -1,
        ): QueryCollider = QueryCollider(id, QueryShapeKind.PLANE, plane = plane, layerMask = layerMask, bodyId = bodyId)
    }
}

/** One query result. [fraction] is distance / maxDistance for sweeps. */
public data class QueryHit(
    public val colliderId: Int,
    public val bodyId: Int,
    public val distance: Float,
    public val point: Vec3,
    public val normal: Vec3,
    public val fraction: Float = 0f,
)

/** Layer-mask helpers. Layers are bits 0..30; layer 31 is reserved as "all". */
public object Layers {
    public const val ALL: Int = -1
    public const val NONE: Int = 0
    public const val DEFAULT: Int = 1

    public fun layer(index: Int): Int {
        require(index in 0..30) { "layer index must be in 0..30, got $index" }
        return 1 shl index
    }

    public fun maskOf(vararg indices: Int): Int {
        var mask = 0
        for (index in indices) mask = mask or layer(index)
        return mask
    }

    public fun matches(
        colliderMask: Int,
        queryMask: Int,
    ): Boolean = (colliderMask and queryMask) != 0

    /** True when two bodies should collide under symmetric layer rules. */
    public fun shouldCollide(
        maskA: Int,
        collidesWithA: Int,
        maskB: Int,
        collidesWithB: Int,
    ): Boolean = matches(maskA, collidesWithB) && matches(maskB, collidesWithA)
}

public class QueryScene(
    colliders: List<QueryCollider> = emptyList(),
) {
    private val colliderList: MutableList<QueryCollider> = colliders.toMutableList()

    init {
        val seen = HashSet<Int>()
        for (collider in colliders) {
            require(seen.add(collider.id)) { "duplicate collider id ${collider.id}" }
        }
    }

    public val size: Int get() = colliderList.size

    public fun add(collider: QueryCollider): QueryCollider {
        require(colliderList.none { it.id == collider.id }) {
            "duplicate collider id ${collider.id}"
        }
        colliderList.add(collider)
        return collider
    }

    public fun remove(id: Int): Boolean = colliderList.removeAll { it.id == id }

    public fun clear() {
        colliderList.clear()
    }

    public fun colliders(): List<QueryCollider> = colliderList.toList()

    private fun visible(
        collider: QueryCollider,
        mask: Int,
        ignoreBodyId: Int,
    ): Boolean =
        Layers.matches(collider.layerMask, mask) &&
            (ignoreBodyId < 0 || collider.bodyId != ignoreBodyId)

    /** Nearest ray hit, or null. */
    public fun raycast(
        ray: Ray,
        maxDistance: Float = 1000f,
        mask: Int = Layers.ALL,
        ignoreBodyId: Int = -1,
    ): QueryHit? = raycastAll(ray, maxDistance, mask, ignoreBodyId).firstOrNull()

    /** Every ray hit within [maxDistance], sorted by (distance, collider id). */
    public fun raycastAll(
        ray: Ray,
        maxDistance: Float = 1000f,
        mask: Int = Layers.ALL,
        ignoreBodyId: Int = -1,
    ): List<QueryHit> {
        require(maxDistance.isFinite() && maxDistance > 0f) {
            "maxDistance must be positive and finite, got $maxDistance"
        }
        val hits = mutableListOf<QueryHit>()
        for (collider in colliderList) {
            if (!visible(collider, mask, ignoreBodyId)) continue
            val hit = rayVsCollider(ray, collider, maxDistance) ?: continue
            hits.add(
                QueryHit(
                    colliderId = collider.id,
                    bodyId = collider.bodyId,
                    distance = hit.distance,
                    point = hit.point,
                    normal = hit.normal,
                    fraction = hit.distance / maxDistance,
                ),
            )
        }
        return hits.sortedWith(compareBy<QueryHit> { it.distance }.thenBy { it.colliderId })
    }

    /** Colliders overlapping a sphere, ascending by collider id. */
    public fun overlapSphere(
        sphere: Sphere,
        mask: Int = Layers.ALL,
        ignoreBodyId: Int = -1,
    ): List<QueryCollider> =
        colliderList
            .filter { visible(it, mask, ignoreBodyId) && overlapsSphere(it, sphere) }
            .sortedBy { it.id }

    /** Colliders overlapping an AABB, ascending by collider id. */
    public fun overlapAabb(
        aabb: Aabb,
        mask: Int = Layers.ALL,
        ignoreBodyId: Int = -1,
    ): List<QueryCollider> =
        colliderList
            .filter { visible(it, mask, ignoreBodyId) && overlapsAabb(it, aabb) }
            .sortedBy { it.id }

    /** Colliders overlapping a capsule, ascending by collider id. */
    public fun overlapCapsule(
        capsule: Capsule,
        mask: Int = Layers.ALL,
        ignoreBodyId: Int = -1,
    ): List<QueryCollider> =
        colliderList
            .filter { visible(it, mask, ignoreBodyId) && overlapsCapsule(it, capsule) }
            .sortedBy { it.id }

    /** Colliders containing [point], ascending by collider id. */
    public fun overlapPoint(
        point: Vec3,
        mask: Int = Layers.ALL,
        ignoreBodyId: Int = -1,
    ): List<QueryCollider> {
        require(point.isFinite()) { "point must be finite, got $point" }
        return colliderList
            .filter { visible(it, mask, ignoreBodyId) && containsPoint(it, point) }
            .sortedBy { it.id }
    }

    /**
     * Sweeps a sphere from [start] along [displacement] and returns the
     * earliest time of impact in [0, 1] of the displacement, or null.
     * Starting overlapped reports fraction 0. Conservative advancement is
     * used for capsule colliders; sphere/AABB/plane are analytic.
     */
    public fun sweepSphere(
        start: Vec3,
        radius: Float,
        displacement: Vec3,
        mask: Int = Layers.ALL,
        ignoreBodyId: Int = -1,
    ): QueryHit? {
        require(start.isFinite() && displacement.isFinite()) {
            "start/displacement must be finite"
        }
        require(radius.isFinite() && radius > 0f) { "radius must be > 0, got $radius" }
        val length = displacement.length()
        if (length < 1e-9f) return null
        val ray = Ray(start, displacement)
        var best: QueryHit? = null
        for (collider in colliderList) {
            if (!visible(collider, mask, ignoreBodyId)) continue
            val hit =
                Sweeps.sphereVsCollider(start, radius, displacement, collider)
                    ?: continue
            val candidate =
                QueryHit(
                    colliderId = collider.id,
                    bodyId = collider.bodyId,
                    distance = hit.distance,
                    point = hit.point,
                    normal = hit.normal,
                    fraction = hit.distance / length,
                )
            if (best == null ||
                candidate.distance < best.distance ||
                (candidate.distance == best.distance && candidate.colliderId < best.colliderId)
            ) {
                best = candidate
            }
        }
        // Reference ray to keep the direction convention obvious for readers.
        check(ray.direction.length() > 0f)
        return best
    }

    /** Line-of-sight test: true when nothing blocks the segment a-b. */
    public fun hasLineOfSight(
        from: Vec3,
        to: Vec3,
        mask: Int = Layers.ALL,
        ignoreBodyId: Int = -1,
    ): Boolean {
        val delta = to - from
        val distance = delta.length()
        if (distance < 1e-9f) return true
        val hit = raycast(Ray(from, delta), distance, mask, ignoreBodyId)
        return hit == null || hit.distance >= distance - 1e-6f
    }

    private fun rayVsCollider(
        ray: Ray,
        collider: QueryCollider,
        maxDistance: Float,
    ): RayHit? =
        when (collider.kind) {
            QueryShapeKind.SPHERE -> Raycasts.raySphere(ray, collider.sphere!!, maxDistance)
            QueryShapeKind.AABB -> Raycasts.rayAabb(ray, collider.aabb!!, maxDistance)
            QueryShapeKind.PLANE -> Raycasts.rayPlane(ray, collider.plane!!, maxDistance)
            QueryShapeKind.CAPSULE -> Sweeps.rayCapsule(ray, collider.capsule!!, maxDistance)
        }

    private fun overlapsSphere(
        collider: QueryCollider,
        sphere: Sphere,
    ): Boolean =
        when (collider.kind) {
            QueryShapeKind.SPHERE -> Collisions.intersects(sphere, collider.sphere!!)
            QueryShapeKind.AABB -> Collisions.intersects(sphere, collider.aabb!!)
            QueryShapeKind.CAPSULE -> Collisions.collide(sphere, collider.capsule!!) != null
            QueryShapeKind.PLANE -> Collisions.intersects(sphere, collider.plane!!)
        }

    private fun overlapsAabb(
        collider: QueryCollider,
        aabb: Aabb,
    ): Boolean =
        when (collider.kind) {
            QueryShapeKind.SPHERE -> Collisions.collide(aabb, collider.sphere!!) != null
            QueryShapeKind.AABB -> Collisions.intersects(aabb, collider.aabb!!)
            QueryShapeKind.CAPSULE -> Collisions.collide(aabb, collider.capsule!!) != null
            QueryShapeKind.PLANE -> Collisions.intersects(aabb, collider.plane!!)
        }

    private fun overlapsCapsule(
        collider: QueryCollider,
        capsule: Capsule,
    ): Boolean =
        when (collider.kind) {
            QueryShapeKind.SPHERE -> Collisions.intersects(capsule, collider.sphere!!)
            QueryShapeKind.AABB -> Collisions.intersects(capsule, collider.aabb!!)
            QueryShapeKind.CAPSULE -> Collisions.intersects(capsule, collider.capsule!!)
            QueryShapeKind.PLANE -> Collisions.intersects(capsule, collider.plane!!)
        }

    private fun containsPoint(
        collider: QueryCollider,
        point: Vec3,
    ): Boolean =
        when (collider.kind) {
            QueryShapeKind.SPHERE ->
                point.distanceTo(collider.sphere!!.center) <= collider.sphere.radius
            QueryShapeKind.AABB -> collider.aabb!!.contains(point)
            QueryShapeKind.CAPSULE -> {
                val c = collider.capsule!!
                point.distanceTo(c.closestPointOnAxis(point)) <= c.radius
            }
            QueryShapeKind.PLANE -> collider.plane!!.signedDistance(point) <= 0f
        }
}

/** Analytic sweep / ray helpers not covered by [Raycasts]. */
public object Sweeps {
    private const val EPS: Float = 1e-9f

    /**
     * Ray vs capsule: intersect the infinite cylinder around the axis, clamp
     * to the segment, and test the two end spheres; take the nearest valid.
     */
    public fun rayCapsule(
        ray: Ray,
        capsule: Capsule,
        maxDistance: Float,
    ): RayHit? {
        require(maxDistance.isFinite() && maxDistance > 0f) {
            "maxDistance must be positive and finite, got $maxDistance"
        }
        // Inside test first, matching Raycasts conventions.
        val axisPoint = capsule.closestPointOnAxis(ray.origin)
        if (ray.origin.distanceTo(axisPoint) <= capsule.radius) {
            return RayHit(0f, ray.origin, -ray.direction)
        }
        var best: RayHit? = null

        fun consider(hit: RayHit?) {
            if (hit != null && (best == null || hit.distance < best!!.distance)) {
                best = hit
            }
        }
        consider(Raycasts.raySphere(ray, Sphere(capsule.start, capsule.radius), maxDistance))
        consider(Raycasts.raySphere(ray, Sphere(capsule.end, capsule.radius), maxDistance))

        val axis = capsule.end - capsule.start
        val axisLength = axis.length()
        if (axisLength > EPS) {
            val axisDir = axis / axisLength
            // Project ray and origin offset perpendicular to the axis; solve
            // the 2D circle intersection in that plane.
            val dPerp = ray.direction - axisDir * ray.direction.dot(axisDir)
            val oc = ray.origin - capsule.start
            val oPerp = oc - axisDir * oc.dot(axisDir)
            val a = dPerp.lengthSquared()
            if (a > EPS) {
                val b = 2f * oPerp.dot(dPerp)
                val c = oPerp.lengthSquared() - capsule.radius * capsule.radius
                val discriminant = b * b - 4f * a * c
                if (discriminant >= 0f) {
                    val t = (-b - sqrt(discriminant)) / (2f * a)
                    if (t in 0f..maxDistance) {
                        val point = ray.pointAt(t)
                        val along = (point - capsule.start).dot(axisDir)
                        if (along in 0f..axisLength) {
                            val onAxis = capsule.start + axisDir * along
                            val normal = (point - onAxis) / capsule.radius
                            consider(RayHit(t, point, normal))
                        }
                    }
                }
            }
        }
        return best
    }

    /** Swept sphere vs one collider; distance measured along the displacement. */
    public fun sphereVsCollider(
        start: Vec3,
        radius: Float,
        displacement: Vec3,
        collider: QueryCollider,
    ): RayHit? {
        val length = displacement.length()
        if (length < EPS) return null
        val ray = Ray(start, displacement)
        return when (collider.kind) {
            QueryShapeKind.SPHERE -> {
                val s = collider.sphere!!
                Raycasts
                    .raySphere(ray, Sphere(s.center, s.radius + radius), length)
                    ?.let { hit ->
                        // Contact point on the target surface, not the grown one.
                        val point =
                            if (hit.distance == 0f) {
                                hit.point
                            } else {
                                hit.point - hit.normal * radius
                            }
                        hit.copy(point = point)
                    }
            }
            QueryShapeKind.AABB -> {
                val grown = collider.aabb!!.expanded(radius)
                Raycasts.rayAabb(ray, grown, length)?.let { hit ->
                    val point =
                        if (hit.distance == 0f) {
                            hit.point
                        } else {
                            collider.aabb.closestPoint(ray.pointAt(hit.distance))
                        }
                    hit.copy(point = point)
                }
            }
            QueryShapeKind.PLANE -> {
                val p = collider.plane!!
                val offsetPlane = Plane(p.normal, p.distance + radius)
                Raycasts.rayPlane(ray, offsetPlane, length)?.let { hit ->
                    hit.copy(point = p.closestPoint(ray.pointAt(hit.distance)))
                }
            }
            QueryShapeKind.CAPSULE -> {
                val c = collider.capsule!!
                rayCapsule(ray, Capsule(c.start, c.end, c.radius + radius), length)
                    ?.let { hit ->
                        val point =
                            if (hit.distance == 0f) {
                                hit.point
                            } else {
                                hit.point - hit.normal * radius
                            }
                        hit.copy(point = point)
                    }
            }
        }
    }

    /**
     * Time of impact of two moving spheres (centres [aStart]/[bStart],
     * displacements [aDisplacement]/[bDisplacement] over the same interval).
     * Returns the fraction in [0, 1] of first contact, or null. Already
     * overlapping spheres report 0.
     */
    public fun sphereSphereToi(
        aStart: Vec3,
        aRadius: Float,
        aDisplacement: Vec3,
        bStart: Vec3,
        bRadius: Float,
        bDisplacement: Vec3,
    ): Float? {
        require(aRadius > 0f && bRadius > 0f) { "radii must be > 0" }
        val relativeStart = aStart - bStart
        val relativeDisplacement = aDisplacement - bDisplacement
        val radiusSum = aRadius + bRadius
        val c = relativeStart.lengthSquared() - radiusSum * radiusSum
        if (c <= 0f) return 0f
        val a = relativeDisplacement.lengthSquared()
        if (a < EPS) return null
        val b = 2f * relativeStart.dot(relativeDisplacement)
        if (b >= 0f) return null
        val discriminant = b * b - 4f * a * c
        if (discriminant < 0f) return null
        val t = (-b - sqrt(discriminant)) / (2f * a)
        return if (t in 0f..1f) t else null
    }

    /** Closest approach fraction of two moving points over the interval. */
    public fun closestApproachFraction(
        aStart: Vec3,
        aDisplacement: Vec3,
        bStart: Vec3,
        bDisplacement: Vec3,
    ): Float {
        val relativeStart = aStart - bStart
        val relativeDisplacement = aDisplacement - bDisplacement
        val denom = relativeDisplacement.lengthSquared()
        if (denom < EPS) return 0f
        return (-relativeStart.dot(relativeDisplacement) / denom).coerceIn(0f, 1f)
    }

    /** Minimum distance between two moving points over the interval. */
    public fun closestApproachDistance(
        aStart: Vec3,
        aDisplacement: Vec3,
        bStart: Vec3,
        bDisplacement: Vec3,
    ): Float {
        val t = closestApproachFraction(aStart, aDisplacement, bStart, bDisplacement)
        val a = aStart + aDisplacement * t
        val b = bStart + bDisplacement * t
        return a.distanceTo(b)
    }

    /** True when a swept sphere would hit anything in [scene] (boolean form). */
    public fun sphereCastBlocked(
        scene: QueryScene,
        start: Vec3,
        radius: Float,
        displacement: Vec3,
        mask: Int = Layers.ALL,
    ): Boolean = scene.sweepSphere(start, radius, displacement, mask) != null

    /** Absolute sine of the angle between two directions; 0 when parallel. */
    public fun directionSine(
        a: Vec3,
        b: Vec3,
    ): Float {
        val la = a.length()
        val lb = b.length()
        if (la < EPS || lb < EPS) return 0f
        return abs(a.cross(b).length() / (la * lb))
    }
}

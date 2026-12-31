package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs

/**
 * Penetration queries between shape pairs. Every function returns null when the
 * shapes are separated or exactly touching, otherwise a [Collision] whose
 * normal points from the second shape toward the first (move the first shape
 * along it by depth to separate). Reversed pairs are provided for convenience
 * and simply flip the normal.
 */
public object Collisions {
    public fun collide(
        a: Sphere,
        b: Sphere,
    ): Collision? {
        val delta = a.center - b.center
        val dist = delta.length()
        val depth = a.radius + b.radius - dist
        if (depth <= 0f) return null
        val normal = Geom.normalizedOr(delta, Vec3.UP)
        return Collision(normal, depth, b.center + normal * b.radius)
    }

    public fun collide(
        a: Sphere,
        b: Aabb,
    ): Collision? {
        val closest = b.closestPoint(a.center)
        val delta = a.center - closest
        val distSq = delta.lengthSquared()
        if (distSq > 0f) {
            val dist = kotlin.math.sqrt(distSq)
            val depth = a.radius - dist
            if (depth <= 0f) return null
            return Collision(delta / dist, depth, closest)
        }
        // Centre inside the box: exit along the axis of least travel.
        return minAxisExit(a.center, a.center, b, a.radius)
    }

    public fun collide(
        a: Aabb,
        b: Sphere,
    ): Collision? = collide(b, a)?.flipped()

    public fun collide(
        a: Sphere,
        b: Plane,
    ): Collision? {
        val dist = b.signedDistance(a.center)
        val depth = a.radius - dist
        if (depth <= 0f) return null
        return Collision(b.normal, depth, a.center - b.normal * dist)
    }

    public fun collide(
        a: Aabb,
        b: Aabb,
    ): Collision? {
        val overlapX = minOf(a.max.x, b.max.x) - maxOf(a.min.x, b.min.x)
        val overlapY = minOf(a.max.y, b.max.y) - maxOf(a.min.y, b.min.y)
        val overlapZ = minOf(a.max.z, b.max.z) - maxOf(a.min.z, b.min.z)
        if (overlapX <= 0f || overlapY <= 0f || overlapZ <= 0f) return null
        val centerDelta = a.center() - b.center()
        val contact =
            Vec3(
                a.center().x.coerceIn(b.min.x, b.max.x),
                a.center().y.coerceIn(b.min.y, b.max.y),
                a.center().z.coerceIn(b.min.z, b.max.z),
            )
        return when {
            overlapX <= overlapY && overlapX <= overlapZ ->
                Collision(
                    Vec3(if (centerDelta.x >= 0f) 1f else -1f, 0f, 0f),
                    overlapX,
                    contact,
                )
            overlapY <= overlapZ ->
                Collision(
                    Vec3(0f, if (centerDelta.y >= 0f) 1f else -1f, 0f),
                    overlapY,
                    contact,
                )
            else ->
                Collision(
                    Vec3(0f, 0f, if (centerDelta.z >= 0f) 1f else -1f),
                    overlapZ,
                    contact,
                )
        }
    }

    public fun collide(
        a: Aabb,
        b: Plane,
    ): Collision? {
        val half = a.halfExtents()
        val n = b.normal
        // Support radius of the box along the plane normal.
        val support = half.x * abs(n.x) + half.y * abs(n.y) + half.z * abs(n.z)
        val dist = b.signedDistance(a.center())
        val depth = support - dist
        if (depth <= 0f) return null
        val deepest =
            Vec3(
                if (n.x >= 0f) a.min.x else a.max.x,
                if (n.y >= 0f) a.min.y else a.max.y,
                if (n.z >= 0f) a.min.z else a.max.z,
            )
        return Collision(n, depth, b.closestPoint(deepest))
    }

    public fun collide(
        a: Capsule,
        b: Sphere,
    ): Collision? {
        val axisPoint = a.closestPointOnAxis(b.center)
        val delta = axisPoint - b.center
        val dist = delta.length()
        val depth = a.radius + b.radius - dist
        if (depth <= 0f) return null
        val normal = Geom.normalizedOr(delta, Vec3.UP)
        return Collision(normal, depth, b.center + normal * b.radius)
    }

    public fun collide(
        a: Sphere,
        b: Capsule,
    ): Collision? = collide(b, a)?.flipped()

    public fun collide(
        a: Capsule,
        b: Capsule,
    ): Collision? {
        val (onA, onB) = Geom.segmentSegmentClosest(a.start, a.end, b.start, b.end)
        val delta = onA - onB
        val dist = delta.length()
        val depth = a.radius + b.radius - dist
        if (depth <= 0f) return null
        val normal = Geom.normalizedOr(delta, Vec3.UP)
        return Collision(normal, depth, onB + normal * b.radius)
    }

    public fun collide(
        a: Capsule,
        b: Plane,
    ): Collision? {
        val distStart = b.signedDistance(a.start)
        val distEnd = b.signedDistance(a.end)
        val minDist = minOf(distStart, distEnd)
        val depth = a.radius - minDist
        if (depth <= 0f) return null
        val deepest = if (distStart <= distEnd) a.start else a.end
        return Collision(b.normal, depth, deepest - b.normal * minDist)
    }

    public fun collide(
        a: Capsule,
        b: Aabb,
    ): Collision? {
        val (onSegment, onBox) = Geom.segmentAabbClosest(a.start, a.end, b)
        val delta = onSegment - onBox
        val dist = delta.length()
        if (dist > 1e-9f) {
            val depth = a.radius - dist
            if (depth <= 0f) return null
            return Collision(delta / dist, depth, onBox)
        }
        // Axis segment touches or enters the box. The minimum axis-aligned exit
        // for the whole segment, plus radius, is a valid separating translation
        // (conservative: a diagonal exit can be shorter in deep corner cases).
        val segMin = a.start.componentMin(a.end)
        val segMax = a.start.componentMax(a.end)
        return minAxisExit(segMin, segMax, b, a.radius)
    }

    public fun collide(
        a: Aabb,
        b: Capsule,
    ): Collision? = collide(b, a)?.flipped()

    /** Boolean convenience wrappers; exactly `collide(...) != null`. */
    public fun intersects(
        a: Sphere,
        b: Sphere,
    ): Boolean = collide(a, b) != null

    public fun intersects(
        a: Sphere,
        b: Aabb,
    ): Boolean = collide(a, b) != null

    public fun intersects(
        a: Sphere,
        b: Plane,
    ): Boolean = collide(a, b) != null

    public fun intersects(
        a: Aabb,
        b: Aabb,
    ): Boolean = collide(a, b) != null

    public fun intersects(
        a: Aabb,
        b: Plane,
    ): Boolean = collide(a, b) != null

    public fun intersects(
        a: Capsule,
        b: Sphere,
    ): Boolean = collide(a, b) != null

    public fun intersects(
        a: Capsule,
        b: Capsule,
    ): Boolean = collide(a, b) != null

    public fun intersects(
        a: Capsule,
        b: Plane,
    ): Boolean = collide(a, b) != null

    public fun intersects(
        a: Capsule,
        b: Aabb,
    ): Boolean = collide(a, b) != null

    /**
     * Least axis-aligned translation that moves the segment/box spanned by
     * [innerMin]-[innerMax] (grown by [radius]) out of [box]. Used when a shape
     * centre/axis is inside the box and the closest-point normal degenerates.
     */
    private fun minAxisExit(
        innerMin: Vec3,
        innerMax: Vec3,
        box: Aabb,
        radius: Float,
    ): Collision {
        // Candidate exits: (depth, normal). Order is fixed; ties keep the first,
        // which keeps the choice deterministic.
        var bestDepth = (box.max.x - innerMin.x) + radius
        var bestNormal = Vec3.UNIT_X

        fun consider(
            depth: Float,
            normal: Vec3,
        ) {
            if (depth < bestDepth) {
                bestDepth = depth
                bestNormal = normal
            }
        }
        consider((innerMax.x - box.min.x) + radius, -Vec3.UNIT_X)
        consider((box.max.y - innerMin.y) + radius, Vec3.UNIT_Y)
        consider((innerMax.y - box.min.y) + radius, -Vec3.UNIT_Y)
        consider((box.max.z - innerMin.z) + radius, Vec3.UNIT_Z)
        consider((innerMax.z - box.min.z) + radius, -Vec3.UNIT_Z)
        val contact =
            Vec3(
                innerMin.x.coerceIn(box.min.x, box.max.x),
                innerMin.y.coerceIn(box.min.y, box.max.y),
                innerMin.z.coerceIn(box.min.z, box.max.z),
            )
        return Collision(bestNormal, bestDepth, contact)
    }
}

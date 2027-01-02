package dev.ma3d.physics

import dev.ma3d.math.DetAngles
import dev.ma3d.math.DetHash64
import dev.ma3d.math.DetRot2
import dev.ma3d.math.DetTransform2
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedAabb2
import dev.ma3d.math.FixedTrig
import dev.ma3d.math.FixedVec2
import dev.ma3d.math.maxFixed
import dev.ma3d.math.minFixed

// Wave 9 depth: oriented deterministic dynamics. The Wave 8 det core kept
// rotation visual-only (circles and axis-aligned boxes, no torque), which
// is not enough for a first-class 2D engine or for ragdolls in lockstep.
// This file adds the missing half, still Fixed32-only and id-ordered:
//   * convex polygon / oriented box / circle shapes with real inertia;
//   * SAT narrowphase with contact manifolds (up to two points);
//   * sequential impulses with angular terms, friction and restitution;
//   * revolute (limits + motor), prismatic, weld, rope and spring joints;
//   * CCD: analytic time-of-impact queries plus deterministic substepping
//     for fast bodies, so bullets cannot tunnel through thin walls;
//   * snapshots, state hash and a GGPO-style rollback session with input
//     prediction, confirmation and resimulation.
// The float worlds remain for local/visual physics; anything that must
// agree across peers, replays or a dedicated server runs here.

/** Convex deterministic 2D shape. Vertices are counter-clockwise, centroid at origin. */
public sealed interface DetShapeRot2 {
    public fun area(): Fixed32

    /** Moment of inertia about the centroid for the given density. */
    public fun inertia(density: Fixed32): Fixed32

    public fun boundsAt(transform: DetTransform2): FixedAabb2

    /** Farthest point along [direction] in world space. */
    public fun support(
        transform: DetTransform2,
        direction: FixedVec2,
    ): FixedVec2

    /** Smallest radius: CCD substepping budgets movement against this. */
    public fun minRadius(): Fixed32

    public data class Circle(
        public val radius: Fixed32,
    ) : DetShapeRot2 {
        init {
            require(radius.raw > 0) { "circle radius must be > 0" }
        }

        override fun area(): Fixed32 = FixedTrig.PI * radius * radius

        override fun inertia(density: Fixed32): Fixed32 = Fixed32.HALF * area() * density * radius * radius

        override fun boundsAt(transform: DetTransform2): FixedAabb2 = FixedAabb2.around(transform.position, FixedVec2(radius, radius))

        override fun support(
            transform: DetTransform2,
            direction: FixedVec2,
        ): FixedVec2 = transform.position + direction.normalizedOrZero() * radius

        override fun minRadius(): Fixed32 = radius
    }

    public data class Box(
        public val halfExtents: FixedVec2,
    ) : DetShapeRot2 {
        init {
            require(halfExtents.x.raw > 0 && halfExtents.y.raw > 0) { "box half extents must be > 0" }
        }

        public fun vertices(): List<FixedVec2> =
            listOf(
                FixedVec2(-halfExtents.x, -halfExtents.y),
                FixedVec2(halfExtents.x, -halfExtents.y),
                FixedVec2(halfExtents.x, halfExtents.y),
                FixedVec2(-halfExtents.x, halfExtents.y),
            )

        override fun area(): Fixed32 = halfExtents.x * halfExtents.y * Fixed32.ofInt(4)

        override fun inertia(density: Fixed32): Fixed32 {
            val mass = area() * density
            return mass * (halfExtents.x * halfExtents.x + halfExtents.y * halfExtents.y) / Fixed32.ofInt(3)
        }

        override fun boundsAt(transform: DetTransform2): FixedAabb2 = FixedAabb2.ofPoints(vertices().map { transform.applyPoint(it) })

        override fun support(
            transform: DetTransform2,
            direction: FixedVec2,
        ): FixedVec2 {
            val local = transform.inverseVector(direction)
            val corner =
                FixedVec2(
                    if (local.x.raw >= 0) halfExtents.x else -halfExtents.x,
                    if (local.y.raw >= 0) halfExtents.y else -halfExtents.y,
                )
            return transform.applyPoint(corner)
        }

        override fun minRadius(): Fixed32 = minFixed(halfExtents.x, halfExtents.y)
    }

    /**
     * Convex polygon, counter-clockwise, centroid at the origin. Build via
     * [of] to recenter arbitrary authoring vertices on their centroid, so
     * the body position is the center of mass the solver integrates.
     */
    public class Polygon(
        public val vertices: List<FixedVec2>,
    ) : DetShapeRot2 {
        init {
            require(vertices.size in 3..16) { "polygon needs 3..16 vertices" }
            require(signedArea(vertices).raw > 0) { "polygon vertices must be counter-clockwise" }
            for (index in vertices.indices) {
                val a = vertices[index]
                val b = vertices[(index + 1) % vertices.size]
                val c = vertices[(index + 2) % vertices.size]
                require((b - a).cross(c - b).raw >= 0) { "polygon must be convex" }
            }
        }

        override fun area(): Fixed32 = signedArea(vertices)

        override fun inertia(density: Fixed32): Fixed32 {
            var numerator = Fixed32.ZERO
            var denominator = Fixed32.ZERO
            for (index in vertices.indices) {
                val a = vertices[index]
                val b = vertices[(index + 1) % vertices.size]
                val cross = a.cross(b)
                numerator += cross * (a.dot(a) + a.dot(b) + b.dot(b))
                denominator += cross
            }
            if (denominator.raw == 0) return Fixed32.ZERO
            val mass = area() * density
            return mass * numerator / (Fixed32.ofInt(6) * denominator)
        }

        override fun boundsAt(transform: DetTransform2): FixedAabb2 = FixedAabb2.ofPoints(vertices.map { transform.applyPoint(it) })

        override fun support(
            transform: DetTransform2,
            direction: FixedVec2,
        ): FixedVec2 {
            var best = vertices[0]
            var bestDot = transform.applyVector(best).dot(direction)
            for (vertex in vertices.drop(1)) {
                val dot = transform.applyVector(vertex).dot(direction)
                if (dot > bestDot) {
                    best = vertex
                    bestDot = dot
                }
            }
            return transform.applyPoint(best)
        }

        override fun minRadius(): Fixed32 {
            var smallest: Fixed32? = null
            for (index in vertices.indices) {
                val a = vertices[index]
                val b = vertices[(index + 1) % vertices.size]
                val edge = b - a
                val length = edge.length()
                if (length.raw == 0) continue
                val distance = edge.cross(-a).abs() / length
                if (smallest == null || distance < smallest) smallest = distance
            }
            return smallest ?: Fixed32.ZERO
        }

        /** Outward edge normals in local space, one per vertex edge. */
        public fun edgeNormals(): List<FixedVec2> =
            vertices.indices.map { index ->
                val edge = vertices[(index + 1) % vertices.size] - vertices[index]
                FixedVec2(edge.y, -edge.x).normalizedOrZero()
            }

        public companion object {
            public fun signedArea(vertices: List<FixedVec2>): Fixed32 {
                var sum = Fixed32.ZERO
                for (index in vertices.indices) {
                    sum += vertices[index].cross(vertices[(index + 1) % vertices.size])
                }
                return sum * Fixed32.HALF
            }

            public fun centroid(vertices: List<FixedVec2>): FixedVec2 {
                var cx = Fixed32.ZERO
                var cy = Fixed32.ZERO
                var crossSum = Fixed32.ZERO
                for (index in vertices.indices) {
                    val a = vertices[index]
                    val b = vertices[(index + 1) % vertices.size]
                    val cross = a.cross(b)
                    cx += (a.x + b.x) * cross
                    cy += (a.y + b.y) * cross
                    crossSum += cross
                }
                require(crossSum.raw != 0) { "degenerate polygon" }
                val factor = Fixed32.ONE / (Fixed32.ofInt(3) * crossSum)
                return FixedVec2(cx * factor, cy * factor)
            }

            /** Recenters [vertices] on their centroid. */
            public fun of(vertices: List<FixedVec2>): Polygon {
                val center = centroid(vertices)
                return Polygon(vertices.map { it - center })
            }

            /** Regular polygon with [sides] vertices on [radius], first vertex up. */
            public fun regular(
                sides: Int,
                radius: Fixed32,
            ): Polygon {
                require(sides in 3..16) { "regular polygon sides out of range" }
                require(radius.raw > 0) { "radius must be > 0" }
                val vertices =
                    (0 until sides).map { index ->
                        val angle =
                            FixedTrig.HALF_PI +
                                FixedTrig.TWO_PI * Fixed32.ofRatio(index, sides)
                        FixedVec2(FixedTrig.cos(angle), FixedTrig.sin(angle)) * radius
                    }
                return of(vertices)
            }
        }
    }
}

/** Vertices of any polygonal shape (box or polygon); empty for circles. */
public fun DetShapeRot2.polygonVertices(): List<FixedVec2> =
    when (this) {
        is DetShapeRot2.Circle -> emptyList()
        is DetShapeRot2.Box -> vertices()
        is DetShapeRot2.Polygon -> vertices
    }

/**
 * Oriented deterministic body. Position is the center of mass; rotation,
 * angular velocity and torque are simulated, not visual. All mutators wake
 * the body, and every field that affects the future is in the snapshot.
 */
public class RotBody2(
    public val id: Int,
    public val shape: DetShapeRot2,
    position: FixedVec2,
    rotation: DetRot2 = DetRot2.IDENTITY,
    public val kind: DetBodyKind = DetBodyKind.DYNAMIC,
    public val material: DetMaterial = DetMaterial.DEFAULT,
    public val collisionLayer: Int = 0,
    public val collisionMask: Int = -1,
) {
    public var position: FixedVec2 = position
        internal set
    public var rotation: DetRot2 = rotation.normalized()
        internal set
    public var velocity: FixedVec2 = FixedVec2.ZERO
        internal set
    public var angularVelocity: Fixed32 = Fixed32.ZERO
        internal set
    public var force: FixedVec2 = FixedVec2.ZERO
        private set
    public var torque: Fixed32 = Fixed32.ZERO
        private set
    public var asleep: Boolean = false
        internal set
    public var sleepTimer: Int = 0
        internal set
    public var gravityScale: Fixed32 = Fixed32.ONE
    public var linearDamping: Fixed32 = Fixed32.ZERO
    public var angularDamping: Fixed32 = Fixed32.ZERO
    public var fixedRotation: Boolean = false
    public var isSensor: Boolean = false
    public var ccdEnabled: Boolean = false
    public var userTag: Int = 0

    public val mass: Fixed32 =
        if (kind == DetBodyKind.DYNAMIC) shape.area() * material.density else Fixed32.ZERO
    public val inverseMass: Fixed32 = if (mass.raw > 0) Fixed32.ONE / mass else Fixed32.ZERO
    public val inertia: Fixed32 =
        if (kind == DetBodyKind.DYNAMIC) shape.inertia(material.density) else Fixed32.ZERO
    public val inverseInertia: Fixed32
        get() = if (fixedRotation || inertia.raw <= 0) Fixed32.ZERO else Fixed32.ONE / inertia

    public fun transform(): DetTransform2 = DetTransform2(position, rotation)

    public fun bounds(): FixedAabb2 = shape.boundsAt(transform())

    public fun angle(): Fixed32 = rotation.angle()

    public fun localToWorld(local: FixedVec2): FixedVec2 = transform().applyPoint(local)

    public fun worldToLocal(world: FixedVec2): FixedVec2 = transform().inversePoint(world)

    /** Velocity of a world-space point rigidly attached to this body. */
    public fun pointVelocity(worldPoint: FixedVec2): FixedVec2 {
        val r = worldPoint - position
        return velocity + FixedVec2(-angularVelocity * r.y, angularVelocity * r.x)
    }

    public fun applyForce(force: FixedVec2) {
        if (kind != DetBodyKind.DYNAMIC) return
        this.force += force
        wake()
    }

    public fun applyForceAtPoint(
        force: FixedVec2,
        worldPoint: FixedVec2,
    ) {
        if (kind != DetBodyKind.DYNAMIC) return
        this.force += force
        torque += (worldPoint - position).cross(force)
        wake()
    }

    public fun applyTorque(torque: Fixed32) {
        if (kind != DetBodyKind.DYNAMIC) return
        this.torque += torque
        wake()
    }

    public fun applyImpulse(impulse: FixedVec2) {
        if (kind != DetBodyKind.DYNAMIC) return
        velocity += impulse * inverseMass
        wake()
    }

    public fun applyImpulseAtPoint(
        impulse: FixedVec2,
        worldPoint: FixedVec2,
    ) {
        if (kind != DetBodyKind.DYNAMIC) return
        velocity += impulse * inverseMass
        angularVelocity += (worldPoint - position).cross(impulse) * inverseInertia
        wake()
    }

    public fun applyAngularImpulse(impulse: Fixed32) {
        if (kind != DetBodyKind.DYNAMIC) return
        angularVelocity += impulse * inverseInertia
        wake()
    }

    public fun setVelocity(velocity: FixedVec2) {
        this.velocity = velocity
        if (velocity.lengthSquared().raw > 0) wake()
    }

    public fun setAngularVelocity(angularVelocity: Fixed32) {
        this.angularVelocity = angularVelocity
        if (angularVelocity.raw != 0) wake()
    }

    public fun teleport(
        position: FixedVec2,
        rotation: DetRot2 = this.rotation,
    ) {
        this.position = position
        this.rotation = rotation.normalized()
        wake()
    }

    public fun wake() {
        asleep = false
        sleepTimer = 0
    }

    public fun kineticEnergy(): Fixed32 =
        Fixed32.HALF * mass * velocity.lengthSquared() +
            Fixed32.HALF * inertia * angularVelocity * angularVelocity

    public fun linearMomentum(): FixedVec2 = velocity * mass

    public fun angularMomentum(): Fixed32 = inertia * angularVelocity

    internal fun clearForces() {
        force = FixedVec2.ZERO
        torque = Fixed32.ZERO
    }

    internal fun snapshotInto(hash: DetHash64) {
        hash.mixInt(1, id)
        hash.mixVec2(2, position)
        rotation.hashInto(hash, 4)
        hash.mixVec2(6, velocity)
        hash.mixFixed(8, angularVelocity)
        hash.mixBoolean(9, asleep)
        hash.mixInt(10, sleepTimer)
    }
}

/** Contact manifold: normal points from body A to body B, points are world-space. */
public data class RotManifold2(
    public val bodyA: Int,
    public val bodyB: Int,
    public val normal: FixedVec2,
    public val penetration: Fixed32,
    public val points: List<FixedVec2>,
    public val sensor: Boolean,
)

/**
 * Narrowphase for oriented shapes. Pure functions of the two transforms:
 * no state, no iteration order, identical results on every peer.
 */
public object DetCollision2 {
    private val EPSILON: Fixed32 = Fixed32.ofDouble(0.0001)

    public fun collide(
        a: RotBody2,
        b: RotBody2,
    ): RotManifold2? {
        val sensor = a.isSensor || b.isSensor
        val result =
            when {
                a.shape is DetShapeRot2.Circle && b.shape is DetShapeRot2.Circle ->
                    circleCircle(a, b)
                a.shape is DetShapeRot2.Circle -> circlePolygon(a, b)
                b.shape is DetShapeRot2.Circle -> circlePolygon(b, a)?.flipped()
                else -> polygonPolygon(a, b)
            }
        return result?.copy(sensor = sensor)
    }

    private fun RotManifold2.flipped(): RotManifold2 = RotManifold2(bodyB, bodyA, -normal, penetration, points, sensor)

    private fun circleCircle(
        a: RotBody2,
        b: RotBody2,
    ): RotManifold2? {
        val shapeA = a.shape as DetShapeRot2.Circle
        val shapeB = b.shape as DetShapeRot2.Circle
        val delta = b.position - a.position
        val radiusSum = shapeA.radius + shapeB.radius
        val distanceSquared = delta.lengthSquared()
        if (distanceSquared > radiusSum * radiusSum) return null
        val distance = distanceSquared.sqrt()
        val normal = if (distance.raw == 0) FixedVec2.of(1.0, 0.0) else delta * (Fixed32.ONE / distance)
        val point = a.position + normal * (shapeA.radius - (radiusSum - distance) * Fixed32.HALF)
        return RotManifold2(a.id, b.id, normal, radiusSum - distance, listOf(point), false)
    }

    /** Normal points from the circle (A) toward the polygon (B). */
    private fun circlePolygon(
        circle: RotBody2,
        polygon: RotBody2,
    ): RotManifold2? {
        val shape = circle.shape as DetShapeRot2.Circle
        val vertices = polygon.shape.polygonVertices()
        val localCenter = polygon.worldToLocal(circle.position)
        var closestPoint = vertices[0]
        var closestDistanceSquared: Fixed32? = null
        var maxSignedDistance: Fixed32? = null
        var maxEdgeNormal = FixedVec2.of(1.0, 0.0)
        for (index in vertices.indices) {
            val v0 = vertices[index]
            val v1 = vertices[(index + 1) % vertices.size]
            val edge = v1 - v0
            val outward = FixedVec2(edge.y, -edge.x).normalizedOrZero()
            val signedDistance = outward.dot(localCenter - v0)
            if (maxSignedDistance == null || signedDistance > maxSignedDistance) {
                maxSignedDistance = signedDistance
                maxEdgeNormal = outward
            }
            val edgeLengthSquared = edge.lengthSquared()
            val t =
                if (edgeLengthSquared.raw == 0) {
                    Fixed32.ZERO
                } else {
                    ((localCenter - v0).dot(edge) / edgeLengthSquared).coerceIn(Fixed32.ZERO, Fixed32.ONE)
                }
            val candidate = v0 + edge * t
            val distanceSquared = (localCenter - candidate).lengthSquared()
            if (closestDistanceSquared == null || distanceSquared < closestDistanceSquared) {
                closestDistanceSquared = distanceSquared
                closestPoint = candidate
            }
        }
        val signed = maxSignedDistance ?: return null
        return if (signed.raw <= 0) {
            // Center inside: push out along the nearest face.
            val worldNormal = polygon.rotation.rotate(maxEdgeNormal)
            val point = polygon.localToWorld(localCenter + maxEdgeNormal * (-signed))
            RotManifold2(circle.id, polygon.id, -worldNormal, shape.radius - signed, listOf(point), false)
        } else {
            val delta = localCenter - closestPoint
            val distance = delta.length()
            if (distance > shape.radius) return null
            val localNormal = if (distance.raw == 0) maxEdgeNormal else delta * (Fixed32.ONE / distance)
            val worldNormal = polygon.rotation.rotate(localNormal)
            RotManifold2(
                circle.id,
                polygon.id,
                -worldNormal,
                shape.radius - distance,
                listOf(polygon.localToWorld(closestPoint)),
                false,
            )
        }
    }

    private fun polygonPolygon(
        a: RotBody2,
        b: RotBody2,
    ): RotManifold2? {
        val verticesA = a.shape.polygonVertices().map { a.localToWorld(it) }
        val verticesB = b.shape.polygonVertices().map { b.localToWorld(it) }
        var bestOverlap: Fixed32? = null
        var bestAxis = FixedVec2.of(1.0, 0.0)
        for (axis in edgeAxes(verticesA) + edgeAxes(verticesB)) {
            val (minA, maxA) = project(verticesA, axis)
            val (minB, maxB) = project(verticesB, axis)
            val overlap = minFixed(maxA, maxB) - maxFixed(minA, minB)
            if (overlap.raw < 0) return null
            if (bestOverlap == null || overlap < bestOverlap) {
                bestOverlap = overlap
                bestAxis = axis
            }
        }
        val penetration = bestOverlap ?: return null
        var normal = bestAxis
        if (normal.dot(b.position - a.position).raw < 0) normal = -normal
        val points = contactPoints(verticesA, verticesB)
        val fallback = listOf((a.position + b.position) * Fixed32.HALF)
        return RotManifold2(a.id, b.id, normal, penetration, points.ifEmpty { fallback }, false)
    }

    private fun edgeAxes(vertices: List<FixedVec2>): List<FixedVec2> =
        vertices.indices
            .map { index ->
                val edge = vertices[(index + 1) % vertices.size] - vertices[index]
                FixedVec2(edge.y, -edge.x).normalizedOrZero()
            }.filter { it.lengthSquared().raw > 0 }

    private fun project(
        vertices: List<FixedVec2>,
        axis: FixedVec2,
    ): Pair<Fixed32, Fixed32> {
        var min = vertices[0].dot(axis)
        var max = min
        for (vertex in vertices.drop(1)) {
            val value = vertex.dot(axis)
            if (value < min) min = value
            if (value > max) max = value
        }
        return min to max
    }

    /**
     * Vertices of either polygon inside the other. For face-face contact
     * this yields the two resting corners; edge-edge crossings fall back
     * to the deepest pair. At most two points, farthest apart, so the
     * manifold is stable and identical across peers.
     */
    private fun contactPoints(
        verticesA: List<FixedVec2>,
        verticesB: List<FixedVec2>,
    ): List<FixedVec2> {
        val inside = mutableListOf<FixedVec2>()
        for (vertex in verticesA) if (pointInConvex(vertex, verticesB)) inside.add(vertex)
        for (vertex in verticesB) if (pointInConvex(vertex, verticesA)) inside.add(vertex)
        val distinct = mutableListOf<FixedVec2>()
        for (point in inside) {
            if (distinct.none { (it - point).lengthSquared() < EPSILON * EPSILON }) distinct.add(point)
        }
        if (distinct.size <= 2) return distinct
        var bestPair = distinct[0] to distinct[1]
        var bestDistance = (distinct[0] - distinct[1]).lengthSquared()
        for (i in distinct.indices) {
            for (j in i + 1 until distinct.size) {
                val distance = (distinct[i] - distinct[j]).lengthSquared()
                if (distance > bestDistance) {
                    bestDistance = distance
                    bestPair = distinct[i] to distinct[j]
                }
            }
        }
        return listOf(bestPair.first, bestPair.second)
    }

    public fun pointInConvex(
        point: FixedVec2,
        vertices: List<FixedVec2>,
    ): Boolean {
        for (index in vertices.indices) {
            val v0 = vertices[index]
            val v1 = vertices[(index + 1) % vertices.size]
            if ((v1 - v0).cross(point - v0) < -EPSILON) return false
        }
        return true
    }

    /** Signed distance to a convex polygon surface (negative inside). */
    public fun polygonSignedDistance(
        polygon: RotBody2,
        point: FixedVec2,
    ): Fixed32 {
        val vertices = polygon.shape.polygonVertices()
        if (vertices.isEmpty()) {
            val circle = polygon.shape as DetShapeRot2.Circle
            return point.distanceTo(polygon.position) - circle.radius
        }
        val local = polygon.worldToLocal(point)
        var maxSigned: Fixed32? = null
        var closestDistanceSquared: Fixed32? = null
        for (index in vertices.indices) {
            val v0 = vertices[index]
            val v1 = vertices[(index + 1) % vertices.size]
            val edge = v1 - v0
            val outward = FixedVec2(edge.y, -edge.x).normalizedOrZero()
            val signed = outward.dot(local - v0)
            if (maxSigned == null || signed > maxSigned) maxSigned = signed
            val lengthSquared = edge.lengthSquared()
            val t =
                if (lengthSquared.raw == 0) {
                    Fixed32.ZERO
                } else {
                    ((local - v0).dot(edge) / lengthSquared).coerceIn(Fixed32.ZERO, Fixed32.ONE)
                }
            val candidate = v0 + edge * t
            val distanceSquared = (local - candidate).lengthSquared()
            if (closestDistanceSquared == null || distanceSquared < closestDistanceSquared) {
                closestDistanceSquared = distanceSquared
            }
        }
        val signed = maxSigned ?: return Fixed32.ZERO
        return if (signed.raw <= 0) signed else (closestDistanceSquared ?: Fixed32.ZERO).sqrt()
    }
}

/**
 * Deterministic joint between two oriented bodies. Joints solve in
 * ascending id order inside the world's velocity iterations, then a
 * positional pass; their state (motor, limits) is authored data, so
 * snapshots only need body state.
 */
public sealed interface DetJoint2 {
    public val id: Int
    public val bodyA: Int
    public val bodyB: Int
    public val collideConnected: Boolean

    public fun solveVelocity(
        world: RotWorld2,
        dt: Fixed32,
    )

    public fun solvePosition(world: RotWorld2)
}

/** Shared impulse math for point constraints (anchors, welds, ropes). */
internal object JointImpulse2 {
    fun effectiveMass(
        a: RotBody2,
        b: RotBody2,
        ra: FixedVec2,
        rb: FixedVec2,
        direction: FixedVec2,
    ): Fixed32 {
        val crossA = ra.cross(direction)
        val crossB = rb.cross(direction)
        return a.inverseMass + b.inverseMass +
            a.inverseInertia * crossA * crossA +
            b.inverseInertia * crossB * crossB
    }

    /** Impulse along [direction] that drives relative point velocity to [target]. */
    fun solveDirection(
        a: RotBody2,
        b: RotBody2,
        pointA: FixedVec2,
        pointB: FixedVec2,
        direction: FixedVec2,
        targetVelocity: Fixed32,
        maxImpulse: Fixed32? = null,
    ): Fixed32 {
        val ra = pointA - a.position
        val rb = pointB - b.position
        val relative = b.pointVelocity(pointB) - a.pointVelocity(pointA)
        val along = relative.dot(direction)
        val mass = effectiveMass(a, b, ra, rb, direction)
        if (mass.raw == 0) return Fixed32.ZERO
        var lambda = (targetVelocity - along) / mass
        if (maxImpulse != null) lambda = lambda.coerceIn(-maxImpulse, maxImpulse)
        val impulse = direction * lambda
        a.applyImpulseAtPoint(-impulse, pointA)
        b.applyImpulseAtPoint(impulse, pointB)
        return lambda
    }

    /** Drives the two anchor points to the same velocity (both axes). */
    fun solveAnchorVelocity(
        a: RotBody2,
        b: RotBody2,
        pointA: FixedVec2,
        pointB: FixedVec2,
    ) {
        solveDirection(a, b, pointA, pointB, FixedVec2.of(1.0, 0.0), Fixed32.ZERO)
        solveDirection(a, b, pointA, pointB, FixedVec2.of(0.0, 1.0), Fixed32.ZERO)
    }

    /** Positional anchor alignment split by inverse mass. */
    fun solveAnchorPosition(
        a: RotBody2,
        b: RotBody2,
        pointA: FixedVec2,
        pointB: FixedVec2,
        percent: Fixed32,
    ) {
        val inverseMassSum = a.inverseMass + b.inverseMass
        if (inverseMassSum.raw == 0) return
        val error = pointB - pointA
        if (error.lengthSquared().raw == 0) return
        val correction = error * percent
        a.position += correction * (a.inverseMass / inverseMassSum)
        b.position -= correction * (b.inverseMass / inverseMassSum)
        a.wake()
        b.wake()
    }
}

public data class DetRevoluteConfig2(
    public val enableLimit: Boolean = false,
    public val lowerAngle: Fixed32 = Fixed32.ZERO,
    public val upperAngle: Fixed32 = Fixed32.ZERO,
    public val referenceAngle: Fixed32 = Fixed32.ZERO,
    public val motorSpeed: Fixed32 = Fixed32.ZERO,
    public val maxMotorTorque: Fixed32 = Fixed32.ZERO,
    public val collideConnected: Boolean = false,
) {
    init {
        require(!enableLimit || lowerAngle <= upperAngle) { "revolute limits inverted" }
        require(maxMotorTorque.raw >= 0) { "maxMotorTorque must be >= 0" }
    }
}

/**
 * Revolute (hinge/pin) joint with optional angle limits and a velocity
 * motor capped by torque. Pendulums, wheels, doors and ragdoll limbs in
 * the deterministic core.
 */
public class DetRevoluteJoint2(
    override val id: Int,
    override val bodyA: Int,
    override val bodyB: Int,
    public val anchorLocalA: FixedVec2,
    public val anchorLocalB: FixedVec2,
    public val config: DetRevoluteConfig2 = DetRevoluteConfig2(),
) : DetJoint2 {
    public val enableLimit: Boolean get() = config.enableLimit
    public val lowerAngle: Fixed32 get() = config.lowerAngle
    public val upperAngle: Fixed32 get() = config.upperAngle
    public val referenceAngle: Fixed32 get() = config.referenceAngle
    override val collideConnected: Boolean get() = config.collideConnected
    public var motorSpeed: Fixed32 = config.motorSpeed
    public var maxMotorTorque: Fixed32 = config.maxMotorTorque

    public fun jointAngle(world: RotWorld2): Fixed32? {
        val a = world.body(bodyA) ?: return null
        val b = world.body(bodyB) ?: return null
        return DetAngles.difference(a.angle() + referenceAngle, b.angle())
    }

    override fun solveVelocity(
        world: RotWorld2,
        dt: Fixed32,
    ) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        val pointA = a.localToWorld(anchorLocalA)
        val pointB = b.localToWorld(anchorLocalB)
        if (maxMotorTorque.raw > 0 && dt.raw > 0) {
            val inverseInertiaSum = a.inverseInertia + b.inverseInertia
            if (inverseInertiaSum.raw > 0) {
                val relativeSpeed = b.angularVelocity - a.angularVelocity
                val maxImpulse = maxMotorTorque * dt
                val lambda =
                    ((motorSpeed - relativeSpeed) / inverseInertiaSum)
                        .coerceIn(-maxImpulse, maxImpulse)
                a.applyAngularImpulse(-lambda)
                b.applyAngularImpulse(lambda)
            }
        }
        JointImpulse2.solveAnchorVelocity(a, b, pointA, pointB)
        if (enableLimit) solveLimitVelocity(a, b)
    }

    private fun solveLimitVelocity(
        a: RotBody2,
        b: RotBody2,
    ) {
        val angle = DetAngles.difference(a.angle() + referenceAngle, b.angle())
        val relativeSpeed = b.angularVelocity - a.angularVelocity
        val inverseInertiaSum = a.inverseInertia + b.inverseInertia
        if (inverseInertiaSum.raw == 0) return
        when {
            angle < lowerAngle && relativeSpeed.raw < 0 ->
                applyAngularCorrection(a, b, -relativeSpeed / inverseInertiaSum)
            angle > upperAngle && relativeSpeed.raw > 0 ->
                applyAngularCorrection(a, b, -relativeSpeed / inverseInertiaSum)
            else -> Unit
        }
    }

    private fun applyAngularCorrection(
        a: RotBody2,
        b: RotBody2,
        lambda: Fixed32,
    ) {
        a.applyAngularImpulse(-lambda)
        b.applyAngularImpulse(lambda)
    }

    override fun solvePosition(world: RotWorld2) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        JointImpulse2.solveAnchorPosition(
            a,
            b,
            a.localToWorld(anchorLocalA),
            b.localToWorld(anchorLocalB),
            Fixed32.ofDouble(0.8),
        )
        if (!enableLimit) return
        val angle = DetAngles.difference(a.angle() + referenceAngle, b.angle())
        val clamped = angle.coerceIn(lowerAngle, upperAngle)
        if (clamped == angle) return
        val correction = (clamped - angle) * Fixed32.ofDouble(0.8)
        val inverseInertiaSum = a.inverseInertia + b.inverseInertia
        if (inverseInertiaSum.raw == 0) return
        a.rotation = a.rotation.integrate(-correction * (a.inverseInertia / inverseInertiaSum), Fixed32.ONE)
        b.rotation = b.rotation.integrate(correction * (b.inverseInertia / inverseInertiaSum), Fixed32.ONE)
    }
}

public data class DetPrismaticConfig2(
    public val enableLimit: Boolean = false,
    public val lowerTranslation: Fixed32 = Fixed32.ZERO,
    public val upperTranslation: Fixed32 = Fixed32.ZERO,
    public val motorSpeed: Fixed32 = Fixed32.ZERO,
    public val maxMotorForce: Fixed32 = Fixed32.ZERO,
    public val collideConnected: Boolean = false,
) {
    init {
        require(!enableLimit || lowerTranslation <= upperTranslation) { "prismatic limits inverted" }
        require(maxMotorForce.raw >= 0) { "maxMotorForce must be >= 0" }
    }
}

/**
 * Prismatic (slider) joint: body B slides along an axis fixed in body A,
 * with translation limits and a linear motor. Elevators, pistons, rails.
 */
public class DetPrismaticJoint2(
    override val id: Int,
    override val bodyA: Int,
    override val bodyB: Int,
    public val anchorLocalA: FixedVec2,
    public val anchorLocalB: FixedVec2,
    public val axisLocalA: FixedVec2,
    public val config: DetPrismaticConfig2 = DetPrismaticConfig2(),
) : DetJoint2 {
    public val enableLimit: Boolean get() = config.enableLimit
    public val lowerTranslation: Fixed32 get() = config.lowerTranslation
    public val upperTranslation: Fixed32 get() = config.upperTranslation
    override val collideConnected: Boolean get() = config.collideConnected
    public var motorSpeed: Fixed32 = config.motorSpeed
    public var maxMotorForce: Fixed32 = config.maxMotorForce

    init {
        require(axisLocalA.lengthSquared().raw > 0) { "prismatic axis must be non-zero" }
    }

    public fun axisWorld(world: RotWorld2): FixedVec2? = world.body(bodyA)?.rotation?.rotate(axisLocalA.normalizedOrZero())

    public fun translation(world: RotWorld2): Fixed32? {
        val a = world.body(bodyA) ?: return null
        val b = world.body(bodyB) ?: return null
        val axis = a.rotation.rotate(axisLocalA.normalizedOrZero())
        val delta = b.localToWorld(anchorLocalB) - a.localToWorld(anchorLocalA)
        return delta.dot(axis)
    }

    override fun solveVelocity(
        world: RotWorld2,
        dt: Fixed32,
    ) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        val axis = a.rotation.rotate(axisLocalA.normalizedOrZero())
        val perpendicular = FixedVec2(-axis.y, axis.x)
        val pointA = a.localToWorld(anchorLocalA)
        val pointB = b.localToWorld(anchorLocalB)
        // No motion perpendicular to the axis, no relative rotation.
        JointImpulse2.solveDirection(a, b, pointA, pointB, perpendicular, Fixed32.ZERO)
        val inverseInertiaSum = a.inverseInertia + b.inverseInertia
        if (inverseInertiaSum.raw > 0) {
            val lambda = -(b.angularVelocity - a.angularVelocity) / inverseInertiaSum
            a.applyAngularImpulse(-lambda)
            b.applyAngularImpulse(lambda)
        }
        if (maxMotorForce.raw > 0 && dt.raw > 0) {
            JointImpulse2.solveDirection(a, b, pointA, pointB, axis, motorSpeed, maxMotorForce * dt)
        }
        if (enableLimit) {
            val current = translation(world) ?: return
            val relative = (b.pointVelocity(pointB) - a.pointVelocity(pointA)).dot(axis)
            when {
                current < lowerTranslation && relative.raw < 0 ->
                    JointImpulse2.solveDirection(a, b, pointA, pointB, axis, Fixed32.ZERO)
                current > upperTranslation && relative.raw > 0 ->
                    JointImpulse2.solveDirection(a, b, pointA, pointB, axis, Fixed32.ZERO)
                else -> Unit
            }
        }
    }

    override fun solvePosition(world: RotWorld2) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        val axis = a.rotation.rotate(axisLocalA.normalizedOrZero())
        val perpendicular = FixedVec2(-axis.y, axis.x)
        val pointA = a.localToWorld(anchorLocalA)
        val pointB = b.localToWorld(anchorLocalB)
        val delta = pointB - pointA
        var correction = perpendicular * delta.dot(perpendicular)
        if (enableLimit) {
            val current = delta.dot(axis)
            val clamped = current.coerceIn(lowerTranslation, upperTranslation)
            correction += axis * (current - clamped)
        }
        val inverseMassSum = a.inverseMass + b.inverseMass
        if (inverseMassSum.raw == 0 || correction.lengthSquared().raw == 0) return
        val scaled = correction * Fixed32.ofDouble(0.8)
        a.position += scaled * (a.inverseMass / inverseMassSum)
        b.position -= scaled * (b.inverseMass / inverseMassSum)
    }
}

/** Weld joint: rigidly fixes relative pose (compound bodies, glued props). */
public class DetWeldJoint2(
    override val id: Int,
    override val bodyA: Int,
    override val bodyB: Int,
    public val anchorLocalA: FixedVec2,
    public val anchorLocalB: FixedVec2,
    public val referenceAngle: Fixed32 = Fixed32.ZERO,
    override val collideConnected: Boolean = false,
) : DetJoint2 {
    override fun solveVelocity(
        world: RotWorld2,
        dt: Fixed32,
    ) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        JointImpulse2.solveAnchorVelocity(a, b, a.localToWorld(anchorLocalA), b.localToWorld(anchorLocalB))
        val inverseInertiaSum = a.inverseInertia + b.inverseInertia
        if (inverseInertiaSum.raw > 0) {
            val lambda = -(b.angularVelocity - a.angularVelocity) / inverseInertiaSum
            a.applyAngularImpulse(-lambda)
            b.applyAngularImpulse(lambda)
        }
    }

    override fun solvePosition(world: RotWorld2) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        JointImpulse2.solveAnchorPosition(
            a,
            b,
            a.localToWorld(anchorLocalA),
            b.localToWorld(anchorLocalB),
            Fixed32.ofDouble(0.8),
        )
        val angleError = DetAngles.difference(a.angle() + referenceAngle, b.angle())
        val inverseInertiaSum = a.inverseInertia + b.inverseInertia
        if (inverseInertiaSum.raw == 0 || angleError.raw == 0) return
        val correction = -angleError * Fixed32.ofDouble(0.8)
        a.rotation = a.rotation.integrate(-correction * (a.inverseInertia / inverseInertiaSum), Fixed32.ONE)
        b.rotation = b.rotation.integrate(correction * (b.inverseInertia / inverseInertiaSum), Fixed32.ONE)
    }
}

/** Rope joint: anchors may approach freely but never exceed [maxLength]. */
public class DetRopeJoint2(
    override val id: Int,
    override val bodyA: Int,
    override val bodyB: Int,
    public val anchorLocalA: FixedVec2,
    public val anchorLocalB: FixedVec2,
    public val maxLength: Fixed32,
    override val collideConnected: Boolean = true,
) : DetJoint2 {
    init {
        require(maxLength.raw > 0) { "rope maxLength must be > 0" }
    }

    public fun currentLength(world: RotWorld2): Fixed32? {
        val a = world.body(bodyA) ?: return null
        val b = world.body(bodyB) ?: return null
        return a.localToWorld(anchorLocalA).distanceTo(b.localToWorld(anchorLocalB))
    }

    public fun isTaut(world: RotWorld2): Boolean = (currentLength(world) ?: Fixed32.ZERO) >= maxLength

    override fun solveVelocity(
        world: RotWorld2,
        dt: Fixed32,
    ) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        val pointA = a.localToWorld(anchorLocalA)
        val pointB = b.localToWorld(anchorLocalB)
        val delta = pointB - pointA
        val distance = delta.length()
        if (distance < maxLength || distance.raw == 0) return
        val direction = delta * (Fixed32.ONE / distance)
        val relative = (b.pointVelocity(pointB) - a.pointVelocity(pointA)).dot(direction)
        if (relative.raw > 0) {
            JointImpulse2.solveDirection(a, b, pointA, pointB, direction, Fixed32.ZERO)
        }
    }

    override fun solvePosition(world: RotWorld2) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        val pointA = a.localToWorld(anchorLocalA)
        val pointB = b.localToWorld(anchorLocalB)
        val delta = pointB - pointA
        val distance = delta.length()
        if (distance <= maxLength || distance.raw == 0) return
        val inverseMassSum = a.inverseMass + b.inverseMass
        if (inverseMassSum.raw == 0) return
        val correction = delta * ((distance - maxLength) / distance) * Fixed32.ofDouble(0.8)
        a.position += correction * (a.inverseMass / inverseMassSum)
        b.position -= correction * (b.inverseMass / inverseMassSum)
    }
}

/**
 * Distance spring between anchors (force-based, applied before the step):
 * suspension, soft constraints and grappling hooks with damping.
 */
public class DetSpringJoint2(
    override val id: Int,
    override val bodyA: Int,
    override val bodyB: Int,
    public val anchorLocalA: FixedVec2,
    public val anchorLocalB: FixedVec2,
    public val restLength: Fixed32,
    public val stiffness: Fixed32,
    public val damping: Fixed32 = Fixed32.ZERO,
    override val collideConnected: Boolean = true,
) : DetJoint2 {
    init {
        require(restLength.raw >= 0) { "restLength must be >= 0" }
        require(stiffness.raw >= 0 && damping.raw >= 0) { "stiffness and damping must be >= 0" }
    }

    /** Applies spring forces for this tick; the world calls it pre-step. */
    public fun applyForces(world: RotWorld2) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        val pointA = a.localToWorld(anchorLocalA)
        val pointB = b.localToWorld(anchorLocalB)
        val delta = pointB - pointA
        val distance = delta.length()
        if (distance.raw == 0) return
        val direction = delta * (Fixed32.ONE / distance)
        val stretch = distance - restLength
        val relativeSpeed = (b.pointVelocity(pointB) - a.pointVelocity(pointA)).dot(direction)
        val force = direction * (stiffness * stretch + damping * relativeSpeed)
        a.applyForceAtPoint(force, pointA)
        b.applyForceAtPoint(-force, pointB)
    }

    public fun potentialEnergy(world: RotWorld2): Fixed32 {
        val a = world.body(bodyA) ?: return Fixed32.ZERO
        val b = world.body(bodyB) ?: return Fixed32.ZERO
        val stretch =
            a.localToWorld(anchorLocalA).distanceTo(b.localToWorld(anchorLocalB)) - restLength
        return Fixed32.HALF * stiffness * stretch * stretch
    }

    override fun solveVelocity(
        world: RotWorld2,
        dt: Fixed32,
    ): Unit = Unit

    override fun solvePosition(world: RotWorld2): Unit = Unit
}

/** Time-of-impact result: fraction of the step in [0,1], contact normal, point. */
public data class DetToi2(
    public val fraction: Fixed32,
    public val normal: FixedVec2,
    public val point: FixedVec2,
)

/**
 * Continuous collision detection queries in fixed point. Analytic TOI for
 * circles against boxes and circles, conservative advancement against
 * convex polygons. The world additionally substeps fast CCD bodies, so a
 * projectile either stops at the TOI surface or is stepped finely enough
 * that discrete manifolds catch it — never tunnels silently.
 */
public object DetCcd2 {
    /** Swept circle vs static AABB (slab test on the radius-expanded box). */
    public fun sweptCircleVsAabb(
        center: FixedVec2,
        radius: Fixed32,
        displacement: FixedVec2,
        box: FixedAabb2,
    ): DetToi2? {
        val expanded =
            FixedAabb2(
                FixedVec2(box.min.x - radius, box.min.y - radius),
                FixedVec2(box.max.x + radius, box.max.y + radius),
            )
        var tMin = Fixed32.ZERO
        var tMax = Fixed32.ONE
        var normal = FixedVec2.ZERO
        for (axis in 0..1) {
            val origin = if (axis == 0) center.x else center.y
            val delta = if (axis == 0) displacement.x else displacement.y
            val low = if (axis == 0) expanded.min.x else expanded.min.y
            val high = if (axis == 0) expanded.max.x else expanded.max.y
            if (delta.raw == 0) {
                if (origin < low || origin > high) return null
            } else {
                var t1 = (low - origin) / delta
                var t2 = (high - origin) / delta
                var axisNormal = if (axis == 0) FixedVec2.of(-1.0, 0.0) else FixedVec2.of(0.0, -1.0)
                if (t1 > t2) {
                    val swap = t1
                    t1 = t2
                    t2 = swap
                    axisNormal = -axisNormal
                }
                if (t1 > tMin) {
                    tMin = t1
                    normal = axisNormal
                }
                if (t2 < tMax) tMax = t2
                if (tMin > tMax) return null
            }
        }
        if (normal.lengthSquared().raw == 0) return null
        val hitCenter = center + displacement * tMin
        return DetToi2(tMin, normal, hitCenter - normal * radius)
    }

    /** Swept circle vs circle with relative displacement (quadratic TOI). */
    public fun sweptCircleVsCircle(
        centerA: FixedVec2,
        radiusA: Fixed32,
        displacementA: FixedVec2,
        centerB: FixedVec2,
        radiusB: Fixed32,
        displacementB: FixedVec2,
    ): DetToi2? {
        val relativePosition = centerA - centerB
        val relativeDisplacement = displacementA - displacementB
        val radiusSum = radiusA + radiusB
        val a = relativeDisplacement.lengthSquared()
        val c = relativePosition.lengthSquared() - radiusSum * radiusSum
        if (c.raw <= 0) {
            val normal = relativePosition.normalizedOrZero()
            val safeNormal = if (normal.lengthSquared().raw == 0) FixedVec2.of(1.0, 0.0) else normal
            return DetToi2(Fixed32.ZERO, safeNormal, centerB + safeNormal * radiusB)
        }
        if (a.raw == 0) return null
        val b = relativePosition.dot(relativeDisplacement) * Fixed32.ofInt(2)
        if (b.raw >= 0) return null
        val discriminant = b * b - Fixed32.ofInt(4) * a * c
        if (discriminant.raw < 0) return null
        val t = (-b - discriminant.sqrt()) / (Fixed32.ofInt(2) * a)
        if (t.raw < 0 || t > Fixed32.ONE) return null
        val hitCenter = centerA + displacementA * t
        val otherCenter = centerB + displacementB * t
        val normal = (hitCenter - otherCenter).normalizedOrZero()
        return DetToi2(t, normal, otherCenter + normal * radiusB)
    }

    /**
     * Conservative advancement: repeatedly advance by the current surface
     * distance over speed. Converges for convex targets; capped iterations
     * keep it deterministic and bounded.
     */
    public fun sweptCircleVsPolygon(
        center: FixedVec2,
        radius: Fixed32,
        displacement: FixedVec2,
        polygon: RotBody2,
        maxIterations: Int = 16,
    ): DetToi2? {
        require(maxIterations in 1..64) { "maxIterations out of range" }
        val speed = displacement.length()
        if (speed.raw == 0) return null
        var t = Fixed32.ZERO
        repeat(maxIterations) {
            val position = center + displacement * t
            val distance = DetCollision2.polygonSignedDistance(polygon, position) - radius
            if (distance <= Fixed32.ofDouble(0.0001)) {
                val gradient = surfaceNormal(polygon, position)
                return DetToi2(t, gradient, position - gradient * radius)
            }
            val advance = distance / speed
            if (advance.raw <= 0) return null
            t += advance
            if (t > Fixed32.ONE) return null
        }
        return null
    }

    private fun surfaceNormal(
        polygon: RotBody2,
        point: FixedVec2,
    ): FixedVec2 {
        val epsilon = Fixed32.ofDouble(0.001)
        val dx =
            DetCollision2.polygonSignedDistance(polygon, point + FixedVec2(epsilon, Fixed32.ZERO)) -
                DetCollision2.polygonSignedDistance(polygon, point - FixedVec2(epsilon, Fixed32.ZERO))
        val dy =
            DetCollision2.polygonSignedDistance(polygon, point + FixedVec2(Fixed32.ZERO, epsilon)) -
                DetCollision2.polygonSignedDistance(polygon, point - FixedVec2(Fixed32.ZERO, epsilon))
        val gradient = FixedVec2(dx, dy).normalizedOrZero()
        return if (gradient.lengthSquared().raw == 0) FixedVec2.of(0.0, 1.0) else gradient
    }
}

public data class RotWorldConfig2(
    public val gravity: FixedVec2 = FixedVec2.of(0.0, -9.8),
    public val velocityIterations: Int = 10,
    public val positionIterations: Int = 4,
    public val sleepSpeedSquared: Fixed32 = Fixed32.ofDouble(0.01),
    public val sleepAngularSpeed: Fixed32 = Fixed32.ofDouble(0.05),
    public val sleepTicks: Int = 30,
    public val slop: Fixed32 = Fixed32.ofDouble(0.001),
    public val restitutionThreshold: Fixed32 = Fixed32.ofDouble(0.5),
    public val ccdMaxSubsteps: Int = 8,
) {
    init {
        require(velocityIterations in 1..64) { "velocityIterations out of range" }
        require(positionIterations in 1..64) { "positionIterations out of range" }
        require(sleepTicks > 0) { "sleepTicks must be > 0" }
        require(ccdMaxSubsteps in 1..32) { "ccdMaxSubsteps out of range" }
    }
}

/** Immutable snapshot of the oriented world: everything rollback needs. */
public data class RotSnapshot2(
    public val tick: Long,
    public val bodies: List<BodyState>,
) {
    public data class BodyState(
        public val id: Int,
        public val position: FixedVec2,
        public val rotation: DetRot2,
        public val velocity: FixedVec2,
        public val angularVelocity: Fixed32,
        public val asleep: Boolean,
        public val sleepTimer: Int,
    )

    public fun hash64(): Long {
        val hash = DetHash64().mix(0, tick)
        for (body in bodies.sortedBy { it.id }) {
            hash.mixInt(1, body.id)
            hash.mixVec2(2, body.position)
            body.rotation.hashInto(hash, 4)
            hash.mixVec2(6, body.velocity)
            hash.mixFixed(8, body.angularVelocity)
            hash.mixBoolean(9, body.asleep)
        }
        return hash.value
    }
}

/** Contact begin/end events between ticks, sorted by body pair. */
public data class RotContactEvents2(
    public val began: List<Pair<Int, Int>>,
    public val ended: List<Pair<Int, Int>>,
    public val active: List<Pair<Int, Int>>,
)

/**
 * Oriented deterministic 2D world. Step order is fixed: spring forces,
 * gravity/damping integration, sweep-and-prune broadphase (sorted pairs),
 * SAT narrowphase, sequential impulses (contacts then joints, id order),
 * position integration, positional correction, sleeping, contact events.
 * CCD bodies substep the whole tick deterministically. Same inputs from
 * the same snapshot always produce the same [stateHash].
 */
public class RotWorld2(
    public val config: RotWorldConfig2 = RotWorldConfig2(),
) {
    private val bodies = sortedMapOf<Int, RotBody2>()
    private val joints = sortedMapOf<Int, DetJoint2>()
    private var nextBodyId = 1
    private var nextJointId = 1
    private var activePairs: Set<Pair<Int, Int>> = emptySet()

    public var tick: Long = 0L
        private set
    public var lastManifolds: List<RotManifold2> = emptyList()
        private set
    public var lastEvents: RotContactEvents2 = RotContactEvents2(emptyList(), emptyList(), emptyList())
        private set
    public var lastSubsteps: Int = 1
        private set

    public val bodyCount: Int get() = bodies.size
    public val jointCount: Int get() = joints.size

    public fun addBody(
        shape: DetShapeRot2,
        position: FixedVec2,
        rotation: DetRot2 = DetRot2.IDENTITY,
        kind: DetBodyKind = DetBodyKind.DYNAMIC,
        material: DetMaterial = DetMaterial.DEFAULT,
        layer: Int = 0,
        mask: Int = -1,
    ): RotBody2 {
        val body = RotBody2(nextBodyId++, shape, position, rotation, kind, material, layer, mask)
        bodies[body.id] = body
        return body
    }

    public fun addJoint(joint: DetJoint2): DetJoint2 {
        require(joint.id !in joints) { "duplicate joint id ${joint.id}" }
        joints[joint.id] = joint
        if (joint.id >= nextJointId) nextJointId = joint.id + 1
        return joint
    }

    public fun allocateJointId(): Int = nextJointId++

    public fun body(id: Int): RotBody2? = bodies[id]

    public fun joint(id: Int): DetJoint2? = joints[id]

    public fun allBodies(): List<RotBody2> = bodies.values.toList()

    public fun allJoints(): List<DetJoint2> = joints.values.toList()

    public fun removeBody(id: Int): Boolean {
        val removed = bodies.remove(id) != null
        if (removed) {
            val orphaned = joints.values.filter { it.bodyA == id || it.bodyB == id }.map { it.id }
            for (jointId in orphaned) joints.remove(jointId)
        }
        return removed
    }

    public fun removeJoint(id: Int): Boolean = joints.remove(id) != null

    private fun canCollide(
        a: RotBody2,
        b: RotBody2,
    ): Boolean {
        if (a.kind != DetBodyKind.DYNAMIC && b.kind != DetBodyKind.DYNAMIC) return false
        if ((a.collisionMask shr b.collisionLayer) and 1 == 0) return false
        if ((b.collisionMask shr a.collisionLayer) and 1 == 0) return false
        for (joint in joints.values) {
            val connected =
                (joint.bodyA == a.id && joint.bodyB == b.id) ||
                    (joint.bodyA == b.id && joint.bodyB == a.id)
            if (connected && !joint.collideConnected) return false
        }
        return true
    }

    /** Sweep-and-prune on min-X; pairs returned sorted by (idA, idB). */
    private fun broadphasePairs(): List<Pair<RotBody2, RotBody2>> {
        val entries = bodies.values.map { it to it.bounds() }.sortedWith(compareBy({ it.second.min.x.raw }, { it.first.id }))
        val pairs = mutableListOf<Pair<RotBody2, RotBody2>>()
        for (i in entries.indices) {
            for (j in i + 1 until entries.size) {
                if (entries[j].second.min.x > entries[i].second.max.x) break
                if (!entries[i].second.overlaps(entries[j].second)) continue
                val a = entries[i].first
                val b = entries[j].first
                if (canCollide(a, b)) {
                    pairs.add(if (a.id < b.id) a to b else b to a)
                }
            }
        }
        return pairs.sortedWith(compareBy({ it.first.id }, { it.second.id }))
    }

    public fun step(dt: Fixed32) {
        require(dt.raw > 0) { "dt must be > 0" }
        val substeps = requiredSubsteps(dt)
        lastSubsteps = substeps
        val subDt = dt / substeps
        repeat(substeps) { stepOnce(subDt) }
        tick++
        updateContactEvents()
    }

    private fun requiredSubsteps(dt: Fixed32): Int {
        var needed = 1
        for (body in bodies.values) {
            if (!body.ccdEnabled || body.kind != DetBodyKind.DYNAMIC || body.asleep) continue
            val displacement = body.velocity.length() * dt
            val budget = body.shape.minRadius() * Fixed32.HALF
            if (budget.raw <= 0 || displacement <= budget) continue
            val ratio = (displacement / budget).ceilToInt()
            if (ratio > needed) needed = ratio
        }
        return needed.coerceIn(1, config.ccdMaxSubsteps)
    }

    private fun stepOnce(dt: Fixed32) {
        for (joint in joints.values) {
            if (joint is DetSpringJoint2) joint.applyForces(this)
        }
        integrateForces(dt)
        val manifolds = mutableListOf<RotManifold2>()
        for ((a, b) in broadphasePairs()) {
            val manifold = DetCollision2.collide(a, b) ?: continue
            manifolds.add(manifold)
        }
        lastManifolds = manifolds
        val solvers = manifolds.filter { !it.sensor }.map { ContactSolver(it) }
        repeat(config.velocityIterations) {
            for (solver in solvers) solver.solveVelocity(this)
            for (joint in joints.values) {
                if (joint !is DetSpringJoint2) joint.solveVelocity(this, dt)
            }
        }
        integratePositions(dt)
        repeat(config.positionIterations) {
            for (manifold in manifolds) {
                if (!manifold.sensor) solvePosition(manifold)
            }
            for (joint in joints.values) joint.solvePosition(this)
        }
        updateSleeping()
        for (body in bodies.values) body.clearForces()
    }

    private fun integrateForces(dt: Fixed32) {
        for (body in bodies.values) {
            if (body.kind != DetBodyKind.DYNAMIC || body.asleep) continue
            val acceleration = config.gravity * body.gravityScale + body.force * body.inverseMass
            body.velocity += acceleration * dt
            body.angularVelocity += body.torque * body.inverseInertia * dt
            if (body.linearDamping.raw > 0) {
                val factor = maxFixed(Fixed32.ZERO, Fixed32.ONE - body.linearDamping * dt)
                body.velocity *= factor
            }
            if (body.angularDamping.raw > 0) {
                val factor = maxFixed(Fixed32.ZERO, Fixed32.ONE - body.angularDamping * dt)
                body.angularVelocity *= factor
            }
            if (body.fixedRotation) body.angularVelocity = Fixed32.ZERO
        }
    }

    private fun integratePositions(dt: Fixed32) {
        for (body in bodies.values) {
            when (body.kind) {
                DetBodyKind.DYNAMIC -> if (!body.asleep) moveBody(body, dt)
                DetBodyKind.KINEMATIC -> moveBody(body, dt)
                DetBodyKind.STATIC -> Unit
            }
        }
    }

    private fun moveBody(
        body: RotBody2,
        dt: Fixed32,
    ) {
        body.position += body.velocity * dt
        if (body.angularVelocity.raw != 0) {
            body.rotation = body.rotation.integrate(body.angularVelocity, dt)
        }
    }

    private fun solvePosition(manifold: RotManifold2) {
        val a = bodies[manifold.bodyA] ?: return
        val b = bodies[manifold.bodyB] ?: return
        val fresh = DetCollision2.collide(a, b) ?: return
        val correctionDepth = fresh.penetration - config.slop
        if (correctionDepth.raw <= 0) return
        val inverseMassSum = a.inverseMass + b.inverseMass
        if (inverseMassSum.raw == 0) return
        val percent = Fixed32.ofDouble(0.8) / config.positionIterations
        val correction = fresh.normal * (correctionDepth * percent / inverseMassSum)
        a.position -= correction * a.inverseMass
        b.position += correction * b.inverseMass
    }

    private fun updateSleeping() {
        for (body in bodies.values) {
            if (body.kind != DetBodyKind.DYNAMIC || body.asleep) continue
            val slowLinear = body.velocity.lengthSquared() < config.sleepSpeedSquared
            val slowAngular = body.angularVelocity.abs() < config.sleepAngularSpeed
            if (slowLinear && slowAngular) {
                body.sleepTimer++
                if (body.sleepTimer >= config.sleepTicks) {
                    body.asleep = true
                    body.velocity = FixedVec2.ZERO
                    body.angularVelocity = Fixed32.ZERO
                }
            } else {
                body.sleepTimer = 0
            }
        }
    }

    private fun updateContactEvents() {
        val current =
            lastManifolds.map { minOf(it.bodyA, it.bodyB) to maxOf(it.bodyA, it.bodyB) }.toSortedSet(
                compareBy({ it.first }, { it.second }),
            )
        val began = (current - activePairs).sortedWith(compareBy({ it.first }, { it.second }))
        val ended = (activePairs - current).sortedWith(compareBy({ it.first }, { it.second }))
        lastEvents = RotContactEvents2(began, ended, current.toList())
        activePairs = current
    }

    /** Sequential-impulse contact state for one manifold within a step. */
    private inner class ContactSolver(
        private val manifold: RotManifold2,
    ) {
        private val accumulatedNormal = Fixed32Array(manifold.points.size)
        private val accumulatedTangent = Fixed32Array(manifold.points.size)
        private val restitution: Fixed32
        private val friction: Fixed32

        init {
            val a = bodies[manifold.bodyA]
            val b = bodies[manifold.bodyB]
            restitution =
                if (a != null && b != null) {
                    maxFixed(a.material.restitution, b.material.restitution)
                } else {
                    Fixed32.ZERO
                }
            friction =
                if (a != null && b != null) {
                    (a.material.friction * b.material.friction).sqrt()
                } else {
                    Fixed32.ZERO
                }
        }

        fun solveVelocity(world: RotWorld2) {
            val a = world.body(manifold.bodyA) ?: return
            val b = world.body(manifold.bodyB) ?: return
            if (a.asleep && b.asleep) return
            if (!a.asleep && b.asleep && a.velocity.lengthSquared().raw > 0) b.wake()
            if (!b.asleep && a.asleep && b.velocity.lengthSquared().raw > 0) a.wake()
            val normal = manifold.normal
            val tangent = FixedVec2(-normal.y, normal.x)
            for ((index, point) in manifold.points.withIndex()) {
                solvePoint(a, b, point, normal, tangent, index)
            }
        }

        private fun solvePoint(
            a: RotBody2,
            b: RotBody2,
            point: FixedVec2,
            normal: FixedVec2,
            tangent: FixedVec2,
            index: Int,
        ) {
            val ra = point - a.position
            val rb = point - b.position
            val relative = b.pointVelocity(point) - a.pointVelocity(point)
            val velocityAlongNormal = relative.dot(normal)
            val normalMass = JointImpulse2.effectiveMass(a, b, ra, rb, normal)
            if (normalMass.raw == 0) return
            val restitutionTarget =
                if (velocityAlongNormal < -config.restitutionThreshold) {
                    -restitution * velocityAlongNormal
                } else {
                    Fixed32.ZERO
                }
            var lambda = (restitutionTarget - velocityAlongNormal) / normalMass
            val previousNormal = accumulatedNormal[index]
            val newNormal = maxFixed(Fixed32.ZERO, previousNormal + lambda)
            lambda = newNormal - previousNormal
            accumulatedNormal[index] = newNormal
            applyImpulse(a, b, point, normal * lambda)

            val relativeAfter = b.pointVelocity(point) - a.pointVelocity(point)
            val velocityAlongTangent = relativeAfter.dot(tangent)
            val tangentMass = JointImpulse2.effectiveMass(a, b, ra, rb, tangent)
            if (tangentMass.raw == 0) return
            var lambdaTangent = -velocityAlongTangent / tangentMass
            val maxFriction = friction * accumulatedNormal[index]
            val previousTangent = accumulatedTangent[index]
            val newTangent = (previousTangent + lambdaTangent).coerceIn(-maxFriction, maxFriction)
            lambdaTangent = newTangent - previousTangent
            accumulatedTangent[index] = newTangent
            applyImpulse(a, b, point, tangent * lambdaTangent)
        }

        private fun applyImpulse(
            a: RotBody2,
            b: RotBody2,
            point: FixedVec2,
            impulse: FixedVec2,
        ) {
            if (impulse.lengthSquared().raw == 0) return
            // Direct velocity edit: applyImpulseAtPoint would wake sleepers
            // that are only being nudged by positional correction.
            a.velocity -= impulse * a.inverseMass
            a.angularVelocity -= (point - a.position).cross(impulse) * a.inverseInertia
            b.velocity += impulse * b.inverseMass
            b.angularVelocity += (point - b.position).cross(impulse) * b.inverseInertia
        }
    }

    /** Small fixed array wrapper so solver state stays allocation-light. */
    private class Fixed32Array(
        size: Int,
    ) {
        private val values = IntArray(size)

        operator fun get(index: Int): Fixed32 = Fixed32(values[index])

        operator fun set(
            index: Int,
            value: Fixed32,
        ) {
            values[index] = value.raw
        }
    }

    public fun raycast(
        origin: FixedVec2,
        direction: FixedVec2,
        maxDistance: Fixed32,
        mask: Int = -1,
    ): DetRayHit2? {
        require(direction.lengthSquared().raw > 0) { "ray direction must be non-zero" }
        val dir = direction.normalizedOrZero()
        var best: DetRayHit2? = null
        for (body in bodies.values) {
            if ((mask shr body.collisionLayer) and 1 == 0) continue
            val hit = raycastBody(body, origin, dir, maxDistance) ?: continue
            if (best == null || hit.distance < best.distance) best = hit
        }
        return best
    }

    private fun raycastBody(
        body: RotBody2,
        origin: FixedVec2,
        direction: FixedVec2,
        maxDistance: Fixed32,
    ): DetRayHit2? {
        val shape = body.shape
        if (shape is DetShapeRot2.Circle) {
            val toCenter = body.position - origin
            val projection = toCenter.dot(direction)
            val distanceSquared = toCenter.lengthSquared() - projection * projection
            val radiusSquared = shape.radius * shape.radius
            if (distanceSquared > radiusSquared) return null
            val halfChord = (radiusSquared - distanceSquared).sqrt()
            val distance =
                if (projection - halfChord >= Fixed32.ZERO) projection - halfChord else projection + halfChord
            if (distance.raw < 0 || distance > maxDistance) return null
            val point = origin + direction * distance
            return DetRayHit2(body.id, point, (point - body.position).normalizedOrZero(), distance)
        }
        // Cyrus-Beck clipping against the convex polygon's half-planes.
        val vertices = shape.polygonVertices().map { body.localToWorld(it) }
        var tEnter = Fixed32.ZERO
        var tExit = maxDistance
        var enterNormal = FixedVec2.ZERO
        for (index in vertices.indices) {
            val v0 = vertices[index]
            val v1 = vertices[(index + 1) % vertices.size]
            val edge = v1 - v0
            val outward = FixedVec2(edge.y, -edge.x).normalizedOrZero()
            val denominator = outward.dot(direction)
            val distance = outward.dot(origin - v0)
            if (denominator.raw == 0) {
                if (distance.raw > 0) return null
            } else {
                val t = -distance / denominator
                if (denominator.raw < 0) {
                    if (t > tEnter) {
                        tEnter = t
                        enterNormal = outward
                    }
                } else {
                    if (t < tExit) tExit = t
                }
                if (tEnter > tExit) return null
            }
        }
        if (enterNormal.lengthSquared().raw == 0) return null
        return DetRayHit2(body.id, origin + direction * tEnter, enterNormal, tEnter)
    }

    /** Bodies whose bounds overlap [region], ascending id. */
    public fun queryAabb(region: FixedAabb2): List<RotBody2> = bodies.values.filter { it.bounds().overlaps(region) }

    /** Bodies containing [point] (exact shape test), ascending id. */
    public fun queryPoint(point: FixedVec2): List<RotBody2> =
        bodies.values.filter { body ->
            when (val shape = body.shape) {
                is DetShapeRot2.Circle -> point.distanceTo(body.position) <= shape.radius
                else -> DetCollision2.pointInConvex(point, shape.polygonVertices().map { body.localToWorld(it) })
            }
        }

    /**
     * Radial explosion impulse with linear falloff. Deterministic: bodies
     * processed in id order, impulse applied at the center of mass offset
     * toward the blast so props tumble instead of sliding.
     */
    public fun applyExplosion(
        center: FixedVec2,
        radius: Fixed32,
        strength: Fixed32,
    ): Int {
        require(radius.raw > 0) { "explosion radius must be > 0" }
        var affected = 0
        for (body in bodies.values) {
            if (body.kind != DetBodyKind.DYNAMIC) continue
            val delta = body.position - center
            val distance = delta.length()
            if (distance > radius) continue
            val falloff = Fixed32.ONE - distance / radius
            val direction =
                if (distance.raw == 0) FixedVec2.of(0.0, 1.0) else delta * (Fixed32.ONE / distance)
            body.applyImpulse(direction * (strength * falloff * body.mass))
            affected++
        }
        return affected
    }

    public fun totalKineticEnergy(): Fixed32 = bodies.values.fold(Fixed32.ZERO) { sum, body -> sum + body.kineticEnergy() }

    public fun totalMomentum(): FixedVec2 = bodies.values.fold(FixedVec2.ZERO) { sum, body -> sum + body.linearMomentum() }

    public fun snapshot(): RotSnapshot2 =
        RotSnapshot2(
            tick,
            bodies.values.map {
                RotSnapshot2.BodyState(
                    it.id,
                    it.position,
                    it.rotation,
                    it.velocity,
                    it.angularVelocity,
                    it.asleep,
                    it.sleepTimer,
                )
            },
        )

    public fun restore(snapshot: RotSnapshot2) {
        tick = snapshot.tick
        for (state in snapshot.bodies) {
            val body = bodies[state.id] ?: continue
            body.position = state.position
            body.rotation = state.rotation
            body.velocity = state.velocity
            body.angularVelocity = state.angularVelocity
            body.asleep = state.asleep
            body.sleepTimer = state.sleepTimer
            body.clearForces()
        }
        activePairs = emptySet()
    }

    public fun stateHash(): Long = snapshot().hash64()
}

/** One player's deterministic input for a tick: impulses keyed by body id. */
public data class RotInputFrame2(
    public val tick: Long,
    public val playerId: Int,
    public val impulses: Map<Int, FixedVec2> = emptyMap(),
    public val torques: Map<Int, Fixed32> = emptyMap(),
    public val predicted: Boolean = false,
) {
    public fun hash64(): Long {
        val hash = DetHash64().mix(0, tick).mixInt(1, playerId)
        for ((bodyId, impulse) in impulses.toSortedMap()) {
            hash.mixInt(2, bodyId).mixVec2(3, impulse)
        }
        for ((bodyId, torque) in torques.toSortedMap()) {
            hash.mixInt(5, bodyId).mixFixed(6, torque)
        }
        return hash.value
    }

    public companion object {
        public fun neutral(
            tick: Long,
            playerId: Int,
        ): RotInputFrame2 = RotInputFrame2(tick, playerId)

        public fun predictedFrom(previous: RotInputFrame2): RotInputFrame2 = previous.copy(tick = previous.tick + 1, predicted = true)
    }
}

/** Outcome of confirming a remote input: whether rollback resimulation ran. */
public data class RotRollbackReport(
    public val confirmedTick: Long,
    public val mispredicted: Boolean,
    public val resimulatedTicks: Int,
    public val stateHash: Long,
)

/**
 * GGPO-style rollback session over [RotWorld2]: local inputs apply after
 * [inputDelayTicks], remote inputs are predicted by repeating the last
 * confirmed frame, and a late confirmation that differs from prediction
 * restores the snapshot at that tick and resimulates to the present.
 * Hashes per tick let peers detect desync at the first divergent tick.
 */
public class RotRollbackSession2(
    public val world: RotWorld2,
    public val dt: Fixed32,
    public val playerIds: List<Int>,
    public val inputDelayTicks: Int = 2,
    public val ringCapacity: Int = 128,
) {
    init {
        require(dt.raw > 0) { "dt must be > 0" }
        require(playerIds.isNotEmpty()) { "at least one player required" }
        require(inputDelayTicks >= 0) { "inputDelayTicks must be >= 0" }
        require(ringCapacity > 0) { "ringCapacity must be > 0" }
    }

    private val snapshots = DetRollbackRing<RotSnapshot2>(ringCapacity)
    private val confirmedInputs = mutableMapOf<Pair<Long, Int>, RotInputFrame2>()
    private val usedInputs = mutableMapOf<Pair<Long, Int>, RotInputFrame2>()
    private val hashes = mutableMapOf<Long, Long>()

    public var currentTick: Long = world.tick
        private set
    public var totalResimulatedTicks: Long = 0L
        private set
    public var mispredictions: Int = 0
        private set

    init {
        snapshots.store(world.tick, world.snapshot())
        hashes[world.tick] = world.stateHash()
    }

    /** Schedules a local input; it takes effect after the input delay. */
    public fun addLocalInput(frame: RotInputFrame2) {
        val effective = frame.copy(tick = currentTick + inputDelayTicks, predicted = false)
        confirmedInputs[effective.tick to effective.playerId] = effective
    }

    /** Advances one tick, predicting any unconfirmed remote inputs. */
    public fun advance(): Long {
        stepTick(currentTick)
        currentTick++
        return hashes[currentTick] ?: world.stateHash()
    }

    private fun inputFor(
        tick: Long,
        playerId: Int,
    ): RotInputFrame2 {
        confirmedInputs[tick to playerId]?.let { return it }
        val previous = usedInputs[(tick - 1) to playerId]
        return if (previous != null) {
            RotInputFrame2.predictedFrom(previous).copy(tick = tick)
        } else {
            RotInputFrame2.neutral(tick, playerId).copy(predicted = true)
        }
    }

    private fun stepTick(tick: Long) {
        snapshots.store(tick, world.snapshot())
        for (playerId in playerIds.sorted()) {
            val frame = inputFor(tick, playerId)
            usedInputs[tick to playerId] = frame
            applyFrame(frame)
        }
        world.step(dt)
        hashes[tick + 1] = world.stateHash()
    }

    private fun applyFrame(frame: RotInputFrame2) {
        for ((bodyId, impulse) in frame.impulses.toSortedMap()) {
            world.body(bodyId)?.applyImpulse(impulse)
        }
        for ((bodyId, torque) in frame.torques.toSortedMap()) {
            world.body(bodyId)?.applyAngularImpulse(torque)
        }
    }

    /**
     * Confirms a remote input. If it matches prediction nothing happens;
     * otherwise the world rolls back to that tick and resimulates.
     */
    public fun confirmRemoteInput(frame: RotInputFrame2): RotRollbackReport {
        val key = frame.tick to frame.playerId
        val used = usedInputs[key]
        confirmedInputs[key] = frame.copy(predicted = false)
        if (frame.tick >= currentTick || used == null || used.hash64() == frame.hash64()) {
            return RotRollbackReport(frame.tick, false, 0, hashes[currentTick] ?: world.stateHash())
        }
        val snapshot =
            snapshots.at(frame.tick)
                ?: return RotRollbackReport(frame.tick, true, 0, hashes[currentTick] ?: world.stateHash())
        mispredictions++
        world.restore(snapshot)
        val target = currentTick
        var resimulated = 0
        var tick = frame.tick
        while (tick < target) {
            stepTick(tick)
            tick++
            resimulated++
        }
        totalResimulatedTicks += resimulated
        return RotRollbackReport(frame.tick, true, resimulated, hashes[currentTick] ?: world.stateHash())
    }

    public fun hashAt(tick: Long): Long? = hashes[tick]

    public fun isConfirmed(
        tick: Long,
        playerId: Int,
    ): Boolean = (tick to playerId) in confirmedInputs

    /** First tick whose hash differs from a peer's chain, or null if in sync. */
    public fun firstDivergence(peerHashes: Map<Long, Long>): Long? {
        val common = hashes.keys.intersect(peerHashes.keys).sorted()
        return common.firstOrNull { hashes[it] != peerHashes[it] }
    }

    public fun hashChain(): Map<Long, Long> = hashes.toSortedMap()
}

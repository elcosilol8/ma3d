package dev.ma3d.physics

import dev.ma3d.math.DetHash64
import dev.ma3d.math.DetTransform3
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedAabb3
import dev.ma3d.math.FixedMat3
import dev.ma3d.math.FixedQuat
import dev.ma3d.math.FixedVec3
import dev.ma3d.math.InertiaTensor3
import dev.ma3d.math.maxFixed
import dev.ma3d.math.minFixed

// Wave 9 depth, 3D half: oriented deterministic bodies with a full
// inertia tensor. Wave 8's DetWorld3 moved spheres with gameplay-driven
// orientation; here rotation, torque, gyroscopic precession, oriented
// boxes and capsules, ball-socket and hinge joints all simulate in
// Fixed32, so a ragdoll or a tumbling crate agrees across peers and
// inside a rollback resimulation. Narrowphase scope is deliberate:
// sphere/capsule/box against each other and a ground plane, with SAT
// for box-box. The float stack keeps the exotic shapes for local play.

/** Oriented deterministic 3D shape. */
public sealed interface DetShapeRot3 {
    public fun volume(): Fixed32

    public fun inertia(
        mass: Fixed32,
        density: Fixed32,
    ): InertiaTensor3

    public fun boundsAt(transform: DetTransform3): FixedAabb3

    public fun minRadius(): Fixed32

    public data class Sphere(
        public val radius: Fixed32,
    ) : DetShapeRot3 {
        init {
            require(radius.raw > 0) { "sphere radius must be > 0" }
        }

        override fun volume(): Fixed32 = Fixed32.ofDouble(4.18879) * radius * radius * radius

        override fun inertia(
            mass: Fixed32,
            density: Fixed32,
        ): InertiaTensor3 = InertiaTensor3.sphere(mass, radius)

        override fun boundsAt(transform: DetTransform3): FixedAabb3 =
            FixedAabb3(
                transform.position - FixedVec3(radius, radius, radius),
                transform.position + FixedVec3(radius, radius, radius),
            )

        override fun minRadius(): Fixed32 = radius
    }

    public data class Box(
        public val halfExtents: FixedVec3,
    ) : DetShapeRot3 {
        init {
            require(halfExtents.x.raw > 0 && halfExtents.y.raw > 0 && halfExtents.z.raw > 0) {
                "box half extents must be > 0"
            }
        }

        public fun corners(): List<FixedVec3> =
            (0 until 8).map { index ->
                FixedVec3(
                    if (index and 1 == 0) -halfExtents.x else halfExtents.x,
                    if (index and 2 == 0) -halfExtents.y else halfExtents.y,
                    if (index and 4 == 0) -halfExtents.z else halfExtents.z,
                )
            }

        override fun volume(): Fixed32 = halfExtents.x * halfExtents.y * halfExtents.z * Fixed32.ofInt(8)

        override fun inertia(
            mass: Fixed32,
            density: Fixed32,
        ): InertiaTensor3 = InertiaTensor3.box(mass, halfExtents)

        override fun boundsAt(transform: DetTransform3): FixedAabb3 {
            val worldCorners = corners().map { transform.applyPoint(it) }
            var min = worldCorners[0]
            var max = worldCorners[0]
            for (corner in worldCorners.drop(1)) {
                min = FixedVec3(minFixed(min.x, corner.x), minFixed(min.y, corner.y), minFixed(min.z, corner.z))
                max = FixedVec3(maxFixed(max.x, corner.x), maxFixed(max.y, corner.y), maxFixed(max.z, corner.z))
            }
            return FixedAabb3(min, max)
        }

        override fun minRadius(): Fixed32 = minFixed(halfExtents.x, minFixed(halfExtents.y, halfExtents.z))
    }

    /** Capsule along local Y: segment from -halfSegment to +halfSegment. */
    public data class Capsule(
        public val radius: Fixed32,
        public val halfSegment: Fixed32,
    ) : DetShapeRot3 {
        init {
            require(radius.raw > 0) { "capsule radius must be > 0" }
            require(halfSegment.raw >= 0) { "capsule halfSegment must be >= 0" }
        }

        public fun segmentEnds(transform: DetTransform3): Pair<FixedVec3, FixedVec3> =
            transform.applyPoint(FixedVec3(Fixed32.ZERO, -halfSegment, Fixed32.ZERO)) to
                transform.applyPoint(FixedVec3(Fixed32.ZERO, halfSegment, Fixed32.ZERO))

        override fun volume(): Fixed32 =
            Fixed32.ofDouble(3.14159) * radius * radius * halfSegment * Fixed32.ofInt(2) +
                Fixed32.ofDouble(4.18879) * radius * radius * radius

        override fun inertia(
            mass: Fixed32,
            density: Fixed32,
        ): InertiaTensor3 = InertiaTensor3.capsuleY(mass, radius, halfSegment)

        override fun boundsAt(transform: DetTransform3): FixedAabb3 {
            val (a, b) = segmentEnds(transform)
            val extent = FixedVec3(radius, radius, radius)
            return FixedAabb3(
                FixedVec3(minFixed(a.x, b.x), minFixed(a.y, b.y), minFixed(a.z, b.z)) - extent,
                FixedVec3(maxFixed(a.x, b.x), maxFixed(a.y, b.y), maxFixed(a.z, b.z)) + extent,
            )
        }

        override fun minRadius(): Fixed32 = radius
    }
}

/**
 * Oriented deterministic 3D body: quaternion orientation, angular
 * velocity, body-space inertia tensor rotated to world space per query.
 */
public class RotBody3(
    public val id: Int,
    public val shape: DetShapeRot3,
    position: FixedVec3,
    rotation: FixedQuat = FixedQuat.IDENTITY,
    public val kind: DetBodyKind = DetBodyKind.DYNAMIC,
    public val material: DetMaterial = DetMaterial.DEFAULT,
    public val collisionLayer: Int = 0,
    public val collisionMask: Int = -1,
) {
    public var position: FixedVec3 = position
        internal set
    public var rotation: FixedQuat = rotation.normalized()
        internal set
    public var velocity: FixedVec3 = FixedVec3.ZERO
        internal set
    public var angularVelocity: FixedVec3 = FixedVec3.ZERO
        internal set
    public var force: FixedVec3 = FixedVec3.ZERO
        private set
    public var torque: FixedVec3 = FixedVec3.ZERO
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
    public var userTag: Int = 0

    public val mass: Fixed32 =
        if (kind == DetBodyKind.DYNAMIC) shape.volume() * material.density else Fixed32.ZERO
    public val inverseMass: Fixed32 = if (mass.raw > 0) Fixed32.ONE / mass else Fixed32.ZERO
    public val inertiaBody: InertiaTensor3 =
        if (kind == DetBodyKind.DYNAMIC) shape.inertia(mass, material.density) else InertiaTensor3.ZERO

    public fun transform(): DetTransform3 = DetTransform3(position, rotation)

    public fun bounds(): FixedAabb3 = shape.boundsAt(transform())

    public fun localToWorld(local: FixedVec3): FixedVec3 = transform().applyPoint(local)

    public fun worldToLocal(world: FixedVec3): FixedVec3 = transform().inversePoint(world)

    /** World-space inverse inertia matrix for the current orientation. */
    public fun inverseInertiaWorld(): FixedMat3 {
        if (fixedRotation || mass.raw == 0) return FixedMat3.ZERO
        val r = rotation.toMat3()
        return r * inertiaBody.inverseMat3() * r.transpose()
    }

    public fun inertiaWorld(): InertiaTensor3 = inertiaBody.rotatedBy(rotation)

    public fun pointVelocity(worldPoint: FixedVec3): FixedVec3 = velocity + angularVelocity.cross(worldPoint - position)

    public fun applyForce(force: FixedVec3) {
        if (kind != DetBodyKind.DYNAMIC) return
        this.force += force
        wake()
    }

    public fun applyForceAtPoint(
        force: FixedVec3,
        worldPoint: FixedVec3,
    ) {
        if (kind != DetBodyKind.DYNAMIC) return
        this.force += force
        torque += (worldPoint - position).cross(force)
        wake()
    }

    public fun applyTorque(torque: FixedVec3) {
        if (kind != DetBodyKind.DYNAMIC) return
        this.torque += torque
        wake()
    }

    public fun applyImpulse(impulse: FixedVec3) {
        if (kind != DetBodyKind.DYNAMIC) return
        velocity += impulse * inverseMass
        wake()
    }

    public fun applyImpulseAtPoint(
        impulse: FixedVec3,
        worldPoint: FixedVec3,
    ) {
        if (kind != DetBodyKind.DYNAMIC) return
        velocity += impulse * inverseMass
        val angularImpulse = (worldPoint - position).cross(impulse)
        angularVelocity += inverseInertiaWorld() * angularImpulse
        wake()
    }

    public fun applyAngularImpulse(impulse: FixedVec3) {
        if (kind != DetBodyKind.DYNAMIC) return
        angularVelocity += inverseInertiaWorld() * impulse
        wake()
    }

    public fun setVelocity(velocity: FixedVec3) {
        this.velocity = velocity
        if (velocity.lengthSquared().raw > 0) wake()
    }

    public fun setAngularVelocity(angularVelocity: FixedVec3) {
        this.angularVelocity = angularVelocity
        if (angularVelocity.lengthSquared().raw > 0) wake()
    }

    public fun teleport(
        position: FixedVec3,
        rotation: FixedQuat = this.rotation,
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
            inertiaWorld().kineticEnergy(angularVelocity)

    public fun angularMomentum(): FixedVec3 = inertiaWorld().angularMomentum(angularVelocity)

    internal fun clearForces() {
        force = FixedVec3.ZERO
        torque = FixedVec3.ZERO
    }
}

/** 3D contact manifold: normal from A to B, up to four points. */
public data class RotManifold3(
    public val bodyA: Int,
    public val bodyB: Int,
    public val normal: FixedVec3,
    public val penetration: Fixed32,
    public val points: List<FixedVec3>,
    public val sensor: Boolean,
)

/** Narrowphase for oriented 3D shapes. Pure and peer-identical. */
public object DetCollision3 {
    public fun collide(
        a: RotBody3,
        b: RotBody3,
    ): RotManifold3? {
        val sensor = a.isSensor || b.isSensor
        val result =
            when {
                a.shape is DetShapeRot3.Sphere && b.shape is DetShapeRot3.Sphere ->
                    sphereSphere(a, b)
                a.shape is DetShapeRot3.Sphere -> sphereOther(a, b)
                b.shape is DetShapeRot3.Sphere -> sphereOther(b, a)?.flipped()
                a.shape is DetShapeRot3.Capsule && b.shape is DetShapeRot3.Capsule ->
                    capsuleCapsule(a, b)
                a.shape is DetShapeRot3.Capsule -> capsuleBox(a, b)
                b.shape is DetShapeRot3.Capsule -> capsuleBox(b, a)?.flipped()
                else -> boxBox(a, b)
            }
        return result?.copy(sensor = sensor)
    }

    private fun RotManifold3.flipped(): RotManifold3 = RotManifold3(bodyB, bodyA, -normal, penetration, points, sensor)

    private fun sphereSphere(
        a: RotBody3,
        b: RotBody3,
    ): RotManifold3? {
        val shapeA = a.shape as DetShapeRot3.Sphere
        val shapeB = b.shape as DetShapeRot3.Sphere
        val delta = b.position - a.position
        val radiusSum = shapeA.radius + shapeB.radius
        if (delta.lengthSquared() > radiusSum * radiusSum) return null
        val distance = delta.length()
        val normal =
            if (distance.raw == 0) FixedVec3.of(0.0, 1.0, 0.0) else delta * (Fixed32.ONE / distance)
        val point = a.position + normal * (shapeA.radius - (radiusSum - distance) * Fixed32.HALF)
        return RotManifold3(a.id, b.id, normal, radiusSum - distance, listOf(point), false)
    }

    /** Normal from the sphere (A) toward the other body (B). */
    private fun sphereOther(
        sphere: RotBody3,
        other: RotBody3,
    ): RotManifold3? {
        val shape = sphere.shape as DetShapeRot3.Sphere
        return when (val otherShape = other.shape) {
            is DetShapeRot3.Box -> sphereBox(sphere, shape, other, otherShape)
            is DetShapeRot3.Capsule -> {
                val (segA, segB) = otherShape.segmentEnds(other.transform())
                val closest = closestOnSegment(segA, segB, sphere.position)
                val delta = closest - sphere.position
                val radiusSum = shape.radius + otherShape.radius
                val distance = delta.length()
                if (distance > radiusSum) {
                    null
                } else {
                    val normal =
                        if (distance.raw == 0) FixedVec3.of(0.0, 1.0, 0.0) else delta * (Fixed32.ONE / distance)
                    RotManifold3(
                        sphere.id,
                        other.id,
                        normal,
                        radiusSum - distance,
                        listOf(sphere.position + normal * shape.radius),
                        false,
                    )
                }
            }
            is DetShapeRot3.Sphere -> sphereSphere(sphere, other)
        }
    }

    private fun sphereBox(
        sphere: RotBody3,
        shape: DetShapeRot3.Sphere,
        box: RotBody3,
        boxShape: DetShapeRot3.Box,
    ): RotManifold3? {
        val local = box.worldToLocal(sphere.position)
        val half = boxShape.halfExtents
        val clamped =
            FixedVec3(
                local.x.coerceIn(-half.x, half.x),
                local.y.coerceIn(-half.y, half.y),
                local.z.coerceIn(-half.z, half.z),
            )
        val deltaLocal = local - clamped
        val distanceSquared = deltaLocal.lengthSquared()
        if (distanceSquared.raw > 0) {
            val distance = distanceSquared.sqrt()
            if (distance > shape.radius) return null
            val worldNormal = box.rotation.rotate(deltaLocal * (Fixed32.ONE / distance))
            return RotManifold3(
                sphere.id,
                box.id,
                -worldNormal,
                shape.radius - distance,
                listOf(box.localToWorld(clamped)),
                false,
            )
        }
        // Center inside the box: exit along the shallowest face.
        val depths =
            listOf(
                half.x - local.x.abs(),
                half.y - local.y.abs(),
                half.z - local.z.abs(),
            )
        val axis = depths.indices.minByOrNull { depths[it].raw } ?: 0
        val sign = if (local.componentSign(axis) >= 0) Fixed32.ONE else -Fixed32.ONE
        val localNormal =
            when (axis) {
                0 -> FixedVec3(sign, Fixed32.ZERO, Fixed32.ZERO)
                1 -> FixedVec3(Fixed32.ZERO, sign, Fixed32.ZERO)
                else -> FixedVec3(Fixed32.ZERO, Fixed32.ZERO, sign)
            }
        val worldNormal = box.rotation.rotate(localNormal)
        return RotManifold3(
            sphere.id,
            box.id,
            -worldNormal,
            shape.radius + depths[axis],
            listOf(sphere.position + worldNormal * depths[axis]),
            false,
        )
    }

    private fun FixedVec3.componentSign(axis: Int): Int =
        when (axis) {
            0 -> x.sign()
            1 -> y.sign()
            else -> z.sign()
        }

    private fun capsuleCapsule(
        a: RotBody3,
        b: RotBody3,
    ): RotManifold3? {
        val shapeA = a.shape as DetShapeRot3.Capsule
        val shapeB = b.shape as DetShapeRot3.Capsule
        val (a0, a1) = shapeA.segmentEnds(a.transform())
        val (b0, b1) = shapeB.segmentEnds(b.transform())
        val closest =
            dev.ma3d.math.DetClosest
                .segmentSegment3(a0, a1, b0, b1)
        val delta = closest.pointB - closest.pointA
        val radiusSum = shapeA.radius + shapeB.radius
        val distance = delta.length()
        if (distance > radiusSum) return null
        val normal =
            if (distance.raw == 0) FixedVec3.of(0.0, 1.0, 0.0) else delta * (Fixed32.ONE / distance)
        val point = (closest.pointA + closest.pointB) * Fixed32.HALF
        return RotManifold3(a.id, b.id, normal, radiusSum - distance, listOf(point), false)
    }

    /** Capsule (A) vs box (B): sample segment ends and middle against the box. */
    private fun capsuleBox(
        capsule: RotBody3,
        box: RotBody3,
    ): RotManifold3? {
        val shape = capsule.shape as DetShapeRot3.Capsule
        val boxShape = box.shape as DetShapeRot3.Box
        val (segA, segB) = shape.segmentEnds(capsule.transform())
        val samples = listOf(segA, (segA + segB) * Fixed32.HALF, segB)
        var best: RotManifold3? = null
        for (sample in samples) {
            val probe = RotBody3(capsule.id, DetShapeRot3.Sphere(shape.radius), sample)
            val manifold = sphereBox(probe, DetShapeRot3.Sphere(shape.radius), box, boxShape) ?: continue
            if (best == null || manifold.penetration > best.penetration) best = manifold
        }
        return best
    }

    /**
     * Box-box SAT over 15 axes (3 + 3 face normals, 9 edge crosses).
     * Contact points are corners of either box inside the other; the
     * fallback is the midpoint, which keeps deep face contact stable.
     */
    private fun boxBox(
        a: RotBody3,
        b: RotBody3,
    ): RotManifold3? {
        val shapeA = a.shape as DetShapeRot3.Box
        val shapeB = b.shape as DetShapeRot3.Box
        val axesA = listOf(a.rotation.axisX(), a.rotation.axisY(), a.rotation.axisZ())
        val axesB = listOf(b.rotation.axisX(), b.rotation.axisY(), b.rotation.axisZ())
        val candidates = mutableListOf<FixedVec3>()
        candidates.addAll(axesA)
        candidates.addAll(axesB)
        for (axisA in axesA) {
            for (axisB in axesB) {
                val cross = axisA.cross(axisB)
                if (cross.lengthSquared() > Fixed32.ofDouble(0.0001)) {
                    candidates.add(cross.normalizedOrZero())
                }
            }
        }
        val delta = b.position - a.position
        var bestOverlap: Fixed32? = null
        var bestAxis = FixedVec3.of(0.0, 1.0, 0.0)
        for (axis in candidates) {
            val radiusA = projectedRadius(shapeA.halfExtents, axesA, axis)
            val radiusB = projectedRadius(shapeB.halfExtents, axesB, axis)
            val distance = delta.dot(axis).abs()
            val overlap = radiusA + radiusB - distance
            if (overlap.raw < 0) return null
            if (bestOverlap == null || overlap < bestOverlap) {
                bestOverlap = overlap
                bestAxis = axis
            }
        }
        val penetration = bestOverlap ?: return null
        var normal = bestAxis
        if (normal.dot(delta).raw < 0) normal = -normal
        val cornersA = shapeA.corners().map { a.localToWorld(it) }
        val cornersB = shapeB.corners().map { b.localToWorld(it) }
        val points = mutableListOf<FixedVec3>()
        for (corner in cornersA) if (pointInBox(corner, b, shapeB)) points.add(corner)
        for (corner in cornersB) if (pointInBox(corner, a, shapeA)) points.add(corner)
        val contactPoints =
            if (points.isEmpty()) {
                listOf((a.position + b.position) * Fixed32.HALF)
            } else {
                points.take(4)
            }
        return RotManifold3(a.id, b.id, normal, penetration, contactPoints, false)
    }

    private fun projectedRadius(
        halfExtents: FixedVec3,
        axes: List<FixedVec3>,
        axis: FixedVec3,
    ): Fixed32 =
        halfExtents.x * axes[0].dot(axis).abs() +
            halfExtents.y * axes[1].dot(axis).abs() +
            halfExtents.z * axes[2].dot(axis).abs()

    public fun pointInBox(
        point: FixedVec3,
        box: RotBody3,
        shape: DetShapeRot3.Box,
    ): Boolean {
        val local = box.worldToLocal(point)
        val half = shape.halfExtents
        val epsilon = Fixed32.ofDouble(0.001)
        return local.x.abs() <= half.x + epsilon &&
            local.y.abs() <= half.y + epsilon &&
            local.z.abs() <= half.z + epsilon
    }

    public fun closestOnSegment(
        a: FixedVec3,
        b: FixedVec3,
        point: FixedVec3,
    ): FixedVec3 =
        dev.ma3d.math.DetClosest
            .segmentPoint3(a, b, point)
            .first
}

/** Ball-socket / hinge joint between oriented 3D bodies. */
public sealed interface DetJoint3 {
    public val id: Int
    public val bodyA: Int
    public val bodyB: Int
    public val collideConnected: Boolean

    public fun solveVelocity(
        world: RotWorld3,
        dt: Fixed32,
    )

    public fun solvePosition(world: RotWorld3)
}

/** Shared 3D point-constraint impulse math. */
internal object JointImpulse3 {
    fun effectiveMass(
        a: RotBody3,
        b: RotBody3,
        pointA: FixedVec3,
        pointB: FixedVec3,
        direction: FixedVec3,
    ): Fixed32 {
        val ra = pointA - a.position
        val rb = pointB - b.position
        val angularA = (a.inverseInertiaWorld() * ra.cross(direction)).cross(ra)
        val angularB = (b.inverseInertiaWorld() * rb.cross(direction)).cross(rb)
        return a.inverseMass + b.inverseMass + direction.dot(angularA + angularB)
    }

    fun solveDirection(
        a: RotBody3,
        b: RotBody3,
        pointA: FixedVec3,
        pointB: FixedVec3,
        direction: FixedVec3,
        targetVelocity: Fixed32,
        maxImpulse: Fixed32? = null,
    ): Fixed32 {
        val relative = b.pointVelocity(pointB) - a.pointVelocity(pointA)
        val along = relative.dot(direction)
        val mass = effectiveMass(a, b, pointA, pointB, direction)
        if (mass.raw <= 0) return Fixed32.ZERO
        var lambda = (targetVelocity - along) / mass
        if (maxImpulse != null) lambda = lambda.coerceIn(-maxImpulse, maxImpulse)
        val impulse = direction * lambda
        a.applyImpulseAtPoint(-impulse, pointA)
        b.applyImpulseAtPoint(impulse, pointB)
        return lambda
    }

    fun solveAnchorVelocity(
        a: RotBody3,
        b: RotBody3,
        pointA: FixedVec3,
        pointB: FixedVec3,
    ) {
        solveDirection(a, b, pointA, pointB, FixedVec3.of(1.0, 0.0, 0.0), Fixed32.ZERO)
        solveDirection(a, b, pointA, pointB, FixedVec3.of(0.0, 1.0, 0.0), Fixed32.ZERO)
        solveDirection(a, b, pointA, pointB, FixedVec3.of(0.0, 0.0, 1.0), Fixed32.ZERO)
    }

    fun solveAnchorPosition(
        a: RotBody3,
        b: RotBody3,
        pointA: FixedVec3,
        pointB: FixedVec3,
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

/** Ball-socket joint: anchors coincide, rotation free (ragdoll shoulders). */
public class DetBallSocketJoint3(
    override val id: Int,
    override val bodyA: Int,
    override val bodyB: Int,
    public val anchorLocalA: FixedVec3,
    public val anchorLocalB: FixedVec3,
    override val collideConnected: Boolean = false,
) : DetJoint3 {
    public fun anchorError(world: RotWorld3): Fixed32? {
        val a = world.body(bodyA) ?: return null
        val b = world.body(bodyB) ?: return null
        return a.localToWorld(anchorLocalA).distanceTo(b.localToWorld(anchorLocalB))
    }

    override fun solveVelocity(
        world: RotWorld3,
        dt: Fixed32,
    ) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        JointImpulse3.solveAnchorVelocity(a, b, a.localToWorld(anchorLocalA), b.localToWorld(anchorLocalB))
    }

    override fun solvePosition(world: RotWorld3) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        JointImpulse3.solveAnchorPosition(
            a,
            b,
            a.localToWorld(anchorLocalA),
            b.localToWorld(anchorLocalB),
            Fixed32.ofDouble(0.8),
        )
    }
}

public data class DetHingeConfig3(
    public val enableLimit: Boolean = false,
    public val lowerAngle: Fixed32 = Fixed32.ZERO,
    public val upperAngle: Fixed32 = Fixed32.ZERO,
    public val motorSpeed: Fixed32 = Fixed32.ZERO,
    public val maxMotorTorque: Fixed32 = Fixed32.ZERO,
    public val collideConnected: Boolean = false,
) {
    init {
        require(!enableLimit || lowerAngle <= upperAngle) { "hinge limits inverted" }
        require(maxMotorTorque.raw >= 0) { "maxMotorTorque must be >= 0" }
    }
}

/**
 * Hinge joint: anchors coincide and relative rotation is only around
 * [axisLocalA], with optional angle limits and a torque-capped motor.
 * Doors, wheels and elbow/knee ragdoll links.
 */
public class DetHingeJoint3(
    override val id: Int,
    override val bodyA: Int,
    override val bodyB: Int,
    public val anchorLocalA: FixedVec3,
    public val anchorLocalB: FixedVec3,
    public val axisLocalA: FixedVec3,
    public val config: DetHingeConfig3 = DetHingeConfig3(),
) : DetJoint3 {
    public val enableLimit: Boolean get() = config.enableLimit
    public val lowerAngle: Fixed32 get() = config.lowerAngle
    public val upperAngle: Fixed32 get() = config.upperAngle
    override val collideConnected: Boolean get() = config.collideConnected
    public var motorSpeed: Fixed32 = config.motorSpeed
    public var maxMotorTorque: Fixed32 = config.maxMotorTorque

    init {
        require(axisLocalA.lengthSquared().raw > 0) { "hinge axis must be non-zero" }
    }

    public fun axisWorld(world: RotWorld3): FixedVec3? = world.body(bodyA)?.rotation?.rotate(axisLocalA.normalizedOrZero())

    /** Signed angle of B relative to A around the hinge axis. */
    public fun jointAngle(world: RotWorld3): Fixed32? {
        val a = world.body(bodyA) ?: return null
        val b = world.body(bodyB) ?: return null
        val axis = axisLocalA.normalizedOrZero()
        val relative = a.rotation.inverse() * b.rotation
        val signed = if (relative.w.raw < 0) -relative else relative
        val twist = signed.vectorPart().dot(axis)
        return dev.ma3d.math.FixedTrig
            .atan2(twist, signed.w) * Fixed32.ofInt(2)
    }

    override fun solveVelocity(
        world: RotWorld3,
        dt: Fixed32,
    ) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        val axis = a.rotation.rotate(axisLocalA.normalizedOrZero())
        val pointA = a.localToWorld(anchorLocalA)
        val pointB = b.localToWorld(anchorLocalB)
        if (maxMotorTorque.raw > 0 && dt.raw > 0) {
            val relativeSpeed = (b.angularVelocity - a.angularVelocity).dot(axis)
            val inverseInertiaA = axis.dot(a.inverseInertiaWorld() * axis)
            val inverseInertiaB = axis.dot(b.inverseInertiaWorld() * axis)
            val sum = inverseInertiaA + inverseInertiaB
            if (sum.raw > 0) {
                val maxImpulse = maxMotorTorque * dt
                val lambda =
                    ((motorSpeed - relativeSpeed) / sum).coerceIn(-maxImpulse, maxImpulse)
                a.applyAngularImpulse(axis * -lambda)
                b.applyAngularImpulse(axis * lambda)
            }
        }
        JointImpulse3.solveAnchorVelocity(a, b, pointA, pointB)
        // Kill relative angular velocity perpendicular to the hinge axis.
        val relativeAngular = b.angularVelocity - a.angularVelocity
        val perpendicular = relativeAngular - axis * relativeAngular.dot(axis)
        if (perpendicular.lengthSquared().raw > 0) {
            val direction = perpendicular.normalizedOrZero()
            val inverseInertiaA = direction.dot(a.inverseInertiaWorld() * direction)
            val inverseInertiaB = direction.dot(b.inverseInertiaWorld() * direction)
            val sum = inverseInertiaA + inverseInertiaB
            if (sum.raw > 0) {
                val lambda = -perpendicular.length() / sum
                a.applyAngularImpulse(direction * -lambda)
                b.applyAngularImpulse(direction * lambda)
            }
        }
        if (enableLimit) solveLimitVelocity(world, a, b, axis)
    }

    private fun solveLimitVelocity(
        world: RotWorld3,
        a: RotBody3,
        b: RotBody3,
        axis: FixedVec3,
    ) {
        val angle = jointAngle(world) ?: return
        val relativeSpeed = (b.angularVelocity - a.angularVelocity).dot(axis)
        val inverseInertiaA = axis.dot(a.inverseInertiaWorld() * axis)
        val inverseInertiaB = axis.dot(b.inverseInertiaWorld() * axis)
        val sum = inverseInertiaA + inverseInertiaB
        if (sum.raw == 0) return
        val violating =
            (angle < lowerAngle && relativeSpeed.raw < 0) ||
                (angle > upperAngle && relativeSpeed.raw > 0)
        if (!violating) return
        val lambda = -relativeSpeed / sum
        a.applyAngularImpulse(axis * -lambda)
        b.applyAngularImpulse(axis * lambda)
    }

    override fun solvePosition(world: RotWorld3) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        JointImpulse3.solveAnchorPosition(
            a,
            b,
            a.localToWorld(anchorLocalA),
            b.localToWorld(anchorLocalB),
            Fixed32.ofDouble(0.8),
        )
    }
}

public data class RotWorldConfig3(
    public val gravity: FixedVec3 = FixedVec3.of(0.0, -9.8, 0.0),
    public val groundY: Fixed32? = Fixed32.ZERO,
    public val velocityIterations: Int = 10,
    public val positionIterations: Int = 4,
    public val sleepSpeedSquared: Fixed32 = Fixed32.ofDouble(0.01),
    public val sleepAngularSpeedSquared: Fixed32 = Fixed32.ofDouble(0.0025),
    public val sleepTicks: Int = 30,
    public val slop: Fixed32 = Fixed32.ofDouble(0.001),
    public val restitutionThreshold: Fixed32 = Fixed32.ofDouble(0.5),
) {
    init {
        require(velocityIterations in 1..64) { "velocityIterations out of range" }
        require(positionIterations in 1..64) { "positionIterations out of range" }
        require(sleepTicks > 0) { "sleepTicks must be > 0" }
    }
}

/** Immutable snapshot of the oriented 3D world. */
public data class RotSnapshot3(
    public val tick: Long,
    public val bodies: List<BodyState>,
) {
    public data class BodyState(
        public val id: Int,
        public val position: FixedVec3,
        public val rotation: FixedQuat,
        public val velocity: FixedVec3,
        public val angularVelocity: FixedVec3,
        public val asleep: Boolean,
        public val sleepTimer: Int,
    )

    public fun hash64(): Long {
        val hash = DetHash64().mix(0, tick)
        for (body in bodies.sortedBy { it.id }) {
            hash.mixInt(1, body.id)
            hash.mixVec3(2, body.position)
            body.rotation.hashInto(hash, 5)
            hash.mixVec3(9, body.velocity)
            hash.mixVec3(12, body.angularVelocity)
            hash.mixBoolean(15, body.asleep)
        }
        return hash.value
    }
}

/**
 * Oriented deterministic 3D world. Fixed step order: forces (including
 * the gyroscopic term), broadphase by AABB in id order, narrowphase,
 * sequential impulses with friction, integration, positional correction,
 * sleeping. Snapshot/restore/hash make it rollback-ready like the 2D core.
 */
public class RotWorld3(
    public val config: RotWorldConfig3 = RotWorldConfig3(),
) {
    private val bodies = sortedMapOf<Int, RotBody3>()
    private val joints = sortedMapOf<Int, DetJoint3>()
    private var nextBodyId = 1
    private var nextJointId = 1

    public var tick: Long = 0L
        private set
    public var lastManifolds: List<RotManifold3> = emptyList()
        private set

    public val bodyCount: Int get() = bodies.size
    public val jointCount: Int get() = joints.size

    public fun addBody(
        shape: DetShapeRot3,
        position: FixedVec3,
        rotation: FixedQuat = FixedQuat.IDENTITY,
        kind: DetBodyKind = DetBodyKind.DYNAMIC,
        material: DetMaterial = DetMaterial.DEFAULT,
        layer: Int = 0,
        mask: Int = -1,
    ): RotBody3 {
        val body = RotBody3(nextBodyId++, shape, position, rotation, kind, material, layer, mask)
        bodies[body.id] = body
        return body
    }

    public fun addJoint(joint: DetJoint3): DetJoint3 {
        require(joint.id !in joints) { "duplicate joint id ${joint.id}" }
        joints[joint.id] = joint
        if (joint.id >= nextJointId) nextJointId = joint.id + 1
        return joint
    }

    public fun allocateJointId(): Int = nextJointId++

    public fun body(id: Int): RotBody3? = bodies[id]

    public fun allBodies(): List<RotBody3> = bodies.values.toList()

    public fun removeBody(id: Int): Boolean {
        val removed = bodies.remove(id) != null
        if (removed) {
            val orphaned = joints.values.filter { it.bodyA == id || it.bodyB == id }.map { it.id }
            for (jointId in orphaned) joints.remove(jointId)
        }
        return removed
    }

    private fun canCollide(
        a: RotBody3,
        b: RotBody3,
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

    public fun step(dt: Fixed32) {
        require(dt.raw > 0) { "dt must be > 0" }
        integrateForces(dt)
        val manifolds = collectManifolds()
        lastManifolds = manifolds
        repeat(config.velocityIterations) {
            for (manifold in manifolds) {
                if (!manifold.sensor) solveContactVelocity(manifold)
            }
            for (joint in joints.values) joint.solveVelocity(this, dt)
        }
        integratePositions(dt)
        repeat(config.positionIterations) {
            for (manifold in collectManifolds()) {
                if (!manifold.sensor) solveContactPosition(manifold)
            }
            for (joint in joints.values) joint.solvePosition(this)
        }
        updateSleeping()
        for (body in bodies.values) body.clearForces()
        tick++
    }

    private fun collectManifolds(): List<RotManifold3> {
        val manifolds = mutableListOf<RotManifold3>()
        val list = bodies.values.toList()
        val bounds = list.map { it.bounds() }
        for (i in list.indices) {
            for (j in i + 1 until list.size) {
                if (!bounds[i].overlaps(bounds[j])) continue
                if (!canCollide(list[i], list[j])) continue
                val manifold = DetCollision3.collide(list[i], list[j]) ?: continue
                manifolds.add(manifold)
            }
        }
        val ground = config.groundY
        if (ground != null) {
            for (body in list) {
                groundManifold(body, ground)?.let { manifolds.add(it) }
            }
        }
        return manifolds
    }

    /** Ground plane contact; bodyB = -1 marks the static plane. */
    private fun groundManifold(
        body: RotBody3,
        groundY: Fixed32,
    ): RotManifold3? {
        if (body.kind != DetBodyKind.DYNAMIC) return null
        val supportPoints =
            when (val shape = body.shape) {
                is DetShapeRot3.Sphere ->
                    listOf(body.position - FixedVec3(Fixed32.ZERO, shape.radius, Fixed32.ZERO))
                is DetShapeRot3.Capsule -> {
                    val (a, b) = shape.segmentEnds(body.transform())
                    listOf(
                        a - FixedVec3(Fixed32.ZERO, shape.radius, Fixed32.ZERO),
                        b - FixedVec3(Fixed32.ZERO, shape.radius, Fixed32.ZERO),
                    )
                }
                is DetShapeRot3.Box -> shape.corners().map { body.localToWorld(it) }
            }
        val penetrating = supportPoints.filter { it.y < groundY }
        if (penetrating.isEmpty()) return null
        val deepest = penetrating.minByOrNull { it.y.raw } ?: return null
        return RotManifold3(
            body.id,
            -1,
            FixedVec3.of(0.0, -1.0, 0.0),
            groundY - deepest.y,
            penetrating.take(4).map { FixedVec3(it.x, groundY, it.z) },
            body.isSensor,
        )
    }

    private fun integrateForces(dt: Fixed32) {
        for (body in bodies.values) {
            if (body.kind != DetBodyKind.DYNAMIC || body.asleep) continue
            val acceleration = config.gravity * body.gravityScale + body.force * body.inverseMass
            body.velocity += acceleration * dt
            if (!body.fixedRotation) {
                val gyro = body.inertiaWorld().gyroscopicTorque(body.angularVelocity)
                val angularAcceleration = body.inverseInertiaWorld() * (body.torque - gyro)
                body.angularVelocity += angularAcceleration * dt
            } else {
                body.angularVelocity = FixedVec3.ZERO
            }
            if (body.linearDamping.raw > 0) {
                val factor = maxFixed(Fixed32.ZERO, Fixed32.ONE - body.linearDamping * dt)
                body.velocity *= factor
            }
            if (body.angularDamping.raw > 0) {
                val factor = maxFixed(Fixed32.ZERO, Fixed32.ONE - body.angularDamping * dt)
                body.angularVelocity *= factor
            }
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
        body: RotBody3,
        dt: Fixed32,
    ) {
        body.position += body.velocity * dt
        if (body.angularVelocity.lengthSquared().raw > 0) {
            body.rotation = body.rotation.integrate(body.angularVelocity, dt)
        }
    }

    private fun solveContactVelocity(manifold: RotManifold3) {
        val a = bodies[manifold.bodyA] ?: return
        val b = bodies[manifold.bodyB]
        if (a.asleep && (b == null || b.asleep)) return
        if (!a.asleep && b != null && b.asleep && a.velocity.lengthSquared().raw > 0) b.wake()
        if (b != null && !b.asleep && a.asleep && b.velocity.lengthSquared().raw > 0) a.wake()
        val restitution =
            if (b != null) {
                maxFixed(a.material.restitution, b.material.restitution)
            } else {
                a.material.restitution
            }
        val friction =
            if (b != null) {
                (a.material.friction * b.material.friction).sqrt()
            } else {
                a.material.friction
            }
        for (point in manifold.points) {
            solveContactPoint(a, b, manifold.normal, point, restitution, friction)
        }
    }

    private fun solveContactPoint(
        a: RotBody3,
        b: RotBody3?,
        normal: FixedVec3,
        point: FixedVec3,
        restitution: Fixed32,
        friction: Fixed32,
    ) {
        val velocityB = b?.pointVelocity(point) ?: FixedVec3.ZERO
        val relative = velocityB - a.pointVelocity(point)
        val velocityAlongNormal = relative.dot(normal)
        val normalMass = effectiveMass(a, b, point, normal)
        if (normalMass.raw <= 0) return
        val target =
            if (velocityAlongNormal < -config.restitutionThreshold) {
                -restitution * velocityAlongNormal
            } else {
                Fixed32.ZERO
            }
        val lambda = maxFixed(Fixed32.ZERO, (target - velocityAlongNormal) / normalMass)
        applyContactImpulse(a, b, point, normal * lambda)

        val relativeAfter = (b?.pointVelocity(point) ?: FixedVec3.ZERO) - a.pointVelocity(point)
        val tangentVelocity = relativeAfter - normal * relativeAfter.dot(normal)
        if (tangentVelocity.lengthSquared().raw == 0) return
        val tangent = tangentVelocity.normalizedOrZero()
        val tangentMass = effectiveMass(a, b, point, tangent)
        if (tangentMass.raw <= 0) return
        val maxFriction = friction * lambda
        val lambdaTangent =
            (-relativeAfter.dot(tangent) / tangentMass).coerceIn(-maxFriction, maxFriction)
        applyContactImpulse(a, b, point, tangent * lambdaTangent)
    }

    private fun effectiveMass(
        a: RotBody3,
        b: RotBody3?,
        point: FixedVec3,
        direction: FixedVec3,
    ): Fixed32 {
        val ra = point - a.position
        val angularA = (a.inverseInertiaWorld() * ra.cross(direction)).cross(ra)
        var mass = a.inverseMass + direction.dot(angularA)
        if (b != null) {
            val rb = point - b.position
            val angularB = (b.inverseInertiaWorld() * rb.cross(direction)).cross(rb)
            mass += b.inverseMass + direction.dot(angularB)
        }
        return mass
    }

    private fun applyContactImpulse(
        a: RotBody3,
        b: RotBody3?,
        point: FixedVec3,
        impulse: FixedVec3,
    ) {
        if (impulse.lengthSquared().raw == 0) return
        a.velocity -= impulse * a.inverseMass
        a.angularVelocity -= a.inverseInertiaWorld() * (point - a.position).cross(impulse)
        if (b != null) {
            b.velocity += impulse * b.inverseMass
            b.angularVelocity += b.inverseInertiaWorld() * (point - b.position).cross(impulse)
        }
    }

    private fun solveContactPosition(manifold: RotManifold3) {
        val a = bodies[manifold.bodyA] ?: return
        val b = bodies[manifold.bodyB]
        val correctionDepth = manifold.penetration - config.slop
        if (correctionDepth.raw <= 0) return
        val inverseMassSum = a.inverseMass + (b?.inverseMass ?: Fixed32.ZERO)
        if (inverseMassSum.raw == 0) return
        val percent = Fixed32.ofDouble(0.8) / config.positionIterations
        val correction = manifold.normal * (correctionDepth * percent / inverseMassSum)
        a.position -= correction * a.inverseMass
        if (b != null) b.position += correction * b.inverseMass
    }

    private fun updateSleeping() {
        for (body in bodies.values) {
            if (body.kind != DetBodyKind.DYNAMIC || body.asleep) continue
            val slowLinear = body.velocity.lengthSquared() < config.sleepSpeedSquared
            val slowAngular = body.angularVelocity.lengthSquared() < config.sleepAngularSpeedSquared
            if (slowLinear && slowAngular) {
                body.sleepTimer++
                if (body.sleepTimer >= config.sleepTicks) {
                    body.asleep = true
                    body.velocity = FixedVec3.ZERO
                    body.angularVelocity = FixedVec3.ZERO
                }
            } else {
                body.sleepTimer = 0
            }
        }
    }

    /** Radial explosion with linear falloff, id order, tumbling offset. */
    public fun applyExplosion(
        center: FixedVec3,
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
                if (distance.raw == 0) FixedVec3.of(0.0, 1.0, 0.0) else delta * (Fixed32.ONE / distance)
            val impulsePoint = body.position + FixedVec3.of(0.0, body.shape.minRadius().toDouble() * 0.5, 0.0)
            body.applyImpulseAtPoint(direction * (strength * falloff * body.mass), impulsePoint)
            affected++
        }
        return affected
    }

    public fun totalKineticEnergy(): Fixed32 = bodies.values.fold(Fixed32.ZERO) { sum, body -> sum + body.kineticEnergy() }

    public fun snapshot(): RotSnapshot3 =
        RotSnapshot3(
            tick,
            bodies.values.map {
                RotSnapshot3.BodyState(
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

    public fun restore(snapshot: RotSnapshot3) {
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
    }

    public fun stateHash(): Long = snapshot().hash64()
}

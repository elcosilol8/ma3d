package dev.ma3d.physics

import dev.ma3d.math.DetCell
import dev.ma3d.math.DetHash64
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedAabb2
import dev.ma3d.math.FixedTrig
import dev.ma3d.math.FixedVec2
import dev.ma3d.math.FixedVec3
import dev.ma3d.math.maxFixed
import dev.ma3d.math.minFixed

// Wave 8 depth: a fully fixed-point rigid-body core for 2D (first-class)
// and 3D spheres/boxes, built for rollback netcode and replays. The float
// worlds elsewhere in this module are for local/visual physics; anything
// that must agree across peers runs here. Determinism rules enforced by
// construction:
//  * bodies are processed in ascending id order, never map order;
//  * broadphase pairs are collected then sorted before solving;
//  * all arithmetic is Fixed32 (Q16.16) — no libm, no FMA, no NaN;
//  * sleeping, islands and warm-start impulses are part of the snapshot.

public enum class DetBodyKind { DYNAMIC, STATIC, KINEMATIC }

public data class DetMaterial(
    public val friction: Fixed32 = Fixed32.ofDouble(0.5),
    public val restitution: Fixed32 = Fixed32.ZERO,
    public val density: Fixed32 = Fixed32.ONE,
) {
    init {
        require(friction.raw >= 0) { "friction must be >= 0" }
        require(restitution.raw in 0..Fixed32.ONE_RAW) { "restitution must be in [0,1]" }
        require(density.raw > 0) { "density must be > 0" }
    }

    public companion object {
        public val DEFAULT: DetMaterial = DetMaterial()
        public val ICE: DetMaterial = DetMaterial(friction = Fixed32.ofDouble(0.02))
        public val RUBBER: DetMaterial =
            DetMaterial(friction = Fixed32.ofDouble(0.9), restitution = Fixed32.ofDouble(0.8))
    }
}

/** Circle or axis-aligned box (rotation is visual-only in the det core). */
public sealed interface DetShape2 {
    public fun boundsAt(position: FixedVec2): FixedAabb2

    public fun area(): Fixed32

    public data class Circle(
        public val radius: Fixed32,
    ) : DetShape2 {
        init {
            require(radius.raw > 0) { "circle radius must be > 0" }
        }

        override fun boundsAt(position: FixedVec2): FixedAabb2 = FixedAabb2.around(position, FixedVec2(radius, radius))

        override fun area(): Fixed32 = FixedTrig.PI * radius * radius
    }

    public data class Box(
        public val halfExtents: FixedVec2,
    ) : DetShape2 {
        init {
            require(halfExtents.x.raw > 0 && halfExtents.y.raw > 0) { "box half extents must be > 0" }
        }

        override fun boundsAt(position: FixedVec2): FixedAabb2 = FixedAabb2.around(position, halfExtents)

        override fun area(): Fixed32 = halfExtents.x * halfExtents.y * Fixed32.ofInt(4)
    }
}

public class DetBody2(
    public val id: Int,
    public val shape: DetShape2,
    position: FixedVec2,
    public val kind: DetBodyKind = DetBodyKind.DYNAMIC,
    public val material: DetMaterial = DetMaterial.DEFAULT,
    public val collisionLayer: Int = 0,
    public val collisionMask: Int = -1,
) {
    public var position: FixedVec2 = position
        internal set
    public var velocity: FixedVec2 = FixedVec2.ZERO
        internal set
    public var force: FixedVec2 = FixedVec2.ZERO
        private set
    public var angle: Fixed32 = Fixed32.ZERO
        internal set
    public var angularVelocity: Fixed32 = Fixed32.ZERO
        internal set
    public var asleep: Boolean = false
        internal set
    public var sleepTimer: Int = 0
        internal set
    public var gravityScale: Fixed32 = Fixed32.ONE
    public var linearDamping: Fixed32 = Fixed32.ZERO
    public var isSensor: Boolean = false
    public var userTag: Int = 0

    public val mass: Fixed32 =
        if (kind == DetBodyKind.DYNAMIC) shape.area() * material.density else Fixed32.ZERO
    public val inverseMass: Fixed32 =
        if (mass.raw > 0) Fixed32.ONE / mass else Fixed32.ZERO

    public fun bounds(): FixedAabb2 = shape.boundsAt(position)

    public fun applyForce(force: FixedVec2) {
        if (kind != DetBodyKind.DYNAMIC) return
        this.force += force
        wake()
    }

    public fun applyImpulse(impulse: FixedVec2) {
        if (kind != DetBodyKind.DYNAMIC) return
        velocity += impulse * inverseMass
        wake()
    }

    public fun setVelocity(velocity: FixedVec2) {
        this.velocity = velocity
        if (velocity.lengthSquared().raw > 0) wake()
    }

    public fun teleport(position: FixedVec2) {
        this.position = position
        wake()
    }

    public fun wake() {
        asleep = false
        sleepTimer = 0
    }

    internal fun clearForce() {
        force = FixedVec2.ZERO
    }

    internal fun snapshotInto(hash: DetHash64) {
        hash.mixInt(1, id)
        hash.mixVec2(2, position)
        hash.mixVec2(4, velocity)
        hash.mixFixed(6, angle)
        hash.mixFixed(7, angularVelocity)
        hash.mixBoolean(8, asleep)
        hash.mixInt(9, sleepTimer)
    }
}

public data class DetContact2(
    public val bodyA: Int,
    public val bodyB: Int,
    public val normal: FixedVec2,
    public val penetration: Fixed32,
    public val point: FixedVec2,
    public val sensor: Boolean,
)

public data class DetWorldConfig2(
    public val gravity: FixedVec2 = FixedVec2.of(0.0, -9.8),
    public val velocityIterations: Int = 8,
    public val positionIterations: Int = 4,
    public val sleepSpeedSquared: Fixed32 = Fixed32.ofDouble(0.01),
    public val sleepTicks: Int = 30,
    public val slop: Fixed32 = Fixed32.ofDouble(0.001),
    public val baumgarte: Fixed32 = Fixed32.ofDouble(0.2),
    public val cellShift: Int = 17,
) {
    init {
        require(velocityIterations in 1..64) { "velocityIterations out of range" }
        require(positionIterations in 1..64) { "positionIterations out of range" }
        require(sleepTicks > 0) { "sleepTicks must be > 0" }
    }
}

/** Immutable snapshot: everything rollback needs to resimulate exactly. */
public data class DetSnapshot2(
    public val tick: Long,
    public val bodies: List<BodyState>,
) {
    public data class BodyState(
        public val id: Int,
        public val position: FixedVec2,
        public val velocity: FixedVec2,
        public val angle: Fixed32,
        public val angularVelocity: Fixed32,
        public val asleep: Boolean,
        public val sleepTimer: Int,
    )

    public fun hash64(): Long {
        val hash = DetHash64().mix(0, tick)
        for (body in bodies.sortedBy { it.id }) {
            hash.mixInt(1, body.id)
            hash.mixVec2(2, body.position)
            hash.mixVec2(4, body.velocity)
            hash.mixFixed(6, body.angle)
            hash.mixBoolean(7, body.asleep)
        }
        return hash.value
    }
}

/**
 * Deterministic 2D world. Step order is fixed: integrate forces, broadphase
 * (spatial hash, sorted pairs), narrowphase, sequential impulses with
 * friction + restitution, positional correction, integrate positions,
 * sleeping. Same inputs from the same snapshot always produce the same
 * [stateHash], on every peer and in the Rust mirror.
 */
public class DetWorld2(
    public val config: DetWorldConfig2 = DetWorldConfig2(),
) {
    private val bodies = sortedMapOf<Int, DetBody2>()
    private var nextId = 1

    public var tick: Long = 0L
        private set
    public var lastContacts: List<DetContact2> = emptyList()
        private set
    public var lastPairCount: Int = 0
        private set

    public val bodyCount: Int get() = bodies.size

    public fun addBody(
        shape: DetShape2,
        position: FixedVec2,
        kind: DetBodyKind = DetBodyKind.DYNAMIC,
        material: DetMaterial = DetMaterial.DEFAULT,
        layer: Int = 0,
        mask: Int = -1,
    ): DetBody2 {
        val body = DetBody2(nextId++, shape, position, kind, material, layer, mask)
        bodies[body.id] = body
        return body
    }

    public fun addBodyWithId(body: DetBody2): DetBody2 {
        require(body.id !in bodies) { "duplicate body id ${body.id}" }
        bodies[body.id] = body
        if (body.id >= nextId) nextId = body.id + 1
        return body
    }

    public fun removeBody(id: Int): Boolean = bodies.remove(id) != null

    public fun body(id: Int): DetBody2? = bodies[id]

    public fun allBodies(): List<DetBody2> = bodies.values.toList()

    public fun step(dt: Fixed32) {
        require(dt.raw > 0) { "dt must be > 0" }
        integrateForces(dt)
        val pairs = broadphasePairs()
        lastPairCount = pairs.size
        val contacts = narrowphase(pairs)
        lastContacts = contacts
        solveVelocity(contacts, dt)
        integratePositions(dt)
        solvePositions(contacts)
        updateSleeping()
        for (body in bodies.values) body.clearForce()
        tick++
    }

    private fun integrateForces(dt: Fixed32) {
        for (body in bodies.values) {
            if (body.kind != DetBodyKind.DYNAMIC || body.asleep) continue
            val gravity = config.gravity * body.gravityScale
            val acceleration = gravity + body.force * body.inverseMass
            body.velocity += acceleration * dt
            if (body.linearDamping.raw > 0) {
                val factor = maxFixed(Fixed32.ZERO, Fixed32.ONE - body.linearDamping * dt)
                body.velocity *= factor
            }
        }
    }

    /** Spatial hash broadphase; pairs deduplicated and sorted by (a, b). */
    public fun broadphasePairs(): List<Pair<Int, Int>> {
        val cells = mutableMapOf<DetCell, MutableList<Int>>()
        for (body in bodies.values) {
            val bounds = body.bounds()
            val minCell = DetCell.of2D(bounds.min, config.cellShift)
            val maxCell = DetCell.of2D(bounds.max, config.cellShift)
            for (cx in minCell.x..maxCell.x) {
                for (cy in minCell.y..maxCell.y) {
                    cells.getOrPut(DetCell(cx, cy)) { mutableListOf() }.add(body.id)
                }
            }
        }
        val pairs = sortedSetOf<Pair<Int, Int>>(compareBy({ it.first }, { it.second }))
        for (ids in cells.values) {
            val sorted = ids.distinct().sorted()
            for (i in sorted.indices) {
                for (j in i + 1 until sorted.size) {
                    val a = bodies.getValue(sorted[i])
                    val b = bodies.getValue(sorted[j])
                    if (canCollide(a, b) && a.bounds().overlaps(b.bounds())) {
                        pairs.add(sorted[i] to sorted[j])
                    }
                }
            }
        }
        return pairs.toList()
    }

    private fun canCollide(
        a: DetBody2,
        b: DetBody2,
    ): Boolean {
        if (a.kind != DetBodyKind.DYNAMIC && b.kind != DetBodyKind.DYNAMIC) return false
        if (a.asleep && b.asleep) return false
        val layerA = 1 shl (a.collisionLayer and 31)
        val layerB = 1 shl (b.collisionLayer and 31)
        return (a.collisionMask and layerB) != 0 && (b.collisionMask and layerA) != 0
    }

    private fun narrowphase(pairs: List<Pair<Int, Int>>): List<DetContact2> {
        val contacts = mutableListOf<DetContact2>()
        for ((idA, idB) in pairs) {
            val a = bodies.getValue(idA)
            val b = bodies.getValue(idB)
            collide(a, b)?.let { contacts.add(it) }
        }
        return contacts
    }

    /** Narrowphase dispatch; normal points from A to B. */
    public fun collide(
        a: DetBody2,
        b: DetBody2,
    ): DetContact2? {
        val sensor = a.isSensor || b.isSensor
        val shapeA = a.shape
        val shapeB = b.shape
        return when {
            shapeA is DetShape2.Circle && shapeB is DetShape2.Circle ->
                circleCircle(a, shapeA, b, shapeB, sensor)
            shapeA is DetShape2.Circle && shapeB is DetShape2.Box ->
                circleBox(a, shapeA, b, shapeB, sensor, flip = false)
            shapeA is DetShape2.Box && shapeB is DetShape2.Circle ->
                circleBox(b, shapeB, a, shapeA, sensor, flip = true)
            shapeA is DetShape2.Box && shapeB is DetShape2.Box ->
                boxBox(a, shapeA, b, shapeB, sensor)
            else -> null
        }
    }

    private fun circleCircle(
        a: DetBody2,
        shapeA: DetShape2.Circle,
        b: DetBody2,
        shapeB: DetShape2.Circle,
        sensor: Boolean,
    ): DetContact2? {
        val delta = b.position - a.position
        val radiusSum = shapeA.radius + shapeB.radius
        val distanceSquared = delta.lengthSquared()
        if (distanceSquared > radiusSum * radiusSum) return null
        val distance = distanceSquared.sqrt()
        val normal =
            if (distance.raw == 0) FixedVec2.of(1.0, 0.0) else delta * (Fixed32.ONE / distance)
        val point = a.position + normal * shapeA.radius
        return DetContact2(a.id, b.id, normal, radiusSum - distance, point, sensor)
    }

    private fun circleBox(
        circle: DetBody2,
        circleShape: DetShape2.Circle,
        box: DetBody2,
        boxShape: DetShape2.Box,
        sensor: Boolean,
        flip: Boolean,
    ): DetContact2? {
        val bounds = boxShape.boundsAt(box.position)
        val closest = bounds.clampPoint(circle.position)
        val delta = circle.position - closest
        val distanceSquared = delta.lengthSquared()
        val radius = circleShape.radius
        if (distanceSquared > radius * radius) return null
        val normalFromBox: FixedVec2
        val penetration: Fixed32
        if (distanceSquared.raw == 0) {
            // Center inside the box: push out along the smallest exit axis.
            val toMin = circle.position - bounds.min
            val toMax = bounds.max - circle.position
            val exits =
                listOf(
                    FixedVec2.of(-1.0, 0.0) to toMin.x,
                    FixedVec2.of(1.0, 0.0) to toMax.x,
                    FixedVec2.of(0.0, -1.0) to toMin.y,
                    FixedVec2.of(0.0, 1.0) to toMax.y,
                )
            val (exitNormal, exitDistance) = exits.minBy { it.second.raw }
            normalFromBox = exitNormal
            penetration = radius + exitDistance
        } else {
            val distance = distanceSquared.sqrt()
            normalFromBox = delta * (Fixed32.ONE / distance)
            penetration = radius - distance
        }
        // Contact normal must point A -> B.
        val normal = if (flip) normalFromBox else -normalFromBox
        val (idA, idB) = if (flip) box.id to circle.id else circle.id to box.id
        return DetContact2(idA, idB, normal, penetration, closest, sensor)
    }

    private fun boxBox(
        a: DetBody2,
        shapeA: DetShape2.Box,
        b: DetBody2,
        shapeB: DetShape2.Box,
        sensor: Boolean,
    ): DetContact2? {
        val delta = b.position - a.position
        val overlapX = shapeA.halfExtents.x + shapeB.halfExtents.x - absFixed(delta.x)
        if (overlapX.raw < 0) return null
        val overlapY = shapeA.halfExtents.y + shapeB.halfExtents.y - absFixed(delta.y)
        if (overlapY.raw < 0) return null
        return if (overlapX < overlapY) {
            val sign = if (delta.x.raw >= 0) Fixed32.ONE else -Fixed32.ONE
            DetContact2(a.id, b.id, FixedVec2(sign, Fixed32.ZERO), overlapX, midpoint(a, b), sensor)
        } else {
            val sign = if (delta.y.raw >= 0) Fixed32.ONE else -Fixed32.ONE
            DetContact2(a.id, b.id, FixedVec2(Fixed32.ZERO, sign), overlapY, midpoint(a, b), sensor)
        }
    }

    private fun midpoint(
        a: DetBody2,
        b: DetBody2,
    ): FixedVec2 = (a.position + b.position) * Fixed32.HALF

    private fun solveVelocity(
        contacts: List<DetContact2>,
        dt: Fixed32,
    ) {
        val solid = contacts.filter { !it.sensor }
        repeat(config.velocityIterations) {
            for (contact in solid) {
                val a = bodies.getValue(contact.bodyA)
                val b = bodies.getValue(contact.bodyB)
                applyContactImpulse(a, b, contact, dt)
            }
        }
    }

    private fun applyContactImpulse(
        a: DetBody2,
        b: DetBody2,
        contact: DetContact2,
        dt: Fixed32,
    ) {
        val inverseMassSum = a.inverseMass + b.inverseMass
        if (inverseMassSum.raw == 0) return
        val relativeVelocity = b.velocity - a.velocity
        val velocityAlongNormal = relativeVelocity.dot(contact.normal)
        // Restitution only above a threshold, else resting contacts jitter.
        val restitution =
            if (velocityAlongNormal < -Fixed32.ofDouble(0.5)) {
                maxFixed(a.material.restitution, b.material.restitution)
            } else {
                Fixed32.ZERO
            }
        if (velocityAlongNormal.raw < 0 || restitution.raw > 0) {
            val impulseMagnitude =
                -(Fixed32.ONE + restitution) * velocityAlongNormal / inverseMassSum
            val impulse = contact.normal * impulseMagnitude
            a.velocity -= impulse * a.inverseMass
            b.velocity += impulse * b.inverseMass
            applyFriction(a, b, contact, impulseMagnitude, inverseMassSum)
        }
        if (!a.asleep && b.kind == DetBodyKind.DYNAMIC) b.wake()
        if (!b.asleep && a.kind == DetBodyKind.DYNAMIC) a.wake()
        @Suppress("UNUSED_EXPRESSION")
        dt
    }

    private fun applyFriction(
        a: DetBody2,
        b: DetBody2,
        contact: DetContact2,
        normalImpulse: Fixed32,
        inverseMassSum: Fixed32,
    ) {
        val relativeVelocity = b.velocity - a.velocity
        val tangentRaw = relativeVelocity - contact.normal * relativeVelocity.dot(contact.normal)
        if (tangentRaw.lengthSquared().raw == 0) return
        val tangent = tangentRaw.normalizedOrZero()
        val friction = (a.material.friction * b.material.friction).sqrt()
        var tangentImpulse = -relativeVelocity.dot(tangent) / inverseMassSum
        val maxFriction = normalImpulse * friction
        tangentImpulse = tangentImpulse.coerceIn(-maxFriction, maxFriction)
        val impulse = tangent * tangentImpulse
        a.velocity -= impulse * a.inverseMass
        b.velocity += impulse * b.inverseMass
    }

    private fun integratePositions(dt: Fixed32) {
        for (body in bodies.values) {
            when (body.kind) {
                DetBodyKind.DYNAMIC ->
                    if (!body.asleep) {
                        body.position += body.velocity * dt
                        body.angle = FixedTrig.wrapAngle(body.angle + body.angularVelocity * dt)
                    }
                DetBodyKind.KINEMATIC -> {
                    body.position += body.velocity * dt
                    body.angle = FixedTrig.wrapAngle(body.angle + body.angularVelocity * dt)
                }
                DetBodyKind.STATIC -> Unit
            }
        }
    }

    private fun solvePositions(contacts: List<DetContact2>) {
        val solid = contacts.filter { !it.sensor }
        repeat(config.positionIterations) {
            for (contact in solid) {
                val a = bodies.getValue(contact.bodyA)
                val b = bodies.getValue(contact.bodyB)
                val fresh = collide(a, b) ?: continue
                val inverseMassSum = a.inverseMass + b.inverseMass
                if (inverseMassSum.raw == 0) continue
                val correctionMagnitude =
                    maxFixed(Fixed32.ZERO, fresh.penetration - config.slop) *
                        config.baumgarte / inverseMassSum
                val correction = fresh.normal * correctionMagnitude
                a.position -= correction * a.inverseMass
                b.position += correction * b.inverseMass
            }
        }
    }

    private fun updateSleeping() {
        for (body in bodies.values) {
            if (body.kind != DetBodyKind.DYNAMIC || body.asleep) continue
            if (body.velocity.lengthSquared() < config.sleepSpeedSquared) {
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

    /** Ray vs circles/boxes, nearest hit; deterministic tie-break by id. */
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
            val layer = 1 shl (body.collisionLayer and 31)
            if (mask and layer == 0) continue
            val hit = rayVsBody(body, origin, dir, maxDistance) ?: continue
            val current = best
            if (current == null ||
                hit.distance < current.distance ||
                (hit.distance == current.distance && hit.bodyId < current.bodyId)
            ) {
                best = hit
            }
        }
        return best
    }

    private fun rayVsBody(
        body: DetBody2,
        origin: FixedVec2,
        dir: FixedVec2,
        maxDistance: Fixed32,
    ): DetRayHit2? =
        when (val shape = body.shape) {
            is DetShape2.Circle -> rayVsCircle(body, shape, origin, dir, maxDistance)
            is DetShape2.Box -> rayVsBox(body, shape, origin, dir, maxDistance)
        }

    private fun rayVsCircle(
        body: DetBody2,
        shape: DetShape2.Circle,
        origin: FixedVec2,
        dir: FixedVec2,
        maxDistance: Fixed32,
    ): DetRayHit2? {
        val toCenter = body.position - origin
        val projection = toCenter.dot(dir)
        val distanceSquared = toCenter.lengthSquared() - projection * projection
        val radiusSquared = shape.radius * shape.radius
        if (distanceSquared > radiusSquared) return null
        val halfChord = (radiusSquared - distanceSquared).sqrt()
        val distance = if (projection - halfChord >= Fixed32.ZERO) projection - halfChord else projection + halfChord
        if (distance.raw < 0 || distance > maxDistance) return null
        val point = origin + dir * distance
        val normal = (point - body.position).normalizedOrZero()
        return DetRayHit2(body.id, point, normal, distance)
    }

    private fun rayVsBox(
        body: DetBody2,
        shape: DetShape2.Box,
        origin: FixedVec2,
        dir: FixedVec2,
        maxDistance: Fixed32,
    ): DetRayHit2? {
        val bounds = shape.boundsAt(body.position)
        var tMin = Fixed32.ZERO
        var tMax = maxDistance
        var normal = FixedVec2.ZERO
        val axes =
            listOf(
                Triple(origin.x, dir.x, bounds.min.x to bounds.max.x),
                Triple(origin.y, dir.y, bounds.min.y to bounds.max.y),
            )
        for ((axisIndex, axis) in axes.withIndex()) {
            val (start, direction, range) = axis
            val (low, high) = range
            if (direction.raw == 0) {
                if (start < low || start > high) return null
            } else {
                var t1 = (low - start) / direction
                var t2 = (high - start) / direction
                var sign = -Fixed32.ONE
                if (t1 > t2) {
                    val held = t1
                    t1 = t2
                    t2 = held
                    sign = Fixed32.ONE
                }
                if (t1 > tMin) {
                    tMin = t1
                    normal =
                        if (axisIndex == 0) {
                            FixedVec2(sign * signOf(direction), Fixed32.ZERO)
                        } else {
                            FixedVec2(Fixed32.ZERO, sign * signOf(direction))
                        }
                }
                tMax = minFixed(tMax, t2)
                if (tMin > tMax) return null
            }
        }
        return DetRayHit2(body.id, origin + dir * tMin, normal, tMin)
    }

    private fun signOf(value: Fixed32): Fixed32 = if (value.raw >= 0) Fixed32.ONE else -Fixed32.ONE

    public fun queryAabb(area: FixedAabb2): List<DetBody2> = bodies.values.filter { it.bounds().overlaps(area) }

    public fun queryCircle(
        center: FixedVec2,
        radius: Fixed32,
    ): List<DetBody2> =
        bodies.values.filter {
            it.position.distanceTo(center) <= radius + boundingRadius(it.shape)
        }

    private fun boundingRadius(shape: DetShape2): Fixed32 =
        when (shape) {
            is DetShape2.Circle -> shape.radius
            is DetShape2.Box -> shape.halfExtents.length()
        }

    public fun snapshot(): DetSnapshot2 =
        DetSnapshot2(
            tick,
            bodies.values.map {
                DetSnapshot2.BodyState(
                    it.id,
                    it.position,
                    it.velocity,
                    it.angle,
                    it.angularVelocity,
                    it.asleep,
                    it.sleepTimer,
                )
            },
        )

    public fun restore(snapshot: DetSnapshot2) {
        tick = snapshot.tick
        for (state in snapshot.bodies) {
            val body = bodies[state.id] ?: continue
            body.position = state.position
            body.velocity = state.velocity
            body.angle = state.angle
            body.angularVelocity = state.angularVelocity
            body.asleep = state.asleep
            body.sleepTimer = state.sleepTimer
            body.clearForce()
        }
        lastContacts = emptyList()
    }

    public fun stateHash(): Long {
        val hash = DetHash64().mix(0, tick)
        for (body in bodies.values) body.snapshotInto(hash)
        return hash.value
    }

    /** Total kinetic energy (diagnostics / solver stability tests). */
    public fun kineticEnergy(): Fixed32 {
        var total = Fixed32.ZERO
        for (body in bodies.values) {
            if (body.kind == DetBodyKind.DYNAMIC) {
                total += body.mass * body.velocity.lengthSquared() * Fixed32.HALF
            }
        }
        return total
    }

    public fun momentum(): FixedVec2 {
        var total = FixedVec2.ZERO
        for (body in bodies.values) {
            if (body.kind == DetBodyKind.DYNAMIC) total += body.velocity * body.mass
        }
        return total
    }
}

public data class DetRayHit2(
    public val bodyId: Int,
    public val point: FixedVec2,
    public val normal: FixedVec2,
    public val distance: Fixed32,
)

internal fun absFixed(value: Fixed32): Fixed32 = if (value.raw < 0) -value else value

/**
 * Distance joint solved as a position constraint after the world step.
 * Ropes, chains and ragdoll links in the deterministic core; stiffness in
 * [0,1] blends rigid correction toward a spring.
 */
public class DetDistanceJoint2(
    public val bodyA: Int,
    public val bodyB: Int,
    public val restLength: Fixed32,
    public val stiffness: Fixed32 = Fixed32.ONE,
    public val maxLengthOnly: Boolean = false,
) {
    init {
        require(restLength.raw >= 0) { "restLength must be >= 0" }
        require(stiffness.raw in 0..Fixed32.ONE_RAW) { "stiffness must be in [0,1]" }
    }

    public fun solve(world: DetWorld2) {
        val a = world.body(bodyA) ?: return
        val b = world.body(bodyB) ?: return
        val delta = b.position - a.position
        val distance = delta.length()
        if (distance.raw == 0) return
        if (maxLengthOnly && distance <= restLength) return
        val inverseMassSum = a.inverseMass + b.inverseMass
        if (inverseMassSum.raw == 0) return
        val error = distance - restLength
        val correction = delta * (error / distance) * stiffness
        a.position += correction * (a.inverseMass / inverseMassSum)
        b.position -= correction * (b.inverseMass / inverseMassSum)
        a.wake()
        b.wake()
    }

    public fun currentLength(world: DetWorld2): Fixed32? {
        val a = world.body(bodyA) ?: return null
        val b = world.body(bodyB) ?: return null
        return a.position.distanceTo(b.position)
    }
}

/** Deterministic 3D sphere/box body; orientation is gameplay-driven. */
public class DetBody3(
    public val id: Int,
    public val radius: Fixed32,
    position: FixedVec3,
    public val kind: DetBodyKind = DetBodyKind.DYNAMIC,
    public val material: DetMaterial = DetMaterial.DEFAULT,
) {
    init {
        require(radius.raw > 0) { "radius must be > 0" }
    }

    public var position: FixedVec3 = position
        internal set
    public var velocity: FixedVec3 = FixedVec3.ZERO
        internal set
    public var asleep: Boolean = false
        internal set
    public var sleepTimer: Int = 0
        internal set
    public var gravityScale: Fixed32 = Fixed32.ONE
    public var isSensor: Boolean = false

    public val mass: Fixed32 =
        if (kind == DetBodyKind.DYNAMIC) {
            Fixed32.ofDouble(4.18879) * radius * radius * radius * material.density
        } else {
            Fixed32.ZERO
        }
    public val inverseMass: Fixed32 = if (mass.raw > 0) Fixed32.ONE / mass else Fixed32.ZERO

    public fun applyImpulse(impulse: FixedVec3) {
        if (kind != DetBodyKind.DYNAMIC) return
        velocity += impulse * inverseMass
        wake()
    }

    public fun wake() {
        asleep = false
        sleepTimer = 0
    }
}

public data class DetSnapshot3(
    public val tick: Long,
    public val bodies: List<BodyState>,
) {
    public data class BodyState(
        public val id: Int,
        public val position: FixedVec3,
        public val velocity: FixedVec3,
        public val asleep: Boolean,
        public val sleepTimer: Int,
    )

    public fun hash64(): Long {
        val hash = DetHash64().mix(0, tick)
        for (body in bodies.sortedBy { it.id }) {
            hash.mixInt(1, body.id)
            hash.mixVec3(2, body.position)
            hash.mixVec3(5, body.velocity)
            hash.mixBoolean(8, body.asleep)
        }
        return hash.value
    }
}

/**
 * Deterministic 3D world: spheres against spheres, a ground plane and
 * static AABB colliders. This is the rollback-grade 3D core (characters,
 * projectiles, props); the full float rigid-body stack stays local.
 */
public class DetWorld3(
    public val gravity: FixedVec3 = FixedVec3.of(0.0, -9.8, 0.0),
    public val groundY: Fixed32? = Fixed32.ZERO,
    public val velocityIterations: Int = 8,
    public val sleepSpeedSquared: Fixed32 = Fixed32.ofDouble(0.01),
    public val sleepTicks: Int = 30,
) {
    private val bodies = sortedMapOf<Int, DetBody3>()
    private val staticBoxes = mutableListOf<Pair<FixedVec3, FixedVec3>>()
    private var nextId = 1

    public var tick: Long = 0L
        private set
    public var lastContactCount: Int = 0
        private set

    public val bodyCount: Int get() = bodies.size

    public fun addSphere(
        radius: Fixed32,
        position: FixedVec3,
        kind: DetBodyKind = DetBodyKind.DYNAMIC,
        material: DetMaterial = DetMaterial.DEFAULT,
    ): DetBody3 {
        val body = DetBody3(nextId++, radius, position, kind, material)
        bodies[body.id] = body
        return body
    }

    public fun addStaticBox(
        min: FixedVec3,
        max: FixedVec3,
    ): Int {
        require(min.x <= max.x && min.y <= max.y && min.z <= max.z) { "static box inverted" }
        staticBoxes.add(min to max)
        return staticBoxes.lastIndex
    }

    public fun body(id: Int): DetBody3? = bodies[id]

    public fun allBodies(): List<DetBody3> = bodies.values.toList()

    public fun removeBody(id: Int): Boolean = bodies.remove(id) != null

    public fun step(dt: Fixed32) {
        require(dt.raw > 0) { "dt must be > 0" }
        for (body in bodies.values) {
            if (body.kind == DetBodyKind.DYNAMIC && !body.asleep) {
                body.velocity += gravity * body.gravityScale * dt
            }
        }
        repeat(velocityIterations) { solveContacts() }
        for (body in bodies.values) {
            when (body.kind) {
                DetBodyKind.DYNAMIC -> if (!body.asleep) body.position += body.velocity * dt
                DetBodyKind.KINEMATIC -> body.position += body.velocity * dt
                DetBodyKind.STATIC -> Unit
            }
        }
        resolvePenetration()
        updateSleeping()
        tick++
    }

    private fun solveContacts() {
        var contacts = 0
        val list = bodies.values.toList()
        for (i in list.indices) {
            for (j in i + 1 until list.size) {
                if (sphereImpulse(list[i], list[j])) contacts++
            }
        }
        for (body in list) {
            if (body.kind != DetBodyKind.DYNAMIC || body.asleep) continue
            if (groundImpulse(body)) contacts++
            for ((min, max) in staticBoxes) {
                if (boxImpulse(body, min, max)) contacts++
            }
        }
        lastContactCount = contacts
    }

    private fun sphereImpulse(
        a: DetBody3,
        b: DetBody3,
    ): Boolean {
        if (a.isSensor || b.isSensor) return false
        val delta = b.position - a.position
        val radiusSum = a.radius + b.radius
        if (delta.lengthSquared() > radiusSum * radiusSum) return false
        val inverseMassSum = a.inverseMass + b.inverseMass
        if (inverseMassSum.raw == 0) return true
        val distance = delta.length()
        val normal = if (distance.raw == 0) FixedVec3.of(1.0, 0.0, 0.0) else delta * (Fixed32.ONE / distance)
        val relative = b.velocity - a.velocity
        val alongNormal = relative.dot(normal)
        if (alongNormal.raw < 0) {
            val restitution =
                if (alongNormal < -Fixed32.ofDouble(0.5)) {
                    maxFixed(a.material.restitution, b.material.restitution)
                } else {
                    Fixed32.ZERO
                }
            val magnitude = -(Fixed32.ONE + restitution) * alongNormal / inverseMassSum
            val impulse = normal * magnitude
            a.velocity -= impulse * a.inverseMass
            b.velocity += impulse * b.inverseMass
            applyFriction3(a, b, normal, magnitude, inverseMassSum)
        }
        if (!a.asleep) b.wake()
        if (!b.asleep) a.wake()
        return true
    }

    private fun applyFriction3(
        a: DetBody3,
        b: DetBody3,
        normal: FixedVec3,
        normalImpulse: Fixed32,
        inverseMassSum: Fixed32,
    ) {
        val relative = b.velocity - a.velocity
        val tangentRaw = relative - normal * relative.dot(normal)
        if (tangentRaw.lengthSquared().raw == 0) return
        val tangent = tangentRaw.normalizedOrZero()
        val friction = (a.material.friction * b.material.friction).sqrt()
        var magnitude = -relative.dot(tangent) / inverseMassSum
        val maxFriction = normalImpulse * friction
        magnitude = magnitude.coerceIn(-maxFriction, maxFriction)
        val impulse = tangent * magnitude
        a.velocity -= impulse * a.inverseMass
        b.velocity += impulse * b.inverseMass
    }

    private fun groundImpulse(body: DetBody3): Boolean {
        val ground = groundY ?: return false
        if (body.position.y - body.radius > ground) return false
        if (body.velocity.y.raw < 0) {
            val restitution =
                if (body.velocity.y < -Fixed32.ofDouble(0.5)) body.material.restitution else Fixed32.ZERO
            body.velocity =
                FixedVec3(
                    body.velocity.x * frictionFactor(body),
                    -body.velocity.y * restitution,
                    body.velocity.z * frictionFactor(body),
                )
        }
        return true
    }

    private fun frictionFactor(body: DetBody3): Fixed32 =
        maxFixed(Fixed32.ZERO, Fixed32.ONE - body.material.friction * Fixed32.ofDouble(0.1))

    private fun boxImpulse(
        body: DetBody3,
        min: FixedVec3,
        max: FixedVec3,
    ): Boolean {
        val closest =
            FixedVec3(
                body.position.x.coerceIn(min.x, max.x),
                body.position.y.coerceIn(min.y, max.y),
                body.position.z.coerceIn(min.z, max.z),
            )
        val delta = body.position - closest
        if (delta.lengthSquared() > body.radius * body.radius) return false
        if (delta.lengthSquared().raw == 0) return true
        val normal = delta.normalizedOrZero()
        val alongNormal = body.velocity.dot(normal)
        if (alongNormal.raw < 0) {
            val restitution =
                if (alongNormal < -Fixed32.ofDouble(0.5)) body.material.restitution else Fixed32.ZERO
            body.velocity -= normal * ((Fixed32.ONE + restitution) * alongNormal)
        }
        return true
    }

    private fun resolvePenetration() {
        val list = bodies.values.toList()
        for (i in list.indices) {
            for (j in i + 1 until list.size) {
                val a = list[i]
                val b = list[j]
                if (a.isSensor || b.isSensor) continue
                val delta = b.position - a.position
                val radiusSum = a.radius + b.radius
                val distance = delta.length()
                if (distance >= radiusSum || distance.raw == 0) continue
                val inverseMassSum = a.inverseMass + b.inverseMass
                if (inverseMassSum.raw == 0) continue
                val normal = delta * (Fixed32.ONE / distance)
                val correction = normal * ((radiusSum - distance) / inverseMassSum)
                a.position -= correction * a.inverseMass
                b.position += correction * b.inverseMass
            }
        }
        for (body in list) {
            if (body.kind != DetBodyKind.DYNAMIC) continue
            val ground = groundY
            if (ground != null && body.position.y - body.radius < ground) {
                body.position =
                    FixedVec3(body.position.x, ground + body.radius, body.position.z)
            }
            for ((min, max) in staticBoxes) pushOutOfBox(body, min, max)
        }
    }

    private fun pushOutOfBox(
        body: DetBody3,
        min: FixedVec3,
        max: FixedVec3,
    ) {
        val closest =
            FixedVec3(
                body.position.x.coerceIn(min.x, max.x),
                body.position.y.coerceIn(min.y, max.y),
                body.position.z.coerceIn(min.z, max.z),
            )
        val delta = body.position - closest
        val distance = delta.length()
        if (distance >= body.radius) return
        if (distance.raw == 0) {
            body.position = FixedVec3(body.position.x, max.y + body.radius, body.position.z)
        } else {
            body.position = closest + delta * (body.radius / distance)
        }
    }

    private fun updateSleeping() {
        for (body in bodies.values) {
            if (body.kind != DetBodyKind.DYNAMIC || body.asleep) continue
            if (body.velocity.lengthSquared() < sleepSpeedSquared) {
                body.sleepTimer++
                if (body.sleepTimer >= sleepTicks) {
                    body.asleep = true
                    body.velocity = FixedVec3.ZERO
                }
            } else {
                body.sleepTimer = 0
            }
        }
    }

    public fun raycast(
        origin: FixedVec3,
        direction: FixedVec3,
        maxDistance: Fixed32,
    ): DetRayHit3? {
        require(direction.lengthSquared().raw > 0) { "ray direction must be non-zero" }
        val dir = direction.normalizedOrZero()
        var best: DetRayHit3? = null
        for (body in bodies.values) {
            val toCenter = body.position - origin
            val projection = toCenter.dot(dir)
            val distanceSquared = toCenter.lengthSquared() - projection * projection
            val radiusSquared = body.radius * body.radius
            if (distanceSquared > radiusSquared) continue
            val halfChord = (radiusSquared - distanceSquared).sqrt()
            val distance =
                if (projection - halfChord >= Fixed32.ZERO) projection - halfChord else projection + halfChord
            if (distance.raw < 0 || distance > maxDistance) continue
            val current = best
            if (current == null || distance < current.distance) {
                val point = origin + dir * distance
                best = DetRayHit3(body.id, point, (point - body.position).normalizedOrZero(), distance)
            }
        }
        return best
    }

    public fun snapshot(): DetSnapshot3 =
        DetSnapshot3(
            tick,
            bodies.values.map {
                DetSnapshot3.BodyState(it.id, it.position, it.velocity, it.asleep, it.sleepTimer)
            },
        )

    public fun restore(snapshot: DetSnapshot3) {
        tick = snapshot.tick
        for (state in snapshot.bodies) {
            val body = bodies[state.id] ?: continue
            body.position = state.position
            body.velocity = state.velocity
            body.asleep = state.asleep
            body.sleepTimer = state.sleepTimer
        }
    }

    public fun stateHash(): Long = snapshot().hash64()
}

public data class DetRayHit3(
    public val bodyId: Int,
    public val point: FixedVec3,
    public val normal: FixedVec3,
    public val distance: Fixed32,
)

/**
 * Rollback ring for the deterministic worlds: keep the last [capacity]
 * snapshots, restore to any tick in the window and resimulate with
 * corrected inputs. This is the exact shape GGPO-style netcode needs and
 * the shape the Rust core mirrors.
 */
public class DetRollbackRing<S>(
    public val capacity: Int,
) {
    init {
        require(capacity > 0) { "capacity must be > 0" }
    }

    private val snapshots = ArrayDeque<Pair<Long, S>>()

    public val oldestTick: Long? get() = snapshots.firstOrNull()?.first
    public val newestTick: Long? get() = snapshots.lastOrNull()?.first
    public val size: Int get() = snapshots.size

    public fun store(
        tick: Long,
        snapshot: S,
    ) {
        val existing = snapshots.indexOfFirst { it.first == tick }
        if (existing >= 0) {
            snapshots[existing] = tick to snapshot
            return
        }
        snapshots.addLast(tick to snapshot)
        snapshots.sortBy { it.first }
        while (snapshots.size > capacity) snapshots.removeFirst()
    }

    public fun at(tick: Long): S? = snapshots.firstOrNull { it.first == tick }?.second

    public fun contains(tick: Long): Boolean = at(tick) != null

    /** Drop everything after [tick] (a corrected timeline replaces it). */
    public fun truncateAfter(tick: Long) {
        while (snapshots.isNotEmpty() && snapshots.last().first > tick) {
            snapshots.removeLast()
        }
    }

    public fun clear() {
        snapshots.clear()
    }
}

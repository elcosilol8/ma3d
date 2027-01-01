package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Continuous collision detection for the 3D world: analytic times of impact
 * for swept spheres, speculative contacts for the discrete solver, and a
 * stepper wrapper that keeps bullet-speed bodies from tunnelling through
 * thin statics.
 *
 * The discrete [PhysicsWorld] resolves penetration after the fact, which is
 * correct until a body moves further than its own radius in one step. This
 * layer runs before the step: fast spheres are swept along their predicted
 * displacement, stopped at the earliest impact, reflected with the combined
 * material response, and re-swept for the remaining fraction of the step
 * (up to [CcdConfig.maxImpactsPerStep] impacts). Everything is processed in
 * ascending body id / static index order, so the result is deterministic
 * and replay-safe.
 */

public data class ToiHit3D(
    /** Fraction of the displacement at first touch, in [0, 1]. */
    public val fraction: Float,
    /** Unit surface normal pointing back toward the moving shape. */
    public val normal: Vec3,
    public val point: Vec3,
    /** Approach speed along the normal at impact (>= 0). */
    public val impactSpeed: Float,
)

public data class CcdConfig(
    /** Bodies moving less than this fraction of their radius skip CCD. */
    public val displacementThreshold: Float = 0.5f,
    public val maxImpactsPerStep: Int = 4,
    public val restitutionThreshold: Float = 1f,
    /** Skin kept between the swept body and the surface at impact. */
    public val skin: Float = 0.001f,
) {
    init {
        require(displacementThreshold > 0f) { "displacementThreshold must be > 0" }
        require(maxImpactsPerStep >= 1) { "maxImpactsPerStep must be >= 1" }
        require(skin >= 0f) { "skin must be >= 0" }
    }
}

public data class CcdImpact(
    public val bodyId: Int,
    public val staticIndex: Int,
    /** Other dynamic body involved, or -1 for a static. */
    public val otherBodyId: Int,
    public val fraction: Float,
    public val normal: Vec3,
    public val point: Vec3,
    public val impactSpeed: Float,
)

public data class CcdStepReport(
    public val impacts: List<CcdImpact>,
    public val bodiesSwept: Int,
    /** True when a body exhausted its impact budget (still moving fast). */
    public val budgetExhausted: Boolean,
)

/**
 * A contact predicted before penetration: the pair will touch within the
 * step. Speculative contacts let a solver apply the normal impulse early
 * (with a separation bias) instead of correcting deep penetration later.
 */
public data class SpeculativeContact(
    public val bodyA: Int,
    public val bodyB: Int,
    public val normal: Vec3,
    /** Current gap between surfaces (> 0 while separated). */
    public val gap: Float,
    /** Closing speed along the normal (> 0 when approaching). */
    public val closingSpeed: Float,
    /** Fraction of the step at which the gap closes, in [0, 1]. */
    public val timeOfImpactFraction: Float,
)

public object ContinuousCollision {
    /** Swept sphere vs plane (plane normal points out of the solid). */
    public fun spherePlaneToi(
        origin: Vec3,
        displacement: Vec3,
        radius: Float,
        plane: Plane,
    ): ToiHit3D? {
        val startDistance = plane.signedDistance(origin) - radius
        if (startDistance <= 0f) return null
        val approach = displacement.dot(plane.normal)
        if (approach >= -1e-12f) return null
        val fraction = -startDistance / approach
        if (fraction !in 0f..1f) return null
        val centre = origin + displacement * fraction
        val point = centre - plane.normal * radius
        return ToiHit3D(fraction, plane.normal, point, -approach)
    }

    /** Swept sphere vs static sphere. */
    public fun sphereSphereToi(
        origin: Vec3,
        displacement: Vec3,
        radius: Float,
        centre: Vec3,
        otherRadius: Float,
    ): ToiHit3D? {
        val combined = radius + otherRadius
        val relative = origin - centre
        val a = displacement.lengthSquared()
        if (a < 1e-12f) return null
        val b = 2f * relative.dot(displacement)
        val c = relative.lengthSquared() - combined * combined
        if (c <= 0f) return null
        val discriminant = b * b - 4f * a * c
        if (discriminant < 0f) return null
        val fraction = (-b - sqrt(discriminant)) / (2f * a)
        if (fraction !in 0f..1f) return null
        val centreAtHit = origin + displacement * fraction
        val normal = (centreAtHit - centre).normalized()
        return ToiHit3D(
            fraction,
            normal,
            centre + normal * otherRadius,
            max(0f, -displacement.dot(normal)),
        )
    }

    /**
     * Swept sphere vs sphere where both move: solves in the relative frame.
     * [displacement] and [otherDisplacement] are per-step movements.
     */
    public fun movingSphereToi(
        origin: Vec3,
        displacement: Vec3,
        radius: Float,
        otherOrigin: Vec3,
        otherDisplacement: Vec3,
        otherRadius: Float,
    ): ToiHit3D? = sphereSphereToi(origin, displacement - otherDisplacement, radius, otherOrigin, otherRadius)

    /** Swept sphere vs AABB (Minkowski-expanded slab test). */
    public fun sphereAabbToi(
        origin: Vec3,
        displacement: Vec3,
        radius: Float,
        aabb: Aabb,
    ): ToiHit3D? {
        val expanded = aabb.expanded(radius)
        if (expanded.contains(origin)) return null
        val slab = slabIntersect3(origin, displacement, expanded) ?: return null
        if (slab.first !in 0f..1f) return null
        val centre = origin + displacement * slab.first
        val point = aabb.closestPoint(centre)
        return ToiHit3D(
            slab.first,
            slab.second,
            point,
            max(0f, -displacement.dot(slab.second)),
        )
    }

    /** Swept AABB vs AABB in the relative frame (both may move). */
    public fun aabbAabbToi(
        a: Aabb,
        displacementA: Vec3,
        b: Aabb,
        displacementB: Vec3,
    ): ToiHit3D? {
        val relative = displacementA - displacementB
        val expanded =
            Aabb(
                b.min - a.halfExtents(),
                b.max + a.halfExtents(),
            )
        val origin = a.center()
        if (expanded.contains(origin)) return null
        val slab = slabIntersect3(origin, relative, expanded) ?: return null
        if (slab.first !in 0f..1f) return null
        val centre = origin + relative * slab.first
        return ToiHit3D(
            slab.first,
            slab.second,
            b.closestPoint(centre),
            max(0f, -relative.dot(slab.second)),
        )
    }

    /**
     * Swept sphere vs capsule via conservative advancement over the exact
     * point-segment distance oracle. Converges in a handful of iterations
     * for game speeds and never overshoots into the capsule.
     */
    public fun sphereCapsuleToi(
        origin: Vec3,
        displacement: Vec3,
        radius: Float,
        capsule: Capsule,
        tolerance: Float = 0.0005f,
        maxIterations: Int = 24,
    ): ToiHit3D? {
        val combined = radius + capsule.radius
        val speed = displacement.length()
        if (speed < 1e-12f) return null

        fun gapAt(fraction: Float): Float {
            val centre = origin + displacement * fraction
            val closest = Geom.closestPointOnSegment(centre, capsule.start, capsule.end)
            return centre.distanceTo(closest) - combined
        }
        if (gapAt(0f) <= 0f) return null
        var fraction = 0f
        repeat(maxIterations) {
            val gap = gapAt(fraction)
            if (gap <= tolerance) {
                val centre = origin + displacement * fraction
                val closest = Geom.closestPointOnSegment(centre, capsule.start, capsule.end)
                val delta = centre - closest
                val normal =
                    if (delta.lengthSquared() > 1e-12f) delta.normalized() else Vec3.UP
                return ToiHit3D(
                    fraction,
                    normal,
                    closest + normal * capsule.radius,
                    max(0f, -displacement.dot(normal)),
                )
            }
            fraction += gap / speed
            if (fraction > 1f) return null
        }
        return null
    }

    private fun slabIntersect3(
        origin: Vec3,
        displacement: Vec3,
        box: Aabb,
    ): Pair<Float, Vec3>? {
        var tMin = Float.NEGATIVE_INFINITY
        var tMax = Float.POSITIVE_INFINITY
        var normal = Vec3.ZERO
        val origins = floatArrayOf(origin.x, origin.y, origin.z)
        val displacements = floatArrayOf(displacement.x, displacement.y, displacement.z)
        val mins = floatArrayOf(box.min.x, box.min.y, box.min.z)
        val maxs = floatArrayOf(box.max.x, box.max.y, box.max.z)
        for (axis in 0..2) {
            if (abs(displacements[axis]) < 1e-12f) {
                if (origins[axis] < mins[axis] || origins[axis] > maxs[axis]) return null
            } else {
                var t1 = (mins[axis] - origins[axis]) / displacements[axis]
                var t2 = (maxs[axis] - origins[axis]) / displacements[axis]
                var sign = -1f
                if (t1 > t2) {
                    val tmp = t1
                    t1 = t2
                    t2 = tmp
                    sign = 1f
                }
                if (t1 > tMin) {
                    tMin = t1
                    normal =
                        when (axis) {
                            0 -> Vec3(sign, 0f, 0f)
                            1 -> Vec3(0f, sign, 0f)
                            else -> Vec3(0f, 0f, sign)
                        }
                }
                tMax = min(tMax, t2)
                if (tMin > tMax) return null
            }
        }
        if (tMax < 0f) return null
        return tMin to normal
    }

    /**
     * How many substeps a discrete solver needs so [body] never moves more
     * than [fractionOfRadius] of its radius per substep. 1 = no substepping.
     */
    public fun recommendedSubsteps(
        speed: Float,
        radius: Float,
        dt: Float,
        fractionOfRadius: Float = 0.5f,
        maxSubsteps: Int = 64,
    ): Int {
        require(radius > 0f && dt > 0f && fractionOfRadius > 0f) { "radius/dt/fraction must be > 0" }
        val displacement = speed * dt
        val allowed = radius * fractionOfRadius
        if (displacement <= allowed) return 1
        return min(maxSubsteps, (displacement / allowed).toInt() + 1)
    }

    /** True when a body at [speed] can cross a wall of [thickness] in one step. */
    public fun canTunnel(
        speed: Float,
        radius: Float,
        thickness: Float,
        dt: Float,
    ): Boolean = speed * dt > thickness + 2f * radius

    /**
     * Speculative contacts between dynamic spheres and statics/other spheres
     * that will touch within [dt], sorted by impact fraction then ids.
     */
    public fun speculativeContacts(
        world: PhysicsWorld,
        dt: Float,
    ): List<SpeculativeContact> {
        require(dt > 0f) { "dt must be > 0" }
        val bodies = world.bodies().filter { it.shapeKind == BodyShapeKind.SPHERE }
        val result = mutableListOf<SpeculativeContact>()
        for (body in bodies) {
            if (body.inverseMass == 0f) continue
            val displacement = body.velocity * dt
            for ((staticIndex, static) in world.staticColliders().withIndex()) {
                val hit = sweepAgainstStatic(body, displacement, static) ?: continue
                val gap = gapToStatic(body, static)
                result.add(
                    SpeculativeContact(
                        bodyA = body.id,
                        bodyB = -1 - staticIndex,
                        normal = hit.normal,
                        gap = max(0f, gap),
                        closingSpeed = hit.impactSpeed / dt,
                        timeOfImpactFraction = hit.fraction,
                    ),
                )
            }
            for (other in bodies) {
                if (other.id <= body.id) continue
                val hit =
                    movingSphereToi(
                        body.position,
                        displacement,
                        body.radius,
                        other.position,
                        other.velocity * dt,
                        other.radius,
                    ) ?: continue
                val gap =
                    body.position.distanceTo(other.position) - body.radius - other.radius
                result.add(
                    SpeculativeContact(
                        bodyA = body.id,
                        bodyB = other.id,
                        normal = hit.normal,
                        gap = max(0f, gap),
                        closingSpeed = hit.impactSpeed / dt,
                        timeOfImpactFraction = hit.fraction,
                    ),
                )
            }
        }
        return result.sortedWith(
            compareBy({ it.timeOfImpactFraction }, { it.bodyA }, { it.bodyB }),
        )
    }

    private fun sweepAgainstStatic(
        body: RigidBody,
        displacement: Vec3,
        static: StaticCollider,
    ): ToiHit3D? =
        when (static) {
            is StaticPlane ->
                spherePlaneToi(body.position, displacement, body.radius, static.plane)
            is StaticBox ->
                sphereAabbToi(body.position, displacement, body.radius, static.aabb)
        }

    private fun gapToStatic(
        body: RigidBody,
        static: StaticCollider,
    ): Float =
        when (static) {
            is StaticPlane -> static.plane.signedDistance(body.position) - body.radius
            is StaticBox ->
                body.position.distanceTo(static.aabb.closestPoint(body.position)) - body.radius
        }

    /**
     * Advances [world] one fixed step with CCD pre-sweeps for fast spheres.
     *
     * For each fast body the predicted displacement (velocity after gravity,
     * matching the world's semi-implicit integration) is swept repeatedly:
     * advance to the impact, reflect velocity with combined restitution and
     * Coulomb friction, then continue with the remaining fraction. The body
     * is finally backed out by one step of its final velocity so the world's
     * own integration lands it exactly where the sweep ended; the discrete
     * solver then handles resting contact as usual.
     */
    public fun stepWithCcd(
        world: PhysicsWorld,
        config: CcdConfig = CcdConfig(),
    ): CcdStepReport {
        val dt = world.fixedTimeStep
        val impacts = mutableListOf<CcdImpact>()
        var swept = 0
        var budgetExhausted = false
        val statics = world.staticColliders()
        for (body in world.bodies()) {
            if (body.shapeKind != BodyShapeKind.SPHERE || body.inverseMass == 0f) continue
            val predictedVelocity =
                body.velocity + world.gravity * (body.gravityScale * dt)
            val displacement = predictedVelocity * dt
            if (displacement.length() <= body.radius * config.displacementThreshold) continue
            swept++
            var position = body.position
            var velocity = predictedVelocity
            var remaining = 1f
            var impactCount = 0
            while (remaining > 1e-6f && impactCount < config.maxImpactsPerStep) {
                val stepDisplacement = velocity * (dt * remaining)
                var bestHit: ToiHit3D? = null
                var bestStatic = -1
                var bestRestitution = 0f
                var bestFriction = 0f
                for ((staticIndex, static) in statics.withIndex()) {
                    if ((body.collisionLayer and -1) == 0) continue
                    val hit =
                        when (static) {
                            is StaticPlane ->
                                spherePlaneToi(position, stepDisplacement, body.radius, static.plane)
                            is StaticBox ->
                                sphereAabbToi(position, stepDisplacement, body.radius, static.aabb)
                        } ?: continue
                    if (bestHit == null || hit.fraction < bestHit.fraction) {
                        bestHit = hit
                        bestStatic = staticIndex
                        bestRestitution = body.restitution * static.restitution
                        bestFriction = body.friction * static.friction
                    }
                }
                val hit = bestHit ?: break
                position += stepDisplacement * hit.fraction
                position += hit.normal * config.skin
                val normalSpeed = velocity.dot(hit.normal)
                val impactSpeed = max(0f, -normalSpeed)
                impacts.add(
                    CcdImpact(
                        bodyId = body.id,
                        staticIndex = bestStatic,
                        otherBodyId = -1,
                        fraction = 1f - remaining + remaining * hit.fraction,
                        normal = hit.normal,
                        point = hit.point,
                        impactSpeed = impactSpeed,
                    ),
                )
                if (normalSpeed < 0f) {
                    velocity =
                        reflectVelocity(
                            velocity,
                            hit.normal,
                            impactSpeed,
                            bestRestitution,
                            bestFriction,
                            config,
                        )
                }
                remaining *= 1f - hit.fraction
                impactCount++
            }
            if (impactCount >= config.maxImpactsPerStep && remaining > 1e-6f) {
                budgetExhausted = true
            }
            if (impactCount > 0) {
                position += velocity * (dt * remaining)
                // Back out one world integration: step() adds gravity to the
                // velocity we leave and then moves by velocity * dt.
                body.velocity = velocity - world.gravity * (body.gravityScale * dt)
                body.position = position - velocity * dt
            }
        }
        world.step()
        return CcdStepReport(impacts, swept, budgetExhausted)
    }

    private fun reflectVelocity(
        velocity: Vec3,
        normal: Vec3,
        impactSpeed: Float,
        restitutionCoefficient: Float,
        friction: Float,
        config: CcdConfig,
    ): Vec3 {
        var result = velocity
        val normalSpeed = result.dot(normal)
        val restitution =
            if (impactSpeed > config.restitutionThreshold) restitutionCoefficient else 0f
        result -= normal * ((1f + restitution) * normalSpeed)
        val tangentVelocity = result - normal * result.dot(normal)
        val tangentSpeed = tangentVelocity.length()
        if (tangentSpeed > 1e-9f) {
            val reduction = min(tangentSpeed, friction * impactSpeed)
            result -= tangentVelocity * (reduction / tangentSpeed)
        }
        return result
    }
}

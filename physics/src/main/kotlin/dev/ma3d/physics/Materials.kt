package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Surface materials and environmental forces: friction/restitution
 * combination rules, buoyancy, drag, wind, gravity zones and explosions.
 *
 * The existing [PhysicsWorld] combines material values by multiplication.
 * [PhysicsMaterial] generalises that with per-property combine modes (the
 * Unity/PhysX model) while keeping multiplication available so both systems
 * agree when configured the same way.
 */

public enum class CombineMode {
    AVERAGE,
    MINIMUM,
    MAXIMUM,
    MULTIPLY,
    GEOMETRIC_MEAN,
}

public data class PhysicsMaterial(
    public val name: String,
    public val staticFriction: Float,
    public val dynamicFriction: Float,
    public val restitution: Float,
    public val frictionCombine: CombineMode = CombineMode.MULTIPLY,
    public val restitutionCombine: CombineMode = CombineMode.MULTIPLY,
    /** Density in kg/m^3, used by buoyancy and mass-from-volume helpers. */
    public val density: Float = 1000f,
) {
    init {
        require(name.isNotBlank()) { "material name must not be blank" }
        require(staticFriction.isFinite() && staticFriction >= 0f) {
            "staticFriction must be >= 0, got $staticFriction"
        }
        require(dynamicFriction.isFinite() && dynamicFriction >= 0f) {
            "dynamicFriction must be >= 0, got $dynamicFriction"
        }
        require(restitution.isFinite() && restitution in 0f..1f) {
            "restitution must be in [0, 1], got $restitution"
        }
        require(density.isFinite() && density > 0f) { "density must be > 0, got $density" }
    }

    /** Combined static friction against [other] using this material's mode. */
    public fun combinedStaticFriction(other: PhysicsMaterial): Float = combine(staticFriction, other.staticFriction, frictionCombine)

    public fun combinedDynamicFriction(other: PhysicsMaterial): Float = combine(dynamicFriction, other.dynamicFriction, frictionCombine)

    public fun combinedRestitution(other: PhysicsMaterial): Float =
        combine(restitution, other.restitution, restitutionCombine)
            .coerceIn(0f, 1f)

    public companion object {
        public fun combine(
            a: Float,
            b: Float,
            mode: CombineMode,
        ): Float =
            when (mode) {
                CombineMode.AVERAGE -> 0.5f * (a + b)
                CombineMode.MINIMUM -> minOf(a, b)
                CombineMode.MAXIMUM -> maxOf(a, b)
                CombineMode.MULTIPLY -> a * b
                CombineMode.GEOMETRIC_MEAN -> sqrt(max(0f, a * b))
            }

        // Presets with plausible real-world values (gameplay-tuned).
        public val ICE: PhysicsMaterial = PhysicsMaterial("ice", 0.05f, 0.03f, 0.1f, density = 917f)
        public val WOOD: PhysicsMaterial = PhysicsMaterial("wood", 0.5f, 0.4f, 0.3f, density = 700f)
        public val METAL: PhysicsMaterial = PhysicsMaterial("metal", 0.4f, 0.3f, 0.4f, density = 7800f)
        public val RUBBER: PhysicsMaterial = PhysicsMaterial("rubber", 0.9f, 0.8f, 0.8f, density = 1100f)
        public val CONCRETE: PhysicsMaterial =
            PhysicsMaterial("concrete", 0.7f, 0.6f, 0.2f, density = 2400f)
        public val SAND: PhysicsMaterial = PhysicsMaterial("sand", 0.6f, 0.55f, 0.05f, density = 1600f)
        public val GLASS: PhysicsMaterial = PhysicsMaterial("glass", 0.2f, 0.15f, 0.5f, density = 2500f)
        public val BOUNCY: PhysicsMaterial = PhysicsMaterial("bouncy", 0.6f, 0.5f, 0.95f, density = 900f)
        public val FRICTIONLESS: PhysicsMaterial =
            PhysicsMaterial("frictionless", 0f, 0f, 0f, density = 1000f)

        public fun presets(): List<PhysicsMaterial> = listOf(ICE, WOOD, METAL, RUBBER, CONCRETE, SAND, GLASS, BOUNCY, FRICTIONLESS)

        public fun preset(name: String): PhysicsMaterial? = presets().firstOrNull { it.name.equals(name, ignoreCase = true) }
    }
}

/** Volume helpers for mass/buoyancy from shapes. */
public object ShapeVolumes {
    public const val PI: Float = 3.141592653589793f

    public fun sphere(radius: Float): Float {
        require(radius > 0f) { "radius must be > 0, got $radius" }
        return (4f / 3f) * PI * radius * radius * radius
    }

    public fun box(halfExtents: Vec3): Float {
        require(halfExtents.x > 0f && halfExtents.y > 0f && halfExtents.z > 0f) {
            "halfExtents must be positive, got $halfExtents"
        }
        return 8f * halfExtents.x * halfExtents.y * halfExtents.z
    }

    public fun capsule(
        radius: Float,
        cylinderHeight: Float,
    ): Float {
        require(radius > 0f && cylinderHeight >= 0f) { "invalid capsule dimensions" }
        return sphere(radius) + PI * radius * radius * cylinderHeight
    }

    public fun cylinder(
        radius: Float,
        height: Float,
    ): Float {
        require(radius > 0f && height > 0f) { "invalid cylinder dimensions" }
        return PI * radius * radius * height
    }

    /** Mass from material density and shape volume. */
    public fun massFromDensity(
        material: PhysicsMaterial,
        volume: Float,
    ): Float {
        require(volume.isFinite() && volume > 0f) { "volume must be > 0, got $volume" }
        return material.density * volume
    }

    /**
     * Submerged fraction of a sphere whose centre is at [centreY] under a
     * horizontal water surface at [surfaceY]. Exact spherical-cap formula.
     */
    public fun sphereSubmergedFraction(
        centreY: Float,
        radius: Float,
        surfaceY: Float,
    ): Float {
        require(radius > 0f) { "radius must be > 0, got $radius" }
        val depth = (surfaceY - (centreY - radius)).coerceIn(0f, 2f * radius)
        if (depth <= 0f) return 0f
        if (depth >= 2f * radius) return 1f
        // Cap volume: pi * h^2 * (r - h/3); divide by sphere volume.
        val capVolume = PI * depth * depth * (radius - depth / 3f)
        return (capVolume / sphere(radius)).coerceIn(0f, 1f)
    }

    /** Submerged fraction of an axis-aligned box under a horizontal surface. */
    public fun boxSubmergedFraction(
        aabb: Aabb,
        surfaceY: Float,
    ): Float {
        val height = aabb.max.y - aabb.min.y
        if (height <= 0f) return if (aabb.min.y < surfaceY) 1f else 0f
        return ((surfaceY - aabb.min.y) / height).coerceIn(0f, 1f)
    }
}

/**
 * Buoyancy for bodies in a fluid volume. The buoyant force is
 * rho_fluid * V_submerged * |g| upward, applied at the centre of buoyancy
 * (approximated by the body position shifted toward the submerged part),
 * plus linear/angular water drag proportional to submerged fraction.
 */
public class BuoyancyVolume(
    public val surfaceY: Float,
    public val fluidDensity: Float = 1000f,
    public val linearDrag: Float = 0.8f,
    public val angularDrag: Float = 0.5f,
    /** Optional horizontal bounds; null = infinite ocean. */
    public val bounds: Aabb? = null,
) {
    init {
        require(surfaceY.isFinite()) { "surfaceY must be finite, got $surfaceY" }
        require(fluidDensity.isFinite() && fluidDensity > 0f) {
            "fluidDensity must be > 0, got $fluidDensity"
        }
        require(linearDrag >= 0f && angularDrag >= 0f) { "drag coefficients must be >= 0" }
    }

    public fun containsXZ(point: Vec3): Boolean {
        val b = bounds ?: return true
        return point.x in b.min.x..b.max.x && point.z in b.min.z..b.max.z
    }

    /**
     * Applies buoyancy + water drag to [body] as forces for the next
     * integrate. Returns the submerged fraction used (0 when dry/outside).
     */
    public fun applyTo(
        body: RigidBody3D,
        volume: Float,
        submergedFraction: Float,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    ): Float {
        require(volume.isFinite() && volume > 0f) { "volume must be > 0, got $volume" }
        val fraction = submergedFraction.coerceIn(0f, 1f)
        if (fraction <= 0f || !body.isDynamic || !containsXZ(body.position)) return 0f
        val buoyantForce = -gravity * (fluidDensity * volume * fraction)
        body.applyForce(buoyantForce)
        // Water drag: F = -c * m * fraction * v (exponential decay model).
        if (linearDrag > 0f && body.mass.isFinite()) {
            body.applyForce(body.velocity * (-linearDrag * body.mass * fraction))
        }
        if (angularDrag > 0f) {
            val inertiaScale = body.inertia.trace() / 3f
            body.applyTorque(body.angularVelocity * (-angularDrag * inertiaScale * fraction))
        }
        return fraction
    }

    /** Convenience for sphere bodies using the exact submerged fraction. */
    public fun applyToSphere(
        body: RigidBody3D,
        radius: Float,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    ): Float {
        val fraction = ShapeVolumes.sphereSubmergedFraction(body.position.y, radius, surfaceY)
        return applyTo(body, ShapeVolumes.sphere(radius), fraction, gravity)
    }

    /** Convenience for box bodies. */
    public fun applyToBox(
        body: RigidBody3D,
        halfExtents: Vec3,
        gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    ): Float {
        val aabb = Aabb.fromCenterHalfExtents(body.position, halfExtents)
        val fraction = ShapeVolumes.boxSubmergedFraction(aabb, surfaceY)
        return applyTo(body, ShapeVolumes.box(halfExtents), fraction, gravity)
    }

    /** Equilibrium submerged fraction for a body of [bodyDensity] (Archimedes). */
    public fun equilibriumFraction(bodyDensity: Float): Float {
        require(bodyDensity > 0f) { "bodyDensity must be > 0, got $bodyDensity" }
        return (bodyDensity / fluidDensity).coerceIn(0f, 1f)
    }

    public fun floats(bodyDensity: Float): Boolean = bodyDensity < fluidDensity
}

/** Aerodynamic/hydrodynamic drag models. */
public object Drag {
    /**
     * Quadratic drag force: F = -0.5 * rho * Cd * A * |v_rel| * v_rel.
     * [windVelocity] is the medium velocity; drag acts on relative motion.
     */
    public fun quadraticForce(
        velocity: Vec3,
        mediumDensity: Float,
        dragCoefficient: Float,
        crossSectionArea: Float,
        windVelocity: Vec3 = Vec3.ZERO,
    ): Vec3 {
        require(mediumDensity >= 0f && dragCoefficient >= 0f && crossSectionArea >= 0f) {
            "drag parameters must be >= 0"
        }
        val relative = velocity - windVelocity
        val speed = relative.length()
        if (speed < 1e-9f) return Vec3.ZERO
        val magnitude = 0.5f * mediumDensity * dragCoefficient * crossSectionArea * speed
        return relative * -magnitude
    }

    /** Linear (Stokes-like) drag: F = -c * v_rel. */
    public fun linearForce(
        velocity: Vec3,
        coefficient: Float,
        windVelocity: Vec3 = Vec3.ZERO,
    ): Vec3 {
        require(coefficient >= 0f) { "coefficient must be >= 0, got $coefficient" }
        return (velocity - windVelocity) * -coefficient
    }

    /** Terminal velocity under gravity for quadratic drag: sqrt(2 m g / (rho Cd A)). */
    public fun terminalVelocity(
        mass: Float,
        gravityMagnitude: Float,
        mediumDensity: Float,
        dragCoefficient: Float,
        crossSectionArea: Float,
    ): Float {
        require(mass > 0f && gravityMagnitude > 0f) { "mass/gravity must be > 0" }
        val denom = mediumDensity * dragCoefficient * crossSectionArea
        require(denom > 0f) { "drag denominator must be > 0" }
        return sqrt(2f * mass * gravityMagnitude / denom)
    }

    /** Exponential velocity decay factor for linear damping over [dt]. */
    public fun dampingFactor(
        damping: Float,
        dt: Float,
    ): Float {
        require(damping >= 0f && dt >= 0f) { "damping/dt must be >= 0" }
        return exp(-damping * dt)
    }
}

/** A region with its own gravity vector (planetoids, anti-gravity rooms). */
public data class GravityZone(
    public val bounds: Aabb,
    public val gravity: Vec3,
    public val priority: Int = 0,
) {
    init {
        require(gravity.isFinite()) { "gravity must be finite, got $gravity" }
    }

    public fun contains(point: Vec3): Boolean = bounds.contains(point)
}

/** Resolves gravity from overlapping zones; highest priority wins, ties keep first. */
public class GravityField(
    public val defaultGravity: Vec3 = Vec3(0f, -9.81f, 0f),
) {
    private val zones: MutableList<GravityZone> = mutableListOf()

    init {
        require(defaultGravity.isFinite()) { "defaultGravity must be finite" }
    }

    public fun addZone(zone: GravityZone): GravityZone {
        zones.add(zone)
        return zone
    }

    public fun zones(): List<GravityZone> = zones.toList()

    public fun gravityAt(point: Vec3): Vec3 {
        var best: GravityZone? = null
        for (zone in zones) {
            if (!zone.contains(point)) continue
            if (best == null || zone.priority > best.priority) best = zone
        }
        return best?.gravity ?: defaultGravity
    }

    /** Point gravity toward [centre] with inverse-square falloff, clamped. */
    public fun applyPointGravity(
        body: RigidBody3D,
        centre: Vec3,
        strength: Float,
        minDistance: Float = 1f,
        maxDistance: Float = Float.MAX_VALUE,
    ): Boolean {
        require(strength.isFinite()) { "strength must be finite" }
        require(minDistance > 0f && maxDistance >= minDistance) { "invalid distance range" }
        if (!body.isDynamic || body.mass.isInfinite()) return false
        val delta = centre - body.position
        val distance = delta.length()
        if (distance < 1e-9f || distance > maxDistance) return false
        val clamped = max(distance, minDistance)
        val acceleration = delta.normalized() * (strength / (clamped * clamped))
        body.applyForce(acceleration * body.mass)
        return true
    }
}

/** Radial explosion impulses with distance falloff and occlusion hook. */
public object Explosions {
    public enum class Falloff { LINEAR, QUADRATIC, INVERSE_SQUARE, CONSTANT }

    public fun falloffFactor(
        distance: Float,
        radius: Float,
        falloff: Falloff,
    ): Float {
        require(radius.isFinite() && radius > 0f) { "radius must be > 0, got $radius" }
        require(distance.isFinite() && distance >= 0f) { "distance must be >= 0" }
        if (distance >= radius) return 0f
        val t = distance / radius
        return when (falloff) {
            Falloff.LINEAR -> 1f - t
            Falloff.QUADRATIC -> (1f - t) * (1f - t)
            Falloff.INVERSE_SQUARE -> {
                val d = max(distance, 0.1f * radius)
                val reference = 0.1f * radius
                (reference * reference) / (d * d)
            }
            Falloff.CONSTANT -> 1f
        }
    }

    /**
     * Impulse vector for a body at [bodyPosition] from an explosion at
     * [centre]. [upwardBias] tilts the direction up (game-feel pop).
     */
    public fun impulseAt(
        centre: Vec3,
        bodyPosition: Vec3,
        radius: Float,
        strength: Float,
        falloff: Falloff = Falloff.LINEAR,
        upwardBias: Float = 0f,
    ): Vec3 {
        require(centre.isFinite() && bodyPosition.isFinite()) { "positions must be finite" }
        require(strength.isFinite()) { "strength must be finite" }
        val delta = bodyPosition - centre
        val distance = delta.length()
        val factor = falloffFactor(distance, radius, falloff)
        if (factor <= 0f) return Vec3.ZERO
        val direction =
            if (distance > 1e-9f) {
                (delta / distance + Vec3.UP * upwardBias).normalized()
            } else {
                Vec3.UP
            }
        return direction * (strength * factor)
    }

    /**
     * Applies an explosion to every dynamic body in [bodies] within radius.
     * [occlusion] optionally scales the impulse per body (0 = fully blocked),
     * e.g. from a raycast. Returns the ids of affected bodies, ascending.
     */
    public fun applyToBodies(
        centre: Vec3,
        bodies: List<RigidBody3D>,
        radius: Float,
        strength: Float,
        falloff: Falloff = Falloff.LINEAR,
        upwardBias: Float = 0f,
        occlusion: ((RigidBody3D) -> Float)? = null,
    ): List<Int> {
        val affected = mutableListOf<Int>()
        for (body in bodies.sortedBy { it.id }) {
            if (!body.isDynamic) continue
            var impulse = impulseAt(centre, body.position, radius, strength, falloff, upwardBias)
            if (impulse.lengthSquared() <= 0f) continue
            if (occlusion != null) {
                val scale = occlusion(body).coerceIn(0f, 1f)
                if (scale <= 0f) continue
                impulse *= scale
            }
            body.applyImpulse(impulse)
            affected.add(body.id)
        }
        return affected
    }

    /** Damage-style falloff value at a distance (same curve, scalar form). */
    public fun valueAt(
        distance: Float,
        radius: Float,
        peakValue: Float,
        falloff: Falloff = Falloff.LINEAR,
    ): Float = peakValue * falloffFactor(distance, radius, falloff)

    /** Radius at which [falloff] drops to [fraction] of peak (linear/quadratic). */
    public fun radiusForFraction(
        radius: Float,
        fraction: Float,
        falloff: Falloff,
    ): Float {
        require(radius > 0f) { "radius must be > 0" }
        require(fraction in 0f..1f) { "fraction must be in [0, 1], got $fraction" }
        return when (falloff) {
            Falloff.LINEAR -> radius * (1f - fraction)
            Falloff.QUADRATIC -> radius * (1f - sqrt(fraction))
            Falloff.INVERSE_SQUARE -> {
                if (fraction <= 0f) {
                    radius
                } else {
                    minOf(radius, 0.1f * radius / sqrt(fraction))
                }
            }
            Falloff.CONSTANT -> radius
        }
    }

    /** Power-law helper exposed for tuning curves: (1 - t)^exponent. */
    public fun powerFalloff(
        distance: Float,
        radius: Float,
        exponent: Float,
    ): Float {
        require(radius > 0f && exponent > 0f) { "radius/exponent must be > 0" }
        if (distance >= radius) return 0f
        val t = (distance / radius).coerceIn(0f, 1f)
        return (1f - t).pow(exponent)
    }

    /** Absolute-value guard used by tuning code; kept tiny and honest. */
    public fun clampStrength(
        strength: Float,
        maxStrength: Float,
    ): Float {
        require(maxStrength >= 0f) { "maxStrength must be >= 0" }
        return strength.coerceIn(-maxStrength, maxStrength).let { abs(it) * signOf(strength) }
    }

    private fun signOf(value: Float): Float =
        when {
            value > 0f -> 1f
            value < 0f -> -1f
            else -> 0f
        }
}

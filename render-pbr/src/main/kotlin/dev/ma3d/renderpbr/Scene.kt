package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * One ray-surface intersection. [albedo] is the resolved base color at the hit
 * point, which may differ from the material albedo (for example a checker floor).
 */
public data class Hit(
    public val t: Float,
    public val point: Vec3,
    public val normal: Vec3,
    public val material: PbrMaterial,
    public val albedo: Color,
)

/**
 * Analytic scene primitive. The software renderer intersects rays against these
 * directly; there is no triangle rasterizer and no GPU involvement in this lane.
 */
public sealed interface Primitive {
    public val material: PbrMaterial

    /** Closest intersection with [ray] at t > [tMin], or null. */
    public fun intersect(
        ray: Ray,
        tMin: Float,
    ): Hit?
}

public data class Sphere(
    public val center: Vec3,
    public val radius: Float,
    override val material: PbrMaterial,
) : Primitive {
    init {
        require(radius > 0f) { "radius must be positive, got $radius" }
    }

    override fun intersect(
        ray: Ray,
        tMin: Float,
    ): Hit? {
        val oc = ray.origin - center
        val halfB = oc.dot(ray.direction)
        val c = oc.lengthSquared() - radius * radius
        val discriminant = halfB * halfB - c
        if (discriminant < 0f) return null
        val root = sqrt(discriminant)
        var t = -halfB - root
        if (t <= tMin) {
            t = -halfB + root
            if (t <= tMin) return null
        }
        val point = ray.at(t)
        val normal = (point - center) / radius
        return Hit(t, point, normal, material, material.albedo)
    }
}

/** Axis-aligned box between [min] and [max] corners. */
public data class Box(
    public val min: Vec3,
    public val max: Vec3,
    override val material: PbrMaterial,
) : Primitive {
    init {
        require(min.x < max.x && min.y < max.y && min.z < max.z) { "Box min must be < max" }
    }

    override fun intersect(
        ray: Ray,
        tMin: Float,
    ): Hit? {
        var tNear = tMin
        var tFar = Float.POSITIVE_INFINITY
        var nearNormal = Vec3.ZERO
        val origins = floatArrayOf(ray.origin.x, ray.origin.y, ray.origin.z)
        val directions = floatArrayOf(ray.direction.x, ray.direction.y, ray.direction.z)
        val mins = floatArrayOf(min.x, min.y, min.z)
        val maxs = floatArrayOf(max.x, max.y, max.z)
        for (axis in 0..2) {
            val direction = directions[axis]
            if (direction == 0f) {
                if (origins[axis] < mins[axis] || origins[axis] > maxs[axis]) return null
                continue
            }
            val inv = 1f / direction
            var t0 = (mins[axis] - origins[axis]) * inv
            var t1 = (maxs[axis] - origins[axis]) * inv
            var sign = -1f
            if (t0 > t1) {
                val swap = t0
                t0 = t1
                t1 = swap
                sign = 1f
            }
            if (t0 > tNear) {
                tNear = t0
                nearNormal =
                    when (axis) {
                        0 -> Vec3(sign, 0f, 0f)
                        1 -> Vec3(0f, sign, 0f)
                        else -> Vec3(0f, 0f, sign)
                    }
            }
            tFar = min(tFar, t1)
            if (tNear > tFar) return null
        }
        if (nearNormal == Vec3.ZERO) return null
        val point = ray.at(tNear)
        return Hit(tNear, point, nearNormal, material, material.albedo)
    }

    public companion object {
        public fun centered(
            center: Vec3,
            halfExtents: Vec3,
            material: PbrMaterial,
        ): Box = Box(center - halfExtents, center + halfExtents, material)
    }
}

/**
 * Infinite horizontal ground plane at height [y]. When [checkerScale] > 0 the
 * albedo alternates between the material albedo and [checkerAlbedo] in a
 * world-space checkerboard of that cell size, which makes shadows and camera
 * motion easy to read.
 */
public data class GroundPlane(
    public val y: Float = 0f,
    override val material: PbrMaterial,
    public val checkerScale: Float = 0f,
    public val checkerAlbedo: Color = Color(0.12f, 0.12f, 0.13f),
) : Primitive {
    override fun intersect(
        ray: Ray,
        tMin: Float,
    ): Hit? {
        if (ray.direction.y == 0f) return null
        val t = (y - ray.origin.y) / ray.direction.y
        if (t <= tMin) return null
        val point = ray.at(t)
        var albedo = material.albedo
        if (checkerScale > 0f) {
            val cellX = floor(point.x / checkerScale).toInt()
            val cellZ = floor(point.z / checkerScale).toInt()
            if ((cellX + cellZ) % 2 != 0) {
                albedo = checkerAlbedo
            }
        }
        return Hit(t, point, Vec3.UP, material, albedo)
    }
}

/**
 * Everything the software renderer needs for one frame: analytic primitives, one
 * directional light (with raycast shadows), the hemisphere ambient approximation
 * and a vertical sky gradient for rays that hit nothing.
 */
public data class PbrScene(
    public val primitives: List<Primitive>,
    public val light: DirectionalLight,
    public val ambient: HemisphereAmbient = HemisphereAmbient(),
    public val skyZenith: Vec3 = Vec3(0.18f, 0.32f, 0.62f),
    public val skyHorizon: Vec3 = Vec3(0.72f, 0.78f, 0.86f),
    public val skyGround: Vec3 = Vec3(0.30f, 0.27f, 0.24f),
) {
    /** Sky radiance for a ray direction: zenith/horizon/ground vertical gradient. */
    public fun skyColor(direction: Vec3): Vec3 {
        val t = direction.y
        return if (t >= 0f) {
            skyHorizon.lerp(skyZenith, max(0f, min(1f, t * 1.6f)))
        } else {
            skyHorizon.lerp(skyGround, max(0f, min(1f, -t * 2.5f)))
        }
    }

    /** Closest hit along [ray], or null. Ties resolve to the earliest primitive. */
    public fun closestHit(
        ray: Ray,
        tMin: Float = DEFAULT_T_MIN,
    ): Hit? {
        var best: Hit? = null
        for (primitive in primitives) {
            val hit = primitive.intersect(ray, tMin) ?: continue
            if (best == null || hit.t < best.t) {
                best = hit
            }
        }
        return best
    }

    /** True when anything blocks the segment from [origin] toward [direction]. */
    public fun anyHit(
        origin: Vec3,
        direction: Vec3,
        tMin: Float = DEFAULT_T_MIN,
    ): Boolean {
        val ray = Ray(origin, direction)
        return primitives.any { it.intersect(ray, tMin) != null }
    }

    public companion object {
        public const val DEFAULT_T_MIN: Float = 0.0001f
    }
}

/** Built-in demo scenes shared by tests, the sample window and golden renders. */
public object DemoScenes {
    /**
     * Checker ground, a row of spheres sweeping roughness/metallic, a gold sphere,
     * a red dielectric sphere and two boxes. Deterministic: no randomness at all.
     */
    public fun materialShowcase(): PbrScene {
        val ground =
            GroundPlane(
                y = 0f,
                material =
                    PbrMaterial(
                        albedo = Color(0.55f, 0.55f, 0.57f),
                        metallic = 0f,
                        roughness = 0.9f,
                    ),
                checkerScale = 1f,
                checkerAlbedo = Color(0.16f, 0.16f, 0.18f),
            )
        val primitives = mutableListOf<Primitive>(ground)
        val roughnessRow = floatArrayOf(0.08f, 0.25f, 0.45f, 0.7f, 0.95f)
        for ((index, roughness) in roughnessRow.withIndex()) {
            val x = -2.4f + index * 1.2f
            primitives.add(
                Sphere(
                    center = Vec3(x, 0.5f, -0.6f),
                    radius = 0.5f,
                    material =
                        PbrMaterial(
                            albedo = Color(0.85f, 0.86f, 0.88f),
                            metallic = 1f,
                            roughness = roughness,
                        ),
                ),
            )
            primitives.add(
                Sphere(
                    center = Vec3(x, 0.35f, 0.9f),
                    radius = 0.35f,
                    material =
                        PbrMaterial(
                            albedo = Color(0.25f, 0.45f, 0.85f),
                            metallic = 0f,
                            roughness = roughness,
                        ),
                ),
            )
        }
        primitives.add(
            Sphere(
                center = Vec3(2.6f, 0.65f, 0.7f),
                radius = 0.65f,
                material =
                    PbrMaterial(
                        albedo = Color(1f, 0.71f, 0.29f),
                        metallic = 1f,
                        roughness = 0.28f,
                    ),
            ),
        )
        primitives.add(
            Sphere(
                center = Vec3(-2.9f, 0.55f, 0.8f),
                radius = 0.55f,
                material =
                    PbrMaterial(
                        albedo = Color(0.75f, 0.08f, 0.06f),
                        metallic = 0f,
                        roughness = 0.35f,
                    ),
            ),
        )
        primitives.add(
            Box.centered(
                center = Vec3(1.7f, 0.4f, -1.9f),
                halfExtents = Vec3(0.4f, 0.4f, 0.4f),
                material =
                    PbrMaterial(
                        albedo = Color(0.15f, 0.55f, 0.30f),
                        metallic = 0.1f,
                        roughness = 0.6f,
                    ),
            ),
        )
        primitives.add(
            Box.centered(
                center = Vec3(-1.8f, 0.3f, -2.0f),
                halfExtents = Vec3(0.55f, 0.3f, 0.35f),
                material =
                    PbrMaterial(
                        albedo = Color(0.90f, 0.55f, 0.15f),
                        metallic = 0.85f,
                        roughness = 0.4f,
                    ),
            ),
        )
        return PbrScene(
            primitives = primitives,
            light =
                DirectionalLight(
                    directionToLight = Vec3(-0.45f, 0.85f, 0.35f),
                    color = Color(1f, 0.96f, 0.90f),
                    intensity = 3.2f,
                ),
        )
    }

    /** Camera framing for [materialShowcase]. */
    public fun showcaseCamera(): FreeCamera =
        FreeCamera(
            position = Vec3(0f, 2.3f, 6.2f),
            yawRadians = 0f,
            pitchRadians = -0.22f,
        )
}

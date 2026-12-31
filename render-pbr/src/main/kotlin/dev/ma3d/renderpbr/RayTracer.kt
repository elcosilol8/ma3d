package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Extended material layered on [PbrMaterial]: transmission, clearcoat, sheen. */
public data class ExtendedMaterial(
    public val base: PbrMaterial,
    public val transmission: Float = 0f,
    public val ior: Float = 1.5f,
    public val clearcoat: Float = 0f,
    public val clearcoatRoughness: Float = 0.1f,
    public val sheen: Float = 0f,
    public val opacity: Float = 1f,
) {
    init {
        require(transmission in 0f..1f && clearcoat in 0f..1f && sheen in 0f..1f) {
            "transmission/clearcoat/sheen must be in [0,1]"
        }
        require(ior >= 1f) { "ior must be >= 1" }
        require(opacity in 0f..1f) { "opacity must be in [0,1]" }
    }
}

/** Settings for [CpuRayTracer]. All sampling is seeded and deterministic. */
public data class RayTraceSettings(
    public val maxBounces: Int = 3,
    public val shadowSamples: Int = 4,
    public val shadowRadius: Float = 0.05f,
    public val ambientOcclusionSamples: Int = 0,
    public val ambientOcclusionRadius: Float = 1.0f,
    public val seed: Long = 42L,
) {
    init {
        require(maxBounces in 0..16) { "maxBounces must be in 0..16" }
        require(shadowSamples in 1..64) { "shadowSamples must be in 1..64" }
        require(ambientOcclusionSamples in 0..64) { "ao samples must be in 0..64" }
    }
}

/**
 * CPU ray tracer over a [Bvh]: direct lighting from any [SceneLight] list with
 * PCF-style soft shadows (deterministic cone sampling toward the light),
 * split-sum IBL ambient, one-bounce-plus glossy reflection, dielectric
 * refraction for transmissive materials, and hemisphere ambient occlusion.
 * This is a reference renderer for tests/goldens, not a production path tracer:
 * diffuse GI is approximated by IBL + AO, not sampled interreflection.
 */
public class CpuRayTracer(
    primitives: List<Primitive>,
    public val lights: List<SceneLight>,
    public val environment: EnvironmentMap? = null,
    public val settings: RayTraceSettings = RayTraceSettings(),
    extendedMaterials: Map<PbrMaterial, ExtendedMaterial> = emptyMap(),
) {
    private val bvh: Bvh = Bvh(primitives)
    private val extended: Map<PbrMaterial, ExtendedMaterial> = extendedMaterials

    public val nodeCount: Int get() = bvh.nodeCount

    /** Visibility of [light] from [point]: 1 = fully lit, 0 = fully shadowed (PCF). */
    public fun shadowVisibility(
        point: Vec3,
        normal: Vec3,
        light: SceneLight,
        sampleSeed: Long,
    ): Float {
        if (!light.castsShadow) return 1f
        val (direction, distance) = light.directionAndDistance(point)
        if (normal.dot(direction) <= 0f) return 0f
        val origin = point + normal * 0.001f
        if (settings.shadowSamples == 1 || settings.shadowRadius <= 0f) {
            val blocked = bvh.anyHit(Ray(origin, direction), 0.001f, distance)
            return if (blocked) 0f else 1f
        }
        // PCF: jitter shadow rays in a cone whose angular size approximates
        // a disc light of shadowRadius at the light distance.
        val angularRadius =
            if (distance.isInfinite()) {
                settings.shadowRadius
            } else {
                (settings.shadowRadius / max(distance, 0.01f)).coerceAtMost(0.5f)
            }
        val cosHalf = cos(angularRadius)
        var visible = 0
        for (i in 0 until settings.shadowSamples) {
            val (u, v) = Sampler.hammersley(i, settings.shadowSamples)
            val jittered =
                Sampler.coneDirection(
                    direction,
                    cosHalf,
                    (u + Sampler.hash01(sampleSeed + i * 7919L)) % 1f,
                    v,
                )
            if (!bvh.anyHit(Ray(origin, jittered), 0.001f, distance)) visible++
        }
        return visible.toFloat() / settings.shadowSamples
    }

    /** Hemisphere AO factor in [0,1]: 1 = unoccluded. */
    public fun ambientOcclusion(
        point: Vec3,
        normal: Vec3,
        sampleSeed: Long,
    ): Float {
        val samples = settings.ambientOcclusionSamples
        if (samples == 0) return 1f
        val origin = point + normal * 0.001f
        var unoccluded = 0f
        for (i in 0 until samples) {
            val (u, v) = Sampler.hammersley(i, samples)
            val dir =
                Sampler.cosineHemisphere(
                    normal,
                    (u + Sampler.hash01(sampleSeed + i * 104729L)) % 1f,
                    v,
                )
            val hit = bvh.closestHit(Ray(origin, dir), 0.001f)
            val weight =
                if (hit == null || hit.t > settings.ambientOcclusionRadius) {
                    1f
                } else {
                    // Near occluders block more than far ones.
                    (hit.t / settings.ambientOcclusionRadius).coerceIn(0f, 1f)
                }
            unoccluded += weight
        }
        return unoccluded / samples
    }

    /** Traces one ray and returns linear HDR radiance. */
    public fun trace(
        ray: Ray,
        pixelSeed: Long = 0L,
    ): Vec3 = traceRecursive(ray, 0, settings.seed xor pixelSeed, 1f)

    private fun traceRecursive(
        ray: Ray,
        depth: Int,
        seed: Long,
        throughput: Float,
    ): Vec3 {
        val hit =
            bvh.closestHit(ray) ?: return environment?.sample(ray.direction)
                ?: skyFallback(ray.direction)
        val material = hit.material
        val ext = extended[material] ?: ExtendedMaterial(material)
        val viewDir = -ray.direction
        val normal = if (hit.normal.dot(viewDir) < 0f) -hit.normal else hit.normal
        var radiance = material.emissive

        // Direct lighting.
        for ((lightIndex, light) in lights.withIndex()) {
            val (lightDir, _) = light.directionAndDistance(hit.point)
            if (normal.dot(lightDir) <= 0f) continue
            val visibility =
                shadowVisibility(
                    hit.point,
                    normal,
                    light,
                    seed + lightIndex * 131L + depth * 17L,
                )
            if (visibility <= 0f) continue
            val direct =
                Brdf.evaluateDirect(
                    material,
                    hit.albedo,
                    normal,
                    viewDir,
                    lightDir,
                    light.radianceAt(hit.point),
                )
            radiance += direct * visibility
        }

        // Ambient / IBL, modulated by AO.
        val ao = ambientOcclusion(hit.point, normal, seed + depth * 31L)
        val env = environment
        radiance +=
            if (env != null) {
                Ibl.evaluate(env, material, hit.albedo, normal, viewDir) * ao
            } else {
                Brdf.evaluateAmbient(material, hit.albedo, normal, HemisphereAmbient()) * ao
            }

        // Sheen: retroreflective rim lobe (fabric approximation).
        if (ext.sheen > 0f) {
            val ndv = max(normal.dot(viewDir), 0f)
            val rim = (1f - ndv).pow(3) * ext.sheen
            radiance += hit.albedo.toVec3() * rim * 0.5f
        }

        if (depth >= settings.maxBounces || throughput < 0.01f) return radiance

        // Clearcoat: sharp dielectric reflection layer on top.
        if (ext.clearcoat > 0f) {
            val reflected = reflectVec(ray.direction, normal)
            val fresnel = dielectricReflectance(max(normal.dot(viewDir), 0f), 1.5f)
            val weight = ext.clearcoat * fresnel * (1f - ext.clearcoatRoughness * 0.5f)
            radiance += traceRecursive(
                Ray(hit.point + normal * 0.001f, reflected),
                depth + 1,
                seed + 7L,
                throughput * weight,
            ) * weight
        }

        // Glossy/metal reflection, weighted by F0 and roughness.
        val gloss = (1f - material.roughness).pow(2)
        val metalWeight = gloss * (0.04f + 0.96f * material.metallic)
        if (metalWeight > 0.01f && ext.transmission < 1f) {
            val reflected = reflectVec(ray.direction, normal)
            val tint = if (material.metallic > 0f) hit.albedo.toVec3() else Vec3.ONE
            val reflectedRadiance =
                traceRecursive(
                    Ray(hit.point + normal * 0.001f, reflected),
                    depth + 1,
                    seed + 13L,
                    throughput * metalWeight,
                )
            radiance += Vec3(
                reflectedRadiance.x * tint.x,
                reflectedRadiance.y * tint.y,
                reflectedRadiance.z * tint.z,
            ) * (metalWeight * (1f - ext.transmission))
        }

        // Transmission: refract through, Fresnel-split with reflection.
        if (ext.transmission > 0f) {
            val entering = ray.direction.dot(hit.normal) < 0f
            val eta = if (entering) 1f / ext.ior else ext.ior
            val surfaceNormal = if (entering) hit.normal else -hit.normal
            val cosTheta = min((-ray.direction).dot(surfaceNormal), 1f)
            val reflectance = dielectricReflectance(cosTheta, eta)
            val refracted = refractVec(ray.direction, surfaceNormal, eta)
            val transmitted =
                if (refracted == null) {
                    traceRecursive(
                        Ray(hit.point + surfaceNormal * 0.001f, reflectVec(ray.direction, surfaceNormal)),
                        depth + 1,
                        seed + 19L,
                        throughput * ext.transmission,
                    )
                } else {
                    traceRecursive(
                        Ray(hit.point - surfaceNormal * 0.001f, refracted),
                        depth + 1,
                        seed + 23L,
                        throughput * ext.transmission,
                    )
                }
            val reflectedPart =
                traceRecursive(
                    Ray(hit.point + surfaceNormal * 0.001f, reflectVec(ray.direction, surfaceNormal)),
                    depth + 1,
                    seed + 29L,
                    throughput * ext.transmission * reflectance,
                )
            val tint = hit.albedo.toVec3()
            radiance += Vec3(
                transmitted.x * tint.x,
                transmitted.y * tint.y,
                transmitted.z * tint.z,
            ) * (ext.transmission * (1f - reflectance)) + reflectedPart * (ext.transmission * reflectance)
        }
        return radiance
    }

    private fun skyFallback(direction: Vec3): Vec3 {
        val t = direction.y
        return if (t >= 0f) {
            Vec3(0.72f, 0.78f, 0.86f).lerp(Vec3(0.18f, 0.32f, 0.62f), min(1f, t * 1.6f))
        } else {
            Vec3(0.72f, 0.78f, 0.86f).lerp(Vec3(0.30f, 0.27f, 0.24f), min(1f, -t * 2.5f))
        }
    }

    /** Renders through [camera] into a new framebuffer (1 spp, deterministic). */
    public fun render(
        camera: FreeCamera,
        width: Int,
        height: Int,
    ): Framebuffer {
        val frame = Framebuffer(width, height)
        val aspect = width.toFloat() / height
        for (y in 0 until height) {
            for (x in 0 until width) {
                val ray = camera.rayForPixel(x, y, width, height)
                frame.setPixel(x, y, trace(ray, (y * width + x).toLong()))
            }
        }
        return frame
    }

    /** Renders with [samplesPerPixel] jittered samples (stratified grid). */
    public fun renderSupersampled(
        camera: FreeCamera,
        width: Int,
        height: Int,
        samplesPerPixel: Int,
    ): Framebuffer {
        require(samplesPerPixel >= 1) { "samplesPerPixel must be >= 1" }
        val frame = Framebuffer(width, height)
        val aspect = width.toFloat() / height
        val grid = sqrt(samplesPerPixel.toFloat()).toInt().coerceAtLeast(1)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var sum = Vec3.ZERO
                var count = 0
                for (sy in 0 until grid) {
                    for (sx in 0 until grid) {
                        val u = (x + (sx + 0.5f) / grid) / width
                        val v = (y + (sy + 0.5f) / grid) / height
                        sum += trace(camera.rayForUv(u, v, aspect), (y * width + x).toLong() * 64 + count)
                        count++
                    }
                }
                frame.setPixel(x, y, sum * (1f / count))
            }
        }
        return frame
    }
}

/** Exponential height fog + volumetric light-shaft approximation along a view ray. */
public data class FogSettings(
    public val color: Vec3 = Vec3(0.65f, 0.72f, 0.82f),
    public val density: Float = 0.02f,
    public val heightFalloff: Float = 0.1f,
    public val baseHeight: Float = 0f,
    public val sunDirection: Vec3 = Vec3(-0.45f, 0.85f, 0.35f),
    public val sunColor: Vec3 = Vec3(1f, 0.9f, 0.75f),
    public val anisotropy: Float = 0.6f,
) {
    init {
        require(density >= 0f) { "density must be >= 0" }
        require(anisotropy in -0.99f..0.99f) { "anisotropy must be in (-1, 1)" }
    }

    /** Henyey-Greenstein phase function for the angle between view and sun. */
    public fun phase(viewDirection: Vec3): Float {
        val cosTheta = viewDirection.dot(sunDirection.normalized())
        val g = anisotropy
        val denom = (1f + g * g - 2f * g * cosTheta).pow(1.5f)
        return (1f - g * g) / (4f * Math.PI.toFloat() * max(denom, 1e-6f))
    }

    /**
     * Analytic height-fog transmittance and in-scatter for a ray of length
     * [distance] starting at height [originY] with vertical component [dirY].
     * Returns (transmittance, inScatteredRadiance).
     */
    public fun apply(
        originY: Float,
        dirY: Float,
        distance: Float,
        viewDirection: Vec3,
    ): Pair<Float, Vec3> {
        if (density == 0f || distance <= 0f) return 1f to Vec3.ZERO
        val opticalDepth =
            if (kotlin.math.abs(dirY) < 1e-5f) {
                density * distance * kotlin.math.exp(-heightFalloff * max(0f, originY - baseHeight))
            } else {
                // Integral of density * exp(-falloff * (y(t) - base)) dt along the ray.
                val startDensity = density * kotlin.math.exp(-heightFalloff * (originY - baseHeight))
                val endDensity =
                    density *
                        kotlin.math.exp(-heightFalloff * (originY + dirY * distance - baseHeight))
                // Logarithmic mean is exact for exponential density along the segment.
                if (kotlin.math.abs(startDensity - endDensity) < 1e-9f) {
                    startDensity * distance
                } else {
                    distance * (startDensity - endDensity) /
                        kotlin.math.ln(startDensity / max(endDensity, 1e-12f))
                }
            }
        val transmittance = kotlin.math.exp(-max(opticalDepth, 0f))
        val scatterAmount = 1f - transmittance
        val sunScatter = sunColor * (phase(viewDirection) * 4f * Math.PI.toFloat() * 0.25f)
        val inScatter = (color + sunScatter) * scatterAmount
        return transmittance to inScatter
    }

    /** Composites fog over [sceneColor] for one pixel. */
    public fun composite(
        sceneColor: Vec3,
        origin: Vec3,
        direction: Vec3,
        distance: Float,
    ): Vec3 {
        val (transmittance, inScatter) = apply(origin.y, direction.y, distance, direction)
        return sceneColor * transmittance + inScatter
    }
}

/** Simple analytic atmosphere: Rayleigh-ish gradient + sun disc + horizon haze. */
public data class AtmosphereSettings(
    public val sunDirection: Vec3 = Vec3(-0.45f, 0.85f, 0.35f),
    public val sunColor: Vec3 = Vec3(8f, 7.2f, 6f),
    public val rayleighStrength: Float = 1f,
    public val turbidity: Float = 2f,
) {
    /** Sky radiance in [direction] (unit). Deterministic closed-form approximation. */
    public fun skyRadiance(direction: Vec3): Vec3 {
        val sun = sunDirection.normalized()
        val mu = direction.dot(sun)
        val up = max(direction.y, 0f)
        // Rayleigh optical depth grows toward the horizon.
        val airMass = 1f / (up + 0.15f)
        val rayleigh = Vec3(0.10f, 0.22f, 0.55f) * rayleighStrength
        val extinction =
            Vec3(
                kotlin.math.exp(-rayleigh.x * airMass * 0.35f),
                kotlin.math.exp(-rayleigh.y * airMass * 0.35f),
                kotlin.math.exp(-rayleigh.z * airMass * 0.35f),
            )
        val phase = 0.75f * (1f + mu * mu)
        var sky =
            Vec3(
                rayleigh.x * phase * (1f - extinction.x),
                rayleigh.y * phase * (1f - extinction.y),
                rayleigh.z * phase * (1f - extinction.z),
            ) * 2.2f
        // Mie haze around the sun (turbidity-driven forward scattering).
        val g = 0.76f
        val miePhase =
            (1f - g * g) / (
                4f * Math.PI.toFloat() *
                    (1f + g * g - 2f * g * mu).pow(1.5f).coerceAtLeast(1e-5f)
            )
        sky += Vec3(0.9f, 0.85f, 0.8f) * (miePhase * turbidity * 0.08f * up.coerceAtLeast(0.05f))
        // Sun disc.
        val disc = smoothStep(0.9993f, 0.9997f, mu)
        sky += sunColor * disc
        // Below horizon: fade to ground bounce.
        if (direction.y < 0f) {
            val t = min(1f, -direction.y * 3f)
            sky = sky.lerp(Vec3(0.28f, 0.25f, 0.22f), t)
        }
        return sky
    }

    private fun smoothStep(
        edge0: Float,
        edge1: Float,
        x: Float,
    ): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /** Bakes this atmosphere into an equirect [EnvironmentMap] for IBL. */
    public fun bakeEnvironment(
        width: Int = 64,
        height: Int = 32,
    ): EnvironmentMap {
        val pixels = FloatArray(width * height * 3)
        for (y in 0 until height) {
            val phi = (y + 0.5f) / height * Math.PI.toFloat()
            for (x in 0 until width) {
                val theta = ((x + 0.5f) / width - 0.5f) * 2f * Math.PI.toFloat()
                val dir = Vec3(sin(phi) * cos(theta), cos(phi), sin(phi) * sin(theta))
                val color = skyRadiance(dir)
                val i = (y * width + x) * 3
                pixels[i] = color.x
                pixels[i + 1] = color.y
                pixels[i + 2] = color.z
            }
        }
        return EnvironmentMap(width, height, pixels)
    }
}

package dev.ma3d.renderpbr

import dev.ma3d.math.MathKit
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import kotlin.math.max
import kotlin.math.pow

/**
 * Metallic-roughness PBR material (glTF-style parameters).
 * [albedo] is linear-space base color; for metals it tints the specular reflection.
 * [roughness] and [metallic] are clamped to [0, 1] by the shading code, and a small
 * roughness floor is applied there so the GGX lobe never degenerates to a delta.
 */
public data class PbrMaterial(
    public val albedo: Color,
    public val metallic: Float = 0f,
    public val roughness: Float = 0.5f,
    public val emissive: Vec3 = Vec3.ZERO,
) {
    init {
        require(metallic in 0f..1f) { "metallic must be in [0, 1], got $metallic" }
        require(roughness in 0f..1f) { "roughness must be in [0, 1], got $roughness" }
    }
}

/** Directional light. [directionToLight] points from the surface toward the light. */
public class DirectionalLight(
    directionToLight: Vec3,
    public val color: Color = Color.WHITE,
    public val intensity: Float = 3f,
) {
    public val directionToLight: Vec3 = directionToLight.normalized()

    init {
        require(intensity >= 0f) { "intensity must be >= 0, got $intensity" }
    }

    /** Incident radiance of this light before the cosine term. */
    public fun radiance(): Vec3 = Vec3(color.r, color.g, color.b) * intensity
}

/**
 * Hemispheric ambient term used as an honest approximation of image-based lighting.
 *
 * This is NOT a real IBL: there is no environment map, no prefiltered mip chain and
 * no BRDF integration LUT. The environment is a two-color vertical gradient
 * ([skyColor] above, [groundColor] below, blended by the surface normal), diffuse
 * ambient is albedo times that gradient, and specular ambient is the gradient times
 * F0 scaled by (1 - roughness)^2. It keeps metals and shadowed areas from going
 * pure black, but it cannot reproduce environment reflections or occlusion.
 */
public data class HemisphereAmbient(
    public val skyColor: Vec3 = Vec3(0.35f, 0.45f, 0.65f),
    public val groundColor: Vec3 = Vec3(0.25f, 0.20f, 0.16f),
    public val intensity: Float = 0.6f,
) {
    /** Gradient irradiance approximation for a surface with the given [normal]. */
    public fun irradiance(normal: Vec3): Vec3 {
        val t = normal.y * 0.5f + 0.5f
        return groundColor.lerp(skyColor, t) * intensity
    }
}

/**
 * Cook-Torrance microfacet BRDF with GGX distribution, Smith geometry term
 * (Schlick-GGX approximation) and Schlick Fresnel. All vectors are unit length
 * and in world space; colors/radiance are linear HDR [Vec3] values.
 */
public object Brdf {
    /** Roughness floor so mirror-smooth surfaces keep a finite, integrable lobe. */
    public const val MIN_ROUGHNESS: Float = 0.045f

    /** Specular reflectance at normal incidence: 0.04 dielectric, albedo for metals. */
    public fun f0(material: PbrMaterial): Vec3 {
        val dielectric = Vec3(0.04f, 0.04f, 0.04f)
        val metal = Vec3(material.albedo.r, material.albedo.g, material.albedo.b)
        return dielectric.lerp(metal, material.metallic)
    }

    /** GGX/Trowbridge-Reitz normal distribution function. */
    public fun distributionGgx(
        normalDotHalf: Float,
        roughness: Float,
    ): Float {
        val alpha = effectiveRoughness(roughness).let { it * it }
        val alphaSq = alpha * alpha
        val denom = normalDotHalf * normalDotHalf * (alphaSq - 1f) + 1f
        return alphaSq / (MathKit.PI * denom * denom)
    }

    /** Schlick-GGX geometry shadowing/masking for one direction (direct-light k). */
    public fun geometrySchlickGgx(
        normalDotDir: Float,
        roughness: Float,
    ): Float {
        val r = effectiveRoughness(roughness) + 1f
        val k = r * r / 8f
        return normalDotDir / (normalDotDir * (1f - k) + k)
    }

    /** Smith geometry term combining view and light directions. */
    public fun geometrySmith(
        normalDotView: Float,
        normalDotLight: Float,
        roughness: Float,
    ): Float = geometrySchlickGgx(normalDotView, roughness) * geometrySchlickGgx(normalDotLight, roughness)

    /** Schlick Fresnel: reflectance rises to 1 at grazing angles. */
    public fun fresnelSchlick(
        cosTheta: Float,
        f0: Vec3,
    ): Vec3 {
        val factor = (1f - cosTheta.coerceIn(0f, 1f)).pow(5)
        return f0 + (Vec3.ONE - f0) * factor
    }

    /**
     * Outgoing radiance toward the viewer from one directional light, including the
     * cosine term. Returns zero when the light is behind the surface.
     */
    public fun evaluateDirect(
        material: PbrMaterial,
        albedo: Color,
        normal: Vec3,
        viewDir: Vec3,
        lightDir: Vec3,
        lightRadiance: Vec3,
    ): Vec3 {
        val normalDotLight = normal.dot(lightDir)
        if (normalDotLight <= 0f) return Vec3.ZERO
        val normalDotView = max(normal.dot(viewDir), 0f)
        val half = (viewDir + lightDir).normalized()
        val normalDotHalf = max(normal.dot(half), 0f)
        val viewDotHalf = max(viewDir.dot(half), 0f)

        val roughness = effectiveRoughness(material.roughness)
        val distribution = distributionGgx(normalDotHalf, roughness)
        val geometry = geometrySmith(normalDotView, normalDotLight, roughness)
        val fresnel = fresnelSchlick(viewDotHalf, f0(material.copy(albedo = albedo)))

        val specularDenominator = 4f * normalDotView * normalDotLight + 0.0001f
        val specular = fresnel * (distribution * geometry / specularDenominator)

        // Energy not reflected specularly can be diffusely scattered, except in metals.
        val diffuseWeight = (Vec3.ONE - fresnel) * (1f - material.metallic)
        val diffuse =
            Vec3(
                diffuseWeight.x * albedo.r,
                diffuseWeight.y * albedo.g,
                diffuseWeight.z * albedo.b,
            ) / MathKit.PI

        val brdf = diffuse + specular
        return Vec3(
            brdf.x * lightRadiance.x,
            brdf.y * lightRadiance.y,
            brdf.z * lightRadiance.z,
        ) * normalDotLight
    }

    /** Ambient outgoing radiance under the [HemisphereAmbient] approximation. */
    public fun evaluateAmbient(
        material: PbrMaterial,
        albedo: Color,
        normal: Vec3,
        ambient: HemisphereAmbient,
    ): Vec3 {
        val irradiance = ambient.irradiance(normal)
        val diffuse =
            Vec3(
                irradiance.x * albedo.r,
                irradiance.y * albedo.g,
                irradiance.z * albedo.b,
            ) * (1f - material.metallic)
        val gloss = 1f - effectiveRoughness(material.roughness)
        val specularF0 = f0(material.copy(albedo = albedo))
        val specular =
            Vec3(
                irradiance.x * specularF0.x,
                irradiance.y * specularF0.y,
                irradiance.z * specularF0.z,
            ) * (gloss * gloss)
        return diffuse + specular
    }

    private fun effectiveRoughness(roughness: Float): Float = roughness.coerceIn(MIN_ROUGHNESS, 1f)
}

/** HDR-to-LDR tone mapping operators, applied per channel in linear space. */
public enum class Tonemapper {
    /** Narkowicz fitted ACES filmic curve. */
    ACES,

    /** Simple x / (1 + x) curve. */
    REINHARD,

    /** No curve, just clamping. Useful for tests and debugging. */
    LINEAR,
    ;

    public fun map(value: Float): Float =
        when (this) {
            ACES -> aces(value)
            REINHARD -> if (value <= 0f) 0f else value / (1f + value)
            LINEAR -> value.coerceIn(0f, 1f)
        }

    public fun map(color: Vec3): Vec3 = Vec3(map(color.x), map(color.y), map(color.z))

    private fun aces(value: Float): Float {
        if (value <= 0f) return 0f
        val numerator = value * (2.51f * value + 0.03f)
        val denominator = value * (2.43f * value + 0.59f) + 0.14f
        return (numerator / denominator).coerceIn(0f, 1f)
    }
}

/** Linear-to-sRGB display encoding (piecewise IEC 61966-2-1 transfer function). */
public object Srgb {
    public fun encode(linear: Float): Float {
        val clamped = linear.coerceIn(0f, 1f)
        return if (clamped <= 0.0031308f) {
            clamped * 12.92f
        } else {
            1.055f * clamped.pow(1f / 2.4f) - 0.055f
        }
    }

    public fun encode(color: Vec3): Vec3 = Vec3(encode(color.x), encode(color.y), encode(color.z))

    /** Encodes one linear channel to a display byte value in [0, 255]. */
    public fun encodeToByte(linear: Float): Int = (encode(linear) * 255f + 0.5f).toInt().coerceIn(0, 255)
}

package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import kotlin.math.exp

/**
 * Knobs for one software render. [samplesPerPixel] > 1 enables deterministic
 * jittered supersampling: sample offsets come from a hash of (seed, pixel,
 * sample), never from a clock or a shared RNG, so the same scene, camera and
 * settings always produce bit-identical pixels on the same JVM.
 */
public data class RenderSettings(
    public val samplesPerPixel: Int = 1,
    public val seed: Long = 0L,
    public val shadowBias: Float = 0.001f,
    public val fogDensity: Float = 0.012f,
) {
    init {
        require(samplesPerPixel >= 1) { "samplesPerPixel must be >= 1, got $samplesPerPixel" }
        require(shadowBias >= 0f) { "shadowBias must be >= 0, got $shadowBias" }
        require(fogDensity >= 0f) { "fogDensity must be >= 0, got $fogDensity" }
    }
}

/**
 * Honest CPU renderer: per-pixel ray casting against analytic primitives with
 * Cook-Torrance GGX shading, raycast directional shadows and the hemisphere
 * ambient approximation documented in [HemisphereAmbient].
 *
 * There is no GPU path here and none is faked. This exists so Ma3d can produce
 * real PBR frames on machines without a GPU (CI, this VM) and so the material
 * model can be tested pixel-exactly before a Vulkan/OpenGL backend lands.
 * Cost is O(pixels * samples * primitives); keep resolutions modest.
 */
public class SoftwarePbrRenderer {
    public val name: String = "software-pbr-raycast"

    public fun render(
        scene: PbrScene,
        camera: FreeCamera,
        width: Int,
        height: Int,
        settings: RenderSettings = RenderSettings(),
    ): Framebuffer {
        require(width > 0 && height > 0) { "render size must be positive, got ${width}x$height" }
        val framebuffer = Framebuffer(width, height)
        val aspect = width.toFloat() / height.toFloat()
        for (y in 0 until height) {
            for (x in 0 until width) {
                var accumulated = Vec3.ZERO
                for (sample in 0 until settings.samplesPerPixel) {
                    val offsetU: Float
                    val offsetV: Float
                    if (settings.samplesPerPixel == 1) {
                        offsetU = 0.5f
                        offsetV = 0.5f
                    } else {
                        val jitter = jitterFor(settings.seed, x, y, sample)
                        offsetU = jitter.first
                        offsetV = jitter.second
                    }
                    val ray = camera.rayForUv((x + offsetU) / width, (y + offsetV) / height, aspect)
                    accumulated += shade(scene, ray, settings)
                }
                framebuffer.setPixel(x, y, accumulated / settings.samplesPerPixel.toFloat())
            }
        }
        return framebuffer
    }

    /** Shades one camera ray: surface PBR + shadow + fog, or sky gradient on a miss. */
    public fun shade(
        scene: PbrScene,
        ray: Ray,
        settings: RenderSettings = RenderSettings(),
    ): Vec3 {
        val hit = scene.closestHit(ray) ?: return scene.skyColor(ray.direction)
        val viewDir = -ray.direction
        var color =
            hit.material.emissive +
                Brdf.evaluateAmbient(hit.material, hit.albedo, hit.normal, scene.ambient)

        val lightDir = scene.light.directionToLight
        if (hit.normal.dot(lightDir) > 0f && !isShadowed(scene, hit, settings)) {
            color +=
                Brdf.evaluateDirect(
                    material = hit.material,
                    albedo = hit.albedo,
                    normal = hit.normal,
                    viewDir = viewDir,
                    lightDir = lightDir,
                    lightRadiance = scene.light.radiance(),
                )
        }

        if (settings.fogDensity > 0f) {
            val fogFactor = 1f - exp(-settings.fogDensity * hit.t)
            color = color.lerp(scene.skyHorizon, fogFactor.coerceIn(0f, 1f))
        }
        return color
    }

    /**
     * Raycast shadow test: true when any primitive blocks the path from the hit
     * point (offset along the normal by the bias) toward the directional light.
     * Hard shadows only; no penumbra, no shadow map.
     */
    public fun isShadowed(
        scene: PbrScene,
        hit: Hit,
        settings: RenderSettings = RenderSettings(),
    ): Boolean {
        val origin = hit.point + hit.normal * settings.shadowBias
        return scene.anyHit(origin, scene.light.directionToLight)
    }

    /** Deterministic [0, 1) jitter pair from a splitmix64-style integer hash. */
    private fun jitterFor(
        seed: Long,
        x: Int,
        y: Int,
        sample: Int,
    ): Pair<Float, Float> {
        var state =
            seed xor (x.toLong() * -7046029254386353131L) xor
                (y.toLong() * -4658895280553007687L) xor (sample.toLong() * -7723592293110705685L)
        state = splitmix(state)
        val u = ((state ushr 40).toFloat() / (1 shl 24).toFloat()).coerceIn(0f, 0.999999f)
        state = splitmix(state)
        val v = ((state ushr 40).toFloat() / (1 shl 24).toFloat()).coerceIn(0f, 0.999999f)
        return u to v
    }

    private fun splitmix(value: Long): Long {
        var z = value + -7046029254386353131L
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }
}

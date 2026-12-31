package dev.ma3d.renderpbr

import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** A light that can be evaluated at a surface point. */
public sealed interface SceneLight {
    public val color: Color
    public val intensity: Float
    public val castsShadow: Boolean

    /** Direction from [point] toward the light (unit) and distance to it. */
    public fun directionAndDistance(point: Vec3): Pair<Vec3, Float>

    /** Incident radiance at [point] before BRDF/cosine; zero when out of range/cone. */
    public fun radianceAt(point: Vec3): Vec3
}

private fun Color.scaled(scale: Float): Vec3 = Vec3(r * scale, g * scale, b * scale)

/** Physically-attenuated point light: radiance falls with 1/d^2, windowed at [range]. */
public data class PointLight(
    public val position: Vec3,
    override val color: Color = Color.WHITE,
    override val intensity: Float = 10f,
    public val range: Float = 0f,
    override val castsShadow: Boolean = true,
) : SceneLight {
    init {
        require(intensity >= 0f && range >= 0f) { "intensity/range must be >= 0" }
    }

    override fun directionAndDistance(point: Vec3): Pair<Vec3, Float> {
        val delta = position - point
        val distance = delta.length()
        val direction = if (distance == 0f) Vec3.UP else delta / distance
        return direction to distance
    }

    override fun radianceAt(point: Vec3): Vec3 {
        val distance = (position - point).length().coerceAtLeast(0.01f)
        var attenuation = 1f / (distance * distance)
        if (range > 0f) {
            val ratio = distance / range
            val window = (1f - ratio.pow(4)).coerceIn(0f, 1f)
            attenuation *= window * window
        }
        return color.scaled(intensity * attenuation)
    }
}

/** Spot light with smooth inner/outer cone falloff (glTF KHR_lights_punctual model). */
public data class SpotLight(
    public val position: Vec3,
    public val direction: Vec3,
    public val innerConeRadians: Float,
    public val outerConeRadians: Float,
    override val color: Color = Color.WHITE,
    override val intensity: Float = 10f,
    public val range: Float = 0f,
    override val castsShadow: Boolean = true,
) : SceneLight {
    init {
        require(innerConeRadians >= 0f && outerConeRadians >= innerConeRadians) {
            "require 0 <= inner <= outer cone"
        }
        require(outerConeRadians <= Math.PI.toFloat()) { "outer cone too wide" }
    }

    private val axis: Vec3 = direction.normalized()

    /** Cone factor in [0,1] for a point: 1 inside inner cone, 0 outside outer. */
    public fun coneFactor(point: Vec3): Float {
        val toPoint = point - position
        if (toPoint.lengthSquared() == 0f) return 1f
        val cosAngle = axis.dot(toPoint.normalized())
        val cosInner = cos(innerConeRadians)
        val cosOuter = cos(outerConeRadians)
        if (cosAngle <= cosOuter) return 0f
        if (cosAngle >= cosInner) return 1f
        val t = (cosAngle - cosOuter) / (cosInner - cosOuter)
        return t * t * (3f - 2f * t)
    }

    override fun directionAndDistance(point: Vec3): Pair<Vec3, Float> {
        val delta = position - point
        val distance = delta.length()
        return (if (distance == 0f) Vec3.UP else delta / distance) to distance
    }

    override fun radianceAt(point: Vec3): Vec3 {
        val factor = coneFactor(point)
        if (factor == 0f) return Vec3.ZERO
        val distance = (position - point).length().coerceAtLeast(0.01f)
        var attenuation = 1f / (distance * distance)
        if (range > 0f) {
            val ratio = distance / range
            val window = (1f - ratio.pow(4)).coerceIn(0f, 1f)
            attenuation *= window * window
        }
        return color.scaled(intensity * attenuation * factor)
    }
}

/** Directional light as a [SceneLight] (infinite distance, no attenuation). */
public data class DirectionalSceneLight(
    public val directionToLight: Vec3,
    override val color: Color = Color.WHITE,
    override val intensity: Float = 3f,
    override val castsShadow: Boolean = true,
) : SceneLight {
    private val unitDirection: Vec3 = directionToLight.normalized()

    override fun directionAndDistance(point: Vec3): Pair<Vec3, Float> = unitDirection to Float.POSITIVE_INFINITY

    override fun radianceAt(point: Vec3): Vec3 = color.scaled(intensity)
}

/**
 * Equirectangular environment map (linear HDR) with bilinear sampling and a
 * roughness-blurred mip approximation built by box downsampling. This is the
 * split-sum IBL approximation: prefiltered radiance by roughness level plus
 * the analytic BRDF integration term in [Ibl.brdfLutApprox].
 */
public class EnvironmentMap(
    public val width: Int,
    public val height: Int,
    pixels: FloatArray,
    buildMipChain: Boolean = true,
) {
    private val data: FloatArray = pixels.copyOf()
    private val mips: List<EnvironmentMap>

    init {
        require(width > 0 && height > 0) { "env size must be positive" }
        require(pixels.size == width * height * 3) { "env pixel count mismatch" }
        mips = if (buildMipChain) buildMips() else emptyList()
    }

    private fun buildMips(): List<EnvironmentMap> {
        val levels = mutableListOf<EnvironmentMap>()
        var current = this
        while (current.width > 1 && current.height > 1 && levels.size < 8) {
            val nw = max(1, current.width / 2)
            val nh = max(1, current.height / 2)
            val out = FloatArray(nw * nh * 3)
            for (y in 0 until nh) {
                for (x in 0 until nw) {
                    var r = 0f
                    var g = 0f
                    var b = 0f
                    var count = 0
                    for (dy in 0..1) {
                        for (dx in 0..1) {
                            val sx = minOf(current.width - 1, x * 2 + dx)
                            val sy = minOf(current.height - 1, y * 2 + dy)
                            val i = (sy * current.width + sx) * 3
                            r += current.data[i]
                            g += current.data[i + 1]
                            b += current.data[i + 2]
                            count++
                        }
                    }
                    val o = (y * nw + x) * 3
                    out[o] = r / count
                    out[o + 1] = g / count
                    out[o + 2] = b / count
                }
            }
            val next = EnvironmentMap.raw(nw, nh, out)
            levels.add(next)
            current = next
        }
        return levels
    }

    public val mipCount: Int get() = mips.size + 1

    /** Bilinear sample in direction [dir] (unit). u wraps, v clamps. */
    public fun sample(dir: Vec3): Vec3 {
        val u = atan2(dir.z, dir.x) / (2f * Math.PI.toFloat()) + 0.5f
        val v = acos(dir.y.coerceIn(-1f, 1f)) / Math.PI.toFloat()
        return sampleUv(u, v)
    }

    public fun sampleUv(
        u: Float,
        v: Float,
    ): Vec3 {
        val x = (u - kotlin.math.floor(u)) * width - 0.5f
        val y = (v.coerceIn(0f, 1f) * height - 0.5f).coerceIn(0f, height - 1f)
        val x0 = kotlin.math.floor(x).toInt()
        val y0 = kotlin.math.floor(y).toInt()
        val fx = x - x0
        val fy = y - y0

        fun texel(
            tx: Int,
            ty: Int,
        ): Vec3 {
            val wrappedX = ((tx % width) + width) % width
            val clampedY = ty.coerceIn(0, height - 1)
            val i = (clampedY * width + wrappedX) * 3
            return Vec3(data[i], data[i + 1], data[i + 2])
        }
        val top = texel(x0, y0).lerp(texel(x0 + 1, y0), fx)
        val bottom = texel(x0, y0 + 1).lerp(texel(x0 + 1, y0 + 1), fx)
        return top.lerp(bottom, fy)
    }

    /** Prefiltered sample: roughness 0 = sharp mip, 1 = blurriest, trilinear between mips. */
    public fun samplePrefiltered(
        dir: Vec3,
        roughness: Float,
    ): Vec3 {
        if (mips.isEmpty()) return sample(dir)
        val level = roughness.coerceIn(0f, 1f) * mips.size
        val lo = level.toInt().coerceIn(0, mips.size)
        val hi = minOf(mips.size, lo + 1)
        val frac = level - lo

        fun at(l: Int): Vec3 = if (l == 0) sample(dir) else mips[l - 1].sample(dir)
        return at(lo).lerp(at(hi), frac)
    }

    /** Mean radiance over the sphere, weighted by sin(theta) per row. */
    public fun averageRadiance(): Vec3 {
        var sum = Vec3.ZERO
        var weightSum = 0.0
        for (y in 0 until height) {
            val v = (y + 0.5f) / height
            val weight = sin(v * Math.PI.toFloat()).toDouble()
            for (x in 0 until width) {
                val i = (y * width + x) * 3
                sum += Vec3(data[i], data[i + 1], data[i + 2]) * weight.toFloat()
                weightSum += weight
            }
        }
        return sum * (1f / weightSum.toFloat())
    }

    public companion object {
        private fun raw(
            width: Int,
            height: Int,
            pixels: FloatArray,
        ): EnvironmentMap = EnvironmentMap(width, height, pixels, buildMipChain = false)

        /** Procedural sky env: gradient plus a sun disc toward [sunDirection]. */
        public fun proceduralSky(
            width: Int = 64,
            height: Int = 32,
            zenith: Vec3 = Vec3(0.18f, 0.32f, 0.62f),
            horizon: Vec3 = Vec3(0.72f, 0.78f, 0.86f),
            ground: Vec3 = Vec3(0.30f, 0.27f, 0.24f),
            sunDirection: Vec3 = Vec3(-0.45f, 0.85f, 0.35f),
            sunColor: Vec3 = Vec3(12f, 11f, 10f),
        ): EnvironmentMap {
            val sun = sunDirection.normalized()
            val pixels = FloatArray(width * height * 3)
            for (y in 0 until height) {
                val v = (y + 0.5f) / height
                val phi = v * Math.PI.toFloat()
                for (x in 0 until width) {
                    val u = (x + 0.5f) / width
                    val theta = (u - 0.5f) * 2f * Math.PI.toFloat()
                    val dir = Vec3(sin(phi) * cos(theta), cos(phi), sin(phi) * sin(theta))
                    var color =
                        if (dir.y >= 0f) {
                            horizon.lerp(zenith, minOf(1f, dir.y * 1.6f))
                        } else {
                            horizon.lerp(ground, minOf(1f, -dir.y * 2.5f))
                        }
                    val sunAmount = max(0f, dir.dot(sun)).pow(600f)
                    color += sunColor * sunAmount
                    val i = (y * width + x) * 3
                    pixels[i] = color.x
                    pixels[i + 1] = color.y
                    pixels[i + 2] = color.z
                }
            }
            return EnvironmentMap(width, height, pixels)
        }

        public fun constant(
            color: Vec3,
            width: Int = 8,
            height: Int = 4,
        ): EnvironmentMap {
            val pixels = FloatArray(width * height * 3)
            for (i in pixels.indices step 3) {
                pixels[i] = color.x
                pixels[i + 1] = color.y
                pixels[i + 2] = color.z
            }
            return EnvironmentMap(width, height, pixels)
        }
    }
}

/** Split-sum IBL evaluation against an [EnvironmentMap]. */
public object Ibl {
    /**
     * Analytic approximation of the BRDF integration LUT (Karis 2013 fit):
     * returns (scale, bias) so specular = prefiltered * (F0 * scale + bias).
     */
    public fun brdfLutApprox(
        normalDotView: Float,
        roughness: Float,
    ): Pair<Float, Float> {
        val r = roughness.coerceIn(0f, 1f)
        val ndv = normalDotView.coerceIn(0f, 1f)
        // Polynomial fit of the GGX split-sum integral (documented approximation).
        val a = 1f - r * (0.55f + 0.35f * r)
        val scale = (a * (0.35f + 0.65f * ndv)).coerceIn(0f, 1f)
        val bias = ((1f - ndv).pow(3) * (1f - r) * 0.25f).coerceIn(0f, 1f)
        return scale to bias
    }

    /** Full ambient term: diffuse irradiance + prefiltered specular. */
    public fun evaluate(
        env: EnvironmentMap,
        material: PbrMaterial,
        albedo: Color,
        normal: Vec3,
        viewDir: Vec3,
        intensity: Float = 1f,
    ): Vec3 {
        val irradiance = env.samplePrefiltered(normal, 1f)
        val diffuse =
            Vec3(
                irradiance.x * albedo.r,
                irradiance.y * albedo.g,
                irradiance.z * albedo.b,
            ) * (1f - material.metallic)
        val reflection = reflectVec(-viewDir, normal)
        val prefiltered = env.samplePrefiltered(reflection, material.roughness)
        val ndv = max(normal.dot(viewDir), 0f)
        val (scale, bias) = brdfLutApprox(ndv, material.roughness)
        val f0 = Brdf.f0(material.copy(albedo = albedo))
        val specular =
            Vec3(
                prefiltered.x * (f0.x * scale + bias),
                prefiltered.y * (f0.y * scale + bias),
                prefiltered.z * (f0.z * scale + bias),
            )
        return (diffuse + specular) * intensity
    }
}

/** Deterministic low-discrepancy / hash sampling helpers for the ray tracer. */
public object Sampler {
    /** Radical inverse (van der Corput) in base [base]. */
    public fun radicalInverse(
        index: Int,
        base: Int,
    ): Float {
        require(base >= 2) { "base must be >= 2" }
        var i = index
        var result = 0f
        var fraction = 1f / base
        while (i > 0) {
            result += fraction * (i % base)
            i /= base
            fraction /= base
        }
        return result
    }

    /** Hammersley point i of n in [0,1)^2. */
    public fun hammersley(
        i: Int,
        n: Int,
    ): Pair<Float, Float> {
        require(n > 0 && i in 0 until n) { "bad hammersley index" }
        return (i.toFloat() / n) to radicalInverse(i, 2)
    }

    /** Cosine-weighted hemisphere direction about [normal] from uniform u,v. */
    public fun cosineHemisphere(
        normal: Vec3,
        u: Float,
        v: Float,
    ): Vec3 {
        val r = sqrt(u)
        val theta = 2f * Math.PI.toFloat() * v
        val x = r * cos(theta)
        val y = r * sin(theta)
        val z = sqrt(max(0f, 1f - u))
        val (tangent, bitangent) = tangentBasis(normal)
        return (tangent * x + bitangent * y + normal * z).normalized()
    }

    /** Uniform direction in a cone around [axis] with cos(halfAngle) = [cosHalfAngle]. */
    public fun coneDirection(
        axis: Vec3,
        cosHalfAngle: Float,
        u: Float,
        v: Float,
    ): Vec3 {
        val cosTheta = 1f - u * (1f - cosHalfAngle)
        val sinTheta = sqrt(max(0f, 1f - cosTheta * cosTheta))
        val phi = 2f * Math.PI.toFloat() * v
        val (tangent, bitangent) = tangentBasis(axis)
        return (
            tangent * (sinTheta * cos(phi)) + bitangent * (sinTheta * sin(phi)) +
                axis * cosTheta
        ).normalized()
    }

    /** Orthonormal tangent/bitangent pair for a unit normal (Duff et al.). */
    public fun tangentBasis(normal: Vec3): Pair<Vec3, Vec3> {
        val sign = if (normal.z >= 0f) 1f else -1f
        val a = -1f / (sign + normal.z)
        val b = normal.x * normal.y * a
        val tangent = Vec3(1f + sign * normal.x * normal.x * a, sign * b, -sign * normal.x)
        val bitangent = Vec3(b, sign + normal.y * normal.y * a, -normal.y)
        return tangent.normalized() to bitangent.normalized()
    }

    /** Integer hash to [0,1): deterministic across platforms (PCG-style mix). */
    public fun hash01(seed: Long): Float {
        var z = seed + -7046029254386353131L
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        z = z xor (z ushr 31)
        return ((z ushr 40) and 0xFFFFFF).toFloat() / 0x1000000.toFloat()
    }
}

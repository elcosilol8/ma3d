package dev.ma3d.renderpbr

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * Render-depth systems that run on the CPU today and map 1:1 to GPU passes
 * later: irradiance probes (SH L2), lightmap atlas + baker, froxel
 * volumetrics, projected decals, cascaded shadow maps and TAA with motion
 * vectors. Everything is deterministic and allocation-conscious so the same
 * code can bake offline or feed the command-buffer backend per frame.
 */

/** Order-2 spherical harmonics irradiance: 9 RGB coefficients. */
public class SphericalHarmonicsL2(
    coefficients: Array<Vec3> = Array(9) { Vec3.ZERO },
) {
    public val coefficients: Array<Vec3> = coefficients.copyOf()

    init {
        require(coefficients.size == 9) { "SH L2 needs 9 coefficients" }
    }

    public operator fun plus(other: SphericalHarmonicsL2): SphericalHarmonicsL2 =
        SphericalHarmonicsL2(Array(9) { coefficients[it] + other.coefficients[it] })

    public operator fun times(scale: Float): SphericalHarmonicsL2 = SphericalHarmonicsL2(Array(9) { coefficients[it] * scale })

    public fun lerp(
        other: SphericalHarmonicsL2,
        t: Float,
    ): SphericalHarmonicsL2 = SphericalHarmonicsL2(Array(9) { coefficients[it].lerp(other.coefficients[it], t) })

    /** Adds radiance arriving from [direction] (unit, pointing toward the light). */
    public fun addDirectional(
        direction: Vec3,
        radiance: Vec3,
        weight: Float = 1f,
    ) {
        val basis = basis(direction)
        for (i in 0 until 9) {
            coefficients[i] = coefficients[i] + radiance * (basis[i] * weight)
        }
    }

    /** Diffuse irradiance for a surface with [normal] (cosine convolution applied). */
    public fun irradiance(normal: Vec3): Vec3 {
        val basis = basis(normal)
        var result = Vec3.ZERO
        for (i in 0 until 9) {
            result += coefficients[i] * (basis[i] * CONVOLUTION[i])
        }
        return Vec3(max(0f, result.x), max(0f, result.y), max(0f, result.z))
    }

    public fun dominantDirection(): Vec3 {
        val direction =
            Vec3(
                coefficients[3].x + coefficients[3].y + coefficients[3].z,
                coefficients[1].x + coefficients[1].y + coefficients[1].z,
                coefficients[2].x + coefficients[2].y + coefficients[2].z,
            )
        return if (direction.lengthSquared() < 1e-12f) Vec3.UP else direction.normalized()
    }

    public fun isFinite(): Boolean = coefficients.all { it.isFinite() }

    public companion object {
        private val CONVOLUTION =
            floatArrayOf(
                3.141593f,
                2.094395f,
                2.094395f,
                2.094395f,
                0.785398f,
                0.785398f,
                0.785398f,
                0.785398f,
                0.785398f,
            )

        /** Real SH basis up to band 2 (y-up ordering used by most engines). */
        public fun basis(direction: Vec3): FloatArray {
            val x = direction.x
            val y = direction.y
            val z = direction.z
            return floatArrayOf(
                0.282095f,
                0.488603f * y,
                0.488603f * z,
                0.488603f * x,
                1.092548f * x * y,
                1.092548f * y * z,
                0.315392f * (3f * z * z - 1f),
                1.092548f * x * z,
                0.546274f * (x * x - y * y),
            )
        }

        public fun constant(radiance: Vec3): SphericalHarmonicsL2 {
            val sh = SphericalHarmonicsL2()
            sh.coefficients[0] = radiance * (4f * 3.141593f * 0.282095f)
            return sh
        }

        /** Projects sampled environment radiance (direction, radiance, solid angle). */
        public fun project(samples: List<Triple<Vec3, Vec3, Float>>): SphericalHarmonicsL2 {
            val sh = SphericalHarmonicsL2()
            for ((direction, radiance, solidAngle) in samples) {
                sh.addDirectional(direction.normalized(), radiance, solidAngle)
            }
            return sh
        }
    }
}

/** Regular grid of irradiance probes with trilinear sampling and normal bias. */
public class IrradianceProbeGrid(
    public val boundsMin: Vec3,
    public val boundsMax: Vec3,
    public val resolution: Triple<Int, Int, Int>,
) {
    init {
        require(resolution.first > 0 && resolution.second > 0 && resolution.third > 0) { "resolution must be positive" }
        require(boundsMax.x > boundsMin.x && boundsMax.y > boundsMin.y && boundsMax.z > boundsMin.z) { "bounds must be non-empty" }
    }

    private val probes = Array(resolution.first * resolution.second * resolution.third) { SphericalHarmonicsL2() }
    private val validity = FloatArray(probes.size) { 1f }

    public val probeCount: Int get() = probes.size
    public val memoryBytes: Long get() = probeCount * 9L * 3L * 4L

    public fun probePosition(
        x: Int,
        y: Int,
        z: Int,
    ): Vec3 {
        fun axis(
            minValue: Float,
            maxValue: Float,
            index: Int,
            count: Int,
        ): Float = if (count == 1) (minValue + maxValue) * 0.5f else minValue + (maxValue - minValue) * index / (count - 1)
        return Vec3(
            axis(boundsMin.x, boundsMax.x, x, resolution.first),
            axis(boundsMin.y, boundsMax.y, y, resolution.second),
            axis(boundsMin.z, boundsMax.z, z, resolution.third),
        )
    }

    private fun index(
        x: Int,
        y: Int,
        z: Int,
    ): Int = (z * resolution.second + y) * resolution.first + x

    public fun setProbe(
        x: Int,
        y: Int,
        z: Int,
        sh: SphericalHarmonicsL2,
        validity: Float = 1f,
    ) {
        val at = index(x, y, z)
        probes[at] = sh
        this.validity[at] = validity.coerceIn(0f, 1f)
    }

    public fun probe(
        x: Int,
        y: Int,
        z: Int,
    ): SphericalHarmonicsL2 = probes[index(x, y, z)]

    /** Bakes every probe with a caller-supplied radiance integrator. */
    public fun bake(integrator: (Vec3) -> SphericalHarmonicsL2) {
        for (z in 0 until resolution.third) {
            for (y in 0 until resolution.second) {
                for (x in 0 until resolution.first) {
                    probes[index(x, y, z)] = integrator(probePosition(x, y, z))
                }
            }
        }
    }

    /**
     * Trilinear irradiance at [position], offset along [normal] by
     * [normalBias] to reduce leaking through thin geometry. Probes with low
     * validity (inside geometry) are down-weighted and renormalized.
     */
    public fun sampleIrradiance(
        position: Vec3,
        normal: Vec3,
        normalBias: Float = 0.1f,
    ): Vec3 {
        val biased = position + normal * normalBias

        fun axisCoord(
            value: Float,
            minValue: Float,
            maxValue: Float,
            count: Int,
        ): Float = if (count == 1) 0f else ((value - minValue) / (maxValue - minValue) * (count - 1)).coerceIn(0f, (count - 1).toFloat())
        val fx = axisCoord(biased.x, boundsMin.x, boundsMax.x, resolution.first)
        val fy = axisCoord(biased.y, boundsMin.y, boundsMax.y, resolution.second)
        val fz = axisCoord(biased.z, boundsMin.z, boundsMax.z, resolution.third)
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val z0 = floor(fz).toInt()
        val x1 = min(resolution.first - 1, x0 + 1)
        val y1 = min(resolution.second - 1, y0 + 1)
        val z1 = min(resolution.third - 1, z0 + 1)
        val tx = fx - x0
        val ty = fy - y0
        val tz = fz - z0
        var result = Vec3.ZERO
        var weightSum = 0f
        for ((cx, wx) in listOf(x0 to 1f - tx, x1 to tx)) {
            for ((cy, wy) in listOf(y0 to 1f - ty, y1 to ty)) {
                for ((cz, wz) in listOf(z0 to 1f - tz, z1 to tz)) {
                    val at = index(cx, cy, cz)
                    val weight = wx * wy * wz * validity[at]
                    if (weight <= 0f) continue
                    result += probes[at].irradiance(normal) * weight
                    weightSum += weight
                }
            }
        }
        return if (weightSum > 0f) result / weightSum else Vec3.ZERO
    }
}

public data class LightmapRect(
    public val id: Int,
    public val x: Int,
    public val y: Int,
    public val width: Int,
    public val height: Int,
) {
    /** UV transform (offset, scale) mapping chart UV [0,1] into the atlas. */
    public fun uvTransform(
        atlasWidth: Int,
        atlasHeight: Int,
    ): Pair<Vec2, Vec2> =
        Vec2(x.toFloat() / atlasWidth, y.toFloat() / atlasHeight) to
            Vec2(width.toFloat() / atlasWidth, height.toFloat() / atlasHeight)
}

/** Shelf packer for lightmap charts with padding; reports occupancy. */
public class LightmapAtlas(
    public val width: Int,
    public val height: Int,
    public val padding: Int = 2,
) {
    init {
        require(width > 0 && height > 0 && padding >= 0) { "atlas size/padding out of range" }
    }

    private var shelfY = padding
    private var shelfX = padding
    private var shelfHeight = 0
    private var nextId = 0
    private val rects = ArrayList<LightmapRect>()

    public val placedRects: List<LightmapRect> get() = rects.toList()
    public val occupancy: Float
        get() = rects.sumOf { it.width * it.height }.toFloat() / (width * height)

    /** Places a chart, or returns null when the atlas is full. */
    public fun pack(
        chartWidth: Int,
        chartHeight: Int,
    ): LightmapRect? {
        require(chartWidth > 0 && chartHeight > 0) { "chart size must be positive" }
        if (chartWidth + 2 * padding > width || chartHeight + 2 * padding > height) return null
        if (shelfX + chartWidth + padding > width) {
            shelfY += shelfHeight + padding
            shelfX = padding
            shelfHeight = 0
        }
        if (shelfY + chartHeight + padding > height) return null
        val rect = LightmapRect(nextId++, shelfX, shelfY, chartWidth, chartHeight)
        rects.add(rect)
        shelfX += chartWidth + padding
        shelfHeight = max(shelfHeight, chartHeight)
        return rect
    }

    public fun reset() {
        shelfY = padding
        shelfX = padding
        shelfHeight = 0
        nextId = 0
        rects.clear()
    }
}

public data class BakeLight(
    public val position: Vec3,
    public val color: Vec3,
    public val intensity: Float,
    public val range: Float = 0f,
    public val directional: Boolean = false,
    public val directionToLight: Vec3 = Vec3.UP,
)

/**
 * CPU lightmap baker: direct lighting with shadow rays through a caller
 * occluder callback, plus hemisphere ambient, plus gutter dilation so
 * bilinear filtering at chart borders does not bleed black.
 */
public object LightmapBaker {
    public fun bake(
        positions: Array<Vec3?>,
        normals: Array<Vec3>,
        width: Int,
        height: Int,
        lights: List<BakeLight>,
        ambient: HemisphereAmbient = HemisphereAmbient(),
        occluded: (origin: Vec3, direction: Vec3, maxDistance: Float) -> Boolean = { _, _, _ -> false },
        shadowBias: Float = 0.01f,
    ): Array<Vec3> {
        require(positions.size == width * height && normals.size == width * height) { "bake buffers must match extent" }
        val out = Array(width * height) { Vec3.ZERO }
        for (i in positions.indices) {
            val position = positions[i] ?: continue
            val normal = normals[i].normalized()
            var irradiance = ambient.irradiance(normal)
            for (light in lights) {
                val toLight: Vec3
                val attenuation: Float
                val maxDistance: Float
                if (light.directional) {
                    toLight = light.directionToLight.normalized()
                    attenuation = 1f
                    maxDistance = 1e6f
                } else {
                    val delta = light.position - position
                    val distance = delta.length()
                    if (distance < 1e-6f) continue
                    if (light.range > 0f && distance > light.range) continue
                    toLight = delta / distance
                    val rangeFade = if (light.range > 0f) (1f - distance / light.range).pow(2) else 1f
                    attenuation = rangeFade / max(0.01f, distance * distance)
                    maxDistance = distance
                }
                val nDotL = normal.dot(toLight)
                if (nDotL <= 0f) continue
                val origin = position + normal * shadowBias
                if (occluded(origin, toLight, maxDistance - shadowBias)) continue
                irradiance += light.color * (light.intensity * attenuation * nDotL)
            }
            out[i] = irradiance
        }
        return dilate(out, positions, width, height, iterations = 4)
    }

    /** Floods empty texels from filled neighbors (gutter dilation). */
    public fun dilate(
        values: Array<Vec3>,
        filled: Array<Vec3?>,
        width: Int,
        height: Int,
        iterations: Int,
    ): Array<Vec3> {
        val result = values.copyOf()
        val isFilled = BooleanArray(width * height) { filled[it] != null }
        repeat(iterations) {
            val additions = ArrayList<Pair<Int, Vec3>>()
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val at = y * width + x
                    if (isFilled[at]) continue
                    var sum = Vec3.ZERO
                    var count = 0
                    for ((dx, dy) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                        val nx = x + dx
                        val ny = y + dy
                        if (nx in 0 until width && ny in 0 until height && isFilled[ny * width + nx]) {
                            sum += result[ny * width + nx]
                            count++
                        }
                    }
                    if (count > 0) additions.add(at to sum / count.toFloat())
                }
            }
            for ((at, value) in additions) {
                result[at] = value
                isFilled[at] = true
            }
        }
        return result
    }
}

public data class VolumetricSettings(
    public val density: Float = 0.02f,
    public val heightFalloff: Float = 0.1f,
    public val baseHeight: Float = 0f,
    public val scatteringAlbedo: Vec3 = Vec3(0.9f, 0.92f, 0.95f),
    public val phaseG: Float = 0.3f,
    public val ambient: Vec3 = Vec3(0.05f, 0.06f, 0.08f),
) {
    init {
        require(density >= 0f && phaseG in -0.99f..0.99f) { "volumetric settings out of range" }
    }

    public fun densityAt(position: Vec3): Float = density * exp(-heightFalloff * max(0f, position.y - baseHeight))

    /** Henyey-Greenstein phase function. */
    public fun phase(cosTheta: Float): Float {
        val g = phaseG
        val denom = 1f + g * g - 2f * g * cosTheta
        return (1f - g * g) / (4f * 3.141593f * denom.pow(1.5f))
    }
}

public data class VolumetricResult(
    public val inScattering: Vec3,
    public val transmittance: Float,
) {
    public fun applyTo(sceneColor: Vec3): Vec3 = sceneColor * transmittance + inScattering
}

/** Ray-marched froxel volumetrics with exponential height fog. */
public class VolumetricFog(
    public val settings: VolumetricSettings = VolumetricSettings(),
) {
    /**
     * Integrates scattering along a view ray. [lightDirection] points toward
     * the sun; [shadowed] optionally reports sun occlusion at a position.
     */
    public fun integrate(
        origin: Vec3,
        direction: Vec3,
        maxDistance: Float,
        sunColor: Vec3,
        lightDirection: Vec3,
        steps: Int = 32,
        shadowed: (Vec3) -> Boolean = { false },
    ): VolumetricResult {
        require(maxDistance > 0f && steps > 0) { "integrate range/steps must be positive" }
        val dir = direction.normalized()
        val stepSize = maxDistance / steps
        val cosTheta = dir.dot(lightDirection.normalized())
        val phase = settings.phase(cosTheta)
        var transmittance = 1f
        var inScattering = Vec3.ZERO
        for (step in 0 until steps) {
            val distance = (step + 0.5f) * stepSize
            val position = origin + dir * distance
            val sigma = settings.densityAt(position)
            if (sigma <= 0f) continue
            val stepTransmittance = exp(-sigma * stepSize)
            val sun = if (shadowed(position)) Vec3.ZERO else sunColor * phase
            val source = (sun + settings.ambient) * sigma
            inScattering += source * (transmittance * (1f - stepTransmittance) / sigma)
            transmittance *= stepTransmittance
            if (transmittance < 0.001f) break
        }
        return VolumetricResult(inScattering, transmittance)
    }

    /**
     * Builds a froxel grid (x, y, log-depth slices) of accumulated
     * scattering/transmittance in camera space, ready for trilinear lookup.
     */

    @Suppress("LongParameterList")
    public fun buildFroxels(
        cameraPosition: Vec3,
        forward: Vec3,
        right: Vec3,
        up: Vec3,
        tanHalfFovY: Float,
        aspect: Float,
        near: Float,
        far: Float,
        gridX: Int = 16,
        gridY: Int = 9,
        gridZ: Int = 16,
        sunColor: Vec3,
        lightDirection: Vec3,
    ): FroxelGrid {
        val data = Array(gridX * gridY * gridZ) { VolumetricResult(Vec3.ZERO, 1f) }
        for (z in 0 until gridZ) {
            val sliceNear = froxelDepth(z, gridZ, near, far)
            val sliceFar = froxelDepth(z + 1, gridZ, near, far)
            for (y in 0 until gridY) {
                for (x in 0 until gridX) {
                    val ndcX = (x + 0.5f) / gridX * 2f - 1f
                    val ndcY = (y + 0.5f) / gridY * 2f - 1f
                    val direction = (forward + right * (ndcX * tanHalfFovY * aspect) + up * (ndcY * tanHalfFovY)).normalized()
                    val previous = if (z == 0) VolumetricResult(Vec3.ZERO, 1f) else data[((z - 1) * gridY + y) * gridX + x]
                    val segment =
                        integrate(
                            cameraPosition + direction * sliceNear,
                            direction,
                            sliceFar - sliceNear,
                            sunColor,
                            lightDirection,
                            steps = 4,
                        )
                    data[(z * gridY + y) * gridX + x] =
                        VolumetricResult(
                            previous.inScattering + segment.inScattering * previous.transmittance,
                            previous.transmittance * segment.transmittance,
                        )
                }
            }
        }
        return FroxelGrid(gridX, gridY, gridZ, near, far, data)
    }

    public companion object {
        /** Exponential slice distribution: more resolution near the camera. */
        public fun froxelDepth(
            slice: Int,
            gridZ: Int,
            near: Float,
            far: Float,
        ): Float = near * (far / near).pow(slice.toFloat() / gridZ)

        public fun depthToSlice(
            depth: Float,
            gridZ: Int,
            near: Float,
            far: Float,
        ): Float = (ln(depth / near) / ln(far / near) * gridZ).coerceIn(0f, (gridZ - 1).toFloat())
    }
}

public class FroxelGrid(
    public val gridX: Int,
    public val gridY: Int,
    public val gridZ: Int,
    public val near: Float,
    public val far: Float,
    private val data: Array<VolumetricResult>,
) {
    /** Trilinear sample at NDC x/y in [-1, 1] and view depth. */
    public fun sample(
        ndcX: Float,
        ndcY: Float,
        depth: Float,
    ): VolumetricResult {
        val fx = ((ndcX * 0.5f + 0.5f) * gridX - 0.5f).coerceIn(0f, (gridX - 1).toFloat())
        val fy = ((ndcY * 0.5f + 0.5f) * gridY - 0.5f).coerceIn(0f, (gridY - 1).toFloat())
        val fz = VolumetricFog.depthToSlice(max(near, depth), gridZ, near, far)
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val z0 = floor(fz).toInt()
        val x1 = min(gridX - 1, x0 + 1)
        val y1 = min(gridY - 1, y0 + 1)
        val z1 = min(gridZ - 1, z0 + 1)

        fun at(
            x: Int,
            y: Int,
            z: Int,
        ): VolumetricResult = data[(z * gridY + y) * gridX + x]

        fun lerpResult(
            a: VolumetricResult,
            b: VolumetricResult,
            t: Float,
        ): VolumetricResult =
            VolumetricResult(a.inScattering.lerp(b.inScattering, t), a.transmittance + (b.transmittance - a.transmittance) * t)
        val tx = fx - x0
        val ty = fy - y0
        val tz = fz - z0
        val c00 = lerpResult(at(x0, y0, z0), at(x1, y0, z0), tx)
        val c10 = lerpResult(at(x0, y1, z0), at(x1, y1, z0), tx)
        val c01 = lerpResult(at(x0, y0, z1), at(x1, y0, z1), tx)
        val c11 = lerpResult(at(x0, y1, z1), at(x1, y1, z1), tx)
        return lerpResult(lerpResult(c00, c10, ty), lerpResult(c01, c11, ty), tz)
    }
}

/** Oriented-box projected decal with angle and edge fading. */
public class Decal(
    public val center: Vec3,
    public val axisX: Vec3,
    public val axisY: Vec3,
    public val axisZ: Vec3,
    public val halfExtents: Vec3,
    public val color: Color,
    public val opacity: Float = 1f,
    public val priority: Int = 0,
    public val angleFadePower: Float = 1f,
) {
    init {
        require(halfExtents.x > 0f && halfExtents.y > 0f && halfExtents.z > 0f) { "half extents must be positive" }
        require(opacity in 0f..1f) { "opacity must be in [0, 1]" }
    }

    private val normalizedX = axisX.normalized()
    private val normalizedY = axisY.normalized()
    private val normalizedZ = axisZ.normalized()

    public data class Projection(
        public val uv: Vec2,
        public val fade: Float,
    )

    /** Projects a surface point into decal space; null when outside the box. */
    public fun project(
        point: Vec3,
        normal: Vec3,
    ): Projection? {
        val local = point - center
        val lx = local.dot(normalizedX) / halfExtents.x
        val ly = local.dot(normalizedY) / halfExtents.y
        val lz = local.dot(normalizedZ) / halfExtents.z
        if (abs(lx) > 1f || abs(ly) > 1f || abs(lz) > 1f) return null
        val facing = abs(normal.normalized().dot(normalizedZ))
        val angleFade = facing.pow(angleFadePower)
        val edgeFade = (1f - abs(lx)).coerceIn(0f, 1f) * (1f - abs(ly)).coerceIn(0f, 1f)
        val fade = opacity * angleFade * min(1f, edgeFade * 4f)
        return Projection(Vec2(lx * 0.5f + 0.5f, ly * 0.5f + 0.5f), fade)
    }

    public companion object {
        /** Applies decals in priority order over a base albedo. */
        public fun applyAll(
            decals: List<Decal>,
            point: Vec3,
            normal: Vec3,
            baseAlbedo: Color,
        ): Color {
            var result = baseAlbedo
            for (decal in decals.sortedBy { it.priority }) {
                val projection = decal.project(point, normal) ?: continue
                result = result.lerp(decal.color, projection.fade)
            }
            return result
        }
    }
}

public data class ShadowCascade(
    public val index: Int,
    public val splitNear: Float,
    public val splitFar: Float,
    public val viewProjection: Mat4,
    public val texelWorldSize: Float,
)

/**
 * Cascaded shadow map fitting: practical split scheme (log/uniform blend),
 * orthographic fit to each frustum slice, texel snapping to stop shimmer,
 * and PCF sampling of CPU depth arrays.
 */
public class CascadedShadowMaps(
    public val cascadeCount: Int = 4,
    public val shadowMapSize: Int = 2048,
    public val lambda: Float = 0.7f,
) {
    init {
        require(cascadeCount in 1..8) { "cascadeCount must be in 1..8" }
        require(shadowMapSize > 0) { "shadowMapSize must be positive" }
        require(lambda in 0f..1f) { "lambda must be in [0, 1]" }
    }

    /** Split distances (cascade far planes) for a camera near/far range. */
    public fun splits(
        near: Float,
        far: Float,
    ): FloatArray {
        require(near > 0f && far > near) { "require 0 < near < far" }
        return FloatArray(cascadeCount) { i ->
            val fraction = (i + 1).toFloat() / cascadeCount
            val log = near * (far / near).pow(fraction)
            val uniform = near + (far - near) * fraction
            if (i == cascadeCount - 1) far else lambda * log + (1f - lambda) * uniform
        }
    }

    public fun cascadeForDepth(
        depth: Float,
        splits: FloatArray,
    ): Int {
        for (i in splits.indices) if (depth <= splits[i]) return i
        return splits.size - 1
    }

    /**
     * Fits one cascade: frustum slice corners in world space are projected
     * into light space, bounded, snapped to texel increments and turned into
     * an orthographic view-projection matrix.
     */

    @Suppress("LongParameterList")
    public fun fitCascade(
        index: Int,
        splitNear: Float,
        splitFar: Float,
        cameraPosition: Vec3,
        cameraForward: Vec3,
        cameraRight: Vec3,
        cameraUp: Vec3,
        tanHalfFovY: Float,
        aspect: Float,
        lightDirection: Vec3,
    ): ShadowCascade {
        val forward = cameraForward.normalized()
        val corners = ArrayList<Vec3>()
        for (depth in floatArrayOf(splitNear, splitFar)) {
            val center = cameraPosition + forward * depth
            val halfHeight = tanHalfFovY * depth
            val halfWidth = halfHeight * aspect
            for (sx in floatArrayOf(-1f, 1f)) {
                for (sy in floatArrayOf(-1f, 1f)) {
                    corners.add(center + cameraRight * (sx * halfWidth) + cameraUp * (sy * halfHeight))
                }
            }
        }
        val centroid = corners.fold(Vec3.ZERO) { acc, corner -> acc + corner } / corners.size.toFloat()
        val radius = corners.maxOf { it.distanceTo(centroid) }
        val lightDir = lightDirection.normalized()
        val lightUp = if (abs(lightDir.y) > 0.99f) Vec3.UNIT_Z else Vec3.UP
        val lightRight = lightUp.cross(lightDir).normalized()
        val trueUp = lightDir.cross(lightRight)
        val texelWorldSize = radius * 2f / shadowMapSize

        fun snap(value: Float): Float = floor(value / texelWorldSize) * texelWorldSize
        val snappedCenter =
            lightRight * snap(centroid.dot(lightRight)) +
                trueUp * snap(centroid.dot(trueUp)) + lightDir * centroid.dot(lightDir)
        val eye = snappedCenter - lightDir * (radius + 1f)
        val view = lookAtMatrix(eye, snappedCenter, trueUp)
        val projection = orthographicMatrix(-radius, radius, -radius, radius, 0.1f, radius * 2f + 2f)
        return ShadowCascade(index, splitNear, splitFar, projection * view, texelWorldSize)
    }

    public fun fitAll(
        near: Float,
        far: Float,
        cameraPosition: Vec3,
        cameraForward: Vec3,
        cameraRight: Vec3,
        cameraUp: Vec3,
        tanHalfFovY: Float,
        aspect: Float,
        lightDirection: Vec3,
    ): List<ShadowCascade> {
        val splitDistances = splits(near, far)
        var previous = near
        return splitDistances.mapIndexed { index, splitFar ->
            val cascade =
                fitCascade(
                    index,
                    previous,
                    splitFar,
                    cameraPosition,
                    cameraForward,
                    cameraRight,
                    cameraUp,
                    tanHalfFovY,
                    aspect,
                    lightDirection,
                )
            previous = splitFar
            cascade
        }
    }

    /** Slope-scaled depth bias for a surface. */
    public fun bias(
        normal: Vec3,
        lightDirection: Vec3,
        cascade: ShadowCascade,
        baseBias: Float = 0.0005f,
    ): Float {
        val nDotL = max(0f, normal.normalized().dot(lightDirection.normalized()))
        val slope = sqrt(max(0f, 1f - nDotL * nDotL)) / max(0.05f, nDotL)
        return baseBias + slope * cascade.texelWorldSize * 0.5f
    }

    /** PCF visibility (1 = lit) sampling a row-major depth array in [0, 1]. */
    public fun samplePcf(
        depthMap: FloatArray,
        size: Int,
        uv: Vec2,
        receiverDepth: Float,
        bias: Float,
        radius: Int = 1,
    ): Float {
        require(depthMap.size == size * size) { "depth map size mismatch" }
        if (uv.x < 0f || uv.x > 1f || uv.y < 0f || uv.y > 1f) return 1f
        val centerX = (uv.x * size).toInt()
        val centerY = (uv.y * size).toInt()
        var lit = 0
        var total = 0
        for (dy in -radius..radius) {
            for (dx in -radius..radius) {
                val x = (centerX + dx).coerceIn(0, size - 1)
                val y = (centerY + dy).coerceIn(0, size - 1)
                if (receiverDepth - bias <= depthMap[y * size + x]) lit++
                total++
            }
        }
        return lit.toFloat() / total
    }

    /** Projects a world point into cascade UV + depth. */
    public fun project(
        cascade: ShadowCascade,
        worldPoint: Vec3,
    ): Triple<Vec2, Float, Boolean> {
        val clip = cascade.viewProjection.transformPoint(worldPoint)
        val uv = Vec2(clip.x * 0.5f + 0.5f, 0.5f - clip.y * 0.5f)
        val depth = clip.z * 0.5f + 0.5f
        val inside = uv.x in 0f..1f && uv.y in 0f..1f && depth in 0f..1f
        return Triple(uv, depth, inside)
    }
}

internal fun lookAtMatrix(
    eye: Vec3,
    target: Vec3,
    up: Vec3,
): Mat4 {
    val forward = (target - eye).normalized()
    val right = forward.cross(up).normalized()
    val trueUp = right.cross(forward)
    return Mat4.of(
        floatArrayOf(
            right.x,
            right.y,
            right.z,
            -right.dot(eye),
            trueUp.x,
            trueUp.y,
            trueUp.z,
            -trueUp.dot(eye),
            -forward.x,
            -forward.y,
            -forward.z,
            forward.dot(eye),
            0f,
            0f,
            0f,
            1f,
        ),
    )
}

internal fun orthographicMatrix(
    left: Float,
    right: Float,
    bottom: Float,
    top: Float,
    near: Float,
    far: Float,
): Mat4 =
    Mat4.of(
        floatArrayOf(
            2f / (right - left),
            0f,
            0f,
            -(right + left) / (right - left),
            0f,
            2f / (top - bottom),
            0f,
            -(top + bottom) / (top - bottom),
            0f,
            0f,
            -2f / (far - near),
            -(far + near) / (far - near),
            0f,
            0f,
            0f,
            1f,
        ),
    )

/** Halton low-discrepancy sequence used for TAA sub-pixel jitter. */
public object HaltonSequence {
    public fun radicalInverse(
        index: Int,
        base: Int,
    ): Float {
        var result = 0f
        var fraction = 1f / base
        var i = index
        while (i > 0) {
            result += fraction * (i % base)
            i /= base
            fraction /= base
        }
        return result
    }

    /** Jitter offset in pixels, centered on zero, for frame [index] of [count]. */
    public fun jitter(
        index: Int,
        count: Int = 8,
    ): Vec2 {
        require(count > 0) { "jitter count must be positive" }
        val sample = (index % count) + 1
        return Vec2(radicalInverse(sample, 2) - 0.5f, radicalInverse(sample, 3) - 0.5f)
    }
}

/** Per-pixel motion vectors (current UV minus previous UV). */
public class MotionVectorField(
    public val width: Int,
    public val height: Int,
) {
    public val vectors: Array<Vec2> = Array(width * height) { Vec2.ZERO }

    public fun set(
        x: Int,
        y: Int,
        vector: Vec2,
    ) {
        vectors[y * width + x] = vector
    }

    public fun get(
        x: Int,
        y: Int,
    ): Vec2 = vectors[y * width + x]

    public fun maxMagnitude(): Float = vectors.maxOf { it.length() }

    public fun meanMagnitude(): Float = vectors.sumOf { it.length().toDouble() }.toFloat() / vectors.size

    /**
     * Dilates vectors by closest depth in a 3x3 neighborhood so foreground
     * motion wins at silhouettes (standard TAA velocity dilation).
     */

    @Suppress("NestedBlockDepth")
    public fun dilateByDepth(depth: FloatArray): MotionVectorField {
        require(depth.size == width * height) { "depth size mismatch" }
        val out = MotionVectorField(width, height)
        for (y in 0 until height) {
            for (x in 0 until width) {
                var bestVector = get(x, y)
                var bestDepth = depth[y * width + x]
                for (dy in -1..1) {
                    for (dx in -1..1) {
                        val nx = x + dx
                        val ny = y + dy
                        if (nx in 0 until width && ny in 0 until height) {
                            val candidateDepth = depth[ny * width + nx]
                            if (candidateDepth < bestDepth) {
                                bestDepth = candidateDepth
                                bestVector = get(nx, ny)
                            }
                        }
                    }
                }
                out.set(x, y, bestVector)
            }
        }
        return out
    }

    public companion object {
        /** Motion vector from clip-space positions in two frames. */
        public fun fromClipPositions(
            currentClip: dev.ma3d.math.Vec4,
            previousClip: dev.ma3d.math.Vec4,
        ): Vec2 {
            fun toUv(clip: dev.ma3d.math.Vec4): Vec2 = Vec2(clip.x / clip.w * 0.5f + 0.5f, 0.5f - clip.y / clip.w * 0.5f)
            return toUv(currentClip) - toUv(previousClip)
        }
    }
}

/**
 * Temporal anti-aliasing resolve: history reprojection by motion vectors,
 * 3x3 neighborhood color clamping, depth-based disocclusion rejection and
 * velocity-aware blending weight.
 */
public class TaaResolver(
    public val width: Int,
    public val height: Int,
    public val historyWeight: Float = 0.9f,
) {
    init {
        require(width > 0 && height > 0) { "extent must be positive" }
        require(historyWeight in 0f..0.99f) { "historyWeight must be in [0, 0.99]" }
    }

    private var history: Array<Vec3>? = null
    private var historyDepth: FloatArray? = null
    public var frameIndex: Int = 0
        private set

    public fun reset() {
        history = null
        historyDepth = null
        frameIndex = 0
    }

    public fun resolve(
        current: Array<Vec3>,
        motion: MotionVectorField,
        depth: FloatArray,
    ): Array<Vec3> {
        require(current.size == width * height && depth.size == width * height) { "buffer size mismatch" }
        val previous = history
        val previousDepth = historyDepth
        val out = Array(width * height) { Vec3.ZERO }
        if (previous == null || previousDepth == null) {
            current.copyInto(out)
        } else {
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val at = y * width + x
                    val vector = motion.get(x, y)
                    val historyX = x - vector.x * width
                    val historyY = y - vector.y * height
                    val hx = floor(historyX + 0.5f).toInt()
                    val hy = floor(historyY + 0.5f).toInt()
                    if (hx !in 0 until width || hy !in 0 until height) {
                        out[at] = current[at]
                        continue
                    }
                    val historyAt = hy * width + hx
                    val depthDelta = abs(depth[at] - previousDepth[historyAt])
                    if (depthDelta > 0.05f * max(1f, depth[at])) {
                        out[at] = current[at]
                        continue
                    }
                    val clamped = clampToNeighborhood(current, x, y, previous[historyAt])
                    val speed = vector.length()
                    val weight = historyWeight * exp(-speed * 40f).coerceIn(0.5f, 1f)
                    out[at] = current[at].lerp(clamped, weight)
                }
            }
        }
        history = out.copyOf()
        historyDepth = depth.copyOf()
        frameIndex++
        return out
    }

    private fun clampToNeighborhood(
        current: Array<Vec3>,
        x: Int,
        y: Int,
        historyColor: Vec3,
    ): Vec3 {
        var minColor = Vec3(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        var maxColor = Vec3(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (dy in -1..1) {
            for (dx in -1..1) {
                val nx = (x + dx).coerceIn(0, width - 1)
                val ny = (y + dy).coerceIn(0, height - 1)
                val color = current[ny * width + nx]
                minColor = minColor.componentMin(color)
                maxColor = maxColor.componentMax(color)
            }
        }
        return Vec3(
            historyColor.x.coerceIn(minColor.x, maxColor.x),
            historyColor.y.coerceIn(minColor.y, maxColor.y),
            historyColor.z.coerceIn(minColor.z, maxColor.z),
        )
    }
}

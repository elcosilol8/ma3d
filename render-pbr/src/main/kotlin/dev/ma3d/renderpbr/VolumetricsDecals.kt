package dev.ma3d.renderpbr

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.render.Color
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/*
 * Froxel volumetrics and projected decals: CPU definitions with the
 * exact layouts the GPU passes consume.
 *
 * Volumetrics: the frustum is divided into a froxel grid (tiles x
 * exponential depth slices, same distribution as clustered lights).
 * Each froxel stores extinction + in-scattered radiance from analytic
 * density volumes and lights with a Henyey-Greenstein phase function;
 * a front-to-back integration produces per-slice transmittance and
 * accumulated scattering, which the composite samples by view depth.
 * Temporal reprojection of the froxel grid is modelled as exponential
 * accumulation with a validity weight.
 *
 * Decals: oriented boxes projected onto scene surfaces. Evaluation at
 * a surface point transforms into decal space, fades at box edges and
 * by angle between surface and decal normals, and blends material
 * channels (albedo, roughness, metallic, normal perturbation, emissive)
 * in priority order. The atlas allocator packs decal textures.
 */

/** Froxel grid shape and depth distribution. */
public data class FroxelGridConfig(
    public val tilesX: Int = 160,
    public val tilesY: Int = 90,
    public val depthSlices: Int = 64,
    public val near: Float = 0.1f,
    public val far: Float = 120f,
) {
    init {
        require(tilesX > 0 && tilesY > 0 && depthSlices > 0) { "grid dimensions must be positive" }
        require(near > 0f && far > near) { "require 0 < near < far" }
    }

    public val froxelCount: Int
        get() = tilesX * tilesY * depthSlices

    /** std430 bytes: vec4 (scattering rgb, extinction) per froxel. */
    public val bufferBytes: Long
        get() = froxelCount.toLong() * 16L

    public fun sliceDepth(slice: Int): Float {
        require(slice in 0..depthSlices) { "slice $slice out of range" }
        return near * (far / near).pow(slice.toFloat() / depthSlices)
    }

    public fun sliceThickness(slice: Int): Float = sliceDepth(slice + 1) - sliceDepth(slice)

    public fun sliceForDepth(depth: Float): Int {
        if (depth <= near) return 0
        if (depth >= far) return depthSlices - 1
        val fraction = ln(depth / near) / ln(far / near)
        return (fraction * depthSlices).toInt().coerceIn(0, depthSlices - 1)
    }

    public fun index(
        tileX: Int,
        tileY: Int,
        slice: Int,
    ): Int {
        require(tileX in 0 until tilesX && tileY in 0 until tilesY && slice in 0 until depthSlices) {
            "froxel ($tileX,$tileY,$slice) outside grid"
        }
        return (slice * tilesY + tileY) * tilesX + tileX
    }
}

/** Analytic density volume contributing extinction + emission. */
public sealed interface DensityVolume {
    public fun densityAt(point: Vec3): Float

    public val albedo: Vec3
    public val emission: Vec3

    /** Uniform fog with exponential height falloff. */
    public data class HeightFog(
        public val baseDensity: Float,
        public val heightFalloff: Float,
        public val baseHeight: Float = 0f,
        override val albedo: Vec3 = Vec3.ONE,
        override val emission: Vec3 = Vec3.ZERO,
    ) : DensityVolume {
        init {
            require(baseDensity >= 0f && heightFalloff >= 0f) { "density/falloff must be >= 0" }
        }

        override fun densityAt(point: Vec3): Float = baseDensity * exp(-heightFalloff * max(point.y - baseHeight, 0f))
    }

    /** Soft-edged sphere of fog/smoke. */
    public data class Sphere(
        public val center: Vec3,
        public val radius: Float,
        public val density: Float,
        public val softness: Float = 0.35f,
        override val albedo: Vec3 = Vec3.ONE,
        override val emission: Vec3 = Vec3.ZERO,
    ) : DensityVolume {
        init {
            require(radius > 0f && density >= 0f) { "radius > 0, density >= 0 required" }
            require(softness in 0f..1f) { "softness must be in [0, 1]" }
        }

        override fun densityAt(point: Vec3): Float {
            val distance = point.distanceTo(center)
            if (distance >= radius) return 0f
            val inner = radius * (1f - softness)
            if (distance <= inner) return density
            val t = (distance - inner) / max(radius - inner, 1e-5f)
            val smooth = 1f - t * t * (3f - 2f * t)
            return density * smooth
        }
    }

    /** Axis-aligned box with soft edges (interior dust, light shafts). */
    public data class Box(
        public val min: Vec3,
        public val max: Vec3,
        public val density: Float,
        public val softness: Float = 0.5f,
        override val albedo: Vec3 = Vec3.ONE,
        override val emission: Vec3 = Vec3.ZERO,
    ) : DensityVolume {
        init {
            require(density >= 0f && softness >= 0f) { "density/softness must be >= 0" }
            require(max.x > min.x && max.y > min.y && max.z > min.z) { "box max must exceed min" }
        }

        override fun densityAt(point: Vec3): Float {
            fun axisFade(
                value: Float,
                low: Float,
                high: Float,
            ): Float {
                if (softness == 0f) return if (value in low..high) 1f else 0f
                val fadeIn = ((value - (low - softness)) / softness).coerceIn(0f, 1f)
                val fadeOut = (((high + softness) - value) / softness).coerceIn(0f, 1f)
                return min(fadeIn, fadeOut)
            }
            val fade =
                axisFade(point.x, min.x, max.x) *
                    axisFade(point.y, min.y, max.y) *
                    axisFade(point.z, min.z, max.z)
            return density * fade
        }
    }
}

/** Light injected into the froxel grid. */
public sealed interface VolumetricLight {
    public val radiance: Vec3

    public data class Directional(
        /** Direction toward the light, unit. */
        public val directionToLight: Vec3,
        override val radiance: Vec3,
    ) : VolumetricLight

    public data class Point(
        public val position: Vec3,
        override val radiance: Vec3,
        public val range: Float = 0f,
    ) : VolumetricLight {
        init {
            require(range >= 0f) { "range must be >= 0" }
        }
    }
}

/** Henyey-Greenstein phase function and friends. */
public object PhaseFunction {
    /**
     * HG phase for anisotropy [g] in (-1, 1): positive g scatters
     * forward (fog, smoke), negative backward. [cosTheta] is the cosine
     * between view direction and direction to light.
     */
    public fun henyeyGreenstein(
        cosTheta: Float,
        g: Float,
    ): Float {
        require(g > -1f && g < 1f) { "g must be in (-1, 1)" }
        val g2 = g * g
        val denominator = (1f + g2 - 2f * g * cosTheta).pow(1.5f)
        return (1f - g2) / (4f * Math.PI.toFloat() * max(denominator, 1e-6f))
    }

    /** Isotropic phase: 1/(4pi). */
    public fun isotropic(): Float = 1f / (4f * Math.PI.toFloat())

    /** Beer-Lambert transmittance over [distance] at [extinction]. */
    public fun transmittance(
        extinction: Float,
        distance: Float,
    ): Float = exp(-max(extinction, 0f) * max(distance, 0f))
}

/** Integrated froxel column result for one tile. */
public class FroxelIntegration(
    public val config: FroxelGridConfig,
    /** Accumulated in-scattering up to each slice, per froxel. */
    public val accumulatedScattering: Array<Vec3>,
    /** Transmittance from camera to the far side of each slice. */
    public val transmittance: FloatArray,
) {
    /** Composite values for a surface at [depth] in tile ([tileX], [tileY]). */
    public fun sample(
        tileX: Int,
        tileY: Int,
        depth: Float,
    ): Pair<Vec3, Float> {
        val slice = config.sliceForDepth(depth)
        val index = config.index(tileX, tileY, slice)
        return accumulatedScattering[index] to transmittance[index]
    }

    /** Applies fog to [surfaceColor]: color * T + inScattering. */
    public fun composite(
        surfaceColor: Vec3,
        tileX: Int,
        tileY: Int,
        depth: Float,
    ): Vec3 {
        val (scattering, transmittance) = sample(tileX, tileY, depth)
        return surfaceColor * transmittance + scattering
    }
}

/**
 * Froxel volumetric solver. [inject] evaluates density volumes and
 * lights at froxel centres (world positions from the inverse
 * view-projection); [integrate] marches front-to-back. Both are pure
 * functions of their inputs — the GPU compute passes mirror them.
 */
public class FroxelVolumetrics(
    public val config: FroxelGridConfig,
    public val anisotropyG: Float = 0.3f,
) {
    init {
        require(anisotropyG > -1f && anisotropyG < 1f) { "anisotropyG must be in (-1, 1)" }
    }

    /** Per-froxel extinction coefficient. */
    public val extinction: FloatArray = FloatArray(config.froxelCount)

    /** Per-froxel in-scattered radiance per unit length. */
    public val scattering: Array<Vec3> = Array(config.froxelCount) { Vec3.ZERO }

    /**
     * World position of a froxel centre. [inverseViewProjection] maps
     * NDC to world; depth slices are exponential in view depth, so the
     * centre depth is the geometric mean of the slice bounds and the
     * NDC z is derived from the projection's near/far.
     */
    public fun froxelCenterWorld(
        tileX: Int,
        tileY: Int,
        slice: Int,
        inverseViewProjection: Mat4,
    ): Vec3 {
        val u = (tileX + 0.5f) / config.tilesX
        val v = (tileY + 0.5f) / config.tilesY
        val depth = sqrt(config.sliceDepth(slice) * config.sliceDepth(slice + 1))
        // OpenGL-style NDC z for view depth d: z = (f+n)/(f-n) - 2fn/((f-n)d)
        val ndcZ =
            (config.far + config.near) / (config.far - config.near) -
                2f * config.far * config.near / ((config.far - config.near) * depth)
        val ndc = Vec3(u * 2f - 1f, 1f - v * 2f, ndcZ)
        return inverseViewProjection.transformPoint(ndc)
    }

    /**
     * Fills extinction/scattering from [volumes] and [lights].
     * [cameraPosition] gives the view direction per froxel for the
     * phase function. [shadowed] optionally reports light occlusion at
     * a point (1 = fully shadowed) per light index.
     */
    @Suppress("LongMethod")
    public fun inject(
        volumes: List<DensityVolume>,
        lights: List<VolumetricLight>,
        cameraPosition: Vec3,
        inverseViewProjection: Mat4,
        shadowed: ((Vec3, Int) -> Float)? = null,
    ) {
        for (slice in 0 until config.depthSlices) {
            for (tileY in 0 until config.tilesY) {
                for (tileX in 0 until config.tilesX) {
                    val index = config.index(tileX, tileY, slice)
                    val center =
                        froxelCenterWorld(tileX, tileY, slice, inverseViewProjection)
                    var totalExtinction = 0f
                    var weightedAlbedo = Vec3.ZERO
                    var emission = Vec3.ZERO
                    for (volume in volumes) {
                        val density = volume.densityAt(center)
                        if (density <= 0f) continue
                        totalExtinction += density
                        weightedAlbedo += volume.albedo * density
                        emission += volume.emission * density
                    }
                    extinction[index] = totalExtinction
                    if (totalExtinction <= 0f) {
                        scattering[index] = Vec3.ZERO
                        continue
                    }
                    val albedo = weightedAlbedo * (1f / totalExtinction)
                    val viewDir = (center - cameraPosition).normalized()
                    var incident = emission
                    lights.forEachIndexed { lightIndex, light ->
                        val shadow = shadowed?.invoke(center, lightIndex) ?: 0f
                        if (shadow >= 1f) return@forEachIndexed
                        val (directionToLight, radiance) =
                            when (light) {
                                is VolumetricLight.Directional ->
                                    light.directionToLight.normalized() to light.radiance
                                is VolumetricLight.Point -> {
                                    val delta = light.position - center
                                    val distance = max(delta.length(), 0.01f)
                                    var attenuation = 1f / (distance * distance)
                                    if (light.range > 0f) {
                                        val ratio = distance / light.range
                                        val window = (1f - ratio.pow(4)).coerceIn(0f, 1f)
                                        attenuation *= window * window
                                    }
                                    (delta / distance) to light.radiance * attenuation
                                }
                            }
                        val cosTheta = viewDir.dot(directionToLight)
                        val phase = PhaseFunction.henyeyGreenstein(cosTheta, anisotropyG)
                        incident += radiance * (phase * (1f - shadow))
                    }
                    scattering[index] =
                        Vec3(
                            albedo.x * incident.x,
                            albedo.y * incident.y,
                            albedo.z * incident.z,
                        ) * totalExtinction
                }
            }
        }
    }

    /** Front-to-back integration along each tile column. */
    public fun integrate(): FroxelIntegration {
        val accumulated = Array(config.froxelCount) { Vec3.ZERO }
        val transmittance = FloatArray(config.froxelCount)
        for (tileY in 0 until config.tilesY) {
            for (tileX in 0 until config.tilesX) {
                var runningTransmittance = 1f
                var runningScattering = Vec3.ZERO
                for (slice in 0 until config.depthSlices) {
                    val index = config.index(tileX, tileY, slice)
                    val thickness = config.sliceThickness(slice)
                    val sliceTransmittance =
                        PhaseFunction.transmittance(extinction[index], thickness)
                    // In-scattering generated inside this slice, attenuated
                    // by everything in front of it.
                    val sliceScattering =
                        scattering[index] *
                            ((1f - sliceTransmittance) / max(extinction[index], 1e-5f))
                    runningScattering += sliceScattering * runningTransmittance
                    runningTransmittance *= sliceTransmittance
                    accumulated[index] = runningScattering
                    transmittance[index] = runningTransmittance
                }
            }
        }
        return FroxelIntegration(config, accumulated, transmittance)
    }

    /** Exponential temporal accumulation toward [previous] (same grid). */
    public fun accumulateTemporal(
        previous: FroxelVolumetrics,
        weight: Float,
    ) {
        require(previous.config == config) { "temporal history grid must match" }
        require(weight in 0f..1f) { "weight must be in [0, 1]" }
        for (index in extinction.indices) {
            extinction[index] =
                previous.extinction[index] * weight + extinction[index] * (1f - weight)
            scattering[index] =
                previous.scattering[index].lerp(scattering[index], 1f - weight)
        }
    }

    /** std430 packing: vec4(scattering.rgb, extinction) per froxel. */
    public fun packBuffer(): ByteArray {
        val buffer = ByteBuffer.allocate(config.bufferBytes.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        for (index in extinction.indices) {
            val value = scattering[index]
            buffer.putFloat(value.x)
            buffer.putFloat(value.y)
            buffer.putFloat(value.z)
            buffer.putFloat(extinction[index])
        }
        return buffer.array()
    }

    public fun meanExtinction(): Float = if (extinction.isEmpty()) 0f else extinction.average().toFloat()
}

/** Material channels a decal can modify. */
public data class DecalMaterial(
    public val albedo: Color = Color.WHITE,
    public val roughness: Float = 0.8f,
    public val metallic: Float = 0f,
    public val emissive: Vec3 = Vec3.ZERO,
    /** Tangent-space normal perturbation strength, 0 = none. */
    public val normalStrength: Float = 0f,
    public val opacity: Float = 1f,
) {
    init {
        require(roughness in 0f..1f && metallic in 0f..1f) { "roughness/metallic must be in [0, 1]" }
        require(opacity in 0f..1f) { "opacity must be in [0, 1]" }
    }
}

/**
 * Projected decal: an oriented box; surfaces inside it receive the
 * material, faded at the box faces and where the surface turns away
 * from the decal's projection direction.
 */
public class ProjectedDecal(
    public val id: Int,
    public val center: Vec3,
    /** Orthonormal basis: right, up, projection direction (into surface). */
    public val right: Vec3,
    public val up: Vec3,
    public val forward: Vec3,
    /** Half extents along right/up/forward. */
    public val halfExtents: Vec3,
    public val material: DecalMaterial,
    /** Higher priority decals blend last (on top). */
    public val priority: Int = 0,
    /** Cosine below which the decal fades out on angled surfaces. */
    public val angleFadeCos: Float = 0.25f,
    /** Edge fade width as a fraction of half extents, 0..0.5. */
    public val edgeFade: Float = 0.15f,
) {
    init {
        require(halfExtents.x > 0f && halfExtents.y > 0f && halfExtents.z > 0f) {
            "halfExtents must be positive"
        }
        require(edgeFade in 0f..0.5f) { "edgeFade must be in [0, 0.5]" }
        require(angleFadeCos in -1f..1f) { "angleFadeCos must be in [-1, 1]" }
    }

    /** Point in decal space, each component in [-1, 1] inside the box. */
    public fun toDecalSpace(point: Vec3): Vec3 {
        val delta = point - center
        return Vec3(
            delta.dot(right.normalized()) / halfExtents.x,
            delta.dot(up.normalized()) / halfExtents.y,
            delta.dot(forward.normalized()) / halfExtents.z,
        )
    }

    public fun contains(point: Vec3): Boolean {
        val local = toDecalSpace(point)
        return abs(local.x) <= 1f && abs(local.y) <= 1f && abs(local.z) <= 1f
    }

    /** Decal UV (0..1) for a surface point, or null outside the box. */
    public fun uvAt(point: Vec3): Vec2? {
        val local = toDecalSpace(point)
        if (abs(local.x) > 1f || abs(local.y) > 1f || abs(local.z) > 1f) return null
        return Vec2(local.x * 0.5f + 0.5f, local.y * 0.5f + 0.5f)
    }

    /**
     * Blend weight at a surface point with [surfaceNormal]: box edge
     * fade x angle fade x opacity. Zero outside the box.
     */
    public fun weightAt(
        point: Vec3,
        surfaceNormal: Vec3,
    ): Float {
        val local = toDecalSpace(point)
        if (abs(local.x) > 1f || abs(local.y) > 1f || abs(local.z) > 1f) return 0f

        fun edge(component: Float): Float {
            if (edgeFade == 0f) return 1f
            val distance = 1f - abs(component)
            return (distance / edgeFade).coerceIn(0f, 1f)
        }
        val edgeWeight = edge(local.x) * edge(local.y) * edge(local.z)
        // Surface facing the projector: normal opposite forward.
        val facing = surfaceNormal.normalized().dot(forward.normalized() * -1f)
        val angleWeight =
            ((facing - angleFadeCos) / max(1f - angleFadeCos, 1e-5f)).coerceIn(0f, 1f)
        return edgeWeight * angleWeight * material.opacity
    }

    public companion object {
        /** Decal projected down -forward onto a surface at [center]. */
        public fun facing(
            id: Int,
            center: Vec3,
            surfaceNormal: Vec3,
            size: Vec3,
            material: DecalMaterial,
            priority: Int = 0,
        ): ProjectedDecal {
            val forward = surfaceNormal.normalized() * -1f
            val helper = if (abs(forward.y) > 0.9f) Vec3.UNIT_X else Vec3.UP
            val right = helper.cross(forward).normalized()
            val up = forward.cross(right).normalized()
            return ProjectedDecal(
                id = id,
                center = center,
                right = right,
                up = up,
                forward = forward,
                halfExtents = size * 0.5f,
                material = material,
                priority = priority,
            )
        }
    }
}

/** Result of applying decals to a base material. */
public data class DecalBlendResult(
    public val albedo: Color,
    public val roughness: Float,
    public val metallic: Float,
    public val emissive: Vec3,
    public val normalStrength: Float,
    public val appliedDecalIds: List<Int>,
)

/** Applies a decal stack to surface points in priority order. */
public class DecalStack(
    decals: List<ProjectedDecal>,
) {
    public val decals: List<ProjectedDecal> =
        decals.sortedWith(compareBy({ it.priority }, { it.id }))

    public val size: Int
        get() = decals.size

    public fun evaluate(
        point: Vec3,
        surfaceNormal: Vec3,
        base: DecalMaterial,
    ): DecalBlendResult {
        var albedo = base.albedo
        var roughness = base.roughness
        var metallic = base.metallic
        var emissive = base.emissive
        var normalStrength = base.normalStrength
        val applied = mutableListOf<Int>()
        for (decal in decals) {
            val weight = decal.weightAt(point, surfaceNormal)
            if (weight <= 0f) continue
            applied += decal.id
            val material = decal.material
            albedo = albedo.lerp(material.albedo, weight)
            roughness += (material.roughness - roughness) * weight
            metallic += (material.metallic - metallic) * weight
            emissive = emissive.lerp(material.emissive, weight)
            normalStrength += (material.normalStrength - normalStrength) * weight
        }
        return DecalBlendResult(albedo, roughness, metallic, emissive, normalStrength, applied)
    }

    /** Decals whose box contains [point], in blend order. */
    public fun decalsAt(point: Vec3): List<ProjectedDecal> = decals.filter { it.contains(point) }
}

/** Shelf-packed atlas for decal textures. */
public class DecalAtlas(
    public val width: Int,
    public val height: Int,
    public val padding: Int = 2,
) {
    init {
        require(width > 0 && height > 0 && padding >= 0) { "atlas size/padding invalid" }
    }

    public data class Placement(
        public val decalId: Int,
        public val x: Int,
        public val y: Int,
        public val width: Int,
        public val height: Int,
    ) {
        public fun uvOffset(
            atlasWidth: Int,
            atlasHeight: Int,
        ): Vec2 = Vec2(x.toFloat() / atlasWidth, y.toFloat() / atlasHeight)

        public fun uvScale(
            atlasWidth: Int,
            atlasHeight: Int,
        ): Vec2 = Vec2(width.toFloat() / atlasWidth, height.toFloat() / atlasHeight)
    }

    private val placements = mutableMapOf<Int, Placement>()
    private var shelfY: Int = padding
    private var shelfX: Int = padding
    private var shelfHeight: Int = 0

    public val placedCount: Int
        get() = placements.size

    public val occupancy: Float
        get() {
            val used = placements.values.sumOf { it.width.toLong() * it.height }
            return used.toFloat() / (width.toLong() * height)
        }

    /** Places a decal texture; null when the atlas is full. */
    public fun place(
        decalId: Int,
        decalWidth: Int,
        decalHeight: Int,
    ): Placement? {
        require(decalWidth > 0 && decalHeight > 0) { "decal size must be positive" }
        placements[decalId]?.let { return it }
        if (decalWidth + padding * 2 > width || decalHeight + padding * 2 > height) return null
        if (shelfX + decalWidth + padding > width) {
            shelfY += shelfHeight + padding
            shelfX = padding
            shelfHeight = 0
        }
        if (shelfY + decalHeight + padding > height) return null
        val placement = Placement(decalId, shelfX, shelfY, decalWidth, decalHeight)
        placements[decalId] = placement
        shelfX += decalWidth + padding
        shelfHeight = max(shelfHeight, decalHeight)
        return placement
    }

    public fun placementOf(decalId: Int): Placement? = placements[decalId]

    public fun clear() {
        placements.clear()
        shelfY = padding
        shelfX = padding
        shelfHeight = 0
    }
}

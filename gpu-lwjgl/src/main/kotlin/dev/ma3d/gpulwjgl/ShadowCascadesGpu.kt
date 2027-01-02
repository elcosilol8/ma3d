package dev.ma3d.gpulwjgl

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import dev.ma3d.renderpbr.CascadedShadowMaps
import dev.ma3d.renderpbr.ShadowCascade
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * GPU side of cascaded shadow maps: atlas layout, per-cascade render
 * plans, depth-bias tuning, PCF/PCSS kernels, cascade blending and the
 * uniform block the PBR shader samples.
 *
 * Fitting itself lives in render-pbr ([CascadedShadowMaps]: practical
 * splits, texel snapping); this file turns fitted cascades into device
 * work — one depth-only pass per cascade into an atlas quadrant, caster
 * culling per cascade, and the exact bytes the shader reads. Keeping
 * the packing here, next to the pipeline that consumes it, is what stops
 * CPU/GPU layout drift.
 */

/** Atlas rectangle for one cascade, in texels and in UV. */
public data class CascadeAtlasRect(
    public val cascadeIndex: Int,
    public val x: Int,
    public val y: Int,
    public val size: Int,
    public val atlasSize: Int,
) {
    public val uvOffset: Vec2
        get() = Vec2(x.toFloat() / atlasSize, y.toFloat() / atlasSize)

    public val uvScale: Float
        get() = size.toFloat() / atlasSize

    /** Maps cascade-local UV (0..1) into atlas UV. */
    public fun toAtlasUv(uv: Vec2): Vec2 = Vec2(uvOffset.x + uv.x * uvScale, uvOffset.y + uv.y * uvScale)

    /** True when atlas UV [uv] lands inside this cascade's quadrant. */
    public fun containsAtlasUv(uv: Vec2): Boolean =
        uv.x >= uvOffset.x &&
            uv.x < uvOffset.x + uvScale &&
            uv.y >= uvOffset.y &&
            uv.y < uvOffset.y + uvScale
}

/**
 * Atlas packing for cascades: 1 cascade fills the atlas, 2 split it in
 * half horizontally, 3-4 use quadrants, 5-8 use a 4x2 grid. A gutter of
 * [gutterTexels] around each cascade keeps PCF taps from bleeding into
 * the neighbouring cascade.
 */
public class ShadowAtlasLayout(
    public val cascadeCount: Int,
    public val atlasSize: Int = 4096,
    public val gutterTexels: Int = 4,
) {
    init {
        require(cascadeCount in 1..8) { "cascadeCount must be in 1..8" }
        require(atlasSize >= 256) { "atlasSize must be >= 256" }
        require(gutterTexels >= 0) { "gutterTexels must be >= 0" }
    }

    public val columns: Int
        get() =
            when (cascadeCount) {
                1 -> 1
                2 -> 2
                3, 4 -> 2
                else -> 4
            }

    public val rows: Int
        get() = (cascadeCount + columns - 1) / columns

    /** Texel size of one cascade's usable area (gutter excluded). */
    public val cascadeSize: Int
        get() = min(atlasSize / columns, atlasSize / rows) - gutterTexels * 2

    public fun rectFor(cascadeIndex: Int): CascadeAtlasRect {
        require(cascadeIndex in 0 until cascadeCount) { "cascade $cascadeIndex out of range" }
        val cellWidth = atlasSize / columns
        val cellHeight = atlasSize / rows
        val column = cascadeIndex % columns
        val row = cascadeIndex / columns
        return CascadeAtlasRect(
            cascadeIndex = cascadeIndex,
            x = column * cellWidth + gutterTexels,
            y = row * cellHeight + gutterTexels,
            size = cascadeSize,
            atlasSize = atlasSize,
        )
    }

    public fun allRects(): List<CascadeAtlasRect> = List(cascadeCount) { rectFor(it) }

    /** Viewport (x, y, width, height) to record for one cascade pass. */
    public fun viewportFor(cascadeIndex: Int): IntArray {
        val rect = rectFor(cascadeIndex)
        return intArrayOf(rect.x, rect.y, rect.size, rect.size)
    }

    /** Scissor equals the viewport: casters never write outside their quadrant. */
    public fun scissorFor(cascadeIndex: Int): IntArray = viewportFor(cascadeIndex)
}

/**
 * Depth bias for shadow rendering: constant + slope-scaled, clamped.
 * Values are in depth-buffer units for the rasterizer state and in
 * world units for normal-offset biasing in the shader; both are derived
 * from the cascade texel size so bias scales with cascade resolution.
 */
public data class ShadowBias(
    public val constantFactor: Float,
    public val slopeFactor: Float,
    public val clamp: Float,
    public val normalOffsetTexels: Float,
) {
    init {
        require(constantFactor >= 0f && slopeFactor >= 0f) { "bias factors must be >= 0" }
        require(normalOffsetTexels >= 0f) { "normalOffsetTexels must be >= 0" }
    }

    /** World-space normal offset for a cascade with [texelWorldSize]. */
    public fun normalOffsetWorld(texelWorldSize: Float): Float = normalOffsetTexels * texelWorldSize

    public companion object {
        /** Default tuning: enough to kill acne on 2048 maps, small peter-panning. */
        public val DEFAULT: ShadowBias =
            ShadowBias(
                constantFactor = 1.25f,
                slopeFactor = 1.75f,
                clamp = 0.01f,
                normalOffsetTexels = 1.5f,
            )

        /**
         * Bias scaled for a cascade: coarser cascades (larger texels)
         * need proportionally more normal offset, expressed here in
         * texels so the world offset grows automatically.
         */
        public fun forCascade(
            cascadeIndex: Int,
            base: ShadowBias = DEFAULT,
        ): ShadowBias {
            require(cascadeIndex >= 0) { "cascadeIndex must be >= 0" }
            val growth = 1f + cascadeIndex * 0.35f
            return base.copy(
                constantFactor = base.constantFactor * growth,
                slopeFactor = base.slopeFactor * growth,
                normalOffsetTexels = base.normalOffsetTexels * growth,
            )
        }
    }
}

/** Filtering mode for shadow sampling. */
public enum class ShadowFilterMode {
    /** Single tap; aliasing visible, cheapest. */
    HARD,

    /** Percentage-closer filtering with a Poisson disk. */
    PCF,

    /** Percentage-closer soft shadows: blocker search + variable radius. */
    PCSS,
}

/**
 * PCF/PCSS kernel generation. Poisson-disk taps are precomputed once
 * (deterministic, no runtime RNG) and rotated per fragment by an
 * interleaved-gradient-noise angle in the shader to break banding.
 */
public object ShadowKernels {
    /** 16-tap Poisson disk in unit circle, roughly uniform. */
    public val POISSON_16: List<Vec2> =
        listOf(
            Vec2(-0.94201624f, -0.39906216f),
            Vec2(0.94558609f, -0.76890725f),
            Vec2(-0.09418410f, -0.92938870f),
            Vec2(0.34495938f, 0.29387760f),
            Vec2(-0.91588581f, 0.45771432f),
            Vec2(-0.81544232f, -0.87912464f),
            Vec2(-0.38277543f, 0.27676845f),
            Vec2(0.97484398f, 0.75648379f),
            Vec2(0.44323325f, -0.97511554f),
            Vec2(0.53742981f, -0.47373420f),
            Vec2(-0.26496911f, -0.41893023f),
            Vec2(0.79197514f, 0.19090188f),
            Vec2(-0.24188840f, 0.99706507f),
            Vec2(-0.81409955f, 0.91437590f),
            Vec2(0.19984126f, 0.78641367f),
            Vec2(0.14383161f, -0.14100790f),
        )

    /** Rotates the disk by [angleRadians] (per-fragment jitter). */
    public fun rotated(
        taps: List<Vec2>,
        angleRadians: Float,
    ): List<Vec2> {
        val c = cos(angleRadians)
        val s = sin(angleRadians)
        return taps.map { tap -> Vec2(tap.x * c - tap.y * s, tap.x * s + tap.y * c) }
    }

    /** Interleaved gradient noise angle for a pixel, in radians. */
    public fun jitterAngle(
        pixelX: Int,
        pixelY: Int,
    ): Float {
        val value = (52.9829189f * fract(0.06711056f * pixelX + 0.00583715f * pixelY))
        return fract(value) * 2f * Math.PI.toFloat()
    }

    private fun fract(value: Float): Float = value - kotlin.math.floor(value)

    /**
     * PCF visibility against a CPU depth array (atlas quadrant already
     * extracted): the reference the shader kernel is verified against.
     */
    @Suppress("LongParameterList")
    public fun samplePcf(
        depthMap: FloatArray,
        size: Int,
        uv: Vec2,
        receiverDepth: Float,
        bias: Float,
        radiusTexels: Float = 1.5f,
        taps: List<Vec2> = POISSON_16,
    ): Float {
        require(depthMap.size == size * size) { "depth map size mismatch" }
        if (uv.x < 0f || uv.x > 1f || uv.y < 0f || uv.y > 1f) return 1f
        var lit = 0f
        for (tap in taps) {
            val sampleU = uv.x + tap.x * radiusTexels / size
            val sampleV = uv.y + tap.y * radiusTexels / size
            val x = (sampleU * size).toInt().coerceIn(0, size - 1)
            val y = (sampleV * size).toInt().coerceIn(0, size - 1)
            if (receiverDepth - bias <= depthMap[y * size + x]) lit += 1f
        }
        return lit / taps.size
    }

    /**
     * PCSS: average blocker depth from a search disk, penumbra width
     * from similar triangles (light size, blocker/receiver distances),
     * then PCF with the resulting radius. Returns visibility 0..1.
     */
    @Suppress("LongParameterList")
    public fun samplePcss(
        depthMap: FloatArray,
        size: Int,
        uv: Vec2,
        receiverDepth: Float,
        bias: Float,
        lightSizeTexels: Float = 8f,
        taps: List<Vec2> = POISSON_16,
    ): Float {
        require(depthMap.size == size * size) { "depth map size mismatch" }
        if (uv.x < 0f || uv.x > 1f || uv.y < 0f || uv.y > 1f) return 1f
        var blockerSum = 0f
        var blockerCount = 0
        for (tap in taps) {
            val x = ((uv.x + tap.x * lightSizeTexels / size) * size).toInt().coerceIn(0, size - 1)
            val y = ((uv.y + tap.y * lightSizeTexels / size) * size).toInt().coerceIn(0, size - 1)
            val depth = depthMap[y * size + x]
            if (depth < receiverDepth - bias) {
                blockerSum += depth
                blockerCount++
            }
        }
        if (blockerCount == 0) return 1f
        val averageBlocker = blockerSum / blockerCount
        val penumbra =
            ((receiverDepth - averageBlocker) / max(averageBlocker, 1e-4f)) * lightSizeTexels
        val radius = penumbra.coerceIn(0.5f, lightSizeTexels * 2f)
        return samplePcf(depthMap, size, uv, receiverDepth, bias, radius, taps)
    }
}

/** One cascade's render plan: viewport, bias, casters that survive culling. */
public data class CascadeRenderPlan(
    public val cascade: ShadowCascade,
    public val atlasRect: CascadeAtlasRect,
    public val bias: ShadowBias,
    /** Indices into the caster list that intersect this cascade. */
    public val casterIndices: IntArray,
) {
    public val casterCount: Int
        get() = casterIndices.size
}

/** Bounding sphere of a shadow caster in world space. */
public data class CasterBounds(
    public val center: Vec3,
    public val radius: Float,
) {
    init {
        require(radius >= 0f) { "caster radius must be >= 0" }
    }
}

/**
 * Builds per-frame cascade plans: fit (render-pbr), atlas rects, bias
 * and caster culling. A caster is kept for a cascade when its sphere,
 * projected into cascade clip space, overlaps the cascade frustum
 * expanded by the sphere's own extent — conservative, never drops a
 * caster that could cast into the slice.
 */
public class ShadowCascadePlanner(
    public val cascadeCount: Int = 4,
    public val atlasSize: Int = 4096,
    public val lambda: Float = 0.7f,
    public val baseBias: ShadowBias = ShadowBias.DEFAULT,
) {
    init {
        require(cascadeCount in 1..8) { "cascadeCount must be in 1..8" }
    }

    public val atlas: ShadowAtlasLayout = ShadowAtlasLayout(cascadeCount, atlasSize)

    private val fitter: CascadedShadowMaps =
        CascadedShadowMaps(
            cascadeCount = cascadeCount,
            shadowMapSize = atlas.cascadeSize,
            lambda = lambda,
        )

    @Suppress("LongParameterList")
    public fun plan(
        near: Float,
        far: Float,
        cameraPosition: Vec3,
        cameraForward: Vec3,
        cameraRight: Vec3,
        cameraUp: Vec3,
        tanHalfFovY: Float,
        aspect: Float,
        lightDirection: Vec3,
        casters: List<CasterBounds>,
    ): List<CascadeRenderPlan> {
        val cascades =
            fitter.fitAll(
                near = near,
                far = far,
                cameraPosition = cameraPosition,
                cameraForward = cameraForward,
                cameraRight = cameraRight,
                cameraUp = cameraUp,
                tanHalfFovY = tanHalfFovY,
                aspect = aspect,
                lightDirection = lightDirection,
            )
        return cascades.map { cascade ->
            CascadeRenderPlan(
                cascade = cascade,
                atlasRect = atlas.rectFor(cascade.index),
                bias = ShadowBias.forCascade(cascade.index, baseBias),
                casterIndices =
                    casters.indices
                        .filter { index -> casterIntersectsCascade(cascade, casters[index]) }
                        .toIntArray(),
            )
        }
    }

    /**
     * Sphere vs cascade frustum in clip space. The cascade projection is
     * orthographic, so the sphere radius maps to a constant clip extent
     * via the texel world size: radius in texels / half the map size.
     */
    public fun casterIntersectsCascade(
        cascade: ShadowCascade,
        caster: CasterBounds,
    ): Boolean {
        val clip = cascade.viewProjection.transformPoint(caster.center)
        val texels = atlas.cascadeSize.toFloat()
        val clipRadius =
            if (cascade.texelWorldSize > 0f) {
                (caster.radius / cascade.texelWorldSize) / (texels * 0.5f)
            } else {
                1f
            }
        if (abs(clip.x) > 1f + clipRadius) return false
        if (abs(clip.y) > 1f + clipRadius) return false
        // Depth: casters behind the light's near plane cannot cast into
        // the slice; casters past the far plane still can (they are
        // between light and receivers only if depth < receiver, handled
        // by the depth test), so only the near side culls. Clip z here
        // is GL-style [-1, 1] from the fitter's orthographic matrix.
        if (clip.z < -1f - clipRadius) return false
        return true
    }

    /**
     * Cascade selection + blend factor for a fragment at view [depth]:
     * inside the last [blendFraction] of a cascade's range, blend into
     * the next cascade to hide the resolution seam.
     */
    public fun cascadeBlend(
        depth: Float,
        splits: FloatArray,
        blendFraction: Float = 0.12f,
    ): Pair<Int, Float> {
        require(blendFraction in 0f..0.5f) { "blendFraction must be in [0, 0.5]" }
        val index = fitter.cascadeForDepth(depth, splits)
        if (index >= splits.size - 1 || blendFraction == 0f) return index to 0f
        val cascadeStart = if (index == 0) 0f else splits[index - 1]
        val cascadeEnd = splits[index]
        val blendStart = cascadeEnd - (cascadeEnd - cascadeStart) * blendFraction
        if (depth <= blendStart) return index to 0f
        val factor = (depth - blendStart) / (cascadeEnd - blendStart)
        return index to factor.coerceIn(0f, 1f)
    }

    public fun splits(
        near: Float,
        far: Float,
    ): FloatArray = fitter.splits(near, far)
}

/**
 * Uniform block packing for shadow sampling, std140:
 * mat4 cascadeViewProjection[8] (512B), vec4 splitDepths[2] (32B,
 * x/y/z/w = splits 0-3 / 4-7), vec4 atlasRects[8] (128B, uvOffset +
 * uvScale + texelWorldSize), vec4 params (cascadeCount, atlasTexel,
 * blendFraction, filterMode). Total 688 bytes, padded to 16.
 */
public object ShadowUniformPacking {
    public const val MAX_CASCADES: Int = 8
    public const val OFFSET_MATRICES: Int = 0
    public const val OFFSET_SPLITS: Int = 512
    public const val OFFSET_ATLAS_RECTS: Int = 544
    public const val OFFSET_PARAMS: Int = 672
    public const val BLOCK_BYTES: Int = 688

    public fun pack(
        plans: List<CascadeRenderPlan>,
        splits: FloatArray,
        atlasSize: Int,
        blendFraction: Float = 0.12f,
        filterMode: ShadowFilterMode = ShadowFilterMode.PCF,
    ): ByteArray {
        require(plans.size in 1..MAX_CASCADES) { "plans must hold 1..$MAX_CASCADES cascades" }
        require(splits.size == plans.size) { "splits must match cascade count" }
        val buffer = ByteBuffer.allocate(BLOCK_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        // Matrices in column-major order for GLSL mat4 (Mat4 is row-major
        // storage of a row-vector convention matrix; transpose on pack).
        for (slot in 0 until MAX_CASCADES) {
            val matrix =
                if (slot < plans.size) {
                    plans[slot].cascade.viewProjection
                } else {
                    Mat4.IDENTITY
                }
            val transposed = matrix.transpose().toFloatArray()
            buffer.position(OFFSET_MATRICES + slot * 64)
            for (value in transposed) buffer.putFloat(value)
        }
        buffer.position(OFFSET_SPLITS)
        for (slot in 0 until MAX_CASCADES) {
            buffer.putFloat(if (slot < splits.size) splits[slot] else Float.MAX_VALUE)
        }
        buffer.position(OFFSET_ATLAS_RECTS)
        for (slot in 0 until MAX_CASCADES) {
            if (slot < plans.size) {
                val rect = plans[slot].atlasRect
                buffer.putFloat(rect.uvOffset.x)
                buffer.putFloat(rect.uvOffset.y)
                buffer.putFloat(rect.uvScale)
                buffer.putFloat(plans[slot].cascade.texelWorldSize)
            } else {
                repeat(4) { buffer.putFloat(0f) }
            }
        }
        buffer.position(OFFSET_PARAMS)
        buffer.putFloat(plans.size.toFloat())
        buffer.putFloat(1f / atlasSize)
        buffer.putFloat(blendFraction)
        buffer.putFloat(filterMode.ordinal.toFloat())
        return buffer.array()
    }

    /** Reads back the split depths (verification/tooling). */
    public fun unpackSplits(
        bytes: ByteArray,
        cascadeCount: Int,
    ): FloatArray {
        require(bytes.size == BLOCK_BYTES) { "shadow block must be $BLOCK_BYTES bytes" }
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(OFFSET_SPLITS)
        return FloatArray(cascadeCount) { buffer.float }
    }
}

/** Shadow quality presets mapping to atlas size / cascade count / filter. */
public enum class ShadowQuality(
    public val cascadeCount: Int,
    public val atlasSize: Int,
    public val filterMode: ShadowFilterMode,
) {
    LOW(2, 2048, ShadowFilterMode.HARD),
    MEDIUM(4, 4096, ShadowFilterMode.PCF),
    HIGH(4, 8192, ShadowFilterMode.PCSS),
    ULTRA(8, 8192, ShadowFilterMode.PCSS),
    ;

    public fun planner(): ShadowCascadePlanner = ShadowCascadePlanner(cascadeCount = cascadeCount, atlasSize = atlasSize)

    /** Depth atlas memory at 32-bit depth. */
    public val atlasBytes: Long
        get() = atlasSize.toLong() * atlasSize.toLong() * 4L

    public companion object {
        /** Largest preset whose atlas fits [budgetBytes]. */
        public fun forBudget(budgetBytes: Long): ShadowQuality = entries.lastOrNull { it.atlasBytes <= budgetBytes } ?: LOW
    }
}

/** Sanity metrics for a fitted cascade set (debug overlay / tests). */
public object ShadowCascadeMetrics {
    /** Texel world size ratio between coarsest and finest cascade. */
    public fun texelRatio(plans: List<CascadeRenderPlan>): Float {
        if (plans.isEmpty()) return 1f
        val sizes = plans.map { it.cascade.texelWorldSize }
        val finest = sizes.min()
        val coarsest = sizes.max()
        return if (finest > 0f) coarsest / finest else 1f
    }

    /** Total casters drawn across cascades vs drawn once (overdraw). */
    public fun casterOverdraw(
        plans: List<CascadeRenderPlan>,
        casterCount: Int,
    ): Float {
        if (casterCount == 0) return 0f
        return plans.sumOf { it.casterCount }.toFloat() / casterCount
    }

    /** True when splits strictly increase (a fitting invariant). */
    public fun splitsMonotonic(splits: FloatArray): Boolean {
        for (index in 0 until splits.size - 1) {
            if (splits[index + 1] <= splits[index]) return false
        }
        return true
    }

    /** Approximate shadow-map texel density at [depth] (texels per meter). */
    public fun texelsPerMeter(
        plans: List<CascadeRenderPlan>,
        splits: FloatArray,
        depth: Float,
    ): Float {
        val index =
            splits.indexOfFirst { depth <= it }.let { if (it < 0) splits.size - 1 else it }
        val texel = plans[index.coerceIn(0, plans.size - 1)].cascade.texelWorldSize
        return if (texel > 0f) 1f / texel else 0f
    }

    /** sqrt helper kept local so metrics stay allocation-free. */
    internal fun length(value: Float): Float = sqrt(max(value, 0f))
}

/** Depth statistics of one cascade quadrant in an atlas readback. */
public data class CascadeAtlasStats(
    public val cascadeIndex: Int,
    public val texels: Int,
    public val occluderTexels: Int,
    public val minDepth: Float,
    public val meanDepth: Float,
) {
    public val occluderFraction: Float
        get() = if (texels == 0) 0f else occluderTexels.toFloat() / texels

    public fun describe(): String =
        "cascade${
            cascadeIndex
        } occluders=$occluderTexels/$texels (${"%.3f".format(occluderFraction)}) " +
            "minDepth=${"%.4f".format(minDepth)} meanDepth=${"%.4f".format(meanDepth)}"
}

/**
 * Analyzes a shadow-atlas depth readback (float per texel, row-major)
 * per cascade quadrant. Capture/test evidence that CSM rasterized
 * casters into the right quadrants — and, across frames, that cached
 * cascades kept their depth while redrawn ones changed.
 */
public object CascadeAtlasAnalysis {
    public fun analyze(
        depth: FloatArray,
        layout: ShadowAtlasLayout,
    ): List<CascadeAtlasStats> {
        require(depth.size >= layout.atlasSize * layout.atlasSize) {
            "depth readback ${depth.size} smaller than atlas ${layout.atlasSize}x${layout.atlasSize}"
        }
        return (0 until layout.cascadeCount).map { cascadeIndex ->
            val rect = layout.rectFor(cascadeIndex)
            var occluders = 0
            var minDepth = 1f
            var sum = 0.0
            for (y in rect.y until rect.y + rect.size) {
                for (x in rect.x until rect.x + rect.size) {
                    val value = depth[y * layout.atlasSize + x]
                    if (value < 0.999f) occluders++
                    if (value < minDepth) minDepth = value
                    sum += value
                }
            }
            val texels = rect.size * rect.size
            CascadeAtlasStats(
                cascadeIndex = cascadeIndex,
                texels = texels,
                occluderTexels = occluders,
                minDepth = minDepth,
                meanDepth = (sum / texels).toFloat(),
            )
        }
    }

    /** Texels whose depth changed between two atlas readbacks. */
    public fun changedTexels(
        before: FloatArray,
        after: FloatArray,
        epsilon: Float = 1e-6f,
    ): Int {
        require(before.size == after.size) { "atlas readback size mismatch" }
        var changed = 0
        for (index in before.indices) {
            if (kotlin.math.abs(before[index] - after[index]) > epsilon) changed++
        }
        return changed
    }

    public fun describeAll(
        depth: FloatArray,
        layout: ShadowAtlasLayout,
    ): String = analyze(depth, layout).joinToString(" ") { it.describe() }
}

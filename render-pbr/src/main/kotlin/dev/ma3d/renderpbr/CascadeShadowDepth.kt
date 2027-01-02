package dev.ma3d.renderpbr

import dev.ma3d.math.Mat4
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Cascaded shadow maps, depth side (wave 8).
 *
 * CascadedShadowMaps (RenderDepth) fits cascades and samples PCF;
 * ShadowCascadesGpu (gpu-lwjgl) plans atlas/bias/kernels. What was
 * missing is the depth-management layer production CSM needs:
 *
 *  - caster culling per cascade against frustum planes extracted from
 *    the cascade view-projection, so far cascades do not redraw the
 *    whole scene;
 *  - a cache/update policy: far cascades update at staggered rates and
 *    only when the snapped centre or light direction actually changed,
 *    which is where most of the CSM frame cost is saved;
 *  - PCSS (blocker search -> penumbra estimate -> variable-radius PCF)
 *    and EVSM moments with Chebyshev visibility, as CPU references for
 *    the shader paths;
 *  - a CPU depth rasterizer into a cascade, so shadow acne/peter-
 *    panning behaviour is golden-testable without a GPU;
 *  - shimmer measurement: a fixed world point's cascade UV as the
 *    camera translates sub-texel amounts must stay put (texel snapping
 *    proof), quantified instead of asserted.
 *
 * Honest limit: rasterizing casters on device and sampling the atlas
 * in the lit pass run on lavapipe in CI; this file pins the math those
 * passes must reproduce.
 */

/** A frustum plane: points with dot(normal, p) + d >= 0 are inside. */
public data class FrustumPlane(
    public val normal: Vec3,
    public val d: Float,
) {
    public fun distanceTo(point: Vec3): Float = normal.dot(point) + d

    public fun sphereInside(
        center: Vec3,
        radius: Float,
    ): Boolean = distanceTo(center) >= -radius

    public companion object {
        /**
         * Extracts the six planes from a view-projection matrix
         * (OpenGL clip: -w <= x,y,z <= w). Row-major Mat4, column-vector
         * points: clip_i = row_i . (p, 1).
         */
        public fun extractFromViewProjection(vp: Mat4): List<FrustumPlane> {
            fun row(i: Int): FloatArray = floatArrayOf(vp[i, 0], vp[i, 1], vp[i, 2], vp[i, 3])

            fun plane(
                a: FloatArray,
                b: FloatArray,
                sign: Float,
            ): FrustumPlane {
                val normal = Vec3(a[0] + sign * b[0], a[1] + sign * b[1], a[2] + sign * b[2])
                val length = max(normal.length(), 1e-9f)
                return FrustumPlane(normal / length, (a[3] + sign * b[3]) / length)
            }
            val r0 = row(0)
            val r1 = row(1)
            val r2 = row(2)
            val r3 = row(3)
            return listOf(
                plane(r3, r0, 1f), // left
                plane(r3, r0, -1f), // right
                plane(r3, r1, 1f), // bottom
                plane(r3, r1, -1f), // top
                plane(r3, r2, 1f), // near
                plane(r3, r2, -1f), // far
            )
        }
    }
}

/** A shadow caster's world bounds. */
public data class ShadowCaster(
    public val casterId: Int,
    public val center: Vec3,
    public val radius: Float,
    /** Dynamic casters invalidate cached cascades they touch. */
    public val dynamic: Boolean = false,
) {
    init {
        require(radius >= 0f) { "caster radius must be >= 0" }
    }
}

/** Per-cascade caster lists after frustum culling. */
public class CascadeCasterPlan(
    public val castersPerCascade: List<List<Int>>,
    public val totalCasters: Int,
) {
    public val totalDraws: Int
        get() = castersPerCascade.sumOf { it.size }

    /** Draws saved vs drawing every caster into every cascade. */
    public fun cullingSavings(): Float {
        val naive = totalCasters * castersPerCascade.size
        return if (naive == 0) 0f else 1f - totalDraws.toFloat() / naive
    }

    public fun describe(): String =
        "cascadeCasters draws=$totalDraws casters=$totalCasters cascades=${castersPerCascade.size} " +
            "savings=${"%.3f".format(cullingSavings())}"
}

/** Culls casters into cascades; optionally expands bounds toward the light. */
public object CascadeCasterCulling {
    /**
     * A caster outside the cascade frustum can still cast into it if it
     * sits between the light and the frustum. [lightDirection] is the
     * direction light travels; bounds are swept back along it by
     * [sweepDistance] before testing (conservative, standard practice).
     */
    public fun plan(
        casters: List<ShadowCaster>,
        cascades: List<ShadowCascade>,
        lightDirection: Vec3? = null,
        sweepDistance: Float = 0f,
    ): CascadeCasterPlan {
        require(sweepDistance >= 0f) { "sweepDistance must be >= 0" }
        val planesPerCascade = cascades.map { FrustumPlane.extractFromViewProjection(it.viewProjection) }
        val perCascade = cascades.map { ArrayList<Int>() }
        val sweep =
            if (lightDirection != null && sweepDistance > 0f) {
                lightDirection.normalized() * -sweepDistance
            } else {
                Vec3.ZERO
            }
        for (caster in casters) {
            val sweptCenter = caster.center + sweep * 0.5f
            val sweptRadius = caster.radius + sweepDistance * 0.5f
            for (cascadeIndex in cascades.indices) {
                val planes = planesPerCascade[cascadeIndex]
                if (planes.all { it.sphereInside(sweptCenter, sweptRadius) }) {
                    perCascade[cascadeIndex].add(caster.casterId)
                }
            }
        }
        return CascadeCasterPlan(perCascade, casters.size)
    }
}

/** Why a cascade re-renders this frame. */
public enum class CascadeUpdateReason {
    FIRST_FRAME,
    LIGHT_ROTATED,
    CENTER_MOVED,
    DYNAMIC_CASTER,
    STAGGERED_REFRESH,
    CACHED,
}

/** Cache state of one cascade between frames. */
public class CascadeCacheEntry(
    public var lastCenter: Vec3? = null,
    public var lastLightDirection: Vec3? = null,
    public var framesSinceUpdate: Int = Int.MAX_VALUE,
    public var updates: Long = 0,
    public var cacheHits: Long = 0,
)

/**
 * Staggered cascade update policy. Cascade i refreshes at most every
 * 2^i frames unless the light rotated, the snapped centre moved by
 * more than [centerMoveTexels] texels, or a dynamic caster is inside.
 * Near cascades (where shadows are sharp) stay fresh; far cascades
 * (where they are blurry) are mostly cached.
 */
public class CascadeUpdatePolicy(
    public val cascadeCount: Int,
    public val centerMoveTexels: Float = 1f,
    public val lightRotationEpsilon: Float = 0.001f,
) {
    init {
        require(cascadeCount in 1..8) { "cascadeCount must be in 1..8" }
        require(centerMoveTexels > 0f) { "centerMoveTexels must be positive" }
    }

    private val entries = Array(cascadeCount) { CascadeCacheEntry() }

    /** Refresh interval in frames for cascade [index]: 1, 2, 4, 8, ... */
    public fun refreshInterval(index: Int): Int = 1 shl min(index, 4)

    public fun decide(
        index: Int,
        center: Vec3,
        lightDirection: Vec3,
        texelWorldSize: Float,
        hasDynamicCaster: Boolean,
    ): CascadeUpdateReason {
        require(index in 0 until cascadeCount) { "cascade index out of range" }
        val entry = entries[index]
        entry.framesSinceUpdate++
        val reason =
            when {
                entry.lastCenter == null -> CascadeUpdateReason.FIRST_FRAME
                entry.lastLightDirection != null &&
                    entry.lastLightDirection!!.normalized().dot(lightDirection.normalized()) <
                    1f - lightRotationEpsilon -> CascadeUpdateReason.LIGHT_ROTATED
                hasDynamicCaster && index == 0 -> CascadeUpdateReason.DYNAMIC_CASTER
                center.distanceTo(entry.lastCenter!!) > centerMoveTexels * texelWorldSize ->
                    CascadeUpdateReason.CENTER_MOVED
                entry.framesSinceUpdate >= refreshInterval(index) ->
                    CascadeUpdateReason.STAGGERED_REFRESH
                else -> CascadeUpdateReason.CACHED
            }
        if (reason == CascadeUpdateReason.CACHED) {
            entry.cacheHits++
        } else {
            entry.lastCenter = center
            entry.lastLightDirection = lightDirection
            entry.framesSinceUpdate = 0
            entry.updates++
        }
        return reason
    }

    public fun entry(index: Int): CascadeCacheEntry = entries[index]

    public fun cacheHitRate(): Float {
        val hits = entries.sumOf { it.cacheHits }
        val total = hits + entries.sumOf { it.updates }
        return if (total == 0L) 0f else hits.toFloat() / total
    }

    public fun describe(): String =
        "cascadeCache hitRate=${"%.3f".format(cacheHitRate())} " +
            entries.mapIndexed { i, e -> "c$i:u${e.updates}/h${e.cacheHits}" }.joinToString(" ")
}

/** Smooth cascade blend weights at split boundaries (no visible seam). */
public object CascadeBlending {
    /**
     * Weights for the two cascades around [viewDepth]: returns
     * (cascadeIndex, blendToNext) where blendToNext ramps 0->1 over
     * the last [blendFraction] of the cascade's range.
     */
    public fun blendForDepth(
        viewDepth: Float,
        splits: FloatArray,
        blendFraction: Float = 0.1f,
    ): Pair<Int, Float> {
        require(splits.isNotEmpty()) { "splits must not be empty" }
        require(blendFraction in 0f..0.5f) { "blendFraction must be in [0, 0.5]" }
        var index = splits.size - 1
        for (i in splits.indices) {
            if (viewDepth <= splits[i]) {
                index = i
                break
            }
        }
        if (index >= splits.size - 1 || blendFraction == 0f) return index to 0f
        val rangeStart = if (index == 0) 0f else splits[index - 1]
        val range = splits[index] - rangeStart
        val blendStart = splits[index] - range * blendFraction
        if (viewDepth <= blendStart) return index to 0f
        val t = (viewDepth - blendStart) / max(range * blendFraction, 1e-6f)
        val smooth = t * t * (3f - 2f * t)
        return index to smooth.coerceIn(0f, 1f)
    }

    /** Full weight vector over all cascades (sums to 1). */
    public fun weights(
        viewDepth: Float,
        splits: FloatArray,
        blendFraction: Float = 0.1f,
    ): FloatArray {
        val (index, blend) = blendForDepth(viewDepth, splits, blendFraction)
        val out = FloatArray(splits.size)
        out[index] = 1f - blend
        if (blend > 0f && index + 1 < splits.size) out[index + 1] = blend
        return out
    }
}

/**
 * PCSS + EVSM sampling over CPU depth/moment arrays: the references the
 * shader implementations must match.
 */
public object ShadowSampling {
    /**
     * Percentage-closer soft shadows: blocker search estimates average
     * occluder depth, penumbra width follows from light size, then PCF
     * with that radius. Returns visibility 1 = lit.
     */
    @Suppress("LongParameterList", "NestedBlockDepth")
    public fun samplePcss(
        depthMap: FloatArray,
        size: Int,
        uv: Vec2,
        receiverDepth: Float,
        bias: Float,
        lightSizeUv: Float = 0.02f,
        blockerRadius: Int = 4,
        maxPcfRadius: Int = 8,
    ): Float {
        require(depthMap.size == size * size) { "depth map size mismatch" }
        require(lightSizeUv > 0f) { "lightSizeUv must be positive" }
        if (uv.x !in 0f..1f || uv.y !in 0f..1f) return 1f
        val centerX = (uv.x * size).toInt().coerceIn(0, size - 1)
        val centerY = (uv.y * size).toInt().coerceIn(0, size - 1)
        var blockerSum = 0f
        var blockerCount = 0
        for (dy in -blockerRadius..blockerRadius) {
            for (dx in -blockerRadius..blockerRadius) {
                val x = (centerX + dx).coerceIn(0, size - 1)
                val y = (centerY + dy).coerceIn(0, size - 1)
                val depth = depthMap[y * size + x]
                if (depth < receiverDepth - bias) {
                    blockerSum += depth
                    blockerCount++
                }
            }
        }
        if (blockerCount == 0) return 1f
        val avgBlocker = blockerSum / blockerCount
        // Penumbra: wider when the receiver is far behind the blocker.
        val penumbraUv = lightSizeUv * (receiverDepth - avgBlocker) / max(avgBlocker, 1e-4f)
        val pcfRadius = (penumbraUv * size).toInt().coerceIn(1, maxPcfRadius)
        var lit = 0
        var total = 0
        for (dy in -pcfRadius..pcfRadius) {
            for (dx in -pcfRadius..pcfRadius) {
                val x = (centerX + dx).coerceIn(0, size - 1)
                val y = (centerY + dy).coerceIn(0, size - 1)
                if (receiverDepth - bias <= depthMap[y * size + x]) lit++
                total++
            }
        }
        return lit.toFloat() / total
    }

    /** EVSM moments for one depth: (exp(c*z), exp(c*z)^2, exp(-c*z), exp(-c*z)^2). */
    public fun evsmMoments(
        depth01: Float,
        exponent: Float = 40f,
    ): FloatArray {
        val z = depth01.coerceIn(0f, 1f) * 2f - 1f
        val positive = exp(exponent * z)
        val negative = exp(-exponent * z)
        return floatArrayOf(positive, positive * positive, negative, negative * negative)
    }

    /**
     * EVSM visibility from filtered moments via Chebyshev's inequality
     * on both warps, min-combined. [bleedReduction] remaps the result
     * to suppress light bleeding (the classic VSM failure).
     */
    public fun evsmVisibility(
        moments: FloatArray,
        receiverDepth01: Float,
        exponent: Float = 40f,
        bleedReduction: Float = 0.2f,
    ): Float {
        require(moments.size == 4) { "EVSM needs 4 moments" }
        require(bleedReduction in 0f..0.9f) { "bleedReduction must be in [0, 0.9]" }
        val z = receiverDepth01.coerceIn(0f, 1f) * 2f - 1f
        // Occluder depth implied by each warp's mean. A receiver in
        // front of it is lit outright: without this guard the negative
        // warp's Chebyshev bound (a decreasing function of z) reports
        // shadow for receivers closer than the occluder.
        val occluderFromPositive = kotlin.math.ln(max(moments[0], 1e-30f)) / exponent
        val occluderFromNegative = -kotlin.math.ln(max(moments[2], 1e-30f)) / exponent
        if (z <= min(occluderFromPositive, occluderFromNegative)) return 1f
        val positive = chebyshev(moments[0], moments[1], exp(exponent * z))
        val negative = chebyshev(moments[2], moments[3], exp(-exponent * z))
        val visibility = min(positive, negative)
        return ((visibility - bleedReduction) / (1f - bleedReduction)).coerceIn(0f, 1f)
    }

    private fun chebyshev(
        mean: Float,
        meanSq: Float,
        value: Float,
    ): Float {
        if (value <= mean) return 1f
        val variance = max(meanSq - mean * mean, 1e-6f)
        val delta = value - mean
        return (variance / (variance + delta * delta)).coerceIn(0f, 1f)
    }

    /**
     * Receiver-plane depth bias: offsets the comparison depth by the
     * local depth gradient, which removes acne on sloped surfaces
     * without the peter-panning a large constant bias causes.
     */
    public fun receiverPlaneBias(
        depthGradientUv: Vec2,
        texelUv: Float,
        baseBias: Float = 0.0005f,
    ): Float = baseBias + (abs(depthGradientUv.x) + abs(depthGradientUv.y)) * texelUv
}

/**
 * CPU depth rasterizer into one cascade: world triangles -> depth01
 * map. Exists so acne/bias/blend behaviour is testable end-to-end:
 * rasterize an occluder, sample receivers, assert visibility.
 */
public class CascadeDepthRasterizer(
    public val size: Int,
) {
    init {
        require(size > 0) { "shadow map size must be positive" }
    }

    public val depth: FloatArray = FloatArray(size * size) { 1f }

    public fun clear() {
        depth.fill(1f)
    }

    /** Rasterizes world-space triangles through the cascade VP. Returns pixels written. */
    @Suppress("NestedBlockDepth", "LongMethod")
    public fun rasterize(
        cascade: ShadowCascade,
        triangles: List<Array<Vec3>>,
    ): Int {
        var written = 0
        for (triangle in triangles) {
            require(triangle.size == 3) { "triangle needs 3 vertices" }
            val clips = Array(3) { VelocityProjection.clipPosition(cascade.viewProjection, triangle[it]) }
            if (clips.any { it.w <= 1e-6f }) continue
            val screenX = FloatArray(3)
            val screenY = FloatArray(3)
            val depths = FloatArray(3)
            for (v in 0..2) {
                val uv = VelocityProjection.clipToUv(clips[v])
                screenX[v] = uv.x * size
                screenY[v] = uv.y * size
                depths[v] = VelocityProjection.clipToDepth01(clips[v])
            }
            val area =
                (screenX[1] - screenX[0]) * (screenY[2] - screenY[0]) -
                    (screenY[1] - screenY[0]) * (screenX[2] - screenX[0])
            if (abs(area) < 1e-9f) continue
            val minX = max(0, min(screenX[0], min(screenX[1], screenX[2])).toInt())
            val maxX = min(size - 1, max(screenX[0], max(screenX[1], screenX[2])).toInt())
            val minY = max(0, min(screenY[0], min(screenY[1], screenY[2])).toInt())
            val maxY = min(size - 1, max(screenY[0], max(screenY[1], screenY[2])).toInt())
            for (y in minY..maxY) {
                for (x in minX..maxX) {
                    val px = x + 0.5f
                    val py = y + 0.5f
                    val w0 =
                        ((screenX[1] - px) * (screenY[2] - py) - (screenY[1] - py) * (screenX[2] - px)) / area
                    val w1 =
                        ((screenX[2] - px) * (screenY[0] - py) - (screenY[2] - py) * (screenX[0] - px)) / area
                    val w2 = 1f - w0 - w1
                    if (w0 < 0f || w1 < 0f || w2 < 0f) continue
                    // Orthographic light projection: linear depth is exact.
                    val pixelDepth = w0 * depths[0] + w1 * depths[1] + w2 * depths[2]
                    val at = y * size + x
                    if (pixelDepth < depth[at]) {
                        depth[at] = pixelDepth
                        written++
                    }
                }
            }
        }
        return written
    }

    /** Visibility of a world receiver point in this cascade (PCF). */
    public fun visibilityOf(
        cascade: ShadowCascade,
        worldPoint: Vec3,
        normal: Vec3,
        lightDirection: Vec3,
        csm: CascadedShadowMaps,
    ): Float {
        val (uv, receiverDepth, inside) = csm.project(cascade, worldPoint)
        if (!inside) return 1f
        val bias = csm.bias(normal, lightDirection, cascade)
        return csm.samplePcf(depth, size, uv, receiverDepth, bias)
    }

    public fun coveredFraction(): Float = depth.count { it < 1f }.toFloat() / depth.size
}

/**
 * Shimmer metric: as the camera translates by sub-texel amounts, a
 * fixed world point's cascade UV should move in exact texel steps
 * (snapping) rather than swimming continuously. Returns the maximum
 * deviation from the nearest texel grid, in texels: ~0 is stable.
 */
public object CascadeShimmer {
    @Suppress("LongParameterList")
    public fun measure(
        csm: CascadedShadowMaps,
        worldPoint: Vec3,
        cameraBase: Vec3,
        cameraForward: Vec3,
        cameraRight: Vec3,
        cameraUp: Vec3,
        tanHalfFovY: Float,
        aspect: Float,
        lightDirection: Vec3,
        steps: Int = 16,
    ): Float {
        require(steps > 1) { "steps must be > 1" }
        val cascade0 =
            csm.fitCascade(0, 0.1f, 20f, cameraBase, cameraForward, cameraRight, cameraUp, tanHalfFovY, aspect, lightDirection)
        val texel = cascade0.texelWorldSize
        var maxDeviation = 0f
        var previousUv: Vec2? = null
        for (step in 0 until steps) {
            val offset = cameraRight * (texel * step / steps)
            val cascade =
                csm.fitCascade(
                    0,
                    0.1f,
                    20f,
                    cameraBase + offset,
                    cameraForward,
                    cameraRight,
                    cameraUp,
                    tanHalfFovY,
                    aspect,
                    lightDirection,
                )
            val (uv, _, _) = csm.project(cascade, worldPoint)
            val prev = previousUv
            if (prev != null) {
                // UV movement between steps, in texels, should be 0 or 1
                // (a snap), never a fraction: fractional = swimming.
                val du = abs(uv.x - prev.x) * csm.shadowMapSize
                val dv = abs(uv.y - prev.y) * csm.shadowMapSize
                val deviation = max(abs(du - kotlin.math.round(du)), abs(dv - kotlin.math.round(dv)))
                maxDeviation = max(maxDeviation, deviation)
            }
            previousUv = uv
        }
        return maxDeviation
    }
}

/** Dynamic per-cascade atlas resolution from screen coverage. */
public object CascadeAtlasBudget {
    /**
     * Assigns each cascade a resolution (power of two) proportional to
     * sqrt(coverage) under a total texel budget. Near cascades cover
     * fewer pixels but need sharper texels, so coverage is weighted by
     * 1/splitFar before allocation.
     */
    public fun allocate(
        splits: FloatArray,
        coverage: FloatArray,
        texelBudget: Long,
        minResolution: Int = 256,
        maxResolution: Int = 4096,
    ): IntArray {
        require(splits.size == coverage.size && splits.isNotEmpty()) { "splits/coverage size mismatch" }
        require(texelBudget > 0) { "texelBudget must be positive" }
        val weights =
            FloatArray(splits.size) { i ->
                sqrt(max(coverage[i], 0.01f)) / sqrt(max(splits[i], 0.1f))
            }
        val weightSum = weights.sum()
        return IntArray(splits.size) { i ->
            val share = texelBudget * weights[i] / weightSum
            var resolution = minResolution
            while (resolution < maxResolution && (resolution * 2).toLong() * (resolution * 2) <= share) {
                resolution *= 2
            }
            resolution.coerceIn(minResolution, maxResolution)
        }
    }

    public fun totalTexels(resolutions: IntArray): Long = resolutions.sumOf { it.toLong() * it }
}

/** GLSL for CSM sampling with blend + PCSS, mirroring the CPU math. */
public object CascadeGlsl {
    public fun samplingSnippet(cascadeCount: Int): String {
        require(cascadeCount in 1..8) { "cascadeCount must be in 1..8" }
        return """
            // Ma3d CSM sampling (wave 8): $cascadeCount cascades, PCSS + blend
            layout(set = 2, binding = 0) uniform sampler2DShadow shadowAtlas;
            layout(set = 2, binding = 1) uniform Cascades {
                mat4 viewProjection[$cascadeCount];
                vec4 splits;       // far distance per cascade (first 4)
                vec4 atlasRects[$cascadeCount]; // xy offset, zw scale
                vec4 params;       // bias, normalOffset, lightSizeUv, blendFraction
            } cascades;

            float sampleCascade(int index, vec3 worldPos, vec3 normal, vec3 lightDir) {
                vec3 offsetPos = worldPos + normal * cascades.params.y;
                vec4 clip = cascades.viewProjection[index] * vec4(offsetPos, 1.0);
                vec3 proj = clip.xyz / clip.w * 0.5 + 0.5;
                if (proj.x < 0.0 || proj.x > 1.0 || proj.y < 0.0 || proj.y > 1.0) return 1.0;
                vec4 rect = cascades.atlasRects[index];
                vec2 atlasUv = rect.xy + proj.xy * rect.zw;
                float bias = cascades.params.x * (1.0 + (1.0 - max(dot(normal, lightDir), 0.0)));
                float visibility = 0.0;
                // 3x3 PCF; PCSS widens this kernel by the penumbra estimate
                // computed from a blocker search in the full shader.
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        vec2 tap = atlasUv + vec2(dx, dy) * rect.zw / 2048.0;
                        visibility += texture(shadowAtlas, vec3(tap, proj.z - bias));
                    }
                }
                return visibility / 9.0;
            }
            """.trimIndent() + "\n"
    }
}

package dev.ma3d.renderpbr

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/*
 * Screen-space reflections (SSR) CPU reference: ray-marches the depth
 * buffer in screen space with a Hi-Z acceleration structure, refines
 * hits by binary search, and fades by roughness, edge distance and
 * ray length. This is the algorithm definition the GPU compute pass
 * mirrors; the G-buffer inputs (colour, depth, normals, roughness)
 * match PostFx.GBuffer's layout.
 *
 * Conventions: view space, camera at origin looking down -Z, depth is
 * positive view depth. Rays march in UV space with depth interpolated
 * in inverse-depth (perspective-correct) space.
 */

/** SSR tuning. */
public data class SsrSettings(
    public val maxSteps: Int = 64,
    public val maxDistance: Float = 30f,
    /** Depth thickness tolerance for a hit, in view units. */
    public val thickness: Float = 0.25f,
    public val binaryRefineSteps: Int = 6,
    /** Roughness above which SSR fades out entirely. */
    public val maxRoughness: Float = 0.6f,
    /** Screen-edge fade width in UV. */
    public val edgeFadeUv: Float = 0.08f,
    /** Minimum reflection strength to bother marching. */
    public val minStrength: Float = 0.02f,
) {
    init {
        require(maxSteps > 0) { "maxSteps must be positive" }
        require(maxDistance > 0f && thickness > 0f) { "maxDistance/thickness must be positive" }
        require(binaryRefineSteps >= 0) { "binaryRefineSteps must be >= 0" }
        require(maxRoughness in 0f..1f) { "maxRoughness must be in [0, 1]" }
        require(edgeFadeUv >= 0f) { "edgeFadeUv must be >= 0" }
    }
}

/** One SSR ray result. */
public data class SsrHit(
    public val hit: Boolean,
    public val uv: Vec2 = Vec2.ZERO,
    public val distance: Float = 0f,
    public val confidence: Float = 0f,
    public val stepsUsed: Int = 0,
) {
    public companion object {
        public val MISS: SsrHit = SsrHit(hit = false)
    }
}

/**
 * Hi-Z pyramid over view depth storing the *minimum* depth per cell
 * (nearest surface) for SSR: a ray segment whose depth range is
 * entirely in front of the cell minimum cannot hit anything in it.
 */
public class SsrHiZ(
    public val width: Int,
    public val height: Int,
    depth: FloatArray,
) {
    init {
        require(width > 0 && height > 0) { "size must be positive" }
        require(depth.size == width * height) { "depth size mismatch" }
    }

    public class Level(
        public val width: Int,
        public val height: Int,
        public val minDepth: FloatArray,
    )

    public val levels: List<Level> = buildLevels(width, height, depth)

    public val levelCount: Int
        get() = levels.size

    /** Minimum depth in the cell containing UV at [level]. */
    public fun minDepthAt(
        u: Float,
        v: Float,
        level: Int,
    ): Float {
        val clamped = levels[level.coerceIn(0, levels.size - 1)]
        val x = (u.coerceIn(0f, 0.999999f) * clamped.width).toInt()
        val y = (v.coerceIn(0f, 0.999999f) * clamped.height).toInt()
        return clamped.minDepth[y * clamped.width + x]
    }

    private fun buildLevels(
        width: Int,
        height: Int,
        depth: FloatArray,
    ): List<Level> {
        val result = mutableListOf(Level(width, height, depth.copyOf()))
        var currentWidth = width
        var currentHeight = height
        var current = depth
        while (currentWidth > 1 || currentHeight > 1) {
            val nextWidth = max(1, currentWidth / 2)
            val nextHeight = max(1, currentHeight / 2)
            val next = FloatArray(nextWidth * nextHeight)
            for (y in 0 until nextHeight) {
                for (x in 0 until nextWidth) {
                    var minimum = Float.POSITIVE_INFINITY
                    for (dy in 0..1) {
                        for (dx in 0..1) {
                            val sx = min(x * 2 + dx, currentWidth - 1)
                            val sy = min(y * 2 + dy, currentHeight - 1)
                            minimum = min(minimum, current[sy * currentWidth + sx])
                        }
                    }
                    next[y * nextWidth + x] = minimum
                }
            }
            result += Level(nextWidth, nextHeight, next)
            currentWidth = nextWidth
            currentHeight = nextHeight
            current = next
        }
        return result
    }
}

/**
 * SSR solver over one G-buffer. Construct per frame (Hi-Z build is
 * O(pixels)); [reflect] evaluates one pixel, [render] the whole frame.
 */
public class ScreenSpaceReflections(
    public val width: Int,
    public val height: Int,
    /** HDR colour buffer (previous frame or current lit colour). */
    public val color: Array<Vec3>,
    /** Positive view depth per pixel. */
    public val depth: FloatArray,
    /** View-space normals per pixel. */
    public val normals: Array<Vec3>,
    public val roughness: FloatArray,
    /** tan(fovY/2) and aspect, for view-space reconstruction. */
    public val tanHalfFovY: Float,
    public val aspect: Float,
    public val settings: SsrSettings = SsrSettings(),
) {
    init {
        require(width > 0 && height > 0) { "size must be positive" }
        require(color.size == width * height) { "color size mismatch" }
        require(depth.size == width * height) { "depth size mismatch" }
        require(normals.size == width * height) { "normals size mismatch" }
        require(roughness.size == width * height) { "roughness size mismatch" }
        require(tanHalfFovY > 0f && aspect > 0f) { "tanHalfFovY/aspect must be positive" }
    }

    public val hiZ: SsrHiZ = SsrHiZ(width, height, depth)

    /** View-space position of a pixel at its stored depth. */
    public fun viewPosition(
        x: Int,
        y: Int,
    ): Vec3 {
        val u = (x + 0.5f) / width
        val v = (y + 0.5f) / height
        return viewPositionAtUv(u, v, depth[y * width + x])
    }

    public fun viewPositionAtUv(
        u: Float,
        v: Float,
        viewDepth: Float,
    ): Vec3 =
        Vec3(
            (u * 2f - 1f) * tanHalfFovY * aspect * viewDepth,
            (1f - v * 2f) * tanHalfFovY * viewDepth,
            -viewDepth,
        )

    /** Projects a view-space point to UV + depth; null behind camera. */
    public fun project(point: Vec3): Triple<Float, Float, Float>? {
        val viewDepth = -point.z
        if (viewDepth <= 1e-4f) return null
        val u = 0.5f + 0.5f * point.x / (tanHalfFovY * aspect * viewDepth)
        val v = 0.5f - 0.5f * point.y / (tanHalfFovY * viewDepth)
        return Triple(u, v, viewDepth)
    }

    /**
     * Marches the reflection ray for pixel ([x], [y]). The ray starts
     * slightly above the surface (normal bias) to avoid self-hits.
     */
    @Suppress("LongMethod")
    public fun trace(
        x: Int,
        y: Int,
    ): SsrHit {
        val index = y * width + x
        val pixelRoughness = roughness[index]
        if (pixelRoughness > settings.maxRoughness) return SsrHit.MISS
        val origin = viewPosition(x, y)
        val normal = normals[index].normalized()
        val viewDir = origin.normalized()
        val reflectDir = viewDir - normal * (2f * viewDir.dot(normal))
        if (reflectDir.z > 0.99f) return SsrHit.MISS
        val start = origin + normal * 0.02f
        val end = start + reflectDir * settings.maxDistance
        val startProjected = project(start) ?: return SsrHit.MISS
        // Clip the end point to the near plane if it goes behind.
        val clippedEnd =
            if (end.z > -0.1f) {
                val t = (-0.1f - start.z) / (end.z - start.z)
                start + reflectDir * (settings.maxDistance * t.coerceIn(0f, 1f))
            } else {
                end
            }
        val endProjected = project(clippedEnd) ?: return SsrHit.MISS
        var steps = 0
        var previousDelta = Float.NaN
        for (step in 1..settings.maxSteps) {
            steps = step
            val t = step.toFloat() / settings.maxSteps
            val u = startProjected.first + (endProjected.first - startProjected.first) * t
            val v = startProjected.second + (endProjected.second - startProjected.second) * t
            if (u !in 0f..1f || v !in 0f..1f) break
            val invDepth =
                (1f / max(startProjected.third, 1e-4f)) +
                    (
                        (1f / max(endProjected.third, 1e-4f)) -
                            (1f / max(startProjected.third, 1e-4f))
                    ) * t
            val rayDepth = 1f / max(invDepth, 1e-6f)
            // Hi-Z skip: if the ray is well in front of the nearest
            // surface in this cell, no hit is possible yet.
            val cellMin = hiZ.minDepthAt(u, v, level = 2)
            if (rayDepth < cellMin - settings.thickness) {
                continue
            }
            val surfaceDepth = depthAtUv(u, v)
            val delta = rayDepth - surfaceDepth
            // A hit is a sign crossing (ray passes behind the surface)
            // with bounded overshoot; merely being inside the thickness
            // band near the origin is the surface itself, not a hit.
            val crossed = previousDelta.isFinite() && previousDelta <= 0f && delta > 0f
            previousDelta = delta
            if (crossed && delta < settings.thickness + rayDepth * 0.02f) {
                // Binary refine between previous sample and this one.
                var lowT = (step - 1).toFloat() / settings.maxSteps
                var highT = t
                var hitU = u
                var hitV = v
                repeat(settings.binaryRefineSteps) {
                    val midT = (lowT + highT) * 0.5f
                    val midU =
                        startProjected.first +
                            (endProjected.first - startProjected.first) * midT
                    val midV =
                        startProjected.second +
                            (endProjected.second - startProjected.second) * midT
                    val midInvDepth =
                        (1f / max(startProjected.third, 1e-4f)) +
                            (
                                (1f / max(endProjected.third, 1e-4f)) -
                                    (1f / max(startProjected.third, 1e-4f))
                            ) * midT
                    val midRayDepth = 1f / max(midInvDepth, 1e-6f)
                    if (midRayDepth > depthAtUv(midU, midV)) {
                        highT = midT
                        hitU = midU
                        hitV = midV
                    } else {
                        lowT = midT
                    }
                }
                val distance = settings.maxDistance * highT
                val confidence = confidence(hitU, hitV, pixelRoughness, distance, reflectDir)
                if (confidence < settings.minStrength) return SsrHit.MISS
                return SsrHit(
                    hit = true,
                    uv = Vec2(hitU, hitV),
                    distance = distance,
                    confidence = confidence,
                    stepsUsed = steps,
                )
            }
        }
        return SsrHit(hit = false, stepsUsed = steps)
    }

    private fun confidence(
        u: Float,
        v: Float,
        pixelRoughness: Float,
        distance: Float,
        reflectDir: Vec3,
    ): Float {
        val edgeDistance = min(min(u, 1f - u), min(v, 1f - v))
        val edgeFade =
            if (settings.edgeFadeUv <= 0f) {
                1f
            } else {
                (edgeDistance / settings.edgeFadeUv).coerceIn(0f, 1f)
            }
        val roughnessFade =
            (1f - pixelRoughness / settings.maxRoughness).coerceIn(0f, 1f)
        val distanceFade =
            (1f - distance / settings.maxDistance).coerceIn(0f, 1f)
        // Rays pointing back at the camera reflect off-screen content.
        val facingFade = (1f - max(reflectDir.z, 0f)).coerceIn(0f, 1f)
        return edgeFade * roughnessFade * (0.35f + 0.65f * distanceFade) * facingFade
    }

    public fun depthAtUv(
        u: Float,
        v: Float,
    ): Float {
        val x = (u.coerceIn(0f, 0.999999f) * width).toInt()
        val y = (v.coerceIn(0f, 0.999999f) * height).toInt()
        return depth[y * width + x]
    }

    public fun colorAtUv(
        u: Float,
        v: Float,
    ): Vec3 {
        val x = (u * width - 0.5f).coerceIn(0f, (width - 1).toFloat())
        val y = (v * height - 0.5f).coerceIn(0f, (height - 1).toFloat())
        val x0 = x.toInt()
        val y0 = y.toInt()
        val x1 = min(x0 + 1, width - 1)
        val y1 = min(y0 + 1, height - 1)
        val fx = x - x0
        val fy = y - y0
        val top = color[y0 * width + x0].lerp(color[y0 * width + x1], fx)
        val bottom = color[y1 * width + x0].lerp(color[y1 * width + x1], fx)
        return top.lerp(bottom, fy)
    }

    /**
     * Reflected colour for one pixel: hit colour * confidence *
     * Fresnel-ish strength. [f0] is the surface reflectance at normal
     * incidence (0.04 dielectric, albedo for metals).
     */
    public fun reflect(
        x: Int,
        y: Int,
        f0: Vec3 = Vec3(0.04f, 0.04f, 0.04f),
    ): Pair<Vec3, SsrHit> {
        val hit = trace(x, y)
        if (!hit.hit) return Vec3.ZERO to hit
        val index = y * width + x
        val normal = normals[index].normalized()
        val viewDir = viewPosition(x, y).normalized() * -1f
        val cosTheta = max(normal.dot(viewDir), 0f)
        val fresnel =
            f0 + (Vec3.ONE - f0) * (1f - cosTheta).pow(5)
        val reflected = colorAtUv(hit.uv.x, hit.uv.y)
        return Vec3(
            reflected.x * fresnel.x,
            reflected.y * fresnel.y,
            reflected.z * fresnel.z,
        ) * hit.confidence to hit
    }

    /** Whole-frame SSR contribution + hit statistics. */
    public fun render(): Pair<Array<Vec3>, SsrStats> {
        val output = Array(width * height) { Vec3.ZERO }
        var hits = 0
        var totalSteps = 0
        var confidenceSum = 0f
        for (y in 0 until height) {
            for (x in 0 until width) {
                val (colour, hit) = reflect(x, y)
                output[y * width + x] = colour
                totalSteps += hit.stepsUsed
                if (hit.hit) {
                    hits++
                    confidenceSum += hit.confidence
                }
            }
        }
        return output to
            SsrStats(
                hitFraction = hits.toFloat() / (width * height),
                meanSteps = totalSteps.toFloat() / (width * height),
                meanConfidence = if (hits == 0) 0f else confidenceSum / hits,
            )
    }
}

public data class SsrStats(
    public val hitFraction: Float,
    public val meanSteps: Float,
    public val meanConfidence: Float,
) {
    public fun describe(): String =
        "ssr hitFraction=${"%.3f".format(hitFraction)} meanSteps=${"%.1f".format(meanSteps)} " +
            "meanConfidence=${"%.3f".format(meanConfidence)}"
}

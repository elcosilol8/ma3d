package dev.ma3d.renderpbr

import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Temporal anti-aliasing + temporal upscaling (FSR2-style) CPU reference.
 *
 * The renderer renders at a lower internal resolution with a sub-pixel
 * camera jitter, reprojects the previous frame's history with motion
 * vectors, rejects history that no longer matches (disocclusion, depth
 * discontinuity, colour variance), and accumulates. The output is at
 * display resolution: history is stored at display size and each output
 * pixel gathers the jittered low-res input, which is what makes this an
 * upscaler rather than plain TAA.
 *
 * This is the deterministic CPU definition the GPU compute pass mirrors:
 * same jitter sequence, same rejection rules, same blend weights, so a
 * golden test here pins the algorithm the shader must reproduce.
 */

/** Quality presets: internal render scale relative to display size. */
public enum class UpscaleQuality(
    public val renderScale: Float,
) {
    NATIVE(1f),
    QUALITY(0.667f),
    BALANCED(0.588f),
    PERFORMANCE(0.5f),
    ULTRA_PERFORMANCE(0.333f),
    ;

    public fun renderSize(
        displayWidth: Int,
        displayHeight: Int,
    ): Pair<Int, Int> {
        require(displayWidth > 0 && displayHeight > 0) { "display size must be positive" }
        return max(1, (displayWidth * renderScale).toInt()) to
            max(1, (displayHeight * renderScale).toInt())
    }

    /** Jitter phases recommended for this scale (more at lower scale). */
    public val jitterPhases: Int
        get() =
            when (this) {
                NATIVE -> 8
                QUALITY -> 18
                BALANCED -> 24
                PERFORMANCE -> 32
                ULTRA_PERFORMANCE -> 48
            }
}

/**
 * Halton(2,3) sub-pixel jitter sequence, centred on zero. Deterministic
 * and low-discrepancy: every phase lands in a different sub-pixel cell,
 * which is what lets accumulation reconstruct detail past the render
 * resolution. Offsets are in render pixels; multiply by 2/size for NDC.
 */
public class JitterSequence(
    public val phases: Int = 16,
) {
    init {
        require(phases in 1..128) { "jitter phases must be in 1..128" }
    }

    /** Jitter for [frameIndex], each component in (-0.5, 0.5). */
    public fun offset(frameIndex: Long): Vec2 {
        val index = (frameIndex % phases).toInt() + 1
        return Vec2(halton(index, 2) - 0.5f, halton(index, 3) - 0.5f)
    }

    /** NDC offset to add to the projection for [frameIndex]. */
    public fun ndcOffset(
        frameIndex: Long,
        renderWidth: Int,
        renderHeight: Int,
    ): Vec2 {
        require(renderWidth > 0 && renderHeight > 0) { "render size must be positive" }
        val jitter = offset(frameIndex)
        return Vec2(jitter.x * 2f / renderWidth, jitter.y * 2f / renderHeight)
    }

    public companion object {
        /** Radical inverse of [index] in [base], in (0, 1). */
        public fun halton(
            index: Int,
            base: Int,
        ): Float {
            require(index >= 0 && base >= 2) { "halton needs index >= 0, base >= 2" }
            var result = 0f
            var fraction = 1f / base
            var remaining = index
            while (remaining > 0) {
                result += fraction * (remaining % base)
                remaining /= base
                fraction /= base
            }
            return result
        }

        /** Phases needed to cover one display pixel at [renderScale]. */
        public fun phasesForScale(renderScale: Float): Int {
            require(renderScale > 0f && renderScale <= 1f) { "renderScale must be in (0, 1]" }
            val ratio = 1f / renderScale
            return (ratio * ratio * 8f).toInt().coerceIn(8, 64)
        }
    }
}

/** One low-res input frame for the temporal resolve. */
public class TemporalInput(
    public val width: Int,
    public val height: Int,
    /** HDR linear colour, row-major, size width*height. */
    public val color: Array<Vec3>,
    /** View depth per pixel (positive, larger = farther). */
    public val depth: FloatArray,
    /** Motion in UV space: currentUv - previousUv per pixel. */
    public val motion: Array<Vec2>,
    /** 0..1 reactive mask: 1 forces fresh colour (particles, transparents). */
    public val reactive: FloatArray = FloatArray(width * height),
) {
    init {
        require(width > 0 && height > 0) { "input size must be positive" }
        require(color.size == width * height) { "color size mismatch" }
        require(depth.size == width * height) { "depth size mismatch" }
        require(motion.size == width * height) { "motion size mismatch" }
        require(reactive.size == width * height) { "reactive size mismatch" }
    }

    public fun sampleColorBilinear(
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

    public fun sampleNearest(
        u: Float,
        v: Float,
    ): Int {
        val x = (u * width).toInt().coerceIn(0, width - 1)
        val y = (v * height).toInt().coerceIn(0, height - 1)
        return y * width + x
    }
}

/** Resolve tuning; defaults match the FSR2-style operating point. */
public data class TemporalSettings(
    /** Weight of fresh colour when history is fully trusted. */
    public val baseBlend: Float = 0.08f,
    /** Relative depth difference that rejects history. */
    public val depthRejectThreshold: Float = 0.05f,
    /** Variance clip strength in standard deviations. */
    public val varianceClipSigma: Float = 1.25f,
    /** Motion (UV) above which history weight fades out. */
    public val motionFadeUv: Float = 0.05f,
    /** RCAS-style sharpening amount after resolve, 0 = off. */
    public val sharpening: Float = 0.35f,
    /** Frames of history before the accumulator is fully converged. */
    public val convergenceFrames: Int = 16,
) {
    init {
        require(baseBlend in 0.01f..1f) { "baseBlend must be in [0.01, 1]" }
        require(depthRejectThreshold > 0f) { "depthRejectThreshold must be positive" }
        require(varianceClipSigma > 0f) { "varianceClipSigma must be positive" }
        require(motionFadeUv > 0f) { "motionFadeUv must be positive" }
        require(sharpening in 0f..1f) { "sharpening must be in [0, 1]" }
        require(convergenceFrames > 0) { "convergenceFrames must be positive" }
    }
}

/** Statistics from one resolve, for quality/budget reporting. */
public data class TemporalStats(
    public val historyRejectedFraction: Float,
    public val meanBlendWeight: Float,
    public val framesAccumulated: Long,
    public val converged: Boolean,
) {
    public fun describe(): String =
        "temporal frames=$framesAccumulated rejected=${"%.3f".format(historyRejectedFraction)} " +
            "meanBlend=${"%.3f".format(meanBlendWeight)} converged=$converged"
}

/**
 * Stateful temporal accumulator at display resolution. Feed one
 * [TemporalInput] per frame; get back display-size HDR colour. Call
 * [reset] on camera cuts / scene changes — history from another scene
 * is worse than no history.
 */
public class TemporalUpscaler(
    public val displayWidth: Int,
    public val displayHeight: Int,
    public val settings: TemporalSettings = TemporalSettings(),
) {
    init {
        require(displayWidth > 0 && displayHeight > 0) { "display size must be positive" }
    }

    private var history: Array<Vec3>? = null
    private var historyDepth: FloatArray? = null

    public var framesAccumulated: Long = 0
        private set

    public var lastStats: TemporalStats? = null
        private set

    public val hasHistory: Boolean
        get() = history != null

    public fun reset() {
        history = null
        historyDepth = null
        framesAccumulated = 0
        lastStats = null
    }

    /**
     * Resolves [input] (render resolution) into display resolution.
     * [jitter] is the sub-pixel offset the input was rendered with, in
     * render pixels; it shifts the gather so accumulated samples land
     * on their true sub-pixel positions.
     */
    @Suppress("LongMethod")
    public fun resolve(
        input: TemporalInput,
        jitter: Vec2 = Vec2.ZERO,
    ): Array<Vec3> {
        val output = Array(displayWidth * displayHeight) { Vec3.ZERO }
        val outputDepth = FloatArray(displayWidth * displayHeight)
        val previous = history
        val previousDepth = historyDepth
        var rejected = 0
        var blendSum = 0f
        val convergence =
            min(1f, (framesAccumulated + 1).toFloat() / settings.convergenceFrames)
        for (y in 0 until displayHeight) {
            for (x in 0 until displayWidth) {
                val u = (x + 0.5f) / displayWidth
                val v = (y + 0.5f) / displayHeight
                // Gather the jittered input at this display pixel: the
                // input sample that covers (u, v) sits at the jittered
                // position, so un-jitter before sampling.
                val gatherU = u - jitter.x / input.width
                val gatherV = v - jitter.y / input.height
                val fresh = input.sampleColorBilinear(gatherU, gatherV)
                val nearest = input.sampleNearest(u, v)
                val depth = input.depth[nearest]
                val motion = input.motion[nearest]
                val reactive = input.reactive[nearest].coerceIn(0f, 1f)
                val index = y * displayWidth + x
                outputDepth[index] = depth
                if (previous == null || previousDepth == null) {
                    output[index] = fresh
                    blendSum += 1f
                    continue
                }
                // Reproject: where was this surface last frame?
                val prevU = u - motion.x
                val prevV = v - motion.y
                if (prevU !in 0f..1f || prevV !in 0f..1f) {
                    output[index] = fresh
                    rejected++
                    blendSum += 1f
                    continue
                }
                val historyColor = sampleHistory(previous, prevU, prevV)
                val historyDepthAt = sampleDepthNearest(previousDepth, prevU, prevV)
                val depthDelta =
                    abs(depth - historyDepthAt) / max(max(depth, historyDepthAt), 1e-4f)
                if (depthDelta > settings.depthRejectThreshold) {
                    output[index] = fresh
                    rejected++
                    blendSum += 1f
                    continue
                }
                val clipped = varianceClip(input, u, v, historyColor)
                val motionLength = sqrt(motion.x * motion.x + motion.y * motion.y)
                val motionFade =
                    (1f - motionLength / settings.motionFadeUv).coerceIn(0f, 1f)
                var blend = settings.baseBlend / max(convergence, 0.05f)
                blend = blend.coerceIn(settings.baseBlend, 1f)
                blend += (1f - blend) * (1f - motionFade) * 0.5f
                blend += (1f - blend) * reactive
                blend = blend.coerceIn(0f, 1f)
                output[index] = clipped.lerp(fresh, blend)
                blendSum += blend
            }
        }
        val pixelCount = displayWidth * displayHeight
        framesAccumulated++
        lastStats =
            TemporalStats(
                historyRejectedFraction = rejected.toFloat() / pixelCount,
                meanBlendWeight = blendSum / pixelCount,
                framesAccumulated = framesAccumulated,
                converged = framesAccumulated >= settings.convergenceFrames,
            )
        history = output.copyOf()
        historyDepth = outputDepth
        return if (settings.sharpening > 0f) {
            sharpen(output, displayWidth, displayHeight, settings.sharpening)
        } else {
            output
        }
    }

    private fun sampleHistory(
        history: Array<Vec3>,
        u: Float,
        v: Float,
    ): Vec3 {
        val x = (u * displayWidth - 0.5f).coerceIn(0f, (displayWidth - 1).toFloat())
        val y = (v * displayHeight - 0.5f).coerceIn(0f, (displayHeight - 1).toFloat())
        val x0 = x.toInt()
        val y0 = y.toInt()
        val x1 = min(x0 + 1, displayWidth - 1)
        val y1 = min(y0 + 1, displayHeight - 1)
        val fx = x - x0
        val fy = y - y0
        val top = history[y0 * displayWidth + x0].lerp(history[y0 * displayWidth + x1], fx)
        val bottom = history[y1 * displayWidth + x0].lerp(history[y1 * displayWidth + x1], fx)
        return top.lerp(bottom, fy)
    }

    private fun sampleDepthNearest(
        depth: FloatArray,
        u: Float,
        v: Float,
    ): Float {
        val x = (u * displayWidth).toInt().coerceIn(0, displayWidth - 1)
        val y = (v * displayHeight).toInt().coerceIn(0, displayHeight - 1)
        return depth[y * displayWidth + x]
    }

    /**
     * Clips history colour to the mean +/- sigma*stddev box of the 3x3
     * neighbourhood of fresh colour. This is what stops ghosting trails
     * behind moving objects without discarding history outright.
     */
    private fun varianceClip(
        input: TemporalInput,
        u: Float,
        v: Float,
        historyColor: Vec3,
    ): Vec3 {
        var mean = Vec3.ZERO
        var meanSq = Vec3.ZERO
        var count = 0
        val centerX = (u * input.width).toInt().coerceIn(0, input.width - 1)
        val centerY = (v * input.height).toInt().coerceIn(0, input.height - 1)
        for (dy in -1..1) {
            for (dx in -1..1) {
                val x = (centerX + dx).coerceIn(0, input.width - 1)
                val y = (centerY + dy).coerceIn(0, input.height - 1)
                val sample = input.color[y * input.width + x]
                mean += sample
                meanSq += Vec3(sample.x * sample.x, sample.y * sample.y, sample.z * sample.z)
                count++
            }
        }
        mean *= 1f / count
        meanSq *= 1f / count

        fun clipChannel(
            value: Float,
            channelMean: Float,
            channelMeanSq: Float,
        ): Float {
            val variance = max(channelMeanSq - channelMean * channelMean, 0f)
            val sigma = sqrt(variance) * settings.varianceClipSigma
            return value.coerceIn(channelMean - sigma, channelMean + sigma)
        }
        return Vec3(
            clipChannel(historyColor.x, mean.x, meanSq.x),
            clipChannel(historyColor.y, mean.y, meanSq.y),
            clipChannel(historyColor.z, mean.z, meanSq.z),
        )
    }

    public companion object {
        /**
         * RCAS-style contrast-adaptive sharpening: unsharp mask whose
         * strength fades where local contrast is already high, so edges
         * do not ring. Operates on HDR colour.
         */
        public fun sharpen(
            image: Array<Vec3>,
            width: Int,
            height: Int,
            amount: Float,
        ): Array<Vec3> {
            require(image.size == width * height) { "image size mismatch" }
            require(amount in 0f..1f) { "amount must be in [0, 1]" }
            if (amount == 0f) return image.copyOf()
            val output = Array(image.size) { Vec3.ZERO }
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val center = image[y * width + x]
                    val left = image[y * width + max(x - 1, 0)]
                    val right = image[y * width + min(x + 1, width - 1)]
                    val up = image[max(y - 1, 0) * width + x]
                    val down = image[min(y + 1, height - 1) * width + x]
                    val neighbours = (left + right + up + down) * 0.25f
                    val detail = center - neighbours
                    val contrast =
                        max(
                            max(abs(detail.x), abs(detail.y)),
                            abs(detail.z),
                        )
                    val adapt = amount / (1f + contrast * 4f)
                    output[y * width + x] = center + detail * adapt
                }
            }
            return output
        }

        /**
         * Motion vectors from camera movement alone (static scene):
         * reprojects each pixel's world point through the previous
         * view-projection. [worldPoints] is null where depth is sky.
         */
        public fun cameraMotionVectors(
            worldPoints: Array<Vec3?>,
            width: Int,
            height: Int,
            previousViewProjection: dev.ma3d.math.Mat4,
        ): Array<Vec2> {
            require(worldPoints.size == width * height) { "worldPoints size mismatch" }
            return Array(width * height) { index ->
                val point = worldPoints[index]
                if (point == null) {
                    Vec2.ZERO
                } else {
                    val clip = previousViewProjection.transformPoint(point)
                    // transformPoint already divides by w in Mat4; NDC to UV.
                    val prevU = clip.x * 0.5f + 0.5f
                    val prevV = 0.5f - clip.y * 0.5f
                    val x = index % width
                    val y = index / width
                    Vec2((x + 0.5f) / width - prevU, (y + 0.5f) / height - prevV)
                }
            }
        }
    }
}

/**
 * Dynamic resolution governor: adjusts render scale to hold a frame-time
 * budget, with hysteresis so scale does not oscillate every frame.
 * Deterministic given the same frame-time series.
 */
public class DynamicResolutionGovernor(
    public val targetFrameMs: Float = 16.67f,
    public val minScale: Float = 0.4f,
    public val maxScale: Float = 1f,
    initialScale: Float = 0.75f,
) {
    init {
        require(targetFrameMs > 0f) { "targetFrameMs must be positive" }
        require(minScale > 0f && maxScale >= minScale && maxScale <= 1f) {
            "require 0 < minScale <= maxScale <= 1"
        }
        require(initialScale in minScale..maxScale) { "initialScale outside [min, max]" }
    }

    public var scale: Float = initialScale
        private set

    private var smoothedMs: Float = targetFrameMs
    private var framesSinceChange: Int = 0

    public var scaleChanges: Int = 0
        private set

    /**
     * Feeds one frame time; returns the (possibly unchanged) scale.
     * Scale moves at most 5% per adjustment and only after a cooldown,
     * and only outside a +/-8% dead band around the target.
     */
    public fun update(frameMs: Float): Float {
        require(frameMs >= 0f) { "frameMs must be >= 0" }
        smoothedMs = smoothedMs * 0.9f + frameMs * 0.1f
        framesSinceChange++
        if (framesSinceChange < COOLDOWN_FRAMES) return scale
        val ratio = smoothedMs / targetFrameMs
        val newScale =
            when {
                ratio > 1.08f -> scale * 0.95f
                ratio < 0.92f -> scale * 1.05f
                else -> scale
            }.coerceIn(minScale, maxScale)
        if (newScale != scale) {
            scale = newScale
            scaleChanges++
            framesSinceChange = 0
        }
        return scale
    }

    public fun renderSize(
        displayWidth: Int,
        displayHeight: Int,
    ): Pair<Int, Int> = max(1, (displayWidth * scale).toInt()) to max(1, (displayHeight * scale).toInt())

    public fun describe(): String =
        "dynamicResolution scale=${"%.3f".format(scale)} smoothedMs=${"%.2f".format(smoothedMs)} " +
            "targetMs=$targetFrameMs changes=$scaleChanges"

    public companion object {
        public const val COOLDOWN_FRAMES: Int = 12
    }
}

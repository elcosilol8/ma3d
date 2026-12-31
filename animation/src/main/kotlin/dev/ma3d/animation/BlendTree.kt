package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec2
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Blend trees and pose blending: 1D/2D blend spaces, additive layers,
 * per-bone masks and crossfade players.
 *
 * Pose blending builds on [Pose.blend]; multi-way blending normalises
 * weights and blends sequentially (order-stable, deterministic).
 */

public object PoseBlending {
    /** Weighted multi-way blend; weights are normalised internally. */
    public fun blendWeighted(poses: List<Pair<Pose, Float>>): Pose {
        require(poses.isNotEmpty()) { "blendWeighted needs poses" }
        val totalWeight = poses.sumOf { max(0f, it.second).toDouble() }.toFloat()
        require(totalWeight > 0f) { "blend weights must sum to a positive value" }
        var result = poses.first().first
        var accumulated = max(0f, poses.first().second)
        for (i in 1 until poses.size) {
            val weight = max(0f, poses[i].second)
            if (weight <= 0f) continue
            val t = weight / (accumulated + weight)
            result = result.blend(poses[i].first, t)
            accumulated += weight
        }
        return result
    }

    /**
     * Masked blend: per-bone weights in [0, 1] control how much of [overlay]
     * applies over [base] (upper-body aim over locomotion, etc.).
     */
    public fun blendMasked(
        base: Pose,
        overlay: Pose,
        boneWeights: List<Float>,
    ): Pose {
        require(base.localTransforms.size == overlay.localTransforms.size) {
            "pose size mismatch"
        }
        require(boneWeights.size == base.localTransforms.size) {
            "boneWeights size mismatch"
        }
        return Pose(
            base.localTransforms.mapIndexed { index, transform ->
                val weight = boneWeights[index].coerceIn(0f, 1f)
                val other = overlay.localTransforms[index]
                Transform(
                    position = transform.position.lerp(other.position, weight),
                    rotation = transform.rotation.slerp(other.rotation, weight),
                    scale = transform.scale.lerp(other.scale, weight),
                )
            },
        )
    }

    /**
     * Additive pose: applies (additive - reference) * weight on top of base.
     * Positions add, rotations compose by the delta quaternion.
     */
    public fun applyAdditive(
        base: Pose,
        additive: Pose,
        reference: Pose,
        weight: Float,
    ): Pose {
        require(base.localTransforms.size == additive.localTransforms.size) {
            "pose size mismatch"
        }
        require(base.localTransforms.size == reference.localTransforms.size) {
            "reference pose size mismatch"
        }
        val w = weight.coerceIn(0f, 1f)
        return Pose(
            base.localTransforms.mapIndexed { index, transform ->
                val add = additive.localTransforms[index]
                val ref = reference.localTransforms[index]
                val deltaPosition = (add.position - ref.position) * w
                val deltaRotation =
                    (add.rotation * ref.rotation.conjugate())
                        .normalized()
                val scaledDelta = Quat.IDENTITY.slerp(deltaRotation, w)
                Transform(
                    position = transform.position + deltaPosition,
                    rotation = (scaledDelta * transform.rotation).normalized(),
                    scale = transform.scale + (add.scale - ref.scale) * w,
                )
            },
        )
    }

    /** Bone mask from a skeleton: 1 for [rootBone] and its descendants. */
    public fun subtreeMask(
        skeleton: Skeleton,
        rootBone: String,
    ): List<Float> {
        val rootIndex = skeleton.indexOf(rootBone)
        require(rootIndex >= 0) { "unknown bone: $rootBone" }
        val mask = MutableList(skeleton.bones.size) { 0f }
        mask[rootIndex] = 1f
        // Parents come before children, so one forward pass propagates.
        for (index in skeleton.bones.indices) {
            val parent = skeleton.bones[index].parentIndex
            if (parent >= 0 && mask[parent] > 0f) {
                mask[index] = 1f
            }
        }
        return mask
    }

    /** Smooth mask falloff by depth from [rootBone] (soft layer boundaries). */
    public fun subtreeMaskFalloff(
        skeleton: Skeleton,
        rootBone: String,
        falloffPerLevel: Float = 0.25f,
    ): List<Float> {
        require(falloffPerLevel in 0f..1f) { "falloffPerLevel must be in [0, 1]" }
        val rootIndex = skeleton.indexOf(rootBone)
        require(rootIndex >= 0) { "unknown bone: $rootBone" }
        val depths = MutableList(skeleton.bones.size) { -1 }
        depths[rootIndex] = 0
        for (index in skeleton.bones.indices) {
            val parent = skeleton.bones[index].parentIndex
            if (parent >= 0 && depths[parent] >= 0) {
                depths[index] = depths[parent] + 1
            }
        }
        return depths.map { depth ->
            if (depth < 0) 0f else max(0f, 1f - depth * falloffPerLevel)
        }
    }
}

/** One sample point in a blend space: parameter position + clip. */
public data class BlendSample1D(
    public val position: Float,
    public val clip: AnimationClip,
)

public data class BlendSample2D(
    public val position: Vec2,
    public val clip: AnimationClip,
)

/**
 * 1D blend space (idle-walk-run by speed): linear interpolation between the
 * two bracketing samples, clamped at the ends.
 */
public class BlendSpace1D(
    samples: List<BlendSample1D>,
) {
    public val samples: List<BlendSample1D> = samples.sortedBy { it.position }

    init {
        require(samples.isNotEmpty()) { "blend space needs samples" }
    }

    /** Weights per sample for parameter [value] (sums to 1). */
    public fun weights(value: Float): List<Float> {
        val result = MutableList(samples.size) { 0f }
        if (samples.size == 1 || value <= samples.first().position) {
            result[0] = 1f
            return result
        }
        if (value >= samples.last().position) {
            result[samples.lastIndex] = 1f
            return result
        }
        for (i in 0 until samples.lastIndex) {
            val a = samples[i]
            val b = samples[i + 1]
            if (value in a.position..b.position) {
                val span = b.position - a.position
                val t = if (span > 0f) (value - a.position) / span else 0f
                result[i] = 1f - t
                result[i + 1] = t
                return result
            }
        }
        result[samples.lastIndex] = 1f
        return result
    }

    public fun samplePose(
        value: Float,
        timeSeconds: Float,
    ): Pose {
        val weights = weights(value)
        val poses =
            samples
                .mapIndexed { index, sample ->
                    sample.clip.sample(timeSeconds) to weights[index]
                }.filter { it.second > 0f }
        return PoseBlending.blendWeighted(poses)
    }
}

/**
 * 2D blend space (strafe locomotion: x = strafe, y = forward speed).
 * Weights use inverse-distance weighting with a power falloff, which is
 * smooth everywhere and exact at sample points. (Gradient-band weighting
 * is smoother for directional sets; IDW is the honest simple choice and
 * behaves well for grid layouts.)
 */
public class BlendSpace2D(
    public val samples: List<BlendSample2D>,
    public val power: Float = 2f,
) {
    init {
        require(samples.isNotEmpty()) { "blend space needs samples" }
        require(power > 0f) { "power must be > 0" }
    }

    public fun weights(point: Vec2): List<Float> {
        val distances = samples.map { it.position.distanceTo(point) }
        val exact = distances.indexOfFirst { it < 1e-6f }
        if (exact >= 0) {
            return List(samples.size) { if (it == exact) 1f else 0f }
        }
        val raw =
            distances.map { distance ->
                1f / distance.toDouble().pow(power.toDouble()).toFloat()
            }
        val total = raw.sum()
        return raw.map { it / total }
    }

    public fun samplePose(
        point: Vec2,
        timeSeconds: Float,
    ): Pose {
        val weights = weights(point)
        val poses =
            samples
                .mapIndexed { index, sample ->
                    sample.clip.sample(timeSeconds) to weights[index]
                }.filter { it.second > 0.001f }
        return PoseBlending.blendWeighted(poses)
    }

    private fun Double.pow(exponent: Double): Double = Math.pow(this, exponent)
}

/** Blend tree node: evaluates to a pose given parameters and time. */
public sealed interface BlendNode {
    public fun evaluate(
        parameters: Map<String, Float>,
        timeSeconds: Float,
    ): Pose

    public class ClipNode(
        public val clip: AnimationClip,
    ) : BlendNode {
        public override fun evaluate(
            parameters: Map<String, Float>,
            timeSeconds: Float,
        ): Pose = clip.sample(timeSeconds)
    }

    public class Blend1DNode(
        public val parameter: String,
        public val space: BlendSpace1D,
    ) : BlendNode {
        public override fun evaluate(
            parameters: Map<String, Float>,
            timeSeconds: Float,
        ): Pose = space.samplePose(parameters[parameter] ?: 0f, timeSeconds)
    }

    public class Blend2DNode(
        public val parameterX: String,
        public val parameterY: String,
        public val space: BlendSpace2D,
    ) : BlendNode {
        public override fun evaluate(
            parameters: Map<String, Float>,
            timeSeconds: Float,
        ): Pose =
            space.samplePose(
                Vec2(parameters[parameterX] ?: 0f, parameters[parameterY] ?: 0f),
                timeSeconds,
            )
    }

    /** Two-child blend driven by a parameter in [0, 1]. */
    public class LerpNode(
        public val parameter: String,
        public val a: BlendNode,
        public val b: BlendNode,
    ) : BlendNode {
        public override fun evaluate(
            parameters: Map<String, Float>,
            timeSeconds: Float,
        ): Pose {
            val weight = (parameters[parameter] ?: 0f).coerceIn(0f, 1f)
            return a
                .evaluate(parameters, timeSeconds)
                .blend(b.evaluate(parameters, timeSeconds), weight)
        }
    }

    /** Additive layer over a base node. */
    public class AdditiveNode(
        public val base: BlendNode,
        public val additive: BlendNode,
        public val reference: Pose,
        public val weightParameter: String? = null,
        public val fixedWeight: Float = 1f,
    ) : BlendNode {
        public override fun evaluate(
            parameters: Map<String, Float>,
            timeSeconds: Float,
        ): Pose {
            val weight =
                if (weightParameter != null) {
                    parameters[weightParameter] ?: 0f
                } else {
                    fixedWeight
                }
            return PoseBlending.applyAdditive(
                base.evaluate(parameters, timeSeconds),
                additive.evaluate(parameters, timeSeconds),
                reference,
                weight,
            )
        }
    }

    /** Masked overlay (e.g. upper body) over a base node. */
    public class MaskedNode(
        public val base: BlendNode,
        public val overlay: BlendNode,
        public val boneMask: List<Float>,
        public val weightParameter: String? = null,
    ) : BlendNode {
        public override fun evaluate(
            parameters: Map<String, Float>,
            timeSeconds: Float,
        ): Pose {
            val scale =
                if (weightParameter != null) {
                    (parameters[weightParameter] ?: 0f).coerceIn(0f, 1f)
                } else {
                    1f
                }
            val scaledMask = boneMask.map { it * scale }
            return PoseBlending.blendMasked(
                base.evaluate(parameters, timeSeconds),
                overlay.evaluate(parameters, timeSeconds),
                scaledMask,
            )
        }
    }
}

/**
 * Crossfade player: plays a clip, crossfades to another over a duration.
 * Time advances only via [update] (deterministic).
 */
public class CrossfadePlayer(
    initialClip: AnimationClip,
) {
    private var currentClip: AnimationClip = initialClip
    private var currentTime: Float = 0f
    private var previousClip: AnimationClip? = null
    private var previousTime: Float = 0f
    private var fadeDuration: Float = 0f
    private var fadeElapsed: Float = 0f

    public var playbackSpeed: Float = 1f

    public val isFading: Boolean get() = previousClip != null

    public fun currentClip(): AnimationClip = currentClip

    public fun currentTime(): Float = currentTime

    public fun fadeProgress(): Float =
        if (previousClip == null || fadeDuration <= 0f) {
            1f
        } else {
            (fadeElapsed / fadeDuration).coerceIn(0f, 1f)
        }

    /** Starts [clip], crossfading over [fadeSeconds] (0 = hard cut). */
    public fun play(
        clip: AnimationClip,
        fadeSeconds: Float = 0.25f,
        restart: Boolean = true,
    ) {
        require(fadeSeconds >= 0f) { "fadeSeconds must be >= 0" }
        if (clip === currentClip && !restart) return
        if (fadeSeconds > 0f) {
            previousClip = currentClip
            previousTime = currentTime
            fadeDuration = fadeSeconds
            fadeElapsed = 0f
        } else {
            previousClip = null
        }
        currentClip = clip
        currentTime = 0f
    }

    public fun update(dt: Float): Pose {
        require(dt >= 0f) { "dt must be >= 0" }
        currentTime += dt * playbackSpeed
        val previous = previousClip
        if (previous == null) {
            return currentClip.sample(currentTime)
        }
        previousTime += dt * playbackSpeed
        fadeElapsed += dt
        val weight = fadeProgress()
        val pose =
            previous
                .sample(previousTime)
                .blend(currentClip.sample(currentTime), weight)
        if (weight >= 1f) {
            previousClip = null
        }
        return pose
    }

    /** True when a non-looping current clip has finished. */
    public fun isFinished(): Boolean = !currentClip.loop && currentTime >= currentClip.durationSeconds

    internal fun sqrtPositive(value: Float): Float = if (value > 0f) sqrt(value) else 0f

    internal fun absValue(value: Float): Float = abs(value)
}

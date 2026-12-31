package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.sin

/**
 * Animation retargeting between skeletons, root-motion extraction,
 * procedural secondary motion (spring bones), clip tools (resample,
 * reverse, trim, mirror) and animation events.
 *
 * Retargeting model: bones matched by name mapping; local rotations are
 * transferred through bind-pose correction
 *   q_target = q_targetBind * (q_sourceBind^-1 * q_source)
 * and root translation is scaled by the height ratio. This is the standard
 * approach and works when both rigs share roughly the same rest pose
 * orientation (e.g. both T-pose).
 */

public class RetargetMap(
    /** target bone name -> source bone name. */
    public val boneMapping: Map<String, String>,
    public val rootBoneName: String = "root",
) {
    init {
        require(boneMapping.isNotEmpty()) { "retarget map needs mappings" }
    }

    public companion object {
        /** Identity mapping for bones present in both skeletons. */
        public fun byName(
            source: Skeleton,
            target: Skeleton,
        ): RetargetMap {
            val sourceNames = source.bones.map { it.name }.toSet()
            val mapping =
                target.bones
                    .filter { it.name in sourceNames }
                    .associate { it.name to it.name }
            require(mapping.isNotEmpty()) { "no common bone names between skeletons" }
            return RetargetMap(mapping)
        }

        /** Common humanoid alias mapping (Mixamo-ish -> Ma3d placeholder). */
        public fun humanoidAliases(): Map<String, String> =
            mapOf(
                "root" to "Hips",
                "spine" to "Spine",
                "head" to "Head",
                "armL" to "LeftArm",
                "armR" to "RightArm",
                "legL" to "LeftLeg",
                "legR" to "RightLeg",
            )
    }
}

public class Retargeter(
    public val source: Skeleton,
    public val target: Skeleton,
    public val map: RetargetMap,
    /** Scale applied to root translation; auto from heights when null. */
    public val translationScale: Float? = null,
) {
    private val pairs: List<Pair<Int, Int>> =
        map.boneMapping.entries.mapNotNull { (targetName, sourceName) ->
            val targetIndex = target.indexOf(targetName)
            val sourceIndex = source.indexOf(sourceName)
            if (targetIndex >= 0 && sourceIndex >= 0) sourceIndex to targetIndex else null
        }

    init {
        require(pairs.isNotEmpty()) { "retarget map matches no bones" }
    }

    public fun mappedBoneCount(): Int = pairs.size

    /** Skeleton height: max bind-pose world Y minus min. */
    public fun skeletonHeight(skeleton: Skeleton): Float {
        val world =
            PoseEvaluator.worldTransforms(
                skeleton,
                Pose(skeleton.bones.map { it.bindPose }),
            )
        val ys = world.map { it.position.y }
        return (ys.max() - ys.min()).coerceAtLeast(0.0001f)
    }

    public fun effectiveTranslationScale(): Float = translationScale ?: (skeletonHeight(target) / skeletonHeight(source))

    /**
     * Retargets one pose. Unmapped target bones keep their bind pose.
     * Root translation (the mapped root bone) is scaled; other bones keep
     * target bind translations (bone lengths belong to the target rig).
     */
    public fun retargetPose(sourcePose: Pose): Pose {
        require(sourcePose.localTransforms.size == source.bones.size) {
            "source pose size mismatch"
        }
        val result = target.bones.map { it.bindPose }.toMutableList()
        val scale = effectiveTranslationScale()
        val rootTargetIndex = target.indexOf(map.rootBoneName)
        for ((sourceIndex, targetIndex) in pairs) {
            val sourceLocal = sourcePose.localTransforms[sourceIndex]
            val sourceBind = source.bones[sourceIndex].bindPose
            val targetBind = target.bones[targetIndex].bindPose
            val delta =
                (sourceBind.rotation.conjugate() * sourceLocal.rotation)
                    .normalized()
            val rotation = (targetBind.rotation * delta).normalized()
            val position =
                if (targetIndex == rootTargetIndex) {
                    // Root motion relative to source bind, scaled.
                    val offset = sourceLocal.position - sourceBind.position
                    targetBind.position + offset * scale
                } else {
                    targetBind.position
                }
            result[targetIndex] = Transform(position, rotation, targetBind.scale)
        }
        return Pose(result)
    }

    /** Retargets a whole clip by resampling at [sampleRate] Hz. */
    public fun retargetClip(
        clip: AnimationClip,
        sampleRate: Float = 30f,
        newName: String = clip.name + "_retargeted",
    ): AnimationClip {
        require(sampleRate > 0f) { "sampleRate must be > 0" }
        val frameCount = maxOf(2, (clip.durationSeconds * sampleRate).toInt() + 1)
        val keyframes =
            (0 until frameCount).map { frame ->
                val time =
                    minOf(
                        clip.durationSeconds,
                        frame / sampleRate,
                    )
                time to retargetPose(clip.sample(time))
            }
        return AnimationClip(newName, clip.durationSeconds, keyframes, clip.loop)
    }
}

/** Root motion extracted from a clip: per-sample root delta. */
public data class RootMotionSample(
    public val time: Float,
    public val position: Vec3,
    public val rotation: Quat,
)

public object RootMotion {
    /** Samples the root bone transform over a clip. */
    public fun extract(
        clip: AnimationClip,
        rootBoneIndex: Int = 0,
        sampleRate: Float = 30f,
    ): List<RootMotionSample> {
        require(sampleRate > 0f) { "sampleRate must be > 0" }
        val frameCount = maxOf(2, (clip.durationSeconds * sampleRate).toInt() + 1)
        return (0 until frameCount).map { frame ->
            val time = minOf(clip.durationSeconds, frame / sampleRate)
            val root = clip.sample(time).localTransforms[rootBoneIndex]
            RootMotionSample(time, root.position, root.rotation)
        }
    }

    /** Total root displacement over the clip (last - first). */
    public fun totalDisplacement(samples: List<RootMotionSample>): Vec3 {
        require(samples.isNotEmpty()) { "no root motion samples" }
        return samples.last().position - samples.first().position
    }

    /** Average root velocity (displacement / duration). */
    public fun averageVelocity(samples: List<RootMotionSample>): Vec3 {
        require(samples.size >= 2) { "need at least 2 samples" }
        val duration = samples.last().time - samples.first().time
        require(duration > 0f) { "samples span zero time" }
        return totalDisplacement(samples) / duration
    }

    /** Removes root translation from a pose (in-place animation). */
    public fun stripTranslation(
        pose: Pose,
        rootBoneIndex: Int = 0,
    ): Pose {
        val locals = pose.localTransforms.toMutableList()
        val root = locals[rootBoneIndex]
        locals[rootBoneIndex] =
            Transform(
                Vec3(0f, root.position.y, 0f),
                root.rotation,
                root.scale,
            )
        return Pose(locals)
    }
}

/**
 * Spring-bone secondary motion: a chain of points simulated with Verlet
 * integration, distance constraints and stiffness toward the animated pose.
 * Used for hair, tails, capes and antennae.
 */
public class SpringBoneChain(
    initialPositions: List<Vec3>,
    public val stiffness: Float = 0.2f,
    public val damping: Float = 0.1f,
    public val gravity: Vec3 = Vec3(0f, -9.81f, 0f),
    public val gravityScale: Float = 0.3f,
) {
    private val positions: MutableList<Vec3> = initialPositions.toMutableList()
    private val previous: MutableList<Vec3> = initialPositions.toMutableList()
    private val segmentLengths: List<Float> =
        (1 until initialPositions.size).map {
            initialPositions[it - 1].distanceTo(initialPositions[it])
        }

    init {
        require(initialPositions.size >= 2) { "spring chain needs at least 2 points" }
        require(stiffness in 0f..1f) { "stiffness must be in [0, 1]" }
        require(damping in 0f..1f) { "damping must be in [0, 1]" }
        require(segmentLengths.all { it > 0f }) { "segments must have positive length" }
    }

    public fun positions(): List<Vec3> = positions.toList()

    /**
     * Advances the chain. [animatedPositions] is where animation wants the
     * joints; the root (index 0) is pinned to it, others spring toward it.
     * [colliders] are (centre, radius) spheres pushed out of.
     */
    public fun update(
        dt: Float,
        animatedPositions: List<Vec3>,
        colliders: List<Pair<Vec3, Float>> = emptyList(),
        wind: Vec3 = Vec3.ZERO,
    ): List<Vec3> {
        require(dt > 0f) { "dt must be > 0" }
        require(animatedPositions.size == positions.size) {
            "animated positions size mismatch"
        }
        positions[0] = animatedPositions[0]
        previous[0] = animatedPositions[0]
        val keep = 1f - damping
        for (i in 1 until positions.size) {
            val current = positions[i]
            val velocity = (current - previous[i]) * keep
            val acceleration = gravity * gravityScale + wind
            previous[i] = current
            var next = current + velocity + acceleration * (dt * dt)
            // Spring toward animated pose.
            next += (animatedPositions[i] - next) * stiffness
            positions[i] = next
        }
        // Distance constraints, root to tip, a few iterations.
        repeat(3) {
            positions[0] = animatedPositions[0]
            for (i in 1 until positions.size) {
                val delta = positions[i] - positions[i - 1]
                val distance = delta.length()
                if (distance > 1e-9f) {
                    positions[i] = positions[i - 1] +
                        delta * (segmentLengths[i - 1] / distance)
                }
            }
            for (i in 1 until positions.size) {
                for ((centre, radius) in colliders) {
                    val delta = positions[i] - centre
                    val distance = delta.length()
                    if (distance < radius && distance > 1e-9f) {
                        positions[i] = centre + delta * (radius / distance)
                    }
                }
            }
        }
        return positions.toList()
    }

    public fun reset(positions: List<Vec3>) {
        require(positions.size == this.positions.size) { "size mismatch" }
        for (i in positions.indices) {
            this.positions[i] = positions[i]
            previous[i] = positions[i]
        }
    }
}

/** Deterministic value noise for procedural idle motion. */
public class ValueNoise1D(
    seed: Long = 1L,
) {
    private val permutation: IntArray = IntArray(512)

    init {
        var state = seed
        val values = (0..255).toMutableList()
        // Fisher-Yates with SplitMix64.
        for (i in values.size - 1 downTo 1) {
            state += -7046029254386353131L
            var z = state
            z = (z xor (z ushr 30)) * -4658895280553007687L
            z = (z xor (z ushr 27)) * -7723592293110705685L
            z = z xor (z ushr 31)
            val j = ((z ushr 1) % (i + 1)).toInt()
            val tmp = values[i]
            values[i] = values[j]
            values[j] = tmp
        }
        for (i in 0 until 512) {
            permutation[i] = values[i and 255]
        }
    }

    private fun hash(index: Int): Float = permutation[index and 511] / 255f * 2f - 1f

    /** Smooth value noise in [-1, 1]. */
    public fun sample(x: Float): Float {
        val floor = kotlin.math.floor(x)
        val index = floor.toInt()
        val fraction = x - floor
        val smooth = fraction * fraction * (3f - 2f * fraction)
        val a = hash(index)
        val b = hash(index + 1)
        return a + (b - a) * smooth
    }

    /** Fractal Brownian motion: summed octaves, normalised to ~[-1, 1]. */
    public fun fbm(
        x: Float,
        octaves: Int = 4,
        lacunarity: Float = 2f,
        gain: Float = 0.5f,
    ): Float {
        require(octaves > 0) { "octaves must be > 0" }
        var amplitude = 1f
        var frequency = 1f
        var sum = 0f
        var totalAmplitude = 0f
        repeat(octaves) {
            sum += sample(x * frequency) * amplitude
            totalAmplitude += amplitude
            amplitude *= gain
            frequency *= lacunarity
        }
        return sum / totalAmplitude
    }
}

/** Procedural pose modifiers: breathing, sway, head look offsets. */
public object ProceduralMotion {
    /**
     * Adds breathing: spine/head pitch oscillation and slight scale.
     * Returns a new pose; [phase] in radians (advance by dt * rate).
     */
    public fun breathing(
        skeleton: Skeleton,
        pose: Pose,
        phase: Float,
        amplitude: Float = 0.02f,
    ): Pose {
        val locals = pose.localTransforms.toMutableList()
        val breath = sin(phase) * amplitude
        for (boneName in listOf("spine", "chest")) {
            val index = skeleton.indexOf(boneName)
            if (index < 0) continue
            val transform = locals[index]
            val pitch = Quat.axisAngle(Vec3.UNIT_X, breath)
            locals[index] =
                Transform(
                    transform.position + Vec3(0f, breath * 0.5f, 0f),
                    (pitch * transform.rotation).normalized(),
                    transform.scale,
                )
        }
        return Pose(locals)
    }

    /** Idle sway: root lateral/vertical noise offset. */
    public fun idleSway(
        pose: Pose,
        time: Float,
        noise: ValueNoise1D,
        amplitude: Float = 0.02f,
        rootBoneIndex: Int = 0,
    ): Pose {
        val locals = pose.localTransforms.toMutableList()
        val root = locals[rootBoneIndex]
        val offset =
            Vec3(
                noise.fbm(time * 0.5f) * amplitude,
                noise.fbm(time * 0.7f + 100f) * amplitude * 0.5f,
                noise.fbm(time * 0.4f + 200f) * amplitude,
            )
        locals[rootBoneIndex] =
            Transform(
                root.position + offset,
                root.rotation,
                root.scale,
            )
        return Pose(locals)
    }
}

/** Clip manipulation tools. */
public object ClipTools {
    /** Resamples a clip at [sampleRate] Hz into a new keyframed clip. */
    public fun resample(
        clip: AnimationClip,
        sampleRate: Float = 30f,
        newName: String = clip.name,
    ): AnimationClip {
        require(sampleRate > 0f) { "sampleRate must be > 0" }
        val frameCount = maxOf(2, (clip.durationSeconds * sampleRate).toInt() + 1)
        val keyframes =
            (0 until frameCount).map { frame ->
                val time = minOf(clip.durationSeconds, frame / sampleRate)
                // Sample with looping disabled semantics via direct time clamp:
                // AnimationClip.sample wraps when loop=true; use raw time for
                // the final frame of looping clips to preserve the end pose.
                val sampleTime =
                    if (clip.loop && time >= clip.durationSeconds) {
                        clip.durationSeconds - 0.0001f
                    } else {
                        time
                    }
                time to clip.sample(sampleTime)
            }
        return AnimationClip(newName, clip.durationSeconds, keyframes, clip.loop)
    }

    /** Reversed clip (plays backwards). */
    public fun reverse(
        clip: AnimationClip,
        sampleRate: Float = 30f,
    ): AnimationClip {
        require(sampleRate > 0f) { "sampleRate must be > 0" }
        val frameCount = maxOf(2, (clip.durationSeconds * sampleRate).toInt() + 1)
        val keyframes =
            (0 until frameCount).map { frame ->
                val time = minOf(clip.durationSeconds, frame / sampleRate)
                val sourceTime = clip.durationSeconds - time
                val sampleTime =
                    if (clip.loop && sourceTime >= clip.durationSeconds) {
                        clip.durationSeconds - 0.0001f
                    } else {
                        sourceTime
                    }
                time to clip.sample(sampleTime)
            }
        return AnimationClip(clip.name + "_reversed", clip.durationSeconds, keyframes, clip.loop)
    }

    /** Trims a clip to [start, end] seconds. */
    public fun trim(
        clip: AnimationClip,
        startSeconds: Float,
        endSeconds: Float,
        sampleRate: Float = 30f,
    ): AnimationClip {
        require(startSeconds >= 0f && endSeconds > startSeconds) {
            "invalid trim range [$startSeconds, $endSeconds]"
        }
        require(endSeconds <= clip.durationSeconds + 0.001f) {
            "trim end beyond clip duration"
        }
        val duration = endSeconds - startSeconds
        val frameCount = maxOf(2, (duration * sampleRate).toInt() + 1)
        val keyframes =
            (0 until frameCount).map { frame ->
                val localTime = minOf(duration, frame / sampleRate)
                localTime to clip.sample(startSeconds + localTime)
            }
        return AnimationClip(clip.name + "_trimmed", duration, keyframes, loop = false)
    }

    /**
     * Mirrors a pose across the YZ plane (x -> -x), swapping L/R bones
     * whose names contain the given markers. Rotations are mirrored by
     * negating y/z quaternion components.
     */
    public fun mirrorPose(
        skeleton: Skeleton,
        pose: Pose,
        leftMarker: String = "L",
        rightMarker: String = "R",
    ): Pose {
        require(pose.localTransforms.size == skeleton.bones.size) { "pose size mismatch" }
        val result = pose.localTransforms.toMutableList()

        fun mirrored(transform: Transform): Transform =
            Transform(
                Vec3(-transform.position.x, transform.position.y, transform.position.z),
                Quat(
                    transform.rotation.x,
                    -transform.rotation.y,
                    -transform.rotation.z,
                    transform.rotation.w,
                ).normalized(),
                transform.scale,
            )
        val handled = mutableSetOf<Int>()
        for (index in skeleton.bones.indices) {
            if (index in handled) continue
            val name = skeleton.bones[index].name
            val partnerName =
                when {
                    name.endsWith(leftMarker) ->
                        name.dropLast(leftMarker.length) + rightMarker
                    name.endsWith(rightMarker) ->
                        name.dropLast(rightMarker.length) + leftMarker
                    name.contains("Left") -> name.replace("Left", "Right")
                    name.contains("Right") -> name.replace("Right", "Left")
                    else -> null
                }
            val partnerIndex =
                if (partnerName != null) {
                    skeleton.indexOf(partnerName)
                } else {
                    -1
                }
            if (partnerIndex >= 0 && partnerIndex != index) {
                result[index] = mirrored(pose.localTransforms[partnerIndex])
                result[partnerIndex] = mirrored(pose.localTransforms[index])
                handled.add(index)
                handled.add(partnerIndex)
            } else {
                result[index] = mirrored(pose.localTransforms[index])
                handled.add(index)
            }
        }
        return Pose(result)
    }

    /** Time-scaled clip (speed multiplier via duration change). */
    public fun scaleTime(
        clip: AnimationClip,
        speedFactor: Float,
    ): AnimationClip {
        require(speedFactor > 0f) { "speedFactor must be > 0" }
        val newDuration = clip.durationSeconds / speedFactor
        val frameCount = 31
        val keyframes =
            (0 until frameCount).map { frame ->
                val localTime = newDuration * frame / (frameCount - 1)
                localTime to clip.sample(localTime * speedFactor)
            }
        return AnimationClip(clip.name, newDuration, keyframes, clip.loop)
    }

    internal fun absValue(value: Float): Float = abs(value)
}

/** Animation event markers on a clip timeline. */
public data class AnimEvent(
    public val time: Float,
    public val name: String,
    public val payload: String = "",
) {
    init {
        require(time >= 0f) { "event time must be >= 0" }
        require(name.isNotBlank()) { "event name must not be blank" }
    }
}

/**
 * Fires events as clip time advances, handling looping wrap. Feed it the
 * previous and current clip times each frame.
 */
public class AnimEventTrack(
    events: List<AnimEvent>,
    public val clipDuration: Float,
    public val loop: Boolean = true,
) {
    public val events: List<AnimEvent> = events.sortedBy { it.time }

    init {
        require(clipDuration > 0f) { "clipDuration must be > 0" }
        require(this.events.all { it.time <= clipDuration }) {
            "event time beyond clip duration"
        }
    }

    /**
     * Events crossed moving from [previousTime] to [currentTime]
     * (both may exceed duration when looping; wrap is handled).
     */
    public fun crossedEvents(
        previousTime: Float,
        currentTime: Float,
    ): List<AnimEvent> {
        if (currentTime < previousTime) return emptyList()
        val result = mutableListOf<AnimEvent>()
        if (!loop) {
            for (event in events) {
                if (event.time > previousTime && event.time <= currentTime) {
                    result.add(event)
                }
            }
            return result
        }
        var start = previousTime
        var remaining = currentTime - previousTime
        // Cap iterations to avoid pathological huge dt loops.
        var guard = 0
        while (remaining > 0f && guard < 100) {
            guard++
            val cycleStart = kotlin.math.floor(start / clipDuration) * clipDuration
            val cycleEnd = cycleStart + clipDuration
            val segmentEnd = minOf(start + remaining, cycleEnd)
            for (event in events) {
                val eventAbsolute = cycleStart + event.time
                if (eventAbsolute > start && eventAbsolute <= segmentEnd) {
                    result.add(event)
                }
            }
            remaining -= segmentEnd - start
            start = segmentEnd
            if (segmentEnd == cycleEnd && remaining > 0f) {
                // Continue into next cycle; events at exactly cycle start
                // (time 0) fire via the > start check next iteration only
                // when start moves past them, so fire time-0 events here.
                for (event in events) {
                    if (event.time == 0f) result.add(event)
                }
            }
        }
        return result
    }
}

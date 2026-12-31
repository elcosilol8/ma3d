package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3

/** One bone in a skeleton. Parents always come before children. */
public data class Bone(
    public val name: String,
    public val parentIndex: Int,
    public val bindPose: Transform,
)

/** A skeleton with validated parent ordering. */
public class Skeleton(
    public val bones: List<Bone>,
) {
    init {
        require(bones.isNotEmpty()) { "skeleton needs at least one bone" }
        bones.forEachIndexed { index, bone ->
            require(bone.parentIndex < index) { "bone ${bone.name} parent must come first" }
            require(bone.parentIndex >= -1) { "bone ${bone.name} parent index invalid" }
        }
        require(bones.map { it.name }.distinct().size == bones.size) { "duplicate bone name" }
    }

    public fun indexOf(name: String): Int = bones.indexOfFirst { it.name == name }
}

/** Local transforms per bone at one instant. */
public class Pose(
    public val localTransforms: List<Transform>,
) {
    public fun blend(
        other: Pose,
        weight: Float,
    ): Pose {
        require(other.localTransforms.size == localTransforms.size) { "pose size mismatch" }
        val w = weight.coerceIn(0f, 1f)
        return Pose(
            localTransforms.zip(other.localTransforms).map { (a, b) ->
                Transform(
                    position = a.position.lerp(b.position, w),
                    rotation = a.rotation.slerp(b.rotation, w),
                    scale = a.scale.lerp(b.scale, w),
                )
            },
        )
    }
}

/** A keyframed clip: poses at sorted times, sampled with interpolation. */
public class AnimationClip(
    public val name: String,
    public val durationSeconds: Float,
    private val keyframes: List<Pair<Float, Pose>>,
    public val loop: Boolean = true,
) {
    init {
        require(durationSeconds > 0f) { "duration must be positive" }
        require(keyframes.isNotEmpty()) { "clip needs keyframes" }
        require(keyframes.zipWithNext().all { (a, b) -> a.first < b.first }) {
            "keyframes must be strictly increasing"
        }
    }

    public fun sample(timeSeconds: Float): Pose {
        var t = timeSeconds
        if (loop) {
            t %= durationSeconds
            if (t < 0f) t += durationSeconds
        } else {
            t = t.coerceIn(0f, durationSeconds)
        }
        val first = keyframes.first()
        val last = keyframes.last()
        if (t <= first.first) return first.second
        if (t >= last.first) return last.second
        for (i in 0 until keyframes.size - 1) {
            val (t0, p0) = keyframes[i]
            val (t1, p1) = keyframes[i + 1]
            if (t in t0..t1) {
                val weight = if (t1 == t0) 0f else (t - t0) / (t1 - t0)
                return p0.blend(p1, weight)
            }
        }
        return last.second
    }
}

/** Computes world transforms for a pose over a skeleton, parent first. */
public object PoseEvaluator {
    public fun worldTransforms(
        skeleton: Skeleton,
        pose: Pose,
    ): List<Transform> {
        require(pose.localTransforms.size == skeleton.bones.size) { "pose/skeleton size mismatch" }
        val world = MutableList(skeleton.bones.size) { Transform.IDENTITY }
        skeleton.bones.forEachIndexed { index, bone ->
            val local = pose.localTransforms[index]
            world[index] = if (bone.parentIndex < 0) local else world[bone.parentIndex].compose(local)
        }
        return world
    }

    /** Placeholder humanoid rig used by the vertical slice character. */
    public fun placeholderRig(): Skeleton =
        Skeleton(
            listOf(
                Bone("root", -1, Transform(Vec3(0f, 0.9f, 0f), Quat.IDENTITY, Vec3.ONE)),
                Bone("spine", 0, Transform(Vec3(0f, 0.35f, 0f), Quat.IDENTITY, Vec3.ONE)),
                Bone("head", 1, Transform(Vec3(0f, 0.45f, 0f), Quat.IDENTITY, Vec3.ONE)),
                Bone("armL", 1, Transform(Vec3(-0.35f, 0.3f, 0f), Quat.IDENTITY, Vec3.ONE)),
                Bone("armR", 1, Transform(Vec3(0.35f, 0.3f, 0f), Quat.IDENTITY, Vec3.ONE)),
                Bone("legL", 0, Transform(Vec3(-0.15f, -0.45f, 0f), Quat.IDENTITY, Vec3.ONE)),
                Bone("legR", 0, Transform(Vec3(0.15f, -0.45f, 0f), Quat.IDENTITY, Vec3.ONE)),
            ),
        )
}

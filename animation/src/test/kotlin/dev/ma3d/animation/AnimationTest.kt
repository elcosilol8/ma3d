package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class AnimationTest {
    private fun poseAt(
        x: Float,
        boneCount: Int,
    ): Pose = Pose(List(boneCount) { Transform(Vec3(x, 0f, 0f), Quat.IDENTITY, Vec3.ONE) })

    @Test
    public fun clipSamplesAndLoops() {
        val clip =
            AnimationClip(
                name = "slide",
                durationSeconds = 2f,
                keyframes = listOf(0f to poseAt(0f, 1), 2f to poseAt(4f, 1)),
            )
        assertEquals(
            2f,
            clip
                .sample(1f)
                .localTransforms[0]
                .position.x,
        )
        assertEquals(
            2f,
            clip
                .sample(3f)
                .localTransforms[0]
                .position.x,
        )
        assertEquals(
            0f,
            clip
                .sample(2f)
                .localTransforms[0]
                .position.x,
        )
    }

    @Test
    public fun poseBlendInterpolates() {
        val blended = poseAt(0f, 2).blend(poseAt(10f, 2), 0.25f)
        assertEquals(2.5f, blended.localTransforms[1].position.x)
    }

    @Test
    public fun placeholderRigWorldTransformsStack() {
        val skeleton = PoseEvaluator.placeholderRig()
        val bind = Pose(skeleton.bones.map { it.bindPose })
        val world = PoseEvaluator.worldTransforms(skeleton, bind)
        val head = world[skeleton.indexOf("head")]
        assertTrue(abs(head.position.y - 1.7f) < 0.001f)
        val leg = world[skeleton.indexOf("legL")]
        assertTrue(abs(leg.position.y - 0.45f) < 0.001f)
    }

    @Test
    public fun skeletonRejectsChildBeforeParent() {
        assertFailsWith<IllegalArgumentException> {
            Skeleton(listOf(Bone("child", 0, Transform.IDENTITY)))
        }
    }
}

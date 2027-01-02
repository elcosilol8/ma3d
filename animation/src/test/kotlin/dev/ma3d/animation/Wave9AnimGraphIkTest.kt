package dev.ma3d.animation

import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedVec3
import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Wave9AnimGraphIkTest {
    private fun poseWith(
        boneCount: Int,
        translation: Vec3,
    ): DetPose {
        val pose = DetPose(boneCount)
        for (bone in 0 until boneCount) {
            pose[bone] = BoneTransform(translation * (bone + 1).toFloat())
        }
        return pose
    }

    private fun track(
        name: String,
        from: Vec3,
        to: Vec3,
    ): DetClipTrack =
        DetClipTrack(
            name,
            Fixed32.ONE,
            listOf(
                DetClipTrack.Keyframe(Fixed32.ZERO, poseWith(3, from)),
                DetClipTrack.Keyframe(Fixed32.ONE, poseWith(3, to)),
            ),
        )

    @Test
    fun `clip track loop modes and sampling`() {
        val clip = track("walk", Vec3.ZERO, Vec3(2f, 0f, 0f))
        val pose = DetPose(3)
        clip.sample(Fixed32.HALF, pose)
        assertTrue(abs(pose[0].translation.x - 1f) < 0.01f)
        clip.sample(Fixed32.ofDouble(2.5), pose)
        assertTrue(abs(pose[0].translation.x - 1f) < 0.01f, "loop wraps")
        val once =
            DetClipTrack(
                "once",
                Fixed32.ONE,
                clip.keyframes,
                DetLoopMode.ONCE,
            )
        once.sample(Fixed32.ofInt(5), pose)
        assertTrue(abs(pose[0].translation.x - 2f) < 0.01f)
        val pingPong = DetClipTrack("pp", Fixed32.ONE, clip.keyframes, DetLoopMode.PING_PONG)
        pingPong.sample(Fixed32.ofDouble(1.5), pose)
        assertTrue(abs(pose[0].translation.x - 1f) < 0.01f)
    }

    @Test
    fun `graph blend space additive mask evaluation`() {
        val idle = DetClipNode(1, track("idle", Vec3.ZERO, Vec3.ZERO))
        val walk = DetClipNode(2, track("walk", Vec3(1f, 0f, 0f), Vec3(1f, 0f, 0f)))
        val run = DetClipNode(3, track("run", Vec3(3f, 0f, 0f), Vec3(3f, 0f, 0f)))
        val space =
            DetBlendSpaceNode(
                4,
                listOf(
                    DetBlendSpaceNode.Sample(Fixed32.ZERO, 1),
                    DetBlendSpaceNode.Sample(Fixed32.ONE, 2),
                    DetBlendSpaceNode.Sample(Fixed32.ofInt(2), 3),
                ),
                parameter = "speed",
            )
        val lean = DetClipNode(5, track("lean", Vec3(0f, 1f, 0f), Vec3(0f, 1f, 0f)))
        val additive = DetAdditiveNode(6, base = 4, additive = 5, constantWeight = Fixed32.HALF)
        val graph = DetAnimGraph(listOf(additive, space, run, idle, walk, lean), rootId = 6, boneCount = 3)
        val parameters = DetAnimParameters()
        parameters.set("speed", Fixed32.ofDouble(1.5))
        val pose = DetPose(3)
        graph.evaluate(Fixed32.ZERO, parameters, pose)
        assertTrue(abs(pose[0].translation.x - 2f) < 0.05f, "x=${pose[0].translation.x}")
        assertTrue(pose[0].translation.y > 0.1f, "additive lean y=${pose[0].translation.y}")
        assertEquals(listOf(1, 2, 3, 4, 5, 6), graph.evaluationOrderIds().sorted())
        assertTrue(graph.structureHash() != 0L)
    }

    @Test
    fun `graph rejects cycles and unknown inputs`() {
        val a = DetBlendNode(1, 2, 2)
        val b = DetBlendNode(2, 1, 1)
        assertFailsWith<IllegalArgumentException> {
            DetAnimGraph(listOf(a, b), rootId = 1, boneCount = 1)
        }
        assertFailsWith<IllegalArgumentException> {
            DetAnimGraph(listOf(DetBlendNode(1, 99, 99)), rootId = 1, boneCount = 1)
        }
    }

    @Test
    fun `fabrik reaches target preserves lengths and bend limit`() {
        val chain =
            DetFabrikChain(
                listOf(
                    FixedVec3.ZERO,
                    FixedVec3.of(0.0, 1.0, 0.0),
                    FixedVec3.of(0.0, 2.0, 0.0),
                    FixedVec3.of(0.0, 3.0, 0.0),
                ),
            )
        val error = chain.solve(FixedVec3.of(1.5, 1.5, 0.0))
        assertTrue(error.toDouble() < 0.05, "error=$error")
        for (index in 0 until chain.jointCount - 1) {
            val length = chain.joint(index).distanceTo(chain.joint(index + 1))
            assertTrue(abs(length.toDouble() - 1.0) < 0.02, "segment $index length $length")
        }
        val unreachable = chain.solve(FixedVec3.of(10.0, 0.0, 0.0))
        assertTrue(unreachable.toDouble() > 6.0)
        assertTrue(chain.endEffector().x.toDouble() > 2.9)
        val snapshot = chain.snapshot()
        val hash = chain.hash64()
        chain.solve(FixedVec3.of(0.0, 1.0, 0.0))
        chain.restore(snapshot)
        assertEquals(hash, chain.hash64())
    }

    @Test
    fun `ccd ik reaches target`() {
        val chain =
            DetCcdIk(
                listOf(
                    FixedVec3.ZERO,
                    FixedVec3.of(1.0, 0.0, 0.0),
                    FixedVec3.of(2.0, 0.0, 0.0),
                ),
            )
        val error = chain.solve(FixedVec3.of(1.0, 1.0, 0.0), iterations = 64)
        assertTrue(error.toDouble() < 0.1, "error=$error joints=${chain.joints()}")
    }

    @Test
    fun `look at chain distributes and clamps`() {
        val chain =
            DetLookAtChain(
                boneWeights = listOf(Fixed32.ONE, Fixed32.ONE, Fixed32.ofInt(2)),
                maxYawPerBone = Fixed32.ofDouble(0.3),
                maxPitchPerBone = Fixed32.ofDouble(0.2),
            )
        val desired =
            chain.desiredAngles(
                FixedVec3.ZERO,
                Fixed32.ZERO,
                FixedVec3.of(0.0, 0.0, -5.0),
            )
        assertTrue(abs(desired.yaw.toDouble()) < 0.05, "yaw=${desired.yaw}")
        val distributed = chain.distribute(DetLookAtChain.BoneAim(Fixed32.ofDouble(0.8), Fixed32.ZERO))
        val total = distributed.fold(0.0) { sum, aim -> sum + aim.yaw.toDouble() }
        assertTrue(abs(total - 0.8) < 0.05, "total=$total")
        assertTrue(distributed.all { it.yaw.toDouble() <= 0.31 })
    }

    @Test
    fun `phase sync maps markers and stride scale`() {
        val sync =
            DetPhaseSync(
                markersA = listOf(Fixed32.ZERO, Fixed32.HALF),
                markersB = listOf(Fixed32.ofDouble(0.25), Fixed32.ofDouble(0.75)),
            )
        assertTrue(abs(sync.mapPhase(Fixed32.ZERO).toDouble() - 0.25) < 0.02)
        assertTrue(abs(sync.mapPhase(Fixed32.HALF).toDouble() - 0.75) < 0.02)
        assertTrue(abs(sync.mapPhase(Fixed32.ofDouble(0.25)).toDouble() - 0.5) < 0.02)
        val scale = sync.strideSpeedScale(Fixed32.ofInt(2), Fixed32.ONE)
        assertTrue(abs(scale.toDouble() - 2.0) < 0.01)
    }

    @Test
    fun `pose mirror swaps and flips`() {
        val source = DetPose(2)
        source[0] = BoneTransform(Vec3(1f, 2f, 3f), Quat.axisAngle(Vec3.UNIT_Y, 0.5f))
        source[1] = BoneTransform(Vec3(-1f, 0f, 0f))
        val out = DetPose(2)
        DetPoseMirror.mirror(source, intArrayOf(1, 0), out)
        assertTrue(abs(out[0].translation.x - 1f) < 0.01f)
        assertTrue(abs(out[1].translation.x + 1f) < 0.01f)
        assertTrue(abs(out[1].translation.y - 2f) < 0.01f)
    }
}

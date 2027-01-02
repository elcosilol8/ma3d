package dev.ma3d.animation

import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedVec3
import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Wave8AnimationGraphTest {
    private fun poseWith(
        bones: Int,
        offset: Float,
    ): DetPose {
        val pose = DetPose(bones)
        for (index in 0 until bones) {
            pose[index] = BoneTransform(Vec3(offset, index.toFloat(), 0f))
        }
        return pose
    }

    @Test fun `pose blending masks and layers`() {
        val base = poseWith(4, 0f)
        val target = poseWith(4, 10f)
        val mask = BoneMask.none(4)
        mask.setWeight(1, 1f)
        base.blendTowards(target, 0.5f, mask)
        assertEquals(0f, base[0].translation.x)
        assertEquals(5f, base[1].translation.x)
        val layered = poseWith(4, 0f)
        layered.addLayer(poseWith(4, 2f), 0.5f)
        assertEquals(1f, layered[0].translation.x)
        val many = DetPose(2)
        many.blendMany(listOf(poseWith(2, 0f), poseWith(2, 10f)), listOf(1f, 3f))
        assertEquals(7.5f, many[0].translation.x)
    }

    @Test fun `mask subtree and forward kinematics`() {
        val parents = intArrayOf(-1, 0, 1, 1)
        val mask = BoneMask.none(4)
        mask.setSubtree(1, parents, 1f)
        assertEquals(0f, mask.weightOf(0))
        assertEquals(1f, mask.weightOf(3))
        val hierarchy = SkeletonHierarchy(parents, DetPose(4))
        val pose = DetPose(4)
        pose[0] = BoneTransform(Vec3(1f, 0f, 0f))
        pose[1] = BoneTransform(Vec3(0f, 2f, 0f))
        pose[2] = BoneTransform(Vec3(0f, 0f, 3f))
        val model = hierarchy.forwardKinematics(pose)
        assertEquals(Vec3(1f, 2f, 3f), model[2].translation)
        assertTrue(hierarchy.isDescendantOf(3, 0))
        assertEquals(listOf(2, 3), hierarchy.childrenOf(1))
        assertEquals(2, hierarchy.depthOf(2))
    }

    @Test fun `clip player fires events once per loop`() {
        val player =
            ClipPlayer(
                duration = Fixed32.ONE,
                looping = true,
                events =
                    listOf(
                        DetAnimEvent("step", Fixed32.HALF),
                        DetAnimEvent("hit", Fixed32.ofDouble(0.75)),
                    ),
            )
        val fired = mutableListOf<String>()
        repeat(130) {
            fired.addAll(player.advance(Fixed32.ofRatio(1, 60)).map { it.name })
        }
        assertEquals(listOf("step", "hit", "step", "hit"), fired)
        assertEquals(2L, player.loopsCompleted)
        val once = ClipPlayer(Fixed32.ONE, looping = false)
        repeat(90) { once.advance(Fixed32.ofRatio(1, 60)) }
        assertTrue(once.finished)
    }

    @Test fun `state machine crossfades and transitions`() {
        fun state(
            name: String,
            offset: Float,
        ): DetAnimState =
            DetAnimState(name, ClipPlayer(Fixed32.ONE)) { _, out ->
                for (index in 0 until out.boneCount) {
                    out[index] = BoneTransform(Vec3(offset, 0f, 0f))
                }
            }
        var shouldRun = false
        val machine = AnimStateMachine(listOf(state("idle", 0f), state("run", 10f)), "idle")
        machine.addTransition(
            DetAnimTransition("idle", "run", Fixed32.ofDouble(0.2), condition = { shouldRun }),
        )
        val out = DetPose(2)
        val scratch = DetPose(2)
        machine.update(Fixed32.ofRatio(1, 60), out, scratch)
        assertEquals(0f, out[0].translation.x)
        shouldRun = true
        machine.update(Fixed32.ofDouble(0.1), out, scratch)
        assertTrue(machine.isBlending)
        assertTrue(out[0].translation.x in 1f..9f)
        machine.update(Fixed32.ofDouble(0.2), out, scratch)
        assertEquals("run", machine.current.name)
        assertEquals(10f, out[0].translation.x)
    }

    @Test fun `two bone ik reaches and clamps`() {
        val solution =
            TwoBoneIk.solve(
                root = Vec3.ZERO,
                target = Vec3(1.5f, 0f, 0f),
                pole = Vec3(0f, 0f, 1f),
                upperLength = 1f,
                lowerLength = 1f,
            )
        assertTrue(solution.reachedTarget)
        assertTrue(abs(solution.midJoint.distanceTo(Vec3.ZERO) - 1f) < 0.001f)
        assertTrue(abs(solution.endEffector.distanceTo(solution.midJoint) - 1f) < 0.001f)
        val far = TwoBoneIk.solve(Vec3.ZERO, Vec3(10f, 0f, 0f), Vec3(0f, 1f, 0f), 1f, 1f)
        assertTrue(!far.reachedTarget)
        assertTrue(far.endEffector.length() <= 2f)
    }

    @Test fun `foot placement and root motion`() {
        val placement = DetFootPlacement()
        val result =
            placement.solve(
                Vec3(0f, 0.1f, 0f),
                Vec3(1f, 0.1f, 0f),
                groundHeightAt = { Vec3(0f, 0.5f, 0f).let { 0.5f to Vec3.UP } },
            )
        assertTrue(result.leftFoot.grounded)
        assertTrue(result.pelvisOffsetY > 0f)
        val track =
            RootMotionTrack.fromVec3Samples(
                listOf(Vec3.ZERO, Vec3(1f, 0f, 0f), Vec3(2f, 0f, 0f)),
                durationSeconds = 1.0,
            )
        assertEquals(FixedVec3.of(2.0, 0.0, 0.0), track.totalDisplacement)
        val wrapDelta = track.delta(Fixed32.ofDouble(0.75), Fixed32.ofDouble(0.25))
        assertEquals(Fixed32.ONE, wrapDelta.x)
        assertEquals(Fixed32.ofInt(2), track.averageSpeed())
    }

    @Test fun `spring bone settles and aim respects limits`() {
        val spring = DetSpringBone(Fixed32.ofInt(50), Fixed32.ofInt(8), FixedVec3.of(0.0, -1.0, 0.0))
        val anchor = FixedVec3.ZERO
        repeat(600) { spring.step(anchor, Fixed32.ofRatio(1, 60), gravity = FixedVec3.ZERO) }
        assertTrue(spring.position.distanceTo(FixedVec3.of(0.0, -1.0, 0.0)).toDouble() < 0.05)
        val aim =
            AimSolver.aim(
                FixedVec3.ZERO,
                FixedVec3.of(10.0, 0.0, 0.0),
                maxYaw = Fixed32.ofDouble(0.5),
                maxPitch = Fixed32.ofDouble(0.5),
            )
        assertTrue(!aim.withinLimits)
        assertTrue(abs(aim.yaw.toDouble()) <= 0.51)
        val direction = AimSolver.directionFromYawPitch(Fixed32.ZERO, Fixed32.ZERO)
        assertEquals(FixedVec3.of(0.0, 0.0, -1.0), direction)
        assertEquals(Quat.IDENTITY, BoneTransform.IDENTITY.rotation)
    }
}

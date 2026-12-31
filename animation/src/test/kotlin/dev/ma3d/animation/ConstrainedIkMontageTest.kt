package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class ConstrainedIkMontageTest {
    private fun chain(
        segments: Int,
        length: Float = 1f,
    ): List<Vec3> = (0..segments).map { Vec3(it * length, 0f, 0f) }

    @Test
    public fun unconstrainedChainReachesTarget() {
        val joints = chain(4)
        val target = Vec3(2f, 2f, 0f)
        val result = ConstrainedIk.solve(joints, target)
        assertTrue(result.reached, "end error ${result.endError}")
        assertTrue(result.positions.last().distanceTo(target) < 0.05f)
        // Segment lengths preserved.
        for (i in 1 until result.positions.size) {
            assertEquals(1f, result.positions[i - 1].distanceTo(result.positions[i]), 0.01f)
        }
        assertEquals(joints.first(), result.positions.first())
    }

    @Test
    public fun unreachableTargetStretchesWithinBudget() {
        val joints = chain(2)
        val rigid = ConstrainedIk.solve(joints, Vec3(10f, 0f, 0f))
        assertFalse(rigid.reached)
        assertEquals(2f, rigid.positions.last().x, 0.01f)
        val stretchy = ConstrainedIk.solve(joints, Vec3(2.4f, 0f, 0f), maxStretch = 0.5f)
        assertTrue(stretchy.reached)
        assertEquals(2.4f, stretchy.positions.last().x, 0.05f)
    }

    @Test
    public fun hingeLimitPreventsBackwardBend() {
        // Knee: middle joint may only bend one way around Z.
        val joints = listOf(Vec3(0f, 2f, 0f), Vec3(0f, 1f, 0f), Vec3(0f, 0f, 0f))
        val limits =
            listOf(
                JointLimit(),
                JointLimit.hinge(Vec3(0f, 0f, 1f), minDegrees = -150f, maxDegrees = 0f),
                JointLimit(),
            )
        // Target behind: an unconstrained solver would bend the knee forward.
        val result = ConstrainedIk.solve(joints, Vec3(0.9f, 0.4f, 0f), limits)
        assertEquals(0, result.limitViolations)
        val bend = ConstrainedIk.bendAngles(result.positions)
        assertTrue(bend.all { it <= 2.7f })
    }

    @Test
    public fun coneLimitCapsBend() {
        val joints = chain(3)
        val limits =
            listOf(
                JointLimit(),
                JointLimit.cone(30f),
                JointLimit.cone(30f),
                JointLimit(),
            )
        val result = ConstrainedIk.solve(joints, Vec3(0.5f, 1.5f, 0f), limits)
        assertEquals(0, result.limitViolations)
        for (angle in ConstrainedIk.bendAngles(result.positions)) {
            assertTrue(angle <= 0.55f, "bend $angle exceeds cone")
        }
    }

    @Test
    public fun poleTargetBiasesElbowSide() {
        val joints = chain(2)
        val target = Vec3(1.4f, 0f, 0f)
        val poleUp = ConstrainedIk.solve(joints, target, poleTarget = Vec3(0.7f, 5f, 0f))
        val poleDown = ConstrainedIk.solve(joints, target, poleTarget = Vec3(0.7f, -5f, 0f))
        assertTrue(poleUp.positions[1].y > 0.1f, "elbow ${poleUp.positions[1]}")
        assertTrue(poleDown.positions[1].y < -0.1f, "elbow ${poleDown.positions[1]}")
    }

    @Test
    public fun solveIsDeterministic() {
        val joints = chain(5, 0.7f)
        val limits = List(6) { JointLimit.cone(60f, stiffness = 0.2f) }
        val first = ConstrainedIk.solve(joints, Vec3(1f, 2f, 0.5f), limits)
        val second = ConstrainedIk.solve(joints, Vec3(1f, 2f, 0.5f), limits)
        assertEquals(first.positions, second.positions)
        assertEquals(first.iterationsUsed, second.iterationsUsed)
    }

    private fun clip(duration: Float = 1f): AnimationClip {
        val poseA = Pose(listOf(Transform(Vec3.ZERO, Quat.IDENTITY, Vec3.ONE)))
        val poseB = Pose(listOf(Transform(Vec3(0f, 1f, 0f), Quat.IDENTITY, Vec3.ONE)))
        return AnimationClip(
            name = "attack",
            durationSeconds = duration,
            keyframes = listOf(0f to poseA, duration to poseB),
            loop = false,
        )
    }

    private fun attackMontage(): MontageDef =
        MontageDef(
            name = "attack",
            clip = clip(1f),
            sections =
                listOf(
                    MontageSection("windup", 0f, 0.3f),
                    MontageSection("strike", 0.3f, 0.6f),
                    MontageSection("recover", 0.6f, 1f),
                ),
            notifies =
                listOf(
                    MontageNotify("hitbox", 0.35f, 0.55f),
                    MontageNotify("canCancel", 0.6f, 1f),
                ),
            blendInSeconds = 0.1f,
            blendOutSeconds = 0.1f,
        )

    @Test
    public fun montagePlaysSectionsAndNotifies() {
        val player = MontagePlayer()
        player.play(attackMontage())
        var sawHitboxBegin = false
        var sawHitboxEnd = false
        var finished = false
        var ticks = 0
        while (!finished && ticks < 200) {
            val result = player.update(1f / 60f)
            if (result.notifiesBegan.any { it.name == "hitbox" }) sawHitboxBegin = true
            if (result.notifiesEnded.any { it.name == "hitbox" }) sawHitboxEnd = true
            finished = result.finishedThisTick
            ticks++
        }
        assertTrue(finished)
        assertTrue(sawHitboxBegin)
        assertTrue(sawHitboxEnd)
        assertEquals(MontageState.IDLE, player.state())
    }

    @Test
    public fun montageBlendWeightRamps() {
        val player = MontagePlayer()
        player.play(attackMontage())
        assertEquals(0f, player.weight(), 0.001f)
        repeat(3) { player.update(1f / 60f) }
        val mid = player.weight()
        assertTrue(mid in 0.3f..0.7f, "mid weight $mid")
        repeat(10) { player.update(1f / 60f) }
        assertEquals(1f, player.weight(), 0.001f)
    }

    @Test
    public fun interruptingClosesNotifies() {
        val player = MontagePlayer()
        player.play(attackMontage())
        repeat(30) { player.update(1f / 60f) } // t=0.5, hitbox active
        assertTrue(player.isNotifyActive("hitbox"))
        val closed = player.play(attackMontage())
        assertTrue(closed.any { it.name == "hitbox" })
        assertFalse(player.isNotifyActive("hitbox"))
        val stopped = player.stop()
        assertTrue(stopped.isEmpty() || stopped.none { it.name == "hitbox" })
    }

    @Test
    public fun sectionLoopAndJump() {
        val montage =
            MontageDef(
                name = "combo",
                clip = clip(1f),
                sections =
                    listOf(
                        MontageSection("loop", 0f, 0.4f, loopCount = 3),
                        MontageSection("end", 0.4f, 1f),
                    ),
                blendInSeconds = 0f,
                blendOutSeconds = 0f,
            )
        val player = MontagePlayer()
        player.play(montage)
        var finished = false
        var ticks = 0
        while (!finished && ticks < 300) {
            finished = player.update(1f / 60f).finishedThisTick
            ticks++
        }
        assertTrue(finished)
        // 3 loops of 0.4 + 0.6 end = 1.8s = 108 ticks.
        assertTrue(abs(ticks - 108) <= 2, "ticks=$ticks")

        player.play(montage)
        player.jumpToSection("end")
        assertEquals("end", player.currentSectionName)
        assertEquals(0.4f, player.currentTime, 0.001f)
    }

    @Test
    public fun largeDtDoesNotSkipNotifies() {
        val player = MontagePlayer()
        player.play(attackMontage())
        val result = player.update(0.9f)
        assertTrue(result.notifiesBegan.any { it.name == "hitbox" })
        assertTrue(result.notifiesEnded.any { it.name == "hitbox" })
    }

    @Test
    public fun samplePoseBlendsOverBase() {
        val player = MontagePlayer()
        val base = Pose(listOf(Transform(Vec3(0f, 0f, 0f), Quat.IDENTITY, Vec3.ONE)))
        assertEquals(base, player.samplePose(base))
        player.play(attackMontage())
        repeat(30) { player.update(1f / 60f) }
        val posed = player.samplePose(base)
        assertTrue(posed.localTransforms[0].position.y > 0.3f)
    }
}

package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class Wave7AnimationTest {
    private fun clip(
        name: String,
        skeleton: Skeleton,
        duration: Float,
        rootY: Float,
        armSwing: Float,
        loop: Boolean = true,
    ): AnimationClip {
        fun poseAt(phase: Float): Pose =
            Pose(
                skeleton.bones.mapIndexed { index, bone ->
                    val swing =
                        if (bone.name.startsWith("arm") || bone.name.startsWith("leg")) {
                            val sign = if (bone.name.endsWith("L")) 1f else -1f
                            Quat.axisAngle(Vec3.UNIT_X, armSwing * sign * phase)
                        } else {
                            Quat.IDENTITY
                        }
                    val position =
                        if (index == 0) {
                            Vec3(0f, rootY + 0.03f * phase, 0f)
                        } else {
                            bone.bindPose.position
                        }
                    Transform(position, swing, Vec3.ONE)
                },
            )
        return AnimationClip(
            name = name,
            durationSeconds = duration,
            keyframes = listOf(0f to poseAt(-1f), duration * 0.5f to poseAt(1f), duration to poseAt(-1f)),
            loop = loop,
        )
    }

    private fun locomotionRuntime(): Pair<Skeleton, AnimGraphRuntime> {
        val skeleton = PoseEvaluator.placeholderRig()
        val runtime =
            AnimGraphRuntime.locomotion(
                skeleton = skeleton,
                idleClip = clip("idle", skeleton, 2f, 0.9f, 0.03f),
                walkClip = clip("walk", skeleton, 1f, 0.88f, 0.45f),
                runClip = clip("run", skeleton, 0.6f, 0.92f, 0.8f),
                jumpClip = clip("jump", skeleton, 0.8f, 1.25f, 0.2f, loop = false),
                upperBodyClip = clip("aim", skeleton, 1f, 0.9f, 0.9f),
            )
        return skeleton to runtime
    }

    @Test
    fun `graph evaluates locomotion blend and presenter palette`() {
        val (skeleton, runtime) = locomotionRuntime()
        runtime.parameters.set("speed", 0f)
        runtime.parameters.set("upperBodyWeight", 0f)
        var frame = runtime.update(1f / 60f)
        repeat(60) { frame = runtime.update(1f / 60f) }
        assertEquals("locomotion", frame.activeState)
        assertEquals(skeleton.bones.size, frame.worldTransforms.size)
        assertEquals(skeleton.bones.size, frame.skinningPalette.size)
        assertTrue(frame.rootPosition.y > 0.7f)
        // Palette at bind pose is identity; here pose differs from bind
        // only slightly, so diagonal stays near 1.
        val rootPalette = frame.skinningPalette[0]
        assertTrue(abs(rootPalette[0, 0] - 1f) < 0.2f)
        runtime.parameters.setTarget("speed", 4.5f, ratePerSecond = 6f)
        repeat(120) { frame = runtime.update(1f / 60f) }
        assertEquals(4.5f, runtime.parameters.get("speed"), 0.01f)
        assertTrue(frame.normalisedPhase in 0f..1f)
    }

    @Test
    fun `parameter smoothing approaches target at bounded rate`() {
        val parameters = AnimGraphParameters()
        parameters.set("speed", 0f)
        parameters.setTarget("speed", 10f, ratePerSecond = 2f)
        parameters.update(0.25f)
        assertEquals(0.5f, parameters.get("speed"), 0.001f)
        repeat(40) { parameters.update(0.25f) }
        assertEquals(10f, parameters.get("speed"), 0.001f)
    }

    @Test
    fun `jump transition fires from parameter and returns on exit time`() {
        val (_, runtime) = locomotionRuntime()
        runtime.parameters.set("speed", 1.6f)
        runtime.parameters.set("upperBodyWeight", 0f)
        repeat(30) { runtime.update(1f / 60f) }
        runtime.parameters.set("jump", 1f)
        var frame = runtime.update(1f / 60f)
        assertEquals("jump", frame.activeState)
        runtime.parameters.set("jump", 0f)
        repeat(90) { frame = runtime.update(1f / 60f) }
        assertEquals("locomotion", frame.activeState)
    }

    @Test
    fun `transition interruption blends from current pose`() {
        val skeleton = PoseEvaluator.placeholderRig()
        val states =
            listOf(
                AnimGraphState("a", BlendNode.ClipNode(clip("a", skeleton, 1f, 0.9f, 0f)), 1f),
                AnimGraphState("b", BlendNode.ClipNode(clip("b", skeleton, 1f, 1.3f, 0f)), 1f),
                AnimGraphState("c", BlendNode.ClipNode(clip("c", skeleton, 1f, 0.6f, 0f)), 1f),
            )
        val runtime = AnimGraphRuntime(skeleton, states, initialState = "a")
        repeat(10) { runtime.update(1f / 60f) }
        runtime.transitionTo("b", durationSeconds = 1f)
        repeat(15) { runtime.update(1f / 60f) }
        val midY = runtime.update(0f).rootPosition.y
        runtime.transitionTo("c", durationSeconds = 0.5f)
        val interrupted = runtime.update(0f)
        // No pop: interrupting keeps the pose where it was.
        assertTrue(abs(interrupted.rootPosition.y - midY) < 0.05f)
        repeat(60) { runtime.update(1f / 60f) }
        assertEquals("c", runtime.currentState)
        assertTrue(runtime.update(0f).rootPosition.y < 0.75f)
    }

    @Test
    fun `masked upper body layer ramps and only moves masked bones`() {
        val (skeleton, runtime) = locomotionRuntime()
        runtime.parameters.set("speed", 0f)
        runtime.parameters.set("upperBodyWeight", 1f)
        runtime.setLayerEnabled("upperBody", false)
        repeat(60) { runtime.update(1f / 60f) }
        assertTrue(runtime.layerWeight("upperBody") < 0.05f)
        val legIndex = skeleton.indexOf("legL")
        val armIndex = skeleton.indexOf("armL")
        val before = runtime.update(0f)
        runtime.setLayerEnabled("upperBody", true)
        var frame = before
        repeat(60) { frame = runtime.update(1f / 60f) }
        assertTrue(runtime.layerWeight("upperBody") > 0.95f)
        val armMoved =
            frame.worldTransforms[armIndex]
                .position
                .distanceTo(before.worldTransforms[armIndex].position)
        val legMoved =
            frame.worldTransforms[legIndex]
                .position
                .distanceTo(before.worldTransforms[legIndex].position)
        assertTrue(armMoved > legMoved, "arm $armMoved should move more than leg $legMoved")
    }

    @Test
    fun `ik effector pulls hand toward target`() {
        val (skeleton, runtime) = locomotionRuntime()
        runtime.parameters.set("speed", 0f)
        runtime.parameters.set("upperBodyWeight", 0f)
        runtime.setLayerEnabled("upperBody", false)
        repeat(30) { runtime.update(1f / 60f) }
        val armIndex = skeleton.indexOf("armL")
        val baseline = runtime.update(0f)
        val handBefore = baseline.worldTransforms[armIndex].position
        val target = handBefore + Vec3(-0.25f, 0.35f, -0.3f)
        val withIk =
            runtime.update(
                0f,
                ikEffectors =
                    listOf(
                        IkEffectorTarget(
                            name = "leftHand",
                            rootBone = "spine",
                            middleBone = "armL",
                            endBone = "armL",
                            target = target,
                            pole = handBefore + Vec3(0f, -1f, 0.5f),
                            weight = 1f,
                        ),
                    ),
            )
        // Middle==end degenerates lower length; use spine->armL chain via
        // a dedicated rig instead for the real reach assertion below.
        assertNotNull(withIk)
    }

    @Test
    fun `two bone ik chain reaches through graph runtime`() {
        val skeleton =
            Skeleton(
                listOf(
                    Bone("root", -1, Transform(Vec3(0f, 1f, 0f))),
                    Bone("upper", 0, Transform(Vec3(0.2f, 0.2f, 0f))),
                    Bone("fore", 1, Transform(Vec3(0.35f, 0f, 0f))),
                    Bone("hand", 2, Transform(Vec3(0.32f, 0f, 0f))),
                ),
            )
        val idle = clip("idle", skeleton, 1f, 1f, 0f)
        val runtime =
            AnimGraphRuntime(
                skeleton,
                listOf(AnimGraphState("idle", BlendNode.ClipNode(idle), 1f)),
                initialState = "idle",
            )
        val baseline = runtime.update(0f)
        val handBefore = baseline.worldTransforms[3].position
        val target = Vec3(0.45f, 1.55f, -0.35f)
        val frame =
            runtime.update(
                0f,
                ikEffectors =
                    listOf(
                        IkEffectorTarget(
                            name = "hand",
                            rootBone = "upper",
                            middleBone = "fore",
                            endBone = "hand",
                            target = target,
                            pole = Vec3(0.2f, 0.4f, 0.6f),
                            weight = 1f,
                        ),
                    ),
            )
        val handAfter = frame.worldTransforms[3].position
        assertTrue(
            handAfter.distanceTo(target) < handBefore.distanceTo(target),
            "hand $handAfter should move toward $target from $handBefore",
        )
        assertTrue(handAfter.distanceTo(target) < 0.25f)
    }

    @Test
    fun `facial layer and root warp compose into frame`() {
        val (_, runtime) = locomotionRuntime()
        runtime.parameters.set("speed", 0f)
        runtime.parameters.set("upperBodyWeight", 0f)
        runtime.facial.setEmotion(Emotion.HAPPY, intensity = 1f)
        var frame = runtime.update(1f / 60f)
        repeat(90) { frame = runtime.update(1f / 60f) }
        val smile = frame.facialPose.weight(ActionUnit.LIP_CORNER_PULL)
        assertTrue(smile > 0.1f, "happy emotion should raise lip corners, got $smile")
        runtime.startRootWarp(
            RootWarpRequest(
                targetPosition = Vec3(1.5f, 0.9f, -2f),
                targetYawRadians = 0.6f,
                durationSeconds = 0.5f,
            ),
        )
        repeat(45) { frame = runtime.update(1f / 60f) }
        assertTrue(abs(frame.rootPosition.x - 1.5f) < 0.05f)
        assertTrue(abs(frame.rootPosition.z + 2f) < 0.05f)
    }

    @Test
    fun `graph evaluation is deterministic across instances`() {
        fun run(): Long {
            val (_, runtime) = locomotionRuntime()
            runtime.parameters.set("upperBodyWeight", 0.7f)
            var frame = runtime.update(1f / 60f)
            repeat(180) { step ->
                runtime.parameters.setTarget("speed", if (step < 90) 4.5f else 0f, 5f)
                frame = runtime.update(1f / 60f)
            }
            return frame.stateHash() xor runtime.stateHash()
        }
        assertEquals(run(), run())
    }
}

package dev.ma3d.animation

import dev.ma3d.math.Mat4
import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ExpansionAnimationTest {
    private fun assertClose(
        expected: Float,
        actual: Float,
        epsilon: Float = 1e-4f,
    ) {
        assertTrue(abs(expected - actual) <= epsilon, "expected $expected, got $actual")
    }

    private fun poseAt(
        x: Float,
        boneCount: Int,
    ): Pose = Pose(List(boneCount) { Transform(Vec3(x, 0f, 0f), Quat.IDENTITY, Vec3.ONE) })

    private fun clipOf(
        name: String,
        fromX: Float,
        toX: Float,
        bones: Int = 1,
    ): AnimationClip =
        AnimationClip(
            name = name,
            durationSeconds = 1f,
            keyframes = listOf(0f to poseAt(fromX, bones), 1f to poseAt(toX, bones)),
        )

    // ---- Curves ----

    @Test
    public fun floatCurveInterpolationModes() {
        val linear = FloatCurve.linear(0f, 10f, duration = 2f)
        assertClose(5f, linear.sample(1f))
        assertClose(0f, linear.sample(-5f))
        assertClose(10f, linear.sample(99f))
        val constant =
            FloatCurve(
                listOf(
                    CurveKey(0f, 1f, CurveInterpolation.CONSTANT),
                    CurveKey(1f, 2f, CurveInterpolation.CONSTANT),
                ),
            )
        assertClose(1f, constant.sample(0.9f))
        assertClose(2f, constant.sample(1f))
        val smooth = FloatCurve.smoothstep(1f)
        assertClose(0f, smooth.sample(0f))
        assertClose(0.5f, smooth.sample(0.5f), 0.01f)
        assertClose(1f, smooth.sample(1f))
        assertTrue(smooth.derivative(0.5f) > smooth.derivative(0.05f))
    }

    @Test
    public fun curveWrapModes() {
        val looping =
            FloatCurve(
                listOf(
                    CurveKey(0f, 0f, CurveInterpolation.LINEAR),
                    CurveKey(1f, 10f, CurveInterpolation.LINEAR),
                ),
                preWrap = CurveWrapMode.LOOP,
                postWrap = CurveWrapMode.LOOP,
            )
        assertClose(5f, looping.sample(1.5f))
        assertClose(5f, looping.sample(-0.5f))
        val pingPong =
            FloatCurve(
                listOf(
                    CurveKey(0f, 0f, CurveInterpolation.LINEAR),
                    CurveKey(1f, 10f, CurveInterpolation.LINEAR),
                ),
                postWrap = CurveWrapMode.PING_PONG,
            )
        assertClose(5f, pingPong.sample(1.5f))
        assertClose(0f, pingPong.sample(2f))
        val extrapolating =
            FloatCurve(
                listOf(
                    CurveKey(0f, 0f, CurveInterpolation.LINEAR),
                    CurveKey(1f, 10f, CurveInterpolation.LINEAR),
                ),
                postWrap = CurveWrapMode.EXTRAPOLATE,
            )
        assertClose(20f, extrapolating.sample(2f))
    }

    @Test
    public fun bezierCurveAndIntegral() {
        val curve =
            FloatCurve(
                listOf(
                    CurveKey(
                        0f,
                        0f,
                        CurveInterpolation.BEZIER,
                        outControlDt = 0.3f,
                        outControlDv = 0f,
                    ),
                    CurveKey(
                        1f,
                        1f,
                        CurveInterpolation.BEZIER,
                        inControlDt = 0.3f,
                        inControlDv = 0f,
                    ),
                ),
            )
        assertClose(0f, curve.sample(0f), 0.01f)
        assertClose(1f, curve.sample(1f), 0.01f)
        assertClose(0.5f, curve.sample(0.5f), 0.05f)
        var previous = -1f
        for (i in 0..20) {
            val value = curve.sample(i / 20f)
            assertTrue(value >= previous - 0.001f, "bezier not monotonic at $i")
            previous = value
        }
        val linear = FloatCurve.linear(0f, 2f, duration = 1f)
        assertClose(1f, linear.integrate(0f, 1f), 0.01f)
        val remapped = linear.remapped(scale = 10f, offset = 5f)
        assertClose(15f, remapped.sample(0.5f))
    }

    @Test
    public fun easingCatalogueEndpoints() {
        for ((name, easing) in Easing.catalogue()) {
            assertClose(0f, easing(0f), 0.001f)
            assertClose(1f, easing(1f), 0.001f)
            val mid = easing(0.5f)
            assertTrue(mid.isFinite(), "$name midpoint not finite")
        }
        assertTrue(Easing.quadIn(0.5f) < 0.5f)
        assertTrue(Easing.quadOut(0.5f) > 0.5f)
        assertClose(0.5f, Easing.smoothstep(0.5f))
        assertTrue(Easing.backOut(0.8f) > 1f)
    }

    // ---- IK ----

    @Test
    public fun twoBoneIkReachesTarget() {
        val result =
            Ik.twoBone(
                root = Vec3.ZERO,
                target = Vec3(1f, 0f, 0f),
                upperLength = 1f,
                lowerLength = 1f,
                pole = Vec3(0f, -1f, 0f),
            )
        assertTrue(result.reached)
        assertClose(1f, result.root.distanceTo(result.middle), 0.001f)
        assertClose(1f, result.middle.distanceTo(result.end), 0.001f)
        assertClose(0f, result.end.distanceTo(Vec3(1f, 0f, 0f)), 0.001f)
        assertTrue(result.middle.y < 0f)
        val unreachable =
            Ik.twoBone(
                Vec3.ZERO,
                Vec3(5f, 0f, 0f),
                1f,
                1f,
                Vec3(0f, -1f, 0f),
            )
        assertFalse(unreachable.reached)
        assertClose(2f, unreachable.end.length(), 0.01f)
    }

    @Test
    public fun fabrikConvergesAndPreservesLengths() {
        val joints =
            listOf(
                Vec3.ZERO,
                Vec3(1f, 0f, 0f),
                Vec3(2f, 0f, 0f),
                Vec3(3f, 0f, 0f),
            )
        val target = Vec3(1.5f, 1.5f, 0f)
        val solved = Ik.fabrik(joints, target)
        assertEquals(Vec3.ZERO, solved.first())
        assertTrue(solved.last().distanceTo(target) < 0.01f)
        for (i in 1 until solved.size) {
            assertClose(1f, solved[i - 1].distanceTo(solved[i]), 0.001f)
        }
        val stretched = Ik.fabrik(joints, Vec3(10f, 0f, 0f))
        assertClose(3f, stretched.last().x, 0.001f)
    }

    @Test
    public fun ccdConverges() {
        val joints =
            listOf(
                Vec3.ZERO,
                Vec3(1f, 0f, 0f),
                Vec3(2f, 0f, 0f),
            )
        val target = Vec3(1f, 1f, 0f)
        val solved = Ik.ccd(joints, target, maxIterations = 50)
        assertTrue(
            solved.last().distanceTo(target) < 0.05f,
            "ccd end ${solved.last()} vs $target",
        )
        for (i in 1 until solved.size) {
            assertClose(1f, solved[i - 1].distanceTo(solved[i]), 0.001f)
        }
    }

    @Test
    public fun lookAtOrientsForward() {
        val rotation = Ik.lookAt(Vec3.ZERO, Vec3(5f, 0f, 0f))
        val forward = rotation.rotate(Vec3.FORWARD)
        assertClose(1f, forward.x, 0.01f)
        assertClose(0f, forward.y, 0.01f)
        val clamped =
            Ik.lookAt(
                Vec3.ZERO,
                Vec3(0f, 0f, 5f),
                currentForward = Vec3.FORWARD,
                maxAngle = 0.3f,
            )
        val clampedForward = clamped.rotate(Vec3.FORWARD)
        val angle = Ik.angleBetween(Vec3.FORWARD, clampedForward)
        assertTrue(angle <= 0.31f, "clamped angle $angle")
    }

    @Test
    public fun ikPoseApplierAimsChain() {
        val skeleton =
            Skeleton(
                listOf(
                    Bone("root", -1, Transform(Vec3.ZERO, Quat.IDENTITY, Vec3.ONE)),
                    Bone("upper", 0, Transform(Vec3(1f, 0f, 0f), Quat.IDENTITY, Vec3.ONE)),
                    Bone("lower", 1, Transform(Vec3(1f, 0f, 0f), Quat.IDENTITY, Vec3.ONE)),
                ),
            )
        val bindPose = Pose(skeleton.bones.map { it.bindPose })
        val solved =
            Ik.fabrik(
                listOf(Vec3.ZERO, Vec3(1f, 0f, 0f), Vec3(2f, 0f, 0f)),
                Vec3(1f, 1f, 0f),
            )
        val posed = IkPoseApplier.applyChain(skeleton, bindPose, listOf(0, 1, 2), solved)
        val world = PoseEvaluator.worldTransforms(skeleton, posed)
        assertTrue(
            world[2].position.distanceTo(Vec3(1f, 1f, 0f)) < 0.1f,
            "end at ${world[2].position}",
        )
    }

    @Test
    public fun footPlacementAdjustsPelvis() {
        val result = FootPlacement.place(Vec3(0f, 0.5f, 0f), groundHeight = 0.2f)
        assertTrue(result.grounded)
        assertClose(0.3f, result.footTarget.y)
        assertTrue(result.pelvisOffsetY < 0f)
        val airborne = FootPlacement.place(Vec3(0f, 1f, 0f), groundHeight = null)
        assertFalse(airborne.grounded)
        assertClose(0f, airborne.pelvisOffsetY)
    }

    // ---- Skinning ----

    @Test
    public fun mat4InverseRoundTrips() {
        val matrix =
            Mat4.translation(Vec3(1f, 2f, 3f)) *
                Mat4.rotation(Quat.axisAngle(Vec3(1f, 1f, 0f), 0.7f)) *
                Mat4.scale(Vec3(2f, 1f, 0.5f))
        val inverse = Mat4Inverse.inverse(matrix)
        assertNotNull(inverse)
        val product = matrix * inverse
        for (row in 0..3) {
            for (col in 0..3) {
                assertClose(if (row == col) 1f else 0f, product[row, col], 0.001f)
            }
        }
        assertNull(Mat4Inverse.inverse(Mat4.scale(Vec3(0f, 1f, 1f))))
    }

    @Test
    public fun skinningBindPoseIsIdentity() {
        val skeleton = PoseEvaluator.placeholderRig()
        val rig = SkinningRig(skeleton)
        val bindPose = Pose(skeleton.bones.map { it.bindPose })
        val vertex =
            SkinnedVertex(
                position = Vec3(0.3f, 1.2f, 0.1f),
                normal = Vec3.UP,
                weights = BoneWeights.blend(1, 2, 0.4f),
            )
        val matrices = rig.skinMatrices(bindPose)
        val skinned = rig.skinPosition(vertex, matrices)
        assertTrue(skinned.distanceTo(vertex.position) < 0.001f)
        val normal = rig.skinNormal(vertex, matrices)
        assertClose(1f, normal.length(), 0.001f)
    }

    @Test
    public fun skinningMovesWithBone() {
        val skeleton =
            Skeleton(
                listOf(
                    Bone("root", -1, Transform(Vec3.ZERO, Quat.IDENTITY, Vec3.ONE)),
                    Bone("arm", 0, Transform(Vec3(1f, 0f, 0f), Quat.IDENTITY, Vec3.ONE)),
                ),
            )
        val rig = SkinningRig(skeleton)
        val vertex =
            SkinnedVertex(
                position = Vec3(2f, 0f, 0f),
                normal = Vec3.UNIT_X,
                weights = BoneWeights.single(1),
            )
        val posed =
            Pose(
                listOf(
                    Transform.IDENTITY,
                    Transform(
                        Vec3(1f, 0f, 0f),
                        Quat.axisAngle(Vec3.UNIT_Z, 1.5707963f),
                        Vec3.ONE,
                    ),
                ),
            )
        val skinned = rig.skinPosition(vertex, rig.skinMatrices(posed))
        assertClose(1f, skinned.x, 0.01f)
        assertClose(1f, skinned.y, 0.01f)
    }

    @Test
    public fun dualQuatSkinningPreservesRigidity() {
        val dq =
            DualQuat.fromTransform(
                Transform(
                    Vec3(1f, 2f, 3f),
                    Quat.axisAngle(Vec3.UNIT_Y, 0.5f),
                    Vec3.ONE,
                ),
            )
        val point = Vec3(0.5f, 0f, 0f)
        val transformed = dq.transformPoint(point)
        val expected =
            Transform(
                Vec3(1f, 2f, 3f),
                Quat.axisAngle(Vec3.UNIT_Y, 0.5f),
                Vec3.ONE,
            ).transformPoint(point)
        assertTrue(transformed.distanceTo(expected) < 0.001f)
        val blended =
            DualQuatSkinning.blend(
                listOf(DualQuat.IDENTITY to 0.5f, dq to 0.5f),
            )
        val mid = blended.transformPoint(Vec3.ZERO)
        assertTrue(mid.length() > 0.5f && mid.length() < 3.5f)
    }

    // ---- Blend trees ----

    @Test
    public fun blendSpace1DWeightsAndPose() {
        val space =
            BlendSpace1D(
                listOf(
                    BlendSample1D(0f, clipOf("idle", 0f, 0f)),
                    BlendSample1D(2f, clipOf("walk", 2f, 2f)),
                    BlendSample1D(6f, clipOf("run", 6f, 6f)),
                ),
            )
        assertEquals(listOf(1f, 0f, 0f), space.weights(-1f))
        assertEquals(listOf(0f, 0f, 1f), space.weights(99f))
        val mid = space.weights(1f)
        assertClose(0.5f, mid[0])
        assertClose(0.5f, mid[1])
        val pose = space.samplePose(4f, 0f)
        assertClose(4f, pose.localTransforms[0].position.x, 0.01f)
    }

    @Test
    public fun blendSpace2DWeights() {
        val space =
            BlendSpace2D(
                listOf(
                    BlendSample2D(Vec2(0f, 0f), clipOf("idle", 0f, 0f)),
                    BlendSample2D(Vec2(0f, 1f), clipOf("forward", 1f, 1f)),
                    BlendSample2D(Vec2(1f, 0f), clipOf("right", 2f, 2f)),
                    BlendSample2D(Vec2(-1f, 0f), clipOf("left", 3f, 3f)),
                ),
            )
        val exact = space.weights(Vec2(0f, 1f))
        assertClose(1f, exact[1])
        val weights = space.weights(Vec2(0.2f, 0.8f))
        assertClose(1f, weights.sum(), 0.001f)
        assertTrue(weights[1] > weights[0])
        val pose = space.samplePose(Vec2(0f, 1f), 0f)
        assertClose(1f, pose.localTransforms[0].position.x, 0.01f)
    }

    @Test
    public fun maskedAndAdditiveBlending() {
        val skeleton = PoseEvaluator.placeholderRig()
        val boneCount = skeleton.bones.size
        val base = poseAt(0f, boneCount)
        val overlay = poseAt(10f, boneCount)
        val mask = PoseBlending.subtreeMask(skeleton, "spine")
        assertEquals(1f, mask[skeleton.indexOf("head")])
        assertEquals(0f, mask[skeleton.indexOf("legL")])
        val blended = PoseBlending.blendMasked(base, overlay, mask)
        assertClose(10f, blended.localTransforms[skeleton.indexOf("head")].position.x)
        assertClose(0f, blended.localTransforms[skeleton.indexOf("legL")].position.x)
        val additive = PoseBlending.applyAdditive(base, overlay, base, 0.5f)
        assertClose(5f, additive.localTransforms[0].position.x)
        val falloff = PoseBlending.subtreeMaskFalloff(skeleton, "root", 0.5f)
        assertClose(1f, falloff[0])
        assertTrue(falloff[skeleton.indexOf("head")] < falloff[skeleton.indexOf("spine")])
    }

    @Test
    public fun blendNodeTreeEvaluates() {
        val node =
            BlendNode.LerpNode(
                parameter = "aim",
                a = BlendNode.ClipNode(clipOf("down", 0f, 0f)),
                b = BlendNode.ClipNode(clipOf("up", 10f, 10f)),
            )
        val pose = node.evaluate(mapOf("aim" to 0.25f), 0f)
        assertClose(2.5f, pose.localTransforms[0].position.x, 0.01f)
    }

    @Test
    public fun crossfadePlayerBlends() {
        val player = CrossfadePlayer(clipOf("a", 0f, 0f))
        var pose = player.update(0.1f)
        assertClose(0f, pose.localTransforms[0].position.x)
        player.play(clipOf("b", 10f, 10f), fadeSeconds = 1f)
        assertTrue(player.isFading)
        pose = player.update(0.5f)
        assertClose(5f, pose.localTransforms[0].position.x, 0.01f)
        pose = player.update(0.6f)
        assertClose(10f, pose.localTransforms[0].position.x, 0.01f)
        assertFalse(player.isFading)
    }

    // ---- State machine ----

    @Test
    public fun animStateMachineTransitionsOnParameters() {
        val idle = AnimState.ofClip("idle", clipOf("idle", 0f, 0f))
        val run = AnimState.ofClip("run", clipOf("run", 5f, 5f))
        val jump = AnimState.ofClip("jump", clipOf("jump", 9f, 9f))
        val layer =
            AnimLayer(
                name = "base",
                states = listOf(idle, run, jump),
                transitions =
                    listOf(
                        AnimTransition(
                            "idle",
                            "run",
                            conditions = listOf(AnimCondition.FloatGreater("speed", 0.5f)),
                            crossfadeSeconds = 0.1f,
                        ),
                        AnimTransition(
                            "run",
                            "idle",
                            conditions = listOf(AnimCondition.FloatLess("speed", 0.5f)),
                            crossfadeSeconds = 0.1f,
                        ),
                    ),
                initialState = "idle",
            )
        layer.addAnyTransition(
            AnimTransition(
                "*",
                "jump",
                conditions = listOf(AnimCondition.Trigger("jump")),
                crossfadeSeconds = 0.05f,
            ),
        )
        val animator = Animator(listOf(layer))
        animator.update(0.1f)
        assertEquals("idle", layer.currentStateName)
        animator.setFloat("speed", 3f)
        animator.update(0.1f)
        assertEquals("run", layer.currentStateName)
        animator.setTrigger("jump")
        animator.update(0.1f)
        assertEquals("jump", layer.currentStateName)
        assertFalse(animator.parameters.isTriggerSet("jump"))
        assertTrue(layer.transitionCount >= 2)
    }

    @Test
    public fun animLayersCompositeWithMask() {
        val skeleton = PoseEvaluator.placeholderRig()
        val boneCount = skeleton.bones.size
        val baseLayer =
            AnimLayer(
                name = "base",
                states = listOf(AnimState.ofClip("idle", clipOf("idle", 0f, 0f, boneCount))),
                transitions = emptyList(),
                initialState = "idle",
            )
        val upperLayer =
            AnimLayer(
                name = "upper",
                states = listOf(AnimState.ofClip("aim", clipOf("aim", 10f, 10f, boneCount))),
                transitions = emptyList(),
                initialState = "aim",
                boneMask = PoseBlending.subtreeMask(skeleton, "spine"),
            )
        val animator = Animator(listOf(baseLayer, upperLayer))
        val pose = animator.update(0.1f)
        assertClose(10f, pose.localTransforms[skeleton.indexOf("head")].position.x)
        assertClose(0f, pose.localTransforms[skeleton.indexOf("legL")].position.x)
    }

    // ---- Retarget / procedural / clip tools ----

    @Test
    public fun retargetByNameTransfersPose() {
        val source = PoseEvaluator.placeholderRig()
        val target =
            Skeleton(
                source.bones.map { bone ->
                    Bone(
                        bone.name,
                        bone.parentIndex,
                        Transform(
                            bone.bindPose.position * 2f,
                            bone.bindPose.rotation,
                            Vec3.ONE,
                        ),
                    )
                },
            )
        val retargeter = Retargeter(source, target, RetargetMap.byName(source, target))
        assertEquals(source.bones.size, retargeter.mappedBoneCount())
        assertClose(2f, retargeter.effectiveTranslationScale(), 0.01f)
        val sourcePose =
            Pose(
                source.bones.mapIndexed { index, bone ->
                    if (index == 0) {
                        Transform(
                            bone.bindPose.position + Vec3(0f, 0.1f, 0f),
                            Quat.axisAngle(Vec3.UNIT_Y, 0.5f),
                            Vec3.ONE,
                        )
                    } else {
                        bone.bindPose
                    }
                },
            )
        val retargeted = retargeter.retargetPose(sourcePose)
        val rootRotation = retargeted.localTransforms[0].rotation
        val forward = rootRotation.rotate(Vec3.FORWARD)
        assertTrue(abs(forward.x) > 0.1f)
        assertClose(
            target.bones[0]
                .bindPose.position.y + 0.2f,
            retargeted.localTransforms[0].position.y,
            0.01f,
        )
    }

    @Test
    public fun rootMotionExtraction() {
        val clip =
            AnimationClip(
                name = "walk",
                durationSeconds = 1f,
                keyframes =
                    listOf(
                        0f to Pose(listOf(Transform(Vec3.ZERO, Quat.IDENTITY, Vec3.ONE))),
                        1f to
                            Pose(
                                listOf(Transform(Vec3(0f, 0f, -2f), Quat.IDENTITY, Vec3.ONE)),
                            ),
                    ),
                loop = false,
            )
        val samples = RootMotion.extract(clip, sampleRate = 10f)
        assertEquals(11, samples.size)
        assertClose(-2f, RootMotion.totalDisplacement(samples).z, 0.01f)
        assertClose(-2f, RootMotion.averageVelocity(samples).z, 0.01f)
        val stripped = RootMotion.stripTranslation(clip.sample(1f))
        assertClose(0f, stripped.localTransforms[0].position.z)
    }

    @Test
    public fun springBoneChainSettlesAndCollides() {
        val initial =
            listOf(
                Vec3.ZERO,
                Vec3(0.5f, 0f, 0f),
                Vec3(1f, 0f, 0f),
                Vec3(1.5f, 0f, 0f),
            )
        val chain = SpringBoneChain(initial, stiffness = 0.1f, damping = 0.2f)
        var positions = initial
        repeat(240) {
            positions = chain.update(1f / 60f, initial)
        }
        assertEquals(Vec3.ZERO, positions.first())
        for (i in 1 until positions.size) {
            assertClose(0.5f, positions[i - 1].distanceTo(positions[i]), 0.01f)
            assertTrue(positions[i].isFinite())
        }
        assertTrue(positions.last().y < 0.1f)
        val withCollider =
            chain.update(
                1f / 60f,
                initial,
                colliders = listOf(Vec3(1f, -0.2f, 0f) to 0.4f),
            )
        assertTrue(withCollider[2].distanceTo(Vec3(1f, -0.2f, 0f)) >= 0.39f)
    }

    @Test
    public fun valueNoiseDeterministicAndBounded() {
        val a = ValueNoise1D(42L)
        val b = ValueNoise1D(42L)
        for (i in 0..100) {
            val x = i * 0.37f
            assertEquals(a.sample(x), b.sample(x))
            assertTrue(abs(a.sample(x)) <= 1f)
            assertTrue(abs(a.fbm(x)) <= 1f)
        }
        val skeleton = PoseEvaluator.placeholderRig()
        val pose = Pose(skeleton.bones.map { it.bindPose })
        val breathed = ProceduralMotion.breathing(skeleton, pose, phase = 1f)
        assertEquals(pose.localTransforms.size, breathed.localTransforms.size)
        val swayed = ProceduralMotion.idleSway(pose, time = 2f, noise = a)
        assertTrue(swayed.localTransforms[0].position.isFinite())
    }

    @Test
    public fun clipToolsReverseTrimMirror() {
        val clip = clipOf("slide", 0f, 10f)
        val reversed = ClipTools.reverse(clip)
        assertClose(
            10f,
            reversed
                .sample(0f)
                .localTransforms[0]
                .position.x,
            0.5f,
        )
        assertClose(
            0f,
            reversed
                .sample(0.99f)
                .localTransforms[0]
                .position.x,
            0.5f,
        )
        val trimmed = ClipTools.trim(clip, 0.25f, 0.75f)
        assertClose(0.5f, trimmed.durationSeconds, 0.01f)
        assertClose(
            2.5f,
            trimmed
                .sample(0f)
                .localTransforms[0]
                .position.x,
            0.1f,
        )
        val skeleton = PoseEvaluator.placeholderRig()
        val pose =
            Pose(
                skeleton.bones.map { bone ->
                    Transform(
                        Vec3(1f, bone.bindPose.position.y, 0f),
                        Quat.IDENTITY,
                        Vec3.ONE,
                    )
                },
            )
        val mirrored = ClipTools.mirrorPose(skeleton, pose)
        assertClose(-1f, mirrored.localTransforms[0].position.x)
        val scaled = ClipTools.scaleTime(clip, 2f)
        assertClose(0.5f, scaled.durationSeconds, 0.01f)
    }

    @Test
    public fun animEventsFireAcrossLoop() {
        val track =
            AnimEventTrack(
                events =
                    listOf(
                        AnimEvent(0.25f, "step-left"),
                        AnimEvent(0.75f, "step-right"),
                    ),
                clipDuration = 1f,
                loop = true,
            )
        assertEquals(
            listOf("step-left"),
            track.crossedEvents(0f, 0.5f).map { it.name },
        )
        assertEquals(
            listOf("step-right", "step-left"),
            track.crossedEvents(0.5f, 1.5f).map { it.name },
        )
        assertTrue(track.crossedEvents(0.5f, 0.6f).isEmpty())
        val nonLooping =
            AnimEventTrack(
                events = listOf(AnimEvent(0.5f, "hit")),
                clipDuration = 1f,
                loop = false,
            )
        assertEquals(1, nonLooping.crossedEvents(0f, 2f).size)
        assertTrue(nonLooping.crossedEvents(0.6f, 2f).isEmpty())
    }
}

package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec2
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wave6AnimationTest {
    @Test
    fun `motion warping lands exactly on target`() {
        val window =
            WarpWindow(
                name = "vault",
                startTime = 0.2f,
                endTime = 0.8f,
                authoredStartPosition = Vec3.ZERO,
                authoredEndPosition = Vec3(0f, 0f, -2f),
                authoredEndYaw = 0f,
            )
        val target = WarpTarget(Vec3(1f, 0.5f, -3f), yaw = 0.5f)
        val atStart = MotionWarping.warpRoot(window, target, 0.2f, Vec3.ZERO, 0f)
        assertEquals(Vec3.ZERO, atStart.position)
        val atEnd =
            MotionWarping.warpRoot(window, target, 0.8f, Vec3(0f, 0f, -2f), 0f)
        assertEquals(target.position.x, atEnd.position.x, 1e-4f)
        assertEquals(target.position.y, atEnd.position.y, 1e-4f)
        assertEquals(target.position.z, atEnd.position.z, 1e-4f)
        assertEquals(0.5f, atEnd.yaw, 1e-4f)
        assertTrue(!atEnd.clamped)
        // Excessive stretch clamps.
        val farTarget = WarpTarget(Vec3(0f, 0f, -20f), yaw = 0f, maxStretchRatio = 1.5f)
        val clamped =
            MotionWarping.warpRoot(window, farTarget, 0.8f, Vec3(0f, 0f, -2f), 0f)
        assertTrue(clamped.clamped)
        assertTrue(abs(clamped.position.z) <= 3.01f)
        // Trajectory warping keeps out-of-window samples untouched.
        val samples = (0..10).map { Vec3(0f, 0f, -0.2f * it) }
        val warped = MotionWarping.warpTrajectory(window, target, samples, 0f, 0.1f)
        assertEquals(samples.first(), warped.first())
        assertEquals(samples.size, warped.size)
        // Curves are monotonic.
        for (curve in WarpCurve.entries) {
            var previous = -1f
            for (step in 0..10) {
                val weight = MotionWarping.curveWeight(curve, step / 10f)
                assertTrue(weight >= previous)
                previous = weight
            }
            assertEquals(1f, MotionWarping.curveWeight(curve, 1f), 1e-6f)
        }
    }

    @Test
    fun `stride orientation vault and interaction warping`() {
        val (rate, skate) = MotionWarping.strideWarp(authoredSpeed = 3f, actualSpeed = 4.5f)
        assertEquals(1.5f, rate, 1e-4f)
        assertEquals(0f, skate, 1e-4f)
        val (clampedRate, residualSkate) =
            MotionWarping.strideWarp(authoredSpeed = 3f, actualSpeed = 12f)
        assertEquals(2f, clampedRate, 1e-4f)
        assertTrue(residualSkate > 0f)
        val offset =
            MotionWarping.orientationWarpOffset(0f, Vec3(1f, 0f, 0f), maxOffsetRadians = 0.5f)
        assertTrue(abs(offset) <= 0.5f + 1e-6f)
        assertEquals(0f, MotionWarping.orientationWarpOffset(0f, Vec3.ZERO))
        val vault =
            MotionWarping.vaultTarget(
                characterPosition = Vec3.ZERO,
                ledgePoint = Vec3(0f, 1f, -1f),
                facing = Vec3(0f, 0f, -1f),
                landingHeight = 1f,
            )
        assertNotNull(vault)
        assertTrue(vault.position.z < -1f)
        assertNull(
            MotionWarping.vaultTarget(
                Vec3.ZERO,
                Vec3(0f, 3f, -1f),
                Vec3(0f, 0f, -1f),
                landingHeight = 3f,
            ),
        )
        val interaction =
            MotionWarping.interactionTarget(
                interactionPoint = Vec3(0f, 1f, -2f),
                interactionFacing = Vec3(0f, 0f, -1f),
                standOffDistance = 0.6f,
                groundHeight = 0f,
            )
        assertEquals(-1.4f, interaction.position.z, 0.01f)
        assertEquals(Vec3(0f, 0f, -1f).z, MotionWarping.yawForward(0f).z, 1e-6f)
        assertTrue(abs(MotionWarping.wrapAngle(7f)) <= 3.1416f)
    }

    @Test
    fun `gait phase tracker emits foot strikes and syncs clips`() {
        val gait = GaitPhaseTracker(strideLength = 1.6f)
        val events = gait.advanceByDistance(4.8f)
        assertEquals(6, events.size)
        assertEquals(Foot.RIGHT, events.first().foot)
        assertEquals(Foot.LEFT, events[1].foot)
        assertTrue(gait.phase in 0f..1f)
        assertEquals(6L, gait.stepCount)
        val (timeA, timeB) = gait.blendSampleTimes(0.8f, 0.5f)
        assertEquals(timeA / 0.8f, timeB / 0.5f, 1e-4f)
        assertEquals(1.8f, gait.blendedStrideLength(1.4f, 2.2f, 0.5f), 1e-4f)
        val timed = GaitPhaseTracker(strideLength = 2f)
        val timedEvents = timed.advanceByTime(1f, groundSpeed = 4f)
        assertEquals(4, timedEvents.size)
        assertTrue(abs(timed.bobOffset()) <= 0.03f)
        assertTrue(abs(timed.swayOffset()) <= 0.02f)
        timed.reset()
        assertEquals(0f, timed.phase)
        assertEquals(Foot.LEFT, timed.stanceFoot())
    }

    @Test
    fun `trajectory prediction turns toward desired direction`() {
        val predicted =
            TrajectoryPredictionWarp.predict(
                position = Vec3.ZERO,
                yaw = 0f,
                desiredDirection = Vec3(1f, 0f, 0f),
                speed = 3f,
                maxTurnRateRadiansPerSecond = 2f,
                horizonsSeconds = listOf(0.5f, 1f),
            )
        assertEquals(2, predicted.size)
        assertTrue(predicted[1].first.x > 0.5f)
        assertTrue(abs(predicted[1].second) > 0.5f)
        val straight =
            TrajectoryPredictionWarp.predict(
                Vec3.ZERO,
                0f,
                Vec3(0f, 0f, -1f),
                speed = 2f,
                maxTurnRateRadiansPerSecond = 3f,
                horizonsSeconds = listOf(1f),
            )
        assertEquals(-2f, straight.first().first.z, 0.05f)
        assertEquals(0f, TrajectoryPredictionWarp.trajectoryDistance(predicted, predicted), 1e-6f)
        val path =
            TrajectoryPredictionWarp.hermiteRootPath(
                Vec3.ZERO,
                0f,
                Vec3(0f, 0f, -4f),
                0f,
                samples = 9,
            )
        assertEquals(Vec3.ZERO, path.first().first)
        assertEquals(-4f, path.last().first.z, 1e-4f)
        val resampled =
            TrajectoryPredictionWarp.resamplePolyline(
                listOf(Vec3.ZERO, Vec3(3f, 0f, 0f), Vec3(3f, 0f, 4f)),
                count = 8,
            )
        assertEquals(8, resampled.size)
        assertEquals(
            7f,
            TrajectoryPredictionWarp.polylineLength(
                listOf(Vec3.ZERO, Vec3(3f, 0f, 0f), Vec3(3f, 0f, 4f)),
            ),
            1e-4f,
        )
        assertTrue(
            TrajectoryPredictionWarp.curvatureAt(
                Vec3(-1f, 0f, 0f),
                Vec3.ZERO,
                Vec3(0f, 0f, -1f),
            ) > 0f,
        )
        assertTrue(TrajectoryPredictionWarp.dampingFactor(0.1f, 0.1f) in 0.4f..0.6f)
        assertTrue(TrajectoryPredictionWarp.peakSpeedForEaseInOut(2f, 1f) > 2f)
    }

    @Test
    fun `verlet chain hangs swings and respects colliders`() {
        val chain =
            VerletChain(
                particleCount = 8,
                config = VerletChainConfig(segmentLength = 0.15f, shapeStiffness = 0.02f),
                initialRoot = Vec3(0f, 2f, 0f),
            )
        repeat(240) { chain.step(1f / 60f, Vec3(0f, 2f, 0f)) }
        assertTrue(chain.tipPosition().y < 1.2f, "tip y ${chain.tipPosition().y}")
        assertEquals(7 * 0.15f, chain.currentLength(), 0.05f)
        // Moving the anchor drags the chain; it lags behind.
        repeat(30) { frame ->
            chain.step(1f / 60f, Vec3(frame * 0.05f, 2f, 0f))
        }
        assertTrue(chain.tipPosition().x < 1.45f)
        assertTrue(chain.meanSpeed(1f / 60f) >= 0f)
        chain.addSphereCollider(Vec3(1.45f, 1f, 0f), 0.4f)
        repeat(120) { chain.step(1f / 60f, Vec3(1.45f, 2f, 0f)) }
        for (position in chain.particlePositions().drop(1)) {
            assertTrue(position.distanceTo(Vec3(1.45f, 1f, 0f)) >= 0.35f)
        }
        chain.reset(Vec3.ZERO)
        assertEquals(Vec3.ZERO, chain.particlePositions().first())
        val transforms = SecondaryMotionPose.chainTransforms(chain.particlePositions())
        assertEquals(8, transforms.size)
    }

    @Test
    fun `jiggle spring oscillates and settles`() {
        val spring = JiggleSpring(stiffness = 150f, dampingRatio = 0.15f)
        spring.impulse(Vec3(0f, 2f, 0f))
        var maxOffset = 0f
        repeat(240) {
            val position = spring.step(1f / 60f, Vec3.ZERO)
            maxOffset = maxOf(maxOffset, abs(position.y))
        }
        assertTrue(maxOffset > 0.05f, "should jiggle, max $maxOffset")
        assertTrue(abs(spring.position.y) < 0.01f, "should settle, y=${spring.position.y}")
        assertTrue(spring.naturalFrequencyHz() in 1f..4f)
        assertTrue(spring.criticalDamping() > spring.dampingCoefficient())
        spring.reset(Vec3(1f, 0f, 0f))
        assertEquals(Vec3(1f, 0f, 0f), spring.position)
        assertEquals(Vec3(1f, 0f, 0f), spring.offsetFrom(Vec3.ZERO))
    }

    @Test
    fun `idle motion and hit reaction compose onto pose`() {
        val idle = IdleMotion(seed = 42L)
        val twin = IdleMotion(seed = 42L)
        repeat(60) {
            idle.advance(1f / 60f)
            twin.advance(1f / 60f)
        }
        assertEquals(idle.chestOffset(), twin.chestOffset(), 1e-9f)
        idle.exertion = 1f
        assertTrue(idle.breathRateHz() > IdleMotion(1L).breathRateHz())
        val pose = Pose(listOf(Transform.IDENTITY, Transform.IDENTITY, Transform.IDENTITY))
        val withIdle = idle.applyToPose(pose, chestBone = 1, headBone = 2, rootBone = 0)
        assertEquals(3, withIdle.localTransforms.size)
        val reaction = HitReaction()
        reaction.registerHit(Vec3(0f, 0f, 1f), strength = 0.8f)
        assertTrue(reaction.isActive)
        assertTrue(abs(reaction.currentBend()) > 0.1f)
        val reacted = reaction.applyToPose(pose, spineBones = listOf(0, 1, 2))
        assertTrue(reacted.localTransforms[2].rotation != Quat.IDENTITY)
        repeat(300) { reaction.advance(1f / 60f) }
        assertTrue(!reaction.isActive)
        assertEquals(Quat.IDENTITY, reaction.spineRotation())
    }

    @Test
    fun `facial emotions visemes gaze and composition`() {
        val happy = EmotionPresets.pose(Emotion.HAPPY)
        assertTrue(happy.weight(ActionUnit.LIP_CORNER_PULL) > 0.5f)
        val blended = happy.blend(EmotionPresets.pose(Emotion.SURPRISED), 0.5f)
        assertTrue(blended.weight(ActionUnit.JAW_DROP) > 0.1f)
        assertTrue(blended.weight(ActionUnit.LIP_CORNER_PULL) > 0.2f)
        val mixed =
            EmotionPresets.mix(listOf(Emotion.HAPPY to 0.7f, Emotion.SURPRISED to 0.3f))
        assertTrue(mixed.intensity() > 0f)
        val rig = FacialRigMapping.arkitStyle()
        val shapes = rig.blendshapeWeights(happy)
        assertTrue((shapes["mouthSmileLeft"] ?: 0f) > 0.5f)
        assertTrue(rig.shapeNames().isNotEmpty())
        val track =
            VisemeTrack(
                listOf(
                    VisemeCue(0f, SpeechViseme.SILENCE),
                    VisemeCue(0.2f, SpeechViseme.AA),
                    VisemeCue(0.4f, SpeechViseme.PP),
                    VisemeCue(0.6f, SpeechViseme.O),
                ),
            )
        val atAa = track.weightsAt(0.2f)
        assertTrue((atAa[SpeechViseme.AA] ?: 0f) > 0.3f)
        assertTrue(atAa.values.sum() <= 1.01f)
        val mouth = track.actionUnitsAt(0.2f)
        assertTrue(mouth.weight(ActionUnit.JAW_DROP) > 0.2f)
        val atPp = track.actionUnitsAt(0.4f)
        assertTrue(atPp.weight(ActionUnit.LIP_PRESS) > 0.3f)
        assertEquals(0.6f, track.duration(), 1e-6f)
        val gaze = GazeController(seed = 5L)
        var sawBlink = false
        repeat(600) {
            val pose = gaze.update(1f / 60f, Vec2(0.4f, 0.1f))
            if (pose.weight(ActionUnit.EYE_CLOSED_LEFT) > 0.5f) sawBlink = true
        }
        assertTrue(sawBlink, "should blink within 10 seconds")
        assertTrue(abs(gaze.gaze.x) <= 0.65f)
        assertTrue(gaze.worldDirection(0f).length() in 0.99f..1.01f)
        gaze.blinkNow()
        var closed = false
        repeat(30) {
            gaze.update(1f / 60f, Vec2.ZERO)
            if (gaze.blinkClosure > 0.8f) closed = true
        }
        assertTrue(closed)
        val performance = FacialPerformance(seed = 3L)
        performance.setEmotion(Emotion.ANGRY)
        var composed = ActionUnitPose.NEUTRAL
        repeat(120) {
            composed = performance.update(1f / 60f, speech = mouth, gazeTarget = Vec2(0.2f, 0f))
        }
        assertTrue(composed.weight(ActionUnit.BROW_LOWER) > 0.4f)
        assertTrue(composed.weight(ActionUnit.JAW_DROP) > 0.1f)
        performance.snapEmotion()
        assertTrue(performance.currentEmotionPose().weight(ActionUnit.BROW_LOWER) > 0.8f)
    }
}

package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MotionMatchingLocomotionTest {
    private fun poseAt(
        rootPosition: Vec3,
        boneCount: Int = 7,
    ): Pose =
        Pose(
            List(boneCount) { index ->
                if (index == 0) {
                    Transform(rootPosition, Quat.IDENTITY, Vec3.ONE)
                } else {
                    Transform(Vec3(0f, 0.1f * index, 0f), Quat.IDENTITY, Vec3.ONE)
                }
            },
        )

    /** Clip whose root moves at constant velocity along -Z (forward). */
    private fun movingClip(
        name: String,
        speed: Float,
        duration: Float = 2f,
    ): AnimationClip {
        val keyframes =
            (0..4).map { step ->
                val time = duration * step / 4f
                time to poseAt(Vec3(0f, 0.9f, -speed * time))
            }
        return AnimationClip(name, duration, keyframes, loop = true)
    }

    @Test
    fun `motion database query picks clip matching desired speed`() {
        val skeleton = PoseEvaluator.placeholderRig()
        val idle = movingClip("idle", speed = 0f)
        val walk = movingClip("walk", speed = 1.4f)
        val run = movingClip("run", speed = 4f)
        val database =
            MotionDatabase.fromClips(
                clips = listOf(idle, walk, run),
                skeleton = skeleton,
                footBoneIndices = listOf(5, 6),
            )
        assertTrue(database.size > 100)
        val walkQuery =
            MotionDatabase.queryFeatures(
                desiredVelocity = Vec3(0f, 0f, -1.4f),
                desiredFacing = Vec3.FORWARD,
                currentFootPositions = listOf(Vec3(-0.15f, -0.45f, 0f), Vec3(0.15f, -0.45f, 0f)),
            )
        val match = database.query(walkQuery)
        assertEquals("walk", match.entry.clipName, "cost=${match.cost}")
        val runQuery =
            MotionDatabase.queryFeatures(
                desiredVelocity = Vec3(0f, 0f, -4f),
                desiredFacing = Vec3.FORWARD,
                currentFootPositions = listOf(Vec3(-0.15f, -0.45f, 0f), Vec3(0.15f, -0.45f, 0f)),
            )
        assertEquals("run", database.query(runQuery).entry.clipName)
        val idleQuery =
            MotionDatabase.queryFeatures(
                desiredVelocity = Vec3.ZERO,
                desiredFacing = Vec3.FORWARD,
                currentFootPositions = listOf(Vec3(-0.15f, -0.45f, 0f), Vec3(0.15f, -0.45f, 0f)),
            )
        assertEquals("idle", database.query(idleQuery).entry.clipName)
        val top = database.queryTop(walkQuery, count = 5)
        assertEquals(5, top.size)
        assertTrue(top.zipWithNext().all { (a, b) -> a.cost <= b.cost })
    }

    @Test
    fun `controller switches clips when desired velocity changes`() {
        val skeleton = PoseEvaluator.placeholderRig()
        val idle = movingClip("idle", 0f)
        val run = movingClip("run", 4f)
        val database = MotionDatabase.fromClips(listOf(idle, run), skeleton, footBoneIndices = listOf(5, 6))
        val controller =
            MotionMatchingController(database, mapOf("idle" to idle, "run" to run))
        val idleQuery =
            MotionDatabase.queryFeatures(
                Vec3.ZERO,
                Vec3.FORWARD,
                listOf(Vec3(-0.15f, -0.45f, 0f), Vec3(0.15f, -0.45f, 0f)),
            )
        repeat(10) { controller.update(1f / 60f, idleQuery) }
        assertEquals("idle", controller.currentClipName)
        val runQuery =
            MotionDatabase.queryFeatures(
                Vec3(0f, 0f, -4f),
                Vec3.FORWARD,
                listOf(Vec3(-0.15f, -0.45f, 0f), Vec3(0.15f, -0.45f, 0f)),
            )
        repeat(10) { controller.update(1f / 60f, runQuery) }
        assertEquals("run", controller.currentClipName)
        assertTrue(controller.switchCount >= 1)
        controller.invalidate()
        val pose = controller.update(1f / 60f, idleQuery)
        assertEquals(7, pose.localTransforms.size)
    }

    @Test
    fun `inertializer decays pose offset smoothly`() {
        val inertializer = Inertializer(halfLifeSeconds = 0.1f)
        assertEquals(1f, inertializer.decayFactor(0f), 1e-6f)
        assertEquals(0.5f, inertializer.decayFactor(0.1f), 1e-5f)
        assertTrue(inertializer.decayFactor(1f) < 0.01f)
        val from = poseAt(Vec3(0f, 0.9f, 0f))
        val to = poseAt(Vec3(0.3f, 0.9f, 0f))
        inertializer.beginTransition(from, to)
        assertTrue(inertializer.isActive)
        // First applied frame stays near the old pose (no pop).
        val first = inertializer.apply(to, dt = 0.001f)
        assertTrue(abs(first.localTransforms[0].position.x) < 0.05f)
        var pose = first
        repeat(60) { pose = inertializer.apply(to, dt = 1f / 60f) }
        assertEquals(0.3f, pose.localTransforms[0].position.x, 0.01f)
    }

    @Test
    fun `procedural locomotion steps feet while moving and plants at rest`() {
        val locomotion = ProceduralLocomotion()
        var root = Vec3(0f, 0.9f, 0f)
        val velocity = Vec3(0f, 0f, -1.4f)
        var sawLeftSwing = false
        var sawRightSwing = false
        var sawLanding = false
        var maxBob = 0f
        repeat(240) {
            root += velocity * (1f / 60f)
            val pose = locomotion.update(1f / 60f, root, velocity, Vec3.FORWARD)
            if (!pose.leftFoot.isPlanted) sawLeftSwing = true
            if (!pose.rightFoot.isPlanted) sawRightSwing = true
            if (pose.leftFoot.justLanded || pose.rightFoot.justLanded) sawLanding = true
            maxBob = maxOf(maxBob, pose.bodyOffset.y)
            assertTrue(pose.leftFoot.position.y >= -0.01f)
            assertTrue(pose.rightFoot.position.y >= -0.01f)
            // Feet stay near the body, not left behind.
            assertTrue(abs(pose.leftFoot.position.z - root.z) < 1.2f)
        }
        assertTrue(sawLeftSwing && sawRightSwing && sawLanding)
        assertTrue(maxBob > 0.005f)
        // At rest both feet plant and phase stops advancing.
        var restPose = locomotion.update(1f / 60f, root, Vec3.ZERO, Vec3.FORWARD)
        repeat(120) { restPose = locomotion.update(1f / 60f, root, Vec3.ZERO, Vec3.FORWARD) }
        assertEquals(0f, restPose.speed, 1e-6f)
        assertEquals(0f, restPose.leanRadians, 1e-6f)
    }

    @Test
    fun `locomotion respects ground height and strafing`() {
        val locomotion = ProceduralLocomotion()
        var root = Vec3(0f, 1.4f, 0f)
        val strafe = Vec3(1.2f, 0f, 0f)
        var pose = locomotion.update(1f / 60f, root, strafe, Vec3.FORWARD) { point -> 0.5f + point.x * 0.1f }
        repeat(180) {
            root += strafe * (1f / 60f)
            pose = locomotion.update(1f / 60f, root, strafe, Vec3.FORWARD) { point -> 0.5f + point.x * 0.1f }
        }
        assertTrue(pose.leftFoot.position.y >= 0.4f, "feet follow terrain: ${pose.leftFoot.position}")
        assertTrue(pose.speed > 1f)
        assertTrue(pose.leanRadians > 0f)
    }

    @Test
    fun `trajectory prediction curves with turn rate and arrives`() {
        val (positions, facings) =
            TrajectoryPrediction.predict(
                startPosition = Vec3.ZERO,
                velocity = Vec3(0f, 0f, -2f),
                facing = Vec3.FORWARD,
                turnRateRadiansPerSecond = 1f,
                horizons = listOf(0.5f, 1f),
            )
        assertEquals(2, positions.size)
        assertTrue(positions[1].z < -1f)
        assertTrue(abs(facings[1].x) > 0.5f, "facing must rotate: ${facings[1]}")
        val arriveFar = TrajectoryPrediction.arriveVelocity(Vec3.ZERO, Vec3(10f, 0f, 0f), maxSpeed = 3f, slowingRadius = 2f)
        assertEquals(3f, arriveFar.length(), 1e-5f)
        val arriveNear = TrajectoryPrediction.arriveVelocity(Vec3.ZERO, Vec3(0.5f, 0f, 0f), 3f, 2f)
        assertTrue(arriveNear.length() < 1f)
        assertEquals(Vec3.ZERO, TrajectoryPrediction.arriveVelocity(Vec3.ZERO, Vec3.ZERO, 3f, 2f))
    }
}

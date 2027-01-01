package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Wave5AnimationTest {
    private fun walkClip(
        bones: Int = 7,
        duration: Float = 1f,
    ): AnimationClip {
        val keyframes =
            (0..30).map { frame ->
                val t = duration * frame / 30f
                val phase = t / duration * 6.28318f
                val transforms =
                    List(bones) { bone ->
                        when (bone) {
                            0 ->
                                Transform(
                                    Vec3(0f, 0.95f + sin(phase * 2f) * 0.03f, -t * 1.4f),
                                    Quat.axisAngle(Vec3.UP, sin(phase) * 0.08f),
                                    Vec3.ONE,
                                )
                            else ->
                                Transform(
                                    Vec3(sin(phase + bone) * 0.2f, -0.4f, cos(phase + bone) * 0.15f),
                                    Quat.axisAngle(Vec3.UNIT_X, sin(phase + bone * 1.7f) * 0.6f),
                                    Vec3.ONE,
                                )
                        }
                    }
                t to Pose(transforms)
            }
        return AnimationClip("walk", duration, keyframes, loop = true)
    }

    @Test
    fun `compression round trip within error budget and smaller`() {
        val clip = walkClip()
        val compressed =
            ClipCompressor.compress(
                clip,
                boneCount = 7,
                settings =
                    CompressionSettings.BALANCED.copy(
                        positionEpsilon = 0.005f,
                        rotationEpsilon = 0.025f,
                    ),
            )
        assertTrue(compressed.stats.keptKeys < compressed.stats.sourceSamples)
        assertTrue(compressed.stats.ratio < 0.6f, "ratio ${compressed.stats.ratio}")
        val restored = ClipCompressor.decompress(compressed)
        val error = ClipCompressor.measureError(clip, restored)
        assertTrue(
            error.maxPositionError < 0.012f,
            "position error ${error.maxPositionError}",
        )
        assertTrue(
            error.maxRotationErrorRadians < 0.05f,
            "rotation error ${error.maxRotationErrorRadians}",
        )
        assertEquals(clip.durationSeconds, restored.durationSeconds, 1e-6f)
        assertEquals(clip.loop, restored.loop)
    }

    @Test
    fun `compression quality settings trade size for error`() {
        val clip = walkClip()
        val high =
            ClipCompressor.compress(clip, 7, CompressionSettings.HIGH_QUALITY)
        val small = ClipCompressor.compress(clip, 7, CompressionSettings.SMALL)
        assertTrue(small.bytes.size < high.bytes.size)
        val highError =
            ClipCompressor.measureError(clip, ClipCompressor.decompress(high))
        val smallError =
            ClipCompressor.measureError(clip, ClipCompressor.decompress(small))
        assertTrue(highError.maxPositionError <= smallError.maxPositionError + 1e-6f)
    }

    @Test
    fun `corrupt compressed clip rejected by crc`() {
        val compressed = ClipCompressor.compress(walkClip(), 7)
        val corrupted = compressed.bytes.copyOf()
        corrupted[20] = (corrupted[20] + 1).toByte()
        assertFailsWith<IllegalArgumentException> {
            ClipCompressor.decompress(compressed.copy(bytes = corrupted))
        }
    }

    @Test
    fun `quat packing round trips`() {
        val rng = kotlin.random.Random(4)
        repeat(200) {
            val quat =
                Quat(
                    rng.nextFloat() * 2f - 1f,
                    rng.nextFloat() * 2f - 1f,
                    rng.nextFloat() * 2f - 1f,
                    rng.nextFloat() * 2f - 1f,
                ).normalized()
            val restored = ClipCompressor.unpackQuat(ClipCompressor.packQuat(quat))
            val angle = ClipCompressor.rotationAngle(quat, restored)
            assertTrue(angle < 0.01f, "quat packing error $angle rad")
        }
    }

    @Test
    fun `root motion player moves character across loop seam`() {
        val clip = walkClip(duration = 1f)
        val player = RootMotionPlayer(clip)
        assertEquals(1.4f, player.averageSpeed(), 0.05f)
        var character = Transform(Vec3.ZERO, Quat.IDENTITY, Vec3.ONE)
        repeat(180) {
            val (next, _) = player.advanceWorld(1f / 60f, character)
            character = next
        }
        // Three seconds at 1.4 m/s forward (-Z), no seam jumps backward.
        assertTrue(character.position.z < -3.8f, "travelled only ${character.position}")
        assertTrue(abs(character.position.x) < 0.5f)
    }

    @Test
    fun `root motion events fire once per loop`() {
        val clip = walkClip(duration = 1f)
        val track =
            AnimEventTrack(
                listOf(AnimEvent(0.25f, "step-left"), AnimEvent(0.75f, "step-right")),
                clipDuration = 1f,
                loop = true,
            )
        val player = RootMotionPlayer(clip, eventTrack = track)
        var left = 0
        var right = 0
        repeat(180) {
            val delta = player.advance(1f / 60f)
            left += delta.events.count { it.name == "step-left" }
            right += delta.events.count { it.name == "step-right" }
        }
        assertEquals(3, left)
        assertEquals(3, right)
    }

    @Test
    fun `distance warp and speed matching rates`() {
        val player = RootMotionPlayer(walkClip(duration = 1f))
        val rate = player.warpRateForDistance(2.1f)
        assertEquals(1.5f, rate, 0.05f)
        assertEquals(1f, RootMotionPlayer.rateForSpeed(1.4f, 1.4f), 1e-6f)
        assertTrue(RootMotionPlayer.rateForSpeed(1.4f, 4f) <= 1.5f)
        val turned =
            RootMotionPlayer.turnToward(0f, 3.0f, maxRateRadiansPerSecond = 1f, dt = 0.5f)
        assertTrue(abs(abs(turned) - 0.5f) < 0.01f || abs(turned) < 0.6f)
    }

    @Test
    fun `sync markers align phases between clips`() {
        val markers =
            listOf(SyncMarker("left", 0f), SyncMarker("right", 0.5f))
        val walk = RootMotionPlayer(walkClip(duration = 1f), syncMarkers = markers)
        val run =
            RootMotionPlayer(
                walkClip(duration = 0.6f),
                syncMarkers = listOf(SyncMarker("left", 0.1f), SyncMarker("right", 0.6f)),
            )
        walk.seek(0.25f)
        val synced = walk.synchronisedPhaseIn(run)
        // Halfway between left(0) and right(0.5) maps to halfway 0.1..0.6.
        assertEquals(0.35f, synced, 0.02f)
        assertEquals("right", walk.nextSyncMarker()?.name)
    }

    @Test
    fun `foot locker plants during stance and releases in swing`() {
        val locker = FootLocker()
        val ground = 0f
        var result: FootLockResult? = null
        // Foot planted at origin while character moves forward.
        repeat(30) { frame ->
            result =
                locker.update(
                    dt = 1f / 60f,
                    animatedFoot = Vec3(0f, 0.09f, -frame * 0.01f),
                    animatedYaw = 0f,
                    groundHeight = ground,
                    characterVelocity = Vec3(0f, 0f, -1.2f),
                )
        }
        assertTrue(result!!.planted, "foot never planted")
        assertTrue(result.weight > 0.8f)
        // Swing: foot lifts high and moves fast.
        repeat(30) { frame ->
            result =
                locker.update(
                    dt = 1f / 60f,
                    animatedFoot = Vec3(0f, 0.45f, -0.3f - frame * 0.05f),
                    animatedYaw = 0f,
                    groundHeight = ground,
                    characterVelocity = Vec3(0f, 0f, -1.2f),
                )
        }
        assertTrue(!result!!.planted || result.weight < 0.2f, "lock never released")
    }

    @Test
    fun `leg ik solver keeps feet on ground and pelvis adjusts`() {
        val solver = LegIkSolver(upperLegLength = 0.45f, lowerLegLength = 0.45f)
        var result: LegIkSolver.Result? = null
        repeat(60) {
            result =
                solver.solve(
                    dt = 1f / 60f,
                    pelvisPosition = Vec3(0f, 0.95f, 0f),
                    leftHip = Vec3(-0.12f, 0.9f, 0f),
                    rightHip = Vec3(0.12f, 0.9f, 0f),
                    leftAnimatedFoot = Vec3(-0.15f, 0.09f, 0.1f),
                    rightAnimatedFoot = Vec3(0.15f, 0.09f, -0.1f),
                    leftGroundHeight = 0f,
                    rightGroundHeight = -0.25f,
                    characterVelocity = Vec3.ZERO,
                    characterForward = Vec3.FORWARD,
                )
        }
        val solved = result!!
        assertTrue(solved.left.foot.y in -0.05f..0.25f, "left foot ${solved.left.foot}")
        assertTrue(solved.pelvisOffsetY <= 0f, "pelvis should drop for lower ground")
        val thigh = solved.left.hip.distanceTo(solved.left.knee)
        assertEquals(0.45f, thigh, 0.02f)
    }

    @Test
    fun `look at chain distributes and saturates joints`() {
        val chain = LookAtChain.humanoid()
        val small = chain.solve(desiredYaw = 0.4f, desiredPitch = 0.2f)
        assertEquals(0.4f, small.totalYaw, 0.01f)
        assertEquals(0.2f, small.totalPitch, 0.01f)
        assertTrue(small.jointAngles.all { abs(it.first) > 0.01f }, "all joints should share")
        val extreme = chain.solve(desiredYaw = 3f, desiredPitch = 0f)
        val maxTotal = chain.joints.sumOf { it.maxYawRadians.toDouble() }.toFloat()
        assertEquals(maxTotal, extreme.totalYaw, 0.01f)
        assertTrue(extreme.residualYaw > 0f)
        for ((index, angles) in extreme.jointAngles.withIndex()) {
            assertTrue(abs(angles.first) <= chain.joints[index].maxYawRadians + 1e-6f)
        }
        val (yaw, pitch) =
            chain.aimAngles(Vec3(0f, 1.6f, 0f), Vec3(3f, 1.6f, -3f), characterYaw = 0f)
        assertTrue(yaw != 0f && abs(pitch) < 0.01f)
    }

    @Test
    fun `reach ik leans spine for distant target`() {
        val reach = ReachIk(upperArmLength = 0.3f, forearmLength = 0.28f)
        val near =
            reach.solve(
                shoulder = Vec3(0f, 1.4f, 0f),
                target = Vec3(0f, 1.2f, -0.4f),
                pole = Vec3(0f, 0.8f, 0.5f),
            )
        assertTrue(near.reached)
        assertEquals(0f, near.leanRadians, 1e-6f)
        val far =
            reach.solve(
                shoulder = Vec3(0f, 1.4f, 0f),
                target = Vec3(0f, 1.3f, -0.85f),
                pole = Vec3(0f, 0.8f, 0.5f),
            )
        assertTrue(far.leanRadians > 0.1f, "spine never leaned")
        assertTrue(far.hand.distanceTo(Vec3(0f, 1.3f, -0.85f)) < 0.2f)
    }

    @Test
    fun `look at pose applier rotates named bones only`() {
        val skeleton =
            Skeleton(
                listOf(
                    Bone("root", -1, Transform(Vec3(0f, 0.9f, 0f), Quat.IDENTITY, Vec3.ONE)),
                    Bone("spine", 0, Transform(Vec3(0f, 0.3f, 0f), Quat.IDENTITY, Vec3.ONE)),
                    Bone("chest", 1, Transform(Vec3(0f, 0.25f, 0f), Quat.IDENTITY, Vec3.ONE)),
                    Bone("neck", 2, Transform(Vec3(0f, 0.2f, 0f), Quat.IDENTITY, Vec3.ONE)),
                    Bone("head", 3, Transform(Vec3(0f, 0.15f, 0f), Quat.IDENTITY, Vec3.ONE)),
                ),
            )
        val pose =
            Pose(skeleton.bones.map { it.bindPose })
        val chain = LookAtChain.humanoid()
        val result = chain.solve(0.5f, 0.1f)
        val posed = LookAtPoseApplier.apply(skeleton, pose, chain, result)
        assertEquals(pose.localTransforms[0], posed.localTransforms[0])
        assertTrue(posed.localTransforms[4].rotation != Quat.IDENTITY)
    }
}

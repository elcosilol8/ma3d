package dev.ma3d.animation

import dev.ma3d.math.Quat
import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class AnimLodTest {
    private fun animator(): Animator {
        val rig = PoseEvaluator.placeholderRig()

        fun pose(offsetY: Float): Pose = Pose(rig.bones.map { Transform(Vec3(0f, offsetY, 0f), Quat.IDENTITY, Vec3.ONE) })
        val idle =
            AnimationClip(
                name = "idle",
                durationSeconds = 1f,
                keyframes = listOf(0f to pose(0f), 0.5f to pose(0.1f), 1f to pose(0f)),
            )
        val layer =
            AnimLayer(
                name = "base",
                states = listOf(AnimState.ofClip("idle", idle)),
                transitions = emptyList(),
                initialState = "idle",
            )
        return Animator(listOf(layer))
    }

    @Test
    public fun policyTiersByDistanceAndImportance() {
        val policy = AnimLodPolicy()
        assertEquals(AnimLodTier.FULL, policy.tierFor(5f, 0f))
        assertEquals(AnimLodTier.HALF, policy.tierFor(30f, 0f))
        assertEquals(AnimLodTier.QUARTER, policy.tierFor(50f, 0f))
        assertEquals(AnimLodTier.FROZEN, policy.tierFor(500f, 0f))
        // Heroes never degrade; important actors get grace distance.
        assertEquals(AnimLodTier.FULL, policy.tierFor(500f, 1f))
        assertEquals(AnimLodTier.FULL, policy.tierFor(25f, 0.6f))
        assertFailsWith<IllegalArgumentException> { AnimLodPolicy(fullRateDistance = -1f) }
    }

    @Test
    public fun quarterRateActorsEvaluateEveryFourthFrameWithAccumulatedDt() {
        val scheduler = AnimLodScheduler()
        val lod = scheduler.register(0, animator())
        scheduler.setDistance(0, 50f) // QUARTER, phase 0
        var evaluations = 0
        for (frame in 0L until 12L) {
            val poses = scheduler.update(frame, 1f / 60f)
            if (poses.containsKey(0)) evaluations++
        }
        // Frame 0 (first pose) + frames 4, 8 = 3 evaluations in 12 frames.
        assertEquals(3, evaluations)
        assertEquals(3L, lod.updateCount)
        assertEquals(9L, lod.skippedCount)
        assertEquals(AnimLodTier.QUARTER, lod.tier)
    }

    @Test
    public fun frozenActorsKeepLastPoseAndResumeWithCappedCatchUp() {
        val scheduler = AnimLodScheduler()
        val lod = scheduler.register(1, animator())
        scheduler.setDistance(1, 5f)
        scheduler.update(0L, 1f / 60f)
        val poseBeforeFreeze = lod.lastPose
        scheduler.setDistance(1, 500f)
        for (frame in 1L until 30L) {
            val poses = scheduler.update(frame, 1f / 60f)
            assertTrue(poses.isEmpty())
        }
        assertEquals(poseBeforeFreeze, lod.lastPose)
        assertEquals(1, scheduler.lastStats!!.frozen)
        scheduler.setDistance(1, 5f)
        val resumed = scheduler.update(30L, 1f / 60f)
        assertTrue(resumed.containsKey(1))
        assertEquals(0f, lod.accumulatedSeconds)
    }

    @Test
    public fun budgetAdmitsByPriorityDeterministically() {
        val scheduler = AnimLodScheduler(maxUpdatesPerFrame = 2)
        for (id in 0 until 6) {
            scheduler.register(id, animator(), importance = if (id == 5) 1f else 0f)
            scheduler.setDistance(id, 5f)
        }
        val poses = scheduler.update(0L, 1f / 60f)
        assertEquals(2, poses.size)
        assertTrue(poses.containsKey(5), "hero must be admitted")
        assertEquals(4, scheduler.lastStats!!.deferredByBudget)
        // Deferred actors accumulate staleness and rotate in next frames.
        val seen = mutableSetOf<Int>()
        for (frame in 1L until 6L) {
            seen.addAll(scheduler.update(frame, 1f / 60f).keys)
        }
        assertEquals((0 until 6).toSet(), seen + poses.keys)
        assertTrue(scheduler.report().contains("animLod"))
        assertEquals(6, scheduler.tierHistogram()[AnimLodTier.FULL])
    }

    @Test
    public fun registerUnregisterAndValidation() {
        val scheduler = AnimLodScheduler()
        scheduler.register(3, animator())
        assertFailsWith<IllegalArgumentException> { scheduler.register(3, animator()) }
        assertFailsWith<IllegalArgumentException> { scheduler.setDistance(99, 1f) }
        assertTrue(scheduler.unregister(3))
        assertEquals(0, scheduler.registeredCount)
        assertTrue(scheduler.update(0L, 1f / 60f).isEmpty())
    }
}

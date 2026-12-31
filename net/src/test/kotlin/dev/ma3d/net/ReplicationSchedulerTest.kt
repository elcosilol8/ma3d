package dev.ma3d.net

import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class ReplicationSchedulerTest {
    private fun candidate(
        index: Int,
        x: Float,
        importance: Float = 0.5f,
        distance: Float = 0f,
        health: Int = 100,
    ): ReplicationCandidate =
        ReplicationCandidate(
            EntitySnapshot(index, Vec3(x, 1f, 0f), yawRadians = 0.5f, health = health),
            importance = importance,
            distanceToViewer = distance,
        )

    @Test
    public fun byteBudgetDefersAndPriorityPreventsStarvation() {
        val scheduler = ReplicationScheduler(byteBudgetPerSnapshot = 64)
        val replica = ClientReplica()
        val sentEver = mutableSetOf<Int>()
        var tick = 0L
        // 30 entities all moving every tick; budget fits only a few.
        repeat(40) {
            tick += 3
            val candidates =
                (0 until 30).map { index ->
                    candidate(
                        index,
                        x = tick.toFloat() + index,
                        importance = if (index == 0) 1f else 0.1f,
                        distance = index * 3f,
                    )
                }
            val plan = scheduler.plan(tick, candidates)
            assertTrue(plan.withinBudget, plan.toLine())
            assertTrue(plan.deferred.isNotEmpty())
            sentEver.addAll(plan.sent.map { it.entityIndex })
            replica.applyDelta(plan.payload)
        }
        // Aging priority eventually sends everyone, even the farthest.
        assertEquals((0 until 30).toSet(), sentEver)
        assertTrue(scheduler.totalDeferred > 0L)
        assertTrue(scheduler.averageBytesPerSnapshot() <= 64.0)
        assertTrue(scheduler.report().contains("replication"))
    }

    @Test
    public fun unchangedEntitiesCostNothingAndRemovalsAlwaysSend() {
        val scheduler = ReplicationScheduler(byteBudgetPerSnapshot = 256)
        val replica = ClientReplica()
        val first = scheduler.plan(3L, listOf(candidate(0, 1f), candidate(1, 2f)))
        replica.applyDelta(first.payload)
        assertEquals(2, first.sent.size)
        // Same state again: nothing to send.
        val second = scheduler.plan(6L, listOf(candidate(0, 1f), candidate(1, 2f)))
        replica.applyDelta(second.payload)
        assertEquals(0, second.sent.size)
        assertEquals(0, second.deferred.size)
        // Entity 1 leaves: removal is included even with a tiny budget.
        val third = scheduler.plan(9L, listOf(candidate(0, 1f)))
        replica.applyDelta(third.payload)
        assertEquals(listOf(1), third.removed)
        assertEquals(null, replica.entity(1))
        assertEquals(9L, replica.tick)
    }

    @Test
    public fun replicaConvergesToAuthoritativeState() {
        val scheduler = ReplicationScheduler(byteBudgetPerSnapshot = 4096)
        val replica = ClientReplica()
        var authoritative = WorldSnapshot(0L, emptyList())
        for (tick in listOf(3L, 6L, 9L)) {
            val candidates =
                (0 until 12).map { index ->
                    candidate(index, x = index * 2f + tick, health = 100 - tick.toInt())
                }
            authoritative = WorldSnapshot(tick, candidates.map { it.snapshot })
            val plan = scheduler.plan(tick, candidates)
            replica.applyDelta(plan.payload)
        }
        val divergence = replica.divergenceFrom(authoritative)
        assertEquals(12, divergence.comparedEntities)
        assertEquals(0, divergence.missingOnClient)
        assertEquals(0, divergence.healthMismatches)
        assertTrue(divergence.converged, divergence.toLine())
        assertTrue(replica.rmsPositionError(authoritative) < 0.05f)
    }

    @Test
    public fun interpolationBlendsBetweenSnapshots() {
        val replica = ClientReplica()
        replica.applyFull(
            BinarySnapshotCodec.encodeFull(
                WorldSnapshot(0L, listOf(EntitySnapshot(0, Vec3(0f, 0f, 0f), 3.0f, 10))),
            ),
        )
        replica.applyFull(
            BinarySnapshotCodec.encodeFull(
                WorldSnapshot(3L, listOf(EntitySnapshot(0, Vec3(10f, 0f, 0f), -3.0f, 9))),
            ),
        )
        val mid = replica.interpolatedPosition(0, 0.5f)!!
        assertEquals(5f, mid.x, 0.01f)
        // Yaw takes the short arc across the +-pi wrap.
        val yaw = replica.interpolatedYaw(0, 0.5f)!!
        assertTrue(kotlin.math.abs(yaw) > 3.0f)
        assertEquals(null, replica.interpolatedPosition(99, 0.5f))
    }

    @Test
    public fun lostSnapshotIsDetectedByBaseTick() {
        val scheduler = ReplicationScheduler(byteBudgetPerSnapshot = 256)
        val replica = ClientReplica()
        val first = scheduler.plan(3L, listOf(candidate(0, 1f)))
        val second = scheduler.plan(6L, listOf(candidate(0, 2f)))
        // Applying the second delta without the first must fail loudly.
        assertFailsWith<IllegalArgumentException> { replica.applyDelta(second.payload) }
        replica.applyDelta(first.payload)
        replica.applyDelta(second.payload)
        assertEquals(6L, replica.tick)
        assertEquals(2L, replica.snapshotsApplied)
        assertTrue(replica.bytesReceived > 0L)
    }

    @Test
    public fun importanceAndDistanceOrderAdmission() {
        val scheduler = ReplicationScheduler(byteBudgetPerSnapshot = 32)
        val candidates =
            listOf(
                candidate(0, 0f, importance = 0f, distance = 79f),
                candidate(1, 0f, importance = 1f, distance = 0f),
                candidate(2, 0f, importance = 0.5f, distance = 40f),
                candidate(3, 0f, importance = 0f, distance = 79f),
                candidate(4, 0f, importance = 0f, distance = 79f),
            )
        val plan = scheduler.plan(3L, candidates)
        assertTrue(plan.sent.any { it.entityIndex == 1 }, "hero sent first: ${plan.toLine()}")
        assertTrue(plan.withinBudget)
    }
}

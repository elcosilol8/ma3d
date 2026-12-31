package dev.ma3d.physics

import dev.ma3d.math.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class ProjectileSweepTest {
    private val wall: Aabb = Aabb(Vec3(5f, 0f, -2f), Vec3(5.4f, 3f, 2f))

    @Test
    public fun fastProjectileCannotTunnelThroughTarget() {
        // 20 m in one tick, target radius 0.4 at the midpoint: a discrete
        // overlap test at either endpoint misses, the sweep must not.
        val hits =
            ProjectileSweep.sweepTargets(
                from = Vec3(0f, 1f, 0f),
                to = Vec3(20f, 1f, 0f),
                radius = 0.2f,
                targets = listOf(SweepTarget(7, Vec3(10f, 1f, 0f), 0.4f)),
            )
        assertEquals(1, hits.size)
        assertEquals(7, hits[0].targetId)
        assertTrue(hits[0].fraction in 0.44f..0.5f, "fraction=${hits[0].fraction}")
        assertTrue(hits[0].normal.x < 0f)
    }

    @Test
    public fun hitsAreOrderedByTravelThenId() {
        val targets =
            listOf(
                SweepTarget(3, Vec3(12f, 1f, 0f), 0.5f),
                SweepTarget(1, Vec3(4f, 1f, 0f), 0.5f),
                SweepTarget(2, Vec3(8f, 1f, 0f), 0.5f),
                SweepTarget(9, Vec3(8f, 5f, 0f), 0.5f),
            )
        val hits =
            ProjectileSweep.sweepTargets(Vec3(0f, 1f, 0f), Vec3(16f, 1f, 0f), 0.2f, targets)
        assertEquals(listOf(1, 2, 3), hits.map { it.targetId })
        val capped =
            ProjectileSweep.sweepTargets(
                Vec3(0f, 1f, 0f),
                Vec3(16f, 1f, 0f),
                0.2f,
                targets,
                maxHits = 2,
            )
        assertEquals(listOf(1, 2), capped.map { it.targetId })
    }

    @Test
    public fun wallOccludesTargetsBehindIt() {
        val hits =
            ProjectileSweep.resolveStep(
                from = Vec3(0f, 1f, 0f),
                to = Vec3(12f, 1f, 0f),
                radius = 0.2f,
                targets =
                    listOf(
                        SweepTarget(1, Vec3(3f, 1f, 0f), 0.5f),
                        SweepTarget(2, Vec3(9f, 1f, 0f), 0.5f),
                    ),
                walls = listOf(wall),
                pierceCount = 5,
            )
        assertEquals(listOf(1), hits.filter { !it.isWall }.map { it.targetId })
        assertTrue(hits.last().isWall)
    }

    @Test
    public fun piercingStopsAfterBudget() {
        val targets =
            (1..4).map { SweepTarget(it, Vec3(it * 3f, 1f, 0f), 0.5f) }
        val noPierce =
            ProjectileSweep.resolveStep(
                Vec3(0f, 1f, 0f),
                Vec3(16f, 1f, 0f),
                0.2f,
                targets,
                walls = emptyList(),
                pierceCount = 0,
            )
        assertEquals(listOf(1), noPierce.map { it.targetId })
        val pierceTwo =
            ProjectileSweep.resolveStep(
                Vec3(0f, 1f, 0f),
                Vec3(16f, 1f, 0f),
                0.2f,
                targets,
                walls = emptyList(),
                pierceCount = 2,
            )
        assertEquals(listOf(1, 2, 3), pierceTwo.map { it.targetId })
    }

    @Test
    public fun startingInsideTargetAndMisses() {
        val inside =
            ProjectileSweep.sweepSphere(
                Vec3(0f, 1f, 0f),
                Vec3(4f, 1f, 0f),
                0.2f,
                SweepTarget(1, Vec3(0.2f, 1f, 0f), 0.5f),
            )
        assertEquals(0f, inside!!.fraction)
        val miss =
            ProjectileSweep.sweepSphere(
                Vec3(0f, 1f, 0f),
                Vec3(4f, 1f, 0f),
                0.2f,
                SweepTarget(1, Vec3(2f, 3f, 0f), 0.5f),
            )
        assertEquals(null, miss)
        assertTrue(
            ProjectileSweep.segmentIntersectsAabb(Vec3(0f, 1f, 0f), Vec3(9f, 1f, 0f), wall),
        )
        assertTrue(
            !ProjectileSweep.segmentIntersectsAabb(Vec3(0f, 5f, 0f), Vec3(9f, 5f, 0f), wall),
        )
    }
}

package dev.ma3d.ecs

import dev.ma3d.math.Transform
import dev.ma3d.math.Vec3
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ParallelHierarchyRollbackTest {
    @Test
    fun plannerBatchesIndependentSystemsTogether() {
        val planner =
            ParallelSystemPlanner()
                .register("movement", reads = setOf("Velocity"), writes = setOf("Position"))
                .register("animation", reads = setOf("Position"), writes = setOf("Pose"))
                .register("audio", reads = setOf("Position"), writes = setOf("AudioState"))
                .register("render", reads = setOf("Pose", "AudioState"), writes = setOf("DrawList"))
        val plan = planner.plan()
        assertEquals(listOf("movement"), plan.batches[0])
        assertEquals(setOf("animation", "audio"), plan.batches[1].toSet())
        assertEquals(listOf("render"), plan.batches[2])
        assertTrue(plan.maxSpeedup > 1.0)
        val explanation = planner.explain(plan)
        assertTrue(explanation.any { it.contains("animation") && it.contains("Position") })
    }

    @Test
    fun plannerRejectsCyclesAndUnknownDependencies() {
        val cyclic =
            ParallelSystemPlanner()
                .register("a", after = setOf("b"))
                .register("b", after = setOf("a"))
        assertFailsWith<ParallelSystemPlanner.PlanException> { cyclic.plan() }
        val unknown = ParallelSystemPlanner().register("a", after = setOf("ghost"))
        assertFailsWith<ParallelSystemPlanner.PlanException> { unknown.plan() }
        val duplicate = ParallelSystemPlanner().register("a")
        assertFailsWith<ParallelSystemPlanner.PlanException> { duplicate.register("a") }
    }

    @Test
    fun readReadSharingDoesNotConflict() {
        val planner =
            ParallelSystemPlanner()
                .register("physics", writes = setOf("Position"))
                .register("camera", reads = setOf("Position"))
                .register("minimap", reads = setOf("Position"))
        val plan = planner.plan()
        assertEquals(2, plan.batches.size)
        assertEquals(2, plan.batches[1].size)
    }

    @Test
    fun executorRunsPlanAndCollectsFailuresInOrder() {
        val planner =
            ParallelSystemPlanner()
                .register("a", writes = setOf("X"))
                .register("b", writes = setOf("Y"))
                .register("c", reads = setOf("X", "Y"))
        val plan = planner.plan()
        val counter = AtomicInteger(0)
        ParallelSystemExecutor(workerCount = 4).use { executor ->
            val report =
                executor.execute(
                    plan,
                    mapOf(
                        "a" to { counter.incrementAndGet() },
                        "b" to { error("boom") },
                        "c" to { counter.incrementAndGet() },
                    ),
                )
            assertEquals(listOf("a", "b", "c"), report.executedInOrder)
            assertEquals(2, counter.get())
            assertEquals(listOf("b" to "boom"), report.failures)
        }
    }

    @Test
    fun chunkSchedulerIsWorkerCountInvariant() {
        val items = (0 until 1000).toList()
        assertTrue(
            DeterministicChunkScheduler.verifyWorkerCountInvariance(items) { it * it - 3 * it },
        )
        val ranges = DeterministicChunkScheduler.chunkRanges(10, 3)
        assertEquals(listOf(0..3, 4..6, 7..9), ranges)
        val reduced =
            DeterministicChunkScheduler.reduceOrdered(
                items = (1..100).toList(),
                identity = "",
                workerCount = 4,
                map = { it.toString() },
                combine = { a, b -> if (a.isEmpty()) b else "$a,$b" },
            )
        assertEquals((1..100).joinToString(","), reduced)
        val mapped = DeterministicChunkScheduler.mapOrdered(items, workerCount = 8) { it + 1 }
        assertEquals(items.map { it + 1 }, mapped)
    }

    @Test
    fun hierarchyComposesWorldTransforms() {
        val hierarchy = HierarchyTransforms()
        val root = Entity(1)
        val child = Entity(2)
        val grandchild = Entity(3)
        hierarchy.add(root, Transform(position = Vec3(10f, 0f, 0f)))
        hierarchy.add(child, Transform(position = Vec3(0f, 5f, 0f)), parent = root)
        hierarchy.add(grandchild, Transform(position = Vec3(0f, 0f, 2f)), parent = child)
        assertEquals(3, hierarchy.updateWorldTransforms())
        assertEquals(0, hierarchy.updateWorldTransforms())
        assertEquals(Vec3(10f, 5f, 2f), hierarchy.worldPosition(grandchild))
        assertEquals(2, hierarchy.depthOf(grandchild))
        assertEquals(listOf(child, root), hierarchy.ancestors(grandchild))
        assertEquals(listOf(root, child, grandchild), hierarchy.subtree(root))
        // Moving the root dirties exactly the subtree.
        hierarchy.setLocalPosition(root, Vec3(20f, 0f, 0f))
        assertTrue(hierarchy.isDirty(grandchild))
        assertEquals(3, hierarchy.updateWorldTransforms())
        assertEquals(Vec3(20f, 5f, 2f), hierarchy.worldPosition(grandchild))
        assertTrue(hierarchy.validate().isEmpty())
    }

    @Test
    fun hierarchyReparentKeepsWorldAndRejectsCycles() {
        val hierarchy = HierarchyTransforms()
        val a = Entity(1)
        val b = Entity(2)
        val c = Entity(3)
        hierarchy.add(a, Transform(position = Vec3(10f, 0f, 0f)))
        hierarchy.add(b, Transform(position = Vec3(0f, 10f, 0f)))
        hierarchy.add(c, Transform(position = Vec3(1f, 1f, 0f)), parent = a)
        assertEquals(Vec3(11f, 1f, 0f), hierarchy.worldPosition(c))
        hierarchy.reparent(c, b, keepWorldTransform = true)
        val kept = hierarchy.worldPosition(c)
        assertEquals(11f, kept.x, 1e-4f)
        assertEquals(1f, kept.y, 1e-4f)
        assertFailsWith<IllegalArgumentException> { hierarchy.reparent(b, c) }
        val bounds = assertNotNull(hierarchy.subtreeBounds(b))
        assertTrue(bounds.first.x <= kept.x && bounds.second.x >= kept.x)
        assertEquals(c, hierarchy.pickNearest(Vec3(11f, 1f, 0f), radius = 0.5f))
    }

    @Test
    fun hierarchyRemovalPolicies() {
        val hierarchy = HierarchyTransforms()
        val root = Entity(1)
        val child = Entity(2)
        val grandchild = Entity(3)
        hierarchy.add(root)
        hierarchy.add(child, parent = root)
        hierarchy.add(grandchild, parent = child)
        assertFailsWith<IllegalArgumentException> {
            hierarchy.remove(child, HierarchyTransforms.RemovalPolicy.REQUIRE_LEAF)
        }
        val removed = hierarchy.remove(child, HierarchyTransforms.RemovalPolicy.REPARENT_TO_PARENT)
        assertEquals(listOf(child), removed)
        assertEquals(root, hierarchy.parentOf(grandchild))
        val destroyed = hierarchy.remove(root, HierarchyTransforms.RemovalPolicy.DESTROY_SUBTREE)
        assertEquals(setOf(root, grandchild), destroyed.toSet())
        assertEquals(0, hierarchy.nodeCount)
    }

    @Test
    fun ghostPoolBlendsAndRetires() {
        val pool = GhostEntityPool(maxGhosts = 2)
        val source = Entity(7)
        val ghost =
            assertNotNull(
                pool.spawn(source, Transform(position = Vec3(0f, 0f, 0f))),
            )
        assertTrue(pool.isGhost(ghost))
        assertEquals(ghost, pool.ghostForSource(source)?.ghost)
        pool.reconcile(ghost, Transform(position = Vec3(10f, 0f, 0f)))
        val retiredEarly = pool.tick(blendPerTick = 0.5f)
        assertTrue(retiredEarly.isEmpty())
        val midway = assertNotNull(pool.ghost(ghost)).transform.position
        assertTrue(midway.x > 0f && midway.x < 10f)
        val retired = pool.tick(blendPerTick = 0.5f)
        assertEquals(listOf(ghost), retired)
        assertEquals(0, pool.ghostCount)
        pool.spawn(Entity(1), Transform.IDENTITY)
        pool.spawn(Entity(2), Transform.IDENTITY)
        assertNull(pool.spawn(Entity(3), Transform.IDENTITY))
    }

    @Test
    fun deltaEncodingRoundTripsAndVerifiesBase() {
        val base =
            FieldStateBuilder(tick = 100)
                .set(1, 500)
                .set(2, -30)
                .setFloat(3, 1.5f)
                .setBoolean(4, true)
                .build()
        val target =
            FieldStateBuilder(tick = 101)
                .set(1, 505)
                .setFloat(3, 1.5f)
                .setBoolean(4, false)
                .set(9, 123456789L)
                .build()
        val delta = DeltaEncoder.encode(base, target)
        assertEquals(target, DeltaEncoder.decode(base, delta))
        assertTrue(delta.size < DeltaEncoder.encodeFull(target).size)
        val wrongBase = base.atTick(100).withField(1, 999)
        assertFailsWith<DeltaEncoder.DeltaException> { DeltaEncoder.decode(wrongBase, delta) }
        assertEquals(target, DeltaEncoder.decodeFull(DeltaEncoder.encodeFull(target)))
        assertEquals(listOf(1, 2, 4, 9), base.changedFields(target))
    }

    @Test
    fun rollbackRingEvictsAndDetectsDivergence() {
        val ring = RollbackRing(capacity = 4)
        for (tick in 0L..9L) {
            ring.save(FieldState(tick, mapOf(1 to tick * 10)))
        }
        assertEquals(4, ring.size)
        assertNull(ring.stateAt(5))
        assertNotNull(ring.stateAt(9))
        assertEquals(6L, ring.oldestTick)
        assertEquals(9L, ring.latestTick)
        // Resimulation overwrites the predicted future.
        ring.save(FieldState(9, mapOf(1 to 999)))
        assertEquals(999L, ring.stateAt(9)?.get(1))
        assertEquals(2, ring.truncateAfter(7))
        assertEquals(listOf(6L, 7L), ring.ticks())
        val expected = RollbackRing(capacity = 8)
        expected.save(FieldState(6, mapOf(1 to 60)))
        expected.save(FieldState(7, mapOf(1 to 12345)))
        assertEquals(7L, ring.firstDivergence(expected))
    }
}

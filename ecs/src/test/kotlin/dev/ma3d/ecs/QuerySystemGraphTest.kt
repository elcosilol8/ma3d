package dev.ma3d.ecs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public data class QPosition(
    public val x: Float,
    public val y: Float,
) : Component

public data class QVelocity(
    public val dx: Float,
    public val dy: Float,
) : Component

public data class QHealth(
    public val current: Int,
    public val max: Int,
) : Component

public object QFrozen : Component

public object QBurning : Component

public class QueryDslTest {
    private fun world(): World {
        val world = World()
        val a = world.createEntity()
        world.set(a, QPosition(0f, 0f))
        world.set(a, QVelocity(1f, 0f))
        world.set(a, QHealth(10, 10))
        val b = world.createEntity()
        world.set(b, QPosition(5f, 0f))
        world.set(b, QHealth(3, 10))
        world.set(b, QBurning)
        val c = world.createEntity()
        world.set(c, QPosition(9f, 0f))
        world.set(c, QVelocity(0f, 1f))
        world.set(c, QFrozen)
        world.createEntity()
        return world
    }

    @Test
    public fun booleanFilterAlgebra() {
        val world = world()
        val moving = Filters.has<QVelocity>()
        val hurt = Filters.where<QHealth> { it.current < it.max }
        assertEquals(listOf(0, 2), world.query(moving).entities().map { it.index })
        assertEquals(listOf(1), world.query(hurt).entities().map { it.index })
        assertEquals(listOf(0, 2), world.query(moving and hurt.not()).entities().map { it.index })
        assertEquals(listOf(1, 2), world.query(hurt or Filters.has<QFrozen>()).entities().map { it.index })
        assertEquals(listOf(3), world.query(Filters.hasNone(QPosition::class, QVelocity::class)).entities().map { it.index })
        assertEquals(listOf(1, 2), world.query(Filters.hasExactly(1, QFrozen::class, QBurning::class)).entities().map { it.index })
    }

    @Test
    public fun sortPaginateGroupPartition() {
        val world = world()
        val byXDescending =
            world
                .query(Filters.has<QPosition>())
                .sortedByKey { w, entity -> -(w.get<QPosition>(entity)?.x ?: 0f) }
                .entities()
                .map { it.index }
        assertEquals(listOf(2, 1, 0), byXDescending)
        assertEquals(
            listOf(1),
            world
                .query(Filters.has<QPosition>())
                .page(1, 1)
                .entities()
                .map { it.index },
        )
        assertEquals(3, world.query(Filters.has<QPosition>()).limit(1).count())
        val groups = world.query().groupBy { w, entity -> w.has<QVelocity>(entity) }
        assertEquals(listOf(0, 2), groups.getValue(true).map { it.index })
        val (withHealth, withoutHealth) = world.query().partition { w, entity -> w.has<QHealth>(entity) }
        assertEquals(listOf(0, 1), withHealth.map { it.index })
        assertEquals(listOf(2, 3), withoutHealth.map { it.index })
    }

    @Test
    public fun changeTrackerDetectsAllKinds() {
        val world = world()
        val tracker = ChangeTracker(world, listOf(QPosition::class, QVelocity::class, QHealth::class))
        tracker.snapshot()
        assertTrue(tracker.diff().isEmpty)
        val entities = world.entities()
        world.set(entities[0], QHealth(9, 10))
        world.remove<QVelocity>(entities[0])
        world.set(entities[1], QVelocity(2f, 0f))
        world.destroyEntity(entities[3])
        val spawned = world.createEntity()
        world.set(spawned, QPosition(1f, 1f))
        val diff = tracker.poll()
        assertEquals(listOf(QVelocity::class), diff.removed[entities[0]])
        assertEquals(listOf(QHealth::class), diff.changed[entities[0]])
        assertEquals(listOf(QVelocity::class), diff.added[entities[1]])
        assertEquals(listOf(spawned), diff.spawned)
        assertEquals(listOf(entities[3]), diff.destroyed)
        assertTrue(tracker.diff().isEmpty)
    }
}

public class SystemGraphTest {
    @Test
    public fun accessConflictsOrderSystems() {
        val order = mutableListOf<String>()
        val graph =
            SystemGraph
                .builder()
                .add("move", reads = setOf(QVelocity::class), writes = setOf(QPosition::class)) { _, _ -> order.add("move") }
                .add("damage", writes = setOf(QHealth::class)) { _, _ -> order.add("damage") }
                .add("renderPrep", reads = setOf(QPosition::class)) { _, _ -> order.add("renderPrep") }
                .build()
        val batches = graph.parallelBatches().map { batch -> batch.map { it.name } }
        assertEquals(listOf(listOf("move", "damage"), listOf("renderPrep")), batches)
        assertEquals(listOf("move", "damage", "renderPrep"), graph.run(World(), 0.016f))
        assertEquals(order, listOf("move", "damage", "renderPrep"))
        val conflicts = graph.conflictReport()
        assertEquals(1, conflicts.size)
        assertEquals(listOf(QPosition::class), conflicts[0].third)
    }

    @Test
    public fun explicitEdgesAndPhases() {
        val graph =
            SystemGraph
                .builder()
                .add("present", phase = SystemPhase.PRESENTATION) { _, _ -> }
                .add("simulate", after = setOf("input")) { _, _ -> }
                .add("input", phase = SystemPhase.INPUT) { _, _ -> }
                .build()
        assertEquals(listOf("input", "simulate", "present"), graph.executionOrder().map { it.name })
        assertEquals(listOf("simulate"), graph.successorsOf("input"))
    }

    @Test
    public fun cycleAndUnknownRejected() {
        assertFailsWith<SystemGraphException> {
            SystemGraph
                .builder()
                .add("a", after = setOf("b")) { _, _ -> }
                .add("b", after = setOf("a")) { _, _ -> }
                .build()
        }
        assertFailsWith<SystemGraphException> {
            SystemGraph
                .builder()
                .add("a", after = setOf("ghost")) { _, _ -> }
                .build()
        }
    }

    @Test
    public fun batchedRunRespectsBarriers() {
        val world = World()
        val entity = world.createEntity()
        world.set(entity, QPosition(0f, 0f))
        world.set(entity, QVelocity(1f, 0f))
        val graph =
            SystemGraph
                .builder()
                .add("move", reads = setOf(QVelocity::class), writes = setOf(QPosition::class)) { w, dt ->
                    w.forEach<QPosition> { e, position ->
                        val velocity = w.get<QVelocity>(e)!!
                        w.set(e, QPosition(position.x + velocity.dx * dt, position.y))
                    }
                }.add("clamp", reads = setOf(QPosition::class), writes = setOf(QPosition::class)) { w, _ ->
                    w.forEach<QPosition> { e, position ->
                        if (position.x > 0.5f) w.set(e, QPosition(0.5f, position.y))
                    }
                }.build()
        val ran =
            graph.runBatched(world, 1f) { batch, runOne ->
                batch.forEach(runOne)
            }
        assertEquals(listOf("move", "clamp"), ran)
        assertEquals(0.5f, world.get<QPosition>(entity)?.x)
    }

    @Test
    public fun readReadDoesNotConflict() {
        val graph =
            SystemGraph
                .builder()
                .add("a", reads = setOf(QPosition::class)) { _, _ -> }
                .add("b", reads = setOf(QPosition::class)) { _, _ -> }
                .build()
        assertTrue(graph.conflictReport().isEmpty())
        assertEquals(1, graph.parallelBatches().size)
        assertFalse(graph.executionOrder().isEmpty())
    }
}

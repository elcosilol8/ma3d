package dev.ma3d.ecs

import dev.ma3d.math.Fixed32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Wave8QueryJobsTest {
    private data class Position(
        val x: Fixed32,
    ) : Component

    private data class Velocity(
        val x: Fixed32,
    ) : Component

    private data class Frozen(
        val until: Long,
    ) : Component

    private fun worldWith(count: Int): ColumnWorld {
        val world = ColumnWorld()
        repeat(count) { index ->
            val entity = world.createEntity()
            world.set(entity, Position(Fixed32.ofInt(index)))
            if (index % 2 == 0) world.set(entity, Velocity(Fixed32.ONE))
            if (index % 5 == 0) world.set(entity, Frozen(100L))
        }
        return world
    }

    @Test fun `query filters required excluded and changed`() {
        val world = worldWith(20)
        assertEquals(20, world.query(EcsQuery.of<Position>()).size)
        assertEquals(10, world.query(EcsQuery.of2<Position, Velocity>()).size)
        val moving =
            world.query(
                EcsQuery(listOf(Position::class, Velocity::class), excluded = listOf(Frozen::class)),
            )
        assertTrue(moving.none { it % 5 == 0 })
        assertEquals(moving.sorted(), moving)
        world.advanceTick()
        val entity = Entity(3, 0)
        world.set(entity, Position(Fixed32.ofInt(99)))
        val changed = world.query(EcsQuery(listOf(Position::class), changedSinceTick = 0L))
        assertEquals(listOf(3), changed)
        assertTrue(EcsQuery.of2<Position, Velocity>().describe().contains("Position"))
    }

    @Test fun `column store keeps sorted order under random inserts`() {
        val world = ColumnWorld()
        val entities = List(50) { world.createEntity() }
        for (entity in entities.shuffled(kotlin.random.Random(1))) {
            world.set(entity, Position(Fixed32.ofInt(entity.index)))
        }
        assertEquals((0 until 50).toList(), world.column<Position>().entityIndices())
        assertTrue(world.destroyEntity(entities[10]))
        assertTrue(world.get<Position>(entities[10]) == null)
        assertEquals(49, world.entityCount)
    }

    @Test fun `command buffer applies in order and resolves spawns`() {
        val world = worldWith(3)
        val buffer = EcsCommandBuffer()
        val placeholder = buffer.spawn(Position(Fixed32.ofInt(7)), Velocity(Fixed32.ONE))
        buffer.despawn(Entity(0, 0))
        buffer.insert(Entity(1, 0), Frozen(5L))
        buffer.insert(Entity(999, 0), Frozen(5L))
        val result = buffer.apply(world)
        val spawned = result.resolve(placeholder)!!
        assertEquals(Fixed32.ofInt(7), world.get<Position>(spawned)!!.x)
        assertTrue(world.get<Frozen>(Entity(1, 0)) != null)
        assertEquals(1, result.skipped)
        assertTrue(buffer.isEmpty)
    }

    @Test fun `scheduler batches conflict free jobs deterministically`() {
        val scheduler = EcsJobScheduler()
        scheduler.add(EcsJob("physics", setOf(Velocity::class), setOf(Position::class)) { _, _ -> })
        scheduler.add(EcsJob("ai", setOf(Position::class), setOf(Velocity::class)) { _, _ -> })
        scheduler.add(EcsJob("audio", emptySet(), setOf(Frozen::class)) { _, _ -> })
        scheduler.add(
            EcsJob("renderPrep", setOf(Position::class), emptySet()) { _, _ -> },
            after = listOf("physics"),
        )
        val batches = scheduler.batches()
        val flat = batches.flatten().map { it.name }
        assertEquals(4, flat.size)
        assertTrue(flat.indexOf("physics") < flat.indexOf("renderPrep"))
        for (batch in batches) {
            for (a in batch) {
                for (b in batch) {
                    if (a !== b) assertTrue(!a.conflictsWith(b), "${a.name} vs ${b.name}")
                }
            }
        }
        assertEquals(scheduler.batches().map { b -> b.map { it.name } }, batches.map { b -> b.map { it.name } })
        val report = scheduler.runAll(worldWith(5))
        assertEquals(4, report.jobsRun)
    }

    @Test fun `scheduler rejects cycles`() {
        val scheduler = EcsJobScheduler()
        scheduler.add(EcsJob("a", emptySet(), emptySet()) { _, _ -> }, after = listOf("b"))
        scheduler.add(EcsJob("b", emptySet(), emptySet()) { _, _ -> }, after = listOf("a"))
        assertFailsWith<IllegalArgumentException> { scheduler.order() }
    }

    @Test fun `hierarchy resolves world positions and descendants`() {
        val world = ColumnWorld()
        val root = world.createEntity()
        val child = world.createEntity()
        val grandchild = world.createEntity()
        world.set(root, DetLocalPosition(Fixed32.ofInt(10), Fixed32.ZERO))
        world.set(child, DetParent(root.index))
        world.set(child, DetLocalPosition(Fixed32.ofInt(2), Fixed32.ONE))
        world.set(grandchild, DetParent(child.index))
        world.set(grandchild, DetLocalPosition(Fixed32.ZERO, Fixed32.ofInt(3)))
        val resolved = DetHierarchy.resolveWorldPositions(world)
        assertEquals(Fixed32.ofInt(12), resolved[grandchild.index]!!.x)
        assertEquals(Fixed32.ofInt(4), resolved[grandchild.index]!!.y)
        assertEquals(listOf(child.index, grandchild.index), DetHierarchy.descendantsOf(world, root.index))
        assertEquals(2, DetHierarchy.depthOf(world, grandchild.index))
    }

    @Test fun `partition and structure hash are stable`() {
        val world = worldWith(10)
        val parts = world.partition(world.query(EcsQuery.of<Position>()), 3)
        assertEquals((0 until 10).toList(), parts.flatten())
        val hashA = world.structureHash { index, _ -> index.toLong() }
        val hashB = worldWith(10).structureHash { index, _ -> index.toLong() }
        assertEquals(hashA, hashB)
        assertTrue(world.maskOf(Entity(0, 0)) != 0L)
    }
}

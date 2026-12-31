package dev.ma3d.ecs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class ArchetypeTest {
    public data class Position(
        public val x: Float,
        public val y: Float,
    ) : Component

    public data class Velocity(
        public val x: Float,
        public val y: Float,
    ) : Component

    public data class Health(
        public val value: Int,
    ) : Component

    @Test
    public fun entitiesShareArchetypesAndMoveOnSet() {
        val world = ArchetypeWorld()
        val a = world.createEntity(listOf(Position(0f, 0f), Velocity(1f, 0f)))
        val b = world.createEntity(listOf(Position(2f, 0f), Velocity(0f, 1f)))
        val c = world.createEntity(listOf(Position(4f, 0f)))
        assertEquals(2, world.archetypeCount)
        assertEquals(3, world.count(Position::class))
        world.set(c, Health(10))
        assertEquals(10, world.get<Health>(c)?.value)
        assertEquals(Position(2f, 0f), world.get<Position>(b))
        assertTrue(world.remove(c, Health::class))
        assertFalse(world.remove(c, Health::class))
        assertTrue(world.isAlive(a))
    }

    @Test
    public fun destroySwapsLastRowAndKeepsOthersReadable() {
        val world = ArchetypeWorld()
        val entities = (0 until 10).map { world.createEntity(listOf(Position(it.toFloat(), 0f))) }
        assertTrue(world.destroyEntity(entities[3]))
        assertEquals(9, world.entityCount)
        assertEquals(Position(9f, 0f), world.get<Position>(entities[9]))
        var sum = 0f
        world.forEach<Position> { _, position -> sum += position.x }
        assertEquals(42f, sum)
    }

    @Test
    public fun changeTicksTrackWrites() {
        val world = ArchetypeWorld()
        val a = world.createEntity(listOf(Position(0f, 0f)))
        world.advanceTick()
        val b = world.createEntity(listOf(Position(1f, 0f)))
        assertEquals(listOf(b), world.changedSince(Position::class, sinceTick = 0L))
        world.advanceTick()
        world.set(a, Position(5f, 0f))
        assertEquals(listOf(a, b), world.changedSince(Position::class, sinceTick = 0L))
        assertEquals(2L, world.changedAt(a, Position::class))
    }

    @Test
    public fun stressTwentyThousandEntitiesIterateDeterministically() {
        val world = ArchetypeWorld()
        repeat(20_000) { i ->
            world.createEntity(listOf(Position(i.toFloat(), 0f), Velocity(1f, 0f)))
        }
        var checksum = 0L
        world.forEach<Position> { entity, position ->
            checksum += entity.index + position.x.toLong()
        }
        assertEquals(20_000, world.entityCount)
        assertEquals(1, world.archetypeCount)
        assertTrue(checksum > 0L)
    }
}

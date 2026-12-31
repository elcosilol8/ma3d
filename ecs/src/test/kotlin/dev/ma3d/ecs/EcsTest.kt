package dev.ma3d.ecs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

data class Health(
    val value: Int,
) : Component

data class Name(
    val value: String,
) : Component

class EcsTest {
    @Test fun `create set get remove destroy`() {
        val world = World()
        val e = world.createEntity()
        assertTrue(world.isAlive(e))
        world.set(e, Health(10))
        assertEquals(10, world.get<Health>(e)?.value)
        assertTrue(world.has<Health>(e))
        assertEquals(10, world.remove<Health>(e)?.value)
        assertNull(world.get<Health>(e))
        assertTrue(world.destroyEntity(e))
        assertFalse(world.destroyEntity(e))
        assertFalse(world.isAlive(e))
    }

    @Test fun `iteration is ascending regardless of insertion order`() {
        val world = World()
        val entities = List(5) { world.createEntity() }
        for (e in entities.reversed()) {
            world.set(e, Health(e.index))
        }
        val seen = mutableListOf<Int>()
        world.forEach<Health> { entity, _ -> seen.add(entity.index) }
        assertEquals(listOf(0, 1, 2, 3, 4), seen)
    }

    @Test fun `query2 requires both components`() {
        val world = World()
        val a = world.createEntity()
        val b = world.createEntity()
        world.set(a, Health(1))
        world.set(a, Name("a"))
        world.set(b, Health(2))
        val seen = mutableListOf<String>()
        world.query2<Health, Name> { _, _, name -> seen.add(name.value) }
        assertEquals(listOf("a"), seen)
        assertEquals(2, world.count<Health>())
        assertEquals(1, world.count<Name>())
    }

    @Test fun `destroy removes components and dead set is rejected`() {
        val world = World()
        val e = world.createEntity()
        world.set(e, Health(3))
        world.destroyEntity(e)
        assertEquals(0, world.count<Health>())
        assertFailsWith<IllegalArgumentException> { world.set(e, Health(1)) }
    }

    @Test fun `clear resets world`() {
        val world = World()
        repeat(3) { world.createEntity() }
        world.clear()
        assertEquals(0, world.entityCount)
        assertEquals(0, world.createEntity().index)
    }
}

package dev.ma3d.ecs

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class StructuralBufferTest {
    @Test
    public fun playbackSpawnsSetsAndReports() {
        val world = World()
        val existing = world.createEntity()
        val buffer = StructuralBuffer()
        val spawned = buffer.spawnWith(QPosition(1f, 2f))
        buffer.setOnSpawned(spawned, QHealth(5, 5))
        buffer.set(existing, QVelocity(1f, 0f))
        buffer.barrier("after-spawn")
        buffer.destroy(existing)
        val report = buffer.playback(world)
        assertEquals(1, report.spawned.size)
        assertEquals(1, report.destroyed)
        // The set on `existing` is coalesced away by its later destroy.
        assertEquals(1, report.componentsSet)
        assertEquals(0, report.dropped)
        assertEquals(listOf("start" to 2, "after-spawn" to 1), report.segments)
        val entity = report.spawned.getValue(spawned)
        assertEquals(QPosition(1f, 2f), world.get<QPosition>(entity))
        assertEquals(QHealth(5, 5), world.get<QHealth>(entity))
        assertFalse(world.isAlive(existing))
        assertTrue(buffer.isEmpty)
    }

    @Test
    public fun coalescingKeepsLastSetAndCancelsRemove() {
        val world = World()
        val entity = world.createEntity()
        world.set(entity, QHealth(1, 10))
        val buffer = StructuralBuffer()
        buffer.set(entity, QHealth(2, 10))
        buffer.set(entity, QHealth(3, 10))
        buffer.set(entity, QVelocity(1f, 1f))
        buffer.remove<QVelocity>(entity)
        assertEquals(mapOf("set" to 1), buffer.describe())
        val report = buffer.playback(world)
        assertEquals(1, report.componentsSet)
        assertEquals(QHealth(3, 10), world.get<QHealth>(entity))
        assertNull(world.get<QVelocity>(entity))
    }

    @Test
    public fun destroyDropsEarlierOpsAndDeadTargetsCount() {
        val world = World()
        val entity = world.createEntity()
        val buffer = StructuralBuffer()
        buffer.set(entity, QHealth(1, 1))
        buffer.destroy(entity)
        buffer.destroy(entity)
        buffer.set(entity, QVelocity(0f, 0f))
        val report = buffer.playback(world)
        assertEquals(1, report.destroyed)
        assertEquals(0, report.componentsSet)
        assertEquals(1, report.dropped)
        assertFalse(world.isAlive(entity))
    }

    @Test
    public fun removeExistingComponent() {
        val world = World()
        val entity = world.createEntity()
        world.set(entity, QFrozen)
        val buffer = StructuralBuffer()
        buffer.remove<QFrozen>(entity)
        val report = buffer.playback(world)
        assertEquals(1, report.componentsRemoved)
        assertFalse(world.has<QFrozen>(entity))
    }
}

public class WorldBinaryTest {
    private fun serializer(): WorldBinarySerializer {
        val serializer = WorldBinarySerializer()
        serializer.register<QPosition>(
            "position",
            encoder = { position ->
                val bytes = ByteArray(8)
                val x = position.x.toRawBits()
                val y = position.y.toRawBits()
                for (i in 0 until 4) {
                    bytes[i] = ((x ushr (i * 8)) and 0xFF).toByte()
                    bytes[4 + i] = ((y ushr (i * 8)) and 0xFF).toByte()
                }
                bytes
            },
            decoder = { bytes ->
                fun readFloat(offset: Int): Float {
                    var bits = 0
                    for (i in 0 until 4) bits = bits or ((bytes[offset + i].toInt() and 0xFF) shl (i * 8))
                    return Float.fromBits(bits)
                }
                QPosition(readFloat(0), readFloat(4))
            },
        )
        serializer.register<QHealth>(
            "health",
            encoder = { health -> byteArrayOf(health.current.toByte(), health.max.toByte()) },
            decoder = { bytes -> QHealth(bytes[0].toInt(), bytes[1].toInt()) },
        )
        return serializer
    }

    private fun world(): World {
        val world = World()
        val a = world.createEntity()
        world.set(a, QPosition(1.5f, -2.5f))
        world.set(a, QHealth(7, 10))
        val gap = world.createEntity()
        world.destroyEntity(gap)
        val c = world.createEntity()
        world.set(c, QPosition(0f, 0f))
        return world
    }

    @Test
    public fun binaryRoundTripPreservesIndicesAndComponents() {
        val serializer = serializer()
        val original = world()
        val bytes = serializer.encodeWorld(original)
        val restored = serializer.decodeWorld(bytes)
        assertEquals(listOf(0, 2), restored.entities().map { it.index })
        assertEquals(QPosition(1.5f, -2.5f), restored.get<QPosition>(restored.entities()[0]))
        assertEquals(QHealth(7, 10), restored.get<QHealth>(restored.entities()[0]))
        assertEquals(QPosition(0f, 0f), restored.get<QPosition>(restored.entities()[1]))
        assertContentEquals(bytes, serializer.encodeWorld(restored))
    }

    @Test
    public fun encodingIsCanonicalAndHashStable() {
        val serializer = serializer()
        val first = serializer.capture(world())
        val second = serializer.capture(world())
        assertContentEquals(first.encode(), second.encode())
        assertEquals(first.stateHash(), second.stateHash())
        assertEquals(2, first.entityCount)
        assertEquals(3, first.componentCount)
    }

    @Test
    public fun corruptionIsDetected() {
        val serializer = serializer()
        val bytes = serializer.encodeWorld(world())
        val corrupt = bytes.copyOf()
        corrupt[10] = (corrupt[10].toInt() xor 0xFF).toByte()
        assertFailsWith<WorldBinaryException> { WorldSnapshot.decode(corrupt) }
        assertFailsWith<WorldBinaryException> { WorldSnapshot.decode(byteArrayOf(1, 2)) }
    }

    @Test
    public fun deltaAppliesToReachTarget() {
        val serializer = serializer()
        val before = world()
        val base = serializer.capture(before)
        val entities = before.entities()
        before.set(entities[0], QHealth(6, 10))
        before.remove<QHealth>(entities[0])
        before.set(entities[0], QHealth(4, 10))
        before.destroyEntity(entities[1])
        val spawned = before.createEntity()
        before.set(spawned, QPosition(9f, 9f))
        val target = serializer.capture(before)
        val delta = WorldDelta.between(base, target)
        assertFalse(delta.isEmpty)
        assertEquals(listOf(2), delta.destroyed)
        assertTrue(delta.spawned.containsKey(spawned.index))
        assertTrue(delta.estimatedBytes() > 0)
        val applied = delta.applyTo(base)
        assertContentEquals(target.encode(), applied.encode())
        assertTrue(WorldDelta.between(target, target).isEmpty)
    }

    @Test
    public fun unknownTypeNameFailsRestore() {
        val snapshot = WorldSnapshot(mapOf(0 to mapOf("mystery" to byteArrayOf(1))))
        assertFailsWith<WorldBinaryException> { serializer().restore(snapshot) }
    }
}

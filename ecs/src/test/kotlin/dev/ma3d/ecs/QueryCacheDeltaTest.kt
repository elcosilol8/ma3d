package dev.ma3d.ecs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private data class Pos(
    val x: Int,
) : Component

private data class Vel(
    val x: Int,
) : Component

private data class Tag(
    val name: String,
) : Component

class QueryCacheDeltaTest {
    @Test fun `registry assigns stable ids and masks`() {
        val registry = ComponentRegistry()
        assertEquals(0, registry.register<Pos>())
        assertEquals(1, registry.register<Vel>())
        assertEquals(0, registry.register<Pos>())
        val mask = registry.maskOf(listOf(Pos::class, Vel::class))
        assertEquals(0b11L, mask)
        assertEquals(listOf(Pos::class, Vel::class), registry.typesInMask(mask))
        assertTrue(registry.describeMask(mask).contains("Pos"))
        assertEquals("<empty>", registry.describeMask(0L))
        assertFailsWith<IllegalArgumentException> { registry.idOf(Tag::class) }
    }

    @Test fun `mask query matching rules`() {
        val query = MaskQuery(allMask = 0b001, anyMask = 0b110, noneMask = 0b1000)
        assertTrue(query.matches(0b011))
        assertTrue(query.matches(0b101))
        assertFalse(query.matches(0b001))
        assertFalse(query.matches(0b1011))
        assertTrue(MaskQuery().isUnconstrained())
    }

    @Test fun `cached queries survive value writes and invalidate on structure`() {
        val world = VersionedArchetypeWorld()
        val a = world.createEntity(Pos(1), Vel(1))
        val b = world.createEntity(Pos(2))
        val c = world.createEntity(Pos(3), Vel(3), Tag("c"))
        val spec =
            QuerySpec
                .builder()
                .with<Pos>()
                .with<Vel>()
                .build()
        assertEquals(listOf(a, c), world.query(spec))
        assertEquals(listOf(a, c), world.query(spec))
        val statsAfterWarm = world.cacheStats()
        assertTrue(statsAfterWarm.hits >= 1)
        // Value write: membership unchanged, cache stays valid.
        world.advanceTick()
        world.setValue(a, Pos(10))
        assertEquals(listOf(a, c), world.query(spec))
        assertTrue(world.cacheStats().hits > statsAfterWarm.hits)
        // Structural change: b gains Vel and joins the result.
        world.set(b, Vel(2))
        assertEquals(listOf(a, b, c), world.query(spec))
        world.remove<Vel>(a)
        assertEquals(listOf(b, c), world.query(spec))
        world.destroyEntity(c)
        assertEquals(listOf(b), world.query(spec))
    }

    @Test fun `change detection by tick`() {
        val world = VersionedArchetypeWorld()
        val a = world.createEntity(Pos(1))
        val b = world.createEntity(Pos(2))
        world.advanceTick()
        world.setValue(a, Pos(5))
        assertEquals(listOf(a), world.changedSince<Pos>(0L))
        world.advanceTick()
        world.setValue(b, Pos(6))
        assertEquals(listOf(b), world.changedSince<Pos>(1L))
        val query = MaskQuery(allMask = world.registry.maskOf(listOf(Pos::class)))
        assertEquals(listOf(b), world.queryChanged(query, listOf(Pos::class), 1L))
        assertEquals(emptyList(), world.queryChanged(query, listOf(Pos::class), 2L))
        assertEquals(1, world.changeCounts(listOf(Pos::class), 1L)[Pos::class])
    }

    @Test fun `signature census describes archetypes`() {
        val world = VersionedArchetypeWorld()
        repeat(3) { world.createEntity(Pos(it)) }
        repeat(2) { world.createEntity(Pos(it), Vel(it)) }
        val census = world.signatureCensus()
        assertEquals(2, census.size)
        assertEquals(setOf(2, 3), census.values.toSet())
        assertEquals(2, world.describeCensus().size)
    }

    @Test fun `query cache evicts least recently used`() {
        val cache = QueryCache(capacity = 2)
        val e = Entity(0)
        cache.put(MaskQuery(allMask = 1), 0L, listOf(e))
        cache.put(MaskQuery(allMask = 2), 0L, listOf(e))
        assertEquals(listOf(e), cache.get(MaskQuery(allMask = 1), 0L))
        cache.put(MaskQuery(allMask = 4), 0L, listOf(e))
        assertEquals(null, cache.get(MaskQuery(allMask = 2), 0L))
        assertEquals(listOf(e), cache.get(MaskQuery(allMask = 1), 0L))
        assertEquals(null, cache.get(MaskQuery(allMask = 1), 99L))
        assertTrue(cache.stats().evictions >= 1)
    }

    private fun serializer(): WorldBinarySerializer {
        val serializer = WorldBinarySerializer()
        serializer.register<Pos>("pos", { byteArrayOf(it.x.toByte()) }, { Pos(it[0].toInt()) })
        serializer.register<Tag>(
            "tag",
            { it.name.encodeToByteArray() },
            { Tag(it.decodeToString()) },
        )
        return serializer
    }

    @Test fun `delta codec round trips spawn change remove destroy`() {
        val serializer = serializer()
        val world = World()
        val a = world.createEntity()
        world.set(a, Pos(1))
        world.set(a, Tag("hero"))
        val b = world.createEntity()
        world.set(b, Pos(2))
        val before = serializer.capture(world)
        world.set(a, Pos(9))
        world.remove<Tag>(a)
        world.destroyEntity(b)
        val c = world.createEntity()
        world.set(c, Pos(3))
        val after = serializer.capture(world)
        val delta = WorldDelta.between(before, after)
        val decoded = WorldDeltaCodec.decode(WorldDeltaCodec.encode(delta, 10L, 11L))
        assertEquals(10L, decoded.fromTick)
        assertEquals(11L, decoded.toTick)
        val restored = decoded.delta.applyTo(before)
        assertEquals(after.stateHash(), restored.stateHash())
        assertFailsWith<WorldBinaryException> {
            val bytes = WorldDeltaCodec.encode(delta, 0L, 1L)
            bytes[bytes.size - 5] = (bytes[bytes.size - 5] + 1).toByte()
            WorldDeltaCodec.decode(bytes)
        }
    }

    @Test fun `snapshotter sends full then delta against acked baseline`() {
        val serializer = serializer()
        val world = World()
        val entity = world.createEntity()
        world.set(entity, Pos(1))
        val snapshotter = DeltaSnapshotter(maxBaselineAgeTicks = 10L)
        val receiver = DeltaReceiver()
        snapshotter.recordSnapshot(1L, serializer.capture(world))
        val full = snapshotter.payloadFor(clientId = 7)
        assertTrue(full is SnapshotPayload.Full)
        assertTrue(receiver.apply(full) is DeltaReceiver.ApplyResult.Applied)
        assertTrue(snapshotter.acknowledge(7, 1L))
        world.set(entity, Pos(2))
        snapshotter.recordSnapshot(2L, serializer.capture(world))
        val delta = snapshotter.payloadFor(clientId = 7)
        assertTrue(delta is SnapshotPayload.Delta)
        assertEquals(1L, (delta as SnapshotPayload.Delta).baselineTick)
        assertTrue(receiver.apply(delta) is DeltaReceiver.ApplyResult.Applied)
        assertEquals(serializer.capture(world).stateHash(), receiver.stateHash())
        assertEquals(1L, snapshotter.fullSnapshotsSent)
        assertEquals(1L, snapshotter.deltasSent)
    }

    @Test fun `stale baseline and desync force full snapshot`() {
        val serializer = serializer()
        val world = World()
        val entity = world.createEntity()
        world.set(entity, Pos(1))
        val snapshotter = DeltaSnapshotter(maxBaselineAgeTicks = 2L)
        snapshotter.recordSnapshot(1L, serializer.capture(world))
        snapshotter.payloadFor(1)
        snapshotter.acknowledge(1, 1L)
        for (tick in 2L..5L) {
            world.set(entity, Pos(tick.toInt()))
            snapshotter.recordSnapshot(tick, serializer.capture(world))
        }
        assertTrue(snapshotter.payloadFor(1) is SnapshotPayload.Full)
        snapshotter.acknowledge(1, 5L)
        snapshotter.requestFullSnapshot(1)
        assertTrue(snapshotter.payloadFor(1) is SnapshotPayload.Full)
        // Receiver rejects a delta against the wrong baseline.
        val receiver = DeltaReceiver()
        val orphan =
            SnapshotPayload.Delta(
                9L,
                8L,
                WorldDeltaCodec.encode(
                    WorldDelta(emptyMap(), emptyList(), emptyMap()),
                    8L,
                    9L,
                ),
                0,
                0,
                0,
            )
        assertTrue(receiver.apply(orphan) is DeltaReceiver.ApplyResult.NeedsFullSnapshot)
        assertEquals(1L, receiver.rejectedDeltas)
    }
}

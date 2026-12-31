package dev.ma3d.ecs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ExpansionEcsTest {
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

    public data class Tag(
        public val name: String,
    ) : Component

    public data class Frozen(
        public val since: Long,
    ) : Component

    private fun sampleWorld(): World {
        val world = World()
        val a = world.createEntity()
        world.set(a, Position(0f, 0f))
        world.set(a, Velocity(1f, 0f))
        world.set(a, Health(10))
        val b = world.createEntity()
        world.set(b, Position(1f, 1f))
        world.set(b, Health(5))
        val c = world.createEntity()
        world.set(c, Position(2f, 2f))
        world.set(c, Velocity(0f, 1f))
        world.set(c, Frozen(0L))
        val d = world.createEntity()
        world.set(d, Tag("npc"))
        return world
    }

    @Test
    public fun querySpecFilters() {
        val world = sampleWorld()
        val moving =
            world.query(
                QuerySpec
                    .builder()
                    .with<Position>()
                    .with<Velocity>()
                    .build(),
            )
        assertEquals(listOf(0, 2), moving.map { it.index })
        val notFrozen =
            world.query(
                QuerySpec(
                    withAll = listOf(Position::class),
                    without = listOf(Frozen::class),
                ),
            )
        assertEquals(listOf(0, 1), notFrozen.map { it.index })
        val anyOf =
            world.query(
                QuerySpec(withAny = listOf(Health::class, Tag::class)),
            )
        assertEquals(listOf(0, 1, 3), anyOf.map { it.index })
        assertEquals(2, world.queryCount(QuerySpec.allOf(Health::class)))
        assertNotNull(world.queryFirst(QuerySpec.allOf(Tag::class)))
        assertTrue(world.queryAny(QuerySpec.allOf(Frozen::class)))
    }

    @Test
    public fun query3AndQuery4() {
        val world = sampleWorld()
        val seen = mutableListOf<Int>()
        world.query3<Position, Velocity, Health> { entity, _, _, health ->
            seen.add(entity.index)
            assertEquals(10, health.value)
        }
        assertEquals(listOf(0), seen)
        val pairs = world.query2List<Position, Health>()
        assertEquals(2, pairs.size)
    }

    @Test
    public fun cachedQueryInvalidates() {
        val world = sampleWorld()
        val cached = CachedQuery(world, QuerySpec.allOf(Position::class))
        assertEquals(3, cached.entities().size)
        assertEquals(1, cached.recomputeCount)
        cached.entities()
        assertEquals(1, cached.recomputeCount)
        val extra = world.createEntity()
        world.set(extra, Position(9f, 9f))
        assertEquals(4, cached.entities().size)
        assertEquals(2, cached.recomputeCount)
    }

    @Test
    public fun groupBySignature() {
        val world = sampleWorld()
        val known = listOf(Position::class, Velocity::class, Health::class)
        val groups = world.groupBySignature(known)
        assertTrue(groups.values.sumOf { it.size } == 4)
        val exact = world.queryExact(listOf(Position::class, Health::class), known)
        assertEquals(listOf(1), exact.map { it.index })
    }

    @Test
    public fun archetypeQueryAndEntities() {
        val world = ArchetypeWorld()
        val a = world.createEntity(listOf(Position(0f, 0f), Health(3)))
        val b = world.createEntity(listOf(Position(1f, 1f)))
        assertEquals(listOf(a, b), world.entities())
        assertTrue(world.has(a, Health::class))
        assertFalse(world.has(b, Health::class))
        val withHealth = world.query(QuerySpec.allOf(Health::class))
        assertEquals(listOf(a), withHealth)
    }

    @Test
    public fun schedulerOrdersByPhaseAndDependencies() {
        val order = mutableListOf<String>()
        val scheduler = SystemScheduler()
        scheduler.register("render", SystemPhase.PRESENTATION) { _, _ -> order.add("render") }
        scheduler.register("physics", SystemPhase.SIMULATION) { _, _ -> order.add("physics") }
        scheduler.register(
            "ai",
            SystemPhase.SIMULATION,
            dependencies = listOf("physics"),
        ) { _, _ -> order.add("ai") }
        scheduler.register("input", SystemPhase.INPUT) { _, _ -> order.add("input") }
        scheduler.run(World(), 0.016f)
        assertEquals(listOf("input", "physics", "ai", "render"), order)
        scheduler.setEnabled("ai", false)
        order.clear()
        scheduler.run(World(), 0.016f)
        assertEquals(listOf("input", "physics", "render"), order)
        assertTrue(scheduler.describe().contains("physics"))
    }

    @Test
    public fun schedulerRejectsCyclesAndUnknownDeps() {
        val scheduler = SystemScheduler()
        scheduler.register("a", dependencies = listOf("b")) { _, _ -> }
        scheduler.register("b", dependencies = listOf("a")) { _, _ -> }
        assertFailsWith<IllegalStateException> { scheduler.executionOrder() }
        val scheduler2 = SystemScheduler()
        scheduler2.register("x", dependencies = listOf("missing")) { _, _ -> }
        assertFailsWith<IllegalArgumentException> { scheduler2.executionOrder() }
    }

    @Test
    public fun fixedStepDriverAccumulates() {
        var simSteps = 0
        var presentations = 0
        val scheduler = SystemScheduler()
        scheduler.register("sim", SystemPhase.SIMULATION) { _, _ -> simSteps++ }
        scheduler.register("present", SystemPhase.PRESENTATION) { _, _ -> presentations++ }
        val driver = FixedStepDriver(scheduler, fixedDt = 1f / 60f, maxStepsPerFrame = 5)
        val world = World()
        assertEquals(1, driver.advance(world, 1f / 60f))
        assertEquals(0, driver.advance(world, 1f / 240f))
        assertEquals(3, driver.advance(world, 3f / 60f))
        assertEquals(4, simSteps)
        assertEquals(3, presentations)
        assertEquals(5, driver.advance(world, 1f))
        assertTrue(driver.droppedTime > 0f)
        assertTrue(driver.alpha in 0f..1f)
    }

    @Test
    public fun eventBusQueuedAndImmediate() {
        val bus = EventBus()
        val received = mutableListOf<String>()
        val subscription = bus.subscribe<String> { received.add(it) }
        bus.publish("a")
        bus.publish("b")
        assertEquals(2, bus.pendingCount())
        assertTrue(received.isEmpty())
        assertEquals(2, bus.dispatchQueued())
        assertEquals(listOf("a", "b"), received)
        bus.publishImmediate("c")
        assertEquals(listOf("a", "b", "c"), received)
        assertTrue(bus.unsubscribe(subscription))
        bus.publishImmediate("d")
        assertEquals(3, received.size)
    }

    @Test
    public fun eventBusHandlersCanPublishForNextBatch() {
        val bus = EventBus()
        val received = mutableListOf<Int>()
        bus.subscribe<Int> { value ->
            received.add(value)
            if (value < 3) bus.publish(value + 1)
        }
        bus.publish(1)
        bus.dispatchQueued()
        assertEquals(listOf(1), received)
        bus.dispatchQueued()
        assertEquals(listOf(1, 2), received)
        bus.dispatchQueued()
        bus.dispatchQueued()
        assertEquals(listOf(1, 2, 3), received)
    }

    @Test
    public fun eventChannelDoubleBuffer() {
        val channel = EventChannel<String>()
        channel.send("a")
        channel.swap()
        channel.send("b")
        assertEquals(listOf("a", "b"), channel.read())
        channel.swap()
        assertEquals(listOf("b"), channel.read())
        assertEquals(listOf("b"), channel.drain())
        assertTrue(channel.isEmpty())
    }

    @Test
    public fun lifecycleTrackerDiffs() {
        val world = World()
        val entity = world.createEntity()
        val tracker = LifecycleTracker(listOf(Position::class, Health::class))
        var events = tracker.poll(world)
        assertTrue(events.isEmpty())
        world.set(entity, Position(0f, 0f))
        events = tracker.poll(world)
        assertEquals(1, events.size)
        assertTrue(events.first() is ComponentEvent.Added)
        world.set(entity, Position(1f, 0f))
        events = tracker.poll(world)
        assertTrue(events.first() is ComponentEvent.Changed)
        world.remove<Position>(entity)
        events = tracker.poll(world)
        assertTrue(events.first() is ComponentEvent.Removed)
        world.set(entity, Health(5))
        tracker.poll(world)
        world.destroyEntity(entity)
        events = tracker.poll(world)
        assertTrue(events.any { it is ComponentEvent.Removed })
    }

    @Test
    public fun relationStoreQueries() {
        val world = World()
        val a = world.createEntity()
        val b = world.createEntity()
        val c = world.createEntity()
        val store = RelationStore()
        assertTrue(store.add("owns", a, b))
        assertFalse(store.add("owns", a, b))
        store.add("owns", a, c)
        store.add("targets", b, c)
        assertEquals(listOf(b, c), store.targetsOf("owns", a))
        assertEquals(listOf(a, b), store.sourcesOf("owns", c) + store.sourcesOf("targets", c))
        assertEquals(listOf("owns", "targets"), store.kinds())
        assertEquals(listOf(b, c), store.reachable("owns", a))
        assertEquals(2, store.removeAllFor(c))
        assertEquals(1, store.size)
    }

    @Test
    public fun hierarchyOperations() {
        val world = World()
        val root = world.createEntity()
        val childA = world.createEntity()
        val childB = world.createEntity()
        val grandchild = world.createEntity()
        val hierarchy = Hierarchy()
        assertTrue(hierarchy.setParent(childA, root))
        assertTrue(hierarchy.setParent(childB, root))
        assertTrue(hierarchy.setParent(grandchild, childA))
        assertFalse(hierarchy.setParent(root, grandchild))
        assertFalse(hierarchy.setParent(root, root))
        assertEquals(listOf(childA, childB), hierarchy.children(root))
        assertEquals(listOf(childA, grandchild, childB), hierarchy.descendants(root))
        assertEquals(2, hierarchy.depthOf(grandchild))
        assertEquals(root, hierarchy.rootOf(grandchild))
        assertEquals(childA, hierarchy.lowestCommonAncestor(grandchild, childA))
        assertEquals(root, hierarchy.lowestCommonAncestor(grandchild, childB))
        assertEquals(listOf(childB), hierarchy.siblings(childA))
        hierarchy.remove(childA, reparentChildren = true)
        assertEquals(root, hierarchy.parent(grandchild))
        assertTrue(hierarchy.isRoot(childA))
    }

    @Test
    public fun prefabsInstantiateWithOverridesAndInheritance() {
        val base =
            Prefab.of(
                "creature",
                { Position(0f, 0f) },
                { Health(10) },
            )
        val goblin = base.extend("goblin", { Tag("goblin") }, { Health(6) })
        val library = PrefabLibrary()
        library.register(base)
        library.register(goblin)
        val world = World()
        val entity =
            library.instantiate(
                world,
                "goblin",
                overrides = listOf(Position(5f, 5f)),
            )
        assertEquals(Position(5f, 5f), world.get<Position>(entity))
        assertEquals(Health(6), world.get<Health>(entity))
        assertEquals(Tag("goblin"), world.get<Tag>(entity))
        val many =
            library.instantiateMany(world, "creature", 3) { index ->
                listOf(Position(index.toFloat(), 0f))
            }
        assertEquals(3, many.size)
        assertEquals(Position(2f, 0f), world.get<Position>(many[2]))
    }

    @Test
    public fun commandBufferDefersStructuralChanges() {
        val world = sampleWorld()
        val buffer = CommandBuffer()
        val spawned = buffer.spawnWith(Position(7f, 7f), Health(3))
        buffer.destroy(Entity(3))
        buffer.set(Entity(0), Health(99))
        buffer.remove<Frozen>(Entity(2))
        // Nothing applied yet.
        assertEquals(4, world.entityCount)
        assertEquals(Health(10), world.get<Health>(Entity(0)))
        val mapping = buffer.playback(world)
        val newEntity = mapping.getValue(spawned)
        assertEquals(Position(7f, 7f), world.get<Position>(newEntity))
        assertFalse(world.isAlive(Entity(3)))
        assertEquals(Health(99), world.get<Health>(Entity(0)))
        assertNull(world.get<Frozen>(Entity(2)))
        assertTrue(buffer.isEmpty())
    }

    @Test
    public fun resourcesStore() {
        val resources = Resources()
        resources.insert("config")
        resources.insert(42)
        assertEquals("config", resources.get<String>())
        assertEquals(42, resources.get<Int>())
        assertEquals(0L, resources.changedAt(String::class))
        resources.advanceTick()
        resources.insert("updated")
        assertEquals(1L, resources.changedAt(String::class))
        assertEquals("updated", resources.getOrPut { "default" })
        assertEquals(42, resources.remove<Int>())
        assertNull(resources.get<Int>())
    }

    @Test
    public fun worldSerializationRoundTrip() {
        val serializer = WorldSerializer()
        serializer.register<Position>("position", { "${it.x},${it.y}" }) { data ->
            val parts = data.split(",")
            Position(parts[0].toFloat(), parts[1].toFloat())
        }
        serializer.register<Health>("health", { it.value.toString() }) {
            Health(it.toInt())
        }
        serializer.register<Tag>("tag", { it.name }) { Tag(it) }
        val world = World()
        val a = world.createEntity()
        world.set(a, Position(1.5f, -2f))
        world.set(a, Health(7))
        world.createEntity()
        val c = world.createEntity()
        world.set(c, Tag("hello\nworld"))
        val text = serializer.serialize(world)
        val restored = serializer.deserialize(text)
        assertEquals(3, restored.entityCount)
        assertEquals(Position(1.5f, -2f), restored.get<Position>(Entity(0)))
        assertEquals(Health(7), restored.get<Health>(Entity(0)))
        assertEquals(Tag("hello\nworld"), restored.get<Tag>(Entity(2)))
        assertEquals(text, serializer.serialize(restored))
        assertEquals(serializer.stateHash(world), serializer.stateHash(restored))
    }

    @Test
    public fun spatialIndexQueries() {
        val world = World()
        val entities =
            (0 until 10).map { index ->
                val entity = world.createEntity()
                world.set(entity, Position(index.toFloat(), 0f))
                entity
            }
        val index = SpatialIndex(cellSize = 2f)
        index.rebuild(world) { entity ->
            world.get<Position>(entity)?.let { Triple(it.x, it.y, 0f) }
        }
        assertEquals(10, index.size)
        val near = index.queryRadius(0f, 0f, 0f, 2.5f)
        assertEquals(listOf(0, 1, 2), near.map { it.first.index })
        assertEquals(entities[5], index.nearest(5.4f, 0f, 0f))
        index.update(entities[0], 100f, 0f, 0f)
        assertEquals(entities[1], index.nearest(0f, 0f, 0f))
        assertTrue(index.remove(entities[0]))
        assertEquals(9, index.size)
    }

    @Test
    public fun stressQueryDeterminism() {
        val world = World()
        repeat(2000) { index ->
            val entity = world.createEntity()
            world.set(entity, Position(index.toFloat(), 0f))
            if (index % 3 == 0) world.set(entity, Velocity(1f, 0f))
            if (index % 5 == 0) world.set(entity, Frozen(0L))
        }
        val spec =
            QuerySpec(
                withAll = listOf(Position::class, Velocity::class),
                without = listOf(Frozen::class),
            )
        val first = world.query(spec)
        val second = world.query(spec)
        assertEquals(first, second)
        assertEquals(first.sortedBy { it.index }, first)
        assertTrue(first.isNotEmpty())
    }
}

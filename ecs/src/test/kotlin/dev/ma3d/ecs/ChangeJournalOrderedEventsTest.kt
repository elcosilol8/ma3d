package dev.ma3d.ecs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private data class JournalPosition(
    val x: Float,
    val y: Float,
) : Component

private data class JournalHealth(
    val value: Int,
) : Component

public class ChangeJournalTest {
    @Test
    public fun journaledWorldTracksChanges() {
        val journaled = JournaledWorld()
        journaled.advanceTick(1)
        val a = journaled.createEntity()
        val b = journaled.createEntity()
        journaled.set(a, JournalPosition(0f, 0f))
        journaled.set(b, JournalPosition(1f, 1f))
        journaled.set(a, JournalHealth(10))

        journaled.advanceTick(2)
        journaled.set(a, JournalPosition(2f, 2f)) // changed, not added
        journaled.remove<JournalHealth>(a)
        journaled.destroyEntity(b)

        assertEquals(listOf(a), journaled.changedSince<JournalPosition>(sinceTick = 1L))
        assertEquals(listOf(a, b), journaled.changedSince<JournalPosition>(sinceTick = 0L))
        assertEquals(listOf(b), journaled.journal.destroyedSince(1L))
        assertEquals(listOf(a, b), journaled.journal.spawnedSince(0L))
        val kinds = journaled.journal.between(1L, 2L).map { it.kind }
        assertEquals(
            listOf(ChangeKind.COMPONENT_CHANGED, ChangeKind.COMPONENT_REMOVED, ChangeKind.DESTROYED),
            kinds,
        )
        val dirty = journaled.journal.dirtyComponents(sinceTick = 0L)
        assertEquals(2L, dirty[a to JournalPosition::class])
        assertEquals(2L, dirty[a to JournalHealth::class])
        val counts = journaled.journal.changeCountsByType(sinceTick = 0L)
        assertEquals(3, counts[JournalPosition::class])
        assertEquals(2, counts[JournalHealth::class])

        val dropped = journaled.journal.compact(throughTick = 1L)
        assertTrue(dropped > 0)
        assertEquals(2L, journaled.journal.oldestTick)
    }

    @Test
    public fun snapshotRingDeltaChain() {
        fun snapshotOf(vararg entries: Pair<Int, String>): WorldSnapshot =
            WorldSnapshot(
                entries.associate { (index, payload) ->
                    index to mapOf("data" to payload.encodeToByteArray())
                },
            )

        val ring = SnapshotRing(capacity = 3)
        val snapshots =
            listOf(
                snapshotOf(1 to "a"),
                snapshotOf(1 to "b", 2 to "x"),
                snapshotOf(1 to "b", 2 to "y"),
                snapshotOf(2 to "y", 3 to "z"),
                snapshotOf(2 to "y", 3 to "w"),
            )
        snapshots.forEachIndexed { tick, snapshot -> ring.store(tick.toLong(), snapshot) }
        assertEquals(listOf(2L, 3L, 4L), ring.ticks())
        assertNull(ring.snapshotAt(0L))
        for (tick in 2L..4L) {
            val restored = ring.snapshotAt(tick)!!
            assertEquals(snapshots[tick.toInt()].stateHash(), restored.stateHash())
            assertEquals(ring.stateHashAt(tick), restored.stateHash())
        }
        assertNull(ring.verifyChain())
        val (rollbackTick, rollback) = ring.snapshotAtOrBefore(3L)!!
        assertEquals(3L, rollbackTick)
        assertEquals(snapshots[3].stateHash(), rollback.stateHash())
        assertTrue(ring.estimatedBytes() > 0)
    }

    @Test
    public fun deltaValidatorCatchesWrongBase() {
        fun snapshotOf(vararg entries: Pair<Int, String>): WorldSnapshot =
            WorldSnapshot(
                entries.associate { (index, payload) ->
                    index to mapOf("data" to payload.encodeToByteArray())
                },
            )

        val base = snapshotOf(1 to "a", 2 to "b")
        val target = snapshotOf(1 to "a2", 3 to "c")
        val delta = WorldDelta.between(base, target)
        assertTrue(DeltaValidator.validate(base, delta, target.stateHash()).valid)

        val wrongBase = snapshotOf(9 to "z")
        val result = DeltaValidator.validate(wrongBase, delta)
        assertFalse(result.valid)
        assertTrue(result.problems.isNotEmpty())

        val badHash = DeltaValidator.validate(base, delta, expectedResultHash = 12345L)
        assertFalse(badHash.valid)
    }
}

public class OrderedEventsTest {
    @Test
    public fun sequencedLogAndCursor() {
        val log = SequencedEventLog<String>(source = 1)
        log.advanceTick(1)
        log.append("a")
        log.append("b")
        val cursor = EventCursor(log)
        assertTrue(cursor.hasPending())
        assertEquals(listOf("a", "b"), cursor.poll().map { it.event })
        assertFalse(cursor.hasPending())
        log.advanceTick(2)
        log.append("c")
        assertEquals(listOf("c"), cursor.peek().map { it.event })
        assertEquals(listOf("c"), cursor.poll().map { it.event })
        assertEquals(listOf("c"), log.between(1L, 2L).map { it.event })
        log.compact(throughTick = 1L)
        assertEquals(1, log.size)
    }

    @Test
    public fun mergeIsDeterministic() {
        val logA = SequencedEventLog<String>(source = 2)
        val logB = SequencedEventLog<String>(source = 1)
        logA.appendAt(1, "a1")
        logB.appendAt(1, "b1")
        logA.appendAt(2, "a2")
        logB.appendAt(1, "b2")
        val merged = SequencedEventLog.merge(listOf(logA, logB)).map { it.event }
        val mergedReverse = SequencedEventLog.merge(listOf(logB, logA)).map { it.event }
        assertEquals(listOf("b1", "b2", "a1", "a2"), merged)
        assertEquals(merged, mergedReverse)
    }

    @Test
    public fun priorityEventQueueOrder() {
        val queue = PriorityEventQueue<String>()
        queue.enqueue("low", priority = 1)
        queue.enqueue("high-a", priority = 10)
        queue.enqueue("mid", priority = 5)
        queue.enqueue("high-b", priority = 10)
        assertEquals(listOf("high-a", "high-b"), queue.drainUpTo(2))
        assertEquals(listOf("mid", "low"), queue.drain())
        assertTrue(queue.isEmpty)
    }

    @Test
    public fun relationGraphAnalytics() {
        val store = RelationStore()
        val e = List(6) { Entity(it) }
        // 0 -> 1 -> 3, 0 -> 2 -> 3, 3 -> 4 ; 5 isolated pair via owns.
        store.add("link", e[0], e[1])
        store.add("link", e[0], e[2])
        store.add("link", e[1], e[3])
        store.add("link", e[2], e[3])
        store.add("link", e[3], e[4])
        store.add("link", e[0], e[3]) // redundant
        store.add("owns", e[5], e[4])

        assertEquals(listOf(e[0], e[3]), RelationGraph.shortestPath(store, "link", e[0], e[3]))
        assertNull(RelationGraph.shortestPath(store, "link", e[4], e[0]))
        assertFalse(RelationGraph.hasCycle(store, "link"))
        val order = RelationGraph.topologicalOrder(store, "link")!!
        assertTrue(order.indexOf(e[0]) < order.indexOf(e[3]))
        assertTrue(order.indexOf(e[3]) < order.indexOf(e[4]))
        assertEquals(
            listOf(listOf(e[0], e[1], e[2], e[3], e[4])),
            RelationGraph.connectedComponents(store, "link"),
        )
        val redundant = RelationGraph.redundantEdges(store, "link")
        assertEquals(listOf(Relation("link", e[0], e[3])), redundant)
        val degrees = RelationGraph.degrees(store, "link")
        assertEquals(3 to 1, degrees[e[3]])

        store.add("link", e[4], e[0]) // close a cycle
        assertTrue(RelationGraph.hasCycle(store, "link"))
        assertNull(RelationGraph.topologicalOrder(store, "link"))
        val cycle = RelationGraph.findCycle(store, "link")!!
        assertEquals(cycle.first(), cycle.last())
        assertTrue(cycle.size >= 3)
    }

    @Test
    public fun worldDiagnosticsSummary() {
        val world = World()
        val a = world.createEntity()
        val b = world.createEntity()
        val c = world.createEntity()
        world.set(a, JournalPosition(0f, 0f))
        world.set(a, JournalHealth(5))
        world.set(b, JournalPosition(1f, 1f))
        val diagnostics = WorldDiagnostics.capture(world, listOf(JournalPosition::class, JournalHealth::class))
        assertEquals(3, diagnostics.entityCount)
        assertEquals(3, diagnostics.totalComponents)
        assertEquals(2, diagnostics.componentCounts[JournalPosition::class])
        assertEquals(1, diagnostics.componentCounts[JournalHealth::class])
        assertEquals(1.0, diagnostics.averageComponentsPerEntity())
        assertTrue(diagnostics.summaryLines().first().contains("entities=3"))
        assertTrue(world.isAlive(c))
    }
}

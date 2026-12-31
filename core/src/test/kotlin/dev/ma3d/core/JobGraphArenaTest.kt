package dev.ma3d.core

import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class JobGraphTest {
    private fun diamond(): JobGraph<Int> {
        val builder = JobGraph.builder<Int>()
        val a = builder.add("a") { 1 }
        val b = builder.add("b", listOf(a)) { 2 }
        val c = builder.add("c", listOf(a)) { 3 }
        builder.add("d", listOf(b, c)) { 4 }
        return builder.build()
    }

    @Test
    public fun levelsAndCriticalPath() {
        val graph = diamond()
        assertEquals(3, graph.levelCount)
        assertEquals(listOf(1, 2, 1), graph.nodesByLevel().map { it.size })
        assertEquals(3L, graph.criticalPathCost())
        assertEquals(3, graph.criticalPath().size)
        assertEquals(listOf(0, 1, 2), graph.ancestorsOf(3))
        assertEquals(listOf(1, 2, 3), graph.descendantsOf(0))
        assertEquals(4L, graph.totalCost())
    }

    @Test
    public fun cycleIsRejectedWithPath() {
        val builder = JobGraph.builder<Int>()
        builder.addWithId(0, "a", listOf(2)) { 0 }
        builder.addWithId(1, "b", listOf(0)) { 0 }
        builder.addWithId(2, "c", listOf(1)) { 0 }
        val failure = assertFailsWith<JobGraphException> { builder.build() }
        assertTrue(failure.message!!.contains("cycle"))
    }

    @Test
    public fun unknownAndDuplicateIdsRejected() {
        val unknown = JobGraph.builder<Int>()
        unknown.add("a", listOf(99)) { 0 }
        assertFailsWith<IllegalArgumentException> { unknown.build() }
        val duplicate = JobGraph.builder<Int>()
        duplicate.addWithId(0, "a") { 0 }
        duplicate.addWithId(0, "b") { 0 }
        assertFailsWith<IllegalArgumentException> { duplicate.build() }
    }

    @Test
    public fun sequentialOrderRespectsPriority() {
        val builder = JobGraph.builder<String>()
        builder.add("low", priority = 0) { "low" }
        builder.add("high", priority = 10) { "high" }
        builder.add("mid", priority = 5) { "mid" }
        val report = WorkStealingJobExecutor(1).runSequential(builder.build())
        assertEquals(listOf("high", "mid", "low"), report.executionOrder.map { report.result(it) })
        assertTrue(report.succeeded)
    }

    @Test
    public fun parallelResultsMatchSequential() {
        val builder = JobGraph.builder<Long>()
        val ids = mutableListOf<Int>()
        for (i in 0 until 60) {
            val deps = if (i >= 3) listOf(ids[i - 3]) else emptyList()
            val index = i
            ids.add(
                builder.add("job-$i", deps, priority = i % 5, costEstimate = (i % 7 + 1).toLong()) {
                    var acc = index.toLong()
                    repeat(200) { acc = acc * 31 + it }
                    acc
                },
            )
        }
        val graph = builder.build()
        val sequential = WorkStealingJobExecutor(1).runSequential(graph)
        repeat(5) {
            val parallel = WorkStealingJobExecutor(4).run(graph)
            assertEquals(sequential.results, parallel.results)
            assertTrue(parallel.succeeded)
            assertEquals(60, parallel.executedByWorker.sum())
        }
    }

    @Test
    public fun dependenciesRunBeforeDependentsInParallel() {
        val completionOrder = ConcurrentLinkedQueue<Int>()
        val builder = JobGraph.builder<Int>()
        val ids = mutableListOf<Int>()
        for (i in 0 until 40) {
            val deps = if (i > 0) listOf(ids[i - 1]) else emptyList()
            val index = i
            ids.add(
                builder.add("chain-$i", deps) {
                    completionOrder.add(index)
                    index
                },
            )
        }
        val report = WorkStealingJobExecutor(4).run(builder.build())
        assertTrue(report.succeeded)
        assertEquals((0 until 40).toList(), completionOrder.toList())
    }

    @Test
    public fun failureSkipsDependentsOnly() {
        val builder = JobGraph.builder<Int>()
        val a = builder.add("a") { throw IllegalStateException("boom") }
        val b = builder.add("b", listOf(a)) { 2 }
        val c = builder.add("c", listOf(b)) { 3 }
        val independent = builder.add("independent") { 4 }
        val graph = builder.build()
        for (workers in listOf(1, 4)) {
            val report = WorkStealingJobExecutor(workers).run(graph)
            assertFalse(report.succeeded)
            assertEquals(JobStatus.FAILED, report.statuses[a])
            assertEquals(listOf(b, c), report.skippedIds)
            assertEquals(4, report.result(independent))
            assertFailsWith<JobGraphException> { report.requireSuccess() }
        }
    }

    @Test
    public fun cancellationSkipsEverything() {
        val cancellation = JobCancellation()
        cancellation.cancel()
        val report = WorkStealingJobExecutor(4).run(diamond(), cancellation)
        assertFalse(report.succeeded)
        assertTrue(report.results.isEmpty())
    }

    @Test
    public fun makespanEstimateBounds() {
        val graph = diamond()
        assertEquals(4L, graph.estimateMakespan(1))
        assertEquals(3L, graph.estimateMakespan(2))
        assertEquals(3L, graph.estimateMakespan(16))
        assertFailsWith<IllegalArgumentException> { graph.estimateMakespan(0) }
    }

    @Test
    public fun emptyGraphRuns() {
        val graph = JobGraph.builder<Int>().build()
        val report = WorkStealingJobExecutor(4).run(graph)
        assertTrue(report.succeeded)
        assertEquals(0L, graph.criticalPathCost())
        assertEquals(emptyList(), graph.criticalPath())
    }
}

public class ArenaTest {
    @Test
    public fun objectArenaGenerationalHandles() {
        val arena = ObjectArena<String>()
        val first = arena.alloc("a")
        val second = arena.alloc("b")
        assertEquals("a", arena.require(first))
        assertEquals("a", arena.set(first, "A"))
        assertEquals(listOf("A", "b"), arena.toList())
        arena.reset()
        assertTrue(arena.isEmpty)
        assertNull(arena.get(first))
        assertFalse(arena.isValid(second))
        assertFailsWith<IllegalStateException> { arena.require(first) }
        val third = arena.alloc("c")
        assertEquals("c", arena.require(third))
        assertNull(arena.get(first))
    }

    @Test
    public fun byteArenaAlignmentAndCheckpoint() {
        val arena = ByteArena(64)
        val a = arena.alloc(3, alignment = 1)
        val b = arena.alloc(4, alignment = 8)
        assertEquals(0, a)
        assertEquals(8, b)
        arena.writeInt(b, 0x11223344)
        assertEquals(0x11223344, arena.readInt(b))
        arena.writeFloat(b, 2.5f)
        assertEquals(2.5f, arena.readFloat(b))
        val checkpoint = arena.checkpoint()
        arena.alloc(100)
        assertTrue(arena.capacity >= 112)
        arena.rewind(checkpoint)
        assertEquals(checkpoint, arena.used)
        assertTrue(arena.highWaterMark >= 112)
        arena.reset()
        assertEquals(0, arena.used)
    }

    @Test
    public fun doubleBufferedArenaKeepsPreviousFrame() {
        val arena = DoubleBufferedArena<Int>()
        arena.alloc(1)
        arena.alloc(2)
        arena.swap()
        assertEquals(listOf(1, 2), arena.previous.toList())
        arena.alloc(3)
        assertEquals(listOf(3), arena.current.toList())
        arena.swap()
        assertEquals(listOf(3), arena.previous.toList())
        assertTrue(arena.current.isEmpty)
    }

    @Test
    public fun freeListPoolReusesAndCounts() {
        var created = 0
        val pool =
            FreeListPool(
                factory = { StringBuilder().also { created++ } },
                onRelease = { it.setLength(0) },
                maxPooled = 2,
            )
        val first = pool.acquire()
        first.append("hello")
        pool.release(first)
        val second = pool.acquire()
        assertTrue(first === second)
        assertEquals(0, second.length)
        assertEquals(1, pool.createdCount)
        assertEquals(1, pool.reusedCount)
        pool.withItem { it.append("x") }
        assertEquals(1, pool.pooledCount)
        pool.prewarm(5)
        assertEquals(2, pool.pooledCount)
    }
}

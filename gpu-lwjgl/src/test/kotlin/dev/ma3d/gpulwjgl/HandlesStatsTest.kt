package dev.ma3d.gpulwjgl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class HandlesStatsTest {
    @Test
    public fun handleTableLifecycleWithFakeDeleter() {
        val deleted = mutableListOf<String>()
        val table = NativeHandleTable<String>("buffer")
        val a = table.create("a", "first") { deleted.add(it) }
        val b = table.create("b", "second") { deleted.add(it) }
        assertEquals(2, table.liveCount)
        assertTrue(table.isLive(a))
        assertEquals("a", table.get(a))

        table.destroy(a)
        assertEquals(listOf("a"), deleted)
        assertFalse(table.isLive(a))
        assertFailsWith<IllegalArgumentException> { table.get(a) }
        assertFailsWith<IllegalArgumentException> { table.destroy(a) }

        // Slot reuse bumps the generation: the old handle stays stale.
        val c = table.create("c", "third") { deleted.add(it) }
        assertEquals(a.index, c.index)
        assertTrue(c.generation > a.generation)
        assertFalse(table.isLive(a))
        assertTrue(table.isLive(c))

        assertEquals(listOf("buffer 'second'", "buffer 'third'"), table.leakReport())
        table.disposeAll()
        // Reverse creation order: c (newest) before b.
        assertEquals(listOf("a", "c", "b"), deleted)
        assertEquals(0, table.liveCount)
        assertEquals(3, table.totalCreated)
        assertEquals(3, table.totalDestroyed)
        table.disposeAll() // idempotent
        assertFailsWith<IllegalStateException> { table.create("d") { } }
    }

    @Test
    public fun disposeAllCollectsDeleterFailures() {
        val deleted = mutableListOf<String>()
        val table = NativeHandleTable<String>("texture")
        table.create("ok", "ok") { deleted.add(it) }
        table.create("bad", "bad") { throw RuntimeException("driver said no") }
        table.create("ok2", "ok2") { deleted.add(it) }
        val failure = assertFailsWith<IllegalStateException> { table.disposeAll() }
        assertEquals(1, failure.suppressed.size)
        // Everything else still got deleted despite the failure.
        assertEquals(setOf("ok", "ok2"), deleted.toSet())
        assertEquals(0, table.liveCount)
    }

    @Test
    public fun registryDisposesDependentsFirst() {
        val order = mutableListOf<String>()
        val registry = NativeResourceRegistry()
        registry.create(NativeResourceKind.BUFFER, "buffer", "vb") { order.add(it) }
        registry.create(NativeResourceKind.TEXTURE, "texture", "albedo") { order.add(it) }
        registry.create(NativeResourceKind.FRAMEBUFFER, "framebuffer", "fbo") { order.add(it) }
        registry.create(NativeResourceKind.PIPELINE, "pipeline", "pbr") { order.add(it) }
        registry.create(NativeResourceKind.SHADER, "shader", "vs") { order.add(it) }
        assertEquals(5, registry.totalLive)
        assertEquals(5, registry.leakReport().size)
        registry.disposeAll()
        assertEquals(
            listOf("framebuffer", "pipeline", "shader", "texture", "buffer"),
            order,
        )
        assertEquals(0, registry.totalLive)
        assertTrue(registry.leakReport().isEmpty())
    }

    @Test
    public fun nativeHandlePacking() {
        val handle = NativeHandle(42, 7)
        assertEquals(handle, NativeHandle.unpack(handle.pack()))
        assertTrue(handle.isValid)
        assertFalse(NativeHandle.INVALID.isValid)
    }

    @Test
    public fun frameStatsPercentiles() {
        val stats = FrameStats(capacity = 100)
        for (i in 1..100) {
            stats.record(FrameSample(frameIndex = i.toLong(), cpuNanos = i * 100_000L, drawCalls = i))
        }
        val summary = stats.summary(budgetMillis = 5.0)
        assertEquals(100, summary.sampleCount)
        assertEquals(5.05, summary.meanCpuMillis, 0.001)
        assertEquals(5.0, summary.p50CpuMillis, 0.001)
        assertEquals(9.5, summary.p95CpuMillis, 0.001)
        assertEquals(9.9, summary.p99CpuMillis, 0.001)
        assertEquals(10.0, summary.maxCpuMillis, 0.001)
        assertEquals(50, summary.framesOverBudget)
        assertEquals(100, summary.maxDrawCalls)
        assertTrue(summary.describe().contains("p95="))
    }

    @Test
    public fun frameStatsRingEvictsOldest() {
        val stats = FrameStats(capacity = 4)
        for (i in 0 until 10) {
            stats.record(FrameSample(frameIndex = i.toLong(), cpuNanos = 1_000_000))
        }
        assertEquals(4, stats.size)
        assertEquals(10, stats.totalRecorded)
        assertEquals(listOf(6L, 7L, 8L, 9L), stats.samples().map { it.frameIndex })
        assertEquals(9L, stats.last()?.frameIndex)
        stats.clear()
        assertEquals(0, stats.size)
        assertEquals(0, stats.summary().sampleCount)
    }

    @Test
    public fun frameTimerAccumulates() {
        var now = 1_000_000L
        val timer = FrameTimer { now }
        timer.begin()
        timer.onDraw(300, instanceCount = 2)
        timer.onDrawIndexed(900)
        timer.onDrawIndirect(3)
        timer.onDispatch()
        timer.onPipelineBind()
        timer.onTextureBind()
        timer.onUpload(4096)
        now += 8_000_000L
        val sample = timer.finish(frameIndex = 7)
        assertEquals(8.0, sample.cpuMillis, 0.001)
        assertEquals(1, sample.drawCalls)
        assertEquals(1, sample.indexedDrawCalls)
        assertEquals(3, sample.indirectDrawCalls)
        assertEquals(5, sample.totalDrawCalls)
        assertEquals(600, sample.verticesSubmitted)
        assertEquals(900, sample.indicesSubmitted)
        assertEquals(300, sample.trianglesSubmitted)
        assertFailsWith<IllegalStateException> { timer.finish(8) }
    }

    @Test
    public fun percentileEdgeCases() {
        val sorted = listOf(1.0, 2.0, 3.0, 4.0)
        assertEquals(1.0, FrameStats.percentile(sorted, 0.0))
        assertEquals(2.0, FrameStats.percentile(sorted, 50.0))
        assertEquals(4.0, FrameStats.percentile(sorted, 100.0))
        assertFailsWith<IllegalArgumentException> { FrameStats.percentile(emptyList(), 50.0) }
    }
}

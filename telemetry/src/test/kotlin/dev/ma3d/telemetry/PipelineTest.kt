package dev.ma3d.telemetry

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class PipelineTest {
    @Test
    public fun samplingIsStable() {
        assertEquals(Sampler.isSampled("user-1", 0.5), Sampler.isSampled("user-1", 0.5))
        assertTrue(!Sampler.isSampled("anyone", 0.0))
        assertTrue(Sampler.isSampled("anyone", 1.0))
        val sampled = (0 until 1000).count { Sampler.isSampled("user-$it", 0.1) }
        assertTrue(sampled in 50..180, "10% sample: $sampled")
    }

    @Test
    public fun piiScrubbing() {
        val scrubbed =
            PiiScrubber.scrubFields(
                mapOf(
                    "email" to "ana@example.com",
                    "note" to "contact ana@example.com from 192.168.1.10",
                    "level" to "forest",
                ),
            )
        assertEquals("[redacted]", scrubbed["email"])
        assertTrue(!scrubbed.getValue("note").contains("ana@example.com"))
        assertTrue(!scrubbed.getValue("note").contains("192.168"))
        assertEquals("forest", scrubbed["level"])
        assertTrue(PiiScrubber.containsPii("card 4111111111111111"))
    }

    @Test
    public fun batchUploaderFlow() {
        val uploader = BatchUploader(maxBatchSize = 3, maxBatchAgeTicks = 100)
        uploader.enqueue(TelemetryEvent("a", emptyMap()), nowTick = 0)
        assertTrue(!uploader.shouldFlush(nowTick = 50))
        assertTrue(uploader.shouldFlush(nowTick = 100))
        uploader.enqueue(TelemetryEvent("b", emptyMap()), nowTick = 100)
        uploader.enqueue(TelemetryEvent("c", emptyMap()), nowTick = 100)
        assertTrue(uploader.shouldFlush(nowTick = 100))
        val batch = uploader.takeBatch()
        assertEquals(3, batch.size)
        val backoff = uploader.reportResult(batch, success = false, nowTick = 110)
        assertTrue(backoff > 0)
        assertEquals(3, uploader.pendingCount)
        val retry = uploader.takeBatch()
        uploader.reportResult(retry, success = true, nowTick = 200)
        assertEquals(3L, uploader.uploadedCount)
        assertEquals(0, uploader.pendingCount)
    }

    @Test
    public fun sessionFunnelAndMetrics() {
        val session = TelemetrySession("s1", startTick = 0)
        session.recordEvent("level_start")
        session.recordEvent("level_start")
        session.reachFunnelStep("menu")
        session.reachFunnelStep("play")
        assertEquals(2, session.eventCount("level_start"))
        assertEquals(0.5, session.funnelProgress(listOf("menu", "play", "win", "share")), 1e-9)

        val histogram = HistogramMetric.frameTimeMillis()
        repeat(90) { histogram.record(10.0) }
        repeat(10) { histogram.record(40.0) }
        assertEquals(100L, histogram.sampleCount)
        assertTrue(histogram.percentile(0.95) >= 33.3)
        assertEquals(13.0, histogram.mean(), 0.01)

        val registry = MetricsRegistry()
        registry.increment("frames", mapOf("scene" to "menu"))
        registry.increment("frames", mapOf("scene" to "menu"))
        registry.setGauge("fps", 59.9)
        assertEquals(2L, registry.counterValue("frames", mapOf("scene" to "menu")))
        assertTrue(registry.exportPrometheus().contains("fps 59.9"))

        assertEquals(0.99, StabilityScore.crashFreeRate(1000, 10), 1e-9)
        val grouped =
            StabilityScore.groupCrashes(
                listOf(
                    CrashReport("index 5 out of bounds", emptyList(), "0.1"),
                    CrashReport("index 9 out of bounds", emptyList(), "0.1"),
                ),
            )
        assertEquals(1, grouped.size)
        assertEquals(2, grouped.values.first())
    }
}

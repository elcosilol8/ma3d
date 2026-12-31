package dev.ma3d.telemetry

import kotlin.test.Test
import kotlin.test.assertEquals

public class TelemetryTest {
    @Test
    public fun eventsDropWithoutConsent() {
        val telemetry = Telemetry()
        telemetry.record("session_start")
        assertEquals(0, telemetry.pendingCount)
        assertEquals(1, telemetry.droppedWithoutConsent)
    }

    @Test
    public fun eventsBufferAfterConsentAndDrainInOrder() {
        val telemetry = Telemetry(Consent.GRANTED)
        telemetry.record("a")
        telemetry.record("b", mapOf("k" to "v"))
        assertEquals(listOf("a", "b"), telemetry.drain().map { it.name })
        assertEquals(0, telemetry.pendingCount)
    }

    @Test
    public fun crashReportCapturesPreview() {
        val report = CrashReport.from(IllegalStateException("boom"), "0.1.0")
        assertEquals("boom", report.message)
        assertEquals("0.1.0", report.engineVersion)
    }
}

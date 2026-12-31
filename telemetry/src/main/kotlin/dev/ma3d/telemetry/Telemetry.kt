package dev.ma3d.telemetry

/** Consent state. Telemetry is off unless the user explicitly opts in. */
public enum class Consent { UNKNOWN, GRANTED, DENIED }

public data class TelemetryEvent(
    public val name: String,
    public val fields: Map<String, String>,
)

/**
 * Consent-gated event buffer. Nothing leaves the process here: a transport is
 * injected by the host app, and events recorded without consent are dropped.
 */
public class Telemetry(
    public var consent: Consent = Consent.UNKNOWN,
) {
    private val buffer = mutableListOf<TelemetryEvent>()

    public var droppedWithoutConsent: Int = 0
        private set

    public fun record(
        name: String,
        fields: Map<String, String> = emptyMap(),
    ) {
        require(name.isNotBlank()) { "event name must not be blank" }
        if (consent != Consent.GRANTED) {
            droppedWithoutConsent++
            return
        }
        buffer.add(TelemetryEvent(name, fields.toSortedMap()))
    }

    public fun drain(): List<TelemetryEvent> {
        val out = buffer.toList()
        buffer.clear()
        return out
    }

    public val pendingCount: Int get() = buffer.size
}

/** Crash report assembled locally; sending requires the same consent gate. */
public data class CrashReport(
    public val message: String,
    public val stackPreview: List<String>,
    public val engineVersion: String,
) {
    public companion object {
        public fun from(
            error: Throwable,
            engineVersion: String,
        ): CrashReport =
            CrashReport(
                message = error.message ?: error::class.simpleName ?: "unknown",
                stackPreview = error.stackTrace.take(8).map { it.toString() },
                engineVersion = engineVersion,
            )
    }
}

package dev.ma3d.telemetry

import kotlin.math.max
import kotlin.math.min

/** Deterministic sampling: keep a stable fraction of sessions/events by hash. */
public object Sampler {
    public fun hash01(key: String): Double {
        var hash = -3750763034362895579L
        for (byte in key.encodeToByteArray()) {
            hash = (hash xor (byte.toInt() and 0xFF).toLong()) * 1099511628211L
        }
        // SplitMix64 finalizer: FNV alone clusters for similar keys.
        hash = (hash xor (hash ushr 30)) * -4658895280553007687L
        hash = (hash xor (hash ushr 27)) * -7723592293110705685L
        hash = hash xor (hash ushr 31)
        return ((hash ushr 11) and ((1L shl 53) - 1)).toDouble() / (1L shl 53)
    }

    /** True when [key] falls in the sampled [rate] fraction (stable per key). */
    public fun isSampled(
        key: String,
        rate: Double,
    ): Boolean {
        require(rate in 0.0..1.0) { "rate must be in [0,1]" }
        return hash01(key) < rate
    }
}

/** PII scrubbing for event fields before they leave the process. */
public object PiiScrubber {
    private val emailPattern = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val ipv4Pattern = Regex("\\b\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\b")
    private val longNumberPattern = Regex("\\b\\d{13,19}\\b")
    private val sensitiveKeys =
        setOf(
            "email",
            "password",
            "token",
            "secret",
            "name",
            "address",
            "phone",
            "ip",
        )

    public fun scrubValue(value: String): String =
        value
            .replace(emailPattern, "[email]")
            .replace(ipv4Pattern, "[ip]")
            .replace(longNumberPattern, "[number]")

    public fun scrubFields(fields: Map<String, String>): Map<String, String> =
        fields.mapValues { (key, value) ->
            if (key.lowercase() in sensitiveKeys) "[redacted]" else scrubValue(value)
        }

    public fun containsPii(value: String): Boolean =
        emailPattern.containsMatchIn(value) ||
            ipv4Pattern.containsMatchIn(value) ||
            longNumberPattern.containsMatchIn(value)
}

/** Batching uploader model: size/time triggers, retry backoff, drop policy. */
public class BatchUploader(
    public val maxBatchSize: Int = 50,
    public val maxBatchAgeTicks: Long = 600L,
    public val maxQueueSize: Int = 1000,
) {
    private val queue = ArrayDeque<Pair<Long, TelemetryEvent>>()
    private var consecutiveFailures: Int = 0

    public var droppedCount: Long = 0
        private set
    public var uploadedCount: Long = 0
        private set
    public val pendingCount: Int get() = queue.size

    public fun enqueue(
        event: TelemetryEvent,
        nowTick: Long,
    ) {
        if (queue.size >= maxQueueSize) {
            queue.removeFirst()
            droppedCount++
        }
        queue.addLast(nowTick to event)
    }

    /** True when a batch should be flushed at [nowTick]. */
    public fun shouldFlush(nowTick: Long): Boolean {
        if (queue.isEmpty()) return false
        if (queue.size >= maxBatchSize) return true
        return nowTick - queue.first().first >= maxBatchAgeTicks
    }

    /** Takes the next batch (up to maxBatchSize) for upload. */
    public fun takeBatch(): List<TelemetryEvent> {
        val batch = mutableListOf<TelemetryEvent>()
        while (queue.isNotEmpty() && batch.size < maxBatchSize) {
            batch.add(queue.removeFirst().second)
        }
        return batch
    }

    /** Records an upload outcome; failures requeue at the front with backoff. */
    public fun reportResult(
        batch: List<TelemetryEvent>,
        success: Boolean,
        nowTick: Long,
    ): Long {
        if (success) {
            consecutiveFailures = 0
            uploadedCount += batch.size
            return 0L
        }
        consecutiveFailures++
        for (event in batch.reversed()) {
            queue.addFirst(nowTick to event)
        }
        while (queue.size > maxQueueSize) {
            queue.removeLast()
            droppedCount++
        }
        // Exponential backoff in ticks, capped.
        val backoff = min(1L shl min(consecutiveFailures, 10), 3600L)
        return backoff
    }
}

/** Session model: start/end, duration, event counts, funnel steps. */
public class TelemetrySession(
    public val sessionId: String,
    public val startTick: Long,
) {
    private val eventCounts = mutableMapOf<String, Int>()
    private val funnelStepsReached = mutableSetOf<String>()

    public var endTick: Long? = null
        private set

    public fun recordEvent(name: String) {
        eventCounts[name] = (eventCounts[name] ?: 0) + 1
    }

    public fun reachFunnelStep(step: String) {
        funnelStepsReached.add(step)
    }

    public fun end(tick: Long) {
        endTick = tick
    }

    public fun durationTicks(nowTick: Long): Long = (endTick ?: nowTick) - startTick

    public fun eventCount(name: String): Int = eventCounts[name] ?: 0

    public fun totalEvents(): Int = eventCounts.values.sum()

    /** Funnel conversion: fraction of [steps] reached in order. */
    public fun funnelProgress(steps: List<String>): Double {
        if (steps.isEmpty()) return 1.0
        var reached = 0
        for (step in steps) {
            if (step in funnelStepsReached) reached++ else break
        }
        return reached.toDouble() / steps.size
    }

    public fun summary(nowTick: Long): Map<String, String> =
        mapOf(
            "session_id" to sessionId,
            "duration_ticks" to durationTicks(nowTick).toString(),
            "total_events" to totalEvents().toString(),
            "distinct_events" to eventCounts.size.toString(),
        )
}

/** Histogram metric with fixed buckets (frame times, load times...). */
public class HistogramMetric(
    public val bucketBounds: DoubleArray,
) {
    init {
        require(bucketBounds.isNotEmpty()) { "need buckets" }
        require(bucketBounds.toList() == bucketBounds.sorted()) { "buckets must be sorted" }
    }

    private val counts = LongArray(bucketBounds.size + 1)
    private var sum: Double = 0.0

    public var sampleCount: Long = 0
        private set

    public fun record(value: Double) {
        var bucket = bucketBounds.size
        for (i in bucketBounds.indices) {
            if (value <= bucketBounds[i]) {
                bucket = i
                break
            }
        }
        counts[bucket]++
        sum += value
        sampleCount++
    }

    public fun bucketCounts(): LongArray = counts.copyOf()

    public fun mean(): Double = if (sampleCount == 0L) 0.0 else sum / sampleCount

    /** Approximate percentile from bucket counts (linear within bucket). */
    public fun percentile(p: Double): Double {
        if (sampleCount == 0L) return 0.0
        val target = p.coerceIn(0.0, 1.0) * sampleCount
        var cumulative = 0L
        for (i in counts.indices) {
            cumulative += counts[i]
            if (cumulative >= target) {
                return if (i < bucketBounds.size) bucketBounds[i] else bucketBounds.last() * 1.5
            }
        }
        return bucketBounds.last()
    }

    public companion object {
        public fun frameTimeMillis(): HistogramMetric = HistogramMetric(doubleArrayOf(4.0, 8.0, 12.0, 16.7, 25.0, 33.3, 50.0, 100.0))
    }
}

/** Counter/gauge registry with label support, Prometheus-style text export. */
public class MetricsRegistry {
    private val counters = mutableMapOf<String, Long>()
    private val gauges = mutableMapOf<String, Double>()

    private fun key(
        name: String,
        labels: Map<String, String>,
    ): String {
        if (labels.isEmpty()) return name
        val labelText = labels.toSortedMap().entries.joinToString(",") { "${it.key}=\"${it.value}\"" }
        return "$name{$labelText}"
    }

    public fun increment(
        name: String,
        labels: Map<String, String> = emptyMap(),
        by: Long = 1L,
    ) {
        val k = key(name, labels)
        counters[k] = (counters[k] ?: 0L) + by
    }

    public fun setGauge(
        name: String,
        value: Double,
        labels: Map<String, String> = emptyMap(),
    ) {
        gauges[key(name, labels)] = value
    }

    public fun counterValue(
        name: String,
        labels: Map<String, String> = emptyMap(),
    ): Long = counters[key(name, labels)] ?: 0L

    public fun gaugeValue(
        name: String,
        labels: Map<String, String> = emptyMap(),
    ): Double = gauges[key(name, labels)] ?: 0.0

    public fun exportPrometheus(): String {
        val builder = StringBuilder()
        for ((name, value) in counters.toSortedMap()) {
            builder.append("$name $value\n")
        }
        for ((name, value) in gauges.toSortedMap()) {
            builder.append("$name $value\n")
        }
        return builder.toString()
    }
}

/** Crash-free rate / stability score over sessions. */
public object StabilityScore {
    public fun crashFreeRate(
        totalSessions: Int,
        crashedSessions: Int,
    ): Double {
        if (totalSessions <= 0) return 1.0
        return max(0.0, 1.0 - crashedSessions.toDouble() / totalSessions)
    }

    /** Groups crash reports by normalized signature (message without numbers). */
    public fun groupCrashes(reports: List<CrashReport>): Map<String, Int> =
        reports
            .groupingBy { report ->
                report.message.replace(Regex("\\d+"), "#").take(80)
            }.eachCount()
}

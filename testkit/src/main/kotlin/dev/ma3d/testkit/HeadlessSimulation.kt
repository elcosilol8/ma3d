package dev.ma3d.testkit

import kotlin.math.abs

/*
 * Headless simulation testing: deterministic tick harness, input tapes,
 * invariant checking, fault injection and network-condition simulation.
 *
 * Emanuel's decisions make this first-class: determinism and replays are
 * guaranteed, multiplayer is first-class, and testing is a feature of the
 * engine, not an afterthought. Everything here is seed-deterministic so a
 * failing CI run reproduces exactly on a developer machine.
 */

/** One tick of recorded input: control values by control id. */
public data class InputFrame(
    public val tick: Long,
    public val values: Map<String, Float>,
) {
    public fun value(controlId: String): Float = values[controlId] ?: 0f

    public fun isPressed(controlId: String): Boolean = value(controlId) > 0.5f
}

/**
 * A recorded input tape: the replay format. Sparse (only ticks with input),
 * line-encoded so tapes diff cleanly in version control:
 * `tick control=value control=value`.
 */
public class InputTape(
    frames: List<InputFrame> = emptyList(),
) {
    private val byTick: Map<Long, InputFrame> = frames.associateBy { it.tick }

    public val frameCount: Int get() = byTick.size
    public val lastTick: Long get() = byTick.keys.maxOrNull() ?: -1L

    public fun frameAt(tick: Long): InputFrame = byTick[tick] ?: InputFrame(tick, emptyMap())

    public fun encode(): String =
        byTick.values.sortedBy { it.tick }.joinToString("\n") { frame ->
            val controls =
                frame.values.entries
                    .sortedBy { it.key }
                    .joinToString(" ") { (id, value) -> "$id=$value" }
            if (controls.isEmpty()) "${frame.tick}" else "${frame.tick} $controls"
        }

    /** Returns a tape with one frame replaced/added (regression bisection). */
    public fun withFrame(frame: InputFrame): InputTape = InputTape(byTick.values.filter { it.tick != frame.tick } + frame)

    /** Truncates the tape at [tick] (inclusive). */
    public fun truncatedTo(tick: Long): InputTape = InputTape(byTick.values.filter { it.tick <= tick })

    public companion object {
        public fun decode(text: String): InputTape {
            val frames = mutableListOf<InputFrame>()
            for (line in text.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val parts = trimmed.split(Regex("\\s+"))
                val tick =
                    parts[0].toLongOrNull()
                        ?: throw IllegalArgumentException("bad tape line: '$line'")
                val values = LinkedHashMap<String, Float>()
                for (part in parts.drop(1)) {
                    val separator = part.indexOf('=')
                    require(separator > 0) { "bad tape control: '$part'" }
                    values[part.substring(0, separator)] =
                        part.substring(separator + 1).toFloat()
                }
                frames += InputFrame(tick, values)
            }
            return InputTape(frames)
        }

        /** Builds a tape from a script: tick -> control values. */
        public fun scripted(script: Map<Long, Map<String, Float>>): InputTape =
            InputTape(script.map { (tick, values) -> InputFrame(tick, values) })
    }
}

/** Records input frames while a game/test runs, producing an [InputTape]. */
public class InputRecorder {
    private val frames = mutableListOf<InputFrame>()

    public fun record(frame: InputFrame) {
        if (frame.values.isNotEmpty()) {
            frames.removeAll { it.tick == frame.tick }
            frames += frame
        }
    }

    public fun tape(): InputTape = InputTape(frames.toList())

    public fun reset() {
        frames.clear()
    }
}

/** Result of a headless simulation run. */
public data class SimulationResult<S>(
    public val finalState: S,
    public val ticksRun: Long,
    public val stateHashes: List<Long>,
    public val invariantViolations: List<String>,
) {
    public val passed: Boolean get() = invariantViolations.isEmpty()

    /** First tick where two runs diverge, or null when identical. */
    public fun firstDivergenceFrom(other: SimulationResult<S>): Long? {
        val common = minOf(stateHashes.size, other.stateHashes.size)
        for (tick in 0 until common) {
            if (stateHashes[tick] != other.stateHashes[tick]) return tick.toLong()
        }
        return if (stateHashes.size != other.stateHashes.size) common.toLong() else null
    }
}

/**
 * Deterministic simulation harness: steps a pure state machine with tape
 * input, hashes state per tick (divergence detection for lockstep/replay),
 * and checks invariants every tick, collecting violations with tick numbers
 * instead of failing on the first one.
 */
public class HeadlessSimulation<S>(
    public val initialState: S,
    public val step: (state: S, input: InputFrame, tick: Long) -> S,
    public val hashState: (S) -> Long,
    public val invariants: List<Pair<String, (S) -> Boolean>> = emptyList(),
) {
    public fun run(
        tape: InputTape,
        ticks: Long,
    ): SimulationResult<S> {
        require(ticks >= 0L) { "ticks must not be negative" }
        var state = initialState
        val hashes = ArrayList<Long>()
        val violations = mutableListOf<String>()
        for (tick in 0 until ticks) {
            state = step(state, tape.frameAt(tick), tick)
            hashes += hashState(state)
            for ((name, invariant) in invariants) {
                if (!invariant(state)) {
                    violations += "tick $tick: invariant '$name' violated"
                }
            }
        }
        return SimulationResult(state, ticks, hashes, violations)
    }

    /**
     * Runs the same tape twice and asserts bit-identical hashes: the
     * determinism gate every gameplay system must pass.
     */
    public fun assertDeterministic(
        tape: InputTape,
        ticks: Long,
    ): SimulationResult<S> {
        val first = run(tape, ticks)
        val second = run(tape, ticks)
        val divergence = first.firstDivergenceFrom(second)
        check(divergence == null) {
            "simulation is not deterministic: runs diverge at tick $divergence"
        }
        check(first.passed) {
            "invariant violations: ${first.invariantViolations.take(5)}"
        }
        return first
    }
}

/** Faults injected into a message stream for multiplayer robustness tests. */
public enum class FaultKind {
    DROP,
    DUPLICATE,
    DELAY,
    REORDER,
    CORRUPT,
}

/** Deterministic fault injector driven by a seeded RNG. */
public class FaultInjector(
    seed: Long,
    public val dropRate: Double = 0.0,
    public val duplicateRate: Double = 0.0,
    public val corruptRate: Double = 0.0,
    public val maxDelayTicks: Int = 0,
) {
    private val rng = SeededRng(seed)
    private val delayed = mutableListOf<Pair<Long, ByteArray>>()

    public var droppedCount: Int = 0
        private set
    public var duplicatedCount: Int = 0
        private set
    public var corruptedCount: Int = 0
        private set

    init {
        require(dropRate in 0.0..1.0 && duplicateRate in 0.0..1.0 && corruptRate in 0.0..1.0) {
            "fault rates must be in [0, 1]"
        }
    }

    /**
     * Offers one message at [tick]; returns messages to deliver now (0, 1 or
     * 2 copies, possibly corrupted), holding delayed ones for later ticks.
     */
    public fun offer(
        message: ByteArray,
        tick: Long,
    ): List<ByteArray> {
        val deliverable = mutableListOf<ByteArray>()
        val ready = delayed.filter { it.first <= tick }
        delayed.removeAll(ready)
        deliverable += ready.map { it.second }

        if (rng.nextDouble() < dropRate) {
            droppedCount++
            return deliverable
        }
        var payload = message
        if (rng.nextDouble() < corruptRate && payload.isNotEmpty()) {
            payload = payload.copyOf()
            val index = rng.nextInt(payload.size)
            payload[index] = (payload[index].toInt() xor 0xFF).toByte()
            corruptedCount++
        }
        if (maxDelayTicks > 0 && rng.nextDouble() < 0.5) {
            val delay = 1 + rng.nextInt(maxDelayTicks)
            delayed += (tick + delay) to payload
            return deliverable
        }
        deliverable += payload
        if (rng.nextDouble() < duplicateRate) {
            deliverable += payload.copyOf()
            duplicatedCount++
        }
        return deliverable
    }

    /** Flushes delayed messages at end of test. */
    public fun drain(): List<ByteArray> {
        val remaining = delayed.sortedBy { it.first }.map { it.second }
        delayed.clear()
        return remaining
    }

    public val pendingCount: Int get() = delayed.size
}

/**
 * Network-condition simulator: latency, jitter and loss with a seeded RNG,
 * for testing rollback/prediction under realistic connections (the co-op
 * rollback in Emberfall is tested against these profiles).
 */
public data class NetworkProfile(
    public val name: String,
    public val baseLatencyMillis: Double,
    public val jitterMillis: Double,
    public val lossRate: Double,
    public val bandwidthKbps: Int = 10_000,
) {
    public companion object {
        public val LAN: NetworkProfile = NetworkProfile("lan", 2.0, 0.5, 0.0, 1_000_000)
        public val BROADBAND: NetworkProfile = NetworkProfile("broadband", 35.0, 5.0, 0.001, 50_000)
        public val WIFI_CONGESTED: NetworkProfile = NetworkProfile("wifi", 80.0, 40.0, 0.02, 10_000)
        public val MOBILE_4G: NetworkProfile = NetworkProfile("4g", 90.0, 30.0, 0.01, 20_000)
        public val SATELLITE: NetworkProfile = NetworkProfile("satellite", 600.0, 20.0, 0.005, 5_000)

        public fun all(): List<NetworkProfile> = listOf(LAN, BROADBAND, WIFI_CONGESTED, MOBILE_4G, SATELLITE)
    }
}

/** A message in flight in the simulated network. */
public data class InFlightMessage<T>(
    public val payload: T,
    public val sentAtMillis: Long,
    public val deliverAtMillis: Long,
)

/** Simulated link: send now, poll for deliveries at a virtual time. */
public class SimulatedLink<T>(
    public val profile: NetworkProfile,
    seed: Long,
) {
    private val rng = SeededRng(seed)
    private val inFlight = mutableListOf<InFlightMessage<T>>()

    public var sentCount: Int = 0
        private set
    public var lostCount: Int = 0
        private set
    public var deliveredCount: Int = 0
        private set

    /** Queues a message; false when it is lost on the wire. */
    public fun send(
        payload: T,
        nowMillis: Long,
        sizeBytes: Int = 64,
    ): Boolean {
        sentCount++
        if (rng.nextDouble() < profile.lossRate) {
            lostCount++
            return false
        }
        val jitter = (rng.nextDouble() * 2.0 - 1.0) * profile.jitterMillis
        val serializationMillis =
            sizeBytes * 8.0 / (profile.bandwidthKbps * 1000.0) * 1000.0
        val latency =
            (profile.baseLatencyMillis + jitter + serializationMillis)
                .coerceAtLeast(0.0)
        inFlight += InFlightMessage(payload, nowMillis, nowMillis + latency.toLong())
        return true
    }

    /** Messages due at [nowMillis], in delivery order (reordering emerges). */
    public fun poll(nowMillis: Long): List<T> {
        val due =
            inFlight
                .filter { it.deliverAtMillis <= nowMillis }
                .sortedBy { it.deliverAtMillis }
        inFlight.removeAll(due)
        deliveredCount += due.size
        return due.map { it.payload }
    }

    public val inFlightCount: Int get() = inFlight.size

    /** Round-trip time estimate for the profile, in milliseconds. */
    public fun estimatedRttMillis(): Double = profile.baseLatencyMillis * 2.0
}

/** Pixel-diff result for golden-image regression tests. */
public data class ImageDiff(
    public val width: Int,
    public val height: Int,
    public val differingPixels: Int,
    public val maxChannelDelta: Int,
    public val meanChannelDelta: Double,
) {
    public val totalPixels: Int get() = width * height
    public val differingPercent: Double
        get() = if (totalPixels == 0) 0.0 else differingPixels * 100.0 / totalPixels

    /** Passes when few enough pixels differ by more than the tolerance. */
    public fun passes(
        maxDifferingPercent: Double = 0.1,
        channelTolerance: Int = 8,
    ): Boolean = differingPercent <= maxDifferingPercent || maxChannelDelta <= channelTolerance

    public fun describe(): String =
        "image diff ${width}x$height: $differingPixels px differ " +
            "($differingPercent%), max delta $maxChannelDelta, mean $meanChannelDelta"
}

/** Golden-image comparison over ARGB pixel arrays. */
public object GoldenImage {
    public fun compare(
        expected: IntArray,
        actual: IntArray,
        width: Int,
        height: Int,
        channelTolerance: Int = 0,
    ): ImageDiff {
        require(expected.size == width * height) { "expected image size mismatch" }
        require(actual.size == width * height) { "actual image size mismatch" }
        var differing = 0
        var maxDelta = 0
        var totalDelta = 0L
        for (index in expected.indices) {
            val e = expected[index]
            val a = actual[index]
            if (e == a) continue
            var pixelMax = 0
            for (shift in listOf(24, 16, 8, 0)) {
                val delta = abs(((e shr shift) and 0xFF) - ((a shr shift) and 0xFF))
                pixelMax = maxOf(pixelMax, delta)
                totalDelta += delta
            }
            maxDelta = maxOf(maxDelta, pixelMax)
            if (pixelMax > channelTolerance) differing++
        }
        val mean =
            if (expected.isEmpty()) 0.0 else totalDelta.toDouble() / (expected.size * 4)
        return ImageDiff(width, height, differing, maxDelta, mean)
    }

    /** Asserts a golden image matches within tolerance, with a useful diff. */
    public fun assertMatches(
        expected: IntArray,
        actual: IntArray,
        width: Int,
        height: Int,
        maxDifferingPercent: Double = 0.1,
        channelTolerance: Int = 8,
    ) {
        val diff = compare(expected, actual, width, height, channelTolerance)
        check(diff.passes(maxDifferingPercent, channelTolerance)) {
            "golden image mismatch: ${diff.describe()}"
        }
    }
}

/** Structured snapshot diff for state/save regression tests. */
public object SnapshotDiff {
    public data class Change(
        public val key: String,
        public val before: String?,
        public val after: String?,
    ) {
        public fun describe(): String =
            when {
                before == null -> "+ $key = $after"
                after == null -> "- $key (was $before)"
                else -> "~ $key: $before -> $after"
            }
    }

    /** Differences between two key/value snapshots, sorted by key. */
    public fun diff(
        before: Map<String, String>,
        after: Map<String, String>,
    ): List<Change> {
        val changes = mutableListOf<Change>()
        for (key in (before.keys + after.keys).sorted()) {
            val old = before[key]
            val new = after[key]
            if (old != new) changes += Change(key, old, new)
        }
        return changes
    }

    public fun describe(
        before: Map<String, String>,
        after: Map<String, String>,
    ): String {
        val changes = diff(before, after)
        return if (changes.isEmpty()) {
            "snapshots identical (${before.size} keys)"
        } else {
            changes.joinToString("\n") { it.describe() }
        }
    }

    /** Asserts two snapshots match, printing the diff on failure. */
    public fun assertEqual(
        expected: Map<String, String>,
        actual: Map<String, String>,
    ) {
        check(expected == actual) {
            "snapshot mismatch:\n" + describe(expected, actual)
        }
    }
}

/**
 * Chaos monkey for simulation tests: at seeded random ticks, applies a
 * disruptive action (kill entity, teleport, drop connection) and verifies
 * invariants still hold afterwards.
 */
public class ChaosMonkey<S>(
    seed: Long,
    public val chaosRatePerTick: Double = 0.02,
    public val actions: List<Pair<String, (S) -> S>>,
) {
    private val rng = SeededRng(seed)

    public var chaosAppliedCount: Int = 0
        private set
    public val appliedActions: MutableList<String> = mutableListOf()

    init {
        require(actions.isNotEmpty()) { "chaos monkey needs at least one action" }
        require(chaosRatePerTick in 0.0..1.0) { "chaos rate out of range" }
    }

    /** Maybe applies chaos to [state] at [tick]; returns the new state. */
    public fun maybeChaos(
        state: S,
        tick: Long,
    ): S {
        if (rng.nextDouble() >= chaosRatePerTick) return state
        val (name, action) = actions[rng.nextInt(actions.size)]
        chaosAppliedCount++
        appliedActions += "tick $tick: $name"
        return action(state)
    }
}

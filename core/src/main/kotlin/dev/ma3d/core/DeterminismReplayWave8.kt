package dev.ma3d.core

import dev.ma3d.math.DetHash64
import dev.ma3d.math.DetRng
import dev.ma3d.math.Fixed32

// Wave 8 depth: determinism and replays as first-class engine services.
// A replay is (seed, config hash, per-tick inputs, per-tick state hashes):
// small enough to attach to a bug report, exact enough to bisect a desync
// to the first divergent tick. Everything here is integer-only so the
// format and the verification are identical on desktop, Android and the
// Rust core.

/**
 * Fixed-timestep accumulator with spiral-of-death protection. Simulation
 * always advances in exact [tickDuration] steps; rendering interpolates
 * with [alpha]. Time is tracked in integer nanoseconds — float frame times
 * never enter simulation.
 */
public class DetFixedStepClock(
    public val ticksPerSecond: Int = 60,
    public val maxTicksPerFrame: Int = 5,
) {
    init {
        require(ticksPerSecond in 1..1000) { "ticksPerSecond out of range" }
        require(maxTicksPerFrame > 0) { "maxTicksPerFrame must be > 0" }
    }

    public val tickDurationNanos: Long = 1_000_000_000L / ticksPerSecond
    public val tickDt: Fixed32 = Fixed32.ofRatio(1, ticksPerSecond)

    public var tick: Long = 0L
        private set
    public var accumulatorNanos: Long = 0L
        private set
    public var droppedNanos: Long = 0L
        private set
    public var paused: Boolean = false
    public var timeScale: Fixed32 = Fixed32.ONE

    /** Interpolation factor in [0,1) for rendering between ticks. */
    public val alpha: Fixed32
        get() =
            Fixed32.ofRatio(
                accumulatorNanos.coerceIn(0L, tickDurationNanos).toInt(),
                tickDurationNanos.toInt(),
            )

    /**
     * Feeds one rendered frame; returns how many simulation ticks to run.
     * Excess time beyond [maxTicksPerFrame] is dropped (and counted) rather
     * than spiralling.
     */
    public fun advance(frameNanos: Long): Int {
        require(frameNanos >= 0L) { "frame time must be >= 0" }
        if (paused) return 0
        val scaled = frameNanos * timeScale.raw / Fixed32.ONE_RAW
        accumulatorNanos += scaled
        var ticks = 0
        while (accumulatorNanos >= tickDurationNanos && ticks < maxTicksPerFrame) {
            accumulatorNanos -= tickDurationNanos
            tick++
            ticks++
        }
        if (accumulatorNanos >= tickDurationNanos) {
            droppedNanos += accumulatorNanos
            accumulatorNanos = 0L
        }
        return ticks
    }

    /** Deterministic manual stepping (tests, replay playback, headless). */
    public fun stepOnce(): Long {
        tick++
        return tick
    }

    public fun reset() {
        tick = 0L
        accumulatorNanos = 0L
        droppedNanos = 0L
    }

    public fun snapshot(): LongArray = longArrayOf(tick, accumulatorNanos, droppedNanos)

    public fun restore(snapshot: LongArray) {
        require(snapshot.size == 3) { "clock snapshot must have 3 longs" }
        tick = snapshot[0]
        accumulatorNanos = snapshot[1]
        droppedNanos = snapshot[2]
    }
}

/** One tick of player input, packed for the wire and for replay files. */
public data class DetInputFrame(
    public val tick: Long,
    public val playerId: Int,
    public val buttons: Int,
    public val axisX: Fixed32 = Fixed32.ZERO,
    public val axisY: Fixed32 = Fixed32.ZERO,
    public val axisZ: Fixed32 = Fixed32.ZERO,
    public val yaw: Fixed32 = Fixed32.ZERO,
    public val pitch: Fixed32 = Fixed32.ZERO,
) {
    public fun pressed(button: Int): Boolean = buttons and (1 shl button) != 0

    public fun justPressed(
        button: Int,
        previous: DetInputFrame?,
    ): Boolean = pressed(button) && previous?.pressed(button) != true

    public fun justReleased(
        button: Int,
        previous: DetInputFrame?,
    ): Boolean = !pressed(button) && previous?.pressed(button) == true

    public fun hash64(): Long {
        val hash = DetHash64()
        hash.mix(0, tick).mixInt(1, playerId).mixInt(2, buttons)
        hash.mixFixed(3, axisX).mixFixed(4, axisY).mixFixed(5, axisZ)
        hash.mixFixed(6, yaw).mixFixed(7, pitch)
        return hash.value
    }

    /** Compact binary form: varint tick delta friendly, fixed fields raw. */
    public fun encode(): ByteArray {
        val writer = DetByteWriter()
        writer.writeVarLong(tick)
        writer.writeVarInt(playerId)
        writer.writeVarInt(buttons)
        writer.writeInt(axisX.raw)
        writer.writeInt(axisY.raw)
        writer.writeInt(axisZ.raw)
        writer.writeInt(yaw.raw)
        writer.writeInt(pitch.raw)
        return writer.toByteArray()
    }

    public companion object {
        public fun decode(bytes: ByteArray): DetInputFrame {
            val reader = DetByteReader(bytes)
            return DetInputFrame(
                tick = reader.readVarLong(),
                playerId = reader.readVarInt(),
                buttons = reader.readVarInt(),
                axisX = Fixed32(reader.readInt()),
                axisY = Fixed32(reader.readInt()),
                axisZ = Fixed32(reader.readInt()),
                yaw = Fixed32(reader.readInt()),
                pitch = Fixed32(reader.readInt()),
            )
        }

        public fun neutral(
            tick: Long,
            playerId: Int,
        ): DetInputFrame = DetInputFrame(tick, playerId, 0)

        /** Prediction: repeat the last known input at a future tick. */
        public fun predicted(
            last: DetInputFrame,
            tick: Long,
        ): DetInputFrame = last.copy(tick = tick)
    }
}

/** Little-endian byte writer with unsigned LEB128 varints. */
public class DetByteWriter {
    private val buffer = mutableListOf<Byte>()

    public val size: Int get() = buffer.size

    public fun writeByte(value: Int): DetByteWriter {
        buffer.add((value and 0xFF).toByte())
        return this
    }

    public fun writeBytes(bytes: ByteArray): DetByteWriter {
        for (byte in bytes) buffer.add(byte)
        return this
    }

    public fun writeInt(value: Int): DetByteWriter {
        repeat(4) { shift -> writeByte(value ushr (shift * 8)) }
        return this
    }

    public fun writeLong(value: Long): DetByteWriter {
        repeat(8) { shift -> writeByte((value ushr (shift * 8)).toInt()) }
        return this
    }

    public fun writeVarLong(value: Long): DetByteWriter {
        var remaining = value
        while (true) {
            val chunk = (remaining and 0x7FL).toInt()
            remaining = remaining ushr 7
            if (remaining == 0L) {
                writeByte(chunk)
                return this
            }
            writeByte(chunk or 0x80)
        }
    }

    /** Zigzag so small negative deltas stay one byte. */
    public fun writeVarInt(value: Int): DetByteWriter = writeVarLong(((value shl 1) xor (value shr 31)).toLong() and 0xFFFF_FFFFL)

    public fun writeVarLongSigned(value: Long): DetByteWriter = writeVarLong((value shl 1) xor (value shr 63))

    public fun writeString(text: String): DetByteWriter {
        val bytes = text.encodeToByteArray()
        writeVarLong(bytes.size.toLong())
        return writeBytes(bytes)
    }

    public fun writeFixed(value: Fixed32): DetByteWriter = writeInt(value.raw)

    public fun toByteArray(): ByteArray = ByteArray(buffer.size) { buffer[it] }
}

public class DetByteReader(
    private val bytes: ByteArray,
) {
    public var position: Int = 0
        private set

    public val remaining: Int get() = bytes.size - position
    public val exhausted: Boolean get() = position >= bytes.size

    public fun readByte(): Int {
        require(position < bytes.size) { "DetByteReader overrun at $position" }
        return bytes[position++].toInt() and 0xFF
    }

    public fun readBytes(count: Int): ByteArray {
        require(count >= 0 && position + count <= bytes.size) { "DetByteReader overrun" }
        val result = bytes.copyOfRange(position, position + count)
        position += count
        return result
    }

    public fun readInt(): Int {
        var result = 0
        repeat(4) { shift -> result = result or (readByte() shl (shift * 8)) }
        return result
    }

    public fun readLong(): Long {
        var result = 0L
        repeat(8) { shift -> result = result or (readByte().toLong() shl (shift * 8)) }
        return result
    }

    public fun readVarLong(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val byte = readByte()
            result = result or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return result
            shift += 7
            require(shift < 64) { "varint too long" }
        }
    }

    public fun readVarInt(): Int {
        val raw = readVarLong().toInt()
        return (raw ushr 1) xor -(raw and 1)
    }

    public fun readVarLongSigned(): Long {
        val raw = readVarLong()
        return (raw ushr 1) xor -(raw and 1L)
    }

    public fun readString(): String {
        val length = readVarLong().toInt()
        return readBytes(length).decodeToString()
    }

    public fun readFixed(): Fixed32 = Fixed32(readInt())
}

/**
 * Replay file: header (magic, version, seed, config hash, tick rate),
 * input frames grouped by tick, and the expected state hash per tick.
 * Verification resimulates and reports the first divergent tick instead of
 * a bare pass/fail, which is what makes desync bugs fixable.
 */
public class DetReplay(
    public val seed: Long,
    public val configHash: Long,
    public val ticksPerSecond: Int,
) {
    private val inputsByTick = sortedMapOf<Long, MutableList<DetInputFrame>>()
    private val hashes = sortedMapOf<Long, Long>()

    public var metadata: Map<String, String> = emptyMap()

    public val tickCount: Long get() = hashes.keys.maxOrNull() ?: -1L
    public val inputCount: Int get() = inputsByTick.values.sumOf { it.size }

    public fun recordInput(frame: DetInputFrame) {
        inputsByTick.getOrPut(frame.tick) { mutableListOf() }.add(frame)
    }

    public fun recordHash(
        tick: Long,
        hash: Long,
    ) {
        hashes[tick] = hash
    }

    public fun inputsAt(tick: Long): List<DetInputFrame> = inputsByTick[tick]?.sortedBy { it.playerId } ?: emptyList()

    public fun hashAt(tick: Long): Long? = hashes[tick]

    public fun ticks(): List<Long> = hashes.keys.toList()

    /** Hash chain: each tick folds the previous, so tampering is evident. */
    public fun chainHash(): Long {
        val hash = DetHash64().mix(0, seed).mix(1, configHash)
        for ((tick, stateHash) in hashes) {
            hash.mix(2, tick).mix(3, stateHash)
        }
        return hash.value
    }

    public fun encode(): ByteArray {
        val writer = DetByteWriter()
        writer.writeBytes(MAGIC)
        writer.writeVarInt(VERSION)
        writer.writeLong(seed)
        writer.writeLong(configHash)
        writer.writeVarInt(ticksPerSecond)
        writer.writeVarInt(metadata.size)
        for ((key, value) in metadata.toSortedMap()) {
            writer.writeString(key)
            writer.writeString(value)
        }
        writer.writeVarInt(inputsByTick.size)
        for ((tick, frames) in inputsByTick) {
            writer.writeVarLong(tick)
            writer.writeVarInt(frames.size)
            for (frame in frames.sortedBy { it.playerId }) {
                val encoded = frame.encode()
                writer.writeVarInt(encoded.size)
                writer.writeBytes(encoded)
            }
        }
        writer.writeVarInt(hashes.size)
        for ((tick, hash) in hashes) {
            writer.writeVarLong(tick)
            writer.writeLong(hash)
        }
        writer.writeLong(chainHash())
        return writer.toByteArray()
    }

    public companion object {
        public const val VERSION: Int = 1
        private val MAGIC: ByteArray = byteArrayOf(0x4D, 0x41, 0x33, 0x52) // "MA3R"

        public fun decode(bytes: ByteArray): DetReplay {
            val reader = DetByteReader(bytes)
            val magic = reader.readBytes(4)
            require(magic.contentEquals(MAGIC)) { "not a Ma3d replay" }
            val version = reader.readVarInt()
            require(version == VERSION) { "unsupported replay version $version" }
            val replay = DetReplay(reader.readLong(), reader.readLong(), reader.readVarInt())
            val metadataCount = reader.readVarInt()
            val metadata = mutableMapOf<String, String>()
            repeat(metadataCount) { metadata[reader.readString()] = reader.readString() }
            replay.metadata = metadata
            val tickGroups = reader.readVarInt()
            repeat(tickGroups) {
                reader.readVarLong() // tick, repeated inside each frame
                val frameCount = reader.readVarInt()
                repeat(frameCount) {
                    val size = reader.readVarInt()
                    replay.recordInput(DetInputFrame.decode(reader.readBytes(size)))
                }
            }
            val hashCount = reader.readVarInt()
            repeat(hashCount) {
                val tick = reader.readVarLong()
                replay.recordHash(tick, reader.readLong())
            }
            val storedChain = reader.readLong()
            require(storedChain == replay.chainHash()) { "replay chain hash mismatch (corrupt or tampered)" }
            return replay
        }
    }
}

public sealed interface DetVerifyResult {
    public data class Ok(
        public val ticksVerified: Long,
    ) : DetVerifyResult

    public data class Diverged(
        public val firstTick: Long,
        public val expectedHash: Long,
        public val actualHash: Long,
    ) : DetVerifyResult

    public data class ConfigMismatch(
        public val expected: Long,
        public val actual: Long,
    ) : DetVerifyResult
}

/**
 * Resimulation driver. The simulation is supplied as two lambdas so core
 * stays decoupled from physics/gameplay: [step] consumes one tick of
 * inputs, [stateHash] reports the deterministic hash after the tick.
 */
public object DetReplayVerifier {
    public fun verify(
        replay: DetReplay,
        expectedConfigHash: Long,
        step: (tick: Long, inputs: List<DetInputFrame>) -> Unit,
        stateHash: () -> Long,
    ): DetVerifyResult {
        if (replay.configHash != expectedConfigHash) {
            return DetVerifyResult.ConfigMismatch(replay.configHash, expectedConfigHash)
        }
        var verified = 0L
        for (tick in replay.ticks()) {
            step(tick, replay.inputsAt(tick))
            val expected = replay.hashAt(tick) ?: continue
            val actual = stateHash()
            if (actual != expected) {
                return DetVerifyResult.Diverged(tick, expected, actual)
            }
            verified++
        }
        return DetVerifyResult.Ok(verified)
    }

    /**
     * Bisects two hash logs to the first divergent tick in O(log n)
     * comparisons when both logs share a common prefix — the standard
     * desync-forensics move between two peers' recordings.
     */
    public fun firstDivergence(
        left: Map<Long, Long>,
        right: Map<Long, Long>,
    ): Long? {
        val commonTicks = left.keys.intersect(right.keys).sorted()
        if (commonTicks.isEmpty()) return null
        if (commonTicks.all { left[it] == right[it] }) return null
        var low = 0
        var high = commonTicks.lastIndex
        // Invariant: divergence exists at or before commonTicks[high].
        while (low < high) {
            val mid = (low + high) / 2
            val tick = commonTicks[mid]
            if (left[tick] == right[tick] && prefixAgrees(left, right, commonTicks, mid)) {
                low = mid + 1
            } else {
                high = mid
            }
        }
        return commonTicks[low]
    }

    private fun prefixAgrees(
        left: Map<Long, Long>,
        right: Map<Long, Long>,
        ticks: List<Long>,
        upToIndex: Int,
    ): Boolean {
        for (index in 0..upToIndex) {
            if (left[ticks[index]] != right[ticks[index]]) return false
        }
        return true
    }
}

/**
 * Input delay + prediction buffer for rollback netcode: local inputs are
 * delayed by [inputDelayTicks] so remote inputs usually arrive in time;
 * missing remote inputs are predicted by repetition and flagged so the
 * session knows a rollback will be needed when the truth arrives.
 */
public class DetInputBuffer(
    public val inputDelayTicks: Int = 2,
    public val capacityTicks: Int = 600,
) {
    init {
        require(inputDelayTicks >= 0) { "input delay must be >= 0" }
        require(capacityTicks > inputDelayTicks) { "capacity must exceed delay" }
    }

    private val confirmed = mutableMapOf<Pair<Long, Int>, DetInputFrame>()
    private val lastConfirmedByPlayer = mutableMapOf<Int, DetInputFrame>()

    public var predictedTicks: Long = 0L
        private set
    public var mispredictions: Long = 0L
        private set

    /** Tick at which a local input sampled now takes effect. */
    public fun effectiveTick(currentTick: Long): Long = currentTick + inputDelayTicks

    public fun confirm(frame: DetInputFrame): Boolean {
        val key = frame.tick to frame.playerId
        val previousPrediction = predicted.remove(key)
        confirmed[key] = frame
        val last = lastConfirmedByPlayer[frame.playerId]
        if (last == null || frame.tick > last.tick) {
            lastConfirmedByPlayer[frame.playerId] = frame
        }
        prune(frame.tick)
        if (previousPrediction != null && previousPrediction.copy(tick = frame.tick) != frame) {
            mispredictions++
            return false
        }
        return true
    }

    private val predicted = mutableMapOf<Pair<Long, Int>, DetInputFrame>()

    public fun inputFor(
        tick: Long,
        playerId: Int,
    ): DetInputFrame {
        confirmed[tick to playerId]?.let { return it }
        val last = lastConfirmedByPlayer[playerId]
        val frame =
            if (last == null) {
                DetInputFrame.neutral(tick, playerId)
            } else {
                DetInputFrame.predicted(last, tick)
            }
        predicted[tick to playerId] = frame
        predictedTicks++
        return frame
    }

    public fun isConfirmed(
        tick: Long,
        playerId: Int,
    ): Boolean = confirmed.containsKey(tick to playerId)

    public fun confirmedFrame(
        tick: Long,
        playerId: Int,
    ): DetInputFrame? = confirmed[tick to playerId]

    private fun prune(newestTick: Long) {
        val cutoff = newestTick - capacityTicks
        confirmed.keys.removeAll { it.first < cutoff }
        predicted.keys.removeAll { it.first < cutoff }
    }
}

/**
 * Named RNG streams for a whole simulation: one master seed, independent
 * streams per system. Snapshot/restore covers every stream, so rollback
 * restores randomness exactly.
 */
public class DetRngStreams(
    public val masterSeed: Long,
) {
    private val streams = sortedMapOf<String, DetRng>()

    public fun stream(name: String): DetRng = streams.getOrPut(name) { DetRng.named(masterSeed, name) }

    public fun names(): List<String> = streams.keys.toList()

    public fun snapshot(): Map<String, LongArray> = streams.mapValues { it.value.snapshot() }

    public fun restore(snapshot: Map<String, LongArray>) {
        streams.clear()
        for ((name, state) in snapshot) {
            streams[name] = DetRng.restore(state)
        }
    }

    public fun hash64(): Long {
        val hash = DetHash64().mix(0, masterSeed)
        for ((name, rng) in streams) {
            hash.mixString(1, name)
            hash.mix(2, rng.state).mix(3, rng.increment)
        }
        return hash.value
    }
}

/**
 * Deterministic event queue ordered by (tick, sequence): gameplay events
 * scheduled for future ticks fire in the same order on every peer,
 * regardless of the order systems happened to enqueue them within a tick
 * (sequence is assigned at enqueue time inside the tick, which is itself
 * deterministic).
 */
public class DetEventQueue<E> {
    private data class Entry<E>(
        val tick: Long,
        val sequence: Long,
        val event: E,
    )

    private val entries = mutableListOf<Entry<E>>()
    private var nextSequence = 0L

    public val size: Int get() = entries.size

    public fun schedule(
        tick: Long,
        event: E,
    ) {
        entries.add(Entry(tick, nextSequence++, event))
    }

    public fun scheduleIn(
        currentTick: Long,
        delayTicks: Long,
        event: E,
    ) {
        require(delayTicks >= 0L) { "delay must be >= 0" }
        schedule(currentTick + delayTicks, event)
    }

    /** Removes and returns all events due at or before [tick], in order. */
    public fun drainDue(tick: Long): List<E> {
        val due =
            entries
                .filter { it.tick <= tick }
                .sortedWith(compareBy({ it.tick }, { it.sequence }))
        entries.removeAll(due.toSet())
        return due.map { it.event }
    }

    public fun peekNextTick(): Long? = entries.minOfOrNull { it.tick }

    public fun clear() {
        entries.clear()
    }

    public fun snapshotTicks(): List<Long> = entries.map { it.tick }.sorted()
}

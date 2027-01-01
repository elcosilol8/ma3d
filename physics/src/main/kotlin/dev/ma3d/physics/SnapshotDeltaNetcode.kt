package dev.ma3d.physics

import dev.ma3d.math.Quat
import dev.ma3d.math.Vec3
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

// Snapshot delta compression and interpolation for networked physics.
//
// Emanuel's decisions make single-player and multiplayer both first-class and
// determinism guaranteed, so the wire format matters: a full snapshot of N
// bodies is mostly redundant with the previous one. This codec quantizes
// positions to millimetres and orientations to 16-bit smallest-three, then
// delta-encodes against a baseline snapshot with zigzag varints. Bodies that
// did not move cost one bit. The result is a compact, checksummed byte array
// suitable for UDP, replays and rollback confirmation.
//
// The companion [SnapshotInterpolator] is the receiving side: it buffers
// timestamped snapshots, renders remote bodies slightly in the past by
// interpolating between the two bracketing snapshots (Hermite for position,
// slerp for orientation), and extrapolates briefly when packets stall --
// the standard Source/Overwatch model, deterministic given the same inputs.

/** One body's networked state at a tick. */
public data class NetBodyState(
    public val id: Int,
    public val position: Vec3,
    public val orientation: Quat,
    public val velocity: Vec3,
    public val angularVelocity: Vec3,
    public val sleeping: Boolean = false,
) {
    init {
        require(position.isFinite() && velocity.isFinite() && angularVelocity.isFinite()) {
            "net body state must be finite"
        }
    }
}

/** A full world snapshot at [tick], bodies sorted by id. */
public class NetSnapshot(
    public val tick: Long,
    bodies: List<NetBodyState>,
) {
    public val bodies: List<NetBodyState> = bodies.sortedBy { it.id }

    init {
        require(
            this.bodies
                .map { it.id }
                .distinct()
                .size == this.bodies.size,
        ) {
            "duplicate body id in snapshot"
        }
    }

    public fun body(id: Int): NetBodyState? {
        var low = 0
        var high = bodies.size - 1
        while (low <= high) {
            val mid = (low + high) / 2
            when {
                bodies[mid].id == id -> return bodies[mid]
                bodies[mid].id < id -> low = mid + 1
                else -> high = mid - 1
            }
        }
        return null
    }

    /** FNV-1a hash over tick and quantized body state (desync detection). */
    public fun stateHash(): Long {
        var hash = FNV_OFFSET
        hash = mix(hash, tick)
        for (body in bodies) {
            hash = mix(hash, body.id.toLong())
            hash = mix(hash, quantize(body.position.x).toLong())
            hash = mix(hash, quantize(body.position.y).toLong())
            hash = mix(hash, quantize(body.position.z).toLong())
            hash = mix(hash, quantize(body.velocity.x).toLong())
            hash = mix(hash, quantize(body.velocity.y).toLong())
            hash = mix(hash, quantize(body.velocity.z).toLong())
            hash = mix(hash, if (body.sleeping) 1L else 0L)
        }
        return hash
    }

    public companion object {
        /** Position/velocity quantization step: 1 mm (and 1 mm/s). */
        public const val QUANTUM: Float = 0.001f

        private const val FNV_OFFSET: Long = -3750763034362895579L
        private const val FNV_PRIME: Long = 1099511628211L

        public fun quantize(value: Float): Int = (value / QUANTUM).roundToInt()

        public fun dequantize(value: Int): Float = value * QUANTUM

        private fun mix(
            hash: Long,
            value: Long,
        ): Long {
            var h = hash
            var v = value
            repeat(8) {
                h = (h xor (v and 0xFFL)) * FNV_PRIME
                v = v ushr 8
            }
            return h
        }

        /** Builds a snapshot from live rigid bodies. */
        public fun fromBodies(
            tick: Long,
            bodies: List<RigidBody3D>,
        ): NetSnapshot =
            NetSnapshot(
                tick,
                bodies.map { body ->
                    NetBodyState(
                        id = body.id,
                        position = body.position,
                        orientation = body.orientation,
                        velocity = body.velocity,
                        angularVelocity = body.angularVelocity,
                        sleeping = body.isSleeping,
                    )
                },
            )
    }
}

/** Thrown when a delta packet is corrupt or applied to the wrong baseline. */
public class SnapshotCodecException(
    message: String,
) : Exception(message)

/**
 * Delta codec. Wire layout:
 *   varint tickDelta (from baseline tick, zigzag)
 *   varint bodyCount
 *   per body: varint idDelta, flags byte, then changed fields as zigzag
 *             varint deltas of quantized values; orientation as smallest-three
 *   4-byte FNV-1a checksum of everything before it
 * A null baseline encodes a keyframe (all fields absolute).
 */
public object SnapshotDeltaCodec {
    private const val FLAG_POSITION: Int = 1
    private const val FLAG_ORIENTATION: Int = 2
    private const val FLAG_VELOCITY: Int = 4
    private const val FLAG_ANGULAR: Int = 8
    private const val FLAG_SLEEPING: Int = 16
    private const val FLAG_REMOVED: Int = 32

    /** Encodes [current] against [baseline] (null = keyframe). */
    public fun encode(
        current: NetSnapshot,
        baseline: NetSnapshot?,
    ): ByteArray {
        val writer = ByteWriter()
        writer.writeVarLong(zigzag(current.tick - (baseline?.tick ?: 0L)))
        val baselineById = baseline?.bodies?.associateBy { it.id } ?: emptyMap()
        val currentIds = current.bodies.map { it.id }.toSet()
        val removedIds =
            baseline
                ?.bodies
                ?.map { it.id }
                ?.filter { it !in currentIds }
                ?.sorted() ?: emptyList()
        writer.writeVarLong((current.bodies.size + removedIds.size).toLong())
        var previousId = 0
        // Interleave removals and updates in id order for a single id-delta chain.
        val entries = mutableListOf<Pair<Int, NetBodyState?>>()
        for (body in current.bodies) entries.add(body.id to body)
        for (id in removedIds) entries.add(id to null)
        entries.sortBy { it.first }
        for ((id, body) in entries) {
            writer.writeVarLong(zigzag((id - previousId).toLong()))
            previousId = id
            if (body == null) {
                writer.writeByte(FLAG_REMOVED)
                continue
            }
            val base = baselineById[id]
            var flags = 0
            if (base == null || quantizedPosition(body) != quantizedPosition(base)) flags = flags or FLAG_POSITION
            if (base == null || orientationKey(body.orientation) != orientationKey(base.orientation)) {
                flags = flags or FLAG_ORIENTATION
            }
            if (base == null || quantizedVelocity(body) != quantizedVelocity(base)) flags = flags or FLAG_VELOCITY
            if (base == null || quantizedAngular(body) != quantizedAngular(base)) flags = flags or FLAG_ANGULAR
            if (body.sleeping) flags = flags or FLAG_SLEEPING
            writer.writeByte(flags)
            if (flags and FLAG_POSITION != 0) {
                writeVec3Delta(writer, body.position, base?.position)
            }
            if (flags and FLAG_ORIENTATION != 0) {
                writeOrientation(writer, body.orientation)
            }
            if (flags and FLAG_VELOCITY != 0) {
                writeVec3Delta(writer, body.velocity, base?.velocity)
            }
            if (flags and FLAG_ANGULAR != 0) {
                writeVec3Delta(writer, body.angularVelocity, base?.angularVelocity)
            }
        }
        val payload = writer.toByteArray()
        val checksum = fnv1a(payload)
        val result = ByteArray(payload.size + 4)
        payload.copyInto(result)
        result[payload.size] = (checksum and 0xFF).toByte()
        result[payload.size + 1] = ((checksum ushr 8) and 0xFF).toByte()
        result[payload.size + 2] = ((checksum ushr 16) and 0xFF).toByte()
        result[payload.size + 3] = ((checksum ushr 24) and 0xFF).toByte()
        return result
    }

    /**
     * Decodes a packet produced by [encode]. [baseline] must be the same
     * snapshot the encoder used (or null for a keyframe); a checksum mismatch
     * or truncated packet throws [SnapshotCodecException] rather than
     * silently corrupting the world.
     */
    public fun decode(
        packet: ByteArray,
        baseline: NetSnapshot?,
    ): NetSnapshot {
        if (packet.size < 5) throw SnapshotCodecException("packet too small: ${packet.size} bytes")
        val payload = packet.copyOf(packet.size - 4)
        val expected =
            (packet[packet.size - 4].toInt() and 0xFF) or
                ((packet[packet.size - 3].toInt() and 0xFF) shl 8) or
                ((packet[packet.size - 2].toInt() and 0xFF) shl 16) or
                ((packet[packet.size - 1].toInt() and 0xFF) shl 24)
        if (fnv1a(payload) != expected) throw SnapshotCodecException("checksum mismatch")
        val reader = ByteReader(payload)
        val tick = (baseline?.tick ?: 0L) + unzigzag(reader.readVarLong())
        val entryCount = reader.readVarLong().toInt()
        if (entryCount < 0 || entryCount > MAX_BODIES) {
            throw SnapshotCodecException("implausible body count $entryCount")
        }
        val baselineById = baseline?.bodies?.associateBy { it.id } ?: emptyMap()
        val bodies = mutableListOf<NetBodyState>()
        val seenIds = mutableSetOf<Int>()
        var previousId = 0
        repeat(entryCount) {
            val id = previousId + unzigzag(reader.readVarLong()).toInt()
            previousId = id
            val flags = reader.readByte()
            if (flags and FLAG_REMOVED != 0) {
                seenIds.add(id)
                return@repeat
            }
            val base = baselineById[id]
            val position =
                if (flags and FLAG_POSITION != 0) {
                    readVec3Delta(reader, base?.position)
                } else {
                    base?.position ?: throw SnapshotCodecException("body $id missing position in delta")
                }
            val orientation =
                if (flags and FLAG_ORIENTATION != 0) {
                    readOrientation(reader)
                } else {
                    base?.orientation ?: throw SnapshotCodecException("body $id missing orientation in delta")
                }
            val velocity =
                if (flags and FLAG_VELOCITY != 0) {
                    readVec3Delta(reader, base?.velocity)
                } else {
                    base?.velocity ?: Vec3.ZERO
                }
            val angular =
                if (flags and FLAG_ANGULAR != 0) {
                    readVec3Delta(reader, base?.angularVelocity)
                } else {
                    base?.angularVelocity ?: Vec3.ZERO
                }
            bodies.add(
                NetBodyState(id, position, orientation, velocity, angular, flags and FLAG_SLEEPING != 0),
            )
            seenIds.add(id)
        }
        // Bodies present in the baseline but absent from the packet are kept
        // only when the packet is a delta that omitted them as unchanged.
        // Our encoder always lists every current body, so absence means the
        // encoder removed it; nothing to carry over.
        return NetSnapshot(tick, bodies)
    }

    /** Bytes a keyframe would take, for bandwidth budgeting in debug UI. */
    public fun keyframeSize(snapshot: NetSnapshot): Int = encode(snapshot, null).size

    /** Compression ratio of delta vs keyframe in [0, 1]; lower is better. */
    public fun deltaRatio(
        current: NetSnapshot,
        baseline: NetSnapshot,
    ): Float {
        val keyframe = keyframeSize(current)
        if (keyframe == 0) return 1f
        return encode(current, baseline).size.toFloat() / keyframe
    }

    private const val MAX_BODIES: Int = 1_000_000

    private fun quantizedPosition(body: NetBodyState): Triple<Int, Int, Int> =
        Triple(
            NetSnapshot.quantize(body.position.x),
            NetSnapshot.quantize(body.position.y),
            NetSnapshot.quantize(body.position.z),
        )

    private fun quantizedVelocity(body: NetBodyState): Triple<Int, Int, Int> =
        Triple(
            NetSnapshot.quantize(body.velocity.x),
            NetSnapshot.quantize(body.velocity.y),
            NetSnapshot.quantize(body.velocity.z),
        )

    private fun quantizedAngular(body: NetBodyState): Triple<Int, Int, Int> =
        Triple(
            NetSnapshot.quantize(body.angularVelocity.x),
            NetSnapshot.quantize(body.angularVelocity.y),
            NetSnapshot.quantize(body.angularVelocity.z),
        )

    private fun writeVec3Delta(
        writer: ByteWriter,
        value: Vec3,
        base: Vec3?,
    ) {
        writer.writeVarLong(
            zigzag((NetSnapshot.quantize(value.x) - NetSnapshot.quantize(base?.x ?: 0f)).toLong()),
        )
        writer.writeVarLong(
            zigzag((NetSnapshot.quantize(value.y) - NetSnapshot.quantize(base?.y ?: 0f)).toLong()),
        )
        writer.writeVarLong(
            zigzag((NetSnapshot.quantize(value.z) - NetSnapshot.quantize(base?.z ?: 0f)).toLong()),
        )
    }

    private fun readVec3Delta(
        reader: ByteReader,
        base: Vec3?,
    ): Vec3 =
        Vec3(
            NetSnapshot.dequantize(
                NetSnapshot.quantize(base?.x ?: 0f) + unzigzag(reader.readVarLong()).toInt(),
            ),
            NetSnapshot.dequantize(
                NetSnapshot.quantize(base?.y ?: 0f) + unzigzag(reader.readVarLong()).toInt(),
            ),
            NetSnapshot.dequantize(
                NetSnapshot.quantize(base?.z ?: 0f) + unzigzag(reader.readVarLong()).toInt(),
            ),
        )

    /**
     * Smallest-three orientation encoding: drop the largest component, store
     * its index (2 bits) and the other three as 15-bit values in [-1, 1].
     * Total 47 bits; angular error below 0.01 degrees.
     */
    private fun orientationKey(quat: Quat): Long {
        val (index, values) = smallestThree(quat)
        var key = index.toLong()
        for (value in values) {
            val quantized = ((value * 0.5f + 0.5f) * 32767f).roundToInt().coerceIn(0, 32767)
            key = (key shl 15) or quantized.toLong()
        }
        return key
    }

    private fun smallestThree(quat: Quat): Pair<Int, FloatArray> {
        var q = quat.normalized()
        // Canonical hemisphere: largest component positive.
        val components = floatArrayOf(q.x, q.y, q.z, q.w)
        var largest = 0
        for (i in 1..3) {
            if (abs(components[i]) > abs(components[largest])) largest = i
        }
        if (components[largest] < 0f) {
            q = Quat(-q.x, -q.y, -q.z, -q.w)
            for (i in 0..3) components[i] = -components[i]
        }
        val rest = FloatArray(3)
        var slot = 0
        for (i in 0..3) {
            if (i != largest) rest[slot++] = components[i]
        }
        return largest to rest
    }

    private fun writeOrientation(
        writer: ByteWriter,
        quat: Quat,
    ) {
        val (index, values) = smallestThree(quat)
        writer.writeByte(index)
        for (value in values) {
            val quantized = ((value * 0.5f + 0.5f) * 32767f).roundToInt().coerceIn(0, 32767)
            writer.writeByte(quantized and 0xFF)
            writer.writeByte((quantized ushr 8) and 0xFF)
        }
    }

    private fun readOrientation(reader: ByteReader): Quat {
        val index = reader.readByte()
        if (index !in 0..3) throw SnapshotCodecException("bad orientation index $index")
        val components = FloatArray(4)
        var sumSquares = 0f
        var slot = 0
        val stored = FloatArray(3)
        repeat(3) {
            val low = reader.readByte()
            val high = reader.readByte()
            val quantized = low or (high shl 8)
            stored[slot] = quantized / 32767f * 2f - 1f
            sumSquares += stored[slot] * stored[slot]
            slot++
        }
        val missing = sqrt(max(0f, 1f - sumSquares))
        var storedIndex = 0
        for (i in 0..3) {
            components[i] = if (i == index) missing else stored[storedIndex++]
        }
        return Quat(components[0], components[1], components[2], components[3]).normalized()
    }

    public fun zigzag(value: Long): Long = (value shl 1) xor (value shr 63)

    public fun unzigzag(value: Long): Long = (value ushr 1) xor -(value and 1L)

    public fun fnv1a(bytes: ByteArray): Int {
        var hash = -375076303
        for (byte in bytes) {
            hash = (hash xor (byte.toInt() and 0xFF)) * 16777619
        }
        return hash
    }

    private class ByteWriter {
        private val bytes = mutableListOf<Byte>()

        fun writeByte(value: Int) {
            bytes.add((value and 0xFF).toByte())
        }

        fun writeVarLong(value: Long) {
            var remaining = value
            while (true) {
                val low = (remaining and 0x7FL).toInt()
                remaining = remaining ushr 7
                if (remaining == 0L) {
                    writeByte(low)
                    return
                }
                writeByte(low or 0x80)
            }
        }

        fun toByteArray(): ByteArray {
            val result = ByteArray(bytes.size)
            for (i in bytes.indices) result[i] = bytes[i]
            return result
        }
    }

    private class ByteReader(
        private val bytes: ByteArray,
    ) {
        private var position: Int = 0

        fun readByte(): Int {
            if (position >= bytes.size) throw SnapshotCodecException("unexpected end of packet")
            return bytes[position++].toInt() and 0xFF
        }

        fun readVarLong(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                val byte = readByte()
                result = result or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) return result
                shift += 7
                if (shift > 63) throw SnapshotCodecException("varint too long")
            }
        }
    }
}

/**
 * Receiving-side snapshot interpolation with a jitter buffer.
 *
 * Snapshots arrive with [push] stamped by server time; [sample] renders at
 * (now - [interpolationDelaySeconds]) by Hermite-interpolating positions
 * (using velocities, so curved motion stays curved) and slerping
 * orientations. When the buffer starves, bodies extrapolate with their last
 * velocity for at most [maxExtrapolationSeconds], then freeze -- a stall
 * looks like a pause, never like a teleport.
 */
public class SnapshotInterpolator(
    public val interpolationDelaySeconds: Float = 0.1f,
    public val maxExtrapolationSeconds: Float = 0.25f,
    public val maxBufferedSnapshots: Int = 32,
) {
    private data class TimedSnapshot(
        val timeSeconds: Double,
        val snapshot: NetSnapshot,
    )

    private val buffer: MutableList<TimedSnapshot> = mutableListOf()

    init {
        require(interpolationDelaySeconds >= 0f) { "interpolation delay must be >= 0" }
        require(maxExtrapolationSeconds >= 0f) { "max extrapolation must be >= 0" }
        require(maxBufferedSnapshots >= 2) { "buffer must hold at least 2 snapshots" }
    }

    public val bufferedCount: Int
        get() = buffer.size

    /** Newest buffered server time, or null when empty. */
    public fun newestTime(): Double? = buffer.lastOrNull()?.timeSeconds

    /** Oldest buffered server time, or null when empty. */
    public fun oldestTime(): Double? = buffer.firstOrNull()?.timeSeconds

    /**
     * Adds a snapshot. Out-of-order arrivals older than the newest buffered
     * snapshot are dropped (returns false); duplicates replace.
     */
    public fun push(
        timeSeconds: Double,
        snapshot: NetSnapshot,
    ): Boolean {
        require(timeSeconds.isFinite()) { "snapshot time must be finite" }
        val newest = buffer.lastOrNull()
        if (newest != null && timeSeconds < newest.timeSeconds) return false
        if (newest != null && timeSeconds == newest.timeSeconds) {
            buffer[buffer.size - 1] = TimedSnapshot(timeSeconds, snapshot)
            return true
        }
        buffer.add(TimedSnapshot(timeSeconds, snapshot))
        while (buffer.size > maxBufferedSnapshots) buffer.removeAt(0)
        return true
    }

    public fun clear() {
        buffer.clear()
    }

    /**
     * Interpolated body states at render time [nowSeconds] minus the
     * interpolation delay. Empty when nothing is buffered.
     */
    public fun sample(nowSeconds: Double): List<NetBodyState> {
        if (buffer.isEmpty()) return emptyList()
        val renderTime = nowSeconds - interpolationDelaySeconds
        return sampleAt(renderTime)
    }

    /** Interpolated body states at an exact server time. */
    public fun sampleAt(serverTimeSeconds: Double): List<NetBodyState> {
        if (buffer.isEmpty()) return emptyList()
        val first = buffer.first()
        val last = buffer.last()
        if (serverTimeSeconds <= first.timeSeconds) return first.snapshot.bodies
        if (serverTimeSeconds >= last.timeSeconds) {
            val overshoot = (serverTimeSeconds - last.timeSeconds).toFloat()
            if (overshoot <= 0f) return last.snapshot.bodies
            val clamped = min(overshoot, maxExtrapolationSeconds)
            return last.snapshot.bodies.map { body ->
                if (body.sleeping) {
                    body
                } else {
                    body.copy(position = body.position + body.velocity * clamped)
                }
            }
        }
        var index = 0
        while (index < buffer.size - 1 && buffer[index + 1].timeSeconds < serverTimeSeconds) {
            index++
        }
        val before = buffer[index]
        val after = buffer[index + 1]
        val span = (after.timeSeconds - before.timeSeconds).toFloat()
        val t = if (span > 0f) ((serverTimeSeconds - before.timeSeconds) / span).toFloat() else 0f
        val afterById = after.snapshot.bodies.associateBy { it.id }
        return before.snapshot.bodies.map { body ->
            val next = afterById[body.id] ?: return@map body
            NetBodyState(
                id = body.id,
                position = hermite(body.position, body.velocity, next.position, next.velocity, span, t),
                orientation = body.orientation.slerp(next.orientation, t),
                velocity = body.velocity.lerp(next.velocity, t),
                angularVelocity = body.angularVelocity.lerp(next.angularVelocity, t),
                sleeping = body.sleeping && next.sleeping,
            )
        }
    }

    /** Cubic Hermite spline between endpoints with endpoint velocities. */
    public fun hermite(
        p0: Vec3,
        v0: Vec3,
        p1: Vec3,
        v1: Vec3,
        spanSeconds: Float,
        t: Float,
    ): Vec3 {
        val t2 = t * t
        val t3 = t2 * t
        val h00 = 2f * t3 - 3f * t2 + 1f
        val h10 = t3 - 2f * t2 + t
        val h01 = -2f * t3 + 3f * t2
        val h11 = t3 - t2
        return p0 * h00 + v0 * (h10 * spanSeconds) + p1 * h01 + v1 * (h11 * spanSeconds)
    }

    /**
     * Recommended interpolation delay from measured jitter: two snapshot
     * intervals plus jitter, clamped to [50ms, 300ms]. Feed it RTT samples
     * from the transport; deterministic for a given sample set.
     */
    public companion object {
        public fun recommendedDelay(
            snapshotIntervalSeconds: Float,
            jitterSeconds: Float,
        ): Float {
            require(snapshotIntervalSeconds > 0f && jitterSeconds >= 0f) { "invalid timing inputs" }
            return (2f * snapshotIntervalSeconds + jitterSeconds).coerceIn(0.05f, 0.3f)
        }
    }
}

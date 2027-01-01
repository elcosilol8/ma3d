package dev.ma3d.core

// Desync forensics: hash-chained per-tick state fingerprints with field
// granularity, divergence bisection and a compact binary exchange format.
//
// DesyncDetector answers "did we diverge, and at which tick". When the
// answer is yes, engineers need the next two answers: which subsystem's
// state first differed, and proof that the divergence is real (not a
// hashing artefact). A TickHashChain mixes each tick's fingerprint into
// the previous chain value, so a single 64-bit value authenticates the
// whole history prefix — peers can bisect divergence with O(log n)
// exchanges, and a field-level StateFingerprint pinpoints the subsystem.
//
// This surface is deliberately implementation-agnostic (plain Longs and
// byte arrays): it is one of the equivalence contracts the future Rust
// core must reproduce bit-for-bit, and the tests pin golden vectors.

/** SplitMix64-style finaliser: strong avalanche for fingerprint mixing. */
public object FingerprintMix {
    public fun mix(
        hash: Long,
        value: Long,
    ): Long {
        var z = hash + value + -7046029254386353131L
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    public fun ofFloat(
        hash: Long,
        value: Float,
    ): Long = mix(hash, value.toRawBits().toLong())

    public fun ofDouble(
        hash: Long,
        value: Double,
    ): Long = mix(hash, value.toRawBits())

    public fun ofInt(
        hash: Long,
        value: Int,
    ): Long = mix(hash, value.toLong())

    public fun ofBoolean(
        hash: Long,
        value: Boolean,
    ): Long = mix(hash, if (value) 1L else 0L)

    public fun ofBytes(
        hash: Long,
        bytes: ByteArray,
    ): Long {
        var result = mix(hash, bytes.size.toLong())
        var index = 0
        while (index + 8 <= bytes.size) {
            var word = 0L
            for (k in 0 until 8) {
                word = word or ((bytes[index + k].toLong() and 0xFF) shl (8 * k))
            }
            result = mix(result, word)
            index += 8
        }
        if (index < bytes.size) {
            var word = 0L
            var shift = 0
            while (index < bytes.size) {
                word = word or ((bytes[index].toLong() and 0xFF) shl shift)
                shift += 8
                index++
            }
            result = mix(result, word)
        }
        return result
    }

    public fun ofString(
        hash: Long,
        value: String,
    ): Long = ofBytes(hash, value.encodeToByteArray())
}

/**
 * Field-level state fingerprint for one tick: named subsystem hashes
 * (physics, ecs, ai, rng, ...) plus their combined value. Comparing two
 * fingerprints names exactly which subsystems diverged.
 */
public class StateFingerprint internal constructor(
    public val tick: Long,
    public val fields: Map<String, Long>,
) {
    public val combined: Long by lazy {
        var hash = FingerprintMix.mix(SEED, tick)
        for ((name, value) in fields.toSortedMap()) {
            hash = FingerprintMix.ofString(hash, name)
            hash = FingerprintMix.mix(hash, value)
        }
        hash
    }

    /** Field names whose hashes differ from [other] (including missing). */
    public fun divergentFields(other: StateFingerprint): List<String> {
        val names = (fields.keys + other.fields.keys).toSortedSet()
        return names.filter { fields[it] != other.fields[it] }
    }

    public fun matches(other: StateFingerprint): Boolean = combined == other.combined

    public companion object {
        public const val SEED: Long = -3750763034362895579L

        public fun builder(tick: Long): Builder = Builder(tick)
    }

    /** Collects subsystem hashes; field order does not affect the result. */
    public class Builder internal constructor(
        private val tick: Long,
    ) {
        private val fields: MutableMap<String, Long> = mutableMapOf()

        public fun field(
            name: String,
            hash: Long,
        ): Builder {
            require(name.isNotBlank()) { "field name must not be blank" }
            fields[name] = hash
            return this
        }

        public fun build(): StateFingerprint = StateFingerprint(tick, fields.toMap())
    }
}

/**
 * Append-only chain of per-tick fingerprints. chain[t] mixes chain[t-1]
 * with tick t's combined hash, so equal chain values at tick t prove
 * equal histories up to t (up to hash collision). Retention is bounded:
 * older entries fold into a checkpoint base that still authenticates the
 * prefix.
 */
public class TickHashChain(
    public val capacity: Int = 8192,
) {
    init {
        require(capacity >= 16) { "capacity must be >= 16" }
    }

    private val ticks: LongArray = LongArray(capacity)
    private val chainValues: LongArray = LongArray(capacity)
    private val combinedValues: LongArray = LongArray(capacity)
    private var head: Int = 0
    private var size: Int = 0

    /** Chain value covering everything evicted from the ring. */
    public var checkpointTick: Long = -1L
        private set
    public var checkpointChain: Long = StateFingerprint.SEED
        private set

    public val retainedCount: Int get() = size
    public val latestTick: Long get() = if (size == 0) checkpointTick else ticks[(head + size - 1) % capacity]
    public val latestChain: Long
        get() = if (size == 0) checkpointChain else chainValues[(head + size - 1) % capacity]

    public val oldestRetainedTick: Long
        get() = if (size == 0) checkpointTick + 1 else ticks[head]

    /**
     * Appends tick [fingerprint]. Ticks must increase by exactly one from
     * the previous append (or start anywhere when empty): gaps would break
     * the prefix-authentication property, so they are rejected.
     */
    public fun append(fingerprint: StateFingerprint): Long {
        if (size > 0 || checkpointTick >= 0) {
            require(fingerprint.tick == latestTick + 1) {
                "ticks must be consecutive: expected ${latestTick + 1}, got ${fingerprint.tick}"
            }
        }
        val chain =
            FingerprintMix.mix(
                FingerprintMix.mix(latestChain, fingerprint.tick),
                fingerprint.combined,
            )
        if (size == capacity) {
            // Evict oldest into the checkpoint.
            checkpointTick = ticks[head]
            checkpointChain = chainValues[head]
            head = (head + 1) % capacity
            size--
        }
        val slot = (head + size) % capacity
        ticks[slot] = fingerprint.tick
        chainValues[slot] = chain
        combinedValues[slot] = fingerprint.combined
        size++
        return chain
    }

    /** Chain value at [tick], the checkpoint value, or null if evicted/unknown. */
    public fun chainAt(tick: Long): Long? {
        if (tick == checkpointTick) return checkpointChain
        val index = indexOf(tick) ?: return null
        return chainValues[index]
    }

    public fun combinedAt(tick: Long): Long? {
        val index = indexOf(tick) ?: return null
        return combinedValues[index]
    }

    private fun indexOf(tick: Long): Int? {
        if (size == 0) return null
        val offset = tick - ticks[head]
        if (offset < 0 || offset >= size) return null
        val slot = (head + offset.toInt()) % capacity
        return if (ticks[slot] == tick) slot else null
    }

    /** Retained (tick, chain) pairs in tick order — the exchange format. */
    public fun export(): List<Pair<Long, Long>> =
        (0 until size).map { i ->
            val slot = (head + i) % capacity
            ticks[slot] to chainValues[slot]
        }
}

/** Outcome of comparing two chains. */
public sealed interface DivergenceReport {
    /** Chains agree on every overlapping tick. */
    public data class InSync(
        public val comparedTicks: Long,
        public val latestCommonTick: Long,
    ) : DivergenceReport

    /** First tick whose chain values differ, with both values. */
    public data class Diverged(
        public val firstDivergentTick: Long,
        public val localChain: Long,
        public val remoteChain: Long,
        public val lastAgreeingTick: Long,
    ) : DivergenceReport

    /** No overlapping retained ticks to compare. */
    public data class NoOverlap(
        public val localOldest: Long,
        public val localLatest: Long,
        public val remoteOldest: Long,
        public val remoteLatest: Long,
    ) : DivergenceReport
}

/**
 * Divergence localisation between two peers' chains. Because chain values
 * authenticate prefixes, "agree at t" is monotone: binary search finds the
 * first divergent tick in O(log n) comparisons instead of a linear scan —
 * and over the wire, each comparison is one 16-byte exchange.
 */
public object DivergenceFinder {
    public fun compare(
        local: TickHashChain,
        remote: TickHashChain,
    ): DivergenceReport {
        val start = maxOf(local.oldestRetainedTick, remote.oldestRetainedTick)
        val end = minOf(local.latestTick, remote.latestTick)
        if (end < start) {
            return DivergenceReport.NoOverlap(
                local.oldestRetainedTick,
                local.latestTick,
                remote.oldestRetainedTick,
                remote.latestTick,
            )
        }

        fun agrees(tick: Long): Boolean = local.chainAt(tick) == remote.chainAt(tick)
        if (agrees(end)) {
            return DivergenceReport.InSync(end - start + 1, end)
        }
        if (!agrees(start)) {
            return DivergenceReport.Diverged(
                firstDivergentTick = start,
                localChain = local.chainAt(start) ?: 0L,
                remoteChain = remote.chainAt(start) ?: 0L,
                lastAgreeingTick = start - 1,
            )
        }
        var lo = start
        var hi = end
        // Invariant: agrees(lo), !agrees(hi).
        while (hi - lo > 1) {
            val mid = lo + (hi - lo) / 2
            if (agrees(mid)) lo = mid else hi = mid
        }
        return DivergenceReport.Diverged(
            firstDivergentTick = hi,
            localChain = local.chainAt(hi) ?: 0L,
            remoteChain = remote.chainAt(hi) ?: 0L,
            lastAgreeingTick = lo,
        )
    }

    /**
     * The probe ticks a peer should request to bisect divergence against a
     * remote chain spanning [remoteOldest]..[remoteLatest], given local
     * agreement is already known at [agreeingTick]. Returns the sequence
     * of midpoints in probe order (each answer halves the interval).
     */
    public fun bisectionProbes(
        agreeingTick: Long,
        remoteLatest: Long,
    ): List<Long> {
        require(remoteLatest > agreeingTick) { "remoteLatest must exceed agreeingTick" }
        val probes = mutableListOf<Long>()
        var lo = agreeingTick
        var hi = remoteLatest
        while (hi - lo > 1) {
            val mid = lo + (hi - lo) / 2
            probes.add(mid)
            // Worst case path length is what callers budget for; the actual
            // next probe depends on the answer, so report the full depth.
            hi = mid
        }
        return probes
    }
}

/**
 * Compact binary encoding of a chain export for wire/disk exchange:
 * magic, version, count, then (tickDelta varint, chain) pairs, CRC-32
 * trailer via [Checksums]. Deltas make the common consecutive case 9
 * bytes per tick.
 */
public object HashChainCodec {
    private const val MAGIC: Int = 0x4D334348 // "M3CH"
    private const val VERSION: Int = 1

    public fun encode(chain: TickHashChain): ByteArray {
        val entries = chain.export()
        val out = mutableListOf<Byte>()

        fun putInt(value: Int) {
            for (shift in 24 downTo 0 step 8) out.add((value ushr shift).toByte())
        }

        fun putLong(value: Long) {
            for (shift in 56 downTo 0 step 8) out.add((value ushr shift).toByte())
        }

        fun putVarint(value: Long) {
            var remaining = value
            while (true) {
                val bits = (remaining and 0x7F).toInt()
                remaining = remaining ushr 7
                if (remaining == 0L) {
                    out.add(bits.toByte())
                    break
                }
                out.add((bits or 0x80).toByte())
            }
        }
        putInt(MAGIC)
        out.add(VERSION.toByte())
        putVarint(entries.size.toLong())
        var previousTick = 0L
        for ((index, entry) in entries.withIndex()) {
            val (tick, chainValue) = entry
            if (index == 0) putVarint(tick) else putVarint(tick - previousTick)
            previousTick = tick
            putLong(chainValue)
        }
        val body = out.toByteArray()
        val crc = Checksums.crc32(body)
        val result = ByteArray(body.size + 4)
        body.copyInto(result)
        for (i in 0 until 4) {
            result[body.size + i] = (crc ushr (24 - 8 * i)).toByte()
        }
        return result
    }

    /** Decodes an export; throws IllegalArgumentException on corruption. */
    public fun decode(bytes: ByteArray): List<Pair<Long, Long>> {
        require(bytes.size >= 4 + 1 + 1 + 4) { "hash chain payload too short" }
        val body = bytes.copyOf(bytes.size - 4)
        var storedCrc = 0
        for (i in 0 until 4) {
            storedCrc = (storedCrc shl 8) or (bytes[bytes.size - 4 + i].toInt() and 0xFF)
        }
        require(Checksums.crc32(body) == storedCrc) { "hash chain CRC mismatch" }
        var pos = 0

        fun getInt(): Int {
            var value = 0
            repeat(4) { value = (value shl 8) or (body[pos++].toInt() and 0xFF) }
            return value
        }

        fun getLong(): Long {
            var value = 0L
            repeat(8) { value = (value shl 8) or (body[pos++].toLong() and 0xFF) }
            return value
        }

        fun getVarint(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                require(pos < body.size) { "truncated varint" }
                val byte = body[pos++].toInt() and 0xFF
                value = value or ((byte and 0x7F).toLong() shl shift)
                if (byte and 0x80 == 0) break
                shift += 7
                require(shift < 64) { "varint too long" }
            }
            return value
        }
        require(getInt() == MAGIC) { "bad hash chain magic" }
        require(body[pos++].toInt() == VERSION) { "unsupported hash chain version" }
        val count = getVarint()
        require(count in 0..10_000_000) { "implausible entry count" }
        val entries = mutableListOf<Pair<Long, Long>>()
        var tick = 0L
        for (index in 0 until count) {
            val delta = getVarint()
            tick = if (index == 0L) delta else tick + delta
            entries.add(tick to getLong())
        }
        require(pos == body.size) { "trailing bytes in hash chain payload" }
        return entries
    }
}

package dev.ma3d.kmp

// Simulation time as integer ticks plus stable (cross-platform) hashing.
//
// Tick time is exact: a 60 Hz simulation advances by exactly one tick, never
// by 0.016666668f. Hashing here is FNV-1a / Murmur-style integer mixing with
// fixed constants, so state hashes match on every platform — the property
// desync detection and replay verification are built on.

/** A duration measured in simulation ticks at a declared tick rate. */
public data class TickDuration(
    public val ticks: Long,
) : Comparable<TickDuration> {
    public operator fun plus(other: TickDuration): TickDuration = TickDuration(ticks + other.ticks)

    public operator fun minus(other: TickDuration): TickDuration = TickDuration(ticks - other.ticks)

    public operator fun times(scale: Int): TickDuration = TickDuration(ticks * scale)

    public operator fun unaryMinus(): TickDuration = TickDuration(-ticks)

    override fun compareTo(other: TickDuration): Int = ticks.compareTo(other.ticks)

    /** Whole seconds at [ticksPerSecond], truncating toward zero. */
    public fun toWholeSeconds(ticksPerSecond: Int): Long {
        require(ticksPerSecond > 0) { "ticksPerSecond must be > 0" }
        return ticks / ticksPerSecond
    }

    /** Milliseconds at [ticksPerSecond]; integer math, truncates toward zero. */
    public fun toMillis(ticksPerSecond: Int): Long {
        require(ticksPerSecond > 0) { "ticksPerSecond must be > 0" }
        return ticks * 1000L / ticksPerSecond
    }

    /** Fractional seconds for presentation only; never feed back into simulation. */
    public fun toSecondsDouble(ticksPerSecond: Int): Double {
        require(ticksPerSecond > 0) { "ticksPerSecond must be > 0" }
        return ticks.toDouble() / ticksPerSecond
    }

    public companion object {
        public val ZERO: TickDuration = TickDuration(0L)

        public fun ofSeconds(
            seconds: Long,
            ticksPerSecond: Int,
        ): TickDuration {
            require(ticksPerSecond > 0) { "ticksPerSecond must be > 0" }
            return TickDuration(seconds * ticksPerSecond)
        }

        public fun ofMillis(
            millis: Long,
            ticksPerSecond: Int,
        ): TickDuration {
            require(ticksPerSecond > 0) { "ticksPerSecond must be > 0" }
            return TickDuration(millis * ticksPerSecond / 1000L)
        }
    }
}

/**
 * Fixed-timestep accumulator: converts variable frame times into a whole
 * number of simulation ticks, carrying the remainder. Pure integer math when
 * fed nanoseconds, so pacing decisions are reproducible in tests.
 */
public class FixedStepAccumulator(
    public val ticksPerSecond: Int,
    public val maxTicksPerFrame: Int = 5,
) {
    init {
        require(ticksPerSecond > 0) { "ticksPerSecond must be > 0" }
        require(maxTicksPerFrame > 0) { "maxTicksPerFrame must be > 0" }
    }

    /** Nanoseconds per tick, rounded down; the remainder accumulates exactly. */
    public val nanosPerTick: Long = 1_000_000_000L / ticksPerSecond

    private var accumulatedNanos: Long = 0L

    public var totalTicks: Long = 0L
        private set

    /** Time discarded because a frame exceeded [maxTicksPerFrame] (spiral-of-death guard). */
    public var droppedNanos: Long = 0L
        private set

    /**
     * Feeds one frame's elapsed time and returns how many ticks to simulate.
     * Excess time beyond the cap is dropped and accounted in [droppedNanos].
     */
    public fun advance(frameNanos: Long): Int {
        require(frameNanos >= 0) { "frameNanos must be >= 0" }
        accumulatedNanos += frameNanos
        var ticks = (accumulatedNanos / nanosPerTick).toInt()
        if (ticks > maxTicksPerFrame) {
            droppedNanos += accumulatedNanos - maxTicksPerFrame.toLong() * nanosPerTick
            ticks = maxTicksPerFrame
            accumulatedNanos = 0L
        } else {
            accumulatedNanos -= ticks.toLong() * nanosPerTick
        }
        totalTicks += ticks
        return ticks
    }

    /** Interpolation factor in [0, 1): how far render time is past the last tick. */
    public fun alpha(): Double = accumulatedNanos.toDouble() / nanosPerTick

    public fun remainderNanos(): Long = accumulatedNanos

    public fun reset() {
        accumulatedNanos = 0L
        totalTicks = 0L
        droppedNanos = 0L
    }
}

/** A deadline/cooldown measured in ticks; the gameplay replacement for wall time. */
public class TickTimer(
    public val durationTicks: Long,
) {
    init {
        require(durationTicks >= 0) { "durationTicks must be >= 0" }
    }

    public var elapsedTicks: Long = 0L
        private set

    public val isFinished: Boolean get() = elapsedTicks >= durationTicks
    public val remainingTicks: Long get() = maxOf(0L, durationTicks - elapsedTicks)

    /** Advances by [ticks]; returns true on the tick the timer finishes. */
    public fun advance(ticks: Long = 1L): Boolean {
        require(ticks >= 0) { "ticks must be >= 0" }
        val wasFinished = isFinished
        elapsedTicks += ticks
        return !wasFinished && isFinished
    }

    public fun progress(): Fixed =
        if (durationTicks == 0L) {
            Fixed.ONE
        } else {
            Fixed.fromRatio(elapsedTicks.coerceAtMost(durationTicks).toInt(), durationTicks.toInt())
        }

    public fun restart() {
        elapsedTicks = 0L
    }

    public fun finishNow() {
        elapsedTicks = durationTicks
    }
}

/** Stable hashing primitives with fixed constants (never platform hash seeds). */
public object StableHash {
    public const val FNV_OFFSET_BASIS_64: Long = -3750763034362895579L
    public const val FNV_PRIME_64: Long = 1099511628211L
    public const val FNV_OFFSET_BASIS_32: Int = -2128831035
    public const val FNV_PRIME_32: Int = 16777619

    public fun fnv1a64(bytes: ByteArray): Long {
        var hash = FNV_OFFSET_BASIS_64
        for (b in bytes) {
            hash = hash xor (b.toLong() and 0xFF)
            hash *= FNV_PRIME_64
        }
        return hash
    }

    public fun fnv1a32(bytes: ByteArray): Int {
        var hash = FNV_OFFSET_BASIS_32
        for (b in bytes) {
            hash = hash xor (b.toInt() and 0xFF)
            hash *= FNV_PRIME_32
        }
        return hash
    }

    /** FNV-1a over UTF-8 bytes; equal strings hash equally on every platform. */
    public fun fnv1a64(text: String): Long = fnv1a64(text.encodeToByteArray())

    public fun fnv1a32(text: String): Int = fnv1a32(text.encodeToByteArray())

    /** MurmurHash3-style finalizer: avalanches a weakly mixed accumulator. */
    public fun mix64(value: Long): Long {
        var z = value
        z = z xor (z ushr 33)
        z *= -49064778989728563L
        z = z xor (z ushr 33)
        z *= -4265267296055464877L
        return z xor (z ushr 33)
    }

    public fun mix32(value: Int): Int {
        var z = value
        z = z xor (z ushr 16)
        z *= -2048144789
        z = z xor (z ushr 13)
        z *= -1028477379
        return z xor (z ushr 16)
    }

    /** Order-sensitive combine, for hashing structured state field by field. */
    public fun combine(
        accumulator: Long,
        value: Long,
    ): Long = mix64(accumulator xor (value + -7046029254386353131L + (accumulator shl 6) + (accumulator ushr 2)))

    /** CRC-32 (IEEE) table-free bitwise implementation; small and exact. */
    public fun crc32(bytes: ByteArray): Int {
        var crc = -1
        for (b in bytes) {
            crc = crc xor (b.toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor -306674912 else crc ushr 1
            }
        }
        return crc xor -1
    }

    public fun adler32(bytes: ByteArray): Int {
        var a = 1
        var b = 0
        for (byte in bytes) {
            a = (a + (byte.toInt() and 0xFF)) % 65521
            b = (b + a) % 65521
        }
        return (b shl 16) or a
    }
}

/**
 * Incremental state hasher: feed fields in a canonical order, read [result].
 * Two simulations that fed the same fields get the same hash anywhere.
 */
public class StateHasher {
    private var accumulator: Long = StableHash.FNV_OFFSET_BASIS_64

    public var fieldCount: Long = 0L
        private set

    public fun addLong(value: Long): StateHasher {
        mixLong(value)
        fieldCount++
        return this
    }

    private fun mixLong(value: Long) {
        var v = value
        repeat(8) {
            accumulator = accumulator xor (v and 0xFF)
            accumulator *= StableHash.FNV_PRIME_64
            v = v ushr 8
        }
    }

    public fun addInt(value: Int): StateHasher = addLong(value.toLong())

    public fun addBoolean(value: Boolean): StateHasher = addLong(if (value) 1L else 0L)

    public fun addFixed(value: Fixed): StateHasher = addLong(value.raw.toLong())

    public fun addFixedVec2(value: FixedVec2): StateHasher {
        mixLong(value.x.raw.toLong())
        mixLong(value.y.raw.toLong())
        fieldCount++
        return this
    }

    public fun addFixedVec3(value: FixedVec3): StateHasher {
        mixLong(value.x.raw.toLong())
        mixLong(value.y.raw.toLong())
        mixLong(value.z.raw.toLong())
        fieldCount++
        return this
    }

    public fun addString(text: String): StateHasher {
        val bytes = text.encodeToByteArray()
        mixLong(bytes.size.toLong())
        for (b in bytes) {
            accumulator = accumulator xor (b.toLong() and 0xFF)
            accumulator *= StableHash.FNV_PRIME_64
        }
        fieldCount++
        return this
    }

    public fun addBytes(bytes: ByteArray): StateHasher {
        mixLong(bytes.size.toLong())
        for (b in bytes) {
            accumulator = accumulator xor (b.toLong() and 0xFF)
            accumulator *= StableHash.FNV_PRIME_64
        }
        fieldCount++
        return this
    }

    /** Final avalanched hash. Does not reset; call [reset] to reuse. */
    public fun result(): Long = StableHash.mix64(accumulator)

    public fun reset() {
        accumulator = StableHash.FNV_OFFSET_BASIS_64
        fieldCount = 0L
    }
}

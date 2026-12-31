package dev.ma3d.kmp

/**
 * Deterministic random number generators for common code.
 *
 * All generators are integer-only, so a seed produces the same stream on
 * every platform: replays, procedural generation and lockstep networking all
 * depend on that. None of these are cryptographically secure.
 */
public interface DeterministicRng {
    public fun nextLong(): Long

    public fun nextInt(): Int = (nextLong() ushr 32).toInt()

    /** Uniform in [0, bound); rejection sampling avoids modulo bias. */
    public fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be > 0" }
        if (bound and (bound - 1) == 0) {
            return (nextLong() ushr 33).toInt() and (bound - 1)
        }
        val limit = Int.MAX_VALUE - (Int.MAX_VALUE % bound + 1) % bound
        while (true) {
            val candidate = nextInt() ushr 1
            if (candidate <= limit) return candidate % bound
        }
    }

    public fun nextIntIn(
        from: Int,
        until: Int,
    ): Int {
        require(from < until) { "empty range [$from, $until)" }
        val span = until.toLong() - from
        require(span <= Int.MAX_VALUE) { "range too wide" }
        return from + nextInt(span.toInt())
    }

    public fun nextLong(bound: Long): Long {
        require(bound > 0) { "bound must be > 0" }
        if (bound and (bound - 1) == 0L) {
            return nextLong() and (bound - 1)
        }
        var bits = nextLong() ushr 1
        var value = bits % bound
        while (bits - value + (bound - 1) < 0) {
            bits = nextLong() ushr 1
            value = bits % bound
        }
        return value
    }

    /** Uniform in [0, 1) with 24 bits of precision, exactly representable. */
    public fun nextFloat(): Float = (nextLong() ushr 40).toFloat() / (1 shl 24).toFloat()

    /** Uniform in [0, 1) with 53 bits of precision. */
    public fun nextDouble(): Double = (nextLong() ushr 11).toDouble() / (1L shl 53).toDouble()

    public fun nextBoolean(): Boolean = nextLong() < 0

    /** True with probability [p] (clamped semantics: p<=0 never, p>=1 always). */
    public fun chance(p: Double): Boolean =
        when {
            p <= 0.0 -> false
            p >= 1.0 -> true
            else -> nextDouble() < p
        }

    /** Uniform fixed-point value in [0, 1). */
    public fun nextFixed(): Fixed = Fixed((nextLong() ushr 48).toInt())

    public fun nextFixedIn(
        from: Fixed,
        until: Fixed,
    ): Fixed {
        require(from < until) { "empty fixed range" }
        return from + (until - from) * nextFixed()
    }

    public fun fillBytes(target: ByteArray) {
        var i = 0
        while (i < target.size) {
            var chunk = nextLong()
            var j = 0
            while (j < 8 && i < target.size) {
                target[i] = chunk.toByte()
                chunk = chunk ushr 8
                i++
                j++
            }
        }
    }

    public fun <T> pick(items: List<T>): T {
        require(items.isNotEmpty()) { "cannot pick from an empty list" }
        return items[nextInt(items.size)]
    }

    /** Fisher-Yates shuffle in place; deterministic for a given seed/state. */
    public fun <T> shuffle(items: MutableList<T>) {
        for (i in items.size - 1 downTo 1) {
            val j = nextInt(i + 1)
            val tmp = items[i]
            items[i] = items[j]
            items[j] = tmp
        }
    }

    public fun shuffle(values: IntArray) {
        for (i in values.size - 1 downTo 1) {
            val j = nextInt(i + 1)
            val tmp = values[i]
            values[i] = values[j]
            values[j] = tmp
        }
    }

    /** k distinct indices from [0, n) via partial Fisher-Yates, in draw order. */
    public fun sampleIndices(
        n: Int,
        k: Int,
    ): IntArray {
        require(n >= 0 && k in 0..n) { "need 0 <= k <= n" }
        val pool = IntArray(n) { it }
        for (i in 0 until k) {
            val j = i + nextInt(n - i)
            val tmp = pool[i]
            pool[i] = pool[j]
            pool[j] = tmp
        }
        return pool.copyOf(k)
    }
}

/** Index chosen with probability proportional to its (non-negative) weight. */
public fun DeterministicRng.weightedIndex(weights: DoubleArray): Int {
    require(weights.isNotEmpty()) { "weights must not be empty" }
    var total = 0.0
    for (w in weights) {
        require(w >= 0.0 && w.isFinite()) { "weights must be finite and >= 0" }
        total += w
    }
    require(total > 0.0) { "at least one weight must be positive" }
    var roll = nextDouble() * total
    for (i in weights.indices) {
        roll -= weights[i]
        if (roll < 0.0) return i
    }
    return weights.size - 1
}

/** Approximately normal sample (Irwin-Hall, 12 uniforms): mean 0, sd 1. */
public fun DeterministicRng.nextGaussianApprox(): Double {
    var sum = 0.0
    repeat(12) { sum += nextDouble() }
    return sum - 6.0
}

/** Point uniformly distributed in the unit disc (rejection sampling). */
public fun DeterministicRng.nextInUnitDisc(): FixedVec2 {
    while (true) {
        val x = nextFixedIn(-Fixed.ONE, Fixed.ONE)
        val y = nextFixedIn(-Fixed.ONE, Fixed.ONE)
        if (x * x + y * y <= Fixed.ONE) return FixedVec2(x, y)
    }
}

/** Random unit direction in the plane, via a uniform angle. */
public fun DeterministicRng.nextDirection2(): FixedVec2 {
    val angle = Fixed((nextLong() ushr 48).toInt()) * Fixed.TAU
    return FixedVec2.fromAngle(angle)
}

/** SplitMix64: tiny, fast, and the standard seeder for the other generators. */
public class SplitMix64(
    seed: Long,
) : DeterministicRng {
    private var state: Long = seed

    override fun nextLong(): Long {
        state += GOLDEN_GAMMA
        var z = state
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    /** Independent child stream; the parent advances by one step. */
    public fun fork(): SplitMix64 = SplitMix64(nextLong())

    public companion object {
        public const val GOLDEN_GAMMA: Long = -7046029254386353131L

        /** Stateless hash of a seed and a stream id, for per-entity streams. */
        public fun streamSeed(
            seed: Long,
            stream: Long,
        ): Long {
            var z = seed + stream * GOLDEN_GAMMA
            z = (z xor (z ushr 30)) * -4658895280553007687L
            z = (z xor (z ushr 27)) * -7723592293110705685L
            return z xor (z ushr 31)
        }
    }
}

/** xoshiro256** : the workhorse generator for gameplay and procedural content. */
public class Xoshiro256StarStar(
    seed: Long,
) : DeterministicRng {
    private val s: LongArray = LongArray(4)

    init {
        val seeder = SplitMix64(seed)
        for (i in 0 until 4) s[i] = seeder.nextLong()
        if (s.all { it == 0L }) s[0] = SplitMix64.GOLDEN_GAMMA
    }

    private constructor(state: LongArray) : this(0L) {
        state.copyInto(s)
    }

    override fun nextLong(): Long {
        val result = rotateLeft(s[1] * 5, 7) * 9
        val t = s[1] shl 17
        s[2] = s[2] xor s[0]
        s[3] = s[3] xor s[1]
        s[1] = s[1] xor s[2]
        s[0] = s[0] xor s[3]
        s[2] = s[2] xor t
        s[3] = rotateLeft(s[3], 45)
        return result
    }

    /** Snapshot of the 256-bit state, for save games and replay checkpoints. */
    public fun stateSnapshot(): LongArray = s.copyOf()

    public fun restore(state: LongArray) {
        require(state.size == 4) { "xoshiro256 state needs 4 longs" }
        require(state.any { it != 0L }) { "xoshiro256 state must not be all zero" }
        state.copyInto(s)
    }

    /** Jump ahead 2^128 steps: non-overlapping substreams for parallel jobs. */
    public fun jump() {
        val jumpPolynomial =
            longArrayOf(
                0x180ec6d33cfd0abaUL.toLong(),
                0xd5a61266f0c9392cUL.toLong(),
                0xa9582618e03fc9aaUL.toLong(),
                0x39abdc4529b1661cUL.toLong(),
            )
        applyJump(jumpPolynomial)
    }

    /** Jump ahead 2^192 steps, for splitting streams across machines. */
    public fun longJump() {
        val jumpPolynomial =
            longArrayOf(
                0x76e15d3efefdcbbfUL.toLong(),
                0xc5004e441c522fb3UL.toLong(),
                0x77710069854ee241UL.toLong(),
                0x39109bb02acbe635UL.toLong(),
            )
        applyJump(jumpPolynomial)
    }

    private fun applyJump(polynomial: LongArray) {
        val accumulated = LongArray(4)
        for (word in polynomial) {
            for (bit in 0 until 64) {
                if (word and (1L shl bit) != 0L) {
                    for (i in 0 until 4) accumulated[i] = accumulated[i] xor s[i]
                }
                nextLong()
            }
        }
        accumulated.copyInto(s)
    }

    public fun fork(): Xoshiro256StarStar {
        val child = Xoshiro256StarStar(s.copyOf())
        child.jump()
        return child
    }

    private fun rotateLeft(
        value: Long,
        bits: Int,
    ): Long = (value shl bits) or (value ushr (64 - bits))
}

/** PCG32: small state, good quality, handy for per-particle streams. */
public class Pcg32(
    seed: Long,
    sequence: Long = 54L,
) : DeterministicRng {
    private var state: Long = 0L
    private val increment: Long = (sequence shl 1) or 1L

    init {
        nextIntRaw()
        state += seed
        nextIntRaw()
    }

    private fun nextIntRaw(): Int {
        val old = state
        state = old * MULTIPLIER + increment
        val xorshifted = (((old ushr 18) xor old) ushr 27).toInt()
        val rotation = (old ushr 59).toInt()
        return (xorshifted ushr rotation) or (xorshifted shl (-rotation and 31))
    }

    override fun nextLong(): Long {
        val high = nextIntRaw().toLong() shl 32
        val low = nextIntRaw().toLong() and 0xFFFFFFFFL
        return high or low
    }

    override fun nextInt(): Int = nextIntRaw()

    public companion object {
        public const val MULTIPLIER: Long = 6364136223846793005L
    }
}

/**
 * Counter-based RNG (Philox-style multiply-xor): the n-th value is a pure
 * function of (seed, n), so any worker can compute any element without
 * coordinating stream state. Ideal for parallel procedural generation.
 */
public class CounterRng(
    public val seed: Long,
) {
    public fun valueAt(index: Long): Long {
        var z = seed + index * SplitMix64.GOLDEN_GAMMA
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    public fun intAt(
        index: Long,
        bound: Int,
    ): Int {
        require(bound > 0) { "bound must be > 0" }
        return ((valueAt(index) ushr 33) % bound).toInt()
    }

    public fun floatAt(index: Long): Float = (valueAt(index) ushr 40).toFloat() / (1 shl 24).toFloat()

    public fun fixedAt(index: Long): Fixed = Fixed((valueAt(index) ushr 48).toInt())

    /** 2D lattice value, for value noise and terrain heightfields. */
    public fun latticeValue(
        x: Int,
        y: Int,
    ): Long = valueAt(x.toLong() * 0x9E3779B97F4A7C15uL.toLong() xor y.toLong())

    public fun latticeFixed(
        x: Int,
        y: Int,
    ): Fixed = Fixed((latticeValue(x, y) ushr 48).toInt())
}

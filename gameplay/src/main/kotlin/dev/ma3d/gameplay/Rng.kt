package dev.ma3d.gameplay

import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Deterministic random number generation for gameplay.
 *
 * SplitMix64 core: tiny, fast, passes the usual statistical smoke tests and,
 * most importantly here, produces identical sequences on every JVM for a
 * given seed, so loot rolls, spawns and AI wander are replayable. Streams
 * can be forked per system so adding a roll in one system does not shift
 * every other system's sequence.
 */
public class DeterministicRng(
    seed: Long,
) {
    private var state: Long = seed

    public var seed: Long = seed
        private set

    public fun reseed(newSeed: Long) {
        seed = newSeed
        state = newSeed
    }

    /** Next 64-bit value (SplitMix64). */
    public fun nextLong(): Long {
        state += GOLDEN_GAMMA
        var z = state
        z = (z xor (z ushr 30)) * MIX_A
        z = (z xor (z ushr 27)) * MIX_B
        return z xor (z ushr 31)
    }

    /** Uniform int in [0, bound). Rejection sampling avoids modulo bias. */
    public fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be > 0, got $bound" }
        if (bound == 1) return 0
        val limit = Long.MAX_VALUE - (Long.MAX_VALUE % bound)
        while (true) {
            val candidate = nextLong() ushr 1
            if (candidate < limit) return (candidate % bound).toInt()
        }
    }

    /** Uniform int in [min, max] inclusive. */
    public fun nextIntInRange(
        min: Int,
        max: Int,
    ): Int {
        require(max >= min) { "max ($max) < min ($min)" }
        val span = max.toLong() - min.toLong() + 1L
        require(span <= Int.MAX_VALUE) { "range too large: $span" }
        return min + nextInt(span.toInt())
    }

    /** Uniform float in [0, 1) with 24 bits of precision. */
    public fun nextFloat(): Float = (nextLong() ushr 40).toFloat() / (1 shl 24).toFloat()

    /** Uniform float in [min, max). */
    public fun nextFloatInRange(
        min: Float,
        max: Float,
    ): Float {
        require(min.isFinite() && max.isFinite() && max >= min) {
            "invalid float range [$min, $max)"
        }
        return min + nextFloat() * (max - min)
    }

    public fun nextBoolean(): Boolean = (nextLong() and 1L) == 1L

    /** True with probability [probability] (clamped to [0, 1]). */
    public fun chance(probability: Float): Boolean {
        require(probability.isFinite()) { "probability must be finite" }
        return nextFloat() < probability.coerceIn(0f, 1f)
    }

    /** Standard normal sample via Box-Muller (one of the pair; deterministic). */
    public fun nextGaussian(
        mean: Float = 0f,
        standardDeviation: Float = 1f,
    ): Float {
        require(standardDeviation.isFinite() && standardDeviation >= 0f) {
            "standardDeviation must be >= 0, got $standardDeviation"
        }
        var u1 = nextFloat()
        if (u1 < 1e-9f) u1 = 1e-9f
        val u2 = nextFloat()
        val magnitude = sqrt(-2f * ln(u1))
        val angle = 2f * PI_F * u2
        return mean + standardDeviation * magnitude * kotlin.math.cos(angle)
    }

    /** Random element, or null for an empty list. */
    public fun <T> pick(items: List<T>): T? = if (items.isEmpty()) null else items[nextInt(items.size)]

    /** Fisher-Yates shuffle into a new list; input untouched. */
    public fun <T> shuffled(items: List<T>): List<T> {
        val copy = items.toMutableList()
        for (i in copy.size - 1 downTo 1) {
            val j = nextInt(i + 1)
            val tmp = copy[i]
            copy[i] = copy[j]
            copy[j] = tmp
        }
        return copy
    }

    /** Weighted pick: index chosen proportionally to [weights] (all >= 0). */
    public fun weightedIndex(weights: List<Float>): Int {
        require(weights.isNotEmpty()) { "weights must not be empty" }
        var total = 0f
        for (weight in weights) {
            require(weight.isFinite() && weight >= 0f) { "weights must be >= 0, got $weight" }
            total += weight
        }
        require(total > 0f) { "at least one weight must be positive" }
        var roll = nextFloat() * total
        for ((index, weight) in weights.withIndex()) {
            roll -= weight
            if (roll < 0f) return index
        }
        return weights.lastIndex
    }

    /**
     * Forks an independent stream derived from this one. The parent advances
     * by one step, so forks differ from each other and from the parent.
     */
    public fun fork(streamId: Long = 0L): DeterministicRng = DeterministicRng(nextLong() xor (streamId * GOLDEN_GAMMA))

    /** Snapshot of the internal state, for save games. */
    public fun stateSnapshot(): Long = state

    public fun restoreState(snapshot: Long) {
        state = snapshot
    }

    public companion object {
        private const val GOLDEN_GAMMA: Long = -7046029254386353131L
        private const val MIX_A: Long = -4658895280553007687L
        private const val MIX_B: Long = -7723592293110705685L
        private const val PI_F: Float = 3.141592653589793f

        /** Hashes a string seed (FNV-1a) into an RNG. */
        public fun fromString(seedText: String): DeterministicRng {
            var hash = -3750763034362895579L
            for (char in seedText) {
                hash = hash xor char.code.toLong()
                hash *= 1099511628211L
            }
            return DeterministicRng(hash)
        }
    }
}

/** Dice helpers built on [DeterministicRng] (tabletop-style rolls). */
public object Dice {
    public fun roll(
        rng: DeterministicRng,
        sides: Int,
        count: Int = 1,
        modifier: Int = 0,
    ): Int {
        require(sides > 0) { "sides must be > 0, got $sides" }
        require(count > 0) { "count must be > 0, got $count" }
        var sum = modifier
        repeat(count) { sum += rng.nextInt(sides) + 1 }
        return sum
    }

    /** Parses and rolls notation like "2d6+3", "d20", "3d8-1". */
    public fun rollNotation(
        rng: DeterministicRng,
        notation: String,
    ): Int {
        val trimmed = notation.trim().lowercase()
        val match =
            NOTATION.matchEntire(trimmed)
                ?: throw IllegalArgumentException("invalid dice notation: $notation")
        val count = match.groupValues[1].ifEmpty { "1" }.toInt()
        val sides = match.groupValues[2].toInt()
        val modifier = match.groupValues[3].ifEmpty { "0" }.toInt()
        return roll(rng, sides, count, modifier)
    }

    /** Minimum/maximum possible results of a notation string. */
    public fun notationRange(notation: String): IntRange {
        val trimmed = notation.trim().lowercase()
        val match =
            NOTATION.matchEntire(trimmed)
                ?: throw IllegalArgumentException("invalid dice notation: $notation")
        val count = match.groupValues[1].ifEmpty { "1" }.toInt()
        val sides = match.groupValues[2].toInt()
        val modifier = match.groupValues[3].ifEmpty { "0" }.toInt()
        return (count + modifier)..(count * sides + modifier)
    }

    private val NOTATION: Regex = Regex("""(\d*)d(\d+)([+-]\d+)?""")
}

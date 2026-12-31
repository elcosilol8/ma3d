package dev.ma3d.kmp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

// Probability distributions and sampling helpers over DeterministicRng.
// Everything is seeded and reproducible; transcendental functions mean the
// last bits may differ between platform libms, so use these for content
// generation and gameplay feel, not for lockstep-critical state (use Fixed
// arithmetic there).

/**
 * Stateful distribution sampler wrapping a [DeterministicRng]; the Gaussian
 * spare value is part of the state, so [resetSpare] matters for replays that
 * reseed the underlying generator.
 */
public class Distributions(
    private val rng: DeterministicRng,
) {
    private var gaussianSpare: Double? = null

    public fun resetSpare() {
        gaussianSpare = null
    }

    /** Standard normal via Box-Muller (polar spare cached between calls). */
    public fun nextGaussian(): Double {
        gaussianSpare?.let {
            gaussianSpare = null
            return it
        }
        var u: Double
        do {
            u = rng.nextDouble()
        } while (u <= 0.0)
        val v = rng.nextDouble()
        val radius = sqrt(-2.0 * ln(u))
        val theta = 2.0 * PI * v
        gaussianSpare = radius * sin(theta)
        return radius * cos(theta)
    }

    public fun nextGaussian(
        mean: Double,
        stdDev: Double,
    ): Double {
        require(stdDev >= 0.0) { "stdDev must be >= 0" }
        return mean + nextGaussian() * stdDev
    }

    /** Gaussian clamped to [min, max]; clamping (not rejection) keeps draw count fixed. */
    public fun nextGaussianClamped(
        mean: Double,
        stdDev: Double,
        min: Double,
        max: Double,
    ): Double {
        require(min <= max) { "min must be <= max" }
        return nextGaussian(mean, stdDev).coerceIn(min, max)
    }

    /** Exponential with the given mean (inter-arrival times, lifetimes). */
    public fun nextExponential(mean: Double): Double {
        require(mean > 0.0) { "mean must be > 0" }
        var u: Double
        do {
            u = rng.nextDouble()
        } while (u <= 0.0)
        return -ln(u) * mean
    }

    /** Poisson count for rate [lambda]; Knuth for small lambda, normal approx beyond. */
    public fun nextPoisson(lambda: Double): Int {
        require(lambda > 0.0) { "lambda must be > 0" }
        if (lambda > 64.0) {
            val approx = nextGaussian(lambda, sqrt(lambda))
            return maxOf(0, approx.toInt())
        }
        val limit = exp(-lambda)
        var count = 0
        var product = 1.0
        do {
            count++
            product *= rng.nextDouble()
        } while (product > limit)
        return count - 1
    }

    /** Binomial(n, p) by direct Bernoulli sum; fine for the small n games use. */
    public fun nextBinomial(
        trials: Int,
        probability: Double,
    ): Int {
        require(trials >= 0) { "trials must be >= 0" }
        require(probability in 0.0..1.0) { "probability must be in [0,1]" }
        var successes = 0
        repeat(trials) {
            if (rng.nextDouble() < probability) successes++
        }
        return successes
    }

    /** Triangular distribution on [min, max] peaking at [mode]. */
    public fun nextTriangular(
        min: Double,
        mode: Double,
        max: Double,
    ): Double {
        require(min <= mode && mode <= max && min < max) { "need min <= mode <= max and min < max" }
        val u = rng.nextDouble()
        val cut = (mode - min) / (max - min)
        return if (u < cut) {
            min + sqrt(u * (max - min) * (mode - min))
        } else {
            max - sqrt((1.0 - u) * (max - min) * (max - mode))
        }
    }

    /** Power-law-ish value in [min, max]: exponent > 1 biases toward min. */
    public fun nextPowerCurve(
        min: Double,
        max: Double,
        exponent: Double,
    ): Double {
        require(min <= max) { "min must be <= max" }
        require(exponent > 0.0) { "exponent must be > 0" }
        return min + (max - min) * rng.nextDouble().pow(exponent)
    }

    /** Uniform point in a disc of [radius] (sqrt keeps density uniform). */
    public fun nextPointInDisc(radius: Float): Vec2f {
        require(radius >= 0f) { "radius must be >= 0" }
        val angle = rng.nextDouble() * 2.0 * PI
        val distance = radius * sqrt(rng.nextDouble())
        return Vec2f((distance * cos(angle)).toFloat(), (distance * sin(angle)).toFloat())
    }

    /** Uniform point on a sphere surface of [radius]. */
    public fun nextPointOnSphere(radius: Float): Vec3f {
        require(radius >= 0f) { "radius must be >= 0" }
        val z = rng.nextDouble() * 2.0 - 1.0
        val angle = rng.nextDouble() * 2.0 * PI
        val ring = sqrt(maxOf(0.0, 1.0 - z * z))
        return Vec3f(
            (radius * ring * cos(angle)).toFloat(),
            (radius * ring * sin(angle)).toFloat(),
            (radius * z).toFloat(),
        )
    }

    /** Uniform point inside a sphere of [radius]. */
    public fun nextPointInSphere(radius: Float): Vec3f {
        val direction = nextPointOnSphere(1f)
        val distance = radius * rng.nextDouble().pow(1.0 / 3.0).toFloat()
        return direction * distance
    }
}

/**
 * Vose alias sampler: O(1) weighted choice after O(n) setup, for loot tables
 * and spawn mixes sampled thousands of times per frame.
 */
public class AliasSampler(
    weights: DoubleArray,
) {
    private val probability: DoubleArray
    private val alias: IntArray

    public val size: Int get() = probability.size

    init {
        require(weights.isNotEmpty()) { "weights must not be empty" }
        var total = 0.0
        for (w in weights) {
            require(w >= 0.0 && w.isFinite()) { "weights must be finite and >= 0" }
            total += w
        }
        require(total > 0.0) { "at least one weight must be > 0" }
        val n = weights.size
        probability = DoubleArray(n)
        alias = IntArray(n) { it }
        val scaled = DoubleArray(n) { weights[it] * n / total }
        val small = ArrayList<Int>()
        val large = ArrayList<Int>()
        for (i in 0 until n) {
            if (scaled[i] < 1.0) small.add(i) else large.add(i)
        }
        while (small.isNotEmpty() && large.isNotEmpty()) {
            val s = small.removeAt(small.size - 1)
            val l = large.removeAt(large.size - 1)
            probability[s] = scaled[s]
            alias[s] = l
            scaled[l] = scaled[l] - (1.0 - scaled[s])
            if (scaled[l] < 1.0) small.add(l) else large.add(l)
        }
        for (i in small) probability[i] = 1.0
        for (i in large) probability[i] = 1.0
    }

    public fun sample(rng: DeterministicRng): Int {
        val column = rng.nextInt(probability.size)
        return if (rng.nextDouble() < probability[column]) column else alias[column]
    }
}

/**
 * Shuffle bag: draws every item exactly once per cycle in shuffled order,
 * the standard trick for music rotation, tetromino-style spawns and dialogue
 * barks that must not repeat back-to-back (optionally enforced across cycles).
 */
public class ShuffleBag<T>(
    items: List<T>,
    private val rng: DeterministicRng,
    private val avoidRepeatAcrossCycles: Boolean = true,
) {
    private val source: List<T> = items.toList()
    private val bag: ArrayList<T> = ArrayList()
    private var lastDrawn: T? = null

    init {
        require(items.isNotEmpty()) { "shuffle bag needs at least one item" }
    }

    public val remainingInCycle: Int get() = bag.size

    public fun draw(): T {
        if (bag.isEmpty()) refill()
        val item = bag.removeAt(bag.size - 1)
        lastDrawn = item
        return item
    }

    public fun drawMany(count: Int): List<T> {
        require(count >= 0) { "count must be >= 0" }
        return List(count) { draw() }
    }

    private fun refill() {
        bag.addAll(source)
        rng.shuffle(bag)
        if (avoidRepeatAcrossCycles && bag.size > 1 && bag[bag.size - 1] == lastDrawn) {
            // Swap the next draw with the far end of the bag.
            val tmp = bag[bag.size - 1]
            bag[bag.size - 1] = bag[0]
            bag[0] = tmp
        }
    }
}

/**
 * Low-discrepancy sequences for stratified sampling (shadow jitter, GI
 * probes, dithering): coverage is far more even than white noise at the
 * same sample count, and the sequence is a pure function of the index.
 */
public object LowDiscrepancy {
    /** Van der Corput radical inverse of [index] in [base], in [0, 1). */
    public fun radicalInverse(
        index: Int,
        base: Int,
    ): Double {
        require(index >= 0) { "index must be >= 0" }
        require(base >= 2) { "base must be >= 2" }
        var remaining = index
        var factor = 1.0 / base
        var result = 0.0
        while (remaining > 0) {
            result += factor * (remaining % base)
            remaining /= base
            factor /= base
        }
        return result
    }

    /** Halton point (bases 2 and 3); index starts at 1 for best coverage. */
    public fun halton2d(index: Int): Vec2f = Vec2f(radicalInverse(index, 2).toFloat(), radicalInverse(index, 3).toFloat())

    /** Halton point in 3D (bases 2, 3, 5). */
    public fun halton3d(index: Int): Vec3f =
        Vec3f(
            radicalInverse(index, 2).toFloat(),
            radicalInverse(index, 3).toFloat(),
            radicalInverse(index, 5).toFloat(),
        )

    /** R2 sequence (plastic constant) 2D point, excellent for blue-noise-ish jitter. */
    public fun r2(index: Int): Vec2f {
        require(index >= 0) { "index must be >= 0" }
        val a1 = 0.7548776662466927
        val a2 = 0.5698402909980532
        return Vec2f(
            ((0.5 + a1 * index) % 1.0).toFloat(),
            ((0.5 + a2 * index) % 1.0).toFloat(),
        )
    }

    /**
     * Stratified samples in [0,1): one jittered sample per stratum, shuffled
     * draw order supplied by [rng] so temporal accumulation stays unbiased.
     */
    public fun stratified1d(
        count: Int,
        rng: DeterministicRng,
    ): DoubleArray {
        require(count > 0) { "count must be > 0" }
        val out = DoubleArray(count) { (it + rng.nextDouble()) / count }
        // Fisher-Yates on the array using the same rng stream.
        for (i in count - 1 downTo 1) {
            val j = rng.nextInt(i + 1)
            val tmp = out[i]
            out[i] = out[j]
            out[j] = tmp
        }
        return out
    }
}

/**
 * Deterministic value noise over an integer lattice, hashed with
 * [StableHash.mix64] so it is identical on every platform (unlike the
 * float-noise in the math module, this one is safe for world generation
 * that must agree between client and server).
 */
public class ValueNoise2d(
    public val seed: Long,
) {
    /** Lattice value in [0, 1) at integer coordinates. */
    public fun lattice(
        x: Int,
        y: Int,
    ): Float {
        var hash = seed
        hash = StableHash.combine(hash, x.toLong())
        hash = StableHash.combine(hash, y.toLong())
        return (hash ushr 40).toFloat() / (1 shl 24).toFloat()
    }

    /** Smooth (smootherstep-interpolated) noise in [0, 1). */
    public fun sample(
        x: Float,
        y: Float,
    ): Float {
        val xi = floorToInt(x)
        val yi = floorToInt(y)
        val xf = x - xi
        val yf = y - yi
        val u = smootherStep(xf)
        val v = smootherStep(yf)
        val top = lerp(lattice(xi, yi), lattice(xi + 1, yi), u)
        val bottom = lerp(lattice(xi, yi + 1), lattice(xi + 1, yi + 1), u)
        return lerp(top, bottom, v)
    }

    /** Fractal Brownian motion: [octaves] layers, each [lacunarity]x frequency. */
    public fun fbm(
        x: Float,
        y: Float,
        octaves: Int,
        lacunarity: Float = 2f,
        gain: Float = 0.5f,
    ): Float {
        require(octaves >= 1) { "octaves must be >= 1" }
        var amplitude = 1f
        var frequency = 1f
        var sum = 0f
        var normalization = 0f
        repeat(octaves) {
            sum += amplitude * sample(x * frequency, y * frequency)
            normalization += amplitude
            amplitude *= gain
            frequency *= lacunarity
        }
        return sum / normalization
    }

    private fun floorToInt(value: Float): Int {
        val truncated = value.toInt()
        return if (value < truncated) truncated - 1 else truncated
    }

    private fun smootherStep(t: Float): Float = t * t * t * (t * (t * 6f - 15f) + 10f)

    private fun lerp(
        a: Float,
        b: Float,
        t: Float,
    ): Float = a + (b - a) * t
}

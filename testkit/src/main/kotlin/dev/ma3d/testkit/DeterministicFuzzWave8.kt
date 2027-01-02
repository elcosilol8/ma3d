package dev.ma3d.testkit

import dev.ma3d.math.DetHash64
import dev.ma3d.math.DetRng
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedVec2
import dev.ma3d.math.FixedVec3

// Wave 8 depth: deterministic property testing for simulation code. Every
// generated case comes from a seeded DetRng, failures shrink to a minimal
// repro, and the seed is part of the report — a red CI run reproduces
// locally bit-for-bit.

/** A generator of test values driven by a seeded stream. */
public fun interface DetGen<T> {
    public fun generate(rng: DetRng): T
}

public object DetGens {
    public fun intIn(
        min: Int,
        max: Int,
    ): DetGen<Int> = DetGen { rng -> rng.nextIntIn(min, max) }

    public fun fixedIn(
        min: Fixed32,
        max: Fixed32,
    ): DetGen<Fixed32> = DetGen { rng -> rng.nextFixedIn(min, max) }

    public fun fixed01(): DetGen<Fixed32> = DetGen { rng -> rng.nextFixed01() }

    public fun boolean(probability: Fixed32 = Fixed32.HALF): DetGen<Boolean> = DetGen { rng -> rng.nextBoolean(probability) }

    public fun vec2(bound: Fixed32 = Fixed32.ofInt(100)): DetGen<FixedVec2> =
        DetGen { rng ->
            FixedVec2(rng.nextFixedIn(-bound, bound), rng.nextFixedIn(-bound, bound))
        }

    public fun vec3(bound: Fixed32 = Fixed32.ofInt(100)): DetGen<FixedVec3> =
        DetGen { rng ->
            FixedVec3(
                rng.nextFixedIn(-bound, bound),
                rng.nextFixedIn(-bound, bound),
                rng.nextFixedIn(-bound, bound),
            )
        }

    public fun <T> listOf(
        element: DetGen<T>,
        minSize: Int = 0,
        maxSize: Int = 16,
    ): DetGen<List<T>> =
        DetGen { rng ->
            val size = rng.nextIntIn(minSize, maxSize)
            List(size) { element.generate(rng) }
        }

    public fun <T> oneOf(options: List<T>): DetGen<T> {
        require(options.isNotEmpty()) { "oneOf needs options" }
        return DetGen { rng -> rng.pick(options) }
    }

    /** Edge-case-biased ints: boundaries appear far more often than chance. */
    public fun edgeInt(): DetGen<Int> =
        DetGen { rng ->
            when (rng.nextInt(8)) {
                0 -> 0
                1 -> 1
                2 -> -1
                3 -> Int.MAX_VALUE
                4 -> Int.MIN_VALUE
                5 -> rng.nextIntIn(-100, 100)
                6 -> rng.nextIntIn(-1_000_000, 1_000_000)
                else -> rng.nextUInt()
            }
        }

    public fun edgeFixed(): DetGen<Fixed32> =
        DetGen { rng ->
            when (rng.nextInt(6)) {
                0 -> Fixed32.ZERO
                1 -> Fixed32.ONE
                2 -> -Fixed32.ONE
                3 -> Fixed32(1)
                4 -> Fixed32(-1)
                else -> rng.nextFixedIn(Fixed32.ofInt(-1000), Fixed32.ofInt(1000))
            }
        }
}

public sealed interface DetPropertyResult<T> {
    public data class Passed<T>(
        public val casesRun: Int,
        public val seed: Long,
    ) : DetPropertyResult<T>

    public data class Failed<T>(
        public val seed: Long,
        public val caseIndex: Int,
        public val counterexample: T,
        public val shrunk: T,
        public val message: String,
    ) : DetPropertyResult<T>
}

/**
 * Property runner with shrinking. [shrink] proposes smaller candidates for
 * a failing value; the runner greedily accepts any candidate that still
 * fails, bounded by [maxShrinkSteps].
 */
public class DetProperty<T>(
    public val name: String,
    private val gen: DetGen<T>,
    private val shrink: (T) -> List<T> = { emptyList() },
) {
    public fun check(
        seed: Long = 42L,
        cases: Int = 200,
        maxShrinkSteps: Int = 100,
        property: (T) -> Boolean,
    ): DetPropertyResult<T> {
        require(cases > 0) { "cases must be > 0" }
        val rng = DetRng.named(seed, name)
        for (caseIndex in 0 until cases) {
            val value = gen.generate(rng)
            val failure = runCatching { property(value) }
            val failed = failure.isFailure || failure.getOrDefault(false) == false
            if (failed) {
                val message =
                    failure.exceptionOrNull()?.message ?: "property returned false"
                val shrunk = shrinkValue(value, maxShrinkSteps, property)
                return DetPropertyResult.Failed(seed, caseIndex, value, shrunk, message)
            }
        }
        return DetPropertyResult.Passed(cases, seed)
    }

    private fun shrinkValue(
        initial: T,
        maxSteps: Int,
        property: (T) -> Boolean,
    ): T {
        var current = initial
        var steps = 0
        while (steps < maxSteps) {
            val candidates = shrink(current)
            val better =
                candidates.firstOrNull { candidate ->
                    val result = runCatching { property(candidate) }
                    result.isFailure || result.getOrDefault(false) == false
                } ?: break
            current = better
            steps++
        }
        return current
    }

    /** Throws AssertionError with seed + shrunk repro on failure. */
    public fun assertHolds(
        seed: Long = 42L,
        cases: Int = 200,
        property: (T) -> Boolean,
    ) {
        when (val result = check(seed, cases, property = property)) {
            is DetPropertyResult.Passed -> Unit
            is DetPropertyResult.Failed ->
                throw AssertionError(
                    "property '$name' failed (seed=${result.seed}, case=${result.caseIndex}): " +
                        "${result.message}; shrunk counterexample: ${result.shrunk}",
                )
        }
    }
}

/** Standard shrinkers: toward zero / empty / shorter. */
public object DetShrinkers {
    public fun intTowardZero(value: Int): List<Int> {
        if (value == 0) return emptyList()
        val candidates = mutableListOf(0, value / 2)
        if (value > 1) candidates.add(value - 1)
        if (value < -1) candidates.add(value + 1)
        return candidates.distinct().filter { it != value }
    }

    public fun fixedTowardZero(value: Fixed32): List<Fixed32> {
        if (value.raw == 0) return emptyList()
        return listOf(
            Fixed32.ZERO,
            Fixed32(value.raw / 2),
            Fixed32(value.raw - if (value.raw > 0) 1 else -1),
        ).distinct().filter { it != value }
    }

    public fun <T> listShorter(value: List<T>): List<List<T>> {
        if (value.isEmpty()) return emptyList()
        val candidates = mutableListOf<List<T>>(emptyList(), value.dropLast(1), value.drop(1))
        if (value.size > 2) {
            candidates.add(value.take(value.size / 2))
            candidates.add(value.drop(value.size / 2))
        }
        return candidates.distinct().filter { it.size < value.size }
    }
}

/**
 * Golden-hash regression helper: run a deterministic scenario, compare its
 * hash to the recorded golden. The failure message carries both hashes so
 * CI logs are self-explanatory.
 */
public object GoldenHash {
    public fun assertMatches(
        name: String,
        golden: Long,
        scenario: () -> Long,
    ) {
        val actual = scenario()
        if (actual != golden) {
            throw AssertionError(
                "golden hash mismatch for '$name': expected $golden, got $actual. " +
                    "If the change is intentional, update the golden.",
            )
        }
    }

    public fun hashOf(vararg fields: Long): Long = DetHash64.of(*fields)
}

/**
 * Invariant checker for simulation loops: register named invariants, check
 * them every tick, get the first violation with tick context. Used by
 * soak tests (10k ticks, invariants on) in CI.
 */
public class InvariantChecker {
    private val invariants = mutableListOf<Pair<String, () -> Boolean>>()

    public var checksRun: Long = 0L
        private set
    public var firstViolation: String? = null
        private set

    public fun register(
        name: String,
        invariant: () -> Boolean,
    ): InvariantChecker {
        invariants.add(name to invariant)
        return this
    }

    /** Returns the violated invariant name, or null when all hold. */
    public fun check(tick: Long): String? {
        for ((name, invariant) in invariants) {
            checksRun++
            val holds = runCatching { invariant() }.getOrDefault(false)
            if (!holds) {
                val message = "invariant '$name' violated at tick $tick"
                if (firstViolation == null) firstViolation = message
                return message
            }
        }
        return null
    }

    public fun assertAll(tick: Long) {
        check(tick)?.let { throw AssertionError(it) }
    }

    public val invariantCount: Int get() = invariants.size
}

/**
 * Deterministic soak driver: steps a simulation N ticks with generated
 * inputs, checks invariants, and verifies a second run from the same seed
 * produces the identical hash sequence (the replay contract).
 */
public class SoakDriver(
    public val seed: Long,
) {
    public data class SoakReport(
        public val ticks: Long,
        public val finalHash: Long,
        public val deterministic: Boolean,
        public val firstDivergentTick: Long?,
    )

    public fun run(
        ticks: Long,
        step: (tick: Long, rng: DetRng) -> Long,
    ): SoakReport {
        val firstRun = runOnce(ticks, step)
        val secondRun = runOnce(ticks, step)
        var divergent: Long? = null
        for (index in firstRun.indices) {
            if (firstRun[index] != secondRun[index]) {
                divergent = index.toLong()
                break
            }
        }
        return SoakReport(
            ticks = ticks,
            finalHash = firstRun.lastOrNull() ?: 0L,
            deterministic = divergent == null,
            firstDivergentTick = divergent,
        )
    }

    private fun runOnce(
        ticks: Long,
        step: (tick: Long, rng: DetRng) -> Long,
    ): List<Long> {
        val rng = DetRng.named(seed, "soak")
        val hashes = ArrayList<Long>(ticks.toInt())
        for (tick in 0 until ticks) {
            hashes.add(step(tick, rng))
        }
        return hashes
    }
}

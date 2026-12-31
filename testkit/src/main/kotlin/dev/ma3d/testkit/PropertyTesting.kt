package dev.ma3d.testkit

import kotlin.math.abs

/**
 * Property-based testing: generators produce values from a [SeededRng],
 * properties are checked over many cases, and failures are shrunk toward a
 * minimal counterexample. Fully deterministic for a given seed.
 */
public fun interface Generator<T> {
    public fun generate(rng: SeededRng): T

    /** Smaller variants of [value] to try when shrinking a failure. */
    public fun shrink(value: T): List<T> = emptyList()
}

public object Generators {
    public fun intIn(
        min: Int,
        max: Int,
    ): Generator<Int> =
        object : Generator<Int> {
            override fun generate(rng: SeededRng): Int = rng.nextIntIn(min, max)

            override fun shrink(value: Int): List<Int> {
                val candidates = mutableListOf<Int>()
                if (value != 0) candidates.add(0.coerceIn(min, max))
                if (abs(value) > 1) candidates.add(value / 2)
                if (value > min) candidates.add(value - 1)
                if (value < max && value < 0) candidates.add(value + 1)
                return candidates.distinct().filter { it != value && it in min..max }
            }
        }

    public fun longIn(
        min: Long,
        max: Long,
    ): Generator<Long> =
        object : Generator<Long> {
            override fun generate(rng: SeededRng): Long {
                val span = max - min
                return if (span <= 0) min else min + (rng.nextDouble() * (span + 1)).toLong().coerceAtMost(span)
            }

            override fun shrink(value: Long): List<Long> =
                listOf(0L, value / 2, value - 1).filter { it != value && it in min..max }.distinct()
        }

    public fun floatIn(
        min: Float,
        max: Float,
    ): Generator<Float> =
        object : Generator<Float> {
            override fun generate(rng: SeededRng): Float = min + rng.nextFloat() * (max - min)

            override fun shrink(value: Float): List<Float> = listOf(0f, value / 2f, min).filter { it != value && it in min..max }.distinct()
        }

    public fun boolean(): Generator<Boolean> = Generator { rng -> rng.nextBoolean() }

    public fun stringOf(
        maxLength: Int,
        alphabet: String = "abcXYZ 09_",
    ): Generator<String> =
        object : Generator<String> {
            override fun generate(rng: SeededRng): String {
                val length = rng.nextInt(maxLength + 1)
                return buildString {
                    repeat(length) { append(alphabet[rng.nextInt(alphabet.length)]) }
                }
            }

            override fun shrink(value: String): List<String> {
                if (value.isEmpty()) return emptyList()
                return listOf(
                    "",
                    value.substring(0, value.length / 2),
                    value.dropLast(1),
                    value.drop(1),
                ).filter { it != value }.distinct()
            }
        }

    public fun <T> listOf(
        element: Generator<T>,
        maxSize: Int,
    ): Generator<List<T>> =
        object : Generator<List<T>> {
            override fun generate(rng: SeededRng): List<T> {
                val size = rng.nextInt(maxSize + 1)
                return List(size) { element.generate(rng) }
            }

            override fun shrink(value: List<T>): List<List<T>> {
                if (value.isEmpty()) return emptyList()
                val candidates = mutableListOf<List<T>>()
                candidates.add(emptyList())
                candidates.add(value.subList(0, value.size / 2))
                candidates.add(value.dropLast(1))
                candidates.add(value.drop(1))
                // Shrink individual elements.
                for (i in value.indices) {
                    for (shrunk in element.shrink(value[i])) {
                        candidates.add(value.toMutableList().also { it[i] = shrunk })
                    }
                }
                return candidates.filter { it != value }.distinct()
            }
        }

    public fun <A, B> pair(
        first: Generator<A>,
        second: Generator<B>,
    ): Generator<Pair<A, B>> =
        object : Generator<Pair<A, B>> {
            override fun generate(rng: SeededRng): Pair<A, B> = first.generate(rng) to second.generate(rng)

            override fun shrink(value: Pair<A, B>): List<Pair<A, B>> {
                val candidates = mutableListOf<Pair<A, B>>()
                for (a in first.shrink(value.first)) candidates.add(a to value.second)
                for (b in second.shrink(value.second)) candidates.add(value.first to b)
                return candidates
            }
        }

    public fun <T> oneOf(options: List<T>): Generator<T> {
        require(options.isNotEmpty()) { "oneOf needs options" }
        return Generator { rng -> options[rng.nextInt(options.size)] }
    }

    /** Weighted choice between generators. */
    public fun <T> frequency(weighted: List<Pair<Int, Generator<T>>>): Generator<T> {
        require(weighted.isNotEmpty() && weighted.all { it.first > 0 }) { "bad weights" }
        val total = weighted.sumOf { it.first }
        return Generator { rng ->
            var pick = rng.nextInt(total)
            for ((weight, generator) in weighted) {
                if (pick < weight) return@Generator generator.generate(rng)
                pick -= weight
            }
            weighted.last().second.generate(rng)
        }
    }
}

/** Outcome of a property run. */
public sealed interface PropertyResult<T> {
    public data class Passed<T>(
        public val cases: Int,
        public val seed: Long,
    ) : PropertyResult<T>

    public data class Failed<T>(
        public val counterexample: T,
        public val shrunk: T,
        public val caseIndex: Int,
        public val seed: Long,
        public val message: String?,
        public val shrinkSteps: Int,
    ) : PropertyResult<T>
}

public object PropertyRunner {
    /**
     * Runs [property] over [cases] generated values. A property fails by
     * returning false or throwing. Failures shrink greedily (bounded steps).
     */
    public fun <T> check(
        generator: Generator<T>,
        cases: Int = 200,
        seed: Long = 42L,
        maxShrinkSteps: Int = 200,
        property: (T) -> Boolean,
    ): PropertyResult<T> {
        require(cases > 0) { "cases must be positive" }
        val rng = SeededRng(seed)
        for (caseIndex in 0 until cases) {
            val value = generator.generate(rng)
            val failure = runCatching { property(value) }
            val failed = failure.isFailure || failure.getOrNull() == false
            if (failed) {
                var current = value
                var steps = 0
                var improved = true
                while (improved && steps < maxShrinkSteps) {
                    improved = false
                    for (candidate in generator.shrink(current)) {
                        steps++
                        val candidateResult = runCatching { property(candidate) }
                        if (candidateResult.isFailure || candidateResult.getOrNull() == false) {
                            current = candidate
                            improved = true
                            break
                        }
                        if (steps >= maxShrinkSteps) break
                    }
                }
                return PropertyResult.Failed(
                    counterexample = value,
                    shrunk = current,
                    caseIndex = caseIndex,
                    seed = seed,
                    message = failure.exceptionOrNull()?.message,
                    shrinkSteps = steps,
                )
            }
        }
        return PropertyResult.Passed(cases, seed)
    }

    /** Like [check] but throws AssertionError with the shrunk counterexample. */
    public fun <T> assertHolds(
        generator: Generator<T>,
        cases: Int = 200,
        seed: Long = 42L,
        property: (T) -> Boolean,
    ) {
        when (val result = check(generator, cases, seed, property = property)) {
            is PropertyResult.Passed -> Unit
            is PropertyResult.Failed -> throw AssertionError(
                "Property failed at case ${result.caseIndex} (seed ${result.seed}): " +
                    "counterexample=${result.counterexample} shrunk=${result.shrunk} " +
                    "message=${result.message}",
            )
        }
    }
}

/**
 * Mutation fuzzing harness: takes seed inputs, applies deterministic byte
 * mutations, runs a target that must never crash with anything other than
 * [allowedExceptions]. Reports crashing inputs (minimized by truncation).
 */
public class FuzzHarness(
    public val seed: Long = 1L,
    public val allowedExceptions: Set<Class<out Throwable>> = setOf(IllegalArgumentException::class.java),
) {
    public data class FuzzReport(
        public val iterations: Int,
        public val crashes: List<ByteArray>,
        public val allowedRejections: Int,
        public val successes: Int,
    ) {
        public val crashCount: Int get() = crashes.size
    }

    private fun mutate(
        rng: SeededRng,
        input: ByteArray,
    ): ByteArray {
        if (input.isEmpty()) return byteArrayOf(rng.nextInt(256).toByte())
        val out = input.copyOf()
        val mutations = 1 + rng.nextInt(4)
        repeat(mutations) {
            when (rng.nextInt(6)) {
                0 -> out[rng.nextInt(out.size)] = rng.nextInt(256).toByte()
                1 -> {
                    val index = rng.nextInt(out.size)
                    out[index] = (out[index].toInt() xor (1 shl rng.nextInt(8))).toByte()
                }
                2 -> {
                    val index = rng.nextInt(out.size)
                    out[index] = (out[index] + rng.nextIntIn(-16, 16)).toByte()
                }
                3 -> {
                    // Swap two bytes.
                    val a = rng.nextInt(out.size)
                    val b = rng.nextInt(out.size)
                    val tmp = out[a]
                    out[a] = out[b]
                    out[b] = tmp
                }
                4 -> {
                    // Set a byte to an interesting boundary value.
                    val interesting = byteArrayOf(0, 1, -1, 127, -128, ' '.code.toByte(), '\n'.code.toByte())
                    out[rng.nextInt(out.size)] = interesting[rng.nextInt(interesting.size)]
                }
                else -> {
                    val index = rng.nextInt(out.size)
                    out[index] = (out[index].toInt() shl 1).toByte()
                }
            }
        }
        // Occasional truncation/extension.
        return when (rng.nextInt(8)) {
            0 -> out.copyOf(rng.nextInt(out.size + 1))
            1 -> out + ByteArray(rng.nextInt(8)) { rng.nextInt(256).toByte() }
            else -> out
        }
    }

    public fun run(
        seeds: List<ByteArray>,
        iterations: Int,
        target: (ByteArray) -> Unit,
    ): FuzzReport {
        require(seeds.isNotEmpty() && iterations > 0) { "need seeds and iterations" }
        val rng = SeededRng(seed)
        val corpus = seeds.toMutableList()
        val crashes = mutableListOf<ByteArray>()
        var allowedRejections = 0
        var successes = 0
        repeat(iterations) {
            val base = corpus[rng.nextInt(corpus.size)]
            val input = if (rng.nextInt(4) == 0) base else mutate(rng, base)
            try {
                target(input)
                successes++
                // Keep interesting (accepted) inputs in the corpus, bounded.
                if (corpus.size < 64 && rng.nextInt(16) == 0) corpus.add(input)
            } catch (error: Throwable) {
                if (allowedExceptions.any { it.isInstance(error) }) {
                    allowedRejections++
                } else {
                    crashes.add(minimize(input, target))
                }
            }
        }
        return FuzzReport(iterations, crashes, allowedRejections, successes)
    }

    /** Greedy truncation minimization of a crashing input. */
    private fun minimize(
        input: ByteArray,
        target: (ByteArray) -> Unit,
    ): ByteArray {
        var current = input
        var chunk = current.size / 2
        while (chunk >= 1) {
            var reduced = false
            var start = 0
            while (start < current.size) {
                val candidate =
                    current.copyOfRange(0, start) +
                        current.copyOfRange(minOf(current.size, start + chunk), current.size)
                if (candidate.isNotEmpty() && crashes(candidate, target)) {
                    current = candidate
                    reduced = true
                } else {
                    start += chunk
                }
            }
            if (!reduced) chunk /= 2
        }
        return current
    }

    private fun crashes(
        input: ByteArray,
        target: (ByteArray) -> Unit,
    ): Boolean =
        try {
            target(input)
            false
        } catch (error: Throwable) {
            allowedExceptions.none { it.isInstance(error) }
        }
}

/** Golden-file comparison helper: hashes text/bytes and reports first diff. */
public object GoldenAssert {
    public fun hashHex(bytes: ByteArray): String {
        var hash = -3750763034362895579L
        for (byte in bytes) {
            hash = (hash xor (byte.toInt() and 0xFF).toLong()) * 1099511628211L
        }
        return "%016x".format(hash)
    }

    public fun assertHashEquals(
        expectedHex: String,
        bytes: ByteArray,
        label: String = "golden",
    ) {
        val actual = hashHex(bytes)
        if (actual != expectedHex) {
            throw AssertionError("$label hash mismatch: expected $expectedHex, got $actual")
        }
    }

    /** First differing line between expected and actual text, or null if equal. */
    public fun firstDifference(
        expected: String,
        actual: String,
    ): String? {
        val expectedLines = expected.lines()
        val actualLines = actual.lines()
        val maxLines = maxOf(expectedLines.size, actualLines.size)
        for (i in 0 until maxLines) {
            val e = expectedLines.getOrNull(i)
            val a = actualLines.getOrNull(i)
            if (e != a) return "line ${i + 1}: expected <$e> but was <$a>"
        }
        return null
    }

    public fun assertTextEquals(
        expected: String,
        actual: String,
        label: String = "golden",
    ) {
        val diff = firstDifference(expected, actual)
        if (diff != null) throw AssertionError("$label mismatch at $diff")
    }
}

/** Deterministic fake transport/clock helpers for net-style tests. */
public class FakeTransport<T>(
    public val latencyTicks: Long = 0L,
    public val dropEveryNth: Int = 0,
) {
    private data class Packet<U>(
        val deliverAt: Long,
        val sequence: Long,
        val payload: U,
    )

    private val queue = mutableListOf<Packet<T>>()
    private var sequence: Long = 0
    private var sentCount: Long = 0

    public var droppedCount: Long = 0
        private set

    public fun send(
        nowTick: Long,
        payload: T,
    ) {
        sentCount++
        if (dropEveryNth > 0 && sentCount % dropEveryNth == 0L) {
            droppedCount++
            return
        }
        queue.add(Packet(nowTick + latencyTicks, sequence++, payload))
    }

    public fun poll(nowTick: Long): List<T> {
        val due = queue.filter { it.deliverAt <= nowTick }.sortedBy { it.sequence }
        queue.removeAll(due.toSet())
        return due.map { it.payload }
    }

    public val pendingCount: Int get() = queue.size
}

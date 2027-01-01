package dev.ma3d.testkit

import kotlin.math.abs

// Advanced property and fuzz testing: generator combinators, stateful model
// testing with sequence shrinking, coverage-guided fuzzing with a corpus,
// metamorphic relations and reproducible failure reports.
//
// The base PropertyTesting file covers value properties and mutation
// fuzzing. Real engine bugs live in sequences (spawn/destroy/replicate),
// parsers (coverage-guided exploration finds deeper states than blind
// mutation) and relations between runs (determinism: same inputs, same
// hash). Everything here is seeded and deterministic: a failure report
// carries the seed and case index needed to replay it exactly.

/** Generator combinators building on the base [Generator] contract. */
public object GeneratorCombinators {
    public fun <T, R> map(
        generator: Generator<T>,
        transform: (T) -> R,
    ): Generator<R> = Generator { rng -> transform(generator.generate(rng)) }

    public fun <T, R> flatMap(
        generator: Generator<T>,
        transform: (T) -> Generator<R>,
    ): Generator<R> = Generator { rng -> transform(generator.generate(rng)).generate(rng) }

    /**
     * Filters generated values; retries bounded times then throws, so a
     * near-impossible predicate fails loudly instead of hanging the suite.
     */
    public fun <T> filter(
        generator: Generator<T>,
        maxAttempts: Int = 100,
        predicate: (T) -> Boolean,
    ): Generator<T> =
        object : Generator<T> {
            override fun generate(rng: SeededRng): T {
                repeat(maxAttempts) {
                    val value = generator.generate(rng)
                    if (predicate(value)) return value
                }
                throw IllegalStateException(
                    "filter predicate matched nothing in $maxAttempts attempts",
                )
            }
        }

    public fun <T> nullable(
        generator: Generator<T>,
        nullProbability: Double = 0.2,
    ): Generator<T?> =
        Generator { rng ->
            if (rng.nextDouble() < nullProbability) null else generator.generate(rng)
        }

    /** Picks from [options] with the given weights (need not sum to 1). */
    public fun <T> weighted(options: List<Pair<Double, T>>): Generator<T> {
        require(options.isNotEmpty() && options.all { it.first > 0.0 }) { "bad weights" }
        val total = options.sumOf { it.first }
        return Generator { rng ->
            var pick = rng.nextDouble() * total
            for ((weight, value) in options) {
                if (pick < weight) return@Generator value
                pick -= weight
            }
            options.last().second
        }
    }

    /** Integers biased toward boundaries: 0, +/-1, min, max, powers of two. */
    public fun boundaryInt(
        min: Int,
        max: Int,
    ): Generator<Int> {
        val boundaries =
            listOf(min, max, 0, 1, -1, min + 1, max - 1)
                .filter { it in min..max }
                .distinct()
        val uniform = Generators.intIn(min, max)
        return Generator { rng ->
            if (rng.nextInt(2) == 0 && boundaries.isNotEmpty()) {
                boundaries[rng.nextInt(boundaries.size)]
            } else {
                uniform.generate(rng)
            }
        }
    }

    /** Doubles biased toward 0, 1, -1 and tiny/huge magnitudes (never NaN/Inf). */
    public fun boundaryDouble(): Generator<Double> {
        val boundaries =
            listOf(0.0, 1.0, -1.0, 0.5, -0.5, 1e-9, -1e-9, 1e9, -1e9, kotlin.math.PI)
        return Generator { rng ->
            when (rng.nextInt(3)) {
                0 -> boundaries[rng.nextInt(boundaries.size)]
                1 -> rng.nextDouble() * 2.0 - 1.0
                else -> (rng.nextDouble() - 0.5) * 1e6
            }
        }
    }

    /** Lists with size drawn from a skewed distribution (mostly small). */
    public fun <T> skewedListOf(
        element: Generator<T>,
        maxSize: Int,
    ): Generator<List<T>> =
        Generator { rng ->
            val roll = rng.nextDouble()
            val size =
                when {
                    roll < 0.5 -> rng.nextInt(minOf(4, maxSize) + 1)
                    roll < 0.9 -> rng.nextInt(maxSize / 2 + 1)
                    else -> rng.nextInt(maxSize + 1)
                }
            List(size) { element.generate(rng) }
        }

    /** Distinct elements sampled without replacement from [pool]. */
    public fun <T> subsetOf(pool: List<T>): Generator<List<T>> =
        Generator { rng ->
            val shuffled = pool.toMutableList()
            for (i in shuffled.indices.reversed()) {
                val j = rng.nextInt(i + 1)
                val tmp = shuffled[i]
                shuffled[i] = shuffled[j]
                shuffled[j] = tmp
            }
            shuffled.take(rng.nextInt(pool.size + 1))
        }

    /** Byte arrays with structured content: runs, repeats, boundary bytes. */
    public fun structuredBytes(maxLength: Int): Generator<ByteArray> =
        Generator { rng ->
            val length = rng.nextInt(maxLength + 1)
            val out = ByteArray(length)
            var index = 0
            while (index < length) {
                when (rng.nextInt(4)) {
                    0 -> {
                        val value = rng.nextInt(256).toByte()
                        val run = minOf(length - index, 1 + rng.nextInt(8))
                        for (k in 0 until run) out[index++] = value
                    }
                    1 -> out[index++] = byteArrayOf(0, 1, -1, 127, -128)[rng.nextInt(5)]
                    2 -> out[index++] = (index and 0xFF).toByte()
                    else -> out[index++] = rng.nextInt(256).toByte()
                }
            }
            out
        }
}

/**
 * A stateful command: [precondition] gates execution against the model,
 * [apply] mutates model and system under test and returns false (or throws)
 * when they disagree. Commands are data so sequences can shrink.
 */
public interface StatefulCommand<M, S> {
    public val name: String

    public fun precondition(model: M): Boolean = true

    public fun apply(
        model: M,
        system: S,
    ): Boolean
}

public data class StatefulFailure(
    public val seed: Long,
    public val sequenceIndex: Int,
    public val stepIndex: Int,
    public val commandName: String,
    public val message: String?,
    public val shrunkSequence: List<String>,
) {
    public fun describe(): String =
        "stateful failure seed=$seed sequence=$sequenceIndex step=$stepIndex " +
            "command=$commandName message=$message shrunk=$shrunkSequence"
}

public sealed interface StatefulResult {
    public data class Passed(
        public val sequences: Int,
        public val totalSteps: Long,
        public val seed: Long,
    ) : StatefulResult

    public data class Failed(
        public val failure: StatefulFailure,
    ) : StatefulResult
}

/**
 * Model-based stateful testing: random command sequences run against a
 * simple model and the real system in lockstep; invariants check after every
 * step. Failures shrink by removing commands (delta debugging) while the
 * failure reproduces, yielding a minimal repro sequence.
 */
public class StatefulTester<M, S>(
    private val newModel: () -> M,
    private val newSystem: () -> S,
    private val commands: List<Generator<StatefulCommand<M, S>>>,
    private val invariant: (M, S) -> Boolean = { _, _ -> true },
) {
    init {
        require(commands.isNotEmpty()) { "stateful tester needs commands" }
    }

    private data class RunOutcome(
        val failedStep: Int,
        val commandName: String,
        val message: String?,
        val stepsRun: Int,
    )

    private fun runSequence(sequence: List<StatefulCommand<M, S>>): RunOutcome {
        val model = newModel()
        val system = newSystem()
        var steps = 0
        for ((index, command) in sequence.withIndex()) {
            if (!command.precondition(model)) continue
            steps++
            val outcome =
                runCatching {
                    command.apply(model, system) && invariant(model, system)
                }
            if (outcome.isFailure || outcome.getOrNull() == false) {
                return RunOutcome(
                    failedStep = index,
                    commandName = command.name,
                    message = outcome.exceptionOrNull()?.message,
                    stepsRun = steps,
                )
            }
        }
        return RunOutcome(-1, "", null, steps)
    }

    public fun check(
        sequences: Int = 100,
        maxSteps: Int = 50,
        seed: Long = 42L,
    ): StatefulResult {
        require(sequences > 0 && maxSteps > 0) { "sequences and maxSteps must be positive" }
        val rng = SeededRng(seed)
        var totalSteps = 0L
        for (sequenceIndex in 0 until sequences) {
            val length = 1 + rng.nextInt(maxSteps)
            val sequence =
                List(length) {
                    commands[rng.nextInt(commands.size)].generate(rng)
                }
            val outcome = runSequence(sequence)
            totalSteps += outcome.stepsRun
            if (outcome.failedStep >= 0) {
                val shrunk = shrink(sequence)
                return StatefulResult.Failed(
                    StatefulFailure(
                        seed = seed,
                        sequenceIndex = sequenceIndex,
                        stepIndex = outcome.failedStep,
                        commandName = outcome.commandName,
                        message = outcome.message,
                        shrunkSequence = shrunk.map { it.name },
                    ),
                )
            }
        }
        return StatefulResult.Passed(sequences, totalSteps, seed)
    }

    /** Delta-debugging shrink: remove chunks while the failure reproduces. */
    public fun shrink(sequence: List<StatefulCommand<M, S>>): List<StatefulCommand<M, S>> {
        var current = sequence
        var chunk = current.size / 2
        while (chunk >= 1) {
            var reduced = false
            var start = 0
            while (start < current.size) {
                val candidate =
                    current.subList(0, start) +
                        current.subList(minOf(current.size, start + chunk), current.size)
                if (candidate.isNotEmpty() && runSequence(candidate).failedStep >= 0) {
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
}

/**
 * Coverage feedback for fuzzing: the target reports edge ids it exercised
 * (instrumentation points, parser states, branch markers); inputs that hit
 * new edges join the corpus. This is the AFL/libFuzzer idea at engine scale:
 * parsers for scenes, snapshots and Rotlang bytecode get explored deeply
 * instead of bouncing off the first magic check.
 */
public class CoverageTracker(
    public val edgeCount: Int = 65536,
) {
    init {
        require(edgeCount > 0) { "edgeCount must be positive" }
    }

    private val hitCounts: IntArray = IntArray(edgeCount)
    private var covered: Int = 0

    public val coveredEdges: Int get() = covered

    public val coverageFraction: Double get() = covered.toDouble() / edgeCount

    /** Records one edge hit; returns true when the edge is newly covered. */
    public fun recordEdge(edgeId: Int): Boolean {
        val index = ((edgeId % edgeCount) + edgeCount) % edgeCount
        val isNew = hitCounts[index] == 0
        if (isNew) covered++
        hitCounts[index]++
        return isNew
    }

    /** Records a set of edges; returns how many were newly covered. */
    public fun recordEdges(edgeIds: Iterable<Int>): Int = edgeIds.count { recordEdge(it) }

    public fun hitCount(edgeId: Int): Int = hitCounts[((edgeId % edgeCount) + edgeCount) % edgeCount]

    public fun reset() {
        hitCounts.fill(0)
        covered = 0
    }
}

public data class CoverageFuzzReport(
    public val iterations: Int,
    public val corpusSize: Int,
    public val coveredEdges: Int,
    public val crashes: List<ByteArray>,
    public val allowedRejections: Int,
    public val successes: Int,
    public val newCoverageInputs: Int,
) {
    public val crashCount: Int get() = crashes.size
}

/**
 * Coverage-guided fuzzer. The target receives mutated bytes and a
 * [CoverageTracker] to report edges into; inputs discovering new edges are
 * kept in the corpus and mutated further. Dictionary tokens (magic numbers,
 * keywords) are spliced in, which is how format fuzzing gets past headers.
 */
public class CoverageFuzzer(
    public val seed: Long = 1L,
    public val dictionary: List<ByteArray> = emptyList(),
    public val maxCorpusSize: Int = 256,
    public val allowedExceptions: Set<Class<out Throwable>> =
        setOf(IllegalArgumentException::class.java),
) {
    init {
        require(maxCorpusSize > 0) { "maxCorpusSize must be positive" }
    }

    public val coverage: CoverageTracker = CoverageTracker()

    private fun mutate(
        rng: SeededRng,
        input: ByteArray,
        corpus: List<ByteArray>,
    ): ByteArray {
        if (input.isEmpty()) return byteArrayOf(rng.nextInt(256).toByte())
        var out = input.copyOf()
        val mutations = 1 + rng.nextInt(6)
        repeat(mutations) {
            when (rng.nextInt(10)) {
                0 -> out[rng.nextInt(out.size)] = rng.nextInt(256).toByte()
                1 -> {
                    val index = rng.nextInt(out.size)
                    out[index] = (out[index].toInt() xor (1 shl rng.nextInt(8))).toByte()
                }
                2 -> {
                    val index = rng.nextInt(out.size)
                    out[index] = (out[index] + rng.nextIntIn(-32, 32)).toByte()
                }
                3 -> {
                    val a = rng.nextInt(out.size)
                    val b = rng.nextInt(out.size)
                    val tmp = out[a]
                    out[a] = out[b]
                    out[b] = tmp
                }
                4 -> {
                    // Splice a dictionary token at a random offset.
                    if (dictionary.isNotEmpty()) {
                        val token = dictionary[rng.nextInt(dictionary.size)]
                        val at = rng.nextInt(out.size + 1)
                        out = out.copyOfRange(0, at) + token + out.copyOfRange(at, out.size)
                    }
                }
                5 -> {
                    // Crossover with another corpus entry.
                    val other = corpus[rng.nextInt(corpus.size)]
                    if (other.isNotEmpty()) {
                        val at = rng.nextInt(out.size)
                        val from = rng.nextInt(other.size)
                        val length = minOf(out.size - at, other.size - from)
                        other.copyInto(out, at, from, from + length)
                    }
                }
                6 -> {
                    // Insert a run of one byte (length-field attacks).
                    val at = rng.nextInt(out.size + 1)
                    val run = ByteArray(1 + rng.nextInt(16)) { rng.nextInt(256).toByte() }
                    out = out.copyOfRange(0, at) + run + out.copyOfRange(at, out.size)
                }
                7 -> {
                    // Delete a slice.
                    if (out.size > 1) {
                        val at = rng.nextInt(out.size)
                        val length = minOf(out.size - at, 1 + rng.nextInt(8))
                        out = out.copyOfRange(0, at) + out.copyOfRange(at + length, out.size)
                        if (out.isEmpty()) out = byteArrayOf(0)
                    }
                }
                8 -> {
                    // Write a boundary integer (0, 1, 127, 255, 65535...).
                    val values = intArrayOf(0, 1, 127, 128, 255, 256, 32767, 65535, -1)
                    val value = values[rng.nextInt(values.size)]
                    val at = rng.nextInt(out.size)
                    out[at] = (value and 0xFF).toByte()
                    if (at + 1 < out.size) out[at + 1] = ((value ushr 8) and 0xFF).toByte()
                }
                else -> {
                    val index = rng.nextInt(out.size)
                    out[index] = (out[index].toInt() shl 1).toByte()
                }
            }
        }
        return out
    }

    public fun run(
        seeds: List<ByteArray>,
        iterations: Int,
        target: (ByteArray, CoverageTracker) -> Unit,
    ): CoverageFuzzReport {
        require(seeds.isNotEmpty() && iterations > 0) { "need seeds and iterations" }
        val rng = SeededRng(seed)
        val corpus = seeds.map { it.copyOf() }.toMutableList()
        val crashes = mutableListOf<ByteArray>()
        var allowedRejections = 0
        var successes = 0
        var newCoverageInputs = 0
        // Prime coverage with the seeds themselves.
        for (seedInput in corpus.toList()) {
            runCatching { target(seedInput, coverage) }
        }
        repeat(iterations) {
            val base = corpus[rng.nextInt(corpus.size)]
            val input = mutate(rng, base, corpus)
            val coveredBefore = coverage.coveredEdges
            try {
                target(input, coverage)
                successes++
                if (coverage.coveredEdges > coveredBefore) {
                    newCoverageInputs++
                    if (corpus.size < maxCorpusSize) corpus.add(input)
                }
            } catch (error: Throwable) {
                if (allowedExceptions.any { it.isInstance(error) }) {
                    allowedRejections++
                    if (coverage.coveredEdges > coveredBefore && corpus.size < maxCorpusSize) {
                        corpus.add(input)
                        newCoverageInputs++
                    }
                } else {
                    crashes.add(input)
                }
            }
        }
        return CoverageFuzzReport(
            iterations = iterations,
            corpusSize = corpus.size,
            coveredEdges = coverage.coveredEdges,
            crashes = crashes,
            allowedRejections = allowedRejections,
            successes = successes,
            newCoverageInputs = newCoverageInputs,
        )
    }
}

/**
 * Metamorphic testing: when no oracle exists, relations between runs must
 * still hold — determinism (same input, same output), permutation
 * invariance, scaling, round-trips. Each relation is checked over generated
 * inputs with the same shrinking discipline as value properties.
 */
public object Metamorphic {
    public fun <T, R> deterministic(
        generator: Generator<T>,
        cases: Int = 100,
        seed: Long = 42L,
        function: (T) -> R,
    ): PropertyResult<T> =
        PropertyRunner.check(generator, cases, seed) { input ->
            function(input) == function(input)
        }

    public fun <T, R> roundTrip(
        generator: Generator<T>,
        cases: Int = 100,
        seed: Long = 42L,
        encode: (T) -> R,
        decode: (R) -> T,
    ): PropertyResult<T> =
        PropertyRunner.check(generator, cases, seed) { input ->
            decode(encode(input)) == input
        }

    /** f(sorted) == f(shuffled): order-independence of a reduction. */
    public fun <T, R> permutationInvariant(
        generator: Generator<List<T>>,
        cases: Int = 100,
        seed: Long = 42L,
        function: (List<T>) -> R,
    ): PropertyResult<List<T>> =
        PropertyRunner.check(generator, cases, seed) { input ->
            val rng = SeededRng(input.hashCode().toLong())
            val shuffled = input.toMutableList()
            for (i in shuffled.indices.reversed()) {
                val j = rng.nextInt(i + 1)
                val tmp = shuffled[i]
                shuffled[i] = shuffled[j]
                shuffled[j] = tmp
            }
            function(input) == function(shuffled)
        }

    /** Idempotence: f(f(x)) == f(x), for normalisers and canonicalisers. */
    public fun <T> idempotent(
        generator: Generator<T>,
        cases: Int = 100,
        seed: Long = 42L,
        function: (T) -> T,
    ): PropertyResult<T> =
        PropertyRunner.check(generator, cases, seed) { input ->
            function(function(input)) == function(input)
        }
}

/**
 * Reproducible failure report: everything needed to replay a property or
 * fuzz failure — seed, case index, shrunk counterexample — in a stable text
 * form that can be pasted into an issue or a regression test.
 */
public data class FailureReport(
    public val testName: String,
    public val seed: Long,
    public val caseIndex: Int,
    public val counterexample: String,
    public val shrunk: String,
    public val message: String?,
) {
    public fun serialize(): String =
        buildString {
            append("ma3d-failure v1\n")
            append("test=").append(testName).append('\n')
            append("seed=").append(seed).append('\n')
            append("case=").append(caseIndex).append('\n')
            append("counterexample=").append(counterexample).append('\n')
            append("shrunk=").append(shrunk).append('\n')
            append("message=").append(message ?: "").append('\n')
        }

    public companion object {
        public fun <T> fromProperty(
            testName: String,
            result: PropertyResult.Failed<T>,
        ): FailureReport =
            FailureReport(
                testName = testName,
                seed = result.seed,
                caseIndex = result.caseIndex,
                counterexample = result.counterexample.toString(),
                shrunk = result.shrunk.toString(),
                message = result.message,
            )

        public fun parse(text: String): FailureReport {
            val lines = text.lines().filter { it.isNotBlank() }
            require(lines.isNotEmpty() && lines.first() == "ma3d-failure v1") {
                "bad failure report header"
            }
            val fields =
                lines.drop(1).associate { line ->
                    val separator = line.indexOf('=')
                    require(separator > 0) { "bad failure report line: $line" }
                    line.substring(0, separator) to line.substring(separator + 1)
                }
            return FailureReport(
                testName = fields["test"] ?: throw IllegalArgumentException("missing test"),
                seed =
                    fields["seed"]?.toLongOrNull()
                        ?: throw IllegalArgumentException("missing seed"),
                caseIndex =
                    fields["case"]?.toIntOrNull()
                        ?: throw IllegalArgumentException("missing case"),
                counterexample = fields["counterexample"] ?: "",
                shrunk = fields["shrunk"] ?: "",
                message = fields["message"]?.ifEmpty { null },
            )
        }
    }
}

/** Approximate-equality helpers for property checks over floats. */
public object ApproxProperty {
    public fun close(
        a: Double,
        b: Double,
        epsilon: Double = 1e-9,
    ): Boolean = abs(a - b) <= epsilon * maxOf(1.0, abs(a), abs(b))

    public fun close(
        a: Float,
        b: Float,
        epsilon: Float = 1e-5f,
    ): Boolean = abs(a - b) <= epsilon * maxOf(1f, abs(a), abs(b))
}

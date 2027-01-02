package dev.ma3d.testkit

import dev.ma3d.math.DetHash64
import dev.ma3d.math.DetRng

// Wave 9 depth: structure-aware deterministic fuzzing. Wave 8 gave
// seeded generators, shrinking and soak/replay checks; this layer
// adds the tools a fuzzer needs in CI — byte mutators with named
// strategies, dictionary splicing, ddmin corpus minimization, a
// checksummed seed-corpus format, differential testing between two
// implementations, replay-divergence localization, a flakiness
// probe and a coverage-guided budgeted fuzzer. Every random choice
// comes from a seeded DetRng stream, so a red run reproduces
// bit-for-bit from its seed alone.

/** Named byte-mutation strategies; the name lands in failure reports. */
public enum class MutationStrategy {
    BIT_FLIP,
    BYTE_SET,
    BYTE_ADD,
    TRUNCATE,
    EXTEND,
    SPLICE,
    DICTIONARY,
    INTERESTING_INT,
}

/** One mutation: the bytes plus how they were produced. */
public data class Mutation(
    public val bytes: ByteArray,
    public val strategy: MutationStrategy,
    public val offset: Int,
) {
    override fun equals(other: Any?): Boolean =
        other is Mutation &&
            strategy == other.strategy &&
            offset == other.offset &&
            bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * (31 * strategy.hashCode() + offset) + bytes.contentHashCode()
}

/**
 * Deterministic byte mutator. Strategies are weighted toward the
 * mutations that find parser bugs (interesting integers, dictionary
 * tokens, truncation) instead of uniform noise.
 */
public class ByteMutator(
    public val dictionary: List<ByteArray> = emptyList(),
    public val maxLength: Int = 4096,
) {
    init {
        require(maxLength > 0) { "maxLength must be positive" }
    }

    public fun mutate(
        input: ByteArray,
        rng: DetRng,
    ): Mutation {
        val strategy = pickStrategy(rng)
        return mutateWith(input, rng, strategy)
    }

    public fun mutateWith(
        input: ByteArray,
        rng: DetRng,
        strategy: MutationStrategy,
    ): Mutation {
        val source = if (input.isEmpty()) byteArrayOf(0) else input
        return when (strategy) {
            MutationStrategy.BIT_FLIP -> {
                val out = source.copyOf()
                val offset = rng.nextInt(out.size)
                out[offset] = (out[offset].toInt() xor (1 shl rng.nextInt(8))).toByte()
                Mutation(out, strategy, offset)
            }
            MutationStrategy.BYTE_SET -> {
                val out = source.copyOf()
                val offset = rng.nextInt(out.size)
                out[offset] = rng.nextInt(256).toByte()
                Mutation(out, strategy, offset)
            }
            MutationStrategy.BYTE_ADD -> {
                val out = source.copyOf()
                val offset = rng.nextInt(out.size)
                val delta = rng.nextIntIn(-32, 32)
                out[offset] = (out[offset].toInt() + delta).toByte()
                Mutation(out, strategy, offset)
            }
            MutationStrategy.TRUNCATE -> {
                val keep = rng.nextInt(source.size)
                Mutation(source.copyOf(keep), strategy, keep)
            }
            MutationStrategy.EXTEND -> {
                val extra = rng.nextIntIn(1, 16)
                val out = ByteArray(minOf(maxLength, source.size + extra))
                source.copyInto(out)
                for (index in source.size until out.size) {
                    out[index] = rng.nextInt(256).toByte()
                }
                Mutation(out, strategy, source.size)
            }
            MutationStrategy.SPLICE -> {
                val cut = rng.nextInt(source.size)
                val take = rng.nextInt(source.size - cut) + 1
                val chunk = source.copyOfRange(cut, cut + take)
                val at = rng.nextInt(source.size + 1)
                Mutation(insertChunk(source, chunk, at), strategy, at)
            }
            MutationStrategy.DICTIONARY -> {
                if (dictionary.isEmpty()) {
                    return mutateWith(source, rng, MutationStrategy.BYTE_SET)
                }
                val token = dictionary[rng.nextInt(dictionary.size)]
                val at = rng.nextInt(source.size + 1)
                Mutation(insertChunk(source, token, at), strategy, at)
            }
            MutationStrategy.INTERESTING_INT -> {
                val out = source.copyOf()
                val offset = rng.nextInt(out.size)
                val value = INTERESTING[rng.nextInt(INTERESTING.size)]
                var shift = 0
                var index = offset
                while (index < out.size && shift < 32) {
                    out[index] = (value ushr shift).toByte()
                    index += 1
                    shift += 8
                }
                Mutation(out, strategy, offset)
            }
        }
    }

    /** Insert [chunk] into [source] at [at], capped at [maxLength]. */
    private fun insertChunk(
        source: ByteArray,
        chunk: ByteArray,
        at: Int,
    ): ByteArray {
        val out = ByteArray(minOf(maxLength, source.size + chunk.size))
        var written = 0
        for (index in source.indices) {
            if (index == at) {
                for (byte in chunk) {
                    if (written < out.size) out[written++] = byte
                }
            }
            if (written < out.size) out[written++] = source[index]
        }
        if (at >= source.size) {
            for (byte in chunk) {
                if (written < out.size) out[written++] = byte
            }
        }
        return out.copyOf(written)
    }

    private fun pickStrategy(rng: DetRng): MutationStrategy {
        val roll = rng.nextInt(100)
        return when {
            roll < 18 -> MutationStrategy.BIT_FLIP
            roll < 36 -> MutationStrategy.BYTE_SET
            roll < 48 -> MutationStrategy.BYTE_ADD
            roll < 58 -> MutationStrategy.TRUNCATE
            roll < 68 -> MutationStrategy.EXTEND
            roll < 80 -> MutationStrategy.SPLICE
            roll < 92 -> MutationStrategy.DICTIONARY
            else -> MutationStrategy.INTERESTING_INT
        }
    }

    public companion object {
        /** Boundary integers parsers historically mishandle. */
        public val INTERESTING: List<Int> =
            listOf(
                0,
                1,
                -1,
                127,
                128,
                255,
                256,
                32767,
                32768,
                65535,
                65536,
                Int.MAX_VALUE,
                Int.MIN_VALUE,
            )

        /** Dictionary for Rotlang/save-format fuzzing. */
        public fun rotlangDictionary(): List<ByteArray> =
            listOf(
                "scene game {",
                "fun main()",
                "tr(\"",
                "\"version\":",
                "ma3d-save",
                "scenePush(\"",
                "rngRange(",
                "saveSet(\"",
                "0.0",
                "-1",
                "true",
                "}",
            ).map { it.encodeToByteArray() }
    }
}

/** Result of ddmin minimization. */
public data class Minimized<T>(
    public val value: List<T>,
    public val evaluations: Int,
    public val originalSize: Int,
) {
    public val reductionPercent: Int
        get() = if (originalSize == 0) 0 else (originalSize - value.size) * 100 / originalSize
}

/**
 * Delta debugging (ddmin): shrinks a failing input while the
 * predicate still holds. Deterministic — same input and predicate,
 * same minimal repro, every run.
 */
public object CorpusMinimizer {
    public fun <T> minimize(
        input: List<T>,
        stillFails: (List<T>) -> Boolean,
    ): Minimized<T> {
        require(stillFails(input)) { "input does not fail; nothing to minimize" }
        var evaluations = 1
        var current = input
        var granularity = 2
        while (current.size >= 2) {
            val chunkSize = (current.size + granularity - 1) / granularity
            var reduced = false
            var start = 0
            while (start < current.size) {
                val candidate = current.filterIndexed { index, _ -> index !in start until minOf(current.size, start + chunkSize) }
                evaluations += 1
                if (candidate.isNotEmpty() && stillFails(candidate)) {
                    current = candidate
                    granularity = maxOf(2, granularity - 1)
                    reduced = true
                    break
                }
                start += chunkSize
            }
            if (!reduced) {
                if (granularity >= current.size) break
                granularity = minOf(current.size, granularity * 2)
            }
        }
        // Final single-element pass: ddmin can stop one step early.
        var index = 0
        while (index < current.size) {
            val candidate = current.filterIndexed { at, _ -> at != index }
            evaluations += 1
            if (candidate.isNotEmpty() && stillFails(candidate)) {
                current = candidate
            } else {
                index += 1
            }
        }
        return Minimized(current, evaluations, input.size)
    }

    public fun minimizeBytes(
        input: ByteArray,
        stillFails: (ByteArray) -> Boolean,
    ): Minimized<Byte> = minimize(input.toList()) { candidate -> stillFails(candidate.toByteArray()) }
}

/**
 * Checksummed seed-corpus format: one hex entry per line with a
 * DetHash64 checksum, so a corrupted corpus fails loudly instead of
 * silently fuzzing garbage. Header carries the format version.
 */
public object SeedCorpus {
    public const val HEADER: String = "ma3d-seed-corpus v1"

    public fun serialize(entries: List<ByteArray>): String {
        val lines = mutableListOf(HEADER)
        for (entry in entries) {
            lines += checksum(entry).toString(16) + ":" + entry.toHex()
        }
        return lines.joinToString("\n") + "\n"
    }

    public fun parse(text: String): List<ByteArray> {
        val lines = text.lines().filter { it.isNotBlank() }
        require(lines.isNotEmpty() && lines.first() == HEADER) { "bad corpus header" }
        return lines.drop(1).map { line ->
            val separator = line.indexOf(':')
            require(separator > 0) { "bad corpus line: $line" }
            val expected = line.substring(0, separator).toLong(16)
            val bytes = line.substring(separator + 1).fromHex()
            require(checksum(bytes) == expected) { "corpus checksum mismatch" }
            bytes
        }
    }

    public fun checksum(bytes: ByteArray): Long = DetHash64().mixBytes(9, bytes).value

    private fun ByteArray.toHex(): String = joinToString("") { byte -> "%02x".format(byte.toInt() and 0xFF) }

    private fun String.fromHex(): ByteArray {
        require(length % 2 == 0) { "odd hex length" }
        return ByteArray(length / 2) { index ->
            substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }
}

/** First divergence between two implementations, with its input. */
public data class Divergence<T, R>(
    public val input: T,
    public val left: R,
    public val right: R,
    public val caseIndex: Int,
    public val seed: Long,
)

/**
 * Differential testing: run two implementations (reference vs
 * optimized, Kotlin vs Rust core, VM vs AOT) over generated inputs
 * and report the first divergence with the seed that produced it.
 */
public class DifferentialTester<T, R>(
    public val seed: Long,
) {
    public fun run(
        cases: Int,
        generate: (DetRng) -> T,
        left: (T) -> R,
        right: (T) -> R,
    ): Divergence<T, R>? {
        require(cases > 0) { "cases must be positive" }
        val rng = DetRng.named(seed, "differential")
        repeat(cases) { index ->
            val input = generate(rng)
            val leftResult = left(input)
            val rightResult = right(input)
            if (leftResult != rightResult) {
                return Divergence(input, leftResult, rightResult, index, seed)
            }
        }
        return null
    }

    public fun assertAgree(
        cases: Int,
        generate: (DetRng) -> T,
        left: (T) -> R,
        right: (T) -> R,
    ) {
        val divergence = run(cases, generate, left, right)
        if (divergence != null) {
            throw AssertionError(
                "differential divergence at case ${divergence.caseIndex} (seed ${divergence.seed}): " +
                    "input=${divergence.input} left=${divergence.left} right=${divergence.right}",
            )
        }
    }
}

/** Where two hash sequences first disagree, with context window. */
public data class ReplayDivergence(
    public val tick: Long,
    public val expectedHash: Long,
    public val actualHash: Long,
    public val windowBefore: List<Long>,
)

/**
 * Replay-divergence localization: given the golden hash sequence
 * and a fresh run, find the first tick that disagrees — the tick
 * a desync investigation starts from.
 */
public object ReplayDivergenceFinder {
    public fun firstDivergence(
        expected: List<Long>,
        actual: List<Long>,
        window: Int = 4,
    ): ReplayDivergence? {
        val shared = minOf(expected.size, actual.size)
        for (index in 0 until shared) {
            if (expected[index] != actual[index]) {
                val from = maxOf(0, index - window)
                return ReplayDivergence(
                    tick = index.toLong(),
                    expectedHash = expected[index],
                    actualHash = actual[index],
                    windowBefore = expected.subList(from, index),
                )
            }
        }
        if (expected.size != actual.size) {
            val index = shared
            return ReplayDivergence(
                tick = index.toLong(),
                expectedHash = expected.getOrElse(index) { 0L },
                actualHash = actual.getOrElse(index) { 0L },
                windowBefore = expected.subList(maxOf(0, index - window), minOf(index, expected.size)),
            )
        }
        return null
    }

    public fun assertSameReplay(
        expected: List<Long>,
        actual: List<Long>,
    ) {
        val divergence = firstDivergence(expected, actual)
        if (divergence != null) {
            throw AssertionError(
                "replay diverges at tick ${divergence.tick}: " +
                    "expected ${divergence.expectedHash}, got ${divergence.actualHash}",
            )
        }
    }
}

/** Flakiness verdict over repeated runs of one scenario. */
public data class FlakinessReport(
    public val runs: Int,
    public val distinctHashes: Int,
    public val hashes: List<Long>,
) {
    public val deterministic: Boolean get() = distinctHashes <= 1

    public fun summary(): String =
        if (deterministic) {
            "deterministic over $runs run(s)"
        } else {
            "FLAKY: $distinctHashes distinct hashes over $runs runs"
        }
}

/**
 * Flakiness probe: run one scenario N times in-process and count
 * distinct state hashes. A deterministic engine (ADR-0033) must
 * produce exactly one; anything else is a bug with a repro count.
 */
public object FlakinessProbe {
    public fun probe(
        runs: Int,
        scenario: () -> Long,
    ): FlakinessReport {
        require(runs > 0) { "runs must be positive" }
        val hashes = List(runs) { scenario() }
        return FlakinessReport(runs, hashes.distinct().size, hashes)
    }

    public fun assertDeterministic(
        runs: Int,
        scenario: () -> Long,
    ): FlakinessReport {
        val report = probe(runs, scenario)
        if (!report.deterministic) throw AssertionError(report.summary())
        return report
    }
}

/** Outcome of a budgeted coverage-guided fuzz run. */
public data class FuzzRunReport(
    public val seed: Long,
    public val iterations: Int,
    public val corpusSize: Int,
    public val coverage: Int,
    public val crashes: List<ByteArray>,
    public val strategiesUsed: Map<MutationStrategy, Int>,
) {
    public val clean: Boolean get() = crashes.isEmpty()

    public fun summary(): String =
        "fuzz seed=$seed iterations=$iterations corpus=$corpusSize " +
            "coverage=$coverage crashes=${crashes.size}"
}

/**
 * Coverage-guided budgeted fuzzer: mutate corpus entries, keep the
 * ones that reach new coverage (the caller's coverage function
 * returns a set of edge ids), record crashes (exceptions) with
 * their exact input. Iteration-budgeted, never wall-clock, so CI
 * runs are reproducible to the iteration.
 */
public class BudgetedFuzzer(
    public val seed: Long,
    public val mutator: ByteMutator = ByteMutator(ByteMutator.rotlangDictionary()),
) {
    public fun run(
        seeds: List<ByteArray>,
        iterations: Int,
        coverageOf: (ByteArray) -> Set<Int>,
        target: (ByteArray) -> Unit,
    ): FuzzRunReport {
        require(seeds.isNotEmpty()) { "fuzzer needs at least one seed" }
        require(iterations > 0) { "iterations must be positive" }
        val rng = DetRng.named(seed, "budgeted-fuzz")
        val corpus = seeds.toMutableList()
        val seenCoverage = mutableSetOf<Int>()
        val crashes = mutableListOf<ByteArray>()
        val strategies = mutableMapOf<MutationStrategy, Int>()
        for (seedEntry in seeds) {
            seenCoverage += coverageOf(seedEntry)
        }
        repeat(iterations) {
            val parent = corpus[rng.nextInt(corpus.size)]
            val mutation = mutator.mutate(parent, rng)
            strategies[mutation.strategy] = (strategies[mutation.strategy] ?: 0) + 1
            try {
                target(mutation.bytes)
                val coverage = coverageOf(mutation.bytes)
                if (coverage.any { it !in seenCoverage }) {
                    seenCoverage += coverage
                    corpus += mutation.bytes
                }
            } catch (failure: Throwable) {
                if (failure is AssertionError) throw failure
                crashes += mutation.bytes
            }
        }
        return FuzzRunReport(
            seed = seed,
            iterations = iterations,
            corpusSize = corpus.size,
            coverage = seenCoverage.size,
            crashes = crashes,
            strategiesUsed = strategies.toSortedMap(),
        )
    }
}

/** Outcome of sweeping one property over a seed range. */
public data class SeedSweepReport(
    public val seedsRun: Int,
    public val failingSeeds: List<Long>,
    public val firstFailure: String?,
) {
    public val clean: Boolean get() = failingSeeds.isEmpty()

    public fun summary(): String =
        if (clean) {
            "seed sweep clean over $seedsRun seed(s)"
        } else {
            "seed sweep: ${failingSeeds.size}/$seedsRun seed(s) fail, first=${failingSeeds.first()}"
        }
}

/**
 * Seed sweep: run one seeded property over a range of seeds and
 * collect every failing seed, so CI can report "fails on seeds
 * 17, 42, 99" instead of one opaque red run. Each seed is an
 * independent DetRng stream; the sweep itself is deterministic.
 */
public object SeedSweep {
    public fun run(
        seeds: LongRange,
        property: (seed: Long, rng: DetRng) -> Boolean,
    ): SeedSweepReport {
        val failing = mutableListOf<Long>()
        var firstFailure: String? = null
        var run = 0
        for (seed in seeds) {
            run += 1
            val rng = DetRng.named(seed, "seed-sweep")
            val holds =
                try {
                    property(seed, rng)
                } catch (failure: Throwable) {
                    if (failure is AssertionError) throw failure
                    if (firstFailure == null) {
                        firstFailure = "seed $seed threw ${failure::class.simpleName}: ${failure.message}"
                    }
                    false
                }
            if (!holds) {
                failing += seed
                if (firstFailure == null) firstFailure = "seed $seed violated the property"
            }
        }
        return SeedSweepReport(run, failing, firstFailure)
    }

    public fun assertClean(
        seeds: LongRange,
        property: (seed: Long, rng: DetRng) -> Boolean,
    ): SeedSweepReport {
        val report = run(seeds, property)
        if (!report.clean) throw AssertionError(report.summary() + " — " + report.firstFailure)
        return report
    }
}

/**
 * Generic property shrinker: given a failing value and candidate
 * generators (smaller values to try), walk downhill while the
 * property still fails. The wave-8 shrinkers supply candidates
 * for ints, fixed-point and lists; this is the loop they plug into.
 */
public object PropertyShrinker {
    public fun <T> shrink(
        failing: T,
        candidates: (T) -> List<T>,
        stillFails: (T) -> Boolean,
        maxSteps: Int = 200,
    ): T {
        require(stillFails(failing)) { "value does not fail; nothing to shrink" }
        var current = failing
        var steps = 0
        while (steps < maxSteps) {
            steps += 1
            val next = candidates(current).firstOrNull { candidate -> stillFails(candidate) }
            if (next == null) break
            current = next
        }
        return current
    }
}

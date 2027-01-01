package dev.ma3d.testkit

import kotlin.math.abs

/*
 * Deeper testkit: tape surgery, failure minimization, golden diffs,
 * checkpoint branching and fuzz corpus management.
 *
 * A failing replay tape is only useful once it is *small*: these tools
 * mutate tapes (drop/shift/scale/flip input), delta-debug them down to
 * the frames that still reproduce the failure, and diff golden text
 * with numeric tolerance so a 1e-7 float wobble does not drown a real
 * regression. Checkpoint branching runs a simulation to a tick once and
 * explores alternate inputs from there — the headless equivalent of
 * save-scumming for regression hunting. The fuzz corpus keeps inputs
 * that found new coverage, dedupes by hash and minimizes crashes.
 *
 * Everything is seed-deterministic: same tape + same predicate gives
 * the same minimized tape on every machine.
 */

/** Tape transformations for regression hunting and robustness tests. */
public object TapeSurgery {
    /** Frames of [tape] as a sorted list (the surgery working form). */
    public fun frames(tape: InputTape): List<InputFrame> =
        (0L..tape.lastTick)
            .map { tape.frameAt(it) }
            .filter { it.values.isNotEmpty() }

    /** Tape with every frame shifted by [deltaTicks] (clamped at 0). */
    public fun shifted(
        tape: InputTape,
        deltaTicks: Long,
    ): InputTape =
        InputTape(
            frames(tape).map { frame ->
                frame.copy(tick = (frame.tick + deltaTicks).coerceAtLeast(0L))
            },
        )

    /** Tape with frames inside [fromTick]..[toTick] removed. */
    public fun withoutRange(
        tape: InputTape,
        fromTick: Long,
        toTick: Long,
    ): InputTape = InputTape(frames(tape).filter { it.tick !in fromTick..toTick })

    /** Tape keeping only [controlIds] (isolate one input channel). */
    public fun onlyControls(
        tape: InputTape,
        controlIds: Set<String>,
    ): InputTape =
        InputTape(
            frames(tape).mapNotNull { frame ->
                val kept = frame.values.filterKeys { it in controlIds }
                if (kept.isEmpty()) null else frame.copy(values = kept)
            },
        )

    /** Tape with one control's values scaled (analog sensitivity tests). */
    public fun scaled(
        tape: InputTape,
        controlId: String,
        factor: Float,
    ): InputTape =
        InputTape(
            frames(tape).map { frame ->
                val value = frame.values[controlId]
                if (value == null) {
                    frame
                } else {
                    frame.copy(values = frame.values + (controlId to (value * factor).coerceIn(-1f, 1f)))
                }
            },
        )

    /** Tape with one digital control flipped at [tick] (edge injection). */
    public fun flipped(
        tape: InputTape,
        tick: Long,
        controlId: String,
    ): InputTape {
        val existing = tape.frameAt(tick)
        val flippedValue = if (existing.isPressed(controlId)) 0f else 1f
        return tape.withFrame(
            existing.copy(values = existing.values + (controlId to flippedValue)),
        )
    }

    /**
     * Merges two tapes (co-op: player one's and player two's input).
     * On a same-tick same-control clash, [second] wins and the clash is
     * reported in the returned list instead of silently picking one.
     */
    public fun merge(
        first: InputTape,
        second: InputTape,
    ): Pair<InputTape, List<String>> {
        val clashes = mutableListOf<String>()
        val byTick = LinkedHashMap<Long, MutableMap<String, Float>>()
        for (frame in frames(first)) {
            byTick.getOrPut(frame.tick) { LinkedHashMap() }.putAll(frame.values)
        }
        for (frame in frames(second)) {
            val target = byTick.getOrPut(frame.tick) { LinkedHashMap() }
            for ((controlId, value) in frame.values) {
                val previous = target[controlId]
                if (previous != null && previous != value) {
                    clashes += "tick ${frame.tick} control $controlId: $previous vs $value"
                }
                target[controlId] = value
            }
        }
        val merged = byTick.entries.map { (tick, values) -> InputFrame(tick, values.toMap()) }
        return InputTape(merged) to clashes
    }

    /** Human-readable differences between two tapes, tick by tick. */
    public fun diff(
        first: InputTape,
        second: InputTape,
    ): List<String> {
        val differences = mutableListOf<String>()
        val lastTick = maxOf(first.lastTick, second.lastTick)
        for (tick in 0L..lastTick) {
            val a = first.frameAt(tick).values
            val b = second.frameAt(tick).values
            if (a == b) continue
            val controls = (a.keys + b.keys).sorted()
            for (controlId in controls) {
                val valueA = a[controlId] ?: 0f
                val valueB = b[controlId] ?: 0f
                if (valueA != valueB) {
                    differences += "tick $tick $controlId: $valueA -> $valueB"
                }
            }
        }
        return differences
    }
}

/** Result of delta-debugging a tape against a failure predicate. */
public data class MinimizationResult(
    public val tape: InputTape,
    public val originalFrames: Int,
    public val minimizedFrames: Int,
    public val predicateEvaluations: Int,
) {
    public val reductionRatio: Double
        get() = if (originalFrames == 0) 1.0 else minimizedFrames.toDouble() / originalFrames
}

/**
 * Delta debugging (ddmin) over tape frames: repeatedly tries removing
 * chunks of frames while [stillFails] holds, ending with a 1-minimal
 * tape (removing any single remaining frame makes the failure vanish).
 */
public object TapeMinimizer {
    public fun minimize(
        tape: InputTape,
        stillFails: (InputTape) -> Boolean,
    ): MinimizationResult {
        var evaluations = 0

        fun fails(candidate: List<InputFrame>): Boolean {
            evaluations++
            return stillFails(InputTape(candidate))
        }
        var frames = TapeSurgery.frames(tape)
        require(fails(frames)) { "tape does not reproduce the failure; nothing to minimize" }
        var granularity = 2
        while (frames.size >= 2) {
            val chunkSize = (frames.size + granularity - 1) / granularity
            var reduced = false
            var start = 0
            while (start < frames.size) {
                val candidate = frames.filterIndexed { index, _ -> index !in start until start + chunkSize }
                if (candidate.isNotEmpty() && fails(candidate)) {
                    frames = candidate
                    granularity = maxOf(2, granularity - 1)
                    reduced = true
                    break
                }
                start += chunkSize
            }
            if (!reduced) {
                if (granularity >= frames.size) break
                granularity = minOf(frames.size, granularity * 2)
            }
        }
        // Final single-frame sweep guarantees 1-minimality.
        var index = 0
        while (index < frames.size) {
            val candidate = frames.filterIndexed { i, _ -> i != index }
            if (candidate.isNotEmpty() && fails(candidate)) {
                frames = candidate
            } else {
                index++
            }
        }
        return MinimizationResult(
            tape = InputTape(frames),
            originalFrames = TapeSurgery.frames(tape).size,
            minimizedFrames = frames.size,
            predicateEvaluations = evaluations,
        )
    }

    /**
     * Minimizes control values inside frames too: zeroes each control
     * that the failure does not need (a tape may keep the frame but
     * lose the irrelevant stick wiggle).
     */
    public fun minimizeControls(
        tape: InputTape,
        stillFails: (InputTape) -> Boolean,
    ): InputTape {
        var frames = TapeSurgery.frames(tape)
        require(stillFails(InputTape(frames))) { "tape does not reproduce the failure" }
        var changed = true
        while (changed) {
            changed = false
            outer@ for (frameIndex in frames.indices) {
                for (controlId in frames[frameIndex].values.keys.toList()) {
                    val candidate =
                        frames
                            .mapIndexed { index, frame ->
                                if (index == frameIndex) {
                                    frame.copy(values = frame.values - controlId)
                                } else {
                                    frame
                                }
                            }.filter { it.values.isNotEmpty() }
                    if (stillFails(InputTape(candidate))) {
                        frames = candidate
                        changed = true
                        break@outer
                    }
                }
            }
        }
        return InputTape(frames)
    }
}

/** One line of a golden-text diff. */
public sealed interface DiffLine {
    public data class Context(
        public val text: String,
    ) : DiffLine

    public data class Removed(
        public val text: String,
    ) : DiffLine

    public data class Added(
        public val text: String,
    ) : DiffLine
}

/**
 * Golden text comparison with a real LCS diff and numeric tolerance:
 * lines that differ only in numbers within [numericTolerance] count as
 * equal, so golden files survive harmless float formatting wobble.
 */
public object GoldenText {
    private val numberPattern: Regex = Regex("-?\\d+(\\.\\d+)?([eE][+-]?\\d+)?")

    public fun linesEqual(
        expected: String,
        actual: String,
        numericTolerance: Double = 0.0,
    ): Boolean {
        if (expected == actual) return true
        if (numericTolerance <= 0.0) return false
        val expectedNumbers = numberPattern.findAll(expected).map { it.value.toDouble() }.toList()
        val actualNumbers = numberPattern.findAll(actual).map { it.value.toDouble() }.toList()
        if (expectedNumbers.size != actualNumbers.size) return false
        val expectedSkeleton = numberPattern.replace(expected, "#")
        val actualSkeleton = numberPattern.replace(actual, "#")
        if (expectedSkeleton != actualSkeleton) return false
        return expectedNumbers.zip(actualNumbers).all { (a, b) -> abs(a - b) <= numericTolerance }
    }

    /** LCS line diff; context lines included, order preserved. */
    public fun diff(
        expected: String,
        actual: String,
        numericTolerance: Double = 0.0,
    ): List<DiffLine> {
        val expectedLines = expected.lines()
        val actualLines = actual.lines()
        val rows = expectedLines.size
        val cols = actualLines.size
        // Longest-common-subsequence lengths, filled bottom-up.
        val lcs = Array(rows + 1) { IntArray(cols + 1) }
        for (i in rows - 1 downTo 0) {
            for (j in cols - 1 downTo 0) {
                lcs[i][j] =
                    if (linesEqual(expectedLines[i], actualLines[j], numericTolerance)) {
                        lcs[i + 1][j + 1] + 1
                    } else {
                        maxOf(lcs[i + 1][j], lcs[i][j + 1])
                    }
            }
        }
        val result = mutableListOf<DiffLine>()
        var i = 0
        var j = 0
        while (i < rows && j < cols) {
            when {
                linesEqual(expectedLines[i], actualLines[j], numericTolerance) -> {
                    result += DiffLine.Context(actualLines[j])
                    i++
                    j++
                }
                lcs[i + 1][j] >= lcs[i][j + 1] -> {
                    result += DiffLine.Removed(expectedLines[i])
                    i++
                }
                else -> {
                    result += DiffLine.Added(actualLines[j])
                    j++
                }
            }
        }
        while (i < rows) result += DiffLine.Removed(expectedLines[i++])
        while (j < cols) result += DiffLine.Added(actualLines[j++])
        return result
    }

    public fun matches(
        expected: String,
        actual: String,
        numericTolerance: Double = 0.0,
    ): Boolean = diff(expected, actual, numericTolerance).none { it !is DiffLine.Context }

    /** Unified-diff style rendering for failure messages. */
    public fun render(diff: List<DiffLine>): String =
        diff.joinToString("\n") { line ->
            when (line) {
                is DiffLine.Context -> "  ${line.text}"
                is DiffLine.Removed -> "- ${line.text}"
                is DiffLine.Added -> "+ ${line.text}"
            }
        }

    /**
     * Asserts golden equality with a readable diff; [updateHint] tells
     * the developer how to regenerate the golden file on purpose.
     */
    public fun assertMatches(
        expected: String,
        actual: String,
        numericTolerance: Double = 0.0,
        updateHint: String = "regenerate the golden file if this change is intended",
    ) {
        val diff = diff(expected, actual, numericTolerance)
        check(diff.none { it !is DiffLine.Context }) {
            "golden mismatch ($updateHint):\n${render(diff)}"
        }
    }
}

/**
 * Checkpoint branching over a [HeadlessSimulation]-style step function:
 * run once to a checkpoint tick, then explore alternate tapes from the
 * saved state without re-simulating the prefix.
 */
public class CheckpointedSimulation<S : Any>(
    public val initialState: S,
    public val step: (state: S, input: InputFrame, tick: Long) -> S,
    public val hashState: (S) -> Long,
) {
    private val checkpoints = LinkedHashMap<Long, S>()

    /** Runs [tape] to [checkpointTick] (exclusive) and saves the state. */
    public fun checkpointAt(
        tape: InputTape,
        checkpointTick: Long,
    ): S {
        require(checkpointTick >= 0L) { "checkpoint tick must not be negative" }
        var state = initialState
        for (tick in 0L until checkpointTick) {
            state = step(state, tape.frameAt(tick), tick)
        }
        checkpoints[checkpointTick] = state
        return state
    }

    public fun checkpointTicks(): List<Long> = checkpoints.keys.sorted()

    /**
     * Continues from the checkpoint at [fromTick] with [tape] for
     * [ticks] more ticks; returns final state and per-tick hashes.
     */
    public fun branch(
        fromTick: Long,
        tape: InputTape,
        ticks: Long,
    ): Pair<S, List<Long>> {
        val start =
            checkpoints[fromTick]
                ?: throw IllegalArgumentException("no checkpoint at tick $fromTick; have ${checkpointTicks()}")
        var state = start
        val hashes = mutableListOf<Long>()
        for (offset in 0L until ticks) {
            val tick = fromTick + offset
            state = step(state, tape.frameAt(tick), tick)
            hashes += hashState(state)
        }
        return state to hashes
    }

    /**
     * First tick where two branches from the same checkpoint diverge,
     * or null when they stay identical for [ticks] ticks.
     */
    public fun firstBranchDivergence(
        fromTick: Long,
        first: InputTape,
        second: InputTape,
        ticks: Long,
    ): Long? {
        val firstHashes = branch(fromTick, first, ticks).second
        val secondHashes = branch(fromTick, second, ticks).second
        for (index in firstHashes.indices) {
            if (firstHashes[index] != secondHashes[index]) return fromTick + index
        }
        return null
    }
}

/** One fuzz corpus entry: input bytes plus what they covered. */
public data class CorpusEntry(
    public val input: ByteArray,
    public val coveragePoints: Set<Int>,
    public val foundAtSeed: Long,
) {
    public val hash: Long get() = fnv1a(input)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CorpusEntry) return false
        return input.contentEquals(other.input) &&
            coveragePoints == other.coveragePoints &&
            foundAtSeed == other.foundAtSeed
    }

    override fun hashCode(): Int = hash.toInt()

    public companion object {
        public fun fnv1a(bytes: ByteArray): Long {
            var hash = -3750763034362895579L // FNV-1a 64 offset basis
            for (byte in bytes) {
                hash = hash xor (byte.toLong() and 0xFF)
                hash *= 1099511628211L // FNV prime
            }
            return hash
        }
    }
}

/**
 * Fuzz corpus: keeps inputs that cover new points, rejects duplicates,
 * and can prune entries whose coverage is a subset of the rest.
 */
public class FuzzCorpus {
    private val entries = LinkedHashMap<Long, CorpusEntry>()
    private val covered = LinkedHashSet<Int>()

    public val size: Int get() = entries.size
    public val coveredPoints: Set<Int> get() = covered.toSet()

    /**
     * Offers an input; returns true when it was kept (new coverage or
     * first entry). Duplicates by content hash are always rejected.
     */
    public fun offer(entry: CorpusEntry): Boolean {
        if (entry.hash in entries) return false
        val novel = entry.coveragePoints - covered
        if (novel.isEmpty() && entries.isNotEmpty()) return false
        entries[entry.hash] = entry
        covered += entry.coveragePoints
        return true
    }

    public fun entries(): List<CorpusEntry> = entries.values.toList()

    /**
     * Removes entries whose coverage the others already provide,
     * smallest inputs first (cheap corpus, same coverage).
     */
    public fun prune(): Int {
        var removed = 0
        val bySize = entries.values.sortedBy { it.input.size }
        for (candidate in bySize) {
            val othersCoverage =
                entries.values
                    .filter { it.hash != candidate.hash }
                    .flatMap { it.coveragePoints }
                    .toSet()
            if (candidate.coveragePoints.all { it in othersCoverage }) {
                entries.remove(candidate.hash)
                removed++
            }
        }
        covered.clear()
        covered += entries.values.flatMap { it.coveragePoints }
        return removed
    }

    /** Deterministic pick for mutation round [round] from [seed]. */
    public fun pickForMutation(
        seed: Long,
        round: Int,
    ): CorpusEntry? {
        if (entries.isEmpty()) return null
        val rng = SeededRng(seed + round * 1_000_003L)
        val list = entries.values.toList()
        return list[(rng.nextInt(list.size))]
    }
}

/** Byte-input mutation and crash minimization for fuzzers. */
public object ByteFuzz {
    /** Mutates [input] deterministically from [seed]: flips, truncates, splices. */
    public fun mutate(
        input: ByteArray,
        seed: Long,
        mutations: Int = 4,
    ): ByteArray {
        require(mutations >= 0) { "mutations must not be negative" }
        if (input.isEmpty()) return byteArrayOf(0)
        val rng = SeededRng(seed)
        var result = input.copyOf()
        repeat(mutations) {
            result =
                when (rng.nextInt(5)) {
                    0 -> {
                        val copy = result.copyOf()
                        val index = rng.nextInt(copy.size)
                        copy[index] = (copy[index].toInt() xor (1 shl rng.nextInt(8))).toByte()
                        copy
                    }
                    1 -> {
                        val copy = result.copyOf()
                        copy[rng.nextInt(copy.size)] = rng.nextInt(256).toByte()
                        copy
                    }
                    2 -> if (result.size > 1) result.copyOf(rng.nextInt(result.size)) else result
                    3 -> result + byteArrayOf(rng.nextInt(256).toByte())
                    else -> {
                        val copy = result.copyOf()
                        val a = rng.nextInt(copy.size)
                        val b = rng.nextInt(copy.size)
                        val swap = copy[a]
                        copy[a] = copy[b]
                        copy[b] = swap
                        copy
                    }
                }
            if (result.isEmpty()) result = byteArrayOf(0)
        }
        return result
    }

    /** Delta-debugs a crashing input down while [stillCrashes] holds. */
    public fun minimizeCrash(
        input: ByteArray,
        stillCrashes: (ByteArray) -> Boolean,
    ): ByteArray {
        require(stillCrashes(input)) { "input does not crash; nothing to minimize" }
        var current = input
        var granularity = 2
        while (current.size >= 2) {
            val chunkSize = (current.size + granularity - 1) / granularity
            var reduced = false
            var start = 0
            while (start < current.size) {
                val candidate =
                    current
                        .filterIndexed { index, _ -> index !in start until start + chunkSize }
                        .toByteArray()
                if (candidate.isNotEmpty() && stillCrashes(candidate)) {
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
        return current
    }

    private fun List<Byte>.toByteArray(): ByteArray {
        val result = ByteArray(size)
        forEachIndexed { index, byte -> result[index] = byte }
        return result
    }
}

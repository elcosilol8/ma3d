package dev.ma3d.bench

import dev.ma3d.math.DetHash64
import dev.ma3d.math.DetRng
import dev.ma3d.math.Fixed32
import dev.ma3d.math.FixedVec2

// Wave 8 depth: benchmarks that double as determinism gates. A perf number
// is only accepted if the workload's state hash matches the golden hash —
// a "faster" change that alters simulation results fails loudly instead of
// silently desyncing replays.

public data class BenchSample(
    public val name: String,
    public val iterations: Int,
    public val totalNanos: Long,
    public val stateHash: Long,
) {
    public val nanosPerIteration: Double
        get() = if (iterations == 0) 0.0 else totalNanos.toDouble() / iterations
    public val iterationsPerSecond: Double
        get() = if (totalNanos == 0L) 0.0 else iterations.toDouble() * 1e9 / totalNanos
}

public class DeterminismBench(
    public val warmupIterations: Int = 3,
    public val measureIterations: Int = 10,
) {
    init {
        require(warmupIterations >= 0 && measureIterations > 0) { "iteration counts invalid" }
    }

    /**
     * Runs [workload] (returns a state hash) after warmup. Every run must
     * produce the same hash; a mismatch throws, because the workload is
     * supposed to be deterministic.
     */
    public fun run(
        name: String,
        workload: () -> Long,
    ): BenchSample {
        var expectedHash: Long? = null
        repeat(warmupIterations) {
            val hash = workload()
            if (expectedHash == null) expectedHash = hash
            require(hash == expectedHash) {
                "bench $name is non-deterministic in warmup: $hash != $expectedHash"
            }
        }
        val started = System.nanoTime()
        repeat(measureIterations) {
            val hash = workload()
            if (expectedHash == null) expectedHash = hash
            require(hash == expectedHash) {
                "bench $name is non-deterministic: $hash != $expectedHash"
            }
        }
        val elapsed = System.nanoTime() - started
        return BenchSample(name, measureIterations, elapsed, expectedHash ?: 0L)
    }

    /** Compares against a golden hash recorded in CI. */
    public fun verifyGolden(
        sample: BenchSample,
        goldenHash: Long,
    ): Boolean = sample.stateHash == goldenHash
}

/** Percentile statistics over repeated samples (median-first reporting). */
public class DetBenchStatistics(
    samples: List<BenchSample>,
) {
    private val sortedNanos: List<Double> =
        samples.map { it.nanosPerIteration }.sorted()

    init {
        require(samples.isNotEmpty()) { "statistics need samples" }
    }

    public val count: Int get() = sortedNanos.size
    public val min: Double get() = sortedNanos.first()
    public val max: Double get() = sortedNanos.last()
    public val median: Double get() = percentile(50.0)
    public val mean: Double get() = sortedNanos.average()

    public fun percentile(percent: Double): Double {
        require(percent in 0.0..100.0) { "percent out of range" }
        if (sortedNanos.size == 1) return sortedNanos.first()
        val rank = percent / 100.0 * (sortedNanos.size - 1)
        val lower = rank.toInt()
        val fraction = rank - lower
        val upper = minOf(lower + 1, sortedNanos.lastIndex)
        return sortedNanos[lower] + (sortedNanos[upper] - sortedNanos[lower]) * fraction
    }

    /** Coefficient of variation; above ~0.1 the machine is too noisy. */
    public val coefficientOfVariation: Double
        get() {
            if (mean == 0.0) return 0.0
            val variance =
                sortedNanos.sumOf { (it - mean) * (it - mean) } / sortedNanos.size
            return kotlin.math.sqrt(variance) / mean
        }

    public val isNoisy: Boolean get() = coefficientOfVariation > 0.1
}

/** Regression gate: fails when median regresses beyond [tolerance]. */
public class DetRegressionGate(
    public val tolerance: Double = 0.10,
) {
    public data class Verdict(
        public val passed: Boolean,
        public val baselineMedianNanos: Double,
        public val currentMedianNanos: Double,
        public val regressionFraction: Double,
        public val hashMatches: Boolean,
    )

    public fun evaluate(
        baseline: BenchSample,
        current: BenchSample,
    ): Verdict {
        val hashMatches = baseline.stateHash == current.stateHash
        val regression =
            if (baseline.nanosPerIteration == 0.0) {
                0.0
            } else {
                (current.nanosPerIteration - baseline.nanosPerIteration) /
                    baseline.nanosPerIteration
            }
        return Verdict(
            passed = hashMatches && regression <= tolerance,
            baselineMedianNanos = baseline.nanosPerIteration,
            currentMedianNanos = current.nanosPerIteration,
            regressionFraction = regression,
            hashMatches = hashMatches,
        )
    }
}

/**
 * Reference deterministic workloads used by CI perf gates. They exercise
 * the same shapes the engine runs per tick: fixed-point integration,
 * spatial hashing, RNG streams and state hashing.
 */
public object ReferenceWorkloads {
    /** N bodies integrating under gravity with pairwise separation. */
    public fun fixedPointBodies(
        bodyCount: Int = 256,
        ticks: Int = 120,
    ): Long {
        val rng = DetRng(42L, 7L)
        val positions =
            Array(bodyCount) {
                FixedVec2(rng.nextFixedIn(Fixed32.ZERO, Fixed32.ofInt(50)), rng.nextFixedIn(Fixed32.ZERO, Fixed32.ofInt(50)))
            }
        val velocities =
            Array(bodyCount) {
                FixedVec2(rng.nextFixedIn(-Fixed32.ONE, Fixed32.ONE), rng.nextFixedIn(-Fixed32.ONE, Fixed32.ONE))
            }
        val dt = Fixed32.ofRatio(1, 60)
        val gravity = FixedVec2.of(0.0, -9.8)
        repeat(ticks) {
            for (index in 0 until bodyCount) {
                velocities[index] += gravity * dt
                positions[index] += velocities[index] * dt
                if (positions[index].y.raw < 0) {
                    positions[index] = FixedVec2(positions[index].x, Fixed32.ZERO)
                    velocities[index] =
                        FixedVec2(velocities[index].x, -velocities[index].y * Fixed32.HALF)
                }
            }
        }
        val hash = DetHash64()
        for (index in 0 until bodyCount) {
            hash.mixVec2(0, positions[index])
            hash.mixVec2(2, velocities[index])
        }
        return hash.value
    }

    /** Spatial-hash broadphase pair counting over a jittered grid. */
    public fun spatialHashPairs(
        bodyCount: Int = 1024,
        cellShift: Int = 17,
    ): Long {
        val rng = DetRng(1234L, 3L)
        val cells = mutableMapOf<Pair<Int, Int>, MutableList<Int>>()
        val positions =
            Array(bodyCount) {
                FixedVec2(
                    rng.nextFixedIn(Fixed32.ZERO, Fixed32.ofInt(64)),
                    rng.nextFixedIn(Fixed32.ZERO, Fixed32.ofInt(64)),
                )
            }
        positions.forEachIndexed { index, position ->
            val cell = (position.x.raw shr cellShift) to (position.y.raw shr cellShift)
            cells.getOrPut(cell) { mutableListOf() }.add(index)
        }
        var pairs = 0L
        for (ids in cells.values) {
            val sorted = ids.sorted()
            for (i in sorted.indices) {
                for (j in i + 1 until sorted.size) {
                    val a = positions[sorted[i]]
                    val b = positions[sorted[j]]
                    if (a.distanceTo(b) < Fixed32.ofInt(2)) pairs++
                }
            }
        }
        return DetHash64.of(pairs, bodyCount.toLong())
    }

    /** RNG stream throughput + distribution sanity hash. */
    public fun rngStreams(draws: Int = 100_000): Long {
        val streams =
            listOf(
                DetRng.named(99L, "ai"),
                DetRng.named(99L, "loot"),
                DetRng.named(99L, "physics"),
            )
        val hash = DetHash64()
        repeat(draws) { index ->
            hash.mixInt(index % 3, streams[index % 3].nextInt(1000))
        }
        return hash.value
    }

    /** State-hash cost over a synthetic entity set. */
    public fun stateHashing(entityCount: Int = 4096): Long {
        val hash = DetHash64()
        for (entity in 0 until entityCount) {
            hash.mixInt(0, entity)
            hash.mixFixed(1, Fixed32(entity * 7919))
            hash.mixFixed(2, Fixed32(entity * 104729))
            hash.mixInt(3, entity % 17)
        }
        return hash.value
    }
}

/** Frame budget accounting: where the 16.6 ms went, per system. */
public class DetFrameBudgetTracker(
    public val budgetNanos: Long = 16_666_667L,
) {
    private val systemNanos = sortedMapOf<String, Long>()
    private val systemCalls = sortedMapOf<String, Long>()

    public var framesRecorded: Long = 0L
        private set
    public var overBudgetFrames: Long = 0L
        private set

    public fun record(
        system: String,
        nanos: Long,
    ) {
        systemNanos[system] = (systemNanos[system] ?: 0L) + nanos
        systemCalls[system] = (systemCalls[system] ?: 0L) + 1L
    }

    public inline fun <T> measure(
        system: String,
        block: () -> T,
    ): T {
        val started = System.nanoTime()
        val result = block()
        record(system, System.nanoTime() - started)
        return result
    }

    public fun endFrame(frameNanos: Long) {
        framesRecorded++
        if (frameNanos > budgetNanos) overBudgetFrames++
    }

    public fun averageNanos(system: String): Double {
        val calls = systemCalls[system] ?: return 0.0
        return (systemNanos[system] ?: 0L).toDouble() / calls
    }

    /** Systems sorted by total cost, most expensive first. */
    public fun hotSystems(): List<Pair<String, Long>> =
        systemNanos.entries
            .sortedByDescending { it.value }
            .map { it.key to it.value }

    public val overBudgetFraction: Double
        get() = if (framesRecorded == 0L) 0.0 else overBudgetFrames.toDouble() / framesRecorded

    public fun reset() {
        systemNanos.clear()
        systemCalls.clear()
        framesRecorded = 0L
        overBudgetFrames = 0L
    }
}

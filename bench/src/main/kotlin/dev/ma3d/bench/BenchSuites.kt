package dev.ma3d.bench

import dev.ma3d.ecs.Component
import dev.ma3d.ecs.World
import dev.ma3d.math.Vec3
import kotlin.math.sqrt

/**
 * Reproducible microbenchmark suites for engine hot paths.
 *
 * Every workload is a pure function of its size parameter and returns a
 * checksum of the work performed. The runner verifies the checksum is
 * identical on every iteration (a workload that is not deterministic, or
 * whose result the JIT eliminated, fails loudly instead of reporting a
 * meaningless number), then reports median/p95/mean plus throughput in
 * markdown and CSV. Sizes are parameters so CI can run the small suite and
 * a developer machine the large one with the same code.
 *
 * Numbers from a shared VM are indicative, not contractual; the checksum
 * and the relative ordering are the reproducible part.
 */

public data class BenchCase(
    public val name: String,
    public val description: String,
    /** Operations performed per iteration, for throughput reporting. */
    public val operationsPerIteration: Long,
    public val workload: () -> Long,
) {
    init {
        require(name.isNotBlank()) { "bench case name must not be blank" }
        require(operationsPerIteration > 0L) { "operationsPerIteration must be positive" }
    }
}

public data class BenchCaseResult(
    public val name: String,
    public val description: String,
    public val iterations: Int,
    public val checksum: Long,
    public val stats: SampleStats,
    public val operationsPerIteration: Long,
) {
    public val medianNanos: Double get() = stats.median

    public val opsPerSecond: Double
        get() = if (stats.median <= 0.0) 0.0 else operationsPerIteration / stats.median * 1e9

    public fun toLine(): String =
        "$name median=${Histogram.formatNanos(stats.median.toLong())} " +
            "p95=${Histogram.formatNanos(stats.p95.toLong())} " +
            "mean=${Histogram.formatNanos(stats.mean.toLong())} " +
            "throughput=${Throughput.formatRate(opsPerSecond)} checksum=$checksum"

    public fun toCsvRow(): String =
        "$name,$iterations,${stats.median.toLong()},${stats.p95.toLong()}," +
            "${stats.mean.toLong()},${opsPerSecond.toLong()},$checksum"
}

public data class BenchSuiteReport(
    public val suiteName: String,
    public val results: List<BenchCaseResult>,
) {
    public fun result(name: String): BenchCaseResult =
        results.firstOrNull { it.name == name }
            ?: throw IllegalArgumentException("no bench result named '$name'")

    public fun toMarkdown(): String {
        val lines = mutableListOf<String>()
        lines.add("## $suiteName")
        lines.add("")
        lines.add("| case | median | p95 | mean | throughput | checksum |")
        lines.add("| --- | ---: | ---: | ---: | ---: | ---: |")
        for (result in results) {
            lines.add(
                "| ${result.name} | ${Histogram.formatNanos(result.stats.median.toLong())} | " +
                    "${Histogram.formatNanos(result.stats.p95.toLong())} | " +
                    "${Histogram.formatNanos(result.stats.mean.toLong())} | " +
                    "${Throughput.formatRate(result.opsPerSecond)} | ${result.checksum} |",
            )
        }
        return lines.joinToString("\n") + "\n"
    }

    public fun toCsv(): String {
        val lines = mutableListOf("case,iterations,median_ns,p95_ns,mean_ns,ops_per_second,checksum")
        for (result in results) lines.add(result.toCsvRow())
        return lines.joinToString("\n") + "\n"
    }

    public fun toText(): String =
        (listOf("suite $suiteName (${results.size} cases)") + results.map { "  " + it.toLine() })
            .joinToString("\n")

    /**
     * Compares against a baseline report case by case. Cases missing from
     * either side are reported, not silently skipped.
     */
    public fun compareTo(
        baseline: BenchSuiteReport,
        thresholdPercent: Double = 5.0,
    ): List<String> {
        val lines = mutableListOf<String>()
        for (result in results) {
            val base = baseline.results.firstOrNull { it.name == result.name }
            if (base == null) {
                lines.add("${result.name}: no baseline")
                continue
            }
            if (base.checksum != result.checksum) {
                lines.add("${result.name}: CHECKSUM CHANGED ${base.checksum} -> ${result.checksum}")
                continue
            }
            val verdict = RegressionCheck.compare(base.stats, result.stats, thresholdPercent)
            lines.add("${result.name}: ${verdict.message}")
        }
        for (base in baseline.results) {
            if (results.none { it.name == base.name }) {
                lines.add("${base.name}: missing from current run")
            }
        }
        return lines
    }
}

public class BenchSuiteRunner(
    public val warmupIterations: Int = 5,
    public val iterations: Int = 25,
) {
    init {
        require(warmupIterations >= 0) { "warmupIterations must be >= 0" }
        require(iterations > 0) { "iterations must be positive" }
    }

    public fun run(
        suiteName: String,
        cases: List<BenchCase>,
    ): BenchSuiteReport {
        require(cases.isNotEmpty()) { "bench suite needs at least one case" }
        require(cases.map { it.name }.distinct().size == cases.size) { "duplicate bench case name" }
        val results = cases.map { runCase(it) }
        return BenchSuiteReport(suiteName, results)
    }

    public fun runCase(case: BenchCase): BenchCaseResult {
        var expectedChecksum: Long? = null

        fun checkedRun(): Long {
            val checksum = case.workload()
            val expected = expectedChecksum
            if (expected == null) {
                expectedChecksum = checksum
            } else {
                check(checksum == expected) {
                    "bench case '${case.name}' is not deterministic: $checksum != $expected"
                }
            }
            return checksum
        }
        repeat(warmupIterations) { checkedRun() }
        val samples = DoubleArray(iterations)
        for (i in 0 until iterations) {
            val start = System.nanoTime()
            checkedRun()
            samples[i] = (System.nanoTime() - start).toDouble()
        }
        return BenchCaseResult(
            name = case.name,
            description = case.description,
            iterations = iterations,
            checksum = expectedChecksum ?: 0L,
            stats = SampleStats.of(samples),
            operationsPerIteration = case.operationsPerIteration,
        )
    }
}

/** Deterministic splitmix-style generator for workload data (no clock, no seed drift). */
internal class WorkloadRng(
    seed: Long,
) {
    private var state: Long = seed

    fun nextLong(): Long {
        state += -7046029254386353131L
        var z = state
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    fun nextFloat(): Float = (nextLong() ushr 40).toFloat() / (1 shl 24).toFloat()

    fun nextInt(bound: Int): Int = ((nextLong() ushr 33) % bound).toInt()
}

private data class BenchPosition(
    val x: Float,
    val y: Float,
    val z: Float,
) : Component

private data class BenchVelocity(
    val x: Float,
    val y: Float,
    val z: Float,
) : Component

/**
 * The standard engine suite. [scale] multiplies every workload size:
 * 1 is the developer default, smaller values suit CI smoke runs.
 */
public object EngineBenchSuites {
    public fun standard(scale: Int = 1): List<BenchCase> {
        require(scale > 0) { "scale must be positive" }
        return listOf(
            vec3Math(20_000 * scale),
            ecsSpawnQuery(2_000 * scale),
            ecsIntegrate(2_000 * scale, 30),
            histogramRecord(50_000 * scale),
            profilerFrame(200 * scale),
            sortInts(10_000 * scale),
            hashChain(20_000 * scale),
        )
    }

    /** Vec3 arithmetic: the inner loop of physics, animation and steering. */
    public fun vec3Math(operations: Int): BenchCase {
        require(operations > 0) { "operations must be positive" }
        return BenchCase(
            name = "vec3-math",
            description = "Vec3 add/scale/dot/cross/normalize chain",
            operationsPerIteration = operations.toLong(),
        ) {
            val rng = WorkloadRng(0x5EEDL)
            var acc = Vec3.ZERO
            var checksum = 0L
            repeat(operations) {
                val v = Vec3(rng.nextFloat() - 0.5f, rng.nextFloat() - 0.5f, rng.nextFloat() - 0.5f)
                val crossed = v.cross(Vec3.UNIT_Y)
                val normalized = (acc + crossed).normalized()
                acc = normalized * 0.999f + v * 0.001f
                checksum = checksum xor (acc.x.toRawBits().toLong() shl 1)
                checksum += (acc.dot(v) * 1000f).toLong()
            }
            checksum xor acc.y.toRawBits().toLong()
        }
    }

    /** ECS spawn + component attach + two-component query + destroy. */
    public fun ecsSpawnQuery(entities: Int): BenchCase {
        require(entities > 0) { "entities must be positive" }
        return BenchCase(
            name = "ecs-spawn-query",
            description = "create entities, attach 2 components, query2, destroy",
            operationsPerIteration = entities.toLong() * 4L,
        ) {
            val world = World()
            val rng = WorkloadRng(1234L)
            val handles = ArrayList<dev.ma3d.ecs.Entity>(entities)
            repeat(entities) {
                val entity = world.createEntity()
                world.set(entity, BenchPosition(rng.nextFloat(), rng.nextFloat(), rng.nextFloat()))
                world.set(entity, BenchVelocity(rng.nextFloat(), 0f, rng.nextFloat()))
                handles.add(entity)
            }
            var checksum = 0L
            world.query2<BenchPosition, BenchVelocity> { entity, position, velocity ->
                checksum += entity.index.toLong()
                checksum = checksum xor ((position.x + velocity.x) * 10000f).toLong()
            }
            for (entity in handles) {
                if (world.destroyEntity(entity)) checksum++
            }
            checksum + world.entityCount
        }
    }

    /** ECS integration pass: query and rewrite positions for several steps. */
    public fun ecsIntegrate(
        entities: Int,
        steps: Int,
    ): BenchCase {
        require(entities > 0 && steps > 0) { "entities/steps must be positive" }
        return BenchCase(
            name = "ecs-integrate",
            description = "query2 position += velocity * dt, repeated steps",
            operationsPerIteration = entities.toLong() * steps,
        ) {
            val world = World()
            val rng = WorkloadRng(987L)
            repeat(entities) {
                val entity = world.createEntity()
                world.set(entity, BenchPosition(rng.nextFloat() * 10f, 0f, rng.nextFloat() * 10f))
                world.set(
                    entity,
                    BenchVelocity(rng.nextFloat() - 0.5f, 0f, rng.nextFloat() - 0.5f),
                )
            }
            val dt = 1f / 60f
            repeat(steps) {
                val updates = mutableListOf<Pair<dev.ma3d.ecs.Entity, BenchPosition>>()
                world.query2<BenchPosition, BenchVelocity> { entity, position, velocity ->
                    updates.add(
                        entity to
                            BenchPosition(
                                position.x + velocity.x * dt,
                                position.y,
                                position.z + velocity.z * dt,
                            ),
                    )
                }
                for ((entity, position) in updates) world.set(entity, position)
            }
            var checksum = 0L
            world.forEach<BenchPosition> { _, position ->
                checksum += (position.x * 1000f).toLong() + (position.z * 100f).toLong()
            }
            checksum
        }
    }

    /** Histogram record + percentile: the always-on profiling cost. */
    public fun histogramRecord(samples: Int): BenchCase {
        require(samples > 0) { "samples must be positive" }
        return BenchCase(
            name = "histogram-record",
            description = "Histogram.record plus p50/p95/p99",
            operationsPerIteration = samples.toLong(),
        ) {
            val histogram = Histogram()
            val rng = WorkloadRng(42L)
            repeat(samples) {
                histogram.record((rng.nextFloat() * 4_000_000f).toLong())
            }
            val p50 = histogram.percentile(0.50).toLong()
            val p95 = histogram.percentile(0.95).toLong()
            val p99 = histogram.percentile(0.99).toLong()
            histogram.count + p50 + p95 + p99 + histogram.overflowCount
        }
    }

    /** Profiler frame overhead with nested marks and counters (manual clock). */
    public fun profilerFrame(frames: Int): BenchCase {
        require(frames > 0) { "frames must be positive" }
        return BenchCase(
            name = "profiler-frame",
            description = "begin/end frame, 6 system marks, counters, budget check",
            operationsPerIteration = frames.toLong() * 6L,
        ) {
            val clock = ManualClock()
            val profiler = Profiler(clock, historyCapacity = 64)
            val enforcer =
                BudgetEnforcer(
                    listOf(
                        SystemBudget.of("physics", 4.0, maxEntities = 512),
                        SystemBudget.of("render", 6.0, maxDrawCalls = 900),
                    ),
                )
            var checksum = 0L
            for (frame in 0 until frames) {
                profiler.beginFrame(frame.toLong())
                for (system in listOf("input", "ai", "physics", "animation", "audio", "render")) {
                    profiler.measure(system) { clock.advanceMicros(120L) }
                    profiler.count(system, "entitiesProcessed", 64L)
                }
                profiler.gauge("physics", SystemBudget.GAUGE_ENTITIES, 256L)
                profiler.count("render", SystemBudget.COUNTER_DRAW_CALLS, 300L)
                val snapshot = profiler.endFrame()
                checksum += snapshot.totalNanos / 1000L
                checksum += enforcer.check(snapshot).violations.size
            }
            checksum + profiler.framesCompleted
        }
    }

    /** Sorting render-queue-sized int arrays with a deterministic shuffle. */
    public fun sortInts(size: Int): BenchCase {
        require(size > 0) { "size must be positive" }
        return BenchCase(
            name = "sort-ints",
            description = "shuffle + sort of an int array (render queue shape)",
            operationsPerIteration = size.toLong(),
        ) {
            val rng = WorkloadRng(777L)
            val values = IntArray(size) { it }
            for (i in values.size - 1 downTo 1) {
                val j = rng.nextInt(i + 1)
                val tmp = values[i]
                values[i] = values[j]
                values[j] = tmp
            }
            values.sort()
            var checksum = 0L
            for (i in values.indices step 97) checksum += values[i].toLong() * (i + 1)
            checksum + values.first() + values.last()
        }
    }

    /** FNV-1a hash chain over synthetic entity state (replay verification). */
    public fun hashChain(entities: Int): BenchCase {
        require(entities > 0) { "entities must be positive" }
        return BenchCase(
            name = "hash-chain",
            description = "FNV-1a fold of position/health words per entity",
            operationsPerIteration = entities.toLong() * 4L,
        ) {
            val rng = WorkloadRng(31337L)
            var hash = -3750763034362895579L
            repeat(entities) {
                val words =
                    longArrayOf(
                        rng.nextFloat().toRawBits().toLong(),
                        rng.nextFloat().toRawBits().toLong(),
                        (rng.nextFloat() * 100f).toLong(),
                        sqrt(rng.nextFloat().toDouble()).toRawBits(),
                    )
                for (word in words) {
                    hash = hash xor word
                    hash *= 1099511628211L
                }
            }
            hash
        }
    }
}

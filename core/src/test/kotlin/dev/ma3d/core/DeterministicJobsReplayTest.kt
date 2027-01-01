package dev.ma3d.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeterministicJobsReplayTest {
    @Test fun `plan respects dependencies and balances lanes`() {
        val scheduler = DeterministicJobScheduler(laneCount = 2)
        val tasks =
            listOf(
                DeterministicTask("a", estimatedCost = 10) { 1 },
                DeterministicTask("b", estimatedCost = 10) { 2 },
                DeterministicTask("c", dependencies = setOf("a", "b"), estimatedCost = 5) { 3 },
                DeterministicTask("d", dependencies = setOf("c"), estimatedCost = 5) { 4 },
            )
        val plan = scheduler.plan(tasks)
        assertEquals(3, plan.waveCount)
        assertEquals(20L, scheduler.criticalPathCost(tasks))
        assertEquals(20L, plan.makespanCost)
        assertTrue(plan.task("c").startCost >= 10L)
        assertEquals(listOf(15L, 15L), plan.laneLoads().sorted())
        val results = scheduler.execute(tasks)
        assertEquals(mapOf("a" to 1, "b" to 2, "c" to 3, "d" to 4), results)
        assertEquals(listOf("a", "b", "c", "d"), results.keys.toList())
    }

    @Test fun `plan rejects cycles duplicates and unknown dependencies`() {
        val scheduler = DeterministicJobScheduler(laneCount = 4)
        assertFailsWith<ScheduleException> {
            scheduler.plan(
                listOf(
                    DeterministicTask("a", dependencies = setOf("b")) { 1 },
                    DeterministicTask("b", dependencies = setOf("a")) { 2 },
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            scheduler.plan(
                listOf(
                    DeterministicTask("a") { 1 },
                    DeterministicTask("a") { 2 },
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            scheduler.plan(listOf(DeterministicTask("a", dependencies = setOf("ghost")) { 1 }))
        }
    }

    @Test fun `execution result independent of lane count`() {
        fun buildTasks(): List<DeterministicTask<Int>> =
            (0 until 40).map { index ->
                DeterministicTask(
                    id = "t$index",
                    dependencies = if (index >= 2) setOf("t${index - 2}") else emptySet(),
                    estimatedCost = index % 5 + 1,
                ) { index * index }
            }
        val single = DeterministicJobScheduler(1).execute(buildTasks())
        val many = DeterministicJobScheduler(8).execute(buildTasks())
        assertEquals(single, many)
    }

    @Test fun `partition strategies cover range exactly`() {
        for (strategy in PartitionStrategy.entries) {
            val ranges = WorkPartitioner.partition(1000, 4, strategy, fixedChunkSize = 128)
            assertEquals(0, ranges.first().start)
            assertEquals(1000, ranges.last().endExclusive)
            assertEquals(1000, ranges.sumOf { it.size })
            for (i in 1 until ranges.size) {
                assertEquals(ranges[i - 1].endExclusive, ranges[i].start)
            }
        }
        assertEquals(emptyList(), WorkPartitioner.partition(0, 4))
        assertEquals(3, WorkPartitioner.partition(3, 16).size)
    }

    @Test fun `deterministic parallel map reduce prefix sums`() {
        val items = (1..500).toList()
        val mapped = DeterministicParallel.map(items, laneCount = 4) { _, value -> value * 2 }
        assertEquals(items.map { it * 2 }, mapped)
        val sum = DeterministicParallel.reduce(items, laneCount = 4, identity = 0) { a, b -> a + b }
        assertEquals(items.sum(), sum)
        val doubles = DoubleArray(1000) { 0.1 }
        val sumOneLane = DeterministicParallel.sumDoubles(doubles, laneCount = 1)
        val sumManyLanes = DeterministicParallel.sumDoubles(doubles, laneCount = 8)
        assertEquals(sumOneLane, sumManyLanes)
        val prefix = DeterministicParallel.prefixSums(longArrayOf(1, 2, 3, 4), laneCount = 2, chunkSize = 2)
        assertEquals(listOf(1L, 3L, 6L, 10L), prefix.toList())
    }

    @Test fun `retry policy backoff and outcomes`() {
        val policy = RetryPolicy(maxAttempts = 4, initialBackoffTicks = 2L, backoffMultiplier = 3L)
        assertEquals(listOf(0L, 2L, 6L, 18L), (1..4).map { policy.backoffTicks(it) })
        var attempts = 0
        val waits = mutableListOf<Long>()
        val outcome =
            runWithRetry(policy, waitTicks = { waits.add(it) }) {
                attempts++
                if (attempts < 3) throw IllegalStateException("boom $attempts")
                "ok"
            }
        assertTrue(outcome is RetryOutcome.Success)
        assertEquals(3, (outcome as RetryOutcome.Success).attempts)
        assertEquals(listOf(2L, 6L), waits)
        val failure = runWithRetry<String>(policy) { throw IllegalStateException("always") }
        assertTrue(failure is RetryOutcome.Failure)
        assertEquals(4, (failure as RetryOutcome.Failure).attempts)
    }

    @Test fun `frame job budget admits by priority and ages starved jobs`() {
        val budget = FrameJobBudget(budgetCostPerFrame = 10, agingFramesPerPriorityStep = 5)
        budget.enqueue("low", priority = 10, estimatedCost = 6, frame = 0L)
        budget.enqueue("high", priority = 0, estimatedCost = 6, frame = 0L)
        val first = budget.admitFrame(frame = 0L)
        assertEquals(listOf("high"), first.admitted.map { it.id })
        assertEquals(listOf("low"), first.deferred.map { it.id })
        val second = budget.admitFrame(frame = 1L)
        assertEquals(listOf("low"), second.admitted.map { it.id })
        // Oversized job still admitted alone.
        budget.enqueue("huge", priority = 0, estimatedCost = 100, frame = 2L)
        assertEquals(listOf("huge"), budget.admitFrame(frame = 2L).admitted.map { it.id })
        assertEquals(0, budget.pendingCount)
    }

    private data class SimState(
        val positions: Map<Int, Int>,
    )

    private fun newSimulation(): DeterministicSimulation<SimState, Int> =
        DeterministicSimulation(
            initialState = SimState(mapOf(1 to 0, 2 to 100)),
            inputCodec = LambdaInputCodec({ byteArrayOf(it.toByte()) }, { it[0].toInt() }),
            step = { state, inputs ->
                SimState(
                    state.positions.mapValues { (player, position) ->
                        position + (inputs.byPlayer[player] ?: 0)
                    },
                )
            },
            hashState = { state ->
                val hasher = StateHasher()
                for ((player, position) in state.positions.entries.sortedBy { it.key }) {
                    hasher.addInt(player)
                    hasher.addInt(position)
                }
                hasher.result()
            },
            snapshotEveryTicks = 10L,
        )

    @Test fun `simulation replay verifies and locates divergence`() {
        val simulation = newSimulation()
        repeat(50) { tick ->
            simulation.advance(mapOf(1 to 1, 2 to if (tick % 2 == 0) -1 else 0))
        }
        assertEquals(50L, simulation.tick)
        assertEquals(50, simulation.state.positions[1])
        val verified =
            ReplayVerifierCore.verify(
                initialState = SimState(mapOf(1 to 0, 2 to 100)),
                log = simulation.inputLog,
                expectedHashes = simulation.hashes(),
                step = { state, inputs ->
                    SimState(
                        state.positions.mapValues { (player, position) ->
                            position + (inputs.byPlayer[player] ?: 0)
                        },
                    )
                },
                hashState = { state ->
                    val hasher = StateHasher()
                    for ((player, position) in state.positions.entries.sortedBy { it.key }) {
                        hasher.addInt(player)
                        hasher.addInt(position)
                    }
                    hasher.result()
                },
            )
        assertTrue(verified is ReplayVerification.Verified)
        val tampered = simulation.hashes().toMutableMap()
        tampered[25L] = tampered.getValue(25L) + 1L
        assertEquals(25L, ReplayVerifierCore.firstDivergence(tampered, simulation.hashes()))
        assertEquals(null, ReplayVerifierCore.firstDivergence(simulation.hashes(), simulation.hashes()))
    }

    @Test fun `rollback resimulates with late input replacement`() {
        val simulation = newSimulation()
        repeat(30) { simulation.advance(mapOf(1 to 1, 2 to 0)) }
        val hashBefore = simulation.stateHash()
        val resimulated =
            simulation.rollbackAndResimulate(
                targetTick = 20L,
                replacements = mapOf(21L to mapOf(1 to 5, 2 to 0)),
            )
        assertTrue(resimulated >= 10)
        assertEquals(34, simulation.state.positions[1])
        assertTrue(simulation.stateHash() != hashBefore)
        assertEquals(30L, simulation.tick)
    }

    @Test fun `input log encodes decodes and chain verifies`() {
        val codec = LambdaInputCodec<Int>({ byteArrayOf(it.toByte()) }, { it[0].toInt() })
        val log = InputLog(codec)
        for (tick in 1L..10L) {
            log.append(TickInputs(tick, mapOf(2 to tick.toInt(), 1 to 1)))
        }
        assertTrue(log.verifyChain())
        val decoded = InputLog.decode(log.encode(), codec)
        assertEquals(10, decoded.size)
        assertEquals(log.headChainHash(), decoded.headChainHash())
        assertEquals(mapOf(1 to 1, 2 to 7), decoded.entryAt(7L)?.byPlayer)
        assertFailsWith<IllegalArgumentException> {
            log.append(TickInputs(99L, mapOf(1 to 0)))
        }
        val corrupted = log.encode()
        corrupted[corrupted.size - 6] = (corrupted[corrupted.size - 6] + 1).toByte()
        assertFailsWith<CoreFormatException> { InputLog.decode(corrupted, codec) }
    }

    @Test fun `snapshot ring and desync detector`() {
        val ring = SnapshotRing<String>(capacity = 3)
        for (tick in 0L..9L) ring.store(tick, "s$tick")
        assertEquals(3, ring.size)
        assertEquals(9L, ring.newestTick)
        assertEquals(8L to "s8", ring.atOrBefore(8L))
        assertEquals(null, ring.at(0L))

        val detector = DesyncDetector()
        for (tick in 1L..5L) {
            detector.recordLocal(tick, tick * 10L)
            detector.recordRemote(tick, if (tick == 4L) 999L else tick * 10L)
        }
        assertTrue(detector.isDesynced)
        assertEquals(4L, detector.firstDivergentTick)
        assertEquals(5L, detector.lastAgreedTick())
        detector.reset()
        assertFalse(detector.isDesynced)
    }
}

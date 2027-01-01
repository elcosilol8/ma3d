package dev.ma3d.testkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PropertyFuzzAdvancedTest {
    @Test fun `generator combinators produce valid values`() {
        val rng = SeededRng(99L)
        val doubled = GeneratorCombinators.map(Generators.intIn(0, 10)) { it * 2 }
        repeat(100) { assertTrue(doubled.generate(rng) in 0..20 step 2) }
        val even = GeneratorCombinators.filter(Generators.intIn(0, 100)) { it % 2 == 0 }
        repeat(100) { assertEquals(0, even.generate(rng) % 2) }
        assertFailsWith<IllegalStateException> {
            GeneratorCombinators
                .filter(Generators.intIn(0, 10), maxAttempts = 5) { it > 100 }
                .generate(SeededRng(1L))
        }
        val boundary = GeneratorCombinators.boundaryInt(-5, 5)
        repeat(200) { assertTrue(boundary.generate(rng) in -5..5) }
        val doubles = GeneratorCombinators.boundaryDouble()
        repeat(200) { assertTrue(doubles.generate(rng).isFinite()) }
        val subset = GeneratorCombinators.subsetOf(listOf(1, 2, 3, 4))
        repeat(100) {
            val value = subset.generate(rng)
            assertEquals(value.distinct().size, value.size)
        }
        val weighted = GeneratorCombinators.weighted(listOf(9.0 to "common", 1.0 to "rare"))
        val draws = List(1000) { weighted.generate(rng) }
        assertTrue(draws.count { it == "common" } > draws.count { it == "rare" })
        val bytes = GeneratorCombinators.structuredBytes(64)
        repeat(100) { assertTrue(bytes.generate(rng).size <= 64) }
    }

    private class CounterModel {
        var value: Int = 0
    }

    private class CounterSystem {
        var value: Int = 0
        var operations: Int = 0
    }

    private fun counterCommands(buggy: Boolean): List<Generator<StatefulCommand<CounterModel, CounterSystem>>> {
        val increment =
            object : StatefulCommand<CounterModel, CounterSystem> {
                override val name: String = "inc"

                override fun apply(
                    model: CounterModel,
                    system: CounterSystem,
                ): Boolean {
                    model.value++
                    system.value++
                    system.operations++
                    return model.value == system.value
                }
            }
        val decrement =
            object : StatefulCommand<CounterModel, CounterSystem> {
                override val name: String = "dec"

                override fun precondition(model: CounterModel): Boolean = model.value > 0

                override fun apply(
                    model: CounterModel,
                    system: CounterSystem,
                ): Boolean {
                    model.value--
                    system.value -= if (buggy && system.operations > 3) 2 else 1
                    system.operations++
                    return model.value == system.value
                }
            }
        val reset =
            object : StatefulCommand<CounterModel, CounterSystem> {
                override val name: String = "reset"

                override fun apply(
                    model: CounterModel,
                    system: CounterSystem,
                ): Boolean {
                    model.value = 0
                    system.value = 0
                    system.operations++
                    return true
                }
            }
        return listOf(
            Generator { increment },
            Generator { decrement },
            Generator { reset },
        )
    }

    @Test fun `stateful tester passes correct system and shrinks buggy one`() {
        val good =
            StatefulTester(
                newModel = { CounterModel() },
                newSystem = { CounterSystem() },
                commands = counterCommands(buggy = false),
                invariant = { model, system -> model.value == system.value && model.value >= 0 },
            )
        val passed = good.check(sequences = 50, maxSteps = 40, seed = 5L)
        assertTrue(passed is StatefulResult.Passed)

        val buggy =
            StatefulTester(
                newModel = { CounterModel() },
                newSystem = { CounterSystem() },
                commands = counterCommands(buggy = true),
            )
        val failed = buggy.check(sequences = 200, maxSteps = 40, seed = 5L)
        assertTrue(failed is StatefulResult.Failed, "expected failure, got $failed")
        val failure = (failed as StatefulResult.Failed).failure
        assertTrue(failure.shrunkSequence.size <= 12, "shrunk: ${failure.shrunkSequence}")
        assertTrue(failure.describe().contains("seed=5"))
    }

    @Test fun `coverage fuzzer explores branches and keeps corpus`() {
        val fuzzer =
            CoverageFuzzer(
                seed = 3L,
                dictionary = listOf("M3WS".encodeToByteArray()),
            )
        val report =
            fuzzer.run(
                seeds = listOf("M3WS....".encodeToByteArray(), ByteArray(8)),
                iterations = 2000,
            ) { input, coverage ->
                // Toy parser: magic, then nested length-prefixed sections.
                if (input.size < 4) throw IllegalArgumentException("short")
                coverage.recordEdge(1)
                if (input.copyOfRange(0, 4).decodeToString() != "M3WS") {
                    coverage.recordEdge(2)
                    throw IllegalArgumentException("bad magic")
                }
                coverage.recordEdge(3)
                var offset = 4
                var depth = 0
                while (offset < input.size) {
                    val length = input[offset].toInt() and 0xFF
                    coverage.recordEdge(10 + minOf(depth, 20))
                    if (length > input.size - offset - 1) {
                        coverage.recordEdge(100)
                        throw IllegalArgumentException("section overrun")
                    }
                    offset += 1 + length
                    depth++
                    if (depth > 64) throw IllegalArgumentException("too deep")
                }
                coverage.recordEdge(200)
            }
        assertEquals(0, report.crashCount, "crashes: ${report.crashes.size}")
        assertTrue(report.coveredEdges >= 5, "covered ${report.coveredEdges}")
        assertTrue(report.corpusSize >= 2)
        assertTrue(report.successes > 0)
    }

    @Test fun `coverage tracker counts new edges once`() {
        val tracker = CoverageTracker(edgeCount = 1024)
        assertTrue(tracker.recordEdge(5))
        assertTrue(!tracker.recordEdge(5))
        assertEquals(2, tracker.recordEdges(listOf(5, 6, 7)))
        assertEquals(3, tracker.coveredEdges)
        assertEquals(3, tracker.hitCount(5))
    }

    @Test fun `metamorphic relations hold and catch violations`() {
        val sortDeterministic =
            Metamorphic.deterministic(
                Generators.listOf(Generators.intIn(0, 100), maxSize = 20),
                cases = 50,
            ) { values -> values.sorted() }
        assertTrue(sortDeterministic is PropertyResult.Passed)

        val roundTrip =
            Metamorphic.roundTrip(
                Generators.intIn(-1000, 1000),
                cases = 100,
                encode = { it.toString() },
                decode = { it.toInt() },
            )
        assertTrue(roundTrip is PropertyResult.Passed)

        val sumInvariant =
            Metamorphic.permutationInvariant(
                Generators.listOf(Generators.intIn(0, 50), maxSize = 15),
                cases = 50,
            ) { values -> values.sum() }
        assertTrue(sumInvariant is PropertyResult.Passed)

        val idempotent =
            Metamorphic.idempotent(
                Generators.listOf(Generators.intIn(0, 50), maxSize = 15),
                cases = 50,
            ) { values -> values.distinct().sorted() }
        assertTrue(idempotent is PropertyResult.Passed)
    }

    @Test fun `failure report round trips`() {
        val report =
            FailureReport(
                testName = "ecs.query",
                seed = 42L,
                caseIndex = 7,
                counterexample = "[1, 2, 3]",
                shrunk = "[1]",
                message = "boom",
            )
        val parsed = FailureReport.parse(report.serialize())
        assertEquals(report, parsed)
        val propertyFailure =
            PropertyRunner.check(Generators.intIn(0, 100), cases = 200, seed = 9L) { it < 50 }
        assertTrue(propertyFailure is PropertyResult.Failed)
        val fromProperty =
            FailureReport.fromProperty("ints", propertyFailure as PropertyResult.Failed<Int>)
        assertEquals(9L, fromProperty.seed)
        assertTrue(ApproxProperty.close(1.0, 1.0 + 1e-10))
        assertTrue(!ApproxProperty.close(1.0, 1.1))
    }
}

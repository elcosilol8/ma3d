package dev.ma3d.testkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class PropertyTestingTest {
    @Test
    public fun passingProperty() {
        val result =
            PropertyRunner.check(Generators.intIn(-100, 100), cases = 500, seed = 1L) { value ->
                value * value >= 0
            }
        assertTrue(result is PropertyResult.Passed)
    }

    @Test
    public fun failingPropertyShrinks() {
        val result =
            PropertyRunner.check(Generators.intIn(0, 1000), cases = 500, seed = 2L) { value ->
                value < 10
            }
        assertTrue(result is PropertyResult.Failed)
        result as PropertyResult.Failed
        assertEquals(10, result.shrunk, "minimal counterexample")
    }

    @Test
    public fun listPropertyAndShrink() {
        PropertyRunner.assertHolds(
            Generators.listOf(Generators.intIn(-50, 50), maxSize = 20),
            cases = 300,
            seed = 3L,
        ) { list ->
            list.reversed().reversed() == list
        }
        val result =
            PropertyRunner.check(
                Generators.listOf(Generators.intIn(0, 100), maxSize = 10),
                cases = 300,
                seed = 4L,
            ) { list -> list.sum() < 50 }
        assertTrue(result is PropertyResult.Failed)
        result as PropertyResult.Failed
        assertTrue(result.shrunk.sum() >= 50)
        assertTrue(result.shrunk.size <= result.counterexample.size)
    }

    @Test
    public fun assertHoldsThrowsWithCounterexample() {
        assertFailsWith<AssertionError> {
            PropertyRunner.assertHolds(Generators.intIn(0, 100), cases = 100, seed = 5L) { it < 3 }
        }
    }

    @Test
    public fun fuzzHarnessFindsAndMinimizesCrash() {
        val harness = FuzzHarness(seed = 9L)
        val report =
            harness.run(
                seeds = listOf("hello world".encodeToByteArray(), "ma3d".encodeToByteArray()),
                iterations = 2000,
            ) { input ->
                val text = input.decodeToString()
                if (text.contains("ZZ")) throw IllegalStateException("boom")
                if (text.isEmpty()) throw IllegalArgumentException("empty")
            }
        // ZZ may or may not be found by mutation; either way no false crashes
        // from allowed exceptions, and totals add up.
        assertEquals(
            report.iterations,
            report.successes + report.allowedRejections + report.crashCount,
        )
        for (crash in report.crashes) {
            assertTrue(crash.decodeToString().contains("ZZ"))
            assertTrue(crash.size <= 6, "minimized crash: ${crash.decodeToString()}")
        }
    }

    @Test
    public fun fuzzHarnessCleanTarget() {
        val harness = FuzzHarness(seed = 10L)
        val report =
            harness.run(listOf(byteArrayOf(1, 2, 3)), iterations = 500) { input ->
                require(input.isNotEmpty()) { "empty" }
                input.sum()
            }
        assertEquals(0, report.crashCount)
    }

    @Test
    public fun goldenAssertHelpers() {
        val hash = GoldenAssert.hashHex("ma3d".encodeToByteArray())
        GoldenAssert.assertHashEquals(hash, "ma3d".encodeToByteArray())
        assertFailsWith<AssertionError> {
            GoldenAssert.assertHashEquals(hash, "other".encodeToByteArray())
        }
        assertEquals(null, GoldenAssert.firstDifference("a\nb", "a\nb"))
        assertTrue(GoldenAssert.firstDifference("a\nb", "a\nc")!!.contains("line 2"))
    }

    @Test
    public fun fakeTransportLatencyAndDrops() {
        val transport = FakeTransport<String>(latencyTicks = 2, dropEveryNth = 3)
        transport.send(0, "a")
        transport.send(0, "b")
        transport.send(0, "c") // dropped
        assertEquals(1L, transport.droppedCount)
        assertTrue(transport.poll(1).isEmpty())
        assertEquals(listOf("a", "b"), transport.poll(2))
    }
}

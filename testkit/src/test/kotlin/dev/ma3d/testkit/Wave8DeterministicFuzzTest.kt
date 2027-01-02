package dev.ma3d.testkit

import dev.ma3d.math.Fixed32
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class Wave8DeterministicFuzzTest {
    @Test fun `property passes and is reproducible by seed`() {
        val property = DetProperty("addition-commutes", DetGens.intIn(-1000, 1000))
        val result =
            property.check(seed = 7L, cases = 100) { value ->
                value + 5 == 5 + value
            }
        assertTrue(result is DetPropertyResult.Passed)
        property.assertHolds(seed = 7L, cases = 50) { it in -1000..1000 }
    }

    @Test fun `failing property shrinks toward zero`() {
        val property =
            DetProperty(
                "small",
                DetGens.intIn(0, 10000),
                shrink = { DetShrinkers.intTowardZero(it) },
            )
        val result = property.check(seed = 3L, cases = 200) { it < 10 }
        assertTrue(result is DetPropertyResult.Failed)
        assertEquals(10, (result as DetPropertyResult.Failed).shrunk)
        assertFailsWith<AssertionError> {
            property.assertHolds(seed = 3L, cases = 200) { it < 10 }
        }
    }

    @Test fun `generators stay in range including edges`() {
        val rng = dev.ma3d.math.DetRng(1L)
        repeat(500) {
            assertTrue(DetGens.fixedIn(Fixed32.ZERO, Fixed32.ONE).generate(rng).raw in 0..Fixed32.ONE_RAW)
            assertTrue(DetGens.listOf(DetGens.intIn(0, 9), 0, 5).generate(rng).size <= 5)
            DetGens.edgeInt().generate(rng)
            DetGens.edgeFixed().generate(rng)
            assertTrue(
                DetGens
                    .vec2()
                    .generate(rng)
                    .length()
                    .toDouble() < 200.0,
            )
        }
        assertTrue(DetShrinkers.listShorter(listOf(1, 2, 3)).isNotEmpty())
        assertTrue(DetShrinkers.fixedTowardZero(Fixed32.ONE).contains(Fixed32.ZERO))
    }

    @Test fun `golden hash and invariants`() {
        GoldenHash.assertMatches("sum", GoldenHash.hashOf(1L, 2L, 3L)) {
            GoldenHash.hashOf(1L, 2L, 3L)
        }
        assertFailsWith<AssertionError> {
            GoldenHash.assertMatches("bad", 1L) { 2L }
        }
        val checker =
            InvariantChecker()
                .register("positive") { true }
                .register("bounded") { 1 < 2 }
        assertEquals(null, checker.check(0L))
        assertEquals(2, checker.invariantCount)
        val failing = InvariantChecker().register("never") { false }
        assertTrue(failing.check(5L)!!.contains("tick 5"))
    }

    @Test fun `soak driver verifies replay contract`() {
        val fresh =
            SoakDriver(seed = 42L).run(ticks = 200L) { tick, rng ->
                dev.ma3d.math.DetHash64
                    .of(tick, rng.nextInt(100).toLong())
            }
        assertTrue(fresh.deterministic)
        assertEquals(200L, fresh.ticks)
        assertEquals(null, fresh.firstDivergentTick)
    }
}

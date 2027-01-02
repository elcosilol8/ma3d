package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Wave 9: AOT construct census, coverage and differential corpus. */
public class AotConformanceWave9Test {
    @Test
    public fun `census counts constructs builtins and external calls`() {
        val census =
            assertNotNull(
                AotConformance.censusSource(
                    """
                    var score = 0
                    fun bump(points: Int): Int {
                        score = score + points
                        return score
                    }
                    fun main() {
                        val xs = map([1, 2, 3]) { it * 2 }
                        print(bump(len(xs)))
                        drawSprite("hero")
                    }
                    """.trimIndent(),
                ),
            )
        assertEquals(2, census.functionCount)
        assertTrue(census.usesClosures)
        assertTrue("map" in census.builtinsUsed)
        assertTrue("len" in census.builtinsUsed)
        assertEquals(listOf("drawSprite"), census.externalCalls)
        assertTrue((census.expressions["Call"] ?: 0) >= 4)
        assertTrue(census.totalNodes > 10)
        assertTrue(census.render().contains("builtins:"))
    }

    @Test
    public fun `census sees suspend generators and types`() {
        val census =
            assertNotNull(
                AotConformance.censusSource(
                    """
                    data class Player(val hp: Int)
                    suspend fun waitABit() {
                        delayTicks(5)
                    }
                    fun countdown(): List {
                        yield 3
                        yield 2
                        yield 1
                    }
                    """.trimIndent(),
                ),
            )
        assertEquals(1, census.suspendFunctionCount)
        assertEquals(1, census.typeDeclarationCount)
        assertTrue(census.usesGenerators)
        assertTrue(census.usesCoroutines)
    }

    @Test
    public fun `coverage names undeclared host calls`() {
        val program =
            when (
                val parsed =
                    dev.ma3d.rotlang.vm.Rotlang
                        .parse("fun main() { drawSprite(\"hero\") }")
            ) {
                is dev.ma3d.rotlang.vm.ParseResult.Ok -> parsed.program
                is dev.ma3d.rotlang.vm.ParseResult.Failed -> error("parse failed")
            }
        val uncovered = AotConformance.coverage(program)
        assertFalse(uncovered.isCovered)
        assertEquals(listOf("drawSprite"), uncovered.undeclaredHostCalls)
        assertTrue(uncovered.render().contains("drawSprite"))
        val covered = AotConformance.coverage(program, setOf("drawSprite"))
        assertTrue(covered.isCovered)
        assertTrue(covered.render().contains("full"))
    }

    @Test
    public fun `corpus agrees on supported programs`() {
        val report =
            AotConformance.runCorpus(
                listOf(
                    AotConformance.CorpusCase(
                        "arithmetic",
                        """
                        fun main() {
                            print(1 + 2 * 3)
                            print([1, 2, 3][1])
                        }
                        """.trimIndent(),
                        call = "main",
                    ),
                    AotConformance.CorpusCase(
                        "closures",
                        """
                        fun main() {
                            val xs = map([1, 2, 3]) { it + 10 }
                            print(xs)
                        }
                        """.trimIndent(),
                        call = "main",
                    ),
                    AotConformance.CorpusCase(
                        "invalid",
                        "fun main() { val x: Int = \"nope\" }",
                    ),
                ),
            )
        assertTrue(report.isConformant, report.render())
        assertEquals(2, report.byAgreement(AotConformance.Agreement.BOTH_OK).size)
        assertEquals(1, report.byAgreement(AotConformance.Agreement.BOTH_FAILED).size)
        val arithmetic = report.cases.first { it.name == "arithmetic" }
        assertEquals(listOf("7", "2"), arithmetic.vmOutput)
        assertTrue(arithmetic.rustLines > 50)
        assertTrue(report.unexercisedBuiltins.isNotEmpty())
        assertFalse("map" in report.unexercisedBuiltins)
    }

    @Test
    public fun `corpus uses the host table on both sides`() {
        val host = HostRegistry()
        host.register(
            HostSignature(
                "drawSprite",
                listOf(HostParameter("name", "String")),
                "Unit",
            ),
        ) { RotValue.UnitValue }
        val report =
            AotConformance.runCorpus(
                listOf(
                    AotConformance.CorpusCase(
                        "host-call",
                        "fun main() { drawSprite(\"hero\") }",
                        call = "main",
                    ),
                ),
                host = host,
            )
        assertEquals(
            AotConformance.Agreement.BOTH_OK,
            report.cases.single().agreement,
            report.render(),
        )
    }

    @Test
    public fun `census of unparseable source is null`() {
        assertNull(AotConformance.censusSource("fun broken( {"))
    }
}

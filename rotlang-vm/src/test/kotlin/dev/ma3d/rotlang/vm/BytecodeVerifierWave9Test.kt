package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/** Wave 9: bytecode verification over real compiled modules and corruptions. */
public class BytecodeVerifierWave9Test {
    private fun compile(source: String): CompiledModule =
        when (val result = Rotlang.compile(source.trimIndent(), HostRegistry())) {
            is CompileResult.Ok -> result.module
            is CompileResult.Failed -> fail("compile failed: ${result.errors}")
        }

    private fun span(): SourceSpan = SourceSpan(1, 1, 0, 1)

    @Test
    public fun `real programs verify at every optimization level`() {
        val source =
            """
            var total = 0
            fun classify(x: Int): String {
                if (x < 0) { return "neg" }
                var label = "pos"
                var i = 0
                while (i < x) {
                    i += 1
                    total = total + i
                }
                try {
                    if (x == 13) { throw {kind: "Unlucky", message: "13"} }
                } catch (e) {
                    label = "caught"
                }
                val xs = map([1, 2, 3]) { it * x }
                return label + str(len(xs))
            }
            fun main(): String = classify(4)
            """
        for (level in 0..2) {
            val module =
                when (
                    val result =
                        Rotlang.compile(
                            source.trimIndent(),
                            HostRegistry(),
                            CompileOptions(optimizeLevel = level),
                        )
                ) {
                    is CompileResult.Ok -> result.module
                    is CompileResult.Failed -> fail("compile failed: ${result.errors}")
                }
            val report = RotlangBytecodeVerifier.verify(module)
            assertTrue(report.isValid, "level $level:\n${report.render()}")
            assertTrue(report.functions.all { it.maxStackDepth >= 0 })
        }
    }

    @Test
    public fun `suspend and generator programs verify`() {
        val module =
            compile(
                """
                suspend fun waitABit() {
                    delayTicks(3)
                }
                fun countdown() {
                    yield 3
                    yield 2
                    yield 1
                }
                fun main() {
                    launch { waitABit() }
                    print(countdown())
                }
                """,
            )
        val report = RotlangBytecodeVerifier.verify(module)
        assertTrue(report.isValid, report.render())
    }

    @Test
    public fun `bad jump target is a problem`() {
        val module = compile("fun main(): Int = 1")
        val broken =
            module.copy(
                functions =
                    module.functions.map { function ->
                        function.copy(
                            code =
                                listOf(
                                    Instr(Op.JUMP, 999, 0, span()),
                                    Instr(Op.CONSTANT, 0, 0, span()),
                                    Instr(Op.RETURN, 0, 0, span()),
                                ),
                        )
                    },
            )
        val report = RotlangBytecodeVerifier.verify(broken)
        assertFalse(report.isValid)
        assertTrue(report.problems.any { it.message.contains("jump target") }, report.render())
    }

    @Test
    public fun `stack underflow and imbalance are problems`() {
        val module = compile("fun main(): Int = 1")
        val underflow =
            module.copy(
                functions =
                    module.functions.map { function ->
                        function.copy(
                            code =
                                listOf(
                                    Instr(Op.ADD, 0, 0, span()),
                                    Instr(Op.RETURN, 0, 0, span()),
                                ),
                        )
                    },
            )
        val underflowReport = RotlangBytecodeVerifier.verify(underflow)
        assertFalse(underflowReport.isValid)
        assertTrue(
            underflowReport.problems.any { it.message.contains("underflow") },
            underflowReport.render(),
        )

        // One branch pushes an extra value before the merge point.
        val imbalanced =
            module.copy(
                functions =
                    module.functions.map { function ->
                        function.copy(
                            constants = listOf(RotValue.BoolValue(true), RotValue.IntValue(1)),
                            code =
                                listOf(
                                    Instr(Op.CONSTANT, 0, 0, span()),
                                    Instr(Op.JUMP_IF_FALSE, 5, 0, span()),
                                    Instr(Op.CONSTANT, 1, 0, span()),
                                    Instr(Op.CONSTANT, 1, 0, span()),
                                    Instr(Op.JUMP, 6, 0, span()),
                                    Instr(Op.CONSTANT, 1, 0, span()),
                                    Instr(Op.RETURN, 0, 0, span()),
                                ),
                        )
                    },
            )
        val imbalancedReport = RotlangBytecodeVerifier.verify(imbalanced)
        assertFalse(imbalancedReport.isValid, imbalancedReport.render())
        assertTrue(
            imbalancedReport.problems.any { it.message.contains("stack depth") },
            imbalancedReport.render(),
        )
    }

    @Test
    public fun `operand bounds are checked`() {
        val module = compile("fun main(): Int = 1")
        val broken =
            module.copy(
                functions =
                    module.functions.map { function ->
                        function.copy(
                            code =
                                listOf(
                                    Instr(Op.LOAD_LOCAL, 99, 0, span()),
                                    Instr(Op.RETURN, 0, 0, span()),
                                ),
                        )
                    },
            )
        val report = RotlangBytecodeVerifier.verify(broken)
        assertFalse(report.isValid)
        assertTrue(report.problems.any { it.message.contains("local slot") }, report.render())
    }

    @Test
    public fun `unreachable code warns but does not fail`() {
        val module = compile("fun main(): Int = 1")
        val withDead =
            module.copy(
                functions =
                    module.functions.map { function ->
                        function.copy(
                            constants = listOf(RotValue.IntValue(1)),
                            code =
                                listOf(
                                    Instr(Op.CONSTANT, 0, 0, span()),
                                    Instr(Op.RETURN, 0, 0, span()),
                                    Instr(Op.CONSTANT, 0, 0, span()),
                                    Instr(Op.POP, 0, 0, span()),
                                ),
                        )
                    },
            )
        val report = RotlangBytecodeVerifier.verify(withDead)
        assertTrue(report.isValid, report.render())
        assertEquals(2, report.warnings.size)
        assertTrue(report.render().contains("unreachable"))
    }

    @Test
    public fun `falling off the end is a problem`() {
        val module = compile("fun main(): Int = 1")
        val truncated =
            module.copy(
                functions =
                    module.functions.map { function ->
                        function.copy(
                            constants = listOf(RotValue.IntValue(1)),
                            code = listOf(Instr(Op.CONSTANT, 0, 0, span())),
                        )
                    },
            )
        val report = RotlangBytecodeVerifier.verify(truncated)
        assertFalse(report.isValid)
        assertTrue(report.problems.any { it.message.contains("falls off") }, report.render())
    }
}

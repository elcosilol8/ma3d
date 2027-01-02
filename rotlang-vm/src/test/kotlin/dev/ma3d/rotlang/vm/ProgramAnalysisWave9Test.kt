package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** Wave 9: program analysis, LSP refactorings and debug-run analysis. */
public class ProgramAnalysisWave9Test {
    private fun analyze(
        source: String,
        host: Set<String> = emptySet(),
    ): RotlangProgramAnalysis.Report =
        RotlangProgramAnalysis.analyzeSource(source.trimIndent(), host)
            ?: fail("source did not parse:\n$source")

    @Test
    public fun `pure functions are recognised through helpers`() {
        val report =
            analyze(
                """
                fun double(x: Int): Int = x * 2
                fun quadruple(x: Int): Int = double(double(x))
                fun noisy(x: Int): Int {
                    print(x)
                    return x
                }
                fun viaNoisy(x: Int): Int = noisy(x) + 1
                """,
            )
        assertEquals(setOf("double", "quadruple"), report.pureFunctions.toSet())
        assertTrue(RotlangProgramAnalysis.Effect.PRINTS in report.function("viaNoisy")!!.effects)
        assertEquals(setOf("double"), report.function("quadruple")!!.callees)
    }

    @Test
    public fun `global reads and writes propagate transitively`() {
        val report =
            analyze(
                """
                var score = 0
                val tuning = 10
                fun addScore(points: Int) {
                    score = score + points * tuning
                }
                fun onKill() {
                    addScore(100)
                }
                fun readScore(): Int = score
                """,
            )
        val addScore = report.function("addScore")!!
        assertTrue(RotlangProgramAnalysis.Effect.WRITES_GLOBAL in addScore.effects)
        assertTrue(RotlangProgramAnalysis.Effect.READS_GLOBAL in addScore.effects)
        assertTrue(RotlangProgramAnalysis.Effect.WRITES_GLOBAL in report.function("onKill")!!.effects)
        assertTrue(report.function("readScore")!!.isDeterministic)
        assertFalse(report.function("readScore")!!.isPure)
        assertEquals(listOf("score", "tuning"), report.globalNames)
        assertEquals(listOf("score"), report.mutableGlobalNames)
    }

    @Test
    public fun `host calls need declaration unknown calls are not pure`() {
        val source =
            """
            fun tick(dt: Float) {
                drawSprite("hero", 0.0, 0.0)
            }
            fun mystery(): Int = somethingUndefined(1)
            """
        val declared = analyze(source, host = setOf("drawSprite"))
        assertTrue(RotlangProgramAnalysis.Effect.CALLS_HOST in declared.function("tick")!!.effects)
        assertEquals(setOf("drawSprite"), declared.function("tick")!!.externalCalls)
        assertTrue(RotlangProgramAnalysis.Effect.CALLS_UNKNOWN in declared.function("mystery")!!.effects)
        val undeclared = analyze(source)
        assertTrue(RotlangProgramAnalysis.Effect.CALLS_UNKNOWN in undeclared.function("tick")!!.effects)
    }

    @Test
    public fun `suspend and throw effects are tracked`() {
        val report =
            analyze(
                """
                suspend fun waitABit() {
                    delayTicks(10)
                }
                fun boom(): Int {
                    throw {kind: "Boom", message: "x"}
                }
                """,
            )
        assertTrue(RotlangProgramAnalysis.Effect.SUSPENDS in report.function("waitABit")!!.effects)
        assertTrue(RotlangProgramAnalysis.Effect.THROWS in report.function("boom")!!.effects)
    }

    @Test
    public fun `recursion cycles include mutual and self recursion`() {
        val report =
            analyze(
                """
                fun isEven(n: Int): Bool = if (n == 0) { true } else { isOdd(n - 1) }
                fun isOdd(n: Int): Bool = if (n == 0) { false } else { isEven(n - 1) }
                fun fact(n: Int): Int = if (n <= 1) { 1 } else { n * fact(n - 1) }
                fun plain(x: Int): Int = x + 1
                """,
            )
        assertEquals(2, report.recursionCycles.size)
        assertTrue(report.recursionCycles.any { it == setOf("isEven", "isOdd") })
        assertTrue(report.recursionCycles.any { it == setOf("fact") })
        assertTrue(report.findingsByRule("recursion-without-base-case").isEmpty())
    }

    @Test
    public fun `recursion without a base case is flagged`() {
        val report =
            analyze(
                """
                fun forever(n: Int): Int {
                    return forever(n + 1)
                }
                """,
            )
        assertEquals(1, report.findingsByRule("recursion-without-base-case").size)
    }

    @Test
    public fun `unused private functions and imports are flagged`() {
        val report =
            analyze(
                """
                import { ok, err } from "std/result"
                fun helper(x: Int): Int = x + 1
                export fun used(x: Int): Int {
                    val wrapped = ok(x)
                    return x
                }
                """,
            )
        val unusedFunctions = report.findingsByRule("unused-function")
        assertEquals(1, unusedFunctions.size)
        assertTrue(unusedFunctions.single().message.contains("helper"))
        val unusedImports = report.findingsByRule("unused-import")
        assertEquals(1, unusedImports.size)
        assertTrue(unusedImports.single().message.contains("err"))
    }

    @Test
    public fun `literal failures the checker allows are errors`() {
        val report =
            analyze(
                """
                fun f(): Int {
                    val a = 10 / 0
                    val b = [1, 2, 3][5]
                    val c = "abc"[-1]
                    val d = 7 % 0
                    return a + b + c + d
                }
                """,
            )
        assertEquals(2, report.findingsByRule("division-by-zero").size)
        assertEquals(2, report.findingsByRule("literal-index-out-of-range").size)
        assertTrue(
            report.findings
                .filter { it.rule == "division-by-zero" || it.rule == "literal-index-out-of-range" }
                .all { it.severity == RotlangProgramAnalysis.Severity.ERROR },
        )
    }

    @Test
    public fun `style and safety findings`() {
        val report =
            analyze(
                """
                fun f(): Int {
                    var xs = []
                    var i = 0
                    while (i < 10) {
                        xs = xs + [i]
                        i += 1
                    }
                    try {
                        print(xs)
                    } catch (e) {
                    }
                    val m = {hp: 1, hp: 2}
                    val r = 5..1
                    throw "boom"
                }
                fun spin() {
                    while (true) {
                        print("x")
                    }
                }
                """,
            )
        assertEquals(1, report.findingsByRule("quadratic-append").size)
        assertEquals(1, report.findingsByRule("empty-catch").size)
        assertEquals(1, report.findingsByRule("duplicate-map-key").size)
        assertEquals(1, report.findingsByRule("empty-range").size)
        assertEquals(1, report.findingsByRule("throw-non-map").size)
        assertEquals(1, report.findingsByRule("endless-loop").size)
    }

    @Test
    public fun `metrics and thresholds`() {
        val source =
            """
            fun classify(x: Int): String {
                if (x < 0) { return "neg" }
                if (x == 0) { return "zero" }
                if (x < 10 && x > 5) { return "mid" }
                return "big"
            }
            """
        val report = analyze(source)
        val classify = report.function("classify")!!
        assertTrue(classify.complexity >= 5, "complexity was ${classify.complexity}")
        assertTrue(classify.statementCount >= 4)
        assertTrue(report.findingsByRule("high-complexity").isEmpty())
        val strict =
            RotlangProgramAnalysis.analyzeSource(
                source.trimIndent(),
                config = RotlangProgramAnalysis.Config(maxComplexity = 3),
            )!!
        assertEquals(1, strict.findingsByRule("high-complexity").size)
        val disabled =
            RotlangProgramAnalysis.analyzeSource(
                source.trimIndent(),
                config =
                    RotlangProgramAnalysis.Config(
                        maxComplexity = 3,
                        disabledRules = setOf("high-complexity"),
                    ),
            )!!
        assertTrue(disabled.findingsByRule("high-complexity").isEmpty())
        assertTrue(report.render().contains("classify"))
    }

    // -- Refactorings -------------------------------------------------------

    private fun applied(
        source: String,
        result: RotlangRefactor.Result,
    ): String =
        when (result) {
            is RotlangRefactor.Result.Refused -> fail("refused: ${result.reason}")
            is RotlangRefactor.Result.Edits ->
                RotlangRefactor.applyEdits(source, result.edits)
                    ?: fail("edits did not apply cleanly: ${result.edits}")
        }

    @Test
    public fun `organize imports sorts dedupes and drops unused`() {
        val source =
            """
            import { err, ok, ok } from "std/result"
            import { some } from "std/option"
            fun f(): Map = ok(1)
            """.trimIndent() + "\n"
        val result = applied(source, RotlangRefactor.organizeImports(source))
        assertTrue(result.contains("import { ok } from \"std/result\""), result)
        assertFalse(result.contains("std/option"), result)
        assertTrue(RotlangRefactor.organizeImports(result) is RotlangRefactor.Result.Refused)
    }

    @Test
    public fun `extract variable introduces a val`() {
        val source =
            """
            fun area(w: Float, h: Float): Float {
                return w * h + w * h * 0.1
            }
            """.trimIndent() + "\n"
        val start = source.indexOf("w * h +")
        val result =
            applied(
                source,
                RotlangRefactor.extractVariable(source, start, start + "w * h".length, "base"),
            )
        assertTrue(result.contains("val base = w * h"), result)
        assertTrue(result.contains("return base + w * h * 0.1"), result)
        assertTrue(
            RotlangRefactor.extractVariable(source, start, start + 5, "w") is RotlangRefactor.Result.Refused,
        )
        assertTrue(
            RotlangRefactor.extractVariable(source, start, start + 5, "when") is RotlangRefactor.Result.Refused,
        )
    }

    @Test
    public fun `inline variable replaces uses and deletes declaration`() {
        val source =
            """
            fun f(x: Int): Int {
                val doubled = x * 2
                return doubled + doubled
            }
            """.trimIndent() + "\n"
        val result = applied(source, RotlangRefactor.inlineVariable(source, "doubled"))
        assertFalse(result.contains("val doubled"), result)
        assertTrue(result.contains("return (x * 2) + (x * 2)"), result)
    }

    @Test
    public fun `inline refuses side effects globals and reassignment`() {
        val sideEffects =
            """
            fun f(): Int {
                val rolled = rollDie()
                return rolled + rolled
            }
            """.trimIndent() + "\n"
        assertTrue(RotlangRefactor.inlineVariable(sideEffects, "rolled") is RotlangRefactor.Result.Refused)
        val global =
            """
            val tuning = 10
            fun f(): Int = tuning * 2
            """.trimIndent() + "\n"
        assertTrue(RotlangRefactor.inlineVariable(global, "tuning") is RotlangRefactor.Result.Refused)
        val reassigned =
            """
            fun f(): Int {
                var count = 0
                count = count + 1
                return count
            }
            """.trimIndent() + "\n"
        assertTrue(RotlangRefactor.inlineVariable(reassigned, "count") is RotlangRefactor.Result.Refused)
    }

    @Test
    public fun `flip if else negates and swaps`() {
        val source =
            """
            fun label(hp: Int): String {
                if (hp > 0) {
                    return "alive"
                } else {
                    return "dead"
                }
            }
            """.trimIndent() + "\n"
        val result = applied(source, RotlangRefactor.flipIfElse(source, source.indexOf("hp > 0")))
        assertTrue(result.contains("if (!(hp > 0))"), result)
        assertTrue(result.indexOf("dead") < result.indexOf("alive"), result)
        val equality =
            """
            fun f(x: Int): Int {
                if (x == 0) {
                    return 1
                } else {
                    return 2
                }
            }
            """.trimIndent() + "\n"
        val flipped = applied(equality, RotlangRefactor.flipIfElse(equality, equality.indexOf("x == 0")))
        assertTrue(flipped.contains("x != 0"), flipped)
        val noElse =
            """
            fun f(x: Int): Int {
                if (x > 0) {
                    return 1
                }
                return 0
            }
            """.trimIndent() + "\n"
        assertTrue(RotlangRefactor.flipIfElse(noElse, noElse.indexOf("x > 0")) is RotlangRefactor.Result.Refused)
    }

    @Test
    public fun `compound assignments convert self assignments`() {
        val source =
            """
            fun f(): Int {
                var total = 0
                total = total + 5
                total = total * 2
                total = total + total
                return total
            }
            """.trimIndent() + "\n"
        val result = applied(source, RotlangRefactor.compoundAssignments(source))
        assertTrue(result.contains("total += 5"), result)
        assertTrue(result.contains("total *= 2"), result)
        assertTrue(result.contains("total += total"), result)
    }

    @Test
    public fun `rename validation catches keywords builtins and clashes`() {
        val source = "fun heal(amount: Int): Int = amount\nfun damage(amount: Int): Int = amount\n"
        assertTrue(RotlangRefactor.validateRename(source, "heal", "mend").isEmpty())
        assertTrue(RotlangRefactor.validateRename(source, "heal", "when").isNotEmpty())
        assertTrue(RotlangRefactor.validateRename(source, "heal", "print").isNotEmpty())
        assertTrue(RotlangRefactor.validateRename(source, "heal", "damage").isNotEmpty())
        assertTrue(RotlangRefactor.validateRename(source, "heal", "9lives").isNotEmpty())
        assertTrue(
            RotlangRefactor.validateRename(source, "heal", "drawSprite", setOf("drawSprite")).isNotEmpty(),
        )
    }

    // -- Debug analysis -----------------------------------------------------

    private fun runDebug(
        source: String,
        function: String,
    ): RotlangDebugSession.RunResult {
        val session = RotlangDebugSession(HostRegistry())
        return session.run(source.trimIndent(), function)
    }

    @Test
    public fun `debug diff timeline and summary`() {
        val run =
            runDebug(
                """
                var total = 0
                fun addUp(): Int {
                    var i = 0
                    while (i < 3) {
                        i += 1
                        total = total + i
                    }
                    return total
                }
                """,
                "addUp",
            )
        assertTrue(run.steps.isNotEmpty(), "expected recorded steps, errors: ${run.compileErrors}")
        val first = run.steps.first()
        val last = run.steps.last()
        val diff = RotlangDebugAnalysis.diff(first, last)
        assertTrue(diff.changes.any { it.name == "total" && it.isGlobal }, diff.render())
        val timeline = RotlangDebugAnalysis.watchTimeline(run, "total")
        assertTrue(timeline.size >= 2, "timeline: $timeline")
        assertEquals(RotValue.IntValue(6), timeline.last().value)
        val summary = RotlangDebugAnalysis.summarize(run)
        assertTrue(summary.finishedOk, summary.render())
        assertTrue("total" in summary.globalsTouched)
        assertTrue(RotlangDebugAnalysis.hotLines(run).isNotEmpty())
        assertTrue(RotlangDebugAnalysis.hotFunctions(run).any { it.first == "addUp" })
    }

    @Test
    public fun `identical runs do not diverge different runs point at the change`() {
        val sourceA =
            """
            var hp = 100
            fun fight(): Int {
                hp = hp - 30
                hp = hp - 10
                return hp
            }
            """
        val sourceB =
            """
            var hp = 100
            fun fight(): Int {
                hp = hp - 30
                hp = hp - 25
                return hp
            }
            """
        val runA = runDebug(sourceA, "fight")
        val runA2 = runDebug(sourceA, "fight")
        val runB = runDebug(sourceB, "fight")
        assertNull(RotlangDebugAnalysis.firstDivergence(runA, runA2))
        val divergence = assertNotNull(RotlangDebugAnalysis.firstDivergence(runA, runB))
        assertTrue(divergence.render().contains("hp"), divergence.render())
    }

    @Test
    public fun `call stack reconstruction follows depth`() {
        val run =
            runDebug(
                """
                fun inner(x: Int): Int {
                    return x + 1
                }
                fun outer(): Int {
                    return inner(21) * 2
                }
                """,
                "outer",
            )
        val deepest = run.steps.filter { it.functionName == "inner" }.maxByOrNull { it.callDepth }
        assertNotNull(deepest)
        val stack = RotlangDebugAnalysis.callStack(run, deepest)
        assertEquals("inner", stack.last())
        assertTrue(stack.size >= 2, "stack: $stack")
    }
}

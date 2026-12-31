package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class ControlFlowAnalysisTest {
    private fun compileOk(source: String): CompiledModule =
        when (val result = Rotlang.compile(source, HostRegistry(), CompileOptions(optimizeLevel = 0))) {
            is CompileResult.Ok -> result.module
            is CompileResult.Failed -> error("compile failed: ${result.errors}")
        }

    private fun parseOk(source: String): Program =
        when (val result = Rotlang.parse(source)) {
            is ParseResult.Ok -> result.program
            is ParseResult.Failed -> error("parse failed: ${result.error}")
        }

    @Test
    public fun cfgBlocksDominatorsAndLoops() {
        val module =
            compileOk(
                """
                fn sumTo(n: Int) -> Int {
                    var total = 0
                    var i = 1
                    while (i <= n) {
                        total = total + i
                        i = i + 1
                    }
                    if (total > 100) {
                        return 100
                    }
                    return total
                }
                """.trimIndent(),
            )
        val function = module.function("sumTo")!!
        val graph = ControlFlowGraph.of(function)
        assertTrue(graph.blocks.size >= 4, "blocks=${graph.blocks}")
        assertEquals(0, graph.blocks.first().start)
        assertEquals(function.code.size, graph.blocks.last().end)
        // Blocks tile the instruction range without gaps.
        for (index in 0 until graph.blocks.size - 1) {
            assertEquals(graph.blocks[index].end, graph.blocks[index + 1].start)
        }
        // The compiler appends a trailing Unit return; it is unreachable
        // after the explicit returns and the CFG must say so.
        assertEquals(listOf(graph.blocks.last().id), graph.unreachableBlocks())
        val dominators = graph.dominators()
        assertEquals(setOf(0), dominators[0])
        for (block in graph.blocks.dropLast(1)) {
            assertTrue(0 in dominators[block.id], "entry dominates block ${block.id}")
            assertTrue(block.id in dominators[block.id])
        }
        assertEquals(-1, graph.immediateDominators()[0])
        val loops = graph.naturalLoops()
        assertEquals(1, loops.size)
        assertTrue(loops.single().blocks.size >= 2)
    }

    @Test
    public fun livenessAndUseDef() {
        val module =
            compileOk(
                """
                fn f(a: Int) -> Int {
                    let b = a + 1
                    let c = b * 2
                    return c
                }
                """.trimIndent(),
            )
        val function = module.function("f")!!
        val graph = ControlFlowGraph.of(function)
        val live = graph.liveLocalsAtBlockEntry()
        assertTrue(live.isNotEmpty())
        val useDef = graph.localUseDef()
        assertTrue(useDef.isNotEmpty())
        for ((slot, pair) in useDef) {
            val (uses, defs) = pair
            assertTrue(uses.all { function.code[it].op == Op.LOAD_LOCAL }, "slot $slot")
            assertTrue(defs.all { function.code[it].op == Op.STORE_LOCAL }, "slot $slot")
        }
    }

    @Test
    public fun ssaRenamingWithPhiAtMerge() {
        val module =
            compileOk(
                """
                fn pick(flag: Bool) -> Int {
                    var x = 1
                    if (flag) {
                        x = 2
                    }
                    return x
                }
                """.trimIndent(),
            )
        val ssa = SsaBuilder.build(module.function("pick")!!)
        assertTrue(ssa.phis.isNotEmpty(), "expected a phi at the merge:\n${ssa.render()}")
        val phi = ssa.phis.first()
        assertEquals(
            2,
            phi.inputs.values
                .distinct()
                .size,
        )
        val loads = ssa.instructions.filter { it.op == Op.LOAD_LOCAL }
        assertTrue(loads.any { it.uses.single() == phi.result }, ssa.render())
        assertTrue(ssa.render().contains("phi("))
        assertTrue(ssa.definitionsOf(phi.result.slot).contains(phi.result))
    }

    @Test
    public fun ssaLoopCarriedVersion() {
        val module =
            compileOk(
                """
                fn count(n: Int) -> Int {
                    var i = 0
                    while (i < n) {
                        i = i + 1
                    }
                    return i
                }
                """.trimIndent(),
            )
        val ssa = SsaBuilder.build(module.function("count")!!)
        assertTrue(ssa.phis.isNotEmpty(), ssa.render())
        // The loop phi feeds itself through the increment store.
        val selfFeeding =
            ssa.phis.any { phi ->
                phi.inputs.values.any { input ->
                    ssa.instructions.any { it.definition == input }
                }
            }
        assertTrue(selfFeeding, ssa.render())
    }

    private fun branchesOf(source: String): List<Expr.MatchBranch> {
        val program = parseOk(source)
        var found: List<Expr.MatchBranch>? = null
        AstWalk.forEachExpr(program) { expr ->
            if (expr is Expr.Match) found = expr.branches
        }
        return found ?: error("no match in source")
    }

    @Test
    public fun matchExhaustivenessBoolAndCatchAll() {
        val both =
            branchesOf(
                "fn f(b: Bool) -> Int { return match b { true -> 1, false -> 0 } }",
            )
        assertTrue(MatchAnalysis.analyze(both, TypeExpr.BOOL).exhaustive)
        val onlyTrue =
            branchesOf(
                "fn f(b: Bool) -> Int { return match b { true -> 1 } }",
            )
        val report = MatchAnalysis.analyze(onlyTrue, TypeExpr.BOOL)
        assertTrue(!report.exhaustive)
        assertEquals(listOf("false"), report.missing)
        val catchAll =
            branchesOf(
                "fn f(b: Bool) -> Int { return match b { true -> 1, _ -> 0 } }",
            )
        assertTrue(MatchAnalysis.analyze(catchAll).exhaustive)
    }

    @Test
    public fun matchRedundantAndGuardedBranches() {
        val branches =
            branchesOf(
                """
                fn f(n: Int) -> Int {
                    return match n {
                        _ -> 0,
                        1 -> 1
                    }
                }
                """.trimIndent(),
            )
        val report = MatchAnalysis.analyze(branches, TypeExpr.INT)
        assertTrue(report.exhaustive)
        assertEquals(listOf(1), report.redundantBranches)

        val guarded =
            branchesOf(
                """
                fn f(n: Int) -> Int {
                    return match n {
                        x if x > 0 -> 1
                    }
                }
                """.trimIndent(),
            )
        assertTrue(!MatchAnalysis.analyze(guarded, TypeExpr.INT).exhaustive)
    }

    @Test
    public fun matchIntIntervalsReportGaps() {
        val branches =
            branchesOf(
                """
                fn f(n: Int) -> Int {
                    return match n {
                        0 -> 0,
                        1 | 2 -> 1,
                        4..10 -> 2
                    }
                }
                """.trimIndent(),
            )
        val report = MatchAnalysis.analyze(branches, TypeExpr.INT)
        assertTrue(!report.exhaustive)
        assertTrue("3" in report.missing, "missing=${report.missing}")
        assertTrue(report.missing.any { it.contains(">= 11") }, "missing=${report.missing}")
        assertTrue(report.missing.any { it.contains("<= -1") }, "missing=${report.missing}")
    }

    @Test
    public fun matchUnionAndNullableCoverage() {
        val unionBranches =
            branchesOf(
                """
                fn f(v: Int | String) -> Int {
                    return match v {
                        n is Int -> n,
                        s is String -> 0
                    }
                }
                """.trimIndent(),
            )
        val unionType = TypeExpr.unionOf(listOf(TypeExpr.INT, TypeExpr.STRING))
        assertTrue(MatchAnalysis.analyze(unionBranches, unionType).exhaustive)
        val partial =
            branchesOf(
                "fn f(v: Int | String) -> Int { return match v { n is Int -> n } }",
            )
        val report = MatchAnalysis.analyze(partial, unionType)
        assertTrue(!report.exhaustive)
        assertEquals(listOf("String"), report.missing)

        val nullable =
            branchesOf(
                """
                fn f(v: Int?) -> Int {
                    return match v {
                        null -> 0,
                        n is Int -> n
                    }
                }
                """.trimIndent(),
            )
        assertTrue(MatchAnalysis.analyze(nullable, TypeExpr.nullable(TypeExpr.INT)).exhaustive)
    }

    @Test
    public fun intervalGapsMath() {
        assertEquals(
            listOf(Long.MIN_VALUE..Long.MAX_VALUE),
            MatchAnalysis.intervalGaps(emptyList()),
        )
        assertTrue(MatchAnalysis.intervalGaps(listOf(Long.MIN_VALUE..0L, 1L..Long.MAX_VALUE)).isEmpty())
        assertEquals(
            listOf(3L..3L, 6L..Long.MAX_VALUE),
            MatchAnalysis.intervalGaps(listOf(Long.MIN_VALUE..2L, 4L..5L)),
        )
    }
}

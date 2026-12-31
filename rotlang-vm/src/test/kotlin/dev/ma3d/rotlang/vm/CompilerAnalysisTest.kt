package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class CompilerAnalysisTest {
    private fun parseOk(source: String): Program =
        when (val result = Rotlang.parse(source)) {
            is ParseResult.Ok -> result.program
            is ParseResult.Failed -> error("parse failed: ${result.error}")
        }

    private fun runMain(source: String): RotValue {
        val module = ScriptModule(HostRegistry())
        val load = module.load(source)
        assertTrue(load is LoadResult.Ok, "load failed: $load")
        val result = module.call("main")
        assertTrue(result is VmResult.Ok, "main failed: $result")
        return (result as VmResult.Ok).value
    }

    @Test
    public fun escapeAnalysisClassifiesAllocations() {
        val program =
            parseOk(
                """
                fn local() -> Int {
                    let xs = [1, 2, 3]
                    return xs[0] + xs[1]
                }
                fn escaping() -> List {
                    let ys = [4, 5]
                    return ys
                }
                fn stored() -> Int {
                    let box = {items: []}
                    box.items = [9]
                    return 0
                }
                """.trimIndent(),
            )
        val sites = EscapeAnalysis.analyze(program)
        val local = sites.first { it.functionName == "local" }
        assertTrue(!local.escapes, "local list should not escape: $local")
        val escaping = sites.first { it.functionName == "escaping" }
        assertTrue(escaping.escapes)
        assertTrue(escaping.reasons.isNotEmpty())
        val storedSites = sites.filter { it.functionName == "stored" }
        assertTrue(storedSites.any { it.escapes }, "stored allocations: $storedSites")
    }

    @Test
    public fun escapeThroughCallAndAlias() {
        val program =
            parseOk(
                """
                fn sink(values: List) -> Int { return values[0] }
                fn caller() -> Int {
                    let xs = [7]
                    let alias = xs
                    return sink(alias)
                }
                """.trimIndent(),
            )
        val sites = EscapeAnalysis.analyze(program).filter { it.functionName == "caller" }
        assertEquals(1, sites.size)
        assertTrue(sites.single().escapes, "alias passed to a call escapes: $sites")
    }

    @Test
    public fun inlinerRewritesSmallFunctions() {
        val source =
            """
            fn double(x: Int) -> Int { return x * 2 }
            fn main() -> Int { return double(21) + double(1) }
            """.trimIndent()
        val (inlined, stats) = Inliner.inline(parseOk(source))
        assertEquals(2, stats.callsInlined)
        val formatted = AstFormatter.format(inlined)
        assertTrue(!formatted.contains("double(21)"), formatted)
        // Behaviour is preserved when the inlined program runs.
        assertEquals(RotValue.IntValue(44), runMain(formatted))
        assertEquals(RotValue.IntValue(44), runMain(source))
    }

    @Test
    public fun inlinerRefusesRecursionAndImpureDuplication() {
        val recursive =
            parseOk(
                """
                fn fib(n: Int) -> Int { return fib(n - 1) }
                fn main() -> Int { return fib(3) }
                """.trimIndent(),
            )
        assertEquals(0, Inliner.inline(recursive).second.callsInlined)

        val impure =
            parseOk(
                """
                               fn next() -> Int { print("tick")
                return 1 }
                               fn twice(x: Int) -> Int { return x + x }
                               fn main() -> Int { return twice(next()) }
                """.trimIndent(),
            )
        // x is used twice and the argument is a call: inlining would
        // evaluate next() twice, so the call must stay.
        val (result, stats) = Inliner.inline(impure)
        assertEquals(0, stats.callsInlined)
        assertTrue(AstFormatter.format(result).contains("twice(next())"))
    }

    @Test
    public fun unifierBindsAndOccursChecks() {
        val unifier = TypeUnifier()
        val variable = TypeExpr.Variable("T")
        assertTrue(unifier.unify(TypeExpr.listOf(variable), TypeExpr.listOf(TypeExpr.INT)))
        assertEquals(TypeExpr.INT, unifier.resolve(variable))
        assertTrue(!unifier.unify(variable, TypeExpr.STRING))

        val occurs = TypeUnifier()
        assertTrue(!occurs.unify(TypeExpr.Variable("A"), TypeExpr.listOf(TypeExpr.Variable("A"))))

        val widening = TypeUnifier()
        assertTrue(widening.unify(TypeExpr.INT, TypeExpr.FLOAT))
        assertTrue(!widening.unify(TypeExpr.STRING, TypeExpr.INT))

        val functions = TypeUnifier()
        val generic =
            TypeExpr.FunctionType(
                listOf(TypeExpr.Variable("T")),
                TypeExpr.Variable("T"),
            )
        val concrete = TypeExpr.FunctionType(listOf(TypeExpr.STRING), TypeExpr.STRING)
        assertTrue(functions.unify(generic, concrete))
        assertEquals(TypeExpr.STRING, functions.resolve(TypeExpr.Variable("T")))
    }

    @Test
    public fun instantiateRenamesVariables() {
        val unifier = TypeUnifier()
        val scheme = TypeExpr.FunctionType(listOf(TypeExpr.Variable("T")), TypeExpr.Variable("T"))
        val first = unifier.instantiate(scheme)
        val second = unifier.instantiate(scheme)
        assertTrue(first != second, "each instantiation gets fresh variables")
        assertTrue(unifier.unify(first, TypeExpr.FunctionType(listOf(TypeExpr.INT), TypeExpr.INT)))
        assertTrue(unifier.unify(second, TypeExpr.FunctionType(listOf(TypeExpr.STRING), TypeExpr.STRING)))
    }

    @Test
    public fun inferencerTypesExpressions() {
        val environment =
            mapOf(
                "name" to TypeExpr.STRING,
                "count" to TypeExpr.INT,
                "identity" to
                    TypeExpr.FunctionType(
                        listOf(TypeExpr.Variable("T")),
                        TypeExpr.Variable("T"),
                    ),
            )

        fun infer(source: String): TypeExpr {
            val program = parseOk("fn probe() { let value = $source }")
            val declare =
                program.functions
                    .single()
                    .body
                    .single() as Stmt.Declare
            return TypeInferencer(environment).infer(declare.initializer)
        }
        assertEquals(TypeExpr.INT, infer("count + 1"))
        assertEquals(TypeExpr.FLOAT, infer("count + 1.5"))
        assertEquals(TypeExpr.STRING, infer("name + \"!\""))
        assertEquals(TypeExpr.BOOL, infer("count > 0"))
        assertEquals(TypeExpr.listOf(TypeExpr.INT), infer("[1, 2, 3]"))
        assertEquals(TypeExpr.INT, infer("[10, 20][0]"))
        assertEquals(TypeExpr.STRING, infer("identity(name)"))
        assertEquals(TypeExpr.INT, infer("identity(count)"))
        assertEquals(TypeExpr.ANY, infer("unknownCall()"))
    }

    @Test
    public fun inferencerTernaryAndElvis() {
        fun infer(source: String): TypeExpr {
            val program = parseOk("fn probe() { let value = $source }")
            val declare =
                program.functions
                    .single()
                    .body
                    .single() as Stmt.Declare
            return TypeInferencer(mapOf("maybe" to TypeExpr.nullable(TypeExpr.INT)))
                .infer(declare.initializer)
        }
        assertEquals(TypeExpr.INT, infer("true ? 1 : 2"))
        assertEquals(TypeExpr.INT, infer("maybe ?: 0"))
    }
}

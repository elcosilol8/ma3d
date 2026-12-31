package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class RuntimeToolingTest {
    private val source =
        """
        fn fib(n: Int) -> Int {
            if (n < 2) { return n }
            return fib(n - 1) + fib(n - 2)
        }
        fn main() -> Int {
            return fib(10)
        }
        """.trimIndent()

    @Test
    public fun profilerCountsCallsAndInstructions() {
        val report = RotlangProfiler.profile(source, function = "main")
        assertTrue(report.result is VmResult.Ok, "result=${report.result}")
        assertEquals(RotValue.IntValue(55), (report.result as VmResult.Ok).value)
        val fib = report.functions.first { it.name == "fib" }
        assertEquals(177, fib.calls)
        assertTrue(fib.selfInstructions > 0)
        assertTrue(fib.totalInstructions >= fib.selfInstructions)
        assertTrue(report.totalInstructions > fib.selfInstructions)
        assertTrue(report.opCounts.isNotEmpty())
        assertTrue(report.foldedStacks.keys.any { it.contains("fib") })
        assertTrue(report.render().contains("fib"))
        assertTrue(report.lines.isNotEmpty())
    }

    @Test
    public fun profilerReportsCompileErrors() {
        val report = RotlangProfiler.profile("fn main( {", function = "main")
        assertTrue(report.compileErrors.isNotEmpty())
        assertEquals(0L, report.totalInstructions)
    }

    @Test
    public fun coverageFindsUncoveredLines() {
        val covered =
            """
            fn classify(n: Int) -> String {
                if (n > 0) {
                    return "positive"
                }
                return "other"
            }
            fn main() -> String {
                return classify(5)
            }
            """.trimIndent()
        val report = RotlangCoverage.measure(covered, function = "main")
        val classify = report.functions.first { it.name == "classify" }
        assertTrue(classify.linePercent < 100.0, "coverage=${report.render()}")
        assertTrue(classify.uncoveredLines.isNotEmpty())
        assertEquals(1, classify.branchesTotal)
        assertEquals(0, classify.branchesTakenBothWays)

        val bothWays =
            """
            fn classify(n: Int) -> String {
                if (n > 0) {
                    return "positive"
                }
                return "other"
            }
            fn main() -> String {
                print(classify(5))
                return classify(-1)
            }
            """.trimIndent()
        val full = RotlangCoverage.measure(bothWays, function = "main")
        val fullClassify = full.functions.first { it.name == "classify" }
        assertEquals(100.0, fullClassify.linePercent)
        assertEquals(1, fullClassify.branchesTakenBothWays)
        assertTrue(full.render().contains("line coverage"))
    }

    @Test
    public fun typeFeedbackStatesAndSpecialization() {
        val feedback = TypeFeedback(hotThreshold = 10, polymorphicLimit = 2)
        assertEquals(InlineCacheState.UNINITIALIZED, feedback.stateOf("site"))
        repeat(20) { feedback.record("site", RotValue.IntValue(it.toLong())) }
        assertEquals(InlineCacheState.MONOMORPHIC, feedback.stateOf("site"))
        val plan = feedback.plan("site")
        assertEquals("Int", plan.guardType)
        assertEquals("guarded-Int", plan.fastPath)
        feedback.record("site", RotValue.StringValue("surprise"))
        assertEquals(1, feedback.totalDeoptimizations())
        assertEquals(InlineCacheState.POLYMORPHIC, feedback.stateOf("site"))

        val mega = TypeFeedback(hotThreshold = 2, polymorphicLimit = 2)
        for (type in listOf("Int", "String", "Bool", "List")) {
            repeat(3) { mega.recordType("s", type) }
        }
        assertEquals(InlineCacheState.MEGAMORPHIC, mega.stateOf("s"))
        assertEquals("generic-megamorphic", mega.plan("s").fastPath)

        val cold = TypeFeedback(hotThreshold = 100)
        cold.recordType("c", "Int")
        assertEquals("generic", cold.plan("c").fastPath)
    }

    @Test
    public fun generationalGcPromotesAndCollects() {
        val heap = RotHeapSim(promotionAge = 2)
        val root =
            heap.allocateValue(
                RotValues.map(
                    "items" to RotValues.list(RotValues.int(1), RotValues.int(2)),
                    "name" to RotValues.string("ada"),
                ),
            )
        heap.addRoot(root)
        val garbage = heap.allocate(64)
        val before = heap.stats()
        assertTrue(before.liveObjects >= 5)
        heap.minorGc()
        assertEquals(null, heap.objectOrNull(garbage))
        assertTrue(heap.objectOrNull(root) != null)
        val afterSecond = heap.minorGc()
        assertTrue(afterSecond.objectsPromoted > 0, "stats=$afterSecond")
        assertTrue(heap.objectOrNull(root)!!.generation > 0)
        assertEquals(2, afterSecond.minorCollections)
    }

    @Test
    public fun writeBarrierKeepsYoungAliveFromOld() {
        val heap = RotHeapSim(promotionAge = 1)
        val old = heap.allocate(32)
        heap.addRoot(old)
        heap.minorGc()
        assertEquals(1, heap.objectOrNull(old)!!.generation)
        val young = heap.allocate(32)
        heap.storeReference(old, young)
        assertEquals(1, heap.rememberedSetSize())
        heap.minorGc()
        assertTrue(heap.objectOrNull(young) != null, "remembered set must keep young object alive")
    }

    @Test
    public fun majorGcCollectsCyclesAndUnreachable() {
        val heap = RotHeapSim()
        val a = heap.allocate(32)
        val b = heap.allocate(32)
        heap.storeReference(a, b)
        heap.storeReference(b, a)
        val rooted = heap.allocate(32)
        heap.addRoot(rooted)
        val stats = heap.majorGc()
        assertEquals(1, stats.liveObjects)
        assertEquals(2, stats.objectsCollected)
        assertEquals(1, stats.majorCollections)
        heap.removeRoot(rooted)
        assertEquals(0, heap.majorGc().liveObjects)
    }
}

public class DebugNavigationTest {
    private val source =
        """
        fn inner(x: Int) -> Int {
            let doubled = x * 2
            return doubled
        }
        fn main() -> Int {
            var total = 0
            for (i in 1..3) {
                total = total + inner(i)
            }
            return total
        }
        """.trimIndent()

    @Test
    public fun stepOverOutAndConditionalBreakpoints() {
        val session = RotlangDebugSession()
        session.setBreakpoint(8)
        val run = session.run(source, "main")
        assertTrue(run.result is VmResult.Ok, "result=${run.result}")
        assertEquals(RotValue.IntValue(12), (run.result as VmResult.Ok).value)
        assertTrue(run.steps.isNotEmpty())
        val first = run.steps.first()
        val into = RotlangDebugNavigation.stepInto(run, first)
        assertTrue(into != null && into.index == first.index + 1)
        // From a stop inside inner(), step out lands back in main.
        val insideInner = run.steps.first { it.functionName == "inner" }
        val out = RotlangDebugNavigation.stepOut(run, insideInner)
        assertTrue(out != null && out.callDepth < insideInner.callDepth)
        val over = RotlangDebugNavigation.stepOver(run, insideInner)
        assertTrue(over != null && over.callDepth <= insideInner.callDepth)
        // Conditional breakpoint on the loop body line, only when i == 2.
        val (stops, errors) =
            RotlangDebugNavigation.conditionalStops(
                session,
                run,
                listOf(ConditionalBreakpoint(8, "i == 2")),
            )
        assertTrue(errors.isEmpty(), "errors=$errors")
        assertTrue(stops.isNotEmpty())
        assertTrue(stops.all { it.line == 8 })
        assertTrue(stops.all { (it.locals["i"] as? RotValue.IntValue)?.value == 2L })
        val bad =
            RotlangDebugNavigation.conditionalStops(
                session,
                run,
                listOf(ConditionalBreakpoint(8, "missing > 1")),
            )
        assertTrue(bad.first.isEmpty())
        assertTrue(bad.second.isNotEmpty())
    }
}

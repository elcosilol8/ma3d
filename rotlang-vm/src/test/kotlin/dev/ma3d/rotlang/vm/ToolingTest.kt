package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolingTest {
    private val source = "let speed=3.0\nvar count=0\nfn tick(dt:Float)->Float{if(dt>0.0){count+=1}return speed*dt}\n"

    @Test fun `formatter is idempotent and preserves semantics`() {
        val formatted = assertNotNull(RotlangFormatter.format(source))
        assertEquals(formatted, RotlangFormatter.format(formatted))
        assertTrue(formatted.contains("fn tick(dt: Float) -> Float {"))
        val module = ScriptModule(HostRegistry())
        assertTrue(module.load(formatted) is LoadResult.Ok)
        val result = module.call("tick", listOf(RotValue.FloatValue(2.0)))
        assertEquals(RotValue.FloatValue(6.0), (result as VmResult.Ok).value)
        assertNull(RotlangFormatter.format("let x = \"unterminated"))
    }

    @Test fun `symbols diagnostics and hover`() {
        val symbols = RotlangLanguageService.documentSymbols(source)
        assertEquals(listOf("speed", "count", "tick"), symbols.map { it.name })
        assertEquals("function", symbols.last().kind)
        assertTrue(RotlangLanguageService.diagnostics(source, HostRegistry()).isEmpty())
        val bad = RotlangLanguageService.diagnostics("fn f() -> Int { return missing }", HostRegistry())
        assertTrue(bad.isNotEmpty())
        assertTrue(bad.first().line >= 1)
        val hover = RotlangLanguageService.hover(source, 1, 5)
        assertNotNull(hover)
        assertTrue(hover.contains("speed"))
    }

    @Test fun `debugger budget stepping stops infinite loop`() {
        val debugger = RotlangDebugger(HostRegistry())
        val loop = "fn spin() -> Int { var i = 0 while (true) { i += 1 } return i }"
        val small = debugger.runWithBudget(loop, "spin", budget = 500)
        assertTrue(!small.finished)
        val finite = "fn sum(n: Int) -> Int { var s = 0 var i = 0 while (i < n) { s += i i += 1 } return s }"
        val done = debugger.runWithBudget(finite, "sum", listOf(RotValue.IntValue(10)), budget = 100_000)
        assertTrue(done.finished)
        assertEquals(RotValue.IntValue(45), (done.result as VmResult.Ok).value)
    }
}

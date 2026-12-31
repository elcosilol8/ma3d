package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostResult
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class StdlibTest {
    private fun registry(): HostRegistry = HostRegistry().also { RotlangStdlib.registerAll(it) }

    private fun callFloat(
        registry: HostRegistry,
        name: String,
        vararg args: Double,
    ): Double {
        val result = registry.call(name, args.map { RotValue.FloatValue(it) })
        assertTrue(result is HostResult.Ok, "expected Ok for $name, got $result")
        return (result.value as RotValue.FloatValue).value
    }

    @Test
    public fun mathFunctionsWork() {
        val registry = registry()
        assertEquals(3.0, callFloat(registry, "abs", -3.0))
        assertEquals(4.0, callFloat(registry, "sqrt", 16.0))
        assertEquals(2.0, callFloat(registry, "clamp", 5.0, 0.0, 2.0))
        assertEquals(5.0, callFloat(registry, "lerp", 0.0, 10.0, 0.5))
        assertEquals(1.0, callFloat(registry, "floor", 1.9))
    }

    @Test
    public fun stringAndListFunctionsWork() {
        val registry = registry()
        val len = registry.call("len", listOf(RotValue.StringValue("rotlang")))
        assertEquals(RotValue.IntValue(7), (len as HostResult.Ok).value)
        val sum =
            registry.call(
                "listSum",
                listOf(RotValue.ListValue(listOf(RotValue.IntValue(1), RotValue.FloatValue(2.5)))),
            )
        assertEquals(RotValue.FloatValue(3.5), (sum as HostResult.Ok).value)
        assertEquals(
            "[1, x]",
            RotlangStdlib.render(
                RotValue.ListValue(listOf(RotValue.IntValue(1), RotValue.StringValue("x"))),
            ),
        )
    }

    @Test
    public fun scriptRandomIsSeededAndBounded() {
        val a = ScriptRandom(42)
        val b = ScriptRandom(42)
        repeat(100) {
            val value = a.nextFloat()
            assertEquals(value, b.nextFloat())
            assertTrue(value in 0.0..1.0)
        }
        val c = ScriptRandom(7)
        repeat(100) { assertTrue(c.nextInt(6) in 0..5) }
    }

    @Test
    public fun typeMismatchIsStructuredError() {
        val registry = registry()
        val result = registry.call("abs", listOf(RotValue.StringValue("nope")))
        assertTrue(result is HostResult.Err)
    }
}

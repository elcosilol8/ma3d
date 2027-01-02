package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostResult
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class StdlibTest {
    private fun registry(): HostRegistry = HostRegistry().also { RotlangStdlib.registerAll(it) }

    @Test
    public fun mathFunctionsWork() {
        // abs/min/max/clamp/sqrt/lerp/floor/ceil/len are builtins,
        // not host functions: registering them here as Float host
        // functions shadowed the builtins and broke Int flavour.
        // They are exercised through a script with the full stdlib
        // registered, and documented in the catalog.
        val registry = registry()
        assertTrue(registry.signature("min") == null, "min must stay a builtin")
        assertTrue(registry.signature("len") == null, "len must stay a builtin")
        val catalog = RotlangStdlib.catalog()
        assertTrue(catalog.any { it.name == "min" && it.signature.contains("Int") })
        assertTrue(catalog.any { it.name == "floor" && it.signature.contains("-> Int") })
    }

    @Test
    public fun stringAndListFunctionsWork() {
        val registry = registry()
        val concat =
            registry.call(
                "concat",
                listOf(RotValue.StringValue("rot"), RotValue.StringValue("lang")),
            )
        assertEquals(RotValue.StringValue("rotlang"), (concat as HostResult.Ok).value)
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
        val result =
            registry.call(
                "concat",
                listOf(RotValue.StringValue("a"), RotValue.IntValue(1)),
            )
        assertTrue(result is HostResult.Err)
    }
}

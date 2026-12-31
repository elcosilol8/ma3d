package dev.ma3d.rotlang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class HostTest {
    private fun registry(): HostRegistry {
        val registry = HostRegistry()
        registry.register(
            HostSignature(
                name = "add",
                parameters = listOf(HostParameter("a", "Int"), HostParameter("b", "Int")),
                returnTypeName = "Int",
            ),
        ) { args ->
            val a = (args[0] as RotValue.IntValue).value
            val b = (args[1] as RotValue.IntValue).value
            RotValue.IntValue(a + b)
        }
        return registry
    }

    @Test fun `typed call succeeds`() {
        val result =
            registry().call(
                "add",
                listOf(RotValue.IntValue(20), RotValue.IntValue(22)),
            )
        assertEquals(HostResult.Ok(RotValue.IntValue(42)), result)
    }

    @Test fun `unknown arity and type errors are structured`() {
        val registry = registry()
        val unknown = registry.call("nope", emptyList())
        assertTrue(unknown is HostResult.Err && unknown.error is HostError.UnknownFunction)
        val arity = registry.call("add", listOf(RotValue.IntValue(1)))
        assertTrue(arity is HostResult.Err && arity.error is HostError.ArityMismatch)
        val type = registry.call("add", listOf(RotValue.IntValue(1), RotValue.StringValue("x")))
        assertTrue(type is HostResult.Err && type.error is HostError.TypeMismatch)
        type as HostResult.Err
        assertTrue("b" in type.error.message)
    }

    @Test fun `duplicate registration is rejected`() {
        val registry = registry()
        assertFailsWith<IllegalArgumentException> {
            registry.register(HostSignature("add", emptyList(), "Unit")) { RotValue.UnitValue }
        }
        assertEquals(listOf("add"), registry.names())
        assertTrue(registry.isRegistered("add"))
    }

    @Test fun `host exceptions and bad returns become errors`() {
        val registry = HostRegistry()
        registry.register(HostSignature("boom", emptyList(), "Unit")) {
            throw IllegalStateException("kaput")
        }
        registry.register(HostSignature("liar", emptyList(), "Int")) {
            RotValue.StringValue("not an int")
        }
        val boom = registry.call("boom", emptyList())
        assertTrue(boom is HostResult.Err && boom.error is HostError.HostThrew)
        val liar = registry.call("liar", emptyList())
        assertTrue(liar is HostResult.Err && liar.error is HostError.ReturnTypeMismatch)
    }
}

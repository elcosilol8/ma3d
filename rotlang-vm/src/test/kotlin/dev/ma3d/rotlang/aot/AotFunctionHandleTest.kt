package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostResult
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Function values through the host bridge as handles: protocol-level
 * tests (encode/decode/dispatch) plus generation checks. The native
 * round trip is exercised by the rustc execution tests and the
 * library loader tests when a toolchain is present.
 */
class AotFunctionHandleTest {
    @Test
    fun `script closure handles encode and decode`() {
        val value = AotHostBridge.aotFunctionValue(7)
        val encoded = AotHostBridge.encodeValue(value)
        assertTrue(encoded != null)
        assertEquals(value, AotHostBridge.decodeValue(encoded!!))
        assertEquals(7L, AotHostBridge.functionHandle(value))
    }

    @Test
    fun `kotlin callback handles encode negative and decode back`() {
        val value = AotHostBridge.callbackFunctionValue(3)
        val encoded = AotHostBridge.encodeValue(value)!!
        val payload = (encoded as RotValue.MapValue).entries["v"]
        assertEquals(RotValue.IntValue(-3), payload)
        assertEquals(value, AotHostBridge.decodeValue(encoded))
        assertEquals(-3L, AotHostBridge.functionHandle(value))
    }

    @Test
    fun `vm closures without a handle still cannot cross`() {
        val closure = RotValue.FunctionValue("\$lambda0", emptyList())
        assertEquals(null, AotHostBridge.encodeValue(closure))
        assertEquals(null, AotHostBridge.functionHandle(closure))
    }

    @Test
    fun `functions nested in lists and maps cross as handles`() {
        val value =
            RotValue.MapValue(
                mapOf(
                    "onClick" to AotHostBridge.aotFunctionValue(11),
                    "handlers" to
                        RotValue.ListValue(
                            listOf(AotHostBridge.callbackFunctionValue(2)),
                        ),
                ),
            )
        val encoded = AotHostBridge.encodeValue(value)!!
        assertEquals(value, AotHostBridge.decodeValue(encoded))
    }

    @Test
    fun `callback dispatch invokes the registered kotlin callback`() {
        val callbacks = AotCallbackRegistry()
        val handle =
            callbacks.register { args ->
                val x = (args[0] as RotValue.IntValue).value
                RotValue.IntValue(x * 2)
            }
        val argsJson =
            AotHostBridge.encodeArguments(
                listOf(RotValue.IntValue(handle), RotValue.IntValue(21)),
            )!!
        val reply =
            AotHostBridge.dispatch(
                HostRegistry(),
                emptyList(),
                AotHostBridge.CALLBACK_HOST_ID,
                argsJson,
                callbacks,
            )
        val result = AotHostBridge.decodeReply(reply)
        assertTrue(result is HostResult.Ok, "$result")
        assertEquals(RotValue.IntValue(42), (result as HostResult.Ok).value)
    }

    @Test
    fun `unknown callback handle is a typed error reply`() {
        val argsJson =
            AotHostBridge.encodeArguments(listOf(RotValue.IntValue(99)))!!
        val reply =
            AotHostBridge.dispatch(
                HostRegistry(),
                emptyList(),
                AotHostBridge.CALLBACK_HOST_ID,
                argsJson,
                AotCallbackRegistry(),
            )
        val result = AotHostBridge.decodeReply(reply)
        assertTrue(result is HostResult.Err, "$result")
        assertTrue((result as HostResult.Err).error.message.contains("99"))
    }

    @Test
    fun `throwing callback becomes a typed error reply`() {
        val callbacks = AotCallbackRegistry()
        val handle = callbacks.register { throw IllegalStateException("nope") }
        val argsJson =
            AotHostBridge.encodeArguments(listOf(RotValue.IntValue(handle)))!!
        val reply =
            AotHostBridge.dispatch(
                HostRegistry(),
                emptyList(),
                AotHostBridge.CALLBACK_HOST_ID,
                argsJson,
                callbacks,
            )
        val result = AotHostBridge.decodeReply(reply)
        assertTrue(result is HostResult.Err, "$result")
        assertTrue((result as HostResult.Err).error.message.contains("nope"))
    }

    @Test
    fun `host function receiving a script closure sees its handle`() {
        val registry = HostRegistry()
        var received: RotValue? = null
        registry.register(
            HostSignature(
                "onEvent",
                listOf(HostParameter("handler", "Function")),
                "Unit",
            ),
        ) { args ->
            received = args[0]
            RotValue.UnitValue
        }
        val argsJson =
            AotHostBridge.encodeArguments(listOf(AotHostBridge.aotFunctionValue(5)))!!
        val reply =
            AotHostBridge.dispatch(
                registry,
                registry.signatures(),
                0,
                argsJson,
                AotCallbackRegistry(),
            )
        assertTrue(AotHostBridge.decodeReply(reply) is HostResult.Ok, reply)
        assertEquals(5L, AotHostBridge.functionHandle(received!!))
    }

    @Test
    fun `generated rust contains the handle registry and call entry`() {
        val generated =
            when (
                val result =
                    RotlangAot.generate(
                        "fun main(): Int { return 1 }",
                        AotOptions(entry = AotEntry.LIBRARY),
                    )
            ) {
                is AotResult.Ok -> result.output
                is AotResult.Failed -> fail("generation failed: ${result.diagnostics}")
            }
        assertTrue(generated.rustSource.contains("rot_register_fn_handle"))
        assertTrue(generated.rustSource.contains("ma3d_rot_call_function"))
        assertTrue(generated.rustSource.contains("rot_host_callback_call"))
        assertTrue(generated.cHeader!!.contains("ma3d_rot_call_function"))
    }
}

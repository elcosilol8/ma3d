package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * LSP surface for named arguments and coroutine intrinsics: hover,
 * signature help with parameter names, and named-argument selection.
 */
class LspNamedArgumentsTest {
    private fun server(source: String): RotlangLanguageServer {
        val server = RotlangLanguageServer(HostRegistry())
        server.didOpen("file:///main.rot", source)
        return server
    }

    @Test
    fun `hover explains coroutine intrinsics`() {
        val source =
            """
            suspend fun work() {
                delayTicks(2)
            }
            """.trimIndent()
        val hover = assertNotNull(server(source).hover("file:///main.rot", LspPosition(1, 6)))
        assertTrue("delayTicks" in hover.contents, hover.contents)
        assertTrue("suspend" in hover.contents.lowercase(), hover.contents)
    }

    @Test
    fun `signature help names builtin parameters`() {
        val source = "print(clamp(15, 0, 10))"
        val help = assertNotNull(server(source).signatureHelp("file:///main.rot", LspPosition(0, 14)))
        assertEquals(listOf("value: Any", "low: Any", "high: Any"), help.parameters)
    }

    @Test
    fun `signature help follows the named argument at the cursor`() {
        val source = "print(clamp(high = 10, value = 15, low = 0))"
        val server = server(source)
        val high = assertNotNull(server.signatureHelp("file:///main.rot", LspPosition(0, 19)))
        assertEquals(2, high.activeParameter)
        val value = assertNotNull(server.signatureHelp("file:///main.rot", LspPosition(0, 31)))
        assertEquals(0, value.activeParameter)
    }

    @Test
    fun `signature help covers coroutine intrinsics`() {
        val source =
            """
            suspend fun work() {
                val ch = channel(1)
                send(ch, 42)
            }
            """.trimIndent()
        val help = assertNotNull(server(source).signatureHelp("file:///main.rot", LspPosition(2, 13)))
        assertEquals(listOf("channel", "value"), help.parameters)
        assertEquals(1, help.activeParameter)
    }
}

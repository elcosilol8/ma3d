package dev.ma3d.rotlang.vm

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Wave 8 LSP depth: member completion/hover/signature help against
 * declared types (data/object/enum), and inlay hints that mirror
 * checker inference (min/max Int flavour, field and call types).
 */
public class LspWave8Test {
    private val source =
        """
        data class Player(val name: String, var hp: Int) {
            fun heal(amount: Int): Int = hp + amount
        }
        object Audio {
            var volume: Float = 0.8
            fun play(track: String): String = track
        }
        enum class Kind(val score: Int) { BAT(10), BRUTE(50) }
        fun main(player: Player): Int {
            val capped = min(player.hp, 100)
            val healed = player.heal(10)
            val track = Audio.play("hit")
            val kind = Kind.BAT
            return capped + healed
        }
        """.trimIndent()

    private fun server(text: String = source): RotlangLanguageServer {
        val server = RotlangLanguageServer()
        server.didOpen("file:///game.rot", text, 1)
        return server
    }

    private fun positionOf(
        text: String,
        needle: String,
        occurrence: Int = 0,
    ): LspPosition {
        var index = -1
        repeat(occurrence + 1) {
            index = text.indexOf(needle, index + 1)
            check(index >= 0) { "needle $needle not found" }
        }
        val before = text.substring(0, index)
        return LspPosition(
            before.count { it == '\n' },
            index - (before.lastIndexOf('\n') + 1),
        )
    }

    @Test
    public fun memberCompletionListsDeclaredMembers() {
        val text =
            source.replace(
                "return capped + healed",
                "player.\n            return capped + healed",
            )
        val server = server(text)
        val position = positionOf(text, "player.\n")
        val items =
            server.completion(
                "file:///game.rot",
                LspPosition(position.line, position.character + "player.".length),
            )
        val labels = items.map { it.label }
        assertTrue("hp" in labels, "$labels")
        assertTrue("name" in labels, "$labels")
        assertTrue("heal" in labels, "$labels")
        assertTrue("copy" in labels, "$labels")
        // Container fields are not offered on a declared type.
        assertTrue("length" !in labels, "$labels")
        val hp = items.first { it.label == "hp" }
        assertTrue(hp.detail.contains("Int"), hp.detail)
    }

    @Test
    public fun memberCompletionFiltersByPrefixAndKnowsObjectsAndEnums() {
        val objectText =
            source.replace(
                "return capped + healed",
                "Audio.vo\n            return capped + healed",
            )
        val objectServer = server(objectText)
        val objectPosition = positionOf(objectText, "Audio.vo")
        val objectItems =
            objectServer.completion(
                "file:///game.rot",
                LspPosition(
                    objectPosition.line,
                    objectPosition.character + "Audio.vo".length,
                ),
            )
        assertEquals(listOf("volume"), objectItems.map { it.label })

        val enumText =
            source.replace(
                "return capped + healed",
                "Kind.\n            return capped + healed",
            )
        val enumServer = server(enumText)
        val enumPosition = positionOf(enumText, "Kind.\n")
        val enumItems =
            enumServer.completion(
                "file:///game.rot",
                LspPosition(enumPosition.line, enumPosition.character + "Kind.".length),
            )
        val enumLabels = enumItems.map { it.label }
        assertTrue("BAT" in enumLabels, "$enumLabels")
        assertTrue("BRUTE" in enumLabels, "$enumLabels")
        assertTrue("entries" in enumLabels, "$enumLabels")
        assertTrue("valueOf" in enumLabels, "$enumLabels")
    }

    @Test
    public fun memberHoverShowsFieldAndMethodTypes() {
        val server = server()
        val hpPosition = positionOf(source, "player.hp")
        val hpHover =
            server.hover(
                "file:///game.rot",
                LspPosition(hpPosition.line, hpPosition.character + "player.".length + 1),
            )
        assertTrue(
            hpHover?.contents?.contains("Player.hp: Int") == true,
            "${hpHover?.contents}",
        )
        val healPosition = positionOf(source, "player.heal")
        val healHover =
            server.hover(
                "file:///game.rot",
                LspPosition(
                    healPosition.line,
                    healPosition.character + "player.".length + 1,
                ),
            )
        assertTrue(
            healHover?.contents?.contains("heal(amount: Int): Int") == true,
            "${healHover?.contents}",
        )
        val batPosition = positionOf(source, "Kind.BAT")
        val batHover =
            server.hover(
                "file:///game.rot",
                LspPosition(batPosition.line, batPosition.character + "Kind.".length + 1),
            )
        assertTrue(
            batHover?.contents?.contains("Kind.BAT: Kind") == true,
            "${batHover?.contents}",
        )
    }

    @Test
    public fun memberSignatureHelpResolvesMethod() {
        val text =
            source.replace(
                "val healed = player.heal(10)",
                "val healed = player.heal(",
            )
        val server = server(text)
        val position = positionOf(text, "player.heal(")
        val help =
            server.signatureHelp(
                "file:///game.rot",
                LspPosition(
                    position.line,
                    position.character + "player.heal(".length,
                ),
            )
        assertTrue(help != null, "expected signature help")
        assertTrue(help.label.contains("heal(amount: Int)"), help.label)
        assertEquals(listOf("amount: Int"), help.parameters)
        assertEquals(0, help.activeParameter)
    }

    @Test
    public fun inlayHintsMirrorCheckerInference() {
        val server = server()
        val hints = server.inlayHints("file:///game.rot").map { it.second }
        // min(Int, Int) is Int, heal returns Int, play returns
        // String, Kind.BAT is a Kind.
        assertTrue(": Int" in hints, "$hints")
        assertTrue(": String" in hints, "$hints")
        assertTrue(": Kind" in hints, "$hints")
        assertTrue(": Float" !in hints, "$hints")
    }

    @Test
    public fun diagnosticsReportUnknownObjectField() {
        val text =
            source.replace("Audio.play(\"hit\")", "Audio.volme")
        val server = server(text)
        val diagnostics = server.diagnostics("file:///game.rot")
        assertTrue(
            diagnostics.any { it.message.contains("Unknown field 'volme' on Audio") },
            "$diagnostics",
        )
    }

    @Test
    public fun memberDefinitionPrefersReceiverTypeField() {
        val text =
            """
            data class Player(var hp: Int)
            data class Enemy(var hp: Int)
            fun read(player: Player): Int = player.hp
            """.trimIndent()
        val server = server(text)
        val use = positionOf(text, "player.hp")
        val definition =
            server.definition(
                "file:///game.rot",
                LspPosition(use.line, use.character + "player.".length),
            )
        // Player.hp is declared on line 0, Enemy.hp on line 1: the
        // member jump must land on the receiver type's field.
        assertEquals(0, definition?.range?.start?.line)
    }

    @Test
    public fun codeActionFixesUnknownObjectFieldTypo() {
        val text =
            """
            object Audio {
                var volume: Float = 0.8
            }
            fun read(): Float = Audio.volme
            """.trimIndent()
        val server = server(text)
        val actions =
            server.codeActions(
                "file:///game.rot",
                LspRange(LspPosition(0, 0), LspPosition(10, 0)),
            )
        assertEquals(1, actions.size, "$actions")
        assertEquals("Change 'volme' to 'volume'", actions[0].title)
        assertEquals("quickfix", actions[0].kind)
        assertEquals("volume", actions[0].edits[0].newText)
        assertEquals(
            3,
            actions[0]
                .edits[0]
                .range.start.line,
        )
    }

    @Test
    public fun codeActionOverJsonRpc() {
        val text =
            """
            object Audio {
                var volume: Float = 0.8
            }
            fun read(): Float = Audio.volme
            """.trimIndent()
        val server = server(text)
        val response =
            server.handleJsonRpc(
                """{"jsonrpc":"2.0","id":7,"method":"textDocument/codeAction",""" +
                    """"params":{"textDocument":{"uri":"file:///game.rot"},""" +
                    """"range":{"start":{"line":0,"character":0},""" +
                    """"end":{"line":10,"character":0}}}}""",
            )
        val body = assertNotNull(response)
        assertTrue("Change 'volme' to 'volume'" in body, body)
        assertTrue("\"quickfix\"" in body, body)
    }
}

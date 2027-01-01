package dev.ma3d.cli

import dev.ma3d.rotlang.vm.LspPosition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class LspFeaturesTest {
    private fun message(
        id: Int?,
        method: String,
        params: JsonValue,
    ): String {
        val entries =
            mutableListOf(
                "jsonrpc" to JsonValue.Str("2.0"),
                "method" to JsonValue.Str(method),
                "params" to params,
            )
        if (id != null) entries.add(1, "id" to JsonValue.Num(id.toLong()))
        return JsonValue.Obj(entries).render()
    }

    private fun parse(text: String): JsonValue = (JsonParser.parse(text) as JsonParser.Result.Ok).value

    private val uri: String = "file:///game/scripts/main.rot"
    private val otherUri: String = "file:///game/scripts/util.rot"

    private val main: String =
        """
        import { double } from "util"
        import "helpers/mathx"

        fun greet(name: String): String {
            return "hi " + name
        }

        fun main() {
            print(greet("ema"))
            print(double(21))
            // greet("in a comment") must not count
            val text = "greet in a string"
            print(text)
        }
        """.trimIndent() + "\n"

    private val util: String =
        """
        export fun double(x: Int): Int {
            return x * 2
        }

        fun unused() {
            print(double(1))
        }
        """.trimIndent() + "\n"

    @Test
    public fun functionsFindDeclarationsWithBodies() {
        val functions = LspFeatures.functions(uri, main)
        assertEquals(listOf("greet", "main"), functions.map { it.name })
        val greet = functions.first()
        assertEquals(3, greet.selectionRange.start.line)
        assertTrue(greet.range.end.line > greet.range.start.line)
        assertTrue(greet.bodyStart >= 0 && greet.bodyEnd > greet.bodyStart)
    }

    @Test
    public fun callSitesExcludeDeclarationStringsAndComments() {
        val documents = mapOf(uri to main, otherUri to util)
        val greetSites = LspFeatures.callSitesOf("greet", documents)
        assertEquals(1, greetSites.size, "only the real call in main: $greetSites")
        assertEquals("main", greetSites.first().caller?.name)
        val doubleSites = LspFeatures.callSitesOf("double", documents)
        assertEquals(2, doubleSites.size, "call in main + call in unused: $doubleSites")
        assertEquals(setOf("main", "unused"), doubleSites.map { it.caller?.name }.toSet())
    }

    @Test
    public fun calleesResolveAcrossDocuments() {
        val documents = mapOf(uri to main, otherUri to util)
        val mainDecl = LspFeatures.declarationOf("main", documents)
        assertTrue(mainDecl != null)
        val callees = LspFeatures.calleesOf(mainDecl!!, documents)
        assertEquals(listOf("double", "greet"), callees.map { it.first.name })
        assertEquals(otherUri, callees.first { it.first.name == "double" }.first.uri)
        // print is a builtin with no declaration: not a hierarchy node.
        assertTrue(callees.none { it.first.name == "print" })
    }

    @Test
    public fun documentLinksResolveImports() {
        val links = LspFeatures.documentLinks(uri, main)
        assertEquals(2, links.size)
        assertEquals("file:///game/scripts/util.rot", links[0].target)
        assertEquals("file:///game/scripts/helpers/mathx.rot", links[1].target)
        assertEquals(
            "file:///game/shared.rot",
            LspFeatures.resolveImportUri(uri, "../shared"),
        )
        assertEquals(
            "file:///game/scripts/already.rot",
            LspFeatures.resolveImportUri(uri, "already.rot"),
        )
    }

    @Test
    public fun selectionRangesNestWordLineBlockDocument() {
        val ranges = LspFeatures.selectionRanges(main, LspPosition(8, 12))
        assertTrue(ranges.size >= 3, "ranges: $ranges")
        // Innermost is the word `greet` on the call line.
        assertEquals(8, ranges.first().start.line)
        assertEquals(5, ranges.first().end.character - ranges.first().start.character)
        // Outermost is the whole document.
        assertEquals(LspPosition(0, 0), ranges.last().start)
        // Each range contains the previous one.
        for (index in 1 until ranges.size) {
            val inner = ranges[index - 1]
            val outer = ranges[index]
            assertTrue(
                outer.start.line < inner.start.line ||
                    (
                        outer.start.line == inner.start.line &&
                            outer.start.character <= inner.start.character
                    ),
                "range $index contains previous: $ranges",
            )
        }
    }

    private fun openSession(): LspSession {
        val session = LspSession()
        session.handle(message(1, "initialize", JsonValue.Obj(emptyList())))
        session.handle(message(null, "initialized", JsonValue.Obj(emptyList())))
        for ((docUri, text) in listOf(uri to main, otherUri to util)) {
            session.handle(
                message(
                    null,
                    "textDocument/didOpen",
                    jsonObj(
                        "textDocument" to
                            jsonObj(
                                "uri" to JsonValue.Str(docUri),
                                "languageId" to JsonValue.Str("rotlang"),
                                "version" to JsonValue.Num(1),
                                "text" to JsonValue.Str(text),
                            ),
                    ),
                ),
            )
        }
        return session
    }

    @Test
    public fun sessionCallHierarchy() {
        val session = openSession()
        val prepare =
            parse(
                session.handle(
                    message(
                        2,
                        "textDocument/prepareCallHierarchy",
                        jsonObj(
                            "textDocument" to jsonObj("uri" to JsonValue.Str(uri)),
                            "position" to
                                jsonObj("line" to JsonValue.Num(8), "character" to JsonValue.Num(12)),
                        ),
                    ),
                )[0],
            )
        val item = prepare.member("result")?.asArray()?.firstOrNull()
        assertEquals("greet", item?.member("name")?.asString())

        val incoming =
            parse(
                session.handle(
                    message(
                        3,
                        "callHierarchy/incomingCalls",
                        jsonObj("item" to (item ?: JsonValue.Null)),
                    ),
                )[0],
            )
        val callers =
            incoming
                .member("result")
                ?.asArray()
                .orEmpty()
                .mapNotNull { it.member("from")?.member("name")?.asString() }
        assertEquals(listOf("main"), callers)

        val mainItem =
            parse(
                session.handle(
                    message(
                        4,
                        "textDocument/prepareCallHierarchy",
                        jsonObj(
                            "textDocument" to jsonObj("uri" to JsonValue.Str(uri)),
                            "position" to
                                jsonObj("line" to JsonValue.Num(7), "character" to JsonValue.Num(5)),
                        ),
                    ),
                )[0],
            ).member("result")?.asArray()?.firstOrNull()
        assertEquals("main", mainItem?.member("name")?.asString())
        val outgoing =
            parse(
                session.handle(
                    message(
                        5,
                        "callHierarchy/outgoingCalls",
                        jsonObj("item" to (mainItem ?: JsonValue.Null)),
                    ),
                )[0],
            )
        val callees =
            outgoing
                .member("result")
                ?.asArray()
                .orEmpty()
                .mapNotNull { it.member("to")?.member("name")?.asString() }
        assertEquals(listOf("double", "greet"), callees)
    }

    @Test
    public fun sessionDocumentLinksAndSelection() {
        val session = openSession()
        val links =
            parse(
                session.handle(
                    message(
                        6,
                        "textDocument/documentLink",
                        jsonObj("textDocument" to jsonObj("uri" to JsonValue.Str(uri))),
                    ),
                )[0],
            )
        assertEquals(2, links.member("result")?.asArray()?.size)

        val selection =
            parse(
                session.handle(
                    message(
                        7,
                        "textDocument/selectionRange",
                        jsonObj(
                            "textDocument" to jsonObj("uri" to JsonValue.Str(uri)),
                            "positions" to
                                JsonValue.Arr(
                                    listOf(
                                        jsonObj(
                                            "line" to JsonValue.Num(8),
                                            "character" to JsonValue.Num(12),
                                        ),
                                    ),
                                ),
                        ),
                    ),
                )[0],
            )
        val node = selection.member("result")?.asArray()?.firstOrNull()
        assertTrue(node?.member("range") != null)
        assertTrue(node?.member("parent") != null, "selection range nests: $node")
    }

    @Test
    public fun clientConfigSnippets() {
        val root =
            java.nio.file.Files
                .createTempDirectory("ma3d-lsp-config-test")
                .toFile()
        for (editor in listOf("vscode", "neovim", "helix", "jetbrains")) {
            val result = Ma3dCli.run(listOf("lsp", "--print-client-config", editor), root)
            assertEquals(0, result.exitCode, "$editor: ${result.lines}")
            assertTrue(result.lines.any { "ma3d" in it }, "$editor config: ${result.lines}")
            assertTrue(result.lines.any { "lsp" in it }, "$editor config: ${result.lines}")
            assertTrue(result.lines.any { "rot" in it }, "$editor mentions .rot")
        }
        assertEquals(2, Ma3dCli.run(listOf("lsp", "--print-client-config", "emacs"), root).exitCode)
    }
}

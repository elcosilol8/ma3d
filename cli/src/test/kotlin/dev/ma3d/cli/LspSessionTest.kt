package dev.ma3d.cli

import dev.ma3d.rotlang.vm.LspPosition
import dev.ma3d.rotlang.vm.LspRange
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

public class LspSessionTest {
    private val uri: String = "file:///game/scripts/main.rot"

    private fun request(
        id: Int,
        method: String,
        params: JsonValue = JsonValue.Obj(emptyList()),
    ): String =
        jsonObj(
            "jsonrpc" to JsonValue.Str("2.0"),
            "id" to JsonValue.Num(id.toLong()),
            "method" to JsonValue.Str(method),
            "params" to params,
        ).render()

    private fun notification(
        method: String,
        params: JsonValue = JsonValue.Obj(emptyList()),
    ): String =
        jsonObj(
            "jsonrpc" to JsonValue.Str("2.0"),
            "method" to JsonValue.Str(method),
            "params" to params,
        ).render()

    private fun parse(message: String): JsonValue =
        when (val result = JsonParser.parse(message)) {
            is JsonParser.Result.Ok -> result.value
            is JsonParser.Result.Failed -> fail("unparseable server message: $message")
        }

    private fun textDocumentParams(extra: List<Pair<String, JsonValue>> = emptyList()): JsonValue =
        jsonObj("textDocument" to jsonObj("uri" to JsonValue.Str(uri)), *extra.toTypedArray())

    private fun positionParams(
        line: Int,
        character: Int,
    ): JsonValue =
        textDocumentParams(
            listOf(
                "position" to
                    jsonObj(
                        "line" to JsonValue.Num(line.toLong()),
                        "character" to JsonValue.Num(character.toLong()),
                    ),
            ),
        )

    private fun initializedSession(): LspSession {
        val session = LspSession()
        val response = session.handle(request(1, "initialize"))
        assertEquals(1, response.size)
        session.handle(notification("initialized"))
        return session
    }

    private fun openDocument(
        session: LspSession,
        text: String,
        version: Int = 1,
    ): JsonValue {
        val outputs =
            session.handle(
                notification(
                    "textDocument/didOpen",
                    jsonObj(
                        "textDocument" to
                            jsonObj(
                                "uri" to JsonValue.Str(uri),
                                "languageId" to JsonValue.Str("rotlang"),
                                "version" to JsonValue.Num(version.toLong()),
                                "text" to JsonValue.Str(text),
                            ),
                    ),
                ),
            )
        assertEquals(1, outputs.size, "didOpen publishes diagnostics: $outputs")
        return parse(outputs[0])
    }

    @Test
    public fun initializeNegotiatesCapabilities() {
        val session = LspSession()
        val response =
            parse(
                session.handle(
                    request(
                        1,
                        "initialize",
                        jsonObj(
                            "capabilities" to
                                jsonObj(
                                    "general" to
                                        jsonObj(
                                            "positionEncodings" to jsonStrings(listOf("utf-16", "utf-8")),
                                        ),
                                ),
                            "clientInfo" to jsonObj("name" to JsonValue.Str("test-editor")),
                        ),
                    ),
                )[0],
            )
        val capabilities = response.member("result")?.member("capabilities")
        assertEquals("utf-16", capabilities?.member("positionEncoding")?.asString())
        assertEquals(2, capabilities?.member("textDocumentSync")?.member("change")?.asInt())
        assertEquals(true, capabilities?.member("hoverProvider")?.asBoolean())
        assertEquals(true, capabilities?.member("definitionProvider")?.asBoolean())
        assertEquals(true, capabilities?.member("documentFormattingProvider")?.asBoolean())
        val legend =
            capabilities
                ?.member("semanticTokensProvider")
                ?.member("legend")
                ?.member("tokenTypes")
                ?.asArray()
                ?.map { it.asString() }
        assertEquals(LspSession.SEMANTIC_TOKEN_TYPES, legend)
        assertEquals(
            "rotlang-lsp",
            response
                .member("result")
                ?.member("serverInfo")
                ?.member("name")
                ?.asString(),
        )
        // Second initialize is an error, not a renegotiation.
        val again = parse(session.handle(request(2, "initialize"))[0])
        assertEquals(-32600, again.member("error")?.member("code")?.asInt())
    }

    @Test
    public fun lifecycleRulesAreEnforced() {
        val session = LspSession()
        val early = parse(session.handle(request(1, "textDocument/hover", positionParams(0, 0)))[0])
        assertEquals(-32002, early.member("error")?.member("code")?.asInt())
        assertTrue(session.handle(notification("textDocument/didOpen")).isEmpty())
        session.handle(request(2, "initialize"))
        session.handle(notification("initialized"))
        val shutdown = parse(session.handle(request(3, "shutdown"))[0])
        assertEquals(JsonValue.Null, shutdown.member("result"))
        val late = parse(session.handle(request(4, "textDocument/hover", positionParams(0, 0)))[0])
        assertEquals(-32600, late.member("error")?.member("code")?.asInt())
        session.handle(notification("exit"))
        assertTrue(session.exitRequested)
        assertEquals(0, session.exitCode)

        val abrupt = LspSession()
        abrupt.handle(request(1, "initialize"))
        abrupt.handle(notification("exit"))
        assertEquals(1, abrupt.exitCode, "exit without shutdown is code 1")
    }

    @Test
    public fun didOpenPublishesDiagnosticsAndCloseClears() {
        val session = initializedSession()
        val publish = openDocument(session, "fun main() { print(missingName) }\n")
        assertEquals("textDocument/publishDiagnostics", publish.member("method")?.asString())
        val diagnostics =
            publish
                .member("params")
                ?.member("diagnostics")
                ?.asArray()
                .orEmpty()
        assertTrue(diagnostics.isNotEmpty(), "undeclared name is diagnosed: $publish")
        assertEquals(1, diagnostics.first().member("severity")?.asInt())
        assertEquals(uri, publish.member("params")?.member("uri")?.asString())
        assertEquals(1, publish.member("params")?.member("version")?.asInt())

        val clean = openDocument(session, "fun main() { print(1) }\n", version = 2)
        assertTrue(
            clean
                .member("params")
                ?.member("diagnostics")
                ?.asArray()
                .isNullOrEmpty(),
        )

        val closed =
            session.handle(notification("textDocument/didClose", textDocumentParams()))
        assertEquals(1, closed.size)
        assertTrue(
            parse(closed[0])
                .member("params")
                ?.member("diagnostics")
                ?.asArray()
                .isNullOrEmpty(),
            "close clears diagnostics",
        )
        assertTrue(session.openDocuments.isEmpty())
    }

    @Test
    public fun incrementalDidChangeAppliesRangeEdits() {
        val session = initializedSession()
        openDocument(session, "fun main() {\n    print(1)\n}\n")
        // Replace `1` (line 1, chars 10..11) with an undeclared name.
        val changed =
            session.handle(
                notification(
                    "textDocument/didChange",
                    jsonObj(
                        "textDocument" to
                            jsonObj(
                                "uri" to JsonValue.Str(uri),
                                "version" to JsonValue.Num(2),
                            ),
                        "contentChanges" to
                            JsonValue.Arr(
                                listOf(
                                    jsonObj(
                                        "range" to
                                            jsonObj(
                                                "start" to
                                                    jsonObj(
                                                        "line" to JsonValue.Num(1),
                                                        "character" to JsonValue.Num(10),
                                                    ),
                                                "end" to
                                                    jsonObj(
                                                        "line" to JsonValue.Num(1),
                                                        "character" to JsonValue.Num(11),
                                                    ),
                                            ),
                                        "text" to JsonValue.Str("missingName"),
                                    ),
                                ),
                            ),
                    ),
                ),
            )
        val diagnostics =
            parse(changed[0])
                .member("params")
                ?.member("diagnostics")
                ?.asArray()
                .orEmpty()
        assertTrue(diagnostics.isNotEmpty(), "edit introduced an error: $changed")
        // Fix it back with a full-text change.
        val fixed =
            session.handle(
                notification(
                    "textDocument/didChange",
                    jsonObj(
                        "textDocument" to
                            jsonObj(
                                "uri" to JsonValue.Str(uri),
                                "version" to JsonValue.Num(3),
                            ),
                        "contentChanges" to
                            JsonValue.Arr(
                                listOf(jsonObj("text" to JsonValue.Str("fun main() { print(2) }\n"))),
                            ),
                    ),
                ),
            )
        assertTrue(
            parse(fixed[0])
                .member("params")
                ?.member("diagnostics")
                ?.asArray()
                .isNullOrEmpty(),
        )
    }

    @Test
    public fun completionHoverDefinitionFormatting() {
        val session = initializedSession()
        val source =
            "fun greet(name: String): String {\n" +
                "    return name\n" +
                "}\n" +
                "fun main() {\n" +
                "    print(greet(\"ema\"))\n" +
                "}\n"
        openDocument(session, source)

        val completion =
            parse(session.handle(request(10, "textDocument/completion", positionParams(4, 10)))[0])
        val labels =
            completion
                .member("result")
                ?.asArray()
                .orEmpty()
                .mapNotNull { it.member("label")?.asString() }
        assertTrue("greet" in labels, "completion offers user functions: $labels")
        assertTrue("fun" in labels, "completion offers keywords")
        assertTrue(labels.size > 20, "completion offers builtins/stdlib: ${labels.size}")

        val hover = parse(session.handle(request(11, "textDocument/hover", positionParams(4, 11)))[0])
        val hoverText =
            hover
                .member("result")
                ?.member("contents")
                ?.member("value")
                ?.asString()
                .orEmpty()
        assertTrue("greet" in hoverText, "hover describes greet: $hoverText")

        val definition =
            parse(session.handle(request(12, "textDocument/definition", positionParams(4, 11)))[0])
        assertEquals(
            0,
            definition
                .member("result")
                ?.member("range")
                ?.member("start")
                ?.member("line")
                ?.asInt(),
            "definition jumps to the greet declaration: $definition",
        )

        val formatting =
            parse(
                session.handle(
                    request(
                        13,
                        "textDocument/formatting",
                        textDocumentParams(
                            listOf("options" to jsonObj("tabSize" to JsonValue.Num(4))),
                        ),
                    ),
                )[0],
            )
        assertTrue(formatting.member("result")?.asArray() != null, "formatting returns edits: $formatting")

        val symbols =
            parse(session.handle(request(14, "textDocument/documentSymbol", textDocumentParams()))[0])
        val names =
            symbols
                .member("result")
                ?.asArray()
                .orEmpty()
                .mapNotNull { it.member("name")?.asString() }
        assertTrue("greet" in names && "main" in names, "document symbols: $names")
    }

    @Test
    public fun pullDiagnosticsInlayHintsHighlightsPrepareRename() {
        val session = initializedSession()
        openDocument(session, "fun main() {\n    val answer = 40 + 2\n    print(answer + answer)\n}\n")

        val pull = parse(session.handle(request(20, "textDocument/diagnostic", textDocumentParams()))[0])
        assertEquals("full", pull.member("result")?.member("kind")?.asString())
        assertTrue(
            pull
                .member("result")
                ?.member("items")
                ?.asArray()
                .isNullOrEmpty(),
        )

        val workspace = parse(session.handle(request(21, "workspace/diagnostic"))[0])
        val items =
            workspace
                .member("result")
                ?.member("items")
                ?.asArray()
                .orEmpty()
        assertEquals(1, items.size)
        assertEquals(uri, items[0].member("uri")?.asString())

        val hints =
            parse(
                session.handle(
                    request(
                        22,
                        "textDocument/inlayHint",
                        textDocumentParams(
                            listOf(
                                "range" to
                                    jsonObj(
                                        "start" to
                                            jsonObj("line" to JsonValue.Num(0), "character" to JsonValue.Num(0)),
                                        "end" to
                                            jsonObj("line" to JsonValue.Num(3), "character" to JsonValue.Num(0)),
                                    ),
                            ),
                        ),
                    ),
                )[0],
            )
        assertTrue(hints.member("result")?.asArray() != null, "inlay hints answered: $hints")

        val highlights =
            parse(session.handle(request(23, "textDocument/documentHighlight", positionParams(2, 12)))[0])
        assertTrue(
            highlights
                .member("result")
                ?.asArray()
                .orEmpty()
                .size >= 2,
            "answer occurs multiple times: $highlights",
        )

        val prepare =
            parse(session.handle(request(24, "textDocument/prepareRename", positionParams(2, 12)))[0])
        assertEquals("answer", prepare.member("result")?.member("placeholder")?.asString())

        val keyword =
            parse(session.handle(request(25, "textDocument/prepareRename", positionParams(0, 1)))[0])
        assertEquals(JsonValue.Null, keyword.member("result"), "keywords cannot be renamed")
    }

    @Test
    public fun executeCommandCheckAndFormatWithApplyEdit() {
        val session = initializedSession()
        openDocument(session, "fun   main( ){print(1)}\n")

        val check =
            parse(
                session.handle(
                    request(
                        30,
                        "workspace/executeCommand",
                        jsonObj(
                            "command" to JsonValue.Str(LspSession.CHECK_COMMAND),
                            "arguments" to jsonStrings(listOf(uri)),
                        ),
                    ),
                )[0],
            )
        assertEquals(0, check.member("result")?.member("errors")?.asInt())

        val formatOutputs =
            session.handle(
                request(
                    31,
                    "workspace/executeCommand",
                    jsonObj(
                        "command" to JsonValue.Str(LspSession.FORMAT_COMMAND),
                        "arguments" to jsonStrings(listOf(uri)),
                    ),
                ),
            )
        assertEquals(1, formatOutputs.size)
        val applyEdit = parse(formatOutputs[0])
        assertEquals("workspace/applyEdit", applyEdit.member("method")?.asString())
        val serverRequestId = applyEdit.member("id")?.asString()
        assertTrue(serverRequestId != null)
        val edits =
            applyEdit
                .member("params")
                ?.member("edit")
                ?.member("changes")
                ?.member(uri)
                ?.asArray()
                .orEmpty()
        assertTrue(edits.isNotEmpty(), "applyEdit carries the format edit")
        assertTrue("fun main()" in edits[0].member("newText")?.asString().orEmpty())

        // The client's reply completes the deferred command response.
        val reply =
            session.handle(
                jsonObj(
                    "jsonrpc" to JsonValue.Str("2.0"),
                    "id" to JsonValue.Str(serverRequestId!!),
                    "result" to jsonObj("applied" to JsonValue.Bool(true)),
                ).render(),
            )
        assertEquals(1, reply.size)
        val completed = parse(reply[0])
        assertEquals(31, completed.member("id")?.asInt())
        assertEquals(true, completed.member("result")?.member("applied")?.asBoolean())

        val unknown =
            parse(
                session.handle(
                    request(
                        32,
                        "workspace/executeCommand",
                        jsonObj("command" to JsonValue.Str("ma3d.nope")),
                    ),
                )[0],
            )
        assertEquals(-32601, unknown.member("error")?.member("code")?.asInt())
    }

    @Test
    public fun cancellationAndProtocolErrors() {
        val session = initializedSession()
        session.handle(
            notification(
                "\$/cancelRequest",
                jsonObj("id" to JsonValue.Num(99)),
            ),
        )
        val cancelled = parse(session.handle(request(99, "textDocument/hover", positionParams(0, 0)))[0])
        assertEquals(-32800, cancelled.member("error")?.member("code")?.asInt())

        val parseError = parse(session.handle("{not json")[0])
        assertEquals(-32700, parseError.member("error")?.member("code")?.asInt())
        assertEquals(JsonValue.Null, parseError.member("id"))

        val batch = parse(session.handle("[]")[0])
        assertEquals(-32600, batch.member("error")?.member("code")?.asInt())

        val unknown = parse(session.handle(request(40, "textDocument/nope"))[0])
        assertEquals(-32601, unknown.member("error")?.member("code")?.asInt())
        assertTrue(session.handle(notification("workspace/didChangeConfiguration")).isEmpty())
    }

    @Test
    public fun codeActionOffersFormatting() {
        val session = initializedSession()
        openDocument(session, "fun   main( ){print(1)}\n")
        val actions =
            parse(
                session.handle(
                    request(
                        50,
                        "textDocument/codeAction",
                        textDocumentParams(
                            listOf(
                                "range" to
                                    jsonObj(
                                        "start" to
                                            jsonObj("line" to JsonValue.Num(0), "character" to JsonValue.Num(0)),
                                        "end" to
                                            jsonObj("line" to JsonValue.Num(0), "character" to JsonValue.Num(1)),
                                    ),
                                "context" to jsonObj("diagnostics" to JsonValue.Arr(emptyList())),
                            ),
                        ),
                    ),
                )[0],
            )
        val titles =
            actions
                .member("result")
                ?.asArray()
                .orEmpty()
                .mapNotNull { it.member("title")?.asString() }
        assertTrue(titles.any { "Format document" in it }, "code actions: $titles")
    }

    @Test
    public fun documentStoreIncrementalEditsAndPositions() {
        val store = LspDocumentStore()
        store.open(uri, "rotlang", 1, "line one\r\nline two\nline three")
        val updated =
            store.applyChanges(
                uri,
                2,
                listOf(
                    LspDocumentStore.Change(
                        LspRange(LspPosition(1, 5), LspPosition(1, 8)),
                        "2",
                    ),
                    LspDocumentStore.Change(
                        LspRange(LspPosition(2, 0), LspPosition(2, 0)),
                        "// ",
                    ),
                ),
            )
        assertEquals("line one\r\nline 2\n// line three", updated?.text)
        assertEquals(2, updated?.version)
        // Invalid ranges leave the document untouched.
        val invalid =
            store.applyChanges(
                uri,
                3,
                listOf(LspDocumentStore.Change(LspRange(LspPosition(9, 0), LspPosition(9, 1)), "x")),
            )
        assertEquals(null, invalid)
        assertEquals("line one\r\nline 2\n// line three", store.get(uri)?.text)
        assertEquals(null, store.applyChanges("file:///nope.rot", 1, emptyList()))

        assertEquals(7, LspDocumentStore.offsetOf("abc\r\ndef", LspPosition(1, 2)))
        assertEquals(LspPosition(1, 2), LspDocumentStore.positionOf("abc\ndef", 6))
        val word = LspDocumentStore.wordAt("print(answer)", LspPosition(0, 8))
        assertEquals("answer", word?.first)
        assertEquals(null, LspDocumentStore.wordAt("print(42)", LspPosition(0, 7)))
    }

    @Test
    public fun transportFramingRoundTrip() {
        val messages =
            listOf(
                """{"jsonrpc":"2.0","id":1,"method":"initialize"}""",
                """{"jsonrpc":"2.0","method":"initialized","params":{}}""",
                "\"unicode é \uD83D\uDE00 in a message\"",
            )
        val bytes = ByteArrayOutputStream()
        messages.forEach { LspTransport.writeMessage(bytes, it) }
        val input = ByteArrayInputStream(bytes.toByteArray())
        val read = generateSequence { LspTransport.readMessage(input) }.toList()
        assertEquals(messages, read)

        // Headers: case-insensitive, extra headers, bare LF terminator.
        val body = "{}"
        val raw = "content-length: ${body.length}\nX-Custom: yes\nContent-Type: application/vscode-jsonrpc; charset=utf-8\n\n$body"
        assertEquals(body, LspTransport.readMessage(ByteArrayInputStream(raw.toByteArray())))
        assertEquals(null, LspTransport.readMessage(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    public fun transportRejectsMalformedFraming() {
        fun fails(raw: ByteArray) {
            try {
                LspTransport.readMessage(ByteArrayInputStream(raw))
                fail("expected LspTransportException for ${raw.decodeToString()}")
            } catch (expected: LspTransportException) {
                assertTrue(expected.message?.isNotBlank() == true)
            }
        }
        fails("Content-Length: nope\r\n\r\n{}".toByteArray())
        fails("X-Only: 1\r\n\r\n{}".toByteArray())
        fails("Content-Length: 10\r\n\r\n{}".toByteArray())
        fails("Content-Length: ${LspTransport.MAX_MESSAGE_BYTES + 1}\r\n\r\n".toByteArray())
        fails("Content-Length: 1\r\nContent-Type: text/plain; charset=latin1\r\n\r\nx".toByteArray())
        fails(byteArrayOf(0x43, 0x6F, 0x6E)) // EOF inside headers
        // Invalid UTF-8 body.
        val header = "Content-Length: 2\r\n\r\n".toByteArray()
        fails(header + byteArrayOf(0xC3.toByte(), 0x28))
    }

    @Test
    public fun stdioLoopRunsFullSession() {
        val session = initializedSession()
        assertTrue(session.isInitialized)
        val input = ByteArrayOutputStream()
        listOf(
            request(1, "initialize"),
            notification("initialized"),
            notification(
                "textDocument/didOpen",
                jsonObj(
                    "textDocument" to
                        jsonObj(
                            "uri" to JsonValue.Str(uri),
                            "languageId" to JsonValue.Str("rotlang"),
                            "version" to JsonValue.Num(1),
                            "text" to JsonValue.Str("fun main() { print(1) }\n"),
                        ),
                ),
            ),
            request(2, "shutdown"),
            notification("exit"),
        ).forEach { LspTransport.writeMessage(input, it) }
        val output = ByteArrayOutputStream()
        val logs = mutableListOf<String>()
        val exitCode =
            LspStdio.run(ByteArrayInputStream(input.toByteArray()), output) { logs += it }
        assertEquals(0, exitCode)
        val reader = ByteArrayInputStream(output.toByteArray())
        val messages = generateSequence { LspTransport.readMessage(reader) }.map { parse(it) }.toList()
        assertEquals(3, messages.size, "initialize result, publishDiagnostics, shutdown result: $messages")
        assertEquals("textDocument/publishDiagnostics", messages[1].member("method")?.asString())
        assertFalse(logs.isEmpty())
    }

    @Test
    public fun cliLspCommandProcessesMessageLines() {
        val root = Files.createTempDirectory("ma3d-lsp-cli-test").toFile()
        val result =
            Ma3dCli.run(
                listOf("lsp"),
                root,
                stdin =
                    listOf(
                        request(1, "initialize"),
                        notification("initialized"),
                        request(2, "shutdown"),
                        notification("exit"),
                    ),
            )
        assertEquals(0, result.exitCode)
        assertEquals(2, result.lines.size)
        assertEquals(2, Ma3dCli.run(listOf("lsp", "--bogus"), root).exitCode)
        val help = Ma3dCli.run(listOf("help", "lsp"), root)
        assertEquals(0, help.exitCode)
        assertTrue(help.lines.any { "Language Server Protocol" in it })
    }
}

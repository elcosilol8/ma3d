package dev.ma3d.cli

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.stdlib.RotlangStdlib
import dev.ma3d.rotlang.vm.LspDiagnostic
import dev.ma3d.rotlang.vm.LspPosition
import dev.ma3d.rotlang.vm.RotlangLanguageServer

/**
 * One Rotlang language-server session: JSON-RPC 2.0 messages in,
 * JSON-RPC messages out, with the LSP lifecycle enforced around the
 * language model in rotlang-vm ([RotlangLanguageServer]).
 *
 * The model already answers hover/completion/definition/references/
 * rename/formatting/symbols/signature help/folding/semantic tokens;
 * this session adds what a real editor needs from the wire protocol
 * and the model deliberately does not own:
 *
 * - `initialize` capability negotiation (incremental sync, semantic
 *   token legend, inlay hints, pull diagnostics, `utf-16` positions),
 * - `textDocument/publishDiagnostics` after open/change/save, and an
 *   empty publish on close so editors clear stale squiggles,
 * - incremental `didChange` range edits applied to a document store,
 * - lifecycle rules: requests before `initialize` fail with -32002,
 *   requests after `shutdown` with -32600, `exit` ends the session
 *   with code 0 only when `shutdown` was received first (LSP spec),
 * - `$/cancelRequest` bookkeeping (-32800 for a cancelled id),
 * - `textDocument/diagnostic` + `workspace/diagnostic` pull model,
 *   `textDocument/inlayHint`, `textDocument/documentHighlight` and
 *   `textDocument/prepareRename`, which the model computes but its
 *   own dispatch does not expose,
 * - `workspace/executeCommand` for `ma3d.rotlang.formatDocument`
 *   (a server-to-client `workspace/applyEdit` request whose reply
 *   completes the command) and `ma3d.rotlang.checkDocument`.
 *
 * Everything is local: no network, no telemetry (ADR-0027). The log
 * sink receives human notes for stderr or a `--log-file`, never stdout,
 * which is the protocol channel.
 */
public class LspSession(
    private val server: RotlangLanguageServer = defaultServer(),
    private val log: (String) -> Unit = {},
) {
    private val store: LspDocumentStore = LspDocumentStore()
    private var initialized: Boolean = false
    private var shutdownReceived: Boolean = false
    private var nextServerRequestId: Long = 1
    private val cancelledIds: MutableSet<String> = mutableSetOf()
    private val pendingApplyEdit: MutableMap<String, JsonValue> = mutableMapOf()

    /** True once the client sent `exit`; the transport stops reading. */
    public var exitRequested: Boolean = false
        private set

    /** Process exit code for the session, per the LSP lifecycle rules. */
    public val exitCode: Int get() = if (shutdownReceived) 0 else 1

    public val isInitialized: Boolean get() = initialized

    public val openDocuments: List<String> get() = store.uris()

    /**
     * Handles one JSON-RPC message and returns every message to write
     * back, in order (responses and server notifications/requests).
     * Notifications usually produce zero or one publishDiagnostics.
     */
    public fun handle(message: String): List<String> {
        val parsed = JsonParser.parse(message)
        val root =
            when (parsed) {
                is JsonParser.Result.Failed ->
                    return listOf(errorResponse(JsonValue.Null, PARSE_ERROR, "Parse error: ${parsed.message}"))
                is JsonParser.Result.Ok -> parsed.value
            }
        if (root is JsonValue.Arr) {
            return listOf(errorResponse(JsonValue.Null, INVALID_REQUEST, "Batch requests are not part of LSP"))
        }
        val id = root.member("id")
        val method = root.member("method")?.asString()
        if (method == null) {
            // A response to one of our server-to-client requests.
            return handleClientResponse(root, id)
        }
        val params = root.member("params") ?: JsonValue.Null
        if (id != null && id.render() in cancelledIds) {
            cancelledIds.remove(id.render())
            return listOf(errorResponse(id, REQUEST_CANCELLED, "Request cancelled: $method"))
        }
        if (!initialized && method != "initialize" && method != "exit") {
            return if (id == null) {
                log("dropping notification before initialize: $method")
                emptyList()
            } else {
                listOf(errorResponse(id, SERVER_NOT_INITIALIZED, "Server not initialized"))
            }
        }
        if (shutdownReceived && method != "exit") {
            return if (id == null) {
                emptyList()
            } else {
                listOf(errorResponse(id, INVALID_REQUEST, "Server is shut down"))
            }
        }
        return dispatch(method, id, params, message)
    }

    private fun dispatch(
        method: String,
        id: JsonValue?,
        params: JsonValue,
        rawMessage: String,
    ): List<String> =
        dispatchLifecycle(method, id, params)
            ?: dispatchDocuments(method, id, params, rawMessage)
            ?: dispatchFeatures(method, id, params)
            ?: delegate(id, rawMessage, method)

    /** Lifecycle + sync methods; null when [method] is not one of them. */
    private fun dispatchLifecycle(
        method: String,
        id: JsonValue?,
        params: JsonValue,
    ): List<String>? =
        when (method) {
            "initialize" -> initialize(id, params)
            "initialized" -> emptyList()
            "shutdown" -> {
                shutdownReceived = true
                listOf(resultResponse(id ?: JsonValue.Null, JsonValue.Null))
            }
            "exit" -> {
                exitRequested = true
                emptyList()
            }
            "\$/cancelRequest" -> {
                params.member("id")?.let { cancelledIds += it.render() }
                emptyList()
            }
            "\$/setTrace", "workspace/didChangeConfiguration", "workspace/didChangeWatchedFiles",
            "workspace/didChangeWorkspaceFolders", "textDocument/didSave",
            -> didSaveOrIgnore(method, params)
            "textDocument/didOpen" -> didOpen(params)
            "textDocument/didChange" -> didChange(params)
            "textDocument/didClose" -> didClose(params)
            else -> null
        }

    /** Diagnostics and model-backed queries; null when not handled. */
    private fun dispatchDocuments(
        method: String,
        id: JsonValue?,
        params: JsonValue,
        rawMessage: String,
    ): List<String>? =
        when (method) {
            "textDocument/diagnostic" -> documentDiagnostic(id, params)
            "workspace/diagnostic" -> workspaceDiagnostic(id)
            "textDocument/inlayHint" -> inlayHints(id, params)
            "textDocument/documentHighlight" -> documentHighlights(id, params)
            "textDocument/prepareRename" -> prepareRename(id, params)
            "textDocument/rangeFormatting" -> delegateAs(id, rawMessage, "textDocument/formatting")
            "completionItem/resolve" -> listOf(resultResponse(id ?: JsonValue.Null, params))
            "textDocument/codeAction" -> codeActions(id, params)
            "workspace/executeCommand" -> executeCommand(id, params)
            else -> null
        }

    /** Text-derived features (LspFeatures); null when not handled. */
    private fun dispatchFeatures(
        method: String,
        id: JsonValue?,
        params: JsonValue,
    ): List<String>? =
        when (method) {
            "textDocument/prepareCallHierarchy" -> prepareCallHierarchy(id, params)
            "callHierarchy/incomingCalls" -> incomingCalls(id, params)
            "callHierarchy/outgoingCalls" -> outgoingCalls(id, params)
            "textDocument/documentLink" -> documentLinks(id, params)
            "textDocument/selectionRange" -> selectionRanges(id, params)
            "textDocument/codeLens" -> codeLenses(id, params)
            "workspace/symbol" -> workspaceSymbols(id, params)
            else -> null
        }

    // -- lifecycle -----------------------------------------------------------

    private fun initialize(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        if (initialized) {
            return listOf(errorResponse(id ?: JsonValue.Null, INVALID_REQUEST, "Already initialized"))
        }
        initialized = true
        val offered =
            params
                .member("capabilities")
                ?.member("general")
                ?.member("positionEncodings")
                ?.asArray()
                ?.mapNotNull { it.asString() }
                .orEmpty()
        if (offered.isNotEmpty() && "utf-16" !in offered) {
            // Honest limit (ADR-0042): positions are UTF-16 code units,
            // which is Kotlin String indexing. Every mainstream editor
            // offers utf-16; a utf-8-only client gets utf-16 declared
            // back and must not send offsets we would misread.
            log("client offered positionEncodings=$offered; rotlang-lsp speaks utf-16 only")
        }
        val clientName = params.member("clientInfo")?.member("name")?.asString()
        log("initialize from ${clientName ?: "unknown client"}")
        return listOf(resultResponse(id ?: JsonValue.Null, initializeResult()))
    }

    private fun initializeResult(): JsonValue =
        jsonObj(
            "capabilities" to capabilities(),
            "serverInfo" to
                jsonObj(
                    "name" to JsonValue.Str(SERVER_NAME),
                    "version" to JsonValue.Str(Toolchain.VERSION),
                ),
        )

    private fun capabilities(): JsonValue =
        jsonObj(
            "positionEncoding" to JsonValue.Str("utf-16"),
            "textDocumentSync" to
                jsonObj(
                    "openClose" to JsonValue.Bool(true),
                    // 2 = Incremental: ranged didChange edits.
                    "change" to JsonValue.Num(2),
                    "save" to jsonObj("includeText" to JsonValue.Bool(false)),
                ),
            "documentSymbolProvider" to JsonValue.Bool(true),
            "workspaceSymbolProvider" to JsonValue.Bool(true),
            "hoverProvider" to JsonValue.Bool(true),
            "definitionProvider" to JsonValue.Bool(true),
            "referencesProvider" to JsonValue.Bool(true),
            "documentHighlightProvider" to JsonValue.Bool(true),
            "renameProvider" to jsonObj("prepareProvider" to JsonValue.Bool(true)),
            "completionProvider" to
                jsonObj(
                    "triggerCharacters" to jsonStrings(listOf(".")),
                    "resolveProvider" to JsonValue.Bool(true),
                ),
            "signatureHelpProvider" to
                jsonObj("triggerCharacters" to jsonStrings(listOf("(", ","))),
            "documentFormattingProvider" to JsonValue.Bool(true),
            "documentRangeFormattingProvider" to JsonValue.Bool(true),
            "foldingRangeProvider" to JsonValue.Bool(true),
            "inlayHintProvider" to JsonValue.Bool(true),
            "codeLensProvider" to jsonObj("resolveProvider" to JsonValue.Bool(false)),
            "callHierarchyProvider" to JsonValue.Bool(true),
            "documentLinkProvider" to jsonObj("resolveProvider" to JsonValue.Bool(false)),
            "selectionRangeProvider" to JsonValue.Bool(true),
            "codeActionProvider" to
                jsonObj("codeActionKinds" to jsonStrings(listOf("quickfix", "source.format"))),
            "diagnosticProvider" to
                jsonObj(
                    "identifier" to JsonValue.Str("rotlang"),
                    "interFileDependencies" to JsonValue.Bool(false),
                    "workspaceDiagnostics" to JsonValue.Bool(true),
                ),
            "semanticTokensProvider" to
                jsonObj(
                    "legend" to
                        jsonObj(
                            "tokenTypes" to jsonStrings(SEMANTIC_TOKEN_TYPES),
                            "tokenModifiers" to JsonValue.Arr(emptyList()),
                        ),
                    "full" to JsonValue.Bool(true),
                ),
            "executeCommandProvider" to
                jsonObj("commands" to jsonStrings(listOf(FORMAT_COMMAND, CHECK_COMMAND))),
            "workspace" to
                jsonObj(
                    "workspaceFolders" to
                        jsonObj(
                            "supported" to JsonValue.Bool(true),
                            "changeNotifications" to JsonValue.Bool(true),
                        ),
                ),
        )

    // -- document sync ---------------------------------------------------------

    private fun didOpen(params: JsonValue): List<String> {
        val document = params.member("textDocument") ?: return emptyList()
        val uri = document.member("uri")?.asString() ?: return emptyList()
        val text = document.member("text")?.asString() ?: return emptyList()
        val version = document.member("version")?.asInt() ?: 1
        val languageId = document.member("languageId")?.asString() ?: "rotlang"
        store.open(uri, languageId, version, text)
        server.didOpen(uri, text, version)
        return listOf(publishDiagnostics(uri, version))
    }

    private fun didChange(params: JsonValue): List<String> {
        val document = params.member("textDocument") ?: return emptyList()
        val uri = document.member("uri")?.asString() ?: return emptyList()
        val version = document.member("version")?.asInt() ?: 1
        val changes =
            params.member("contentChanges")?.asArray().orEmpty().mapNotNull { change ->
                val text = change.member("text")?.asString() ?: return@mapNotNull null
                LspDocumentStore.Change(range = change.member("range")?.let { LspJson.parseRange(it) }, text = text)
            }
        val updated = store.applyChanges(uri, version, changes)
        if (updated == null) {
            log("didChange for unopened or invalid range document: $uri")
            return emptyList()
        }
        server.didChange(uri, updated.text, version)
        return listOf(publishDiagnostics(uri, version))
    }

    private fun didClose(params: JsonValue): List<String> {
        val uri = params.member("textDocument")?.member("uri")?.asString() ?: return emptyList()
        store.close(uri)
        server.didClose(uri)
        // Empty publish clears the editor's squiggles for the closed file.
        return listOf(publishDiagnostics(uri, version = null, diagnostics = emptyList()))
    }

    private fun didSaveOrIgnore(
        method: String,
        params: JsonValue,
    ): List<String> {
        if (method != "textDocument/didSave") return emptyList()
        val uri = params.member("textDocument")?.member("uri")?.asString() ?: return emptyList()
        val savedText = params.member("text")?.asString()
        val current = store.get(uri) ?: return emptyList()
        if (savedText != null && savedText != current.text) {
            store.replace(uri, current.version, savedText)
            server.didChange(uri, savedText, current.version)
        }
        return listOf(publishDiagnostics(uri, current.version))
    }

    private fun publishDiagnostics(
        uri: String,
        version: Int?,
        diagnostics: List<LspDiagnostic> = server.diagnostics(uri),
    ): String =
        jsonObj(
            "jsonrpc" to JsonValue.Str("2.0"),
            "method" to JsonValue.Str("textDocument/publishDiagnostics"),
            "params" to
                jsonObj(
                    "uri" to JsonValue.Str(uri),
                    "version" to (version?.let { JsonValue.Num(it.toLong()) } ?: JsonValue.Null),
                    "diagnostics" to JsonValue.Arr(diagnostics.map { LspJson.diagnosticJson(it) }),
                ),
        ).render()

    // -- pull diagnostics, hints, highlights, rename ---------------------------

    private fun documentDiagnostic(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val uri =
            params.member("textDocument")?.member("uri")?.asString()
                ?: return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "Missing textDocument.uri"))
        val items = server.diagnostics(uri).map { LspJson.diagnosticJson(it) }
        return listOf(
            resultResponse(
                id ?: JsonValue.Null,
                jsonObj("kind" to JsonValue.Str("full"), "items" to JsonValue.Arr(items)),
            ),
        )
    }

    private fun workspaceDiagnostic(id: JsonValue?): List<String> {
        val items =
            store.uris().map { uri ->
                jsonObj(
                    "uri" to JsonValue.Str(uri),
                    "kind" to JsonValue.Str("full"),
                    "version" to JsonValue.Num((store.get(uri)?.version ?: 1).toLong()),
                    "items" to JsonValue.Arr(server.diagnostics(uri).map { LspJson.diagnosticJson(it) }),
                )
            }
        return listOf(resultResponse(id ?: JsonValue.Null, jsonObj("items" to JsonValue.Arr(items))))
    }

    private fun inlayHints(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val uri =
            params.member("textDocument")?.member("uri")?.asString()
                ?: return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "Missing textDocument.uri"))
        val range = params.member("range")?.let { LspJson.parseRange(it) }
        val hints =
            server
                .inlayHints(uri)
                .filter { (position, _) -> range == null || LspJson.positionInRange(position, range) }
                .map { (position, label) ->
                    jsonObj(
                        "position" to LspJson.positionJson(position),
                        "label" to JsonValue.Str(label),
                        // 1 = Type.
                        "kind" to JsonValue.Num(1),
                        "paddingLeft" to JsonValue.Bool(true),
                    )
                }
        return listOf(resultResponse(id ?: JsonValue.Null, JsonValue.Arr(hints)))
    }

    /** Code lenses (references/run/test) from the wave-6 semantic model. */
    private fun codeLenses(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val uri =
            params.member("textDocument")?.member("uri")?.asString()
                ?: return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "Missing textDocument.uri"))
        val text = store.get(uri)?.text ?: return listOf(resultResponse(id ?: JsonValue.Null, JsonValue.Arr(emptyList())))
        val lenses =
            CodeLenses.lenses(text).map { lens ->
                jsonObj(
                    "range" to sourceRangeJson(lens.range),
                    "command" to
                        jsonObj(
                            "title" to JsonValue.Str(lens.title),
                            "command" to JsonValue.Str(lens.command),
                            "arguments" to jsonStrings(lens.arguments),
                        ),
                )
            }
        return listOf(resultResponse(id ?: JsonValue.Null, JsonValue.Arr(lenses)))
    }

    /** Fuzzy workspace symbol search over open documents (wave-6 model). */
    private fun workspaceSymbols(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val query = params.member("query")?.asString() ?: ""
        val files = store.uris().mapNotNull { uri -> store.get(uri)?.text?.let { uri to it } }.toMap()
        val symbols =
            WorkspaceSymbols.search(files, query).map { symbol ->
                val entries =
                    mutableListOf(
                        "name" to JsonValue.Str(symbol.name),
                        "kind" to JsonValue.Num(symbolKindNumber(symbol.kind).toLong()),
                        "location" to
                            jsonObj(
                                "uri" to JsonValue.Str(symbol.uri),
                                "range" to sourceRangeJson(symbol.range),
                            ),
                    )
                symbol.containerName?.let { entries += "containerName" to JsonValue.Str(it) }
                JsonValue.Obj(entries)
            }
        return listOf(resultResponse(id ?: JsonValue.Null, JsonValue.Arr(symbols)))
    }

    private fun sourceRangeJson(range: SourceRange): JsonValue =
        jsonObj(
            "start" to
                jsonObj(
                    "line" to JsonValue.Num(range.start.line.toLong()),
                    "character" to JsonValue.Num(range.start.character.toLong()),
                ),
            "end" to
                jsonObj(
                    "line" to JsonValue.Num(range.end.line.toLong()),
                    "character" to JsonValue.Num(range.end.character.toLong()),
                ),
        )

    private fun symbolKindNumber(kind: String): Int =
        when (kind) {
            "class" -> 5
            "interface" -> 11
            "object" -> 19
            "enum" -> 10
            "function" -> 12
            else -> 13
        }

    private fun documentHighlights(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val uri =
            params.member("textDocument")?.member("uri")?.asString()
                ?: return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "Missing textDocument.uri"))
        val position = params.member("position")?.let { LspJson.parsePosition(it) } ?: LspPosition(0, 0)
        val highlights =
            server.documentHighlights(uri, position).map { range ->
                // 1 = Text occurrence.
                jsonObj("range" to LspJson.rangeJson(range), "kind" to JsonValue.Num(1))
            }
        return listOf(resultResponse(id ?: JsonValue.Null, JsonValue.Arr(highlights)))
    }

    private fun prepareRename(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val uri =
            params.member("textDocument")?.member("uri")?.asString()
                ?: return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "Missing textDocument.uri"))
        val position = params.member("position")?.let { LspJson.parsePosition(it) } ?: LspPosition(0, 0)
        val text = store.get(uri)?.text
        val word = text?.let { LspDocumentStore.wordAt(it, position) }
        val result =
            if (word == null || word.first in ROTLANG_KEYWORDS) {
                JsonValue.Null
            } else {
                jsonObj(
                    "range" to LspJson.rangeJson(word.second),
                    "placeholder" to JsonValue.Str(word.first),
                )
            }
        return listOf(resultResponse(id ?: JsonValue.Null, result))
    }

    private fun codeActions(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val uri =
            params.member("textDocument")?.member("uri")?.asString()
                ?: return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "Missing textDocument.uri"))
        val edits = server.formatting(uri)
        val actions = mutableListOf<JsonValue>()
        if (edits.isNotEmpty()) {
            actions +=
                jsonObj(
                    "title" to JsonValue.Str("Format document (Rotlang)"),
                    "kind" to JsonValue.Str("source.format"),
                    "edit" to LspJson.workspaceEditJson(uri, edits.map { it.range to it.newText }),
                )
            val contextDiagnostics =
                params
                    .member("context")
                    ?.member("diagnostics")
                    ?.asArray()
                    .orEmpty()
            if (contextDiagnostics.isNotEmpty()) {
                actions +=
                    jsonObj(
                        "title" to JsonValue.Str("Format document to fix style diagnostics"),
                        "kind" to JsonValue.Str("quickfix"),
                        "diagnostics" to JsonValue.Arr(contextDiagnostics),
                        "edit" to LspJson.workspaceEditJson(uri, edits.map { it.range to it.newText }),
                    )
            }
        }
        return listOf(resultResponse(id ?: JsonValue.Null, JsonValue.Arr(actions)))
    }

    // -- call hierarchy, document links, selection ranges ----------------------

    private fun openTexts(): Map<String, String> = store.uris().mapNotNull { uri -> store.get(uri)?.let { uri to it.text } }.toMap()

    private fun callHierarchyItem(decl: LspFeatures.FunctionDecl): JsonValue =
        jsonObj(
            "name" to JsonValue.Str(decl.name),
            // 12 = Function.
            "kind" to JsonValue.Num(12),
            "uri" to JsonValue.Str(decl.uri),
            "range" to LspJson.rangeJson(decl.range),
            "selectionRange" to LspJson.rangeJson(decl.selectionRange),
            "data" to
                jsonObj(
                    "name" to JsonValue.Str(decl.name),
                    "uri" to JsonValue.Str(decl.uri),
                ),
        )

    private fun prepareCallHierarchy(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val uri =
            params.member("textDocument")?.member("uri")?.asString()
                ?: return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "Missing textDocument.uri"))
        val position = params.member("position")?.let { LspJson.parsePosition(it) } ?: LspPosition(0, 0)
        val text = store.get(uri)?.text
        val word = text?.let { LspDocumentStore.wordAt(it, position) }?.first
        val decl = word?.let { LspFeatures.declarationOf(it, openTexts()) }
        val result =
            if (decl == null) {
                JsonValue.Null
            } else {
                JsonValue.Arr(listOf(callHierarchyItem(decl)))
            }
        return listOf(resultResponse(id ?: JsonValue.Null, result))
    }

    private fun hierarchyItemName(params: JsonValue): String? =
        params
            .member("item")
            ?.member("data")
            ?.member("name")
            ?.asString()
            ?: params.member("item")?.member("name")?.asString()

    private fun incomingCalls(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val name =
            hierarchyItemName(params)
                ?: return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "Missing call hierarchy item"))
        val documents = openTexts()
        val grouped = LspFeatures.callSitesOf(name, documents).groupBy { it.caller }
        val result =
            grouped.entries.map { (caller, sites) ->
                val from =
                    caller?.let { callHierarchyItem(it) }
                        ?: jsonObj(
                            "name" to JsonValue.Str("<top level>"),
                            "kind" to JsonValue.Num(12),
                            "uri" to JsonValue.Str(sites.first().uri),
                            "range" to LspJson.rangeJson(sites.first().range),
                            "selectionRange" to LspJson.rangeJson(sites.first().range),
                        )
                jsonObj(
                    "from" to from,
                    "fromRanges" to JsonValue.Arr(sites.map { LspJson.rangeJson(it.range) }),
                )
            }
        return listOf(resultResponse(id ?: JsonValue.Null, JsonValue.Arr(result)))
    }

    private fun outgoingCalls(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val name =
            hierarchyItemName(params)
                ?: return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "Missing call hierarchy item"))
        val documents = openTexts()
        val decl = LspFeatures.declarationOf(name, documents)
        val result =
            decl
                ?.let { function ->
                    LspFeatures.calleesOf(function, documents).map { (callee, ranges) ->
                        jsonObj(
                            "to" to callHierarchyItem(callee),
                            "fromRanges" to JsonValue.Arr(ranges.map { LspJson.rangeJson(it) }),
                        )
                    }
                }.orEmpty()
        return listOf(resultResponse(id ?: JsonValue.Null, JsonValue.Arr(result)))
    }

    private fun documentLinks(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val uri =
            params.member("textDocument")?.member("uri")?.asString()
                ?: return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "Missing textDocument.uri"))
        val text = store.get(uri)?.text.orEmpty()
        val links =
            LspFeatures.documentLinks(uri, text).map { link ->
                jsonObj(
                    "range" to LspJson.rangeJson(link.range),
                    "target" to JsonValue.Str(link.target),
                    "tooltip" to JsonValue.Str(link.tooltip),
                )
            }
        return listOf(resultResponse(id ?: JsonValue.Null, JsonValue.Arr(links)))
    }

    private fun selectionRanges(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val uri =
            params.member("textDocument")?.member("uri")?.asString()
                ?: return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "Missing textDocument.uri"))
        val text = store.get(uri)?.text.orEmpty()
        val positions =
            params
                .member("positions")
                ?.asArray()
                .orEmpty()
                .map { LspJson.parsePosition(it) }
        val result =
            positions.map { position ->
                val ranges = LspFeatures.selectionRanges(text, position)
                // Build the nested parent chain innermost-first.
                var node: JsonValue = JsonValue.Null
                for (range in ranges.asReversed()) {
                    node =
                        if (node == JsonValue.Null) {
                            jsonObj("range" to LspJson.rangeJson(range))
                        } else {
                            jsonObj("range" to LspJson.rangeJson(range), "parent" to node)
                        }
                }
                node
            }
        return listOf(resultResponse(id ?: JsonValue.Null, JsonValue.Arr(result)))
    }

    // -- commands --------------------------------------------------------------

    private fun executeCommand(
        id: JsonValue?,
        params: JsonValue,
    ): List<String> {
        val command = params.member("command")?.asString()
        val uri =
            params
                .member("arguments")
                ?.asArray()
                ?.firstOrNull()
                ?.asString()
        return when (command) {
            CHECK_COMMAND -> {
                if (uri == null) {
                    listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "$CHECK_COMMAND needs a document uri"))
                } else {
                    val diagnostics = server.diagnostics(uri)
                    listOf(
                        resultResponse(
                            id ?: JsonValue.Null,
                            jsonObj(
                                "uri" to JsonValue.Str(uri),
                                "errors" to JsonValue.Num(diagnostics.count { it.severity == 1 }.toLong()),
                                "warnings" to JsonValue.Num(diagnostics.count { it.severity == 2 }.toLong()),
                                "diagnostics" to JsonValue.Arr(diagnostics.map { LspJson.diagnosticJson(it) }),
                            ),
                        ),
                    )
                }
            }
            FORMAT_COMMAND -> formatCommand(id, uri)
            else ->
                listOf(
                    errorResponse(
                        id ?: JsonValue.Null,
                        METHOD_NOT_FOUND,
                        "Unknown command: $command (available: $FORMAT_COMMAND, $CHECK_COMMAND)",
                    ),
                )
        }
    }

    private fun formatCommand(
        id: JsonValue?,
        uri: String?,
    ): List<String> {
        if (uri == null) {
            return listOf(errorResponse(id ?: JsonValue.Null, INVALID_PARAMS, "$FORMAT_COMMAND needs a document uri"))
        }
        val edits = server.formatting(uri)
        if (edits.isEmpty()) {
            return listOf(
                resultResponse(
                    id ?: JsonValue.Null,
                    jsonObj("uri" to JsonValue.Str(uri), "applied" to JsonValue.Bool(false)),
                ),
            )
        }
        // Ask the client to apply the edit; the command's own response
        // is deferred until the client answers the applyEdit request.
        val serverRequestId = "ma3d-apply-edit-${nextServerRequestId++}"
        pendingApplyEdit[serverRequestId] = id ?: JsonValue.Null
        val request =
            jsonObj(
                "jsonrpc" to JsonValue.Str("2.0"),
                "id" to JsonValue.Str(serverRequestId),
                "method" to JsonValue.Str("workspace/applyEdit"),
                "params" to
                    jsonObj(
                        "label" to JsonValue.Str("Format document (Rotlang)"),
                        "edit" to LspJson.workspaceEditJson(uri, edits.map { it.range to it.newText }),
                    ),
            ).render()
        return listOf(request)
    }

    private fun handleClientResponse(
        root: JsonValue,
        id: JsonValue?,
    ): List<String> {
        val key = id?.asString() ?: return emptyList()
        val commandId = pendingApplyEdit.remove(key) ?: return emptyList()
        val applied = root.member("result")?.member("applied")?.asBoolean() ?: false
        val failure = root.member("error")?.member("message")?.asString()
        return if (failure != null) {
            listOf(errorResponse(commandId, INTERNAL_ERROR, "applyEdit failed: $failure"))
        } else {
            listOf(resultResponse(commandId, jsonObj("applied" to JsonValue.Bool(applied))))
        }
    }

    // -- delegation to the rotlang-vm model -------------------------------------

    private fun delegate(
        id: JsonValue?,
        rawMessage: String,
        method: String,
    ): List<String> {
        val response = server.handleJsonRpc(rawMessage)
        return when {
            response != null -> listOf(response)
            id != null ->
                listOf(errorResponse(id, METHOD_NOT_FOUND, "Method not found: $method"))
            else -> emptyList()
        }
    }

    /** Range formatting reuses whole-document formatting (documented limit). */
    private fun delegateAs(
        id: JsonValue?,
        rawMessage: String,
        method: String,
    ): List<String> {
        val rewritten = rawMessage.replaceFirst("textDocument/rangeFormatting", method)
        return delegate(id, rewritten, method)
    }

    // -- JSON helpers ------------------------------------------------------------

    private fun resultResponse(
        id: JsonValue,
        result: JsonValue,
    ): String =
        jsonObj(
            "jsonrpc" to JsonValue.Str("2.0"),
            "id" to id,
            "result" to result,
        ).render()

    private fun errorResponse(
        id: JsonValue,
        code: Int,
        message: String,
    ): String =
        jsonObj(
            "jsonrpc" to JsonValue.Str("2.0"),
            "id" to id,
            "error" to
                jsonObj(
                    "code" to JsonValue.Num(code.toLong()),
                    "message" to JsonValue.Str(message),
                ),
        ).render()

    public companion object {
        public const val SERVER_NAME: String = "rotlang-lsp"
        public const val FORMAT_COMMAND: String = "ma3d.rotlang.formatDocument"
        public const val CHECK_COMMAND: String = "ma3d.rotlang.checkDocument"

        /** Legend order must match rotlang-vm's semantic token dispatch. */
        public val SEMANTIC_TOKEN_TYPES: List<String> =
            listOf("keyword", "number", "string", "function", "variable", "type", "operator")

        private const val PARSE_ERROR: Int = -32700
        private const val INVALID_REQUEST: Int = -32600
        private const val METHOD_NOT_FOUND: Int = -32601
        private const val INVALID_PARAMS: Int = -32602
        private const val INTERNAL_ERROR: Int = -32603
        private const val SERVER_NOT_INITIALIZED: Int = -32002
        private const val REQUEST_CANCELLED: Int = -32800

        private val ROTLANG_KEYWORDS: Set<String> =
            setOf(
                "val",
                "var",
                "fun",
                "data",
                "sealed",
                "enum",
                "object",
                "scene",
                "archetype",
                "if",
                "else",
                "while",
                "for",
                "in",
                "return",
                "break",
                "continue",
                "true",
                "false",
                "null",
                "try",
                "catch",
                "throw",
                "import",
                "match",
                "when",
                "is",
            )

        /** Session server with the full Rotlang standard library registered. */
        public fun defaultServer(): RotlangLanguageServer = RotlangLanguageServer(HostRegistry().also { RotlangStdlib.registerAll(it) })
    }
}

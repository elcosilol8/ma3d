package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotJson
import dev.ma3d.rotlang.RotValue

/**
 * Language-server models for Rotlang: documents, diagnostics, symbols,
 * definition/references/rename, hover, completion, signature help, semantic
 * tokens, folding ranges, formatting and a JSON-RPC dispatch layer that a
 * stdio/socket transport can drive. Positions follow LSP convention
 * (0-based line/character); internal spans are 1-based and converted here.
 */
public data class LspPosition(
    public val line: Int,
    public val character: Int,
)

public data class LspRange(
    public val start: LspPosition,
    public val end: LspPosition,
) {
    public companion object {
        public fun of(span: SourceSpan): LspRange =
            LspRange(
                LspPosition(span.line - 1, span.column - 1),
                LspPosition(span.line - 1, span.column - 1 + maxOf(span.length, 1)),
            )
    }
}

public data class LspDiagnostic(
    public val range: LspRange,
    public val severity: Int,
    public val message: String,
    public val source: String = "rotlang",
    public val code: String? = null,
)

public data class LspSymbol(
    public val name: String,
    public val kind: Int,
    public val range: LspRange,
    public val selectionRange: LspRange,
    public val detail: String = "",
    public val children: List<LspSymbol> = emptyList(),
)

public data class LspLocation(
    public val uri: String,
    public val range: LspRange,
)

public data class LspTextEdit(
    public val range: LspRange,
    public val newText: String,
)

public data class LspCompletionItem(
    public val label: String,
    public val kind: Int,
    public val detail: String = "",
    public val documentation: String = "",
    public val insertText: String = label,
)

public data class LspHover(
    public val contents: String,
    public val range: LspRange?,
)

public data class LspSignatureHelp(
    public val label: String,
    public val parameters: List<String>,
    public val activeParameter: Int,
)

/** A quick-fix the editor can apply: title plus the edits it makes. */
public data class LspCodeAction(
    public val title: String,
    public val kind: String,
    public val edits: List<LspTextEdit>,
    public val diagnosticMessage: String = "",
)

public data class LspSemanticToken(
    public val line: Int,
    public val character: Int,
    public val length: Int,
    public val tokenType: String,
)

public data class LspFoldingRange(
    public val startLine: Int,
    public val endLine: Int,
)

/** LSP SymbolKind / CompletionItemKind numbers used by this server. */
public object LspKinds {
    public const val FUNCTION: Int = 12
    public const val VARIABLE: Int = 13
    public const val CONSTANT: Int = 14
    public const val FIELD: Int = 8
    public const val KEYWORD_COMPLETION: Int = 14
    public const val FUNCTION_COMPLETION: Int = 3
    public const val VARIABLE_COMPLETION: Int = 6
    public const val FIELD_COMPLETION: Int = 5
    public const val SNIPPET_COMPLETION: Int = 15
}

/**
 * Stateful language server model over a set of open documents. All methods
 * are pure queries over the stored text plus the host registry snapshot.
 */
@Suppress("TooManyFunctions") // one cohesive language-server model
public class RotlangLanguageServer(
    private val host: HostRegistry = HostRegistry(),
    private val compileOptions: CompileOptions = CompileOptions(),
) {
    private data class Document(
        val text: String,
        val version: Int,
    )

    private val documents: MutableMap<String, Document> = mutableMapOf()

    public fun didOpen(
        uri: String,
        text: String,
        version: Int = 1,
    ) {
        documents[uri] = Document(text, version)
    }

    public fun didChange(
        uri: String,
        text: String,
        version: Int,
    ) {
        documents[uri] = Document(text, version)
    }

    public fun didClose(uri: String) {
        documents.remove(uri)
    }

    public fun documentText(uri: String): String? = documents[uri]?.text

    public fun openDocuments(): List<String> = documents.keys.sorted()

    private fun parse(uri: String): Program? {
        val text = documents[uri]?.text ?: return null
        parseText(text)?.let { return it }
        // Editors query mid-edit: `player.` and `player.heal(` do not
        // parse yet. Repair the obvious incompleteness (dangling dot,
        // unclosed delimiters) so member completion, hover and
        // signature help still resolve against declared types.
        return parseText(repairIncomplete(text))
    }

    private fun parseText(text: String): Program? {
        val lexed = Lexer(text).tokenize()
        if (lexed.errors.isNotEmpty()) return null
        return (Parser(lexed.tokens).parseProgram() as? ParseResult.Ok)?.program
    }

    /**
     * Parses only the text before [position], repaired: declarations
     * above the cursor resolve even when the call being typed
     * (`player.heal(`) makes the whole document unparseable.
     */
    private fun parseBefore(
        uri: String,
        position: LspPosition,
    ): Program? {
        val text = documents[uri]?.text ?: return null
        val offset = minOf(offsetOf(text, position), text.length)
        val prefix = text.substring(0, offset)
        return parseText(prefix) ?: parseText(repairIncomplete(prefix))
    }

    private fun repairIncomplete(text: String): String {
        var repaired =
            Regex("""(?<![0-9])\.(?![A-Za-z_0-9])""").replace(text, ".length")
        val stack = mutableListOf<Char>()
        var inString = false
        var escaped = false
        for (char in repaired) {
            when {
                escaped -> escaped = false
                char == '\\' && inString -> escaped = true
                char == '"' -> inString = !inString
                inString -> Unit
                char == '(' || char == '{' || char == '[' -> stack += char
                char == ')' || char == '}' || char == ']' -> {
                    if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex)
                }
            }
        }
        if (inString) repaired += "\""
        for (open in stack.asReversed()) {
            repaired +=
                when (open) {
                    '(' -> ")"
                    '{' -> "}"
                    else -> "]"
                }
        }
        return repaired
    }

    /** Compile diagnostics (errors) plus checker warnings for [uri]. */
    public fun diagnostics(uri: String): List<LspDiagnostic> {
        val text = documents[uri]?.text ?: return emptyList()
        return when (val result = Rotlang.compile(text, host, compileOptions)) {
            is CompileResult.Ok ->
                result.warnings.map { warning ->
                    LspDiagnostic(
                        range =
                            warning.span?.let { LspRange.of(it) }
                                ?: LspRange(LspPosition(0, 0), LspPosition(0, 1)),
                        severity = 2,
                        message = warning.message,
                        code = "warning",
                    )
                }
            is CompileResult.Failed ->
                result.errors.map { error ->
                    LspDiagnostic(
                        range =
                            error.span?.let { LspRange.of(it) }
                                ?: LspRange(LspPosition(0, 0), LspPosition(0, 1)),
                        severity = 1,
                        message = error.message,
                        code = error.kind.name.lowercase(),
                    )
                }
        }
    }

    private data class Declaration(
        val name: String,
        val kind: String,
        val span: SourceSpan,
        val detail: String,
        val container: String? = null,
    )

    @Suppress("CyclomaticComplexMethod") // exhaustive declaration-kind dispatch
    private fun declarations(program: Program): List<Declaration> {
        val result = mutableListOf<Declaration>()
        for (function in program.functions) {
            val params =
                function.parameters.joinToString(", ") { parameter ->
                    parameter.name + ": " + (parameter.richType?.render() ?: "Any")
                }
            val typeParams =
                if (function.typeParameters.isEmpty()) {
                    ""
                } else {
                    "<${function.typeParameters.joinToString(", ")}>"
                }
            result +=
                Declaration(
                    function.name,
                    "function",
                    function.span,
                    "fun ${function.receiverType?.let { "$it." } ?: ""}" +
                        "${function.name}$typeParams($params): " +
                        (function.richReturnType?.render() ?: "Any"),
                )
            for (parameter in function.parameters) {
                result +=
                    Declaration(
                        parameter.name,
                        "parameter",
                        parameter.span,
                        "parameter ${parameter.name}: ${parameter.richType?.render() ?: "Any"}",
                        container = function.name,
                    )
            }
            collectLocalDeclarations(function.body, function.name, result)
        }
        for (decl in program.types) {
            val kindLabel =
                when (decl.kind) {
                    TypeDeclKind.DATA_CLASS -> "data class"
                    TypeDeclKind.SEALED_CLASS -> "sealed class"
                    TypeDeclKind.SEALED_INTERFACE -> "sealed interface"
                    TypeDeclKind.ENUM_CLASS -> "enum class"
                    TypeDeclKind.OBJECT -> "object"
                    TypeDeclKind.SCENE -> "scene"
                    TypeDeclKind.ARCHETYPE -> "archetype"
                }
            result +=
                Declaration(
                    decl.name,
                    "class",
                    decl.span,
                    "$kindLabel ${decl.name}",
                )
            for (field in decl.fields) {
                result +=
                    Declaration(
                        field.name,
                        "field",
                        field.span,
                        "${if (field.mutable) "var" else "val"} ${field.name}: " +
                            (field.richType?.render() ?: "Any"),
                        container = decl.name,
                    )
            }
            for (entry in decl.enumEntries) {
                result +=
                    Declaration(entry, "enumMember", decl.span, "${decl.name}.$entry", decl.name)
            }
        }
        for (statement in program.body) {
            if (statement is Stmt.Declare) {
                result +=
                    Declaration(
                        statement.name,
                        if (statement.mutable) "variable" else "constant",
                        statement.span,
                        "${if (statement.mutable) "var" else "val"} ${statement.name}: " +
                            (statement.richType?.render() ?: "Any"),
                    )
            }
        }
        collectLocalDeclarations(program.body, null, result)
        return result
    }

    private fun collectLocalDeclarations(
        statements: List<Stmt>,
        container: String?,
        into: MutableList<Declaration>,
    ) {
        for (statement in statements) {
            when (statement) {
                is Stmt.Declare ->
                    if (container != null) {
                        into +=
                            Declaration(
                                statement.name,
                                if (statement.mutable) "variable" else "constant",
                                statement.span,
                                "${if (statement.mutable) "var" else "val"} ${statement.name}: " +
                                    (statement.richType?.render() ?: "Any"),
                                container,
                            )
                    }
                is Stmt.If -> {
                    collectLocalDeclarations(statement.thenBody, container, into)
                    collectLocalDeclarations(statement.elseBody, container, into)
                }
                is Stmt.While -> collectLocalDeclarations(statement.body, container, into)
                is Stmt.DoWhile -> collectLocalDeclarations(statement.body, container, into)
                is Stmt.For -> {
                    into +=
                        Declaration(
                            statement.name,
                            "variable",
                            statement.span,
                            "for ${statement.name}",
                            container,
                        )
                    collectLocalDeclarations(statement.body, container, into)
                }
                is Stmt.Block -> collectLocalDeclarations(statement.body, container, into)
                is Stmt.TryCatch -> {
                    collectLocalDeclarations(statement.body, container, into)
                    statement.catchName?.let {
                        into += Declaration(it, "variable", statement.span, "catch $it", container)
                    }
                    collectLocalDeclarations(statement.catchBody, container, into)
                }
                is Stmt.Match ->
                    statement.branches.forEach { branch ->
                        (branch.pattern as? Pattern.Binding)?.let { binding ->
                            into +=
                                Declaration(
                                    binding.name,
                                    "variable",
                                    binding.span,
                                    "when ${binding.name}",
                                    container,
                                )
                        }
                        collectLocalDeclarations(branch.body, container, into)
                    }
                else -> Unit
            }
            // Lambda parameters inside expressions.
            val holder = Program(emptyList(), listOf(statement))
            AstWalk.forEachExpr(holder) { expr ->
                if (expr is Expr.Lambda) {
                    for (parameter in expr.parameters) {
                        into +=
                            Declaration(
                                parameter.name,
                                "parameter",
                                parameter.span,
                                "parameter ${parameter.name}: " +
                                    (parameter.richType?.render() ?: "Any"),
                                container,
                            )
                    }
                    collectLocalDeclarations(expr.body, container, into)
                }
            }
        }
    }

    public fun documentSymbols(uri: String): List<LspSymbol> {
        val program = parse(uri) ?: return emptyList()
        val declarations = declarations(program)
        val topLevel = declarations.filter { it.container == null }
        return topLevel.map { declaration ->
            val children =
                declarations
                    .filter { it.container == declaration.name }
                    .map { child ->
                        LspSymbol(
                            name = child.name,
                            kind = kindOf(child.kind),
                            range = LspRange.of(child.span),
                            selectionRange = LspRange.of(child.span),
                            detail = child.detail,
                        )
                    }
            LspSymbol(
                name = declaration.name,
                kind = kindOf(declaration.kind),
                range = LspRange.of(declaration.span),
                selectionRange = LspRange.of(declaration.span),
                detail = declaration.detail,
                children = children,
            )
        }
    }

    private fun kindOf(kind: String): Int =
        when (kind) {
            "function" -> LspKinds.FUNCTION
            "constant" -> LspKinds.CONSTANT
            else -> LspKinds.VARIABLE
        }

    public fun workspaceSymbols(query: String): List<Pair<String, LspSymbol>> {
        val result = mutableListOf<Pair<String, LspSymbol>>()
        for (uri in documents.keys.sorted()) {
            for (symbol in documentSymbols(uri)) {
                if (query.isEmpty() || symbol.name.contains(query, ignoreCase = true)) {
                    result += uri to symbol
                }
                for (child in symbol.children) {
                    if (query.isEmpty() || child.name.contains(query, ignoreCase = true)) {
                        result += uri to child
                    }
                }
            }
        }
        return result
    }

    /** Identifier token at [position], with its text. */
    private fun identifierAt(
        uri: String,
        position: LspPosition,
    ): Token? {
        val text = documents[uri]?.text ?: return null
        val tokens = Lexer(text).tokenize().tokens
        return tokens.firstOrNull { token ->
            token.kind == TokenKind.IDENT &&
                token.span.line - 1 == position.line &&
                position.character >= token.span.column - 1 &&
                position.character < token.span.column - 1 + token.lexeme.length
        }
    }

    public fun definition(
        uri: String,
        position: LspPosition,
    ): LspLocation? {
        val token = identifierAt(uri, position) ?: return null
        val program = parse(uri) ?: return null
        // Member definition: `player.hp` jumps to Player's field even
        // when another type declares a same-named field closer by.
        val lineText =
            documents[uri]?.text?.lines()?.getOrNull(position.line) ?: ""
        val beforeToken =
            lineText.substring(0, minOf(token.span.column - 1, lineText.length))
        val receiver =
            Regex("""([A-Za-z_][A-Za-z0-9_]*)\??\.$""")
                .find(beforeToken.trimEnd())
                ?.groupValues
                ?.get(1)
        val receiverType =
            receiver?.let { name ->
                program.types.firstOrNull { it.name == name }?.name
                    ?: variableTypeNames(program)[name]
            }
        val candidates =
            declarations(program).filter { it.name == token.lexeme }
        val declaration =
            candidates.firstOrNull { it.container == receiverType }
                ?: candidates.minByOrNull {
                    kotlin.math.abs(it.span.offset - token.span.offset)
                }
                ?: return null
        return LspLocation(uri, LspRange.of(declaration.span))
    }

    /** All occurrences of the identifier at [position] in this document. */
    public fun references(
        uri: String,
        position: LspPosition,
        includeDeclaration: Boolean = true,
    ): List<LspLocation> {
        val token = identifierAt(uri, position) ?: return emptyList()
        val program = parse(uri) ?: return emptyList()
        val occurrences =
            AstWalk
                .identifierOccurrences(program)
                .filter { it.first == token.lexeme }
                .map { LspLocation(uri, LspRange.of(it.second)) }
        val declarationLocations =
            if (includeDeclaration) {
                declarations(program)
                    .filter { it.name == token.lexeme }
                    .map { LspLocation(uri, LspRange.of(it.span)) }
            } else {
                emptyList()
            }
        return (declarationLocations + occurrences)
            .distinctBy { it.range.start }
            .sortedWith(compareBy({ it.range.start.line }, { it.range.start.character }))
    }

    public fun documentHighlights(
        uri: String,
        position: LspPosition,
    ): List<LspRange> = references(uri, position).map { it.range }

    /**
     * Rename edits for the identifier at [position], or null when [newName]
     * is not a valid Rotlang identifier or is a keyword.
     */
    public fun rename(
        uri: String,
        position: LspPosition,
        newName: String,
    ): List<LspTextEdit>? {
        if (!newName.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) || newName in KEYWORDS) {
            return null
        }
        val locations = references(uri, position, includeDeclaration = true)
        if (locations.isEmpty()) return null
        return locations.map { LspTextEdit(it.range, newName) }
    }

    /**
     * Quick fixes for diagnostics overlapping [range]. Today: the
     * checker's did-you-mean suggestions (unknown field on a declared
     * type, undeclared variable, unknown type) become a one-click
     * rename of the offending identifier to the suggested member, so
     * `Audio.volme` fixes to `Audio.volume` from the editor.
     */
    public fun codeActions(
        uri: String,
        range: LspRange,
    ): List<LspCodeAction> {
        val text = documents[uri]?.text ?: return emptyList()
        val lines = text.lines()
        val actions = mutableListOf<LspCodeAction>()
        for (diagnostic in diagnostics(uri)) {
            if (diagnostic.range.end.line < range.start.line ||
                diagnostic.range.start.line > range.end.line
            ) {
                continue
            }
            val suggestion =
                Regex("""\(did you mean '([A-Za-z_][A-Za-z0-9_]*)'\?\)""")
                    .find(diagnostic.message)
                    ?.groupValues
                    ?.get(1)
                    ?: continue
            val offending =
                Regex("""'([A-Za-z_][A-Za-z0-9_]*)'""")
                    .find(diagnostic.message)
                    ?.groupValues
                    ?.get(1)
                    ?: continue
            if (offending == suggestion) continue
            // Locate the offending identifier inside the diagnostic
            // span (the span may cover the whole field access).
            var edit: LspTextEdit? = null
            for (line in diagnostic.range.start.line..diagnostic.range.end.line) {
                val lineText = lines.getOrNull(line) ?: continue
                val from =
                    if (line == diagnostic.range.start.line) {
                        diagnostic.range.start.character
                    } else {
                        0
                    }
                val index = lineText.indexOf(offending, from)
                if (index >= 0) {
                    edit =
                        LspTextEdit(
                            LspRange(
                                LspPosition(line, index),
                                LspPosition(line, index + offending.length),
                            ),
                            suggestion,
                        )
                    break
                }
            }
            if (edit != null) {
                actions +=
                    LspCodeAction(
                        title = "Change '$offending' to '$suggestion'",
                        kind = "quickfix",
                        edits = listOf(edit),
                        diagnosticMessage = diagnostic.message,
                    )
            }
        }
        return actions
    }

    public fun hover(
        uri: String,
        position: LspPosition,
    ): LspHover? {
        val token = identifierAt(uri, position) ?: return null
        val program = parse(uri)
        // Member hover: `player.hp` / `Audio.play` / `Kind.BAT`
        // resolve against the receiver's declared type, so the field
        // type or method signature shows instead of a same-named
        // declaration elsewhere in the file.
        val lineText =
            documents[uri]?.text?.lines()?.getOrNull(position.line) ?: ""
        val beforeToken =
            lineText.substring(0, minOf(token.span.column - 1, lineText.length))
        val receiver =
            Regex("""([A-Za-z_][A-Za-z0-9_]*)\??\.$""")
                .find(beforeToken.trimEnd())
                ?.groupValues
                ?.get(1)
        if (program != null && receiver != null) {
            val decl =
                program.types.firstOrNull { it.name == receiver }
                    ?: variableTypeNames(program)[receiver]?.let { typeName ->
                        program.types.firstOrNull { it.name == typeName }
                    }
            if (decl != null) {
                val member = token.lexeme
                val detail =
                    decl.fields.firstOrNull { it.name == member }?.let { field ->
                        "${if (field.mutable) "var" else "val"} " +
                            "${decl.name}.$member: " +
                            (field.richType?.render() ?: "Any")
                    } ?: (decl.methods + decl.companionMethods)
                        .firstOrNull { it.name == member }
                        ?.let { methodDetail(decl.name, it) }
                        ?: if (member in decl.enumEntries) {
                            "${decl.name}.$member: ${decl.name}"
                        } else {
                            null
                        }
                if (detail != null) {
                    return LspHover(
                        "```rotlang\n$detail\n```",
                        LspRange.of(token.span),
                    )
                }
            }
        }
        val declaration =
            program?.let {
                declarations(it).firstOrNull { declaration -> declaration.name == token.lexeme }
            }
        val contents =
            when {
                declaration != null -> "```rotlang\n${declaration.detail}\n```"
                Builtins.signature(token.lexeme) != null -> {
                    val signature = Builtins.signature(token.lexeme)!!
                    "```rotlang\n${signature.render()}\n```\n${signature.summary}"
                }
                SuspendIntrinsics.named(token.lexeme) != null -> {
                    val intrinsic = SuspendIntrinsics.named(token.lexeme)!!
                    val suspendNote =
                        if (intrinsic.suspendOnly) {
                            "\nSuspends: only inside a suspend context."
                        } else {
                            ""
                        }
                    "```rotlang\n${intrinsic.signature}\n```\n" +
                        "${intrinsic.summary}$suspendNote"
                }
                host.signature(token.lexeme) != null -> {
                    val signature = host.signature(token.lexeme)!!
                    val params =
                        signature.parameters.joinToString(", ") {
                            "${it.name}: ${it.typeName}"
                        }
                    "```rotlang\n${signature.name}($params) -> ${signature.returnTypeName}\n```\nhost function"
                }
                else -> "identifier `${token.lexeme}`"
            }
        return LspHover(contents, LspRange.of(token.span))
    }

    /**
     * Declared/inferred type name of every variable the document
     * introduces (globals, parameters, locals), for member completion
     * and hover. Last declaration wins; this is a tooling heuristic
     * over one document, not the checker's scope resolution.
     */
    private fun variableTypeNames(program: Program): Map<String, String> {
        val types = mutableMapOf<String, String>()

        fun typeName(type: TypeExpr?): String? =
            when (type) {
                is TypeExpr.Named -> type.name
                is TypeExpr.Generic -> type.name
                is TypeExpr.Nullable -> typeName(type.inner)
                else -> null
            }

        fun visit(statements: List<Stmt>) {
            for (statement in statements) {
                when (statement) {
                    is Stmt.Declare ->
                        typeName(statement.richType)?.let { types[statement.name] = it }
                    is Stmt.If -> {
                        visit(statement.thenBody)
                        visit(statement.elseBody)
                    }
                    is Stmt.While -> visit(statement.body)
                    is Stmt.DoWhile -> visit(statement.body)
                    is Stmt.For -> visit(statement.body)
                    is Stmt.Block -> visit(statement.body)
                    is Stmt.TryCatch -> {
                        visit(statement.body)
                        visit(statement.catchBody)
                    }
                    is Stmt.Match -> statement.branches.forEach { visit(it.body) }
                    else -> Unit
                }
            }
        }
        visit(program.body)
        for (function in program.functions) {
            for (parameter in function.parameters) {
                typeName(parameter.richType)?.let { types[parameter.name] = it }
            }
            function.receiverType?.let { types["this"] = it }
            visit(function.body)
        }
        return types
    }

    private fun methodDetail(
        owner: String,
        method: FunctionDecl,
    ): String {
        val params =
            method.parameters.joinToString(", ") { parameter ->
                parameter.name + ": " + (parameter.richType?.render() ?: "Any")
            }
        val prefix = if (method.suspend) "suspend fun" else "fun"
        return "$prefix $owner.${method.name}($params): " +
            (method.richReturnType?.render() ?: "Any")
    }

    /**
     * Member completions for `receiver.` / `receiver?.` / a partially
     * typed `receiver.mem`: fields, methods, enum entries and
     * companion functions of the receiver's declared type, exactly
     * the members the checker accepts. Unknown receivers fall back
     * to the container fields (length/size/isEmpty).
     */
    private fun memberCompletions(
        uri: String,
        receiver: String,
        prefix: String,
    ): List<LspCompletionItem> {
        val program = parse(uri)
        val decl =
            program?.types?.firstOrNull { it.name == receiver }
                ?: program?.let { parsed ->
                    val typeName = variableTypeNames(parsed)[receiver]
                    parsed.types.firstOrNull { it.name == typeName }
                }
        if (program == null || decl == null) {
            return listOf(
                LspCompletionItem("length", LspKinds.FIELD_COMPLETION, "Int"),
                LspCompletionItem("size", LspKinds.FIELD_COMPLETION, "Int"),
                LspCompletionItem("isEmpty", LspKinds.FIELD_COMPLETION, "Bool"),
            ).filter { it.label.startsWith(prefix) }
        }
        val staticReceiver = receiver == decl.name && decl.kind != TypeDeclKind.OBJECT
        val items = mutableListOf<LspCompletionItem>()
        if (!staticReceiver) {
            for (field in decl.fields) {
                items +=
                    LspCompletionItem(
                        field.name,
                        LspKinds.FIELD_COMPLETION,
                        "${if (field.mutable) "var" else "val"} ${field.name}: " +
                            (field.richType?.render() ?: "Any"),
                    )
            }
            for (method in decl.methods) {
                items +=
                    LspCompletionItem(
                        method.name,
                        LspKinds.FUNCTION_COMPLETION,
                        methodDetail(decl.name, method),
                        insertText = "${method.name}()",
                    )
            }
            items += LspCompletionItem("type", LspKinds.FIELD_COMPLETION, "String")
            if (decl.kind == TypeDeclKind.ENUM_CLASS) {
                items += LspCompletionItem("name", LspKinds.FIELD_COMPLETION, "String")
                items += LspCompletionItem("ordinal", LspKinds.FIELD_COMPLETION, "Int")
            } else {
                items +=
                    LspCompletionItem(
                        "copy",
                        LspKinds.FUNCTION_COMPLETION,
                        "fun copy(...): ${decl.name}",
                        insertText = "copy()",
                    )
                items +=
                    LspCompletionItem(
                        "toString",
                        LspKinds.FUNCTION_COMPLETION,
                        "fun toString(): String",
                        insertText = "toString()",
                    )
                items +=
                    LspCompletionItem(
                        "hashCode",
                        LspKinds.FUNCTION_COMPLETION,
                        "fun hashCode(): Int",
                        insertText = "hashCode()",
                    )
            }
        }
        if (staticReceiver && decl.kind == TypeDeclKind.ENUM_CLASS) {
            for (entry in decl.enumEntries) {
                items +=
                    LspCompletionItem(
                        entry,
                        LspKinds.FIELD_COMPLETION,
                        "${decl.name}.$entry",
                    )
            }
            items +=
                LspCompletionItem(
                    "entries",
                    LspKinds.FIELD_COMPLETION,
                    "List<${decl.name}>",
                )
            items +=
                LspCompletionItem(
                    "values",
                    LspKinds.FUNCTION_COMPLETION,
                    "fun values(): List<${decl.name}>",
                    insertText = "values()",
                )
            items +=
                LspCompletionItem(
                    "valueOf",
                    LspKinds.FUNCTION_COMPLETION,
                    "fun valueOf(name: String): ${decl.name}",
                    insertText = "valueOf()",
                )
        }
        for (method in decl.companionMethods) {
            items +=
                LspCompletionItem(
                    method.name,
                    LspKinds.FUNCTION_COMPLETION,
                    methodDetail(decl.name, method),
                    insertText = "${method.name}()",
                )
        }
        return items
            .filter { it.label.startsWith(prefix) }
            .distinctBy { it.label }
            .sortedBy { it.label }
    }

    public fun completion(
        uri: String,
        position: LspPosition,
    ): List<LspCompletionItem> {
        val text = documents[uri]?.text ?: return emptyList()
        val lineText = text.lines().getOrNull(position.line) ?: ""
        val before = lineText.substring(0, minOf(position.character, lineText.length))
        val memberAccess =
            Regex("""([A-Za-z_][A-Za-z0-9_]*)\??\.([A-Za-z0-9_]*)$""")
                .find(before.trimEnd())
        if (memberAccess != null) {
            return memberCompletions(
                uri,
                memberAccess.groupValues[1],
                memberAccess.groupValues[2],
            )
        }
        val items = mutableListOf<LspCompletionItem>()
        for (keyword in KEYWORDS.sorted()) {
            items += LspCompletionItem(keyword, LspKinds.KEYWORD_COMPLETION, "keyword")
        }
        val program = parse(uri)
        if (program != null) {
            for (declaration in declarations(program)) {
                items +=
                    LspCompletionItem(
                        declaration.name,
                        if (declaration.kind == "function") {
                            LspKinds.FUNCTION_COMPLETION
                        } else {
                            LspKinds.VARIABLE_COMPLETION
                        },
                        declaration.detail,
                    )
            }
        }
        for (intrinsic in SuspendIntrinsics.ALL) {
            items +=
                LspCompletionItem(
                    intrinsic.name,
                    LspKinds.FUNCTION_COMPLETION,
                    intrinsic.signature,
                    intrinsic.summary,
                )
        }
        for (signature in Builtins.signatures) {
            items +=
                LspCompletionItem(
                    signature.name,
                    LspKinds.FUNCTION_COMPLETION,
                    signature.render(),
                    signature.summary,
                )
        }
        for (signature in host.signatures()) {
            val params = signature.parameters.joinToString(", ") { "${it.name}: ${it.typeName}" }
            items +=
                LspCompletionItem(
                    signature.name,
                    LspKinds.FUNCTION_COMPLETION,
                    "${signature.name}($params) -> ${signature.returnTypeName}",
                    "host function",
                )
        }
        for (snippet in SNIPPETS) {
            items += snippet
        }
        return items.distinctBy { it.label to it.kind }.sortedBy { it.label }
    }

    /** Signature help when [position] is inside a call's argument list. */
    public fun signatureHelp(
        uri: String,
        position: LspPosition,
    ): LspSignatureHelp? {
        val text = documents[uri]?.text ?: return null
        val offset = offsetOf(text, position)
        val before = text.substring(0, minOf(offset, text.length))
        // Scan backwards for the unmatched '(' and count top-level commas.
        var depth = 0
        var commas = 0
        var index = before.length - 1
        var callName: String? = null
        while (index >= 0) {
            when (before[index]) {
                ')' -> depth++
                '(' -> {
                    if (depth == 0) {
                        var end = index
                        while (end > 0 && before[end - 1].isWhitespace()) end--
                        var start = end
                        while (start > 0 &&
                            (before[start - 1].isLetterOrDigit() || before[start - 1] == '_')
                        ) {
                            start--
                        }
                        callName = before.substring(start, end)
                        index = -1
                        break
                    }
                    depth--
                }
                ',' -> if (depth == 0) commas++
                '\n' -> if (depth == 0 && before.substring(index).contains(';')) break
            }
            index--
        }
        val name = callName?.takeIf { it.isNotEmpty() } ?: return null
        // Named argument at the cursor (`clamp(value = |`) selects its
        // parameter directly, ahead of comma counting.
        val namedAtCursor =
            Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*=[^=]*$""")
                .find(before.substringAfterLast(',').substringAfterLast('('))
                ?.groupValues
                ?.get(1)

        fun activeFor(parameterNames: List<String>): Int {
            val namedIndex = namedAtCursor?.let { parameterNames.indexOf(it) } ?: -1
            return if (namedIndex >= 0) {
                namedIndex
            } else {
                minOf(commas, maxOf(parameterNames.size - 1, 0))
            }
        }
        val program = parse(uri) ?: parseBefore(uri, position)
        val userFunction = program?.functions?.firstOrNull { it.name == name }
        // Member call `player.heal(` / `Audio.play(`: resolve the
        // method on the receiver's declared type.
        val receiver =
            Regex("""([A-Za-z_][A-Za-z0-9_]*)\??\.""" + Regex.escape(name) + """\s*\([^()]*$""")
                .find(before)
                ?.groupValues
                ?.get(1)
        val memberMethod =
            if (program != null && receiver != null) {
                val decl =
                    program.types.firstOrNull { it.name == receiver }
                        ?: variableTypeNames(program)[receiver]?.let { typeName ->
                            program.types.firstOrNull { it.name == typeName }
                        }
                decl?.let { owner ->
                    (owner.methods + owner.companionMethods)
                        .firstOrNull { it.name == name }
                        ?.let { owner to it }
                }
            } else {
                null
            }
        return when {
            memberMethod != null -> {
                val (owner, method) = memberMethod
                LspSignatureHelp(
                    label = methodDetail(owner.name, method),
                    parameters =
                        method.parameters.map {
                            "${it.name}: ${it.richType?.render() ?: "Any"}"
                        },
                    activeParameter =
                        activeFor(method.parameters.map { it.name }),
                )
            }
            userFunction != null ->
                LspSignatureHelp(
                    label = "fun $name(${userFunction.parameters.joinToString(", ") {
                        it.name + ": " + (it.richType?.render() ?: "Any")
                    }}) -> ${userFunction.richReturnType?.render() ?: "Any"}",
                    parameters =
                        userFunction.parameters.map {
                            "${it.name}: ${it.richType?.render() ?: "Any"}"
                        },
                    activeParameter = activeFor(userFunction.parameters.map { it.name }),
                )
            Builtins.signature(name) != null -> {
                val signature = Builtins.signature(name)!!
                LspSignatureHelp(
                    label = signature.render(),
                    parameters =
                        signature.parameterNames.zip(signature.parameterTypes) { paramName, type ->
                            "$paramName: ${type.render()}"
                        },
                    activeParameter = activeFor(signature.parameterNames),
                )
            }
            SuspendIntrinsics.named(name) != null -> {
                val intrinsic = SuspendIntrinsics.named(name)!!
                LspSignatureHelp(
                    label = intrinsic.signature,
                    parameters = intrinsic.parameterNames,
                    activeParameter = activeFor(intrinsic.parameterNames),
                )
            }
            host.signature(name) != null -> {
                val signature = host.signature(name)!!
                LspSignatureHelp(
                    label = "${signature.name}(${signature.parameters.joinToString(", ") {
                        "${it.name}: ${it.typeName}"
                    }}) -> ${signature.returnTypeName}",
                    parameters = signature.parameters.map { "${it.name}: ${it.typeName}" },
                    activeParameter = activeFor(signature.parameters.map { it.name }),
                )
            }
            else -> null
        }
    }

    public fun semanticTokens(uri: String): List<LspSemanticToken> {
        val text = documents[uri]?.text ?: return emptyList()
        val program = parse(uri)
        val functionNames = program?.functions?.map { it.name }?.toSet() ?: emptySet()
        return Lexer(text).tokenize().tokens.mapNotNull { token ->
            val type =
                when (token.kind) {
                    TokenKind.INT_LITERAL, TokenKind.FLOAT_LITERAL -> "number"
                    TokenKind.STRING_LITERAL -> "string"
                    TokenKind.TRUE, TokenKind.FALSE, TokenKind.NULL -> "keyword"
                    TokenKind.IDENT ->
                        when {
                            token.lexeme in functionNames -> "function"
                            token.lexeme.firstOrNull()?.isUpperCase() == true -> "type"
                            else -> "variable"
                        }
                    TokenKind.EOF -> return@mapNotNull null
                    else -> if (token.lexeme.all { it.isLetter() }) "keyword" else "operator"
                }
            LspSemanticToken(
                line = token.span.line - 1,
                character = token.span.column - 1,
                length = maxOf(token.span.length, 1),
                tokenType = type,
            )
        }
    }

    public fun foldingRanges(uri: String): List<LspFoldingRange> {
        val text = documents[uri]?.text ?: return emptyList()
        val ranges = mutableListOf<LspFoldingRange>()
        val stack = mutableListOf<Int>()
        Lexer(text).tokenize().tokens.forEach { token ->
            when (token.kind) {
                TokenKind.LBRACE -> stack += token.span.line - 1
                TokenKind.RBRACE -> {
                    val start = stack.removeLastOrNull()
                    if (start != null && token.span.line - 1 > start) {
                        ranges += LspFoldingRange(start, token.span.line - 2)
                    }
                }
                else -> Unit
            }
        }
        return ranges
    }

    /** Whole-document formatting edit, or empty when unparseable/unchanged. */
    public fun formatting(uri: String): List<LspTextEdit> {
        val text = documents[uri]?.text ?: return emptyList()
        val formatted = AstFormatter.formatSource(text) ?: return emptyList()
        if (formatted == text) return emptyList()
        val lines = text.lines()
        val end = LspPosition(lines.size - 1, lines.lastOrNull()?.length ?: 0)
        return listOf(LspTextEdit(LspRange(LspPosition(0, 0), end), formatted))
    }

    /**
     * Inferred-type inlay hints for unannotated declarations. The
     * inference mirrors the checker's flavour rules (min/max of Ints
     * is Int, a field access is the field type, a call is the
     * callee's return type) so the hint never disagrees with what
     * the checker inferred for the same declaration.
     */
    public fun inlayHints(uri: String): List<Pair<LspPosition, String>> {
        val program = parse(uri) ?: return emptyList()
        val hints = mutableListOf<Pair<LspPosition, String>>()
        val variableTypes = variableTypeNames(program)

        @Suppress("LongMethod") // exhaustive expression-kind inference
        fun infer(expr: Expr): TypeExpr? =
            when (expr) {
                is Expr.Literal -> literalType(expr.value)
                is Expr.Variable ->
                    variableTypes[expr.name]?.let { TypeExpr.Named(it) }
                is Expr.ListLiteral -> {
                    var element: TypeExpr? = null
                    for (item in expr.elements) {
                        if (item is Expr.Spread) continue
                        val itemType = infer(item) ?: TypeExpr.ANY
                        element =
                            if (element == null) {
                                itemType
                            } else {
                                TypeExpr.join(element, itemType)
                            }
                    }
                    TypeExpr.listOf(element ?: TypeExpr.ANY)
                }
                is Expr.MapLiteral -> TypeExpr.mapOf(TypeExpr.ANY)
                is Expr.Range -> TypeExpr.listOf(TypeExpr.INT)
                is Expr.Lambda ->
                    TypeExpr.FunctionType(
                        expr.parameters.map { it.richType ?: TypeExpr.ANY },
                        expr.richReturnType ?: TypeExpr.ANY,
                        suspend = expr.suspend,
                    )
                is Expr.Call -> {
                    val userFunction =
                        program.functions.firstOrNull { it.name == expr.name }
                    val builtin = Builtins.signature(expr.name)
                    when {
                        userFunction != null -> userFunction.richReturnType
                        builtin != null ->
                            Builtins.resultType(
                                builtin,
                                expr.arguments.map { infer(it) ?: TypeExpr.ANY },
                            )
                        host.signature(expr.name) != null ->
                            hostType(host.signature(expr.name)!!.returnTypeName)
                        else -> null
                    }
                }
                is Expr.CallValue -> {
                    // Method call: receiver type -> declared method
                    // return type (`player.heal(10)` is Int).
                    val callee = expr.callee as? Expr.Field
                    val receiverType = callee?.let { infer(it.target) }
                    val decl =
                        program.types.firstOrNull { decl ->
                            decl.name ==
                                when (receiverType) {
                                    is TypeExpr.Named -> receiverType.name
                                    is TypeExpr.Generic -> receiverType.name
                                    else -> null
                                }
                        }
                    when {
                        callee == null -> null
                        decl != null ->
                            (decl.methods + decl.companionMethods)
                                .firstOrNull { it.name == callee.name }
                                ?.richReturnType
                                ?: when (callee.name) {
                                    "copy" -> receiverType
                                    "toString" -> TypeExpr.STRING
                                    "hashCode" -> TypeExpr.INT
                                    "values" ->
                                        TypeExpr.listOf(TypeExpr.Named(decl.name))
                                    "valueOf" -> TypeExpr.Named(decl.name)
                                    else -> null
                                }
                        else -> null
                    }
                }
                is Expr.Field -> {
                    val receiverType = infer(expr.target)
                    val decl =
                        program.types.firstOrNull { decl ->
                            decl.name ==
                                when (receiverType) {
                                    is TypeExpr.Named -> receiverType.name
                                    is TypeExpr.Generic -> receiverType.name
                                    else -> null
                                }
                        }
                    when {
                        decl != null ->
                            decl.fields
                                .firstOrNull { it.name == expr.name }
                                ?.richType
                                ?: if (expr.name in decl.enumEntries) {
                                    TypeExpr.Named(decl.name)
                                } else {
                                    null
                                }
                        expr.name == "length" || expr.name == "size" -> TypeExpr.INT
                        expr.name == "isEmpty" -> TypeExpr.BOOL
                        else -> null
                    }
                }
                is Expr.Binary ->
                    when (expr.op) {
                        BinaryOp.AND, BinaryOp.OR, BinaryOp.EQ, BinaryOp.NE,
                        BinaryOp.LT, BinaryOp.LE, BinaryOp.GT, BinaryOp.GE,
                        BinaryOp.IN,
                        -> TypeExpr.BOOL
                        BinaryOp.ADD -> {
                            val left = infer(expr.left)
                            val right = infer(expr.right)
                            when {
                                left == TypeExpr.STRING ||
                                    right == TypeExpr.STRING -> TypeExpr.STRING
                                left == TypeExpr.FLOAT ||
                                    right == TypeExpr.FLOAT -> TypeExpr.FLOAT
                                left == TypeExpr.INT && right == TypeExpr.INT ->
                                    TypeExpr.INT
                                else -> null
                            }
                        }
                        else -> {
                            val left = infer(expr.left)
                            val right = infer(expr.right)
                            when {
                                left == TypeExpr.FLOAT ||
                                    right == TypeExpr.FLOAT -> TypeExpr.FLOAT
                                left == TypeExpr.INT && right == TypeExpr.INT ->
                                    TypeExpr.INT
                                else -> null
                            }
                        }
                    }
                is Expr.Unary ->
                    when (expr.op) {
                        UnaryOp.NOT -> TypeExpr.BOOL
                        UnaryOp.BIT_NOT -> TypeExpr.INT
                        UnaryOp.NEG -> infer(expr.operand)
                    }
                is Expr.Ternary -> {
                    val thenType = infer(expr.thenExpr)
                    val elseType = infer(expr.elseExpr)
                    if (thenType != null && elseType != null) {
                        TypeExpr.join(thenType, elseType)
                    } else {
                        thenType ?: elseType
                    }
                }
                is Expr.Elvis -> {
                    val left = infer(expr.left)
                    val right = infer(expr.right)
                    val nonNull =
                        if (left is TypeExpr.Nullable) left.inner else left
                    if (nonNull != null && right != null) {
                        TypeExpr.join(nonNull, right)
                    } else {
                        nonNull ?: right
                    }
                }
                is Expr.Index -> {
                    val target = infer(expr.target)
                    when {
                        target is TypeExpr.Generic && target.name == "List" ->
                            target.arguments.firstOrNull()
                        target is TypeExpr.Generic && target.name == "Map" ->
                            target.arguments.getOrNull(1)
                        target == TypeExpr.STRING -> TypeExpr.STRING
                        else -> null
                    }
                }
                is Expr.IsType -> TypeExpr.BOOL
                else -> null
            }

        fun visit(statements: List<Stmt>) {
            for (statement in statements) {
                when (statement) {
                    is Stmt.Declare ->
                        if (statement.richType == null) {
                            infer(statement.initializer)
                                ?.takeIf { it != TypeExpr.ANY }
                                ?.let { type ->
                                    hints +=
                                        LspPosition(
                                            statement.span.line - 1,
                                            statement.span.column - 1 +
                                                statement.name.length + 4,
                                        ) to ": ${type.render()}"
                                }
                        }
                    is Stmt.If -> {
                        visit(statement.thenBody)
                        visit(statement.elseBody)
                    }
                    is Stmt.While -> visit(statement.body)
                    is Stmt.DoWhile -> visit(statement.body)
                    is Stmt.For -> visit(statement.body)
                    is Stmt.Block -> visit(statement.body)
                    is Stmt.TryCatch -> {
                        visit(statement.body)
                        visit(statement.catchBody)
                    }
                    is Stmt.Match -> statement.branches.forEach { visit(it.body) }
                    else -> Unit
                }
            }
        }
        visit(program.body)
        program.functions.forEach { visit(it.body) }
        return hints
    }

    private fun offsetOf(
        text: String,
        position: LspPosition,
    ): Int {
        var line = 0
        var offset = 0
        while (line < position.line && offset < text.length) {
            if (text[offset] == '\n') line++
            offset++
        }
        return offset + position.character
    }

    // -- JSON-RPC dispatch ------------------------------------------------------

    /**
     * Handles one JSON-RPC message and returns the response JSON, or null for
     * notifications. Supported: initialize, initialized, shutdown,
     * textDocument/didOpen|didChange|didClose|documentSymbol|hover|
     * definition|references|rename|completion|signatureHelp|formatting|
     * foldingRange|semanticTokens/full, workspace/symbol.
     */
    public fun handleJsonRpc(message: String): String? {
        val parsed = RotJson.parse(message)
        val root =
            (parsed as? RotJson.ParseResult.Ok)?.value as? RotValue.MapValue
                ?: return errorResponse(null, -32700, "Parse error")
        val id = root.entries["id"]
        val method =
            (root.entries["method"] as? RotValue.StringValue)?.value
                ?: return errorResponse(id, -32600, "Invalid request: missing method")
        val params = root.entries["params"] as? RotValue.MapValue

        fun textDocumentUri(): String? {
            val document = params?.entries?.get("textDocument") as? RotValue.MapValue
            return (document?.entries?.get("uri") as? RotValue.StringValue)?.value
        }

        fun position(): LspPosition {
            val pos = params?.entries?.get("position") as? RotValue.MapValue
            val line = (pos?.entries?.get("line") as? RotValue.IntValue)?.value?.toInt() ?: 0
            val character =
                (pos?.entries?.get("character") as? RotValue.IntValue)?.value?.toInt() ?: 0
            return LspPosition(line, character)
        }
        return when (method) {
            "initialize" ->
                resultResponse(
                    id,
                    RotValue.MapValue(
                        linkedMapOf(
                            "capabilities" to
                                RotValue.MapValue(
                                    linkedMapOf(
                                        "textDocumentSync" to RotValue.IntValue(1),
                                        "documentSymbolProvider" to RotValue.BoolValue(true),
                                        "hoverProvider" to RotValue.BoolValue(true),
                                        "definitionProvider" to RotValue.BoolValue(true),
                                        "referencesProvider" to RotValue.BoolValue(true),
                                        "renameProvider" to RotValue.BoolValue(true),
                                        "completionProvider" to
                                            RotValue.MapValue(
                                                linkedMapOf(
                                                    "triggerCharacters" to
                                                        RotValue.ListValue(
                                                            listOf(RotValue.StringValue(".")),
                                                        ),
                                                ),
                                            ),
                                        "signatureHelpProvider" to
                                            RotValue.MapValue(
                                                linkedMapOf(
                                                    "triggerCharacters" to
                                                        RotValue.ListValue(
                                                            listOf(
                                                                RotValue.StringValue("("),
                                                                RotValue.StringValue(","),
                                                            ),
                                                        ),
                                                ),
                                            ),
                                        "documentFormattingProvider" to RotValue.BoolValue(true),
                                        "foldingRangeProvider" to RotValue.BoolValue(true),
                                        "codeActionProvider" to
                                            RotValue.MapValue(
                                                linkedMapOf(
                                                    "codeActionKinds" to
                                                        RotValue.ListValue(
                                                            listOf(RotValue.StringValue("quickfix")),
                                                        ),
                                                ),
                                            ),
                                        "workspaceSymbolProvider" to RotValue.BoolValue(true),
                                    ),
                                ),
                            "serverInfo" to
                                RotValue.MapValue(
                                    linkedMapOf(
                                        "name" to RotValue.StringValue("rotlang-lsp"),
                                        "version" to RotValue.StringValue("1.0.0"),
                                    ),
                                ),
                        ),
                    ),
                )
            "initialized", "exit" -> null
            "shutdown" -> resultResponse(id, RotValue.NullValue)
            "textDocument/didOpen", "textDocument/didChange" -> {
                val document = params?.entries?.get("textDocument") as? RotValue.MapValue
                val uri = (document?.entries?.get("uri") as? RotValue.StringValue)?.value
                val version =
                    (document?.entries?.get("version") as? RotValue.IntValue)?.value?.toInt() ?: 1
                val text =
                    (document?.entries?.get("text") as? RotValue.StringValue)?.value
                        ?: (
                            (params?.entries?.get("contentChanges") as? RotValue.ListValue)
                                ?.values
                                ?.lastOrNull() as? RotValue.MapValue
                        )?.let { (it.entries["text"] as? RotValue.StringValue)?.value }
                if (uri != null && text != null) {
                    if (method.endsWith("didOpen")) {
                        didOpen(uri, text, version)
                    } else {
                        didChange(uri, text, version)
                    }
                }
                null
            }
            "textDocument/didClose" -> {
                textDocumentUri()?.let { didClose(it) }
                null
            }
            "textDocument/documentSymbol" -> {
                val uri = textDocumentUri() ?: return errorResponse(id, -32602, "Missing uri")
                resultResponse(
                    id,
                    RotValue.ListValue(documentSymbols(uri).map { symbolJson(it) }),
                )
            }
            "textDocument/hover" -> {
                val uri = textDocumentUri() ?: return errorResponse(id, -32602, "Missing uri")
                val hover = hover(uri, position())
                resultResponse(
                    id,
                    if (hover == null) {
                        RotValue.NullValue
                    } else {
                        RotValue.MapValue(
                            linkedMapOf(
                                "contents" to
                                    RotValue.MapValue(
                                        linkedMapOf(
                                            "kind" to RotValue.StringValue("markdown"),
                                            "value" to RotValue.StringValue(hover.contents),
                                        ),
                                    ),
                            ),
                        )
                    },
                )
            }
            "textDocument/definition" -> {
                val uri = textDocumentUri() ?: return errorResponse(id, -32602, "Missing uri")
                val location = definition(uri, position())
                resultResponse(id, location?.let { locationJson(it) } ?: RotValue.NullValue)
            }
            "textDocument/references" -> {
                val uri = textDocumentUri() ?: return errorResponse(id, -32602, "Missing uri")
                resultResponse(
                    id,
                    RotValue.ListValue(references(uri, position()).map { locationJson(it) }),
                )
            }
            "textDocument/rename" -> {
                val uri = textDocumentUri() ?: return errorResponse(id, -32602, "Missing uri")
                val newName =
                    (params?.entries?.get("newName") as? RotValue.StringValue)?.value ?: ""
                val edits = rename(uri, position(), newName)
                if (edits == null) {
                    errorResponse(id, -32602, "Invalid new name '$newName'")
                } else {
                    resultResponse(
                        id,
                        RotValue.MapValue(
                            linkedMapOf(
                                "changes" to
                                    RotValue.MapValue(
                                        linkedMapOf(
                                            uri to RotValue.ListValue(edits.map { editJson(it) }),
                                        ),
                                    ),
                            ),
                        ),
                    )
                }
            }
            "textDocument/codeAction" -> {
                val uri = textDocumentUri() ?: return errorResponse(id, -32602, "Missing uri")
                val rangeMap = params?.entries?.get("range") as? RotValue.MapValue

                fun posOf(key: String): LspPosition {
                    val map = rangeMap?.entries?.get(key) as? RotValue.MapValue
                    val line =
                        (map?.entries?.get("line") as? RotValue.IntValue)?.value?.toInt() ?: 0
                    val character =
                        (map?.entries?.get("character") as? RotValue.IntValue)
                            ?.value
                            ?.toInt() ?: 0
                    return LspPosition(line, character)
                }
                val range = LspRange(posOf("start"), posOf("end"))
                resultResponse(
                    id,
                    RotValue.ListValue(
                        codeActions(uri, range).map { action ->
                            RotValue.MapValue(
                                linkedMapOf(
                                    "title" to RotValue.StringValue(action.title),
                                    "kind" to RotValue.StringValue(action.kind),
                                    "edit" to
                                        RotValue.MapValue(
                                            linkedMapOf(
                                                "changes" to
                                                    RotValue.MapValue(
                                                        linkedMapOf(
                                                            uri to
                                                                RotValue.ListValue(
                                                                    action.edits.map { editJson(it) },
                                                                ),
                                                        ),
                                                    ),
                                            ),
                                        ),
                                ),
                            )
                        },
                    ),
                )
            }
            "textDocument/completion" -> {
                val uri = textDocumentUri() ?: return errorResponse(id, -32602, "Missing uri")
                resultResponse(
                    id,
                    RotValue.ListValue(
                        completion(uri, position()).map { item ->
                            RotValue.MapValue(
                                linkedMapOf(
                                    "label" to RotValue.StringValue(item.label),
                                    "kind" to RotValue.IntValue(item.kind.toLong()),
                                    "detail" to RotValue.StringValue(item.detail),
                                    "documentation" to RotValue.StringValue(item.documentation),
                                ),
                            )
                        },
                    ),
                )
            }
            "textDocument/signatureHelp" -> {
                val uri = textDocumentUri() ?: return errorResponse(id, -32602, "Missing uri")
                val help = signatureHelp(uri, position())
                resultResponse(
                    id,
                    if (help == null) {
                        RotValue.NullValue
                    } else {
                        RotValue.MapValue(
                            linkedMapOf(
                                "signatures" to
                                    RotValue.ListValue(
                                        listOf(
                                            RotValue.MapValue(
                                                linkedMapOf(
                                                    "label" to RotValue.StringValue(help.label),
                                                    "parameters" to
                                                        RotValue.ListValue(
                                                            help.parameters.map { parameter ->
                                                                RotValue.MapValue(
                                                                    linkedMapOf(
                                                                        "label" to
                                                                            RotValue.StringValue(parameter),
                                                                    ),
                                                                )
                                                            },
                                                        ),
                                                ),
                                            ),
                                        ),
                                    ),
                                "activeSignature" to RotValue.IntValue(0),
                                "activeParameter" to
                                    RotValue.IntValue(help.activeParameter.toLong()),
                            ),
                        )
                    },
                )
            }
            "textDocument/formatting" -> {
                val uri = textDocumentUri() ?: return errorResponse(id, -32602, "Missing uri")
                resultResponse(
                    id,
                    RotValue.ListValue(formatting(uri).map { editJson(it) }),
                )
            }
            "textDocument/foldingRange" -> {
                val uri = textDocumentUri() ?: return errorResponse(id, -32602, "Missing uri")
                resultResponse(
                    id,
                    RotValue.ListValue(
                        foldingRanges(uri).map { range ->
                            RotValue.MapValue(
                                linkedMapOf(
                                    "startLine" to RotValue.IntValue(range.startLine.toLong()),
                                    "endLine" to RotValue.IntValue(range.endLine.toLong()),
                                ),
                            )
                        },
                    ),
                )
            }
            "textDocument/semanticTokens/full" -> {
                val uri = textDocumentUri() ?: return errorResponse(id, -32602, "Missing uri")
                val data = mutableListOf<RotValue>()
                var previousLine = 0
                var previousChar = 0
                val legend = listOf("keyword", "number", "string", "function", "variable", "type", "operator")
                for (token in semanticTokens(uri)) {
                    val deltaLine = token.line - previousLine
                    val deltaChar =
                        if (deltaLine == 0) {
                            token.character - previousChar
                        } else {
                            token.character
                        }
                    data += RotValue.IntValue(deltaLine.toLong())
                    data += RotValue.IntValue(deltaChar.toLong())
                    data += RotValue.IntValue(token.length.toLong())
                    data += RotValue.IntValue(legend.indexOf(token.tokenType).coerceAtLeast(0).toLong())
                    data += RotValue.IntValue(0)
                    previousLine = token.line
                    previousChar = token.character
                }
                resultResponse(
                    id,
                    RotValue.MapValue(linkedMapOf("data" to RotValue.ListValue(data))),
                )
            }
            "workspace/symbol" -> {
                val query =
                    (params?.entries?.get("query") as? RotValue.StringValue)?.value ?: ""
                resultResponse(
                    id,
                    RotValue.ListValue(
                        workspaceSymbols(query).map { (uri, symbol) ->
                            RotValue.MapValue(
                                linkedMapOf(
                                    "name" to RotValue.StringValue(symbol.name),
                                    "kind" to RotValue.IntValue(symbol.kind.toLong()),
                                    "location" to locationJson(LspLocation(uri, symbol.range)),
                                ),
                            )
                        },
                    ),
                )
            }
            else -> errorResponse(id, -32601, "Method not found: $method")
        }
    }

    private fun positionJson(position: LspPosition): RotValue =
        RotValue.MapValue(
            linkedMapOf(
                "line" to RotValue.IntValue(position.line.toLong()),
                "character" to RotValue.IntValue(position.character.toLong()),
            ),
        )

    private fun rangeJson(range: LspRange): RotValue =
        RotValue.MapValue(
            linkedMapOf(
                "start" to positionJson(range.start),
                "end" to positionJson(range.end),
            ),
        )

    private fun locationJson(location: LspLocation): RotValue =
        RotValue.MapValue(
            linkedMapOf(
                "uri" to RotValue.StringValue(location.uri),
                "range" to rangeJson(location.range),
            ),
        )

    private fun editJson(edit: LspTextEdit): RotValue =
        RotValue.MapValue(
            linkedMapOf(
                "range" to rangeJson(edit.range),
                "newText" to RotValue.StringValue(edit.newText),
            ),
        )

    private fun symbolJson(symbol: LspSymbol): RotValue =
        RotValue.MapValue(
            linkedMapOf(
                "name" to RotValue.StringValue(symbol.name),
                "detail" to RotValue.StringValue(symbol.detail),
                "kind" to RotValue.IntValue(symbol.kind.toLong()),
                "range" to rangeJson(symbol.range),
                "selectionRange" to rangeJson(symbol.selectionRange),
                "children" to RotValue.ListValue(symbol.children.map { symbolJson(it) }),
            ),
        )

    private fun resultResponse(
        id: RotValue?,
        result: RotValue,
    ): String =
        RotJson.stringify(
            RotValue.MapValue(
                linkedMapOf(
                    "jsonrpc" to RotValue.StringValue("2.0"),
                    "id" to (id ?: RotValue.NullValue),
                    "result" to result,
                ),
            ),
        )

    private fun errorResponse(
        id: RotValue?,
        code: Int,
        message: String,
    ): String =
        RotJson.stringify(
            RotValue.MapValue(
                linkedMapOf(
                    "jsonrpc" to RotValue.StringValue("2.0"),
                    "id" to (id ?: RotValue.NullValue),
                    "error" to
                        RotValue.MapValue(
                            linkedMapOf(
                                "code" to RotValue.IntValue(code.toLong()),
                                "message" to RotValue.StringValue(message),
                            ),
                        ),
                ),
            ),
        )

    private companion object {
        val KEYWORDS: Set<String> =
            setOf(
                "val",
                "var",
                "fun",
                "data",
                "sealed",
                "enum",
                "object",
                "companion",
                "scene",
                "archetype",
                "infix",
                "operator",
                "by",
                "lazy",
                "observable",
                "let",
                "fn",
                "if",
                "else",
                "while",
                "do",
                "for",
                "in",
                "return",
                "break",
                "continue",
                "true",
                "false",
                "null",
                "and",
                "or",
                "not",
                "try",
                "catch",
                "throw",
                "import",
                "from",
                "as",
                "export",
                "match",
                "when",
                "yield",
                "is",
                "suspend",
            )
        val SNIPPETS: List<LspCompletionItem> =
            listOf(
                LspCompletionItem(
                    "fun",
                    LspKinds.SNIPPET_COMPLETION,
                    "function",
                    insertText = "fun name() {\n    \n}",
                ),
                LspCompletionItem(
                    "suspend fun",
                    LspKinds.SNIPPET_COMPLETION,
                    "suspend function",
                    insertText = "suspend fun name() {\n    delayTicks(1)\n}",
                ),
                LspCompletionItem(
                    "launch",
                    LspKinds.SNIPPET_COMPLETION,
                    "launch coroutine",
                    insertText = "launch {\n    delayTicks(1)\n}",
                ),
                LspCompletionItem(
                    "data class",
                    LspKinds.SNIPPET_COMPLETION,
                    "data class",
                    insertText = "data class Name(val field: Int)",
                ),
                LspCompletionItem(
                    "scene",
                    LspKinds.SNIPPET_COMPLETION,
                    "scene declaration",
                    insertText = "scene name {\n    tick {\n        \n    }\n}",
                ),
                LspCompletionItem(
                    "archetype",
                    LspKinds.SNIPPET_COMPLETION,
                    "archetype declaration",
                    insertText = "archetype name { hp = 10.0 }",
                ),
                LspCompletionItem(
                    "for",
                    LspKinds.SNIPPET_COMPLETION,
                    "for loop",
                    insertText = "for item in items {\n    \n}",
                ),
                LspCompletionItem(
                    "when",
                    LspKinds.SNIPPET_COMPLETION,
                    "when expression",
                    insertText = "when (value) {\n    else -> \n}",
                ),
                LspCompletionItem(
                    "try",
                    LspKinds.SNIPPET_COMPLETION,
                    "try/catch",
                    insertText = "try {\n    \n} catch (e) {\n    \n}",
                ),
            )
    }
}

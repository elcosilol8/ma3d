package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotJson
import dev.ma3d.rotlang.RotValue
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream

/*
 * Editor tooling transport and hygiene: the LSP base protocol framing
 * (`Content-Length` headers over byte streams) around
 * [RotlangLanguageServer.handleJsonRpc], a linter with safe autofixes, and
 * source-normalisation rules that complement the AST formatter.
 *
 * The transport is stream-based and blocking: [LspTransport.serve] reads
 * messages until EOF or an `exit` notification, which is exactly how an
 * editor launches a language server over stdio. Header parsing follows the
 * LSP specification (ASCII headers, CRLF, UTF-8 bodies, case-insensitive
 * header names, unknown headers ignored).
 */
public object LspTransport {
    /**
     * Reads one framed message body, or null at clean EOF. Throws
     * [IllegalStateException] on malformed headers or truncated bodies so a
     * broken client fails loudly instead of desynchronising the stream.
     */
    public fun readMessage(input: InputStream): String? {
        val headers = mutableMapOf<String, String>()
        var sawAnyByte = false
        while (true) {
            val line =
                readHeaderLine(input) ?: return if (sawAnyByte) {
                    throw IllegalStateException("EOF inside LSP headers")
                } else {
                    null
                }
            sawAnyByte = true
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon <= 0) throw IllegalStateException("Malformed LSP header: '$line'")
            headers[line.substring(0, colon).trim().lowercase()] =
                line.substring(colon + 1).trim()
        }
        val length =
            headers["content-length"]?.toIntOrNull()
                ?: throw IllegalStateException("Missing or invalid Content-Length header")
        require(length >= 0) { "Negative Content-Length" }
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val chunk = input.read(body, read, length - read)
            if (chunk < 0) throw IllegalStateException("EOF inside LSP body ($read/$length bytes)")
            read += chunk
        }
        return String(body, Charsets.UTF_8)
    }

    private fun readHeaderLine(input: InputStream): String? {
        val bytes = mutableListOf<Byte>()
        while (true) {
            val next = input.read()
            if (next < 0) return if (bytes.isEmpty()) null else String(bytes.toByteArray(), Charsets.US_ASCII)
            if (next == '\n'.code) {
                if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                    bytes.removeAt(bytes.lastIndex)
                }
                return String(bytes.toByteArray(), Charsets.US_ASCII)
            }
            bytes += next.toByte()
            if (bytes.size > 8192) throw IllegalStateException("LSP header line too long")
        }
    }

    /** Writes one framed message and flushes. */
    public fun writeMessage(
        output: OutputStream,
        message: String,
    ) {
        val body = message.toByteArray(Charsets.UTF_8)
        val header = "Content-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.US_ASCII)
        output.write(header)
        output.write(body)
        output.flush()
    }

    /**
     * Serves [server] over the streams until EOF or an `exit` notification.
     * Returns the number of messages processed. Responses are written for
     * every non-null [RotlangLanguageServer.handleJsonRpc] result.
     */
    public fun serve(
        input: InputStream,
        output: OutputStream,
        server: RotlangLanguageServer,
    ): Int {
        val buffered = if (input is BufferedInputStream) input else BufferedInputStream(input)
        var processed = 0
        while (true) {
            val message = readMessage(buffered) ?: break
            processed++
            val method = methodOf(message)
            val response = server.handleJsonRpc(message)
            if (response != null) writeMessage(output, response)
            if (method == "exit") break
        }
        return processed
    }

    /** The JSON-RPC method of a message, or null when unparseable. */
    public fun methodOf(message: String): String? {
        val parsed = RotJson.parse(message) as? RotJson.ParseResult.Ok ?: return null
        val root = parsed.value as? RotValue.MapValue ?: return null
        return (root.entries["method"] as? RotValue.StringValue)?.value
    }
}

public enum class LintSeverity {
    INFO,
    WARNING,
    ERROR,
}

public data class LintIssue(
    public val rule: String,
    public val severity: LintSeverity,
    public val line: Int,
    public val column: Int,
    public val message: String,
    public val fixable: Boolean = false,
)

public data class LintConfig(
    public val maxLineLength: Int = 120,
    public val disabledRules: Set<String> = emptySet(),
)

/**
 * Rotlang linter. Rules:
 *
 * - `trailing-whitespace`, `tab-indent`, `final-newline`, `long-line`:
 *   layout hygiene (all but long-line are autofixable).
 * - `naming`: functions and variables in camelCase, no leading underscore
 *   except the `_` discard.
 * - `unused-variable`: a `let`/`var` never referenced again in its function
 *   (name-based, conservative across shadowing).
 * - `var-never-reassigned`: prefer `let` when a `var` is never assigned.
 * - `boolean-compare`: `x == true` / `x == false` (autofixable for plain
 *   identifiers).
 * - `empty-block`: an empty `{ }` body.
 * - `shadowed-variable`: an inner declaration reusing an outer name in the
 *   same function.
 *
 * [fix] applies the safe textual fixes and returns the new source; it never
 * changes program meaning (fixes are whitespace or `== true` removal on a
 * plain identifier).
 */
public object RotlangLinter {
    public fun lint(
        source: String,
        config: LintConfig = LintConfig(),
    ): List<LintIssue> {
        val issues = mutableListOf<LintIssue>()

        fun report(
            rule: String,
            severity: LintSeverity,
            line: Int,
            column: Int,
            message: String,
            fixable: Boolean = false,
        ) {
            if (rule !in config.disabledRules) {
                issues += LintIssue(rule, severity, line, column, message, fixable)
            }
        }
        val lines = source.split('\n')
        lines.forEachIndexed { index, line ->
            val lineNumber = index + 1
            if (line.isNotEmpty() && line.last().isWhitespace() && line.isNotBlank()) {
                report(
                    "trailing-whitespace",
                    LintSeverity.WARNING,
                    lineNumber,
                    line.trimEnd().length + 1,
                    "Trailing whitespace",
                    fixable = true,
                )
            }
            val leading = line.takeWhile { it == ' ' || it == '\t' }
            if ('\t' in leading) {
                report(
                    "tab-indent",
                    LintSeverity.WARNING,
                    lineNumber,
                    leading.indexOf('\t') + 1,
                    "Tab used for indentation",
                    fixable = true,
                )
            }
            if (line.length > config.maxLineLength) {
                report(
                    "long-line",
                    LintSeverity.WARNING,
                    lineNumber,
                    config.maxLineLength + 1,
                    "Line is ${line.length} characters (max ${config.maxLineLength})",
                )
            }
        }
        if (source.isNotEmpty() && !source.endsWith("\n")) {
            report(
                "final-newline",
                LintSeverity.WARNING,
                lines.size,
                lines.last().length + 1,
                "File does not end with a newline",
                fixable = true,
            )
        }
        val lexed = Lexer(source).tokenize()
        if (lexed.errors.isEmpty()) {
            lintTokens(lexed.tokens, ::report)
        }
        val program = (Rotlang.parse(source) as? ParseResult.Ok)?.program
        if (program != null) {
            lintProgram(program, ::report)
        }
        return issues.sortedWith(compareBy({ it.line }, { it.column }, { it.rule }))
    }

    private fun lintTokens(
        tokens: List<Token>,
        report: (String, LintSeverity, Int, Int, String, Boolean) -> Unit,
    ) {
        for (index in tokens.indices) {
            val token = tokens[index]
            when (token.kind) {
                TokenKind.FN, TokenKind.LET, TokenKind.VAR -> {
                    val next = tokens.getOrNull(index + 1)
                    if (next != null && next.kind == TokenKind.IDENT && next.lexeme != "_") {
                        if (!isCamelCase(next.lexeme)) {
                            report(
                                "naming",
                                LintSeverity.WARNING,
                                next.span.line,
                                next.span.column,
                                "'${next.lexeme}' should be camelCase",
                                false,
                            )
                        }
                    }
                }
                TokenKind.EQ_EQ -> {
                    val next = tokens.getOrNull(index + 1)
                    val previous = tokens.getOrNull(index - 1)
                    if (next != null && (next.kind == TokenKind.TRUE || next.kind == TokenKind.FALSE)) {
                        report(
                            "boolean-compare",
                            LintSeverity.WARNING,
                            token.span.line,
                            token.span.column,
                            "Comparing to ${next.lexeme} is redundant",
                            previous?.kind == TokenKind.IDENT,
                        )
                    }
                }
                TokenKind.LBRACE -> {
                    val next = tokens.getOrNull(index + 1)
                    if (next != null && next.kind == TokenKind.RBRACE) {
                        report(
                            "empty-block",
                            LintSeverity.INFO,
                            token.span.line,
                            token.span.column,
                            "Empty block",
                            false,
                        )
                    }
                }
                else -> Unit
            }
        }
    }

    private fun isCamelCase(name: String): Boolean {
        if (name.isEmpty()) return false
        if (!name.first().isLowerCase() && name.first() != '_') return false
        return '_' !in name.removePrefix("_")
    }

    @Suppress("CyclomaticComplexMethod") // exhaustive dispatch; cf. detekt baseline entries for Checker
    private fun lintProgram(
        program: Program,
        report: (String, LintSeverity, Int, Int, String, Boolean) -> Unit,
    ) {
        val scopes = program.functions.map { it.name to it.body } + ("<init>" to program.body)
        for ((_, body) in scopes) {
            val declarations = mutableListOf<Stmt.Declare>()
            val assigned = mutableSetOf<String>()
            val referenced = mutableSetOf<String>()

            fun scanStatements(statements: List<Stmt>) {
                for (statement in statements) {
                    when (statement) {
                        is Stmt.Declare -> declarations += statement
                        is Stmt.Assign -> assigned += statement.name
                        is Stmt.If -> {
                            scanStatements(statement.thenBody)
                            scanStatements(statement.elseBody)
                        }
                        is Stmt.While -> scanStatements(statement.body)
                        is Stmt.DoWhile -> scanStatements(statement.body)
                        is Stmt.For -> scanStatements(statement.body)
                        is Stmt.Block -> scanStatements(statement.body)
                        is Stmt.TryCatch -> {
                            scanStatements(statement.body)
                            scanStatements(statement.catchBody)
                        }
                        is Stmt.Match -> statement.branches.forEach { scanStatements(it.body) }
                        else -> Unit
                    }
                }
            }
            scanStatements(body)
            AstWalk.forEachExpr(Program(emptyList(), body)) { expr ->
                when (expr) {
                    is Expr.Variable -> referenced += expr.name
                    is Expr.Call -> referenced += expr.name
                    else -> Unit
                }
            }
            val seenNames = mutableSetOf<String>()
            for (declaration in declarations) {
                if (declaration.name != "_" && declaration.name !in referenced) {
                    report(
                        "unused-variable",
                        LintSeverity.WARNING,
                        declaration.span.line,
                        declaration.span.column,
                        "Variable '${declaration.name}' is never used",
                        false,
                    )
                }
                if (declaration.mutable && declaration.name !in assigned) {
                    report(
                        "var-never-reassigned",
                        LintSeverity.INFO,
                        declaration.span.line,
                        declaration.span.column,
                        "'${declaration.name}' is never reassigned; use let",
                        false,
                    )
                }
                if (!seenNames.add(declaration.name) && declaration.name != "_") {
                    report(
                        "shadowed-variable",
                        LintSeverity.INFO,
                        declaration.span.line,
                        declaration.span.column,
                        "'${declaration.name}' shadows an earlier declaration",
                        false,
                    )
                }
            }
        }
    }

    /**
     * Applies safe fixes: trailing whitespace, tab indentation (4 spaces),
     * final newline, and `ident == true` -> `ident` / `ident == false` ->
     * `!ident`. Returns the fixed source; idempotent.
     */
    public fun fix(source: String): String {
        var text = source
        // Boolean-compare fixes first, by token offsets (descending).
        val lexed = Lexer(text).tokenize()
        if (lexed.errors.isEmpty()) {
            val edits = mutableListOf<Triple<Int, Int, String>>()
            val tokens = lexed.tokens
            for (index in tokens.indices) {
                val token = tokens[index]
                if (token.kind != TokenKind.EQ_EQ) continue
                val previous = tokens.getOrNull(index - 1) ?: continue
                val next = tokens.getOrNull(index + 1) ?: continue
                if (previous.kind != TokenKind.IDENT) continue
                if (next.kind != TokenKind.TRUE && next.kind != TokenKind.FALSE) continue
                val replacement = if (next.kind == TokenKind.TRUE) previous.lexeme else "!${previous.lexeme}"
                edits +=
                    Triple(
                        previous.span.offset,
                        next.span.offset + next.span.length,
                        replacement,
                    )
            }
            for ((start, end, replacement) in edits.sortedByDescending { it.first }) {
                text = text.substring(0, start) + replacement + text.substring(end)
            }
        }
        val lines =
            text.split('\n').map { line ->
                val leading = line.takeWhile { it == ' ' || it == '\t' }
                val rest = line.substring(leading.length).trimEnd()
                leading.replace("\t", "    ") + rest
            }
        var fixed = lines.joinToString("\n")
        if (fixed.isNotEmpty() && !fixed.endsWith("\n")) fixed += "\n"
        return fixed
    }
}

/**
 * Source normalisation rules that preserve comments and layout intent,
 * unlike the AST formatter: collapse runs of blank lines, ensure a space
 * after commas, remove space before commas/semicolons, and trim trailing
 * whitespace. Token offsets drive the spacing edits, so string literals and
 * comments are never rewritten.
 */
public object RotlangFormatRules {
    public data class Options(
        public val maxBlankLines: Int = 1,
        public val spaceAfterComma: Boolean = true,
        public val trimTrailingWhitespace: Boolean = true,
        public val finalNewline: Boolean = true,
    )

    @Suppress("CyclomaticComplexMethod") // exhaustive dispatch; cf. detekt baseline entries for Checker
    public fun normalize(
        source: String,
        options: Options = Options(),
    ): String {
        var text = source
        val lexed = Lexer(text).tokenize()
        if (lexed.errors.isEmpty()) {
            val edits = mutableListOf<Triple<Int, Int, String>>()
            val tokens = lexed.tokens
            for (index in tokens.indices) {
                val token = tokens[index]
                val next = tokens.getOrNull(index + 1) ?: continue
                if (next.kind == TokenKind.EOF) continue
                when (token.kind) {
                    TokenKind.COMMA -> {
                        if (options.spaceAfterComma && next.span.line == token.span.line) {
                            val gapStart = token.span.offset + token.span.length
                            if (gapStart < next.span.offset &&
                                text.substring(gapStart, next.span.offset).isEmpty()
                            ) {
                                edits += Triple(gapStart, gapStart, " ")
                            } else if (gapStart == next.span.offset) {
                                edits += Triple(gapStart, gapStart, " ")
                            }
                        }
                    }
                    else -> Unit
                }
                if (next.kind == TokenKind.COMMA || next.kind == TokenKind.SEMICOLON) {
                    val gapStart = token.span.offset + token.span.length
                    if (gapStart < next.span.offset &&
                        text.substring(gapStart, next.span.offset).all { it == ' ' }
                    ) {
                        edits += Triple(gapStart, next.span.offset, "")
                    }
                }
            }
            for ((start, end, replacement) in edits.sortedByDescending { it.first }) {
                text = text.substring(0, start) + replacement + text.substring(end)
            }
        }
        val outLines = mutableListOf<String>()
        var blankRun = 0
        for (rawLine in text.split('\n')) {
            val line = if (options.trimTrailingWhitespace) rawLine.trimEnd() else rawLine
            if (line.isBlank()) {
                blankRun++
                if (blankRun <= options.maxBlankLines) outLines += ""
            } else {
                blankRun = 0
                outLines += line
            }
        }
        var result = outLines.joinToString("\n")
        result = result.trimEnd('\n')
        if (options.finalNewline && result.isNotEmpty()) result += "\n"
        return result
    }

    /** True when [source] already satisfies the rules (normalising is a no-op). */
    public fun isNormalized(
        source: String,
        options: Options = Options(),
    ): Boolean = normalize(source, options) == source
}

/** Documentation for one function: signature plus its leading comment. */
public data class FunctionDoc(
    public val name: String,
    public val signature: String,
    public val summary: String,
    public val parameters: List<String>,
    public val returnType: String,
    public val line: Int,
    public val exported: Boolean,
)

/**
 * Documentation generation for Rotlang modules: extracts function
 * signatures and the `//` comment block directly above each declaration,
 * and renders Markdown or JSON for docs sites and editor hovers.
 */
public object RotlangDocGen {
    public fun extract(source: String): List<FunctionDoc> {
        val program = (Rotlang.parse(source) as? ParseResult.Ok)?.program ?: return emptyList()
        val lines = source.lines()
        return program.functions.map { function ->
            FunctionDoc(
                name = function.name,
                signature = signatureOf(function),
                summary = leadingComment(lines, function.span.line),
                parameters =
                    function.parameters.map { parameter ->
                        val type =
                            parameter.richType?.render()
                                ?: parameter.typeAnnotation?.displayName
                                ?: "Any"
                        "${parameter.name}: $type"
                    },
                returnType =
                    function.richReturnType?.render()
                        ?: function.returnTypeAnnotation?.displayName
                        ?: "Any",
                line = function.span.line,
                exported = function.exported,
            )
        }
    }

    private fun signatureOf(function: FunctionDecl): String {
        val typeParameters =
            if (function.typeParameters.isEmpty()) {
                ""
            } else {
                "<" + function.typeParameters.joinToString(", ") + ">"
            }
        val parameters =
            function.parameters.joinToString(", ") { parameter ->
                val type =
                    parameter.richType?.render()
                        ?: parameter.typeAnnotation?.displayName
                        ?: "Any"
                val default = if (parameter.defaultValue != null) " = …" else ""
                "${parameter.name}: $type$default"
            }
        val returnType =
            function.richReturnType?.render()
                ?: function.returnTypeAnnotation?.displayName
                ?: "Any"
        val exportPrefix = if (function.exported) "export " else ""
        return "${exportPrefix}fn ${function.name}$typeParameters($parameters) -> $returnType"
    }

    private fun leadingComment(
        lines: List<String>,
        declarationLine: Int,
    ): String {
        val commentLines = mutableListOf<String>()
        var index = declarationLine - 2
        while (index >= 0) {
            val trimmed = lines[index].trim()
            if (trimmed.startsWith("//")) {
                commentLines += trimmed.removePrefix("//").trim()
                index--
            } else {
                break
            }
        }
        return commentLines.reversed().joinToString(" ")
    }

    /** Markdown reference: one section per function, exported ones first. */
    public fun renderMarkdown(
        source: String,
        title: String = "Rotlang module",
    ): String {
        val docs =
            extract(source).sortedWith(
                compareByDescending<FunctionDoc> { it.exported }.thenBy { it.name },
            )
        return buildString {
            append("# ").append(title).append("\n")
            for (doc in docs) {
                append("\n## `").append(doc.name).append("`\n\n")
                append("```rotlang\n").append(doc.signature).append("\n```\n")
                if (doc.summary.isNotEmpty()) {
                    append("\n").append(doc.summary).append("\n")
                }
                if (doc.parameters.isNotEmpty()) {
                    append("\nParameters: ")
                        .append(doc.parameters.joinToString(", ") { "`$it`" })
                        .append("\n")
                }
                append("\nReturns: `").append(doc.returnType).append("`\n")
            }
        }
    }

    /** JSON form (array of function objects) for tooling consumption. */
    public fun renderJson(source: String): String {
        val docs = extract(source)
        val value =
            RotValue.ListValue(
                docs.map { doc ->
                    RotValue.MapValue(
                        linkedMapOf(
                            "name" to RotValue.StringValue(doc.name),
                            "signature" to RotValue.StringValue(doc.signature),
                            "summary" to RotValue.StringValue(doc.summary),
                            "parameters" to
                                RotValue.ListValue(
                                    doc.parameters.map { RotValue.StringValue(it) },
                                ),
                            "returnType" to RotValue.StringValue(doc.returnType),
                            "line" to RotValue.IntValue(doc.line.toLong()),
                            "exported" to RotValue.BoolValue(doc.exported),
                        ),
                    )
                },
            )
        return RotJson.pretty(value)
    }
}

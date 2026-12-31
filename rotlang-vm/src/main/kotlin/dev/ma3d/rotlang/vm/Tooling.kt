package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry

/**
 * Rotlang tooling (Phase 4): a token-based formatter, document symbols and
 * diagnostics suitable for an LSP server, and a budget-stepping debugger
 * facade over the sandbox instruction limit.
 *
 * Honest limits: the formatter re-indents by brace depth and normalizes
 * spacing around operators; it does not reflow expressions or preserve
 * comments (comments are not tokens). The debugger steps by instruction
 * budget and reports structured VM errors; it does not expose live frames
 * or breakpoints inside a running call. No LSP transport is bundled; the
 * symbol/diagnostic models are the payloads a transport would send.
 */
public object RotlangFormatter {
    /** Formats [source]; returns null when lexing fails. Idempotent. */
    public fun format(
        source: String,
        indent: String = "    ",
    ): String? {
        val lexed = Lexer(source).tokenize()
        if (lexed.errors.isNotEmpty()) return null
        val out = StringBuilder()
        var depth = 0
        var lineStart = true
        var previous: TokenKind? = null

        fun newline() {
            out.append('\n')
            lineStart = true
        }
        for (token in lexed.tokens) {
            when (token.kind) {
                TokenKind.EOF -> Unit
                TokenKind.RBRACE -> {
                    depth = (depth - 1).coerceAtLeast(0)
                    if (!lineStart) newline()
                    out.append(indent.repeat(depth)).append('}')
                    lineStart = false
                    previous = token.kind
                }
                TokenKind.LBRACE -> {
                    if (!lineStart) out.append(' ')
                    out.append('{')
                    depth++
                    newline()
                    previous = token.kind
                }
                TokenKind.SEMICOLON -> {
                    newline()
                    previous = token.kind
                }
                else -> {
                    if (lineStart) {
                        out.append(indent.repeat(depth))
                        lineStart = false
                    } else if (needsSpace(previous, token.kind)) {
                        out.append(' ')
                    }
                    out.append(token.lexeme)
                    previous = token.kind
                }
            }
        }
        val text = out.toString().trimEnd()
        return if (text.isEmpty()) "" else text + "\n"
    }

    private fun needsSpace(
        previous: TokenKind?,
        kind: TokenKind,
    ): Boolean {
        if (previous == null) return false
        if (kind in setOf(TokenKind.RPAREN, TokenKind.RBRACKET, TokenKind.COMMA, TokenKind.DOT, TokenKind.COLON)) {
            return false
        }
        if (previous in setOf(TokenKind.LPAREN, TokenKind.LBRACKET, TokenKind.DOT)) return false
        if (kind == TokenKind.LPAREN && previous == TokenKind.IDENT) return false
        if (kind == TokenKind.LBRACKET && previous == TokenKind.IDENT) return false
        return true
    }
}

/** One document symbol for LSP `textDocument/documentSymbol`. */
public data class DocumentSymbol(
    public val name: String,
    public val kind: String,
    public val line: Int,
    public val column: Int,
)

/** One diagnostic for LSP `textDocument/publishDiagnostics`. */
public data class Diagnostic(
    public val message: String,
    public val line: Int,
    public val column: Int,
    public val severity: String = "error",
)

public object RotlangLanguageService {
    /** Top-level fn/let/var symbols with 1-based positions. */
    public fun documentSymbols(source: String): List<DocumentSymbol> {
        val tokens = Lexer(source).tokenize().tokens
        val symbols = mutableListOf<DocumentSymbol>()
        var depth = 0
        for (i in tokens.indices) {
            val token = tokens[i]
            when (token.kind) {
                TokenKind.LBRACE -> depth++
                TokenKind.RBRACE -> depth = (depth - 1).coerceAtLeast(0)
                TokenKind.FN, TokenKind.LET, TokenKind.VAR -> {
                    if (depth == 0) {
                        val next = tokens.getOrNull(i + 1)
                        if (next != null && next.kind == TokenKind.IDENT) {
                            symbols +=
                                DocumentSymbol(
                                    name = next.lexeme,
                                    kind =
                                        when (token.kind) {
                                            TokenKind.FN -> "function"
                                            TokenKind.LET -> "constant"
                                            else -> "variable"
                                        },
                                    line = next.span.line,
                                    column = next.span.column,
                                )
                        }
                    }
                }
                else -> Unit
            }
        }
        return symbols
    }

    /** Compile diagnostics against [host]; empty when the script is clean. */
    public fun diagnostics(
        source: String,
        host: HostRegistry,
    ): List<Diagnostic> =
        when (val result = Rotlang.compile(source, host)) {
            is CompileResult.Ok -> emptyList()
            is CompileResult.Failed ->
                result.errors.map { error ->
                    Diagnostic(
                        message = error.message,
                        line = error.span?.line ?: 1,
                        column = error.span?.column ?: 1,
                    )
                }
        }

    /** Hover text for the identifier at 1-based [line]/[column], if known. */
    public fun hover(
        source: String,
        line: Int,
        column: Int,
    ): String? {
        val tokens = Lexer(source).tokenize().tokens
        val token =
            tokens.firstOrNull {
                it.kind == TokenKind.IDENT &&
                    it.span.line == line &&
                    column >= it.span.column &&
                    column < it.span.column + it.lexeme.length
            } ?: return null
        val symbol = documentSymbols(source).firstOrNull { it.name == token.lexeme }
        return if (symbol != null) {
            "${symbol.kind} ${symbol.name} (declared at ${symbol.line}:${symbol.column})"
        } else {
            "identifier ${token.lexeme}"
        }
    }
}

/**
 * Budget-stepping debugger facade: runs a script function with a small
 * instruction budget so a host can single-step by re-running with a larger
 * budget and comparing outcomes. Deterministic scripts make this sound;
 * host side effects repeat on each re-run, which callers must account for.
 */
public class RotlangDebugger(
    private val host: HostRegistry,
) {
    public data class StepOutcome(
        public val budget: Long,
        public val finished: Boolean,
        public val result: VmResult,
    )

    public fun runWithBudget(
        source: String,
        function: String,
        arguments: List<dev.ma3d.rotlang.RotValue> = emptyList(),
        budget: Long,
    ): StepOutcome {
        val module = ScriptModule(host, VmLimits(maxInstructions = budget))
        return when (val load = module.load(source)) {
            is LoadResult.Ok -> {
                val result = module.call(function, arguments)
                StepOutcome(budget, result is VmResult.Ok, result)
            }
            is LoadResult.CompileFailed ->
                StepOutcome(
                    budget,
                    false,
                    VmResult.Err(
                        VmError.NotLoaded(load.errors.firstOrNull()?.message ?: "compile failed"),
                        load.errors.firstOrNull()?.span,
                        0,
                    ),
                )
            is LoadResult.RuntimeFailed ->
                StepOutcome(
                    budget,
                    false,
                    VmResult.Err(load.error, load.span, 0),
                )
        }
    }
}

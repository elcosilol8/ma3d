package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.RotValue

/** Token categories produced by [Lexer]. */
public enum class TokenKind {
    INT_LITERAL,
    FLOAT_LITERAL,
    STRING_LITERAL,
    IDENT,
    LET,
    VAR,
    FN,
    IF,
    ELSE,
    WHILE,
    FOR,
    IN,
    RETURN,
    BREAK,
    CONTINUE,
    TRUE,
    FALSE,
    PLUS,
    MINUS,
    STAR,
    SLASH,
    PERCENT,
    EQ_EQ,
    NOT_EQ,
    LT,
    LT_EQ,
    GT,
    GT_EQ,
    AND_AND,
    OR_OR,
    BANG,
    ASSIGN,
    PLUS_ASSIGN,
    MINUS_ASSIGN,
    STAR_ASSIGN,
    SLASH_ASSIGN,
    PERCENT_ASSIGN,
    DOT_DOT,
    ARROW,
    LPAREN,
    RPAREN,
    LBRACE,
    RBRACE,
    LBRACKET,
    RBRACKET,
    COMMA,
    COLON,
    SEMICOLON,
    DOT,
    EOF,
    NULL,
    TRY,
    CATCH,
    THROW,
    IMPORT,
    FROM,
    AS,
    EXPORT,
    MATCH,
    YIELD,
    IS,
    DO,
    QUESTION,
    QUESTION_DOT,
    ELVIS,
    AMP,
    PIPE,
    CARET,
    TILDE,
    SHL,
    SHR,
    STAR_STAR,
    PLUS_PLUS,
    MINUS_MINUS,
    DOT_DOT_LT,
    FAT_ARROW,
    PIPE_GT,
    ELLIPSIS,
}

/** One lexed token. [literal] carries the decoded value for literal tokens. */
public data class Token(
    public val kind: TokenKind,
    public val lexeme: String,
    public val span: SourceSpan,
    public val literal: RotValue?,
)

/** Lexer output: tokens (always terminated by EOF) plus every error found. */
public data class LexResult(
    public val tokens: List<Token>,
    public val errors: List<ScriptError>,
)

/**
 * Rotlang lexer for the implemented subset.
 *
 * Supports `//` line comments, nesting `/* */` block comments, decimal, hex,
 * binary and octal integers with `_` separators, floats (`1.5`, `1e3`, `2.0f`),
 * strings with escapes, string templates (`"hp=$hp/${hp * 2}"`, desugared to
 * concatenation with `str(...)` at lex time), raw triple-quoted strings, char
 * literals (one-character strings), identifiers `[A-Za-z_][A-Za-z0-9_]*` and
 * the keywords `let val var fn fun if else while do for in return break
 * continue true false null and or not try catch throw import from as export
 * match when yield is`. Lexical errors are collected and lexing continues
 * where possible so callers can report more than one problem.
 */
public class Lexer(
    private val source: String,
) {
    private var offset: Int = 0
    private var line: Int = 1
    private var column: Int = 1
    private val tokens: MutableList<Token> = mutableListOf()
    private val errors: MutableList<ScriptError> = mutableListOf()

    public fun tokenize(): LexResult {
        while (!atEnd()) {
            val c = peek()
            when {
                c == ' ' || c == '\t' || c == '\r' -> advance()
                c == '\n' -> advanceLine()
                c == '/' && peekAt(1) == '/' -> skipLineComment()
                c == '/' && peekAt(1) == '*' -> skipBlockComment()
                c.isDigit() -> lexNumber()
                c == '"' && peekAt(1) == '"' && peekAt(2) == '"' -> lexRawString()
                c == '"' -> lexString()
                c == '\'' -> lexCharLiteral()
                c.isLetter() || c == '_' -> lexIdentifier()
                else -> lexSymbol()
            }
        }
        tokens += Token(TokenKind.EOF, "", spanAt(line, column, offset, 0), null)
        return LexResult(tokens.toList(), errors.toList())
    }

    private fun atEnd(): Boolean = offset >= source.length

    private fun peek(): Char = if (atEnd()) '\u0000' else source[offset]

    private fun peekAt(distance: Int): Char = if (offset + distance >= source.length) '\u0000' else source[offset + distance]

    private fun advance(): Char {
        val c = source[offset]
        offset++
        column++
        return c
    }

    private fun advanceLine() {
        offset++
        line++
        column = 1
    }

    private fun spanAt(
        startLine: Int,
        startColumn: Int,
        startOffset: Int,
        length: Int,
    ): SourceSpan = SourceSpan(startLine, startColumn, startOffset, length)

    private fun error(
        message: String,
        startLine: Int,
        startColumn: Int,
        startOffset: Int,
        length: Int,
    ) {
        errors += ScriptError(ErrorKind.LEX, message, spanAt(startLine, startColumn, startOffset, length))
    }

    private fun skipLineComment() {
        while (!atEnd() && peek() != '\n') advance()
    }

    private fun skipBlockComment() {
        val startLine = line
        val startColumn = column
        val startOffset = offset
        var depth = 0
        while (!atEnd()) {
            when {
                peek() == '/' && peekAt(1) == '*' -> {
                    depth++
                    advance()
                    advance()
                }
                peek() == '*' && peekAt(1) == '/' -> {
                    depth--
                    advance()
                    advance()
                    if (depth == 0) return
                }
                peek() == '\n' -> advanceLine()
                else -> advance()
            }
        }
        error("Unterminated block comment", startLine, startColumn, startOffset, offset - startOffset)
    }

    private fun lexNumber() {
        val startLine = line
        val startColumn = column
        val startOffset = offset
        var isFloat = false
        if (peek() == '0' && (peekAt(1) == 'x' || peekAt(1) == 'X')) {
            advance()
            advance()
            val digitsStart = offset
            while (!atEnd() && (peek().isDigit() || peek() in 'a'..'f' || peek() in 'A'..'F' || peek() == '_')) {
                advance()
            }
            val text = source.substring(startOffset, offset)
            val digits = source.substring(digitsStart, offset).replace("_", "")
            val value = digits.toLongOrNull(16)
            if (value == null) {
                error("Invalid hex integer literal '$text'", startLine, startColumn, startOffset, text.length)
                tokens +=
                    Token(
                        TokenKind.INT_LITERAL,
                        text,
                        spanAt(startLine, startColumn, startOffset, text.length),
                        RotValue.IntValue(0),
                    )
            } else {
                tokens +=
                    Token(
                        TokenKind.INT_LITERAL,
                        text,
                        spanAt(startLine, startColumn, startOffset, text.length),
                        RotValue.IntValue(value),
                    )
            }
            return
        }
        if (peek() == '0' &&
            (
                peekAt(1) == 'b' ||
                    peekAt(1) == 'B' ||
                    peekAt(1) == 'o' ||
                    peekAt(1) == 'O'
            )
        ) {
            val radix = if (peekAt(1) == 'b' || peekAt(1) == 'B') 2 else 8
            advance()
            advance()
            val digitsStart = offset
            while (!atEnd() && (peek().isDigit() || peek() == '_')) advance()
            val text = source.substring(startOffset, offset)
            val digits = source.substring(digitsStart, offset).replace("_", "")
            val value = digits.toLongOrNull(radix)
            if (value == null) {
                error(
                    "Invalid ${if (radix == 2) "binary" else "octal"} integer literal '$text'",
                    startLine,
                    startColumn,
                    startOffset,
                    text.length,
                )
                tokens +=
                    Token(
                        TokenKind.INT_LITERAL,
                        text,
                        spanAt(startLine, startColumn, startOffset, text.length),
                        RotValue.IntValue(0),
                    )
            } else {
                tokens +=
                    Token(
                        TokenKind.INT_LITERAL,
                        text,
                        spanAt(startLine, startColumn, startOffset, text.length),
                        RotValue.IntValue(value),
                    )
            }
            return
        }
        while (!atEnd() && (peek().isDigit() || peek() == '_')) advance()
        // Fraction: '.' only when a digit follows, so `0..10` lexes as range.
        if (peek() == '.' && peekAt(1).isDigit()) {
            isFloat = true
            advance()
            while (!atEnd() && (peek().isDigit() || peek() == '_')) advance()
        }
        if (peek() == 'e' || peek() == 'E') {
            val next = peekAt(1)
            val afterSign = peekAt(2)
            if (next.isDigit() || ((next == '+' || next == '-') && afterSign.isDigit())) {
                isFloat = true
                advance()
                if (peek() == '+' || peek() == '-') advance()
                while (!atEnd() && peek().isDigit()) advance()
            }
        }
        if (peek() == 'f' || peek() == 'F') {
            isFloat = true
            advance()
        }
        val text = source.substring(startOffset, offset)
        val span = spanAt(startLine, startColumn, startOffset, text.length)
        val cleaned = text.replace("_", "").removeSuffix("f").removeSuffix("F")
        if (isFloat) {
            val value = cleaned.toDoubleOrNull()
            if (value == null) {
                error("Invalid float literal '$text'", startLine, startColumn, startOffset, text.length)
                tokens += Token(TokenKind.FLOAT_LITERAL, text, span, RotValue.FloatValue(0.0))
            } else {
                tokens += Token(TokenKind.FLOAT_LITERAL, text, span, RotValue.FloatValue(value))
            }
        } else {
            val value = cleaned.toLongOrNull()
            if (value == null) {
                error("Integer literal '$text' is out of range", startLine, startColumn, startOffset, text.length)
                tokens += Token(TokenKind.INT_LITERAL, text, span, RotValue.IntValue(0))
            } else {
                tokens += Token(TokenKind.INT_LITERAL, text, span, RotValue.IntValue(value))
            }
        }
    }

    /**
     * Lexes a string literal. Templates (`$name`, `${expr}`) desugar at lex
     * time into `( "part" + str(expr) + "part" )` synthetic tokens, so the
     * parser and every later stage see plain concatenation.
     */
    private fun lexString() {
        val startLine = line
        val startColumn = column
        val startOffset = offset
        advance() // opening quote
        val builder = StringBuilder()
        var terminated = false
        var templateStarted = false

        fun flushPart() {
            val part = builder.toString()
            builder.clear()
            if (!templateStarted) {
                tokens +=
                    Token(
                        TokenKind.LPAREN,
                        "(",
                        spanAt(startLine, startColumn, startOffset, 1),
                        null,
                    )
                templateStarted = true
            } else {
                tokens += Token(TokenKind.PLUS, "+", spanAt(line, column, offset, 1), null)
            }
            tokens +=
                Token(
                    TokenKind.STRING_LITERAL,
                    part,
                    spanAt(startLine, startColumn, startOffset, 1),
                    RotValue.StringValue(part),
                )
        }

        fun emitTemplateExpr(
            innerTokens: List<Token>,
            atLine: Int,
            atColumn: Int,
            atOffset: Int,
        ) {
            flushPart()
            val span = spanAt(atLine, atColumn, atOffset, 2)
            tokens += Token(TokenKind.PLUS, "+", span, null)
            tokens += Token(TokenKind.IDENT, "str", span, null)
            tokens += Token(TokenKind.LPAREN, "(", span, null)
            tokens += innerTokens
            tokens += Token(TokenKind.RPAREN, ")", span, null)
        }

        while (!atEnd()) {
            val c = peek()
            when {
                c == '"' -> {
                    advance()
                    terminated = true
                    break
                }
                c == '\n' -> break
                c == '$' && peekAt(1) == '{' -> {
                    val atLine = line
                    val atColumn = column
                    val atOffset = offset
                    advance()
                    advance()
                    val innerStart = offset
                    val innerEnd = scanTemplateExprEnd(innerStart)
                    if (innerEnd < 0) {
                        error("Unterminated string template expression", atLine, atColumn, atOffset, 2)
                        offset = source.length
                        break
                    }
                    val innerSource = source.substring(innerStart, innerEnd)
                    val inner = Lexer(innerSource).tokenize()
                    for (innerError in inner.errors) {
                        val span = innerError.span
                        errors +=
                            ScriptError(
                                ErrorKind.LEX,
                                innerError.message,
                                if (span == null) {
                                    null
                                } else {
                                    spanAt(
                                        atLine + span.line - 1,
                                        if (span.line == 1) atColumn + 2 + span.column - 1 else span.column,
                                        atOffset + 2 + span.offset,
                                        span.length,
                                    )
                                },
                            )
                    }
                    val shifted =
                        inner.tokens.filter { it.kind != TokenKind.EOF }.map { token ->
                            token.copy(
                                span =
                                    spanAt(
                                        atLine + token.span.line - 1,
                                        if (token.span.line == 1) {
                                            atColumn + 2 + token.span.column - 1
                                        } else {
                                            token.span.column
                                        },
                                        atOffset + 2 + token.span.offset,
                                        token.span.length,
                                    ),
                            )
                        }
                    // Advance the outer cursor over the whole ${...} slice.
                    while (offset <= innerEnd && !atEnd()) {
                        if (peek() == '\n') advanceLine() else advance()
                    }
                    emitTemplateExpr(shifted, atLine, atColumn, atOffset)
                }
                c == '$' && (peekAt(1).isLetter() || peekAt(1) == '_') -> {
                    val atLine = line
                    val atColumn = column
                    val atOffset = offset
                    advance() // $
                    val nameStart = offset
                    while (!atEnd() && (peek().isLetterOrDigit() || peek() == '_')) advance()
                    val name = source.substring(nameStart, offset)
                    emitTemplateExpr(
                        listOf(
                            Token(
                                TokenKind.IDENT,
                                name,
                                spanAt(atLine, atColumn + 1, atOffset + 1, name.length),
                                null,
                            ),
                        ),
                        atLine,
                        atColumn,
                        atOffset,
                    )
                }
                c == '\\' -> {
                    advance()
                    if (atEnd()) break
                    when (val esc = advance()) {
                        'n' -> builder.append('\n')
                        't' -> builder.append('\t')
                        'r' -> builder.append('\r')
                        '"' -> builder.append('"')
                        '\\' -> builder.append('\\')
                        '$' -> builder.append('$')
                        '\'' -> builder.append('\'')
                        'u' -> {
                            val hex =
                                if (offset + 4 <= source.length) {
                                    source.substring(offset, offset + 4)
                                } else {
                                    ""
                                }
                            val code = hex.toIntOrNull(16)
                            if (code == null) {
                                error("Invalid unicode escape '\\u$hex'", line, column - 2, offset - 2, 6)
                            } else {
                                builder.append(code.toChar())
                                repeat(4) { advance() }
                            }
                        }
                        else -> {
                            error("Unknown escape sequence '\\$esc'", line, column - 2, offset - 2, 2)
                            builder.append(esc)
                        }
                    }
                }
                else -> builder.append(advance())
            }
        }
        val text = source.substring(startOffset, offset)
        if (!terminated) {
            error("Unterminated string literal", startLine, startColumn, startOffset, text.length)
        }
        if (templateStarted) {
            flushPart()
            tokens += Token(TokenKind.RPAREN, ")", spanAt(line, column, offset, 1), null)
        } else {
            tokens +=
                Token(
                    TokenKind.STRING_LITERAL,
                    text,
                    spanAt(startLine, startColumn, startOffset, text.length),
                    RotValue.StringValue(builder.toString()),
                )
        }
    }

    /** Finds the index of the `}` closing a template expression starting at [from]. */
    private fun scanTemplateExprEnd(from: Int): Int {
        var depth = 1
        var i = from
        while (i < source.length) {
            when (source[i]) {
                '"' -> {
                    i++
                    while (i < source.length && source[i] != '"' && source[i] != '\n') {
                        if (source[i] == '\\') i++
                        i++
                    }
                    if (i < source.length && source[i] == '"') i++
                }
                '\'' -> {
                    i++
                    while (i < source.length && source[i] != '\'' && source[i] != '\n') {
                        if (source[i] == '\\') i++
                        i++
                    }
                    if (i < source.length && source[i] == '\'') i++
                }
                '{' -> {
                    depth++
                    i++
                }
                '}' -> {
                    depth--
                    if (depth == 0) return i
                    i++
                }
                else -> i++
            }
        }
        return -1
    }

    /** Raw triple-quoted string: no escapes, no templates, may span lines. */
    private fun lexRawString() {
        val startLine = line
        val startColumn = column
        val startOffset = offset
        advance()
        advance()
        advance()
        val builder = StringBuilder()
        var terminated = false
        while (!atEnd()) {
            if (peek() == '"' && peekAt(1) == '"' && peekAt(2) == '"') {
                advance()
                advance()
                advance()
                terminated = true
                break
            }
            if (peek() == '\n') {
                builder.append('\n')
                advanceLine()
            } else {
                builder.append(advance())
            }
        }
        val text = source.substring(startOffset, offset)
        if (!terminated) {
            error("Unterminated raw string literal", startLine, startColumn, startOffset, text.length)
        }
        tokens +=
            Token(
                TokenKind.STRING_LITERAL,
                text,
                spanAt(startLine, startColumn, startOffset, text.length),
                RotValue.StringValue(builder.toString()),
            )
    }

    /** Char literal `'a'` / `'\n'`: a one-character string value. */
    private fun lexCharLiteral() {
        val startLine = line
        val startColumn = column
        val startOffset = offset
        advance() // opening '
        val builder = StringBuilder()
        var terminated = false
        while (!atEnd()) {
            val c = peek()
            when {
                c == '\'' -> {
                    advance()
                    terminated = true
                    break
                }
                c == '\n' -> break
                c == '\\' -> {
                    advance()
                    if (atEnd()) break
                    when (val esc = advance()) {
                        'n' -> builder.append('\n')
                        't' -> builder.append('\t')
                        'r' -> builder.append('\r')
                        '\'' -> builder.append('\'')
                        '\\' -> builder.append('\\')
                        else -> {
                            error("Unknown escape sequence '\\$esc'", line, column - 2, offset - 2, 2)
                            builder.append(esc)
                        }
                    }
                }
                else -> builder.append(advance())
            }
        }
        val text = source.substring(startOffset, offset)
        if (!terminated) {
            error("Unterminated char literal", startLine, startColumn, startOffset, text.length)
        } else if (builder.length != 1) {
            error(
                "Char literal must contain exactly one character, got ${builder.length}",
                startLine,
                startColumn,
                startOffset,
                text.length,
            )
        }
        tokens +=
            Token(
                TokenKind.STRING_LITERAL,
                text,
                spanAt(startLine, startColumn, startOffset, text.length),
                RotValue.StringValue(builder.toString()),
            )
    }

    private fun lexIdentifier() {
        val startLine = line
        val startColumn = column
        val startOffset = offset
        while (!atEnd() && (peek().isLetterOrDigit() || peek() == '_')) advance()
        val text = source.substring(startOffset, offset)
        val kind = KEYWORDS[text] ?: TokenKind.IDENT
        tokens += Token(kind, text, spanAt(startLine, startColumn, startOffset, text.length), null)
    }

    private fun lexSymbol() {
        val startLine = line
        val startColumn = column
        val startOffset = offset
        val three = if (offset + 2 < source.length) source.substring(offset, offset + 3) else ""
        val threeKind = THREE_CHAR[three]
        if (threeKind != null) {
            advance()
            advance()
            advance()
            tokens += Token(threeKind, three, spanAt(startLine, startColumn, startOffset, 3), null)
            return
        }
        val two = if (offset + 1 < source.length) source.substring(offset, offset + 2) else ""
        val twoKind = TWO_CHAR[two]
        if (twoKind != null) {
            advance()
            advance()
            tokens += Token(twoKind, two, spanAt(startLine, startColumn, startOffset, 2), null)
            return
        }
        val c = advance()
        val kind = ONE_CHAR[c]
        if (kind == null) {
            error("Unexpected character '$c'", startLine, startColumn, startOffset, 1)
        } else {
            tokens += Token(kind, c.toString(), spanAt(startLine, startColumn, startOffset, 1), null)
        }
    }

    private companion object {
        val KEYWORDS: Map<String, TokenKind> =
            mapOf(
                "let" to TokenKind.LET,
                "val" to TokenKind.LET,
                "var" to TokenKind.VAR,
                "fn" to TokenKind.FN,
                "fun" to TokenKind.FN,
                "if" to TokenKind.IF,
                "else" to TokenKind.ELSE,
                "while" to TokenKind.WHILE,
                "for" to TokenKind.FOR,
                "in" to TokenKind.IN,
                "return" to TokenKind.RETURN,
                "break" to TokenKind.BREAK,
                "continue" to TokenKind.CONTINUE,
                "true" to TokenKind.TRUE,
                "false" to TokenKind.FALSE,
                "and" to TokenKind.AND_AND,
                "or" to TokenKind.OR_OR,
                "not" to TokenKind.BANG,
                "null" to TokenKind.NULL,
                "try" to TokenKind.TRY,
                "catch" to TokenKind.CATCH,
                "throw" to TokenKind.THROW,
                "import" to TokenKind.IMPORT,
                "from" to TokenKind.FROM,
                "as" to TokenKind.AS,
                "export" to TokenKind.EXPORT,
                "match" to TokenKind.MATCH,
                "when" to TokenKind.MATCH,
                "yield" to TokenKind.YIELD,
                "is" to TokenKind.IS,
                "do" to TokenKind.DO,
            )
        val THREE_CHAR: Map<String, TokenKind> =
            mapOf(
                "..." to TokenKind.ELLIPSIS,
                "..<" to TokenKind.DOT_DOT_LT,
            )
        val TWO_CHAR: Map<String, TokenKind> =
            mapOf(
                "?." to TokenKind.QUESTION_DOT,
                "?:" to TokenKind.ELVIS,
                "=>" to TokenKind.FAT_ARROW,
                "|>" to TokenKind.PIPE_GT,
                "**" to TokenKind.STAR_STAR,
                "++" to TokenKind.PLUS_PLUS,
                "--" to TokenKind.MINUS_MINUS,
                "<<" to TokenKind.SHL,
                ">>" to TokenKind.SHR,
                "==" to TokenKind.EQ_EQ,
                "!=" to TokenKind.NOT_EQ,
                "<=" to TokenKind.LT_EQ,
                ">=" to TokenKind.GT_EQ,
                "&&" to TokenKind.AND_AND,
                "||" to TokenKind.OR_OR,
                "+=" to TokenKind.PLUS_ASSIGN,
                "-=" to TokenKind.MINUS_ASSIGN,
                "*=" to TokenKind.STAR_ASSIGN,
                "/=" to TokenKind.SLASH_ASSIGN,
                "%=" to TokenKind.PERCENT_ASSIGN,
                ".." to TokenKind.DOT_DOT,
                "->" to TokenKind.ARROW,
            )
        val ONE_CHAR: Map<Char, TokenKind> =
            mapOf(
                '+' to TokenKind.PLUS,
                '-' to TokenKind.MINUS,
                '*' to TokenKind.STAR,
                '/' to TokenKind.SLASH,
                '%' to TokenKind.PERCENT,
                '<' to TokenKind.LT,
                '>' to TokenKind.GT,
                '!' to TokenKind.BANG,
                '=' to TokenKind.ASSIGN,
                '(' to TokenKind.LPAREN,
                ')' to TokenKind.RPAREN,
                '{' to TokenKind.LBRACE,
                '}' to TokenKind.RBRACE,
                '[' to TokenKind.LBRACKET,
                ']' to TokenKind.RBRACKET,
                ',' to TokenKind.COMMA,
                ':' to TokenKind.COLON,
                ';' to TokenKind.SEMICOLON,
                '.' to TokenKind.DOT,
                '?' to TokenKind.QUESTION,
                '&' to TokenKind.AMP,
                '|' to TokenKind.PIPE,
                '^' to TokenKind.CARET,
                '~' to TokenKind.TILDE,
            )
    }
}

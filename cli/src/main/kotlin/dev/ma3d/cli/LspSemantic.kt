package dev.ma3d.cli

/**
 * Advanced LSP features for Rotlang: semantic tokens (delta-encoded per the
 * LSP specification), inlay hints, code lenses, workspace symbols and
 * refactorings (extract/inline variable, organize imports, rename
 * validation). Everything operates on source text with a small Rotlang
 * lexer, so it works in the stdio server without a full type-check pass and
 * is unit-testable without spawning the server.
 */
public data class SourcePosition(
    public val line: Int,
    public val character: Int,
)

public data class SourceRange(
    public val start: SourcePosition,
    public val end: SourcePosition,
) {
    public fun contains(position: SourcePosition): Boolean {
        if (position.line < start.line || position.line > end.line) return false
        if (position.line == start.line && position.character < start.character) return false
        if (position.line == end.line && position.character > end.character) return false
        return true
    }
}

public data class TextEdit(
    public val range: SourceRange,
    public val newText: String,
)

public object TextEdits {
    /** Applies non-overlapping edits; throws when they overlap. */
    public fun apply(
        source: String,
        edits: List<TextEdit>,
    ): String {
        if (edits.isEmpty()) return source
        val lineStarts = lineStartOffsets(source)

        fun offset(position: SourcePosition): Int {
            val lineStart = lineStarts.getOrElse(position.line) { source.length }
            return minOf(source.length, lineStart + position.character)
        }
        val sorted = edits.sortedByDescending { offset(it.range.start) }
        var previousStart = Int.MAX_VALUE
        var result = source
        for (edit in sorted) {
            val start = offset(edit.range.start)
            val end = offset(edit.range.end)
            require(start <= end) { "edit range is inverted" }
            require(end <= previousStart) { "edits overlap" }
            previousStart = start
            result = result.substring(0, start) + edit.newText + result.substring(end)
        }
        return result
    }

    public fun lineStartOffsets(source: String): List<Int> {
        val starts = mutableListOf(0)
        for ((index, char) in source.withIndex()) {
            if (char == '\n') starts.add(index + 1)
        }
        return starts
    }

    public fun positionAt(
        source: String,
        offset: Int,
    ): SourcePosition {
        val clamped = offset.coerceIn(0, source.length)
        var line = 0
        var lineStart = 0
        for (index in 0 until clamped) {
            if (source[index] == '\n') {
                line++
                lineStart = index + 1
            }
        }
        return SourcePosition(line, clamped - lineStart)
    }

    public fun offsetAt(
        source: String,
        position: SourcePosition,
    ): Int {
        val starts = lineStartOffsets(source)
        val lineStart = starts.getOrElse(position.line) { source.length }
        return minOf(source.length, lineStart + position.character)
    }
}

public enum class RotlangTokenKind {
    KEYWORD,
    TYPE,
    FUNCTION,
    VARIABLE,
    PARAMETER,
    PROPERTY,
    NUMBER,
    STRING,
    COMMENT,
    OPERATOR,
    NAMESPACE,
    ENUM_MEMBER,
    DECORATOR,
}

public data class LexedToken(
    public val text: String,
    public val kind: RotlangTokenKind,
    public val offset: Int,
    public val line: Int,
    public val character: Int,
) {
    public val range: SourceRange
        get() = SourceRange(SourcePosition(line, character), SourcePosition(line, character + text.length))
}

/** Small Rotlang lexer shared by the advanced LSP features. */
public object RotlangLexer {
    public val KEYWORDS: Set<String> =
        setOf(
            "fun",
            "val",
            "var",
            "class",
            "data",
            "sealed",
            "enum",
            "object",
            "interface",
            "if",
            "else",
            "when",
            "for",
            "while",
            "do",
            "return",
            "break",
            "continue",
            "import",
            "package",
            "public",
            "private",
            "internal",
            "protected",
            "override",
            "open",
            "final",
            "abstract",
            "suspend",
            "inline",
            "reified",
            "out",
            "in",
            "is",
            "as",
            "null",
            "true",
            "false",
            "this",
            "super",
            "try",
            "catch",
            "finally",
            "throw",
            "init",
            "constructor",
            "companion",
            "lateinit",
            "by",
            "get",
            "set",
            "where",
            "typealias",
            "operator",
            "infix",
            "tailrec",
            "external",
            "const",
            "scene",
            "entity",
            "component",
            "system",
            "shader",
            "uniform",
            "varying",
        )

    private val TYPE_HINTS: Set<String> =
        setOf(
            "Int",
            "Long",
            "Float",
            "Double",
            "Boolean",
            "String",
            "Unit",
            "Byte",
            "Short",
            "Char",
            "Vec2",
            "Vec3",
            "Vec4",
            "Quat",
            "Mat3",
            "Mat4",
            "Color",
            "List",
            "Map",
            "Set",
            "Array",
            "Result",
            "Option",
            "Duration",
        )

    @Suppress("LongMethod", "CyclomaticComplexMethod") // exhaustive lexer dispatch over token kinds
    public fun lex(source: String): List<LexedToken> {
        val tokens = mutableListOf<LexedToken>()
        var index = 0
        var line = 0
        var lineStart = 0

        fun addToken(
            text: String,
            kind: RotlangTokenKind,
            offset: Int,
        ) {
            tokens.add(LexedToken(text, kind, offset, line, offset - lineStart))
        }
        while (index < source.length) {
            val char = source[index]
            when {
                char == '\n' -> {
                    line++
                    index++
                    lineStart = index
                }
                char.isWhitespace() -> index++
                char == '/' && index + 1 < source.length && source[index + 1] == '/' -> {
                    val start = index
                    while (index < source.length && source[index] != '\n') index++
                    addToken(source.substring(start, index), RotlangTokenKind.COMMENT, start)
                }
                char == '/' && index + 1 < source.length && source[index + 1] == '*' -> {
                    val start = index
                    var depth = 1
                    index += 2
                    while (index < source.length && depth > 0) {
                        when {
                            source[index] == '\n' -> {
                                line++
                                index++
                                lineStart = index
                            }
                            source[index] == '/' && index + 1 < source.length && source[index + 1] == '*' -> {
                                depth++
                                index += 2
                            }
                            source[index] == '*' && index + 1 < source.length && source[index + 1] == '/' -> {
                                depth--
                                index += 2
                            }
                            else -> index++
                        }
                    }
                    // Multi-line comments are emitted per line by the
                    // semantic encoder; here keep one token anchored at start.
                    tokens.add(
                        LexedToken(
                            source.substring(start, minOf(index, source.length)),
                            RotlangTokenKind.COMMENT,
                            start,
                            line,
                            start - lineStart,
                        ),
                    )
                }
                char == '"' -> {
                    val start = index
                    val triple = source.startsWith("\"\"\"", index)
                    if (triple) {
                        index += 3
                        while (index < source.length && !source.startsWith("\"\"\"", index)) {
                            if (source[index] == '\n') {
                                line++
                                index++
                                lineStart = index
                            } else {
                                index++
                            }
                        }
                        index = minOf(source.length, index + 3)
                    } else {
                        index++
                        while (index < source.length && source[index] != '"' && source[index] != '\n') {
                            if (source[index] == '\\') index++
                            index++
                        }
                        if (index < source.length && source[index] == '"') index++
                    }
                    tokens.add(
                        LexedToken(
                            source.substring(start, index),
                            RotlangTokenKind.STRING,
                            start,
                            line,
                            start - lineStart,
                        ),
                    )
                }
                char.isDigit() -> {
                    val start = index
                    if (char == '0' && index + 1 < source.length && source[index + 1] in "xXbB") {
                        index += 2
                        while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '_')) index++
                    } else {
                        while (index < source.length &&
                            (
                                source[index].isDigit() ||
                                    source[index] == '_' ||
                                    (source[index] == '.' && index + 1 < source.length && source[index + 1].isDigit())
                            )
                        ) {
                            index++
                        }
                        if (index < source.length && source[index] in "eE") {
                            index++
                            if (index < source.length && source[index] in "+-") index++
                            while (index < source.length && source[index].isDigit()) index++
                        }
                        while (index < source.length && source[index] in "fFlLuU") index++
                    }
                    addToken(source.substring(start, index), RotlangTokenKind.NUMBER, start)
                }
                char == '@' -> {
                    val start = index
                    index++
                    while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '_')) index++
                    addToken(source.substring(start, index), RotlangTokenKind.DECORATOR, start)
                }
                char.isLetter() || char == '_' -> {
                    val start = index
                    while (index < source.length && (source[index].isLetterOrDigit() || source[index] == '_')) index++
                    val text = source.substring(start, index)
                    val previousSignificant = tokens.lastOrNull { it.kind != RotlangTokenKind.COMMENT }
                    val nextChar = source.getOrNull(index)
                    val kind =
                        when {
                            text in KEYWORDS -> RotlangTokenKind.KEYWORD
                            previousSignificant?.text == "fun" -> RotlangTokenKind.FUNCTION
                            previousSignificant?.text in setOf("class", "interface", "object", "enum", "typealias") ->
                                RotlangTokenKind.TYPE
                            previousSignificant?.text in setOf("import", "package") -> RotlangTokenKind.NAMESPACE
                            text in TYPE_HINTS -> RotlangTokenKind.TYPE
                            text.first().isUpperCase() -> RotlangTokenKind.TYPE
                            nextChar == '(' -> RotlangTokenKind.FUNCTION
                            previousSignificant?.text == "." -> RotlangTokenKind.PROPERTY
                            text.all { it.isUpperCase() || it == '_' || it.isDigit() } && text.length > 1 ->
                                RotlangTokenKind.ENUM_MEMBER
                            else -> RotlangTokenKind.VARIABLE
                        }
                    addToken(text, kind, start)
                }
                else -> {
                    val start = index
                    val twoChar = source.substring(index, minOf(source.length, index + 2))
                    index +=
                        if (twoChar in
                            setOf("==", "!=", "<=", ">=", "&&", "||", "->", "=>", "::", "..", "+=", "-=", "*=", "/=", "?:", "?.", "!!")
                        ) {
                            2
                        } else {
                            1
                        }
                    addToken(source.substring(start, index), RotlangTokenKind.OPERATOR, start)
                }
            }
        }
        return tokens
    }
}

/**
 * Semantic tokens with the LSP delta encoding: each token is five integers
 * (deltaLine, deltaStartChar, length, tokenType, tokenModifiers).
 */
public object SemanticTokens {
    public val TOKEN_TYPES: List<String> =
        listOf(
            "keyword",
            "type",
            "function",
            "variable",
            "parameter",
            "property",
            "number",
            "string",
            "comment",
            "operator",
            "namespace",
            "enumMember",
            "decorator",
        )
    public val TOKEN_MODIFIERS: List<String> = listOf("declaration", "readonly", "static", "deprecated")

    public const val MODIFIER_DECLARATION: Int = 1
    public const val MODIFIER_READONLY: Int = 2

    public fun encode(source: String): List<Int> {
        val tokens = RotlangLexer.lex(source)
        val declarations = declarationOffsets(tokens)
        val readonlyNames = readonlyNames(tokens)
        val out = mutableListOf<Int>()
        var previousLine = 0
        var previousCharacter = 0
        for (token in tokens) {
            // Semantic tokens cannot span lines; split multi-line tokens.
            val lines = token.text.split('\n')
            for ((lineIndex, segment) in lines.withIndex()) {
                if (segment.isEmpty()) continue
                val tokenLine = token.line + lineIndex
                val tokenCharacter = if (lineIndex == 0) token.character else 0
                val deltaLine = tokenLine - previousLine
                val deltaCharacter = if (deltaLine == 0) tokenCharacter - previousCharacter else tokenCharacter
                var modifiers = 0
                if (token.offset in declarations) modifiers = modifiers or MODIFIER_DECLARATION
                if (token.text in readonlyNames) modifiers = modifiers or MODIFIER_READONLY
                out.add(deltaLine)
                out.add(deltaCharacter)
                out.add(segment.length)
                out.add(token.kind.ordinal)
                out.add(modifiers)
                previousLine = tokenLine
                previousCharacter = tokenCharacter
            }
        }
        return out
    }

    /** Decodes the delta format back to absolute tokens (for tests/tools). */
    public fun decode(encoded: List<Int>): List<Triple<Int, Int, Int>> {
        require(encoded.size % 5 == 0) { "semantic token data must be groups of five" }
        val out = mutableListOf<Triple<Int, Int, Int>>()
        var line = 0
        var character = 0
        var index = 0
        while (index < encoded.size) {
            val deltaLine = encoded[index]
            val deltaCharacter = encoded[index + 1]
            line += deltaLine
            character = if (deltaLine == 0) character + deltaCharacter else deltaCharacter
            out.add(Triple(line, character, encoded[index + 3]))
            index += 5
        }
        return out
    }

    private fun declarationOffsets(tokens: List<LexedToken>): Set<Int> {
        val offsets = mutableSetOf<Int>()
        for (index in tokens.indices) {
            val token = tokens[index]
            if (token.text in setOf("fun", "val", "var", "class", "interface", "object", "enum", "typealias")) {
                tokens.getOrNull(index + 1)?.let { offsets.add(it.offset) }
            }
        }
        return offsets
    }

    private fun readonlyNames(tokens: List<LexedToken>): Set<String> {
        val names = mutableSetOf<String>()
        for (index in tokens.indices) {
            if (tokens[index].text == "val") {
                tokens.getOrNull(index + 1)?.let { names.add(it.text) }
            }
        }
        return names
    }

    /** Legend object for the initialize response. */
    public fun legendJson(): JsonValue =
        JsonValue.Obj(
            listOf(
                "tokenTypes" to JsonValue.Arr(TOKEN_TYPES.map { JsonValue.Str(it) }),
                "tokenModifiers" to JsonValue.Arr(TOKEN_MODIFIERS.map { JsonValue.Str(it) }),
            ),
        )
}

public data class InlayHint(
    public val position: SourcePosition,
    public val label: String,
    public val kind: Kind,
    public val paddingLeft: Boolean = false,
    public val paddingRight: Boolean = true,
) {
    public enum class Kind { TYPE, PARAMETER }
}

public object InlayHints {
    /**
     * Type hints for `val name = <literal/constructor>` without an explicit
     * annotation, and parameter-name hints at call sites when the callee is
     * declared in the same file.
     */
    public fun hints(source: String): List<InlayHint> {
        val tokens = RotlangLexer.lex(source)
        val hints = mutableListOf<InlayHint>()
        val signatures = functionSignatures(tokens)
        for (index in tokens.indices) {
            val token = tokens[index]
            if (token.text == "val" || token.text == "var") {
                val name = tokens.getOrNull(index + 1) ?: continue
                val after = tokens.getOrNull(index + 2) ?: continue
                if (after.text != "=") continue
                val inferred = inferType(tokens, index + 3) ?: continue
                hints.add(
                    InlayHint(
                        position = SourcePosition(name.line, name.character + name.text.length),
                        label = ": $inferred",
                        kind = InlayHint.Kind.TYPE,
                    ),
                )
            }
            if (token.kind == RotlangTokenKind.FUNCTION && tokens.getOrNull(index + 1)?.text == "(") {
                val parameters = signatures[token.text] ?: continue
                val arguments = argumentStarts(tokens, index + 1)
                for ((argumentIndex, argumentToken) in arguments.withIndex()) {
                    val parameter = parameters.getOrNull(argumentIndex) ?: break
                    // Skip when the argument already names the parameter or
                    // is a plain variable of the same name.
                    if (argumentToken.text == parameter) continue
                    if (tokens.getOrNull(tokens.indexOf(argumentToken) + 1)?.text == "=") continue
                    hints.add(
                        InlayHint(
                            position = SourcePosition(argumentToken.line, argumentToken.character),
                            label = "$parameter =",
                            kind = InlayHint.Kind.PARAMETER,
                        ),
                    )
                }
            }
        }
        return hints
    }

    private fun inferType(
        tokens: List<LexedToken>,
        startIndex: Int,
    ): String? {
        val first = tokens.getOrNull(startIndex) ?: return null
        return when {
            first.kind == RotlangTokenKind.STRING -> "String"
            first.kind == RotlangTokenKind.NUMBER ->
                when {
                    first.text.endsWith("f") || first.text.endsWith("F") -> "Float"
                    first.text.contains('.') || first.text.contains('e') || first.text.contains('E') -> "Double"
                    first.text.endsWith("L") -> "Long"
                    else -> "Int"
                }
            first.text == "true" || first.text == "false" -> "Boolean"
            first.kind == RotlangTokenKind.TYPE && tokens.getOrNull(startIndex + 1)?.text == "(" -> first.text
            first.text == "listOf" -> "List"
            first.text == "mapOf" -> "Map"
            first.text == "setOf" -> "Set"
            else -> null
        }
    }

    /** Function name to parameter names, from declarations in this file. */
    public fun functionSignatures(tokens: List<LexedToken>): Map<String, List<String>> {
        val signatures = mutableMapOf<String, List<String>>()
        for (index in tokens.indices) {
            if (tokens[index].text != "fun") continue
            val name = tokens.getOrNull(index + 1) ?: continue
            if (tokens.getOrNull(index + 2)?.text != "(") continue
            val parameters = mutableListOf<String>()
            var depth = 0
            var cursor = index + 2
            var expectParameter = true
            while (cursor < tokens.size) {
                val token = tokens[cursor]
                when (token.text) {
                    "(" -> depth++
                    ")" -> {
                        depth--
                        if (depth == 0) break
                    }
                    "," -> if (depth == 1) expectParameter = true
                    else -> {
                        if (depth == 1 &&
                            expectParameter &&
                            (token.kind == RotlangTokenKind.VARIABLE || token.kind == RotlangTokenKind.PARAMETER)
                        ) {
                            parameters.add(token.text)
                            expectParameter = false
                        }
                    }
                }
                cursor++
            }
            signatures[name.text] = parameters
        }
        return signatures
    }

    private fun argumentStarts(
        tokens: List<LexedToken>,
        openParenIndex: Int,
    ): List<LexedToken> {
        val starts = mutableListOf<LexedToken>()
        var depth = 0
        var expectArgument = true
        var cursor = openParenIndex
        while (cursor < tokens.size) {
            val token = tokens[cursor]
            when (token.text) {
                "(", "[", "{" -> {
                    if (depth == 1 && expectArgument && token.text != "(") {
                        starts.add(token)
                        expectArgument = false
                    }
                    depth++
                }
                ")", "]", "}" -> {
                    depth--
                    if (depth == 0) return starts
                }
                "," -> if (depth == 1) expectArgument = true
                else -> {
                    if (depth == 1 && expectArgument) {
                        starts.add(token)
                        expectArgument = false
                    }
                }
            }
            cursor++
        }
        return starts
    }
}

public data class CodeLens(
    public val range: SourceRange,
    public val title: String,
    public val command: String,
    public val arguments: List<String> = emptyList(),
)

public object CodeLenses {
    /**
     * Reference-count lenses above declarations and a run lens above `main`.
     * [referenceCounts] maps symbol name to workspace-wide references; when
     * absent, counts come from this file alone.
     */
    public fun lenses(
        source: String,
        referenceCounts: Map<String, Int> = emptyMap(),
    ): List<CodeLens> {
        val tokens = RotlangLexer.lex(source)
        val lenses = mutableListOf<CodeLens>()
        val localCounts =
            tokens
                .filter { it.kind == RotlangTokenKind.FUNCTION || it.kind == RotlangTokenKind.TYPE }
                .groupingBy { it.text }
                .eachCount()
        for (index in tokens.indices) {
            val token = tokens[index]
            if (token.text !in setOf("fun", "class", "interface", "object", "enum")) continue
            val name = tokens.getOrNull(index + 1) ?: continue
            val references = referenceCounts[name.text] ?: maxOf(0, (localCounts[name.text] ?: 1) - 1)
            val title = if (references == 1) "1 reference" else "$references references"
            lenses.add(CodeLens(name.range, title, "ma3d.showReferences", listOf(name.text)))
            if (token.text == "fun" && name.text == "main") {
                lenses.add(CodeLens(name.range, "▶ Run", "ma3d.runMain", listOf(name.text)))
            }
            if (token.text == "fun" && name.text.startsWith("test")) {
                lenses.add(CodeLens(name.range, "▶ Run test", "ma3d.runTest", listOf(name.text)))
            }
        }
        return lenses
    }
}

public data class WorkspaceSymbol(
    public val name: String,
    public val kind: String,
    public val uri: String,
    public val range: SourceRange,
    public val containerName: String? = null,
)

public object WorkspaceSymbols {
    public fun symbolsIn(
        uri: String,
        source: String,
    ): List<WorkspaceSymbol> {
        val tokens = RotlangLexer.lex(source)
        val symbols = mutableListOf<WorkspaceSymbol>()
        var container: String? = null
        var containerDepth = -1
        var depth = 0
        for (index in tokens.indices) {
            val token = tokens[index]
            when (token.text) {
                "{" -> depth++
                "}" -> {
                    depth--
                    if (depth <= containerDepth) {
                        container = null
                        containerDepth = -1
                    }
                }
            }
            val kind =
                when (token.text) {
                    "fun" -> "function"
                    "class" -> "class"
                    "interface" -> "interface"
                    "object" -> "object"
                    "enum" -> "enum"
                    "val", "var" -> if (depth == 0) "variable" else continue
                    else -> continue
                }
            val name = tokens.getOrNull(index + 1) ?: continue
            if (name.kind == RotlangTokenKind.KEYWORD) continue
            symbols.add(WorkspaceSymbol(name.text, kind, uri, name.range, container))
            if (kind in setOf("class", "interface", "object", "enum")) {
                container = name.text
                containerDepth = depth
            }
        }
        return symbols
    }

    /** Fuzzy workspace search: subsequence match, exact/prefix ranked first. */
    public fun search(
        files: Map<String, String>,
        query: String,
        limit: Int = 100,
    ): List<WorkspaceSymbol> {
        val all = files.flatMap { (uri, source) -> symbolsIn(uri, source) }
        if (query.isBlank()) return all.take(limit)
        val needle = query.lowercase()

        fun score(symbol: WorkspaceSymbol): Int {
            val name = symbol.name.lowercase()
            return when {
                name == needle -> 100
                name.startsWith(needle) -> 80
                name.contains(needle) -> 60
                isSubsequence(needle, name) -> 30
                else -> 0
            }
        }
        return all
            .map { score(it) to it }
            .filter { it.first > 0 }
            .sortedWith(compareByDescending<Pair<Int, WorkspaceSymbol>> { it.first }.thenBy { it.second.name })
            .take(limit)
            .map { it.second }
    }

    private fun isSubsequence(
        needle: String,
        haystack: String,
    ): Boolean {
        var index = 0
        for (char in haystack) {
            if (index < needle.length && char == needle[index]) index++
        }
        return index == needle.length
    }
}

/** Refactorings producing plain text edits the client applies. */
public object RotlangRefactorings {
    /**
     * Extracts the selected expression into a `val` above the current line
     * and replaces the selection with the new name.
     */
    public fun extractVariable(
        source: String,
        selection: SourceRange,
        name: String = "extracted",
    ): List<TextEdit> {
        require(isValidIdentifier(name)) { "'$name' is not a valid Rotlang identifier" }
        val start = TextEdits.offsetAt(source, selection.start)
        val end = TextEdits.offsetAt(source, selection.end)
        require(end > start) { "selection is empty" }
        val expression = source.substring(start, end).trim()
        require(expression.isNotEmpty()) { "selection is empty" }
        val lineStart = source.lastIndexOf('\n', start - 1) + 1
        val indent = source.substring(lineStart, start).takeWhile { it == ' ' || it == '\t' }
        val declaration =
            TextEdit(
                range =
                    SourceRange(
                        SourcePosition(selection.start.line, 0),
                        SourcePosition(selection.start.line, 0),
                    ),
                newText = "${indent}val $name = $expression\n",
            )
        val replacement = TextEdit(selection, name)
        return listOf(declaration, replacement)
    }

    /**
     * Inlines a `val name = expression` declared on one line: removes the
     * declaration and substitutes every later use in the same file.
     */
    public fun inlineVariable(
        source: String,
        name: String,
    ): List<TextEdit> {
        val tokens = RotlangLexer.lex(source)
        var declarationIndex = -1
        for (index in tokens.indices) {
            if ((tokens[index].text == "val" || tokens[index].text == "var") &&
                tokens.getOrNull(index + 1)?.text == name &&
                tokens.getOrNull(index + 2)?.text == "="
            ) {
                declarationIndex = index
                break
            }
        }
        require(declarationIndex >= 0) { "no declaration of '$name' found" }
        val declarationToken = tokens[declarationIndex]
        val lineStart = source.lastIndexOf('\n', declarationToken.offset - 1) + 1
        val lineEnd = source.indexOf('\n', declarationToken.offset).let { if (it < 0) source.length else it }
        val line = source.substring(lineStart, lineEnd)
        val equals = line.indexOf('=')
        require(equals > 0) { "declaration of '$name' has no initializer" }
        val expression = line.substring(equals + 1).trim()
        require(expression.isNotEmpty() && !expression.contains(name)) {
            "initializer of '$name' cannot be inlined safely"
        }
        val edits = mutableListOf<TextEdit>()
        edits.add(
            TextEdit(
                range =
                    SourceRange(
                        TextEdits.positionAt(source, lineStart),
                        TextEdits.positionAt(source, minOf(source.length, lineEnd + 1)),
                    ),
                newText = "",
            ),
        )
        val needsParens = expression.any { it in "+-*/%<>=&|" }
        val replacement = if (needsParens) "($expression)" else expression
        for (token in tokens) {
            if (token.text == name && token.offset > lineEnd && token.kind == RotlangTokenKind.VARIABLE) {
                edits.add(TextEdit(token.range, replacement))
            }
        }
        require(edits.size > 1) { "'$name' has no uses to inline" }
        return edits
    }

    /**
     * Sorts and deduplicates the import block, dropping imports whose last
     * segment never appears in the file body.
     */
    public fun organizeImports(source: String): List<TextEdit> {
        val lines = source.split('\n')
        val importLineIndices = lines.indices.filter { lines[it].trimStart().startsWith("import ") }
        if (importLineIndices.isEmpty()) return emptyList()
        val first = importLineIndices.first()
        val last = importLineIndices.last()
        val body = lines.filterIndexed { index, _ -> index !in first..last }.joinToString("\n")
        val imports =
            importLineIndices
                .map { lines[it].trim() }
                .distinct()
                .filter { importLine ->
                    val path = importLine.removePrefix("import ").trim()
                    val leaf = path.substringAfterLast('.').substringBefore(" as ").trim()
                    leaf == "*" || Regex("\\b${Regex.escape(leaf)}\\b").containsMatchIn(body)
                }.sorted()
        val newBlock = imports.joinToString("\n") + if (imports.isEmpty()) "" else "\n"
        return listOf(
            TextEdit(
                range = SourceRange(SourcePosition(first, 0), SourcePosition(last + 1, 0)),
                newText = newBlock,
            ),
        )
    }

    public fun isValidIdentifier(name: String): Boolean =
        name.isNotEmpty() &&
            (name[0].isLetter() || name[0] == '_') &&
            name.all { it.isLetterOrDigit() || it == '_' } &&
            name !in RotlangLexer.KEYWORDS

    /** Rename preparation: the range to highlight, or null when not renamable. */
    public fun prepareRename(
        source: String,
        position: SourcePosition,
    ): SourceRange? {
        val tokens = RotlangLexer.lex(source)
        val token = tokens.firstOrNull { it.range.contains(position) } ?: return null
        if (token.kind in
            setOf(
                RotlangTokenKind.KEYWORD,
                RotlangTokenKind.NUMBER,
                RotlangTokenKind.STRING,
                RotlangTokenKind.COMMENT,
                RotlangTokenKind.OPERATOR,
            )
        ) {
            return null
        }
        return token.range
    }

    /** All occurrences of the symbol at [position] in this file. */
    public fun renameOccurrences(
        source: String,
        position: SourcePosition,
    ): List<SourceRange> {
        val tokens = RotlangLexer.lex(source)
        val target = tokens.firstOrNull { it.range.contains(position) } ?: return emptyList()
        if (prepareRename(source, position) == null) return emptyList()
        return tokens.filter { it.text == target.text && it.kind == target.kind }.map { it.range }
    }

    public fun renameEdits(
        source: String,
        position: SourcePosition,
        newName: String,
    ): List<TextEdit> {
        require(isValidIdentifier(newName)) { "'$newName' is not a valid Rotlang identifier" }
        return renameOccurrences(source, position).map { TextEdit(it, newName) }
    }
}

package dev.ma3d.cli

/**
 * Parser + schema validator for the declarative `ma3d.rot` subset
 * (ADR-0011). Grammar:
 *
 * ```
 * file       := section*
 * section    := IDENT '{' body '}'
 * body       := (assignment | section | call | ';')*
 * assignment := IDENT '=' value
 * call       := IDENT '(' (value (',' value)*)? ')'   // dependencies only
 * value      := STRING | INT | FLOAT | '-' number | 'true' | 'false'
 *             | IDENT                        // bare enum word
 *             | '[' (value (',' value)*)? ']'
 * ```
 *
 * Anything executable — `fn`, `let`, `var`, `import`, operators,
 * member access, host calls — is rejected with a sandbox error
 * (E510): evaluating a project file never runs code. Schema errors
 * are E5xx with line numbers; unknown keys warn (W5xx) so newer
 * Studio versions can add settings without breaking older toolchains.
 */
public object DeclarativeProjectFileEvaluator : ProjectFileEvaluator {
    override fun evaluate(
        source: String,
        sink: DiagnosticSink,
    ): Ma3dProjectFile? {
        val tokens = Lexer(source, sink).tokenize() ?: return null
        val sections = Parser(tokens, sink).parseFile() ?: return null
        val file = SchemaValidator(sink).validate(sections) ?: return null
        return ProjectFileMigration.migrate(file, sink)
    }
}

// -- AST -------------------------------------------------------------------

private sealed interface DslValue {
    val line: Int

    data class Str(
        val value: String,
        override val line: Int,
    ) : DslValue

    data class IntNum(
        val value: Long,
        override val line: Int,
    ) : DslValue

    data class RealNum(
        val value: Double,
        override val line: Int,
    ) : DslValue

    data class Bool(
        val value: Boolean,
        override val line: Int,
    ) : DslValue

    data class Word(
        val value: String,
        override val line: Int,
    ) : DslValue

    data class ListValue(
        val items: List<DslValue>,
        override val line: Int,
    ) : DslValue
}

private class DslSection(
    val name: String,
    val line: Int,
) {
    val assignments = LinkedHashMap<String, DslValue>()
    val assignmentLines = mutableMapOf<String, Int>()
    val children = mutableListOf<DslSection>()
    val calls = mutableListOf<DslCall>()

    fun child(name: String): DslSection? = children.firstOrNull { it.name == name }
}

private data class DslCall(
    val name: String,
    val args: List<DslValue>,
    val line: Int,
)

// -- Lexer -----------------------------------------------------------------

private enum class TokenKind {
    IDENT,
    STRING,
    INT,
    FLOAT,
    LBRACE,
    RBRACE,
    LBRACKET,
    RBRACKET,
    LPAREN,
    RPAREN,
    EQUALS,
    COMMA,
    SEMICOLON,
    MINUS,
    EOF,
}

private data class Token(
    val kind: TokenKind,
    val text: String,
    val line: Int,
)

private class Lexer(
    private val source: String,
    private val sink: DiagnosticSink,
) {
    private val tokens = mutableListOf<Token>()
    private var index = 0
    private var line = 1
    private var failed = false

    fun tokenize(): List<Token>? {
        while (index < source.length) {
            scanNext()
        }
        tokens += Token(TokenKind.EOF, "", line)
        return if (failed) null else tokens
    }

    private fun peek(offset: Int = 1): Char? = source.getOrNull(index + offset)

    private fun scanNext() {
        val char = source[index]
        when {
            char == '\n' -> {
                line++
                index++
            }
            char.isWhitespace() -> index++
            char == '/' && peek() == '/' -> skipLineComment()
            char == '/' && peek() == '*' -> skipBlockComment()
            char == '"' -> scanString()
            char.isDigit() -> scanNumber()
            char.isLetter() || char == '_' -> scanIdent()
            else -> scanSymbol(char)
        }
    }

    private fun skipLineComment() {
        while (index < source.length && source[index] != '\n') index++
    }

    private fun skipBlockComment() {
        val startLine = line
        index += 2
        while (index < source.length) {
            if (source[index] == '\n') line++
            if (source[index] == '*' && peek() == '/') {
                index += 2
                return
            }
            index++
        }
        sink.error("E502", "unterminated block comment", ProjectLayout.PROJECT_FILE, startLine)
        failed = true
    }

    private fun scanString() {
        val startLine = line
        index++
        val text = StringBuilder()
        while (index < source.length) {
            val current = source[index]
            when {
                current == '"' -> {
                    index++
                    tokens += Token(TokenKind.STRING, text.toString(), startLine)
                    return
                }
                current == '\\' && peek() != null -> {
                    text.append(unescape(peek()!!))
                    index += 2
                }
                current == '\n' -> break
                else -> {
                    text.append(current)
                    index++
                }
            }
        }
        sink.error("E503", "unterminated string", ProjectLayout.PROJECT_FILE, startLine)
        failed = true
    }

    private fun unescape(escaped: Char): Char =
        when (escaped) {
            'n' -> '\n'
            't' -> '\t'
            '"' -> '"'
            '\\' -> '\\'
            else -> escaped
        }

    private fun scanNumber() {
        val start = index
        var isFloat = false
        while (index < source.length && isNumberChar()) {
            if (source[index] == '.') isFloat = true
            index++
        }
        val text = source.substring(start, index).replace("_", "")
        tokens += Token(if (isFloat) TokenKind.FLOAT else TokenKind.INT, text, line)
    }

    private fun isNumberChar(): Boolean {
        val char = source[index]
        return char.isDigit() ||
            char == '_' ||
            (char == '.' && peek()?.isDigit() == true)
    }

    private fun scanIdent() {
        val start = index
        while (index < source.length) {
            val char = source[index]
            if (!char.isLetterOrDigit() && char != '_' && char != '-') break
            index++
        }
        tokens += Token(TokenKind.IDENT, source.substring(start, index), line)
    }

    private fun scanSymbol(char: Char) {
        val kind = SYMBOLS[char]
        if (kind == null) {
            sink.error(
                "E510",
                "sandbox: '$char' is not part of the declarative ma3d.rot subset",
                ProjectLayout.PROJECT_FILE,
                line,
            )
            failed = true
        } else {
            tokens += Token(kind, char.toString(), line)
        }
        index++
    }

    private companion object {
        val SYMBOLS: Map<Char, TokenKind> =
            mapOf(
                '{' to TokenKind.LBRACE,
                '}' to TokenKind.RBRACE,
                '[' to TokenKind.LBRACKET,
                ']' to TokenKind.RBRACKET,
                '(' to TokenKind.LPAREN,
                ')' to TokenKind.RPAREN,
                '=' to TokenKind.EQUALS,
                ',' to TokenKind.COMMA,
                ';' to TokenKind.SEMICOLON,
                '-' to TokenKind.MINUS,
            )
    }
}

// -- Parser ----------------------------------------------------------------

private class Parser(
    private val tokens: List<Token>,
    private val sink: DiagnosticSink,
) {
    private var position = 0
    private var failed = false

    private val current: Token get() = tokens[position]

    private fun advance(): Token = tokens[position++]

    private fun error(
        code: String,
        message: String,
        line: Int,
    ) {
        sink.error(code, message, ProjectLayout.PROJECT_FILE, line)
        failed = true
    }

    fun parseFile(): List<DslSection>? {
        val sections = mutableListOf<DslSection>()
        while (current.kind != TokenKind.EOF) {
            if (current.kind == TokenKind.SEMICOLON) {
                advance()
                continue
            }
            parseSection()?.let { sections += it }
            if (failed) return null
        }
        return sections
    }

    private fun parseSection(): DslSection? {
        val nameToken = current
        if (nameToken.kind != TokenKind.IDENT) {
            error("E504", "expected a section name, found '${nameToken.text}'", nameToken.line)
            return null
        }
        if (nameToken.text in EXECUTABLE_KEYWORDS) {
            error(
                "E510",
                "sandbox: '${nameToken.text}' is executable Rotlang; ma3d.rot is declarative " +
                    "(sections and literal values only)",
                nameToken.line,
            )
            return null
        }
        advance()
        if (current.kind != TokenKind.LBRACE) {
            error(
                "E504",
                "expected '{' after section '${nameToken.text}'",
                current.line,
            )
            return null
        }
        advance()
        val section = DslSection(nameToken.text, nameToken.line)
        parseBody(section)
        return if (failed) null else section
    }

    private fun parseBody(section: DslSection) {
        while (true) {
            when (current.kind) {
                TokenKind.RBRACE -> {
                    advance()
                    return
                }
                TokenKind.EOF -> {
                    error("E505", "unterminated section '${section.name}'", section.line)
                    return
                }
                TokenKind.SEMICOLON -> advance()
                TokenKind.IDENT -> parseMember(section)
                else -> {
                    error(
                        "E504",
                        "unexpected '${current.text}' in section '${section.name}'",
                        current.line,
                    )
                    return
                }
            }
            if (failed) return
        }
    }

    private fun parseMember(section: DslSection) {
        val nameToken = advance()
        if (nameToken.text in EXECUTABLE_KEYWORDS) {
            error(
                "E510",
                "sandbox: '${nameToken.text}' is executable Rotlang; ma3d.rot is declarative",
                nameToken.line,
            )
            return
        }
        when (current.kind) {
            TokenKind.EQUALS -> {
                advance()
                val value = parseValue() ?: return
                if (nameToken.text in section.assignments) {
                    error(
                        "E506",
                        "duplicate key '${nameToken.text}' in section '${section.name}'",
                        nameToken.line,
                    )
                    return
                }
                section.assignments[nameToken.text] = value
                section.assignmentLines[nameToken.text] = nameToken.line
            }
            TokenKind.LBRACE -> {
                position-- // re-read the name as a nested section
                parseSection()?.let { child ->
                    if (section.children.any { it.name == child.name }) {
                        error(
                            "E506",
                            "duplicate section '${child.name}' inside '${section.name}'",
                            child.line,
                        )
                    } else {
                        section.children += child
                    }
                }
            }
            TokenKind.LPAREN -> {
                advance()
                val args = mutableListOf<DslValue>()
                if (current.kind != TokenKind.RPAREN) {
                    while (true) {
                        parseValue()?.let { args += it } ?: return
                        if (current.kind == TokenKind.COMMA) {
                            advance()
                        } else {
                            break
                        }
                    }
                }
                if (current.kind != TokenKind.RPAREN) {
                    error("E504", "expected ')' after '${nameToken.text}(...'", current.line)
                    return
                }
                advance()
                section.calls += DslCall(nameToken.text, args, nameToken.line)
            }
            else ->
                error(
                    "E504",
                    "expected '=', '{' or '(' after '${nameToken.text}'",
                    current.line,
                )
        }
    }

    private fun parseValue(): DslValue? {
        val token = current
        return when (token.kind) {
            TokenKind.STRING -> {
                advance()
                DslValue.Str(token.text, token.line)
            }
            TokenKind.INT -> {
                advance()
                val value = token.text.toLongOrNull()
                if (value == null) {
                    error("E507", "integer out of range: ${token.text}", token.line)
                    null
                } else {
                    DslValue.IntNum(value, token.line)
                }
            }
            TokenKind.FLOAT -> {
                advance()
                DslValue.RealNum(token.text.toDouble(), token.line)
            }
            TokenKind.MINUS -> {
                advance()
                when (val inner = parseValue()) {
                    is DslValue.IntNum -> DslValue.IntNum(-inner.value, token.line)
                    is DslValue.RealNum -> DslValue.RealNum(-inner.value, token.line)
                    else -> {
                        error("E510", "sandbox: only numeric literals may be negated", token.line)
                        null
                    }
                }
            }
            TokenKind.IDENT -> {
                advance()
                when (token.text) {
                    "true" -> DslValue.Bool(true, token.line)
                    "false" -> DslValue.Bool(false, token.line)
                    in EXECUTABLE_KEYWORDS -> {
                        error(
                            "E510",
                            "sandbox: '${token.text}' is executable Rotlang; ma3d.rot is declarative",
                            token.line,
                        )
                        null
                    }
                    else -> DslValue.Word(token.text, token.line)
                }
            }
            TokenKind.LBRACKET -> parseList(token)
            else -> {
                error(
                    "E504",
                    "expected a literal value, found '${token.text}'",
                    token.line,
                )
                null
            }
        }
    }

    private fun parseList(open: Token): DslValue? {
        advance()
        val items = mutableListOf<DslValue>()
        if (current.kind != TokenKind.RBRACKET) {
            while (true) {
                parseValue()?.let { items += it } ?: return null
                if (current.kind != TokenKind.COMMA) break
                advance()
                if (current.kind == TokenKind.RBRACKET) break
            }
        }
        if (current.kind != TokenKind.RBRACKET) {
            error("E504", "expected ']' to close list", current.line)
            return null
        }
        advance()
        return DslValue.ListValue(items, open.line)
    }

    private companion object {
        val EXECUTABLE_KEYWORDS: Set<String> =
            setOf("fn", "let", "var", "import", "export", "return", "if", "else", "while", "for")
    }
}

// -- Schema validation -----------------------------------------------------

private class SchemaValidator(
    private val sink: DiagnosticSink,
) {
    private var failed = false

    private fun error(
        message: String,
        line: Int,
        code: String = "E520",
    ) {
        sink.error(code, message, ProjectLayout.PROJECT_FILE, line)
        failed = true
    }

    fun validate(sections: List<DslSection>): Ma3dProjectFile? {
        val byName = LinkedHashMap<String, DslSection>()
        for (section in sections) {
            if (section.name !in KNOWN_SECTIONS) {
                error(
                    "unknown section '${section.name}' (known: ${KNOWN_SECTIONS.joinToString(", ")})",
                    section.line,
                    "E521",
                )
            } else if (section.name in byName) {
                error("duplicate section '${section.name}'", section.line, "E506")
            } else {
                byName[section.name] = section
            }
        }
        val project = byName["project"]
        val schema =
            project?.let { intKey(it, "schema", Ma3dProjectFile.CURRENT_SCHEMA) }
                ?: Ma3dProjectFile.CURRENT_SCHEMA
        if (project != null && "schema" !in project.assignments) {
            sink.warning(
                "W520",
                "project.schema missing; assuming ${Ma3dProjectFile.CURRENT_SCHEMA}",
                ProjectLayout.PROJECT_FILE,
            )
        }
        val name = project?.let { stringKey(it, "name", null) }
        if (name != null && !name.matches(ProjectLayout.PROJECT_NAME_PATTERN)) {
            error("invalid project name '$name'", project.line, "E522")
        }
        val version = project?.let { stringKey(it, "version", "0.1.0") } ?: "0.1.0"
        if (!version.matches(VERSION_PATTERN)) {
            error("project.version must look like 1.2.3, found '$version'", project?.line ?: 1, "E522")
        }
        val entry =
            project?.let { stringKey(it, "entry", ProjectDescriptor.DEFAULT_ENTRY) }
                ?: ProjectDescriptor.DEFAULT_ENTRY
        project?.let { warnUnknownKeys(it, setOf("schema", "name", "version", "entry")) }

        val file =
            Ma3dProjectFile(
                schema = schema,
                name = name,
                version = version,
                entry = entry,
                window = window(byName["window"]),
                render = render(byName["render"]),
                physics = physics(byName["physics"]),
                targets = targets(byName["targets"]),
                assets = assets(byName["assets"]),
                dependencies = dependencies(byName["dependencies"]),
                build = build(byName["build"]),
                profiles = profiles(byName["profiles"]),
            )
        return if (failed) null else file
    }

    private fun window(section: DslSection?): WindowSettings {
        if (section == null) return WindowSettings()
        warnUnknownKeys(section, setOf("title", "width", "height", "fullscreen", "vsync", "resizable"))
        val width = intKey(section, "width", 1280)
        val height = intKey(section, "height", 720)
        if (width <= 0) error("window.width must be positive", section.line)
        if (height <= 0) error("window.height must be positive", section.line)
        return WindowSettings(
            title = stringKey(section, "title", null),
            width = width,
            height = height,
            fullscreen = boolKey(section, "fullscreen", false),
            vsync = boolKey(section, "vsync", true),
            resizable = boolKey(section, "resizable", true),
        )
    }

    private fun render(section: DslSection?): RenderSettings {
        if (section == null) return RenderSettings()
        warnUnknownKeys(section, setOf("backend", "msaa", "hdr", "maxFps"))
        val backend = enumKey(section, "backend", "auto", setOf("auto", "vulkan", "opengl", "software"))
        val msaa = intKey(section, "msaa", 4)
        if (msaa !in setOf(0, 2, 4, 8)) error("render.msaa must be 0, 2, 4 or 8", section.line)
        val maxFps = intKey(section, "maxFps", 0)
        if (maxFps < 0) error("render.maxFps must not be negative (0 = uncapped)", section.line)
        return RenderSettings(
            backend = backend,
            msaa = msaa,
            hdr = boolKey(section, "hdr", false),
            maxFps = maxFps,
        )
    }

    private fun physics(section: DslSection?): PhysicsSettings {
        if (section == null) return PhysicsSettings()
        warnUnknownKeys(section, setOf("gravity", "tickRate", "substeps"))
        var gravity = listOf(0.0, -9.8, 0.0)
        val gravityValue = section.assignments["gravity"]
        if (gravityValue != null) {
            val numbers = numberList(gravityValue, "physics.gravity")
            if (numbers != null) {
                if (numbers.size != 3) {
                    error("physics.gravity needs exactly 3 components [x, y, z]", gravityValue.line)
                } else {
                    gravity = numbers
                }
            }
        }
        val tickRate = intKey(section, "tickRate", 60)
        if (tickRate <= 0) error("physics.tickRate must be positive", section.line)
        val substeps = intKey(section, "substeps", 1)
        if (substeps <= 0) error("physics.substeps must be positive", section.line)
        return PhysicsSettings(gravity = gravity, tickRate = tickRate, substeps = substeps)
    }

    private fun targets(section: DslSection?): TargetsSettings {
        if (section == null) return TargetsSettings()
        for (child in section.children) {
            if (child.name !in setOf("desktop", "android")) {
                error("unknown target '${child.name}' (known: desktop, android)", child.line, "E521")
            }
        }
        val desktop =
            section.child("desktop")?.let { child ->
                warnUnknownKeys(child, setOf("enabled"))
                DesktopTarget(enabled = boolKey(child, "enabled", true))
            } ?: DesktopTarget()
        val android =
            section.child("android")?.let { child ->
                warnUnknownKeys(
                    child,
                    setOf("enabled", "minSdk", "targetSdk", "orientation", "applicationId"),
                )
                val minSdk = intKey(child, "minSdk", 24)
                val targetSdk = intKey(child, "targetSdk", 34)
                if (minSdk < 21) error("targets.android.minSdk must be at least 21", child.line)
                if (targetSdk < minSdk) {
                    error("targets.android.targetSdk must be >= minSdk", child.line)
                }
                AndroidTarget(
                    enabled = boolKey(child, "enabled", false),
                    minSdk = minSdk,
                    targetSdk = targetSdk,
                    orientation =
                        enumKey(
                            child,
                            "orientation",
                            "landscape",
                            setOf("landscape", "portrait", "sensor"),
                        ),
                    applicationId = stringKey(child, "applicationId", null),
                )
            } ?: AndroidTarget()
        return TargetsSettings(desktop = desktop, android = android)
    }

    private fun assets(section: DslSection?): AssetsSettings {
        if (section == null) return AssetsSettings()
        warnUnknownKeys(section, setOf("include", "compression"))
        var include = listOf("assets/**")
        val includeValue = section.assignments["include"]
        if (includeValue != null) {
            val strings = stringList(includeValue, "assets.include")
            if (strings != null) include = strings
        }
        return AssetsSettings(
            include = include,
            compression =
                enumKey(
                    section,
                    "compression",
                    "deflate",
                    setOf("deflate", "stored", "lz77"),
                ),
        )
    }

    private fun dependencies(section: DslSection?): List<RotlangDependency> {
        if (section == null) return emptyList()
        val result = mutableListOf<RotlangDependency>()
        for (key in section.assignments.keys) {
            error(
                "dependencies are declared as rotlang(\"name\", \"version\"), not '$key = ...'",
                section.assignmentLines[key] ?: section.line,
            )
        }
        for (call in section.calls) {
            if (call.name != "rotlang") {
                error(
                    "sandbox: only rotlang(\"name\", \"version\") calls are allowed in dependencies",
                    call.line,
                    "E510",
                )
                continue
            }
            val name = (call.args.getOrNull(0) as? DslValue.Str)?.value
            val version = (call.args.getOrNull(1) as? DslValue.Str)?.value
            if (call.args.size != 2 || name == null || version == null) {
                error("rotlang dependency needs (\"name\", \"version\") string arguments", call.line)
                continue
            }
            if (result.any { it.name == name }) {
                error("duplicate dependency '$name'", call.line, "E506")
                continue
            }
            result += RotlangDependency(name, version)
        }
        return result
    }

    private fun build(section: DslSection?): BuildSettings {
        if (section == null) return BuildSettings()
        warnUnknownKeys(section, setOf("output", "cook", "exportDesktop", "exportAndroid"))
        return BuildSettings(
            output = stringKey(section, "output", "build") ?: "build",
            cook = boolKey(section, "cook", true),
            exportDesktop = boolKey(section, "exportDesktop", true),
            exportAndroid = boolKey(section, "exportAndroid", false),
        )
    }

    private fun profiles(section: DslSection?): List<BuildProfile> {
        if (section == null) return Ma3dProjectFile.DEFAULT_PROFILES
        if (section.children.isEmpty()) return Ma3dProjectFile.DEFAULT_PROFILES
        return section.children.map { child ->
            warnUnknownKeys(child, setOf("optimize", "debugSymbols"))
            val optimize = intKey(child, "optimize", 0)
            if (optimize !in 0..3) {
                error("profiles.${child.name}.optimize must be 0..3", child.line)
            }
            BuildProfile(
                name = child.name,
                optimize = optimize,
                debugSymbols = boolKey(child, "debugSymbols", false),
            )
        }
    }

    // -- typed key accessors ------------------------------------------------

    private fun warnUnknownKeys(
        section: DslSection,
        known: Set<String>,
    ) {
        for (key in section.assignments.keys) {
            if (key !in known) {
                sink.warning(
                    "W521",
                    "unknown key '${section.name}.$key' (ignored; newer Studio may use it)",
                    ProjectLayout.PROJECT_FILE,
                )
            }
        }
        for (call in section.calls) {
            if (section.name != "dependencies") {
                error(
                    "sandbox: calls are only allowed in dependencies, found '${call.name}(...)' " +
                        "in '${section.name}'",
                    call.line,
                    "E510",
                )
            }
        }
    }

    private fun stringKey(
        section: DslSection,
        key: String,
        fallback: String?,
    ): String? {
        val value = section.assignments[key] ?: return fallback
        return when (value) {
            is DslValue.Str -> value.value
            is DslValue.Word -> value.value
            else -> {
                error("${section.name}.$key must be a string", value.line)
                fallback
            }
        }
    }

    private fun enumKey(
        section: DslSection,
        key: String,
        fallback: String,
        allowed: Set<String>,
    ): String {
        val value = stringKey(section, key, fallback) ?: fallback
        if (value !in allowed) {
            error(
                "${section.name}.$key must be one of ${allowed.joinToString(", ")}, found '$value'",
                section.assignments[key]?.line ?: section.line,
            )
            return fallback
        }
        return value
    }

    private fun intKey(
        section: DslSection,
        key: String,
        fallback: Int,
    ): Int {
        val value = section.assignments[key] ?: return fallback
        return when (value) {
            is DslValue.IntNum -> {
                if (value.value !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                    error("${section.name}.$key is out of range", value.line)
                    fallback
                } else {
                    value.value.toInt()
                }
            }
            else -> {
                error("${section.name}.$key must be an integer", value.line)
                fallback
            }
        }
    }

    private fun boolKey(
        section: DslSection,
        key: String,
        fallback: Boolean,
    ): Boolean {
        val value = section.assignments[key] ?: return fallback
        return when (value) {
            is DslValue.Bool -> value.value
            else -> {
                error("${section.name}.$key must be true or false", value.line)
                fallback
            }
        }
    }

    private fun numberList(
        value: DslValue,
        what: String,
    ): List<Double>? {
        if (value !is DslValue.ListValue) {
            error("$what must be a list of numbers", value.line)
            return null
        }
        val numbers = mutableListOf<Double>()
        for (item in value.items) {
            when (item) {
                is DslValue.IntNum -> numbers += item.value.toDouble()
                is DslValue.RealNum -> numbers += item.value
                else -> {
                    error("$what must contain only numbers", item.line)
                    return null
                }
            }
        }
        return numbers
    }

    private fun stringList(
        value: DslValue,
        what: String,
    ): List<String>? {
        if (value !is DslValue.ListValue) {
            error("$what must be a list of strings", value.line)
            return null
        }
        val strings = mutableListOf<String>()
        for (item in value.items) {
            when (item) {
                is DslValue.Str -> strings += item.value
                is DslValue.Word -> strings += item.value
                else -> {
                    error("$what must contain only strings", item.line)
                    return null
                }
            }
        }
        return strings
    }

    private companion object {
        val KNOWN_SECTIONS: Set<String> =
            setOf(
                "project",
                "window",
                "render",
                "physics",
                "targets",
                "assets",
                "dependencies",
                "build",
                "profiles",
            )
        val VERSION_PATTERN: Regex = Regex("\\d+\\.\\d+\\.\\d+([-.+][A-Za-z0-9.-]+)?")
    }
}

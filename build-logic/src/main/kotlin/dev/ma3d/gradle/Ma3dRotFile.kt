package dev.ma3d.gradle

import java.io.File

/**
 * The subset of `ma3d.rot` (ADR-0011, the declarative Rotlang project
 * file) the Gradle plugin reads to seed its extension defaults:
 * identity, entry script, build output, targets and profiles.
 *
 * This is a deliberately small, tolerant reader for the declarative
 * subset — sections, nested sections, literal assignments and
 * `rotlang("name", "version")` dependency calls. It never executes
 * anything (the toolchain's schema-validated evaluator remains the
 * authority; `ma3dCheck` runs it). Unknown sections/keys are
 * collected as [warnings] instead of failing the Gradle build, so a
 * newer ma3d.rot schema degrades to defaults plus a warning here and
 * a precise diagnostic from the toolchain.
 */
public data class Ma3dRotFile(
    public val schema: Int? = null,
    public val name: String? = null,
    public val version: String? = null,
    public val entry: String? = null,
    public val windowTitle: String? = null,
    public val windowWidth: Int? = null,
    public val windowHeight: Int? = null,
    public val renderBackend: String? = null,
    public val desktopEnabled: Boolean? = null,
    public val androidEnabled: Boolean? = null,
    public val androidApplicationId: String? = null,
    public val assetsInclude: List<String> = emptyList(),
    public val assetsCompression: String? = null,
    public val buildOutput: String? = null,
    public val buildCook: Boolean? = null,
    public val exportDesktop: Boolean? = null,
    public val exportAndroid: Boolean? = null,
    public val dependencies: List<Pair<String, String>> = emptyList(),
    public val profiles: List<Profile> = emptyList(),
    public val warnings: List<String> = emptyList(),
) {
    public data class Profile(
        public val name: String,
        public val optimize: Int = 0,
        public val debugSymbols: Boolean = false,
    )

    public fun profile(name: String): Profile? = profiles.firstOrNull { it.name == name }

    public companion object {
        /** Parses [file] when it exists; null when there is no ma3d.rot. */
        public fun read(file: File): Ma3dRotFile? = if (file.isFile) parse(file.readText()) else null

        /** Parses ma3d.rot [text]; malformed input yields warnings, not throws. */
        public fun parse(text: String): Ma3dRotFile {
            val parser = Parser(tokenize(text))
            return parser.parseFile()
        }

        private sealed interface Token {
            data class Ident(
                val value: String,
            ) : Token

            data class Str(
                val value: String,
            ) : Token

            data class Num(
                val value: String,
            ) : Token

            data class Symbol(
                val value: Char,
            ) : Token
        }

        private fun tokenize(text: String): List<Token> {
            val tokens = mutableListOf<Token>()
            var index = 0
            while (index < text.length) {
                val char = text[index]
                val commentEnd = commentEndAt(text, index)
                when {
                    char.isWhitespace() -> index++
                    commentEnd != null -> index = commentEnd
                    char == '"' -> {
                        val (value, next) = readString(text, index)
                        tokens += Token.Str(value)
                        index = next
                    }
                    char.isLetter() || char == '_' -> {
                        val end = scanWhile(text, index) { it.isLetterOrDigit() || it == '_' }
                        tokens += Token.Ident(text.substring(index, end))
                        index = end
                    }
                    isNumberStart(text, index) -> {
                        val end = scanWhile(text, index + 1) { it.isDigit() || it == '.' }
                        tokens += Token.Num(text.substring(index, end))
                        index = end
                    }
                    else -> {
                        tokens += Token.Symbol(char)
                        index++
                    }
                }
            }
            return tokens
        }

        /** End offset when a comment starts at [index], else null. */
        private fun commentEndAt(
            text: String,
            index: Int,
        ): Int? =
            when {
                text[index] == '#' -> lineEnd(text, index)
                text[index] == '/' && text.getOrNull(index + 1) == '/' -> lineEnd(text, index)
                text[index] == '/' && text.getOrNull(index + 1) == '*' -> {
                    val end = text.indexOf("*/", index + 2)
                    if (end < 0) text.length else end + 2
                }
                else -> null
            }

        private fun lineEnd(
            text: String,
            index: Int,
        ): Int {
            var end = index
            while (end < text.length && text[end] != '\n') end++
            return end
        }

        private fun isNumberStart(
            text: String,
            index: Int,
        ): Boolean =
            text[index].isDigit() ||
                (text[index] == '-' && text.getOrNull(index + 1)?.isDigit() == true)

        private fun scanWhile(
            text: String,
            start: Int,
            accept: (Char) -> Boolean,
        ): Int {
            var end = start
            while (end < text.length && accept(text[end])) end++
            return end
        }

        private fun readString(
            text: String,
            start: Int,
        ): Pair<String, Int> {
            val out = StringBuilder()
            var index = start + 1
            while (index < text.length && text[index] != '"') {
                if (text[index] == '\\' && index + 1 < text.length) {
                    index++
                    out.append(
                        when (text[index]) {
                            'n' -> '\n'
                            't' -> '\t'
                            'r' -> '\r'
                            else -> text[index]
                        },
                    )
                } else {
                    out.append(text[index])
                }
                index++
            }
            return out.toString() to minOf(index + 1, text.length)
        }

        private class Parser(
            private val tokens: List<Token>,
        ) {
            private var index: Int = 0
            private val warnings: MutableList<String> = mutableListOf()
            private val values: MutableMap<String, Any?> = mutableMapOf()
            private val dependencies: MutableList<Pair<String, String>> = mutableListOf()
            private val profiles: MutableList<Profile> = mutableListOf()

            fun parseFile(): Ma3dRotFile {
                parseSection(path = "")
                return Ma3dRotFile(
                    schema = intValue("project.schema"),
                    name = stringValue("project.name"),
                    version = stringValue("project.version"),
                    entry = stringValue("project.entry"),
                    windowTitle = stringValue("window.title"),
                    windowWidth = intValue("window.width"),
                    windowHeight = intValue("window.height"),
                    renderBackend = stringValue("render.backend"),
                    desktopEnabled = boolValue("targets.desktop.enabled"),
                    androidEnabled = boolValue("targets.android.enabled"),
                    androidApplicationId = stringValue("targets.android.applicationId"),
                    assetsInclude = listValue("assets.include"),
                    assetsCompression = stringValue("assets.compression"),
                    buildOutput = stringValue("build.output"),
                    buildCook = boolValue("build.cook"),
                    exportDesktop = boolValue("build.exportDesktop"),
                    exportAndroid = boolValue("build.exportAndroid"),
                    dependencies = dependencies.toList(),
                    profiles = profiles.toList(),
                    warnings = warnings.toList(),
                )
            }

            private fun stringValue(path: String): String? = values[path] as? String

            private fun intValue(path: String): Int? = (values[path] as? Number)?.toInt()

            private fun boolValue(path: String): Boolean? = values[path] as? Boolean

            @Suppress("UNCHECKED_CAST")
            private fun listValue(path: String): List<String> = (values[path] as? List<*>)?.filterIsInstance<String>() ?: emptyList()

            private fun peek(): Token? = tokens.getOrNull(index)

            private fun next(): Token? = tokens.getOrNull(index++)

            private fun atSymbol(char: Char): Boolean = peek() == Token.Symbol(char)

            /**
             * Parses statements until `}` or EOF. [path] is the dotted
             * section path (`targets.android`), empty at the top level.
             */
            private fun parseSection(path: String) {
                while (true) {
                    val token = peek() ?: return
                    if (token == Token.Symbol('}')) {
                        next()
                        return
                    }
                    if (token !is Token.Ident) {
                        warnings += "ma3d.rot: unexpected token $token in section '${path.ifEmpty { "<root>" }}'"
                        next()
                        continue
                    }
                    next()
                    when {
                        atSymbol('{') -> {
                            next()
                            parseNested(path, token.value)
                        }
                        atSymbol('=') -> {
                            next()
                            val value = parseLiteral()
                            val key = if (path.isEmpty()) token.value else "$path.${token.value}"
                            if (key !in KNOWN_KEYS && !key.startsWith("profiles.")) {
                                warnings += "ma3d.rot: unknown key '$key' (toolchain validates the schema)"
                            }
                            values[key] = value
                        }
                        atSymbol('(') -> parseCall(path, token.value)
                        else -> warnings += "ma3d.rot: expected '{', '=' or '(' after '${token.value}'"
                    }
                }
            }

            private fun parseNested(
                path: String,
                name: String,
            ) {
                val child = if (path.isEmpty()) name else "$path.$name"
                if (path == "profiles") {
                    val before = values.keys.toSet()
                    parseSection(child)
                    profiles +=
                        Profile(
                            name = name,
                            optimize = intValue("$child.optimize") ?: 0,
                            debugSymbols = boolValue("$child.debugSymbols") ?: false,
                        )
                    values.keys.removeAll(values.keys - before)
                    return
                }
                if (path.isEmpty() && name !in KNOWN_SECTIONS) {
                    warnings += "ma3d.rot: unknown section '$name' (toolchain validates the schema)"
                }
                parseSection(child)
            }

            private fun parseCall(
                path: String,
                name: String,
            ) {
                next() // '('
                val arguments = mutableListOf<Any?>()
                while (!atSymbol(')') && peek() != null) {
                    arguments += parseLiteral()
                    if (atSymbol(',')) next()
                }
                if (atSymbol(')')) next()
                if (path == "dependencies" && name == "rotlang" && arguments.size >= 2) {
                    val dependencyName = arguments[0] as? String
                    val dependencyVersion = arguments[1] as? String
                    if (dependencyName != null && dependencyVersion != null) {
                        dependencies += dependencyName to dependencyVersion
                        return
                    }
                }
                warnings += "ma3d.rot: unsupported call '$name(...)' in section '${path.ifEmpty { "<root>" }}'"
            }

            private fun parseLiteral(): Any? =
                when (val token = next()) {
                    is Token.Str -> token.value
                    is Token.Num ->
                        token.value.toIntOrNull()
                            ?: token.value.toDoubleOrNull()
                            ?: token.value
                    is Token.Ident ->
                        when (token.value) {
                            "true" -> true
                            "false" -> false
                            "null" -> null
                            else -> token.value
                        }
                    Token.Symbol('[') -> parseList()
                    else -> {
                        warnings += "ma3d.rot: unsupported literal $token"
                        null
                    }
                }

            private fun parseList(): List<Any?> {
                val items = mutableListOf<Any?>()
                while (!atSymbol(']') && peek() != null) {
                    items += parseLiteral()
                    if (atSymbol(',')) next()
                }
                if (atSymbol(']')) next()
                return items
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
                val KNOWN_KEYS: Set<String> =
                    setOf(
                        "project.schema",
                        "project.name",
                        "project.version",
                        "project.entry",
                        "window.title",
                        "window.width",
                        "window.height",
                        "window.fullscreen",
                        "window.vsync",
                        "window.resizable",
                        "render.backend",
                        "render.msaa",
                        "render.hdr",
                        "render.maxFps",
                        "physics.gravity",
                        "physics.tickRate",
                        "physics.substeps",
                        "targets.desktop.enabled",
                        "targets.android.enabled",
                        "targets.android.minSdk",
                        "targets.android.targetSdk",
                        "targets.android.orientation",
                        "targets.android.applicationId",
                        "assets.include",
                        "assets.compression",
                        "build.output",
                        "build.cook",
                        "build.exportDesktop",
                        "build.exportAndroid",
                    )
            }
        }
    }
}

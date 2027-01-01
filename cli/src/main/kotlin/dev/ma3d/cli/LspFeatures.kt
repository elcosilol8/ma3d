package dev.ma3d.cli

import dev.ma3d.rotlang.vm.LspDiagnostic
import dev.ma3d.rotlang.vm.LspPosition
import dev.ma3d.rotlang.vm.LspRange

/**
 * Editor features computed from document text in the toolchain layer,
 * complementing the rotlang-vm language model: call hierarchy,
 * document links for imports, and selection ranges. These are pure
 * functions over the open documents, so they are unit-testable
 * without a session and never touch the filesystem (a document link
 * target is a URI the editor may open, not a file we read).
 *
 * The analysis is deliberately lexical: function declarations are
 * `fun name(` / `fn name(` at any nesting, call sites are
 * `name(` occurrences, and brace matching skips strings and line
 * comments. That is exact enough for navigation in Rotlang's
 * Kotlin-style syntax and honest about its limits (a call through a
 * variable holding a lambda is not a named call site).
 */
public object LspFeatures {
    /** One function declaration found in a document. */
    public data class FunctionDecl(
        public val name: String,
        public val uri: String,
        /** Range of the whole declaration, signature through closing brace. */
        public val range: LspRange,
        /** Range of just the function name. */
        public val selectionRange: LspRange,
        /** Offset of the opening brace of the body, -1 when bodiless. */
        public val bodyStart: Int,
        /** Offset just past the closing brace (or signature end). */
        public val bodyEnd: Int,
    )

    /** One call site: [caller] (null at top level) calls [callee]. */
    public data class CallSite(
        public val caller: FunctionDecl?,
        public val callee: String,
        public val uri: String,
        public val range: LspRange,
    )

    /** One import document link. */
    public data class DocumentLink(
        public val range: LspRange,
        public val target: String,
        public val tooltip: String,
    )

    private val FUNCTION_DECL: Regex =
        Regex("""\b(?:fun|fn)\s+(?:<[^>]*>\s*)?(?:[A-Za-z_][A-Za-z0-9_]*\.)?([A-Za-z_][A-Za-z0-9_]*)\s*\(""")

    private val IMPORT_FROM: Regex =
        Regex("""\bimport\s+(?:\{[^}]*\}|\*|[A-Za-z_][A-Za-z0-9_]*)\s+from\s+"([^"]+)"""")

    private val IMPORT_PLAIN: Regex = Regex("""\bimport\s+"([^"]+)"""")

    private val CALL: Regex = Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*\(""")

    private val NON_CALL_KEYWORDS: Set<String> =
        setOf(
            "if",
            "while",
            "for",
            "when",
            "match",
            "catch",
            "return",
            "fun",
            "fn",
            "data",
            "sealed",
            "enum",
            "object",
            "scene",
            "archetype",
            "try",
        )

    /** All function declarations in [text], in source order. */
    public fun functions(
        uri: String,
        text: String,
    ): List<FunctionDecl> {
        val result = mutableListOf<FunctionDecl>()
        for (match in FUNCTION_DECL.findAll(text)) {
            val nameGroup = match.groups[1] ?: continue
            val bodyStart = findBodyStart(text, match.range.last + 1)
            val bodyEnd = if (bodyStart >= 0) matchingBrace(text, bodyStart) + 1 else match.range.last + 1
            result +=
                FunctionDecl(
                    name = nameGroup.value,
                    uri = uri,
                    range =
                        LspRange(
                            LspDocumentStore.positionOf(text, match.range.first),
                            LspDocumentStore.positionOf(text, bodyEnd.coerceAtMost(text.length)),
                        ),
                    selectionRange =
                        LspRange(
                            LspDocumentStore.positionOf(text, nameGroup.range.first),
                            LspDocumentStore.positionOf(text, nameGroup.range.last + 1),
                        ),
                    bodyStart = bodyStart,
                    bodyEnd = bodyEnd,
                )
        }
        return result
    }

    /** Declaration of [name] in any of [documents] (uri to text), if any. */
    public fun declarationOf(
        name: String,
        documents: Map<String, String>,
    ): FunctionDecl? =
        documents.entries
            .sortedBy { it.key }
            .firstNotNullOfOrNull { (uri, text) -> functions(uri, text).firstOrNull { it.name == name } }

    /**
     * Call sites of [callee] across [documents], excluding the
     * declaration itself. Each site knows its enclosing function.
     */
    public fun callSitesOf(
        callee: String,
        documents: Map<String, String>,
    ): List<CallSite> {
        val sites = mutableListOf<CallSite>()
        for ((uri, text) in documents.entries.sortedBy { it.key }) {
            val decls = functions(uri, text)
            val declarationOffsets =
                decls
                    .filter { it.name == callee }
                    .map { LspDocumentStore.offsetOf(text, it.selectionRange.start) }
                    .toSet()
            for (match in CALL.findAll(text)) {
                val nameGroup = match.groups[1] ?: continue
                if (nameGroup.value != callee) continue
                if (nameGroup.range.first in declarationOffsets) continue
                if (isInStringOrComment(text, nameGroup.range.first)) continue
                sites +=
                    CallSite(
                        caller = enclosingFunction(decls, text, nameGroup.range.first),
                        callee = callee,
                        uri = uri,
                        range =
                            LspRange(
                                LspDocumentStore.positionOf(text, nameGroup.range.first),
                                LspDocumentStore.positionOf(text, nameGroup.range.last + 1),
                            ),
                    )
            }
        }
        return sites
    }

    /**
     * Distinct named functions called from inside [function]'s body,
     * resolved against declarations in [documents] when present.
     * Builtins and host functions have no declaration and are skipped:
     * call hierarchy navigates user code.
     */
    public fun calleesOf(
        function: FunctionDecl,
        documents: Map<String, String>,
    ): List<Pair<FunctionDecl, List<LspRange>>> {
        val text = documents[function.uri] ?: return emptyList()
        if (function.bodyStart < 0) return emptyList()
        val body = text.substring(function.bodyStart, function.bodyEnd.coerceAtMost(text.length))
        val byName = mutableMapOf<String, MutableList<LspRange>>()
        for (match in CALL.findAll(body)) {
            val nameGroup = match.groups[1] ?: continue
            val name = nameGroup.value
            if (name in NON_CALL_KEYWORDS || name == function.name) continue
            val offset = function.bodyStart + nameGroup.range.first
            if (isInStringOrComment(text, offset)) continue
            byName.getOrPut(name) { mutableListOf() } +=
                LspRange(
                    LspDocumentStore.positionOf(text, offset),
                    LspDocumentStore.positionOf(text, offset + name.length),
                )
        }
        return byName.entries
            .sortedBy { it.key }
            .mapNotNull { (name, ranges) ->
                declarationOf(name, documents)?.let { declaration -> declaration to ranges }
            }
    }

    /**
     * Import document links: `import { x } from "mathx"` and
     * `import "mathx"` link to the sibling `mathx.rot` URI.
     */
    public fun documentLinks(
        uri: String,
        text: String,
    ): List<DocumentLink> {
        val links = mutableListOf<DocumentLink>()
        val seen = mutableSetOf<Int>()
        for (regex in listOf(IMPORT_FROM, IMPORT_PLAIN)) {
            for (match in regex.findAll(text)) {
                val pathGroup = match.groups[1] ?: continue
                if (!seen.add(pathGroup.range.first)) continue
                links +=
                    DocumentLink(
                        range =
                            LspRange(
                                LspDocumentStore.positionOf(text, pathGroup.range.first),
                                LspDocumentStore.positionOf(text, pathGroup.range.last + 1),
                            ),
                        target = resolveImportUri(uri, pathGroup.value),
                        tooltip = "Open Rotlang module ${pathGroup.value}",
                    )
            }
        }
        return links.sortedBy { it.range.start.line * 100000 + it.range.start.character }
    }

    /** Resolves an import path against the importing document URI. */
    public fun resolveImportUri(
        uri: String,
        importPath: String,
    ): String {
        val withExtension = if (importPath.endsWith(".rot")) importPath else "$importPath.rot"
        if (withExtension.startsWith("/") || "://" in withExtension) return withExtension
        val directory = uri.substringBeforeLast('/', "")
        val segments = mutableListOf<String>()
        val base = if (directory.isEmpty()) withExtension else "$directory/$withExtension"
        for (segment in base.split('/')) {
            when (segment) {
                "." -> Unit
                ".." -> if (segments.isNotEmpty() && segments.last() != "..") segments.removeLast() else segments += segment
                else -> segments += segment
            }
        }
        // Preserve the scheme's empty segment (file:///...).
        return segments.joinToString("/")
    }

    /**
     * Nested selection ranges at [position], innermost first: word,
     * trimmed line, enclosing brace block, whole document. Duplicates
     * collapse. This backs expand-selection in editors.
     */
    public fun selectionRanges(
        text: String,
        position: LspPosition,
    ): List<LspRange> {
        val offset = LspDocumentStore.offsetOf(text, position) ?: return emptyList()
        val ranges = mutableListOf<LspRange>()
        LspDocumentStore.wordAt(text, position)?.let { ranges += it.second }
        lineRange(text, position.line)?.let { ranges += it }
        enclosingBlock(text, offset)?.let { (start, end) ->
            ranges +=
                LspRange(
                    LspDocumentStore.positionOf(text, start),
                    LspDocumentStore.positionOf(text, end),
                )
        }
        ranges +=
            LspRange(
                LspPosition(0, 0),
                LspDocumentStore.positionOf(text, text.length),
            )
        return ranges.distinct()
    }

    private fun lineRange(
        text: String,
        line: Int,
    ): LspRange? {
        val lines = text.lines()
        val content = lines.getOrNull(line) ?: return null
        val trimmedStart = content.indexOfFirst { !it.isWhitespace() }
        if (trimmedStart < 0) return null
        val trimmedEnd = content.indexOfLast { !it.isWhitespace() } + 1
        return LspRange(LspPosition(line, trimmedStart), LspPosition(line, trimmedEnd))
    }

    /** Innermost `{...}` block containing [offset], as offsets. */
    private fun enclosingBlock(
        text: String,
        offset: Int,
    ): Pair<Int, Int>? {
        val stack = mutableListOf<Int>()
        var index = 0
        var best: Pair<Int, Int>? = null
        while (index < text.length) {
            val skipped = skipStringOrComment(text, index)
            if (skipped != null) {
                index = skipped
                continue
            }
            when (text[index]) {
                '{' -> stack += index
                '}' -> {
                    val start = stack.removeLastOrNull()
                    if (start != null && offset in start..index) {
                        if (best == null || index - start < best.second - best.first) {
                            best = start to index + 1
                        }
                    }
                }
            }
            index++
        }
        return best
    }

    private fun enclosingFunction(
        decls: List<FunctionDecl>,
        text: String,
        offset: Int,
    ): FunctionDecl? =
        decls
            .filter { decl -> decl.bodyStart >= 0 && offset in decl.bodyStart until decl.bodyEnd }
            .minByOrNull { decl -> decl.bodyEnd - decl.bodyStart }
            ?.also { decl -> check(decl.uri.isNotEmpty() && text.isNotEmpty()) }

    /** Offset of the body's `{`, skipping the signature; -1 if none. */
    private fun findBodyStart(
        text: String,
        from: Int,
    ): Int {
        var depth = 1
        var index = from
        while (index < text.length) {
            val skipped = skipStringOrComment(text, index)
            if (skipped != null) {
                index = skipped
                continue
            }
            when (text[index]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) {
                        // Signature closed; body brace or expression follows.
                        var cursor = index + 1
                        while (cursor < text.length && text[cursor] != '{' && text[cursor] != '\n') {
                            if (text[cursor] == '=') return -1
                            cursor++
                        }
                        return if (cursor < text.length && text[cursor] == '{') cursor else -1
                    }
                }
            }
            index++
        }
        return -1
    }

    /** Offset of the `}` matching the `{` at [open], or text end. */
    private fun matchingBrace(
        text: String,
        open: Int,
    ): Int {
        var depth = 0
        var index = open
        while (index < text.length) {
            val skipped = skipStringOrComment(text, index)
            if (skipped != null) {
                index = skipped
                continue
            }
            when (text[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return index
                }
            }
            index++
        }
        return text.length - 1
    }

    private fun isInStringOrComment(
        text: String,
        offset: Int,
    ): Boolean {
        var index = 0
        while (index < offset) {
            val skipped = skipStringOrComment(text, index)
            if (skipped != null) {
                if (offset < skipped) return true
                index = skipped
            } else {
                index++
            }
        }
        return false
    }

    /**
     * When a string or comment starts at [index], the offset just past
     * it; otherwise null. Line comments, block comments and both
     * quote styles are skipped; escapes inside strings are honored.
     */
    private fun skipStringOrComment(
        text: String,
        index: Int,
    ): Int? {
        val char = text[index]
        if (char == '/' && text.getOrNull(index + 1) == '/') {
            var end = index
            while (end < text.length && text[end] != '\n') end++
            return end
        }
        if (char == '/' && text.getOrNull(index + 1) == '*') {
            val end = text.indexOf("*/", index + 2)
            return if (end < 0) text.length else end + 2
        }
        if (char == '"' || char == '\'') {
            var end = index + 1
            while (end < text.length) {
                if (text[end] == '\\') {
                    end += 2
                    continue
                }
                if (text[end] == char) return end + 1
                if (text[end] == '\n' && char == '\'') return end
                end++
            }
            return text.length
        }
        return null
    }
}

/** JSON conversions for LSP values, shared by the session handlers. */
internal object LspJson {
    internal fun diagnosticJson(diagnostic: LspDiagnostic): JsonValue {
        val entries =
            mutableListOf(
                "range" to rangeJson(diagnostic.range),
                "severity" to JsonValue.Num(diagnostic.severity.toLong()),
                "source" to JsonValue.Str(diagnostic.source),
                "message" to JsonValue.Str(diagnostic.message),
            )
        diagnostic.code?.let { entries += "code" to JsonValue.Str(it) }
        return JsonValue.Obj(entries)
    }

    internal fun workspaceEditJson(
        uri: String,
        edits: List<Pair<LspRange, String>>,
    ): JsonValue =
        jsonObj(
            "changes" to
                jsonObj(
                    uri to
                        JsonValue.Arr(
                            edits.map { (range, newText) ->
                                jsonObj(
                                    "range" to rangeJson(range),
                                    "newText" to JsonValue.Str(newText),
                                )
                            },
                        ),
                ),
        )

    internal fun positionJson(position: LspPosition): JsonValue =
        jsonObj(
            "line" to JsonValue.Num(position.line.toLong()),
            "character" to JsonValue.Num(position.character.toLong()),
        )

    internal fun rangeJson(range: LspRange): JsonValue = jsonObj("start" to positionJson(range.start), "end" to positionJson(range.end))

    internal fun parsePosition(value: JsonValue): LspPosition =
        LspPosition(
            line = value.member("line")?.asInt() ?: 0,
            character = value.member("character")?.asInt() ?: 0,
        )

    internal fun parseRange(value: JsonValue): LspRange? {
        val start = value.member("start") ?: return null
        val end = value.member("end") ?: return null
        return LspRange(parsePosition(start), parsePosition(end))
    }

    internal fun positionInRange(
        position: LspPosition,
        range: LspRange,
    ): Boolean {
        val afterStart =
            position.line > range.start.line ||
                (position.line == range.start.line && position.character >= range.start.character)
        val beforeEnd =
            position.line < range.end.line ||
                (position.line == range.end.line && position.character <= range.end.character)
        return afterStart && beforeEnd
    }
}

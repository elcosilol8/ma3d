package dev.ma3d.cli

import dev.ma3d.rotlang.vm.LspPosition
import dev.ma3d.rotlang.vm.LspRange

/**
 * Open-document store for the Rotlang LSP stdio server: the text the
 * client says each `file://` document currently holds, with incremental
 * (`TextDocumentSyncKind.Incremental`) change application.
 *
 * Positions are LSP positions: 0-based line, 0-based character in
 * UTF-16 code units, which is exactly Kotlin [String] indexing, so no
 * transcoding is needed for the negotiated `utf-16` position encoding.
 * Lines split on `\n`; a trailing `\r` (CRLF files) belongs to the line
 * content for offset math but is not addressable past the line end,
 * matching how editors report positions in CRLF documents.
 */
public class LspDocumentStore {
    /** One open document as last reported by the client. */
    public data class Document(
        public val uri: String,
        public val languageId: String,
        public val version: Int,
        public val text: String,
    )

    /** One `contentChanges` entry: a ranged edit, or full replacement. */
    public data class Change(
        public val range: LspRange?,
        public val text: String,
    )

    private val documents: MutableMap<String, Document> = mutableMapOf()

    public fun open(
        uri: String,
        languageId: String,
        version: Int,
        text: String,
    ): Document {
        val document = Document(uri, languageId, version, text)
        documents[uri] = document
        return document
    }

    public fun get(uri: String): Document? = documents[uri]

    public fun close(uri: String): Document? = documents.remove(uri)

    public fun uris(): List<String> = documents.keys.sorted()

    public val size: Int get() = documents.size

    /**
     * Applies [changes] in order (each range addresses the text after
     * the previous change, per LSP) and stores the result at [version].
     * Returns the updated document, or null when [uri] is not open or a
     * change range is invalid; on failure the stored text is untouched
     * so one bad edit cannot corrupt the session.
     */
    public fun applyChanges(
        uri: String,
        version: Int,
        changes: List<Change>,
    ): Document? {
        val current = documents[uri] ?: return null
        var text = current.text
        for (change in changes) {
            text = applyChange(text, change) ?: return null
        }
        val updated = current.copy(version = version, text = text)
        documents[uri] = updated
        return updated
    }

    /** Replaces the whole text (didSave with text, or a full sync). */
    public fun replace(
        uri: String,
        version: Int,
        text: String,
    ): Document? {
        val current = documents[uri] ?: return null
        val updated = current.copy(version = version, text = text)
        documents[uri] = updated
        return updated
    }

    private fun applyChange(
        text: String,
        change: Change,
    ): String? {
        val range = change.range ?: return change.text
        val start = offsetOf(text, range.start) ?: return null
        val end = offsetOf(text, range.end) ?: return null
        if (end < start) return null
        return text.substring(0, start) + change.text + text.substring(end)
    }

    public companion object {
        /**
         * Offset of [position] in [text], or null when the line does
         * not exist or the character is past the line's content
         * (excluding the `\r` of a CRLF terminator). A position exactly
         * at the line end is valid (insertion point before the break).
         */
        public fun offsetOf(
            text: String,
            position: LspPosition,
        ): Int? {
            if (position.line < 0 || position.character < 0) return null
            var line = 0
            var lineStart = 0
            while (line < position.line) {
                val newline = text.indexOf('\n', lineStart)
                if (newline < 0) return null
                lineStart = newline + 1
                line++
            }
            var lineEnd = text.indexOf('\n', lineStart)
            if (lineEnd < 0) lineEnd = text.length
            var contentEnd = lineEnd
            if (contentEnd > lineStart && text[contentEnd - 1] == '\r') contentEnd--
            if (lineStart + position.character > contentEnd) return null
            return lineStart + position.character
        }

        /** LSP position of [offset] in [text]; offsets clamp to the text. */
        public fun positionOf(
            text: String,
            offset: Int,
        ): LspPosition {
            val clamped = offset.coerceIn(0, text.length)
            var line = 0
            var lineStart = 0
            var index = 0
            while (index < clamped) {
                if (text[index] == '\n') {
                    line++
                    lineStart = index + 1
                }
                index++
            }
            return LspPosition(line, clamped - lineStart)
        }

        /**
         * Identifier word touching [position], with its range, or null
         * when the position is not on an identifier. Used by
         * prepareRename; the rename itself is computed by the language
         * server model in rotlang-vm.
         */
        public fun wordAt(
            text: String,
            position: LspPosition,
        ): Pair<String, LspRange>? {
            val offset = offsetOf(text, position) ?: return null
            var start = offset
            while (start > 0 && isIdentifierChar(text[start - 1])) start--
            var end = offset
            while (end < text.length && isIdentifierChar(text[end])) end++
            if (start == end) return null
            val word = text.substring(start, end)
            if (word.first().isDigit()) return null
            return word to LspRange(positionOf(text, start), positionOf(text, end))
        }

        private fun isIdentifierChar(char: Char): Boolean = char.isLetterOrDigit() || char == '_'
    }
}

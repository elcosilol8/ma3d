@file:Suppress("TooManyFunctions") // XML + CSV + table/node extensions in one data-format file

package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues

/*
 * XML and CSV for scripts: a DOM parser/serializer and a typed CSV table
 * reader with delimiter sniffing. Everything is a pure function of its input
 * text; parse errors are returned as data instead of thrown.
 *
 * Honest limits: XML namespaces are kept as literal qualified names (no
 * namespace resolution) and DTDs are skipped, not processed.
 */

/** One XML element: qualified [name], attributes, child elements and direct text. */
public data class XmlNode(
    public val name: String,
    public val attributes: Map<String, String> = emptyMap(),
    public val children: List<XmlNode> = emptyList(),
    public val text: String = "",
) {
    /** Direct text plus all descendant text, in document order. */
    public fun textContent(): String =
        buildString {
            append(text)
            for (child in children) append(child.textContent())
        }

    /** Direct children with the given qualified name. */
    public fun childrenNamed(name: String): List<XmlNode> = children.filter { it.name == name }

    public fun firstChild(name: String): XmlNode? = children.firstOrNull { it.name == name }

    /** All descendants (including self) with [name], in document order. */
    public fun findAll(name: String): List<XmlNode> {
        val out = mutableListOf<XmlNode>()

        fun walk(node: XmlNode) {
            if (node.name == name) out += node
            node.children.forEach(::walk)
        }
        walk(this)
        return out
    }

    /**
     * Slash path query such as `inventory/item/price`. A leading segment equal
     * to this node's own name is optional. `*` matches any element name and a
     * trailing `@attr` segment is not supported (read [attributes] instead).
     */
    public fun query(path: String): List<XmlNode> {
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.isEmpty()) return listOf(this)
        var current = listOf(this)
        var start = 0
        if (segments.first() == name) start = 1
        for (index in start until segments.size) {
            val segment = segments[index]
            current =
                current.flatMap { node ->
                    node.children.filter { segment == "*" || it.name == segment }
                }
            if (current.isEmpty()) break
        }
        return if (start == 1 && segments.size == 1) listOf(this) else current
    }

    /** Map form: `{name, attributes, text, children}` for script consumption. */
    public fun toRotValue(): RotValue =
        RotValue.MapValue(
            linkedMapOf(
                "name" to RotValue.StringValue(name),
                "attributes" to
                    RotValue.MapValue(
                        attributes.mapValues { (_, value) -> RotValue.StringValue(value) },
                    ),
                "text" to RotValue.StringValue(text),
                "children" to RotValue.ListValue(children.map { it.toRotValue() }),
            ),
        )

    public companion object {
        /** Inverse of [toRotValue]; null when the shape does not match. */
        public fun fromRotValue(value: RotValue): XmlNode? {
            val map = (value as? RotValue.MapValue)?.entries ?: return null
            val name = (map["name"] as? RotValue.StringValue)?.value ?: return null
            val attributes =
                ((map["attributes"] as? RotValue.MapValue)?.entries ?: emptyMap())
                    .mapValues { (_, entry) -> RotValues.render(entry) }
            val text = (map["text"] as? RotValue.StringValue)?.value ?: ""
            val children =
                ((map["children"] as? RotValue.ListValue)?.values ?: emptyList())
                    .map { fromRotValue(it) ?: return null }
            return XmlNode(name, attributes, children, text)
        }
    }
}

public object RotXml {
    public sealed interface ParseResult {
        public data class Ok(
            public val root: XmlNode,
        ) : ParseResult

        public data class Failed(
            public val message: String,
            public val line: Int,
            public val column: Int,
        ) : ParseResult
    }

    private class XmlFailure(
        message: String,
        val offset: Int,
    ) : RuntimeException(message)

    /**
     * Parses one XML document: prolog, comments, processing instructions and
     * a DOCTYPE are skipped; elements, attributes (single or double quoted),
     * CDATA sections and the predefined plus numeric entities are handled.
     * Mixed content keeps only the concatenated direct text of each element.
     */
    public fun parse(text: String): ParseResult =
        try {
            val parser = Parser(text)
            parser.skipMisc()
            val root = parser.parseElement()
            parser.skipMisc()
            if (!parser.atEnd()) parser.fail("Trailing content after root element")
            ParseResult.Ok(root)
        } catch (failure: XmlFailure) {
            val before = text.substring(0, minOf(failure.offset, text.length))
            val line = before.count { it == '\n' } + 1
            val column = failure.offset - before.lastIndexOf('\n')
            ParseResult.Failed(failure.message ?: "XML error", line, column)
        }

    /** Serializes [node]; pretty printing indents children and drops blank text. */
    public fun render(
        node: XmlNode,
        pretty: Boolean = true,
        indent: String = "  ",
    ): String {
        val out = StringBuilder()

        fun write(
            current: XmlNode,
            depth: Int,
        ) {
            if (pretty && depth > 0) out.append('\n').append(indent.repeat(depth))
            out.append('<').append(current.name)
            for ((key, value) in current.attributes) {
                out
                    .append(' ')
                    .append(key)
                    .append("=\"")
                    .append(escapeAttribute(value))
                    .append('"')
            }
            val text = if (pretty) current.text.trim() else current.text
            if (current.children.isEmpty() && text.isEmpty()) {
                out.append("/>")
                return
            }
            out.append('>')
            if (text.isNotEmpty()) out.append(escapeText(text))
            for (child in current.children) write(child, depth + 1)
            if (pretty && current.children.isNotEmpty()) {
                out.append('\n').append(indent.repeat(depth))
            }
            out.append("</").append(current.name).append('>')
        }
        write(node, 0)
        return out.toString()
    }

    public fun escapeText(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    public fun escapeAttribute(text: String): String = escapeText(text).replace("\"", "&quot;").replace("\n", "&#10;").replace("\t", "&#9;")

    private class Parser(
        private val text: String,
    ) {
        private var position: Int = 0

        fun atEnd(): Boolean = position >= text.length

        fun fail(message: String): Nothing = throw XmlFailure(message, position)

        private fun startsWith(prefix: String): Boolean = text.startsWith(prefix, position)

        private fun expect(prefix: String) {
            if (!startsWith(prefix)) fail("Expected '$prefix'")
            position += prefix.length
        }

        private fun skipWhitespace() {
            while (position < text.length && text[position].isWhitespace()) position++
        }

        /** Skips whitespace, comments, processing instructions and DOCTYPE. */
        fun skipMisc() {
            while (true) {
                skipWhitespace()
                when {
                    startsWith("<!--") -> skipUntil("-->", "comment")
                    startsWith("<?") -> skipUntil("?>", "processing instruction")
                    startsWith("<!DOCTYPE") -> skipDoctype()
                    else -> return
                }
            }
        }

        private fun skipUntil(
            terminator: String,
            what: String,
        ) {
            val end = text.indexOf(terminator, position)
            if (end < 0) fail("Unterminated $what")
            position = end + terminator.length
        }

        private fun skipDoctype() {
            var bracketDepth = 0
            while (position < text.length) {
                when (text[position]) {
                    '[' -> bracketDepth++
                    ']' -> bracketDepth--
                    '>' ->
                        if (bracketDepth <= 0) {
                            position++
                            return
                        }
                }
                position++
            }
            fail("Unterminated DOCTYPE")
        }

        private fun parseName(): String {
            val start = position
            while (position < text.length) {
                val char = text[position]
                if (char.isLetterOrDigit() || char == '_' || char == '-' || char == '.' || char == ':') {
                    position++
                } else {
                    break
                }
            }
            if (position == start) fail("Expected an element or attribute name")
            return text.substring(start, position)
        }

        fun parseElement(): XmlNode {
            expect("<")
            val name = parseName()
            val attributes = LinkedHashMap<String, String>()
            while (true) {
                skipWhitespace()
                when {
                    startsWith("/>") -> {
                        position += 2
                        return XmlNode(name, attributes)
                    }
                    startsWith(">") -> {
                        position++
                        return parseContent(name, attributes)
                    }
                    atEnd() -> fail("Unterminated element <$name>")
                    else -> {
                        val attributeName = parseName()
                        skipWhitespace()
                        expect("=")
                        skipWhitespace()
                        val quote = text.getOrNull(position)
                        if (quote != '"' && quote != '\'') fail("Attribute '$attributeName' needs a quoted value")
                        position++
                        val valueStart = position
                        val valueEnd = text.indexOf(quote, position)
                        if (valueEnd < 0) fail("Unterminated attribute '$attributeName'")
                        val raw = text.substring(valueStart, valueEnd)
                        if ('<' in raw) fail("'<' is not allowed in attribute '$attributeName'")
                        position = valueEnd + 1
                        if (attributes.put(attributeName, decodeEntities(raw)) != null) {
                            fail("Duplicate attribute '$attributeName'")
                        }
                    }
                }
            }
        }

        private fun parseContent(
            name: String,
            attributes: Map<String, String>,
        ): XmlNode {
            val children = mutableListOf<XmlNode>()
            val textContent = StringBuilder()
            while (true) {
                if (atEnd()) fail("Unclosed element <$name>")
                when {
                    startsWith("</") -> {
                        position += 2
                        val closing = parseName()
                        skipWhitespace()
                        expect(">")
                        if (closing != name) fail("Mismatched closing tag </$closing> for <$name>")
                        val directText = textContent.toString()
                        // Whitespace between child elements is layout, not content.
                        val text = if (children.isNotEmpty() && directText.isBlank()) "" else directText
                        return XmlNode(name, attributes, children, text)
                    }
                    startsWith("<!--") -> skipUntil("-->", "comment")
                    startsWith("<![CDATA[") -> {
                        position += "<![CDATA[".length
                        val end = text.indexOf("]]>", position)
                        if (end < 0) fail("Unterminated CDATA section")
                        textContent.append(text, position, end)
                        position = end + 3
                    }
                    startsWith("<?") -> skipUntil("?>", "processing instruction")
                    startsWith("<") -> children += parseElement()
                    else -> {
                        val next = text.indexOf('<', position)
                        val end = if (next < 0) text.length else next
                        textContent.append(decodeEntities(text.substring(position, end)))
                        position = end
                    }
                }
            }
        }

        private fun decodeEntities(raw: String): String {
            if ('&' !in raw) return raw
            val out = StringBuilder()
            var index = 0
            while (index < raw.length) {
                val char = raw[index]
                if (char != '&') {
                    out.append(char)
                    index++
                    continue
                }
                val semicolon = raw.indexOf(';', index)
                if (semicolon < 0) fail("Unterminated entity reference")
                val entity = raw.substring(index + 1, semicolon)
                val decoded =
                    when {
                        entity == "amp" -> "&"
                        entity == "lt" -> "<"
                        entity == "gt" -> ">"
                        entity == "quot" -> "\""
                        entity == "apos" -> "'"
                        entity.startsWith("#x") || entity.startsWith("#X") ->
                            entity.substring(2).toIntOrNull(16)?.let { codePoint(it) }
                        entity.startsWith("#") ->
                            entity.substring(1).toIntOrNull()?.let { codePoint(it) }
                        else -> null
                    } ?: fail("Unknown entity '&$entity;'")
                out.append(decoded)
                index = semicolon + 1
            }
            return out.toString()
        }

        private fun codePoint(value: Int): String? =
            if (value in 1..0x10FFFF && value !in 0xD800..0xDFFF) {
                String(Character.toChars(value))
            } else {
                null
            }
    }
}

/** Column type inferred from CSV cell text. */
public enum class CsvColumnType {
    INT,
    FLOAT,
    BOOL,
    STRING,
}

/**
 * A parsed CSV table with a header row. Cells stay text; [typedRows] converts
 * using the inferred [columnTypes] (empty cells become null).
 */
public data class CsvTable(
    public val header: List<String>,
    public val rows: List<List<String>>,
    public val delimiter: Char,
) {
    public val columnTypes: List<CsvColumnType>
        get() = header.indices.map { column -> inferColumnType(rows.mapNotNull { it.getOrNull(column) }) }

    /** Rows as maps keyed by header name; missing cells become empty strings. */
    public fun rowMaps(): List<Map<String, String>> =
        rows.map { row -> header.indices.associate { header[it] to (row.getOrNull(it) ?: "") } }

    /** Rows as typed maps: Int/Float/Bool cells converted, empty cells null. */
    public fun typedRows(): List<Map<String, RotValue>> {
        val types = columnTypes
        return rows.map { row ->
            header.indices.associate { column ->
                header[column] to convertCell(row.getOrNull(column) ?: "", types[column])
            }
        }
    }

    public fun column(name: String): List<String> {
        val index = header.indexOf(name)
        require(index >= 0) { "No CSV column '$name'" }
        return rows.map { it.getOrNull(index) ?: "" }
    }

    /** Renders back to CSV text with minimal quoting and a trailing newline. */
    public fun render(): String =
        if (header.isEmpty() && rows.isEmpty()) {
            ""
        } else {
            RotCsvTable.render(listOf(header) + rows, delimiter)
        }

    private fun convertCell(
        cell: String,
        type: CsvColumnType,
    ): RotValue {
        if (cell.isEmpty()) return RotValue.NullValue
        return when (type) {
            CsvColumnType.INT ->
                cell.toLongOrNull()?.let { RotValue.IntValue(it) }
                    ?: RotValue.StringValue(cell)
            CsvColumnType.FLOAT ->
                cell.toDoubleOrNull()?.let { RotValue.FloatValue(it) }
                    ?: RotValue.StringValue(cell)
            CsvColumnType.BOOL ->
                when (cell.lowercase()) {
                    "true" -> RotValue.BoolValue(true)
                    "false" -> RotValue.BoolValue(false)
                    else -> RotValue.StringValue(cell)
                }
            CsvColumnType.STRING -> RotValue.StringValue(cell)
        }
    }

    private fun inferColumnType(cells: List<String>): CsvColumnType {
        val present = cells.filter { it.isNotEmpty() }
        if (present.isEmpty()) return CsvColumnType.STRING
        if (present.all { it.toLongOrNull() != null }) return CsvColumnType.INT
        if (present.all { it.toDoubleOrNull() != null && it.any { char -> char.isDigit() } }) {
            return CsvColumnType.FLOAT
        }
        if (present.all { it.equals("true", true) || it.equals("false", true) }) {
            return CsvColumnType.BOOL
        }
        return CsvColumnType.STRING
    }
}

public object RotCsvTable {
    public data class Options(
        public val delimiter: Char? = null,
        public val quote: Char = '"',
        public val trimCells: Boolean = false,
        public val commentPrefix: String? = null,
        public val skipBlankLines: Boolean = true,
    )

    /**
     * Guesses the delimiter among comma, semicolon, tab and pipe by counting
     * occurrences outside quotes on the first non-blank lines. Ties and empty
     * input resolve to comma.
     */
    public fun sniffDelimiter(text: String): Char {
        val candidates = listOf(',', ';', '\t', '|')
        val lines =
            text
                .lineSequence()
                .filter { it.isNotBlank() }
                .take(8)
                .toList()
        if (lines.isEmpty()) return ','
        return candidates.maxByOrNull { candidate ->
            lines.sumOf { line -> countOutsideQuotes(line, candidate) }
        } ?: ','
    }

    private fun countOutsideQuotes(
        line: String,
        delimiter: Char,
    ): Int {
        var count = 0
        var inQuotes = false
        for (char in line) {
            when {
                char == '"' -> inQuotes = !inQuotes
                char == delimiter && !inQuotes -> count++
            }
        }
        return count
    }

    /** Parses [text] with a header row; duplicate header names get `#2` suffixes. */
    public fun parse(
        text: String,
        options: Options = Options(),
    ): CsvTable {
        val delimiter = options.delimiter ?: sniffDelimiter(text)
        val rawRows = parseRows(text, delimiter, options)
        if (rawRows.isEmpty()) return CsvTable(emptyList(), emptyList(), delimiter)
        val seen = mutableMapOf<String, Int>()
        val header =
            rawRows.first().map { name ->
                val count = (seen[name] ?: 0) + 1
                seen[name] = count
                if (count == 1) name else "$name#$count"
            }
        return CsvTable(header, rawRows.drop(1), delimiter)
    }

    /** Full RFC 4180 row parser: quoted fields may contain delimiters and newlines. */
    @Suppress("CyclomaticComplexMethod") // exhaustive dispatch; cf. detekt baseline entries for Checker
    public fun parseRows(
        text: String,
        delimiter: Char,
        options: Options = Options(),
    ): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var fieldQuoted = false
        var lineStart = true
        var index = 0

        fun endField() {
            val value = field.toString()
            row += if (options.trimCells && !fieldQuoted) value.trim() else value
            field.clear()
            fieldQuoted = false
        }

        fun endRow() {
            endField()
            val blank = row.all { it.isEmpty() }
            if (!blank || !options.skipBlankLines) rows += row
            row = mutableListOf()
        }
        while (index < text.length) {
            val char = text[index]
            if (lineStart &&
                !inQuotes &&
                options.commentPrefix != null &&
                text.startsWith(options.commentPrefix, index)
            ) {
                val newline = text.indexOf('\n', index)
                index = if (newline < 0) text.length else newline + 1
                continue
            }
            lineStart = false
            when {
                inQuotes ->
                    when {
                        char == options.quote && text.getOrNull(index + 1) == options.quote -> {
                            field.append(options.quote)
                            index++
                        }
                        char == options.quote -> inQuotes = false
                        else -> field.append(char)
                    }
                char == options.quote && field.isEmpty() -> {
                    inQuotes = true
                    fieldQuoted = true
                }
                char == delimiter -> endField()
                char == '\n' -> {
                    endRow()
                    lineStart = true
                }
                char == '\r' -> Unit
                else -> field.append(char)
            }
            index++
        }
        if (field.isNotEmpty() || row.isNotEmpty() || fieldQuoted) endRow()
        return rows
    }

    public fun render(
        rows: List<List<String>>,
        delimiter: Char = ',',
    ): String =
        rows.joinToString("\n") { row ->
            row.joinToString(delimiter.toString()) { cell ->
                if (cell.any { it == delimiter || it == '"' || it == '\n' || it == '\r' }) {
                    "\"" + cell.replace("\"", "\"\"") + "\""
                } else {
                    cell
                }
            }
        } + if (rows.isEmpty()) "" else "\n"
}

/** Immutable node edits: each returns a new tree, the original is untouched. */
public fun XmlNode.withAttribute(
    name: String,
    value: String,
): XmlNode = copy(attributes = attributes + (name to value))

public fun XmlNode.withoutAttribute(name: String): XmlNode = copy(attributes = attributes - name)

public fun XmlNode.withChild(child: XmlNode): XmlNode = copy(children = children + child)

public fun XmlNode.withText(newText: String): XmlNode = copy(text = newText)

/** Renames every element called [from] in the tree, including the root. */
public fun XmlNode.renameAll(
    from: String,
    to: String,
): XmlNode =
    copy(
        name = if (name == from) to else name,
        children = children.map { it.renameAll(from, to) },
    )

/** Removes every descendant element called [name] (the root itself is kept). */
public fun XmlNode.prune(name: String): XmlNode = copy(children = children.filter { it.name != name }.map { it.prune(name) })

/** Full document text: XML declaration plus the rendered root element. */
public fun RotXml.renderDocument(
    node: XmlNode,
    pretty: Boolean = true,
): String = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n" + render(node, pretty) + "\n"

/** Keeps only [names] columns, in the given order. Unknown names throw. */
public fun CsvTable.selectColumns(names: List<String>): CsvTable {
    val indices =
        names.map { name ->
            val index = header.indexOf(name)
            require(index >= 0) { "No CSV column '$name'" }
            index
        }
    return CsvTable(
        names,
        rows.map { row -> indices.map { row.getOrNull(it) ?: "" } },
        delimiter,
    )
}

/** Rows whose [column] cell satisfies [predicate] on its text form. */
public fun CsvTable.filterRows(
    column: String,
    predicate: (String) -> Boolean,
): CsvTable {
    val index = header.indexOf(column)
    require(index >= 0) { "No CSV column '$column'" }
    return copy(rows = rows.filter { predicate(it.getOrNull(index) ?: "") })
}

/**
 * Stable sort by one column. Numeric columns sort numerically (empty cells
 * first), text columns lexicographically; [descending] reverses the order.
 */
public fun CsvTable.sortByColumn(
    column: String,
    descending: Boolean = false,
): CsvTable {
    val index = header.indexOf(column)
    require(index >= 0) { "No CSV column '$column'" }
    val numeric = columnTypes[index] == CsvColumnType.INT || columnTypes[index] == CsvColumnType.FLOAT
    val comparator =
        if (numeric) {
            compareBy<List<String>> { it.getOrNull(index)?.toDoubleOrNull() ?: Double.NEGATIVE_INFINITY }
        } else {
            compareBy<List<String>> { it.getOrNull(index) ?: "" }
        }
    val sorted = rows.sortedWith(comparator)
    return copy(rows = if (descending) sorted.reversed() else sorted)
}

/** Distinct values of a column in first-seen order, with their counts. */
public fun CsvTable.valueCounts(column: String): List<Pair<String, Int>> {
    val counts = LinkedHashMap<String, Int>()
    for (value in column(column)) counts[value] = (counts[value] ?: 0) + 1
    return counts.entries.map { it.key to it.value }
}

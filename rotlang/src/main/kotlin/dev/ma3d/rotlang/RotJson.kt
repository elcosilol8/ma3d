package dev.ma3d.rotlang

/**
 * JSON reader/writer over [RotValue] (objects become [RotValue.MapValue],
 * arrays [RotValue.ListValue], null [RotValue.NullValue]). Written from
 * scratch: strict grammar, duplicate keys keep the last value, numbers without
 * fraction/exponent become Int when they fit in a Long. Parse errors carry a
 * 1-based line/column and never throw across the API.
 */
public object RotJson {
    public data class ParseError(
        public val message: String,
        public val line: Int,
        public val column: Int,
        public val offset: Int,
    ) {
        override fun toString(): String = "JSON error at $line:$column: $message"
    }

    public sealed interface ParseResult {
        public data class Ok(
            public val value: RotValue,
        ) : ParseResult

        public data class Failed(
            public val error: ParseError,
        ) : ParseResult
    }

    public fun parse(text: String): ParseResult {
        val parser = Parser(text)
        return try {
            parser.skipWhitespace()
            val value = parser.parseValue(0)
            parser.skipWhitespace()
            if (!parser.atEnd()) parser.fail("Trailing content after JSON value")
            ParseResult.Ok(value)
        } catch (failure: JsonFailure) {
            ParseResult.Failed(failure.error)
        }
    }

    /** Compact JSON. Function/Unit values are rejected with [IllegalArgumentException]. */
    public fun stringify(value: RotValue): String {
        val out = StringBuilder()
        write(value, out, indent = null, level = 0)
        return out.toString()
    }

    /** Pretty-printed JSON with [indent] per level; empty containers stay inline. */
    public fun pretty(
        value: RotValue,
        indent: String = "  ",
    ): String {
        val out = StringBuilder()
        write(value, out, indent = indent, level = 0)
        return out.toString()
    }

    private fun write(
        value: RotValue,
        out: StringBuilder,
        indent: String?,
        level: Int,
    ) {
        when (value) {
            is RotValue.IntValue -> out.append(value.value)
            is RotValue.FloatValue -> {
                require(value.value.isFinite()) { "JSON cannot represent ${value.value}" }
                out.append(RotValues.renderFloat(value.value))
            }
            is RotValue.BoolValue -> out.append(value.value)
            is RotValue.StringValue -> out.append(quote(value.value))
            RotValue.NullValue -> out.append("null")
            RotValue.UnitValue -> throw IllegalArgumentException("Unit has no JSON representation")
            is RotValue.FunctionValue ->
                throw IllegalArgumentException("Function values have no JSON representation")
            is RotValue.ListValue -> {
                if (value.values.isEmpty()) {
                    out.append("[]")
                    return
                }
                out.append('[')
                value.values.forEachIndexed { index, child ->
                    if (index > 0) out.append(',')
                    if (indent != null) out.append('\n').append(indent.repeat(level + 1))
                    write(child, out, indent, level + 1)
                }
                if (indent != null) out.append('\n').append(indent.repeat(level))
                out.append(']')
            }
            is RotValue.MapValue -> {
                if (value.entries.isEmpty()) {
                    out.append("{}")
                    return
                }
                out.append('{')
                var first = true
                for ((key, child) in value.entries) {
                    if (!first) out.append(',')
                    first = false
                    if (indent != null) out.append('\n').append(indent.repeat(level + 1))
                    out.append(quote(key)).append(':')
                    if (indent != null) out.append(' ')
                    write(child, out, indent, level + 1)
                }
                if (indent != null) out.append('\n').append(indent.repeat(level))
                out.append('}')
            }
        }
    }

    /** JSON string literal for [text], with all required escapes. */
    public fun quote(text: String): String {
        val out = StringBuilder(text.length + 2)
        out.append('"')
        for (ch in text) {
            when (ch) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else ->
                    if (ch.code < 0x20) {
                        out.append("\\u%04x".format(ch.code))
                    } else {
                        out.append(ch)
                    }
            }
        }
        out.append('"')
        return out.toString()
    }

    /**
     * JSON Pointer (RFC 6901) lookup: "" is the root, "/a/0/b" walks maps and
     * lists, "~1" is "/", "~0" is "~". Returns null when the pointer misses or
     * is malformed.
     */
    public fun pointer(
        root: RotValue,
        pointer: String,
    ): RotValue? {
        if (pointer.isEmpty()) return root
        if (!pointer.startsWith("/")) return null
        var current: RotValue = root
        for (raw in pointer.substring(1).split('/')) {
            val key = raw.replace("~1", "/").replace("~0", "~")
            current =
                when (val c = current) {
                    is RotValue.MapValue -> c.entries[key] ?: return null
                    is RotValue.ListValue -> {
                        val index = key.toIntOrNull() ?: return null
                        c.values.getOrNull(index) ?: return null
                    }
                    else -> return null
                }
        }
        return current
    }

    private class JsonFailure(
        val error: ParseError,
    ) : RuntimeException(error.message)

    private class Parser(
        private val text: String,
    ) {
        private var offset: Int = 0

        fun atEnd(): Boolean = offset >= text.length

        private fun peek(): Char = if (atEnd()) '\u0000' else text[offset]

        fun fail(message: String): Nothing {
            var line = 1
            var column = 1
            for (i in 0 until minOf(offset, text.length)) {
                if (text[i] == '\n') {
                    line++
                    column = 1
                } else {
                    column++
                }
            }
            throw JsonFailure(ParseError(message, line, column, offset))
        }

        fun skipWhitespace() {
            while (!atEnd() && peek() in " \t\n\r") offset++
        }

        fun parseValue(depth: Int): RotValue {
            if (depth > MAX_DEPTH) fail("JSON nesting deeper than $MAX_DEPTH")
            if (atEnd()) fail("Unexpected end of input, expected a JSON value")
            return when (peek()) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> RotValue.StringValue(parseString())
                't' -> literal("true", RotValue.BoolValue(true))
                'f' -> literal("false", RotValue.BoolValue(false))
                'n' -> literal("null", RotValue.NullValue)
                '-', in '0'..'9' -> parseNumber()
                else -> fail("Unexpected character '${peek()}', expected a JSON value")
            }
        }

        private fun literal(
            word: String,
            value: RotValue,
        ): RotValue {
            if (!text.startsWith(word, offset)) fail("Invalid literal, expected '$word'")
            offset += word.length
            return value
        }

        private fun parseObject(depth: Int): RotValue {
            offset++ // {
            val entries = LinkedHashMap<String, RotValue>()
            skipWhitespace()
            if (peek() == '}') {
                offset++
                return RotValue.MapValue(entries)
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("Expected a string key in object")
                val key = parseString()
                skipWhitespace()
                if (peek() != ':') fail("Expected ':' after object key")
                offset++
                skipWhitespace()
                entries[key] = parseValue(depth + 1)
                skipWhitespace()
                when (peek()) {
                    ',' -> offset++
                    '}' -> {
                        offset++
                        return RotValue.MapValue(entries)
                    }
                    else -> fail("Expected ',' or '}' in object")
                }
            }
        }

        private fun parseArray(depth: Int): RotValue {
            offset++ // [
            val values = mutableListOf<RotValue>()
            skipWhitespace()
            if (peek() == ']') {
                offset++
                return RotValue.ListValue(values)
            }
            while (true) {
                skipWhitespace()
                values += parseValue(depth + 1)
                skipWhitespace()
                when (peek()) {
                    ',' -> offset++
                    ']' -> {
                        offset++
                        return RotValue.ListValue(values)
                    }
                    else -> fail("Expected ',' or ']' in array")
                }
            }
        }

        private fun parseString(): String {
            offset++ // opening quote
            val out = StringBuilder()
            while (true) {
                if (atEnd()) fail("Unterminated string")
                val ch = text[offset++]
                when {
                    ch == '"' -> return out.toString()
                    ch == '\\' -> {
                        if (atEnd()) fail("Unterminated escape sequence")
                        when (val esc = text[offset++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> out.append(parseUnicodeEscape())
                            else -> fail("Invalid escape sequence '\\$esc'")
                        }
                    }
                    ch.code < 0x20 -> fail("Unescaped control character in string")
                    else -> out.append(ch)
                }
            }
        }

        private fun parseUnicodeEscape(): String {
            val first = parseHex4()
            // Combine a surrogate pair when a low surrogate follows.
            if (first in 0xD800..0xDBFF &&
                offset + 1 < text.length &&
                text[offset] == '\\' &&
                text[offset + 1] == 'u'
            ) {
                val save = offset
                offset += 2
                val second = parseHex4()
                if (second in 0xDC00..0xDFFF) {
                    val codePoint = 0x10000 + ((first - 0xD800) shl 10) + (second - 0xDC00)
                    return String(Character.toChars(codePoint))
                }
                offset = save
            }
            return first.toChar().toString()
        }

        private fun parseHex4(): Int {
            if (offset + 4 > text.length) fail("Truncated \\u escape")
            val digits = text.substring(offset, offset + 4)
            val value = digits.toIntOrNull(16) ?: fail("Invalid \\u escape '$digits'")
            offset += 4
            return value
        }

        private fun parseNumber(): RotValue {
            val start = offset
            if (peek() == '-') offset++
            when {
                peek() == '0' -> offset++
                peek() in '1'..'9' -> while (peek().isDigit()) offset++
                else -> fail("Invalid number")
            }
            var isFloat = false
            if (peek() == '.') {
                isFloat = true
                offset++
                if (!peek().isDigit()) fail("Expected a digit after '.' in number")
                while (peek().isDigit()) offset++
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                offset++
                if (peek() == '+' || peek() == '-') offset++
                if (!peek().isDigit()) fail("Expected a digit in number exponent")
                while (peek().isDigit()) offset++
            }
            val text = text.substring(start, offset)
            if (!isFloat) {
                text.toLongOrNull()?.let { return RotValue.IntValue(it) }
            }
            val value = text.toDoubleOrNull() ?: fail("Invalid number '$text'")
            return RotValue.FloatValue(value)
        }

        private companion object {
            const val MAX_DEPTH: Int = 512
        }
    }
}

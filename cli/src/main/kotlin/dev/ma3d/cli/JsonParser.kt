package dev.ma3d.cli

/**
 * Strict JSON parser producing the toolchain's [JsonValue] model: the
 * reading counterpart of the writer in `JsonValue.kt`. The toolchain
 * stays Kotlin-stdlib-only (no serialization dependency), and the LSP
 * stdio transport needs a real parser: RFC 8259 grammar, string escapes
 * including `\uXXXX` surrogate pairs, no trailing commas, no comments,
 * no unescaped control characters in strings, and a bounded nesting
 * depth so a hostile or broken client cannot overflow the stack.
 *
 * Numbers without fraction/exponent that fit in a [Long] become
 * [JsonValue.Num] (LSP ids and positions stay exact); everything else
 * becomes [JsonValue.Real]. Duplicate object keys keep the last value,
 * matching common JSON-RPC client behavior, while key order follows
 * first occurrence.
 */
public object JsonParser {
    /** Maximum nesting depth of arrays/objects. */
    public const val MAX_DEPTH: Int = 256

    /** Parse outcome: a value, or the first error with its offset. */
    public sealed interface Result {
        public data class Ok(
            public val value: JsonValue,
        ) : Result

        public data class Failed(
            public val message: String,
            public val offset: Int,
        ) : Result {
            /** 1-based `line:column` of [offset] inside [text], for humans. */
            public fun locationIn(text: String): String {
                var line = 1
                var column = 1
                var index = 0
                while (index < offset && index < text.length) {
                    if (text[index] == '\n') {
                        line++
                        column = 1
                    } else {
                        column++
                    }
                    index++
                }
                return "$line:$column"
            }
        }
    }

    /** Parses [text] as exactly one JSON value; trailing content fails. */
    public fun parse(text: String): Result {
        val parser = Parser(text)
        return try {
            parser.skipWhitespace()
            val value = parser.parseValue(0)
            parser.skipWhitespace()
            if (!parser.atEnd()) {
                parser.fail("trailing content after JSON value")
            }
            Result.Ok(value)
        } catch (error: ParseException) {
            Result.Failed(error.message ?: "invalid JSON", error.offset)
        }
    }

    private class ParseException(
        message: String,
        val offset: Int,
    ) : Exception(message)

    private class Parser(
        private val text: String,
    ) {
        private var index: Int = 0

        fun atEnd(): Boolean = index >= text.length

        fun fail(message: String): Nothing = throw ParseException(message, index)

        private fun failAt(
            message: String,
            offset: Int,
        ): Nothing = throw ParseException(message, offset)

        fun skipWhitespace() {
            while (index < text.length && text[index] in " \t\n\r") index++
        }

        private fun peek(): Char = if (index < text.length) text[index] else fail("unexpected end of input")

        private fun expect(char: Char) {
            if (index >= text.length || text[index] != char) {
                fail("expected '$char'")
            }
            index++
        }

        fun parseValue(depth: Int): JsonValue {
            if (depth > MAX_DEPTH) fail("JSON nested deeper than $MAX_DEPTH levels")
            return when (val char = peek()) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> JsonValue.Str(parseString())
                't' -> parseLiteral("true", JsonValue.Bool(true))
                'f' -> parseLiteral("false", JsonValue.Bool(false))
                'n' -> parseLiteral("null", JsonValue.Null)
                '-', in '0'..'9' -> parseNumber()
                else -> fail("unexpected character '$char'")
            }
        }

        private fun parseLiteral(
            literal: String,
            value: JsonValue,
        ): JsonValue {
            if (!text.startsWith(literal, index)) fail("invalid literal, expected '$literal'")
            index += literal.length
            return value
        }

        private fun parseObject(depth: Int): JsonValue {
            expect('{')
            val entries = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (!atEnd() && text[index] == '}') {
                index++
                return JsonValue.Obj(emptyList())
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || text[index] != '"') fail("expected object key string")
                val key = parseString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                entries[key] = parseValue(depth + 1)
                skipWhitespace()
                when {
                    atEnd() -> fail("unterminated object")
                    text[index] == ',' -> index++
                    text[index] == '}' -> {
                        index++
                        return JsonValue.Obj(entries.entries.map { it.key to it.value })
                    }
                    else -> fail("expected ',' or '}' in object")
                }
            }
        }

        private fun parseArray(depth: Int): JsonValue {
            expect('[')
            val items = mutableListOf<JsonValue>()
            skipWhitespace()
            if (!atEnd() && text[index] == ']') {
                index++
                return JsonValue.Arr(emptyList())
            }
            while (true) {
                skipWhitespace()
                items += parseValue(depth + 1)
                skipWhitespace()
                when {
                    atEnd() -> fail("unterminated array")
                    text[index] == ',' -> index++
                    text[index] == ']' -> {
                        index++
                        return JsonValue.Arr(items)
                    }
                    else -> fail("expected ',' or ']' in array")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val out = StringBuilder()
            while (true) {
                if (atEnd()) fail("unterminated string")
                val char = text[index++]
                when {
                    char == '"' -> return out.toString()
                    char == '\\' -> out.append(parseEscape())
                    char < ' ' -> failAt("unescaped control character in string", index - 1)
                    else -> out.append(char)
                }
            }
        }

        private fun parseEscape(): String {
            if (atEnd()) fail("unterminated escape sequence")
            return when (val escaped = text[index++]) {
                '"' -> "\""
                '\\' -> "\\"
                '/' -> "/"
                'b' -> "\b"
                'f' -> "\u000C"
                'n' -> "\n"
                'r' -> "\r"
                't' -> "\t"
                'u' -> parseUnicodeEscape()
                else -> failAt("invalid escape '\\$escaped'", index - 2)
            }
        }

        private fun parseUnicodeEscape(): String {
            val first = parseHexQuad()
            if (first in 0xDC00..0xDFFF) fail("unpaired low surrogate in string escape")
            if (first !in 0xD800..0xDBFF) return first.toChar().toString()
            // High surrogate: a low surrogate must follow as \uDC00-\uDFFF.
            if (index + 1 >= text.length || text[index] != '\\' || text[index + 1] != 'u') {
                fail("unpaired high surrogate in string escape")
            }
            index += 2
            val second = parseHexQuad()
            if (second !in 0xDC00..0xDFFF) fail("expected low surrogate after high surrogate")
            return String(charArrayOf(first.toChar(), second.toChar()))
        }

        private fun parseHexQuad(): Int {
            if (index + 4 > text.length) fail("truncated \\u escape")
            var value = 0
            repeat(4) {
                val digit = text[index].digitToIntOrNull(16) ?: fail("invalid hex digit in \\u escape")
                value = value * 16 + digit
                index++
            }
            return value
        }

        private fun parseNumber(): JsonValue {
            val start = index
            if (!atEnd() && text[index] == '-') index++
            if (atEnd()) failAt("invalid number", start)
            when {
                text[index] == '0' -> index++
                text[index] in '1'..'9' -> skipDigits()
                else -> failAt("invalid number", start)
            }
            val real = parseFraction() or parseExponent()
            val literal = text.substring(start, index)
            if (!real) {
                literal.toLongOrNull()?.let { return JsonValue.Num(it) }
            }
            val value = literal.toDoubleOrNull() ?: failAt("invalid number '$literal'", start)
            if (value.isInfinite()) failAt("number out of range '$literal'", start)
            return JsonValue.Real(value)
        }

        private fun skipDigits() {
            while (!atEnd() && text[index].isDigit()) index++
        }

        /** Consumes `.digits` when present; true when a fraction was read. */
        private fun parseFraction(): Boolean {
            if (atEnd() || text[index] != '.') return false
            index++
            if (atEnd() || !text[index].isDigit()) fail("expected digit after decimal point")
            skipDigits()
            return true
        }

        /** Consumes `e[+-]digits` when present; true when read. */
        private fun parseExponent(): Boolean {
            if (atEnd() || (text[index] != 'e' && text[index] != 'E')) return false
            index++
            if (!atEnd() && (text[index] == '+' || text[index] == '-')) index++
            if (atEnd() || !text[index].isDigit()) fail("expected digit in exponent")
            skipDigits()
            return true
        }
    }
}

/** Object member access for parsed JSON; null for non-objects/absent keys. */
public fun JsonValue.member(name: String): JsonValue? = (this as? JsonValue.Obj)?.entries?.firstOrNull { it.first == name }?.second

/** String value of this node, or null when it is not a JSON string. */
public fun JsonValue.asString(): String? = (this as? JsonValue.Str)?.value

/** Integer value of this node (Num, or integral Real), or null. */
public fun JsonValue.asInt(): Int? =
    when (this) {
        is JsonValue.Num -> value.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
        is JsonValue.Real ->
            value.takeIf { it == it.toLong().toDouble() && it in -2147483648.0..2147483647.0 }?.toInt()
        else -> null
    }

/** Boolean value of this node, or null when it is not a JSON boolean. */
public fun JsonValue.asBoolean(): Boolean? = (this as? JsonValue.Bool)?.value

/** Array items of this node, or null when it is not a JSON array. */
public fun JsonValue.asArray(): List<JsonValue>? = (this as? JsonValue.Arr)?.items

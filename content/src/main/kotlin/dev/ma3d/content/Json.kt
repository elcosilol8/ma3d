package dev.ma3d.content

/**
 * Complete JSON (RFC 8259) parser and writer with a typed value model,
 * JSON Pointer (RFC 6901) lookup, and precise error positions.
 * Numbers keep their raw text so 64-bit integers round-trip exactly.
 */
public sealed interface JsonValue {
    public data class JsonObject(
        public val members: Map<String, JsonValue>,
    ) : JsonValue {
        public operator fun get(key: String): JsonValue? = members[key]

        public fun require(key: String): JsonValue = members[key] ?: throw ImportException("JSON object missing key: $key")

        public fun string(key: String): String? = (members[key] as? JsonString)?.value

        public fun double(key: String): Double? = (members[key] as? JsonNumber)?.doubleValue

        public fun int(key: String): Int? = (members[key] as? JsonNumber)?.intValue

        public fun boolean(key: String): Boolean? = (members[key] as? JsonBoolean)?.value

        public fun array(key: String): List<JsonValue>? = (members[key] as? JsonArray)?.elements

        public fun obj(key: String): JsonObject? = members[key] as? JsonObject
    }

    public data class JsonArray(
        public val elements: List<JsonValue>,
    ) : JsonValue {
        public operator fun get(index: Int): JsonValue = elements[index]

        public val size: Int get() = elements.size
    }

    public data class JsonString(
        public val value: String,
    ) : JsonValue

    public data class JsonNumber(
        public val raw: String,
    ) : JsonValue {
        public val doubleValue: Double get() = raw.toDouble()
        public val longValue: Long get() = raw.toLongOrNull() ?: raw.toDouble().toLong()
        public val intValue: Int get() = longValue.toInt()
        public val isIntegral: Boolean
            get() = raw.none { it == '.' || it == 'e' || it == 'E' }

        public companion object {
            public fun of(value: Double): JsonNumber {
                require(value.isFinite()) { "JSON cannot represent non-finite numbers" }
                return JsonNumber(
                    if (value == value.toLong().toDouble() && kotlin.math.abs(value) < 1e15) {
                        value.toLong().toString()
                    } else {
                        value.toString()
                    },
                )
            }

            public fun of(value: Long): JsonNumber = JsonNumber(value.toString())

            public fun of(value: Int): JsonNumber = JsonNumber(value.toString())
        }
    }

    public data class JsonBoolean(
        public val value: Boolean,
    ) : JsonValue

    public data object JsonNull : JsonValue
}

public class JsonParseException(
    message: String,
    public val position: Int,
) : Exception("$message at position $position")

public object Json {
    public fun parse(text: String): JsonValue {
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.isAtEnd()) {
            throw JsonParseException("trailing content after JSON value", parser.position)
        }
        return value
    }

    public fun parseObject(text: String): JsonValue.JsonObject =
        parse(text) as? JsonValue.JsonObject
            ?: throw ImportException("expected a JSON object at the top level")

    private class Parser(
        private val text: String,
    ) {
        var position: Int = 0
            private set

        fun isAtEnd(): Boolean = position >= text.length

        fun skipWhitespace() {
            while (position < text.length && text[position] in " \t\n\r") position++
        }

        private fun fail(message: String): Nothing = throw JsonParseException(message, position)

        private fun peek(): Char = if (position < text.length) text[position] else fail("unexpected end of input")

        private fun expect(char: Char) {
            if (position >= text.length || text[position] != char) {
                fail("expected '$char'")
            }
            position++
        }

        fun parseValue(): JsonValue {
            skipWhitespace()
            return when (val c = peek()) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> JsonValue.JsonString(parseString())
                't' -> {
                    expectLiteral("true")
                    JsonValue.JsonBoolean(true)
                }
                'f' -> {
                    expectLiteral("false")
                    JsonValue.JsonBoolean(false)
                }
                'n' -> {
                    expectLiteral("null")
                    JsonValue.JsonNull
                }
                else -> {
                    if (c == '-' || c.isDigit()) {
                        parseNumber()
                    } else {
                        fail("unexpected character '$c'")
                    }
                }
            }
        }

        private fun expectLiteral(literal: String) {
            if (!text.startsWith(literal, position)) fail("expected '$literal'")
            position += literal.length
        }

        private fun parseObject(): JsonValue.JsonObject {
            expect('{')
            val members = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (position < text.length && text[position] == '}') {
                position++
                return JsonValue.JsonObject(members)
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("object key must be a string")
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue()
                members[key] = value
                skipWhitespace()
                when (peek()) {
                    ',' -> position++
                    '}' -> {
                        position++
                        return JsonValue.JsonObject(members)
                    }
                    else -> fail("expected ',' or '}' in object")
                }
            }
        }

        private fun parseArray(): JsonValue.JsonArray {
            expect('[')
            val elements = mutableListOf<JsonValue>()
            skipWhitespace()
            if (position < text.length && text[position] == ']') {
                position++
                return JsonValue.JsonArray(elements)
            }
            while (true) {
                elements.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> position++
                    ']' -> {
                        position++
                        return JsonValue.JsonArray(elements)
                    }
                    else -> fail("expected ',' or ']' in array")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val builder = StringBuilder()
            while (true) {
                if (position >= text.length) fail("unterminated string")
                val c = text[position++]
                when {
                    c == '"' -> return builder.toString()
                    c == '\\' -> {
                        if (position >= text.length) fail("unterminated escape")
                        when (val escaped = text[position++]) {
                            '"' -> builder.append('"')
                            '\\' -> builder.append('\\')
                            '/' -> builder.append('/')
                            'b' -> builder.append('\b')
                            'f' -> builder.append('\u000C')
                            'n' -> builder.append('\n')
                            'r' -> builder.append('\r')
                            't' -> builder.append('\t')
                            'u' -> builder.append(parseUnicodeEscape())
                            else -> fail("invalid escape '\\$escaped'")
                        }
                    }
                    c < ' ' -> fail("unescaped control character in string")
                    else -> builder.append(c)
                }
            }
        }

        private fun parseUnicodeEscape(): String {
            val first = parseHex4()
            if (first in 0xD800..0xDBFF) {
                if (position + 1 < text.length &&
                    text[position] == '\\' &&
                    text[position + 1] == 'u'
                ) {
                    position += 2
                    val second = parseHex4()
                    if (second !in 0xDC00..0xDFFF) fail("invalid low surrogate in \\u escape")
                    val codePoint = 0x10000 + ((first - 0xD800) shl 10) + (second - 0xDC00)
                    return String(Character.toChars(codePoint))
                }
                fail("unpaired high surrogate in \\u escape")
            }
            if (first in 0xDC00..0xDFFF) fail("unpaired low surrogate in \\u escape")
            return first.toChar().toString()
        }

        private fun parseHex4(): Int {
            if (position + 4 > text.length) fail("truncated \\u escape")
            var value = 0
            repeat(4) {
                val c = text[position++]
                val digit =
                    when (c) {
                        in '0'..'9' -> c - '0'
                        in 'a'..'f' -> c - 'a' + 10
                        in 'A'..'F' -> c - 'A' + 10
                        else -> fail("invalid hex digit '$c' in \\u escape")
                    }
                value = value * 16 + digit
            }
            return value
        }

        private fun parseNumber(): JsonValue.JsonNumber {
            val start = position
            if (position < text.length && text[position] == '-') position++
            if (position >= text.length) fail("truncated number")
            when {
                text[position] == '0' -> position++
                text[position].isDigit() -> consumeDigits()
                else -> fail("invalid number")
            }
            parseFraction()
            parseExponent()
            return JsonValue.JsonNumber(text.substring(start, position))
        }

        private fun consumeDigits() {
            while (position < text.length && text[position].isDigit()) position++
        }

        private fun parseFraction() {
            if (position >= text.length || text[position] != '.') return
            position++
            if (position >= text.length || !text[position].isDigit()) {
                fail("digits required after decimal point")
            }
            consumeDigits()
        }

        private fun parseExponent() {
            if (position >= text.length || (text[position] != 'e' && text[position] != 'E')) return
            position++
            if (position < text.length && (text[position] == '+' || text[position] == '-')) {
                position++
            }
            if (position >= text.length || !text[position].isDigit()) {
                fail("digits required in exponent")
            }
            consumeDigits()
        }
    }

    /** Serializes compactly, or pretty-printed with [indent] spaces when > 0. */
    public fun stringify(
        value: JsonValue,
        indent: Int = 0,
    ): String {
        val builder = StringBuilder()
        writeValue(builder, value, indent, 0)
        return builder.toString()
    }

    private fun writeValue(
        builder: StringBuilder,
        value: JsonValue,
        indent: Int,
        depth: Int,
    ) {
        when (value) {
            is JsonValue.JsonNull -> builder.append("null")
            is JsonValue.JsonBoolean -> builder.append(if (value.value) "true" else "false")
            is JsonValue.JsonNumber -> builder.append(value.raw)
            is JsonValue.JsonString -> writeString(builder, value.value)
            is JsonValue.JsonArray -> {
                if (value.elements.isEmpty()) {
                    builder.append("[]")
                    return
                }
                builder.append('[')
                value.elements.forEachIndexed { index, element ->
                    if (index > 0) builder.append(',')
                    if (indent > 0) {
                        builder.append('\n')
                        builder.append(" ".repeat(indent * (depth + 1)))
                    }
                    writeValue(builder, element, indent, depth + 1)
                }
                if (indent > 0) {
                    builder.append('\n')
                    builder.append(" ".repeat(indent * depth))
                }
                builder.append(']')
            }
            is JsonValue.JsonObject -> {
                if (value.members.isEmpty()) {
                    builder.append("{}")
                    return
                }
                builder.append('{')
                var first = true
                for ((key, member) in value.members) {
                    if (!first) builder.append(',')
                    first = false
                    if (indent > 0) {
                        builder.append('\n')
                        builder.append(" ".repeat(indent * (depth + 1)))
                    }
                    writeString(builder, key)
                    builder.append(':')
                    if (indent > 0) builder.append(' ')
                    writeValue(builder, member, indent, depth + 1)
                }
                if (indent > 0) {
                    builder.append('\n')
                    builder.append(" ".repeat(indent * depth))
                }
                builder.append('}')
            }
        }
    }

    private fun writeString(
        builder: StringBuilder,
        value: String,
    ) {
        builder.append('"')
        for (c in value) {
            when (c) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\b' -> builder.append("\\b")
                '\u000C' -> builder.append("\\f")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> {
                    if (c < ' ') {
                        builder.append("\\u")
                        builder.append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        builder.append(c)
                    }
                }
            }
        }
        builder.append('"')
    }

    /** JSON Pointer lookup: "/a/0/b" with ~0/~1 escapes; "" is the root. */
    public fun pointer(
        root: JsonValue,
        pointer: String,
    ): JsonValue? {
        if (pointer.isEmpty()) return root
        require(pointer.startsWith("/")) { "JSON pointer must start with '/'" }
        var current: JsonValue = root
        for (rawToken in pointer.substring(1).split("/")) {
            val token = rawToken.replace("~1", "/").replace("~0", "~")
            current =
                when (val node = current) {
                    is JsonValue.JsonObject -> node.members[token] ?: return null
                    is JsonValue.JsonArray -> {
                        val index = token.toIntOrNull() ?: return null
                        node.elements.getOrNull(index) ?: return null
                    }
                    else -> return null
                }
        }
        return current
    }

    /** Deep equality with numeric comparison by value (1 == 1.0). */
    public fun deepEquals(
        a: JsonValue,
        b: JsonValue,
    ): Boolean =
        when {
            a is JsonValue.JsonNumber && b is JsonValue.JsonNumber ->
                a.doubleValue == b.doubleValue
            a is JsonValue.JsonObject && b is JsonValue.JsonObject ->
                a.members.keys == b.members.keys &&
                    a.members.all { (key, value) -> deepEquals(value, b.members.getValue(key)) }
            a is JsonValue.JsonArray && b is JsonValue.JsonArray ->
                a.elements.size == b.elements.size &&
                    a.elements.indices.all { deepEquals(a.elements[it], b.elements[it]) }
            else -> a == b
        }
}

/** Small builder DSL for constructing JSON documents in code. */
public class JsonObjectBuilder {
    private val members: LinkedHashMap<String, JsonValue> = linkedMapOf()

    public fun put(
        key: String,
        value: JsonValue,
    ): JsonObjectBuilder {
        members[key] = value
        return this
    }

    public fun put(
        key: String,
        value: String,
    ): JsonObjectBuilder = put(key, JsonValue.JsonString(value))

    public fun put(
        key: String,
        value: Int,
    ): JsonObjectBuilder = put(key, JsonValue.JsonNumber.of(value))

    public fun put(
        key: String,
        value: Long,
    ): JsonObjectBuilder = put(key, JsonValue.JsonNumber.of(value))

    public fun put(
        key: String,
        value: Double,
    ): JsonObjectBuilder = put(key, JsonValue.JsonNumber.of(value))

    public fun put(
        key: String,
        value: Boolean,
    ): JsonObjectBuilder = put(key, JsonValue.JsonBoolean(value))

    public fun putNull(key: String): JsonObjectBuilder = put(key, JsonValue.JsonNull)

    public fun putObject(
        key: String,
        block: JsonObjectBuilder.() -> Unit,
    ): JsonObjectBuilder = put(key, JsonObjectBuilder().apply(block).build())

    public fun putArray(
        key: String,
        values: List<JsonValue>,
    ): JsonObjectBuilder = put(key, JsonValue.JsonArray(values))

    public fun build(): JsonValue.JsonObject = JsonValue.JsonObject(members.toMap())
}

public fun jsonObject(block: JsonObjectBuilder.() -> Unit): JsonValue.JsonObject = JsonObjectBuilder().apply(block).build()

public fun jsonArrayOf(vararg values: JsonValue): JsonValue.JsonArray = JsonValue.JsonArray(values.toList())

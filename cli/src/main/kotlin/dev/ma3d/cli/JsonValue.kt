package dev.ma3d.cli

/**
 * Minimal JSON model + writer for `--json` machine-readable output.
 * The toolchain deliberately has no external dependencies (core policy:
 * Kotlin stdlib only), so this is a small, fully tested writer instead
 * of a serialization library. Rendering is deterministic: object keys
 * keep insertion order and numbers never use locale formatting.
 */
public sealed interface JsonValue {
    public data class Obj(
        public val entries: List<Pair<String, JsonValue>>,
    ) : JsonValue

    public data class Arr(
        public val items: List<JsonValue>,
    ) : JsonValue

    public data class Str(
        public val value: String,
    ) : JsonValue

    public data class Num(
        public val value: Long,
    ) : JsonValue

    public data class Real(
        public val value: Double,
    ) : JsonValue

    public data class Bool(
        public val value: Boolean,
    ) : JsonValue

    public data object Null : JsonValue

    /** Compact single-line rendering, safe to print as one stdout line. */
    public fun render(): String {
        val out = StringBuilder()
        writeTo(out)
        return out.toString()
    }

    /** Indented rendering for report files a human may open. */
    public fun renderPretty(indent: String = "  "): String {
        val out = StringBuilder()
        writePretty(out, indent, 0)
        return out.toString()
    }

    private fun writeTo(out: StringBuilder) {
        when (this) {
            is Obj -> {
                out.append('{')
                entries.forEachIndexed { index, (key, value) ->
                    if (index > 0) out.append(',')
                    out.append(quote(key)).append(':')
                    value.writeTo(out)
                }
                out.append('}')
            }
            is Arr -> {
                out.append('[')
                items.forEachIndexed { index, value ->
                    if (index > 0) out.append(',')
                    value.writeTo(out)
                }
                out.append(']')
            }
            is Str -> out.append(quote(value))
            is Num -> out.append(value)
            is Real -> out.append(renderReal(value))
            is Bool -> out.append(if (value) "true" else "false")
            Null -> out.append("null")
        }
    }

    private fun writePretty(
        out: StringBuilder,
        indent: String,
        depth: Int,
    ) {
        when (this) {
            is Obj -> {
                if (entries.isEmpty()) {
                    out.append("{}")
                    return
                }
                out.append("{\n")
                entries.forEachIndexed { index, (key, value) ->
                    out.append(indent.repeat(depth + 1)).append(quote(key)).append(": ")
                    value.writePretty(out, indent, depth + 1)
                    if (index < entries.lastIndex) out.append(',')
                    out.append('\n')
                }
                out.append(indent.repeat(depth)).append('}')
            }
            is Arr -> {
                if (items.isEmpty()) {
                    out.append("[]")
                    return
                }
                out.append("[\n")
                items.forEachIndexed { index, value ->
                    out.append(indent.repeat(depth + 1))
                    value.writePretty(out, indent, depth + 1)
                    if (index < items.lastIndex) out.append(',')
                    out.append('\n')
                }
                out.append(indent.repeat(depth)).append(']')
            }
            else -> writeTo(out)
        }
    }

    public companion object {
        /** JSON string literal for [value], with all required escapes. */
        public fun quote(value: String): String {
            val out = StringBuilder(value.length + 2)
            out.append('"')
            for (char in value) {
                when (char) {
                    '"' -> out.append("\\\"")
                    '\\' -> out.append("\\\\")
                    '\n' -> out.append("\\n")
                    '\r' -> out.append("\\r")
                    '\t' -> out.append("\\t")
                    '\b' -> out.append("\\b")
                    '\u000C' -> out.append("\\f")
                    else ->
                        if (char < ' ') {
                            out.append("\\u").append(char.code.toString(16).padStart(4, '0'))
                        } else {
                            out.append(char)
                        }
                }
            }
            out.append('"')
            return out.toString()
        }

        private fun renderReal(value: Double): String =
            when {
                value.isNaN() || value.isInfinite() -> "null"
                value == value.toLong().toDouble() -> value.toLong().toString()
                else -> value.toString()
            }
    }
}

/** Builds a [JsonValue.Obj] keeping the given key order. */
public fun jsonObj(vararg entries: Pair<String, JsonValue>): JsonValue.Obj = JsonValue.Obj(entries.toList())

/** Builds a [JsonValue.Arr] of strings. */
public fun jsonStrings(values: Iterable<String>): JsonValue.Arr = JsonValue.Arr(values.map { JsonValue.Str(it) })

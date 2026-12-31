package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue

/** Extended string algorithms: edit distance, search, casing, wrapping, templates. */
public object RotStrings {
    /** Levenshtein edit distance. */
    public fun levenshtein(
        a: String,
        b: String,
    ): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] =
                    minOf(
                        previous[j] + 1,
                        current[j - 1] + 1,
                        previous[j - 1] + cost,
                    )
            }
            val swap = previous
            previous = current
            current = swap
        }
        return previous[b.length]
    }

    /** Similarity in [0, 1] based on edit distance. */
    public fun similarity(
        a: String,
        b: String,
    ): Double {
        val longest = maxOf(a.length, b.length)
        if (longest == 0) return 1.0
        return 1.0 - levenshtein(a, b).toDouble() / longest
    }

    /** Closest candidate by edit distance, or null for an empty candidate list. */
    public fun closestMatch(
        value: String,
        candidates: List<String>,
    ): String? = candidates.minByOrNull { levenshtein(value, it) }

    /** Knuth-Morris-Pratt search: all (possibly overlapping) match indices. */
    public fun kmpSearch(
        text: String,
        pattern: String,
    ): List<Int> {
        if (pattern.isEmpty() || pattern.length > text.length) return emptyList()
        val failure = IntArray(pattern.length)
        var length = 0
        var i = 1
        while (i < pattern.length) {
            when {
                pattern[i] == pattern[length] -> failure[i++] = ++length
                length > 0 -> length = failure[length - 1]
                else -> failure[i++] = 0
            }
        }
        val matches = mutableListOf<Int>()
        var matched = 0
        for (index in text.indices) {
            while (matched > 0 && text[index] != pattern[matched]) {
                matched = failure[matched - 1]
            }
            if (text[index] == pattern[matched]) matched++
            if (matched == pattern.length) {
                matches += index - pattern.length + 1
                matched = failure[matched - 1]
            }
        }
        return matches
    }

    /** Longest common subsequence length. */
    public fun lcsLength(
        a: String,
        b: String,
    ): Int {
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                dp[i][j] =
                    if (a[i - 1] == b[j - 1]) {
                        dp[i - 1][j - 1] + 1
                    } else {
                        maxOf(dp[i - 1][j], dp[i][j - 1])
                    }
            }
        }
        return dp[a.length][b.length]
    }

    /** One longest common subsequence. */
    public fun lcs(
        a: String,
        b: String,
    ): String {
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                dp[i][j] =
                    if (a[i - 1] == b[j - 1]) {
                        dp[i - 1][j - 1] + 1
                    } else {
                        maxOf(dp[i - 1][j], dp[i][j - 1])
                    }
            }
        }
        val result = StringBuilder()
        var i = a.length
        var j = b.length
        while (i > 0 && j > 0) {
            when {
                a[i - 1] == b[j - 1] -> {
                    result.append(a[i - 1])
                    i--
                    j--
                }
                dp[i - 1][j] >= dp[i][j - 1] -> i--
                else -> j--
            }
        }
        return result.reverse().toString()
    }

    public fun isPalindrome(
        text: String,
        ignoreCase: Boolean = true,
    ): Boolean {
        val cleaned = text.filter { it.isLetterOrDigit() }
        val normalised = if (ignoreCase) cleaned.lowercase() else cleaned
        return normalised == normalised.reversed()
    }

    public fun countOccurrences(
        text: String,
        needle: String,
    ): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var index = text.indexOf(needle)
        while (index >= 0) {
            count++
            index = text.indexOf(needle, index + needle.length)
        }
        return count
    }

    public fun toSnakeCase(text: String): String = splitWords(text).joinToString("_") { it.lowercase() }

    public fun toKebabCase(text: String): String = splitWords(text).joinToString("-") { it.lowercase() }

    public fun toCamelCase(text: String): String {
        val words = splitWords(text)
        if (words.isEmpty()) return ""
        return words.first().lowercase() +
            words.drop(1).joinToString("") { it.lowercase().replaceFirstChar { c -> c.uppercase() } }
    }

    public fun toPascalCase(text: String): String =
        splitWords(text).joinToString("") { it.lowercase().replaceFirstChar { c -> c.uppercase() } }

    public fun toTitleCase(text: String): String = text.lowercase().replace(Regex("\\b[a-z]")) { it.value.uppercase() }

    /** Splits camelCase/snake_case/kebab-case/spaces into words. */
    public fun splitWords(text: String): List<String> {
        val words = mutableListOf<String>()
        val current = StringBuilder()
        for (index in text.indices) {
            val ch = text[index]
            when {
                ch == '_' || ch == '-' || ch == ' ' || ch == '.' -> {
                    if (current.isNotEmpty()) {
                        words += current.toString()
                        current.clear()
                    }
                }
                ch.isUpperCase() &&
                    current.isNotEmpty() &&
                    (text[index - 1].isLowerCase() || text[index - 1].isDigit()) -> {
                    words += current.toString()
                    current.clear()
                    current.append(ch)
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) words += current.toString()
        return words
    }

    /** Word-wraps [text] to [width] columns. */
    public fun wrap(
        text: String,
        width: Int,
    ): List<String> {
        require(width > 0) { "wrap width must be positive" }
        val lines = mutableListOf<String>()
        for (paragraph in text.split("\n")) {
            if (paragraph.isEmpty()) {
                lines += ""
                continue
            }
            var line = StringBuilder()
            for (word in paragraph.split(" ")) {
                when {
                    line.isEmpty() -> line.append(word)
                    line.length + 1 + word.length <= width -> line.append(' ').append(word)
                    else -> {
                        lines += line.toString()
                        line = StringBuilder(word)
                    }
                }
            }
            lines += line.toString()
        }
        return lines
    }

    public fun truncate(
        text: String,
        maxLength: Int,
        ellipsis: String = "…",
    ): String =
        if (text.length <= maxLength) {
            text
        } else if (maxLength <= ellipsis.length) {
            text.substring(0, maxOf(maxLength, 0))
        } else {
            text.substring(0, maxLength - ellipsis.length) + ellipsis
        }

    /** Indents every line of [text] with [prefix]. */
    public fun indent(
        text: String,
        prefix: String = "    ",
    ): String = text.lines().joinToString("\n") { if (it.isEmpty()) it else prefix + it }

    public fun dedent(text: String): String {
        val lines = text.lines()
        val common =
            lines
                .filter { it.isNotBlank() }
                .minOfOrNull { line -> line.takeWhile { it == ' ' || it == '\t' }.length }
                ?: 0
        return lines.joinToString("\n") { it.drop(minOf(common, it.length)) }
    }

    /**
     * Renders `{name}` placeholders from [values]; `{{` and `}}` are literal
     * braces. Unknown placeholders are left as-is.
     */
    public fun template(
        text: String,
        values: Map<String, String>,
    ): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            when {
                text.startsWith("{{", i) -> {
                    out.append('{')
                    i += 2
                }
                text.startsWith("}}", i) -> {
                    out.append('}')
                    i += 2
                }
                text[i] == '{' -> {
                    val close = text.indexOf('}', i)
                    if (close < 0) {
                        out.append(text[i])
                        i++
                    } else {
                        val key = text.substring(i + 1, close)
                        out.append(values[key] ?: text.substring(i, close + 1))
                        i = close + 1
                    }
                }
                else -> {
                    out.append(text[i])
                    i++
                }
            }
        }
        return out.toString()
    }

    /** Slug for URLs/identifiers: lowercase, ASCII, hyphen-separated. */
    public fun slugify(text: String): String =
        text
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')

    public fun pluralize(
        count: Long,
        singular: String,
        plural: String = singular + "s",
    ): String = if (count == 1L) singular else plural

    /** Human byte size: 1536 -> "1.5 KiB". */
    public fun humanBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = listOf("KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble()
        var unit = -1
        while (value >= 1024 && unit < units.size - 1) {
            value /= 1024
            unit++
        }
        return "%.1f %s".format(value, units[unit])
    }

    /** Thousands separators: 1234567 -> "1,234,567". */
    public fun groupDigits(
        value: Long,
        separator: String = ",",
    ): String {
        val negative = value < 0
        val digits = kotlin.math.abs(value).toString()
        val grouped =
            digits
                .reversed()
                .chunked(3)
                .joinToString(separator)
                .reversed()
        return if (negative) "-$grouped" else grouped
    }

    /** Simple unified-diff style line diff between two texts. */
    public fun diffLines(
        before: String,
        after: String,
    ): List<String> {
        val a = before.lines()
        val b = after.lines()
        val dp = Array(a.size + 1) { IntArray(b.size + 1) }
        for (i in a.indices.reversed()) {
            for (j in b.indices.reversed()) {
                dp[i][j] =
                    if (a[i] == b[j]) {
                        dp[i + 1][j + 1] + 1
                    } else {
                        maxOf(dp[i + 1][j], dp[i][j + 1])
                    }
            }
        }
        val result = mutableListOf<String>()
        var i = 0
        var j = 0
        while (i < a.size && j < b.size) {
            when {
                a[i] == b[j] -> {
                    result += "  ${a[i]}"
                    i++
                    j++
                }
                dp[i + 1][j] >= dp[i][j + 1] -> {
                    result += "- ${a[i]}"
                    i++
                }
                else -> {
                    result += "+ ${b[j]}"
                    j++
                }
            }
        }
        while (i < a.size) result += "- ${a[i++]}"
        while (j < b.size) result += "+ ${b[j++]}"
        return result
    }
}

internal fun registerStringLib(registry: HostRegistry): List<HostFunctionDoc> {
    val docs = mutableListOf<HostFunctionDoc>()

    fun stringFn(
        name: String,
        params: List<String>,
        returnType: String,
        summary: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(
            HostSignature(name, params.map { HostParameter(it, "String") }, returnType),
        ) { args -> body(args) }
        docs +=
            HostFunctionDoc(
                name,
                "string",
                summary,
                "$name(${params.joinToString(", ") { "$it: String" }}) -> $returnType",
            )
    }

    fun text(
        args: List<RotValue>,
        index: Int,
    ): String = (args[index] as RotValue.StringValue).value
    stringFn("levenshtein", listOf("a", "b"), "Int", "Edit distance") {
        RotValue.IntValue(RotStrings.levenshtein(text(it, 0), text(it, 1)).toLong())
    }
    stringFn("similarity", listOf("a", "b"), "Float", "String similarity in [0, 1]") {
        RotValue.FloatValue(RotStrings.similarity(text(it, 0), text(it, 1)))
    }
    stringFn("snakeCase", listOf("text"), "String", "Convert to snake_case") {
        RotValue.StringValue(RotStrings.toSnakeCase(text(it, 0)))
    }
    stringFn("camelCase", listOf("text"), "String", "Convert to camelCase") {
        RotValue.StringValue(RotStrings.toCamelCase(text(it, 0)))
    }
    stringFn("pascalCase", listOf("text"), "String", "Convert to PascalCase") {
        RotValue.StringValue(RotStrings.toPascalCase(text(it, 0)))
    }
    stringFn("kebabCase", listOf("text"), "String", "Convert to kebab-case") {
        RotValue.StringValue(RotStrings.toKebabCase(text(it, 0)))
    }
    stringFn("titleCase", listOf("text"), "String", "Convert to Title Case") {
        RotValue.StringValue(RotStrings.toTitleCase(text(it, 0)))
    }
    stringFn("slugify", listOf("text"), "String", "URL slug") {
        RotValue.StringValue(RotStrings.slugify(text(it, 0)))
    }
    stringFn("isPalindrome", listOf("text"), "Bool", "Palindrome test") {
        RotValue.BoolValue(RotStrings.isPalindrome(text(it, 0)))
    }
    registry.register(
        HostSignature(
            "truncate",
            listOf(HostParameter("text", "String"), HostParameter("maxLength", "Int")),
            "String",
        ),
    ) { args ->
        RotValue.StringValue(
            RotStrings.truncate(
                (args[0] as RotValue.StringValue).value,
                (args[1] as RotValue.IntValue).value.toInt(),
            ),
        )
    }
    docs +=
        HostFunctionDoc(
            "truncate",
            "string",
            "Truncate with ellipsis",
            "truncate(text: String, maxLength: Int) -> String",
        )
    registry.register(
        HostSignature(
            "wrapText",
            listOf(HostParameter("text", "String"), HostParameter("width", "Int")),
            "List",
        ),
    ) { args ->
        RotValue.ListValue(
            RotStrings
                .wrap(
                    (args[0] as RotValue.StringValue).value,
                    (args[1] as RotValue.IntValue).value.toInt(),
                ).map { RotValue.StringValue(it) },
        )
    }
    docs +=
        HostFunctionDoc(
            "wrapText",
            "string",
            "Word-wrap to a width",
            "wrapText(text: String, width: Int) -> List",
        )
    registry.register(
        HostSignature(
            "template",
            listOf(HostParameter("text", "String"), HostParameter("values", "Map")),
            "String",
        ),
    ) { args ->
        val values =
            (args[1] as RotValue.MapValue).entries.mapValues { (_, value) ->
                RotlangStdlib.render(value)
            }
        RotValue.StringValue(
            RotStrings.template((args[0] as RotValue.StringValue).value, values),
        )
    }
    docs +=
        HostFunctionDoc(
            "template",
            "string",
            "Render {name} placeholders",
            "template(text: String, values: Map) -> String",
        )
    return docs
}

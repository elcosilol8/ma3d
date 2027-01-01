package dev.ma3d.i18n

/**
 * ICU-MessageFormat-style messages for Ma3d strings (a11y/l10n first-class
 * decision; Spanish ships alongside English, more locales are data).
 *
 * Supported subset, parsed once and formatted many times:
 * - `{name}` simple substitution
 * - `{count, plural, =0 {no enemies} one {# enemy} other {# enemies}}`
 *   with `#` replaced by the locale-formatted count
 * - `{rank, selectordinal, one {#st} two {#nd} few {#rd} other {#th}}`
 * - `{gender, select, female {She} male {He} other {They}}`
 * - `{price, number, currency:USD}`, `{ratio, number, percent}`,
 *   `{n, number, integer}`
 * - nesting (plural inside select and vice versa), `''` for a literal
 *   apostrophe, `'...'` quoting of braces.
 *
 * Malformed patterns fail at parse time with the character position, so a
 * broken translation breaks the build/validation, not the player's screen.
 */
public class MessagePattern private constructor(
    public val source: String,
    private val parts: List<Part>,
) {
    private sealed interface Part {
        data class Text(
            val text: String,
        ) : Part

        data class Arg(
            val name: String,
        ) : Part

        data class Plural(
            val name: String,
            val ordinal: Boolean,
            val exact: Map<Double, List<Part>>,
            val forms: Map<PluralCategory, List<Part>>,
        ) : Part

        data class Select(
            val name: String,
            val options: Map<String, List<Part>>,
        ) : Part

        data class NumberArg(
            val name: String,
            val style: String,
        ) : Part

        /** `#` inside a plural form: the formatted count. */
        data object CountPlaceholder : Part
    }

    /** Argument names the pattern needs (for validation against call sites). */
    public fun argumentNames(): Set<String> {
        val names = mutableSetOf<String>()

        fun visit(parts: List<Part>) {
            for (part in parts) {
                when (part) {
                    is Part.Arg -> names.add(part.name)
                    is Part.NumberArg -> names.add(part.name)
                    is Part.Plural -> {
                        names.add(part.name)
                        part.exact.values.forEach(::visit)
                        part.forms.values.forEach(::visit)
                    }
                    is Part.Select -> {
                        names.add(part.name)
                        part.options.values.forEach(::visit)
                    }
                    else -> Unit
                }
            }
        }
        visit(parts)
        return names
    }

    /** Plural categories this pattern provides forms for (completeness checks). */
    public fun pluralCategoriesUsed(): Set<PluralCategory> {
        val categories = mutableSetOf<PluralCategory>()

        fun visit(parts: List<Part>) {
            for (part in parts) {
                when (part) {
                    is Part.Plural -> {
                        categories.addAll(part.forms.keys)
                        part.exact.values.forEach(::visit)
                        part.forms.values.forEach(::visit)
                    }
                    is Part.Select -> part.options.values.forEach(::visit)
                    else -> Unit
                }
            }
        }
        visit(parts)
        return categories
    }

    public fun format(
        locale: Ma3dLocale,
        args: Map<String, Any>,
    ): String = format(locale.tag, args)

    public fun format(
        languageTag: String,
        args: Map<String, Any>,
    ): String {
        val out = StringBuilder()
        render(parts, languageTag, args, count = null, out = out)
        return out.toString()
    }

    private fun render(
        parts: List<Part>,
        languageTag: String,
        args: Map<String, Any>,
        count: Double?,
        out: StringBuilder,
    ) {
        for (part in parts) {
            when (part) {
                is Part.Text -> out.append(part.text)
                is Part.Arg -> {
                    val value =
                        args[part.name]
                            ?: throw IllegalArgumentException("missing message argument '${part.name}'")
                    out.append(value.toString())
                }
                is Part.CountPlaceholder -> {
                    val value = count ?: throw IllegalArgumentException("'#' used outside a plural form")
                    out.append(LocaleNumbers.format(value, languageTag))
                }
                is Part.NumberArg -> {
                    val value = numericArg(args, part.name)
                    out.append(formatNumberStyle(value, part.style, languageTag))
                }
                is Part.Plural -> {
                    val value = numericArg(args, part.name)
                    val exactForm = part.exact[value]
                    val form =
                        exactForm ?: run {
                            val category =
                                if (part.ordinal) {
                                    CldrPlurals.ordinalCategory(languageTag, value)
                                } else {
                                    CldrPlurals.cardinalCategory(languageTag, value)
                                }
                            part.forms[category] ?: part.forms[PluralCategory.OTHER]
                                ?: throw IllegalArgumentException("plural '${part.name}' has no 'other' form")
                        }
                    render(form, languageTag, args, count = value, out = out)
                }
                is Part.Select -> {
                    val key =
                        args[part.name]?.toString()
                            ?: throw IllegalArgumentException("missing message argument '${part.name}'")
                    val form =
                        part.options[key] ?: part.options["other"]
                            ?: throw IllegalArgumentException("select '${part.name}' has no 'other' option")
                    render(form, languageTag, args, count = count, out = out)
                }
            }
        }
    }

    private fun numericArg(
        args: Map<String, Any>,
        name: String,
    ): Double =
        when (val value = args[name]) {
            is Number -> value.toDouble()
            is String ->
                value.toDoubleOrNull()
                    ?: throw IllegalArgumentException("argument '$name' is not numeric: '$value'")
            null -> throw IllegalArgumentException("missing message argument '$name'")
            else -> throw IllegalArgumentException("argument '$name' is not numeric: $value")
        }

    private fun formatNumberStyle(
        value: Double,
        style: String,
        languageTag: String,
    ): String =
        when {
            style == "integer" -> LocaleNumbers.integer(value.toLong(), languageTag)
            style == "percent" -> LocaleNumbers.percent(value, languageTag)
            style.startsWith("currency:") ->
                LocaleNumbers.currency(value, languageTag, style.removePrefix("currency:"))
            style.isEmpty() -> LocaleNumbers.format(value, languageTag)
            else -> throw IllegalArgumentException("unknown number style '$style'")
        }

    public companion object {
        /** Parses [source]; throws [IllegalArgumentException] with position on malformed input. */
        public fun parse(source: String): MessagePattern {
            val parser = Parser(source)
            val parts = parser.parseParts(stopAtBrace = false)
            parser.expectEnd()
            return MessagePattern(source, parts)
        }
    }

    private class Parser(
        private val source: String,
    ) {
        private var pos: Int = 0

        fun expectEnd() {
            if (pos < source.length) {
                fail("unexpected trailing text")
            }
        }

        private fun fail(message: String): Nothing = throw IllegalArgumentException("message pattern error at $pos: $message in '$source'")

        fun parseParts(stopAtBrace: Boolean): List<Part> {
            val parts = mutableListOf<Part>()
            val text = StringBuilder()

            fun flush() {
                if (text.isNotEmpty()) {
                    parts.add(Part.Text(text.toString()))
                    text.clear()
                }
            }
            while (pos < source.length) {
                val char = source[pos]
                when {
                    char == '}' && stopAtBrace -> {
                        flush()
                        return parts
                    }
                    char == '}' -> fail("unmatched '}'")
                    char == '{' -> {
                        flush()
                        parts.add(parseArgument())
                    }
                    char == '#' -> {
                        flush()
                        parts.add(Part.CountPlaceholder)
                        pos++
                    }
                    char == '\'' -> {
                        if (pos + 1 < source.length && source[pos + 1] == '\'') {
                            text.append('\'')
                            pos += 2
                        } else {
                            // Quoted literal until next apostrophe.
                            pos++
                            while (pos < source.length && source[pos] != '\'') {
                                text.append(source[pos])
                                pos++
                            }
                            if (pos >= source.length) fail("unterminated quoted literal")
                            pos++
                        }
                    }
                    else -> {
                        text.append(char)
                        pos++
                    }
                }
            }
            if (stopAtBrace) fail("unterminated '{'")
            flush()
            return parts
        }

        private fun parseArgument(): Part {
            // pos at '{'
            pos++
            skipSpaces()
            val name = readIdentifier()
            if (name.isEmpty()) fail("argument name expected")
            skipSpaces()
            if (pos < source.length && source[pos] == '}') {
                pos++
                return Part.Arg(name)
            }
            expect(',')
            skipSpaces()
            val type = readIdentifier()
            skipSpaces()
            return when (type) {
                "plural", "selectordinal" -> parsePlural(name, ordinal = type == "selectordinal")
                "select" -> parseSelect(name)
                "number" -> {
                    var style = ""
                    if (pos < source.length && source[pos] == ',') {
                        pos++
                        skipSpaces()
                        val start = pos
                        while (pos < source.length && source[pos] != '}') pos++
                        style = source.substring(start, pos).trim()
                    }
                    expect('}')
                    Part.NumberArg(name, style)
                }
                else -> fail("unknown argument type '$type'")
            }
        }

        private fun parsePlural(
            name: String,
            ordinal: Boolean,
        ): Part {
            expect(',')
            val exact = LinkedHashMap<Double, List<Part>>()
            val forms = LinkedHashMap<PluralCategory, List<Part>>()
            while (true) {
                skipSpaces()
                if (pos < source.length && source[pos] == '}') {
                    pos++
                    break
                }
                if (pos < source.length && source[pos] == '=') {
                    pos++
                    val number = readNumber()
                    skipSpaces()
                    expect('{')
                    exact[number] = parseParts(stopAtBrace = true)
                    expect('}')
                } else {
                    val keyword = readIdentifier()
                    val category =
                        PluralCategory.entries.firstOrNull { it.name.lowercase() == keyword }
                            ?: fail("unknown plural category '$keyword'")
                    skipSpaces()
                    expect('{')
                    forms[category] = parseParts(stopAtBrace = true)
                    expect('}')
                }
            }
            if (PluralCategory.OTHER !in forms) {
                fail("plural '$name' must have an 'other' form")
            }
            return Part.Plural(name, ordinal, exact, forms)
        }

        private fun parseSelect(name: String): Part {
            expect(',')
            val options = LinkedHashMap<String, List<Part>>()
            while (true) {
                skipSpaces()
                if (pos < source.length && source[pos] == '}') {
                    pos++
                    break
                }
                val key = readIdentifier()
                if (key.isEmpty()) fail("select option key expected")
                skipSpaces()
                expect('{')
                options[key] = parseParts(stopAtBrace = true)
                expect('}')
            }
            if ("other" !in options) {
                fail("select '$name' must have an 'other' option")
            }
            return Part.Select(name, options)
        }

        private fun skipSpaces() {
            while (pos < source.length && source[pos] == ' ') pos++
        }

        private fun expect(char: Char) {
            skipSpaces()
            if (pos >= source.length || source[pos] != char) {
                fail("expected '$char'")
            }
            pos++
        }

        private fun readIdentifier(): String {
            val start = pos
            while (pos < source.length && (source[pos].isLetterOrDigit() || source[pos] == '_')) {
                pos++
            }
            return source.substring(start, pos)
        }

        private fun readNumber(): Double {
            val start = pos
            while (pos < source.length && (source[pos].isDigit() || source[pos] == '.' || source[pos] == '-')) {
                pos++
            }
            return source.substring(start, pos).toDoubleOrNull() ?: fail("number expected")
        }
    }
}

/** Locale number formatting by BCP-47 tag (JVM model via java.text). */
public object LocaleNumbers {
    public fun format(
        value: Double,
        languageTag: String,
        maxFractionDigits: Int = 3,
    ): String {
        val format = java.text.NumberFormat.getNumberInstance(java.util.Locale.forLanguageTag(languageTag))
        format.maximumFractionDigits = maxFractionDigits
        return format.format(value)
    }

    public fun integer(
        value: Long,
        languageTag: String,
    ): String =
        java.text.NumberFormat
            .getIntegerInstance(java.util.Locale.forLanguageTag(languageTag))
            .format(value)

    public fun percent(
        value: Double,
        languageTag: String,
    ): String =
        java.text.NumberFormat
            .getPercentInstance(java.util.Locale.forLanguageTag(languageTag))
            .format(value)

    public fun currency(
        value: Double,
        languageTag: String,
        currencyCode: String,
    ): String {
        val format = java.text.NumberFormat.getCurrencyInstance(java.util.Locale.forLanguageTag(languageTag))
        format.currency = java.util.Currency.getInstance(currencyCode)
        return format.format(value)
    }

    /** Compact notation ("1.2K" / "1,2 mil") for HUD counters. */
    public fun compact(
        value: Long,
        languageTag: String,
    ): String {
        val locale = java.util.Locale.forLanguageTag(languageTag)
        val format =
            java.text.NumberFormat.getCompactNumberInstance(
                locale,
                java.text.NumberFormat.Style.SHORT,
            )
        return format.format(value)
    }
}

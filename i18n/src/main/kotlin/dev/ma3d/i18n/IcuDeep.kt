package dev.ma3d.i18n

import kotlin.math.abs
import kotlin.math.floor

/*
 * Deeper ICU/CLDR support: data-driven plural rules, number/date skeletons,
 * bidirectional text ordering and catalog validation.
 *
 * Plural rules are stored as CLDR rule expressions ("i = 1 and v = 0") and
 * evaluated by a small parser, so adding a language is data, not code —
 * exactly how CLDR itself ships them. Skeletons implement the ICU
 * `::currency/USD .00` style subset games actually use. Bidi implements the
 * core of UAX #9 (embedding levels + visual reordering + mirroring) needed
 * to render mixed Hebrew/Arabic + Latin HUD text correctly.
 */

/**
 * CLDR plural operands for a number: n absolute value, i integer part,
 * v visible fraction digits (with trailing zeros), w without, f/t the
 * fraction digits as integers with/without trailing zeros.
 */
public data class PluralOperands(
    public val n: Double,
    public val i: Long,
    public val v: Int,
    public val w: Int,
    public val f: Long,
    public val t: Long,
) {
    public companion object {
        /** Operands from a formatted decimal string, preserving trailing zeros. */
        public fun of(text: String): PluralOperands {
            val cleaned = text.trim().removePrefix("-").removePrefix("+")
            val dot = cleaned.indexOf('.')
            val integerPart = if (dot >= 0) cleaned.substring(0, dot) else cleaned
            val fractionPart = if (dot >= 0) cleaned.substring(dot + 1) else ""
            val i = integerPart.toLongOrNull() ?: 0L
            val v = fractionPart.length
            val trimmed = fractionPart.trimEnd('0')
            val w = trimmed.length
            val f = fractionPart.toLongOrNull() ?: 0L
            val t = trimmed.toLongOrNull() ?: 0L
            val n = cleaned.toDoubleOrNull() ?: 0.0
            return PluralOperands(n, i, v, w, f, t)
        }

        /** Operands from a Double; fraction digits come from its shortest form. */
        public fun of(value: Double): PluralOperands {
            val text =
                if (value == floor(value) && abs(value) < 1e15) {
                    abs(value).toLong().toString()
                } else {
                    abs(value).toString()
                }
            return of(text)
        }
    }
}

/**
 * Evaluator for CLDR plural rule expressions: relations over operands with
 * `=`, `!=`, `in`, `not in`, ranges `a..b`, modulus `%`, combined with
 * `and`/`or` (and binds tighter). Example Russian "few":
 * `v = 0 and i % 10 = 2..4 and i % 100 != 12..14`.
 */
public object CldrRuleExpression {
    public fun evaluate(
        expression: String,
        operands: PluralOperands,
    ): Boolean {
        val orParts = splitTopLevel(expression, " or ")
        return orParts.any { orPart ->
            splitTopLevel(orPart, " and ").all { relation ->
                evaluateRelation(relation.trim(), operands)
            }
        }
    }

    private fun splitTopLevel(
        text: String,
        separator: String,
    ): List<String> = text.split(separator).map { it.trim() }.filter { it.isNotEmpty() }

    private fun evaluateRelation(
        relation: String,
        operands: PluralOperands,
    ): Boolean {
        // Forms: "operand [% modulus] (=|!=|in|not in) valueList"
        val tokens = relation.split(Regex("\\s+")).filter { it.isNotEmpty() }
        require(tokens.size >= 3) { "malformed CLDR relation: '$relation'" }
        var index = 0
        val operandName = tokens[index++]
        var value = operandValue(operandName, operands)
        if (index < tokens.size && tokens[index] == "%") {
            index++
            val modulus = tokens[index++].toDouble()
            value %= modulus
        }
        val negated: Boolean
        val operator: String
        if (tokens[index] == "not") {
            negated = true
            operator = tokens[index + 1]
            index += 2
        } else {
            operator = tokens[index++]
            negated = operator == "!="
        }
        val valueList = tokens.drop(index).joinToString(" ")
        if (operator in setOf(">=", "<=", ">", "<")) {
            val bound = valueList.trim().toDouble()
            return when (operator) {
                ">=" -> value >= bound
                "<=" -> value <= bound
                ">" -> value > bound
                else -> value < bound
            }
        }
        val matches =
            valueList.split(',').any { item ->
                val trimmed = item.trim()
                if (".." in trimmed) {
                    val (lowText, highText) = trimmed.split("..")
                    val low = lowText.trim().toDouble()
                    val high = highText.trim().toDouble()
                    value in low..high && value == floor(value)
                } else {
                    value == trimmed.toDouble()
                }
            }
        return if (negated) !matches else matches
    }

    private fun operandValue(
        name: String,
        operands: PluralOperands,
    ): Double =
        when (name) {
            "n" -> operands.n
            "i" -> operands.i.toDouble()
            "v" -> operands.v.toDouble()
            "w" -> operands.w.toDouble()
            "f" -> operands.f.toDouble()
            "t" -> operands.t.toDouble()
            else -> throw IllegalArgumentException("unknown CLDR operand '$name'")
        }
}

/**
 * Cardinal plural rules as CLDR expressions for the languages Ma3d can ship
 * next. Languages not in the table fall back to the existing [CldrPlurals]
 * implementation, then to OTHER.
 */
public object CldrRuleTable {
    private val cardinalRules: Map<String, Map<PluralCategory, String>> =
        mapOf(
            "en" to mapOf(PluralCategory.ONE to "i = 1 and v = 0"),
            "es" to
                mapOf(
                    PluralCategory.ONE to "n = 1",
                    PluralCategory.MANY to "e = 0 and i != 0 and i % 1000000 = 0 and v = 0",
                ),
            "de" to mapOf(PluralCategory.ONE to "i = 1 and v = 0"),
            "fr" to
                mapOf(
                    PluralCategory.ONE to "i = 0,1",
                    PluralCategory.MANY to "e = 0 and i != 0 and i % 1000000 = 0 and v = 0",
                ),
            "pt" to
                mapOf(
                    PluralCategory.ONE to "i = 0,1",
                    PluralCategory.MANY to "e = 0 and i != 0 and i % 1000000 = 0 and v = 0",
                ),
            "it" to
                mapOf(
                    PluralCategory.ONE to "i = 1 and v = 0",
                    PluralCategory.MANY to "e = 0 and i != 0 and i % 1000000 = 0 and v = 0",
                ),
            "ru" to
                mapOf(
                    PluralCategory.ONE to "v = 0 and i % 10 = 1 and i % 100 != 11",
                    PluralCategory.FEW to "v = 0 and i % 10 = 2..4 and i % 100 != 12..14",
                    PluralCategory.MANY to
                        "v = 0 and i % 10 = 0 or v = 0 and i % 10 = 5..9 or v = 0 and i % 100 = 11..14",
                ),
            "uk" to
                mapOf(
                    PluralCategory.ONE to "v = 0 and i % 10 = 1 and i % 100 != 11",
                    PluralCategory.FEW to "v = 0 and i % 10 = 2..4 and i % 100 != 12..14",
                    PluralCategory.MANY to
                        "v = 0 and i % 10 = 0 or v = 0 and i % 10 = 5..9 or v = 0 and i % 100 = 11..14",
                ),
            "pl" to
                mapOf(
                    PluralCategory.ONE to "i = 1 and v = 0",
                    PluralCategory.FEW to "v = 0 and i % 10 = 2..4 and i % 100 != 12..14",
                    PluralCategory.MANY to
                        "v = 0 and i != 1 and i % 10 = 0..1 or v = 0 and i % 10 = 5..9 or v = 0 and i % 100 = 12..14",
                ),
            "cs" to
                mapOf(
                    PluralCategory.ONE to "i = 1 and v = 0",
                    PluralCategory.FEW to "i = 2..4 and v = 0",
                    PluralCategory.MANY to "v != 0",
                ),
            "ar" to
                mapOf(
                    PluralCategory.ZERO to "n = 0",
                    PluralCategory.ONE to "n = 1",
                    PluralCategory.TWO to "n = 2",
                    PluralCategory.FEW to "n % 100 = 3..10",
                    PluralCategory.MANY to "n % 100 = 11..99",
                ),
            "he" to
                mapOf(
                    PluralCategory.ONE to "i = 1 and v = 0",
                    PluralCategory.TWO to "i = 2 and v = 0",
                    PluralCategory.MANY to "v = 0 and n != 0..10 and n % 10 = 0",
                ),
            "ro" to
                mapOf(
                    PluralCategory.ONE to "i = 1 and v = 0",
                    PluralCategory.FEW to "v != 0 or n = 0 or n != 1 and n % 100 = 1..19",
                ),
            "lt" to
                mapOf(
                    PluralCategory.ONE to "n % 10 = 1 and n % 100 != 11..19",
                    PluralCategory.FEW to "n % 10 = 2..9 and n % 100 != 11..19",
                    PluralCategory.MANY to "f != 0",
                ),
            "ga" to
                mapOf(
                    PluralCategory.ONE to "n = 1",
                    PluralCategory.TWO to "n = 2",
                    PluralCategory.FEW to "n = 3..6",
                    PluralCategory.MANY to "n = 7..10",
                ),
            "sl" to
                mapOf(
                    PluralCategory.ONE to "v = 0 and i % 100 = 1",
                    PluralCategory.TWO to "v = 0 and i % 100 = 2",
                    PluralCategory.FEW to "v = 0 and i % 100 = 3..4 or v != 0",
                ),
            "hr" to
                mapOf(
                    PluralCategory.ONE to "v = 0 and i % 10 = 1 and i % 100 != 11 or f % 10 = 1 and f % 100 != 11",
                    PluralCategory.FEW to
                        "v = 0 and i % 10 = 2..4 and i % 100 != 12..14 or f % 10 = 2..4 and f % 100 != 12..14",
                ),
            "sr" to
                mapOf(
                    PluralCategory.ONE to "v = 0 and i % 10 = 1 and i % 100 != 11 or f % 10 = 1 and f % 100 != 11",
                    PluralCategory.FEW to
                        "v = 0 and i % 10 = 2..4 and i % 100 != 12..14 or f % 10 = 2..4 and f % 100 != 12..14",
                ),
            "lv" to
                mapOf(
                    PluralCategory.ZERO to "n % 10 = 0 or n % 100 = 11..19",
                    PluralCategory.ONE to "n % 10 = 1 and n % 100 != 11",
                ),
            "mt" to
                mapOf(
                    PluralCategory.ONE to "n = 1",
                    PluralCategory.ZERO to "n = 0",
                    PluralCategory.TWO to "n = 2",
                    PluralCategory.FEW to "n = 0 or n % 100 = 3..10",
                    PluralCategory.MANY to "n % 100 = 11..19",
                ),
            "cy" to
                mapOf(
                    PluralCategory.ZERO to "n = 0",
                    PluralCategory.ONE to "n = 1",
                    PluralCategory.TWO to "n = 2",
                    PluralCategory.FEW to "n = 3",
                    PluralCategory.MANY to "n = 6",
                ),
            "ja" to emptyMap(),
            "zh" to emptyMap(),
            "ko" to emptyMap(),
            "id" to emptyMap(),
            "th" to emptyMap(),
            "vi" to emptyMap(),
            "tr" to mapOf(PluralCategory.ONE to "n = 1"),
            "hi" to mapOf(PluralCategory.ONE to "i = 0 or n = 1"),
            "fa" to mapOf(PluralCategory.ONE to "i = 0 or n = 1"),
            "ur" to mapOf(PluralCategory.ONE to "i = 1 and v = 0"),
            "bn" to mapOf(PluralCategory.ONE to "i = 0 or n = 1"),
            "ta" to mapOf(PluralCategory.ONE to "n = 1"),
            "el" to mapOf(PluralCategory.ONE to "n = 1"),
            "fi" to mapOf(PluralCategory.ONE to "i = 1 and v = 0"),
            "da" to mapOf(PluralCategory.ONE to "n = 1 or t != 0 and i = 0,1"),
            "nb" to mapOf(PluralCategory.ONE to "n = 1"),
            "sv" to mapOf(PluralCategory.ONE to "i = 1 and v = 0"),
            "nl" to mapOf(PluralCategory.ONE to "i = 1 and v = 0"),
            "hu" to mapOf(PluralCategory.ONE to "n = 1"),
            "bg" to mapOf(PluralCategory.ONE to "n = 1"),
            "mk" to mapOf(PluralCategory.ONE to "v = 0 and i % 10 = 1 or f % 10 = 1"),
            "sk" to
                mapOf(
                    PluralCategory.ONE to "i = 1 and v = 0",
                    PluralCategory.FEW to "i = 2..4 and v = 0",
                    PluralCategory.MANY to "v != 0",
                ),
        )

    /** Languages with data-driven rules in this table. */
    public fun languages(): Set<String> = cardinalRules.keys

    /** Categories a translation for [language] must provide. */
    public fun requiredCategories(language: String): Set<PluralCategory> {
        val rules = cardinalRules[language.lowercase()] ?: return setOf(PluralCategory.OTHER)
        return rules.keys + PluralCategory.OTHER
    }

    /**
     * Cardinal category for [value] in [language]. The CLDR `e` operand
     * (compact exponent) is 0 for plain numbers, so rules mentioning it are
     * evaluated with e = 0 by rewriting; that keeps es/fr/pt/it "many"
     * (millions) correct for non-compact formatting.
     */
    public fun cardinalCategory(
        language: String,
        value: Double,
    ): PluralCategory {
        val rules = cardinalRules[language.lowercase()] ?: return PluralCategory.OTHER
        val operands = PluralOperands.of(value)
        for ((category, expression) in rules) {
            val rewritten = expression.replace("e = 0", "n >= 0")
            if (CldrRuleExpression.evaluate(rewritten, operands)) return category
        }
        return PluralCategory.OTHER
    }

    /** Sample values that exercise every category of [language] (for QA). */
    public fun samplesFor(language: String): Map<PluralCategory, Double> {
        val found = LinkedHashMap<PluralCategory, Double>()
        val candidates =
            listOf(
                0.0,
                1.0,
                2.0,
                3.0,
                4.0,
                5.0,
                6.0,
                7.0,
                10.0,
                11.0,
                12.0,
                14.0,
                19.0,
                21.0,
                22.0,
                25.0,
                99.0,
                100.0,
                101.0,
                102.0,
                111.0,
                1.5,
                2.5,
                0.5,
                1_000_000.0,
            )
        for (candidate in candidates) {
            val category = cardinalCategory(language, candidate)
            if (category !in found) found[category] = candidate
        }
        return found
    }
}

/** Parsed ICU number skeleton, e.g. `::currency/USD .00 sign-always`. */
public data class NumberSkeleton(
    public val currencyCode: String? = null,
    public val percent: Boolean = false,
    public val compact: Boolean = false,
    public val scientific: Boolean = false,
    public val minFractionDigits: Int? = null,
    public val maxFractionDigits: Int? = null,
    public val grouping: Boolean = true,
    public val signAlways: Boolean = false,
    public val integerOnly: Boolean = false,
) {
    public companion object {
        /** Parses the skeleton subset Ma3d supports; unknown stems throw. */
        public fun parse(skeleton: String): NumberSkeleton {
            var result = NumberSkeleton()
            val body = skeleton.trim().removePrefix("::").trim()
            if (body.isEmpty()) return result
            for (stem in body.split(Regex("\\s+"))) {
                result =
                    when {
                        stem.startsWith("currency/") ->
                            result.copy(currencyCode = stem.removePrefix("currency/").uppercase())
                        stem == "percent" -> result.copy(percent = true)
                        stem == "compact-short" || stem == "compact-long" ->
                            result.copy(compact = true)
                        stem == "scientific" -> result.copy(scientific = true)
                        stem == "group-off" -> result.copy(grouping = false)
                        stem == "sign-always" -> result.copy(signAlways = true)
                        stem == "integer" -> result.copy(integerOnly = true)
                        stem.startsWith(".") -> {
                            val digits = stem.drop(1)
                            val min = digits.count { it == '0' }
                            val max = digits.count { it == '0' || it == '#' }
                            result.copy(minFractionDigits = min, maxFractionDigits = max)
                        }
                        else -> throw IllegalArgumentException("unsupported number skeleton stem '$stem'")
                    }
            }
            return result
        }
    }

    /** Formats [value] for a BCP-47 [languageTag] using java.text. */
    public fun format(
        value: Double,
        languageTag: String,
    ): String {
        val locale = java.util.Locale.forLanguageTag(languageTag)
        val format: java.text.NumberFormat =
            when {
                currencyCode != null -> {
                    val currencyFormat = java.text.NumberFormat.getCurrencyInstance(locale)
                    currencyFormat.currency = java.util.Currency.getInstance(currencyCode)
                    currencyFormat
                }
                percent -> java.text.NumberFormat.getPercentInstance(locale)
                compact -> java.text.NumberFormat.getCompactNumberInstance(locale, java.text.NumberFormat.Style.SHORT)
                scientific -> java.text.DecimalFormat("0.00E0", java.text.DecimalFormatSymbols(locale))
                integerOnly -> java.text.NumberFormat.getIntegerInstance(locale)
                else -> java.text.NumberFormat.getNumberInstance(locale)
            }
        format.isGroupingUsed = grouping
        if (compact && minFractionDigits == null && maxFractionDigits == null) {
            // ICU compact keeps one fraction digit ("1.5M", not "2M").
            format.minimumFractionDigits = 0
            format.maximumFractionDigits = 1
        }
        minFractionDigits?.let { format.minimumFractionDigits = it }
        maxFractionDigits?.let { format.maximumFractionDigits = it }
        if (integerOnly) {
            format.maximumFractionDigits = 0
        }
        val text = format.format(value)
        return if (signAlways && value > 0.0 && !text.startsWith("+")) "+$text" else text
    }
}

/**
 * ICU date/time skeleton (`yMMMd`, `Hms`, `EEEE`) mapped to a java.time
 * pattern for the locale. Field widths follow ICU: M=1-2 numeric, MMM short
 * name, MMMM long name; E..EEE short weekday, EEEE long.
 */
public object DateTimeSkeleton {
    public fun toPattern(skeleton: String): String {
        val fields = parseFields(skeleton)
        val dateFields = fields.filter { it.first in "yMd" }
        val timeFields = fields.filter { it.first in "Hhmsaz" }
        val weekday = fields.firstOrNull { it.first == 'E' }
        val ordered = mutableListOf<Pair<Char, Int>>()
        if (weekday != null) ordered += weekday
        // Canonical skeleton order (y, M, d) becomes display order (M, d, y).
        ordered += dateFields.sortedBy { "Mdy".indexOf(it.first) }
        ordered += timeFields
        val pattern = StringBuilder()
        var lastField: Char? = null
        for ((field, width) in ordered) {
            if (lastField != null) {
                pattern.append(separatorBetween(lastField, field))
            }
            pattern.append(
                when (field) {
                    'y' -> if (width == 2) "yy" else "yyyy"
                    'M' -> "M".repeat(width.coerceAtMost(4))
                    'd' -> if (width >= 2) "dd" else "d"
                    'E' -> if (width >= 4) "EEEE" else "EEE"
                    'H' -> "HH"
                    'h' -> "hh"
                    'm' -> "mm"
                    's' -> "ss"
                    'a' -> "a"
                    'z' -> "z"
                    else -> throw IllegalArgumentException("unsupported date skeleton field '$field'")
                },
            )
            lastField = field
        }
        return pattern.toString()
    }

    private fun parseFields(skeleton: String): List<Pair<Char, Int>> {
        val fields = mutableListOf<Pair<Char, Int>>()
        var index = 0
        while (index < skeleton.length) {
            val field = skeleton[index]
            var width = 0
            while (index < skeleton.length && skeleton[index] == field) {
                width++
                index++
            }
            fields += field to width
        }
        return fields
    }

    private fun separatorBetween(
        previous: Char,
        next: Char,
    ): String =
        when {
            previous in "Hhms" && next in "Hhms" -> ":"
            previous == 'E' -> ", "
            previous == 'd' && next == 'y' -> ", "
            previous in "yMd" && next in "yMd" -> " "
            next == 'a' || next == 'z' -> " "
            else -> " "
        }

    /** Formats an epoch-millis instant in UTC for [languageTag]. */
    public fun format(
        epochMillis: Long,
        skeleton: String,
        languageTag: String,
    ): String {
        val formatter =
            java.time.format.DateTimeFormatter
                .ofPattern(toPattern(skeleton), java.util.Locale.forLanguageTag(languageTag))
                .withZone(java.time.ZoneOffset.UTC)
        return formatter.format(java.time.Instant.ofEpochMilli(epochMillis))
    }
}

/** Bidirectional character classes (subset of UAX #9 used by game HUDs). */
public enum class BidiClass {
    L,
    R,
    AL,
    EN,
    AN,
    ET,
    ES,
    CS,
    ON,
    WS,
    B,
}

/**
 * Core bidirectional algorithm: classify, resolve embedding levels for a
 * single paragraph, reorder to visual order and mirror bracket pairs in
 * RTL runs. Enough for names, chat and HUD strings mixing Latin with
 * Hebrew/Arabic; full UAX #9 isolates are handled by [BidiText.isolate].
 */
public object BidiAlgorithm {
    public fun classify(codePoint: Int): BidiClass =
        when {
            codePoint in 0x0590..0x05FF -> BidiClass.R
            codePoint in 0x0600..0x06FF ||
                codePoint in 0x0750..0x077F ||
                codePoint in 0x08A0..0x08FF -> {
                if (codePoint in 0x0660..0x0669 || codePoint in 0x06F0..0x06F9) {
                    BidiClass.AN
                } else {
                    BidiClass.AL
                }
            }
            codePoint in 0x30..0x39 -> BidiClass.EN
            codePoint == 0x20 || codePoint == 0x09 -> BidiClass.WS
            codePoint == 0x0A || codePoint == 0x0D -> BidiClass.B
            codePoint == 0x2B || codePoint == 0x2D -> BidiClass.ES
            codePoint == 0x2C ||
                codePoint == 0x2E ||
                codePoint == 0x2F ||
                codePoint == 0x3A -> BidiClass.CS
            codePoint == 0x25 || codePoint == 0x24 || codePoint == 0x20AC -> BidiClass.ET
            codePoint < 0x0590 && Character.isLetter(codePoint) -> BidiClass.L
            else -> BidiClass.ON
        }

    /** Base paragraph direction from the first strong character. */
    public fun baseLevel(text: String): Int {
        for (codePoint in text.codePoints().toArray()) {
            when (classify(codePoint)) {
                BidiClass.L -> return 0
                BidiClass.R, BidiClass.AL -> return 1
                else -> Unit
            }
        }
        return 0
    }

    /**
     * Embedding level per code point. Strong L sits at even levels, strong
     * R/AL at odd; numbers (EN/AN) sit one level above the surrounding
     * direction so "3" inside Hebrew reads left-to-right; neutrals take the
     * level of their neighbors, or the base level at boundaries.
     */
    public fun levels(text: String): IntArray {
        val codePoints = text.codePoints().toArray()
        val base = baseLevel(text)
        val resolved = IntArray(codePoints.size) { -1 }
        for (i in codePoints.indices) {
            resolved[i] =
                when (classify(codePoints[i])) {
                    BidiClass.L -> if (base == 0) 0 else 2
                    BidiClass.R, BidiClass.AL -> 1
                    BidiClass.EN, BidiClass.AN -> if (base == 0) 0 else 2
                    else -> -1
                }
        }
        // Neutrals: same level on both sides wins, otherwise base level.
        var i = 0
        while (i < resolved.size) {
            if (resolved[i] >= 0) {
                i++
                continue
            }
            var j = i
            while (j < resolved.size && resolved[j] < 0) j++
            val before = if (i > 0) resolved[i - 1] else base
            val after = if (j < resolved.size) resolved[j] else base
            val level = if (before == after) before else base
            for (k in i until j) resolved[k] = level
            i = j
        }
        return resolved
    }

    /** Visual (display) order of [text] after level reordering + mirroring. */
    public fun visualOrder(text: String): String {
        val codePoints = text.codePoints().toArray()
        if (codePoints.isEmpty()) return text
        val levels = levels(text)
        val order = codePoints.indices.toMutableList()
        val maxLevel = levels.max()
        // UAX #9 rule L2: reverse contiguous runs at each level, high to low.
        for (level in maxLevel downTo 1) {
            var i = 0
            while (i < order.size) {
                if (levels[order[i]] < level) {
                    i++
                    continue
                }
                var j = i
                while (j < order.size && levels[order[j]] >= level) j++
                order.subList(i, j).reverse()
                i = j
            }
        }
        val builder = StringBuilder()
        for (index in order) {
            val codePoint = codePoints[index]
            val displayed =
                if (levels[index] % 2 == 1) mirror(codePoint) else codePoint
            builder.appendCodePoint(displayed)
        }
        return builder.toString()
    }

    /** Mirrored glyph for brackets in RTL runs. */
    public fun mirror(codePoint: Int): Int =
        when (codePoint) {
            '('.code -> ')'.code
            ')'.code -> '('.code
            '['.code -> ']'.code
            ']'.code -> '['.code
            '{'.code -> '}'.code
            '}'.code -> '{'.code
            '<'.code -> '>'.code
            '>'.code -> '<'.code
            else -> codePoint
        }
}

/** One catalog validation finding. */
public data class CatalogIssue(
    public val key: String,
    public val language: String,
    public val problem: String,
)

/**
 * Validates a message catalog before it ships: every locale provides the
 * plural categories its language requires, placeholders match the source,
 * and translations are not suspiciously longer than the source (UI overflow
 * is the classic localization bug).
 */
public object MessageCatalogValidation {
    public fun validate(
        source: Map<String, String>,
        translations: Map<String, Map<String, String>>,
        maxExpansionRatio: Double = 2.2,
    ): List<CatalogIssue> {
        val issues = mutableListOf<CatalogIssue>()
        for ((language, catalog) in translations) {
            for ((key, sourceText) in source) {
                val translated = catalog[key]
                if (translated == null) {
                    issues += CatalogIssue(key, language, "missing translation")
                    continue
                }
                val sourcePlaceholders = placeholders(sourceText)
                val translatedPlaceholders = placeholders(translated)
                if (sourcePlaceholders != translatedPlaceholders) {
                    issues +=
                        CatalogIssue(
                            key,
                            language,
                            "placeholder mismatch: source $sourcePlaceholders vs $translatedPlaceholders",
                        )
                }
                if (sourceText.contains(", plural,") || sourceText.contains(", selectordinal,")) {
                    val required = CldrRuleTable.requiredCategories(language)
                    val present = pluralCategoriesIn(translated)
                    val missing = required - present
                    if (missing.isNotEmpty()) {
                        issues +=
                            CatalogIssue(
                                key,
                                language,
                                "missing plural categories $missing for '$language'",
                            )
                    }
                }
                if (sourceText.isNotEmpty() &&
                    translated.length > sourceText.length * maxExpansionRatio &&
                    sourceText.length >= 8
                ) {
                    issues +=
                        CatalogIssue(
                            key,
                            language,
                            "translation is ${translated.length} chars vs source ${sourceText.length} (overflow risk)",
                        )
                }
            }
            for (key in catalog.keys - source.keys) {
                issues += CatalogIssue(key, language, "key not in source catalog")
            }
        }
        return issues
    }

    /** `{name}` / `{name, plural, ...}` argument names in a pattern. */
    public fun placeholders(pattern: String): Set<String> {
        val names = LinkedHashSet<String>()
        val regex = Regex("\\{\\s*([A-Za-z_][A-Za-z0-9_]*)\\s*[,}]")
        for (match in regex.findAll(pattern)) {
            names += match.groupValues[1]
        }
        return names
    }

    /** Plural category keywords used in a pattern. */
    public fun pluralCategoriesIn(pattern: String): Set<PluralCategory> {
        val present = HashSet<PluralCategory>()
        for (category in PluralCategory.entries) {
            if (Regex("\\b${category.name.lowercase()}\\s*\\{").containsMatchIn(pattern)) {
                present += category
            }
        }
        return present
    }
}

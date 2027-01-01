package dev.ma3d.i18n

/*
 * CLDR/ICU expansion: more languages, numbering systems, week/currency/
 * measurement data, grapheme segmentation and collation tailorings.
 *
 * The shipped locales are en/es, but a11y/l10n are first-class, so the
 * data layer must already answer correctly for the languages a game may
 * add next — otherwise "add a locale" becomes "audit the engine".
 * Cardinal rules here extend [CldrRuleTable] as data (CLDR expressions
 * evaluated by the existing parser); the rest is the locale data games
 * actually need: which digits to render, when the week starts, how many
 * fraction digits a currency has, whether the region thinks in miles,
 * where a string may be truncated without splitting an emoji, and how
 * names sort in each language's alphabet.
 */

/**
 * Cardinal plural rules for languages beyond [CldrRuleTable], as CLDR
 * expressions. Languages whose rule is "always other" are listed with an
 * empty rule set so [requiredCategories] stays truthful.
 */
public object CldrCardinalExpansion {
    private val rules: Map<String, Map<PluralCategory, String>> =
        mapOf(
            // Slavic / Baltic relatives of shipped rules.
            "be" to
                mapOf(
                    PluralCategory.ONE to "n % 10 = 1 and n % 100 != 11",
                    PluralCategory.FEW to "n % 10 = 2..4 and n % 100 != 12..14",
                    PluralCategory.MANY to
                        "n % 10 = 0 or n % 10 = 5..9 or n % 100 = 11..14",
                ),
            "bs" to
                mapOf(
                    PluralCategory.ONE to "v = 0 and i % 10 = 1 and i % 100 != 11 or f % 10 = 1 and f % 100 != 11",
                    PluralCategory.FEW to
                        "v = 0 and i % 10 = 2..4 and i % 100 != 12..14 or f % 10 = 2..4 and f % 100 != 12..14",
                ),
            "dsb" to
                mapOf(
                    PluralCategory.ONE to "v = 0 and i % 100 = 1",
                    PluralCategory.TWO to "v = 0 and i % 100 = 2",
                    PluralCategory.FEW to "v = 0 and i % 100 = 3..4",
                ),
            "hsb" to
                mapOf(
                    PluralCategory.ONE to "v = 0 and i % 100 = 1",
                    PluralCategory.TWO to "v = 0 and i % 100 = 2",
                    PluralCategory.FEW to "v = 0 and i % 100 = 3..4",
                ),
            "gd" to
                mapOf(
                    PluralCategory.ONE to "n = 1,11",
                    PluralCategory.TWO to "n = 2,12",
                    PluralCategory.FEW to "n = 3..10,13..19",
                ),
            "br" to
                mapOf(
                    PluralCategory.ONE to
                        "n % 10 = 1 and n % 100 != 11,71,91",
                    PluralCategory.TWO to
                        "n % 10 = 2 and n % 100 != 12,72,92",
                    PluralCategory.FEW to
                        "n % 10 = 3..4,9 and n % 100 != 10..19,70..79,90..99",
                    PluralCategory.MANY to "n != 0 and n % 1000000 = 0",
                ),
            "gv" to
                mapOf(
                    PluralCategory.ONE to "v = 0 and i % 10 = 1",
                    PluralCategory.TWO to "v = 0 and i % 10 = 2",
                    PluralCategory.FEW to "v = 0 and i % 100 = 0,20,40,60,80",
                    PluralCategory.MANY to "v != 0",
                ),
            "kw" to
                mapOf(
                    PluralCategory.ZERO to "n = 0",
                    PluralCategory.ONE to "n = 1",
                    PluralCategory.TWO to "n = 2",
                    PluralCategory.FEW to "n = 3",
                    PluralCategory.MANY to "n = 4",
                ),
            // One/other languages.
            "eu" to mapOf(PluralCategory.ONE to "n = 1"),
            "gl" to mapOf(PluralCategory.ONE to "i = 1 and v = 0"),
            "ca" to mapOf(PluralCategory.ONE to "i = 1 and v = 0"),
            "az" to mapOf(PluralCategory.ONE to "n = 1"),
            "kk" to mapOf(PluralCategory.ONE to "n = 1"),
            "ky" to mapOf(PluralCategory.ONE to "n = 1"),
            "uz" to mapOf(PluralCategory.ONE to "n = 1"),
            "mn" to mapOf(PluralCategory.ONE to "n = 1"),
            "hy" to mapOf(PluralCategory.ONE to "i = 0,1"),
            "ka" to mapOf(PluralCategory.ONE to "n = 1"),
            "gu" to mapOf(PluralCategory.ONE to "i = 0 or n = 1"),
            "kn" to mapOf(PluralCategory.ONE to "i = 0 or n = 1"),
            "ml" to mapOf(PluralCategory.ONE to "n = 1"),
            "mr" to mapOf(PluralCategory.ONE to "n = 1"),
            "ne" to mapOf(PluralCategory.ONE to "n = 1"),
            "pa" to mapOf(PluralCategory.ONE to "n = 0..1"),
            "si" to mapOf(PluralCategory.ONE to "n = 0,1 or i = 0 and f = 1"),
            "te" to mapOf(PluralCategory.ONE to "n = 1"),
            "am" to mapOf(PluralCategory.ONE to "i = 0 or n = 1"),
            "as" to mapOf(PluralCategory.ONE to "i = 0 or n = 1"),
            "or" to mapOf(PluralCategory.ONE to "n = 1"),
            "ps" to mapOf(PluralCategory.ONE to "n = 1"),
            "zu" to mapOf(PluralCategory.ONE to "i = 0 or n = 1"),
            "ak" to mapOf(PluralCategory.ONE to "n = 0..1"),
            "dz" to emptyMap(),
            "lo" to emptyMap(),
            "km" to emptyMap(),
            "my" to emptyMap(),
            "bo" to emptyMap(),
        )

    public fun languages(): Set<String> = rules.keys

    public fun supports(languageTag: String): Boolean = LocaleTag.parse(languageTag).language in rules

    /** Categories a complete translation must provide for [languageTag]. */
    public fun requiredCategories(languageTag: String): Set<PluralCategory> {
        val language = LocaleTag.parse(languageTag).language
        val languageRules = rules[language] ?: return CldrRuleTable.requiredCategories(language)
        return languageRules.keys + PluralCategory.OTHER
    }

    /**
     * Cardinal category consulting this expansion first, then
     * [CldrRuleTable], then the older [CldrPlurals] implementation, so
     * every language any layer knows keeps working.
     */
    public fun cardinalCategory(
        languageTag: String,
        value: Double,
    ): PluralCategory {
        val language = LocaleTag.parse(languageTag).language
        val languageRules = rules[language]
        if (languageRules != null) {
            val operands = PluralOperands.of(value)
            for ((category, expression) in languageRules) {
                if (CldrRuleExpression.evaluate(expression, operands)) return category
            }
            return PluralCategory.OTHER
        }
        if (language in CldrRuleTable.languages()) {
            return CldrRuleTable.cardinalCategory(language, value)
        }
        return CldrPlurals.cardinalCategory(languageTag, value)
    }

    /** Sample values exercising every category (translation QA). */
    public fun samplesFor(languageTag: String): Map<PluralCategory, Double> {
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
                9.0,
                10.0,
                11.0,
                12.0,
                13.0,
                19.0,
                20.0,
                21.0,
                22.0,
                25.0,
                71.0,
                91.0,
                99.0,
                100.0,
                101.0,
                102.0,
                111.0,
                0.5,
                1.5,
                2.5,
                1_000_000.0,
            )
        for (candidate in candidates) {
            val category = cardinalCategory(languageTag, candidate)
            if (category !in found) found[category] = candidate
        }
        return found
    }
}

/** A decimal numbering system: the ten digit glyphs, in order. */
public data class NumberingSystem(
    public val id: String,
    public val digits: String,
) {
    init {
        require(digits.length == 10) { "numbering system $id must have ten digits" }
    }

    /** Renders ASCII digits in this system; other characters pass through. */
    public fun transliterate(text: String): String =
        buildString(text.length) {
            for (char in text) {
                append(if (char in '0'..'9') digits[char - '0'] else char)
            }
        }

    /** Parses digits of this system (and ASCII) back to ASCII. */
    public fun parseToAscii(text: String): String =
        buildString(text.length) {
            for (char in text) {
                val index = digits.indexOf(char)
                append(if (index >= 0) '0' + index else char)
            }
        }
}

public object NumberingSystems {
    private val systems: Map<String, NumberingSystem> =
        listOf(
            NumberingSystem("latn", "0123456789"),
            NumberingSystem("arab", "٠١٢٣٤٥٦٧٨٩"),
            NumberingSystem("arabext", "۰۱۲۳۴۵۶۷۸۹"),
            NumberingSystem("deva", "०१२३४५६७८९"),
            NumberingSystem("beng", "০১২৩৪৫৬৭৮৯"),
            NumberingSystem("tamldec", "௦௧௨௩௪௫௬௭௮௯"),
            NumberingSystem("thai", "๐๑๒๓๔๕๖๗๘๙"),
            NumberingSystem("hanidec", "〇一二三四五六七八九"),
            NumberingSystem("fullwide", "０１２３４５６７８９"),
            NumberingSystem("mymr", "၀၁၂၃၄၅၆၇၈၉"),
            NumberingSystem("khmr", "០១២៣៤៥៦៧៨៩"),
            NumberingSystem("laoo", "໐໑໒໓໔໕໖໗໘໙"),
        ).associateBy { it.id }

    /** Default numbering system per language (CLDR defaults). */
    private val defaultsByLanguage: Map<String, String> =
        mapOf(
            "ar" to "arab",
            "fa" to "arabext",
            "ur" to "arabext",
            "hi" to "deva",
            "mr" to "deva",
            "bn" to "beng",
            "ta" to "tamldec",
            "th" to "thai",
            "my" to "mymr",
            "km" to "khmr",
            "lo" to "laoo",
        )

    public fun byId(id: String): NumberingSystem? = systems[id.lowercase()]

    public fun ids(): Set<String> = systems.keys

    /**
     * System for a BCP-47 tag, honouring the `nu` extension
     * (`ar-EG-u-nu-latn` forces Latin digits, common in games).
     */
    public fun forLocale(languageTag: String): NumberingSystem {
        val parts = languageTag.lowercase().split('-')
        val nuIndex = parts.indexOf("nu")
        if (nuIndex >= 0 && nuIndex + 1 < parts.size) {
            systems[parts[nuIndex + 1]]?.let { return it }
        }
        val language = LocaleTag.parse(languageTag).language
        return systems[defaultsByLanguage[language] ?: "latn"] ?: systems.getValue("latn")
    }
}

/** Week conventions for a region (CLDR week data). */
public data class WeekData(
    public val firstDayOfWeek: Int,
    public val weekendDays: Set<Int>,
    public val minimalDaysInFirstWeek: Int,
) {
    init {
        require(firstDayOfWeek in 1..7) { "firstDayOfWeek is ISO 1=Mon..7=Sun" }
        require(weekendDays.all { it in 1..7 }) { "weekend days are ISO 1..7" }
    }

    public fun isWeekend(isoDayOfWeek: Int): Boolean = isoDayOfWeek in weekendDays

    /** Day order for a calendar header starting at [firstDayOfWeek]. */
    public fun dayOrder(): List<Int> = (0 until 7).map { (firstDayOfWeek - 1 + it) % 7 + 1 }
}

public object LocaleRegionData {
    private val saturdaySunday: Set<Int> = setOf(6, 7)
    private val fridaySaturday: Set<Int> = setOf(5, 6)

    /** Week data by ISO region; default is the CLDR world default (Mon). */
    public fun weekData(region: String?): WeekData =
        when (region?.uppercase()) {
            "US", "CA", "MX", "BR", "JP", "KR", "IL" ->
                WeekData(firstDayOfWeek = 7, weekendDays = saturdaySunday, minimalDaysInFirstWeek = 1)
            "SA", "EG", "IQ", "JO", "KW", "LY", "OM", "QA", "SD", "SY", "YE" ->
                WeekData(firstDayOfWeek = 6, weekendDays = fridaySaturday, minimalDaysInFirstWeek = 1)
            "AE" ->
                // UAE moved its weekend to Sat/Sun in 2022.
                WeekData(firstDayOfWeek = 1, weekendDays = saturdaySunday, minimalDaysInFirstWeek = 1)
            "IR", "AF" ->
                WeekData(firstDayOfWeek = 6, weekendDays = setOf(5), minimalDaysInFirstWeek = 1)
            "MV" ->
                WeekData(firstDayOfWeek = 5, weekendDays = fridaySaturday, minimalDaysInFirstWeek = 1)
            else ->
                WeekData(firstDayOfWeek = 1, weekendDays = saturdaySunday, minimalDaysInFirstWeek = 4)
        }

    /** Fraction digits a currency is normally displayed with (ISO 4217). */
    public fun currencyFractionDigits(currencyCode: String): Int =
        when (currencyCode.uppercase()) {
            "JPY", "KRW", "VND", "CLP", "ISK", "HUF", "TWD", "UGX" -> 0
            "BHD", "IQD", "JOD", "KWD", "LYD", "OMR", "TND" -> 3
            else -> 2
        }

    /** Cash rounding increment where small coins are withdrawn. */
    public fun cashRoundingIncrement(currencyCode: String): Double =
        when (currencyCode.uppercase()) {
            "CHF" -> 0.05
            "SEK", "NOK", "DKK", "CAD", "AUD", "NZD" -> 0.05
            "JPY", "KRW" -> 1.0
            else -> 0.01
        }

    public fun roundCash(
        amount: Double,
        currencyCode: String,
    ): Double {
        val increment = cashRoundingIncrement(currencyCode)
        return kotlin.math.round(amount / increment) * increment
    }

    /** Regions that measure in imperial units for everyday display. */
    public fun usesImperialUnits(region: String?): Boolean = region?.uppercase() in setOf("US", "LR", "MM")

    /** Regions that display temperature in Fahrenheit. */
    public fun usesFahrenheit(region: String?): Boolean = region?.uppercase() in setOf("US", "BS", "KY", "PW", "MH", "FM", "LR")

    /** Paper size family for printing/export defaults. */
    public fun paperSize(region: String?): String =
        when (region?.uppercase()) {
            "US", "CA", "MX", "CL", "CO", "CR", "GT", "NI", "PA", "PH", "PR", "SV", "VE" -> "Letter"
            else -> "A4"
        }
}

/**
 * Grapheme-cluster segmentation (the UAX #29 subset games hit):
 * combining marks, variation selectors, emoji modifiers, ZWJ sequences,
 * regional-indicator flags and CRLF stay glued. Truncating or reversing
 * by UTF-16 code units splits flags and family emoji; this does not.
 */
public object Graphemes {
    private fun isExtend(codePoint: Int): Boolean =
        codePoint in 0x0300..0x036F ||
            // combining diacriticals
            codePoint in 0x1AB0..0x1AFF ||
            codePoint in 0x1DC0..0x1DFF ||
            codePoint in 0x20D0..0x20FF ||
            // combining marks for symbols (keycap)
            codePoint in 0xFE00..0xFE0F ||
            // variation selectors
            codePoint in 0xFE20..0xFE2F ||
            codePoint in 0x1F3FB..0x1F3FF ||
            // emoji skin-tone modifiers
            codePoint in 0xE0100..0xE01EF // variation selectors supplement

    private fun isRegionalIndicator(codePoint: Int): Boolean = codePoint in 0x1F1E6..0x1F1FF

    private const val ZWJ: Int = 0x200D

    /** Splits [text] into grapheme clusters. */
    public fun clusters(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val codePoints = text.codePoints().toArray()
        val result = mutableListOf<String>()
        var clusterStart = 0
        var regionalRun = 0
        var index = 0
        while (index < codePoints.size) {
            val codePoint = codePoints[index]
            val next = codePoints.getOrNull(index + 1)
            val breakAfter =
                when {
                    next == null -> true
                    codePoint == '\r'.code && next == '\n'.code -> false
                    isExtend(next) -> false
                    next == ZWJ || codePoint == ZWJ -> false
                    isRegionalIndicator(codePoint) && isRegionalIndicator(next) -> {
                        regionalRun++
                        regionalRun % 2 == 0
                    }
                    else -> true
                }
            if (!isRegionalIndicator(codePoint)) regionalRun = 0
            if (breakAfter) {
                result += String(codePoints, clusterStart, index + 1 - clusterStart)
                clusterStart = index + 1
                regionalRun = 0
            }
            index++
        }
        return result
    }

    public fun count(text: String): Int = clusters(text).size

    /** Truncates to at most [maxClusters] clusters, adding [ellipsis]. */
    public fun truncate(
        text: String,
        maxClusters: Int,
        ellipsis: String = "…",
    ): String {
        require(maxClusters >= 0) { "maxClusters must not be negative" }
        val parts = clusters(text)
        if (parts.size <= maxClusters) return text
        if (maxClusters == 0) return ellipsis
        return parts.take(maxClusters).joinToString("") + ellipsis
    }

    /** Reverses by cluster, keeping flags/emoji intact. */
    public fun reversed(text: String): String = clusters(text).reversed().joinToString("")

    /**
     * Line-break opportunities (simplified UAX #14): after spaces and
     * hyphens, between CJK ideographs/kana/hangul, never before closing
     * punctuation. Returns cluster indices where a break may occur.
     */
    public fun breakOpportunities(text: String): List<Int> {
        val parts = clusters(text)
        val breaks = mutableListOf<Int>()
        for (index in 1 until parts.size) {
            val previous = parts[index - 1]
            val current = parts[index]
            val canBreak =
                when {
                    current.first() in ".,;:!?%)]}" -> false
                    previous.last() == ' ' || previous.last() == '-' -> true
                    isCjk(previous.codePointAt(0)) && isCjk(current.codePointAt(0)) -> true
                    else -> false
                }
            if (canBreak) breaks += index
        }
        return breaks
    }

    private fun isCjk(codePoint: Int): Boolean =
        codePoint in 0x4E00..0x9FFF ||
            codePoint in 0x3040..0x30FF ||
            codePoint in 0xAC00..0xD7AF
}

/**
 * Collation sort keys with language tailorings: German phonebook
 * (ä = ae), Swedish/Danish alphabets where å/ä/ö (æ/ø/å) sort after z,
 * Spanish ñ as its own letter after n. Accent-insensitive primary level
 * with the original text as tie-break keeps ordering deterministic.
 */
public object CollationTailoring {
    private val expansions: Map<String, Map<Char, String>> =
        mapOf(
            "de" to mapOf('ä' to "ae", 'ö' to "oe", 'ü' to "ue", 'ß' to "ss"),
            "sv" to mapOf('å' to "{a", 'ä' to "{b", 'ö' to "{c"),
            "da" to mapOf('æ' to "{a", 'ø' to "{b", 'å' to "{c"),
            "nb" to mapOf('æ' to "{a", 'ø' to "{b", 'å' to "{c"),
            "es" to mapOf('ñ' to "n~"),
            "tr" to mapOf('ı' to "i~", 'ş' to "s~", 'ğ' to "g~"),
        )

    private val accentFold: Map<Char, Char> =
        mapOf(
            'á' to 'a',
            'à' to 'a',
            'â' to 'a',
            'ã' to 'a',
            'ä' to 'a',
            'å' to 'a',
            'é' to 'e',
            'è' to 'e',
            'ê' to 'e',
            'ë' to 'e',
            'í' to 'i',
            'ì' to 'i',
            'î' to 'i',
            'ï' to 'i',
            'ó' to 'o',
            'ò' to 'o',
            'ô' to 'o',
            'õ' to 'o',
            'ö' to 'o',
            'ø' to 'o',
            'ú' to 'u',
            'ù' to 'u',
            'û' to 'u',
            'ü' to 'u',
            'ý' to 'y',
            'ÿ' to 'y',
            'ç' to 'c',
            'ñ' to 'n',
            'ß' to 's',
            'æ' to 'a',
            'œ' to 'o',
            'š' to 's',
            'ž' to 'z',
            'č' to 'c',
        )

    /** Sort key for [text] in [languageTag]; compare keys lexicographically. */
    public fun sortKey(
        text: String,
        languageTag: String,
    ): String {
        val language = LocaleTag.parse(languageTag).language
        val tailoring = expansions[language] ?: emptyMap()
        val out = StringBuilder()
        for (char in text.lowercase()) {
            val expanded = tailoring[char]
            when {
                expanded != null -> out.append(expanded)
                char in accentFold -> out.append(accentFold.getValue(char))
                char.isLetterOrDigit() || char == ' ' -> out.append(char)
                else -> Unit // punctuation ignored at primary level
            }
        }
        return out.toString()
    }

    /** Sorts [items] by the language's alphabet, stable and deterministic. */
    public fun sorted(
        items: List<String>,
        languageTag: String,
    ): List<String> =
        items.sortedWith(
            compareBy<String> { sortKey(it, languageTag) }.thenBy { it },
        )

    /** Accent/case-insensitive search match (player name search). */
    public fun matchesSearch(
        candidate: String,
        query: String,
        languageTag: String,
    ): Boolean {
        if (query.isBlank()) return true
        return sortKey(candidate, languageTag).contains(sortKey(query.trim(), languageTag))
    }
}

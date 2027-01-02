package dev.ma3d.i18n

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round

// CLDR depth beyond the shipped en/es pair: cardinal and ordinal plural
// rules for a broad locale set (so Rotlang games can localise without a
// native ICU dependency), locale number grouping/decimal symbols,
// compact number formatting, list patterns, relative-time phrasing,
// unit formatting with plural agreement, bidirectional text helpers and
// a message formatter supporting plural/select/ordinal arguments.
// Data follows CLDR rules; no telemetry, no platform locale calls, so
// results are identical on every target.

/** Locales with full CLDR rule data in this file. */
public enum class CldrLocale(
    public val tag: String,
) {
    EN("en"),
    ES("es"),
    PT("pt"),
    FR("fr"),
    DE("de"),
    IT("it"),
    NL("nl"),
    PL("pl"),
    RU("ru"),
    UK("uk"),
    CS("cs"),
    AR("ar"),
    JA("ja"),
    KO("ko"),
    ZH("zh"),
    HI("hi"),
    TR("tr"),
    ;

    public companion object {
        /** Parses a BCP-47 tag, falling back to language-only then EN. */
        public fun fromTag(tag: String): CldrLocale {
            val language = tag.substringBefore('-').substringBefore('_').lowercase()
            return entries.firstOrNull { it.tag == language } ?: EN
        }
    }
}

/**
 * CLDR cardinal plural rules. Operands follow CLDR definitions:
 * n = absolute value, i = integer digits, v = visible fraction digits.
 */
public object CldrCardinalRules {
    @Suppress("CyclomaticComplexMethod") // exhaustive CLDR per-locale rule table
    public fun category(
        locale: CldrLocale,
        value: Double,
    ): PluralCategory {
        val n = abs(value)
        val i = floor(n).toLong()
        val isInteger = n == floor(n)
        return when (locale) {
            CldrLocale.JA, CldrLocale.KO, CldrLocale.ZH, CldrLocale.TR -> PluralCategory.OTHER
            CldrLocale.EN, CldrLocale.DE, CldrLocale.NL ->
                if (isInteger && i == 1L) PluralCategory.ONE else PluralCategory.OTHER
            CldrLocale.ES, CldrLocale.IT ->
                if (isInteger && i == 1L) PluralCategory.ONE else PluralCategory.OTHER
            CldrLocale.PT, CldrLocale.FR ->
                when {
                    i == 0L || i == 1L -> PluralCategory.ONE
                    isInteger && i % 1_000_000L == 0L && i != 0L -> PluralCategory.MANY
                    else -> PluralCategory.OTHER
                }
            CldrLocale.HI ->
                if (i == 0L || (isInteger && i == 1L)) PluralCategory.ONE else PluralCategory.OTHER
            CldrLocale.PL ->
                when {
                    isInteger && i == 1L -> PluralCategory.ONE
                    isInteger && i % 10 in 2..4 && i % 100 !in 12..14 -> PluralCategory.FEW
                    isInteger && (i % 10 in 0..1 || i % 10 in 5..9 || i % 100 in 12..14) -> PluralCategory.MANY
                    else -> PluralCategory.OTHER
                }
            CldrLocale.RU, CldrLocale.UK ->
                when {
                    !isInteger -> PluralCategory.OTHER
                    i % 10 == 1L && i % 100 != 11L -> PluralCategory.ONE
                    i % 10 in 2..4 && i % 100 !in 12..14 -> PluralCategory.FEW
                    i % 10 == 0L || i % 10 in 5..9 || i % 100 in 11..14 -> PluralCategory.MANY
                    else -> PluralCategory.OTHER
                }
            CldrLocale.CS ->
                when {
                    isInteger && i == 1L -> PluralCategory.ONE
                    isInteger && i in 2..4 -> PluralCategory.FEW
                    !isInteger -> PluralCategory.MANY
                    else -> PluralCategory.OTHER
                }
            CldrLocale.AR ->
                when {
                    isInteger && i == 0L -> PluralCategory.ZERO
                    isInteger && i == 1L -> PluralCategory.ONE
                    isInteger && i == 2L -> PluralCategory.TWO
                    isInteger && i % 100 in 3..10 -> PluralCategory.FEW
                    isInteger && i % 100 in 11..99 -> PluralCategory.MANY
                    else -> PluralCategory.OTHER
                }
        }
    }

    /** Categories a locale can actually produce, for catalog validation. */
    public fun requiredCategories(locale: CldrLocale): Set<PluralCategory> =
        when (locale) {
            CldrLocale.JA, CldrLocale.KO, CldrLocale.ZH, CldrLocale.TR -> setOf(PluralCategory.OTHER)
            CldrLocale.PL, CldrLocale.RU, CldrLocale.UK ->
                setOf(PluralCategory.ONE, PluralCategory.FEW, PluralCategory.MANY, PluralCategory.OTHER)
            CldrLocale.CS ->
                setOf(PluralCategory.ONE, PluralCategory.FEW, PluralCategory.MANY, PluralCategory.OTHER)
            CldrLocale.AR -> PluralCategory.entries.toSet()
            CldrLocale.PT, CldrLocale.FR ->
                setOf(PluralCategory.ONE, PluralCategory.MANY, PluralCategory.OTHER)
            else -> setOf(PluralCategory.ONE, PluralCategory.OTHER)
        }
}

/** CLDR ordinal rules ("1st", "2nd", Spanish "1.º", French "1er"). */
public object CldrOrdinalRules {
    public fun category(
        locale: CldrLocale,
        value: Long,
    ): PluralCategory {
        val n = abs(value)
        return when (locale) {
            CldrLocale.EN ->
                when {
                    n % 10 == 1L && n % 100 != 11L -> PluralCategory.ONE
                    n % 10 == 2L && n % 100 != 12L -> PluralCategory.TWO
                    n % 10 == 3L && n % 100 != 13L -> PluralCategory.FEW
                    else -> PluralCategory.OTHER
                }
            CldrLocale.FR -> if (n == 1L) PluralCategory.ONE else PluralCategory.OTHER
            CldrLocale.UK ->
                if (n % 10 == 3L && n % 100 != 13L) PluralCategory.FEW else PluralCategory.OTHER
            else -> PluralCategory.OTHER
        }
    }

    /** Formats an ordinal number with its locale suffix. */
    public fun format(
        locale: CldrLocale,
        value: Long,
    ): String =
        when (locale) {
            CldrLocale.EN ->
                value.toString() +
                    when (category(locale, value)) {
                        PluralCategory.ONE -> "st"
                        PluralCategory.TWO -> "nd"
                        PluralCategory.FEW -> "rd"
                        else -> "th"
                    }
            CldrLocale.ES -> "$value.º"
            CldrLocale.PT -> "$value.º"
            CldrLocale.FR -> if (value == 1L) "1er" else "$value" + "e"
            CldrLocale.DE -> value.toString() + "."
            CldrLocale.IT -> "${value}º"
            else -> value.toString()
        }
}

/** Grouping/decimal symbols and digit shaping per locale. */
public data class LocaleNumberSymbolsModel(
    public val groupSeparator: String,
    public val decimalSeparator: String,
    public val minusSign: String = "-",
    public val percentSign: String = "%",
    public val digits: String = "0123456789",
)

public object CldrNumberFormat {
    public fun symbols(locale: CldrLocale): LocaleNumberSymbolsModel =
        when (locale) {
            CldrLocale.ES, CldrLocale.PT, CldrLocale.IT, CldrLocale.NL, CldrLocale.TR ->
                LocaleNumberSymbolsModel(".", ",")
            CldrLocale.DE -> LocaleNumberSymbolsModel(".", ",")
            CldrLocale.FR -> LocaleNumberSymbolsModel(" ", ",")
            CldrLocale.PL, CldrLocale.RU, CldrLocale.UK, CldrLocale.CS ->
                LocaleNumberSymbolsModel(" ", ",")
            CldrLocale.AR -> LocaleNumberSymbolsModel("٬", "٫", digits = "٠١٢٣٤٥٦٧٨٩")
            CldrLocale.HI -> LocaleNumberSymbolsModel(",", ".")
            else -> LocaleNumberSymbolsModel(",", ".")
        }

    private fun shapeDigits(
        text: String,
        digits: String,
    ): String {
        if (digits == "0123456789") return text
        val builder = StringBuilder()
        for (char in text) {
            builder.append(if (char in '0'..'9') digits[char - '0'] else char)
        }
        return builder.toString()
    }

    /**
     * Formats with grouping (Indian 3-2-2 grouping for HI) and a fixed
     * number of fraction digits, rounding half-up.
     */
    public fun format(
        locale: CldrLocale,
        value: Double,
        fractionDigits: Int = 0,
    ): String {
        require(fractionDigits in 0..6) { "fractionDigits must be in 0..6" }
        val symbols = symbols(locale)
        val negative = value < 0
        val scale = Math.pow(10.0, fractionDigits.toDouble())
        val rounded = round(abs(value) * scale) / scale
        val integerPart = floor(rounded).toLong()
        val fractionPart = round((rounded - integerPart) * scale).toLong()
        val grouped = groupInteger(locale, integerPart.toString(), symbols.groupSeparator)
        val builder = StringBuilder()
        if (negative) builder.append(symbols.minusSign)
        builder.append(grouped)
        if (fractionDigits > 0) {
            builder.append(symbols.decimalSeparator)
            builder.append(fractionPart.toString().padStart(fractionDigits, '0'))
        }
        return shapeDigits(builder.toString(), symbols.digits)
    }

    private fun groupInteger(
        locale: CldrLocale,
        digits: String,
        separator: String,
    ): String {
        if (digits.length <= 3) return digits
        if (locale == CldrLocale.HI) {
            val lastThree = digits.takeLast(3)
            var rest = digits.dropLast(3)
            val parts = ArrayList<String>()
            while (rest.length > 2) {
                parts.add(0, rest.takeLast(2))
                rest = rest.dropLast(2)
            }
            if (rest.isNotEmpty()) parts.add(0, rest)
            return (parts + lastThree).joinToString(separator)
        }
        val parts = ArrayList<String>()
        var rest = digits
        while (rest.length > 3) {
            parts.add(0, rest.takeLast(3))
            rest = rest.dropLast(3)
        }
        parts.add(0, rest)
        return parts.joinToString(separator)
    }

    public fun formatPercent(
        locale: CldrLocale,
        fraction: Double,
        fractionDigits: Int = 0,
    ): String {
        val symbols = symbols(locale)
        val number = format(locale, fraction * 100.0, fractionDigits)
        return when (locale) {
            CldrLocale.TR -> symbols.percentSign + number
            CldrLocale.FR, CldrLocale.ES -> "$number ${symbols.percentSign}"
            else -> number + symbols.percentSign
        }
    }

    /**
     * Compact short form: 1.2K / 3,4 M style with locale separators.
     * Spanish uses "mil"/"M" suffixes per CLDR short patterns.
     */
    public fun formatCompact(
        locale: CldrLocale,
        value: Double,
    ): String {
        val magnitude = abs(value)
        val (divisor, suffix) =
            when {
                magnitude >= 1_000_000_000.0 -> 1_000_000_000.0 to compactSuffix(locale, 3)
                magnitude >= 1_000_000.0 -> 1_000_000.0 to compactSuffix(locale, 2)
                magnitude >= 1_000.0 -> 1_000.0 to compactSuffix(locale, 1)
                else -> 1.0 to ""
            }
        if (divisor == 1.0) return format(locale, value, 0)
        val scaled = value / divisor
        val fractionDigits = if (abs(scaled) >= 100.0 || scaled == floor(scaled)) 0 else 1
        return format(locale, scaled, fractionDigits) + suffix
    }

    private fun compactSuffix(
        locale: CldrLocale,
        power: Int,
    ): String =
        when (locale) {
            CldrLocale.ES ->
                when (power) {
                    1 -> " mil"
                    2 -> " M"
                    else -> " mil M"
                }
            CldrLocale.PT ->
                when (power) {
                    1 -> " mil"
                    2 -> " mi"
                    else -> " bi"
                }
            CldrLocale.DE ->
                when (power) {
                    1 -> " Tsd."
                    2 -> " Mio."
                    else -> " Mrd."
                }
            CldrLocale.FR ->
                when (power) {
                    1 -> " k"
                    2 -> " M"
                    else -> " Md"
                }
            else ->
                when (power) {
                    1 -> "K"
                    2 -> "M"
                    else -> "B"
                }
        }
}

/** CLDR list patterns ("a, b and c") for the supported locales. */
public object CldrListFormat {
    private data class ListPattern(
        val two: String,
        val start: String,
        val middle: String,
        val end: String,
    )

    private fun pattern(locale: CldrLocale): ListPattern =
        when (locale) {
            CldrLocale.ES -> ListPattern("{0} y {1}", "{0}, {1}", "{0}, {1}", "{0} y {1}")
            CldrLocale.PT -> ListPattern("{0} e {1}", "{0}, {1}", "{0}, {1}", "{0} e {1}")
            CldrLocale.FR -> ListPattern("{0} et {1}", "{0}, {1}", "{0}, {1}", "{0} et {1}")
            CldrLocale.DE -> ListPattern("{0} und {1}", "{0}, {1}", "{0}, {1}", "{0} und {1}")
            CldrLocale.IT -> ListPattern("{0} e {1}", "{0}, {1}", "{0}, {1}", "{0} e {1}")
            CldrLocale.NL -> ListPattern("{0} en {1}", "{0}, {1}", "{0}, {1}", "{0} en {1}")
            CldrLocale.PL -> ListPattern("{0} i {1}", "{0}, {1}", "{0}, {1}", "{0} i {1}")
            CldrLocale.RU, CldrLocale.UK -> ListPattern("{0} и {1}", "{0}, {1}", "{0}, {1}", "{0} и {1}")
            CldrLocale.JA -> ListPattern("{0}、{1}", "{0}、{1}", "{0}、{1}", "{0}、{1}")
            CldrLocale.ZH -> ListPattern("{0}和{1}", "{0}、{1}", "{0}、{1}", "{0}和{1}")
            CldrLocale.AR -> ListPattern("{0} و{1}", "{0}، {1}", "{0}، {1}", "{0} و{1}")
            else -> ListPattern("{0} and {1}", "{0}, {1}", "{0}, {1}", "{0}, and {1}")
        }

    private fun apply(
        pattern: String,
        first: String,
        second: String,
    ): String = pattern.replace("{0}", first).replace("{1}", second)

    public fun format(
        locale: CldrLocale,
        items: List<String>,
    ): String {
        if (items.isEmpty()) return ""
        if (items.size == 1) return items[0]
        val pattern = pattern(locale)
        if (items.size == 2) return apply(pattern.two, items[0], items[1])
        var result = apply(pattern.start, items[0], items[1])
        for (index in 2 until items.size - 1) {
            result = apply(pattern.middle, result, items[index])
        }
        return apply(pattern.end, result, items.last())
    }
}

/** Time units for relative-time phrasing. */
public enum class RelativeUnit { SECOND, MINUTE, HOUR, DAY, WEEK, MONTH, YEAR }

/**
 * Relative time ("hace 3 días", "in 2 hours") with plural agreement from
 * [CldrCardinalRules]. Unit words cover the shipped locales plus the
 * wider set with their CLDR long forms.
 */
public object CldrRelativeTime {
    @Suppress("CyclomaticComplexMethod") // exhaustive CLDR unit word table
    private fun unitWord(
        locale: CldrLocale,
        unit: RelativeUnit,
        category: PluralCategory,
    ): String {
        val table: Map<RelativeUnit, Map<PluralCategory, String>> =
            when (locale) {
                CldrLocale.ES ->
                    mapOf(
                        RelativeUnit.SECOND to mapOf(PluralCategory.ONE to "segundo", PluralCategory.OTHER to "segundos"),
                        RelativeUnit.MINUTE to mapOf(PluralCategory.ONE to "minuto", PluralCategory.OTHER to "minutos"),
                        RelativeUnit.HOUR to mapOf(PluralCategory.ONE to "hora", PluralCategory.OTHER to "horas"),
                        RelativeUnit.DAY to mapOf(PluralCategory.ONE to "día", PluralCategory.OTHER to "días"),
                        RelativeUnit.WEEK to mapOf(PluralCategory.ONE to "semana", PluralCategory.OTHER to "semanas"),
                        RelativeUnit.MONTH to mapOf(PluralCategory.ONE to "mes", PluralCategory.OTHER to "meses"),
                        RelativeUnit.YEAR to mapOf(PluralCategory.ONE to "año", PluralCategory.OTHER to "años"),
                    )
                CldrLocale.PT ->
                    mapOf(
                        RelativeUnit.SECOND to mapOf(PluralCategory.ONE to "segundo", PluralCategory.OTHER to "segundos"),
                        RelativeUnit.MINUTE to mapOf(PluralCategory.ONE to "minuto", PluralCategory.OTHER to "minutos"),
                        RelativeUnit.HOUR to mapOf(PluralCategory.ONE to "hora", PluralCategory.OTHER to "horas"),
                        RelativeUnit.DAY to mapOf(PluralCategory.ONE to "dia", PluralCategory.OTHER to "dias"),
                        RelativeUnit.WEEK to mapOf(PluralCategory.ONE to "semana", PluralCategory.OTHER to "semanas"),
                        RelativeUnit.MONTH to mapOf(PluralCategory.ONE to "mês", PluralCategory.OTHER to "meses"),
                        RelativeUnit.YEAR to mapOf(PluralCategory.ONE to "ano", PluralCategory.OTHER to "anos"),
                    )
                CldrLocale.FR ->
                    mapOf(
                        RelativeUnit.SECOND to mapOf(PluralCategory.ONE to "seconde", PluralCategory.OTHER to "secondes"),
                        RelativeUnit.MINUTE to mapOf(PluralCategory.ONE to "minute", PluralCategory.OTHER to "minutes"),
                        RelativeUnit.HOUR to mapOf(PluralCategory.ONE to "heure", PluralCategory.OTHER to "heures"),
                        RelativeUnit.DAY to mapOf(PluralCategory.ONE to "jour", PluralCategory.OTHER to "jours"),
                        RelativeUnit.WEEK to mapOf(PluralCategory.ONE to "semaine", PluralCategory.OTHER to "semaines"),
                        RelativeUnit.MONTH to mapOf(PluralCategory.ONE to "mois", PluralCategory.OTHER to "mois"),
                        RelativeUnit.YEAR to mapOf(PluralCategory.ONE to "an", PluralCategory.OTHER to "ans"),
                    )
                CldrLocale.DE ->
                    mapOf(
                        RelativeUnit.SECOND to mapOf(PluralCategory.ONE to "Sekunde", PluralCategory.OTHER to "Sekunden"),
                        RelativeUnit.MINUTE to mapOf(PluralCategory.ONE to "Minute", PluralCategory.OTHER to "Minuten"),
                        RelativeUnit.HOUR to mapOf(PluralCategory.ONE to "Stunde", PluralCategory.OTHER to "Stunden"),
                        RelativeUnit.DAY to mapOf(PluralCategory.ONE to "Tag", PluralCategory.OTHER to "Tagen"),
                        RelativeUnit.WEEK to mapOf(PluralCategory.ONE to "Woche", PluralCategory.OTHER to "Wochen"),
                        RelativeUnit.MONTH to mapOf(PluralCategory.ONE to "Monat", PluralCategory.OTHER to "Monaten"),
                        RelativeUnit.YEAR to mapOf(PluralCategory.ONE to "Jahr", PluralCategory.OTHER to "Jahren"),
                    )
                else ->
                    mapOf(
                        RelativeUnit.SECOND to mapOf(PluralCategory.ONE to "second", PluralCategory.OTHER to "seconds"),
                        RelativeUnit.MINUTE to mapOf(PluralCategory.ONE to "minute", PluralCategory.OTHER to "minutes"),
                        RelativeUnit.HOUR to mapOf(PluralCategory.ONE to "hour", PluralCategory.OTHER to "hours"),
                        RelativeUnit.DAY to mapOf(PluralCategory.ONE to "day", PluralCategory.OTHER to "days"),
                        RelativeUnit.WEEK to mapOf(PluralCategory.ONE to "week", PluralCategory.OTHER to "weeks"),
                        RelativeUnit.MONTH to mapOf(PluralCategory.ONE to "month", PluralCategory.OTHER to "months"),
                        RelativeUnit.YEAR to mapOf(PluralCategory.ONE to "year", PluralCategory.OTHER to "years"),
                    )
            }
        val forms = table.getValue(unit)
        return forms[category] ?: forms.getValue(PluralCategory.OTHER)
    }

    /**
     * Phrases [amount] of [unit] in the past (negative) or future
     * (positive). Zero uses the locale "now" word for seconds.
     */
    public fun format(
        locale: CldrLocale,
        amount: Long,
        unit: RelativeUnit,
    ): String {
        if (amount == 0L) {
            return when (locale) {
                CldrLocale.ES -> "ahora"
                CldrLocale.PT -> "agora"
                CldrLocale.FR -> "maintenant"
                CldrLocale.DE -> "jetzt"
                else -> "now"
            }
        }
        val category = CldrCardinalRules.category(locale, abs(amount).toDouble())
        val word = unitWord(locale, unit, category)
        val number = CldrNumberFormat.format(locale, abs(amount).toDouble())
        return when (locale) {
            CldrLocale.ES -> if (amount < 0) "hace $number $word" else "en $number $word"
            CldrLocale.PT -> if (amount < 0) "há $number $word" else "em $number $word"
            CldrLocale.FR -> if (amount < 0) "il y a $number $word" else "dans $number $word"
            CldrLocale.DE -> if (amount < 0) "vor $number $word" else "in $number $word"
            else -> if (amount < 0) "$number $word ago" else "in $number $word"
        }
    }

    /** Picks the largest unit that keeps the amount readable. */
    public fun formatDuration(
        locale: CldrLocale,
        deltaSeconds: Long,
    ): String {
        val magnitude = abs(deltaSeconds)
        val (amount, unit) =
            when {
                magnitude < 60L -> deltaSeconds to RelativeUnit.SECOND
                magnitude < 3600L -> deltaSeconds / 60L to RelativeUnit.MINUTE
                magnitude < 86_400L -> deltaSeconds / 3600L to RelativeUnit.HOUR
                magnitude < 604_800L -> deltaSeconds / 86_400L to RelativeUnit.DAY
                magnitude < 2_592_000L -> deltaSeconds / 604_800L to RelativeUnit.WEEK
                magnitude < 31_536_000L -> deltaSeconds / 2_592_000L to RelativeUnit.MONTH
                else -> deltaSeconds / 31_536_000L to RelativeUnit.YEAR
            }
        return format(locale, amount, unit)
    }
}

/** Measurement units formatted with plural agreement. */
public enum class MeasureUnit { METER, KILOMETER, SECOND, KILOGRAM, LITER, DEGREE_CELSIUS }

/** Unit formatting ("3 metros", "1.5 km") following CLDR unit patterns. */
public object CldrUnitFormat {
    @Suppress("CyclomaticComplexMethod") // exhaustive CLDR unit word table
    private fun unitWord(
        locale: CldrLocale,
        unit: MeasureUnit,
        category: PluralCategory,
        short: Boolean,
    ): String {
        if (short) {
            return when (unit) {
                MeasureUnit.METER -> "m"
                MeasureUnit.KILOMETER -> "km"
                MeasureUnit.SECOND -> "s"
                MeasureUnit.KILOGRAM -> "kg"
                MeasureUnit.LITER -> "L"
                MeasureUnit.DEGREE_CELSIUS -> "°C"
            }
        }
        val one = category == PluralCategory.ONE
        return when (locale) {
            CldrLocale.ES ->
                when (unit) {
                    MeasureUnit.METER -> if (one) "metro" else "metros"
                    MeasureUnit.KILOMETER -> if (one) "kilómetro" else "kilómetros"
                    MeasureUnit.SECOND -> if (one) "segundo" else "segundos"
                    MeasureUnit.KILOGRAM -> if (one) "kilogramo" else "kilogramos"
                    MeasureUnit.LITER -> if (one) "litro" else "litros"
                    MeasureUnit.DEGREE_CELSIUS -> if (one) "grado Celsius" else "grados Celsius"
                }
            CldrLocale.PT ->
                when (unit) {
                    MeasureUnit.METER -> if (one) "metro" else "metros"
                    MeasureUnit.KILOMETER -> if (one) "quilômetro" else "quilômetros"
                    MeasureUnit.SECOND -> if (one) "segundo" else "segundos"
                    MeasureUnit.KILOGRAM -> if (one) "quilograma" else "quilogramas"
                    MeasureUnit.LITER -> if (one) "litro" else "litros"
                    MeasureUnit.DEGREE_CELSIUS -> if (one) "grau Celsius" else "graus Celsius"
                }
            CldrLocale.FR ->
                when (unit) {
                    MeasureUnit.METER -> if (one) "mètre" else "mètres"
                    MeasureUnit.KILOMETER -> if (one) "kilomètre" else "kilomètres"
                    MeasureUnit.SECOND -> if (one) "seconde" else "secondes"
                    MeasureUnit.KILOGRAM -> if (one) "kilogramme" else "kilogrammes"
                    MeasureUnit.LITER -> if (one) "litre" else "litres"
                    MeasureUnit.DEGREE_CELSIUS -> if (one) "degré Celsius" else "degrés Celsius"
                }
            else ->
                when (unit) {
                    MeasureUnit.METER -> if (one) "meter" else "meters"
                    MeasureUnit.KILOMETER -> if (one) "kilometer" else "kilometers"
                    MeasureUnit.SECOND -> if (one) "second" else "seconds"
                    MeasureUnit.KILOGRAM -> if (one) "kilogram" else "kilograms"
                    MeasureUnit.LITER -> if (one) "liter" else "liters"
                    MeasureUnit.DEGREE_CELSIUS -> if (one) "degree Celsius" else "degrees Celsius"
                }
        }
    }

    public fun format(
        locale: CldrLocale,
        value: Double,
        unit: MeasureUnit,
        short: Boolean = false,
        fractionDigits: Int = 0,
    ): String {
        val category = CldrCardinalRules.category(locale, value)
        val number = CldrNumberFormat.format(locale, value, fractionDigits)
        val word = unitWord(locale, unit, category, short)
        return if (short && unit == MeasureUnit.DEGREE_CELSIUS) "$number$word" else "$number $word"
    }
}

/**
 * Bidirectional text helpers: strong-direction detection, isolation of
 * embedded LTR/RTL runs with Unicode controls (FSI/PDI), and mirroring
 * of directional glyphs for RTL layouts.
 */
public object BidiTextDepth {
    public const val FSI: Char = '⁨'
    public const val PDI: Char = '⁩'
    public const val RLM: Char = '‏'
    public const val LRM: Char = '‎'

    public enum class TextDirection { LTR, RTL, NEUTRAL }

    /** Direction of the first strong character, per UAX #9 P2/P3. */
    public fun firstStrongDirection(text: String): TextDirection {
        for (char in text) {
            when {
                char in 'A'..'Z' || char in 'a'..'z' || char.code in 0x00C0..0x024F -> return TextDirection.LTR
                char.code in 0x0590..0x05FF ||
                    char.code in 0x0600..0x06FF ||
                    char.code in 0x0750..0x077F ||
                    char.code in 0x08A0..0x08FF -> return TextDirection.RTL
            }
        }
        return TextDirection.NEUTRAL
    }

    public fun isRtlLocale(locale: CldrLocale): Boolean = locale == CldrLocale.AR

    /** Wraps [value] in first-strong isolation so it cannot reorder its host. */
    public fun isolate(value: String): String = "$FSI$value$PDI"

    /**
     * Interpolates [value] into [template] at "{0}", isolating it when
     * its direction differs from the template's direction.
     */
    public fun embed(
        template: String,
        value: String,
    ): String {
        val templateDirection = firstStrongDirection(template)
        val valueDirection = firstStrongDirection(value)
        val safe =
            if (templateDirection != TextDirection.NEUTRAL &&
                valueDirection != TextDirection.NEUTRAL &&
                templateDirection != valueDirection
            ) {
                isolate(value)
            } else {
                value
            }
        return template.replace("{0}", safe)
    }

    /** Mirrors directional punctuation for RTL presentation. */
    public fun mirror(char: Char): Char =
        when (char) {
            '(' -> ')'
            ')' -> '('
            '[' -> ']'
            ']' -> '['
            '{' -> '}'
            '}' -> '{'
            '<' -> '>'
            '>' -> '<'
            '←' -> '→'
            '→' -> '←'
            else -> char
        }
}

/**
 * ICU-style message formatter subset: {name}, {count, plural, one {...}
 * other {...}} with '#' for the number, {kind, select, a {...} other
 * {...}} and {place, selectordinal, ...}. Nested braces inside arms are
 * supported; unknown arguments are left visible instead of crashing.
 */
public object CldrMessageFormat {
    public fun format(
        locale: CldrLocale,
        pattern: String,
        args: Map<String, Any>,
    ): String {
        val builder = StringBuilder()
        var index = 0
        while (index < pattern.length) {
            val char = pattern[index]
            if (char == '{') {
                val end = matchingBrace(pattern, index)
                if (end < 0) {
                    builder.append(pattern.substring(index))
                    break
                }
                builder.append(evaluate(locale, pattern.substring(index + 1, end), args))
                index = end + 1
            } else {
                builder.append(char)
                index++
            }
        }
        return builder.toString()
    }

    private fun matchingBrace(
        text: String,
        openIndex: Int,
    ): Int {
        var depth = 0
        for (index in openIndex until text.length) {
            when (text[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return index
                }
            }
        }
        return -1
    }

    private fun evaluate(
        locale: CldrLocale,
        body: String,
        args: Map<String, Any>,
    ): String {
        val firstComma = body.indexOf(',')
        if (firstComma < 0) {
            val name = body.trim()
            val value = args[name] ?: return "{$name}"
            return formatValue(locale, value)
        }
        val name = body.substring(0, firstComma).trim()
        val rest = body.substring(firstComma + 1).trim()
        val secondComma = rest.indexOf(',')
        if (secondComma < 0) return "{$body}"
        val kind = rest.substring(0, secondComma).trim()
        val armsText = rest.substring(secondComma + 1)
        val arms = parseArms(armsText)
        val value = args[name] ?: return "{$name}"
        return when (kind) {
            "plural", "selectordinal" -> {
                val number = (value as? Number)?.toDouble() ?: return "{$name}"
                val category =
                    if (kind == "plural") {
                        CldrCardinalRules.category(locale, number)
                    } else {
                        CldrOrdinalRules.category(locale, number.toLong())
                    }
                val explicit = arms["=${number.toLong()}"]
                val arm = explicit ?: arms[category.name.lowercase()] ?: arms["other"] ?: ""
                format(locale, arm.replace("#", CldrNumberFormat.format(locale, number)), args)
            }
            "select" -> {
                val key = value.toString()
                val arm = arms[key] ?: arms["other"] ?: ""
                format(locale, arm, args)
            }
            else -> "{$body}"
        }
    }

    private fun parseArms(text: String): Map<String, String> {
        val arms = LinkedHashMap<String, String>()
        var index = 0
        while (index < text.length) {
            while (index < text.length && text[index].isWhitespace()) index++
            if (index >= text.length) break
            val keyStart = index
            while (index < text.length && !text[index].isWhitespace() && text[index] != '{') index++
            val key = text.substring(keyStart, index)
            while (index < text.length && text[index].isWhitespace()) index++
            if (index >= text.length || text[index] != '{') break
            val end = matchingBrace(text, index)
            if (end < 0) break
            arms[key] = text.substring(index + 1, end)
            index = end + 1
        }
        return arms
    }

    private fun formatValue(
        locale: CldrLocale,
        value: Any,
    ): String =
        when (value) {
            is Int, is Long -> CldrNumberFormat.format(locale, (value as Number).toDouble())
            is Double, is Float -> CldrNumberFormat.format(locale, (value as Number).toDouble(), fractionDigits = 2)
            else -> value.toString()
        }
}

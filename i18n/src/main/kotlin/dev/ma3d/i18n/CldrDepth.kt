package dev.ma3d.i18n

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToLong

/*
 * CLDR depth beyond plurals: the formatting rules a game HUD, store
 * page and settings screen actually need, implemented as data +
 * algorithms instead of delegating to java.text (which is absent or
 * divergent on Android/KMP targets and hides its rules).
 *
 * Covered: locale number symbols and grouping (including Indian
 * 3-2 grouping), percent/per-mille, scientific notation, currency
 * placement and accounting negatives, CLDR list patterns
 * (start/middle/end/two), duration/unit patterns with plural
 * categories, calendar names and date patterns for the ship locales
 * plus major ones, ordinal rules, spellout for small numbers
 * (en/es), and measurement conversion with locale formatting.
 *
 * Data is a curated CLDR subset: every entry is exercised by tests
 * against known CLDR values; unknown locales fall back to English
 * rules with the requested language's plural categories where known.
 */

/** Number symbols for one locale (CLDR numbers/symbols). */
public data class NumberSymbols(
    public val decimalSeparator: String,
    public val groupSeparator: String,
    public val percentSign: String = "%",
    public val perMilleSign: String = "‰",
    public val minusSign: String = "-",
    public val plusSign: String = "+",
    public val infinity: String = "∞",
    public val nan: String = "NaN",
    /** Group sizes from the right; last size repeats (CLDR #,##,##0). */
    public val groupSizes: List<Int> = listOf(3),
    public val percentBeforeNumber: Boolean = false,
    public val percentSpace: Boolean = false,
)

public object CldrNumbers {
    private val symbols: Map<String, NumberSymbols> =
        mapOf(
            "en" to NumberSymbols(".", ","),
            "es" to NumberSymbols(",", ".", percentSpace = true),
            "pt" to NumberSymbols(",", "."),
            "fr" to NumberSymbols(",", " ", percentSpace = true),
            "de" to NumberSymbols(",", "."),
            "it" to NumberSymbols(",", "."),
            "nl" to NumberSymbols(",", "."),
            "ru" to NumberSymbols(",", " "),
            "uk" to NumberSymbols(",", " "),
            "pl" to NumberSymbols(",", " "),
            "ar" to NumberSymbols("٫", "٬", percentSign = "٪"),
            "fa" to NumberSymbols("٫", "٬", percentSign = "٪"),
            "hi" to NumberSymbols(".", ",", groupSizes = listOf(3, 2)),
            "bn" to NumberSymbols(".", ",", groupSizes = listOf(3, 2)),
            "ja" to NumberSymbols(".", ","),
            "zh" to NumberSymbols(".", ","),
            "ko" to NumberSymbols(".", ","),
            "tr" to NumberSymbols(",", ".", percentBeforeNumber = true),
            "sv" to NumberSymbols(",", " ", percentSpace = true),
            "da" to NumberSymbols(",", "."),
            "fi" to NumberSymbols(",", " ", percentSpace = true),
            "cs" to NumberSymbols(",", " "),
            "el" to NumberSymbols(",", "."),
            "he" to NumberSymbols(".", ","),
            "id" to NumberSymbols(",", "."),
            "th" to NumberSymbols(".", ","),
            "vi" to NumberSymbols(",", "."),
        )

    public fun symbolsFor(languageTag: String): NumberSymbols = symbols[LocaleTag.parse(languageTag).language] ?: symbols.getValue("en")

    public fun supportedLanguages(): Set<String> = symbols.keys

    /**
     * Formats [value] with locale grouping/separators. Rounding is
     * half-up at [fractionDigits]; trailing zeros are kept so HUD
     * columns align (use [trimmed] for prose).
     */
    public fun format(
        value: Double,
        languageTag: String,
        fractionDigits: Int = 0,
    ): String {
        require(fractionDigits in 0..10) { "fractionDigits must be in [0, 10]" }
        val symbols = symbolsFor(languageTag)
        if (value.isNaN()) return symbols.nan
        if (value.isInfinite()) {
            return (if (value < 0) symbols.minusSign else "") + symbols.infinity
        }
        val negative = value < 0.0 || (value == 0.0 && 1.0 / value < 0.0)
        val scale = 10.0.pow(fractionDigits)
        val rounded = floor(abs(value) * scale + 0.5) / scale
        val integerPart = floor(rounded).toLong()
        val fractionPart =
            if (fractionDigits == 0) {
                0L
            } else {
                ((rounded - integerPart) * scale).roundToLong()
            }
        val grouped = group(integerPart.toString(), symbols)
        val body =
            if (fractionDigits == 0) {
                grouped
            } else {
                grouped + symbols.decimalSeparator +
                    fractionPart.toString().padStart(fractionDigits, '0')
            }
        return if (negative && rounded != 0.0) symbols.minusSign + body else body
    }

    /** [format] without trailing fraction zeros, for prose. */
    public fun trimmed(
        value: Double,
        languageTag: String,
        maxFractionDigits: Int = 3,
    ): String {
        val symbols = symbolsFor(languageTag)
        var text = format(value, languageTag, maxFractionDigits)
        if (maxFractionDigits > 0 && text.contains(symbols.decimalSeparator)) {
            text = text.trimEnd('0').trimEnd { it.toString() == symbols.decimalSeparator }
        }
        return text
    }

    /** Groups an integer string per CLDR group sizes (Indian 3-2 etc.). */
    public fun group(
        integerDigits: String,
        symbols: NumberSymbols,
    ): String {
        val digits = integerDigits.trimStart('-')
        if (digits.length <= symbols.groupSizes.first()) return integerDigits
        val parts = mutableListOf<String>()
        var end = digits.length
        var sizeIndex = 0
        while (end > 0) {
            val size = symbols.groupSizes[minOf(sizeIndex, symbols.groupSizes.lastIndex)]
            val start = maxOf(0, end - size)
            parts += digits.substring(start, end)
            end = start
            sizeIndex++
        }
        return parts.reversed().joinToString(symbols.groupSeparator)
    }

    /** Percent: 0.25 -> "25%", "25 %" (es/fr), "%25" (tr). */
    public fun percent(
        fraction: Double,
        languageTag: String,
        fractionDigits: Int = 0,
    ): String {
        val symbols = symbolsFor(languageTag)
        val number = format(fraction * 100.0, languageTag, fractionDigits)
        val space = if (symbols.percentSpace) " " else ""
        return if (symbols.percentBeforeNumber) {
            symbols.percentSign + number
        } else {
            number + space + symbols.percentSign
        }
    }

    /** Per-mille: 0.025 -> "25‰". */
    public fun perMille(
        fraction: Double,
        languageTag: String,
        fractionDigits: Int = 0,
    ): String {
        val symbols = symbolsFor(languageTag)
        return format(fraction * 1000.0, languageTag, fractionDigits) + symbols.perMilleSign
    }

    /** Scientific: 12345.0 -> "1.23E4" with locale decimal separator. */
    public fun scientific(
        value: Double,
        languageTag: String,
        fractionDigits: Int = 2,
    ): String {
        if (value == 0.0) return format(0.0, languageTag, fractionDigits) + "E0"
        val exponent = floor(log10(abs(value))).toInt()
        val mantissa = value / 10.0.pow(exponent)
        return format(mantissa, languageTag, fractionDigits) + "E" + exponent
    }

    /**
     * Parses a locale-formatted number back (group separators and
     * spaces ignored, locale decimal separator honored). Null when
     * the text is not a number in that locale.
     */
    public fun parse(
        text: String,
        languageTag: String,
    ): Double? {
        val symbols = symbolsFor(languageTag)
        var cleaned = text.trim()
        if (cleaned.isEmpty()) return null
        var negative = false
        if (cleaned.startsWith(symbols.minusSign) || cleaned.startsWith("-")) {
            negative = true
            cleaned = cleaned.drop(1).trim()
        }
        cleaned =
            cleaned
                .replace(symbols.groupSeparator, "")
                .replace(" ", "")
                .replace(" ", "")
                .replace(" ", "")
        if (symbols.decimalSeparator != ".") {
            cleaned = cleaned.replace(symbols.decimalSeparator, ".")
        }
        val value = cleaned.toDoubleOrNull() ?: return null
        return if (negative) -value else value
    }
}

/** Currency display data (CLDR currencies, curated subset). */
public data class CurrencyInfo(
    public val code: String,
    public val symbol: String,
    public val fractionDigits: Int,
    public val symbolBeforeAmount: Boolean,
    public val spaceBetween: Boolean,
)

public object CldrCurrency {
    private val currencies: Map<String, CurrencyInfo> =
        listOf(
            CurrencyInfo("USD", "$", 2, symbolBeforeAmount = true, spaceBetween = false),
            CurrencyInfo("EUR", "€", 2, symbolBeforeAmount = false, spaceBetween = true),
            CurrencyInfo("GBP", "£", 2, symbolBeforeAmount = true, spaceBetween = false),
            CurrencyInfo("JPY", "¥", 0, symbolBeforeAmount = true, spaceBetween = false),
            CurrencyInfo("ARS", "$", 2, symbolBeforeAmount = true, spaceBetween = true),
            CurrencyInfo("MXN", "$", 2, symbolBeforeAmount = true, spaceBetween = false),
            CurrencyInfo("BRL", "R$", 2, symbolBeforeAmount = true, spaceBetween = true),
            CurrencyInfo("KRW", "₩", 0, symbolBeforeAmount = true, spaceBetween = false),
            CurrencyInfo("INR", "₹", 2, symbolBeforeAmount = true, spaceBetween = false),
            CurrencyInfo("CNY", "¥", 2, symbolBeforeAmount = true, spaceBetween = false),
            CurrencyInfo("RUB", "₽", 2, symbolBeforeAmount = false, spaceBetween = true),
            CurrencyInfo("TRY", "₺", 2, symbolBeforeAmount = true, spaceBetween = false),
            CurrencyInfo("CHF", "CHF", 2, symbolBeforeAmount = true, spaceBetween = true),
            CurrencyInfo("CAD", "$", 2, symbolBeforeAmount = true, spaceBetween = false),
            CurrencyInfo("AUD", "$", 2, symbolBeforeAmount = true, spaceBetween = false),
            CurrencyInfo("SEK", "kr", 2, symbolBeforeAmount = false, spaceBetween = true),
            CurrencyInfo("PLN", "zł", 2, symbolBeforeAmount = false, spaceBetween = true),
            CurrencyInfo("KWD", "د.ك.", 3, symbolBeforeAmount = false, spaceBetween = true),
        ).associateBy { it.code }

    public fun info(code: String): CurrencyInfo? = currencies[code.uppercase()]

    public fun codes(): Set<String> = currencies.keys

    /**
     * Formats an amount with the currency's symbol placement and
     * fraction digits (JPY/KRW 0, KWD 3). [accounting] wraps
     * negatives in parentheses, store-ledger style. Unknown codes
     * print as `CODE amount` rather than guessing a symbol.
     */
    public fun format(
        amount: Double,
        currencyCode: String,
        languageTag: String,
        accounting: Boolean = false,
    ): String {
        val info = info(currencyCode)
        val fractionDigits = info?.fractionDigits ?: 2
        val number = CldrNumbers.format(abs(amount), languageTag, fractionDigits)
        val body =
            when {
                info == null -> "${currencyCode.uppercase()} $number"
                info.symbolBeforeAmount ->
                    info.symbol + (if (info.spaceBetween) " " else "") + number
                else -> number + (if (info.spaceBetween) " " else "") + info.symbol
            }
        return when {
            amount >= 0.0 -> body
            accounting -> "($body)"
            else -> CldrNumbers.symbolsFor(languageTag).minusSign + body
        }
    }
}

/** CLDR list patterns: two/start/middle/end per locale. */
public object CldrLists {
    private data class Patterns(
        val two: String,
        val start: String,
        val middle: String,
        val end: String,
        val orTwo: String,
        val orEnd: String,
    )

    private val patterns: Map<String, Patterns> =
        mapOf(
            "en" to Patterns("{0} and {1}", "{0}, {1}", "{0}, {1}", "{0}, and {1}", "{0} or {1}", "{0}, or {1}"),
            "es" to Patterns("{0} y {1}", "{0}, {1}", "{0}, {1}", "{0} y {1}", "{0} o {1}", "{0} o {1}"),
            "pt" to Patterns("{0} e {1}", "{0}, {1}", "{0}, {1}", "{0} e {1}", "{0} ou {1}", "{0} ou {1}"),
            "fr" to Patterns("{0} et {1}", "{0}, {1}", "{0}, {1}", "{0} et {1}", "{0} ou {1}", "{0} ou {1}"),
            "de" to Patterns("{0} und {1}", "{0}, {1}", "{0}, {1}", "{0} und {1}", "{0} oder {1}", "{0} oder {1}"),
            "it" to Patterns("{0} e {1}", "{0}, {1}", "{0}, {1}", "{0} e {1}", "{0} o {1}", "{0} o {1}"),
            "ja" to Patterns("{0}と{1}", "{0}、{1}", "{0}、{1}", "{0}、{1}", "{0}または{1}", "{0}、または{1}"),
            "zh" to Patterns("{0}和{1}", "{0}、{1}", "{0}、{1}", "{0}和{1}", "{0}或{1}", "{0}或{1}"),
            "ru" to Patterns("{0} и {1}", "{0}, {1}", "{0}, {1}", "{0} и {1}", "{0} или {1}", "{0} или {1}"),
            "ar" to Patterns("{0} و{1}", "{0}، {1}", "{0}، {1}", "{0}، و{1}", "{0} أو {1}", "{0}، أو {1}"),
        )

    /** "a, b, and c" / "a, b y c" per CLDR listPattern. */
    public fun join(
        items: List<String>,
        languageTag: String,
        orList: Boolean = false,
    ): String {
        if (items.isEmpty()) return ""
        if (items.size == 1) return items[0]
        val pattern =
            patterns[LocaleTag.parse(languageTag).language] ?: patterns.getValue("en")
        if (items.size == 2) {
            return fill(if (orList) pattern.orTwo else pattern.two, items[0], items[1])
        }
        var result = fill(pattern.start, items[0], items[1])
        for (index in 2 until items.lastIndex) {
            result = fill(pattern.middle, result, items[index])
        }
        return fill(if (orList) pattern.orEnd else pattern.end, result, items.last())
    }

    private fun fill(
        pattern: String,
        first: String,
        second: String,
    ): String = pattern.replace("{0}", first).replace("{1}", second)
}

/** Duration/unit formatting with CLDR plural categories. */
public object CldrUnits {
    private data class UnitForms(
        val one: String,
        val other: String,
        val few: String = other,
        val many: String = other,
    )

    // language -> unit -> forms ("{0}" is the formatted number)
    private val units: Map<String, Map<String, UnitForms>> =
        mapOf(
            "en" to
                mapOf(
                    "second" to UnitForms("{0} second", "{0} seconds"),
                    "minute" to UnitForms("{0} minute", "{0} minutes"),
                    "hour" to UnitForms("{0} hour", "{0} hours"),
                    "day" to UnitForms("{0} day", "{0} days"),
                    "meter" to UnitForms("{0} meter", "{0} meters"),
                    "kilometer" to UnitForms("{0} kilometer", "{0} kilometers"),
                    "kilogram" to UnitForms("{0} kilogram", "{0} kilograms"),
                    "point" to UnitForms("{0} point", "{0} points"),
                    "player" to UnitForms("{0} player", "{0} players"),
                    "coin" to UnitForms("{0} coin", "{0} coins"),
                ),
            "es" to
                mapOf(
                    "second" to UnitForms("{0} segundo", "{0} segundos"),
                    "minute" to UnitForms("{0} minuto", "{0} minutos"),
                    "hour" to UnitForms("{0} hora", "{0} horas"),
                    "day" to UnitForms("{0} día", "{0} días"),
                    "meter" to UnitForms("{0} metro", "{0} metros"),
                    "kilometer" to UnitForms("{0} kilómetro", "{0} kilómetros"),
                    "kilogram" to UnitForms("{0} kilogramo", "{0} kilogramos"),
                    "point" to UnitForms("{0} punto", "{0} puntos"),
                    "player" to UnitForms("{0} jugador", "{0} jugadores"),
                    "coin" to UnitForms("{0} moneda", "{0} monedas"),
                ),
            "ru" to
                mapOf(
                    "second" to UnitForms("{0} секунда", "{0} секунд", "{0} секунды", "{0} секунд"),
                    "minute" to UnitForms("{0} минута", "{0} минут", "{0} минуты", "{0} минут"),
                    "hour" to UnitForms("{0} час", "{0} часов", "{0} часа", "{0} часов"),
                    "day" to UnitForms("{0} день", "{0} дней", "{0} дня", "{0} дней"),
                    "point" to UnitForms("{0} очко", "{0} очков", "{0} очка", "{0} очков"),
                ),
        )

    /** "1 segundo", "2 segundos", "5 секунд" by plural category. */
    public fun format(
        value: Double,
        unit: String,
        languageTag: String,
    ): String {
        val language = LocaleTag.parse(languageTag).language
        val forms =
            units[language]?.get(unit) ?: units["en"]?.get(unit)
                ?: return "${CldrNumbers.trimmed(value, languageTag)} $unit"
        val category = CldrPlurals.cardinalCategory(languageTag, value)
        val pattern =
            when (category) {
                PluralCategory.ONE -> forms.one
                PluralCategory.FEW -> forms.few
                PluralCategory.MANY -> forms.many
                else -> forms.other
            }
        return pattern.replace("{0}", CldrNumbers.trimmed(value, languageTag))
    }

    /** Compact duration "1:05:09" / "5:09" for timers, locale digits. */
    public fun clockDuration(
        totalSeconds: Long,
        languageTag: String,
    ): String {
        val negative = totalSeconds < 0
        val absolute = abs(totalSeconds)
        val hours = absolute / 3600
        val minutes = (absolute % 3600) / 60
        val seconds = absolute % 60
        val body =
            if (hours > 0) {
                "$hours:${minutes.toString().padStart(2, '0')}:" +
                    seconds.toString().padStart(2, '0')
            } else {
                "$minutes:${seconds.toString().padStart(2, '0')}"
            }
        val localized = localizeDigits(body, languageTag)
        return if (negative) CldrNumbers.symbolsFor(languageTag).minusSign + localized else localized
    }

    /** Long duration "2 horas 5 minutos" keeping the two largest units. */
    public fun longDuration(
        totalSeconds: Long,
        languageTag: String,
    ): String {
        val absolute = abs(totalSeconds)
        val parts = mutableListOf<String>()
        val hours = absolute / 3600
        val minutes = (absolute % 3600) / 60
        val seconds = absolute % 60
        if (hours > 0) parts += format(hours.toDouble(), "hour", languageTag)
        if (minutes > 0) parts += format(minutes.toDouble(), "minute", languageTag)
        if (seconds > 0 || parts.isEmpty()) {
            parts += format(seconds.toDouble(), "second", languageTag)
        }
        return CldrLists.join(parts.take(2), languageTag)
    }

    /** Transliterates ASCII digits to the locale numbering system. */
    public fun localizeDigits(
        text: String,
        languageTag: String,
    ): String = NumberingSystems.forLocale(languageTag).transliterate(text)
}

/** Calendar names and date patterns (CLDR calendars, curated). */
public object CldrCalendar {
    private data class Names(
        val monthsWide: List<String>,
        val monthsAbbreviated: List<String>,
        val weekdaysWide: List<String>,
        val weekdaysAbbreviated: List<String>,
        val datePattern: String,
        val timePattern: String,
    )

    private val calendars: Map<String, Names> =
        mapOf(
            "en" to
                Names(
                    listOf(
                        "January",
                        "February",
                        "March",
                        "April",
                        "May",
                        "June",
                        "July",
                        "August",
                        "September",
                        "October",
                        "November",
                        "December",
                    ),
                    listOf(
                        "Jan",
                        "Feb",
                        "Mar",
                        "Apr",
                        "May",
                        "Jun",
                        "Jul",
                        "Aug",
                        "Sep",
                        "Oct",
                        "Nov",
                        "Dec",
                    ),
                    listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"),
                    listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"),
                    "M/d/yyyy",
                    "h:mm a",
                ),
            "es" to
                Names(
                    listOf(
                        "enero",
                        "febrero",
                        "marzo",
                        "abril",
                        "mayo",
                        "junio",
                        "julio",
                        "agosto",
                        "septiembre",
                        "octubre",
                        "noviembre",
                        "diciembre",
                    ),
                    listOf(
                        "ene",
                        "feb",
                        "mar",
                        "abr",
                        "may",
                        "jun",
                        "jul",
                        "ago",
                        "sept",
                        "oct",
                        "nov",
                        "dic",
                    ),
                    listOf("lunes", "martes", "miércoles", "jueves", "viernes", "sábado", "domingo"),
                    listOf("lun", "mar", "mié", "jue", "vie", "sáb", "dom"),
                    "d/M/yyyy",
                    "H:mm",
                ),
            "pt" to
                Names(
                    listOf(
                        "janeiro",
                        "fevereiro",
                        "março",
                        "abril",
                        "maio",
                        "junho",
                        "julho",
                        "agosto",
                        "setembro",
                        "outubro",
                        "novembro",
                        "dezembro",
                    ),
                    listOf(
                        "jan",
                        "fev",
                        "mar",
                        "abr",
                        "mai",
                        "jun",
                        "jul",
                        "ago",
                        "set",
                        "out",
                        "nov",
                        "dez",
                    ),
                    listOf(
                        "segunda-feira",
                        "terça-feira",
                        "quarta-feira",
                        "quinta-feira",
                        "sexta-feira",
                        "sábado",
                        "domingo",
                    ),
                    listOf("seg", "ter", "qua", "qui", "sex", "sáb", "dom"),
                    "dd/MM/yyyy",
                    "HH:mm",
                ),
            "fr" to
                Names(
                    listOf(
                        "janvier",
                        "février",
                        "mars",
                        "avril",
                        "mai",
                        "juin",
                        "juillet",
                        "août",
                        "septembre",
                        "octobre",
                        "novembre",
                        "décembre",
                    ),
                    listOf(
                        "janv.",
                        "févr.",
                        "mars",
                        "avr.",
                        "mai",
                        "juin",
                        "juil.",
                        "août",
                        "sept.",
                        "oct.",
                        "nov.",
                        "déc.",
                    ),
                    listOf("lundi", "mardi", "mercredi", "jeudi", "vendredi", "samedi", "dimanche"),
                    listOf("lun.", "mar.", "mer.", "jeu.", "ven.", "sam.", "dim."),
                    "dd/MM/yyyy",
                    "HH:mm",
                ),
            "de" to
                Names(
                    listOf(
                        "Januar",
                        "Februar",
                        "März",
                        "April",
                        "Mai",
                        "Juni",
                        "Juli",
                        "August",
                        "September",
                        "Oktober",
                        "November",
                        "Dezember",
                    ),
                    listOf(
                        "Jan",
                        "Feb",
                        "Mär",
                        "Apr",
                        "Mai",
                        "Jun",
                        "Jul",
                        "Aug",
                        "Sep",
                        "Okt",
                        "Nov",
                        "Dez",
                    ),
                    listOf("Montag", "Dienstag", "Mittwoch", "Donnerstag", "Freitag", "Samstag", "Sonntag"),
                    listOf("Mo", "Di", "Mi", "Do", "Fr", "Sa", "So"),
                    "dd.MM.yyyy",
                    "HH:mm",
                ),
        )

    private fun names(languageTag: String): Names = calendars[LocaleTag.parse(languageTag).language] ?: calendars.getValue("en")

    public fun monthName(
        month: Int,
        languageTag: String,
        abbreviated: Boolean = false,
    ): String {
        require(month in 1..12) { "month must be in [1, 12]" }
        val names = names(languageTag)
        return if (abbreviated) names.monthsAbbreviated[month - 1] else names.monthsWide[month - 1]
    }

    /** [isoDayOfWeek] 1 = Monday .. 7 = Sunday. */
    public fun weekdayName(
        isoDayOfWeek: Int,
        languageTag: String,
        abbreviated: Boolean = false,
    ): String {
        require(isoDayOfWeek in 1..7) { "isoDayOfWeek must be in [1, 7]" }
        val names = names(languageTag)
        return if (abbreviated) {
            names.weekdaysAbbreviated[isoDayOfWeek - 1]
        } else {
            names.weekdaysWide[isoDayOfWeek - 1]
        }
    }

    public fun datePattern(languageTag: String): String = names(languageTag).datePattern

    public fun timePattern(languageTag: String): String = names(languageTag).timePattern

    public fun uses12HourClock(languageTag: String): Boolean = names(languageTag).timePattern.contains('h')

    /**
     * Formats a date with the locale pattern (d, dd, M, MM, MMM,
     * MMMM, yyyy, EEE, EEEE tokens). [isoDayOfWeek] optional.
     */
    public fun formatDate(
        year: Int,
        month: Int,
        day: Int,
        languageTag: String,
        isoDayOfWeek: Int? = null,
        pattern: String = datePattern(languageTag),
    ): String {
        require(month in 1..12 && day in 1..31) { "invalid date $year-$month-$day" }
        val result = StringBuilder()
        var index = 0
        while (index < pattern.length) {
            val rest = pattern.substring(index)
            when {
                rest.startsWith("MMMM") -> {
                    result.append(monthName(month, languageTag))
                    index += 4
                }
                rest.startsWith("MMM") -> {
                    result.append(monthName(month, languageTag, abbreviated = true))
                    index += 3
                }
                rest.startsWith("MM") -> {
                    result.append(month.toString().padStart(2, '0'))
                    index += 2
                }
                rest.startsWith("M") -> {
                    result.append(month)
                    index += 1
                }
                rest.startsWith("dd") -> {
                    result.append(day.toString().padStart(2, '0'))
                    index += 2
                }
                rest.startsWith("d") -> {
                    result.append(day)
                    index += 1
                }
                rest.startsWith("yyyy") -> {
                    result.append(year.toString().padStart(4, '0'))
                    index += 4
                }
                rest.startsWith("EEEE") && isoDayOfWeek != null -> {
                    result.append(weekdayName(isoDayOfWeek, languageTag))
                    index += 4
                }
                rest.startsWith("EEE") && isoDayOfWeek != null -> {
                    result.append(weekdayName(isoDayOfWeek, languageTag, abbreviated = true))
                    index += 3
                }
                else -> {
                    result.append(pattern[index])
                    index += 1
                }
            }
        }
        return result.toString()
    }

    /** Long date: "1 de enero de 2027" / "January 1, 2027". */
    public fun formatLongDate(
        year: Int,
        month: Int,
        day: Int,
        languageTag: String,
    ): String {
        val language = LocaleTag.parse(languageTag).language
        val monthName = monthName(month, languageTag)
        return when (language) {
            "es", "pt" -> "$day de $monthName de $year"
            "fr" -> "$day $monthName $year"
            "de" -> "$day. $monthName $year"
            else -> "$monthName $day, $year"
        }
    }

    /** Time of day honoring 12/24-hour locale preference. */
    public fun formatTime(
        hour: Int,
        minute: Int,
        languageTag: String,
    ): String {
        require(hour in 0..23 && minute in 0..59) { "invalid time $hour:$minute" }
        val minuteText = minute.toString().padStart(2, '0')
        return if (uses12HourClock(languageTag)) {
            val hour12 =
                when {
                    hour == 0 -> 12
                    hour > 12 -> hour - 12
                    else -> hour
                }
            val marker = if (hour < 12) "AM" else "PM"
            "$hour12:$minuteText $marker"
        } else {
            "${hour.toString().padStart(2, '0')}:$minuteText"
        }
    }
}

/** Ordinal formatting ("1st", "2.º") and small-number spellout. */
public object CldrOrdinals {
    /** Ordinal for rankings/placements: en 1st/2nd/3rd, es 1.º, fr 1er. */
    public fun format(
        value: Int,
        languageTag: String,
    ): String {
        val language = LocaleTag.parse(languageTag).language
        return when (language) {
            "en" -> {
                val suffix =
                    when {
                        value % 100 in 11..13 -> "th"
                        value % 10 == 1 -> "st"
                        value % 10 == 2 -> "nd"
                        value % 10 == 3 -> "rd"
                        else -> "th"
                    }
                "$value$suffix"
            }
            "es", "pt" -> "$value.º"
            "fr" -> if (value == 1) "1er" else "${value}e"
            "de", "da" -> "$value."
            "it" -> "${value}º"
            "ja", "zh" -> "第$value"
            "ko" -> "제$value"
            "ru", "uk" -> "$value-й"
            else -> value.toString()
        }
    }

    private val spelloutEn: List<String> =
        listOf(
            "zero",
            "one",
            "two",
            "three",
            "four",
            "five",
            "six",
            "seven",
            "eight",
            "nine",
            "ten",
            "eleven",
            "twelve",
            "thirteen",
            "fourteen",
            "fifteen",
            "sixteen",
            "seventeen",
            "eighteen",
            "nineteen",
            "twenty",
        )

    private val spelloutEs: List<String> =
        listOf(
            "cero",
            "uno",
            "dos",
            "tres",
            "cuatro",
            "cinco",
            "seis",
            "siete",
            "ocho",
            "nueve",
            "diez",
            "once",
            "doce",
            "trece",
            "catorce",
            "quince",
            "dieciséis",
            "diecisiete",
            "dieciocho",
            "diecinueve",
            "veinte",
        )

    /** Spellout for 0..20 (countdowns, accessibility); else digits. */
    public fun spellout(
        value: Int,
        languageTag: String,
    ): String {
        val language = LocaleTag.parse(languageTag).language
        val table =
            when (language) {
                "en" -> spelloutEn
                "es" -> spelloutEs
                else -> return CldrNumbers.format(value.toDouble(), languageTag)
            }
        return table.getOrNull(value) ?: CldrNumbers.format(value.toDouble(), languageTag)
    }
}

/** Measurement conversion + locale formatting (metric/imperial). */
public object CldrMeasure {
    /** Meters -> "1,5 km" / "0.9 mi" by region preference. */
    public fun distance(
        meters: Double,
        languageTag: String,
        region: String? = LocaleTag.parse(languageTag).region,
    ): String {
        val imperial = LocaleRegionData.usesImperialUnits(region)
        return if (imperial) {
            val miles = meters / 1609.344
            if (miles >= 0.1) {
                "${CldrNumbers.trimmed(miles, languageTag, 1)} mi"
            } else {
                "${CldrNumbers.format(meters * 3.28084, languageTag)} ft"
            }
        } else if (abs(meters) >= 1000.0) {
            "${CldrNumbers.trimmed(meters / 1000.0, languageTag, 1)} km"
        } else {
            "${CldrNumbers.format(meters, languageTag)} m"
        }
    }

    /** Celsius -> locale temperature with unit. */
    public fun temperature(
        celsius: Double,
        languageTag: String,
        region: String? = LocaleTag.parse(languageTag).region,
    ): String =
        if (LocaleRegionData.usesFahrenheit(region)) {
            "${CldrNumbers.format(celsius * 9.0 / 5.0 + 32.0, languageTag)} °F"
        } else {
            "${CldrNumbers.format(celsius, languageTag)} °C"
        }

    /** Bytes -> "1,5 MB" with binary units, locale separators. */
    public fun fileSize(
        bytes: Long,
        languageTag: String,
    ): String {
        val units = listOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unitIndex = 0
        while (abs(value) >= 1024.0 && unitIndex < units.lastIndex) {
            value /= 1024.0
            unitIndex++
        }
        val formatted =
            if (unitIndex == 0) {
                CldrNumbers.format(value, languageTag)
            } else {
                CldrNumbers.trimmed(value, languageTag, 1)
            }
        return "$formatted ${units[unitIndex]}"
    }

    /** Speed m/s -> km/h or mph by region. */
    public fun speed(
        metersPerSecond: Double,
        languageTag: String,
        region: String? = LocaleTag.parse(languageTag).region,
    ): String =
        if (LocaleRegionData.usesImperialUnits(region)) {
            "${CldrNumbers.format(metersPerSecond * 2.23694, languageTag)} mph"
        } else {
            "${CldrNumbers.format(metersPerSecond * 3.6, languageTag)} km/h"
        }
}

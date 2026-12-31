package dev.ma3d.i18n

/** CLDR plural categories used by Ma3d locales. */
public enum class PluralCategory { ZERO, ONE, TWO, FEW, MANY, OTHER }

/** Plural rules per locale (CLDR cardinal rules, simplified to shipped locales). */
public object PluralRules {
    public fun categoryFor(
        locale: Ma3dLocale,
        count: Double,
    ): PluralCategory {
        val n = kotlin.math.abs(count)
        val isInteger = n == kotlin.math.floor(n)
        return when (locale) {
            Ma3dLocale.EN, Ma3dLocale.ES ->
                when {
                    isInteger && n == 1.0 -> PluralCategory.ONE
                    else -> PluralCategory.OTHER
                }
        }
    }
}

/** A message with plural forms: "{count} enemies" / "{count} enemy". */
public data class PluralMessage(
    public val forms: Map<PluralCategory, String>,
) {
    public fun format(
        locale: Ma3dLocale,
        count: Double,
        args: Map<String, String> = emptyMap(),
    ): String {
        val category = PluralRules.categoryFor(locale, count)
        val template =
            forms[category] ?: forms[PluralCategory.OTHER]
                ?: forms.values.firstOrNull() ?: ""
        var result = template.replace("{count}", formatCount(count, locale))
        for ((name, value) in args) {
            result = result.replace("{$name}", value)
        }
        return result
    }

    private fun formatCount(
        count: Double,
        locale: Ma3dLocale,
    ): String {
        val numberFormat =
            java.text.NumberFormat.getNumberInstance(
                java.util.Locale.forLanguageTag(locale.tag),
            )
        return numberFormat.format(count)
    }
}

/** Locale-aware number/date/currency formatting via java.text (JVM model). */
public object LocaleFormatting {
    public fun number(
        value: Double,
        locale: Ma3dLocale,
        fractionDigits: Int = 2,
    ): String {
        val format =
            java.text.NumberFormat.getNumberInstance(
                java.util.Locale.forLanguageTag(locale.tag),
            )
        format.minimumFractionDigits = fractionDigits
        format.maximumFractionDigits = fractionDigits
        return format.format(value)
    }

    public fun integer(
        value: Long,
        locale: Ma3dLocale,
    ): String =
        java.text.NumberFormat
            .getIntegerInstance(
                java.util.Locale.forLanguageTag(locale.tag),
            ).format(value)

    public fun percent(
        value: Double,
        locale: Ma3dLocale,
    ): String =
        java.text.NumberFormat
            .getPercentInstance(
                java.util.Locale.forLanguageTag(locale.tag),
            ).format(value)

    /** Compact duration: "1 h 5 min" / "45 s" style, localized unit labels. */
    public fun duration(
        totalSeconds: Long,
        locale: Ma3dLocale,
    ): String {
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        val hourUnit = if (locale == Ma3dLocale.ES) "h" else "h"
        val minuteUnit = "min"
        val secondUnit = "s"
        return when {
            hours > 0 -> "$hours $hourUnit $minutes $minuteUnit"
            minutes > 0 -> "$minutes $minuteUnit $seconds $secondUnit"
            else -> "$seconds $secondUnit"
        }
    }

    /** Relative time bucket key for localization: returns (key, count). */
    public fun relativeTimeKey(secondsAgo: Long): Pair<String, Long> =
        when {
            secondsAgo < 60 -> "time.just_now" to 0L
            secondsAgo < 3600 -> "time.minutes_ago" to secondsAgo / 60
            secondsAgo < 86400 -> "time.hours_ago" to secondsAgo / 3600
            else -> "time.days_ago" to secondsAgo / 86400
        }
}

/** String table validation: placeholder consistency across locales. */
public object StringTableValidation {
    private val placeholderPattern = Regex("\\{(\\w+)}")

    public fun placeholders(template: String): Set<String> = placeholderPattern.findAll(template).map { it.groupValues[1] }.toSet()

    /** Keys whose placeholder sets differ between EN and [locale]. */
    public fun placeholderMismatches(
        tables: Map<Ma3dLocale, Map<String, String>>,
        locale: Ma3dLocale,
    ): List<String> {
        val reference = tables[Ma3dLocale.EN] ?: return emptyList()
        val target = tables[locale] ?: return emptyList()
        return reference.keys
            .filter { key ->
                val translated = target[key]
                translated != null && placeholders(translated) != placeholders(reference.getValue(key))
            }.sorted()
    }

    /** Coverage fraction of [locale] relative to the English reference. */
    public fun coverage(
        tables: Map<Ma3dLocale, Map<String, String>>,
        locale: Ma3dLocale,
    ): Double {
        val reference = tables[Ma3dLocale.EN]?.keys ?: return 1.0
        if (reference.isEmpty()) return 1.0
        val present = tables[locale]?.keys ?: emptySet()
        return reference.count { it in present }.toDouble() / reference.size
    }

    /** Estimates UI expansion factor of a translation vs English (layout risk). */
    public fun expansionFactor(
        english: String,
        translated: String,
    ): Double = if (english.isEmpty()) 1.0 else translated.length.toDouble() / english.length
}

/** Bidirectional text helpers: detects RTL scripts and wraps embeddings. */
public object BidiText {
    public fun isRtlCodePoint(codePoint: Int): Boolean =
        codePoint in 0x0590..0x05FF ||
            // Hebrew
            codePoint in 0x0600..0x06FF ||
            // Arabic
            codePoint in 0x0750..0x077F ||
            // Arabic Supplement
            codePoint in 0xFB50..0xFDFF ||
            // Arabic Presentation Forms-A
            codePoint in 0xFE70..0xFEFF // Arabic Presentation Forms-B

    public fun containsRtl(text: String): Boolean = text.codePoints().anyMatch { isRtlCodePoint(it) }

    /** Wraps [text] in Unicode bidi isolates so embedded names don't reorder UI. */
    public fun isolate(text: String): String = "\u2066$text\u2069"

    /** First strong directional character decides paragraph direction. */
    public fun isRtlParagraph(text: String): Boolean {
        for (codePoint in text.codePoints().toArray()) {
            if (isRtlCodePoint(codePoint)) return true
            if (Character.isLetter(codePoint)) return false
        }
        return false
    }
}

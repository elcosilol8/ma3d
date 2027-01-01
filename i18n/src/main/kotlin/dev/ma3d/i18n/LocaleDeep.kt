package dev.ma3d.i18n

import kotlin.math.abs
import kotlin.math.floor

/*
 * Deep locale model: BCP-47 tags, fallback chains, language negotiation,
 * CLDR plural rules beyond the shipped en/es, list/unit/relative-time
 * formatting, collation and string-table files.
 *
 * Spanish (including es-AR) and English are the ship locales; the model
 * treats further locales as data so adding one is translation work, not
 * engine work (a11y/l10n first-class decision).
 */

/** Parsed BCP-47 tag subset: language[-script][-region]. */
public data class LocaleTag(
    public val language: String,
    public val script: String? = null,
    public val region: String? = null,
) {
    init {
        require(language.length in 2..3 && language.all { it.isLetter() }) {
            "language subtag must be 2-3 letters, was '$language'"
        }
    }

    public fun toTag(): String = listOfNotNull(language, script, region).joinToString("-")

    /** Fallback chain: es-AR -> es -> en (ship default last). */
    public fun fallbackChain(defaultLanguage: String = "en"): List<LocaleTag> {
        val chain = mutableListOf<LocaleTag>()
        chain.add(this)
        if (region != null && script != null) chain.add(LocaleTag(language, script))
        if (region != null || script != null) chain.add(LocaleTag(language))
        if (language != defaultLanguage) chain.add(LocaleTag(defaultLanguage))
        return chain.distinct()
    }

    /** Ship locale this tag resolves to, or null when unsupported. */
    public fun shipLocale(): Ma3dLocale? =
        when (language) {
            "en" -> Ma3dLocale.EN
            "es" -> Ma3dLocale.ES
            else -> null
        }

    /** Right-to-left languages Ma3d may ship; layout mirrors for these. */
    public val isRtl: Boolean get() = language in setOf("ar", "he", "fa", "ur")

    public companion object {
        public fun parse(tag: String): LocaleTag {
            val parts =
                tag
                    .trim()
                    .replace('_', '-')
                    .split('-')
                    .filter { it.isNotEmpty() }
            require(parts.isNotEmpty()) { "empty locale tag" }
            val language = parts[0].lowercase()
            var script: String? = null
            var region: String? = null
            for (part in parts.drop(1)) {
                when {
                    part.length == 4 && part.all { it.isLetter() } ->
                        script = part.lowercase().replaceFirstChar { it.uppercase() }
                    part.length == 2 && part.all { it.isLetter() } -> region = part.uppercase()
                    part.length == 3 && part.all { it.isDigit() } -> region = part
                    else -> throw IllegalArgumentException("unsupported locale subtag '$part' in '$tag'")
                }
            }
            return LocaleTag(language, script, region)
        }
    }
}

/** Accept-Language style negotiation against the locales a game ships. */
public object LocaleNegotiation {
    public data class Preference(
        public val tag: String,
        public val quality: Double,
    )

    /** Parses "es-AR,es;q=0.9,en;q=0.8" into ordered preferences. */
    public fun parseAcceptLanguage(header: String): List<Preference> =
        header
            .split(',')
            .mapNotNull { entry ->
                val pieces = entry.trim().split(';')
                val tag = pieces[0].trim()
                if (tag.isEmpty()) return@mapNotNull null
                var quality = 1.0
                for (piece in pieces.drop(1)) {
                    val trimmed = piece.trim()
                    if (trimmed.startsWith("q=")) {
                        quality = trimmed.removePrefix("q=").toDoubleOrNull() ?: 1.0
                    }
                }
                Preference(tag, quality.coerceIn(0.0, 1.0))
            }.sortedByDescending { it.quality }

    /**
     * Picks the best shipped locale for a preference list: exact tag, then
     * language match, then the default. Wildcard matches the default.
     */
    public fun negotiate(
        preferences: List<Preference>,
        available: List<String>,
        defaultTag: String = "en",
    ): String {
        val availableTags = available.map { LocaleTag.parse(it) }
        for (preference in preferences) {
            if (preference.quality <= 0.0) continue
            if (preference.tag == "*") return defaultTag
            val wanted =
                try {
                    LocaleTag.parse(preference.tag)
                } catch (e: IllegalArgumentException) {
                    continue
                }
            val exact = availableTags.firstOrNull { it.toTag() == wanted.toTag() }
            if (exact != null) return exact.toTag()
            val languageMatch = availableTags.firstOrNull { it.language == wanted.language }
            if (languageMatch != null) return languageMatch.toTag()
        }
        return defaultTag
    }

    /** Device locale list (Android LocaleList order) to shipped locale. */
    public fun fromDeviceLocales(
        deviceTags: List<String>,
        available: List<String>,
        defaultTag: String = "en",
    ): String =
        negotiate(
            deviceTags.mapIndexed { index, tag -> Preference(tag, 1.0 - index * 0.01) },
            available,
            defaultTag,
        )
}

/**
 * CLDR cardinal/ordinal plural rules for the languages Ma3d is likely to
 * ship, as pure functions of the CLDR operands (n = absolute value,
 * i = integer part, v = visible fraction digits). Rules follow the public
 * CLDR plural-rule definitions; the shipped en/es rules in [PluralRules]
 * agree with these.
 */
public object CldrPlurals {
    public fun cardinalCategory(
        languageTag: String,
        count: Double,
    ): PluralCategory {
        val language = LocaleTag.parse(languageTag).language
        val n = abs(count)
        val i = floor(n).toLong()
        val v = if (n == floor(n)) 0 else 1
        return when (language) {
            "ja", "zh", "ko", "id", "ms", "th", "vi" -> PluralCategory.OTHER
            "en", "de", "nl", "sv", "da", "nb", "fi" ->
                if (i == 1L && v == 0) PluralCategory.ONE else PluralCategory.OTHER
            "es", "it", "fr", "pt" -> romance(language, n, i, v)
            "tr" -> if (n == 1.0) PluralCategory.ONE else PluralCategory.OTHER
            "ru", "uk", "be" -> slavicEast(i, v)
            "pl" -> polish(i, v)
            "cs", "sk" -> czechSlovak(i, v)
            "ar" -> arabic(n, i, v)
            "he" -> hebrew(n, i, v)
            "ro" -> romanian(n, i, v)
            "lt" -> lithuanian(i, v)
            "ga" -> irish(n, i, v)
            else -> if (n == 1.0) PluralCategory.ONE else PluralCategory.OTHER
        }
    }

    private fun romance(
        language: String,
        n: Double,
        i: Long,
        v: Int,
    ): PluralCategory =
        when {
            language == "fr" || language == "pt" ->
                when {
                    i == 0L || i == 1L -> PluralCategory.ONE
                    v == 0 && i % 1_000_000L == 0L -> PluralCategory.MANY
                    else -> PluralCategory.OTHER
                }
            n == 1.0 -> PluralCategory.ONE
            v == 0 && i != 0L && i % 1_000_000L == 0L -> PluralCategory.MANY
            else -> PluralCategory.OTHER
        }

    private fun polish(
        i: Long,
        v: Int,
    ): PluralCategory =
        when {
            i == 1L && v == 0 -> PluralCategory.ONE
            v == 0 && i % 10 in 2..4 && i % 100 !in 12..14 -> PluralCategory.FEW
            v == 0 && i != 1L && (i % 10 in 0..1 || i % 10 in 5..9 || i % 100 in 12..14) ->
                PluralCategory.MANY
            else -> PluralCategory.OTHER
        }

    private fun czechSlovak(
        i: Long,
        v: Int,
    ): PluralCategory =
        when {
            i == 1L && v == 0 -> PluralCategory.ONE
            i in 2..4 && v == 0 -> PluralCategory.FEW
            v != 0 -> PluralCategory.MANY
            else -> PluralCategory.OTHER
        }

    private fun arabic(
        n: Double,
        i: Long,
        v: Int,
    ): PluralCategory =
        when {
            n == 0.0 -> PluralCategory.ZERO
            n == 1.0 -> PluralCategory.ONE
            n == 2.0 -> PluralCategory.TWO
            v == 0 && i % 100 in 3..10 -> PluralCategory.FEW
            v == 0 && i % 100 in 11..99 -> PluralCategory.MANY
            else -> PluralCategory.OTHER
        }

    private fun hebrew(
        n: Double,
        i: Long,
        v: Int,
    ): PluralCategory =
        when {
            i == 1L && v == 0 -> PluralCategory.ONE
            i == 2L && v == 0 -> PluralCategory.TWO
            v == 0 && n > 10 && i % 10 == 0L -> PluralCategory.MANY
            else -> PluralCategory.OTHER
        }

    private fun romanian(
        n: Double,
        i: Long,
        v: Int,
    ): PluralCategory =
        when {
            i == 1L && v == 0 -> PluralCategory.ONE
            v != 0 || n == 0.0 || i % 100 in 1..19 -> PluralCategory.FEW
            else -> PluralCategory.OTHER
        }

    private fun lithuanian(
        i: Long,
        v: Int,
    ): PluralCategory =
        when {
            v == 0 && i % 10 == 1L && i % 100 !in 11..19 -> PluralCategory.ONE
            v == 0 && i % 10 in 2..9 && i % 100 !in 11..19 -> PluralCategory.FEW
            v != 0 -> PluralCategory.MANY
            else -> PluralCategory.OTHER
        }

    private fun irish(
        n: Double,
        i: Long,
        v: Int,
    ): PluralCategory =
        when {
            n == 1.0 -> PluralCategory.ONE
            n == 2.0 -> PluralCategory.TWO
            v == 0 && i in 3..6 -> PluralCategory.FEW
            v == 0 && i in 7..10 -> PluralCategory.MANY
            else -> PluralCategory.OTHER
        }

    private fun slavicEast(
        i: Long,
        v: Int,
    ): PluralCategory =
        when {
            v == 0 && i % 10 == 1L && i % 100 != 11L -> PluralCategory.ONE
            v == 0 && i % 10 in 2..4 && i % 100 !in 12..14 -> PluralCategory.FEW
            v == 0 && (i % 10 == 0L || i % 10 in 5..9 || i % 100 in 11..14) -> PluralCategory.MANY
            else -> PluralCategory.OTHER
        }

    public fun ordinalCategory(
        languageTag: String,
        count: Double,
    ): PluralCategory {
        val language = LocaleTag.parse(languageTag).language
        val n = abs(count)
        val i = floor(n).toLong()
        return when (language) {
            "en" ->
                when {
                    i % 10 == 1L && i % 100 != 11L -> PluralCategory.ONE
                    i % 10 == 2L && i % 100 != 12L -> PluralCategory.TWO
                    i % 10 == 3L && i % 100 != 13L -> PluralCategory.FEW
                    else -> PluralCategory.OTHER
                }
            "fr" -> if (n == 1.0) PluralCategory.ONE else PluralCategory.OTHER
            "uk" ->
                if (i % 10 == 3L && i % 100 != 13L) PluralCategory.FEW else PluralCategory.OTHER
            else -> PluralCategory.OTHER
        }
    }

    /** Categories a complete translation for [languageTag] must provide. */
    public fun requiredCategories(languageTag: String): Set<PluralCategory> {
        val language = LocaleTag.parse(languageTag).language
        return when (language) {
            "ja", "zh", "ko", "id", "ms", "th", "vi" -> setOf(PluralCategory.OTHER)
            "ar" -> PluralCategory.entries.toSet()
            "ru", "uk", "be", "pl", "lt" ->
                setOf(PluralCategory.ONE, PluralCategory.FEW, PluralCategory.MANY, PluralCategory.OTHER)
            "cs", "sk", "ro" ->
                setOf(PluralCategory.ONE, PluralCategory.FEW, PluralCategory.MANY, PluralCategory.OTHER)
            "he", "ga" ->
                setOf(
                    PluralCategory.ONE,
                    PluralCategory.TWO,
                    PluralCategory.FEW,
                    PluralCategory.MANY,
                    PluralCategory.OTHER,
                ).let { if (language == "he") it - PluralCategory.FEW else it }
            "es", "it", "fr", "pt" ->
                setOf(PluralCategory.ONE, PluralCategory.MANY, PluralCategory.OTHER)
            else -> setOf(PluralCategory.ONE, PluralCategory.OTHER)
        }
    }
}

/** Localized list joining ("a, b and c" / "a, b y c"), conjunction and disjunction. */
public object ListFormatting {
    public fun join(
        items: List<String>,
        languageTag: String,
        disjunction: Boolean = false,
    ): String {
        if (items.isEmpty()) return ""
        if (items.size == 1) return items[0]
        val language = LocaleTag.parse(languageTag).language
        val conjunction = conjunctionFor(language, disjunction)
        // Spanish "y" becomes "e" before i-/hi- sounds; "o" becomes "u" before o-/ho-.
        val last = items.last()
        val adjusted =
            if (language == "es" && !disjunction && (last.startsWith("i") || last.startsWith("hi"))) {
                "e"
            } else if (language == "es" && disjunction && (last.startsWith("o") || last.startsWith("ho"))) {
                "u"
            } else {
                conjunction
            }
        val head = items.dropLast(1).joinToString(", ")
        val oxford = if (language == "en" && items.size > 2) "," else ""
        return "$head$oxford $adjusted $last"
    }

    private val conjunctions: Map<String, Pair<String, String>> =
        mapOf(
            "es" to ("y" to "o"),
            "pt" to ("e" to "ou"),
            "fr" to ("et" to "ou"),
            "de" to ("und" to "oder"),
            "it" to ("e" to "o"),
        )

    private fun conjunctionFor(
        language: String,
        disjunction: Boolean,
    ): String {
        val pair = conjunctions[language] ?: ("and" to "or")
        return if (disjunction) pair.second else pair.first
    }
}

/** Unit conversion + localized unit names for HUD/settings (metric first, imperial optional). */
public object UnitFormatting {
    public enum class LengthUnit { METER, KILOMETER, FOOT, MILE }

    public fun length(
        meters: Double,
        languageTag: String,
        imperial: Boolean = false,
    ): String {
        val language = LocaleTag.parse(languageTag).language
        return if (imperial) {
            val feet = meters * 3.28084
            if (feet >= 5280) {
                val miles = feet / 5280
                LocaleNumbers.format(miles, languageTag, 1) + if (language == "es") " mi" else " mi"
            } else {
                LocaleNumbers.integer(feet.toLong(), languageTag) + " ft"
            }
        } else {
            if (abs(meters) >= 1000) {
                LocaleNumbers.format(meters / 1000, languageTag, 1) + " km"
            } else {
                LocaleNumbers.integer(meters.toLong(), languageTag) + " m"
            }
        }
    }

    public fun temperature(
        celsius: Double,
        languageTag: String,
        fahrenheit: Boolean = false,
    ): String =
        if (fahrenheit) {
            LocaleNumbers.integer((celsius * 9 / 5 + 32).toLong(), languageTag) + " °F"
        } else {
            LocaleNumbers.integer(celsius.toLong(), languageTag) + " °C"
        }

    public fun speed(
        metersPerSecond: Double,
        languageTag: String,
        imperial: Boolean = false,
    ): String =
        if (imperial) {
            LocaleNumbers.integer((metersPerSecond * 2.23694).toLong(), languageTag) + " mph"
        } else {
            LocaleNumbers.integer((metersPerSecond * 3.6).toLong(), languageTag) + " km/h"
        }

    /** File size with localized decimal separator, binary units. */
    public fun fileSize(
        bytes: Long,
        languageTag: String,
    ): String {
        val units = listOf("B", "KiB", "MiB", "GiB", "TiB")
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024
            unit++
        }
        val formatted =
            if (unit == 0) {
                LocaleNumbers.integer(bytes, languageTag)
            } else {
                LocaleNumbers.format(value, languageTag, 1)
            }
        return "$formatted ${units[unit]}"
    }
}

/** Relative time ("hace 5 minutos" / "5 minutes ago") with real plural forms. */
public object RelativeTime {
    private data class Bucket(
        val limitSeconds: Long,
        val divisor: Long,
        val enOne: String,
        val enOther: String,
        val esOne: String,
        val esOther: String,
    )

    private val buckets =
        listOf(
            Bucket(60, 1, "second", "seconds", "segundo", "segundos"),
            Bucket(3600, 60, "minute", "minutes", "minuto", "minutos"),
            Bucket(86_400, 3600, "hour", "hours", "hora", "horas"),
            Bucket(2_592_000, 86_400, "day", "days", "día", "días"),
            Bucket(31_536_000, 2_592_000, "month", "months", "mes", "meses"),
            Bucket(Long.MAX_VALUE, 31_536_000, "year", "years", "año", "años"),
        )

    /** [secondsAgo] negative means future ("in 5 minutes" / "en 5 minutos"). */
    public fun format(
        secondsAgo: Long,
        languageTag: String,
    ): String {
        val language = LocaleTag.parse(languageTag).language
        val future = secondsAgo < 0
        val magnitude = abs(secondsAgo)
        if (magnitude < 5) {
            return if (language == "es") "ahora mismo" else "just now"
        }
        val bucket = buckets.first { magnitude < it.limitSeconds }
        val count = maxOf(1L, magnitude / bucket.divisor)
        val category = CldrPlurals.cardinalCategory(languageTag, count.toDouble())
        val unit =
            if (language == "es") {
                if (category == PluralCategory.ONE) bucket.esOne else bucket.esOther
            } else {
                if (category == PluralCategory.ONE) bucket.enOne else bucket.enOther
            }
        val number = LocaleNumbers.integer(count, languageTag)
        return when {
            language == "es" && future -> "en $number $unit"
            language == "es" -> "hace $number $unit"
            future -> "in $number $unit"
            else -> "$number $unit ago"
        }
    }
}

/** Accent-insensitive collation keys for sorted lists (inventories, credits). */
public object Collation {
    /**
     * Sort key: lowercased, accents stripped. Spanish treats ñ as its own
     * letter after n; with [spanishEnye] it sorts after all n* words.
     */
    public fun sortKey(
        text: String,
        spanishEnye: Boolean = false,
    ): String {
        val normalized = java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD)
        val out = StringBuilder()
        var i = 0
        while (i < normalized.length) {
            val char = normalized[i]
            when {
                char == 'n' && spanishEnye && i + 1 < normalized.length && normalized[i + 1] == '̃' -> {
                    out.append("n~")
                    i += 2
                }
                Character.getType(char) == Character.NON_SPACING_MARK.toInt() -> i++
                else -> {
                    out.append(char)
                    i++
                }
            }
        }
        return out.toString()
    }

    public fun sorted(
        items: List<String>,
        languageTag: String,
    ): List<String> {
        val spanish = LocaleTag.parse(languageTag).language == "es"
        return items.sortedWith(compareBy({ sortKey(it, spanish) }, { it }))
    }

    /** Search matching: "camion" finds "camión", case-insensitively. */
    public fun matches(
        haystack: String,
        needle: String,
    ): Boolean = sortKey(haystack).contains(sortKey(needle))
}

/**
 * String-table file format: one `key = value` per line, `#` comments,
 * `\n`/`\\` escapes. Translators edit these; validation runs in CI.
 */
public object StringTableCodec {
    public fun encode(table: Map<String, String>): String {
        val out = StringBuilder()
        for ((key, value) in table.entries.sortedBy { it.key }) {
            out
                .append(key)
                .append(" = ")
                .append(escape(value))
                .append('\n')
        }
        return out.toString()
    }

    public fun decode(text: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((index, raw) in text.split('\n').withIndex()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            val eq = line.indexOf('=')
            require(eq > 0) { "line ${index + 1}: expected 'key = value'" }
            val key = line.substring(0, eq).trim()
            val value = unescape(line.substring(eq + 1).trim())
            require(key !in result) { "line ${index + 1}: duplicate key '$key'" }
            result[key] = value
        }
        return result
    }

    private fun escape(value: String): String = value.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")

    private fun unescape(value: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < value.length) {
            if (value[i] == '\\' && i + 1 < value.length) {
                when (value[i + 1]) {
                    'n' -> out.append('\n')
                    't' -> out.append('\t')
                    else -> out.append(value[i + 1])
                }
                i += 2
            } else {
                out.append(value[i])
                i++
            }
        }
        return out.toString()
    }
}

/** Per-locale translation health report for CI and the Studio panel. */
public data class LocaleCoverageReport(
    public val languageTag: String,
    public val totalKeys: Int,
    public val translatedKeys: Int,
    public val missingKeys: List<String>,
    public val extraKeys: List<String>,
    public val placeholderMismatches: List<String>,
    public val incompletePlurals: List<String>,
    public val unparsablePatterns: List<String>,
) {
    public val coverageFraction: Double
        get() = if (totalKeys == 0) 1.0 else translatedKeys.toDouble() / totalKeys

    public val isShipReady: Boolean
        get() =
            missingKeys.isEmpty() &&
                placeholderMismatches.isEmpty() &&
                incompletePlurals.isEmpty() &&
                unparsablePatterns.isEmpty()
}

public object LocaleCoverage {
    /**
     * Compares [target] against the English [reference]: missing/extra
     * keys, argument mismatches in message patterns, plural forms the
     * target language requires but the translation lacks, broken patterns.
     */
    public fun report(
        reference: Map<String, String>,
        target: Map<String, String>,
        languageTag: String,
    ): LocaleCoverageReport {
        val missing = (reference.keys - target.keys).sorted()
        val extra = (target.keys - reference.keys).sorted()
        val mismatches = mutableListOf<String>()
        val incomplete = mutableListOf<String>()
        val unparsable = mutableListOf<String>()
        val required = CldrPlurals.requiredCategories(languageTag)
        for ((key, referenceText) in reference) {
            val targetText = target[key] ?: continue
            val referencePattern = tryParse(referenceText)
            val targetPattern = tryParse(targetText)
            if (targetPattern == null && (targetText.contains('{') || targetText.contains('}'))) {
                unparsable.add(key)
                continue
            }
            if (referencePattern != null && targetPattern != null) {
                if (referencePattern.argumentNames() != targetPattern.argumentNames()) {
                    mismatches.add(key)
                }
                val used = targetPattern.pluralCategoriesUsed()
                if (used.isNotEmpty() && !used.containsAll(required)) {
                    incomplete.add(key)
                }
            }
        }
        return LocaleCoverageReport(
            languageTag = languageTag,
            totalKeys = reference.size,
            translatedKeys = reference.keys.count { it in target },
            missingKeys = missing,
            extraKeys = extra,
            placeholderMismatches = mismatches.sorted(),
            incompletePlurals = incomplete.sorted(),
            unparsablePatterns = unparsable.sorted(),
        )
    }

    private fun tryParse(text: String): MessagePattern? =
        try {
            MessagePattern.parse(text)
        } catch (e: IllegalArgumentException) {
            null
        }
}

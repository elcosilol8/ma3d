package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import java.text.BreakIterator
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

/*
 * Calendar arithmetic beyond [RotDateTime] (ISO weeks, business days,
 * computus, fixed-offset instants, ISO-8601 durations) and Unicode text
 * handling (grapheme clusters, display width, normalisation, case folding).
 *
 * Time zones are fixed UTC offsets only: there is no tz database in the
 * sandbox, so named zones and DST rules are deliberately out of scope and
 * offsets are explicit values the host supplies. Display width follows the
 * usual wcwidth conventions (East Asian wide/fullwidth = 2, combining marks
 * and control characters = 0); emoji sequences count per code point, which
 * is an approximation terminals also disagree on.
 */

/** A civil date/time pinned to a fixed UTC offset, e.g. `2026-12-30T22:34:00-03:00`. */
public data class RotOffsetDateTime(
    public val local: RotDateTime,
    public val offsetMinutes: Int,
) {
    init {
        require(offsetMinutes in -14 * 60..14 * 60) { "UTC offset out of range" }
    }

    /** Seconds since the Unix epoch (UTC). */
    public fun epochSeconds(): Long = local.epochSeconds() - offsetMinutes * 60L

    /** The same instant viewed from another fixed offset. */
    public fun withOffset(newOffsetMinutes: Int): RotOffsetDateTime = fromEpochSeconds(epochSeconds(), newOffsetMinutes)

    public fun plusSeconds(seconds: Long): RotOffsetDateTime = fromEpochSeconds(epochSeconds() + seconds, offsetMinutes)

    override fun toString(): String {
        val sign = if (offsetMinutes < 0) "-" else "+"
        val magnitude = abs(offsetMinutes)
        return "%s%s%02d:%02d".format(local.toString(), sign, magnitude / 60, magnitude % 60)
    }

    public companion object {
        public fun fromEpochSeconds(
            epochSeconds: Long,
            offsetMinutes: Int,
        ): RotOffsetDateTime =
            RotOffsetDateTime(
                RotDateTime.fromEpochSeconds(epochSeconds + offsetMinutes * 60L),
                offsetMinutes,
            )

        /**
         * Parses ISO-8601 `yyyy-MM-ddTHH:mm[:ss[.fraction]]` followed by `Z`,
         * `±HH:MM`, `±HHMM` or `±HH`. A missing offset means UTC. Fractional
         * seconds are truncated (the civil type has second resolution).
         */
        public fun parse(text: String): RotOffsetDateTime? {
            val trimmed = text.trim()
            val match =
                OFFSET_REGEX.matchEntire(trimmed) ?: return null
            val groups = match.groupValues
            val local =
                try {
                    RotDateTime(
                        groups[1].toInt(),
                        groups[2].toInt(),
                        groups[3].toInt(),
                        groups[4].toInt(),
                        groups[5].toInt(),
                        groups[6].toIntOrNull() ?: 0,
                    )
                } catch (invalid: IllegalArgumentException) {
                    return null
                }
            val offsetText = groups[8]
            val offsetMinutes =
                when {
                    offsetText.isEmpty() || offsetText == "Z" || offsetText == "z" -> 0
                    else -> {
                        val sign = if (offsetText.startsWith("-")) -1 else 1
                        val digits = offsetText.substring(1).replace(":", "")
                        val hours = digits.substring(0, 2).toIntOrNull() ?: return null
                        val minutes = if (digits.length > 2) digits.substring(2).toIntOrNull() ?: return null else 0
                        if (hours > 14 || minutes > 59) return null
                        sign * (hours * 60 + minutes)
                    }
                }
            return RotOffsetDateTime(local, offsetMinutes)
        }

        private val OFFSET_REGEX: Regex =
            Regex(
                """(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})(?::(\d{2})(\.\d+)?)?""" +
                    """(Z|z|[+-]\d{2}(?::?\d{2})?)?""",
            )
    }
}

/** ISO week date: [weekYear] may differ from the calendar year near January. */
public data class RotIsoWeekDate(
    public val weekYear: Int,
    public val week: Int,
    public val dayOfWeek: Int,
) {
    init {
        require(week in 1..53) { "ISO week out of range" }
        require(dayOfWeek in 1..7) { "ISO day of week out of range (1=Monday)" }
    }

    override fun toString(): String = "%04d-W%02d-%d".format(weekYear, week, dayOfWeek)
}

public object RotCalendar {
    /** ISO-8601 week date of a civil date. */
    public fun isoWeekDate(date: RotDateTime): RotIsoWeekDate {
        val thursday = date.plusDays((3 - date.dayOfWeek()).toLong())
        val weekYear = thursday.year
        val firstThursday = firstThursdayOfYear(weekYear)
        val week = ((thursday.epochDays() - firstThursday.epochDays()) / 7 + 1).toInt()
        return RotIsoWeekDate(weekYear, week, date.dayOfWeek() + 1)
    }

    private fun firstThursdayOfYear(year: Int): RotDateTime {
        val january4 = RotDateTime(year, 1, 4)
        return january4.plusDays((3 - january4.dayOfWeek()).toLong())
    }

    /** Number of ISO weeks in [weekYear] (52 or 53). */
    public fun isoWeeksInYear(weekYear: Int): Int = isoWeekDate(RotDateTime(weekYear, 12, 28)).week

    /** Civil date of an ISO week date; validates the week exists in its year. */
    public fun fromIsoWeekDate(weekDate: RotIsoWeekDate): RotDateTime {
        require(weekDate.week <= isoWeeksInYear(weekDate.weekYear)) {
            "Year ${weekDate.weekYear} has no ISO week ${weekDate.week}"
        }
        val firstThursday = firstThursdayOfYear(weekDate.weekYear)
        val monday = firstThursday.plusDays(-3)
        return monday.plusDays(((weekDate.week - 1) * 7 + (weekDate.dayOfWeek - 1)).toLong())
    }

    public fun isWeekend(date: RotDateTime): Boolean = date.dayOfWeek() >= 5

    /** Adds [days] business days (Mon-Fri, skipping [holidays] by date string). */
    public fun addBusinessDays(
        date: RotDateTime,
        days: Int,
        holidays: Set<String> = emptySet(),
    ): RotDateTime {
        if (days == 0) return date
        val step = if (days > 0) 1L else -1L
        var remaining = abs(days)
        var current = date
        while (remaining > 0) {
            current = current.plusDays(step)
            if (!isWeekend(current) && current.toDateString() !in holidays) remaining--
        }
        return current
    }

    /** Business days in `(from, to]`; negative when [to] is before [from]. */
    public fun businessDaysBetween(
        from: RotDateTime,
        to: RotDateTime,
        holidays: Set<String> = emptySet(),
    ): Int {
        val span = to.epochDays() - from.epochDays()
        if (span == 0L) return 0
        val step = if (span > 0) 1L else -1L
        var count = 0
        var current = from
        repeat(abs(span).toInt()) {
            current = current.plusDays(step)
            if (!isWeekend(current) && current.toDateString() !in holidays) count++
        }
        return if (span > 0) count else -count
    }

    /** The [n]-th [dayOfWeek] (0=Monday) of a month; negative [n] counts from the end. */
    public fun nthWeekdayOfMonth(
        year: Int,
        month: Int,
        dayOfWeek: Int,
        n: Int,
    ): RotDateTime {
        require(dayOfWeek in 0..6) { "dayOfWeek must be 0 (Monday) .. 6 (Sunday)" }
        require(n != 0 && n in -5..5) { "n must be in -5..-1 or 1..5" }
        val first = RotDateTime(year, month, 1)
        val firstOccurrence = first.plusDays(Math.floorMod(dayOfWeek - first.dayOfWeek(), 7).toLong())
        val result =
            if (n > 0) {
                firstOccurrence.plusDays((n - 1) * 7L)
            } else {
                val lastDay = RotDateTime(year, month, RotDateTime.daysInMonth(year, month))
                val lastOccurrence = lastDay.plusDays(-Math.floorMod(lastDay.dayOfWeek() - dayOfWeek, 7).toLong())
                lastOccurrence.plusDays((n + 1) * 7L)
            }
        require(result.month == month && result.year == year) {
            "Month $year-$month has no occurrence $n of weekday $dayOfWeek"
        }
        return result
    }

    /** Western (Gregorian) Easter Sunday of [year], via the Anonymous computus. */
    public fun easterSunday(year: Int): RotDateTime {
        val a = year % 19
        val b = year / 100
        val c = year % 100
        val d = b / 4
        val e = b % 4
        val f = (b + 8) / 25
        val g = (b - f + 1) / 3
        val h = (19 * a + b - d - g + 15) % 30
        val i = c / 4
        val k = c % 4
        val l = (32 + 2 * e + 2 * i - h - k) % 7
        val m = (a + 11 * h + 22 * l) / 451
        val month = (h + l - 7 * m + 114) / 31
        val day = ((h + l - 7 * m + 114) % 31) + 1
        return RotDateTime(year, month, day)
    }

    /** Whole years between a birth date and [on] (age on that day). */
    public fun ageOn(
        birth: RotDateTime,
        on: RotDateTime,
    ): Int {
        var age = on.year - birth.year
        val birthdayPassed =
            on.month > birth.month ||
                (on.month == birth.month && on.day >= birth.day)
        if (!birthdayPassed) age--
        return age
    }

    public fun quarter(date: RotDateTime): Int = (date.month - 1) / 3 + 1

    public fun startOfQuarter(date: RotDateTime): RotDateTime = RotDateTime(date.year, (quarter(date) - 1) * 3 + 1, 1)

    public fun endOfMonth(date: RotDateTime): RotDateTime =
        RotDateTime(date.year, date.month, RotDateTime.daysInMonth(date.year, date.month))

    /**
     * Approximate moon phase in `[0, 1)`: 0 = new, 0.5 = full. Uses the mean
     * synodic month from the 2000-01-06 new moon; good to about a day, which
     * is all a game sky or a calendar widget needs.
     */
    public fun moonPhase(date: RotDateTime): Double {
        val knownNewMoonEpochDays = RotDateTime(2000, 1, 6).epochDays()
        val age = (date.epochDays() - knownNewMoonEpochDays).toDouble()
        val phase = age / 29.530588853
        return phase - floor(phase)
    }

    public fun moonPhaseName(date: RotDateTime): String =
        when (val phase = moonPhase(date)) {
            in 0.0..0.03, in 0.97..1.0 -> "new"
            in 0.03..0.22 -> "waxing crescent"
            in 0.22..0.28 -> "first quarter"
            in 0.28..0.47 -> "waxing gibbous"
            in 0.47..0.53 -> "full"
            in 0.53..0.72 -> "waning gibbous"
            in 0.72..0.78 -> "last quarter"
            else -> "waning crescent"
        }
}

/** ISO-8601 duration parsing/formatting over total seconds. */
public object RotIsoDuration {
    /**
     * Parses `PnYnMnDTnHnMnS`, `PnW`, and sign prefixes. Years count as 365
     * days and months as 30 days (the civil calendar has no fixed length for
     * them); the result is total seconds as a Double. Null on bad input.
     */
    public fun parseSeconds(text: String): Double? {
        val match = DURATION_REGEX.matchEntire(text.trim()) ?: return null
        val groups = match.groupValues
        if (groups.drop(2).all { it.isEmpty() }) return null

        fun part(index: Int): Double = groups[index].toDoubleOrNull() ?: 0.0
        val days = part(2) * 365 + part(3) * 30 + part(4) * 7 + part(5)
        val seconds = days * 86400 + part(6) * 3600 + part(7) * 60 + part(8)
        return if (groups[1] == "-") -seconds else seconds
    }

    /** Formats seconds as an ISO-8601 duration using days as the largest unit. */
    public fun formatSeconds(totalSeconds: Double): String {
        if (totalSeconds == 0.0) return "PT0S"
        val sign = if (totalSeconds < 0) "-" else ""
        var remaining = abs(totalSeconds)
        val days = (remaining / 86400).toLong()
        remaining -= days * 86400
        val hours = (remaining / 3600).toLong()
        remaining -= hours * 3600
        val minutes = (remaining / 60).toLong()
        remaining -= minutes * 60
        val out = StringBuilder(sign).append('P')
        if (days > 0) out.append(days).append('D')
        val timeParts = StringBuilder()
        if (hours > 0) timeParts.append(hours).append('H')
        if (minutes > 0) timeParts.append(minutes).append('M')
        if (remaining > 0 || timeParts.isEmpty() && days == 0L) {
            val secondsText =
                if (remaining == remaining.toLong().toDouble()) {
                    remaining.toLong().toString()
                } else {
                    remaining.toString()
                }
            timeParts.append(secondsText).append('S')
        }
        if (timeParts.isNotEmpty()) out.append('T').append(timeParts)
        return out.toString()
    }

    /** Human relative label: "in 3 days", "2 hours ago", "just now". */
    public fun humanizeRelative(deltaSeconds: Double): String {
        val magnitude = abs(deltaSeconds)
        if (magnitude < 45) return "just now"
        val (value, unit) =
            when {
                magnitude < 90 -> 1L to "minute"
                magnitude < 3600 -> (magnitude / 60).toLong() to "minute"
                magnitude < 5400 -> 1L to "hour"
                magnitude < 86400 -> (magnitude / 3600).toLong() to "hour"
                magnitude < 172800 -> 1L to "day"
                magnitude < 2592000 -> (magnitude / 86400).toLong() to "day"
                magnitude < 31536000 -> (magnitude / 2592000).toLong() to "month"
                else -> (magnitude / 31536000).toLong() to "year"
            }
        val label = "$value $unit" + if (value == 1L) "" else "s"
        return if (deltaSeconds > 0) "in $label" else "$label ago"
    }

    private val DURATION_REGEX: Regex =
        Regex(
            """([+-])?P(?:(\d+(?:\.\d+)?)Y)?(?:(\d+(?:\.\d+)?)M)?""" +
                """(?:(\d+(?:\.\d+)?)W)?(?:(\d+(?:\.\d+)?)D)?""" +
                """(?:T(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?)?""",
        )
}

public object RotUnicode {
    /** Grapheme clusters as a user perceives characters (flags, accents, emoji). */
    public fun graphemes(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(text)
        val out = mutableListOf<String>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            out += text.substring(start, end)
            start = end
            end = iterator.next()
        }
        return out
    }

    public fun graphemeCount(text: String): Int = graphemes(text).size

    /** Unicode code points of [text] (surrogate pairs become one value). */
    public fun codePoints(text: String): List<Int> {
        val out = mutableListOf<Int>()
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            out += codePoint
            index += Character.charCount(codePoint)
        }
        return out
    }

    public fun fromCodePoints(codePoints: List<Int>): String =
        buildString {
            for (codePoint in codePoints) {
                require(codePoint in 0..0x10FFFF) { "Code point out of range: $codePoint" }
                append(Character.toChars(codePoint))
            }
        }

    /** Terminal display width: wide/fullwidth 2, combining/control 0, else 1. */
    public fun displayWidth(text: String): Int = codePoints(text).sumOf { codePointWidth(it) }

    public fun codePointWidth(codePoint: Int): Int =
        when {
            codePoint == 0 -> 0
            codePoint < 32 || codePoint in 0x7F..0x9F -> 0
            codePoint in COMBINING_RANGES -> 0
            codePoint in WIDE_RANGES -> 2
            else -> 1
        }

    /** Truncates to at most [maxWidth] columns, appending [ellipsis] if cut. */
    public fun truncateToWidth(
        text: String,
        maxWidth: Int,
        ellipsis: String = "…",
    ): String {
        require(maxWidth >= 0) { "maxWidth must not be negative" }
        if (displayWidth(text) <= maxWidth) return text
        val budget = maxWidth - displayWidth(ellipsis)
        if (budget < 0) return ellipsis.take(maxWidth)
        val out = StringBuilder()
        var width = 0
        for (cluster in graphemes(text)) {
            val clusterWidth = displayWidth(cluster)
            if (width + clusterWidth > budget) break
            out.append(cluster)
            width += clusterWidth
        }
        return out.toString() + ellipsis
    }

    /** Pads with spaces to [width] display columns (right pad by default). */
    public fun padToWidth(
        text: String,
        width: Int,
        alignRight: Boolean = false,
    ): String {
        val missing = width - displayWidth(text)
        if (missing <= 0) return text
        val padding = " ".repeat(missing)
        return if (alignRight) padding + text else text + padding
    }

    public enum class NormalizationForm {
        NFC,
        NFD,
        NFKC,
        NFKD,
    }

    public fun normalize(
        text: String,
        form: NormalizationForm = NormalizationForm.NFC,
    ): String =
        Normalizer.normalize(
            text,
            when (form) {
                NormalizationForm.NFC -> Normalizer.Form.NFC
                NormalizationForm.NFD -> Normalizer.Form.NFD
                NormalizationForm.NFKC -> Normalizer.Form.NFKC
                NormalizationForm.NFKD -> Normalizer.Form.NFKD
            },
        )

    public fun isNormalized(
        text: String,
        form: NormalizationForm = NormalizationForm.NFC,
    ): Boolean = normalize(text, form) == text

    /** Removes diacritics: `ñ` -> `n`, `é` -> `e`. Base letters are kept. */
    public fun stripDiacritics(text: String): String {
        val decomposed = normalize(text, NormalizationForm.NFD)
        val out = StringBuilder()
        var index = 0
        while (index < decomposed.length) {
            val codePoint = decomposed.codePointAt(index)
            val type = Character.getType(codePoint)
            if (type != Character.NON_SPACING_MARK.toInt() &&
                type != Character.COMBINING_SPACING_MARK.toInt() &&
                type != Character.ENCLOSING_MARK.toInt()
            ) {
                out.append(Character.toChars(codePoint))
            }
            index += Character.charCount(codePoint)
        }
        return normalize(out.toString(), NormalizationForm.NFC)
    }

    /** Full case folding for caseless matching: `ß` -> `ss`, `İ` -> `i̇`. */
    public fun caseFold(text: String): String =
        buildString {
            for (char in text) {
                when (char) {
                    'ß', 'ẞ' -> append("ss")
                    'ﬀ' -> append("ff")
                    'ﬁ' -> append("fi")
                    'ﬂ' -> append("fl")
                    'ﬃ' -> append("ffi")
                    'ﬄ' -> append("ffl")
                    'ﬅ', 'ﬆ' -> append("st")
                    else -> append(char.lowercaseChar())
                }
            }
        }

    /** Search/sort key: case-folded, diacritic-free, whitespace-collapsed. */
    public fun sortKey(text: String): String = stripDiacritics(caseFold(text)).trim().replace(Regex("\\s+"), " ")

    /** Removes bidi override/isolate controls that can spoof displayed text. */
    public fun stripBidiControls(text: String): String =
        text.filter { char ->
            char.code !in 0x202A..0x202E &&
                char.code !in 0x2066..0x2069 &&
                char.code != 0x200E &&
                char.code != 0x200F &&
                char.code != 0xFEFF
        }

    public fun containsRtl(text: String): Boolean =
        codePoints(text).any { codePoint ->
            codePoint in 0x0590..0x05FF ||
                codePoint in 0x0600..0x06FF ||
                codePoint in 0x0750..0x077F ||
                codePoint in 0x08A0..0x08FF ||
                codePoint in 0xFB50..0xFDFF ||
                codePoint in 0xFE70..0xFEFF
        }

    /**
     * Word-wraps to [width] display columns. Words longer than the width are
     * hard-split at grapheme boundaries; existing newlines are preserved.
     */
    public fun wrapByWidth(
        text: String,
        width: Int,
    ): String {
        require(width >= 1) { "width must be positive" }
        val lines = mutableListOf<String>()
        for (paragraph in text.split('\n')) {
            if (paragraph.isEmpty()) {
                lines += ""
                continue
            }
            var current = StringBuilder()
            var currentWidth = 0

            fun flush() {
                lines += current.toString()
                current = StringBuilder()
                currentWidth = 0
            }
            for (word in paragraph.split(' ')) {
                var remaining = word
                while (displayWidth(remaining) > width) {
                    val room = width - currentWidth - if (currentWidth > 0) 1 else 0
                    if (room <= 0) {
                        flush()
                        continue
                    }
                    val piece = takeWidth(remaining, room)
                    if (currentWidth > 0) current.append(' ')
                    current.append(piece)
                    flush()
                    remaining = remaining.substring(piece.length)
                }
                val wordWidth = displayWidth(remaining)
                val needed = wordWidth + if (currentWidth > 0) 1 else 0
                if (currentWidth + needed > width && currentWidth > 0) flush()
                if (currentWidth > 0) {
                    current.append(' ')
                    currentWidth++
                }
                current.append(remaining)
                currentWidth += wordWidth
            }
            flush()
        }
        return lines.joinToString("\n")
    }

    private fun takeWidth(
        text: String,
        maxWidth: Int,
    ): String {
        val out = StringBuilder()
        var width = 0
        for (cluster in graphemes(text)) {
            val clusterWidth = displayWidth(cluster)
            if (width + clusterWidth > maxWidth) break
            out.append(cluster)
            width += clusterWidth
        }
        return if (out.isEmpty() && text.isNotEmpty()) graphemes(text).first() else out.toString()
    }

    private val COMBINING_RANGES: List<IntRange> =
        listOf(
            0x0300..0x036F,
            0x0483..0x0489,
            0x0591..0x05BD,
            0x0610..0x061A,
            0x064B..0x065F,
            0x0670..0x0670,
            0x06D6..0x06DC,
            0x0E31..0x0E3A,
            0x0E47..0x0E4E,
            0x1AB0..0x1AFF,
            0x1DC0..0x1DFF,
            0x20D0..0x20FF,
            0xFE00..0xFE0F,
            0xFE20..0xFE2F,
            0x200B..0x200F,
            0xFEFF..0xFEFF,
        )

    private val WIDE_RANGES: List<IntRange> =
        listOf(
            0x1100..0x115F,
            0x2329..0x232A,
            0x2E80..0x303E,
            0x3040..0xA4CF,
            0xAC00..0xD7A3,
            0xF900..0xFAFF,
            0xFE10..0xFE19,
            0xFE30..0xFE6F,
            0xFF00..0xFF60,
            0xFFE0..0xFFE6,
            0x1F300..0x1F64F,
            0x1F900..0x1F9FF,
            0x20000..0x3FFFD,
        )

    private operator fun List<IntRange>.contains(codePoint: Int): Boolean = any { codePoint in it }
}

internal fun registerTimeTextLib(registry: HostRegistry): List<HostFunctionDoc> {
    val docs = mutableListOf<HostFunctionDoc>()

    fun register(
        name: String,
        params: List<HostParameter>,
        returnType: String,
        category: String,
        summary: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(HostSignature(name, params, returnType)) { args -> body(args) }
        docs +=
            HostFunctionDoc(
                name,
                category,
                summary,
                "$name(${params.joinToString(", ") { "${it.name}: ${it.typeName}" }}) -> $returnType",
            )
    }

    fun text(
        args: List<RotValue>,
        index: Int,
    ): String = (args[index] as RotValue.StringValue).value

    fun date(
        args: List<RotValue>,
        index: Int,
    ): RotDateTime =
        RotDateTime.parse(text(args, index))
            ?: throw IllegalArgumentException("Invalid date '${text(args, index)}'")
    register(
        "isoWeek",
        listOf(HostParameter("date", "String")),
        "String",
        "time",
        "ISO week date of a date",
    ) { args -> RotValue.StringValue(RotCalendar.isoWeekDate(date(args, 0)).toString()) }
    register(
        "addBusinessDays",
        listOf(HostParameter("date", "String"), HostParameter("days", "Int")),
        "String",
        "time",
        "Add business days to a date",
    ) { args ->
        val days = (args[1] as RotValue.IntValue).value.toInt()
        RotValue.StringValue(RotCalendar.addBusinessDays(date(args, 0), days).toDateString())
    }
    register(
        "parseInstant",
        listOf(HostParameter("text", "String")),
        "Int",
        "time",
        "ISO-8601 instant with offset to epoch seconds",
    ) { args ->
        val parsed =
            RotOffsetDateTime.parse(text(args, 0))
                ?: throw IllegalArgumentException("Invalid instant '${text(args, 0)}'")
        RotValue.IntValue(parsed.epochSeconds())
    }
    register(
        "formatInstant",
        listOf(HostParameter("epochSeconds", "Int"), HostParameter("offsetMinutes", "Int")),
        "String",
        "time",
        "Epoch seconds at a fixed UTC offset as ISO-8601",
    ) { args ->
        val epoch = (args[0] as RotValue.IntValue).value
        val offset = (args[1] as RotValue.IntValue).value.toInt()
        RotValue.StringValue(RotOffsetDateTime.fromEpochSeconds(epoch, offset).toString())
    }
    register(
        "durationParse",
        listOf(HostParameter("text", "String")),
        "Float",
        "time",
        "ISO-8601 duration to seconds",
    ) { args ->
        val seconds =
            RotIsoDuration.parseSeconds(text(args, 0))
                ?: throw IllegalArgumentException("Invalid duration '${text(args, 0)}'")
        RotValue.FloatValue(seconds)
    }
    register(
        "durationFormat",
        listOf(HostParameter("seconds", "Float")),
        "String",
        "time",
        "Seconds as an ISO-8601 duration",
    ) { args ->
        RotValue.StringValue(RotIsoDuration.formatSeconds((args[0] as RotValue.FloatValue).value))
    }
    register(
        "graphemeCount",
        listOf(HostParameter("text", "String")),
        "Int",
        "string",
        "Count user-perceived characters",
    ) { args -> RotValue.IntValue(RotUnicode.graphemeCount(text(args, 0)).toLong()) }
    register(
        "displayWidth",
        listOf(HostParameter("text", "String")),
        "Int",
        "string",
        "Terminal display width",
    ) { args -> RotValue.IntValue(RotUnicode.displayWidth(text(args, 0)).toLong()) }
    register(
        "stripAccents",
        listOf(HostParameter("text", "String")),
        "String",
        "string",
        "Remove diacritics",
    ) { args -> RotValue.StringValue(RotUnicode.stripDiacritics(text(args, 0))) }
    register(
        "normalizeText",
        listOf(HostParameter("text", "String")),
        "String",
        "string",
        "NFC-normalize text",
    ) { args -> RotValue.StringValue(RotUnicode.normalize(text(args, 0))) }
    return docs
}

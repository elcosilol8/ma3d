package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostResult
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class TimeTextLibTest {
    @Test
    public fun isoWeekDates() {
        // 2026-12-30 is a Wednesday in ISO week 53 of 2026? Verify via round trip
        // plus known anchors below.
        assertEquals(RotIsoWeekDate(2020, 53, 4), RotCalendar.isoWeekDate(RotDateTime(2020, 12, 31)))
        assertEquals(RotIsoWeekDate(2020, 53, 5), RotCalendar.isoWeekDate(RotDateTime(2021, 1, 1)))
        assertEquals(RotIsoWeekDate(2019, 52, 7), RotCalendar.isoWeekDate(RotDateTime(2019, 12, 29)))
        assertEquals(RotIsoWeekDate(2020, 1, 1), RotCalendar.isoWeekDate(RotDateTime(2019, 12, 30)))
        assertEquals(53, RotCalendar.isoWeeksInYear(2020))
        assertEquals(52, RotCalendar.isoWeeksInYear(2021))
        for (year in 1995..2035) {
            for (month in 1..12) {
                val date = RotDateTime(year, month, 15)
                assertEquals(date, RotCalendar.fromIsoWeekDate(RotCalendar.isoWeekDate(date)))
            }
            val lastWeek = RotCalendar.isoWeeksInYear(year)
            val sunday = RotCalendar.fromIsoWeekDate(RotIsoWeekDate(year, lastWeek, 7))
            assertEquals(RotIsoWeekDate(year, lastWeek, 7), RotCalendar.isoWeekDate(sunday))
        }
    }

    @Test
    public fun businessDays() {
        val friday = RotDateTime(2026, 12, 25)
        assertEquals(4, friday.dayOfWeek())
        assertEquals(RotDateTime(2026, 12, 28), RotCalendar.addBusinessDays(friday, 1))
        assertEquals(RotDateTime(2026, 12, 30), RotCalendar.addBusinessDays(friday, 2, setOf("2026-12-28")))
        assertEquals(friday, RotCalendar.addBusinessDays(RotDateTime(2026, 12, 28), -1))
        assertEquals(friday, RotCalendar.addBusinessDays(friday, 0))
        assertEquals(1, RotCalendar.businessDaysBetween(friday, RotDateTime(2026, 12, 28)))
        assertEquals(-1, RotCalendar.businessDaysBetween(RotDateTime(2026, 12, 28), friday))
        assertEquals(5, RotCalendar.businessDaysBetween(RotDateTime(2026, 12, 21), RotDateTime(2026, 12, 28)))
        assertTrue(RotCalendar.isWeekend(RotDateTime(2026, 12, 26)))
    }

    @Test
    public fun nthWeekdayAndEasterAndAge() {
        // Third Monday of January 2026.
        assertEquals(RotDateTime(2026, 1, 19), RotCalendar.nthWeekdayOfMonth(2026, 1, 0, 3))
        // Last Friday of December 2026.
        assertEquals(RotDateTime(2026, 12, 25), RotCalendar.nthWeekdayOfMonth(2026, 12, 4, -1))
        assertEquals(RotDateTime(2026, 4, 5), RotCalendar.easterSunday(2026))
        assertEquals(RotDateTime(2025, 4, 20), RotCalendar.easterSunday(2025))
        assertEquals(RotDateTime(2000, 4, 23), RotCalendar.easterSunday(2000))
        assertEquals(30, RotCalendar.ageOn(RotDateTime(1996, 6, 15), RotDateTime(2026, 6, 15)))
        assertEquals(29, RotCalendar.ageOn(RotDateTime(1996, 6, 15), RotDateTime(2026, 6, 14)))
        assertEquals(4, RotCalendar.quarter(RotDateTime(2026, 12, 30)))
        assertEquals(RotDateTime(2026, 10, 1), RotCalendar.startOfQuarter(RotDateTime(2026, 12, 30)))
        assertEquals(RotDateTime(2024, 2, 29), RotCalendar.endOfMonth(RotDateTime(2024, 2, 3)))
    }

    @Test
    public fun offsetDateTimeParsing() {
        val parsed = RotOffsetDateTime.parse("2026-12-30T22:34:19-03:00")!!
        assertEquals(-180, parsed.offsetMinutes)
        assertEquals("2026-12-30T22:34:19-03:00", parsed.toString())
        assertEquals("2026-12-31T01:34:19+00:00", parsed.withOffset(0).toString())
        assertEquals(parsed.epochSeconds(), parsed.withOffset(540).epochSeconds())
        assertEquals(0L, RotOffsetDateTime.parse("1970-01-01T00:00:00Z")!!.epochSeconds())
        assertEquals(3600L, RotOffsetDateTime.parse("1970-01-01T02:00:00+01:00")!!.epochSeconds())
        assertEquals(
            RotOffsetDateTime.parse("2026-01-01T12:00+0530")!!.epochSeconds(),
            RotOffsetDateTime.parse("2026-01-01T06:30Z")!!.epochSeconds(),
        )
        assertNull(RotOffsetDateTime.parse("2026-13-01T00:00Z"))
        assertNull(RotOffsetDateTime.parse("not a date"))
        assertNull(RotOffsetDateTime.parse("2026-01-01T00:00+15:00"))
        val roundTrip = RotOffsetDateTime.fromEpochSeconds(1_800_000_000L, -180)
        assertEquals(roundTrip, RotOffsetDateTime.parse(roundTrip.toString()))
    }

    @Test
    public fun isoDurations() {
        assertEquals(93784.0, RotIsoDuration.parseSeconds("P1DT2H3M4S"))
        assertEquals(1209600.0, RotIsoDuration.parseSeconds("P2W"))
        assertEquals(5400.0, RotIsoDuration.parseSeconds("PT1.5H"))
        assertEquals(-60.0, RotIsoDuration.parseSeconds("-PT1M"))
        assertEquals(0.0, RotIsoDuration.parseSeconds("PT0S"))
        assertNull(RotIsoDuration.parseSeconds("P"))
        assertNull(RotIsoDuration.parseSeconds("1 day"))
        assertEquals("P1DT2H3M4S", RotIsoDuration.formatSeconds(93784.0))
        assertEquals("PT0S", RotIsoDuration.formatSeconds(0.0))
        assertEquals("-PT1M30S", RotIsoDuration.formatSeconds(-90.0))
        for (seconds in listOf(1.0, 59.0, 3600.0, 86400.0, 90061.5, 2592000.0)) {
            assertEquals(seconds, RotIsoDuration.parseSeconds(RotIsoDuration.formatSeconds(seconds)))
        }
        assertEquals("just now", RotIsoDuration.humanizeRelative(10.0))
        assertEquals("in 3 days", RotIsoDuration.humanizeRelative(3 * 86400.0))
        assertEquals("2 hours ago", RotIsoDuration.humanizeRelative(-7200.0))
        assertEquals("in 1 minute", RotIsoDuration.humanizeRelative(60.0))
    }

    @Test
    public fun moonPhaseIsSane() {
        val phase = RotCalendar.moonPhase(RotDateTime(2000, 1, 6))
        assertTrue(phase in 0.0..0.05)
        assertEquals("new", RotCalendar.moonPhaseName(RotDateTime(2000, 1, 6)))
        val full = RotCalendar.moonPhase(RotDateTime(2000, 1, 21))
        assertTrue(full in 0.45..0.58, "phase=$full")
    }

    @Test
    public fun graphemesAndCodePoints() {
        assertEquals(listOf("a", "b", "c"), RotUnicode.graphemes("abc"))
        assertEquals(1, RotUnicode.graphemeCount("e\u0301"))
        assertEquals(1, RotUnicode.graphemeCount("🇦🇷"))
        assertEquals(4, RotUnicode.graphemeCount("hola"))
        assertEquals(listOf(0x61, 0x1F600, 0x62), RotUnicode.codePoints("a😀b"))
        assertEquals("a😀b", RotUnicode.fromCodePoints(listOf(0x61, 0x1F600, 0x62)))
        assertTrue(RotUnicode.graphemes("").isEmpty())
    }

    @Test
    public fun displayWidthAndPadding() {
        assertEquals(5, RotUnicode.displayWidth("hello"))
        assertEquals(4, RotUnicode.displayWidth("你好"))
        assertEquals(1, RotUnicode.displayWidth("e\u0301"))
        assertEquals(0, RotUnicode.displayWidth("\u0007"))
        assertEquals("hi   ", RotUnicode.padToWidth("hi", 5))
        assertEquals("   hi", RotUnicode.padToWidth("hi", 5, alignRight = true))
        assertEquals("你好 ", RotUnicode.padToWidth("你好", 5))
        assertEquals("hello…", RotUnicode.truncateToWidth("hello world", 6))
        assertEquals(6, RotUnicode.displayWidth(RotUnicode.truncateToWidth("hello world", 6)))
        assertEquals("你…", RotUnicode.truncateToWidth("你好世界", 3))
        assertEquals("short", RotUnicode.truncateToWidth("short", 10))
    }

    @Test
    public fun normalizationAndFolding() {
        val decomposed = "e\u0301"
        assertTrue(!RotUnicode.isNormalized(decomposed))
        assertEquals("é", RotUnicode.normalize(decomposed))
        assertTrue(RotUnicode.isNormalized("é"))
        assertEquals("nino", RotUnicode.stripDiacritics("niño"))
        assertEquals("cafe", RotUnicode.stripDiacritics("café"))
        assertEquals("strasse", RotUnicode.caseFold("Straße"))
        assertEquals("file", RotUnicode.caseFold("ﬁle"))
        assertEquals("jose maria", RotUnicode.sortKey("  José   María "))
        assertEquals("abc", RotUnicode.stripBidiControls("a\u202Eb\u2066c"))
        assertTrue(RotUnicode.containsRtl("hola مرحبا"))
        assertTrue(!RotUnicode.containsRtl("hola"))
    }

    @Test
    public fun wrapByWidth() {
        assertEquals("hello\nworld", RotUnicode.wrapByWidth("hello world", 5))
        assertEquals("a bb\nccc", RotUnicode.wrapByWidth("a bb ccc", 4))
        assertEquals("你好\n世界", RotUnicode.wrapByWidth("你好 世界", 4))
        val long = RotUnicode.wrapByWidth("abcdefghij", 4)
        assertEquals("abcd\nefgh\nij", long)
        assertEquals("one\n\ntwo", RotUnicode.wrapByWidth("one\n\ntwo", 10))
        for (line in RotUnicode.wrapByWidth("the quick brown fox jumps over", 7).lines()) {
            assertTrue(RotUnicode.displayWidth(line) <= 7, "line '$line'")
        }
    }

    @Test
    public fun hostFunctions() {
        val registry = HostRegistry()
        val docs = registerTimeTextLib(registry)
        assertEquals(10, docs.size)

        fun call(
            name: String,
            vararg args: RotValue,
        ): RotValue {
            val result = registry.call(name, args.toList())
            assertTrue(result is HostResult.Ok, "$name failed: $result")
            return result.value
        }
        assertEquals(
            RotValue.StringValue("2020-W53-4"),
            call("isoWeek", RotValue.StringValue("2020-12-31")),
        )
        assertEquals(
            RotValue.StringValue("2026-12-28"),
            call("addBusinessDays", RotValue.StringValue("2026-12-25"), RotValue.IntValue(1)),
        )
        assertEquals(
            RotValue.IntValue(0),
            call("parseInstant", RotValue.StringValue("1970-01-01T00:00:00Z")),
        )
        assertEquals(
            RotValue.StringValue("1970-01-01T00:00:00+00:00"),
            call("formatInstant", RotValue.IntValue(0), RotValue.IntValue(0)),
        )
        assertEquals(
            RotValue.FloatValue(90.0),
            call("durationParse", RotValue.StringValue("PT1M30S")),
        )
        assertEquals(
            RotValue.IntValue(4),
            call("displayWidth", RotValue.StringValue("你好")),
        )
        assertEquals(
            RotValue.StringValue("nino"),
            call("stripAccents", RotValue.StringValue("niño")),
        )
    }
}

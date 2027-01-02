package dev.ma3d.i18n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class CldrDepthTest {
    @Test
    public fun numberGroupingAndSeparators() {
        assertEquals("1,234,567.89", CldrNumbers.format(1234567.891, "en", 2))
        assertEquals("1.234.567,89", CldrNumbers.format(1234567.891, "es-AR", 2))
        assertEquals("1.234.567,89", CldrNumbers.format(1234567.891, "de", 2))
        // Indian grouping 3-2: 12,34,567
        assertEquals("12,34,567", CldrNumbers.format(1234567.0, "hi"))
        assertEquals("-1,234", CldrNumbers.format(-1234.0, "en"))
        assertEquals("0", CldrNumbers.format(-0.1, "en"))
        assertEquals("1.5", CldrNumbers.trimmed(1.500, "en"))
        assertEquals("1,5", CldrNumbers.trimmed(1.5, "es"))
        assertEquals("∞", CldrNumbers.format(Double.POSITIVE_INFINITY, "en"))
    }

    @Test
    public fun percentPlacementByLocale() {
        assertEquals("25%", CldrNumbers.percent(0.25, "en"))
        assertEquals("25 %", CldrNumbers.percent(0.25, "es"))
        assertEquals("%25", CldrNumbers.percent(0.25, "tr"))
        assertEquals("25‰", CldrNumbers.perMille(0.025, "en"))
        assertEquals("1.23E4", CldrNumbers.scientific(12345.0, "en"))
        assertEquals("1,23E4", CldrNumbers.scientific(12345.0, "es"))
    }

    @Test
    public fun parseRoundTripsLocaleNumbers() {
        assertEquals(1234567.89, CldrNumbers.parse("1,234,567.89", "en"))
        assertEquals(1234567.89, CldrNumbers.parse("1.234.567,89", "es"))
        assertEquals(-42.5, CldrNumbers.parse("-42,5", "es"))
        assertNull(CldrNumbers.parse("banana", "en"))
        assertNull(CldrNumbers.parse("", "en"))
    }

    @Test
    public fun currencyPlacementDigitsAndAccounting() {
        assertEquals("$1,234.50", CldrCurrency.format(1234.5, "USD", "en"))
        assertEquals("1.234,50 €", CldrCurrency.format(1234.5, "EUR", "es"))
        assertEquals("¥1,235", CldrCurrency.format(1234.5, "JPY", "en"))
        assertEquals("-$10.00", CldrCurrency.format(-10.0, "USD", "en"))
        assertEquals("($10.00)", CldrCurrency.format(-10.0, "USD", "en", accounting = true))
        assertEquals("XYZ 10.00", CldrCurrency.format(10.0, "XYZ", "en"))
        assertTrue(CldrCurrency.format(1.234, "KWD", "en").contains("1.234"))
    }

    @Test
    public fun listPatterns() {
        assertEquals("a and b", CldrLists.join(listOf("a", "b"), "en"))
        assertEquals("a, b, and c", CldrLists.join(listOf("a", "b", "c"), "en"))
        assertEquals("a, b, c, and d", CldrLists.join(listOf("a", "b", "c", "d"), "en"))
        assertEquals("a y b", CldrLists.join(listOf("a", "b"), "es"))
        assertEquals("a, b y c", CldrLists.join(listOf("a", "b", "c"), "es"))
        assertEquals("a o b", CldrLists.join(listOf("a", "b"), "es", orList = true))
        assertEquals("", CldrLists.join(emptyList(), "en"))
        assertEquals("solo", CldrLists.join(listOf("solo"), "es"))
    }

    @Test
    public fun unitsUsePluralCategories() {
        assertEquals("1 second", CldrUnits.format(1.0, "second", "en"))
        assertEquals("2 seconds", CldrUnits.format(2.0, "second", "en"))
        assertEquals("1 segundo", CldrUnits.format(1.0, "second", "es"))
        assertEquals("5 segundos", CldrUnits.format(5.0, "second", "es"))
        assertEquals("1 секунда", CldrUnits.format(1.0, "second", "ru"))
        assertEquals("2 секунды", CldrUnits.format(2.0, "second", "ru"))
        assertEquals("5 секунд", CldrUnits.format(5.0, "second", "ru"))
        assertEquals("1:05:09", CldrUnits.clockDuration(3909L, "en"))
        assertEquals("5:09", CldrUnits.clockDuration(309L, "en"))
        assertEquals(
            "2 horas y 5 minutos",
            CldrUnits.longDuration(7500L, "es"),
        )
    }

    @Test
    public fun calendarNamesPatternsAndLongDates() {
        assertEquals("enero", CldrCalendar.monthName(1, "es"))
        assertEquals("sept", CldrCalendar.monthName(9, "es", abbreviated = true))
        assertEquals("miércoles", CldrCalendar.weekdayName(3, "es"))
        assertEquals("1/2/2027", CldrCalendar.formatDate(2027, 1, 2, "en"))
        assertEquals("2/1/2027", CldrCalendar.formatDate(2027, 1, 2, "es"))
        assertEquals(
            "1 de enero de 2027",
            CldrCalendar.formatLongDate(2027, 1, 1, "es-AR"),
        )
        assertEquals(
            "January 1, 2027",
            CldrCalendar.formatLongDate(2027, 1, 1, "en"),
        )
        assertEquals("1:05 PM", CldrCalendar.formatTime(13, 5, "en"))
        assertEquals("13:05", CldrCalendar.formatTime(13, 5, "es"))
        assertEquals("12:00 AM", CldrCalendar.formatTime(0, 0, "en"))
    }

    @Test
    public fun ordinalsAndSpellout() {
        assertEquals("1st", CldrOrdinals.format(1, "en"))
        assertEquals("2nd", CldrOrdinals.format(2, "en"))
        assertEquals("3rd", CldrOrdinals.format(3, "en"))
        assertEquals("11th", CldrOrdinals.format(11, "en"))
        assertEquals("21st", CldrOrdinals.format(21, "en"))
        assertEquals("1.º", CldrOrdinals.format(1, "es"))
        assertEquals("1er", CldrOrdinals.format(1, "fr"))
        assertEquals("three", CldrOrdinals.spellout(3, "en"))
        assertEquals("tres", CldrOrdinals.spellout(3, "es"))
        assertEquals("42", CldrOrdinals.spellout(42, "en"))
    }

    @Test
    public fun measureConversions() {
        assertEquals("1,5 km", CldrMeasure.distance(1500.0, "es-AR"))
        assertEquals("500 m", CldrMeasure.distance(500.0, "es-AR"))
        assertTrue(CldrMeasure.distance(1609.344, "en-US").endsWith("mi"))
        assertEquals("20 °C", CldrMeasure.temperature(20.0, "es-AR"))
        assertEquals("68 °F", CldrMeasure.temperature(20.0, "en-US"))
        assertEquals("1,5 MB", CldrMeasure.fileSize(1572864L, "es"))
        assertEquals("512 B", CldrMeasure.fileSize(512L, "en"))
        assertEquals("36 km/h", CldrMeasure.speed(10.0, "es-AR"))
    }
}

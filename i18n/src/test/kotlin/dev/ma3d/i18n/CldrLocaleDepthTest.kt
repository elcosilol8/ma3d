package dev.ma3d.i18n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class CldrLocaleDepthTest {
    @Test
    public fun cardinalRulesAcrossLocales() {
        assertEquals(PluralCategory.ONE, CldrCardinalRules.category(CldrLocale.EN, 1.0))
        assertEquals(PluralCategory.OTHER, CldrCardinalRules.category(CldrLocale.EN, 2.0))
        assertEquals(PluralCategory.ONE, CldrCardinalRules.category(CldrLocale.FR, 0.0))
        assertEquals(PluralCategory.MANY, CldrCardinalRules.category(CldrLocale.FR, 1_000_000.0))
        assertEquals(PluralCategory.OTHER, CldrCardinalRules.category(CldrLocale.JA, 1.0))
        assertEquals(PluralCategory.ONE, CldrCardinalRules.category(CldrLocale.RU, 21.0))
        assertEquals(PluralCategory.FEW, CldrCardinalRules.category(CldrLocale.RU, 22.0))
        assertEquals(PluralCategory.MANY, CldrCardinalRules.category(CldrLocale.RU, 25.0))
        assertEquals(PluralCategory.MANY, CldrCardinalRules.category(CldrLocale.RU, 11.0))
        assertEquals(PluralCategory.OTHER, CldrCardinalRules.category(CldrLocale.RU, 1.5))
        assertEquals(PluralCategory.FEW, CldrCardinalRules.category(CldrLocale.PL, 3.0))
        assertEquals(PluralCategory.MANY, CldrCardinalRules.category(CldrLocale.PL, 12.0))
        assertEquals(PluralCategory.FEW, CldrCardinalRules.category(CldrLocale.CS, 3.0))
        assertEquals(PluralCategory.MANY, CldrCardinalRules.category(CldrLocale.CS, 1.5))
        assertEquals(PluralCategory.ZERO, CldrCardinalRules.category(CldrLocale.AR, 0.0))
        assertEquals(PluralCategory.TWO, CldrCardinalRules.category(CldrLocale.AR, 2.0))
        assertEquals(PluralCategory.FEW, CldrCardinalRules.category(CldrLocale.AR, 5.0))
        assertEquals(PluralCategory.MANY, CldrCardinalRules.category(CldrLocale.AR, 20.0))
        assertEquals(PluralCategory.OTHER, CldrCardinalRules.category(CldrLocale.AR, 100.0))
        assertEquals(6, CldrCardinalRules.requiredCategories(CldrLocale.AR).size)
        assertEquals(setOf(PluralCategory.OTHER), CldrCardinalRules.requiredCategories(CldrLocale.JA))
    }

    @Test
    public fun ordinalFormatting() {
        assertEquals("1st", CldrOrdinalRules.format(CldrLocale.EN, 1L))
        assertEquals("2nd", CldrOrdinalRules.format(CldrLocale.EN, 2L))
        assertEquals("3rd", CldrOrdinalRules.format(CldrLocale.EN, 3L))
        assertEquals("11th", CldrOrdinalRules.format(CldrLocale.EN, 11L))
        assertEquals("21st", CldrOrdinalRules.format(CldrLocale.EN, 21L))
        assertEquals("113th", CldrOrdinalRules.format(CldrLocale.EN, 113L))
        assertEquals("1.º", CldrOrdinalRules.format(CldrLocale.ES, 1L))
        assertEquals("1er", CldrOrdinalRules.format(CldrLocale.FR, 1L))
        assertEquals("2e", CldrOrdinalRules.format(CldrLocale.FR, 2L))
        assertEquals("3.", CldrOrdinalRules.format(CldrLocale.DE, 3L))
    }

    @Test
    public fun numberGroupingAndDecimals() {
        assertEquals("1,234,567", CldrNumberFormat.format(CldrLocale.EN, 1234567.0))
        assertEquals("1.234.567", CldrNumberFormat.format(CldrLocale.ES, 1234567.0))
        assertEquals("1.234,50", CldrNumberFormat.format(CldrLocale.ES, 1234.5, fractionDigits = 2))
        assertEquals("1,234.50", CldrNumberFormat.format(CldrLocale.EN, 1234.5, fractionDigits = 2))
        assertEquals("-1,234", CldrNumberFormat.format(CldrLocale.EN, -1234.0))
        assertEquals("12,34,567", CldrNumberFormat.format(CldrLocale.HI, 1234567.0), "Indian grouping")
        val arabic = CldrNumberFormat.format(CldrLocale.AR, 1234.0)
        assertTrue(arabic.contains('١'), "Arabic-Indic digits: $arabic")
        assertEquals("50%", CldrNumberFormat.formatPercent(CldrLocale.EN, 0.5))
        assertEquals("50 %", CldrNumberFormat.formatPercent(CldrLocale.ES, 0.5))
        assertEquals("%50", CldrNumberFormat.formatPercent(CldrLocale.TR, 0.5))
    }

    @Test
    public fun compactNumbers() {
        assertEquals("1.2K", CldrNumberFormat.formatCompact(CldrLocale.EN, 1200.0))
        assertEquals("3.4M", CldrNumberFormat.formatCompact(CldrLocale.EN, 3_400_000.0))
        assertEquals("999", CldrNumberFormat.formatCompact(CldrLocale.EN, 999.0))
        assertEquals("1,2 mil", CldrNumberFormat.formatCompact(CldrLocale.ES, 1200.0))
        assertEquals("2 M", CldrNumberFormat.formatCompact(CldrLocale.ES, 2_000_000.0))
    }

    @Test
    public fun listPatterns() {
        assertEquals("a and b", CldrListFormat.format(CldrLocale.EN, listOf("a", "b")))
        assertEquals("a, b, and c", CldrListFormat.format(CldrLocale.EN, listOf("a", "b", "c")))
        assertEquals("a, b, c, and d", CldrListFormat.format(CldrLocale.EN, listOf("a", "b", "c", "d")))
        assertEquals("a y b", CldrListFormat.format(CldrLocale.ES, listOf("a", "b")))
        assertEquals("a, b y c", CldrListFormat.format(CldrLocale.ES, listOf("a", "b", "c")))
        assertEquals("a et b", CldrListFormat.format(CldrLocale.FR, listOf("a", "b")))
        assertEquals("", CldrListFormat.format(CldrLocale.EN, emptyList()))
        assertEquals("solo", CldrListFormat.format(CldrLocale.ES, listOf("solo")))
    }

    @Test
    public fun relativeTimePhrasing() {
        assertEquals("hace 3 días", CldrRelativeTime.format(CldrLocale.ES, -3L, RelativeUnit.DAY))
        assertEquals("hace 1 día", CldrRelativeTime.format(CldrLocale.ES, -1L, RelativeUnit.DAY))
        assertEquals("en 2 horas", CldrRelativeTime.format(CldrLocale.ES, 2L, RelativeUnit.HOUR))
        assertEquals("2 hours ago", CldrRelativeTime.format(CldrLocale.EN, -2L, RelativeUnit.HOUR))
        assertEquals("in 1 minute", CldrRelativeTime.format(CldrLocale.EN, 1L, RelativeUnit.MINUTE))
        assertEquals("ahora", CldrRelativeTime.format(CldrLocale.ES, 0L, RelativeUnit.SECOND))
        assertEquals("hace 2 horas", CldrRelativeTime.formatDuration(CldrLocale.ES, -7200L))
        assertEquals("in 3 days", CldrRelativeTime.formatDuration(CldrLocale.EN, 3L * 86_400L))
    }

    @Test
    public fun unitFormattingWithAgreement() {
        assertEquals("1 metro", CldrUnitFormat.format(CldrLocale.ES, 1.0, MeasureUnit.METER))
        assertEquals("3 metros", CldrUnitFormat.format(CldrLocale.ES, 3.0, MeasureUnit.METER))
        assertEquals("1,5 km", CldrUnitFormat.format(CldrLocale.ES, 1.5, MeasureUnit.KILOMETER, short = true, fractionDigits = 1))
        assertEquals("20°C", CldrUnitFormat.format(CldrLocale.EN, 20.0, MeasureUnit.DEGREE_CELSIUS, short = true))
        assertEquals("2 kilograms", CldrUnitFormat.format(CldrLocale.EN, 2.0, MeasureUnit.KILOGRAM))
    }

    @Test
    public fun bidiHelpers() {
        assertEquals(BidiTextDepth.TextDirection.LTR, BidiTextDepth.firstStrongDirection("Hola"))
        assertEquals(BidiTextDepth.TextDirection.RTL, BidiTextDepth.firstStrongDirection("مرحبا"))
        assertEquals(BidiTextDepth.TextDirection.NEUTRAL, BidiTextDepth.firstStrongDirection("123 !"))
        val isolated = BidiTextDepth.isolate("Emanuel")
        assertTrue(isolated.startsWith(BidiTextDepth.FSI))
        assertTrue(isolated.endsWith(BidiTextDepth.PDI))
        val embedded = BidiTextDepth.embed("مرحبا {0}", "Emanuel")
        assertTrue(embedded.contains(BidiTextDepth.FSI), "opposite-direction value is isolated")
        val sameDirection = BidiTextDepth.embed("Hola {0}", "Emanuel")
        assertEquals("Hola Emanuel", sameDirection)
        assertEquals(')', BidiTextDepth.mirror('('))
        assertEquals('←', BidiTextDepth.mirror('→'))
        assertTrue(BidiTextDepth.isRtlLocale(CldrLocale.AR))
    }

    @Test
    public fun messageFormatPluralSelectOrdinal() {
        val pattern = "{count, plural, one {# enemigo} other {# enemigos}}"
        assertEquals("1 enemigo", CldrMessageFormat.format(CldrLocale.ES, pattern, mapOf("count" to 1)))
        assertEquals("5 enemigos", CldrMessageFormat.format(CldrLocale.ES, pattern, mapOf("count" to 5)))
        val explicit = "{count, plural, =0 {sin enemigos} one {# enemigo} other {# enemigos}}"
        assertEquals("sin enemigos", CldrMessageFormat.format(CldrLocale.ES, explicit, mapOf("count" to 0)))
        val select = "{gender, select, female {Ella ganó} male {Él ganó} other {Ganó}}"
        assertEquals("Ella ganó", CldrMessageFormat.format(CldrLocale.ES, select, mapOf("gender" to "female")))
        assertEquals("Ganó", CldrMessageFormat.format(CldrLocale.ES, select, mapOf("gender" to "x")))
        val ordinal = "{place, selectordinal, one {#st} two {#nd} few {#rd} other {#th}} place"
        assertEquals("2nd place", CldrMessageFormat.format(CldrLocale.EN, ordinal, mapOf("place" to 2)))
        assertEquals("4th place", CldrMessageFormat.format(CldrLocale.EN, ordinal, mapOf("place" to 4)))
        assertEquals(
            "Hola Emanuel, tenés 1.234 puntos",
            CldrMessageFormat.format(CldrLocale.ES, "Hola {name}, tenés {points} puntos", mapOf("name" to "Emanuel", "points" to 1234)),
        )
        assertEquals("{missing}", CldrMessageFormat.format(CldrLocale.ES, "{missing}", emptyMap()))
        val nested = "{count, plural, one {{name} tiene # punto} other {{name} tiene # puntos}}"
        assertEquals(
            "Emanuel tiene 3 puntos",
            CldrMessageFormat.format(CldrLocale.ES, nested, mapOf("count" to 3, "name" to "Emanuel")),
        )
    }

    @Test
    public fun localeTagParsing() {
        assertEquals(CldrLocale.ES, CldrLocale.fromTag("es-AR"))
        assertEquals(CldrLocale.PT, CldrLocale.fromTag("pt_BR"))
        assertEquals(CldrLocale.EN, CldrLocale.fromTag("xx-YY"))
        assertEquals(CldrLocale.AR, CldrLocale.fromTag("ar"))
    }
}

package dev.ma3d.i18n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class PluralsTest {
    @Test
    public fun pluralSelection() {
        assertEquals(PluralCategory.ONE, PluralRules.categoryFor(Ma3dLocale.EN, 1.0))
        assertEquals(PluralCategory.OTHER, PluralRules.categoryFor(Ma3dLocale.EN, 2.0))
        assertEquals(PluralCategory.OTHER, PluralRules.categoryFor(Ma3dLocale.ES, 0.0))
        val message =
            PluralMessage(
                mapOf(
                    PluralCategory.ONE to "{count} enemy",
                    PluralCategory.OTHER to "{count} enemies",
                ),
            )
        assertEquals("1 enemy", message.format(Ma3dLocale.EN, 1.0))
        assertEquals("5 enemies", message.format(Ma3dLocale.EN, 5.0))
    }

    @Test
    public fun formattingAndValidation() {
        assertTrue(LocaleFormatting.number(1234.5, Ma3dLocale.EN).contains("1,234"))
        assertEquals("45 s", LocaleFormatting.duration(45, Ma3dLocale.ES))
        assertEquals("time.minutes_ago" to 5L, LocaleFormatting.relativeTimeKey(320))

        val tables =
            mapOf(
                Ma3dLocale.EN to mapOf("a" to "Hello {name}", "b" to "Bye"),
                Ma3dLocale.ES to mapOf("a" to "Hola", "b" to "Chau"),
            )
        assertEquals(listOf("a"), StringTableValidation.placeholderMismatches(tables, Ma3dLocale.ES))
        assertEquals(1.0, StringTableValidation.coverage(tables, Ma3dLocale.ES))
        assertTrue(StringTableValidation.expansionFactor("Play", "Jugar ahora") > 2.0)
    }

    @Test
    public fun bidiHelpers() {
        assertTrue(BidiText.containsRtl("hola مرحبا"))
        assertTrue(!BidiText.containsRtl("hola mundo"))
        assertTrue(BidiText.isRtlParagraph("مرحبا بالعالم"))
        assertTrue(!BidiText.isRtlParagraph("hola مرحبا"))
        assertTrue(BidiText.isolate("x").length == 3)
    }
}

package dev.ma3d.i18n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

public class CldrExpansionTest {
    @Test
    public fun expandedCardinalRules() {
        assertEquals(PluralCategory.ONE, CldrCardinalExpansion.cardinalCategory("be", 21.0))
        assertEquals(PluralCategory.FEW, CldrCardinalExpansion.cardinalCategory("be", 22.0))
        assertEquals(PluralCategory.MANY, CldrCardinalExpansion.cardinalCategory("be", 25.0))
        assertEquals(PluralCategory.ONE, CldrCardinalExpansion.cardinalCategory("gd", 11.0))
        assertEquals(PluralCategory.TWO, CldrCardinalExpansion.cardinalCategory("gd", 12.0))
        assertEquals(PluralCategory.FEW, CldrCardinalExpansion.cardinalCategory("gd", 13.0))
        assertEquals(PluralCategory.OTHER, CldrCardinalExpansion.cardinalCategory("gd", 20.0))
        assertEquals(PluralCategory.TWO, CldrCardinalExpansion.cardinalCategory("dsb", 102.0))
        assertEquals(PluralCategory.FEW, CldrCardinalExpansion.cardinalCategory("dsb", 103.0))
        assertEquals(PluralCategory.ONE, CldrCardinalExpansion.cardinalCategory("eu", 1.0))
        assertEquals(PluralCategory.OTHER, CldrCardinalExpansion.cardinalCategory("km", 1.0))
        assertEquals(PluralCategory.MANY, CldrCardinalExpansion.cardinalCategory("br", 1_000_000.0))
        assertEquals(PluralCategory.ZERO, CldrCardinalExpansion.cardinalCategory("kw", 0.0))
        assertEquals(PluralCategory.MANY, CldrCardinalExpansion.cardinalCategory("kw", 4.0))
    }

    @Test
    public fun expansionFallsBackToExistingLayers() {
        assertEquals(PluralCategory.ONE, CldrCardinalExpansion.cardinalCategory("es", 1.0))
        assertEquals(PluralCategory.MANY, CldrCardinalExpansion.cardinalCategory("es", 1_000_000.0))
        assertEquals(PluralCategory.FEW, CldrCardinalExpansion.cardinalCategory("ru", 22.0))
        assertEquals(PluralCategory.OTHER, CldrCardinalExpansion.cardinalCategory("ja", 1.0))
        assertTrue(CldrCardinalExpansion.supports("be"))
        assertFalse(CldrCardinalExpansion.supports("es"))
        val required = CldrCardinalExpansion.requiredCategories("gd")
        assertEquals(
            setOf(PluralCategory.ONE, PluralCategory.TWO, PluralCategory.FEW, PluralCategory.OTHER),
            required,
        )
        val samples = CldrCardinalExpansion.samplesFor("gd")
        assertTrue(samples.keys.containsAll(required), samples.toString())
    }

    @Test
    public fun numberingSystemsTransliterateAndParse() {
        val arab = NumberingSystems.forLocale("ar-EG")
        assertEquals("arab", arab.id)
        assertEquals("١٢٣", arab.transliterate("123"))
        assertEquals("123", arab.parseToAscii("١٢٣"))
        assertEquals("latn", NumberingSystems.forLocale("ar-EG-u-nu-latn").id)
        assertEquals("deva", NumberingSystems.forLocale("hi-IN").id)
        assertEquals("latn", NumberingSystems.forLocale("es-AR").id)
        assertEquals("hanidec", NumberingSystems.byId("hanidec")?.id)
        assertEquals("二〇二七", NumberingSystems.byId("hanidec")!!.transliterate("2027"))
        assertEquals("2027", NumberingSystems.byId("hanidec")!!.parseToAscii("二〇二七"))
    }

    @Test
    public fun regionDataWeekCurrencyUnits() {
        assertEquals(7, LocaleRegionData.weekData("US").firstDayOfWeek)
        assertEquals(1, LocaleRegionData.weekData("ES").firstDayOfWeek)
        assertEquals(6, LocaleRegionData.weekData("SA").firstDayOfWeek)
        assertTrue(LocaleRegionData.weekData("SA").isWeekend(5))
        assertFalse(LocaleRegionData.weekData("AE").isWeekend(5))
        assertEquals(listOf(7, 1, 2, 3, 4, 5, 6), LocaleRegionData.weekData("US").dayOrder())

        assertEquals(0, LocaleRegionData.currencyFractionDigits("JPY"))
        assertEquals(3, LocaleRegionData.currencyFractionDigits("KWD"))
        assertEquals(2, LocaleRegionData.currencyFractionDigits("ARS"))
        assertEquals(1.05, LocaleRegionData.roundCash(1.03, "CHF"), 0.0001)
        assertEquals(1.0, LocaleRegionData.roundCash(1.02, "CHF"), 0.0001)

        assertTrue(LocaleRegionData.usesImperialUnits("US"))
        assertFalse(LocaleRegionData.usesImperialUnits("AR"))
        assertTrue(LocaleRegionData.usesFahrenheit("US"))
        assertEquals("Letter", LocaleRegionData.paperSize("MX"))
        assertEquals("A4", LocaleRegionData.paperSize("ES"))
    }

    @Test
    public fun graphemeClustersKeepEmojiAndAccentsIntact() {
        assertEquals(1, Graphemes.count("e\u0301"))
        assertEquals(1, Graphemes.count("🇦🇷"))
        assertEquals(2, Graphemes.count("🇦🇷🇪🇸"))
        assertEquals(1, Graphemes.count("👨‍👩‍👧"))
        assertEquals(1, Graphemes.count("👍🏽"))
        assertEquals(3, Graphemes.count("a🇦🇷b"))
        assertEquals("b🇦🇷a", Graphemes.reversed("a🇦🇷b"))
        assertEquals("hola…", Graphemes.truncate("hola mundo", maxClusters = 4))
        assertEquals("hola", Graphemes.truncate("hola", maxClusters = 10))
        assertEquals(listOf("a", "\r\n", "b"), Graphemes.clusters("a\r\nb"))
    }

    @Test
    public fun lineBreakOpportunities() {
        val breaks = Graphemes.breakOpportunities("hola mundo cruel")
        assertEquals(listOf(5, 11), breaks)
        assertTrue(Graphemes.breakOpportunities("你好世界").contains(1))
        assertTrue(Graphemes.breakOpportunities("hello, world").none { it == 5 })
    }

    @Test
    public fun collationTailorings() {
        // German phonebook: ä sorts as ae, before af.
        assertEquals(
            listOf("Äpfel", "Affe", "Zebra"),
            CollationTailoring.sorted(listOf("Zebra", "Affe", "Äpfel"), "de"),
        )
        // Swedish: å/ä/ö after z.
        assertEquals(
            listOf("Zebra", "Ångström", "Öland"),
            CollationTailoring.sorted(listOf("Öland", "Zebra", "Ångström"), "sv"),
        )
        // Spanish: ñ after n, before o.
        assertEquals(
            listOf("nube", "ñandú", "oso"),
            CollationTailoring.sorted(listOf("oso", "ñandú", "nube"), "es"),
        )
        assertTrue(CollationTailoring.matchesSearch("José Pérez", "jose", "es"))
        assertFalse(CollationTailoring.matchesSearch("José Pérez", "maria", "es"))
        assertTrue(CollationTailoring.matchesSearch("Anyone", "", "en"))
    }
}

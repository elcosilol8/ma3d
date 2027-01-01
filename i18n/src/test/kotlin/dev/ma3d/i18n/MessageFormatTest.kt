package dev.ma3d.i18n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class MessageFormatTest {
    @Test
    public fun pluralMessagesEnglishAndSpanish() {
        val en =
            MessagePattern.parse("{count, plural, =0 {no enemies} one {# enemy} other {# enemies}}")
        assertEquals("no enemies", en.format("en", mapOf("count" to 0)))
        assertEquals("1 enemy", en.format("en", mapOf("count" to 1)))
        assertEquals("5 enemies", en.format("en", mapOf("count" to 5)))
        val es =
            MessagePattern.parse("{count, plural, =0 {sin enemigos} one {# enemigo} other {# enemigos}}")
        assertEquals("sin enemigos", es.format(Ma3dLocale.ES, mapOf("count" to 0)))
        assertEquals("1 enemigo", es.format(Ma3dLocale.ES, mapOf("count" to 1)))
        assertEquals("1.000 enemigos", es.format(Ma3dLocale.ES, mapOf("count" to 1000)))
    }

    @Test
    public fun selectOrdinalAndNumberStyles() {
        val ordinal =
            MessagePattern.parse("{rank, selectordinal, one {#st} two {#nd} few {#rd} other {#th}}")
        assertEquals("1st", ordinal.format("en", mapOf("rank" to 1)))
        assertEquals("2nd", ordinal.format("en", mapOf("rank" to 2)))
        assertEquals("3rd", ordinal.format("en", mapOf("rank" to 3)))
        assertEquals("11th", ordinal.format("en", mapOf("rank" to 11)))
        assertEquals("23rd", ordinal.format("en", mapOf("rank" to 23)))

        val select =
            MessagePattern.parse("{gender, select, female {Ella ganó} male {Él ganó} other {Ganó}}")
        assertEquals("Ella ganó", select.format("es", mapOf("gender" to "female")))
        assertEquals("Ganó", select.format("es", mapOf("gender" to "x")))

        val price = MessagePattern.parse("Total: {amount, number, currency:USD}")
        assertTrue(price.format("en-US", mapOf("amount" to 12.5)).contains("12.50"))
        val percent = MessagePattern.parse("{ratio, number, percent}")
        assertEquals("50%", percent.format("en", mapOf("ratio" to 0.5)))
    }

    @Test
    public fun nestedPatternsAndQuoting() {
        val nested =
            MessagePattern.parse(
                "{gender, select, female {{count, plural, one {Ella tiene # moneda} other {Ella tiene # monedas}}} " +
                    "other {{count, plural, one {Tiene # moneda} other {Tiene # monedas}}}}",
            )
        assertEquals(
            "Ella tiene 3 monedas",
            nested.format("es", mapOf("gender" to "female", "count" to 3)),
        )
        assertEquals(setOf("gender", "count"), nested.argumentNames())
        val quoted = MessagePattern.parse("It''s {name} '{not an arg}'")
        assertEquals("It's Ana {not an arg}", quoted.format("en", mapOf("name" to "Ana")))
    }

    @Test
    public fun malformedPatternsFailAtParseTime() {
        assertFailsWith<IllegalArgumentException> { MessagePattern.parse("{count, plural, one {x}}") }
        assertFailsWith<IllegalArgumentException> { MessagePattern.parse("{count, bogus, x}") }
        assertFailsWith<IllegalArgumentException> { MessagePattern.parse("hello }") }
        assertFailsWith<IllegalArgumentException> {
            MessagePattern.parse("{count, plural, other {#}}").format("en", emptyMap())
        }
    }

    @Test
    public fun cldrPluralRulesBeyondShipLocales() {
        // Russian: 1 one, 2 few, 5 many, 21 one, 25 many.
        assertEquals(PluralCategory.ONE, CldrPlurals.cardinalCategory("ru", 1.0))
        assertEquals(PluralCategory.FEW, CldrPlurals.cardinalCategory("ru", 2.0))
        assertEquals(PluralCategory.MANY, CldrPlurals.cardinalCategory("ru", 5.0))
        assertEquals(PluralCategory.ONE, CldrPlurals.cardinalCategory("ru", 21.0))
        assertEquals(PluralCategory.MANY, CldrPlurals.cardinalCategory("ru", 25.0))
        assertEquals(PluralCategory.OTHER, CldrPlurals.cardinalCategory("ru", 1.5))
        // Arabic: zero/one/two/few/many/other all exist.
        assertEquals(PluralCategory.ZERO, CldrPlurals.cardinalCategory("ar", 0.0))
        assertEquals(PluralCategory.TWO, CldrPlurals.cardinalCategory("ar", 2.0))
        assertEquals(PluralCategory.FEW, CldrPlurals.cardinalCategory("ar", 7.0))
        assertEquals(PluralCategory.MANY, CldrPlurals.cardinalCategory("ar", 20.0))
        // Japanese: only other. French: 0 and 1 are "one".
        assertEquals(PluralCategory.OTHER, CldrPlurals.cardinalCategory("ja", 1.0))
        assertEquals(PluralCategory.ONE, CldrPlurals.cardinalCategory("fr", 0.0))
        assertEquals(PluralCategory.ONE, CldrPlurals.cardinalCategory("es-AR", 1.0))
        assertEquals(PluralCategory.OTHER, CldrPlurals.cardinalCategory("es-AR", 2.0))
        assertTrue(CldrPlurals.requiredCategories("ar").contains(PluralCategory.ZERO))
        assertEquals(setOf(PluralCategory.OTHER), CldrPlurals.requiredCategories("ja"))
    }

    @Test
    public fun localeTagFallbackAndNegotiation() {
        val tag = LocaleTag.parse("es-AR")
        assertEquals("es", tag.language)
        assertEquals("AR", tag.region)
        assertEquals(listOf("es-AR", "es", "en"), tag.fallbackChain().map { it.toTag() })
        assertEquals(Ma3dLocale.ES, tag.shipLocale())
        assertTrue(LocaleTag.parse("ar-EG").isRtl)

        val preferences = LocaleNegotiation.parseAcceptLanguage("fr;q=0.5, es-AR, en;q=0.8")
        assertEquals("es-AR", preferences.first().tag)
        assertEquals(
            "es",
            LocaleNegotiation.negotiate(preferences, available = listOf("en", "es")),
        )
        assertEquals(
            "en",
            LocaleNegotiation.fromDeviceLocales(listOf("de-DE", "fr"), available = listOf("en", "es")),
        )
        assertEquals(
            "es",
            LocaleNegotiation.fromDeviceLocales(listOf("es-MX", "en"), available = listOf("en", "es")),
        )
    }

    @Test
    public fun listUnitRelativeAndCollation() {
        assertEquals("a, b, and c", ListFormatting.join(listOf("a", "b", "c"), "en"))
        assertEquals("a, b y c", ListFormatting.join(listOf("a", "b", "c"), "es"))
        assertEquals("padre e hijo", ListFormatting.join(listOf("padre", "hijo"), "es"))
        assertEquals("esto u otro", ListFormatting.join(listOf("esto", "otro"), "es", disjunction = true))

        assertEquals("1,5 km", UnitFormatting.length(1500.0, "es"))
        assertTrue(UnitFormatting.length(3218.0, "en", imperial = true).contains("mi"))
        assertEquals("32 °F", UnitFormatting.temperature(0.0, "en", fahrenheit = true))
        assertTrue(UnitFormatting.fileSize(1536, "en").contains("KiB"))

        assertEquals("hace 5 minutos", RelativeTime.format(320, "es"))
        assertEquals("5 minutes ago", RelativeTime.format(320, "en"))
        assertEquals("en 2 horas", RelativeTime.format(-7200, "es"))
        assertEquals("ahora mismo", RelativeTime.format(2, "es"))

        assertEquals(
            listOf("árbol", "banana", "camión"),
            Collation.sorted(listOf("camión", "banana", "árbol"), "es"),
        )
        assertTrue(Collation.matches("Camión rojo", "camion"))
    }

    @Test
    public fun stringTableCodecAndCoverage() {
        val table =
            mapOf(
                "editor.play" to "Jugar",
                "hud.enemies" to "{count, plural, one {# enemigo} other {# enemigos}}",
            )
        val encoded = StringTableCodec.encode(table)
        assertEquals(table, StringTableCodec.decode(encoded))
        assertFailsWith<IllegalArgumentException> {
            StringTableCodec.decode("a = 1\na = 2\n")
        }

        val reference =
            mapOf(
                "a" to "Play",
                "b" to "{count, plural, one {# enemy} other {# enemies}}",
                "c" to "Hello {name}",
            )
        val target =
            mapOf(
                "a" to "Jugar",
                "b" to "{count, plural, other {# enemigos}}",
                "c" to "Hola",
                "extra" to "sobra",
            )
        val report = LocaleCoverage.report(reference, target, "es")
        assertEquals(listOf("extra"), report.extraKeys)
        assertEquals(listOf("c"), report.placeholderMismatches)
        assertEquals(listOf("b"), report.incompletePlurals)
        assertTrue(!report.isShipReady)
        val complete =
            LocaleCoverage.report(
                reference,
                mapOf(
                    "a" to "Jugar",
                    "b" to "{count, plural, one {# enemigo} many {# enemigos} other {# enemigos}}",
                    "c" to "Hola {name}",
                ),
                "es",
            )
        assertTrue(complete.isShipReady, complete.toString())
    }
}

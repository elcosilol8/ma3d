package dev.ma3d.i18n

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

public class IcuDeepTest {
    @Test
    public fun pluralOperandsPreserveTrailingZeros() {
        val operands = PluralOperands.of("1.50")
        assertEquals(1.5, operands.n)
        assertEquals(1L, operands.i)
        assertEquals(2, operands.v)
        assertEquals(1, operands.w)
        assertEquals(50L, operands.f)
        assertEquals(5L, operands.t)
        val integer = PluralOperands.of(3.0)
        assertEquals(0, integer.v)
        assertEquals(3L, integer.i)
    }

    @Test
    public fun cldrRuleExpressionEvaluatesRelations() {
        val few = "v = 0 and i % 10 = 2..4 and i % 100 != 12..14"
        assertTrue(CldrRuleExpression.evaluate(few, PluralOperands.of(3.0)))
        assertTrue(CldrRuleExpression.evaluate(few, PluralOperands.of(23.0)))
        assertEquals(false, CldrRuleExpression.evaluate(few, PluralOperands.of(13.0)))
        assertEquals(false, CldrRuleExpression.evaluate(few, PluralOperands.of(5.0)))
        assertTrue(
            CldrRuleExpression.evaluate(
                "n = 0 or n % 100 = 3..10",
                PluralOperands.of(103.0),
            ),
        )
        assertTrue(
            CldrRuleExpression.evaluate("i not in 2..4", PluralOperands.of(7.0)),
        )
    }

    @Test
    public fun ruleTableCoversManyLanguages() {
        assertTrue(CldrRuleTable.languages().size >= 35)
        assertEquals(PluralCategory.ONE, CldrRuleTable.cardinalCategory("en", 1.0))
        assertEquals(PluralCategory.OTHER, CldrRuleTable.cardinalCategory("en", 2.0))
        assertEquals(PluralCategory.ONE, CldrRuleTable.cardinalCategory("ru", 21.0))
        assertEquals(PluralCategory.FEW, CldrRuleTable.cardinalCategory("ru", 3.0))
        assertEquals(PluralCategory.MANY, CldrRuleTable.cardinalCategory("ru", 5.0))
        assertEquals(PluralCategory.MANY, CldrRuleTable.cardinalCategory("ru", 11.0))
        assertEquals(PluralCategory.ZERO, CldrRuleTable.cardinalCategory("ar", 0.0))
        assertEquals(PluralCategory.TWO, CldrRuleTable.cardinalCategory("ar", 2.0))
        assertEquals(PluralCategory.FEW, CldrRuleTable.cardinalCategory("ar", 7.0))
        assertEquals(PluralCategory.MANY, CldrRuleTable.cardinalCategory("ar", 50.0))
        assertEquals(PluralCategory.OTHER, CldrRuleTable.cardinalCategory("ja", 1.0))
        assertEquals(PluralCategory.ONE, CldrRuleTable.cardinalCategory("fr", 0.0))
        assertEquals(PluralCategory.MANY, CldrRuleTable.cardinalCategory("es", 1_000_000.0))
        assertEquals(PluralCategory.ONE, CldrRuleTable.cardinalCategory("cs", 1.0))
        assertEquals(PluralCategory.FEW, CldrRuleTable.cardinalCategory("cs", 3.0))
        assertEquals(PluralCategory.MANY, CldrRuleTable.cardinalCategory("cs", 1.5))
        assertEquals(PluralCategory.TWO, CldrRuleTable.cardinalCategory("he", 2.0))
        assertEquals(PluralCategory.OTHER, CldrRuleTable.cardinalCategory("xx", 1.0))
    }

    @Test
    public fun requiredCategoriesAndSamples() {
        assertEquals(
            setOf(
                PluralCategory.ZERO,
                PluralCategory.ONE,
                PluralCategory.TWO,
                PluralCategory.FEW,
                PluralCategory.MANY,
                PluralCategory.OTHER,
            ),
            CldrRuleTable.requiredCategories("ar"),
        )
        val samples = CldrRuleTable.samplesFor("ru")
        assertTrue(PluralCategory.ONE in samples)
        assertTrue(PluralCategory.FEW in samples)
        assertTrue(PluralCategory.MANY in samples)
        for ((category, value) in samples) {
            assertEquals(category, CldrRuleTable.cardinalCategory("ru", value))
        }
    }

    @Test
    public fun numberSkeletonParsesAndFormats() {
        val currency = NumberSkeleton.parse("::currency/USD .00")
        assertEquals("USD", currency.currencyCode)
        assertEquals(2, currency.minFractionDigits)
        val formatted = currency.format(1234.5, "en-US")
        assertTrue(formatted.contains("1,234.50"), "currency format: $formatted")

        val percent = NumberSkeleton.parse("::percent .0")
        assertTrue(percent.format(0.256, "en-US").contains("25.6"))

        val compact = NumberSkeleton.parse("::compact-short")
        assertTrue(compact.format(1_500_000.0, "en-US").contains("1.5"))

        val signed = NumberSkeleton.parse("::sign-always group-off")
        assertEquals("+1234", signed.format(1234.0, "en-US").substringBefore('.'))

        assertFailsWith<IllegalArgumentException> {
            NumberSkeleton.parse("::bogus-stem")
        }
    }

    @Test
    public fun dateTimeSkeletonMapsToPattern() {
        assertEquals("MMM d, yyyy", DateTimeSkeleton.toPattern("yMMMd"))
        assertEquals("HH:mm:ss", DateTimeSkeleton.toPattern("Hms"))
        assertEquals("EEEE", DateTimeSkeleton.toPattern("EEEE"))
        // 2026-01-15T00:00:00Z
        val text = DateTimeSkeleton.format(1_768_435_200_000L, "yMMMd", "en-US")
        assertTrue(text.contains("2026"), "date format: $text")
        assertTrue(text.contains("15"), "date format: $text")
    }

    @Test
    public fun bidiLevelsAndVisualOrder() {
        // Hebrew "שלום" + space + "123"
        val hebrew = "\u05E9\u05DC\u05D5\u05DD 123"
        assertEquals(1, BidiAlgorithm.baseLevel(hebrew))
        assertEquals(0, BidiAlgorithm.baseLevel("hello"))
        val levels = BidiAlgorithm.levels(hebrew)
        assertEquals(1, levels[0])
        assertEquals(2, levels[5], "digits inside RTL sit at level 2")
        val visual = BidiAlgorithm.visualOrder(hebrew)
        // Digits keep LTR order and appear left of the Hebrew in visual order.
        assertTrue(visual.startsWith("123"), "visual order: $visual")
        assertEquals("hello", BidiAlgorithm.visualOrder("hello"))
        assertEquals(')'.code, BidiAlgorithm.mirror('('.code))
        // Bracket inside RTL run is mirrored in visual order.
        val withBracket = "\u05E9\u05DC\u05D5\u05DD (abc)"
        assertTrue(BidiAlgorithm.visualOrder(withBracket).contains("(abc)"))
    }

    @Test
    public fun catalogValidationFindsRealProblems() {
        val source =
            mapOf(
                "enemies" to "{count, plural, one {# enemy} other {# enemies}}",
                "greeting" to "Hello {name}",
            )
        val russian =
            mapOf(
                // Missing few/many categories Russian requires.
                "enemies" to "{count, plural, one {# враг} other {# врагов}}",
                "greeting" to "Привет {nombre}",
                "extra" to "лишний ключ",
            )
        val issues =
            MessageCatalogValidation.validate(
                source,
                mapOf("ru" to russian),
            )
        val problems = issues.map { it.problem }
        assertTrue(problems.any { it.contains("missing plural categories") }, "$problems")
        assertTrue(problems.any { it.contains("placeholder mismatch") }, "$problems")
        assertTrue(problems.any { it.contains("not in source") }, "$problems")

        val complete =
            mapOf(
                "enemies" to
                    "{count, plural, one {# enemigo} many {# de enemigos} other {# enemigos}}",
                "greeting" to "Hola {name}",
            )
        val spanishIssues =
            MessageCatalogValidation.validate(source, mapOf("es" to complete))
        assertTrue(spanishIssues.isEmpty(), "complete catalog passes: $spanishIssues")
    }
}

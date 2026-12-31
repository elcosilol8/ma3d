package dev.ma3d.rotlang.stdlib

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class RegexEngineTest {
    @Test
    public fun literalsAndSearch() {
        val regex = RotRegex.compile("cat")
        val match = assertNotNull(regex.find("the cat sat"))
        assertEquals("cat", match.value)
        assertEquals(4, match.start)
        assertEquals(7, match.end)
        assertNull(regex.find("dog"))
        assertTrue(RotRegex.compile("^cat$").matches("cat"))
        assertFalse(RotRegex.compile("^cat$").matches("cats"))
    }

    @Test
    public fun characterClassesAndBuiltins() {
        assertTrue(RotRegex.compile("[a-c]+").matches("abcba"))
        assertFalse(RotRegex.compile("[^0-9]+").matches("abc1"))
        assertEquals("123", RotRegex.compile("\\d+").find("ab123cd")?.value)
        assertEquals("hello_1", RotRegex.compile("\\w+").find("  hello_1 !")?.value)
        assertTrue(RotRegex.compile("\\s").containsMatch("a b"))
        assertEquals("]", RotRegex.compile("[]]").find("a]b")?.value)
        assertEquals("-", RotRegex.compile("[a-]").find("x-y")?.value)
    }

    @Test
    public fun quantifiersGreedyAndLazy() {
        assertEquals("aaa", RotRegex.compile("a+").find("aaab")?.value)
        assertEquals("a", RotRegex.compile("a+?").find("aaab")?.value)
        assertEquals("<b>bold</b>", RotRegex.compile("<.*>").find("<b>bold</b>")?.value)
        assertEquals("<b>", RotRegex.compile("<.*?>").find("<b>bold</b>")?.value)
        assertTrue(RotRegex.compile("ab?c").matches("ac"))
        assertTrue(RotRegex.compile("ab?c").matches("abc"))
        assertEquals("aaaa", RotRegex.compile("a{2,4}").find("aaaaaa")?.value)
        assertEquals("aa", RotRegex.compile("a{2,4}?").find("aaaaaa")?.value)
        assertTrue(RotRegex.compile("a{3}").matches("aaa"))
        assertTrue(RotRegex.compile("a{2,}").matches("aaaaa"))
        assertFalse(RotRegex.compile("a{2,}").matches("a"))
        // '{' that is not a quantifier is a literal.
        assertTrue(RotRegex.compile("a{b}").matches("a{b}"))
    }

    @Test
    public fun alternationAndGroups() {
        val regex = RotRegex.compile("(cat|dog)s?")
        val match = assertNotNull(regex.find("hot dogs"))
        assertEquals("dogs", match.value)
        assertEquals("dog", match.group(1))
        val date = RotRegex.compile("(?<year>\\d{4})-(?<month>\\d{2})-(?<day>\\d{2})")
        val parsed = assertNotNull(date.find("on 2026-12-31 ok"))
        assertEquals("2026", parsed.namedGroup("year", date.groupNames))
        assertEquals("12", parsed.namedGroup("month", date.groupNames))
        assertEquals("31", parsed.namedGroup("day", date.groupNames))
        assertEquals(3, date.groupCount)
        val nonCapturing = RotRegex.compile("(?:ab)+c")
        assertEquals(0, nonCapturing.groupCount)
        assertTrue(nonCapturing.matches("ababc"))
        // Unmatched optional group is null.
        val optional = RotRegex.compile("(a)(b)?").find("a")
        assertNull(optional?.group(2))
    }

    @Test
    public fun anchorsBoundariesAndFlags() {
        assertEquals("word", RotRegex.compile("\\bword\\b").find("a word here")?.value)
        assertNull(RotRegex.compile("\\bword\\b").find("swordfish"))
        assertTrue(RotRegex.compile("HELLO", "i").matches("hello"))
        assertTrue(RotRegex.compile("[a-f]+", "i").matches("AbCdEf"))
        assertFalse(RotRegex.compile("a.b").matches("a\nb"))
        assertTrue(RotRegex.compile("a.b", "s").matches("a\nb"))
        val multiline = RotRegex.compile("^b", "m")
        assertNotNull(multiline.find("a\nb"))
        assertNull(RotRegex.compile("^b").find("a\nb"))
    }

    @Test
    public fun findAllReplaceSplit() {
        val numbers = RotRegex.compile("\\d+")
        assertEquals(
            listOf("12", "3", "456"),
            numbers.findAll("a12 b3 c456").map { it.value },
        )
        assertEquals("a# b# c#", numbers.replaceAll("a12 b3 c456", "#"))
        val swap = RotRegex.compile("(\\w+)@(\\w+)")
        assertEquals("host at user", swap.replaceAll("user@host", "$2 at $1"))
        assertEquals(
            listOf("a", "b", "c"),
            RotRegex.compile(",\\s*").split("a, b,c"),
        )
        assertEquals(
            listOf("a", "b,c"),
            RotRegex.compile(",\\s*").split("a, b,c", limit = 2),
        )
        // Empty matches advance instead of looping forever.
        assertEquals(4, RotRegex.compile("x*").findAll("abc").size)
    }

    @Test
    public fun escapesAndHex() {
        assertTrue(RotRegex.compile("a\\.b").matches("a.b"))
        assertFalse(RotRegex.compile("a\\.b").matches("axb"))
        assertTrue(RotRegex.compile("\\x41\\u0042").matches("AB"))
        assertTrue(RotRegex.compile("tab\\there").matches("tab\there"))
        assertEquals("a\\.b\\*c", RotRegex.escape("a.b*c"))
        assertTrue(RotRegex.compile(RotRegex.escape("1+1=2?")).matches("1+1=2?"))
    }

    @Test
    public fun syntaxErrorsAreReported() {
        assertFailsWith<RegexSyntaxException> { RotRegex.compile("(abc") }
        assertFailsWith<RegexSyntaxException> { RotRegex.compile("[abc") }
        assertFailsWith<RegexSyntaxException> { RotRegex.compile("*abc") }
        assertFailsWith<RegexSyntaxException> { RotRegex.compile("a\\") }
        assertFailsWith<RegexSyntaxException> { RotRegex.compile("(a)\\1") }
        assertFailsWith<RegexSyntaxException> { RotRegex.compile("[z-a]") }
        assertFailsWith<IllegalArgumentException> { RotRegex.compile("a", "x") }
    }

    @Test
    public fun noCatastrophicBacktracking() {
        // Classic exponential case for backtrackers; Pike VM stays linear.
        val regex = RotRegex.compile("(a+)+$")
        val text = "a".repeat(40) + "b"
        val started = System.nanoTime()
        assertNull(regex.find(text))
        val elapsedMillis = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMillis < 1000, "took ${elapsedMillis}ms")
        assertTrue(regex.matches("a".repeat(40)))
    }

    @Test
    public fun differentialAgainstKotlinRegex() {
        // Property-style check: our engine agrees with java.util.regex on a
        // battery of patterns/inputs (leftmost-first semantics).
        val patterns =
            listOf(
                "a+b*",
                "(ab|a)(b|c)*",
                "\\d{2,3}",
                "[^aeiou]+",
                "x?y+z",
                "(foo|foobar|fo)",
                "a{1,3}b",
                "\\w+@\\w+\\.com",
                "^[A-Z][a-z]*$",
                "(.)(.)\\2",
            ).dropLast(1) // backreference intentionally unsupported
        val inputs =
            listOf(
                "aaabbb",
                "abcbc",
                "12345",
                "bcdfg",
                "yyz",
                "foobar",
                "aab",
                "user@mail.com",
                "Hello",
                "",
                "xyz",
                "aaaa",
                "fo",
            )
        for (pattern in patterns) {
            val ours = RotRegex.compile(pattern)
            val theirs = Regex(pattern)
            for (input in inputs) {
                val ourMatch = ours.find(input)
                val theirMatch = theirs.find(input)
                assertEquals(
                    theirMatch?.value,
                    ourMatch?.value,
                    "pattern=$pattern input=$input",
                )
                assertEquals(
                    theirMatch?.range?.first,
                    ourMatch?.start,
                    "pattern=$pattern input=$input",
                )
            }
        }
    }

    @Test
    public fun fuzzRandomPatternsDoNotCrash() {
        val rng = kotlin.random.Random(1234)
        val alphabet = "abc01.*+?|()[]{}^$\\dws-"
        repeat(500) {
            val pattern =
                (1..rng.nextInt(1, 14))
                    .map { alphabet[rng.nextInt(alphabet.length)] }
                    .joinToString("")
            try {
                val regex = RotRegex.compile(pattern)
                regex.find("abc012 aabbc")
                regex.findAll("aaaa")
            } catch (expected: RegexSyntaxException) {
                // Invalid random patterns are fine; crashes are not.
                assertTrue(expected.position >= 0)
            }
        }
    }
}

package dev.ma3d.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

public class JsonParserTest {
    private fun parse(text: String): JsonValue =
        when (val result = JsonParser.parse(text)) {
            is JsonParser.Result.Ok -> result.value
            is JsonParser.Result.Failed -> fail("parse failed for $text: ${result.message} at ${result.offset}")
        }

    private fun parseFails(text: String): JsonParser.Result.Failed =
        when (val result = JsonParser.parse(text)) {
            is JsonParser.Result.Ok -> fail("expected parse failure for $text, got ${result.value}")
            is JsonParser.Result.Failed -> result
        }

    @Test
    public fun parsesScalarsAndNesting() {
        assertEquals(JsonValue.Null, parse("null"))
        assertEquals(JsonValue.Bool(true), parse(" true "))
        assertEquals(JsonValue.Bool(false), parse("false"))
        assertEquals(JsonValue.Num(42), parse("42"))
        assertEquals(JsonValue.Num(-7), parse("-7"))
        assertEquals(JsonValue.Real(1.5), parse("1.5"))
        assertEquals(JsonValue.Real(1000.0), parse("1e3"))
        assertEquals(JsonValue.Str("hola"), parse("\"hola\""))
        val nested = parse("""{"a":[1,{"b":"c"}], "d":{}}""")
        assertEquals(
            "c",
            nested
                .member("a")
                ?.asArray()
                ?.get(1)
                ?.member("b")
                ?.asString(),
        )
        assertEquals(JsonValue.Obj(emptyList()), nested.member("d"))
        assertNull(nested.member("missing"))
        assertNull(JsonValue.Str("x").member("a"))
    }

    @Test
    public fun roundTripsThroughWriter() {
        val samples =
            listOf(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"capabilities":{}}}""",
                """[1,2.5,"tres",true,false,null,{"nested":["a","b"]}]""",
                "\"escapes: \\\" \\\\ \\n \\t \\u00e9\"",
                """{"empty":"","arr":[],"obj":{},"zero":0,"neg":-0.25}""",
            )
        for (sample in samples) {
            val value = parse(sample)
            assertEquals(value, parse(value.render()), "round trip of $sample")
        }
    }

    @Test
    public fun stringEscapesAndSurrogatePairs() {
        assertEquals("a\"b\\c/d\b\u000C\n\r\t", parse("\"a\\\"b\\\\c\\/d\\b\\f\\n\\r\\t\"").asString())
        assertEquals("é", parse("\"\\u00e9\"").asString())
        // U+1F600 as a surrogate pair escape.
        assertEquals("\uD83D\uDE00", parse("\"\\ud83d\\ude00\"").asString())
        assertEquals(2, parse("\"\\ud83d\\ude00\"").asString()?.length)
        parseFails("\"\\ud83d alone\"")
        parseFails("\"\\ude00\"")
        parseFails("\"bad \\x escape\"")
        parseFails("\"unterminated")
        parseFails("\"control\u0001char\"")
    }

    @Test
    public fun rejectsMalformedJson() {
        parseFails("")
        parseFails("{")
        parseFails("[1,]")
        parseFails("""{"a":1,}""")
        parseFails("""{"a" 1}""")
        parseFails("{a:1}")
        parseFails("'single'")
        parseFails("01")
        parseFails("1.")
        parseFails("-")
        parseFails("tru")
        parseFails("nulll")
        parseFails("{} extra")
        parseFails("[1 2]")
        parseFails("1e")
        parseFails("+1")
        parseFails(".5")
    }

    @Test
    public fun duplicateKeysKeepLastValueAndFirstOrder() {
        val value = parse("""{"a":1,"b":2,"a":3}""")
        assertEquals(JsonValue.Num(3), value.member("a"))
        val keys = (value as JsonValue.Obj).entries.map { it.first }
        assertEquals(listOf("a", "b"), keys)
    }

    @Test
    public fun depthLimitAndErrorLocation() {
        val deep = "[".repeat(JsonParser.MAX_DEPTH + 10) + "]".repeat(JsonParser.MAX_DEPTH + 10)
        val failure = parseFails(deep)
        assertTrue("nested" in failure.message)
        val located = parseFails("{\n  \"a\": nope\n}")
        assertEquals("2:8", located.locationIn("{\n  \"a\": nope\n}"))
    }

    @Test
    public fun integerAccessors() {
        assertEquals(5, JsonValue.Num(5).asInt())
        assertEquals(5, JsonValue.Real(5.0).asInt())
        assertNull(JsonValue.Real(5.5).asInt())
        assertNull(JsonValue.Num(Long.MAX_VALUE).asInt())
        assertEquals(true, JsonValue.Bool(true).asBoolean())
        assertNull(JsonValue.Num(1).asBoolean())
        // Big integers beyond Long degrade to Real instead of failing.
        assertTrue(parse("123456789012345678901234567890") is JsonValue.Real)
    }
}

package dev.ma3d.rotlang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

public class ValuesJsonTest {
    private fun map(vararg entries: Pair<String, RotValue>): RotValue.MapValue = RotValue.MapValue(linkedMapOf(*entries))

    @Test
    public fun renderCoversEveryVariant() {
        assertEquals("null", RotValues.render(RotValue.NullValue))
        assertEquals("true", RotValues.render(RotValue.BoolValue(true)))
        assertEquals("42", RotValues.render(RotValue.IntValue(42)))
        assertEquals("1.5", RotValues.render(RotValue.FloatValue(1.5)))
        assertEquals("hi", RotValues.render(RotValue.StringValue("hi")))
        assertEquals("\"hi\"", RotValues.debug(RotValue.StringValue("hi")))
        assertEquals(
            "[1, x, null]",
            RotValues.render(
                RotValue.ListValue(
                    listOf(
                        RotValue.IntValue(1),
                        RotValue.StringValue("x"),
                        RotValue.NullValue,
                    ),
                ),
            ),
        )
        assertEquals(
            "{name: Ada, hp: 30}",
            RotValues.render(
                map(
                    "name" to RotValue.StringValue("Ada"),
                    "hp" to RotValue.IntValue(30),
                ),
            ),
        )
        assertEquals(
            "<fn counter>",
            RotValues.render(RotValue.FunctionValue("counter", emptyList())),
        )
    }

    @Test
    public fun deepEqualsCrossesNumericTypes() {
        assertTrue(RotValues.deepEquals(RotValue.IntValue(2), RotValue.FloatValue(2.0)))
        assertFalse(RotValues.deepEquals(RotValue.IntValue(2), RotValue.FloatValue(2.5)))
        assertTrue(
            RotValues.deepEquals(
                map("a" to RotValue.ListValue(listOf(RotValue.IntValue(1)))),
                map("a" to RotValue.ListValue(listOf(RotValue.FloatValue(1.0)))),
            ),
        )
        assertFalse(RotValues.deepEquals(RotValue.NullValue, RotValue.UnitValue))
    }

    @Test
    public fun compareDefinesTotalOrder() {
        val values =
            listOf(
                RotValue.StringValue("b"),
                RotValue.IntValue(3),
                RotValue.NullValue,
                RotValue.BoolValue(true),
                RotValue.FloatValue(1.5),
                RotValue.StringValue("a"),
            )
        val sorted = values.sortedWith { a, b -> RotValues.compare(a, b) }
        assertEquals(
            listOf("null", "true", "1.5", "3", "a", "b"),
            sorted.map { RotValues.render(it) },
        )
    }

    @Test
    public fun stableHashIsDeterministicAndStructural() {
        val a = map("x" to RotValue.ListValue(listOf(RotValue.IntValue(1))))
        val b = map("x" to RotValue.ListValue(listOf(RotValue.IntValue(1))))
        assertEquals(RotValues.stableHash(a), RotValues.stableHash(b))
        assertTrue(
            RotValues.stableHash(a) !=
                RotValues.stableHash(map("x" to RotValue.IntValue(2))),
        )
    }

    @Test
    public fun coercions() {
        assertEquals(3.0, RotValues.asDouble(RotValue.IntValue(3)))
        assertEquals(3L, RotValues.asLong(RotValue.FloatValue(3.0)))
        assertNull(RotValues.asLong(RotValue.FloatValue(3.9)))
        assertNull(RotValues.asDouble(RotValue.StringValue("3")))
        assertTrue(RotValues.truthy(RotValue.IntValue(1)))
        assertTrue(RotValues.truthy(RotValue.IntValue(0)))
        assertTrue(RotValues.truthy(RotValue.StringValue("")))
        assertFalse(RotValues.truthy(RotValue.NullValue))
        assertTrue(RotValues.truthy(RotValue.ListValue(listOf(RotValue.IntValue(0)))))
    }

    @Test
    public fun depthAndLeaves() {
        val value =
            map(
                "a" to
                    RotValue.ListValue(
                        listOf(RotValue.IntValue(1), RotValue.ListValue(listOf(RotValue.IntValue(2)))),
                    ),
            )
        assertEquals(4, RotValues.depth(value))
        assertEquals(2, RotValues.leafCount(value))
        assertEquals(1, RotValues.depth(RotValue.IntValue(1)))
    }

    @Test
    public fun pathsGetSetRemove() {
        val root =
            map(
                "player" to
                    map(
                        "hp" to RotValue.IntValue(30),
                        "items" to
                            RotValue.ListValue(
                                listOf(map("name" to RotValue.StringValue("sword"))),
                            ),
                    ),
            )
        assertEquals(RotValue.IntValue(30), RotValues.getPath(root, "player.hp"))
        assertEquals(
            RotValue.StringValue("sword"),
            RotValues.getPath(root, "player.items[0].name"),
        )
        assertNull(RotValues.getPath(root, "player.mana"))
        assertNull(RotValues.getPath(root, "player.items[9]"))
        val updated = RotValues.setPath(root, "player.hp", RotValue.IntValue(10))!!

        assertEquals(RotValue.IntValue(10), RotValues.getPath(updated, "player.hp"))
        // Original is immutable.
        assertEquals(RotValue.IntValue(30), RotValues.getPath(root, "player.hp"))
        val created = RotValues.setPath(root, "player.stats.level", RotValue.IntValue(3))!!
        assertEquals(RotValue.IntValue(3), RotValues.getPath(created, "player.stats.level"))
        val removed = RotValues.removePath(root, "player.hp")!!
        assertNull(RotValues.getPath(removed, "player.hp"))
    }

    @Test
    public fun kotlinConversionRoundTrip() {
        val kotlin =
            mapOf<String, Any?>(
                "name" to "Ada",
                "scores" to listOf(1, 2.5, true, null),
            )
        val rot = RotValues.fromKotlin(kotlin)
        assertEquals(kotlin["name"], (RotValues.toKotlin(rot) as Map<*, *>)["name"])
        val scores = (RotValues.toKotlin(rot) as Map<*, *>)["scores"] as List<*>
        assertEquals(1L, scores[0])
        assertEquals(2.5, scores[1])
        assertEquals(true, scores[2])
        assertNull(scores[3])
    }

    @Test
    public fun mergeAndDeepMerge() {
        val base =
            map(
                "a" to RotValue.IntValue(1),
                "nested" to map("x" to RotValue.IntValue(1), "y" to RotValue.IntValue(2)),
            )
        val overlay =
            map(
                "b" to RotValue.IntValue(2),
                "nested" to map("y" to RotValue.IntValue(9)),
            )
        val shallow = RotValues.merge(base, overlay) as RotValue.MapValue
        assertEquals(RotValue.IntValue(9), RotValues.getPath(shallow, "nested.y"))
        assertNull(RotValues.getPath(shallow, "nested.x"))
        val deep = RotValues.deepMerge(base, overlay)
        assertEquals(RotValue.IntValue(1), RotValues.getPath(deep, "nested.x"))
        assertEquals(RotValue.IntValue(9), RotValues.getPath(deep, "nested.y"))
        assertEquals(RotValue.IntValue(2), RotValues.getPath(deep, "b"))
    }

    @Test
    public fun diffReportsChangedPaths() {
        val a = map("x" to RotValue.IntValue(1), "y" to RotValue.IntValue(2))
        val b = map("x" to RotValue.IntValue(1), "y" to RotValue.IntValue(3), "z" to RotValue.IntValue(4))
        assertEquals(listOf("y", "z"), RotValues.diffPaths(a, b))
        assertEquals(emptyList(), RotValues.diffPaths(a, a))
    }

    @Test
    public fun jsonParsesAllShapes() {
        val parsed =
            (
                RotJson.parse(
                    """{"name":"Ada","hp":30,"ratio":1.5,"alive":true,"pet":null,"items":[1,"x"]}""",
                ) as RotJson.ParseResult.Ok
            ).value
        val root = parsed as RotValue.MapValue
        assertEquals(RotValue.StringValue("Ada"), root.entries["name"])
        assertEquals(RotValue.IntValue(30), root.entries["hp"])
        assertEquals(RotValue.FloatValue(1.5), root.entries["ratio"])
        assertEquals(RotValue.BoolValue(true), root.entries["alive"])
        assertEquals(RotValue.NullValue, root.entries["pet"])
        assertEquals(
            RotValue.ListValue(listOf(RotValue.IntValue(1), RotValue.StringValue("x"))),
            root.entries["items"],
        )
    }

    @Test
    public fun jsonStringifyRoundTrips() {
        val value =
            map(
                "text" to RotValue.StringValue("line\nbreak \"quoted\" \\ tab\t"),
                "list" to
                    RotValue.ListValue(
                        listOf(RotValue.IntValue(-3), RotValue.FloatValue(0.25)),
                    ),
                "empty" to RotValue.MapValue(emptyMap()),
            )
        val json = RotJson.stringify(value)
        assertEquals(value, (RotJson.parse(json) as RotJson.ParseResult.Ok).value)
        val pretty = RotJson.pretty(value)
        assertEquals(value, (RotJson.parse(pretty) as RotJson.ParseResult.Ok).value)
        assertTrue(pretty.contains("\n"))
    }

    @Test
    public fun jsonErrorsAreStructured() {
        val result = RotJson.parse("{not json}")
        assertTrue(result is RotJson.ParseResult.Failed)
        val error = (result as RotJson.ParseResult.Failed).error
        assertTrue(error.line >= 1)
        assertTrue(error.toString().contains("JSON error"))
        assertTrue(RotJson.parse("[1,2") is RotJson.ParseResult.Failed)
        assertTrue(RotJson.parse("01") is RotJson.ParseResult.Failed)
        assertTrue(RotJson.parse("\"unterminated") is RotJson.ParseResult.Failed)
    }

    @Test
    public fun jsonUnicodeEscapesAndSurrogates() {
        assertEquals(RotValue.StringValue("Aé"), (RotJson.parse("\"\\u0041\\u00e9\"") as RotJson.ParseResult.Ok).value)
        val emoji = (RotJson.parse("\"\\ud83d\\ude00\"") as RotJson.ParseResult.Ok).value as RotValue.StringValue
        assertEquals("😀", emoji.value)
        assertEquals("\"a\\nb\"", RotJson.quote("a\nb"))
    }

    @Test
    public fun jsonPointer() {
        val root = (RotJson.parse("""{"a":{"b":[10,20]},"x/y":1,"m~n":2}""") as RotJson.ParseResult.Ok).value
        assertEquals(RotValue.IntValue(20), RotJson.pointer(root, "/a/b/1"))
        assertEquals(RotValue.IntValue(1), RotJson.pointer(root, "/x~1y"))
        assertEquals(RotValue.IntValue(2), RotJson.pointer(root, "/m~0n"))
        assertEquals(root, RotJson.pointer(root, ""))
        assertNull(RotJson.pointer(root, "/missing"))
        assertNull(RotJson.pointer(root, "no-slash"))
    }

    @Test
    public fun jsonNumbers() {
        assertEquals(RotValue.IntValue(-42), (RotJson.parse("-42") as RotJson.ParseResult.Ok).value)
        assertEquals(RotValue.FloatValue(1000.0), (RotJson.parse("1e3") as RotJson.ParseResult.Ok).value)
        assertEquals(RotValue.FloatValue(-0.5), (RotJson.parse("-0.5") as RotJson.ParseResult.Ok).value)
        assertEquals("42", RotJson.stringify(RotValue.IntValue(42)))
        assertEquals("null", RotJson.stringify(RotValue.NullValue))
    }
}

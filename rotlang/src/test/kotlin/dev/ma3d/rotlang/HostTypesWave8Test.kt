package dev.ma3d.rotlang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Wave 8 host-boundary depth: rich declared type names
 * (nullable/union/parameterised/declared) checked and coerced at
 * call time, option encoding shared with std/option, and the
 * accumulating outcome combinators.
 */
public class HostTypesWave8Test {
    @Test
    public fun richTypeNamesMatchElementWise() {
        assertTrue(rotTypeMatches("Int", RotValue.IntValue(1)))
        assertTrue(rotTypeMatches("Float", RotValue.IntValue(1)))
        assertFalse(rotTypeMatches("Int", RotValue.FloatValue(1.0)))
        assertTrue(rotTypeMatches("String?", RotValue.NullValue))
        assertTrue(rotTypeMatches("String?", RotValue.StringValue("x")))
        assertFalse(rotTypeMatches("String?", RotValue.IntValue(1)))
        assertTrue(rotTypeMatches("Int | String", RotValue.StringValue("x")))
        assertFalse(rotTypeMatches("Int | String", RotValue.BoolValue(true)))
        assertTrue(
            rotTypeMatches(
                "List<Int>",
                RotValue.ListValue(listOf(RotValue.IntValue(1), RotValue.IntValue(2))),
            ),
        )
        assertFalse(
            rotTypeMatches(
                "List<Int>",
                RotValue.ListValue(listOf(RotValue.IntValue(1), RotValue.StringValue("x"))),
            ),
        )
        assertTrue(
            rotTypeMatches(
                "Map<String, Float>",
                RotValue.MapValue(mapOf("hp" to RotValue.IntValue(10))),
            ),
        )
        assertTrue(
            rotTypeMatches(
                "List<List<Int>>",
                RotValue.ListValue(
                    listOf(RotValue.ListValue(listOf(RotValue.IntValue(1)))),
                ),
            ),
        )
        assertTrue(
            rotTypeMatches(
                "(Int) -> Bool",
                RotValue.FunctionValue("main", emptyList()),
            ),
        )
        assertFalse(rotTypeMatches("(Int) -> Bool", RotValue.IntValue(1)))
    }

    @Test
    public fun declaredTypeNamesMatchTaggedMaps() {
        val player =
            RotValue.MapValue(
                linkedMapOf(
                    "type" to RotValue.StringValue("Player"),
                    "hp" to RotValue.IntValue(30),
                ),
            )
        val circle =
            RotValue.MapValue(
                linkedMapOf(
                    "type" to RotValue.StringValue("Circle"),
                    "\$super" to RotValue.StringValue("Shape"),
                ),
            )
        val audio =
            RotValue.MapValue(
                linkedMapOf("type" to RotValue.StringValue("object:Audio")),
            )
        assertTrue(rotTypeMatches("Player", player))
        assertTrue(rotTypeMatches("Shape", circle))
        assertTrue(rotTypeMatches("Audio", audio))
        assertFalse(rotTypeMatches("Enemy", player))
        assertFalse(rotTypeMatches("Player", RotValue.IntValue(1)))
    }

    @Test
    public fun coercionWidensNestedIntsToFloats() {
        assertEquals(
            RotValue.ListValue(
                listOf(RotValue.FloatValue(1.0), RotValue.FloatValue(2.5)),
            ),
            coerceRotValue(
                "List<Float>",
                RotValue.ListValue(
                    listOf(RotValue.IntValue(1), RotValue.FloatValue(2.5)),
                ),
            ),
        )
        assertEquals(
            RotValue.MapValue(mapOf("hp" to RotValue.FloatValue(10.0))),
            coerceRotValue(
                "Map<String, Float>",
                RotValue.MapValue(mapOf("hp" to RotValue.IntValue(10))),
            ),
        )
        assertEquals(
            RotValue.FloatValue(3.0),
            coerceRotValue("Float?", RotValue.IntValue(3)),
        )
        assertEquals(
            RotValue.NullValue,
            coerceRotValue("Float?", RotValue.NullValue),
        )
        assertEquals(
            RotValue.StringValue("x"),
            coerceRotValue("Int | String", RotValue.StringValue("x")),
        )
    }

    @Test
    public fun registryChecksRichSignaturesAtCallTime() {
        val registry = HostRegistry()
        var received: List<RotValue> = emptyList()
        registry.register(
            HostSignature(
                "setWaypoints",
                listOf(
                    HostParameter("points", "List<Float>"),
                    HostParameter("label", "String?"),
                ),
                "Int",
            ),
        ) { args ->
            received = args
            RotValue.IntValue((args[0] as RotValue.ListValue).values.size.toLong())
        }
        val ok =
            registry.call(
                "setWaypoints",
                listOf(
                    RotValue.ListValue(listOf(RotValue.IntValue(1), RotValue.IntValue(2))),
                    RotValue.NullValue,
                ),
            )
        assertTrue(ok is HostResult.Ok, "$ok")
        assertEquals(
            RotValue.ListValue(
                listOf(RotValue.FloatValue(1.0), RotValue.FloatValue(2.0)),
            ),
            received[0],
        )
        val bad =
            registry.call(
                "setWaypoints",
                listOf(
                    RotValue.ListValue(listOf(RotValue.StringValue("x"))),
                    RotValue.NullValue,
                ),
            )
        assertTrue(bad is HostResult.Err, "$bad")
        assertTrue(
            (bad as HostResult.Err).error.message.contains("List<Float>"),
            bad.error.message,
        )
    }

    @Test
    public fun optionEncodingRoundTrips() {
        val some = RotOption.Some<RotValue>(RotValue.IntValue(42))
        assertEquals(some, rotOptionFromRotValue(some.toRotValue()))
        val none = RotOption.None
        assertEquals(
            RotOption.None,
            rotOptionFromRotValue(none.toRotValue()),
        )
        assertEquals(
            null,
            rotOptionFromRotValue(RotValue.StringValue("junk")),
        )
        // The map shape scripts see from std/option.
        val encoded = some.toRotValue() as RotValue.MapValue
        assertEquals(RotValue.BoolValue(true), encoded.entries["some"])
        assertEquals(RotValue.IntValue(42), encoded.entries["value"])
    }

    @Test
    public fun outcomeCombinatorsAccumulateAndPartition() {
        val outcomes =
            listOf(
                rotOk(1),
                rotErr<Int>("validation.bad", "first"),
                rotOk(3),
                rotErr<Int>("validation.worse", "second"),
            )
        val (values, errors) = partitionOutcomes(outcomes)
        assertEquals(listOf(1, 3), values)
        assertEquals(
            listOf("validation.bad", "validation.worse"),
            errors.map { it.code },
        )
        assertEquals(rotOk(1), firstOkOutcome(outcomes))
        val allBad =
            firstOkOutcome(
                listOf(
                    rotErr<Int>("validation.bad", "first"),
                    rotErr<Int>("validation.worse", "second"),
                ),
            )
        assertTrue(allBad is RotResult.Err)
        assertEquals(
            "validation.worse",
            (allBad as RotResult.Err).error.code,
        )

        val accumulated =
            listOf(1, -1, 3, -4).traverseOutcomeAccumulating { value ->
                if (value > 0) {
                    rotOk(value * 10)
                } else {
                    rotErr("validation.negative", "negative $value")
                }
            }
        assertTrue(accumulated is RotResult.Err)
        val error = (accumulated as RotResult.Err).error
        assertEquals("validation.multiple", error.code)
        assertEquals(RotValue.IntValue(2), error.details["count"])

        val zipped =
            zipOutcomes3(rotOk(1), rotOk("a"), rotOk(true)) { n, s, b ->
                "$n$s$b"
            }
        assertEquals(rotOk("1atrue"), zipped)
    }

    @Test
    public fun errorCodeShapeIsValidated() {
        assertTrue(isValidRotErrorCode("net.peer_unknown"))
        assertTrue(isValidRotErrorCode("validation.type_mismatch"))
        assertFalse(isValidRotErrorCode("Net.PeerUnknown"))
        assertFalse(isValidRotErrorCode("peer_unknown"))
        assertFalse(isValidRotErrorCode("net..peer"))
        assertFalse(isValidRotErrorCode(""))
    }

    @Test
    public fun checkRotTypeUsesRichGrammar() {
        assertTrue(
            checkRotType(
                RotValue.ListValue(listOf(RotValue.IntValue(1))),
                "List<Int>",
                "test",
            ) is RotResult.Ok,
        )
        assertTrue(
            checkRotType(RotValue.NullValue, "String?", "test") is RotResult.Ok,
        )
        assertTrue(
            checkRotType(RotValue.BoolValue(true), "Int | String", "test")
                is RotResult.Err,
        )
    }
}

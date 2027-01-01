package dev.ma3d.rotlang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Typed errors as data: encoding, combinators, accumulating validation. */
public class TypedResultsTest {
    @Test
    public fun okAndErrEncodeToCanonicalResultMaps() {
        val ok = RotResult.Ok(RotValue.IntValue(7)).toRotValue() as RotValue.MapValue
        assertEquals(RotValue.BoolValue(true), ok.entries["ok"])
        assertEquals(RotValue.IntValue(7), ok.entries["value"])
        assertEquals(RotValue.NullValue, ok.entries["error"])

        val err =
            RotResult
                .Err(RotError("net.peer_unknown", "no such peer"))
                .toRotValue() as RotValue.MapValue
        assertEquals(RotValue.BoolValue(false), err.entries["ok"])
        val error = err.entries["error"] as RotValue.MapValue
        assertEquals(RotValue.StringValue("net.peer_unknown"), error.entries["code"])
    }

    @Test
    public fun resultMapsRoundTrip() {
        val original: RotOutcome<RotValue> =
            RotResult.Err(
                RotError(
                    "asset.checksum_mismatch",
                    "bad bytes",
                    mapOf("expected" to RotValue.StringValue("abc")),
                ),
            )
        val decoded = rotOutcomeFromRotValue(original.toRotValue())
        assertEquals(original, decoded)
        assertTrue(isRotOutcome(original.toRotValue()))
        assertFalse(isRotOutcome(RotValue.IntValue(1)))
        assertNull(rotOutcomeFromRotValue(RotValue.MapValue(mapOf("ok" to RotValue.IntValue(1)))))
    }

    @Test
    public fun combinatorsComposeWithoutExceptions() {
        val ok: RotOutcome<Int> = rotOk(20)
        assertEquals(42, ok.map { it + 22 }.valueOrNull())
        assertEquals(20, ok.ensure(RotError.of("x.y", "no")) { it > 10 }.valueOrNull())
        assertFalse(ok.ensure(RotError.of("x.y", "no")) { it > 100 }.isOk)

        val failed: RotOutcome<Int> = rotErr("net.offline", "offline")
        assertEquals(5, failed.recover { rotOk(5) }.valueOrNull())
        assertEquals("joining: offline", failed.context("joining").errorOrNull()?.message)
        assertEquals("net", failed.errorOrNull()?.namespace)

        val zipped = zipOutcomes(rotOk(2), rotOk(3)) { a, b -> a * b }
        assertEquals(6, zipped.valueOrNull())
        val zipFailed = zipOutcomes(rotOk(2), rotErr<Int>("a.b", "bad")) { a, b -> a * b }
        assertEquals("a.b", zipFailed.errorOrNull()?.code)
    }

    @Test
    public fun traverseIsFailFastAndSequenceCollapses() {
        val doubled = listOf(1, 2, 3).traverseOutcome { rotOk(it * 2) }
        assertEquals(listOf(2, 4, 6), doubled.valueOrNull())

        val failed =
            listOf(1, -1, 3).traverseOutcome {
                if (it < 0) rotErr("validation.negative", "negative") else rotOk(it)
            }
        assertEquals("validation.negative", failed.errorOrNull()?.code)

        val sequenced = listOf(rotOk(1), rotOk(2)).sequenceOutcome()
        assertEquals(listOf(1, 2), sequenced.valueOrNull())
    }

    @Test
    public fun validatorAccumulatesEveryProblem() {
        val validator = RotValidator()
        validator.checkArgument(false, "name", "must not be blank")
        validator.checkArgument(true, "size", "must be positive")
        validator.absorb(rotErr<Int>("net.offline", "offline"))
        assertFalse(validator.isValid)
        assertEquals(2, validator.errorCount)
        val finished = validator.finish(42)
        assertEquals("validation.multiple", finished.errorOrNull()?.code)
        val details = finished.errorOrNull()?.details
        assertEquals(RotValue.IntValue(2), details?.get("count"))

        val single = RotValidator()
        single.check(false, RotError.notFound("peer", "9"))
        assertEquals("validation.not_found", single.finish(1).errorOrNull()?.code)
        assertTrue(RotValidator().finish().isOk)
    }

    @Test
    public fun typeCheckingHonoursFloatCoercion() {
        assertTrue(checkRotType(RotValue.IntValue(3), "Float", "x").isOk)
        assertTrue(checkRotType(RotValue.NullValue, "Any", "x").isOk)
        val mismatch = checkRotType(RotValue.StringValue("s"), "Int", "hp")
        assertEquals("validation.type_mismatch", mismatch.errorOrNull()?.code)

        val arity = checkRotTypes(listOf(RotValue.IntValue(1)), listOf("Int", "Int"), "rpc")
        assertEquals("validation.arity", arity.errorOrNull()?.code)
        val all =
            checkRotTypes(
                listOf(RotValue.IntValue(1), RotValue.StringValue("a")),
                listOf("Float", "String"),
                "rpc",
            )
        assertTrue(all.isOk)
    }

    @Test
    public fun errorDetailsAreStructuredAndCopied() {
        val error =
            RotError
                .limitExceeded("players", 8)
                .withDetail("session", RotValue.StringValue("lobby"))
        assertEquals(RotValue.IntValue(8), error.details["limit"])
        assertEquals(RotValue.StringValue("lobby"), error.details["session"])
        val decoded = RotError.fromRotValue(error.toRotValue())
        assertEquals(error, decoded)
        assertNull(RotError.fromRotValue(RotValue.StringValue("nope")))
    }
}

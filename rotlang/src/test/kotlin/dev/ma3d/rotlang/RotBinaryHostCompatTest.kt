package dev.ma3d.rotlang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/** Wave 9: canonical binary value codec and host API compatibility. */
public class RotBinaryHostCompatTest {
    private fun roundTrip(value: RotValue): RotValue {
        val encoded =
            when (val result = RotBinary.encode(value)) {
                is RotResult.Ok -> result.value
                is RotResult.Err -> fail("encode failed: ${result.error}")
            }
        return when (val result = RotBinary.decode(encoded)) {
            is RotResult.Ok -> result.value
            is RotResult.Err -> fail("decode failed: ${result.error}")
        }
    }

    private fun encodeError(value: RotValue): RotError =
        when (val result = RotBinary.encode(value)) {
            is RotResult.Ok -> fail("encode unexpectedly succeeded")
            is RotResult.Err -> result.error
        }

    private fun decodeError(frame: ByteArray): RotError =
        when (val result = RotBinary.decode(frame)) {
            is RotResult.Ok -> fail("decode unexpectedly succeeded with ${result.value}")
            is RotResult.Err -> result.error
        }

    @Test
    public fun `scalars round trip exactly`() {
        val values =
            listOf(
                RotValue.NullValue,
                RotValue.UnitValue,
                RotValue.BoolValue(true),
                RotValue.BoolValue(false),
                RotValue.IntValue(0),
                RotValue.IntValue(-1),
                RotValue.IntValue(63),
                RotValue.IntValue(64),
                RotValue.IntValue(Long.MAX_VALUE),
                RotValue.IntValue(Long.MIN_VALUE),
                RotValue.FloatValue(0.0),
                RotValue.FloatValue(-0.0),
                RotValue.FloatValue(3.141592653589793),
                RotValue.FloatValue(Double.POSITIVE_INFINITY),
                RotValue.FloatValue(Double.NEGATIVE_INFINITY),
                RotValue.StringValue(""),
                RotValue.StringValue("hola ñandú 🎮"),
            )
        for (value in values) assertEquals(value, roundTrip(value), "round trip of $value")
    }

    @Test
    public fun `float bits survive including nan payloads and negative zero`() {
        val nan = Double.fromBits(0x7FF8000000000001L)
        val decoded = roundTrip(RotValue.FloatValue(nan)) as RotValue.FloatValue
        assertEquals(0x7FF8000000000001L, decoded.value.toRawBits())
        val negativeZero = roundTrip(RotValue.FloatValue(-0.0)) as RotValue.FloatValue
        assertEquals((-0.0).toRawBits(), negativeZero.value.toRawBits())
    }

    @Test
    public fun `nested structures round trip`() {
        val value =
            RotValue.MapValue(
                linkedMapOf(
                    "player" to
                        RotValue.MapValue(
                            linkedMapOf(
                                "name" to RotValue.StringValue("Ember"),
                                "hp" to RotValue.IntValue(87),
                                "pos" to RotValue.ListValue(listOf(RotValue.FloatValue(1.5), RotValue.FloatValue(-2.25))),
                            ),
                        ),
                    "flags" to RotValue.ListValue(listOf(RotValue.BoolValue(true), RotValue.NullValue)),
                    "empty" to RotValue.MapValue(emptyMap()),
                    "emptyList" to RotValue.ListValue(emptyList()),
                ),
            )
        assertEquals(value, roundTrip(value))
    }

    @Test
    public fun `encoding is canonical regardless of map insertion order`() {
        val first =
            RotValue.MapValue(
                linkedMapOf(
                    "b" to RotValue.IntValue(2),
                    "a" to RotValue.IntValue(1),
                    "á" to RotValue.IntValue(3),
                ),
            )
        val second =
            RotValue.MapValue(
                linkedMapOf(
                    "á" to RotValue.IntValue(3),
                    "a" to RotValue.IntValue(1),
                    "b" to RotValue.IntValue(2),
                ),
            )
        val firstBytes = (RotBinary.encode(first) as RotResult.Ok).value
        val secondBytes = (RotBinary.encode(second) as RotResult.Ok).value
        assertTrue(firstBytes.contentEquals(secondBytes))
        assertTrue(RotBinary.isCanonical(firstBytes))
        assertEquals(
            (RotBinary.fingerprint(first) as RotResult.Ok).value,
            (RotBinary.fingerprint(second) as RotResult.Ok).value,
        )
    }

    @Test
    public fun `fingerprints differ for different values`() {
        val a = (RotBinary.fingerprint(RotValue.IntValue(1)) as RotResult.Ok).value
        val b = (RotBinary.fingerprint(RotValue.IntValue(2)) as RotResult.Ok).value
        val c = (RotBinary.fingerprint(RotValue.FloatValue(1.0)) as RotResult.Ok).value
        assertFalse(a == b)
        assertFalse(a == c, "Int 1 and Float 1.0 are different stored values")
        assertEquals(64, a.length)
    }

    @Test
    public fun `function values are a typed error not silent data loss`() {
        val error = encodeError(RotValue.FunctionValue("tick", listOf(RotValue.IntValue(1))))
        assertEquals("binary.function_not_serializable", error.code)
        val nested =
            encodeError(
                RotValue.ListValue(listOf(RotValue.IntValue(1), RotValue.FunctionValue("tick", emptyList()))),
            )
        assertEquals("binary.function_not_serializable", nested.code)
    }

    @Test
    public fun `corrupt frames are typed errors`() {
        val good = (RotBinary.encode(RotValue.StringValue("save")) as RotResult.Ok).value
        assertEquals("binary.corrupt", decodeError(ByteArray(0)).code)
        assertEquals("binary.corrupt", decodeError(good.copyOf(good.size - 1)).code)
        val flipped = good.copyOf()
        flipped[6] = (flipped[6].toInt() xor 0xFF).toByte()
        assertEquals("binary.corrupt", decodeError(flipped).code)
        val badMagic = good.copyOf()
        badMagic[0] = 'X'.code.toByte()
        assertEquals("binary.corrupt", decodeError(badMagic).code)
    }

    @Test
    public fun `unsupported version is distinguished from corruption`() {
        val frame = (RotBinary.encode(RotValue.IntValue(7)) as RotResult.Ok).value
        frame[4] = 99
        // Fix the CRC so only the version is wrong.
        val crc = java.util.zip.CRC32()
        crc.update(frame, 0, frame.size - 4)
        val value = crc.value.toInt()
        frame[frame.size - 4] = (value ushr 24).toByte()
        frame[frame.size - 3] = (value ushr 16).toByte()
        frame[frame.size - 2] = (value ushr 8).toByte()
        frame[frame.size - 1] = value.toByte()
        assertEquals("binary.unsupported_version", decodeError(frame).code)
    }

    @Test
    public fun `limits are enforced on encode and decode`() {
        var deep: RotValue = RotValue.IntValue(1)
        repeat(20) { deep = RotValue.ListValue(listOf(deep)) }
        val shallow = RotBinary.Limits(maxDepth = 8)
        assertEquals(
            "validation.limit_exceeded",
            (RotBinary.encode(deep, shallow) as RotResult.Err).error.code,
        )
        val frame = (RotBinary.encode(deep) as RotResult.Ok).value
        assertEquals(
            "validation.limit_exceeded",
            (RotBinary.decode(frame, shallow) as RotResult.Err).error.code,
        )
        assertEquals(
            "validation.limit_exceeded",
            (RotBinary.encode(RotValue.StringValue("x".repeat(100)), RotBinary.Limits(maxStringBytes = 10)) as RotResult.Err)
                .error.code,
        )
        assertEquals(
            "validation.limit_exceeded",
            (RotBinary.decode(frame, RotBinary.Limits(maxBytes = 16)) as RotResult.Err).error.code,
        )
        assertEquals(
            "validation.limit_exceeded",
            (
                RotBinary.encode(
                    RotValue.ListValue(List(5) { RotValue.IntValue(1) }),
                    RotBinary.Limits(maxElements = 4),
                ) as RotResult.Err
            ).error.code,
        )
    }

    @Test
    public fun `hex form round trips and rejects garbage`() {
        val value = RotValue.MapValue(linkedMapOf("hp" to RotValue.IntValue(42)))
        val hex = (RotBinary.encodeToHex(value) as RotResult.Ok).value
        assertTrue(hex.all { it in "0123456789abcdef" })
        assertEquals(value, (RotBinary.decodeHex(hex) as RotResult.Ok).value)
        assertEquals(value, (RotBinary.decodeHex(hex.uppercase()) as RotResult.Ok).value)
        assertEquals("binary.corrupt", (RotBinary.decodeHex("abc") as RotResult.Err).error.code)
        assertEquals("binary.corrupt", (RotBinary.decodeHex("zz") as RotResult.Err).error.code)
        assertEquals(hex.length / 2, RotBinary.encodedSize(value))
    }

    @Test
    public fun `small integers encode smaller than json`() {
        val value = RotValue.ListValue(List(100) { RotValue.IntValue(it.toLong()) })
        val binary = RotBinary.encodedSize(value)!!
        val json = RotJson.stringify(value).length
        assertTrue(binary < json, "binary $binary should beat json $json")
    }

    // -- HostCompat ---------------------------------------------------------

    private fun signature(
        name: String,
        parameters: List<Pair<String, String>>,
        returns: String,
    ): HostSignature = HostSignature(name, parameters.map { HostParameter(it.first, it.second) }, returns)

    @Test
    public fun `identical surfaces have no changes and bump patch`() {
        val surface = listOf(signature("draw", listOf("x" to "Float"), "Unit"))
        val report = HostCompat.compare(surface, surface)
        assertTrue(report.changes.isEmpty())
        assertTrue(report.isCompatible)
        assertEquals(SemVer(1, 2, 4), report.suggestedBump(SemVer(1, 2, 3)))
    }

    @Test
    public fun `added functions are compatible and bump minor`() {
        val old = listOf(signature("draw", emptyList(), "Unit"))
        val new = old + signature("drawGlow", listOf("radius" to "Float"), "Unit")
        val report = HostCompat.compare(old, new)
        assertTrue(report.isCompatible)
        assertEquals(HostCompat.ChangeKind.FUNCTION_ADDED, report.changes.single().kind)
        assertEquals(SemVer(1, 3, 0), report.suggestedBump(SemVer(1, 2, 3)))
    }

    @Test
    public fun `removed functions and arity changes break`() {
        val old =
            listOf(
                signature("draw", listOf("x" to "Float"), "Unit"),
                signature("play", listOf("name" to "String"), "Unit"),
            )
        val new = listOf(signature("draw", listOf("x" to "Float", "y" to "Float"), "Unit"))
        val report = HostCompat.compare(old, new)
        assertFalse(report.isCompatible)
        assertEquals(2, report.breaking.size)
        assertEquals(SemVer(2, 0, 0), report.suggestedBump(SemVer(1, 2, 3)))
        assertEquals(SemVer(0, 3, 0), report.suggestedBump(SemVer(0, 2, 3)), "pre-1.0 breaking bumps minor")
    }

    @Test
    public fun `parameter rename breaks named arguments`() {
        val old = listOf(signature("move", listOf("dx" to "Float"), "Unit"))
        val new = listOf(signature("move", listOf("deltaX" to "Float"), "Unit"))
        val report = HostCompat.compare(old, new)
        assertEquals(HostCompat.ChangeKind.PARAMETER_RENAMED, report.changes.single().kind)
        assertTrue(report.changes.single().isBreaking)
    }

    @Test
    public fun `widening a parameter is safe narrowing breaks`() {
        val intParam = listOf(signature("setHp", listOf("hp" to "Int"), "Unit"))
        val floatParam = listOf(signature("setHp", listOf("hp" to "Float"), "Unit"))
        assertTrue(HostCompat.compare(intParam, floatParam).isCompatible, "Int calls still fit a Float parameter")
        assertFalse(HostCompat.compare(floatParam, intParam).isCompatible)
        val nullable = listOf(signature("setTarget", listOf("target" to "String?"), "Unit"))
        val plain = listOf(signature("setTarget", listOf("target" to "String"), "Unit"))
        assertTrue(HostCompat.compare(plain, nullable).isCompatible)
        assertFalse(HostCompat.compare(nullable, plain).isCompatible)
    }

    @Test
    public fun `narrowing a return is safe widening breaks`() {
        val floatReturn = listOf(signature("health", emptyList(), "Float"))
        val intReturn = listOf(signature("health", emptyList(), "Int"))
        assertTrue(HostCompat.compare(floatReturn, intReturn).isCompatible, "Int widens into Float slots")
        assertFalse(HostCompat.compare(intReturn, floatReturn).isCompatible)
    }

    @Test
    public fun `type relation handles generics unions and functions`() {
        assertTrue(HostCompat.acceptsAtLeast("List<Int>", "List<Float>"))
        assertFalse(HostCompat.acceptsAtLeast("List<Float>", "List<Int>"))
        assertTrue(HostCompat.acceptsAtLeast("List<Int>", "List"))
        assertFalse(HostCompat.acceptsAtLeast("List", "List<Int>"))
        assertTrue(HostCompat.acceptsAtLeast("Map<String, Int>", "Map<String, Float>"))
        assertFalse(HostCompat.acceptsAtLeast("Map<Int, String>", "Map<Float, String>"), "map keys are invariant")
        assertTrue(HostCompat.acceptsAtLeast("Int", "Int | String"))
        assertTrue(HostCompat.acceptsAtLeast("Int | String", "String | Float"))
        assertFalse(HostCompat.acceptsAtLeast("Bool", "Int | String"))
        assertTrue(HostCompat.acceptsAtLeast("Null", "String?"))
        assertTrue(HostCompat.acceptsAtLeast("(Float) -> Int", "(Int) -> Float"))
        assertFalse(HostCompat.acceptsAtLeast("(Int) -> Float", "(Float) -> Int"))
        assertTrue(HostCompat.acceptsAtLeast("Player", "Any"))
        assertFalse(HostCompat.acceptsAtLeast("Any", "Player"))
        assertFalse(HostCompat.acceptsAtLeast("Player", "Enemy"), "unrelated declared types stay breaking")
        assertFalse(HostCompat.acceptsAtLeast("Int", "not a type!!"))
    }

    @Test
    public fun `registries compare through their live surface`() {
        val old = HostRegistry()
        old.register(signature("draw", listOf("x" to "Float"), "Unit")) { RotValue.UnitValue }
        val new = HostRegistry()
        new.register(signature("draw", listOf("x" to "Float"), "Unit")) { RotValue.UnitValue }
        new.register(signature("glow", emptyList(), "Unit")) { RotValue.UnitValue }
        val report = HostCompat.compare(old, new)
        assertTrue(report.isCompatible)
        assertTrue(report.render().contains("glow"))
        assertTrue(report.render().contains("1 -> 2 functions"))
    }
}

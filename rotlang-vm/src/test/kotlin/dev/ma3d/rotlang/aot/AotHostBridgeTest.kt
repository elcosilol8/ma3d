package dev.ma3d.rotlang.aot

import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotJson
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Typed marshaling and dispatch behind the AOT host bridge. */
class AotHostBridgeTest {
    @Test fun `values round trip through tagged json`() {
        val values =
            listOf(
                RotValue.IntValue(Long.MAX_VALUE),
                RotValue.IntValue(Long.MIN_VALUE),
                RotValue.FloatValue(0.5),
                RotValue.FloatValue(Double.NaN),
                RotValue.FloatValue(Double.POSITIVE_INFINITY),
                RotValue.FloatValue(Double.NEGATIVE_INFINITY),
                RotValue.BoolValue(true),
                RotValue.StringValue("hola \"mundo\"\n"),
                RotValue.UnitValue,
                RotValue.NullValue,
                RotValue.ListValue(listOf(RotValue.IntValue(1), RotValue.StringValue("x"))),
                RotValue.MapValue(
                    linkedMapOf(
                        "hp" to RotValue.IntValue(10),
                        "pos" to RotValue.ListValue(listOf(RotValue.FloatValue(1.5))),
                    ),
                ),
            )
        for (value in values) {
            val encoded = AotHostBridge.encodeValue(value)
            assertTrue(encoded != null, "encode failed for $value")
            val json = RotJson.stringify(encoded)
            val parsed = (RotJson.parse(json) as RotJson.ParseResult.Ok).value
            val decoded = AotHostBridge.decodeValue(parsed)
            if (value is RotValue.FloatValue && value.value.isNaN()) {
                assertTrue((decoded as RotValue.FloatValue).value.isNaN())
            } else {
                assertEquals(value, decoded, "round trip mismatch via $json")
            }
        }
        assertNull(AotHostBridge.encodeValue(RotValue.FunctionValue("main", emptyList())))
        assertNull(AotHostBridge.decodeValue(RotValue.StringValue("junk")))
    }

    @Test fun `dispatch runs registry with checks and typed errors`() {
        val registry = HostRegistry()
        registry.register(
            HostSignature("ecsSpawn", listOf(HostParameter("kind", "String")), "Int"),
        ) { RotValue.IntValue(42) }
        registry.register(
            HostSignature("audioPlay", listOf(HostParameter("entity", "Int")), "Bool"),
        ) { throw IllegalStateException("no device") }
        val signatures = registry.signatures()
        val spawnId = signatures.indexOfFirst { it.name == "ecsSpawn" }
        val playId = signatures.indexOfFirst { it.name == "audioPlay" }

        val ok = AotHostBridge.dispatch(registry, signatures, spawnId, """[{"t":"String","v":"ember"}]""")
        assertEquals("""{"ok":{"t":"Int","v":42}}""", ok)

        val threw = AotHostBridge.dispatch(registry, signatures, playId, """[{"t":"Int","v":42}]""")
        assertTrue(threw.contains("no device"), threw)

        val wrongType = AotHostBridge.dispatch(registry, signatures, spawnId, """[{"t":"Int","v":1}]""")
        assertTrue(wrongType.contains("expects String"), wrongType)

        val unknown = AotHostBridge.dispatch(registry, signatures, 999, "[]")
        assertTrue(unknown.contains("unknown host function id 999"), unknown)

        val malformed = AotHostBridge.dispatch(registry, signatures, spawnId, "not json")
        assertTrue(malformed.contains("malformed host arguments"), malformed)
    }

    @Test fun `validate table catches duplicates missing and drift`() {
        val registry = HostRegistry()
        registry.register(
            HostSignature("ecsSpawn", listOf(HostParameter("kind", "String")), "Int"),
        ) { RotValue.IntValue(42) }
        registry.register(
            HostSignature("audioPlay", listOf(HostParameter("entity", "Int")), "Bool"),
        ) { RotValue.BoolValue(true) }

        // The registry's own table validates clean, and ids are the
        // sorted-by-name positions dispatch resolves.
        val table = registry.signatures()
        assertEquals(emptyList(), AotHostBridge.validateTable(registry, table))
        assertEquals(0, AotHostBridge.tableId(table, "audioPlay"))
        assertEquals(1, AotHostBridge.tableId(table, "ecsSpawn"))
        assertNull(AotHostBridge.tableId(table, "netSend"))

        val duplicate = table + table.first()
        assertTrue(
            AotHostBridge
                .validateTable(registry, duplicate)
                .any { it.contains("duplicate host function 'audioPlay'") },
        )

        val missing =
            table + HostSignature("netSend", listOf(HostParameter("peer", "Int")), "Bool")
        assertTrue(
            AotHostBridge
                .validateTable(registry, missing)
                .any { it.contains("'netSend'") && it.contains("not registered") },
        )

        val paramDrift =
            listOf(
                HostSignature("ecsSpawn", listOf(HostParameter("kind", "Int")), "Int"),
            )
        assertTrue(
            AotHostBridge
                .validateTable(registry, paramDrift)
                .any { it.contains("parameters drifted") },
        )

        val returnDrift =
            listOf(
                HostSignature("ecsSpawn", listOf(HostParameter("kind", "String")), "Bool"),
            )
        assertTrue(
            AotHostBridge
                .validateTable(registry, returnDrift)
                .any { it.contains("return type drifted") },
        )

        // A reduced table (subset of the registry) is valid: native
        // code simply cannot call the omitted functions.
        assertEquals(
            emptyList(),
            AotHostBridge.validateTable(registry, table.take(1)),
        )
    }
}

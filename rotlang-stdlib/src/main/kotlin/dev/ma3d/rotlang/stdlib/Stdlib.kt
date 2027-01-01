package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Rotlang standard library registered as host functions. Every function is
 * pure and deterministic; there is no filesystem, network or clock access.
 * Randomness is a seeded generator the script creates explicitly.
 */
public object RotlangStdlib {
    /**
     * Registers the whole standard library. [fileSystem] backs the `file*`
     * functions and [randomSeed] seeds the `rand*` functions, so a host can
     * give every script instance isolated, deterministic state.
     */
    public fun registerAll(
        registry: HostRegistry,
        fileSystem: RotFileSystem = RotFileSystem(),
        randomSeed: Long = 42,
    ) {
        registerAllWithCatalog(registry, fileSystem, randomSeed)
    }

    /** Like [registerAll] but returns the documentation catalog. */
    public fun registerAllWithCatalog(
        registry: HostRegistry,
        fileSystem: RotFileSystem = RotFileSystem(),
        randomSeed: Long = 42,
    ): List<HostFunctionDoc> {
        val docs = mutableListOf<HostFunctionDoc>()
        registerCore(registry, docs)
        docs += registerMathLib(registry)
        docs += registerStringLib(registry)
        docs += registerCollectionsLib(registry)
        docs += registerPlatformLib(registry, fileSystem)
        docs += registerDataLib(registry, randomSeed)
        docs += registerDataFormatsLib(registry)
        docs += registerTimeTextLib(registry)
        docs += registerGameLib(registry)
        docs += registerPersistentLib(registry)
        docs += registerTimeZoneLib(registry)
        docs += registerGameMathDeepLib(registry)
        return docs.sortedWith(compareBy({ it.category }, { it.name }))
    }

    /** The full documentation catalog, without registering anywhere. */
    public fun catalog(): List<HostFunctionDoc> = registerAllWithCatalog(HostRegistry())

    private fun registerCore(
        registry: HostRegistry,
        docs: MutableList<HostFunctionDoc>,
    ) {
        fun floatFn(
            name: String,
            params: List<String>,
            body: (List<Double>) -> Double,
        ) {
            registry.register(
                HostSignature(name, params.map { HostParameter(it, "Float") }, "Float"),
            ) { args ->
                RotValue.FloatValue(body(args.map { (it as RotValue.FloatValue).value }))
            }
            docs +=
                HostFunctionDoc(
                    name,
                    "math",
                    "Core math function",
                    "$name(${params.joinToString(", ") { "$it: Float" }}) -> Float",
                )
        }
        floatFn("abs", listOf("x")) { abs(it[0]) }
        floatFn("sqrt", listOf("x")) { sqrt(it[0]) }
        floatFn("min", listOf("a", "b")) { min(it[0], it[1]) }
        floatFn("max", listOf("a", "b")) { max(it[0], it[1]) }
        floatFn("clamp", listOf("x", "lo", "hi")) { it[0].coerceIn(it[1], it[2]) }
        floatFn("lerp", listOf("a", "b", "t")) { it[0] + (it[1] - it[0]) * it[2] }
        floatFn("floor", listOf("x")) { kotlin.math.floor(it[0]) }
        floatFn("ceil", listOf("x")) { kotlin.math.ceil(it[0]) }

        registry.register(
            HostSignature("len", listOf(HostParameter("text", "String")), "Int"),
        ) { args -> RotValue.IntValue((args[0] as RotValue.StringValue).value.length.toLong()) }

        registry.register(
            HostSignature(
                "concat",
                listOf(HostParameter("a", "String"), HostParameter("b", "String")),
                "String",
            ),
        ) { args ->
            val a = (args[0] as RotValue.StringValue).value
            val b = (args[1] as RotValue.StringValue).value
            RotValue.StringValue(a + b)
        }

        registry.register(
            HostSignature("listLen", listOf(HostParameter("list", "List")), "Int"),
        ) { args -> RotValue.IntValue((args[0] as RotValue.ListValue).values.size.toLong()) }

        registry.register(
            HostSignature(
                "listSum",
                listOf(HostParameter("list", "List")),
                "Float",
            ),
        ) { args ->
            val values = (args[0] as RotValue.ListValue).values
            var total = 0.0
            for (value in values) {
                total +=
                    when (value) {
                        is RotValue.FloatValue -> value.value
                        is RotValue.IntValue -> value.value.toDouble()
                        else -> throw IllegalArgumentException("listSum needs numbers")
                    }
            }
            RotValue.FloatValue(total)
        }

        registry.register(
            HostSignature("toString", listOf(HostParameter("value", "Any")), "String"),
        ) { args -> RotValue.StringValue(render(args[0])) }
        docs +=
            listOf(
                HostFunctionDoc("len", "core", "String length", "len(text: String) -> Int"),
                HostFunctionDoc(
                    "concat",
                    "string",
                    "Concatenate strings",
                    "concat(a: String, b: String) -> String",
                ),
                HostFunctionDoc("listLen", "list", "List length", "listLen(list: List) -> Int"),
                HostFunctionDoc("listSum", "list", "Sum of a numeric list", "listSum(list: List) -> Float"),
                HostFunctionDoc(
                    "toString",
                    "core",
                    "Canonical string form",
                    "toString(value: Any) -> String",
                ),
            )
    }

    /** Deterministic value rendering used by scripts and diagnostics. */
    public fun render(value: RotValue): String = if (value == RotValue.UnitValue) "unit" else RotValues.render(value)
}

/** Seeded SplitMix64 generator exposed to scripts that ask for one. */
public class ScriptRandom(
    seed: Long,
) {
    private var state: Long = seed

    public fun nextLong(): Long {
        state += -7046029254386353131L
        var z = state
        z = (z xor (z ushr 30)) * -4658895280553007687L
        z = (z xor (z ushr 27)) * -7723592293110705685L
        return z xor (z ushr 31)
    }

    public fun nextFloat(): Double = (nextLong() ushr 11).toDouble() / (1L shl 53).toDouble()

    public fun nextInt(bound: Int): Int {
        require(bound > 0) { "bound must be positive" }
        return ((nextFloat()) * bound).toInt().coerceIn(0, bound - 1)
    }
}

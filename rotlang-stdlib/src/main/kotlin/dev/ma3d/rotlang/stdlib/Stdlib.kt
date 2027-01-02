package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostFunctionDoc
import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues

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
        docs += registerWave9HostApi(registry, GameAchievements(), GameLocalization())
        return docs.sortedWith(compareBy({ it.category }, { it.name }))
    }

    /** The full documentation catalog, without registering anywhere. */
    public fun catalog(): List<HostFunctionDoc> = registerAllWithCatalog(HostRegistry())

    private fun registerCore(
        registry: HostRegistry,
        docs: MutableList<HostFunctionDoc>,
    ) {
        // Numeric flavour is the checker's and the builtin's job, never
        // the host registry's: registering `min`/`max`/`abs`/`clamp`/
        // `floor`/`ceil`/`sqrt`/`lerp`/`len` here as Float host
        // functions shadowed the builtins (host functions win over
        // builtins), so `min(2, upMultishot)` typed Float and games
        // needed `int(min(...))` workarounds, `floor(1.9)` typed Float
        // instead of Int, and `len(list)` was rejected because the
        // host `len` only took String. The builtins keep the operand
        // flavour (Int in, Int out; any Float widens to Float) on the
        // VM, in AOT and in the checker, so they are documented here
        // but deliberately not registered.
        docs +=
            listOf(
                HostFunctionDoc(
                    "abs",
                    "math",
                    "Absolute value, keeping Int/Float flavour (builtin)",
                    "abs(value: Int) -> Int | abs(value: Float) -> Float",
                ),
                HostFunctionDoc(
                    "min",
                    "math",
                    "Smaller of two numbers, keeping Int/Float flavour (builtin)",
                    "min(a: Int, b: Int) -> Int | min(a: Float, b: Float) -> Float",
                ),
                HostFunctionDoc(
                    "max",
                    "math",
                    "Larger of two numbers, keeping Int/Float flavour (builtin)",
                    "max(a: Int, b: Int) -> Int | max(a: Float, b: Float) -> Float",
                ),
                HostFunctionDoc(
                    "clamp",
                    "math",
                    "Clamp into [low, high], keeping Int/Float flavour (builtin)",
                    "clamp(value: Int, low: Int, high: Int) -> Int | " +
                        "clamp(value: Float, low: Float, high: Float) -> Float",
                ),
                HostFunctionDoc(
                    "sqrt",
                    "math",
                    "Square root (builtin)",
                    "sqrt(value: Float) -> Float",
                ),
                HostFunctionDoc(
                    "lerp",
                    "math",
                    "Linear interpolation (builtin)",
                    "lerp(a: Float, b: Float, t: Float) -> Float",
                ),
                HostFunctionDoc(
                    "floor",
                    "math",
                    "Round toward negative infinity (builtin)",
                    "floor(value: Float) -> Int",
                ),
                HostFunctionDoc(
                    "ceil",
                    "math",
                    "Round toward positive infinity (builtin)",
                    "ceil(value: Float) -> Int",
                ),
                HostFunctionDoc(
                    "len",
                    "core",
                    "Length of a String, List or Map (builtin)",
                    "len(value: String | List | Map) -> Int",
                ),
            )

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

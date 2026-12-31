package dev.ma3d.rotlang.stdlib

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import dev.ma3d.rotlang.RotValues
import dev.ma3d.rotlang.vm.LoadResult
import dev.ma3d.rotlang.vm.ScriptModule
import dev.ma3d.rotlang.vm.VmResult

/**
 * Script testing support: run Rotlang test programs whose top level (or
 * `test*` functions) use the `assert*` host functions, and get a structured
 * report. Also snapshot comparison helpers for golden tests.
 */
public object RotTesting {
    public data class TestCaseResult(
        public val name: String,
        public val passed: Boolean,
        public val message: String = "",
        public val output: List<String> = emptyList(),
    )

    public data class TestReport(
        public val results: List<TestCaseResult>,
    ) {
        public val passed: Int
            get() = results.count { it.passed }
        public val failed: Int
            get() = results.size - passed
        public val allPassed: Boolean
            get() = failed == 0

        public fun render(): String =
            buildString {
                for (result in results) {
                    append(if (result.passed) "PASS " else "FAIL ").append(result.name)
                    if (result.message.isNotEmpty()) append(": ").append(result.message)
                    append("\n")
                }
                append("$passed passed, $failed failed")
            }
    }

    /** Registry with assertion host functions recording into [failures]. */
    public fun assertionRegistry(failures: MutableList<String>): HostRegistry {
        val registry = HostRegistry()
        RotlangStdlib.registerAll(registry)
        registerAssertions(registry, failures)
        return registry
    }

    public fun registerAssertions(
        registry: HostRegistry,
        failures: MutableList<String>,
    ) {
        fun check(
            name: String,
            condition: Boolean,
            message: String,
        ) {
            if (!condition) failures += "$name: $message"
        }
        registry.register(
            dev.ma3d.rotlang.HostSignature(
                "assertTrue",
                listOf(dev.ma3d.rotlang.HostParameter("condition", "Bool")),
                "Unit",
            ),
        ) { args ->
            check("assertTrue", (args[0] as RotValue.BoolValue).value, "expected true")
            RotValue.UnitValue
        }
        registry.register(
            dev.ma3d.rotlang.HostSignature(
                "assertFalse",
                listOf(dev.ma3d.rotlang.HostParameter("condition", "Bool")),
                "Unit",
            ),
        ) { args ->
            check("assertFalse", !(args[0] as RotValue.BoolValue).value, "expected false")
            RotValue.UnitValue
        }
        registry.register(
            dev.ma3d.rotlang.HostSignature(
                "assertEqual",
                listOf(
                    dev.ma3d.rotlang.HostParameter("expected", "Any"),
                    dev.ma3d.rotlang.HostParameter("actual", "Any"),
                ),
                "Unit",
            ),
        ) { args ->
            check(
                "assertEqual",
                RotValues.deepEquals(args[0], args[1]),
                "expected ${RotValues.render(args[0])}, got ${RotValues.render(args[1])}",
            )
            RotValue.UnitValue
        }
        registry.register(
            dev.ma3d.rotlang.HostSignature(
                "assertNear",
                listOf(
                    dev.ma3d.rotlang.HostParameter("expected", "Float"),
                    dev.ma3d.rotlang.HostParameter("actual", "Float"),
                    dev.ma3d.rotlang.HostParameter("epsilon", "Float"),
                ),
                "Unit",
            ),
        ) { args ->
            fun number(value: RotValue): Double =
                when (value) {
                    is RotValue.IntValue -> value.value.toDouble()
                    is RotValue.FloatValue -> value.value
                    else -> Double.NaN
                }
            check(
                "assertNear",
                kotlin.math.abs(number(args[0]) - number(args[1])) <= number(args[2]),
                "expected ${number(args[0])} ± ${number(args[2])}, got ${number(args[1])}",
            )
            RotValue.UnitValue
        }
        registry.register(
            dev.ma3d.rotlang.HostSignature(
                "failTest",
                listOf(dev.ma3d.rotlang.HostParameter("message", "String")),
                "Unit",
            ),
        ) { args ->
            failures += (args[0] as RotValue.StringValue).value
            RotValue.UnitValue
        }
    }

    /**
     * Runs [source] as a test program: the initializer runs first, then every
     * zero-argument `test*` function. Each is a separate case; assertion
     * failures and runtime errors fail the case but not the whole run.
     */
    public fun runTests(
        source: String,
        host: HostRegistry? = null,
    ): TestReport {
        val results = mutableListOf<TestCaseResult>()
        val failures = mutableListOf<String>()
        val registry = host ?: assertionRegistry(failures)
        if (host != null) registerAssertions(registry, failures)
        val module = ScriptModule(registry)
        when (val load = module.load(source)) {
            is LoadResult.CompileFailed -> return TestReport(
                listOf(
                    TestCaseResult(
                        "<compile>",
                        false,
                        load.errors.joinToString("; ") { it.toString() },
                    ),
                ),
            )
            is LoadResult.RuntimeFailed -> return TestReport(
                listOf(
                    TestCaseResult("<init>", false, load.error.message, module.output),
                ),
            )
            is LoadResult.Ok -> Unit
        }
        if (failures.isNotEmpty()) {
            results += TestCaseResult("<init>", false, failures.joinToString("; "))
            failures.clear()
        }
        val testFunctions =
            module
                .functionNames()
                .filter { it.startsWith("test") }
                .sorted()
        if (testFunctions.isEmpty() && results.isEmpty()) {
            results +=
                TestCaseResult(
                    "<init>",
                    failures.isEmpty(),
                    failures.joinToString("; "),
                    module.output,
                )
        }
        for (name in testFunctions) {
            failures.clear()
            val outputBefore = module.output.size
            val result = module.call(name)
            val output = module.output.drop(outputBefore)
            when (result) {
                is VmResult.Ok ->
                    results +=
                        TestCaseResult(
                            name,
                            failures.isEmpty(),
                            failures.joinToString("; "),
                            output,
                        )
                is VmResult.Err ->
                    results +=
                        TestCaseResult(
                            name,
                            false,
                            result.error.message,
                            output,
                        )
            }
        }
        return TestReport(results)
    }

    /** Compares [actual] against a golden [expected] text; returns a diff or null. */
    public fun snapshotDiff(
        expected: String,
        actual: String,
    ): String? {
        if (expected == actual) return null
        return RotStrings.diffLines(expected, actual).joinToString("\n")
    }
}

/** JSON/regex/random host functions backing the stdlib catalog. */
internal fun registerDataLib(
    registry: HostRegistry,
    randomSeed: Long,
): List<dev.ma3d.rotlang.HostFunctionDoc> {
    val docs = mutableListOf<dev.ma3d.rotlang.HostFunctionDoc>()
    val random = RotRandom(randomSeed)

    fun register(
        name: String,
        params: List<dev.ma3d.rotlang.HostParameter>,
        returnType: String,
        category: String,
        summary: String,
        signatureText: String,
        body: (List<RotValue>) -> RotValue,
    ) {
        registry.register(dev.ma3d.rotlang.HostSignature(name, params, returnType)) { args ->
            body(args)
        }
        docs += dev.ma3d.rotlang.HostFunctionDoc(name, category, summary, signatureText)
    }

    fun text(
        args: List<RotValue>,
        index: Int,
    ): String = (args[index] as RotValue.StringValue).value
    register(
        "jsonPretty",
        listOf(dev.ma3d.rotlang.HostParameter("value", "Any")),
        "String",
        "data",
        "Pretty-print a value as JSON",
        "jsonPretty(value: Any) -> String",
    ) {
        RotValue.StringValue(
            dev.ma3d.rotlang.RotJson
                .pretty(it[0]),
        )
    }
    register(
        "jsonGet",
        listOf(
            dev.ma3d.rotlang.HostParameter("value", "Any"),
            dev.ma3d.rotlang.HostParameter("path", "String"),
        ),
        "Any",
        "data",
        "Read a value by path like a.b[0].c (null when missing)",
        "jsonGet(value: Any, path: String) -> Any",
    ) { RotValues.getPath(it[0], text(it, 1)) ?: RotValue.NullValue }
    register(
        "valueHash",
        listOf(dev.ma3d.rotlang.HostParameter("value", "Any")),
        "Int",
        "data",
        "Stable structural hash",
        "valueHash(value: Any) -> Int",
    ) { RotValue.IntValue(RotValues.stableHash(it[0])) }
    register(
        "deepMerge",
        listOf(
            dev.ma3d.rotlang.HostParameter("base", "Map"),
            dev.ma3d.rotlang.HostParameter("overlay", "Map"),
        ),
        "Map",
        "data",
        "Recursive map merge",
        "deepMerge(base: Map, overlay: Map) -> Map",
    ) { RotValues.deepMerge(it[0], it[1]) }
    register(
        "regexFindAll",
        listOf(
            dev.ma3d.rotlang.HostParameter("pattern", "String"),
            dev.ma3d.rotlang.HostParameter("text", "String"),
        ),
        "List",
        "regex",
        "All non-overlapping matches",
        "regexFindAll(pattern: String, text: String) -> List",
    ) {
        RotValue.ListValue(
            dev.ma3d.rotlang.RotRegex
                .of(text(it, 0))
                .findAll(text(it, 1))
                .map { match -> RotValue.StringValue(match.value) },
        )
    }
    register(
        "regexGroups",
        listOf(
            dev.ma3d.rotlang.HostParameter("pattern", "String"),
            dev.ma3d.rotlang.HostParameter("text", "String"),
        ),
        "List",
        "regex",
        "Capture groups of the first match",
        "regexGroups(pattern: String, text: String) -> List",
    ) {
        val match =
            dev.ma3d.rotlang.RotRegex
                .of(text(it, 0))
                .find(text(it, 1))
        RotValue.ListValue(
            (match?.groups ?: emptyList()).map { group ->
                group?.let { value -> RotValue.StringValue(value) } ?: RotValue.NullValue
            },
        )
    }
    register(
        "regexSplit",
        listOf(
            dev.ma3d.rotlang.HostParameter("pattern", "String"),
            dev.ma3d.rotlang.HostParameter("text", "String"),
        ),
        "List",
        "regex",
        "Split by a regex",
        "regexSplit(pattern: String, text: String) -> List",
    ) {
        RotValue.ListValue(
            dev.ma3d.rotlang.RotRegex
                .of(text(it, 0))
                .split(text(it, 1))
                .map { part -> RotValue.StringValue(part) },
        )
    }
    register(
        "randFloat",
        emptyList(),
        "Float",
        "random",
        "Seeded random float in [0, 1)",
        "randFloat() -> Float",
    ) { RotValue.FloatValue(random.nextDouble()) }
    register(
        "randInt",
        listOf(dev.ma3d.rotlang.HostParameter("bound", "Int")),
        "Int",
        "random",
        "Seeded random int in [0, bound)",
        "randInt(bound: Int) -> Int",
    ) { RotValue.IntValue(random.nextInt((it[0] as RotValue.IntValue).value.toInt()).toLong()) }
    register(
        "randRange",
        listOf(
            dev.ma3d.rotlang.HostParameter("low", "Float"),
            dev.ma3d.rotlang.HostParameter("high", "Float"),
        ),
        "Float",
        "random",
        "Seeded random float in [low, high)",
        "randRange(low: Float, high: Float) -> Float",
    ) {
        fun number(value: RotValue): Double =
            when (value) {
                is RotValue.IntValue -> value.value.toDouble()
                is RotValue.FloatValue -> value.value
                else -> 0.0
            }
        RotValue.FloatValue(random.nextDoubleIn(number(it[0]), number(it[1])))
    }
    register(
        "randChoice",
        listOf(dev.ma3d.rotlang.HostParameter("values", "List")),
        "Any",
        "random",
        "Seeded random element",
        "randChoice(values: List) -> Any",
    ) { random.choice((it[0] as RotValue.ListValue).values) }
    register(
        "shuffle",
        listOf(dev.ma3d.rotlang.HostParameter("values", "List")),
        "List",
        "random",
        "Seeded shuffle",
        "shuffle(values: List) -> List",
    ) { RotValue.ListValue(random.shuffled((it[0] as RotValue.ListValue).values)) }
    register(
        "noise2d",
        listOf(
            dev.ma3d.rotlang.HostParameter("x", "Float"),
            dev.ma3d.rotlang.HostParameter("y", "Float"),
        ),
        "Float",
        "math",
        "Deterministic value noise in [0, 1)",
        "noise2d(x: Float, y: Float) -> Float",
    ) {
        fun number(value: RotValue): Double =
            when (value) {
                is RotValue.IntValue -> value.value.toDouble()
                is RotValue.FloatValue -> value.value
                else -> 0.0
            }
        RotValue.FloatValue(RotMath.valueNoise(0, number(it[0]), number(it[1])))
    }
    return docs
}

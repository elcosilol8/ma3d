package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

public class LanguageExpansionTest {
    private fun runMain(
        source: String,
        optimizeLevel: Int = 1,
    ): Pair<List<String>, RotValue> {
        val module =
            ScriptModule(
                HostRegistry(),
                compileOptions = CompileOptions(optimizeLevel = optimizeLevel),
            )
        val load = module.load(source)
        assertTrue(load is LoadResult.Ok, "load failed: $load")
        if ("main" !in module.functionNames()) return module.output to RotValue.UnitValue
        val result = module.call("main")
        assertTrue(result is VmResult.Ok, "main failed: $result")
        return module.output to (result as VmResult.Ok).value
    }

    private fun outputOf(source: String): List<String> = runMain(source).first

    private fun compileErrors(source: String): List<String> {
        val result = Rotlang.compile(source, HostRegistry())
        assertTrue(result is CompileResult.Failed, "expected failure, got $result")
        return (result as CompileResult.Failed).errors.map { it.message }
    }

    @Test
    public fun mapsNullAndSafeAccess() {
        val output =
            outputOf(
                """
                fn main() {
                    let player = {name: "Ada", hp: 30}
                    print(player.name)
                    print(player.mana)
                    print(player.mana ?: 10)
                    let nothing = null
                    print(nothing?.hp)
                    print(player["hp"] + 5)
                    print(keys(player))
                }
                """.trimIndent(),
            )
        assertEquals(listOf("Ada", "null", "10", "null", "35", "[name, hp]"), output)
    }

    @Test
    public fun closuresCaptureAndPersist() {
        val output =
            outputOf(
                """
                fn counter(start) {
                    var count = start
                    return fn() { count = count + 1 return count }
                }
                fn main() {
                    let a = counter(0)
                    let b = counter(100)
                    print(a())
                    print(a())
                    print(b())
                    print(a())
                }
                """.trimIndent(),
            )
        assertEquals(listOf("1", "2", "101", "3"), output)
    }

    @Test
    public fun lambdasHigherOrderAndPipe() {
        val output =
            outputOf(
                """
                fn main() {
                    let xs = [1, 2, 3, 4]
                    print(map(xs, fn(x) => x * x))
                    print(filter(xs, fn(x) => x % 2 == 0))
                    print(reduce(xs, 0, fn(acc, x) => acc + x))
                    print(xs |> sum())
                    print(5 |> fn(v) => v * 3)
                    let double = fn(x) => x * 2
                    print(double(21))
                    print(apply(double, [10]))
                    let incThenDouble = compose(fn(x) => x + 1, double)
                    print(incThenDouble(5))
                }
                """.trimIndent(),
            )
        assertEquals(
            listOf("[1, 4, 9, 16]", "[2, 4]", "10", "10", "15", "42", "20", "11"),
            output,
        )
    }

    @Test
    public fun exceptionsCatchThrowAndRuntimeErrors() {
        val output =
            outputOf(
                """
                fn risky(x) {
                    if (x < 0) { throw {code: 7, message: "negative"} }
                    return 100 / x
                }
                fn main() {
                    try { print(risky(4)) } catch (e) { print("caught") }
                    try { print(risky(-1)) } catch (e) { print(e.code) print(e.message) }
                    try { print(risky(0)) } catch (e) { print(e.kind) }
                    try { throw "plain" } catch (e) { print(e) }
                }
                """.trimIndent(),
            )
        assertEquals(listOf("25", "7", "negative", "DivisionByZero", "plain"), output)
    }

    @Test
    public fun generatorsYieldLists() {
        val output =
            outputOf(
                """
                fn naturals(limit) {
                    var i = 1
                    while (i <= limit) { yield i * i i = i + 1 }
                }
                fn main() {
                    print(naturals(4))
                    print(sum(naturals(3)))
                    for (value in naturals(3)) { print(value) }
                }
                """.trimIndent(),
            )
        assertEquals(listOf("[1, 4, 9, 16]", "14", "1", "4", "9"), output)
    }

    @Test
    public fun matchPatterns() {
        val output =
            outputOf(
                """
                fn describe(value) {
                    return match value {
                        0 -> "zero",
                        1 | 2 | 3 -> "small",
                        4..10 -> "medium",
                        n is Int if n < 0 -> "negative",
                        s is String -> "text:" + s,
                        _ -> "other"
                    }
                }
                fn main() {
                    print(describe(0))
                    print(describe(2))
                    print(describe(7))
                    print(describe(-5))
                    print(describe("hi"))
                    print(describe(99))
                    print(describe(true))
                }
                """.trimIndent(),
            )
        assertEquals(
            listOf("zero", "small", "medium", "negative", "text:hi", "other", "other"),
            output,
        )
    }

    @Test
    public fun genericsUnionsNullablesInference() {
        val output =
            outputOf(
                """
                fn identity<T>(value: T) -> T { return value }
                fn firstOr<T>(values: List<T>, fallback: T) -> T {
                    if (len(values) == 0) { return fallback }
                    return values[0]
                }
                fn label(value: Int | String) -> String {
                    if (value is Int) { return "int:" + str(value) }
                    return "str:" + value
                }
                fn maybe(flag: Bool) -> Int? {
                    if (flag) { return 5 }
                    return null
                }
                fn main() {
                    print(identity(3))
                    print(identity("x"))
                    print(firstOr([10, 20], 0))
                    print(firstOr([], "none"))
                    print(label(4))
                    print(label("a"))
                    print(maybe(true) ?: -1)
                    print(maybe(false) ?: -1)
                }
                """.trimIndent(),
            )
        assertEquals(listOf("3", "x", "10", "none", "int:4", "str:a", "5", "-1"), output)
    }

    @Test
    public fun typeErrorsAreCaught() {
        assertTrue(
            compileErrors("fn main() { let x: Int = \"text\" }")
                .any { "Int" in it },
        )
        assertTrue(
            compileErrors("fn f(x: Int) -> Int { return x } fn main() { print(f(\"a\")) }")
                .isNotEmpty(),
        )
        assertTrue(
            compileErrors("fn main() { let xs: List<Int> = [1, \"a\"] }").isNotEmpty(),
        )
        assertTrue(
            compileErrors("fn main() { let x: Nope = 1 }")
                .any { "Nope" in it },
        )
        assertTrue(
            compileErrors("fn main() { let x: Int = null }").isNotEmpty(),
        )
        assertTrue(
            compileErrors("fn id<T>(x: T) -> T { return x } fn main() { let y: Int = id(\"s\") }")
                .isNotEmpty(),
        )
    }

    @Test
    public fun narrowingWorks() {
        val output =
            outputOf(
                """
                fn shout(value: String?) -> String {
                    if (value != null) { return upper(value) }
                    return "NONE"
                }
                fn main() {
                    print(shout("hey"))
                    print(shout(null))
                    let value: Int | String = "abc"
                    if (value is String) { print(len(value)) }
                }
                """.trimIndent(),
            )
        assertEquals(listOf("HEY", "NONE", "3"), output)
    }

    @Test
    public fun defaultsNamedArgsAndDestructuring() {
        val output =
            outputOf(
                """
                fn greet(name: String, greeting: String = "hello", excited: Bool = false) -> String {
                    var text = greeting + " " + name
                    if (excited) { text = text + "!" }
                    return text
                }
                fn main() {
                    print(greet("Ada"))
                    print(greet("Ada", excited = true))
                    print(greet(name = "Bo", greeting = "hi"))
                    let [a, b] = [1, 2]
                    print(a + b)
                    let {name, hp} = {name: "Cy", hp: 9}
                    print(name + ":" + str(hp))
                    for ([key, value] in entries({x: 1})) { print(key + "=" + str(value)) }
                }
                """.trimIndent(),
            )
        assertEquals(
            listOf("hello Ada", "hello Ada!", "hi Bo", "3", "Cy:9", "x=1"),
            output,
        )
    }

    @Test
    public fun operatorsAndStrings() {
        val output =
            outputOf(
                """
                fn main() {
                    print(2 ** 10)
                    print(0b1010 + 0o17 + 0x10)
                    print(6 & 3)
                    print(6 | 3)
                    print(6 ^ 3)
                    print(1 << 4)
                    print(256 >> 4)
                    print(~0)
                    print(3 in [1, 2, 3])
                    print("ell" in "hello")
                    print(1 < 2 ? "yes" : "no")
                    var i = 0
                    i++
                    i++
                    i--
                    print(i)
                    let name = "Ada"
                    print("hi ${'$'}name, hp=${'$'}{30 + 12}")
                    print('x')
                }
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "1024",
                "41",
                "2",
                "7",
                "5",
                "16",
                "16",
                "-1",
                "true",
                "true",
                "yes",
                "1",
                "hi Ada, hp=42",
                "x",
            ),
            output,
        )
    }

    @Test
    public fun spreadAndIndexAssignment() {
        val output =
            outputOf(
                """
                fn main() {
                    let base = [1, 2]
                    let extended = [...base, 3, ...[4, 5]]
                    print(extended)
                    var config = {hp: 10, mp: 5}
                    config = {...config, hp: 99}
                    print(config.hp)
                    print(config.mp)
                    var xs = [1, 2, 3]
                    xs[0] = 9
                    xs[1] += 10
                    print(xs)
                    var state = {count: 0}
                    state.count = 5
                    state.count += 2
                    print(state.count)
                }
                """.trimIndent(),
            )
        assertEquals(listOf("[1, 2, 3, 4, 5]", "99", "5", "[9, 12, 3]", "7"), output)
    }

    @Test
    public fun tailRecursionIsConstantStack() {
        val output =
            outputOf(
                """
                fn sumTo(n, acc) {
                    if (n == 0) { return acc }
                    return sumTo(n - 1, acc + n)
                }
                fn main() { print(sumTo(100000, 0)) }
                """.trimIndent(),
            )
        assertEquals(listOf("5000050000"), output)
    }

    @Test
    public fun warningsDoNotFailCompilation() {
        val result =
            Rotlang.compile(
                """
                fn main() {
                    let unused = 5
                    print("hi")
                    print("after")
                }
                """.trimIndent(),
                HostRegistry(),
            )
        assertTrue(result is CompileResult.Ok)
        val warnings = (result as CompileResult.Ok).warnings
        assertTrue(warnings.any { "unused" in it.message }, "warnings: $warnings")
    }

    @Test
    public fun modulesImportsExportsAlias() {
        val source =
            InMemoryModuleSource(
                mapOf(
                    "mathx" to
                        """
                        export fn double(x) { return x * 2 }
                        export let factor = 10
                        fn hidden() { return 1 }
                        """.trimIndent(),
                    "greeter" to
                        """
                        import { double } from "mathx"
                        export fn greet() { return double(21) }
                        """.trimIndent(),
                ),
            )
        val module =
            ScriptModule(
                HostRegistry(),
                compileOptions = CompileOptions(moduleSource = source),
            )
        val load =
            module.load(
                """
                import { double, factor } from "mathx"
                import "greeter" as g
                fn main() {
                    print(double(3))
                    print(factor)
                    print(g.greet())
                }
                """.trimIndent(),
            )
        assertTrue(load is LoadResult.Ok, "load: $load")
        assertTrue(module.call("main") is VmResult.Ok)
        assertEquals(listOf("6", "10", "42"), module.output)
    }

    @Test
    public fun moduleCycleAndMissingAreErrors() {
        val cyclic =
            InMemoryModuleSource(
                mapOf(
                    "a" to "import \"b\"\nexport fn fa() { return 1 }",
                    "b" to "import \"a\"\nexport fn fb() { return 2 }",
                ),
            )
        val result =
            Rotlang.compile(
                "import \"a\"\nfn main() { print(1) }",
                HostRegistry(),
                CompileOptions(moduleSource = cyclic),
            )
        assertTrue(result is CompileResult.Failed)
        assertTrue(
            (result as CompileResult.Failed).errors.any { "cycle" in it.message.lowercase() },
            "errors: ${result.errors}",
        )
        val missing =
            Rotlang.compile(
                "import \"nope\"\nfn main() { print(1) }",
                HostRegistry(),
                CompileOptions(moduleSource = InMemoryModuleSource(emptyMap())),
            )
        assertTrue(missing is CompileResult.Failed)
        val noSource =
            Rotlang.compile(
                "import \"nope\"\nfn main() { print(1) }",
                HostRegistry(),
            )
        assertTrue(noSource is CompileResult.Failed)
    }

    @Test
    public fun builtinsBroadCoverage() {
        val output =
            outputOf(
                """
                fn main() {
                    print(sort([3, 1, 2]))
                    print(reverse([1, 2, 3]))
                    print(zip([1, 2], ["a", "b"]))
                    print(flatten([[1, 2], [3]]))
                    print(unique([1, 1, 2, 2, 3]))
                    print(split("a,b,c", ","))
                    print(join(["a", "b"], "-"))
                    print(replace("hello", "l", "L"))
                    print(substring("hello", 1, 3))
                    print(padStart("7", 3, "0"))
                    print(jsonStringify({a: 1}))
                    print(jsonParse("[1, 2]"))
                    print(regexMatch("^a+$", "aaa"))
                    print(regexFind("[0-9]+", "ab12"))
                    print(regexReplace("[0-9]", "a1b2", "#"))
                    print(typeOf(1))
                    print(typeOf(null))
                    print(typeOf(fn(x) => x))
                    print(range(3))
                    print(abs(-5))
                    print(clamp(15, 0, 10))
                }
                """.trimIndent(),
            )
        assertEquals(
            listOf(
                "[1, 2, 3]",
                "[3, 2, 1]",
                "[[1, a], [2, b]]",
                "[1, 2, 3]",
                "[1, 2, 3]",
                "[a, b, c]",
                "a-b",
                "heLLo",
                "el",
                "007",
                "{\"a\":1}",
                "[1, 2]",
                "true",
                "12",
                "a#b#",
                "Int",
                "Null",
                "Function",
                "[0, 1, 2]",
                "5",
                "10",
            ),
            output,
        )
    }

    @Test
    public fun examplesAllRun() {
        for (example in RotExamples.all) {
            val module = ScriptModule(HostRegistry())
            val load = module.load(example.source)
            assertTrue(load is LoadResult.Ok, "example ${example.name} load: $load")
            var mainValue: RotValue = RotValue.UnitValue
            if ("main" in module.functionNames()) {
                val result = module.call("main")
                assertTrue(result is VmResult.Ok, "example ${example.name} main: $result")
                mainValue = (result as VmResult.Ok).value
            }
            assertEquals(
                example.expectedOutput,
                module.output,
                "example ${example.name} output",
            )
            if (example.expectedMain != null) {
                assertEquals(example.expectedMain, mainValue, "example ${example.name} main")
            }
        }
    }
}

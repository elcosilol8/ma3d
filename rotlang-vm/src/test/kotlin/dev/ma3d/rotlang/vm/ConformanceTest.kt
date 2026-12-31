package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class ConformanceTest {
    private fun evalMain(
        source: String,
        host: HostRegistry = HostRegistry(),
    ): RotValue {
        val module = ScriptModule(host)
        val load = module.load(source)
        if (load !is LoadResult.Ok) fail("Load failed for source:\n$source\n-> $load")
        return when (val result = module.call("main")) {
            is VmResult.Ok -> result.value
            is VmResult.Err -> fail("Call failed for source:\n$source\n-> ${result.error.message} at ${result.span}")
        }
    }

    private fun int(value: Long): RotValue = RotValue.IntValue(value)

    private fun float(value: Double): RotValue = RotValue.FloatValue(value)

    private fun bool(value: Boolean): RotValue = RotValue.BoolValue(value)

    private fun str(value: String): RotValue = RotValue.StringValue(value)

    @Test fun `arithmetic precedence and numeric promotion`() {
        val cases: List<Pair<String, RotValue>> =
            listOf(
                "return 2 + 3 * 4" to int(14),
                "return (2 + 3) * 4" to int(20),
                "return 7 / 2" to int(3),
                "return 7.0 / 2" to float(3.5),
                "return 7 % 3" to int(1),
                "return 1 + 2.5" to float(3.5),
                "return -5 + 3" to int(-2),
                "return 0x10 + 1_000" to int(1016),
                "return 1.5f * 2" to float(3.0),
                "let x: Float = 3\nreturn x" to float(3.0),
            )
        for ((body, expected) in cases) {
            assertEquals(expected, evalMain("fn main() -> Any {\n$body\n}"), "body: $body")
        }
    }

    @Test fun `comparison logic and equality`() {
        val cases: List<Pair<String, RotValue>> =
            listOf(
                "return 3 < 4" to bool(true),
                "return 3 >= 4" to bool(false),
                "return 1 == 1.0" to bool(true),
                "return \"a\" != \"b\"" to bool(true),
                "return true && false" to bool(false),
                "return true or false" to bool(true),
                "return not false" to bool(true),
                "return [1, 2] == [1, 2]" to bool(true),
                "return \"abc\" < \"abd\"" to bool(true),
            )
        for ((body, expected) in cases) {
            assertEquals(expected, evalMain("fn main() -> Any {\n$body\n}"), "body: $body")
        }
    }

    @Test fun `control flow loops and recursion`() {
        assertEquals(
            int(55),
            evalMain(
                """
                fn main() -> Int {
                    var total = 0
                    for (i in 1..10) { total += i }
                    return total
                }
                """.trimIndent(),
            ),
        )
        assertEquals(
            int(25),
            evalMain(
                """
                fn main() -> Int {
                    var total = 0
                    var i = 0
                    while (i < 100) {
                        i += 1
                        if (i % 2 == 0) { continue }
                        if (i > 9) { break }
                        total += i
                    }
                    return total
                }
                """.trimIndent(),
            ),
        )
        assertEquals(
            int(610),
            evalMain(
                """
                fn fib(n: Int) -> Int {
                    if (n < 2) { return n }
                    return fib(n - 1) + fib(n - 2)
                }
                fn main() -> Int { return fib(15) }
                """.trimIndent(),
            ),
        )
        assertEquals(
            str("big"),
            evalMain(
                """
                fn main() -> String {
                    let x = 10
                    if (x < 5) { return "small" } else if (x < 8) { return "mid" } else { return "big" }
                }
                """.trimIndent(),
            ),
        )
        // Empty range iterates zero times; nested loops and shadowing work.
        assertEquals(
            int(6),
            evalMain(
                """
                fn main() -> Int {
                    var total = 0
                    for (i in 5..1) { total += 100 }
                    for (i in 0..2) {
                        for (j in 0..1) { total += 1 }
                    }
                    let total2 = total
                    if (true) { let total2 = 99 }
                    return total2
                }
                """.trimIndent(),
            ),
        )
    }

    @Test fun `strings lists fields and indexing`() {
        val cases: List<Pair<String, RotValue>> =
            listOf(
                "return \"coins: \" + 42" to str("coins: 42"),
                "return len(\"hello\")" to int(5),
                "return \"hello\".length" to int(5),
                "return \"hello\"[1]" to str("e"),
                "let xs = [10, 20, 30]\nreturn xs[2]" to int(30),
                "let xs = [1, 2]\nreturn push(xs, 3).size" to int(3),
                "return [1, 2, 3].isEmpty" to bool(false),
                "var total = 0\nfor (x in [4, 5, 6]) { total += x }\nreturn total" to int(15),
                "let xs = 2..4\nreturn xs[0] + xs[2]" to int(6),
            )
        for ((body, expected) in cases) {
            assertEquals(expected, evalMain("fn main() -> Any {\n$body\n}"), "body: $body")
        }
    }

    @Test fun `builtin stdlib`() {
        val cases: List<Pair<String, RotValue>> =
            listOf(
                "return abs(-7)" to int(7),
                "return abs(-7.5)" to float(7.5),
                "return min(3, 9)" to int(3),
                "return max(3.0, 9)" to float(9.0),
                "return clamp(15, 0, 10)" to int(10),
                "return clamp(-1.5, 0.0, 1.0)" to float(0.0),
                "return sqrt(16)" to float(4.0),
                "return floor(3.7)" to int(3),
                "return ceil(3.2)" to int(4),
                "return str(42)" to str("42"),
                "return int(\"17\") + 1" to int(18),
                "return float(3)" to float(3.0),
            )
        for ((body, expected) in cases) {
            assertEquals(expected, evalMain("fn main() -> Any {\n$body\n}"), "body: $body")
        }
    }

    @Test fun `print and log capture output`() {
        val module = ScriptModule(HostRegistry())
        assertTrue(module.load("fn main() { print(\"hi\")\nlog(42) }") is LoadResult.Ok)
        assertTrue(module.call("main") is VmResult.Ok)
        assertEquals(listOf("hi", "42"), module.output)
    }

    @Test fun `globals are shared across calls and functions`() {
        val module = ScriptModule(HostRegistry())
        val source =
            """
            let step = 3
            var counter = 0
            fn bump() -> Int {
                counter += step
                return counter
            }
            """.trimIndent()
        assertTrue(module.load(source) is LoadResult.Ok)
        assertEquals(int(3), (module.call("bump") as VmResult.Ok).value)
        assertEquals(int(6), (module.call("bump") as VmResult.Ok).value)
        assertEquals(int(6), module.global("counter"))
        assertEquals(setOf("step", "counter"), module.globals().keys)
    }

    @Test fun `bytecode is real and disassembles`() {
        val compiled =
            Rotlang.compile(
                "fn helper(x: Int) -> Int { return x * 2 }\nfn main() -> Int { return helper(21) }",
                HostRegistry(),
            )
        val module = (compiled as CompileResult.Ok).module
        val listing = module.disassemble()
        assertTrue("CALL_USER" in listing || "TAIL_CALL" in listing, listing)
        assertTrue("RETURN" in listing, listing)
        assertTrue(module.functions.all { it.code.isNotEmpty() })
    }
}

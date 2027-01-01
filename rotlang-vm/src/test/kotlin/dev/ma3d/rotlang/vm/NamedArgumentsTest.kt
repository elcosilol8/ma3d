package dev.ma3d.rotlang.vm

import dev.ma3d.rotlang.HostParameter
import dev.ma3d.rotlang.HostRegistry
import dev.ma3d.rotlang.HostSignature
import dev.ma3d.rotlang.RotValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Named arguments on every call kind: direct, closure value, host,
 * builtin and coroutine intrinsic, with the same resolution rules and
 * typed diagnostics in the checker, the VM and (via AotPrograms) AOT.
 */
class NamedArgumentsTest {
    private fun load(
        source: String,
        registry: HostRegistry = HostRegistry(),
    ): ScriptModule {
        val module = ScriptModule(registry)
        val result = module.load(source)
        if (result !is LoadResult.Ok) fail("load failed: $result\nsource:\n$source")
        return module
    }

    private fun loadFails(source: String): List<ScriptError> {
        val module = ScriptModule(HostRegistry())
        return when (val result = module.load(source)) {
            is LoadResult.CompileFailed -> result.errors
            else -> fail("expected compile failure, got $result\nsource:\n$source")
        }
    }

    @Test
    fun `builtin named arguments reorder and omit trailing optionals`() {
        val module =
            load(
                """
                print(clamp(value = 15, low = 0, high = 10))
                print(clamp(high = 10, value = -3, low = 0))
                print(substring(text = "rotlang", start = 3))
                print(substring(end = 3, text = "rotlang", start = 0))
                print(join(parts = ["a", "b"], separator = "-"))
                print(padStart(text = "7", length = 3, pad = "0"))
                """.trimIndent(),
            )
        assertEquals(listOf("10", "0", "lang", "rot", "a-b", "007"), module.output)
    }

    @Test
    fun `builtin named argument errors are typed diagnostics`() {
        val unknown = loadFails("print(clamp(value = 1, low = 0, ceiling = 10))")
        assertTrue(unknown.any { it.message.contains("ceiling") }, "$unknown")
        val duplicate = loadFails("print(clamp(1, value = 2, low = 0, high = 10))")
        assertTrue(duplicate.any { it.message.contains("twice") }, "$duplicate")
        val missing = loadFails("print(clamp(value = 1, high = 10))")
        assertTrue(missing.any { it.message.contains("low") }, "$missing")
        val gap = loadFails("print(substring(text = \"rot\", end = 2))")
        assertTrue(gap.any { it.message.contains("start") }, "$gap")
    }

    @Test
    fun `closure named arguments resolve against lambda parameters`() {
        val module =
            load(
                """
                val add = { a, b -> a + b }
                print(add(b = 2, a = 40))
                fun makeScaler(factor: Int) {
                    return { value, offset -> value * factor + offset }
                }
                val scale = makeScaler(3)
                print(scale(offset = 1, value = 10))
                val apply = { f, x -> f(x) }
                print(apply(x = 21, f = { it * 2 }))
                """.trimIndent(),
            )
        assertEquals(listOf("42", "31", "42"), module.output)
    }

    @Test
    fun `closure named argument errors are typed diagnostics`() {
        val unknown =
            loadFails(
                """
                val add = { a, b -> a + b }
                print(add(a = 1, c = 2))
                """.trimIndent(),
            )
        assertTrue(unknown.any { it.message.contains("'c'") }, "$unknown")
        val missing =
            loadFails(
                """
                val add = { a, b -> a + b }
                print(add(a = 1))
                """.trimIndent(),
            )
        assertTrue(missing.any { it.message.contains("'b'") }, "$missing")
    }

    @Test
    fun `function value named arguments need every parameter`() {
        val module =
            load(
                """
                fun greet(name: String = "world", punct: String = "!"): String {
                    return "hi " + name + punct
                }
                val greeter = greet
                print(greeter(punct = "?", name = "rot"))
                print(greet(punct = "?"))
                """.trimIndent(),
            )
        assertEquals(listOf("hi rot?", "hi world?"), module.output)
        val missing =
            loadFails(
                """
                fun greet(name: String = "world", punct: String = "!"): String {
                    return "hi " + name + punct
                }
                val greeter = greet
                print(greeter(punct = "?"))
                """.trimIndent(),
            )
        assertTrue(
            missing.any { it.message.contains("missing argument 'name'") },
            "$missing",
        )
    }

    @Test
    fun `host named arguments reorder in the vm`() {
        val registry = HostRegistry()
        registry.register(
            HostSignature(
                "spawn",
                listOf(
                    HostParameter("kind", "String"),
                    HostParameter("x", "Int"),
                    HostParameter("y", "Int"),
                ),
                "String",
            ),
        ) { args ->
            val kind = (args[0] as RotValue.StringValue).value
            val x = (args[1] as RotValue.IntValue).value
            val y = (args[2] as RotValue.IntValue).value
            RotValue.StringValue("$kind@$x,$y")
        }
        val module =
            load(
                """
                print(spawn(y = 7, kind = "imp", x = 3))
                val spawner = spawn
                print(spawner(x = 1, y = 2, kind = "bat"))
                """.trimIndent(),
                registry,
            )
        assertEquals(listOf("imp@3,7", "bat@1,2"), module.output)
    }

    @Test
    fun `builtin as value takes named arguments`() {
        val module =
            load(
                """
                val clampFn = clamp
                print(clampFn(high = 10, value = 42, low = 0))
                val sub = substring
                print(sub(text = "rotlang", start = 3, end = 7))
                """.trimIndent(),
            )
        assertEquals(listOf("10", "lang"), module.output)
    }

    @Test
    fun `intrinsic named arguments reorder`() {
        val module =
            load(
                """
                suspend fun worker() {
                    val ch = channel(capacity = 1)
                    send(value = 42, channel = ch)
                    print(receive(channel = ch))
                    closeChannel(channel = ch)
                }
                launch { worker() }
                """.trimIndent(),
            )
        module.coroutines?.runUntilIdle()
        assertEquals(listOf("42"), module.output)
    }

    @Test
    fun `named arguments keep evaluation order of the call site`() {
        val module =
            load(
                """
                var log: List<String> = []
                fun mark(name: String, value: Int): Int {
                    log = log + [name]
                    return value
                }
                val add = { a, b -> a + b }
                print(add(b = mark("b", 2), a = mark("a", 40)))
                print(log)
                """.trimIndent(),
            )
        assertEquals(listOf("42", "[b, a]"), module.output)
    }
}
